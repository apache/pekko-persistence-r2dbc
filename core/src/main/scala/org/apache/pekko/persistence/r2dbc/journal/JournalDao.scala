/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021 - 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.r2dbc.journal

import java.time.Instant

import scala.concurrent.duration.FiniteDuration
import scala.concurrent.{ ExecutionContext, Future }

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement

import org.apache.pekko
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalApi
import pekko.persistence.FilteredPayload
import pekko.persistence.Persistence
import pekko.persistence.r2dbc.ConnectionFactoryProvider
import pekko.persistence.r2dbc.ConnectionFactorySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.JournalSettings
import pekko.persistence.r2dbc.internal.BySliceQuery
import pekko.persistence.r2dbc.internal.EmptyValues
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.EventsByPersistenceIdDao
import pekko.persistence.r2dbc.internal.HighestSequenceNrDao
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichStatement
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.internal.h2.H2Connections
import pekko.persistence.r2dbc.internal.mariadb.MariaDBConnections
import pekko.persistence.r2dbc.journal.h2.H2JournalDao
import pekko.persistence.r2dbc.journal.mysql.MySQLJournalDao
import pekko.persistence.r2dbc.journal.oracle.OracleJournalDao
import pekko.persistence.serialization.FilteredPayloadSerializer
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.serialization.Serializers

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.typesafe.config.Config

/**
 * INTERNAL API
 */
@InternalApi
private[r2dbc] object JournalDao {
  val log: Logger = LoggerFactory.getLogger(classOf[JournalDao])
  val EmptyDbTimestamp: Instant = Instant.EPOCH

  final case class SerializedJournalRow(
      slice: Int,
      entityType: String,
      persistenceId: String,
      seqNr: Long,
      dbTimestamp: Instant,
      readDbTimestamp: Instant,
      payload: Option[Array[Byte]],
      serId: Int,
      serManifest: String,
      writerUuid: String,
      tags: Set[String],
      metadata: Option[SerializedEventMetadata])
      extends BySliceQuery.SerializedRow {
    override def source: String =
      if (payload.isDefined) EnvelopeOrigin.SourceQuery else EnvelopeOrigin.SourceBacktracking
  }

  final case class SerializedEventMetadata(serId: Int, serManifest: String, payload: Array[Byte])

  def readMetadata(row: Row): Option[SerializedEventMetadata] = {
    // by the serializer id, because Oracle stores an empty metadata payload as NULL
    row.get[Integer]("meta_ser_id", classOf[Integer]) match {
      case null      => None
      case metaSerId =>
        Some(
          SerializedEventMetadata(
            serId = metaSerId,
            serManifest = EmptyValues.string(row, "meta_ser_manifest"),
            EmptyValues.bytes(row, "meta_payload")))
    }
  }

  /**
   * Without creating the tables for H2. Used directly when events are only written with the connection of another DAO,
   * see `writeEventInTx`.
   */
  def create(
      settings: JournalSettings,
      connectionFactory: ConnectionFactory,
      closeCallsExceeding: Option[FiniteDuration])(
      implicit system: ActorSystem[?], ec: ExecutionContext): JournalDao =
    settings.dialect match {
      case Dialect.Postgres | Dialect.Yugabyte =>
        new JournalDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.MySQL | Dialect.MariaDB =>
        new MySQLJournalDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.Oracle =>
        new OracleJournalDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.H2 =>
        new H2JournalDao(settings, connectionFactory, closeCallsExceeding)
    }

  def fromConfig(
      settings: JournalSettings,
      config: Config
  )(implicit system: ActorSystem[?], ec: ExecutionContext): JournalDao = {
    val connectionFactoryConfig = config.withFallback(system.settings.config).getConfig(settings.useConnectionFactory)
    MariaDBConnections.requireMatchingDialect(settings.dialect, connectionFactoryConfig)
    val connectionFactory =
      ConnectionFactoryProvider(system).connectionFactoryFor(settings.useConnectionFactory, config)
    val closeCallsExceeding = ConnectionFactorySettings.closeCallsExceeding(connectionFactoryConfig)
    settings.dialect match {
      case Dialect.H2 =>
        val tablesConnectionFactory = H2Connections.creatingTables(
          connectionFactory,
          connectionFactoryConfig,
          createSliceIndexes =>
            H2Connections.schemaDdl(settings.schema) ++
            H2Connections.journalTableDdl(settings.journalTableWithSchema, createSliceIndexes) ++
            H2Connections.additionalInit(settings.config))
        create(settings, tablesConnectionFactory, closeCallsExceeding)(
          system,
          H2Connections.executionContext(system, connectionFactoryConfig))
      case _ =>
        create(settings, connectionFactory, closeCallsExceeding)
    }
  }
}

/**
 * INTERNAL API
 *
 * Class for doing db interaction outside of an actor to avoid mistakes in future callbacks
 */
@InternalApi
private[r2dbc] class JournalDao(val settings: JournalSettings, connectionFactory: ConnectionFactory,
    closeCallsExceeding: Option[FiniteDuration] = None)(
    implicit val ec: ExecutionContext, system: ActorSystem[?]) extends EventsByPersistenceIdDao
    with HighestSequenceNrDao {
  import JournalDao.SerializedJournalRow
  import JournalDao.log

  implicit protected val dialect: Dialect = settings.dialect
  protected lazy val timestampSql: String = "transaction_timestamp()"
  protected lazy val statementTimestampSql: String = "statement_timestamp()"

  private val persistenceExt = Persistence(system)

  protected val r2dbcExecutor =
    new R2dbcExecutor(connectionFactory, log, settings.logDbCallsExceeding, closeCallsExceeding)(ec, system)

  protected val journalTable: String = settings.journalTableWithSchema
  protected implicit val journalPayloadCodec: PayloadCodec = settings.journalPayloadCodec

  private lazy val builtInFilteredPayloadKey: Option[(Int, String)] =
    SerializationExtension(system).findSerializerFor(FilteredPayload) match {
      case serializer: FilteredPayloadSerializer =>
        Some(serializer.identifier -> Serializers.manifestFor(serializer, FilteredPayload))
      case _ => None
    }

  protected def bindTagsForWrite(stmt: Statement, tags: Set[String], index: Int): Statement =
    if (tags.isEmpty) stmt.bindNull(index, classOf[Array[String]])
    else stmt.bind(index, tags.toArray)

  protected val (insertEventWithParameterTimestampSql: String, insertEventWithTransactionTimestampSql: String) = {
    val baseSql =
      s"INSERT INTO $journalTable " +
      "(slice, entity_type, persistence_id, seq_nr, writer, adapter_manifest, event_ser_id, event_ser_manifest, event_payload, tags, meta_ser_id, meta_ser_manifest, meta_payload, db_timestamp) " +
      "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "

    // The subselect of the db_timestamp of previous seqNr for same pid is to ensure that db_timestamp is
    // always increasing for a pid (time not going backwards).
    // TODO we could skip the subselect when inserting seqNr 1 as a possible optimization
    def timestampSubSelect =
      s"(SELECT db_timestamp + '1 microsecond'::interval FROM $journalTable " +
      "WHERE persistence_id = ? AND seq_nr = ?)"

    val insertEventWithParameterTimestampSql = {
      if (settings.dbTimestampMonotonicIncreasing)
        sql"$baseSql ?) RETURNING db_timestamp"
      else
        sql"$baseSql GREATEST(?, $timestampSubSelect)) RETURNING db_timestamp"
    }

    val insertEventWithTransactionTimestampSql = {
      if (settings.dbTimestampMonotonicIncreasing)
        sql"$baseSql transaction_timestamp()) RETURNING db_timestamp"
      else
        sql"$baseSql GREATEST(transaction_timestamp(), $timestampSubSelect)) RETURNING db_timestamp"
    }

    (insertEventWithParameterTimestampSql, insertEventWithTransactionTimestampSql)
  }

  private val deleteEventsSql = sql"""
    DELETE FROM $journalTable
    WHERE persistence_id = ? AND seq_nr <= ?"""

  private val deleteEventsFromToSql = sql"""
    DELETE FROM $journalTable
    WHERE persistence_id = ? AND seq_nr >= ? AND seq_nr <= ?"""

  private val deleteEventsByPersistenceIdBeforeTimestampSql = sql"""
    DELETE FROM $journalTable
    WHERE persistence_id = ? AND db_timestamp < ?"""

  protected def entityTypeCondition: String = "entity_type = ?"

  // lazy because a dialect can override entityTypeCondition
  private lazy val deleteEventsBySliceBeforeTimestampSql = sql"""
    DELETE FROM $journalTable
    WHERE slice = ? AND $entityTypeCondition AND db_timestamp < ?"""

  private val selectLowestSequenceNrSql = sql"""
    SELECT MIN(seq_nr) from $journalTable WHERE persistence_id = ?"""

  private val insertDeleteMarkerSql = sql"""
    INSERT INTO $journalTable
    (slice, entity_type, persistence_id, seq_nr, db_timestamp, writer, adapter_manifest, event_ser_id, event_ser_manifest, event_payload, deleted)
    VALUES (?, ?, ?, ?, $timestampSql, ?, ?, ?, ?, ?, ?)"""

  /**
   * All events must be for the same persistenceId, except when called by `R2dbcBatchJournal`, which mixes
   * persistence ids in one batch. Mixing is only possible with `db-timestamp-monotonic-increasing`, where the
   * per-persistence-id previous sequence number is not bound, and in that case the persistenceId is only used
   * for logging.
   *
   * The returned timestamp should be the `db_timestamp` column and it is used in published events when that feature is
   * enabled.
   *
   * Note for implementing future database dialects: If a database dialect can't efficiently return the timestamp column
   * it can return `JournalDao.EmptyDbTimestamp` when the pub-sub feature is disabled. When enabled it would have to use
   * a select (in same transaction).
   */
  def writeEvents(events: Seq[SerializedJournalRow]): Future[Instant] = {
    require(events.nonEmpty)

    val persistenceId = events.head.persistenceId
    val previousSeqNr = events.head.seqNr - 1

    // The MigrationTool defines the dbTimestamp to preserve the original event timestamp
    val useTimestampFromDb = events.head.dbTimestamp == Instant.EPOCH

    val insertSql =
      if (useTimestampFromDb) insertEventWithTransactionTimestampSql
      else insertEventWithParameterTimestampSql

    val totalEvents = events.size
    if (totalEvents == 1) {
      val result = r2dbcExecutor.updateOneReturning(s"insert [$persistenceId]")(
        connection =>
          bindInsertStatement(connection.createStatement(insertSql), events.head, useTimestampFromDb, previousSeqNr),
        row => row.get(0, classOf[Instant]))
      if (log.isDebugEnabled())
        result.foreach { _ =>
          log.debug("Wrote [{}] events for persistenceId [{}]", totalEvents, events.head.persistenceId)
        }
      if (useTimestampFromDb) {
        result
      } else {
        result.map(_ => events.head.dbTimestamp)(ExecutionContext.parasitic)
      }
    } else {
      val result = r2dbcExecutor.updateInBatchReturning(s"batch insert [$persistenceId], [$totalEvents] events")(
        connection =>
          events.zipWithIndex.foldLeft(connection.createStatement(insertSql)) { case (stmt, (write, idx)) =>
            if (idx != 0) {
              stmt.add()
            }
            bindInsertStatement(stmt, write, useTimestampFromDb, previousSeqNr)
          },
        row => row.get(0, classOf[Instant]))
      if (log.isDebugEnabled())
        result.foreach { _ =>
          log.debug("Wrote [{}] events for persistenceId [{}]", totalEvents, events.head.persistenceId)
        }
      if (useTimestampFromDb) {
        result.map(_.head)(ExecutionContext.parasitic)
      } else {
        result.map(_ => events.head.dbTimestamp)(ExecutionContext.parasitic)
      }
    }
  }

  /**
   * Write a single event with the given connection, as part of the transaction of the caller. Used for the change
   * events of Durable State.
   */
  def writeEventInTx(event: SerializedJournalRow, connection: Connection): Future[Instant] = {
    val useTimestampFromDb = event.dbTimestamp == Instant.EPOCH
    val insertSql =
      if (useTimestampFromDb) insertEventWithTransactionTimestampSql
      else insertEventWithParameterTimestampSql

    val stmt =
      bindInsertStatement(connection.createStatement(insertSql), event, useTimestampFromDb, event.seqNr - 1)
    val result = R2dbcExecutor.updateOneReturningInTx(stmt, row => row.get(0, classOf[Instant]))
    if (log.isDebugEnabled())
      result.foreach { _ =>
        log.debug("Wrote [1] event for persistenceId [{}]", event.persistenceId)
      }
    if (useTimestampFromDb) result
    else result.map(_ => event.dbTimestamp)(ExecutionContext.parasitic)
  }

  private def bindInsertStatement(
      stmt: Statement,
      write: SerializedJournalRow,
      useTimestampFromDb: Boolean,
      previousSeqNr: Long): Statement = {
    val payload = write.payload.get
    // The built-in filtered marker has no bytes and is decoded from the manifest alone.
    // JSON needs a value in the payload column, but keep that serializer id and manifest unchanged.
    val payloadToBind =
      if (payload.length == 0 && (journalPayloadCodec eq PayloadCodec.JsonCodec) &&
        builtInFilteredPayloadKey.exists { case (id, manifest) =>
          id == write.serId && manifest == write.serManifest
        })
        journalPayloadCodec.nonePayload
      else payload

    stmt
      .bind(0, write.slice)
      .bind(1, write.entityType)
      .bind(2, write.persistenceId)
      .bind(3, write.seqNr)
      .bind(4, write.writerUuid)
      .bind(5, "") // FIXME event adapter
      .bind(6, write.serId)
      .bind(7, write.serManifest)
      .bindPayload(8, payloadToBind)

    bindTagsForWrite(stmt, write.tags, 9)

    // optional metadata
    write.metadata match {
      case Some(m) =>
        stmt
          .bind(10, m.serId)
          .bind(11, m.serManifest)
          .bind(12, m.payload)
      case None =>
        stmt
          .bindNull(10, classOf[Integer])
          .bindNull(11, classOf[String])
          .bindNull(12, classOf[Array[Byte]])
    }

    if (useTimestampFromDb) {
      if (!settings.dbTimestampMonotonicIncreasing)
        stmt
          .bind(13, write.persistenceId)
          .bind(14, previousSeqNr)
    } else {
      if (settings.dbTimestampMonotonicIncreasing)
        stmt
          .bind(13, write.dbTimestamp)
      else
        stmt
          .bind(13, write.dbTimestamp)
          .bind(14, write.persistenceId)
          .bind(15, previousSeqNr)
    }

    stmt
  }

  def deleteMessagesTo(persistenceId: String, toSequenceNr: Long): Future[Unit] = {
    val entityType = PersistenceId.extractEntityType(persistenceId)
    val slice = persistenceExt.sliceForPersistenceId(persistenceId)

    val deleteMarkerSeqNrFut =
      if (toSequenceNr == Long.MaxValue)
        readHighestSequenceNr(persistenceId, 0L)
      else
        Future.successful(toSequenceNr)

    deleteMarkerSeqNrFut.flatMap { deleteMarkerSeqNr =>
      def bindDeleteMarker(stmt: Statement): Statement = {
        stmt
          .bind(0, slice)
          .bind(1, entityType)
          .bind(2, persistenceId)
          .bind(3, deleteMarkerSeqNr)
          .bind(4, "")
          .bind(5, "")
          .bind(6, 0)
          .bind(7, "")
          .bindPayloadOption(8, None)
          .bind(9, true)
      }

      val result = r2dbcExecutor.update(s"delete [$persistenceId]") { connection =>
        Vector(
          connection
            .createStatement(deleteEventsSql)
            .bind(0, persistenceId)
            .bind(1, toSequenceNr),
          bindDeleteMarker(connection.createStatement(insertDeleteMarkerSql)))
      }

      if (log.isDebugEnabled)
        result.foreach(updatedRows =>
          log.debug("Deleted [{}] events for persistenceId [{}]", updatedRows.head, persistenceId))

      result.map(_ => ())(ExecutionContext.parasitic)
    }
  }

  private[r2dbc] def readLowestSequenceNr(persistenceId: String): Future[Long] = {
    val result = r2dbcExecutor
      .select(s"select lowest seqNr [$persistenceId]")(
        connection =>
          connection
            .createStatement(selectLowestSequenceNrSql)
            .bind(0, persistenceId),
        row => {
          val seqNr = row.get(0, classOf[java.lang.Long])
          if (seqNr eq null) 0L else seqNr.longValue
        })
      .map(r => if (r.isEmpty) 0L else r.head)(ExecutionContext.parasitic)

    if (log.isDebugEnabled)
      result.foreach(seqNr =>
        log.debug("Lowest sequence nr for persistenceId [{}]: [{}]", persistenceId, seqNr: java.lang.Long))

    result
  }

  private def highestSeqNrForDelete(persistenceId: String, toSequenceNr: Long): Future[Long] = {
    if (toSequenceNr == Long.MaxValue) readHighestSequenceNr(persistenceId, 0L)
    else Future.successful(toSequenceNr)
  }

  private def lowestSequenceNrForDelete(persistenceId: String, toSeqNr: Long, batchSize: Int): Future[Long] = {
    if (toSeqNr <= batchSize) {
      Future.successful(1L)
    } else {
      readLowestSequenceNr(persistenceId)
    }
  }

  /**
   * Delete events up to and including `toSequenceNr` for `persistenceId` in batches.
   *
   * If `resetSequenceNumber` is `false` a delete marker is left at the highest deleted sequence number, so that the
   * actor can continue from the next sequence number. This is the typical use case for cleanup of older events.
   *
   * If `resetSequenceNumber` is `true` the sequence number will be reset to 1 when the actor is started again with
   * the same `persistenceId`. WARNING: reusing the same `persistenceId` after resetting the sequence number should
   * be avoided, since it might be confusing to reuse the same sequence number for new events.
   *
   * @param batchSize number of events to delete per batch (use `CleanupSettings.eventsJournalDeleteBatchSize`)
   */
  def deleteEventsTo(
      persistenceId: String,
      toSequenceNr: Long,
      resetSequenceNumber: Boolean,
      batchSize: Int): Future[Unit] = {
    def insertDeleteMarkerStmt(deleteMarkerSeqNr: Long, connection: Connection): Statement = {
      val entityType = PersistenceId.extractEntityType(persistenceId)
      val slice = persistenceExt.sliceForPersistenceId(persistenceId)
      connection
        .createStatement(insertDeleteMarkerSql)
        .bind(0, slice)
        .bind(1, entityType)
        .bind(2, persistenceId)
        .bind(3, deleteMarkerSeqNr)
        .bind(4, "")
        .bind(5, "")
        .bind(6, 0)
        .bind(7, "")
        .bindPayloadOption(8, None)
        .bind(9, true)
    }

    def deleteBatch(from: Long, to: Long, lastBatch: Boolean): Future[Unit] = {
      (if (lastBatch && !resetSequenceNumber) {
         r2dbcExecutor
           .update(s"delete [$persistenceId] and insert marker") { connection =>
             Vector(
               connection
                 .createStatement(deleteEventsFromToSql)
                 .bind(0, persistenceId)
                 .bind(1, from)
                 .bind(2, to),
               insertDeleteMarkerStmt(to, connection))
           }
           .map(_.head)
       } else {
         r2dbcExecutor
           .updateOne(s"delete [$persistenceId]") { connection =>
             connection
               .createStatement(deleteEventsFromToSql)
               .bind(0, persistenceId)
               .bind(1, from)
               .bind(2, to)
           }
       }).map(deletedRows =>
        if (log.isDebugEnabled) {
          log.debug(
            "Deleted [{}] events for persistenceId [{}], from seq num [{}] to [{}]",
            deletedRows: java.lang.Long,
            persistenceId,
            from: java.lang.Long,
            to: java.lang.Long)
        })(ExecutionContext.parasitic)
    }

    def deleteInBatches(from: Long, maxTo: Long): Future[Unit] = {
      if (from + batchSize > maxTo) {
        deleteBatch(from, maxTo, lastBatch = true)
      } else {
        val to = from + batchSize - 1
        deleteBatch(from, to, lastBatch = false).flatMap(_ => deleteInBatches(to + 1, maxTo))
      }
    }

    for {
      toSeqNr <- highestSeqNrForDelete(persistenceId, toSequenceNr)
      fromSeqNr <- lowestSequenceNrForDelete(persistenceId, toSeqNr, batchSize)
      _ <- deleteInBatches(fromSeqNr, toSeqNr)
    } yield ()
  }

  def deleteEventsBefore(persistenceId: String, timestamp: Instant): Future[Unit] =
    r2dbcExecutor
      .updateOne(s"delete [$persistenceId]") { connection =>
        connection
          .createStatement(deleteEventsByPersistenceIdBeforeTimestampSql)
          .bind(0, persistenceId)
          .bind(1, timestamp)
      }
      .map(deletedRows =>
        if (log.isDebugEnabled)
          log.debug(
            "Deleted [{}] events for persistenceId [{}], before [{}]",
            deletedRows: java.lang.Long,
            persistenceId,
            timestamp))(ExecutionContext.parasitic)

  def deleteEventsBefore(entityType: String, slice: Int, timestamp: Instant): Future[Unit] =
    r2dbcExecutor
      .updateOne(s"delete [$entityType], slice [$slice]") { connection =>
        connection
          .createStatement(deleteEventsBySliceBeforeTimestampSql)
          .bind(0, slice)
          .bind(1, entityType)
          .bind(2, timestamp)
      }
      .map(deletedRows =>
        if (log.isDebugEnabled)
          log.debug(
            "Deleted [{}] events for entityType [{}], slice [{}], before [{}]",
            deletedRows: java.lang.Long,
            entityType,
            slice: java.lang.Integer,
            timestamp))(ExecutionContext.parasitic)

}

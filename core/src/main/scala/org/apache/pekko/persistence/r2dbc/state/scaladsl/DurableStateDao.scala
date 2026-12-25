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

package org.apache.pekko.persistence.r2dbc.state.scaladsl

import java.lang
import java.time.Instant
import java.util

import scala.concurrent.duration.{ Duration, FiniteDuration }
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.control.NonFatal

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.R2dbcDataIntegrityViolationException
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalApi
import pekko.persistence.Persistence
import pekko.persistence.query.DeletedDurableState
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.NoOffset
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.r2dbc.ConnectionFactoryProvider
import pekko.persistence.r2dbc.ConnectionFactorySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.StateSettings
import pekko.persistence.r2dbc.internal.AdditionalColumnFactory
import pekko.persistence.r2dbc.internal.BySliceQuery
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets.Bucket
import pekko.persistence.r2dbc.internal.ChangeHandlerFactory
import pekko.persistence.r2dbc.internal.EmptyValues
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichRow
import pekko.persistence.r2dbc.internal.PayloadCodec.RichStatement
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.internal.Sql
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.internal.h2.H2Connections
import pekko.persistence.r2dbc.internal.mariadb.MariaDBConnections
import pekko.persistence.r2dbc.journal.JournalDao
import pekko.persistence.r2dbc.journal.JournalDao.SerializedJournalRow
import pekko.persistence.r2dbc.session.scaladsl.R2dbcSession
import pekko.persistence.r2dbc.state.ChangeHandlerException
import pekko.persistence.r2dbc.state.scaladsl.AdditionalColumn
import pekko.persistence.r2dbc.state.scaladsl.ChangeHandler
import pekko.persistence.r2dbc.state.scaladsl.h2.H2DurableStateDao
import pekko.persistence.r2dbc.state.scaladsl.mysql.MySQLDurableStateDao
import pekko.persistence.r2dbc.state.scaladsl.oracle.OracleDurableStateDao
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Source

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.typesafe.config.Config

/**
 * INTERNAL API
 */
@InternalApi private[r2dbc] object DurableStateDao {
  val log: Logger = LoggerFactory.getLogger(classOf[DurableStateDao])
  val EmptyDbTimestamp: Instant = Instant.EPOCH

  final case class SerializedStateRow(
      persistenceId: String,
      revision: Long,
      dbTimestamp: Instant,
      readDbTimestamp: Instant,
      payload: Option[Array[Byte]],
      serId: Int,
      serManifest: String,
      tags: Set[String])
      extends BySliceQuery.SerializedRow {
    override def seqNr: Long = revision
    override def source: String =
      // payload = null => lazy loaded for backtracking (ugly, but not worth changing UpdatedDurableState in Pekko)
      if (payload == null) EnvelopeOrigin.SourceBacktracking else EnvelopeOrigin.SourceQuery
  }

  private final case class EvaluatedAdditionalColumnBindings(
      additionalColumn: AdditionalColumn[?, ?],
      binding: AdditionalColumn.Binding[?])

  private val FutureDone: Future[Done] = Future.successful(Done)
  private val FutureInstantNone: Future[Option[Instant]] = Future.successful(None)

  def fromConfig(
      settings: StateSettings,
      config: Config
  )(implicit system: ActorSystem[?], ec: ExecutionContext): DurableStateDao = {
    val connectionFactoryConfig = config.withFallback(system.settings.config).getConfig(settings.useConnectionFactory)
    MariaDBConnections.requireMatchingDialect(settings.dialect, connectionFactoryConfig)
    val connectionFactory =
      ConnectionFactoryProvider(system).connectionFactoryFor(settings.useConnectionFactory, config)
    val closeCallsExceeding = ConnectionFactorySettings.closeCallsExceeding(connectionFactoryConfig)
    settings.dialect match {
      case Dialect.Postgres | Dialect.Yugabyte =>
        new DurableStateDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.MySQL | Dialect.MariaDB =>
        new MySQLDurableStateDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.Oracle =>
        new OracleDurableStateDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.H2 =>
        val tables =
          (settings.durableStateTableWithSchema +:
          settings.durableStateTableByEntityTypeWithSchema.values.toSeq).distinct
        val tablesConnectionFactory = H2Connections.creatingTables(
          connectionFactory,
          connectionFactoryConfig,
          createSliceIndexes =>
            H2Connections.schemaDdl(settings.schema) ++
            tables.flatMap(H2Connections.durableStateTableDdl(_, createSliceIndexes)) ++
            // for the change events, the additional-init of the journal belongs to the journal plugin
            H2Connections.journalTableDdl(
              settings.changeEventJournalSettings.journalTableWithSchema,
              createSliceIndexes) ++
            // after the tables, since it can change them, for example to add additional columns
            H2Connections.additionalInit(settings.config))
        new H2DurableStateDao(settings, tablesConnectionFactory, closeCallsExceeding)(
          H2Connections.executionContext(system, connectionFactoryConfig),
          system)
    }
  }
}

/**
 * INTERNAL API
 *
 * Class for encapsulating db interaction.
 */
@InternalApi
private[r2dbc] class DurableStateDao(settings: StateSettings, connectionFactory: ConnectionFactory,
    closeCallsExceeding: Option[FiniteDuration] = None)(
    implicit
    ec: ExecutionContext,
    system: ActorSystem[?])
    extends BySliceQuery.Dao[DurableStateDao.SerializedStateRow] {
  import DurableStateDao._

  implicit protected val dialect: Dialect = settings.dialect
  // evaluated for each insert and update statement
  protected def transactionTimestampSql: String = "transaction_timestamp()"

  private val persistenceExt = Persistence(system)
  private val r2dbcExecutor =
    new R2dbcExecutor(connectionFactory, log, settings.logDbCallsExceeding, closeCallsExceeding)(ec, system)

  // used for change events, only with the connection of the state change
  private lazy val journalDao: JournalDao =
    JournalDao.create(settings.changeEventJournalSettings, connectionFactory, closeCallsExceeding)

  protected val stateTable = settings.durableStateTableWithSchema
  protected implicit val statePayloadCodec: PayloadCodec = settings.durableStatePayloadCodec

  protected def bindTagsForWrite(stmt: Statement, tags: Set[String], index: Int): Statement =
    if (tags.isEmpty) stmt.bindNull(index, classOf[Array[String]])
    else stmt.bind(index, tags.toArray)

  private lazy val additionalColumns: Map[String, IndexedSeq[AdditionalColumn[Any, Any]]] = {
    settings.durableStateAdditionalColumnClasses.map { case (entityType, columnClasses) =>
      val instances = columnClasses.map(fqcn => AdditionalColumnFactory.create(system, fqcn))
      entityType -> instances
    }
  }

  private lazy val changeHandlers: Map[String, ChangeHandler[Any]] = {
    settings.durableStateChangeHandlerClasses.map { case (entityType, fqcn) =>
      val handler = ChangeHandlerFactory.create(system, fqcn)
      entityType -> handler
    }
  }

  private def selectStateSql(entityType: String): String = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    sql"""
    SELECT revision, state_ser_id, state_ser_manifest, state_payload, db_timestamp
    FROM $table WHERE persistence_id = ?"""
  }

  protected def selectBucketsSql(table: String, minSlice: Int, maxSlice: Int): String = {
    sql"""
     SELECT extract(EPOCH from db_timestamp)::BIGINT / 10 AS bucket, count(*) AS count
     FROM $table
     WHERE entity_type = ?
     AND ${sliceCondition(minSlice, maxSlice)}
     AND db_timestamp >= ? AND db_timestamp <= ?
     GROUP BY bucket ORDER BY bucket LIMIT ?
     """
  }

  private def sliceCondition(minSlice: Int, maxSlice: Int): String = {
    settings.dialect match {
      case Dialect.Yugabyte => s"slice BETWEEN $minSlice AND $maxSlice"
      case Dialect.Postgres => s"slice in (${(minSlice to maxSlice).mkString(",")})"
      case unhandled        => throw new IllegalArgumentException(s"Unable to handle dialect [$unhandled]")
    }
  }

  private def selectRevisionSql(entityType: String): String = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    sql"SELECT revision FROM $table WHERE persistence_id = ?"
  }

  private def insertStateSql(
      entityType: String,
      additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): String = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    val additionalCols = additionalInsertColumns(additionalBindings)
    val additionalParams = additionalInsertParameters(additionalBindings)
    sql"""
    INSERT INTO $table
    (slice, entity_type, persistence_id, revision, state_ser_id, state_ser_manifest, state_payload, tags$additionalCols, db_timestamp)
    VALUES (?, ?, ?, ?, ?, ?, ?, ?$additionalParams, $transactionTimestampSql)"""
  }

  private def additionalInsertColumns(
      additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): String = {
    if (additionalBindings.isEmpty) ""
    else {
      val strB = new lang.StringBuilder()
      additionalBindings.foreach {
        case EvaluatedAdditionalColumnBindings(c, _: AdditionalColumn.BindValue[?]) =>
          strB.append(", ").append(c.columnName)
        case EvaluatedAdditionalColumnBindings(c, AdditionalColumn.BindNull) =>
          strB.append(", ").append(c.columnName)
        case EvaluatedAdditionalColumnBindings(_, AdditionalColumn.Skip) =>
      }
      strB.toString
    }
  }

  private def additionalInsertParameters(
      additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): String = {
    if (additionalBindings.isEmpty) ""
    else {
      val strB = new lang.StringBuilder()
      additionalBindings.foreach {
        case EvaluatedAdditionalColumnBindings(_, _: AdditionalColumn.BindValue[?]) |
            EvaluatedAdditionalColumnBindings(_, AdditionalColumn.BindNull) =>
          strB.append(", ?")
        case EvaluatedAdditionalColumnBindings(_, AdditionalColumn.Skip) =>
      }
      strB.toString
    }
  }

  private def updateStateSql(
      entityType: String,
      updateTags: Boolean,
      additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): String = {
    val table = settings.getDurableStateTableWithSchema(entityType)

    val timestamp =
      if (settings.dbTimestampMonotonicIncreasing)
        s"$transactionTimestampSql"
      else
        s"GREATEST($transactionTimestampSql, " +
        s"(SELECT db_timestamp + '1 microsecond'::interval FROM $table WHERE persistence_id = ? AND revision = ?))"

    val revisionCondition =
      if (settings.durableStateAssertSingleWriter) " AND revision = ?"
      else ""

    val tags = if (updateTags) ", tags = ?" else ""

    val additionalParams = additionalUpdateParameters(additionalBindings)
    sql"""
      UPDATE $table
      SET revision = ?, state_ser_id = ?, state_ser_manifest = ?, state_payload = ?$tags$additionalParams, db_timestamp = $timestamp
      WHERE persistence_id = ?
      $revisionCondition"""
  }

  private def additionalUpdateParameters(
      additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): String = {
    if (additionalBindings.isEmpty) ""
    else {
      val strB = new lang.StringBuilder()
      additionalBindings.foreach {
        case EvaluatedAdditionalColumnBindings(col, _: AdditionalColumn.BindValue[?]) =>
          strB.append(", ").append(col.columnName).append(" = ?")
        case EvaluatedAdditionalColumnBindings(col, AdditionalColumn.BindNull) =>
          strB.append(", ").append(col.columnName).append(" = ?")
        case EvaluatedAdditionalColumnBindings(_, AdditionalColumn.Skip) =>
      }
      strB.toString
    }
  }

  private def hardDeleteStateSql(entityType: String): String = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    sql"DELETE from $table WHERE persistence_id = ?"
  }

  // the current time of the by slice queries; it must come from the same clock as transactionTimestampSql, or
  // a state written just before a query can be after its upper bound and be missed
  protected def currentDbTimestampSql: String =
    sql"SELECT transaction_timestamp() AS db_timestamp"

  private def allPersistenceIdsSql(table: String): String =
    sql"SELECT persistence_id from $table ORDER BY persistence_id LIMIT ?"

  private def persistenceIdsForEntityTypeSql(table: String): String =
    sql"""
      SELECT persistence_id from $table
      WHERE persistence_id LIKE ? ${Sql.LikeEscapeClause}
      ORDER BY persistence_id LIMIT ?"""

  private def allPersistenceIdsAfterSql(table: String): String =
    sql"SELECT persistence_id from $table WHERE persistence_id > ? ORDER BY persistence_id LIMIT ?"

  private def persistenceIdsForEntityTypeAfterSql(table: String): String =
    sql"""
      SELECT persistence_id from $table
      WHERE persistence_id LIKE ? ${Sql.LikeEscapeClause} AND persistence_id > ?
      ORDER BY persistence_id LIMIT ?"""

  protected def stateBySlicesRangeSql(
      table: String,
      maxDbTimestampParam: Boolean,
      behindCurrentTime: FiniteDuration,
      backtracking: Boolean,
      minSlice: Int,
      maxSlice: Int): String = {

    def maxDbTimestampParamCondition =
      if (maxDbTimestampParam) s"AND db_timestamp < ?" else ""

    def behindCurrentTimeIntervalCondition =
      if (behindCurrentTime > Duration.Zero)
        s"AND db_timestamp < transaction_timestamp() - interval '${behindCurrentTime.toMillis} milliseconds'"
      else ""

    val selectColumns =
      if (backtracking)
        "SELECT persistence_id, revision, db_timestamp, statement_timestamp() AS read_db_timestamp, state_ser_id "
      else
        "SELECT persistence_id, revision, db_timestamp, statement_timestamp() AS read_db_timestamp, state_ser_id, state_ser_manifest, state_payload "

    sql"""
      $selectColumns
      FROM $table
      WHERE entity_type = ?
      AND ${sliceCondition(minSlice, maxSlice)}
      AND db_timestamp >= ? $maxDbTimestampParamCondition $behindCurrentTimeIntervalCondition
      ORDER BY db_timestamp, revision
      LIMIT ?"""
  }

  def readState(persistenceId: String): Future[Option[SerializedStateRow]] = {
    val entityType = PersistenceId.extractEntityType(persistenceId)
    r2dbcExecutor.selectOne(s"select [$persistenceId]")(
      connection =>
        connection
          .createStatement(selectStateSql(entityType))
          .bind(0, persistenceId),
      row =>
        SerializedStateRow(
          persistenceId = persistenceId,
          revision = row.get[java.lang.Long]("revision", classOf[java.lang.Long]),
          dbTimestamp = row.get("db_timestamp", classOf[Instant]),
          readDbTimestamp = Instant.EPOCH, // not needed here
          getPayload(row),
          serId = row.get[Integer]("state_ser_id", classOf[Integer]),
          serManifest = EmptyValues.string(row, "state_ser_manifest"),
          tags = Set.empty // tags not fetched in queries (yet)
        ))
  }

  private def getPayload(row: Row): Option[Array[Byte]] = {
    val serId = row.get("state_ser_id", classOf[Integer])
    val rowPayload = row.getPayload("state_payload")
    if (serId == 0 && (rowPayload == null || util.Arrays.equals(statePayloadCodec.nonePayload, rowPayload)))
      None // delete marker
    else if (rowPayload == null)
      Some(Array.emptyByteArray) // Oracle stores an empty payload as NULL
    else
      Some(rowPayload)
  }

  /**
   * Revision 1 is inserted, and must be rejected if there already is a row for the persistence id. The primary key only
   * does that for any existing revision if it is `persistence_id`. In tables that were created before 2.0.0 it is
   * `persistence_id, revision`, and the insert of a stale writer would add a second row if the state has been updated.
   */
  private def rejectIfExists(entityType: String, persistenceId: String, message: => String): Future[Done] =
    r2dbcExecutor
      .selectOne(s"select revision [$persistenceId]")(
        _.createStatement(selectRevisionSql(entityType)).bind(0, persistenceId),
        row => row.get[java.lang.Long]("revision", classOf[java.lang.Long]))
      .flatMap {
        case None    => FutureDone
        case Some(_) => Future.failed(new IllegalStateException(message))
      }

  private def changeLogHint(entityType: String, changeEvent: Option[SerializedJournalRow]): String =
    (if (changeEvent.isDefined) " with change event" else "") +
    (if (changeHandlers.contains(entityType)) " with change handler" else "")

  /**
   * Write the change event and call the change handler, in the transaction of the given connection, if the state was
   * changed.
   *
   * @return the timestamp of the change event, if any
   */
  private def writeChangeEventAndCallChangeHandler(
      connection: Connection,
      updatedRows: Long,
      entityType: String,
      change: => DurableStateChange[Any],
      changeEvent: Option[SerializedJournalRow]): Future[Option[Instant]] = {
    if (updatedRows == 1)
      for {
        changeEventTimestamp <- changeEvent match {
          case Some(event) => journalDao.writeEventInTx(event, connection).map(Some(_))
          case None        => FutureInstantNone
        }
        _ <- changeHandlers.get(entityType) match {
          case Some(handler) => processChange(handler, connection, change)
          case None          => FutureDone
        }
      } yield changeEventTimestamp
    else
      FutureInstantNone
  }

  /**
   * @param changeEvent
   *   written to the journal in the same transaction
   * @return
   *   the timestamp of the change event, if any
   */
  def upsertState(
      state: SerializedStateRow,
      value: Any,
      changeEvent: Option[SerializedJournalRow] = None): Future[Option[Instant]] = {
    require(state.revision > 0)

    var bindIdx = 0
    def getAndIncIndex(): Int = {
      val i = bindIdx
      bindIdx += 1
      i
    }

    def bindAdditionalColumns(
        stmt: Statement,
        additionalBindings: IndexedSeq[EvaluatedAdditionalColumnBindings]): Statement = {
      additionalBindings.foreach {
        case EvaluatedAdditionalColumnBindings(_, AdditionalColumn.BindValue(v)) =>
          stmt.bind(getAndIncIndex(), v)
        case EvaluatedAdditionalColumnBindings(col, AdditionalColumn.BindNull) =>
          stmt.bindNull(getAndIncIndex(), col.fieldClass)
        case EvaluatedAdditionalColumnBindings(_, AdditionalColumn.Skip) =>
      }
      stmt
    }

    def change =
      new UpdatedDurableState[Any](state.persistenceId, state.revision, value, NoOffset, EmptyDbTimestamp.toEpochMilli)

    val entityType = PersistenceId.extractEntityType(state.persistenceId)
    def changeHint = changeLogHint(entityType, changeEvent)

    val result: Future[(Long, Option[Instant])] = {
      val additionalBindings = additionalColumns.get(entityType) match {
        case None          => Vector.empty[EvaluatedAdditionalColumnBindings]
        case Some(columns) =>
          val slice = persistenceExt.sliceForPersistenceId(state.persistenceId)
          val upsert = AdditionalColumn.Upsert(state.persistenceId, entityType, slice, state.revision, value)
          columns.map(c => EvaluatedAdditionalColumnBindings(c, c.bind(upsert)))
      }

      if (state.revision == 1) {
        val slice = persistenceExt.sliceForPersistenceId(state.persistenceId)

        def insertStatement(connection: Connection): Statement = {
          val stmt = connection
            .createStatement(insertStateSql(entityType, additionalBindings))
            .bind(getAndIncIndex(), slice)
            .bind(getAndIncIndex(), entityType)
            .bind(getAndIncIndex(), state.persistenceId)
            .bind(getAndIncIndex(), state.revision)
            .bind(getAndIncIndex(), state.serId)
            .bind(getAndIncIndex(), state.serManifest)
            .bindPayloadOption(getAndIncIndex(), state.payload)
          bindTagsForWrite(stmt, state.tags, getAndIncIndex())
          bindAdditionalColumns(stmt, additionalBindings)
        }

        def alreadyExists =
          s"Insert failed: durable state for persistence id [${state.persistenceId}] already exists"

        def recoverDataIntegrityViolation[A](f: Future[A]): Future[A] =
          f.recoverWith { case _: R2dbcDataIntegrityViolationException =>
            Future.failed(new IllegalStateException(alreadyExists))
          }

        def insert(): Future[(Long, Option[Instant])] =
          if (changeEvent.isEmpty && !changeHandlers.contains(entityType))
            recoverDataIntegrityViolation(r2dbcExecutor.updateOne(s"insert [${state.persistenceId}]")(insertStatement))
              .map(_ -> None)(ExecutionContext.parasitic)
          else
            r2dbcExecutor.withConnection(s"insert [${state.persistenceId}]$changeHint") { connection =>
              for {
                updatedRows <- recoverDataIntegrityViolation(R2dbcExecutor.updateOneInTx(insertStatement(connection)))
                changeEventTimestamp <- writeChangeEventAndCallChangeHandler(
                  connection,
                  updatedRows,
                  entityType,
                  change,
                  changeEvent)
              } yield (updatedRows, changeEventTimestamp)
            }

        rejectIfExists(entityType, state.persistenceId, alreadyExists).flatMap(_ => insert())
      } else {
        val previousRevision = state.revision - 1

        def updateStatement(connection: Connection): Statement = {
          val stmt = connection
            .createStatement(updateStateSql(entityType, updateTags = true, additionalBindings))
            .bind(getAndIncIndex(), state.revision)
            .bind(getAndIncIndex(), state.serId)
            .bind(getAndIncIndex(), state.serManifest)
            .bindPayloadOption(getAndIncIndex(), state.payload)
          bindTagsForWrite(stmt, state.tags, getAndIncIndex())
          bindAdditionalColumns(stmt, additionalBindings)

          if (settings.dbTimestampMonotonicIncreasing) {
            if (settings.durableStateAssertSingleWriter)
              stmt
                .bind(getAndIncIndex(), state.persistenceId)
                .bind(getAndIncIndex(), previousRevision)
            else
              stmt
                .bind(getAndIncIndex(), state.persistenceId)
          } else {
            stmt
              .bind(getAndIncIndex(), state.persistenceId)
              .bind(getAndIncIndex(), previousRevision)
              .bind(getAndIncIndex(), state.persistenceId)

            if (settings.durableStateAssertSingleWriter)
              stmt.bind(getAndIncIndex(), previousRevision)
            else
              stmt
          }
        }

        if (changeEvent.isEmpty && !changeHandlers.contains(entityType))
          r2dbcExecutor.updateOne(s"update [${state.persistenceId}]")(updateStatement)
            .map(_ -> None)(ExecutionContext.parasitic)
        else
          r2dbcExecutor.withConnection(s"update [${state.persistenceId}]$changeHint") { connection =>
            for {
              updatedRows <- R2dbcExecutor.updateOneInTx(updateStatement(connection))
              changeEventTimestamp <- writeChangeEventAndCallChangeHandler(
                connection,
                updatedRows,
                entityType,
                change,
                changeEvent)
            } yield (updatedRows, changeEventTimestamp)
          }
      }
    }

    result.map { case (updatedRows, changeEventTimestamp) =>
      if (updatedRows != 1)
        throw new IllegalStateException(
          s"Update failed: durable state for persistence id [${state.persistenceId}] could not be updated to revision [${state.revision}]")
      else {
        log.debug("Updated durable state for persistenceId [{}] to revision [{}]", state.persistenceId, state.revision)
        changeEventTimestamp
      }
    }
  }

  private def processChange(
      handler: ChangeHandler[Any],
      connection: Connection,
      change: DurableStateChange[Any]): Future[Done] = {
    val session = new R2dbcSession(connection)

    def excMessage(cause: Throwable): String = {
      val (changeType, revision) = change match {
        case upd: UpdatedDurableState[?] => "update" -> upd.revision
        case del: DeletedDurableState[?] => "delete" -> del.revision
      }
      s"Change handler $changeType failed for [${change.persistenceId}] revision [$revision], due to ${cause.getMessage}"
    }

    try handler.process(session, change).recoverWith { case NonFatal(cause) =>
        Future.failed[Done](new ChangeHandlerException(excMessage(cause), cause))
      }
    catch {
      case NonFatal(cause) => throw new ChangeHandlerException(excMessage(cause), cause)
    }
  }

  /**
   * @param changeEvent
   *   written to the journal in the same transaction, but not for a hard delete (revision 0)
   * @return
   *   the timestamp of the change event, if any
   */
  def deleteState(
      persistenceId: String,
      revision: Long,
      changeEvent: Option[SerializedJournalRow] = None): Future[Option[Instant]] = {
    if (revision == 0) {
      hardDeleteState(persistenceId).map(_ => None)(ExecutionContext.parasitic)
    } else {
      val result: Future[(Long, Option[Instant])] = {
        val entityType = PersistenceId.extractEntityType(persistenceId)
        def change =
          new DeletedDurableState[Any](persistenceId, revision, NoOffset, EmptyDbTimestamp.toEpochMilli)
        if (revision == 1) {
          val slice = persistenceExt.sliceForPersistenceId(persistenceId)

          def insertDeleteMarkerStatement(connection: Connection): Statement = {
            val stmt = connection
              .createStatement(
                insertStateSql(entityType, Vector.empty)
              ) // FIXME should the additional columns be cleared (null)? Then they must allow NULL
              .bind(0, slice)
              .bind(1, entityType)
              .bind(2, persistenceId)
              .bind(3, revision)
              .bind(4, 0)
              .bind(5, "")
              .bindPayloadOption(6, None)
            bindTagsForWrite(stmt, Set.empty, 7)
          }

          def alreadyExists =
            s"Insert delete marker with revision 1 failed: durable state for persistence id [$persistenceId] already exists"

          def recoverDataIntegrityViolation[A](f: Future[A]): Future[A] =
            f.recoverWith { case _: R2dbcDataIntegrityViolationException =>
              Future.failed(new IllegalStateException(alreadyExists))
            }

          rejectIfExists(entityType, persistenceId, alreadyExists).flatMap { _ =>
            r2dbcExecutor.withConnection(
              s"insert delete marker [$persistenceId]${changeLogHint(entityType, changeEvent)}") { connection =>
              for {
                updatedRows <- recoverDataIntegrityViolation(
                  R2dbcExecutor.updateOneInTx(insertDeleteMarkerStatement(connection)))
                changeEventTimestamp <- writeChangeEventAndCallChangeHandler(
                  connection,
                  updatedRows,
                  entityType,
                  change,
                  changeEvent)
              } yield (updatedRows, changeEventTimestamp)
            }
          }

        } else {
          val previousRevision = revision - 1

          def updateStatement(connection: Connection): Statement = {
            val stmt = connection
              .createStatement(
                updateStateSql(entityType, updateTags = false, Vector.empty)
              ) // FIXME should the additional columns be cleared (null)? Then they must allow NULL
              .bind(0, revision)
              .bind(1, 0)
              .bind(2, "")
              .bindPayloadOption(3, None)

            if (settings.dbTimestampMonotonicIncreasing) {
              if (settings.durableStateAssertSingleWriter)
                stmt
                  .bind(4, persistenceId)
                  .bind(5, previousRevision)
              else
                stmt
                  .bind(4, persistenceId)
            } else {
              stmt
                .bind(4, persistenceId)
                .bind(5, previousRevision)
                .bind(6, persistenceId)

              if (settings.durableStateAssertSingleWriter)
                stmt.bind(7, previousRevision)
              else
                stmt
            }
          }

          r2dbcExecutor.withConnection(s"delete [$persistenceId]${changeLogHint(entityType, changeEvent)}") {
            connection =>
              for {
                updatedRows <- R2dbcExecutor.updateOneInTx(updateStatement(connection))
                changeEventTimestamp <- writeChangeEventAndCallChangeHandler(
                  connection,
                  updatedRows,
                  entityType,
                  change,
                  changeEvent)
              } yield (updatedRows, changeEventTimestamp)
          }
        }
      }

      result.map { case (updatedRows, changeEventTimestamp) =>
        if (updatedRows != 1)
          throw new IllegalStateException(
            s"Delete failed: durable state for persistence id [$persistenceId] could not be updated to revision [$revision]")
        else {
          log.debug("Deleted durable state for persistenceId [{}] to revision [{}]", persistenceId, revision)
          changeEventTimestamp
        }
      }

    }
  }

  private def hardDeleteState(persistenceId: String): Future[Long] = {
    val entityType = PersistenceId.extractEntityType(persistenceId)

    val changeHandler = changeHandlers.get(entityType)
    val changeHandlerHint = changeHandler.map(_ => " with change handler").getOrElse("")

    val result =
      r2dbcExecutor.withConnection(s"hard delete [$persistenceId]$changeHandlerHint") { connection =>
        for {
          updatedRows <- R2dbcExecutor.updateOneInTx(
            connection
              .createStatement(hardDeleteStateSql(entityType))
              .bind(0, persistenceId))
          _ <- changeHandler match {
            case None          => FutureDone
            case Some(handler) =>
              if (updatedRows == 1) {
                val change = new DeletedDurableState[Any](persistenceId, 0L, NoOffset, EmptyDbTimestamp.toEpochMilli)
                processChange(handler, connection, change)
              } else
                FutureDone
          }
        } yield updatedRows
      }

    if (log.isDebugEnabled())
      result.foreach(_ => log.debug("Hard deleted durable state for persistenceId [{}]", persistenceId))

    result
  }

  override def currentDbTimestamp(): Future[Instant] = {
    r2dbcExecutor
      .selectOne("select current db timestamp")(
        connection => connection.createStatement(currentDbTimestampSql),
        row => row.get("db_timestamp", classOf[Instant]))
      .map {
        case Some(time) => time
        case None       => throw new IllegalStateException(s"Expected one row for: $currentDbTimestampSql")
      }
  }

  override def rowsBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      fromTimestamp: Instant,
      toTimestamp: Option[Instant],
      behindCurrentTime: FiniteDuration,
      backtracking: Boolean): Source[SerializedStateRow, NotUsed] = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    val result = r2dbcExecutor.select(s"select stateBySlices [$minSlice - $maxSlice]")(
      connection => {
        val stmt = connection
          .createStatement(
            stateBySlicesRangeSql(
              table,
              maxDbTimestampParam = toTimestamp.isDefined,
              behindCurrentTime,
              backtracking,
              minSlice,
              maxSlice))
          .bind(0, entityType)
          .bind(1, fromTimestamp)
        toTimestamp match {
          case Some(until) =>
            stmt.bind(2, until)
            stmt.bind(3, settings.bufferSize)
          case None =>
            stmt.bind(2, settings.bufferSize)
        }
        stmt
      },
      row =>
        if (backtracking) {
          val serId = row.get("state_ser_id", classOf[Integer])
          // would have been better with an explicit deleted column as in the journal table,
          // but not worth the schema change
          val isDeleted = serId == 0

          SerializedStateRow(
            persistenceId = row.get("persistence_id", classOf[String]),
            revision = row.get[java.lang.Long]("revision", classOf[java.lang.Long]),
            dbTimestamp = row.get("db_timestamp", classOf[Instant]),
            readDbTimestamp = row.get("read_db_timestamp", classOf[Instant]),
            // payload = null => lazy loaded for backtracking (ugly, but not worth changing UpdatedDurableState in Akka)
            // payload = None => DeletedDurableState (no lazy loading)
            payload = if (isDeleted) None else null,
            serId = 0,
            serManifest = "",
            tags = Set.empty // tags not fetched in queries (yet)
          )
        } else
          SerializedStateRow(
            persistenceId = row.get("persistence_id", classOf[String]),
            revision = row.get[java.lang.Long]("revision", classOf[java.lang.Long]),
            dbTimestamp = row.get("db_timestamp", classOf[Instant]),
            readDbTimestamp = row.get("read_db_timestamp", classOf[Instant]),
            payload = getPayload(row),
            serId = row.get[Integer]("state_ser_id", classOf[Integer]),
            serManifest = EmptyValues.string(row, "state_ser_manifest"),
            tags = Set.empty // tags not fetched in queries (yet)
          ))

    if (log.isDebugEnabled)
      result.foreach(rows =>
        log.debug("Read [{}] durable states from slices [{} - {}]", rows.size: java.lang.Integer,
          minSlice: java.lang.Integer,
          maxSlice: java.lang.Integer))

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

  def persistenceIds(entityType: String, afterId: Option[String], limit: Long): Source[String, NotUsed] = {
    val table = settings.getDurableStateTableWithSchema(entityType)
    val likePattern = Sql.literalLikePrefix(entityType + PersistenceId.DefaultSeparator)
    val result = r2dbcExecutor.select(s"select persistenceIds by entity type")(
      connection =>
        afterId match {
          case Some(after) =>
            connection
              .createStatement(persistenceIdsForEntityTypeAfterSql(table))
              .bind(0, likePattern)
              .bind(1, after)
              .bind(2, limit)
          case None =>
            connection
              .createStatement(persistenceIdsForEntityTypeSql(table))
              .bind(0, likePattern)
              .bind(1, limit)
        },
      row => row.get("persistence_id", classOf[String]))

    if (log.isDebugEnabled)
      result.foreach(rows => log.debug("Read [{}] persistence ids by entity type [{}]", rows.size, entityType))

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

  def persistenceIds(afterId: Option[String], limit: Long): Source[String, NotUsed] = {
    if (settings.durableStateTableByEntityTypeWithSchema.isEmpty)
      persistenceIdsFromTable(afterId, limit, stateTable)
    else {
      def readFromCustomTables(
          acc: IndexedSeq[String],
          remainingTables: Vector[String]): Future[IndexedSeq[String]] = {
        if (acc.size >= limit) {
          Future.successful(acc)
        } else if (remainingTables.isEmpty) {
          Future.successful(acc)
        } else {
          readPersistenceIds(afterId, limit, remainingTables.head).flatMap { ids =>
            readFromCustomTables(acc ++ ids, remainingTables.tail)
          }
        }
      }

      val customTables = settings.durableStateTableByEntityTypeWithSchema.toVector.sortBy(_._1).map(_._2)
      val ids = for {
        fromDefaultTable <- readPersistenceIds(afterId, limit, stateTable)
        fromCustomTables <- readFromCustomTables(Vector.empty, customTables)
      } yield {
        (fromDefaultTable ++ fromCustomTables).sorted
      }

      Source.futureSource(ids.map(Source(_))).take(limit).mapMaterializedValue(_ => NotUsed)
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] def persistenceIdsFromTable(
      afterId: Option[String],
      limit: Long,
      table: String): Source[String, NotUsed] = {
    val result = readPersistenceIds(afterId, limit, table)

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

  private def readPersistenceIds(
      afterId: Option[String],
      limit: Long,
      table: String): Future[IndexedSeq[String]] = {
    val result = r2dbcExecutor.select(s"select persistenceIds")(
      connection =>
        afterId match {
          case Some(after) =>
            connection
              .createStatement(allPersistenceIdsAfterSql(table))
              .bind(0, after)
              .bind(1, limit)
          case None =>
            connection
              .createStatement(allPersistenceIdsSql(table))
              .bind(0, limit)
        },
      row => row.get("persistence_id", classOf[String]))

    if (log.isDebugEnabled)
      result.foreach(rows => log.debug("Read [{}] persistence ids", rows.size))
    result
  }

  /**
   * Counts for a bucket may become inaccurate when existing durable state entities are updated since the timestamp is
   * changed.
   */
  def countBucketsMayChange: Boolean = true

  override def countBuckets(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      fromTimestamp: Instant,
      limit: Int): Future[Seq[Bucket]] = {

    val toTimestamp = {
      val now = InstantFactory.now() // not important to use database time
      if (fromTimestamp == Instant.EPOCH)
        now
      else {
        // max buckets, just to have some upper bound
        val t = fromTimestamp.plusSeconds(Buckets.BucketDurationSeconds * limit + Buckets.BucketDurationSeconds)
        if (t.isAfter(now)) now else t
      }
    }

    val table = settings.getDurableStateTableWithSchema(entityType)
    val result = r2dbcExecutor.select(s"select bucket counts [$minSlice - $maxSlice]")(
      connection =>
        connection
          .createStatement(selectBucketsSql(table, minSlice, maxSlice))
          .bind(0, entityType)
          .bind(1, fromTimestamp)
          .bind(2, toTimestamp)
          .bind(3, limit),
      row => {
        val bucketStartEpochSeconds = row.get[java.lang.Long]("bucket", classOf[java.lang.Long]) * 10
        val count = row.get[java.lang.Long]("count", classOf[java.lang.Long])
        Bucket(bucketStartEpochSeconds, count)
      })

    if (log.isDebugEnabled)
      result.foreach(rows =>
        log.debug("Read [{}] bucket counts from slices [{} - {}]", rows.size: java.lang.Integer,
          minSlice: java.lang.Integer,
          maxSlice: java.lang.Integer))

    result

  }
}

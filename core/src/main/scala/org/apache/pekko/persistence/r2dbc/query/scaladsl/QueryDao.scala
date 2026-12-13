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

package org.apache.pekko.persistence.r2dbc.query.scaladsl

import java.time.Instant
import java.util.UUID

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.concurrent.duration.FiniteDuration

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalApi
import pekko.persistence.r2dbc.ConnectionFactoryProvider
import pekko.persistence.r2dbc.ConnectionFactorySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.internal.BySliceQuery
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets.Bucket
import pekko.persistence.r2dbc.internal.EmptyValues
import pekko.persistence.r2dbc.internal.EventsByPersistenceIdDao
import pekko.persistence.r2dbc.internal.HighestSequenceNrDao
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichRow
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.internal.Sql
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.internal.h2.H2Connections
import pekko.persistence.r2dbc.internal.mariadb.MariaDBConnections
import pekko.persistence.r2dbc.journal.JournalDao
import pekko.persistence.r2dbc.journal.JournalDao.SerializedJournalRow
import pekko.persistence.r2dbc.query.scaladsl.h2.H2QueryDao
import pekko.persistence.r2dbc.query.scaladsl.mysql.MySQLQueryDao
import pekko.persistence.r2dbc.query.scaladsl.oracle.OracleQueryDao
import pekko.persistence.r2dbc.snapshot.PinnedSnapshotBootstrap
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Source

import org.slf4j.Logger
import org.slf4j.LoggerFactory

import com.typesafe.config.Config

object QueryDao {
  val log: Logger = LoggerFactory.getLogger(classOf[QueryDao])

  private def setFromDb[T](array: Array[T]): Set[T] = array match {
    case null    => Set.empty[T]
    case entries => entries.toSet
  }

  /** PostgreSQL local prototype. Normal query construction and SQL do not change. */
  private[r2dbc] def forPinnedSnapshots(
      settings: QuerySettings,
      config: Config,
      generation: UUID)(implicit system: ActorSystem[?], ec: ExecutionContext): QueryDao = {
    require(settings.dialect == Dialect.Postgres, "Pinned snapshot prototype requires PostgreSQL")
    val connectionFactoryConfig = config.withFallback(system.settings.config).getConfig(settings.useConnectionFactory)
    val factory = ConnectionFactoryProvider(system).connectionFactoryFor(settings.useConnectionFactory, config)
    val closeCallsExceeding = ConnectionFactorySettings.closeCallsExceeding(connectionFactoryConfig)
    val rows = PinnedSnapshotBootstrap.tableName(settings.schema, PinnedSnapshotBootstrap.rowTable)
    new QueryDao(settings, factory, closeCallsExceeding) {
      override protected val pinnedSliceGeneration: Option[UUID] = Some(generation)

      override protected def sliceExtraCondition: String =
        s""" AND NOT EXISTS (SELECT 1 FROM $rows pinned
           |WHERE pinned.generation = ? AND pinned.persistence_id = $journalTable.persistence_id
           |  AND pinned.seq_nr >= $journalTable.seq_nr)""".stripMargin

      // Coverage is fixed for the generation, but uncovered journal rows can be removed by regular retention.
      override def countBucketsMayChange: Boolean = true

      override def replaceBucketEstimatesOnRefresh: Boolean = true
    }
  }

  def fromConfig(
      settings: QuerySettings,
      config: Config
  )(implicit system: ActorSystem[?], ec: ExecutionContext): QueryDao = {
    val connectionFactoryConfig = config.withFallback(system.settings.config).getConfig(settings.useConnectionFactory)
    MariaDBConnections.requireMatchingDialect(settings.dialect, connectionFactoryConfig)
    val connectionFactory =
      ConnectionFactoryProvider(system).connectionFactoryFor(settings.useConnectionFactory, config)
    val closeCallsExceeding = ConnectionFactorySettings.closeCallsExceeding(connectionFactoryConfig)
    settings.dialect match {
      case Dialect.Postgres | Dialect.Yugabyte =>
        new QueryDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.MySQL | Dialect.MariaDB =>
        new MySQLQueryDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.Oracle =>
        new OracleQueryDao(settings, connectionFactory, closeCallsExceeding)
      case Dialect.H2 =>
        // the query may be used without the journal plugin in the same process
        val tablesConnectionFactory = H2Connections.creatingTables(
          connectionFactory,
          connectionFactoryConfig,
          createSliceIndexes =>
            H2Connections.schemaDdl(settings.schema) ++
            H2Connections.journalTableDdl(settings.journalTableWithSchema, createSliceIndexes))
        new H2QueryDao(settings, tablesConnectionFactory, closeCallsExceeding)(
          H2Connections.executionContext(system, connectionFactoryConfig),
          system)
    }
  }
}

/**
 * INTERNAL API
 */
@InternalApi
private[r2dbc] class QueryDao(val settings: QuerySettings, connectionFactory: ConnectionFactory,
    closeCallsExceeding: Option[FiniteDuration] = None)(
    implicit val ec: ExecutionContext, system: ActorSystem[?]) extends BySliceQuery.Dao[SerializedJournalRow]
    with EventsByPersistenceIdDao with HighestSequenceNrDao {
  import JournalDao.readMetadata
  import QueryDao.log

  implicit protected val dialect: Dialect = settings.dialect
  protected lazy val statementTimestampSql: String = "statement_timestamp()"

  protected val journalTable = settings.journalTableWithSchema
  protected implicit val journalPayloadCodec: PayloadCodec = settings.journalPayloadCodec

  private val currentDbTimestampSql =
    "SELECT transaction_timestamp() AS db_timestamp"

  /**
   * Selects the clock that `behindCurrentTimeIntervalCondition` compares `db_timestamp` with, as `db_timestamp`.
   */
  protected def behindCurrentTimeClockSql: String =
    "SELECT transaction_timestamp() AS db_timestamp"

  protected def selectColumns(backtracking: Boolean): String =
    if (backtracking)
      "SELECT slice, persistence_id, seq_nr, db_timestamp, statement_timestamp() AS read_db_timestamp, tags, event_ser_id, event_ser_manifest "
    else
      "SELECT slice, persistence_id, seq_nr, db_timestamp, statement_timestamp() AS read_db_timestamp, tags, event_ser_id, event_ser_manifest, event_payload, meta_ser_id, meta_ser_manifest, meta_payload "

  protected def entityTypeCondition: String = "entity_type = ?"

  protected def sliceExtraCondition: String = ""
  protected def pinnedSliceGeneration: Option[UUID] = None

  private def bindSliceLimit(statement: Statement, bindIndex: Int, limit: Int): Statement =
    pinnedSliceGeneration match {
      case None             => statement.bind(bindIndex, limit)
      case Some(generation) => statement.bind(bindIndex, generation).bind(bindIndex + 1, limit)
    }

  // A missing generation must fail the live source, never turn "not covered" into a match for every journal row.
  // Hold the generation against retirement through the complete page read, including count and empty pages.
  private def selectSlicePage[A](label: String)(
      statement: Connection => Statement,
      decode: Row => A): Future[IndexedSeq[A]] =
    pinnedSliceGeneration match {
      case None             => r2dbcExecutor.select(label)(statement, decode)
      case Some(generation) =>
        val generations = PinnedSnapshotBootstrap.tableName(settings.schema, PinnedSnapshotBootstrap.generationTable)
        r2dbcExecutor.withConnection(label) { connection =>
          val guard = connection.createStatement(
            s"SELECT generation FROM $generations WHERE generation = $$1 AND acknowledged = total FOR SHARE")
            .bind(0, generation)
          R2dbcExecutor.selectOneInTx(guard, _.get(0, classOf[UUID])).flatMap {
            case Some(_) => R2dbcExecutor.selectInTx(statement(connection), decode)
            case None    =>
              Future.failed(
                new IllegalStateException(s"Unknown or unacknowledged pinned snapshot generation: $generation"))
          }
        }
    }

  protected def toDbTimestampParamCondition(toDbTimestampParam: Boolean): String =
    if (toDbTimestampParam) "AND db_timestamp <= ?" else ""

  protected def behindCurrentTimeIntervalCondition(behindCurrentTime: FiniteDuration): String =
    if (behindCurrentTime > Duration.Zero)
      s"AND db_timestamp < transaction_timestamp() - interval '${behindCurrentTime.toMillis} milliseconds'"
    else ""

  protected def eventsBySlicesRangeSql(
      toDbTimestampParam: Boolean,
      behindCurrentTime: FiniteDuration,
      backtracking: Boolean,
      minSlice: Int,
      maxSlice: Int): String =
    sql"""
      ${selectColumns(backtracking)}
      FROM $journalTable
      WHERE $entityTypeCondition
      AND ${sliceCondition(minSlice, maxSlice)}
      AND db_timestamp >= ? ${toDbTimestampParamCondition(toDbTimestampParam)} ${behindCurrentTimeIntervalCondition(
        behindCurrentTime)}
      AND deleted = false$sliceExtraCondition
      ORDER BY db_timestamp, seq_nr
      LIMIT ?"""

  private def sliceCondition(minSlice: Int, maxSlice: Int): String = {
    settings.dialect match {
      case Dialect.Postgres => s"slice in (${(minSlice to maxSlice).mkString(",")})"
      case _                => s"slice BETWEEN $minSlice AND $maxSlice"
    }
  }

  protected def selectBucketsSql(minSlice: Int, maxSlice: Int): String = {
    sql"""
      SELECT extract(EPOCH from db_timestamp)::BIGINT / 10 AS bucket, count(*) AS count
      FROM $journalTable
      WHERE $entityTypeCondition
      AND ${sliceCondition(minSlice, maxSlice)}
      AND db_timestamp >= ? AND db_timestamp <= ?
      AND deleted = false$sliceExtraCondition
      GROUP BY bucket ORDER BY bucket LIMIT ?
      """
  }

  private val selectTimestampOfEventSql = sql"""
    SELECT db_timestamp FROM $journalTable
    WHERE persistence_id = ? AND seq_nr = ? AND deleted = false"""

  private val selectOneEventSql = sql"""
    SELECT slice, entity_type, db_timestamp, $statementTimestampSql AS read_db_timestamp, event_ser_id, event_ser_manifest, event_payload, meta_ser_id, meta_ser_manifest, meta_payload, tags
    FROM $journalTable
    WHERE persistence_id = ? AND seq_nr = ? AND deleted = false"""

  private val allPersistenceIdsSql =
    sql"SELECT DISTINCT(persistence_id) from $journalTable ORDER BY persistence_id LIMIT ?"

  private val persistenceIdsForEntityTypeSql =
    sql"""
      SELECT DISTINCT(persistence_id) from $journalTable
      WHERE persistence_id LIKE ? ${Sql.LikeEscapeClause}
      ORDER BY persistence_id LIMIT ?"""

  private val allPersistenceIdsAfterSql =
    sql"SELECT DISTINCT(persistence_id) from $journalTable WHERE persistence_id > ? ORDER BY persistence_id LIMIT ?"

  private val persistenceIdsForEntityTypeAfterSql =
    sql"""
      SELECT DISTINCT(persistence_id) from $journalTable
      WHERE persistence_id LIKE ? ${Sql.LikeEscapeClause} AND persistence_id > ?
      ORDER BY persistence_id LIMIT ?"""

  protected val r2dbcExecutor =
    new R2dbcExecutor(connectionFactory, log, settings.logDbCallsExceeding, closeCallsExceeding)(ec, system)

  def currentDbTimestamp(): Future[Instant] = {
    r2dbcExecutor
      .selectOne("select current db timestamp")(
        connection => connection.createStatement(currentDbTimestampSql),
        row => row.get("db_timestamp", classOf[Instant]))
      .map {
        case Some(time) => time
        case None       => throw new IllegalStateException(s"Expected one row for: $currentDbTimestampSql")
      }
  }

  /**
   * The current time of the clock that the `behindCurrentTime` condition of `rowsBySlices` is evaluated with. Always
   * read from the database, also for the dialects where `currentDbTimestamp` is the time of the JVM, because the
   * clocks of the JVM and the database may differ.
   */
  def behindCurrentTimeClock(): Future[Instant] = {
    val clockSql = behindCurrentTimeClockSql
    r2dbcExecutor
      .selectOne("select behind current time clock")(
        connection => connection.createStatement(clockSql),
        row => row.get("db_timestamp", classOf[Instant]))
      .map {
        case Some(time) => time
        case None       => throw new IllegalStateException(s"Expected one row for: $clockSql")
      }
  }

  def rowsBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      fromTimestamp: Instant,
      toTimestamp: Option[Instant],
      behindCurrentTime: FiniteDuration,
      backtracking: Boolean): Source[SerializedJournalRow, NotUsed] = {
    val result = selectSlicePage(s"select eventsBySlices [$minSlice - $maxSlice]")(
      connection => {
        val stmt = connection
          .createStatement(
            eventsBySlicesRangeSql(
              toDbTimestampParam = toTimestamp.isDefined,
              behindCurrentTime,
              backtracking,
              minSlice,
              maxSlice))
          .bind(0, entityType)
          .bind(1, fromTimestamp)
        toTimestamp match {
          case Some(until) =>
            bindSliceLimit(stmt.bind(2, until), 3, settings.bufferSize)
          case None =>
            bindSliceLimit(stmt, 2, settings.bufferSize)
        }
        stmt
      },
      row =>
        if (backtracking)
          SerializedJournalRow(
            slice = row.get[Integer]("slice", classOf[Integer]),
            entityType,
            persistenceId = row.get("persistence_id", classOf[String]),
            seqNr = row.get[java.lang.Long]("seq_nr", classOf[java.lang.Long]),
            dbTimestamp = row.get("db_timestamp", classOf[Instant]),
            readDbTimestamp = row.get("read_db_timestamp", classOf[Instant]),
            payload = None, // lazy loaded for backtracking
            serId = row.get[Integer]("event_ser_id", classOf[Integer]),
            serManifest = EmptyValues.string(row, "event_ser_manifest"),
            writerUuid = "", // not need in this query
            tags = Set.empty, // tags not fetched in backtracking
            metadata = None)
        else
          SerializedJournalRow(
            slice = row.get[Integer]("slice", classOf[Integer]),
            entityType,
            persistenceId = row.get("persistence_id", classOf[String]),
            seqNr = row.get[java.lang.Long]("seq_nr", classOf[java.lang.Long]),
            dbTimestamp = row.get("db_timestamp", classOf[Instant]),
            readDbTimestamp = row.get("read_db_timestamp", classOf[Instant]),
            payload = Some(row.getPayloadOrEmpty("event_payload")),
            serId = row.get[Integer]("event_ser_id", classOf[Integer]),
            serManifest = EmptyValues.string(row, "event_ser_manifest"),
            writerUuid = "", // not need in this query
            tags = tagsFromRow(row),
            metadata = readMetadata(row)))

    if (log.isDebugEnabled)
      result.foreach(rows =>
        log.debug("Read [{}] events from slices [{} - {}]", rows.size: java.lang.Integer, minSlice: java.lang.Integer,
          maxSlice: java.lang.Integer))

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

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

    val result = selectSlicePage(s"select bucket counts [$minSlice - $maxSlice]")(
      connection => {
        // Estimates and actual page queries must see the same scope. Counting covered rows could cap every query
        // before the first surviving event, and an empty result does not advance the BySliceQuery offset.
        val stmt = connection
          .createStatement(selectBucketsSql(minSlice, maxSlice))
          .bind(0, entityType)
          .bind(1, fromTimestamp)
          .bind(2, toTimestamp)
        bindSliceLimit(stmt, 3, limit)
      },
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

  /**
   * Events are append only
   */
  override def countBucketsMayChange: Boolean = false

  def timestampOfEvent(persistenceId: String, seqNr: Long): Future[Option[Instant]] = {
    r2dbcExecutor.selectOne("select timestampOfEvent")(
      connection =>
        connection
          .createStatement(selectTimestampOfEventSql)
          .bind(0, persistenceId)
          .bind(1, seqNr),
      row => row.get("db_timestamp", classOf[Instant]))
  }

  def loadEvent(persistenceId: String, seqNr: Long): Future[Option[SerializedJournalRow]] =
    r2dbcExecutor.selectOne("select one event")(
      connection =>
        connection
          .createStatement(selectOneEventSql)
          .bind(0, persistenceId)
          .bind(1, seqNr),
      row =>
        SerializedJournalRow(
          slice = row.get[Integer]("slice", classOf[Integer]),
          entityType = EmptyValues.string(row, "entity_type"),
          persistenceId,
          seqNr,
          dbTimestamp = row.get("db_timestamp", classOf[Instant]),
          readDbTimestamp = row.get("read_db_timestamp", classOf[Instant]),
          payload = Some(row.getPayloadOrEmpty("event_payload")),
          serId = row.get[Integer]("event_ser_id", classOf[Integer]),
          serManifest = EmptyValues.string(row, "event_ser_manifest"),
          writerUuid = "", // not need in this query
          tags = tagsFromRow(row),
          metadata = readMetadata(row)))

  def persistenceIds(entityType: String, afterId: Option[String], limit: Long): Source[String, NotUsed] = {
    val likePattern = Sql.literalLikePrefix(entityType + PersistenceId.DefaultSeparator)
    val result = r2dbcExecutor.select(s"select persistenceIds by entity type")(
      connection =>
        afterId match {
          case Some(after) =>
            connection
              .createStatement(persistenceIdsForEntityTypeAfterSql)
              .bind(0, likePattern)
              .bind(1, after)
              .bind(2, limit)
          case None =>
            connection
              .createStatement(persistenceIdsForEntityTypeSql)
              .bind(0, likePattern)
              .bind(1, limit)
        },
      row => row.get("persistence_id", classOf[String]))

    if (log.isDebugEnabled)
      result.foreach(rows => log.debug("Read [{}] persistence ids by entity type [{}]", rows.size, entityType))

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

  def persistenceIds(afterId: Option[String], limit: Long): Source[String, NotUsed] = {
    val result = r2dbcExecutor.select(s"select persistenceIds")(
      connection =>
        afterId match {
          case Some(after) =>
            connection
              .createStatement(allPersistenceIdsAfterSql)
              .bind(0, after)
              .bind(1, limit)
          case None =>
            connection
              .createStatement(allPersistenceIdsSql)
              .bind(0, limit)
        },
      row => row.get("persistence_id", classOf[String]))

    if (log.isDebugEnabled)
      result.foreach(rows => log.debug("Read [{}] persistence ids", rows.size))

    Source.futureSource(result.map(Source(_))).mapMaterializedValue(_ => NotUsed)
  }

}

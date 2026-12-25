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

package org.apache.pekko.persistence.r2dbc

import java.util.Locale

import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.annotation.InternalApi
import pekko.annotation.InternalStableApi
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.util.Helpers.toRootLowerCase

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

/**
 * INTERNAL API
 */
@InternalStableApi
sealed trait Dialect

/**
 * INTERNAL API
 */
@InternalStableApi
object Dialect {
  case object Postgres extends Dialect
  case object Yugabyte extends Dialect

  /** @since 1.1.0 */
  case object MySQL extends Dialect

  /** @since 2.0.0 */
  case object MariaDB extends Dialect

  /** @since 2.0.0 */
  case object Oracle extends Dialect

  /** @since 2.0.0 */
  case object H2 extends Dialect

  /** @since 1.1.0 */
  def fromString(value: String): Dialect = {
    toRootLowerCase(value) match {
      case "yugabyte" => Dialect.Yugabyte
      case "postgres" => Dialect.Postgres
      case "mysql"    => Dialect.MySQL
      case "mariadb"  => Dialect.MariaDB
      case "oracle"   => Dialect.Oracle
      case "h2"       => Dialect.H2
      case other      =>
        throw new IllegalArgumentException(
          s"Unknown dialect [$other]. Supported dialects are [yugabyte, postgres, mysql, mariadb, oracle, h2].")
    }
  }
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class JournalSettings(val config: Config) extends ConnectionSettings with UseConnnectionFactory with BufferSize
    with JournalPublishEvents with DbTimestampMonotonicIncreasing with UseAppTimestamp {

  val journalTable: String = config.getString("table")
  val journalTableWithSchema: String = schema.map(_ + ".").getOrElse("") + journalTable

  val journalPayloadCodec: PayloadCodec =
    if (useJsonPayload("payload-column-type")) PayloadCodec.JsonCodec else PayloadCodec.ByteArrayCodec
}

/**
 * INTERNAL API
 */
@InternalStableApi
object JournalSettings {
  def apply(config: Config): JournalSettings =
    new JournalSettings(config)
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class SnapshotSettings(val config: Config) extends ConnectionSettings with UseConnnectionFactory
    with BufferSize {

  val snapshotsTable: String = config.getString("table")
  val snapshotsTableWithSchema: String = schema.map(_ + ".").getOrElse("") + snapshotsTable

  val snapshotPayloadCodec: PayloadCodec =
    if (useJsonPayload("payload-column-type")) PayloadCodec.JsonCodec else PayloadCodec.ByteArrayCodec

  /**
   * When enabled the timestamp and tags of the corresponding event are stored with the snapshot, which is needed by
   * the queries that use snapshots as starting points.
   */
  val startFromSnapshotEnabled: Boolean = config.getBoolean("start-from-snapshot.enabled")

  val journalTable: String = config.getString("journal-table")
  val journalTableWithSchema: String = schema.map(_ + ".").getOrElse("") + journalTable
}

/**
 * INTERNAL API
 */
@InternalStableApi
object SnapshotSettings {
  def apply(config: Config): SnapshotSettings =
    new SnapshotSettings(config)
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class StateSettings(val config: Config) extends ConnectionSettings with UseConnnectionFactory with BufferSize
    with RefreshInterval with BySliceQuerySettings with DbTimestampMonotonicIncreasing with PersistenceIdsQuerySettings
    with UseAppTimestamp {

  val durableStateTable: String = config.getString("table")
  val durableStateTableWithSchema: String = schema.map(_ + ".").getOrElse("") + durableStateTable

  val durableStateAssertSingleWriter: Boolean = config.getBoolean("assert-single-writer")

  val durableStatePayloadCodec: PayloadCodec =
    if (useJsonPayload("payload-column-type")) PayloadCodec.JsonCodec else PayloadCodec.ByteArrayCodec

  private val durableStateTableByEntityType: Map[String, String] = {
    val cfg = config.getConfig("custom-table")
    cfg.root.unwrapped.asScala.toMap.map { case (k, v) => k -> v.toString }
  }

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] val durableStateTableByEntityTypeWithSchema: Map[String, String] =
    durableStateTableByEntityType.map { case (entityType, table) =>
      entityType -> (schema.map(_ + ".").getOrElse("") + table)
    }

  def getDurableStateTable(entityType: String): String =
    durableStateTableByEntityType.getOrElse(entityType, durableStateTable)

  def getDurableStateTableWithSchema(entityType: String): String =
    durableStateTableByEntityTypeWithSchema.getOrElse(entityType, durableStateTableWithSchema)

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] val durableStateAdditionalColumnClasses: Map[String, IndexedSeq[String]] = {
    val cfg = config.getConfig("additional-columns")
    cfg.root.unwrapped.asScala.toMap.map {
      case (k, v: java.util.List[?]) => k -> v.iterator.asScala.map(_.toString).toVector
      case (k, v)                    => k -> Vector(v.toString)
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] val durableStateChangeHandlerClasses: Map[String, String] = {
    val cfg = config.getConfig("change-handler")
    cfg.root.unwrapped.asScala.toMap.map { case (k, v) => k -> v.toString }
  }

  /**
   * INTERNAL API: settings for writing change events to the journal table. The change events are written with the
   * connection of the durable state store, so everything but the journal specific settings is the same.
   */
  @InternalApi private[pekko] lazy val changeEventJournalSettings: JournalSettings =
    JournalSettings(
      ConfigFactory
        .parseMap(
          Map[String, Any](
            "table" -> config.getString("journal-table"),
            "payload-column-type" -> config.getString("journal-payload-column-type"),
            "publish-events" -> config.getBoolean("journal-publish-events")).asJava)
        .withFallback(config))
}

/**
 * INTERNAL API
 */
@InternalStableApi
object StateSettings {
  def apply(config: Config): StateSettings =
    new StateSettings(config)
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class QuerySettings(val config: Config) extends ConnectionSettings with UseConnnectionFactory with BufferSize
    with RefreshInterval with BySliceQuerySettings with JournalPublishEvents with PersistenceIdsQuerySettings {

  val journalTable: String = config.getString("table")
  val journalTableWithSchema: String = schema.map(_ + ".").getOrElse("") + journalTable

  val deduplicateCapacity: Int = config.getInt("deduplicate-capacity")

  // not required, for a query config that is defined without the reference.conf as fallback
  val backtrackingProgressWhenIdle: Boolean =
    config.hasPath("backtracking-progress-when-idle") && config.getBoolean("backtracking-progress-when-idle")

  val journalPayloadCodec: PayloadCodec =
    if (useJsonPayload("payload-column-type")) PayloadCodec.JsonCodec else PayloadCodec.ByteArrayCodec

  val startFromSnapshotEnabled: Boolean = config.getBoolean("start-from-snapshot.enabled")

  val snapshotsTable: String = config.getString("snapshot-table")
  val snapshotsTableWithSchema: String = schema.map(_ + ".").getOrElse("") + snapshotsTable

  /**
   * INTERNAL API: settings for reading the snapshot table from the queries that use snapshots as starting points
   */
  @InternalApi private[pekko] lazy val snapshotSettings: SnapshotSettings =
    SnapshotSettings(
      ConfigFactory
        .parseMap(
          Map[String, Any](
            "table" -> snapshotsTable,
            "payload-column-type" -> config.getString("snapshot-payload-column-type"),
            "start-from-snapshot.enabled" -> startFromSnapshotEnabled,
            "journal-table" -> journalTable,
            // with H2, the query creates the snapshot table, like the journal table, but the additional-init
            // belongs to the snapshot plugin
            "h2.additional-init" -> "").asJava)
        .withFallback(config))
}

/**
 * INTERNAL API
 */
@InternalStableApi
object QuerySettings {
  def apply(config: Config): QuerySettings =
    new QuerySettings(config)
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait ConnectionSettings {
  def config: Config

  val dialect: Dialect = Dialect.fromString(config.getString("dialect"))

  val schema: Option[String] = Option(config.getString("schema")).filterNot(_.trim.isEmpty)

  val logDbCallsExceeding: FiniteDuration =
    config.getString("log-db-calls-exceeding").toLowerCase(Locale.ROOT) match {
      case "off" => -1.millis
      case _     => config.getDuration("log-db-calls-exceeding").toScala
    }

  protected def useJsonPayload(configKey: String): Boolean =
    config.getString(configKey).toUpperCase(Locale.ROOT) match {
      case "BYTEA"          => false
      case "JSONB" | "JSON" => true
      case t                =>
        throw new IllegalStateException(
          s"Expected $configKey to be one of 'BYTEA', 'JSON' or 'JSONB' but found '$t'")
    }
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait JournalPublishEvents {
  def config: Config

  val journalPublishEvents: Boolean = config.getBoolean("publish-events")
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait DbTimestampMonotonicIncreasing {
  def config: Config

  val dbTimestampMonotonicIncreasing: Boolean = config.getBoolean("db-timestamp-monotonic-increasing")
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait UseAppTimestamp {
  def config: Config

  /**
   * INTERNAL API: generate timestamps in the application instead of in the database. Required by the H2, MySQL,
   * MariaDB and Oracle dialects and by the batched journal.
   */
  @InternalApi private[pekko] val useAppTimestamp: Boolean = config.getBoolean("use-app-timestamp")
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait BufferSize {
  def config: Config

  val bufferSize: Int = config.getInt("buffer-size")
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait RefreshInterval {
  def config: Config

  val refreshInterval: FiniteDuration = config.getDuration("refresh-interval").toScala
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait BySliceQuerySettings {
  def config: Config

  val behindCurrentTime: FiniteDuration = config.getDuration("behind-current-time").toScala
  val backtrackingEnabled: Boolean = config.getBoolean("backtracking.enabled")
  val backtrackingWindow: FiniteDuration = config.getDuration("backtracking.window").toScala
  val backtrackingBehindCurrentTime: FiniteDuration = config.getDuration("backtracking.behind-current-time").toScala
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait PersistenceIdsQuerySettings {
  def config: Config

  val persistenceIdsBufferSize: Int = config.getInt("persistence-ids.buffer-size")
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class ConnectionFactorySettings(config: Config) {

  val urlOption: Option[String] =
    Option(config.getString("url"))
      .filter(_.trim.nonEmpty)

  val driver: String = config.getString("driver")
  val host: String = config.getString("host")
  val port: Int = config.getInt("port")
  val user: String = config.getString("user")
  val password: String = config.getString("password")
  val database: String = config.getString("database")

  val sslEnabled: Boolean = config.getBoolean("ssl.enabled")
  val sslMode: String = config.getString("ssl.mode")
  val sslRootCert: String = config.getString("ssl.root-cert")
  val sslCert: String = config.getString("ssl.cert")
  val sslKey: String = config.getString("ssl.key")
  val sslPassword: String = config.getString("ssl.password")

  val initialSize: Int = config.getInt("initial-size")
  val maxSize: Int = config.getInt("max-size")
  val maxIdleTime: FiniteDuration = config.getDuration("max-idle-time").toScala
  val maxLifeTime: FiniteDuration = config.getDuration("max-life-time").toScala

  val connectTimeout: FiniteDuration = config.getDuration("connect-timeout").toScala
  val acquireTimeout: FiniteDuration = config.getDuration("acquire-timeout").toScala
  val acquireRetry: Int = config.getInt("acquire-retry")

  val validationQuery: String = config.getString("validation-query")

  val statementCacheSize: Int = config.getInt("statement-cache-size")

  val statementTimeout: Option[FiniteDuration] =
    config.getString("statement-timeout").toLowerCase(Locale.ROOT) match {
      case "off" => None
      case _     => Some(config.getDuration("statement-timeout").toScala)
    }

  val closeCallsExceeding: Option[FiniteDuration] = ConnectionFactorySettings.closeCallsExceeding(config)

  val connectionFactoryOptionsCustomizer: Option[String] =
    Option(config.getString("connection-factory-options-customizer")).filter(_.trim.nonEmpty)
}

/**
 * INTERNAL API
 */
@InternalStableApi
object ConnectionFactorySettings {
  def apply(config: Config): ConnectionFactorySettings =
    new ConnectionFactorySettings(config)

  def closeCallsExceeding(config: Config): Option[FiniteDuration] =
    config.getString("close-calls-exceeding").toLowerCase(Locale.ROOT) match {
      case "off" => None
      case _     => Some(config.getDuration("close-calls-exceeding").toScala)
    }
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class CleanupSettings(val config: Config) {
  val logProgressEvery: Int = config.getInt("log-progress-every")
  val eventsJournalDeleteBatchSize: Int = config.getInt("events-journal-delete-batch-size")
}

/**
 * INTERNAL API
 */
@InternalStableApi
object CleanupSettings {
  def apply(config: Config): CleanupSettings =
    new CleanupSettings(config)
}

/**
 * INTERNAL API
 */
@InternalStableApi
trait UseConnnectionFactory {
  def config: Config

  val useConnectionFactory: String = config.getString("use-connection-factory")
}

/**
 * INTERNAL API
 */
@InternalStableApi
final class PublishEventsDynamicSettings(config: Config) {
  val throughputThreshold: Int = config.getInt("throughput-threshold")
  val throughputCollectInterval: FiniteDuration = config.getDuration("throughput-collect-interval").toScala
}

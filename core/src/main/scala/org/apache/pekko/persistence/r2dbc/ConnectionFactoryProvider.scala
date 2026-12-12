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

import java.time.{ Duration => JDuration }
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

import scala.annotation.tailrec
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._
import scala.util.Failure
import scala.util.Success

import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactories
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryOptions
import io.r2dbc.spi.Wrapped
import io.r2dbc.spi.{ Option => R2dbcOption }
import reactor.core.publisher.Mono

import org.apache.pekko
import pekko.Done
import pekko.actor.CoordinatedShutdown
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Extension
import pekko.actor.typed.ExtensionId
import pekko.annotation.InternalApi
import pekko.persistence.r2dbc.ConnectionFactoryProvider.ConnectionFactoryOptionsCustomizer
import pekko.persistence.r2dbc.ConnectionFactoryProvider.NoopCustomizer
import pekko.persistence.r2dbc.internal.ConnectionAdapter
import pekko.persistence.r2dbc.internal.R2dbcExecutor.PublisherOps
import pekko.persistence.r2dbc.internal.h2.H2Connections
import pekko.persistence.r2dbc.internal.mariadb.MariaDBConnections
import pekko.persistence.r2dbc.internal.oracle.OracleConnections

import org.slf4j.LoggerFactory

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object ConnectionFactoryProvider extends ExtensionId[ConnectionFactoryProvider] {
  def createExtension(system: ActorSystem[?]): ConnectionFactoryProvider = new ConnectionFactoryProvider(system)

  // Java API
  def get(system: ActorSystem[?]): ConnectionFactoryProvider = apply(system)

  /**
   * Enables customization of `ConnectionFactoryOptions` right before the connection factory is created.
   * This is particularly useful for setting options that support dynamically computed values rather than
   * just plain constants. Classes implementing this trait must have a constructor with a single parameter
   * of type [[ActorSystem]].
   *
   * @since 1.1.0
   */
  trait ConnectionFactoryOptionsCustomizer {

    /**
     * Customizes the `ConnectionFactoryOptions.Builder` instance based on the provided configuration.
     *
     * @param builder the options builder that has been pre-configured by the connection factory provider
     * @param config  the connection factory configuration
     * @return        the modified options builder with the applied customizations
     *
     * @since 1.1.0
     */
    def apply(builder: ConnectionFactoryOptions.Builder, config: Config): ConnectionFactoryOptions.Builder
  }

  private object NoopCustomizer extends ConnectionFactoryOptionsCustomizer {
    override def apply(builder: ConnectionFactoryOptions.Builder, config: Config): ConnectionFactoryOptions.Builder =
      builder
  }

  // The names of the PostgreSQL driver (PostgresqlConnectionFactoryProvider), which YugabyteDB uses too.
  private val PostgresDrivers = Set("postgresql", "postgres")

  // Drivers that wrap the database driver and have it as the protocol of the url: r2dbc-pool
  // (`r2dbc:pool:<driver>://`) and r2dbc-proxy (`r2dbc:proxy:<driver>://`). They pass the other options on.
  private val WrappingDrivers = Set("pool", "proxy")

  // Options of the PostgreSQL driver, referred to by name so that the other drivers don't need r2dbc-postgresql on the
  // classpath.
  private val ForceBinary = R2dbcOption.valueOf[java.lang.Boolean]("forceBinary")
  private val PreferAttachedBuffers = R2dbcOption.valueOf[java.lang.Boolean]("preferAttachedBuffers")
  private val PreparedStatementCacheQueries = R2dbcOption.valueOf[Integer]("preparedStatementCacheQueries")
  private val SslMode = R2dbcOption.valueOf[String]("sslMode")
  private val SslRootCert = R2dbcOption.valueOf[String]("sslRootCert")
  private val SslCert = R2dbcOption.valueOf[String]("sslCert")
  private val SslKey = R2dbcOption.valueOf[String]("sslKey")
  private val SslPassword = R2dbcOption.valueOf[String]("sslPassword")

  // The database driver, set with the `driver` setting or in the `url`, behind any wrapping drivers, for example
  // `postgresql` for a `r2dbc:pool:proxy:postgresql://` url.
  private[r2dbc] def driverName(options: ConnectionFactoryOptions): Option[String] =
    drivers(options).lastOption

  // The wrapping drivers and then the database driver, from the outermost, for example `pool`, `proxy`, `postgresql`
  // for a `r2dbc:pool:proxy:postgresql://` url.
  private[r2dbc] def drivers(options: ConnectionFactoryOptions): List[String] = {
    def lowerCase(option: R2dbcOption[?]) = Option(options.getValue(option)).map(_.toString.toLowerCase(Locale.ROOT))
    @tailrec def unwrap(driver: String, protocol: String, outer: List[String]): List[String] =
      if (WrappingDrivers(driver) && protocol.nonEmpty) {
        val (next, rest) = protocol.span(_ != ':')
        unwrap(next, rest.drop(1), driver :: outer)
      } else (driver :: outer).reverse
    lowerCase(ConnectionFactoryOptions.DRIVER) match {
      case Some(driver) => unwrap(driver, lowerCase(ConnectionFactoryOptions.PROTOCOL).getOrElse(""), Nil)
      case None         => Nil
    }
  }

  // A connection that is closed after `close-calls-exceeding` must not be reused. `R2dbcExecutor` closes it by
  // unwrapping the pooled connections of r2dbc-pool down to the connection of r2dbc-proxy or of the driver, which only
  // works if no r2dbc-pool is wrapped by r2dbc-proxy: closing the proxy's connection would return the connection to the
  // inner pool, which could hand it out again.
  private[r2dbc] def requireSupportedWrapping(options: ConnectionFactoryOptions): ConnectionFactoryOptions = {
    val all = drivers(options)
    if (all.dropWhile(_ != "proxy").contains("pool"))
      throw new IllegalArgumentException(
        s"r2dbc-pool can't be wrapped by r2dbc-proxy, as in [r2dbc:${all.mkString(":")}://]: a connection that is closed " +
        "after `close-calls-exceeding` would be returned to the inner pool and could be reused. Wrap the proxy in the " +
        "pool instead, e.g. [r2dbc:pool:proxy:<driver>://].")
    options
  }

  /**
   * INTERNAL API
   *
   * Eagerly creates the initial connections of the pool.
   *
   * The warmup of the pool takes the permits of these connections when it starts, and when it has opened them (or
   * failed to) it doesn't hand them to the requests that started waiting for a connection in the meantime. With no
   * permits left (`initial-size = max-size`) such a request would wait until something else uses the pool, or until
   * `acquire-timeout`. Acquiring and releasing a connection after the warmup makes the pool serve the waiting requests.
   */
  @InternalApi private[r2dbc] def warmup(pool: ConnectionPool): Future[Done] =
    pool
      .warmup()
      .onErrorResume(_ => Mono.empty[Integer]())
      .`then`(pool.create().flatMap[Void]((connection: Connection) => Mono.from(connection.close())))
      .asFutureDone()
}

class ConnectionFactoryProvider(system: ActorSystem[?]) extends Extension {

  private val log = LoggerFactory.getLogger(classOf[ConnectionFactoryProvider])

  // the connection pools, or the connection factories that wrap them
  private val sessions = new ConcurrentHashMap[String, ConnectionFactory]

  CoordinatedShutdown(system)
    .addTask(CoordinatedShutdown.PhaseBeforeActorSystemTerminate, "close connection pools") { () =>
      import system.executionContext
      Future
        .sequence(sessions.asScala.values.flatMap(connectionPool).map(_.disposeLater().asFutureDone()))
        .map(_ => Done)
    }

  def connectionFactoryFor(configPath: String): ConnectionFactory = {
    connectionFactoryFor(configPath, ConfigFactory.empty())
  }

  def connectionFactoryFor(configPath: String, config: Config): ConnectionFactory = {
    sessions
      .computeIfAbsent(
        configPath,
        _ => {
          val fullConfig = config.withFallback(system.settings.config)
          val connectionFactoryConfig = fullConfig.getConfig(configPath)
          val settings = new ConnectionFactorySettings(connectionFactoryConfig)
          val (connectionFactory, adapter) =
            if (settings.driver == "h2") {
              require(
                settings.connectionFactoryOptionsCustomizer.isEmpty,
                "connection-factory-options-customizer is not supported with the h2 driver")
              (H2Connections.create(connectionFactoryConfig.getConfig("h2")), None)
            } else
              createConnectionFactory(settings, createConnectionFactoryOptionsCustomizer(settings), fullConfig)
          val pool = createConnectionPoolFactory(settings, connectionFactory)
          // the adapter wraps the pooled connections, so that they unwrap to the driver connections
          adapter.fold[ConnectionFactory](pool)(_.wrap(pool))
        })
  }

  @tailrec private def connectionPool(connectionFactory: ConnectionFactory): Option[ConnectionPool] =
    connectionFactory match {
      case pool: ConnectionPool                           => Some(pool)
      case wrapped: Wrapped[ConnectionFactory] @unchecked => connectionPool(wrapped.unwrap())
      case _                                              => None
    }

  private def createConnectionFactoryOptionsCustomizer(
      settings: ConnectionFactorySettings): ConnectionFactoryOptionsCustomizer = {
    settings.connectionFactoryOptionsCustomizer match {
      case None       => NoopCustomizer
      case Some(fqcn) =>
        val args = List(classOf[ActorSystem[?]] -> system)
        system.dynamicAccess.createInstanceFor[ConnectionFactoryOptionsCustomizer](fqcn, args) match {
          case Success(customizer) => customizer
          case Failure(cause)      =>
            throw new IllegalArgumentException(s"Failed to create ConnectionFactoryOptionsCustomizer for class $fqcn",
              cause)
        }
    }
  }

  private def createConnectionFactory(settings: ConnectionFactorySettings,
      customizer: ConnectionFactoryOptionsCustomizer,
      config: Config): (ConnectionFactory, Option[ConnectionAdapter]) = {
    val builder =
      settings.urlOption match {
        case Some(url) =>
          ConnectionFactoryOptions.builder().from(ConnectionFactoryOptions.parse(url))
        case _ =>
          ConnectionFactoryOptions
            .builder()
            .option(ConnectionFactoryOptions.DRIVER, settings.driver)
            .option(ConnectionFactoryOptions.HOST, settings.host)
            .option(ConnectionFactoryOptions.PORT, Integer.valueOf(settings.port))
            .option(ConnectionFactoryOptions.USER, settings.user)
            .option(ConnectionFactoryOptions.PASSWORD, settings.password)
            .option(ConnectionFactoryOptions.DATABASE, settings.database)
            .option(ConnectionFactoryOptions.CONNECT_TIMEOUT, settings.connectTimeout.toJava)
      }

    // the PostgreSQL driver's STATEMENT_TIMEOUT is the SPI's option
    settings.statementTimeout.foreach { timeout =>
      builder.option(ConnectionFactoryOptions.STATEMENT_TIMEOUT, timeout.toJava)
    }

    val driverOptions = builder.build()
    val mariaDB = MariaDBConnections.isMariaDB(driverOptions)
    // the driver can be set with the `driver` setting or in the `url`
    val mySQL = ConnectionFactoryProvider.driverName(driverOptions).contains("mysql")

    if (ConnectionFactoryProvider.driverName(driverOptions).exists(ConnectionFactoryProvider.PostgresDrivers))
      builder
        .option(ConnectionFactoryProvider.ForceBinary, java.lang.Boolean.TRUE)
        .option(ConnectionFactoryProvider.PreferAttachedBuffers, java.lang.Boolean.TRUE)
        .option(ConnectionFactoryProvider.PreparedStatementCacheQueries, Integer.valueOf(settings.statementCacheSize))

    if (settings.sslEnabled && mariaDB) {
      // the MariaDB driver ignores the SSL option and has its own names and values for the other options
      MariaDBConnections.sslOptions(settings).foreach { case (option, value) => builder.option(option, value) }
    } else if (settings.sslEnabled) {
      builder.option(ConnectionFactoryOptions.SSL, java.lang.Boolean.TRUE)

      // the PostgreSQL driver converts the mode from its name with SSLMode.fromValue
      if (settings.sslMode.nonEmpty)
        builder.option(ConnectionFactoryProvider.SslMode, settings.sslMode)

      if (settings.sslRootCert.nonEmpty)
        builder.option(ConnectionFactoryProvider.SslRootCert, settings.sslRootCert)

      if (settings.sslCert.nonEmpty)
        builder.option(ConnectionFactoryProvider.SslCert, settings.sslCert)

      if (settings.sslKey.nonEmpty)
        builder.option(ConnectionFactoryProvider.SslKey, settings.sslKey)

      if (settings.sslPassword.nonEmpty)
        builder.option(ConnectionFactoryProvider.SslPassword, settings.sslPassword)
    }

    if (mySQL) {
      // Instants are converted with the connection time zone, which must be the session time zone for timestamps to be
      // stored correctly, see https://github.com/asyncer-io/r2dbc-mysql/pull/240. UTC has no ambiguous local times when
      // daylight saving time ends, and the server time zone may not be resolvable by the driver (e.g. `EDT`), see
      // https://github.com/apache/pekko-persistence-r2dbc/issues/533.
      // Unlike the MariaDB time zone, these are not enforced on purpose: rows written by earlier versions may be stored
      // shifted, and the `url` or a customizer can keep the previous options until the data is corrected, see the
      // migration guide.
      val connectionTimeZone = R2dbcOption.valueOf[String]("connectionTimeZone")
      val forceConnectionTimeZoneToSession = R2dbcOption.valueOf[java.lang.Boolean]("forceConnectionTimeZoneToSession")
      if (!driverOptions.hasOption(connectionTimeZone))
        builder.option(connectionTimeZone, "UTC")
      if (!driverOptions.hasOption(forceConnectionTimeZoneToSession))
        builder.option(forceConnectionTimeZoneToSession, java.lang.Boolean.TRUE)
    }

    // the customizer can change the driver and the protocol too
    val options = ConnectionFactoryProvider.requireSupportedWrapping(customizer(builder, config).build())
    if (mySQL)
      warnIfSessionTimeZoneDiffers(options)
    if (MariaDBConnections.isMariaDB(options))
      // Instants are bound and read as UTC LocalDateTime, which requires the UTC session time zone
      (ConnectionFactories.get(MariaDBConnections.requireUtcTimezone(options)), Some(MariaDBConnections))
    else if (OracleConnections.isOracle(options))
      (ConnectionFactories.get(options), Some(OracleConnections))
    else
      (ConnectionFactories.get(options), None)
  }

  // The `url` or a customizer can set the options so that the driver converts timestamps with another time zone than
  // the session uses. Timestamps are then stored shifted, and round trips through the driver hide it.
  private def warnIfSessionTimeZoneDiffers(options: ConnectionFactoryOptions): Unit = {
    def value(name: String): Option[String] =
      Option(options.getValue(R2dbcOption.valueOf[AnyRef](name))).map(_.toString)
    val connectionTimeZone = value("connectionTimeZone").getOrElse("LOCAL") // the default of the driver
    val forced = value("forceConnectionTimeZoneToSession").exists(_.equalsIgnoreCase("true"))
    if (!forced && !connectionTimeZone.equalsIgnoreCase("SERVER"))
      log.warn(
        "The MySQL driver converts timestamps with the [{}] time zone, but the database session uses the time zone of " +
        "the server, because forceConnectionTimeZoneToSession is not enabled. Timestamps are stored shifted if these " +
        "time zones differ. Set forceConnectionTimeZoneToSession to true, or connectionTimeZone to SERVER.",
        connectionTimeZone)
  }

  private def createConnectionPoolFactory(settings: ConnectionFactorySettings,
      connectionFactory: ConnectionFactory): ConnectionPool = {

    val evictionInterval = {
      import settings.maxIdleTime
      import settings.maxLifeTime
      if (maxIdleTime <= Duration.Zero && maxLifeTime <= Duration.Zero) {
        JDuration.ZERO
      } else if (maxIdleTime <= Duration.Zero) {
        (maxLifeTime / 4).toJava
      } else if (maxLifeTime <= Duration.Zero) {
        (maxIdleTime / 4).toJava
      } else {
        (maxIdleTime.min(maxIdleTime) / 4).toJava
      }
    }

    val poolConfiguration = ConnectionPoolConfiguration
      .builder(connectionFactory)
      .initialSize(settings.initialSize)
      .maxSize(settings.maxSize)
      // Don't use maxCreateConnectionTime because it can cause connection leaks, see issue #182
      // ConnectionFactoryOptions.CONNECT_TIMEOUT is used instead.
      .maxAcquireTime(settings.acquireTimeout.toJava)
      .acquireRetry(settings.acquireRetry)
      .maxIdleTime(settings.maxIdleTime.toJava)
      .maxLifeTime(settings.maxLifeTime.toJava)
      .backgroundEvictionInterval(evictionInterval)

    if (settings.validationQuery.nonEmpty)
      poolConfiguration.validationQuery(settings.validationQuery)

    val pool = new ConnectionPool(poolConfiguration.build())

    // eagerly create initialSize connections
    if (settings.initialSize > 0)
      ConnectionFactoryProvider.warmup(pool) // don't wait for it

    pool
  }

}

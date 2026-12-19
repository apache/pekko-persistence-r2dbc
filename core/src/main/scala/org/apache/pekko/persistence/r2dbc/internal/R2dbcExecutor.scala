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

package org.apache.pekko.persistence.r2dbc.internal

import java.util.function.BiConsumer
import java.util.function.BiFunction

import scala.annotation.tailrec
import scala.collection.mutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.util.Failure
import scala.util.Success
import scala.util.control.Exception.Catcher
import scala.util.control.NonFatal

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Result
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement
import io.r2dbc.spi.Wrapped
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

import org.apache.pekko
import pekko.Done
import pekko.actor.typed.ActorSystem
import pekko.annotation.InternalStableApi

import org.reactivestreams.Publisher

import org.slf4j.Logger

/**
 * INTERNAL API
 */
@InternalStableApi object R2dbcExecutor {
  final implicit class PublisherOps[T](val publisher: Publisher[T]) extends AnyVal {
    def asFuture(): Future[T] =
      Mono.from(publisher)
        .subscribeWith(new MonoToFuture[T])
        .future

    def asFutureDone(): Future[Done] = {
      Mono.from(publisher)
        .map[Done](_ => Done)
        .defaultIfEmpty(Done)
        .subscribeWith(new MonoToFuture[Done])
        .future
    }
  }

  def updateOneInTx(stmt: Statement)(implicit ec: ExecutionContext): Future[Long] =
    stmt.execute().asFuture().flatMap { result =>
      result.getRowsUpdated.asFuture().map(_.longValue())(ExecutionContext.parasitic)
    }

  def updateOneReturningInTx[A](stmt: Statement, mapRow: Row => A)(implicit ec: ExecutionContext): Future[A] =
    stmt.execute().asFuture().flatMap { result =>
      Mono
        .from[A](result.map((row, _) => mapRow(row)))
        .asFuture()
    }

  def updateBatchInTx(stmt: Statement)(implicit ec: ExecutionContext): Future[Long] = {
    val sum: BiFunction[Long, java.lang.Long, Long] = (total, rows) => total + rows.longValue()
    Flux
      .from[Result](stmt.execute())
      .concatMap(_.getRowsUpdated)
      .reduce(0L, sum)
      .asFuture()
  }

  def updateInTx(statements: IndexedSeq[Statement])(implicit
      ec: ExecutionContext): Future[IndexedSeq[Long]] =
    // connection not intended for concurrent calls, make sure statements are executed one at a time
    statements.foldLeft(Future.successful(IndexedSeq.empty[Long])) { (acc, stmt) =>
      acc.flatMap { seq =>
        stmt.execute().asFuture().flatMap { res =>
          res.getRowsUpdated.asFuture().map(seq :+ _.longValue())(ExecutionContext.parasitic)
        }
      }
    }

  def selectOneInTx[A](statement: Statement, mapRow: Row => A)(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?]): Future[Option[A]] = {
    selectInTx(statement, mapRow).map(_.headOption)
  }

  def selectInTx[A](statement: Statement, mapRow: Row => A)(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?]): Future[IndexedSeq[A]] = {
    statement.execute().asFuture().flatMap { result =>
      val consumer: BiConsumer[mutable.Builder[A, IndexedSeq[A]], A] = (builder, elem) => builder += elem
      Flux
        .from[A](result.map((row, _) => mapRow(row)))
        .collect(() => IndexedSeq.newBuilder[A], consumer)
        // Explicit type annotation required for map due to Scala 2.12,
        // see https://github.com/scala/bug/issues/9756#issuecomment-292440564
        .map[IndexedSeq[A]](_.result())
        .asFuture()
    }
  }
}

/**
 * INTERNAL API:
 */
@InternalStableApi
class R2dbcExecutor(
    val connectionFactory: ConnectionFactory,
    log: Logger,
    logDbCallsExceeding: FiniteDuration,
    closeCallsExceeding: Option[FiniteDuration])(implicit ec: ExecutionContext, system: ActorSystem[?]) {

  import R2dbcExecutor._

  private val logDbCallsExceedingMicros = logDbCallsExceeding.toMicros
  private val logDbCallsExceedingEnabled = logDbCallsExceedingMicros >= 0

  // for backwards compatibility, closeCallsExceeding should be defined
  @deprecated("Use constructor with closeCallsExceeding", "2.0.0")
  def this(connectionFactory: ConnectionFactory, log: Logger, logDbCallsExceeding: FiniteDuration)(
      implicit
      ec: ExecutionContext,
      system: ActorSystem[?]) =
    this(connectionFactory, log, logDbCallsExceeding, closeCallsExceeding = Some(20.seconds))

  private def nanoTime(): Long =
    if (logDbCallsExceedingEnabled) System.nanoTime() else 0L

  // Long.MinValue when disabled, so that `durationMicros >= logDbCallsExceedingMicros` is never true
  private def durationInMicros(startTime: Long): Long =
    if (logDbCallsExceedingEnabled) (System.nanoTime() - startTime) / 1000 else Long.MinValue

  private def getConnection(logPrefix: String): Future[Connection] = {
    val startTime = nanoTime()
    connectionFactory
      .create()
      .asFuture()
      .map { connection =>
        val durationMicros = durationInMicros(startTime)
        if (durationMicros >= logDbCallsExceedingMicros)
          log.info("{} - getConnection took [{}] µs", logPrefix, durationMicros)
        connection
      }(ExecutionContext.parasitic)
  }

  /**
   * Run DDL statement with auto commit.
   */
  def executeDdl(logPrefix: String)(statement: Connection => Statement): Future[Done] =
    withAutoCommitConnection(logPrefix) { connection =>
      val stmt = statement(connection)
      stmt.execute().asFuture().flatMap { result =>
        result.getRowsUpdated.asFutureDone()
      }
    }

  /**
   * Run DDL statements in the same transaction.
   */
  def executeDdls(logPrefix: String)(statementFactory: Connection => IndexedSeq[Statement]): Future[Done] =
    withConnection(logPrefix) { connection =>
      val stmts = statementFactory(connection)
      // connection not intended for concurrent calls, make sure statements are executed one at a time
      stmts.foldLeft(Future.successful[Done](Done)) { (acc, stmt) =>
        acc.flatMap { _ =>
          stmt.execute().asFuture().flatMap { res =>
            res.getRowsUpdated.asFutureDone()
          }
        }
      }
    }

  /**
   * One update statement with auto commit.
   */
  def updateOne(logPrefix: String)(statementFactory: Connection => Statement): Future[Long] =
    withAutoCommitConnection(logPrefix) { connection =>
      updateOneInTx(statementFactory(connection))
    }

  /**
   * Update statement that is constructed by several statements combined with `add()`.
   */
  def updateInBatch(logPrefix: String)(statementFactory: Connection => Statement): Future[Long] =
    withConnection(logPrefix) { connection =>
      updateBatchInTx(statementFactory(connection))
    }

  /**
   * Several update statements in the same transaction.
   */
  def update(logPrefix: String)(
      statementsFactory: Connection => IndexedSeq[Statement]): Future[IndexedSeq[Long]] =
    withConnection(logPrefix) { connection =>
      updateInTx(statementsFactory(connection))
    }

  /**
   * One update statement with auto commit and return mapped result. For example with Postgres:
   * {{{
   * INSERT INTO foo(name) VALUES ('bar') returning db_timestamp
   * }}}
   */
  def updateOneReturning[A](
      logPrefix: String)(statementFactory: Connection => Statement, mapRow: Row => A): Future[A] = {
    withAutoCommitConnection(logPrefix) { connection =>
      updateOneReturningInTx(statementFactory(connection), mapRow)
    }
  }

  /**
   * Update statement that is constructed by several statements combined with `add()`. Returns the mapped result of all
   * rows. For example with Postgres:
   * {{{
   * INSERT INTO foo(name) VALUES ('bar') returning db_timestamp
   * }}}
   */
  def updateInBatchReturning[A](logPrefix: String)(
      statementFactory: Connection => Statement,
      mapRow: Row => A): Future[IndexedSeq[A]] = {
    import scala.jdk.CollectionConverters._
    withConnection(logPrefix) { connection =>
      val stmt = statementFactory(connection)
      Flux
        .from[Result](stmt.execute())
        .concatMap(_.map((row, _) => mapRow(row)))
        .collectList()
        .asFuture()
        .map(_.iterator().asScala.toVector)
    }
  }

  def selectOne[A](logPrefix: String)(statement: Connection => Statement, mapRow: Row => A): Future[Option[A]] = {
    select(logPrefix)(statement, mapRow).map(_.headOption)
  }

  def select[A](
      logPrefix: String)(statement: Connection => Statement, mapRow: Row => A): Future[IndexedSeq[A]] = {
    getConnection(logPrefix).flatMap { connection =>
      val startTime = nanoTime()
      val timeoutTask = closeCallsExceeding.map { timeout =>
        system.scheduler.scheduleOnce(timeout, () => closeAfterTimeout(connection))
      }

      val mappedRows =
        try {
          val boundStmt = statement(connection)
          selectInTx(boundStmt, mapRow)
        } catch {
          case NonFatal(exc) =>
            // thrown from statement function
            Future.failed(exc)
        }

      mappedRows.failed.foreach { exc =>
        log.debug("{} - Select failed: {}", logPrefix: Any, exc: Any)
        val done = closeConnection(connection)
        timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
      }

      mappedRows.flatMap { r =>
        val done = closeConnection(connection).map { _ =>
          val durationMicros = durationInMicros(startTime)
          if (durationMicros >= logDbCallsExceedingMicros)
            log.info("{} - Selected [{}] rows in [{}] µs", logPrefix, r.size: java.lang.Integer,
              durationMicros: java.lang.Long)
          r
        }
        timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
        done
      }

    }
  }

  /**
   * Runs the passed function in using a Connection that's participating on a transaction Transaction is commit at the
   * end or rolled back in case of failures.
   */
  def withConnection[A](logPrefix: String)(fun: Connection => Future[A]): Future[A] = {
    getConnection(logPrefix).flatMap { connection =>
      val startTime = nanoTime()
      // scheduled before the first call on the connection, so that the connection is released
      // also when that call fails or never completes
      val timeoutTask = closeCallsExceeding.map { timeout =>
        system.scheduler.scheduleOnce(timeout, () => closeAfterTimeout(connection))
      }

      val transactionBegun =
        try connection.beginTransaction().asFutureDone()
        catch {
          case NonFatal(exc) =>
            // thrown synchronously instead of a failed Publisher, must still release the connection
            Future.failed(exc)
        }

      transactionBegun.failed.foreach { exc =>
        log.debug("{} - Begin transaction failed: {}", logPrefix: Any, exc.toString: Any)
        // no transaction was started, so nothing to rollback, but the connection must be released
        val done = closeConnection(connection)
        timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
      }

      transactionBegun.flatMap { _ =>
        val result =
          try {
            fun(connection)
          } catch {
            case NonFatal(exc) =>
              // thrown from statement function
              Future.failed(exc)
          }

        result.failed.foreach { exc =>
          if (log.isDebugEnabled())
            log.debug("{} - DB call failed: {}", logPrefix: Any, exc.toString: Any)
          // ok to rollback async like this, or should it be before completing the returned Future?
          val done = rollbackAndClose(connection)
          timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
        }

        result.flatMap { r =>
          val done = commitAndClose(connection)
            .map { _ =>
              val durationMicros = durationInMicros(startTime)
              if (durationMicros >= logDbCallsExceedingMicros)
                log.info("{} - DB call completed in [{}] µs", logPrefix, durationMicros)
              r
            }
          timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
          done
        }

      }
    }
  }

  /**
   * Runs the passed function in using a Connection with auto-commit enable (non-transactional).
   */
  def withAutoCommitConnection[A](logPrefix: String)(fun: Connection => Future[A]): Future[A] = {
    getConnection(logPrefix).flatMap { connection =>
      val startTime = nanoTime()
      val timeoutTask = closeCallsExceeding.map { timeout =>
        system.scheduler.scheduleOnce(timeout, () => closeAfterTimeout(connection))
      }

      val autoCommitSet =
        try connection.setAutoCommit(true).asFutureDone()
        catch {
          case NonFatal(exc) =>
            // thrown synchronously instead of a failed Publisher, must still release the connection
            Future.failed(exc)
        }

      autoCommitSet.failed.foreach { exc =>
        log.debug("{} - Setting auto-commit failed: {}", logPrefix: Any, exc.toString: Any)
        val done = closeConnection(connection)
        timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
      }

      autoCommitSet.flatMap { _ =>
        val result =
          try {
            fun(connection)
          } catch {
            case NonFatal(exc) =>
              // thrown from statement function
              Future.failed(exc)
          }

        result.failed.foreach { exc =>
          log.debug("{} - DB call failed: {}", logPrefix: Any, exc: Any)
          // auto-commit so nothing to rollback
          val done = closeConnection(connection)
          timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
        }

        result.flatMap { r =>
          val done = closeConnection(connection)
            .map { _ =>
              val durationMicros = durationInMicros(startTime)
              if (durationMicros >= logDbCallsExceedingMicros)
                log.info("{} - DB call completed [{}] in [{}] µs", logPrefix, Option(r).map(_.toString).orNull,
                  durationMicros: java.lang.Long)
              r
            }
          timeoutTask.foreach { task => done.onComplete(_ => task.cancel()) }
          done
        }
      }
    }
  }

  private def closeConnection(connection: Connection): Future[Done] = {
    try connection.close().asFutureDone()
    catch ignoreConnectionClosedException
  }

  private def commitAndClose(connection: Connection): Future[Done] = {
    connection.commitTransaction().asFutureDone().andThen { case _ => closeConnection(connection) }
  }

  private def rollbackAndClose(connection: Connection): Future[Done] = {
    try connection
        .rollbackTransaction()
        .asFutureDone()
        .andThen { case _ => closeConnection(connection) }
    catch ignoreConnectionClosedException
  }

  private def closeAfterTimeout(connection: Connection): Unit = {
    log.warn("Timeout after [{}], will try to close connection", closeCallsExceeding.map(_.toCoarsest).getOrElse(""))

    val done = connectionToClose(connection).close.asFutureDone()

    done.onComplete {
      case Success(_) =>
        log.debug("Connection closed after timeout")
      case Failure(exc) =>
        log.debug("Tried to close connection after timeout, but {}", exc.toString)
    }
  }

  // The class of the pooled connections of r2dbc-pool, which is package-private.
  private val PooledConnectionClassName = "io.r2dbc.pool.PooledConnection"

  // guards against pooled connections that unwrap in a cycle
  private val MaxPoolDepth = 10

  // Closing a pooled connection only returns it to its pool, so the connection of the plugin's pool is unwrapped, and
  // then any pooled connections of a `r2dbc:pool:` url, down to the connection that closing actually closes: the
  // connection of the driver, or of r2dbc-proxy for a `r2dbc:proxy:` url, so that the listeners of the proxy see it.
  // This relies on no r2dbc-pool being wrapped by r2dbc-proxy, which ConnectionFactoryProvider rejects.
  private def connectionToClose(connection: Connection): Connection = {
    @tailrec def unwrapPooled(connection: Connection, depth: Int): Connection =
      connection match {
        case pooled: Wrapped[Connection] @unchecked
            if depth < MaxPoolDepth && pooled.getClass.getName == PooledConnectionClassName =>
          pooled.unwrap() match {
            case null                                 => connection
            case unwrapped if unwrapped eq connection => connection
            case unwrapped                            => unwrapPooled(unwrapped, depth + 1)
          }
        case _ => connection
      }

    connection match {
      // the connection of the plugin's pool, or the connection adapter that unwraps it
      case wrapped: Wrapped[Connection] @unchecked =>
        wrapped.unwrap() match {
          case null      => connection
          case unwrapped => unwrapPooled(unwrapped, 0)
        }
      case _ => connection
    }
  }

  private def ignoreConnectionClosedException: Catcher[Future[Done]] = { case exc: IllegalStateException =>
    // thrown by PooledConnection assertNotClosed if the pooled connection has already been closed (released).
    // Note that closeAfterTimeout closes the unwrapped connection, which doesn't put the PooledConnection in
    // that state.
    log.debug("Ignoring exception from already closed connection: {}", exc.toString)
    Future.successful(Done)
  }
}

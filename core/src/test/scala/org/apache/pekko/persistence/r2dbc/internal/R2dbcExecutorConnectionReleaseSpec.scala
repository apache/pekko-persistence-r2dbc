/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * contributor license agreements. See the NOTICE file distributed with
 * this work for additional information regarding copyright ownership.
 * The ASF licenses this file to You under the Apache License, Version 2.0
 * (the "License"); you may not use this file except in compliance with
 * the License. You may obtain a copy of the License at
 *
 *    http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.apache.pekko.persistence.r2dbc.internal

import java.time.{ Duration => JDuration }
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.function.Consumer
import java.util.function.BiFunction
import java.util.function.Predicate

import scala.collection.immutable
import scala.concurrent.ExecutionContext
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._

import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.proxy.ProxyConnectionFactory
import io.r2dbc.proxy.core.MethodExecutionInfo
import io.r2dbc.spi.Batch
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import io.r2dbc.spi.ConnectionMetadata
import io.r2dbc.spi.IsolationLevel
import io.r2dbc.spi.R2dbcNonTransientResourceException
import io.r2dbc.spi.Result
import io.r2dbc.spi.Row
import io.r2dbc.spi.RowMetadata
import io.r2dbc.spi.Statement
import io.r2dbc.spi.TransactionDefinition
import io.r2dbc.spi.ValidationDepth
import io.r2dbc.spi.Wrapped
import reactor.core.publisher.Flux
import reactor.core.publisher.Mono

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem

import org.reactivestreams.Publisher

import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

object R2dbcExecutorConnectionReleaseSpec {

  private def notImplemented(): Nothing =
    throw new UnsupportedOperationException("not used by these tests")

  /**
   * Connection that can be told to fail the call that `R2dbcExecutor` makes before handing the connection to the
   * caller, and to mimic the `IllegalStateException` that `io.r2dbc.pool.PooledConnection` throws from
   * `assertNotClosed` when the connection has already been closed.
   */
  final class FakeConnection(
      beginTransactionFailure: Option[Throwable] = None,
      beginTransactionThrows: Option[RuntimeException] = None,
      beginTransactionNever: Boolean = false,
      setAutoCommitFailure: Option[Throwable] = None,
      setAutoCommitThrows: Option[RuntimeException] = None,
      closeThrows: Boolean = false,
      rows: immutable.IndexedSeq[String] = Vector.empty)
      extends Connection {

    private val closeAttempts = new AtomicInteger

    def closeCount: Int = closeAttempts.get

    private def emptyOrFailed(failure: Option[Throwable]): Publisher[Void] =
      failure match {
        case Some(exc) => Mono.error[Void](exc)
        case None      => Mono.empty[Void]()
      }

    override def close(): Publisher[Void] = {
      closeAttempts.incrementAndGet()
      if (closeThrows) throw new IllegalStateException("Connection is closed")
      else Mono.empty[Void]()
    }

    override def beginTransaction(): Publisher[Void] = {
      beginTransactionThrows.foreach(exc => throw exc)
      if (beginTransactionNever) Mono.never[Void]()
      else emptyOrFailed(beginTransactionFailure)
    }

    override def setAutoCommit(autoCommit: Boolean): Publisher[Void] = {
      setAutoCommitThrows.foreach(exc => throw exc)
      emptyOrFailed(setAutoCommitFailure)
    }

    override def commitTransaction(): Publisher[Void] = Mono.empty[Void]()

    override def rollbackTransaction(): Publisher[Void] = Mono.empty[Void]()

    override def createStatement(sql: String): Statement = new FakeStatement(rows)

    override def beginTransaction(definition: TransactionDefinition): Publisher[Void] = notImplemented()
    override def createBatch(): Batch = notImplemented()
    override def createSavepoint(name: String): Publisher[Void] = notImplemented()
    override def isAutoCommit: Boolean = notImplemented()
    override def getMetadata: ConnectionMetadata = notImplemented()
    override def getTransactionIsolationLevel: IsolationLevel = notImplemented()
    override def releaseSavepoint(name: String): Publisher[Void] = notImplemented()
    override def rollbackTransactionToSavepoint(name: String): Publisher[Void] = notImplemented()
    override def setLockWaitTimeout(timeout: JDuration): Publisher[Void] = notImplemented()
    override def setStatementTimeout(timeout: JDuration): Publisher[Void] = notImplemented()
    override def setTransactionIsolationLevel(isolationLevel: IsolationLevel): Publisher[Void] = notImplemented()
    // r2dbc-pool validates the connections it hands out
    override def validate(depth: ValidationDepth): Publisher[java.lang.Boolean] = Mono.just(java.lang.Boolean.TRUE)
  }

  final class FakeStatement(rows: immutable.IndexedSeq[String]) extends Statement {
    override def execute(): Publisher[? <: Result] = Mono.just(new FakeResult(rows))

    override def add(): Statement = notImplemented()
    override def bind(index: Int, value: Any): Statement = notImplemented()
    override def bind(name: String, value: Any): Statement = notImplemented()
    override def bindNull(index: Int, `type`: Class[?]): Statement = notImplemented()
    override def bindNull(name: String, `type`: Class[?]): Statement = notImplemented()
  }

  final class FakeResult(rows: immutable.IndexedSeq[String]) extends Result {
    override def map[T](mappingFunction: BiFunction[Row, RowMetadata, ? <: T]): Publisher[T] =
      Flux.fromIterable(rows.map(row => mappingFunction.apply(new FakeRow(row), null): T).asJava)

    override def getRowsUpdated: Publisher[java.lang.Long] = Mono.just(java.lang.Long.valueOf(rows.size.toLong))

    override def filter(filter: Predicate[Result.Segment]): Result = notImplemented()
    override def flatMap[T](
        mappingFunction: java.util.function.Function[Result.Segment, ? <: Publisher[? <: T]]): Publisher[T] =
      notImplemented()
  }

  final class FakeRow(value: String) extends Row {
    override def get[T](name: String, `type`: Class[T]): T = `type`.cast(value)

    override def get[T](index: Int, `type`: Class[T]): T = `type`.cast(value)
    override def getMetadata: RowMetadata = notImplemented()
  }

  /**
   * Wraps a connection like `io.r2dbc.pool.PooledConnection`: closing it doesn't close the wrapped connection, as it
   * would only be returned to the pool. `unwrapsTo` overrides what it unwraps to.
   */
  final class PoolLikeConnection(underlying: Connection, unwrapsTo: Option[() => Connection] = None)
      extends Connection
      with Wrapped[Connection] {

    private val closeAttempts = new AtomicInteger

    def closeCount: Int = closeAttempts.get

    override def unwrap(): Connection = unwrapsTo.fold(underlying)(_())

    override def close(): Publisher[Void] = {
      closeAttempts.incrementAndGet()
      Mono.empty[Void]()
    }

    override def beginTransaction(): Publisher[Void] = underlying.beginTransaction()

    override def beginTransaction(definition: TransactionDefinition): Publisher[Void] = notImplemented()
    override def setAutoCommit(autoCommit: Boolean): Publisher[Void] = notImplemented()
    override def commitTransaction(): Publisher[Void] = notImplemented()
    override def rollbackTransaction(): Publisher[Void] = notImplemented()
    override def createStatement(sql: String): Statement = notImplemented()
    override def createBatch(): Batch = notImplemented()
    override def createSavepoint(name: String): Publisher[Void] = notImplemented()
    override def isAutoCommit: Boolean = notImplemented()
    override def getMetadata: ConnectionMetadata = notImplemented()
    override def getTransactionIsolationLevel: IsolationLevel = notImplemented()
    override def releaseSavepoint(name: String): Publisher[Void] = notImplemented()
    override def rollbackTransactionToSavepoint(name: String): Publisher[Void] = notImplemented()
    override def setLockWaitTimeout(timeout: JDuration): Publisher[Void] = notImplemented()
    override def setStatementTimeout(timeout: JDuration): Publisher[Void] = notImplemented()
    override def setTransactionIsolationLevel(isolationLevel: IsolationLevel): Publisher[Void] = notImplemented()
    override def validate(depth: ValidationDepth): Publisher[java.lang.Boolean] = notImplemented()
  }

  final class FakeConnectionFactory(connection: Connection) extends ConnectionFactory {
    override def create(): Publisher[? <: Connection] = Mono.just(connection)

    override def getMetadata: ConnectionFactoryMetadata = new ConnectionFactoryMetadata {
      override def getName: String = "fake"
    }
  }
}

class R2dbcExecutorConnectionReleaseSpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with LogCapturing {
  import R2dbcExecutorConnectionReleaseSpec._

  private val log = LoggerFactory.getLogger(classOf[R2dbcExecutorConnectionReleaseSpec])

  private implicit val ec: ExecutionContext = testKit.system.executionContext
  private implicit val typedSystem: ActorSystem[?] = testKit.system

  // no close-calls-exceeding watchdog, so a connection that is not released by the executor itself
  // stays leaked for the duration of the test
  private def executorFor(connection: Connection): R2dbcExecutor =
    new R2dbcExecutor(new FakeConnectionFactory(connection), log, logDbCallsExceeding = -1.millis,
      closeCallsExceeding = None)

  private def pool(connectionFactory: ConnectionFactory): ConnectionPool =
    new ConnectionPool(ConnectionPoolConfiguration.builder(connectionFactory).initialSize(0).maxSize(1).build())

  private def hangUntilClosedAfterTimeout(connectionFactory: ConnectionFactory): Unit =
    new R2dbcExecutor(connectionFactory, log, logDbCallsExceeding = -1.millis, closeCallsExceeding = Some(100.millis))
      .withConnection("test") { _ => fail("the function should not be called when beginTransaction hangs") }

  "R2dbcExecutor" should {

    "close the connection when beginTransaction fails" in {
      val failure = new R2dbcNonTransientResourceException("connection closed by the server")
      val connection = new FakeConnection(beginTransactionFailure = Some(failure))

      executorFor(connection)
        .withConnection("test") { _ => fail("the function should not be called when beginTransaction fails") }
        .failed
        .futureValue shouldBe failure

      eventually {
        connection.closeCount shouldBe 1
      }
    }

    "close the connection when setting auto-commit fails" in {
      val failure = new R2dbcNonTransientResourceException("connection closed by the server")
      val connection = new FakeConnection(setAutoCommitFailure = Some(failure))

      executorFor(connection)
        .withAutoCommitConnection("test") { _ => fail("the function should not be called when setAutoCommit fails") }
        .failed
        .futureValue shouldBe failure

      eventually {
        connection.closeCount shouldBe 1
      }
    }

    "close the connection when beginTransaction throws" in {
      val failure = new IllegalStateException("thrown from beginTransaction")
      val connection = new FakeConnection(beginTransactionThrows = Some(failure))

      executorFor(connection)
        .withConnection("test") { _ => fail("the function should not be called when beginTransaction throws") }
        .failed
        .futureValue shouldBe failure

      eventually {
        connection.closeCount shouldBe 1
      }
    }

    "close the connection when setAutoCommit throws" in {
      val failure = new IllegalStateException("thrown from setAutoCommit")
      val connection = new FakeConnection(setAutoCommitThrows = Some(failure))

      executorFor(connection)
        .withAutoCommitConnection("test") { _ => fail("the function should not be called when setAutoCommit throws") }
        .failed
        .futureValue shouldBe failure

      eventually {
        connection.closeCount shouldBe 1
      }
    }

    "close the connection after timeout when beginTransaction never completes" in {
      val connection = new FakeConnection(beginTransactionNever = true)
      // FakeConnection isn't Wrapped, so closeAfterTimeout closes it directly
      val executor = new R2dbcExecutor(new FakeConnectionFactory(connection), log, logDbCallsExceeding = -1.millis,
        closeCallsExceeding = Some(100.millis))

      executor.withConnection("test") { _ => fail("the function should not be called when beginTransaction hangs") }

      eventually {
        connection.closeCount should be >= 1
      }
    }

    "close the driver connection after timeout through a nested pool, as for a r2dbc:pool: url" in {
      val driverConnection = new FakeConnection(beginTransactionNever = true)
      // the plugin's pool around the pool of the url
      val innerPool = pool(new FakeConnectionFactory(driverConnection))
      val outerPool = pool(innerPool)
      try {
        hangUntilClosedAfterTimeout(outerPool)
        eventually {
          driverConnection.closeCount should be >= 1
        }
      } finally {
        outerPool.dispose()
        innerPool.dispose()
      }
    }

    Seq("r2dbc:proxy:" -> false, "r2dbc:pool:proxy:" -> true).foreach { case (url, nestedPool) =>
      s"close the connection through the proxy after timeout, as for a $url url" in {
        val driverConnection = new FakeConnection(beginTransactionNever = true)
        val closedThroughProxy = new ConcurrentLinkedQueue[String]
        val proxy = ProxyConnectionFactory
          .builder(new FakeConnectionFactory(driverConnection))
          .onAfterMethod(new Consumer[MethodExecutionInfo] {
            override def accept(info: MethodExecutionInfo): Unit =
              if (info.getMethod.getName == "close") closedThroughProxy.add(info.getMethod.getName)
          })
          .build()
        val innerPool = if (nestedPool) Some(pool(proxy)) else None
        val outerPool = pool(innerPool.getOrElse(proxy))
        try {
          hangUntilClosedAfterTimeout(outerPool)
          eventually {
            driverConnection.closeCount should be >= 1
            closedThroughProxy.asScala.toList should not be empty
          }
        } finally {
          outerPool.dispose()
          innerPool.foreach(_.dispose())
        }
      }
    }

    "close the pooled connections of r2dbc-pool by their class name" in {
      // closeAfterTimeout recognizes them by name, as the class is package-private
      val connectionPool = pool(new FakeConnectionFactory(new FakeConnection))
      try {
        val connection = Mono.from(connectionPool.create()).block(JDuration.ofSeconds(5))
        connection.getClass.getName shouldBe "io.r2dbc.pool.PooledConnection"
        Mono.from(connection.close()).block(JDuration.ofSeconds(5))
      } finally connectionPool.dispose()
    }

    "close the connection after timeout when it unwraps to itself" in {
      val driverConnection = new FakeConnection(beginTransactionNever = true)
      lazy val selfUnwrapping: PoolLikeConnection =
        new PoolLikeConnection(driverConnection, unwrapsTo = Some(() => selfUnwrapping))
      val executor = new R2dbcExecutor(new FakeConnectionFactory(selfUnwrapping), log,
        logDbCallsExceeding = -1.millis, closeCallsExceeding = Some(100.millis))

      executor.withConnection("test") { _ => fail("the function should not be called when beginTransaction hangs") }

      eventually {
        selfUnwrapping.closeCount should be >= 1
      }
    }

    "return the selected rows when close throws IllegalStateException" in {
      val connection = new FakeConnection(closeThrows = true, rows = Vector("a", "b"))

      executorFor(connection)
        .select("test")(_.createStatement("select col from tbl"), row => row.get("col", classOf[String]))
        .futureValue shouldBe Vector("a", "b")

      connection.closeCount shouldBe 1
    }
  }
}

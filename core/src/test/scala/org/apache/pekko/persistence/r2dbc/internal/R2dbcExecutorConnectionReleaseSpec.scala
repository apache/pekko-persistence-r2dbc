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
   * A wrapped connection that unwraps to itself, to check that unwrapping stops instead of looping. Its transaction
   * never begins, so that the call times out.
   */
  final class SelfUnwrappingConnection extends Connection with Wrapped[Connection] {

    private val closeAttempts = new AtomicInteger

    def closeCount: Int = closeAttempts.get

    override def unwrap(): Connection = this

    override def close(): Publisher[Void] = {
      closeAttempts.incrementAndGet()
      Mono.empty[Void]()
    }

    override def beginTransaction(): Publisher[Void] = Mono.never[Void]()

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

  // creates the given connection, and then new ones
  final class FirstThenNewConnectionFactory(first: Connection) extends ConnectionFactory {
    private val created = new AtomicInteger

    override def create(): Publisher[? <: Connection] =
      Mono.fromSupplier(() => if (created.getAndIncrement() == 0) first else new FakeConnection)

    override def getMetadata: ConnectionFactoryMetadata = new ConnectionFactoryMetadata {
      override def getName: String = "fake"
    }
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

  private def pool(connectionFactory: ConnectionFactory, maxSize: Int = 1): ConnectionPool =
    new ConnectionPool(
      ConnectionPoolConfiguration.builder(connectionFactory).initialSize(0).maxSize(maxSize).build())

  private final class WrappedFactory(val factory: ConnectionFactory, val pools: List[ConnectionPool],
      val proxies: Int, closedThroughProxy: AtomicInteger) {
    def proxiesThatSawClose: Int = closedThroughProxy.get
  }

  // the factories of the wrapping drivers of a url around the driver connection, from the outermost
  private def wrap(wrapping: List[String], driverConnection: Connection): WrappedFactory = {
    val closedThroughProxy = new AtomicInteger
    val (factory, pools, proxies) =
      wrapping.reverse.foldLeft((new FirstThenNewConnectionFactory(driverConnection): ConnectionFactory,
        List.empty[ConnectionPool], 0)) {
        case ((inner, pools, proxies), "pool") =>
          // room for another connection, so that it is handed out if the hung one isn't returned
          val urlPool = pool(inner, maxSize = 2)
          (urlPool, urlPool :: pools, proxies)
        case ((inner, pools, proxies), "proxy") =>
          val proxy = ProxyConnectionFactory
            .builder(inner)
            .onAfterMethod(new Consumer[MethodExecutionInfo] {
              override def accept(info: MethodExecutionInfo): Unit =
                if (info.getMethod.getName == "close") closedThroughProxy.incrementAndGet()
            })
            .build()
          (proxy, pools, proxies + 1)
        case (_, other) => throw new IllegalArgumentException(other)
      }
    new WrappedFactory(factory, pools, proxies, closedThroughProxy)
  }

  // the connection that a pool hands out, if it has one to hand out within a short time
  private def handedOut(connectionPool: ConnectionPool): Option[Connection] =
    Option(
      Mono
        .from(connectionPool.create())
        .map[Connection](connection => connection)
        .timeout(JDuration.ofMillis(300))
        .onErrorResume(_ => Mono.empty[Connection]())
        .block(JDuration.ofSeconds(5)))

  private def unwrapAll(connection: Connection): Connection =
    connection match {
      case wrapped: Wrapped[Connection] @unchecked if (wrapped.unwrap() ne null) && (wrapped.unwrap() ne connection) =>
        unwrapAll(wrapped.unwrap())
      case _ => connection
    }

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

    // The orders of wrapping drivers that ConnectionFactoryProvider accepts, from the outermost, as in
    // `r2dbc:pool:proxy:<driver>://`. Each is wrapped in the plugin's own pool.
    Seq(Nil, List("pool"), List("proxy"), List("pool", "proxy"), List("pool", "pool"), List("proxy", "proxy"))
      .foreach { wrapping =>
        val url = ("r2dbc" :: wrapping).mkString("", ":", ":<driver>://")
        s"close the driver connection after timeout and not reuse it, as for a $url url" in {
          val driverConnection = new FakeConnection(beginTransactionNever = true)
          val wrapped = wrap(wrapping, driverConnection)
          val pluginPool = pool(wrapped.factory)
          try {
            hangUntilClosedAfterTimeout(pluginPool)
            eventually {
              driverConnection.closeCount should be >= 1
              wrapped.proxiesThatSawClose shouldBe wrapped.proxies
            }
            // each pool of the url hands out another connection, from the innermost, as an outer pool takes the
            // connection from the inner one
            wrapped.pools.reverse.foreach { urlPool =>
              val connection = handedOut(urlPool)
              connection.map(unwrapAll) should not be empty
              unwrapAll(connection.get) should not be theSameInstanceAs(driverConnection)
              Mono.from(connection.get.close()).block(JDuration.ofSeconds(5))
            }
          } finally {
            pluginPool.dispose()
            wrapped.pools.foreach(_.dispose())
          }
        }
      }

    "reuse the connection closed after timeout if r2dbc-proxy wraps r2dbc-pool, which is why that order is rejected" in {
      val driverConnection = new FakeConnection(beginTransactionNever = true)
      val wrapped = wrap(List("proxy", "pool"), driverConnection)
      val pluginPool = pool(wrapped.factory)
      try {
        hangUntilClosedAfterTimeout(pluginPool)
        // closing the proxy's connection returns the driver connection to the inner pool, which hands it out again
        eventually {
          wrapped.proxiesThatSawClose shouldBe wrapped.proxies
          handedOut(wrapped.pools.head).map(unwrapAll) shouldBe Some(driverConnection)
        }
        driverConnection.closeCount shouldBe 0
      } finally {
        pluginPool.dispose()
        wrapped.pools.foreach(_.dispose())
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
      val selfUnwrapping = new SelfUnwrappingConnection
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

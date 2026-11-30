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

package org.apache.pekko.persistence.r2dbc

import java.time.{ Duration => JDuration }
import java.util.concurrent.CompletableFuture

import scala.concurrent.duration._

import io.r2dbc.h2.H2ConnectionFactory
import io.r2dbc.pool.ConnectionPool
import io.r2dbc.pool.ConnectionPoolConfiguration
import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.ConnectionFactoryMetadata
import reactor.core.publisher.Mono

import org.apache.pekko
import pekko.Done
import pekko.persistence.r2dbc.internal.R2dbcExecutor.PublisherOps

import org.reactivestreams.Publisher

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.matchers.should.Matchers
import org.scalatest.wordspec.AnyWordSpec

class ConnectionPoolWarmupSpec extends AnyWordSpec with Matchers with ScalaFutures {

  // shorter than the acquire-timeout, so that a request the pool doesn't serve after the warmup fails the test
  implicit override val patienceConfig: PatienceConfig = PatienceConfig(timeout = 10.seconds, interval = 50.millis)

  // the warmup takes the only permit of the pool
  private def createPool(connectionFactory: ConnectionFactory): ConnectionPool =
    new ConnectionPool(
      ConnectionPoolConfiguration
        .builder(connectionFactory)
        .initialSize(1)
        .maxSize(1)
        .maxAcquireTime(JDuration.ofSeconds(30))
        .build())

  /** Opens connections once the gate is completed, to make the warmup of the pool as slow as the test needs. */
  private class GatedConnectionFactory(name: String, gate: CompletableFuture[Done]) extends ConnectionFactory {
    private val underlying = H2ConnectionFactory.inMemory(name)

    override def create(): Publisher[? <: Connection] =
      Mono.fromCompletionStage(gate).`then`(Mono.from[Connection](underlying.create()))

    override def getMetadata: ConnectionFactoryMetadata = underlying.getMetadata
  }

  "The connection pool" should {

    "serve a request that started waiting for a connection during the warmup" in {
      val gate = new CompletableFuture[Done]
      val pool = createPool(new GatedConnectionFactory("warmup-serves", gate))
      try {
        ConnectionFactoryProvider.warmup(pool)
        // the warmup has the only permit and is opening the connection, so the request has to wait
        val connection = pool.create().asFuture()
        connection.isCompleted shouldBe false

        gate.complete(Done)

        connection.futureValue.close().asFutureDone().futureValue shouldBe Done
        // the connection that was acquired to serve the waiting requests was released
        pool.create().asFuture().futureValue.close().asFutureDone().futureValue shouldBe Done
      } finally pool.dispose()
    }

    "serve a request that started waiting for a connection during a warmup that failed" in {
      val gate = new CompletableFuture[Done]
      val pool = createPool(new GatedConnectionFactory("warmup-fails", gate))
      try {
        ConnectionFactoryProvider.warmup(pool)
        val connection = pool.create().asFuture()
        connection.isCompleted shouldBe false

        // only the warmup is waiting for the gate, and fails
        gate.completeExceptionally(new IllegalStateException("connection refused"))

        // the request opens the connection itself and fails too, instead of waiting for acquire-timeout
        connection.failed.futureValue.getMessage should include("connection refused")
      } finally pool.dispose()
    }

  }

}

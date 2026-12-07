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

package org.apache.pekko.persistence.r2dbc.query

import java.time.Instant
import java.util.concurrent.TimeUnit

import scala.annotation.tailrec
import scala.concurrent.duration._

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.NoOffset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichStatement
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.stream.scaladsl.Sink
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

import io.r2dbc.spi.Connection
import io.r2dbc.spi.Statement
import reactor.core.publisher.Mono

object EventsBySliceBacktrackingLateCommitSpec {
  private val config = ConfigFactory
    .parseString("""
    pekko.persistence.r2dbc {
      # for the backtracking rounds that read past the position of the normal queries, the events of the test are
      # written directly to the database and not published
      journal.publish-events = on
      query {
        backtracking-progress-when-idle = on
        refresh-interval = 200 millis
        # The backtracking queries of a round that starts when the query is caught up read the events of the test
        # many seconds before the normal queries do.
        behind-current-time = 20 seconds
        backtracking.behind-current-time = 200 millis
      }
    }
    """)
    .withFallback(TestConfig.config)
}

class EventsBySliceBacktrackingLateCommitSpec
    extends ScalaTestWithActorTestKit(EventsBySliceBacktrackingLateCommitSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  private val settings = QuerySettings(system.settings.config.getConfig("pekko.persistence.r2dbc.query"))
  private implicit val journalPayloadCodec: PayloadCodec = settings.journalPayloadCodec
  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
  private val stringSerializer = SerializationExtension(system).serializerFor(classOf[String])

  private def insertEvent(
      connection: Connection,
      persistenceId: String,
      seqNr: Long,
      timestamp: Instant,
      event: String): Statement = {
    implicit val dialect: Dialect = settings.dialect
    val insertEventSql = sql"""
      INSERT INTO ${settings.journalTableWithSchema}
      (slice, entity_type, persistence_id, seq_nr, db_timestamp, writer, adapter_manifest, event_ser_id, event_ser_manifest, event_payload)
      VALUES (?, ?, ?, ?, ?, '', '', ?, ?, ?)"""

    connection
      .createStatement(insertEventSql)
      .bind(0, query.sliceForPersistenceId(persistenceId))
      .bind(1, PersistenceId.extractEntityType(persistenceId))
      .bind(2, persistenceId)
      .bind(3, seqNr)
      .bind(4, timestamp)
      .bind(5, stringSerializer.identifier)
      .bind(6, "")
      .bindPayload(7, stringSerializer.toBinary(event))
  }

  private def await[T](mono: Mono[T]): T = mono.toFuture.get(10, TimeUnit.SECONDS)

  "eventsBySlices backtracking" should {

    "find an event that is committed after backtracking has read a later event, before the normal queries" in {
      val entityType = nextEntityType()
      val lateCommitPid = nextPid(entityType)
      val otherPid = nextPid(entityType)

      val now = InstantFactory.now()
      // a stored offset from before the events
      val offset = TimestampOffset(now.minusSeconds(60), Map.empty)
      // Old enough for the backtracking queries, also when the clocks of the test and the database differ, and not
      // old enough for the normal queries until 10 seconds from now.
      val lateCommitTimestamp = now.minusSeconds(10)
      val otherTimestamp = now.minusSeconds(9)

      // The first query of the read journal may create the tables and indexes (H2), which would wait for the open
      // transaction below.
      query
        .currentEventsBySlices[String](entityType, 0, persistenceExt.numberOfSlices - 1, NoOffset)
        .runWith(Sink.ignore)
        .futureValue

      // the transaction of the earlier event is still open when the later event of another entity is committed
      val connection = await(Mono.from(connectionFactoryProvider.create()))
      try {
        await(Mono.from(connection.beginTransaction()))
        R2dbcExecutor
          .updateOneInTx(insertEvent(connection, lateCommitPid, 1L, lateCommitTimestamp, "late-commit"))(
            system.executionContext)
          .futureValue shouldBe 1
        r2dbcExecutor
          .updateOne("test insert")(insertEvent(_, otherPid, 1L, otherTimestamp, "other"))
          .futureValue shouldBe 1

        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          query
            .eventsBySlices[String](entityType, 0, persistenceExt.numberOfSlices - 1, offset)
            .runWith(TestSink[EventEnvelope[String]]()(system.classicSystem))
            .request(100000)

        @tailrec def receiveUntil(
            received: Vector[EventEnvelope[String]],
            condition: EventEnvelope[String] => Boolean): Vector[EventEnvelope[String]] = {
          val env = result.expectNext(40.seconds)
          if (condition(env)) received :+ env
          else receiveUntil(received :+ env, condition)
        }

        // Backtracking reads the later event first, in a round that started when the query was caught up, and then
        // the normal queries read it. The earlier event isn't visible to any of them.
        val beforeCommit =
          receiveUntil(Vector.empty, env => env.persistenceId == otherPid && env.source == EnvelopeOrigin.SourceQuery)
        beforeCommit.map(_.persistenceId).toSet shouldBe Set(otherPid)
        beforeCommit.head.source shouldBe EnvelopeOrigin.SourceBacktracking

        await(Mono.from(connection.commitTransaction()).`then`(Mono.just(true)))

        // The normal queries have read past the earlier event, and it wasn't published, so only backtracking can
        // find it. That requires that backtracking still reads from before the event.
        val afterCommit = receiveUntil(Vector.empty, _.persistenceId == lateCommitPid)
        val lateCommitEnvelope = afterCommit.last
        lateCommitEnvelope.source shouldBe EnvelopeOrigin.SourceBacktracking
        lateCommitEnvelope.sequenceNr shouldBe 1L

        result.cancel()
      } finally await(Mono.from(connection.close()).`then`(Mono.just(true)))
    }
  }
}

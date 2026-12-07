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

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.LoggingTestKit
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.internal.pubsub.TopicImpl
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.Persister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichStatement
import pekko.persistence.r2dbc.internal.PubSub
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

object EventsBySlicePubSubBacktrackingProgressSpec {
  private val config = ConfigFactory
    .parseString("""
    pekko.persistence.r2dbc {
      journal.publish-events = on
      query {
        backtracking-progress-when-idle = on
        refresh-interval = 200 millis
        # The events that are written during the tests are not emitted by the database queries, only via pub-sub.
        # The tests can't pass by receiving them from the database, however slow the test run is.
        behind-current-time = 5 minutes
        backtracking {
          # Backtracking can't emit them either. A backtracking round that starts when the query is caught up reads
          # up to this long before the database time, which is past the position of the database query.
          behind-current-time = 5 minutes
          # more than backtracking.behind-current-time plus the duration of a test: a published event is that far
          # ahead of the progress of the latest backtracking round
          window = 15 minutes
        }
      }
    }
    # for waiting on the backtracking progress
    pekko.actor.testkit.typed.filter-leeway = 20.seconds
    """)
    .withFallback(TestConfig.config)
}

class EventsBySlicePubSubBacktrackingProgressSpec
    extends ScalaTestWithActorTestKit(EventsBySlicePubSubBacktrackingProgressSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  private val settings = QuerySettings(system.settings.config.getConfig("pekko.persistence.r2dbc.query"))
  private implicit val journalPayloadCodec: PayloadCodec = settings.journalPayloadCodec
  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
  private val stringSerializer = SerializationExtension(system).serializerFor(classOf[String])

  // far more than the backtracking window ago
  private val longAgo = java.time.Duration.ofHours(1)

  // to be able to store an event with a timestamp in the past, instead of idling for the backtracking window
  private def writeEvent(slice: Int, persistenceId: String, seqNr: Long, timestamp: Instant, event: String): Unit = {
    implicit val dialect: Dialect = settings.dialect
    val insertEventSql = sql"""
      INSERT INTO ${settings.journalTableWithSchema}
      (slice, entity_type, persistence_id, seq_nr, db_timestamp, writer, adapter_manifest, event_ser_id, event_ser_manifest, event_payload)
      VALUES (?, ?, ?, ?, ?, '', '', ?, ?, ?)"""
    val entityType = PersistenceId.extractEntityType(persistenceId)

    val result = r2dbcExecutor.updateOne("test writeEvent") { connection =>
      connection
        .createStatement(insertEventSql)
        .bind(0, slice)
        .bind(1, entityType)
        .bind(2, persistenceId)
        .bind(3, seqNr)
        .bind(4, timestamp)
        .bind(5, stringSerializer.identifier)
        .bind(6, "")
        .bindPayload(7, stringSerializer.toBinary(event))
    }
    result.futureValue shouldBe 1
  }

  private class Setup {
    val entityType = nextEntityType()
    val persistenceId = nextPid(entityType)
    val slice = query.sliceForPersistenceId(persistenceId)
    val probe = createTestProbe[Done]()

    def startQuery(offset: Offset): TestSubscriber.Probe[EventEnvelope[String]] = {
      val result =
        query
          .eventsBySlices[String](entityType, slice, slice, offset)
          .runWith(TestSink[EventEnvelope[String]]()(system.classicSystem))
          .request(100)

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](entityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }
      result
    }

    // Runs the block and waits until skipPubSubTooFarAhead has received the progress of a backtracking round that
    // was completed while the query was caught up.
    def awaitBacktrackingProgress[T](block: => T): T =
      LoggingTestKit
        .debug(s"Backtracking of entity type [$entityType] from slice [$slice] has read all events before")
        .expect(block)

    // The event is too recent to be emitted by the database query or by backtracking, so it can only arrive via
    // pub-sub. If it would be dropped as too far ahead of backtracking this fails by not receiving it.
    def persistAndExpectFromPubSub(
        result: TestSubscriber.Probe[EventEnvelope[String]],
        event: String,
        seqNr: Long): Unit = {
      val persister = spawn(TestActors.Persister(persistenceId))
      persister ! PersistWithAck(event, probe.ref)
      probe.expectMessage(Done)

      val env = result.expectNext()
      env.event shouldBe event
      env.sequenceNr shouldBe seqNr
      env.source shouldBe EnvelopeOrigin.SourcePubSub
    }
  }

  "eventsBySlices with pub-sub and backtracking" should {

    "accept pub-sub events after an idle period longer than the backtracking window" in new Setup {
      // the latest event is from long ago, as it is after a long idle period
      writeEvent(slice, persistenceId, 1L, InstantFactory.now().minus(longAgo), "e-1")

      val result = awaitBacktrackingProgress {
        val r = startQuery(NoOffset)
        // from the query, and then from backtracking, which is the latest backtracking event for the pub-sub events
        r.expectNext().source shouldBe EnvelopeOrigin.SourceQuery
        r.expectNext().source shouldBe EnvelopeOrigin.SourceBacktracking
        r
      }

      // Without the backtracking progress this is dropped as too far ahead of the latest backtracking event (e-1).
      persistAndExpectFromPubSub(result, "e-2", seqNr = 2L)

      result.cancel()
    }

    "accept the first pub-sub event after a start, once backtracking has run" in new Setup {
      // Started from a stored offset, with nothing for backtracking to find after it. Without the backtracking
      // progress all pub-sub events are dropped until there is a first event from backtracking.
      val startOffset = TimestampOffset(InstantFactory.now().minus(longAgo), Map.empty)

      val result = awaitBacktrackingProgress {
        startQuery(startOffset)
      }

      persistAndExpectFromPubSub(result, "e-1", seqNr = 1L)

      result.cancel()
    }
  }
}

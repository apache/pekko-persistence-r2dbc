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

import scala.annotation.tailrec
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.Persister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object EventsBySliceStartingFromSnapshotBacktrackingSpec {
  // resolved together with the defaults so that the snapshot plugin also sees start-from-snapshot.enabled
  def config: Config =
    ConfigFactory.load(
      ConfigFactory
        .parseString("""
    pekko.persistence.r2dbc {
      journal.publish-events = on
      query {
        backtracking-progress-when-idle = on
        start-from-snapshot.enabled = true
        refresh-interval = 200 millis
        # The backtracking queries of a round that starts when the query is caught up read recent events several
        # seconds before the normal queries do.
        behind-current-time = 4 seconds
        backtracking.behind-current-time = 200 millis
        # to see when the normal queries have read an event that was already emitted via pub-sub
        deduplicate-capacity = 0
      }
    }
    """)
        .withFallback(TestConfig.unresolvedConfig))
}

class EventsBySliceStartingFromSnapshotBacktrackingSpec
    extends ScalaTestWithActorTestKit(EventsBySliceStartingFromSnapshotBacktrackingSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  "eventsBySlicesStartingFromSnapshots with pub-sub and backtracking" should {

    "not emit events before the snapshot when backtracking reads them before the normal queries" in {
      val entityType = nextEntityType()
      val persistenceId = PersistenceId.ofUniqueId(nextPid(entityType))
      val slice = query.sliceForPersistenceId(persistenceId.id)
      val snapshotAckProbe = createTestProbe[Long]()
      val persister = spawn(TestActors.Persister.withSnapshotAck(persistenceId, Set.empty, snapshotAckProbe.ref))
      val probe = createTestProbe[Done]()

      // a stored offset from before the events and the snapshot
      val offset = TimestampOffset(InstantFactory.now().minusSeconds(60), Map.empty)

      persister ! PersistWithAck("e-1", probe.ref)
      probe.expectMessage(Done)
      persister ! PersistWithAck("e-2", probe.ref)
      probe.expectMessage(Done)
      persister ! PersistWithAck("e-3-snap", probe.ref)
      probe.expectMessage(Done)
      snapshotAckProbe.expectMessage(3L)

      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query
          .eventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, offset, snap => snap)
          .runWith(TestSink[EventEnvelope[String]]()(system.classicSystem))
          .request(100)

      val snapshotEnvelope = result.expectNext()
      snapshotEnvelope.source shouldBe EnvelopeOrigin.SourceSnapshot
      snapshotEnvelope.sequenceNr shouldBe 3L
      snapshotEnvelope.event shouldBe "e-1|e-2|e-3-snap"

      // The normal queries haven't read e-1 to e-3 yet, because of their behind-current-time, but backtracking will
      // read them before that. The normal queries read them before they read e-4.
      persister ! PersistWithAck("e-4", probe.ref)
      probe.expectMessage(Done)

      @tailrec def receiveUntil(
          seqNr: Long,
          source: String,
          received: Vector[EventEnvelope[String]]): Vector[EventEnvelope[String]] = {
        val env = result.expectNext(20.seconds)
        if (env.sequenceNr == seqNr && env.source == source) received :+ env
        else receiveUntil(seqNr, source, received :+ env)
      }
      val untilQuery = receiveUntil(4L, EnvelopeOrigin.SourceQuery, Vector.empty)
      untilQuery.last.event shouldBe "e-4"

      // The backtracking rounds before this didn't keep their position, because they were ahead of the normal
      // queries. The next round reads e-1 to e-4 again, and it is the first one to emit e-4 after the normal queries.
      val untilBacktracking = receiveUntil(4L, EnvelopeOrigin.SourceBacktracking, Vector.empty)

      // a later event is still emitted, and when the normal queries have read it backtracking has run again
      persister ! PersistWithAck("e-5", probe.ref)
      probe.expectMessage(Done)
      val untilLaterEvent = receiveUntil(5L, EnvelopeOrigin.SourceQuery, Vector.empty)
      untilLaterEvent.last.event shouldBe "e-5"

      // e-4 and e-5 may also have been emitted from pub-sub and from backtracking, but nothing from before the
      // snapshot, from any source
      val received = untilQuery ++ untilBacktracking ++ untilLaterEvent
      received.map(_.sequenceNr).toSet shouldBe Set(4L, 5L)

      result.cancel()
    }
  }
}

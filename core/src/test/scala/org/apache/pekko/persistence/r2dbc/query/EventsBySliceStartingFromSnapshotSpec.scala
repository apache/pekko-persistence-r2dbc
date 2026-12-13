/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2022 - 2023 Lightbend Inc. <https://www.lightbend.com>
 */

package org.apache.pekko.persistence.r2dbc.query

import java.time.Instant

import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.TimestampOffset.toTimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.Persister
import pekko.persistence.r2dbc.TestActors.Persister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.cleanup.scaladsl.EventSourcedCleanup
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.query.javadsl.{ R2dbcReadJournal => JavadslR2dbcReadJournal }
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.time.Millis
import org.scalatest.time.Span
import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object EventsBySliceStartingFromSnapshotSpec {
  sealed trait QueryType
  case object Live extends QueryType
  case object Current extends QueryType

  // resolved together with the defaults so that the snapshot plugin also sees start-from-snapshot.enabled
  def config: Config =
    ConfigFactory.load(
      ConfigFactory
        .parseString("""
    pekko.persistence.r2dbc.query.start-from-snapshot.enabled = true
    pekko.persistence.r2dbc.deferred-snapshot-query = ${pekko.persistence.r2dbc.query}
    pekko.persistence.r2dbc.deferred-snapshot-query.start-from-snapshot.defer-slice-offsets = true

    # This test is not using backtracking, so increase behind-current-time to
    # reduce risk of missing events
    pekko.persistence.r2dbc.query.behind-current-time = 500 millis

    pekko.persistence.r2dbc.journal.publish-events = off

    pekko.persistence.r2dbc.retained-snapshot-query = ${pekko.persistence.r2dbc.query}
    pekko.persistence.r2dbc.retained-snapshot-query {
      start-from-snapshot.defer-slice-offsets = true
      behind-current-time = 0 millis
      refresh-interval = 50 millis
      backtracking {
        enabled = on
        window = 2 minutes
        behind-current-time = 0 millis
      }
    }
    """)
        .withFallback(TestConfig.backtrackingDisabledConfig)
        .withFallback(TestConfig.unresolvedConfig))
}

class EventsBySliceStartingFromSnapshotSpec
    extends ScalaTestWithActorTestKit(EventsBySliceStartingFromSnapshotSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import EventsBySliceStartingFromSnapshotSpec._

  override def typedSystem: ActorSystem[?] = system

  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)
  private lazy val deferredQuery =
    PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal]("pekko.persistence.r2dbc.deferred-snapshot-query")
  private lazy val retainedSnapshotQuery =
    PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal]("pekko.persistence.r2dbc.retained-snapshot-query")

  // Snapshots of the Persister is string concatenation of the events
  private def expectedSnapshotEvent(seqNr: Long): String = (1L to seqNr).map(i => s"e-$i").mkString("|") + "-snap"

  private class Setup {
    val entityType = nextEntityType()
    val persistenceId = PersistenceId.ofUniqueId(nextPid(entityType))
    val slice = query.sliceForPersistenceId(persistenceId.id)
    val snapshotAckProbe = createTestProbe[Long]()
    val persister = spawn(TestActors.Persister.withSnapshotAck(persistenceId, Set.empty, snapshotAckProbe.ref))
    val probe = createTestProbe[Done]()
    val sinkProbe = TestSink[EventEnvelope[String]]()(system.classicSystem)
  }

  private class RetainedSnapshotSetup extends Setup {
    private val streamTimeout = 10.seconds
    private val resultTimeout = timeout(Span((streamTimeout + 2.seconds).toMillis, Millis))

    persist(persister, "checkpoint-snap")
    snapshotAckProbe.expectMessage(1L)
    val snapshotTimestamp: Instant = retainedSnapshotQuery.timestampOf(persistenceId.id, 1L)
      .futureValue(resultTimeout)
      .getOrElse(fail("The event that triggered the snapshot was not persisted"))

    private def persist(actor: ActorRef[Persister.Command], event: String): Unit = {
      actor ! PersistWithAck(event, probe.ref)
      probe.expectMessage(Done)
    }

    def persistSuccessor(): Unit = persist(persister, "successor")

    def cleanupThroughSnapshot(): Unit = {
      testKit.stop(persister)
      new EventSourcedCleanup(system).cleanupBeforeSnapshot(persistenceId.id).futureValue(resultTimeout) shouldBe Done
      retainedSnapshotQuery.timestampOf(persistenceId.id, 1L).futureValue(resultTimeout) shouldBe None
    }

    def ageSuccessor(timestamp: Instant): Unit = {
      // Age the already persisted fixture row, not the snapshot, independently of the test clock.
      r2dbcExecutor
        .updateOne("age the retained successor") { connection =>
          connection
            .createStatement(TestConfig.dialectSql(
              s"UPDATE ${journalSettings.journalTableWithSchema} SET db_timestamp = ? WHERE persistence_id = ? AND seq_nr = ?"))
            .bind(0, timestamp)
            .bind(1, persistenceId.id)
            .bind(2, 2L)
        }
        .futureValue(resultTimeout) shouldBe 1L
      retainedSnapshotQuery.timestampOf(persistenceId.id, 2L).futureValue(resultTimeout) shouldBe Some(timestamp)
    }

    def currentEvents(): Seq[EventEnvelope[String]] =
      retainedSnapshotQuery
        .currentEventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, NoOffset, identity)
        .completionTimeout(streamTimeout)
        .runWith(Sink.seq)
        .futureValue(resultTimeout)

    private def live(offset: Offset): Source[EventEnvelope[String], NotUsed] =
      retainedSnapshotQuery
        .eventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, offset, identity)
        .completionTimeout(streamTimeout)

    def readCheckpoint(): EventEnvelope[String] =
      // Sink.head cancels delivery after the first envelope, so no event after the checkpoint was processed.
      live(NoOffset).runWith(Sink.head).futureValue(resultTimeout)

    def liveThroughTail(offset: Offset): Seq[EventEnvelope[String]] = {
      val tailId = Iterator
        .continually(nextPid(entityType))
        .take(32 * persistenceExt.numberOfSlices)
        .find(id => retainedSnapshotQuery.sliceForPersistenceId(id) == slice)
        .map(PersistenceId.ofUniqueId(_))
        .getOrElse(fail("Could not create an independent persistence ID in the snapshot slice"))
      def isTail(envelope: EventEnvelope[String]): Boolean =
        envelope.persistenceId == tailId.id && envelope.sequenceNr == 1L && envelope.eventOption.contains("tail")

      val result =
        live(offset).takeWhile(envelope => !isTail(envelope), inclusive = true).runWith(Sink.seq)
      persist(spawn(TestActors.Persister(tailId)), "tail")
      val envelopes = result.futureValue(resultTimeout)
      withClue("The live query never reached the independently committed tail: ") {
        envelopes.lastOption.exists(isTail) shouldBe true
      }
      envelopes
    }

    def expectSnapshot(envelope: EventEnvelope[String]): Unit = {
      envelope.persistenceId shouldBe persistenceId.id
      envelope.sequenceNr shouldBe 1L
      EnvelopeOrigin.fromSnapshot(envelope) shouldBe true
      envelope.timestamp shouldBe snapshotTimestamp.toEpochMilli
      envelope.event shouldBe "checkpoint-snap"
    }

    def expectSuccessor(envelope: EventEnvelope[String], timestamp: Instant): Unit = {
      envelope.persistenceId shouldBe persistenceId.id
      envelope.sequenceNr shouldBe 2L
      envelope.timestamp shouldBe timestamp.toEpochMilli
      val payload =
        if (EnvelopeOrigin.fromBacktracking(envelope)) {
          // Only look up an omitted backtracking payload after observing the exact source envelope.
          envelope.eventOption.orElse(
            retainedSnapshotQuery.loadEnvelope[String](envelope.persistenceId, envelope.sequenceNr)
              .futureValue(resultTimeout).eventOption)
        } else {
          EnvelopeOrigin.fromQuery(envelope) shouldBe true
          envelope.eventOption
        }
      payload shouldBe Some("successor")
    }
  }

  "eventsBySlicesStartingFromSnapshots after snapshot trigger cleanup" should {
    "emit the retained snapshot without its triggering journal event" in new RetainedSnapshotSetup {
      cleanupThroughSnapshot()
      val current = currentEvents()
      val live = liveThroughTail(NoOffset).filter(_.persistenceId == persistenceId.id)
      for (envelopes <- Seq(current, live)) {
        envelopes.size shouldBe 1
        expectSnapshot(envelopes.head)
      }
    }

    // This fixture deliberately inverts timestamps, which is outside the contract of a monotonic journal.
    if (TestConfig.dialect == Dialect.Postgres && !journalSettings.dbTimestampMonotonicIncreasing) {
      "resume with the retained later sequence even when it has an earlier timestamp" in new RetainedSnapshotSetup {
        persistSuccessor()
        cleanupThroughSnapshot()
        // Older than the configured two-minute backtracking window.
        val successorTimestamp = snapshotTimestamp.minusSeconds(600)
        ageSuccessor(successorTimestamp)

        val current = currentEvents()
        current.size shouldBe 2
        expectSnapshot(current.head)
        EnvelopeOrigin.fromQuery(current(1)) shouldBe true
        expectSuccessor(current(1), successorTimestamp)

        val snapshot = readCheckpoint()
        expectSnapshot(snapshot)
        val resumed = liveThroughTail(snapshot.offset)
        val successor = resumed.find(env => env.persistenceId == persistenceId.id && env.sequenceNr == 2L)
          .getOrElse(fail(s"Retained successor ${persistenceId.id}/2 not delivered after resuming from the snapshot"))
        expectSuccessor(successor, successorTimestamp)

        // Assert these after delivery so the baseline fails specifically because it loses an event.
        val checkpoint = toTimestampOffset(snapshot.offset)
        checkpoint.timestamp shouldBe TimestampOffset.Zero.timestamp
        checkpoint.seen shouldBe Map.empty[String, Long]
        checkpoint.readTimestamp shouldBe snapshotTimestamp
      }
    }
  }

  List[QueryType](Current, Live).foreach { queryType =>
    def doQuery(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        offset: Offset,
        queryImpl: R2dbcReadJournal = query): Source[EventEnvelope[String], NotUsed] =
      queryType match {
        case Live =>
          queryImpl.eventsBySlicesStartingFromSnapshots[String, String](
            entityType,
            minSlice,
            maxSlice,
            offset,
            snap => snap)
        case Current =>
          queryImpl.currentEventsBySlicesStartingFromSnapshots[String, String](
            entityType,
            minSlice,
            maxSlice,
            offset,
            snap => snap)
      }

    def assertFinished(probe: TestSubscriber.Probe[EventEnvelope[String]]): Unit =
      queryType match {
        case Live =>
          probe.expectNoMessage()
          probe.cancel()
        case Current =>
          probe.expectComplete()
      }

    s"$queryType eventsBySlicesStartingFromSnapshots" should {
      "keep uncovered events reachable after resuming from a deferred snapshot offset" in new Setup {
        val olderPid = PersistenceId.ofUniqueId(nextPid(entityType))
        val olderSlice = query.sliceForPersistenceId(olderPid.id)
        val minSlice = math.min(slice, olderSlice)
        val maxSlice = math.max(slice, olderSlice)

        persister ! PersistWithAck("e-1", probe.ref)
        probe.expectMessage(Done)

        val start = toTimestampOffset(
          query
            .currentEventsBySlices[String](entityType, minSlice, maxSlice, NoOffset)
            .runWith(Sink.head)
            .futureValue
            .offset)
        start.seen shouldBe Map(persistenceId.id -> 1L)

        val olderPersister = spawn(TestActors.Persister.withSnapshotAck(olderPid, Set.empty, snapshotAckProbe.ref))
        olderPersister ! PersistWithAck("older-uncovered", probe.ref)
        probe.expectMessage(Done)
        val olderTimestamp = query.timestampOf(olderPid.id, 1L).futureValue.get

        persister ! PersistWithAck("e-2-snap", probe.ref)
        probe.expectMessage(Done)
        snapshotAckProbe.expectMessage(2L)
        val snapshotTimestamp = query.timestampOf(persistenceId.id, 2L).futureValue.get
        olderTimestamp.isAfter(start.timestamp) shouldBe true
        olderTimestamp.isBefore(snapshotTimestamp) shouldBe true

        persister ! PersistWithAck("e-3", probe.ref)
        probe.expectMessage(Done)
        val tailTimestamp = query.timestampOf(persistenceId.id, 3L).futureValue.get

        val legacy = doQuery(entityType, minSlice, maxSlice, start).runWith(Sink.head).futureValue
        EnvelopeOrigin.fromSnapshot(legacy) shouldBe true
        toTimestampOffset(legacy.offset).timestamp shouldBe snapshotTimestamp

        val first = doQuery(entityType, minSlice, maxSlice, start, deferredQuery).runWith(sinkProbe).request(1)
        val checkpoint =
          try {
            val snapshot = first.expectNext()
            EnvelopeOrigin.fromSnapshot(snapshot) shouldBe true
            snapshot.persistenceId shouldBe persistenceId.id
            snapshot.event shouldBe expectedSnapshotEvent(2)
            snapshot.timestamp shouldBe snapshotTimestamp.toEpochMilli
            val offset = toTimestampOffset(snapshot.offset)
            offset.timestamp shouldBe start.timestamp
            offset.seen shouldBe Map(persistenceId.id -> 1L)
            offset.readTimestamp shouldBe snapshotTimestamp
            offset
          } finally first.cancel()

        val resumed = doQuery(entityType, minSlice, maxSlice, checkpoint, deferredQuery).runWith(sinkProbe).request(2)
        val ordinaryCheckpoint =
          try {
            resumed.expectNext().event shouldBe expectedSnapshotEvent(2)
            val older = resumed.expectNext()
            older.persistenceId shouldBe olderPid.id
            older.event shouldBe "older-uncovered"
            EnvelopeOrigin.fromQuery(older) shouldBe true
            val offset = toTimestampOffset(older.offset)
            offset.timestamp shouldBe olderTimestamp
            offset.seen shouldBe Map(olderPid.id -> 1L)
            offset
          } finally resumed.cancel()

        val tail = doQuery(entityType, minSlice, maxSlice, ordinaryCheckpoint, deferredQuery)
          .runWith(sinkProbe)
          .request(3)
        try {
          val again = tail.expectNext()
          EnvelopeOrigin.fromSnapshot(again) shouldBe true
          again.event shouldBe expectedSnapshotEvent(2)
          val offset = toTimestampOffset(again.offset)
          offset.timestamp shouldBe olderTimestamp
          offset.seen shouldBe Map(olderPid.id -> 1L)
          val next = tail.expectNext()
          EnvelopeOrigin.fromQuery(next) shouldBe true
          next.persistenceId shouldBe persistenceId.id
          next.sequenceNr shouldBe 3L
          next.event shouldBe "e-3"
          val tailOffset = toTimestampOffset(next.offset)
          tailOffset.timestamp shouldBe tailTimestamp
          tailOffset.seen shouldBe Map(persistenceId.id -> 3L)
          if (queryType == Current) tail.expectComplete()
        } finally tail.cancel()
      }

      "return all snapshots and events for NoOffset" in new Setup {
        for (i <- 1 to 20) {
          if (i == 17) {
            persister ! PersistWithAck(s"e-$i-snap", probe.ref)
            snapshotAckProbe.expectMessage(17L)
          } else
            persister ! PersistWithAck(s"e-$i", probe.ref)
          probe.expectMessage(Done)
        }
        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          doQuery(entityType, slice, slice, NoOffset)
            .runWith(sinkProbe)
            .request(21)

        val snapshotEnv = result.expectNext()
        snapshotEnv.event shouldBe expectedSnapshotEvent(17)
        EnvelopeOrigin.fromSnapshot(snapshotEnv) shouldBe true
        for (i <- 18 to 20) {
          val env = result.expectNext()
          env.event shouldBe s"e-$i"
          EnvelopeOrigin.fromSnapshot(env) shouldBe false
        }
        assertFinished(result)
      }

      "only return snapshots and events after an offset" in new Setup {
        for (i <- 1 to 20) {
          if (i == 3) {
            persister ! PersistWithAck(s"e-$i-snap", probe.ref)
            snapshotAckProbe.expectMessage(3L)
          } else
            persister ! PersistWithAck(s"e-$i", probe.ref)
          probe.expectMessage(Done)
        }

        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          doQuery(entityType, slice, slice, NoOffset)
            .runWith(sinkProbe)
            .request(21)

        // we want to start next query from offset corresponding to 10
        // first two events are not included because of snapshot at 3
        result.expectNextN(9 - 2)
        val offset = result.expectNext().offset
        result.cancel()

        val withOffset =
          doQuery(entityType, slice, slice, offset)
            .runWith(TestSink[EventEnvelope[String]]()(system.classicSystem))
        withOffset.request(12)
        for (i <- 11 to 20) {
          // doesn't include the snapshot because that was before the offset
          withOffset.expectNext().event shouldBe s"e-$i"
        }
        assertFinished(withOffset)
      }

      "use same timestamp for the snapshot as the event" in new Setup {
        for (i <- 1 to 20) {
          if (i == 17) {
            persister ! PersistWithAck(s"e-$i-snap", probe.ref)
            snapshotAckProbe.expectMessage(17L)
          } else
            persister ! PersistWithAck(s"e-$i", probe.ref)
          probe.expectMessage(Done)
        }
        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          doQuery(entityType, slice, slice, NoOffset)
            .runWith(sinkProbe)
            .request(21)

        val snapEnvelope = result.expectNextN(3).head
        val eventEnvelope = query.loadEnvelope[String](snapEnvelope.persistenceId, snapEnvelope.sequenceNr).futureValue
        toTimestampOffset(snapEnvelope.offset).timestamp shouldBe toTimestampOffset(eventEnvelope.offset).timestamp
        // also verify that the seen Map is populated
        toTimestampOffset(snapEnvelope.offset).seen(snapEnvelope.persistenceId) shouldBe (snapEnvelope.sequenceNr)

        result.cancel()
      }

      "includes tags in snapshot" in new Setup {
        val taggingPersister: ActorRef[Persister.Command] =
          spawn(TestActors.Persister.withSnapshotAck(persistenceId, tags = Set("tag-A"), snapshotAckProbe.ref))

        taggingPersister ! PersistWithAck(s"e-1", probe.ref)
        probe.expectMessage(Done)
        taggingPersister ! PersistWithAck(s"e-2-snap", probe.ref)
        snapshotAckProbe.expectMessage(2L)
        probe.expectMessage(Done)
        taggingPersister ! PersistWithAck(s"e-3", probe.ref)
        probe.expectMessage(Done)

        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          doQuery(entityType, slice, slice, NoOffset)
            .runWith(TestSink())
        result.request(2)

        val snapshotEnvelope = result.expectNext()
        snapshotEnvelope.event shouldBe expectedSnapshotEvent(2)
        snapshotEnvelope.tags shouldBe Set("tag-A")

        val e3Envelope = result.expectNext()
        e3Envelope.event shouldBe "e-3"
        e3Envelope.tags shouldBe Set("tag-A")

        assertFinished(result)
      }

      "include older events of entities without a snapshot for NoOffset" in new Setup {
        val persisterWithoutSnapshot = spawn(TestActors.Persister(PersistenceId.ofUniqueId(nextPid(entityType))))
        persisterWithoutSnapshot ! PersistWithAck("c-1", probe.ref)
        probe.expectMessage(Done)
        persister ! PersistWithAck("e-1-snap", probe.ref)
        snapshotAckProbe.expectMessage(1L)
        probe.expectMessage(Done)

        val result: TestSubscriber.Probe[EventEnvelope[String]] =
          doQuery(entityType, 0, persistenceExt.numberOfSlices - 1, NoOffset)
            .runWith(sinkProbe)
            .request(10)

        result.expectNext().event shouldBe expectedSnapshotEvent(1)
        // c-1 is before the timestamp of the only snapshot
        result.expectNext().event shouldBe "c-1"
        assertFinished(result)
      }

    }
  }

  // tests just relevant for current query
  "Current eventsBySlicesStartingFromSnapshots" should {
    "retrieve from several slices" in new Setup {
      val numberOfPersisters = 20
      val numberOfEvents = 3
      val persistenceIds = (1 to numberOfPersisters).map(_ => PersistenceId.ofUniqueId(nextPid(entityType))).toVector
      val persisters = persistenceIds.map { pid =>
        val ref = testKit.spawn(TestActors.Persister.withSnapshotAck(pid, Set.empty, snapshotAckProbe.ref))
        for (i <- 1 to numberOfEvents) {
          if (i == 2) {
            ref ! PersistWithAck(s"e-$i-snap", probe.ref)
            snapshotAckProbe.expectMessage(i.toLong)
          } else
            ref ! PersistWithAck(s"e-$i", probe.ref)
          probe.expectMessage(Done)
        }
      }

      persistenceExt.numberOfSlices should be(1024)
      val ranges = query.sliceRanges(4)
      ranges(0) should be(0 to 255)
      ranges(1) should be(256 to 511)
      ranges(2) should be(512 to 767)
      ranges(3) should be(768 to 1023)

      val allEnvelopes = (0 until 4).flatMap { rangeIndex =>
        val result =
          query
            .currentEventsBySlicesStartingFromSnapshots[String, String](
              entityType,
              ranges(rangeIndex).min,
              ranges(rangeIndex).max,
              NoOffset,
              snap => snap)
            .runWith(Sink.seq)
            .futureValue
        result.foreach { env =>
          ranges(rangeIndex) should contain(query.sliceForPersistenceId(env.persistenceId))
        }
        result
      }

      val numberOfEventsBeforeSnapshots = numberOfPersisters
      allEnvelopes.size should be(numberOfPersisters * numberOfEvents - numberOfEventsBeforeSnapshots)
    }
  }

  // tests just relevant for live query
  "Live eventsBySlicesStartingFromSnapshots" should {
    "be supported by the javadsl" in new Setup {
      val javadslQuery = PersistenceQuery(testKit.system)
        .getReadJournalFor(classOf[JavadslR2dbcReadJournal], R2dbcReadJournal.Identifier)
      persister ! PersistWithAck("e-1", probe.ref)
      probe.expectMessage(Done)
      persister ! PersistWithAck("e-2-snap", probe.ref)
      snapshotAckProbe.expectMessage(2L)
      probe.expectMessage(Done)
      persister ! PersistWithAck("e-3", probe.ref)
      probe.expectMessage(Done)

      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        javadslQuery
          .eventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, NoOffset,
            (snap: String) => snap)
          .asScala
          .runWith(sinkProbe)
          .request(10)

      result.expectNext().event shouldBe expectedSnapshotEvent(2)
      result.expectNext().event shouldBe "e-3"
      result.expectNoMessage()
      result.cancel()

      javadslQuery
        .currentEventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, NoOffset,
          (snap: String) => snap)
        .asScala
        .map(_.event)
        .runWith(Sink.seq)
        .futureValue shouldBe Seq(expectedSnapshotEvent(2), "e-3")
    }

    "find new events" in new Setup {
      for (i <- 1 to 20) {
        if (i == 17) {
          persister ! PersistWithAck(s"e-$i-snap", probe.ref)
          snapshotAckProbe.expectMessage(17L)
        } else
          persister ! PersistWithAck(s"e-$i", probe.ref)
        probe.expectMessage(Done)
      }
      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query
          .eventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, NoOffset, snap => snap)
          .runWith(sinkProbe)
          .request(21)

      result.expectNext().event shouldBe expectedSnapshotEvent(17)
      for (i <- 18 to 20) {
        result.expectNext().event shouldBe s"e-$i"
      }

      for (i <- 21 to 40) {
        persister ! PersistWithAck(s"e-$i", probe.ref)
        // make sure the query doesn't get an element in its buffer with nothing to take it
        // resulting in it not finishing the query and giving up the session
        result.request(1)
        probe.expectMessage(Done)
      }

      result.request(1)

      for (i <- 21 to 40) {
        result.expectNext().event shouldBe s"e-$i"
      }

      result.cancel()
    }

    "retrieve from several slices" in new Setup {
      val numberOfPersisters = 20
      val numberOfEventsPhase1 = 3
      val numberOfEventsPhase2 = 2

      val persistenceIds = (1 to numberOfPersisters)
        .map(_ => PersistenceId.ofUniqueId(nextPid(entityType)))
        .toVector
      val persisters = persistenceIds.map { pid =>
        val ref = testKit.spawn(TestActors.Persister.withSnapshotAck(pid, Set.empty, snapshotAckProbe.ref))
        for (i <- 1 to numberOfEventsPhase1) {
          if (i == numberOfEventsPhase1) {
            ref ! PersistWithAck(s"e-$i-snap", probe.ref)
            probe.expectMessage(Done)
            snapshotAckProbe.expectMessage(i.toLong)
          } else {
            ref ! PersistWithAck(s"e-$i", probe.ref)
            probe.expectMessage(Done)
          }
        }
        ref
      }

      persistenceExt.numberOfSlices should be(1024)
      val ranges = query.sliceRanges(4)
      ranges(0) should be(0 to 255)
      ranges(1) should be(256 to 511)
      ranges(2) should be(512 to 767)
      ranges(3) should be(768 to 1023)

      val queries: Seq[Source[EventEnvelope[String], NotUsed]] = (0 until 4).map { rangeIndex =>
        query
          .eventsBySlicesStartingFromSnapshots[String, String](
            entityType,
            ranges(rangeIndex).min,
            ranges(rangeIndex).max,
            NoOffset,
            snap => snap)
          .map { env =>
            ranges(rangeIndex) should contain(query.sliceForPersistenceId(env.persistenceId))
            env
          }
      }

      // events before the snapshot are not included
      val numberOfSnapshots = numberOfPersisters
      val expectedNumberOfEvents = numberOfSnapshots + numberOfPersisters * numberOfEventsPhase2

      val allEnvelopes =
        queries(0)
          .merge(queries(1))
          .merge(queries(2))
          .merge(queries(3))
          .take(expectedNumberOfEvents)
          .runWith(Sink.seq[EventEnvelope[String]])

      persisters.foreach { ref =>
        for (i <- 1 to numberOfEventsPhase2) {
          ref ! PersistWithAck(s"e-${numberOfEventsPhase1 + i}", probe.ref)
          probe.expectMessage(Done)
        }
      }

      allEnvelopes.futureValue.size should be(expectedNumberOfEvents)
    }
  }

}

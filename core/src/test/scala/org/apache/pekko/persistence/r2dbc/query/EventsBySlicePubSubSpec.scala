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

package org.apache.pekko.persistence.r2dbc.query

import java.time.Instant

import scala.concurrent.Await
import scala.concurrent.duration._
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.LoggingTestKit
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.internal.pubsub.TopicImpl
import pekko.persistence.FilteredPayload
import pekko.persistence.Persistence
import pekko.persistence.PersistentRepr
import pekko.persistence.SerializedEvent
import pekko.persistence.journal.Tagged
import pekko.persistence.query.NoOffset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.Persister.Persist
import pekko.persistence.r2dbc.TestActors.Persister.PersistAll
import pekko.persistence.r2dbc.TestActors.Persister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.PubSub
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.serialization.Serializers
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.TestSubscriber
import pekko.stream.testkit.scaladsl.TestSink
import pekko.stream.testkit.scaladsl.TestSource
import pekko.stream.typed.scaladsl.ActorFlow

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object EventsBySlicePubSubSpec {
  def config: Config =
    ConfigFactory.load(
      ConfigFactory
        .parseString("""
    pekko.persistence.r2dbc {
      journal.publish-events = on
      journal.publish-events-dynamic {
        throughput-threshold = 50
        throughput-collect-interval = 1 second
      }

      # no recent events from the default live database query, only via pub-sub
      behind-current-time = 5 minutes

      query.start-from-snapshot.enabled = true
      deferred-query = ${pekko.persistence.r2dbc.query}
      deferred-query.start-from-snapshot.defer-slice-offsets = true
      prompt-deferred-query = ${pekko.persistence.r2dbc.deferred-query}
      prompt-deferred-query.behind-current-time = 0s
    }
    pekko.actor.testkit.typed.filter-leeway = 20.seconds
    """)
        .withFallback(TestConfig.backtrackingDisabledConfig.withFallback(TestConfig.unresolvedConfig))
    )
}

class EventsBySlicePubSubSpec
    extends ScalaTestWithActorTestKit(EventsBySlicePubSubSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  private class Setup {
    val setupEntityType = nextEntityType()
    val persistenceId = nextPid(setupEntityType)
    val slice = query.sliceForPersistenceId(persistenceId)
    val persister = spawn(TestActors.Persister(persistenceId))
    val probe = createTestProbe[Done]()
    val sinkProbe = TestSink[EventEnvelope[String]]()(system.classicSystem)
  }

  private def createEnvelope(
      pid: PersistenceId,
      seqNr: Long,
      evt: String,
      time: Instant = Instant.now()): EventEnvelope[String] = {
    EventEnvelope(
      TimestampOffset(time, time, Map(pid.id -> seqNr)),
      pid.id,
      seqNr,
      evt,
      time.toEpochMilli,
      pid.entityTypeHint,
      query.sliceForPersistenceId(pid.id),
      filtered = false,
      source = EnvelopeOrigin.SourcePubSub)
  }

  def progressEnvelope(entityType: String, time: Instant): EventEnvelope[String] =
    new EventEnvelope[String](
      TimestampOffset(time, time, Map.empty),
      PersistenceId(entityType, "_backtracking-progress").id,
      0L,
      eventOption = None,
      time.toEpochMilli,
      eventMetadata = None,
      entityType,
      slice = 0,
      filtered = true,
      source = EnvelopeOrigin.SourceBacktrackingProgress)

  def backtrackingEnvelope(env: EventEnvelope[String]): EventEnvelope[String] =
    new EventEnvelope[String](
      env.offset,
      env.persistenceId,
      env.sequenceNr,
      eventOption = None,
      env.timestamp,
      env.eventMetadata,
      env.entityType,
      env.slice,
      filtered = false,
      source = EnvelopeOrigin.SourceBacktracking)

  private def serializedEvent(event: AnyRef): SerializedEvent = {
    val serializer = SerializationExtension(system).findSerializerFor(event)
    new SerializedEvent(serializer.toBinary(event), serializer.identifier, Serializers.manifestFor(serializer, event))
  }

  private val entityType = nextEntityType()
  private val pidA = PersistenceId(entityType, "A")
  private val pidB = PersistenceId(entityType, "B")
  val now = Instant.now()
  private val envA1 = createEnvelope(pidA, 1L, "a1", now)
  private val envA2 = createEnvelope(pidA, 2L, "a2", now.plusMillis(1))
  private val envA3 = createEnvelope(pidA, 3L, "a3", now.plusMillis(2))
  private val envB1 = createEnvelope(pidB, 1L, "b1", now.plusMillis(3))
  private val envB2 = createEnvelope(pidB, 2L, "b2", now.plusMillis(4))

  "EventsBySlices pub-sub" should {

    "use the database after deferred snapshots without disabling ordinary or legacy pub-sub" in {
      val queries = PersistenceQuery(testKit.system)
      val slow = queries.readJournalFor[R2dbcReadJournal]("pekko.persistence.r2dbc.deferred-query")
      val prompt = queries.readJournalFor[R2dbcReadJournal]("pekko.persistence.r2dbc.prompt-deferred-query")
      val entityType = nextEntityType()
      val pid = PersistenceId.ofUniqueId(nextPid(entityType))
      val slice = query.sliceForPersistenceId(pid.id)
      val ack = createTestProbe[Done]()
      val snapshotAck = createTestProbe[Long]()
      val delivery = TestSink[EventEnvelope[String]]()(system.classicSystem)
      val topic = PubSub(typedSystem).eventTopic[String](entityType, slice)
      val stats = createTestProbe[TopicImpl.TopicStats]()

      def subscribers(): Int = {
        topic ! TopicImpl.GetTopicStats(stats.ref)
        stats.receiveMessage().localSubscriberCount
      }

      def snapshots(q: R2dbcReadJournal) =
        q.eventsBySlicesStartingFromSnapshots[String, String](entityType, slice, slice, NoOffset, snap => snap)
          .runWith(delivery)
          .request(3)

      def check(env: EventEnvelope[String], seqNr: Long, event: String, origin: String): Unit = {
        env.persistenceId shouldBe pid.id
        env.sequenceNr shouldBe seqNr
        env.event shouldBe event
        env.source shouldBe origin
      }

      val actor = spawn(TestActors.Persister.withSnapshotAck(pid, Set.empty, snapshotAck.ref))
      try {
        actor ! PersistWithAck("one-snap", ack.ref)
        ack.expectMessage(Done)
        snapshotAck.expectMessage(1L)
        val snapshotTimestamp = query.timestampOf(pid.id, 1L).futureValue.get

        actor ! PersistWithAck("stored-fence", ack.ref)
        ack.expectMessage(Done)

        val deferred = snapshots(prompt)
        try {
          val snapshot = deferred.expectNext()
          check(snapshot, 1L, "one-snap", EnvelopeOrigin.SourceSnapshot)
          val offset = TimestampOffset.toTimestampOffset(snapshot.offset)
          offset.timestamp shouldBe Instant.EPOCH
          offset.seen shouldBe empty
          offset.readTimestamp shouldBe snapshotTimestamp
          snapshot.timestamp shouldBe snapshotTimestamp.toEpochMilli

          // This row was already committed before subscription. Receiving it proves the primary source is materialized.
          check(deferred.expectNext(), 2L, "stored-fence", EnvelopeOrigin.SourceQuery)
          subscribers() shouldBe 0

          val legacy = snapshots(query)
          try {
            val legacySnapshot = legacy.expectNext()
            check(legacySnapshot, 1L, "one-snap", EnvelopeOrigin.SourceSnapshot)
            TimestampOffset.toTimestampOffset(legacySnapshot.offset).timestamp shouldBe snapshotTimestamp

            val ordinary = slow.eventsBySlices[String](entityType, slice, slice, NoOffset).runWith(delivery).request(1)
            try {
              eventually { subscribers() shouldBe 2 }

              // These controls lag the DB by five minutes; both must actually see the new journal publication.
              actor ! PersistWithAck("after-handoff", ack.ref)
              ack.expectMessage(Done)
              check(legacy.expectNext(), 3L, "after-handoff", EnvelopeOrigin.SourcePubSub)
              check(ordinary.expectNext(), 3L, "after-handoff", EnvelopeOrigin.SourcePubSub)
              check(deferred.expectNext(), 3L, "after-handoff", EnvelopeOrigin.SourceQuery)
              subscribers() shouldBe 2
            } finally ordinary.cancel()
          } finally legacy.cancel()
        } finally deferred.cancel()
      } finally testKit.stop(actor)
    }

    "publish new events" in new Setup {
      system.settings.config.getBoolean("pekko.persistence.r2dbc.journal.publish-events") shouldBe true
      system.settings.config.getBoolean("pekko.persistence.r2dbc.query.publish-events") shouldBe true

      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query.eventsBySlices[String](setupEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(10)

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      for (i <- 1 to 20) {
        persister ! PersistWithAck(s"e-$i", probe.ref)
        probe.expectMessage(Done)
      }

      // 10 was requested
      for (i <- 1 to 10) {
        val env = result.expectNext()
        env.event shouldBe s"e-$i"
        env.source shouldBe EnvelopeOrigin.SourcePubSub
      }
      result.expectNoMessage()

      result.request(100)
      for (i <- 11 to 20) {
        result.expectNext().event shouldBe s"e-$i"
      }

      for (i <- 21 to 30) {
        persister ! Persist(s"e-$i")
        result.expectNext().event shouldBe s"e-$i"
      }

      persister ! PersistAll(List("e-31", "e-32", "e-33"))
      for (i <- 31 to 33) {
        result.expectNext().event shouldBe s"e-$i"
      }

      result.expectNoMessage()

      result.cancel()
    }

    "deduplicate" in {
      val out = Source(List(envA1, envA2, envB1, envA3, envA1, envA2, envB1, envA3, envB2, envB2))
        .via(query.deduplicate(capacity = 10))
        .runWith(Sink.seq)
        .futureValue
      out shouldBe List(envA1, envA2, envB1, envA3, envB2)
    }

    "not deduplicate from backtracking" in {
      val envA2back = backtrackingEnvelope(envA2)
      val out = Source(List(envA1, envA2, envB1, envA2back, envB2))
        .via(query.deduplicate(capacity = 10))
        .runWith(Sink.seq)
        .futureValue
      out shouldBe List(envA1, envA2, envB1, envA2back, envB2)
    }

    "evict oldest from deduplication cache" in {
      val out = Source(List(envA1, envA2, envA3, envB1, envB1, envA2, envA1, envB2, envA1))
        .via(query.deduplicate(capacity = 3))
        .runWith(Sink.seq)
        .futureValue
      out shouldBe List(envA1, envA2, envA3, envB1, envA1, envB2) // envA1 was evicted and therefore duplicate
    }

    "turn FilteredPayload to filtered events with no payload" in new Setup {
      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query.eventsBySlices[String](setupEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(10)

      // make sure subscription completed
      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      PubSub(typedSystem).publish(PersistentRepr(FilteredPayload, 1L, persistenceId), Instant.now())

      val envelope = result.expectNext()
      envelope.persistenceId shouldBe persistenceId
      envelope.source shouldBe EnvelopeOrigin.SourcePubSub
      envelope.filtered shouldBe true
      envelope.eventOption shouldBe empty
      result.cancel()
    }

    "turn tagged FilteredPayload to filtered events with no payload" in new Setup {
      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query.eventsBySlices[String](setupEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(10)

      // make sure subscription completed
      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      PubSub(typedSystem).publish(PersistentRepr(Tagged(FilteredPayload, Set("t1")), 1L, persistenceId), Instant.now())

      val envelope = result.expectNext()
      envelope.persistenceId shouldBe persistenceId
      envelope.filtered shouldBe true
      envelope.eventOption shouldBe empty
      envelope.tags shouldBe Set("t1")
      result.cancel()
    }

    "preserve filtering when publishing a serialized FilteredPayload" in {
      val testEntityType = nextEntityType()
      val persistenceId = nextPid(testEntityType)
      val slice = query.sliceForPersistenceId(persistenceId)
      val tags = Set("retained")
      val persister = spawn(TestActors.Persister(PersistenceId.ofUniqueId(persistenceId), tags))
      val replyProbe = createTestProbe[Done]()
      val sinkProbe = TestSink[EventEnvelope[String]]()(system.classicSystem)
      val result = query.eventsBySlices[String](testEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(2)

      try {
        val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
        eventually {
          PubSub(typedSystem).eventTopic[String](testEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
          topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
        }

        val ordinary = "\"ordinary\""
        Seq(serializedEvent(FilteredPayload), serializedEvent(ordinary)).foreach { event =>
          persister ! PersistWithAck(event, replyProbe.ref)
          replyProbe.expectMessage(Done)
        }

        def checkEnvelopes(envelopes: Seq[EventEnvelope[String]]): Unit = {
          envelopes.map(_.persistenceId) shouldBe Seq(persistenceId, persistenceId)
          val observed = envelopes.map(env => (env.sequenceNr, env.filtered, env.eventOption, env.tags))
          observed shouldBe Seq((1L, true, None, tags), (2L, false, Some(ordinary), tags))
        }

        val live = Vector(result.expectNext(), result.expectNext())
        live.map(_.source) shouldBe Vector.fill(2)(EnvelopeOrigin.SourcePubSub)
        checkEnvelopes(live)

        val stored = query
          .currentEventsByPersistenceIdTyped[String](persistenceId, 1L, 2L)
          .runWith(Sink.seq)
          .futureValue
        checkEnvelopes(stored)
      } finally {
        result.cancel()
        testKit.stop(persister)
      }
    }

    "skipPubSubTooFarAhead" in {
      val backtrackingWindow = querySettings.backtrackingWindow.toJava
      val (in, out) =
        TestSource[EventEnvelope[String]]()
          .via(
            query.skipPubSubTooFarAhead(
              enabled = true,
              maxAheadOfBacktracking = backtrackingWindow))
          .toMat(TestSink[EventEnvelope[String]]())(Keep.both)
          .run()
      out.request(100)
      in.sendNext(envA1)
      in.sendNext(envA2)

      // all pubsub events dropped before the first backtracking event
      out.expectNoMessage()

      val pidC = PersistenceId(entityType, "C")
      in.sendNext(backtrackingEnvelope(envA1))
      out.expectNext(backtrackingEnvelope(envA1))
      // now the pubsub event is passed through
      in.sendNext(envB1)
      out.expectNext(envB1)

      val time2 = envA1.offset
        .asInstanceOf[TimestampOffset]
        .timestamp
        .plusMillis(backtrackingWindow.toMillis)
      val envC1 = createEnvelope(pidC, 1L, "c1", time2.plusMillis(1))
      val envC2 = createEnvelope(pidC, 2L, "c2", time2.plusMillis(2))
      in.sendNext(envC1)
      // dropped because > backtrackingWindow
      out.expectNoMessage()

      in.sendNext(backtrackingEnvelope(envB1))
      out.expectNext(backtrackingEnvelope(envB1))
      in.sendNext(envC2)
      out.expectNext(envC2)
    }

    "skipPubSubTooFarAhead with backtracking progress markers" in {
      val backtrackingWindow = querySettings.backtrackingWindow.toJava
      val (in, out) =
        TestSource[EventEnvelope[String]]()
          .via(
            query.skipPubSubTooFarAhead(
              enabled = true,
              maxAheadOfBacktracking = backtrackingWindow))
          .toMat(TestSink[EventEnvelope[String]]())(Keep.both)
          .run()
      out.request(100)

      in.sendNext(envA1)
      // dropped, no backtracking progress yet
      out.expectNoMessage(300.millis)

      // backtracking has read everything before progressTime, far more than the window after any backtracking event
      val progressTime = now.plus(backtrackingWindow).plusSeconds(60)
      in.sendNext(progressEnvelope(entityType, progressTime))
      // the marker itself is never emitted
      out.expectNoMessage(300.millis)

      val pidC = PersistenceId(entityType, "C")
      val envC1 = createEnvelope(pidC, 1L, "c1", progressTime.plusSeconds(1))
      in.sendNext(envC1)
      out.expectNext(envC1)

      // an older backtracking event doesn't move the backtracking position back
      in.sendNext(backtrackingEnvelope(envA1))
      out.expectNext(backtrackingEnvelope(envA1))
      val envC2 = createEnvelope(pidC, 2L, "c2", progressTime.plusSeconds(2))
      in.sendNext(envC2)
      out.expectNext(envC2)

      // still dropped when more than the window ahead of the progress
      val envC3 = createEnvelope(pidC, 3L, "c3", progressTime.plus(backtrackingWindow).plusSeconds(1))
      in.sendNext(envC3)
      out.expectNoMessage(300.millis)
    }

    "dynamically enable/disable publishing based on throughput" in new Setup {
      import pekko.actor.typed.scaladsl.adapter._

      val consumerProbe = createTestProbe[EventEnvelope[String]]()

      query
        .eventsBySlices[String](setupEntityType, slice, slice, NoOffset)
        .runWith(
          Sink.actorRef(consumerProbe.ref.toClassic, onCompleteMessage = "done", onFailureMessage = _.getMessage))

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      for (i <- 1 to 10) {
        persister ! PersistWithAck(s"e-$i", probe.ref)
        probe.expectMessage(Done)
      }

      consumerProbe.receiveMessages(10)

      LoggingTestKit.info("Disabled publishing of events").expect {
        val done1 = Source(11 to 600)
          .throttle(200, 1.second)
          .via(ActorFlow.ask[Int, PersistWithAck, Done](1)(persister) { case (i, replyTo) =>
            PersistWithAck(s"e-$i", replyTo)
          })
          .runWith(Sink.ignore)

        Await.result(done1, 20.seconds)
      }

      var count = 0
      var lookForMore = true
      while (lookForMore) {
        try {
          consumerProbe.receiveMessage(1.second)
          count += 1
        } catch {
          case _: AssertionError => lookForMore = false // timeout
        }
      }
      count should be <= 500

      LoggingTestKit.info("Enabled publishing of events").expect {
        val done2 = Source(601 to 800)
          .throttle(20, 1.second)
          .via(ActorFlow.ask[Int, PersistWithAck, Done](1)(persister) { case (i, replyTo) =>
            PersistWithAck(s"e-$i", replyTo)
          })
          .runWith(Sink.ignore)

        Await.result(done2, 20.seconds)
      }

    }

    "group slices into topics" in new Setup {

      val numberOfTopics =
        typedSystem.settings.config.getInt("pekko.persistence.r2dbc.journal.publish-events-number-of-topics")
      val querySliceRanges = Persistence(typedSystem).sliceRanges(numberOfTopics * 2)
      val queries: IndexedSeq[TestSubscriber.Probe[EventEnvelope[String]]] = {
        querySliceRanges.map { range =>
          query
            .eventsBySlices[String](setupEntityType, range.min, range.max, NoOffset)
            .runWith(sinkProbe)
            .request(100)
        }
      }

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        (0 until 1024).foreach { i =>
          withClue(s"slice $i: ") {
            PubSub(typedSystem).eventTopic[String](setupEntityType, i) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
            topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 2
          }
        }
      }

      // warmup: ensure all streams are fully ready to receive events before the real assertions
      val queryIndex = querySliceRanges.indexOf(querySliceRanges.find(_.contains(slice)).get)
      persister ! PersistWithAck("warmup", probe.ref)
      probe.expectMessage(Done)
      queries(queryIndex).expectNext(5.seconds).event shouldBe "warmup"

      for (i <- 1 to 10) {
        persister ! PersistWithAck(s"e-$i", probe.ref)
        probe.expectMessage(Done)
      }

      for (i <- 1 to 10) {
        queries(queryIndex).expectNext().event shouldBe s"e-$i"
      }

      queries.foreach(_.cancel())
    }

    "publish SerializedEvent" in new Setup {
      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query.eventsBySlices[String](setupEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(10)

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      persister ! PersistWithAck(serializedEvent("e1"), probe.ref)
      probe.expectMessage(Done)

      val env = result.expectNext()
      env.event shouldBe "e1"
      env.source shouldBe EnvelopeOrigin.SourcePubSub

      result.cancel()
    }

    "keep tags when publishing tagged SerializedEvent" in new Setup {
      val result: TestSubscriber.Probe[EventEnvelope[String]] =
        query.eventsBySlices[String](setupEntityType, slice, slice, NoOffset).runWith(sinkProbe).request(10)

      val topicStatsProbe = createTestProbe[TopicImpl.TopicStats]()
      eventually {
        PubSub(typedSystem).eventTopic[String](setupEntityType, slice) ! TopicImpl.GetTopicStats(topicStatsProbe.ref)
        topicStatsProbe.receiveMessage().localSubscriberCount shouldBe 1
      }

      PubSub(typedSystem).publish(
        PersistentRepr(Tagged(serializedEvent("e1"), Set("t1")), 1L, persistenceId),
        Instant.now())

      val env = result.expectNext()
      env.event shouldBe "e1"
      env.filtered shouldBe false
      env.tags shouldBe Set("t1")

      result.cancel()
    }

  }

}

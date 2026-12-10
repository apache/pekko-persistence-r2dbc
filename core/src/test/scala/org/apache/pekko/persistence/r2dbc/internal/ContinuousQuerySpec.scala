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

import java.time.Instant
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.{ Future, Promise }
import scala.concurrent.duration._

import org.apache.pekko.NotUsed
import org.apache.pekko.actor.ActorSystem
import org.apache.pekko.actor.testkit.typed.scaladsl.LogCapturing
import org.apache.pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import org.apache.pekko.actor.typed.internal.pubsub.TopicImpl
import org.apache.pekko.actor.typed.pubsub.Topic
import org.apache.pekko.persistence.Persistence
import org.apache.pekko.persistence.SerializedEvent
import org.apache.pekko.persistence.query.TimestampOffset
import org.apache.pekko.persistence.query.typed.EventEnvelope
import org.apache.pekko.persistence.r2dbc.QuerySettings
import org.apache.pekko.persistence.typed.PersistenceId
import org.apache.pekko.stream.scaladsl.Sink
import org.apache.pekko.stream.scaladsl.Source
import org.apache.pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.concurrent.ScalaFutures
import org.scalatest.wordspec.AnyWordSpecLike
import org.slf4j.LoggerFactory

import com.typesafe.config.ConfigFactory

object ContinuousQuerySpec {
  class Results[T](results: Source[T, NotUsed]*) {
    private var r = results.toList
    def next(): Option[Source[T, NotUsed]] = {
      r match {
        case x :: xs =>
          r = xs
          Some(x)
        case Nil => None
      }
    }
  }

  final case class State(value: String, elementCount: Int)

  final case class StoredRow(persistenceId: String, seqNr: Long, dbTimestamp: Instant)
      extends BySliceQuery.SerializedRow {
    override def readDbTimestamp: Instant = dbTimestamp
    override def source: String = EnvelopeOrigin.SourceQuery
  }
}

class ContinuousQuerySpec extends ScalaTestWithActorTestKit with AnyWordSpecLike with ScalaFutures with LogCapturing {
  import ContinuousQuerySpec.{ Results, State }
  implicit val as: ActorSystem = system.classicSystem

  "ContinuousQuery" should {
    "work for initial query" in {
      val results = new Results(Source(List("one", "two", "three")))
      ContinuousQuery[State, String](
        initialState = State("dogs", 0),
        updateState = (state, _) => state.copy(value = "cats", state.elementCount + 1),
        delayNextQuery = state => Some(1.second),
        nextQuery = state => {
          if (state.value == "dogs") state.elementCount shouldBe 0 // initial query
          else state.elementCount shouldBe 3
          state.copy(elementCount = 0) -> results.next()
        }).runWith(Sink.seq).futureValue shouldEqual List("one", "two", "three")
    }
    "complete if none returned" in {
      ContinuousQuery[State, String](
        initialState = State("cats", 0),
        updateState = (state, _) => state.copy(value = "cats"),
        delayNextQuery = state => Some(1.second),
        nextQuery = state => state -> None)
        .runWith(Sink.seq)
        .futureValue shouldEqual Nil
    }
    "execute next query on complete" in {
      val results = new Results(Source(List("one", "two")), Source(List("three", "four")))
      ContinuousQuery[State, String](
        initialState = State("dogs", 0),
        updateState = (state, _) => state.copy(value = "cats", state.elementCount + 1),
        delayNextQuery = state => Some(1.second),
        nextQuery = state => {
          if (state.value == "dogs") state.elementCount shouldBe 0 // initial query
          else state.elementCount shouldBe 2
          state.copy(elementCount = 0) -> results.next()
        }).runWith(Sink.seq).futureValue shouldEqual List("one", "two", "three", "four")
    }

    "buffer element if no demand" in {
      val results = new Results(Source(List("one", "two")), Source(List("three", "four")))
      val sub =
        ContinuousQuery[State, String](
          initialState = State("cats", 0),
          updateState = (state, _) => state.copy(value = "cats"),
          delayNextQuery = state => Some(1.second),
          nextQuery = state => state -> results.next())
          .runWith(TestSink[String]())

      sub
        .request(1)
        .expectNext("one")
        .expectNoMessage()
        .request(1)
        .expectNext("two")
        .request(3)
        .expectNext("three")
        .expectNext("four")
        .expectComplete()
    }

    "fails if subsstream fails" in {
      val t = new RuntimeException("oh dear")
      val results = new Results(Source(List(() => "one", () => "two")), Source(List(() => "three", () => throw t)))
      val sub =
        ContinuousQuery[State, () => String](
          initialState = State("cats", 0),
          updateState = (state, _) => state.copy(value = "cats"),
          delayNextQuery = state => Some(1.second),
          nextQuery = state => state -> results.next())
          .map(_.apply())
          .runWith(TestSink())

      sub
        .requestNext("one")
        .requestNext("two")
        .requestNext("three")
        .request(1)
        .expectError(t)
    }

    "should pull something something" in {
      val results = new Results(Source(List("one", "two", "three")))
      val sub =
        ContinuousQuery[State, String](
          initialState = State("cats", 0),
          updateState = (state, _) => state.copy(value = "cats"),
          delayNextQuery = state => Some(1.second),
          nextQuery = state => state -> results.next())
          .runWith(TestSink[String]())

      // give time for the startup to do the pull the buffer the element
      Thread.sleep(500)
      sub.request(1)
      sub.expectNext("one")

      sub.expectNoMessage(1.second)

      sub.request(3)
      sub.expectNext("two")
      sub.expectNext("three")
    }

    "use pub-sub as a wake-up without using a publication as a database row or offset" in {
      val entityType = "WakeupOnly"
      val pid = PersistenceId(entityType, "scope")
      val slice = Persistence(system).sliceForPersistenceId(pid.id)
      val topic = PubSub(system).eventTopic[Any](entityType, slice)
      val stats = createTestProbe[TopicImpl.TopicStats]()
      def subscribers(): Int = {
        topic ! TopicImpl.GetTopicStats(stats.ref)
        stats.receiveMessage().localSubscriberCount
      }

      val attempts = createTestProbe[((Instant, FiniteDuration, Boolean), Long)]()
      val availableRows = new AtomicReference[List[ContinuousQuerySpec.StoredRow]](Nil)
      val dao = new BySliceQuery.Dao[ContinuousQuerySpec.StoredRow] {
        override def currentDbTimestamp(): Future[Instant] = Future.successful(Instant.now())
        override def countBucketsMayChange: Boolean = false
        override def countBuckets(
            entityType: String,
            minSlice: Int,
            maxSlice: Int,
            fromTimestamp: Instant,
            limit: Int): Future[Seq[BySliceQuery.Buckets.Bucket]] = Future.successful(Nil)
        override def rowsBySlices(
            entityType: String,
            minSlice: Int,
            maxSlice: Int,
            fromTimestamp: Instant,
            toTimestamp: Option[Instant],
            behindCurrentTime: FiniteDuration,
            backtracking: Boolean): Source[ContinuousQuerySpec.StoredRow, NotUsed] = {
          val rows = availableRows.getAndSet(Nil)
          attempts.ref ! (((fromTimestamp, behindCurrentTime, backtracking), System.nanoTime()))
          Source(rows)
        }
      }
      val settings = QuerySettings(ConfigFactory
        .parseString("refresh-interval = 4s, behind-current-time = 25ms, backtracking.enabled = off")
        .withFallback(system.settings.config.getConfig("pekko.persistence.r2dbc.query")))
      val query = new BySliceQuery[ContinuousQuerySpec.StoredRow, TimestampOffset](
        dao, (offset, _) => offset, identity, settings, LoggerFactory.getLogger(getClass))(system.executionContext)
      val checkpoint = Instant.ofEpochSecond(1L)
      val beforeAdmission = Promise[Unit]()
      val delivery = Source
        .future(beforeAdmission.future)
        .flatMapConcat { _ =>
          query.liveBySlicesWithWakeups(
            "wake-up-only", entityType, slice, slice, TimestampOffset(checkpoint, checkpoint, Map(pid.id -> 1L)),
            PubSub(system).queryWakeups(entityType, slice, slice))
        }
        .runWith(TestSink[TimestampOffset]())
        .request(3)

      val uncommitted = EventEnvelope[Any](
        TimestampOffset(Instant.MAX, Instant.MAX, Map(pid.id -> 99L)),
        pid.id,
        99L,
        new SerializedEvent(Array[Byte](0), Int.MaxValue, "not-a-persisted-event"),
        Long.MaxValue,
        entityType,
        slice,
        filtered = false,
        source = EnvelopeOrigin.SourcePubSub)

      try {
        subscribers() shouldBe 0
        topic ! Topic.Publish(uncommitted)
        attempts.expectNoMessage(100.millis)
        delivery.expectNoMessage(100.millis)

        val committedDuringBootstrap = Instant.ofEpochSecond(2L)
        availableRows.set(ContinuousQuerySpec.StoredRow(pid.id, 2L, committedDuringBootstrap) :: Nil)
        beforeAdmission.success(())
        val eager = attempts.receiveMessage()
        eager._1 shouldBe ((checkpoint, 25.millis, false))
        delivery.expectNext(TimestampOffset(committedDuringBootstrap, committedDuringBootstrap, Map(pid.id -> 2L)))
        eventually { subscribers() shouldBe 1 }

        // Even a forged payload and offset ahead of the DB can only cause an earlier empty database poll.
        topic ! Topic.Publish(uncommitted)
        val early = attempts.receiveMessage(2.seconds)
        early._1 shouldBe ((committedDuringBootstrap, 25.millis, false))
        (early._2 - eager._2).nanos should be < 4.seconds
        delivery.expectNoMessage(150.millis)

        // No signal for this committed row. The regular database poll uses the same checkpoint and lag.
        val committedWithoutNotification = Instant.ofEpochSecond(3L)
        availableRows.set(ContinuousQuerySpec.StoredRow(pid.id, 3L, committedWithoutNotification) :: Nil)
        attempts.receiveMessage(5.seconds)._1 shouldBe ((committedDuringBootstrap, 25.millis, false))
        delivery.expectNext(
          TimestampOffset(committedWithoutNotification, committedWithoutNotification, Map(pid.id -> 3L)))
      } finally delivery.cancel()
      eventually { subscribers() shouldBe 0 }
    }

    "keep the original polling deadline when a wake-up query is still running" in {
      val queue = Promise[org.apache.pekko.stream.BoundedSourceQueue[Unit]]()
      val wakeupSource = Source.queue[Unit](1).mapMaterializedValue { q =>
        queue.success(q)
        NotUsed
      }
      val attempts = createTestProbe[(Boolean, Int)]()
      val extra = Promise[String]()
      val wakeups = ContinuousQuery.Wakeups[Int, String](
        wakeupSource, 100.millis, 4.seconds, _ => true,
        state => {
          attempts.ref ! ((true, state))
          state -> Some(Source.future(extra.future))
        })
      val delivery = ContinuousQuery.withWakeups[Int, String](
        0, (state, _) => state + 1, _ => Some(4.seconds),
        state => {
          attempts.ref ! ((false, state))
          state -> Some(Source.empty)
        },
        _ => None,
        wakeups)
        .runWith(TestSink[String]())
        .request(2)
      try {
        attempts.expectMessage((false, 0))
        queue.future.futureValue.offer(())
        attempts.expectMessage(2.seconds, (true, 0))
        // The fallback becomes due while the hinted poll is in flight. Never start a second DB query.
        attempts.expectNoMessage(4.seconds)
        extra.success("one-row")
        delivery.expectNext("one-row")
        attempts.expectMessage(2.seconds, (false, 1))
      } finally delivery.cancel()
    }

    "keep polling when the optional wake-up source completes or fails" in {
      val wakeupInputs = List(Source.empty[Unit], Source.failed[Unit](new IllegalStateException("unavailable")))
      wakeupInputs.foreach { input =>
        val results = new Results(Source.single("one"), Source.single("two"))
        val wakeups = ContinuousQuery.Wakeups[Int, String](
          input, 100.millis, 1.second, _ => true, _ => fail("no wake-up was delivered"))
        ContinuousQuery.withWakeups[Int, String](
          0, (state, _) => state + 1, _ => Some(400.millis),
          state => state -> results.next(), _ => None, wakeups)
          .runWith(Sink.seq)
          .futureValue shouldBe Seq("one", "two")
      }
    }

    "have utility to adjust delay depending on rows from previous query" in {
      ContinuousQuery.adjustNextDelay(0, 100, 3000.millis) shouldBe Some(3000.millis)
      ContinuousQuery.adjustNextDelay(3, 100, 3000.millis) shouldBe Some(3000.millis)
      ContinuousQuery.adjustNextDelay(10, 100, 3000.millis) shouldBe Some(3000.millis)
      ContinuousQuery.adjustNextDelay(11, 100, 3000.millis) shouldBe Some(1500.millis)
      ContinuousQuery.adjustNextDelay(50, 100, 3000.millis) shouldBe Some(1500.millis)
      ContinuousQuery.adjustNextDelay(89, 100, 3000.millis) shouldBe Some(1500.millis)
      ContinuousQuery.adjustNextDelay(90, 100, 3000.millis) shouldBe None
      ContinuousQuery.adjustNextDelay(99, 100, 3000.millis) shouldBe None
      ContinuousQuery.adjustNextDelay(100, 100, 3000.millis) shouldBe None

      // unreasonable small buffer-size
      ContinuousQuery.adjustNextDelay(0, 5, 3000.millis) shouldBe Some(3000.millis)
      ContinuousQuery.adjustNextDelay(1, 5, 3000.millis) shouldBe Some(3000.millis)
      ContinuousQuery.adjustNextDelay(2, 5, 3000.millis) shouldBe Some(1500.millis)
      ContinuousQuery.adjustNextDelay(4, 5, 3000.millis) shouldBe None
      ContinuousQuery.adjustNextDelay(5, 5, 3000.millis) shouldBe None
    }

  }
}

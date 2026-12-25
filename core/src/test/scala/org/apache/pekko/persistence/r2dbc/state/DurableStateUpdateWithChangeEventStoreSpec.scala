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

package org.apache.pekko.persistence.r2dbc.state

import scala.concurrent.Future
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Behavior
import pekko.actor.typed.pubsub.Topic
import pekko.persistence.FilteredPayload
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.NoOffset
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.TestActors.Persister
import pekko.persistence.r2dbc.TestActors.Persister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.PubSub
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.r2dbc.session.scaladsl.R2dbcSession
import pekko.persistence.r2dbc.state.scaladsl.ChangeHandler
import pekko.persistence.r2dbc.state.scaladsl.R2dbcDurableStateStore
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.persistence.state.javadsl
import pekko.persistence.state.scaladsl.DurableStateUpdateWithChangeEventStore
import pekko.persistence.state.scaladsl.GetObjectResult
import pekko.persistence.typed.PersistenceId
import pekko.persistence.typed.state.scaladsl.ChangeEventHandler
import pekko.persistence.typed.state.scaladsl.DurableStateBehavior
import pekko.persistence.typed.state.scaladsl.Effect
import pekko.stream.scaladsl.Sink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object DurableStateUpdateWithChangeEventStoreSpec {
  private val EntityTypeWithFailingChangeHandler = "FailingChangeHandlerEntity"

  val config: Config = ConfigFactory
    .parseString(s"""
    pekko.persistence.r2dbc.state.change-handler {
      "$EntityTypeWithFailingChangeHandler" = "${classOf[FailingChangeHandler].getName}"
    }
    """)
    .withFallback(TestConfig.config)

  class FailingChangeHandler extends ChangeHandler[String] {
    override def process(session: R2dbcSession, change: DurableStateChange[String]): Future[Done] =
      Future.failed(new RuntimeException("BOOM"))
  }

  object Entity {
    sealed trait Command
    final case class Update(value: String, replyTo: ActorRef[Done]) extends Command
    final case class Delete(replyTo: ActorRef[Done]) extends Command

    def apply(persistenceId: PersistenceId): Behavior[Command] =
      DurableStateBehavior[Command, String](
        persistenceId,
        emptyState = "",
        commandHandler = (_, command) =>
          command match {
            case Update(value, replyTo) => Effect.persist(value).thenReply(replyTo)(_ => Done)
            case Delete(replyTo)        => Effect.delete[String]().thenReply(replyTo)(_ => Done)
          }).withChangeEventHandler(
        ChangeEventHandler[Command, String, String](
          updateHandler = (previousState, newState, _) => s"[$previousState] to [$newState]",
          deleteHandler = (previousState, _) => s"[$previousState] deleted"))
  }
}

class DurableStateUpdateWithChangeEventStoreSpec
    extends ScalaTestWithActorTestKit(DurableStateUpdateWithChangeEventStoreSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import DurableStateUpdateWithChangeEventStoreSpec._

  override def typedSystem: ActorSystem[?] = system

  private val store = DurableStateStoreRegistry(system)
    .durableStateStoreFor[DurableStateUpdateWithChangeEventStore[String]](R2dbcDurableStateStore.Identifier)
  private val journalQuery = PersistenceQuery(system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  private val tag = "TAG"

  private def currentEvents(persistenceId: String): Seq[EventEnvelope[String]] =
    journalQuery
      .currentEventsByPersistenceIdTyped[String](persistenceId, 1L, Long.MaxValue)
      .runWith(Sink.seq)
      .futureValue

  "The R2DBC durable state store" should {
    "save additional change event" in {
      val persistenceId = nextPid(nextEntityType())
      val value1 = "Genuinely Collaborative"
      val value2 = "Open to Feedback"

      store.upsertObject(persistenceId, 1L, value1, tag, s"Changed to $value1").futureValue
      store.upsertObject(persistenceId, 2L, value2, tag, s"Changed to $value2").futureValue
      store.deleteObject(persistenceId, 3L, "Deleted").futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(None, 3L)

      val envelopes = currentEvents(persistenceId)
      envelopes.map(_.event) shouldBe Seq(s"Changed to $value1", s"Changed to $value2", "Deleted")
      envelopes.map(_.sequenceNr) shouldBe Seq(1L, 2L, 3L)
      envelopes.map(_.tags) shouldBe Seq(Set(tag), Set(tag), Set.empty)
    }

    "save change event when deleting revision 1" in {
      val persistenceId = nextPid(nextEntityType())
      store.deleteObject(persistenceId, 1L, "Deleted").futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(None, 1L)
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Deleted")
    }

    "not save change event when none is given" in {
      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, 1L, "a", tag).futureValue
      store.upsertObject(persistenceId, 2L, "b", tag, "Changed to b").futureValue
      currentEvents(persistenceId).map(_.sequenceNr) shouldBe Seq(2L)
    }

    "not save change event for hard delete" in {
      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, 1L, "a", tag, "Changed to a").futureValue
      store.deleteObject(persistenceId, 0L, "Deleted").futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(None, 0L)
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Changed to a")
    }

    "save additional change event in same transaction" in {
      // test rollback (same tx) if the journal insert fails via simulated unique constraint violation in event_journal
      val persistenceId = nextPid(nextEntityType())

      val probe = createTestProbe[Done]()
      val persister = spawn(Persister(persistenceId))
      persister ! PersistWithAck("a", probe.ref)
      probe.expectMessage(Done)
      testKit.stop(persister)

      store.upsertObject(persistenceId, 1L, "b", tag, "Changed to b").failed.futureValue

      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(None, 0L)
      currentEvents(persistenceId).map(_.event) shouldBe Seq("a")
    }

    "roll back the change event when the change handler fails" in {
      val persistenceId = nextPid(EntityTypeWithFailingChangeHandler)
      store.upsertObject(persistenceId, 1L, "a", tag, "Changed to a").failed.futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(None, 0L)
      currentEvents(persistenceId) shouldBe empty
    }

    "detect and reject concurrent inserts, and not store change event" in {
      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, revision = 1L, "a", tag, "Changed to a").futureValue
      store.upsertObject(persistenceId, revision = 1L, "b", tag, "Changed to b").failed.futureValue
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Changed to a")
    }

    "detect and reject concurrent updates, and not store change event" in {
      if (!stateSettings.durableStateAssertSingleWriter)
        pending

      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, revision = 1L, "a", tag, "Changed to a").futureValue

      // simulate an update by a different node that has seen a later revision
      store
        .upsertObject(persistenceId, revision = 3L, "c", tag, "Changed to c")
        .failed
        .futureValue shouldBe an[IllegalStateException]

      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(Some("a"), 1L)
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Changed to a")
    }

    "detect and reject concurrent deletes, and not store change event" in {
      if (!stateSettings.durableStateAssertSingleWriter)
        pending

      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, revision = 1L, "a", tag, "Changed to a").futureValue
      store.deleteObject(persistenceId, revision = 1L, "Deleted").failed.futureValue
      store.deleteObject(persistenceId, revision = 3L, "Deleted").failed.futureValue shouldBe an[IllegalStateException]
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Changed to a")
    }

    "save additional change event with the Java API" in {
      val persistenceId = nextPid(nextEntityType())
      val javaStore = DurableStateStoreRegistry(system)
        .getDurableStateStoreFor[javadsl.DurableStateUpdateWithChangeEventStore[String]](
          classOf[javadsl.DurableStateUpdateWithChangeEventStore[String]],
          R2dbcDurableStateStore.Identifier)
      javaStore.upsertObject(persistenceId, 1L, "a", tag, "Changed to a").asScala.futureValue
      javaStore.deleteObject(persistenceId, 2L, "Deleted").asScala.futureValue
      currentEvents(persistenceId).map(_.event) shouldBe Seq("Changed to a", "Deleted")
    }

    "publish change event" in {
      val entityType = nextEntityType()
      val persistenceId = nextPid(entityType)

      val slice = persistenceExt.sliceForPersistenceId(persistenceId)
      val topic = PubSub(system).eventTopic[String](entityType, slice)
      val subscriberProbe = createTestProbe[EventEnvelope[String]]()
      topic ! Topic.Subscribe(subscriberProbe.ref)

      store.upsertObject(persistenceId, 1L, "a", tag, "Changed to a").futureValue
      store.upsertObject(persistenceId, 2L, "b", tag, FilteredPayload).futureValue
      store.deleteObject(persistenceId, 3L, "Deleted").futureValue

      val env1 = subscriberProbe.receiveMessage()
      env1.event shouldBe "Changed to a"
      env1.sequenceNr shouldBe 1L
      env1.tags shouldBe Set(tag)
      env1.source shouldBe EnvelopeOrigin.SourcePubSub
      env1.offset shouldBe currentEvents(persistenceId).head.offset

      val env2 = subscriberProbe.receiveMessage()
      env2.filtered shouldBe true
      env2.eventOption shouldBe None
      env2.sequenceNr shouldBe 2L

      val env3 = subscriberProbe.receiveMessage()
      env3.event shouldBe "Deleted"
      env3.sequenceNr shouldBe 3L
      env3.tags shouldBe Set.empty
    }

    "store the change events of a DurableStateBehavior, for eventsBySlices" in {
      val entityType = nextEntityType()
      val persistenceId = PersistenceId(entityType, "p1")
      val probe = createTestProbe[Done]()

      val ref = spawn(Entity(persistenceId))
      ref ! Entity.Update("a", probe.ref)
      probe.expectMessage(Done)
      ref ! Entity.Update("b", probe.ref)
      probe.expectMessage(Done)
      ref ! Entity.Delete(probe.ref)
      probe.expectMessage(Done)
      testKit.stop(ref)

      // continues with the revision after restart
      spawn(Entity(persistenceId)) ! Entity.Update("c", probe.ref)
      probe.expectMessage(Done)

      val envelopes = journalQuery
        .currentEventsBySlices[String](entityType, 0, persistenceExt.numberOfSlices - 1, NoOffset)
        .runWith(Sink.seq)
        .futureValue
      envelopes.map(_.event) shouldBe Seq("[] to [a]", "[a] to [b]", "[b] deleted", "[] to [c]")
      envelopes.map(_.sequenceNr) shouldBe Seq(1L, 2L, 3L, 4L)
    }
  }
}

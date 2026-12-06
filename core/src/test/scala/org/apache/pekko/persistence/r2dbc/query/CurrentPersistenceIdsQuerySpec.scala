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

import java.util.Optional

import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.Persister
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.query.javadsl.{ R2dbcReadJournal => JavadslR2dbcReadJournal }
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Sink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

class CurrentPersistenceIdsQuerySpec
    extends ScalaTestWithActorTestKit(
      ConfigFactory
        .parseString("""
        pekko.persistence.r2dbc.query.persistence-ids.buffer-size = 20
        """)
        .withFallback(TestConfig.config))
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  override def typedSystem: ActorSystem[?] = system

  private val query = PersistenceQuery(testKit.system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  private val zeros = "0000"
  private val numberOfEntityTypes = 5
  private val entityTypes = (1 to numberOfEntityTypes).map(_ => nextEntityType())
  private val numberOfPids = 100
  private val pids = {
    (1 to numberOfEntityTypes).flatMap(entityTypeId =>
      (1 to numberOfPids / numberOfEntityTypes).map(n =>
        PersistenceId(entityTypes(entityTypeId - 1), "p" + zeros.drop(n.toString.length) + n)))
      // the ids are returned in string order, and e.g. TestEntity-100 is before TestEntity-99
      .sortBy(_.id)
  }

  override protected def beforeAll(): Unit = {
    super.beforeAll()

    val probe = createTestProbe[Done]()
    pids.foreach { pid =>
      val persister = spawn(TestActors.Persister(pid))
      persister ! Persister.PersistWithAck("e-1", probe.ref)
      persister ! Persister.PersistWithAck("e-2", probe.ref)
      persister ! Persister.Stop(probe.ref)
    }

    probe.receiveMessages(numberOfPids * 3, 30.seconds) // 2 acks + stop done
  }

  "Event Sourced currentPersistenceIds" should {
    "retrieve all ids" in {
      val result = query.currentPersistenceIds().runWith(Sink.seq).futureValue
      result shouldBe pids.map(_.id)
    }

    "retrieve ids after id" in {
      val result = query.currentPersistenceIds(afterId = Some(pids(9).id), limit = 7).runWith(Sink.seq).futureValue
      result shouldBe pids.slice(10, 17).map(_.id)
    }

    "retrieve ids for entity type" in {
      val entityType = entityTypes(1)
      val result =
        query.currentPersistenceIds(entityType = entityType, afterId = None, limit = 30).runWith(Sink.seq).futureValue
      result shouldBe pids.filter(_.entityTypeHint == entityType).map(_.id)
    }

    "retrieve ids for entity type after id" in {
      val entityType = entityTypes(0)
      val entityTypePids = pids.filter(_.entityTypeHint == entityType)
      val result =
        query
          .currentPersistenceIds(entityType = entityType, afterId = Some(entityTypePids(9).id), limit = 7)
          .runWith(Sink.seq)
          .futureValue

      result shouldBe entityTypePids.slice(10, 17).map(_.id)
    }

    List(false, true).foreach { paged =>
      val queryKind = if (paged) "paged Java lookup" else "Scala lookup without a cursor"
      s"match SQL pattern characters literally in entity types for $queryKind" in {
        val javadslQuery = PersistenceQuery(testKit.system)
          .getReadJournalFor(classOf[JavadslR2dbcReadJournal], R2dbcReadJournal.Identifier)
        val cases = Seq(
          "order_v2" -> "orderxv2",
          "rate%type" -> "ratextype",
          "with!mark" -> "withmark",
          "with\\mark" -> "withmark")
        cases.foreach { case (literalName, similarName) =>
          val prefix = nextEntityType()
          val entityType = s"$prefix-$literalName"
          val first = PersistenceId(entityType, "a")
          val second = PersistenceId(entityType, "b")
          val other = PersistenceId(s"$prefix-$similarName", "a")
          val probe = createTestProbe[Done]()
          Vector(first, second, other).foreach { pid =>
            val ref = spawn(TestActors.Persister(pid))
            ref ! Persister.PersistWithAck("value", probe.ref)
            probe.expectMessage(Done)
            ref ! Persister.Stop(probe.ref)
            probe.expectMessage(Done)
          }

          withClue(s"$entityType: ") {
            if (paged) {
              // Start before both entity types, independent of their relative collation order.
              val result = javadslQuery
                .currentPersistenceIds(entityType, Optional.of(s"$prefix-"), 10)
                .asScala
                .runWith(Sink.seq)
                .futureValue
              result shouldBe Seq(first.id, second.id)
            } else {
              val result = query.currentPersistenceIds(entityType, None, limit = 10).runWith(Sink.seq).futureValue
              result shouldBe Seq(first.id, second.id)
            }
          }
        }
      }
    }
  }

}

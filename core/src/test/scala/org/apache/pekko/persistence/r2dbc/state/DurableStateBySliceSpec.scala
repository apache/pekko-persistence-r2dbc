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

package org.apache.pekko.persistence.r2dbc.state

import java.time.Instant

import scala.concurrent.Await
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.util.Using

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.FishingOutcomes
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.testkit.typed.scaladsl.TestProbe
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.DeletedDurableState
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.TestActors
import pekko.persistence.r2dbc.TestActors.DurableStatePersister.DeleteWithAck
import pekko.persistence.r2dbc.TestActors.DurableStatePersister.Persist
import pekko.persistence.r2dbc.TestActors.DurableStatePersister.PersistWithAck
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.internal.Sql.DialectInterpolation
import pekko.persistence.r2dbc.internal.h2.H2Connections
import pekko.persistence.r2dbc.state.javadsl.{ R2dbcDurableStateStore => JavadslDurableStateStore }
import pekko.persistence.r2dbc.state.scaladsl.DurableStateDao
import pekko.persistence.r2dbc.state.scaladsl.R2dbcDurableStateStore
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.stream.KillSwitches
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object DurableStateBySliceSpec {
  sealed trait QueryType
  case object Live extends QueryType
  case object Current extends QueryType

  private val customEntityType = "BySliceCustomEntity"
  private val customTableName = "durable_state_by_slice_test"

  def config: Config =
    TestConfig.backtrackingDisabledConfig
      .withFallback(ConfigFactory.parseString(s"""
    pekko.persistence.r2dbc.state.custom-table {
      "$customEntityType" = "$customTableName"
    }
    pekko.persistence.r2dbc-small-buffer = $${pekko.persistence.r2dbc}
    pekko.persistence.r2dbc-small-buffer.query {
      buffer-size = 3
    }
    """))
      .withFallback(TestConfig.config)
      .resolve()
}

class DurableStateBySliceSpec
    extends ScalaTestWithActorTestKit(DurableStateBySliceSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import DurableStateBySliceSpec._

  override def typedSystem: ActorSystem[?] = system

  private var cleanupCustomTable = false

  private def customStateBySliceTable: String = {
    val table = stateSettings.schema.fold(customTableName)(schema => s"$schema.$customTableName")
    assert(table != stateSettings.durableStateTableWithSchema,
      "The custom entity must use a separate durable state table")
    table
  }

  override protected def afterAll(): Unit = {
    val shutdown: AutoCloseable = () => super.afterAll()
    Using.resource(shutdown) { _ =>
      if (cleanupCustomTable) {
        val _ = Await.result(
          r2dbcExecutor.executeDdl("drop custom durable state table")(
            _.createStatement(s"drop table if exists $customStateBySliceTable")),
          20.seconds)
      }
    }
  }

  private val query = DurableStateStoreRegistry(testKit.system)
    .durableStateStoreFor[R2dbcDurableStateStore[String]](R2dbcDurableStateStore.Identifier)

  private class Setup {
    val entityType = nextEntityType()
    val persistenceId = nextPid(entityType)
    val slice = query.sliceForPersistenceId(persistenceId)
    val persister = spawn(TestActors.DurableStatePersister(persistenceId))
    val probe = createTestProbe[Done]()
    val updatedDurableStateProbe = createTestProbe[UpdatedDurableState[String]]()
    val killSwitch = KillSwitches.shared("test")
  }

  def fishForState(state: String, probe: TestProbe[UpdatedDurableState[String]]): Seq[UpdatedDurableState[String]] =
    probe.fishForMessage(probe.remainingOrDefault) { chg =>
      if (chg.value == state)
        FishingOutcomes.complete
      else
        FishingOutcomes.continueAndIgnore
    }

  "Durable state changes in a custom table" should {
    "read the configured table from both DSLs and resume after its offset" in {
      val defaultEntityType = nextEntityType()
      val customPid = nextPid(customEntityType)
      val defaultPid = nextPid(defaultEntityType)
      val customSlice = query.sliceForPersistenceId(customPid)
      val defaultSlice = query.sliceForPersistenceId(defaultPid)
      val customTable = customStateBySliceTable
      val defaultTable = stateSettings.durableStateTableWithSchema

      implicit val dialect: Dialect = stateSettings.dialect
      val tableDdl = dialect match {
        case Dialect.H2                      => H2Connections.durableStateTableDdl(customTable, createSliceIndexes = false)
        case Dialect.MySQL | Dialect.MariaDB =>
          List(s"create table if not exists $customTable like $defaultTable")
        case Dialect.Postgres | Dialect.Yugabyte | Dialect.Oracle =>
          List(s"create table if not exists $customTable as select * from $defaultTable where 1 = 0")
      }
      cleanupCustomTable = true
      tableDdl.foreach { stmt =>
        r2dbcExecutor
          .executeDdl("create custom durable state table")(_.createStatement(stmt))
          .futureValue
      }
      r2dbcExecutor
        .updateOne("clear custom durable state table")(_.createStatement(s"delete from $customTable"))
        .futureValue

      query.upsertObject(customPid, 1L, "custom-first", "").futureValue
      query.upsertObject(defaultPid, 1L, "default-first", "").futureValue
      query.getObject(customPid).futureValue.value shouldBe Some("custom-first")

      // Check the two physical tables without going through the store's table-selection logic.
      def persistenceIdsIn(table: String): IndexedSeq[String] = {
        val selectIds = sql"select persistence_id from $table where persistence_id in (?, ?)"
        r2dbcExecutor
          .select[String]("select physical durable state rows")(
            _.createStatement(selectIds).bind(0, customPid).bind(1, defaultPid),
            _.get("persistence_id", classOf[String]))
          .futureValue
      }
      persistenceIdsIn(customTable) shouldBe Vector(customPid)
      persistenceIdsIn(defaultTable) shouldBe Vector(defaultPid)

      val customChanges = query
        .currentChangesBySlices(customEntityType, customSlice, customSlice, NoOffset)
        .collect { case update: UpdatedDurableState[String] => update }
        .runWith(Sink.seq)
        .futureValue
      customChanges.map(update => (update.persistenceId, update.revision, update.value)) shouldBe
      Vector((customPid, 1L, "custom-first"))

      val defaultChanges = query
        .currentChangesBySlices(defaultEntityType, defaultSlice, defaultSlice, NoOffset)
        .collect { case update: UpdatedDurableState[String] => update }
        .runWith(Sink.seq)
        .futureValue
      defaultChanges.map(update => (update.persistenceId, update.revision, update.value)) shouldBe
      Vector((defaultPid, 1L, "default-first"))

      val cursor = customChanges.head.offset.asInstanceOf[TimestampOffset]
      val javaQuery = DurableStateStoreRegistry(system)
        .getDurableStateStoreFor(classOf[JavadslDurableStateStore[String]], JavadslDurableStateStore.Identifier)
      javaQuery
        .currentChangesBySlices(customEntityType, customSlice, customSlice, cursor)
        .asScala
        .runWith(Sink.seq)
        .futureValue shouldBe empty

      query.upsertObject(customPid, 2L, "custom-second", "").futureValue
      val ((terminated, killSwitch), firstChange) = javaQuery
        .changesBySlices(customEntityType, customSlice, customSlice, cursor)
        .asScala
        .collect { case update: UpdatedDurableState[String] => update }
        .watchTermination(Keep.right)
        .viaMat(KillSwitches.single)(Keep.both)
        .toMat(Sink.head)(Keep.both)
        .run()
      val stopLiveQuery: AutoCloseable = () => {
        killSwitch.shutdown()
        val _ = terminated.futureValue
      }
      Using.resource(stopLiveQuery) { _ =>
        val next = firstChange.futureValue
        (next.persistenceId, next.revision, next.value) shouldBe ((customPid, 2L, "custom-second"))
      }

      val dao = DurableStateDao.fromConfig(stateSettings, ConfigFactory.empty())(system, system.executionContext)
      eventually {
        val customBuckets = dao
          .countBuckets(customEntityType, customSlice, customSlice, Instant.EPOCH, limit = 2)
          .futureValue
        customBuckets.map(_.count).sum shouldBe 1L
        val defaultBuckets = dao
          .countBuckets(defaultEntityType, defaultSlice, defaultSlice, Instant.EPOCH, limit = 2)
          .futureValue
        defaultBuckets.map(_.count).sum shouldBe 1L
      }
    }
  }

  "Durable state rows for backtracking" should {
    "include the revision" in {
      val entityType = nextEntityType()
      val persistenceId = nextPid(entityType)
      val slice = query.sliceForPersistenceId(persistenceId)
      query.upsertObject(persistenceId, 1L, "s1", "").futureValue
      query.upsertObject(persistenceId, 2L, "s2", "").futureValue

      val dao = DurableStateDao.fromConfig(stateSettings, ConfigFactory.empty())(system, system.executionContext)
      dao
        .rowsBySlices(entityType, slice, slice, java.time.Instant.EPOCH, None, scala.concurrent.duration.Duration.Zero,
          backtracking = true)
        .runWith(Sink.seq)
        .futureValue
        .map(row => (row.persistenceId, row.revision)) shouldBe Seq(persistenceId -> 2L)
    }
  }

  List[QueryType](Current, Live).foreach { queryType =>
    def doQuery(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        offset: Offset,
        queryImpl: R2dbcDurableStateStore[String] = query): Source[DurableStateChange[String], NotUsed] =
      queryType match {
        case Live =>
          queryImpl.changesBySlices(entityType, minSlice, maxSlice, offset)
        case Current =>
          queryImpl.currentChangesBySlices(entityType, minSlice, maxSlice, offset)
      }

    def assertFinished(probe: TestProbe[?], streamDone: Future[Done]): Unit =
      queryType match {
        case Live =>
          probe.expectNoMessage()
        case Current =>
          probe.expectNoMessage()
          streamDone.futureValue
      }

    s"$queryType changesBySlices" should {
      "return latest state for NoOffset" in new Setup {
        for (i <- 1 to 20) {
          persister ! PersistWithAck(s"s-$i", probe.ref)
          probe.expectMessage(10.seconds, Done)
        }

        val done =
          doQuery(entityType, slice, slice, NoOffset)
            .collect { case u: UpdatedDurableState[String] => u }
            .via(killSwitch.flow)
            .runWith(Sink.foreach(updatedDurableStateProbe.ref.tell))

        fishForState(s"s-20", updatedDurableStateProbe)
        assertFinished(updatedDurableStateProbe, done)
        killSwitch.shutdown()
      }

      "only return states after an offset" in new Setup {
        for (i <- 1 to 20) {
          persister ! PersistWithAck(s"s-$i", probe.ref)
          probe.expectMessage(Done)
        }

        val done =
          doQuery(entityType, slice, slice, NoOffset)
            .collect { case u: UpdatedDurableState[String] => u }
            .via(killSwitch.flow)
            .runWith(Sink.foreach(updatedDurableStateProbe.ref.tell))

        val result = fishForState(s"s-20", updatedDurableStateProbe).last

        val offset = result.offset

        for (i <- 21 to 30) {
          queryType match {
            case Live =>
              // don't wait for ack
              persister ! Persist(s"s-$i")
            case Current =>
              persister ! PersistWithAck(s"s-$i", probe.ref)
              probe.expectMessage(Done)
          }
        }

        val updatedDurableStateProbe2 = createTestProbe[UpdatedDurableState[String]]()

        val withOffsetDone =
          doQuery(entityType, slice, slice, offset)
            .collect { case u: UpdatedDurableState[String] => u }
            .via(killSwitch.flow)
            .runWith(Sink.foreach(updatedDurableStateProbe2.ref.tell))

        val result2 = fishForState(s"s-30", updatedDurableStateProbe2)

        result2.map(_.revision).min shouldBe >(result.revision)

        assertFinished(updatedDurableStateProbe2, withOffsetDone)
        killSwitch.shutdown()
      }

      "emit DeletedDurableState for latest deleted state" in new Setup {
        val timeout = 10.seconds
        for (i <- 1 to 3) {
          persister ! PersistWithAck(s"s-$i", probe.ref)
          probe.expectMessage(timeout, Done)
        }

        // Use store directly to ensure delete is committed before query runs.
        // (Effect.delete() in Pekko DurableStateBehavior is fire-and-forget: side effects
        // like thenRun fire before the DB write completes, creating a race for Current queries.)
        query.deleteObject(persistenceId, 4L).futureValue

        val deletedDurableStateProbe = createTestProbe[DeletedDurableState[String]]()

        val done =
          doQuery(entityType, slice, slice, NoOffset)
            .collect { case d: DeletedDurableState[String] => d }
            .via(killSwitch.flow)
            .runWith(Sink.foreach(deletedDurableStateProbe.ref.tell))

        deletedDurableStateProbe.receiveMessage(timeout).revision shouldBe 4
        assertFinished(updatedDurableStateProbe, done)
        killSwitch.shutdown()
      }
    }
  }

  // tests just relevant for current query
  "Current changesBySlices" should {
    "filter states with the same timestamp based on seen sequence nrs" in new Setup {
      persister ! PersistWithAck("s-1", probe.ref)
      probe.expectMessage(Done)
      val singleState: UpdatedDurableState[String] =
        query
          .currentChangesBySlices(entityType, slice, slice, NoOffset)
          .collect { case u: UpdatedDurableState[String] => u }
          .runWith(Sink.head)
          .futureValue
      val offset = singleState.offset.asInstanceOf[TimestampOffset]
      offset.seen shouldEqual Map(singleState.persistenceId -> singleState.revision)
      query
        .currentChangesBySlices(entityType, slice, slice, offset)
        .take(1)
        .runWith(Sink.headOption)
        .futureValue shouldEqual None
    }

    "not filter states with the same timestamp based on sequence nrs" in new Setup {
      persister ! PersistWithAck("s-1", probe.ref)
      probe.expectMessage(Done)
      val singleState: UpdatedDurableState[String] =
        query
          .currentChangesBySlices(entityType, slice, slice, NoOffset)
          .collect { case u: UpdatedDurableState[String] => u }
          .runWith(Sink.head)
          .futureValue
      val offset = singleState.offset.asInstanceOf[TimestampOffset]
      offset.seen shouldEqual Map(singleState.persistenceId -> singleState.revision)

      val offsetWithoutSeen = TimestampOffset(offset.timestamp, Map.empty)
      val singleState2 = query
        .currentChangesBySlices(entityType, slice, slice, offsetWithoutSeen)
        .collect { case u: UpdatedDurableState[String] => u }
        .runWith(Sink.headOption)
        .futureValue
      singleState2.get.value shouldBe "s-1"
    }

  }

  // tests just relevant for live query
  "Live changesBySlices" should {
    "find new changes" in new Setup {
      for (i <- 1 to 20) {
        persister ! PersistWithAck(s"s-$i", probe.ref)
        probe.expectMessage(Done)
      }
      val done =
        query
          .changesBySlices(entityType, slice, slice, NoOffset)
          .collect { case u: UpdatedDurableState[String] => u }
          .via(killSwitch.flow)
          .runWith(Sink.foreach(updatedDurableStateProbe.ref.tell))

      fishForState(s"s-20", updatedDurableStateProbe)

      for (i <- 21 to 40) {
        persister ! PersistWithAck(s"s-$i", probe.ref)
        probe.expectMessage(Done)
      }

      fishForState(s"s-40", updatedDurableStateProbe)
      killSwitch.shutdown()
    }

    "find delete" in new Setup {
      for (i <- 1 to 19) {
        persister ! PersistWithAck(s"s-$i", probe.ref)
        probe.expectMessage(Done)
      }

      val deletedDurableStateProbe = createTestProbe[DeletedDurableState[String]]()

      val done =
        query
          .changesBySlices(entityType, slice, slice, NoOffset)
          .via(killSwitch.flow)
          .runWith(Sink.foreach {
            case u: UpdatedDurableState[String] => updatedDurableStateProbe.ref.tell(u)
            case u: DeletedDurableState[String] => deletedDurableStateProbe.ref.tell(u)
          })
      fishForState("s-19", updatedDurableStateProbe).last.revision shouldBe 19

      persister ! DeleteWithAck(probe.ref)
      probe.expectMessage(Done)
      deletedDurableStateProbe.receiveMessage().revision shouldBe 20

      for (i <- 21 to 40) {
        persister ! PersistWithAck(s"s-$i", probe.ref)
        probe.expectMessage(Done)
      }
      fishForState("s-40", updatedDurableStateProbe).last.revision shouldBe 40

      persister ! DeleteWithAck(probe.ref)
      probe.expectMessage(Done)
      deletedDurableStateProbe.receiveMessage().revision shouldBe 41

      killSwitch.shutdown()
    }

  }

}

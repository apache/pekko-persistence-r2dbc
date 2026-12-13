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

package org.apache.pekko.persistence.r2dbc

import java.nio.charset.StandardCharsets.UTF_8

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.FilteredPayload
import pekko.persistence.SerializedEvent
import pekko.persistence.query.PersistenceQuery
import pekko.persistence.r2dbc.TestActors.DurableStatePersister
import pekko.persistence.r2dbc.TestActors.Persister
import pekko.persistence.r2dbc.cleanup.scaladsl.EventSourcedCleanup
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PayloadCodec.RichRow
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.serialization.Serializers
import pekko.stream.scaladsl.Sink

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.ConfigFactory

/**
 * The purpose of this test is to verify JSONB payloads, but it can also be run with ordinary BYTEA payloads. To test
 * with JSONB the db schema should be created with `ddl-scripts/create_tables_postgres_jsonb.sql` and start `sbt` with
 *
 * {{{
 * sbt -Dpekko.persistence.r2dbc.journal.payload-column-type=JSONB -Dpekko.persistence.r2dbc.snapshot.payload-column-type=JSONB -Dpekko.persistence.r2dbc.state.payload-column-type=JSONB
 * }}}
 *
 * Note that other tests may fail with JSONB column type because the test data isn't in json.
 */
object PayloadSpec {
  val config = ConfigFactory
    .parseString("""
    pekko.serialization.jackson.jackson-json.compression.algorithm = off
    pekko.persistence.r2dbc.cleanup.events-journal-delete-batch-size = 1
    """)
    .withFallback(TestConfig.config)

  final case class TestRow(pid: String, seqNr: Long, payload: Array[Byte])

  final case class TestJson(a: String, i: Int) extends JsonSerializable

  implicit class JsonString(val s: String) extends AnyVal {
    // don't care about json formatting, which may be different for JSONB and BYTEA
    def clearWhitespace: String = {
      val sb = new StringBuilder(s.length)
      s.foreach { ch =>
        if (!ch.isWhitespace)
          sb.append(ch)
      }
      sb.result()
    }
  }
}

class PayloadSpec
    extends ScalaTestWithActorTestKit(PayloadSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import PayloadSpec._

  override def typedSystem: ActorSystem[?] = system

  private lazy val query = PersistenceQuery(system).readJournalFor[R2dbcReadJournal](R2dbcReadJournal.Identifier)

  private def testJournalPersister(persistenceId: String, msg: Any): Unit = {
    val probe = createTestProbe[Any]()
    val ref1 = spawn(Persister(persistenceId))
    ref1 ! Persister.PersistWithAck(msg, probe.ref)
    probe.expectMessage(Done)
    testKit.stop(ref1)

    val ref2 = spawn(Persister(persistenceId))
    ref2 ! Persister.GetState(probe.ref)
    probe.receiveMessage().toString.clearWhitespace shouldBe msg.toString.clearWhitespace
    testKit.stop(ref2)
  }

  private def testDurableStatePersister(persistenceId: String, msg: Any): Unit = {
    val probe = createTestProbe[Any]()
    val ref1 = spawn(DurableStatePersister(persistenceId))
    ref1 ! DurableStatePersister.PersistWithAck(msg, probe.ref)
    probe.expectMessage(Done)
    testKit.stop(ref1)

    val ref2 = spawn(DurableStatePersister(persistenceId))
    ref2 ! DurableStatePersister.GetState(probe.ref)
    probe.receiveMessage().toString.clearWhitespace shouldBe msg.toString.clearWhitespace
    testKit.stop(ref2)
  }

  private def selectJournalRow(persistenceId: String): TestRow = {
    implicit val codec: PayloadCodec = journalSettings.journalPayloadCodec

    r2dbcExecutor
      .selectOne[TestRow]("test")(
        connection =>
          connection.createStatement(
            s"select * from ${journalSettings.journalTableWithSchema} where persistence_id = '$persistenceId'"),
        row => {
          val payload = row.getPayloadOrEmpty("event_payload")
          TestRow(
            pid = row.get("persistence_id", classOf[String]),
            seqNr = row.get[java.lang.Long]("seq_nr", classOf[java.lang.Long]),
            payload)
        })
      .futureValue
      .get
  }

  private def selectSnapshotRow(persistenceId: String): TestRow = {
    implicit val codec: PayloadCodec = snapshotSettings.snapshotPayloadCodec

    r2dbcExecutor
      .selectOne[TestRow]("test")(
        connection =>
          connection.createStatement(
            s"select * from ${snapshotSettings.snapshotsTableWithSchema} where persistence_id = '$persistenceId'"),
        row => {
          val payload = row.getPayloadOrEmpty("snapshot")
          TestRow(
            pid = row.get("persistence_id", classOf[String]),
            seqNr = row.get[java.lang.Long]("seq_nr", classOf[java.lang.Long]),
            payload)
        })
      .futureValue
      .get
  }

  private def selectDurableStateRow(persistenceId: String): TestRow = {
    implicit val codec: PayloadCodec = stateSettings.durableStatePayloadCodec

    r2dbcExecutor
      .selectOne[TestRow]("test")(
        connection =>
          connection.createStatement(
            s"select * from ${stateSettings.durableStateTableWithSchema} where persistence_id = '$persistenceId'"),
        row => {
          val payload = row.getPayloadOrEmpty("state_payload")
          TestRow(
            pid = row.get("persistence_id", classOf[String]),
            seqNr = row.get[java.lang.Long]("revision", classOf[java.lang.Long]),
            payload)
        })
      .futureValue
      .get
  }

  "journal" should {
    "store json string payload" in {
      val persistenceId = nextPid(nextEntityType())
      val msg = """{"a": "b"}"""
      testJournalPersister(persistenceId, msg)

      val row = selectJournalRow(persistenceId)
      new String(row.payload, UTF_8) shouldBe msg
    }

    "store serialized json payload" in {
      val persistenceId = nextPid(nextEntityType())
      val msg = TestJson("b", 17)
      testJournalPersister(persistenceId, msg)

      val row = selectJournalRow(persistenceId)
      new String(row.payload, UTF_8).clearWhitespace shouldBe """{"a":"b","i":17}""".clearWhitespace
    }

    "store built-in filtered markers between JSON events and read them without a payload" in {
      val persistenceId = nextPid(nextEntityType())
      val first = """{"event": "first"}"""
      val last = """{"event": "last"}"""
      val serializer = SerializationExtension(system).findSerializerFor(FilteredPayload)
      val markerManifest = Serializers.manifestFor(serializer, FilteredPayload)
      val serializedMarker =
        new SerializedEvent(serializer.toBinary(FilteredPayload), serializer.identifier, markerManifest)
      val persister = spawn(Persister(persistenceId))
      val ack = createTestProbe[Done]()
      Seq(first, FilteredPayload, serializedMarker, last).foreach { event =>
        persister ! Persister.PersistWithAck(event, ack.ref)
        ack.expectMessage(Done)
      }
      testKit.stop(persister)

      implicit val codec: PayloadCodec = journalSettings.journalPayloadCodec
      val expectedMarkerPayload = if (codec == PayloadCodec.JsonCodec) "{}" else ""
      val markers = r2dbcExecutor
        .select[(Long, Int, String, String)]("read stored filtered markers")(
          connection =>
            connection
              .createStatement(TestConfig.dialectSql(
                "select seq_nr, event_ser_id, event_ser_manifest, event_payload " +
                s"from ${journalSettings.journalTableWithSchema} where persistence_id = ? and seq_nr in (2, 3) order by seq_nr"))
              .bind(0, persistenceId),
          row =>
            (
              row.get("seq_nr", classOf[java.lang.Long]).longValue,
              row.get("event_ser_id", classOf[java.lang.Integer]).intValue,
              row.get("event_ser_manifest", classOf[String]),
              new String(row.getPayloadOrEmpty("event_payload"), UTF_8)))
        .futureValue
      markers shouldBe Seq(
        (2L, serializer.identifier, markerManifest, expectedMarkerPayload),
        (3L, serializer.identifier, markerManifest, expectedMarkerPayload))

      val envelopes = query.currentEventsByPersistenceIdTyped[String](persistenceId, 1L, Long.MaxValue)
        .runWith(Sink.seq)
        .futureValue
      envelopes.map(_.sequenceNr) shouldBe Seq(1L, 2L, 3L, 4L)
      envelopes.map(_.filtered) shouldBe Seq(false, true, true, false)
      envelopes.map(_.eventOption.map(_.clearWhitespace)) shouldBe
      Seq(Some(first.clearWhitespace), None, None, Some(last.clearWhitespace))

      val restarted = spawn(Persister(persistenceId))
      val state = createTestProbe[String]()
      restarted ! Persister.GetState(state.ref)
      state.receiveMessage().clearWhitespace shouldBe s"$first|$last".clearWhitespace
      testKit.stop(restarted)
    }

    "keep the latest sequence number and snapshot after batched event cleanup" in {
      val persistenceId = nextPid(nextEntityType())
      val snapshot = """{"state": "snapshot"}"""
      val snapshotAck = createTestProbe[Long]()
      val initial =
        spawn(Persister.withSnapshotAck(PersistenceId.ofUniqueId(persistenceId), Set.empty, snapshotAck.ref))
      val ack = createTestProbe[Done]()
      initial ! Persister.PersistWithAck(snapshot, ack.ref)
      ack.expectMessage(Done)
      snapshotAck.expectMessage(1L)
      initial ! Persister.PersistWithAck("""{"state": "before cleanup"}""", ack.ref)
      ack.expectMessage(Done)
      testKit.stop(initial)

      val cleanup = new EventSourcedCleanup(system)
      cleanup.deleteAllEvents(persistenceId, resetSequenceNumber = false).futureValue shouldBe Done

      val marker = selectJournalRow(persistenceId)
      marker.seqNr shouldBe 2L
      val expectedMarkerPayload =
        if (journalSettings.journalPayloadCodec == PayloadCodec.JsonCodec) "{}" else ""
      new String(marker.payload, UTF_8) shouldBe expectedMarkerPayload
      query.currentEventsByPersistenceIdTyped[String](persistenceId, 1L, Long.MaxValue)
        .runWith(Sink.seq)
        .futureValue shouldBe empty

      val savedSnapshot = selectSnapshotRow(persistenceId)
      savedSnapshot.seqNr shouldBe 1L
      new String(savedSnapshot.payload, UTF_8).clearWhitespace shouldBe snapshot.clearWhitespace

      val restarted = spawn(Persister(persistenceId))
      val state = createTestProbe[String]()
      restarted ! Persister.GetState(state.ref)
      state.receiveMessage().clearWhitespace shouldBe snapshot.clearWhitespace
      val seqNr = createTestProbe[Long]()
      restarted ! Persister.GetSeqNr(seqNr.ref)
      seqNr.expectMessage(2L)
      restarted ! Persister.PersistWithAck("""{"state": "after cleanup"}""", ack.ref)
      ack.expectMessage(Done)
      restarted ! Persister.GetSeqNr(seqNr.ref)
      seqNr.expectMessage(3L)
      testKit.stop(restarted)
    }
  }

  "snapshot store" should {
    "store json string payload" in {
      val persistenceId = nextPid(nextEntityType())
      val msg = """{"a": "snap"}"""
      testJournalPersister(persistenceId, msg)

      val row = selectSnapshotRow(persistenceId)
      new String(row.payload, UTF_8).clearWhitespace shouldBe msg.clearWhitespace
    }
  }

  "durable state" should {
    "store json string payload" in {
      val persistenceId = nextPid(nextEntityType())
      val msg = """{"a": "b"}"""
      testDurableStatePersister(persistenceId, msg)

      val row = selectDurableStateRow(persistenceId)
      new String(row.payload, UTF_8).clearWhitespace shouldBe msg.clearWhitespace
    }

    "store serialized json payload" in {
      val persistenceId = nextPid(nextEntityType())
      val msg = TestJson("b", 17)
      testDurableStatePersister(persistenceId, msg)

      val row = selectDurableStateRow(persistenceId)
      new String(row.payload, UTF_8).clearWhitespace shouldBe """{"a":"b","i":17}""".clearWhitespace
    }

    "store delete marker" in {
      val persistenceId = nextPid(nextEntityType())
      val probe = createTestProbe[Any]()

      val msg = """{"a": "to be deleted"}"""

      // persist first so we have a known row at revision 1
      val ref1 = spawn(DurableStatePersister(persistenceId))
      ref1 ! DurableStatePersister.PersistWithAck(msg, probe.ref)
      probe.expectMessage(Done)

      val row1 = selectDurableStateRow(persistenceId)
      new String(row1.payload, UTF_8).clearWhitespace shouldBe msg.clearWhitespace

      // delete after change: updates the row to a delete marker (revision 2)
      ref1 ! DurableStatePersister.DeleteWithAck(probe.ref)
      probe.expectMessage(Done)
      testKit.stop(ref1)

      val row2 = selectDurableStateRow(persistenceId)
      row2.payload.toVector shouldBe stateSettings.durableStatePayloadCodec.nonePayload.toVector

      val ref2 = spawn(DurableStatePersister(persistenceId))
      ref2 ! DurableStatePersister.GetState(probe.ref)
      probe.expectMessage("") // after delete

      // persist new state after the delete
      val msg2 = """{"b": "new state"}"""
      ref2 ! DurableStatePersister.PersistWithAck(msg2, probe.ref)
      probe.expectMessage(Done)
      testKit.stop(ref2)

      val row3 = selectDurableStateRow(persistenceId)
      new String(row3.payload, UTF_8).clearWhitespace shouldBe msg2.clearWhitespace

      // delete again
      val ref3 = spawn(DurableStatePersister(persistenceId))
      ref3 ! DurableStatePersister.DeleteWithAck(probe.ref)
      probe.expectMessage(Done)
      testKit.stop(ref3)

      val row4 = selectDurableStateRow(persistenceId)
      row4.payload.toVector shouldBe stateSettings.durableStatePayloadCodec.nonePayload.toVector
    }
  }
}

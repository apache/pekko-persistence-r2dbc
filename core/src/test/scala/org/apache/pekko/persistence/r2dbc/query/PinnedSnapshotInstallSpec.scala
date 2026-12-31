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

import java.nio.file.{ Files, Paths }
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicReference

import scala.concurrent.duration._
import scala.concurrent.{ Await, ExecutionContext, Future }
import scala.util.Using

import io.r2dbc.spi.R2dbcException

import org.apache.pekko
import pekko.Done
import pekko.actor.ExtendedActorSystem
import pekko.actor.typed.scaladsl.adapter._
import pekko.persistence.r2dbc.query.scaladsl.R2dbcReadJournal
import pekko.serialization.{ SerializationExtension, Serializers }
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.{ Offset, TimestampOffset }
import pekko.persistence.r2dbc.internal.R2dbcExecutor
import pekko.persistence.r2dbc.query.scaladsl.QueryDao
import pekko.persistence.r2dbc.snapshot.PinnedSnapshotBootstrap.{
  RetainedHistory,
  SnapshotTransaction,
  StandaloneScope
}
import pekko.persistence.r2dbc.snapshot.{ PinnedSnapshotBootstrap, SnapshotDao }
import pekko.persistence.r2dbc.{ ConnectionFactoryProvider, Dialect, QuerySettings, TestConfig }
import pekko.stream.scaladsl.{ Sink, Source }

import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

import com.typesafe.config.{ Config, ConfigValueFactory }

class PinnedSnapshotInstallSpec extends ScalaTestWithActorTestKit(TestConfig.config) with AnyWordSpecLike {
  private implicit val ec: ExecutionContext = system.executionContext

  private def await[A](value: Future[A]): A = Await.result(value, 15.seconds)
  private def script(relative: String): String =
    List(Paths.get("ddl-scripts", relative), Paths.get("..", "ddl-scripts", relative))
      .find(Files.isRegularFile(_)).map(Files.readString(_)).getOrElse(fail(s"Missing repository DDL: $relative"))

  private class Deployment extends AutoCloseable {
    private var created = false
    val schema = "pin_" + UUID.randomUUID().toString.replace("-", "")
    val consumer = schema + "_consumer"
    private val password = UUID.randomUUID().toString
    private val connectionPath = "pekko.persistence.r2dbc.connection-factory"
    private val config = system.settings.config
    private def literal(value: String) = ConfigValueFactory.fromAnyRef(value)
    val owner = new Client(config, connectionPath)
    private val consumerPath = schema + ".connection"
    private val credentials = config.getConfig(connectionPath).withValue("user", literal(consumer))
      .withValue("password", literal(password))
    val reader = new Client(config.withValue(consumerPath, credentials.root()), consumerPath)

    class Client(conf: Config, path: String) {
      private val settings = QuerySettings(conf.getConfig("pekko.persistence.r2dbc.query")
        .withValue("schema", literal(schema)).withValue("use-connection-factory", literal(path)))
      private lazy val pool = ConnectionFactoryProvider(system).connectionFactoryFor(path, conf)
      lazy val executor = new R2dbcExecutor(pool, LoggerFactory.getLogger(getClass), settings.logDbCallsExceeding, None)
      lazy val bootstrap =
        new PinnedSnapshotBootstrap(settings, SnapshotDao.fromConfig(settings.snapshotSettings, conf), pool, None)
      lazy val ordinary = QueryDao.fromConfig(settings, conf)
      lazy val journal = new R2dbcReadJournal(system.toClassic.asInstanceOf[ExtendedActorSystem],
        settings.config.withValue("start-from-snapshot.enabled", literal("on"))
          .withValue("publish-events", literal("off")).withFallback(conf), "pekko.persistence.r2dbc.query")
      def observed(
          factory: io.r2dbc.spi.ConnectionFactory => io.r2dbc.spi.ConnectionFactory): PinnedSnapshotBootstrap = {
        val direct = ExecutionContext.fromExecutor(r => r.run())
        new PinnedSnapshotBootstrap(settings, SnapshotDao.fromConfig(settings.snapshotSettings, conf), factory(pool),
          None)(system, direct)
      }
      def pinned(id: UUID): QueryDao = QueryDao.forPinnedSnapshots(settings, conf, id)
      def sql(
          query: String): Unit = await(executor.withAutoCommitConnection("pinned snapshot test fixture") { connection =>
        // Submit the complete production script verbatim. Splitting on semicolons breaks SQL and PL/pgSQL functions.
        Source.fromPublisher(connection.createBatch().add(query).execute()).flatMapConcat(r =>
          Source.fromPublisher(r.getRowsUpdated))
          .runWith(Sink.ignore)
      })
      def ack(id: UUID, pid: String, seq: Long): Unit =
        await(executor.withConnection("pinned snapshot transactional acknowledgement")(
          bootstrap.acknowledgeSnapshotInTx(_, id, pid, seq)))
    }

    def setup(): Unit = {
      owner.sql(s"CREATE SCHEMA $schema; CREATE ROLE $consumer LOGIN PASSWORD '$password';")
      created = true
      owner.sql(s"SET search_path=$schema,pg_catalog; " + script("create_tables_postgres.sql") +
        s"""
        GRANT USAGE ON SCHEMA $schema TO $consumer;
        GRANT SELECT ON event_journal TO $consumer;
        INSERT INTO event_journal(slice,entity_type,persistence_id,seq_nr,db_timestamp,event_ser_id,event_ser_manifest,event_payload,writer)
          VALUES (0,'Widget','Widget|A',1,'2020-03-01',1,'','a',''),(0,'Widget','Widget|A',2,'2020-03-02',1,'','b','');
        INSERT INTO snapshot(slice,entity_type,persistence_id,seq_nr,db_timestamp,write_timestamp,ser_id,ser_manifest,snapshot)
          VALUES (0,'Widget','Widget|A',1,'2020-03-01',1,1,'','a');
        RESET search_path;""")
    }
    // A's uncovered second event predates B's snapshot; advancing to the latest snapshot time would skip it.
    def prepareSnapshots(): Unit = {
      val serializer = SerializationExtension(system.toClassic).findSerializerFor("one")
      def bytes(value: String): String =
        serializer.toBinary(value).iterator.map(b => f"${b & 255}%02x").mkString
      val ser = serializer.identifier
      val manifest = Serializers.manifestFor(serializer, "one")
      owner.sql(s"""
        UPDATE $schema.snapshot SET ser_id=$ser,ser_manifest='$manifest',snapshot=decode('${bytes("A")}','hex');
        UPDATE $schema.event_journal SET event_ser_id=$ser,event_ser_manifest='$manifest',
          event_payload=CASE WHEN seq_nr = 1 THEN decode('${bytes("covered-A")}','hex')
            ELSE decode('${bytes("tail-A")}','hex') END;
        INSERT INTO $schema.snapshot(slice,entity_type,persistence_id,seq_nr,db_timestamp,write_timestamp,
           ser_id,ser_manifest,snapshot)
          VALUES (0,'Widget','Widget|B',1,'2020-03-02 12:00:00+00',1,$ser,'$manifest',decode('${bytes("B")}','hex'));
        INSERT INTO $schema.event_journal(slice,entity_type,persistence_id,seq_nr,db_timestamp,
           event_ser_id,event_ser_manifest,event_payload,writer)
          VALUES (0,'Widget','Widget|B',2,'2020-03-03',$ser,'$manifest',decode('${bytes("tail-B")}','hex'),'');
        CREATE TABLE $schema.effects (pid TEXT PRIMARY KEY);
        GRANT INSERT ON $schema.effects TO $consumer;
        """)
    }
    def effects: Seq[String] =
      await(owner.executor.select("test committed effects")(
        _.createStatement(s"SELECT pid FROM $schema.effects ORDER BY pid"),
        _.get(0, classOf[String])))

    def install(): Unit =
      owner.sql(s"SET search_path=$schema,pg_catalog; " + script("optional/pinned_snapshots_postgres.sql") + s"""
        GRANT SELECT ON pinned_snapshot_generation, pinned_snapshot_generation_row TO $consumer;
        GRANT UPDATE (lock_anchor) ON pinned_snapshot_generation TO $consumer;
        GRANT EXECUTE ON FUNCTION pinned_snapshot_ack(UUID,VARCHAR,BIGINT,VARCHAR) TO $consumer;
        RESET search_path;""")
    override def close(): Unit = if (created)
      owner.sql(s"DROP SCHEMA IF EXISTS $schema CASCADE; DROP ROLE IF EXISTS $consumer")
  }

  // The PostgreSQL integration job provides a disposable DB account with CREATE SCHEMA and CREATE ROLE.
  // Other dialects and JSON payload layouts do not implement this optional contract.
  private def withDeployment(test: Deployment => Unit): Unit = {
    assume(TestConfig.dialect == Dialect.Postgres &&
      system.settings.config.getString("pekko.persistence.r2dbc.snapshot.payload-column-type").equalsIgnoreCase(
        "BYTEA"))
    Using.resource(new Deployment) { deployment =>
      deployment.setup()
      test(deployment)
    }
  }

  private def rows(query: QueryDao, entity: String = "Widget"): Seq[Long] =
    await(query.rowsBySlices(entity, 0, 0, Instant.EPOCH, None, Duration.Zero, backtracking = false).runWith(
      Sink.seq)).map(_.seqNr)
  private def count(query: QueryDao, entity: String = "Widget"): Long =
    await(query.countBuckets(entity, 0, 0, Instant.EPOCH, 8)).map(_.count).sum
  private def unavailable(id: UUID)(read: => Any): Unit =
    assert(intercept[IllegalStateException](read).getMessage.contains(id.toString))

  // The fixture keeps its journal for the whole test. This DB check does not prove real retention policy.
  private val present = new RetainedHistory {
    override def verify(tx: SnapshotTransaction, scope: StandaloneScope, start: TimestampOffset): Future[Done] =
      tx.selectOne(tx.statement("SELECT 1"))(_.get(0, classOf[java.lang.Integer])).map { result =>
        assert(result.contains(1))
        Done
      }
  }

  "The optional PostgreSQL pinned snapshot installation" should {

    "deliver every snapshot and uncovered event once when a pinned stream is stopped and restarted in both phases" in
    withDeployment { d =>
      d.install()
      d.prepareSnapshots()
      val id = UUID.randomUUID()
      await(d.owner.bootstrap.create(id, "Widget", 0, 0, TimestampOffset.Zero))
      def from(offset: Offset) =
        d.reader.journal.eventsBySlicesStartingFromPinnedSnapshots[String, String](
          id, "Widget", 0, 0, offset, value => "snapshot-" + value)
      val first = await(from(TimestampOffset.Zero).runWith(Sink.head))
      assert(first.event == "snapshot-A")
      assert(await(d.owner.bootstrap.state(id)).acknowledged == 0L)
      assert(await(from(first.offset).runWith(Sink.head)).event == "snapshot-A")
      d.reader.ack(id, "Widget|A", 1L)
      val second = await(from(first.offset).runWith(Sink.head))
      assert(second.event == "snapshot-B")
      d.reader.ack(id, "Widget|B", 1L)
      val tail = await(from(second.offset).take(2).runWith(Sink.seq))
      assert(tail.map(e => (e.persistenceId, e.sequenceNr, e.event)) ==
        Seq(("Widget|A", 2L, "tail-A"), ("Widget|B", 2L, "tail-B")))
      // Stop after the first journal event. A's offset is earlier than the snapshot of B, which must not hide B's tail.
      // Backtracking can first repeat events up to the offset, without their payload.
      val resumed = await(from(tail.head.offset).filter(_.eventOption.isDefined).runWith(Sink.head))
      assert((resumed.persistenceId, resumed.sequenceNr, resumed.event) == (("Widget|B", 2L, "tail-B")))
    }

    "resume with an uncovered event that is older than its snapshot after the covered events have been deleted" in
    withDeployment { d =>
      d.install()
      d.prepareSnapshots()
      // Clocks can differ between nodes, so a later sequence number can have an earlier timestamp.
      d.owner.sql(s"""
        DELETE FROM ${d.schema}.event_journal WHERE persistence_id = 'Widget|A' AND seq_nr = 1;
        UPDATE ${d.schema}.event_journal SET db_timestamp = '2020-02-01'
          WHERE persistence_id = 'Widget|A' AND seq_nr = 2;""")
      val id = UUID.randomUUID()
      await(d.owner.bootstrap.create(id, "Widget", 0, 0, TimestampOffset.Zero))
      def from(offset: Offset) =
        d.reader.journal.eventsBySlicesStartingFromPinnedSnapshots[String, String](
          id, "Widget", 0, 0, offset, value => "snapshot-" + value)
      val snapshots = await(from(TimestampOffset.Zero).take(2).runWith(Sink.seq))
      assert(snapshots.map(_.event) == Seq("snapshot-A", "snapshot-B"))
      d.reader.ack(id, "Widget|A", 1L)
      d.reader.ack(id, "Widget|B", 1L)
      val tail = await(from(snapshots.last.offset).take(2).runWith(Sink.seq))
      assert(tail.map(e => (e.persistenceId, e.sequenceNr, e.event)) ==
        Seq(("Widget|A", 2L, "tail-A"), ("Widget|B", 2L, "tail-B")))
    }

    "restart standalone processing after the last committed effect and admit only the uncovered journal" in
    withDeployment { d =>
      import PinnedSnapshotBootstrap.ApplySnapshotEffect
      d.install()
      d.prepareSnapshots()
      val scope = StandaloneScope(UUID.randomUUID(), "reader", "Widget", 0, 0)
      await(d.owner.bootstrap.createStandalone(scope, TimestampOffset.Zero, Some(present)))
      val stopped = new IllegalStateException("stop during the second snapshot")
      // Backtracking can first repeat events up to the offset, without their payload.
      def consume(stop: Boolean, offset: Offset = TimestampOffset.Zero, events: Long = 2L) =
        d.reader.journal.eventsAfterStandaloneSnapshotBootstrap[String, String](
          scope, offset, Some(present), identity) { (tx, env) =>
          tx.update(tx.statement(s"INSERT INTO ${d.schema}.effects VALUES ($$1)").bind(0, env.event)).map { _ =>
            if (stop && env.event == "B") throw stopped
            ApplySnapshotEffect
          }
        }.filter(_.eventOption.isDefined).take(events).runWith(Sink.seq)
      assert(intercept[IllegalStateException](await(consume(true))) eq stopped)
      assert(await(d.owner.bootstrap.state(scope.generation)).acknowledged == 1L)
      assert(d.effects == Seq("A"))
      val tail = await(consume(false))
      assert(tail.map(e => (e.persistenceId, e.sequenceNr, e.event)) ==
        Seq(("Widget|A", 2L, "tail-A"), ("Widget|B", 2L, "tail-B")))
      assert(d.effects == Seq("A", "B"))
      assert(await(d.owner.bootstrap.state(scope.generation)).acknowledged == 2L)
      // Stop after the first journal event. A second effect for a snapshot would violate the primary key of effects.
      val resumed = await(consume(false, tail.head.offset, events = 1L))
      assert(resumed.map(e => (e.persistenceId, e.sequenceNr, e.event)) == Seq(("Widget|B", 2L, "tail-B")))
      assert(d.effects == Seq("A", "B"))
    }

    "abort a pending callback without waiting for its future or acknowledging the row" in withDeployment { d =>
      import PinnedSnapshotBootstrap.{ ApplySnapshotEffect, SnapshotDisposition, StandaloneAbort }
      import scala.concurrent.Promise
      d.install()
      val scope = StandaloneScope(UUID.randomUUID(), "reader", "Widget", 0, 0)
      await(d.owner.bootstrap.createStandalone(scope, TimestampOffset.Zero, Some(present)))
      val entered = Promise[SnapshotTransaction]()
      val callback = Promise[SnapshotDisposition]()
      val abort = new StandaloneAbort
      val result = d.reader.bootstrap.standaloneStep(scope, TimestampOffset.Zero, present, abort, 10.seconds) {
        (tx, _) =>
          entered.success(tx)
          callback.future
      }
      val handle = await(entered.future)
      abort.cancel()
      intercept[CancellationException](await(result))
      intercept[CancellationException](handle.statement("SELECT 1"))
      callback.success(ApplySnapshotEffect)
      assert(await(d.owner.bootstrap.state(scope.generation)).acknowledged == 0L)
    }

    "finish an admitted ACK before rolling back on cancellation" in withDeployment { d =>
      import PinnedSnapshotBootstrap.{ ApplySnapshotEffect, StandaloneAbort }
      import io.r2dbc.spi.{ Connection, ConnectionFactory, ConnectionFactoryMetadata }
      import java.lang.reflect.{ InvocationTargetException, Proxy }
      import java.util.concurrent.ConcurrentLinkedQueue
      import scala.jdk.CollectionConverters._
      import org.reactivestreams.Publisher
      import reactor.core.publisher.Mono

      d.install()
      d.prepareSnapshots()
      val scope = StandaloneScope(UUID.randomUUID(), "reader", "Widget", 0, 0)
      await(d.owner.bootstrap.createStandalone(scope, TimestampOffset.Zero, Some(present)))
      val abort = new StandaloneAbort
      val events = new ConcurrentLinkedQueue[String]()
      val closed = scala.concurrent.Promise[Done]()
      def observe(c: Connection): Connection =
        Proxy.newProxyInstance(classOf[Connection].getClassLoader, Array(classOf[Connection]),
          (_, method, args) => {
            def call(): AnyRef =
              try method.invoke(c, Option(args).getOrElse(Array.empty[AnyRef]): _*)
              catch { case ex: InvocationTargetException => throw ex.getCause }
            method.getName match {
              case "createStatement" if args(0).toString.contains("pinned_snapshot_ack") =>
                abort.cancel()
                events.add("ack")
                call()
              case "rollbackTransaction" =>
                events.add("rollback")
                call()
              case "close" =>
                val result = call()
                closed.trySuccess(Done)
                result
              case _ => call()
            }
          }).asInstanceOf[Connection]
      // Intercept only the driver boundary: production constructs and executes all SQL against PostgreSQL.
      val step = d.reader.observed(delegate =>
        new ConnectionFactory {
          override def create(): Publisher[? <: Connection] =
            Mono.from(delegate.create()).map[Connection](c => observe(c))
          override def getMetadata: ConnectionFactoryMetadata = delegate.getMetadata
        })
      val result = step.standaloneStep(scope, TimestampOffset.Zero, present, abort, 10.seconds) { (tx, row) =>
        tx.update(tx.statement(s"INSERT INTO ${d.schema}.effects VALUES ($$1)").bind(0, row.persistenceId))
          .map(_ => ApplySnapshotEffect)
      }
      intercept[CancellationException](await(result))
      await(closed.future)
      assert(d.effects.isEmpty)
      assert(await(d.owner.bootstrap.state(scope.generation)).acknowledged == 0L)
      assert(events.asScala.toList == List("ack", "rollback"))
    }

    "leave ordinary data and count queries usable before any optional objects or privileges exist" in
    withDeployment { d =>
      assert(rows(d.reader.ordinary) == Seq(1L, 2L))
      assert(count(d.reader.ordinary) == 2L)
    }

    "fail before any rows or counts can escape from an unknown or incomplete generation, including empty queries" in
    withDeployment { d =>
      d.install()
      val id = UUID.randomUUID()
      val view = d.reader.pinned(id)
      unavailable(id)(rows(view))
      unavailable(id)(rows(view, "Empty"))
      unavailable(id)(count(view, "Empty"))
      await(d.owner.bootstrap.create(id, "Widget", 0, 0, TimestampOffset.Zero))
      assert(await(d.owner.bootstrap.state(id)).total == 1L)
      unavailable(id)(rows(view))
      unavailable(id)(count(view))
      val empty = UUID.randomUUID()
      await(d.owner.bootstrap.create(empty, "Empty", 0, 0, TimestampOffset.Zero))
      assert(rows(d.reader.pinned(empty), "Empty").isEmpty)
      assert(count(d.reader.pinned(empty), "Empty") == 0L)
    }

    "require a writable connection for pinned pages but not ordinary reads" in withDeployment { d =>
      d.install()
      val id = UUID.randomUUID()
      await(d.owner.bootstrap.create(id, "Empty", 0, 0, TimestampOffset.Zero))
      // The restricted reader has not opened a connection yet. This tests a read-only transaction on a primary,
      // not a replicated standby.
      d.owner.sql(s"ALTER ROLE ${d.consumer} SET default_transaction_read_only = on")
      assert(rows(d.reader.ordinary) == Seq(1L, 2L))
      assert(intercept[R2dbcException](rows(d.reader.pinned(id), "Empty")).getSqlState == "25006")
      assert(intercept[R2dbcException](count(d.reader.pinned(id), "Empty")).getSqlState == "25006")
    }

    "invalidate borrowed retention-check handles at both transaction boundaries, including failed checks" in
    withDeployment { d =>
      d.install()
      val start = TimestampOffset.Zero
      val scope = StandaloneScope(UUID.randomUUID(), "reader", "Empty", 0, 0)
      val captured = new AtomicReference[SnapshotTransaction]()
      def record(effect: SnapshotTransaction => Future[Done]): RetainedHistory = new RetainedHistory {
        override def verify(tx: SnapshotTransaction, scope: StandaloneScope, eventStart: TimestampOffset)
            : Future[Done] = {
          captured.set(tx)
          effect(tx)
        }
      }
      def expired(): Unit = { intercept[CancellationException](captured.get().statement("SELECT 1")); () }
      // Only the lifetime of the transaction handle is under test, not the external retention authority.
      val available = record(tx =>
        tx.selectOne(tx.statement("SELECT 1"))(_.get(0, classOf[java.lang.Integer])).map { result =>
          assert(result.contains(1)); Done
        })
      await(d.owner.bootstrap.createStandalone(scope, start, Some(available)))
      expired()
      assert(await(d.reader.bootstrap.verifyStandaloneAdmission(scope, start, available)) == start)
      expired()
      val denied = new IllegalStateException("retention denied")
      assert(intercept[IllegalStateException](await(d.reader.bootstrap.verifyStandaloneAdmission(scope, start,
        record(_ => Future.failed(denied))))) eq denied)
      expired()
      assert(intercept[IllegalStateException](
        await(d.owner.bootstrap.createStandalone(scope.copy(generation = UUID.randomUUID()),
          start, Some(record(_ => throw denied))))) eq denied)
      expired()
    }

    "only return a matching snapshot floor after its acknowledgement commits" in withDeployment { d =>
      import PinnedSnapshotBootstrap.{ SkipSnapshotEffect, StandaloneAbort }

      d.install()
      val scope = StandaloneScope(UUID.randomUUID(), "reader", "Widget", 0, 0)
      val start = TimestampOffset.Zero
      val allowed = new RetainedHistory {
        override def verify(tx: SnapshotTransaction, scope: StandaloneScope, eventStart: TimestampOffset)
            : Future[Done] =
          Future.successful(Done)
      }
      await(d.owner.bootstrap.createStandalone(scope, start, Some(allowed)))
      intercept[IllegalArgumentException](await(d.reader.bootstrap.committedStandaloneFloor(scope, "Widget|A", 0)))

      // The consumer intentionally skips applying a snapshot; its database acknowledgement is still real.
      val processed = await(d.reader.bootstrap.standaloneStep(scope, start, allowed, new StandaloneAbort, 5.seconds) {
        (_, _) => Future.successful(SkipSnapshotEffect)
      })
      assert(processed)
      assert(await(d.reader.bootstrap.committedStandaloneFloor(scope, "Widget|A", 0)).contains(1L))
      assert(await(d.reader.bootstrap.committedStandaloneFloor(scope, "Widget|Other", 0)).isEmpty)
      intercept[IllegalArgumentException](await(
        d.reader.bootstrap.committedStandaloneFloor(scope.copy(owner = "other"), "Widget|A", 0)))
      intercept[IllegalArgumentException](await(
        d.reader.bootstrap.committedStandaloneFloor(scope.copy(generation = UUID.randomUUID()), "Widget|A", 0)))
    }

    "allow only the next transactional ACK, retain coverage until retirement, then fail rather than replay" in
    withDeployment { d =>
      d.install()
      val id = UUID.randomUUID()
      await(d.owner.bootstrap.create(id, "Widget", 0, 0, TimestampOffset.Zero))
      val header = d.schema + ".pinned_snapshot_generation"
      val coverage = d.schema + ".pinned_snapshot_generation_row"
      assert(intercept[R2dbcException](d.reader.sql(s"UPDATE $header SET acknowledged=1")).getSqlState == "42501")
      assert(intercept[R2dbcException](d.reader.sql(s"DELETE FROM $coverage")).getSqlState == "42501")
      intercept[IllegalStateException](d.reader.ack(id, "Widget|A", 2L))
      assert(await(d.reader.bootstrap.state(id)).acknowledged == 0L)
      d.reader.ack(id, "Widget|A", 1L)
      intercept[IllegalStateException](d.reader.ack(id, "Widget|A", 1L))
      assert(rows(d.reader.pinned(id)) == Seq(2L))
      assert(count(d.reader.pinned(id)) == 1L)
      d.owner.sql(s"BEGIN; SELECT generation FROM $header WHERE generation='$id' FOR UPDATE; " +
        s"DELETE FROM $coverage WHERE generation='$id'; DELETE FROM $header WHERE generation='$id'; COMMIT;")
      unavailable(id)(rows(d.reader.pinned(id)))
      unavailable(id)(count(d.reader.pinned(id)))
    }
  }
}

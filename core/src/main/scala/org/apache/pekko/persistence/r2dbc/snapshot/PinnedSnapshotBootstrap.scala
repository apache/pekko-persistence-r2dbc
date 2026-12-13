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

package org.apache.pekko.persistence.r2dbc.snapshot

import java.time.Instant
import java.util.UUID
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

import io.r2dbc.spi.Connection
import io.r2dbc.spi.ConnectionFactory
import io.r2dbc.spi.Row
import io.r2dbc.spi.Statement

import org.apache.pekko.Done
import org.apache.pekko.NotUsed
import org.apache.pekko.actor.typed.ActorSystem
import org.apache.pekko.annotation.InternalApi
import org.apache.pekko.persistence.query.TimestampOffset
import org.apache.pekko.persistence.r2dbc.QuerySettings
import org.apache.pekko.persistence.r2dbc.internal.R2dbcExecutor
import org.apache.pekko.persistence.r2dbc.snapshot.SnapshotDao.SerializedSnapshotRow
import org.apache.pekko.stream.scaladsl.Source

import org.slf4j.LoggerFactory

@InternalApi
private[pekko] object PinnedSnapshotBootstrap {
  def tableName(schema: Option[String], name: String): String = schema.fold(name)(_ + "." + name)

  val generationTable = "pinned_snapshot_generation"
  val rowTable = "pinned_snapshot_generation_row"

  final case class StandaloneScope(generation: UUID, owner: String, entityType: String, minSlice: Int, maxSlice: Int) {
    require(owner.nonEmpty, "Standalone generation requires a stable owner")
    require(minSlice <= maxSlice, "Invalid slice range")
  }

  // One hook per materialization, so cancelled-source observation does not accumulate with the size of a generation.
  final class StandaloneAbort {
    private var cancelled = false
    private var onCancel: Option[() => Unit] = None

    private[snapshot] def register(hook: () => Unit): Boolean = synchronized {
      if (cancelled) false
      else {
        require(onCancel.isEmpty, "A standalone bootstrap must run one transaction at a time")
        onCancel = Some(hook)
        true
      }
    }

    private[snapshot] def remove(hook: () => Unit): Unit = synchronized {
      if (onCancel.contains(hook)) onCancel = None
    }

    def cancel(): Unit = {
      val signal = synchronized {
        cancelled = true
        val current = onCancel
        onCancel = None
        current
      }
      signal.foreach(_.apply())
    }
  }

  // Restricted handle: driver, not the callback, manages commit/rollback/connection lifecycle.
  // The contract requires writes through this handle; it cannot roll back side effects done elsewhere.
  final class SnapshotTransaction private[snapshot] (connection: Connection)(
      implicit system: ActorSystem[?], ec: ExecutionContext) {
    private var active = true
    private var running = 0
    private lazy val drained = Promise[Done]()

    private[snapshot] def invalidate(): Unit = synchronized { active = false }

    private[snapshot] def verifyActive(): Unit = synchronized {
      if (!active) throw new CancellationException("Standalone snapshot transaction is no longer active")
    }

    // Admission and cancellation must agree on which SQL operations own this connection. Do not start rollback
    // until admitted operations (including the ACK) settle, or an ACK could run after the rollback.
    private[snapshot] def run[A](operation: => Future[A]): Future[A] = {
      synchronized {
        verifyActive()
        running += 1
      }
      try operation.andThen { case _ => release() }(ExecutionContext.parasitic)
      catch {
        case NonFatal(cause) =>
          release()
          throw cause
      }
    }

    private def release(): Unit = {
      val signal = synchronized {
        running -= 1
        !active && running == 0
      }
      if (signal) drained.trySuccess(Done)
    }

    private[snapshot] def whenIdle(): Future[Done] = synchronized {
      active = false
      if (running == 0) Future.successful(Done)
      else drained.future
    }

    def statement(sql: String): Statement = {
      verifyActive()
      connection.createStatement(sql)
    }

    def update(statement: Statement): Future[Long] =
      run(R2dbcExecutor.updateOneInTx(statement))

    def selectOne[A](statement: Statement)(decode: Row => A): Future[Option[A]] =
      run(R2dbcExecutor.selectOneInTx(statement, decode))
  }

  sealed trait SnapshotDisposition
  case object ApplySnapshotEffect extends SnapshotDisposition
  case object SkipSnapshotEffect extends SnapshotDisposition

  /**
   * The caller must verify an actual retention contract for uncovered journal rows for this scope, from the pinned
   * starting offset until consumption. The driver cannot infer retention from an offset or a table having rows.
   * Failure vetoes bootstrap or admission. A successful check must not be a mere in-memory boolean.
   */
  trait RetainedHistory {
    def verify(tx: SnapshotTransaction, scope: StandaloneScope, eventStart: TimestampOffset): Future[Done]
  }

  final case class State(
      id: UUID,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      eventStart: TimestampOffset,
      acknowledged: Long,
      total: Long,
      standaloneOwner: Option[String]) {
    def complete: Boolean = acknowledged == total
  }
}

/**
 * INTERNAL proof of concept for a PostgreSQL snapshot generation using explicit, durable progress.
 *
 * The deployment must retain journal records not covered by this generation until consumed. This object pins snapshot
 * versions, not later journal records. The caller has to acknowledge each delivered snapshot in the very same
 * transaction as its business effect. No completion is inferred from delivering or deserializing a snapshot.
 */
@InternalApi
private[pekko] final class PinnedSnapshotBootstrap private[r2dbc] (
    settings: QuerySettings,
    snapshotDao: SnapshotDao,
    connectionFactory: ConnectionFactory,
    closeCallsExceeding: Option[FiniteDuration])(implicit system: ActorSystem[?], ec: ExecutionContext) {
  import PinnedSnapshotBootstrap._

  private val generations = tableName(settings.schema, generationTable)
  private val rows = tableName(settings.schema, rowTable)
  private val acknowledgeFunction = tableName(settings.schema, "pinned_snapshot_ack")
  private val snapshots = settings.snapshotSettings.snapshotsTableWithSchema
  private val executor = new R2dbcExecutor(
    connectionFactory,
    LoggerFactory.getLogger(classOf[PinnedSnapshotBootstrap]),
    settings.logDbCallsExceeding,
    closeCallsExceeding)

  /**
   * Exactly one transaction pins both metadata and copies of the snapshot rows. A concurrent create of the same ID
   * fails rather than replacing a checkpoint or observing a partially pinned generation.
   */
  def create(
      id: UUID,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      eventStart: TimestampOffset): Future[Done] =
    createGeneration(id, entityType, minSlice, maxSlice, eventStart, None, _ => Future.successful(Done))

  def createStandalone(
      scope: StandaloneScope,
      eventStart: TimestampOffset,
      retained: Option[RetainedHistory]): Future[Done] =
    retained match {
      case None        => Future.failed(new IllegalStateException("No retained journal history contract"))
      case Some(guard) =>
        createGeneration(scope.generation, scope.entityType, scope.minSlice, scope.maxSlice, eventStart,
          Some(scope.owner),
          conn => verifyRetainedHistory(conn, guard, scope, eventStart))
    }

  // The authority only borrows a transaction for its check. It must not reuse that handle later.
  private def verifyRetainedHistory(conn: Connection, guard: RetainedHistory, scope: StandaloneScope,
      start: TimestampOffset): Future[Done] = {
    val permission = new SnapshotTransaction(conn)
    try guard.verify(permission, scope, start).andThen { case _ => permission.invalidate() }(ExecutionContext.parasitic)
    catch {
      case NonFatal(cause) =>
        permission.invalidate()
        Future.failed(cause)
    }
  }

  private def createGeneration(
      id: UUID,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      eventStart: TimestampOffset,
      owner: Option[String],
      beforeCreate: Connection => Future[Done]): Future[Done] =
    executor.withConnection("create pinned snapshot generation") { conn =>
      require(minSlice <= maxSlice, "Invalid slice range")
      val startingTies = eventStart.seen.toVector.sortBy(_._1)
      val insertGeneration = conn
        .createStatement(s"""INSERT INTO $generations
           |(generation, entity_type, min_slice, max_slice, event_start, event_start_pid, event_start_seq, standalone_owner)
           |VALUES ($$1, $$2, $$3, $$4, $$5, $$6, $$7, $$8)""".stripMargin)
        .bind(0, id)
        .bind(1, entityType)
        .bind(2, minSlice)
        .bind(3, maxSlice)
        .bind(4, eventStart.timestamp)
        .bind(5, startingTies.map(_._1).toArray)
        .bind(6, startingTies.map(x => java.lang.Long.valueOf(x._2)).toArray)
      bindOwner(insertGeneration, 7, owner)

      val insertRows = conn
        .createStatement(s"""INSERT INTO $rows
           | (generation, ordinal, slice, persistence_id, seq_nr, db_timestamp, write_timestamp, snapshot,
           |  ser_id, ser_manifest, tags, meta_payload, meta_ser_id, meta_ser_manifest)
           |SELECT $$1, row_number() OVER (ORDER BY slice, persistence_id), slice, persistence_id, seq_nr,
           |       db_timestamp, write_timestamp, snapshot, ser_id, ser_manifest, tags, meta_payload,
           |       meta_ser_id, meta_ser_manifest
           |FROM $snapshots
           |WHERE entity_type = $$2 AND slice BETWEEN $$3 AND $$4 AND db_timestamp >= $$5
           |  AND db_timestamp <= transaction_timestamp()
           |""".stripMargin)
        .bind(0, id)
        .bind(1, entityType)
        .bind(2, minSlice)
        .bind(3, maxSlice)
        .bind(4, eventStart.timestamp)

      for {
        _ <- beforeCreate(conn)
        _ <- R2dbcExecutor.updateOneInTx(insertGeneration)
        count <- R2dbcExecutor.updateOneInTx(insertRows)
        _ <- R2dbcExecutor.updateOneInTx(
          conn.createStatement(s"UPDATE $generations SET total = $$2 WHERE generation = $$1")
            .bind(0, id).bind(1, count))
      } yield Done
    }

  /**
   * Must be called on the consumer's transaction, not a separate connection. The phase flips atomically when the
   * final pinned row is acknowledged. A stale or wrong identity fails the entire handler transaction.
   */
  def acknowledgeSnapshotInTx(conn: Connection, id: UUID, persistenceId: String, seqNr: Long): Future[Done] =
    acknowledge(conn, id, persistenceId, seqNr, None)

  private def bindOwner(stmt: Statement, index: Int, owner: Option[String]): Statement =
    owner.fold(stmt.bindNull(index, classOf[String]))(stmt.bind(index, _))

  private def acknowledge(
      conn: Connection,
      id: UUID,
      persistenceId: String,
      seqNr: Long,
      owner: Option[String]): Future[Done] = {
    val operation = conn.createStatement(s"SELECT $acknowledgeFunction($$1, $$2, $$3, $$4)")
      .bind(0, id).bind(1, persistenceId).bind(2, seqNr)
    R2dbcExecutor
      .selectOneInTx(bindOwner(operation, 3, owner),
        row => java.lang.Boolean.TRUE.equals(row.get(0, classOf[java.lang.Boolean])))
      .map {
        case Some(true) => Done
        case _          =>
          throw new IllegalStateException(s"Invalid next snapshot acknowledgement: $id / $persistenceId / $seqNr")
      }
  }

  private def selectGeneration(conn: Connection, id: UUID, lock: Boolean): Statement = {
    val suffix = if (lock) " FOR UPDATE" else ""
    conn.createStatement(s"""SELECT entity_type, min_slice, max_slice, event_start, event_start_pid, event_start_seq,
       |acknowledged, total, standalone_owner FROM $generations WHERE generation = $$1$suffix""".stripMargin)
      .bind(0, id)
  }

  private def decodeState(id: UUID, row: Row): State =
    State(
      id,
      row.get(0, classOf[String]),
      row.get(1, classOf[java.lang.Integer]).intValue,
      row.get(2, classOf[java.lang.Integer]).intValue,
      TimestampOffset(
        row.get(3, classOf[Instant]),
        row.get(4, classOf[Array[String]]).iterator
          .zip(row.get(5, classOf[Array[java.lang.Long]]).iterator.map(_.longValue)).toMap),
      row.get(6, classOf[java.lang.Long]).longValue,
      row.get(7, classOf[java.lang.Long]).longValue,
      Option(row.get(8, classOf[String])))

  private def verifyKnown(id: UUID, result: Option[State]): State =
    result.getOrElse(throw new IllegalArgumentException(s"Unknown pinned snapshot generation: $id"))

  private[r2dbc] def state(id: UUID): Future[State] =
    executor.selectOne("load pinned snapshot progress")(
      selectGeneration(_, id, lock = false),
      decodeState(id, _)).map(verifyKnown(id, _))

  private def validateStandalone(state: State, scope: StandaloneScope, supplied: TimestampOffset): Unit = {
    require(
      state.standaloneOwner.contains(scope.owner) &&
      state.entityType == scope.entityType && state.minSlice == scope.minSlice && state.maxSlice == scope.maxSlice,
      "Standalone snapshot scope or owner does not match the pinned generation")
    require(
      !supplied.timestamp.isBefore(state.eventStart.timestamp) &&
      (state.complete || (supplied.timestamp == state.eventStart.timestamp && supplied.seen == state.eventStart.seen)),
      "The journal checkpoint is not valid for the standalone snapshot phase")
  }

  private[r2dbc] def standaloneStep(
      scope: StandaloneScope,
      supplied: TimestampOffset,
      history: RetainedHistory,
      abort: StandaloneAbort,
      stepTimeout: FiniteDuration)(
      applySnapshot: (SnapshotTransaction, SerializedSnapshotRow) => Future[SnapshotDisposition]): Future[Boolean] =
    executor.withConnection("standalone pinned snapshot step") { conn =>
      val tx = new SnapshotTransaction(conn)
      val failure = Promise[Boolean]()
      def interrupt(cause: Throwable): Unit = {
        tx.invalidate()
        failure.tryFailure(cause)
        ()
      }
      val onCancel = () => interrupt(new CancellationException("Standalone snapshot bootstrap stream cancelled"))
      if (!abort.register(onCancel)) {
        onCancel()
        failure.future
      } else {
        val timer = system.scheduler.scheduleOnce(stepTimeout,
          () =>
            interrupt(new TimeoutException(s"Standalone snapshot step exceeded $stepTimeout")))
        // Lock the generation through app writes and ACK. Two materializations cannot apply the same ordinal.
        val locked =
          try tx.run(R2dbcExecutor.selectOneInTx(selectGeneration(conn, scope.generation, lock = true),
              decodeState(scope.generation, _)))
          catch { case NonFatal(cause) => Future.failed(cause) }
        val body = locked
          .flatMap { result =>
            tx.verifyActive()
            val s = verifyKnown(scope.generation, result)
            validateStandalone(s, scope, supplied)
            history.verify(tx, scope, s.eventStart).flatMap { _ =>
              tx.verifyActive()
              if (s.complete) Future.successful(false)
              else tx.selectOne(tx.statement(s"SELECT * FROM $rows WHERE generation = $$1 AND ordinal = $$2")
                .bind(0, scope.generation).bind(1, s.acknowledged + 1L))(
                snapshotDao.collectSerializedSnapshot).flatMap {
                case Some(row) =>
                  tx.verifyActive()
                  applySnapshot(tx, row).flatMap {
                    case ApplySnapshotEffect | SkipSnapshotEffect =>
                      tx.run(acknowledge(conn, scope.generation, row.persistenceId, row.seqNr, Some(scope.owner)))
                        .map(_ => true)
                  }
                case None =>
                  Future.failed(new IllegalStateException("Missing immutable pinned snapshot row"))
              }
            }
          }
        Future.firstCompletedOf(Vector(body, failure.future)).transformWith { result =>
          timer.cancel()
          abort.remove(onCancel)
          // Cancellation need not wait for a user callback, but it must wait for already issued SQL.
          tx.whenIdle().transform(_ => result)(ExecutionContext.parasitic)
        }
      }
    }

  private[r2dbc] def verifyStandaloneAdmission(
      scope: StandaloneScope,
      supplied: TimestampOffset,
      history: RetainedHistory): Future[TimestampOffset] =
    executor.withConnection("verify standalone journal admission") { conn =>
      R2dbcExecutor.selectOneInTx(selectGeneration(conn, scope.generation, lock = true),
        decodeState(scope.generation, _))
        .flatMap { result =>
          val s = verifyKnown(scope.generation, result)
          validateStandalone(s, scope, supplied)
          require(s.complete, "Standalone snapshot phase has not been durably completed")
          verifyRetainedHistory(conn, history, scope, s.eventStart).map { _ =>
            if (supplied.timestamp == s.eventStart.timestamp) {
              val seen = s.eventStart.seen.foldLeft(supplied.seen) { case (seen, (pid, seq)) =>
                seen.updated(pid, math.max(seq, seen.getOrElse(pid, 0L)))
              }
              supplied.copy(seen = seen)
            } else supplied
          }
        }
    }

  /**
   * Durable floor for the one completed standalone scope. A valid generation without this PID is not coverage;
   * missing or mismatched generation authority is an error, never interpreted as an ordinary missing predecessor.
   */
  private[pekko] def committedStandaloneFloor(scope: StandaloneScope, pid: String, slice: Int): Future[Option[Long]] = {
    require(slice >= scope.minSlice && slice <= scope.maxSlice,
      "Pinned snapshot predecessor is outside its slice range")
    executor
      .selectOne("load committed standalone snapshot predecessor")(
        _.createStatement(s"""SELECT g.entity_type, g.min_slice, g.max_slice, g.standalone_owner,
           |g.acknowledged, g.total, r.seq_nr, r.slice, r.ordinal
           |FROM $generations g LEFT JOIN $rows r ON r.generation = g.generation AND r.persistence_id = $$2
           |WHERE g.generation = $$1""".stripMargin).bind(0, scope.generation).bind(1, pid),
        row => {
          require(
            row.get(0, classOf[String]) == scope.entityType &&
            row.get(1, classOf[java.lang.Integer]).intValue == scope.minSlice &&
            row.get(2, classOf[java.lang.Integer]).intValue == scope.maxSlice &&
            row.get(3, classOf[String]) == scope.owner,
            "Standalone snapshot scope or owner does not match the pinned generation")
          val acknowledged = row.get(4, classOf[java.lang.Long]).longValue
          require(acknowledged == row.get(5, classOf[java.lang.Long]).longValue,
            "An incomplete pinned snapshot generation cannot validate a journal predecessor")
          Option(row.get(6, classOf[java.lang.Long])).map { seq =>
            val ordinal = row.get(8, classOf[java.lang.Long]).longValue
            require(row.get(7, classOf[java.lang.Integer]).intValue == slice &&
              ordinal > 0L && ordinal <= acknowledged && seq.longValue > 0L,
              "Invalid committed snapshot predecessor")
            seq.longValue
          }
        })
      .map(_.getOrElse(throw new IllegalArgumentException(s"Unknown pinned snapshot generation: ${scope.generation}")))
  }

  private[r2dbc] def snapshotsAfter(progress: State): Source[SerializedSnapshotRow, NotUsed] =
    Source.unfoldAsync(progress.acknowledged) { last =>
      if (last >= progress.total) Future.successful(None)
      else
        executor.select("page pinned snapshots")(
          _.createStatement(s"""SELECT * FROM $rows
             |WHERE generation = $$1 AND ordinal > $$2 ORDER BY ordinal LIMIT $$3
             |""".stripMargin).bind(0, progress.id).bind(1, last).bind(2, settings.bufferSize),
          row => row.get("ordinal", classOf[java.lang.Long]).longValue -> snapshotDao.collectSerializedSnapshot(row))
          .map { page =>
            if (page.isEmpty)
              throw new IllegalStateException("Incomplete pinned snapshot generation: " + progress.id)
            Some(page.last._1 -> page.map(_._2))
          }
    }.mapConcat(identity)
}

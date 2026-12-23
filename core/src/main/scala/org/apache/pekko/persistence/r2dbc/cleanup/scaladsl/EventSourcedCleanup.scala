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

package org.apache.pekko.persistence.r2dbc.cleanup.scaladsl

import java.time.Instant

import scala.concurrent.Future
import scala.util.Failure
import scala.util.Success

import org.apache.pekko
import pekko.Done
import pekko.actor.ClassicActorSystemProvider
import pekko.actor.typed.ActorSystem
import pekko.annotation.ApiMayChange
import pekko.annotation.InternalApi
import pekko.persistence.SnapshotSelectionCriteria
import pekko.persistence.r2dbc.CleanupSettings
import pekko.persistence.r2dbc.JournalSettings
import pekko.persistence.r2dbc.SnapshotSettings
import pekko.persistence.r2dbc.journal.JournalDao
import pekko.persistence.r2dbc.snapshot.SnapshotDao

import org.slf4j.LoggerFactory

import com.typesafe.config.Config

/**
 * Scala API: Tool for deleting events and/or snapshots for a given list of `persistenceIds` without using persistent
 * actors.
 *
 * When running an operation with `EventSourcedCleanup` that deletes all events for a persistence id, the actor with
 * that persistence id must not be running! If the actor is restarted it would in that case be recovered to the wrong
 * state since the stored events have been deleted. Delete events before snapshot can still be used while the actor is
 * running.
 *
 * If `resetSequenceNumber` is `true` then the creating entity with the same `persistenceId` will start from 0.
 * Otherwise it will continue from the latest highest used sequence number.
 *
 * WARNING: reusing the same `persistenceId` after resetting the sequence number should be avoided, since it might be
 * confusing to reuse the same sequence number for new events.
 *
 * When a list of `persistenceIds` are given they are deleted sequentially in the order of the list. It's possible to
 * parallelize the deletes by running several cleanup operations at the same time operating on different sets of
 * `persistenceIds`.
 *
 * @since 2.0.0
 */
@ApiMayChange
final class EventSourcedCleanup(systemProvider: ClassicActorSystemProvider, configPath: String) {

  def this(systemProvider: ClassicActorSystemProvider) =
    this(systemProvider, "pekko.persistence.r2dbc.cleanup")

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] implicit val system: ActorSystem[?] = {
    import pekko.actor.typed.scaladsl.adapter._
    systemProvider.classicSystem.toTyped
  }

  import system.executionContext

  private val log = LoggerFactory.getLogger(classOf[EventSourcedCleanup])

  private val sharedConfigPath = configPath.replaceAll("""\.cleanup$""", "")
  private val systemConfig: Config = system.settings.config

  private val cleanupSettings = new CleanupSettings(systemConfig.getConfig(configPath))

  private val journalConfig = systemConfig.getConfig(sharedConfigPath + ".journal")
  private val journalSettings = JournalSettings(journalConfig)
  private val journalDao = JournalDao.fromConfig(journalSettings, journalConfig)

  private val snapshotConfig = systemConfig.getConfig(sharedConfigPath + ".snapshot")
  private val snapshotSettings = SnapshotSettings(snapshotConfig)
  private val snapshotDao = SnapshotDao.fromConfig(snapshotSettings, snapshotConfig)

  /**
   * Delete all events before a sequenceNr for the given persistence id. Snapshots are not deleted.
   *
   * @param persistenceId
   *   the persistence id to delete for
   * @param toSequenceNr
   *   sequence nr (inclusive) to delete up to
   */
  def deleteEventsTo(persistenceId: String, toSequenceNr: Long): Future[Done] = {
    log.debug("deleteEventsTo persistenceId [{}], toSequenceNr [{}]", persistenceId, toSequenceNr: java.lang.Long)
    journalDao
      .deleteEventsTo(
        persistenceId,
        toSequenceNr,
        resetSequenceNumber = false,
        cleanupSettings.eventsJournalDeleteBatchSize)
      .map(_ => Done)
  }

  /**
   * Delete all events related to one single `persistenceId`. Snapshots are not deleted.
   */
  def deleteAllEvents(persistenceId: String, resetSequenceNumber: Boolean): Future[Done] = {
    journalDao
      .deleteEventsTo(
        persistenceId,
        toSequenceNr = Long.MaxValue,
        resetSequenceNumber,
        cleanupSettings.eventsJournalDeleteBatchSize)
      .map(_ => Done)
  }

  /**
   * Delete all events related to the given list of `persistenceIds`. Snapshots are not deleted.
   */
  def deleteAllEvents(persistenceIds: Seq[String], resetSequenceNumber: Boolean): Future[Done] = {
    foreach(persistenceIds, "deleteAllEvents", pid => deleteAllEvents(pid, resetSequenceNumber))
  }

  /**
   * Delete events before a timestamp for the given persistence id. Snapshots are not deleted.
   *
   * This can be useful when the events are only used by Projections and are not needed for recovery of the entity. The
   * timestamp may correspond to the offset timestamp of the Projections, if events are not needed after all
   * Projections have processed them.
   *
   * Be aware that if all events of a persistence id are removed, the sequence number will start from 1 again if an
   * `EventSourcedBehavior` with the same persistence id is used again. That includes the marker that keeps the sequence
   * number after events have been deleted with `resetSequenceNumber = false`.
   *
   * All matching events are deleted in a single statement, `events-journal-delete-batch-size` is not used.
   * A very large delete can therefore exceed the `close-calls-exceeding` timeout. To remove a large backlog, call this
   * several times and advance the `timestamp` in smaller steps.
   *
   * @param persistenceId
   *   the persistence id to delete for
   * @param timestamp
   *   timestamp (exclusive) to delete up to
   */
  def deleteEventsBefore(persistenceId: String, timestamp: Instant): Future[Done] = {
    log.debug("deleteEventsBefore persistenceId [{}], timestamp [{}]", persistenceId, timestamp)
    journalDao.deleteEventsBefore(persistenceId, timestamp).map(_ => Done)
  }

  /**
   * Delete events before a timestamp for the given entity type and slice. Snapshots are not deleted.
   *
   * This can be useful when the events are only used by Projections and are not needed for recovery of the entity. The
   * timestamp may correspond to the offset timestamp of the Projections, if events are not needed after all
   * Projections have processed them.
   *
   * Be aware that if all events of a persistence id are removed, the sequence number will start from 1 again if an
   * `EventSourcedBehavior` with the same persistence id is used again. That includes the marker that keeps the sequence
   * number after events have been deleted with `resetSequenceNumber = false`.
   *
   * All matching events are deleted in a single statement, `events-journal-delete-batch-size` is not used.
   * A very large delete can therefore exceed the `close-calls-exceeding` timeout. To remove a large backlog, call this
   * several times and advance the `timestamp` in smaller steps.
   *
   * @param entityType
   *   the entity type to delete for
   * @param slice
   *   the slice to delete for
   * @param timestamp
   *   timestamp (exclusive) to delete up to
   */
  def deleteEventsBefore(entityType: String, slice: Int, timestamp: Instant): Future[Done] = {
    log.debug(
      "deleteEventsBefore entityType [{}], slice [{}], timestamp [{}]",
      entityType,
      slice: java.lang.Integer,
      timestamp)
    journalDao.deleteEventsBefore(entityType, slice, timestamp).map(_ => Done)
  }

  /**
   * Delete snapshots related to one single `persistenceId`. Events are not deleted.
   */
  def deleteSnapshot(persistenceId: String): Future[Done] = {
    snapshotDao
      .delete(persistenceId, SnapshotSelectionCriteria(maxSequenceNr = Long.MaxValue))
      .map(_ => Done)
  }

  /**
   * Delete all snapshots related to the given list of `persistenceIds`. Events are not deleted.
   */
  def deleteSnapshots(persistenceIds: Seq[String]): Future[Done] = {
    foreach(persistenceIds, "deleteSnapshots", pid => deleteSnapshot(pid))
  }

  /**
   * Deletes all events for the given persistence id from before the snapshot. The snapshot is not deleted. The event
   * with the same sequence number as the remaining snapshot is deleted.
   */
  def cleanupBeforeSnapshot(persistenceId: String): Future[Done] = {
    snapshotDao.load(persistenceId, SnapshotSelectionCriteria.Latest).flatMap {
      case None           => Future.successful(Done)
      case Some(snapshot) => deleteEventsTo(persistenceId, snapshot.seqNr)
    }
  }

  /**
   * See single persistenceId overload for what is done for each persistence id.
   */
  def cleanupBeforeSnapshot(persistenceIds: Seq[String]): Future[Done] = {
    foreach(persistenceIds, "cleanupBeforeSnapshot", pid => cleanupBeforeSnapshot(pid))
  }

  /**
   * Delete everything related to one single `persistenceId`. All events and snapshots are deleted.
   */
  def deleteAll(persistenceId: String, resetSequenceNumber: Boolean): Future[Done] = {
    for {
      _ <- deleteAllEvents(persistenceId, resetSequenceNumber)
      _ <- deleteSnapshot(persistenceId)
    } yield Done
  }

  /**
   * Delete everything related to the given list of `persistenceIds`. All events and snapshots are deleted.
   */
  def deleteAll(persistenceIds: Seq[String], resetSequenceNumber: Boolean): Future[Done] = {
    foreach(persistenceIds, "deleteAll", pid => deleteAll(pid, resetSequenceNumber))
  }

  private def foreach(
      persistenceIds: Seq[String],
      operationName: String,
      pidOperation: String => Future[Done]): Future[Done] = {
    val size = persistenceIds.size
    log.info("Cleanup started {} of [{}] persistenceId.", operationName, size: java.lang.Integer)

    def loop(remaining: List[String], n: Int): Future[Done] = {
      remaining match {
        case Nil         => Future.successful(Done)
        case pid :: tail =>
          pidOperation(pid).flatMap { _ =>
            if (n % cleanupSettings.logProgressEvery == 0)
              log.info("Cleanup {} [{}] of [{}].", operationName, n: java.lang.Integer, size: java.lang.Integer)
            loop(tail, n + 1)
          }
      }
    }

    val result = loop(persistenceIds.toList, n = 1)

    result.onComplete {
      case Success(_) =>
        log.info("Cleanup completed {} of [{}] persistenceId.", operationName, size: java.lang.Integer)
      case Failure(e) =>
        log.error(s"Cleanup $operationName failed.", e)
    }

    result
  }
}

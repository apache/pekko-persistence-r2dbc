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

package org.apache.pekko.persistence.r2dbc.query.scaladsl

import java.time.Instant
import java.time.{ Duration => JDuration }
import java.util.UUID

import scala.collection.mutable
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.ExtendedActorSystem
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.pubsub.Topic
import pekko.actor.typed.scaladsl.adapter._
import pekko.annotation.InternalApi
import pekko.persistence.FilteredPayload
import pekko.persistence.Persistence
import pekko.persistence.SerializedEvent
import pekko.persistence.SnapshotSelectionCriteria
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.scaladsl._
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.query.typed.scaladsl.{
  CurrentEventsByPersistenceIdStartingFromSnapshotQuery,
  CurrentEventsByPersistenceIdTypedQuery,
  CurrentEventsBySliceQuery,
  CurrentEventsBySliceStartingFromSnapshotsQuery,
  EventTimestampQuery,
  EventsByPersistenceIdStartingFromSnapshotQuery,
  EventsByPersistenceIdTypedQuery,
  EventsBySliceQuery,
  EventsBySliceStartingFromSnapshotsQuery,
  LoadEventQuery
}
import pekko.persistence.query.{ EventEnvelope => ClassicEventEnvelope }
import pekko.persistence.r2dbc.ConnectionFactoryProvider
import pekko.persistence.r2dbc.ConnectionFactorySettings
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.internal.BySliceQuery
import pekko.persistence.r2dbc.internal.ContinuousQuery
import pekko.persistence.r2dbc.internal.EnvelopeOrigin
import pekko.persistence.r2dbc.internal.PayloadCodec
import pekko.persistence.r2dbc.internal.PubSub
import pekko.persistence.r2dbc.internal.StartingFromSnapshotStage
import pekko.persistence.r2dbc.journal.JournalDao.SerializedJournalRow
import pekko.persistence.r2dbc.snapshot.PinnedSnapshotBootstrap
import pekko.persistence.r2dbc.snapshot.PinnedSnapshotBootstrap.{
  RetainedHistory,
  SnapshotDisposition,
  SnapshotTransaction,
  StandaloneAbort,
  StandaloneScope
}
import pekko.persistence.r2dbc.snapshot.SnapshotDao
import pekko.persistence.r2dbc.snapshot.SnapshotDao.SerializedSnapshotRow
import pekko.persistence.typed.PersistenceId
import pekko.serialization.SerializationExtension
import pekko.serialization.Serializers
import pekko.stream.OverflowStrategy
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Source

import org.slf4j.LoggerFactory

import com.typesafe.config.Config

object R2dbcReadJournal {
  val Identifier = "pekko.persistence.r2dbc.query"

  private final case class ByPersistenceIdState(queryCount: Int, rowCount: Int, latestSeqNr: Long)

  private final case class PersistenceIdsQueryState(queryCount: Int, rowCount: Int, latestPid: String)
}

final class R2dbcReadJournal(system: ExtendedActorSystem, config: Config, cfgPath: String)
    extends ReadJournal
    with CurrentEventsBySliceQuery
    with EventsBySliceQuery
    with CurrentEventsBySliceStartingFromSnapshotsQuery
    with EventsBySliceStartingFromSnapshotsQuery
    with EventTimestampQuery
    with LoadEventQuery
    with CurrentEventsByPersistenceIdQuery
    with CurrentEventsByPersistenceIdTypedQuery
    with EventsByPersistenceIdQuery
    with EventsByPersistenceIdTypedQuery
    with CurrentPersistenceIdsQuery
    with PagedPersistenceIdsQuery
    with EventsByPersistenceIdStartingFromSnapshotQuery
    with CurrentEventsByPersistenceIdStartingFromSnapshotQuery {
  import R2dbcReadJournal.ByPersistenceIdState
  import R2dbcReadJournal.PersistenceIdsQueryState

  private val log = LoggerFactory.getLogger(getClass)
  private val settings = QuerySettings(config)

  private implicit val typedSystem: ActorSystem[?] = system.toTyped
  import typedSystem.executionContext
  private val serialization = SerializationExtension(system)
  private val persistenceExt = Persistence(system)

  private val queryDao = QueryDao.fromConfig(settings, config)
  private lazy val snapshotDao = SnapshotDao.fromConfig(settings.snapshotSettings, config)

  private val filteredPayloadSerializer = serialization.findSerializerFor(FilteredPayload)
  private val filteredPayloadSerId = filteredPayloadSerializer.identifier
  // the FilteredPayload serializer is shared with other payload wrappers, so the manifest must be checked too
  private val filteredPayloadManifest = Serializers.manifestFor(filteredPayloadSerializer, FilteredPayload)

  private def isFiltered(row: SerializedJournalRow): Boolean =
    row.serId == filteredPayloadSerId && row.serManifest == filteredPayloadManifest

  private def deserializePayload[Event](row: SerializedJournalRow): Option[Event] =
    row.payload.map(payload => serialization.deserialize(payload, row.serId, row.serManifest).get.asInstanceOf[Event])

  private def createBySlice(
      dao: QueryDao,
      progressMarker: Option[BySliceQuery.ProgressMarker[EventEnvelope[Any]]])
      : BySliceQuery[SerializedJournalRow, EventEnvelope[Any]] = {
    val createEnvelope: (TimestampOffset, SerializedJournalRow) => EventEnvelope[Any] = (offset, row) => {
      val event = deserializePayload[Any](row)
      val metadata = row.metadata.map(meta => serialization.deserialize(meta.payload, meta.serId, meta.serManifest).get)
      val source = if (event.isDefined) EnvelopeOrigin.SourceQuery else EnvelopeOrigin.SourceBacktracking
      val filtered = isFiltered(row)

      new EventEnvelope(
        offset,
        row.persistenceId,
        row.seqNr,
        if (filtered) None else event,
        row.dbTimestamp.toEpochMilli,
        metadata,
        row.entityType,
        row.slice,
        filtered,
        source,
        tags = row.tags)
    }

    val extractOffset: EventEnvelope[Any] => TimestampOffset = env => env.offset.asInstanceOf[TimestampOffset]

    new BySliceQuery(dao, createEnvelope, extractOffset, settings, log, progressMarker)(
      typedSystem.executionContext)
  }

  private val _bySlice = {
    // Opt-in with backtracking-progress-when-idle. Only skipPubSubTooFarAhead uses (and removes) the progress
    // markers, so they are only emitted when it is in the stream. Without the progress marker the backtracking
    // queries never read past the position of the normal queries.
    val progressMarker =
      if (settings.backtrackingProgressWhenIdle && settings.journalPublishEvents && settings.backtrackingEnabled)
        Some(BySliceQuery.ProgressMarker[EventEnvelope[Any]](
          createBacktrackingProgressEnvelope,
          EnvelopeOrigin.fromBacktrackingProgress,
          () => queryDao.behindCurrentTimeClock()))
      else None

    createBySlice(queryDao, progressMarker)
  }

  private def createBacktrackingProgressEnvelope(
      entityType: String,
      slice: Int,
      timestamp: Instant): EventEnvelope[Any] =
    new EventEnvelope[Any](
      TimestampOffset(timestamp, timestamp, Map.empty),
      PersistenceId(entityType, "_backtracking-progress").id,
      0L,
      None,
      timestamp.toEpochMilli,
      None,
      entityType,
      slice,
      filtered = true,
      source = EnvelopeOrigin.SourceBacktrackingProgress)

  private def bySlice[Event]: BySliceQuery[SerializedJournalRow, EventEnvelope[Event]] =
    _bySlice.asInstanceOf[BySliceQuery[SerializedJournalRow, EventEnvelope[Event]]]

  private def snapshotsBySlice[Snapshot, Event](
      transformSnapshot: Snapshot => Event): BySliceQuery[SerializedSnapshotRow, EventEnvelope[Event]] = {
    val createEnvelope: (TimestampOffset, SerializedSnapshotRow) => EventEnvelope[Event] =
      (offset, row) => createEnvelopeFromSnapshot(row, offset, transformSnapshot)

    val extractOffset: EventEnvelope[Event] => TimestampOffset = env => env.offset.asInstanceOf[TimestampOffset]

    new BySliceQuery(snapshotDao, createEnvelope, extractOffset, settings, log)(typedSystem.executionContext)
  }

  @InternalApi private[pekko] def pinnedSnapshotBootstrap: PinnedSnapshotBootstrap = {
    checkStartFromSnapshotEnabled("pinnedSnapshotBootstrap")
    require(settings.dialect == Dialect.Postgres, "Pinned snapshot prototype requires PostgreSQL")
    require(settings.snapshotSettings.snapshotPayloadCodec == PayloadCodec.ByteArrayCodec,
      "Pinned snapshot prototype requires a PostgreSQL BYTEA snapshot payload")
    val factoryConfig = config.withFallback(typedSystem.settings.config).getConfig(settings.useConnectionFactory)
    val factory = ConnectionFactoryProvider(typedSystem).connectionFactoryFor(settings.useConnectionFactory, config)
    new PinnedSnapshotBootstrap(settings, snapshotDao, factory,
      ConnectionFactorySettings.closeCallsExceeding(factoryConfig))
  }

  // Construct this source only after the committed bootstrap state permits the journal phase. A pub-sub
  // notification may wake a poll, but never supplies data, acknowledges a snapshot or advances the offset.
  private def pinnedJournalEvents[Event](
      generation: UUID,
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: TimestampOffset): Source[EventEnvelope[Event], NotUsed] = {
    // Wake-ups do not merge PubSub envelopes. There is no skipPubSubTooFarAhead stage to remove progress markers.
    val query = createBySlice(QueryDao.forPinnedSnapshots(settings, config, generation), progressMarker = None)
      .asInstanceOf[BySliceQuery[SerializedJournalRow, EventEnvelope[Event]]]
    if (settings.journalPublishEvents)
      query.liveBySlicesWithWakeups(logPrefix, entityType, minSlice, maxSlice, offset,
        PubSub(typedSystem).queryWakeups(entityType, minSlice, maxSlice))
    else query.liveBySlices(logPrefix, entityType, minSlice, maxSlice, offset)
  }

  @InternalApi private[pekko] def eventsBySlicesStartingFromPinnedSnapshots[Snapshot, Event](
      generation: UUID,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      transformSnapshot: Snapshot => Event): Source[EventEnvelope[Event], NotUsed] = {
    val pinned = pinnedSnapshotBootstrap
    val checkpoint = TimestampOffset.toTimestampOffset(offset)
    Source.lazyFutureSource { () =>
      pinned.state(generation).map { state =>
        require(state.entityType == entityType && state.minSlice == minSlice && state.maxSlice == maxSlice,
          "A pinned snapshot generation cannot be used for another scope")
        require(state.standaloneOwner.isEmpty, "Standalone generations require the transaction-owning driver")
        require(
          !checkpoint.timestamp.isBefore(state.eventStart.timestamp) &&
          (state.complete || checkpoint.timestamp == state.eventStart.timestamp),
          "The saved event checkpoint does not match the pinned snapshot phase")
        val eventOffset =
          if (!state.complete) state.eventStart
          else if (checkpoint.timestamp == state.eventStart.timestamp) {
            // Use the durable base ties even if a source rematerializes after only snapshot commits. The exact
            // Projection adapter may add acknowledged snapshot PIDs at the same timestamp; the pinned sequence filter
            // covers those entries independently and cannot hide an uncovered journal event.
            val seen = state.eventStart.seen.foldLeft(checkpoint.seen) { case (seen, (pid, seq)) =>
              seen.updated(pid, math.max(seq, seen.getOrElse(pid, 0L)))
            }
            checkpoint.copy(seen = seen)
          } else checkpoint
        def eventSource = pinnedJournalEvents[Event](generation, "eventsBySlicesAfterPinnedSnapshots",
          entityType, minSlice, maxSlice, eventOffset)
        if (state.complete) eventSource
        else {
          // Source delivery (including prefetch) does not acknowledge a snapshot. Keep the journal gated until the
          // consumer's transaction has durably acknowledged the entire generation, even if it skipped an envelope.
          val afterAcks = Source
            .tick(Duration.Zero, settings.refreshInterval, ())
            .mapAsync(1)(_ => pinned.state(generation))
            .filter(_.complete)
            .take(1)
            .flatMapConcat(_ => eventSource)
            .mapMaterializedValue(_ => NotUsed)
          pinned.snapshotsAfter(state)
            .map(row => createEnvelopeFromSnapshot(row, state.eventStart, transformSnapshot))
            .concatLazy(afterAcks)
        }
      }
    }.mapMaterializedValue(_ => NotUsed)
  }

  /**
   * Standalone snapshot handling integrated before journal admission. No snapshot envelopes or synthetic snapshot
   * offsets go to the downstream provider. Only an explicitly acknowledged application effect participates in a commit.
   */
  @InternalApi private[pekko] def eventsAfterStandaloneSnapshotBootstrap[Snapshot, Event](
      scope: StandaloneScope,
      offset: Offset,
      retained: Option[RetainedHistory],
      transformSnapshot: Snapshot => Event,
      stepTimeout: FiniteDuration = 20.seconds)(
      snapshotHandler: (SnapshotTransaction, EventEnvelope[Event]) => Future[SnapshotDisposition])
      : Source[EventEnvelope[Event], NotUsed] =
    retained match {
      case None          => Source.failed(new IllegalStateException("No retained journal history contract"))
      case Some(history) =>
        require(stepTimeout > Duration.Zero, "Standalone snapshot step timeout must be positive")
        val pinned = pinnedSnapshotBootstrap
        val supplied = TimestampOffset.toTimestampOffset(offset)
        Source.fromMaterializer { (_, _) =>
          val abort = new StandaloneAbort
          val steps = Source.unfoldAsync(()) { _ =>
            pinned.standaloneStep(scope, supplied, history, abort, stepTimeout) { (tx, row) =>
              snapshotHandler(tx, createEnvelopeFromSnapshot(row, supplied, transformSnapshot))
            }.map(continue => if (continue) Some(() -> ()) else None)
          }
          val journal = Source.lazyFutureSource { () =>
            pinned.verifyStandaloneAdmission(scope, supplied, history).map { admitted =>
              pinnedJournalEvents[Event](scope.generation, "eventsAfterStandaloneSnapshotBootstrap",
                scope.entityType, scope.minSlice, scope.maxSlice, admitted)
            }
          }.mapMaterializedValue(_ => NotUsed)
          steps.mapConcat(_ => List.empty[EventEnvelope[Event]]).concatLazy(journal)
            .watchTermination { (_, stopped) =>
              stopped.onComplete(_ => abort.cancel())
              NotUsed
            }
        }.mapMaterializedValue(_ => NotUsed)
    }

  private def createEnvelopeFromSnapshot[Snapshot, Event](
      row: SerializedSnapshotRow,
      offset: TimestampOffset,
      transformSnapshot: Snapshot => Event): EventEnvelope[Event] = {
    val snapshot = serialization.deserialize(row.snapshot, row.serializerId, row.serializerManifest).get
    val event = transformSnapshot(snapshot.asInstanceOf[Snapshot])
    val metadata =
      row.metadata.map(meta => serialization.deserialize(meta.payload, meta.serializerId, meta.serializerManifest).get)

    new EventEnvelope[Event](
      offset,
      row.persistenceId,
      row.seqNr,
      Option(event),
      row.dbTimestamp.toEpochMilli,
      metadata,
      row.entityType,
      row.slice,
      filtered = false,
      source = EnvelopeOrigin.SourceSnapshot,
      tags = row.tags)
  }

  def extractEntityTypeFromPersistenceId(persistenceId: String): String =
    PersistenceId.extractEntityType(persistenceId)

  override def sliceForPersistenceId(persistenceId: String): Int = {
    persistenceExt.sliceForPersistenceId(persistenceId)
  }

  override def sliceRanges(numberOfRanges: Int): Seq[Range] =
    persistenceExt.sliceRanges(numberOfRanges)

  override def currentEventsBySlices[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Event], NotUsed] = {
    bySlice[Event]
      .currentBySlices("currentEventsBySlices", entityType, minSlice, maxSlice, offset)
  }

  /**
   * Query events for given slices. A slice is deterministically defined based on the persistence id. The purpose is to
   * evenly distribute all persistence ids over the slices.
   *
   * The consumer can keep track of its current position in the event stream by storing the `offset` and restart the
   * query from a given `offset` after a crash/restart.
   *
   * The supported offset is [[org.apache.pekko.persistence.query.TimestampOffset TimestampOffset]] and [[Offset.noOffset]].
   *
   * The timestamp is based on the database `transaction_timestamp()` when the event was stored.
   * `transaction_timestamp()` is the time when the transaction started, not when it was committed. This means that a
   * "later" event may be visible first and when retrieving events after the previously seen timestamp we may miss some
   * events. In distributed SQL databases there can also be clock skews for the database timestamps. For that reason it
   * will perform additional backtracking queries to catch missed events. Events from backtracking will typically be
   * duplicates of previously emitted events. It's the responsibility of the consumer to filter duplicates and make sure
   * that events are processed in exact sequence number order for each persistence id. Such deduplication is provided by
   * the R2DBC Projection.
   *
   * Events emitted by the backtracking don't contain the event payload (`EventBySliceEnvelope.event` is None) and the
   * consumer can load the full `EventBySliceEnvelope` with [[R2dbcReadJournal.loadEnvelope]].
   *
   * The events will be emitted in the timestamp order with the caveat of duplicate events as described above. Events
   * with the same timestamp are ordered by sequence number.
   *
   * The stream is not completed when it reaches the end of the currently stored events, but it continues to push new
   * events when new events are persisted. Corresponding query that is completed when it reaches the end of the
   * currently stored events is provided by [[R2dbcReadJournal.currentEventsBySlices]].
   */
  override def eventsBySlices[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[EventEnvelope[Event], NotUsed] = {
    val dbSource = bySlice[Event].liveBySlices("eventsBySlices", entityType, minSlice, maxSlice, offset)
    if (settings.journalPublishEvents) {
      val pubSubSource = eventsBySlicesPubSubSource[Event](entityType, minSlice, maxSlice)
      mergeDbAndPubSubSources(dbSource, pubSubSource)
    } else
      dbSource
  }

  /**
   * Same as `currentEventsBySlices` but with the purpose to use snapshots as starting points and thereby reducing
   * number of events that have to be loaded. This can be useful if the consumer start from zero without any previously
   * processed offset or if it has been disconnected for a long while and its offset is far behind.
   *
   * First it loads all snapshots with timestamps greater than or equal to the offset timestamp. There is at most one
   * snapshot per persistenceId. The snapshots are transformed to events with the given `transformSnapshot` function.
   *
   * After emitting the snapshot events the ordinary events with sequence numbers after the snapshots are emitted.
   * The events are still read from the given offset, because entities that have no snapshot can have events before
   * the snapshots, but the events before the snapshots are not emitted.
   *
   * To use `currentEventsBySlicesStartingFromSnapshots` you must enable configuration
   * `pekko.persistence.r2dbc.query.start-from-snapshot.enabled` and follow the instructions in the migration guide.
   */
  override def currentEventsBySlicesStartingFromSnapshots[Snapshot, Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      transformSnapshot: Snapshot => Event): Source[EventEnvelope[Event], NotUsed] = {
    checkStartFromSnapshotEnabled("currentEventsBySlicesStartingFromSnapshots")

    val snapshotSource =
      snapshotsBySlice[Snapshot, Event](transformSnapshot)
        .currentBySlices("currentSnapshotsBySlices", entityType, minSlice, maxSlice, offset)

    Source.fromGraph(
      new StartingFromSnapshotStage[Event](
        snapshotSource,
        { snapshotOffsets =>
          log.debug(
            "currentEventsBySlicesStartingFromSnapshots offset [{}] with [{}] snapshots",
            offset,
            snapshotOffsets.size)

          // the events are read from the given offset, see filterEventsBeforeSnapshots
          bySlice[Event].currentBySlices(
            "currentEventsBySlices",
            entityType,
            minSlice,
            maxSlice,
            offset,
            filterEventsBeforeSnapshots[Event](snapshotOffsets, backtrackingEnabled = false))
        }))
  }

  /**
   * Same as `eventsBySlices` but with the purpose to use snapshots as starting points and thereby reducing number of
   * events that have to be loaded. This can be useful if the consumer start from zero without any previously processed
   * offset or if it has been disconnected for a long while and its offset is far behind.
   *
   * First it loads all snapshots with timestamps greater than or equal to the offset timestamp. There is at most one
   * snapshot per persistenceId. The snapshots are transformed to events with the given `transformSnapshot` function.
   *
   * After emitting the snapshot events the ordinary events with sequence numbers after the snapshots are emitted.
   * The events are still read from the given offset, because entities that have no snapshot can have events before
   * the snapshots, but the events before the snapshots are not emitted.
   *
   * To use `eventsBySlicesStartingFromSnapshots` you must enable configuration
   * `pekko.persistence.r2dbc.query.start-from-snapshot.enabled` and follow the instructions in the migration guide.
   */
  override def eventsBySlicesStartingFromSnapshots[Snapshot, Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      transformSnapshot: Snapshot => Event): Source[EventEnvelope[Event], NotUsed] = {
    checkStartFromSnapshotEnabled("eventsBySlicesStartingFromSnapshots")

    val snapshotSource =
      snapshotsBySlice[Snapshot, Event](transformSnapshot)
        .currentBySlices("snapshotsBySlices", entityType, minSlice, maxSlice, offset)

    Source.fromGraph(
      new StartingFromSnapshotStage[Event](
        snapshotSource,
        { snapshotOffsets =>
          log.debug(
            "eventsBySlicesStartingFromSnapshots offset [{}] with [{}] snapshots",
            offset,
            snapshotOffsets.size)

          // the events are read from the given offset, see filterEventsBeforeSnapshots
          val dbSource =
            bySlice[Event].liveBySlices(
              "eventsBySlices",
              entityType,
              minSlice,
              maxSlice,
              offset,
              filterEventsBeforeSnapshots[Event](snapshotOffsets, settings.backtrackingEnabled))

          if (settings.journalPublishEvents) {
            // Note that events via PubSub are not filtered by snapshotOffsets. It's unlikely that
            // those will be earlier than the snapshots and duplicates must be handled downstream in that case.
            // If we would use the filterEventsBeforeSnapshots function for PubSub it would be difficult to
            // know when memory of that Map can be released or the filter function would have to be shared
            // and thread safe, which is not worth it.
            val pubSubSource = eventsBySlicesPubSubSource[Event](entityType, minSlice, maxSlice)
            mergeDbAndPubSubSources(dbSource, pubSubSource)
          } else
            dbSource
        }))
  }

  /**
   * Stateful filter function that decides if an event envelope should be emitted by
   * `eventsBySlicesStartingFromSnapshots` and `currentEventsBySlicesStartingFromSnapshots`.
   *
   * The events are read from the given offset, not from the min timestamp of the snapshots (as in the original Akka
   * implementation). Entities without a snapshot, or with a snapshot that was not found by the snapshot query, can have
   * events before that timestamp and those would otherwise be missed.
   *
   * With backtracking, the entry of a persistence id is kept until the normal queries have read past its snapshot
   * and backtracking has read past it after that. Backtracking that reads past the snapshot before the normal
   * queries doesn't count. That happens in a backtracking round that starts when the query is caught up, which
   * reads up to `backtracking.behind-current-time` and that can be ahead of the `behind-current-time` of the normal
   * queries. Such a round doesn't move the backtracking position past the position of the normal queries, see
   * `BySliceQuery.QueryState.backtrackingRecovery`, so the following rounds read the same events again. Once the
   * normal queries have read past the snapshot, the backtracking queries read the events up to it in timestamp
   * order and keep their position, and don't read them again.
   */
  private def filterEventsBeforeSnapshots[Event](
      snapshotOffsets: Map[String, (Long, Instant)],
      backtrackingEnabled: Boolean): EventEnvelope[Event] => Boolean = {
    var _snapshotOffsets = snapshotOffsets
    // persistence ids for which the normal queries have read past the snapshot
    var passedByQuery = Set.empty[String]
    env => {
      if (_snapshotOffsets.isEmpty)
        true
      else
        _snapshotOffsets.get(env.persistenceId) match {
          case None                     => true
          case Some((snapshotSeqNr, _)) =>
            if (env.sequenceNr >= snapshotSeqNr) {
              // release memory by removing from the _snapshotOffsets Map, but not before both have passed, because
              // the other one would emit the events before the snapshot
              if (env.source == EnvelopeOrigin.SourceQuery) {
                if (backtrackingEnabled) passedByQuery += env.persistenceId
                else _snapshotOffsets -= env.persistenceId
              } else if (env.source == EnvelopeOrigin.SourceBacktracking && passedByQuery.contains(env.persistenceId)) {
                _snapshotOffsets -= env.persistenceId
                passedByQuery -= env.persistenceId
              }
            }

            env.sequenceNr > snapshotSeqNr
        }
    }
  }

  private def checkStartFromSnapshotEnabled(methodName: String): Unit =
    if (!settings.startFromSnapshotEnabled)
      throw new IllegalArgumentException(
        s"To use $methodName you must enable " +
        "configuration `pekko.persistence.r2dbc.query.start-from-snapshot.enabled` and follow the instructions " +
        "in the migration guide for the snapshot table columns.")

  private def eventsBySlicesPubSubSource[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int): Source[EventEnvelope[Event], NotUsed] = {
    val pubSub = PubSub(typedSystem)
    Source
      .actorRef[EventEnvelope[Event]](
        completionMatcher = PartialFunction.empty,
        failureMatcher = PartialFunction.empty,
        bufferSize = settings.bufferSize,
        // dropHead drops the oldest buffered event when full; any dropped pub/sub events are
        // recovered from the database source which is merged below, and deduplication handles
        // any events received via both paths.
        // OverflowStrategy.dropNew is long deprecated and removed in Pekko 2.0.0.
        overflowStrategy = OverflowStrategy.dropHead)
      .mapMaterializedValue { ref =>
        pubSub.eventTopics[Event](entityType, minSlice, maxSlice).foreach { topic =>
          import pekko.actor.typed.scaladsl.adapter._
          topic ! Topic.Subscribe(ref.toTyped[EventEnvelope[Event]])
        }
      }
      .filter { env =>
        val slice = sliceForPersistenceId(env.persistenceId)
        minSlice <= slice && slice <= maxSlice
      }
      .map { env =>
        env.eventOption match {
          case Some(se: SerializedEvent) =>
            val event = deserializeEvent(se)
            if (event eq FilteredPayload)
              new EventEnvelope[Event](
                env.offset,
                env.persistenceId,
                env.sequenceNr,
                None,
                env.timestamp,
                env.eventMetadata,
                env.entityType,
                env.slice,
                filtered = true,
                source = env.source,
                tags = env.tags)
            else
              env.withEvent(event.asInstanceOf[Event])
          case _ => env
        }
      }
      .mapMaterializedValue(_ => NotUsed)
  }

  private def deserializeEvent(se: SerializedEvent): AnyRef =
    serialization.deserialize(se.bytes, se.serializerId, se.serializerManifest).get

  private def mergeDbAndPubSubSources[Event](
      dbSource: Source[EventEnvelope[Event], NotUsed],
      pubSubSource: Source[EventEnvelope[Event], NotUsed]): Source[EventEnvelope[Event], NotUsed] =
    dbSource
      .mergePrioritized(pubSubSource, leftPriority = 1, rightPriority = 10)
      .via(skipPubSubTooFarAhead(settings.backtrackingEnabled,
        settings.backtrackingWindow.toJava))
      .via(deduplicate(settings.deduplicateCapacity))

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] def deduplicate[Event](
      capacity: Int): Flow[EventEnvelope[Event], EventEnvelope[Event], NotUsed] = {
    if (capacity == 0)
      Flow[EventEnvelope[Event]]
    else {
      val evictThreshold = (capacity * 1.1).toInt
      Flow[EventEnvelope[Event]]
        .statefulMapConcat(() => {
          // cache of seen pid/seqNr
          var seen = mutable.LinkedHashSet.empty[(String, Long)]
          env => {
            if (EnvelopeOrigin.fromBacktracking(env)) {
              // don't deduplicate from backtracking
              env :: Nil
            } else {
              val entry = env.persistenceId -> env.sequenceNr
              val result = {
                if (seen.contains(entry)) {
                  Nil
                } else {
                  seen.add(entry)
                  env :: Nil
                }
              }

              if (seen.size >= evictThreshold) {
                // weird that add modifies the instance but drop returns a new instance
                seen = seen.drop(seen.size - capacity)
              }

              result
            }
          }
        })
    }
  }

  /**
   * INTERNAL API
   */
  @InternalApi private[pekko] def skipPubSubTooFarAhead[Event](
      enabled: Boolean,
      maxAheadOfBacktracking: JDuration): Flow[EventEnvelope[Event], EventEnvelope[Event], NotUsed] = {
    if (!enabled)
      Flow[EventEnvelope[Event]]
    else
      Flow[EventEnvelope[Event]]
        .statefulMapConcat(() => {
          // track backtracking offset
          var latestBacktracking = Instant.EPOCH
          env => {
            env.offset match {
              case t: TimestampOffset =>
                if (EnvelopeOrigin.fromBacktracking(env)) {
                  // never move back: a backtracking round can re-read events from before a progress marker
                  if (t.timestamp.isAfter(latestBacktracking)) latestBacktracking = t.timestamp
                  env :: Nil
                } else if (EnvelopeOrigin.fromBacktrackingProgress(env)) {
                  if (t.timestamp.isAfter(latestBacktracking)) latestBacktracking = t.timestamp
                  log.debug(
                    "Backtracking of entity type [{}] from slice [{}] has read all events before [{}].",
                    env.entityType,
                    env.slice: java.lang.Integer,
                    t.timestamp)
                  Nil // not an event, never emitted
                } else if (EnvelopeOrigin.fromPubSub(env) && latestBacktracking == Instant.EPOCH) {
                  log.trace(
                    "Dropping pubsub event for persistenceId [{}] seqNr [{}] because no event from backtracking yet.",
                    env.persistenceId,
                    env.sequenceNr: java.lang.Long)
                  Nil
                } else if (EnvelopeOrigin.fromPubSub(env) &&
                  JDuration
                    .between(latestBacktracking, t.timestamp)
                    .compareTo(maxAheadOfBacktracking) > 0) {
                  // drop from pubsub when too far ahead from backtracking
                  log.debug(
                    "Dropping pubsub event for persistenceId [{}] seqNr [{}] because too far ahead of backtracking.",
                    env.persistenceId,
                    env.sequenceNr: java.lang.Long)
                  Nil
                } else {
                  env :: Nil
                }
              case _ =>
                env :: Nil
            }
          }
        })
  }

  override def currentEventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[ClassicEventEnvelope, NotUsed] =
    internalCurrentEventsByPersistenceId(persistenceId, fromSequenceNr, toSequenceNr)
      .map(deserializeRow)

  override def currentEventsByPersistenceIdTyped[Event](
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[EventEnvelope[Event], NotUsed] =
    internalCurrentEventsByPersistenceId(persistenceId, fromSequenceNr, toSequenceNr)
      .map(deserializeBySliceRow[Event])

  /**
   * INTERNAL API: Used by both journal replay and currentEventsByPersistenceId
   */
  @InternalApi private[r2dbc] def internalCurrentEventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[SerializedJournalRow, NotUsed] = {

    val highestSeqNrFut =
      if (toSequenceNr == Long.MaxValue) queryDao.readHighestSequenceNr(persistenceId, fromSequenceNr)
      else Future.successful(toSequenceNr)

    Source
      .futureSource[SerializedJournalRow, NotUsed] {
        highestSeqNrFut.map { highestSeqNr =>
          queryDao.internalCurrentEventsByPersistenceId(persistenceId, fromSequenceNr, highestSeqNr)
        }
      }
      .mapMaterializedValue(_ => NotUsed)
  }

  // EventTimestampQuery
  override def timestampOf(persistenceId: String, sequenceNr: Long): Future[Option[Instant]] = {
    queryDao.timestampOfEvent(persistenceId, sequenceNr)
  }

  // LoadEventQuery
  override def loadEnvelope[Event](persistenceId: String, sequenceNr: Long): Future[EventEnvelope[Event]] = {
    queryDao
      .loadEvent(persistenceId, sequenceNr)
      .map {
        case Some(row) => deserializeBySliceRow(row)
        case None      =>
          throw new NoSuchElementException(
            s"Event with persistenceId [$persistenceId] and sequenceNr [$sequenceNr] not found.")
      }
  }

  override def eventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[ClassicEventEnvelope, NotUsed] =
    internalEventsByPersistenceId(persistenceId, fromSequenceNr, toSequenceNr)
      .map(deserializeRow)

  override def eventsByPersistenceIdTyped[Event](
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[EventEnvelope[Event], NotUsed] =
    internalEventsByPersistenceId(persistenceId, fromSequenceNr, toSequenceNr)
      .map(deserializeBySliceRow[Event])

  override def currentEventsByPersistenceIdStartingFromSnapshot[Snapshot, Event](
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      transformSnapshot: Snapshot => Event): Source[EventEnvelope[Event], NotUsed] = {
    checkStartFromSnapshotEnabled("currentEventsByPersistenceIdStartingFromSnapshot")
    startingFromSnapshot(persistenceId, fromSequenceNr, toSequenceNr, transformSnapshot,
      internalCurrentEventsByPersistenceId)
  }

  override def eventsByPersistenceIdStartingFromSnapshot[Snapshot, Event](
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      transformSnapshot: Snapshot => Event): Source[EventEnvelope[Event], NotUsed] = {
    checkStartFromSnapshotEnabled("eventsByPersistenceIdStartingFromSnapshot")
    startingFromSnapshot(persistenceId, fromSequenceNr, toSequenceNr, transformSnapshot, internalEventsByPersistenceId)
  }

  /**
   * Emits the latest snapshot, if its sequence number is within `fromSequenceNr` and `toSequenceNr` (inclusive),
   * followed by the events after the snapshot. Otherwise only the events are emitted.
   */
  private def startingFromSnapshot[Snapshot, Event](
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long,
      transformSnapshot: Snapshot => Event,
      events: (String, Long, Long) => Source[SerializedJournalRow, NotUsed]): Source[EventEnvelope[Event], NotUsed] =
    Source
      .futureSource(snapshotDao.load(persistenceId, SnapshotSelectionCriteria.Latest).map {
        case Some(snapshotRow) if fromSequenceNr <= snapshotRow.seqNr && snapshotRow.seqNr <= toSequenceNr =>
          val offset = TimestampOffset(snapshotRow.dbTimestamp, Map(snapshotRow.persistenceId -> snapshotRow.seqNr))
          val snapshotEnv = createEnvelopeFromSnapshot(snapshotRow, offset, transformSnapshot)
          Source
            .single(snapshotEnv)
            .concat(events(persistenceId, snapshotEnv.sequenceNr + 1, toSequenceNr).map(deserializeBySliceRow[Event]))
        case _ =>
          events(persistenceId, fromSequenceNr, toSequenceNr).map(deserializeBySliceRow[Event])
      })
      .mapMaterializedValue(_ => NotUsed)

  private def internalEventsByPersistenceId(
      persistenceId: String,
      fromSequenceNr: Long,
      toSequenceNr: Long): Source[SerializedJournalRow, NotUsed] = {

    log.debug("Starting eventsByPersistenceId query for persistenceId [{}], from [{}].", persistenceId, fromSequenceNr)

    def nextOffset(state: ByPersistenceIdState, row: SerializedJournalRow): ByPersistenceIdState =
      state.copy(rowCount = state.rowCount + 1, latestSeqNr = row.seqNr)

    def delayNextQuery(state: ByPersistenceIdState): Option[FiniteDuration] = {
      val delay = ContinuousQuery.adjustNextDelay(
        state.rowCount,
        settings.bufferSize,
        settings.refreshInterval)

      delay.foreach { d =>
        log.debug(
          "eventsByPersistenceId query [{}] for persistenceId [{}] delay next [{}] ms.",
          state.queryCount: java.lang.Integer,
          persistenceId,
          d.toMillis: java.lang.Long)
      }

      delay
    }

    def nextQuery(
        state: ByPersistenceIdState): (ByPersistenceIdState, Option[Source[SerializedJournalRow, NotUsed]]) = {
      if (state.latestSeqNr >= toSequenceNr) {
        log.debug(
          "eventsByPersistenceId query [{}] for persistenceId [{}] completed. Found [{}] rows in previous query.",
          state.queryCount: java.lang.Integer,
          persistenceId,
          state.rowCount: java.lang.Integer)
        state -> None
      } else {
        val newState = state.copy(rowCount = 0, queryCount = state.queryCount + 1)

        log.debug(
          "eventsByPersistenceId query [{}] for persistenceId [{}], from [{}]. Found [{}] rows in previous query.",
          newState.queryCount: java.lang.Integer,
          persistenceId,
          state.rowCount: java.lang.Integer)

        newState ->
        Some(
          queryDao
            .eventsByPersistenceId(persistenceId, state.latestSeqNr + 1, toSequenceNr))
      }
    }

    ContinuousQuery[ByPersistenceIdState, SerializedJournalRow](
      initialState = ByPersistenceIdState(0, 0, latestSeqNr = fromSequenceNr - 1),
      updateState = nextOffset,
      delayNextQuery = delayNextQuery,
      nextQuery = nextQuery)
  }

  private def deserializeBySliceRow[Event](row: SerializedJournalRow): EventEnvelope[Event] = {
    val event = deserializePayload[Event](row)
    val offset = TimestampOffset(row.dbTimestamp, row.readDbTimestamp, Map(row.persistenceId -> row.seqNr))
    val metadata = row.metadata.map(meta => serialization.deserialize(meta.payload, meta.serId, meta.serManifest).get)
    val source = if (event.isDefined) EnvelopeOrigin.SourceQuery else EnvelopeOrigin.SourceBacktracking
    val filtered = isFiltered(row)

    new EventEnvelope(
      offset,
      row.persistenceId,
      row.seqNr,
      if (filtered) None else event,
      row.dbTimestamp.toEpochMilli,
      metadata,
      row.entityType,
      row.slice,
      filtered,
      source,
      tags = row.tags)
  }

  private def deserializeRow(row: SerializedJournalRow): ClassicEventEnvelope = {
    val event = deserializePayload[Any](row)
    // note that it's not possible to filter out FilteredPayload here
    if (event.isEmpty)
      throw new IllegalStateException("Expected event payload to be loaded.")
    val offset = TimestampOffset(row.dbTimestamp, row.readDbTimestamp, Map(row.persistenceId -> row.seqNr))
    val envelope = ClassicEventEnvelope(offset, row.persistenceId, row.seqNr, event.get, row.dbTimestamp.toEpochMilli)
    row.metadata match {
      case None       => envelope
      case Some(meta) =>
        envelope.withMetadata(serialization.deserialize(meta.payload, meta.serId, meta.serManifest).get)
    }
  }

  override def currentPersistenceIds(afterId: Option[String], limit: Long): Source[String, NotUsed] =
    queryDao.persistenceIds(afterId, limit)

  /**
   * Get the current persistence ids.
   *
   * Note: to reuse existing index, the actual query filters entity types based on persistence_id column and sql LIKE
   * operator. Hence the persistenceId must start with an entity type followed by default separator ("|") from
   * [[org.apache.pekko.persistence.typed.PersistenceId PersistenceId]]. Percent and underscore in the
   * entity type name are interpreted literally.
   *
   * @param entityType
   *   The entity type name.
   * @param afterId
   *   The ID to start returning results from, or [[None]] to return all ids. This should be an id returned from a
   *   previous invocation of this command. Callers should not assume that ids are returned in sorted order.
   * @param limit
   *   The maximum results to return. Use Long.MaxValue to return all results. Must be greater than zero.
   * @return
   *   A source containing all the persistence ids, limited as specified.
   */
  def currentPersistenceIds(entityType: String, afterId: Option[String], limit: Long): Source[String, NotUsed] =
    queryDao.persistenceIds(entityType, afterId, limit)

  override def currentPersistenceIds(): Source[String, NotUsed] = {
    import settings.persistenceIdsBufferSize
    def updateState(state: PersistenceIdsQueryState, pid: String): PersistenceIdsQueryState =
      state.copy(rowCount = state.rowCount + 1, latestPid = pid)

    def nextQuery(state: PersistenceIdsQueryState): (PersistenceIdsQueryState, Option[Source[String, NotUsed]]) = {
      if (state.queryCount == 0L || state.rowCount >= persistenceIdsBufferSize) {
        val newState = state.copy(rowCount = 0, queryCount = state.queryCount + 1)

        if (state.queryCount != 0 && log.isDebugEnabled())
          log.debug(
            "persistenceIds query [{}] after [{}]. Found [{}] rows in previous query.",
            state.queryCount: java.lang.Integer,
            state.latestPid,
            state.rowCount: java.lang.Integer)

        newState -> Some(
          queryDao
            .persistenceIds(if (state.latestPid == "") None else Some(state.latestPid), persistenceIdsBufferSize))
      } else {
        if (log.isDebugEnabled)
          log.debug(
            "persistenceIds query [{}] completed. Found [{}] rows in previous query.",
            state.queryCount,
            state.rowCount)

        state -> None
      }
    }

    ContinuousQuery[PersistenceIdsQueryState, String](
      initialState = PersistenceIdsQueryState(0, 0, ""),
      updateState = updateState,
      delayNextQuery = _ => None,
      nextQuery = state => nextQuery(state))
      .mapMaterializedValue(_ => NotUsed)
  }
}

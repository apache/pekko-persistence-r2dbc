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
import java.time.{ Duration => JDuration }

import scala.annotation.tailrec
import scala.collection.immutable
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration.Duration
import scala.concurrent.duration.DurationInt
import scala.concurrent.duration.FiniteDuration
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets.Bucket
import pekko.persistence.r2dbc.internal.InstantFactory
import pekko.stream.scaladsl.Flow
import pekko.stream.scaladsl.Source

import org.slf4j.Logger

/**
 * INTERNAL API
 */
@InternalApi private[r2dbc] object BySliceQuery {
  val EmptyDbTimestamp: Instant = Instant.EPOCH

  object QueryState {
    val empty: QueryState =
      QueryState(TimestampOffset.Zero, 0, 0, 0, 0, backtrackingCount = 0, TimestampOffset.Zero, 0, 0, Buckets.empty)
  }

  final case class QueryState(
      latest: TimestampOffset,
      rowCount: Int,
      rowCountSinceBacktracking: Long,
      queryCount: Long,
      idleCount: Long,
      backtrackingCount: Int,
      latestBacktracking: TimestampOffset,
      latestBacktrackingSeenCount: Int,
      backtrackingExpectFiltered: Int,
      buckets: Buckets,
      // true if the latest query was not cut short by the bucket counts: it had no upper bound other than the
      // behind-current-time of the database query, or it was a query of a caught-up backtracking round that had the
      // cutoff of the round as upper bound
      latestQueryUnbounded: Boolean = false,
      // Defined in a backtracking round that started when the query was caught up. It is a database time minus
      // backtracking.behind-current-time, read once when the round starts. All queries of the round have it as
      // upper bound, instead of stopping at `latest` and instead of the behind-current-time condition that each
      // database query would evaluate with its own clock. When the round completes with a query that had this upper
      // bound, all events up to it have been read by backtracking.
      backtrackingCutoff: Option[Instant] = None,
      // Defined in such a round once it has read a row after `latest`: the backtracking position, and its seen
      // count, from before that row. `latestBacktracking` is then only the position of the queries of the round,
      // and this is restored when the round completes. The following rounds start from there, as if the round had
      // stopped at `latest`, because an event with an earlier timestamp than the rows after `latest` can become
      // visible later, when its transaction is committed late.
      backtrackingRecovery: Option[(TimestampOffset, Int)] = None) {

    def backtracking: Boolean = backtrackingCount > 0

    def currentOffset: TimestampOffset =
      if (backtracking) latestBacktracking
      else latest

    def nextQueryFromTimestamp: Instant =
      if (backtracking) latestBacktracking.timestamp
      else latest.timestamp

    def nextQueryToTimestamp(atLeastNumberOfEvents: Int): Option[Instant] = {
      // a backtracking query always has an upper bound
      def backtrackingToTimestamp: Instant = backtrackingCutoff.getOrElse(latest.timestamp)
      buckets.findTimeForLimit(nextQueryFromTimestamp, atLeastNumberOfEvents) match {
        case Some(t) =>
          if (backtracking && t.isAfter(backtrackingToTimestamp)) Some(backtrackingToTimestamp)
          else Some(t)
        case None =>
          if (backtracking) Some(backtrackingToTimestamp)
          else None
      }
    }
  }

  object Buckets {
    type EpochSeconds = Long
    type Count = Long

    val empty = new Buckets(immutable.SortedMap.empty)
    // Note that 10 seconds is also defined in the aggregation sql in the dao, so be cautious if you change this.
    val BucketDurationSeconds = 10
    val Limit = 10000

    final case class Bucket(startTime: EpochSeconds, count: Count)
  }

  /**
   * Count of events or state changes per 10 seconds time bucket is retrieved from database (infrequently) with an
   * aggregation query. This is used for estimating an upper bound of `db_timestamp < ?` in the `eventsBySlices` and
   * `changesBySlices` database queries. It is important to reduce the result set in this way because the `LIMIT` is
   * used after sorting the rows. See issue #/178 for more background info..
   *
   * @param countByBucket
   *   Key is the epoch seconds for the start of the bucket. Value is the number of entries in the bucket.
   */
  class Buckets(countByBucket: immutable.SortedMap[Buckets.EpochSeconds, Buckets.Count]) {
    import Buckets.Bucket
    import Buckets.BucketDurationSeconds
    import Buckets.Count
    import Buckets.EpochSeconds

    val createdAt: Instant = InstantFactory.now()

    def findTimeForLimit(from: Instant, atLeastCounts: Int): Option[Instant] = {
      val fromEpochSeconds = from.toEpochMilli / 1000
      val iter = countByBucket.iterator.dropWhile { case (key, _) => fromEpochSeconds >= key }

      @tailrec def sumUntilFilled(key: EpochSeconds, sum: Count): (EpochSeconds, Count) = {
        if (iter.isEmpty || sum >= atLeastCounts)
          key -> sum
        else {
          val (nextKey, count) = iter.next()
          sumUntilFilled(nextKey, sum + count)
        }
      }

      val (key, sum) = sumUntilFilled(fromEpochSeconds, 0)
      if (sum >= atLeastCounts)
        Some(Instant.ofEpochSecond(key + BucketDurationSeconds))
      else
        None
    }

    // Key is the epoch seconds for the start of the bucket.
    // Value is the number of entries in the bucket.
    def add(bucketCounts: Seq[Bucket]): Buckets =
      new Buckets(countByBucket ++ bucketCounts.iterator.map { case Bucket(startTime, count) => startTime -> count })

    def clearUntil(time: Instant): Buckets = {
      val epochSeconds = time.minusSeconds(BucketDurationSeconds).toEpochMilli / 1000
      val newCountByBucket = countByBucket.dropWhile { case (key, _) => epochSeconds >= key }
      if (newCountByBucket.size == countByBucket.size)
        this
      else if (newCountByBucket.isEmpty)
        new Buckets(immutable.SortedMap(countByBucket.last)) // keep last
      else
        new Buckets(newCountByBucket)
    }

    def isEmpty: Boolean = countByBucket.isEmpty

    def size: Int = countByBucket.size

    override def toString: String = {
      s"Buckets(${countByBucket.mkString(", ")})"
    }
  }

  trait SerializedRow {
    def persistenceId: String
    def seqNr: Long
    def dbTimestamp: Instant
    def readDbTimestamp: Instant
    def source: String
  }

  /**
   * Creates and recognizes the envelope that `liveBySlices` emits when a backtracking round has completed while the
   * query was caught up. Its timestamp is the upper bound that all database queries of that round had, so all events
   * up to it have been read by backtracking, and a consumer can use it to track backtracking progress during idle
   * periods. The envelope is not an event and must
   * be removed from the stream before it reaches the consumer of the query.
   *
   * @param create
   *   creates the marker envelope from entity type, min slice and the progress timestamp
   * @param isMarker
   *   recognizes the marker envelope
   * @param behindCurrentTimeClock
   *   reads the clock that the database evaluates the `behindCurrentTime` condition of `Dao.rowsBySlices` with. That
   *   is not `Dao.currentDbTimestamp` for all dialects. It is read once per round, and the queries of the round are
   *   bound to that reading, because database connections may have different clocks.
   */
  final case class ProgressMarker[Envelope](
      create: (String, Int, Instant) => Envelope,
      isMarker: Envelope => Boolean,
      behindCurrentTimeClock: () => Future[Instant])

  trait Dao[SerializedRow] {
    def currentDbTimestamp(): Future[Instant]

    def rowsBySlices(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        fromTimestamp: Instant,
        toTimestamp: Option[Instant],
        behindCurrentTime: FiniteDuration,
        backtracking: Boolean): Source[SerializedRow, NotUsed]

    /**
     * For Durable State we always refresh the bucket counts at the interval. For Event Sourced we know that they don't
     * change because events are append only.
     */
    def countBucketsMayChange: Boolean

    // A scoped DAO can require a fresh bounded estimate: omitted keys in its result must not retain stale counts.
    def replaceBucketEstimatesOnRefresh: Boolean = false

    def countBuckets(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        fromTimestamp: Instant,
        limit: Int): Future[Seq[Bucket]]

  }
}

/**
 * INTERNAL API
 */
@InternalApi private[r2dbc] class BySliceQuery[Row <: BySliceQuery.SerializedRow, Envelope](
    dao: BySliceQuery.Dao[Row],
    createEnvelope: (TimestampOffset, Row) => Envelope,
    extractOffset: Envelope => TimestampOffset,
    settings: SettingsTypes.BySliceQueryAllSettings,
    log: Logger,
    progressMarker: Option[BySliceQuery.ProgressMarker[Envelope]] = None)(implicit val ec: ExecutionContext) {
  import BySliceQuery._
  import TimestampOffset.toTimestampOffset

  private val backtrackingWindow = settings.backtrackingWindow.toJava
  private val halfBacktrackingWindow = backtrackingWindow.dividedBy(2)
  private val firstBacktrackingQueryWindow =
    backtrackingWindow.plus(settings.backtrackingBehindCurrentTime.toJava)
  private val eventBucketCountInterval = JDuration.ofSeconds(60)
  private val isProgressMarker: Envelope => Boolean =
    progressMarker.map(_.isMarker).getOrElse((_: Envelope) => false)

  def currentBySlices(
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      filterEventsBeforeSnapshots: Envelope => Boolean = (_: Envelope) => true): Source[Envelope, NotUsed] = {
    val initialOffset = toTimestampOffset(offset)

    def nextOffset(state: QueryState, envelope: Envelope): QueryState =
      state.copy(latest = extractOffset(envelope), rowCount = state.rowCount + 1)

    def nextQuery(state: QueryState, endTimestamp: Instant): (QueryState, Option[Source[Envelope, NotUsed]]) = {
      // Note that we can't know how many events with the same timestamp that are filtered out
      // so continue until rowCount is 0. That means an extra query at the end to make sure there are no
      // more to fetch.
      if (state.queryCount == 0L || state.rowCount > 0) {
        val newState = state.copy(rowCount = 0, queryCount = state.queryCount + 1)

        val toTimestamp = newState.nextQueryToTimestamp(settings.bufferSize) match {
          case Some(t) =>
            if (t.isBefore(endTimestamp)) t else endTimestamp
          case None =>
            endTimestamp
        }

        if (state.queryCount != 0 && log.isDebugEnabled())
          log.debug(
            "{} next query [{}] from slices [{} - {}], between time [{} - {}]. Found [{}] rows in previous query.",
            logPrefix,
            state.queryCount: java.lang.Long,
            minSlice: java.lang.Integer,
            maxSlice: java.lang.Integer,
            state.latest.timestamp,
            toTimestamp,
            state.rowCount: java.lang.Integer)

        newState -> Some(
          dao
            .rowsBySlices(
              entityType,
              minSlice,
              maxSlice,
              state.latest.timestamp,
              toTimestamp = Some(toTimestamp),
              behindCurrentTime = Duration.Zero,
              backtracking = false)
            .via(deserializeAndAddOffset(state.latest)))
      } else {
        if (log.isDebugEnabled)
          log.debug(
            "{} query [{}] from slices [{} - {}] completed. Found [{}] rows in previous query.",
            logPrefix,
            state.queryCount: java.lang.Long,
            minSlice: java.lang.Integer,
            maxSlice: java.lang.Integer,
            state.rowCount: java.lang.Integer)

        state -> None
      }
    }

    Source
      .futureSource[Envelope, NotUsed] {
        dao.currentDbTimestamp().map { currentDbTime =>
          if (log.isDebugEnabled())
            log.debug(
              "{} query slices [{} - {}], from time [{}] until now [{}].",
              logPrefix,
              minSlice: java.lang.Integer,
              maxSlice: java.lang.Integer,
              initialOffset.timestamp,
              currentDbTime)

          // filter after ContinuousQuery so that the filtered envelopes still update the query state,
          // otherwise a page of only filtered rows would look empty
          ContinuousQuery[QueryState, Envelope](
            initialState = QueryState.empty.copy(latest = initialOffset),
            updateState = nextOffset,
            delayNextQuery = _ => None,
            nextQuery = state => nextQuery(state, currentDbTime),
            beforeQuery = beforeQuery(logPrefix, entityType, minSlice, maxSlice, _))
            .filter(filterEventsBeforeSnapshots)
        }
      }
      .mapMaterializedValue(_ => NotUsed)
  }

  def liveBySlices(
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      filterEventsBeforeSnapshots: Envelope => Boolean = (_: Envelope) => true): Source[Envelope, NotUsed] =
    liveBySlices(logPrefix, entityType, minSlice, maxSlice, offset, filterEventsBeforeSnapshots, None)

  def liveBySlicesWithWakeups(
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      wakeupSource: Source[Unit, NotUsed],
      filterEventsBeforeSnapshots: Envelope => Boolean = (_: Envelope) => true): Source[Envelope, NotUsed] =
    liveBySlices(
      logPrefix, entityType, minSlice, maxSlice, offset, filterEventsBeforeSnapshots, Some(wakeupSource))

  private def liveBySlices(
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset,
      filterEventsBeforeSnapshots: Envelope => Boolean,
      wakeupSource: Option[Source[Unit, NotUsed]]): Source[Envelope, NotUsed] = {
    val initialOffset = toTimestampOffset(offset)

    if (log.isDebugEnabled())
      log.debug(
        "Starting {} query from slices [{} - {}], from time [{}].",
        logPrefix,
        minSlice: java.lang.Integer,
        maxSlice: java.lang.Integer,
        initialOffset.timestamp)

    // the progress marker is not a row, so it doesn't change the query position
    def nextOffset(state: QueryState, envelope: Envelope): QueryState =
      if (isProgressMarker(envelope)) state else nextOffsetFromRow(state, envelope)

    def nextOffsetFromRow(state: QueryState, envelope: Envelope): QueryState = {
      val offset = extractOffset(envelope)
      if (state.backtracking) {
        if (offset.timestamp.isBefore(state.latestBacktracking.timestamp))
          throw new IllegalArgumentException(
            s"Unexpected offset [$offset] before latestBacktracking [${state.latestBacktracking}].")

        val newSeenCount =
          if (offset.timestamp == state.latestBacktracking.timestamp) state.latestBacktrackingSeenCount + 1 else 1

        // Only a caught-up round reads rows after `latest`. The rows are in timestamp order, so the position before
        // the first of them is the one that a round that stops at `latest` would have ended with.
        val recovery =
          if (state.backtrackingRecovery.isEmpty && offset.timestamp.isAfter(state.latest.timestamp))
            Some((state.latestBacktracking, state.latestBacktrackingSeenCount))
          else
            state.backtrackingRecovery

        state.copy(
          latestBacktracking = offset,
          latestBacktrackingSeenCount = newSeenCount,
          rowCount = state.rowCount + 1,
          backtrackingRecovery = recovery)
      } else {
        if (offset.timestamp.isBefore(state.latest.timestamp))
          throw new IllegalArgumentException(s"Unexpected offset [$offset] before latest [${state.latest}].")

        if (log.isDebugEnabled()) {
          if (state.latestBacktracking.seen.nonEmpty &&
            offset.timestamp.isAfter(state.latestBacktracking.timestamp.plus(firstBacktrackingQueryWindow)))
            log.debug(
              "{} next offset is outside the backtracking window, latestBacktracking: [{}], offset: [{}]",
              logPrefix,
              state.latestBacktracking,
              offset)
        }

        state.copy(latest = offset, rowCount = state.rowCount + 1)
      }
    }

    def delayNextQuery(state: QueryState): Option[FiniteDuration] = {
      if (switchFromBacktracking(state)) {
        // switch from from backtracking immediately
        None
      } else {
        val delay = ContinuousQuery.adjustNextDelay(
          state.rowCount,
          settings.bufferSize,
          settings.refreshInterval)

        if (log.isDebugEnabled)
          delay.foreach { d =>
            log.debug(
              "{} query [{}] from slices [{} - {}] delay next [{}] ms.",
              logPrefix,
              state.queryCount: java.lang.Long,
              minSlice: java.lang.Integer,
              maxSlice: java.lang.Integer,
              d.toMillis: java.lang.Long)
          }

        delay
      }
    }

    def switchFromBacktracking(state: QueryState): Boolean = {
      state.backtracking && state.rowCount < settings.bufferSize - state.backtrackingExpectFiltered
    }

    def idleCountAfter(state: QueryState, supplemental: Boolean): Long =
      if (state.rowCount != 0) 0
      else if (supplemental) state.idleCount
      else state.idleCount + 1

    def switchToBacktracking(state: QueryState, newIdleCount: Long): Boolean =
      settings.backtrackingEnabled && !state.backtracking && state.latest != TimestampOffset.Zero &&
      (newIdleCount >= 5 ||
      state.rowCountSinceBacktracking + state.rowCount >= settings.bufferSize * 3 ||
      JDuration
        .between(state.latestBacktracking.timestamp, state.latest.timestamp)
        .compareTo(halfBacktrackingWindow) > 0)

    // The query is caught up when the latest normal query found nothing and had no upper bound. The backtracking
    // round that starts then can read further than `latest`, up to the cutoff of the round, without reading a
    // backlog that the normal query hasn't emitted yet. When the round completes with a query that had the cutoff
    // as upper bound, backtracking has read all events up to the cutoff, and that is reported with a progress
    // marker. The range after `latest` is not left to the normal query because the normal query only stays
    // behind-current-time behind, and might not see events from transactions that are committed late.
    def startsCaughtUpBacktrackingRound(state: QueryState): Boolean =
      progressMarker.isDefined && !state.backtracking && state.rowCount == 0 && state.latestQueryUnbounded &&
      switchToBacktracking(state, idleCountAfter(state, supplemental = false))

    // The cutoff of the round is read once, before the round starts, from the clock that the database evaluates the
    // behindCurrentTime condition of the backtracking queries with. It is the upper bound of all queries of the
    // round, see nextQuery. The round doesn't depend on the clocks of the connections that its queries run on, which
    // may be behind the clock that was read here, and it also has an upper bound when
    // backtracking.behind-current-time is zero.
    def beforeLiveQuery(state: QueryState): Option[Future[QueryState]] = {
      val bucketsUpdate = beforeQuery(logPrefix, entityType, minSlice, maxSlice, state)
      progressMarker match {
        case Some(marker) if startsCaughtUpBacktrackingRound(state) =>
          val stateFuture = bucketsUpdate.getOrElse(Future.successful(state))
          Some(stateFuture.flatMap { s =>
            marker.behindCurrentTimeClock().map { dbTime =>
              s.copy(backtrackingCutoff = Some(dbTime.minus(settings.backtrackingBehindCurrentTime.toJava)))
            }
          })
        case _ =>
          bucketsUpdate
      }
    }

    def nextQuery(state: QueryState, supplemental: Boolean): (QueryState, Option[Source[Envelope, NotUsed]]) = {
      val newIdleCount = idleCountAfter(state, supplemental)
      val toBacktracking = switchToBacktracking(state, newIdleCount)
      val fromBacktracking = !toBacktracking && switchFromBacktracking(state)
      val progress: Option[Envelope] =
        (progressMarker, state.backtrackingCutoff) match {
          // not when the last query of the round had a lower upper bound from the bucket counts, because then the
          // round hasn't read up to the cutoff
          case (Some(marker), Some(cutoff)) if fromBacktracking && state.latestQueryUnbounded =>
            Some(marker.create(entityType, minSlice, cutoff))
          case _ => None
        }
      val newState =
        if (toBacktracking) {
          // FIXME config for newIdleCount >= 5 and maybe something like `newIdleCount % 5 == 0`

          // Note that when starting the query with offset = NoOffset it will switch to backtracking immediately after
          // the first normal query because between(latestBacktracking.timestamp, latest.timestamp) > halfBacktrackingWindow

          // switching to backtracking
          val fromOffset =
            if (state.latestBacktracking == TimestampOffset.Zero)
              TimestampOffset.Zero.copy(timestamp = state.latest.timestamp.minus(firstBacktrackingQueryWindow))
            else
              state.latestBacktracking

          state.copy(
            rowCount = 0,
            rowCountSinceBacktracking = 0,
            queryCount = state.queryCount + 1,
            idleCount = newIdleCount,
            backtrackingCount = 1,
            latestBacktracking = fromOffset,
            backtrackingExpectFiltered = state.latestBacktrackingSeenCount,
            // only kept when beforeLiveQuery has set it for this round
            backtrackingCutoff = if (startsCaughtUpBacktrackingRound(state)) state.backtrackingCutoff else None)
        } else if (fromBacktracking) {
          // switch from backtracking
          // The rows after `latest` that a caught-up round has read don't move the backtracking position, see
          // QueryState.backtrackingRecovery. They are read again by the following rounds, until the normal query
          // has read them.
          val (latestBacktracking, latestBacktrackingSeenCount) =
            state.backtrackingRecovery.getOrElse((state.latestBacktracking, state.latestBacktrackingSeenCount))
          state.copy(
            latestBacktracking = latestBacktracking,
            latestBacktrackingSeenCount = latestBacktrackingSeenCount,
            backtrackingRecovery = None,
            rowCount = 0,
            rowCountSinceBacktracking = 0,
            queryCount = state.queryCount + 1,
            idleCount = newIdleCount,
            backtrackingCount = 0,
            backtrackingCutoff = None)
        } else {
          // continue
          val newBacktrackingCount = if (state.backtracking) state.backtrackingCount + 1 else 0
          state.copy(
            rowCount = 0,
            rowCountSinceBacktracking = state.rowCountSinceBacktracking + state.rowCount,
            queryCount = state.queryCount + 1,
            idleCount = newIdleCount,
            backtrackingCount = newBacktrackingCount,
            backtrackingExpectFiltered = state.latestBacktrackingSeenCount)
        }

      val behindCurrentTime =
        if (!newState.backtracking) settings.behindCurrentTime
        // the cutoff already is behind the current time, and it is the same for all queries of the round
        else if (newState.backtrackingCutoff.isDefined) Duration.Zero
        else settings.backtrackingBehindCurrentTime

      val fromTimestamp = newState.nextQueryFromTimestamp
      val toTimestamp = newState.nextQueryToTimestamp(settings.bufferSize)

      if (log.isDebugEnabled()) {
        val backtrackingInfo =
          if (newState.backtracking && !state.backtracking)
            s" switching to backtracking mode, [${state.rowCountSinceBacktracking + state.rowCount}] events behind,"
          else if (!newState.backtracking && state.backtracking)
            " switching from backtracking mode,"
          else if (newState.backtracking && state.backtracking)
            " in backtracking mode,"
          else
            ""
        log.debug(
          "{} next query [{}]{} from slices [{} - {}], between time [{} - {}]. {}",
          logPrefix,
          newState.queryCount: java.lang.Long,
          backtrackingInfo,
          minSlice: java.lang.Integer,
          maxSlice: java.lang.Integer,
          fromTimestamp,
          toTimestamp.getOrElse(None),
          if (newIdleCount >= 3) s"Idle in [$newIdleCount] queries."
          else if (state.backtracking) s"Found [${state.rowCount}] rows in previous backtracking query."
          else s"Found [${state.rowCount}] rows in previous query.")
      }

      val rows = dao
        .rowsBySlices(
          entityType,
          minSlice,
          maxSlice,
          fromTimestamp,
          toTimestamp,
          behindCurrentTime,
          backtracking = newState.backtracking)
        .via(deserializeAndAddOffset(newState.currentOffset))

      newState.copy(latestQueryUnbounded = toTimestamp.isEmpty || toTimestamp == newState.backtrackingCutoff) ->
      Some(progress match {
        case Some(marker) => Source.single(marker).concat(rows)
        case None         => rows
      })
    }

    // filter after ContinuousQuery so that the filtered envelopes still update the query state,
    // otherwise a page of only filtered rows would never move the offset forward
    val initialState = QueryState.empty.copy(latest = initialOffset)
    val ordinary: QueryState => (QueryState, Option[Source[Envelope, NotUsed]]) = nextQuery(_, supplemental = false)
    val query = wakeupSource match {
      case Some(signals)
          if settings.behindCurrentTime < settings.refreshInterval &&
          100.millis < settings.refreshInterval =>
        // Give the newest committed event time to enter the normal database visibility window. All SQL cut-offs
        // remain unchanged, and the regular poll still runs if this earlier query does not see the row.
        val wakeDelay = if (settings.behindCurrentTime > 100.millis) settings.behindCurrentTime else 100.millis
        val wakeups = ContinuousQuery.Wakeups[QueryState, Envelope](
          signals, wakeDelay, settings.refreshInterval,
          state => !state.backtracking && !switchToBacktracking(state, idleCountAfter(state, supplemental = false)),
          nextQuery(_, supplemental = true))
        ContinuousQuery.withWakeups[QueryState, Envelope](initialState, nextOffset, delayNextQuery, ordinary,
          beforeLiveQuery,
          wakeups)
      case _ =>
        ContinuousQuery[QueryState, Envelope](initialState, nextOffset, delayNextQuery, ordinary, beforeLiveQuery)
    }
    query.filter(env => isProgressMarker(env) || filterEventsBeforeSnapshots(env))
  }

  private def beforeQuery(
      logPrefix: String,
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      state: QueryState): Option[Future[QueryState]] = {
    // Don't run this too frequently
    if ((state.buckets.isEmpty ||
      JDuration
        .between(state.buckets.createdAt, InstantFactory.now())
        .compareTo(eventBucketCountInterval) > 0) &&
      // For Durable State we always refresh the bucket counts at the interval. For Event Sourced we know
      // that they don't change because events are append only.
      (dao.countBucketsMayChange ||
      state.buckets
        .findTimeForLimit(state.latest.timestamp, settings.bufferSize)
        .isEmpty)) {

      val fromTimestamp =
        if (state.latestBacktracking.timestamp == Instant.EPOCH && state.latest.timestamp == Instant.EPOCH)
          Instant.EPOCH
        else if (state.latestBacktracking.timestamp == Instant.EPOCH)
          state.latest.timestamp.minus(firstBacktrackingQueryWindow)
        else
          state.latestBacktracking.timestamp

      val futureState =
        dao.countBuckets(entityType, minSlice, maxSlice, fromTimestamp, Buckets.Limit).map { counts =>
          val newBuckets =
            if (dao.replaceBucketEstimatesOnRefresh) Buckets.empty.add(counts)
            else state.buckets.clearUntil(fromTimestamp).add(counts)
          val newState = state.copy(buckets = newBuckets)
          if (log.isDebugEnabled) {
            val sum = counts.iterator.map { case Bucket(_, count) => count }.sum
            log.debug(
              "{} retrieved [{}] event count buckets, with a total of [{}], from slices [{} - {}], from time [{}]",
              logPrefix,
              counts.size: java.lang.Integer,
              sum: java.lang.Long,
              minSlice: java.lang.Integer,
              maxSlice: java.lang.Integer,
              fromTimestamp)
          }
          newState
        }
      Some(futureState)
    } else {
      // already enough buckets or retrieved recently
      None
    }
  }

  // TODO Unit test in isolation
  private def deserializeAndAddOffset(timestampOffset: TimestampOffset): Flow[Row, Envelope, NotUsed] = {
    Flow[Row].statefulMapConcat { () =>
      var currentTimestamp = timestampOffset.timestamp
      var currentSequenceNrs: Map[String, Long] = timestampOffset.seen
      row => {
        if (row.dbTimestamp == currentTimestamp) {
          // has this already been seen?
          if (currentSequenceNrs.get(row.persistenceId).exists(_ >= row.seqNr)) {
            if (currentSequenceNrs.size >= settings.bufferSize) {
              throw new IllegalStateException(
                s"Too many events stored with the same timestamp [$currentTimestamp], buffer size [${settings.bufferSize}]")
            }
            log.trace(
              "filtering [{}] [{}] as db timestamp is the same as last offset and is in seen [{}]",
              row.persistenceId,
              row.seqNr: java.lang.Long,
              currentSequenceNrs)
            Nil
          } else {
            currentSequenceNrs = currentSequenceNrs.updated(row.persistenceId, row.seqNr)
            val offset =
              TimestampOffset(row.dbTimestamp, row.readDbTimestamp, currentSequenceNrs)
            createEnvelope(offset, row) :: Nil
          }
        } else {
          // ne timestamp, reset currentSequenceNrs
          currentTimestamp = row.dbTimestamp
          currentSequenceNrs = Map(row.persistenceId -> row.seqNr)
          val offset = TimestampOffset(row.dbTimestamp, row.readDbTimestamp, currentSequenceNrs)
          createEnvelope(offset, row) :: Nil
        }
      }
    }
  }
}

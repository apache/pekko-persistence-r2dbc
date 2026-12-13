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

package org.apache.pekko.persistence.r2dbc.internal

import java.time.Instant
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

import scala.collection.immutable
import scala.concurrent.Future
import scala.concurrent.duration._
import scala.jdk.CollectionConverters._
import scala.jdk.DurationConverters._

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.persistence.query.NoOffset
import pekko.persistence.query.Offset
import pekko.persistence.query.TimestampOffset
import pekko.persistence.r2dbc.QuerySettings
import pekko.persistence.r2dbc.internal.BySliceQuery.Buckets.Bucket
import pekko.stream.KillSwitches
import pekko.stream.scaladsl.Keep
import pekko.stream.scaladsl.Sink
import pekko.stream.scaladsl.Source
import pekko.stream.testkit.scaladsl.TestSink

import org.scalatest.wordspec.AnyWordSpecLike

import org.slf4j.LoggerFactory

import com.typesafe.config.ConfigFactory

object BySliceQueryProgressMarkerSpec {
  private val BufferSize = 10

  private val config = ConfigFactory
    .parseString(s"""
    pekko.persistence.r2dbc.query {
      refresh-interval = 20 millis
      buffer-size = $BufferSize
    }
    """)
    .withFallback(ConfigFactory.load())

  final case class TestRow(persistenceId: String, seqNr: Long, dbTimestamp: Instant)
      extends BySliceQuery.SerializedRow {
    override def readDbTimestamp: Instant = dbTimestamp
    override def source: String = ""
  }

  // row is empty for the progress marker
  final case class TestEnvelope(offset: TimestampOffset, row: Option[TestRow]) {
    def isMarker: Boolean = row.isEmpty
  }

  final case class Query(
      fromTimestamp: Instant,
      toTimestamp: Option[Instant],
      behindCurrentTime: FiniteDuration,
      backtracking: Boolean)

  /**
   * The rows of a query like the database would select them from the stored rows: in the time range of the query,
   * before the clock of the database connection minus `behindCurrentTime`, ordered and limited to a page.
   */
  def select(stored: immutable.Seq[TestRow], connectionClock: Instant)(query: Query): immutable.Seq[TestRow] =
    stored
      .filter { row =>
        !row.dbTimestamp.isBefore(query.fromTimestamp) &&
        query.toTimestamp.forall(to => !row.dbTimestamp.isAfter(to)) &&
        (query.behindCurrentTime == Duration.Zero ||
        row.dbTimestamp.isBefore(connectionClock.minus(query.behindCurrentTime.toJava)))
      }
      .sortBy(row => (row.dbTimestamp, row.seqNr))
      .take(BufferSize)

  /**
   * Records the queries. The rows of a query are given by `rows`, and the bucket counts by `buckets`.
   */
  class TestDao(rows: Query => immutable.Seq[TestRow], buckets: immutable.Seq[Bucket] = Nil)
      extends BySliceQuery.Dao[TestRow] {
    private val recorded = new ConcurrentLinkedQueue[Query]

    def queries: Vector[Query] = recorded.asScala.toVector
    def backtrackingQueries: Vector[Query] = queries.filter(_.backtracking)
    def normalQueries: Vector[Query] = queries.filterNot(_.backtracking)

    // the progress must be based on the clock of the behindCurrentTime condition, which isn't this for all dialects
    override def currentDbTimestamp(): Future[Instant] =
      Future.failed(new IllegalStateException("currentDbTimestamp must not be used by liveBySlices"))

    override def rowsBySlices(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        fromTimestamp: Instant,
        toTimestamp: Option[Instant],
        behindCurrentTime: FiniteDuration,
        backtracking: Boolean): Source[TestRow, NotUsed] = {
      val query = Query(fromTimestamp, toTimestamp, behindCurrentTime, backtracking)
      recorded.add(query)
      Source(rows(query))
    }

    override def countBucketsMayChange: Boolean = false

    override def countBuckets(
        entityType: String,
        minSlice: Int,
        maxSlice: Int,
        fromTimestamp: Instant,
        limit: Int): Future[Seq[Bucket]] =
      Future.successful(buckets)
  }
}

class BySliceQueryProgressMarkerSpec
    extends ScalaTestWithActorTestKit(BySliceQueryProgressMarkerSpec.config)
    with AnyWordSpecLike
    with LogCapturing {
  import BySliceQueryProgressMarkerSpec._

  private val settings = QuerySettings(system.settings.config.getConfig("pekko.persistence.r2dbc.query"))
  private val zeroBacktrackingDelaySettings = QuerySettings(
    ConfigFactory
      .parseString("backtracking.behind-current-time = 0 s")
      .withFallback(system.settings.config.getConfig("pekko.persistence.r2dbc.query")))
  private val log = LoggerFactory.getLogger(getClass)

  private val entityType = "TestEntity"
  private val clockTime = InstantFactory.now()
  private val backtrackingBehindCurrentTime = settings.backtrackingBehindCurrentTime.toJava
  // more than the backtracking window before the clock time
  private val eventTime = clockTime.minus(settings.backtrackingWindow.toJava.multipliedBy(10))
  private val row1 = TestRow(s"$entityType|a", 1L, eventTime)

  // `clock` is what the database clock returns each time a caught-up backtracking round reads it
  private class Setup(
      dao: TestDao,
      withProgressMarker: Boolean = true,
      settings: QuerySettings = settings,
      clock: Int => Instant = _ => clockTime) {
    val clockReads = new AtomicInteger

    private val progressMarker =
      if (withProgressMarker)
        Some(
          BySliceQuery.ProgressMarker[TestEnvelope](
            create = (_, _, timestamp) => TestEnvelope(TimestampOffset(timestamp, timestamp, Map.empty), None),
            isMarker = _.isMarker,
            behindCurrentTimeClock = () => Future.successful(clock(clockReads.incrementAndGet()))))
      else None

    private val bySliceQuery = new BySliceQuery[TestRow, TestEnvelope](
      dao,
      createEnvelope = (offset, row) => TestEnvelope(offset, Some(row)),
      extractOffset = _.offset,
      settings,
      log,
      progressMarker)(system.executionContext)

    def liveBySlices(offset: Offset = NoOffset): Source[TestEnvelope, NotUsed] =
      bySliceQuery.liveBySlices("test", entityType, 0, 1023, offset)

    // runs the query until the condition is fulfilled, and returns the envelopes that were emitted
    def runUntil(condition: => Boolean, offset: Offset = NoOffset): Vector[TestEnvelope] = {
      val emitted = new ConcurrentLinkedQueue[TestEnvelope]
      val killSwitch =
        liveBySlices(offset)
          .viaMat(KillSwitches.single)(Keep.right)
          .to(Sink.foreach(emitted.add))
          .run()
      try eventually(condition shouldBe true)
      finally killSwitch.shutdown()
      emitted.asScala.toVector
    }
  }

  // the stored row is returned by all queries that include its timestamp, like the database would
  private def storedRow(query: Query): immutable.Seq[TestRow] = select(List(row1), clockTime)(query)

  // the queries of a backtracking round that started when the query was caught up
  private def caughtUpRoundQueries(dao: TestDao): Vector[Query] =
    dao.backtrackingQueries.filter(_.behindCurrentTime == Duration.Zero)

  // The query is started from an offset, with rows in two buckets before it. The bucket counts say that each bucket
  // has enough rows for a full query, but there are fewer rows in the first bucket, as if rows were deleted after
  // counting. The first backtracking round is limited to the first bucket and completes there. The caught-up round
  // that follows is first limited to the second bucket.
  private class BucketsSetup(rowsInSecondBucket: Int) {
    val offset = TimestampOffset(eventTime, Map.empty)
    private val firstBucket = (eventTime.getEpochSecond - 100) / 10 * 10
    private val secondBucket = firstBucket + 20
    val secondBucketEnd = Instant.ofEpochSecond(secondBucket + BySliceQuery.Buckets.BucketDurationSeconds)

    private def rowsInBucket(bucket: Long, name: String, count: Int) = (1 to count).map { n =>
      TestRow(s"$entityType|$name$n", 1L, Instant.ofEpochSecond(bucket + 1).plusMillis(n.toLong))
    }
    val storedRows = rowsInBucket(firstBucket, "a", BufferSize - 3) ++
      rowsInBucket(secondBucket, "b", rowsInSecondBucket)

    val dao = new TestDao(
      select(storedRows, clockTime),
      buckets = List(Bucket(firstBucket, BufferSize.toLong), Bucket(secondBucket, BufferSize.toLong)))
    // the clock is different each time it is read, to tell the cutoffs of the rounds apart
    private def clock(n: Int): Instant = clockTime.plusSeconds(n.toLong)
    def cutoff(n: Int): Instant = clock(n).minus(backtrackingBehindCurrentTime)
    val setup = new Setup(dao, clock = clock)
  }

  "BySliceQuery backtracking progress" should {

    "be emitted when a backtracking round completes after the query was caught up" in {
      val dao = new TestDao(storedRow)
      val setup = new Setup(dao)
      val probe = setup.liveBySlices().runWith(TestSink[TestEnvelope]())
      probe.request(3)

      // from the first query, and from the backtracking round that follows it
      probe.expectNext().row shouldBe Some(row1)
      probe.expectNext().row shouldBe Some(row1)
      // no progress from that round, because the query that preceded it found a row
      setup.clockReads.get shouldBe 0
      dao.backtrackingQueries.foreach(_.toTimestamp shouldBe Some(eventTime))

      // then idle, until a backtracking round starts when the query is caught up
      val marker = probe.expectNext()
      marker.isMarker shouldBe true
      marker.offset.timestamp shouldBe clockTime.minus(backtrackingBehindCurrentTime)
      setup.clockReads.get shouldBe 1

      // That round wasn't stopped at the latest event. The progress is the upper bound that the database query
      // had, and not a time that the database connection of that query evaluated with its own clock.
      val caughtUpRound = dao.backtrackingQueries.last
      caughtUpRound.toTimestamp shouldBe Some(marker.offset.timestamp)
      caughtUpRound.behindCurrentTime shouldBe Duration.Zero

      // and the progress didn't change the position of the query
      eventually {
        dao.queries.last.backtracking shouldBe false
      }
      dao.normalQueries.last.fromTimestamp shouldBe eventTime

      probe.cancel()
    }

    "be the upper bound of the database queries when the clocks of the database connections differ" in {
      // The clock that is read for the second caught-up round is behind the one of the first round, and the
      // connections that run the queries are behind both. Each round must only report what its queries have read.
      val firstCutoff = clockTime.minus(backtrackingBehindCurrentTime)
      val secondCutoff = firstCutoff.minusSeconds(5)
      val connectionClock = clockTime.minusSeconds(30)
      // only within the reported range if the range is bound by the clock that was read for the round
      val lateRow = TestRow(s"$entityType|b", 1L, firstCutoff.minusSeconds(1))
      val dao = new TestDao(select(List(row1, lateRow), connectionClock))
      val setup = new Setup(dao, clock = n => if (n == 1) clockTime else clockTime.minusSeconds(5))

      val emitted = setup.runUntil(setup.clockReads.get >= 3)

      val markers = emitted.filter(_.isMarker).map(_.offset.timestamp)
      markers.take(2) shouldBe Vector(firstCutoff, secondCutoff)
      // each round reported the upper bound of its last query, which found the rows up to it
      val rounds = caughtUpRoundQueries(dao)
      rounds.take(2).map(_.toTimestamp) shouldBe Vector(Some(firstCutoff), Some(secondCutoff))
      val lateRowIndex = emitted.indexWhere(_.row.contains(lateRow))
      lateRowIndex should be >= 0
      lateRowIndex should be < emitted.indexWhere(_.isMarker)
      // The row is after the latest row of the normal queries, and reading it didn't move the backtracking position:
      // the following rounds still read from the latest row of the normal queries.
      rounds.foreach(_.fromTimestamp shouldBe row1.dbTimestamp)
    }

    "be emitted when the round was first limited by the bucket counts and then has read up to its cutoff" in
    new BucketsSetup(rowsInSecondBucket = BufferSize) {
      val emitted = setup.runUntil(setup.clockReads.get >= 2, offset)

      // the first caught-up round: limited to the second bucket, and then from there to the cutoff of that round
      caughtUpRoundQueries(dao).take(2).map(_.toTimestamp) shouldBe Vector(Some(secondBucketEnd), Some(cutoff(1)))
      // all rows of the round are emitted before its progress
      val markerIndex = emitted.indexWhere(_.isMarker)
      emitted(markerIndex).offset.timestamp shouldBe cutoff(1)
      emitted.take(markerIndex).flatMap(_.row) shouldBe storedRows
    }

    "not be emitted when the last query of the round was limited by the bucket counts" in
    new BucketsSetup(rowsInSecondBucket = BufferSize - 4) {
      // The query that is limited to the second bucket doesn't find a full page, which completes the first caught-up
      // round before it has read up to its cutoff.
      val emitted = setup.runUntil(setup.clockReads.get >= 3, offset)

      // the second caught-up round starts after the buckets and has its own cutoff
      caughtUpRoundQueries(dao).take(2).map(_.toTimestamp) shouldBe Vector(Some(secondBucketEnd), Some(cutoff(2)))
      // no progress from the first round
      val markerIndex = emitted.indexWhere(_.isMarker)
      emitted(markerIndex).offset.timestamp shouldBe cutoff(2)
      emitted.take(markerIndex).flatMap(_.row) shouldBe storedRows
    }

    "bound the caught-up round when backtracking.behind-current-time is zero" in {
      // A committed row with a timestamp ahead of the database time, as with app timestamps and a JVM clock that is
      // ahead of the database. With a zero delay the database query has no behind-current-time condition, so only
      // the upper bound of the round keeps the row out of the round.
      val rowAhead = TestRow(s"$entityType|b", 1L, clockTime.plusSeconds(60))
      val dao = new TestDao(select(List(row1, rowAhead), clockTime))
      val setup = new Setup(dao, settings = zeroBacktrackingDelaySettings)

      val emitted = setup.runUntil(setup.clockReads.get >= 3)

      val markers = emitted.filter(_.isMarker)
      markers should not be empty
      markers.foreach(_.offset.timestamp shouldBe clockTime)
      // not emitted by backtracking, which would move the backtracking position past the progress
      emitted.flatMap(_.row) should not contain rowAhead
      dao.backtrackingQueries.foreach { q =>
        q.behindCurrentTime shouldBe Duration.Zero
        q.toTimestamp should not be empty
        q.toTimestamp.get.isAfter(clockTime) shouldBe false
      }
    }

    "not be emitted when the query before the backtracking round found rows" in {
      val seqNr = new AtomicInteger
      // a new row in each normal query, so that the query is never caught up
      def rows(query: Query): immutable.Seq[TestRow] =
        if (query.backtracking) Nil
        else {
          val n = seqNr.incrementAndGet()
          List(TestRow(s"$entityType|a", n.toLong, eventTime.plusMillis(n.toLong)))
        }
      val dao = new TestDao(rows)
      val setup = new Setup(dao)

      val emitted = setup.runUntil(dao.backtrackingQueries.size >= 3)

      setup.clockReads.get shouldBe 0
      emitted.exists(_.isMarker) shouldBe false
      emitted should not be empty
      // those rounds stop at the latest event
      dao.backtrackingQueries.foreach(_.toTimestamp should not be empty)
    }

    "not be emitted when the query before the backtracking round had an upper bound" in {
      // The bucket counts say that there are enough rows for a full query in the bucket after the stored row, so
      // the queries have an upper bound. A query that finds nothing then hasn't read up to the current time.
      val bucketAfterRow = Bucket(eventTime.getEpochSecond + BySliceQuery.Buckets.BucketDurationSeconds, BufferSize)
      val dao = new TestDao(storedRow, buckets = List(bucketAfterRow))
      val setup = new Setup(dao)

      // the first round follows the query that found the row, the later ones follow idle queries
      val emitted = setup.runUntil(dao.backtrackingQueries.size >= 3)

      dao.normalQueries.foreach(_.toTimestamp should not be empty)
      setup.clockReads.get shouldBe 0
      emitted.exists(_.isMarker) shouldBe false
      dao.backtrackingQueries.foreach(_.toTimestamp shouldBe Some(eventTime))
    }

    "not be emitted, and backtracking stops at the latest event, when no progress marker is defined" in {
      val dao = new TestDao(storedRow)
      val setup = new Setup(dao, withProgressMarker = false)

      // the first round follows the query that found the row, the later ones follow idle queries
      val emitted = setup.runUntil(dao.backtrackingQueries.size >= 3)

      setup.clockReads.get shouldBe 0
      emitted.exists(_.isMarker) shouldBe false
      dao.backtrackingQueries.foreach(_.toTimestamp shouldBe Some(eventTime))
    }
  }
}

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
  private val log = LoggerFactory.getLogger(getClass)

  private val entityType = "TestEntity"
  private val clockTime = InstantFactory.now()
  private val backtrackingBehindCurrentTime = settings.backtrackingBehindCurrentTime.toJava
  // more than the backtracking window before the clock time
  private val eventTime = clockTime.minus(settings.backtrackingWindow.toJava.multipliedBy(10))
  private val row1 = TestRow(s"$entityType|a", 1L, eventTime)

  private class Setup(dao: TestDao, withProgressMarker: Boolean = true) {
    val clockReads = new AtomicInteger

    private val progressMarker =
      if (withProgressMarker)
        Some(
          BySliceQuery.ProgressMarker[TestEnvelope](
            create = (_, _, timestamp) => TestEnvelope(TimestampOffset(timestamp, timestamp, Map.empty), None),
            isMarker = _.isMarker,
            behindCurrentTimeClock = () => {
              clockReads.incrementAndGet()
              Future.successful(clockTime)
            }))
      else None

    private val bySliceQuery = new BySliceQuery[TestRow, TestEnvelope](
      dao,
      createEnvelope = (offset, row) => TestEnvelope(offset, Some(row)),
      extractOffset = _.offset,
      settings,
      log,
      progressMarker)(system.executionContext)

    def liveBySlices(): Source[TestEnvelope, NotUsed] =
      bySliceQuery.liveBySlices("test", entityType, 0, 1023, NoOffset)

    // runs the query until the condition is fulfilled, and returns the envelopes that were emitted
    def runUntil(condition: => Boolean): Vector[TestEnvelope] = {
      val emitted = new ConcurrentLinkedQueue[TestEnvelope]
      val killSwitch =
        liveBySlices()
          .viaMat(KillSwitches.single)(Keep.right)
          .to(Sink.foreach(emitted.add))
          .run()
      try eventually(condition shouldBe true)
      finally killSwitch.shutdown()
      emitted.asScala.toVector
    }
  }

  // the stored row is returned by all queries that include its timestamp, like the database would
  private def storedRow(query: Query): immutable.Seq[TestRow] =
    if (query.fromTimestamp.isAfter(row1.dbTimestamp)) Nil else List(row1)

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

      // that round wasn't stopped at the latest event, the database query has read up to the progress
      val caughtUpRound = dao.backtrackingQueries.last
      caughtUpRound.toTimestamp shouldBe None
      caughtUpRound.behindCurrentTime shouldBe settings.backtrackingBehindCurrentTime

      // and the progress didn't change the position of the query
      eventually {
        dao.queries.last.backtracking shouldBe false
      }
      dao.normalQueries.last.fromTimestamp shouldBe eventTime

      probe.cancel()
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

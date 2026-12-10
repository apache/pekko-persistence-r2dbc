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

import scala.concurrent.duration._
import scala.concurrent.{ ExecutionContext, Future }
import scala.util.control.NonFatal
import scala.util.{ Failure, Success, Try }

import org.apache.pekko
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.stream.Attributes
import pekko.stream.Outlet
import pekko.stream.SourceShape
import pekko.stream.scaladsl.Source
import pekko.stream.stage._
import pekko.util.OptionVal

/**
 * INTERNAL API
 */
@InternalApi
private[r2dbc] object ContinuousQuery {
  def apply[S, T](
      initialState: S,
      updateState: (S, T) => S,
      delayNextQuery: S => Option[FiniteDuration],
      nextQuery: S => (S, Option[Source[T, NotUsed]]),
      beforeQuery: S => Option[Future[S]] = (_: S) => None): Source[T, NotUsed] =
    Source.fromGraph(new ContinuousQuery[S, T](initialState, updateState, delayNextQuery, nextQuery, beforeQuery))

  // A wake-up carries no query state. The extra query uses the same durable database cursor.
  final case class Wakeups[S, T](
      source: Source[Unit, NotUsed],
      delay: FiniteDuration,
      rateLimit: FiniteDuration,
      canWake: S => Boolean,
      nextQuery: S => (S, Option[Source[T, NotUsed]]))

  def withWakeups[S, T](
      initialState: S,
      updateState: (S, T) => S,
      delayNextQuery: S => Option[FiniteDuration],
      nextQuery: S => (S, Option[Source[T, NotUsed]]),
      beforeQuery: S => Option[Future[S]],
      wakeups: Wakeups[S, T]): Source[T, NotUsed] =
    Source.fromGraph(
      new ContinuousQuery[S, T](initialState, updateState, delayNextQuery, nextQuery, beforeQuery, Some(wakeups)))

  private case object NextQuery
  private case object WakeQuery
  private case object WakeCooldown

  def adjustNextDelay(rowCount: Int, bufferSize: Int, fullDelay: FiniteDuration): Option[FiniteDuration] = {
    val lowerWatermark = math.max(1, bufferSize / 10)
    val upperWatermark = math.min(bufferSize - 1, bufferSize - bufferSize / 10)
    if (rowCount >= upperWatermark) None // immediately
    else if (rowCount <= lowerWatermark) Some(fullDelay)
    else Some(fullDelay / 2)
  }
}

/**
 * INTERNAL API
 *
 * Keep running the Source's returned by `nextQuery` until None is returned Each time updating the state
 * @param initialState
 *   Initial state for first call to nextQuery
 * @param updateState
 *   Called for every element
 * @param delayNextQuery
 *   Called when previous source completes
 * @param nextQuery
 *   Called each time the previous source completes
 * @param beforeQuery
 *   Called before each `nextQuery` to allow for async update of the state
 * @tparam S
 *   State type
 * @tparam T
 *   Element type
 */
@InternalApi
final private[r2dbc] class ContinuousQuery[S, T](
    initialState: S,
    updateState: (S, T) => S,
    delayNextQuery: S => Option[FiniteDuration],
    nextQuery: S => (S, Option[Source[T, NotUsed]]),
    beforeQuery: S => Option[Future[S]],
    wakeups: Option[ContinuousQuery.Wakeups[S, T]])
    extends GraphStage[SourceShape[T]] {
  import ContinuousQuery._

  def this(
      initialState: S,
      updateState: (S, T) => S,
      delayNextQuery: S => Option[FiniteDuration],
      nextQuery: S => (S, Option[Source[T, NotUsed]]),
      beforeQuery: S => Option[Future[S]]) =
    this(initialState, updateState, delayNextQuery, nextQuery, beforeQuery, None)

  val out = Outlet[T]("continous.query.out")
  override def shape: SourceShape[T] = SourceShape(out)

  override def createLogic(inheritedAttributes: Attributes): GraphStageLogic =
    new TimerGraphStageLogicWithLogging(shape) with OutHandler {
      var nextRow: OptionVal[T] = OptionVal.none[T]
      var sinkIn: SubSinkInlet[T] = null
      var state = initialState
      var nrElements = Long.MaxValue
      var subStreamFinished = false

      private var wakeupIn: SubSinkInlet[Unit] = null
      private var wakeupPending = false
      private var fallbackDue = false
      private var queryToRun = nextQuery

      private val beforeQueryCallback = getAsyncCallback[Try[S]] {
        case Success(newState) =>
          state = newState
          runNextQuery()
        case Failure(exc) =>
          failStage(exc)
      }

      private def pushAndUpdateState(t: T): Unit = {
        state = updateState(state, t)
        push(out, t)
      }

      override protected def onTimer(timerKey: Any): Unit = timerKey match {
        case NextQuery =>
          if (isTimerActive(WakeQuery)) cancelTimer(WakeQuery)
          if (nrElements == Long.MaxValue) next()
          else fallbackDue = true
        case WakeQuery =>
          wakeups.foreach { wakeup =>
            if (nrElements == Long.MaxValue && isTimerActive(NextQuery) && wakeup.canWake(state)) {
              // The ordinary timer still owns its original deadline.
              scheduleOnce(WakeCooldown, wakeup.rateLimit)
              beginQuery(wakeup.nextQuery)
            }
          }
        case WakeCooldown => scheduleWakeupIfPending()
      }

      private def scheduleWakeupIfPending(): Unit =
        if (wakeupPending && nrElements == Long.MaxValue && isTimerActive(NextQuery) &&
          !isTimerActive(WakeQuery) && !isTimerActive(WakeCooldown)) {
          wakeups.foreach { wakeup =>
            if (wakeup.canWake(state)) scheduleOnce(WakeQuery, wakeup.delay)
          }
        }

      def next(): Unit = {
        val delay =
          if (nrElements == Long.MaxValue || fallbackDue) None
          else delayNextQuery(state)

        delay match {
          case Some(d) =>
            nrElements = Long.MaxValue
            if (!isTimerActive(NextQuery)) scheduleOnce(NextQuery, d)
            scheduleWakeupIfPending()
          case None => beginQuery(nextQuery)
        }
      }

      private def beginQuery(query: S => (S, Option[Source[T, NotUsed]])): Unit = {
        nrElements = 0
        subStreamFinished = false
        fallbackDue = false
        queryToRun = query
        if (wakeupIn != null) {
          wakeupPending = false
          if (!wakeupIn.isClosed && !wakeupIn.hasBeenPulled) wakeupIn.pull()
        }

        beforeQuery(state) match {
          case None                    => runNextQuery()
          case Some(beforeQueryFuture) =>
            beforeQueryFuture.onComplete(beforeQueryCallback.invoke)(ExecutionContext.parasitic)
        }
      }

      private def runNextQuery(): Unit = {
        queryToRun(state) match {
          case (newState, Some(source)) =>
            state = newState
            sinkIn = new SubSinkInlet[T]("queryIn")
            sinkIn.setHandler(new InHandler {
              override def onPush(): Unit = {
                if (!nextRow.isEmpty) {
                  throw new IllegalStateException(s"onPush called when we already have next row.")
                }
                nrElements += 1
                if (isAvailable(out)) {
                  val element = sinkIn.grab()
                  pushAndUpdateState(element)
                  sinkIn.pull()
                } else {
                  nextRow = OptionVal(sinkIn.grab())
                }
              }

              override def onUpstreamFinish(): Unit =
                if (nextRow.isDefined) {
                  // wait for the element to be pulled
                  subStreamFinished = true
                } else {
                  next()
                }
            })
            val graph = Source
              .fromGraph(source)
              .to(sinkIn.sink)
            interpreter.subFusingMaterializer.materialize(graph)
            sinkIn.pull()
          case (newState, None) =>
            state = newState
            completeStage()
        }
      }

      override def preStart(): Unit = {
        wakeups.foreach { wakeup =>
          val in = new SubSinkInlet[Unit]("wakeups")
          in.setHandler(new InHandler {
            override def onPush(): Unit = {
              in.grab()
              // Pull again only when a query begins. Bursts coalesce while the database is busy.
              wakeupPending = true
              scheduleWakeupIfPending()
            }

            override def onUpstreamFinish(): Unit = ()

            override def onUpstreamFailure(ex: Throwable): Unit =
              log.debug("Ignoring failure of the optional query wake-up source: {}", ex.toString)
          })
          try {
            interpreter.subFusingMaterializer.materialize(wakeup.source.to(in.sink))
            wakeupIn = in
          } catch {
            case NonFatal(ex) =>
              if (!in.isClosed) in.cancel()
              log.debug("Could not start the optional query wake-up source: {}", ex.toString)
          }
        }
        // eager database poll even without a successful notification subscription
        next()
      }

      override def postStop(): Unit =
        if (wakeupIn != null && !wakeupIn.isClosed) wakeupIn.cancel()

      override def onPull(): Unit =
        nextRow match {
          case OptionVal.Some(row) =>
            pushAndUpdateState(row)
            nextRow = OptionVal.none[T]
            if (subStreamFinished) {
              next()
            } else {
              if (!sinkIn.isClosed && !sinkIn.hasBeenPulled) {
                sinkIn.pull()
              }
            }
          case OptionVal.None =>
            if (!subStreamFinished && sinkIn != null && !sinkIn.isClosed && !sinkIn.hasBeenPulled) {
              sinkIn.pull()
            }
        }

      setHandler(out, this)
    }
}

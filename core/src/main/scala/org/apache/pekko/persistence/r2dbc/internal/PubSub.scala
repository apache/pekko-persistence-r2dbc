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

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

import scala.concurrent.ExecutionContext

import org.apache.pekko
import pekko.NotUsed
import pekko.actor.typed.ActorRef
import pekko.actor.typed.ActorSystem
import pekko.actor.typed.Extension
import pekko.actor.typed.ExtensionId
import pekko.actor.typed.MailboxSelector
import pekko.actor.typed.pubsub.Topic
import pekko.actor.typed.scaladsl.Behaviors
import pekko.actor.typed.scaladsl.adapter._
import pekko.annotation.InternalApi
import pekko.persistence.FilteredPayload
import pekko.persistence.Persistence
import pekko.persistence.PersistentRepr
import pekko.persistence.journal.Tagged
import pekko.persistence.query.TimestampOffset
import pekko.persistence.query.typed.EventEnvelope
import pekko.persistence.r2dbc.PublishEventsDynamicSettings
import pekko.persistence.typed.PersistenceId
import pekko.stream.scaladsl.Source

import org.slf4j.LoggerFactory

/**
 * INTERNAL API
 */
@InternalApi private[pekko] object PubSub extends ExtensionId[PubSub] {
  private val log = LoggerFactory.getLogger(classOf[PubSub])
  private val wakeupSubscriberId = new AtomicLong

  def createExtension(system: ActorSystem[?]): PubSub = new PubSub(system)

  // Java API
  def get(system: ActorSystem[?]): PubSub = apply(system)

}

/**
 * INTERNAL API
 */
@InternalApi private[pekko] class PubSub(system: ActorSystem[?]) extends Extension {
  import PubSub.log

  private val topics = new ConcurrentHashMap[String, ActorRef[Any]]
  private val persistenceExt = Persistence(system)

  private val settings = new PublishEventsDynamicSettings(
    system.settings.config.getConfig("pekko.persistence.r2dbc.journal.publish-events-dynamic"))

  private val sliceRanges = {
    val numberOfTopics =
      system.settings.config.getInt("pekko.persistence.r2dbc.journal.publish-events-number-of-topics")
    persistenceExt.sliceRanges(numberOfTopics)
  }
  private val sliceRangeLookup = new ConcurrentHashMap[Int, Range]

  private val throughputCollectIntervalMillis = settings.throughputCollectInterval.toMillis
  private val throughputThreshold = settings.throughputThreshold.toDouble
  private val throughputSampler =
    math.min(1000, math.max(1, settings.throughputThreshold / 10)) // 1/10 of threshold, but between 1-1000
  private val throughputCounter = new AtomicLong
  @volatile private var throughput =
    EWMA(0.0, EWMA.alpha(settings.throughputCollectInterval * 2, settings.throughputCollectInterval))

  def eventTopic[Event](entityType: String, slice: Int): ActorRef[Topic.Command[EventEnvelope[Event]]] = {
    val name = topicName(entityType, slice)
    topics
      .computeIfAbsent(name, _ => system.systemActorOf(Topic[EventEnvelope[Event]](name), name).unsafeUpcast[Any])
      .narrow[Topic.Command[EventEnvelope[Event]]]
  }

  def eventTopics[Event](
      entityType: String,
      minSlice: Int,
      maxSlice: Int): Set[ActorRef[Topic.Command[EventEnvelope[Event]]]] = {
    (minSlice to maxSlice).map(eventTopic[Event](entityType, _)).toSet
  }

  /**
   * Best-effort scheduling hints for queries which cannot expose a published event or its offset.
   * Convert at the subscription boundary so only a single Unit, never an envelope, can be queued by the stream.
   */
  private[r2dbc] def queryWakeups(entityType: String, minSlice: Int, maxSlice: Int): Source[Unit, NotUsed] =
    Source.queue[Unit](1).watchTermination { (signals, stopped) =>
      val behavior = Behaviors.setup[Any] { context =>
        eventTopics[Any](entityType, minSlice, maxSlice).foreach(_ ! Topic.Subscribe(context.self.narrow))
        Behaviors.receiveMessage {
          case env: EventEnvelope[?] =>
            // The topic may cover a whole slice bucket, not only this query's exact range.
            if (env.entityType == entityType && minSlice <= env.slice && env.slice <= maxSlice)
              signals.offer(())
            Behaviors.same
          case _ => Behaviors.unhandled
        }
      }
      val subscriber = system.systemActorOf(
        behavior, s"r2dbc-query-wake-${PubSub.wakeupSubscriberId.incrementAndGet()}", MailboxSelector.bounded(16))
      // Stop is a system message, so teardown cannot be lost to the bounded mailbox.
      // Topic's death watch then removes the subscriber.
      stopped.onComplete(_ => system.classicSystem.stop(subscriber.toClassic))(ExecutionContext.parasitic)
      NotUsed
    }

  private def topicName(entityType: String, slice: Int): String = {
    val range = sliceRangeLookup.computeIfAbsent(
      slice,
      _ =>
        sliceRanges
          .find(_.contains(slice))
          .getOrElse(throw new IllegalArgumentException(s"Slice [$slice] not found in " +
            s"slice ranges [${sliceRanges.mkString(", ")}]")))
    URLEncoder.encode(s"r2dbc-$entityType-${range.min}-${range.max}", StandardCharsets.UTF_8.name())
  }

  def publish(pr: PersistentRepr, timestamp: Instant): Unit = {

    val n = throughputCounter.incrementAndGet()
    if (n % throughputSampler == 0) {
      val ewma = throughput
      val durationMillis = (System.nanoTime() - ewma.nanoTime) / 1000 / 1000
      if (durationMillis >= throughputCollectIntervalMillis) {
        // doesn't have to be exact so "missed" or duplicate concurrent calls don't matter
        throughputCounter.set(0L)
        val rps = n * 1000.0 / durationMillis
        val newEwma = ewma :+ rps
        throughput = newEwma
        if (ewma.value < throughputThreshold && newEwma.value >= throughputThreshold) {
          log.info("Disabled publishing of events. Throughput greater than [{}] events/s", throughputThreshold)
        } else if (ewma.value >= throughputThreshold && newEwma.value < throughputThreshold) {
          log.info("Enabled publishing of events. Throughput less than [{}] events/s", throughputThreshold)
        } else {
          log.debug(
            "Publishing of events is {}. Throughput is [{}] events/s",
            if (newEwma.value < throughputThreshold) "enabled" else "disabled",
            newEwma.value)
        }
      }
    }

    if (throughput.value < throughputThreshold) {
      val pid = pr.persistenceId
      val entityType = PersistenceId.extractEntityType(pid)
      val slice = persistenceExt.sliceForPersistenceId(pid)

      val offset = TimestampOffset(timestamp, timestamp, Map(pid -> pr.sequenceNr))

      val (eventOption, tags, filtered) = pr.payload match {
        case Tagged(FilteredPayload, tags) =>
          (None, tags, true)
        case Tagged(payload, tags) =>
          (Option(payload), tags, false)
        case FilteredPayload =>
          (None, Set.empty[String], true)
        case other =>
          (Option(other), Set.empty[String], false)
      }

      val envelope = new EventEnvelope(
        offset,
        pid,
        pr.sequenceNr,
        eventOption,
        timestamp.toEpochMilli,
        pr.metadata,
        entityType,
        slice,
        filtered,
        source = EnvelopeOrigin.SourcePubSub,
        tags)
      eventTopic(entityType, slice) ! Topic.Publish(envelope)
    }
  }
}

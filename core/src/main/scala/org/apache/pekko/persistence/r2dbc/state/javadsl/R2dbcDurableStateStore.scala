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

package org.apache.pekko.persistence.r2dbc.state.javadsl

import java.util
import java.util.Optional
import java.util.concurrent.CompletionStage

import scala.concurrent.ExecutionContext
import scala.jdk.FutureConverters._

import org.apache.pekko
import pekko.Done
import pekko.NotUsed
import pekko.annotation.InternalApi
import pekko.japi.Pair
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.Offset
import pekko.persistence.query.javadsl.DurableStateStorePagedPersistenceIdsQuery
import pekko.persistence.query.typed.javadsl.DurableStateStoreBySliceQuery
import pekko.persistence.r2dbc.state.scaladsl.{ R2dbcDurableStateStore => ScalaR2dbcDurableStateStore }
import pekko.persistence.state.javadsl.DurableStateUpdateWithChangeEventStore
import pekko.persistence.state.javadsl.GetObjectResult
import pekko.stream.javadsl.Source

object R2dbcDurableStateStore {
  val Identifier: String = ScalaR2dbcDurableStateStore.Identifier
}

/**
 * @constructor
 *   INTERNAL API: use `DurableStateStoreRegistry` to get an instance of the store.
 */
class R2dbcDurableStateStore[A] @InternalApi() (scalaStore: ScalaR2dbcDurableStateStore[A])(
    implicit ec: ExecutionContext)
    extends DurableStateUpdateWithChangeEventStore[A]
    with DurableStateStoreBySliceQuery[A]
    with DurableStateStorePagedPersistenceIdsQuery[A] {

  override def getObject(persistenceId: String): CompletionStage[GetObjectResult[A]] =
    scalaStore
      .getObject(persistenceId)
      .map(x => GetObjectResult(Optional.ofNullable(x.value.getOrElse(null.asInstanceOf[A])), x.revision))
      .asJava

  override def upsertObject(persistenceId: String, revision: Long, value: A, tag: String): CompletionStage[Done] =
    scalaStore.upsertObject(persistenceId, revision, value, tag).asJava

  /**
   * The `changeEvent` is written to the event journal in the same transaction as the Durable State upsert. Same
   * `persistenceId` is used in the journal and the `revision` is used as `sequenceNr`.
   *
   * @since 2.0.0
   */
  override def upsertObject(
      persistenceId: String,
      revision: Long,
      value: A,
      tag: String,
      changeEvent: Any): CompletionStage[Done] =
    scalaStore.upsertObject(persistenceId, revision, value, tag, changeEvent).asJava

  override def deleteObject(persistenceId: String): CompletionStage[Done] =
    scalaStore.deleteObject(persistenceId, revision = 0).asJava

  override def deleteObject(persistenceId: String, revision: Long): CompletionStage[Done] =
    scalaStore.deleteObject(persistenceId, revision).asJava

  /**
   * The `changeEvent` is written to the event journal in the same transaction as the Durable State delete. Same
   * `persistenceId` is used in the journal and the `revision` is used as `sequenceNr`. The `changeEvent` is not written
   * if the given revision is `0`, which fully deletes the value and revision.
   *
   * @since 2.0.0
   */
  override def deleteObject(persistenceId: String, revision: Long, changeEvent: Any): CompletionStage[Done] =
    scalaStore.deleteObject(persistenceId, revision, changeEvent).asJava

  override def currentChangesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    scalaStore.currentChangesBySlices(entityType, minSlice, maxSlice, offset).asJava

  override def changesBySlices(
      entityType: String,
      minSlice: Int,
      maxSlice: Int,
      offset: Offset): Source[DurableStateChange[A], NotUsed] =
    scalaStore.changesBySlices(entityType, minSlice, maxSlice, offset).asJava

  override def sliceForPersistenceId(persistenceId: String): Int =
    scalaStore.sliceForPersistenceId(persistenceId)

  override def sliceRanges(numberOfRanges: Int): util.List[Pair[Integer, Integer]] = {
    import scala.jdk.CollectionConverters._
    scalaStore
      .sliceRanges(numberOfRanges)
      .map(range => Pair(Integer.valueOf(range.min), Integer.valueOf(range.max)))
      .asJava
  }

  override def currentPersistenceIds(afterId: Optional[String], limit: Long): Source[String, NotUsed] = {
    import scala.jdk.OptionConverters._
    scalaStore.currentPersistenceIds(afterId.toScala, limit).asJava
  }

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
   *   The ID to start returning results from, or empty to return all ids. This should be an id returned from a previous
   *   invocation of this command. Callers should not assume that ids are returned in sorted order.
   * @param limit
   *   The maximum results to return. Use Long.MAX_VALUE to return all results. Must be greater than zero.
   * @return
   *   A source containing all the persistence ids, limited as specified.
   */
  def currentPersistenceIds(entityType: String, afterId: Optional[String], limit: Long): Source[String, NotUsed] = {
    import scala.jdk.OptionConverters._
    scalaStore.currentPersistenceIds(entityType, afterId.toScala, limit).asJava
  }

  def currentPersistenceIds(): Source[String, NotUsed] =
    scalaStore.currentPersistenceIds().asJava
}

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

package org.apache.pekko.persistence.r2dbc.state

import scala.concurrent.Await
import scala.concurrent.ExecutionContext
import scala.concurrent.Future
import scala.concurrent.duration._

import org.apache.pekko
import pekko.Done
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.query.DeletedDurableState
import pekko.persistence.query.DurableStateChange
import pekko.persistence.query.UpdatedDurableState
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.session.scaladsl.R2dbcSession
import pekko.persistence.r2dbc.state.scaladsl.ChangeHandler
import pekko.persistence.r2dbc.state.scaladsl.R2dbcDurableStateStore
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.persistence.state.scaladsl.GetObjectResult

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object DurableStateStoreChangeHandlerSpec {
  val config: Config = ConfigFactory
    .parseString(s"""
    pekko.persistence.r2dbc.state {
      change-handler {
        "CustomEntity" = "${classOf[Handler].getName}"
        "JavadslCustomEntity" = "${classOf[JavadslChangeHandler].getName}"
      }
    }
    """)
    .withFallback(TestConfig.config)

  private val insertSql: String =
    TestConfig.dialectSql("insert into changes_test (pid, rev, the_value) values (?, ?, ?)")

  class Handler(system: ActorSystem[?]) extends ChangeHandler[String] {
    private implicit val ec: ExecutionContext = system.executionContext

    override def process(session: R2dbcSession, change: DurableStateChange[String]): Future[Done] = {
      change match {
        case upd: UpdatedDurableState[String] =>
          if (upd.value == "BOOM")
            Future.failed(new RuntimeException("BOOM"))
          else
            session
              .updateOne(
                session
                  .createStatement(insertSql)
                  .bind(0, upd.persistenceId)
                  .bind(1, upd.revision)
                  .bind(2, upd.value))
              .map(_ => Done)

        case del: DeletedDurableState[String] =>
          session
            .updateOne(
              session
                .createStatement(insertSql)
                .bind(0, del.persistenceId)
                .bind(1, del.revision)
                .bindNull(2, classOf[String]))
            .map(_ => Done)
      }
    }
  }

}

class DurableStateStoreChangeHandlerSpec
    extends ScalaTestWithActorTestKit(DurableStateStoreChangeHandlerSpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {

  private val anotherTable = "changes_test"

  override def typedSystem: ActorSystem[?] = system

  override def beforeAll(): Unit = {
    super.beforeAll()
    Await.result(
      r2dbcExecutor.executeDdl("beforeAll create changes_test")(
        _.createStatement(
          if (TestConfig.dialect == Dialect.Oracle)
            s"create table if not exists $anotherTable (pid varchar2(256), rev number(19), the_value varchar2(256))"
          else
            s"create table if not exists $anotherTable (pid varchar(256), rev bigint, the_value varchar(256))")),
      20.seconds)
    Await.result(
      r2dbcExecutor.updateOne("beforeAll delete")(_.createStatement(s"delete from $anotherTable")),
      10.seconds)
  }

  private val store = DurableStateStoreRegistry(testKit.system)
    .durableStateStoreFor[R2dbcDurableStateStore[String]](R2dbcDurableStateStore.Identifier)

  private val unusedTag = "n/a"

  private def exists(whereCondition: String): Boolean =
    count(whereCondition) >= 1

  private def count(whereCondition: String): Long =
    r2dbcExecutor
      .selectOne("count")(
        _.createStatement(s"select count(*) from $anotherTable where $whereCondition"),
        row => row.get(0, classOf[java.lang.Long]).longValue())
      .futureValue
      .getOrElse(0L)

  "The R2DBC durable state store change handler" should {
    "be invoked for first revision" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"

      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      exists(s"pid = '$persistenceId' and rev = 1 and the_value = '$value'") should be(true)
    }

    "be invoked for updates" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"
      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      val updatedValue = "Open to Feedback"
      store.upsertObject(persistenceId, 2L, updatedValue, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(updatedValue), 2L))

      exists(s"pid = '$persistenceId' and rev = 2 and the_value = '$updatedValue'") should be(true)
    }

    "be invoked for deletes" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"
      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      store.deleteObject(persistenceId, 2L).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(None, 2L))

      exists(s"pid = '$persistenceId' and rev = 2 and the_value is null") should be(true)
    }

    "be invoked for hard deletes" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"
      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      // revision 0 is for hard delete
      store.deleteObject(persistenceId, 0L).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(None, 0L))

      exists(s"pid = '$persistenceId' and rev = 0 and the_value is null") should be(true)
    }

    "use same transaction" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"
      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      val updatedValue = "BOOM"
      store.upsertObject(persistenceId, 2L, updatedValue, unusedTag).failed.futureValue.getMessage should be(
        s"Change handler update failed for [$persistenceId] revision [2], due to BOOM")
      // still old value
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      exists(s"pid = '$persistenceId' and rev = 2") should be(false)
    }

    "not be invoked when wrong revision" in {
      val entityType = "CustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Genuinely Collaborative"
      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      count(s"pid = '$persistenceId'") should be(1L)

      store.upsertObject(persistenceId, 1L, value, unusedTag).failed.futureValue
      count(s"pid = '$persistenceId'") should be(1L) // not called (or rolled back)

      val updatedValue = "Open to Feedback"
      store.upsertObject(persistenceId, 2L, updatedValue, unusedTag).futureValue
      count(s"pid = '$persistenceId'") should be(2L)
      store.upsertObject(persistenceId, 2L, updatedValue, unusedTag).failed.futureValue
      count(s"pid = '$persistenceId'") should be(2L) // not called (or rolled back)
    }

    "not be invoked for deletes when wrong revision" in {
      val persistenceId = nextPid("CustomEntity")
      store.upsertObject(persistenceId, 1L, "Genuinely Collaborative", unusedTag).futureValue
      count(s"pid = '$persistenceId'") should be(1L)

      store.deleteObject(persistenceId, 1L).failed.futureValue
      count(s"pid = '$persistenceId'") should be(1L)

      store.deleteObject(persistenceId, 3L).failed.futureValue
      count(s"pid = '$persistenceId'") should be(1L)
    }

    "not be invoked for hard deletes when there is no state" in {
      val persistenceId = nextPid("CustomEntity")

      store.deleteObject(persistenceId, 0L).futureValue
      count(s"pid = '$persistenceId'") should be(0L)
    }

    "support javadsl.ChangeHandler" in {
      val entityType = "JavadslCustomEntity"
      val persistenceId = nextPid(entityType)
      val value = "Run anywhere"

      store.upsertObject(persistenceId, 1L, value, unusedTag).futureValue
      store.getObject(persistenceId).futureValue should be(GetObjectResult(Some(value), 1L))

      exists(s"pid = '$persistenceId' and rev = 1 and the_value = '$value'") should be(true)
    }

  }

}

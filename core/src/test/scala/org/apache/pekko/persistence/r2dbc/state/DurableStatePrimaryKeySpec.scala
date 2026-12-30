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

package org.apache.pekko.persistence.r2dbc.state

import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

import io.r2dbc.spi.R2dbcDataIntegrityViolationException

import org.apache.pekko
import pekko.actor.testkit.typed.scaladsl.LogCapturing
import pekko.actor.testkit.typed.scaladsl.ScalaTestWithActorTestKit
import pekko.actor.typed.ActorSystem
import pekko.persistence.r2dbc.Dialect
import pekko.persistence.r2dbc.TestConfig
import pekko.persistence.r2dbc.TestData
import pekko.persistence.r2dbc.TestDbLifecycle
import pekko.persistence.r2dbc.state.scaladsl.R2dbcDurableStateStore
import pekko.persistence.state.DurableStateStoreRegistry
import pekko.persistence.state.scaladsl.GetObjectResult

import org.scalatest.wordspec.AnyWordSpecLike

import com.typesafe.config.Config
import com.typesafe.config.ConfigFactory

object DurableStatePrimaryKeySpec {
  val legacyTable = "state_legacy_key"

  val config: Config = ConfigFactory.load(
    ConfigFactory
      .parseString(s"""pekko.persistence.r2dbc.state.table = "$legacyTable"""")
      .withFallback(TestConfig.unresolvedConfig))
}

/**
 * Uses a table with the primary key of versions before 2.0.0, `persistence_id, revision`, and runs the migration script
 * in `ddl-scripts/migration/2.0` of the dialect on it.
 */
class DurableStatePrimaryKeySpec
    extends ScalaTestWithActorTestKit(DurableStatePrimaryKeySpec.config)
    with AnyWordSpecLike
    with TestDbLifecycle
    with TestData
    with LogCapturing {
  import DurableStatePrimaryKeySpec.legacyTable

  override def typedSystem: ActorSystem[?] = system

  private val dialect = stateSettings.dialect

  private lazy val store = DurableStateStoreRegistry(testKit.system)
    .durableStateStoreFor[R2dbcDurableStateStore[String]](R2dbcDurableStateStore.Identifier)

  // there is no migration script for H2, the plugin creates the H2 tables
  private val scriptFileName: Option[String] = dialect match {
    case Dialect.Postgres                => Some("durable_state_primary_key_postgres.sql")
    case Dialect.Yugabyte                => Some("durable_state_primary_key_yugabyte.sql")
    case Dialect.MySQL | Dialect.MariaDB => Some("durable_state_primary_key_mysql.sql")
    case Dialect.Oracle                  => Some("durable_state_primary_key_oracle.sql")
    case Dialect.H2                      => None
  }

  private def createLegacyTableSql: String =
    if (dialect == Dialect.Oracle)
      s"""CREATE TABLE $legacyTable(
        slice NUMBER(10) NOT NULL,
        entity_type VARCHAR2(255 CHAR),
        persistence_id VARCHAR2(255 CHAR) NOT NULL,
        revision NUMBER(19) NOT NULL,
        db_timestamp TIMESTAMP(6) NOT NULL,
        state_ser_id NUMBER(10) NOT NULL,
        state_ser_manifest VARCHAR2(255 CHAR),
        state_payload BLOB,
        tags CLOB CHECK (tags IS JSON),
        PRIMARY KEY(persistence_id, revision))"""
    else {
      val (timestampType, payloadType, tagsType) = dialect match {
        case Dialect.MySQL | Dialect.MariaDB => ("TIMESTAMP(6)", "BLOB", "JSON")
        case _                               => ("TIMESTAMP WITH TIME ZONE", "BYTEA", "TEXT ARRAY")
      }
      val primaryKey =
        if (dialect == Dialect.Yugabyte) "persistence_id HASH, revision ASC" else "persistence_id, revision"
      s"""CREATE TABLE $legacyTable(
        slice INT NOT NULL,
        entity_type VARCHAR(255) NOT NULL,
        persistence_id VARCHAR(255) NOT NULL,
        revision BIGINT NOT NULL,
        db_timestamp $timestampType NOT NULL,
        state_ser_id INTEGER NOT NULL,
        state_ser_manifest VARCHAR(255),
        state_payload $payloadType NOT NULL,
        tags $tagsType,
        PRIMARY KEY($primaryKey))"""
    }

  private def scriptFile(fileName: String): Path = {
    // the working directory is the root project in sbt, but can be the module directory in an IDE
    val candidates =
      List(
        Paths.get("ddl-scripts", "migration", "2.0", fileName),
        Paths.get("..", "ddl-scripts", "migration", "2.0", fileName))
    candidates.find(Files.exists(_)).getOrElse(fail(s"Migration script [$fileName] not found"))
  }

  /** The statements of the script, applied to the legacy table instead of the `durable_state` table. */
  private def scriptStatements(fileName: String): List[String] =
    new String(Files.readAllBytes(scriptFile(fileName)), StandardCharsets.UTF_8)
      .split("\n")
      .filterNot(_.trim.startsWith("--"))
      .mkString("\n")
      .split(";")
      .map(_.trim.replace("durable_state", legacyTable))
      .filter(_.nonEmpty)
      .toList

  private def executeDdl(statement: String): Unit =
    r2dbcExecutor.executeDdl("durable state primary key")(_.createStatement(statement)).futureValue

  // without the check of the plugin
  private def insertSecondRow(persistenceId: String) =
    r2dbcExecutor.updateOne("insert second row")(
      _.createStatement(
        s"""INSERT INTO $legacyTable
          (slice, entity_type, persistence_id, revision, db_timestamp, state_ser_id, state_ser_manifest, state_payload)
          SELECT slice, entity_type, persistence_id, revision + 100, db_timestamp, state_ser_id, state_ser_manifest,
          state_payload FROM $legacyTable WHERE persistence_id = '$persistenceId'"""))

  override protected def beforeAll(): Unit = {
    executeDdl(s"DROP TABLE IF EXISTS $legacyTable")
    executeDdl(createLegacyTableSql)
    super.beforeAll()
  }

  override protected def afterAll(): Unit = {
    executeDdl(s"DROP TABLE $legacyTable")
    super.afterAll()
  }

  "A durable state table with revision in the primary key" should {
    "not get a second row from a writer that didn't see the state" in {
      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, 1L, "a1", "").futureValue
      store.upsertObject(persistenceId, 2L, "a2", "").futureValue

      store.upsertObject(persistenceId, 1L, "b1", "").failed.futureValue.getMessage should include("already exists")
      store.deleteObject(persistenceId, 1L).failed.futureValue.getMessage should include("already exists")

      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(Some("a2"), 2L)
      store.upsertObject(persistenceId, 3L, "a3", "").futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(Some("a3"), 3L)
    }

    "be migrated by the script to a primary key that prevents a second row" in {
      assume(scriptFileName.isDefined, s"no migration script for [$dialect]")

      val persistenceId = nextPid(nextEntityType())
      store.upsertObject(persistenceId, 1L, "a1", "").futureValue

      // verify that the table has the old primary key
      insertSecondRow(persistenceId).futureValue shouldBe 1L
      r2dbcExecutor
        .updateOne("delete second row")(
          _.createStatement(s"DELETE FROM $legacyTable WHERE persistence_id = '$persistenceId' AND revision = 101"))
        .futureValue shouldBe 1L

      scriptStatements(scriptFileName.get).foreach(executeDdl)

      insertSecondRow(persistenceId).failed.futureValue shouldBe a[R2dbcDataIntegrityViolationException]
      store.upsertObject(persistenceId, 2L, "a2", "").futureValue
      store.getObject(persistenceId).futureValue shouldBe GetObjectResult(Some("a2"), 2L)
    }
  }
}

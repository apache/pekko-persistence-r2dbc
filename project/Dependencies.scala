/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

/*
 * Copyright (C) 2021 Lightbend Inc. <https://www.lightbend.com>
 */

import sbt._

object Dependencies {
  // the CI matrix in build-test.yml switches to these through the command aliases in build.sbt
  val Scala213 = "2.13.18"
  val Scala3 = "3.3.9"
  val Scala3Lts = "3.9.0"
  val Scala3Next = "3.10.0"
  // only tested, artifacts are published with Scala213 and Scala3
  val Scala3TestOnly = Seq(Scala3Lts, Scala3Next)
  val PekkoVersion = PekkoCoreDependency.version
  val PekkoVersionInDocs = PekkoCoreDependency.default.link
  val PekkoPersistenceJdbcVersion = PekkoPersistenceJdbcDependency.version
  val PekkoPersistenceR2dbcVersionInDocs = "current"
  val PekkoProjectionVersionInDocs = "current"
  val R2dbcMariadbVersion = "1.4.2"
  val R2dbcH2Version = "1.1.0.RELEASE"
  // the H2 version that r2dbc-h2 is built against
  val H2Version = "2.6.260"
  val OracleR2dbcVersion = "1.3.0"

  object Compile {
    val pekkoActorTyped = "org.apache.pekko" %% "pekko-actor-typed" % PekkoVersion
    val pekkoStream = "org.apache.pekko" %% "pekko-stream" % PekkoVersion
    val pekkoPersistence = "org.apache.pekko" %% "pekko-persistence-typed" % PekkoVersion
    val pekkoPersistenceQuery = "org.apache.pekko" %% "pekko-persistence-query" % PekkoVersion

    val r2dbcSpi = "io.r2dbc" % "r2dbc-spi" % "1.0.0.RELEASE"
    val r2dbcPool = "io.r2dbc" % "r2dbc-pool" % "1.0.3.RELEASE"
    val r2dbcPostgres = "org.postgresql" % "r2dbc-postgresql" % "1.1.4.RELEASE"
    val r2dbcMysql = "io.asyncer" % "r2dbc-mysql" % "1.4.3"
    val r2dbcMariadb = "org.mariadb" % "r2dbc-mariadb" % R2dbcMariadbVersion // ApacheV2
    val r2dbcH2 = "io.r2dbc" % "r2dbc-h2" % R2dbcH2Version // ApacheV2
    // UPL 1.0 or ApacheV2, but it depends on ojdbc11 (Oracle Free Use Terms and Conditions), so it is provided:
    // users add the driver themselves
    val r2dbcOracle = "com.oracle.database.r2dbc" % "oracle-r2dbc" % OracleR2dbcVersion
    val h2 = "com.h2database" % "h2" % H2Version // EPL 1.0 or MPL 2.0
  }

  object TestDeps {
    val pekkoActor = "org.apache.pekko" %% "pekko-actor" % PekkoVersion % Test
    val pekkoActorTyped = "org.apache.pekko" %% "pekko-actor-typed" % PekkoVersion % Test
    val pekkoActorTestkitTyped = "org.apache.pekko" %% "pekko-actor-testkit-typed" % PekkoVersion % Test
    val pekkoClusterTyped = "org.apache.pekko" %% "pekko-cluster-typed" % PekkoVersion % Test
    val pekkoJackson = "org.apache.pekko" %% "pekko-serialization-jackson" % PekkoVersion % Test
    val pekkoPersistence = "org.apache.pekko" %% "pekko-persistence" % PekkoVersion % Test
    val pekkoPersistenceQuery = "org.apache.pekko" %% "pekko-persistence-query" % PekkoVersion % Test
    val pekkoPersistenceTyped = "org.apache.pekko" %% "pekko-persistence-typed" % PekkoVersion % Test
    val pekkoPersistenceTck = "org.apache.pekko" %% "pekko-persistence-tck" % PekkoVersion % Test
    val pekkoProtobuf = "org.apache.pekko" %% "pekko-protobuf-v3" % PekkoVersion % Test
    val pekkoSlf4j = "org.apache.pekko" %% "pekko-slf4j" % PekkoVersion % Test
    val pekkoShardingTyped = "org.apache.pekko" %% "pekko-cluster-sharding-typed" % PekkoVersion % Test
    val pekkoStream = "org.apache.pekko" %% "pekko-stream" % PekkoVersion % Test
    val pekkoStreamTestkit = "org.apache.pekko" %% "pekko-stream-testkit" % PekkoVersion % Test
    val pekkoStreamTyped = "org.apache.pekko" %% "pekko-stream-typed" % PekkoVersion % Test
    val pekkoTestkit = "org.apache.pekko" %% "pekko-testkit" % PekkoVersion % Test

    val postgresql = "org.postgresql" % "postgresql" % "42.7.15" % Test
    val r2dbcProxy = "io.r2dbc" % "r2dbc-proxy" % "1.1.8.RELEASE" % Test // ApacheV2

    val logback = "ch.qos.logback" % "logback-classic" % "1.6.10" % Test
    val scalaTest = "org.scalatest" %% "scalatest" % "3.2.20" % Test
    val junit = "junit" % "junit" % "4.13.2" % Test
    val junitInterface = "com.github.sbt" % "junit-interface" % "0.13.3" % Test
  }

  import Compile._

  val core = Seq(
    pekkoPersistence,
    pekkoPersistenceQuery,
    r2dbcSpi,
    r2dbcPool,
    r2dbcPostgres % "provided,test",
    r2dbcMysql % "provided,test",
    r2dbcMariadb % "provided,test",
    r2dbcH2 % "provided,test",
    h2 % "provided,test",
    r2dbcOracle % "provided,test",
    TestDeps.pekkoPersistenceTck,
    TestDeps.pekkoStreamTestkit,
    TestDeps.pekkoStreamTyped,
    TestDeps.pekkoActorTestkitTyped,
    TestDeps.pekkoClusterTyped,
    TestDeps.pekkoJackson,
    TestDeps.logback,
    TestDeps.r2dbcProxy,
    TestDeps.scalaTest)

  val migration = Seq(
    "org.apache.pekko" %% "pekko-persistence-jdbc" % PekkoPersistenceJdbcVersion % Test,
    TestDeps.postgresql,
    TestDeps.logback,
    TestDeps.scalaTest)

  val docs = Seq(
    TestDeps.pekkoPersistenceTyped,
    TestDeps.pekkoShardingTyped,
    r2dbcPostgres % "provided,test")

  val pekkoTestDependencyOverrides = Seq(
    TestDeps.pekkoActor,
    TestDeps.pekkoActorTyped,
    TestDeps.pekkoActorTestkitTyped,
    TestDeps.pekkoJackson,
    TestDeps.pekkoPersistence,
    TestDeps.pekkoPersistenceQuery,
    TestDeps.pekkoProtobuf,
    TestDeps.pekkoSlf4j,
    TestDeps.pekkoStream,
    TestDeps.pekkoStreamTestkit,
    TestDeps.pekkoStreamTyped,
    TestDeps.pekkoTestkit)

}

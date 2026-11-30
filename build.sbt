/*
 * Licensed to the Apache Software Foundation (ASF) under one or more
 * license agreements; and to You under the Apache License, version 2.0:
 *
 *   https://www.apache.org/licenses/LICENSE-2.0
 *
 * This file is part of the Apache Pekko project, which was derived from Akka.
 */

import net.bzzt.reproduciblebuilds.ReproducibleBuildsPlugin.reproducibleBuildsCheckResolver
import sbt.Keys.parallelExecution

sourceDistName := "apache-pekko-persistence-r2dbc"
sourceDistIncubating := false

ThisBuild / resolvers += Resolver.ApacheMavenSnapshotsRepo
ThisBuild / reproducibleBuildsCheckResolver := Resolver.ApacheMavenStagingRepo

// Scala 2 inlining can retain stale method bodies during incremental compilation.
ThisBuild / pekkoInlineEnabled :=
  sys.props.get("pekko.scala2.optimizer").contains("true") && !sys.props.contains("pekko.no.inline")

ThisBuild / evictionErrorLevel := Level.Info
ThisBuild / javafmtFormatterCompatibleJavaVersion := 17
ThisBuild / javafmtSortImports := false
ThisBuild / javafmt / excludeFilter := new SimpleFileFilter(f =>
  f.getAbsolutePath.contains("/jdocs/"))

addCommandAlias("checkCodeStyle", "scalafmtCheckAll; scalafmtSbtCheck; javafmtCheckAll; +headerCheckAll")
addCommandAlias("applyCodeStyle", "+headerCreateAll; scalafmtAll; scalafmtSbt; javafmtAll")
// Scala version switches used by the CI matrix in build-test.yml
addCommandAlias("scala213", s"++${Dependencies.Scala213}")
addCommandAlias("scala3", s"++${Dependencies.Scala3}")
addCommandAlias("scala3Lts", s"++${Dependencies.Scala3Lts}")
addCommandAlias("scala3Next", s"++${Dependencies.Scala3Next}")

GlobalScope / parallelExecution := false
Global / concurrentRestrictions += Tags.limit(Tags.Test, 1)

inThisBuild(
  Seq(
    scmInfo := Some(
      ScmInfo(
        url("https://github.com/apache/pekko-persistence-r2dbc"),
        "https://github.com/apache/pekko-persistence-r2dbc.git")),
    startYear := Some(2022),
    developers += Developer(
      "contributors",
      "Contributors",
      "dev@pekko.apache.org",
      url("https://github.com/apache/pekko-persistence-r2dbc/graphs/contributors")),
    description := "An Apache Pekko Persistence implementation backed by SQL database with R2DBC",
    // add snapshot repo when Pekko version overridden
    resolvers ++=
      (if (System.getProperty("override.pekko.version") != null)
         Seq(Resolver.ApacheMavenSnapshotsRepo)
       else Seq.empty)))

lazy val dontPublish = Seq(publish / skip := true, Compile / publishArtifact := false)

lazy val root = (project in file("."))
  .disablePlugins(MimaPlugin)
  .settings(dontPublish)
  .settings(
    name := "pekko-persistence-r2dbc-root")
  .aggregate(core, migration, docs)

def suffixFileFilter(suffix: String): FileFilter = new SimpleFileFilter(f => f.getAbsolutePath.endsWith(suffix))

lazy val core = (project in file("core"))
  .enablePlugins(ReproducibleBuildsPlugin)
  .settings(
    name := "pekko-persistence-r2dbc",
    libraryDependencies ++= Dependencies.core,
    mimaPreviousArtifacts := {
      // no MiMa check for the test-only Scala 3 versions, there are no released artifacts built with them
      if (Dependencies.Scala3TestOnly.contains(scalaVersion.value))
        Set.empty
      else
        mimaPreviousArtifacts.value
    },
    // The PostgreSQL driver is only on the test runtime classpath for the dialects that use it, so that the tests of the
    // other dialects show that the plugin works without it. The test sources are still compiled with it.
    Test / fullClasspath := {
      val classpath = (Test / fullClasspath).value
      val dialect = sys.props.getOrElse("pekko.persistence.r2dbc.dialect", "postgres")
      def postgresOnly(module: ModuleID): Boolean =
        (module.organization == "org.postgresql" && module.name == "r2dbc-postgresql") ||
        module.organization == "com.ongres.scram" || module.organization == "com.ongres.stringprep"
      if (dialect == "postgres" || dialect == "yugabyte") classpath
      else classpath.filterNot(_.get(moduleID.key).exists(postgresOnly))
    })

lazy val migration = (project in file("migration"))
  .enablePlugins(ReproducibleBuildsPlugin)
  .settings(
    name := "pekko-persistence-r2dbc-migration",
    libraryDependencies ++= Dependencies.migration,
    dependencyOverrides ++= Dependencies.pekkoTestDependencyOverrides,
    Test / mainClass := Some("org.apache.pekko.persistence.r2dbc.migration.MigrationTool"),
    Test / run / fork := true,
    Test / run / javaOptions += "-Dlogback.configurationFile=logback-main.xml",
    mimaPreviousArtifacts := {
      CrossVersion.partialVersion(scalaVersion.value) match {
        case Some((3, _)) =>
          Set.empty
        case _ =>
          mimaPreviousArtifacts.value
      }
    })
  .dependsOn(core % "compile->compile;test->test")

lazy val docs = project
  .in(file("docs"))
  .enablePlugins(PekkoParadoxPlugin, ParadoxSitePlugin, ScalaUnidocPlugin)
  .disablePlugins(MimaPlugin)
  .dependsOn(core, migration)
  .settings(dontPublish)
  .settings(
    name := "Apache Pekko Persistence R2DBC",
    libraryDependencies ++= Dependencies.docs,
    Global / excludeLintKeys += previewPath,
    previewPath := (Paradox / siteSubdirName).value,
    Paradox / siteSubdirName := s"docs/pekko-persistence-r2dbc/${projectInfoVersion.value}",
    pekkoParadoxGithub := Some("https://github.com/apache/pekko-persistence-r2dbc"),
    paradoxGroups := Map("Language" -> Seq("Java", "Scala")),
    Global / pekkoParadoxIncubatorNotice := None,
    Compile / paradoxProperties ++= Map(
      "project.url" -> "https://pekko.apache.org/docs/pekko-persistence-r2dbc/current/",
      "canonical.base_url" -> "https://pekko.apache.org/docs/pekko-persistence-r2dbc/current",
      "pekko.version" -> Dependencies.PekkoVersion,
      "r2dbc-mariadb.version" -> Dependencies.R2dbcMariadbVersion,
      "h2.version" -> Dependencies.H2Version,
      "r2dbc-h2.version" -> Dependencies.R2dbcH2Version,
      "oracle-r2dbc.version" -> Dependencies.OracleR2dbcVersion,
      "scala.version" -> scalaVersion.value,
      "scala.binary.version" -> scalaBinaryVersion.value,
      "extref.pekko.base_url" -> s"https://pekko.apache.org/docs/pekko/${Dependencies.PekkoVersionInDocs}/%s",
      "extref.pekko-docs.base_url" -> s"https://pekko.apache.org/docs/pekko/${Dependencies.PekkoVersionInDocs}/%s",
      "extref.pekko-projection.base_url" ->
      s"https://pekko.apache.org/docs/pekko-projection/${Dependencies.PekkoProjectionVersionInDocs}/%s",
      "extref.java-docs.base_url" -> "https://docs.oracle.com/en/java/javase/11/%s",
      "scaladoc.scala.base_url" -> "https://www.scala-lang.org/api/current/",
      "scaladoc.org.apache.pekko.persistence.r2dbc.base_url" ->
      s"https://pekko.apache.org/api/pekko-persistence-r2dbc/${Dependencies.PekkoPersistenceR2dbcVersionInDocs}",
      "scaladoc.org.apache.pekko.projection.base_url" ->
      s"https://pekko.apache.org/api/pekko-projection/${Dependencies.PekkoProjectionVersionInDocs}",
      "scaladoc.org.apache.pekko.base_url" -> s"https://pekko.apache.org/api/pekko/${Dependencies.PekkoVersionInDocs}",
      "scaladoc.com.typesafe.config.base_url" -> "https://lightbend.github.io/config/latest/api/"),
    apidocRootPackage := "org.apache.pekko",
    Compile / paradoxMarkdownToHtml / sourceGenerators += Def.taskDyn {
      val targetFile = (Compile / paradox / sourceManaged).value / "license-report.md"

      (LocalRootProject / dumpLicenseReportAggregate).map { dir =>
        IO.copy(List(dir / "pekko-persistence-r2dbc-root-licenses.md" -> targetFile)).toList
      }
    }.taskValue)

// Enable SemanticDB only for import organization, not for ordinary builds.
addCommandAlias("sortImports", ";scalafixEnable; scalafixAll OrganizeImports; scalafmtAll")

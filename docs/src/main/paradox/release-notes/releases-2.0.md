<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  contributor license agreements. See the NOTICE file distributed with
  this work for additional information regarding copyright ownership.
  The ASF licenses this file to You under the Apache License, Version 2.0
  (the "License"); you may not use this file except in compliance with
  the License. You may obtain a copy of the License at

     http://www.apache.org/licenses/LICENSE-2.0

  Unless required by applicable law or agreed to in writing, software
  distributed under the License is distributed on an "AS IS" BASIS,
  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
  See the License for the specific language governing permissions and
  limitations under the License.
-->

# Release Notes (2.0.x)

Apache Pekko Persistence R2DBC 2.0.x releases support Java 17 and above.

## 2.0.0

Release notes for Apache Pekko Persistence R2DBC 2.0.0. See the GitHub Milestones for [2.0.0-M1](https://github.com/apache/pekko-persistence-r2dbc/milestone/4?closed=1) and [2.0.0-M2](https://github.com/apache/pekko-persistence-r2dbc/milestone/7?closed=1) for a fuller list of changes.

This release requires Pekko 2.1.0 or later. It does not work with Pekko 2.0.x, because the Durable State store implements an API that was added in Pekko 2.1.0.

This is the first full release of the 2.x series. These notes include the changes that were released in the 2.0.0-M1 milestone release. Some of the bug fixes are for features that were first available in 2.0.0-M1.

### Upgrade Notes

See @ref:[Upgrading from 1.x to 2.0.0](../migration-guides.md#upgrading-from-1-x-to-2-0-0) in the migration guide for more details.

* Pekko 2.1.0 is the new minimum Pekko version. Update all the Pekko core modules that you use to the same version
* Java 17 is the new minimum JRE version
* Scala 2.12 support dropped
* pekko-projection-r2dbc has been moved to [Pekko Projection repo](https://github.com/apache/pekko-projection). The DDL scripts for the projection tables are no longer included here
* MySQL sessions now use UTC instead of the time zone of the server. Timestamps written by earlier versions may need to be corrected before upgrading, see the @ref:[migration guide](../migration-guides.md#mysql-time-zone-in-2-0-0) ([PR537](https://github.com/apache/pekko-persistence-r2dbc/pull/537), [PR611](https://github.com/apache/pekko-persistence-r2dbc/pull/611))
* MySQL tags are now stored as JSON arrays. Tags that were stored by 1.x must be converted before upgrading, otherwise queries that read them fail, see the @ref:[migration guide](../migration-guides.md#mysql-tags)
* Deleting a Durable State with a revision now keeps a row with the revision, instead of removing the row, see the @ref:[migration guide](../migration-guides.md#deleting-durable-state) ([PR304](https://github.com/apache/pekko-persistence-r2dbc/pull/304))
* The primary key of the `durable_state` table is now `persistence_id`, instead of `persistence_id, revision`. Changing it in existing tables is recommended, with the scripts in `ddl-scripts/migration/2.0`, see the @ref:[migration guide](../migration-guides.md#durable-state-primary-key-in-2-0-0) ([PR629](https://github.com/apache/pekko-persistence-r2dbc/pull/629))
* `journal.publish-events` is now on by default, see the @ref:[migration guide](../migration-guides.md#publishing-of-events-is-enabled-by-default) ([PR353](https://github.com/apache/pekko-persistence-r2dbc/pull/353))
* Database connections are now closed if a call takes longer than the new `close-calls-exceeding` setting, which is 20 seconds by default ([PR457](https://github.com/apache/pekko-persistence-r2dbc/pull/457), [PR460](https://github.com/apache/pekko-persistence-r2dbc/pull/460))
* Events that were persisted as `FilteredPayload` are now returned by the slice queries, and published to running queries, as envelopes that are marked as filtered and have no event ([PR510](https://github.com/apache/pekko-persistence-r2dbc/pull/510), [PR511](https://github.com/apache/pekko-persistence-r2dbc/pull/511))
* If you are upgrading from 2.0.0-M1: the `javadsl.R2dbcSession` API now uses Java types instead of Scala types ([PR512](https://github.com/apache/pekko-persistence-r2dbc/pull/512), [PR545](https://github.com/apache/pekko-persistence-r2dbc/pull/545))

### Additions

* Brought up to date with akka-persistence-r2dbc 1.1.0. This includes @ref:[JSON payloads with PostgreSQL](../postgres_json.md), and custom tables, additional columns and change handlers for @ref:[Durable State](../durable-state-store.md)
* Support for @ref:[H2](../getting-started.md#h2) ([PR517](https://github.com/apache/pekko-persistence-r2dbc/pull/517))
* Support for @ref:[MariaDB](../getting-started.md#mariadb) ([PR534](https://github.com/apache/pekko-persistence-r2dbc/pull/534))
* Support for @ref:[Oracle Database](../getting-started.md#oracle) 23ai or later. The Oracle driver is not included as a dependency ([PR532](https://github.com/apache/pekko-persistence-r2dbc/pull/532))
* Change events of Durable State can be written to the event journal, in the same transaction as the state change, with a `ChangeEventHandler` in the `DurableStateBehavior`. See @ref:[Change events](../durable-state-store.md#change-events) ([PR617](https://github.com/apache/pekko-persistence-r2dbc/pull/617))
* @ref:[Snapshots as starting points](../query.md#eventsbyslicesstartingfromsnapshots) for the `eventsBySlices` and `eventsByPersistenceId` queries. This is disabled by default and needs changes to the `snapshot` table, see the @ref:[migration guide](../migration-guides.md#eventsBySlicesStartingFromSnapshots) ([PR515](https://github.com/apache/pekko-persistence-r2dbc/pull/515))
* An optional @ref:[batched journal](../journal.md#batched-journal), which writes concurrent requests of different persistence ids in one transaction. This is experimental ([PR489](https://github.com/apache/pekko-persistence-r2dbc/pull/489), [PR550](https://github.com/apache/pekko-persistence-r2dbc/pull/550), [PR564](https://github.com/apache/pekko-persistence-r2dbc/pull/564))
* @ref:[Database cleanup tools](../cleanup.md): `EventSourcedCleanup` and `DurableStateCleanup`. Events are deleted in batches ([PR360](https://github.com/apache/pekko-persistence-r2dbc/pull/360))
* `EventSourcedCleanup` can @ref:[delete events before a timestamp](../cleanup.md) ([PR616](https://github.com/apache/pekko-persistence-r2dbc/pull/616))
* `currentPersistenceIds` queries for an entity type, in `R2dbcReadJournal` and `R2dbcDurableStateStore` ([PR359](https://github.com/apache/pekko-persistence-r2dbc/pull/359))
* Publishing of events is enabled and disabled dynamically, depending on the throughput of the events, with the new `publish-events-dynamic` settings. See @ref:[Publish events for lower latency of eventsBySlices](../query.md#publish-events-for-lower-latency-of-eventsbyslices) ([PR353](https://github.com/apache/pekko-persistence-r2dbc/pull/353))
* New setting `journal.publish-events-number-of-topics`, to group the slices into fewer topics for the published events ([PR382](https://github.com/apache/pekko-persistence-r2dbc/pull/382))
* Client certificates for SSL connections can be configured with the new `ssl.cert`, `ssl.key` and `ssl.password` settings of the connection factory ([PR354](https://github.com/apache/pekko-persistence-r2dbc/pull/354))
* New setting `backtracking-progress-when-idle`, so that published events are not dropped by `eventsBySlices` queries after a quiet period. It is off by default, see @ref:[Backtracking progress when idle](../query.md#backtracking-progress-when-idle) ([PR608](https://github.com/apache/pekko-persistence-r2dbc/pull/608))

### Bug Fixes

* The first event that a node publishes for an entity type and slice range can now reach the `eventsBySlices` queries on other nodes. This is fixed in Pekko 2.1.0, see @ref:[Publish events for lower latency of eventsBySlices](../query.md#publish-events-for-lower-latency-of-eventsbyslices) ([PR585](https://github.com/apache/pekko-persistence-r2dbc/pull/585))
* Fix backtracking queries that stopped too early when events share a timestamp, which could cause missed events ([PR487](https://github.com/apache/pekko-persistence-r2dbc/pull/487))
* Release the connection to the pool when the first call on it fails ([PR488](https://github.com/apache/pekko-persistence-r2dbc/pull/488))
* Serve requests that wait for a connection while the connection pool is warmed up ([PR592](https://github.com/apache/pekko-persistence-r2dbc/pull/592))
* Don't require the PostgreSQL driver when another database is used ([PR561](https://github.com/apache/pekko-persistence-r2dbc/pull/561))
* Reject the first revision of a Durable State from a writer that didn't see the stored state, instead of storing a second row for the persistence id ([PR629](https://github.com/apache/pekko-persistence-r2dbc/pull/629))
* Don't call the `ChangeHandler` of Durable State when the change is rejected because of an unexpected revision ([PR615](https://github.com/apache/pekko-persistence-r2dbc/pull/615))
* Use the configured custom tables in Durable State by slice queries ([PR603](https://github.com/apache/pekko-persistence-r2dbc/pull/603))
* Match entity type names that contain `_` or `%` literally in persistence id queries ([PR599](https://github.com/apache/pekko-persistence-r2dbc/pull/599))
* Fix storing filtered events, and deleting events in batches, when the journal payload column type is JSON or JSONB ([PR597](https://github.com/apache/pekko-persistence-r2dbc/pull/597), [PR598](https://github.com/apache/pekko-persistence-r2dbc/pull/598))
* Keep serialized filtered events marked as filtered when they are published to running queries ([PR606](https://github.com/apache/pekko-persistence-r2dbc/pull/606))
* Fix tags that contain control characters with MySQL ([PR551](https://github.com/apache/pekko-persistence-r2dbc/pull/551))
* Include the tags in the events that are published to running queries ([PR376](https://github.com/apache/pekko-persistence-r2dbc/pull/376))
* Truncate the timestamps to microseconds, so that a published event has the same timestamp as the event that is read from the database ([PR373](https://github.com/apache/pekko-persistence-r2dbc/pull/373))
* Return the total update count from batch updates ([PR604](https://github.com/apache/pekko-persistence-r2dbc/pull/604))
* Don't log every database call when `log-db-calls-exceeding` is off ([PR522](https://github.com/apache/pekko-persistence-r2dbc/pull/522))
* Parse the settings independently of the default locale of the JVM ([PR425](https://github.com/apache/pekko-persistence-r2dbc/pull/425))

### Changes

* Store a `SerializedEvent` with its own serializer id and manifest, without serializing it again ([PR552](https://github.com/apache/pekko-persistence-r2dbc/pull/552))
* Reduce periodic latency spikes of the slice queries ([PR307](https://github.com/apache/pekko-persistence-r2dbc/pull/307))

### Dependency Upgrades

* r2dbc-pool 1.0.3.RELEASE
* r2dbc-postgresql 1.1.4.RELEASE
* r2dbc-mysql 1.4.3
* Scala 2.13.18
* Scala 3.3.9

Many of the other changes are also ports of changes in akka-persistence-r2dbc releases up to 1.2.1, which have become available under the Apache License, version 2.0.

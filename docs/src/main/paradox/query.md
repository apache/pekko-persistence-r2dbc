<!--
  Licensed to the Apache Software Foundation (ASF) under one or more
  license agreements; and to You under the Apache License, version 2.0:

    https://www.apache.org/licenses/LICENSE-2.0

  This file is part of the Apache Pekko project, which was derived from Akka.
-->

# Query Plugin

## Event sourced queries

@apidoc[R2dbcReadJournal] implements the following @extref:[Persistence Queries](pekko:persistence-query.html):

* `eventsByPersistenceId`, `currentEventsByPersistenceId`
* `eventsBySlices`, `currentEventsBySlices`
* `currentPersistenceIds` 

Accessing the `R2dbcReadJournal`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #readJournalFor } 

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #readJournalFor } 

### eventsByPersistenceId

The `eventsByPersistenceId` and `currentEventsByPersistenceId` queries are useful for retrieving events for a single entity
with a given persistence id.

Example of `currentEventsByPersistenceId`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #currentEventsByPersistenceId }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #currentEventsByPersistenceId }

### eventsByPersistenceIdStartingFromSnapshot

Same as `eventsByPersistenceId` but with the purpose to use snapshot as starting point and thereby reducing number of
events that have to be loaded.

First it tries to load the snapshot, if any, with sequence number within the given `fromSequenceNr` and
`toSequenceNr` (inclusive) range. There is at most one snapshot per persistenceId. The snapshot is transformed to
an event with the given `transformSnapshot` function.

After emitting the snapshot event the ordinary events with sequence numbers after the snapshots are emitted.

Example of `currentEventsByPersistenceIdStartingFromSnapshot`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #currentEventsByPersistenceIdStartingFromSnapshot }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #currentEventsByPersistenceIdStartingFromSnapshot }

To use `eventsByPersistenceIdStartingFromSnapshot` or `currentEventsByPersistenceIdStartingFromSnapshot` you must
follow the instructions in the @ref:[migration guide](migration-guides.md#eventsBySlicesStartingFromSnapshots) and
enable configuration:

```hocon
pekko.persistence.r2dbc.query.start-from-snapshot.enabled = true
```

### eventsBySlices

The `eventsBySlices` and `currentEventsBySlices` queries are useful for retrieving all events for a given entity type.
`eventsBySlices` should be used via Pekko Projection.

@@@ note

This has historically been done with `eventsByTag` but the R2DBC plugin is instead providing `eventsBySlices`
as an improved solution.

The usage of `eventsByTag` for Projections has the drawback that the number of tags must be decided
up-front and can't easily be changed afterwards. Starting with too many tags means much overhead since
many projection instances would be running on each node in a small Pekko Cluster. Each projection instance
polling the database periodically. Starting with too few tags means that it can't be scaled later to more
Pekko nodes.

With `eventsBySlices` more Projection instances can be added when needed and still reuse the offsets
for the previous slice distributions.

@@@

A slice is deterministically defined based on the persistence id. The purpose is to evenly distribute all
persistence ids over the slices. The `eventsBySlices` query is for a range of the slices. For example if
using 1024 slices and running 4 Projection instances the slice ranges would be 0-255, 256-511, 512-767, 768-1023.
Changing to 8 slice ranges means that the ranges would be 0-127, 128-255, 256-383, ..., 768-895, 896-1023.

Example of `currentEventsBySlices`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #currentEventsBySlices }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #currentEventsBySlices }

`eventsBySlices` should be used via @ref:[R2dbcProjection](projection.md), which will automatically handle the following
difficulties. When using `R2dbcProjection` the events will be delivered in sequence number order without duplicates.

The consumer can keep track of its current position in the event stream by storing the `offset` and restart the
query from a given `offset` after a crash/restart.

The offset is a `TimestampOffset` and it is based on the database `transaction_timestamp()` when the event was stored.
`transaction_timestamp()` is the time when the transaction started, not when it was committed. This means that a
"later" event may be visible first and when retrieving events after the previously seen timestamp we may miss some
events and emit event with a later sequence number for a persistence id without emitting all preceding events.
In distributed SQL databases there can also be clock skews for the database timestamps. For that reason
`eventsBySlices` will perform additional backtracking queries to catch missed events. Events from backtracking
will typically be duplicates of previously emitted events. It's the responsibility of the consumer to filter
duplicates and make sure that events are processed in exact sequence number order for each persistence id.
Such deduplication is provided by the R2DBC Projection.

Events emitted by the backtracking don't contain the event payload (`EventBySliceEnvelope.event` is None) and the
consumer can load the full `EventBySliceEnvelope` with [[R2dbcReadJournal.loadEnvelope]].

The events will be emitted in the timestamp order with the caveat of duplicate events as described above. Events
with the same timestamp are ordered by sequence number.

`currentEventsBySlices` doesn't perform these backtracking queries and will not emit duplicates and the
event payload is always full loaded.

### eventsBySlicesStartingFromSnapshots

Same as `eventsBySlices` but with the purpose to use snapshots as starting points and thereby reducing number of
events that have to be loaded. This can be useful if the consumer start from zero without any previously processed
offset or if it has been disconnected for a long while and its offset is far behind.

First it loads all snapshots with timestamps greater than or equal to the offset timestamp. There is at most one
snapshot per persistenceId. The snapshots are transformed to events with the given `transformSnapshot` function.

After emitting the snapshot events the ordinary events with sequence numbers after the snapshots are emitted.
The events are still read from the given offset, because entities that have no snapshot can have events with
timestamps before the snapshots, but the events before the snapshots are not emitted. The benefit is that the
consumer doesn't have to process the events before the snapshots, not that fewer events are read from the database.

The snapshot events are emitted before the ordinary events, and those can have earlier timestamps than the snapshots.
By default, the offsets of the emitted envelopes are therefore not increasing. A consumer that stores the offsets, and that is
restarted before it has processed all the events after the snapshots, may resume from an offset after events that
it hasn't seen yet. Run the query until it has caught up, for example with `currentEventsBySlicesStartingFromSnapshots`,
before relying on the stored offsets.

Example of `currentEventsBySlicesStartingFromSnapshots`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #currentEventsBySlicesStartingFromSnapshots }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #currentEventsBySlicesStartingFromSnapshots }

To use `eventsBySlicesStartingFromSnapshots` or `currentEventsBySlicesStartingFromSnapshots` you must follow
the instructions in the @ref:[migration guide](migration-guides.md#eventsBySlicesStartingFromSnapshots) and enable
configuration:

```hocon
pekko.persistence.r2dbc.query.start-from-snapshot.enabled = true
```

Local R2DBC consumers can opt in to deferring offsets during the snapshot phase of these two slice queries:

```hocon
pekko.persistence.r2dbc.query.start-from-snapshot.defer-slice-offsets = true
```

With this option, each snapshot envelope retains the **input checkpoint's timestamp and seen map** (the zero
checkpoint for `NoOffset`). Its event timestamp still identifies the time of the original snapshot event.
For example, consider a consumer that starts at A:1, processes sequentially, and saves offsets after processing.
If it receives snapshot A:2 before an older, already-stored event B:1 and stops after A:2, it resumes from A:1
rather than the timestamp of A:2. B:1 remains reachable.
Snapshots can be emitted again, including after saving an ordinary event's offset if its timestamp precedes
a snapshot. A consumer must not discard distinct snapshots just because their offsets are equal. Snapshots can
also be replaced between runs.

After the snapshot phase the normal database event offsets apply. Live backtracking can still yield older offsets
or duplicates. This option does not rewind an already-advanced checkpoint or restore deleted history.
It is not an end-to-end guarantee for projections or gRPC; do not enable it on a read journal used by a gRPC producer
with the current wire format.

The opted-in live snapshot slice query polls the database instead of merging published events, so new events can
take longer to appear. Ordinary `eventsBySlices` and the persistence-id APIs are unaffected. With the default
setting, events published via `journal.publish-events` are not filtered by the snapshots, so an event with a
sequence number at or before a snapshot may in rare cases be emitted. Such duplicates must be handled downstream.

## Publish events for lower latency of eventsBySlices

The `eventsBySlices` query polls the database periodically to find new events. By default, this interval is a
few seconds, see `pekko.persistence.r2dbc.query.refresh-interval` in the @ref:[Configuration](#configuration).
This interval can be reduced for lower latency, with the drawback of querying the database more frequently.

To reduce the latency there is a feature that will publish the events within the Pekko Cluster. Running
`eventsBySlices` will subscribe to the events and emit them directly without waiting for next query poll.
The tradeoff is that more CPU and network resources are used. The events must still be retrieved from the database,
but at a lower polling frequency, because delivery of published messages are not guaranteed.

This feature is enabled by default and it will measure the throughput and automatically disable/enable if
the exponentially weighted moving average of measured throughput exceeds the configured threshold.

```
pekko.persistence.r2dbc.publish-events-dynamic.throughput-threshold = 300
```

Disable publishing of events with configuration:

```
pekko.persistence.r2dbc.journal.publish-events = off
```

If you use many queries or Projection instances you should consider adjusting the `pekko.persistence.r2dbc.journal.publish-events-number-of-topics` configuration, see @ref:[Configuration](#configuration).

### Published events and backtracking

A published event is only emitted if it is not too far ahead of what the backtracking queries have read. It is
dropped if its timestamp is more than `pekko.persistence.r2dbc.query.backtracking.window` after the backtracking
position, and it is then emitted later by the database query, like any event that wasn't received via pub-sub.
This makes sure that the consumer doesn't move its offset far ahead of events that backtracking may still find.

The backtracking position is the timestamp of the latest event from backtracking. It doesn't move when there are
no new events. After an idle period that is longer than the backtracking window the published events are therefore
dropped, until backtracking has emitted a new event. After starting a query there is no backtracking position, and
all published events are dropped, until backtracking has emitted a first event. No events are lost by this, the
dropped events are emitted by the database query. Their latency is that of the database query: an event is read
once it is older than `pekko.persistence.r2dbc.query.behind-current-time`, by the next query, and the queries run
with the `refresh-interval` when there are no new events.

#### Backtracking progress when idle

To not drop the published events after an idle period, and after a start, you can enable:

```hocon
pekko.persistence.r2dbc.query.backtracking-progress-when-idle = on
```

It is disabled by default. When it is enabled the backtracking position also moves forward when there are no new
events: when the query has read all events, the backtracking queries also read up to the current
database time minus `pekko.persistence.r2dbc.query.backtracking.behind-current-time`, and that time becomes the
backtracking position. Published events are therefore also emitted directly after an idle period that is longer than
the backtracking window. To know the current database time, the time is read from the database with one additional
small query before each such round of backtracking queries, which is at most once per `refresh-interval`.

Those backtracking queries read further than the database query has read. If
`pekko.persistence.r2dbc.query.behind-current-time` is larger than
`pekko.persistence.r2dbc.query.backtracking.behind-current-time` they can emit an event from backtracking, without
payload, before the database query emits it, and repeatedly until the database query has emitted it.

After starting a query there is no backtracking position until the first backtracking queries have completed.
Events that are published before that are dropped and emitted by the database query instead. Their latency is
that of the database query: an event is read once it is older than
`pekko.persistence.r2dbc.query.behind-current-time`, by the next query, and the queries run with the
`refresh-interval` when there are no new events.

* When starting from a stored offset, the backtracking queries run directly after the first database query,
  once the query has read all events.
* When starting without an offset, backtracking doesn't start until the query has read a first event from the
  database. In an empty journal, or for slices without any events, the events are emitted by the database query
  until then.

The backtracking position is how far the backtracking queries have read. It is not a guarantee that there are no
earlier events: an event from a transaction that is committed late was not visible to those queries. The
backtracking queries find such an event later, like before, because they keep reading from before the latest
event of the database query.

All of this only applies when backtracking is enabled.

## Durable state queries

@apidoc[R2dbcDurableStateStore] implements the following @extref:[Persistence Queries](pekko:durable-state/persistence-query.html):

* `getObject`
* `changesBySlices`, `currentChangesBySlices`
* `currentPersistenceIds`

Accessing the `R2dbcDurableStateStore`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #durableStateStoreFor }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #durableStateStoreFor }

### changesBySlices

The `changesBySlices` and `currentChangesBySlices` queries are useful for retrieving updates of the latest durable state
for a given entity type.

Example of `currentChangesBySlices`:

Java
:  @@snip [create](/docs/src/test/java/jdocs/home/query/QueryDocCompileOnly.java) { #currentChangesBySlices }

Scala
:  @@snip [create](/docs/src/test/scala/docs/home/query/QueryDocCompileOnly.scala) { #currentChangesBySlices }

The emitted `DurableStateChange` can be a `UpdatedDurableState` or `DeletedDurableState`.

It will emit an `UpdatedDurableState` when the durable state is updated. When the state is updated again another
`UpdatedDurableState` is emitted. It will always emit an `UpdatedDurableState` for the latest revision of the state,
but there is no guarantee that all intermediate changes are emitted if the state is updated several times. Note that
`UpdatedDurableState` contains the full current state, and it is not a delta from previous revision of state.

It will emit an `DeletedDurableState` when the durable state is deleted. When the state is updated again a new
`UpdatedDurableState` is emitted. There is no guarantee that all intermediate changes are emitted if the state is
updated or deleted several times.

`changesBySlices` should be used via @ref:[R2dbcProjection](projection.md), which will automatically handle the similar difficulties
with duplicates as described for @ref[eventsBySlices](#eventsbyslices). When using `R2dbcProjection` the changes
will be delivered in revision number order without duplicates.

## Configuration

Query configuration is under `pekko.persistence.r2dbc.query`. Here's the default configuration values for the query plugin:

@@snip [reference.conf](/core/src/main/resources/reference.conf) { #query-settings }

The query plugin shares the connection pool as the rest of the plugin, see @ref:[Connection configuration](config.md#connection-configuration).


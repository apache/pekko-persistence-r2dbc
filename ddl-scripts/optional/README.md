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

# PostgreSQL pinned snapshots (experimental)

These optional objects are used only by the explicit PostgreSQL BYTEA bootstrap. Do not install them for the
standard read journal or substitute JSONB.

## Install

- Use a supported PostgreSQL release. The SQL-standard function body requires PostgreSQL 14 or later. This
  prototype was exercised on PostgreSQL 18.7.
- Use a write-capable primary. `SELECT FOR SHARE` and `SELECT FOR UPDATE` are not available during hot
  standby, so this opt-in path cannot use an ordinary read-only replica.
- Select the configured journal schema and install the SQL file once as a non-login, non-superuser owner.
  Use a trusted install-time search path and do not grant `CREATE` on the target schema to application roles.
  The ACK function binds the owner's actual tables at definition time and runs with a fixed
  `pg_catalog, pg_temp` search path. The script does not create roles or credentials.

## Configure roles

Use distinct existing database roles. The runtime role must not own the schema, inherit the owner or
provisioning role, or receive broad default table privileges.

This example uses the existing schema `pinbox` and assumes both runtime logins already have `CONNECT` on the
database. Use your deployment's schema, tables, roles, and search path. The provisioner must be able to read
the source snapshot, and the consumer must be able to read the retained journal. Grant application-specific
effect and retention-policy privileges separately.

```sql
GRANT USAGE ON SCHEMA pinbox TO provisioner, consumer;
GRANT SELECT ON snapshot TO provisioner;
GRANT SELECT ON event_journal TO consumer;
GRANT SELECT ON pinned_snapshot_generation, pinned_snapshot_generation_row TO provisioner, consumer;
GRANT INSERT (generation, entity_type, min_slice, max_slice, event_start, event_start_pid, event_start_seq,
              standalone_owner), UPDATE (total) ON pinned_snapshot_generation TO provisioner;
GRANT INSERT (generation, ordinal, slice, persistence_id, seq_nr, db_timestamp, write_timestamp, snapshot,
              ser_id, ser_manifest, tags, meta_payload, meta_ser_id, meta_ser_manifest)
  ON pinned_snapshot_generation_row TO provisioner;
GRANT UPDATE (lock_anchor) ON pinned_snapshot_generation TO consumer;
GRANT EXECUTE ON FUNCTION pinned_snapshot_ack(UUID, VARCHAR, BIGINT, VARCHAR) TO consumer;
```

## Create and read a generation

Use the existing create operation and the provisioning role to allocate a fresh UUID and freeze its
snapshot rows in one transaction. Later inserts cannot add coverage to an existing generation: the
insert-only role cannot supply the captured transaction ID, and the foreign key checks the default against
the generation.

A missing generation stops a reader; it is not treated as empty. Journal page and count operations take a
shared lock on the generation row in the same transaction as the query. The extra database work applies
only to the opt-in path. PostgreSQL requires `UPDATE` privilege on at least one column to lock a row:
the consumer can name only `lock_anchor`, which a `CHECK` constraint keeps false.

## Acknowledge a snapshot

The consumer cannot update progress directly. The scoped ACK operation checks the next ordinal, PID,
sequence number, and standalone owner: it cannot jump forward or rewind. It validates the next identity,
not the contents of an application effect. A consumer entrusted to handle or skip rows can explicitly ACK
each valid identity, so do not give this grant to untrusted applications.

A rejected direct ACK fails the returned `Future`. Propagate that failure to the transaction owner so
the associated effects roll back. A callback must finish all work on the supplied transaction before
completing its `Future`. Never retain a JDBC/R2DBC statement or the handle, or start untracked work.
Revoking a handle does not cancel arbitrary raw work scheduled by application code.

A standalone step blocks new executions through the handle on cancellation or step timeout. It does
not wait for an idle application callback, but it waits for admitted SQL (including the acknowledgement)
before returning a failure to the executor for rollback. This is not a hard bound on cleanup. The
executor's independent `close-calls-exceeding` timer starts before the transaction and may force-close
the connection first. Operations started directly on raw statements are outside this guarantee.

## Isolate copied data

A standalone owner identifies an application scope, not a database principal. Scope each deployment to one
trusted data domain. Frozen snapshots are as sensitive as the source snapshots. Copied data does not
automatically inherit source row-level policies, deletion, or backup policy. Use separate schemas and
credentials for separate domains and do not grant broader access to copied data.

## Retain and retire generations

There is no automatic reclamation. Each generation stores a copy of every selected snapshot and its
metadata, plus primary and unique indexes and WAL. Record and budget the number and size of generations.
Keep both payload and coverage while any running or restartable consumer refers to the generation, even
after the final ACK.

- Neither application role should be able to delete, truncate, or replace a generation. Deleting
  individual coverage rows is unsupported. Do not give application roles piecemeal cleanup or direct
  reset/reuse privileges.
- Before removing the optional tables or retiring an identity, quiesce every reader and invalidate all
  corresponding checkpoints. To retire a generation, a privileged administrator must lock the header
  `FOR UPDATE` first, then remove the rows and header in the same transaction. Never reuse a generation UUID.

An owner acting outside this contract can invalidate the history. The application cannot recover
arbitrarily deleted uncovered journal events or guarantee inclusion of unbounded late commits. A retention
permit is not a substitute for an actual retention policy.

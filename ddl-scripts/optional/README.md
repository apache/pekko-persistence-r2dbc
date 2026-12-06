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

Only the explicit PostgreSQL BYTEA bootstrap uses these objects. Do not install them for the standard read journal, and do not substitute JSONB. PostgreSQL 14 is the minimum for the SQL-standard function body; use a PostgreSQL release that is still supported. This prototype was exercised on PostgreSQL 18.7. Select the configured journal schema before installing the SQL file once, as a non-login, non-superuser owner. The target schema must not grant CREATE to application roles; use a trusted install-time search path. The ACK function binds the owner's real tables at definition time, and runs with a fixed pg_catalog, pg_temp search path. No credentials or roles are created by this script.

Use a write-capable PostgreSQL primary; SELECT FOR SHARE and SELECT FOR UPDATE are not available during hot standby. Ordinary read-only replicas are not valid targets for this opt-in path. Use distinct existing database roles. The runtime role must not own the schema, inherit the owner or provisioning role, or receive default broad table privileges. In the example below, change role names and schema search path for the deployment. This example uses the existing schema pinbox and assumes the two runtime logins already have CONNECT on the database; use your actual schema, tables, and roles. Provisioner needs to read the source snapshot; consumer needs the retained journal. Grant the application-specific effect and retention-policy privileges separately.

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

Provision a fresh UUID and its frozen snapshot rows in one transaction, using the existing create operation and the provisioning role. A later insert cannot add coverage to an already-created generation: the insert-only role cannot provide the captured transaction ID, and the foreign key checks the default against the generation. The runtime role does not have UPDATE on progress. It may execute the scoped, next-ordinal ACK operation; it cannot jump, rewind, or supply the wrong PID, sequence number, or standalone owner. PostgreSQL requires UPDATE on at least one column for a row lock. Only the constant-false, CHECK-protected lock_anchor may be named by this role. The database validates the next identity, not the contents of an application effect: a consumer entrusted to handle or skip a row can still explicitly ACK each valid identity. A rejected direct ACK fails the returned Future; the caller must propagate that failure to the owner of the transaction for its associated effects to roll back. Do not give untrusted applications that grant. Neither role should be able to delete, truncate, or replace a generation. A missing generation stops a reader; it is not an empty generation. The journal-page and count operations use a shared lock on that generation row in the same transaction as the query. This introduces extra database work only on the opt-in path.

A standalone owner identifies an application scope, not a database principal. Scope a deployment to a single trusted data domain. Access to frozen snapshots is as sensitive as access to the source snapshots themselves: copied data does not automatically inherit source row-level policies, deletion or backup policy. Use separate schemas and credentials for separate domains; do not grant access to copied data more broadly.

There is no automatic reclamation. The database stores one copy of every selected snapshot and its metadata, plus primary and unique indexes and WAL. Record and budget the number and size of generations. Keep payload **and coverage** while any running or restartable consumer refers to the generation, including after the final snapshot acknowledgement. Quiesce every reader and invalidate all corresponding checkpoints before removing the optional tables or retiring an identity. If a privileged administrator retires a generation, lock that header FOR UPDATE first and remove its rows and its header in the same transaction. Deleting individual coverage rows is unsupported. Do not grant piecemeal cleanup or direct reset/reuse to application roles. Never reuse a generation UUID. An owner acting outside this contract can invalidate the history; the application cannot recover arbitrarily deleted uncovered journal events or guarantee inclusion of unbounded late commits. A retention permit is not a substitute for an actual retention policy. A callback must finish all work on its supplied transaction before completing its Future; never retain a JDBC/R2DBC statement, the handle, or start untracked work. Revoking a handle does not cancel arbitrary raw work scheduled by application code.

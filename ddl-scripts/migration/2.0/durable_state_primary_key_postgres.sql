-- Licensed to the Apache Software Foundation (ASF) under one or more
-- contributor license agreements. See the NOTICE file distributed with
-- this work for additional information regarding copyright ownership.
-- The ASF licenses this file to You under the Apache License, Version 2.0
-- (the "License"); you may not use this file except in compliance with
-- the License. You may obtain a copy of the License at
--
--    http://www.apache.org/licenses/LICENSE-2.0
--
-- Unless required by applicable law or agreed to in writing, software
-- distributed under the License is distributed on an "AS IS" BASIS,
-- WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
-- See the License for the specific language governing permissions and
-- limitations under the License.

-- Changes the primary key of the durable_state table from (persistence_id, revision) to persistence_id, so that there
-- can't be more than one row for a persistence id. See the migration guide.
-- Run it for each table if you have configured a custom-table.
--
-- It fails if there already is more than one row for a persistence id. Check that first, this must not return any rows:
-- SELECT persistence_id, COUNT(*) FROM durable_state GROUP BY persistence_id HAVING COUNT(*) > 1
--
-- Use this for both the BYTEA and the JSONB schema. The index is created without blocking writes, and can't be created
-- in a transaction. If creating it fails, drop the invalid durable_state_persistence_id_idx before trying again.

CREATE UNIQUE INDEX CONCURRENTLY durable_state_persistence_id_idx ON durable_state(persistence_id);

-- renames the index to durable_state_pkey
ALTER TABLE durable_state
  DROP CONSTRAINT durable_state_pkey,
  ADD CONSTRAINT durable_state_pkey PRIMARY KEY USING INDEX durable_state_persistence_id_idx;

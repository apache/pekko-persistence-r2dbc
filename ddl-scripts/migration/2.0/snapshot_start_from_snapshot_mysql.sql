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

-- Adds the snapshot columns and index that are needed by the queries that use snapshots as starting points
-- (eventsBySlicesStartingFromSnapshots, eventsByPersistenceIdStartingFromSnapshot and their current variants).
-- See the migration guide for a rolling update procedure.

ALTER TABLE snapshot ADD COLUMN db_timestamp TIMESTAMP(6), ADD COLUMN tags JSON;

-- populate the new columns from the corresponding events
UPDATE snapshot s JOIN event_journal e
  ON s.persistence_id = e.persistence_id AND s.seq_nr = e.seq_nr AND e.deleted = false
  SET s.db_timestamp = e.db_timestamp, s.tags = e.tags;

-- snapshots without a matching event, for example because the events were deleted, get the snapshot's write timestamp,
-- like the snapshot plugin does when it doesn't find the event
UPDATE snapshot SET db_timestamp = FROM_UNIXTIME(write_timestamp / 1000) WHERE db_timestamp IS NULL;

CREATE INDEX snapshot_slice_idx ON snapshot(slice, entity_type, db_timestamp);

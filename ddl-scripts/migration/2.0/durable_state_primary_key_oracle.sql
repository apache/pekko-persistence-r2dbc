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
-- Stop the applications that write to the table first, because it has no primary key between the two statements.

ALTER TABLE durable_state DROP PRIMARY KEY;

ALTER TABLE durable_state ADD PRIMARY KEY(persistence_id);

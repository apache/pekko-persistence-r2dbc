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

-- Optional PostgreSQL BYTEA snapshot bootstrap, not part of the standard schema.
-- Install once, as the schema owner, with the target schema first in search_path.
-- Deliberately fail on pre-existing objects rather than trust a partially matching schema.
BEGIN;

CREATE TABLE pinned_snapshot_generation (
  generation UUID PRIMARY KEY,
  entity_type VARCHAR(255) NOT NULL,
  min_slice INTEGER NOT NULL,
  max_slice INTEGER NOT NULL,
  event_start TIMESTAMP WITH TIME ZONE NOT NULL,
  event_start_pid TEXT ARRAY NOT NULL,
  event_start_seq BIGINT ARRAY NOT NULL,
  standalone_owner VARCHAR(255),
  total BIGINT NOT NULL DEFAULT 0,
  acknowledged BIGINT NOT NULL DEFAULT 0,
  initialized_in xid8 NOT NULL DEFAULT pg_current_xact_id(),
  lock_anchor BOOLEAN NOT NULL DEFAULT FALSE CHECK (NOT lock_anchor),
  UNIQUE (generation, initialized_in),
  CHECK (0 <= min_slice AND min_slice <= max_slice),
  CHECK (cardinality(event_start_pid) = cardinality(event_start_seq)),
  CHECK (0 <= acknowledged AND acknowledged <= total)
);

CREATE TABLE pinned_snapshot_generation_row (
  generation UUID NOT NULL,
  ordinal BIGINT NOT NULL CHECK (ordinal > 0),
  slice INTEGER NOT NULL,
  persistence_id VARCHAR(255) NOT NULL,
  seq_nr BIGINT NOT NULL,
  db_timestamp TIMESTAMP WITH TIME ZONE NOT NULL,
  write_timestamp BIGINT NOT NULL,
  snapshot BYTEA NOT NULL,
  ser_id INTEGER NOT NULL,
  ser_manifest VARCHAR(255) NOT NULL,
  tags TEXT ARRAY,
  meta_ser_id INTEGER,
  meta_ser_manifest VARCHAR(255),
  meta_payload BYTEA,
  initialized_in xid8 NOT NULL DEFAULT pg_current_xact_id(),
  PRIMARY KEY (generation, ordinal),
  UNIQUE (generation, persistence_id),
  FOREIGN KEY (generation, initialized_in)
    REFERENCES pinned_snapshot_generation (generation, initialized_in) ON DELETE RESTRICT
);

-- Even a provisioner cannot change the size of a frozen generation after the creating transaction.
CREATE FUNCTION pinned_snapshot_guard_size() RETURNS trigger
LANGUAGE plpgsql SET search_path = pg_catalog AS $body$
BEGIN
  IF NEW.total IS DISTINCT FROM OLD.total AND OLD.initialized_in <> pg_current_xact_id() THEN
    RAISE EXCEPTION 'Cannot change the size of a frozen snapshot generation' USING ERRCODE = '23514';
  END IF;
  RETURN NEW;
END
$body$;

CREATE TRIGGER pinned_snapshot_guard_size BEFORE UPDATE OF total ON pinned_snapshot_generation
  FOR EACH ROW EXECUTE FUNCTION pinned_snapshot_guard_size();

-- Table names in a SQL-standard body are bound to the installation schema at creation time.
-- At execution the routine admits only the single next, matching, scoped row.
CREATE FUNCTION pinned_snapshot_ack(expected_generation UUID, expected_pid VARCHAR,
                                   expected_seq BIGINT, expected_owner VARCHAR)
RETURNS BOOLEAN
LANGUAGE SQL SECURITY DEFINER SET search_path = pg_catalog, pg_temp
BEGIN ATOMIC
  UPDATE pinned_snapshot_generation AS g SET acknowledged = g.acknowledged + 1
    FROM pinned_snapshot_generation_row AS r
    WHERE g.generation = expected_generation
      AND r.generation = g.generation AND r.persistence_id = expected_pid AND r.seq_nr = expected_seq
      AND r.ordinal = g.acknowledged + 1 AND r.ordinal <= g.total
      AND g.standalone_owner IS NOT DISTINCT FROM expected_owner
    RETURNING TRUE;
END;

REVOKE ALL ON FUNCTION pinned_snapshot_ack(UUID, VARCHAR, BIGINT, VARCHAR) FROM PUBLIC;
REVOKE ALL ON pinned_snapshot_generation, pinned_snapshot_generation_row FROM PUBLIC;
REVOKE ALL ON FUNCTION pinned_snapshot_guard_size() FROM PUBLIC;
COMMIT;

-- Bootstrap Redshift catalog and system views for PostgreSQL 15
-- Provides metadata compatibility for BI and migration tooling (Flyway, Liquibase, dbt, DBeaver, Tableau)

-- 1. pg_table_def: inspect column definitions across tables
DROP VIEW IF EXISTS pg_catalog.pg_table_def CASCADE;
CREATE OR REPLACE VIEW pg_catalog.pg_table_def AS
SELECT
    n.nspname::name AS schemaname,
    c.relname::name AS tablename,
    a.attname::name AS "column",
    format_type(a.atttypid, a.atttypmod)::character varying(256) AS type,
    'none'::character varying(32) AS encoding,
    false::boolean AS distkey,
    0::integer AS sortkey,
    a.attnotnull::boolean AS notnull
FROM pg_catalog.pg_attribute a
JOIN pg_catalog.pg_class c ON a.attrelid = c.oid
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE a.attnum > 0
  AND NOT a.attisdropped
  AND c.relkind IN ('r', 'v', 'm', 'p')
  AND n.nspname NOT IN ('pg_toast');

-- 2. svv_table_info: table-level metadata and storage layout summary
DROP VIEW IF EXISTS pg_catalog.svv_table_info CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_table_info AS
SELECT
    current_database()::name AS "database",
    n.nspname::name AS "schema",
    c.oid::integer AS table_id,
    c.relname::name AS "table",
    'N'::character varying(1) AS encoded,
    'EVEN'::character varying(20) AS diststyle,
    NULL::character varying(128) AS sortkey1,
    0::integer AS max_varchar,
    'none'::character varying(32) AS sortkey1_enc,
    0::integer AS sortkey_num,
    1::bigint AS size,
    0.0000::numeric(10,4) AS pct_used,
    0::bigint AS empty,
    0.00::numeric(5,2) AS unsorted,
    0.00::numeric(5,2) AS stats_off,
    COALESCE(c.reltuples::bigint, 0::bigint)::numeric(38,0) AS tbl_rows,
    1.00::numeric(19,2) AS skew_sortkey1,
    1.00::numeric(19,2) AS skew_rows,
    COALESCE(c.reltuples::bigint, 0::bigint)::numeric(38,0) AS estimated_visible_rows,
    NULL::text AS risk_event,
    0.00::numeric(12,2) AS vacuum_sort_benefit,
    now()::timestamp without time zone AS create_time
FROM pg_catalog.pg_class c
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
WHERE c.relkind = 'r'
  AND n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast');

-- 3. svv_all_columns: all columns across database and schemas
DROP VIEW IF EXISTS pg_catalog.svv_all_columns CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_all_columns AS
SELECT
    current_database()::character varying(128) AS database_name,
    table_schema::character varying(128) AS schema_name,
    table_name::character varying(128) AS table_name,
    column_name::character varying(128) AS column_name,
    ordinal_position::integer AS ordinal_position,
    column_default::character varying(4000) AS column_default,
    is_nullable::character varying(3) AS is_nullable,
    data_type::character varying(128) AS data_type,
    character_maximum_length::integer AS character_maximum_length,
    numeric_precision::integer AS numeric_precision,
    numeric_scale::integer AS numeric_scale,
    NULL::character varying(256) AS remarks
FROM information_schema.columns;

-- 4. svv_tables: table catalog list
DROP VIEW IF EXISTS pg_catalog.svv_tables CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_tables AS
SELECT
    table_catalog::text AS table_catalog,
    table_schema::text AS table_schema,
    table_name::text AS table_name,
    table_type::text AS table_type,
    NULL::text AS remarks
FROM information_schema.tables;

-- 5. stv_tbl_perm: physical table persistence information
DROP VIEW IF EXISTS pg_catalog.stv_tbl_perm CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stv_tbl_perm AS
SELECT
    0::integer AS slice,
    c.oid::integer AS id,
    c.relname::character varying(72) AS name,
    COALESCE(c.reltuples::bigint, 0::bigint) AS rows,
    COALESCE(c.reltuples::bigint, 0::bigint) AS sorted_rows,
    CASE WHEN c.relpersistence = 't' THEN 1 ELSE 0 END::integer AS temp,
    d.oid::integer AS db_id,
    0::integer AS insert_pristine,
    0::integer AS delete_pristine,
    1::integer AS backup,
    0::integer AS dist_style,
    (pg_relation_size(c.oid) / 1048576)::integer AS block_count,
    0::bigint AS insert_prn,
    0::bigint AS delete_prn
FROM pg_catalog.pg_class c
CROSS JOIN (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database()) d
WHERE c.relkind = 'r';

-- 6. stl_load_errors: private autonomous writer, with per-session catalog visibility.
-- Keep raw input outside the public catalog and expose only the filtered view.
CREATE SCHEMA IF NOT EXISTS floci_internal;
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_catalog.pg_class
               WHERE oid = to_regclass('pg_catalog.stl_load_errors') AND relkind = 'r') THEN
        ALTER TABLE pg_catalog.stl_load_errors SET SCHEMA floci_internal;
        ALTER TABLE floci_internal.stl_load_errors RENAME TO copy_load_errors;
        REVOKE ALL ON TABLE floci_internal.copy_load_errors FROM PUBLIC;
    END IF;
END;
$$;
CREATE TABLE IF NOT EXISTS floci_internal.copy_load_errors (
    userid integer DEFAULT 1,
    slice integer DEFAULT 0,
    tbl integer DEFAULT 0,
    starttime timestamp without time zone DEFAULT now(),
    session integer DEFAULT 0,
    query integer DEFAULT 0,
    filename character varying(256),
    line_number bigint,
    colname character varying(127),
    type character varying(10),
    col_length character varying(10),
    position integer,
    raw_line character varying(1024),
    raw_field_value character varying(1024),
    err_code integer,
    err_reason character varying(100),
    is_partial integer DEFAULT 0,
    start_offset bigint DEFAULT 0,
    copy_job_id bigint DEFAULT 0
);
REVOKE ALL ON TABLE floci_internal.copy_load_errors FROM PUBLIC;
CREATE OR REPLACE VIEW pg_catalog.stl_load_errors WITH (security_barrier = true) AS
SELECT * FROM floci_internal.copy_load_errors
WHERE userid = (SELECT oid::integer FROM pg_catalog.pg_roles WHERE rolname = session_user)
   OR (SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = session_user);
REVOKE ALL ON TABLE pg_catalog.stl_load_errors FROM PUBLIC;
GRANT SELECT ON TABLE pg_catalog.stl_load_errors TO PUBLIC;

-- 7. svl_qlog: dynamic query execution log view
DROP VIEW IF EXISTS pg_catalog.svl_qlog CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svl_qlog AS
SELECT
    a.usesysid::integer AS userid,
    a.pid AS query,
    0::bigint AS xid,
    a.pid AS pid,
    COALESCE(a.query_start, now()) AS starttime,
    COALESCE(a.state_change, now()) AS endtime,
    COALESCE(EXTRACT(EPOCH FROM (COALESCE(a.state_change, now()) - a.query_start))::bigint * 1000000, 0::bigint) AS elapsed,
    0::integer AS aborted,
    0::integer AS insert_pristine,
    0::integer AS concurrency_scaling_status,
    0::integer AS source_query,
    'default'::character varying(320) AS label,
    SUBSTRING(COALESCE(a.query, ''), 1, 60)::character varying(60) AS substring,
    'Disabled'::text AS concurrency_scaling_status_txt,
    0::integer AS from_sp_call,
    0::integer AS insert_prn
FROM pg_catalog.pg_stat_activity a
WHERE a.query IS NOT NULL AND a.query != '';

-- 8. pg_user_info: user information view
DROP VIEW IF EXISTS pg_catalog.pg_user_info CASCADE;
CREATE OR REPLACE VIEW pg_catalog.pg_user_info AS
SELECT
    usename::name AS usename,
    usesysid::integer AS usesysid,
    usecreatedb::boolean AS usecreatedb,
    usesuper::boolean AS usesuper,
    false::boolean AS usecatupd,
    valuntil::timestamp without time zone AS valuntil,
    NULL::text AS useconfig,
    '-1'::text AS useconnlimit,
    'UNRESTRICTED'::text AS syslogaccess,
    NULL::timestamp without time zone AS last_ddl_ts,
    0::integer AS sessiontimeout,
    NULL::text AS external_id
FROM pg_catalog.pg_user;

-- 8b. svl_user_info: standard Redshift user information view
DROP VIEW IF EXISTS pg_catalog.svl_user_info CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svl_user_info AS
SELECT
    usename::text AS usename,
    usesysid::integer AS usesysid,
    usecreatedb::boolean AS usecreatedb,
    usesuper::boolean AS usesuper,
    false::boolean AS usecatupd,
    '-1'::text AS useconnlimit,
    'UNRESTRICTED'::text AS syslogaccess,
    NULL::timestamp without time zone AS last_ddl_ts,
    0::integer AS sessiontimeout,
    NULL::text AS external_id
FROM pg_catalog.pg_user;

-- 9. stv_sessions: active database sessions
DROP VIEW IF EXISTS pg_catalog.stv_sessions CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stv_sessions AS
SELECT
    backend_start AS starttime,
    pid AS process,
    usename::character varying(50) AS user_name,
    datname::character varying(50) AS db_name,
    0::integer AS timeout_sec,
    COALESCE(client_addr::text, '127.0.0.1')::character varying(45) AS remotehost,
    COALESCE(client_port::text, '0')::character varying(10) AS remoteport
FROM pg_catalog.pg_stat_activity
WHERE datname IS NOT NULL;

-- 10. stv_recents: current and recent queries
DROP VIEW IF EXISTS pg_catalog.stv_recents CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stv_recents AS
SELECT
    a.usesysid::integer AS userid,
    CASE WHEN a.state = 'active' THEN 'Running'::character varying(20) ELSE 'Completed'::character varying(20) END AS status,
    COALESCE(a.query_start, now()) AS starttime,
    COALESCE(EXTRACT(EPOCH FROM (now() - a.query_start))::integer * 1000000, 0) AS duration,
    a.usename::character varying(50) AS user_name,
    a.datname::character varying(50) AS db_name,
    COALESCE(a.query, '')::character varying(4000) AS query,
    a.pid AS pid,
    a.pid AS process,
    a.state_change AS endtime
FROM pg_catalog.pg_stat_activity a
WHERE a.datname IS NOT NULL;

-- 11. pg_database_info: database metadata catalog
DROP VIEW IF EXISTS pg_catalog.pg_database_info CASCADE;
CREATE OR REPLACE VIEW pg_catalog.pg_database_info AS
SELECT
    datname,
    oid::integer AS datid,
    datdba::integer AS datdba,
    encoding,
    datconnlimit::text AS datconnlimit,
    datistemplate,
    datallowconn,
    dattablespace::integer AS dattablespace
FROM pg_catalog.pg_database;

-- 12. svv_columns: user-accessible table columns (full AWS Redshift contract)
DROP VIEW IF EXISTS pg_catalog.svv_columns CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_columns AS
SELECT
    table_catalog::text AS table_catalog,
    table_schema::text AS table_schema,
    table_name::text AS table_name,
    column_name::text AS column_name,
    ordinal_position::integer AS ordinal_position,
    column_default::text AS column_default,
    is_nullable::text AS is_nullable,
    data_type::text AS data_type,
    character_maximum_length::integer AS character_maximum_length,
    numeric_precision::integer AS numeric_precision,
    numeric_precision_radix::integer AS numeric_precision_radix,
    numeric_scale::integer AS numeric_scale,
    datetime_precision::integer AS datetime_precision,
    interval_type::text AS interval_type,
    interval_precision::text AS interval_precision,
    character_set_catalog::text AS character_set_catalog,
    character_set_schema::text AS character_set_schema,
    character_set_name::text AS character_set_name,
    collation_catalog::text AS collation_catalog,
    collation_schema::text AS collation_schema,
    collation_name::text AS collation_name,
    domain_name::text AS domain_name,
    NULL::text AS remarks,
    table_schema::text AS schema_name
FROM information_schema.columns
WHERE table_schema NOT IN ('pg_catalog', 'information_schema', 'pg_toast');

-- 13. svv_transactions: active transactions and locks
DROP VIEW IF EXISTS pg_catalog.svv_transactions CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_transactions AS
SELECT
    a.usename::text AS txn_owner,
    a.datname::text AS txn_db,
    COALESCE(NULLIF(a.backend_xid::text, '')::bigint, 0::bigint) AS xid,
    a.pid AS pid,
    a.xact_start AS txn_start,
    l.mode::text AS lock_mode,
    'relation'::text AS lockable_object_type,
    l.relation::integer AS relation,
    l.granted::boolean AS granted
FROM pg_catalog.pg_stat_activity a
JOIN pg_catalog.pg_locks l ON a.pid = l.pid
WHERE a.xact_start IS NOT NULL;

-- 14. stv_slices: cluster slice topology (single-node emulator)
DROP VIEW IF EXISTS pg_catalog.stv_slices CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stv_slices AS
SELECT
    0::integer AS node,
    0::integer AS slice,
    0::integer AS localslice,
    'C'::character varying(1) AS type,
    1::integer AS cpu;

-- 15. stl_query: completed and running query execution log view
DROP VIEW IF EXISTS pg_catalog.stl_query CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stl_query AS
SELECT
    a.usesysid::integer AS userid,
    a.pid AS query,
    'default'::character varying(320) AS label,
    0::bigint AS xid,
    a.pid AS pid,
    COALESCE(a.datname, current_database())::character varying(32) AS database,
    COALESCE(a.query, '')::character varying(4000) AS querytxt,
    COALESCE(a.query_start, now()) AS starttime,
    COALESCE(a.state_change, now()) AS endtime,
    CASE WHEN a.state = 'active' THEN 0 ELSE 0 END::integer AS aborted,
    0::integer AS insert_pristine,
    0::integer AS concurrency_scaling_status,
    COALESCE(EXTRACT(EPOCH FROM (COALESCE(a.state_change, now()) - a.query_start))::bigint * 1000000, 0::bigint) AS elapsed
FROM pg_catalog.pg_stat_activity a
WHERE a.query IS NOT NULL AND a.query != '';

-- 16. stv_wlm_query_state: WLM query state view
DROP VIEW IF EXISTS pg_catalog.stv_wlm_query_state CASCADE;
CREATE OR REPLACE VIEW pg_catalog.stv_wlm_query_state AS
SELECT
    0::bigint AS xid,
    0::integer AS task,
    a.pid AS query,
    1::integer AS service_class,
    1::integer AS slot_count,
    COALESCE(a.query_start, now()) AS wlm_start_time,
    CASE WHEN a.state = 'active' THEN 'Running'::character varying(16) ELSE 'Returning'::character varying(16) END AS state,
    0::bigint AS queue_time,
    COALESCE(EXTRACT(EPOCH FROM (now() - a.query_start))::bigint * 1000000, 0::bigint) AS exec_time,
    'Normal'::character varying(20) AS query_priority,
    COALESCE(a.query_start, now()) AS service_class_start_time
FROM pg_catalog.pg_stat_activity a
WHERE a.state = 'active';

-- 17. svv_diskusage: disk space usage per relation (full Redshift columns + compatibility aliases)
DROP VIEW IF EXISTS pg_catalog.svv_diskusage CASCADE;
CREATE OR REPLACE VIEW pg_catalog.svv_diskusage AS
SELECT
    d.oid::integer AS db_id,
    c.relname::character varying(72) AS name,
    0::integer AS slice,
    0::integer AS col,
    c.oid::integer AS tbl,
    0::integer AS blocknum,
    COALESCE(c.reltuples::integer, 0::integer) AS num_values,
    0::bigint AS minvalue,
    0::bigint AS maxvalue,
    0::integer AS sb_pos,
    0::integer AS pinned,
    0::integer AS on_disk,
    0::integer AS modified,
    0::integer AS hdr_modified,
    1::integer AS unsorted,
    0::integer AS tombstone,
    0::integer AS preferred_diskno,
    CASE WHEN c.relpersistence = 't' THEN 1 ELSE 0 END::integer AS temporary,
    0::integer AS newblock,
    current_database()::name AS "database",
    n.nspname::name AS "schema",
    c.oid::integer AS table_id,
    (pg_total_relation_size(c.oid) / 1048576)::bigint AS size,
    (pg_relation_size(c.oid) / 1048576)::bigint AS used
FROM pg_catalog.pg_class c
JOIN pg_catalog.pg_namespace n ON c.relnamespace = n.oid
CROSS JOIN (SELECT oid FROM pg_catalog.pg_database WHERE datname = current_database()) d
WHERE c.relkind IN ('r', 'm')
  AND n.nspname NOT IN ('pg_catalog', 'information_schema', 'pg_toast');

-- Grant access to all database users (including IAM temporary users)
CREATE SCHEMA IF NOT EXISTS floci_internal;
CREATE TABLE IF NOT EXISTS floci_internal.external_catalog (
    schema_name text PRIMARY KEY,
    payload jsonb NOT NULL
);

CREATE OR REPLACE FUNCTION floci_internal.refresh_external_catalog(schema_name text, payload jsonb)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    INSERT INTO floci_internal.external_catalog VALUES ($1, $2)
    ON CONFLICT (schema_name) DO UPDATE SET payload = EXCLUDED.payload;
$$;

CREATE OR REPLACE FUNCTION floci_internal.purge_external_schema(schema_name text)
RETURNS void LANGUAGE sql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
    DELETE FROM floci_internal.external_catalog WHERE schema_name = $1;
$$;

CREATE OR REPLACE VIEW pg_catalog.svv_external_schemas AS
SELECT n.oid AS esoid, COALESCE((c.payload->>'eskind')::smallint, 1::smallint) AS eskind, n.nspname AS schemaname,
       n.nspowner::integer AS esowner, c.payload->>'databasename' AS databasename,
       c.payload->>'esoptions' AS esoptions
FROM floci_internal.external_catalog c
JOIN pg_catalog.pg_namespace n ON n.nspname = c.schema_name
WHERE has_schema_privilege(n.oid, 'USAGE');

CREATE OR REPLACE VIEW pg_catalog.svv_external_tables AS
SELECT current_database()::text AS redshift_database_name, c.schema_name AS schemaname,
       t->>'tablename' AS tablename, t->>'tabletype' AS tabletype, t->>'location' AS location,
       t->>'input_format' AS input_format, t->>'output_format' AS output_format,
       t->>'serialization_lib' AS serialization_lib, t->>'serde_parameters' AS serde_parameters,
       (t->>'compressed')::integer AS compressed, t->>'parameters' AS parameters
FROM floci_internal.external_catalog c
JOIN pg_catalog.pg_namespace n ON n.nspname = c.schema_name
CROSS JOIN LATERAL jsonb_array_elements(c.payload->'tables') t
WHERE has_schema_privilege(n.oid, 'USAGE');

CREATE OR REPLACE VIEW pg_catalog.svv_external_columns AS
SELECT current_database()::text AS redshift_database_name, c.schema_name AS schemaname,
       t->>'tablename' AS tablename, t->>'columnname' AS columnname, t->>'external_type' AS external_type,
       (t->>'columnnum')::integer AS columnnum, (t->>'part_key')::integer AS part_key,
       t->>'is_nullable' AS is_nullable
FROM floci_internal.external_catalog c
JOIN pg_catalog.pg_namespace n ON n.nspname = c.schema_name
CROSS JOIN LATERAL jsonb_array_elements(c.payload->'columns') t
WHERE has_schema_privilege(n.oid, 'USAGE');

CREATE OR REPLACE VIEW pg_catalog.svv_external_partitions AS
SELECT c.schema_name AS schemaname, t->>'tablename' AS tablename, t->>'values' AS values,
       t->>'location' AS location, t->>'input_format' AS input_format, t->>'output_format' AS output_format,
       t->>'serialization_lib' AS serialization_lib, t->>'serde_parameters' AS serde_parameters,
       (t->>'compressed')::integer AS compressed, t->>'parameters' AS parameters
FROM floci_internal.external_catalog c
JOIN pg_catalog.pg_namespace n ON n.nspname = c.schema_name
CROSS JOIN LATERAL jsonb_array_elements(c.payload->'partitions') t
WHERE has_schema_privilege(n.oid, 'USAGE');

CREATE TABLE IF NOT EXISTS floci_internal.copy_job (
    job_id bigserial PRIMARY KEY,
    job_name text NOT NULL UNIQUE,
    owner name NOT NULL,
    iam_role text NOT NULL,
    job_text text NOT NULL,
    is_auto boolean NOT NULL,
    target_table text NOT NULL,
    bucket text NOT NULL,
    prefix text NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE OR REPLACE PROCEDURE floci_internal.reject_copy_job(sqlstate text, message text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RAISE EXCEPTION '%', message USING ERRCODE = sqlstate;
END;
$$;

CREATE TABLE IF NOT EXISTS floci_internal.copy_job_detail (
    job_id bigint NOT NULL REFERENCES floci_internal.copy_job(job_id) ON DELETE CASCADE,
    bucket text NOT NULL,
    key text NOT NULL,
    etag text,
    version_id text,
    file_size bigint NOT NULL DEFAULT 0,
    modification_time timestamptz NOT NULL DEFAULT clock_timestamp(),
    status character(1) NOT NULL DEFAULT 'I',
    loaded_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (job_id, bucket, key)
);

CREATE OR REPLACE FUNCTION floci_internal.copy_job_for_run(name text)
RETURNS SETOF floci_internal.copy_job
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RETURN QUERY SELECT j.* FROM floci_internal.copy_job j
      WHERE j.job_name = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user))
      FOR UPDATE;
END;
$$;

CREATE OR REPLACE FUNCTION floci_internal.copy_job_loaded_keys(id bigint)
RETURNS TABLE(key text, status character(1), etag text, version_id text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    RETURN QUERY SELECT d.key, d.status, d.etag, d.version_id FROM floci_internal.copy_job_detail d
      JOIN floci_internal.copy_job j ON j.job_id = d.job_id
      WHERE d.job_id = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user));
END;
$$;

CREATE OR REPLACE FUNCTION floci_internal.reserve_copy_job_file(
    id bigint, key text, etag text, version_id text, file_size bigint DEFAULT 0, modification_time timestamptz DEFAULT NULL)
RETURNS boolean
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    source_bucket text;
BEGIN
    SELECT j.bucket INTO source_bucket FROM floci_internal.copy_job j
      WHERE j.job_id = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user))
      FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Copy job does not exist' USING ERRCODE = '42704';
    END IF;
    INSERT INTO floci_internal.copy_job_detail (job_id, bucket, key, etag, version_id, file_size, modification_time, status, loaded_at)
      VALUES ($1, source_bucket, $2, $3, $4, COALESCE($5, 0), COALESCE($6, clock_timestamp()), 'I', clock_timestamp())
      ON CONFLICT ON CONSTRAINT copy_job_detail_pkey DO UPDATE
        SET etag = EXCLUDED.etag,
            version_id = EXCLUDED.version_id,
            file_size = EXCLUDED.file_size,
            modification_time = EXCLUDED.modification_time,
            status = 'I',
            loaded_at = clock_timestamp()
        WHERE floci_internal.copy_job_detail.status = 'E'
          AND (floci_internal.copy_job_detail.etag IS DISTINCT FROM EXCLUDED.etag
               OR floci_internal.copy_job_detail.version_id IS DISTINCT FROM EXCLUDED.version_id);
    RETURN FOUND;
END;
$$;

CREATE OR REPLACE FUNCTION floci_internal.record_copy_job_file_error(
    id bigint, key text, etag text, version_id text, file_size bigint DEFAULT 0, modification_time timestamptz DEFAULT NULL)
RETURNS void
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    source_bucket text;
BEGIN
    SELECT j.bucket INTO source_bucket FROM floci_internal.copy_job j
      WHERE j.job_id = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user))
      FOR UPDATE;
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Copy job does not exist' USING ERRCODE = '42704';
    END IF;
    INSERT INTO floci_internal.copy_job_detail (job_id, bucket, key, etag, version_id, file_size, modification_time, status, loaded_at)
      VALUES ($1, source_bucket, $2, $3, $4, COALESCE($5, 0), COALESCE($6, clock_timestamp()), 'E', clock_timestamp())
      ON CONFLICT ON CONSTRAINT copy_job_detail_pkey DO UPDATE
        SET etag = EXCLUDED.etag,
            version_id = EXCLUDED.version_id,
            file_size = EXCLUDED.file_size,
            modification_time = EXCLUDED.modification_time,
            status = 'E',
            loaded_at = clock_timestamp()
        WHERE floci_internal.copy_job_detail.status <> 'I';
END;
$$;

CREATE OR REPLACE PROCEDURE floci_internal.create_copy_job(
    name text, iam_role text, job_text text, is_auto boolean, target_table text, bucket text, prefix text)
LANGUAGE plpgsql SECURITY INVOKER AS $$
BEGIN
    -- PostgreSQL rejects COMMIT inside an explicit transaction, including a saved Parse executed later.
    -- Keep transaction control outside SECURITY DEFINER and SET clauses, which forbid it unconditionally.
    COMMIT;
    CALL floci_internal.insert_copy_job(name, iam_role, job_text, is_auto, target_table, bucket, prefix);
END;
$$;

CREATE OR REPLACE PROCEDURE floci_internal.insert_copy_job(
    name text, iam_role text, job_text text, is_auto boolean, target_table text, bucket text, prefix text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    LOCK TABLE floci_internal.copy_job IN SHARE ROW EXCLUSIVE MODE;
    IF (SELECT count(*) FROM floci_internal.copy_job) >= 200 THEN
        RAISE EXCEPTION 'A cluster or workgroup can have at most 200 copy jobs' USING ERRCODE = '54000';
    END IF;
    BEGIN
        INSERT INTO floci_internal.copy_job (job_name, owner, iam_role, job_text, is_auto, target_table, bucket, prefix)
        VALUES (name, session_user, iam_role, job_text, is_auto, target_table, bucket, prefix);
    EXCEPTION WHEN unique_violation THEN
        RAISE EXCEPTION 'Copy job "%" already exists', name USING ERRCODE = '42710';
    END;
END;
$$;

CREATE OR REPLACE PROCEDURE floci_internal.alter_copy_job(name text, is_auto boolean)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    UPDATE floci_internal.copy_job j SET is_auto = $2
     WHERE j.job_name = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user));
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Copy job "%" does not exist', name USING ERRCODE = '42704';
    END IF;
END;
$$;

CREATE OR REPLACE PROCEDURE floci_internal.drop_copy_job(name text)
LANGUAGE plpgsql SECURITY INVOKER AS $$
BEGIN
    COMMIT;
    CALL floci_internal.delete_copy_job(name);
END;
$$;

CREATE OR REPLACE PROCEDURE floci_internal.delete_copy_job(name text)
LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
BEGIN
    DELETE FROM floci_internal.copy_job j
     WHERE j.job_name = $1 AND (j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user));
    IF NOT FOUND THEN
        RAISE EXCEPTION 'Copy job "%" does not exist', name USING ERRCODE = '42704';
    END IF;
END;
$$;

CREATE OR REPLACE VIEW pg_catalog.sys_copy_job AS
SELECT j.job_id::bigint AS job_id,
       j.job_name::character(128) AS job_name,
       j.iam_role::character(128) AS iam_role,
       left(j.job_text, 256)::character(256) AS job_text,
       CASE WHEN j.is_auto THEN 1 ELSE 0 END::integer AS is_auto,
       0::integer AS on_error_suspend
FROM floci_internal.copy_job j
WHERE j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user);

CREATE OR REPLACE VIEW pg_catalog.sys_copy_job_detail AS
SELECT COALESCE((SELECT u.usesysid::integer FROM pg_catalog.pg_user u WHERE u.usename = j.owner), 0) AS user_id,
       current_database()::text AS database_name,
       j.job_id::bigint AS job_id,
       j.job_name::text AS job_name,
       ('s3://' || j.bucket || '/' || j.prefix)::text AS file_location,
       d.key::text AS file_name,
       d.file_size::bigint AS file_size,
       COALESCE(d.etag, '')::text AS file_etag,
       left(j.job_text, 256)::character(256) AS job_text,
       (d.modification_time AT TIME ZONE 'UTC')::timestamp without time zone AS modification_time,
       (d.loaded_at AT TIME ZONE 'UTC')::timestamp without time zone AS enqueue_time,
       d.status::character(1) AS status
FROM floci_internal.copy_job_detail d
JOIN floci_internal.copy_job j ON j.job_id = d.job_id
WHERE j.owner = session_user OR (SELECT rolsuper FROM pg_roles WHERE rolname = session_user);

GRANT USAGE ON SCHEMA pg_catalog TO PUBLIC;
GRANT USAGE ON SCHEMA floci_internal TO PUBLIC;
-- Schema access for COPY JOB must not expose the unrelated privileged catalog writers.
REVOKE EXECUTE ON FUNCTION floci_internal.refresh_external_catalog(text, jsonb) FROM PUBLIC;
REVOKE EXECUTE ON FUNCTION floci_internal.purge_external_schema(text) FROM PUBLIC;
GRANT SELECT ON ALL TABLES IN SCHEMA pg_catalog TO PUBLIC;

-- 17c. SYS monitoring views: sys_query_history, sys_load_history, sys_load_error_detail.
-- Private tables hold history written autonomously by the Redshift proxy so rolled-back or failed
-- queries and COPY loads remain visible; views restrict ordinary users to their own rows.
CREATE TABLE IF NOT EXISTS floci_internal.query_history (
    user_id integer DEFAULT 0,
    query_id bigint NOT NULL,
    query_label character varying(320) DEFAULT 'default',
    transaction_id bigint DEFAULT 0,
    session_id integer DEFAULT 0,
    database_name character varying(128) DEFAULT '',
    query_type character varying(32) DEFAULT 'OTHER',
    status character varying(10) NOT NULL,
    result_cache_hit boolean DEFAULT false,
    start_time timestamp without time zone DEFAULT now(),
    end_time timestamp without time zone DEFAULT now(),
    elapsed_time bigint DEFAULT 0,
    queue_time bigint DEFAULT 0,
    execution_time bigint DEFAULT 0,
    error_message character varying(512),
    returned_rows bigint DEFAULT 0,
    returned_bytes bigint DEFAULT 0,
    query_text character varying(4000) DEFAULT '',
    redshift_version character varying(256) DEFAULT '1.0.0',
    usage_limit character varying(150) DEFAULT '',
    compute_type character varying(32) DEFAULT 'primary',
    compile_time bigint DEFAULT 0,
    planning_time bigint DEFAULT 0,
    lock_wait_time bigint DEFAULT 0,
    service_class_id integer DEFAULT 100,
    service_class_name character varying(64) DEFAULT 'Default queue',
    query_priority character varying(20) DEFAULT 'normal',
    short_query_accelerated character varying(10) DEFAULT 'false',
    user_query_hash character varying(40) DEFAULT '',
    generic_query_hash character varying(40) DEFAULT '',
    query_hash_version integer DEFAULT 1,
    result_cache_query_id integer DEFAULT 0,
    username character varying(128) DEFAULT '',
    query_uuid character varying(36) DEFAULT ''
);
REVOKE ALL ON TABLE floci_internal.query_history FROM PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.can_see_session_rows(row_user_id bigint)
RETURNS boolean
LANGUAGE sql
STABLE
AS $$
    SELECT row_user_id = (SELECT oid::bigint FROM pg_catalog.pg_roles WHERE rolname = session_user)
        OR COALESCE((SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = session_user), false);
$$;
REVOKE ALL ON FUNCTION floci_internal.can_see_session_rows(bigint) FROM PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.can_see_session_rows(bigint) TO PUBLIC;

CREATE OR REPLACE VIEW pg_catalog.sys_query_history WITH (security_barrier = true) AS
SELECT
    q.user_id,
    q.query_id,
    q.query_label,
    q.transaction_id,
    q.session_id,
    COALESCE(NULLIF(q.database_name, ''), current_database())::character varying(128) AS database_name,
    q.query_type,
    q.status,
    q.result_cache_hit,
    q.start_time,
    q.end_time,
    q.elapsed_time,
    q.queue_time,
    q.execution_time,
    q.error_message,
    q.returned_rows,
    q.returned_bytes,
    q.query_text,
    q.redshift_version,
    q.usage_limit,
    q.compute_type,
    q.compile_time,
    q.planning_time,
    q.lock_wait_time,
    q.service_class_id,
    q.service_class_name,
    q.query_priority,
    q.short_query_accelerated,
    q.user_query_hash,
    q.generic_query_hash,
    q.query_hash_version,
    q.result_cache_query_id,
    q.username,
    q.query_uuid
FROM floci_internal.query_history q
WHERE floci_internal.can_see_session_rows(q.user_id::bigint);
REVOKE ALL ON TABLE pg_catalog.sys_query_history FROM PUBLIC;
GRANT SELECT ON TABLE pg_catalog.sys_query_history TO PUBLIC;

CREATE TABLE IF NOT EXISTS floci_internal.copy_load_history (
    user_id integer DEFAULT 0,
    query_id bigint NOT NULL,
    transaction_id bigint DEFAULT 0,
    session_id integer DEFAULT 0,
    database_name text DEFAULT '',
    status text NOT NULL,
    table_name text DEFAULT '',
    start_time timestamp without time zone DEFAULT now(),
    end_time timestamp without time zone DEFAULT now(),
    duration bigint DEFAULT 0,
    data_source text DEFAULT '',
    file_format text DEFAULT '',
    loaded_rows bigint DEFAULT 0,
    loaded_bytes bigint DEFAULT 0,
    source_file_count integer DEFAULT 0,
    source_file_bytes bigint DEFAULT 0,
    file_count_scanned integer DEFAULT 0,
    file_bytes_scanned bigint DEFAULT 0,
    error_count bigint DEFAULT 0,
    copy_job_id bigint DEFAULT 0
);
REVOKE ALL ON TABLE floci_internal.copy_load_history FROM PUBLIC;

CREATE OR REPLACE VIEW pg_catalog.sys_load_history WITH (security_barrier = true) AS
SELECT
    h.user_id,
    h.query_id,
    h.transaction_id,
    h.session_id,
    COALESCE(NULLIF(h.database_name, ''), current_database())::text AS database_name,
    h.status,
    h.table_name,
    h.start_time,
    h.end_time,
    h.duration,
    h.data_source,
    h.file_format,
    h.loaded_rows,
    h.loaded_bytes,
    h.source_file_count,
    h.source_file_bytes,
    h.file_count_scanned,
    h.file_bytes_scanned,
    h.error_count,
    h.copy_job_id
FROM floci_internal.copy_load_history h
WHERE floci_internal.can_see_session_rows(h.user_id::bigint);
REVOKE ALL ON TABLE pg_catalog.sys_load_history FROM PUBLIC;
GRANT SELECT ON TABLE pg_catalog.sys_load_history TO PUBLIC;

CREATE OR REPLACE VIEW pg_catalog.sys_load_error_detail WITH (security_barrier = true) AS
SELECT
    e.userid AS user_id,
    e.query::bigint AS query_id,
    0::bigint AS transaction_id,
    e.session AS session_id,
    current_database()::character varying(64) AS database_name,
    e.tbl AS table_id,
    e.starttime AS start_time,
    COALESCE(e.filename, '')::character varying(256) AS file_name,
    e.line_number AS line_number,
    COALESCE(e.colname, '')::character varying(127) AS column_name,
    COALESCE(e.type, '')::character varying(10) AS column_type,
    COALESCE(e.col_length, '')::character varying(10) AS column_length,
    COALESCE(e.position, 0) AS position,
    e.err_code AS error_code,
    COALESCE(e.err_reason, '')::character varying(512) AS error_message
FROM floci_internal.copy_load_errors e
WHERE floci_internal.can_see_session_rows(e.userid::bigint);
REVOKE ALL ON TABLE pg_catalog.sys_load_error_detail FROM PUBLIC;
GRANT SELECT ON TABLE pg_catalog.sys_load_error_detail TO PUBLIC;

-- 18. VARBYTE and SUPER: Redshift's binary and semi-structured types, as domains over bytea and jsonb,
-- with the functions that read and write them. A SUPER value keeps the jsonb order of an object's keys,
-- not the order they were written in.
DO $floci$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
                   WHERE n.nspname = 'pg_catalog' AND t.typname = 'varbyte') THEN
        CREATE DOMAIN pg_catalog.varbyte AS bytea;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_catalog.pg_type t JOIN pg_catalog.pg_namespace n ON n.oid = t.typnamespace
                   WHERE n.nspname = 'pg_catalog' AND t.typname = 'super') THEN
        CREATE DOMAIN pg_catalog.super AS jsonb;
    END IF;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.from_varbyte(value pg_catalog.varbyte, format text)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    CASE lower(format)
        WHEN 'hex' THEN
            RETURN encode(value, 'hex');
        WHEN 'binary' THEN
            RETURN COALESCE((SELECT string_agg((('x' || lpad(to_hex(get_byte(value, i)), 2, '0'))::bit(8))::text, '' ORDER BY i)
                             FROM generate_series(0, length(value) - 1) AS i), '');
        WHEN 'utf8', 'utf-8', 'utf_8' THEN
            RETURN convert_from(value, 'UTF8');
        WHEN 'base64' THEN
            RETURN replace(encode(value, 'base64'), E'\n', '');
        ELSE
            RAISE EXCEPTION 'invalid format "%" for FROM_VARBYTE', format USING ERRCODE = '22023';
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.to_varbyte(value text, format text)
RETURNS pg_catalog.varbyte LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    padded text;
    result bytea := ''::bytea;
    i integer;
BEGIN
    CASE lower(format)
        WHEN 'hex' THEN
            -- An odd number of digits gets a leading 0.
            RETURN decode(CASE WHEN length(value) % 2 = 1 THEN '0' || value ELSE value END, 'hex');
        WHEN 'binary' THEN
            IF value !~ '^[01]*$' THEN
                RAISE EXCEPTION 'invalid binary digit in "%"', value USING ERRCODE = '22023';
            END IF;
            padded := lpad(value, ((length(value) + 7) / 8) * 8, '0');
            FOR i IN 0 .. length(padded) / 8 - 1 LOOP
                result := result || set_byte('\x00'::bytea, 0, (('b' || substr(padded, i * 8 + 1, 8))::bit(8))::integer);
            END LOOP;
            RETURN result;
        WHEN 'utf8', 'utf-8', 'utf_8' THEN
            RETURN convert_to(value, 'UTF8');
        WHEN 'base64' THEN
            RETURN decode(value, 'base64');
        ELSE
            RAISE EXCEPTION 'invalid format "%" for TO_VARBYTE', format USING ERRCODE = '22023';
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.json_parse(value text)
RETURNS pg_catalog.super LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value::jsonb::pg_catalog.super
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.json_parse(value pg_catalog.varbyte)
RETURNS pg_catalog.super LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT convert_from(value, 'UTF8')::jsonb::pg_catalog.super
$floci$;

-- False, not an error, for what JSON_PARSE would refuse, an empty string among it.
CREATE OR REPLACE FUNCTION pg_catalog.can_json_parse(value text)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    PERFORM value::jsonb;
    RETURN true;
EXCEPTION WHEN OTHERS THEN
    RETURN false;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.can_json_parse(value pg_catalog.varbyte)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    PERFORM convert_from(value, 'UTF8')::jsonb;
    RETURN true;
EXCEPTION WHEN OTHERS THEN
    RETURN false;
END
$floci$;

-- Compact text, as RFC 8259 allows and Redshift writes it; a null is the JSON string 'null'.
CREATE OR REPLACE FUNCTION pg_catalog.json_serialize(value pg_catalog.super)
RETURNS text LANGUAGE plpgsql IMMUTABLE AS $floci$
DECLARE
    doc jsonb := value;
BEGIN
    IF doc IS NULL THEN
        RETURN 'null';
    END IF;
    CASE jsonb_typeof(doc)
        WHEN 'object' THEN
            RETURN '{' || COALESCE((SELECT string_agg(to_jsonb(e.key)::text || ':'
                                                       || pg_catalog.json_serialize(e.value::pg_catalog.super), ',')
                                    FROM jsonb_each(doc) AS e), '') || '}';
        WHEN 'array' THEN
            RETURN '[' || COALESCE((SELECT string_agg(pg_catalog.json_serialize(e.value::pg_catalog.super), ',' ORDER BY e.ord)
                                    FROM jsonb_array_elements(doc) WITH ORDINALITY AS e(value, ord)), '') || ']';
        ELSE
            RETURN doc::text;
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.json_typeof(value pg_catalog.super)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT jsonb_typeof(value)
$floci$;

-- 19. Redshift ML model metadata and SVV_ML_MODEL_INFO catalog view
CREATE TABLE IF NOT EXISTS floci_internal.ml_models (
    schema_name text NOT NULL,
    model_name text NOT NULL,
    user_name text NOT NULL,
    model_state text NOT NULL DEFAULT 'Model is Ready',
    life_cycle text NOT NULL,
    is_refreshable integer NOT NULL DEFAULT 0,
    PRIMARY KEY (schema_name, model_name)
);

ALTER TABLE floci_internal.ml_models ADD COLUMN IF NOT EXISTS model_state text NOT NULL DEFAULT 'Model is Ready';

REVOKE ALL ON TABLE floci_internal.ml_models FROM PUBLIC;

DROP FUNCTION IF EXISTS floci_internal.upsert_ml_model(text, text, text, text, integer);

CREATE OR REPLACE FUNCTION floci_internal.upsert_ml_model(
    p_schema_name text,
    p_model_name text,
    p_user_name text,
    p_model_state text,
    p_life_cycle text,
    p_is_refreshable integer
) RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_role text := CASE
        WHEN NULLIF(pg_catalog.current_setting('role', true), '') IS NOT NULL
             AND pg_catalog.current_setting('role', true) <> 'none'
        THEN pg_catalog.current_setting('role', true)
        ELSE session_user
    END;
    v_is_super boolean := COALESCE((SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = v_role), false);
    v_existing_owner text;
    v_owner text;
BEGIN
    IF NOT v_is_super AND NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_namespace n
        WHERE n.nspname = p_schema_name
          AND pg_catalog.has_schema_privilege(v_role, n.oid, 'CREATE')
    ) THEN
        RAISE EXCEPTION 'permission denied for schema %', p_schema_name USING ERRCODE = '42501';
    END IF;
    SELECT m.user_name INTO v_existing_owner
    FROM floci_internal.ml_models m
    WHERE m.schema_name = p_schema_name AND m.model_name = p_model_name;
    IF FOUND AND NOT v_is_super AND NOT EXISTS (
        SELECT 1 FROM pg_catalog.pg_roles r
        WHERE r.rolname = v_existing_owner
          AND pg_catalog.pg_has_role(v_role, r.oid, 'USAGE')
    ) THEN
        RAISE EXCEPTION 'must be owner of model "%"', p_model_name USING ERRCODE = '42501';
    END IF;
    v_owner := CASE WHEN v_is_super THEN COALESCE(NULLIF(p_user_name, ''), v_role) ELSE v_role END;
    INSERT INTO floci_internal.ml_models (schema_name, model_name, user_name, model_state, life_cycle, is_refreshable)
    VALUES (p_schema_name, p_model_name, v_owner, p_model_state, p_life_cycle, p_is_refreshable)
    ON CONFLICT (schema_name, model_name) DO UPDATE SET
        user_name = EXCLUDED.user_name,
        model_state = EXCLUDED.model_state,
        life_cycle = EXCLUDED.life_cycle,
        is_refreshable = EXCLUDED.is_refreshable;
END;
$$;

GRANT EXECUTE ON FUNCTION floci_internal.upsert_ml_model(text, text, text, text, text, integer) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.delete_ml_model(p_schema_name text, p_model_name text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_role text := CASE
        WHEN NULLIF(pg_catalog.current_setting('role', true), '') IS NOT NULL
             AND pg_catalog.current_setting('role', true) <> 'none'
        THEN pg_catalog.current_setting('role', true)
        ELSE session_user
    END;
    v_is_super boolean := COALESCE((SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = v_role), false);
    v_existing_owner text;
BEGIN
    SELECT m.user_name INTO v_existing_owner
    FROM floci_internal.ml_models m
    WHERE m.schema_name = p_schema_name AND m.model_name = p_model_name;
    IF FOUND AND NOT v_is_super
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_roles r
                WHERE r.rolname = v_existing_owner
                  AND pg_catalog.pg_has_role(v_role, r.oid, 'USAGE')
            )
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_namespace n
                WHERE n.nspname = p_schema_name
                  AND pg_catalog.pg_has_role(v_role, n.nspowner, 'USAGE')
            ) THEN
        RAISE EXCEPTION 'must be owner of model "%"', p_model_name USING ERRCODE = '42501';
    END IF;
    DELETE FROM floci_internal.ml_models WHERE schema_name = p_schema_name AND model_name = p_model_name;
END;
$$;

GRANT EXECUTE ON FUNCTION floci_internal.delete_ml_model(text, text) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.delete_ml_models_in_schema(p_schema_name text)
RETURNS void LANGUAGE plpgsql SECURITY DEFINER SET search_path = pg_catalog, pg_temp AS $$
DECLARE
    v_role text := CASE
        WHEN NULLIF(pg_catalog.current_setting('role', true), '') IS NOT NULL
             AND pg_catalog.current_setting('role', true) <> 'none'
        THEN pg_catalog.current_setting('role', true)
        ELSE session_user
    END;
    v_is_super boolean := COALESCE((SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = v_role), false);
BEGIN
    IF NOT v_is_super
            AND EXISTS (SELECT 1 FROM pg_catalog.pg_namespace n WHERE n.nspname = p_schema_name)
            AND NOT EXISTS (
                SELECT 1 FROM pg_catalog.pg_namespace n
                WHERE n.nspname = p_schema_name
                  AND pg_catalog.pg_has_role(v_role, n.nspowner, 'USAGE')
            ) THEN
        RAISE EXCEPTION 'must be owner of schema %', p_schema_name USING ERRCODE = '42501';
    END IF;
    DELETE FROM floci_internal.ml_models WHERE schema_name = p_schema_name;
END;
$$;

GRANT EXECUTE ON FUNCTION floci_internal.delete_ml_models_in_schema(text) TO PUBLIC;

CREATE OR REPLACE VIEW pg_catalog.svv_ml_model_info WITH (security_barrier = true) AS
SELECT
    current_database()::char(128) AS database_name,
    m.schema_name::char(128) AS schema_name,
    m.user_name::char(128) AS user_name,
    m.model_name::char(128) AS model_name,
    m.life_cycle::char(20) AS life_cycle,
    m.is_refreshable::integer AS is_refreshable,
    m.model_state::char(128) AS model_state
FROM floci_internal.ml_models m
JOIN pg_catalog.pg_namespace n ON n.nspname = m.schema_name
WHERE m.user_name = current_user
   OR COALESCE((SELECT rolsuper FROM pg_catalog.pg_roles WHERE rolname = current_user), false);

GRANT SELECT ON pg_catalog.svv_ml_model_info TO PUBLIC;

-- 20. Date and time functions PostgreSQL does not have. Each takes a TIMESTAMP and has a TIMESTAMPTZ form that
-- reads the value in the session time zone, as Redshift's implicit conversion does. Each has a DATE form too: a
-- DATE would otherwise resolve to the TIMESTAMPTZ one, and a midnight the session time zone skips would move it.
-- An untyped literal resolves to the TIMESTAMPTZ form, except in CONVERT_TIMEZONE, DATEADD, and DATEDIFF.

-- The start of the current statement, not of the transaction as now() is, in whole seconds.
CREATE OR REPLACE FUNCTION pg_catalog.getdate()
RETURNS timestamp without time zone LANGUAGE sql STABLE AS $floci$
    SELECT date_trunc('second', statement_timestamp()::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(source text, target text, value timestamp without time zone)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT (value AT TIME ZONE source) AT TIME ZONE target
$floci$;

-- A TIMESTAMPTZ converts to a TIMESTAMP in the session time zone first, as Redshift's implicit conversion does, and
-- that TIMESTAMP is the value in the source time zone.
CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(source text, target text, value timestamp with time zone)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone(source, target, value::timestamp without time zone)
$floci$;

-- An untyped literal resolves to the text form and a DATE to its own, not to the TIMESTAMPTZ one, which would
-- take either through the session time zone: an offset written in the literal would move it, and so would a
-- local time that zone skips.
CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(source text, target text, value text)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone(source, target, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(source text, target text, value date)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone(source, target, value::timestamp without time zone)
$floci$;

-- Without a source time zone the value is in UTC.
CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(target text, value timestamp without time zone)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone('UTC', target, value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(target text, value timestamp with time zone)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone('UTC', target, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(target text, value text)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone('UTC', target, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.convert_timezone(target text, value date)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.convert_timezone('UTC', target, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.last_day(value timestamp without time zone)
RETURNS date LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT (date_trunc('month', value) + interval '1 month' - interval '1 day')::date
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.last_day(value timestamp with time zone)
RETURNS date LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.last_day(value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.last_day(value date)
RETURNS date LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.last_day(value::timestamp without time zone)
$floci$;

-- The last day of a month stays the last day of the result month, so April 30 plus one month is May 31,
-- where an interval gives May 30.
CREATE OR REPLACE FUNCTION pg_catalog.add_months(value timestamp without time zone, months integer)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT CASE
        WHEN value::date = pg_catalog.last_day(value)
            THEN date_trunc('month', value) + make_interval(months => months + 1) - interval '1 day'
                 + (value - date_trunc('day', value))
        ELSE value + make_interval(months => months)
    END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.add_months(value timestamp with time zone, months integer)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.add_months(value::timestamp without time zone, months)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.add_months(value date, months integer)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.add_months(value::timestamp without time zone, months)
$floci$;

-- Whole months from the year and month, plus the days and time of day over a 31-day month. The same day of
-- the month, or the last day of both months, is a whole number whatever the time of day.
CREATE OR REPLACE FUNCTION pg_catalog.months_between(later timestamp without time zone, earlier timestamp without time zone)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT extract(year FROM months.whole) * 12 + extract(month FROM months.whole)
           + CASE
                 WHEN extract(day FROM later) = extract(day FROM earlier)
                      OR (later::date = pg_catalog.last_day(later) AND earlier::date = pg_catalog.last_day(earlier))
                     THEN 0
                 ELSE (extract(day FROM later) - extract(day FROM earlier)
                       + extract(epoch FROM (later::time - earlier::time)) / 86400.0) / 31.0
             END
    -- age() counts 1 BC to 1 AD as one year, where the difference of the two years, -1 and 1, is two.
    FROM (SELECT age(date_trunc('month', later), date_trunc('month', earlier)) AS whole) AS months
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.months_between(later timestamp with time zone, earlier timestamp with time zone)
RETURNS double precision LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.months_between(later::timestamp without time zone, earlier::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.months_between(later date, earlier date)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.months_between(later::timestamp without time zone, earlier::timestamp without time zone)
$floci$;

-- The first such day of the week after the value, a week later when the value is that day.
CREATE OR REPLACE FUNCTION pg_catalog.next_day(value timestamp without time zone, day text)
RETURNS date LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    wanted integer;
BEGIN
    wanted := CASE
        WHEN lower(day) IN ('su', 'sun', 'sunday') THEN 0
        WHEN lower(day) IN ('m', 'mo', 'mon', 'monday') THEN 1
        WHEN lower(day) IN ('tu', 'tue', 'tues', 'tuesday') THEN 2
        WHEN lower(day) IN ('w', 'we', 'wed', 'wednesday') THEN 3
        WHEN lower(day) IN ('th', 'thu', 'thurs', 'thursday') THEN 4
        WHEN lower(day) IN ('f', 'fr', 'fri', 'friday') THEN 5
        WHEN lower(day) IN ('sa', 'sat', 'saturday') THEN 6
    END;
    IF wanted IS NULL THEN
        RAISE EXCEPTION 'invalid day "%" for NEXT_DAY', day USING ERRCODE = '22023';
    END IF;
    RETURN value::date + ((wanted - extract(dow FROM value)::integer + 6) % 7 + 1);
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.next_day(value timestamp with time zone, day text)
RETURNS date LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.next_day(value::timestamp without time zone, day)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.next_day(value date, day text)
RETURNS date LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.next_day(value::timestamp without time zone, day)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.date_part_year(value timestamp without time zone)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT extract(year FROM value)::integer
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.date_part_year(value timestamp with time zone)
RETURNS integer LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.date_part_year(value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.date_part_year(value date)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.date_part_year(value::timestamp without time zone)
$floci$;

-- Beside PostgreSQL's numeric trunc: the date of a timestamp.
CREATE OR REPLACE FUNCTION pg_catalog.trunc(value timestamp without time zone)
RETURNS date LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value::date
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.trunc(value timestamp with time zone)
RETURNS date LANGUAGE sql STABLE STRICT AS $floci$
    SELECT value::timestamp without time zone::date
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.trunc(value date)
RETURNS date LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value
$floci$;

-- 21. Redshift date/time functions: SYSDATE, DATEADD, DATEDIFF, DATE_PART
CREATE OR REPLACE FUNCTION pg_catalog.sysdate()
RETURNS timestamp without time zone LANGUAGE sql STABLE AS $floci$
    SELECT pg_catalog.transaction_timestamp()::timestamp without time zone
$floci$;

-- floci:pgdate_part-start
CREATE OR REPLACE FUNCTION floci_internal.unsupported_datepart(part text)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    RAISE EXCEPTION 'Datepart "%" is not supported', part USING ERRCODE = '0A000';
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.unsupported_datepart(text) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.normalize_datepart(part text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT CASE
        WHEN lower(btrim(part)) IN ('millennium', 'millennia', 'mil', 'mils') THEN 'millennium'
        WHEN lower(btrim(part)) IN ('century', 'centuries', 'c', 'cent', 'cents') THEN 'century'
        WHEN lower(btrim(part)) IN ('decade', 'decades', 'dec', 'decs') THEN 'decade'
        WHEN lower(btrim(part)) IN ('year', 'years', 'y', 'yr', 'yrs') THEN 'year'
        WHEN lower(btrim(part)) IN ('quarter', 'quarters', 'qtr', 'qtrs') THEN 'quarter'
        WHEN lower(btrim(part)) IN ('month', 'months', 'mon', 'mons') THEN 'month'
        WHEN lower(btrim(part)) IN ('week', 'weeks', 'w') THEN 'week'
        WHEN lower(btrim(part)) IN ('day', 'days', 'd') THEN 'day'
        WHEN lower(btrim(part)) IN ('hour', 'hours', 'h', 'hr', 'hrs') THEN 'hour'
        WHEN lower(btrim(part)) IN ('minute', 'minutes', 'm', 'min', 'mins') THEN 'minute'
        WHEN lower(btrim(part)) IN ('second', 'seconds', 's', 'sec', 'secs') THEN 'second'
        WHEN lower(btrim(part)) IN (
            'millisecond', 'milliseconds', 'ms', 'msec', 'msecs',
            'msecond', 'mseconds', 'millisec', 'millisecs', 'millisecon'
        ) THEN 'millisecond'
        WHEN lower(btrim(part)) IN (
            'microsecond', 'microseconds', 'microsec', 'microsecs',
            'usecond', 'useconds', 'us', 'usec', 'usecs'
        ) THEN 'microsecond'
        ELSE floci_internal.unsupported_datepart(part)
    END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.normalize_datepart(text) TO PUBLIC;

-- DATE_PART, which the proxy renames to PGDATE_PART: its synonym, and the name of its column without an alias.
-- PostgreSQL's date_part stays as it is under its own name.
CREATE OR REPLACE FUNCTION floci_internal.date_part_field(part text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT CASE
        WHEN lower(btrim(part)) IN ('dayofweek', 'dow', 'dw', 'weekday') THEN 'dow'
        WHEN lower(btrim(part)) IN ('dayofyear', 'doy', 'dy', 'yearday') THEN 'doy'
        WHEN lower(btrim(part)) IN ('epoch', 'timezone', 'timezone_hour', 'timezone_minute')
            THEN lower(btrim(part))
        ELSE floci_internal.normalize_datepart(part)
    END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.date_part_field(text) TO PUBLIC;

-- Where Redshift documents another value than PostgreSQL's: the decade of 2000 is 201, not 200, and milliseconds and
-- microseconds are those of the second, without the seconds themselves.
CREATE OR REPLACE FUNCTION floci_internal.redshift_date_part(field text, value double precision)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT CASE field
        WHEN 'decade' THEN value + 1
        WHEN 'millisecond' THEN (value::numeric % 1000)::double precision
        WHEN 'microsecond' THEN (value::numeric % 1000000)::double precision
        ELSE value
    END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.redshift_date_part(text, double precision) TO PUBLIC;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value timestamp without time zone)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.redshift_date_part(
        floci_internal.date_part_field(datepart),
        pg_catalog.date_part(floci_internal.date_part_field(datepart), value)
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value date)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.pgdate_part(datepart, value::timestamp without time zone)
$floci$;

-- An untyped literal resolves to this form, as in DATEADD.
CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value text)
RETURNS double precision LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.pgdate_part(datepart, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value timestamp with time zone)
RETURNS double precision LANGUAGE sql STABLE STRICT AS $floci$
    SELECT floci_internal.redshift_date_part(
        floci_internal.date_part_field(datepart),
        pg_catalog.date_part(floci_internal.date_part_field(datepart), value)
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value time without time zone)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.redshift_date_part(
        floci_internal.date_part_field(datepart),
        pg_catalog.date_part(floci_internal.date_part_field(datepart), value)
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value time with time zone)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.redshift_date_part(
        floci_internal.date_part_field(datepart),
        pg_catalog.date_part(floci_internal.date_part_field(datepart), value)
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.pgdate_part(datepart text, value interval)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.date_part(floci_internal.date_part_field(datepart), value)
$floci$;
-- floci:pgdate_part-end

CREATE OR REPLACE FUNCTION floci_internal.dateadd_interval(datepart text, amount bigint)
RETURNS interval LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    unit text := floci_internal.normalize_datepart(datepart);
BEGIN
    CASE unit
        WHEN 'millennium' THEN RETURN ((amount * 1000)::text || ' years')::interval;
        WHEN 'century' THEN RETURN ((amount * 100)::text || ' years')::interval;
        WHEN 'decade' THEN RETURN ((amount * 10)::text || ' years')::interval;
        WHEN 'year' THEN RETURN (amount::text || ' years')::interval;
        WHEN 'quarter' THEN RETURN ((amount * 3)::text || ' months')::interval;
        WHEN 'month' THEN RETURN (amount::text || ' months')::interval;
        WHEN 'week' THEN RETURN (amount::text || ' weeks')::interval;
        WHEN 'day' THEN RETURN (amount::text || ' days')::interval;
        WHEN 'hour' THEN RETURN (amount::text || ' hours')::interval;
        WHEN 'minute' THEN RETURN (amount::text || ' minutes')::interval;
        WHEN 'second' THEN RETURN (amount::text || ' seconds')::interval;
        WHEN 'millisecond' THEN RETURN (amount::text || ' milliseconds')::interval;
        WHEN 'microsecond' THEN RETURN (amount::text || ' microseconds')::interval;
    END CASE;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.dateadd_interval(text, bigint) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.require_time_datepart(datepart text)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    unit text := floci_internal.normalize_datepart(datepart);
BEGIN
    IF unit NOT IN ('hour', 'minute', 'second', 'millisecond', 'microsecond') THEN
        RAISE EXCEPTION 'Datepart "%" is not supported for time', datepart USING ERRCODE = '0A000';
    END IF;
    RETURN unit;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.require_time_datepart(text) TO PUBLIC;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value timestamp without time zone)
RETURNS timestamp without time zone LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    unit text := floci_internal.normalize_datepart(datepart);
    result timestamp without time zone := value + floci_internal.dateadd_interval(unit, amount);
BEGIN
    -- Adding years to Feb 29 in a non-leap year lands on Mar 1 in Redshift; month, 12 stays Feb 28.
    IF unit IN ('year', 'decade', 'century', 'millennium')
            AND EXTRACT(MONTH FROM value) = 2 AND EXTRACT(DAY FROM value) = 29
            AND EXTRACT(MONTH FROM result) = 2 AND EXTRACT(DAY FROM result) = 28 THEN
        RETURN result + interval '1 day';
    END IF;
    RETURN result;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value date)
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.dateadd(datepart, amount, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value text)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.dateadd(datepart, amount, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value timestamp with time zone)
RETURNS timestamp without time zone LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.dateadd(datepart, amount, value::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value time without time zone)
RETURNS time without time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value + floci_internal.dateadd_interval(floci_internal.require_time_datepart(datepart), amount)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.dateadd(datepart text, amount bigint, value time with time zone)
RETURNS time with time zone LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value + floci_internal.dateadd_interval(floci_internal.require_time_datepart(datepart), amount)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val timestamp without time zone,
    end_val timestamp without time zone
) RETURNS bigint LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    unit text := floci_internal.normalize_datepart(datepart);
BEGIN
    CASE unit
        WHEN 'millennium' THEN
            RETURN EXTRACT(MILLENNIUM FROM end_val)::bigint
                 - EXTRACT(MILLENNIUM FROM start_val)::bigint;
        WHEN 'century' THEN
            RETURN EXTRACT(CENTURY FROM end_val)::bigint
                 - EXTRACT(CENTURY FROM start_val)::bigint;
        WHEN 'decade' THEN
            RETURN floor(EXTRACT(YEAR FROM end_val) / 10.0)::bigint
                 - floor(EXTRACT(YEAR FROM start_val) / 10.0)::bigint;
        WHEN 'year' THEN
            RETURN EXTRACT(YEAR FROM end_val)::bigint - EXTRACT(YEAR FROM start_val)::bigint;
        WHEN 'quarter' THEN
            RETURN (EXTRACT(YEAR FROM end_val)::bigint * 4 + EXTRACT(QUARTER FROM end_val)::bigint)
                 - (EXTRACT(YEAR FROM start_val)::bigint * 4 + EXTRACT(QUARTER FROM start_val)::bigint);
        WHEN 'month' THEN
            RETURN (EXTRACT(YEAR FROM end_val)::bigint * 12 + EXTRACT(MONTH FROM end_val)::bigint)
                 - (EXTRACT(YEAR FROM start_val)::bigint * 12 + EXTRACT(MONTH FROM start_val)::bigint);
        WHEN 'week' THEN
            RETURN ((end_val::date - EXTRACT(DOW FROM end_val)::integer)
                  - (start_val::date - EXTRACT(DOW FROM start_val)::integer))::bigint / 7;
        WHEN 'day' THEN
            RETURN (end_val::date - start_val::date)::bigint;
        WHEN 'hour' THEN
            RETURN (end_val::date - start_val::date)::bigint * 24
                 + EXTRACT(HOUR FROM end_val)::bigint - EXTRACT(HOUR FROM start_val)::bigint;
        WHEN 'minute' THEN
            RETURN (end_val::date - start_val::date)::bigint * 1440
                 + (EXTRACT(HOUR FROM end_val)::bigint * 60 + EXTRACT(MINUTE FROM end_val)::bigint)
                 - (EXTRACT(HOUR FROM start_val)::bigint * 60 + EXTRACT(MINUTE FROM start_val)::bigint);
        WHEN 'second' THEN
            RETURN (end_val::date - start_val::date)::bigint * 86400
                 + (EXTRACT(HOUR FROM end_val)::bigint * 3600
                    + EXTRACT(MINUTE FROM end_val)::bigint * 60
                    + trunc(EXTRACT(SECOND FROM end_val))::bigint)
                 - (EXTRACT(HOUR FROM start_val)::bigint * 3600
                    + EXTRACT(MINUTE FROM start_val)::bigint * 60
                    + trunc(EXTRACT(SECOND FROM start_val))::bigint);
        WHEN 'millisecond' THEN
            RETURN (end_val::date - start_val::date)::bigint * 86400000
                 + ((EXTRACT(HOUR FROM end_val)::bigint * 60 + EXTRACT(MINUTE FROM end_val)::bigint) * 60000
                    + trunc(EXTRACT(MILLISECONDS FROM end_val))::bigint)
                 - ((EXTRACT(HOUR FROM start_val)::bigint * 60 + EXTRACT(MINUTE FROM start_val)::bigint) * 60000
                    + trunc(EXTRACT(MILLISECONDS FROM start_val))::bigint);
        WHEN 'microsecond' THEN
            RETURN (end_val::date - start_val::date)::bigint * 86400000000
                 + ((EXTRACT(HOUR FROM end_val)::bigint * 60 + EXTRACT(MINUTE FROM end_val)::bigint) * 60000000
                    + trunc(EXTRACT(MICROSECONDS FROM end_val))::bigint)
                 - ((EXTRACT(HOUR FROM start_val)::bigint * 60 + EXTRACT(MINUTE FROM start_val)::bigint) * 60000000
                    + trunc(EXTRACT(MICROSECONDS FROM start_val))::bigint);
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(datepart text, start_val date, end_val date)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val::timestamp without time zone, end_val::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(datepart text, start_val text, end_val text)
RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val::timestamp without time zone, end_val::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val text,
    end_val timestamp without time zone
) RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val::timestamp without time zone, end_val)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val timestamp without time zone,
    end_val text
) RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val, end_val::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(datepart text, start_val text, end_val date)
RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val::timestamp without time zone, end_val::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(datepart text, start_val date, end_val text)
RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(datepart, start_val::timestamp without time zone, end_val::timestamp without time zone)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val text,
    end_val timestamp with time zone
) RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(
        datepart,
        start_val::timestamp with time zone::timestamp without time zone,
        end_val::timestamp without time zone
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val timestamp with time zone,
    end_val text
) RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(
        datepart,
        start_val::timestamp without time zone,
        end_val::timestamp with time zone::timestamp without time zone
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val timestamp with time zone,
    end_val timestamp with time zone
) RETURNS bigint LANGUAGE sql STABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(
        datepart,
        start_val::timestamp without time zone,
        end_val::timestamp without time zone
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val time without time zone,
    end_val time without time zone
) RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(
        floci_internal.require_time_datepart(datepart),
        '2000-01-01'::date + start_val,
        '2000-01-01'::date + end_val
    )
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.datediff(
    datepart text,
    start_val time with time zone,
    end_val time with time zone
) RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.datediff(
        datepart,
        (start_val AT TIME ZONE 'UTC')::time without time zone,
        (end_val AT TIME ZONE 'UTC')::time without time zone
    )
$floci$;

-- 22. String, hash, and JSON text functions PostgreSQL 15 does not have.
-- All hash helpers are pure SQL/PL/pgSQL so bootstrap requires no PostgreSQL extensions.

CREATE OR REPLACE FUNCTION pg_catalog.len(value text)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT char_length(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.len(value pg_catalog.varbyte)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT octet_length(value)
$floci$;

-- PostgreSQL's built-in textlen, char_length, and character_length already match LEN for CHAR and VARCHAR.
CREATE OR REPLACE FUNCTION pg_catalog.textlen(value pg_catalog.varbyte)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.len(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.char_length(value pg_catalog.varbyte)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.len(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.character_length(value pg_catalog.varbyte)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.len(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.charindex(sub text, str text)
RETURNS integer LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT strpos(str, sub)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.strtol(numbs text, base integer)
RETURNS bigint LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    digits constant text := '0123456789abcdefghijklmnopqrstuvwxyz';
    cleaned text := lower(btrim(numbs));
    negative boolean := false;
    acc numeric := 0;
    limit_val numeric := 9223372036854775807;
    i integer;
    d integer;
    signed_val numeric;
BEGIN
    IF base < 2 OR base > 36 THEN
        RAISE EXCEPTION 'Invalid base % for STRTOL; expected a value between 2 and 36', base USING ERRCODE = '22023';
    END IF;
    IF numbs = '' OR cleaned = '' OR left(numbs, 2) = '\0' THEN
        RETURN 0;
    END IF;
    IF left(cleaned, 1) = '-' THEN
        negative := true;
        limit_val := 9223372036854775808;
        cleaned := substr(cleaned, 2);
    ELSIF left(cleaned, 1) = '+' THEN
        cleaned := substr(cleaned, 2);
    END IF;
    IF base = 16 AND left(cleaned, 2) = '0x' THEN
        cleaned := substr(cleaned, 3);
    END IF;
    IF cleaned = '' THEN
        RAISE EXCEPTION 'Invalid input syntax for STRTOL: "%"', numbs USING ERRCODE = '22P02';
    END IF;
    FOR i IN 1 .. char_length(cleaned) LOOP
        d := strpos(digits, substr(cleaned, i, 1)) - 1;
        IF d < 0 OR d >= base THEN
            RAISE EXCEPTION 'Invalid input syntax for base %: "%"', base, numbs USING ERRCODE = '22P02';
        END IF;
        acc := acc * base + d;
        IF acc > limit_val THEN
            RAISE EXCEPTION 'Value "%" is out of range for type bigint', numbs USING ERRCODE = '22003';
        END IF;
    END LOOP;
    signed_val := CASE WHEN negative THEN -acc ELSE acc END;
    RETURN signed_val::bigint;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.int_to_bytes(value bigint, byte_count integer, big_endian boolean DEFAULT false)
RETURNS bytea LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    result bytea := ''::bytea;
    i integer;
    shift_index integer;
BEGIN
    FOR i IN 0 .. byte_count - 1 LOOP
        shift_index := CASE WHEN big_endian THEN byte_count - 1 - i ELSE i END;
        result := result || set_byte('\x00'::bytea, 0, ((value >> (shift_index * 8)) & 255)::integer);
    END LOOP;
    RETURN result;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.int_to_bytes(bigint, integer, boolean) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.sha1_bytes(data bytea)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    mask constant bigint := 4294967295;
    bit_len bigint := length(data)::bigint * 8;
    padded bytea := data || '\x80'::bytea;
    pad_len integer;
    h0 bigint := 1732584193;
    h1 bigint := 4023233417;
    h2 bigint := 2562383102;
    h3 bigint := 271733878;
    h4 bigint := 3285377520;
    a bigint;
    b bigint;
    c bigint;
    d bigint;
    e bigint;
    f bigint;
    k bigint;
    temp bigint;
    w bigint[] := array_fill(0::bigint, ARRAY[80]);
    offset_pos integer;
    i integer;
BEGIN
    pad_len := (56 - (length(padded) % 64) + 64) % 64;
    IF pad_len > 0 THEN
        padded := padded || decode(repeat('00', pad_len), 'hex');
    END IF;
    padded := padded || floci_internal.int_to_bytes(bit_len, 8, true);

    offset_pos := 0;
    WHILE offset_pos < length(padded) LOOP
        FOR i IN 0 .. 15 LOOP
            w[i + 1] := ((get_byte(padded, offset_pos + i * 4)::bigint << 24)
                       | (get_byte(padded, offset_pos + i * 4 + 1)::bigint << 16)
                       | (get_byte(padded, offset_pos + i * 4 + 2)::bigint << 8)
                       |  get_byte(padded, offset_pos + i * 4 + 3)::bigint) & mask;
        END LOOP;
        FOR i IN 16 .. 79 LOOP
            temp := w[i - 2] # w[i - 7] # w[i - 13] # w[i - 15];
            w[i + 1] := ((temp << 1) | (temp >> 31)) & mask;
        END LOOP;

        a := h0;
        b := h1;
        c := h2;
        d := h3;
        e := h4;

        FOR i IN 0 .. 79 LOOP
            IF i < 20 THEN
                f := (b & c) | ((mask # b) & d);
                k := 1518500249;
            ELSIF i < 40 THEN
                f := b # c # d;
                k := 1859775393;
            ELSIF i < 60 THEN
                f := (b & c) | (b & d) | (c & d);
                k := 2400959708;
            ELSE
                f := b # c # d;
                k := 3395469782;
            END IF;
            temp := ((((a << 5) | (a >> 27)) & mask) + f + e + k + w[i + 1]) & mask;
            e := d;
            d := c;
            c := ((b << 30) | (b >> 2)) & mask;
            b := a;
            a := temp;
        END LOOP;

        h0 := (h0 + a) & mask;
        h1 := (h1 + b) & mask;
        h2 := (h2 + c) & mask;
        h3 := (h3 + d) & mask;
        h4 := (h4 + e) & mask;

        offset_pos := offset_pos + 64;
    END LOOP;

    RETURN lpad(to_hex(h0), 8, '0')
        || lpad(to_hex(h1), 8, '0')
        || lpad(to_hex(h2), 8, '0')
        || lpad(to_hex(h3), 8, '0')
        || lpad(to_hex(h4), 8, '0');
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.sha1_bytes(bytea) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.fnv_hash_bytes(data bytea, seed bigint DEFAULT -3750763034362895579)
RETURNS bigint LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    fnv_prime constant numeric := 1099511628211;
    two_64 constant numeric := 18446744073709551616;
    two_63 constant numeric := 9223372036854775808;
    h bigint := seed;
    u numeric;
    i integer;
BEGIN
    FOR i IN 0 .. length(data) - 1 LOOP
        h := h # get_byte(data, i)::bigint;
        u := CASE WHEN h < 0 THEN h::numeric + two_64 ELSE h::numeric END;
        u := mod(u * fnv_prime, two_64);
        h := CASE WHEN u >= two_63 THEN (u - two_64)::bigint ELSE u::bigint END;
    END LOOP;
    RETURN h;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.fnv_hash_bytes(bytea, bigint) TO PUBLIC;

-- Casting character(n) to text strips its blank padding, so the padding is added back from the stored length.
CREATE OR REPLACE FUNCTION floci_internal.char_to_bytes(value character)
RETURNS bytea LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT convert_to(value::text || repeat(' ', octet_length(value) - octet_length(value::text)), 'UTF8')
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.char_to_bytes(character) TO PUBLIC;

CREATE OR REPLACE FUNCTION floci_internal.crc32c_bytes(data bytea)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    mask constant bigint := 4294967295;
    poly constant bigint := 2197175160;
    crc bigint := mask;
    i integer;
    j integer;
BEGIN
    FOR i IN 0 .. length(data) - 1 LOOP
        crc := crc # get_byte(data, i)::bigint;
        FOR j IN 1 .. 8 LOOP
            IF (crc & 1) = 1 THEN
                crc := (crc >> 1) # poly;
            ELSE
                crc := crc >> 1;
            END IF;
        END LOOP;
    END LOOP;
    RETURN lpad(to_hex(crc # mask), 8, '0');
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.crc32c_bytes(bytea) TO PUBLIC;

CREATE OR REPLACE FUNCTION pg_catalog.sha2(value pg_catalog.varbyte, bits integer)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    CASE bits
        WHEN 0, 256 THEN RETURN encode(sha256(value), 'hex');
        WHEN 224 THEN RETURN encode(sha224(value), 'hex');
        WHEN 384 THEN RETURN encode(sha384(value), 'hex');
        WHEN 512 THEN RETURN encode(sha512(value), 'hex');
        ELSE
            RETURN '';
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.sha2(value text, bits integer)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.sha2(convert_to(value, 'UTF8')::pg_catalog.varbyte, bits)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.func_sha1(value pg_catalog.varbyte)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.sha1_bytes(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.func_sha1(value text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.sha1_bytes(convert_to(value, 'UTF8'))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.sha1(value pg_catalog.varbyte)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.func_sha1(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.sha1(value text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.func_sha1(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.sha(value pg_catalog.varbyte)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.func_sha1(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.sha(value text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.func_sha1(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value text)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(convert_to(value, 'UTF8'))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value text, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(convert_to(value, 'UTF8'), seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value character)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.char_to_bytes(value))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value character, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.char_to_bytes(value), seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value pg_catalog.varbyte)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value pg_catalog.varbyte, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(value, seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value smallint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value::bigint, 2))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value smallint, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value::bigint, 2), seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value integer)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value::bigint, 4))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value integer, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value::bigint, 4), seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value, 8))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value bigint, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(floci_internal.int_to_bytes(value, 8), seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value boolean)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(CASE WHEN value THEN '\x01'::bytea ELSE '\x00'::bytea END)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.fnv_hash(value boolean, seed bigint)
RETURNS bigint LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.fnv_hash_bytes(CASE WHEN value THEN '\x01'::bytea ELSE '\x00'::bytea END, seed)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.crc32(value pg_catalog.varbyte)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.crc32c_bytes(value)
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.crc32(value text)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT floci_internal.crc32c_bytes(convert_to(value, 'UTF8'))
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.is_valid_json(json_string text)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    RETURN jsonb_typeof(json_string::jsonb) = 'object';
EXCEPTION WHEN OTHERS THEN
    RETURN false;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.is_valid_json_array(json_string text)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    RETURN jsonb_typeof(json_string::jsonb) = 'array';
EXCEPTION WHEN OTHERS THEN
    RETURN false;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.json_extract_array_element_text(
    json_string text,
    pos integer,
    null_if_invalid boolean
) RETURNS text LANGUAGE plpgsql IMMUTABLE AS $floci$
DECLARE
    doc json;
    elem json;
BEGIN
    IF json_string IS NULL OR pos IS NULL THEN
        RETURN NULL;
    END IF;
    BEGIN
        doc := json_string::json;
    EXCEPTION WHEN OTHERS THEN
        IF COALESCE(null_if_invalid, false) THEN
            RETURN NULL;
        END IF;
        RAISE EXCEPTION 'Invalid JSON string for JSON_EXTRACT_ARRAY_ELEMENT_TEXT' USING ERRCODE = '22023';
    END;
    IF json_typeof(doc) <> 'array' THEN
        IF COALESCE(null_if_invalid, false) THEN
            RETURN NULL;
        END IF;
        RAISE EXCEPTION 'JSON value is not an array for JSON_EXTRACT_ARRAY_ELEMENT_TEXT' USING ERRCODE = '22023';
    END IF;
    IF pos < 0 OR pos >= json_array_length(doc) THEN
        RETURN NULL;
    END IF;
    elem := doc -> pos;
    IF json_typeof(elem) = 'null' THEN
        RETURN NULL;
    END IF;
    IF json_typeof(elem) = 'string' THEN
        RETURN doc ->> pos;
    END IF;
    RETURN elem::text;
END
$floci$;

CREATE OR REPLACE FUNCTION pg_catalog.json_extract_array_element_text(json_string text, pos integer)
RETURNS text LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT pg_catalog.json_extract_array_element_text(json_string, pos, false)
$floci$;

-- 23. Conditional expressions
-- The proxy rewrites DECODE with several search values into a CASE over this lookup. Element 1 is the expression and
-- the rest are its search values. Returns the subscript of the first match, treating two NULLs as equal, or NULL.
CREATE OR REPLACE FUNCTION floci_internal.decode_index(candidates anyarray)
RETURNS integer LANGUAGE sql IMMUTABLE AS $floci$
    SELECT array_position(candidates, candidates[1], 2)
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.decode_index(anyarray) TO PUBLIC;

-- 24. LISTAGG, MEDIAN and RATIO_TO_REPORT
-- The proxy rewrites a plain LISTAGG into string_agg inside this check of the maximum VARCHAR size.
CREATE OR REPLACE FUNCTION floci_internal.listagg(result text)
RETURNS character varying LANGUAGE plpgsql IMMUTABLE AS $floci$
BEGIN
    IF octet_length(result) > 65535 THEN
        RAISE EXCEPTION 'Result size exceeds LISTAGG limit' USING ERRCODE = 'program_limit_exceeded';
    END IF;
    RETURN result;
END
$floci$;

-- PostgreSQL takes neither ORDER BY nor DISTINCT in an aggregate used as a window function, and orders DISTINCT values
-- only by themselves, so the proxy rewrites a LISTAGG with OVER or DISTINCT into the aggregate below, which collects
-- its rows and orders them at the end.
DO $floci$
BEGIN
    IF to_regtype('floci_internal.listagg_item') IS NULL THEN
        CREATE TYPE floci_internal.listagg_item AS (
            value text, delimiter text, is_distinct boolean, keys jsonb[], descending boolean[]);
    END IF;
END
$floci$;

-- A WITHIN GROUP expression as jsonb, which orders strings, numbers and booleans as their own types do. jsonb has no
-- infinity or NaN, so these take a string, which sorts before every number, or a boolean, which sorts after.
CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value text)
RETURNS jsonb LANGUAGE sql IMMUTABLE AS $floci$
    SELECT to_jsonb(value)
$floci$;

-- For every number type, and for BOOLEAN.
CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value anyelement)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT CASE value::text WHEN 'NaN' THEN 'true'::jsonb WHEN 'Infinity' THEN 'false'::jsonb ELSE to_jsonb(value) END
$floci$;

-- A point in time or an interval is its number of seconds, because its text does not always sort as it does.
CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value date)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value timestamp without time zone)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value timestamp with time zone)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value time without time zone)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value time with time zone)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_key(value interval)
RETURNS jsonb LANGUAGE sql STABLE AS $floci$
    SELECT floci_internal.listagg_key(extract(epoch FROM value))
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.listagg_result(items floci_internal.listagg_item[])
RETURNS character varying LANGUAGE plpgsql STABLE AS $floci$
DECLARE
    result text;
    first_delimiter text := (items[1]).delimiter;
BEGIN
    -- Redshift documents the delimiter as a constant.
    IF EXISTS (SELECT FROM unnest(items) AS i WHERE i.delimiter IS DISTINCT FROM first_delimiter) THEN
        RAISE EXCEPTION 'LISTAGG delimiter must be a constant' USING ERRCODE = 'invalid_parameter_value';
    END IF;
    WITH item AS MATERIALIZED (
        -- Equal rows of a DISTINCT list are merged before the sort, which is the slow part.
        SELECT i.value, i.delimiter, i.is_distinct, i.keys, i.descending, min(i.ord) AS ord
        FROM unnest(items) WITH ORDINALITY AS i(value, delimiter, is_distinct, keys, descending, ord)
        WHERE i.value <> ''
        GROUP BY i.value, i.delimiter, i.is_distinct, i.keys, i.descending,
                 CASE WHEN i.is_distinct THEN 0 ELSE i.ord END
    ), key_rank AS (
        SELECT item.ord, k.pos,
               dense_rank() OVER (PARTITION BY k.pos ORDER BY k.key)
                   * CASE WHEN item.descending[k.pos] THEN -1 ELSE 1 END AS place
        FROM item CROSS JOIN LATERAL unnest(item.keys) WITH ORDINALITY AS k(key, pos)
    ), sort_key AS (
        SELECT key_rank.ord, array_agg(key_rank.place ORDER BY key_rank.pos) AS places
        FROM key_rank GROUP BY key_rank.ord
    ), ranked AS (
        SELECT item.value, item.delimiter, item.is_distinct,
               row_number() OVER (ORDER BY sort_key.places, item.ord) AS place
        FROM item LEFT JOIN sort_key ON sort_key.ord = item.ord
    ), numbered AS (
        -- DISTINCT ignores trailing blanks and keeps the first of the values that are equal without them.
        SELECT ranked.value, ranked.delimiter, ranked.place, ranked.is_distinct,
               row_number() OVER (PARTITION BY rtrim(ranked.value, ' ') ORDER BY ranked.place) AS occurrence
        FROM ranked
    )
    SELECT string_agg(numbered.value, coalesce(numbered.delimiter, '') ORDER BY numbered.place) INTO result
    FROM numbered WHERE numbered.occurrence = 1 OR NOT numbered.is_distinct;
    RETURN floci_internal.listagg(result);
END
$floci$;

CREATE OR REPLACE AGGREGATE floci_internal.listagg(floci_internal.listagg_item) (
    SFUNC = pg_catalog.array_append,
    STYPE = floci_internal.listagg_item[],
    FINALFUNC = floci_internal.listagg_result
);

-- The proxy adds the total, which a function of one row cannot read. A total of zero has no ratios.
CREATE OR REPLACE FUNCTION floci_internal.ratio_to_report(value double precision, total double precision)
RETURNS double precision LANGUAGE sql IMMUTABLE STRICT AS $floci$
    SELECT value / nullif(total, 0)
$floci$;

-- The ratios of a whole window in the order of its rows, for a value that must not be computed twice.
CREATE OR REPLACE FUNCTION floci_internal.ratios(items double precision[])
RETURNS double precision[] LANGUAGE sql IMMUTABLE AS $floci$
    SELECT array_agg(floci_internal.ratio_to_report(i.v, (SELECT sum(u.v) FROM unnest(items) AS u(v))) ORDER BY i.ord)
    FROM unnest(items) WITH ORDINALITY AS i(v, ord)
$floci$;

CREATE OR REPLACE AGGREGATE floci_internal.ratio_to_report(double precision) (
    SFUNC = pg_catalog.array_append, STYPE = double precision[], FINALFUNC = floci_internal.ratios);

-- percentile_cont is not a window function in PostgreSQL, so MEDIAN is an aggregate of its own.
-- This returns the two middle values, which are the same one when their number is odd. It is PL/pgSQL to keep its plan
-- between groups: PostgreSQL plans an SQL function called by another again for each group.
CREATE OR REPLACE FUNCTION floci_internal.median_middle(items anyarray)
RETURNS anyarray LANGUAGE plpgsql IMMUTABLE AS $floci$
DECLARE
    sorted items%TYPE := ARRAY(SELECT u.v FROM unnest(items) AS u(v) WHERE u.v IS NOT NULL ORDER BY u.v);
    n integer := cardinality(sorted);
BEGIN
    RETURN ARRAY[sorted[(n + 1) / 2], sorted[n / 2 + 1]];
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.median_exact(items anyarray)
RETURNS numeric LANGUAGE sql IMMUTABLE AS $floci$
    SELECT low::text::numeric + (high::text::numeric - low::text::numeric) * 0.5
    FROM (SELECT m.v[1] AS low, m.v[2] AS high FROM floci_internal.median_middle(items) AS m(v)) AS middle
$floci$;

-- The difference of two values with opposite signs can overflow, and the sum of two with the same sign.
CREATE OR REPLACE FUNCTION floci_internal.median_float(items double precision[])
RETURNS double precision LANGUAGE sql IMMUTABLE AS $floci$
    SELECT CASE WHEN low = high THEN low
                WHEN low < 0 AND high > 0 THEN (low + high) * 0.5
                ELSE low + (high - low) * 0.5 END
    FROM (SELECT m.v[1] AS low, m.v[2] AS high FROM floci_internal.median_middle(items) AS m(v)) AS middle
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.median_date(items date[])
RETURNS date LANGUAGE sql IMMUTABLE AS $floci$
    SELECT CASE WHEN low = high THEN low ELSE low + (high - low) / 2 END
    FROM (SELECT m.v[1] AS low, m.v[2] AS high FROM floci_internal.median_middle(items) AS m(v)) AS middle
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.median_timestamp(items timestamp without time zone[])
RETURNS timestamp without time zone LANGUAGE sql IMMUTABLE AS $floci$
    SELECT CASE WHEN low = high THEN low ELSE low + (high - low) * 0.5 END
    FROM (SELECT m.v[1] AS low, m.v[2] AS high FROM floci_internal.median_middle(items) AS m(v)) AS middle
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.median_timestamptz(items timestamp with time zone[])
RETURNS timestamp with time zone LANGUAGE sql STABLE AS $floci$
    SELECT CASE WHEN low = high THEN low
                ELSE low + make_interval(secs => extract(epoch FROM high - low)::double precision * 0.5) END
    FROM (SELECT m.v[1] AS low, m.v[2] AS high FROM floci_internal.median_middle(items) AS m(v)) AS middle
$floci$;

CREATE OR REPLACE AGGREGATE pg_catalog.median(smallint) (
    SFUNC = pg_catalog.array_append, STYPE = smallint[], FINALFUNC = floci_internal.median_exact);

CREATE OR REPLACE AGGREGATE pg_catalog.median(integer) (
    SFUNC = pg_catalog.array_append, STYPE = integer[], FINALFUNC = floci_internal.median_exact);

CREATE OR REPLACE AGGREGATE pg_catalog.median(bigint) (
    SFUNC = pg_catalog.array_append, STYPE = bigint[], FINALFUNC = floci_internal.median_exact);

CREATE OR REPLACE AGGREGATE pg_catalog.median(numeric) (
    SFUNC = pg_catalog.array_append, STYPE = numeric[], FINALFUNC = floci_internal.median_exact);

CREATE OR REPLACE AGGREGATE pg_catalog.median(double precision) (
    SFUNC = pg_catalog.array_append, STYPE = double precision[], FINALFUNC = floci_internal.median_float);

CREATE OR REPLACE AGGREGATE pg_catalog.median(date) (
    SFUNC = pg_catalog.array_append, STYPE = date[], FINALFUNC = floci_internal.median_date);

CREATE OR REPLACE AGGREGATE pg_catalog.median(timestamp without time zone) (
    SFUNC = pg_catalog.array_append, STYPE = timestamp without time zone[], FINALFUNC = floci_internal.median_timestamp);

CREATE OR REPLACE AGGREGATE pg_catalog.median(timestamp with time zone) (
    SFUNC = pg_catalog.array_append, STYPE = timestamp with time zone[], FINALFUNC = floci_internal.median_timestamptz);

GRANT USAGE ON TYPE floci_internal.listagg_item TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(text) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(anyelement) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg(text) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(time without time zone) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(date) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(timestamp without time zone) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(timestamp with time zone) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(time with time zone) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_key(interval) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg_result(floci_internal.listagg_item[]) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.listagg(floci_internal.listagg_item) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.ratio_to_report(double precision, double precision) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.ratios(double precision[]) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.ratio_to_report(double precision) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_middle(anyarray) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_exact(anyarray) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_float(double precision[]) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_date(date[]) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_timestamp(timestamp without time zone[]) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.median_timestamptz(timestamp with time zone[]) TO PUBLIC;

-- 25. SUPER PartiQL navigation and lax casting
CREATE OR REPLACE FUNCTION floci_internal.super_field(doc pg_catalog.super, field text)
RETURNS pg_catalog.super LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(doc) <> 'object' THEN
        RETURN NULL;
    END IF;
    RETURN (doc -> field)::pg_catalog.super;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_subscript(doc pg_catalog.super, field text)
RETURNS pg_catalog.super LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(doc) = 'array' THEN
        IF field ~ '^[0-9]+$' THEN
            RETURN floci_internal.super_subscript(doc, field::bigint);
        END IF;
        RETURN NULL;
    END IF;
    RETURN floci_internal.super_field(doc, field);
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_subscript(doc pg_catalog.super, idx bigint)
RETURNS pg_catalog.super LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF idx < 0 OR jsonb_typeof(doc) <> 'array'
       OR idx >= jsonb_array_length(doc) THEN
        RETURN NULL;
    END IF;
    RETURN (doc -> idx::integer)::pg_catalog.super;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_text(value pg_catalog.super)
RETURNS text LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    CASE jsonb_typeof(value)
        WHEN 'string' THEN
            RETURN value #>> '{}';
        WHEN 'number', 'boolean' THEN
            RETURN value::text;
        ELSE
            RETURN NULL;
    END CASE;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_int2(value pg_catalog.super)
RETURNS smallint LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::numeric::smallint;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_int4(value pg_catalog.super)
RETURNS integer LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::numeric::integer;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_int8(value pg_catalog.super)
RETURNS bigint LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::numeric::bigint;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_numeric(value pg_catalog.super)
RETURNS numeric LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::numeric;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_numeric(value pg_catalog.super,
                                                           precision_arg integer,
                                                           scale_arg integer)
RETURNS numeric LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    num numeric;
    rounded numeric;
BEGIN
    IF jsonb_typeof(value) <> 'number' OR precision_arg <= 0 THEN
        RETURN NULL;
    END IF;
    num := (value::text)::numeric;
    rounded := round(num, scale_arg);
    IF abs(rounded) >= power(10::numeric, precision_arg - scale_arg) THEN
        RETURN NULL;
    END IF;
    RETURN rounded;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_float4(value pg_catalog.super)
RETURNS real LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::real;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_float8(value pg_catalog.super)
RETURNS double precision LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'number' THEN
        RETURN NULL;
    END IF;
    RETURN (value::text)::double precision;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_bool(value pg_catalog.super)
RETURNS boolean LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
DECLARE
    num numeric;
BEGIN
    IF jsonb_typeof(value) = 'boolean' THEN
        RETURN (value::text)::boolean;
    END IF;
    IF jsonb_typeof(value) = 'number' THEN
        num := (value::text)::numeric;
        IF scale(num) = 0 THEN
            RETURN num <> 0;
        END IF;
    END IF;
    RETURN NULL;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_date(value pg_catalog.super)
RETURNS date LANGUAGE plpgsql STABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'string' THEN
        RETURN NULL;
    END IF;
    RETURN (value #>> '{}')::date;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_timestamp(value pg_catalog.super)
RETURNS timestamp without time zone LANGUAGE plpgsql STABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'string' THEN
        RETURN NULL;
    END IF;
    RETURN (value #>> '{}')::timestamp without time zone;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_to_timestamptz(value pg_catalog.super)
RETURNS timestamp with time zone LANGUAGE plpgsql STABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(value) <> 'string' THEN
        RETURN NULL;
    END IF;
    RETURN (value #>> '{}')::timestamp with time zone;
EXCEPTION WHEN OTHERS THEN
    RETURN NULL;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.super_field(pg_catalog.super, text) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_subscript(pg_catalog.super, text) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_subscript(pg_catalog.super, bigint) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_text(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_int2(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_int4(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_int8(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_numeric(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_numeric(pg_catalog.super, integer, integer) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_float4(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_float8(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_bool(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_date(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_timestamp(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_to_timestamptz(pg_catalog.super) TO PUBLIC;

-- 26. SUPER array unnesting in FROM. A value that is not an array has no elements.
CREATE OR REPLACE FUNCTION floci_internal.super_unnest(doc pg_catalog.super)
RETURNS SETOF pg_catalog.super LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(doc) = 'array' THEN
        RETURN QUERY SELECT e.value::pg_catalog.super FROM jsonb_array_elements(doc) AS e(value);
    END IF;
END
$floci$;

CREATE OR REPLACE FUNCTION floci_internal.super_unnest_at(doc pg_catalog.super)
RETURNS TABLE (element pg_catalog.super, index bigint) LANGUAGE plpgsql IMMUTABLE STRICT AS $floci$
BEGIN
    IF jsonb_typeof(doc) = 'array' THEN
        RETURN QUERY SELECT e.value::pg_catalog.super, e.position - 1
            FROM jsonb_array_elements(doc) WITH ORDINALITY AS e(value, position);
    END IF;
END
$floci$;

GRANT EXECUTE ON FUNCTION floci_internal.super_unnest(pg_catalog.super) TO PUBLIC;
GRANT EXECUTE ON FUNCTION floci_internal.super_unnest_at(pg_catalog.super) TO PUBLIC;

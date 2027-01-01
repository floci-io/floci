package io.floci.aws.services.redshift;

import io.floci.aws.services.redshift.proxy.RedshiftDateSqlRewriter;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the bootstrap script defines, checked without a database; the Docker tests run it. */
class RedshiftBootstrapSqlTest {

    private static final List<String> MIXED_VARCHAR_DATEDIFF_SIGNATURES = List.of(
            "pg_catalog.datediff(\n    datepart text,\n    start_val text,\n    end_val timestamp without time zone\n)",
            "pg_catalog.datediff(\n    datepart text,\n    start_val timestamp without time zone,\n    end_val text\n)",
            "pg_catalog.datediff(datepart text, start_val text, end_val date)",
            "pg_catalog.datediff(datepart text, start_val date, end_val text)",
            "pg_catalog.datediff(\n    datepart text,\n    start_val text,\n    end_val timestamp with time zone\n)",
            "pg_catalog.datediff(\n    datepart text,\n    start_val timestamp with time zone,\n    end_val text\n)");

    private static String bootstrap() throws IOException {
        try (InputStream in = RedshiftBootstrapSqlTest.class.getResourceAsStream("/redshift/bootstrap-catalog.sql")) {
            assertNotNull(in);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    @Test
    void definesTheVarbyteAndSuperDomainsOnceEach() throws IOException {
        String sql = bootstrap();

        assertEquals(1, count(sql, "CREATE DOMAIN pg_catalog.varbyte AS bytea;"));
        assertEquals(1, count(sql, "CREATE DOMAIN pg_catalog.super AS jsonb;"));
        // Run again on a database that has them, so each is created only when absent.
        assertTrue(sql.contains("t.typname = 'varbyte') THEN"));
        assertTrue(sql.contains("t.typname = 'super') THEN"));
    }

    @Test
    void definesEachVarbyteAndSuperFunctionWithItsArgumentTypes() throws IOException {
        String sql = bootstrap();

        for (String signature : List.of(
                "pg_catalog.from_varbyte(value pg_catalog.varbyte, format text)",
                "pg_catalog.to_varbyte(value text, format text)",
                "pg_catalog.json_parse(value text)",
                "pg_catalog.json_parse(value pg_catalog.varbyte)",
                "pg_catalog.can_json_parse(value text)",
                "pg_catalog.can_json_parse(value pg_catalog.varbyte)",
                "pg_catalog.json_serialize(value pg_catalog.super)",
                "pg_catalog.json_typeof(value pg_catalog.super)")) {
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
        }
    }

    @Test
    void exposesModelStateWithTheWidthRedshiftDocuments() throws IOException {
        assertEquals(1, count(bootstrap(), "m.model_state::char(128) AS model_state"));
    }

    @Test
    void restrictsSvvMlModelInfoToOwnerOrSuperuser() throws IOException {
        String sql = bootstrap();
        int start = sql.indexOf("CREATE OR REPLACE VIEW pg_catalog.svv_ml_model_info");
        assertTrue(start >= 0);
        int end = sql.indexOf(';', start);
        assertTrue(end > start);
        String view = sql.substring(start, end);

        assertTrue(view.contains("m.user_name = current_user"));
        assertTrue(view.contains("rolname = current_user"));
        assertFalse(view.contains("session_user"));
        assertTrue(view.contains("rolsuper"));
        assertFalse(view.contains("has_schema_privilege"));
    }

    @Test
    void definesEachDateAndTimeFunctionForATimestampADateAndATimestampWithTimeZone() throws IOException {
        String sql = bootstrap();

        assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION pg_catalog.getdate()"));
        for (String signature : List.of(
                "pg_catalog.convert_timezone(source text, target text, value %s)",
                "pg_catalog.convert_timezone(target text, value %s)",
                "pg_catalog.last_day(value %s)",
                "pg_catalog.add_months(value %s, months integer)",
                "pg_catalog.months_between(later %1$s, earlier %1$s)",
                "pg_catalog.next_day(value %s, day text)",
                "pg_catalog.date_part_year(value %s)",
                "pg_catalog.trunc(value %s)")) {
            for (String type : List.of("timestamp without time zone", "date", "timestamp with time zone")) {
                String function = String.format(signature, type);
                assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + function), function);
            }
        }
    }

    @Test
    void definesConvertTimezoneForAnUntypedLiteralSoItIsNotReadAsATimestampWithTimeZone() throws IOException {
        String sql = bootstrap();

        for (String signature : List.of(
                "pg_catalog.convert_timezone(source text, target text, value text)",
                "pg_catalog.convert_timezone(target text, value text)")) {
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
        }
    }

    @Test
    void readsATimestampWithTimeZoneInTheSessionTimeZoneInConvertTimezone() throws IOException {
        String sql = bootstrap();

        for (String signature : List.of(
                "pg_catalog.convert_timezone(source text, target text, value timestamp with time zone)",
                "pg_catalog.convert_timezone(target text, value timestamp with time zone)")) {
            String body = functionBody(sql, signature);
            assertTrue(body.contains("value::timestamp without time zone"), signature);
            assertFalse(body.contains("AT TIME ZONE"), signature);
        }
    }

    @Test
    void readsGetdateFromTheStartOfTheStatementAndNotOfTheTransaction() throws IOException {
        String getdate = functionBody(bootstrap(), "pg_catalog.getdate()");

        assertTrue(getdate.contains("statement_timestamp()"));
        assertFalse(getdate.contains("now()"));
    }

    @Test
    void closesEveryDollarQuotedBodyItOpens() throws IOException {
        assertEquals(0, count(bootstrap(), "$floci$") % 2);
    }

    @Test
    void putsTheVarbyteAndSuperSectionAfterTheGrantsAndRevokesSoAFailureInItNeverSkipsThem() throws IOException {
        String sql = bootstrap();
        int section = sql.indexOf("-- 18. VARBYTE and SUPER");

        assertTrue(section > sql.lastIndexOf("REVOKE EXECUTE ON FUNCTION"));
        assertTrue(section > sql.lastIndexOf("GRANT SELECT ON ALL TABLES IN SCHEMA pg_catalog TO PUBLIC;"));
    }

    @Test
    void putsTheDateAndTimeSectionAfterTheGrantsAndRevokesSoAFailureInItNeverSkipsThem() throws IOException {
        String sql = bootstrap();
        int section = sql.indexOf("-- 20. Date and time functions");

        assertTrue(section > sql.lastIndexOf("REVOKE EXECUTE ON FUNCTION"));
        assertTrue(section > sql.lastIndexOf("GRANT SELECT ON ALL TABLES IN SCHEMA pg_catalog TO PUBLIC;"));
    }

    @Test
    void definesSysdateDateaddAndDatediffOverloadsOnceEach() throws IOException {
        String sql = bootstrap();

        for (String signature : List.of(
                "pg_catalog.sysdate()",
                "floci_internal.unsupported_datepart(part text)",
                "floci_internal.normalize_datepart(part text)",
                "floci_internal.dateadd_interval(datepart text, amount bigint)",
                "floci_internal.require_time_datepart(datepart text)",
                "pg_catalog.dateadd(datepart text, amount bigint, value timestamp without time zone)",
                "pg_catalog.dateadd(datepart text, amount bigint, value date)",
                "pg_catalog.dateadd(datepart text, amount bigint, value text)",
                "pg_catalog.dateadd(datepart text, amount bigint, value timestamp with time zone)",
                "pg_catalog.dateadd(datepart text, amount bigint, value time without time zone)",
                "pg_catalog.dateadd(datepart text, amount bigint, value time with time zone)",
                "pg_catalog.datediff(\n    datepart text,\n    start_val timestamp without time zone,\n    end_val timestamp without time zone\n)",
                "pg_catalog.datediff(datepart text, start_val date, end_val date)",
                "pg_catalog.datediff(datepart text, start_val text, end_val text)",
                "pg_catalog.datediff(\n    datepart text,\n    start_val timestamp with time zone,\n    end_val timestamp with time zone\n)",
                "pg_catalog.datediff(\n    datepart text,\n    start_val time without time zone,\n    end_val time without time zone\n)",
                "pg_catalog.datediff(\n    datepart text,\n    start_val time with time zone,\n    end_val time with time zone\n)")) {
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
        }
        for (String signature : MIXED_VARCHAR_DATEDIFF_SIGNATURES) {
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
        }
    }

    @Test
    void normalizeDatepartCoversEverySupportedDatepartWordFromRewriter() throws IOException {
        String body = functionBody(bootstrap(), "floci_internal.normalize_datepart(part text)");
        for (String word : RedshiftDateSqlRewriter.SUPPORTED_DATEPART_WORDS) {
            assertTrue(body.contains("'" + word + "'"), "Missing datepart in normalize_datepart: " + word);
        }
    }

    @Test
    void definesPgdatePartForEveryTypeDatePartTakesAndEveryDatepartOfTheRewriter() throws IOException {
        String sql = bootstrap();
        assertEquals(1, count(sql, "GRANT EXECUTE ON FUNCTION floci_internal.unsupported_datepart(text) TO PUBLIC;"));
        assertTrue(functionHeader(sql, "floci_internal.normalize_datepart(part text)").contains("LANGUAGE sql"));
        assertTrue(functionHeader(sql, "floci_internal.date_part_field(part text)").contains("LANGUAGE sql"));
        for (String type : List.of("timestamp without time zone", "date", "text", "timestamp with time zone",
                "time without time zone", "time with time zone", "interval")) {
            String signature = "pg_catalog.pgdate_part(datepart text, value " + type + ")";
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
            assertTrue(functionHeader(sql, signature).contains("RETURNS double precision"), signature);
            assertFalse(functionBody(sql, signature).contains("FROM ("), signature);
        }
        String body = functionBody(sql, "floci_internal.date_part_field(part text)");
        for (String word : RedshiftDateSqlRewriter.EXTRACT_ONLY_DATEPART_WORDS) {
            assertTrue(body.contains("'" + word + "'"), "Missing datepart in date_part_field: " + word);
        }
    }

    @Test
    void sysdateFollowsTheSessionTimeZoneFromTransactionStart() throws IOException {
        String body = functionBody(bootstrap(), "pg_catalog.sysdate()");
        assertTrue(body.contains("transaction_timestamp()::timestamp without time zone"));
        assertFalse(body.contains("AT TIME ZONE 'UTC'"));
    }

    @Test
    void dateaddAndDatediffConvertTimestamptzInTheSessionTimeZoneAndReturnTimestamp() throws IOException {
        String sql = bootstrap();
        String dateaddTz = "pg_catalog.dateadd(datepart text, amount bigint, value timestamp with time zone)";
        String dateaddTzHeader = functionHeader(sql, dateaddTz);
        assertTrue(dateaddTzHeader.contains("RETURNS timestamp without time zone"));
        assertTrue(dateaddTzHeader.contains("STABLE"));
        assertTrue(functionBody(sql, dateaddTz).contains("value::timestamp without time zone"));

        String datediffTz = "pg_catalog.datediff(\n"
                + "    datepart text,\n"
                + "    start_val timestamp with time zone,\n"
                + "    end_val timestamp with time zone\n"
                + ")";
        String datediffTzHeader = functionHeader(sql, datediffTz);
        assertTrue(datediffTzHeader.contains("STABLE"));
        String datediffTzBody = functionBody(sql, datediffTz);
        assertTrue(datediffTzBody.contains("start_val::timestamp without time zone"));
        assertTrue(datediffTzBody.contains("end_val::timestamp without time zone"));
        assertFalse(datediffTzBody.contains("AT TIME ZONE"));

        for (String signature : MIXED_VARCHAR_DATEDIFF_SIGNATURES) {
            if (!signature.contains("timestamp with time zone")) {
                continue;
            }
            String header = functionHeader(sql, signature);
            assertTrue(header.contains("STABLE"), signature);
            String body = functionBody(sql, signature);
            if (signature.contains("start_val text")) {
                assertTrue(body.contains("start_val::timestamp with time zone::timestamp without time zone"), signature);
                assertTrue(body.contains("end_val::timestamp without time zone"), signature);
            } else {
                assertTrue(body.contains("start_val::timestamp without time zone"), signature);
                assertTrue(body.contains("end_val::timestamp with time zone::timestamp without time zone"), signature);
            }
            assertFalse(body.contains("AT TIME ZONE"), signature);
        }
    }

    @Test
    void dateaddAndDatediffTextOverloadsAreStable() throws IOException {
        String sql = bootstrap();
        for (String signature : List.of(
                "pg_catalog.dateadd(datepart text, amount bigint, value text)",
                "pg_catalog.datediff(datepart text, start_val text, end_val text)")) {
            String header = functionHeader(sql, signature);
            assertTrue(header.contains("STABLE"), signature);
            assertFalse(header.contains("IMMUTABLE"), signature);
        }
        for (String signature : MIXED_VARCHAR_DATEDIFF_SIGNATURES) {
            String header = functionHeader(sql, signature);
            assertTrue(header.contains("STABLE"), signature);
            assertFalse(header.contains("IMMUTABLE"), signature);
        }
    }

    @Test
    void definesStringHashAndJsonTextFunctionsOnceEach() throws IOException {
        String sql = bootstrap();

        for (String signature : List.of(
                "pg_catalog.len(value text)",
                "pg_catalog.len(value pg_catalog.varbyte)",
                "pg_catalog.textlen(value pg_catalog.varbyte)",
                "pg_catalog.char_length(value pg_catalog.varbyte)",
                "pg_catalog.character_length(value pg_catalog.varbyte)",
                "pg_catalog.charindex(sub text, str text)",
                "pg_catalog.strtol(numbs text, base integer)",
                "floci_internal.sha1_bytes(data bytea)",
                "floci_internal.fnv_hash_bytes(data bytea, seed bigint DEFAULT -3750763034362895579)",
                "floci_internal.int_to_bytes(value bigint, byte_count integer, big_endian boolean DEFAULT false)",
                "floci_internal.char_to_bytes(value character)",
                "floci_internal.crc32c_bytes(data bytea)",
                "pg_catalog.sha2(value pg_catalog.varbyte, bits integer)",
                "pg_catalog.sha2(value text, bits integer)",
                "pg_catalog.func_sha1(value pg_catalog.varbyte)",
                "pg_catalog.func_sha1(value text)",
                "pg_catalog.sha1(value pg_catalog.varbyte)",
                "pg_catalog.sha1(value text)",
                "pg_catalog.sha(value pg_catalog.varbyte)",
                "pg_catalog.sha(value text)",
                "pg_catalog.fnv_hash(value text)",
                "pg_catalog.fnv_hash(value text, seed bigint)",
                "pg_catalog.fnv_hash(value character)",
                "pg_catalog.fnv_hash(value character, seed bigint)",
                "pg_catalog.fnv_hash(value pg_catalog.varbyte)",
                "pg_catalog.fnv_hash(value pg_catalog.varbyte, seed bigint)",
                "pg_catalog.fnv_hash(value smallint)",
                "pg_catalog.fnv_hash(value smallint, seed bigint)",
                "pg_catalog.fnv_hash(value integer)",
                "pg_catalog.fnv_hash(value integer, seed bigint)",
                "pg_catalog.fnv_hash(value bigint)",
                "pg_catalog.fnv_hash(value bigint, seed bigint)",
                "pg_catalog.fnv_hash(value boolean)",
                "pg_catalog.fnv_hash(value boolean, seed bigint)",
                "pg_catalog.crc32(value pg_catalog.varbyte)",
                "pg_catalog.crc32(value text)",
                "pg_catalog.is_valid_json(json_string text)",
                "pg_catalog.is_valid_json_array(json_string text)",
                "pg_catalog.json_extract_array_element_text(\n    json_string text,\n    pos integer,\n    null_if_invalid boolean\n)",
                "pg_catalog.json_extract_array_element_text(json_string text, pos integer)")) {
            assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION " + signature), signature);
        }
    }

    @Test
    void definesTheDecodeHelperOnceAndGrantsItToPublic() throws IOException {
        String sql = bootstrap();

        assertEquals(1, count(sql, "CREATE OR REPLACE FUNCTION floci_internal.decode_index(candidates anyarray)"));
        assertEquals(1, count(sql, "GRANT EXECUTE ON FUNCTION floci_internal.decode_index(anyarray) TO PUBLIC;"));
    }

    @Test
    void putsStringHashAndJsonSectionAfterGrantsAndGrantsItsHelpersToPublic() throws IOException {
        String sql = bootstrap();
        int section = sql.indexOf("-- 22. String, hash, and JSON text functions");

        assertTrue(section > sql.lastIndexOf("REVOKE EXECUTE ON FUNCTION"));
        assertTrue(section > sql.lastIndexOf("GRANT SELECT ON ALL TABLES IN SCHEMA pg_catalog TO PUBLIC;"));
        for (String grant : List.of(
                "GRANT EXECUTE ON FUNCTION floci_internal.sha1_bytes(bytea) TO PUBLIC;",
                "GRANT EXECUTE ON FUNCTION floci_internal.fnv_hash_bytes(bytea, bigint) TO PUBLIC;",
                "GRANT EXECUTE ON FUNCTION floci_internal.int_to_bytes(bigint, integer, boolean) TO PUBLIC;",
                "GRANT EXECUTE ON FUNCTION floci_internal.char_to_bytes(character) TO PUBLIC;",
                "GRANT EXECUTE ON FUNCTION floci_internal.crc32c_bytes(bytea) TO PUBLIC;")) {
            assertEquals(1, count(sql, grant), grant);
        }
    }

    @Test
    void definesMedianForEachDocumentedTypeAndGrantsTheAggregateHelpersToPublic() throws IOException {
        String sql = bootstrap();

        for (String type : List.of("smallint", "integer", "bigint", "numeric", "double precision", "date",
                "timestamp without time zone", "timestamp with time zone")) {
            assertEquals(1, count(sql, "CREATE OR REPLACE AGGREGATE pg_catalog.median(" + type + ")"), type);
        }
        assertEquals(1, count(sql, "CREATE OR REPLACE AGGREGATE floci_internal.listagg(floci_internal.listagg_item)"));
        for (String helper : List.of("listagg(floci_internal.listagg_item)", "listagg_key(anyelement)",
                "listagg(text)", "listagg_key(time without time zone)", "ratio_to_report(double precision)",
                "listagg_result(floci_internal.listagg_item[])", "ratio_to_report(double precision, double precision)",
                "ratios(double precision[])", "median_middle(anyarray)",
                "median_exact(anyarray)", "median_float(double precision[])", "median_date(date[])")) {
            assertEquals(1, count(sql, "GRANT EXECUTE ON FUNCTION floci_internal." + helper + " TO PUBLIC;"), helper);
        }
    }

    private static String functionHeader(String sql, String signature) {
        int start = sql.indexOf("CREATE OR REPLACE FUNCTION " + signature);
        assertTrue(start >= 0, signature);
        int open = sql.indexOf("$floci$", start);
        return sql.substring(start, open);
    }

    private static String functionBody(String sql, String signature) {
        int start = sql.indexOf("CREATE OR REPLACE FUNCTION " + signature);
        assertTrue(start >= 0, signature);
        int open = sql.indexOf("$floci$", start);
        return sql.substring(open, sql.indexOf("$floci$", open + 1));
    }

    private static int count(String text, String part) {
        int count = 0;
        for (int at = text.indexOf(part); at >= 0; at = text.indexOf(part, at + part.length())) {
            count++;
        }
        return count;
    }
    @Test
    void definesSysMonitoringViewsWithSecurityBarrierAndPerSessionFiltering() throws IOException {
        String sql = bootstrap();

        assertEquals(1, count(sql, "CREATE TABLE IF NOT EXISTS floci_internal.query_history"));
        assertEquals(1, count(sql, "REVOKE ALL ON TABLE floci_internal.query_history FROM PUBLIC;"));
        assertEquals(1, count(sql, "CREATE TABLE IF NOT EXISTS floci_internal.copy_load_history"));
        assertEquals(1, count(sql, "REVOKE ALL ON TABLE floci_internal.copy_load_history FROM PUBLIC;"));

        int fnStart = sql.indexOf("CREATE OR REPLACE FUNCTION floci_internal.can_see_session_rows");
        assertTrue(fnStart >= 0, "Missing shared visibility helper function");
        String fnBody = sql.substring(fnStart, sql.indexOf("$$;", fnStart) + 3);
        assertTrue(fnBody.contains("rolname = session_user"), "Visibility helper must filter by session_user");
        assertTrue(fnBody.contains("rolsuper"), "Visibility helper must allow superusers");

        for (String viewName : List.of("sys_query_history", "sys_load_history", "sys_load_error_detail")) {
            String header = "CREATE OR REPLACE VIEW pg_catalog." + viewName + " WITH (security_barrier = true) AS";
            int start = sql.indexOf(header);
            assertTrue(start >= 0, "Missing security_barrier view " + viewName);
            int end = sql.indexOf(';', start);
            assertTrue(end > start);
            String view = sql.substring(start, end);
            assertTrue(view.contains("floci_internal.can_see_session_rows("),
                    viewName + " must delegate visibility to floci_internal.can_see_session_rows");
            assertEquals(1, count(sql, "REVOKE ALL ON TABLE pg_catalog." + viewName + " FROM PUBLIC;"), viewName);
            assertEquals(1, count(sql, "GRANT SELECT ON TABLE pg_catalog." + viewName + " TO PUBLIC;"), viewName);
        }

        int qStart = sql.indexOf("CREATE OR REPLACE VIEW pg_catalog.sys_query_history");
        String qView = sql.substring(qStart, sql.indexOf(';', qStart));
        for (String col : List.of("user_id", "query_id", "status", "start_time", "end_time",
                "elapsed_time", "error_message", "returned_rows", "returned_bytes", "query_text",
                "service_class_id", "username", "query_uuid")) {
            assertTrue(qView.contains(col), "sys_query_history missing " + col);
        }

        int lStart = sql.indexOf("CREATE OR REPLACE VIEW pg_catalog.sys_load_history");
        String lView = sql.substring(lStart, sql.indexOf(';', lStart));
        for (String col : List.of("user_id", "query_id", "status", "table_name", "start_time",
                "end_time", "duration", "data_source", "file_format", "loaded_rows", "loaded_bytes",
                "source_file_count", "source_file_bytes", "file_count_scanned", "file_bytes_scanned",
                "error_count", "copy_job_id")) {
            assertTrue(lView.contains(col), "sys_load_history missing " + col);
        }

        int eStart = sql.indexOf("CREATE OR REPLACE VIEW pg_catalog.sys_load_error_detail");
        String eView = sql.substring(eStart, sql.indexOf(';', eStart));
        assertTrue(eView.contains("FROM floci_internal.copy_load_errors"));
        for (String col : List.of("user_id", "query_id", "transaction_id", "session_id", "database_name",
                "table_id", "start_time", "file_name", "line_number", "column_name", "column_type",
                "column_length", "position", "error_code", "error_message")) {
            assertTrue(eView.contains(col), "sys_load_error_detail missing " + col);
        }
    }

}

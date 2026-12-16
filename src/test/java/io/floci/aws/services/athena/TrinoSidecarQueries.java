package io.floci.aws.services.athena;

import io.floci.aws.services.floci.duck.FlociDuckClient;

import java.util.List;
import java.util.Map;

/**
 * Trino SQL run on the floci-duck sidecar the way Athena runs a query that reads no table: translated by
 * {@link TrinoSqlCompatibility} and answered with its function macros.
 */
final class TrinoSidecarQueries {

    private TrinoSidecarQueries() {
    }

    /** The first row {@code trinoSql} returns. */
    static Map<String, Object> row(FlociDuckClient duck, String trinoSql) {
        return rows(duck, trinoSql).getFirst();
    }

    /** Every row {@code trinoSql} returns. */
    static List<Map<String, Object>> rows(FlociDuckClient duck, String trinoSql) {
        return duck.query(TrinoSqlCompatibility.translate(trinoSql), TrinoSqlCompatibility.FUNCTION_MACROS);
    }

    /** The Athena type of each column {@code trinoSql} returns. */
    static List<String> types(FlociDuckClient duck, String trinoSql) {
        return duck.query("DESCRIBE " + TrinoSqlCompatibility.translate(trinoSql), TrinoSqlCompatibility.FUNCTION_MACROS)
                .stream()
                .map(column -> AthenaService.athenaType(String.valueOf(column.get("column_type"))))
                .toList();
    }
}

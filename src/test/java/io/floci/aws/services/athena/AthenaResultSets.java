package io.floci.aws.services.athena;

import io.floci.aws.services.athena.model.ResultSet;

import java.util.List;

/** Reads {@code GetQueryResults} result sets for the Athena tests. */
final class AthenaResultSets {

    private AthenaResultSets() {
    }

    /** Each row of {@code results}, the header first, as the text of its values, with {@code null} for a NULL. */
    static List<List<String>> values(ResultSet results) {
        return results.getRows().stream()
                .map(row -> row.getData().stream().map(ResultSet.Datum::getVarCharValue).toList())
                .toList();
    }

    /** The type of each column of {@code results}. */
    static List<String> types(ResultSet results) {
        return results.getMetadata().getColumnInfo().stream().map(ResultSet.ColumnInfo::getType).toList();
    }
}

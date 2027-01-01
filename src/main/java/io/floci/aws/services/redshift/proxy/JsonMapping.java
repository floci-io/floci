package io.floci.aws.services.redshift.proxy;

import java.util.List;

/**
 * How COPY finds the value of each target column in a JSON record.
 *
 * @param columns    the names of the target columns, in load order
 * @param ignoreCase whether a name matches a JSON key in any case ({@code 'auto ignorecase'})
 * @param paths      the expressions that say where each value is, or null to match the names with the JSON keys
 */
record JsonMapping(List<String> columns, boolean ignoreCase, JsonPaths paths) {

    JsonMapping {
        if (paths != null && !columns.isEmpty()) {
            paths.requireOnePerColumn(columns.size());
        }
    }

    static JsonMapping of(S3CopySimulator.CopyInput input, List<String> discoveredColumns) {
        CopyStatementParser.S3CopyFrom spec = input.spec();
        return new JsonMapping(S3CopySimulator.jsonColumns(spec, discoveredColumns), spec.jsonAutoIgnoreCase(),
                input.jsonPaths());
    }
}

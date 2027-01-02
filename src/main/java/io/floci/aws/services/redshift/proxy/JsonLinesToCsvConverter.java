package io.floci.aws.services.redshift.proxy;

import io.floci.aws.core.common.CsvFields;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

final class JsonLinesToCsvConverter {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String SQLSTATE_INTERNAL = "22P04";
    private static final byte[] ROW_END = {'\n'};

    private JsonLinesToCsvConverter() {
    }

    static void convert(InputStream in, List<String> targetColumns, OutputStream out) throws IOException {
        convert(in, targetColumns, out, false);
    }

    static void convert(InputStream in, List<String> targetColumns, OutputStream out, boolean ignoreCase) throws IOException {
        convert(in, new JsonMapping(targetColumns, ignoreCase, null), out);
    }

    static void convert(InputStream in, JsonMapping mapping, OutputStream out) throws IOException {
        List<String> targetColumns = mapping.columns();
        boolean ignoreCase = mapping.ignoreCase();
        JsonPaths paths = mapping.paths();
        if (targetColumns == null || targetColumns.isEmpty()) {
            // Catalog-based column discovery for FORMAT AS JSON 'auto' only runs over the Simple
            // Query protocol; over Extended Query the column list is fixed at Parse time, before
            // any backend round trip is possible. This is the only way targetColumns ever arrives
            // empty here, so the message names Extended Query directly instead of guessing.
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "COPY ... FORMAT AS JSON 'auto' requires an explicit column list over the "
                            + "Extended Query protocol; specify columns, or connect with "
                            + "preferQueryMode=simple to use catalog-based column discovery", null);
        }

        List<String> lookupColumns = ignoreCase
                ? targetColumns.stream().map(String::toLowerCase).toList()
                : targetColumns;

        try (JsonParser parser = MAPPER.createParser(in)) {
            while (parser.nextToken() != null) {
                JsonNode rootNode;
                try {
                    rootNode = MAPPER.readTree(parser);
                } catch (JacksonException e) {
                    throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                            "JSON parse error in S3 data: " + e.getMessage(), e);
                }
                if (rootNode == null) {
                    continue;
                }
                if (!rootNode.isObject() && (paths == null || !rootNode.isArray())) {
                    String preview = rootNode.toString();
                    if (preview.length() > 60) {
                        preview = preview.substring(0, 60) + "...";
                    }
                    throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                            "JSON value is not an object" + (paths == null ? ": " : " or array: ") + preview, null);
                }

                Map<String, JsonNode> fieldMap = null;
                if (ignoreCase) {
                    fieldMap = new HashMap<>();
                    Iterator<Map.Entry<String, JsonNode>> fields = rootNode.properties().iterator();
                    while (fields.hasNext()) {
                        Map.Entry<String, JsonNode> entry = fields.next();
                        fieldMap.put(entry.getKey().toLowerCase(), entry.getValue());
                    }
                }

                ByteArrayOutputStream row = new ByteArrayOutputStream();
                for (int i = 0; i < lookupColumns.size(); i++) {
                    if (i > 0) {
                        row.write(',');
                    }
                    String col = lookupColumns.get(i);
                    JsonNode val = paths != null ? paths.value(rootNode, i)
                            : ignoreCase ? fieldMap.get(col) : rootNode.get(col);
                    if (val == null || val.isNull()) {
                        // NULL in Postgres CSV is unquoted empty string
                        continue;
                    }
                    String field;
                    if (val.isNumber() || val.isBoolean()) {
                        field = JsonNodes.asText(val);
                    } else if (val.isString()) {
                        String text = JsonNodes.asText(val);
                        field = text.isEmpty() ? "\"\"" : CsvFields.escape(text);
                    } else {
                        // Nested Object or Array: serialize as JSON text
                        field = CsvFields.escape(MAPPER.writeValueAsString(val));
                    }
                    append(row, field.getBytes(StandardCharsets.UTF_8), paths);
                }
                append(row, ROW_END, paths);
                row.writeTo(out);
            }
        } catch (JacksonException | IOException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            throw new S3CopySimulator.S3TransferException(SQLSTATE_INTERNAL,
                    "JSON parse error in S3 data: " + cause.getMessage(), cause);
        }
        out.flush();
    }

    /** Several expressions can select the same large value, so the row can be many times the size of its record. */
    private static void append(ByteArrayOutputStream row, byte[] bytes, JsonPaths paths) {
        if (paths != null && (long) row.size() + bytes.length > S3CopySimulator.COPY_TRANSFORM_MAX_OBJECT_BYTES) {
            throw S3CopySimulator.transformedRecordTooLarge();
        }
        row.writeBytes(bytes);
    }
}

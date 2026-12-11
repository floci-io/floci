package io.floci.aws.services.elasticache.metrics;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The reply of a Valkey server's {@code INFO}: "Lines can contain a section name (starting with a # character) or a
 * property. All the properties are in the form of {@code field:value} terminated by {@code \r\n}." A per-command or
 * per-error property holds fields of its own, {@code cmdstat_XXX:calls=XXX,usec=XXX,...} and
 * {@code errorstat_XXX:count=XXX}, which {@link #subfields} reads.
 */
record ValkeyInfo(Map<String, String> fields) {

    ValkeyInfo {
        fields = Map.copyOf(fields);
    }

    static ValkeyInfo parse(String reply) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (String line : reply.split("\r?\n")) {
            int colon = line.indexOf(':');
            if (!line.isEmpty() && line.charAt(0) != '#' && colon > 0) {
                fields.put(line.substring(0, colon), line.substring(colon + 1).trim());
            }
        }
        return new ValkeyInfo(fields);
    }

    /** The value of {@code field}; null when the server does not report it. */
    String field(String field) {
        return fields.get(field);
    }

    /** The fields of a property's value, {@code calls=3,usec=12}; a part without {@code =} is not one. */
    static Map<String, String> subfields(String value) {
        Map<String, String> subfields = new LinkedHashMap<>();
        for (String part : value.split(",")) {
            int equals = part.indexOf('=');
            if (equals > 0) {
                subfields.put(part.substring(0, equals), part.substring(equals + 1));
            }
        }
        return subfields;
    }
}

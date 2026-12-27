package io.floci.aws.services.dms.migration;

/** Builds table-mapping documents for the tests of the code that reads them. */
final class MappingRules {

    private MappingRules() {
    }

    static String rules(String... rules) {
        return "{\"rules\":[" + String.join(",", rules) + "]}";
    }

    static String transformation(String id, String target, String action, String locator, String extra) {
        return "{\"rule-type\":\"transformation\",\"rule-id\":\"" + id + "\",\"rule-name\":\"" + id + "\","
                + "\"rule-target\":\"" + target + "\",\"object-locator\":{" + locator + "},"
                + "\"rule-action\":\"" + action + "\"" + extra + "}";
    }

    static TableMappings mappings(String... rules) {
        return TableMappings.parse(rules(rules));
    }

    static String selection(String id, String action, String schema, String table) {
        return selectionRule(id, action, locator(schema, table), "");
    }

    static String selectionOfType(String id, String action, String schema, String table, String type) {
        return selectionRule(id, action, locator(schema, table) + ",\"table-type\":\"" + type + "\"", "");
    }

    static String include(String id, String schema, String table, int loadOrder) {
        return selectionRule(id, "include", locator(schema, table), ",\"load-order\":" + loadOrder);
    }

    private static String locator(String schema, String table) {
        return "\"schema-name\":\"" + schema + "\",\"table-name\":\"" + table + "\"";
    }

    private static String selectionRule(String id, String action, String locator, String extra) {
        return "{\"rule-type\":\"selection\",\"rule-id\":\"" + id + "\",\"rule-name\":\"" + id + "\","
                + "\"object-locator\":{" + locator + "},\"rule-action\":\"" + action + "\"" + extra + "}";
    }
}

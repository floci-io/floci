package io.floci.aws.services.bcmdataexports;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The tables an export can query, read once from the vendored {@code aws/bcm-data-exports-tables.json}, which
 * tools/aws/regen_bcm_data_exports_tables.py copies from the user guide's "Data Exports table dictionary" and the
 * sample response of {@code ListTables}. They are the same in every account.
 */
final class BcmDataExportsTables {

    static final String RESOURCE_NAME = "aws/bcm-data-exports-tables.json";

    private static final String ENABLED = "TRUE";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** A configuration of a table: {@code defaultValue} is null where AWS gives none, {@code validValues} empty for free text. */
    record Property(String name, String description, String defaultValue, List<String> validValues) {
    }

    /**
     * A column of a table: {@code type} is null where AWS gives none, {@code addedBy} and {@code removedBy} name the
     * configuration the column depends on, or are null.
     */
    record Column(String name, String type, String description, String addedBy, String removedBy) {

        boolean isIn(Map<String, String> properties) {
            return (addedBy == null || ENABLED.equals(properties.get(addedBy)))
                    && (removedBy == null || !ENABLED.equals(properties.get(removedBy)));
        }
    }

    record Table(String name, String description, List<Property> properties, List<Column> columns) {

        /** The table's configurations as a request sets them, with the default of each it leaves out. */
        Map<String, String> configured(Map<String, String> requested) {
            Map<String, String> configured = new LinkedHashMap<>();
            for (Property property : properties) {
                String value = requested.getOrDefault(property.name(), property.defaultValue());
                if (value == null) {
                    continue;
                }
                if (!property.validValues().isEmpty() && !property.validValues().contains(value)) {
                    throw invalid("Table property " + property.name() + " must be one of " + property.validValues() + ".");
                }
                configured.put(property.name(), value);
            }
            for (String name : requested.keySet()) {
                if (!configured.containsKey(name)) {
                    throw invalid("Table " + this.name + " has no property " + name + ".");
                }
            }
            return configured;
        }

        /** The columns the table has with these configurations. */
        List<Column> schema(Map<String, String> configured) {
            return columns.stream().filter(column -> column.isIn(configured)).toList();
        }
    }

    private static final class Holder {
        static final List<Table> TABLES = VendoredResources.read(RESOURCE_NAME, "Data Exports table dictionary",
                BcmDataExportsTables::parse);
    }

    private BcmDataExportsTables() {
    }

    static Table table(String name) {
        return Holder.TABLES.stream().filter(table -> table.name().equals(name)).findFirst()
                .orElseThrow(() -> invalid("Table " + name + " does not exist."));
    }

    static PaginatedResult<Table> list(Integer maxResults, String nextToken) {
        return Pagination.paginate(Holder.TABLES, Table::name, maxResults, nextToken,
                BcmDataExportsService.MAX_PAGE_SIZE, BcmDataExportsService.MAX_PAGE_SIZE,
                BcmDataExportsService.MAX_TOKEN_LENGTH, "ValidationException", "ListTables");
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static List<Table> parse(InputStream in) throws IOException {
        List<Table> tables = MAPPER.readTree(in).path("tables").valueStream()
                .map(table -> new Table(text(table, "name"), text(table, "description"),
                        table.path("properties").valueStream().map(BcmDataExportsTables::property).toList(),
                        table.path("columns").valueStream().map(BcmDataExportsTables::column).toList()))
                .sorted(Comparator.comparing(Table::name)).toList();
        if (tables.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " lists no table");
        }
        return tables;
    }

    private static Property property(JsonNode node) {
        return new Property(text(node, "name"), text(node, "description"), text(node, "defaultValue"),
                node.path("validValues").valueStream().map(JsonNodes::asText).toList());
    }

    private static Column column(JsonNode node) {
        return new Column(text(node, "name"), text(node, "type"), text(node, "description"), text(node, "addedBy"),
                text(node, "removedBy"));
    }

    private static String text(JsonNode node, String member) {
        return JsonNodes.asText(node.path(member), null);
    }
}

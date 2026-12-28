package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.glue.model.Table;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What GetTables returns of each table, as its AttributesToGet asks.
 *
 * <p>The API reference allows {@code NAME}, and {@code NAME} with {@code TABLE_TYPE}. What AWS answers for the
 * model's other attributes next to {@code NAME} is not known; the whole table is returned for them.
 */
enum GlueTableProjection {

    WHOLE_TABLE, NAME, NAME_AND_TABLE_TYPE;

    private static final String NAME_ATTRIBUTE = "NAME";
    private static final String TABLE_TYPE_ATTRIBUTE = "TABLE_TYPE";
    private static final List<String> ATTRIBUTES =
            List.of(NAME_ATTRIBUTE, TABLE_TYPE_ATTRIBUTE, "DEFAULT", "LATEST_ICEBERG_METADATA");

    /** The projection a request's AttributesToGet asks for, the whole table when it has none. */
    static GlueTableProjection of(JsonNode attributesToGet) {
        if (attributesToGet == null || attributesToGet.isNull()) {
            return WHOLE_TABLE;
        }
        Set<String> attributes = strings(attributesToGet);
        if (attributes.isEmpty()) {
            throw GlueErrors.attributesToGetEmpty();
        }
        for (String attribute : attributes) {
            if (!ATTRIBUTES.contains(attribute)) {
                throw GlueErrors.attributeToGetNotValid(attribute);
            }
        }
        if (!attributes.contains(NAME_ATTRIBUTE)) {
            throw GlueErrors.attributesToGetWithoutName();
        }
        if (attributes.equals(Set.of(NAME_ATTRIBUTE))) {
            return NAME;
        }
        return attributes.equals(Set.of(NAME_ATTRIBUTE, TABLE_TYPE_ATTRIBUTE)) ? NAME_AND_TABLE_TYPE : WHOLE_TABLE;
    }

    /** Anything but a list of strings is a malformed request; the message is Floci's. */
    private static Set<String> strings(JsonNode list) {
        if (!list.isArray() || !list.valueStream().allMatch(JsonNode::isString)) {
            throw new AwsException("SerializationException", "AttributesToGet must be a list of strings", 400);
        }
        return new LinkedHashSet<>(JsonNodes.asTexts(list));
    }

    /**
     * The table as GetTables returns it. A member that was not asked for is left out, not null. AWS keeps the
     * table's database and catalog and the two members with a default; that Retention is then 0 for a table that
     * has one is inferred.
     */
    Object apply(Table table) {
        if (this == WHOLE_TABLE) {
            return GlueService.withReadDefaults(table);
        }
        Map<String, Object> projected = new LinkedHashMap<>();
        projected.put("Name", table.getName());
        projected.put("DatabaseName", table.getDatabaseName());
        if (table.getCatalogId() != null) {
            projected.put("CatalogId", table.getCatalogId());
        }
        projected.put("Retention", 0);
        projected.put("IsRegisteredWithLakeFormation", false);
        if (this == NAME_AND_TABLE_TYPE && table.getTableType() != null) {
            projected.put("TableType", table.getTableType());
        }
        return projected;
    }
}

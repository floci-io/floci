package io.floci.aws.services.glue;

import io.floci.aws.services.glue.model.Database;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What GetDatabases returns of each database, as its AttributesToGet asks.
 *
 * <p>The API reference allows {@code NAME} and {@code TARGET_DATABASE}, and requires {@code NAME}. AWS was recorded
 * only for {@code ["NAME"]}: each database then has its name, its catalog id and an empty
 * CreateTableDefaultPermissions. Floci keeps no target database, so {@code TARGET_DATABASE} answers the same way.
 */
enum GlueDatabaseProjection {

    WHOLE_DATABASE, NAME_ONLY;

    private static final String NAME_ATTRIBUTE = "NAME";
    private static final String TARGET_DATABASE_ATTRIBUTE = "TARGET_DATABASE";
    private static final List<String> ATTRIBUTES = List.of(NAME_ATTRIBUTE, TARGET_DATABASE_ATTRIBUTE);

    /** The projection a request's AttributesToGet asks for, the whole database when it has none. */
    static GlueDatabaseProjection of(JsonNode attributesToGet) {
        if (attributesToGet == null || attributesToGet.isNull()) {
            return WHOLE_DATABASE;
        }
        Set<String> attributes = GlueTableProjection.strings(attributesToGet);
        if (attributes.isEmpty()) {
            throw GlueErrors.attributesToGetEmpty();
        }
        if (!ATTRIBUTES.containsAll(attributes)) {
            throw GlueErrors.attributeToGetNotValid();
        }
        GlueService.requireNameAttribute(attributes);
        return NAME_ONLY;
    }

    /** The database as GetDatabases returns it. A member that was not asked for is left out, not null. */
    Object apply(Database database) {
        if (this == WHOLE_DATABASE) {
            return database;
        }
        Map<String, Object> projected = new LinkedHashMap<>();
        projected.put("Name", database.getName());
        if (database.getCatalogId() != null) {
            projected.put("CatalogId", database.getCatalogId());
        }
        projected.put("CreateTableDefaultPermissions", List.of());
        return projected;
    }
}

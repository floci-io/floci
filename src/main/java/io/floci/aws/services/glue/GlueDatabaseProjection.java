package io.floci.aws.services.glue;

import io.floci.aws.services.glue.model.Database;
import tools.jackson.databind.JsonNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What GetDatabases returns of each database, as its AttributesToGet asks.
 *
 * <p>{@code TARGET_DATABASE} next to {@code NAME} adds nothing: Floci's databases have no TargetDatabase. What AWS
 * answers for it is not known.
 */
enum GlueDatabaseProjection {

    WHOLE_DATABASE, NAME;

    private static final List<String> ATTRIBUTES = List.of(GlueAttributesToGet.NAME, "TARGET_DATABASE");

    /** The projection a request's AttributesToGet asks for, the whole database when it has none. */
    static GlueDatabaseProjection of(JsonNode attributesToGet) {
        return GlueAttributesToGet.read(attributesToGet, ATTRIBUTES).isEmpty() ? WHOLE_DATABASE : NAME;
    }

    /**
     * The database as GetDatabases returns it. AWS was recorded keeping CatalogId next to Name, and an empty
     * CreateTableDefaultPermissions, which Floci's databases do not have. The recorded database had a name only, so
     * that its Description, LocationUri and Parameters are left out is inferred.
     */
    Object apply(Database database) {
        if (this == WHOLE_DATABASE) {
            return database;
        }
        Map<String, Object> projected = new LinkedHashMap<>();
        projected.put("Name", database.getName());
        projected.put("CatalogId", database.getCatalogId());
        return projected;
    }
}

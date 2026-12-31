package io.floci.aws.services.redshiftdata;

import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/** Redshift Data API requests for the service tests. */
final class RedshiftDataRequests {

    private RedshiftDataRequests() {}

    /** Turns {@code request} into a {@code BatchExecuteStatement} request: drops its {@code Sql} and sets {@code Sqls}. */
    static ObjectNode batch(ObjectNode request, String... sqls) {
        ArrayNode statements = request.without("Sql").putArray("Sqls");
        for (String sql : sqls) {
            statements.add(sql);
        }
        return request;
    }
}

package io.floci.aws.services.redshift;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.redshiftdata.RedshiftDataService;
import org.awaitility.Awaitility;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.Set;

/** Waits for statements submitted through the Redshift Data API. */
final class RedshiftDataStatements {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final Set<String> FINAL_STATUSES = Set.of("FINISHED", "FAILED", "ABORTED");

    private RedshiftDataStatements() {}

    /** Returns the statement's description once it has finished, failed or been aborted. */
    static ObjectNode awaitDataStatement(RedshiftDataService service, String statementId) {
        ObjectNode describe = JSON.createObjectNode().put("Id", statementId);
        return Awaitility.await().atMost(Duration.ofSeconds(30)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(50))
                .until(() -> service.describeStatement(describe),
                        status -> FINAL_STATUSES.contains(status.get("Status").asString()));
    }
}

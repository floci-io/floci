package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Checks the modeled part of Security Hub requests. */
final class SecurityHubRequestShapes {

    private static final JsonNode MODEL = VendoredResources.read("aws/securityhub-request-shapes.json",
            "Security Hub request shapes", input -> {
            JsonNode model = JacksonConfig.jsonMapper().readTree(input);
            ObjectNode nonEmptyString = (ObjectNode) model.path("shapes").path("NonEmptyString");
            // Java's dot excludes line breaks, but Security Hub accepts multiline non-blank text.
            nonEmptyString.put("pattern", "(?s:" + JsonNodes.asText(nonEmptyString.path("pattern")) + ")");
            return model;
            });
    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL,
            new RequestConstraintCheck.Messages() {
                @Override
                public AwsException type(String path, String type) {
                    return invalid(path + " must be a " + type + ".");
                }

                @Override
                public AwsException bounds(String path, String type, Long min, Long max, Number size) {
                    if ("BatchImportFindings.Findings".equals(path)) {
                        return invalid("Findings must contain between " + min + " and " + max + " findings.");
                    }
                    if (path.endsWith(".MaxResults")) {
                        SecurityHubPages.checkSize(size.longValue());
                    }
                    return invalid(path + " must be between " + min + " and " + max + ".");
                }

                @Override
                public AwsException pattern(String path, String pattern) {
                    return invalid(path + " does not match the modeled pattern.");
                }

                @Override
                public AwsException enumValue(String path, List<String> values) {
                    return invalid(path + " must be one of " + values + ".");
                }

                @Override
                public AwsException required(String path) {
                    return invalid(path + " is required.");
                }
            });
    private static final Map<String, Map<String, String>> FILTER_KINDS = new ConcurrentHashMap<>();

    private SecurityHubRequestShapes() {
    }

    static void checkFindingsSize(int size) {
        CHECK.checkListSize("BatchImportFindings", "Findings", size);
    }

    static void checkFinding(JsonNode finding) {
        JsonNode modeled = finding.deepCopy();
        if (modeled instanceof ObjectNode object) {
            object.remove("VerificationState");
        }
        CHECK.checkShape("AwsSecurityFinding", modeled);
    }

    static void checkInitialVerificationState(JsonNode value) {
        CHECK.checkShape("VerificationState", value);
    }

    static void check(String operation, JsonNode request) {
        CHECK.check(operation, request);
    }

    /** The attributes the structure {@code shape} filters findings by, with the shape of their conditions. */
    static Map<String, String> filterKinds(String shape) {
        return FILTER_KINDS.computeIfAbsent(shape,
                name -> JsonNodes.asTextMap(MODEL.path("shapes").path(name).path("members")));
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }
}

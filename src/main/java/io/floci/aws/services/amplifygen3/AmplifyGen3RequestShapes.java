package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.RequestConstraintCheck.ViolationOrder;
import io.floci.aws.core.common.SmithyStructureText;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.List;

/**
 * Checks requests against the constraints {@code tools/aws/regen_amplifygen3_shapes.py} generates. The order of the
 * violations and the text of a list of structures follow what AWS answered in the checks of
 * aws/aws-emulator-evaluation-suite.
 */
final class AmplifyGen3RequestShapes {

    static final String INVALID = "ValidationException";

    private static final JsonNode MODEL = VendoredResources.read("aws/amplifygen3-request-shapes.json",
            "Amplify Gen 3 request shapes", input -> JacksonConfig.jsonMapper().readTree(input));
    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL,
            RequestConstraintCheck.standardMessages(INVALID), new ViolationOrder(true, false, false),
            (shapeName, value) -> SmithyStructureText.of(MODEL.path("shapes"), shapeName, value));

    private AmplifyGen3RequestShapes() {
    }

    /** Checks a {@code RestoreBranch} request, whose time the model says nothing about but that it is required. */
    static void checkRestore(JsonNode request) {
        List<String> members = request.hasNonNull("RestoreToTime") ? List.of("BranchArn")
                : List.of("BranchArn", "RestoreToTime");
        refuse(CHECK.violations("RestoreBranch", members, request));
    }

    /** Checks {@code request}, the members of {@code operation} its path, query and body carry together. */
    static void check(String operation, JsonNode request) {
        refuse(CHECK.violations(operation, request));
    }

    private static void refuse(List<String> violations) {
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationException(violations);
        }
    }
}

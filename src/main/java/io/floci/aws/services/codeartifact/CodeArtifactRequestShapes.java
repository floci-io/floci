package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ParameterWindows;
import io.floci.aws.core.common.VendoredResources;

import java.util.Map;

/**
 * What CodeArtifact's requests take, from the vendored {@code aws/codeartifact-request-shapes.json}, generated from
 * botocore's CodeArtifact model by {@code tools/aws/regen_codeartifact_shapes.py}: its {@code parameterWindows}, the
 * values CodeArtifact takes in a member where the member's documentation gives fewer than its range, and the one it
 * reads when a request gives none, the period the user guide sentences
 * {@code tools/aws/fetch_codeartifact_token_lifetimes.py} vendors give it.
 */
final class CodeArtifactRequestShapes {

    private static final String RESOURCE = "aws/codeartifact-request-shapes.json";
    private static final String DESCRIPTION = "CodeArtifact request shapes";

    private static final class Holder {
        static final Map<String, Map<String, ParameterWindows.Window>> WINDOWS = VendoredResources.read(RESOURCE,
                DESCRIPTION, in -> ParameterWindows.read(JacksonConfig.jsonMapper().readTree(in), RESOURCE));
    }

    private CodeArtifactRequestShapes() {
    }

    /** The values CodeArtifact takes in {@code operation}'s {@code member}; refused where its model gives none. */
    static ParameterWindows.Window window(String operation, String member) {
        ParameterWindows.Window window = Holder.WINDOWS.getOrDefault(operation, Map.of()).get(member);
        if (window == null) {
            throw new IllegalStateException(RESOURCE + " has no " + operation + "." + member + " window");
        }
        return window;
    }
}

package io.floci.aws.services.bedrockagentcorecontrol;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.TagFixtures.numberedTags;

final class BedrockAgentCoreTagFixtures {

    static final String EXPECTED_TAG_PATTERN = "[a-zA-Z0-9\\s._:/=+@-]*";

    private BedrockAgentCoreTagFixtures() {
    }

    static List<Map<String, String>> invalidTagMaps() {
        return List.of(numberedTags(0, 51), Map.of("", "value"),
                Map.of("k".repeat(129), "value"), Map.of("bad#key", "value"),
                Map.of("key", "v".repeat(257)), Map.of("key", "bad#value"));
    }

    static List<String> malformedTagBodies() {
        return List.of("{}", "{\"tags\":null}", "{\"tags\":[]}",
                "{\"tags\":{\"key\":1}}", "{\"tags\":{\"key\":null}}", "[]");
    }
}

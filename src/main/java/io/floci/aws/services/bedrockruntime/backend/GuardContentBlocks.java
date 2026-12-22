package io.floci.aws.services.bedrockruntime.backend;

import tools.jackson.databind.JsonNode;

/** Reads the guardContent member of a Converse content block, shared by the guardrail and the proxy. */
public final class GuardContentBlocks {

    private GuardContentBlocks() {
    }

    /** The text of the block's guardContent, missing unless the block guards text. */
    public static JsonNode guardedText(JsonNode block) {
        return block.path("guardContent").path("text").path("text");
    }
}

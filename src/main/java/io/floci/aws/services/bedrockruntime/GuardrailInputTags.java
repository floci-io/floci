package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/** The guardContent input tags of an InvokeModel prompt; the rules are in {@code docs/services/bedrock-runtime.md}. */
final class GuardrailInputTags {

    private static final String PREFIX = "amazon-bedrock-guardrails-guardContent_";
    private static final String INVALID_TAGS = "The provided request contains invalid guardrail input tags.";
    private static final String TEXT = "text";

    /** The Converse request with each tagged text as a guardContent block, and whether only those are checked. */
    record Tagged(ObjectNode request, boolean guardedOnly) {
    }

    private GuardrailInputTags() {
    }

    /**
     * Applies the tags of {@code suffix} to the text blocks of {@code request}'s system prompt and messages. Without a
     * suffix the request is returned as is, checked whole; with one, a tag of any suffix narrows the check.
     */
    static Tagged apply(ObjectNode request, String suffix) {
        if (suffix == null) {
            return new Tagged(request, false);
        }
        ObjectNode tagged = request.deepCopy();
        String open = "<" + PREFIX + suffix + ">";
        String close = "</" + PREFIX + suffix + ">";
        boolean anyTag = split(tagged.path("system"), open, close);
        for (JsonNode message : tagged.path("messages")) {
            anyTag |= split(message.path("content"), open, close);
        }
        return new Tagged(tagged, anyTag);
    }

    /** Replaces each text block of {@code blocks} holding tags with its pieces; returns whether any text has a tag. */
    private static boolean split(JsonNode blocks, String open, String close) {
        if (!(blocks instanceof ArrayNode array)) {
            return false;
        }
        boolean anyTag = false;
        ArrayNode rebuilt = JsonNodeFactory.instance.arrayNode();
        for (JsonNode block : array) {
            String text = block.path(TEXT).stringValue(null);
            if (text == null || !text.contains(open)) {
                anyTag |= text != null && text.contains("<" + PREFIX);
                rebuilt.add(block);
                continue;
            }
            anyTag = true;
            pieces(text, open, close, rebuilt);
        }
        array.removeAll();
        array.addAll(rebuilt);
        return anyTag;
    }

    /** Adds {@code text} as plain text blocks around a {@code guardContent} block for each tagged part. */
    private static void pieces(String text, String open, String close, ArrayNode out) {
        int at = 0;
        int start = text.indexOf(open);
        while (start >= 0) {
            int contentStart = start + open.length();
            int end = text.indexOf(close, contentStart);
            int next = text.indexOf(open, contentStart);
            if (end < 0 || (next >= 0 && next < end)) {
                throw new AwsException("ValidationException", INVALID_TAGS, 400);
            }
            plain(text.substring(at, start), out);
            out.addObject().putObject("guardContent").putObject(TEXT).put(TEXT, text.substring(contentStart, end));
            at = end + close.length();
            start = next;
        }
        plain(text.substring(at), out);
    }

    private static void plain(String text, ArrayNode out) {
        if (!text.isEmpty()) {
            out.addObject().put(TEXT, text);
        }
    }
}

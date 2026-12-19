package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.BinaryNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Checks {@code ApplyGuardrail} against the constraints {@code tools/aws/regen_bedrock_runtime_shapes.py} generates,
 * except the version, which AWS was measured checking by its own pattern (see {@link #VERSION_PATTERN}).
 */
final class ApplyGuardrailRequestShapes {

    private static final String VALIDATION = "ValidationException";
    private static final String VERSION = "guardrailVersion";

    /**
     * The pattern AWS names for a bad version (aws-emulator-evaluation-suite check
     * {@code apply-guardrail-version-length-and-leading-zero-rejected}), not the model's. It answers a nine-digit
     * version as a missing guardrail, so only {@link #VERSION_SHAPE} is enforced here.
     */
    private static final String VERSION_PATTERN = "(([1-9][0-9]{0,7})|(DRAFT)|(ENFORCED))";
    private static final Pattern VERSION_SHAPE = Pattern.compile("[1-9][0-9]*|DRAFT|ENFORCED");

    private static final List<String> BLOCK_MEMBERS = List.of("text", "image");
    private static final List<String> SOURCE_MEMBERS = List.of("bytes");

    private static final JsonNode MODEL = checked();

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL,
            RequestConstraintCheck.standardMessages(VALIDATION));

    private ApplyGuardrailRequestShapes() {
    }

    /** Refuses {@code request}, an {@code ApplyGuardrail} body, with every violation at once. */
    static void check(String identifier, String version, JsonNode request) {
        ObjectNode bound = request instanceof ObjectNode body
                ? body.deepCopy() : JacksonConfig.jsonMapper().createObjectNode();
        bound.put("guardrailIdentifier", identifier).put(VERSION, version);
        List<String> contentViolations = contentViolations(bound.path("content"));
        List<String> violations = new ArrayList<>(CHECK.violations("ApplyGuardrail", bound));
        violations.addAll(contentViolations);
        if (!VERSION_SHAPE.matcher(version).matches()) {
            int at = (int) violations.stream().filter(violation -> violation.contains("'guardrailIdentifier'")).count();
            violations.add(at, "Value '" + version + "' at '" + VERSION + "' failed to satisfy constraint: "
                    + "Member must satisfy regular expression pattern: " + VERSION_PATTERN);
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(VALIDATION, violations);
        }
    }

    /**
     * What the generated shapes cannot hold: a content block and an image source are unions, so exactly one member is
     * set; and an image's bytes arrive Base64-encoded, so they are decoded for the check, which reads a blob's type
     * but not its length, and the model's minimum is checked here. The union wording is Smithy's, not measured.
     */
    private static List<String> contentViolations(JsonNode content) {
        long min = JsonNodes.asLong(MODEL.path("shapes").path("GuardrailImageSourceBytesBlob").path("min"), 0L);
        List<String> violations = new ArrayList<>();
        for (int i = 0; content.isArray() && i < content.size(); i++) {
            String path = "content." + (i + 1) + ".member";
            JsonNode block = content.get(i);
            if (!block.isObject()) {
                continue;
            }
            JsonNode source = block.path("image").path("source");
            List<String> bytes = source instanceof ObjectNode object && object.path("bytes").isString()
                    ? decodeBytes(object, path + ".image.source.bytes", min) : List.of();
            if (setMembers(block, BLOCK_MEMBERS) != 1) {
                violations.add(oneMember(path));
            } else if (source.isObject() && setMembers(source, SOURCE_MEMBERS) != 1) {
                violations.add(oneMember(path + ".image.source"));
            }
            violations.addAll(bytes);
        }
        return violations;
    }

    private static List<String> decodeBytes(ObjectNode source, String path, long min) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(source.path("bytes").stringValue());
        } catch (IllegalArgumentException expected) {
            // Left a string, which the check refuses as the wrong type.
            return List.of();
        }
        source.set("bytes", BinaryNode.valueOf(bytes));
        return bytes.length < min
                ? List.of("Value at '" + path + "' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to " + min)
                : List.of();
    }

    /** How many of a union's {@code members} are set; members the model does not name are ignored. */
    private static int setMembers(JsonNode union, List<String> members) {
        int set = 0;
        for (String member : members) {
            set += union.path(member).isMissingNode() || union.path(member).isNull() ? 0 : 1;
        }
        return set;
    }

    private static String oneMember(String path) {
        return "Value at '" + path + "' failed to satisfy constraint: Member must have exactly one member set";
    }

    private static JsonNode checked() {
        JsonNode generated = VendoredResources.read("aws/bedrock-runtime-request-shapes.json",
                "Bedrock Runtime request shapes", input -> JacksonConfig.jsonMapper().readTree(input));
        ObjectNode model = (ObjectNode) generated.deepCopy();
        ((ObjectNode) model.path("shapes").path("GuardrailVersion")).remove("pattern");
        return model;
    }
}

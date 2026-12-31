package io.floci.aws.services.bedrockruntime;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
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
 * after the path, which AWS was measured judging first by its own rules (apply-guardrail-error-paths and -recovery).
 */
final class ApplyGuardrailRequestShapes {

    private static final String VALIDATION = "ValidationException";
    private static final String VERSION = "guardrailVersion";

    /** The API Reference's {@code ValidationException} for ApplyGuardrail, answered for a union. */
    private static final String INPUT_FAILS = "The input fails to satisfy the constraints specified by Amazon Bedrock.";

    static final String INCORRECT_FORMAT = "Guardrail was enabled but input is in incorrect format.";
    private static final String NOT_VALID = "The provided request is not valid";

    /** The shape of the guardrail ids AWS mints. */
    private static final Pattern GUARDRAIL_ID = Pattern.compile("[a-z0-9]{12}");

    /**
     * The pattern AWS names for a bad version (aws-emulator-evaluation-suite check
     * {@code apply-guardrail-version-length-and-leading-zero-rejected}), not the model's. It answers a nine-digit
     * version as a missing guardrail, so only {@link #VERSION_SHAPE} is enforced here.
     */
    private static final String VERSION_PATTERN = "(([1-9][0-9]{0,7})|(DRAFT)|(ENFORCED))";
    private static final Pattern VERSION_SHAPE = Pattern.compile("[1-9][0-9]*|DRAFT|ENFORCED");
    /** A version AWS answers with {@link #VERSION_PATTERN}; anything else is {@link #NOT_VALID}. */
    private static final Pattern VERSION_LIKE = Pattern.compile("[0-9]+|DRAFT|ENFORCED");

    private static final JsonNode MODEL = checked();

    private static final RequestConstraintCheck CHECK = RequestConstraintCheck.of(MODEL, new Messages());

    private ApplyGuardrailRequestShapes() {
    }

    /** Refuses a misshapen identifier first, then a version that is not a number, DRAFT or ENFORCED. */
    static void checkPath(String region, String identifier, String version) {
        if (misshapen(region, identifier)) {
            throw new AwsException(VALIDATION, INCORRECT_FORMAT, 400);
        }
        if (!VERSION_LIKE.matcher(version).matches()) {
            throw new AwsException(VALIDATION, NOT_VALID, 400);
        }
    }

    /** Whether {@code identifier} is neither shaped like the guardrail ids AWS mints nor an ARN in {@code region}. */
    static boolean misshapen(String region, String identifier) {
        return AwsArnUtils.looksLikeArn(identifier)
                ? AwsArnUtils.regionIfArn(identifier).filter(named -> !named.equals(region)).isPresent()
                : !GUARDRAIL_ID.matcher(identifier).matches();
    }

    /** Refuses a bad path, identifier first, then the body, with every violation at once. */
    static void check(String region, String identifier, String version, JsonNode request) {
        checkPath(region, identifier, version);
        ObjectNode bound = request instanceof ObjectNode body
                ? body.deepCopy() : JacksonConfig.jsonMapper().createObjectNode();
        bound.put("guardrailIdentifier", identifier).put(VERSION, version);
        List<String> bytes = decodeImageBytes(bound.path("content"));
        List<String> violations = new ArrayList<>(CHECK.violations("ApplyGuardrail", bound));
        violations.addAll(bytes);
        if (!VERSION_SHAPE.matcher(version).matches()) {
            violations.addFirst(SmithyValidationErrors.pattern(VERSION, version, VERSION_PATTERN));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(VALIDATION, violations);
        }
    }

    /**
     * An image's bytes arrive Base64-encoded in JSON; they are decoded for the check, which reads a blob's type but not
     * its length, so the model's minimum is checked here, without the value, as the image is sensitive.
     */
    private static List<String> decodeImageBytes(JsonNode content) {
        int min = (int) JsonNodes.asLong(MODEL.path("shapes").path("GuardrailImageSourceBytesBlob").path("min"), 0L);
        List<String> violations = new ArrayList<>();
        for (int i = 0; content.isArray() && i < content.size(); i++) {
            JsonNode source = content.get(i).path("image").path("source");
            if (!(source instanceof ObjectNode object) || !object.path("bytes").isString()) {
                continue;
            }
            byte[] bytes;
            try {
                bytes = Base64.getDecoder().decode(object.path("bytes").stringValue());
            } catch (IllegalArgumentException expected) {
                // Left a string, which the check refuses as the wrong type.
                continue;
            }
            object.set("bytes", BinaryNode.valueOf(bytes));
            if (bytes.length < min) {
                violations.add(SmithyValidationErrors.Violations.WITHOUT_VALUES.lengthTooShort(
                        "content." + (i + 1) + ".member.image.source.bytes", null, min));
            }
        }
        return violations;
    }

    private static JsonNode checked() {
        JsonNode generated = VendoredResources.read("aws/bedrock-runtime-request-shapes.json",
                "Bedrock Runtime request shapes", input -> JacksonConfig.jsonMapper().readTree(input));
        ObjectNode model = (ObjectNode) generated.deepCopy();
        ((ObjectNode) model.path("shapes").path("GuardrailIdentifier")).remove("pattern");
        ((ObjectNode) model.path("shapes").path("GuardrailVersion")).remove("pattern");
        return model;
    }

    /** The standard wording, but a union answered with the API Reference's {@link #INPUT_FAILS}. */
    private static final class Messages extends RequestConstraintCheck.StandardMessages {
        Messages() {
            super(VALIDATION);
        }

        @Override
        public AwsException union(String path) {
            return new AwsException(VALIDATION, INPUT_FAILS, 400);
        }
    }
}

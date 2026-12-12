package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * What KMS's requests take, from the vendored {@code aws/kms-request-shapes.json}, generated from botocore's KMS
 * model by {@code tools/aws/regen_kms_shapes.py}: each operation's input members and the ones it requires, and its
 * {@code keyIdentifiers}, the shape of a KMS key identifier and the members KMS refuses an alias in, each documented
 * as naming the key by its "key ID or key ARN" alone, of an operation the model gives {@code InvalidArnException}.
 * Beside them, {@code keyPolicyNames}, the key policy names an operation's member documents, the one it reads when
 * none is given and the ones it can set; {@code ranges}, each integer member's range as the model gives it;
 * {@code patterns}, each string member's pattern as the model gives it; and {@code parameterWindows}, the values KMS takes in a member where its API reference gives fewer than its range,
 * vendored by {@code tools/aws/fetch_kms_parameter_windows.py}.
 */
final class KmsRequestShapes {

    private static final String RESOURCE = "aws/kms-request-shapes.json";
    private static final String DESCRIPTION = "KMS request shapes";

    private record KeyIdentifiers(String shape, Map<String, List<String>> aliasRefused) {
    }

    /**
     * The key policy names {@code member} takes, the one a request giving none names, and the ones a request can set,
     * every one of {@code valid} when the model limits none.
     */
    record PolicyNames(String member, List<String> valid, String defaultName, List<String> settable) {
    }

    /** The lowest and highest value a member takes. */
    record Range(long min, long max) {
    }

    /** The values KMS takes in a member, and the one it reads when a request gives none. */
    record Window(long min, long max, long defaultValue) {
    }

    private record Readings(Map<String, PolicyNames> policyNames, Map<String, Map<String, Range>> ranges,
            Map<String, Map<String, String>> patterns, Map<String, Map<String, Window>> windows) {
    }

    private static final class Holder {
        static final RequestShapeModel MODEL = RequestShapeModel.load(RESOURCE, DESCRIPTION);
        static final KeyIdentifiers KEYS = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> keyIdentifiers(JacksonConfig.jsonMapper().readTree(in)));
        static final Readings READINGS = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> readings(JacksonConfig.jsonMapper().readTree(in)));
    }

    private KmsRequestShapes() {
    }

    /** Whether the input of {@code operation} has the member {@code member}. */
    static boolean takes(String operation, String member) {
        RequestShapeModel.Shape input = input(operation);
        return input != null && input.members().containsKey(member);
    }

    /** The key identifier members the input of {@code operation} requires, in the order the model requires them. */
    static List<String> requiredKeyMembers(String operation) {
        RequestShapeModel.Shape input = input(operation);
        if (input == null || input.required() == null) {
            return List.of();
        }
        List<String> members = new ArrayList<>();
        for (String member : input.required()) {
            if (Holder.KEYS.shape().equals(input.members().get(member))) {
                members.add(member);
            }
        }
        return members;
    }

    /** The members of {@code operation}'s input KMS refuses an alias in. */
    static List<String> aliasRefused(String operation) {
        return Holder.KEYS.aliasRefused().getOrDefault(operation, List.of());
    }

    /** The key policy names {@code operation} takes; refused for an operation whose model documents none. */
    static PolicyNames policyNames(String operation) {
        return require(Holder.READINGS.policyNames().get(operation), operation + " key policy names");
    }

    /** The range the model gives {@code operation}'s integer {@code member}; refused where it gives none. */
    static Range range(String operation, String member) {
        return require(Holder.READINGS.ranges().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " range");
    }

    /** The pattern the model gives {@code operation}'s string {@code member}; refused where it gives none. */
    static String pattern(String operation, String member) {
        return require(Holder.READINGS.patterns().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " pattern");
    }

    /** The values KMS takes in {@code operation}'s {@code member}; refused where its API reference gives none. */
    static Window window(String operation, String member) {
        return require(Holder.READINGS.windows().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " window");
    }

    private static <T> T require(T reading, String what) {
        if (reading == null) {
            throw new IllegalStateException(RESOURCE + " has no " + what);
        }
        return reading;
    }

    private static RequestShapeModel.Shape input(String operation) {
        String input = Holder.MODEL.operations().get(operation);
        return input == null ? null : Holder.MODEL.shapes().get(input);
    }

    private static KeyIdentifiers keyIdentifiers(JsonNode root) {
        JsonNode section = root.path("keyIdentifiers");
        String shape = JsonNodes.asText(section.path("shape"), "");
        if (shape.isEmpty() || !section.path("aliasRefused").isObject()) {
            throw new IllegalStateException(RESOURCE + " has malformed key identifiers");
        }
        Map<String, List<String>> refused = new HashMap<>();
        section.path("aliasRefused").properties().forEach(operation -> {
            List<String> members = new ArrayList<>();
            operation.getValue().forEach(member -> members.add(JsonNodes.asText(member)));
            refused.put(operation.getKey(), List.copyOf(members));
        });
        return new KeyIdentifiers(shape, Map.copyOf(refused));
    }

    private static Readings readings(JsonNode root) {
        Map<String, PolicyNames> names = new HashMap<>();
        root.path("keyPolicyNames").properties().forEach(operation -> {
            JsonNode entry = operation.getValue();
            List<String> valid = texts(entry.path("valid"));
            List<String> settable = entry.has("settable") ? texts(entry.path("settable")) : valid;
            names.put(operation.getKey(), new PolicyNames(JsonNodes.asText(entry.path("member")), valid,
                    JsonNodes.asText(entry.path("default")), settable));
        });
        Map<String, Map<String, Range>> ranges = new HashMap<>();
        root.path("ranges").properties().forEach(operation -> {
            Map<String, Range> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> members.put(member.getKey(), new Range(
                    JsonNodes.asLong(member.getValue().path("min"), Long.MIN_VALUE),
                    JsonNodes.asLong(member.getValue().path("max"), Long.MAX_VALUE))));
            ranges.put(operation.getKey(), Map.copyOf(members));
        });
        Map<String, Map<String, String>> patterns = new HashMap<>();
        root.path("patterns").properties().forEach(operation -> {
            Map<String, String> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> members.put(member.getKey(),
                    JsonNodes.asText(member.getValue())));
            patterns.put(operation.getKey(), Map.copyOf(members));
        });
        Map<String, Map<String, Window>> windows = new HashMap<>();
        root.path("parameterWindows").properties().forEach(operation -> {
            Map<String, Window> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> {
                JsonNode window = member.getValue();
                if (!window.path("min").isIntegralNumber() || !window.path("max").isIntegralNumber()
                        || !window.path("default").isIntegralNumber()) {
                    throw new IllegalStateException(RESOURCE + " has a malformed window for " + operation.getKey()
                            + "." + member.getKey());
                }
                members.put(member.getKey(), new Window(JsonNodes.longValue(window.path("min")),
                        JsonNodes.longValue(window.path("max")), JsonNodes.longValue(window.path("default"))));
            });
            windows.put(operation.getKey(), Map.copyOf(members));
        });
        if (names.isEmpty() || ranges.isEmpty() || patterns.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no key policy names, ranges or patterns");
        }
        return new Readings(Map.copyOf(names), Map.copyOf(ranges), Map.copyOf(patterns), Map.copyOf(windows));
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(JsonNodes.asText(value)));
        return List.copyOf(values);
    }
}

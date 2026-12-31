package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.ParameterWindows;
import io.floci.aws.core.common.RequestShapeModel;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What KMS's requests take, from the vendored {@code aws/kms-request-shapes.json}, generated from botocore's KMS
 * model by {@code tools/aws/regen_kms_shapes.py}: each operation's input members and the ones it requires, and its
 * {@code keyIdentifiers}, the shape of a KMS key identifier and the members KMS refuses an alias in, each documented
 * as naming the key by its "key ID or key ARN" alone: those of an operation the model gives
 * {@code InvalidArnException}, and those of one it gives {@code NotFoundException} alone, where an alias names no key.
 * Beside them, {@code keyPolicyNames}, the key policy names an operation's member documents, the one it reads when
 * none is given and the ones it can set; {@code ranges}, each integer member's range as the model gives it;
 * {@code lengths}, each string member's length as the model gives it; {@code patterns}, each string member's pattern
 * as the model gives it; {@code parameterWindows}, the values KMS takes in a member where its API reference gives
 * fewer than its range, vendored by {@code tools/aws/fetch_kms_parameter_windows.py}; and {@code resourceQuotas}, the
 * resource quota the developer guide says an operation meets, vendored by
 * {@code tools/aws/fetch_kms_resource_quotas.py}.
 */
final class KmsRequestShapes {

    private static final String RESOURCE = "aws/kms-request-shapes.json";
    private static final String DESCRIPTION = "KMS request shapes";

    private record KeyIdentifiers(String shape, Map<String, List<String>> aliasRefused,
            Map<String, List<String>> aliasNamesNoKey) {
    }

    /**
     * The key policy names {@code member} takes, the one a request giving none names, and the ones a request can set,
     * every one of {@code valid} when the model limits none.
     */
    record PolicyNames(String member, List<String> valid, String defaultName, List<String> settable) {
    }

    /** The lowest and highest value a member takes. */
    record Range(long min, long max) {

        /** Refuses a {@code value} outside the range with KMS's ValidationException, naming it {@code member}. */
        void require(String member, long value) {
            if (value < min) {
                throw SmithyValidationErrors.validationException("Value '" + value + "' at '" + member
                        + "' failed to satisfy constraint: Member must have value greater than or equal to " + min);
            }
            if (max < value) {
                throw SmithyValidationErrors.validationException("Value '" + value + "' at '" + member
                        + "' failed to satisfy constraint: Member must have value less than or equal to " + max);
            }
        }
    }

    /** A resource quota: its name, as the developer guide gives it, and its default value. */
    record Quota(String name, int value) {
    }

    /**
     * The statement the developer guide says is in the key policy of an AWS managed key, its caller's account
     * {@code ${Account}} and its service's ViaService name {@code ${ViaService}}; by the service name an AWS managed
     * key's alias holds after {@code aliasPrefix}, the service whose regional endpoint is its ViaService name, as the
     * guide's table gives it.
     */
    record ManagedKeyPolicy(JsonNode statement, Map<String, String> viaServices, String aliasPrefix) {
    }

    /**
     * The attestation document a request's {@code recipient} holds in its {@code member}, of {@code shape}: the field
     * holding each platform's registers, an enclave's first, the fields it has to have and may have, the lengths of
     * what they hold, the algorithm it is signed with, the ages KMS refuses one at, and the root certificate it chains
     * to; with the names the condition key table gives what KMS computes of it, its {@code age} and the
     * {@code serviceNames} of its registers.
     */
    record Attestation(String recipient, String member, String shape, Range length, String age, String serviceNames,
            List<String> registers, List<String> required, List<String> optional, Range certificateLength,
            Range dataLength, List<Integer> registerLengths, int lastRegister, String digest, int signatureAlgorithm,
            int refusedAgeSeconds, int allowedSkewSeconds, String rootCertificate) {
    }

    private record Readings(Map<String, PolicyNames> policyNames, Map<String, Map<String, Range>> ranges,
            Map<String, Map<String, Range>> lengths, Map<String, Map<String, String>> patterns,
            Map<String, Map<String, ParameterWindows.Window>> windows, Map<String, Quota> quotas,
            String defaultKeyPolicy, ManagedKeyPolicy managedKeyPolicy, Map<String, Map<String, List<String>>> enums,
            Map<String, List<String>> sensitive, Attestation attestation) {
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

    /** The members the input of {@code operation} gives as booleans, in the model's order. */
    static List<String> booleanMembers(String operation) {
        RequestShapeModel.Shape input = input(operation);
        if (input == null) {
            return List.of();
        }
        return input.members().entrySet().stream()
                .filter(member -> {
                    RequestShapeModel.Shape shape = Holder.MODEL.shapes().get(member.getValue());
                    return shape != null && "boolean".equals(shape.type());
                })
                .map(Map.Entry::getKey)
                .toList();
    }

    /**
     * Whether the input of {@code operation} requires the member {@code member}. A member of a structure the input
     * carries is named by its path, such as {@code XksProxyAuthenticationCredential.AccessKeyId}, and is required when
     * that structure requires it.
     */
    static boolean requires(String operation, String member) {
        RequestShapeModel.Shape shape = input(operation);
        String[] path = member.split("\\.");
        for (int i = 0; i < path.length - 1 && shape != null; i++) {
            shape = shape.members() == null ? null : Holder.MODEL.shapes().get(shape.members().get(path[i]));
        }
        return shape != null && shape.required() != null && shape.required().contains(path[path.length - 1]);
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

    /** The members of {@code operation}'s input KMS refuses an alias in with {@code InvalidArnException}. */
    static List<String> aliasRefused(String operation) {
        return Holder.KEYS.aliasRefused().getOrDefault(operation, List.of());
    }

    /**
     * The members of {@code operation}'s input in which an alias is read as a key ID that names no key, answered with
     * the {@code NotFoundException} of one ({@link KmsService#refuseAliases}).
     */
    static List<String> aliasNamesNoKey(String operation) {
        return Holder.KEYS.aliasNamesNoKey().getOrDefault(operation, List.of());
    }

    /** The attestation document a request's recipient holds. */
    static Attestation attestation() {
        return Holder.READINGS.attestation();
    }

    /** The key policy of a key of {@code account} created with none, as botocore's GetKeyPolicy example prints it. */
    static String defaultKeyPolicy(String partition, String account) {
        return Holder.READINGS.defaultKeyPolicy().replace("${Partition}", partition).replace("${Account}", account);
    }

    static ManagedKeyPolicy managedKeyPolicy() {
        return Holder.READINGS.managedKeyPolicy();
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

    /**
     * The shortest and longest value the model gives {@code operation}'s string {@code member}, either bound open where
     * it gives none; refused where it gives neither.
     */
    static Range length(String operation, String member) {
        return require(Holder.READINGS.lengths().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " length");
    }

    /** The pattern the model gives {@code operation}'s string {@code member}; refused where it gives none. */
    static String pattern(String operation, String member) {
        return require(Holder.READINGS.patterns().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " pattern");
    }

    /**
     * The length the model gives {@code operation}'s string {@code member}, as {@link #length} reads it, empty where
     * it gives none.
     */
    static Optional<Range> lengthIfModeled(String operation, String member) {
        return Optional.ofNullable(Holder.READINGS.lengths().getOrDefault(operation, Map.of()).get(member));
    }

    /** The pattern the model gives {@code operation}'s string {@code member}, empty where it gives none. */
    static Optional<String> patternIfModeled(String operation, String member) {
        return Optional.ofNullable(Holder.READINGS.patterns().getOrDefault(operation, Map.of()).get(member));
    }

    /** The values the model allows in {@code operation}'s string {@code member}, empty where it gives no enum. */
    static List<String> enumValues(String operation, String member) {
        return Holder.READINGS.enums().getOrDefault(operation, Map.of()).getOrDefault(member, List.of());
    }

    /**
     * Whether the model marks {@code operation}'s string {@code member} sensitive, so a refusal of its value leaves the
     * value out. A member of a structure the input carries is named by its path, such as
     * {@code XksProxyAuthenticationCredential.AccessKeyId}.
     */
    static boolean sensitive(String operation, String member) {
        return Holder.READINGS.sensitive().getOrDefault(operation, List.of()).contains(member);
    }

    /** The values KMS takes in {@code operation}'s {@code member}; refused where its API reference gives none. */
    static ParameterWindows.Window window(String operation, String member) {
        return require(Holder.READINGS.windows().getOrDefault(operation, Map.of()).get(member),
                operation + "." + member + " window");
    }

    /** The resource quota {@code operation} meets; refused where the developer guide names none it meets. */
    static Quota quota(String operation) {
        return require(Holder.READINGS.quotas().get(operation), operation + " resource quota");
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
        if (shape.isEmpty() || !section.path("aliasRefused").isObject()
                || !section.path("aliasNamesNoKey").isObject()) {
            throw new IllegalStateException(RESOURCE + " has malformed key identifiers");
        }
        return new KeyIdentifiers(shape, membersByOperation(section.path("aliasRefused")),
                membersByOperation(section.path("aliasNamesNoKey")));
    }

    private static Map<String, List<String>> membersByOperation(JsonNode section) {
        Map<String, List<String>> byOperation = new HashMap<>();
        section.properties().forEach(operation -> byOperation.put(operation.getKey(), texts(operation.getValue())));
        return Map.copyOf(byOperation);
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
        Map<String, Map<String, Range>> ranges = rangesByOperation(root.path("ranges"), Long.MIN_VALUE);
        Map<String, Map<String, Range>> lengths = rangesByOperation(root.path("lengths"), 0);
        Map<String, Map<String, String>> patterns = new HashMap<>();
        root.path("patterns").properties().forEach(operation -> {
            Map<String, String> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> members.put(member.getKey(),
                    JsonNodes.asText(member.getValue())));
            patterns.put(operation.getKey(), Map.copyOf(members));
        });
        Map<String, Map<String, ParameterWindows.Window>> windows = ParameterWindows.read(root, RESOURCE);
        Map<String, Quota> quotas = new HashMap<>();
        root.path("resourceQuotas").properties().forEach(operation -> {
            int value = JsonNodes.asInt(operation.getValue().path("value"), 0);
            if (value <= 0) {
                throw new IllegalStateException(RESOURCE + " has a malformed resource quota for " + operation.getKey());
            }
            quotas.put(operation.getKey(), new Quota(JsonNodes.asText(operation.getValue().path("name")), value));
        });
        JsonNode managed = root.path("managedKeyPolicy");
        Map<String, String> viaServices = new HashMap<>();
        managed.path("viaServices").properties().forEach(service -> viaServices.put(service.getKey(),
                JsonNodes.asText(service.getValue())));
        if (names.isEmpty() || ranges.isEmpty() || lengths.isEmpty() || patterns.isEmpty() || quotas.isEmpty()
                || !root.path("defaultKeyPolicy").isObject()
                || !managed.path("statement").isObject() || viaServices.isEmpty()
                || JsonNodes.asText(managed.path("aliasPrefix"), "").isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no key policy names, ranges, lengths, patterns, "
                    + "resource quotas, default key policy or AWS managed key policy");
        }
        return new Readings(Map.copyOf(names), ranges, lengths, Map.copyOf(patterns), Map.copyOf(windows),
                Map.copyOf(quotas), root.path("defaultKeyPolicy").toString(),
                new ManagedKeyPolicy(managed.path("statement"), Map.copyOf(viaServices),
                        JsonNodes.asText(managed.path("aliasPrefix"))),
                enumsByOperation(root.path("enums")), membersByOperation(root.path("sensitive")),
                attestation(root.path("attestation")));
    }

    private static Attestation attestation(JsonNode section) {
        List<Integer> lengths = new ArrayList<>();
        section.path("registerLengths").forEach(length -> lengths.add(JsonNodes.asInt(length, 0)));
        Attestation read = new Attestation(JsonNodes.asText(section.path("recipient"), ""),
                JsonNodes.asText(section.path("member"), ""), JsonNodes.asText(section.path("shape"), ""),
                bounds(section.path("length")), JsonNodes.asText(section.path("age"), ""),
                JsonNodes.asText(section.path("serviceNames"), ""), texts(section.path("registers")),
                texts(section.path("required")), texts(section.path("optional")),
                bounds(section.path("certificateLength")), bounds(section.path("dataLength")), List.copyOf(lengths),
                JsonNodes.asInt(section.path("lastRegister"), 0), JsonNodes.asText(section.path("digest"), ""),
                JsonNodes.asInt(section.path("signatureAlgorithm"), 0),
                JsonNodes.asInt(section.path("refusedAgeSeconds"), 0),
                JsonNodes.asInt(section.path("allowedSkewSeconds"), -1),
                String.join("\n", texts(section.path("rootCertificate"))));
        if (read.recipient().isEmpty() || read.member().isEmpty() || read.shape().isEmpty() || read.age().isEmpty()
                || read.serviceNames().isEmpty() || read.registers().size() != 2 || read.required().isEmpty()
                || read.registerLengths().isEmpty() || read.lastRegister() <= 0 || read.digest().isEmpty()
                || read.signatureAlgorithm() == 0 || read.refusedAgeSeconds() <= 0 || read.allowedSkewSeconds() < 0
                || read.rootCertificate().isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has a malformed attestation document");
        }
        return read;
    }

    private static Range bounds(JsonNode section) {
        if (!section.path("min").isIntegralNumber() || !section.path("max").isIntegralNumber()) {
            throw new IllegalStateException(RESOURCE + " has a malformed attestation document length");
        }
        return new Range(JsonNodes.asLong(section.path("min"), 0), JsonNodes.asLong(section.path("max"), 0));
    }

    /** Each enum member's values by operation. */
    private static Map<String, Map<String, List<String>>> enumsByOperation(JsonNode section) {
        Map<String, Map<String, List<String>>> byOperation = new HashMap<>();
        section.properties().forEach(operation -> {
            Map<String, List<String>> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> members.put(member.getKey(),
                    List.copyOf(texts(member.getValue()))));
            byOperation.put(operation.getKey(), Map.copyOf(members));
        });
        return Map.copyOf(byOperation);
    }

    /** Each member's {@code min} and {@code max} by operation, a missing {@code min} read as {@code floor}. */
    private static Map<String, Map<String, Range>> rangesByOperation(JsonNode section, long floor) {
        Map<String, Map<String, Range>> byOperation = new HashMap<>();
        section.properties().forEach(operation -> {
            Map<String, Range> members = new HashMap<>();
            operation.getValue().properties().forEach(member -> members.put(member.getKey(), new Range(
                    JsonNodes.asLong(member.getValue().path("min"), floor),
                    JsonNodes.asLong(member.getValue().path("max"), Long.MAX_VALUE))));
            byOperation.put(operation.getKey(), Map.copyOf(members));
        });
        return Map.copyOf(byOperation);
    }

    private static List<String> texts(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(value -> values.add(JsonNodes.asText(value)));
        return List.copyOf(values);
    }
}

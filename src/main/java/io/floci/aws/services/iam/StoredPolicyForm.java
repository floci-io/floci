package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.cfg.JsonNodeFeature;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** The form AWS keeps a resource policy in. Each service passes in its own checks and refusals. */
public final class StoredPolicyForm {
    public static final List<String> DOCUMENT_ELEMENTS = List.of("Version", "Id", "Statement");
    public static final List<String> STATEMENT_ELEMENTS = List.of("Sid", "Effect", "Principal", "NotPrincipal",
            "Action", "NotAction", "Resource", "NotResource", "Condition");
    public static final Set<String> VERSIONS = Set.of("2012-10-17", "2008-10-17");
    private static final String DEFAULT_VERSION = "2008-10-17";
    private static final Pattern ACCOUNT_ID = Pattern.compile("\\d{12}");
    static final String PRINCIPAL_TYPES_RESOURCE = "aws/iam-principal-types.json";

    /**
     * The principal types a Principal or NotPrincipal may name, read once from {@code aws/iam-principal-types.json},
     * which {@code tools/aws/regen_iam_principal_types.py} generates from the IAM User Guide's policy grammar as
     * {@code tools/aws/fetch_iam_principal_types.py} vendors it, and nothing else writes.
     */
    private static final class PrincipalTypes {
        static final Set<String> TYPES = VendoredResources.read(PRINCIPAL_TYPES_RESOURCE, "principal types",
                in -> principalTypes(JacksonConfig.jsonMapper().readTree(in)));
    }

    /**
     * The IAM resource types of the principals IAM resolves the ARN of to the principal's unique id when a policy is
     * saved, read once from {@code aws/iam-principal-types.json} ({@code resolvedOnSave}), which the same generator
     * writes from the IAM User Guide's page on the Principal element.
     */
    private static final class ResolvedOnSave {
        static final Set<String> TYPES = VendoredResources.read(PRINCIPAL_TYPES_RESOURCE,
                "principals resolved when a policy is saved",
                in -> resolvedTypes(JacksonConfig.jsonMapper().readTree(in)));
    }

    /**
     * The IAM resource types of the entities a policy cannot name as a principal, read once from
     * {@code aws/iam-principal-types.json} ({@code neverPrincipals}), which the same generator writes from the IAM User
     * Guide's page on the Principal element ("You cannot identify a user group as a principal in a policy").
     */
    private static final class NeverPrincipals {
        static final Set<String> TYPES = VendoredResources.read(PRINCIPAL_TYPES_RESOURCE,
                "entities never a principal",
                in -> neverTypes(JacksonConfig.jsonMapper().readTree(in)));
    }

    /**
     * The principal a CloudFront origin access identity is named by, read once from
     * {@code aws/iam-principal-types.json} ({@code originAccessIdentity}), which the same generator writes from the
     * form the CloudFront Developer Guide gives it in: its ARN format, and the variable of the identity's id.
     */
    private static final class OriginAccessIdentity {
        static final OriginAccessIdentityForm FORM = VendoredResources.read(PRINCIPAL_TYPES_RESOURCE,
                "principal of an origin access identity",
                in -> originAccessIdentityForm(JacksonConfig.jsonMapper().readTree(in)));
    }

    /**
     * The elements of each block of the IAM User Guide's policy grammar, by the block's name, read once from
     * {@code aws/iam-principal-types.json} ({@code policyBlocks}), which the same generator writes from the grammar's
     * rules ({@code <resource_block> = ("Resource" | "NotResource") : ...}).
     */
    private static final class PolicyBlocks {
        static final Map<String, List<String>> ELEMENTS = VendoredResources.read(PRINCIPAL_TYPES_RESOURCE,
                "policy grammar blocks", in -> policyBlocks(JacksonConfig.jsonMapper().readTree(in)));
    }

    /** The ARN format a CloudFront origin access identity is named by, and the variable of its id in it. */
    record OriginAccessIdentityForm(String principal, String id) {
    }

    private StoredPolicyForm() {
    }

    public static Set<String> principalTypes() {
        return PrincipalTypes.TYPES;
    }

    /** The elements the policy grammar's {@code block} names, in the grammar's order. */
    public static List<String> blockElements(String block) {
        List<String> elements = PolicyBlocks.ELEMENTS.get(block);
        if (elements == null) {
            throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " gives no policy grammar block " + block);
        }
        return elements;
    }

    /** The one element the policy grammar's {@code block} names, as its statement block names {@code Statement}. */
    public static String blockElement(String block) {
        List<String> elements = blockElements(block);
        if (elements.size() != 1) {
            throw new IllegalStateException("The policy grammar block " + block + " names " + elements + ", not one "
                    + "element");
        }
        return elements.get(0);
    }

    /**
     * Whether {@code principal}, an identifier of a policy's {@code AWS} principal type, is the ARN of a principal IAM
     * resolves to its unique id when the policy is saved: one of a type {@code resolvedOnSave} gives, by that type's
     * ARN format as the Service Reference gives it ({@link IamActionResources#arnFormats}), in an account, naming one
     * principal rather than a pattern of them. Such a principal has to exist for the policy to be saved, a principal
     * that does not having no unique id to be resolved to. A CloudFront origin access identity, whose ARN names
     * {@code cloudfront} in its account's place, is none of them.
     */
    public static boolean resolvedOnSave(String principal) {
        return namesOneOf(principal, ResolvedOnSave.TYPES);
    }

    /**
     * Whether {@code principal}, an identifier of a policy's {@code AWS} principal type, is the ARN of an entity a
     * policy cannot name as a principal: one of a type {@code neverPrincipals} gives, a group, read the way
     * {@link #resolvedOnSave} reads its types.
     */
    public static boolean neverPrincipal(String principal) {
        return namesOneOf(principal, NeverPrincipals.TYPES);
    }

    /**
     * The id of the CloudFront origin access identity {@code principal}, an identifier of a policy's {@code AWS}
     * principal type, names, by the principal {@code originAccessIdentity} gives one in: empty when it names none, and
     * when it names a pattern of them, read the way {@link #resolvedOnSave} reads its types.
     */
    public static Optional<String> originAccessIdentity(String principal) {
        if (principal == null || PublicAccessConditions.hasWildcard(principal)) {
            return Optional.empty();
        }
        OriginAccessIdentityForm form = OriginAccessIdentity.FORM;
        return RequestResources.variablesOf(form.principal(), principal).map(values -> values.get(form.id()));
    }

    /**
     * The id of the CloudFront origin access identity {@code principal} names in {@code partition}, read as
     * {@link #originAccessIdentity(String)} reads it: empty as well when it names one in another partition.
     */
    public static Optional<String> originAccessIdentity(String partition, String principal) {
        return originAccessIdentity(principal)
                .filter(id -> principal.equals(originAccessIdentityPrincipal(partition, id)));
    }

    /** The principal naming the CloudFront origin access identity of {@code id} in {@code partition}. */
    public static String originAccessIdentityPrincipal(String partition, String id) {
        OriginAccessIdentityForm form = OriginAccessIdentity.FORM;
        return RequestResources.namedArn(form.principal(), Map.of(form.id(), id), partition, null, null)
                .orElseThrow();
    }

    /** Whether {@code principal} is the ARN of one IAM entity, in an account, of one of {@code types}. */
    private static boolean namesOneOf(String principal, Set<String> types) {
        if (!AwsArnUtils.isArn(principal) || PublicAccessConditions.hasWildcard(principal)
                || !AccountResolver.isAccountId(AwsArnUtils.parse(principal).accountId())) {
            return false;
        }
        Map<String, List<String>> formats = IamActionResources.arnFormats();
        return types.stream()
                .flatMap(type -> formats.getOrDefault(type, List.of()).stream())
                .anyMatch(format -> RequestResources.describes(format, principal));
    }

    static Set<String> resolvedTypes(JsonNode file) {
        return resourceTypes(file, "resolvedOnSave", "resolves", " when a policy is saved");
    }

    static Set<String> neverTypes(JsonNode file) {
        return resourceTypes(file, "neverPrincipals", "never takes", " as a principal");
    }

    private static Set<String> resourceTypes(JsonNode file, String field, String verb, String where) {
        List<String> types = new ArrayList<>();
        for (JsonNode type : file.path(field)) {
            if (!type.isString() || !IamActionResources.arnFormats().containsKey(type.stringValue())) {
                throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " " + verb + " " + type + where
                        + ", no IAM resource type with an ARN format");
            }
            types.add(type.stringValue());
        }
        if (types.isEmpty()) {
            throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " " + verb + " no principal" + where);
        }
        return Set.copyOf(types);
    }

    static OriginAccessIdentityForm originAccessIdentityForm(JsonNode file) {
        JsonNode principal = file.path("originAccessIdentity").path("principal");
        JsonNode id = file.path("originAccessIdentity").path("id");
        if (!principal.isString() || !id.isString() || id.stringValue().isEmpty()
                || !principal.stringValue().contains("${" + id.stringValue() + "}")) {
            throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " gives no principal of an origin access "
                    + "identity naming the variable of its id");
        }
        return new OriginAccessIdentityForm(principal.stringValue(), id.stringValue());
    }

    static Map<String, List<String>> policyBlocks(JsonNode file) {
        Map<String, List<String>> blocks = new HashMap<>();
        for (Map.Entry<String, JsonNode> block : file.path("policyBlocks").properties()) {
            List<String> elements = new ArrayList<>();
            for (JsonNode element : block.getValue().path("elements")) {
                if (!element.isString() || element.stringValue().isEmpty()) {
                    throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " names an element of the block "
                            + block.getKey() + " that is not text");
                }
                elements.add(element.stringValue());
            }
            if (elements.isEmpty()) {
                throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " names no element of the block "
                        + block.getKey());
            }
            blocks.put(block.getKey(), List.copyOf(elements));
        }
        if (blocks.isEmpty()) {
            throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " carries no policy grammar blocks");
        }
        return Map.copyOf(blocks);
    }

    static Set<String> principalTypes(JsonNode file) {
        JsonNode types = file.path("principalTypes");
        List<String> names = new ArrayList<>();
        for (JsonNode type : types) {
            if (!type.isString() || type.stringValue().isEmpty()) {
                throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " names a principal type that is not text");
            }
            names.add(type.stringValue());
        }
        if (names.isEmpty()) {
            throw new IllegalStateException(PRINCIPAL_TYPES_RESOURCE + " carries no principal types");
        }
        return Set.copyOf(names);
    }

    public static ObjectReader readerKeepingDecimalScale(ObjectMapper mapper) {
        return mapper.reader()
                .with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS)
                .without(JsonNodeFeature.STRIP_TRAILING_BIGDECIMAL_ZEROES);
    }

    public static ObjectNode document(ObjectMapper mapper, JsonNode version, JsonNode id,
                                      List<? extends JsonNode> statements) {
        ObjectNode document = mapper.createObjectNode();
        document.set("Version", version == null ? StringNode.valueOf(DEFAULT_VERSION) : version);
        if (id != null) {
            document.set("Id", id);
        }
        ArrayNode list = document.putArray("Statement");
        statements.forEach(list::add);
        return document;
    }

    public static ObjectNode statement(ObjectMapper mapper, JsonNode statement,
                                       BiFunction<String, JsonNode, JsonNode> element) {
        ObjectNode kept = mapper.createObjectNode();
        for (String name : STATEMENT_ELEMENTS) {
            JsonNode value = statement.get(name);
            if (value != null) {
                kept.set(name, element.apply(name, value));
            }
        }
        return kept;
    }

    public static String effect(JsonNode value, Supplier<? extends RuntimeException> refused) {
        if (value.isString()) {
            String text = value.stringValue().toLowerCase(Locale.ROOT);
            if (text.equals("allow")) {
                return "Allow";
            }
            if (text.equals("deny")) {
                return "Deny";
            }
        }
        throw refused.get();
    }

    public static String accountAsRoot(String partition, String principal) {
        return ACCOUNT_ID.matcher(principal).matches()
                ? AwsArnUtils.Arn.global(partition, "iam", principal, "root").toString() : principal;
    }

    public static JsonNode oneOrMany(ObjectMapper mapper, List<String> values) {
        if (values.size() == 1) {
            return StringNode.valueOf(values.getFirst());
        }
        ArrayNode array = mapper.createArrayNode();
        values.forEach(array::add);
        return array;
    }

    public static ObjectNode inHashMapOrder(ObjectMapper mapper, Map<String, ? extends JsonNode> entries) {
        Map<String, JsonNode> held = new HashMap<>();
        entries.forEach(held::put);
        ObjectNode node = mapper.createObjectNode();
        held.forEach(node::set);
        return node;
    }

    public static String compact(ObjectMapper mapper, JsonNode document) {
        try {
            return mapper.writeValueAsString(document);
        } catch (JacksonException e) {
            throw new IllegalStateException("A kept policy is written as JSON", e);
        }
    }
}

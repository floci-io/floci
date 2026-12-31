package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Every AWS global condition key the IAM user guide describes, with what the guide says of when a request carries it
 * and what it takes its value from, generated from the guide's global condition keys page and its principal key values
 * table, the Athena ODBC driver's release notes and the pages of the services that serve a resource only in its own
 * Region by {@code tools/aws/regen_iam_global_condition_keys.py}: the keys always included in the request context, the
 * value each has for an anonymous request, the keys a call a service makes on a caller's behalf has redacted, the HTTP
 * header the caller provides each in that AWS names one for, the keys that take the requester's IP address, whether the
 * request was sent using TLS or the Region called, what each other key takes its value from ({@link ValueSource}) and
 * the name of each key of one tag before the tag's key, and each key's value on a call a service makes with forward
 * access sessions and on one the principal makes directly, the keys the guide's forward access sessions page says such
 * a call holds the service principal of the service that made it in, whether a request made through a VPC endpoint
 * carries each and what each such key takes from the endpoint, and the services the guide says support each; the
 * {@code aws:PrincipalType} the principal key values table gives each principal; and, from the AWS PrivateLink guide,
 * the endpoint services its gateway endpoint pages name and the policy of an endpoint given none; and the resource type
 * of each ARN an endpoint gives, the one whose ARN format its keys' example value matches; and, for each context of
 * keys the policy simulator page says it fills in whose described keys name one AWS service, the keys of it the global
 * condition keys page does not describe, each with the member of that service's structure named as the context is that
 * is named as the key is.
 */
public final class IamGlobalConditionKeys {

    private record Table(Set<String> always, Map<String, String> anonymousValues, Set<String> redactedOnServiceCalls,
                         Map<String, String> headers, Map<String, Set<String>> valueSources,
                         Map<String, String> forwardedCallValues, Map<String, ChainPosition> forwardedCallServices,
                         Map<String, ForwardedConnection> forwardedCallConnections,
                         Map<String, String> directCallValues, Map<String, String> principalTypes,
                         Set<String> calledInResourceRegion,
                         Set<String> onlyThroughEndpoint, Set<String> neverThroughEndpoint,
                         Map<String, Set<String>> supportedNamespaces, Map<String, Set<String>> exceptActions,
                         Map<String, String> gatewayEndpointServiceNames, String defaultEndpointPolicy,
                         Map<String, ArnType> endpointArnTypes, Map<String, String> tagKeyPrefixes,
                         Map<String, Map<String, String>> contextMembers) {}

    /**
     * A resource type, by the IAM service namespace whose resource it is and its name there, as the request resources
     * table gives its ARN format ({@link RequestResources#idArn}).
     */
    public record ArnType(String namespace, String type) {}

    private static final String REQUESTER_ADDRESS = "requesterAddress";
    private static final String SENT_OVER_TLS = "sentOverTls";
    private static final String REGION_CALLED = "regionCalled";
    private static final String ONLY = "only";
    private static final String NEVER = "never";
    /** What a gateway endpoint's service name holds the Region it serves at, as the generator writes it. */
    private static final String REGION_PLACEHOLDER = "{region}";

    /**
     * What a key the guide says a request made through a VPC endpoint carries takes from the endpoint, by the name
     * the generator gives it.
     */
    public enum EndpointValue {
        /** The endpoint's identifier. */
        ID("endpointId"),
        /** The VPC the endpoint is attached to. */
        VPC("endpointVpc"),
        /** The ARN of the VPC the endpoint is attached to. */
        VPC_ARN("endpointVpcArn"),
        /** The IP address the request was made from, in the VPC. */
        REQUESTER_ADDRESS("endpointRequesterAddress"),
        /** The account that owns the endpoint. */
        OWNER("endpointOwner"),
        /** The organization of the account that owns the endpoint. */
        OWNER_ORGANIZATION("endpointOwnerOrganization"),
        /** The organization path of the account that owns the endpoint. */
        OWNER_ORGANIZATION_PATH("endpointOwnerOrganizationPath");

        private final String source;

        EndpointValue(String source) {
            this.source = source;
        }
    }

    /**
     * What a key takes its value from, as the sentence of its entry in the guide says, by the name the generator gives
     * it: the principal that made the request, the service principal calling on a resource's behalf, the temporary
     * credentials the request was made with, the request itself, and the resource it acts on.
     */
    public enum ValueSource {
        /** The ARN of the principal that made the request. */
        PRINCIPAL_ARN("principalArn"),
        /** The account the principal that made the request belongs to. */
        PRINCIPAL_ACCOUNT("principalAccount"),
        /** The organization in AWS Organizations the principal that made the request belongs to. */
        PRINCIPAL_ORG_ID("principalOrgId"),
        /** The AWS Organizations path of the principal that made the request. */
        PRINCIPAL_ORG_PATHS("principalOrgPaths"),
        /** A tag attached to the principal that made the request, one key per tag ({@link #tagKeyPrefix}). */
        PRINCIPAL_TAG("principalTag"),
        /** The type of the principal that made the request. */
        PRINCIPAL_TYPE("principalType"),
        /** The identifier of the principal that made the request. */
        PRINCIPAL_ID("principalId"),
        /** The user name of the principal that made the request. */
        USER_NAME("userName"),
        /** Whether an AWS service principal makes the call directly. */
        SERVICE_PRINCIPAL("servicePrincipal"),
        /** The service principal making the call. */
        SERVICE_PRINCIPAL_NAME("servicePrincipalName"),
        /** Every service principal name of the service making the call. */
        SERVICE_PRINCIPAL_NAMES("servicePrincipalNames"),
        /** The account of the resource a service principal calls on behalf of. */
        SOURCE_ACCOUNT("sourceAccount"),
        /** The ARN of the resource a service principal calls on behalf of. */
        SOURCE_ARN("sourceArn"),
        /** When the temporary credentials the request was made with were issued. */
        TOKEN_ISSUE_TIME("tokenIssueTime"),
        /** The seconds since the principal was authorized using MFA. */
        MFA_AGE("mfaAge"),
        /** Whether MFA validated the temporary credentials the request was made with. */
        MFA_PRESENT("mfaPresent"),
        /** The source identity set by the principal. */
        SOURCE_IDENTITY("sourceIdentity"),
        /** The date and time of the request. */
        REQUEST_TIME("requestTime"),
        /** The date and time of the request in epoch or Unix time. */
        REQUEST_EPOCH_TIME("requestEpochTime"),
        /** A tag passed in the request, one key per tag ({@link #tagKeyPrefix}). */
        REQUEST_TAG("requestTag"),
        /** The keys of the tags passed in the request. */
        REQUEST_TAG_KEYS("requestTagKeys"),
        /** The account that owns the resource the request is for. */
        RESOURCE_ACCOUNT("resourceAccount"),
        /** A tag attached to the resource the request is for, one key per tag ({@link #tagKeyPrefix}). */
        RESOURCE_TAG("resourceTag");

        private final String source;

        ValueSource(String source) {
            this.source = source;
        }
    }

    private static final Table TABLE = VendoredResources.read(
            "aws/iam-global-condition-keys.json", "IAM global condition keys", input -> {
                JsonNode root = JacksonConfig.jsonMapper().readTree(input);
                JsonNode keys = root.path("keys");
                if (!keys.isObject() || keys.isEmpty() || !root.path("principalTypes").isObject()
                        || !root.path("calledInResourceRegion").isArray()
                        || !root.path("gatewayEndpointServiceNames").isObject()
                        || !root.path("defaultEndpointPolicy").isObject()
                        || !root.path("endpointArnTypes").isObject()
                        || !root.path("contextMembers").isObject()) {
                    throw new IllegalStateException("Malformed IAM global condition key table");
                }
                Set<String> always = new LinkedHashSet<>();
                Map<String, String> anonymousValues = new LinkedHashMap<>();
                Set<String> redacted = new LinkedHashSet<>();
                Map<String, String> headers = new LinkedHashMap<>();
                Map<String, Set<String>> valueSources = new LinkedHashMap<>();
                Map<String, String> forwardedCallValues = new LinkedHashMap<>();
                Map<String, ChainPosition> forwardedCallServices = new LinkedHashMap<>();
                Map<String, ForwardedConnection> forwardedCallConnections = new LinkedHashMap<>();
                Map<String, String> directCallValues = new LinkedHashMap<>();
                Set<String> onlyThroughEndpoint = new LinkedHashSet<>();
                Set<String> neverThroughEndpoint = new LinkedHashSet<>();
                Map<String, Set<String>> supportedNamespaces = new LinkedHashMap<>();
                Map<String, Set<String>> exceptActions = new LinkedHashMap<>();
                Set<String> knownSources = new LinkedHashSet<>(Set.of(REQUESTER_ADDRESS, SENT_OVER_TLS, REGION_CALLED));
                Arrays.stream(EndpointValue.values()).forEach(value -> knownSources.add(value.source));
                Arrays.stream(ValueSource.values()).forEach(value -> knownSources.add(value.source));
                Map<String, String> tagKeyPrefixes = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> key : keys.properties()) {
                    JsonNode entry = key.getValue();
                    if (entry.path("always").asBoolean(false)) {
                        always.add(key.getKey());
                    }
                    if (entry.hasNonNull("anonymousValue")) {
                        anonymousValues.put(key.getKey(), entry.get("anonymousValue").asString());
                    }
                    if (entry.path("redactedOnServiceCalls").asBoolean(false)) {
                        redacted.add(key.getKey());
                    }
                    if (entry.hasNonNull("header")) {
                        headers.put(key.getKey(), entry.get("header").asString());
                    }
                    if (entry.hasNonNull("valueFrom")) {
                        String source = entry.get("valueFrom").asString();
                        if (!knownSources.contains(source)) {
                            throw new IllegalStateException("Malformed IAM global condition key table: " + key.getKey()
                                    + " takes its value from " + source);
                        }
                        valueSources.computeIfAbsent(source, ignored -> new LinkedHashSet<>()).add(key.getKey());
                    }
                    if (entry.hasNonNull("tagKeyPrefix")) {
                        tagKeyPrefixes.put(key.getKey(), entry.get("tagKeyPrefix").asString());
                    }
                    if (entry.hasNonNull("forwardedCallValue")) {
                        forwardedCallValues.put(key.getKey(), entry.get("forwardedCallValue").asString());
                    }
                    if (entry.hasNonNull("forwardedCallService")) {
                        forwardedCallServices.put(key.getKey(),
                                ChainPosition.of(entry.get("forwardedCallService").asString()));
                    }
                    if (entry.hasNonNull("forwardedCallConnection")) {
                        forwardedCallConnections.put(key.getKey(),
                                ForwardedConnection.of(entry.get("forwardedCallConnection").asString()));
                    }
                    if (entry.hasNonNull("directCallValue")) {
                        directCallValues.put(key.getKey(), entry.get("directCallValue").asString());
                    }
                    String throughEndpoint = entry.path("throughEndpoint").asString(null);
                    if (ONLY.equals(throughEndpoint)) {
                        onlyThroughEndpoint.add(key.getKey());
                    } else if (NEVER.equals(throughEndpoint)) {
                        neverThroughEndpoint.add(key.getKey());
                    } else if (throughEndpoint != null) {
                        throw new IllegalStateException("Malformed IAM global condition key table: " + key.getKey()
                                + " is carried through a VPC endpoint " + throughEndpoint);
                    }
                    if (entry.has("supportedNamespaces")) {
                        supportedNamespaces.put(key.getKey(), strings(entry.get("supportedNamespaces")));
                    }
                    if (entry.has("exceptActions")) {
                        exceptActions.put(key.getKey(), strings(entry.get("exceptActions")));
                    }
                }
                Map<String, String> principalTypes = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> principal : root.get("principalTypes").properties()) {
                    principalTypes.put(principal.getKey(), principal.getValue().asString());
                }
                Set<String> calledInResourceRegion = new LinkedHashSet<>();
                for (JsonNode namespace : root.get("calledInResourceRegion")) {
                    calledInResourceRegion.add(namespace.asString());
                }
                Map<String, String> gatewayEndpointServiceNames = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> name : root.get("gatewayEndpointServiceNames").properties()) {
                    if (!name.getValue().asString().contains(REGION_PLACEHOLDER)) {
                        throw new IllegalStateException("Malformed IAM global condition key table: the gateway "
                                + "endpoint service " + name.getValue().asString() + " names no Region");
                    }
                    gatewayEndpointServiceNames.put(name.getKey(), name.getValue().asString());
                }
                Map<String, ArnType> endpointArnTypes = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> typed : root.get("endpointArnTypes").properties()) {
                    String namespace = typed.getValue().path("namespace").asString("");
                    String type = typed.getValue().path("type").asString("");
                    if (namespace.isEmpty() || type.isEmpty()) {
                        throw new IllegalStateException("Malformed IAM global condition key table: the ARN "
                                + typed.getKey() + " gives has no resource type");
                    }
                    endpointArnTypes.put(typed.getKey(), new ArnType(namespace, type));
                }
                Map<String, Map<String, String>> contextMembers = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> context : root.get("contextMembers").properties()) {
                    Map<String, String> members = new LinkedHashMap<>();
                    for (Map.Entry<String, JsonNode> member : context.getValue().path("members").properties()) {
                        members.put(member.getKey(), member.getValue().asString());
                    }
                    if (members.isEmpty()) {
                        throw new IllegalStateException("Malformed IAM global condition key table: the "
                                + context.getKey() + " context gives no member");
                    }
                    contextMembers.put(context.getKey(), Map.copyOf(members));
                }
                Map<String, Set<String>> sources = new LinkedHashMap<>();
                valueSources.forEach((source, sourced) -> sources.put(source, Set.copyOf(sourced)));
                return new Table(Set.copyOf(always), Map.copyOf(anonymousValues), Set.copyOf(redacted),
                        Map.copyOf(headers), Map.copyOf(sources), Map.copyOf(forwardedCallValues),
                        Map.copyOf(forwardedCallServices), Map.copyOf(forwardedCallConnections),
                        Map.copyOf(directCallValues),
                        Map.copyOf(principalTypes), Set.copyOf(calledInResourceRegion),
                        Set.copyOf(onlyThroughEndpoint), Set.copyOf(neverThroughEndpoint),
                        Map.copyOf(supportedNamespaces), Map.copyOf(exceptActions),
                        Map.copyOf(gatewayEndpointServiceNames),
                        JacksonConfig.jsonMapper().writeValueAsString(root.get("defaultEndpointPolicy")),
                        Map.copyOf(endpointArnTypes), Map.copyOf(tagKeyPrefixes), Map.copyOf(contextMembers));
            });

    private static Set<String> strings(JsonNode array) {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode value : array) {
            values.add(value.asString());
        }
        return Set.copyOf(values);
    }

    private IamGlobalConditionKeys() {}

    /** The keys the guide says are always included in the request context. */
    public static Set<String> always() {
        return TABLE.always();
    }

    /** Each key the guide gives a value for an anonymous request, with that value. */
    public static Map<String, String> anonymousValues() {
        return TABLE.anonymousValues();
    }

    /** Whether the guide says a call a service makes on a caller's behalf has {@code key} redacted. */
    public static boolean redactedOnServiceCalls(String key) {
        return TABLE.redactedOnServiceCalls().contains(key);
    }

    /** Each key AWS says the caller provides in an HTTP header it names, with that header. */
    public static Map<String, String> headers() {
        return TABLE.headers();
    }

    /** The keys the guide says take the requester's IP address. */
    public static Set<String> requesterAddressKeys() {
        return TABLE.valueSources().getOrDefault(REQUESTER_ADDRESS, Set.of());
    }

    /** The keys the guide says take whether the request was sent using TLS. */
    public static Set<String> sentOverTlsKeys() {
        return TABLE.valueSources().getOrDefault(SENT_OVER_TLS, Set.of());
    }

    /** The keys the guide says take the AWS Region that was called in the request. */
    public static Set<String> regionCalledKeys() {
        return TABLE.valueSources().getOrDefault(REGION_CALLED, Set.of());
    }

    /** Each key the guide gives a value on a call a service makes with forward access sessions, with that value. */
    public static Map<String, String> forwardedCallValues() {
        return TABLE.forwardedCallValues();
    }

    /**
     * The keys the forward access sessions page says a call a service makes with them holds the service principal of
     * the service that made it in: "When FAS requests are made, aws:CalledVia, aws:CalledViaFirst, and
     * aws:CalledViaLast condition keys are populated with the service principal of the service that initiated the FAS
     * call."
     */
    public static Set<String> forwardedCallServiceKeys() {
        return TABLE.forwardedCallServices().keySet();
    }

    /**
     * {@link #forwardedCallServiceKeys}, each with which of the services in the chain that made requests on the
     * principal's behalf the global condition keys page says it holds: "The aws:CalledVia key contains an ordered list
     * of each service in the chain that made requests on the principal's behalf", and aws:CalledViaFirst and
     * aws:CalledViaLast "the first" and "the last service that made a request on behalf of the IAM principal".
     */
    public static Map<String, ChainPosition> forwardedCallServices() {
        return TABLE.forwardedCallServices();
    }

    /** Which of the services in a chain of calls made for a principal a key holds, as the generated file names it. */
    public enum ChainPosition {
        /** Each of them, in the order they made their calls. */
        CHAIN,
        /** The first. */
        FIRST,
        /** The last. */
        LAST;

        static ChainPosition of(String name) {
            return switch (name) {
                case "chain" -> CHAIN;
                case "first" -> FIRST;
                case "last" -> LAST;
                default -> throw new IllegalStateException("the generated global condition keys name no chain "
                        + "position " + name);
            };
        }
    }

    /**
     * What the forward access sessions page says a call a service makes with them carries of the connection of the
     * request it follows under each key it names, read whatever the case of its names, as the Condition element page
     * says a key's name matches ("Context key names are not case-sensitive"): {@link ForwardedConnection#SAME} for
     * aws:SourceIp, "A FAS request can occur after an initial request reaches a public AWS service endpoint. In this
     * case, subsequent FAS requests use the same aws:SourceIP condition key value", and
     * {@link ForwardedConnection#NOT_USED} for the keys a VPC endpoint gives, "When a FAS request is made after an
     * initial request is made through a VPC endpoint, the condition key values for aws:SourceVpce, aws:SourceVpc, and
     * aws:VpcSourceIp from the initial request are not used in FAS requests".
     */
    public static Map<String, ForwardedConnection> forwardedCallConnections() {
        return TABLE.forwardedCallConnections();
    }

    /** What a call a service makes with forward access sessions carries of the initial request's value of a key. */
    public enum ForwardedConnection {
        /** The value the initial request carried, none where it carried none. */
        SAME,
        /** None. */
        NOT_USED;

        static ForwardedConnection of(String name) {
            return switch (name) {
                case "same" -> SAME;
                case "notUsed" -> NOT_USED;
                default -> throw new IllegalStateException("the generated global condition keys say a forwarded call "
                        + "carries the initial request's value as " + name);
            };
        }
    }

    /** Each key the guide gives a value on a call the principal makes directly, with that value. */
    public static Map<String, String> directCallValues() {
        return TABLE.directCallValues();
    }

    /**
     * The {@code aws:PrincipalType} the principal key values table gives {@code principal}, named as its row names it.
     *
     * @throws IllegalStateException when the table has no row of that name
     */
    public static String principalType(String principal) {
        String type = TABLE.principalTypes().get(principal);
        if (type == null) {
            throw new IllegalStateException("The principal key values table has no row of " + principal);
        }
        return type;
    }

    /** The keys the guide says take {@code source}. */
    public static Set<String> keys(ValueSource source) {
        return TABLE.valueSources().getOrDefault(source.source, Set.of());
    }

    /**
     * The one key the guide says takes {@code source}, the name a policy or a request context gives it.
     *
     * @throws IllegalStateException when the guide gives no such key, or more than one
     */
    public static String key(ValueSource source) {
        Set<String> keys = keys(source);
        if (keys.size() != 1) {
            throw new IllegalStateException("The IAM global condition key table gives " + source + " the keys " + keys);
        }
        return keys.iterator().next();
    }

    /** Writes {@code values} on {@code context} under each key the guide says takes {@code source}. */
    public static void put(Map<String, List<String>> context, ValueSource source, List<String> values) {
        keys(source).forEach(key -> context.put(key, values));
    }

    /**
     * The name of the key of one tag the guide says takes {@code source}, before the tag's key: the key of each tag is
     * this followed by the tag's key ({@code aws:RequestTag/} for {@code aws:RequestTag/tag-key}).
     *
     * @throws IllegalStateException when the guide gives no such key, more than one, or one that is not of one tag
     */
    public static String tagKeyPrefix(ValueSource source) {
        String key = key(source);
        String prefix = TABLE.tagKeyPrefixes().get(key);
        if (prefix == null) {
            throw new IllegalStateException("The IAM global condition key table gives " + key + " no tag key prefix");
        }
        return prefix;
    }

    /**
     * The keys the guide says a request made through a VPC endpoint carries that take {@code value} from the
     * endpoint.
     */
    public static Set<String> endpointKeys(EndpointValue value) {
        return TABLE.valueSources().getOrDefault(value.source, Set.of());
    }

    /**
     * Whether a request for {@code action} made through a VPC endpoint carries {@code key}, which the guide says only
     * such a request does: always, for a key whose entry lists no services supporting it, and otherwise when the
     * action's service is listed and the action is not one the list says its service does not carry the key for. A
     * null {@code action} carries none of those.
     */
    public static boolean carriedThroughEndpoint(String key, String action) {
        if (!TABLE.onlyThroughEndpoint().contains(key)) {
            return false;
        }
        Set<String> namespaces = TABLE.supportedNamespaces().get(key);
        if (namespaces == null) {
            return true;
        }
        int colon = action == null ? -1 : action.indexOf(':');
        return colon > 0 && namespaces.contains(action.substring(0, colon))
                && !TABLE.exceptActions().getOrDefault(key, Set.of()).contains(action);
    }

    /** Whether the guide says a request made through a VPC endpoint does not carry {@code key}. */
    public static boolean notCarriedThroughEndpoint(String key) {
        return TABLE.neverThroughEndpoint().contains(key);
    }

    /**
     * The endpoint service the AWS PrivateLink guide's gateway endpoint pages name for the service {@code namespace},
     * which the name's last label names, serving {@code region}: a gateway endpoint "is available only in the Region
     * where you created it". Empty for a service the pages name none for.
     */
    public static Optional<String> gatewayEndpointServiceName(String namespace, String region) {
        String name = namespace == null ? null : TABLE.gatewayEndpointServiceNames().get(namespace);
        return name == null || region == null ? Optional.empty()
                : Optional.of(name.replace(REGION_PLACEHOLDER, region));
    }

    /**
     * The resource type of the ARN an endpoint gives as {@code value}: the one whose ARN format the example value of
     * its keys' entries matches. Empty for a value that is no ARN.
     */
    public static Optional<ArnType> endpointArnType(EndpointValue value) {
        return Optional.ofNullable(TABLE.endpointArnTypes().get(value.source));
    }

    /**
     * For each context of keys the policy simulator page says it fills in whose described keys name one AWS service,
     * by the name it gives the context, which is the name that service gives the structure describing it
     * ({@code Organization}), the keys of it the global condition keys page does not describe, each with the member of
     * that structure named as it is ({@code aws:PrincipalOrgMasterAccountId}, {@code MasterAccountId}).
     */
    public static Map<String, Map<String, String>> contextMembers() {
        return TABLE.contextMembers();
    }

    /** The policy, as a JSON document, the AWS PrivateLink guide says an endpoint created with none is given. */
    public static String defaultEndpointPolicy() {
        return TABLE.defaultEndpointPolicy();
    }

    /**
     * Whether the service {@code namespace} says it serves a resource only at the endpoint of the Region the resource
     * is in, so that the Region a request it serves was called in is its resource's.
     */
    public static boolean calledInResourceRegion(String namespace) {
        return TABLE.calledInResourceRegion().contains(namespace);
    }
}

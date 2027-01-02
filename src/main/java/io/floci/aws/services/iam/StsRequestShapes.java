package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.QueryConstraintCheck;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.VendoredResources;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The declared constraints STS reads from its model rather than from a hand-written check, as
 * {@code tools/aws/regen_sts_shapes.py} vendors them into {@code aws/sts-request-shapes.json}. It
 * is IAM's walk over STS's own file: the two services share the Query protocol, the message wording
 * and the generator, and differ in which operations are read and in one word of the message. STS
 * quotes the offending value where IAM leaves it out, which is what its own capture carries and
 * what DRIFT-13 settled for both, so the form is named here rather than taken as a default.
 *
 * <p>The violations are returned rather than thrown, because each STS operation answers its own
 * refusals in its own order: {@code GetSessionToken} refuses session credentials before it reads
 * anything, and a value that is no integer at all is {@code InvalidParameterValue} rather than a
 * constraint violation. So the operation asks for the violations where its hand-written check ran
 * and answers them in the namespace it answers everything else in.
 *
 * <p>The vendored file carries a wave of operations rather than all 11, and grows a wave at a time,
 * each one chosen where no operation answers a declared constraint in a wording of its own.
 * {@code GetAccessKeyInfo} is the parity case, its own check having answered {@code accessKeyId}
 * from the same bounds and the same pattern; {@code GetSessionToken} brings {@code SerialNumber},
 * {@code TokenCode} and {@code MinimumSessionTokenSize}, the first two of which the operation
 * reads now, as a device and its code, while nothing reads the third; and
 * {@code GetWebIdentityToken} is where the audience and tag checks come off hand-written code.
 *
 * <p>Beside them, the file's {@code sessionLimits} give what a session {@code GetFederationToken} or
 * {@code GetSessionToken} creates cannot call, from the API reference sentences
 * {@code tools/aws/fetch_sts_session_limits.py} vendors, and its {@code mfaMembers}, by action, the members a request
 * passes an MFA device and its code in, as the model documents them. Its {@code policyArnLimits} give, by
 * operation, how many managed policy ARNs a request may name, as botocore documents the member taking them ("You can
 * provide up to 10 managed policy ARNs.").
 */
final class StsRequestShapes {

    private static final String RESOURCE = "aws/sts-request-shapes.json";
    private static final String DESCRIPTION = "STS request shapes";
    private static final QueryConstraintCheck CHECK = QueryConstraintCheck.load(RESOURCE, DESCRIPTION,
            SmithyValidationErrors.Violations.QUOTED);

    /**
     * Whether an operation creating a session takes long-term credentials alone, and what the session can call of IAM
     * and STS: whether MFA information in its request lets it call
     * IAM's operations, and the STS operations it can call, every other one of STS's being refused.
     */
    record SessionLimit(boolean longTermCaller, boolean iamWithMfa, Set<String> stsOperations) {
    }

    /** The members of a request passing MFA information: the device's, and the code's it gives. */
    record MfaMembers(String device, String code) {
    }

    /** The namespaces a session limit's IAM operations and its STS operations are authorized under. */
    record SessionNamespaces(String iam, String sts) {
    }

    private static final class Namespaces {
        static final SessionNamespaces OF_LIMITS = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> sessionNamespaces(JacksonConfig.jsonMapper().readTree(in)));
    }

    private static final class Limits {
        static final Map<String, SessionLimit> BY_OPERATION = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> sessionLimits(JacksonConfig.jsonMapper().readTree(in)));
    }

    private static final class Mfa {
        static final Map<String, MfaMembers> BY_ACTION = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> mfaMembers(JacksonConfig.jsonMapper().readTree(in)));
    }

    private static final class PolicyArns {
        static final Map<String, Integer> LIMITS = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> policyArnLimits(JacksonConfig.jsonMapper().readTree(in)));
    }

    /**
     * The request member naming a session's duration, the duration the session takes when the request names none, and
     * a root user's most, where documented.
     */
    record Duration(String member, int defaultSeconds, OptionalInt rootMaximum) {
    }

    private static final class Durations {
        static final Map<String, Duration> BY_OPERATION = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> durations(JacksonConfig.jsonMapper().readTree(in)));
    }

    private StsRequestShapes() {
    }

    /**
     * The duration of a session {@code operation} creates, as the model documents it; refused where it documents
     * none.
     */
    static Duration duration(String operation) {
        Duration duration = Durations.BY_OPERATION.get(operation);
        if (duration == null) {
            throw new IllegalStateException(RESOURCE + " has no duration for " + operation);
        }
        return duration;
    }

    /**
     * Whether the operation's generated input shape declares the member, which is how a read of a
     * request asks what that request is allowed to carry rather than naming the operations itself.
     */
    static boolean hasMember(String action, String member) {
        return CHECK.hasMember(action, member);
    }

    /** Every constraint the model declares for {@code action}'s {@code member} that {@code value} breaks. */
    static List<String> valueViolations(String action, String member, String value) {
        return CHECK.valueViolations(action, member, value);
    }

    /**
     * Every constraint the model declares for the field {@code field} of an element of {@code action}'s list
     * {@code list} that {@code value} breaks.
     */
    static List<String> elementViolations(String action, String list, String field, String value) {
        return CHECK.elementViolations(action, list, field, value);
    }

    /**
     * The largest session token, in bytes: the most the model lets a request ask of
     * {@code MinimumSessionTokenSize}, which AWS documents as the limit of the token itself.
     */
    static int sessionTokenLimit() {
        return CHECK.maximum("GetSessionToken", "MinimumSessionTokenSize").orElseThrow(
                () -> new IllegalStateException(RESOURCE + " has no maximum for MinimumSessionTokenSize"));
    }

    /** Every constraint the model declares for {@code action} that {@code params} breaks. */
    static List<String> violations(String action, MultivaluedMap<String, String> params) {
        return CHECK.violations(action, params);
    }

    /**
     * The same, with a constraint the reference documents and the model declares nowhere reported
     * in its own member's place, keyed by that member's name.
     */
    static List<String> violations(String action, MultivaluedMap<String, String> params,
                                   Map<String, String> documented) {
        return CHECK.violations(action, params, documented);
    }

    /** The limit of a session {@code operation} creates; refused where the API reference gives none. */
    static SessionLimit sessionLimit(String operation) {
        SessionLimit limit = Limits.BY_OPERATION.get(operation);
        if (limit == null) {
            throw new IllegalStateException(RESOURCE + " has no session limit for " + operation);
        }
        return limit;
    }

    /** Whether the API reference has {@code operation} called with long-term credentials alone. */
    static boolean longTermCaller(String operation) {
        SessionLimit limit = Limits.BY_OPERATION.get(operation);
        return limit != null && limit.longTermCaller();
    }

    /** The namespaces the session limits' IAM operations and STS operations are authorized under. */
    static SessionNamespaces sessionNamespaces() {
        return Namespaces.OF_LIMITS;
    }

    /** How many managed policy ARNs {@code operation}'s request may name; empty for an operation taking none. */
    static OptionalInt policyArnLimit(String operation) {
        Integer limit = PolicyArns.LIMITS.get(operation);
        return limit == null ? OptionalInt.empty() : OptionalInt.of(limit);
    }

    private static Map<String, Integer> policyArnLimits(JsonNode root) {
        Map<String, Integer> limits = new HashMap<>();
        root.path("policyArnLimits").properties().forEach(operation -> {
            JsonNode limit = operation.getValue();
            if (!limit.path("member").isString() || !limit.path("limit").isInt()) {
                throw new IllegalStateException(RESOURCE + " has a malformed managed policy ARN limit for "
                        + operation.getKey());
            }
            limits.put(operation.getKey(), limit.path("limit").intValue());
        });
        if (limits.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no managed policy ARN limits");
        }
        return Map.copyOf(limits);
    }

    private static Map<String, Duration> durations(JsonNode root) {
        Map<String, Duration> durations = new HashMap<>();
        root.path("durations").properties().forEach(operation -> {
            JsonNode duration = operation.getValue();
            JsonNode rootMaximum = duration.path("rootMaximum");
            if (!duration.path("member").isString() || !duration.path("default").isInt()
                    || !(rootMaximum.isMissingNode() || rootMaximum.isInt())) {
                throw new IllegalStateException(RESOURCE + " has a malformed duration for " + operation.getKey());
            }
            durations.put(operation.getKey(), new Duration(duration.path("member").stringValue(),
                    duration.path("default").intValue(),
                    rootMaximum.isInt() ? OptionalInt.of(rootMaximum.intValue()) : OptionalInt.empty()));
        });
        if (durations.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no durations");
        }
        return Map.copyOf(durations);
    }

    private static SessionNamespaces sessionNamespaces(JsonNode root) {
        JsonNode named = root.path("sessionNamespaces");
        if (!named.path("iam").isString() || !named.path("sts").isString()) {
            throw new IllegalStateException(RESOURCE + " has no session limit namespaces");
        }
        return new SessionNamespaces(JsonNodes.asText(named.get("iam")), JsonNodes.asText(named.get("sts")));
    }

    /**
     * The members {@code action}'s request passes MFA information in; empty for an action whose request passes none.
     */
    static Optional<MfaMembers> mfaMembers(String action) {
        return Optional.ofNullable(action == null ? null : Mfa.BY_ACTION.get(action));
    }

    private static Map<String, MfaMembers> mfaMembers(JsonNode root) {
        Map<String, MfaMembers> members = new HashMap<>();
        root.path("mfaMembers").properties().forEach(action -> {
            JsonNode named = action.getValue();
            if (!named.path("device").isString() || !named.path("code").isString()) {
                throw new IllegalStateException(RESOURCE + " has malformed MFA members for " + action.getKey());
            }
            members.put(action.getKey(), new MfaMembers(JsonNodes.asText(named.get("device")),
                    JsonNodes.asText(named.get("code"))));
        });
        if (members.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no MFA members");
        }
        return Map.copyOf(members);
    }

    private static Map<String, SessionLimit> sessionLimits(JsonNode root) {
        Map<String, SessionLimit> limits = new HashMap<>();
        root.path("sessionLimits").properties().forEach(operation -> {
            JsonNode limit = operation.getValue();
            if (!limit.path("longTermCaller").isBoolean() || !limit.path("iamWithMfa").isBoolean()
                    || !limit.path("stsOperations").isArray()) {
                throw new IllegalStateException(RESOURCE + " has a malformed session limit for "
                        + operation.getKey());
            }
            Set<String> reached = new LinkedHashSet<>();
            limit.path("stsOperations").forEach(name -> reached.add(JsonNodes.asText(name)));
            limits.put(operation.getKey(), new SessionLimit(limit.path("longTermCaller").booleanValue(),
                    limit.path("iamWithMfa").booleanValue(), Set.copyOf(reached)));
        });
        if (limits.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no session limits");
        }
        return Map.copyOf(limits);
    }
}

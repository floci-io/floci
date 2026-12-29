package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What a service answers a role, or a Lambda network connector, passed to it that its caller's account does not hold,
 * by operation, from {@code src/main/resources/aws/cross-account-pass-role.json}, which
 * {@code tools/aws/fetch_cross_account_pass_role.py} reads from AWS's evaluation suite and from the measurements on AWS
 * published in Floci pull requests. The IAM user guide: "You can only use the PassRole permission to pass an IAM role
 * to a service that shares the same AWS account."
 *
 * <p>Each operation refuses the values the table gives it, an ARN of another account or a value that is no ARN, with
 * its own code, status and message, before IAM decides {@code iam:PassRole} on the role, or
 * {@code lambda:PassNetworkConnector} on the connector: {@link CrossAccountPassRoleFilter} answers it. An operation
 * whose refusal AWS gives after checks of its own is answered by its service where it makes them ({@link #ordered}),
 * whichever way the call comes: a request, a stack's provisioner or a state machine's task.
 */
public final class CrossAccountPassRoles {

    static final String RESOURCE_NAME = "aws/cross-account-pass-role.json";

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** What a request passes that its service may refuse from another account, by the field of the table giving it. */
    public enum Passed {
        /** A role, as the table of passed roles reads it ({@link PassedRoles}). */
        ROLE("operations"),
        /** A Lambda network connector, as the table of passed network connectors reads it. */
        NETWORK_CONNECTOR("networkConnectors");

        private final String field;

        Passed(String field) {
            this.field = field;
        }
    }

    /** A value a passed member is refused for, as the table names it. */
    enum Kind {
        /** An ARN whose account is not the caller's. */
        ANOTHER_ACCOUNT("anotherAccount"),
        /** A value that is no ARN, such as a role's name. */
        NOT_AN_ARN("notAnArn");

        private final String name;

        Kind(String name) {
            this.name = name;
        }

        static Kind named(String name) {
            for (Kind kind : values()) {
                if (kind.name.equals(name)) {
                    return kind;
                }
            }
            throw new IllegalStateException(RESOURCE_NAME + " names a value " + name + " no reader knows");
        }
    }

    /**
     * What an operation answers a role of a kind it refuses: {@code status} is null where neither a recording nor
     * botocore gives one, and {@code ordered} says AWS refuses it only after checks of its own, which the measurement
     * giving that order gives a status for.
     */
    record Answer(String code, Integer status, String message, Set<Kind> refuses, boolean ordered) {
    }

    /** A refusal of a passed role, as the service answers it. */
    public record Refusal(String code, String message, int status) {

        /** The refusal as the error a service throws. */
        public AwsException exception() {
            return new AwsException(code, message, status);
        }
    }

    private static final class Holder {
        static final Map<Passed, Map<String, Answer>> TABLE = VendoredResources.read(RESOURCE_NAME,
                "cross-account pass role table", CrossAccountPassRoles::parse);
    }

    private CrossAccountPassRoles() {
    }

    /** Every operation the table reads for what is {@code passed}, with what it answers a value it refuses. */
    static Map<String, Answer> table(Passed passed) {
        return Holder.TABLE.get(passed);
    }

    /** Whether the table reads anything a request for {@code operation} passes. */
    static boolean reads(String operation) {
        return operation != null && Holder.TABLE.values().stream().anyMatch(table -> table.containsKey(operation));
    }

    /**
     * What a request for {@code operation}, as {@code <namespace>:<Operation>}, answers a value it refuses as
     * {@code passed}.
     */
    static Optional<Answer> of(Passed passed, String operation) {
        return operation == null ? Optional.empty() : Optional.ofNullable(Holder.TABLE.get(passed).get(operation));
    }

    /**
     * Whether a request for {@code operation} made in {@code accountId} refuses {@code value} as {@code passed}, before
     * IAM decides on passing it.
     */
    static boolean refuses(Passed passed, String operation, String value, String accountId) {
        Kind kind = kind(value, accountId);
        return kind != null && of(passed, operation).map(answer -> answer.refuses().contains(kind)).orElse(false);
    }

    /** The kind of value {@code value} is to a request made in {@code accountId}; null for one of its account. */
    static Kind kind(String value, String accountId) {
        if (!AwsArnUtils.isArn(value)) {
            return Kind.NOT_AN_ARN;
        }
        return AwsArnUtils.parse(value).accountId().equals(accountId) ? null : Kind.ANOTHER_ACCOUNT;
    }

    /**
     * The refusal of {@code value}, passed as {@code passed} to the {@code operation} of {@code namespace} in a call made
     * in {@code accountId}, that the operation's service raises only after checks of its own; empty when the table gives
     * the operation no such refusal of that value, or the value is of the account.
     */
    public static Optional<Refusal> ordered(Passed passed, String namespace, String operation, String value,
                                            String accountId) {
        if (value == null) {
            return Optional.empty();
        }
        Kind kind = kind(value, accountId);
        return of(passed, namespace + ":" + operation)
                .filter(answer -> answer.ordered() && kind != null && answer.refuses().contains(kind))
                .map(answer -> new Refusal(answer.code(), answer.message(), answer.status()));
    }

    static Map<Passed, Map<String, Answer>> parse(InputStream in) throws IOException {
        JsonNode document = MAPPER.readTree(in);
        if (!document.path(Passed.ROLE.field).isObject() || document.path(Passed.ROLE.field).isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " carries no operations");
        }
        Map<Passed, Map<String, Answer>> tables = new EnumMap<>(Passed.class);
        for (Passed passed : Passed.values()) {
            JsonNode operations = document.path(passed.field);
            if (!operations.isObject()) {
                throw new IllegalStateException(RESOURCE_NAME + " carries no " + passed.field);
            }
            tables.put(passed, answers(operations));
        }
        return Map.copyOf(tables);
    }

    private static Map<String, Answer> answers(JsonNode operations) {
        Map<String, Answer> answers = new LinkedHashMap<>();
        operations.properties().forEach(operation -> {
            JsonNode entry = operation.getValue();
            Set<Kind> refuses = EnumSet.noneOf(Kind.class);
            entry.path("refuses").valueStream().map(JsonNodes::asText).map(Kind::named).forEach(refuses::add);
            if (refuses.isEmpty()) {
                // The suite records the refusal, but no value it refuses could be read: nothing is refused for it.
                return;
            }
            String code = JsonNodes.asText(entry.path("code"), "");
            String message = JsonNodes.asText(entry.path("message"), "");
            if (code.isEmpty() || message.isEmpty()) {
                throw new IllegalStateException(RESOURCE_NAME + " gives no code or message for " + operation.getKey());
            }
            JsonNode status = entry.path("status");
            if (entry.has("order") && !status.isInt()) {
                // Its service raises it with no request's protocol to take a status from.
                throw new IllegalStateException(RESOURCE_NAME + " gives no status for " + operation.getKey()
                        + ", which its service refuses after checks of its own");
            }
            answers.put(operation.getKey(), new Answer(code, status.isInt() ? status.asInt() : null, message,
                    Set.copyOf(refuses), entry.has("order")));
        });
        return Map.copyOf(answers);
    }
}

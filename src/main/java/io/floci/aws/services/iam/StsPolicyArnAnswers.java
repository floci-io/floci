package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * What STS answers the managed session policies a request names, read once from
 * {@code aws/sts-policy-arn-answers.json}, which {@code tools/aws/fetch_sts_policy_arn_answers.py} vendors from every
 * recording and check of AWS's evaluation suite naming them. The suite's answers are placed by what the request named:
 * more ARNs than botocore documents for the operation, an ARN that the Service Reference's format for a managed policy
 * does not describe, one whose path or name is longer than {@code CreatePolicy} lets a policy's be (so it names no
 * policy that could exist, and is refused as an ARN that cannot be parsed), or one naming no policy. An operation is
 * refused only for what the suite records it refusing; anything else is left to what follows.
 *
 * <p>No recording says which refusal comes first where a request names several wrong ARNs, or more ARNs than the limit
 * and a wrong one among them. They are answered in the order above, the form of every ARN before any lookup, as the
 * recordings show the form of an ARN read before the lookup of a SAML provider.
 */
final class StsPolicyArnAnswers {

    static final String RESOURCE = "aws/sts-policy-arn-answers.json";
    private static final String DESCRIPTION = "STS managed session policy answers";
    /** Where a message names the refused ARN. */
    private static final String ARN_PLACEHOLDER = "{arn}";

    /** What a request's managed session policies are refused for, in the order a refusal is looked for. */
    enum Refused {
        OVER_LIMIT("overLimit"),
        NOT_OF_TYPE("notOfType"),
        UNPARSED("unparsed"),
        NO_SUCH("noSuch");

        private final String key;

        Refused(String key) {
            this.key = key;
        }
    }

    /** What STS answers a class of refused request with, the refused ARN written {@code {arn}} in the message. */
    record Answer(int status, String code, String message) {

        /** The refusal of {@code arn}, or of the request as a whole where {@code arn} is null. */
        Refusal refusing(String arn) {
            return new Refusal(status, code, arn == null ? message : message.replace(ARN_PLACEHOLDER, arn));
        }
    }

    /** A refusal as STS answers it. */
    record Refusal(int status, String code, String message) {
    }

    /**
     * The ARN format of the type every managed session policy is of, the variable of it holding the policy's path and
     * name, and how long that path and that name may be.
     */
    record PolicyType(String format, String variable, int pathMax, int nameMax) {

        boolean describes(String arn) {
            return RequestResources.describes(format, arn);
        }

        /** Whether the path or the name {@code arn}, an ARN of the type, holds is longer than a policy's may be. */
        boolean pastBounds(String arn) {
            String value = RequestResources.variablesOf(format, arn)
                    .map(variables -> variables.getOrDefault(variable, "")).orElse("");
            int at = value.lastIndexOf('/');
            String path = "/" + value.substring(0, at + 1);
            String name = value.substring(at + 1);
            return path.length() > pathMax || name.length() > nameMax;
        }
    }

    /** The type, and by operation the answer to each class of refused request the suite records it answering. */
    record Table(PolicyType type, Map<String, Map<Refused, Answer>> refusals) {

        /**
         * The refusal of {@code arns}, the managed session policies {@code operation}'s request names, where it may
         * name {@code limit} of them; empty where none the suite records for the operation applies. {@code exists}
         * says whether an ARN names a policy, asked only where the operation's refusal of one naming none is recorded.
         */
        Optional<Refusal> refusal(String operation, List<String> arns, int limit, Predicate<String> exists) {
            Map<Refused, Answer> answers = refusals.getOrDefault(operation, Map.of());
            for (Refused refused : Refused.values()) {
                Answer answer = answers.get(refused);
                if (answer == null) {
                    continue;
                }
                if (refused == Refused.OVER_LIMIT) {
                    if (arns.size() > limit) {
                        return Optional.of(answer.refusing(null));
                    }
                    continue;
                }
                for (String arn : arns) {
                    if (refuses(refused, arn, exists)) {
                        return Optional.of(answer.refusing(arn));
                    }
                }
            }
            return Optional.empty();
        }

        private boolean refuses(Refused refused, String arn, Predicate<String> exists) {
            return switch (refused) {
                case OVER_LIMIT -> false;
                case NOT_OF_TYPE -> !type.describes(arn);
                case UNPARSED -> type.describes(arn) && type.pastBounds(arn);
                case NO_SUCH -> type.describes(arn) && !type.pastBounds(arn) && !exists.test(arn);
            };
        }
    }

    private static final class Loaded {
        static final Table TABLE = VendoredResources.read(RESOURCE, DESCRIPTION,
                in -> table(JacksonConfig.jsonMapper().readTree(in)));
    }

    private StsPolicyArnAnswers() {
    }

    /** {@link Table#refusal} of the vendored table. */
    static Optional<Refusal> refusal(String operation, List<String> arns, int limit, Predicate<String> exists) {
        return Loaded.TABLE.refusal(operation, arns, limit, exists);
    }

    static Table table(JsonNode root) {
        JsonNode type = root.path("type");
        JsonNode bounds = root.path("bounds");
        if (!type.path("format").isString() || !type.path("variable").isString() || !bounds.path("path").isInt()
                || !bounds.path("name").isInt()) {
            throw new IllegalStateException(RESOURCE + " gives no managed policy type and bounds");
        }
        Map<String, Map<Refused, Answer>> refusals = new HashMap<>();
        root.path("refusals").properties().forEach(operation -> {
            Map<Refused, Answer> answers = new EnumMap<>(Refused.class);
            for (Refused refused : Refused.values()) {
                JsonNode answer = operation.getValue().path(refused.key);
                if (answer.isMissingNode()) {
                    continue;
                }
                if (!answer.path("status").isInt() || !answer.path("code").isString()
                        || !answer.path("message").isString()) {
                    throw new IllegalStateException(RESOURCE + " has a malformed " + refused.key + " answer for "
                            + operation.getKey());
                }
                answers.put(refused, new Answer(answer.path("status").intValue(),
                        JsonNodes.asText(answer.path("code")), JsonNodes.asText(answer.path("message"))));
            }
            if (answers.size() != operation.getValue().size()) {
                throw new IllegalStateException(RESOURCE + " answers " + operation.getKey()
                        + " for a class this does not read");
            }
            refusals.put(operation.getKey(), Map.copyOf(answers));
        });
        if (refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " has no refusals");
        }
        return new Table(new PolicyType(JsonNodes.asText(type.path("format")), JsonNodes.asText(type.path("variable")),
                bounds.path("path").intValue(), bounds.path("name").intValue()), Map.copyOf(refusals));
    }
}

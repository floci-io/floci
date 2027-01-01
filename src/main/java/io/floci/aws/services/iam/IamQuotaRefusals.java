package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * What IAM answers a request past one of its quotas or limits, as AWS's evaluation suite records it and AWS's emulator
 * answers it, read from the vendored {@code aws/iam-quota-refusals.json} that
 * {@code tools/aws/fetch_iam_quota_refusals.py} generates. A message naming a quota ("Cannot exceed quota for
 * ClientIdsPerOpenIdConnectProvider: 100") is kept by the quota, with the operations its sources answer it on; every
 * other message an operation answers in LimitExceededException ("The number of tags has reached the maximum limit.")
 * is kept by the operation, and the one a suite test verifies is the one answered. The code and status are those
 * botocore gives the error each operation answers these in. A missing or malformed file is a build defect, so loading
 * fails rather than leaving a limit unanswered.
 */
final class IamQuotaRefusals {

    private static final String RESOURCE = "aws/iam-quota-refusals.json";
    private static final String LIMIT = "{limit}";
    private static final String VALUE = "{}";

    private record Error(String code, int status) {
    }

    private record Quota(String message, OptionalInt limit, Set<String> operations) {
    }

    private record Limit(String message, OptionalInt limit, int values) {
    }

    private record Table(Map<String, Quota> quotas, Map<String, List<Limit>> limits, Map<String, Error> errors) {
    }

    private static final class Holder {
        static final Table TABLE = VendoredResources.read(RESOURCE, "IAM quota refusals", IamQuotaRefusals::read);
    }

    private IamQuotaRefusals() {
    }

    private static Table read(InputStream input) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(input);
        Map<String, Quota> quotas = new HashMap<>();
        for (Map.Entry<String, JsonNode> quota : root.path("quotas").properties()) {
            JsonNode entry = quota.getValue();
            // The operations a handler or a recording answers the quota on; failing any, those of the suite tests that
            // verify its message, which name the operations they call and not the one answering.
            List<String> operations = JsonNodes.strings(entry.path("operations"));
            if (operations.isEmpty()) {
                operations = JsonNodes.strings(entry.path("checked"));
            }
            quotas.put(quota.getKey(), new Quota(VendoredResources.text(RESOURCE, entry, "message"),
                    limitOf(entry), Set.copyOf(operations)));
        }
        Map<String, List<Limit>> limits = new HashMap<>();
        for (Map.Entry<String, JsonNode> operation : root.path("limits").properties()) {
            List<Limit> verified = new ArrayList<>();
            for (JsonNode entry : operation.getValue()) {
                if (VendoredResources.flag(RESOURCE, entry, "verified")) {
                    verified.add(new Limit(VendoredResources.text(RESOURCE, entry, "message"), limitOf(entry),
                            VendoredResources.number(RESOURCE, entry, "values")));
                }
            }
            limits.put(operation.getKey(), List.copyOf(verified));
        }
        Map<String, Error> errors = new HashMap<>();
        for (Map.Entry<String, JsonNode> operation : root.path("errors").properties()) {
            errors.put(operation.getKey(), new Error(VendoredResources.text(RESOURCE, operation.getValue(), "code"),
                    VendoredResources.number(RESOURCE, operation.getValue(), "status")));
        }
        if (quotas.isEmpty() || limits.isEmpty() || errors.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " is malformed");
        }
        return new Table(Map.copyOf(quotas), Map.copyOf(limits), Map.copyOf(errors));
    }

    private static OptionalInt limitOf(JsonNode entry) {
        JsonNode limit = entry.path("limit");
        if (limit.isNull()) {
            return OptionalInt.empty();
        }
        if (!limit.isInt()) {
            throw new IllegalStateException(RESOURCE + " gives a limit that is no whole number");
        }
        return OptionalInt.of(limit.asInt());
    }

    private static Quota quota(String name) {
        Quota quota = Holder.TABLE.quotas().get(name);
        if (quota == null) {
            throw new IllegalStateException(RESOURCE + " has no quota " + name);
        }
        return quota;
    }

    private static Error error(String operation) {
        Error error = Holder.TABLE.errors().get(operation);
        if (error == null) {
            throw new IllegalStateException(RESOURCE + " gives " + operation + " no error past a limit");
        }
        return error;
    }

    private static Limit verifiedLimit(String operation) {
        List<Limit> verified = Holder.TABLE.limits().getOrDefault(operation, List.of());
        if (verified.size() != 1) {
            throw new IllegalStateException(RESOURCE + " verifies " + verified.size() + " limit messages of "
                    + operation + ", not one");
        }
        return verified.get(0);
    }

    /** The value of the quota {@code name}, as the suite or the emulator gives it. */
    static int limit(String name) {
        return quota(name).limit().orElseThrow(() -> new IllegalStateException(
                RESOURCE + " gives the quota " + name + " no value"));
    }

    /** What IAM answers {@code operation} past the quota {@code name}, at the value the table gives it. */
    static AwsException exceeded(String operation, String name) {
        return exceeded(operation, name, limit(name));
    }

    /** What IAM answers {@code operation} past the quota {@code name}, whose value is {@code limit}. */
    static AwsException exceeded(String operation, String name, int limit) {
        Quota quota = quota(name);
        if (!quota.operations().contains(operation)) {
            throw new IllegalStateException(RESOURCE + " ties the quota " + name + " to no " + operation);
        }
        Error error = error(operation);
        return new AwsException(error.code(), worded(quota.message(), limit, List.of()), error.status());
    }

    /**
     * What IAM answers {@code operation} past its limit, in the one message a suite test verifies for it, at the value
     * the table gives it, each value of the request it names in {@code values}, in order.
     */
    static AwsException limitExceeded(String operation, String... values) {
        return limitExceeded(operation, verifiedLimit(operation).limit().orElse(0), values);
    }

    /** As {@link #limitExceeded(String, String...)}, the limit's value {@code value}. */
    static AwsException limitExceeded(String operation, int value, String... values) {
        Limit limit = verifiedLimit(operation);
        if (limit.values() != values.length) {
            throw new IllegalStateException(RESOURCE + " words " + operation + "'s limit with " + limit.values()
                    + " values of the request, not " + values.length);
        }
        Error error = error(operation);
        return new AwsException(error.code(), worded(limit.message(), value, List.of(values)), error.status());
    }

    /** {@code template} with {@code {limit}} written {@code limit}, each {@code {}} the next of {@code values}. */
    private static String worded(String template, int limit, List<String> values) {
        StringBuilder worded = new StringBuilder();
        int next = 0;
        int index = 0;
        while (index < template.length()) {
            if (template.startsWith("{{", index) || template.startsWith("}}", index)) {
                worded.append(template.charAt(index));
                index += 2;
            } else if (template.startsWith(LIMIT, index)) {
                worded.append(limit);
                index += LIMIT.length();
            } else if (template.startsWith(VALUE, index)) {
                worded.append(values.get(next++));
                index += VALUE.length();
            } else {
                worded.append(template.charAt(index++));
            }
        }
        return worded.toString();
    }
}

package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * What S3 answers a policy past the size it limits it to, and the detail it locates a refused statement with, read once
 * from {@code aws/s3-policy-refusals.json}, which {@code tools/aws/fetch_s3_policy_refusals.py} vendors from the S3
 * user guide ("Bucket policies are limited to 20 KB in size."), from AWS's evaluation suite, whose checks record what
 * {@code PutBucketPolicy} answered real AWS's callers and whose recordings of S3's and S3 Control's wire traffic give
 * what they answered each policy put (its {@code answers}), and from AWS's emulator's record of the wire traffic of
 * real AWS, and nothing else writes.
 *
 * <p>S3 measures a policy as the document normalized ("Normalized policy document exceeds the maximum allowed size of
 * 20480 bytes"), the suite's check bucket-policy-size-limit-ignores-whitespace-and-rejects-an-oversized-document
 * storing an indented policy of over 25 KB whose JSON without its whitespace is 20000 bytes: the whitespace between the
 * document's JSON tokens is not counted.
 */
final class S3PolicyRefusals {

    static final String RESOURCE = "aws/s3-policy-refusals.json";

    /** A refusal of a policy past {@code limit} bytes, its message naming the limit where it says {@code {limit}}. */
    record Refusal(String code, String message, int limit) {

        /** Whether {@code policy}, normalized, is past the limit. */
        boolean refuses(String policy) {
            return normalizedSize(policy) > limit;
        }

        /** The message, the limit written in. */
        String worded() {
            return message.replace("{limit}", Integer.toString(limit));
        }
    }

    /**
     * A detail, the values it names written as placeholders, and those of its placeholders whose case the recordings do
     * not tell ({@code uncased}): every answer giving it held a value capitals would not change ("AWS"), so it locates
     * a refusal only by such a value.
     */
    record Detail(String template, Set<String> uncased) {
    }

    private static final class Holder {
        static final Map<String, Refusal> REFUSALS = VendoredResources.read(RESOURCE, "S3 policy size refusals",
                in -> refusals(JacksonConfig.jsonMapper().readTree(in)));
    }

    private static final class Details {
        static final Map<List<String>, Detail> DETAILS = VendoredResources.read(RESOURCE, "S3 policy refusal details",
                in -> details(JacksonConfig.jsonMapper().readTree(in)));
    }

    private S3PolicyRefusals() {
    }

    /** The refusal S3 answers {@code operation} with for a policy past its size; none for an operation given none. */
    static Optional<Refusal> refusal(String operation) {
        return Optional.ofNullable(Holder.REFUSALS.get(operation));
    }

    /**
     * The detail {@code service} sends beside the refusal {@code code} worded {@code message} in answer to
     * {@code operation}, the values it names from the refused document written as placeholders ({@code {action}},
     * {@code {sid}}, {@code {resource}}, {@code {principal}}, {@code {principal_type}}), in capitals for a value it
     * writes in capitals ({@code {PRINCIPAL_TYPE}}); none for a refusal it sends none with, or one whose detail no
     * record gives.
     */
    static Optional<Detail> detail(String service, String operation, String code, String message) {
        return Optional.ofNullable(Details.DETAILS.get(List.of(service, operation, code, message)));
    }

    /**
     * The details of {@code table}, by the service, the operation, the code and the message each is sent beside.
     *
     * @throws IllegalStateException when the table gives none, an entry missing its service, operation, code, message
     *                               or detail, one naming as uncased a value its detail does not name, or a refusal two
     *                               details
     */
    static Map<List<String>, Detail> details(JsonNode table) {
        JsonNode entries = table.path("details");
        if (!entries.isArray() || entries.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " gives no detail of a refused policy");
        }
        Map<List<String>, Detail> details = new HashMap<>();
        for (JsonNode entry : entries) {
            JsonNode service = entry.path("service");
            JsonNode operation = entry.path("operation");
            JsonNode code = entry.path("code");
            JsonNode message = entry.path("message");
            JsonNode detail = entry.path("detail");
            if (!service.isString() || !operation.isString() || !code.isString() || !message.isString()
                    || !detail.isString()) {
                throw new IllegalStateException(RESOURCE + " gives a detail without its service, operation, code, "
                        + "message or detail: " + entry);
            }
            Set<String> uncased = new HashSet<>();
            for (JsonNode name : entry.path("uncased")) {
                if (!name.isString() || !detail.stringValue().contains("{" + name.stringValue() + "}")) {
                    throw new IllegalStateException(RESOURCE + " names as uncased " + name
                            + ", a value its detail does not name: " + entry);
                }
                uncased.add(name.stringValue());
            }
            if (details.put(List.of(service.stringValue(), operation.stringValue(), code.stringValue(),
                    message.stringValue()), new Detail(detail.stringValue(), Set.copyOf(uncased))) != null) {
                throw new IllegalStateException(RESOURCE + " gives " + message.stringValue() + " two details");
            }
        }
        return Map.copyOf(details);
    }

    /**
     * The refusals of {@code table}, by the operation answering each.
     *
     * @throws IllegalStateException when the table gives none, an entry missing its operation, code, message or limit,
     *                               or an operation twice
     */
    static Map<String, Refusal> refusals(JsonNode table) {
        JsonNode entries = table.path("refusals");
        if (!entries.isArray() || entries.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " gives no refusal of a policy past its size");
        }
        Map<String, Refusal> refusals = new HashMap<>();
        for (JsonNode entry : entries) {
            JsonNode operation = entry.path("operation");
            JsonNode code = entry.path("code");
            JsonNode message = entry.path("message");
            JsonNode limit = entry.path("limit");
            if (!operation.isString() || !code.isString() || !message.isString() || !limit.isInt()
                    || limit.intValue() <= 0) {
                throw new IllegalStateException(RESOURCE + " gives a refusal without its operation, code, message "
                        + "or limit: " + entry);
            }
            if (refusals.put(operation.stringValue(),
                    new Refusal(code.stringValue(), message.stringValue(), limit.intValue())) != null) {
                throw new IllegalStateException(RESOURCE + " gives " + operation.stringValue() + " two refusals");
            }
        }
        return Map.copyOf(refusals);
    }

    /**
     * The bytes of {@code document} in UTF-8 without the whitespace between its JSON tokens, the insignificant
     * whitespace RFC 8259 allows around them: space, horizontal tab, line feed and carriage return outside a string.
     * A text that is no JSON is measured the same way.
     */
    static int normalizedSize(String document) {
        int size = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int index = 0; index < document.length(); ) {
            int codePoint = document.codePointAt(index);
            index += Character.charCount(codePoint);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (codePoint == '\\') {
                    escaped = true;
                } else if (codePoint == '"') {
                    inString = false;
                }
            } else if (codePoint == '"') {
                inString = true;
            } else if (codePoint == ' ' || codePoint == '\t' || codePoint == '\n' || codePoint == '\r') {
                continue;
            }
            size += utf8Length(codePoint);
        }
        return size;
    }

    private static int utf8Length(int codePoint) {
        if (codePoint < 0x80) {
            return 1;
        }
        if (codePoint < 0x800) {
            return 2;
        }
        return codePoint < 0x10000 ? 3 : 4;
    }
}

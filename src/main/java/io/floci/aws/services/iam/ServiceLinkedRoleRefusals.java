package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM answers when a request reaches for what belongs to service-linked roles, as AWS's own fidelity checks
 * recorded it: {@code iam/service-linked-role-refusals.json}, which {@code tools/aws/fetch_iam_slr_refusals.py}
 * vendors from AWS's emulator evaluation suite and nothing else writes. A refusal with a member and a prefix is about
 * that member of the request beginning with the prefix, as CreateRole refuses the names reserved for a service-linked
 * role. The others are how an operation answers, and a message's {@code {Member}} is the request's value of that
 * member.
 */
final class ServiceLinkedRoleRefusals {

    private static final String RESOURCE_NAME = "iam/service-linked-role-refusals.json";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final List<Refusal> REFUSALS = load();

    /** One recorded refusal: {@code member} and {@code prefix} are null for one not about how a value begins. */
    record Refusal(String operation, String code, int status, String message, String member, String prefix) {

        AwsException exception(Map<String, String> request) {
            return new AwsException(code, message(request), status);
        }

        String message(Map<String, String> request) {
            String filled = message;
            for (Map.Entry<String, String> value : request.entrySet()) {
                filled = filled.replace("{" + value.getKey() + "}", value.getValue());
            }
            return filled;
        }
    }

    private ServiceLinkedRoleRefusals() {
    }

    /**
     * The refusal of {@code operation} for a member of {@code request} beginning with what is reserved for
     * service-linked roles, the first recorded one that applies, or empty.
     */
    static Optional<AwsException> reserved(String operation, Map<String, String> request) {
        for (Refusal refusal : REFUSALS) {
            if (refusal.operation().equals(operation) && refusal.member() != null) {
                String value = request.get(refusal.member());
                if (value != null && value.startsWith(refusal.prefix())) {
                    return Optional.of(refusal.exception(request));
                }
            }
        }
        return Optional.empty();
    }

    /** The message {@code operation} was recorded answering with {@code code}, filled from {@code request}. */
    static Optional<String> message(String operation, String code, Map<String, String> request) {
        return REFUSALS.stream()
                .filter(refusal -> refusal.operation().equals(operation) && refusal.code().equals(code)
                        && refusal.member() == null)
                .findFirst()
                .map(refusal -> refusal.message(request));
    }

    private static List<Refusal> load() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException("IAM service-linked role refusals resource not found: "
                        + RESOURCE_NAME);
            }
            return parse(in);
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("Failed to read the IAM service-linked role refusals " + RESOURCE_NAME, e);
        }
    }

    static List<Refusal> parse(InputStream in) throws IOException {
        List<Refusal> refusals = new ArrayList<>();
        for (JsonNode node : MAPPER.readTree(in).path("refusals")) {
            JsonNode when = node.path("when");
            refusals.add(new Refusal(node.path("operation").asText(), node.path("code").asText(),
                    node.path("status").asInt(), node.path("message").asText(),
                    when.isObject() ? when.path("member").asText() : null,
                    when.isObject() ? when.path("prefix").asText() : null));
        }
        if (refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE_NAME + " holds no refusal");
        }
        return List.copyOf(refusals);
    }
}

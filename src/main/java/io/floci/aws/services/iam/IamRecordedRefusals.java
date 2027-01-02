package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * What IAM answers a request in an error other than the validation layer's, as AWS's evaluation suite records it, read
 * from the vendored {@code aws/iam-validation-answers.json} that {@code tools/aws/fetch_iam_validation_answers.py}
 * generates: by the operation a recording's step answered it on, the code, the message with each value the request
 * sent written {@code {Member}}, and the status. An answer is looked up by the operation, the code and the request
 * members whose values it writes; one the suite records no single message for is a caller defect, refused at the
 * call. A missing or malformed file is a build defect, so loading fails rather than leaving an answer unworded.
 */
final class IamRecordedRefusals {

    private static final String RESOURCE = "aws/iam-validation-answers.json";

    private record Refusal(String code, String template, int status, Set<String> members) {
    }

    private static final class Holder {
        static final Map<String, List<Refusal>> REFUSALS =
                VendoredResources.read(RESOURCE, "IAM recorded refusals", IamRecordedRefusals::read);
    }

    private IamRecordedRefusals() {
    }

    private static Map<String, List<Refusal>> read(InputStream input) throws IOException {
        JsonNode root = JacksonConfig.jsonMapper().readTree(input);
        Map<String, List<Refusal>> refusals = new HashMap<>();
        for (Map.Entry<String, JsonNode> operation : root.path("services").path("iam").path("refusals").properties()) {
            List<Refusal> answered = new ArrayList<>();
            for (JsonNode entry : operation.getValue()) {
                String template = VendoredResources.text(RESOURCE, entry, "message");
                answered.add(new Refusal(VendoredResources.text(RESOURCE, entry, "code"), template,
                        VendoredResources.number(RESOURCE, entry, "status"), Set.copyOf(filled(template, Map.of(),
                                new LinkedHashSet<>()).members())));
            }
            refusals.put(operation.getKey(), List.copyOf(answered));
        }
        if (refusals.isEmpty()) {
            throw new IllegalStateException(RESOURCE + " holds no refusal IAM answers");
        }
        return Map.copyOf(refusals);
    }

    /** What {@code operation} answers in {@code code} where its message writes no value of the request. */
    static AwsException refusal(String operation, String code) {
        return answer(operation, code, Map.of());
    }

    /** What {@code operation} answers in {@code code} where its message writes {@code member}'s value alone. */
    static AwsException refusal(String operation, String code, String member, String value) {
        return answer(operation, code, Map.of(member, value));
    }

    private static AwsException answer(String operation, String code, Map<String, String> values) {
        List<Refusal> matching = Holder.REFUSALS.getOrDefault(operation, List.of()).stream()
                .filter(refusal -> refusal.code().equals(code) && refusal.members().equals(values.keySet()))
                .toList();
        if (matching.size() != 1) {
            throw new IllegalStateException(RESOURCE + " records " + matching.size() + " answers of " + operation
                    + " in " + code + " writing " + values.keySet() + ", not one");
        }
        Refusal refusal = matching.getFirst();
        return new AwsException(refusal.code(), filled(refusal.template(), values, new LinkedHashSet<>()).text(),
                refusal.status());
    }

    private record Filled(String text, Set<String> members) {
    }

    /**
     * A template with each {@code {Member}} written as {@code values} gives it, a member it gives none left as written,
     * and each doubled brace as one; {@code members} collects the members it writes.
     */
    private static Filled filled(String template, Map<String, String> values, Set<String> members) {
        StringBuilder text = new StringBuilder();
        int at = 0;
        while (at < template.length()) {
            char c = template.charAt(at);
            if ((c == '{' || c == '}') && at + 1 < template.length() && template.charAt(at + 1) == c) {
                text.append(c);
                at += 2;
            } else if (c == '{') {
                int end = template.indexOf('}', at);
                if (end < 0) {
                    throw new IllegalStateException(RESOURCE + " holds a message not written as a template: "
                            + template);
                }
                String member = template.substring(at + 1, end);
                members.add(member);
                text.append(values.getOrDefault(member, template.substring(at, end + 1)));
                at = end + 1;
            } else {
                text.append(c);
                at++;
            }
        }
        return new Filled(text.toString(), members);
    }
}

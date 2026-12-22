package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The condition each AddPermission member becomes in the statement Lambda adds to a function's resource-based policy,
 * read from the table {@code tools/aws/regen_lambda_permission_conditions.py} generates from the AWS Lambda developer
 * guide's add-permission examples that print the statement Lambda added: the operator it sits under and the key,
 * spelled as Lambda spells it ({@code --source-arn} is {@code ArnLike} on {@code AWS:SourceArn}).
 */
final class LambdaPermissionConditions {

    /** The operator a member's value sits under and the key it is the value of, as Lambda writes them. */
    record Written(String operator, String key) {}

    private static final Map<String, Written> CONDITIONS = VendoredResources.read(
            "aws/lambda-permission-conditions.json", "Lambda permission conditions", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("conditions").isObject() || document.path("conditions").isEmpty()) {
                    throw new IllegalStateException("Malformed Lambda permission condition table");
                }
                Map<String, Written> conditions = new LinkedHashMap<>();
                for (Map.Entry<String, JsonNode> member : document.path("conditions").properties()) {
                    String operator = member.getValue().path("operator").asString("");
                    String key = member.getValue().path("key").asString("");
                    if (operator.isEmpty() || key.isEmpty()) {
                        throw new IllegalStateException("Malformed Lambda permission condition table: "
                                + member.getKey() + " gives no operator or key");
                    }
                    conditions.put(member.getKey(), new Written(operator, key));
                }
                return Collections.unmodifiableMap(conditions);
            });

    private LambdaPermissionConditions() {}

    /** Each AddPermission member, by the name botocore gives it, with the condition it becomes. */
    static Map<String, Written> conditions() {
        return CONDITIONS;
    }
}

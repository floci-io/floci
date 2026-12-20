package io.floci.aws.services.dynamodb;

import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

final class DynamoDbResourcePolicyFixture {

    private DynamoDbResourcePolicyFixture() {
    }

    static String policyOn(String resource, String principal, String action, String condition) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":" + principal
                + "},\"Action\":" + action + ",\"Resource\":\"" + resource + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}]}";
    }

    static ObjectNode request(String arn, String policy, String expected) {
        ObjectNode request = JsonNodeFactory.instance.objectNode();
        if (arn != null) {
            request.put("ResourceArn", arn);
        }
        if (policy != null) {
            request.put("Policy", policy);
        }
        if (expected != null) {
            request.put("ExpectedRevisionId", expected);
        }
        return request;
    }
}

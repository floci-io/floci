package io.floci.aws.services.sns;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SnsDefaultTopicPolicyTest {

    private static final String TOPIC_ARN = "arn:aws:sns:eu-west-1:111111111111:orders";
    private static final String OWNER = "111111111111";

    @Test
    void aNewTopicsPolicyIsThePrintedOneNamingTheTopicAndItsOwner() {
        // Catches: the example topic's ARN or its misprinted 13-digit owner kept in a topic's policy
        JsonNode statement = SnsDefaultTopicPolicy.policy(TOPIC_ARN, OWNER).path("Statement").path(0);

        assertEquals(TOPIC_ARN, statement.path("Resource").asString());
        assertEquals(OWNER, statement.path("Condition").path("StringEquals").path("AWS:SourceOwner").asString());
    }

    @Test
    void aNewTopicsPolicyKeepsWhatTheGuidePrints() {
        // Catches: the version, ids, principal or actions written other than the SNS guide's example prints them
        ObjectNode policy = SnsDefaultTopicPolicy.policy(TOPIC_ARN, OWNER);
        JsonNode statement = policy.path("Statement").path(0);
        List<String> actions = new ArrayList<>();
        statement.path("Action").forEach(action -> actions.add(action.asString()));

        assertEquals("2008-10-17", policy.path("Version").asString());
        assertEquals("__default_policy_ID", policy.path("Id").asString());
        assertEquals(1, policy.path("Statement").size());
        assertEquals("__default_statement_ID", statement.path("Sid").asString());
        assertEquals("Allow", statement.path("Effect").asString());
        assertEquals("*", statement.path("Principal").path("AWS").asString());
        assertEquals(List.of("SNS:Subscribe", "SNS:ListSubscriptionsByTopic", "SNS:DeleteTopic",
                "SNS:GetTopicAttributes", "SNS:Publish", "SNS:RemovePermission", "SNS:AddPermission",
                "SNS:SetTopicAttributes"), actions);
    }

    @Test
    void eachTopicGetsAPolicyOfItsOwn() {
        // Catches: the table's policy handed out and written in place, so one topic's values reach another's
        ObjectNode first = SnsDefaultTopicPolicy.policy(TOPIC_ARN, OWNER);
        first.put("Id", "edited");
        ObjectNode second = SnsDefaultTopicPolicy.policy("arn:aws:sns:eu-west-1:222222222222:audit", "222222222222");

        assertEquals("__default_policy_ID", second.path("Id").asString());
        assertEquals("arn:aws:sns:eu-west-1:222222222222:audit",
                second.path("Statement").path(0).path("Resource").asString());
        assertEquals(TOPIC_ARN, first.path("Statement").path(0).path("Resource").asString());
    }
}

package io.floci.aws.services.sns;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.List;

/**
 * The policy Amazon SNS gives a new topic, read from the table {@code tools/aws/regen_sns_default_topic_policy.py}
 * generates from the Amazon SNS developer guide's get-topic-attributes example: the policy as the example prints it,
 * with the places holding the example topic's ARN and the account that owns it, where a topic's own are written.
 */
final class SnsDefaultTopicPolicy {

    /** The printed policy, and the places holding the example topic's ARN and its owner, each a list of steps. */
    private record Table(ObjectNode policy, List<List<JsonNode>> topicArn, List<List<JsonNode>> owner) {}

    private static final Table TABLE = VendoredResources.read(
            "aws/sns-default-topic-policy.json", "SNS default topic policy", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!(document.path("policy") instanceof ObjectNode policy) || policy.isEmpty()) {
                    throw new IllegalStateException("Malformed SNS default topic policy table: no policy");
                }
                Table table = new Table(policy, places(document, "topicArn"), places(document, "owner"));
                // Each place holds a string of the policy, so a topic's policy is never written short of one.
                fill(table.policy().deepCopy(), table, "", "");
                return table;
            });

    private SnsDefaultTopicPolicy() {}

    /** The policy of a topic with no policy of its own: the printed one, holding the topic's ARN and owner. */
    static ObjectNode policy(String topicArn, String ownerAccountId) {
        return fill(TABLE.policy().deepCopy(), TABLE, topicArn, ownerAccountId);
    }

    private static ObjectNode fill(ObjectNode policy, Table table, String topicArn, String ownerAccountId) {
        table.topicArn().forEach(place -> write(policy, place, topicArn));
        table.owner().forEach(place -> write(policy, place, ownerAccountId));
        return policy;
    }

    private static List<List<JsonNode>> places(JsonNode document, String name) {
        JsonNode listed = document.path(name);
        // A policy always names its topic; it may name no owner.
        if (!listed.isArray() || (listed.isEmpty() && "topicArn".equals(name))) {
            throw new IllegalStateException("Malformed SNS default topic policy table: no " + name + " places");
        }
        List<List<JsonNode>> places = new ArrayList<>();
        for (JsonNode place : listed) {
            List<JsonNode> steps = new ArrayList<>();
            place.forEach(steps::add);
            if (steps.isEmpty()) {
                throw new IllegalStateException("Malformed SNS default topic policy table: an empty " + name
                        + " place");
            }
            places.add(List.copyOf(steps));
        }
        return List.copyOf(places);
    }

    /** Writes {@code value} at a place of the policy, a string there now: an object's member or a list's item. */
    private static void write(ObjectNode policy, List<JsonNode> place, String value) {
        JsonNode parent = policy;
        for (JsonNode step : place.subList(0, place.size() - 1)) {
            parent = step.isInt() ? parent.path(step.asInt()) : parent.path(step.asString(""));
        }
        JsonNode last = place.get(place.size() - 1);
        if (parent instanceof ObjectNode object && last.isString() && object.path(last.asString()).isString()) {
            object.put(last.asString(), value);
        } else if (parent instanceof ArrayNode list && last.isInt() && list.path(last.asInt()).isString()) {
            list.set(last.asInt(), StringNode.valueOf(value));
        } else {
            throw new IllegalStateException("Malformed SNS default topic policy table: " + place
                    + " holds no string of the policy");
        }
    }
}

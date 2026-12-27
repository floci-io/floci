package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.DynamoDbRequests.ddb;

/** The requests of the Contributor Insights tests, in JSON with single quotes, and what they counted. */
final class ContributorInsightsRequests {

    private ContributorInsightsRequests() {}

    static JsonNode json(String body) {
        return JacksonConfig.jsonMapper().readTree(body.replace('\'', '"'));
    }

    /** Sends a request over HTTP. */
    static JsonNode send(String action, String body) {
        return JacksonConfig.jsonMapper().readTree(ddb(action, body.replace('\'', '"'))
                .statusCode(200).extract().asString());
    }

    /** A table with a global index byG on g and a local index byL on l. */
    static void createIndexedTable(String table) {
        send("CreateTable", """
                {'TableName':'%s','BillingMode':'PAY_PER_REQUEST',
                 'KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},{'AttributeName':'sk','KeyType':'RANGE'}],
                 'AttributeDefinitions':[{'AttributeName':'pk','AttributeType':'S'},
                     {'AttributeName':'sk','AttributeType':'N'},{'AttributeName':'g','AttributeType':'S'},
                     {'AttributeName':'l','AttributeType':'S'}],
                 'GlobalSecondaryIndexes':[{'IndexName':'byG','KeySchema':[{'AttributeName':'g','KeyType':'HASH'}],
                     'Projection':{'ProjectionType':'KEYS_ONLY'}}],
                 'LocalSecondaryIndexes':[{'IndexName':'byL','KeySchema':[{'AttributeName':'pk','KeyType':'HASH'},
                     {'AttributeName':'l','KeyType':'RANGE'}],'Projection':{'ProjectionType':'KEYS_ONLY'}}]}
                """.formatted(table));
    }

    /** Turns Contributor Insights on for the table and for its index byG. */
    static void enableInsights(String table) {
        send("UpdateContributorInsights",
                "{'TableName':'%s','ContributorInsightsAction':'ENABLE'}".formatted(table));
        send("UpdateContributorInsights",
                "{'TableName':'%s','IndexName':'byG','ContributorInsightsAction':'ENABLE'}".formatted(table));
    }

    /** Gives a request to a handler that runs without a server. */
    static JsonNode handle(NativeDynamoDbJsonHandler handler, String action, String body) {
        try {
            return JacksonConfig.jsonMapper().valueToTree(handler.handle(action, json(body), "us-east-1").getEntity());
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rule of a kind, such as PKC, in an answer of DescribeContributorInsights. */
    static String ruleName(JsonNode description, String kind) {
        return description.path("ContributorInsightsRuleList").valueStream().map(JsonNode::asString)
                .filter(name -> name.contains("-" + kind + "-")).findFirst().orElseThrow();
    }

    /** The units counted so far, over all minutes, so a test may run over the end of one. */
    static Map<List<String>, Double> countedUnits(DynamoDbService service, String arn) {
        Map<List<String>, Double> units = new HashMap<>();
        service.keyUsage().minutes(arn).forEach(minute ->
                minute.unitsByKey().forEach((key, counted) -> units.merge(key, counted, Double::sum)));
        return units;
    }
}

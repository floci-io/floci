package io.floci.aws.services.apigatewayv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a WebSocket {@code AWS} service integration is checked as the same request made directly:
 * its action on what the request names, in the service's IAM namespace, {@code iam:PassRole} on a role it passes and
 * the tagging action on tags it creates. One with a role calls as that role; one without, or with the
 * caller-passthrough value, is decided by the target's resource policy alone.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class WebSocketAwsServicePermissionIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Map<String, String> NUMBERED_TAGS = Map.of("Tags.member.1.Key", "team",
            "Tags.member.1.Value", "ws");
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String API_GATEWAY = "apigateway.amazonaws.com";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String apiId;
    private String name;
    private String topicArn;
    private WebSocket socket;
    private final WebSocketTestSupport.MultiMessageCapture capture = new WebSocketTestSupport.MultiMessageCapture();

    @BeforeEach
    void setUp() {
        name = "ws-permission-" + UUID.randomUUID().toString().substring(0, 8);
        topicArn = signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "CreateTopic", "Name", name))
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == 'TopicArn' }");
        apiId = WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis", Map.of("name", "ws-permission",
                "protocolType", "WEBSOCKET", "routeSelectionExpression", "$request.body.action"), "apiId");
        WebSocketTestSupport.create(ACCOUNT, REGION, "/v2/apis/" + apiId + "/stages", Map.of("stageName", "dev"),
                "stageName");
    }

    @AfterEach
    void tearDown() throws Exception {
        if (socket != null && !socket.isOutputClosed()) {
            socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS);
        }
        signed("apigateway").when().delete("/v2/apis/" + apiId);
        for (String topic : new String[] {topicArn, topicArn + "-tagged"}) {
            signed("sns").contentType("application/x-www-form-urlencoded")
                    .formParams(Map.of("Action", "DeleteTopic", "TopicArn", topic))
                    .when().post("/");
        }
        sendJson("events", "AWSEvents.RemoveTargets", "{\"Rule\":\"" + name + "\",\"Ids\":[\"t\"]}");
        sendJson("events", "AWSEvents.DeleteRule", "{\"Name\":\"" + name + "\"}");
        sendJson("dynamodb", "DynamoDB_20120810.DeleteTable", "{\"TableName\":\"" + name + "\"}");
        sendJson("logs", "Logs_20140328.DeleteLogGroup", "{\"logGroupName\":\"" + name + "\"}");
        sendJson("secretsmanager", "secretsmanager.RemoveRegionsFromReplication",
                "{\"SecretId\":\"" + name + "\",\"RemoveReplicaRegions\":[\"us-west-2\"]}");
        sendJson("secretsmanager", "secretsmanager.DeleteSecret",
                "{\"SecretId\":\"" + name + "\",\"ForceDeleteWithoutRecovery\":true}");
    }

    @Test
    void roleAllowedToPublishToTheTopicPublishes() throws Exception {
        publishRoute(role(statement("sns:Publish", topicArn)));

        assertSucceeded("<PublishResponse");
    }

    @Test
    void roleAllowedToPublishToAnotherTopicIsRefused() throws Exception {
        publishRoute(role(statement("sns:Publish", topicArn + "-other")));

        assertRefused();
    }

    @Test
    void roleWithoutPublishIsRefused() throws Exception {
        publishRoute(role(statement("sns:GetTopicAttributes", topicArn)));

        assertRefused();
    }

    @Test
    void roleThatDoesNotTrustApiGatewayIsRefused() throws Exception {
        publishRoute(createRole("lambda.amazonaws.com", policy(statement("sns:Publish", topicArn))));

        assertRefused();
    }

    @Test
    void topicPolicyGrantingTheRouteLetsAnIntegrationWithoutARolePublish() throws Exception {
        allowPublishFrom(WebSocketTestSupport.executeApiArn(REGION, ACCOUNT, apiId, "dev/$default"));
        publishRoute(null);

        assertSucceeded("<PublishResponse");
    }

    @Test
    void topicPolicyGrantingAnotherApiRefusesAnIntegrationWithoutARole() throws Exception {
        allowPublishFrom(WebSocketTestSupport.executeApiArn(REGION, ACCOUNT, "otherapi", "*"));
        publishRoute(null);

        assertRefused();
    }

    @Test
    void callerPassthroughCredentialsAreDecidedByTheTopicPolicy() throws Exception {
        allowPublishFrom(WebSocketTestSupport.executeApiArn(REGION, ACCOUNT, apiId, "dev/$default"));
        publishRoute(PASSTHROUGH);

        assertSucceeded("<PublishResponse");
    }

    @Test
    void roleDeniedPublishOnATaggedTopicIsRefused() throws Exception {
        tagTopic("blocked", "true");
        publishRoute(role(statement("sns:Publish", topicArn), """
                {"Effect":"Deny","Action":"sns:Publish","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/blocked":"true"}}}"""));

        assertRefused();
    }

    @Test
    void topicPolicyConditionedOnTheTopicsTagSeesTheTag() throws Exception {
        tagTopic("open", "yes");
        allowPublishWhen("\"StringEquals\":{\"aws:ResourceTag/open\":\"yes\"}");
        publishRoute(null);

        assertSucceeded("<PublishResponse");
    }

    @Test
    void monitoringIsCheckedInTheCloudWatchNamespace() throws Exception {
        route("monitoring:action/PutMetricData", role(statement("cloudwatch:PutMetricData", "*")),
                "{\"Namespace\":\"" + name + "\",\"MetricData\":[{\"MetricName\":\"m\",\"Value\":1}]}");

        assertSucceeded("ok");
    }

    @Test
    void aPassedRoleNeedsPassRole() throws Exception {
        createRule();
        route("events:action/PutTargets", role(statement("events:PutTargets", "*")), putTargets());

        assertRefused();
    }

    @Test
    void aPassedRoleWithPassRoleIsPut() throws Exception {
        createRule();
        route("events:action/PutTargets", role(statement("events:PutTargets", "*"),
                statement("iam:PassRole", targetRoleArn())), putTargets());

        assertSucceeded("ok");
    }

    @Test
    void tagsOnACreateNeedTheTaggingAction() throws Exception {
        route("sns:action/CreateTopic", role(statement("sns:CreateTopic", "*")), createTaggedTopic());

        assertRefused();
    }

    @Test
    void tagsOnACreateWithTheTaggingActionAreCreated() throws Exception {
        route("sns:action/CreateTopic", role(statement("sns:CreateTopic", "*"), statement("sns:TagResource", "*")),
                createTaggedTopic());

        assertSucceeded("ok");
    }

    @Test
    void putItemNeedsPutItemOnTheTableItNames() throws Exception {
        createTable();
        String table = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + name;
        route("dynamodb:action/PutItem", role(statement("dynamodb:PutItem", table)), putItem());

        assertSucceeded("ok");
    }

    @Test
    void putItemOnAnotherTableIsRefused() throws Exception {
        createTable();
        String other = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + name + "-other";
        route("dynamodb:action/PutItem", role(statement("dynamodb:PutItem", other)), putItem());

        assertRefused();
    }

    /**
     * A transaction is checked as each of its items' actions on that item's table, as a direct request is: a role
     * allowed {@code dynamodb:PutItem} on the table makes a transaction putting an item into it.
     */
    @Test
    void aTransactionNeedsEachOfItsItemsActionsOnTheTableItNames() throws Exception {
        createTable();
        route("dynamodb:action/TransactWriteItems", role(statement("dynamodb:PutItem", tableArn())), transactPut());

        assertSucceeded("ok");
    }

    @Test
    void aTransactionPuttingIntoATableTheRoleMayNotWriteIsRefused() throws Exception {
        createTable();
        route("dynamodb:action/TransactWriteItems", role(statement("dynamodb:PutItem", tableArn() + "-other")),
                transactPut());

        assertRefused();
    }

    /** Each item is checked with its own keys: a policy naming the leading keys it may write sees the item's. */
    @Test
    void aTransactionsItemIsCheckedWithItsOwnLeadingKeys() throws Exception {
        createTable();
        route("dynamodb:action/TransactWriteItems", role(leadingKeysStatement("other")), transactPut());

        assertRefused();
    }

    @Test
    void aTransactionsItemWhoseLeadingKeyThePolicyNamesIsPut() throws Exception {
        createTable();
        route("dynamodb:action/TransactWriteItems", role(leadingKeysStatement("k1")), transactPut());

        assertSucceeded("ok");
    }

    /** A request is checked with the keys it carries, as a direct one is: a policy on leading keys sees its item's. */
    @Test
    void putItemIsCheckedWithItsLeadingKeys() throws Exception {
        createTable();
        route("dynamodb:action/PutItem", role(leadingKeysStatement("other")), putItem("k1"));

        assertRefused();
    }

    @Test
    void putItemWhoseLeadingKeyThePolicyNamesIsPut() throws Exception {
        createTable();
        route("dynamodb:action/PutItem", role(leadingKeysStatement("k1")), putItem("k1"));

        assertSucceeded("ok");
    }

    /** The keys the request condition key table reads are carried too: a subscription's {@code sns:Protocol}. */
    @Test
    void subscribeIsCheckedWithItsProtocol() throws Exception {
        subscribeRoute(role(protocolStatement("sqs")));

        assertRefused();
    }

    @Test
    void subscribeWhoseProtocolThePolicyNamesSubscribes() throws Exception {
        subscribeRoute(role(protocolStatement("email")));

        assertSucceeded("SubscriptionArn");
    }

    /**
     * Each entry of a PutEvents is checked with its own source, as a direct PutEvents' entries are: a role allowed one
     * source is refused a call whose second entry is of another, and puts the events when every entry is of it.
     */
    @Test
    void putEventsWithAnEntryOfAnotherSourceIsRefused() throws Exception {
        route("events:action/PutEvents", role(sourceStatement("allowed.source")),
                putEvents("allowed.source", "other.source"));

        assertRefused();
    }

    @Test
    void putEventsWhoseEntriesAreAllOfTheAllowedSourceIsPut() throws Exception {
        route("events:action/PutEvents", role(sourceStatement("allowed.source")),
                putEvents("allowed.source", "allowed.source"));

        assertSucceeded("FailedEntryCount");
    }

    /**
     * A Query request is read from its form as the same request made directly is: a CreateTopic's numbered
     * {@code Tags.member.N} need {@code sns:TagResource}, and a role an entry of its {@code Attributes} map names
     * needs {@code iam:PassRole}.
     */
    @Test
    void aQueryCreateTopicsNumberedTagsNeedTheTaggingAction() throws Exception {
        createTopicRoute(role(statement("sns:CreateTopic", "*")), NUMBERED_TAGS);

        assertRefused();
    }

    @Test
    void aQueryCreateTopicsNumberedTagsWithTheTaggingActionAreCreated() throws Exception {
        createTopicRoute(role(statement("sns:CreateTopic", "*"), statement("sns:TagResource", "*")), NUMBERED_TAGS);

        assertSucceeded("TopicArn");
    }

    @Test
    void aQueryCreateTopicPassingARoleInItsAttributesNeedsPassRole() throws Exception {
        createTopicRoute(role(statement("sns:CreateTopic", "*")), feedbackRole());

        assertRefused();
    }

    @Test
    void aQueryCreateTopicPassingARoleWithPassRoleIsCreated() throws Exception {
        createTopicRoute(role(statement("sns:CreateTopic", "*"), statement("iam:PassRole", targetRoleArn())),
                feedbackRole());

        assertSucceeded("TopicArn");
    }

    /**
     * A create whose tags need either of two tagging actions needs one of them, as on a direct request: a
     * CreateLogGroup with tags needs {@code logs:TagResource} or {@code logs:TagLogGroup}.
     */
    @Test
    void aTaggedLogGroupNeedsATaggingAction() throws Exception {
        route("logs:action/CreateLogGroup", role(statement("logs:CreateLogGroup", "*")), createTaggedLogGroup());

        assertRefused();
    }

    @Test
    void aTaggedLogGroupWithTagLogGroupAloneIsCreated() throws Exception {
        route("logs:action/CreateLogGroup", role(statement("logs:CreateLogGroup", "*"),
                statement("logs:TagLogGroup", "*")), createTaggedLogGroup());

        assertSucceeded("ok");
    }

    @Test
    void aTaggedLogGroupWithTagResourceAloneIsCreated() throws Exception {
        route("logs:action/CreateLogGroup", role(statement("logs:CreateLogGroup", "*"),
                statement("logs:TagResource", "*")), createTaggedLogGroup());

        assertSucceeded("ok");
    }

    /**
     * An action the operation needs beside its own as its request sets a member is checked too, as on a direct
     * request: a CreateSecret naming {@code AddReplicaRegions} needs {@code secretsmanager:ReplicateSecretToRegions}.
     */
    @Test
    void createSecretReplicatingItNeedsReplicateSecretToRegions() throws Exception {
        route("secretsmanager:action/CreateSecret", role(statement("secretsmanager:CreateSecret", "*")),
                replicatedSecret());

        assertRefused();
    }

    @Test
    void createSecretReplicatingItWithReplicateSecretToRegionsIsCreated() throws Exception {
        route("secretsmanager:action/CreateSecret", role(statement("secretsmanager:CreateSecret", "*"),
                statement("secretsmanager:ReplicateSecretToRegions", "*")), replicatedSecret());

        assertSucceeded("ok");
    }

    /** That action is checked with the keys the request carries, as the operation's own is: the secret's name. */
    @Test
    void replicateSecretToRegionsIsCheckedWithTheNameTheRequestGives() throws Exception {
        route("secretsmanager:action/CreateSecret", role(statement("secretsmanager:CreateSecret", "*"),
                "{\"Effect\":\"Allow\",\"Action\":\"secretsmanager:ReplicateSecretToRegions\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringEquals\":{\"secretsmanager:Name\":\"" + name + "\"}}}"),
                replicatedSecret());

        assertSucceeded("ok");
    }

    /**
     * Each side of a ReEncrypt is checked with its own side's encryption context: a deny of
     * {@code kms:ReEncryptTo} for a restricted destination context refuses the call, and lets one with a public
     * destination context through.
     */
    @Test
    void reEncryptToARestrictedContextIsRefused() throws Exception {
        route("kms:action/ReEncrypt", role(statement("kms:ReEncrypt*", "*"), restrictedDestinationDenial()),
                reEncrypt("restricted"));

        assertRefused();
    }

    @Test
    void reEncryptToAPublicContextIsReEncrypted() throws Exception {
        route("kms:action/ReEncrypt", role(statement("kms:ReEncrypt*", "*"), restrictedDestinationDenial()),
                reEncrypt("public"));

        assertSucceeded("CiphertextBlob");
    }

    private void assertSucceeded(String expected) throws Exception {
        String reply = send();
        assertTrue(reply.startsWith(expected) || reply.contains(expected), reply);
    }

    private void assertRefused() throws Exception {
        assertEquals("Internal server error", MAPPER.readTree(send()).path("message").asString());
    }

    private String send() throws Exception {
        socket = WebSocketTestSupport.connectAndSend(baseUri, apiId, "dev", capture, "{\"action\":\"x\"}");
        String reply = capture.getNextMessage(10, TimeUnit.SECONDS);
        assertNotNull(reply, "no reply on the connection");
        return reply;
    }

    /** A two-way {@code $default} route publishing to the topic through query string mappings. */
    private void publishRoute(String credentialsArn) {
        route("sns:action/Publish", credentialsArn, Map.of(
                "integration.request.querystring.TopicArn", "'" + topicArn + "'",
                "integration.request.querystring.Message", "'hi'"), null, "$input.body");
    }

    /** A two-way {@code $default} route sending {@code request} as the action's JSON request. */
    private void route(String serviceAction, String credentialsArn, String request) {
        route(serviceAction, credentialsArn, Map.of(), request, "ok:$input.body");
    }

    private void route(String serviceAction, String credentialsArn, Map<String, String> requestParameters,
                       String requestTemplate, String responseTemplate) {
        WebSocketTestSupport.createAwsRoute(ACCOUNT, REGION, apiId, "$default",
                "arn:aws:apigateway:" + REGION + ":" + serviceAction, credentialsArn, requestParameters,
                requestTemplate, responseTemplate);
    }

    /** A two-way {@code $default} route creating the tagged topic as a Query request, with {@code parameters}. */
    private void createTopicRoute(String credentialsArn, Map<String, String> parameters) {
        Map<String, String> mapped = new LinkedHashMap<>();
        mapped.put("integration.request.querystring.Name", "'" + name + "-tagged'");
        parameters.forEach((parameter, value) -> mapped.put("integration.request.querystring." + parameter,
                "'" + value + "'"));
        route("sns:action/CreateTopic", credentialsArn, mapped, null, "$input.body");
    }

    /** A topic's attributes naming the role it delivers HTTP success feedback as. */
    private Map<String, String> feedbackRole() {
        return Map.of("Attributes.entry.1.key", "HTTPSuccessFeedbackRoleArn", "Attributes.entry.1.value",
                targetRoleArn());
    }

    /** A two-way {@code $default} route subscribing an email address to the topic. */
    private void subscribeRoute(String credentialsArn) {
        route("sns:action/Subscribe", credentialsArn, Map.of(
                "integration.request.querystring.TopicArn", "'" + topicArn + "'",
                "integration.request.querystring.Protocol", "'email'",
                "integration.request.querystring.Endpoint", "'someone@example.com'"), null, "$input.body");
    }

    /** {@code events:PutEvents} for events of {@code source} alone. */
    private static String sourceStatement(String source) {
        return "{\"Effect\":\"Allow\",\"Action\":\"events:PutEvents\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"events:source\":\"" + source + "\"}}}";
    }

    /** A PutEvents of two entries, of the sources given, to the default event bus. */
    private static String putEvents(String first, String second) {
        return "{\"Entries\":[" + event(first) + "," + event(second) + "]}";
    }

    private static String event(String source) {
        return "{\"Source\":\"" + source + "\",\"DetailType\":\"checked\",\"Detail\":\"{}\"}";
    }

    /** {@code sns:Subscribe} on the topic for a subscription of {@code protocol} alone. */
    private String protocolStatement(String protocol) {
        return "{\"Effect\":\"Allow\",\"Action\":\"sns:Subscribe\",\"Resource\":\"" + topicArn + "\","
                + "\"Condition\":{\"StringEquals\":{\"sns:Protocol\":\"" + protocol + "\"}}}";
    }

    private void allowPublishFrom(String sourceArn) {
        allowPublishWhen("\"ArnLike\":{\"aws:SourceArn\":\"" + sourceArn + "\"}");
    }

    /** A topic policy letting API Gateway publish under {@code conditions}, the members of its Condition block. */
    private void allowPublishWhen(String conditions) {
        String topicPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                "Action":"sns:Publish","Resource":"%s","Condition":{%s}}]}
                """.formatted(API_GATEWAY, topicArn, conditions);
        signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "SetTopicAttributes", "TopicArn", topicArn,
                        "AttributeName", "Policy", "AttributeValue", topicPolicy))
                .when().post("/")
                .then().statusCode(200);
    }

    private void tagTopic(String key, String value) {
        signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "TagResource", "ResourceArn", topicArn,
                        "Tags.member.1.Key", key, "Tags.member.1.Value", value))
                .when().post("/")
                .then().statusCode(200);
    }

    private void createRule() {
        json("events", "AWSEvents.PutRule", "{\"Name\":\"" + name + "\",\"ScheduleExpression\":\"rate(1 day)\"}");
    }

    private void createTable() {
        json("dynamodb", "DynamoDB_20120810.CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                 "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}]}""".formatted(name));
    }

    private String putTargets() {
        return "{\"Rule\":\"" + name + "\",\"Targets\":[{\"Id\":\"t\",\"Arn\":\"" + topicArn
                + "\",\"RoleArn\":\"" + targetRoleArn() + "\"}]}";
    }

    private String createTaggedLogGroup() {
        return "{\"logGroupName\":\"" + name + "\",\"tags\":{\"team\":\"ws\"}}";
    }

    private String createTaggedTopic() {
        return "{\"Name\":\"" + name + "-tagged\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"ws\"}]}";
    }

    private String putItem() {
        return putItem("$context.connectionId");
    }

    private String putItem(String key) {
        return "{\"TableName\":\"" + name + "\",\"Item\":{\"id\":{\"S\":\"" + key + "\"}}}";
    }

    /** A transaction putting the item {@code k1} into the table. */
    private String transactPut() {
        return "{\"TransactItems\":[{\"Put\":{\"TableName\":\"" + name + "\",\"Item\":{\"id\":{\"S\":\"k1\"}}}}]}";
    }

    private String tableArn() {
        return "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + name;
    }

    /** {@code dynamodb:PutItem} on the table for items whose partition key is {@code key} alone. */
    private String leadingKeysStatement(String key) {
        return "{\"Effect\":\"Allow\",\"Action\":\"dynamodb:PutItem\",\"Resource\":\"" + tableArn() + "\","
                + "\"Condition\":{\"ForAllValues:StringEquals\":{\"dynamodb:LeadingKeys\":[\"" + key + "\"]}}}";
    }

    /** A CreateSecret of a secret replicated to us-west-2. */
    private String replicatedSecret() {
        return "{\"Name\":\"" + name + "\",\"SecretString\":\"s\",\"AddReplicaRegions\":[{\"Region\":\"us-west-2\"}]}";
    }

    /**
     * A ReEncrypt of a ciphertext encrypted under a new key with the context {@code classification=public}, to another
     * new key with the context {@code classification=<destination>}.
     */
    private String reEncrypt(String destination) throws Exception {
        String source = createKey();
        String ciphertext = MAPPER.readTree(sendJson("kms", "TrentService.Encrypt", "{\"KeyId\":\"" + source
                + "\",\"Plaintext\":\"aGk=\",\"EncryptionContext\":{\"classification\":\"public\"}}").asString())
                .path("CiphertextBlob").asString();
        return "{\"CiphertextBlob\":\"" + ciphertext + "\",\"SourceEncryptionContext\":{\"classification\":\"public\"},"
                + "\"DestinationKeyId\":\"" + createKey() + "\","
                + "\"DestinationEncryptionContext\":{\"classification\":\"" + destination + "\"}}";
    }

    private String createKey() throws Exception {
        return MAPPER.readTree(sendJson("kms", "TrentService.CreateKey", "{}").asString())
                .path("KeyMetadata").path("KeyId").asString();
    }

    /** A deny of {@code kms:ReEncryptTo} where the destination's encryption context is restricted. */
    private static String restrictedDestinationDenial() {
        return "{\"Effect\":\"Deny\",\"Action\":\"kms:ReEncryptTo\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"kms:EncryptionContext:classification\":\"restricted\"}}}";
    }

    private String targetRoleArn() {
        return "arn:aws:iam::" + ACCOUNT + ":role/" + name + "-target";
    }

    private void json(String service, String target, String body) {
        sendJson(service, target, body).then().statusCode(200);
    }

    private static Response sendJson(String service, String target, String body) {
        String protocol = "dynamodb".equals(service) ? "application/x-amz-json-1.0" : "application/x-amz-json-1.1";
        return signed(service).contentType(protocol).header("X-Amz-Target", target)
                .body(body.getBytes(StandardCharsets.UTF_8))
                .when().post("/");
    }

    /** A role API Gateway may assume, allowed {@code statements}. */
    private String role(String... statements) {
        return createRole(API_GATEWAY, policy(statements));
    }

    /** Creates a role {@code service} may assume, with {@code policy} inline, deleted after the test. */
    private String createRole(String service, String policy) {
        return WebSocketTestSupport.createRole(cleanup, baseUri.getPort(), ACCOUNT, service, policy);
    }

    private static String statement(String action, String resource) {
        return EnforcementFixtures.statement("Allow", action, resource);
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static RequestSpecification signed(String service) {
        return WebSocketTestSupport.signed(ACCOUNT, REGION, service);
    }
}

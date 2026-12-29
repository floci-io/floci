package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3TestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.BillingMode;
import software.amazon.awssdk.services.dynamodb.model.ExportDescription;
import software.amazon.awssdk.services.dynamodb.model.ExportStatus;
import software.amazon.awssdk.services.dynamodb.model.KeyType;
import software.amazon.awssdk.services.dynamodb.model.SSEType;
import software.amazon.awssdk.services.dynamodb.model.ScalarAttributeType;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.ACCOUNT;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.REGION;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.allow;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.apiGateway;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.caller;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.executeAs;
import static io.floci.aws.services.apigateway.ApiGatewayLambdaFixtures.signed;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS_ROLE;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.serviceLinkedRoleArn;
import static io.floci.aws.testing.DynamoDbEnforcementFixtures.tableArn;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.allOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a REST API {@code AWS} integration with a service other than Lambda is checked as the
 * same request made directly. One with a role calls as that role, which API Gateway has to be able to assume: when
 * it cannot, the gateway answers 500 "Internal server error"; when the role may not make the call, the service's own
 * access denied answer comes back as the integration's response, and the integration responses map it by its status.
 * One without a role, and one passing through a caller that no signature authenticated, is decided by the target's
 * resource policy. One passing through a caller whose signature was verified is asked as that caller: the caller's
 * policies and the target's resource policy decide together, in whichever account the target is.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApiGatewayAwsServicePermissionIntegrationTest {

    private static final String API_GATEWAY = "apigateway.amazonaws.com";
    private static final String PASSTHROUGH = "arn:aws:iam::*:user/*";

    private final Deque<Runnable> cleanup = new ArrayDeque<>();

    @RegisterExtension
    final PartitionCleanup roleCleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private String name;
    private String topicArn;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTopic() {
        name = "rest-permission-" + UUID.randomUUID().toString().substring(0, 8);
        topicArn = signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "CreateTopic", "Name", name))
                .post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == 'TopicArn' }");
        cleanup.push(() -> signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "DeleteTopic", "TopicArn", topicArn)).post("/"));
    }

    @AfterEach
    void deleteWhatTheTestCreated() {
        while (!cleanup.isEmpty()) {
            cleanup.pop().run();
        }
    }

    @Test
    void roleAllowedToPublishToTheTopicPublishes() {
        String apiId = publishApi(role(allow("sns:Publish", topicArn)));

        execute(apiId).statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void roleAllowedToPublishToAnotherTopicGetsTheServicesAccessDenied() {
        String apiId = publishApi(role(allow("sns:Publish", topicArn + "-other")));

        execute(apiId).statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("is not authorized to perform: SNS:Publish"));
    }

    @Test
    void roleThatDoesNotTrustApiGatewayAnswersInternalServerError() {
        String apiId = publishApi(createRole("lambda.amazonaws.com", policy(allow("sns:Publish", topicArn))));

        execute(apiId).statusCode(500).body("message", equalTo("Internal server error"));
    }

    @Test
    void topicPolicyGrantingTheMethodLetsAnIntegrationWithoutARolePublish() {
        String apiId = publishApi(null);
        allowPublishFrom("arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/test/POST/send");

        execute(apiId).statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void anIntegrationWithoutARoleOrAGrantIsRefused() {
        String apiId = publishApi(null);

        execute(apiId).statusCode(403).body(containsString("sns:Publish"));
    }

    @Test
    void callerPassthroughOnAnUnsignedMethodIsDecidedByTheTopicPolicy() {
        String apiId = publishApi(PASSTHROUGH);

        execute(apiId).statusCode(403);

        allowPublishFrom("arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/test/POST/send");
        execute(apiId).statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void callerPassthroughOnASignedMethodPublishesWhenTheCallersPoliciesAllowIt() throws Exception {
        String apiId = publishApi(PASSTHROUGH, topicArn, "AWS_IAM");

        executeAs(apiId, "/send", caller(roleCleanup, allow("sns:Publish", topicArn)))
                .statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void callerPassthroughOnASignedMethodIsRefusedWhenTheCallersPoliciesDoNotAllowThePublish() throws Exception {
        String apiId = publishApi(PASSTHROUGH, topicArn, "AWS_IAM");

        executeAs(apiId, "/send",
                caller(roleCleanup, allow("sns:Publish", topicArn + "-other")))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("is not authorized to perform: SNS:Publish"));
    }

    /**
     * API Gateway makes the call, so the connection the client's request arrived on gives it no keys: a caller whose
     * policy allows the publish only over plain HTTP, which the client's request was sent over, is refused it.
     */
    @Test
    void callerPassthroughOnASignedMethodCarriesNoneOfTheClientsConnectionKeys() throws Exception {
        String apiId = publishApi(PASSTHROUGH, topicArn, "AWS_IAM");
        String overPlainHttp = "{\"Effect\":\"Allow\",\"Action\":\"sns:Publish\",\"Resource\":\"" + topicArn
                + "\",\"Condition\":" + EnforcementFixtures.condition("Bool", "aws:SecureTransport", "false") + "}";

        executeAs(apiId, "/send", caller(roleCleanup, overPlainHttp)).statusCode(403)
                .body("message", containsString("is not authorized to perform: SNS:Publish"));
    }

    /** The call is one a service makes for the principal, whose {@code aws:ViaAWSService} is true. */
    @Test
    void callerPassthroughOnASignedMethodIsACallThroughAnAwsService() throws Exception {
        String apiId = publishApi(PASSTHROUGH, topicArn, "AWS_IAM");
        String direct = "{\"Effect\":\"Deny\",\"Action\":\"sns:Publish\",\"Resource\":\"*\",\"Condition\":"
                + EnforcementFixtures.condition("Bool", "aws:ViaAWSService", "false") + "}";

        executeAs(apiId, "/send",
                caller(roleCleanup, allow("sns:Publish", topicArn), direct))
                .statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void callerPassthroughOnASignedMethodPublishesToAnotherAccountsTopicWhenBothSidesAllowIt() throws Exception {
        String otherTopic = otherAccountTopic();
        // The topic is checked as the ARN names it and as the API's account's topic of that name, so the caller's
        // policy covers the name in any account.
        String topicInAnyAccount = "arn:aws:sns:" + REGION + ":*:" + otherTopic.substring(otherTopic.lastIndexOf(':') + 1);
        SignedSession caller = caller(roleCleanup, allow("sns:Publish", topicInAnyAccount));
        allowPublishTo(otherTopic);
        String apiId = publishApi(PASSTHROUGH, otherTopic, "AWS_IAM");

        executeAs(apiId, "/send", caller).statusCode(200).body(containsString("MessageId"));
    }

    @Test
    void callerPassthroughOnASignedMethodIsRefusedAnotherAccountsTopicWhenOnlyTheTopicPolicyAllowsIt()
            throws Exception {
        String otherTopic = otherAccountTopic();
        SignedSession caller = caller(roleCleanup);
        allowPublishTo(otherTopic);
        String apiId = publishApi(PASSTHROUGH, otherTopic, "AWS_IAM");

        executeAs(apiId, "/send", caller).statusCode(403)
                .body("message", containsString("is not authorized to perform: SNS:Publish"));
    }

    @Test
    void callerPassthroughOnASignedMethodIsRefusedAnotherAccountsTopicWhenOnlyTheCallersPoliciesAllowIt()
            throws Exception {
        String otherTopic = otherAccountTopic();
        SignedSession caller = caller(roleCleanup, allow("sns:Publish", otherTopic));
        String apiId = publishApi(PASSTHROUGH, otherTopic, "AWS_IAM");

        executeAs(apiId, "/send", caller).statusCode(403)
                .body("message", containsString("is not authorized to perform: SNS:Publish"));
    }

    @Test
    void queryIntegrationRoleAllowedToSendToTheQueueSends() {
        String queue = createQueue();
        String apiId = sendMessageApi(queue, role(allow("sqs:SendMessage", queueArn(queue))));

        execute(apiId).statusCode(200).body(containsString("<SendMessageResponse"));
    }

    @Test
    void queryIntegrationRoleAllowedToSendToAnotherQueueGetsTheServicesAccessDenied() {
        String queue = createQueue();
        String apiId = sendMessageApi(queue, role(allow("sqs:SendMessage", queueArn(queue) + "-other")));

        execute(apiId).statusCode(403).body(containsString("<Code>AccessDenied</Code>"))
                .body(containsString("is not authorized to perform: sqs:sendmessage"));
    }

    /**
     * A Query request is read from its form as the same request made directly is: a CreateTopic's numbered
     * {@code Tags.member.N} need {@code sns:TagResource}.
     */
    @Test
    void queryIntegrationCreatingATaggedTopicNeedsTheTaggingAction() {
        String apiId = createTaggedTopicApi(role(allow("sns:CreateTopic", "*")));

        execute(apiId).statusCode(403).body(containsString("<Code>AuthorizationError</Code>"))
                .body(containsString("SNS:TagResource"));
    }

    @Test
    void queryIntegrationCreatingATaggedTopicWithTheTaggingActionCreatesIt() {
        String apiId = createTaggedTopicApi(role(allow("sns:CreateTopic", "*"),
                allow("sns:TagResource", "*")));

        execute(apiId).statusCode(200).body(containsString("<CreateTopicResponse"));
    }

    /** An API whose {@code POST /send} creates a tagged topic through a {@code path/} URI's query request. */
    /**
     * A role's call to DynamoDB also needs what the same request made directly has DynamoDB ask of KMS as the role: a
     * read of a table under a customer managed key needs {@code kms:Decrypt} on the key, asked through DynamoDB.
     */
    @Test
    void roleReadingATableUnderACustomerManagedKeyNeedsDecryptOnTheKey() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = table(key);
        String read = allow("dynamodb:GetItem", tableArn(table));

        execute(dynamoDbApi("GetItem", getItem(table), role(read))).statusCode(403)
                .body(containsString("is not authorized to perform: kms:Decrypt on resource: " + key));
        execute(dynamoDbApi("GetItem", getItem(table),
                role(read, DynamoDbEnforcementFixtures.throughDynamoDb(key, "kms:Decrypt")))).statusCode(200);
    }

    /**
     * On a caller-passthrough integration the call is the signer's, so what DynamoDB asks of KMS as the caller on a
     * table's customer managed key is asked of the signer: a read needs the signer's {@code kms:Decrypt} on the key,
     * asked through DynamoDB, as the same read made directly does.
     */
    @Test
    void callerPassthroughReadingATableUnderACustomerManagedKeyNeedsTheCallersDecryptOnTheKey() throws Exception {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = table(key);
        String read = allow("dynamodb:GetItem", tableArn(table));
        String apiId = dynamoDbApi("GetItem", getItem(table), PASSTHROUGH, "AWS_IAM");

        executeAs(apiId, "/send", caller(roleCleanup, read)).statusCode(403)
                .body(allOf(containsString("is not authorized to perform: kms:Decrypt on resource: "),
                        containsString(key)));
        executeAs(apiId, "/send", caller(roleCleanup, read,
                DynamoDbEnforcementFixtures.throughDynamoDb(key, "kms:Decrypt"))).statusCode(200);
    }

    /** A key KMS no longer acts on refuses a caller-passthrough read of its table whatever the signer may do. */
    @Test
    void callerPassthroughReadingATableUnderADisabledKeyIsRefusedWhateverTheCallerMayDo() throws Exception {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = table(key);
        String apiId = dynamoDbApi("GetItem", getItem(table), PASSTHROUGH, "AWS_IAM");
        SignedSession caller = caller(roleCleanup, allow("dynamodb:GetItem", tableArn(table)),
                allow("kms:*", "*"));
        executeAs(apiId, "/send", caller).statusCode(200);

        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            kms.disableKey(r -> r.keyId(key));
        }
        executeAs(apiId, "/send", caller).statusCode(403).body(containsString("kms:Decrypt"));
    }

    /**
     * An integration without credentials has each target's resource policy decide its call, so the key's policy
     * decides what DynamoDB asks of KMS on the table's customer managed key, as the table's policy decides the read.
     */
    @Test
    void anIntegrationWithoutCredentialsReadingATableUnderACustomerManagedKeyIsDecidedByTheKeysPolicy() {
        String key = DynamoDbEnforcementFixtures.customerManagedKey(baseUri);
        String table = table(key);
        String apiId = dynamoDbApi("GetItem", getItem(table), null);
        String source = "arn:aws:execute-api:" + REGION + ":" + ACCOUNT + ":" + apiId + "/test/POST/send";
        try (DynamoDbClient admin = DynamoDbEnforcementFixtures.admin(baseUri)) {
            admin.putResourcePolicy(r -> r.resourceArn(tableArn(table))
                    .policy(policy(fromApiGateway("dynamodb:GetItem", tableArn(table), source))));
        }

        execute(apiId).statusCode(403).body(containsString("no resource policy allows kms:Decrypt on " + key));

        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            kms.putKeyPolicy(r -> r.keyId(key).policyName("default").policy(policy(
                    "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT
                            + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}",
                    fromApiGateway("kms:Decrypt", "*", source))));
        }
        execute(apiId).statusCode(200);
    }

    /**
     * A role's call that has DynamoDB create a service-linked role the account has none of yet needs the role's
     * {@code iam:CreateServiceLinkedRole} on it, as the same request made directly does, and has DynamoDB create it
     * once the call succeeds.
     */
    @Test
    void roleEnablingContributorInsightsNeedsTheServiceLinkedRoleDynamoDbCreates() {
        withoutContributorInsightsRole();
        String table = table(null);
        String update = allow("dynamodb:UpdateContributorInsights", tableArn(table));
        String enable = "{\"TableName\":\"" + table + "\",\"ContributorInsightsAction\":\"ENABLE\"}";

        execute(dynamoDbApi("UpdateContributorInsights", enable, role(update))).statusCode(403)
                .body(containsString("is not authorized to perform: iam:CreateServiceLinkedRole on resource: "
                        + serviceLinkedRoleArn(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE)));
        assertEquals(404, DynamoDbEnforcementFixtures.roleStatus(baseUri, CONTRIBUTOR_INSIGHTS_ROLE));

        execute(dynamoDbApi("UpdateContributorInsights", enable, role(update,
                DynamoDbEnforcementFixtures.createsServiceLinkedRole(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE))))
                .statusCode(200);
        assertEquals(200, DynamoDbEnforcementFixtures.roleStatus(baseUri, CONTRIBUTOR_INSIGHTS_ROLE));
    }

    /**
     * On a caller-passthrough integration the call is the signer's, so the service-linked role DynamoDB creates needs
     * the signer's {@code iam:CreateServiceLinkedRole}, as the same request made directly does, and a refused call
     * leaves the account without it.
     */
    @Test
    void callerPassthroughEnablingContributorInsightsNeedsTheCallersCreateServiceLinkedRole() throws Exception {
        withoutContributorInsightsRole();
        String table = table(null);
        String update = allow("dynamodb:UpdateContributorInsights", tableArn(table));
        String apiId = dynamoDbApi("UpdateContributorInsights",
                "{\"TableName\":\"" + table + "\",\"ContributorInsightsAction\":\"ENABLE\"}", PASSTHROUGH, "AWS_IAM");

        executeAs(apiId, "/send", caller(roleCleanup, update)).statusCode(403)
                .body(allOf(containsString("is not authorized to perform: iam:CreateServiceLinkedRole on resource: "),
                        containsString(serviceLinkedRoleArn(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE))));
        assertEquals(404, DynamoDbEnforcementFixtures.roleStatus(baseUri, CONTRIBUTOR_INSIGHTS_ROLE));

        executeAs(apiId, "/send", caller(roleCleanup, update,
                DynamoDbEnforcementFixtures.createsServiceLinkedRole(CONTRIBUTOR_INSIGHTS, CONTRIBUTOR_INSIGHTS_ROLE)))
                .statusCode(200);
        assertEquals(200, DynamoDbEnforcementFixtures.roleStatus(baseUri, CONTRIBUTOR_INSIGHTS_ROLE));
    }

    /**
     * An export an integration's role starts writes its files as that role, as an export started directly writes them
     * as its caller: a role refused the writes of its bucket has the export fail, naming the role, and one allowed them
     * has it complete.
     */
    @Test
    void anExportAnIntegrationsRoleStartsWritesItsFilesAsTheRole() {
        String table = exportableTable();
        String export = allow("dynamodb:ExportTableToPointInTime", tableArn(table));
        String refusedRole = role(export);

        ExportDescription refused = exportAs(table, refusedRole);

        assertEquals(ExportStatus.FAILED, refused.exportStatus());
        assertEquals("S3AccessDenied", refused.failureCode());
        assertTrue(refused.failureMessage().startsWith("User: arn:aws:sts::" + ACCOUNT + ":assumed-role/"
                + refusedRole.substring(refusedRole.lastIndexOf('/') + 1) + " is not authorized to perform: s3:"),
                refused.failureMessage());

        String objects = "arn:aws:s3:::" + table + "-output/*";
        ExportDescription done = exportAs(table, role(export, allow("s3:AbortMultipartUpload", objects),
                allow("s3:PutObject", objects), allow("s3:PutObjectAcl", objects)));

        assertEquals(ExportStatus.COMPLETED, done.exportStatus(), done.failureMessage());
    }

    /** Removes the Contributor Insights service-linked role, now and once the test ends, so no test finds it made. */
    private void withoutContributorInsightsRole() {
        DynamoDbEnforcementFixtures.removeServiceLinkedRole(baseUri, CONTRIBUTOR_INSIGHTS_ROLE);
        cleanup.push(() -> DynamoDbEnforcementFixtures.removeServiceLinkedRole(baseUri, CONTRIBUTOR_INSIGHTS_ROLE));
    }

    /** A table keyed on {@code pk}, under the customer managed key {@code key}, or DynamoDB's own where it is null. */
    private String table(String key) {
        String table = EnforcementFixtures.uniqueName("rest-table");
        try (DynamoDbClient admin = DynamoDbEnforcementFixtures.admin(baseUri)) {
            admin.createTable(r -> {
                r.tableName(table).billingMode(BillingMode.PAY_PER_REQUEST)
                        .attributeDefinitions(a -> a.attributeName("pk").attributeType(ScalarAttributeType.S))
                        .keySchema(k -> k.attributeName("pk").keyType(KeyType.HASH));
                if (key != null) {
                    r.sseSpecification(sse -> sse.enabled(true).sseType(SSEType.KMS).kmsMasterKeyId(key));
                }
            });
        }
        cleanup.push(() -> {
            try (DynamoDbClient admin = DynamoDbEnforcementFixtures.admin(baseUri)) {
                admin.deleteTable(r -> r.tableName(table));
            }
        });
        return table;
    }

    /** DynamoDB's GetItem of the item {@code pk} {@code a} of {@code table}. */
    private static String getItem(String table) {
        return "{\"TableName\":\"" + table + "\",\"Key\":{\"pk\":{\"S\":\"a\"}}}";
    }

    /** A resource policy statement letting API Gateway make {@code action} on {@code resource} for {@code source}. */
    private static String fromApiGateway(String action, String resource, String source) {
        return """
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":"%s","Resource":"%s",
                "Condition":{"ArnLike":{"aws:SourceArn":"%s"}}}""".formatted(API_GATEWAY, action, resource, source);
    }

    /** A table holding one item, with point-in-time recovery on, and a bucket named after it to export it to. */
    private String exportableTable() {
        String table = table(null);
        try (DynamoDbClient admin = DynamoDbEnforcementFixtures.admin(baseUri)) {
            admin.updateContinuousBackups(r -> r.tableName(table)
                    .pointInTimeRecoverySpecification(p -> p.pointInTimeRecoveryEnabled(true)));
            admin.putItem(r -> r.tableName(table).item(Map.of("pk", AttributeValue.fromS("a"))));
        }
        try (S3Client s3 = adminS3()) {
            s3.createBucket(r -> r.bucket(table + "-output"));
        }
        cleanup.push(() -> {
            try (S3Client s3 = adminS3()) {
                S3TestClients.deleteBucket(s3, table + "-output");
            }
        });
        return table;
    }

    /** Exports {@code table} to its bucket through an integration with {@code role}, and waits for it to end. */
    private ExportDescription exportAs(String table, String role) {
        String request = "{\"TableArn\":\"" + tableArn(table) + "\",\"S3Bucket\":\"" + table
                + "-output\",\"S3Prefix\":\"out\"}";
        String arn = execute(dynamoDbApi("ExportTableToPointInTime", request, role)).statusCode(200)
                .extract().path("ExportDescription.ExportArn");
        try (DynamoDbClient admin = DynamoDbEnforcementFixtures.admin(baseUri)) {
            return await().alias("DescribeExport for " + arn).pollDelay(Duration.ZERO).atMost(Duration.ofSeconds(10))
                    .until(() -> admin.describeExport(r -> r.exportArn(arn)).exportDescription(),
                            done -> done.exportStatus() != ExportStatus.IN_PROGRESS);
        }
    }

    /** An S3 client signing as the account's root, which no policy refuses. */
    private S3Client adminS3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    /** An API whose {@code POST /send} makes DynamoDB's {@code operation} with {@code request}. */
    private String dynamoDbApi(String operation, String request, String credentials) {
        return dynamoDbApi(operation, request, credentials, "NONE");
    }

    /** As above, on a method of {@code authorizationType}. */
    private String dynamoDbApi(String operation, String request, String credentials, String authorizationType) {
        Map<String, Object> integration = new LinkedHashMap<>();
        integration.put("uri", "arn:aws:apigateway:" + REGION + ":dynamodb:action/" + operation);
        integration.put("requestTemplates", Map.of("application/json", request));
        return awsApi(integration, credentials, authorizationType);
    }

    private String createTaggedTopicApi(String credentials) {
        cleanup.push(() -> signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "DeleteTopic", "TopicArn", topicArn + "-tagged")).post("/"));
        Map<String, Object> integration = new LinkedHashMap<>();
        integration.put("uri", "arn:aws:apigateway:" + REGION + ":sns:path//");
        integration.put("requestParameters", Map.of(
                "integration.request.header.Content-Type", "'application/x-www-form-urlencoded'"));
        integration.put("requestTemplates", Map.of("application/json", "Action=CreateTopic&Name=" + name
                + "-tagged&Tags.member.1.Key=team&Tags.member.1.Value=rest"));
        return awsApi(integration, credentials);
    }

    /** An API whose {@code POST /send} publishes to the topic through SNS's JSON request. */
    private String publishApi(String credentials) {
        return publishApi(credentials, topicArn, "NONE");
    }

    /** As above, to {@code topic}, on a method of {@code authorizationType}. */
    private String publishApi(String credentials, String topic, String authorizationType) {
        Map<String, Object> integration = new LinkedHashMap<>();
        integration.put("uri", "arn:aws:apigateway:" + REGION + ":sns:action/Publish");
        integration.put("requestTemplates", Map.of("application/json",
                "{\"TopicArn\":\"" + topic + "\",\"Message\":\"hi\"}"));
        return awsApi(integration, credentials, authorizationType);
    }

    /** An API whose {@code POST /send} sends to {@code queue} through a {@code path/} URI's query request. */
    private String sendMessageApi(String queue, String credentials) {
        Map<String, Object> integration = new LinkedHashMap<>();
        integration.put("uri", "arn:aws:apigateway:" + REGION + ":sqs:path/" + ACCOUNT + "/" + queue);
        integration.put("requestParameters", Map.of(
                "integration.request.header.Content-Type", "'application/x-www-form-urlencoded'"));
        integration.put("requestTemplates", Map.of("application/json", "Action=SendMessage&MessageBody=hi"));
        return awsApi(integration, credentials);
    }

    /**
     * An API whose {@code POST /send} makes {@code integration}'s call, answering a 4xx from the service with 403 and
     * anything else with 200, each passing the service's answer through.
     */
    private String awsApi(Map<String, Object> integration, String credentials) {
        return awsApi(integration, credentials, "NONE");
    }

    /** As above, on a method of {@code authorizationType}. */
    private String awsApi(Map<String, Object> integration, String credentials, String authorizationType) {
        String apiId = apiGateway().body(Map.of("name", name)).post("/restapis")
                .then().statusCode(201).extract().path("id");
        cleanup.push(() -> apiGateway().delete("/restapis/" + apiId).then().statusCode(202));
        String rootId = apiGateway().get("/restapis/" + apiId + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resourceId = apiGateway().body(Map.of("pathPart", "send"))
                .post("/restapis/" + apiId + "/resources/" + rootId)
                .then().statusCode(201).extract().path("id");
        String methodPath = "/restapis/" + apiId + "/resources/" + resourceId + "/methods/POST";
        apiGateway().body(Map.of("authorizationType", authorizationType)).put(methodPath).then().statusCode(201);

        Map<String, Object> request = new LinkedHashMap<>(integration);
        request.put("type", "AWS");
        request.put("httpMethod", "POST");
        if (credentials != null) {
            request.put("credentials", credentials);
        }
        apiGateway().body(request).put(methodPath + "/integration").then().statusCode(201);
        integrationResponse(methodPath, 200, "");
        integrationResponse(methodPath, 403, "4\\d{2}");

        String deploymentId = apiGateway().body("{}").post("/restapis/" + apiId + "/deployments")
                .then().statusCode(201).extract().path("id");
        apiGateway().body(Map.of("stageName", "test", "deploymentId", deploymentId))
                .post("/restapis/" + apiId + "/stages").then().statusCode(201);
        return apiId;
    }

    private static void integrationResponse(String methodPath, int status, String pattern) {
        apiGateway().body(Map.of()).put(methodPath + "/responses/" + status).then().statusCode(201);
        apiGateway().body(Map.of("selectionPattern", pattern))
                .put(methodPath + "/integration/responses/" + status).then().statusCode(201);
    }

    private static ValidatableResponse execute(String apiId) {
        return given().contentType("application/json").body("{}")
                .when().post("/execute-api/" + apiId + "/test/send").then();
    }

    /** A POST of {@code /send} signed for real by {@code caller}'s role session, which is what its token carries. */
    private String createQueue() {
        String queue = name + "-queue";
        String queueUrl = signed("sqs").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "CreateQueue", "QueueName", queue))
                .post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("**.find { it.name() == 'QueueUrl' }");
        cleanup.push(() -> signed("sqs").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "DeleteQueue", "QueueUrl", queueUrl)).post("/"));
        return queue;
    }

    private static String queueArn(String queue) {
        return "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + queue;
    }

    /** A topic policy letting API Gateway publish for {@code sourceArn}. */
    private void allowPublishFrom(String sourceArn) {
        String topicPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                "Action":"sns:Publish","Resource":"%s","Condition":{"ArnLike":{"aws:SourceArn":"%s"}}}]}
                """.formatted(API_GATEWAY, topicArn, sourceArn);
        signed("sns").contentType("application/x-www-form-urlencoded")
                .formParams(Map.of("Action", "SetTopicAttributes", "TopicArn", topicArn,
                        "AttributeName", "Policy", "AttributeValue", topicPolicy))
                .post("/")
                .then().statusCode(200);
    }

    /** A topic of another account, with the policy a new topic has. */
    private String otherAccountTopic() {
        return EnforcementFixtures.createTopic(roleCleanup, RestAssured.port,
                EnforcementFixtures.auth("000000000002", "sns"), name + "-foreign");
    }

    /** A policy on {@code topic}, of its own account, letting the root of the caller's account publish. */
    private void allowPublishTo(String topic) {
        EnforcementFixtures.setTopicPolicy(RestAssured.port, EnforcementFixtures.auth("000000000002", "sns"), topic,
                EnforcementFixtures.policyOf("""
                        {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sns:Publish",
                        "Resource":"%s"}""".formatted(ACCOUNT, topic)));
    }

    /** A role API Gateway may assume, allowed {@code statements}. */
    private String role(String... statements) {
        return createRole(API_GATEWAY, policy(statements));
    }

    /** Creates a role {@code service} may assume, with {@code policy} inline, deleted after the test. */
    private String createRole(String service, String policy) {
        return EnforcementFixtures.createRole(roleCleanup, RestAssured.port, ACCOUNT, "/",
                "integration-" + UUID.randomUUID().toString().substring(0, 8),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\""
                        + service + "\"},\"Action\":\"sts:AssumeRole\"}]}", policy);
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }
}

package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * Operations AWS authorizes as an action of another name are checked as that action, on the Query,
 * JSON and REST paths alike: a batch call needs the single-item permission AWS documents, Bedrock's
 * Converse the InvokeModel permission, and a policy naming the operation, which is no IAM action,
 * grants nothing. Bedrock's inference is checked on the model, the project and the guardrail the
 * request names, as its API reference says.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamAuthorizedActionEnforcementIntegrationTest {

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String ACCOUNT_ID = "000000000000";

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aBatchSendIsGrantedBySendMessageOverQuery() {
        String queueUrl = createQueue();
        String accessKeyId = userAllowed("sqs:SendMessage");

        sqsQuery(accessKeyId, "SendMessageBatch", Map.of("QueueUrl", queueUrl,
                "SendMessageBatchRequestEntry.1.Id", "one",
                "SendMessageBatchRequestEntry.1.MessageBody", "hello"))
                .statusCode(200);
    }

    @Test
    void aBatchSendIsGrantedBySendMessageOverJson() {
        String queueUrl = createQueue();
        String accessKeyId = userAllowed("sqs:SendMessage");

        given()
                .header("Authorization", auth(accessKeyId, "sqs"))
                .header("X-Amz-Target", "AmazonSQS.SendMessageBatch")
                .contentType("application/x-amz-json-1.0")
                .body("""
                        {"QueueUrl": "%s", "Entries": [{"Id": "one", "MessageBody": "hello"}]}
                        """.formatted(queueUrl))
        .when()
                .post("/")
        .then()
                .statusCode(200);
    }

    @Test
    void aPolicyNamingTheBatchOperationGrantsNothing() {
        String queueUrl = createQueue();
        String accessKeyId = userAllowed("sqs:SendMessageBatch");

        sqsQuery(accessKeyId, "SendMessageBatch", Map.of("QueueUrl", queueUrl,
                "SendMessageBatchRequestEntry.1.Id", "one",
                "SendMessageBatchRequestEntry.1.MessageBody", "hello"))
                .statusCode(403)
                .body(containsString("sqs:SendMessage"));
    }

    @Test
    void aBatchPublishIsGrantedByPublish() {
        String topicArn = createTopic();
        String accessKeyId = userAllowed("sns:Publish");

        snsQuery(accessKeyId, "PublishBatch", publishBatch(topicArn))
                .statusCode(200)
                .body("PublishBatchResponse.PublishBatchResult.Successful.member.Id", equalTo("one"));
    }

    /** SNS refuses with its own {@code AuthorizationError}, the 403 every SNS operation lists. */
    @Test
    void aPolicyNamingTheBatchPublishGrantsNothingAndSnsRefusesWithAuthorizationError() {
        String topicArn = createTopic();
        String accessKeyId = userAllowed("sns:PublishBatch");

        snsQuery(accessKeyId, "PublishBatch", publishBatch(topicArn))
                .statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AuthorizationError"))
                .body("ErrorResponse.Error.Type", equalTo("Sender"))
                .body(containsString("sns:Publish"));
    }

    @Test
    void aTransactGetIsCheckedItemByItemAgainstEachLeadingKey() {
        // AWS checks TransactGetItems as dynamodb:GetItem, and Floci checks each Get that way with
        // the item's own leading key. Authorized as one GetItem instead, the call would carry no
        // dynamodb:LeadingKeys, and a ForAllValues condition would grant every key.
        String table = createTable();
        for (String id : List.of("mine", "theirs")) {
            dynamoDb(ACCOUNT_ID, "PutItem", """
                    {"TableName": "%s", "Item": {"id": {"S": "%s"}}}
                    """.formatted(table, id))
                    .statusCode(200);
        }
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"*",
                   "Condition":{"ForAllValues:StringEquals":{"dynamodb:LeadingKeys":["mine"]}}}
                ]}""");

        dynamoDb(accessKeyId, "TransactGetItems", transactGet(table, "mine"))
                .statusCode(200)
                .body("Responses[0].Item.id.S", equalTo("mine"));
        dynamoDb(accessKeyId, "TransactGetItems", transactGet(table, "theirs"))
                // DynamoDB answers a denial with 400 and its AccessDeniedException, as AWS does.
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("dynamodb:GetItem"));
    }

    @Test
    void aBudgetIsChangedUnderModifyBudgetAndReadUnderViewBudget() {
        String budget = "authorized-" + UUID.randomUUID().toString().substring(0, 8);
        String create = """
                {"AccountId": "%s", "Budget": {"BudgetName": "%s", "BudgetType": "COST", "TimeUnit": "MONTHLY",
                 "BudgetLimit": {"Amount": "100", "Unit": "USD"}}}
                """.formatted(ACCOUNT_ID, budget);
        String named = """
                {"AccountId": "%s", "BudgetName": "%s"}
                """.formatted(ACCOUNT_ID, budget);

        // CreateBudget is no IAM action, so a policy naming it grants nothing.
        budgets(userAllowed("budgets:CreateBudget"), "CreateBudget", create)
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("budgets:ModifyBudget"));
        budgets(userAllowed("budgets:ModifyBudget"), "CreateBudget", create).statusCode(200);
        cleanup.register(() -> budgets(ACCOUNT_ID, "DeleteBudget", named).statusCode(200));

        String reader = userAllowed("budgets:ViewBudget");
        budgets(reader, "DescribeBudget", named)
                .statusCode(200)
                .body("Budget.BudgetName", equalTo(budget));
        budgets(reader, "DeleteBudget", named)
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("budgets:ModifyBudget"));
    }

    @Test
    void converseIsGrantedByInvokeModelAndConverseStreamByInvokeModelWithResponseStream() {
        String invoker = userAllowed("bedrock:InvokeModel");
        converse(invoker, "converse").statusCode(200);
        // ConverseStream is checked as the streaming action, which InvokeModel does not grant.
        converse(invoker, "converse-stream")
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("bedrock:InvokeModelWithResponseStream"));

        String streamer = userAllowed("bedrock:InvokeModelWithResponseStream");
        converse(streamer, "converse-stream").statusCode(200);
        converse(streamer, "converse")
                .statusCode(403)
                .body(containsString("bedrock:InvokeModel"));
    }

    @Test
    void aPolicyNamingConverseGrantsNothing() {
        // The Service Reference publishes no bedrock:Converse or bedrock:ConverseStream action.
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:Converse","bedrock:ConverseStream"],"Resource":"*"}
                ]}""");

        converse(accessKeyId, "converse")
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("bedrock:InvokeModel"));
        converse(accessKeyId, "converse-stream")
                .statusCode(403)
                .body(containsString("bedrock:InvokeModelWithResponseStream"));
    }

    @Test
    void converseNamingNoProjectIsCheckedOnNoProjectAndOneNamingAProjectOnIt() {
        // The user guide: "The Converse, Invoke, and Chat Completions APIs don't require a project resource", so a
        // deny on the default project refuses only a request naming it.
        String accessKeyId = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"*"},
                  {"Effect":"Deny","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"arn:aws:bedrock:*:%s:project/default"}
                ]}""".formatted(ACCOUNT_ID));

        converse(accessKeyId, "converse").statusCode(200);
        converse(accessKeyId, "converse-stream").statusCode(200);
        converseInProject(accessKeyId, "default")
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("project/default"));
        converseInProject(accessKeyId, "proj_other").statusCode(200);
    }

    @Test
    void aPromptAModelInvocationNamesIsCheckedForRenderingIt() {
        // The user guide: "bedrock:RenderPrompt – Required to invoke a prompt from Prompt management", for "model
        // invocation (InvokeModel(WithResponseStream) and Converse(Stream))", whose modelId takes "the ARN of the
        // prompt version".
        String version = URLEncoder.encode("arn:aws:bedrock:us-east-1:%s:prompt/PROMPT12345:1".formatted(ACCOUNT_ID),
                StandardCharsets.UTF_8);
        String denied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream",
                   "bedrock:RenderPrompt"],"Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:RenderPrompt","Resource":"arn:aws:bedrock:*:%s:prompt/*"}
                ]}""".formatted(ACCOUNT_ID));
        converseOn(denied, version)
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("bedrock:RenderPrompt"));
        converse(denied, version, "converse-stream", "")
                .statusCode(403)
                .body(containsString("bedrock:RenderPrompt"));
        invokeModel(denied, version, Map.of())
                .statusCode(403)
                .body(containsString("bedrock:RenderPrompt"));
        invoke(denied, version, "invoke-with-response-stream", Map.of())
                .statusCode(403)
                .body(containsString("bedrock:RenderPrompt"));
        // A model is no prompt to render.
        converseOn(denied, "amazon.nova-micro-v1:0").statusCode(200);
        converse(denied, "amazon.nova-micro-v1:0", "converse-stream", "").statusCode(200);

        String allowed = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream",
                   "bedrock:RenderPrompt"],"Resource":"*"}
                ]}""");
        converseOn(allowed, version).statusCode(200);
        converse(allowed, version, "converse-stream", "").statusCode(200);
    }

    @Test
    void invokeModelIsCheckedOnTheModelItsModelIdNamesAndTheProjectItsHeaderNames() {
        // InvokeModel's API reference: "This operation requires permission for the bedrock:InvokeModel action on both
        // the inference target and the project", and the user guide: the Invoke API doesn't require a project
        // resource, so a request naming none is checked on its model alone.
        String defaultDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"arn:aws:bedrock:*:%s:project/default"}
                ]}""".formatted(ACCOUNT_ID));
        invokeModel(defaultDenied, "amazon.nova-micro-v1:0", Map.of()).statusCode(200);
        invokeModel(defaultDenied, "amazon.nova-micro-v1:0", Map.of("X-Amzn-Bedrock-ProjectIdentifier", "default"))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("project/default"));
        invokeModel(defaultDenied, "amazon.nova-micro-v1:0", Map.of("X-Amzn-Bedrock-ProjectIdentifier", "proj_other"))
                .statusCode(200);

        String modelDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:*::foundation-model/amazon.nova-micro-v1:0"}
                ]}""");
        invokeModel(modelDenied, "amazon.nova-micro-v1:0", Map.of())
                .statusCode(403)
                .body(containsString("foundation-model/amazon.nova-micro-v1:0"));
        invokeModel(modelDenied, "amazon.nova-lite-v1:0", Map.of()).statusCode(200);

        // A grant of the model alone covers it, the account's marketplace endpoint and default project aside.
        String scoped = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:*::foundation-model/amazon.nova-micro-v1:0"}
                ]}""");
        invokeModel(scoped, "amazon.nova-micro-v1:0", Map.of()).statusCode(200);
        invokeModel(scoped, "amazon.nova-lite-v1:0", Map.of()).statusCode(403);
    }

    @Test
    void aGuardrailIsCheckedAsItsArnFollowedByANumericVersionOrAloneForItsDraft() {
        // The Bedrock user guide's examples check a guardrail's numeric version 1 as its ARN followed by ":1" and its
        // DRAFT version as its ARN alone, on InvokeModel's headers and Converse's guardrailConfig alike.
        String guardrail = "arn:aws:bedrock:us-east-1:%s:guardrail/gr1".formatted(ACCOUNT_ID);
        String draftOnly = guardedBy("StringEquals", guardrail);
        invokeModel(draftOnly, guardrail, "DRAFT").statusCode(200);
        invokeModel(draftOnly, guardrail, "1")
                .statusCode(403)
                .body(containsString("bedrock:InvokeModel"));
        converse(draftOnly, "converse", guardrailConfig(guardrail, "DRAFT")).statusCode(200);
        converse(draftOnly, "converse", guardrailConfig(guardrail, "1")).statusCode(403);
        // A request applying no guardrail carries no key, which StringEquals never matches.
        converse(draftOnly, "converse").statusCode(403);

        String versionOne = guardedBy("StringEquals", guardrail + ":1");
        invokeModel(versionOne, guardrail, "1").statusCode(200);
        invokeModel(versionOne, guardrail, "DRAFT").statusCode(403);
        converse(versionOne, "converse", guardrailConfig(guardrail, "1")).statusCode(200);
        converse(versionOne, "converse", guardrailConfig(guardrail, "2")).statusCode(403);
        converse(versionOne, "converse-stream", guardrailConfig(guardrail, "1")).statusCode(200);

        String anyNumeric = guardedBy("ArnLike", guardrail + ":*");
        converse(anyNumeric, "converse", guardrailConfig(guardrail, "7")).statusCode(200);
        converse(anyNumeric, "converse", guardrailConfig(guardrail, "DRAFT")).statusCode(403);
    }

    @Test
    void aGuardrailNamedByItsIdIsCheckedAsTheArnOfTheCallersGuardrailOfThatId() {
        // The key holds "the GuardrailArn", so a request naming the guardrail by its ID alone is checked with the ARN
        // of the caller's guardrail of that ID in the request's Region, followed by the version as by its ARN.
        String guardrail = "arn:aws:bedrock:us-east-1:%s:guardrail/gr1".formatted(ACCOUNT_ID);
        String draftOnly = guardedBy("StringEquals", guardrail);
        invokeModel(draftOnly, "gr1", "DRAFT").statusCode(200);
        invokeModel(draftOnly, "gr2", "DRAFT").statusCode(403);
        converse(draftOnly, "converse", guardrailConfig("gr1", "DRAFT")).statusCode(200);
        converse(draftOnly, "converse", guardrailConfig("gr1", "1")).statusCode(403);

        String versionOne = guardedBy("ArnEquals", guardrail + ":1");
        invokeModel(versionOne, "gr1", "1").statusCode(200);
        converse(versionOne, "converse-stream", guardrailConfig("gr1", "1")).statusCode(200);
        converse(versionOne, "converse", guardrailConfig("gr2", "1")).statusCode(403);
    }

    @Test
    void aModelInvocationApplyingAGuardrailIsCheckedForApplyingItOnThatGuardrail() {
        // The user guide's prerequisites: "bedrock:ApplyGuardrail – Required to apply a guardrail during model
        // invocation", on the guardrail the request names by its ARN or ID, as bedrock:GuardrailIdentifier reads it.
        String guardrail = "arn:aws:bedrock:us-east-1:%s:guardrail/gr1".formatted(ACCOUNT_ID);
        String elsewhere = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"*"},
                  {"Effect":"Allow","Action":"bedrock:ApplyGuardrail","Resource":"%s"},
                  {"Effect":"Allow","Action":"bedrock:GetGuardrail","Resource":"*"}
                ]}""".formatted(guardrail.replace("gr1", "gr2")));
        converse(elsewhere, "converse", guardrailConfig(guardrail, "DRAFT"))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("bedrock:ApplyGuardrail"))
                .body(containsString("guardrail/gr1"));
        converse(elsewhere, "converse", guardrailConfig("gr1", "1"))
                .statusCode(403)
                .body(containsString("bedrock:ApplyGuardrail"));
        converse(elsewhere, "converse-stream", guardrailConfig("gr1", "DRAFT"))
                .statusCode(403)
                .body(containsString("bedrock:ApplyGuardrail"));
        invokeModel(elsewhere, "gr1", "DRAFT")
                .statusCode(403)
                .body(containsString("bedrock:ApplyGuardrail"));
        // A request applying no guardrail needs no bedrock:ApplyGuardrail.
        converse(elsewhere, "converse").statusCode(200);
        converse(elsewhere, "converse-stream", "").statusCode(200);
        invokeModel(elsewhere, "anthropic.claude-3-haiku-20240307-v1:0", Map.of()).statusCode(200);
        // The guardrail it may apply passes, named by its ID or its ARN.
        converse(elsewhere, "converse", guardrailConfig("gr2", "DRAFT")).statusCode(200);
        converse(elsewhere, "converse-stream", guardrailConfig(guardrail.replace("gr1", "gr2"), "1"))
                .statusCode(200);
        invokeModel(elsewhere, "gr2", "1").statusCode(200);
    }

    @Test
    void aModelInvocationApplyingAGuardrailIsCheckedForGettingItOnThatGuardrail() {
        // The same prerequisites: "bedrock:GetGuardrail – Required to use a guardrail during model invocation".
        String guardrail = "arn:aws:bedrock:us-east-1:%s:guardrail/gr1".formatted(ACCOUNT_ID);
        String applyOnly = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream",
                   "bedrock:ApplyGuardrail"],"Resource":"*"},
                  {"Effect":"Allow","Action":"bedrock:GetGuardrail","Resource":"%s"}
                ]}""".formatted(guardrail.replace("gr1", "gr2")));
        converse(applyOnly, "converse", guardrailConfig(guardrail, "DRAFT"))
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("bedrock:GetGuardrail"))
                .body(containsString("guardrail/gr1"));
        converse(applyOnly, "converse-stream", guardrailConfig("gr1", "1"))
                .statusCode(403)
                .body(containsString("bedrock:GetGuardrail"));
        invokeModel(applyOnly, "gr1", "DRAFT")
                .statusCode(403)
                .body(containsString("bedrock:GetGuardrail"));
        converse(applyOnly, "converse").statusCode(200);
        // With both actions on the guardrail it names, the request passes.
        converse(applyOnly, "converse", guardrailConfig("gr2", "DRAFT")).statusCode(200);
        converse(applyOnly, "converse-stream", guardrailConfig(guardrail.replace("gr1", "gr2"), "1"))
                .statusCode(200);
        invokeModel(applyOnly, "gr2", "1").statusCode(200);
    }

    @Test
    void aServiceTierIsCheckedAsInvokeModelsHeaderAndConversesServiceTierTypeName() {
        // InvokeModel sends its tier as its X-Amzn-Bedrock-Service-Tier header and Converse as its serviceTier's one
        // type, both authorized as bedrock:InvokeModel, whose bedrock:ServiceTier key takes it.
        String priorityOnly = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"*","Condition":{"StringEquals":{"bedrock:ServiceTier":"priority"}}}
                ]}""");
        String model = "anthropic.claude-3-haiku-20240307-v1:0";
        invokeModel(priorityOnly, model, Map.of("X-Amzn-Bedrock-Service-Tier", "priority")).statusCode(200);
        invokeModel(priorityOnly, model, Map.of("X-Amzn-Bedrock-Service-Tier", "flex")).statusCode(403);
        converse(priorityOnly, "converse", serviceTier("priority")).statusCode(200);
        converse(priorityOnly, "converse", serviceTier("flex"))
                .statusCode(403)
                .body(containsString("bedrock:InvokeModel"));
        converse(priorityOnly, "converse-stream", serviceTier("priority")).statusCode(200);
        // A request naming no tier carries no key, which StringEquals never matches.
        converse(priorityOnly, "converse").statusCode(403);
    }

    @Test
    void converseIsCheckedOnTheModelItsModelIdNamesAndAProfileOnTheModelOfEachRegionItRoutesTo() {
        // The API reference: "To deny all inference access to resources that you specify in the modelId field, you
        // need to deny access to the bedrock:InvokeModel and bedrock:InvokeModelWithResponseStream actions."
        String denied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:*::foundation-model/amazon.nova-micro-v1:0"}
                ]}""");
        converseOn(denied, "amazon.nova-micro-v1:0")
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body(containsString("foundation-model/amazon.nova-micro-v1:0"));
        converseOn(denied, "amazon.nova-lite-v1:0").statusCode(200);

        // The runtime invokes a model its catalog does not list too, and a Deny on that model applies as well.
        String unlistedDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:*::foundation-model/anthropic.claude-3-haiku-20240307-v1:0"}
                ]}""");
        converseOn(unlistedDenied, "anthropic.claude-3-haiku-20240307-v1:0")
                .statusCode(403)
                .body(containsString("foundation-model/anthropic.claude-3-haiku-20240307-v1:0"));
        converseOn(unlistedDenied, "amazon.nova-micro-v1:0").statusCode(200);

        // The US profile routes us-east-1's requests to us-west-2 too, and AWS checks that Region's model as well.
        String westDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-micro-v1:0"}
                ]}""");
        converseOn(westDenied, "amazon.nova-micro-v1:0").statusCode(200);
        converseOn(westDenied, "us.amazon.nova-micro-v1:0")
                .statusCode(403)
                .body(containsString("us-west-2::foundation-model/amazon.nova-micro-v1:0"));
    }

    @Test
    void aProfilesModelsAreCheckedWithItsArnEachInItsOwnRegionAndAGlobalOnesRegionlessModelInNone() {
        // The guide's geographic and global cross-Region pages: AWS evaluates the inference profile, the foundation
        // model in the source Region and the one in each destination Region, or a global profile's Region-agnostic
        // model, "for which aws:RequestedRegion is unspecified"; bedrock:InferenceProfileArn is populated for the
        // foundation model evaluations, not the profile's, which carries the source Region.
        String profile = "arn:aws:bedrock:us-east-1:" + ACCOUNT_ID + ":inference-profile/us.amazon.nova-micro-v1:0";
        String throughProfile = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"%s"},
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"arn:aws:bedrock:*::foundation-model/*",
                   "Condition":{"StringEquals":{"bedrock:InferenceProfileArn":"%s"}}}
                ]}""".formatted(profile, profile));
        converseOn(throughProfile, "us.amazon.nova-micro-v1:0").statusCode(200);
        converseOn(throughProfile, "amazon.nova-micro-v1:0")
                .statusCode(403)
                .body(containsString("us-east-1::foundation-model/amazon.nova-micro-v1:0"));

        String keyedEverywhere = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*",
                   "Condition":{"StringEquals":{"bedrock:InferenceProfileArn":"%s"}}}
                ]}""".formatted(profile));
        converseOn(keyedEverywhere, "us.amazon.nova-micro-v1:0")
                .statusCode(403)
                .body(containsString("inference-profile/us.amazon.nova-micro-v1:0"));

        String westDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestedRegion":"us-west-2"}}}
                ]}""");
        converseOn(westDenied, "amazon.nova-micro-v1:0").statusCode(200);
        converseOn(westDenied, "us.amazon.nova-micro-v1:0")
                .statusCode(403)
                .body(containsString("us-west-2::foundation-model/amazon.nova-micro-v1:0"));

        String unspecifiedDenied = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"*",
                   "Condition":{"StringEquals":{"aws:RequestedRegion":"unspecified"}}}
                ]}""");
        converseOn(unspecifiedDenied, "us.amazon.nova-micro-v1:0").statusCode(200);
        converseOn(unspecifiedDenied, "global.anthropic.claude-sonnet-4-6")
                .statusCode(403)
                .body(containsString("arn:aws:bedrock:::foundation-model/anthropic.claude-sonnet-4-6"));
        String globalGranted = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:us-east-1:%s:inference-profile/global.anthropic.claude-sonnet-4-6"},
                  {"Effect":"Allow","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-6"},
                  {"Effect":"Allow","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:::foundation-model/anthropic.claude-sonnet-4-6",
                   "Condition":{"StringEquals":{"aws:RequestedRegion":"unspecified"}}}
                ]}""".formatted(ACCOUNT_ID));
        converseOn(globalGranted, "global.anthropic.claude-sonnet-4-6").statusCode(200);
    }

    @Test
    void aProfileOfAModelWhosePageSaysItAlsoNeedsTheDefaultProjectIsCheckedAsInvokeModelOnIt() {
        // GPT-5.5's page in the user guide: "On bedrock-runtime, ... Your IAM identity also needs bedrock:InvokeModel
        // on your account's default project (arn:aws:bedrock:{region}:{account-id}:project/default) in addition to the
        // inference profile.", so each runtime operation naming the profile needs it, a ConverseStream or an
        // InvokeModelWithResponseStream, otherwise checked as the streaming action, too.
        String profile = "arn:aws:bedrock:us-east-1:" + ACCOUNT_ID + ":inference-profile/us.openai.gpt-5.5";
        String project = "arn:aws:bedrock:us-east-1:" + ACCOUNT_ID + ":project/default";
        String withoutProject = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"*"},
                  {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"%s"}
                ]}""".formatted(project));
        String encoded = URLEncoder.encode(profile, StandardCharsets.UTF_8);
        for (String operationPath : List.of("converse", "converse-stream")) {
            converse(withoutProject, encoded, operationPath, "")
                    .statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body(containsString("bedrock:InvokeModel on resource: " + project));
        }
        for (String operationPath : List.of("invoke", "invoke-with-response-stream")) {
            invoke(withoutProject, encoded, operationPath, Map.of())
                    .statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body(containsString("bedrock:InvokeModel on resource: " + project));
        }
        // Another model's profile needs no project.
        converseOn(withoutProject, "us.amazon.nova-micro-v1:0").statusCode(200);
    }

    @Test
    void aGrantOfTheModelAloneCoversConverseOnThatModel() {
        // Not on the account's marketplace/model-endpoint/all-access, which a request naming no endpoint never uses,
        // nor on its default project, which the Converse API does not require.
        String scoped = userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"bedrock:InvokeModel",
                   "Resource":"arn:aws:bedrock:*::foundation-model/amazon.nova-micro-v1:0"}
                ]}""");
        converseOn(scoped, "amazon.nova-micro-v1:0").statusCode(200);
        converseOn(scoped, "amazon.nova-lite-v1:0")
                .statusCode(403)
                .body(containsString("foundation-model/amazon.nova-lite-v1:0"));
    }

    private String createTable() {
        String table = "authorized-" + UUID.randomUUID();
        dynamoDb(ACCOUNT_ID, "CreateTable", """
                {"TableName": "%s", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                 "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                 "BillingMode": "PAY_PER_REQUEST"}
                """.formatted(table))
                .statusCode(200);
        cleanup.register(() -> dynamoDb(ACCOUNT_ID, "DeleteTable", """
                {"TableName": "%s"}
                """.formatted(table))
                .statusCode(200));
        return table;
    }

    private static String transactGet(String table, String id) {
        return """
                {"TransactItems": [{"Get": {"TableName": "%s", "Key": {"id": {"S": "%s"}}}}]}
                """.formatted(table, id);
    }

    private String createQueue() {
        String queueUrl = sqsQuery(ACCOUNT_ID, "CreateQueue",
                Map.of("QueueName", "authorized-" + UUID.randomUUID()))
                .statusCode(200)
                .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> sqsQuery(ACCOUNT_ID, "DeleteQueue", Map.of("QueueUrl", queueUrl))
                .statusCode(200));
        return queueUrl;
    }

    private String createTopic() {
        String topicArn = snsQuery(ACCOUNT_ID, "CreateTopic", Map.of("Name", "authorized-" + UUID.randomUUID()))
                .statusCode(200)
                .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");
        cleanup.register(() -> snsQuery(ACCOUNT_ID, "DeleteTopic", Map.of("TopicArn", topicArn))
                .statusCode(200));
        return topicArn;
    }

    private static Map<String, String> publishBatch(String topicArn) {
        return Map.of("TopicArn", topicArn, "PublishBatchRequestEntries.member.1.Id", "one",
                "PublishBatchRequestEntries.member.1.Message", "hello");
    }

    private String userAllowed(String action) {
        return userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"%s","Resource":"*"}
                ]}""".formatted(action));
    }

    private String userWithPolicy(String document) {
        String userName = "authorized-" + UUID.randomUUID().toString().substring(0, 8);
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(),
                auth(ACCOUNT_ID, "iam"), userName).accessKeyId();
        given()
                .header("Authorization", auth(ACCOUNT_ID, "iam"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "PutUserPolicy")
                .formParam("Version", "2010-05-08")
                .formParam("UserName", userName)
                .formParam("PolicyName", "only")
                .formParam("PolicyDocument", document)
        .when()
                .post("/")
        .then()
                .statusCode(200);
        return accessKeyId;
    }

    private static ValidatableResponse dynamoDb(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, "dynamodb"))
                .header("X-Amz-Target", "DynamoDB_20120810." + operation)
                .contentType("application/x-amz-json-1.0")
                .body(body)
        .when()
                .post("/")
        .then();
    }

    /** A user allowed both inference actions only when the request's guardrail matches {@code value}. */
    private String guardedBy(String operator, String value) {
        return userWithPolicy("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["bedrock:InvokeModel","bedrock:InvokeModelWithResponseStream"],
                   "Resource":"*","Condition":{"%s":{"bedrock:GuardrailIdentifier":"%s"}}},
                  {"Effect":"Allow","Action":["bedrock:ApplyGuardrail","bedrock:GetGuardrail"],"Resource":"*"}
                ]}""".formatted(operator, value));
    }

    private static String guardrailConfig(String guardrail, String version) {
        return ", \"guardrailConfig\": {\"guardrailIdentifier\": \"%s\", \"guardrailVersion\": \"%s\"}"
                .formatted(guardrail, version);
    }

    private static String serviceTier(String tier) {
        return ", \"serviceTier\": {\"type\": \"%s\"}".formatted(tier);
    }

    private static ValidatableResponse invokeModel(String accessKeyId, String guardrail, String version) {
        return invokeModel(accessKeyId, "anthropic.claude-3-haiku-20240307-v1:0", Map.of(
                "X-Amzn-Bedrock-GuardrailIdentifier", guardrail, "X-Amzn-Bedrock-GuardrailVersion", version));
    }

    private static ValidatableResponse invokeModel(String accessKeyId, String model, Map<String, String> headers) {
        return invoke(accessKeyId, model, "invoke", headers);
    }

    /** An Invoke API request to the model, the model as its path carries it: an ARN encoded, as an SDK sends it. */
    private static ValidatableResponse invoke(String accessKeyId, String model, String operationPath,
                                              Map<String, String> headers) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(accessKeyId, "bedrock"))
                .headers(headers)
                .contentType("application/json")
                .body("{\"inputText\": \"hi\"}")
        .when()
                .post("/model/" + model + "/" + operationPath)
        .then();
    }

    private static ValidatableResponse converse(String accessKeyId, String operationPath) {
        return converse(accessKeyId, operationPath, "");
    }

    private static ValidatableResponse converseOn(String accessKeyId, String model) {
        return converse(accessKeyId, model, "converse", "");
    }

    private static ValidatableResponse converseInProject(String accessKeyId, String project) {
        return converse(accessKeyId, "converse", ", \"projectIdentifier\": \"%s\"".formatted(project));
    }

    private static ValidatableResponse converse(String accessKeyId, String operationPath, String members) {
        return converse(accessKeyId, "anthropic.claude-3-haiku-20240307-v1:0", operationPath, members);
    }

    /** A request to the model's operation, the model as its path carries it: an ARN encoded, as an SDK sends it. */
    private static ValidatableResponse converse(String accessKeyId, String model, String operationPath,
                                                String members) {
        return given().urlEncodingEnabled(false)
                .header("Authorization", auth(accessKeyId, "bedrock"))
                .contentType("application/json")
                .body("""
                        {"messages": [{"role": "user", "content": [{"text": "hi"}]}]%s}
                        """.formatted(members))
        .when()
                .post("/model/" + model + "/" + operationPath)
        .then();
    }

    private static ValidatableResponse budgets(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", auth(accessKeyId, "budgets"))
                .header("X-Amz-Target", "AWSBudgetServiceGateway." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(body)
        .when()
                .post("/")
        .then();
    }

    private static ValidatableResponse snsQuery(String accessKeyId, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", auth(accessKeyId, "sns"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2010-03-31");
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }

    private static ValidatableResponse sqsQuery(String accessKeyId, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", auth(accessKeyId, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2012-11-05");
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }
}

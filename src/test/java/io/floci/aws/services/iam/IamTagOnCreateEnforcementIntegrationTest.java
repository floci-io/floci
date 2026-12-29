package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.UrlEncodedTagSets;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.written;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A request that tags the resource it creates also needs the service's tagging action, as AWS checks it: the
 * SNS API reference has "To be able to tag a topic on creation, you must have the {@code sns:CreateTopic}
 * and {@code sns:TagResource} permissions." Without it a caller allowed to create but not to tag could set
 * the tags a tag-based policy trusts.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IamTagOnCreateEnforcementIntegrationTest {

    private static final String ADMIN = "test";
    private static final String ACCOUNT = "000000000000";
    private static final String CLOUDFRONT_XMLNS = "http://cloudfront.amazonaws.com/doc/2020-05-31/";
    private static final String ROUTE53_XMLNS = "https://route53.amazonaws.com/doc/2013-04-01/";
    private static final String IMAGE = "ami-0abcdef1234567890";
    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aQueueCreatedWithTagsNeedsTagQueueOverEitherProtocol() {
        User user = user("tag-queue");
        String queue = "tag-queue-" + suffix();

        // A queue created without tags needs only its own action.
        user.policy(allow("sqs:CreateQueue"));
        deleteQueueLater(user.query("sqs", "CreateQueue").formParam("QueueName", queue + "-plain").post("/"));
        refused(user.query("sqs", "CreateQueue").formParam("QueueName", queue)
                .formParam("Tag.1.Key", "team").formParam("Tag.1.Value", "blue").post("/").then(), "sqs:TagQueue");
        refusedJson(user.json("sqs", "AmazonSQS.CreateQueue", "1.0")
                .body("{\"QueueName\":\"" + queue + "\",\"tags\":{\"team\":\"blue\"}}").post("/").then(), "sqs:TagQueue");

        // Allowed to create but not to tag, the caller is refused the create, not the tagging.
        user.policy(allow("sqs:TagQueue"));
        refused(user.query("sqs", "CreateQueue").formParam("QueueName", queue)
                .formParam("Tag.1.Key", "team").formParam("Tag.1.Value", "blue").post("/").then(), "sqs:CreateQueue");

        user.policy(allow("sqs:CreateQueue") + "," + allow("sqs:TagQueue"));
        deleteQueueLater(user.query("sqs", "CreateQueue").formParam("QueueName", queue)
                .formParam("Tag.1.Key", "team").formParam("Tag.1.Value", "blue").post("/"));
    }

    /** The create's own action sees the tags too, as the Service Reference lists the keys for it. */
    @Test
    void theCreatesOwnActionIsCheckedWithTheTagsItCarries() {
        User user = user("tag-create-condition");
        String queue = "tag-condition-" + suffix();
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"sqs:CreateQueue\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + allow("sqs:TagQueue"));
        refused(createQueue(user, queue, "red").then(), "sqs:CreateQueue");
        refused(user.query("sqs", "CreateQueue").formParam("QueueName", queue).post("/").then(), "sqs:CreateQueue");
        refusedJson(user.json("sqs", "AmazonSQS.CreateQueue", "1.0")
                .body("{\"QueueName\":\"" + queue + "\",\"tags\":{\"team\":\"red\"}}").post("/").then(), "sqs:CreateQueue");
        deleteQueueLater(createQueue(user, queue, "blue"));

        // The usual guard: no create without the tag. It must not refuse a create that carries it.
        user.policy(allow("sqs:CreateQueue") + "," + allow("sqs:TagQueue") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"sqs:CreateQueue\",\"Resource\":\"*\",\"Condition\":{\"Null\":{\"aws:RequestTag/team\":\"true\"}}}");
        refused(user.query("sqs", "CreateQueue").formParam("QueueName", queue + "-untagged").post("/").then(),
                "sqs:CreateQueue");
        deleteQueueLater(createQueue(user, queue + "-guarded", "blue"));
    }

    /**
     * A tagging operation's own action is the one that tags, and the Service Reference gives it the request's tags:
     * SQS's TagQueue is checked with the tags it adds, over the Query protocol and JSON, with nothing else to need.
     */
    @Test
    void aTaggingOperationsOwnActionIsCheckedWithTheTagsItAdds() {
        User user = user("tag-queue-own");
        String url = admin("sqs").formParam("Action", "CreateQueue").formParam("QueueName", "tag-own-" + suffix())
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> admin("sqs").formParam("Action", "DeleteQueue").formParam("QueueUrl", url).post("/"));
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"sqs:TagQueue\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}");

        refused(user.query("sqs", "TagQueue").formParam("QueueUrl", url).formParam("Tag.1.Key", "team")
                .formParam("Tag.1.Value", "red").post("/").then(), "sqs:TagQueue");
        refusedJson(user.json("sqs", "AmazonSQS.TagQueue", "1.0")
                .body("{\"QueueUrl\":\"" + url + "\",\"Tags\":{\"team\":\"red\"}}").post("/").then(), "sqs:TagQueue");
        user.query("sqs", "TagQueue").formParam("QueueUrl", url).formParam("Tag.1.Key", "team")
                .formParam("Tag.1.Value", "blue").post("/").then().statusCode(200);
        user.json("sqs", "AmazonSQS.TagQueue", "1.0")
                .body("{\"QueueUrl\":\"" + url + "\",\"Tags\":{\"team\":\"blue\"}}").post("/").then().statusCode(200);
    }

    /**
     * Auto Scaling's CreateOrUpdateTags gives each group it names tags of its own, so a key it gives a value for each
     * is checked with every value, and a deny on one holds whichever its handler keeps last. Glue's TagResource is
     * checked with the tags its {@code TagsToAdd} adds.
     */
    @Test
    void aTaggingOperationIsCheckedWithEveryValueItGivesAKey() {
        User user = user("tag-groups");
        user.policy(allow("autoscaling:CreateOrUpdateTags") + "," + allow("glue:TagResource")
                + ",{\"Effect\":\"Deny\",\"Action\":[\"autoscaling:CreateOrUpdateTags\",\"glue:TagResource\"],"
                + "\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/env\":\"prod\"}}}");

        refused(groupTags(user, "prod", "dev").then(), "autoscaling:CreateOrUpdateTags");
        refused(groupTags(user, "dev", "prod").then(), "autoscaling:CreateOrUpdateTags");
        groupTags(user, "dev", "test").then().body(not(containsString("not authorized")));
        String database = "arn:aws:glue:us-east-1:000000000000:database/tag-db-" + suffix();
        refusedJson(glueTags(user, database, "prod").then(), "glue:TagResource");
        glueTags(user, database, "dev").then().body(not(containsString("not authorized")));
    }

    /** CreateOrUpdateTags giving the key {@code env} the value {@code first} on one group, {@code second} on another. */
    private static Response groupTags(User user, String first, String second) {
        return user.query("autoscaling", "CreateOrUpdateTags").formParam("Version", "2011-01-01")
                .formParam("Tags.member.1.ResourceId", "group-a")
                .formParam("Tags.member.1.ResourceType", "auto-scaling-group")
                .formParam("Tags.member.1.Key", "env").formParam("Tags.member.1.Value", first)
                .formParam("Tags.member.2.ResourceId", "group-b")
                .formParam("Tags.member.2.ResourceType", "auto-scaling-group")
                .formParam("Tags.member.2.Key", "env").formParam("Tags.member.2.Value", second).post("/");
    }

    /** Glue's TagResource adding the tag {@code env} with {@code value} to {@code resource}. */
    private static Response glueTags(User user, String resource, String value) {
        return user.json("glue", "AWSGlue.TagResource", "1.1")
                .body("{\"ResourceArn\":\"" + resource + "\",\"TagsToAdd\":{\"env\":\"" + value + "\"}}").post("/");
    }

    /**
     * A request removing tags is checked with the keys it lists as {@code aws:TagKeys}, where the Service Reference
     * gives its own action that key: SQS's UntagQueue over the Query protocol ({@code TagKey.N}) and JSON, and
     * Lambda's UntagResource, whose keys are in its query string.
     */
    @Test
    void anUntagRequestIsCheckedWithTheKeysItRemoves() {
        User user = user("untag-keys");
        String url = admin("sqs").formParam("Action", "CreateQueue").formParam("QueueName", "untag-" + suffix())
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> admin("sqs").formParam("Action", "DeleteQueue").formParam("QueueUrl", url).post("/"));
        user.policy(allow("sqs:UntagQueue") + "," + allow("lambda:UntagResource") + ",{\"Effect\":\"Deny\",\"Action\":["
                + "\"sqs:UntagQueue\",\"lambda:UntagResource\"],\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}");

        refused(user.query("sqs", "UntagQueue").formParam("QueueUrl", url).formParam("TagKey.1", "env")
                .formParam("TagKey.2", "owner").post("/").then(), "sqs:UntagQueue");
        refusedJson(user.json("sqs", "AmazonSQS.UntagQueue", "1.0")
                .body("{\"QueueUrl\":\"" + url + "\",\"TagKeys\":[\"owner\"]}").post("/").then(), "sqs:UntagQueue");
        user.query("sqs", "UntagQueue").formParam("QueueUrl", url).formParam("TagKey.1", "env").post("/").then()
                .statusCode(200);
        user.json("sqs", "AmazonSQS.UntagQueue", "1.0")
                .body("{\"QueueUrl\":\"" + url + "\",\"TagKeys\":[\"env\"]}").post("/").then().statusCode(200);

        String function = "arn:aws:lambda:us-east-1:000000000000:function:untag-" + suffix();
        refusedRest(user.rest("lambda").queryParam("tagKeys", "env").queryParam("tagKeys", "owner")
                .delete("/2017-03-31/tags/" + function).then(), "lambda:UntagResource");
        // Allowed, it reaches the handler, which finds no such function.
        user.rest("lambda").queryParam("tagKeys", "env").delete("/2017-03-31/tags/" + function).then()
                .statusCode(404);
    }

    /**
     * The keys a handler removes are checked as one list, apart from keys it ignores: SQS's reads {@code TagKey.N}, so
     * a key under another spelling cannot keep a deny on removing only {@code owner} from matching.
     */
    @Test
    void theKeysAHandlerRemovesAreCheckedApartFromTheOnesItIgnores() {
        User user = user("untag-apart");
        String url = admin("sqs").formParam("Action", "CreateQueue").formParam("QueueName", "untag-apart-" + suffix())
                .post("/").then().statusCode(200).extract().xmlPath()
                .getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> admin("sqs").formParam("Action", "DeleteQueue").formParam("QueueUrl", url).post("/"));
        user.policy(allow("sqs:UntagQueue") + ",{\"Effect\":\"Deny\",\"Action\":\"sqs:UntagQueue\","
                + "\"Resource\":\"*\",\"Condition\":{\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}");

        refused(user.query("sqs", "UntagQueue").formParam("QueueUrl", url).formParam("TagKey.1", "owner")
                .formParam("tagkey.1", "junk").post("/").then(), "sqs:UntagQueue");
        user.query("sqs", "UntagQueue").formParam("QueueUrl", url).formParam("TagKey.1", "owner")
                .formParam("TagKey.2", "env").post("/").then().statusCode(200);
    }

    /**
     * A body listing the keys as an object is checked with its values, which the CloudWatch Logs and KMS handlers
     * remove, and Athena's UntagResource with the keys its JSON protocol sends in the body.
     */
    @Test
    void keysSentAsAnObjectOrInAJsonBodyAreChecked() {
        User user = user("untag-body");
        user.policy(allow("logs:UntagResource") + "," + allow("athena:UntagResource") + ",{\"Effect\":\"Deny\","
                + "\"Action\":[\"logs:UntagResource\",\"athena:UntagResource\"],\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}");
        String group = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:untag-" + suffix();

        refusedJson(user.json("logs", "Logs_20140328.UntagResource", "1.1")
                .body("{\"resourceArn\":\"" + group + "\",\"tagKeys\":{\"first\":\"owner\"}}").post("/").then(),
                "logs:UntagResource");
        user.json("logs", "Logs_20140328.UntagResource", "1.1")
                .body("{\"resourceArn\":\"" + group + "\",\"tagKeys\":{\"first\":\"env\"}}").post("/").then()
                .body(not(containsString("AccessDenied")));
        String workGroup = "arn:aws:athena:us-east-1:" + ACCOUNT + ":workgroup/untag-" + suffix();
        refusedJson(user.json("athena", "AmazonAthena.UntagResource", "1.1")
                .body("{\"ResourceARN\":\"" + workGroup + "\",\"TagKeys\":[\"owner\"]}").post("/").then(),
                "athena:UntagResource");
        user.json("athena", "AmazonAthena.UntagResource", "1.1")
                .body("{\"ResourceARN\":\"" + workGroup + "\",\"TagKeys\":[\"env\"]}").post("/").then()
                .body(not(containsString("AccessDenied")));
    }

    /**
     * A create the Service Reference lists with no tagging action, while its own action takes the request's tags, is
     * checked with them: Elastic Beanstalk's CreateApplication.
     */
    @Test
    void aCreateListingNoTaggingActionIsCheckedWithTheTagsItCarries() {
        User user = user("tag-beanstalk");
        String application = "tag-app-" + suffix();
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"elasticbeanstalk:CreateApplication\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}");

        refused(createApplication(user, application, "red"), "elasticbeanstalk:CreateApplication");
        createApplication(user, application, "blue").statusCode(200);
        cleanup.register(() -> admin("elasticbeanstalk").formParam("Action", "DeleteApplication")
                .formParam("Version", "2010-12-01").formParam("ApplicationName", application).post("/"));
    }

    /**
     * Only an action the Service Reference gives the request's tags to sees them: Cognito's
     * {@code CreateIdentityPool} does, {@code UpdateIdentityPool} does not, though both carry them.
     */
    @Test
    void anActionTheServiceReferenceGivesNoRequestTagsIsCheckedWithout() {
        User user = user("tag-pool");
        String pool = "tag_pool_" + suffix();
        String created = admin("cognito-identity").header("X-Amz-Target", "AWSCognitoIdentityService.CreateIdentityPool")
                .contentType("application/x-amz-json-1.1")
                .body("{\"IdentityPoolName\":\"" + pool + "\",\"AllowUnauthenticatedIdentities\":false}")
                .post("/").then().statusCode(200).extract().path("IdentityPoolId");
        cleanup.register(() -> admin("cognito-identity").header("X-Amz-Target", "AWSCognitoIdentityService.DeleteIdentityPool")
                .contentType("application/x-amz-json-1.1").body("{\"IdentityPoolId\":\"" + created + "\"}").post("/"));
        user.policy(allow("cognito-identity:CreateIdentityPool") + "," + allow("cognito-identity:UpdateIdentityPool") + ","
                + allow("cognito-identity:TagResource") + ",{\"Effect\":\"Deny\",\"Action\":["
                + "\"cognito-identity:CreateIdentityPool\",\"cognito-identity:UpdateIdentityPool\"],\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"env\"]}}}");

        refusedJson(user.json("cognito-identity", "AWSCognitoIdentityService.CreateIdentityPool", "1.1")
                .body("{\"IdentityPoolName\":\"" + pool + "_new\",\"AllowUnauthenticatedIdentities\":false,"
                        + "\"IdentityPoolTags\":{\"env\":\"dev\"}}").post("/").then(), "cognito-identity:CreateIdentityPool");
        user.json("cognito-identity", "AWSCognitoIdentityService.UpdateIdentityPool", "1.1")
                .body("{\"IdentityPoolId\":\"" + created + "\",\"IdentityPoolName\":\"" + pool + "\","
                        + "\"AllowUnauthenticatedIdentities\":false,\"IdentityPoolTags\":{\"env\":\"dev\"}}")
                .post("/").then().statusCode(200);
    }

    @Test
    void theTaggingActionIsCheckedWithTheTagsTheRequestCarries() {
        User user = user("tag-topic");
        String topic = "tag-topic-" + suffix();
        user.policy(allow("sns:CreateTopic") + ",{\"Effect\":\"Allow\",\"Action\":\"sns:TagResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"},"
                + "\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"team\"]}}}");

        refused(createTopic(user, topic, Map.of("team", "red")), "sns:TagResource");
        refused(createTopic(user, topic, Map.of("team", "blue", "env", "dev")), "sns:TagResource");
        createTopic(user, topic, Map.of("team", "blue")).statusCode(200);
        cleanup.register(() -> admin("sns").formParam("Action", "DeleteTopic")
                .formParam("TopicArn", "arn:aws:sns:us-east-1:" + ACCOUNT + ":" + topic).post("/"));
    }

    @Test
    void aJsonRequestsTagsNeedTheTaggingAction() {
        User user = user("tag-json");
        String table = "tag-table-" + suffix();
        String createTable = """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"}],
                 "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],
                 "Tags":[{"Key":"team","Value":"blue"}]}""".formatted(table);
        String createKey = "{\"Tags\":[{\"TagKey\":\"team\",\"TagValue\":\"blue\"}]}";

        user.policy(allow("dynamodb:CreateTable") + "," + allow("kms:CreateKey"));
        refusedJson(user.json("dynamodb", "DynamoDB_20120810.CreateTable", "1.0").body(createTable).post("/").then(),
                "dynamodb:TagResource");
        refusedJson(user.json("kms", "TrentService.CreateKey", "1.1").body(createKey).post("/").then(),
                "kms:TagResource");

        user.policy(allow("dynamodb:CreateTable") + "," + allow("dynamodb:TagResource") + ","
                + allow("kms:CreateKey") + "," + allow("kms:TagResource"));
        user.json("dynamodb", "DynamoDB_20120810.CreateTable", "1.0").body(createTable).post("/").then().statusCode(200);
        cleanup.register(() -> admin("dynamodb").header("X-Amz-Target", "DynamoDB_20120810.DeleteTable")
                .contentType("application/x-amz-json-1.0").body("{\"TableName\":\"" + table + "\"}").post("/"));
        user.json("kms", "TrentService.CreateKey", "1.1").body(createKey).post("/").then().statusCode(200);
    }

    /**
     * KMS's handler iterates {@code Tags} whatever it holds, so an object whose member is named as its structure's key
     * still tags the key with that structure: a deny on the tag holds on the create's own action and on the tagging
     * action alike.
     */
    @Test
    void aTagInAnObjectIsCheckedThoughAMemberOfTheSameNameIsNoTag() {
        User user = user("tag-collision");
        String allowed = allow("kms:CreateKey") + "," + allow("kms:TagResource");
        for (String action : List.of("kms:CreateKey", "kms:TagResource")) {
            user.policy(allowed + ",{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                    + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}}");
            refusedJson(user.json("kms", "TrentService.CreateKey", "1.1").body(keyTaggedByObject("red"))
                    .post("/").then(), action);
            String keyId = user.json("kms", "TrentService.CreateKey", "1.1").body(keyTaggedByObject("blue")).post("/")
                    .then().statusCode(200).extract().path("KeyMetadata.KeyId");
            admin("kms").header("X-Amz-Target", "TrentService.ListResourceTags")
                    .contentType("application/x-amz-json-1.1").body("{\"KeyId\":\"" + keyId + "\"}").post("/")
                    .then().statusCode(200).body("Tags.find { it.TagKey == 'team' }.TagValue", equalTo("blue"));
        }
    }

    /**
     * The tagging action is found by the operation, not by the action it is authorized as: Budgets'
     * {@code CreateBudget} is authorized as {@code budgets:ModifyBudget}.
     */
    @Test
    void aBudgetCreatedWithTagsNeedsTagResourceThoughItIsAuthorizedAsModifyBudget() {
        User user = user("tag-budget");
        String budget = "tag-budget-" + suffix();
        String create = """
                {"AccountId":"%s","Budget":{"BudgetName":"%s","BudgetType":"COST","TimeUnit":"MONTHLY",
                 "BudgetLimit":{"Amount":"100","Unit":"USD"}},"ResourceTags":[{"Key":"team","Value":"blue"}]}"""
                .formatted(ACCOUNT, budget);
        String modify = allow("budgets:ModifyBudget");

        user.policy(modify);
        refusedJson(user.json("budgets", "AWSBudgetServiceGateway.CreateBudget", "1.1").body(create).post("/").then(),
                "budgets:TagResource");

        user.policy(modify + "," + allow("budgets:TagResource"));
        user.json("budgets", "AWSBudgetServiceGateway.CreateBudget", "1.1").body(create).post("/").then()
                .statusCode(200);
        cleanup.register(() -> admin("budgets").header("X-Amz-Target", "AWSBudgetServiceGateway.DeleteBudget")
                .contentType("application/x-amz-json-1.1")
                .body("{\"AccountId\":\"" + ACCOUNT + "\",\"BudgetName\":\"" + budget + "\"}").post("/"));
    }

    @Test
    void anInstanceLaunchedWithTagsNeedsCreateTagsForRunInstances() {
        User user = user("tag-instance");
        // The tagging permission is scoped to the action that creates the resource, as EC2's examples scope it.
        user.policy(allow("ec2:RunInstances") + "," + createTagsFor("CreateVolume"));
        refused(runInstances(user).then(), "ec2:CreateTags");

        user.policy(allow("ec2:RunInstances") + "," + createTagsFor("RunInstances"));
        terminateLater(runInstances(user));
    }

    /**
     * EC2 checks {@code ec2:CreateTags} on each resource a tag specification names, as its examples scope the grant,
     * so one scoped to instances covers an instance's tags and not a volume's.
     */
    @Test
    void anInstancesTagsAreCheckedOnTheInstanceAndAVolumesOnTheVolume() {
        User user = user("tag-instance-scoped");
        user.policy(allow("ec2:RunInstances") + ",{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\","
                + "\"Resource\":\"arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/*\","
                + "\"Condition\":{\"StringEquals\":{\"ec2:CreateAction\":\"RunInstances\"}}}");
        terminateLater(runInstances(user, "instance", "blue"));
        refused(runInstances(user, "instance", "blue", "volume", "blue").then(), "ec2:CreateTags");
    }

    /** Each resource type's tags are checked apart, so a volume's cannot stand in for an instance's. */
    @Test
    void eachResourceTypesTagsAreCheckedApart() {
        User user = user("tag-instance-sets");
        user.policy(allow("ec2:RunInstances") + ",{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}");
        refused(runInstances(user, "instance", "red", "volume", "blue").then(), "ec2:CreateTags");
        terminateLater(runInstances(user, "instance", "blue", "volume", "blue"));
    }

    /**
     * EC2 checks RunInstances on the instance with the instance's tags and on the volume with the volume's, so a grant
     * requiring a tag on instances alone is met by an instance carrying it, whatever its volume carries.
     */
    @Test
    void runInstancesIsCheckedOnEachResourceWithItsOwnTags() {
        User user = user("tag-instance-only");
        String account = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":";
        // The EC2 User Guide's policy requiring tags on launch, its condition on instances alone.
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":["
                + "\"arn:aws:ec2:us-east-1::image/*\",\"" + account + "subnet/*\","
                + "\"" + account + "network-interface/*\",\"" + account + "security-group/*\","
                + "\"" + account + "key-pair/*\",\"" + account + "volume/*\"]},"
                + "{\"Effect\":\"Allow\",\"Action\":\"ec2:RunInstances\",\"Resource\":\"" + account + "instance/*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}},"
                + createTagsFor("RunInstances"));
        terminateLater(runInstances(user, "instance", "blue", "volume", "red"));
        refused(runInstances(user, "instance", "red", "volume", "blue").then(), "ec2:RunInstances");
    }

    /** The create's own action is checked with each resource's tags apart too. */
    @Test
    void theCreatesOwnActionIsCheckedWithEachResourcesTagsApart() {
        User user = user("tag-vpc");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateVpc\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + allow("ec2:CreateTags"));
        refused(createVpc(user, "vpc", "red", "vpc-flow-log", "blue").then(), "ec2:CreateVpc");
        String vpcId = createVpc(user, "vpc", "blue").then().statusCode(200).extract().path("CreateVpcResponse.vpc.vpcId");
        cleanup.register(() -> admin("ec2").formParam("Action", "DeleteVpc").formParam("VpcId", vpcId).post("/"));
    }

    /**
     * A tag the handler would not apply is not taken for one the resource gets: SQS's handler stops at the first
     * missing number, SNS's reads {@code Tags.member.N} only.
     */
    @Test
    void aTagTheHandlerWouldNotApplyDoesNotMeetAPolicyRequiringIt() {
        User user = user("tag-unread");
        String name = "tag-unread-" + suffix();
        user.policy("{\"Effect\":\"Allow\",\"Action\":[\"sqs:CreateQueue\",\"sns:CreateTopic\"],\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + allow("sqs:TagQueue") + ","
                + allow("sns:TagResource"));
        refused(user.query("sqs", "CreateQueue").formParam("QueueName", name)
                .formParam("Tag.2.Key", "team").formParam("Tag.2.Value", "blue").post("/").then(), "sqs:CreateQueue");
        refused(user.query("sns", "CreateTopic").formParam("Name", name)
                .formParam("Tags.1.Key", "team").formParam("Tags.1.Value", "blue").post("/").then(), "sns:CreateTopic");
        deleteQueueLater(createQueue(user, name, "blue"));
    }

    @Test
    void aRoleCreatedWithTagsNeedsTagRole() {
        User user = user("tag-role");
        String role = "tag-role-" + suffix();

        user.policy(allow("iam:CreateRole"));
        refused(user.query("iam", "CreateRole").formParam("RoleName", role).formParam("AssumeRolePolicyDocument", TRUST)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "blue").post("/").then(),
                "iam:TagRole");

        user.policy(allow("iam:CreateRole") + "," + allow("iam:TagRole"));
        user.query("iam", "CreateRole").formParam("RoleName", role).formParam("AssumeRolePolicyDocument", TRUST)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "blue").post("/").then()
                .statusCode(200);
        deleteRoleLater(role);
    }

    /**
     * A create is checked with the tags an SDK sends, numbered under {@code member} from 1: a tag numbered only at 2
     * under the bare list is no tag an SDK sends, so the create is checked with none as well, and a policy requiring
     * the tag refuses it. Sent as an SDK sends it, the tag meets the policy.
     */
    @Test
    void anIamTagPastAGapDoesNotMeetAPolicyRequiringIt() {
        User user = user("tag-role-gap");
        String role = "tag-role-gap-" + suffix();
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"iam:CreateRole\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + allow("iam:TagRole"));

        refused(user.query("iam", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST).formParam("Tags.2.Key", "team")
                .formParam("Tags.2.Value", "blue").post("/").then(), "iam:CreateRole");
        user.query("iam", "CreateRole").formParam("RoleName", role).formParam("AssumeRolePolicyDocument", TRUST)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "blue").post("/").then()
                .statusCode(200);
        deleteRoleLater(role);
        admin("iam").formParam("Action", "ListRoleTags").formParam("RoleName", role).post("/").then()
                .statusCode(200).body(containsString("team"));
    }

    /**
     * Tags split across two spellings may be one list to a handler, so they are checked together as well: a deny
     * naming both keys holds, where a set per spelling matched neither and let the create through with both tags.
     */
    @Test
    void iamTagsSplitAcrossSpellingsAreCheckedAsOneSet() {
        User user = user("tag-role-split");
        String role = "tag-role-split-" + suffix();
        user.policy(allow("iam:CreateRole") + "," + allow("iam:TagRole")
                + ",{\"Effect\":\"Deny\",\"Action\":\"iam:CreateRole\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\",\"aws:RequestTag/env\":\"prod\"}}}");

        refused(user.query("iam", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST)
                .formParam("Tags.member.1.Key", "team").formParam("Tags.member.1.Value", "blue")
                .formParam("Tags.2.Key", "env").formParam("Tags.2.Value", "prod").post("/").then(), "iam:CreateRole");
        admin("iam").formParam("Action", "GetRole").formParam("RoleName", role).post("/").then().statusCode(404);
    }

    /**
     * A key that is blank but not empty is a key IAM takes, {@code tagKeyType} admitting a separator, so the
     * policy is checked with it: a deny naming it holds rather than passing over a key the role would get.
     */
    @Test
    void anIamTagKeyThatIsBlankIsReadForThePolicyToo() {
        User user = user("tag-role-blank");
        String role = "tag-role-blank-" + suffix();
        user.policy(allow("iam:CreateRole") + "," + allow("iam:TagRole")
                + ",{\"Effect\":\"Deny\",\"Action\":\"iam:CreateRole\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:RequestTag/ \":\"blue\",\"aws:RequestTag/env\":\"prod\"}}}");

        refused(user.query("iam", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST)
                .formParam("Tags.member.1.Key", " ").formParam("Tags.member.1.Value", "blue")
                .formParam("Tags.2.Key", "env").formParam("Tags.2.Value", "prod").post("/").then(), "iam:CreateRole");
        admin("iam").formParam("Action", "GetRole").formParam("RoleName", role).post("/").then().statusCode(404);
    }

    /**
     * AWS checks a create's tagging action with the request's tags as the tags of the resource being made: a role
     * holding only a grant of {@code iam:TagRole} scoped to a resource tag creates a role tagged to match it.
     */
    @ParameterizedTest
    @CsvSource({"aws:ResourceTag/team", "iam:ResourceTag/team"})
    void aRoleBeingCreatedHoldsTheRequestsTagsForTagRole(String key) {
        User user = user("tag-role-resource");
        String role = "tag-role-resource-" + suffix();
        user.policy(allow("iam:CreateRole") + "," + allowTagged("iam:TagRole", key, "blue"));

        refused(createRole(user, role, "red").then(), "iam:TagRole");
        createRole(user, role, "blue").then().statusCode(200);
        deleteRoleLater(role);
    }

    /** A role that already exists is checked with the tags it holds, not those a create of its name carries. */
    @Test
    void aRoleThatExistsKeepsItsOwnResourceTagsWhenCreatedAgain() {
        User user = user("tag-role-existing");
        String role = "tag-role-existing-" + suffix();
        admin("iam").formParam("Action", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST).formParam("Tags.member.1.Key", "team")
                .formParam("Tags.member.1.Value", "red").post("/").then().statusCode(200);
        deleteRoleLater(role);
        user.policy(allow("iam:CreateRole") + "," + allowTagged("iam:TagRole", "aws:ResourceTag/team", "blue"));

        refused(createRole(user, role, "blue").then(), "iam:TagRole");
    }

    @ParameterizedTest
    @CsvSource({"aws:ResourceTag/team", "secretsmanager:ResourceTag/team"})
    void aSecretBeingCreatedHoldsTheRequestsTagsForTagResource(String key) {
        User user = user("tag-secret-resource");
        String secret = "tag-secret-resource-" + suffix();
        user.policy(allow("secretsmanager:CreateSecret") + ","
                + allowTagged("secretsmanager:TagResource", key, "blue"));

        refusedJson(createSecret(user, secret, "red").then(), "secretsmanager:TagResource");
        createSecret(user, secret, "blue").then().statusCode(200);
        cleanup.register(() -> admin("secretsmanager").header("X-Amz-Target", "secretsmanager.DeleteSecret")
                .contentType("application/x-amz-json-1.1")
                .body("{\"SecretId\":\"" + secret + "\",\"ForceDeleteWithoutRecovery\":true}").post("/"));
    }

    /** An existing role or secret lacking the tag key does not take it from a create sent again. */
    @Test
    void anUntaggedRoleTakesNoResourceTagsFromACreateSentAgain() {
        User user = user("tag-role-untagged");
        String role = "tag-role-untagged-" + suffix();
        admin("iam").formParam("Action", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST).post("/").then().statusCode(200);
        deleteRoleLater(role);
        user.policy(allow("iam:CreateRole") + "," + allowTagged("iam:TagRole", "aws:ResourceTag/team", "blue"));

        refused(createRole(user, role, "blue").then(), "iam:TagRole");
    }

    @Test
    void anUntaggedSecretTakesNoResourceTagsFromACreateSentAgain() {
        User user = user("tag-secret-untagged");
        String secret = "tag-secret-untagged-" + suffix();
        String token = UUID.randomUUID().toString();
        admin("secretsmanager").header("X-Amz-Target", "secretsmanager.CreateSecret")
                .contentType("application/x-amz-json-1.1")
                .body("{\"Name\":\"" + secret + "\",\"SecretString\":\"x\",\"ClientRequestToken\":\"" + token + "\"}")
                .post("/").then().statusCode(200);
        cleanup.register(() -> admin("secretsmanager").header("X-Amz-Target", "secretsmanager.DeleteSecret")
                .contentType("application/x-amz-json-1.1")
                .body("{\"SecretId\":\"" + secret + "\",\"ForceDeleteWithoutRecovery\":true}").post("/"));
        user.policy(allow("secretsmanager:CreateSecret") + ","
                + allowTagged("secretsmanager:TagResource", "aws:ResourceTag/team", "blue"));

        Response again = user.json("secretsmanager", "secretsmanager.CreateSecret", "1.1")
                .body("{\"Name\":\"" + secret + "\",\"SecretString\":\"x\",\"ClientRequestToken\":\"" + token
                        + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}").post("/");
        refusedJson(again.then(), "secretsmanager:TagResource");
    }

    private static Response createRole(User user, String role, String team) {
        return user.query("iam", "CreateRole").formParam("RoleName", role)
                .formParam("AssumeRolePolicyDocument", TRUST).formParam("Tags.member.1.Key", "team")
                .formParam("Tags.member.1.Value", team).post("/");
    }

    private static Response createSecret(User user, String name, String team) {
        return user.json("secretsmanager", "secretsmanager.CreateSecret", "1.1")
                .body("{\"Name\":\"" + name + "\",\"SecretString\":\"x\",\"Tags\":[{\"Key\":\"team\","
                        + "\"Value\":\"" + team + "\"}]}").post("/");
    }

    private static String allowTagged(String action, String key, String value) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}}";
    }

    @Test
    void aFunctionCreatedWithTagsNeedsTagResourceOverItsRestRoute() {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "tag-fn-" + suffix(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}");
        User user = user("tag-function");
        String name = "tag-fn-" + suffix();
        String body = """
                {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler","Role":"%s",
                 "Tags":{"team":"blue"}}""".formatted(name, role);
        String passRole = "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"" + role + "\"}";

        user.policy(allow("lambda:CreateFunction") + "," + passRole);
        refusedRest(user.rest("lambda").body(body).post("/2015-03-31/functions").then(), "lambda:TagResource");

        user.policy(allow("lambda:CreateFunction") + "," + passRole + "," + allow("lambda:TagResource"));
        user.rest("lambda").body(body).post("/2015-03-31/functions").then().statusCode(201);
        cleanup.register(() -> admin("lambda").contentType("application/json")
                .delete("/2015-03-31/functions/{name}", name));
    }

    /** A function's tags are checked on the function its body names, as its own action is. */
    @Test
    void aFunctionsTagsAreCheckedOnTheFunctionItCreates() {
        String role = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", "tag-fn-" + suffix(),
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"}]}");
        User user = user("tag-function-scoped");
        String name = "tag-fn-" + suffix();
        String function = "arn:aws:lambda:us-east-1:" + ACCOUNT + ":function:" + name;
        user.policy(allow("lambda:CreateFunction") + ",{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\","
                + "\"Resource\":\"" + role + "\"},{\"Effect\":\"Allow\",\"Action\":\"lambda:TagResource\","
                + "\"Resource\":\"" + function + "\"},{\"Effect\":\"Deny\",\"Action\":\"lambda:CreateFunction\","
                + "\"Resource\":\"" + function + "-denied\"}");
        refusedRest(user.rest("lambda").body(function(name + "-other", role)).post("/2015-03-31/functions").then(),
                "lambda:TagResource");
        refusedRest(user.rest("lambda").body(function(name + "-denied", role)).post("/2015-03-31/functions").then(),
                "lambda:CreateFunction");
        user.rest("lambda").body(function(name, role)).post("/2015-03-31/functions").then().statusCode(201);
        cleanup.register(() -> admin("lambda").contentType("application/json")
                .delete("/2015-03-31/functions/{name}", name));
    }

    /**
     * An analyzer created with tags needs {@code access-analyzer:TagResource} on the analyzer its body names, and
     * {@code CreateAnalyzer} is checked with the tags it carries; one created with none needs {@code CreateAnalyzer}
     * alone.
     */
    @Test
    void anAnalyzerCreatedWithTagsNeedsTagResourceOnTheAnalyzer() {
        User user = user("tag-analyzer");
        String name = "tag-analyzer-" + suffix();
        String tagResource = "{\"Effect\":\"Allow\",\"Action\":\"access-analyzer:TagResource\",\"Resource\":"
                + "\"arn:aws:access-analyzer:us-east-1:" + ACCOUNT + ":analyzer/" + name + "\"}";
        user.policy(allow("access-analyzer:CreateAnalyzer"));
        refusedRest(user.rest("access-analyzer").body(analyzer(name, "blue")).put("/analyzer").then(),
                "access-analyzer:TagResource");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"access-analyzer:CreateAnalyzer\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + tagResource);
        refusedRest(user.rest("access-analyzer").body(analyzer(name, "red")).put("/analyzer").then(),
                "access-analyzer:CreateAnalyzer");
        refusedRest(user.rest("access-analyzer").body(analyzer(name + "-other", "blue")).put("/analyzer").then(),
                "access-analyzer:TagResource");
        user.rest("access-analyzer").body(analyzer(name, "blue")).put("/analyzer").then().statusCode(200);
        cleanup.register(() -> admin("access-analyzer").delete("/analyzer/{name}", name));
        admin("access-analyzer").get("/analyzer/{name}", name).then().statusCode(200)
                .body("analyzer.tags.team", equalTo("blue"));

        user.policy(allow("access-analyzer:CreateAnalyzer"));
        user.rest("access-analyzer").body(analyzer(name + "-untagged", null)).put("/analyzer").then().statusCode(200);
        cleanup.register(() -> admin("access-analyzer").delete("/analyzer/{name}", name + "-untagged"));
    }

    /**
     * IoT's CreateTopicRule sends a rule's tags in the {@code x-amz-tagging} header, "For URI Request parameters use
     * format: ...key1=value1&key2=value2...": a rule created with them needs {@code iot:TagResource} too, and
     * {@code CreateTopicRule} is checked with them, past S3's 10 as well, since IoT takes up to 50 on a resource.
     */
    @Test
    void aTopicRuleCreatedWithTagsInItsHeaderNeedsTagResourceAndIsCheckedWithThem() {
        User user = user("tag-topic-rule");
        String name = "tagRule_" + suffix();
        String rule = "{\"topicRulePayload\":{\"sql\":\"SELECT * FROM 'iam/tagged'\",\"actions\":[]}}";
        String eleven = UrlEncodedTagSets.header(UrlEncodedTagSets.numbered(Map.of("team", "blue"), 10));
        user.policy(allow("iot:CreateTopicRule"));
        refusedRest(user.rest("iot").header("x-amz-tagging", "team=blue").body(rule).post("/rules/" + name).then(),
                "iot:TagResource");

        user.policy(allow("iot:CreateTopicRule") + "," + allow("iot:TagResource") + ","
                + denyTeam("iot:CreateTopicRule", "red"));
        refusedRest(user.rest("iot").header("x-amz-tagging", "k=v&team=red").body(rule).post("/rules/" + name).then(),
                "iot:CreateTopicRule");
        user.rest("iot").header("x-amz-tagging", eleven).body(rule).post("/rules/" + name).then()
                .statusCode(200);
        cleanup.register(() -> admin("iot").delete("/rules/" + name));
        admin("iot").queryParam("resourceArn", "arn:aws:iot:us-east-1:" + ACCOUNT + ":rule/" + name).get("/tags")
                .then().statusCode(200).body("tags.size()", equalTo(11));

        user.policy(allow("iot:CreateTopicRule"));
        user.rest("iot").body(rule).post("/rules/" + name + "_untagged").then().statusCode(200);
        cleanup.register(() -> admin("iot").delete("/rules/" + name + "_untagged"));
    }

    /**
     * A domain created with tags needs {@code es:AddTags} on the domain its body names, in both OpenSearch API
     * versions, as the OpenSearch Service developer guide's policy for creating a domain only with a tag grants
     * {@code es:CreateDomain} and {@code es:AddTags}; the create's own action is checked with the tags it carries,
     * and one created with none needs that action alone.
     */
    @ParameterizedTest
    @CsvSource({"/2021-01-01/opensearch/domain, es:CreateDomain",
            "/2015-01-01/es/domain, es:CreateElasticsearchDomain"})
    void aDomainCreatedWithTagsNeedsAddTagsOnTheDomain(String path, String create) {
        User user = user("tag-domain");
        String name = "tag-os-" + suffix();
        String arn = "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + name;
        String addTags = "{\"Effect\":\"Allow\",\"Action\":\"es:AddTags\",\"Resource\":\"" + arn + "\"}";
        user.policy(allow(create));
        refusedRest(user.rest("es").body(domain(name, "blue")).post(path).then(), "es:AddTags");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"" + create + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}," + addTags);
        refusedRest(user.rest("es").body(domain(name, "red")).post(path).then(), create);
        refusedRest(user.rest("es").body(domain(name + "-other", "blue")).post(path).then(), "es:AddTags");
        user.rest("es").body(domain(name, "blue")).post(path).then().statusCode(200);
        cleanup.register(() -> admin("es").delete(path + "/{name}", name));
        admin("es").queryParam("arn", arn).get("/2021-01-01/tags/").then().statusCode(200)
                .body("TagList.find { it.Key == 'team' }.Value", equalTo("blue"));

        user.policy(allow(create));
        user.rest("es").body(domain(name + "-bare", null)).post(path).then().statusCode(200);
        cleanup.register(() -> admin("es").delete(path + "/{name}", name + "-bare"));
    }

    /**
     * OpenSearch refuses a {@code TagList} that is not as its model has it, before it changes anything, so no reading
     * of one can differ from the tags a domain gets: under every grant and a deny on {@code team=red}, none of these
     * creates a domain. A tag of the denied key with no value after it is refused by the deny, as every value a request
     * gives a key is checked. An object whose structure's key is also its member's name is refused by the deny, its
     * structure read as a tag. {@code AddTags} shares the reader, and tags at the model's limits are kept.
     */
    @ParameterizedTest
    @CsvSource({"/2021-01-01/opensearch/domain, es:CreateDomain",
            "/2015-01-01/es/domain, es:CreateElasticsearchDomain"})
    void aDomainIsNotCreatedWithATagListItsModelDoesNotAllow(String path, String create) {
        User user = user("tag-domain-shapes");
        String name = "tag-os-" + suffix();
        String arn = "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/" + name;
        String red = "{\"Key\":\"team\",\"Value\":\"red\"}";
        String inObject = "{\"team\":" + red + "}";
        user.policy(allow(create));
        refusedRest(user.rest("es").body(domainWithTagList(name, inObject)).post(path).then(), "es:AddTags");

        user.policy(allow(create) + "," + allow("es:AddTags") + ",{\"Effect\":\"Deny\",\"Action\":\"es:AddTags\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}}");
        refusedRest(user.rest("es").body(domainWithTagList(name, "[" + red + "]")).post(path).then(), "es:AddTags");
        refusedRest(user.rest("es").body(domainWithTagList(name, inObject)).post(path).then(), "es:AddTags");
        for (String tagList : List.of("[" + red + ",{\"Key\":\"team\"}]",
                "[" + red + ",{\"Key\":\"team\",\"Value\":null}]")) {
            refusedRest(user.rest("es").body(domainWithTagList(name, tagList)).post(path).then(), "es:AddTags");
            admin("es").get("/2021-01-01/opensearch/domain/{name}", name).then().statusCode(409);
        }
        for (String tagList : List.of("[{\"Value\":\"blue\"}]",
                "[{\"Key\":\"\",\"Value\":\"blue\"}]", "[{\"Key\":123,\"Value\":\"blue\"}]",
                "[{\"Key\":\"team\",\"Value\":{\"a\":1}}]", "[\"team\"]",
                "[{\"Key\":\"" + "k".repeat(129) + "\",\"Value\":\"blue\"}]",
                "[{\"Key\":\"team\",\"Value\":\"" + "v".repeat(257) + "\"}]")) {
            user.rest("es").body(domainWithTagList(name, tagList)).post(path).then().statusCode(400);
            admin("es").get("/2021-01-01/opensearch/domain/{name}", name).then().statusCode(409);
        }

        String longest = "k".repeat(128);
        user.rest("es").body(domainWithTagList(name, "[{\"Key\":\"team\",\"Value\":\"\"},{\"Key\":\"" + longest
                + "\",\"Value\":\"" + "v".repeat(256) + "\"}]")).post(path).then().statusCode(200);
        cleanup.register(() -> admin("es").delete(path + "/{name}", name));
        admin("es").contentType("application/json").body("{\"ARN\":\"" + arn + "\",\"TagList\":[{\"Key\":\"team\"}]}")
                .post("/2021-01-01/tags").then().statusCode(400);
        admin("es").queryParam("arn", arn).get("/2021-01-01/tags/").then().statusCode(200)
                .body("TagList.find { it.Key == 'team' }.Value", equalTo(""))
                .body("TagList.size()", equalTo(2));
    }

    /** CodeDeploy's modeled tags need TagResource and are visible to the create's own condition keys. */
    @Test
    void anApplicationsTagsNeedTagResource() {
        User user = user("tag-application");
        String application = "tag-app-" + suffix();
        String create = "{\"applicationName\":\"" + application + "\",\"tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]}";
        user.policy(allow("codedeploy:CreateApplication"));
        refusedJson(user.json("codedeploy", "CodeDeploy_20141006.CreateApplication", "1.1").body(create).post("/").then(),
                "codedeploy:TagResource");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"codedeploy:CreateApplication\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}}," + allow("codedeploy:TagResource"));
        user.json("codedeploy", "CodeDeploy_20141006.CreateApplication", "1.1").body(create).post("/").then()
                .statusCode(200);
        cleanup.register(() -> admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.DeleteApplication")
                .contentType("application/x-amz-json-1.1").body("{\"applicationName\":\"" + application + "\"}").post("/"));
        cleanup.register(() -> admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.UntagResource")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ResourceArn\":\"arn:aws:codedeploy:us-east-1:000000000000:application:" + application
                        + "\",\"TagKeys\":[\"team\"]}").post("/"));
    }

    @Test
    void aDeploymentGroupsTagsNeedTagResource() {
        User user = user("tag-deployment-group");
        String application = "tag-group-app-" + suffix();
        String group = "tag-group-" + suffix();
        String groupArn = "arn:aws:codedeploy:us-east-1:000000000000:deploymentgroup:"
                + application + "/" + group;
        cleanup.register(() -> admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.DeleteApplication")
                .contentType("application/x-amz-json-1.1").body("{\"applicationName\":\"" + application + "\"}").post("/"));
        admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.CreateApplication")
                .contentType("application/x-amz-json-1.1")
                .body("{\"applicationName\":\"" + application + "\"}").post("/").then().statusCode(200);

        cleanup.register(() -> admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.DeleteDeploymentGroup")
                .contentType("application/x-amz-json-1.1")
                .body("{\"applicationName\":\"" + application + "\",\"deploymentGroupName\":\"" + group + "\"}")
                .post("/"));
        cleanup.register(() -> admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.UntagResource")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ResourceArn\":\"" + groupArn + "\",\"TagKeys\":[\"team\"]}").post("/"));
        String create = """
                {"applicationName":"%s","deploymentGroupName":"%s",
                 "serviceRoleArn":"arn:aws:iam::000000000000:role/codedeploy",
                 "tags":[{"Key":"team","Value":"red"}]}
                """.formatted(application, group);
        user.policy(allow("codedeploy:CreateDeploymentGroup") + "," + allow("iam:PassRole"));
        refusedJson(user.json("codedeploy", "CodeDeploy_20141006.CreateDeploymentGroup", "1.1")
                .body(create).post("/").then(), "codedeploy:TagResource");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"codedeploy:CreateDeploymentGroup\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"red\"}}},"
                + allow("codedeploy:TagResource") + "," + allow("iam:PassRole"));
        user.json("codedeploy", "CodeDeploy_20141006.CreateDeploymentGroup", "1.1")
                .body(create).post("/").then().statusCode(200);
        admin("codedeploy").header("X-Amz-Target", "CodeDeploy_20141006.ListTagsForResource")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ResourceArn\":\"" + groupArn + "\"}").post("/").then().statusCode(200)
                .body("Tags.find { it.Key == 'team' }.Value", equalTo("red"));
    }

    @Test
    void anAlarmPutWithTagsOverCborNeedsTagResource() throws IOException {
        User user = user("tag-alarm");
        String alarm = "tag-alarm-" + suffix();
        byte[] body = CBOR_MAPPER.writeValueAsBytes(Map.of("AlarmName", alarm, "MetricName", "Errors",
                "Namespace", "Tag/OnCreate", "Statistic", "Sum", "Period", 60, "EvaluationPeriods", 1,
                "Threshold", 1.0, "ComparisonOperator", "GreaterThanThreshold",
                "Tags", List.of(Map.of("Key", "team", "Value", "blue"))));

        user.policy(allow("cloudwatch:PutMetricAlarm"));
        Response denied = user.cbor("monitoring").body(body)
                .post("/service/GraniteServiceVersion20100801/operation/PutMetricAlarm");
        JsonNode error = CBOR_MAPPER.readTree(denied.then().statusCode(403).extract().asByteArray());
        assertTrue(error.path("message").asString().contains("cloudwatch:TagResource"), error.toString());

        user.policy(allow("cloudwatch:PutMetricAlarm") + "," + allow("cloudwatch:TagResource"));
        user.cbor("monitoring").body(body).post("/service/GraniteServiceVersion20100801/operation/PutMetricAlarm")
                .then().statusCode(200);
        cleanup.register(() -> admin("monitoring").formParam("Action", "DeleteAlarms")
                .formParam("AlarmNames.member.1", alarm).post("/"));
    }

    private static String function(String name, String role) {
        return """
                {"FunctionName":"%s","Runtime":"nodejs20.x","Handler":"index.handler","Role":"%s",
                 "Tags":{"team":"blue"}}""".formatted(name, role);
    }

    /** A {@code CreateKey} body whose {@code Tags} is an object, its one member named as its structure's key. */
    private static String keyTaggedByObject(String team) {
        return "{\"Tags\":{\"team\":{\"TagKey\":\"team\",\"TagValue\":\"" + team + "\"}}}";
    }

    /**
     * A hub enabled with tags needs {@code securityhub:TagResource} on the hub, {@code hub/default} in the Region the
     * request is signed for, and {@code EnableSecurityHub} is checked with the tags it carries; one enabled with none
     * needs {@code EnableSecurityHub} alone. Each enable is in a Region of its own, as a hub is enabled once.
     */
    @Test
    void aHubEnabledWithTagsNeedsTagResourceOnTheHub() {
        User user = user("tag-hub");
        String region = "ap-southeast-2";
        String hub = "arn:aws:securityhub:" + region + ":" + ACCOUNT + ":hub/default";
        user.policy(allow("securityhub:EnableSecurityHub"));
        refusedRest(user.rest("securityhub", region).body(hub("blue")).post("/accounts").then(),
                "securityhub:TagResource");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"securityhub:EnableSecurityHub\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}},"
                + "{\"Effect\":\"Allow\",\"Action\":\"securityhub:TagResource\",\"Resource\":\"" + hub + "\"}");
        refusedRest(user.rest("securityhub", region).body(hub("red")).post("/accounts").then(),
                "securityhub:EnableSecurityHub");
        refusedRest(user.rest("securityhub", "ap-northeast-3").body(hub("blue")).post("/accounts").then(),
                "securityhub:TagResource");
        user.rest("securityhub", region).body(hub("blue")).post("/accounts").then().statusCode(200);
        admin("securityhub", region).get("/tags/{arn}", hub).then().statusCode(200).body("Tags.team", equalTo("blue"));

        user.policy(allow("securityhub:EnableSecurityHub"));
        user.rest("securityhub", "ap-southeast-1").body(hub(null)).post("/accounts").then().statusCode(200);
    }

    /**
     * A detector created with tags needs {@code guardduty:TagResource}, on {@code *} as the detector's id is one
     * GuardDuty mints, and {@code CreateDetector} is checked with the tags it carries; one created with none needs
     * {@code CreateDetector} alone.
     */
    @Test
    void aDetectorCreatedWithTagsNeedsTagResource() {
        User user = user("tag-detector");
        String region = "ap-southeast-2";
        user.policy(allow("guardduty:CreateDetector"));
        refusedRest(user.rest("guardduty", region).body(detector("blue")).post("/detector").then(),
                "guardduty:TagResource");

        user.policy("{\"Effect\":\"Allow\",\"Action\":\"guardduty:CreateDetector\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}},"
                + allow("guardduty:TagResource"));
        refusedRest(user.rest("guardduty", region).body(detector("red")).post("/detector").then(),
                "guardduty:CreateDetector");
        String tagged = user.rest("guardduty", region).body(detector("blue")).post("/detector").then().statusCode(200)
                .extract().path("detectorId");
        cleanup.register(() -> admin("guardduty", region).delete("/detector/{id}", tagged));
        admin("guardduty", region).get("/detector/{id}", tagged).then().statusCode(200)
                .body("tags.team", equalTo("blue"));
        admin("guardduty", region).delete("/detector/{id}", tagged).then().statusCode(200);

        user.policy(allow("guardduty:CreateDetector"));
        String untagged = user.rest("guardduty", region).body(detector(null)).post("/detector").then()
                .statusCode(200).extract().path("detectorId");
        cleanup.register(() -> admin("guardduty", region).delete("/detector/{id}", untagged));
    }

    /**
     * Batch checks {@code batch:SetCapacityTags} for a compute environment's {@code computeResources.capacityTags}
     * alone, "whenever a CreateComputeEnvironment or UpdateComputeEnvironment request includes capacityTags", and
     * {@code batch:TagResource} for the compute environment's own {@code tags}: a deny on one never refuses the
     * other's tags, a request including empty capacity tags is checked too, and a request carrying none needs no
     * {@code batch:SetCapacityTags}.
     */
    @Test
    void capacityTagsNeedSetCapacityTagsAloneAndTheComputeEnvironmentsTagsTagResource() {
        User user = user("tag-capacity");
        user.policy(allow("batch:*") + "," + denyTeam("batch:SetCapacityTags", "red") + ","
                + denyTeam("batch:TagResource", "green"));
        String name = "tag-capacity-" + suffix();
        cleanup.register(() -> deleteComputeEnvironment(name));

        refusedRest(user.rest("batch").body(computeEnvironment(name, "red", "blue"))
                .post("/v1/createcomputeenvironment").then(), "batch:SetCapacityTags");
        refusedRest(user.rest("batch").body(computeEnvironment(name, "blue", "green"))
                .post("/v1/createcomputeenvironment").then(), "batch:TagResource");
        refusedRest(user.rest("batch").body("{\"computeEnvironment\":\"" + name + "\",\"computeResources\":"
                + "{\"capacityTags\":{\"team\":\"red\"}}}").post("/v1/updatecomputeenvironment").then(),
                "batch:SetCapacityTags");
        // Capacity tags a TagResource deny names, and tags a SetCapacityTags deny names, are not theirs.
        user.rest("batch").body(computeEnvironment(name, "green", "red")).post("/v1/createcomputeenvironment").then()
                .statusCode(200).body("computeEnvironmentName", equalTo(name));

        user.policy(allow("batch:*") + ",{\"Effect\":\"Deny\",\"Action\":\"batch:SetCapacityTags\","
                + "\"Resource\":\"*\"}");
        refusedRest(user.rest("batch").body("{\"computeEnvironment\":\"" + name + "\",\"computeResources\":"
                + "{\"capacityTags\":{}}}").post("/v1/updatecomputeenvironment").then(), "batch:SetCapacityTags");
        refusedRest(user.rest("batch").body("{\"computeEnvironmentName\":\"" + name + "-empty\",\"type\":"
                + "\"UNMANAGED\",\"computeResources\":{\"capacityTags\":{}}}").post("/v1/createcomputeenvironment")
                .then(), "batch:SetCapacityTags");
        user.rest("batch").body("{\"computeEnvironment\":\"" + name + "\",\"computeResources\":{\"maxvCpus\":4}}")
                .post("/v1/updatecomputeenvironment").then().statusCode(200);
        admin("batch").contentType("application/json").body("{\"computeEnvironments\":[\"" + name + "\"]}")
                .post("/v1/describecomputeenvironments").then().statusCode(200)
                .body("computeEnvironments[0].computeResources.capacityTags.team", equalTo("green"))
                .body("computeEnvironments[0].tags.team", equalTo("red"));

        user.policy(allow("batch:CreateComputeEnvironment") + "," + allow("batch:TagResource"));
        cleanup.register(() -> deleteComputeEnvironment(name + "-plain"));
        user.rest("batch").body("{\"computeEnvironmentName\":\"" + name + "-plain\",\"type\":\"UNMANAGED\","
                + "\"state\":\"DISABLED\",\"tags\":{\"team\":\"blue\"}}").post("/v1/createcomputeenvironment")
                .then().statusCode(200).body("computeEnvironmentName", equalTo(name + "-plain"));
    }

    /**
     * QuickSight, AWS Marketplace and Service Catalog are read too: a dashboard's tags need
     * {@code quicksight:TagResource}, a change set's {@code ChangeSetTags} {@code aws-marketplace:TagResource}, and
     * a portfolio update's {@code AddTags} and {@code RemoveTags} go to its own action, as the request's tags and the
     * keys of the tags it removes. A refused update leaves the portfolio's tags as they were.
     */
    @Test
    void dashboardsChangeSetsAndPortfolioUpdatesAreCheckedWithTheirTags() {
        User user = user("tag-catalogs");
        user.policy(allow("quicksight:*") + "," + allow("aws-marketplace:*") + "," + allow("servicecatalog:*") + ","
                + denyTeam("quicksight:TagResource", "red") + "," + denyTeam("aws-marketplace:TagResource", "red")
                + "," + denyTeam("servicecatalog:UpdatePortfolio", "red") + ",{\"Effect\":\"Deny\","
                + "\"Action\":\"servicecatalog:UpdatePortfolio\",\"Resource\":\"*\","
                + "\"Condition\":{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}");
        String dashboard = "tag-dashboard-" + suffix();
        cleanup.register(() -> admin("quicksight").delete("/accounts/" + ACCOUNT + "/dashboards/" + dashboard));

        // QuickSight's model sends AccessDeniedException as a 401.
        user.rest("quicksight").body(dashboard(dashboard, "red"))
                .post("/accounts/" + ACCOUNT + "/dashboards/" + dashboard).then().statusCode(401)
                .body(containsString("not authorized to perform: quicksight:TagResource"));
        user.rest("quicksight").body(dashboard(dashboard, "blue"))
                .post("/accounts/" + ACCOUNT + "/dashboards/" + dashboard).then().statusCode(202)
                .body("DashboardId", equalTo(dashboard));

        refusedRest(user.rest("aws-marketplace").body(changeSet("red")).post("/StartChangeSet").then(),
                "aws-marketplace:TagResource");
        user.rest("aws-marketplace").body(changeSet("blue")).post("/StartChangeSet").then().statusCode(200)
                .body("ChangeSetId", notNullValue());

        String portfolio = admin("servicecatalog").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWS242ServiceCatalogService.CreatePortfolio")
                .body("{\"DisplayName\":\"tagged\",\"ProviderName\":\"floci\",\"Tags\":[{\"Key\":\"owner\","
                        + "\"Value\":\"ops\"},{\"Key\":\"env\",\"Value\":\"dev\"}]}")
                .post("/").then().statusCode(200).extract().path("PortfolioDetail.Id");
        cleanup.register(() -> admin("servicecatalog").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWS242ServiceCatalogService.DeletePortfolio")
                .body("{\"Id\":\"" + portfolio + "\"}").post("/"));
        refusedJson(user.json("servicecatalog", "AWS242ServiceCatalogService.UpdatePortfolio", "1.1")
                .body("{\"Id\":\"" + portfolio + "\",\"AddTags\":[{\"Key\":\"team\",\"Value\":\"red\"}]}")
                .post("/").then(), "servicecatalog:UpdatePortfolio");
        refusedJson(user.json("servicecatalog", "AWS242ServiceCatalogService.UpdatePortfolio", "1.1")
                .body("{\"Id\":\"" + portfolio + "\",\"RemoveTags\":[\"owner\"]}").post("/").then(),
                "servicecatalog:UpdatePortfolio");
        user.json("servicecatalog", "AWS242ServiceCatalogService.UpdatePortfolio", "1.1")
                .body("{\"Id\":\"" + portfolio + "\",\"AddTags\":[{\"Key\":\"team\",\"Value\":\"blue\"}],"
                        + "\"RemoveTags\":[\"env\"]}").post("/").then().statusCode(200)
                .body("Tags.Key", contains("owner", "team"));
        admin("servicecatalog").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWS242ServiceCatalogService.DescribePortfolio")
                .body("{\"Id\":\"" + portfolio + "\"}").post("/").then().statusCode(200)
                .body("Tags.Key", contains("owner", "team")).body("Tags.Value", contains("ops", "blue"));
    }

    /**
     * A create's tags are checked on what its tagging action takes of what it makes. Batch's RegisterJobDefinition
     * makes a job definition, while {@code batch:TagResource} takes the revision it registers,
     * {@code job-definition/<name>:<revision>}; Marketplace's StartChangeSet makes a change set, on which
     * {@code aws-marketplace:TagResource} is checked for its {@code ChangeSetTags}, not on the entity it changes. So an
     * allow and a deny written for those resources each hold.
     */
    @Test
    void aCreatesTagsAreCheckedOnTheRevisionOrChangeSetItMakes() {
        User user = user("tag-made");
        String definition = "tag-definition-" + suffix();
        String revisions = "arn:aws:batch:*:*:job-definition/" + definition + ":*";
        String register = "{\"jobDefinitionName\":\"" + definition + "\",\"type\":\"container\","
                + "\"containerProperties\":{\"image\":\"busybox\",\"vcpus\":1,\"memory\":128},"
                + "\"tags\":{\"team\":\"blue\"}}";
        cleanup.register(() -> admin("batch").contentType("application/json")
                .body("{\"jobDefinition\":\"" + definition + ":1\"}").post("/v1/deregisterjobdefinition"));
        user.policy(allow("batch:*") + "," + on("Deny", "batch:TagResource", revisions));
        refusedRest(user.rest("batch").body(register).post("/v1/registerjobdefinition").then(), "batch:TagResource");
        user.policy(allow("batch:RegisterJobDefinition") + "," + on("Allow", "batch:TagResource", revisions));
        user.rest("batch").body(register).post("/v1/registerjobdefinition").then().statusCode(200)
                .body("revision", equalTo(1));

        String changeSets = "arn:aws:aws-marketplace:*:*:AWSMarketplace/ChangeSet/*";
        user.policy(allow("aws-marketplace:*") + "," + on("Deny", "aws-marketplace:TagResource", changeSets));
        refusedRest(user.rest("aws-marketplace").body(changeSet("blue")).post("/StartChangeSet").then(),
                "aws-marketplace:TagResource");
        user.policy(allow("aws-marketplace:StartChangeSet") + ","
                + on("Allow", "aws-marketplace:TagResource", changeSets));
        user.rest("aws-marketplace").body(changeSet("blue")).post("/StartChangeSet").then().statusCode(200)
                .body("ChangeSetId", notNullValue());
    }

    /**
     * CloudFront and Route 53 send tags in an XML body. A CloudFront create carries them at {@code Tags/Items/Tag},
     * checked with {@code cloudfront:TagResource}; its TagResource sends the {@code Tags} as the body and its
     * UntagResource the {@code TagKeys}; Route 53's ChangeTagsForResource adds {@code AddTags} and removes
     * {@code RemoveTagKeys}, checked with its own action. Their handlers apply a {@code Tag} wherever the body holds
     * one, a key given again keeping its last value, so a {@code Tag} outside {@code Tags} is checked too.
     */
    @Test
    void cloudFrontAndRoute53RequestsAreCheckedWithTheTagsOfTheirXmlBodies() {
        User user = user("tag-xml");
        String ownerKey = ",{\"Effect\":\"Deny\",\"Action\":\"%s\",\"Resource\":\"*\",\"Condition\":"
                + "{\"ForAnyValue:StringEquals\":{\"aws:TagKeys\":[\"owner\"]}}}";
        user.policy(allow("cloudfront:*") + "," + allow("route53:*") + "," + denyTeam("cloudfront:TagResource", "red")
                + "," + denyTeam("route53:ChangeTagsForResource", "red")
                + ownerKey.formatted("cloudfront:UntagResource") + ownerKey.formatted("route53:ChangeTagsForResource"));

        String store = "tag-kvs-" + suffix();
        refused(user.xml("cloudfront").body(keyValueStore(store, "<Tags><Items>" + tag("team", "red") + "</Items>"
                + "</Tags>")).post("/2020-05-31/key-value-store").then(), "cloudfront:TagResource");
        refused(user.xml("cloudfront").body(keyValueStore(store, "<Tags><Items>" + tag("team", "blue")
                + "</Items></Tags>" + tag("team", "red"))).post("/2020-05-31/key-value-store").then(),
                "cloudfront:TagResource");
        Response created = user.xml("cloudfront").body(keyValueStore(store, "<Tags><Items>" + tag("team", "blue")
                + tag("owner", "ops") + "</Items></Tags>")).post("/2020-05-31/key-value-store");
        created.then().statusCode(201);
        String etag = created.header("ETag");
        cleanup.register(() -> admin("cloudfront").header("If-Match", etag)
                .delete("/2020-05-31/key-value-store/" + store).then().statusCode(204));
        String arn = created.xmlPath().getString("KeyValueStore.ARN");

        refused(user.xml("cloudfront").queryParam("Operation", "Tag").queryParam("Resource", arn)
                .body("<Tags xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Items>" + tag("team", "red") + "</Items></Tags>")
                .post("/2020-05-31/tagging").then(), "cloudfront:TagResource");
        user.xml("cloudfront").queryParam("Operation", "Tag").queryParam("Resource", arn)
                .body("<Tags xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Items>" + tag("env", "dev") + "</Items></Tags>")
                .post("/2020-05-31/tagging").then().statusCode(204);
        refused(user.xml("cloudfront").queryParam("Operation", "Untag").queryParam("Resource", arn)
                .body("<TagKeys xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Items><Key>owner</Key></Items></TagKeys>")
                .post("/2020-05-31/tagging").then(), "cloudfront:UntagResource");
        user.xml("cloudfront").queryParam("Operation", "Untag").queryParam("Resource", arn)
                .body("<TagKeys xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Items><Key>env</Key></Items></TagKeys>")
                .post("/2020-05-31/tagging").then().statusCode(204);
        admin("cloudfront").queryParam("Resource", arn).get("/2020-05-31/tagging").then().statusCode(200)
                .body(containsString("<Key>team</Key>")).body(containsString("<Key>owner</Key>"))
                .body(not(containsString("<Key>env</Key>")));

        String tags = hostedZoneTags();
        refused(user.xml("route53").body(changeTags("<AddTags>" + tag("team", "red") + "</AddTags>")).post(tags)
                .then(), "route53:ChangeTagsForResource");
        refused(user.xml("route53").body(changeTags(tag("team", "red"))).post(tags).then(),
                "route53:ChangeTagsForResource");
        refused(user.xml("route53").body(changeTags("<RemoveTagKeys><Key>owner</Key></RemoveTagKeys>")).post(tags)
                .then(), "route53:ChangeTagsForResource");
        user.xml("route53").body(changeTags("<AddTags>" + tag("team", "blue") + "</AddTags>")).post(tags).then()
                .statusCode(200);
        admin("route53").get(tags).then().statusCode(200).body(containsString("<Key>team</Key>"))
                .body(containsString("<Value>blue</Value>"));
    }

    /**
     * S3's CreateBucket carries the tags it applies to the bucket in its {@code CreateBucketConfiguration}, and
     * {@code s3:CreateBucket} takes {@code aws:RequestTag/<key>} and {@code aws:TagKeys}: it is checked with them, and
     * the tags it applies are the ones checked, a tag giving its value twice keeping the later one.
     */
    @Test
    void aBucketCreatedWithTagsIsCheckedWithThem() {
        User user = user("tag-bucket");
        user.policy(allow("s3:*") + "," + denyTeam("s3:CreateBucket", "red"));
        String bucket = "tag-bucket-" + suffix();
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ADMIN, "s3"), bucket));

        refused(user.xml("s3").body(bucketConfiguration(tag("team", "red"))).put("/" + bucket).then(),
                "s3:CreateBucket");
        admin("s3").head("/" + bucket).then().statusCode(404);
        user.xml("s3").body(bucketConfiguration(tag("team", "blue"))).put("/" + bucket).then().statusCode(200);
        admin("s3").get("/" + bucket + "?tagging").then().statusCode(200).body(containsString("<Key>team</Key>"))
                .body(containsString("<Value>blue</Value>"));

        String twice = "tag-bucket-twice-" + suffix();
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ADMIN, "s3"), twice));
        String teamTwice = "<Tag><Key>team</Key><Value>%s</Value><Value>%s</Value></Tag>";
        refused(user.xml("s3").body(bucketConfiguration(teamTwice.formatted("blue", "red"))).put("/" + twice).then(),
                "s3:CreateBucket");
        user.xml("s3").body(bucketConfiguration(teamTwice.formatted("red", "blue"))).put("/" + twice).then()
                .statusCode(200);
        admin("s3").get("/" + twice + "?tagging").then().statusCode(200).body(containsString("<Value>blue</Value>"))
                .body(not(containsString("<Value>red</Value>")));
    }

    /**
     * A bucket created with tags also needs {@code s3:TagResource}, as CreateBucket's API reference says of its
     * {@code Tags}: "You must have the s3:TagResource permission to create a general purpose bucket with tags". One
     * created with none needs {@code s3:CreateBucket} alone.
     */
    @Test
    void aBucketCreatedWithTagsNeedsTagResource() {
        User user = user("tag-bucket-tagging");
        user.policy(allow("s3:CreateBucket"));
        String bucket = "tag-bucket-tagging-" + suffix();
        String plain = "tag-bucket-plain-" + suffix();
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ADMIN, "s3"), bucket));
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(), auth(ADMIN, "s3"), plain));

        refused(user.xml("s3").body(bucketConfiguration(tag("team", "blue"))).put("/" + bucket).then(),
                "s3:TagResource");
        admin("s3").head("/" + bucket).then().statusCode(404);
        user.xml("s3").put("/" + plain).then().statusCode(200);

        user.policy(allow("s3:CreateBucket") + "," + allow("s3:TagResource"));
        user.xml("s3").body(bucketConfiguration(tag("team", "blue"))).put("/" + bucket).then().statusCode(200);
    }

    /**
     * Route 53's ChangeTagsForResource removes the keys inside {@code RemoveTagKeys} alone, so a request adding tags
     * alone removes none, and an allow on the tags it adds lets it through.
     */
    @Test
    void aRoute53RequestAddingTagsAloneIsCheckedWithTheTagsItAdds() {
        User user = user("tag-xml-add");
        user.policy("{\"Effect\":\"Allow\",\"Action\":\"route53:ChangeTagsForResource\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"}}}");
        String tags = hostedZoneTags();
        user.xml("route53").body(changeTags("<AddTags>" + tag("team", "blue") + "</AddTags>")).post(tags).then()
                .statusCode(200);
        refused(user.xml("route53").body(changeTags("<AddTags>" + tag("team", "red") + "</AddTags>")).post(tags)
                .then(), "route53:ChangeTagsForResource");
    }

    /** The tagging path of a hosted zone an administrator creates, deleted after the test. */
    private String hostedZoneTags() {
        String zone = admin("route53").contentType("application/xml").body("<CreateHostedZoneRequest xmlns=\""
                        + ROUTE53_XMLNS + "\"><Name>tag-" + suffix() + ".example.com</Name><CallerReference>"
                        + suffix() + "</CallerReference></CreateHostedZoneRequest>")
                .post("/2013-04-01/hostedzone").then().statusCode(201).extract().xmlPath()
                .getString("CreateHostedZoneResponse.HostedZone.Id").replace("/hostedzone/", "");
        cleanup.register(() -> admin("route53").delete("/2013-04-01/hostedzone/" + zone));
        return "/2013-04-01/tags/hostedzone/" + zone;
    }

    /** A {@code CreateKeyValueStoreRequest} naming the store, with the XML given after its name. */
    private static String keyValueStore(String name, String after) {
        return "<CreateKeyValueStoreRequest xmlns=\"" + CLOUDFRONT_XMLNS + "\"><Name>" + name + "</Name>" + after
                + "</CreateKeyValueStoreRequest>";
    }

    /** A Route 53 {@code ChangeTagsForResourceRequest} holding the XML given. */
    private static String changeTags(String inside) {
        return "<ChangeTagsForResourceRequest xmlns=\"" + ROUTE53_XMLNS + "\">" + inside
                + "</ChangeTagsForResourceRequest>";
    }

    /** A {@code Tag} element of the key and value given. */
    /** A {@code CreateBucketConfiguration} carrying {@code tags}, inside its {@code Tags}. */
    private static String bucketConfiguration(String tags) {
        return "<CreateBucketConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Tags>" + tags
                + "</Tags></CreateBucketConfiguration>";
    }

    private static String tag(String key, String value) {
        return "<Tag><Key>" + key + "</Key><Value>" + value + "</Value></Tag>";
    }

    /** An {@code EnableSecurityHub} body tagging the hub with the {@code team} given, or with no tags. */
    private static String hub(String team) {
        return team == null ? "{\"EnableDefaultStandards\":false}"
                : "{\"EnableDefaultStandards\":false,\"Tags\":{\"team\":\"" + team + "\"}}";
    }

    /** A {@code CreateDetector} body tagging the detector with the {@code team} given, or with no tags. */
    private static String detector(String team) {
        return team == null ? "{\"enable\":true}" : "{\"enable\":true,\"tags\":{\"team\":\"" + team + "\"}}";
    }

    /** A {@code CreateAnalyzer} body tagging the analyzer with the {@code team} given, or with no tags. */
    private static String analyzer(String name, String team) {
        String tags = team == null ? "" : ",\"tags\":{\"team\":\"" + team + "\"}";
        return "{\"analyzerName\":\"" + name + "\",\"type\":\"ORGANIZATION\"" + tags + "}";
    }

    /** A body creating a domain, in either API version, tagged with the {@code team} given, or with no tags. */
    private static String domain(String name, String team) {
        return team == null ? "{\"DomainName\":\"" + name + "\"}"
                : domainWithTagList(name, "[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]");
    }

    private static String domainWithTagList(String name, String tagList) {
        return "{\"DomainName\":\"" + name + "\",\"TagList\":" + tagList + "}";
    }

    private static ValidatableResponse createTopic(User user, String name, Map<String, String> tags) {
        RequestSpecification request = user.query("sns", "CreateTopic").formParam("Name", name);
        int index = 1;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            request = request.formParam("Tags.member." + index + ".Key", tag.getKey())
                    .formParam("Tags.member." + index + ".Value", tag.getValue());
            index++;
        }
        return request.post("/").then();
    }

    /** A deny of {@code action} for a request tagging {@code team} with {@code value}. */
    private static String denyTeam(String action, String value) {
        return "{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"" + value + "\"}}}";
    }

    /**
     * An unmanaged compute environment whose capacity tags and own tags each tag a team, made disabled so the test
     * can delete it.
     */
    private static String computeEnvironment(String name, String capacityTeam, String team) {
        return "{\"computeEnvironmentName\":\"" + name + "\",\"type\":\"UNMANAGED\",\"state\":\"DISABLED\","
                + "\"computeResources\":{\"capacityTags\":{\"team\":\"" + capacityTeam + "\"}},\"tags\":"
                + "{\"team\":\"" + team + "\"}}";
    }

    /** Deletes a compute environment the test made, disabled, as Batch deletes only a disabled one. */
    private static void deleteComputeEnvironment(String name) {
        admin("batch").contentType("application/json").body("{\"computeEnvironment\":\"" + name + "\"}")
                .post("/v1/deletecomputeenvironment").then().statusCode(200);
    }

    private static String dashboard(String id, String team) {
        return "{\"DashboardId\":\"" + id + "\",\"Name\":\"" + id + "\",\"Definition\":"
                + "{\"DataSetIdentifierDeclarations\":[]},\"Tags\":[{\"Key\":\"team\",\"Value\":\"" + team + "\"}]}";
    }

    private static String changeSet(String team) {
        return "{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[{\"ChangeType\":\"CreateProduct\",\"Entity\":"
                + "{\"Type\":\"SaaSProduct@1.0\",\"Identifier\":\"@1\"},\"DetailsDocument\":"
                + "{\"ProductTitle\":\"Tagged\"}}],\"ChangeSetTags\":[{\"Key\":\"team\",\"Value\":\"" + team
                + "\"}]}";
    }

    private static ValidatableResponse createApplication(User user, String name, String team) {
        return user.query("elasticbeanstalk", "CreateApplication").formParam("Version", "2010-12-01")
                .formParam("ApplicationName", name).formParam("Tags.member.1.Key", "team")
                .formParam("Tags.member.1.Value", team).post("/").then();
    }

    private static Response createQueue(User user, String name, String team) {
        return user.query("sqs", "CreateQueue").formParam("QueueName", name)
                .formParam("Tag.1.Key", "team").formParam("Tag.1.Value", team).post("/");
    }

    private static Response runInstances(User user) {
        return runInstances(user, "instance", "blue");
    }

    /** An instance launched with a tag specification for each resource type given, each tagging its team. */
    private static Response runInstances(User user, String... typesAndTeams) {
        return tagSpecifications(user.query("ec2", "RunInstances").formParam("ImageId", IMAGE)
                .formParam("InstanceType", "t3.micro").formParam("MinCount", "1").formParam("MaxCount", "1"),
                typesAndTeams).post("/");
    }

    private static Response createVpc(User user, String... typesAndTeams) {
        return tagSpecifications(user.query("ec2", "CreateVpc").formParam("CidrBlock", "10.20.0.0/16"), typesAndTeams)
                .post("/");
    }

    private static RequestSpecification tagSpecifications(RequestSpecification request, String... typesAndTeams) {
        for (int i = 0; i < typesAndTeams.length; i += 2) {
            String specification = "TagSpecification." + (i / 2 + 1);
            request = request.formParam(specification + ".ResourceType", typesAndTeams[i])
                    .formParam(specification + ".Tag.1.Key", "team")
                    .formParam(specification + ".Tag.1.Value", typesAndTeams[i + 1]);
        }
        return request;
    }

    private void terminateLater(Response launched) {
        String instanceId = launched.then().statusCode(200).extract().xmlPath()
                .getString("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> admin("ec2").formParam("Action", "TerminateInstances")
                .formParam("InstanceId.1", instanceId).post("/"));
    }

    private void deleteRoleLater(String role) {
        cleanup.register(() -> admin("iam").formParam("Action", "DeleteRole").formParam("RoleName", role).post("/"));
    }

    private void deleteQueueLater(Response created) {
        String url = created.then().statusCode(200).extract().xmlPath()
                .getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> admin("sqs").formParam("Action", "DeleteQueue").formParam("QueueUrl", url).post("/"));
    }

    private static String createTagsFor(String createAction) {
        return "{\"Effect\":\"Allow\",\"Action\":\"ec2:CreateTags\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"ec2:CreateAction\":\"" + createAction + "\"}}}";
    }

    /** A Query service refuses with {@code AccessDenied}, a 403, naming the permission that is missing. */
    private static void refused(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString("not authorized to perform: " + written(action)));
    }

    /** A JSON-protocol service refuses with {@code AccessDeniedException}, which those protocols send as a 400, and SQS as a 403. */
    private static void refusedJson(ValidatableResponse response, String action) {
        response.statusCode(action.startsWith("sqs:") ? 403 : 400).body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: " + written(action)));
    }

    private static void refusedRest(ValidatableResponse response, String action) {
        response.statusCode(403).body(containsString("not authorized to perform: " + action))
                .body(not(containsString("iam:PassRole")));
    }

    private static String allow(String action) {
        return on("Allow", action, "*");
    }

    /** A statement of {@code effect} for {@code action} on {@code resource}. */
    private static String on(String effect, String action, String resource) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private User user(String name) {
        String userName = name + "-" + suffix();
        return new User(userName, EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ADMIN, "iam"),
                userName).accessKeyId());
    }

    private static RequestSpecification admin(String service) {
        return given().header("Authorization", auth(ADMIN, service));
    }

    private static RequestSpecification admin(String service, String region) {
        return given().header("Authorization", auth(ADMIN, region, service));
    }

    private static String suffix() {
        return Long.toString(System.nanoTime(), 36);
    }

    /** An IAM user whose one inline policy each test replaces. */
    private record User(String name, String accessKeyId) {

        void policy(String statements) {
            admin("iam").formParam("Action", "PutUserPolicy").formParam("UserName", name)
                    .formParam("PolicyName", "p")
                    .formParam("PolicyDocument", "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}")
                    .post("/").then().statusCode(200);
        }

        RequestSpecification query(String service, String action) {
            return given().header("Authorization", auth(accessKeyId, service)).formParam("Action", action);
        }

        RequestSpecification json(String service, String target, String version) {
            return given().header("Authorization", auth(accessKeyId, service)).header("X-Amz-Target", target)
                    .contentType("application/x-amz-json-" + version);
        }

        RequestSpecification rest(String service) {
            return given().header("Authorization", auth(accessKeyId, service)).contentType("application/json");
        }

        RequestSpecification rest(String service, String region) {
            return given().header("Authorization", auth(accessKeyId, region, service)).contentType("application/json");
        }

        RequestSpecification xml(String service) {
            return given().header("Authorization", auth(accessKeyId, service)).contentType("application/xml");
        }

        RequestSpecification cbor(String service) {
            return given().header("Authorization", auth(accessKeyId, service)).header("smithy-protocol", "rpc-v2-cbor")
                    .contentType("application/cbor").accept("application/cbor");
        }
    }
}

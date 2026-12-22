package io.floci.aws.services.ses;

import io.floci.aws.core.common.JacksonConfig;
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
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;

/**
 * What SES needs of another service's resource under IAM enforcement, read by the policy evaluator itself: the key of
 * an encrypted topic, a receipt rule's bucket and its key, and a Firehose destination's role.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SesServiceAccessAuthorizationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "353535353535";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anEventDestinationIsRefusedUntilItsTopicKeyLetsSesUseIt() {
        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "kms"),
                "alias/ses-topic-" + suffix());
        String topicArn = encryptedTopic(key);
        String set = configurationSet();

        snsDestination(set, topicArn)
                .statusCode(400)
                .body(containsString("<Code>InvalidSNSDestination</Code>"))
                .body(containsString("Access denied to KMS key for SNS topic &lt;" + topicArn + "&gt;. Verify the KMS "
                        + "key policy grants Amazon SES the kms:GenerateDataKey and kms:Decrypt permissions."));

        putKeyPolicy(key, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:root"},"Action":"kms:*","Resource":"*"},
                  {"Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},
                   "Action":["kms:GenerateDataKey*","kms:Decrypt"],"Resource":"*",
                   "Condition":{"StringEquals":{"aws:SourceAccount":"%1$s"}}}]}""".formatted(OWNER));
        snsDestination(set, topicArn).statusCode(200);
    }

    @Test
    void aTopicUnderTheAwsManagedSnsKeyRefusesSes() {
        String topicArn = encryptedTopic("alias/aws/sns");

        snsDestination(configurationSet(), topicArn)
                .statusCode(400)
                .body(containsString("Access denied to KMS key for SNS topic"));
    }

    @Test
    void aReceiptRuleS3ActionNeedsTheBucketToGrantSesAndItsCustomerManagedKeyToo() {
        String ruleSet = ruleSet();
        String bucket = "ses-inbox-" + suffix();
        s3().when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "s3"), bucket));

        s3Rule(ruleSet, "no-grant", bucket, null)
                .statusCode(400)
                .body(containsString("<Code>InvalidS3Configuration</Code>"))
                .body(containsString("Could not write to bucket: " + bucket));

        s3().contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},
                  "Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*",
                  "Condition":{"StringEquals":{"AWS:SourceAccount":"%s"}}}]}""".formatted(bucket, OWNER))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
        s3Rule(ruleSet, "granted", bucket, null).statusCode(200);

        String key = EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), EnforcementFixtures.auth(OWNER, "kms"),
                "alias/ses-inbox-" + suffix());
        s3Rule(ruleSet, "customer-key", bucket, key)
                .statusCode(400)
                .body(containsString("Could not write to bucket: " + bucket));
        s3Rule(ruleSet, "managed-key", bucket, "arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/ses")
                .statusCode(200);
        // Only SES's own managed key is exempt: another service's is read like any other key, and refuses SES.
        s3Rule(ruleSet, "other-managed-key", bucket, "arn:aws:kms:" + REGION + ":" + OWNER + ":alias/aws/sns")
                .statusCode(400)
                .body(containsString("Could not write to bucket: " + bucket));
    }

    @Test
    void aGrantScopedToAPrefixAdmitsOnlyARuleWritingUnderThatPrefix() {
        String ruleSet = ruleSet();
        String bucket = "ses-prefix-" + suffix();
        s3().when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "s3"), bucket));

        putSesGrant(bucket, "inbound/");
        prefixRule(ruleSet, "marker-only", bucket, "inbound/")
                .statusCode(400)
                .body(containsString("Could not write to bucket: " + bucket));

        putSesGrant(bucket, "inbound/*");
        prefixRule(ruleSet, "under-prefix", bucket, "inbound/").statusCode(200);
        prefixRule(ruleSet, "other-prefix", bucket, "other/")
                .statusCode(400)
                .body(containsString("Could not write to bucket: " + bucket));
    }

    @Test
    void aFirehoseDestinationNeedsARoleSesMayAssumeAndPutRecordsWithOnAStreamThatExists() {
        String streamName = "ses-events-" + suffix();
        String streamArn = "arn:aws:firehose:" + REGION + ":" + OWNER + ":deliverystream/" + streamName;
        String set = configurationSet();
        String setArn = "arn:aws:ses:" + REGION + ":" + OWNER + ":configuration-set/" + set;
        String putRecords = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"firehose:PutRecordBatch",
                  "Resource":"%s"}]}""".formatted(streamArn);
        String untrusting = role(trust("ec2.amazonaws.com", setArn), putRecords);
        String powerless = role(trust("ses.amazonaws.com", setArn), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""");
        String usable = role(trust("ses.amazonaws.com", setArn), putRecords);

        firehoseDestination(set, untrusting, streamArn)
                .statusCode(400)
                .body(containsString("<Code>InvalidFirehoseDestination</Code>"))
                .body(containsString("Could not assume IAM role &lt;" + untrusting + "&gt;."));
        firehoseDestination(set, powerless, streamArn)
                .statusCode(400)
                .body(containsString("Could not access Kinesis Firehose Stream &lt;" + streamArn
                        + "&gt; using IAM role &lt;" + powerless + "&gt;"));
        firehoseDestination(set, usable, streamArn)
                .statusCode(400)
                .body(containsString("Kinesis Firehose Stream &lt;" + streamArn + "&gt; not found."));

        given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, "firehose"))
                .header("X-Amz-Target", "Firehose_20150804.CreateDeliveryStream")
                .contentType("application/x-amz-json-1.1")
                .body("{\"DeliveryStreamName\":\"" + streamName + "\"}")
        .when()
                .post("/")
        .then()
                .statusCode(200);
        cleanup.register(() -> given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, "firehose"))
                .header("X-Amz-Target", "Firehose_20150804.DeleteDeliveryStream")
                .contentType("application/x-amz-json-1.1")
                .body("{\"DeliveryStreamName\":\"" + streamName + "\"}")
                .when().post("/").then().statusCode(200));
        firehoseDestination(set, usable, streamArn).statusCode(200);
    }

    private static String trust(String service, String setArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                  "Action":"sts:AssumeRole","Condition":{"StringEquals":{"aws:SourceArn":"%s"}}}]}"""
                .formatted(service, setArn);
    }

    private String role(String trustPolicy, String policy) {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), OWNER, "/", "ses-firehose-" + suffix(),
                trustPolicy, policy);
    }

    private String encryptedTopic(String keyId) {
        String topicArn = EnforcementFixtures.createTopic(cleanup, baseUri.getPort(),
                EnforcementFixtures.auth(OWNER, "sns"), "ses-encrypted-" + suffix());
        query("sns", "SetTopicAttributes", Map.of("TopicArn", topicArn, "AttributeName", "KmsMasterKeyId",
                "AttributeValue", keyId)).statusCode(200);
        return topicArn;
    }

    private static void putKeyPolicy(String keyArn, String policy) {
        given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, "kms"))
                .header("X-Amz-Target", "TrentService.PutKeyPolicy")
                .contentType("application/x-amz-json-1.1")
                .body(JacksonConfig.jsonMapper().createObjectNode().put("KeyId", keyArn)
                        .put("PolicyName", "default").put("Policy", policy).toString())
        .when()
                .post("/")
        .then()
                .statusCode(200);
    }

    private String configurationSet() {
        String name = "access-" + suffix();
        query("ses", "CreateConfigurationSet", Map.of("ConfigurationSet.Name", name)).statusCode(200);
        cleanup.register(() -> query("ses", "DeleteConfigurationSet", Map.of("ConfigurationSetName", name))
                .statusCode(200));
        return name;
    }

    private String ruleSet() {
        String name = "access-" + suffix();
        query("ses", "CreateReceiptRuleSet", Map.of("RuleSetName", name)).statusCode(200);
        cleanup.register(() -> query("ses", "DeleteReceiptRuleSet", Map.of("RuleSetName", name)).statusCode(200));
        return name;
    }

    private static ValidatableResponse snsDestination(String set, String topicArn) {
        return query("ses", "CreateConfigurationSetEventDestination", Map.of(
                "ConfigurationSetName", set,
                "EventDestination.Name", "to-sns",
                "EventDestination.Enabled", "true",
                "EventDestination.MatchingEventTypes.member.1", "send",
                "EventDestination.SNSDestination.TopicARN", topicArn));
    }

    private static ValidatableResponse firehoseDestination(String set, String roleArn, String streamArn) {
        return query("ses", "CreateConfigurationSetEventDestination", Map.of(
                "ConfigurationSetName", set,
                "EventDestination.Name", "to-firehose",
                "EventDestination.Enabled", "true",
                "EventDestination.MatchingEventTypes.member.1", "send",
                "EventDestination.KinesisFirehoseDestination.IAMRoleARN", roleArn,
                "EventDestination.KinesisFirehoseDestination.DeliveryStreamARN", streamArn));
    }

    private static ValidatableResponse s3Rule(String ruleSet, String name, String bucket, String keyArn) {
        Map<String, String> params = keyArn == null
                ? Map.of("RuleSetName", ruleSet, "Rule.Name", name, "Rule.Actions.member.1.S3Action.BucketName", bucket)
                : Map.of("RuleSetName", ruleSet, "Rule.Name", name, "Rule.Actions.member.1.S3Action.BucketName", bucket,
                        "Rule.Actions.member.1.S3Action.KmsKeyArn", keyArn);
        return query("ses", "CreateReceiptRule", params);
    }

    private static void putSesGrant(String bucket, String key) {
        s3().contentType("application/json").body("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ses.amazonaws.com"},
                  "Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/%s"}]}""".formatted(bucket, key))
                .when().put("/" + bucket + "?policy").then().statusCode(200);
    }

    private static ValidatableResponse prefixRule(String ruleSet, String name, String bucket, String prefix) {
        return query("ses", "CreateReceiptRule", Map.of("RuleSetName", ruleSet, "Rule.Name", name,
                "Rule.Actions.member.1.S3Action.BucketName", bucket,
                "Rule.Actions.member.1.S3Action.ObjectKeyPrefix", prefix));
    }

    private static RequestSpecification s3() {
        return given().header("Authorization", EnforcementFixtures.auth(OWNER, "s3")).contentType("application/xml");
    }

    private static ValidatableResponse query(String service, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", EnforcementFixtures.auth(OWNER, service))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action);
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}

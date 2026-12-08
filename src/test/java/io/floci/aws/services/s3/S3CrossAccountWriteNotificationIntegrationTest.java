package io.floci.aws.services.s3;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.S3IamEnforcementProfile;
import io.floci.aws.testutil.S3RequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/**
 * S3 notifies a bucket's destinations of every matching event on the bucket, whichever account
 * wrote the object. With the global bucket namespace, a write from another account that a bucket
 * policy allows reaches the owner's queue, the owner's topic and the owner's default event bus.
 */
@QuarkusTest
@TestProfile(S3IamEnforcementProfile.class)
class S3CrossAccountWriteNotificationIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER_ACCOUNT = "333344445555";
    private static final String WRITER_ACCOUNT = "444455556666";
    private static final String EVENTS_TARGET = "AWSEvents.";
    private static final String EVENTS_CONTENT_TYPE = "application/x-amz-json-1.1";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void objectWrittenByAnotherAccountNotifiesTheBucketOwnersDestinations() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        S3RequestSigner owner = s3Admin(OWNER_ACCOUNT, "xacct-notify-owner-" + suffix);
        S3RequestSigner writer = s3Admin(WRITER_ACCOUNT, "xacct-notify-writer-" + suffix);
        String writerArn = "arn:aws:iam::" + WRITER_ACCOUNT + ":user/xacct-notify-writer-" + suffix;

        String queueName = "xacct-notify-" + suffix;
        String queueUrl = createQueue(queueName);
        String busQueueName = "xacct-notify-bus-" + suffix;
        String busQueueUrl = createQueue(busQueueName);
        String topicQueueName = "xacct-notify-topic-" + suffix;
        String topicQueueUrl = createQueue(topicQueueName);
        String topicArn = EnforcementFixtures.createTopic(cleanup, endpoint.getPort(),
                auth(OWNER_ACCOUNT, "sns"), "xacct-notify-" + suffix);
        subscribe(topicArn, queueArn(topicQueueName));
        String ruleName = "xacct-notify-" + suffix;
        routeS3EventsTo(ruleName, queueArn(busQueueName));

        String bucket = "xacct-notify-" + suffix;
        cleanup.register(() -> EnforcementFixtures.removeBucket(endpoint.getPort(), owner, bucket));
        given().filter(owner).put("/" + bucket).then().statusCode(200);
        given().filter(owner).body("""
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"s3:PutObject",
                  "Resource":"arn:aws:s3:::%s/*"}]}
                """.formatted(writerArn, bucket))
                .put("/" + bucket + "?policy").then().statusCode(200);
        given().filter(owner).contentType("application/xml").body("""
                <NotificationConfiguration>
                    <QueueConfiguration>
                        <Queue>%s</Queue>
                        <Event>s3:ObjectCreated:*</Event>
                    </QueueConfiguration>
                    <TopicConfiguration>
                        <Topic>%s</Topic>
                        <Event>s3:ObjectCreated:*</Event>
                    </TopicConfiguration>
                    <EventBridgeConfiguration/>
                </NotificationConfiguration>
                """.formatted(queueArn(queueName), topicArn))
                .put("/" + bucket + "?notification").then().statusCode(200);
        assertThat(receive(queueUrl), containsString("s3:TestEvent"));
        assertThat(receive(topicQueueUrl), containsString("s3:TestEvent"));

        given().filter(writer).body("from another account").put("/" + bucket + "/foreign.txt")
                .then().statusCode(200);

        String queued = receive(queueUrl);
        assertThat(queued, containsString("ObjectCreated:Put"));
        assertThat(queued, containsString("foreign.txt"));
        String published = receive(topicQueueUrl);
        assertThat(published, containsString("ObjectCreated:Put"));
        assertThat(published, containsString("foreign.txt"));
        String routed = receive(busQueueUrl);
        assertThat(routed, containsString("Object Created"));
        assertThat(routed, containsString("foreign.txt"));
        assertThat(routed, containsString("\"account\":\"" + OWNER_ACCOUNT + "\""));
    }

    private S3RequestSigner s3Admin(String accountId, String userName) {
        String iam = auth(accountId, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iam, userName);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iam, userName, "S3Admin",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:*\","
                        + "\"Resource\":\"*\"}]}");
        return S3RequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey());
    }

    private String createQueue(String queueName) {
        String queueUrl = sqs().formParam("Action", "CreateQueue").formParam("QueueName", queueName)
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
        cleanup.register(() -> sqs().formParam("Action", "DeleteQueue").formParam("QueueUrl", queueUrl)
                .when().post("/").then().statusCode(200));
        return queueUrl;
    }

    private String receive(String queueUrl) {
        return sqs().formParam("Action", "ReceiveMessage").formParam("QueueUrl", queueUrl)
                .formParam("WaitTimeSeconds", "5")
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("ReceiveMessageResponse.ReceiveMessageResult.Message.Body");
    }

    private static void subscribe(String topicArn, String queueArn) {
        given().header("Authorization", auth(OWNER_ACCOUNT, "sns"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "Subscribe").formParam("TopicArn", topicArn)
                .formParam("Protocol", "sqs").formParam("Endpoint", queueArn)
                .formParam("Attributes.entry.1.key", "RawMessageDelivery")
                .formParam("Attributes.entry.1.value", "true")
                .when().post("/").then().statusCode(200);
    }

    private void routeS3EventsTo(String ruleName, String targetArn) {
        events("PutRule", """
                {"Name":"%s","EventPattern":"{\\"source\\":[\\"aws.s3\\"]}","State":"ENABLED"}
                """.formatted(ruleName));
        cleanup.register(() -> events("DeleteRule", "{\"Name\":\"" + ruleName + "\"}"));
        events("PutTargets", """
                {"Rule":"%s","Targets":[{"Id":"1","Arn":"%s"}]}
                """.formatted(ruleName, targetArn));
        cleanup.register(() -> events("RemoveTargets", "{\"Rule\":\"" + ruleName + "\",\"Ids\":[\"1\"]}"));
    }

    private void events(String operation, String body) {
        given().header("Authorization", auth(OWNER_ACCOUNT, "events"))
                .header("X-Amz-Target", EVENTS_TARGET + operation)
                .contentType(EVENTS_CONTENT_TYPE).body(body)
                .when().post("/").then().statusCode(200);
    }

    private static RequestSpecification sqs() {
        return given().header("Authorization", auth(OWNER_ACCOUNT, "sqs"))
                .contentType("application/x-www-form-urlencoded");
    }

    private static String queueArn(String queueName) {
        return "arn:aws:sqs:" + REGION + ":" + OWNER_ACCOUNT + ":" + queueName;
    }
}

package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KinesisRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A read or write of a stream encrypted under a customer managed key has Kinesis use the key as the caller, so its
 * producers need {@code kms:GenerateDataKey} on it and its consumers {@code kms:Decrypt}, asked through Kinesis's
 * endpoint with the stream's ARN in the encryption context, as the Kinesis Data Streams developer guide says. The
 * default key needs nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class KinesisStreamKeyUseEnforcementIntegrationTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String THROUGH_KINESIS = "kinesis.us-east-1.amazonaws.com";
    private static final List<String> STREAM_ACTIONS = List.of("kinesis:PutRecord", "kinesis:PutRecords",
            "kinesis:GetRecords", "kinesis:DescribeStream");

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aProducerNeedsGenerateDataKeyAndAConsumerDecrypt() {
        String key = key();
        String stream = streamUnder(key);
        String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)));

        assertRefused(put(user, stream), "kms:GenerateDataKey", key);
        assertRefused(kinesis(user, "PutRecords", "{\"StreamName\":\"" + stream
                + "\",\"Records\":[{\"Data\":\"YQ==\",\"PartitionKey\":\"p\"}]}"), "kms:GenerateDataKey", key);
        assertRefused(read(user, stream), "kms:Decrypt", key);
        kinesis(user, "DescribeStream", "{\"StreamName\":\"" + stream + "\"}").statusCode(200);
    }

    @Test
    void theKeyAllowedThroughKinesisForTheStreamAllowsItsReadsAndWrites() {
        String key = key();
        String stream = streamUnder(key);
        String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)) + ","
                + keyUse(key, THROUGH_KINESIS, streamArn(stream)));

        put(user, stream).statusCode(200);
        read(user, stream).statusCode(200).body("Records.size()", equalTo(1));
    }

    @ParameterizedTest
    @CsvSource({"kinesis.us-east-1.amazonaws.com, other", "s3.us-east-1.amazonaws.com, own"})
    void theKeyAllowedForAnotherStreamOrServiceAllowsNothing(String through, String context) {
        String key = key();
        String stream = streamUnder(key);
        String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)) + ","
                + keyUse(key, through, streamArn("own".equals(context) ? stream : context)));

        assertRefused(put(user, stream), "kms:GenerateDataKey", key);
        assertRefused(read(user, stream), "kms:Decrypt", key);
    }

    @Test
    void anEnhancedFanOutConsumerNeedsDecryptOnItsStreamsKey() {
        String key = key();
        String stream = streamUnder(key);
        String consumer = kinesis(ACCOUNT_ID, "RegisterStreamConsumer", "{\"StreamARN\":\"" + streamArn(stream)
                + "\",\"ConsumerName\":\"reader\"}").statusCode(200).extract().path("Consumer.ConsumerARN");
        String subscribe = "{\"ConsumerARN\":\"" + consumer
                + "\",\"ShardId\":\"shardId-000000000000\",\"StartingPosition\":{\"Type\":\"TRIM_HORIZON\"}}";
        String subscribing = statement("Allow", "kinesis:SubscribeToShard", consumer);

        assertRefused(kinesis(userWith(subscribing), "SubscribeToShard", subscribe), "kms:Decrypt", key);
        kinesis(userWith(subscribing + "," + keyUse(key, THROUGH_KINESIS, streamArn(stream))), "SubscribeToShard",
                subscribe).statusCode(200);
    }

    @Test
    void theDefaultKeyAndNoKeyNeedNothing() {
        for (String stream : List.of(streamUnder("alias/aws/kinesis"), stream())) {
            String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)));
            put(user, stream).statusCode(200);
            read(user, stream).statusCode(200);
        }
    }

    @ParameterizedTest
    @CsvSource({"DisableKey, KMSDisabledException, is disabled",
            "ScheduleKeyDeletion, KMSInvalidStateException, is pending deletion"})
    void aStreamWhoseKeyKmsWillNotUseIsRefusedAsKinesisNamesIt(String change, String code, String message) {
        String key = key();
        String stream = streamUnder(key);
        String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)) + ","
                + statement("Allow", "kms:*", key));
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT_ID, "kms"))
                .header("X-Amz-Target", "TrentService." + change).contentType("application/x-amz-json-1.1")
                .body("{\"KeyId\":\"" + key + "\"}").when().post("/").then().statusCode(200);

        put(user, stream).statusCode(400).body("__type", equalTo(code)).body("message", containsString(message));
    }

    @Test
    void aStreamWhoseKeyKmsHoldsNoLongerIsRefusedAsKinesisNamesIt() {
        String missing = "11111111-2222-3333-4444-555555555555";
        String stream = streamUnder(missing);
        String user = userWith(statement("Allow", STREAM_ACTIONS, streamArn(stream)));

        for (ValidatableResponse refused : List.of(put(user, stream), read(user, stream))) {
            refused.statusCode(400).body("__type", equalTo("KMSNotFoundException"))
                    .body("message", containsString("key/" + missing + "' does not exist"));
        }
    }

    /** A {@code GetRecords} naming no {@code StreamARN} is checked on the stream its iterator reads, and no other. */
    @Test
    void getRecordsWithoutAStreamArnIsCheckedOnTheStreamItsIteratorReads() {
        String allowed = stream();
        String other = stream();
        String user = userWith(statement("Allow", "kinesis:GetRecords", streamArn(allowed)));

        read(user, allowed).statusCode(200);
        read(user, other).statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("kinesis:GetRecords on resource: " + streamArn(other)));
    }

    /** The stream a {@code GetRecords} reads is its iterator's, so one it names beside that opens no other. */
    @Test
    void getRecordsNamingAnAllowedStreamIsStillCheckedOnTheStreamItsIteratorReads() {
        String allowed = stream();
        String other = stream();
        String key = key();
        String encrypted = streamUnder(key);
        String user = userWith(statement("Allow", "kinesis:GetRecords", streamArn(allowed)) + ","
                + statement("Allow", "kinesis:GetRecords", streamArn(encrypted)));

        read(user, allowed, allowed).statusCode(200);
        read(user, other, allowed).statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("kinesis:GetRecords on resource: " + streamArn(other)));
        assertRefused(read(user, encrypted, allowed), "kms:Decrypt", key);
    }

    private static void assertRefused(ValidatableResponse response, String action, String key) {
        response.statusCode(400).body("__type", equalTo("KMSAccessDeniedException"))
                .body("message", containsString("is not authorized to perform: " + action + " on resource: " + key));
    }

    private static ValidatableResponse put(String accessKeyId, String stream) {
        return kinesis(accessKeyId, "PutRecord", "{\"StreamName\":\"" + stream
                + "\",\"Data\":\"YQ==\",\"PartitionKey\":\"p\"}");
    }

    /** A {@code GetRecords} of the stream's first shard by its iterator alone, which the account's root asks for. */
    private static ValidatableResponse read(String accessKeyId, String stream) {
        return kinesis(accessKeyId, "GetRecords", "{\"ShardIterator\":\"" + iterator(stream) + "\"}");
    }

    /** As {@link #read(String, String)}, naming {@code named} as the request's {@code StreamARN}. */
    private static ValidatableResponse read(String accessKeyId, String stream, String named) {
        return kinesis(accessKeyId, "GetRecords", "{\"ShardIterator\":\"" + iterator(stream)
                + "\",\"StreamARN\":\"" + streamArn(named) + "\"}");
    }

    private static String iterator(String stream) {
        return kinesis(ACCOUNT_ID, "GetShardIterator", "{\"StreamName\":\"" + stream
                + "\",\"ShardId\":\"shardId-000000000000\",\"ShardIteratorType\":\"TRIM_HORIZON\"}")
                .statusCode(200).extract().path("ShardIterator");
    }

    private String stream() {
        String name = EnforcementFixtures.uniqueName("key-use");
        kinesis(ACCOUNT_ID, "CreateStream", "{\"StreamName\":\"" + name + "\",\"ShardCount\":1}").statusCode(200);
        cleanup.register(() -> kinesis(ACCOUNT_ID, "DeleteStream", "{\"StreamName\":\"" + name
                + "\",\"EnforceConsumerDeletion\":true}").statusCode(200));
        return name;
    }

    private String streamUnder(String key) {
        String name = stream();
        kinesis(ACCOUNT_ID, "StartStreamEncryption", "{\"StreamName\":\"" + name
                + "\",\"EncryptionType\":\"KMS\",\"KeyId\":\"" + key + "\"}").statusCode(200);
        return name;
    }

    private static String key() {
        return EnforcementFixtures.createKmsKeyNamed(baseUri.getPort(), auth(ACCOUNT_ID, "kms"),
                "alias/" + EnforcementFixtures.uniqueName("stream-key"));
    }

    /** The access key of a new user whose one policy holds {@code statements}. */
    private String userWith(String statements) {
        String name = EnforcementFixtures.uniqueName("stream-user");
        UserCredentials user = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT_ID, "iam"),
                name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT_ID, "iam"), name, "only",
                policyOf(statements));
        return user.accessKeyId();
    }

    /** Both of a stream's key actions, asked through {@code through} with {@code streamArn} in the context. */
    private static String keyUse(String key, String through, String streamArn) {
        return """
                {"Effect":"Allow","Action":["kms:GenerateDataKey","kms:Decrypt"],"Resource":"%s","Condition":{
                "StringEquals":{"kms:ViaService":"%s","kms:EncryptionContext:aws:kinesis:arn":"%s"}}}"""
                .formatted(key, through, streamArn);
    }

    private static String streamArn(String name) {
        return "arn:aws:kinesis:us-east-1:" + ACCOUNT_ID + ":stream/" + name;
    }

    private static ValidatableResponse kinesis(String accessKeyId, String action, String body) {
        return KinesisRequests.kinesis(baseUri.getPort(), auth(accessKeyId, "kinesis"), action, body);
    }
}

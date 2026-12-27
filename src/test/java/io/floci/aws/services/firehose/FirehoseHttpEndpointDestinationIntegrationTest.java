package io.floci.aws.services.firehose;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.firehose.FirehoseRedshiftDestinationIntegrationTest.post;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** Wire-level coverage of the HTTP endpoint destination on CreateDeliveryStream and UpdateDestination. */
@QuarkusTest
class FirehoseHttpEndpointDestinationIntegrationTest {

    private static final String DESTINATION =
            "DeliveryStreamDescription.Destinations[0].HttpEndpointDestinationDescription";

    private static final String CONFIG = """
            {
              "DeliveryStreamName": "%s",
              "HttpEndpointDestinationConfiguration": {
                "EndpointConfiguration": {"Url": "%s", "Name": "example", "AccessKey": "key"},
                "RoleARN": "arn:aws:iam::000000000000:role/firehose",
                "S3Configuration": {"RoleARN": "arn:aws:iam::000000000000:role/firehose",
                                    "BucketARN": "arn:aws:s3:::http-backup"}
              }
            }
            """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    private static ValidatableResponse describe(String name) {
        return post("DescribeDeliveryStream", "{\"DeliveryStreamName\": \"" + name + "\"}");
    }

    private static ValidatableResponse update(String name, String version, String member, String update) {
        return post("UpdateDestination", """
                {"DeliveryStreamName": "%s", "CurrentDeliveryStreamVersionId": "%s",
                 "DestinationId": "destinationId-000000000001", "%s": %s}
                """.formatted(name, version, member, update));
    }

    @Test
    void describeReturnsTheEndpointWithoutTheAccessKey() {
        post("CreateDeliveryStream", CONFIG.formatted("http-describe", "https://example.com/ingest"))
                .statusCode(200);

        describe("http-describe")
                .statusCode(200)
                .body(DESTINATION + ".EndpointConfiguration.Url", equalTo("https://example.com/ingest"))
                .body(DESTINATION + ".EndpointConfiguration.Name", equalTo("example"))
                .body(DESTINATION + ".EndpointConfiguration.AccessKey", nullValue())
                .body(DESTINATION + ".RoleARN", equalTo("arn:aws:iam::000000000000:role/firehose"))
                .body(DESTINATION + ".BufferingHints.SizeInMBs", equalTo(5))
                .body(DESTINATION + ".BufferingHints.IntervalInSeconds", equalTo(300))
                .body(DESTINATION + ".S3DestinationDescription.BucketARN", equalTo("arn:aws:s3:::http-backup"))
                .body(DESTINATION + ".S3DestinationDescription.S3BackupMode", nullValue())
                .body("DeliveryStreamDescription.Destinations[0].ExtendedS3DestinationDescription", nullValue());
    }

    @Test
    void updateReplacesTheNamedMembersAndKeepsTheRest() {
        post("CreateDeliveryStream", CONFIG.formatted("http-update", "https://example.com/ingest"))
                .statusCode(200);

        update("http-update", "1", "HttpEndpointDestinationUpdate", """
                {"EndpointConfiguration": {"Url": "https://example.com/ingest2", "Name": "second"},
                 "S3BackupMode": "AllData", "S3Update": {"Prefix": "backup/"}}
                """).statusCode(200);

        describe("http-update")
                .statusCode(200)
                .body("DeliveryStreamDescription.VersionId", equalTo("2"))
                .body(DESTINATION + ".EndpointConfiguration.Url", equalTo("https://example.com/ingest2"))
                .body(DESTINATION + ".EndpointConfiguration.Name", equalTo("second"))
                .body(DESTINATION + ".S3BackupMode", equalTo("AllData"))
                .body(DESTINATION + ".RoleARN", equalTo("arn:aws:iam::000000000000:role/firehose"))
                .body(DESTINATION + ".S3DestinationDescription.Prefix", equalTo("backup/"))
                .body(DESTINATION + ".S3DestinationDescription.BucketARN", equalTo("arn:aws:s3:::http-backup"));
    }

    @Test
    void updateKeepsTheNestedMembersItDoesNotName() {
        post("CreateDeliveryStream", CONFIG.formatted("http-nested", "https://example.com/ingest"))
                .statusCode(200);
        update("http-nested", "1", "HttpEndpointDestinationUpdate", """
                {"RequestConfiguration": {"ContentEncoding": "GZIP",
                                          "CommonAttributes": [{"AttributeName": "a", "AttributeValue": "b"}]},
                 "RetryOptions": {"DurationInSeconds": 120}}
                """).statusCode(200);

        update("http-nested", "2", "HttpEndpointDestinationUpdate", """
                {"EndpointConfiguration": {"Url": "https://example.com/ingest2"},
                 "RequestConfiguration": {"ContentEncoding": "NONE"},
                 "RetryOptions": {}}
                """).statusCode(200);

        describe("http-nested")
                .body(DESTINATION + ".EndpointConfiguration.Url", equalTo("https://example.com/ingest2"))
                .body(DESTINATION + ".EndpointConfiguration.Name", equalTo("example"))
                .body(DESTINATION + ".RequestConfiguration.ContentEncoding", equalTo("NONE"))
                .body(DESTINATION + ".RequestConfiguration.CommonAttributes[0].AttributeName", equalTo("a"))
                .body(DESTINATION + ".RetryOptions.DurationInSeconds", equalTo(120));
    }

    @Test
    void anEndpointNameIsMeasuredInUnicodeCharacters() {
        String name = "😀".repeat(200);
        post("CreateDeliveryStream", CONFIG.formatted("http-unicode", "https://example.com/ingest")
                .replace("\"Name\": \"example\"", "\"Name\": \"" + name + "\""))
                .statusCode(200);
    }

    @Test
    void anotherDestinationTypeCannotUpdateTheStream() {
        post("CreateDeliveryStream", CONFIG.formatted("http-type", "https://example.com/ingest"))
                .statusCode(200);

        update("http-type", "1", "ExtendedS3DestinationUpdate", "{\"Prefix\": \"other/\"}")
                .statusCode(400)
                .body("__type", equalTo("InvalidArgumentException"));

        describe("http-type").body("DeliveryStreamDescription.VersionId", equalTo("1"));
    }

    @Test
    void emptyBufferingHintsTakeAndThenKeepTheDefaults() {
        post("CreateDeliveryStream", CONFIG.formatted("http-hints", "https://example.com/ingest")
                .replace("\"S3Configuration\":", "\"BufferingHints\": {}, \"S3Configuration\":"))
                .statusCode(200);
        update("http-hints", "1", "HttpEndpointDestinationUpdate", "{\"BufferingHints\": {}}").statusCode(200);

        describe("http-hints")
                .body(DESTINATION + ".BufferingHints.SizeInMBs", equalTo(5))
                .body(DESTINATION + ".BufferingHints.IntervalInSeconds", equalTo(300));
    }

    @Test
    void updateRejectsMembersOutsideTheModelConstraints() {
        post("CreateDeliveryStream", CONFIG.formatted("http-invalid", "https://example.com/ingest"))
                .statusCode(200);

        update("http-invalid", "1", "HttpEndpointDestinationUpdate", """
                {"EndpointConfiguration": {"Url": "https://example.com/ingest", "AccessKey": "a\\nb"},
                 "CloudWatchLoggingOptions": {"LogGroupName": "bad:*"},
                 "RequestConfiguration": {"CommonAttributes": [{"AttributeName": "a", "AttributeValue": "a\\nb"}]},
                 "S3Update": {"BucketARN": "", "RoleARN": "x"}}
                """)
                .statusCode(400)
                .body("message", containsString("endpointConfiguration.accessKey"))
                .body("message", containsString("cloudWatchLoggingOptions.logGroupName"))
                .body("message", containsString("commonAttributes.1.member.attributeValue"))
                .body("message", containsString("s3Update.bucketARN"))
                .body("message", containsString("s3Update.roleARN"));

        describe("http-invalid").body("DeliveryStreamDescription.VersionId", equalTo("1"));
    }

    @Test
    void createRejectsAnEndpointThatIsNotHttps() {
        post("CreateDeliveryStream", CONFIG.formatted("http-plain", "http://example.com/ingest"))
                .statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString("endpointConfiguration.url"));

        describe("http-plain").statusCode(400).body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aRejectedAccessKeyIsNotEchoedBack() {
        post("CreateDeliveryStream", CONFIG.formatted("http-secret", "https://example.com/ingest")
                .replace("\"key\"", "\"private-token\\n\""))
                .statusCode(400)
                .body("message", containsString("endpointConfiguration.accessKey"))
                .body("message", not(containsString("private-token")));
    }

    @Test
    void aMemberOutsideTheModelDoesNotReplaceTheBackupLocation() {
        post("CreateDeliveryStream", CONFIG.formatted("http-alias", "https://example.com/ingest")
                .replace("\"RoleARN\": \"arn:aws:iam::000000000000:role/firehose\",\n    \"S3Configuration\"",
                        "\"S3DestinationDescription\": null, \"RoleARN\": \"arn:aws:iam::000000000000:role/firehose\",\n    \"S3Configuration\""))
                .statusCode(200);

        describe("http-alias")
                .body(DESTINATION + ".S3DestinationDescription.BucketARN", equalTo("arn:aws:s3:::http-backup"));
    }

    @Test
    void anEnabledSecretNeedsItsArn() {
        post("CreateDeliveryStream", CONFIG.formatted("http-secrets", "https://example.com/ingest")
                .replace("\"RoleARN\": \"arn:aws:iam::000000000000:role/firehose\",\n    \"S3Configuration\"",
                        "\"SecretsManagerConfiguration\": {\"Enabled\": true}, \"RoleARN\": \"arn:aws:iam::000000000000:role/firehose\",\n    \"S3Configuration\""))
                .statusCode(400)
                .body("message", containsString("secretsManagerConfiguration.secretARN"));
    }
}

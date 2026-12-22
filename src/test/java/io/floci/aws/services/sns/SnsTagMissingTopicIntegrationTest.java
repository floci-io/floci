package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.ResourceNotFoundException;

import java.util.List;

import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SnsTagMissingTopicIntegrationTest {

    private static final String MISSING = "arn:aws:sns:us-east-1:000000000000:tag-missing-topic";

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aTagCallOnAMissingTopicIsResourceNotFound() {
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1)) {
            for (Executable call : List.<Executable>of(
                    () -> sns.tagResource(request -> request.resourceArn(MISSING)
                            .tags(tag -> tag.key("a").value("b"))),
                    () -> sns.untagResource(request -> request.resourceArn(MISSING).tagKeys("a")),
                    () -> sns.listTagsForResource(request -> request.resourceArn(MISSING)))) {
                ResourceNotFoundException refused = assertThrows(ResourceNotFoundException.class, call);
                assertEquals(404, refused.statusCode());
                assertEquals("ResourceNotFound", refused.awsErrorDetails().errorCode());
                assertEquals("Resource does not exist", refused.awsErrorDetails().errorMessage());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"TagResource", "UntagResource", "ListTagsForResource"})
    void aJsonTagCallOnAMissingTopicNamesTheModeledException(String action) {
        RestAssuredJsonUtils.awsAction("SNS_20100331", action,
                        "{\"ResourceArn\":\"" + MISSING + "\",\"Tags\":[{\"Key\":\"a\",\"Value\":\"b\"}],\"TagKeys\":[\"a\"]}",
                        "application/x-amz-json-1.0")
                .then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", equalTo("Resource does not exist"));
    }
}

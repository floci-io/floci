package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.ResourceNotFoundException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SnsTagMissingTopicIntegrationTest {

    private static final String MISSING = "arn:aws:sns:us-east-1:000000000000:tag-missing-topic";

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
}

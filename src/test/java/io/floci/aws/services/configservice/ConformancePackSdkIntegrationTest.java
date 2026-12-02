package io.floci.aws.services.configservice;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConformancePackDetail;
import software.amazon.awssdk.services.config.model.ConformancePackInputParameter;
import software.amazon.awssdk.services.config.model.InvalidParameterValueException;
import software.amazon.awssdk.services.config.model.Tag;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class ConformancePackSdkIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void describeReturnsWhatPutConformancePackKeptAndAnUpdateReplacesIt() {
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), "000000024680", "test",
                Region.US_EAST_1, endpoint)) {
            String arn = config.putConformancePack(r -> r.conformancePackName("sdk-pack")
                    .templateS3Uri("s3://b/t.yaml")
                    .deliveryS3Bucket("delivery")
                    .deliveryS3KeyPrefix("pre/")
                    .conformancePackInputParameters(
                            ConformancePackInputParameter.builder().parameterName("A").parameterValue("1").build(),
                            ConformancePackInputParameter.builder().parameterName("B").parameterValue("2").build())
                    .tags(Tag.builder().key("env").value("prod").build())).conformancePackArn();
            ConformancePackDetail detail = config.describeConformancePacks(r -> r.conformancePackNames("sdk-pack"))
                    .conformancePackDetails().getFirst();
            assertEquals("delivery", detail.deliveryS3Bucket());
            assertEquals("pre/", detail.deliveryS3KeyPrefix());
            assertEquals(List.of("A", "B"), detail.conformancePackInputParameters().stream()
                    .map(ConformancePackInputParameter::parameterName).toList());
            assertEquals(List.of(Tag.builder().key("env").value("prod").build()),
                    config.listTagsForResource(r -> r.resourceArn(arn)).tags());

            config.putConformancePack(r -> r.conformancePackName("sdk-pack").templateBody("Resources: {}")
                    .deliveryS3Bucket("other")
                    .tags(Tag.builder().key("env").value("dev").build()));
            ConformancePackDetail updated = config.describeConformancePacks(r -> r.conformancePackNames("sdk-pack"))
                    .conformancePackDetails().getFirst();
            assertEquals("other", updated.deliveryS3Bucket());
            assertNull(updated.deliveryS3KeyPrefix());
            assertFalse(updated.hasConformancePackInputParameters());
            assertEquals(List.of(Tag.builder().key("env").value("prod").build()),
                    config.listTagsForResource(r -> r.resourceArn(arn)).tags());

            InvalidParameterValueException error = assertThrows(InvalidParameterValueException.class,
                    () -> config.putConformancePack(r -> r.conformancePackName("sdk-pack-bad").templateBody("x")
                            .tags(Tag.builder().value("v").build())));
            assertEquals(400, error.statusCode());
            config.deleteConformancePack(r -> r.conformancePackName("sdk-pack"));
        }
    }
}

package io.floci.aws.services.ssm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterMetadata;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.net.URI;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class SsmParameterDataTypeIntegrationTest {

    @Test
    void sdkReadsBackTheDataTypeAParameterWasPutWith() {
        String name = "/data-type-" + UUID.randomUUID();
        try (SsmClient client = client()) {
            try {
                assertDataTypeSurvivesPutsAndReads(client, name);
            } finally {
                client.deleteParameter(request -> request.name(name));
            }
        }
    }

    private void assertDataTypeSurvivesPutsAndReads(SsmClient client, String name) {
        client.putParameter(request -> request.name(name).value("ami-0123456789abcdef0")
                .type(ParameterType.STRING).dataType("aws:ec2:image"));

        assertEquals("aws:ec2:image", client.getParameter(request -> request.name(name)).parameter().dataType());
        assertEquals("aws:ec2:image", client.getParameters(request -> request.names(name)).parameters().get(0)
                .dataType());
        ParameterMetadata described = client.describeParameters(request -> request.parameterFilters(
                filter -> filter.key("Name").values(name))).parameters().get(0);
        assertEquals("aws:ec2:image", described.dataType());

        client.putParameter(request -> request.name(name).value("ami-0fedcba9876543210").overwrite(true));
        assertEquals("aws:ec2:image", client.getParameter(request -> request.name(name)).parameter().dataType());

        client.putParameter(request -> request.name(name).value("plain").overwrite(true).dataType("text"));
        assertEquals("text", client.getParameter(request -> request.name(name)).parameter().dataType());
        assertEquals("aws:ec2:image", client.getParameter(request -> request.name(name + ":1")).parameter()
                .dataType());
    }

    @Test
    void sdkSeesAValidationExceptionForADataTypeAWSDoesNotOffer() {
        try (SsmClient client = client()) {
            SsmException e = assertThrows(SsmException.class, () -> client.putParameter(request -> request
                    .name("/data-type-bogus-" + UUID.randomUUID()).value("v").type(ParameterType.STRING)
                    .dataType("bogus")));

            assertEquals("ValidationException", e.awsErrorDetails().errorCode());
            assertEquals(400, e.statusCode());
        }
    }

    private SsmClient client() {
        return SsmClient.builder().endpointOverride(URI.create("http://localhost:" + RestAssured.port))
                .httpClientBuilder(UrlConnectionHttpClient.builder()).region(Region.US_EAST_1)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .build();
    }
}

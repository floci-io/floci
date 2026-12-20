package io.floci.aws.services.lambda;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.LambdaException;
import software.amazon.awssdk.services.lambda.model.ListEventSourceMappingsResponse;
import software.amazon.awssdk.services.lambda.model.ResourceNotFoundException;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class LambdaListEventSourceMappingsPaginationIntegrationTest {

    private static final String ACCOUNT = "741681420001";
    private static final String REGION = "eu-west-2";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
            + "/20261218/" + REGION + "/lambda/aws4_request";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();
    private LambdaClient client;
    private String functionName;

    @BeforeEach
    void createFunction() throws IOException {
        client = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.of(REGION), endpoint);
        cleanup.register(client::close);
        functionName = "esm-page-" + UUID.randomUUID().toString().substring(0, 8);
        LambdaFunctionUrlFixtures.createFunction(client, functionName, ACCOUNT, Region.of(REGION), endpoint, cleanup);
    }

    @Test
    void aResponseHoldsAtMostOneHundredMappings() {
        List<String> created = createMappings(functionName, 101);

        ListEventSourceMappingsResponse first = client.listEventSourceMappings(request -> request
                .functionName(functionName).maxItems(10000));
        assertEquals(100, first.eventSourceMappings().size());
        assertNotNull(first.nextMarker());

        ListEventSourceMappingsResponse second = client.listEventSourceMappings(request -> request
                .functionName(functionName).marker(first.nextMarker()));
        assertEquals(1, second.eventSourceMappings().size());
        assertNull(second.nextMarker());

        List<String> listed = new ArrayList<>(uuids(first));
        listed.addAll(uuids(second));
        assertEquals(created.stream().sorted().toList(), listed);
    }

    @Test
    void maxItemsPagesThroughTheMappings() {
        List<String> created = createMappings(functionName, 3).stream().sorted().toList();

        ListEventSourceMappingsResponse first = client.listEventSourceMappings(request -> request
                .functionName(functionName).maxItems(1));
        assertEquals(List.of(created.get(0)), uuids(first));
        assertNotNull(first.nextMarker());

        ListEventSourceMappingsResponse second = client.listEventSourceMappings(request -> request
                .functionName(functionName).maxItems(1).marker(first.nextMarker()));
        assertEquals(List.of(created.get(1)), uuids(second));
        assertNotNull(second.nextMarker());

        client.deleteEventSourceMapping(request -> request.uuid(created.get(1)));
        ListEventSourceMappingsResponse third = client.listEventSourceMappings(request -> request
                .functionName(functionName).maxItems(1).marker(second.nextMarker()));
        assertEquals(List.of(created.get(2)), uuids(third));
        assertNull(third.nextMarker());
    }

    @Test
    void aMarkerOnlyResumesTheListingThatIssuedIt() throws IOException {
        createMappings(functionName, 2);
        String otherFunction = functionName + "-other";
        LambdaFunctionUrlFixtures.createFunction(client, otherFunction, ACCOUNT, Region.of(REGION), endpoint, cleanup);
        createMappings(otherFunction, 2);
        String marker = client.listEventSourceMappings(request -> request
                .functionName(functionName).maxItems(1)).nextMarker();
        assertNotNull(marker);

        InvalidParameterValueException otherFilter = assertThrows(InvalidParameterValueException.class,
                () -> client.listEventSourceMappings(request -> request.functionName(otherFunction).marker(marker)));
        assertEquals("Invalid pagination key.", otherFilter.awsErrorDetails().errorMessage());
        InvalidParameterValueException unfiltered = assertThrows(InvalidParameterValueException.class,
                () -> client.listEventSourceMappings(request -> request.marker(marker)));
        assertEquals("Invalid pagination key.", unfiltered.awsErrorDetails().errorMessage());
        InvalidParameterValueException unknown = assertThrows(InvalidParameterValueException.class,
                () -> client.listEventSourceMappings(request -> request.marker("not-an-issued-marker")));
        assertEquals(400, unknown.statusCode());
        assertEquals("Invalid pagination key.", unknown.awsErrorDetails().errorMessage());
    }

    @Test
    void aMarkerIsBoundToTheEventSourceArnFilter() {
        String source = "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + functionName + "-shared";
        String otherSource = source + "-other";
        createMapping(functionName, source);
        createMapping(functionName, source);
        createMapping(functionName, otherSource);
        String marker = client.listEventSourceMappings(request -> request
                .functionName(functionName).eventSourceArn(source).maxItems(1)).nextMarker();
        assertNotNull(marker);
        assertEquals(1, client.listEventSourceMappings(request -> request
                .functionName(functionName).eventSourceArn(source).marker(marker)).eventSourceMappings().size());

        InvalidParameterValueException otherSourceRefused = assertThrows(InvalidParameterValueException.class,
                () -> client.listEventSourceMappings(request -> request
                        .functionName(functionName).eventSourceArn(otherSource).marker(marker)));
        assertEquals("Invalid pagination key.", otherSourceRefused.awsErrorDetails().errorMessage());
        InvalidParameterValueException noSourceRefused = assertThrows(InvalidParameterValueException.class,
                () -> client.listEventSourceMappings(request -> request.functionName(functionName).marker(marker)));
        assertEquals("Invalid pagination key.", noSourceRefused.awsErrorDetails().errorMessage());
    }

    @Test
    void maxItemsOutsideItsRangeIsRefused() {
        for (int maxItems : List.of(0, 10001)) {
            LambdaException refused = assertThrows(LambdaException.class,
                    () -> client.listEventSourceMappings(request -> request.maxItems(maxItems)));
            assertEquals(400, refused.statusCode());
            assertEquals("ValidationException", refused.awsErrorDetails().errorCode());
            String bound = maxItems < 1 ? "greater than or equal to 1" : "less than or equal to 10000";
            assertEquals("1 validation error detected: Value '" + maxItems
                    + "' at 'maxItems' failed to satisfy constraint: Member must have value " + bound,
                    refused.awsErrorDetails().errorMessage());
        }
        given().header("Authorization", AUTH).queryParam("MaxItems", "abc")
                .get("/2015-03-31/event-source-mappings").then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", equalTo("'abc' can not be converted to Integer"));
    }

    private List<String> createMappings(String function, int count) {
        List<String> uuids = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            uuids.add(createMapping(function, "arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":" + function + "-" + i));
        }
        return uuids;
    }

    private String createMapping(String function, String queueArn) {
        String uuid = client.createEventSourceMapping(request -> request.functionName(function)
                .eventSourceArn(queueArn).enabled(false)).uuid();
        cleanup.register(() -> {
            try {
                client.deleteEventSourceMapping(request -> request.uuid(uuid));
            } catch (ResourceNotFoundException ignored) {
                // A test that deletes a mapping itself leaves nothing for the cleanup to remove.
            }
        });
        return uuid;
    }

    private static List<String> uuids(ListEventSourceMappingsResponse response) {
        return response.eventSourceMappings().stream().map(EventSourceMappingConfiguration::uuid).toList();
    }
}

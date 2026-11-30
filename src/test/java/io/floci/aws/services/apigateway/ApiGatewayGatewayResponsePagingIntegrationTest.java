package io.floci.aws.services.apigateway;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.BadRequestException;
import software.amazon.awssdk.services.apigateway.model.GatewayResponse;
import software.amazon.awssdk.services.apigateway.model.GetGatewayResponsesResponse;
import software.amazon.awssdk.services.apigateway.model.NotFoundException;

import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** GetGatewayResponses honours {@code limit} and {@code position}. */
@QuarkusTest
class ApiGatewayGatewayResponsePagingIntegrationTest {

    private static final int RESPONSE_TYPE_COUNT = 21;

    private ApiGatewayClient client() {
        return AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                Apache5HttpClient.builder());
    }

    @Test
    void limitOneReturnsPositionAndFollowsToTerminalPage() {
        try (ApiGatewayClient client = client()) {
            String apiId = client.createRestApi(request -> request.name("gateway-response-paging-walk")).id();
            try {
                GetGatewayResponsesResponse first = client.getGatewayResponses(
                        request -> request.restApiId(apiId).limit(1));
                assertEquals(1, first.items().size());
                assertNotNull(first.position());

                List<String> seen = ApiGatewayPagingWalk.oneItemPerPageIds(
                        position -> client.getGatewayResponses(
                                request -> request.restApiId(apiId).limit(1).position(position)),
                        GetGatewayResponsesResponse::items, GetGatewayResponsesResponse::position,
                        response -> response.responseTypeAsString());
                assertEquals(RESPONSE_TYPE_COUNT, seen.size());
                assertEquals(RESPONSE_TYPE_COUNT, new HashSet<>(seen).size());
            } finally {
                client.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }

    @Test
    void customisedResponsesSurvivePaging() {
        try (ApiGatewayClient client = client()) {
            String apiId = client.createRestApi(request -> request.name("gateway-response-paging-custom")).id();
            try {
                client.putGatewayResponse(request -> request.restApiId(apiId).responseType("THROTTLED")
                        .statusCode("429"));

                GatewayResponse throttled = null;
                String position = null;
                do {
                    String current = position;
                    GetGatewayResponsesResponse page = client.getGatewayResponses(
                            request -> request.restApiId(apiId).limit(2).position(current));
                    for (GatewayResponse response : page.items()) {
                        if ("THROTTLED".equals(response.responseTypeAsString())) {
                            throttled = response;
                        }
                    }
                    position = page.position();
                } while (position != null);

                assertNotNull(throttled);
                assertEquals("429", throttled.statusCode());
                assertEquals(Boolean.FALSE, throttled.defaultResponse());
            } finally {
                client.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }

    @Test
    void rejectsBadInputAndKeepsParentLookupErrors() {
        try (ApiGatewayClient client = client()) {
            String apiId = client.createRestApi(request -> request.name("gateway-response-paging-errors")).id();
            try {
                GetGatewayResponsesResponse all = client.getGatewayResponses(
                        request -> request.restApiId(apiId).limit(500));
                assertEquals(RESPONSE_TYPE_COUNT, all.items().size());
                assertNull(all.position());

                assertThrows(BadRequestException.class,
                        () -> client.getGatewayResponses(request -> request.restApiId(apiId).limit(0)));
                assertThrows(BadRequestException.class,
                        () -> client.getGatewayResponses(request -> request.restApiId(apiId).position("missing")));
                assertThrows(NotFoundException.class,
                        () -> client.getGatewayResponses(request -> request.restApiId("missingapi").limit(1)));
            } finally {
                client.deleteRestApi(request -> request.restApiId(apiId));
            }
        }
    }
}

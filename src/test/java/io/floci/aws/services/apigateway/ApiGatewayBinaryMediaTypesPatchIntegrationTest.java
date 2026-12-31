package io.floci.aws.services.apigateway;

import io.floci.aws.testing.ApiGatewayRequests;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ApiGatewayRequests.getRestApi;
import static io.floci.aws.testing.ApiGatewayRequests.patchRestApi;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.not;

/**
 * {@code UpdateRestApi} patches of {@code /binaryMediaTypes/<type>}, which is how the AWS CLI and Terraform's
 * {@code aws_api_gateway_rest_api} change the types of an existing API.
 *
 * @see <a href="https://docs.aws.amazon.com/apigateway/latest/api/patch-operations.html">Patch operations</a>
 */
@QuarkusTest
class ApiGatewayBinaryMediaTypesPatchIntegrationTest {

    private static final String MEMBER = "binaryMediaTypes";

    private final List<String> apiIds = new ArrayList<>();

    @AfterEach
    void deleteApis() {
        ApiGatewayRequests.deleteRestApis(apiIds);
    }

    @Test
    void addAppendsTheUnescapedTypeOnce() {
        String apiId = createApi(List.of());

        patchRestApi(apiId, Map.of("op", "add", "path", "/binaryMediaTypes/image~1png")).statusCode(200)
                .body(MEMBER, equalTo(List.of("image/png")));
        patchRestApi(apiId, Map.of("op", "add", "path", "/binaryMediaTypes/image~1png"),
                Map.of("op", "add", "path", "/binaryMediaTypes/*~1*")).statusCode(200);

        getRestApi(apiId).body(MEMBER, equalTo(List.of("image/png", "*/*")));
    }

    @Test
    void removeDropsOnlyTheNamedType() {
        String apiId = createApi(List.of("image/png", "image/jpeg"));

        patchRestApi(apiId, Map.of("op", "remove", "path", "/binaryMediaTypes/image~1png")).statusCode(200);
        getRestApi(apiId).body(MEMBER, equalTo(List.of("image/jpeg")));

        patchRestApi(apiId, Map.of("op", "remove", "path", "/binaryMediaTypes/image~1jpeg")).statusCode(200);
        getRestApi(apiId).body("$", not(hasKey(MEMBER)));
    }

    @Test
    void replaceSwapsTheNamedTypeForTheValue() {
        String apiId = createApi(List.of("image/jpeg", "image/png"));

        patchRestApi(apiId, Map.of("op", "replace", "path", "/binaryMediaTypes/image~1jpeg",
                "value", "application/octet-stream")).statusCode(200);

        getRestApi(apiId).body(MEMBER, equalTo(List.of("application/octet-stream", "image/png")));
    }

    /** Terraform removes every old type and adds every new one in a single request. */
    @Test
    void removesAndAddsOfOneRequestApplyInOrder() {
        String apiId = createApi(List.of("image/png", "image/jpeg"));

        patchRestApi(apiId, Map.of("op", "remove", "path", "/binaryMediaTypes/image~1png"),
                Map.of("op", "remove", "path", "/binaryMediaTypes/image~1jpeg"),
                Map.of("op", "add", "path", "/binaryMediaTypes/image~1jpeg"),
                Map.of("op", "add", "path", "/binaryMediaTypes/application~1pdf")).statusCode(200);

        getRestApi(apiId).body(MEMBER, equalTo(List.of("image/jpeg", "application/pdf")));
    }

    @Test
    void aBlankTypeIsRefusedAndChangesNothing() {
        String apiId = createApi(List.of("image/png"));

        for (Map<String, String> refused : List.of(
                Map.of("op", "add", "path", "/binaryMediaTypes/"),
                Map.of("op", "replace", "path", "/binaryMediaTypes/image~1png"),
                Map.of("op", "replace", "path", "/binaryMediaTypes/image~1png", "value", ""))) {
            patchRestApi(apiId, Map.of("op", "replace", "path", "/name", "value", "changed"), refused)
                    .statusCode(400)
                    .body("__type", equalTo("BadRequestException"));
        }

        getRestApi(apiId).body(MEMBER, equalTo(List.of("image/png"))).body("name", equalTo("binary-media-types-patch"));
    }

    @Test
    void aPatchOfAnotherMemberKeepsTheTypes() {
        String apiId = createApi(List.of("image/png"));

        patchRestApi(apiId, Map.of("op", "replace", "path", "/description", "value", "changed")).statusCode(200);

        getRestApi(apiId).body(MEMBER, equalTo(List.of("image/png")));
    }

    private String createApi(List<String> binaryMediaTypes) {
        String id = ApiGatewayRequests.createRestApi(
                Map.of("name", "binary-media-types-patch", MEMBER, binaryMediaTypes));
        apiIds.add(id);
        return id;
    }
}

package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.apigatewayv2.proxy.HttpProxyInvoker;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Verifies the trailing-slash field split in the HTTP API REQUEST authorizer event, payload
 * format 1.0 ({@code buildRequestAuthorizerEventV1}).
 *
 * <p>{@code resource}, {@code path} and {@code requestContext.resourcePath} are copies of the
 * request path in this shape, because an HTTP API has no REST-style resource template, so all
 * three carry the delivered path. {@code methodArn} stays normalized: it is matched against
 * IAM-style policy resources, where a stray trailing slash silently fails an authorizer's
 * wildcards.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class BuildV2AuthorizerEventTrailingSlashTest {

    private ApiGatewayExecuteController controller;
    private HttpHeaders headers;
    private UriInfo uriInfo;

    @BeforeEach
    void setUp() {
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn("000000000000");

        headers = mock(HttpHeaders.class);
        when(headers.getRequestHeaders()).thenReturn(new MultivaluedHashMap<>());

        uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        controller = new ApiGatewayExecuteController(
                null, null, null, null,
                regionResolver, JacksonConfig.jsonMapper(), null,
                null, null, null, null, new ApiGatewayExecuteRouteContext(), null,
                null, null
        , null, null, null, new HttpProxyInvoker());
    }

    private JsonNode buildEvent(String normalizedPath, String rawRequestUri) throws Exception {
        when(uriInfo.getRequestUri()).thenReturn(new URI(rawRequestUri));
        return controller.buildRequestAuthorizerEventV1(
                "GET", normalizedPath, "abc123", "test", "us-east-1", headers, uriInfo, null);
    }

    @Test
    void deliveredPathFieldsKeepTrailingSlash() throws Exception {
        JsonNode event = buildEvent("/thing", "http://localhost:4566/api/test/thing/");
        assertEquals("/thing/", event.get("path").asString(),
                "path is the delivered request path");
        assertEquals("/thing/", event.get("resource").asString(),
                "an HTTP API has no resource template, so resource mirrors path");
        assertEquals("/thing/", event.get("requestContext").get("path").asString());
        assertEquals("/thing/", event.get("requestContext").get("resourcePath").asString(),
                "requestContext.resourcePath mirrors resource");
    }

    @Test
    void methodArnStaysNormalized() throws Exception {
        JsonNode event = buildEvent("/thing", "http://localhost:4566/api/test/thing/");
        assertTrue(event.get("methodArn").asString().endsWith("abc123/test/GET/thing"),
                "methodArn is matched against IAM-style policy resources, so it keeps the "
                        + "normalized path: was " + event.get("methodArn").asString());
    }

    @Test
    void requestWithoutTrailingSlashIsUnchanged() throws Exception {
        JsonNode event = buildEvent("/thing", "http://localhost:4566/api/test/thing");
        assertEquals("/thing", event.get("path").asString());
        assertEquals("/thing", event.get("resource").asString());
        assertEquals("/thing", event.get("requestContext").get("resourcePath").asString());
    }

    @Test
    void rootPathIsUnchanged() throws Exception {
        JsonNode event = buildEvent("/", "http://localhost:4566/api/test/");
        assertEquals("/", event.get("path").asString());
        assertEquals("/", event.get("resource").asString());
    }
}

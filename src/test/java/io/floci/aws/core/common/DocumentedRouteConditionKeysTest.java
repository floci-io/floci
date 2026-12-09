package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A request a documented route takes gives a condition key a member's value only where its route locates the member:
 * S3 Tables' Iceberg routes give {@code s3tables:namespace} the namespace their path names, never a {@code namespace}
 * query parameter, which only the S3 Tables API's own requests carry it in.
 */
class DocumentedRouteConditionKeysTest {

    private static final String BUCKET = "arn:aws:s3tables:us-east-1:111111111111:bucket/lake";
    private static final String ENCODED_BUCKET = URLEncoder.encode(BUCKET, StandardCharsets.UTF_8);
    private static final String PREFIX = "/iceberg/v1/" + ENCODED_BUCKET;
    private static final String NAMESPACE_KEY = "s3tables:namespace";

    private IamConditionContextResolver resolver;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        resolver = new IamConditionContextResolver(mock(Instance.class), mock(Instance.class), mock(Instance.class),
                mock(Instance.class), mock(Instance.class), spellings, mock(Instance.class), new RequestContext(),
                new RegionResolver("us-east-1", "111111111111"), mock(EmulatorConfig.class), null,
                mock(ResolvedServiceCatalog.class));
    }

    @Test
    void anIcebergRouteGivesTheNamespaceItsPathNames() {
        assertEquals(List.of("analytics"), namespace("s3tables:ListTables",
                iceberg("GET", PREFIX + "/namespaces/analytics/tables", Map.of())));
        assertEquals(List.of("analytics"), namespace("s3tables:GetTable",
                iceberg("HEAD", PREFIX + "/namespaces/analytics/tables/events", Map.of())));
    }

    @Test
    void anIcebergRouteReadsNoNamespaceQueryParameterACallerAdds() {
        assertEquals(List.of("analytics"), namespace("s3tables:ListTables",
                iceberg("GET", PREFIX + "/namespaces/analytics/tables", Map.of("namespace", "sales"))));
        assertEquals(List.of("analytics"), namespace("s3tables:GetTable",
                iceberg("HEAD", PREFIX + "/namespaces/analytics/tables/events", Map.of("namespace", "sales"))));
    }

    @Test
    void theS3TablesApiStillGivesItsNamespaceQueryParameter() {
        ContainerRequestContext request = request("GET", "/tables/" + ENCODED_BUCKET, Map.of("namespace", "sales"),
                null);
        assertEquals(List.of("sales"), namespace("s3tables:ListTables", request));
    }

    private List<String> namespace(String action, ContainerRequestContext request) {
        return resolver.resolve("s3tables", action, request).get(NAMESPACE_KEY);
    }

    /** A request S3 Tables' route filter moved under its internal prefix, taken by its documented Iceberg route. */
    private static ContainerRequestContext iceberg(String method, String path, Map<String, String> parameters) {
        ContainerRequestContext request = request(method, path, parameters, "/_s3tables");
        if (IamActionRegistry.takenByDocumentedRoute("s3tables", request)) {
            IamConditionContextResolver.readNoMembers(request);
        }
        return request;
    }

    private static ContainerRequestContext request(String method, String path, Map<String, String> parameters,
                                                   String internalPrefix) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        Map<String, Object> properties = new HashMap<>();
        when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.<String>getArgument(0)));
        doAnswer(call -> properties.put(call.getArgument(0), call.getArgument(1)))
                .when(request).setProperty(anyString(), any());
        if (internalPrefix != null) {
            properties.put(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY, internalPrefix);
        }
        String routed = internalPrefix == null ? path : internalPrefix + path;
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        parameters.forEach(query::add);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(uriInfo.getPath()).thenReturn(routed);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost" + routed));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getMethod()).thenReturn(method);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        return request;
    }
}

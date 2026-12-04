package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.SignedServiceRoute;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.IamActionRegistry;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Amazon S3 Tables' Iceberg REST endpoint is checked by the routes vendored from AWS's S3 User Guide: each operation
 * as the S3 Tables action the guide gives it first, on the table bucket its {@code {prefix}} names (GetConfig's
 * {@code warehouse}), or on the table its path names by that bucket, its namespace and its name.
 */
class S3TablesIcebergRoutesTest {

    private static final String BUCKET = "arn:aws:s3tables:us-east-1:111111111111:bucket/lake";
    private static final String TABLE = BUCKET + "/table/6f1c2a7e-1d0b-4c55-9e0f-2b8a3c4d5e6f";
    private static final String PREFIX = "/iceberg/v1/" + URLEncoder.encode(BUCKET, StandardCharsets.UTF_8);
    private static final String EVENTS = PREFIX + "/namespaces/analytics/tables/events";

    private static final StoredResourceArns STORED = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "s3tables";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return "Table".equals(type) && names.equals(List.of(BUCKET, "analytics", "events"))
                    ? Optional.of(TABLE) : Optional.empty();
        }
    };

    private final IamActionRegistry registry = new IamActionRegistry();

    @Test
    void eachOperationIsCheckedAsTheFirstActionTheGuideGivesIt() {
        assertEquals("s3tables:GetTableBucket", action("GET", "/iceberg/v1/config", BUCKET));
        assertEquals("s3tables:ListNamespaces", action("GET", PREFIX + "/namespaces", null));
        assertEquals("s3tables:CreateNamespace", action("POST", PREFIX + "/namespaces", null));
        assertEquals("s3tables:GetNamespace", action("GET", PREFIX + "/namespaces/analytics", null));
        assertEquals("s3tables:GetNamespace", action("HEAD", PREFIX + "/namespaces/analytics", null));
        assertEquals("s3tables:DeleteNamespace", action("DELETE", PREFIX + "/namespaces/analytics", null));
        assertEquals("s3tables:ListTables", action("GET", PREFIX + "/namespaces/analytics/tables", null));
        assertEquals("s3tables:CreateTable", action("POST", PREFIX + "/namespaces/analytics/tables", null));
        assertEquals("s3tables:GetTableMetadataLocation", action("GET", EVENTS, null));
        assertEquals("s3tables:GetTable", action("HEAD", EVENTS, null));
        assertEquals("s3tables:UpdateTableMetadataLocation", action("POST", EVENTS, null));
        assertEquals("s3tables:DeleteTable", action("DELETE", EVENTS, null));
        assertEquals("s3tables:RenameTable", action("POST", PREFIX + "/tables/rename", null));
    }

    @Test
    void aBucketOperationIsCheckedOnTheBucketItsPrefixOrWarehouseNames() {
        assertEquals(List.of(BUCKET), resources("s3tables:ListNamespaces", request("GET", PREFIX + "/namespaces",
                null), null));
        assertEquals(List.of(BUCKET), resources("s3tables:CreateTable", request("POST",
                PREFIX + "/namespaces/analytics/tables", null), null));
        assertEquals(List.of(BUCKET), resources("s3tables:GetTableBucket", request("GET", "/iceberg/v1/config",
                BUCKET), null));
    }

    @Test
    void aTableOperationIsCheckedOnTheTableItsPathNames() {
        for (String method : List.of("GET", "POST", "DELETE")) {
            String operation = registry.resolveRoute("s3tables", request(method, EVENTS, null));
            assertEquals(List.of(TABLE), resources(operation, request(method, EVENTS, null), STORED), operation);
        }
        assertEquals(List.of(TABLE), resources("s3tables:GetTable", request("HEAD", EVENTS, null), STORED));
    }

    /**
     * An Iceberg request carries an S3 Tables member only where its route locates it, so a {@code tableArn} a caller
     * adds to the query of a table's route, which {@code GetTable} reads on its own route, names no other table.
     */
    @Test
    void aMemberTheRouteDoesNotLocateIsNotReadFromTheQuery() {
        String other = BUCKET + "/table/0a1b2c3d-4e5f-4a6b-8c7d-9e0f1a2b3c4d";
        ContainerRequestContext request = requestWithQuery("HEAD", EVENTS, Map.of("tableArn", other,
                "tableBucketARN", "arn:aws:s3tables:us-east-1:111111111111:bucket/other", "name", "orders"));
        assertEquals(List.of(TABLE), resources("s3tables:GetTable", request, STORED));
    }

    /**
     * A rename names its table in its Iceberg body alone, which nothing reads from another API's request, so it is
     * checked on the tables of the bucket its {@code {prefix}} names, whatever table a query parameter names.
     */
    @Test
    void aRenameIsCheckedOnTheTablesOfTheBucketItsPrefixNames() {
        assertEquals(List.of(BUCKET + "/table/*"), resources("s3tables:RenameTable",
                request("POST", PREFIX + "/tables/rename", null), STORED));
        ContainerRequestContext named = requestWithQuery("POST", PREFIX + "/tables/rename", Map.of("namespace",
                "analytics", "name", "events", "tableBucketARN", BUCKET));
        assertEquals(List.of(BUCKET + "/table/*"), resources("s3tables:RenameTable", named, STORED));
    }

    private String action(String method, String path, String warehouse) {
        return registry.resolveRoute("s3tables", request(method, path, warehouse));
    }

    private static List<String> resources(String operation, ContainerRequestContext request,
                                          StoredResourceArns stored) {
        return RequestResources.of(operation, request, "aws", "us-east-1", "111111111111", stored,
                IamActionRegistry.pathLabels("s3tables", request));
    }

    private static ContainerRequestContext request(String method, String path, String warehouse) {
        return requestWithQuery(method, path, warehouse == null ? Map.of() : Map.of("warehouse", warehouse));
    }

    /** A request S3 Tables' route filter moved under its internal prefix, as the endpoint's are. */
    private static ContainerRequestContext requestWithQuery(String method, String path,
                                                            Map<String, String> parameters) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        parameters.forEach(query::add);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(uriInfo.getPath()).thenReturn("/_s3tables" + path);
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost/_s3tables" + path));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getMethod()).thenReturn(method);
        when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
        when(request.getProperty(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY)).thenReturn("/_s3tables");
        return request;
    }
}

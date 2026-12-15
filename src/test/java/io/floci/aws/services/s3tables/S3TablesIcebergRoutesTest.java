package io.floci.aws.services.s3tables;

import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.testing.MockRoutedRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Amazon S3 Tables' Iceberg REST endpoint is checked by the routes vendored from AWS's S3 User Guide: each operation
 * as the S3 Tables action the guide gives it first, with the actions the guide gives after it as companions, on the
 * table bucket its {@code {prefix}} names (GetConfig's {@code warehouse}), or on the table its path names by that
 * bucket, its namespace and its name, where AWS's own checks of the endpoint send them, or a rename's body, where the
 * translations of a rename into S3 Tables' put them.
 */
class S3TablesIcebergRoutesTest {

    private static final String BUCKET = "arn:aws:s3tables:us-east-1:111111111111:bucket/lake";
    private static final String TABLE = BUCKET + "/table/6f1c2a7e-1d0b-4c55-9e0f-2b8a3c4d5e6f";
    private static final String PREFIX = "/iceberg/v1/" + URLEncoder.encode(BUCKET, StandardCharsets.UTF_8);
    private static final String EVENTS = PREFIX + "/namespaces/analytics/tables/events";
    private static final String OPEN_TABLE = "arn:aws:s3tables:us-east-1:111111111111:bucket/*/table/*";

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
     * A rename names the table it renames as its body's {@code source}, which its route locates as S3 Tables'
     * {@code namespace} and {@code name}, so it is checked on that table of the bucket its {@code {prefix}} names, or,
     * where the bucket holds no such table, on a table's ARN with its id open, as a request naming no stored table is.
     * Its {@code destination} names none. A namespace of more than one level, which S3 Tables does not have, or a query
     * parameter gives it no namespace, so it names no table at all.
     */
    @Test
    void aRenameIsCheckedOnTheTableItsBodysSourceNames() {
        String rename = PREFIX + "/tables/rename";
        assertEquals(List.of(TABLE), resources("s3tables:RenameTable", request("POST", rename, Map.of(),
                "{\"source\": {\"namespace\": [\"analytics\"], \"name\": \"events\"},"
                        + " \"destination\": {\"namespace\": [\"archive\"], \"name\": \"events\"}}"), STORED));
        assertEquals(List.of(OPEN_TABLE), resources("s3tables:RenameTable", request("POST", rename, Map.of(),
                "{\"source\": {\"namespace\": [\"archive\"], \"name\": \"events\"},"
                        + " \"destination\": {\"namespace\": [\"analytics\"], \"name\": \"events\"}}"), STORED));
        assertEquals(List.of(), resources("s3tables:RenameTable", request("POST", rename, Map.of(),
                "{\"source\": {\"namespace\": [\"analytics\", \"daily\"], \"name\": \"events\"}}"), STORED));
        ContainerRequestContext named = requestWithQuery("POST", rename, Map.of("namespace", "analytics", "name",
                "events", "tableBucketARN", BUCKET));
        assertEquals(List.of(), resources("s3tables:RenameTable", named, STORED));
    }

    /**
     * Every request of a route needs the actions the guide gives after its operation's own, as companions, each on a
     * table, the one type the Service Reference gives it, and a route given only its own needs none besides.
     */
    @Test
    void aRouteNeedsTheActionsTheGuideGivesAfterItsOwn() {
        assertEquals(List.of("s3tables:PutTableData"), companions("POST", PREFIX + "/namespaces/analytics/tables"));
        assertEquals(List.of("s3tables:GetTableData"), companions("GET", EVENTS));
        assertEquals(List.of("s3tables:PutTableData", "s3tables:GetTableData"), companions("POST", EVENTS));
        assertEquals(List.of(), companions("DELETE", EVENTS));
        assertEquals(List.of(), companions("POST", PREFIX + "/tables/rename"));
        ContainerRequestContext load = request("GET", EVENTS, null);
        assertEquals(List.of(List.of("Table")), IamActionRegistry.routeMembers(registry.resolveRoute("s3tables", load),
                load).companions().stream().map(IamAuthorizedActions.Companion::types).toList());
    }

    private List<String> companions(String method, String path) {
        ContainerRequestContext request = request(method, path, null);
        return IamActionRegistry.routeMembers(registry.resolveRoute("s3tables", request), request).companions()
                .stream().map(IamAuthorizedActions.Companion::action).toList();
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

    private static ContainerRequestContext requestWithQuery(String method, String path,
                                                            Map<String, String> parameters) {
        return request(method, path, parameters, null);
    }

    /**
     * A request S3 Tables' route filter moved under its internal prefix, as the endpoint's are, sending {@code body}.
     */
    private static ContainerRequestContext request(String method, String path, Map<String, String> parameters,
                                                   String body) {
        return MockRoutedRequests.request(method, path, parameters, "/_s3tables", body);
    }
}

package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.testing.MockRoutedRequests;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A request a documented route takes gives a member a value only where its route locates the member: S3 Tables'
 * Iceberg routes give {@code s3tables:namespace} the namespace their path names, or a rename's body names as its
 * source, never a {@code namespace} query parameter, which only the S3 Tables API's own requests carry it in; Glue's
 * name the database and the table they are checked on in their path, or a create's body.
 */
class DocumentedRouteMembersTest {

    private static final String BUCKET = "arn:aws:s3tables:us-east-1:111111111111:bucket/lake";
    private static final String ENCODED_BUCKET = URLEncoder.encode(BUCKET, StandardCharsets.UTF_8);
    private static final String PREFIX = "/iceberg/v1/" + ENCODED_BUCKET;
    private static final String NAMESPACE_KEY = "s3tables:namespace";
    private static final String TABLE_NAME_KEY = "s3tables:tableName";
    private static final String GLUE_CATALOG = "arn:aws:glue:us-east-1:111111111111:catalog";
    private static final String DATABASE = "arn:aws:glue:us-east-1:111111111111:database/analytics";
    private static final String GLUE_TABLE = "arn:aws:glue:us-east-1:111111111111:table/analytics/events";
    private static final String NAMESPACES = "/iceberg/v1/catalogs/:/namespaces";
    private static final String EVENTS = NAMESPACES + "/analytics/tables/events";

    private final IamActionRegistry registry = new IamActionRegistry();

    private IamConditionContextResolver resolver;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        resolver = new IamConditionContextResolver(mock(Instance.class), mock(Instance.class), mock(Instance.class),
                mock(Instance.class), mock(Instance.class), spellings, mock(Instance.class), mock(Instance.class),
                new RequestContext(), new RegionResolver("us-east-1", "111111111111"), mock(EmulatorConfig.class),
                null, mock(ResolvedServiceCatalog.class));
    }

    @Test
    void anIcebergRouteGivesTheNamespaceItsPathNames() {
        assertEquals(List.of("analytics"), namespace("s3tables:ListTables",
                iceberg("GET", PREFIX + "/namespaces/analytics/tables", Map.of(), null)));
        assertEquals(List.of("analytics"), namespace("s3tables:GetTable",
                iceberg("HEAD", PREFIX + "/namespaces/analytics/tables/events", Map.of(), null)));
    }

    /**
     * A rename names the table it renames as its body's {@code source}, whose namespace and name its route locates,
     * so the keys take them, never its {@code destination}'s.
     */
    @Test
    void anIcebergRenameGivesTheNamespaceAndNameItsBodysSourceNames() {
        Map<String, List<String>> keys = resolver.resolve("s3tables", "s3tables:RenameTable",
                iceberg("POST", PREFIX + "/tables/rename", Map.of(), "{\"source\": {\"namespace\": [\"analytics\"], "
                        + "\"name\": \"events\"}, \"destination\": {\"namespace\": [\"archive\"], "
                        + "\"name\": \"old\"}}"));
        assertEquals(List.of("analytics"), keys.get(NAMESPACE_KEY));
        assertEquals(List.of("events"), keys.get(TABLE_NAME_KEY));
    }

    /** The S3 Tables API's own rename names its table in its path, whose labels the keys take. */
    @Test
    void theS3TablesApiGivesTheNamespaceAndNameItsPathNames() {
        Map<String, List<String>> keys = resolver.resolve("s3tables", "s3tables:RenameTable",
                MockRoutedRequests.request("PUT", "/tables/" + ENCODED_BUCKET + "/analytics/events/rename", Map.of(),
                        null, "{\"newName\": \"old\"}"));
        assertEquals(List.of("analytics"), keys.get(NAMESPACE_KEY));
        assertEquals(List.of("events"), keys.get(TABLE_NAME_KEY));
    }

    @Test
    void anIcebergRouteReadsNoNamespaceQueryParameterACallerAdds() {
        assertEquals(List.of("analytics"), namespace("s3tables:ListTables",
                iceberg("GET", PREFIX + "/namespaces/analytics/tables", Map.of("namespace", "sales"), null)));
        assertEquals(List.of("analytics"), namespace("s3tables:GetTable",
                iceberg("HEAD", PREFIX + "/namespaces/analytics/tables/events", Map.of("namespace", "sales"), null)));
    }

    @Test
    void theS3TablesApiStillGivesItsNamespaceQueryParameter() {
        ContainerRequestContext request = MockRoutedRequests.request("GET", "/tables/" + ENCODED_BUCKET,
                Map.of("namespace", "sales"), null, null);
        assertEquals(List.of("sales"), namespace("s3tables:ListTables", request));
    }

    /**
     * A GetTable naming its table by {@code tableArn} is checked on that table, whatever {@code namespace} and
     * {@code name} it gives too, as the table of request resources reads it, so the keys take neither, and the request
     * gives none: they would be of a table it does not read. Without a {@code tableArn} they are the table's it reads.
     */
    @Test
    void theS3TablesApiReadsNoKeyFromWhatATableArnOverrides() {
        Map<String, String> found = Map.of("tableBucketARN", BUCKET, "namespace", "analytics", "name", "events");
        Map<String, List<String>> named = resolver.resolve("s3tables", "s3tables:GetTable",
                MockRoutedRequests.request("GET", "/get-table", found, null, null));
        assertEquals(List.of("analytics"), named.get(NAMESPACE_KEY));
        assertEquals(List.of("events"), named.get(TABLE_NAME_KEY));
        Map<String, String> byArn = new HashMap<>(found);
        byArn.put("tableArn", BUCKET + "/table/0123456789abcdef");
        assertNull(resolver.resolve("s3tables", "s3tables:GetTable",
                MockRoutedRequests.request("GET", "/get-table", byArn, null, null)));
    }

    /**
     * Glue's Iceberg routes name a namespace's database and a table of it in the labels of their path, which Apache
     * Iceberg's Glue catalog gives the Glue request each route is checked as, so a request is checked on them as well
     * as on the account's Data Catalog; listing the namespaces names none.
     */
    @Test
    void aGlueIcebergRouteIsCheckedOnTheDatabaseAndTheTableItsPathNames() {
        for (String method : List.of("GET", "HEAD", "POST", "DELETE")) {
            assertEquals(Set.of(GLUE_CATALOG, DATABASE, GLUE_TABLE), glueResources(method, EVENTS, "{}"), method);
        }
        assertEquals(Set.of(GLUE_CATALOG, DATABASE), glueResources("GET", NAMESPACES + "/analytics", null));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE), glueResources("DELETE", NAMESPACES + "/analytics", null));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE), glueResources("POST", NAMESPACES + "/analytics/properties",
                "{}"));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE), glueResources("GET", NAMESPACES + "/analytics/tables", null));
        assertEquals(Set.of(GLUE_CATALOG), glueResources("GET", NAMESPACES, null));
    }

    /**
     * A create names what it creates in its body, a namespace as {@code namespace} and a table as {@code name}, which
     * Glue's Iceberg routes read there, a name of another JSON type as text and a JSON null as {@code null}, as the
     * handler reads it and creates it; a Glue member a caller adds to the Iceberg body names nothing.
     */
    @Test
    void aGlueIcebergCreateIsCheckedOnWhatItsBodyNames() {
        assertEquals(Set.of(GLUE_CATALOG, DATABASE), glueResources("POST", NAMESPACES,
                "{\"namespace\": [\"analytics\"], \"DatabaseInput\": {\"Name\": \"decoy\"}}"));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE, GLUE_TABLE), glueResources("POST", NAMESPACES + "/analytics/tables",
                "{\"name\": \"events\", \"Name\": \"decoy\", \"schema\": {\"type\": \"struct\", \"fields\": []}}"));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE, GLUE_TABLE.replace("events", "2024")),
                glueResources("POST", NAMESPACES + "/analytics/tables", "{\"name\": 2024}"));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE.replace("analytics", "null")),
                glueResources("POST", NAMESPACES, "{\"namespace\": [null]}"));
        assertEquals(Set.of(GLUE_CATALOG, DATABASE, GLUE_TABLE.replace("events", "null")),
                glueResources("POST", NAMESPACES + "/analytics/tables", "{\"name\": null}"));
    }

    private Set<String> glueResources(String method, String path, String body) {
        ContainerRequestContext request = iceberg("glue", "/_glueiceberg", method, path, Map.of(), body);
        return Set.copyOf(RequestResources.of(registry.resolveRoute("glue", request), request, "aws", "us-east-1",
                "111111111111", null, IamActionRegistry.pathLabels("glue", request)));
    }

    private List<String> namespace(String action, ContainerRequestContext request) {
        return resolver.resolve("s3tables", action, request).get(NAMESPACE_KEY);
    }

    /** A request S3 Tables' route filter moved under its internal prefix, taken by its documented Iceberg route. */
    private static ContainerRequestContext iceberg(String method, String path, Map<String, String> parameters,
                                                   String body) {
        return iceberg("s3tables", "/_s3tables", method, path, parameters, body);
    }

    /**
     * A request the route filter of {@code scope}'s Iceberg REST endpoint moved under {@code internalPrefix}, taken by
     * its documented route as the IAM filter takes it.
     */
    private static ContainerRequestContext iceberg(String scope, String internalPrefix, String method, String path,
                                                   Map<String, String> parameters, String body) {
        ContainerRequestContext request = MockRoutedRequests.request(method, path, parameters, internalPrefix, body);
        if (IamActionRegistry.takenByDocumentedRoute(scope, request)) {
            IamConditionContextResolver.readNoMembers(request);
        }
        return request;
    }
}

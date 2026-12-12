package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.S3Table;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.glue.iceberg.S3TablesIcebergCatalog.arnPrefix;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** How S3 Tables' Iceberg REST catalog reads its table bucket from a prefix, and what it refuses before any store. */
class S3TablesIcebergCatalogTest {

    private static final String BUCKET = "arn:aws:s3tables:us-west-2:000000000000:bucket/lake";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private S3TablesService s3Tables;
    private GlueIcebergCatalog glueCatalog;
    private RegionResolver regionResolver;
    private S3TablesIcebergCatalog catalog;

    @BeforeEach
    void setUp() {
        s3Tables = Mockito.mock(S3TablesService.class);
        glueCatalog = Mockito.mock(GlueIcebergCatalog.class);
        regionResolver = Mockito.mock(RegionResolver.class);
        when(regionResolver.getRegion()).thenReturn("us-west-2");
        catalog = new S3TablesIcebergCatalog(glueCatalog, s3Tables, regionResolver, mapper);
    }

    @Test
    void aPrefixIsTheUrlEncodedArnOfATableBucket() {
        String prefix = arnPrefix(BUCKET);
        assertEquals("arn%3Aaws%3As3tables%3Aus-west-2%3A000000000000%3Abucket%2Flake", prefix);

        AwsArnUtils.Arn arn = S3TablesIcebergCatalog.prefixArn(prefix);
        assertEquals(BUCKET, arn.toString());
        assertEquals("us-west-2", arn.region());
        assertEquals("000000000000", arn.accountId());
    }

    @Test
    void aPrefixThatIsNoTableBucketArnIsABadRequest() {
        for (String prefix : new String[] {"lake", arnPrefix(BUCKET + "/table/1234"), arnPrefix(BUCKET.replace(
                "s3tables", "s3")), arnPrefix("arn:aws:s3tables::000000000000:bucket/lake"), "arn%3Aaws%3A%zz"}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> S3TablesIcebergCatalog.prefixArn(prefix), prefix);
            assertEquals(400, refused.code(), prefix);
            assertEquals("BadRequestException", refused.type(), prefix);
        }
    }

    @Test
    void theStoreIsTheBucketInTheRegionTheRequestIsSignedFor() {
        catalog.listNamespaces(arnPrefix(BUCKET), null);

        verify(s3Tables).getTableBucket(BUCKET, "us-west-2");
        verify(glueCatalog).listNamespaces(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), isNull());
    }

    @Test
    void aBucketArnOfAnotherRegionIsLookedUpInTheSignedOne() {
        when(regionResolver.getRegion()).thenReturn("us-east-1");

        catalog.listNamespaces(arnPrefix(BUCKET), null);

        verify(s3Tables).getTableBucket(BUCKET, "us-east-1");
        verify(s3Tables, never()).getTableBucket(BUCKET, "us-west-2");
    }

    @Test
    void anUnknownTableBucketIsNoSuchWarehouse() {
        when(s3Tables.getTableBucket(BUCKET, "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The table bucket does not exist.", 404));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.listNamespaces(arnPrefix(BUCKET), null));

        assertEquals(404, missing.code());
        assertEquals("NoSuchWarehouseException", missing.type());
        verify(glueCatalog, never()).listNamespaces(any(IcebergCatalogStore.class), anyString(), any());
    }

    @Test
    void theConfigOfAWarehouseOverridesThePrefixWithItsEncodedArn() {
        ObjectNode config = catalog.config(BUCKET);

        assertEquals(arnPrefix(BUCKET), JsonNodes.asText(config.path("overrides").path("prefix")));
        List<String> endpoints = new ArrayList<>();
        config.path("endpoints").forEach(endpoint -> endpoints.add(JsonNodes.asText(endpoint)));
        assertEquals("GET /v1/{prefix}/namespaces", endpoints.get(0));
        assertTrue(endpoints.contains("HEAD /v1/{prefix}/namespaces/{namespace}"), endpoints.toString());
        assertTrue(endpoints.contains("POST /v1/{prefix}/tables/rename"), endpoints.toString());
        assertFalse(endpoints.contains("POST /v1/{prefix}/namespaces/{namespace}/properties"), endpoints.toString());
        IcebergRestException none = assertThrows(IcebergRestException.class, () -> catalog.config(null));
        assertEquals(400, none.code());
    }

    @Test
    void aStagedCreateIsRefusedBeforeTheStoreCreatesAnything() {
        IcebergRestException refused = assertThrows(IcebergRestException.class,
                () -> catalog.createTable(arnPrefix(BUCKET), "sales",
                        mapper.readTree("{\"name\":\"orders\",\"stage-create\":true}")));

        assertEquals(400, refused.code());
        assertEquals("BadRequestException", refused.type());
        verify(glueCatalog, never()).createTable(any(IcebergCatalogStore.class), anyString(), anyString(), any());
        verify(s3Tables, never()).createTable(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aStageCreateThatIsNoBooleanIsABadRequest() {
        for (String value : new String[] {"{}", "\"false\"", "0", "[]"}) {
            String request = "{\"name\":\"orders\",\"stage-create\":" + value + "}";
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> catalog.createTable(arnPrefix(BUCKET), "sales", mapper.readTree(request)), request);

            assertEquals(400, refused.code(), request);
            assertEquals("BadRequestException", refused.type(), request);
            assertEquals("Cannot parse to a boolean value: stage-create: " + value, refused.getMessage(), request);
        }
        verify(glueCatalog, never()).createTable(any(IcebergCatalogStore.class), anyString(), anyString(), any());
    }

    @Test
    void aCommitIsOneThatCreatesNoTable() {
        JsonNode request = mapper.readTree("{\"requirements\":[{\"type\":\"assert-create\"}],\"updates\":[]}");

        catalog.commitTable(arnPrefix(BUCKET), "sales", "orders", request);

        verify(glueCatalog).commitTable(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), eq(S3TablesIcebergCatalog.NO_STAGED_CREATE),
                eq("sales"), eq("orders"), eq(request));
    }

    @Test
    void aCreateWithoutStageCreateIsRefusedAsARequiredField() {
        for (String request : new String[] {"{\"name\":\"orders\"}", "{\"name\":\"orders\",\"stage-create\":null}"}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> catalog.createTable(arnPrefix(BUCKET), "sales", mapper.readTree(request)), request);

            assertEquals(400, refused.code(), request);
            assertEquals("required_field_is_null", refused.type(), request);
            assertEquals("stage-create is a required field and cannot be null", refused.getMessage(), request);
        }
        verify(glueCatalog, never()).createTable(any(IcebergCatalogStore.class), anyString(), anyString(), any());
    }

    @Test
    void aMissingTableIsS3TablesNoSuchTable() {
        when(s3Tables.getTable(BUCKET, "sales", "orders", "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The specified table does not exist.", 404));
        IcebergRestException glueMissing = IcebergRestException.noSuchTable("sales", "orders");
        when(glueCatalog.loadTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString(), isNull()))
                .thenThrow(glueMissing);
        doThrow(glueMissing).when(glueCatalog)
                .tableExists(any(IcebergCatalogStore.class), anyString(), anyString(), anyString());
        when(glueCatalog.commitTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString(), anyString(),
                any()))
                .thenThrow(glueMissing);
        doThrow(glueMissing).when(glueCatalog)
                .dropTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString());

        for (Runnable operation : new Runnable[] {
                () -> catalog.loadTable(arnPrefix(BUCKET), "sales", "orders", null),
                () -> catalog.tableExists(arnPrefix(BUCKET), "sales", "orders"),
                () -> catalog.commitTable(arnPrefix(BUCKET), "sales", "orders", mapper.createObjectNode()),
                () -> catalog.dropTable(arnPrefix(BUCKET), "sales", "orders", "true")}) {
            IcebergRestException missing = assertThrows(IcebergRestException.class, operation::run);

            assertEquals(404, missing.code());
            assertEquals("no_such_table", missing.type());
            assertEquals("The specified table does not exist.", missing.getMessage());
        }
    }

    @Test
    void aTableWithoutAMetadataLocationIsAnInvalidLocation() {
        S3Table bare = Mockito.mock(S3Table.class);
        when(bare.getWarehouseLocation()).thenReturn("s3://bare--table-s3");
        when(s3Tables.getTable(BUCKET, "sales", "bare", "us-west-2")).thenReturn(bare);
        when(glueCatalog.loadTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString(), isNull()))
                .thenThrow(IcebergRestException.noSuchTable("sales", "bare"));

        IcebergRestException refused = assertThrows(IcebergRestException.class,
                () -> catalog.loadTable(arnPrefix(BUCKET), "sales", "bare", null));

        assertEquals(400, refused.code());
        assertEquals("invalid_metadata_location", refused.type());
        assertEquals("The specified metadata location is not valid.", refused.getMessage());
    }

    @Test
    void aTableThatGainedAMetadataLocationSinceTheLoadStaysNotFound() {
        S3Table created = Mockito.mock(S3Table.class);
        when(created.getWarehouseLocation()).thenReturn("s3://created--table-s3");
        when(created.getMetadataLocation()).thenReturn("s3://created--table-s3/metadata/00000-a.metadata.json");
        when(s3Tables.getTable(BUCKET, "sales", "created", "us-west-2")).thenReturn(created);
        when(glueCatalog.loadTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString(), isNull()))
                .thenThrow(IcebergRestException.noSuchTable("sales", "created"));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.loadTable(arnPrefix(BUCKET), "sales", "created", null));

        assertEquals("no_such_table", missing.type());
    }

    @Test
    void aMissingNamespaceKeepsItsType() {
        when(glueCatalog.loadTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString(), isNull()))
                .thenThrow(IcebergRestException.noSuchNamespace("sales"));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.loadTable(arnPrefix(BUCKET), "sales", "orders", null));

        assertEquals("NoSuchNamespaceException", missing.type());
    }

    @Test
    void aNamespaceIsCheckedInTheBucketsStore() {
        catalog.namespaceExists(arnPrefix(BUCKET), "sales");

        verify(glueCatalog).namespaceExists(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), eq("sales"));
    }

    @Test
    void aRenameMovesTheSourceTableToTheDestinationWithoutAVersionToken() {
        when(s3Tables.getTable(BUCKET, "archive", "orders_2024", "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The table does not exist.", 404));

        catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders", "archive",
                "orders_2024")));

        verify(s3Tables).getNamespace(BUCKET, "archive", "us-west-2");
        verify(s3Tables).renameTable(BUCKET, "sales", "orders", "archive", "orders_2024", null, "us-west-2");
    }

    @Test
    void aRenameToItsOwnNameFindsNoConflict() {
        catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders", "sales", "orders")));

        verify(s3Tables).renameTable(BUCKET, "sales", "orders", "sales", "orders", null, "us-west-2");
    }

    @Test
    void aRenameNamingNoTableIdentifierIsABadRequest() {
        for (String request : new String[] {"{}", "{\"source\":{\"namespace\":[\"sales\"],\"name\":\"orders\"}}",
                rename("[]", "orders", "archive", "orders"), rename("\"sales\"", "orders", "archive", "orders"),
                rename("[\"sales\"]", "", "archive", "orders"), rename("[\"sales\"]", "orders", "archive", " "),
                rename("[\"sales\",\"eu\"]", "orders", "archive", "orders"),
                rename("[1]", "orders", "archive", "orders"),
                rename("{\"level\":\"sales\"}", "orders", "archive", "orders"),
                rename("[\"sales\\u001Feu\"]", "orders", "archive", "orders"),
                rename("[\"sales\"]", "orders", "archive\\u001Feu", "orders"),
                rename("[\"\"]", "orders", "archive", "orders"), rename("[\"sales\"]", "orders", " ", "orders")}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(request)), request);

            assertEquals(400, refused.code(), request);
            assertEquals("BadRequestException", refused.type(), request);
        }
        IcebergRestException empty = assertThrows(IcebergRestException.class,
                () -> catalog.renameTable(arnPrefix(BUCKET), null));
        assertEquals("A request body is required", empty.getMessage());
        verify(s3Tables, never()).renameTable(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRenameOfAMissingTableIsS3TablesNoSuchTable() {
        when(s3Tables.getTable(BUCKET, "sales", "orders", "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The namespace does not exist.", 404));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders",
                        "archive", "orders"))));

        assertEquals(404, missing.code());
        assertEquals("no_such_table", missing.type());
        assertEquals("The specified table does not exist.", missing.getMessage());
        verify(s3Tables, never()).renameTable(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRenameIntoAMissingNamespaceIsNoSuchNamespace() {
        when(s3Tables.getNamespace(BUCKET, "archive", "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The namespace does not exist.", 404));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders",
                        "archive", "orders"))));

        assertEquals(404, missing.code());
        assertEquals("NoSuchNamespaceException", missing.type());
        verify(s3Tables, never()).renameTable(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aDestinationNamespaceDeletedDuringARenameIsNoSuchNamespace() {
        when(s3Tables.getTable(BUCKET, "archive", "orders", "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The table does not exist.", 404));
        when(s3Tables.getNamespace(BUCKET, "archive", "us-west-2"))
                .thenReturn(null)
                .thenThrow(new AwsException("NotFoundException", "The namespace does not exist.", 404));
        when(s3Tables.renameTable(BUCKET, "sales", "orders", "archive", "orders", null, "us-west-2"))
                .thenThrow(new AwsException("NotFoundException", "The namespace does not exist.", 404));

        IcebergRestException missing = assertThrows(IcebergRestException.class,
                () -> catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders",
                        "archive", "orders"))));

        assertEquals(404, missing.code());
        assertEquals("NoSuchNamespaceException", missing.type());
    }

    @Test
    void aRenameOntoATableThatExistsIsAlreadyExists() {
        S3Table existing = Mockito.mock(S3Table.class);
        when(existing.getWarehouseLocation()).thenReturn("s3://existing--table-s3");
        when(s3Tables.getTable(BUCKET, "archive", "orders", "us-west-2")).thenReturn(existing);

        IcebergRestException conflict = assertThrows(IcebergRestException.class,
                () -> catalog.renameTable(arnPrefix(BUCKET), mapper.readTree(rename("[\"sales\"]", "orders",
                        "archive", "orders"))));

        assertEquals(409, conflict.code());
        assertEquals("AlreadyExistsException", conflict.type());
        verify(s3Tables, never()).renameTable(any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void onlyAPurgeDropsATable() {
        for (String purge : new String[] {null, "false"}) {
            IcebergRestException refused = assertThrows(IcebergRestException.class,
                    () -> catalog.dropTable(arnPrefix(BUCKET), "sales", "orders", purge), String.valueOf(purge));
            assertEquals(400, refused.code());
        }
        verify(glueCatalog, never()).dropTable(any(IcebergCatalogStore.class), anyString(), anyString(), anyString());

        catalog.dropTable(arnPrefix(BUCKET), "sales", "orders", "true");

        verify(glueCatalog).dropTable(any(S3TablesIcebergStore.class),
                eq(S3TablesIcebergCatalog.SINGLE_LEVEL_NAMESPACES), eq("sales"), eq("orders"));
    }

    private static String rename(String namespace, String name, String newNamespace, String newName) {
        return "{\"source\":{\"namespace\":" + namespace + ",\"name\":\"" + name + "\"},"
                + "\"destination\":{\"namespace\":[\"" + newNamespace + "\"],\"name\":\"" + newName + "\"}}";
    }
}

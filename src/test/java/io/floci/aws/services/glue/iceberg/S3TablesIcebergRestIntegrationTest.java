package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.services.s3tables.model.Namespace;
import io.floci.aws.services.s3tables.model.S3Table;
import io.floci.aws.services.s3tables.model.TableBucket;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.glue.iceberg.S3TablesIcebergCatalog.arnPrefix;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Amazon S3 Tables' own Iceberg REST endpoint, {@code /iceberg} signed for {@code s3tables}: the warehouse is a table
 * bucket's ARN, the prefix that ARN URL-encoded, and the namespaces and tables the bucket's own.
 */
@QuarkusTest
class S3TablesIcebergRestIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SCHEMA = """
            {"type":"struct","schema-id":0,"fields":[{"id":1,"name":"id","required":false,"type":"long"},
             {"id":2,"name":"name","required":false,"type":"string"}]}""";

    private final AwsRequestSigner s3tables = AwsRequestSigner.signedAs("test", "test", "s3tables");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    S3TablesService s3Tables;

    private TableBucket bucket;
    private String prefix;

    @BeforeEach
    void createATableBucket() {
        String name = "iceberg-" + System.nanoTime();
        bucket = RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.createTableBucket(name, null, null, Map.of(), REGION));
        prefix = "/iceberg/v1/" + arnPrefix(bucket.getArn());
    }

    @AfterEach
    void removeTheBucket() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            for (Namespace namespace : s3Tables.listNamespaces(bucket.getArn(), null, REGION)) {
                for (S3Table table : s3Tables.listTables(bucket.getArn(), namespace.getName(), null, REGION)) {
                    s3Tables.deleteTable(bucket.getArn(), namespace.getName(), table.getName(), REGION);
                }
                s3Tables.deleteNamespace(bucket.getArn(), namespace.getName(), REGION);
            }
            s3Tables.deleteTableBucket(bucket.getArn(), REGION);
        });
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Response send(String method, String path, String body) {
        return IcebergCommits.send(endpoint, s3tables, method, path, body);
    }

    private S3Table s3Table(String name) {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> s3Tables.getTable(bucket.getArn(), "sales", name, REGION));
    }

    private static String rename(String namespace, String name, String newNamespace, String newName) {
        return "{\"source\":{\"namespace\":[\"" + namespace + "\"],\"name\":\"" + name + "\"},"
                + "\"destination\":{\"namespace\":[\"" + newNamespace + "\"],\"name\":\"" + newName + "\"}}";
    }

    @Test
    void theWarehouseIsATableBucketArnAndThePrefixThatArnEncoded() {
        send("GET", "/iceberg/v1/config?warehouse=" + encoded(bucket.getArn()), null).then().statusCode(200)
                .body("overrides.prefix", equalTo(arnPrefix(bucket.getArn())))
                .body("endpoints", hasItem("HEAD /v1/{prefix}/namespaces/{namespace}/tables/{table}"))
                .body("endpoints", hasItem("HEAD /v1/{prefix}/namespaces/{namespace}"))
                .body("endpoints", hasItem("POST /v1/{prefix}/tables/rename"))
                .body("endpoints", not(hasItem("POST /v1/{prefix}/namespaces/{namespace}/properties")));
        send("GET", "/iceberg/v1/config?warehouse=" + encoded(bucket.getArn() + "-gone"), null).then()
                .statusCode(404).body("error.type", equalTo("NoSuchWarehouseException"));
        send("GET", "/iceberg/v1/config?warehouse=" + ACCOUNT, null).then()
                .statusCode(400).body("error.type", equalTo("BadRequestException"));
        send("GET", "/iceberg/v1/" + arnPrefix(bucket.getArn() + "-gone") + "/namespaces", null).then()
                .statusCode(404).body("error.type", equalTo("NoSuchWarehouseException"));
    }

    @Test
    void aBucketIsServedOnlyToRequestsSignedForItsRegion() {
        AwsRequestSigner west = s3tables.inRegion("us-west-2");

        IcebergCommits.send(endpoint, west, "GET", "/iceberg/v1/config?warehouse=" + encoded(bucket.getArn()), null)
                .then().statusCode(404).body("error.type", equalTo("NoSuchWarehouseException"));
        IcebergCommits.send(endpoint, west, "GET", prefix + "/namespaces", null).then().statusCode(404)
                .body("error.type", equalTo("NoSuchWarehouseException"));
        send("GET", prefix + "/namespaces", null).then().statusCode(200);
    }

    @Test
    void namespacesAreTheBucketsOwnAndHaveOneLevel() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"],\"properties\":{\"owner\":\"spark\"}}")
                .then().statusCode(200).body("namespace[0]", equalTo("sales"));
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(409)
                .body("error.type", equalTo("AlreadyExistsException"));
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\",\"eu\"]}").then().statusCode(400)
                .body("error.message", containsString("Amazon S3 Tables"));
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\\u001feu\"]}").then().statusCode(400)
                .body("error.message", equalTo("Amazon S3 Tables supports single-level namespaces only: sales\u001feu"));
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"other\"],\"properties\":{\"comment\":\"x\"}}")
                .then().statusCode(400).body("error.type", equalTo("BadRequestException"));
        assertEquals("sales", RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.getNamespace(bucket.getArn(), "sales", REGION)).getName());

        send("GET", prefix + "/namespaces", null).then().statusCode(200)
                .body("namespaces", hasSize(1)).body("namespaces[0][0]", equalTo("sales"));
        send("GET", prefix + "/namespaces/sales", null).then().statusCode(200)
                .body("namespace[0]", equalTo("sales"));
        send("GET", prefix + "/namespaces/sales%1Feu", null).then().statusCode(400)
                .body("error.message", containsString("Amazon S3 Tables"));
        send("GET", prefix + "/namespaces/missing", null).then().statusCode(404)
                .body("error.type", equalTo("NoSuchNamespaceException"));
        send("HEAD", prefix + "/namespaces/sales", null).then().statusCode(204);
        send("HEAD", prefix + "/namespaces/missing", null).then().statusCode(404);
        send("HEAD", prefix + "/namespaces/sales%1Feu", null).then().statusCode(400);
        send("POST", prefix + "/namespaces/sales/properties", "{\"updates\":{}}").then().statusCode(404);

        send("DELETE", prefix + "/namespaces/sales", null).then().statusCode(204);
        send("GET", prefix + "/namespaces", null).then().statusCode(200).body("namespaces", hasSize(0));
    }

    @Test
    void aCreatedTableIsAnS3TableWhoseMetadataLocationEachCommitMoves() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);
        String created = send("POST", prefix + "/namespaces/sales/tables",
                "{\"name\":\"orders\",\"stage-create\":false,\"schema\":" + SCHEMA + "}").then().statusCode(200)
                .extract().path("metadata-location");
        S3Table table = s3Table("orders");
        assertEquals(created, table.getMetadataLocation());
        assertTrue(created.startsWith(table.getWarehouseLocation().replaceAll("/$", "") + "/metadata/00000-"),
                created);

        send("GET", prefix + "/namespaces/sales/tables", null).then().statusCode(200)
                .body("identifiers[0].namespace[0]", equalTo("sales"))
                .body("identifiers[0].name", equalTo("orders"));
        send("GET", prefix + "/namespaces/sales/tables/orders", null).then().statusCode(200)
                .body("metadata-location", equalTo(created));
        send("HEAD", prefix + "/namespaces/sales/tables/orders", null).then().statusCode(204);
        send("HEAD", prefix + "/namespaces/sales/tables/missing", null).then().statusCode(404);
        send("GET", prefix + "/namespaces/sales/tables/missing", null).then().statusCode(404)
                .body("error.type", equalTo("no_such_table"))
                .body("error.message", equalTo("The specified table does not exist."))
                .body("error.code", equalTo(404));

        String committed = send("POST", prefix + "/namespaces/sales/tables/orders",
                IcebergCommits.snapshotCommit(7, null, 1)).then().statusCode(200)
                .body("metadata.current-snapshot-id", equalTo(7))
                .extract().path("metadata-location");
        assertEquals(committed, s3Table("orders").getMetadataLocation());
        send("POST", prefix + "/namespaces/sales/tables/orders", IcebergCommits.snapshotCommit(8, null, 2))
                .then().statusCode(409).body("error.type", equalTo("CommitFailedException"));
        send("POST", prefix + "/namespaces/sales/tables/orders", "{\"requirements\":[],\"updates\":["
                + "{\"action\":\"set-location\",\"location\":\"s3://elsewhere/orders\"}]}")
                .then().statusCode(400).body("error.type", equalTo("BadRequestException"));
        assertEquals(committed, s3Table("orders").getMetadataLocation());
    }

    @Test
    void aStagedCreateIsRefusedAndLeavesNoTable() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);

        send("POST", prefix + "/namespaces/sales/tables",
                "{\"stage-create\":true,\"name\":\"orders\",\"schema\":" + SCHEMA + "}")
                .then().statusCode(400).body("error.type", equalTo("BadRequestException"))
                .body("error.message", containsString("stage-create"));
        send("POST", prefix + "/namespaces/sales/tables", "{\"name\":\"orders\",\"schema\":" + SCHEMA + "}")
                .then().statusCode(400).body("error.type", equalTo("required_field_is_null"))
                .body("error.message", equalTo("stage-create is a required field and cannot be null"));

        assertTrue(RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.listTables(bucket.getArn(), "sales", null, REGION)).isEmpty());
    }

    @Test
    void aCreateWithoutASchemaIsABadRequestThatLeavesNoTable() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);

        send("POST", prefix + "/namespaces/sales/tables", "{\"stage-create\":false,\"name\":\"orders\"}")
                .then().statusCode(400).body("error.type", equalTo("BadRequestException"))
                .body("error.message", equalTo("Invalid schema: null"));

        assertTrue(RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.listTables(bucket.getArn(), "sales", null, REGION)).isEmpty());
    }

    @Test
    void aCommitCreatesNoTableButFillsOneCreatedEmpty() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);

        send("POST", prefix + "/namespaces/sales/tables/orders", IcebergCommits.createCommit(SCHEMA,
                "s3://placeholder")).then().statusCode(400).body("error.type", equalTo("BadRequestException"))
                .body("error.message", containsString("stage-create"));
        assertTrue(RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.listTables(bucket.getArn(), "sales", null, REGION)).isEmpty());

        RequestScopes.callAs(ACCOUNT, REGION, () -> s3Tables.createTable(bucket.getArn(), "sales", "orders", "ICEBERG",
                null, null, null, Map.of(), REGION));
        String location = s3Table("orders").getWarehouseLocation().replaceAll("/$", "");
        String created = send("POST", prefix + "/namespaces/sales/tables/orders",
                IcebergCommits.createCommit(SCHEMA, location)).then().statusCode(200)
                .extract().path("metadata-location");
        assertEquals(created, s3Table("orders").getMetadataLocation());
    }

    @Test
    void aRequestWithAnEmptyBodyIsABadRequest() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);

        for (String path : new String[] {"/namespaces", "/namespaces/sales/tables",
                "/namespaces/sales/tables/orders", "/tables/rename"}) {
            send("POST", prefix + path, "").then().statusCode(400).body("error.type", equalTo("BadRequestException"))
                    .body("error.message", equalTo("A request body is required"));
        }
    }

    @Test
    void aRenamedTableKeepsItsMetadataWithinAndAcrossNamespaces() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"archive\"]}").then().statusCode(200);
        String created = send("POST", prefix + "/namespaces/sales/tables",
                "{\"name\":\"orders\",\"stage-create\":false,\"schema\":" + SCHEMA + "}").then().statusCode(200)
                .extract().path("metadata-location");

        send("POST", prefix + "/tables/rename", rename("sales", "orders", "sales", "orders_v2")).then()
                .statusCode(204);
        send("GET", prefix + "/namespaces/sales/tables/orders", null).then().statusCode(404)
                .body("error.type", equalTo("no_such_table"));
        send("GET", prefix + "/namespaces/sales/tables/orders_v2", null).then().statusCode(200)
                .body("metadata-location", equalTo(created));

        send("POST", prefix + "/tables/rename", rename("sales", "orders_v2", "archive", "orders")).then()
                .statusCode(204);
        S3Table archived = RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.getTable(bucket.getArn(), "archive", "orders", REGION));
        assertEquals(created, archived.getMetadataLocation());
        send("GET", prefix + "/namespaces/sales/tables", null).then().statusCode(200)
                .body("identifiers", hasSize(0));
        send("POST", prefix + "/namespaces/archive/tables/orders", IcebergCommits.snapshotCommit(7, null, 1))
                .then().statusCode(200).body("metadata.current-snapshot-id", equalTo(7));
    }

    @Test
    void aRenameIsRefusedAsTheIcebergSpecNamesEachFailure() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);
        for (String name : new String[] {"orders", "items"}) {
            send("POST", prefix + "/namespaces/sales/tables",
                    "{\"name\":\"" + name + "\",\"stage-create\":false,\"schema\":" + SCHEMA + "}").then()
                    .statusCode(200);
        }

        send("POST", prefix + "/tables/rename", rename("sales", "missing", "sales", "other")).then().statusCode(404)
                .body("error.type", equalTo("no_such_table"));
        send("POST", prefix + "/tables/rename", rename("sales", "orders", "missing", "orders")).then()
                .statusCode(404).body("error.type", equalTo("NoSuchNamespaceException"));
        send("POST", prefix + "/tables/rename", rename("sales", "orders", "sales", "items")).then().statusCode(409)
                .body("error.type", equalTo("AlreadyExistsException"));
        send("POST", prefix + "/tables/rename", "{\"source\":{\"namespace\":[\"sales\",\"eu\"],\"name\":"
                + "\"orders\"},\"destination\":{\"namespace\":[\"sales\"],\"name\":\"other\"}}").then()
                .statusCode(400).body("error.message", containsString("Amazon S3 Tables"));
        assertEquals("orders", s3Table("orders").getName());
        assertEquals("items", s3Table("items").getName());
    }

    @Test
    void aTableIsDroppedOnlyWithAPurge() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);
        send("POST", prefix + "/namespaces/sales/tables",
                "{\"name\":\"orders\",\"stage-create\":false,\"schema\":" + SCHEMA + "}").then().statusCode(200);

        send("DELETE", prefix + "/namespaces/sales/tables/orders", null).then().statusCode(400)
                .body("error.message", containsString("purgeRequested=true"));
        send("DELETE", prefix + "/namespaces/sales/tables/orders?purgeRequested=false", null).then()
                .statusCode(400);
        assertEquals("orders", s3Table("orders").getName());

        send("DELETE", prefix + "/namespaces/sales/tables/orders?purgeRequested=true", null).then().statusCode(204);
        assertTrue(RequestScopes.callAs(ACCOUNT, REGION,
                () -> s3Tables.listTables(bucket.getArn(), "sales", null, REGION)).isEmpty());
        send("DELETE", prefix + "/namespaces/sales/tables/orders?purgeRequested=true", null).then().statusCode(404)
                .body("error.type", equalTo("no_such_table"));
    }

    @Test
    void aTableCreateTableDescribesWithASchemaLoadsAndOneWithoutIsListedOnly() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"sales\"]}").then().statusCode(200);
        String tables = "/tables/" + encoded(bucket.getArn()) + "/sales";
        send("PUT", tables, "{\"name\":\"described\",\"format\":\"ICEBERG\",\"metadata\":{\"iceberg\":{\"schema\":"
                + "{\"fields\":[{\"name\":\"id\",\"type\":\"long\",\"required\":true},"
                + "{\"name\":\"name\",\"type\":\"string\"}]}}}}").then().statusCode(200);
        send("PUT", tables, "{\"name\":\"bare\",\"format\":\"ICEBERG\"}").then().statusCode(200);
        send("PUT", tables, "{\"name\":\"untyped\",\"format\":\"ICEBERG\",\"metadata\":{\"iceberg\":{\"schema\":"
                + "{\"fields\":[{\"name\":\"id\"}]}}}}").then().statusCode(400)
                .body("__type", equalTo("BadRequestException"));
        send("GET", tables + "/untyped/metadata-location", null).then().statusCode(404);
        String metadataLocation = send("GET", tables + "/described/metadata-location", null).then().statusCode(200)
                .extract().path("metadataLocation");
        assertTrue(metadataLocation.startsWith(s3Table("described").getWarehouseLocation().replaceAll("/$", "")
                + "/metadata/00000-"), metadataLocation);
        send("GET", tables + "/bare/metadata-location", null).then().statusCode(200)
                .body("metadataLocation", equalTo(null));

        send("GET", prefix + "/namespaces/sales/tables", null).then().statusCode(200)
                .body("identifiers.name", hasItem("described")).body("identifiers.name", hasItem("bare"));
        send("GET", prefix + "/namespaces/sales/tables/described", null).then().statusCode(200)
                .body("metadata-location", equalTo(metadataLocation))
                .body("metadata.schemas[0].fields.id", equalTo(List.of(1, 2)))
                .body("metadata.schemas[0].fields.required", equalTo(List.of(true, false)))
                .body("metadata.properties.'write.parquet.compression-codec'", equalTo("zstd"));
        send("GET", prefix + "/namespaces/sales/tables/bare", null).then().statusCode(400)
                .body("error.type", equalTo("invalid_metadata_location"))
                .body("error.message", equalTo("The specified metadata location is not valid."));
    }

    @Test
    void formatVersionThreeInThePropertiesLoadsAsAVersionThreeTable() {
        send("POST", prefix + "/namespaces", "{\"namespace\":[\"events\"]}").then().statusCode(200);
        String tables = "/tables/" + encoded(bucket.getArn()) + "/events";
        send("PUT", tables, "{\"name\":\"clicks\",\"format\":\"ICEBERG\",\"metadata\":{\"iceberg\":{\"schema\":"
                + "{\"fields\":[{\"name\":\"at\",\"type\":\"timestamptz_ns\"}]},"
                + "\"properties\":{\"format-version\":\"3\",\"owner\":\"Alice\"}}}}").then().statusCode(200);

        send("GET", prefix + "/namespaces/events/tables/clicks", null).then().statusCode(200)
                .body("metadata.format-version", equalTo(3))
                .body("metadata.next-row-id", equalTo(0))
                .body("metadata.schemas[0].fields.type", equalTo(List.of("timestamptz_ns")))
                .body("metadata.properties", equalTo(Map.of("owner", "Alice",
                        "write.parquet.compression-codec", "zstd")));
    }

    @Test
    void aRequestSignedForGlueStillReachesGluesEndpoint() {
        AwsRequestSigner glue = AwsRequestSigner.signedAs("test", "test", "glue");
        AwsRequestSigner s3 = AwsRequestSigner.signedAs("test", "test", "s3");

        IcebergCommits.send(endpoint, glue, "GET", "/iceberg/v1/config", null).then().statusCode(200)
                .body("overrides.prefix", equalTo("catalogs/:"));
        IcebergCommits.send(endpoint, s3, "GET", "/iceberg/v1/config?warehouse=" + encoded(bucket.getArn()), null)
                .then().statusCode(not(equalTo(200))).body(not(containsString("overrides")));
    }
}

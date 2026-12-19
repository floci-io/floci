package io.floci.aws.services.s3tables;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.floci.aws.services.glue.iceberg.IcebergCommits.renameTable;
import static io.floci.aws.services.glue.iceberg.S3TablesIcebergCatalog.arnPrefix;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * A request to Amazon S3 Tables' Iceberg REST endpoint ({@code /iceberg}, signed for {@code s3tables}) is checked as
 * the S3 Tables action AWS's S3 User Guide documents for its operation, on the table bucket its {@code {prefix}}
 * names, GetConfig's {@code warehouse}, or the table its path, or a rename's {@code source}, names.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class S3TablesIcebergIamIntegrationTest {

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "s3tables");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void eachRouteIsCheckedAsTheS3TablesActionAwsDocumentsItAs() throws Exception {
        String bucket = createBucket();
        String prefix = "/iceberg/v1/" + arnPrefix(bucket);
        String table = prefix + "/namespaces/analytics/tables/events";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iceberg-")) {
            AwsRequestSigner signer = user.signer("s3tables");
            send(signer, "GET", "/iceberg/v1/config?warehouse=" + encoded(bucket), null).then()
                    .statusCode(403)
                    .contentType("application/json")
                    .header("x-amzn-ErrorType", nullValue())
                    .body("size()", equalTo(1))
                    .body("error.size()", equalTo(3))
                    .body("error.code", equalTo(403))
                    .body("error.type", equalTo("AccessDeniedException"))
                    .body("error.message", containsString("not authorized to perform: s3tables:GetTableBucket"))
                    .body("error.message", containsString("on resource: " + bucket));
            send(signer, "GET", "/buckets/" + encoded(bucket), null).then().statusCode(403)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("error", nullValue());
            denied(send(signer, "GET", prefix + "/namespaces", null), "s3tables:ListNamespaces");
            denied(send(signer, "POST", prefix + "/namespaces", "{\"namespace\":[\"analytics\"]}"),
                    "s3tables:CreateNamespace");
            denied(send(signer, "GET", prefix + "/namespaces/analytics", null), "s3tables:GetNamespace");
            send(signer, "HEAD", prefix + "/namespaces/analytics", null).then().statusCode(403)
                    .body(emptyString());
            denied(send(signer, "DELETE", prefix + "/namespaces/analytics", null), "s3tables:DeleteNamespace");
            denied(send(signer, "GET", prefix + "/namespaces/analytics/tables", null), "s3tables:ListTables");
            denied(send(signer, "POST", prefix + "/namespaces/analytics/tables", "{\"name\":\"events\"}"),
                    "s3tables:CreateTable");
            denied(send(signer, "GET", table, null), "s3tables:GetTableMetadataLocation");
            send(signer, "HEAD", table, null).then().statusCode(403);
            denied(send(signer, "POST", table, "{\"requirements\":[],\"updates\":[]}"),
                    "s3tables:UpdateTableMetadataLocation");
            denied(send(signer, "DELETE", table, null), "s3tables:DeleteTable");
            denied(send(signer, "POST", prefix + "/tables/rename",
                    renameTable("[\"analytics\"]", "events", "analytics", "archived")), "s3tables:RenameTable");
        } finally {
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    @Test
    void aBucketScopedAllowOpensThatBucketsPrefixAndWarehouseOnly() throws Exception {
        String allowed = createBucket();
        String other = null;
        try {
            other = createBucket();
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iceberg-", "access",
                    allow("[\"s3tables:GetTableBucket\",\"s3tables:ListNamespaces\",\"s3tables:GetNamespace\"]",
                            allowed))) {
                AwsRequestSigner signer = user.signer("s3tables");
                notDenied(send(signer, "GET", "/iceberg/v1/config?warehouse=" + encoded(allowed), null));
                denied(send(signer, "GET", "/iceberg/v1/config?warehouse=" + encoded(other), null),
                        "s3tables:GetTableBucket");
                notDenied(send(signer, "GET", "/iceberg/v1/" + arnPrefix(allowed) + "/namespaces", null));
                denied(send(signer, "GET", "/iceberg/v1/" + arnPrefix(other) + "/namespaces", null),
                        "s3tables:ListNamespaces");
                notDenied(send(signer, "HEAD", "/iceberg/v1/" + arnPrefix(allowed) + "/namespaces/analytics", null));
                send(signer, "HEAD", "/iceberg/v1/" + arnPrefix(other) + "/namespaces/analytics", null).then()
                        .statusCode(403);
                denied(send(signer, "DELETE", "/iceberg/v1/" + arnPrefix(allowed) + "/namespaces/analytics", null),
                        "s3tables:DeleteNamespace");
            }
        } finally {
            send(admin, "DELETE", "/buckets/" + encoded(allowed), null).then().statusCode(204);
            if (other != null) {
                send(admin, "DELETE", "/buckets/" + encoded(other), null).then().statusCode(204);
            }
        }
    }

    @Test
    void aTableScopedAllowOpensThatTableByItsPathOnly() throws Exception {
        String bucket = createBucket();
        String tables = "/iceberg/v1/" + arnPrefix(bucket) + "/namespaces/analytics/tables/";
        try {
            String events = createTable(bucket, "analytics", "events");
            createTable(bucket, "analytics", "orders");
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iceberg-", "access",
                    allow("[\"s3tables:GetTableMetadataLocation\",\"s3tables:GetTableData\",\"s3tables:GetTable\","
                            + "\"s3tables:RenameTable\"]", events))) {
                AwsRequestSigner signer = user.signer("s3tables");
                send(signer, "GET", tables + "events", null).then().statusCode(200);
                denied(send(signer, "GET", tables + "orders", null), "s3tables:GetTableMetadataLocation");
                send(signer, "HEAD", tables + "events", null).then().statusCode(204);
                send(signer, "HEAD", tables + "orders", null).then().statusCode(403);
                denied(send(signer, "DELETE", tables + "events", null), "s3tables:DeleteTable");
                denied(send(signer, "POST", "/iceberg/v1/" + arnPrefix(bucket) + "/tables/rename",
                        renameTable("[\"analytics\"]", "orders", "analytics", "archived")),
                        "s3tables:RenameTable");
                send(signer, "POST", "/iceberg/v1/" + arnPrefix(bucket) + "/tables/rename",
                        renameTable("[\"analytics\"]", "events", "analytics", "archived")).then().statusCode(204);
            }
        } finally {
            // The setup may have stopped short of either table or the namespace, so only the bucket must go.
            for (String name : new String[] {"events", "orders", "archived"}) {
                send(admin, "DELETE", "/tables/" + encoded(bucket) + "/analytics/" + name, null);
            }
            send(admin, "DELETE", "/namespaces/" + encoded(bucket) + "/analytics", null);
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    private static void notDenied(Response response) {
        assertNotEquals(403, response.statusCode(), response.asString());
        response.then().body(not(containsString("not authorized to perform")));
    }

    @Test
    void aPutTableDataDenialKeepsTheIcebergErrorModel() throws Exception {
        String bucket = createBucket();
        String tables = "/iceberg/v1/" + arnPrefix(bucket) + "/namespaces/analytics/tables";
        try {
            createTable(bucket, "analytics", "events");
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iceberg-", "access",
                    allow("[\"s3tables:CreateTable\",\"s3tables:UpdateTableMetadataLocation\"]", "*"))) {
                AwsRequestSigner signer = user.signer("s3tables");
                assertIcebergPutTableDataDenied(send(signer, "POST", tables, "{\"name\":\"orders\"}"));
                assertIcebergPutTableDataDenied(send(signer, "POST", tables + "/events",
                        "{\"requirements\":[],\"updates\":[]}"));
            }
        } finally {
            send(admin, "DELETE", "/tables/" + encoded(bucket) + "/analytics/events", null);
            send(admin, "DELETE", "/namespaces/" + encoded(bucket) + "/analytics", null);
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    private static void assertIcebergPutTableDataDenied(Response response) {
        response.then().statusCode(403)
                .header("x-amzn-ErrorType", nullValue())
                .body("size()", equalTo(1))
                .body("error.code", equalTo(403))
                .body("error.type", equalTo("AccessDeniedException"))
                .body("error.message", containsString("not authorized to perform: s3tables:PutTableData"));
    }

    /** Creates a table through the Iceberg endpoint, so it holds metadata a load reads, and answers its ARN. */
    private String createTable(String bucket, String namespace, String name) throws Exception {
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"" + namespace + "\"]}");
        send(admin, "POST", "/iceberg/v1/" + arnPrefix(bucket) + "/namespaces/" + namespace + "/tables",
                "{\"name\":\"" + name + "\",\"stage-create\":false,\"schema\":{\"type\":\"struct\",\"schema-id\":0,"
                        + "\"fields\":[{\"id\":1,\"name\":\"id\",\"required\":false,\"type\":\"long\"}]}}")
                .then().statusCode(200);
        return send(admin, "GET", "/get-table?tableBucketARN=" + encoded(bucket) + "&namespace=" + namespace
                + "&name=" + name, null).then().statusCode(200).extract().path("tableARN");
    }

    private String createBucket() throws Exception {
        String name = "iceberg-iam-" + UUID.randomUUID().toString().substring(0, 8);
        return send(admin, "PUT", "/buckets", "{\"name\":\"" + name + "\"}").then().statusCode(200)
                .extract().path("arn");
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}

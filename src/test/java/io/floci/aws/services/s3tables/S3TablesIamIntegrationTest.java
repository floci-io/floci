package io.floci.aws.services.s3tables;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3tables.S3TablesClient;
import software.amazon.awssdk.services.s3tables.model.S3TablesException;
import software.amazon.awssdk.services.s3tables.model.SchemaField;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * S3 Tables requests are checked against the caller's policies through its generated routes: a table bucket call on
 * the bucket its path names, and a table call on the table its path (or {@code GetTable}'s query string) names by its
 * table bucket's ARN, its namespace and its name, whose ARN S3 Tables answers from the table it stores.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class S3TablesIamIntegrationTest {

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "s3tables");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void callerWithoutPermissionsIsRefusedBeforeATableBucketIsCreated() throws Exception {
        String name = "iam-none-" + UUID.randomUUID().toString().substring(0, 8);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-")) {
            denied(send(user.signer("s3tables"), "PUT", "/buckets", "{\"name\":\"" + name + "\"}"),
                    "s3tables:CreateTableBucket");
            denied(send(user.signer("s3tables"), "GET", "/buckets", null), "s3tables:ListTableBuckets");
        }
        send(admin, "GET", "/buckets", null).then().statusCode(200).body(not(containsString(name)));
    }

    @Test
    void aBucketScopedAllowReadsThatBucketAndRefusesAnother() throws Exception {
        String allowed = createBucket();
        String other = createBucket();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "access",
                allow("\"s3tables:GetTableBucket\"", allowed))) {
            send(user.signer("s3tables"), "GET", "/buckets/" + encoded(allowed), null).then().statusCode(200)
                    .body("arn", equalTo(allowed));
            denied(send(user.signer("s3tables"), "GET", "/buckets/" + encoded(other), null),
                    "s3tables:GetTableBucket");
            denied(send(user.signer("s3tables"), "DELETE", "/buckets/" + encoded(allowed), null),
                    "s3tables:DeleteTableBucket");
        } finally {
            send(admin, "DELETE", "/buckets/" + encoded(allowed), null).then().statusCode(204);
            send(admin, "DELETE", "/buckets/" + encoded(other), null).then().statusCode(204);
        }
    }

    @Test
    void aTableScopedAllowReadsThatTableByItsPathAndRefusesAnother() throws Exception {
        String bucket = createBucket();
        String path = "/tables/" + encoded(bucket) + "/analytics/";
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"analytics\"]}").then().statusCode(200);
        String table = send(admin, "PUT", path, "{\"name\":\"events\",\"format\":\"ICEBERG\"}").then().statusCode(200)
                .extract().path("tableARN");
        send(admin, "PUT", path, "{\"name\":\"orders\",\"format\":\"ICEBERG\"}").then().statusCode(200);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "access",
                allow("[\"s3tables:GetTableMetadataLocation\",\"s3tables:GetTable\"]", table))) {
            send(user.signer("s3tables"), "GET", path + "events/metadata-location", null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", path + "orders/metadata-location", null),
                    "s3tables:GetTableMetadataLocation");
            denied(send(user.signer("s3tables"), "DELETE", path + "events", null), "s3tables:DeleteTable");
            String query = "/get-table?tableBucketARN=" + encoded(bucket) + "&namespace=analytics&name=";
            send(user.signer("s3tables"), "GET", query + "events", null).then().statusCode(200)
                    .body("tableARN", equalTo(table));
            denied(send(user.signer("s3tables"), "GET", query + "orders", null), "s3tables:GetTable");
        } finally {
            send(admin, "DELETE", path + "events", null).then().statusCode(204);
            send(admin, "DELETE", path + "orders", null).then().statusCode(204);
            send(admin, "DELETE", "/namespaces/" + encoded(bucket) + "/analytics", null).then().statusCode(204);
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    /** Tables of one name in two namespaces have ARNs of their own, so an allow on one opens only that one. */
    @Test
    void aTableScopedAllowDoesNotOpenATableOfTheSameNameInAnotherNamespace() throws Exception {
        String bucket = createBucket();
        String analytics = createTable(bucket, "analytics", "events");
        createTable(bucket, "staging", "events");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "access",
                allow("\"s3tables:GetTableMetadataLocation\"", analytics))) {
            send(user.signer("s3tables"), "GET", "/tables/" + encoded(bucket) + "/analytics/events/metadata-location",
                    null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", "/tables/" + encoded(bucket)
                    + "/staging/events/metadata-location", null), "s3tables:GetTableMetadataLocation");
        } finally {
            deleteBucket(bucket, "analytics", "staging");
        }
    }

    /** A {@code GetTable} naming a table by its ARN is checked on that table and answers it, whatever else it gives. */
    @Test
    void getTableByArnServesTheTableTheArnNames() throws Exception {
        String bucket = createBucket();
        String events = createTable(bucket, "analytics", "events");
        String orders = createTable(bucket, "analytics", "orders");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "access",
                allow("\"s3tables:GetTable\"", events))) {
            send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(events) + "&tableBucketARN="
                    + encoded(bucket) + "&namespace=analytics&name=orders", null).then().statusCode(200)
                    .body("tableARN", equalTo(events)).body("name", equalTo("events"));
            denied(send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(orders), null),
                    "s3tables:GetTable");
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    /** A double-encoded table ARN names no table to the handler either, so a deny on the table holds. */
    @Test
    void aDoubleEncodedTableArnReadsNoTableADenyCovers() throws Exception {
        String bucket = createBucket();
        String orders = createTable(bucket, "analytics", "orders");
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "\"s3tables:GetTable\",\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":"
                + "\"s3tables:GetTable\",\"Resource\":\"" + orders + "\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "access", policy)) {
            denied(send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(orders), null),
                    "s3tables:GetTable");
            send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(encoded(orders)), null).then()
                    .statusCode(not(200)).body(not(containsString(orders)));
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    /** Tags a {@code CreateTable} sends are checked as {@code s3tables:TagResource} on the table it makes. */
    @Test
    void aTaggedCreateTableNeedsTagResourceOnTheTable() throws Exception {
        String bucket = createBucket();
        String path = "/tables/" + encoded(bucket) + "/analytics/";
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"analytics\"]}").then().statusCode(200);
        String tagged = "{\"name\":\"events\",\"format\":\"ICEBERG\",\"tags\":{\"team\":\"data\"}}";
        String onBucket = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"s3tables:CreateTable\",\"s3tables:TagResource\"],\"Resource\":\"" + bucket + "\"}]}";
        String onTables = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "\"s3tables:CreateTable\",\"Resource\":\"" + bucket + "\"},{\"Effect\":\"Allow\",\"Action\":"
                + "\"s3tables:TagResource\",\"Resource\":\"" + bucket + "/table/*\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create", onBucket)) {
            denied(send(user.signer("s3tables"), "PUT", path, tagged), "s3tables:TagResource");
        }
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create", onTables)) {
            send(user.signer("s3tables"), "PUT", path, tagged).then().statusCode(200);
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "PutTableEncryption, encryptionConfiguration, sseAlgorithm, AES256",
        "PutTableStorageClass, storageClassConfiguration, storageClass, INTELLIGENT_TIERING"
    })
    void createTableWithConfigurationNeedsTheAdditionalPermission(
            String permission, String member, String key, String value) throws Exception {
        String bucket = createBucket();
        String path = "/tables/" + encoded(bucket) + "/analytics/";
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"analytics\"]}").then().statusCode(200);
        String action = "s3tables:" + permission;
        String configured = """
                {"name":"events","format":"ICEBERG","%s":{"%s":"%s"}}
                """.formatted(member, key, value);
        try (SignedIamUsers.User createOnly = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                allow("\"s3tables:CreateTable\"", bucket));
                SignedIamUsers.User configuredCreate = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        allow("[\"s3tables:CreateTable\",\"" + action + "\"]", bucket));
                SignedIamUsers.User onTables = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        tableCreateWith(action, bucket, bucket + "/table/*"))) {
            AwsRequestSigner signer = createOnly.signer("s3tables");
            denied(send(signer, "PUT", path, configured), action);
            denied(send(onTables.signer("s3tables"), "PUT", path, configured), action);
            send(signer, "PUT", path, "{\"name\":\"basic\",\"format\":\"ICEBERG\"}").then().statusCode(200);
            send(configuredCreate.signer("s3tables"), "PUT", path, configured).then().statusCode(200);
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    @Test
    void createTableWithMetadataNeedsPutTableData() throws Exception {
        String bucket = createBucket();
        String path = "/tables/" + encoded(bucket) + "/analytics/";
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"analytics\"]}").then().statusCode(200);
        String request = """
                {"name":"events","format":"ICEBERG","metadata":{"iceberg":{"schema":{
                  "fields":[{"name":"id","type":"long","required":true}]
                }}}}
                """;
        String unrelated = bucket + "-other/table/*";
        try (SignedIamUsers.User createOnly = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                allow("\"s3tables:CreateTable\"", bucket));
                SignedIamUsers.User otherTableAccess = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        tableCreateWith("s3tables:PutTableData", bucket, unrelated));
                SignedIamUsers.User metadataAccess = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        tableCreateWith("s3tables:PutTableData", bucket, bucket + "/table/*"));
                SignedIamUsers.User bucketOnly = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        allow("[\"s3tables:CreateTable\",\"s3tables:PutTableData\"]", bucket));
                S3TablesClient client = s3TablesClient(metadataAccess)) {
            denied(send(createOnly.signer("s3tables"), "PUT", path, request), "s3tables:PutTableData");
            denied(send(bucketOnly.signer("s3tables"), "PUT", path, request), "s3tables:PutTableData");
            denied(send(otherTableAccess.signer("s3tables"), "PUT", path, request), "s3tables:PutTableData");
            SchemaField id = SchemaField.builder().name("id").type("long").required(true).build();
            String tableArn = client.createTable(builder -> builder.tableBucketARN(bucket).namespace("analytics")
                    .name("events").format("ICEBERG").metadata(metadata -> metadata.iceberg(iceberg ->
                            iceberg.schema(schema -> schema.fields(id))))).tableARN();
            assertTrue(tableArn.startsWith(bucket + "/table/"));
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    private static String tableCreateWith(String action, String bucket, String companionResource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3tables:CreateTable","Resource":"%s"},
                  {"Effect":"Allow","Action":"%s","Resource":"%s"}
                ]}
                """.formatted(bucket, action, companionResource);
    }

    @ParameterizedTest
    @CsvSource({
        "PutTableBucketEncryption, encryptionConfiguration, sseAlgorithm, AES256",
        "PutTableBucketStorageClass, storageClassConfiguration, storageClass, INTELLIGENT_TIERING",
        "TagResource, tags, team, data"
    })
    void createTableBucketWithConfigurationNeedsTheAdditionalPermissionOnTheNewBucket(
            String permission, String member, String key, String value) throws Exception {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        String bucket = "arn:aws:s3tables:us-east-1:000000000000:bucket/" + name;
        String action = "s3tables:" + permission;
        String request = """
                {"name":"%s","%s":{"%s":"%s"}}
                """.formatted(name, member, key, value);
        String created = null;
        try (SignedIamUsers.User createOnly = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                allow("\"s3tables:CreateTableBucket\"", bucket));
                SignedIamUsers.User configuredCreate = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create",
                        allow("[\"s3tables:CreateTableBucket\",\"" + action + "\"]", bucket))) {
            denied(send(createOnly.signer("s3tables"), "PUT", "/buckets", request), action);
            created = send(configuredCreate.signer("s3tables"), "PUT", "/buckets", request).then().statusCode(200)
                    .extract().path("arn");
            assertEquals(bucket, created);
        } finally {
            if (created != null) {
                send(admin, "DELETE", "/buckets/" + encoded(created), null).then().statusCode(204);
            }
        }
    }

    /** A resource-tag condition reads the tags S3 Tables holds on the bucket or the table a request names. */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheBucketAndTheTable() throws Exception {
        String tagged = createBucket("{\"team\":\"data\"}");
        String untagged = createBucket();
        String path = "/tables/" + encoded(tagged) + "/analytics/";
        send(admin, "PUT", "/namespaces/" + encoded(tagged), "{\"namespace\":[\"analytics\"]}").then().statusCode(200);
        send(admin, "PUT", path, "{\"name\":\"events\",\"format\":\"ICEBERG\",\"tags\":{\"team\":\"data\"}}")
                .then().statusCode(200);
        send(admin, "PUT", path, "{\"name\":\"orders\",\"format\":\"ICEBERG\"}").then().statusCode(200);
        String onTeamData = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"s3tables:GetTableBucket\",\"s3tables:GetTable\"],\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "tags", onTeamData)) {
            send(user.signer("s3tables"), "GET", "/buckets/" + encoded(tagged), null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", "/buckets/" + encoded(untagged), null),
                    "s3tables:GetTableBucket");
            String query = "/get-table?tableBucketARN=" + encoded(tagged) + "&namespace=analytics&name=";
            send(user.signer("s3tables"), "GET", query + "events", null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", query + "orders", null), "s3tables:GetTable");
        } finally {
            deleteBucket(tagged, "analytics");
            send(admin, "DELETE", "/buckets/" + encoded(untagged), null).then().statusCode(204);
        }
    }

    /**
     * {@code s3tables:TableBucketTag} reads the table bucket's tags, for the bucket and for each of its tables whatever
     * their own: it "acts on the tags applied to the table bucket that contains that table". An allow on the data team
     * reads the data bucket and its web-tagged table, and not the web bucket or its data-tagged table.
     */
    @Test
    void aTableBucketTagConditionReadsTheTagsOfTheBucketATableIsIn() throws Exception {
        String data = createBucket("{\"team\":\"data\"}");
        String web = createBucket("{\"team\":\"web\"}");
        for (String[] table : new String[][] {{data, "orders", "web"}, {web, "events", "data"}}) {
            send(admin, "PUT", "/namespaces/" + encoded(table[0]), "{\"namespace\":[\"analytics\"]}").then()
                    .statusCode(200);
            send(admin, "PUT", "/tables/" + encoded(table[0]) + "/analytics/", "{\"name\":\"" + table[1]
                    + "\",\"format\":\"ICEBERG\",\"tags\":{\"team\":\"" + table[2] + "\"}}").then().statusCode(200);
        }
        String onBucketTeamData = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"s3tables:GetTableBucket\",\"s3tables:GetTable\"],\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"s3tables:TableBucketTag/team\":\"data\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "bucket-tags",
                onBucketTeamData)) {
            send(user.signer("s3tables"), "GET", "/buckets/" + encoded(data), null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", "/buckets/" + encoded(web), null), "s3tables:GetTableBucket");
            send(user.signer("s3tables"), "GET", "/get-table?tableBucketARN=" + encoded(data)
                    + "&namespace=analytics&name=orders", null).then().statusCode(200);
            denied(send(user.signer("s3tables"), "GET", "/get-table?tableBucketARN=" + encoded(web)
                    + "&namespace=analytics&name=events", null), "s3tables:GetTable");
        } finally {
            deleteBucket(data, "analytics");
            deleteBucket(web, "analytics");
        }
    }

    /**
     * A table bucket's create reads {@code s3tables:TableBucketTag} from the tags in its request, the bucket having
     * none yet: "When you create a table bucket with tags, this condition key acts on the tags in the request". The
     * policy is the S3 User Guide's example allowing the create only for a bucket tagged {@code project=Trinity}, with
     * its {@code aws:RequestTag/project} condition put on the table bucket key instead.
     */
    @Test
    void creatingATableBucketReadsTheTableBucketTagConditionFromTheRequestsTags() throws Exception {
        String onProjectTrinity = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"s3tables:CreateTableBucket\",\"s3tables:TagResource\"],\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"s3tables:TableBucketTag/project\":\"Trinity\"}}}]}";
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        String arn = null;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "create-tags",
                onProjectTrinity)) {
            denied(send(user.signer("s3tables"), "PUT", "/buckets", "{\"name\":\"" + name
                    + "\",\"tags\":{\"project\":\"Other\"}}"), "s3tables:CreateTableBucket");
            denied(send(user.signer("s3tables"), "PUT", "/buckets", "{\"name\":\"" + name + "\"}"),
                    "s3tables:CreateTableBucket");
            arn = send(user.signer("s3tables"), "PUT", "/buckets", "{\"name\":\"" + name
                    + "\",\"tags\":{\"project\":\"Trinity\"}}").then().statusCode(200).extract().path("arn");
        } finally {
            if (arn != null) {
                send(admin, "DELETE", "/buckets/" + encoded(arn), null).then().statusCode(204);
            }
        }
    }

    /**
     * The tag operations are checked on the table bucket or the table their path names, and the tags
     * {@code TagResource} sets are the ones a resource-tag condition then reads.
     */
    @Test
    void tagOperationsAreCheckedOnTheResourceTheirPathNames() throws Exception {
        String bucket = createBucket();
        String events = createTable(bucket, "analytics", "events");
        String orders = createTable(bucket, "analytics", "orders");
        String tagging = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":"
                + "[\"s3tables:TagResource\",\"s3tables:UntagResource\",\"s3tables:ListTagsForResource\"],"
                + "\"Resource\":\"" + events + "\"},{\"Effect\":\"Allow\",\"Action\":\"s3tables:GetTable\","
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-iam-", "tagging", tagging)) {
            String tags = "{\"tags\":{\"team\":\"data\"}}";
            send(user.signer("s3tables"), "POST", "/tag/" + encoded(events), tags).then().statusCode(200);
            denied(send(user.signer("s3tables"), "POST", "/tag/" + encoded(orders), tags), "s3tables:TagResource");
            denied(send(user.signer("s3tables"), "POST", "/tag/" + encoded(bucket), tags), "s3tables:TagResource");
            send(user.signer("s3tables"), "GET", "/tag/" + encoded(events), null).then().statusCode(200)
                    .body("tags.team", equalTo("data"));
            denied(send(user.signer("s3tables"), "GET", "/tag/" + encoded(bucket), null),
                    "s3tables:ListTagsForResource");

            send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(events), null).then()
                    .statusCode(200);
            denied(send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(orders), null),
                    "s3tables:GetTable");

            denied(send(user.signer("s3tables"), "DELETE", "/tag/" + encoded(orders) + "?tagKeys=team", null),
                    "s3tables:UntagResource");
            send(user.signer("s3tables"), "DELETE", "/tag/" + encoded(events) + "?tagKeys=team", null).then()
                    .statusCode(204);
            denied(send(user.signer("s3tables"), "GET", "/get-table?tableArn=" + encoded(events), null),
                    "s3tables:GetTable");
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    @Test
    void encryptionReadbackRequiresPermissionOnTheRequestedBucket() throws Exception {
        String bucket = createBucket();
        try {
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-enc-");
                    S3TablesClient client = s3TablesClient(user)) {
                encryptionDenied(client, bucket);
            }
            String other = createBucket();
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-enc-", "read",
                    allow("\"s3tables:GetTableBucketEncryption\"", bucket));
                    S3TablesClient client = s3TablesClient(user)) {
                assertEquals("AES256", client.getTableBucketEncryption(request -> request.tableBucketARN(bucket))
                        .encryptionConfiguration().sseAlgorithmAsString());
                encryptionDenied(client, other);
            } finally {
                send(admin, "DELETE", "/buckets/" + encoded(other), null).then().statusCode(204);
            }
            String policy = """
                    {
                      "Version": "2012-10-17",
                      "Statement": [
                        {
                          "Effect": "Allow",
                          "Action": "s3tables:GetTableBucketEncryption",
                          "Resource": "*"
                        },
                        {
                          "Effect": "Deny",
                          "Action": "s3tables:GetTableBucketEncryption",
                          "Resource": "%s"
                        }
                      ]
                    }
                    """.formatted(bucket);
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-enc-", "deny", policy);
                    S3TablesClient client = s3TablesClient(user)) {
                encryptionDenied(client, bucket);
            }
        } finally {
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    @Test
    void bucketEncryptionWritesAreCheckedOnTheBucketTheirPathNames() throws Exception {
        String bucket = createBucket();
        String other = createBucket();
        String body = "{\"encryptionConfiguration\":{\"sseAlgorithm\":\"AES256\"}}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-enc-", "write",
                allow("[\"s3tables:PutTableBucketEncryption\",\"s3tables:DeleteTableBucketEncryption\"]", bucket))) {
            send(user.signer("s3tables"), "PUT", "/buckets/" + encoded(bucket) + "/encryption", body).then()
                    .statusCode(200);
            send(user.signer("s3tables"), "DELETE", "/buckets/" + encoded(bucket) + "/encryption", null).then()
                    .statusCode(204);
            denied(send(user.signer("s3tables"), "PUT", "/buckets/" + encoded(other) + "/encryption", body),
                    "s3tables:PutTableBucketEncryption");
            denied(send(user.signer("s3tables"), "DELETE", "/buckets/" + encoded(other) + "/encryption", null),
                    "s3tables:DeleteTableBucketEncryption");
        } finally {
            send(admin, "DELETE", "/buckets/" + encoded(other), null).then().statusCode(204);
            send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
        }
    }

    @Test
    void tableEncryptionReadbackIsCheckedOnTheTableItsPathNames() throws Exception {
        String bucket = createBucket();
        String events = createTable(bucket, "analytics", "events");
        createTable(bucket, "analytics", "orders");
        String path = "/tables/" + encoded(bucket) + "/analytics/";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "s3t-enc-", "read",
                allow("\"s3tables:GetTableEncryption\"", events))) {
            send(user.signer("s3tables"), "GET", path + "events/encryption", null).then().statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("AES256"));
            denied(send(user.signer("s3tables"), "GET", path + "orders/encryption", null),
                    "s3tables:GetTableEncryption");
        } finally {
            deleteBucket(bucket, "analytics");
        }
    }

    private S3TablesClient s3TablesClient(SignedIamUsers.User user) {
        return AwsTestClients.create(S3TablesClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, endpoint);
    }

    private static void encryptionDenied(S3TablesClient client, String bucket) {
        S3TablesException error = assertThrows(S3TablesException.class,
                () -> client.getTableBucketEncryption(request -> request.tableBucketARN(bucket)));
        assertEquals(403, error.statusCode());
        assertTrue(error.getMessage().contains("not authorized to perform: s3tables:GetTableBucketEncryption"),
                error.getMessage());
    }

    private String createTable(String bucket, String namespace, String name) throws Exception {
        send(admin, "PUT", "/namespaces/" + encoded(bucket), "{\"namespace\":[\"" + namespace + "\"]}");
        return send(admin, "PUT", "/tables/" + encoded(bucket) + "/" + namespace + "/",
                "{\"name\":\"" + name + "\",\"format\":\"ICEBERG\"}").then().statusCode(200)
                .extract().path("tableARN");
    }

    /** Deletes the bucket's tables in the namespaces given, the namespaces and the bucket. */
    private void deleteBucket(String bucket, String... namespaces) throws Exception {
        for (String namespace : namespaces) {
            List<String> tables = send(admin, "GET", "/tables/" + encoded(bucket) + "?namespace=" + namespace, null)
                    .then().statusCode(200).extract().path("tables.name");
            for (String table : tables) {
                send(admin, "DELETE", "/tables/" + encoded(bucket) + "/" + namespace + "/" + table, null).then()
                        .statusCode(204);
            }
            send(admin, "DELETE", "/namespaces/" + encoded(bucket) + "/" + namespace, null).then().statusCode(204);
        }
        send(admin, "DELETE", "/buckets/" + encoded(bucket), null).then().statusCode(204);
    }

    private String createBucket() throws Exception {
        return createBucket(null);
    }

    /** The ARN of a table bucket the administrator creates, with the {@code tags} object if any. */
    private String createBucket(String tags) throws Exception {
        String name = "iam-" + UUID.randomUUID().toString().substring(0, 8);
        return send(admin, "PUT", "/buckets", "{\"name\":\"" + name + "\""
                + (tags == null ? "" : ",\"tags\":" + tags) + "}").then().statusCode(200).extract().path("arn");
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}

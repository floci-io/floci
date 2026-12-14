package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.glue.GlueCatalogService;
import io.floci.aws.services.s3tables.S3TablesService;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;

/**
 * Under IAM enforcement, each route of the Glue Iceberg REST endpoint is checked as the Glue operation AWS's Glue
 * Developer Guide documents it as, on the account's Data Catalog and on the database and table the request names in
 * its path or a create's body, the members of that operation Apache Iceberg's Glue catalog gives them to, and on no
 * Glue member a caller adds to an Iceberg body; a token Floci minted for its query engine is answered as the account
 * and Region it was minted for.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class GlueIcebergIamIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    GlueIcebergTokens tokens;

    @Inject
    S3TablesService s3Tables;

    @Inject
    GlueCatalogService catalogs;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void eachRouteIsCheckedAsTheGlueOperationAwsDocumentsItAs() throws Exception {
        String catalog = "arn:aws:glue:us-east-1:000000000000:catalog";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:GetCatalog", catalog) + "," + allow("glue:GetDatabase", catalog)))) {
            AwsRequestSigner signer = user.signer("glue");
            send(signer, "GET", "/iceberg/v1/config", null).then().statusCode(200)
                    .body("overrides.prefix", equalTo("catalogs/:"));
            send(signer, "GET", "/iceberg/v1/catalogs/:/namespaces", null).then().statusCode(200);
            refused(send(signer, "POST", "/iceberg/v1/catalogs/:/namespaces", "{\"namespace\":[\"refused\"]}"),
                    "glue:CreateDatabase");
            // An operation's alternative route of another method is checked as that operation too.
            refused(send(signer, "HEAD", "/iceberg/v1/catalogs/:/namespaces/refused/tables/t", null), null);
            refused(send(signer, "GET", "/iceberg/v1/catalogs/:/namespaces/refused/tables/t", null), "glue:GetTable");
        }
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetDatabase\","
                        + "\"Resource\":\"" + catalog + "\"}"))) {
            send(user.signer("glue"), "GET", "/iceberg/v1/config", null).then().statusCode(200);
            refused(send(user.signer("glue"), "GET", "/iceberg/v1/catalogs/:/namespaces", null), "glue:GetDatabase");
        }
        // A table's route is checked on the table its path names, as Glue's GetTable request names it.
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetTable\","
                        + "\"Resource\":\"arn:aws:glue:us-east-1:000000000000:table/refused/t\"}"))) {
            refused(send(user.signer("glue"), "GET", "/iceberg/v1/catalogs/:/namespaces/refused/tables/t", null),
                    "glue:GetTable");
        }
        send(AwsRequestSigner.signedAs("test", "test", "glue"), "GET", "/iceberg/v1/config", null).then()
                .statusCode(200).body("overrides.prefix", equalTo("catalogs/:"));
    }

    /**
     * AWS answers a refusal on the Iceberg REST endpoint in Apache Iceberg's {@code ErrorModel}, which an Iceberg
     * client reads, with the IAM message and Glue's {@code AccessDeniedException} as its type; a HEAD gets the status
     * alone. Glue's own API keeps the AWS JSON error.
     */
    @Test
    void aRefusalAnswersWithTheIcebergErrorModel() throws Exception {
        String catalog = "arn:aws:glue:us-east-1:000000000000:catalog";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:GetCatalog", catalog)))) {
            AwsRequestSigner signer = user.signer("glue");
            send(signer, "GET", "/iceberg/v1/catalogs/:/namespaces", null).then()
                    .statusCode(403)
                    .contentType(startsWith("application/json"))
                    .body("size()", equalTo(1))
                    .body("error.size()", equalTo(3))
                    .body("error.code", equalTo(403))
                    .body("error.type", equalTo("AccessDeniedException"))
                    .body("error.message", equalTo("User: arn:aws:iam::000000000000:user/" + user.name()
                            + " is not authorized to perform: glue:GetDatabase on resource: " + catalog
                            + " because no identity-based policy allows the glue:GetDatabase action"));
            send(signer, "HEAD", "/iceberg/v1/catalogs/:/namespaces/refused/tables/t", null).then()
                    .statusCode(403)
                    .body(emptyString());

            URI root = endpoint.resolve("/");
            byte[] getDatabases = "{}".getBytes(StandardCharsets.UTF_8);
            given().headers(signer.headersFor("POST", root, Map.of("x-amz-target", "AWSGlue.GetDatabases"),
                            getDatabases))
                    .header("X-Amz-Target", "AWSGlue.GetDatabases")
                    .contentType("application/x-amz-json-1.1")
                    .body(getDatabases)
                    .post(root)
                    .then()
                    .statusCode(400)
                    .body("__type", equalTo("AccessDeniedException"))
                    .body("error", nullValue());
        }
    }

    /**
     * A Glue member an Iceberg request's body carries is not read: the request is Apache Iceberg's, so a caller added
     * it. It gives no condition key a value, as a tag the namespace never gets would, and names no resource, as a
     * database other than the one the request creates would; the namespace the body names is the database it is
     * checked on.
     */
    @Test
    void aGlueMemberAnIcebergBodyCarriesIsNotRead() throws Exception {
        String catalog = "arn:aws:glue:us-east-1:000000000000:catalog";
        String taggedCreate = "{\"Effect\":\"Allow\",\"Action\":[\"glue:CreateDatabase\",\"glue:TagResource\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:RequestTag/team\":\"data\"}}}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:GetCatalog", catalog) + "," + taggedCreate))) {
            refused(send(user.signer("glue"), "POST", "/iceberg/v1/catalogs/:/namespaces",
                    "{\"namespace\":[\"tagged\"],\"Tags\":{\"team\":\"data\"}}"), "glue:CreateDatabase");
        }
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:CreateDatabase\","
                        + "\"Resource\":\"arn:aws:glue:us-east-1:000000000000:database/decoy\"}"))) {
            send(user.signer("glue"), "POST", "/iceberg/v1/catalogs/:/namespaces",
                    "{\"namespace\":[\"named\"],\"DatabaseInput\":{\"Name\":\"decoy\"}}").then().statusCode(200);
        }
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:CreateDatabase\","
                        + "\"Resource\":\"arn:aws:glue:us-east-1:000000000000:database/denied\"}"))) {
            refused(send(user.signer("glue"), "POST", "/iceberg/v1/catalogs/:/namespaces",
                    "{\"namespace\":[\"denied\"]}"), "glue:CreateDatabase");
        }
        send(AwsRequestSigner.signedAs("test", "test", "glue"), "DELETE", "/iceberg/v1/catalogs/:/namespaces/named",
                null).then().statusCode(204);
    }

    /**
     * A table of a catalog federated from S3 Tables is checked on its own ARN, the catalog's path before its database,
     * as the Glue Developer Guide gives it ({@code table/s3tablescatalog/<bucket>/<namespace>/<table>}): through the
     * Iceberg REST endpoint, whose prefix spells the catalog ID's {@code /} as {@code :}, and through Glue's own API
     * naming the catalog by its {@code CatalogId}. A policy on the default catalog's table of that name neither allows
     * nor refuses it.
     */
    @Test
    void aFederatedCatalogsTableIsCheckedOnItsOwnArn() throws Exception {
        String bucketName = "iam-" + System.nanoTime();
        ObjectNode federated = (ObjectNode) JacksonConfig.jsonMapper().readTree("""
                {"FederatedCatalog":{"Identifier":"arn:aws:s3tables:us-east-1:000000000000:bucket/%s",
                 "ConnectionName":"aws:s3tables"}}""".formatted(bucketName));
        // Each resource's delete, pushed once the setup makes it, so a setup failing part way deletes what it made.
        Deque<Runnable> deletes = new ArrayDeque<>();
        String bucketArn = RequestScopes.callAs("000000000000", "us-east-1",
                () -> s3Tables.createTableBucket(bucketName, null, null, Map.of(), "us-east-1").getArn());
        deletes.push(() -> s3Tables.deleteTableBucket(bucketArn, "us-east-1"));
        String glue = "arn:aws:glue:us-east-1:000000000000:";
        String under = "s3tablescatalog/" + bucketName;
        String iceberg = "/iceberg/v1/catalogs/s3tablescatalog:" + bucketName + "/namespaces/sales/tables/orders";
        String getTable = "{\"CatalogId\":\"" + under + "\",\"DatabaseName\":\"sales\",\"Name\":\"orders\"}";
        try {
            RequestScopes.runAs("000000000000", "us-east-1", () -> {
                s3Tables.createNamespace(bucketArn, List.of("sales"), "us-east-1");
                deletes.push(() -> s3Tables.deleteNamespace(bucketArn, "sales", "us-east-1"));
                s3Tables.createTable(bucketArn, "sales", "orders", "ICEBERG", Map.of("iceberg", Map.of("schema",
                        Map.of("fields", List.of(Map.of("name", "id", "type", "long"))))), null, null, Map.of(),
                        "us-east-1");
                deletes.push(() -> s3Tables.deleteTable(bucketArn, "sales", "orders", "us-east-1"));
                catalogs.createCatalog("s3tablescatalog", federated, Map.of(), "us-east-1");
                deletes.push(() -> catalogs.deleteCatalog("s3tablescatalog", "us-east-1"));
            });
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                    policy(allow("glue:GetTable", glue + "catalog") + "," + allow("glue:GetTable",
                            glue + "database/" + under + "/sales") + "," + allow("glue:GetTable",
                            glue + "table/" + under + "/sales/orders")))) {
                AwsRequestSigner signer = user.signer("glue");
                send(signer, "GET", iceberg, null).then().statusCode(200);
                send(signer, "GET", "/iceberg/v1/catalogs/000000000000:s3tablescatalog:" + bucketName
                        + "/namespaces/sales/tables/orders", null).then().statusCode(200);
                glueJson(signer, "GetTable", getTable).then().statusCode(200).body("Table.Name", equalTo("orders"));
                // The default catalog's table of that name is another table.
                refused(send(signer, "GET", "/iceberg/v1/catalogs/:/namespaces/sales/tables/orders", null),
                        "glue:GetTable");
            }
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                    policy(allow("glue:GetTable", glue + "catalog") + "," + allow("glue:GetTable",
                            glue + "database/sales") + "," + allow("glue:GetTable", glue + "table/sales/orders")))) {
                refused(send(user.signer("glue"), "GET", iceberg, null), "glue:GetTable");
                glueJson(user.signer("glue"), "GetTable", getTable).then().statusCode(400)
                        .body("__type", equalTo("AccessDeniedException"))
                        .body("message", containsString(glue + "database/" + under + "/sales"));
            }
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                    policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetTable\","
                            + "\"Resource\":\"" + glue + "table/" + under + "/sales/orders\"}"))) {
                refused(send(user.signer("glue"), "GET", iceberg, null), "glue:GetTable");
                glueJson(user.signer("glue"), "GetTable", getTable).then().statusCode(400)
                        .body("__type", equalTo("AccessDeniedException"));
            }
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "glue-iceberg-", "glue",
                    policy(allow("glue:*", "*") + ",{\"Effect\":\"Deny\",\"Action\":\"glue:GetTable\","
                            + "\"Resource\":\"" + glue + "table/sales/orders\"}"))) {
                send(user.signer("glue"), "GET", iceberg, null).then().statusCode(200);
                glueJson(user.signer("glue"), "GetTable", getTable).then().statusCode(200);
            }
        } finally {
            // The last made first: the catalog, the table, the namespace, then the bucket.
            RequestScopes.runAs("000000000000", "us-east-1", () -> deletes.forEach(Runnable::run));
        }
    }

    @Test
    void aMintedTokenActsAsItsAccountUntilRevokedAndAnUnknownOneReachesNothing() {
        String token = tokens.mint("111122223333", "eu-west-1", Duration.ofMinutes(5));
        try {
            bearer(token, "/iceberg/v1/config?warehouse=111122223333").then().statusCode(200)
                    .body("overrides.prefix", equalTo("catalogs/111122223333"));
            bearer(token, "/iceberg/v1/config?warehouse=000000000000").then().statusCode(400)
                    .body("error.type", equalTo("BadRequestException"));
        } finally {
            tokens.revoke(token);
        }
        bearer(token, "/iceberg/v1/config?warehouse=111122223333").then().statusCode(not(equalTo(200)));
        bearer("not-a-minted-token", "/iceberg/v1/config").then().statusCode(not(equalTo(200)));
    }

    private Response bearer(String token, String path) {
        return given().urlEncodingEnabled(false).header("Authorization", "Bearer " + token)
                .get(endpoint.resolve(path));
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        URI uri = endpoint.resolve(path);
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        RequestSpecification request = given().urlEncodingEnabled(false)
                .headers(signer.headersFor(method, uri, Map.of(), bytes));
        if (body != null) {
            request = request.contentType("application/json").body(bytes);
        }
        return request.request(method, uri);
    }

    /** A request of Glue's own API, the JSON protocol's, to the operation given. */
    private Response glueJson(AwsRequestSigner signer, String operation, String body) throws Exception {
        URI root = endpoint.resolve("/");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return given().headers(signer.headersFor("POST", root, Map.of("x-amz-target", "AWSGlue." + operation), bytes))
                .header("X-Amz-Target", "AWSGlue." + operation)
                .contentType("application/x-amz-json-1.1")
                .body(bytes)
                .post(root);
    }

    /** A refusal of the action, which a HEAD answers with its status alone. */
    private static void refused(Response response, String action) {
        response.then().statusCode(403);
        if (action != null) {
            response.then().body(containsString("not authorized to perform: " + action));
        }
    }

    private static String policy(String statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}";
    }

    private static String allow(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }
}

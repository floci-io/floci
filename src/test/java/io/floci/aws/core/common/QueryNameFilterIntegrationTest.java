package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.cbor.CBORMapper;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.presignedQuery;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.QueryRequests.unknownNames;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An operation acts on the query parameters its access check has seen: a name that differs from a declared one only
 * in case is ignored by both, whether the operation declares it as an argument or in a bean.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class QueryNameFilterIntegrationTest {

    private static final String ADMIN = "test";
    private static final String KEY = "/doc";
    private static final String TOO_MANY = "The request has more than 1024 query parameters.";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String bucket;
    private String userName;
    private String accessKeyId;

    @BeforeEach
    void createUserAndBucket() {
        bucket = uniqueName("query-names");
        s3(ADMIN).when().put("/" + bucket).then().statusCode(200);
        cleanup.register(() -> EnforcementFixtures.removeBucket(port(), auth(ADMIN, "s3"), bucket));
        s3(ADMIN).body("<VersioningConfiguration><Status>Enabled</Status></VersioningConfiguration>")
                .when().put("/" + bucket + "?versioning").then().statusCode(200);
        userName = uniqueName("query-names");
        accessKeyId = EnforcementFixtures.createUser(cleanup, port(), auth(ADMIN, "iam"), userName).accessKeyId();
    }

    @ParameterizedTest
    @ValueSource(strings = {"VersionId", "versionid", "VERSIONID"})
    void aDeleteIgnoresAVersionIdInAnotherCase(String name) {
        String first = put("one");
        allow("s3:DeleteObject");

        s3(accessKeyId, "DELETE", name + "=" + first).statusCode(204)
                .header("x-amz-delete-marker", equalTo("true"));

        s3(ADMIN, "GET", "versionId=" + first).statusCode(200).body(equalTo("one"));
    }

    @Test
    void aReadIgnoresAVersionIdInAnotherCase() {
        String first = put("one");
        put("two");
        allow("s3:GetObject");

        s3(accessKeyId, "GET", "VersionId=" + first).statusCode(200).body(equalTo("two"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"VersionId=%1$s&versionId=%2$s", "versionId=%2$s&VersionId=%1$s",
            "VersionId=%1$s&versionId=%2$s&VERSIONID=%1$s"})
    void aVersionIdSentInBothCasesIsTheDeclaredOne(String query) {
        String first = put("one");
        String second = put("two");
        put("three");
        String both = query.formatted(first, second);
        allow("s3:GetObject", "s3:DeleteObject");

        s3(accessKeyId, "GET", both).statusCode(403).body(containsString("s3:GetObjectVersion"));
        s3(accessKeyId, "DELETE", both).statusCode(403).body(containsString("s3:DeleteObjectVersion"));

        allow("s3:GetObjectVersion", "s3:DeleteObjectVersion");
        s3(accessKeyId, "GET", both).statusCode(200).body(equalTo("two"));
        s3(accessKeyId, "DELETE", both).statusCode(204);
        s3(ADMIN, "GET", "versionId=" + second).statusCode(404);
        s3(ADMIN, "GET", "versionId=" + first).statusCode(200).body(equalTo("one"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ACL&acl", "acl&ACL"})
    void anObjectSubresourceSentInBothCasesIsTheKnownOne(String query) {
        put("one");
        allow("s3:GetObject", "s3:PutObject");

        s3(accessKeyId, "GET", query).statusCode(403).body(containsString("s3:GetObjectAcl"));
        s3(accessKeyId, "PUT", query).statusCode(403).body(containsString("s3:PutObjectAcl"));

        allow("s3:GetObjectAcl");
        s3(accessKeyId, "GET", query).statusCode(200).body(containsString("<AccessControlPolicy"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"POLICY&policy", "policy&POLICY"})
    void aBucketSubresourceSentInBothCasesIsTheKnownOne(String query) {
        allow("s3:ListBucket", "s3:DeleteBucket");

        s3Bucket("GET", query).statusCode(403).body(containsString("s3:GetBucketPolicy"));
        s3Bucket("DELETE", query).statusCode(403).body(containsString("s3:DeleteBucketPolicy"));
    }

    @Test
    void moreParametersThanTheServerDecodesAreRefusedInTheCallersForm() {
        put("one");
        allow("s3:GetObject");

        s3(accessKeyId, "GET", unknownNames(1024) + "&acl").statusCode(414)
                .body("Error.Code", equalTo("InvalidRequest")).body("Error.Message", equalTo(TOO_MANY));
        s3Bucket("GET", unknownNames(1024) + "&policy").statusCode(414).body("Error.Code", equalTo("InvalidRequest"));
        efs(accessKeyId).urlEncodingEnabled(false).get("/2015-02-01/file-systems?" + unknownNames(1025)).then()
                .statusCode(414).body("__type", equalTo("InvalidRequest")).body("message", equalTo(TOO_MANY));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Action=ListQueues&Version=2012-11-05&%s", "%s&Action=ListQueues&Version=2012-11-05"})
    void theRefusalOfAQueryRequestHasItsFormWhereverTheActionStands(String query) {
        given().port(port()).header("Authorization", auth(accessKeyId, "sqs")).urlEncodingEnabled(false)
                .get("/?" + query.formatted(unknownNames(1024))).then()
                .statusCode(414).body("ErrorResponse.Error.Code", equalTo("InvalidRequest"));
    }

    @Test
    void theRefusalOfAPresignedRequestHasItsServicesFormWhereverTheCredentialStands() {
        given().port(port()).urlEncodingEnabled(false)
                .get("/" + bucket + KEY + "?" + unknownNames(1024) + "&" + presignedQuery(accessKeyId, "s3")).then()
                .statusCode(414).body("Error.Code", equalTo("InvalidRequest"));
    }

    @Test
    void theRefusalOfAQueryRequestOnlyItsRouteIdentifiesHasTheQueryForm() {
        given().port(port()).header("Authorization", auth(accessKeyId, "sqs"))
                .header("Smithy-Protocol", "unrecognised").contentType("application/x-www-form-urlencoded")
                .body("Action=ListQueues&Version=2012-11-05").urlEncodingEnabled(false)
                .post("/?" + unknownNames(1025)).then().statusCode(414)
                .body("ErrorResponse.Error.Code", equalTo("InvalidRequest"))
                .body("ErrorResponse.Error.Message", equalTo(TOO_MANY));
    }

    @ParameterizedTest
    @CsvSource({"/, application/x-amz-cbor-1.1",
            "/service/GraniteServiceVersion20100801/operation/ListMetrics, application/cbor"})
    void theRefusalOfACborRequestOnlyItsRouteIdentifiesIsCbor(String path, String contentType) {
        byte[] refusal = given().port(port()).header("Authorization", auth(accessKeyId, "kinesis"))
                .header("Smithy-Protocol", "unrecognised").header("X-Amz-Target", "Kinesis_20131202.ListStreams")
                .contentType(contentType).body(new byte[] {(byte) 0xa0}).urlEncodingEnabled(false)
                .post(path + "?" + unknownNames(1025)).then().statusCode(414).contentType(contentType)
                .extract().asByteArray();

        JsonNode error = new CBORMapper().readTree(refusal);
        assertEquals("InvalidRequest", error.path("__type").asString());
        assertEquals(TOO_MANY, error.path("message").asString());
    }

    @Test
    void asManyParametersAsTheServerDecodesAreChecked() {
        put("one");
        allow("s3:GetObject");

        s3(accessKeyId, "GET", unknownNames(1023) + "&acl").statusCode(403).body(containsString("s3:GetObjectAcl"));

        allow("s3:GetObjectAcl");
        s3(accessKeyId, "GET", unknownNames(1023) + "&acl").statusCode(200)
                .body(containsString("<AccessControlPolicy"));
    }

    @Test
    void aDeleteIgnoresAnUploadIdInAnotherCase() {
        put("one");
        String upload = s3(ADMIN, "POST", "uploads").statusCode(200)
                .extract().xmlPath().getString("InitiateMultipartUploadResult.UploadId");
        cleanup.register(() -> s3(ADMIN, "DELETE", "uploadId=" + upload).statusCode(204));
        allow("s3:DeleteObject");

        s3(accessKeyId, "DELETE", "UploadId=" + upload).statusCode(204)
                .header("x-amz-delete-marker", equalTo("true"));

        s3(ADMIN, "GET", "uploadId=" + upload).statusCode(200);
    }

    @Test
    void anUntagIgnoresTagKeysInAnotherCase() {
        String fileSystem = efs(ADMIN).contentType("application/json")
                .body("""
                        {"CreationToken":"%s","Tags":[{"Key":"owner","Value":"a"},{"Key":"team","Value":"b"}]}"""
                        .formatted(bucket))
                .post("/2015-02-01/file-systems").then().statusCode(201).extract().path("FileSystemId");
        cleanup.register(() -> efs(ADMIN).delete("/2015-02-01/file-systems/" + fileSystem).then().statusCode(204));
        String tags = "/2015-02-01/resource-tags/" + fileSystem;

        efs(ADMIN).delete(tags + "?TagKeys=owner");
        efs(ADMIN).get(tags).then().statusCode(200).body("Tags.Key", hasItems("owner", "team"));

        efs(ADMIN).delete(tags + "?TagKeys=owner&tagKeys=team").then().statusCode(200);
        efs(ADMIN).get(tags).then().statusCode(200).body("Tags.Key", equalTo(List.of("owner")));
    }

    private String put(String body) {
        return s3(ADMIN).body(body)
                .when().put("/" + bucket + KEY).then().statusCode(200).extract().header("x-amz-version-id");
    }

    private void allow(String... actions) {
        EnforcementFixtures.putUserPolicy(port(), auth(ADMIN, "iam"), userName, "query-names",
                policyOf(statement("Allow", List.of(actions), "*")));
    }

    private ValidatableResponse s3(String caller, String method, String query) {
        return s3(caller).urlEncodingEnabled(false)
                .when().request(method, "/" + bucket + KEY + "?" + query).then();
    }

    private ValidatableResponse s3Bucket(String method, String query) {
        return s3(accessKeyId).urlEncodingEnabled(false)
                .when().request(method, "/" + bucket + "?" + query).then();
    }

    private static RequestSpecification s3(String caller) {
        return given().port(port()).header("Authorization", auth(caller, "s3"));
    }

    private static RequestSpecification efs(String caller) {
        return given().port(port()).header("Authorization", auth(caller, "elasticfilesystem"));
    }

    private static int port() {
        return baseUri.getPort();
    }
}

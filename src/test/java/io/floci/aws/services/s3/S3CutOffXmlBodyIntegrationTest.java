package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.UUID;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

/**
 * S3 refuses a configuration whose XML is cut off, and keeps the configuration it had. Each case stores one document,
 * then sends another without its closing root tag, so every setting in it could be read before the parse error.
 */
@QuarkusTest
class S3CutOffXmlBodyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String GRANTS = "<AccessControlPolicy><Owner><ID>o</ID></Owner><AccessControlList><Grant>"
            + "<Grantee xmlns:xsi=\"http://www.w3.org/2001/XMLSchema-instance\" xsi:type=\"CanonicalUser\">"
            + "<ID>%s</ID></Grantee><Permission>READ</Permission></Grant></AccessControlList></AccessControlPolicy>";

    private final Deque<String> buckets = new ArrayDeque<>();

    @AfterEach
    void deleteBuckets() {
        buckets.forEach(bucket -> given().when().delete("/" + bucket).then().statusCode(204));
    }

    static Stream<Arguments> bucketConfigurations() {
        return Stream.of(
                arguments("tagging", tagging("a"), tagging("b")),
                arguments("object-lock", objectLock(1), objectLock(9)),
                arguments("website", website("index.html"), website("other.html")),
                arguments("cors", cors("https://a.example"), cors("*")),
                arguments("lifecycle", lifecycle(30), lifecycle(1)),
                arguments("acl", GRANTS.formatted("a"), GRANTS.formatted("b")),
                arguments("encryption", encryption("AES256"), encryption("aws:kms")),
                arguments("publicAccessBlock", publicAccessBlock(true), publicAccessBlock(false)),
                arguments("ownershipControls", ownership("ObjectWriter"), ownership("BucketOwnerPreferred")),
                arguments("requestPayment", "<RequestPaymentConfiguration><Payer>BucketOwner</Payer>"
                        + "</RequestPaymentConfiguration>", "<RequestPaymentConfiguration><Payer>Requester</Payer>"
                        + "</RequestPaymentConfiguration>"),
                arguments("accelerate", status("AccelerateConfiguration", "Enabled"),
                        status("AccelerateConfiguration", "Suspended")),
                arguments("notification", "<NotificationConfiguration/>",
                        "<NotificationConfiguration><EventBridgeConfiguration/></NotificationConfiguration>"),
                arguments("metrics&id=m", "<MetricsConfiguration><Id>m</Id></MetricsConfiguration>",
                        "<MetricsConfiguration><Id>m</Id><Filter><Prefix>p</Prefix></Filter></MetricsConfiguration>"),
                arguments("intelligent-tiering&id=t", tiering(90), tiering(180)),
                arguments("analytics&id=n", analytics("a"), analytics("b")),
                arguments("abac", status("AbacStatus", "Disabled"), status("AbacStatus", "Enabled")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("bucketConfigurations")
    void aCutOffBucketConfigurationIsRefusedAndChangesNothing(String subresource, String stored, String next) {
        String bucket = createBucket("cut-off-" + subresource.replaceAll("[^A-Za-z-].*", "").toLowerCase());
        assertRefusedAndUnchanged(given(), "/" + bucket + "?" + subresource, stored, next);
    }

    @Test
    void aCutOffVersioningConfigurationIsRefusedAndVersioningStaysOn() {
        // Without Object Lock, under which versioning cannot be suspended at all.
        String bucket = createBucket("cut-off-versioning", false);
        assertRefusedAndUnchanged(given(), "/" + bucket + "?versioning", status("VersioningConfiguration", "Enabled"),
                status("VersioningConfiguration", "Suspended"));
    }

    @Test
    void aCutOffLoggingConfigurationIsRefusedAndLoggingStaysOn() {
        String bucket = createBucket("cut-off-logging");
        String target = createBucket("cut-off-logging-target");
        String logging = "<BucketLoggingStatus><LoggingEnabled><TargetBucket>" + target + "</TargetBucket>"
                + "<TargetPrefix>%s</TargetPrefix></LoggingEnabled></BucketLoggingStatus>";
        assertRefusedAndUnchanged(given(), "/" + bucket + "?logging", logging.formatted("a/"), logging.formatted("b/"));
        assertRefusedAndUnchanged(given(), "/" + bucket + "?logging", logging.formatted("a/"),
                "<BucketLoggingStatus></BucketLoggingStatus>");
    }

    static Stream<Arguments> objectConfigurations() {
        return Stream.of(
                arguments("tagging", tagging("a"), tagging("b")),
                arguments("retention", retention(2090), retention(2099)),
                arguments("legal-hold", status("LegalHold", "ON"), status("LegalHold", "OFF")),
                arguments("acl", GRANTS.formatted("a"), GRANTS.formatted("b")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("objectConfigurations")
    void aCutOffObjectConfigurationIsRefusedAndChangesNothing(String subresource, String stored, String next) {
        String bucket = createBucket("cut-off-object-" + subresource);
        String version = given().body("data").when().put("/" + bucket + "/key").then().statusCode(200)
                .extract().header("x-amz-version-id");
        try {
            assertRefusedAndUnchanged(given(), "/" + bucket + "/key?" + subresource, stored, next);
        } finally {
            given().body(status("LegalHold", "OFF")).when().put("/" + bucket + "/key?legal-hold");
            given().header("x-amz-bypass-governance-retention", "true").when()
                    .delete("/" + bucket + "/key?versionId=" + version).then().statusCode(204);
        }
    }

    @Test
    void aCutOffCreateBucketConfigurationCreatesNoBucket() {
        String bucket = "cut-off-create-" + UUID.randomUUID();
        assertMalformed(given().body("<CreateBucketConfiguration><LocationConstraint>eu-west-1</LocationConstraint>")
                .when().put("/" + bucket));
        given().when().head("/" + bucket).then().statusCode(404);
    }

    @Test
    void aCutOffAccountPublicAccessBlockIsRefusedAndChangesNothing() {
        String account = "111122223333";
        assertRefusedAndUnchanged(given().header("x-amz-account-id", account).auth().none()
                        .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                                + "/20260101/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=x"),
                "/v20180820/configuration/publicAccessBlock", publicAccessBlock(true), publicAccessBlock(false));
    }

    @Test
    void aCutOffAccessPointRequestIsRefusedAndChangesNothing() {
        String bucket = createBucket("cut-off-access-point");
        String create = "<CreateAccessPointRequest><Bucket>" + bucket + "</Bucket></CreateAccessPointRequest>";
        String name = "cut-off-" + UUID.randomUUID();
        String path = "/v20180820/accesspoint/" + name;
        assertMalformed(control().body(cutOff(create)).when().put(path));
        control().when().get(path).then().statusCode(404);

        control().body(create).when().put(path).then().statusCode(200);
        String policy = "<PutAccessPointPolicyRequest><Policy>{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"%s\","
                + "\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"},"
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:us-east-1:" + ACCOUNT
                + ":accesspoint/" + name + "/object/*\"}]}</Policy></PutAccessPointPolicyRequest>";
        try {
            assertRefusedAndUnchanged(control(), path + "/policy", policy.formatted("a"), policy.formatted("b"));
        } finally {
            control().when().delete(path).then().statusCode(200);
        }
    }

    @Test
    void aCutOffTagResourceRequestAddsNoTag() {
        String bucket = createBucket("cut-off-control-tags");
        String path = "/v20180820/tags/arn:aws:s3:::" + bucket;
        assertMalformed(control().urlEncodingEnabled(false)
                .body("<TagResourceRequest><Tags><Tag><Key>k</Key><Value>v</Value></Tag></Tags>").when().post(path));
        given().when().get("/" + bucket + "?tagging").then().statusCode(404);
    }

    private static void assertRefusedAndUnchanged(RequestSpecification spec, String path, String stored, String next) {
        RequestSpecification request = given().spec(spec).urlEncodingEnabled(false);
        int accepted = given().spec(request).body(stored).when().put(path).statusCode();
        assertEquals(2, accepted / 100, "the whole document is accepted, not " + accepted);
        String before = given().spec(request).when().get(path).asString();

        assertMalformed(given().spec(request).body(cutOff(next)).when().put(path));

        assertEquals(before, given().spec(request).when().get(path).asString());
    }

    private static void assertMalformed(Response response) {
        response.then().statusCode(400).body(containsString("<Code>MalformedXML</Code>"));
    }

    private static String cutOff(String xml) {
        return xml.substring(0, xml.lastIndexOf("</"));
    }

    private static RequestSpecification control() {
        return given().header("x-amz-account-id", ACCOUNT);
    }

    private String createBucket(String prefix) {
        return createBucket(prefix, true);
    }

    private String createBucket(String prefix, boolean objectLock) {
        // A whole UUID after the longest prefix would pass the 63 characters a bucket name may have.
        String name = prefix + "-" + UUID.randomUUID().toString().substring(0, 13);
        given().header("x-amz-bucket-object-lock-enabled", objectLock).header("x-amz-object-ownership", "ObjectWriter")
                .when().put("/" + name).then().statusCode(200);
        buckets.push(name);
        return name;
    }

    private static String status(String root, String status) {
        return "<" + root + "><Status>" + status + "</Status></" + root + ">";
    }

    private static String tagging(String value) {
        return "<Tagging><TagSet><Tag><Key>k</Key><Value>" + value + "</Value></Tag></TagSet></Tagging>";
    }

    private static String objectLock(int days) {
        return "<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled><Rule><DefaultRetention>"
                + "<Mode>GOVERNANCE</Mode><Days>" + days + "</Days></DefaultRetention></Rule></ObjectLockConfiguration>";
    }

    private static String website(String index) {
        return "<WebsiteConfiguration><IndexDocument><Suffix>" + index + "</Suffix></IndexDocument></WebsiteConfiguration>";
    }

    private static String cors(String origin) {
        return "<CORSConfiguration><CORSRule><AllowedOrigin>" + origin + "</AllowedOrigin>"
                + "<AllowedMethod>GET</AllowedMethod></CORSRule></CORSConfiguration>";
    }

    private static String lifecycle(int days) {
        return "<LifecycleConfiguration><Rule><ID>r</ID><Filter><Prefix></Prefix></Filter><Status>Enabled</Status>"
                + "<Expiration><Days>" + days + "</Days></Expiration></Rule></LifecycleConfiguration>";
    }

    private static String encryption(String algorithm) {
        return "<ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault><SSEAlgorithm>" + algorithm
                + "</SSEAlgorithm></ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>";
    }

    private static String publicAccessBlock(boolean on) {
        return ("<PublicAccessBlockConfiguration><BlockPublicAcls>%1$s</BlockPublicAcls><IgnorePublicAcls>%1$s"
                + "</IgnorePublicAcls><BlockPublicPolicy>%1$s</BlockPublicPolicy><RestrictPublicBuckets>%1$s"
                + "</RestrictPublicBuckets></PublicAccessBlockConfiguration>").formatted(on);
    }

    private static String ownership(String value) {
        return "<OwnershipControls><Rule><ObjectOwnership>" + value + "</ObjectOwnership></Rule></OwnershipControls>";
    }

    private static String tiering(int days) {
        return "<IntelligentTieringConfiguration><Id>t</Id><Status>Enabled</Status><Tiering><AccessTier>ARCHIVE_ACCESS"
                + "</AccessTier><Days>" + days + "</Days></Tiering></IntelligentTieringConfiguration>";
    }

    private static String analytics(String prefix) {
        return "<AnalyticsConfiguration><Id>n</Id><Filter><Prefix>" + prefix + "</Prefix></Filter><StorageClassAnalysis/>"
                + "</AnalyticsConfiguration>";
    }

    private static String retention(int year) {
        return "<Retention><Mode>GOVERNANCE</Mode><RetainUntilDate>" + year + "-01-01T00:00:00Z</RetainUntilDate></Retention>";
    }
}

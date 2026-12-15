package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Origin;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.xml.HasXPath.hasXPath;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * DistributionConfig members that a caller may omit on input but still expects to read
 * back. Logging is "Required: No" on the request, and CloudFront reports it on every
 * response with its defaults; the AWS SDKs and the Terraform provider read it
 * unconditionally.
 */
@QuarkusTest
class CloudFrontDistributionConfigMembersTest {

    private static final String DISTRIBUTIONS = "/2020-05-31/distribution";
    private static final String API = DISTRIBUTIONS + "/";
    private static final String LOGGING_ENABLED =
            "//*[local-name()='Logging']/*[local-name()='Enabled']";
    private static final String LOGGING_INCLUDE_COOKIES =
            "//*[local-name()='Logging']/*[local-name()='IncludeCookies']";
    private static final String LOGGING_BUCKET =
            "//*[local-name()='Logging']/*[local-name()='Bucket']";
    private static final String LOGGING_PREFIX =
            "//*[local-name()='Logging']/*[local-name()='Prefix']";
    private static final String WEB_ACL_ID =
            "//*[local-name()='WebACLId']";
    private static final String CONNECTION_MODE =
            "//*[local-name()='DistributionConfig']/*[local-name()='ConnectionMode']";

    private final CloudFrontService cloudFrontService;

    CloudFrontDistributionConfigMembersTest(CloudFrontService cloudFrontService) {
        this.cloudFrontService = cloudFrontService;
    }

    /** The minimum a caller can legally supply: no Logging element at all. */
    private String createMinimalDistribution(String originId) {
        Origin origin = new Origin();
        origin.setId(originId);
        origin.setDomainName("example.com");
        Map<String, Object> customOriginConfig = new LinkedHashMap<>();
        customOriginConfig.put("HTTPPort", "80");
        customOriginConfig.put("HTTPSPort", "443");
        customOriginConfig.put("OriginProtocolPolicy", "http-only");
        origin.setCustomOriginConfig(customOriginConfig);

        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId(originId);
        behavior.setViewerProtocolPolicy("allow-all");

        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setComment("members-test");
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);

        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        return cloudFrontService.createDistribution(distribution, Map.of()).getId();
    }

    @Test
    void getDistributionReportsLoggingDisabledByDefault() {
        String id = createMinimalDistribution("origin-logging");

        given()
        .when()
            .get(API + id)
        .then()
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("false")))
            .body(hasXPath(LOGGING_BUCKET, equalTo("")));
    }

    @Test
    void getDistributionConfigReportsLoggingToo() {
        // The Terraform provider reads the resource back immediately after create, so the
        // config response has to carry the member too: reporting it only on
        // GetDistribution would still leave the read-after-create short a field.
        String id = createMinimalDistribution("origin-logging-config");

        given()
        .when()
            .get(API + id + "/config")
        .then()
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("false")));
    }

    @Test
    void anExplicitLoggingConfigurationIsReportedBackInFull() {
        Origin origin = new Origin();
        origin.setId("origin-logging-explicit");
        origin.setDomainName("example.com");
        Map<String, Object> customOriginConfig = new LinkedHashMap<>();
        customOriginConfig.put("HTTPPort", "80");
        customOriginConfig.put("HTTPSPort", "443");
        customOriginConfig.put("OriginProtocolPolicy", "http-only");
        origin.setCustomOriginConfig(customOriginConfig);

        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("origin-logging-explicit");
        behavior.setViewerProtocolPolicy("allow-all");

        DistributionConfig config = new DistributionConfig();
        config.setEnabled(true);
        config.setComment("members-test-explicit");
        config.setOrigins(List.of(origin));
        config.setDefaultCacheBehavior(behavior);
        Map<String, Object> logging = new LinkedHashMap<>();
        logging.put("Enabled", "true");
        logging.put("IncludeCookies", "true");
        logging.put("Bucket", "logs.s3.amazonaws.com");
        logging.put("Prefix", "cf/");
        config.setLogging(logging);

        Distribution distribution = new Distribution();
        distribution.setConfig(config);
        String id = cloudFrontService.createDistribution(distribution, Map.of()).getId();

        given()
        .when()
            .get(API + id)
        .then()
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("true")))
            .body(hasXPath(LOGGING_INCLUDE_COOKIES, equalTo("true")))
            .body(hasXPath(LOGGING_BUCKET, equalTo("logs.s3.amazonaws.com")))
            .body(hasXPath(LOGGING_PREFIX, equalTo("cf/")));
    }

    /**
     * A DistributionConfig request body, which is what an SDK or the Terraform provider
     * actually sends. {@code additionalMembers} goes in verbatim so optional config
     * members can be tested through the same request shape.
     */
    private static String distributionConfigBody(String originId, String additionalMembers) {
        return """
                <DistributionConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <CallerReference>%s</CallerReference>
                  <Enabled>true</Enabled>
                  <Comment>members-test-request-path</Comment>
                  %s
                  <Origins><Quantity>1</Quantity><Items><Origin>
                    <Id>%s</Id><DomainName>example.com</DomainName>
                    <CustomOriginConfig><HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                      <OriginProtocolPolicy>http-only</OriginProtocolPolicy></CustomOriginConfig>
                  </Origin></Items></Origins>
                  <DefaultCacheBehavior>
                    <TargetOriginId>%s</TargetOriginId>
                    <ViewerProtocolPolicy>allow-all</ViewerProtocolPolicy>
                  </DefaultCacheBehavior>
                </DistributionConfig>
                """.formatted(originId, additionalMembers, originId, originId);
    }

    /** POSTs a config body and returns the id of the distribution it created. */
    private static String postDistribution(String body) {
        String response = given()
                .contentType(ContentType.XML)
                .body(body)
        .when()
            .post(DISTRIBUTIONS)
        .then()
            .statusCode(201)
            .extract().asString();
        // Distribution.Id is the first Id in the response; the origin ids come later.
        return XmlParser.extractFirst(response, "Id", null);
    }

    private static ValidatableResponse updateDistribution(String id, String body) {
        String etag = given().when().get(API + id + "/config").then()
                .statusCode(200).extract().header("ETag");
        return given().contentType(ContentType.XML).header("If-Match", etag)
                .body(body)
        .when()
            .put(API + id + "/config")
        .then();
    }

    private static String summaryWebAclId(String id) {
        return "//*[local-name()='DistributionSummary']"
                + "[*[local-name()='Id' and text()='" + id + "']]"
                + "/*[local-name()='WebACLId']";
    }

    @Test
    void createDistributionParsesAnExplicitLoggingBlock() {
        // Goes through the request path rather than the service, so the parser is what is
        // under test: emitting Logging on reads while the parser drops it on writes still
        // drifts, because the provider sends a configuration and reads defaults back.
        String id = postDistribution(distributionConfigBody("origin-logging-request", """
                <Logging>
                  <Enabled>true</Enabled>
                  <IncludeCookies>true</IncludeCookies>
                  <Bucket>request-logs.s3.amazonaws.com</Bucket>
                  <Prefix>request/</Prefix>
                </Logging>"""));

        given()
        .when()
            .get(API + id + "/config")
        .then()
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("true")))
            .body(hasXPath(LOGGING_INCLUDE_COOKIES, equalTo("true")))
            .body(hasXPath(LOGGING_BUCKET, equalTo("request-logs.s3.amazonaws.com")))
            .body(hasXPath(LOGGING_PREFIX, equalTo("request/")));
    }

    @Test
    void createDistributionWithoutALoggingBlockKeepsTheDisabledDefaults() {
        String id = postDistribution(distributionConfigBody("origin-logging-request-absent", ""));

        given()
        .when()
            .get(API + id + "/config")
        .then()
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("false")))
            .body(hasXPath(LOGGING_INCLUDE_COOKIES, equalTo("false")))
            .body(hasXPath(LOGGING_BUCKET, equalTo("")))
            .body(hasXPath(LOGGING_PREFIX, equalTo("")));
    }

    @Test
    void updateDistributionParsesAnExplicitLoggingBlock() {
        // Turning logging on for an existing distribution is an UpdateDistribution, which
        // parses the body through the same path and must not drop the block either.
        String id = postDistribution(distributionConfigBody("origin-logging-update", ""));
        updateDistribution(id, distributionConfigBody("origin-logging-update", """
                <Logging>
                  <Enabled>true</Enabled>
                  <IncludeCookies>false</IncludeCookies>
                  <Bucket>update-logs.s3.amazonaws.com</Bucket>
                  <Prefix>update/</Prefix>
                </Logging>"""))
            .statusCode(200)
            .body(hasXPath(LOGGING_ENABLED, equalTo("true")))
            .body(hasXPath(LOGGING_INCLUDE_COOKIES, equalTo("false")))
            .body(hasXPath(LOGGING_BUCKET, equalTo("update-logs.s3.amazonaws.com")))
            .body(hasXPath(LOGGING_PREFIX, equalTo("update/")));
    }

    @Test
    void tenantParameterDefinitionAcceptsNumericXmlBoolean() {
        String originId = "origin-tenant-parameter-" + UUID.randomUUID();
        String id = postDistribution(distributionConfigBody(originId, """
                <ConnectionMode>tenant-only</ConnectionMode>
                <TenantConfig>
                  <ParameterDefinitions><member>
                    <Name>tenantDomain</Name>
                    <Definition><StringSchema><Required>1</Required></StringSchema></Definition>
                  </member></ParameterDefinitions>
                </TenantConfig>"""));

        given()
        .when()
            .get(API + id + "/config")
        .then()
            .statusCode(200)
            .body(hasXPath(
                    "//*[local-name()='TenantConfig']//*[local-name()='Required']",
                    equalTo("true")));
    }

    @Test
    void tenantParameterDefinitionsEnforceTheCloudFrontQuota() {
        String members = "<member><Name>parameter</Name></member>".repeat(6);

        given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody("origin-tenant-parameter-limit-" + UUID.randomUUID(), """
                        <TenantConfig><ParameterDefinitions>%s</ParameterDefinitions></TenantConfig>
                        """.formatted(members)))
        .when()
                .post(DISTRIBUTIONS)
        .then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']", equalTo("InvalidArgument")));
    }

    @Test
    void tenantParameterDefinitionsAcceptTheCloudFrontQuotaOfFive() {
        StringBuilder members = new StringBuilder();
        for (int index = 1; index <= 5; index++) {
            members.append("<member><Name>parameter-").append(index)
                    .append("</Name><Definition><StringSchema><Required>false</Required>")
                    .append("</StringSchema></Definition></member>");
        }
        String originId = "origin-tenant-parameter-five-" + UUID.randomUUID();
        String id = postDistribution(distributionConfigBody(originId,
                "<ConnectionMode>tenant-only</ConnectionMode><TenantConfig><ParameterDefinitions>"
                        + members + "</ParameterDefinitions></TenantConfig>"));
        String response = given()
        .when()
                .get(API + id + "/config")
        .then()
                .statusCode(200)
                .extract().asString();

        XmlParser.XmlElement definitions = XmlParser.extractElementTree(response, "ParameterDefinitions");
        assertEquals(5, definitions.children().size());
    }

    @Test
    void tenantConfigRejectsExcessiveNesting() {
        String nested = "<unknown>".repeat(32) + "</unknown>".repeat(32);

        given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody("origin-tenant-config-depth-" + UUID.randomUUID(),
                        "<TenantConfig><Unknown>" + nested + "</Unknown></TenantConfig>"))
        .when()
                .post(DISTRIBUTIONS)
        .then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']", equalTo("InvalidArgument")));
    }

    @Test
    void webAclIdRoundTripsThroughCreateUpdateAndDistributionReads() {
        String originId = "origin-web-acl-" + UUID.randomUUID();
        String firstAcl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/edge/first";
        String secondAcl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/edge/second";
        String created = given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody(originId,
                        "<WebACLId>" + firstAcl + "</WebACLId>"))
        .when()
            .post(DISTRIBUTIONS)
        .then()
            .statusCode(201)
            .body(hasXPath(WEB_ACL_ID, equalTo(firstAcl)))
            .extract().asString();
        String id = XmlParser.extractFirst(created, "Id", null);
        String summaryAcl = summaryWebAclId(id);

        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo(firstAcl)));
        given().when().get(API + id).then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo(firstAcl)));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath(summaryAcl, equalTo(firstAcl)));

        updateDistribution(id, distributionConfigBody(originId,
                "<WebACLId>" + secondAcl + "</WebACLId>"))
            .statusCode(200)
            .body(hasXPath(WEB_ACL_ID, equalTo(secondAcl)));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath(summaryAcl, equalTo(secondAcl)));

        updateDistribution(id, distributionConfigBody(originId, "<WebACLId></WebACLId>"))
            .statusCode(200)
            .body(hasXPath(WEB_ACL_ID, equalTo("")));
        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo("")));
        given().when().get(API + id).then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo("")));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath(summaryAcl, equalTo("")));
    }

    @Test
    void webAclIdDefaultsToEmptyWhenOmitted() {
        String id = postDistribution(distributionConfigBody(
                "origin-no-web-acl-" + UUID.randomUUID(), ""));
        String summaryAcl = summaryWebAclId(id);

        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo("")));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath(summaryAcl, equalTo("")));
    }

    @Test
    void legacyWebAclIdUpdateRetainsAssociationAndCanonicalValueTakesPrecedence() {
        String originId = "origin-legacy-web-acl-" + UUID.randomUUID();
        String firstAcl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/edge/first";
        String legacyAcl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/edge/legacy";
        String id = postDistribution(distributionConfigBody(originId,
                "<WebACLId>" + firstAcl + "</WebACLId>"));

        updateDistribution(id, distributionConfigBody(originId,
                "<WebAclId>" + legacyAcl + "</WebAclId>"))
            .statusCode(200)
            .body(hasXPath(WEB_ACL_ID, equalTo(legacyAcl)));
        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo(legacyAcl)));

        updateDistribution(id, distributionConfigBody(originId,
                "<WebACLId></WebACLId><WebAclId>" + legacyAcl + "</WebAclId>"))
            .statusCode(200)
            .body(hasXPath(WEB_ACL_ID, equalTo("")));
        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath(WEB_ACL_ID, equalTo("")));
    }

    @Test
    void connectionModeRoundTripsThroughCreateUpdateAndDistributionReads() {
        String originId = "origin-connection-mode-" + UUID.randomUUID();
        String created = given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody(originId, "<ConnectionMode>tenant-only</ConnectionMode>"))
        .when()
            .post(DISTRIBUTIONS)
        .then()
            .statusCode(201)
            .body(hasXPath(CONNECTION_MODE, equalTo("tenant-only")))
            .extract().asString();
        String id = XmlParser.extractFirst(created, "Id", null);

        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='ConnectionMode']", equalTo("tenant-only")));
        given().when().get(API + id).then()
                .statusCode(200)
                .body(hasXPath(CONNECTION_MODE, equalTo("tenant-only")));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath(summaryConnectionMode(id), equalTo("tenant-only")));

        updateDistribution(id, distributionConfigBody(originId, "<ConnectionMode>tenant-only</ConnectionMode>"))
            .statusCode(200)
            .body(hasXPath(CONNECTION_MODE, equalTo("tenant-only")));
    }

    @Test
    void connectionModeIsLeftOutWhenTheRequestOmitsIt() {
        // No published sentence says which mode an omitted ConnectionMode reads back as, so
        // the member is reported only when the caller set it.
        String id = postDistribution(distributionConfigBody(
                "origin-no-connection-mode-" + UUID.randomUUID(), ""));

        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .body(hasXPath("count(//*[local-name()='ConnectionMode'])", equalTo("0")));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath("count(" + summaryConnectionMode(id) + ")", equalTo("0")));
    }

    @Test
    void connectionModeOutsideItsEnumerationIsRefused() {
        String originId = "origin-bad-connection-mode-" + UUID.randomUUID();
        given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody(originId, "<ConnectionMode>shared</ConnectionMode>"))
        .when()
            .post(DISTRIBUTIONS)
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']", equalTo("InvalidArgument")))
            .body(hasXPath("//*[local-name()='Message']",
                    equalTo("The ConnectionMode specified is not valid.")));
        // The refused request created no distribution.
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath("count(//*[local-name()='Origin']/*[local-name()='Id' and text()='"
                        + originId + "'])", equalTo("0")));
    }

    @Test
    void aTenantOnlyDistributionLeavesOutThePriceClassIPv6FlagAndAliasesItHasNoneOf() {
        String id = postDistribution(distributionConfigBody("origin-tenant-only-omissions-" + UUID.randomUUID(),
                "<ConnectionMode>tenant-only</ConnectionMode>"));
        String direct = postDistribution(distributionConfigBody("origin-direct-fields-" + UUID.randomUUID(), ""));

        for (String path : List.of(API + id, API + id + "/config")) {
            given().when().get(path).then()
                    .statusCode(200)
                    .body(hasXPath("count(//*[local-name()='PriceClass'])", equalTo("0")))
                    .body(hasXPath("count(//*[local-name()='IsIPV6Enabled'])", equalTo("0")))
                    .body(hasXPath("count(//*[local-name()='Aliases'])", equalTo("0")));
        }
        given().when().get(API + id).then()
                .body(hasXPath("/*[local-name()='Distribution']/*[local-name()='DomainName']", equalTo("-")));
        given().when().get(API + direct + "/config").then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='PriceClass']", equalTo("PriceClass_All")))
                .body(hasXPath("//*[local-name()='IsIPV6Enabled']", equalTo("true")))
                .body(hasXPath("//*[local-name()='Aliases']/*[local-name()='Quantity']", equalTo("0")));
    }

    @Test
    void aTenantOnlyDistributionRefusesIsIPV6Enabled() {
        String originId = "origin-tenant-only-ipv6-" + UUID.randomUUID();
        given()
                .contentType(ContentType.XML)
                .body(distributionConfigBody(originId,
                        "<IsIPV6Enabled>true</IsIPV6Enabled><ConnectionMode>tenant-only</ConnectionMode>"))
        .when()
            .post(DISTRIBUTIONS)
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']", equalTo("InvalidArgument")))
            .body(hasXPath("//*[local-name()='Message']",
                    equalTo("You can't specify the IsIPV6Enabled field for a multi-tenant distribution.")));
        given().when().get(DISTRIBUTIONS).then()
                .statusCode(200)
                .body(hasXPath("count(//*[local-name()='Origin']/*[local-name()='Id' and text()='"
                        + originId + "'])", equalTo("0")));
    }

    @Test
    void changingTheConnectionModeOnUpdateIsAnIllegalUpdateThatLeavesTheDistributionAsItWas() {
        String originId = "origin-connection-mode-change-" + UUID.randomUUID();
        String id = postDistribution(distributionConfigBody(originId, "<ConnectionMode>tenant-only</ConnectionMode>"));
        String etag = given().when().get(API + id + "/config").then()
                .statusCode(200).extract().header("ETag");

        given().contentType(ContentType.XML).header("If-Match", etag)
                .body(distributionConfigBody(originId, "<ConnectionMode>direct</ConnectionMode>"))
        .when()
            .put(API + id + "/config")
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']", equalTo("IllegalUpdate")))
            .body(hasXPath("//*[local-name()='Message']",
                    equalTo("You can't update the ConnectionMode field for this distribution.")));

        given().when().get(API + id + "/config").then()
                .statusCode(200)
                .header("ETag", etag)
                .body(hasXPath("//*[local-name()='ConnectionMode']", equalTo("tenant-only")));
        given().contentType(ContentType.XML).header("If-Match", etag)
                .body(distributionConfigBody(originId, "<ConnectionMode>tenant-only</ConnectionMode>"))
        .when()
            .put(API + id + "/config")
        .then()
            .statusCode(200)
            .header("ETag", not(equalTo(etag)));
    }

    private static String summaryConnectionMode(String id) {
        return "//*[local-name()='DistributionSummary']"
                + "[*[local-name()='Id' and text()='" + id + "']]"
                + "/*[local-name()='ConnectionMode']";
    }
}

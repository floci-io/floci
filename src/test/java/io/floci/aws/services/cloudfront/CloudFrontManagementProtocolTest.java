package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.XmlParser;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.xml.HasXPath.hasXPath;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/** Verifies CloudFront REST XML payload roots against the AWS service model. */
@QuarkusTest
class CloudFrontManagementProtocolTest {

    private static final String API = "/2020-05-31/";

    private static final String FUNCTION_CODE = "function handler(event) { return event.request; }";

    private static String encodedFunctionCode() {
        return Base64.getEncoder().encodeToString(FUNCTION_CODE.getBytes(StandardCharsets.UTF_8));
    }

    @ParameterizedTest(name = "{0} returns {1}")
    @CsvSource({
            "distribution, DistributionList",
            "cache-policy, CachePolicyList",
            "origin-request-policy, OriginRequestPolicyList",
            "response-headers-policy, ResponseHeadersPolicyList",
            "origin-access-control, OriginAccessControlList",
            "origin-access-identity/cloudfront, CloudFrontOriginAccessIdentityList",
            "function, FunctionList",
            "tagging?Resource=arn%3Aaws%3Acloudfront%3A%3A000000000000%3Adistribution%2Fmissing, Tags",
            "continuous-deployment-policy, ContinuousDeploymentPolicyList",
            "public-key, PublicKeyList",
            "key-group, KeyGroupList",
            "realtime-log-config, RealtimeLogConfigs",
            "field-level-encryption, FieldLevelEncryptionList",
            "field-level-encryption-profile, FieldLevelEncryptionProfileList"
    })
    void listOperationsUseTheirModeledPayloadRoot(String endpoint, String expectedRoot) {
        given()
        .when()
            .get(API + endpoint)
        .then()
            .statusCode(200)
            .body(hasXPath("local-name(/*)", equalTo(expectedRoot)))
            .body(hasXPath("namespace-uri(/*)", equalTo(
                    "http://cloudfront.amazonaws.com/doc/2020-05-31/")));
    }

    @Test
    void functionRunByADistributionCannotBeDeleted() {
        String name = "fn-" + UUID.randomUUID();
        Response function = given().contentType("application/xml").body("""
                <CreateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name>
                  <FunctionConfig><Comment/><Runtime>cloudfront-js-2.0</Runtime></FunctionConfig>
                  <FunctionCode>%s</FunctionCode>
                </CreateFunctionRequest>
                """.formatted(name, encodedFunctionCode())).when().post(API + "function");
        function.then().statusCode(201);
        Response distribution = given().contentType("application/xml").body("""
                <DistributionConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <CallerReference>%s</CallerReference>
                  <Enabled>false</Enabled>
                  <Origins><Quantity>1</Quantity><Items><Origin>
                    <Id>origin</Id><DomainName>example.com</DomainName>
                    <CustomOriginConfig>
                      <HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                      <OriginProtocolPolicy>http-only</OriginProtocolPolicy>
                    </CustomOriginConfig>
                  </Origin></Items></Origins>
                  <DefaultCacheBehavior>
                    <TargetOriginId>origin</TargetOriginId>
                    <ViewerProtocolPolicy>allow-all</ViewerProtocolPolicy>
                    <FunctionAssociations><Quantity>1</Quantity><Items><FunctionAssociation>
                      <FunctionARN>%s</FunctionARN><EventType>viewer-request</EventType>
                    </FunctionAssociation></Items></FunctionAssociations>
                  </DefaultCacheBehavior>
                </DistributionConfig>
                """.formatted(UUID.randomUUID(), XmlParser.extractFirst(function.asString(), "FunctionARN", null)))
                .when().post(API + "distribution");
        distribution.then().statusCode(201);

        given().header("If-Match", function.header("ETag")).when().delete(API + "function/" + name)
                .then().statusCode(409).body(hasXPath("//*[local-name()='Code']/text()", equalTo("FunctionInUse")));
        given().header("If-Match", distribution.header("ETag"))
                .when().delete(API + "distribution/" + XmlParser.extractFirst(distribution.asString(), "Id", null))
                .then().statusCode(204);
        given().header("If-Match", function.header("ETag")).when().delete(API + "function/" + name)
                .then().statusCode(204);
    }

    @Test
    void distributionCreatedWithTagsReturnsThemByArn() {
        String body = """
                <DistributionConfigWithTags xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <DistributionConfig>
                    <CallerReference>%s</CallerReference>
                    <Enabled>false</Enabled>
                    <Origins><Quantity>1</Quantity><Items><Origin>
                      <Id>origin</Id><DomainName>example.com</DomainName>
                      <CustomOriginConfig>
                        <HTTPPort>80</HTTPPort><HTTPSPort>443</HTTPSPort>
                        <OriginProtocolPolicy>http-only</OriginProtocolPolicy>
                      </CustomOriginConfig>
                    </Origin></Items></Origins>
                    <DefaultCacheBehavior>
                      <TargetOriginId>origin</TargetOriginId>
                      <ViewerProtocolPolicy>allow-all</ViewerProtocolPolicy>
                    </DefaultCacheBehavior>
                  </DistributionConfig>
                  <Tags><Items><Tag><Key>env</Key><Value>dev</Value></Tag></Items></Tags>
                </DistributionConfigWithTags>
                """.formatted(UUID.randomUUID());

        Response created = given().contentType("application/xml").body(body)
                .when().post(API + "distribution?WithTags");
        created.then().statusCode(201);
        String xml = created.asString();
        String arn = XmlParser.extractFirst(xml, "ARN", null);
        String id = XmlParser.extractFirst(xml, "Id", null);

        try {
            given().queryParam("Resource", arn)
                    .when().get(API + "tagging")
                    .then().statusCode(200)
                    .body(hasXPath("//*[local-name()='Tag']/*[local-name()='Key']/text()", equalTo("env")))
                    .body(hasXPath("//*[local-name()='Tag']/*[local-name()='Value']/text()", equalTo("dev")));
        } finally {
            given().header("If-Match", created.header("ETag"))
                    .when().delete(API + "distribution/" + id)
                    .then().statusCode(204);
        }
    }

    @ParameterizedTest(name = "{0} omits unmodeled Marker and IsTruncated members")
    @ValueSource(strings = {
            "cache-policy",
            "origin-request-policy",
            "response-headers-policy",
            "function",
            "continuous-deployment-policy",
            "public-key",
            "key-group",
            "field-level-encryption",
            "field-level-encryption-profile"
    })
    void compactListPayloadsUseOnlyTheirModeledPaginationMembers(String endpoint) {
        given()
        .when()
            .get(API + endpoint)
        .then()
            .statusCode(200)
            .body(not(hasXPath("/*/*[local-name()='Marker']")))
            .body(not(hasXPath("/*/*[local-name()='IsTruncated']")));
    }

    @Test
    void realtimeLogListOmitsTheUnmodeledQuantityMember() {
        given()
        .when()
            .get(API + "realtime-log-config")
        .then()
            .statusCode(200)
            .body(not(hasXPath("/*/*[local-name()='Quantity']")))
            .body(hasXPath("/*/*[local-name()='Marker']"))
            .body(hasXPath("/*/*[local-name()='IsTruncated']"));
    }

    @Test
    void realtimeLogConfigFieldsAndEndPointsRoundTripThroughGet() {
        String name = "rtlc-" + UUID.randomUUID();
        given()
            .contentType("application/xml")
            .body("""
                <CreateRealtimeLogConfigRequest xmlns="%s">
                  <Name>%s</Name><SamplingRate>50</SamplingRate>
                  <Fields><Field>timestamp</Field><Field>c-ip</Field><Field>sc-status</Field></Fields>
                  <EndPoints><member><StreamType>Kinesis</StreamType><KinesisStreamConfig>
                    <RoleARN>arn:aws:iam::000000000000:role/r</RoleARN>
                    <StreamARN>arn:aws:kinesis:us-east-1:000000000000:stream/s</StreamARN>
                  </KinesisStreamConfig></member></EndPoints>
                </CreateRealtimeLogConfigRequest>""".formatted(AwsNamespaces.CLOUDFRONT, name))
        .when()
            .post(API + "realtime-log-config")
        .then()
            .statusCode(201);

        given()
            .contentType("application/xml")
            .body("<GetRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"><Name>"
                    + name + "</Name></GetRealtimeLogConfigRequest>")
        .when()
            .post(API + "get-realtime-log-config")
        .then()
            .statusCode(200)
            .body(hasXPath("count(//*[local-name()='Fields']/*)", equalTo("3")))
            .body(hasXPath("//*[local-name()='Fields']/*[local-name()='Field'][2]/text()", equalTo("c-ip")))
            .body(hasXPath("//*[local-name()='EndPoints']/*[local-name()='member']"
                    + "/*[local-name()='KinesisStreamConfig']/*[local-name()='StreamARN']/text()",
                    equalTo("arn:aws:kinesis:us-east-1:000000000000:stream/s")));

        // update addressed by ARN only, then read back through Get
        given()
            .contentType("application/xml")
            .body("""
                <UpdateRealtimeLogConfigRequest xmlns="%s">
                  <ARN>arn:aws:cloudfront::000000000000:realtime-log-config/%s</ARN>
                  <SamplingRate>75</SamplingRate>
                </UpdateRealtimeLogConfigRequest>""".formatted(AwsNamespaces.CLOUDFRONT, name))
        .when()
            .put(API + "realtime-log-config")
        .then()
            .statusCode(200);
        given()
            .contentType("application/xml")
            .body("<GetRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"><Name>"
                    + name + "</Name></GetRealtimeLogConfigRequest>")
        .when()
            .post(API + "get-realtime-log-config")
        .then()
            .body(hasXPath("//*[local-name()='SamplingRate']/text()", equalTo("75")))
            // omitted Fields and EndPoints keep their saved values
            .body(hasXPath("count(//*[local-name()='Fields']/*)", equalTo("3")))
            .body(hasXPath("//*[local-name()='EndPoints']/*[local-name()='member']"
                    + "/*[local-name()='KinesisStreamConfig']/*[local-name()='StreamARN']/text()",
                    equalTo("arn:aws:kinesis:us-east-1:000000000000:stream/s")));
    }

    private static String rtlcCreate(String name) {
        return """
            <CreateRealtimeLogConfigRequest xmlns="%s">
              <Name>%s</Name><SamplingRate>50</SamplingRate>
              <Fields><Field>timestamp</Field></Fields>
              <EndPoints><member><StreamType>Kinesis</StreamType><KinesisStreamConfig>
                <RoleARN>arn:aws:iam::000000000000:role/r</RoleARN>
                <StreamARN>arn:aws:kinesis:us-east-1:000000000000:stream/s</StreamARN>
              </KinesisStreamConfig></member></EndPoints>
            </CreateRealtimeLogConfigRequest>""".formatted(AwsNamespaces.CLOUDFRONT, name);
    }

    private static String rtlcGet(String name) {
        return "<GetRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"><Name>"
                + name + "</Name></GetRealtimeLogConfigRequest>";
    }

    @Test
    void realtimeLogConfigDuplicateNameIsRejectedAndOriginalKept() {
        String name = "rtlc-" + UUID.randomUUID();
        given().contentType("application/xml").body(rtlcCreate(name))
            .when().post(API + "realtime-log-config").then().statusCode(201);
        given().contentType("application/xml").body(rtlcCreate(name).replace(">50<", ">100<"))
            .when().post(API + "realtime-log-config").then()
            .statusCode(409)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("RealtimeLogConfigAlreadyExists")))
            .body(hasXPath("//*[local-name()='Message']/text()",
                    equalTo("A real-time log configuration with this name already exists.")));
        given().contentType("application/xml").body(rtlcGet(name))
            .when().post(API + "get-realtime-log-config").then()
            .body(hasXPath("//*[local-name()='SamplingRate']/text()", equalTo("50")));
    }

    @Test
    void realtimeLogConfigCreateRefusesEmptyOrMissingName() {
        String ns = " xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"";
        String arn = "<ARN>arn:aws:cloudfront::000000000000:realtime-log-config/x</ARN>";
        for (String inner : new String[] {"<Name></Name>", "<Name></Name>" + arn, arn, ""}) {
            given().contentType("application/xml")
                .body("<CreateRealtimeLogConfigRequest" + ns + ">" + inner + "</CreateRealtimeLogConfigRequest>")
                .when().post(API + "realtime-log-config").then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")))
                .body(hasXPath("//*[local-name()='Message']/text()", equalTo(
                        "An argument is invalid: a real-time log configuration is identified by its Name, so the Name must not be empty")));
        }
    }

    @Test
    void realtimeLogConfigUpdateWithoutSamplingRateKeepsSavedRate() {
        String name = "rtlc-" + UUID.randomUUID();
        given().contentType("application/xml").body(rtlcCreate(name))
            .when().post(API + "realtime-log-config").then().statusCode(201);
        given().contentType("application/xml")
            .body("<UpdateRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"><Name>"
                    + name + "</Name></UpdateRealtimeLogConfigRequest>")
            .when().put(API + "realtime-log-config").then().statusCode(200);
        given().contentType("application/xml").body(rtlcGet(name))
            .when().post(API + "get-realtime-log-config").then()
            .body(hasXPath("//*[local-name()='SamplingRate']/text()", equalTo("50")));
    }

    @Test
    void realtimeLogConfigUpdateByForeignArnWithSameNameChangesNothing() {
        String name = "rtlc-" + UUID.randomUUID();
        given().contentType("application/xml").body(rtlcCreate(name))
            .when().post(API + "realtime-log-config").then().statusCode(201);
        given().contentType("application/xml")
            .body("<UpdateRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT
                    + "\"><ARN>arn:aws:cloudfront::999999999999:realtime-log-config/" + name
                    + "</ARN><SamplingRate>7</SamplingRate></UpdateRealtimeLogConfigRequest>")
            .when().put(API + "realtime-log-config").then()
            .statusCode(404)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("NoSuchRealtimeLogConfig")));
        given().contentType("application/xml")
            .body("<GetRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT
                    + "\"><ARN>arn:aws:cloudfront::999999999999:realtime-log-config/" + name
                    + "</ARN></GetRealtimeLogConfigRequest>")
            .when().post(API + "get-realtime-log-config").then().statusCode(404);
        given().contentType("application/xml").body(rtlcGet(name))
            .when().post(API + "get-realtime-log-config").then()
            .body(hasXPath("//*[local-name()='SamplingRate']/text()", equalTo("50")));
    }

    @Test
    void realtimeLogConfigNameAndArnNamingDifferentConfigsChangesNothing() {
        String a = "rtlc-" + UUID.randomUUID();
        String b = "rtlc-" + UUID.randomUUID();
        for (String n : new String[] {a, b}) {
            given().contentType("application/xml").body(rtlcCreate(n))
                .when().post(API + "realtime-log-config").then().statusCode(201);
        }
        String arnB = "arn:aws:cloudfront::000000000000:realtime-log-config/" + b;
        String arnA = "arn:aws:cloudfront::000000000000:realtime-log-config/" + a;
        String ns = " xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"";

        given().contentType("application/xml")
            .body("<UpdateRealtimeLogConfigRequest" + ns + "><Name>" + a + "</Name><ARN>" + arnB
                    + "</ARN><SamplingRate>7</SamplingRate></UpdateRealtimeLogConfigRequest>")
            .when().put(API + "realtime-log-config").then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")))
            .body(hasXPath("//*[local-name()='Message']/text()", equalTo("Invalid parameter received. Name/ARN")));
        given().contentType("application/xml")
            .body("<DeleteRealtimeLogConfigRequest" + ns + "><Name>" + a + "</Name><ARN>" + arnB
                    + "</ARN></DeleteRealtimeLogConfigRequest>")
            .when().post(API + "delete-realtime-log-config").then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Message']/text()",
                    equalTo("The parameter Name/ARN must refer to the same realtime log config.")));
        for (String n : new String[] {a, b}) {
            given().contentType("application/xml").body(rtlcGet(n))
                .when().post(API + "get-realtime-log-config").then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='SamplingRate']/text()", equalTo("50")));
        }

        given().contentType("application/xml")
            .body("<UpdateRealtimeLogConfigRequest" + ns + "><Name>" + a + "</Name><ARN>" + arnA
                    + "</ARN><SamplingRate>7</SamplingRate></UpdateRealtimeLogConfigRequest>")
            .when().put(API + "realtime-log-config").then().statusCode(200);
        given().contentType("application/xml")
            .body("<DeleteRealtimeLogConfigRequest" + ns + "><Name>" + a + "</Name><ARN>" + arnA
                    + "</ARN></DeleteRealtimeLogConfigRequest>")
            .when().post(API + "delete-realtime-log-config").then().statusCode(204);
    }

    @Test
    void realtimeLogConfigEndpointsKeepMembersAligned() {
        String name = "rtlc-" + UUID.randomUUID();
        given().contentType("application/xml")
            .body("""
                <CreateRealtimeLogConfigRequest xmlns="%s">
                  <Name>%s</Name><SamplingRate>50</SamplingRate>
                  <Fields><Field>timestamp</Field></Fields>
                  <EndPoints>
                    <member><StreamType>Kinesis</StreamType><KinesisStreamConfig>
                      <RoleARN>arn:aws:iam::000000000000:role/first</RoleARN>
                      <StreamARN>arn:aws:kinesis:us-east-1:000000000000:stream/first</StreamARN>
                    </KinesisStreamConfig></member>
                    <member><StreamType>Kinesis</StreamType><KinesisStreamConfig>
                      <RoleARN>arn:aws:iam::000000000000:role/r</RoleARN>
                      <StreamARN>arn:aws:kinesis:us-east-1:000000000000:stream/s</StreamARN>
                    </KinesisStreamConfig></member>
                  </EndPoints>
                </CreateRealtimeLogConfigRequest>""".formatted(AwsNamespaces.CLOUDFRONT, name))
            .when().post(API + "realtime-log-config").then().statusCode(201);
        given().contentType("application/xml").body(rtlcGet(name))
            .when().post(API + "get-realtime-log-config").then()
            .body(hasXPath("//*[local-name()='EndPoints']/*[local-name()='member'][1]"
                    + "/*[local-name()='KinesisStreamConfig']/*[local-name()='RoleARN']/text()",
                    equalTo("arn:aws:iam::000000000000:role/first")))
            .body(hasXPath("//*[local-name()='EndPoints']/*[local-name()='member'][2]"
                    + "/*[local-name()='KinesisStreamConfig']/*[local-name()='RoleARN']/text()",
                    equalTo("arn:aws:iam::000000000000:role/r")));
    }

    @Test
    void realtimeLogConfigRejectsInvalidSamplingRateAndEndpoints() {
        String ep = "<EndPoints><member>%s</member></EndPoints>";
        String kin = "<StreamType>Kinesis</StreamType><KinesisStreamConfig><RoleARN>r</RoleARN>"
                + "<StreamARN>s</StreamARN></KinesisStreamConfig>";
        String[][] cases = {
            {"<SamplingRate>abc</SamplingRate>" + ep.formatted(kin),
                "The parameter SamplingRate must be an integer greater than 0 and less than or equal to 100."},
            {"<SamplingRate>0</SamplingRate>" + ep.formatted(kin),
                "The parameter SamplingRate must be an integer greater than 0 and less than or equal to 100."},
            {"<SamplingRate>101</SamplingRate>" + ep.formatted(kin),
                "The parameter SamplingRate must be an integer greater than 0 and less than or equal to 100."},
            {ep.formatted("<StreamType>Other</StreamType>"),
                "An argument is invalid: the only valid EndPoint StreamType is Kinesis but the request "
                        + "submits Other"},
            {ep.formatted("<StreamType>Kinesis</StreamType>"),
                "An argument is invalid: an EndPoint of StreamType Kinesis names the Kinesis data stream to "
                        + "send to, but the request submits one with no KinesisStreamConfig"},
            {ep.formatted("<StreamType>Kinesis</StreamType><KinesisStreamConfig/>"),
                "An argument is invalid: a KinesisStreamConfig needs both RoleARN and StreamARN, but the "
                        + "request submits one with no RoleARN"},
            {ep.formatted("<StreamType>Kinesis</StreamType><KinesisStreamConfig><RoleARN>r</RoleARN>"
                    + "</KinesisStreamConfig>"),
                "An argument is invalid: a KinesisStreamConfig needs both RoleARN and StreamARN, but the "
                        + "request submits one with no StreamARN"},
        };
        for (String[] c : cases) {
            given().contentType("application/xml")
                .body("<CreateRealtimeLogConfigRequest xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"><Name>rtlc-"
                        + UUID.randomUUID() + "</Name><Fields><Field>timestamp</Field></Fields>" + c[0]
                        + "</CreateRealtimeLogConfigRequest>")
                .when().post(API + "realtime-log-config").then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")))
                .body(hasXPath("//*[local-name()='Message']/text()", equalTo(c[1])));
        }
    }

    @Test
    void realtimeLogConfigMissingIdentifierAndMissingConfigMessages() {
        String ns = " xmlns=\"" + AwsNamespaces.CLOUDFRONT + "\"";
        String[][] calls = {
            {"post", "get-realtime-log-config", "<GetRealtimeLogConfigRequest" + ns + "/>",
                "The parameter Name/ARN must be provided."},
            {"post", "delete-realtime-log-config", "<DeleteRealtimeLogConfigRequest" + ns + "/>",
                "The parameter Name/ARN must be provided."},
            {"put", "realtime-log-config", "<UpdateRealtimeLogConfigRequest" + ns + "/>",
                "Invalid parameter received. Name/ARN"},
        };
        for (String[] c : calls) {
            RequestSpecification req = given().contentType("application/xml").body(c[2]);
            (c[0].equals("put") ? req.when().put(API + c[1]) : req.when().post(API + c[1])).then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")))
                .body(hasXPath("//*[local-name()='Message']/text()", equalTo(c[3])));
        }
        given().contentType("application/xml").body(rtlcGet("nope-" + UUID.randomUUID()))
            .when().post(API + "get-realtime-log-config").then()
            .statusCode(404)
            .body(hasXPath("//*[local-name()='Message']/text()",
                    equalTo("The specified real-time log configuration does not exist.")));
    }

    @Test
    void responseHeadersPolicyListRejectsNonModeledTypeCasing() {
        given()
            .queryParam("Type", "MANAGED")
        .when()
            .get(API + "response-headers-policy")
        .then()
            .statusCode(400)
            .body(hasXPath(
                    "//*[local-name()='Code']/text()",
                    equalTo("InvalidArgument")));
    }

    @Test
    void responseHeadersPolicyListRejectsUnknownMarker() {
        given()
            .queryParam("Marker", "missing-marker")
        .when()
            .get(API + "response-headers-policy")
        .then()
            .statusCode(400)
            .body(hasXPath(
                    "//*[local-name()='Code']/text()",
                    equalTo("InvalidArgument")));
    }

    @Test
    void createFunctionRejectsAnUnknownRuntime() {
        String name = "runtime-test-" + UUID.randomUUID();
        String createBody = """
                <CreateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name>
                  <FunctionConfig>
                    <Comment>routing function</Comment>
                    <Runtime>python3</Runtime>
                  </FunctionConfig>
                  <FunctionCode>%s</FunctionCode>
                </CreateFunctionRequest>
                """.formatted(name, encodedFunctionCode());

        given()
            .contentType("application/xml")
            .body(createBody)
        .when()
            .post(API + "function")
        .then()
            .statusCode(400)
            .body(hasXPath(
                    "//*[local-name()='Code']/text()",
                    equalTo("InvalidArgument")));

        given()
        .when()
            .get(API + "function/" + name + "/describe")
        .then()
            .statusCode(404);
    }

    @Test
    void describeAndPublishFunctionPreserveBothStages() {
        String name = "describe-test-" + UUID.randomUUID();
        String createBody = """
                <CreateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name>
                  <FunctionConfig>
                    <Comment>routing function</Comment>
                    <Runtime>cloudfront-js-2.0</Runtime>
                  </FunctionConfig>
                  <FunctionCode>%s</FunctionCode>
                </CreateFunctionRequest>
                """.formatted(name, encodedFunctionCode());

        String developmentEtag = given()
            .contentType("application/xml")
            .body(createBody)
        .when()
            .post(API + "function")
        .then()
            .statusCode(201)
            .extract().header("ETag");

        given()
            .queryParam("Stage", "DEVELOPMENT")
        .when()
            .get(API + "function/" + name + "/describe")
        .then()
            .statusCode(200)
            .header("ETag", equalTo(developmentEtag))
            .body(hasXPath("//*[local-name()='Stage']/text()", equalTo("DEVELOPMENT")));

        given()
            .header("If-Match", developmentEtag)
        .when()
            .post(API + "function/" + name + "/publish")
        .then()
            .statusCode(200)
            .body(hasXPath("//*[local-name()='Stage']/text()", equalTo("LIVE")));

        given()
            .queryParam("Stage", "DEVELOPMENT")
        .when()
            .get(API + "function/" + name + "/describe")
        .then()
            .statusCode(200)
            .header("ETag", equalTo(developmentEtag));

        given()
            .queryParam("Stage", "LIVE")
        .when()
            .get(API + "function/" + name + "/describe")
        .then()
            .statusCode(200)
            .body(hasXPath("//*[local-name()='Stage']/text()", equalTo("LIVE")));

        given()
            .queryParam("Stage", "TESTING")
        .when()
            .get(API + "function/" + name + "/describe")
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")));

        given()
            .queryParam("Stage", "DEVELOPMENT")
        .when()
            .get(API + "function/" + name)
        .then()
            .statusCode(200)
            .contentType("application/octet-stream")
            .header("ETag", equalTo(developmentEtag))
            .body(equalTo(FUNCTION_CODE));

        given()
            .header("If-Match", developmentEtag)
        .when()
            .delete(API + "function/" + name)
        .then()
            .statusCode(204);
    }

    @Test
    void updateFunctionReturnsTheHeaderNameModeledByAwsSdks() {
        String name = "update-header-" + UUID.randomUUID();
        String createBody = """
                <CreateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name>
                  <FunctionConfig><Comment>first</Comment><Runtime>cloudfront-js-2.0</Runtime></FunctionConfig>
                  <FunctionCode>YWJj</FunctionCode>
                </CreateFunctionRequest>
                """.formatted(name);
        String updateBody = """
                <UpdateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <FunctionConfig><Comment>second</Comment><Runtime>cloudfront-js-2.0</Runtime></FunctionConfig>
                  <FunctionCode>ZGVm</FunctionCode>
                </UpdateFunctionRequest>
                """;

        String createdEtag = given().contentType("application/xml").body(createBody)
                .when().post(API + "function")
                .then().statusCode(201).extract().header("ETag");

        String updatedEtag = given().contentType("application/xml")
                .header("If-Match", createdEtag).body(updateBody)
                .when().put(API + "function/" + name)
                .then().statusCode(200).header("ETtag", notNullValue())
                .extract().header("ETtag");

        given().queryParam("Stage", "DEVELOPMENT")
                .when().get(API + "function/" + name + "/describe")
                .then().statusCode(200).header("ETag", equalTo(updatedEtag));

        given().header("If-Match", updatedEtag)
                .when().delete(API + "function/" + name)
                .then().statusCode(204);
    }

    @Test
    void getFunctionReturnsTheDecodedFunctionCodeAfterAnUpdate() {
        String name = "get-code-" + UUID.randomUUID();
        byte[] updatedCode = "function handler(event) { return event.response; }"
                .getBytes(StandardCharsets.UTF_8);
        String createBody = """
                <CreateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name>
                  <FunctionConfig>
                    <Comment>routing function</Comment>
                    <Runtime>cloudfront-js-2.0</Runtime>
                  </FunctionConfig>
                  <FunctionCode>%s</FunctionCode>
                </CreateFunctionRequest>
                """.formatted(name, encodedFunctionCode());

        String etag = given()
            .contentType("application/xml")
            .body(createBody)
        .when()
            .post(API + "function")
        .then()
            .statusCode(201)
            .extract().header("ETag");

        byte[] createdCode = given()
            .queryParam("Stage", "DEVELOPMENT")
        .when()
            .get(API + "function/" + name)
        .then()
            .statusCode(200)
            .contentType("application/octet-stream")
            .header("ETag", equalTo(etag))
            .extract().asByteArray();

        assertArrayEquals(FUNCTION_CODE.getBytes(StandardCharsets.UTF_8), createdCode);

        String updateBody = """
                <UpdateFunctionRequest xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <FunctionConfig>
                    <Comment>routing function</Comment>
                    <Runtime>cloudfront-js-2.0</Runtime>
                  </FunctionConfig>
                  <FunctionCode>%s</FunctionCode>
                </UpdateFunctionRequest>
                """.formatted(Base64.getEncoder().encodeToString(updatedCode));

        String updatedEtag = given()
            .contentType("application/xml")
            .header("If-Match", etag)
            .body(updateBody)
        .when()
            .put(API + "function/" + name)
        .then()
            .statusCode(200)
            .extract().header("ETtag");

        byte[] served = given()
            .queryParam("Stage", "DEVELOPMENT")
        .when()
            .get(API + "function/" + name)
        .then()
            .statusCode(200)
            .contentType("application/octet-stream")
            .header("ETag", equalTo(updatedEtag))
            .extract().asByteArray();

        assertArrayEquals(updatedCode, served);

        given()
            .header("If-Match", updatedEtag)
        .when()
            .delete(API + "function/" + name)
        .then()
            .statusCode(204);
    }

    @Test
    void createOriginAccessControlDoesNotDefaultRequiredConfiguration() {
        String body = """
                <OriginAccessControlConfig
                    xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>missing-required-fields</Name>
                </OriginAccessControlConfig>
                """;

        given()
            .contentType("application/xml")
            .body(body)
        .when()
            .post(API + "origin-access-control")
        .then()
            .statusCode(400)
            .body(hasXPath(
                    "//*[local-name()='Code']/text()",
                    equalTo("MalformedXML")))
            .body(hasXPath(
                    "//*[local-name()='Message']/text()",
                    equalTo("3 validation errors detected: Value null at"
                            + " 'originAccessControlConfig.originAccessControlOriginType' failed to satisfy"
                            + " constraint: Member must not be null; Value null at"
                            + " 'originAccessControlConfig.signingProtocol' failed to satisfy constraint: Member"
                            + " must not be null; Value null at 'originAccessControlConfig.signingBehavior' failed"
                            + " to satisfy constraint: Member must not be null")));
    }

    @Test
    void policyCreationRejectsMissingConfigurationRoot() {
        given()
            .contentType("application/xml")
            .body("<UnexpectedConfig><Name>missing-cache-root</Name></UnexpectedConfig>")
        .when()
            .post(API + "cache-policy")
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")));

        given()
            .contentType("application/xml")
            .body("<UnexpectedConfig><Name>missing-origin-root</Name></UnexpectedConfig>")
        .when()
            .post(API + "origin-request-policy")
        .then()
            .statusCode(400)
            .body(hasXPath("//*[local-name()='Code']/text()", equalTo("InvalidArgument")));
    }

    @ParameterizedTest(name = "{0} name is the root Name, not an item Name")
    @CsvSource({"cache-policy, CachePolicy", "origin-request-policy, OriginRequestPolicy"})
    void policyNameIgnoresItemNamesThatPrecedeIt(String endpoint, String type) {
        String name = "name-order-" + UUID.randomUUID();
        String items = """
                <Quantity>1</Quantity><Items><Name>Session-ID</Name></Items>""";
        String params = """
                <HeadersConfig><HeaderBehavior>whitelist</HeaderBehavior>
                  <Headers><Quantity>1</Quantity><Items><Name>X-Hdr</Name></Items></Headers></HeadersConfig>
                <CookiesConfig><CookieBehavior>whitelist</CookieBehavior>
                  <Cookies>%s</Cookies></CookiesConfig>
                <QueryStringsConfig><QueryStringBehavior>whitelist</QueryStringBehavior>
                  <QueryStrings>%s</QueryStrings></QueryStringsConfig>
                """.formatted(items, items);
        String config = endpoint.equals("cache-policy")
                ? "<ParametersInCacheKeyAndForwardedToOrigin>"
                  + "<EnableAcceptEncodingGzip>false</EnableAcceptEncodingGzip>" + params
                  + "</ParametersInCacheKeyAndForwardedToOrigin><MinTTL>0</MinTTL>"
                : params;
        String body = "<" + type + "Config xmlns=\"http://cloudfront.amazonaws.com/doc/2020-05-31/\">"
                + config + "<Comment>real-comment</Comment><Name>" + name + "</Name></" + type + "Config>";
        Response created = given().contentType("application/xml").body(body)
                .when().post(API + endpoint);
        created.then().statusCode(201);
        String id = XmlParser.extractFirst(created.asString(), "Id", null);
        String etag = created.header("ETag");
        try {
            given().when().get(API + endpoint + "/" + id + "/config").then().statusCode(200)
                    .body(hasXPath("/*/*[local-name()='Name']/text()", equalTo(name)))
                    .body(hasXPath("/*/*[local-name()='Comment']/text()", equalTo("real-comment")));
            given().when().get(API + endpoint).then().statusCode(200)
                    .body(hasXPath("//*[local-name()='" + type + "Summary']/*[local-name()='" + type
                            + "']/*[local-name()='" + type + "Config']/*[local-name()='Name' and text()='"
                            + name + "']"));
        } finally {
            given().header("If-Match", etag).when().delete(API + endpoint + "/" + id)
                    .then().statusCode(204);
        }
    }

    @ParameterizedTest(name = "{0} keeps the Comment's surrounding whitespace")
    @ValueSource(strings = {"cache-policy", "origin-request-policy", "response-headers-policy"})
    void policyCommentRoundTripsWithSurroundingWhitespace(String endpoint) {
        String name = "padded-" + UUID.randomUUID();
        String comment = "\n  padded comment  \n";
        String body = switch (endpoint) {
            case "cache-policy" -> cachePolicyBody(name, comment, "3600", "session");
            case "origin-request-policy" -> originRequestPolicyBody(name, comment, "X-Hdr");
            default -> "<ResponseHeadersPolicyConfig xmlns=\"http://cloudfront.amazonaws.com/doc/2020-05-31/\">"
                    + "<Name>" + name + "</Name><Comment>" + comment + "</Comment></ResponseHeadersPolicyConfig>";
        };
        Response created = given().contentType("application/xml").body(body)
                .when().post(API + endpoint);
        created.then().statusCode(201);
        String id = XmlParser.extractFirst(created.asString(), "Id", null);
        try {
            given().when().get(API + endpoint + "/" + id + "/config").then().statusCode(200)
                    .body(hasXPath("/*/*[local-name()='Comment']/text()", equalTo(comment)));
        } finally {
            given().header("If-Match", created.header("ETag")).when().delete(API + endpoint + "/" + id)
                    .then().statusCode(204);
        }
    }

    @ParameterizedTest(name = "{0} keeps the Name's surrounding whitespace")
    @ValueSource(strings = {"cache-policy", "origin-request-policy"})
    void policyNameRoundTripsWithSurroundingWhitespace(String endpoint) {
        String name = "  padded-" + UUID.randomUUID() + "  ";
        String body = endpoint.equals("cache-policy")
                ? cachePolicyBody(name, "c", "3600", "session")
                : originRequestPolicyBody(name, "c", "X-Hdr");
        Response created = given().contentType("application/xml").body(body)
                .when().post(API + endpoint);
        created.then().statusCode(201);
        String id = XmlParser.extractFirst(created.asString(), "Id", null);
        try {
            given().when().get(API + endpoint + "/" + id + "/config").then().statusCode(200)
                    .body(hasXPath("/*/*[local-name()='Name']/text()", equalTo(name)));
        } finally {
            given().header("If-Match", created.header("ETag")).when().delete(API + endpoint + "/" + id)
                    .then().statusCode(204);
        }
    }

    @Test
    void responseHeadersPolicyRejectsNameWithSurroundingWhitespace() {
        // Name pattern [A-Za-z0-9_-]{1,128} has no spaces; trimming would wrongly accept it.
        given().contentType("application/xml")
                .body("<ResponseHeadersPolicyConfig xmlns=\"http://cloudfront.amazonaws.com/doc/2020-05-31/\">"
                        + "<Name>  padded-" + UUID.randomUUID() + "  </Name></ResponseHeadersPolicyConfig>")
                .when().post(API + "response-headers-policy")
                .then().statusCode(400);
    }

    @Test
    void cachePolicyReadFillsAwsTtlDefaults() {
        String name = "default-ttl-cache-policy-" + UUID.randomUUID();
        String id = null;
        String etag = null;
        try {
            Response created = given()
                    .contentType("application/xml")
                    .body("""
                            <CachePolicyConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                              <Name>%s</Name>
                              <MinTTL>10</MinTTL>
                              <ParametersInCacheKeyAndForwardedToOrigin>
                                <EnableAcceptEncodingGzip>false</EnableAcceptEncodingGzip>
                                <EnableAcceptEncodingBrotli>false</EnableAcceptEncodingBrotli>
                                <HeadersConfig><HeaderBehavior>none</HeaderBehavior></HeadersConfig>
                                <CookiesConfig><CookieBehavior>none</CookieBehavior></CookiesConfig>
                                <QueryStringsConfig>
                                  <QueryStringBehavior>none</QueryStringBehavior>
                                </QueryStringsConfig>
                              </ParametersInCacheKeyAndForwardedToOrigin>
                            </CachePolicyConfig>
                            """.formatted(name))
                    .when()
                    .post(API + "cache-policy");
            created.then()
                    .statusCode(201)
                    .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("86400")))
                    .body(hasXPath("//*[local-name()='MaxTTL']/text()", equalTo("31536000")));
            id = XmlParser.extractFirst(created.asString(), "Id", null);
            etag = created.header("ETag");

            given()
                    .when()
                    .get(API + "cache-policy/" + id + "/config")
                    .then()
                    .statusCode(200)
                    .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("86400")))
                    .body(hasXPath("//*[local-name()='MaxTTL']/text()", equalTo("31536000")));
        } finally {
            if (id != null && etag != null) {
                given().header("If-Match", etag)
                        .when().delete(API + "cache-policy/" + id)
                        .then().statusCode(204);
            }
        }
    }

    @Test
    void cachePolicyPreservesItsCompleteConfigAcrossManagementOperations() {
        String name = "complete-cache-policy-" + UUID.randomUUID();
        String id = null;
        String etag = null;
        try {
            Response created = given()
                    .contentType("application/xml")
                    .body(cachePolicyBody(name, "created", "3600", "session"))
                    .when()
                    .post(API + "cache-policy");
            created.then()
                    .statusCode(201)
                    .body(hasXPath("//*[local-name()='MinTTL']/text()", equalTo("10")))
                    .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("3600")))
                    .body(hasXPath("//*[local-name()='MaxTTL']/text()", equalTo("86400")))
                    .body(hasXPath("//*[local-name()='EnableAcceptEncodingGzip']/text()", equalTo("true")))
                    .body(hasXPath("//*[local-name()='EnableAcceptEncodingBrotli']/text()", equalTo("true")))
                    .body(hasXPath("//*[local-name()='Cookies']/*[local-name()='Quantity']/text()",
                            equalTo("2")))
                    .body(hasXPath("//*[local-name()='Cookies']//*[local-name()='Name' and text()='session']"));
            id = XmlParser.extractFirst(created.asString(), "Id", null);
            etag = created.header("ETag");

            given()
                    .when()
                    .get(API + "cache-policy/" + id + "/config")
                    .then()
                    .statusCode(200)
                    .header("ETag", equalTo(etag))
                    .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("3600")))
                    .body(hasXPath(
                            "//*[local-name()='Headers']//*[local-name()='Name' and text()='Accept-Language']"))
                    .body(hasXPath(
                            "//*[local-name()='QueryStrings']//*[local-name()='Name' and text()='page']"));

            given()
                    .when()
                    .get(API + "cache-policy")
                    .then()
                    .statusCode(200)
                    .body(hasXPath("//*[local-name()='CachePolicy'][*[local-name()='Id' and text()='" + id
                            + "']]//*[local-name()='DefaultTTL']/text()", equalTo("3600")));

            Response updated = given()
                    .contentType("application/xml")
                    .header("If-Match", etag)
                    .body(cachePolicyBody(name, "updated", "7200", "updated-session"))
                    .when()
                    .put(API + "cache-policy/" + id);
            updated.then()
                    .statusCode(200)
                    .header("ETag", not(equalTo(etag)))
                    .body(hasXPath("//*[local-name()='Comment']/text()", equalTo("updated")))
                    .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("7200")))
                    .body(hasXPath(
                            "//*[local-name()='Cookies']//*[local-name()='Name' and text()='updated-session']"));
            etag = updated.header("ETag");
        } finally {
            if (id != null && etag != null) {
                given().header("If-Match", etag)
                        .when().delete(API + "cache-policy/" + id)
                        .then().statusCode(204);
            }
        }
    }

    @Test
    void originRequestPolicyPreservesItsCompleteConfigAcrossManagementOperations() {
        String name = "complete-origin-policy-" + UUID.randomUUID();
        String id = null;
        String etag = null;
        try {
            Response created = given()
                    .contentType("application/xml")
                    .body(originRequestPolicyBody(name, "created", "Origin"))
                    .when()
                    .post(API + "origin-request-policy");
            created.then()
                    .statusCode(201)
                    .body(hasXPath("//*[local-name()='HeaderBehavior']/text()", equalTo("whitelist")))
                    .body(hasXPath("//*[local-name()='Headers']//*[local-name()='Name' and text()='Origin']"))
                    .body(hasXPath("//*[local-name()='Cookies']//*[local-name()='Name' and text()='session']"))
                    .body(hasXPath(
                            "//*[local-name()='QueryStrings']//*[local-name()='Name' and text()='page']"));
            id = XmlParser.extractFirst(created.asString(), "Id", null);
            etag = created.header("ETag");

            given()
                    .when()
                    .get(API + "origin-request-policy/" + id + "/config")
                    .then()
                    .statusCode(200)
                    .header("ETag", equalTo(etag))
                    .body(hasXPath("//*[local-name()='HeaderBehavior']/text()", equalTo("whitelist")))
                    .body(hasXPath("//*[local-name()='Headers']/*[local-name()='Quantity']/text()",
                            equalTo("1")));

            given()
                    .when()
                    .get(API + "origin-request-policy")
                    .then()
                    .statusCode(200)
                    .body(hasXPath("//*[local-name()='OriginRequestPolicy'][*[local-name()='Id' and text()='" + id
                            + "']]//*[local-name()='QueryStringBehavior']/text()", equalTo("whitelist")));

            Response updated = given()
                    .contentType("application/xml")
                    .header("If-Match", etag)
                    .body(originRequestPolicyBody(name, "updated", "CloudFront-Viewer-Country"))
                    .when()
                    .put(API + "origin-request-policy/" + id);
            updated.then()
                    .statusCode(200)
                    .header("ETag", not(equalTo(etag)))
                    .body(hasXPath("//*[local-name()='Comment']/text()", equalTo("updated")))
                    .body(hasXPath(
                            "//*[local-name()='Headers']//*[local-name()='Name'"
                                    + " and text()='CloudFront-Viewer-Country']"));
            etag = updated.header("ETag");
        } finally {
            if (id != null && etag != null) {
                given().header("If-Match", etag)
                        .when().delete(API + "origin-request-policy/" + id)
                        .then().statusCode(204);
            }
        }
    }

    @Test
    void managedOriginRequestPoliciesAreReadableListableAndImmutable() {
        String exceptHost = "b689b0a8-53d0-40ab-baf2-68738e2966ac";
        given()
            .when()
                .get(API + "origin-request-policy/" + exceptHost)
            .then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='Name']/text()",
                        equalTo("Managed-AllViewerExceptHostHeader")))
                .body(hasXPath("//*[local-name()='HeaderBehavior']/text()", equalTo("allExcept")))
                .body(hasXPath("//*[local-name()='Headers']//*[local-name()='Name']/text()",
                        equalTo("Host")))
                .body(hasXPath("//*[local-name()='CookieBehavior']/text()", equalTo("all")))
                .body(hasXPath("//*[local-name()='QueryStringBehavior']/text()", equalTo("all")));

        given()
                .queryParam("Type", "managed")
            .when()
                .get(API + "origin-request-policy")
            .then()
                .statusCode(200)
                .body(hasXPath("/*/*[local-name()='Quantity']/text()", equalTo("8")))
                .body(hasXPath("//*[local-name()='OriginRequestPolicySummary']"
                        + "[.//*[local-name()='Id' and text()='" + exceptHost + "']]"
                        + "/*[local-name()='Type']/text()", equalTo("managed")));

        given()
                .header("If-Match", "E23ZP02F085DFQ")
            .when()
                .delete(API + "origin-request-policy/" + exceptHost)
            .then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("IllegalDelete")));
    }

    @Test
    void managedCachePolicyIsReadableAsPolicyAndConfig() {
        String optimized = "658327ea-f89d-4fab-a63d-7e88639e58f6";
        given()
            .when()
                .get(API + "cache-policy/" + optimized)
            .then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='Name']/text()", equalTo("Managed-CachingOptimized")))
                .body(hasXPath("//*[local-name()='MinTTL']/text()", equalTo("1")))
                .body(hasXPath("//*[local-name()='DefaultTTL']/text()", equalTo("86400")))
                .body(hasXPath("//*[local-name()='MaxTTL']/text()", equalTo("31536000")))
                .body(hasXPath("//*[local-name()='EnableAcceptEncodingGzip']/text()", equalTo("true")))
                .body(hasXPath("//*[local-name()='EnableAcceptEncodingBrotli']/text()", equalTo("true")))
                .body(hasXPath("//*[local-name()='HeaderBehavior']/text()", equalTo("none")));

        given()
            .when()
                .get(API + "cache-policy/" + optimized + "/config")
            .then()
                .statusCode(200)
                .body(hasXPath("local-name(/*)", equalTo("CachePolicyConfig")))
                .body(hasXPath("//*[local-name()='Name']/text()", equalTo("Managed-CachingOptimized")));
    }

    @Test
    void managedCachePoliciesAreListedWithTheirType() {
        String disabled = "4135ea2d-6df8-44a3-9df3-4b5a84be39ad";
        given()
                .queryParam("Type", "managed")
            .when()
                .get(API + "cache-policy")
            .then()
                .statusCode(200)
                .body(hasXPath("/*/*[local-name()='Quantity']/text()", equalTo("7")))
                .body(hasXPath("//*[local-name()='CachePolicySummary']"
                        + "[.//*[local-name()='Id' and text()='" + disabled + "']]"
                        + "/*[local-name()='Type']/text()", equalTo("managed")));

        given()
                .queryParam("Type", "custom")
            .when()
                .get(API + "cache-policy")
            .then()
                .statusCode(200)
                .body(hasXPath("count(//*[local-name()='Id' and text()='" + disabled + "'])",
                        equalTo("0")));
    }

    @Test
    void managedCachePolicyCannotBeUpdatedOrDeleted() {
        String optimized = "658327ea-f89d-4fab-a63d-7e88639e58f6";
        given()
                .header("If-Match", "E23ZP02F085DFQ")
                .contentType("application/xml")
                .body(cachePolicyBody("replacement", "c", "100", "session"))
            .when()
                .put(API + "cache-policy/" + optimized)
            .then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("IllegalUpdate")));

        given()
                .header("If-Match", "E23ZP02F085DFQ")
            .when()
                .delete(API + "cache-policy/" + optimized)
            .then()
                .statusCode(400)
                .body(hasXPath("//*[local-name()='Code']/text()", equalTo("IllegalDelete")));

        given()
            .when()
                .get(API + "cache-policy/" + optimized)
            .then()
                .statusCode(200)
                .body(hasXPath("//*[local-name()='Name']/text()", equalTo("Managed-CachingOptimized")));
    }

    private static String cachePolicyBody(String name, String comment, String defaultTtl, String cookie) {
        return """
                <CachePolicyConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name><Comment>%s</Comment>
                  <MinTTL>10</MinTTL><DefaultTTL>%s</DefaultTTL><MaxTTL>86400</MaxTTL>
                  <ParametersInCacheKeyAndForwardedToOrigin>
                    <EnableAcceptEncodingGzip>true</EnableAcceptEncodingGzip>
                    <EnableAcceptEncodingBrotli>true</EnableAcceptEncodingBrotli>
                    <HeadersConfig><HeaderBehavior>whitelist</HeaderBehavior>
                      <Headers><Quantity>1</Quantity><Items><Name>Accept-Language</Name></Items></Headers>
                    </HeadersConfig>
                    <CookiesConfig><CookieBehavior>whitelist</CookieBehavior>
                      <Cookies><Quantity>2</Quantity><Items><Name>%s</Name><Name>locale</Name></Items></Cookies>
                    </CookiesConfig>
                    <QueryStringsConfig><QueryStringBehavior>whitelist</QueryStringBehavior>
                      <QueryStrings><Quantity>1</Quantity><Items><Name>page</Name></Items></QueryStrings>
                    </QueryStringsConfig>
                  </ParametersInCacheKeyAndForwardedToOrigin>
                </CachePolicyConfig>
                """.formatted(name, comment, defaultTtl, cookie);
    }

    private static String originRequestPolicyBody(String name, String comment, String header) {
        return """
                <OriginRequestPolicyConfig xmlns="http://cloudfront.amazonaws.com/doc/2020-05-31/">
                  <Name>%s</Name><Comment>%s</Comment>
                  <HeadersConfig><HeaderBehavior>whitelist</HeaderBehavior>
                    <Headers><Quantity>1</Quantity><Items><Name>%s</Name></Items></Headers>
                  </HeadersConfig>
                  <CookiesConfig><CookieBehavior>whitelist</CookieBehavior>
                    <Cookies><Quantity>1</Quantity><Items><Name>session</Name></Items></Cookies>
                  </CookiesConfig>
                  <QueryStringsConfig><QueryStringBehavior>whitelist</QueryStringBehavior>
                    <QueryStrings><Quantity>1</Quantity><Items><Name>page</Name></Items></QueryStrings>
                  </QueryStringsConfig>
                </OriginRequestPolicyConfig>
                """.formatted(name, comment, header);
    }
}

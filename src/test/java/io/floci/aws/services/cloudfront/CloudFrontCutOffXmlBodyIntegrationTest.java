package io.floci.aws.services.cloudfront;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * CloudFront refuses a request whose XML is cut off, and changes nothing. Each body lacks only its closing root tag, so
 * every member in it could be read before the parse error.
 */
@QuarkusTest
class CloudFrontCutOffXmlBodyIntegrationTest {

    private static final String API = "/2020-05-31/";
    private static final String DISTRIBUTION = "<DistributionConfig><CallerReference>%s</CallerReference>"
            + "<Comment>%s</Comment><Enabled>false</Enabled><Origins><Quantity>1</Quantity><Items><Origin><Id>o</Id>"
            + "<DomainName>origin.example.com</DomainName><CustomOriginConfig><HTTPPort>80</HTTPPort>"
            + "<HTTPSPort>443</HTTPSPort><OriginProtocolPolicy>https-only</OriginProtocolPolicy></CustomOriginConfig>"
            + "</Origin></Items></Origins><DefaultCacheBehavior><TargetOriginId>o</TargetOriginId>"
            + "<ViewerProtocolPolicy>allow-all</ViewerProtocolPolicy><CachePolicyId>658327ea-f89d-4fab-a63d-7e88639e58f6"
            + "</CachePolicyId></DefaultCacheBehavior></DistributionConfig>";
    private static final String ORIGIN_ACCESS_CONTROL = "<OriginAccessControlConfig><Name>%s</Name>"
            + "<Description>%s</Description><SigningProtocol>sigv4</SigningProtocol><SigningBehavior>always"
            + "</SigningBehavior><OriginAccessControlOriginType>s3</OriginAccessControlOriginType>"
            + "</OriginAccessControlConfig>";

    /**
     * Every operation that takes an XML body refuses one that is cut off before it looks for what the request names. The
     * two that take an InvalidationBatch answer it as a missing batch instead.
     */
    @ParameterizedTest(name = "{0} {1}")
    @CsvSource(textBlock = """
            POST, distribution,                                      DistributionConfig
            POST, distribution?WithTags,                             DistributionConfigWithTags
            PUT,  distribution/none/config,                          DistributionConfig
            POST, distribution/none/copy,                            CopyDistributionRequest
            POST, connection-group,                                  CreateConnectionGroupRequest
            PUT,  connection-group/none,                             UpdateConnectionGroupRequest
            POST, connection-groups,                                 ListConnectionGroupsRequest
            POST, distribution-tenant,                               CreateDistributionTenantRequest
            PUT,  distribution-tenant/none,                          UpdateDistributionTenantRequest
            PUT,  distribution-tenant/none/associate-web-acl,        AssociateDistributionTenantWebACLRequest
            POST, distribution-tenants,                              ListDistributionTenantsRequest
            POST, distribution-tenants-by-customization,             ListDistributionTenantsByCustomizationRequest
            POST, verify-dns-configuration,                          VerifyDnsConfigurationRequest
            POST, domain-conflicts,                                  ListDomainConflictsRequest
            POST, cache-policy,                                      CachePolicyConfig
            PUT,  cache-policy/none,                                 CachePolicyConfig
            POST, origin-request-policy,                             OriginRequestPolicyConfig
            PUT,  origin-request-policy/none,                        OriginRequestPolicyConfig
            POST, response-headers-policy,                           ResponseHeadersPolicyConfig
            PUT,  response-headers-policy/none,                      ResponseHeadersPolicyConfig
            POST, origin-access-control,                             OriginAccessControlConfig
            PUT,  origin-access-control/none/config,                 OriginAccessControlConfig
            POST, origin-access-identity/cloudfront,                 CloudFrontOriginAccessIdentityConfig
            PUT,  origin-access-identity/cloudfront/none/config,     CloudFrontOriginAccessIdentityConfig
            POST, function,                                          CreateFunctionRequest
            PUT,  function/none,                                     UpdateFunctionRequest
            POST, key-value-store,                                   CreateKeyValueStoreRequest
            PUT,  key-value-store/none,                              UpdateKeyValueStoreRequest
            POST, tagging?Operation=Tag&Resource=none,               Tags
            POST, tagging?Operation=Untag&Resource=none,             TagKeys
            POST, continuous-deployment-policy,                      ContinuousDeploymentPolicyConfig
            PUT,  continuous-deployment-policy/none,                 ContinuousDeploymentPolicyConfig
            POST, public-key,                                        PublicKeyConfig
            PUT,  public-key/none/config,                            PublicKeyConfig
            POST, key-group,                                         KeyGroupConfig
            PUT,  key-group/none,                                    KeyGroupConfig
            POST, realtime-log-config,                               CreateRealtimeLogConfigRequest
            PUT,  realtime-log-config,                               UpdateRealtimeLogConfigRequest
            POST, get-realtime-log-config,                           GetRealtimeLogConfigRequest
            POST, delete-realtime-log-config,                        DeleteRealtimeLogConfigRequest
            POST, streaming-distribution,                            StreamingDistributionConfig
            PUT,  streaming-distribution/none/config,                StreamingDistributionConfig
            POST, field-level-encryption,                            FieldLevelEncryptionConfig
            PUT,  field-level-encryption/none/config,                FieldLevelEncryptionConfig
            POST, field-level-encryption-profile,                    FieldLevelEncryptionProfileConfig
            PUT,  field-level-encryption-profile/none/config,        FieldLevelEncryptionProfileConfig
            POST, distributions/none/monitoring-subscription,        MonitoringSubscription
            """)
    void aCutOffBodyIsRefused(String method, String path, String root) {
        given().urlEncodingEnabled(false).contentType("application/xml").header("If-Match", "e")
                .body("<" + root + "><Name>cut-off</Name><CallerReference>cut-off</CallerReference>")
                .when().request(method, API + path)
                .then().statusCode(400).body(containsString("The request XML is malformed"));
    }

    @Test
    void aCutOffUpdateKeepsTheDistribution() {
        String reference = UUID.randomUUID().toString();
        Response created = xml(DISTRIBUTION.formatted(reference, "original")).post(API + "distribution");
        created.then().statusCode(201);
        String path = API + "distribution/" + created.xmlPath().getString("Distribution.Id");

        assertRefused(xml(cutOff(DISTRIBUTION.formatted(reference, "changed"))).header("If-Match", created.header("ETag"))
                .put(path + "/config"));

        given().get(path + "/config").then().statusCode(200).header("ETag", created.header("ETag"))
                .body(containsString("<Comment>original</Comment>"));
    }

    @Test
    void aCutOffCreateMakesNothing() {
        String name = "cut-off-" + UUID.randomUUID();
        assertRefused(xml(cutOff(ORIGIN_ACCESS_CONTROL.formatted(name, "d"))).post(API + "origin-access-control"));

        // The name is still free.
        xml(ORIGIN_ACCESS_CONTROL.formatted(name, "d")).post(API + "origin-access-control").then().statusCode(201);
    }

    @Test
    void aCutOffUpdateKeepsTheOriginAccessControl() {
        String name = "cut-off-" + UUID.randomUUID();
        Response created = xml(ORIGIN_ACCESS_CONTROL.formatted(name, "original")).post(API + "origin-access-control");
        created.then().statusCode(201);
        String path = API + "origin-access-control/" + created.xmlPath().getString("OriginAccessControl.Id");

        assertRefused(xml(cutOff(ORIGIN_ACCESS_CONTROL.formatted(name, "changed")))
                .header("If-Match", created.header("ETag")).put(path + "/config"));

        given().get(path).then().statusCode(200).header("ETag", created.header("ETag"))
                .body(containsString("<Description>original</Description>"));
    }

    @Test
    void aCutOffTagRequestChangesNoTag() {
        Response created = xml(DISTRIBUTION.formatted(UUID.randomUUID(), "tags")).post(API + "distribution");
        created.then().statusCode(201);
        String arn = created.xmlPath().getString("Distribution.ARN");
        String tags = "<Tags><Items><Tag><Key>k</Key><Value>%s</Value></Tag></Items></Tags>";
        xml(tags.formatted("a")).queryParam("Operation", "Tag").queryParam("Resource", arn).post(API + "tagging")
                .then().statusCode(204);
        String before = given().queryParam("Resource", arn).get(API + "tagging").asString();

        assertRefused(xml(cutOff(tags.formatted("b"))).queryParam("Operation", "Tag").queryParam("Resource", arn)
                .post(API + "tagging"));
        assertRefused(xml("<TagKeys><Items><Key>k</Key></Items>").queryParam("Operation", "Untag")
                .queryParam("Resource", arn).post(API + "tagging"));

        assertEquals(before, given().queryParam("Resource", arn).get(API + "tagging").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"distribution/none", "distribution-tenant/dt_AAAAAAAAAAAAAAAAAAAAAAAAAAA"})
    void aCutOffInvalidationBatchIsRefused(String resource) {
        xml("<InvalidationBatch><CallerReference>r</CallerReference><Paths><Quantity>1</Quantity><Items><Path>/a</Path>"
                + "</Items></Paths>").post(API + resource + "/invalidation")
                .then().statusCode(400).body(containsString("<Code>MalformedXML</Code>"));
    }

    private static RequestSpecification xml(String body) {
        return given().contentType("application/xml").body(body);
    }

    private static void assertRefused(Response response) {
        response.then().statusCode(400).body(containsString("<Code>InvalidArgument</Code>"))
                .body(containsString("The request XML is malformed"));
    }

    private static String cutOff(String xml) {
        return xml.substring(0, xml.lastIndexOf("</"));
    }
}

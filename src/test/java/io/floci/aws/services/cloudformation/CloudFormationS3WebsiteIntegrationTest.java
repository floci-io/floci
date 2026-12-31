package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetBucketWebsiteResponse;
import software.amazon.awssdk.services.s3.model.Redirect;
import software.amazon.awssdk.services.s3.model.S3Exception;
import tools.jackson.databind.node.ObjectNode;

import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationS3WebsiteIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String SITE = """
            {"IndexDocument": "index.html", "ErrorDocument": "error.html", "RoutingRules": [
              {"RoutingRuleCondition": {"KeyPrefixEquals": "docs/"},
               "RedirectRule": {"ReplaceKeyPrefixWith": "documents/", "HttpRedirectCode": "302"}}]}
            """;

    private final String name = "cfn-website-" + UUID.randomUUID();
    private CloudFormationClient cfn;
    private S3Client s3;

    @BeforeEach
    void clients() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void cleanup() {
        try {
            s3.listBuckets().buckets().stream().filter(bucket -> name.equals(bucket.name())).forEach(bucket ->
                    s3.deleteObject(request -> request.bucket(name).key("index.html")));
            CfnStackWaits.deleteStack(cfn, name);
        } finally {
            s3.close();
            cfn.close();
        }
    }

    @Test
    void aStackDeploysAWorkingWebsite() {
        CfnStackWaits.createStack(cfn, name, template(SITE), "CREATE_COMPLETE");
        s3.putObject(request -> request.bucket(name).key("index.html"), RequestBody.fromString("home"));

        GetBucketWebsiteResponse website = website();
        assertEquals("index.html", website.indexDocument().suffix());
        assertEquals("error.html", website.errorDocument().key());
        assertEquals("docs/", website.routingRules().getFirst().condition().keyPrefixEquals());
        assertEquals(Redirect.builder().replaceKeyPrefixWith("documents/").httpRedirectCode("302").build(),
                website.routingRules().getFirst().redirect());
        given().header("Host", host()).when().get("/").then().statusCode(200).body(equalTo("home"));
        given().header("Host", host()).redirects().follow(false).when().get("/docs/a.html").then()
                .statusCode(302).header("Location", equalTo("http://" + host() + "/documents/a.html"));
    }

    @Test
    void anUpdateReplacesRestoresAndRemovesTheWebsite() {
        CfnStackWaits.createStack(cfn, name, template(SITE), "CREATE_COMPLETE");
        GetBucketWebsiteResponse original = website();

        ObjectNode failing = parse(template("{\"RedirectAllRequestsTo\": {\"HostName\": \"example.com\"}}"));
        failing.withObject("/Resources").setAll(
                parse("{" + CfnStackWaits.failingResourceAfter("Bucket").substring(1) + "}"));
        CfnStackWaits.updateStack(cfn, name, failing.toString(), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(original.routingRules(), website().routingRules());
        assertEquals(original.indexDocument(), website().indexDocument());

        CfnStackWaits.updateStack(cfn, name,
                template("{\"RedirectAllRequestsTo\": {\"HostName\": \"example.com\"}}"), "UPDATE_COMPLETE");
        assertEquals("example.com", website().redirectAllRequestsTo().hostName());

        CfnStackWaits.updateStack(cfn, name, template(null), "UPDATE_COMPLETE");
        assertEquals("NoSuchWebsiteConfiguration",
                assertThrows(S3Exception.class, this::website).awsErrorDetails().errorCode());

        s3.putBucketWebsite(request -> request.bucket(name).websiteConfiguration(configuration ->
                configuration.indexDocument(index -> index.suffix("direct.html"))));
        ObjectNode tagged = parse(template(null));
        tagged.withObject("/Resources/Bucket/Properties").putArray("Tags")
                .addObject().put("Key", "generation").put("Value", "next");
        CfnStackWaits.updateStack(cfn, name, tagged.toString(), "UPDATE_COMPLETE");
        assertEquals("direct.html", website().indexDocument().suffix());
    }

    @Test
    void aRuleS3RefusesFailsTheStackAndLeavesNoBucket() {
        CfnStackWaits.createStack(cfn, name, template("""
                {"IndexDocument": "index.html", "RoutingRules": [{"RedirectRule": {"HttpRedirectCode": "200"}}]}
                """), "ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(name),
                containsString("The provided HTTP redirect code (200) is not valid."));
        assertTrue(s3.listBuckets().buckets().stream().noneMatch(bucket -> name.equals(bucket.name())));
    }

    private GetBucketWebsiteResponse website() {
        return s3.getBucketWebsite(request -> request.bucket(name));
    }

    private String host() {
        return name + ".s3-website-us-east-1.localhost:4566";
    }

    private String template(String website) {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode properties = template.putObject("Resources").putObject("Bucket")
                .put("Type", "AWS::S3::Bucket").putObject("Properties").put("BucketName", name);
        if (website != null) {
            properties.set("WebsiteConfiguration", parse(website));
        }
        return template.toString();
    }

    private static ObjectNode parse(String json) {
        return (ObjectNode) JacksonConfig.jsonMapper().readTree(json);
    }
}

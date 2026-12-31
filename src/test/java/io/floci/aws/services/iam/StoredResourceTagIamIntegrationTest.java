package io.floci.aws.services.iam;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.Route53ResolverRequests;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.Owner;
import software.amazon.awssdk.services.efs.EfsClient;

import java.net.URI;
import java.util.Locale;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A condition on {@code aws:ResourceTag} reads the tags a service keeps on the resource a request names, for the types
 * the request-resources table gives resource-tag keys: a Config rule, an EFS file system, a Route 53 Resolver rule, a
 * Transfer Family server, an SES configuration set, an SES tenant, a DMS endpoint, a DMS subnet group, a SageMaker
 * model, a BCM Data Exports export, a Textract adapter and a Rekognition collection. A caller allowed an action only on
 * resources tagged {@code team=blue} may act on the blue one and is refused the red one. A DMS endpoint's tags also
 * fill the key the DMS User Guide names after its resource type, {@code dms:endpoint-tag/}.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StoredResourceTagIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final Region REGION = Region.US_EAST_1;
    private static final String SUBNET_A = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
    private static final String SUBNET_B = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
    private static final String BLUE_ONLY = "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"blue\"}}";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aConfigRuleIsCheckedWithItsTags() {
        String blue = "blue-" + suffix();
        String red = "red-" + suffix();
        try (ConfigClient admin = AwsTestClients.create(ConfigClient.builder(), ACCOUNT, REGION, endpoint)) {
            for (String[] rule : new String[][] {{blue, "blue"}, {red, "red"}}) {
                admin.putConfigRule(r -> r.configRule(c -> c.configRuleName(rule[0]).source(s -> s.owner(Owner.AWS)
                        .sourceIdentifier("S3_BUCKET_VERSIONING_ENABLED"))).tags(t -> t.key("team").value(rule[1])));
            }
            cleanup.register(() -> {
                try (ConfigClient owner = AwsTestClients.create(ConfigClient.builder(), ACCOUNT, REGION, endpoint)) {
                    owner.deleteConfigRule(r -> r.configRuleName(red));
                }
            });
        }
        UserCredentials user = user("config:DeleteConfigRule");
        try (ConfigClient caller = AwsTestClients.create(ConfigClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), REGION, endpoint)) {
            denied(() -> caller.deleteConfigRule(r -> r.configRuleName(red)));
            caller.deleteConfigRule(r -> r.configRuleName(blue));
        }
    }

    @Test
    void anEfsFileSystemIsCheckedWithItsTags() {
        String blue;
        String red;
        try (EfsClient admin = AwsTestClients.create(EfsClient.builder(), ACCOUNT, REGION, endpoint)) {
            blue = admin.createFileSystem(r -> r.creationToken("blue-" + suffix())
                    .tags(t -> t.key("team").value("blue"))).fileSystemId();
            red = admin.createFileSystem(r -> r.creationToken("red-" + suffix())
                    .tags(t -> t.key("team").value("red"))).fileSystemId();
            for (String id : new String[] {blue, red}) {
                cleanup.register(() -> {
                    try (EfsClient owner = AwsTestClients.create(EfsClient.builder(), ACCOUNT, REGION, endpoint)) {
                        owner.deleteFileSystem(r -> r.fileSystemId(id));
                    }
                });
            }
        }
        UserCredentials user = user("elasticfilesystem:DescribeFileSystems");
        try (EfsClient caller = AwsTestClients.create(EfsClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                REGION, endpoint)) {
            denied(() -> caller.describeFileSystems(r -> r.fileSystemId(red)));
            assertEquals(blue, caller.describeFileSystems(r -> r.fileSystemId(blue)).fileSystems().getFirst()
                    .fileSystemId());
        }
    }

    @Test
    void aResolverRuleIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "route53resolver");
        String blue = resolverRule(admin, "blue");
        String red = resolverRule(admin, "red");
        UserCredentials user = user("route53resolver:GetResolverRule");
        String caller = auth(user.accessKeyId(), REGION.id(), "route53resolver");
        Route53ResolverRequests.call("GetResolverRule", "{\"ResolverRuleId\":\"" + red + "\"}", caller)
                .statusCode(400).body(containsString("AccessDeniedException"))
                .body(containsString("not authorized to perform: route53resolver:GetResolverRule"));
        Route53ResolverRequests.call("GetResolverRule", "{\"ResolverRuleId\":\"" + blue + "\"}", caller)
                .statusCode(200);
    }

    private String resolverRule(String authorization, String team) {
        String id = Route53ResolverRequests.call("CreateResolverRule", """
                {"CreatorRequestId":"%s","Name":"%s","RuleType":"SYSTEM","DomainName":"%s.example.com",
                 "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(suffix(), team + "-" + suffix(), team, team),
                authorization).statusCode(200).extract().path("ResolverRule.Id");
        cleanup.register(() -> Route53ResolverRequests.call(endpoint.getPort(), "DeleteResolverRule",
                "{\"ResolverRuleId\":\"" + id + "\"}", authorization));
        return id;
    }

    @Test
    void aTransferServerIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "transfer");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = json("TransferService.CreateServer", """
                    {"Tags":[{"Key":"team","Value":"%s"}]}""".formatted(team), admin)
                    .statusCode(200).extract().path("ServerId");
            cleanup.register(() -> json("TransferService.DeleteServer", "{\"ServerId\":\"" + id + "\"}", admin));
            ids[i] = id;
        }
        String caller = auth(user("transfer:DescribeServer").accessKeyId(), REGION.id(), "transfer");
        json("TransferService.DescribeServer", "{\"ServerId\":\"" + ids[1] + "\"}", caller)
                .statusCode(400).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: transfer:DescribeServer"));
        json("TransferService.DescribeServer", "{\"ServerId\":\"" + ids[0] + "\"}", caller)
                .statusCode(200).body("Server.ServerId", equalTo(ids[0]));
    }

    @Test
    void anSesConfigurationSetIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "ses");
        String[] names = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String name = team + "-" + suffix();
            given().port(endpoint.getPort()).header("Authorization", admin).contentType("application/json")
                    .body("""
                            {"ConfigurationSetName":"%s","Tags":[{"Key":"team","Value":"%s"}]}"""
                            .formatted(name, team))
                    .when().post("/v2/email/configuration-sets").then().statusCode(200);
            cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", admin)
                    .when().delete("/v2/email/configuration-sets/" + name));
            names[i] = name;
        }
        String caller = auth(user("ses:GetConfigurationSet").accessKeyId(), REGION.id(), "ses");
        given().port(endpoint.getPort()).header("Authorization", caller)
                .when().get("/v2/email/configuration-sets/" + names[1]).then()
                .statusCode(403).body(containsString("AccessDenied"))
                .body(containsString("not authorized to perform: ses:GetConfigurationSet"));
        given().port(endpoint.getPort()).header("Authorization", caller)
                .when().get("/v2/email/configuration-sets/" + names[0]).then()
                .statusCode(200).body("ConfigurationSetName", equalTo(names[0]));
    }

    /**
     * A tenant's ARN ends in the id SES mints, which {@code GetTenant} leaves out by naming the tenant alone: IAM
     * checks the tenant the name finds, with its tags.
     */
    @Test
    void anSesTenantNamedByItsNameIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "ses");
        String[] names = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String name = team + "-" + suffix();
            given().port(endpoint.getPort()).header("Authorization", admin).contentType("application/json")
                    .body("""
                            {"TenantName":"%s","Tags":[{"Key":"team","Value":"%s"}]}""".formatted(name, team))
                    .when().post("/v2/email/tenants").then().statusCode(200);
            cleanup.register(() -> given().port(endpoint.getPort()).header("Authorization", admin)
                    .contentType("application/json").body("{\"TenantName\":\"" + name + "\"}")
                    .when().post("/v2/email/tenants/delete"));
            names[i] = name;
        }
        String caller = auth(user("ses:GetTenant").accessKeyId(), REGION.id(), "ses");
        given().port(endpoint.getPort()).header("Authorization", caller).contentType("application/json")
                .body("{\"TenantName\":\"" + names[1] + "\"}").when().post("/v2/email/tenants/get").then()
                .statusCode(403).body(containsString("not authorized to perform: ses:GetTenant"));
        given().port(endpoint.getPort()).header("Authorization", caller).contentType("application/json")
                .body("{\"TenantName\":\"" + names[0] + "\"}").when().post("/v2/email/tenants/get").then()
                .statusCode(200).body("Tenant.TenantName", equalTo(names[0]));
    }

    @Test
    void aDmsEndpointIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "dms");
        String[] arns = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String arn = json("AmazonDMSv20160101.CreateEndpoint", """
                    {"EndpointIdentifier":"%s","EndpointType":"source","EngineName":"mysql",
                     "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(team + "-" + suffix(), team), admin)
                    .statusCode(200).extract().path("Endpoint.EndpointArn");
            cleanup.register(() -> json("AmazonDMSv20160101.DeleteEndpoint",
                    "{\"EndpointArn\":\"" + arn + "\"}", admin));
            arns[i] = arn;
        }
        String caller = auth(user("dms:DeleteEndpoint").accessKeyId(), REGION.id(), "dms");
        json("AmazonDMSv20160101.DeleteEndpoint", "{\"EndpointArn\":\"" + arns[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: dms:DeleteEndpoint"));
        json("AmazonDMSv20160101.DeleteEndpoint", "{\"EndpointArn\":\"" + arns[0] + "\"}", caller)
                .statusCode(200);
    }

    /**
     * A DMS endpoint's tags fill the key the DMS User Guide names after its resource type, as in the guide's example:
     * a policy denying {@code dms:*} where {@code dms:endpoint-tag/Env} is {@code Desktop} refuses the endpoint carrying
     * that tag and leaves the one carrying another value alone.
     */
    @Test
    void aDmsEndpointsTagsFillTheKeyTheGuideNamesAfterItsResourceType() {
        String admin = auth(ACCOUNT, REGION.id(), "dms");
        String[] arns = new String[2];
        for (int i = 0; i < 2; i++) {
            String env = i == 0 ? "Production" : "Desktop";
            String arn = json("AmazonDMSv20160101.CreateEndpoint", """
                    {"EndpointIdentifier":"%s","EndpointType":"source","EngineName":"mysql",
                     "Tags":[{"Key":"Env","Value":"%s"}]}""".formatted(env.toLowerCase(Locale.ROOT) + "-" + suffix(),
                    env), admin).statusCode(200).extract().path("Endpoint.EndpointArn");
            cleanup.register(() -> json("AmazonDMSv20160101.DeleteEndpoint",
                    "{\"EndpointArn\":\"" + arn + "\"}", admin));
            arns[i] = arn;
        }
        String caller = auth(userAllowedBy("""
                {"Effect":"Allow","Action":"dms:DeleteEndpoint","Resource":"*"},
                {"Effect":"Deny","Action":["dms:*"],"Resource":"*",
                 "Condition":{"StringEquals":{"dms:endpoint-tag/Env":["Desktop"]}}}""").accessKeyId(), REGION.id(),
                "dms");
        json("AmazonDMSv20160101.DeleteEndpoint", "{\"EndpointArn\":\"" + arns[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: dms:DeleteEndpoint"));
        json("AmazonDMSv20160101.DeleteEndpoint", "{\"EndpointArn\":\"" + arns[0] + "\"}", caller)
                .statusCode(200);
    }

    /**
     * A DMS subnet group a request names by its identifier, in any case, is the one DMS finds under it, and is checked
     * with its tags.
     */
    @Test
    void aDmsSubnetGroupNamedByItsIdentifierIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "dms");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            json("AmazonDMSv20160101.CreateReplicationSubnetGroup", """
                    {"ReplicationSubnetGroupIdentifier":"%s","ReplicationSubnetGroupDescription":"tags",
                     "SubnetIds":["%s","%s"],"Tags":[{"Key":"team","Value":"%s"}]}""".formatted(id, SUBNET_A, SUBNET_B,
                    team), admin).statusCode(200);
            cleanup.register(() -> json("AmazonDMSv20160101.DeleteReplicationSubnetGroup",
                    "{\"ReplicationSubnetGroupIdentifier\":\"" + id + "\"}", admin));
            ids[i] = id;
        }
        String caller = auth(user("dms:DeleteReplicationSubnetGroup").accessKeyId(), REGION.id(), "dms");
        json("AmazonDMSv20160101.DeleteReplicationSubnetGroup",
                "{\"ReplicationSubnetGroupIdentifier\":\"" + ids[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: dms:DeleteReplicationSubnetGroup"));
        json("AmazonDMSv20160101.DeleteReplicationSubnetGroup",
                "{\"ReplicationSubnetGroupIdentifier\":\"" + ids[0].toUpperCase(Locale.ROOT) + "\"}", caller)
                .statusCode(200);
    }

    @Test
    void aSageMakerModelIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "sagemaker");
        String[] names = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String name = team + "-" + suffix();
            json("SageMaker.CreateModel", """
                    {"ModelName":"%s","PrimaryContainer":{"Image":"busybox:stable"},
                     "Tags":[{"Key":"team","Value":"%s"}]}""".formatted(name, team), admin).statusCode(200);
            cleanup.register(() -> json("SageMaker.DeleteModel", "{\"ModelName\":\"" + name + "\"}", admin));
            names[i] = name;
        }
        String caller = auth(user("sagemaker:DescribeModel").accessKeyId(), REGION.id(), "sagemaker");
        json("SageMaker.DescribeModel", "{\"ModelName\":\"" + names[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: sagemaker:DescribeModel"));
        json("SageMaker.DescribeModel", "{\"ModelName\":\"" + names[0] + "\"}", caller)
                .statusCode(200).body("ModelName", equalTo(names[0]));
    }

    @Test
    void aTextractAdapterIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "textract");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = json("Textract.CreateAdapter", "{\"AdapterName\":\"" + team + "-" + suffix()
                    + "\",\"FeatureTypes\":[\"QUERIES\"],\"Tags\":{\"team\":\"" + team + "\"}}", admin)
                    .statusCode(200).extract().path("AdapterId");
            cleanup.register(() -> json("Textract.DeleteAdapter", "{\"AdapterId\":\"" + id + "\"}", admin));
            ids[i] = id;
        }
        String caller = auth(user("textract:GetAdapter").accessKeyId(), REGION.id(), "textract");
        json("Textract.GetAdapter", "{\"AdapterId\":\"" + ids[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: textract:GetAdapter"));
        json("Textract.GetAdapter", "{\"AdapterId\":\"" + ids[0] + "\"}", caller)
                .statusCode(200).body("AdapterId", equalTo(ids[0]));
    }

    @Test
    void aRekognitionCollectionIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "rekognition");
        String[] ids = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String id = team + "-" + suffix();
            json("RekognitionService.CreateCollection",
                    "{\"CollectionId\":\"" + id + "\",\"Tags\":{\"team\":\"" + team + "\"}}", admin)
                    .statusCode(200);
            cleanup.register(() -> json("RekognitionService.DeleteCollection",
                    "{\"CollectionId\":\"" + id + "\"}", admin));
            ids[i] = id;
        }
        String caller = auth(user("rekognition:DescribeCollection").accessKeyId(), REGION.id(), "rekognition");
        json("RekognitionService.DescribeCollection", "{\"CollectionId\":\"" + ids[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: rekognition:DescribeCollection"));
        json("RekognitionService.DescribeCollection", "{\"CollectionId\":\"" + ids[0] + "\"}", caller)
                .statusCode(200).body("CollectionARN", containsString(":collection/" + ids[0]));

        String redArn = json("RekognitionService.DescribeCollection", "{\"CollectionId\":\"" + ids[1] + "\"}", admin)
                .statusCode(200).extract().path("CollectionARN");
        json("RekognitionService.TagResource",
                "{\"ResourceArn\":\"" + redArn + "\",\"Tags\":{\"team\":\"blue\"}}", admin).statusCode(200);
        json("RekognitionService.DescribeCollection", "{\"CollectionId\":\"" + ids[1] + "\"}", caller)
                .statusCode(200);
        json("RekognitionService.UntagResource",
                "{\"ResourceArn\":\"" + redArn + "\",\"TagKeys\":[\"team\"]}", admin).statusCode(200);
        json("RekognitionService.DescribeCollection", "{\"CollectionId\":\"" + ids[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: rekognition:DescribeCollection"));
    }

    @Test
    void aBcmDataExportIsCheckedWithItsTags() {
        String admin = auth(ACCOUNT, REGION.id(), "bcm-data-exports");
        String[] arns = new String[2];
        for (int i = 0; i < 2; i++) {
            String team = i == 0 ? "blue" : "red";
            String arn = json("AWSBillingAndCostManagementDataExports.CreateExport", """
                    {"Export":{"Name":"%s","DataQuery":{"QueryStatement":"SELECT * FROM COST_AND_USAGE_REPORT"},
                     "DestinationConfigurations":{"S3Destination":{"S3Bucket":"tags-bucket","S3Prefix":"out/",
                     "S3Region":"us-east-1","S3OutputConfigurations":{"Format":"PARQUET","Compression":"PARQUET",
                     "OutputType":"CUSTOM","Overwrite":"OVERWRITE_REPORT"}}},
                     "RefreshCadence":{"Frequency":"SYNCHRONOUS"}},
                     "ResourceTags":[{"Key":"team","Value":"%s"}]}""".formatted(team + "-" + suffix(), team), admin)
                    .statusCode(200).extract().path("ExportArn");
            cleanup.register(() -> json("AWSBillingAndCostManagementDataExports.DeleteExport",
                    "{\"ExportArn\":\"" + arn + "\"}", admin));
            arns[i] = arn;
        }
        String caller = auth(user("bcm-data-exports:GetExport").accessKeyId(), REGION.id(), "bcm-data-exports");
        json("AWSBillingAndCostManagementDataExports.GetExport", "{\"ExportArn\":\"" + arns[1] + "\"}", caller)
                .statusCode(400).body(containsString("not authorized to perform: bcm-data-exports:GetExport"));
        json("AWSBillingAndCostManagementDataExports.GetExport", "{\"ExportArn\":\"" + arns[0] + "\"}", caller)
                .statusCode(200);
    }

    /**
     * A JSON 1.1 call on the test's port: a cleanup runs after the test method, once Quarkus has reset RestAssured's
     * port, so every call names it.
     */
    private ValidatableResponse json(String target, String body, String authorization) {
        return given().port(endpoint.getPort()).contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", target).header("Authorization", authorization)
                .body(body).when().post("/").then();
    }

    private UserCredentials user(String action) {
        return userAllowedBy("""
                {"Effect":"Allow","Action":"%s","Resource":"*",%s}""".formatted(action, BLUE_ONLY));
    }

    /** A user whose one policy holds {@code statements}. */
    private UserCredentials userAllowedBy(String statements) {
        String name = "tags-" + suffix();
        String authorization = auth(ACCOUNT, REGION.id(), "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, name, "blue", """
                {"Version":"2012-10-17","Statement":[%s]}""".formatted(statements));
        return credentials;
    }

    private static void denied(Runnable call) {
        AwsServiceException e = assertThrows(AwsServiceException.class, call::run);
        assertTrue(e.awsErrorDetails().errorCode().startsWith("AccessDenied"), e.awsErrorDetails().errorCode());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }
}

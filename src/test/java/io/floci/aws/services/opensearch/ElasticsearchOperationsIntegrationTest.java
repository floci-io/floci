package io.floci.aws.services.opensearch;

import io.floci.aws.services.ec2.Ec2Service;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.opensearch.ElasticsearchRequests.es;
import static io.floci.aws.services.opensearch.ElasticsearchRequests.get;
import static io.floci.aws.services.opensearch.ElasticsearchRequests.post;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/**
 * The legacy Elasticsearch operations beside the domain ones: versions, instance types, upgrades, clones,
 * the service-linked role, VPC endpoints.
 */
@QuarkusTest
class ElasticsearchOperationsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String DOMAIN = "legacy-es-ops";
    private static final String SUBNET = Ec2Service.defaultSubnetId(REGION, "a", "000000000000");
    private static final String LEGACY_PRINCIPAL = "es.amazonaws.com";
    private static final String LEGACY_ROLE = "AWSServiceRoleForAmazonElasticsearchService";

    private static ValidatableResponse createDomain(String options) {
        return post(REGION, "/domain",
                "{\"DomainName\":\"" + DOMAIN + "\",\"ElasticsearchVersion\":\"7.9\"" + options + "}").statusCode(200);
    }

    private static RequestSpecification iam(String action) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260101/" + REGION
                + "/iam/aws4_request").formParam("Action", action);
    }

    @AfterEach
    void deleteDomain() {
        es(REGION).when().delete("/2015-01-01/es/domain/" + DOMAIN);
        iam("DeleteServiceLinkedRole").formParam("RoleName", LEGACY_ROLE).when().post("/");
    }

    @Test
    void versionsAreListedInTheLegacySpelling() {
        get(REGION, "/versions").statusCode(200)
                .body("ElasticsearchVersions", hasItems("7.10", "7.1", "OpenSearch_2.19"))
                .body("NextToken", nullValue());
        String token = get(REGION, "/versions?maxResults=1").statusCode(200)
                .body("ElasticsearchVersions", contains(OpenSearchVersions.supportedVersions().get(0)))
                .extract().path("NextToken");
        es(REGION).queryParam("maxResults", 1).queryParam("nextToken", token).when().get("/2015-01-01/es/versions")
                .then().statusCode(200)
                .body("ElasticsearchVersions", contains(OpenSearchVersions.supportedVersions().get(1)));
        es(REGION).queryParam("nextToken", token).when().get("/2015-01-01/es/instanceTypes/7.10")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        get(REGION, "/versions?maxResults=101").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void instanceTypesAndLimitsUseTheLegacySuffix() {
        get(REGION, "/instanceTypes/7.10").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("m5.large.elasticsearch"))
                .body("ElasticsearchInstanceTypes", not(hasItem("or1.large.elasticsearch")));
        get(REGION, "/instanceTypes/OpenSearch_2.19").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("or1.large.elasticsearch"));
        // The OR1 instance types need OpenSearch 2.11.
        get(REGION, "/instanceTypes/OpenSearch_2.9").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("m5.large.elasticsearch"))
                .body("ElasticsearchInstanceTypes", not(hasItem("or1.large.elasticsearch")));
        get(REGION, "/instanceTypeLimits/OpenSearch_2.9/or1.large.elasticsearch").statusCode(409)
                .body("__type", equalTo("InvalidTypeException"));
        get(REGION, "/instanceTypeLimits/OpenSearch_2.11/or1.large.elasticsearch").statusCode(200);
        for (String path : new String[]{"/instanceTypes/8.0", "/instanceTypeLimits/8.0/m5.large.elasticsearch"}) {
            get(REGION, path).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        for (String path : new String[]{"/instanceTypes/7.10", "/instanceTypeLimits/7.10/i3.large.elasticsearch"}) {
            get(REGION, path + "?domainName=missing-domain").statusCode(409)
                    .body("__type", equalTo("ResourceNotFoundException"));
        }
        get(REGION, "/instanceTypeLimits/7.10/i3.large.elasticsearch").statusCode(200)
                .body("LimitsByRole.data.StorageTypes[0].StorageTypeName", equalTo("instance-store"));
    }

    @Test
    void anUpgradeIsCheckedThenPerformed() {
        createDomain("");
        get(REGION, "/compatibleVersions?domainName=" + DOMAIN).statusCode(200)
                .body("CompatibleElasticsearchVersions", hasSize(1))
                .body("CompatibleElasticsearchVersions[0].SourceVersion", equalTo("7.9"))
                .body("CompatibleElasticsearchVersions[0].TargetVersions", hasItems("7.10", "OpenSearch_1.3"));

        String request = "{\"DomainName\":\"" + DOMAIN + "\",\"TargetVersion\":\"7.10\",\"PerformCheckOnly\":%s}";
        post(REGION, "/upgradeDomain", request.formatted(true)).statusCode(200)
                .body("PerformCheckOnly", equalTo(true))
                .body("TargetVersion", equalTo("7.10"))
                .body("UpgradeId", nullValue());
        get(REGION, "/domain/" + DOMAIN).body("DomainStatus.ElasticsearchVersion", equalTo("7.9"));

        post(REGION, "/upgradeDomain", request.formatted(false)).statusCode(200)
                .body("PerformCheckOnly", equalTo(false));
        get(REGION, "/domain/" + DOMAIN).body("DomainStatus.ElasticsearchVersion", equalTo("7.10"));
        post(REGION, "/upgradeDomain", request.formatted(true)).statusCode(400)
                .body("__type", equalTo("ValidationException"));
        post(REGION, "/upgradeDomain", "[]").statusCode(400).body("__type", equalTo("ValidationException"));

        get(REGION, "/upgradeDomain/" + DOMAIN + "/history").statusCode(200).body("UpgradeHistories", empty());
        get(REGION, "/upgradeDomain/" + DOMAIN + "/status").statusCode(200).body("StepStatus", equalTo("SUCCEEDED"));
        get(REGION, "/domain/" + DOMAIN + "/autoTunes").statusCode(200).body("AutoTunes", empty());
        get(REGION, "/domain/" + DOMAIN + "/progress").statusCode(200);
        post(REGION, "/domain/" + DOMAIN + "/config/cancel", "{}").statusCode(200).body("CancelledChangeIds", empty());
        for (String action : new String[]{"start", "cancel"}) {
            post(REGION, "/serviceSoftwareUpdate/" + action, "{\"DomainName\":\"" + DOMAIN + "\"}").statusCode(200)
                    .body("ServiceSoftwareOptions.UpdateAvailable", equalTo(false));
        }
    }

    @Test
    void aCloneUpdateIsCheckedThenRefused() {
        createDomain("");
        String clone = "/domain/" + DOMAIN + "/clone";
        String cutover = "{\"CutoverOptions\":{\"Target\":\"ClonedCluster\"}}";
        String trafficSplit = "{\"TrafficSplitOptions\":{\"Strategy\":\"ShiftReadTrafficPercent\","
                + "\"CloneReadTrafficPercent\":%s}}";

        // Upgrades finish at once, so a domain never has a clone to act on.
        for (String request : new String[]{cutover, trafficSplit.formatted(0), trafficSplit.formatted(100),
            "{\"RetentionOptions\":{\"RetentionInHours\":1}}",
            "{\"RetentionOptions\":{\"RetentionAction\":\"RollbackToPrimaryCluster\"}}"}) {
            post(REGION, clone, request).statusCode(409)
                    .body("__type", equalTo("ResourceNotFoundException"))
                    .body("message", containsString("no cloned blue/green upgrade"));
        }
        post(REGION, "/domain/missing-domain/clone", cutover).statusCode(409)
                .body("__type", equalTo("ResourceNotFoundException"))
                .body("message", containsString("Domain not found"));

        for (String request : new String[]{"[]", "{}",
            "{\"CutoverOptions\":{\"Target\":\"ClonedCluster\"},\"RetentionOptions\":{\"RetentionInHours\":1}}",
            "{\"CutoverOptions\":{}}",
            "{\"TrafficSplitOptions\":{\"CloneReadTrafficPercent\":50}}",
            "{\"TrafficSplitOptions\":{\"Strategy\":\"ShiftReadTrafficPercent\"}}",
            "{\"RetentionOptions\":{}}",
            "{\"RetentionOptions\":{\"RetentionInHours\":1,\"RetentionAction\":\"DeletePrimaryCluster\"}}"}) {
            post(REGION, clone, request).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        // The model's enums and bounds answer in AWS's wording.
        post(REGION, clone, "{\"CutoverOptions\":{\"Target\":\"SecondaryCluster\"}}").statusCode(400)
                .body("message", containsString("'cutoverOptions.target' failed to satisfy constraint: "
                        + "Member must satisfy enum value set: [ClonedCluster, PrimaryCluster]"));
        post(REGION, clone, trafficSplit.formatted(101)).statusCode(400)
                .body("message", containsString("'trafficSplitOptions.cloneReadTrafficPercent' failed to satisfy "
                        + "constraint: Member must have value less than or equal to 100"));
        post(REGION, clone, trafficSplit.formatted(-1)).statusCode(400)
                .body("message", containsString("Member must have value greater than or equal to 0"));
        post(REGION, clone, "{\"RetentionOptions\":{\"RetentionInHours\":0}}").statusCode(400)
                .body("message", containsString("'retentionOptions.retentionInHours' failed to satisfy constraint: "
                        + "Member must have value greater than or equal to 1"));
    }

    @Test
    void theServiceRoleIsKeptWhileADomainUsesAVpcAndDeletedFromIamOtherwise() {
        iam("CreateServiceLinkedRole").formParam("AWSServiceName", LEGACY_PRINCIPAL).when().post("/").then()
                .statusCode(200);
        createDomain(",\"VPCOptions\":{\"SubnetIds\":[\"" + SUBNET + "\"],\"SecurityGroupIds\":[\"sg-one\"]}");

        es(REGION).when().delete("/2015-01-01/es/role").then().statusCode(400)
                .body("__type", equalTo("ValidationException"))
                .body("message", containsString(DOMAIN));
        iam("GetRole").formParam("RoleName", LEGACY_ROLE).when().post("/").then().statusCode(200);

        es(REGION).when().delete("/2015-01-01/es/domain/" + DOMAIN).then().statusCode(200);
        es(REGION).when().delete("/2015-01-01/es/role").then().statusCode(200);
        iam("GetRole").formParam("RoleName", LEGACY_ROLE).when().post("/").then().statusCode(404);

        // An account without the role is answered the same, and a domain outside a VPC doesn't hold it.
        createDomain("");
        es(REGION).when().delete("/2015-01-01/es/role").then().statusCode(200);
    }

    @Test
    void aVpcEndpointIsManagedWithoutTheEgressMember() {
        String vpcOptions = "\"%s\":{\"SubnetIds\":[\"" + SUBNET + "\"],\"SecurityGroupIds\":[\"sg-one\"]%s}";
        String arn = createDomain("," + vpcOptions.formatted("VPCOptions", "")).extract().path("DomainStatus.ARN");
        String id = post(REGION, "/vpcEndpoints", "{\"DomainArn\":\"" + arn + "\","
                + vpcOptions.formatted("VpcOptions", ",\"EgressEnabled\":true") + "}").statusCode(200)
                .body("VpcEndpoint.VpcOptions.EgressEnabled", nullValue())
                .extract().path("VpcEndpoint.VpcEndpointId");
        post(REGION, "/vpcEndpoints/describe", "{\"VpcEndpointIds\":[\"" + id + "\"]}").statusCode(200)
                .body("VpcEndpoints[0].DomainArn", equalTo(arn))
                .body("VpcEndpoints[0].VpcOptions.EgressEnabled", nullValue());
        post(REGION, "/vpcEndpoints/update", "{\"VpcEndpointId\":\"" + id + "\","
                + vpcOptions.formatted("VpcOptions", "") + "}").statusCode(200)
                .body("VpcEndpoint.Status", equalTo("UPDATING"));
        get(REGION, "/vpcEndpoints").statusCode(200).body("VpcEndpointSummaryList.VpcEndpointId", hasItem(id));
        get(REGION, "/domain/" + DOMAIN + "/vpcEndpoints").statusCode(200)
                .body("VpcEndpointSummaryList.VpcEndpointId", contains(id));
        es(REGION).when().delete("/2015-01-01/es/vpcEndpoints/" + id).then().statusCode(200)
                .body("VpcEndpointSummary.VpcEndpointId", equalTo(id));
    }
}

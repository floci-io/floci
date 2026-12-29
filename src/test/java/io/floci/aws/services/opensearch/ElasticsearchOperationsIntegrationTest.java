package io.floci.aws.services.opensearch;

import io.floci.aws.services.ec2.Ec2Service;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;

/** The legacy Elasticsearch operations beside the domain ones: versions, instance types, upgrades, VPC endpoints. */
@QuarkusTest
class ElasticsearchOperationsIntegrationTest {

    private static final String DOMAIN = "legacy-es-ops";
    private static final String SUBNET = Ec2Service.defaultSubnetId("us-east-1", "a", "000000000000");

    private static RequestSpecification es() {
        return given().contentType("application/json")
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=AKID/20260101/us-east-1/es/aws4_request");
    }

    private static ValidatableResponse get(String path) {
        return es().when().get("/2015-01-01/es" + path).then();
    }

    private static ValidatableResponse post(String path, String body) {
        return es().body(body).when().post("/2015-01-01/es" + path).then();
    }

    private static ValidatableResponse createDomain(String options) {
        return post("/domain", "{\"DomainName\":\"" + DOMAIN + "\",\"ElasticsearchVersion\":\"7.9\"" + options + "}")
                .statusCode(200);
    }

    @AfterEach
    void deleteDomain() {
        es().when().delete("/2015-01-01/es/domain/" + DOMAIN);
    }

    @Test
    void versionsAreListedInTheLegacySpelling() {
        get("/versions").statusCode(200)
                .body("ElasticsearchVersions", hasItems("7.10", "7.1", "OpenSearch_2.19"))
                .body("NextToken", nullValue());
        String token = get("/versions?maxResults=1").statusCode(200)
                .body("ElasticsearchVersions", contains(OpenSearchVersions.supportedVersions().get(0)))
                .extract().path("NextToken");
        es().queryParam("maxResults", 1).queryParam("nextToken", token).when().get("/2015-01-01/es/versions")
                .then().statusCode(200)
                .body("ElasticsearchVersions", contains(OpenSearchVersions.supportedVersions().get(1)));
        es().queryParam("nextToken", token).when().get("/2015-01-01/es/instanceTypes/7.10")
                .then().statusCode(400).body("__type", equalTo("ValidationException"));
        get("/versions?maxResults=101").statusCode(400).body("__type", equalTo("ValidationException"));
    }

    @Test
    void instanceTypesAndLimitsUseTheLegacySuffix() {
        get("/instanceTypes/7.10").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("m5.large.elasticsearch"))
                .body("ElasticsearchInstanceTypes", not(hasItem("or1.large.elasticsearch")));
        get("/instanceTypes/OpenSearch_2.19").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("or1.large.elasticsearch"));
        // The OR1 instance types need OpenSearch 2.11.
        get("/instanceTypes/OpenSearch_2.9").statusCode(200)
                .body("ElasticsearchInstanceTypes", hasItem("m5.large.elasticsearch"))
                .body("ElasticsearchInstanceTypes", not(hasItem("or1.large.elasticsearch")));
        get("/instanceTypeLimits/OpenSearch_2.9/or1.large.elasticsearch").statusCode(409)
                .body("__type", equalTo("InvalidTypeException"));
        get("/instanceTypeLimits/OpenSearch_2.11/or1.large.elasticsearch").statusCode(200);
        for (String path : new String[]{"/instanceTypes/8.0", "/instanceTypeLimits/8.0/m5.large.elasticsearch"}) {
            get(path).statusCode(400).body("__type", equalTo("ValidationException"));
        }
        for (String path : new String[]{"/instanceTypes/7.10", "/instanceTypeLimits/7.10/i3.large.elasticsearch"}) {
            get(path + "?domainName=missing-domain").statusCode(409)
                    .body("__type", equalTo("ResourceNotFoundException"));
        }
        get("/instanceTypeLimits/7.10/i3.large.elasticsearch").statusCode(200)
                .body("LimitsByRole.data.StorageTypes[0].StorageTypeName", equalTo("instance-store"));
    }

    @Test
    void anUpgradeIsCheckedThenPerformed() {
        createDomain("");
        get("/compatibleVersions?domainName=" + DOMAIN).statusCode(200)
                .body("CompatibleElasticsearchVersions", hasSize(1))
                .body("CompatibleElasticsearchVersions[0].SourceVersion", equalTo("7.9"))
                .body("CompatibleElasticsearchVersions[0].TargetVersions", hasItems("7.10", "OpenSearch_1.3"));

        String request = "{\"DomainName\":\"" + DOMAIN + "\",\"TargetVersion\":\"7.10\",\"PerformCheckOnly\":%s}";
        post("/upgradeDomain", request.formatted(true)).statusCode(200)
                .body("PerformCheckOnly", equalTo(true))
                .body("TargetVersion", equalTo("7.10"))
                .body("UpgradeId", nullValue());
        get("/domain/" + DOMAIN).body("DomainStatus.ElasticsearchVersion", equalTo("7.9"));

        post("/upgradeDomain", request.formatted(false)).statusCode(200)
                .body("PerformCheckOnly", equalTo(false));
        get("/domain/" + DOMAIN).body("DomainStatus.ElasticsearchVersion", equalTo("7.10"));
        post("/upgradeDomain", request.formatted(true)).statusCode(400)
                .body("__type", equalTo("ValidationException"));
        post("/upgradeDomain", "[]").statusCode(400).body("__type", equalTo("ValidationException"));

        get("/upgradeDomain/" + DOMAIN + "/history").statusCode(200).body("UpgradeHistories", empty());
        get("/upgradeDomain/" + DOMAIN + "/status").statusCode(200).body("StepStatus", equalTo("SUCCEEDED"));
        get("/domain/" + DOMAIN + "/autoTunes").statusCode(200).body("AutoTunes", empty());
        get("/domain/" + DOMAIN + "/progress").statusCode(200);
        post("/domain/" + DOMAIN + "/config/cancel", "{}").statusCode(200).body("CancelledChangeIds", empty());
        for (String action : new String[]{"start", "cancel"}) {
            post("/serviceSoftwareUpdate/" + action, "{\"DomainName\":\"" + DOMAIN + "\"}").statusCode(200)
                    .body("ServiceSoftwareOptions.UpdateAvailable", equalTo(false));
        }
    }

    @Test
    void aVpcEndpointIsManagedWithoutTheEgressMember() {
        String vpcOptions = "\"%s\":{\"SubnetIds\":[\"" + SUBNET + "\"],\"SecurityGroupIds\":[\"sg-one\"]%s}";
        String arn = createDomain("," + vpcOptions.formatted("VPCOptions", "")).extract().path("DomainStatus.ARN");
        String id = post("/vpcEndpoints", "{\"DomainArn\":\"" + arn + "\","
                + vpcOptions.formatted("VpcOptions", ",\"EgressEnabled\":true") + "}").statusCode(200)
                .body("VpcEndpoint.VpcOptions.EgressEnabled", nullValue())
                .extract().path("VpcEndpoint.VpcEndpointId");
        post("/vpcEndpoints/describe", "{\"VpcEndpointIds\":[\"" + id + "\"]}").statusCode(200)
                .body("VpcEndpoints[0].DomainArn", equalTo(arn))
                .body("VpcEndpoints[0].VpcOptions.EgressEnabled", nullValue());
        post("/vpcEndpoints/update", "{\"VpcEndpointId\":\"" + id + "\","
                + vpcOptions.formatted("VpcOptions", "") + "}").statusCode(200)
                .body("VpcEndpoint.Status", equalTo("UPDATING"));
        get("/vpcEndpoints").statusCode(200).body("VpcEndpointSummaryList.VpcEndpointId", hasItem(id));
        get("/domain/" + DOMAIN + "/vpcEndpoints").statusCode(200)
                .body("VpcEndpointSummaryList.VpcEndpointId", contains(id));
        es().when().delete("/2015-01-01/es/vpcEndpoints/" + id).then().statusCode(200)
                .body("VpcEndpointSummary.VpcEndpointId", equalTo(id));
    }
}

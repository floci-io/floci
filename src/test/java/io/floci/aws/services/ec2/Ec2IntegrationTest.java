package io.floci.aws.services.ec2;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.MatcherAssert;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.zip.GZIPOutputStream;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.everyItem;
import static org.hamcrest.Matchers.greaterThan;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.matchesRegex;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Integration tests for EC2 via the EC2 Query Protocol (form-encoded POST, XML response).
 */
@QuarkusTest
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class Ec2IntegrationTest {

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    /** A second account, which reaches the default account's IPAM pools by id. */
    private static final String WORKLOAD_AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=000000000002/20260205/us-east-1/ec2/aws4_request";
    private static final String IAM_AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/iam/aws4_request";
    private static final String PROFILE_BY_ARN = "my-app-role";
    private static final String PROFILE_BY_NAME = "my-app-profile";
    private static final String LAUNCH_KEY_NAME = "launch-imported-key";

    private static String instanceId;
    private static String vpcId;
    private static String subnetId;
    private static String securityGroupId;
    private static String keyPairId;
    private static String keyPairName;
    private static String importedKeyName;
    private static String igwId;
    private static String routeTableId;
    private static String rtbAssocId;
    private static String allocationId;
    private static String associationId;
    private static String volumeId;
    private static String rootVolumeId;
    private static String networkInterfaceId;
    private static String launchTemplateId;
    private static String instanceWithUserData;
    private static String instanceWithProfile;
    private static String instanceWithProfileName;
    private static final List<String> launchedInstances = new ArrayList<>();
    private static String launchTemplateUserData;
    private static String launchTemplateVersionUserData;
    private static String vpcEndpointId;
    private static String natGatewayId;
    private static String registeredImageId;

    // =========================================================================
    // Default resources
    // =========================================================================

    @Test
    @Order(1)
    void describeDefaultVpc() {
        // Filter to the default VPC rather than assuming it is item[0] of an unfiltered list:
        // DescribeVpcs returns every VPC in the store's iteration order, so a VPC left behind by
        // another test class sharing the in-memory EC2 store could otherwise land at item[0] and
        // flake this assertion (mirrors the approach in describeDefaultSecurityGroup).
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "is-default")
            .formParam("Filter.1.Value.1", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeVpcsResponse.vpcSet.item[0].vpcId", equalTo(Ec2Service.defaultVpcId("us-east-1", "000000000000")))
            .body("DescribeVpcsResponse.vpcSet.item[0].cidrBlock", equalTo("172.31.0.0/16"))
            .body("DescribeVpcsResponse.vpcSet.item[0].isDefault", equalTo("true"));
    }

    @Test
    @Order(2)
    void describeDefaultSubnets() {
        // Assert that default subnets are present rather than relying on position: filtering to
        // vpc-default still returns any non-default subnet another test created there (e.g.
        // ElbV2IntegrationTest), which could otherwise land at item[0] and flake this assertion.
        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", Ec2Service.defaultVpcId("us-east-1", "000000000000"))
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSubnetsResponse.subnetSet.item.findAll { it.defaultForAz == 'true' }.size()",
                greaterThanOrEqualTo(3))
            .body("DescribeSubnetsResponse.subnetSet.item.find { it.defaultForAz == 'true' }.mapPublicIpOnLaunch",
                equalTo("true"));
    }

    @Test
    @Order(3)
    void describeDefaultSecurityGroup() {
        // Filter to the default VPC's default group rather than assuming it is item[0] of an
        // unfiltered list: DescribeSecurityGroups returns groups in the store's iteration order,
        // so any other group in this region (e.g. one left behind by another test class sharing
        // the in-memory EC2 store) could otherwise land at item[0] and flake this assertion.
        given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("Filter.1.Name", "group-name")
            .formParam("Filter.1.Value.1", "default")
            .formParam("Filter.2.Name", "vpc-id")
            .formParam("Filter.2.Value.1", Ec2Service.defaultVpcId("us-east-1", "000000000000"))
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item[0].groupName", equalTo("default"))
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item[0].groupDescription",
                equalTo("default VPC security group"))
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item[0].vpcId", equalTo(Ec2Service.defaultVpcId("us-east-1", "000000000000")));
    }

    // =========================================================================
    // Availability Zones & Regions
    // =========================================================================

    @Test
    @Order(4)
    void describeAvailabilityZones() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.networkBorderGroup",
                    everyItem(equalTo("us-east-1")))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].zoneName",
                    startsWith("us-east-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"eu-west-1", "us-gov-west-1", "cn-north-1"})
    @Order(337)
    void availabilityZoneBorderGroupUsesTheRequestedRegion(String region) {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Version", "2016-11-15")
            .formParam("ZoneName.1", region + "b")
            .header("Authorization", AUTH_HEADER.replace("us-east-1", region))
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(1))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].networkBorderGroup",
                    equalTo(region))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].zoneName",
                    equalTo(region + "b"))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].zoneType",
                    equalTo("availability-zone"));
    }

    // DescribeAvailabilityZones parameter validation and filtering
    @Test
    @Order(5)
    void describeAvailabilityZonesWithZoneName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("ZoneName.1", "us-east-1a")
            .formParam("ZoneName.2", "us-east-1c")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(2))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneName",
                    hasItems("us-east-1a", "us-east-1c"));
    }

    @Test
    @Order(6)
    void describeAvailabilityZonesWithZoneId() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("ZoneId.1", "use1-az1")
            .formParam("ZoneId.2", "use1-az3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(2))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneId",
                    hasItems("use1-az1", "use1-az3"));
    }

    @Test
    @Order(7)
    void describeAvailabilityZonesRejectsUnknownZoneName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("ZoneName.1", "us-east-1aa")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
            .body("Response.Errors.Error.Message", equalTo("Invalid availability zone: [us-east-1aa]"));
    }

    @Test
    @Order(7)
    void describeAvailabilityZonesRejectsUnknownZoneId() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("ZoneId.1", "use1-az99")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(8)
    void describeAvailabilityZonesWithZoneNameAndZoneIdTogether() {
        // Terraform's aws_availability_zone data source sends ZoneIds and ZoneNames together,
        // so the pair is narrowed to their intersection rather than refused.
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("ZoneName.1", "us-east-1a")
            .formParam("ZoneName.2", "us-east-1b")
            .formParam("ZoneId.1", "use1-az1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(1))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].zoneName",
                    equalTo("us-east-1a"));
    }

    @Test
    @Order(9)
    void describeAvailabilityZonesFilterByZoneName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "zone-name")
            .formParam("Filter.1.Value.1", "us-east-1a")
            .formParam("Filter.1.Value.2", "us-east-1b")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(2))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneName",
                    hasItems("us-east-1a", "us-east-1b"));
    }

    @Test
    @Order(10)
    void describeAvailabilityZonesFilterByZoneId() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "zone-id")
            .formParam("Filter.1.Value.1", "use1-az2")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(1))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneId",
                    equalTo("use1-az2"));
    }

    @Test
    @Order(11)
    void describeAvailabilityZonesFilterByState() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "state")
            .formParam("Filter.1.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3));
    }

    @Test
    @Order(12)
    void describeAvailabilityZonesFilterByRegionName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "region-name")
            .formParam("Filter.1.Value.1", "us-east-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3));
    }

    @Test
    @Order(13)
    void describeAvailabilityZonesFilterByZoneType() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "zone-type")
            .formParam("Filter.1.Value.1", "availability-zone")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3));
    }

    @Test
    @Order(14)
    void describeAvailabilityZonesFilterByMessage() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "message")
            .formParam("Filter.1.Value.1", "any")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(0));
    }

    @Test
    @Order(15)
    void describeAvailabilityZonesFilterByOptInStatus() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "opt-in-status")
            .formParam("Filter.1.Value.1", "opt-in-not-required")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].optInStatus",
                    equalTo("opt-in-not-required"));
    }

    @Test
    @Order(16)
    void describeAvailabilityZonesFilterByGroupName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "group-name")
            .formParam("Filter.1.Value.1", "us-east-1-zg-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].groupName",
                    equalTo("us-east-1-zg-1"));
    }

    @Test
    @Order(16)
    void describeAvailabilityZonesFilterByGroupLongName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "group-long-name")
            .formParam("Filter.1.Value.1", "US East (N. Virginia) 1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(3))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item[0].groupLongName",
                    equalTo("US East (N. Virginia) 1"));
    }

    @Test
    @Order(17)
    void describeAvailabilityZonesRejectsInvalidFilterName() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "invalid-filter")
            .formParam("Filter.1.Value.1", "any")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
            .body("Response.Errors.Error.Message",
                    containsString("The filter 'invalid-filter' is invalid"));
    }

    @Test
    @Order(18)
    void describeAvailabilityZonesMultipleFiltersAndSemantics() {
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "zone-name")
            .formParam("Filter.1.Value.1", "us-east-1a")
            .formParam("Filter.1.Value.2", "us-east-1b")
            .formParam("Filter.2.Name", "state")
            .formParam("Filter.2.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(2))
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.zoneName",
                    hasItems("us-east-1a", "us-east-1b"));
    }

    @Test
    @Order(19)
    void describeAvailabilityZonesMultipleSameNameFiltersAndSemantics() {
        // Two zone-name filters - should AND them
        given()
            .formParam("Action", "DescribeAvailabilityZones")
            .formParam("Filter.1.Name", "zone-name")
            .formParam("Filter.1.Value.1", "us-east-1a")
            .formParam("Filter.2.Name", "zone-name")
            .formParam("Filter.2.Value.1", "us-east-1b")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAvailabilityZonesResponse.availabilityZoneInfo.item.size()", equalTo(0));
    }

    @Test
    @Order(20)
    void describeRegions() {
        given()
            .formParam("Action", "DescribeRegions")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeRegionsResponse.regionInfo.item.size()", greaterThan(0));
    }

    @Test
    @Order(6)
    void describeAccountAttributes() {
        given()
            .formParam("Action", "DescribeAccountAttributes")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeAccountAttributesResponse.accountAttributeSet.item[0].attributeName",
                    notNullValue());
    }

    // =========================================================================
    // AMIs
    // =========================================================================

    @Test
    @Order(7)
    void describeImages() {
        given()
            .formParam("Action", "DescribeImages")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeImagesResponse.imagesSet.item.size()", greaterThan(0))
            .body("DescribeImagesResponse.imagesSet.item[0].imageId", startsWith("ami-"));
    }

    @Test
    @Order(8)
    void describeImagesWithCatalogFilters() {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "099720109477")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "ubuntu/images/hvm-ssd/ubuntu-focal-20.04-amd64-server-*")
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", "x86_64")
            .formParam("Filter.3.Name", "state")
            .formParam("Filter.3.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo("ami-0abcdef1234567892"))
            .body("DescribeImagesResponse.imagesSet.item.architecture", equalTo("x86_64"));
    }

    @Test
    @Order(9)
    void synthesizedLookupImageSatisfiesAnInfixWildcardName() {
        // Truncating at the first wildcard produced "unmatched-vendor-20260101", which does not
        // satisfy the pattern the caller asked for.
        String name = given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-vendor-*-20.04-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract().path("DescribeImagesResponse.imagesSet.item.name");

        assertThat(name, startsWith("unmatched-vendor-"));
        assertThat(name, containsString("-20.04-"));
    }

    @Test
    @Order(9)
    void synthesizedLookupImageSatisfiesASingleCharacterWildcard() {
        // ? matches exactly one character in an AWS filter. Leaving it in the synthesized name
        // handed back "unmatched-vendor-?", which the requesting filter does not match once the
        // matcher reads ? as a wildcard rather than a literal.
        String name = given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-vendor-?-single")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract().path("DescribeImagesResponse.imagesSet.item.name");

        assertThat(name, not(containsString("?")));
        assertThat(name, startsWith("unmatched-vendor-"));
        assertThat(name, endsWith("-single"));
        assertEquals("unmatched-vendor-".length() + 1 + "-single".length(), name.length());
    }

    @Test
    @Order(9)
    void synthesizedLookupImageResolvesTheSelfOwnerAlias() {
        // Owner.N takes aliases. Writing "self" through verbatim produced an image owned by the
        // literal string, which no owner scope resolves to, and the guard never re-checked the
        // owner because it only looked at Filter.N.
        String owner = given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "self")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-self-owned-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract().path("DescribeImagesResponse.imagesSet.item.imageOwnerId");

        assertEquals("000000000000", owner);
    }

    /**
     * Owner scope, then the id and alias the synthesized image must report together. A null
     * expectedAlias means AWS reports no alias for that account, so the element is asserted
     * absent from the body rather than compared as a value.
     */
    private void assertSynthesizedOwnership(String ownerScope, String expectedId, String expectedAlias) {
        ExtractableResponse<Response> response = given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", ownerScope)
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-coherence-" + ownerScope + "-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract();

        assertEquals(expectedId, response.path("DescribeImagesResponse.imagesSet.item.imageOwnerId"),
                "imageOwnerId for Owner.1=" + ownerScope);
        if (expectedAlias == null) {
            assertThat("imageOwnerAlias for Owner.1=" + ownerScope,
                    response.asString(), not(containsString("<imageOwnerAlias>")));
        } else {
            assertEquals(expectedAlias,
                    response.path("DescribeImagesResponse.imagesSet.item.imageOwnerAlias").toString(),
                    "imageOwnerAlias for Owner.1=" + ownerScope);
        }
    }

    @Test
    @Order(9)
    void synthesizedOwnershipIsSelfConsistentAcrossOwnerScopes() {
        // Every earlier round here fixed one field and left the one beside it, so this asserts the
        // pair together. An id resolved from the scope with an alias defaulted to amazon reports
        // ownership that contradicts itself.
        assertSynthesizedOwnership("self", "000000000000", null);
        assertSynthesizedOwnership("amazon", "137112412989", "amazon");
        assertSynthesizedOwnership("aws-marketplace", "679593333241", "aws-marketplace");
        assertSynthesizedOwnership("099720109477", "099720109477", "amazon");
        assertSynthesizedOwnership("123456789012", "123456789012", null);
    }

    @Test
    @Order(9)
    void anOwnerAliasFilterAloneStillAgreesWithTheOwnerId() {
        // The mirror of the above. Filtering on the alias with no Owner.N left the id at the
        // Amazon default, so the image reported aws-marketplace beside Amazon's account.
        ExtractableResponse<Response> response = given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-alias-filter-only-*")
            .formParam("Filter.2.Name", "owner-alias")
            .formParam("Filter.2.Value.1", "aws-marketplace")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract();

        assertEquals("679593333241",
                response.path("DescribeImagesResponse.imagesSet.item.imageOwnerId"));
        assertEquals("aws-marketplace",
                response.path("DescribeImagesResponse.imagesSet.item.imageOwnerAlias").toString());
    }

    @Test
    @Order(9)
    void aWildcardBehindAnExactNameValueStillSynthesizes() {
        // A filter's values are an OR. Taking the first value outright picked the exact one, the
        // wildcard check failed, and the lookup got an empty set it could have satisfied.
        String name = given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-exact-name-no-wildcard")
            .formParam("Filter.1.Value.2", "unmatched-second-value-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract().path("DescribeImagesResponse.imagesSet.item.name");

        assertThat(name, startsWith("unmatched-second-value-"));
    }

    @Test
    @Order(9)
    void amazonOwnerScopeFindsTheSeededAmazonLinuxImages() {
        // The catalog matches on its own owner metadata, and the two Amazon Linux entries carried
        // none, so Owner.1=amazon omitted them however the registered-image matcher read the alias.
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "amazon")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("amzn2-ami-hvm"))
            .body(containsString("al2023-ami"));
    }

    @Test
    @Order(9)
    void amazonOwnerScopeFindsCanonicalsUbuntuImages() {
        // Canonical publishes Ubuntu from its own account as a verified partner, under the amazon alias.
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "amazon")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "ubuntu/images/hvm-ssd/ubuntu-jammy-22.04-amd64-server-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo("ami-ubuntu2204"))
            .body("DescribeImagesResponse.imagesSet.item.imageOwnerId", equalTo("099720109477"))
            .body("DescribeImagesResponse.imagesSet.item.imageOwnerAlias", equalTo("amazon"));
    }

    @Test
    @Order(9)
    void synthesizedLookupImageResolvesTheAmazonOwnerAlias() {
        // imageOwnerId is always an account id in AWS. Writing the alias through left the image
        // owned by the literal "amazon", and the owner check accepted it by string equality.
        String owner = given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "amazon")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-amazon-owned-*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .extract().path("DescribeImagesResponse.imagesSet.item.imageOwnerId");

        assertEquals("137112412989", owner);
    }

    @Test
    @Order(9)
    void synthesizedLookupImageIsWithheldFromAnOwnerScopeItCannotSatisfy() {
        // A foreign owner scope cannot be satisfied by anything we synthesize, so the lookup gets
        // the empty result rather than an AMI that contradicts the request.
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "999999999999")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-foreign-owner-*")
            .formParam("Filter.2.Name", "owner-id")
            .formParam("Filter.2.Value.1", "137112412989")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<imageId>")));
    }

    @Test
    @Order(9)
    void synthesizedLookupImageHonorsOtherRequestedFilters() {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-vendor-arm-*")
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", "arm64")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .body("DescribeImagesResponse.imagesSet.item.architecture", equalTo("arm64"));
    }

    @Test
    @Order(9)
    void synthesizedLookupImageIsWithheldWhenItCannotSatisfyTheRequest() {
        // The synthesized description is fixed, so a description filter it cannot meet must yield
        // an empty result rather than an AMI that violates the request.
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "unmatched-vendor-none-*")
            .formParam("Filter.2.Name", "description")
            .formParam("Filter.2.Value.1", "a description no synthesized image carries")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<imageId>")));
    }

    @Test
    @Order(9)
    void describeImagesWithUbuntu2404Arm64Filters() {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "099720109477")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "ubuntu/images/hvm-ssd-gp3/ubuntu-noble-24.04-arm64-server-*")
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", "arm64")
            .formParam("Filter.3.Name", "state")
            .formParam("Filter.3.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(2))
            .body("DescribeImagesResponse.imagesSet.item.imageId",
                    containsInAnyOrder("ami-ubuntu2404-arm64", "ami-ubuntu2404-cloud-arm64"))
            .body("DescribeImagesResponse.imagesSet.item.architecture", everyItem(equalTo("arm64")));
    }

    @ParameterizedTest
    @Order(9)
    @CsvSource({
        "arm64, arm64, ami-ubuntu2604-arm64",
        "x86_64, amd64, ami-ubuntu2604-amd64"
    })
    void describeImagesFindsUbuntu2604ByCanonicalNamePattern(String arch, String pa, String imageId) {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "099720109477")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "ubuntu/images/hvm-ssd-gp3/ubuntu-resolute-26.04-" + pa + "-server-*")
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", arch)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo(imageId));
    }

    @ParameterizedTest
    @Order(9)
    @CsvSource({
        "679593333241, openSUSE-Leap-16-0-*, ami-opensuse-leap160",
        "679593333241, suse-sles-15-sp6-byos-v*-hvm-ssd-x86_64, ami-sles15sp6-byos",
        "013907871322, suse-sles-15-sp6-v*-hvm-ssd-x86_64, ami-sles15sp6",
        "792107900819, Rocky-9-EC2-Base-9*, ami-rocky9",
        "309956199498, RHEL-9.5.0_HVM-*, ami-rhel9"
    })
    void describeImagesFindsSuseAndRedHatFamilyImagesByOwnerAndName(String owner, String name, String imageId) {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", owner)
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", name)
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", "x86_64")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo(imageId))
            .body("DescribeImagesResponse.imagesSet.item.imageOwnerId", equalTo(owner));
    }

    @Test
    @Order(9)
    void describeImagesWithAl2023Arm64Filters() {
        given()
            .formParam("Action", "DescribeImages")
            .formParam("Owner.1", "amazon")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", "al2023-ami-2023.*-arm64")
            .formParam("Filter.2.Name", "architecture")
            .formParam("Filter.2.Value.1", "arm64")
            .formParam("Filter.3.Name", "state")
            .formParam("Filter.3.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeImagesResponse.imagesSet.item.size()", equalTo(1))
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo("ami-amazonlinux2023-arm64"))
            .body("DescribeImagesResponse.imagesSet.item.architecture", equalTo("arm64"))
            .body("DescribeImagesResponse.imagesSet.item.name",
                    equalTo("al2023-ami-2023.0.20230315.0-kernel-6.1-arm64"));
    }

    @Test
    // Runs after the DescribeNetworkInterfaces pagination tests at @Order(92), like the
    // metadata test below. Terminating the source instance is not enough on its own:
    // TerminateInstances flips the state to shutting-down synchronously and only reaches
    // terminated on a background task, and describeNetworkInterfaces filters on terminated.
    @Order(322)
    void createImageFromInstanceReturnsDescribableAmi() {
        String imgInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-createimage-src")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        // Per-invocation image name: CreateImage rejects a duplicate AMI name, and this image is
        // never deregistered, so a fixed literal would collide with a leftover from an earlier
        // pass through this class in the same JVM.
        String imageName = "created-from-instance-" + UUID.randomUUID().toString().substring(0, 8);
        String amiId = given()
            .formParam("Action", "CreateImage")
            .formParam("InstanceId", imgInstanceId)
            .formParam("Name", imageName)
            .formParam("Description", "CreateImage test")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("CreateImageResponse.imageId", startsWith("ami-"))
            .extract().path("CreateImageResponse.imageId");

        given()
            .formParam("Action", "DescribeImages")
            .formParam("ImageId.1", amiId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.name", equalTo(imageName));

        // The source instance is terminated here rather than left running: the
        // DescribeNetworkInterfaces pagination tests at @Order(92) assert that the
        // final page carries no nextToken, which an extra live ENI would break.
        given()
            .formParam("Action", "TerminateInstances")
            .formParam("InstanceId.1", imgInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    // Runs last: it launches two extra instances, and the DescribeNetworkInterfaces
    // pagination tests at @Order(92) assert on exact ENI counts.
    @Order(321)
    void createImageInheritsTheSourceImageMetadata() {
        // An arm64 source: a created AMI that reported the registerImage defaults would come
        // back x86_64 here, which is the whole point of the assertion.
        String armInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-ubuntu2404-arm64")
            .formParam("InstanceType", "t4g.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        // Per-invocation image name: CreateImage rejects a duplicate AMI name, and this image is
        // never deregistered, so a fixed literal would collide with a leftover from an earlier
        // pass through this class in the same JVM.
        String imageName = "created-from-arm-instance-" + UUID.randomUUID().toString().substring(0, 8);
        String amiId = given()
            .formParam("Action", "CreateImage")
            .formParam("InstanceId", armInstanceId)
            .formParam("Name", imageName)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateImageResponse.imageId");

        given()
            .formParam("Action", "DescribeImages")
            .formParam("ImageId.1", amiId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeImagesResponse.imagesSet.item.architecture", equalTo("arm64"));

        // The created AMI is launchable, not just describable.
        given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", amiId)
            .formParam("InstanceType", "t4g.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.imageId", equalTo(amiId));
    }

    @Test
    @Order(10)
    void createImageRequiresExistingInstance() {
        given()
            .formParam("Action", "CreateImage")
            .formParam("InstanceId", "i-doesnotexist12345")
            .formParam("Name", "should-not-exist")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400);
    }

    @Test
    @Order(10)
    void registerImageCreatesDescribableImageWithSnapshotMapping() {
        // Per-invocation image name: RegisterImage rejects a duplicate AMI name, and this image
        // is never deregistered, so a fixed literal would collide with a leftover from an
        // earlier pass through this class in the same JVM.
        String imageName = "test-image-" + UUID.randomUUID().toString().substring(0, 8);
        registeredImageId = given()
            .formParam("Action", "RegisterImage")
            .formParam("Name", imageName)
            .formParam("Description", "test image")
            .formParam("Architecture", "x86_64")
            .formParam("RootDeviceName", "/dev/sda1")
            .formParam("BlockDeviceMapping.1.DeviceName", "/dev/sda1")
            .formParam("BlockDeviceMapping.1.Ebs.SnapshotId", "snap-1234567890abcdef0")
            .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "8")
            .formParam("BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("RegisterImageResponse.imageId", startsWith("ami-"))
            .extract().path("RegisterImageResponse.imageId");

        given()
            .formParam("Action", "DescribeImages")
            .formParam("Filter.1.Name", "name")
            .formParam("Filter.1.Value.1", imageName)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeImagesResponse.imagesSet.item.imageId", equalTo(registeredImageId))
            .body("DescribeImagesResponse.imagesSet.item.blockDeviceMapping.item.ebs.snapshotId",
                    equalTo("snap-1234567890abcdef0"));
    }

    @Test
    @Order(11)
    void describeSnapshotsReturnsRegisteredImageSnapshot() {
        given()
            .formParam("Action", "DescribeSnapshots")
            .formParam("SnapshotId.1", "snap-1234567890abcdef0")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSnapshotsResponse.snapshotSet.item.snapshotId", equalTo("snap-1234567890abcdef0"))
            .body("DescribeSnapshotsResponse.snapshotSet.item.status", equalTo("completed"))
            .body("DescribeSnapshotsResponse.snapshotSet.item.volumeSize", equalTo("8"));
    }

    @Test
    @Order(12)
    void describeSnapshotsAcceptsOwnerIdParameter() {
        given()
            .formParam("Action", "DescribeSnapshots")
            .formParam("SnapshotId.1", "snap-1234567890abcdef0")
            .formParam("OwnerId.1", "self")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSnapshotsResponse.snapshotSet.item.snapshotId", equalTo("snap-1234567890abcdef0"));
    }

    @Test
    @Order(13)
    void describeSnapshotsAcceptsOwnerIdsParameter() {
        given()
            .formParam("Action", "DescribeSnapshots")
            .formParam("SnapshotId.1", "snap-1234567890abcdef0")
            .formParam("OwnerIds.1", "000000000000")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSnapshotsResponse.snapshotSet.item.snapshotId", equalTo("snap-1234567890abcdef0"));
    }

    @Test
    @Order(14)
    void registerImageRejectsInvalidBlockDeviceVolumeSize() {
        given()
            .formParam("Action", "RegisterImage")
            .formParam("Name", "bad-volume-size-image")
            .formParam("BlockDeviceMapping.1.DeviceName", "/dev/sda1")
            .formParam("BlockDeviceMapping.1.Ebs.VolumeSize", "large")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(15)
    void registerImageRejectsInvalidBlockDeviceBoolean() {
        given()
            .formParam("Action", "RegisterImage")
            .formParam("Name", "bad-boolean-image")
            .formParam("BlockDeviceMapping.1.DeviceName", "/dev/sda1")
            .formParam("BlockDeviceMapping.1.Ebs.Encrypted", "sometimes")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(16)
    void registerImageRejectsBlockDeviceMappingWithoutDeviceName() {
        given()
            .formParam("Action", "RegisterImage")
            .formParam("Name", "missing-device-image")
            .formParam("BlockDeviceMapping.1.Ebs.SnapshotId", "snap-missing-device")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(17)
    void describeInstanceTypes() {
        given()
            .formParam("Action", "DescribeInstanceTypes")
            .formParam("InstanceType.1", "m6gd.2xlarge")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceType", equalTo("m6gd.2xlarge"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceStorageSupported", equalTo("true"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceStorageInfo.totalSizeInGB", equalTo("474"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.encryptionInTransitSupported",
                    equalTo("false"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.defaultNetworkCardIndex",
                    equalTo("0"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.ipv4AddressesPerInterface",
                    equalTo("15"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.networkCards.item.networkCardIndex",
                    equalTo("0"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.networkCards.item.maximumNetworkInterfaces",
                    equalTo("4"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.processorInfo.supportedArchitectures.item",
                    equalTo("arm64"));
    }

    @Test
    @Order(18)
    void describeLargeGravitonInstanceTypes() {
        given()
            .formParam("Action", "DescribeInstanceTypes")
            .formParam("InstanceType.1", "m6gd.large")
            .formParam("InstanceType.2", "m7gd.large")
            .formParam("InstanceType.3", "m8gd.large")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.size()", equalTo(3))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceType",
                    containsInAnyOrder("m6gd.large", "m7gd.large", "m8gd.large"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.vCpuInfo.defaultVCpus",
                    everyItem(equalTo("2")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.memoryInfo.sizeInMiB",
                    everyItem(equalTo("8192")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceStorageSupported",
                    everyItem(equalTo("true")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceStorageInfo.totalSizeInGB",
                    everyItem(equalTo("118")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.encryptionInTransitSupported",
                    everyItem(equalTo("false")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.defaultNetworkCardIndex",
                    everyItem(equalTo("0")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.ipv4AddressesPerInterface",
                    everyItem(equalTo("10")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.networkCards.item.networkCardIndex",
                    everyItem(equalTo("0")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.networkInfo.networkCards.item.maximumNetworkInterfaces",
                    everyItem(equalTo("3")))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.processorInfo.supportedArchitectures.item",
                    everyItem(equalTo("arm64")));
    }

    @Test
    void describeEbsOnlyGravitonInstanceType() {
        given()
            .formParam("Action", "DescribeInstanceTypes")
            .formParam("InstanceType.1", "m6g.large")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.size()", equalTo(1))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.vCpuInfo.defaultVCpus", equalTo("2"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.memoryInfo.sizeInMiB", equalTo("8192"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.processorInfo.supportedArchitectures.item",
                    equalTo("arm64"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.instanceStorageSupported", equalTo("false"));
    }

    @Test
    void describeEbsOnlyGravitonOfferingsWithLocationFilters() {
        for (String zone : List.of("us-east-1a", "us-east-1b", "us-east-1c")) {
            given()
                .formParam("Action", "DescribeInstanceTypeOfferings")
                .formParam("LocationType", "availability-zone")
                .formParam("Filter.1.Name", "location")
                .formParam("Filter.1.Value.1", zone)
                .formParam("MaxResults", "1000")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.instanceType",
                        hasItems("m6g.large", "m5.large"))
                .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.location", everyItem(equalTo(zone)));
        }
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "region")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "m6g.large")
            .formParam("Filter.2.Name", "location")
            .formParam("Filter.2.Value.1", "us-east-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(1))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.instanceType", equalTo("m6g.large"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.location", equalTo("us-east-1"));
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "availability-zone")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "m6g.large")
            .formParam("Filter.2.Name", "location")
            .formParam("Filter.2.Value.1", "other-zone")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(0));
    }

    @Test
    @Order(19)
    void describeInstanceTypeOfferings() {
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "availability-zone")
            .formParam("InstanceType.1", "m5.large")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "m5.large")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(3))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item[0].instanceType",
                    equalTo("m5.large"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item[0].location",
                    startsWith("us-east-1"));
    }

    @Test
    @Order(20)
    void describeArmInstanceTypeOfferingByRegion() {
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "region")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "t4g.medium")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item[0].instanceType",
                    equalTo("t4g.medium"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item[0].locationType",
                    equalTo("region"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item[0].location",
                    equalTo("us-east-1"));
    }

    @Test
    @Order(21)
    void describeModernGravitonInstanceTypeOfferingsByRegion() {
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "region")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "m8gd.2xlarge")
            .formParam("Filter.1.Value.2", "m7gd.2xlarge")
            .formParam("Filter.1.Value.3", "m6gd.2xlarge")
            .formParam("Filter.1.Value.4", "m8gd.medium")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(4))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.instanceType",
                    containsInAnyOrder("m8gd.2xlarge", "m7gd.2xlarge", "m6gd.2xlarge", "m8gd.medium"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.locationType",
                    everyItem(equalTo("region")))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.location",
                    everyItem(equalTo("us-east-1")));
    }

    @Test
    @Order(22)
    void describeLargeGravitonInstanceTypeOfferingsByRegion() {
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "region")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "m6gd.large")
            .formParam("Filter.1.Value.2", "m7gd.large")
            .formParam("Filter.1.Value.3", "m8gd.large")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(3))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.instanceType",
                    containsInAnyOrder("m6gd.large", "m7gd.large", "m8gd.large"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.locationType",
                    everyItem(equalTo("region")))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.location",
                    everyItem(equalTo("us-east-1")));
    }

    @Test
    @Order(22)
    void describeNanoInstanceTypeOfferingsInEveryAvailabilityZone() {
        // terratest's GetRecommendedInstanceType picks the first type offered in every AZ.
        given()
            .formParam("Action", "DescribeInstanceTypeOfferings")
            .formParam("LocationType", "availability-zone")
            .formParam("Filter.1.Name", "instance-type")
            .formParam("Filter.1.Value.1", "t2.nano")
            .formParam("Filter.1.Value.2", "t3.nano")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.size()", equalTo(6))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.findAll { it.instanceType == 't2.nano' }.location",
                    containsInAnyOrder("us-east-1a", "us-east-1b", "us-east-1c"))
            .body("DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item.findAll { it.instanceType == 't3.nano' }.location",
                    containsInAnyOrder("us-east-1a", "us-east-1b", "us-east-1c"));
    }

    @Test
    @Order(22)
    void describeSmallBurstableInstanceTypes() {
        given()
            .formParam("Action", "DescribeInstanceTypes")
            .formParam("InstanceType.1", "t3a.nano")
            .formParam("InstanceType.2", "t2.small")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.size()", equalTo(2))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.find { it.instanceType == 't3a.nano' }.vCpuInfo.defaultVCpus",
                    equalTo("2"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.find { it.instanceType == 't3a.nano' }.memoryInfo.sizeInMiB",
                    equalTo("512"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.find { it.instanceType == 't2.small' }.vCpuInfo.defaultVCpus",
                    equalTo("1"))
            .body("DescribeInstanceTypesResponse.instanceTypeSet.item.find { it.instanceType == 't2.small' }.memoryInfo.sizeInMiB",
                    equalTo("2048"));
    }

    // =========================================================================
    // VPCs
    // =========================================================================

    @Test
    @Order(10)
    void createVpc() {
        vpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.0.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("CreateVpcResponse.vpc.cidrBlock", equalTo("10.0.0.0/16"))
            .body("CreateVpcResponse.vpc.state", equalTo("available"))
            .extract().path("CreateVpcResponse.vpc.vpcId");
    }

    @Test
    @Order(11)
    void describeVpcById() {
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("VpcId.1", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.vpcId", equalTo(vpcId));
    }

    @Test
    @Order(323)
    void describeVpnGatewaysReturnsEmptySetAndNotFoundError() {
        given()
            .formParam("Action", "DescribeVpnGateways")
            .formParam("Filter.1.Name", "attachment.vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpnGatewaysResponse.vpnGatewaySet.item.size()", equalTo(0));

        given()
            .formParam("Action", "DescribeVpnGateways")
            .formParam("Filter.1.Name", "tag-value")
            .formParam("Filter.1.Value.1", "TeamA")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpnGatewaysResponse.vpnGatewaySet.item.size()", equalTo(0));

        given()
            .formParam("Action", "DescribeVpnGateways")
            .formParam("VpnGatewayId.1", "vgw-0123456789abcdef0")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidVpnGatewayID.NotFound"))
            .body("Response.Errors.Error.Message",
                    equalTo("The vpnGateway ID 'vgw-0123456789abcdef0' does not exist"));
    }

    @Test
    @Order(324)
    void describeEgressOnlyInternetGatewaysReturnsEmptySet() {
        given()
            .formParam("Action", "DescribeEgressOnlyInternetGateways")
            .formParam("Filter.1.Name", "tag:Owner")
            .formParam("Filter.1.Value.1", "TeamA")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeEgressOnlyInternetGatewaysResponse.egressOnlyInternetGatewaySet.item.size()",
                    equalTo(0));

        given()
            .formParam("Action", "DescribeEgressOnlyInternetGateways")
            .formParam("Filter.1.Name", "tag-value")
            .formParam("Filter.1.Value.1", "TeamA")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeEgressOnlyInternetGatewaysResponse.egressOnlyInternetGatewaySet.item.size()",
                    equalTo(0));

        given()
            .formParam("Action", "DescribeEgressOnlyInternetGateways")
            .formParam("Filter.1.Name", "attachment.vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeEgressOnlyInternetGatewaysResponse.egressOnlyInternetGatewaySet.item.size()",
                    equalTo(0));

        given()
            .formParam("Action", "DescribeEgressOnlyInternetGateways")
            .formParam("Filter.1.Name", "unsupported")
            .formParam("Filter.1.Value.1", "value")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
            .body("Response.Errors.Error.Message",
                    equalTo("The filter 'unsupported' is invalid"));

        given()
            .formParam("Action", "DescribeEgressOnlyInternetGateways")
            .formParam("EgressOnlyInternetGatewayId.1", "eigw-0123456789abcdef0")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeEgressOnlyInternetGatewaysResponse.egressOnlyInternetGatewaySet.item.size()",
                    equalTo(0));
    }

    @Test
    @Order(325)
    void emptyNetworkDiscoveryValidatesPaginationBeforeReturningResults() {
        String action = "DescribeEgressOnlyInternetGateways";
        int maximum = 255;
        for (String maxResults : List.of("5", Integer.toString(maximum))) {
            given()
                .formParam("Action", action)
                .formParam("MaxResults", maxResults)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(not(containsString("<nextToken>")));
        }

        for (String maxResults : List.of("4", Integer.toString(maximum + 1))) {
            given()
                .formParam("Action", action)
                .formParam("MaxResults", maxResults)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidMaxResults"));
        }
        given()
            .formParam("Action", action)
            .formParam("MaxResults", "not-a-number")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
            .body("Response.Errors.Error.Message", equalTo("Invalid integer value not-a-number"));

        given()
            .formParam("Action", action)
            .formParam("NextToken", "arbitrary-token")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(12)
    void modifyVpcAttribute() {
        // The DNS resolution and DNS hostnames attributes cannot be changed in the same request.
        given()
            .formParam("Action", "ModifyVpcAttribute")
            .formParam("VpcId", vpcId)
            .formParam("EnableDnsSupport.Value", "false")
            .formParam("EnableDnsHostnames.Value", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"));

        given()
            .formParam("Action", "ModifyVpcAttribute")
            .formParam("VpcId", vpcId)
            .formParam("EnableDnsSupport.Value", "false")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(13)
    void describeVpcAttribute() {
        given()
            .formParam("Action", "DescribeVpcAttribute")
            .formParam("VpcId", vpcId)
            .formParam("Attribute", "enableDnsSupport")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcAttributeResponse.vpcId", equalTo(vpcId))
            .body("DescribeVpcAttributeResponse.enableDnsSupport.value", equalTo("false"));
    }

    @Test
    @Order(14)
    void describeCreatedVpcDefaultSecurityGroup() {
        given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", "group-name")
            .formParam("Filter.2.Value.1", "default")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.groupName", equalTo("default"))
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.vpcId", equalTo(vpcId));
    }

    @Test
    @Order(15)
    void describeCreatedVpcMainRouteTable() {
        given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .formParam("Filter.2.Name", "association.main")
            .formParam("Filter.2.Value.1", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeRouteTablesResponse.routeTableSet.item.vpcId", equalTo(vpcId))
            .body(containsString("<main>true</main>"));
    }

    @Test
    @Order(16)
    void describeVpcEndpointServices() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(15)
    void describeNatGatewaysInitiallyEmpty() {
        given()
            .formParam("Action", "DescribeNatGateways")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNatGatewaysResponse.natGatewaySet.item.size()", equalTo(0));
    }

    // =========================================================================
    // Subnets
    // =========================================================================

    @Test
    @Order(20)
    void createSubnet() {
        subnetId = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.0.1.0/24")
            .formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateSubnetResponse.subnet.vpcId", equalTo(vpcId))
            .body("CreateSubnetResponse.subnet.cidrBlock", equalTo("10.0.1.0/24"))
            .extract().path("CreateSubnetResponse.subnet.subnetId");
    }

    @Test
    @Order(20)
    void createSubnetWithoutVpcIdReturnsMissingParameter() {
        given()
            .formParam("Action", "CreateSubnet")
            .formParam("CidrBlock", "10.0.2.0/24")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("MissingParameter"))
            .body("Response.Errors.Error.Message", equalTo("The request must contain the parameter VpcId"));
    }

    @Test
    @Order(20)
    void createSubnetWithBlankVpcIdReturnsMissingParameter() {
        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", "   ")
            .formParam("CidrBlock", "10.0.2.0/24")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("MissingParameter"))
            .body("Response.Errors.Error.Message", equalTo("The request must contain the parameter VpcId"));
    }

    @Test
    @Order(21)
    void createSubnetWithConflictingCidrReturnsInvalidSubnetConflict() {
        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpcId)
            .formParam("CidrBlock", "10.0.1.128/25")
            .formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidSubnet.Conflict"))
            .body("Response.Errors.Error.Message",
                    equalTo("The CIDR '10.0.1.128/25' conflicts with another subnet"));
    }

    @Test
    @Order(21)
    void describeSubnetById() {
        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("SubnetId.1", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSubnetsResponse.subnetSet.item.subnetId", equalTo(subnetId));
    }

    @Test
    @Order(23)
    void describeSubnetsByCidrBlockFilter() {
        String isolatedVpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.10.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        String firstSubnetId = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", isolatedVpcId)
            .formParam("CidrBlock", "10.10.1.0/24")
            .formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", isolatedVpcId)
            .formParam("CidrBlock", "10.10.2.0/24")
            .formParam("AvailabilityZone", "us-east-1b")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", isolatedVpcId)
            .formParam("Filter.2.Name", "cidr-block")
            .formParam("Filter.2.Value.1", "10.10.1.0/24")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSubnetsResponse.subnetSet.item.subnetId", equalTo(firstSubnetId))
            .body("DescribeSubnetsResponse.subnetSet.item.cidrBlock", equalTo("10.10.1.0/24"));
    }

    @Test
    @Order(24)
    void describeInstancesByAvailabilityZoneFilter() {
        String isolatedVpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.11.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        String subnetA = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", isolatedVpcId)
            .formParam("CidrBlock", "10.11.1.0/24")
            .formParam("AvailabilityZone", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        String subnetB = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", isolatedVpcId)
            .formParam("CidrBlock", "10.11.2.0/24")
            .formParam("AvailabilityZone", "us-east-1b")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        String sgId = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "az-filter-test-sg")
            .formParam("GroupDescription", "AZ filter test")
            .formParam("VpcId", isolatedVpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");

        String instanceA = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("SubnetId", subnetA)
            .formParam("SecurityGroupId.1", sgId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("SubnetId", subnetB)
            .formParam("SecurityGroupId.1", sgId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DescribeInstances")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", isolatedVpcId)
            .formParam("Filter.2.Name", "availability-zone")
            .formParam("Filter.2.Value.1", "us-east-1a")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId", equalTo(instanceA))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.placement.availabilityZone",
                    equalTo("us-east-1a"));
    }

    @Test
    @Order(21)
    void createSubnetHasAssignIpv6AddressOnCreation() {
        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("SubnetId.1", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSubnetsResponse.subnetSet.item.assignIpv6AddressOnCreation", equalTo("false"))
            .body("DescribeSubnetsResponse.subnetSet.item.enableDns64", equalTo("false"))
            .body("DescribeSubnetsResponse.subnetSet.item.mapCustomerOwnedIpOnLaunch", equalTo("false"));
    }

    @Test
    @Order(22)
    void modifySubnetAttribute() {
        given()
            .formParam("Action", "ModifySubnetAttribute")
            .formParam("SubnetId", subnetId)
            .formParam("MapPublicIpOnLaunch.Value", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // =========================================================================
    // Security Groups
    // =========================================================================

    @Test
    @Order(30)
    void createSecurityGroup() {
        securityGroupId = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "test-sg")
            .formParam("GroupDescription", "Test SG")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateSecurityGroupResponse.groupId", startsWith("sg-"))
            .extract().path("CreateSecurityGroupResponse.groupId");
    }

    @Test
    void createSecurityGroupMissingGroupName() {
        given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupDescription", "Test security group")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("MissingParameter"))
            .body(containsString("GroupName"));
    }

    @Test
    void createSecurityGroupMissingDescription() {
        given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "test-security-group")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body(containsString("MissingParameter"))
            .body(containsString("GroupDescription"));
    }

    @Test
    @Order(31)
    void authorizeSecurityGroupIngress() {
        given()
            .formParam("Action", "AuthorizeSecurityGroupIngress")
            .formParam("GroupId", securityGroupId)
            .formParam("IpPermissions.1.IpProtocol", "tcp")
            .formParam("IpPermissions.1.FromPort", "22")
            .formParam("IpPermissions.1.ToPort", "22")
            .formParam("IpPermissions.1.IpRanges.1.CidrIp", "0.0.0.0/0")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(32)
    void describeSecurityGroupById() {
        given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("GroupId.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.groupId", equalTo(securityGroupId))
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.ipPermissions.item[0].fromPort",
                    equalTo("22"));
    }

    @Test
    @Order(33)
    void authorizeSecurityGroupEgress() {
        given()
            .formParam("Action", "AuthorizeSecurityGroupEgress")
            .formParam("GroupId", securityGroupId)
            .formParam("IpPermissions.1.IpProtocol", "tcp")
            .formParam("IpPermissions.1.FromPort", "443")
            .formParam("IpPermissions.1.ToPort", "443")
            .formParam("IpPermissions.1.IpRanges.1.CidrIp", "0.0.0.0/0")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(34)
    void describeSecurityGroupRulesReturnsDefaultEgress() {
        // Issue #1093: default egress rule must be visible via DescribeSecurityGroupRules
        // immediately after CreateSecurityGroup. Terraform relies on this.
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("Filter.1.Name", "group-id")
            .formParam("Filter.1.Value.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            // Exactly the default egress-all rule plus the authorized ingress (ssh/22) and egress
            // (tcp/443) rules. Exact, not "at least": each permission carries a single source, so a
            // fan-out that double-emitted would still satisfy a lower bound.
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.size()",
                    equalTo(3))
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.groupId",
                    everyItem(equalTo(securityGroupId)));
    }

    @Test
    @Order(35)
    void describeSecurityGroupRulesIncludesIngressRule() {
        // Verify authorized ingress rule (tcp/22) is present in the rules list
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("Filter.1.Name", "group-id")
            .formParam("Filter.1.Value.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<fromPort>22</fromPort>"))
            .body(containsString("<ipProtocol>tcp</ipProtocol>"))
            .body(containsString("<cidrIpv4>0.0.0.0/0</cidrIpv4>"));
    }

    @Test
    @Order(36)
    void describeSecurityGroupRulesDefaultVpcEgressVisible() {
        // Issue #1093: default VPC security group must also have its egress rule visible
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("Filter.1.Name", "group-id")
            .formParam("Filter.1.Value.1", Ec2Service.defaultSecurityGroupId("us-east-1", "000000000000"))
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.size()",
                    greaterThanOrEqualTo(1))
            .body(containsString("<isEgress>true</isEgress>"))
            .body(containsString("<ipProtocol>-1</ipProtocol>"));
    }

    @Test
    @Order(37)
    void describeSecurityGroupsFiltersByDescription() {
        // Issue #150: DescribeSecurityGroups' "description" filter (a real, AWS-documented
        // filter) must actually narrow the result set to groups whose description matches
        // the given value, not merely accept the filter name and return every group
        // unconditionally. A permissive no-op would still pass a check that only asserts
        // "my group is somewhere in the results", so this asserts an exact result set for
        // both a matching and (crucially) a non-matching value: the negative case is what a
        // no-op filter fails, since it has no way to return fewer groups than an unfiltered
        // call would.
        //
        // Self-contained (own VPC, not the class's shared `vpcId`/`securityGroupId`): this
        // lets the test run in isolation (`-Dtest=...#describeSecurityGroupsFiltersByDescription`)
        // without depending on createVpc/createSecurityGroup at @Order(10)/@Order(30) having
        // already populated those static fields, and it is how this test was proven
        // load-bearing against the unfixed code.
        String testVpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.99.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        String targetGroupId = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "description-filter-target")
            .formParam("GroupDescription", "A security group")
            .formParam("VpcId", testVpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");

        String decoyGroupId = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "description-filter-decoy")
            .formParam("GroupDescription", "A totally different description")
            .formParam("VpcId", testVpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");

        // Positive case: filtering by the exact description of `targetGroupId` returns
        // exactly that one group out of the three now in this VPC (its own default group,
        // the decoy, and the target) - not the decoy, and not the default group.
        given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", testVpcId)
            .formParam("Filter.2.Name", "description")
            .formParam("Filter.2.Value.1", "A security group")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.size()", equalTo(1))
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.groupId",
                    equalTo(targetGroupId));

        // Negative case: a description value that cannot match anything in the store must
        // return zero groups. An unimplemented filter (falling through to a "default ->
        // true" arm) gets exactly this case wrong: it returns every group in the vpc
        // regardless of the value asked for, including one guaranteed not to match anything.
        given()
            .formParam("Action", "DescribeSecurityGroups")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", testVpcId)
            .formParam("Filter.2.Name", "description")
            .formParam("Filter.2.Value.1", "nonexistent-string-xyz")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupsResponse.securityGroupInfo.item.size()", equalTo(0));

        given()
            .formParam("Action", "DeleteSecurityGroup")
            .formParam("GroupId", targetGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DeleteSecurityGroup")
            .formParam("GroupId", decoyGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", testVpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(38)
    void describeAddressesFiltersByTagAndPublicIp() {
        // Issue #151: Ec2Service.describeAddresses took a `filters` parameter and never
        // referenced it anywhere in its body - not a missing case in a switch (like #150,
        // #152, #153) but the whole parameter dropped before any filtering could happen. This
        // asserts both halves of the fix: the generic "tag:" family (which needed nothing but
        // the parameter actually reaching matchesFilters()) and a resource-specific field
        // filter this fix adds ("public-ip"), each with its positive and negative case. A
        // no-op filter cannot produce the negative case - it has no way to return fewer
        // addresses than an unfiltered call would.
        //
        // Self-contained: allocates and releases its own two addresses rather than touching
        // the class's shared `allocationId` static field, and scopes every query with a
        // per-test tag so pre-existing addresses from other tests can't change the counts.
        String suiteTag = "eip-filter-suite-151";

        String targetAllocationId = given()
            .formParam("Action", "AllocateAddress")
            .formParam("Domain", "vpc")
            .formParam("TagSpecification.1.ResourceType", "elastic-ip")
            .formParam("TagSpecification.1.Tag.1.Key", "Role")
            .formParam("TagSpecification.1.Tag.1.Value", "target")
            .formParam("TagSpecification.1.Tag.2.Key", "Suite")
            .formParam("TagSpecification.1.Tag.2.Value", suiteTag)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("AllocateAddressResponse.allocationId");

        String targetPublicIp = given()
            .formParam("Action", "DescribeAddresses")
            .formParam("AllocationId.1", targetAllocationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("DescribeAddressesResponse.addressesSet.item.publicIp");

        String decoyAllocationId = given()
            .formParam("Action", "AllocateAddress")
            .formParam("Domain", "vpc")
            .formParam("TagSpecification.1.ResourceType", "elastic-ip")
            .formParam("TagSpecification.1.Tag.1.Key", "Role")
            .formParam("TagSpecification.1.Tag.1.Value", "decoy")
            .formParam("TagSpecification.1.Tag.2.Key", "Suite")
            .formParam("TagSpecification.1.Tag.2.Value", suiteTag)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("AllocateAddressResponse.allocationId");

        // Positive, tag: family: narrowed to this suite (Suite=<suiteTag>), then further
        // narrowed to Role=target, returns exactly the target address.
        given()
            .formParam("Action", "DescribeAddresses")
            .formParam("Filter.1.Name", "tag:Suite")
            .formParam("Filter.1.Value.1", suiteTag)
            .formParam("Filter.2.Name", "tag:Role")
            .formParam("Filter.2.Value.1", "target")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAddressesResponse.addressesSet.item.size()", equalTo(1))
            .body("DescribeAddressesResponse.addressesSet.item.allocationId", equalTo(targetAllocationId));

        // Negative, tag: family: a Role value that cannot match anything in this suite must
        // return zero addresses, not both of them (or all addresses in the account, which is
        // what the unpatched code returned regardless of any filter).
        given()
            .formParam("Action", "DescribeAddresses")
            .formParam("Filter.1.Name", "tag:Suite")
            .formParam("Filter.1.Value.1", suiteTag)
            .formParam("Filter.2.Name", "tag:Role")
            .formParam("Filter.2.Value.1", "nonexistent-role-xyz")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAddressesResponse.addressesSet.item.size()", equalTo(0));

        // Positive, resource-specific field filter: "public-ip" narrows to exactly the
        // address with that public IP.
        given()
            .formParam("Action", "DescribeAddresses")
            .formParam("Filter.1.Name", "tag:Suite")
            .formParam("Filter.1.Value.1", suiteTag)
            .formParam("Filter.2.Name", "public-ip")
            .formParam("Filter.2.Value.1", targetPublicIp)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAddressesResponse.addressesSet.item.size()", equalTo(1))
            .body("DescribeAddressesResponse.addressesSet.item.allocationId", equalTo(targetAllocationId));

        // Negative, resource-specific field filter: floci allocates Elastic IPs only from
        // 203.0.113.0/24 (Ec2Service.allocateAddress), so an RFC 5737 TEST-NET-2 address is
        // guaranteed not to match anything this test (or any other) could have allocated.
        given()
            .formParam("Action", "DescribeAddresses")
            .formParam("Filter.1.Name", "tag:Suite")
            .formParam("Filter.1.Value.1", suiteTag)
            .formParam("Filter.2.Name", "public-ip")
            .formParam("Filter.2.Value.1", "198.51.100.99")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAddressesResponse.addressesSet.item.size()", equalTo(0));

        given()
            .formParam("Action", "ReleaseAddress")
            .formParam("AllocationId", targetAllocationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "ReleaseAddress")
            .formParam("AllocationId", decoyAllocationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(38)
    void describeInstancesFiltersByImageId() {
        // Issue #152: DescribeInstances' "image-id" filter (a real, AWS-documented filter -
        // "The ID of the image used to launch the instance") fell through matchesFilter's
        // Instance arm's `default -> true`, so it matched every instance in the region
        // regardless of the AMI it was launched from. Same shape as #150: positive case plus
        // the negative case a permissive no-op filter cannot pass.
        //
        // Self-contained: launches its own two instances with made-up ImageIds unique to this
        // test (so no other fixture's instances can be mistaken for a match) and terminates
        // both at the end, rather than touching the class's shared `instanceId` static field.
        String targetInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-filter-target-152")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        String decoyInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-filter-decoy-152")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        // Positive: filtering by the target's exact image-id returns exactly that instance,
        // not the decoy (launched from a different image-id) and not any other instance
        // already running from earlier tests in this suite.
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("Filter.1.Name", "image-id")
            .formParam("Filter.1.Value.1", "ami-filter-target-152")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(targetInstanceId));

        // Negative: an image-id that was never used to launch anything must return zero
        // instances. An unimplemented filter (falling through to `default -> true`) gets
        // exactly this case wrong: it returns every instance in the region regardless of the
        // value asked for.
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("Filter.1.Name", "image-id")
            .formParam("Filter.1.Value.1", "ami-does-not-exist-anywhere-152")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.size()", equalTo(0));

        given()
            .formParam("Action", "TerminateInstances")
            .formParam("InstanceId.1", targetInstanceId)
            .formParam("InstanceId.2", decoyInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(38)
    void describeVpcEndpointsFiltersByVpcEndpointState() {
        // Issue #153: DescribeVpcEndpoints implemented a filter under the key "state", but
        // AWS documents this filter as "vpc-endpoint-state". That made it a silent rename
        // rather than a missing case: a real caller sending the AWS-documented name fell
        // through the default arm and got every endpoint back regardless of its actual state.
        // This is what the negative case here catches - filtering by a state ("pending") that
        // this emulator's one synthesized endpoint (always "available") can never be in must
        // return zero endpoints, not the endpoint anyway.
        //
        // Self-contained: its own VPC and its own Gateway endpoint (no RouteTableId needed -
        // createVpcEndpoint only validates route table ids that are actually supplied), rather
        // than the class's shared `vpcId`/`vpcEndpointId`.
        String testVpcId = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.98.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        String testEndpointId = given()
            .formParam("Action", "CreateVpcEndpoint")
            .formParam("VpcId", testVpcId)
            .formParam("ServiceName", "com.amazonaws.us-east-1.s3")
            .formParam("VpcEndpointType", "Gateway")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId");

        // Positive: the endpoint is (and can only ever be, in this emulator) "available", so
        // filtering this VPC's endpoints by vpc-endpoint-state=available returns exactly it.
        given()
            .formParam("Action", "DescribeVpcEndpoints")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", testVpcId)
            .formParam("Filter.2.Name", "vpc-endpoint-state")
            .formParam("Filter.2.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.size()", equalTo(1))
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.vpcEndpointId",
                    equalTo(testEndpointId));

        // Negative: a real AWS endpoint state ("pending") that no endpoint in this VPC is
        // actually in must return zero endpoints. Under the old "state" key with the wrong
        // documented name, or under any unimplemented filter name, this returns the endpoint
        // anyway because the default arm ignores the value entirely.
        given()
            .formParam("Action", "DescribeVpcEndpoints")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", testVpcId)
            .formParam("Filter.2.Name", "vpc-endpoint-state")
            .formParam("Filter.2.Value.1", "pending")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.size()", equalTo(0));

        given()
            .formParam("Action", "DeleteVpcEndpoints")
            .formParam("VpcEndpointId.1", testEndpointId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", testVpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // =========================================================================
    // Key Pairs
    // =========================================================================

    @Test
    @Order(40)
    void createKeyPair() {
        // Generated fresh per invocation (rather than a fixed literal) so a second pass through
        // this class in the same JVM doesn't collide with a key pair the first pass already
        // created — CreateKeyPair rejects a duplicate KeyName.
        keyPairName = "test-key-" + UUID.randomUUID().toString().substring(0, 8);
        keyPairId = given()
            .formParam("Action", "CreateKeyPair")
            .formParam("KeyName", keyPairName)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateKeyPairResponse.keyName", equalTo(keyPairName))
            .body("CreateKeyPairResponse.keyMaterial", notNullValue())
            .extract().path("CreateKeyPairResponse.keyPairId");
    }

    @Test
    @Order(41)
    void describeKeyPairs() {
        given()
            .formParam("Action", "DescribeKeyPairs")
            .formParam("KeyName.1", keyPairName)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeKeyPairsResponse.keySet.item.keyName", equalTo(keyPairName));
    }

    @Test
    @Order(41)
    void describeKeyPairsRejectsMissingName() {
        given()
            .formParam("Action", "DescribeKeyPairs")
            .formParam("KeyName.1", "does-not-exist")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidKeyPair.NotFound"));
    }

    @Test
    @Order(39)
    void importKeyPair() {
        // Generated fresh per invocation: this key pair is never deleted, so a fixed literal
        // would collide with a leftover from an earlier pass through this class in the same JVM.
        importedKeyName = "imported-key-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .formParam("Action", "ImportKeyPair")
            .formParam("KeyName", importedKeyName)
            .formParam("PublicKeyMaterial", encodedPublicKey())
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ImportKeyPairResponse.keyName", equalTo(importedKeyName))
            .body("ImportKeyPairResponse.keyPairId", startsWith("key-"));
    }

    @Test
    @Order(41)
    void importKeyPairRejectsDuplicateKeyName() {
        given()
            .formParam("Action", "ImportKeyPair")
            .formParam("KeyName", importedKeyName)
            .formParam("PublicKeyMaterial", encodedPublicKey())
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidKeyPair.Duplicate"));
    }

    @Test
    @Order(41)
    void createKeyPairWithoutKeyNameReturnsMissingParameter() {
        // #3356: a nameless key pair used to be stored, and its null name then broke every
        // later CreateKeyPair with an InternalFailure.
        given()
            .formParam("Action", "CreateKeyPair")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("MissingParameter"));

        given()
            .formParam("Action", "ImportKeyPair")
            .formParam("PublicKeyMaterial", "c3NoLXJzYSBBQUFB")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("MissingParameter"));

        given()
            .formParam("Action", "DeleteKeyPair")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
    }

    /** A whole RSA public key, base64-encoded as ImportKeyPair takes it: EC2 refuses a partial one. */
    private static String encodedPublicKey() {
        return Base64.getEncoder().encodeToString(
                Ec2KeyMaterial.generateRsa().openSshPublicKey().getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @Order(41)
    void importKeyPairWithInvalidBase64ReturnsInvalidKeyFormat() {
        given()
            .formParam("Action", "ImportKeyPair")
            .formParam("KeyName", "bad-material-key")
            .formParam("PublicKeyMaterial", "not base64!")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidKey.Format"));
    }

    @Test
    @Order(42)
    void createLaunchTemplateRejectsMalformedUserData() {
        given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "bad-user-data-template")
            .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
            .formParam("LaunchTemplateData.InstanceType", "t3.micro")
            .formParam("LaunchTemplateData.UserData", "not-valid-base64")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(43)
    void createLaunchTemplate()
            throws IOException {
        launchTemplateUserData = gzipBase64("#!/bin/sh\necho launch-template\n");
        launchTemplateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "sample-template")
            .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
            .formParam("LaunchTemplateData.InstanceType", "t3.micro")
            .formParam("LaunchTemplateData.KeyName", "test-key")
            .formParam("LaunchTemplateData.IamInstanceProfile.Name", "sample-profile")
            .formParam("LaunchTemplateData.SecurityGroupId.1", securityGroupId)
            .formParam("LaunchTemplateData.UserData", launchTemplateUserData)
            .formParam("LaunchTemplateData.TagSpecification.1.ResourceType", "instance")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.1.Key", "example:ClusterId")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.1.Value", "sample-template")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.2.Key", "example:NodeType")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.2.Value", "PRIMARY")
            .formParam("TagSpecification.1.ResourceType", "launch-template")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "sample-template")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId", startsWith("lt-"))
            .body("CreateLaunchTemplateResponse.launchTemplate.launchTemplateName",
                    equalTo("sample-template"))
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");
    }

    @Test
    @Order(44)
    void describeLaunchTemplateById() {
        given()
            .formParam("Action", "DescribeLaunchTemplates")
            .formParam("LaunchTemplateId.1", launchTemplateId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeLaunchTemplatesResponse.launchTemplates.item.launchTemplateId",
                    equalTo(launchTemplateId))
            .body("DescribeLaunchTemplatesResponse.launchTemplates.item.launchTemplateName",
                    equalTo("sample-template"));
    }

    @Test
    @Order(44)
    void describeLaunchTemplatesRejectsMissingName() {
        given()
            .formParam("Action", "DescribeLaunchTemplates")
            .formParam("LaunchTemplateName.1", "no-such-template")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidLaunchTemplateName.NotFoundException"));
    }

    @Test
    @Order(44)
    void describeLaunchTemplatesWithNoMatchingFilterStaysAnEmptyList() {
        given()
            .formParam("Action", "DescribeLaunchTemplates")
            .formParam("Filter.1.Name", "launch-template-name")
            .formParam("Filter.1.Value.1", "no-such-template")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(not(containsString("<item>")));
    }

    @Test
    @Order(45)
    void describeLaunchTemplateVersionsById() {
        given()
            .formParam("Action", "DescribeLaunchTemplateVersions")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("Versions.1", "$Latest")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateId",
                    equalTo(launchTemplateId))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.imageId",
                    equalTo("ami-0abcdef1234567890"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.instanceType",
                    equalTo("t3.micro"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.userData",
                    equalTo(launchTemplateUserData))
            // Submitted as Name, so it reads back as Name. Rewriting it to an Arn is what made
            // aws_launch_template.iam_instance_profile.name diff forever.
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.iamInstanceProfile.name",
                    equalTo("sample-profile"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.tagSpecificationSet.item.resourceType",
                    equalTo("instance"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.tagSpecificationSet.item.tagSet.item.find { it.key == 'example:ClusterId' }.value",
                    equalTo("sample-template"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.tagSpecificationSet.item.tagSet.item.find { it.key == 'example:NodeType' }.value",
                    equalTo("PRIMARY"));
    }

    @Test
    @Order(46)
    void createLaunchTemplateVersion()
            throws IOException {
        launchTemplateVersionUserData = gzipBase64("#!/bin/sh\necho launch-template-version\n");
        given()
            .formParam("Action", "CreateLaunchTemplateVersion")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("SourceVersion", "$Latest")
            .formParam("VersionDescription", "updated by test")
            .formParam("LaunchTemplateData.ImageId", "ami-0abcdef1234567890")
            .formParam("LaunchTemplateData.InstanceType", "t3.small")
            .formParam("LaunchTemplateData.KeyName", "test-key")
            .formParam("LaunchTemplateData.IamInstanceProfile.Name", "sample-profile-v2")
            .formParam("LaunchTemplateData.SecurityGroupId.1", securityGroupId)
            .formParam("LaunchTemplateData.UserData", launchTemplateVersionUserData)
            .formParam("LaunchTemplateData.TagSpecification.1.ResourceType", "instance")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.1.Key", "example:NodeType")
            .formParam("LaunchTemplateData.TagSpecification.1.Tag.1.Value", "SECONDARY")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.launchTemplateId",
                    equalTo(launchTemplateId))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.versionNumber",
                    equalTo("2"))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.defaultVersion",
                    equalTo("false"))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.launchTemplateData.instanceType",
                    equalTo("t3.small"))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.launchTemplateData.userData",
                    equalTo(launchTemplateVersionUserData))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.launchTemplateData.iamInstanceProfile.name",
                    equalTo("sample-profile-v2"))
            .body("CreateLaunchTemplateVersionResponse.launchTemplateVersion.launchTemplateData.tagSpecificationSet.item.tagSet.item.find { it.key == 'example:NodeType' }.value",
                    equalTo("SECONDARY"));

        given()
            .formParam("Action", "DescribeLaunchTemplateVersions")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("Versions.1", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.versionNumber",
                    equalTo("1"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.defaultVersion",
                    equalTo("true"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.instanceType",
                    equalTo("t3.micro"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.userData",
                    equalTo(launchTemplateUserData))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.tagSpecificationSet.item.tagSet.item.find { it.key == 'example:NodeType' }.value",
                    equalTo("PRIMARY"));
    }

    @Test
    @Order(47)
    void modifyLaunchTemplateDefaultVersion() {
        given()
            .formParam("Action", "ModifyLaunchTemplate")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("SetDefaultVersion", "2")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ModifyLaunchTemplateResponse.launchTemplate.launchTemplateId",
                    equalTo(launchTemplateId))
            .body("ModifyLaunchTemplateResponse.launchTemplate.defaultVersionNumber",
                    equalTo("2"))
            .body("ModifyLaunchTemplateResponse.launchTemplate.latestVersionNumber",
                    equalTo("2"));

        given()
            .formParam("Action", "DescribeLaunchTemplates")
            .formParam("LaunchTemplateId.1", launchTemplateId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeLaunchTemplatesResponse.launchTemplates.item.defaultVersionNumber",
                    equalTo("2"))
            .body("DescribeLaunchTemplatesResponse.launchTemplates.item.latestVersionNumber",
                    equalTo("2"));

        given()
            .formParam("Action", "ModifyLaunchTemplate")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("SetDefaultVersion", "")
            .formParam("DefaultVersion", "2")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ModifyLaunchTemplateResponse.launchTemplate.defaultVersionNumber",
                    equalTo("2"));
    }

    @Test
    @Order(48)
    void describeUpdatedLaunchTemplateVersionById() {
        given()
            .formParam("Action", "DescribeLaunchTemplateVersions")
            .formParam("LaunchTemplateId", launchTemplateId)
            .formParam("Versions.1", "$Latest")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.versionNumber",
                    equalTo("2"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.defaultVersion",
                    equalTo("true"))
            .body("DescribeLaunchTemplateVersionsResponse.launchTemplateVersionSet.item.launchTemplateData.instanceType",
                    equalTo("t3.small"));
    }

    @Test
    @Order(49)
    void runInstancesResolvesLaunchTemplateDefaultsWithRequestOverrides() {
        given().header("Authorization", AUTH_HEADER.replace("/ec2/", "/iam/"))
                .formParam("Action", "CreateInstanceProfile").formParam("InstanceProfileName", "sample-profile-v2")
                .post("/").then().statusCode(200);
        cleanup.register(() -> given().header("Authorization", AUTH_HEADER.replace("/ec2/", "/iam/"))
                .formParam("Action", "DeleteInstanceProfile").formParam("InstanceProfileName", "sample-profile-v2")
                .post("/").then().statusCode(200));
        ExtractableResponse<Response> launched = given()
            .formParam("Action", "RunInstances")
            .formParam("LaunchTemplate.LaunchTemplateId", launchTemplateId)
            .formParam("LaunchTemplate.Version", "$Default")
            .formParam("ImageId", "ami-sample-override")
            .formParam("InstanceType", "c7g.large")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("TagSpecification.1.ResourceType", "instance")
            .formParam("TagSpecification.1.Tag.1.Key", "example:NodeType")
            .formParam("TagSpecification.1.Tag.1.Value", "REQUEST")
            .formParam("TagSpecification.1.Tag.2.Key", "sample-name")
            .formParam("TagSpecification.1.Tag.2.Value", "sample-local")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract();
        String launchedInstanceId = launched.path("RunInstancesResponse.instancesSet.item.instanceId");
        cleanup.register(() -> {
            given()
                .formParam("Action", "TerminateInstances")
                .formParam("InstanceId.1", launchedInstanceId)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200);
            await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> given()
                    .formParam("Action", "DescribeInstances")
                    .formParam("InstanceId.1", launchedInstanceId)
                    .header("Authorization", AUTH_HEADER)
                    .post("/").then().statusCode(200)
                    .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                            equalTo("terminated")));
        });
        launched.response().then()
            .body("RunInstancesResponse.instancesSet.item.imageId", equalTo("ami-sample-override"))
            .body("RunInstancesResponse.instancesSet.item.instanceType", equalTo("c7g.large"))
            .body("RunInstancesResponse.instancesSet.item.keyName", equalTo("test-key"))
            .body("RunInstancesResponse.instancesSet.item.iamInstanceProfile.arn",
                    equalTo("arn:aws:iam::000000000000:instance-profile/sample-profile-v2"))
            .body("RunInstancesResponse.instancesSet.item.groupSet.item.groupId", equalTo(securityGroupId))
            .body("RunInstancesResponse.instancesSet.item.tagSet.item.find { it.key == 'example:NodeType' }.value",
                    equalTo("REQUEST"))
            .body("RunInstancesResponse.instancesSet.item.tagSet.item.findAll { it.key == 'example:NodeType' }.size()",
                    equalTo(1))
            .body("RunInstancesResponse.instancesSet.item.tagSet.item.find { it.key == 'sample-name' }.value",
                    equalTo("sample-local"));

        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", launchedInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(launchedInstanceId))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.iamInstanceProfile.arn",
                    equalTo("arn:aws:iam::000000000000:instance-profile/sample-profile-v2"));
    }

    @Test
    @Order(50)
    void deleteLaunchTemplate() {
        given()
            .formParam("Action", "DeleteLaunchTemplate")
            .formParam("LaunchTemplateId", launchTemplateId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeleteLaunchTemplateResponse.launchTemplate.launchTemplateId",
                    equalTo(launchTemplateId));
    }

    private static String gzipBase64(String value)
            throws IOException
    {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(buffer)) {
            gzip.write(value.getBytes(StandardCharsets.UTF_8));
        }
        return Base64.getEncoder().encodeToString(buffer.toByteArray());
    }

    // =========================================================================
    // Internet Gateways
    // =========================================================================

    @Test
    @Order(50)
    void createInternetGateway() {
        igwId = given()
            .formParam("Action", "CreateInternetGateway")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateInternetGatewayResponse.internetGateway.internetGatewayId", startsWith("igw-"))
            .extract().path("CreateInternetGatewayResponse.internetGateway.internetGatewayId");
    }

    @Test
    @Order(51)
    void attachInternetGateway() {
        given()
            .formParam("Action", "AttachInternetGateway")
            .formParam("InternetGatewayId", igwId)
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(52)
    void describeVpnGatewaysReturnsEmptySet() {
        given()
            .formParam("Action", "DescribeVpnGateways")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpnGatewaysResponse.vpnGatewaySet.item.size()", equalTo(0))
            .body(not(containsString("UnsupportedOperation")));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesEchoesAnExplicitServiceNameWithAzs() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("ServiceName.1", "com.amazonaws.us-east-1.custom-iot-data")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("custom-iot-data"))
            .body(containsString("us-east-1a"));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesListsInterfaceServicesWithAzs() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString(
                "<serviceName>com.amazonaws.us-east-1.ecr.api</serviceName><serviceType><item><serviceType>Interface</serviceType>"))
            // S3 carries both offerings, in that order.
            .body(containsString(
                "<serviceName>com.amazonaws.us-east-1.s3</serviceName><serviceType>"
                + "<item><serviceType>Gateway</serviceType></item>"
                + "<item><serviceType>Interface</serviceType></item>"
                + "</serviceType>"))
            .body(containsString("us-east-1a"));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByServiceTypeGateway() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-type")
            .formParam("Filter.1.Value.1", "Gateway")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1))
            // S3 has both Gateway and Interface, so it's included but serviceType has both
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.serviceType.item.serviceType",
                    hasItem(equalTo("Gateway")));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByServiceTypeInterface() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-type")
            .formParam("Filter.1.Value.1", "Interface")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1))
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.serviceType.item.serviceType",
                    hasItem(equalTo("Interface")));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByServiceName() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-name")
            .formParam("Filter.1.Value.1", "com.amazonaws.us-east-1.s3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", equalTo(1))
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.serviceName", equalTo("com.amazonaws.us-east-1.s3"));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByServiceNameWildcard() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-name")
            .formParam("Filter.1.Value.1", "com.amazonaws.us-east-1.*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1))
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.serviceName", hasItem("com.amazonaws.us-east-1.s3"));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByOwner() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "owner")
            .formParam("Filter.1.Value.1", "amazon")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1))
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.owner", everyItem(equalTo("amazon")));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByServiceRegion() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-region")
            .formParam("Filter.1.Value.1", "us-east-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterBySupportedIpAddressTypes() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "supported-ip-address-types")
            .formParam("Filter.1.Value.1", "ipv4")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", greaterThanOrEqualTo(1));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesFilterByTagKeyReturnsEmpty() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "tag-key")
            .formParam("Filter.1.Value.1", "any")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", equalTo(0));
    }

    @Test
    @Order(51)
    void describeVpcEndpointServicesRejectsUnknownFilterName() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "invalid-filter")
            .formParam("Filter.1.Value.1", "any")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidFilter"))
            .body("Response.Errors.Error.Message", containsString("invalid-filter"));
    }

    @Test
    @Order(52)
    void describeVpcEndpointServicesRejectsUnsupportedBracket() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-name")
            .formParam("Filter.1.Value.1", "[")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidFilter"))
            .body("Response.Errors.Error.Message", containsString("contains unsupported characters"));
    }

    @Test
    @Order(53)
    void describeVpcEndpointServicesRejectsUnsupportedPlus() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-name")
            .formParam("Filter.1.Value.1", "com.amazonaws.us-east-1.s3+")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidFilter"))
            .body("Response.Errors.Error.Message", containsString("contains unsupported characters"));
    }

    @Test
    @Order(54)
    void describeVpcEndpointServicesRejectsUnsupportedAfterEmptyFilter() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "service-name")
            .formParam("Filter.1.Value.1", "nonexistent-service-xyz")
            .formParam("Filter.2.Name", "service-name")
            .formParam("Filter.2.Value.1", "[")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidFilter"))
            .body("Response.Errors.Error.Message", containsString("contains unsupported characters"));
    }

    @Test
    @Order(55)
    void describeVpcEndpointServicesFilterByTagValueReturnsEmpty() {
        given()
            .formParam("Action", "DescribeVpcEndpointServices")
            .formParam("Filter.1.Name", "tag:Environment")
            .formParam("Filter.1.Value.1", "prod")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointServicesResponse.serviceDetailSet.item.size()", equalTo(0));
    }

    @Test
    @Order(52)
    void describeInternetGateways() {
        given()
            .formParam("Action", "DescribeInternetGateways")
            .formParam("InternetGatewayId.1", igwId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInternetGatewaysResponse.internetGatewaySet.item.internetGatewayId",
                    equalTo(igwId))
            .body("DescribeInternetGatewaysResponse.internetGatewaySet.item.attachmentSet.item.vpcId",
                    equalTo(vpcId));
    }

    // =========================================================================
    // Route Tables
    // =========================================================================

    @Test
    @Order(60)
    void createRouteTable() {
        routeTableId = given()
            .formParam("Action", "CreateRouteTable")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateRouteTableResponse.routeTable.vpcId", equalTo(vpcId))
            .extract().path("CreateRouteTableResponse.routeTable.routeTableId");
    }

    @Test
    @Order(61)
    void createRoute() {
        given()
            .formParam("Action", "CreateRoute")
            .formParam("RouteTableId", routeTableId)
            .formParam("DestinationCidrBlock", "0.0.0.0/0")
            .formParam("GatewayId", igwId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(62)
    void associateRouteTable() {
        rtbAssocId = given()
            .formParam("Action", "AssociateRouteTable")
            .formParam("RouteTableId", routeTableId)
            .formParam("SubnetId", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssociateRouteTableResponse.associationId", startsWith("rtbassoc-"))
            .body("AssociateRouteTableResponse.associationState.state", equalTo("associated"))
            .extract().path("AssociateRouteTableResponse.associationId");
    }

    @Test
    @Order(63)
    void describeRouteTables() {
        given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("RouteTableId.1", routeTableId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeRouteTablesResponse.routeTableSet.item.routeTableId", equalTo(routeTableId));
    }

    @Test
    @Order(64)
    void describeRouteTablesByAssociationId() {
        given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("Filter.1.Name", "association.route-table-association-id")
            .formParam("Filter.1.Value.1", rtbAssocId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeRouteTablesResponse.routeTableSet.item.routeTableId", equalTo(routeTableId))
            .body("DescribeRouteTablesResponse.routeTableSet.item.associationSet.item[0].routeTableAssociationId",
                    equalTo(rtbAssocId));
    }

    @Test
    @Order(65)
    void describeRouteTablesBySubnetId() {
        given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("Filter.1.Name", "association.subnet-id")
            .formParam("Filter.1.Value.1", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeRouteTablesResponse.routeTableSet.item.routeTableId", equalTo(routeTableId));
    }

    @Test
    @Order(66)
    void createVpcEndpoint() {
        vpcEndpointId = given()
            .formParam("Action", "CreateVpcEndpoint")
            .formParam("VpcId", vpcId)
            .formParam("ServiceName", "com.amazonaws.us-east-1.s3")
            .formParam("VpcEndpointType", "Gateway")
            .formParam("IpAddressType", "ipv4")
            .formParam("RouteTableId.1", routeTableId)
            .formParam("TagSpecification.1.ResourceType", "vpc-endpoint")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "sample-s3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId", startsWith("vpce-"))
            .body("CreateVpcEndpointResponse.vpcEndpoint.vpcId", equalTo(vpcId))
            .body("CreateVpcEndpointResponse.vpcEndpoint.ipAddressType", equalTo("ipv4"))
            .body("CreateVpcEndpointResponse.vpcEndpoint.routeTableIdSet.item",
                    equalTo(routeTableId))
            .extract().path("CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId");
    }

    @Test
    @Order(67)
    void describeVpcEndpointById() {
        given()
            .formParam("Action", "DescribeVpcEndpoints")
            .formParam("VpcEndpointId.1", vpcEndpointId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.vpcEndpointId",
                    equalTo(vpcEndpointId))
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.serviceName",
                    equalTo("com.amazonaws.us-east-1.s3"))
            .body("DescribeVpcEndpointsResponse.vpcEndpointSet.item.ipAddressType",
                    equalTo("ipv4"));
    }

    @Test
    @Order(68)
    void deleteVpcEndpoint() {
        given()
            .formParam("Action", "DeleteVpcEndpoints")
            .formParam("VpcEndpointId.1", vpcEndpointId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // =========================================================================
    // Elastic IPs
    // =========================================================================

    @Test
    @Order(70)
    void allocateAddress() {
        allocationId = given()
            .formParam("Action", "AllocateAddress")
            .formParam("Domain", "vpc")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AllocateAddressResponse.allocationId", startsWith("eipalloc-"))
            .body("AllocateAddressResponse.publicIp", notNullValue())
            .extract().path("AllocateAddressResponse.allocationId");
    }

    @Test
    @Order(71)
    void describeAddresses() {
        given()
            .formParam("Action", "DescribeAddresses")
            .formParam("AllocationId.1", allocationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeAddressesResponse.addressesSet.item.allocationId", equalTo(allocationId));
    }

    @Test
    @Order(72)
    void createDescribeAndDeleteNatGateway() {
        natGatewayId = given()
            .formParam("Action", "CreateNatGateway")
            .formParam("SubnetId", subnetId)
            .formParam("AllocationId", allocationId)
            .formParam("TagSpecification.1.ResourceType", "natgateway")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "sample-nat")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateNatGatewayResponse.natGateway.natGatewayId", startsWith("nat-"))
            .body("CreateNatGatewayResponse.natGateway.subnetId", equalTo(subnetId))
            .body("CreateNatGatewayResponse.natGateway.natGatewayAddressSet.item.allocationId",
                    equalTo(allocationId))
            .extract().path("CreateNatGatewayResponse.natGateway.natGatewayId");

        given()
            .formParam("Action", "DescribeNatGateways")
            .formParam("NatGatewayId.1", natGatewayId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNatGatewaysResponse.natGatewaySet.item.natGatewayId",
                    equalTo(natGatewayId))
            .body("DescribeNatGatewaysResponse.natGatewaySet.item.state", equalTo("available"));

        given()
            .formParam("Action", "DeleteNatGateway")
            .formParam("NatGatewayId", natGatewayId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeleteNatGatewayResponse.natGateway.natGatewayId", equalTo(natGatewayId))
            .body("DeleteNatGatewayResponse.natGateway.state", equalTo("deleted"));
    }

    // =========================================================================
    // Instances
    // =========================================================================

    @Test
    @Order(80)
    void runInstances() {
        instanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("KeyName", "test-key")
            .formParam("SubnetId", subnetId)
            .formParam("SecurityGroupId.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.instanceState.name", equalTo("pending"))
            .body("RunInstancesResponse.instancesSet.item.instanceType", equalTo("t2.micro"))
            .body("RunInstancesResponse.instancesSet.item.keyName", equalTo("test-key"))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
    }

    @Test
    @Order(80)
    void runInstancesWithArm64ImageDescribesArm64Architecture() {
        String armInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-ubuntu2404-cloud-arm64")
            .formParam("InstanceType", "t4g.medium")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.architecture", equalTo("arm64"))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", armInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.architecture",
                    equalTo("arm64"));
    }

    @Test
    @Order(80)
    void runInstancesRejectsIncompatibleImageAndInstanceTypeArchitecture() {
        given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-ubuntu2404-amd64")
            .formParam("InstanceType", "t4g.medium")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(81)
    void describeInstances() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(instanceId))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                    equalTo("running"));
    }

    @Test
    @Order(87)
    void describeInstanceAttributeGroupSet() {
        given()
            .formParam("Action", "DescribeInstanceAttribute")
            .formParam("InstanceId", instanceId)
            .formParam("Attribute", "groupSet")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceAttributeResponse.instanceId", equalTo(instanceId))
            .body("DescribeInstanceAttributeResponse.groupSet.item.groupId", equalTo(securityGroupId))
            .body("DescribeInstanceAttributeResponse.groupSet.item.groupName", not(emptyOrNullString()));
    }

    @Test
    @Order(82)
    void describeInstancesHasNetworkInterfaceAttachTime() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item"
                    + ".networkInterfaceSet.item.attachment.attachmentId",
                    startsWith("eni-attach-"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item"
                    + ".networkInterfaceSet.item.attachment.attachTime",
                    matchesRegex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z$"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item"
                    + ".networkInterfaceSet.item.attachment.status",
                    equalTo("attached"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item"
                    + ".networkInterfaceSet.item.attachment.deleteOnTermination",
                    equalTo("true"));
    }

    @Test
    @Order(83)
    void describeInstancesBlockDeviceMappingHasVolumeId() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.deviceName",
                    equalTo("/dev/xvda"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.ebs.volumeId",
                    startsWith("vol-"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.ebs.status",
                    equalTo("attached"))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.ebs.deleteOnTermination",
                    equalTo("true"));
    }

    @Test
    @Order(84)
    void rootVolumeAppearsInDescribeVolumes() {
        // Extract the root volume ID from DescribeInstances
        String rootVolId = given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .extract().path("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.ebs.volumeId");

        // Verify it exists in DescribeVolumes with state=in-use
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("VolumeId.1", rootVolId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVolumesResponse.volumeSet.item.volumeId", equalTo(rootVolId))
            .body("DescribeVolumesResponse.volumeSet.item.status", equalTo("in-use"));
    }

    @Test
    @Order(84)
    void describeVolumesAttachmentFiltersMatchOnlyTheirOwnInstance() {
        // attachment.* previously fell through matchesFilter's default arm, so
        // DescribeVolumes --filters attachment.instance-id=<id> matched every volume in
        // the region and Volumes[0] depended on iteration order, not on the filter.
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", instanceId)
            .formParam("Filter.2.Name", "attachment.device")
            .formParam("Filter.2.Value.1", "/dev/xvda")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVolumesResponse.volumeSet.item.size()", equalTo(1))
            .body("DescribeVolumesResponse.volumeSet.item.attachmentSet.item.instanceId",
                    equalTo(instanceId));

        // The negative case an unimplemented filter gets wrong: an instance id that
        // nothing is attached to must return zero volumes, not every volume.
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", "i-00000000000000000")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVolumesResponse.volumeSet.item.size()", equalTo(0));
    }

    @Test
    @Order(85)
    void describeInstanceAttributeDisableApiStop() {
        given()
            .formParam("Action", "DescribeInstanceAttribute")
            .formParam("InstanceId", instanceId)
            .formParam("Attribute", "disableApiStop")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceAttributeResponse.instanceId", equalTo(instanceId))
            .body("DescribeInstanceAttributeResponse.disableApiStop.value", equalTo("false"));
    }

    @Test
    @Order(86)
    void describeInstanceAttributeDisableApiTermination() {
        given()
            .formParam("Action", "DescribeInstanceAttribute")
            .formParam("InstanceId", instanceId)
            .formParam("Attribute", "disableApiTermination")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceAttributeResponse.instanceId", equalTo(instanceId))
            .body("DescribeInstanceAttributeResponse.disableApiTermination.value", equalTo("false"));
    }

    @Test
    @Order(88)
    void describeInstancesByFilter() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("Filter.1.Name", "instance-state-name")
            .formParam("Filter.1.Value.1", "running")
            .formParam("Filter.2.Name", "instance-id")
            .formParam("Filter.2.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                    equalTo("running"));
    }

    @Test
    @Order(88)
    void describeInstanceStatus() {
        given()
            .formParam("Action", "DescribeInstanceStatus")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstanceStatusResponse.instanceStatusSet.item.instanceId", equalTo(instanceId))
            .body("DescribeInstanceStatusResponse.instanceStatusSet.item.instanceState.name", equalTo("running"));
    }

    @Test
    @Order(89)
    void associateAddressToInstance() {
        associationId = given()
            .formParam("Action", "AssociateAddress")
            .formParam("AllocationId", allocationId)
            .formParam("InstanceId", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssociateAddressResponse.associationId", startsWith("eipassoc-"))
            .extract().path("AssociateAddressResponse.associationId");
    }

    @Test
    @Order(90)
    void stopInstance() {
        given()
            .formParam("Action", "StopInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("StopInstancesResponse.instancesSet.item.instanceId", equalTo(instanceId))
            .body("StopInstancesResponse.instancesSet.item.currentState.name", equalTo("stopping"))
            .body("StopInstancesResponse.instancesSet.item.previousState.name", equalTo("running"));
    }

    @Test
    @Order(90)
    void startInstance() {
        given()
            .formParam("Action", "StartInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("StartInstancesResponse.instancesSet.item.instanceId", equalTo(instanceId))
            .body("StartInstancesResponse.instancesSet.item.currentState.name", equalTo("pending"))
            .body("StartInstancesResponse.instancesSet.item.previousState.name", anyOf(
                    equalTo("stopped"), equalTo("stopping"), equalTo("running")));
    }

    @Test
    @Order(90)
    void rebootInstance() {
        given()
            .formParam("Action", "RebootInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RebootInstancesResponse.return", equalTo("true"));
    }

    // =========================================================================
    // Network Interfaces
    // =========================================================================

    @Test
    @Order(79)
    void describeNetworkInterfacesBeforeRun() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", "i-00000000000000000")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()", equalTo(0));
    }

    @Test
    @Order(88)
    void describeNetworkInterfacesAfterRun() {
        networkInterfaceId = given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()", equalTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].networkInterfaceId",
                    startsWith("eni-"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].vpcId", notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].subnetId", notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].status", equalTo("in-use"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].privateIpAddress",
                    notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].attachment.attachmentId",
                    startsWith("eni-attach-"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].attachment.deviceIndex",
                    equalTo("0"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].attachment.instanceId",
                    equalTo(instanceId))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].groupSet.item.size()",
                    greaterThanOrEqualTo(1))
            .extract().path("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].networkInterfaceId");
    }

    @Test
    @Order(89)
    void describeNetworkInterfacesByFilter() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NetworkInterfaceId.1", networkInterfaceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()", equalTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].networkInterfaceId",
                    equalTo(networkInterfaceId));
    }

    // =========================================================================
    // Tags
    // =========================================================================

    @Test
    @Order(90)
    void createTags() {
        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", instanceId)
            .formParam("Tag.1.Key", "Name")
            .formParam("Tag.1.Value", "test-instance")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateTagsResponse.return", equalTo("true"));
    }

    @Test
    @Order(91)
    void describeTags() {
        given()
            .formParam("Action", "DescribeTags")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.find { it.key == 'Name' && it.resourceId == '"
                    + instanceId + "' }.value", equalTo("test-instance"));
    }

    @Test
    @Order(92)
    void describeTagsFilterByResourceId() {
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.resourceId", equalTo(instanceId))
            .body("DescribeTagsResponse.tagSet.item.key", equalTo("Name"));
    }

    @Test
    @Order(92)
    void describeTagsFilterByKey() {
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "key")
            .formParam("Filter.1.Value.1", "Name")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.size()", greaterThanOrEqualTo(1))
            .body("DescribeTagsResponse.tagSet.item.findAll { it.key != 'Name' }.size()", equalTo(0));
    }

    @Test
    @Order(92)
    void describeTagsFilterByKeyNoMatch() {
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "key")
            .formParam("Filter.1.Value.1", "NonExistentKey")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.size()", equalTo(0));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFullFields() {
        // Phase 3: Full field coverage — privateIpAddressesSet, association, tagSet, enriched attachment
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NetworkInterfaceId.1", networkInterfaceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            // availabilityZone from instance placement
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].availabilityZone",
                    startsWith("us-east-1"))
            // The interface's tagSet is its OWN, never the instance's. The instance
            // carries Name=test-instance (CreateTags at Order 90) and nothing has
            // tagged this eni- id, so AWS answers with an empty tagSet here: a
            // RunInstances TagSpecification tags exactly the resource types it names,
            // and ec2:DescribeTags never listed these tags for the interface either,
            // so copying them made two calls disagree about one resource.
            .body(not(containsString("test-instance")))
            // attachment: attachTime (from instance launchTime) and deleteOnTermination
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].attachment.attachTime",
                    notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].attachment.deleteOnTermination",
                    equalTo("true"))
            // privateIpAddressesSet with primary IP and EIP association (from Order 84)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0]." +
                    "privateIpAddressesSet.item[0].privateIpAddress", notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0]." +
                    "privateIpAddressesSet.item[0].primary", equalTo("true"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0]." +
                    "privateIpAddressesSet.item[0].association.publicIp", notNullValue())
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0]." +
                    "privateIpAddressesSet.item[0].association.allocationId",
                    startsWith("eipalloc-"));
    }

    // =========================================================================
    // Network Interfaces — Filter tests (Phase 4)
    // =========================================================================

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterBySubnetId() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "subnet-id")
            .formParam("Filter.1.Value.1", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    greaterThanOrEqualTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].subnetId",
                    equalTo(subnetId));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterByVpcId() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    greaterThanOrEqualTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].vpcId",
                    equalTo(vpcId));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterByGroupId() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "group-id")
            .formParam("Filter.1.Value.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    greaterThanOrEqualTo(1));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterByStatus() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "status")
            .formParam("Filter.1.Value.1", "in-use")
            .formParam("Filter.2.Name", "attachment.instance-id")
            .formParam("Filter.2.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    equalTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].status",
                    equalTo("in-use"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterByTag() {
        // A tag:N filter matches the interface's own tags, so the interface is tagged
        // here first. Filtering on the INSTANCE's tags used to match, which is what
        // describeNetworkInterfacesDoNotInheritInstanceTags now pins the other way.
        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", networkInterfaceId)
            .formParam("Tag.1.Key", "FilterProbe")
            .formParam("Tag.1.Value", "eni-own-tag")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "tag:FilterProbe")
            .formParam("Filter.1.Value.1", "eni-own-tag")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    equalTo(1))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].networkInterfaceId",
                    equalTo(networkInterfaceId))
            .body(containsString("FilterProbe"));
    }

    /**
     * Issue: DescribeNetworkInterfaces answered with the ATTACHED INSTANCE's tags as
     * the interface's own tagSet, which AWS never does - RunInstances applies each
     * TagSpecification to exactly the resource type it names, and this emulator's own
     * ec2:DescribeTags never listed those tags for the eni- id either, so the two
     * calls disagreed about one resource.
     *
     * <p>Read the promise, not the implementation: the instance carries
     * Name=test-instance (Order 90) and must still carry it, while no interface in the
     * account answers a tag:Name filter for it. Before the fix this filter returned the
     * instance's own interface.
     */
    @Test
    @Order(92)
    void describeNetworkInterfacesDoNotInheritInstanceTags() {
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("test-instance"));

        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "tag:Name")
            .formParam("Filter.1.Value.1", "test-instance")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    equalTo(0));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesFilterNoMatch() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "status")
            .formParam("Filter.1.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()",
                    equalTo(0));
    }

    // =========================================================================
    // Network Interfaces — Pagination (Phase 5)
    // =========================================================================

    @Test
    @Order(92)
    void describeNetworkInterfacesMaxResultsTooLow() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("MaxResults", "4")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidMaxResults"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesMaxResultsTooHigh() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("MaxResults", "1001")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidMaxResults"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesMaxResultsNonNumeric() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("MaxResults", "abc")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
            .body("Response.Errors.Error.Message", equalTo("Invalid integer value abc"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesMaxResultsWithNetworkInterfaceId() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NetworkInterfaceId.1", networkInterfaceId)
            .formParam("MaxResults", "5")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesInvalidNextToken() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NextToken", "invalid-token")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesWithMaxResultsNoNextToken() {
        // When MaxResults exceeds the number of available ENIs,
        // all results are returned and nextToken is omitted.
        // Other tests in this class are not isolated and may leave ENIs
        // behind, so this uses the maximum allowed MaxResults (1000) to
        // guarantee a single page regardless of test execution order.
        String body = given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("MaxResults", "1000")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
        .extract().body().asString();

        MatcherAssert.assertThat(body, not(containsString("<nextToken>")));
    }

    // =========================================================================
    // Network Interfaces — Error Handling (Phase 6)
    // =========================================================================

    @Test
    @Order(92)
    void describeNetworkInterfacesNotFound() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NetworkInterfaceId.1", "eni-0000000000000dead")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceID.NotFound"));
    }

    @Test
    @Order(92)
    void describeNetworkInterfacesMalformed() {
        given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("NetworkInterfaceId.1", "not-an-eni-id")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidNetworkInterfaceId.Malformed"));
    }

    // =========================================================================
    // Network Interfaces — Multipage Pagination (Phase 5 completion)
    // =========================================================================
    //
    // Self-contained test: launches additional instances, tests full
    // pagination cycle (MaxResults truncation + NextToken continuation),
    // then terminates the extra instances. Does not affect other tests.

    @Test
    @Order(92)
    void describeNetworkInterfacesMultipagePagination() {
        // Other tests in this class are not isolated and may leave ENIs
        // behind, so the baseline is measured immediately before adding
        // ours rather than assumed to be zero.
        int baselineCount = countAllNetworkInterfaces();

        // ── Launch 5 additional instances ──
        List<String> batchIds = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "5")
            .formParam("MaxCount", "5")
            .formParam("KeyName", "test-key")
            .formParam("SubnetId", subnetId)
            .formParam("SecurityGroupId.1", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
        .extract().xmlPath().getList("RunInstancesResponse.instancesSet.item.instanceId", String.class);

        assert batchIds.size() == 5 : "Expected 5 new instances, got " + batchIds.size();

        int expectedTotal = baselineCount + 5;

        // ── Walk every page with MaxResults=5, tracking whether a
        //    nextToken was seen on each page along the way ──
        int collected = 0;
        int pageCount = 0;
        String nextToken = null;
        do {
            RequestSpecification req = given()
                    .formParam("Action", "DescribeNetworkInterfaces")
                    .formParam("MaxResults", "5")
                    .header("Authorization", AUTH_HEADER);
            if (nextToken != null) {
                req = req.formParam("NextToken", nextToken);
            }
            Response resp = req.when().post("/");
            resp.then().statusCode(200);
            pageCount++;

            List<String> ids = resp.xmlPath().getList(
                    "DescribeNetworkInterfacesResponse.networkInterfaceSet.item.networkInterfaceId",
                    String.class);
            collected += ids == null ? 0 : ids.size();
            nextToken = resp.xmlPath().getString("DescribeNetworkInterfacesResponse.nextToken");

            // Every page but the last must be a full page of 5.
            if (nextToken != null && !nextToken.isEmpty()) {
                MatcherAssert.assertThat(ids.size(), equalTo(5));
            }
        } while (nextToken != null && !nextToken.isEmpty());

        MatcherAssert.assertThat(
                "Expected " + expectedTotal + " ENIs across " + pageCount + " page(s)",
                collected, equalTo(expectedTotal));
        // With 5 new ENIs and MaxResults=5, at least one truncated page
        // must have occurred (i.e. more than a single page was fetched).
        MatcherAssert.assertThat(pageCount, greaterThanOrEqualTo(2));

        // ── Cleanup: terminate the 5 extra instances ──
        for (String id : batchIds) {
            given()
                .formParam("Action", "TerminateInstances")
                .formParam("InstanceId.1", id)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200);
        }
    }

    /**
     * Counts all ENIs currently visible via DescribeNetworkInterfaces by
     * walking every page. Used so pagination tests can compute an accurate
     * baseline instead of assuming a fixed starting count.
     */
    private static int countAllNetworkInterfaces() {
        int total = 0;
        String nextToken = null;
        do {
            RequestSpecification req = given()
                    .formParam("Action", "DescribeNetworkInterfaces")
                    .formParam("MaxResults", "1000")
                    .header("Authorization", AUTH_HEADER);
            if (nextToken != null) {
                req = req.formParam("NextToken", nextToken);
            }
            Response resp = req.when().post("/");
            resp.then().statusCode(200);

            List<String> ids = resp.xmlPath().getList(
                    "DescribeNetworkInterfacesResponse.networkInterfaceSet.item.networkInterfaceId",
                    String.class);
            total += ids == null ? 0 : ids.size();
            nextToken = resp.xmlPath().getString("DescribeNetworkInterfacesResponse.nextToken");
        } while (nextToken != null && !nextToken.isEmpty());
        return total;
    }

    // =========================================================================
    // Volumes
    // =========================================================================

    @Test
    @Order(93)
    void createVolume() {
        volumeId = given()
            .formParam("Action", "CreateVolume")
            .formParam("AvailabilityZone", "us-east-1a")
            .formParam("VolumeType", "gp2")
            .formParam("Size", "20")
            .formParam("TagSpecification.1.ResourceType", "volume")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "test-volume")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CreateVolumeResponse.volumeId", startsWith("vol-"))
            .body("CreateVolumeResponse.volumeType", equalTo("gp2"))
            .body("CreateVolumeResponse.size", equalTo("20"))
            .body("CreateVolumeResponse.status", equalTo("available"))
            .body("CreateVolumeResponse.availabilityZone", equalTo("us-east-1a"))
            .body("CreateVolumeResponse.encrypted", equalTo("false"))
        .extract().path("CreateVolumeResponse.volumeId");
    }

    @Test
    @Order(94)
    void describeVolumes() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("VolumeId.1", volumeId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVolumesResponse.volumeSet.item.volumeId", equalTo(volumeId))
            .body("DescribeVolumesResponse.volumeSet.item.volumeType", equalTo("gp2"))
            .body("DescribeVolumesResponse.volumeSet.item.size", equalTo("20"))
            .body("DescribeVolumesResponse.volumeSet.item.status", equalTo("available"));
    }

    @Test
    @Order(95)
    void describeVolumesByStatusFilter() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("Filter.1.Name", "status")
            .formParam("Filter.1.Value.1", "available")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVolumesResponse.volumeSet.item.status", equalTo("available"));
    }

    @Test
    @Order(96)
    void describeVolumesByVolumeTypeFilter() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("Filter.1.Name", "volume-type")
            .formParam("Filter.1.Value.1", "gp2")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            // Earlier tests launch from gp2-rooted catalog AMIs, so the result holds their root
            // volumes too: assert the filter, not a count.
            .body("DescribeVolumesResponse.volumeSet.item.findAll { it.volumeType != 'gp2' }.size()", equalTo(0))
            .body("DescribeVolumesResponse.volumeSet.item.findAll { it.volumeId == '" + volumeId + "' }.size()",
                    equalTo(1));
    }

    @Test
    @Order(97)
    void deleteVolume() {
        given()
            .formParam("Action", "DeleteVolume")
            .formParam("VolumeId", volumeId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeleteVolumeResponse.return", equalTo("true"));
    }

    @Test
    @Order(98)
    void describeDeletedVolumeReturnsNotFound() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("VolumeId.1", volumeId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidVolume.NotFound"));
    }

    // =========================================================================
    // Teardown / cleanup
    // =========================================================================

    @Test
    @Order(100)
    void terminateInstance() {
        // Capture root volume ID before termination
        rootVolumeId = given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .extract().path("DescribeInstancesResponse.reservationSet.item.instancesSet.item.blockDeviceMapping.item.ebs.volumeId");

        given()
            .formParam("Action", "TerminateInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("TerminateInstancesResponse.instancesSet.item.instanceId", equalTo(instanceId))
            .body("TerminateInstancesResponse.instancesSet.item.currentState.name", equalTo("shutting-down"))
            .body("TerminateInstancesResponse.instancesSet.item.previousState.name", notNullValue());
    }

    @Test
    @Order(101)
    void startTerminatedInstanceFails() {
        given()
            .formParam("Action", "StartInstances")
            .formParam("InstanceId.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("IncorrectInstanceState"));
    }

    @Test
    @Order(100)
    void rootVolumeDeletedAfterTermination() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("VolumeId.1", rootVolumeId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidVolume.NotFound"));
    }

    @Test
    @Order(101)
    void disassociateAddress() {
        given()
            .formParam("Action", "DisassociateAddress")
            .formParam("AssociationId", associationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(102)
    void releaseAddress() {
        given()
            .formParam("Action", "ReleaseAddress")
            .formParam("AllocationId", allocationId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(103)
    void disassociateRouteTable() {
        given()
            .formParam("Action", "DisassociateRouteTable")
            .formParam("AssociationId", rtbAssocId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(104)
    void detachAndDeleteInternetGateway() {
        given()
            .formParam("Action", "DetachInternetGateway")
            .formParam("InternetGatewayId", igwId)
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DeleteInternetGateway")
            .formParam("InternetGatewayId", igwId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(105)
    void deleteRouteTable() {
        given()
            .formParam("Action", "DeleteRouteTable")
            .formParam("RouteTableId", routeTableId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(106)
    void deleteSubnet() {
        given()
            .formParam("Action", "DeleteSubnet")
            .formParam("SubnetId", subnetId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(107)
    void deleteSecurityGroup() {
        given()
            .formParam("Action", "DeleteSecurityGroup")
            .formParam("GroupId", securityGroupId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(108)
    void deleteKeyPair() {
        given()
            .formParam("Action", "DeleteKeyPair")
            .formParam("KeyPairId", keyPairId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DeleteKeyPairResponse.return", equalTo("true"))
            .body("DeleteKeyPairResponse.keyPairId", equalTo(keyPairId));

        // DeleteKeyPair answers 200 for a known and an unknown key pair alike, so the
        // delete is only proven by a follow-up describe.
        given()
            .formParam("Action", "DescribeKeyPairs")
            .formParam("KeyPairId.1", keyPairId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidKeyPair.NotFound"));
    }

    @Test
    @Order(108)
    void deleteKeyPairByName() {
        given()
            .formParam("Action", "CreateKeyPair")
            .formParam("KeyName", "delete-by-name-key")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DeleteKeyPair")
            .formParam("KeyName", "delete-by-name-key")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        given()
            .formParam("Action", "DescribeKeyPairs")
            .formParam("KeyName.1", "delete-by-name-key")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidKeyPair.NotFound"));
    }

    @Test
    @Order(109)
    void deleteVpc() {
        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    // =========================================================================
    // Launch options: user data, instance profiles, key pairs, counts, tags
    // =========================================================================

    @Test
    @Order(110)
    void runInstancesWithUserData() {
        String script = "#!/bin/bash\necho hello > /tmp/test.txt";
        String encoded = Base64.getEncoder().encodeToString(script.getBytes(StandardCharsets.UTF_8));

        instanceWithUserData = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-amazonlinux2023")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("UserData", encoded)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.imageId", equalTo("ami-amazonlinux2023"))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(instanceWithUserData);
    }

    @Test
    @Order(111)
    void describeInstanceLaunchedWithUserData() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceWithUserData)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(instanceWithUserData))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                    equalTo("running"));
    }

    @Test
    @Order(112)
    void runInstancesWithIamInstanceProfile() {
        String profileArn = "arn:aws:iam::000000000000:instance-profile/" + PROFILE_BY_ARN;
        given().header("Authorization", IAM_AUTH_HEADER)
                .formParam("Action", "CreateInstanceProfile").formParam("InstanceProfileName", PROFILE_BY_ARN)
                .post("/").then().statusCode(200);

        instanceWithProfile = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-ubuntu2204")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("IamInstanceProfile.Arn", profileArn)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.instanceType", equalTo("t3.micro"))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(instanceWithProfile);
    }

    @Test
    @Order(113)
    void describeInstanceWithProfile() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceWithProfile)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(instanceWithProfile))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceState.name",
                    equalTo("running"));
    }

    @Test
    @Order(114)
    void runInstancesWithIamInstanceProfileName() {
        given().header("Authorization", IAM_AUTH_HEADER)
                .formParam("Action", "CreateInstanceProfile").formParam("InstanceProfileName", PROFILE_BY_NAME)
                .post("/").then().statusCode(200);

        instanceWithProfileName = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-ubuntu2204")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("IamInstanceProfile.Name", PROFILE_BY_NAME)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.iamInstanceProfile.arn",
                    equalTo("arn:aws:iam::000000000000:instance-profile/" + PROFILE_BY_NAME))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(instanceWithProfileName);
    }

    @Test
    @Order(115)
    void describeInstanceWithProfileName() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", instanceWithProfileName)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.instanceId",
                    equalTo(instanceWithProfileName))
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.iamInstanceProfile.arn",
                    equalTo("arn:aws:iam::000000000000:instance-profile/" + PROFILE_BY_NAME));
    }

    @Test
    @Order(116)
    void importKeyPairForSsh() {
        // AWS wire format: PublicKeyMaterial must be base64-encoded. The key has to be whole, as
        // ImportKeyPair refuses a truncated blob.
        String publicKey = Ec2KeyMaterial.generateRsa().openSshPublicKey() + " test@test";
        String encodedKey = Base64.getEncoder().encodeToString(publicKey.getBytes(StandardCharsets.UTF_8));

        given()
            .formParam("Action", "ImportKeyPair")
            .formParam("KeyName", LAUNCH_KEY_NAME)
            .formParam("PublicKeyMaterial", encodedKey)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ImportKeyPairResponse.keyName", equalTo(LAUNCH_KEY_NAME))
            .body("ImportKeyPairResponse.keyPairId", startsWith("key-"));
    }

    @Test
    @Order(117)
    void runInstancesWithImportedKey() {
        String launched = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-amazonlinux2023")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("KeyName", LAUNCH_KEY_NAME)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.keyName", equalTo(LAUNCH_KEY_NAME))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(launched);
    }

    @Test
    @Order(118)
    void runMultipleInstances() {
        List<String> launched = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-amazonlinux2023")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "2")
            .formParam("MaxCount", "2")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.size()", equalTo(2))
            .body("RunInstancesResponse.instancesSet.item[0].instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item[1].instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item[0].amiLaunchIndex", equalTo("0"))
            .body("RunInstancesResponse.instancesSet.item[1].amiLaunchIndex", equalTo("1"))
            .extract().xmlPath().getList("RunInstancesResponse.instancesSet.item.instanceId", String.class);
        launchedInstances.addAll(launched);
    }

    @Test
    @Order(119)
    void runInstancesWithTagSpecification() {
        String tagged = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-amazonlinux2023")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("TagSpecification.1.ResourceType", "instance")
            .formParam("TagSpecification.1.Tag.1.Key", "Env")
            .formParam("TagSpecification.1.Tag.1.Value", "test")
            .formParam("TagSpecification.1.Tag.2.Key", "Name")
            .formParam("TagSpecification.1.Tag.2.Value", "tag-specification-instance")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceId", startsWith("i-"))
            .body("RunInstancesResponse.instancesSet.item.tagSet.item.find { it.key == 'Env' }.value",
                    equalTo("test"))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(tagged);

        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", tagged)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeInstancesResponse.reservationSet.item.instancesSet.item.tagSet.item.size()",
                    equalTo(2));
    }

    @Test
    @Order(120)
    void runInstancesDefaultPlacement() {
        String placed = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-amazonlinux2023")
            .formParam("InstanceType", "m5.large")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("RunInstancesResponse.instancesSet.item.instanceType", equalTo("m5.large"))
            .body("RunInstancesResponse.instancesSet.item.placement.availabilityZone",
                    startsWith("us-east-1"))
            .body("RunInstancesResponse.instancesSet.item.privateIpAddress", not(emptyOrNullString()))
            .body("RunInstancesResponse.instancesSet.item.vpcId", not(emptyOrNullString()))
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        launchedInstances.add(placed);
    }

    @Test
    @Order(121)
    void cleanupLaunchOptionResources() {
        RequestSpecification terminate = given()
            .formParam("Action", "TerminateInstances")
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < launchedInstances.size(); i++) {
            terminate.formParam("InstanceId." + (i + 1), launchedInstances.get(i));
        }
        terminate.when().post("/").then().statusCode(200);
        launchedInstances.clear();

        given()
            .formParam("Action", "DeleteKeyPair")
            .formParam("KeyName", LAUNCH_KEY_NAME)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        for (String profile : List.of(PROFILE_BY_ARN, PROFILE_BY_NAME)) {
            given().header("Authorization", IAM_AUTH_HEADER)
                    .formParam("Action", "DeleteInstanceProfile").formParam("InstanceProfileName", profile)
                    .post("/").then().statusCode(200);
        }
    }

    // =========================================================================
    // Error cases
    // =========================================================================

    @Test
    @Order(200)
    void terminateNonExistentInstance() {
        given()
            .formParam("Action", "TerminateInstances")
            .formParam("InstanceId.1", "i-0000000000000dead")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    @Test
    @Order(200)
    void stopNonExistentInstance() {
        given()
            .formParam("Action", "StopInstances")
            .formParam("InstanceId.1", "i-0000000000000dead")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    @Test
    @Order(200)
    void describeNonExistentInstance() {
        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", "i-0000000000000dead")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    @Test
    @Order(201)
    void describeNonExistentVpc() {
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("VpcId.1", "vpc-doesnotexist")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidVpcID.NotFound"));
    }

    @Test
    @Order(202)
    void describeNonExistentVolume() {
        given()
            .formParam("Action", "DescribeVolumes")
            .formParam("VolumeId.1", "vol-0000000000000dead")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidVolume.NotFound"));
    }

    @Test
    @Order(203)
    void unsupportedAction() {
        given()
            .formParam("Action", "SomeUnknownAction")
            .header("Authorization",
                    "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request")
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("UnsupportedOperation"));
    }

    // =========================================================================
    // Wildcard filtering
    // =========================================================================

    @Test
    @Order(300)
    void describeVpcsWithWildcardTagFilter() {
        // Create a VPC with a specific tag value
        String vpcWithWildcard = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.1.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        // Tag it with BEGINANDEND
        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", vpcWithWildcard)
            .formParam("Tag.1.Key", "Name")
            .formParam("Tag.1.Value", "BEGINANDEND")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Test exact match still works
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "tag:Name")
            .formParam("Filter.1.Value.1", "BEGINANDEND")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.vpcId", equalTo(vpcWithWildcard));

        // Test wildcard with asterisk: BEGIN*END should match BEGINANDEND
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "tag:Name")
            .formParam("Filter.1.Value.1", "BEGIN*END")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.vpcId", equalTo(vpcWithWildcard));

        // Test wildcard with middle asterisk: *AND* should match BEGINANDEND
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "tag:Name")
            .formParam("Filter.1.Value.1", "*AND*")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.vpcId", equalTo(vpcWithWildcard));

        // Cleanup
        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", vpcWithWildcard)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/");
    }

    @Test
    @Order(301)
    void describeVpcsWithWildcardQuestionMark() {
        // Create a VPC with a specific tag value
        String vpcId1 = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.2.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        // Tag it with "test1"
        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", vpcId1)
            .formParam("Tag.1.Key", "Name")
            .formParam("Tag.1.Value", "test1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        // Test wildcard with question mark: test? should match test1
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "tag:Name")
            .formParam("Filter.1.Value.1", "test?")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.vpcId", equalTo(vpcId1));

        // Cleanup
        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", vpcId1)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/");
    }

    @Test
    @Order(302)
    void describeVpcsWithCidrBlockFilterAlias() {
        // "cidr" is the documented DescribeVpcs filter name for a VPC's primary CIDR block, but
        // real EC2 also honours the undocumented alias "cidr-block" (confirmed against live AWS
        // 2026-08-25: a filter naming an unrelated CIDR returns zero VPCs rather than every VPC,
        // so the service is genuinely filtering, not ignoring the name). Before this fix floci's
        // Vpc filter switch fell through its `default -> true` arm for "cidr-block" and matched
        // every VPC regardless of the requested value.
        String matching = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "172.16.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        String other = given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", "10.9.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");

        // Filtering on the matching VPC's own primary CIDR returns exactly that VPC, not the
        // whole account (which, thanks to describeDefaultVpc's default VPC and "other" above,
        // has at least two others in scope).
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "cidr-block")
            .formParam("Filter.1.Value.1", "172.16.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.size()", equalTo(1))
            .body("DescribeVpcsResponse.vpcSet.item[0].vpcId", equalTo(matching));

        // A "cidr-block" value that matches no VPC's primary CIDR must return none, not "the
        // filter was ignored, return everything".
        given()
            .formParam("Action", "DescribeVpcs")
            .formParam("Filter.1.Name", "cidr-block")
            .formParam("Filter.1.Value.1", "203.0.113.0/24")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeVpcsResponse.vpcSet.item.size()", equalTo(0));

        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", matching)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/");
        given()
            .formParam("Action", "DeleteVpc")
            .formParam("VpcId", other)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/");
    }

    @Test
    @Order(150)
    void spotInstanceLifecycle() {
        // Per-invocation tag value: DescribeSpotInstanceRequests has no owner scoping beyond
        // region, and this request's tag is never cleaned up (only cancelled). A fixed tag value
        // would match a leftover cancelled request from an earlier pass through this class in
        // the same JVM too, and since the in-memory store's scan has no defined ordering, step 3
        // below could pick either match at item[0] and assert the wrong spotInstanceRequestId.
        String spotTagValue = "SpotValue-" + UUID.randomUUID().toString().substring(0, 8);

        // 1. Request Spot Instance
        String spotRequestId = given()
            .formParam("Action", "RequestSpotInstances")
            .formParam("SpotPrice", "0.05")
            .formParam("InstanceCount", "1")
            .formParam("Type", "one-time")
            .formParam("LaunchSpecification.ImageId", "ami-0abcdef1234567890")
            .formParam("LaunchSpecification.InstanceType", "t2.micro")
            .formParam("TagSpecification.1.ResourceType", "spot-instances-request")
            .formParam("TagSpecification.1.Tag.1.Key", "SpotKey")
            .formParam("TagSpecification.1.Tag.1.Value", spotTagValue)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .contentType("application/xml")
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].spotInstanceRequestId", startsWith("sir-"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].spotPrice", equalTo("0.05"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].state", equalTo("active"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].status.code", equalTo("fulfilled"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].launchSpecification.imageId", equalTo("ami-0abcdef1234567890"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].productDescription", equalTo("Linux/UNIX"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].tagSet.item[0].key", equalTo("SpotKey"))
            .body("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].tagSet.item[0].value", equalTo(spotTagValue))
            .extract().path("RequestSpotInstancesResponse.spotInstanceRequestSet.item[0].spotInstanceRequestId");

        // 2. Describe Spot Instance Request by ID
        given()
            .formParam("Action", "DescribeSpotInstanceRequests")
            .formParam("SpotInstanceRequestId.1", spotRequestId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].spotInstanceRequestId", equalTo(spotRequestId))
            .body("DescribeSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].state", equalTo("active"));

        // 3. Describe Spot Instance Request using tag filter
        given()
            .formParam("Action", "DescribeSpotInstanceRequests")
            .formParam("Filter.1.Name", "tag:SpotKey")
            .formParam("Filter.1.Value.1", spotTagValue)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].spotInstanceRequestId", equalTo(spotRequestId));

        // 4. Cancel Spot Instance Request
        given()
            .formParam("Action", "CancelSpotInstanceRequests")
            .formParam("SpotInstanceRequestId.1", spotRequestId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("CancelSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].spotInstanceRequestId", equalTo(spotRequestId))
            .body("CancelSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].state", equalTo("cancelled"));

        // 5. Describe Spot Instance Request to verify state is cancelled
        given()
            .formParam("Action", "DescribeSpotInstanceRequests")
            .formParam("SpotInstanceRequestId.1", spotRequestId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeSpotInstanceRequestsResponse.spotInstanceRequestSet.item[0].state", equalTo("cancelled"));
    }

    private String newVpc(String cidr) {
        return given()
            .formParam("Action", "CreateVpc")
            .formParam("CidrBlock", cidr)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateVpcResponse.vpc.vpcId");
    }

    @Test
    @Order(310)
    void defaultNetworkAclCreatedWithVpc() {
        String vpc = newVpc("10.30.0.0/16");
        given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpc)
            .formParam("Filter.2.Name", "default")
            .formParam("Filter.2.Value.1", "true")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId", startsWith("acl-"))
            .body("DescribeNetworkAclsResponse.networkAclSet.item.vpcId", equalTo(vpc));
    }

    @Test
    @Order(311)
    void networkAclCreateEntryAndDelete() {
        String vpc = newVpc("10.31.0.0/16");
        String aclId = given()
            .formParam("Action", "CreateNetworkAcl")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("CreateNetworkAclResponse.networkAcl.networkAclId", startsWith("acl-"))
            .body("CreateNetworkAclResponse.networkAcl.vpcId", equalTo(vpc))
            .extract().path("CreateNetworkAclResponse.networkAcl.networkAclId");

        given()
            .formParam("Action", "CreateNetworkAclEntry")
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", "100")
            .formParam("Protocol", "6")
            .formParam("RuleAction", "allow")
            .formParam("Egress", "false")
            .formParam("CidrBlock", "0.0.0.0/0")
            .formParam("PortRange.From", "443")
            .formParam("PortRange.To", "443")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("CreateNetworkAclEntryResponse.return", equalTo("true"));

        given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("NetworkAclId.1", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId", equalTo(aclId));

        given()
            .formParam("Action", "DeleteNetworkAcl")
            .formParam("NetworkAclId", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DeleteNetworkAclResponse.return", equalTo("true"));
    }

    @Test
    @Order(312)
    void createNetworkAclEntryRejectsDuplicateButReplaceOverwrites() {
        String vpc = newVpc("10.32.0.0/16");
        String aclId = given()
            .formParam("Action", "CreateNetworkAcl")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateNetworkAclResponse.networkAcl.networkAclId");

        given()
            .formParam("Action", "CreateNetworkAclEntry")
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", "100")
            .formParam("Protocol", "6")
            .formParam("RuleAction", "allow")
            .formParam("Egress", "false")
            .formParam("CidrBlock", "0.0.0.0/0")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("CreateNetworkAclEntryResponse.return", equalTo("true"));

        // Re-creating the same rule number/direction must fail — only Replace may overwrite.
        given()
            .formParam("Action", "CreateNetworkAclEntry")
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", "100")
            .formParam("Protocol", "6")
            .formParam("RuleAction", "deny")
            .formParam("Egress", "false")
            .formParam("CidrBlock", "0.0.0.0/0")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("NetworkAclEntryAlreadyExists"));

        // Replace on the same rule number succeeds and overwrites the existing entry.
        given()
            .formParam("Action", "ReplaceNetworkAclEntry")
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", "100")
            .formParam("Protocol", "6")
            .formParam("RuleAction", "deny")
            .formParam("Egress", "false")
            .formParam("CidrBlock", "0.0.0.0/0")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("ReplaceNetworkAclEntryResponse.return", equalTo("true"));

        // Confirm the rule was actually overwritten (allow -> deny), not just that the call succeeded.
        given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("NetworkAclId.1", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeNetworkAclsResponse.networkAclSet.item.entrySet.item.find { it.ruleNumber == '100' }.ruleAction",
                    equalTo("deny"));
    }

    @Test
    @Order(313)
    void deleteNetworkAclWithAssociationFails() {
        String vpc = newVpc("10.33.0.0/16");
        given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpc)
            .formParam("CidrBlock", "10.33.1.0/24")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);

        // The subnet starts on the VPC's default NACL — grab that association ID.
        String associationId = given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpc)
            .formParam("Filter.2.Name", "default")
            .formParam("Filter.2.Value.1", "true")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("DescribeNetworkAclsResponse.networkAclSet.item.associationSet.item.networkAclAssociationId");

        String aclId = given()
            .formParam("Action", "CreateNetworkAcl")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateNetworkAclResponse.networkAcl.networkAclId");

        // Move the subnet onto the custom NACL so it now has a live association.
        given()
            .formParam("Action", "ReplaceNetworkAclAssociation")
            .formParam("AssociationId", associationId)
            .formParam("NetworkAclId", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);

        given()
            .formParam("Action", "DeleteNetworkAcl")
            .formParam("NetworkAclId", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("DependencyViolation"));
    }

    private String newNetworkAcl(String vpcId) {
        return given()
            .formParam("Action", "CreateNetworkAcl")
            .formParam("VpcId", vpcId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateNetworkAclResponse.networkAcl.networkAclId");
    }

    private void putNetworkAclEntry(String action, String aclId, int ruleNumber, boolean egress,
                                    String cidrParam, String cidr) {
        given()
            .formParam("Action", action)
            .formParam("NetworkAclId", aclId)
            .formParam("RuleNumber", String.valueOf(ruleNumber))
            .formParam("Protocol", "-1")
            .formParam("RuleAction", "allow")
            .formParam("Egress", String.valueOf(egress))
            .formParam(cidrParam, cidr)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body(action + "Response.return", equalTo("true"));
    }

    private XmlPath describeNetworkAcl(String aclId) {
        return new XmlPath(given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("NetworkAclId.1", aclId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().asString());
    }

    private static String naclEntryPath(int ruleNumber, boolean egress) {
        return "DescribeNetworkAclsResponse.networkAclSet.item.entrySet.item.find { it.ruleNumber == '"
                + ruleNumber + "' && it.egress == '" + egress + "' }";
    }

    // An entry created with only Ipv6CidrBlock reads back with that range under ipv6CidrBlock.
    @Test
    @Order(314)
    void createNetworkAclEntryKeepsIpv6CidrBlock() {
        String aclId = newNetworkAcl(newVpc("10.34.0.0/16"));
        putNetworkAclEntry("CreateNetworkAclEntry", aclId, 100, false, "CidrBlock", "0.0.0.0/0");
        putNetworkAclEntry("CreateNetworkAclEntry", aclId, 101, false, "Ipv6CidrBlock", "::/0");
        putNetworkAclEntry("CreateNetworkAclEntry", aclId, 101, true, "Ipv6CidrBlock", "::/0");

        XmlPath acl = describeNetworkAcl(aclId);

        assertEquals("0.0.0.0/0", acl.getString(naclEntryPath(100, false) + ".cidrBlock"));
        assertEquals(0, acl.getInt(naclEntryPath(100, false) + ".ipv6CidrBlock.size()"));
        for (boolean egress : new boolean[] {false, true}) {
            assertEquals("::/0", acl.getString(naclEntryPath(101, egress) + ".ipv6CidrBlock"));
            assertEquals(0, acl.getInt(naclEntryPath(101, egress) + ".cidrBlock.size()"));
        }
    }

    @Test
    @Order(314)
    void replaceNetworkAclEntrySwitchesToIpv6CidrBlock() {
        String aclId = newNetworkAcl(newVpc("10.35.0.0/16"));
        putNetworkAclEntry("CreateNetworkAclEntry", aclId, 120, false, "CidrBlock", "10.0.0.0/8");
        putNetworkAclEntry("ReplaceNetworkAclEntry", aclId, 120, false, "Ipv6CidrBlock", "2001:db8::/32");

        XmlPath acl = describeNetworkAcl(aclId);

        assertEquals("2001:db8::/32", acl.getString(naclEntryPath(120, false) + ".ipv6CidrBlock"));
        assertEquals(0, acl.getInt(naclEntryPath(120, false) + ".cidrBlock.size()"));
    }

    // The default ACL's IPv6 rule reads back as IPv6, and only ICMP entries carry an icmpTypeCode.
    @Test
    @Order(314)
    void defaultNetworkAclIpv6RuleReadsBackWithoutIcmpTypeCode() {
        String vpc = newVpc("10.42.0.0/16");
        String aclId = given()
            .formParam("Action", "DescribeNetworkAcls")
            .formParam("Filter.1.Name", "vpc-id")
            .formParam("Filter.1.Value.1", vpc)
            .formParam("Filter.2.Name", "default")
            .formParam("Filter.2.Value.1", "true")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("DescribeNetworkAclsResponse.networkAclSet.item.networkAclId");
        for (boolean egress : new boolean[] {false, true}) {
            given()
                .formParam("Action", "CreateNetworkAclEntry")
                .formParam("NetworkAclId", aclId)
                .formParam("RuleNumber", "101")
                .formParam("Protocol", "-1")
                .formParam("RuleAction", "allow")
                .formParam("Egress", String.valueOf(egress))
                .formParam("Ipv6CidrBlock", "::/0")
                .formParam("PortRange.From", "0")
                .formParam("PortRange.To", "0")
                .header("Authorization", AUTH_HEADER)
            .when().post("/")
            .then().statusCode(200);
        }

        XmlPath acl = describeNetworkAcl(aclId);

        for (boolean egress : new boolean[] {false, true}) {
            assertEquals("0.0.0.0/0", acl.getString(naclEntryPath(100, egress) + ".cidrBlock"));
            assertEquals(0, acl.getInt(naclEntryPath(100, egress) + ".ipv6CidrBlock.size()"));
            assertEquals("::/0", acl.getString(naclEntryPath(101, egress) + ".ipv6CidrBlock"));
            assertEquals(0, acl.getInt(naclEntryPath(101, egress) + ".cidrBlock.size()"));
        }
        assertEquals(0, acl.getInt(
                "DescribeNetworkAclsResponse.networkAclSet.item.entrySet.item.icmpTypeCode.size()"));
    }

    @Test
    @Order(314)
    void networkAclEntryKeepsIcmpTypeCodeOnlyForIcmp() {
        String aclId = newNetworkAcl(newVpc("10.43.0.0/16"));
        for (String[] rule : new String[][] {{"110", "1"}, {"120", "6"}}) {
            given()
                .formParam("Action", "CreateNetworkAclEntry")
                .formParam("NetworkAclId", aclId)
                .formParam("RuleNumber", rule[0])
                .formParam("Protocol", rule[1])
                .formParam("RuleAction", "allow")
                .formParam("Egress", "false")
                .formParam("CidrBlock", "0.0.0.0/0")
                .formParam("Icmp.Type", "8")
                .formParam("Icmp.Code", "-1")
                .header("Authorization", AUTH_HEADER)
            .when().post("/")
            .then().statusCode(200);
        }

        XmlPath acl = describeNetworkAcl(aclId);

        assertEquals("8", acl.getString(naclEntryPath(110, false) + ".icmpTypeCode.type"));
        assertEquals("-1", acl.getString(naclEntryPath(110, false) + ".icmpTypeCode.code"));
        assertEquals(0, acl.getInt(naclEntryPath(120, false) + ".icmpTypeCode.size()"));
    }

    @Test
    @Order(315)
    void describePrefixListsReturnsManagedS3() {
        String prefixListId = given()
            .formParam("Action", "DescribePrefixLists")
            .formParam("Filter.1.Name", "prefix-list-name")
            .formParam("Filter.1.Value.1", "com.amazonaws.us-east-1.s3")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribePrefixListsResponse.prefixListSet.item.prefixListName",
                    equalTo("com.amazonaws.us-east-1.s3"))
            .body("DescribePrefixListsResponse.prefixListSet.item.prefixListId", startsWith("pl-"))
            .extract().path("DescribePrefixListsResponse.prefixListSet.item.prefixListId");

        // The prefix-list-id filter must narrow results to the matching list only.
        given()
            .formParam("Action", "DescribePrefixLists")
            .formParam("Filter.1.Name", "prefix-list-id")
            .formParam("Filter.1.Value.1", prefixListId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribePrefixListsResponse.prefixListSet.item.prefixListId", equalTo(prefixListId))
            .body("DescribePrefixListsResponse.prefixListSet.item.prefixListName",
                    equalTo("com.amazonaws.us-east-1.s3"));
    }

    @Test
    @Order(316)
    void interfaceEndpointPrivateDnsEnabledByDefault() {
        String vpc = newVpc("10.36.0.0/16");
        String subnet = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpc)
            .formParam("CidrBlock", "10.36.1.0/24")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        given()
            .formParam("Action", "CreateVpcEndpoint")
            .formParam("VpcId", vpc)
            .formParam("ServiceName", "com.amazonaws.us-east-1.ssm")
            .formParam("VpcEndpointType", "Interface")
            .formParam("SubnetId.1", subnet)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("CreateVpcEndpointResponse.vpcEndpoint.privateDnsEnabled", equalTo("true"))
            // subnetIdSet item text must be the plain id (not a wrapped <subnetId> element),
            // otherwise the AWS SDK for Go fails to deserialize interface endpoints.
            .body("CreateVpcEndpointResponse.vpcEndpoint.subnetIdSet.item", equalTo(subnet));
    }

    @Test
    @Order(317)
    void subnetTagsFromCreateSurviveDescribe() {
        String vpc = newVpc("10.37.0.0/16");
        String subnet = given()
            .formParam("Action", "CreateSubnet")
            .formParam("VpcId", vpc)
            .formParam("CidrBlock", "10.37.1.0/24")
            .formParam("TagSpecification.1.ResourceType", "subnet")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "tagged-subnet")
            .formParam("TagSpecification.2.ResourceType", "subnet")
            .formParam("TagSpecification.2.Tag.1.Key", "omitted-value")
            .formParam("TagSpecification.2.Tag.2.Key", "explicit-empty-value")
            .formParam("TagSpecification.2.Tag.2.Value", "")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("CreateSubnetResponse.subnet.tagSet.item.find { it.key == 'Name' }.value",
                    equalTo("tagged-subnet"))
            .body("CreateSubnetResponse.subnet.tagSet.item.find { it.key == 'omitted-value' }.value",
                    equalTo(""))
            .body("CreateSubnetResponse.subnet.tagSet.item.find { it.key == 'explicit-empty-value' }.value",
                    equalTo(""))
            .extract().path("CreateSubnetResponse.subnet.subnetId");

        given()
            .formParam("Action", "DescribeSubnets")
            .formParam("SubnetId.1", subnet)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeSubnetsResponse.subnetSet.item.tagSet.item.find { it.key == 'Name' }.value",
                    equalTo("tagged-subnet"))
            .body("DescribeSubnetsResponse.subnetSet.item.tagSet.item.find { it.key == 'omitted-value' }.value",
                    equalTo(""))
            .body("DescribeSubnetsResponse.subnetSet.item.tagSet.item.find { it.key == 'explicit-empty-value' }.value",
                    equalTo(""));

        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", subnet)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.find { it.key == 'Name' }.value",
                    equalTo("tagged-subnet"))
            .body("DescribeTagsResponse.tagSet.item.find { it.key == 'omitted-value' }.value",
                    equalTo(""))
            .body("DescribeTagsResponse.tagSet.item.find { it.key == 'explicit-empty-value' }.value",
                    equalTo(""));
    }

    @Test
    @Order(318)
    void routeNatGatewayIdRoundTrips() {
        String vpc = newVpc("10.38.0.0/16");
        String rt = given()
            .formParam("Action", "CreateRouteTable")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateRouteTableResponse.routeTable.routeTableId");

        given()
            .formParam("Action", "CreateRoute")
            .formParam("RouteTableId", rt)
            .formParam("DestinationCidrBlock", "0.0.0.0/0")
            .formParam("NatGatewayId", "nat-0123456789abcdef0")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("CreateRouteResponse.return", equalTo("true"));

        given()
            .formParam("Action", "DescribeRouteTables")
            .formParam("RouteTableId.1", rt)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeRouteTablesResponse.routeTableSet.item.routeSet.item.natGatewayId",
                    equalTo("nat-0123456789abcdef0"));
    }

    @Test
    @Order(319)
    void securityGroupRuleDescribableByRuleId() {
        String vpc = newVpc("10.39.0.0/16");
        String sg = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "rule-test")
            .formParam("GroupDescription", "rule test")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");

        String ruleId = given()
            .formParam("Action", "AuthorizeSecurityGroupIngress")
            .formParam("GroupId", sg)
            .formParam("IpPermissions.1.IpProtocol", "tcp")
            .formParam("IpPermissions.1.FromPort", "443")
            .formParam("IpPermissions.1.ToPort", "443")
            .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/16")
            .formParam("TagSpecification.1.ResourceType", "security-group-rule")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "allow-https")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.securityGroupRuleId");

        // The modern aws_vpc_security_group_ingress_rule reads back by security-group-rule-id,
        // and its create-time tags must round-trip or Terraform recreates the rule every plan.
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("Filter.1.Name", "security-group-rule-id")
            .formParam("Filter.1.Value.1", ruleId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.securityGroupRuleId",
                    equalTo(ruleId))
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.tagSet.item.key",
                    equalTo("Name"))
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.tagSet.item.value",
                    equalTo("allow-https"));
    }

    @Test
    @Order(320)
    void securityGroupRuleIdParamAndFilterAreConjunctive() {
        String vpc = newVpc("10.40.0.0/16");
        String sg = given()
            .formParam("Action", "CreateSecurityGroup")
            .formParam("GroupName", "conjunctive-test")
            .formParam("GroupDescription", "conjunctive test")
            .formParam("VpcId", vpc)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateSecurityGroupResponse.groupId");

        String ruleId = given()
            .formParam("Action", "AuthorizeSecurityGroupIngress")
            .formParam("GroupId", sg)
            .formParam("IpPermissions.1.IpProtocol", "tcp")
            .formParam("IpPermissions.1.FromPort", "80")
            .formParam("IpPermissions.1.ToPort", "80")
            .formParam("IpPermissions.1.IpRanges.1.CidrIp", "10.0.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .extract().path("AuthorizeSecurityGroupIngressResponse.securityGroupRuleSet.item.securityGroupRuleId");

        // Param and filter naming different rules must intersect to nothing, not union to both.
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("SecurityGroupRuleId.1", ruleId)
            .formParam("Filter.1.Name", "security-group-rule-id")
            .formParam("Filter.1.Value.1", "sgr-00000000000000000")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet", emptyOrNullString());

        // Param and filter naming the same rule still match.
        given()
            .formParam("Action", "DescribeSecurityGroupRules")
            .formParam("SecurityGroupRuleId.1", ruleId)
            .formParam("Filter.1.Name", "security-group-rule-id")
            .formParam("Filter.1.Value.1", ruleId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then()
            .statusCode(200)
            .body("DescribeSecurityGroupRulesResponse.securityGroupRuleSet.item.securityGroupRuleId",
                    equalTo(ruleId));
    }

    @Test
    @Order(321)
    void modifyIpamUpdatesDescriptionAndOperatingRegionsOverQuery() {
        String ipamId = given()
            .formParam("Action", "CreateIpam")
            .formParam("Description", "initial-ipam")
            .formParam("OperatingRegion.1.RegionName", "us-east-1")
            .formParam("OperatingRegion.2.RegionName", "us-west-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateIpamResponse.ipam.ipamId");

        given()
            .formParam("Action", "ModifyIpam")
            .formParam("IpamId", ipamId)
            .formParam("Description", "updated-ipam")
            .formParam("AddOperatingRegion.1.RegionName", "us-west-2")
            .formParam("RemoveOperatingRegion.1.RegionName", "us-east-1")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("ModifyIpamResponse.ipam.ipamId", equalTo(ipamId))
            .body("ModifyIpamResponse.ipam.description", equalTo("updated-ipam"))
            .body("ModifyIpamResponse.ipam.operatingRegionSet.item.regionName",
                    hasItems("us-west-1", "us-west-2"));

        given()
            .formParam("Action", "DescribeIpams")
            .formParam("IpamId.1", ipamId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeIpamsResponse.ipamSet.item.description", equalTo("updated-ipam"))
            .body("DescribeIpamsResponse.ipamSet.item.operatingRegionSet.item.regionName",
                    hasItems("us-west-1", "us-west-2"))
            .body("DescribeIpamsResponse.ipamSet.item.operatingRegionSet.item.regionName",
                    not(hasItem("us-east-1")));
    }

    @Test
    @Order(322)
    void modifyIpamUnknownIdsReturnAwsErrorShape() {
        given()
            .formParam("Action", "ModifyIpam")
            .formParam("IpamId", "ipam-doesnotexist")
            .formParam("Description", "updated-ipam")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidIpamId.NotFound"));
    }

    @Test
    @Order(322)
    void describeIpamScopesReturnsTheDefaultScopesOverQuery() {
        // aws_vpc_ipam_pool reads its scope through DescribeIpamScopes before CreateIpamPool
        XmlPath created = given()
            .formParam("Action", "CreateIpam")
            .formParam("Description", "scope-ipam")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath();
        String ipamId = created.getString("CreateIpamResponse.ipam.ipamId");
        String ipamArn = created.getString("CreateIpamResponse.ipam.ipamArn");
        String scopeId = given()
            .formParam("Action", "DescribeIpams")
            .formParam("IpamId.1", ipamId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("DescribeIpamsResponse.ipamSet.item.privateDefaultScopeId");

        given()
            .formParam("Action", "DescribeIpamScopes")
            .formParam("IpamScopeId.1", scopeId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.size()", equalTo(1))
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.ipamScopeId", equalTo(scopeId))
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.ipamArn", equalTo(ipamArn))
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.ipamScopeType", equalTo("private"))
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.isDefault", equalTo("true"))
            .body("DescribeIpamScopesResponse.ipamScopeSet.item.ipamScopeArn", endsWith("ipam-scope/" + scopeId));

        // aws_vpc_ipam_pool's Read splits ipamScopeArn on "/" and reads ipamScopeType off the pool
        String poolId = given()
            .formParam("Action", "CreateIpamPool")
            .formParam("IpamScopeId", scopeId)
            .formParam("AddressFamily", "ipv4")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateIpamPoolResponse.ipamPool.ipamPoolId");
        given()
            .formParam("Action", "DescribeIpamPools")
            .formParam("IpamPoolId.1", poolId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamScopeArn", endsWith("ipam-scope/" + scopeId))
            .body("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamScopeType", equalTo("private"))
            .body("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamArn", equalTo(ipamArn))
            .body("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamRegion", equalTo("us-east-1"));

        given()
            .formParam("Action", "DescribeIpamScopes")
            .formParam("IpamScopeId.1", "ipam-scope-doesnotexist")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("InvalidIpamScopeId.NotFound"));
    }

    @Test
    @Order(3225)
    void describeIpamPoolsAppliesFiltersOverQuery() {
        String ipamId = given()
            .formParam("Action", "CreateIpam")
            .formParam("OperatingRegion.1.RegionName", "us-east-1")
            .formParam("OperatingRegion.2.RegionName", "eu-west-1")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("CreateIpamResponse.ipam.ipamId");
        String scopeId = given()
            .formParam("Action", "DescribeIpams")
            .formParam("IpamId.1", ipamId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("DescribeIpamsResponse.ipamSet.item.privateDefaultScopeId");
        String poolId = given()
            .formParam("Action", "CreateIpamPool")
            .formParam("IpamScopeId", scopeId)
            .formParam("AddressFamily", "ipv4")
            .formParam("Locale", "eu-west-1")
            .formParam("Description", "filter-target-pool")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("CreateIpamPoolResponse.ipamPool.ipamPoolId");

        // scope-id pins the query to this test's pool; the other filter is the one under test
        assertIpamPoolFilter("locale", "eu-west-1", scopeId, poolId, true);
        assertIpamPoolFilter("locale", "eu-west-9", scopeId, poolId, false);
        assertIpamPoolFilter("address-family", "ipv4", scopeId, poolId, true);
        assertIpamPoolFilter("address-family", "ipv6", scopeId, poolId, false);
        assertIpamPoolFilter("description", "filter-target-*", scopeId, poolId, true);
        assertIpamPoolFilter("description", "no-such-pool", scopeId, poolId, false);
        assertIpamPoolFilter("ipam-scope-type", "private", scopeId, poolId, true);
        assertIpamPoolFilter("ipam-scope-type", "public", scopeId, poolId, false);
        assertIpamPoolFilter("tag:Env", "prod", scopeId, poolId, false);

        // AND across two non-scope filters: locale matches, description does not
        List<String> anded = given()
            .formParam("Action", "DescribeIpamPools")
            .formParam("Filter.1.Name", "locale")
            .formParam("Filter.1.Value.1", "eu-west-1")
            .formParam("Filter.2.Name", "description")
            .formParam("Filter.2.Value.1", "no-such-pool")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().xmlPath()
            .getList("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamPoolId");
        assertEquals(List.of(), anded);

        given()
            .formParam("Action", "DescribeIpamPools")
            .formParam("Filter.1.Name", "no-such-filter")
            .formParam("Filter.1.Value.1", "x")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(400).body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    private void assertIpamPoolFilter(String name, String value, String scopeId, String poolId,
                                      boolean expectPool) {
        List<String> ids = given()
            .formParam("Action", "DescribeIpamPools")
            .formParam("Filter.1.Name", "ipam-scope-id")
            .formParam("Filter.1.Value.1", scopeId)
            .formParam("Filter.2.Name", name)
            .formParam("Filter.2.Value.1", value)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().xmlPath()
            .getList("DescribeIpamPoolsResponse.ipamPoolSet.item.ipamPoolId");
        assertEquals(expectPool ? List.of(poolId) : List.of(), ids, name + "=" + value);
    }

    @Test
    @Order(3226)
    void ipamPoolAndAllocationTagsRoundTripOverQuery() {
        String ipamId = given()
            .formParam("Action", "CreateIpam")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("CreateIpamResponse.ipam.ipamId");
        String scopeId = given()
            .formParam("Action", "DescribeIpams")
            .formParam("IpamId.1", ipamId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("DescribeIpamsResponse.ipamSet.item.privateDefaultScopeId");
        String poolId = given()
            .formParam("Action", "CreateIpamPool")
            .formParam("IpamScopeId", scopeId)
            .formParam("AddressFamily", "ipv4")
            .formParam("TagSpecification.1.ResourceType", "ipam-pool")
            .formParam("TagSpecification.1.Tag.1.Key", "team")
            .formParam("TagSpecification.1.Tag.1.Value", "red")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("CreateIpamPoolResponse.ipamPool.tagSet.item.key", equalTo("team"))
            .extract().path("CreateIpamPoolResponse.ipamPool.ipamPoolId");

        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", poolId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.key", equalTo("team"))
            .body("DescribeTagsResponse.tagSet.item.value", equalTo("red"))
            .body("DescribeTagsResponse.tagSet.item.resourceType", equalTo("ipam-pool"));

        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", poolId)
            .formParam("Tag.1.Key", "env")
            .formParam("Tag.1.Value", "dev")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        // Read back from another region: the pool resolves there by id, and its tags come with it.
        String otherRegionAuth = "AWS4-HMAC-SHA256 Credential=test/20260205/us-west-2/ec2/aws4_request";
        given()
            .formParam("Action", "DescribeIpamPools")
            .formParam("IpamPoolId.1", poolId)
            .header("Authorization", otherRegionAuth)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeIpamPoolsResponse.ipamPoolSet.item.tagSet.item.key", containsInAnyOrder("team", "env"));
        assertIpamPoolFilter("tag:env", "dev", scopeId, poolId, true);
        assertIpamPoolFilter("tag-key", "team", scopeId, poolId, true);

        given()
            .formParam("Action", "ProvisionIpamPoolCidr")
            .formParam("IpamPoolId", poolId)
            .formParam("Cidr", "10.0.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        String allocationId = given()
            .formParam("Action", "AllocateIpamPoolCidr")
            .formParam("IpamPoolId", poolId)
            .formParam("NetmaskLength", "24")
            .formParam("TagSpecification.1.ResourceType", "ipam-pool-allocation")
            .formParam("TagSpecification.1.Tag.1.Key", "team")
            .formParam("TagSpecification.1.Tag.1.Value", "red")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("AllocateIpamPoolCidrResponse.ipamPoolAllocation.tagSet.item.key", equalTo("team"))
            .extract().path("AllocateIpamPoolCidrResponse.ipamPoolAllocation.ipamPoolAllocationId");
        given()
            .formParam("Action", "GetIpamPoolAllocations")
            .formParam("IpamPoolId", poolId)
            .header("Authorization", otherRegionAuth)
        .when().post("/")
        .then().statusCode(200)
            .body("GetIpamPoolAllocationsResponse.ipamPoolAllocationSet.item.tagSet.item.value", equalTo("red"));
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", allocationId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.resourceType", equalTo("ipam-pool-allocation"));

        given()
            .formParam("Action", "DeleteIpamPool")
            .formParam("IpamPoolId", poolId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", poolId)
            .formParam("Filter.1.Value.2", allocationId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.size()", equalTo(0));
    }

    @Test
    @Order(3227)
    void anotherAccountsAllocationTagsGoWhenTheOwnerReleasesItOrDeletesThePool() {
        String ipamId = given()
            .formParam("Action", "CreateIpam")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("CreateIpamResponse.ipam.ipamId");
        String scopeId = given()
            .formParam("Action", "DescribeIpams")
            .formParam("IpamId.1", ipamId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("DescribeIpamsResponse.ipamSet.item.privateDefaultScopeId");
        String poolId = given()
            .formParam("Action", "CreateIpamPool")
            .formParam("IpamScopeId", scopeId)
            .formParam("AddressFamily", "ipv4")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200).extract().path("CreateIpamPoolResponse.ipamPool.ipamPoolId");
        given()
            .formParam("Action", "ProvisionIpamPoolCidr")
            .formParam("IpamPoolId", poolId)
            .formParam("Cidr", "10.0.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);

        String released = allocateTaggedFromSharedPool(poolId);
        given()
            .formParam("Action", "GetIpamPoolAllocations")
            .formParam("IpamPoolId", poolId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("GetIpamPoolAllocationsResponse.ipamPoolAllocationSet.item.resourceOwner", equalTo("000000000002"));
        given()
            .formParam("Action", "CreateTags")
            .formParam("ResourceId.1", released)
            .formParam("Tag.1.Key", "team")
            .formParam("Tag.1.Value", "owner")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        given()
            .formParam("Action", "ReleaseIpamPoolAllocation")
            .formParam("IpamPoolId", poolId)
            .formParam("IpamPoolAllocationId", released)
            .formParam("Cidr", "10.0.0.0/24")
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        assertNoTagsInEitherAccount(released);

        String heldByThePool = allocateTaggedFromSharedPool(poolId);
        given()
            .formParam("Action", "DeleteIpamPool")
            .formParam("IpamPoolId", poolId)
            .header("Authorization", AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200);
        assertNoTagsInEitherAccount(heldByThePool);
    }

    /** The second account allocates from the default account's pool and tags the allocation in its own account. */
    private String allocateTaggedFromSharedPool(String poolId) {
        String allocationId = given()
            .formParam("Action", "AllocateIpamPoolCidr")
            .formParam("IpamPoolId", poolId)
            .formParam("NetmaskLength", "24")
            .formParam("TagSpecification.1.ResourceType", "ipam-pool-allocation")
            .formParam("TagSpecification.1.Tag.1.Key", "team")
            .formParam("TagSpecification.1.Tag.1.Value", "workload")
            .header("Authorization", WORKLOAD_AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("AllocateIpamPoolCidrResponse.ipamPoolAllocation.resourceOwner", equalTo("000000000002"))
            .extract().path("AllocateIpamPoolCidrResponse.ipamPoolAllocation.ipamPoolAllocationId");
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-id")
            .formParam("Filter.1.Value.1", allocationId)
            .header("Authorization", WORKLOAD_AUTH_HEADER)
        .when().post("/")
        .then().statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.value", equalTo("workload"));
        return allocationId;
    }

    private void assertNoTagsInEitherAccount(String resourceId) {
        for (String auth : new String[] {AUTH_HEADER, WORKLOAD_AUTH_HEADER}) {
            given()
                .formParam("Action", "DescribeTags")
                .formParam("Filter.1.Name", "resource-id")
                .formParam("Filter.1.Value.1", resourceId)
                .header("Authorization", auth)
            .when().post("/")
            .then().statusCode(200)
                .body("DescribeTagsResponse.tagSet.item.size()", equalTo(0));
        }
    }

    @Test
    @Order(323)
    void associateIpamByoasnSuccess() {
        given()
            .formParam("Action", "AssociateIpamByoasn")
            .formParam("Asn", "65000")
            .formParam("Cidr", "10.0.0.0/16")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("AssociateIpamByoasnResponse.asnAssociation.asn", equalTo("65000"))
            .body("AssociateIpamByoasnResponse.asnAssociation.cidr", equalTo("10.0.0.0/16"))
            .body("AssociateIpamByoasnResponse.asnAssociation.state", equalTo("associated"))
            .body("AssociateIpamByoasnResponse.asnAssociation.statusMessage", equalTo(""));
    }

    @Test
    @Order(324)
    void associateIpamByoasnDryRunThrows() {
        given()
            .formParam("Action", "AssociateIpamByoasn")
            .formParam("Asn", "65000")
            .formParam("Cidr", "10.0.0.0/16")
            .formParam("DryRun", "true")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(412)
            .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
    }

    @Test
    @Order(325)
    void createIpamFullFieldsRoundTrip() {
        String id = given()
            .formParam("Action", "CreateIpam")
            .formParam("ClientToken", "create-ipam-full-325")
            .formParam("Description", "full-ipam")
            .formParam("EnablePrivateGua", "true")
            .formParam("MeteredAccount", "resource-owner")
            .formParam("Tier", "advanced")
            .formParam("OperatingRegion.1.RegionName", "us-east-1")
            .formParam("TagSpecification.1.ResourceType", "ipam")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "full")
            .header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(200)
            .body("CreateIpamResponse.ipam.enablePrivateGua", equalTo("true"))
            .body("CreateIpamResponse.ipam.meteredAccount", equalTo("resource-owner"))
            .body("CreateIpamResponse.ipam.tier", equalTo("advanced"))
            .body("CreateIpamResponse.ipam.tagSet.item.key", equalTo("Name"))
            .extract().path("CreateIpamResponse.ipam.ipamId");

        given().formParam("Action", "DescribeIpams").formParam("IpamId.1", id)
            .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200)
            .body("DescribeIpamsResponse.ipamSet.item.ipamId", equalTo(id))
            .body("DescribeIpamsResponse.ipamSet.item.tagSet.item.value", equalTo("full"));
    }

    @Test
    @Order(326)
    void createIpamDryRunDoesNotMutate() {
        given().formParam("Action", "CreateIpam").formParam("ClientToken", "dry-run-326")
            .formParam("DryRun", "true").header("Authorization", AUTH_HEADER)
        .when().post("/").then().statusCode(412)
            .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
        given().formParam("Action", "DescribeIpams").formParam("Filter.1.Name", "state")
            .formParam("Filter.1.Value.1", "create-complete")
            .header("Authorization", AUTH_HEADER).when().post("/").then().statusCode(200);
    }

    @Test
    @Order(327)
    void describeAndDisassociateIpamByoasn() {
        given().formParam("Action", "AssociateIpamByoasn").formParam("Asn", "65001")
            .formParam("Cidr", "10.1.0.0/16").header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200);
        given().formParam("Action", "DescribeIpamByoasn").header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200)
            .body("DescribeIpamByoasnResponse.byoasnSet.item.asn", hasItem("65001"));
        given().formParam("Action", "DisassociateIpamByoasn").formParam("Asn", "65001")
            .formParam("Cidr", "10.1.0.0/16").header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200)
            .body("DisassociateIpamByoasnResponse.asnAssociation.state", equalTo("disassociated"));
    }

    @Test
    @Order(328)
    void enableIpamOrganizationAdminAccountSucceedsForTheDefaultAccountCredential() {
        // LZA's Organization-stage custom resource calls this over the query protocol with the
        // same style of credential every other test in this suite uses (a non-12-digit access
        // key, which AccountContextFilter/AccountResolver resolve to the configured default
        // account). The management-account gate added alongside this test must not deny that
        // path — only a caller whose credential resolves to a DIFFERENT 12-digit account should
        // be denied.
        given().formParam("Action", "EnableIpamOrganizationAdminAccount")
            .formParam("DelegatedAdminAccountId", "111111111111")
            .header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200);
        given().formParam("Action", "DisableIpamOrganizationAdminAccount")
            .formParam("DelegatedAdminAccountId", "111111111111")
            .header("Authorization", AUTH_HEADER)
            .when().post("/").then().statusCode(200);
    }


    /**
     * The other half of "an interface's tags are its own": AWS DOES tag the interfaces
     * RunInstances creates when the request carries a TagSpecification naming
     * ResourceType=network-interface, and only then. This launches one instance with
     * both specifications and asserts each landed on its own resource.
     *
     * <p>Runs last, like the other tests that launch extra instances: the
     * DescribeNetworkInterfaces pagination tests at @Order(92) assert on exact ENI
     * counts, so the instance is terminated before this returns.
     */
    @Test
    @Order(323)
    void runInstancesTagsTheInterfaceOnlyWhenTheSpecificationNamesIt() {
        String taggedInstanceId = given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-12345678")
            .formParam("InstanceType", "t3.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("TagSpecification.1.ResourceType", "instance")
            .formParam("TagSpecification.1.Tag.1.Key", "Name")
            .formParam("TagSpecification.1.Tag.1.Value", "eni-tagspec-instance")
            .formParam("TagSpecification.2.ResourceType", "network-interface")
            .formParam("TagSpecification.2.Tag.1.Key", "Name")
            .formParam("TagSpecification.2.Tag.1.Value", "eni-tagspec-interface")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");

        String eniId = given()
            .formParam("Action", "DescribeNetworkInterfaces")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", taggedInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item.size()", equalTo(1))
            // the interface's own specification, and not the instance's
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].tagSet.item[0].key",
                    equalTo("Name"))
            .body("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].tagSet.item[0].value",
                    equalTo("eni-tagspec-interface"))
            .body(not(containsString("eni-tagspec-instance")))
            .extract().path("DescribeNetworkInterfacesResponse.networkInterfaceSet.item[0].networkInterfaceId");

        // The launch-time interface tag must also surface through DescribeTags under its own
        // resource type: eni- ids classify as network-interface, not as an unknown type the
        // resource-type filter then drops. Pinned to the interface's id, not just the tag pair,
        // so the whole RunInstances -> createTags -> DescribeTags path is exercised.
        given()
            .formParam("Action", "DescribeTags")
            .formParam("Filter.1.Name", "resource-type")
            .formParam("Filter.1.Value.1", "network-interface")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body("DescribeTagsResponse.tagSet.item.find { it.resourceId == '" + eniId + "' }.key",
                    equalTo("Name"))
            .body("DescribeTagsResponse.tagSet.item.find { it.resourceId == '" + eniId + "' }.value",
                    equalTo("eni-tagspec-interface"))
            .body("DescribeTagsResponse.tagSet.item.find { it.resourceId == '" + eniId + "' }.resourceType",
                    equalTo("network-interface"));

        given()
            .formParam("Action", "DescribeInstances")
            .formParam("InstanceId.1", taggedInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("eni-tagspec-instance"));

        given()
            .formParam("Action", "TerminateInstances")
            .formParam("InstanceId.1", taggedInstanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200);
    }

    @Test
    @Order(329)
    void runInstancesRootBlockDeviceMappingOverridesAmiRootVolumeType() {
        // ami-0abcdef1234567890 is gp2-rooted at /dev/xvda; a root mapping overrides it.
        assertEquals("gp3", rootVolumeType(launch(Map.of(
            "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
            "BlockDeviceMapping.1.Ebs.VolumeSize", "8",
            "BlockDeviceMapping.1.Ebs.VolumeType", "gp3"))));
        assertEquals("gp2", rootVolumeType(launch(Map.of())));
    }

    @Test
    @Order(330)
    void runInstancesLaunchTemplateRootMappingOverridesAmiAndYieldsToRequest() {
        String templateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "gp3-root-template")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        assertEquals("gp3", rootVolumeType(launch(Map.of("LaunchTemplate.LaunchTemplateId", templateId))));
        // A request mapping for the same device wins over the template's.
        assertEquals("io1", rootVolumeType(launch(Map.of(
            "LaunchTemplate.LaunchTemplateId", templateId,
            "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
            "BlockDeviceMapping.1.Ebs.VolumeType", "io1",
            "BlockDeviceMapping.1.Ebs.Iops", "100"))));
    }

    @Test
    @Order(331)
    void runInstancesRejectsAnUnknownBlockDeviceMappingVolumeType() {
        given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("BlockDeviceMapping.1.DeviceName", "/dev/xvda")
            .formParam("BlockDeviceMapping.1.Ebs.VolumeType", "gp9")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("UnknownVolumeType"))
            .body("Response.Errors.Error.Message", equalTo("Unsupported volume type 'gp9' for volume creation."));
    }

    @Test
    @Order(332)
    void runInstancesKeepsTemplateDevicesTheRequestDoesNotName() {
        String templateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "gp3-root-data-request-template")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The request maps only a data device, so the template's root mapping still applies.
        assertEquals("gp3", rootVolumeType(launch(Map.of(
            "LaunchTemplate.LaunchTemplateId", templateId,
            "BlockDeviceMapping.1.DeviceName", "/dev/xvdb",
            "BlockDeviceMapping.1.Ebs.VolumeSize", "10",
            "BlockDeviceMapping.1.Ebs.VolumeType", "io1",
            "BlockDeviceMapping.1.Ebs.Iops", "100"))));
    }

    @Test
    @Order(334)
    void runInstancesRequestEntryForATemplateDeviceChangesOnlyWhatItSets() {
        String templateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "gp3-root-size-override-template")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // The request resizes the root but names no type, so the template's gp3 stands.
        assertEquals("gp3", rootVolumeType(launch(Map.of(
            "LaunchTemplate.LaunchTemplateId", templateId,
            "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
            "BlockDeviceMapping.1.Ebs.VolumeSize", "20"))));
    }

    @Test
    @Order(333)
    void launchTemplateWithAnUnknownVolumeTypeIsStoredButFailsAtLaunch() {
        String templateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "unknown-volume-type-template")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvdb")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp9")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParam("LaunchTemplate.LaunchTemplateId", templateId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(400)
            .body("Response.Errors.Error.Code", equalTo("UnknownVolumeType"))
            .body("Response.Errors.Error.Message", equalTo("Unsupported volume type 'gp9' for volume creation."));
    }

    @Test
    @Order(335)
    void runInstancesNoDeviceRootMappingFallsBackToAmiRootVolumeType() {
        String templateId = given()
            .formParam("Action", "CreateLaunchTemplate")
            .formParam("LaunchTemplateName", "gp3-root-nodevice-template")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.DeviceName", "/dev/xvda")
            .formParam("LaunchTemplateData.BlockDeviceMapping.1.Ebs.VolumeType", "gp3")
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("CreateLaunchTemplateResponse.launchTemplate.launchTemplateId");

        // NoDevice removes the template's root mapping, so the AMI's gp2 root applies.
        assertEquals("gp2", rootVolumeType(launch(Map.of(
            "LaunchTemplate.LaunchTemplateId", templateId,
            "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
            "BlockDeviceMapping.1.NoDevice", ""))));
    }

    @Test
    @Order(336)
    void runInstancesIgnoresVolumeTypeOnANoDeviceMapping() {
        // The device is removed regardless of the assigned value, so gp9 is never validated.
        assertEquals("gp2", rootVolumeType(launch(Map.of(
            "BlockDeviceMapping.1.DeviceName", "/dev/xvda",
            "BlockDeviceMapping.1.NoDevice", "",
            "BlockDeviceMapping.1.Ebs.VolumeType", "gp9"))));
    }

    private String launch(Map<String, String> params) {
        return given()
            .formParam("Action", "RunInstances")
            .formParam("ImageId", "ami-0abcdef1234567890")
            .formParam("InstanceType", "t2.micro")
            .formParam("MinCount", "1")
            .formParam("MaxCount", "1")
            .formParams(params)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
    }

    /** The type of the instance's root volume, ami-0abcdef1234567890's /dev/xvda; data devices also get volumes. */
    private String rootVolumeType(String instanceId) {
        return given()
            .formParam("Action", "DescribeVolumes")
            .formParam("Filter.1.Name", "attachment.instance-id")
            .formParam("Filter.1.Value.1", instanceId)
            .header("Authorization", AUTH_HEADER)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().path("DescribeVolumesResponse.volumeSet.item.find { it.attachmentSet.item.device == '/dev/xvda' }"
                    + ".volumeType");
    }
}

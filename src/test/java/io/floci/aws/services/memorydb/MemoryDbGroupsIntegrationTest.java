package io.floci.aws.services.memorydb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Vpc;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class MemoryDbGroupsIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String INVALID = "InvalidParameterValueException";
    private static final String COMBINATION = "InvalidParameterCombinationException";
    private static final String IDENTIFIER_RULE = "The parameter ParameterGroupName is not a valid identifier. "
            + "Identifiers must begin with a letter; must contain only ASCII letters, digits, and hyphens; and must "
            + "not end with a hyphen or contain two consecutive hyphens.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aParameterGroupGoesThroughItsLifeAsRecordedWithAws() {
        String arn = "arn:aws:memorydb:us-east-1:" + account + ":parametergroup/orders";
        memorydb("CreateParameterGroup", "{\"ParameterGroupName\":\"Orders\",\"Family\":\"MEMORYDB_VALKEY7\"}")
                .statusCode(200).body("ParameterGroup", equalTo(Map.of("Name", "orders",
                        "Family", "memorydb_valkey7", "Description", " ", "ARN", arn)));
        Map<String, String> defaults = values("default.memorydb-valkey7");
        assertEquals(defaults, values("orders"));

        update("orders", Map.of("maxmemory-policy", "allkeys-lru", "timeout", "20")).statusCode(200)
                .body("ParameterGroup.Name", equalTo("orders"));
        Map<String, String> expected = new HashMap<>(defaults);
        expected.putAll(Map.of("maxmemory-policy", "allkeys-lru", "timeout", "20"));
        assertEquals(expected, values("orders"));
        parameters("orders").body("Parameters.find { it.Name == 'timeout' }", equalTo(Map.of("Name", "timeout",
                "Value", "20", "Source", "user", "DataType", "integer", "AllowedValues", "0,20-",
                "MinimumEngineVersion", "7.2.6", "Description",
                "Close connection if client is idle for a given number of seconds, or never if 0")))
                .body("Parameters.find { it.Name == 'notify-keyspace-events' }", not(hasKey("Value")));

        memorydb("ResetParameterGroup", "{\"ParameterGroupName\":\"orders\",\"ParameterNames\":[\"timeout\"]}")
                .statusCode(200);
        expected.put("timeout", "0");
        assertEquals(expected, values("orders"));
        memorydb("ResetParameterGroup", "{\"ParameterGroupName\":\"orders\",\"AllParameters\":true}").statusCode(200);
        assertEquals(defaults, values("orders"));

        memorydb("DeleteParameterGroup", "{\"ParameterGroupName\":\"orders\"}").statusCode(200)
                .body("ParameterGroup.ARN", equalTo(arn));
        assertRefused(memorydb("DescribeParameterGroups", "{\"ParameterGroupName\":\"orders\"}"),
                "ParameterGroupNotFoundFault", "Parameter Group not found.");
    }

    @Test
    void everyFamilyHasItsParametersAndDefaultGroup() {
        memorydb("DescribeParameterGroups", "{\"MaxResults\":100}").statusCode(200)
                .body("ParameterGroups.Name", hasItems("default.memorydb-redis6", "default.memorydb-redis7",
                        "default.memorydb-valkey7", "default.memorydb-valkey7.search"));
        for (String family : List.of("memorydb_redis6", "memorydb_redis7", "memorydb_valkey7")) {
            String name = family.replace('_', '-');
            createGroup(name, family).statusCode(200);
            assertEquals(values("default." + name), values(name), family);
        }
        assertEquals("yes", values("default.memorydb-valkey7.search").get("search-enabled"));
        assertRefused(createGroup("other", "memorydb_redis99"), INVALID,
                "ParameterGroupFamily memorydb_redis99 is not a valid parameter group family.");
    }

    @Test
    void aRefusedChangeLeavesTheGroupAsItWas() {
        createGroup("orders", "memorydb_valkey7").statusCode(200);
        Map<String, String> before = values("orders");
        String policies = "volatile-lru,allkeys-lru,volatile-lfu,allkeys-lfu,volatile-random,allkeys-random,"
                + "volatile-ttl,noeviction";
        assertRefused(update("orders", Map.of("maxmemory-policy", "bogus")), INVALID,
                "invalid parameter value, allowed values are:" + policies);
        assertRefused(update("orders", Map.of("timeout", "19")), INVALID, "value:19 is outside of range:0,20-");
        assertRefused(update("orders", Map.of("timeout", "-5")), INVALID, "value:-5 is outside of range:0,20-");
        assertRefused(update("orders", Map.of("timeout", "abc")), INVALID, "invalid integer value: abc");
        assertRefused(update("orders", Map.of("no-such-param", "1")), INVALID,
                "Could not find parameter with name: no-such-param");
        String timeout = "{\"ParameterName\":\"timeout\",\"ParameterValue\":\"100\"}";
        assertRefused(updateWith("orders", timeout + "," + timeout), INVALID,
                "Duplicate parameters specified in the same call");
        assertRefused(updateWith("orders", IntStream.range(0, 21).mapToObj(i -> timeout)
                .collect(Collectors.joining(","))), COMBINATION,
                "Cannot modify more than 20 parameters in a single request");
        assertRefused(updateWith("orders", timeout
                + ",{\"ParameterName\":\"activedefrag\",\"ParameterValue\":\"maybe\"}"), INVALID,
                "invalid parameter value, allowed values are:yes,no");
        assertRefused(update("default.memorydb-valkey7", Map.of("timeout", "300")), INVALID,
                "Cannot modify a default parameter group.");
        assertRefused(update("absent", Map.of("timeout", "300")), "ParameterGroupNotFoundFault",
                "ParameterGroup not found: absent");

        assertRefused(memorydb("ResetParameterGroup", "{\"ParameterGroupName\":\"orders\"}"), COMBINATION,
                "Must specify either ResetAllParameters or a list of parameters to reset.");
        assertRefused(memorydb("ResetParameterGroup", "{\"ParameterGroupName\":\"orders\",\"AllParameters\":true,"
                + "\"ParameterNames\":[\"timeout\"]}"), COMBINATION,
                "May not specify both ResetAllParameters and a list of parameters to reset.");
        assertRefused(memorydb("ResetParameterGroup", "{\"ParameterGroupName\":\"orders\","
                + "\"ParameterNames\":[\"no-such-param\"]}"), INVALID,
                "The following parameters are not defined for the specified group: no-such-param");
        assertRefused(memorydb("DeleteParameterGroup", "{\"ParameterGroupName\":\"default.memorydb-valkey7\"}"),
                INVALID, IDENTIFIER_RULE);
        assertEquals(before, values("orders"));

        assertRefused(createGroup("orders", "memorydb_valkey7"), "ParameterGroupAlreadyExistsFault",
                "Parameter Group already exists.");
        assertRefused(createGroup("orders-", "memorydb_valkey7"), INVALID, IDENTIFIER_RULE);
        createGroup("a".repeat(255), "memorydb_valkey7").statusCode(200);
        assertRefused(createGroup("a".repeat(256), "memorydb_valkey7"), INVALID, "The parameter ParameterGroupName is "
                + "not a valid identifier because it is longer than 255 characters.");
        assertRefused(memorydb("CreateParameterGroup", "{\"ParameterGroupName\":\"long\","
                + "\"Family\":\"memorydb_valkey7\",\"Description\":\"" + "d".repeat(256) + "\"}"), INVALID,
                "Description is too long. Maximum length is 255");
    }

    @Test
    void listsArePaged() {
        assertRefused(memorydb("DescribeParameterGroups", "{\"MaxResults\":19}"), INVALID,
                "Invalid value for max results. Must be between 20 and 100");
        assertRefused(memorydb("DescribeSubnetGroups", "{\"MaxResults\":101}"), INVALID,
                "Invalid value for max records. Must be between 20 and 100");
        String group = "{\"ParameterGroupName\":\"default.memorydb-valkey7\",\"MaxResults\":20";
        JsonPath first = memorydb("DescribeParameters", group + "}").statusCode(200)
                .body("Parameters", hasSize(20)).extract().jsonPath();
        JsonPath second = memorydb("DescribeParameters", group + ",\"NextToken\":\"" + first.getString("NextToken")
                + "\"}").statusCode(200).body("Parameters", hasSize(20)).extract().jsonPath();
        memorydb("DescribeParameters", group + ",\"NextToken\":\"" + second.getString("NextToken") + "\"}")
                .statusCode(200).body("Parameters", hasSize(1)).body("NextToken", nullValue());
        memorydb("DescribeParameters", "{\"ParameterGroupName\":\"default.memorydb-redis6\",\"NextToken\":\""
                + first.getString("NextToken") + "\"}").statusCode(400);
    }

    @Test
    void aSubnetGroupIsReplacedAsAWhole() {
        Network network = network();
        String name = "orders";
        Map<String, Object> first = subnet(network.first());
        memorydb("CreateSubnetGroup", "{\"SubnetGroupName\":\"Orders\",\"SubnetIds\":[\"" + network.first() + "\",\""
                + network.first() + "\"]}").statusCode(200)
                .body("SubnetGroup", equalTo(Map.of("Name", name, "VpcId", network.vpc(), "Subnets", List.of(first),
                        "SupportedNetworkTypes", List.of("ipv4"),
                        "ARN", "arn:aws:memorydb:us-east-1:" + account + ":subnetgroup/" + name)));
        assertRefused(memorydb("CreateSubnetGroup", "{\"SubnetGroupName\":\"orders\",\"SubnetIds\":[\""
                + network.first() + "\"]}"), "SubnetGroupAlreadyExistsFault", "Subnet group orders already exists.");

        memorydb("UpdateSubnetGroup", "{\"SubnetGroupName\":\"orders\",\"SubnetIds\":[\"" + network.second() + "\",\""
                + network.first() + "\"]}").statusCode(200)
                .body("SubnetGroup.Subnets.Identifier", contains(network.second(), network.first()));
        assertRefused(memorydb("UpdateSubnetGroup", "{\"SubnetGroupName\":\"orders\","
                + "\"SubnetIds\":[\"subnet-0123456789abcdef0\"]}"), INVALID,
                "The provided input subnet ids are invalid : [subnet-0123456789abcdef0].");
        assertRefused(memorydb("UpdateSubnetGroup", "{\"SubnetGroupName\":\"orders\"}"), INVALID,
                "No modifications were requested.");
        assertRefused(memorydb("CreateSubnetGroup", "{\"SubnetGroupName\":\"mixed\",\"SubnetIds\":[\""
                + network.first() + "\",\"" + network().first() + "\"]}"), "InvalidSubnet",
                "The subnets of a subnet group must be in the same VPC.");
        memorydb("UpdateSubnetGroup", "{\"SubnetGroupName\":\"orders\",\"Description\":\"for orders\"}")
                .statusCode(200);
        memorydb("DescribeSubnetGroups", "{\"SubnetGroupName\":\"orders\"}").statusCode(200)
                .body("SubnetGroups[0].Description", equalTo("for orders"))
                .body("SubnetGroups[0].Subnets.Identifier", contains(network.second(), network.first()));

        memorydb("DeleteSubnetGroup", "{\"SubnetGroupName\":\"orders\"}").statusCode(200)
                .body("SubnetGroup", not(hasKey("SupportedNetworkTypes")))
                .body("SubnetGroup.Subnets[0]", not(hasKey("SupportedNetworkTypes")));
        assertRefused(memorydb("DescribeSubnetGroups", "{\"SubnetGroupName\":\"orders\"}"),
                "SubnetGroupNotFoundFault", "Subnet group orders not found.");
    }

    @Test
    void aSubnetGroupSupportsTheNetworkTypesItsSubnetsShare() {
        Ec2Client ec2 = ec2();
        Vpc first = ipv6Vpc(ec2);
        Vpc second = ipv6Vpc(ec2);
        String ipv4 = subnetIn(ec2, first.vpcId(), "10.72.1.0/24", "us-east-1a");
        String dual = ec2.createSubnet(request -> request.vpcId(first.vpcId()).cidrBlock("10.72.2.0/24")
                .ipv6CidrBlock(subnetRange(first))).subnet().subnetId();
        String ipv6 = ec2.createSubnet(request -> request.vpcId(second.vpcId()).ipv6Native(true)
                .ipv6CidrBlock(subnetRange(second))).subnet().subnetId();
        String besideIpv6 = subnetIn(ec2, second.vpcId(), "10.72.1.0/24", "us-east-1a");

        createSubnetGroup("dual", dual).statusCode(200)
                .body("SubnetGroup.SupportedNetworkTypes", contains("dual_stack", "ipv4"));
        createSubnetGroup("both", ipv4, dual).statusCode(200)
                .body("SubnetGroup.SupportedNetworkTypes", contains("ipv4"));
        createSubnetGroup("six", ipv6).statusCode(200)
                .body("SubnetGroup.SupportedNetworkTypes", contains("ipv6"));
        assertRefused(createSubnetGroup("none", besideIpv6, ipv6), "SubnetNotAllowedFault",
                "The subnets of a subnet group must support a common network type.");
    }

    private static Vpc ipv6Vpc(Ec2Client ec2) {
        String id = ec2.createVpc(request -> request.cidrBlock("10.72.0.0/16").amazonProvidedIpv6CidrBlock(true))
                .vpc().vpcId();
        return ec2.describeVpcs(request -> request.vpcIds(id)).vpcs().getFirst();
    }

    private static String subnetRange(Vpc vpc) {
        return vpc.ipv6CidrBlockAssociationSet().getFirst().ipv6CidrBlock().replace("/56", "/64");
    }

    private ValidatableResponse createSubnetGroup(String name, String... subnets) {
        return memorydb("CreateSubnetGroup", "{\"SubnetGroupName\":\"" + name + "\",\"SubnetIds\":[\""
                + String.join("\",\"", subnets) + "\"]}");
    }

    @Test
    void aClusterKeepsTheGroupsItUses() {
        createGroup("orders", "memorydb_valkey7").statusCode(200);
        createGroup("older", "memorydb_redis6").statusCode(200);
        memorydb("CreateSubnetGroup", "{\"SubnetGroupName\":\"orders\",\"SubnetIds\":[\"" + network().first()
                + "\"]}").statusCode(200);
        assertRefused(createCluster("\"ParameterGroupName\":\"absent\""), "ParameterGroupNotFoundFault",
                "ParameterGroup not found: absent");
        assertRefused(createCluster("\"ParameterGroupName\":\"older\""), COMBINATION,
                "Expected a parameter group of family memorydb_valkey7 but found one of family memorydb_redis6.");
        assertRefused(createCluster("\"SubnetGroupName\":\"absent\""), COMBINATION, "Subnet Group not found.");
        memorydb("DescribeClusters", "{}").statusCode(200).body("Clusters", hasSize(0));

        createCluster("\"SubnetGroupName\":\"orders\"").statusCode(200)
                .body("Cluster.ParameterGroupName", equalTo("default.memorydb-valkey7"))
                .body("Cluster.ParameterGroupStatus", equalTo("in-sync"))
                .body("Cluster.SubnetGroupName", equalTo("orders"));
        memorydb("UpdateCluster", "{\"ClusterName\":\"orders\",\"ParameterGroupName\":\"orders\"}").statusCode(200)
                .body("Cluster.ParameterGroupName", equalTo("orders"));
        assertRefused(memorydb("DeleteParameterGroup", "{\"ParameterGroupName\":\"orders\"}"),
                "InvalidParameterGroupStateFault", "Parameter group orders is used by a cluster.");
        assertRefused(memorydb("DeleteSubnetGroup", "{\"SubnetGroupName\":\"orders\"}"),
                "SubnetGroupInUseFault", "Subnet group orders is used by a cluster.");

        memorydb("DeleteCluster", "{\"ClusterName\":\"orders\"}").statusCode(200);
        memorydb("DeleteParameterGroup", "{\"ParameterGroupName\":\"orders\"}").statusCode(200);
        memorydb("DeleteSubnetGroup", "{\"SubnetGroupName\":\"orders\"}").statusCode(200);
    }

    @Test
    void tagsMergeAndARefusedChangeKeepsThem() {
        String arn = memorydb("CreateParameterGroup", "{\"ParameterGroupName\":\"tagged\","
                + "\"Family\":\"memorydb_redis7\",\"Tags\":[{\"Key\":\"keep\",\"Value\":\"1\"}]}").statusCode(200)
                .extract().path("ParameterGroup.ARN");
        List<Map<String, String>> merged = List.of(Map.of("Key", "keep", "Value", "2"),
                Map.of("Key", "bare", "Value", ""));
        String resource = "{\"ResourceArn\":\"" + arn + "\"";
        memorydb("TagResource", resource + ",\"Tags\":[{\"Key\":\"keep\",\"Value\":\"2\"},{\"Key\":\"bare\"}]}")
                .statusCode(200).body("TagList", equalTo(merged));
        assertRefused(memorydb("UntagResource", resource + ",\"TagKeys\":[\"keep\",\"absent\"]}"),
                "TagNotFoundFault", "Failing request. These tags are not present : absent");
        assertRefused(memorydb("TagResource", resource + ",\"Tags\":[{\"Key\":\"aws:owner\",\"Value\":\"x\"}]}"),
                INVALID, "Tag keys cannot start with the reserved prefix \"aws:\".");
        String tooMany = IntStream.range(0, 49).mapToObj(i -> "{\"Key\":\"k" + i + "\"}")
                .collect(Collectors.joining(","));
        memorydb("TagResource", resource + ",\"Tags\":[" + tooMany + "]}").statusCode(400)
                .body("__type", equalTo("TagQuotaPerResourceExceeded"));
        memorydb("ListTags", resource + "}").statusCode(200).body("TagList", equalTo(merged));

        assertRefused(memorydb("TagResource", resource.replace("tagged", "default.memorydb-redis7")
                + ",\"Tags\":[{\"Key\":\"k\",\"Value\":\"v\"}]}"), INVALID,
                "Tagging on default resources is not supported");
        assertRefused(memorydb("ListTags", resource.replace("parametergroup", "widget") + "}"), "InvalidARNFault",
                "Resource Type is either not supported or invalid.");
        assertRefused(memorydb("ListTags", resource.replace("tagged", "absent") + "}"),
                "ParameterGroupNotFoundFault", "absent is not present");
        assertRefused(memorydb("ListTags", resource.replace(REGION, "eu-west-1") + "}"), INVALID,
                "Please check the region or customer ID specified in the request.");
        assertRefused(memorydb("ListTags", resource.replace(account, TestAccounts.randomId()) + "}"), INVALID,
                "The resource ARN does not belong to the caller's account.");
    }

    private record Network(String vpc, String first, String second) {
    }

    private Ec2Client ec2() {
        Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1);
        cleanup.register(ec2::close);
        return ec2;
    }

    private Network network() {
        Ec2Client ec2 = ec2();
        String vpc = ec2.createVpc(request -> request.cidrBlock("10.71.0.0/16")).vpc().vpcId();
        return new Network(vpc, subnetIn(ec2, vpc, "10.71.1.0/24", "us-east-1a"),
                subnetIn(ec2, vpc, "10.71.2.0/24", "us-east-1b"));
    }

    private static String subnetIn(Ec2Client ec2, String vpc, String cidr, String zone) {
        return ec2.createSubnet(request -> request.vpcId(vpc).cidrBlock(cidr).availabilityZone(zone))
                .subnet().subnetId();
    }

    private static Map<String, Object> subnet(String id) {
        return Map.of("Identifier", id, "AvailabilityZone", Map.of("Name", "us-east-1a"),
                "SupportedNetworkTypes", List.of("ipv4"));
    }

    private ValidatableResponse createGroup(String name, String family) {
        return memorydb("CreateParameterGroup",
                "{\"ParameterGroupName\":\"" + name + "\",\"Family\":\"" + family + "\"}");
    }

    private ValidatableResponse createCluster(String groups) {
        cleanup.register(() -> memorydb("DeleteCluster", "{\"ClusterName\":\"orders\"}"));
        return memorydb("CreateCluster", "{\"ClusterName\":\"orders\",\"NodeType\":\"db.t4g.small\","
                + "\"ACLName\":\"open-access\",\"Engine\":\"valkey\",\"EngineVersion\":\"7.2\"," + groups + "}");
    }

    private ValidatableResponse update(String name, Map<String, String> values) {
        return updateWith(name, values.entrySet().stream()
                .map(value -> "{\"ParameterName\":\"" + value.getKey() + "\",\"ParameterValue\":\"" + value.getValue()
                        + "\"}").collect(Collectors.joining(",")));
    }

    private ValidatableResponse updateWith(String name, String values) {
        return memorydb("UpdateParameterGroup",
                "{\"ParameterGroupName\":\"" + name + "\",\"ParameterNameValues\":[" + values + "]}");
    }

    private ValidatableResponse parameters(String group) {
        return memorydb("DescribeParameters", "{\"ParameterGroupName\":\"" + group + "\"}").statusCode(200);
    }

    private Map<String, String> values(String group) {
        List<Map<String, String>> parameters = parameters(group).extract().path("Parameters");
        Map<String, String> values = new HashMap<>();
        parameters.forEach(parameter -> values.put(parameter.get("Name"), parameter.get("Value")));
        return values;
    }

    private ValidatableResponse memorydb(String action, String body) {
        return given().header("Authorization", auth(account, REGION, "memorydb"))
                .contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AmazonMemoryDB." + action)
                .body(body).post("/").then();
    }

    private static void assertRefused(ValidatableResponse response, String code, String message) {
        response.statusCode(400).body("__type", equalTo(code)).body("message", equalTo(message));
    }
}

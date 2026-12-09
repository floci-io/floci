package io.floci.aws.services.opensearch;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DryRunMode;
import software.amazon.awssdk.services.opensearch.model.OpenSearchPartitionInstanceType;
import software.amazon.awssdk.services.opensearch.model.UpdateDomainConfigResponse;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * UpdateDomainConfig and UpdateElasticsearchDomainConfig with {@code DryRun} change nothing and answer with the
 * domain's configuration as it is. As on AWS (measured in us-east-1), the domain is looked up first, and a
 * {@code DryRun} that isn't a boolean or an unknown {@code DryRunMode} is refused before the lookup.
 */
@QuarkusTest
class OpenSearchUpdateDomainConfigDryRunIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=AKID/20261207/us-east-1/es/aws4_request";
    private static final String DOMAINS = "/2021-01-01/opensearch/domain";
    private static final String LEGACY_DOMAINS = "/2015-01-01/es/domain";
    private static final String DOMAIN = "dry-run-cfg";

    @AfterEach
    void cleanup() {
        given().header("Authorization", AUTH).when().delete(DOMAINS + "/" + DOMAIN);
    }

    @Test
    void aDryRunChangesNothingAndAnswersWithTheConfigurationAsItIs() {
        createDomain();
        String before = config();

        given().contentType("application/json").header("Authorization", AUTH).body("""
                {"DryRun": true, "DryRunMode": "Basic", "EngineVersion": "OpenSearch_2.17",
                 "ClusterConfig": {"InstanceType": "r7g.large.search", "InstanceCount": 3},
                 "EBSOptions": {"VolumeSize": 50},
                 "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "false"}}
                """).when().post(DOMAINS + "/" + DOMAIN + "/config").then().statusCode(200)
                .body("DryRunResults.DeploymentType", equalTo("Blue/Green"))
                .body("DryRunResults.Message", equalTo("This change will require a blue/green deployment."))
                .body("DomainConfig.EngineVersion.Options", equalTo("OpenSearch_2.19"))
                .body("DomainConfig.ClusterConfig.Options.InstanceType", equalTo("m5.large.search"))
                .body("DomainConfig.ClusterConfig.Options.InstanceCount", equalTo(1))
                .body("DomainConfig.EBSOptions.Options.VolumeSize", equalTo(10));

        assertEquals(before, config());
    }

    @Test
    void aLegacyDryRunChangesNothing() {
        createDomain();
        String before = config();

        given().contentType("application/json").header("Authorization", AUTH).body("""
                {"DryRun": true, "ElasticsearchClusterConfig": {"InstanceCount": 4}}
                """).when().post(LEGACY_DOMAINS + "/" + DOMAIN + "/config").then().statusCode(200)
                .body("DryRunResults.DeploymentType", equalTo("DynamicUpdate"))
                .body("DryRunResults.Message", nullValue())
                .body("DomainConfig.ElasticsearchClusterConfig.Options.InstanceCount", equalTo(1));

        assertEquals(before, config());
    }

    /** Measured on AWS: the strings "true" and "false" are read as booleans. */
    @Test
    void aDryRunGivenAsTheStringTrueIsAnswered() {
        createDomain();
        String before = config();

        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"DryRun\": \"true\", \"ClusterConfig\": {\"InstanceCount\": 2}}")
                .when().post(DOMAINS + "/" + DOMAIN + "/config").then().statusCode(200)
                .body("DryRunResults.DeploymentType", equalTo("DynamicUpdate"));

        assertEquals(before, config());
    }

    /** Measured on AWS: an unknown domain is refused on a dry run, through both APIs. */
    @ParameterizedTest
    @CsvSource({DOMAINS, LEGACY_DOMAINS})
    void aDryRunOnAnUnknownDomainIsRefused(String domains) {
        given().contentType("application/json").header("Authorization", AUTH).body("{\"DryRun\": true}")
                .when().post(domains + "/no-such-dry-run-domain/config").then().statusCode(409)
                .body("__type", equalTo("ResourceNotFoundException"));
    }

    /** Measured on AWS: each is refused before the (unknown) domain is looked up. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "{\"DryRun\": \"maybe\"}|SerializationException|Unexpected token received from parser",
            "{\"DryRun\": 1}|SerializationException|NUMBER_VALUE cannot be converted to Boolean",
            "{\"DryRun\": true, \"DryRunMode\": \"Nope\"}|ValidationException|1 validation error detected: Value 'Nope'"
                    + " at 'dryRunMode' failed to satisfy constraint: Member must satisfy enum value set:"
                    + " [Verbose, Basic]",
            "{\"DryRun\": true, \"DryRunMode\": {\"a\": 1}}|SerializationException"
                    + "|Start of structure or map found where not expected",
            "{\"DryRun\": true, \"DryRunMode\": 5}|SerializationException|NUMBER_VALUE cannot be converted to String",
            "{\"DryRun\": true, \"DryRunMode\": true}|SerializationException|TRUE_VALUE cannot be converted to String"
    })
    void aMalformedDryRunIsRefusedBeforeTheLookup(String body, String type, String message) {
        given().contentType("application/json").header("Authorization", AUTH).body(body)
                .when().post(DOMAINS + "/no-such-dry-run-domain/config").then().statusCode(400)
                .body("__type", equalTo(type))
                .body("message", equalTo(message));
    }

    /** Measured on AWS: an array where the mode belongs is refused with no message. */
    @Test
    void aDryRunModeGivenAsAnArrayIsRefusedBeforeTheLookup() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"DryRun\": true, \"DryRunMode\": [\"Basic\"]}")
                .when().post(DOMAINS + "/no-such-dry-run-domain/config").then().statusCode(400)
                .body("__type", equalTo("SerializationException"))
                .body("message", nullValue());
    }

    /**
     * The deployment type, read from the developer guide's lists against the domain as it is (OpenSearch_2.19, one
     * m5.large.search node, a 10 GiB gp2 volume): {@code None} for no change, a member set to the value it has
     * included.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{}|None",
        "{\"EngineVersion\": \"OpenSearch_2.19\", \"ClusterConfig\": {\"InstanceCount\": 1}}|None",
        "{\"EBSOptions\": {\"VolumeSize\": 20}}|DynamicUpdate",
        "{\"EBSOptions\": {\"VolumeSize\": 5}}|Blue/Green",
        "{\"EBSOptions\": {\"VolumeType\": \"gp3\"}}|Blue/Green",
        "{\"AccessPolicies\": \"{\\\"Version\\\": \\\"2012-10-17\\\", \\\"Statement\\\": []}\"}|DynamicUpdate",
        "{\"DomainEndpointOptions\": {\"EnforceHTTPS\": true}}|DynamicUpdate",
        "{\"ClusterConfig\": {\"DedicatedMasterEnabled\": true}}|Blue/Green",
        "{\"ClusterConfig\": {\"ZoneAwarenessEnabled\": true}}|Blue/Green",
        "{\"EncryptionAtRestOptions\": {\"Enabled\": true}}|Blue/Green",
        "{\"ClusterConfig\": {\"InstanceCount\": 2}, \"AdvancedOptions\": {\"indices.fielddata.cache.size\": \"40\"}}|Blue/Green"
    })
    void aDryRunAnswersTheDeploymentTheChangeWouldTake(String change, String deploymentType) {
        createDomain();
        String body = change.equals("{}") ? "{\"DryRun\": true}" : "{\"DryRun\": true, " + change.substring(1);

        given().contentType("application/json").header("Authorization", AUTH).body(body)
                .when().post(DOMAINS + "/" + DOMAIN + "/config").then().statusCode(200)
                .body("DryRunResults.DeploymentType", equalTo(deploymentType));
    }

    /** The SDK's own request and response: the dry run results read back, and the domain stays as it was. */
    @Test
    void anSdkDryRunChangesNothing() {
        createDomain();
        String before = config();
        try (OpenSearchClient openSearch = AwsTestClients.create(OpenSearchClient.builder(), "000000000000",
                Region.US_EAST_1)) {
            UpdateDomainConfigResponse answer = openSearch.updateDomainConfig(r -> r.domainName(DOMAIN)
                    .dryRun(true).dryRunMode(DryRunMode.VERBOSE)
                    .clusterConfig(c -> c.instanceType(OpenSearchPartitionInstanceType.R6_G_LARGE_SEARCH)
                            .instanceCount(3)));

            assertEquals("Blue/Green", answer.dryRunResults().deploymentType());
            assertEquals(1, answer.domainConfig().clusterConfig().options().instanceCount());
        }
        assertEquals(before, config());
    }

    private static void createDomain() {
        given().contentType("application/json").header("Authorization", AUTH)
                .body("{\"DomainName\": \"" + DOMAIN + "\", \"EngineVersion\": \"OpenSearch_2.19\"}")
                .when().post(DOMAINS).then().statusCode(200);
    }

    private static String config() {
        return given().header("Authorization", AUTH).when().get(DOMAINS + "/" + DOMAIN + "/config")
                .then().statusCode(200).extract().asString();
    }
}

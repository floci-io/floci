package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.codedeploy.CodeDeployClient;
import software.amazon.awssdk.services.codedeploy.model.DeploymentConfigDoesNotExistException;
import software.amazon.awssdk.services.codedeploy.model.DeploymentConfigInfo;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

@QuarkusTest
class CloudFormationCodeDeployDeploymentConfigIntegrationTest {

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void createsARealLambdaCanaryConfigurationAndDeletesItWithTheStack(String region) {
        String stack = "cfn-deployment-config-" + UUID.randomUUID();
        String name = "canary-" + UUID.randomUUID();
        try (CloudFormationClient cfn = AwsTestClients.create(
                CloudFormationClient.builder(), "000000000000", Region.of(region));
             CodeDeployClient deployments = AwsTestClients.create(
                     CodeDeployClient.builder(), "000000000000", Region.of(region))) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, """
                        {"Parameters":{"Percentage":{"Type":"Number","Default":25}},
                         "Resources":{"Config":{"Type":"AWS::CodeDeploy::DeploymentConfig","Properties":{
                           "DeploymentConfigName":"%s","ComputePlatform":"Lambda",
                           "TrafficRoutingConfig":{"Type":"TimeBasedCanary","TimeBasedCanary":{
                             "CanaryPercentage":{"Ref":"Percentage"},"CanaryInterval":5}}}}},
                         "Outputs":{"Config":{"Value":{"Ref":"Config"}}}}
                        """.formatted(name), "CREATE_COMPLETE");
                DeploymentConfigInfo config = deployments.getDeploymentConfig(request -> request.deploymentConfigName(name))
                        .deploymentConfigInfo();
                assertEquals(name, CfnStackWaits.output(created, "Config"));
                assertEquals(name, config.deploymentConfigName());
                assertNotNull(config.deploymentConfigId());
                assertEquals("Lambda", config.computePlatformAsString());
                assertEquals("TimeBasedCanary", config.trafficRoutingConfig().typeAsString());
                assertEquals(25, config.trafficRoutingConfig().timeBasedCanary().canaryPercentage());
                assertEquals(5, config.trafficRoutingConfig().timeBasedCanary().canaryInterval());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertThrows(DeploymentConfigDoesNotExistException.class,
                    () -> deployments.getDeploymentConfig(request -> request.deploymentConfigName(name)));
        }
    }
}

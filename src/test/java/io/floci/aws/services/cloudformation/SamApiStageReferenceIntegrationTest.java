package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetBasePathMappingResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SamApiStageReferenceIntegrationTest {

    @ParameterizedTest
    @CsvSource({
            "BasePathMapping, {\"Ref\":\"Api.Stage\"}, CREATE_COMPLETE",
            "Mapping, {\"Ref\":\"Api.Stage\"}, CREATE_COMPLETE",
            "BasePathMapping, \"absent\", ROLLBACK_COMPLETE"
    })
    void mappingToSamStage(String mappingId, String stageExpression, String expectedStatus) {
        String stack = "rest-stage-order-" + UUID.randomUUID();
        String domain = stack + ".example.test";
        String template = """
                {
                  "Transform": "AWS::Serverless-2016-10-31",
                  "Parameters": {"StageName": {"Type": "String", "Default": "gamma"}},
                  "Resources": {
                    "Api": {
                      "Type": "AWS::Serverless::Api",
                      "Properties": {
                        "StageName": {"Ref": "StageName"},
                        "DefinitionBody": {
                          "swagger": "2.0",
                          "info": {"title": "stage-order", "version": "1"},
                          "paths": {}
                        }
                      }
                    },
                    "Domain": {
                      "Type": "AWS::ApiGateway::DomainName",
                      "Properties": {
                        "DomainName": "%s",
                        "EndpointConfiguration": {"Types": ["REGIONAL"]},
                        "RegionalCertificateArn": "arn:aws:acm:us-east-1:000000000000:certificate/test"
                      }
                    },
                    "%s": {
                      "Type": "AWS::ApiGateway::BasePathMapping",
                      "Properties": {
                        "DomainName": {"Ref": "Domain"},
                        "RestApiId": {"Ref": "Api"},
                        "BasePath": "v1",
                        "Stage": %s
                      }
                    }
                  }
                }
                """.formatted(domain, mappingId, stageExpression);
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient gateway = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1)) {
            String stackId = cf.createStack(r -> r.stackName(stack).templateBody(template)).stackId();
            try {
                CfnStackWaits.awaitStatus(cf, stackId, expectedStatus);
                if ("CREATE_COMPLETE".equals(expectedStatus)) {
                    String apiId = cf.describeStackResource(r -> r.stackName(stackId).logicalResourceId("Api"))
                            .stackResourceDetail().physicalResourceId();
                    GetBasePathMappingResponse mapping = gateway.getBasePathMapping(r ->
                            r.domainName(domain).basePath("v1"));
                    assertEquals(apiId, mapping.restApiId());
                    assertEquals("gamma", mapping.stage());
                } else {
                    assertTrue(cf.describeStackEvents(r -> r.stackName(stackId)).stackEvents().stream()
                            .anyMatch(e -> mappingId.equals(e.logicalResourceId())
                                    && "Invalid stage identifier specified".equals(e.resourceStatusReason())));
                }
            } finally {
                CfnStackWaits.deleteStack(cf, stackId);
            }
        }
    }
}

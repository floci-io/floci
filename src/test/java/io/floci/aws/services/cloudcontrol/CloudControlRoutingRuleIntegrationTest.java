package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.CustomDomain;
import io.floci.aws.services.apigateway.model.RoutingRule;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.RegistryType;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.services.cloudcontrol.CloudControlRequests.JSON;
import static io.floci.aws.services.cloudcontrol.CloudControlRequests.cloudControl;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudControlRoutingRuleIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::ApiGatewayV2::RoutingRule";
    private static final String DOMAIN = "cloudcontrol-routing-rule.example.internal";
    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-4333-8444-555555555555";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Inject
    ApiGatewayService apiGateway;

    @Test
    void stackOutputsReferToTheLiveRuleAndDeletingTheStackRemovesIt() {
        String stack = "gateway-routing-rule-outputs";
        String name = "stack-routing.example.com";
        String api = apiGateway.createRestApi(REGION, Map.of("name", stack)).getId();
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            apiGateway.createDeployment(REGION, api, Map.of("stageName", "prod"));
            CustomDomain domain = apiGateway.createDomainName(REGION, Map.of("domainName", name,
                    "regionalCertificateArn", CERTIFICATE_ARN, "routingMode", "ROUTING_RULE_ONLY"));
            String template = """
                    {"Resources":{"Rule":{"Type":"AWS::ApiGatewayV2::RoutingRule","Properties":{
                      "DomainNameArn":"%s","Priority":10,"Conditions":[],
                      "Actions":[{"InvokeApi":{"ApiId":"%s","Stage":"prod"}}]}}},
                     "Outputs":{"RuleRef":{"Value":{"Ref":"Rule"}},
                       "Arn":{"Value":{"Fn::GetAtt":["Rule","RoutingRuleArn"]}},
                       "Id":{"Value":{"Fn::GetAtt":["Rule","RoutingRuleId"]}}}}
                    """.formatted(apiGateway.domainNameArn(REGION, domain), api);
            cfn.createStack(request -> request.stackName(stack).templateBody(template));
            try {
                Map<String, String> outputs = CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE").outputs().stream()
                        .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
                RoutingRule rule = apiGateway.listRoutingRules(REGION, name, null).getFirst();
                assertEquals(rule.routingRuleId(), outputs.get("RuleRef"));
                assertEquals(rule.routingRuleArn(), outputs.get("Arn"));
                assertEquals(rule.routingRuleId(), outputs.get("Id"));
            } finally {
                cfn.deleteStack(request -> request.stackName(stack));
                CfnStackWaits.awaitStackDeleted(stack);
            }
            assertTrue(apiGateway.listRoutingRules(REGION, name, null).isEmpty());
        } finally {
            apiGateway.deleteDomainName(REGION, name);
            apiGateway.deleteRestApi(REGION, api);
        }
    }

    @Test
    void schemaAndCloudControlCrudUseTheRoutingRuleArn() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            JsonNode schema = MAPPER.readTree(cfn.describeType(req -> req.type(RegistryType.RESOURCE).typeName(TYPE))
                    .schema());
            assertEquals("/properties/RoutingRuleArn", schema.path("primaryIdentifier").get(0).stringValue());
        }
        String apiId = apiGateway.createRestApi(REGION, Map.of("name", "cloudcontrol-routing-rule",
                "endpointConfiguration", Map.of("types", List.of("PRIVATE")))).getId();
        try {
            apiGateway.createDeployment(REGION, apiId, Map.of("stageName", "prod"));
            CustomDomain domain = apiGateway.createDomainName(REGION, Map.of("domainName", DOMAIN,
                    "certificateArn", CERTIFICATE_ARN, "securityPolicy", "TLS_1_2", "routingMode", "ROUTING_RULE_ONLY",
                    "endpointConfiguration", Map.of("types", List.of("PRIVATE"))));
            try {
                String desiredState = """
                        {"DomainNameArn":"%s","Priority":100,
                         "Conditions":[{"MatchBasePaths":{"AnyOf":["orders"]}}],
                         "Actions":[{"InvokeApi":{"ApiId":"%s","Stage":"prod","StripBasePath":true}}]}
                        """.formatted(apiGateway.domainNameArn(REGION, domain), apiId);
                ObjectNode request = MAPPER.createObjectNode().put("TypeName", TYPE);
                JsonNode created = awaitSuccess("CreateResource", request.deepCopy().put("DesiredState", desiredState));
                String identifier = created.path("Identifier").stringValue();
                request.put("Identifier", identifier);
                try {
                    JsonNode model = MAPPER.readTree(created.path("ResourceModel").stringValue());
                    String ruleId = model.path("RoutingRuleId").stringValue();
                    assertEquals(identifier, model.path("RoutingRuleArn").stringValue());
                    assertEquals(List.of("orders"),
                            apiGateway.getRoutingRule(REGION, DOMAIN, domain.getDomainNameId(), ruleId)
                                    .conditions().getFirst().matchBasePaths().anyOf());

                    awaitSuccess("UpdateResource", request.deepCopy().put("PatchDocument", """
                            [{"op":"replace","path":"/Priority","value":200}]
                            """));
                    String read = cloudControl("GetResource", request, null).statusCode(200).extract().asString();
                    JsonNode properties = MAPPER.readTree(MAPPER.readTree(read)
                            .at("/ResourceDescription/Properties").stringValue());
                    assertEquals(ruleId, properties.path("RoutingRuleId").stringValue());
                    assertEquals(200, properties.path("Priority").intValue());
                    assertEquals(200, apiGateway.getRoutingRule(REGION, DOMAIN, domain.getDomainNameId(), ruleId)
                            .priority());
                    apiGateway.putRoutingRule(REGION, DOMAIN, domain.getDomainNameId(), ruleId,
                            Map.of("priority", 300, "conditions", List.of(), "actions", List.of(
                                    Map.of("invokeApi", Map.of("apiId", apiId, "stage", "prod")))));
                    String updated = cloudControl("GetResource", request, null).statusCode(200).extract().asString();
                    assertEquals(300, MAPPER.readTree(MAPPER.readTree(updated)
                            .at("/ResourceDescription/Properties").stringValue()).path("Priority").intValue());
                    ObjectNode list = MAPPER.createObjectNode().put("TypeName", TYPE).put("ResourceModel",
                            MAPPER.createObjectNode().put("DomainNameArn", apiGateway.domainNameArn(REGION, domain))
                                    .toString());
                    String listed = cloudControl("ListResources", list, null).statusCode(200).extract().asString();
                    assertEquals(300, MAPPER.readTree(MAPPER.readTree(listed)
                            .at("/ResourceDescriptions/0/Properties").stringValue()).path("Priority").intValue());
                } finally {
                    String deleted = cloudControl("DeleteResource", request, null).statusCode(200).extract().asString();
                    assertEquals("SUCCESS", MAPPER.readTree(deleted).at("/ProgressEvent/OperationStatus").stringValue());
                }
                assertTrue(apiGateway.listRoutingRules(REGION, DOMAIN, domain.getDomainNameId()).isEmpty());
            } finally {
                apiGateway.deleteDomainName(REGION, DOMAIN, domain.getDomainNameId());
            }
        } finally {
            apiGateway.deleteRestApi(REGION, apiId);
        }
    }

    private static JsonNode awaitSuccess(String action, ObjectNode request) {
        String response = cloudControl(action, request, null).statusCode(200).extract().asString();
        String token = MAPPER.readTree(response).at("/ProgressEvent/RequestToken").stringValue();
        JsonNode progress = CloudControlWaits.awaitCreateProgress(token, JSON, null, Duration.ofSeconds(5));
        assertEquals("SUCCESS", progress.path("OperationStatus").stringValue(), progress::toString);
        return progress;
    }
}

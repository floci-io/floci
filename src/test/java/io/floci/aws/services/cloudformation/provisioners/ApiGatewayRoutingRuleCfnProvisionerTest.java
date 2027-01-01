package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.RoutingRule;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ApiGatewayRoutingRuleCfnProvisionerTest {
    @Test
    void privateRuleUsesDomainIdAndPublishesBothRegistryAttributes() {
        String domain = "api.example.internal";
        String arn = "arn:aws:apigateway:us-east-1:000000000000:/domainnames/" + domain + "+abc";
        String ruleArn = arn + "/routingrules/r1";
        ApiGatewayService gateway = mock(ApiGatewayService.class);
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> JsonNodes.asText((JsonNode) inv.getArgument(0)));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        ProvisionContext ctx = new ProvisionContext(engine, "us-east-1", "000000000000", "stack", null);
        JsonNode props = JacksonConfig.jsonMapper().readTree("""
                {"DomainNameArn":"%s","Priority":1,"Conditions":[],
                 "Actions":[{"InvokeApi":{"ApiId":"api","Stage":"prod"}}]}
                """.formatted(arn));
        Map<String, Object> expected = Map.of("priority", 1, "conditions", List.of(), "actions",
                List.of(Map.of("invokeApi", Map.of("apiId", "api", "stage", "prod"))));
        when(gateway.putRoutingRule("us-east-1", domain, "abc", null, expected))
                .thenReturn(new RoutingRule("r1", ruleArn, 1, List.of(), List.of()));
        StackResource resource = new StackResource();
        resource.setLogicalId("Rule");
        resource.setResourceType(ApiGatewayRoutingRuleCfnProvisioner.TYPE);
        resource.setAttributes(new HashMap<>());
        ApiGatewayRoutingRuleCfnProvisioner provisioner = new ApiGatewayRoutingRuleCfnProvisioner(gateway);
        provisioner.provision(resource, props, ctx);
        assertEquals(ruleArn, resource.getPhysicalId());
        assertEquals(ruleArn, resource.getAttributes().get("RoutingRuleArn"));
        assertEquals("r1", resource.getAttributes().get("RoutingRuleId"));
        provisioner.delete(resource, "us-east-1");
        verify(gateway).deleteRoutingRule("us-east-1", domain, "abc", "r1");
    }
}

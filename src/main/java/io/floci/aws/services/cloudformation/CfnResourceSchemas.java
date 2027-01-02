package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.VendoredResources;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;

/** Public resource provider schemas served by the CloudFormation registry. */
final class CfnResourceSchemas {

    // From AWS's published CloudFormation resource provider schemas for us-east-1.
    // https://schema.cloudformation.us-east-1.amazonaws.com/aws-apigatewayv2-routingrule.json
    private static final String PATH = "cloudformation/aws-apigatewayv2-routingrule.json";
    private static final Schema ROUTING_RULE = VendoredResources.read(PATH, "RoutingRule schema", stream -> {
        String json = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        JsonNode schema = JacksonConfig.jsonMapper().readTree(json);
        return new Schema(VendoredResources.text(PATH, schema, "typeName"),
                VendoredResources.text(PATH, schema, "description"),
                VendoredResources.text(PATH, schema, "sourceUrl"), json);
    });

    private CfnResourceSchemas() {
    }

    static Schema routingRule() {
        return ROUTING_RULE;
    }

    record Schema(String typeName, String description, String sourceUrl, String json) {
    }
}

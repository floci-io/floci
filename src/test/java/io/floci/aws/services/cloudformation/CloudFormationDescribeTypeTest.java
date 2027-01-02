package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.w3c.dom.Document;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CloudFormationDescribeTypeTest {

    private static final String TYPE_NAME = "AWS::ApiGatewayV2::RoutingRule";
    private static final String REGION = "us-gov-west-1";
    private static final String TYPE_ARN =
            "arn:aws-us-gov:cloudformation:us-gov-west-1::type/resource/AWS-ApiGatewayV2-RoutingRule";
    private final CloudFormationQueryHandler handler = new CloudFormationQueryHandler(null, null, null, null, null);

    @Test
    void returnsThePublishedRoutingRuleSchemaByTypeName() throws Exception {
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Type", "RESOURCE");
        params.putSingle("TypeName", TYPE_NAME);
        try (Response response = handler.handle("DescribeType", params, REGION)) {
            assertEquals(200, response.getStatus());
            Document xml = XmlParser.parseDocument(response.getEntity().toString());
            assertEquals(TYPE_ARN, text(xml, "Arn"));
            assertEquals("RESOURCE", text(xml, "Type"));
            assertEquals(TYPE_NAME, text(xml, "TypeName"));
            assertEquals("PUBLIC", text(xml, "Visibility"));
            assertTrue(!text(xml, "RequestId").isBlank());

            JsonNode schema = JacksonConfig.jsonMapper().readTree(text(xml, "Schema"));
            assertEquals(TYPE_NAME, schema.path("typeName").stringValue());
            assertEquals("/properties/RoutingRuleArn", schema.path("primaryIdentifier").get(0).stringValue());
            assertEquals("/properties/DomainNameArn", schema.path("createOnlyProperties").get(0).stringValue());
            assertEquals("integer", schema.at("/properties/Priority/type").stringValue());
            assertEquals("#/definitions/ActionInvokeApi", schema.at("/definitions/Action/properties/InvokeApi/$ref")
                    .stringValue());
            assertTrue(schema.at("/definitions/MatchHeaderValue/properties/Header/description").stringValue()
                    .contains("&"));
        }
    }

    @Test
    void resolvesThePublicArnAndRejectsAnUnknownType() throws Exception {
        MultivaluedHashMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Arn", TYPE_ARN);
        try (Response response = handler.handle("DescribeType", params, REGION)) {
            assertEquals(200, response.getStatus());
        }
        params.clear();
        params.putSingle("Type", "RESOURCE");
        params.putSingle("TypeName", "AWS::Example::Missing");
        try (Response response = handler.handle("DescribeType", params, REGION)) {
            assertEquals(404, response.getStatus());
            assertEquals("TypeNotFoundException",
                    text(XmlParser.parseDocument(response.getEntity().toString()), "Code"));
        }
    }

    private static String text(Document xml, String element) {
        return xml.getElementsByTagName(element).item(0).getTextContent();
    }
}

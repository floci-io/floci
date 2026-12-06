package io.floci.aws.services.cloudformation;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The resource types a create or update names in {@code ResourceTypes}, against the types its template creates: a
 * type is named by itself or by a name ending in {@code ::*} for every type under it, and a template resource of a
 * type left out fails the stack.
 */
class CloudFormationResourceTypesTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void aTypeIsNamedByItselfOrByANameEndingInAWildcardAboveIt() {
        assertTrue(CloudFormationService.declaresResourceType(List.of("AWS::EC2::Instance"), "AWS::EC2::Instance"));
        assertTrue(CloudFormationService.declaresResourceType(List.of("AWS::EC2::*"), "AWS::EC2::Instance"));
        assertTrue(CloudFormationService.declaresResourceType(List.of("AWS::*"), "AWS::EC2::Instance"));
        assertTrue(CloudFormationService.declaresResourceType(List.of("Custom::*"), "Custom::MyCustomInstance"));

        assertFalse(CloudFormationService.declaresResourceType(List.of("AWS::EC2::Instance"), "AWS::EC2::VPC"));
        assertFalse(CloudFormationService.declaresResourceType(List.of("AWS::EC2::*"), "AWS::EC2Fleet::Fleet"));
        assertFalse(CloudFormationService.declaresResourceType(List.of("AWS::*"), "Custom::MyCustomInstance"));
        assertFalse(CloudFormationService.declaresResourceType(List.of("AWS::EC2"), "AWS::EC2::Instance"));
    }

    @Test
    void aResourceOfATypeLeftOutFailsTheStackAndNamesIt() throws Exception {
        JsonNode resources = MAPPER.readTree("""
            {"Queue": {"Type": "AWS::SQS::Queue"}, "Role": {"Type": "AWS::IAM::Role"}}
            """);

        String reason = CloudFormationService.undeclaredResourceType(resources, Map.of(), List.of("AWS::SQS::*"));

        assertEquals("Resource type AWS::IAM::Role of resource Role is not among the ResourceTypes the request"
                + " specified.", reason);
        assertNull(CloudFormationService.undeclaredResourceType(resources, Map.of(),
                List.of("AWS::SQS::Queue", "AWS::IAM::*")));
    }

    @Test
    void aRequestNamingNoTypesAndAResourceNotCreatedNeedNoNaming() throws Exception {
        JsonNode resources = MAPPER.readTree("""
            {"Queue": {"Type": "AWS::SQS::Queue"},
             "Role": {"Type": "AWS::IAM::Role", "Condition": "WithRole"}}
            """);

        assertNull(CloudFormationService.undeclaredResourceType(resources, Map.of(), List.of()));
        assertNull(CloudFormationService.undeclaredResourceType(resources, Map.of("WithRole", false),
                List.of("AWS::SQS::Queue")));
        assertEquals("Resource type AWS::IAM::Role of resource Role is not among the ResourceTypes the request"
                + " specified.", CloudFormationService.undeclaredResourceType(resources, Map.of("WithRole", true),
                List.of("AWS::SQS::Queue")));
    }
}

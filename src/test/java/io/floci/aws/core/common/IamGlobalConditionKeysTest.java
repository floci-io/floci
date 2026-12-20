package io.floci.aws.core.common;

import io.floci.aws.core.common.IamGlobalConditionKeys.ArnType;
import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class IamGlobalConditionKeysTest {

    @Test
    void eachPrincipalTakesTheTypeItsRowOfThePrincipalKeyValuesTableGives() {
        assertEquals("Account", IamGlobalConditionKeys.principalType("AWS account root user"));
        assertEquals("User", IamGlobalConditionKeys.principalType("IAM user"));
        assertEquals("FederatedUser", IamGlobalConditionKeys.principalType("AWS STS federated user principal"));
        assertEquals("AssumedRole", IamGlobalConditionKeys.principalType("Assumed role"));
        assertEquals("AssumedRole", IamGlobalConditionKeys.principalType("Role assigned to an Amazon EC2 instance"));
    }

    @Test
    void aPrincipalTheTableHasNoRowOfIsRefused() {
        assertThrows(IllegalStateException.class, () -> IamGlobalConditionKeys.principalType("Assumed Role"));
    }

    @Test
    void eachKeyARequestThroughAVpcEndpointCarriesTakesWhatItsEntrySaysFromTheEndpoint() {
        assertEquals(Set.of("aws:SourceVpce"), IamGlobalConditionKeys.endpointKeys(EndpointValue.ID));
        assertEquals(Set.of("aws:SourceVpc"), IamGlobalConditionKeys.endpointKeys(EndpointValue.VPC));
        assertEquals(Set.of("aws:SourceVpcArn"), IamGlobalConditionKeys.endpointKeys(EndpointValue.VPC_ARN));
        assertEquals(Set.of("aws:VpcSourceIp"), IamGlobalConditionKeys.endpointKeys(EndpointValue.REQUESTER_ADDRESS));
        assertEquals(Set.of("aws:VpceAccount"), IamGlobalConditionKeys.endpointKeys(EndpointValue.OWNER));
        assertEquals(Set.of("aws:VpceOrgID"), IamGlobalConditionKeys.endpointKeys(EndpointValue.OWNER_ORGANIZATION));
        assertEquals(Set.of("aws:VpceOrgPaths"),
                IamGlobalConditionKeys.endpointKeys(EndpointValue.OWNER_ORGANIZATION_PATH));
    }

    @Test
    void aKeyListingTheServicesSupportingItIsCarriedOnlyForTheirActionsBesideThoseItExcepts() {
        assertTrue(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceVpce", "kms:Decrypt"));
        assertTrue(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceVpcArn", "s3:GetObject"));
        assertTrue(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceVpcArn", "iam:GetRole"));
        assertFalse(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceVpcArn", "iam:PassRole"));
        assertFalse(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceVpcArn", null));
        assertFalse(IamGlobalConditionKeys.carriedThroughEndpoint("aws:SourceIp", "s3:GetObject"));
        assertTrue(IamGlobalConditionKeys.notCarriedThroughEndpoint("aws:SourceIp"));
        assertFalse(IamGlobalConditionKeys.notCarriedThroughEndpoint("aws:SecureTransport"));
    }

    @Test
    void aGatewayEndpointServesTheServiceItsPageNamesInTheRegionItWasCreatedIn() {
        assertEquals(Optional.of("com.amazonaws.eu-west-1.s3"),
                IamGlobalConditionKeys.gatewayEndpointServiceName("s3", "eu-west-1"));
        assertEquals(Optional.of("com.amazonaws.us-east-1.dynamodb"),
                IamGlobalConditionKeys.gatewayEndpointServiceName("dynamodb", "us-east-1"));
        assertEquals(Optional.empty(), IamGlobalConditionKeys.gatewayEndpointServiceName("sqs", "us-east-1"));
        assertTrue(IamGlobalConditionKeys.defaultEndpointPolicy().contains("\"Principal\":\"*\""));
    }

    @Test
    void theArnOfTheEndpointsVpcIsOfTheResourceTypeItsKeysExampleMatches() {
        assertEquals(Optional.of(new ArnType("ec2", "vpc")),
                IamGlobalConditionKeys.endpointArnType(EndpointValue.VPC_ARN));
        assertEquals(Optional.empty(), IamGlobalConditionKeys.endpointArnType(EndpointValue.ID));
    }
}

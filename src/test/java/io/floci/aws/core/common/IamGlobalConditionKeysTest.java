package io.floci.aws.core.common;

import io.floci.aws.core.common.IamGlobalConditionKeys.ArnType;
import io.floci.aws.core.common.IamGlobalConditionKeys.EndpointValue;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
    void eachOtherKeyIsTheOneItsEntrySaysTakesItsValueFrom() {
        assertEquals("aws:PrincipalArn", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ARN));
        assertEquals("aws:PrincipalAccount", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ACCOUNT));
        assertEquals("aws:PrincipalOrgID", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ORG_ID));
        assertEquals("aws:PrincipalOrgPaths", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ORG_PATHS));
        assertEquals("aws:PrincipalType", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_TYPE));
        assertEquals("aws:userid", IamGlobalConditionKeys.key(ValueSource.PRINCIPAL_ID));
        assertEquals("aws:username", IamGlobalConditionKeys.key(ValueSource.USER_NAME));
        assertEquals("aws:PrincipalIsAWSService", IamGlobalConditionKeys.key(ValueSource.SERVICE_PRINCIPAL));
        assertEquals("aws:PrincipalServiceName", IamGlobalConditionKeys.key(ValueSource.SERVICE_PRINCIPAL_NAME));
        assertEquals("aws:PrincipalServiceNamesList",
                IamGlobalConditionKeys.key(ValueSource.SERVICE_PRINCIPAL_NAMES));
        assertEquals("aws:SourceAccount", IamGlobalConditionKeys.key(ValueSource.SOURCE_ACCOUNT));
        assertEquals("aws:SourceArn", IamGlobalConditionKeys.key(ValueSource.SOURCE_ARN));
        assertEquals("aws:TokenIssueTime", IamGlobalConditionKeys.key(ValueSource.TOKEN_ISSUE_TIME));
        assertEquals("aws:MultiFactorAuthAge", IamGlobalConditionKeys.key(ValueSource.MFA_AGE));
        assertEquals("aws:MultiFactorAuthPresent", IamGlobalConditionKeys.key(ValueSource.MFA_PRESENT));
        assertEquals("aws:SourceIdentity", IamGlobalConditionKeys.key(ValueSource.SOURCE_IDENTITY));
        assertEquals("aws:CurrentTime", IamGlobalConditionKeys.key(ValueSource.REQUEST_TIME));
        assertEquals("aws:EpochTime", IamGlobalConditionKeys.key(ValueSource.REQUEST_EPOCH_TIME));
        assertEquals("aws:TagKeys", IamGlobalConditionKeys.key(ValueSource.REQUEST_TAG_KEYS));
        assertEquals("aws:ResourceAccount", IamGlobalConditionKeys.key(ValueSource.RESOURCE_ACCOUNT));
        assertTrue(Arrays.stream(ValueSource.values())
                .allMatch(source -> IamGlobalConditionKeys.keys(source).size() == 1));
    }

    @Test
    void theKeyOfOneTagGivesItsNameBeforeTheTagsKeyAndNoOtherKeyDoes() {
        assertEquals("aws:RequestTag/", IamGlobalConditionKeys.tagKeyPrefix(ValueSource.REQUEST_TAG));
        assertEquals("aws:ResourceTag/", IamGlobalConditionKeys.tagKeyPrefix(ValueSource.RESOURCE_TAG));
        assertEquals("aws:PrincipalTag/", IamGlobalConditionKeys.tagKeyPrefix(ValueSource.PRINCIPAL_TAG));
        assertThrows(IllegalStateException.class, () -> IamGlobalConditionKeys.tagKeyPrefix(ValueSource.PRINCIPAL_ARN));
    }

    @Test
    void aValueIsWrittenUnderEachKeyThatTakesItsSource() {
        Map<String, List<String>> context = new HashMap<>();
        IamGlobalConditionKeys.put(context, ValueSource.SOURCE_ARN, List.of("arn:aws:sns:us-east-1:111122223333:t"));
        assertEquals(Map.of("aws:SourceArn", List.of("arn:aws:sns:us-east-1:111122223333:t")), context);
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

    /**
     * The policy simulator page lists {@code aws:PrincipalOrgMasterAccountId} in the organization context it fills in,
     * and the global condition keys page has no entry for it: it is the member of AWS Organizations'
     * {@code Organization} named as it is after {@code aws:PrincipalOrg}, its {@code MasterAccountId}.
     */
    @Test
    void aKeyOfAContextThePageHasNoEntryForIsTheMemberOfItsStructureNamedAsItIs() {
        assertEquals(Map.of("Organization", Map.of("aws:PrincipalOrgMasterAccountId", "MasterAccountId")),
                IamGlobalConditionKeys.contextMembers());
    }
}

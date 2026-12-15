package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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
}

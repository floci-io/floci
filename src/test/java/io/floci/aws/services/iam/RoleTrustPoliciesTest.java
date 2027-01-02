package io.floci.aws.services.iam;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RoleTrustPoliciesTest {

    @Test
    void aServiceLinkedRoleTrustsItsServiceInTheFormIamAnswers() {
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Action\":[\"sts:AssumeRole\"],\"Effect\":\"Allow\","
                        + "\"Principal\":{\"Service\":[\"es.amazonaws.com\"]}}]}",
                RoleTrustPolicies.serviceLinked("es.amazonaws.com"));
    }

    @Test
    void aServiceAndAnAccountsPrincipalAssumeARoleWithTheOneActionTheirPrintedTrustPoliciesGrant() {
        assertEquals("sts:AssumeRole", RoleTrustPolicies.serviceAssumeAction());
        assertEquals("sts:AssumeRole", RoleTrustPolicies.principalAssumeAction());
    }

    @Test
    void anAccountsRoleTrustsItsManagementAccount() {
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Principal\":{\"AWS\":\"arn:aws:iam::111111111111:root\"},\"Action\":\"sts:AssumeRole\"}]}",
                RoleTrustPolicies.managementAccount("arn:aws:iam::111111111111:root"));
    }

    @ParameterizedTest
    @CsvSource({"aws, eu-west-1, https://eu-west-1.signin.aws.amazon.com/saml",
            "aws-cn, cn-north-1, https://cn-north-1.signin.amazonaws.cn/saml",
            "aws-us-gov, us-gov-west-1, https://signin.amazonaws-us-gov.com/saml",
            "aws-iso, us-iso-east-1, https://signin.c2shome.ic.gov/saml",
            "aws-eusc, eusc-de-east-1, https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml"})
    void aPermissionSetsRoleTrustsTheInstancesSamlProvider(String partition, String region, String audience) {
        assertEquals("{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\","
                        + "\"Action\":\"sts:AssumeRoleWithSAML\",\"Principal\":{\"Federated\":\"arn:" + partition
                        + ":iam::111111111111:saml-provider/AWSSSO_7223b02a5d9f7c8e_DO_NOT_DELETE\"},"
                        + "\"Condition\":{\"StringEquals\":{\"SAML:aud\":\"" + audience + "\"}}}}",
                RoleTrustPolicies.identityCenter("arn:" + partition + ":sso:::instance/ssoins-7223b02a5d9f7c8e",
                        region, "111111111111"));
    }
}

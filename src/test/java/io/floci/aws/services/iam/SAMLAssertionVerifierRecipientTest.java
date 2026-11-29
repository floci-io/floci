package io.floci.aws.services.iam;

import io.floci.aws.services.iam.model.SAMLProvider;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A bearer assertion names the console sign-on URL of the provider's partition. EUSC publishes
 * none and addresses the assertion to a Region's sign-in endpoint with the provider's id in the
 * path instead. Where neither is published (ISO-E, ISO-F) the commercial URL is kept, as before
 * the per-partition table, instead of refusing every assertion.
 */
class SAMLAssertionVerifierRecipientTest {

    @ParameterizedTest
    @CsvSource({
            "aws,        https://signin.aws.amazon.com/saml,                                                 true",
            "aws,        https://us-east-1.signin.aws.amazon.com/saml/acs/SAMLSP4SHN3UIS2D558H46,           true",
            "aws,        https://eu-central-1.signin.aws.amazon.com/saml/acs/SAMLSP4SHN3UIS2D558H46,        true",
            "aws,        https://eusc-de-east-1.signin.aws.amazon.com/saml/acs/SAMLSP4SHN3UIS2D558H46,      false",
            "aws,        https://us-east-1.signin.aws.amazon.com/saml,                                      true",
            "aws,        https://eusc-de-east-1.signin.aws.amazon.com/saml,                                 false",
            "aws-cn,     https://cn-north-1.signin.amazonaws.cn/saml,                                       false",
            "aws-cn,     https://cn-north-1.signin.amazonaws.cn/saml/acs/SAMLSP4SHN3UIS2D558H46,            false",
            "aws-cn,     https://signin.amazonaws.cn/saml,                                                   true",
            "aws-cn,     https://signin.aws.amazon.com/saml,                                                 false",
            "aws-iso,    https://signin.c2shome.ic.gov/saml,                                                 true",
            "aws-iso-e,  https://signin.aws.amazon.com/saml,                                                 true",
            "aws-iso-f,  https://signin.aws.amazon.com/saml,                                                 true",
            "aws-eusc,   https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml/acs/SAMLSP4SHN3UIS2D558H46,   true",
            "aws-eusc,   https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml/acs/SAMLSP4SHN3UIS2D558H46/x, false",
            "aws-eusc,   https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml/acs/short,                    false",
            "aws-eusc,   https://eusc-de-east-1.signin.amazonaws-eusc.eu/saml,                              true",
            "aws-eusc,   https://us-east-1.signin.amazonaws-eusc.eu/saml,                                   false",
            "aws-eusc,   https://signin.amazonaws-eusc.eu/saml,                                              false",
            "aws-eusc,   https://us-east-1.signin.amazonaws-eusc.eu/saml/acs/SAMLSP4SHN3UIS2D558H46,        false",
            "aws-eusc,   https://signin.aws.amazon.com/saml,                                                 false"
    })
    void theRecipientIsThePartitionsSignInEndpoint(String partition, String recipient, boolean accepted) {
        SAMLProvider provider = new SAMLProvider();
        provider.setArn("arn:" + partition + ":iam::000000000000:saml-provider/idp");

        assertEquals(accepted, SAMLAssertionVerifier.acceptsRecipient(provider, recipient));
    }
}

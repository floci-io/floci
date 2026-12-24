package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ses.model.EmailContent;
import io.floci.aws.services.ses.model.SendEmailRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A sender a sending-authorization ARN covers is checked as the identity the ARN names, and the refusal names the ARN:
 * "The following identities failed the check in region US-WEST-2: arn:aws:ses:...:identity/example.com" (wire captures
 * of v1 SendEmail and v2 SendEmail). Which account the identity is looked up in is covered by
 * SesSendVerifiedSenderIntegrationTest, as the stores here are not account-scoped.
 */
class SesNominatedIdentityServiceTest {

    private static final String REGION = "us-east-1";
    private static final String SENDER = "sender@nominated.example.com";
    private static final String TO = "to@example.com";
    private static final String DOMAIN_ARN = "arn:aws:ses:us-east-1:000000000000:identity/nominated.example.com";
    private static final String SENDER_ARN = "arn:aws:ses:us-east-1:000000000000:identity/" + SENDER;
    private static final String OTHER_ACCOUNT_ARN = "arn:aws:ses:us-east-1:111111111111:identity/" + SENDER;

    private SesServiceTestBuilder builder;
    private SesService service;

    @BeforeEach
    void setUp() {
        builder = SesServiceTestBuilder.create();
        service = builder.build();
    }

    @Test
    void anArnOfAnUnverifiedDomainIsRefusedByItsArnThoughTheAddressIsVerified() {
        builder.identityService().verifyEmailIdentity(SENDER, REGION);

        assertRejected(DOMAIN_ARN, () -> service.sendEmail(request(DOMAIN_ARN)));
        assertDoesNotThrow(() -> service.sendEmail(request(null)));
    }

    @Test
    void anArnOfTheVerifiedIdentityPasses() {
        builder.identityService().verifyEmailIdentity(SENDER, REGION);

        assertDoesNotThrow(() -> service.sendEmail(request(SENDER_ARN)));
    }

    @Test
    void anArnOfAnotherAccountsIdentityThatIsNotVerifiedIsRefusedByItsArn() {
        assertRejected(OTHER_ACCOUNT_ARN, () -> service.sendEmail(request(OTHER_ACCOUNT_ARN)));
    }

    @Test
    void aSenderWithoutAnArnIsStillRefusedByItsAddress() {
        assertRejected(SENDER, () -> service.sendEmail(request(null)));
    }

    private static SendEmailRequest request(String sourceArn) {
        return SendEmailRequest.builder()
                .region(REGION)
                .source(SENDER)
                .sourceArn(sourceArn)
                .toAddresses(List.of(TO))
                .content(new EmailContent.Simple("s", "b", null, List.of()))
                .build();
    }

    private static void assertRejected(String failed, Executable send) {
        AwsException e = assertThrows(AwsException.class, send);
        assertEquals("MessageRejected", e.getErrorCode());
        assertEquals("Email address is not verified. The following identities failed the check in region US-EAST-1: "
                + failed, e.getMessage());
    }
}

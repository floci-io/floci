package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.testing.ParallelLocks;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The Amazon Cognito developer guide's sending authorization policy for a user pool sending as Cognito from an SES
 * identity, and the refusals recorded against AWS: "Invalid EmailConfiguration.SourceArn. Provided SourceArn must be
 * in one of the following SES regions: ..." for an identity outside the user pool Region's SES Regions, and
 * "Cognito is not allowed to use your email identity" for one whose policy does not allow Cognito.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class CognitoSesIdentityAccessTest {

    private static final String ACCOUNT = "111122223333";
    private static final String POOL = "arn:aws:cognito-idp:us-east-1:" + ACCOUNT + ":userpool/us-east-1_EXAMPLE";
    private static final String UAE_POOL = "arn:aws:cognito-idp:me-central-1:" + ACCOUNT
            + ":userpool/me-central-1_EXAMPLE";

    private ServiceCallAuthorizer authorizer;
    private CognitoSesIdentityAccess access;

    @BeforeEach
    void setUp() {
        authorizer = mock(ServiceCallAuthorizer.class);
        when(authorizer.authorize(anyString(), anyString(), anyString(), anyString(), anyString()))
                .thenReturn(Decision.ALLOW);
        access = new CognitoSesIdentityAccess(authorizer);
    }

    private static String identity(String region) {
        return "arn:aws:ses:" + region + ":" + ACCOUNT + ":identity/support@example.com";
    }

    private static Map<String, Object> sending(String account, String sourceArn) {
        Map<String, Object> configuration = new HashMap<>();
        configuration.put("EmailSendingAccount", account);
        if (sourceArn != null) {
            configuration.put("SourceArn", sourceArn);
        }
        return Map.of("EmailConfiguration", configuration);
    }

    @Test
    void anIdentityInTheUserPoolsRegionMustAllowTheGlobalPrincipalEachActionForTheUserPool() {
        access.check(sending("COGNITO_DEFAULT", identity("us-east-1")), POOL);
        for (String action : List.of("ses:SendEmail", "ses:SendRawEmail")) {
            verify(authorizer).authorize("email.cognito-idp", action, identity("us-east-1"), POOL, ACCOUNT);
        }
    }

    @Test
    void anIdentityWhosePolicyDoesNotAllowCognitoIsRefused() {
        when(authorizer.authorize("email.cognito-idp", "ses:SendRawEmail", identity("eu-west-1"), POOL, ACCOUNT))
                .thenReturn(Decision.DENY);
        AwsException refused = assertThrows(AwsException.class,
                () -> access.check(sending("COGNITO_DEFAULT", identity("eu-west-1")), POOL));
        assertEquals("InvalidEmailRoleAccessPolicyException", refused.getErrorCode());
        assertEquals("Cognito is not allowed to use your email identity", refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
    }

    @Test
    void anIdentityOutsideTheUserPoolsSesRegionsIsRefusedNamingThemBeforeItsPolicyIsRead() {
        for (String region : List.of("ap-northeast-3", "*")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> access.check(sending("COGNITO_DEFAULT", identity(region)), POOL));
            assertEquals("InvalidParameterException", refused.getErrorCode());
            assertEquals("Invalid EmailConfiguration.SourceArn. Provided SourceArn must be in one of the following"
                    + " SES regions: us-east-1, us-west-2, eu-west-1.", refused.getMessage());
        }
        verify(authorizer, never()).authorize(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void anAlternateRegionsWildcardIdentityMustAllowItsRegionalPrincipalInEachOfItsSesRegions() {
        access.check(sending("COGNITO_DEFAULT", identity("*")), UAE_POOL);
        for (String region : List.of("eu-central-1", "eu-west-2")) {
            for (String action : List.of("ses:SendEmail", "ses:SendRawEmail")) {
                verify(authorizer).authorize("cognito-idp.me-central-1", action, identity(region), UAE_POOL, ACCOUNT);
            }
        }
    }

    /** A request leaving the sending account out sends as Cognito, its default, and is checked as one naming it. */
    @Test
    void anIdentityOfAUserPoolLeavingItsSendingAccountOutIsCheckedAsCognitosDefault() {
        Map<String, Object> request = Map.of("EmailConfiguration", Map.of("SourceArn", identity("us-east-1")));
        access.check(request, POOL);
        for (String action : List.of("ses:SendEmail", "ses:SendRawEmail")) {
            verify(authorizer).authorize("email.cognito-idp", action, identity("us-east-1"), POOL, ACCOUNT);
        }
        assertThrows(AwsException.class, () -> access.check(
                Map.of("EmailConfiguration", Map.of("SourceArn", identity("ap-northeast-3"))), POOL));
    }

    /** With no authorizer, as with IAM enforcement off, the identity's Region is still checked. */
    @Test
    void withoutAnAuthorizerTheIdentitysRegionIsStillChecked() {
        CognitoSesIdentityAccess unauthorized = new CognitoSesIdentityAccess(null);
        unauthorized.check(sending("COGNITO_DEFAULT", identity("eu-west-1")), POOL);
        AwsException refused = assertThrows(AwsException.class,
                () -> unauthorized.check(sending("COGNITO_DEFAULT", identity("ap-northeast-3")), POOL));
        assertEquals("InvalidParameterException", refused.getErrorCode());
    }

    @Test
    void aUserPoolSendingOtherwiseOrNamingNoIdentityHasNothingToCheck() {
        access.check(sending("DEVELOPER", identity("eu-west-1")), POOL);
        access.check(sending("COGNITO_DEFAULT", null), POOL);
        access.check(sending("COGNITO_DEFAULT", "support@example.com"), POOL);
        access.check(Map.of("PoolName", "pool"), POOL);
        // A Region the guide's table does not list gives no principal to check.
        access.check(sending("COGNITO_DEFAULT", identity("cn-north-1")),
                "arn:aws-cn:cognito-idp:cn-north-1:" + ACCOUNT + ":userpool/cn-north-1_EXAMPLE");
        verify(authorizer, never()).authorize(anyString(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void aRefusedCreateStoresNoUserPoolAndARefusedUpdateLeavesItAsItWas() {
        when(authorizer.authorize(anyString(), anyString(), eq(identity("us-east-1")), anyString(), anyString()))
                .thenReturn(Decision.DENY);
        CognitoService service = new CognitoService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), "http://localhost:4566",
                null, new RegionResolver("us-east-1", ACCOUNT), null, mock(AcmService.class), null, null, null,
                Clock.systemUTC(), true, null, access, () -> null);
        Map<String, Object> create = new HashMap<>(sending("COGNITO_DEFAULT", identity("us-east-1")));
        create.put("PoolName", "refused");
        assertThrows(AwsException.class, () -> service.createUserPool(create, "us-east-1"));
        assertTrue(service.listUserPools().stream().noneMatch(pool -> "refused".equals(pool.getName())));

        UserPool pool = service.createUserPool(Map.of("PoolName", "kept"), "us-east-1");
        Map<String, Object> update = new HashMap<>(sending("COGNITO_DEFAULT", identity("us-east-1")));
        update.put("UserPoolId", pool.getId());
        assertThrows(AwsException.class, () -> service.updateUserPool(update, "us-east-1"));
        assertEquals(pool.getEmailConfiguration(), service.describeUserPool(pool.getId()).getEmailConfiguration());
    }
}

package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RedshiftIamDbUserResolverTest {

    private IamService iamService;
    private AccountResolver accountResolver;
    private RedshiftIamDbUserResolver resolver;

    @BeforeEach
    void setUp() {
        iamService = mock(IamService.class);
        accountResolver = mock(AccountResolver.class);
        resolver = new RedshiftIamDbUserResolver(iamService, accountResolver);
    }

    @Test
    void mapsIamUserArnToIamPrefix() {
        when(accountResolver.extractAccessKeyId("auth")).thenReturn("AKIA123");
        when(iamService.resolveCallerArn("AKIA123"))
                .thenReturn(Optional.of("arn:aws:iam::000000000000:user/alice"));

        assertEquals("IAM:alice", resolver.resolveDbUser("auth"));
    }

    @Test
    void stripsIamPathPrefixFromUserName() {
        when(accountResolver.extractAccessKeyId("auth")).thenReturn("AKIA123");
        when(iamService.resolveCallerArn("AKIA123"))
                .thenReturn(Optional.of("arn:aws:iam::000000000000:user/team/lead/alice"));

        assertEquals("IAM:alice", resolver.resolveDbUser("auth"));
    }

    @Test
    void userPathContainingAColonStillYieldsTheUserName() {
        when(accountResolver.extractAccessKeyId("auth")).thenReturn("AKIA123");
        when(iamService.resolveCallerArn("AKIA123"))
                .thenReturn(Optional.of("arn:aws:iam::000000000000:user/team:x/alice"));

        assertEquals("IAM:alice", resolver.resolveDbUser("auth"));
    }

    @Test
    void mapsAssumedRoleArnToIamrPrefix() {
        when(accountResolver.extractAccessKeyId("auth")).thenReturn("ASIA123");
        when(iamService.resolveCallerArn("ASIA123"))
                .thenReturn(Optional.of("arn:aws:sts::000000000000:assumed-role/Deployer/session-1"));

        assertEquals("IAMR:Deployer", resolver.resolveDbUser("auth"));
    }

    @Test
    void fallsBackWhenCallerUnresolved() {
        when(accountResolver.extractAccessKeyId("auth")).thenReturn("AKIA123");
        when(iamService.resolveCallerArn("AKIA123")).thenReturn(Optional.empty());

        assertEquals("IAMR:floci", resolver.resolveDbUser("auth"));
    }

    @Test
    void fallsBackWhenHeaderMissing() {
        when(accountResolver.extractAccessKeyId(null)).thenReturn(null);

        assertEquals("IAMR:floci", resolver.resolveDbUser(null));
    }

    @Test
    void resolveDbUserForAccessKeyMapsArnDirectly() {
        when(iamService.resolveCallerArn("ASIA999"))
                .thenReturn(Optional.of("arn:aws:sts::000000000000:assumed-role/AnalyticsRole/s1"));

        assertEquals("IAMR:AnalyticsRole", resolver.resolveDbUserForAccessKey("ASIA999"));
    }

    @Test
    void aRoleArnMapsToTheNameItsSessionsHave() {
        assertEquals("IAMR:EventBridgeRedshiftRole", resolver.resolveDbUserForPrincipal(
                "arn:aws:iam::000000000000:role/service/EventBridgeRedshiftRole"));
        assertEquals("IAMR:EventBridgeRedshiftRole", resolver.resolveDbUserForPrincipal(
                "arn:aws:sts::000000000000:assumed-role/EventBridgeRedshiftRole/session-1"));
        assertEquals("IAM:alice", resolver.resolveDbUserForPrincipal("arn:aws:iam::000000000000:user/team/alice"));
    }

    @Test
    void anIdentityThatIsNotAnArnFallsBack() {
        assertEquals("IAMR:floci", resolver.resolveDbUserForPrincipal("EventBridgeRedshiftRole"));
        assertEquals("IAMR:floci", resolver.resolveDbUserForPrincipal("arn:aws:iam::000000000000:group/analysts"));
    }
}

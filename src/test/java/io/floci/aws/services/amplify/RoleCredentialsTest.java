package io.floci.aws.services.amplify;

import io.floci.aws.services.amplify.RoleCredentials.Access;
import io.floci.aws.services.amplify.RoleCredentials.NotAssumableException;
import io.floci.aws.services.amplify.RoleCredentials.Role;
import io.floci.aws.services.common.container.LaunchedContainerAwsEnv;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.SessionCreds;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoleCredentialsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final Optional<String> NETWORK = Optional.of("floci");
    private static final Role ROLE = new Role("amplify", "arn:aws:iam::000000000000:role/site",
            "arn:aws:amplify:us-east-1:000000000000:apps/d1/branches/main", ACCOUNT, "site", "{}");

    private final EcsTaskRoleCredentials sessions = mock(EcsTaskRoleCredentials.class);
    private final ContainerCredentialsEndpoint endpoint = mock(ContainerCredentialsEndpoint.class);
    private final ServiceRoleAuthorizer authorizer = mock(ServiceRoleAuthorizer.class);
    private final LaunchedContainerAwsEnv awsEnv = mock(LaunchedContainerAwsEnv.class);
    private final RoleCredentials credentials = new RoleCredentials(sessions, endpoint, authorizer, awsEnv);

    @BeforeEach
    void mintSessions() {
        when(awsEnv.sdkBaselineEnv(eq(REGION), any(), any(), eq(ACCOUNT))).thenAnswer(call -> {
            Optional<SessionCreds> given = call.getArgument(2);
            String key = given.map(SessionCreds::accessKeyId).orElse(ACCOUNT);
            return List.of("AWS_REGION=" + REGION, "AWS_ACCESS_KEY_ID=" + key, "AWS_SECRET_ACCESS_KEY=s",
                    "AWS_SESSION_TOKEN=t");
        });
        when(sessions.issueLimited(eq("o"), eq(ROLE.arn()), eq(ACCOUNT), eq("site"), eq("{}"), any()))
                .thenReturn(Optional.of("/v2/credentials/1"));
        when(sessions.resolveByPath(eq("/v2/credentials/1"), any())).thenReturn(Optional.of(
                new SessionCredential("ASIA1", "secret", "token", ROLE.arn(), Instant.MAX, "{}", ACCOUNT)));
    }

    @Test
    void containerReadsItsSessionFromTheEndpoint() throws NotAssumableException {
        when(endpoint.serve(NETWORK, "o")).thenReturn(Optional.of("169.254.170.9"));

        assertEquals(new Access(List.of("AWS_REGION=us-east-1",
                "AWS_CONTAINER_CREDENTIALS_RELATIVE_URI=/v2/credentials/1"), "169.254.170.9"), give(ROLE));

        credentials.takeBack("o");
        verify(sessions).revoke("o");
        verify(endpoint).release("o");
    }

    @Test
    void containerTheEndpointCannotBeServedToGetsTheSessionAsKeys() throws NotAssumableException {
        when(endpoint.serve(NETWORK, "o")).thenReturn(Optional.empty());
        assertEquals("AWS_ACCESS_KEY_ID=ASIA1", give(ROLE).environment().get(1));

        when(endpoint.serve(NETWORK, "o")).thenThrow(new IllegalStateException("No proxy."));
        assertEquals("AWS_ACCESS_KEY_ID=ASIA1", give(ROLE).environment().get(1));
    }

    @Test
    void roleOfAnotherAccountGivesASessionThere() throws NotAssumableException {
        Role foreign = new Role("amplify", "arn:aws:iam::111122223333:role/site", ROLE.sourceArn(), ACCOUNT, "site",
                "{}");
        when(sessions.issueLimited(eq("o"), eq(foreign.arn()), eq("111122223333"), eq("site"), eq("{}"), any()))
                .thenReturn(Optional.of("/v2/credentials/1"));
        when(endpoint.serve(NETWORK, "o")).thenReturn(Optional.of("169.254.170.9"));

        assertEquals("169.254.170.9", give(foreign).linkLocalAddress());
        verify(authorizer).refusal(foreign.arn(), ACCOUNT, "amplify.amazonaws.com", ROLE.sourceArn(), List.of());
    }

    @Test
    void containerWithoutARoleOrWithOneThatDoesNotExistGetsThePlaceholders() throws NotAssumableException {
        assertEquals("AWS_ACCESS_KEY_ID=" + ACCOUNT, give(null).environment().get(1));

        when(sessions.issueLimited(any(), any(), any(), any(), any(), any())).thenReturn(Optional.empty());
        assertEquals("AWS_ACCESS_KEY_ID=" + ACCOUNT, give(ROLE).environment().get(1));
        verify(endpoint, never()).serve(any(), any());
    }

    @Test
    void roleThatDoesNotTrustAmplifyForTheResourceGivesNoSession() {
        when(authorizer.refusal(ROLE.arn(), ACCOUNT, "amplify.amazonaws.com", ROLE.sourceArn(), List.of()))
                .thenReturn(Optional.of("It is not trusted."));

        assertEquals("Amplify cannot assume the role: It is not trusted.",
                assertThrows(NotAssumableException.class, () -> give(ROLE)).getMessage());
        verify(sessions, never()).issueLimited(any(), any(), any(), any(), any(), any());
    }

    private Access give(Role role) throws NotAssumableException {
        return credentials.give("o", role, ACCOUNT, REGION, NETWORK);
    }
}

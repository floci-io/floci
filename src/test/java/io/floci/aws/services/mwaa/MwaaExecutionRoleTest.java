package io.floci.aws.services.mwaa;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.mwaa.model.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MwaaExecutionRoleTest {

    private static final String ACCOUNT = "111122223333";
    private static final String ROLE_ARN = "arn:aws:iam::111122223333:role/service-role/airflow";

    private final IamService iam = Mockito.mock(IamService.class);
    private final Environment environment = new Environment();
    private final EmulatorConfig config = Mockito.mock(EmulatorConfig.class, Mockito.RETURNS_DEEP_STUBS);
    private MwaaExecutionRole executionRole;

    @BeforeEach
    void setUp() {
        when(config.services().ecs().taskRoleCredentials().ttlSeconds()).thenReturn(3600L);
        when(iam.findRole(any(), any())).thenReturn(Optional.empty());
        executionRole = new MwaaExecutionRole(new EcsTaskRoleCredentials(iam, config));
        environment.setName("etl");
        environment.setAccountId(ACCOUNT);
        environment.setArn("arn:aws:airflow:us-east-1:111122223333:environment/etl");
        environment.setExecutionRoleArn(ROLE_ARN);
    }

    @Test
    void theSessionIsTheRolesUnderTheNameAmazonMwaaGives() {
        withRole();

        SessionCredential session = executionRole.current(environment).orElseThrow();

        assertEquals(ROLE_ARN, session.getRoleArn());
        assertEquals("AmazonMWAA-airflow", session.getRoleSessionName());
        assertEquals(ACCOUNT, session.getOriginAccountId());
        assertEquals(session.getAccessKeyId(), executionRole.current(environment).orElseThrow().getAccessKeyId());
    }

    @Test
    void aRevokedSessionEndsAndTheNextIsAnother() {
        withRole();
        String first = executionRole.current(environment).orElseThrow().getAccessKeyId();

        executionRole.revoke(environment);

        verify(iam).unregisterSession(ACCOUNT, first);
        assertNotEquals(first, executionRole.current(environment).orElseThrow().getAccessKeyId());
    }

    @Test
    void aSessionIsAskedForSeveralTimesBeforeTheLastOneEnds() {
        assertEquals(75, executionRole.renewalIntervalSeconds());
    }

    @Test
    void aRoleTheAccountDoesNotHaveGivesNone() {
        assertTrue(executionRole.current(environment).isEmpty());
        verify(iam, Mockito.never()).registerEcsTaskRoleSession(any());
    }

    private void withRole() {
        IamRole role = new IamRole();
        role.setArn(ROLE_ARN);
        role.setRoleId("AROAEXAMPLE");
        when(iam.findRole(ACCOUNT, "airflow")).thenReturn(Optional.of(role));
    }
}

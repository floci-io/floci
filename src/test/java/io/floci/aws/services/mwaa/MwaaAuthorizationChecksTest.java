package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.services.ssoportal.SsoPortalService;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MwaaAuthorizationChecksTest {

    /**
     * The checks load the operation and the groups member from the request condition key table, and with IAM not
     * enforced check nothing.
     */
    @Test
    void withIamNotEnforcedACheckIsAllowedWithoutReadingTheSession() {
        IamEnforcementFilter iam = mock(IamEnforcementFilter.class);
        SsoPortalService portal = mock(SsoPortalService.class);
        when(iam.enforces()).thenReturn(false);
        MwaaAuthorizationChecks checks = new MwaaAuthorizationChecks(iam, portal, Clock.systemUTC());

        assertDoesNotThrow(() -> checks.check("no-session", Map.of("ResourceType", "DAG", "ResourceAction", "GET")));
        verifyNoInteractions(portal);
    }
}

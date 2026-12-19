package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationTokenScope;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.TokenCreator;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CodeArtifactPackageAuthorizerTest {

    private static final AuthorizationTokenScope SCOPE = new AuthorizationTokenScope("000000000000", "us-east-1",
            new TokenCreator(null, "000000000000", null));
    private static final RequestConnection CONNECTION = new RequestConnection("127.0.0.1", false, Map.of());

    /**
     * A publish or a tag change whose request names no package is refused under enforcement, before any policy is
     * read, rather than checked on no resource; and passes with enforcement off, where nothing is checked.
     */
    @Test
    void aWriteNamingNoPackageIsRefusedOnlyUnderEnforcement() {
        IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
        RoleResourceAccessAuthorizer access = mock(RoleResourceAccessAuthorizer.class);
        CodeArtifactPackageAuthorizer authorizer = new CodeArtifactPackageAuthorizer(enforcement, access,
                mock(IamConditionContextResolver.class), new RegionResolver("us-east-1", "000000000000"), null);

        when(enforcement.enforces()).thenReturn(true);
        Optional<String> publish = authorizer.publishRefusal(SCOPE, "d", "r", "npm", null, CONNECTION);
        Optional<String> tagChange = authorizer.tagChangeRefusal(SCOPE, "d", "r", "npm", null, CONNECTION);
        assertTrue(publish.orElseThrow().contains("on a package, which the request names none of"), publish::get);
        assertTrue(tagChange.orElseThrow().contains("on a package, which the request names none of"),
                tagChange::get);
        verifyNoInteractions(access);

        when(enforcement.enforces()).thenReturn(false);
        assertEquals(Optional.empty(), authorizer.publishRefusal(SCOPE, "d", "r", "npm", null, CONNECTION));
        assertEquals(Optional.empty(), authorizer.tagChangeRefusal(SCOPE, "d", "r", "npm", null, CONNECTION));
    }
}

package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestCallerResolver;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** The vendored access policy names, and the tokens a page of them hands out. */
class EksAccessPolicyCatalogTest {

    @Test
    void namesAreUniqueInCodePointOrderAndEachMakesAnArnAssociateAccessPolicyTakes() {
        List<String> names = EksAccessPolicyCatalog.names();

        assertEquals(names.size(), new HashSet<>(names).size());
        assertEquals(names.stream().sorted().toList(), names);
        // AssociateAccessPolicy takes cluster-access-policy/[A-Za-z0-9]+, and Floci associates
        // AmazonEKSAutoNodePolicy itself for an EKS Auto Mode node role.
        assertTrue(names.stream().allMatch(name -> name.matches("[A-Za-z0-9]+")), names::toString);
        assertTrue(names.contains(EksAccessEntryService.AUTO_MODE_NODE_POLICY));
    }

    @Test
    void aTokenFromOnePartitionIsRefusedInAnother() {
        EksAccessEntryService service = new EksAccessEntryService(new InMemoryStorage<>(), mock(IamService.class),
                Clock.systemUTC(), mock(RequestCallerResolver.class));
        EksAccessEntryService.AvailablePolicyPage first = service.listAvailableAccessPolicies("aws", 1, null);
        assertNotNull(first.nextToken());

        AwsException refused = assertThrows(AwsException.class,
                () -> service.listAvailableAccessPolicies("aws-cn", 1, first.nextToken()));
        assertEquals("InvalidParameterException", refused.getErrorCode());
    }

    @Test
    void aTokenItDidNotIssueIsRefusedEvenWhenItLooksLikeOne() {
        EksAccessEntryService service = new EksAccessEntryService(new InMemoryStorage<>(), mock(IamService.class),
                Clock.systemUTC(), mock(RequestCallerResolver.class));
        String forged = Base64.getUrlEncoder().withoutPadding()
                .encodeToString("access-policies:aws\n:ZZZ".getBytes(StandardCharsets.UTF_8));

        AwsException refused = assertThrows(AwsException.class,
                () -> service.listAvailableAccessPolicies("aws", 1, forged));
        assertEquals("InvalidParameterException", refused.getErrorCode());
    }
}

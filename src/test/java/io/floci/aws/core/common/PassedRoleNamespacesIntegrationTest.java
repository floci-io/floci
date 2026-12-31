package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every IAM namespace Floci serves is one the vendored table of passed roles reads, as it reads every one AWS has, or
 * one it names as not read yet, so a service Floci adds before AWS's index is refreshed is not left passing roles
 * unchecked.
 */
@QuarkusTest
class PassedRoleNamespacesIntegrationTest {

    @Inject
    ResolvedServiceCatalog catalog;

    @Test
    void everyNamespaceFlociServesIsReadOrNamedAsNotReadYet() {
        Set<String> served = new TreeSet<>();
        for (ServiceDescriptor descriptor : catalog.all()) {
            for (String scope : descriptor.credentialScopes()) {
                served.add(catalog.canonicalCredentialScope(scope));
            }
        }
        Set<String> unread = new TreeSet<>(served);
        unread.removeAll(PassedRoleMembers.table().namespaces());
        unread.removeAll(PassedRoleMembers.table().notCovered());
        assertEquals(Set.of(), unread, "run make iam-passed-roles-sync, which reads every namespace of the "
                + "Service Reference, or add these to NOT_COVERED in tools/aws/regen_iam_passed_roles.py");
    }
}

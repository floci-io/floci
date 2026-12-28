package io.floci.aws.core.common;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Every IAM namespace Floci serves is one the vendored tag-on-create table reads, as it reads every one AWS has, or one
 * it names as not read yet, so a service Floci adds before AWS's index is refreshed does not tag what it creates
 * unchecked.
 */
@QuarkusTest
class TagOnCreateNamespacesIntegrationTest {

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
        unread.removeAll(TagOnCreateMembers.table().namespaces());
        unread.removeAll(TagOnCreateMembers.table().notCovered());
        assertEquals(Set.of(), unread, "run make iam-tag-on-create-sync, which reads every namespace of the "
                + "Service Reference, or add these to NOT_COVERED in tools/aws/regen_iam_tag_on_create.py");
    }
}

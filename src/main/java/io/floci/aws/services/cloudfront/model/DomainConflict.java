package io.floci.aws.services.cloudfront.model;

/**
 * One entry of ListDomainConflicts' {@code DomainConflicts}: a distribution alias or a tenant domain that overlaps the
 * domain asked about.
 *
 * @param domain the alias or tenant domain that overlaps
 * @param resourceType {@code distribution} or {@code distribution-tenant}
 * @param resourceId the distribution's or tenant's ID, its first half hidden
 * @param accountId the owning account's ID, its first half hidden
 */
public record DomainConflict(String domain, String resourceType, String resourceId, String accountId) {

    /** The pagination marker for this entry, made only of what the entry shows. */
    public String marker() {
        return domain + "|" + resourceType + "|" + resourceId + "|" + accountId;
    }
}

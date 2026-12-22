package io.floci.aws.services.iam;

import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Supplies the organization an account belongs to, for the three context keys a policy evaluated
 * for that account's principals can match on. The simulator populates them itself rather than
 * asking a caller for them: the guide lists {@code aws:PrincipalOrgID},
 * {@code aws:PrincipalOrgMasterAccountId} and {@code aws:PrincipalOrgPaths} as the organization
 * context it fills in, and says that "because these keys are populated for you, SCPs and other
 * policies that use principal or organization conditions are evaluated correctly".
 *
 * <p>Implemented by the Organizations service; consumed lazily through
 * {@code Instance<PrincipalOrganization>} so IAM never depends on Organizations directly, the way
 * {@link ScpProvider} and {@link RootAccessOrganization} already do it (Organizations depends on
 * IAM for role provisioning).
 */
public interface PrincipalOrganization {

    /**
     * The organization context for principals in an account, or empty when the account belongs to
     * no organization: both published keys carry the same availability, "included in the request
     * context only if the principal is a member of an organization".
     *
     * @param accountId the account a principal belongs to
     */
    Optional<OrganizationContext> organizationContextOf(String accountId);

    /**
     * One account's organization, as the keys that name it are populated.
     *
     * @param organizationId      the organization's own id, which {@code aws:PrincipalOrgID} carries
     * @param descriptions        the organization's descriptions by the name AWS Organizations gives the structure
     *                            of each ({@code Organization}), each its text members by name, which the keys of the
     *                            organization context the global condition keys page does not describe are read from
     *                            by name ({@link IamGlobalConditionKeys#contextMembers}): {@code MasterAccountId}, the
     *                            account that created the organization, for {@code aws:PrincipalOrgMasterAccountId}
     * @param path                the Organizations path down to the account's parent. A path is
     *                            "a text representation of the structure of an AWS Organizations
     *                            entity", built "using the IDs of the organization, root, and all
     *                            OUs in the path down to and including the OU", and the key's own
     *                            published condition compares it with {@code StringEquals} to
     *                            {@code o-a1b2c3d4e5/r-ab12/ou-ab12-11111111/ou-ab12-22222222/},
     *                            which "returns true for principals in accounts that are attached
     *                            directly to the ou-ab12-22222222 OU": the value a condition is
     *                            held against therefore stops at the parent and does not carry
     *                            the account's own id, which the entity path of an account does
     */
    record OrganizationContext(String organizationId, Map<String, Map<String, String>> descriptions, String path) {

        /**
         * Writes the organization keys onto a request context, beside the principal keys
         * {@link IamService.CallerArns#putPrincipalKeys} writes, so every context an organization's
         * principal is evaluated in names the same organization. A part the organization does not
         * answer is left absent, which is what makes a policy matching on it fail to match.
         */
        public void putOrganizationKeys(Map<String, List<String>> context) {
            if (organizationId != null) {
                IamGlobalConditionKeys.put(context, ValueSource.PRINCIPAL_ORG_ID, List.of(organizationId));
            }
            IamGlobalConditionKeys.contextMembers().forEach((structure, members) -> {
                Map<String, String> described = descriptions.getOrDefault(structure, Map.of());
                members.forEach((key, member) -> {
                    String value = described.get(member);
                    if (value != null) {
                        context.put(key, List.of(value));
                    }
                });
            });
            if (path != null) {
                // Multivalued by publication, one path per principal: the account sits in one
                // place in the hierarchy, so a ForAnyValue condition is held to that one path.
                IamGlobalConditionKeys.put(context, ValueSource.PRINCIPAL_ORG_PATHS, List.of(path));
            }
        }
    }
}

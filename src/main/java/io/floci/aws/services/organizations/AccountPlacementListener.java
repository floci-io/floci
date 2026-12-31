package io.floci.aws.services.organizations;

/**
 * Told when a member account takes a new place in an organization or leaves it. CloudFormation StackSets
 * follows the account there: a service-managed stack set with automatic deployment deploys to an account
 * added to a target organizational unit and removes its stack instances when the account leaves every
 * target (CloudFormation User Guide, "Enable or disable automatic deployments for StackSets in AWS
 * Organizations").
 *
 * <p>Organizations says where the account is now; the listener owns what follows from it, the way
 * {@link AccountAccessRoleProvisioner} keeps Organizations apart from IAM.
 */
public interface AccountPlacementListener {

    /**
     * {@code accountId} was created in, invited into, moved within or removed from the organization that
     * {@code managementAccountId} manages. Called once the change is stored, in the request that made it or, for a
     * closed account whose post-closure period has ended, in the sweep that removed it.
     */
    void accountPlacementChanged(String managementAccountId, String accountId);

    /** {@code accountId} was created in the organization, after {@link #accountPlacementChanged} said so. */
    default void accountCreated(String managementAccountId, String accountId) {
    }
}

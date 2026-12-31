package io.floci.aws.core.common;

/**
 * A service that keeps something of an account outside its storage: state in memory, a file, a scheduled task, a
 * running container. {@link AccountPurge} calls it when Organizations permanently closes the account.
 */
public interface AccountPurgeable {

    /**
     * Removes what the service keeps outside its storage for {@code accountId}, and nothing of any other account.
     *
     * <p>The account's stored records are still there to read and are deleted afterwards, so an implementation leaves
     * them alone. It runs outside any request, so it names the account in every store it reads. It is called again
     * for the same account when a purge did not finish, and throws when something could not be removed, so that the
     * purge is tried again.
     */
    void purgeAccount(String accountId);
}

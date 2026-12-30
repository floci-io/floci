package io.floci.aws.services.iam;

import java.util.List;
import java.util.Map;

/**
 * An AWS service assuming a role on its own behalf, as the role's trust policy sees it.
 *
 * @param principals the service principals it may call as, any of which the policy may name
 * @param regionalPrincipal the one principal naming a Region it also goes by, so that a policy naming another Region
 *                          does not trust it; null for a service whose Region is not told apart
 * @param sourceArn the resource it calls for, as {@code aws:SourceArn}; null for none
 * @param sourceAccount the account of that resource, as {@code aws:SourceAccount}; null for none
 * @param requestKeys the condition keys its AssumeRole request itself carries
 */
public record ServiceCaller(List<String> principals, String regionalPrincipal, String sourceArn, String sourceAccount,
                            Map<String, List<String>> requestKeys) {

    public ServiceCaller {
        principals = List.copyOf(principals);
        requestKeys = Map.copyOf(requestKeys);
    }

    /** A service with one principal, whose request carries no key of its own. */
    public static ServiceCaller of(String principal, String sourceArn, String sourceAccount) {
        return new ServiceCaller(List.of(principal), null, sourceArn, sourceAccount, Map.of());
    }

    /** The principals as a refusal names them. */
    public String description() {
        return String.join(" or ", principals);
    }
}

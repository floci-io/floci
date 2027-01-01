package io.floci.aws.services.dsql;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * Supplies a DSQL cluster's resource-based policy, when it has one, to IAM policy evaluation, with
 * the account that owns the cluster: the cluster endpoint evaluates it on connect, as DSQL does
 * (measured). A cluster with no policy is still given with its owner, so another account's request on it is judged
 * across accounts.
 */
@ApplicationScoped
public class DsqlResourcePolicyProvider implements ResourcePolicyProvider {

    private final DsqlService dsqlService;

    @Inject
    public DsqlResourcePolicyProvider(DsqlService dsqlService) {
        this.dsqlService = dsqlService;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return dsqlService.clusterOfArn(resourceArn)
                .map(cluster -> List.of(new ResourcePolicy(dsqlService.policyAsKept(cluster),
                        AwsArnUtils.parse(resourceArn).accountId())))
                .orElse(List.of());
    }
}

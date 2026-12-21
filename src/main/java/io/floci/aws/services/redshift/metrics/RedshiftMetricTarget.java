package io.floci.aws.services.redshift.metrics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.redshift.model.Cluster;

/** One cluster to publish metrics for, with the account and region its samples belong to. */
public record RedshiftMetricTarget(String accountId, String region, Cluster cluster, String proxyKey) {

    /** The cluster's ARN, in the account and Region its samples belong to. */
    public String clusterArn() {
        return AwsArnUtils.Arn.of("redshift", region, accountId, "cluster:" + cluster.getClusterIdentifier())
                .toString();
    }
}

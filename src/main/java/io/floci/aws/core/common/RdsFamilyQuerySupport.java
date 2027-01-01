package io.floci.aws.core.common;

import io.floci.core.xml.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.Collection;
import java.util.Set;

/**
 * Query-protocol operations that RDS, DocumentDB, and Neptune answer identically, since
 * DocumentDB and Neptune both accept the RDS-family wire protocol and claim compatibility for
 * these operations. Real SDKs sign DocumentDB and Neptune requests with the "rds" scope and can
 * land on any of the three handlers, so a correction here reaches all of them at once.
 */
public final class RdsFamilyQuerySupport {

    private static final Set<String> CLUSTER_SERVICES = Set.of("rds", "docdb", "neptune");

    private RdsFamilyQuerySupport() {
    }

    /**
     * Whether an instance belongs to one of the clusters a {@code db-cluster-id} filter names, the way
     * DescribeDBInstances applies it: a value is a cluster identifier (matched without regard to case) or the ARN
     * of a cluster of any of the three services, which counts only when it names the region and account of the
     * instance's own ARN, as an ARN of another scope names another cluster. An empty filter matches every
     * instance; an instance outside any cluster matches only that.
     */
    public static boolean inCluster(String instanceClusterId, String instanceArn, Collection<String> clusterFilter) {
        if (clusterFilter == null || clusterFilter.isEmpty()) {
            return true;
        }
        if (instanceClusterId == null || instanceClusterId.isBlank()) {
            return false;
        }
        for (String wanted : clusterFilter) {
            if (instanceClusterId.equalsIgnoreCase(clusterIdentifier(wanted, instanceArn))) {
                return true;
            }
        }
        return false;
    }

    /** The identifier a filter value names: the value itself, or the identifier of a cluster ARN in the instance's scope. */
    private static String clusterIdentifier(String wanted, String instanceArn) {
        if (!AwsArnUtils.isArn(wanted)) {
            return wanted;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(wanted);
        boolean clusterArn = CLUSTER_SERVICES.contains(arn.service()) && "cluster".equals(arn.resourceType());
        boolean sameScope = !AwsArnUtils.isArn(instanceArn)
                || (arn.region().equals(AwsArnUtils.parse(instanceArn).region())
                && arn.accountId().equals(AwsArnUtils.parse(instanceArn).accountId()));
        return clusterArn && sameScope ? arn.resourceAfterType() : wanted;
    }

    /**
     * Answers DescribeGlobalClusters the same way for all three services: global clusters are
     * not modeled, so the response is always an empty list, once MaxRecords,
     * GlobalClusterIdentifier, and Marker have been validated the way a live account would.
     *
     * <p>MaxRecords is rejected before the identifier is looked up, and a marker after it, the
     * order a live account applies them in. Naming a specific identifier is a different question
     * from listing none, and AWS errors on it. Filters are accepted without validation, since the
     * answer is empty for every name AWS accepts, and a partial list of accepted names would
     * reject filters a live account allows.
     */
    public static Response handleDescribeGlobalClusters(Logger log, MultivaluedMap<String, String> params) {
        String maxRecords = params.getFirst("MaxRecords");
        if (maxRecords != null && !maxRecords.isBlank()) {
            int max = -1;
            try {
                max = Integer.parseInt(maxRecords.trim());
            } catch (NumberFormatException e) {
                log.debugv("Non-numeric MaxRecords {0} on DescribeGlobalClusters", maxRecords);
            }
            if (max < 20 || max > 100) {
                throw new AwsException("InvalidParameterValue",
                        "Invalid value " + maxRecords + " for MaxRecords. Must be between 20 and 100", 400);
            }
        }
        String identifier = params.getFirst("GlobalClusterIdentifier");
        if (identifier != null && !identifier.isBlank()) {
            throw new AwsException("GlobalClusterNotFoundFault",
                    "Global cluster '" + identifier + "' not found", 404);
        }
        String marker = params.getFirst("Marker");
        if (marker != null && !marker.isBlank()) {
            throw new AwsException("InvalidParameterValue", "The request token is invalid.", 400);
        }
        String xml = new XmlBuilder().start("GlobalClusters").end("GlobalClusters").build();
        return Response.ok(AwsQueryResponse.envelope("DescribeGlobalClusters", AwsNamespaces.RDS, xml)).build();
    }
}

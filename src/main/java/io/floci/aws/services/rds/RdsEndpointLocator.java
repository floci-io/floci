package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.rds.model.DbCluster;
import io.floci.aws.services.rds.model.DbClusterEndpoint;
import io.floci.aws.services.rds.model.DbEndpoint;
import io.floci.aws.services.rds.model.DbInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.Locale;
import java.util.Optional;

/**
 * Finds the local RDS instance or Aurora cluster that a client addresses by host and port, the way a service that
 * connects to a database on the caller's behalf (Redshift federated queries, DMS) names it: the endpoint Floci
 * reports, the AWS-shaped endpoint name, a cluster's reader endpoint, or one of its custom endpoints.
 */
@ApplicationScoped
public class RdsEndpointLocator {

    private static final Logger LOG = Logger.getLogger(RdsEndpointLocator.class);

    /** The instance or cluster a host and port name; exactly one of the two is set. */
    public record Match(DbInstance instance, DbCluster cluster) {

        public DatabaseEngine engine() {
            return instance != null ? instance.getEngine() : cluster.getEngine();
        }
    }

    private final RdsService rdsService;

    @Inject
    public RdsEndpointLocator(RdsService rdsService) {
        this.rdsService = rdsService;
    }

    /**
     * The instance or cluster in {@code region} that {@code host} and {@code port} address. Instances are matched
     * before clusters. The caller runs this in the request scope of {@code accountId} and {@code region}.
     *
     * @throws AwsException when a cluster's custom endpoints cannot be described for a reason other than the
     *                      cluster or its endpoints being gone
     */
    public Optional<Match> find(String accountId, String region, String host, int port) {
        for (DbInstance instance : rdsService.listDbInstances(null, region)) {
            if (matchesInstance(instance, accountId, region, host, port)) {
                return Optional.of(new Match(instance, null));
            }
        }
        for (DbCluster cluster : rdsService.listDbClusters(null, region)) {
            if (matchesCluster(cluster, accountId, region, host, port)) {
                return Optional.of(new Match(null, cluster));
            }
        }
        return Optional.empty();
    }

    /**
     * The runtime id of the container behind {@code match}, starting it when it is not running yet: the id
     * {@code RdsBackendGate} and {@code RdsBackendConnector} take. Empty when the backend still has no container.
     */
    public Optional<String> ensureRuntime(Match match, String region) {
        if (match.instance() != null) {
            DbInstance instance = match.instance();
            DbInstance resolved = hasRuntime(instance.getContainerHost(), instance.getContainerPort())
                    ? instance
                    : rdsService.ensureInstanceBackend(instance.getDbInstanceIdentifier(), region);
            return hasRuntime(resolved.getContainerHost(), resolved.getContainerPort())
                    ? Optional.of(rdsService.instanceBackendRuntimeId(resolved))
                    : Optional.empty();
        }
        DbCluster cluster = match.cluster();
        DbCluster resolved = hasRuntime(cluster.getContainerHost(), cluster.getContainerPort())
                ? cluster
                : rdsService.ensureClusterBackend(cluster.getDbClusterIdentifier(), region);
        return hasRuntime(resolved.getContainerHost(), resolved.getContainerPort())
                ? Optional.of(resolved.getDbClusterArn())
                : Optional.empty();
    }

    /**
     * The Region an AWS-shaped RDS host names, such as {@code us-west-2} in
     * {@code db.abc.us-west-2.rds.amazonaws.com}; {@code null} for any other host.
     */
    public static String regionOfHost(String host) {
        if (host == null || host.isBlank()) {
            return null;
        }
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        if (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        int rdsMarker = normalized.lastIndexOf(".rds.");
        if (rdsMarker <= 0) {
            return null;
        }
        int prevDot = normalized.lastIndexOf('.', rdsMarker - 1);
        if (prevDot < 0) {
            return null;
        }
        String candidate = normalized.substring(prevDot + 1, rdsMarker);
        if (!AwsRegions.isRegionId(candidate)) {
            return null;
        }
        String suffix = normalized.substring(rdsMarker + ".rds.".length());
        return suffix.equals(AwsRegions.dnsSuffixFor(candidate)) ? candidate : null;
    }

    private boolean matchesInstance(DbInstance instance, String accountId, String region, String host, int port) {
        int connectablePort = safeConnectablePort(instance);
        if (matchesEndpoint(instance.getEndpoint(), connectablePort, host, port)) {
            return true;
        }
        String awsHost = AwsEndpoints.rdsInstanceHost(instance.getDbInstanceIdentifier(), accountId, region);
        return awsHost.equalsIgnoreCase(host) && matchesPort(instance.getEndpoint(), connectablePort, port);
    }

    private boolean matchesCluster(DbCluster cluster, String accountId, String region, String host, int port) {
        int connectablePort = safeConnectablePort(cluster);
        if (matchesEndpoint(cluster.getEndpoint(), connectablePort, host, port)
                || matchesEndpoint(cluster.getReaderEndpoint(), connectablePort, host, port)) {
            return true;
        }
        String writerHost = AwsEndpoints.rdsClusterEndpointHost(
                cluster.getDbClusterIdentifier(), "cluster", accountId, region);
        String readerHost = AwsEndpoints.rdsClusterEndpointHost(
                cluster.getDbClusterIdentifier(), "cluster-ro", accountId, region);
        if ((writerHost.equalsIgnoreCase(host) || readerHost.equalsIgnoreCase(host))
                && matchesPort(cluster.getEndpoint(), connectablePort, port)) {
            return true;
        }
        RdsService.ClusterEndpointPage customEndpoints;
        try {
            customEndpoints = rdsService.describeDbClusterEndpoints(
                    region, cluster.getDbClusterIdentifier(), null, null, null, null);
        } catch (AwsException exception) {
            String errorCode = exception.getErrorCode();
            if ("DBClusterNotFoundFault".equals(errorCode) || "DBClusterEndpointNotFoundFault".equals(errorCode)) {
                LOG.debugv(exception, "Cluster {0} in {1} has no custom endpoints",
                        cluster.getDbClusterIdentifier(), region);
                return false;
            }
            LOG.warnv(exception, "Failed to describe custom endpoints for cluster {0} in {1}",
                    cluster.getDbClusterIdentifier(), region);
            throw exception;
        }
        if (customEndpoints != null && customEndpoints.endpoints() != null) {
            for (DbClusterEndpoint custom : customEndpoints.endpoints()) {
                if (custom.getEndpoint() != null && custom.getEndpoint().equalsIgnoreCase(host)
                        && matchesPort(cluster.getEndpoint(), connectablePort, port)) {
                    return true;
                }
            }
        }
        return false;
    }

    private int safeConnectablePort(DbInstance instance) {
        return instance.getEndpoint() == null ? -1 : rdsService.connectablePort(instance);
    }

    private int safeConnectablePort(DbCluster cluster) {
        return cluster.getEndpoint() == null ? -1 : rdsService.connectablePort(cluster);
    }

    private static boolean matchesEndpoint(DbEndpoint endpoint, int connectablePort, String host, int port) {
        return endpoint != null && endpoint.address() != null
                && endpoint.address().equalsIgnoreCase(host)
                && matchesPort(endpoint, connectablePort, port);
    }

    private static boolean matchesPort(DbEndpoint endpoint, int connectablePort, int port) {
        return (endpoint != null && endpoint.port() == port)
                || (connectablePort > 0 && connectablePort == port);
    }

    private static boolean hasRuntime(String host, int port) {
        return host != null && !host.isBlank() && port > 0;
    }
}

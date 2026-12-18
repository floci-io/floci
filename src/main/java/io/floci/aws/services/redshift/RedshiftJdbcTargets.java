package io.floci.aws.services.redshift;

import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

/**
 * Resolves the address a Redshift JDBC URL names to the Floci backend that serves it, and reads the
 * database credentials a Secrets Manager secret holds. Shared by the callers that open their own JDBC
 * session to a cluster or workgroup (Firehose delivery, Glue crawlers).
 */
@ApplicationScoped
public class RedshiftJdbcTargets {

    /**
     * Where a JDBC session connects. {@code defaultUser} is the account that signs in when the caller
     * names none.
     */
    public record Backend(String description, String host, int port, String database, String defaultUser) {
    }

    private final RedshiftService redshiftService;
    private final RedshiftServerlessService serverlessService;
    private final SecretsManagerService secretsManagerService;
    private final ObjectMapper mapper;

    @Inject
    public RedshiftJdbcTargets(RedshiftService redshiftService, RedshiftServerlessService serverlessService,
                               SecretsManagerService secretsManagerService, ObjectMapper mapper) {
        this.redshiftService = redshiftService;
        this.serverlessService = serverlessService;
        this.secretsManagerService = secretsManagerService;
        this.mapper = mapper;
    }

    /**
     * The backend a URL addresses.
     *
     * @throws io.floci.aws.core.common.AwsException when the cluster or the workgroup does not exist
     * @throws IllegalStateException when a serverless URL names a database the workgroup does not have
     */
    public Backend resolve(String accountId, String region, RedshiftJdbcUrl url) {
        return url.serverless() ? workgroupBackend(accountId, region, url) : clusterBackend(accountId, url);
    }

    /**
     * {@link #resolve}, but a cluster is looked for only in {@code region}: one of the same identifier in another
     * Region of the account is not found. A workgroup is always looked for in {@code region}.
     *
     * @throws io.floci.aws.core.common.AwsException when the cluster or the workgroup is not in {@code region}
     * @throws IllegalStateException when a serverless URL names a database the workgroup does not have
     */
    public Backend resolveInRegion(String accountId, String region, RedshiftJdbcUrl url) {
        if (!url.serverless()) {
            RequestScopes.callAs(accountId, region, () -> redshiftService.describeClusters(url.clusterIdentifier()));
        }
        return resolve(accountId, region, url);
    }

    /**
     * The cluster or workgroup in {@code accountId} and {@code region} whose endpoint, as Floci advertises it, is
     * {@code host} and {@code port}: the address a client copies from {@code DescribeClusters} or
     * {@code GetWorkgroup} rather than an AWS-shaped name. Empty when none has that endpoint.
     *
     * @throws IllegalStateException when the workgroup does not have {@code database}
     */
    public Optional<Backend> resolveAdvertised(String accountId, String region, String host, int port,
                                               String database) {
        Optional<Cluster> cluster = RequestScopes.callAs(accountId, region,
                        () -> redshiftService.describeClusters(null))
                .stream()
                .filter(candidate -> advertises(candidate.getEndpoint(), host, port))
                .findFirst();
        if (cluster.isPresent()) {
            return Optional.of(clusterBackend(accountId,
                    new RedshiftJdbcUrl(cluster.get().getClusterIdentifier(), false, database)));
        }
        String nextToken = null;
        do {
            String token = nextToken;
            PaginatedResult<Workgroup> page = RequestScopes.callAs(accountId, region,
                    () -> serverlessService.listWorkgroups(region, null, token));
            for (Workgroup workgroup : page.items()) {
                if (advertises(workgroup.getEndpoint(), host, port)) {
                    return Optional.of(workgroupBackend(accountId, region,
                            new RedshiftJdbcUrl(workgroup.getWorkgroupName(), true, database)));
                }
            }
            nextToken = page.nextToken();
        } while (nextToken != null);
        return Optional.empty();
    }

    private static boolean advertises(Endpoint endpoint, String host, int port) {
        return endpoint != null && endpoint.getPort() == port && endpoint.getAddress() != null
                && endpoint.getAddress().equalsIgnoreCase(host);
    }

    /**
     * The username and password stored in a secret.
     *
     * @throws io.floci.aws.core.common.AwsException when the secret does not exist
     * @throws IllegalStateException when the secret holds no username and password
     */
    public DatabaseSecretCredentials credentialsFromSecret(String secretId, String region) {
        SecretVersion secret = secretsManagerService.getSecretValue(secretId, null, null, region);
        return DatabaseSecretCredentials.parse(mapper, secret.getSecretString())
                .orElseThrow(() -> new IllegalStateException("Secret " + secretId
                        + " does not contain username and password fields."));
    }

    private Backend clusterBackend(String accountId, RedshiftJdbcUrl target) {
        Cluster cluster = redshiftService.describeClustersForAccount(accountId, target.clusterIdentifier()).get(0);
        // The database name in the URL is ignored: the emulated container database is always "dev".
        return new Backend("cluster " + target.clusterIdentifier(), "127.0.0.1", cluster.getEndpoint().getPort(),
                "dev", cluster.getMasterUsername());
    }

    /**
     * A workgroup has one database, so a URL that names another one cannot connect: the same refusal the
     * Data API gives.
     */
    private Backend workgroupBackend(String accountId, String region, RedshiftJdbcUrl target) {
        RedshiftServerlessService.WorkgroupTarget workgroup = RequestScopes.callAs(accountId, region,
                () -> serverlessService.getWorkgroupTarget(target.clusterIdentifier(), region));
        if (!target.database().equals(workgroup.database())) {
            throw new IllegalStateException("Database " + target.database() + " does not exist in workgroup "
                    + workgroup.workgroupName() + "; the only database is " + workgroup.database() + ".");
        }
        int port = workgroup.endpoint() != null && workgroup.endpoint().getPort() > 0
                ? workgroup.endpoint().getPort()
                : workgroup.port();
        return new Backend("workgroup " + workgroup.workgroupName(), "127.0.0.1", port,
                workgroup.database(), workgroup.adminUsername());
    }
}

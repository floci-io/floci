package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.redshift.RedshiftCredentialBroker;
import io.floci.aws.services.redshift.RedshiftIamDbUserResolver;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.TempCredential;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.proxy.CopyStatementParser;
import io.floci.aws.services.redshift.proxy.RedshiftInternalAuth.DataApiConnection;
import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.services.redshiftserverless.model.Workgroup;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

@ApplicationScoped
class RedshiftDataResourceResolver {

    private static final int MAX_POSTGRES_IDENTIFIER_BYTES = 63;
    private static final Logger LOG = Logger.getLogger(RedshiftDataResourceResolver.class);

    private final RedshiftService redshiftService;
    private final SecretsManagerService secretsManagerService;
    private final ObjectMapper objectMapper;
    private final RedshiftCredentialBroker credentialBroker;
    private final RegionResolver regionResolver;
    private final RedshiftServerlessService serverlessService;
    private final RedshiftIamDbUserResolver iamDbUserResolver;
    private final RequestContext requestContext;

    RedshiftDataResourceResolver(RedshiftService redshiftService,
                                 SecretsManagerService secretsManagerService,
                                 ObjectMapper objectMapper,
                                 RedshiftCredentialBroker credentialBroker,
                                 RegionResolver regionResolver,
                                 RedshiftServerlessService serverlessService) {
        this(redshiftService, secretsManagerService, objectMapper, credentialBroker,
                regionResolver, serverlessService, null, null);
    }

    @Inject
    RedshiftDataResourceResolver(RedshiftService redshiftService,
                                 SecretsManagerService secretsManagerService,
                                 ObjectMapper objectMapper,
                                 RedshiftCredentialBroker credentialBroker,
                                 RegionResolver regionResolver,
                                 RedshiftServerlessService serverlessService,
                                 RedshiftIamDbUserResolver iamDbUserResolver,
                                 RequestContext requestContext) {
        this.redshiftService = redshiftService;
        this.secretsManagerService = secretsManagerService;
        this.objectMapper = objectMapper;
        this.credentialBroker = credentialBroker;
        this.regionResolver = regionResolver;
        this.serverlessService = serverlessService;
        this.iamDbUserResolver = iamDbUserResolver;
        this.requestContext = requestContext;
    }

    /** The ARN of the serverless workgroup a request names by its name or ARN, as {@link #resolve} reads it. */
    Optional<String> find(String type, List<String> names, String region) {
        if (!"workgroup".equals(type) || names.size() != 1) {
            return Optional.empty();
        }
        return serverlessService.findWorkgroupByNameOrArn(names.getFirst(), region).map(Workgroup::getWorkgroupArn);
    }

    DatabaseTarget resolve(JsonNode request, String region) {
        return resolve(request, region, null);
    }

    /**
     * The database a request reaches and who it runs there as. {@code principal} is the IAM identity an AWS
     * service runs the request as, the role of an EventBridge, Pipes or Scheduler target, and {@code null} for
     * a request the caller signed, which runs as the signing identity. Where AWS derives the database user from
     * the IAM identity, that is the identity it is derived from.
     */
    DatabaseTarget resolve(JsonNode request, String region, String principal) {
        String database = text(request, "Database");
        if (database == null || database.isEmpty()) {
            throw validation("Database is required.");
        }
        if (database.indexOf('\0') >= 0) {
            throw validation("Database cannot contain a null character.");
        }
        if (!StandardCharsets.UTF_8.newEncoder().canEncode(database)) {
            throw validation("Database must be valid UTF-8.");
        }
        boolean needsProxy = needsProxy(request);
        if (hasText(request, "WorkgroupName")) {
            return resolveWorkgroup(request, region, database, needsProxy, principal);
        }

        if (hasText(request, "SecretArn")) {
            return resolveViaSecret(request, region, database, needsProxy);
        }
        return resolveCluster(request, region, database, needsProxy, principal);
    }

    /**
     * A workgroup is reached either with a secret holding credentials, or as an IAM identity whose
     * database user AWS derives from the identity the request runs as. Floci connects the IAM path as the
     * namespace admin, the same stand-in GetClusterCredentialsWithIAM uses for a cluster.
     */
    private DatabaseTarget resolveWorkgroup(JsonNode request, String region, String database, boolean needsProxy,
                                            String principal) {
        refuseClusterWithWorkgroup(hasText(request, "ClusterIdentifier"), hasText(request, "WorkgroupName"));
        RedshiftServerlessService.WorkgroupTarget workgroup =
                serverlessService.getWorkgroupTarget(JsonNodes.asText(request.get("WorkgroupName")), region);
        // CreateNamespace accepts an initial dbName up to 127 characters. Preserve its
        // exact name, but reject overlong alternate names so PostgreSQL cannot truncate
        // them to a different database.
        if (!database.equals(workgroup.database())
                && database.getBytes(StandardCharsets.UTF_8).length > MAX_POSTGRES_IDENTIFIER_BYTES) {
            throw validation("Database cannot exceed 63 UTF-8 bytes.");
        }
        String accountId = AwsArnUtils.parse(workgroup.arn()).accountId();
        String backendKey = accountId + ":" + RedshiftServerlessRuntime.backendId(region, workgroup.workgroupName());
        SpectrumSession spectrum = new SpectrumSession(accountId,
                backendKey, database,
                workgroup.iamRoleArns(), false, workgroup.arn(), null);
        // The namespace's configured database is only its initial database. PostgreSQL
        // validates the requested database when the connection opens.
        int proxyPort = workgroup.endpoint() != null ? workgroup.endpoint().getPort() : 0;
        boolean hasProxy = needsProxy && proxyPort > 0;
        String host = hasProxy ? "127.0.0.1" : workgroup.host();
        int port = hasProxy ? proxyPort : workgroup.port();
        if (!hasText(request, "SecretArn")) {
            String iamUser = resolveIamDbUser(principal);
            DbIdentity identity = new DbIdentity(iamUser, true, List.of(),
                    new DataApiConnection(hasProxy ? callerAccessKeyId(principal) : null));
            return new DatabaseTarget(workgroup.arn(), host, port, database,
                    workgroup.masterUsername(), workgroup.masterPassword(), spectrum.withDatabaseUser(iamUser), null,
                    iamUser, workgroup.workgroupName(), identity, backendKey);
        }
        String secretArn = JsonNodes.asText(request.get("SecretArn"));
        DatabaseSecretCredentials creds = secretCredentials(secretArn, region);
        String user = creds.username();
        if (isManagedAdminSecret(secretArn, workgroup.adminPasswordSecretArn(), region)) {
            user = workgroup.masterUsername();
        }
        return new DatabaseTarget(workgroup.arn(), host, port, database,
                user, creds.password(), spectrum.withDatabaseUser(user), null, user, workgroup.workgroupName(), null, backendKey);
    }

    private String resolveIamDbUser(String principal) {
        if (iamDbUserResolver == null) {
            return "IAMR:floci";
        }
        if (principal != null) {
            return iamDbUserResolver.resolveDbUserForPrincipal(principal);
        }
        return iamDbUserResolver.resolveDbUserForAccessKey(callerAccessKeyId(null));
    }

    /** The access key that signed the request; null when an AWS service runs it as {@code principal}, with no key. */
    private String callerAccessKeyId(String principal) {
        return principal != null || requestContext == null ? null : requestContext.getAccessKeyId();
    }

    private boolean isManagedAdminSecret(String secretArn, String managedSecretArn, String region) {
        if (managedSecretArn == null) {
            return false;
        }
        if (managedSecretArn.equals(secretArn)) {
            return true;
        }
        Secret resolvedSecret = secretsManagerService.describeSecret(secretArn, region);
        return resolvedSecret != null && managedSecretArn.equals(resolvedSecret.getArn());
    }

    private DatabaseSecretCredentials secretCredentials(String secretArn, String region) {
        validateSecretRegion(secretArn, region);
        SecretVersion secret;
        try {
            secret = secretsManagerService.getSecretValue(secretArn, null, null, region);
        } catch (AwsException e) {
            throw validation("SecretArn does not resolve to a local secret: " + secretArn);
        }
        return DatabaseSecretCredentials.parse(objectMapper, secret.getSecretString())
                .orElseThrow(() -> validation("Secret " + secretArn + " does not contain username and password fields."));
    }

    private static void validateSecretRegion(String secretArn, String region) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(secretArn);
            if (region != null && !region.isBlank() && !region.equals(arn.region())) {
                throw validation("SecretArn is outside the request region.");
            }
        } catch (IllegalArgumentException e) {
            throw validation("SecretArn is not a valid ARN: " + secretArn);
        }
    }

    private DatabaseTarget resolveViaSecret(JsonNode request, String region, String database, boolean needsProxy) {
        String secretArn = JsonNodes.asText(request.get("SecretArn"));
        validateSecretRegion(secretArn, region);
        String clusterId = requiredText(request, "ClusterIdentifier");
        Cluster cluster = cluster(clusterId);
        DatabaseSecretCredentials creds = secretCredentials(secretArn, region);
        return target(clusterArn(clusterId, region), cluster, database, creds.username(), creds.password(), needsProxy);
    }

    /**
     * A cluster is reached as the database user a request names, or, with neither a database user nor a
     * secret, as an IAM identity whose database user AWS derives from it, the way GetClusterCredentialsWithIAM
     * does: {@code IAM:<user>} or {@code IAMR:<role>}, created on first use.
     */
    private DatabaseTarget resolveCluster(JsonNode request, String region, String database, boolean needsProxy,
                                          String principal) {
        String clusterId = requiredText(request, "ClusterIdentifier");
        Cluster cluster = cluster(clusterId);
        if (!hasText(request, "DbUser")) {
            String iamUser = resolveIamDbUser(principal);
            return asDatabaseRole(clusterId, region, cluster, database, needsProxy, iamUser,
                    new DbIdentity(iamUser, true, List.of(),
                            new DataApiConnection(usesProxy(cluster, needsProxy) ? callerAccessKeyId(principal) : null)));
        }
        String dbUser = text(request, "DbUser");

        if (dbUser.equals(cluster.getMasterUsername())) {
            return target(clusterArn(clusterId, region), cluster, database, dbUser, cluster.getMasterPassword(), needsProxy);
        }
        Optional<TempCredential> liveCredential = credentialBroker
                .resolve(regionResolver.getAccountId(), clusterId, dbUser);
        if (liveCredential.isPresent()) {
            TempCredential cred = liveCredential.get();
            return asDatabaseRole(clusterId, region, cluster, database, needsProxy, dbUser,
                    new DbIdentity(cred.databaseRole(), cred.autoCreate(), cred.dbGroups()));
        }
        throw validation("DbUser " + dbUser + " has no active credentials; call GetClusterCredentials first.");
    }

    /**
     * A cluster session that runs as {@code identity}'s PostgreSQL role, which Floci prepares through the
     * cluster master before the session logs in as the role.
     */
    private DatabaseTarget asDatabaseRole(String clusterId, String region, Cluster cluster, String database,
                                          boolean needsProxy, String auditUser, DbIdentity identity) {
        DatabaseTarget backend = target(clusterArn(clusterId, region), cluster, database,
                cluster.getMasterUsername(), cluster.getMasterPassword(), needsProxy);
        String backendKey = regionResolver.getAccountId() + ":" + clusterId;
        return new DatabaseTarget(backend.arn(), backend.host(), backend.port(), backend.database(), backend.user(),
                backend.password(), backend.spectrum().withDatabaseUser(identity.role()), cluster, auditUser, null, identity, backendKey);
    }

    private Cluster cluster(String clusterId) {
        try {
            return redshiftService.describeClusters(clusterId).get(0);
        } catch (AwsException e) {
            throw validation("Cluster " + clusterId + " was not found.");
        }
    }

    private static boolean usesProxy(Cluster cluster, boolean needsProxy) {
        return needsProxy && cluster.getProxyPort() > 0;
    }

    private static DatabaseTarget target(String arn, Cluster cluster, String database, String user, String password,
                                         boolean needsProxy) {
        boolean hasProxy = usesProxy(cluster, needsProxy);
        String host = hasProxy ? "127.0.0.1" : cluster.getContainerHost();
        int port = hasProxy ? cluster.getProxyPort() : cluster.getContainerPort();
        if (host == null || host.isBlank() || port <= 0) {
            throw validation("Cluster runtime is not available for Data API execution.");
        }
        String accountId = AwsArnUtils.parse(arn).accountId();
        SpectrumSession spectrum = new SpectrumSession(accountId, accountId + ":" + cluster.getClusterIdentifier(),
                database, cluster.getIamRoleArns(), false, arn, user);
        return new DatabaseTarget(arn, host, port, database, user, password, spectrum, cluster);
    }

    private static boolean needsProxy(JsonNode request) {
        if (request == null) {
            return false;
        }
        if (request.has("SessionId") || JsonNodes.asInt(request.path("SessionKeepAliveSeconds"), 0) > 0) {
            return true;
        }
        if (hasText(request, "Sql") && isS3CopyOrUnload(JsonNodes.asText(request.get("Sql")))) {
            return true;
        }
        JsonNode sqls = request.get("Sqls");
        if (sqls != null && sqls.isArray()) {
            for (JsonNode item : sqls) {
                if (item.isString() && isS3CopyOrUnload(JsonNodes.asText(item))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isS3CopyOrUnload(String sql) {
        if (sql == null || sql.isBlank()) {
            return false;
        }
        return CopyStatementParser.parse(sql) != null;
    }

    private String clusterArn(String clusterId, String region) {
        String r = (region == null || region.isBlank()) ? regionResolver.getDefaultRegion() : region;
        return AwsArnUtils.Arn.of("redshift", r, regionResolver.getAccountId(), "cluster:" + clusterId).toString();
    }

    /** Refuses a request that names both a cluster and a workgroup, which every operation that takes a target does. */
    static void refuseClusterWithWorkgroup(boolean cluster, boolean workgroup) {
        if (cluster && workgroup) {
            throw validation("ClusterIdentifier and WorkgroupName cannot both be specified.");
        }
    }

    private static AwsException validation(String message) {
        return new AwsException("ValidationException", message, 400);
    }

    private static boolean hasText(JsonNode node, String field) {
        String value = text(node, field);
        return value != null && !value.isBlank();
    }

    private static String requiredText(JsonNode node, String field) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            throw validation(field + " is required.");
        }
        return value;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    /**
     * @param connection carries the access key of the IAM identity {@code role} was derived from; none for any other,
     *                   and for a session that does not go through the cluster's proxy, which alone reads it
     */
    record DbIdentity(String role, boolean autoCreate, List<String> dbGroups, DataApiConnection connection) {
        DbIdentity(String role, boolean autoCreate, List<String> dbGroups) {
            this(role, autoCreate, dbGroups, new DataApiConnection(null));
        }

        DbIdentity {
            dbGroups = dbGroups == null ? List.of() : List.copyOf(dbGroups);
        }
    }

    record DatabaseTarget(String arn, String host, int port, String database, String user, String password,
                          SpectrumSession spectrum, Cluster cluster, String auditUser, String workgroupName,
                          DbIdentity dbIdentity, String backendKey) {
        DatabaseTarget(String arn, String host, int port, String database, String user, String password,
                       SpectrumSession spectrum, Cluster cluster, String auditUser, String workgroupName) {
            this(arn, host, port, database, user, password, spectrum, cluster, auditUser, workgroupName, null, null);
        }

        DatabaseTarget(String arn, String host, int port, String database, String user, String password,
                       SpectrumSession spectrum, Cluster cluster, String auditUser) {
            this(arn, host, port, database, user, password, spectrum, cluster, auditUser, null, null, null);
        }

        DatabaseTarget(String arn, String host, int port, String database, String user, String password,
                       SpectrumSession spectrum, Cluster cluster) {
            this(arn, host, port, database, user, password, spectrum, cluster, user);
        }
        DatabaseTarget(String arn, String host, int port, String database, String user, String password) {
            this(arn, host, port, database, user, password, null, null);
        }

        DatabaseTarget(String arn, String host, int port, String database, String user, String password,
                       SpectrumSession spectrum) {
            this(arn, host, port, database, user, password, spectrum, null);
        }
    }

}

package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.BackupWindows;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.AuthTokenUpdate;
import io.floci.aws.services.elasticache.model.CacheCluster;
import io.floci.aws.services.elasticache.model.CacheParameterGroup;
import io.floci.aws.services.elasticache.model.CacheSubnetGroup;
import io.floci.aws.services.elasticache.model.ClusterNode;
import io.floci.aws.services.elasticache.model.ElastiCacheSnapshot;
import io.floci.aws.services.elasticache.model.ElastiCacheUser;
import io.floci.aws.services.elasticache.model.ElastiCacheUserGroup;
import io.floci.aws.services.elasticache.model.Endpoint;
import io.floci.aws.services.elasticache.model.LogDeliveryConfiguration;
import io.floci.aws.services.elasticache.model.ParameterGroupChange;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.model.ReplicationGroupSettings;
import io.floci.aws.services.elasticache.model.ReplicationGroupStatus;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Query-protocol handler for all ElastiCache actions (form-encoded POST, XML response).
 * Covers both the management plane (replication groups, users) and the auth-token
 * validation endpoint used by the Redis IAM auth flow.
 */
@ApplicationScoped
public class ElastiCacheQueryHandler {

    private static final Logger LOG = Logger.getLogger(ElastiCacheQueryHandler.class);

    private final SigV4Validator sigV4Validator;
    private final ElastiCacheService service;
    private final ElastiCacheMemcachedService memcachedService;
    private final RegionResolver regionResolver;
    private final ElastiCacheServerlessQueryHandler serverlessHandler;

    @Inject
    public ElastiCacheQueryHandler(SigV4Validator sigV4Validator, ElastiCacheService service,
                                   ElastiCacheMemcachedService memcachedService,
                                   RegionResolver regionResolver,
                                   ElastiCacheServerlessQueryHandler serverlessHandler) {
        this.sigV4Validator = sigV4Validator;
        this.service = service;
        this.memcachedService = memcachedService;
        this.regionResolver = regionResolver;
        this.serverlessHandler = serverlessHandler;
    }

    public Response handle(String action, MultivaluedMap<String, String> params, String region) {
        LOG.debugv("ElastiCache action: {0}", action);
        return switch (action) {
            case "ValidateIamAuthToken"       -> handleValidateIamAuthToken(params);
            case "CreateReplicationGroup"     -> handleCreateReplicationGroup(params, region);
            case "DescribeReplicationGroups"  -> handleDescribeReplicationGroups(params);
            case "ModifyReplicationGroup"     -> handleModifyReplicationGroup(params);
            case "IncreaseReplicaCount"       -> handleReplicaCount(params, true);
            case "DecreaseReplicaCount"       -> handleReplicaCount(params, false);
            case "TestFailover"               -> handleTestFailover(params);
            case "DeleteReplicationGroup"     -> handleDeleteReplicationGroup(params);
            case "CreateUser"                 -> handleCreateUser(params);
            case "DescribeUsers"              -> handleDescribeUsers(params);
            case "ModifyUser"                 -> handleModifyUser(params);
            case "DeleteUser"                 -> handleDeleteUser(params);
            case "CreateUserGroup"            -> handleCreateUserGroup(params, region);
            case "DescribeUserGroups"         -> handleDescribeUserGroups(params);
            case "ModifyUserGroup"            -> handleModifyUserGroup(params);
            case "DeleteUserGroup"            -> handleDeleteUserGroup(params);
            case "CreateCacheCluster"         -> handleCreateCacheCluster(params, region);
            case "CreateServerlessCache", "DescribeServerlessCaches", "ModifyServerlessCache", "DeleteServerlessCache" ->
                    serverlessHandler.handle(action, params);
            case "DescribeCacheClusters"      -> handleDescribeCacheClusters(params);
            case "DeleteCacheCluster"         -> handleDeleteCacheCluster(params);
            case "CreateCacheSubnetGroup"     -> handleCreateCacheSubnetGroup(params);
            case "DescribeCacheSubnetGroups"  -> handleDescribeCacheSubnetGroups(params);
            case "ModifyCacheSubnetGroup"     -> handleModifyCacheSubnetGroup(params);
            case "DeleteCacheSubnetGroup"     -> handleDeleteCacheSubnetGroup(params);
            case "CreateCacheParameterGroup" -> handleCreateCacheParameterGroup(params);
            case "DescribeCacheParameterGroups" -> handleDescribeCacheParameterGroups(params);
            case "ModifyCacheParameterGroup" -> handleModifyCacheParameterGroup(params);
            case "DescribeCacheParameters" -> handleDescribeCacheParameters(params);
            case "DeleteCacheParameterGroup" -> handleDeleteCacheParameterGroup(params);
            case "AddTagsToResource" -> handleAddTagsToResource(params, region);
            case "RemoveTagsFromResource" -> handleRemoveTagsFromResource(params, region);
            case "ListTagsForResource" -> handleListTagsForResource(params);
            case "DescribeCacheEngineVersions" -> handleDescribeCacheEngineVersions(params);
            case "CreateSnapshot" -> handleCreateSnapshot(params);
            case "DescribeSnapshots" -> handleDescribeSnapshots(params);
            case "DeleteSnapshot" -> handleDeleteSnapshot(params);
            default -> AwsQueryResponse.error("UnsupportedOperation",
                    "Operation " + action + " is not supported.", AwsNamespaces.EC, 400);
        };
    }

    // ── Replication Groups ────────────────────────────────────────────────────

    private Response handleCreateReplicationGroup(MultivaluedMap<String, String> params, String region) {
        String groupId = params.getFirst("ReplicationGroupId");
        String description = params.getFirst("ReplicationGroupDescription");
        String authToken = params.getFirst("AuthToken");

        if (groupId == null || groupId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "ReplicationGroupId is required.", AwsNamespaces.EC, 400);
        }

        AuthMode authMode;
        if (authToken != null && !authToken.isBlank()) {
            authMode = AuthMode.PASSWORD;
        } else {
            // Bug #4502: Do not conflate TransitEncryptionEnabled=true with IAM auth mode
            authMode = AuthMode.NO_AUTH;
        }

        try {
            String snapshotName = params.getFirst("SnapshotName");
            ElastiCacheService.CreateReplicationGroupRequest request =
                    new ElastiCacheService.CreateReplicationGroupRequest(
                            groupId,
                            description != null ? description : "",
                            authMode,
                            authToken,
                            region,
                            params.getFirst("Engine"),
                            params.getFirst("EngineVersion"),
                            params.getFirst("CacheNodeType"),
                            params.getFirst("CacheParameterGroupName"),
                            params.getFirst("CacheSubnetGroupName"),
                            params.getFirst("ClusterMode"),
                            intParam(params, "NumNodeGroups"),
                            intParam(params, "ReplicasPerNodeGroup"),
                            intParam(params, "NumCacheClusters"),
                            boolParam(params, "AutomaticFailoverEnabled"),
                            boolParam(params, "MultiAZEnabled"),
                            intParam(params, "Port"),
                            replicationGroupSettings(params),
                            parseTags(params),
                            extractMemberList(params, "UserGroupIds.member."),
                            parseSecurityGroupIds(params),
                            parseLogDeliveryConfigurations(params));
            ReplicationGroup group = snapshotName != null && !snapshotName.isBlank()
                    ? service.createReplicationGroupFromSnapshot(request, snapshotName)
                    : service.createReplicationGroup(request);
            String result = replicationGroupXml(group);
            return Response.ok(AwsQueryResponse.envelope("CreateReplicationGroup", AwsNamespaces.EC, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private static ReplicationGroupSettings replicationGroupSettings(MultivaluedMap<String, String> params) {
        String atRest = params.getFirst("AtRestEncryptionEnabled");
        // A live account reads any value that is not "false" as true — "banana", "yes" and
        // "TRUE " all created an encrypted group — so the flag is read the same way here.
        return new ReplicationGroupSettings(
                atRest == null ? null : !"false".equalsIgnoreCase(atRest.trim()),
                params.getFirst("KmsKeyId"),
                optionalInt(params.getFirst("SnapshotRetentionLimit")),
                params.getFirst("SnapshotWindow"), params.getFirst("TransitEncryptionMode"),
                boolParam(params, "TransitEncryptionEnabled"));
    }

    private static final List<String> LOG_TYPES = List.of("slow-log", "engine-log");
    private static final List<String> LOG_DESTINATION_TYPES = List.of("cloudwatch-logs", "kinesis-firehose");
    private static final List<String> LOG_FORMATS = List.of("text", "json");

    private static List<LogDeliveryConfiguration> parseLogDeliveryConfigurations(
            MultivaluedMap<String, String> params) {
        List<LogDeliveryConfiguration> configurations = new ArrayList<>();
        for (AwsQueryLists.IndexedMember entry
                : AwsQueryLists.members(params, "LogDeliveryConfigurations", "LogDeliveryConfigurationRequest")) {
            String member = entry.prefix() + ".";
            if ("false".equalsIgnoreCase(params.getFirst(member + "Enabled"))) {
                continue;
            }
            configurations.add(new LogDeliveryConfiguration(
                    oneOf(params, member + "LogType", "LogType", LOG_TYPES),
                    oneOf(params, member + "DestinationType", "DestinationType", LOG_DESTINATION_TYPES),
                    params.getFirst(member + "DestinationDetails.CloudWatchLogsDetails.LogGroup"),
                    params.getFirst(member + "DestinationDetails.KinesisFirehoseDetails.DeliveryStream"),
                    oneOf(params, member + "LogFormat", "LogFormat", LOG_FORMATS),
                    "active", null));
        }
        return configurations;
    }

    private static String oneOf(MultivaluedMap<String, String> params, String param, String field,
                                List<String> allowed) {
        String value = params.getFirst(param);
        if (value == null || !allowed.contains(value)) {
            throw new AwsException("InvalidParameterValue",
                    "Invalid " + field + " " + value + ". Valid values are " + String.join(", ", allowed) + ".", 400);
        }
        return value;
    }

    private static Integer optionalInt(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue", "Value " + value + " is not a valid integer.", 400);
        }
    }

    private static Integer intParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidParameterValue",
                    "The parameter " + name + " must be an integer.", 400);
        }
    }

    private static Boolean boolParam(MultivaluedMap<String, String> params, String name) {
        String value = params.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        return Boolean.parseBoolean(value.trim());
    }


    private Response handleDescribeReplicationGroups(MultivaluedMap<String, String> params) {
        String filterId = params.getFirst("ReplicationGroupId");
        try {
            Collection<ReplicationGroup> groups = service.listReplicationGroups(filterId);
            XmlBuilder xml = new XmlBuilder().start("ReplicationGroups");
            for (ReplicationGroup g : groups) {
                xml.raw(replicationGroupXml(g));
            }
            xml.end("ReplicationGroups");
            return Response.ok(AwsQueryResponse.envelope("DescribeReplicationGroups", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDeleteReplicationGroup(MultivaluedMap<String, String> params) {
        String groupId = params.getFirst("ReplicationGroupId");
        if (groupId == null || groupId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "ReplicationGroupId is required.", AwsNamespaces.EC, 400);
        }
        try {
            ReplicationGroup group = service.getReplicationGroup(groupId);
            service.deleteReplicationGroup(groupId);
            String result = replicationGroupXml(group);
            return Response.ok(AwsQueryResponse.envelope("DeleteReplicationGroup", AwsNamespaces.EC, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleModifyReplicationGroup(MultivaluedMap<String, String> params) {
        String groupId = params.getFirst("ReplicationGroupId");
        if (groupId == null || groupId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "ReplicationGroupId is required.", AwsNamespaces.EC, 400);
        }
        List<String> userGroupIdsToAdd = extractMemberList(params, "UserGroupIdsToAdd.member.");
        List<String> userGroupIdsToRemove = extractMemberList(params, "UserGroupIdsToRemove.member.");
        try {
            // AtRestEncryptionEnabled and KmsKeyId are fixed at create and not in the modify shape
            ReplicationGroupSettings settings = new ReplicationGroupSettings(null, null,
                    optionalInt(params.getFirst("SnapshotRetentionLimit")), params.getFirst("SnapshotWindow"),
                    params.getFirst("TransitEncryptionMode"),
                    params.containsKey("TransitEncryptionEnabled")
                            ? Boolean.parseBoolean(params.getFirst("TransitEncryptionEnabled")) : null,
                    ParameterGroupChange.of(params.getFirst("CacheParameterGroupName"), params.getFirst("Engine"),
                            params.getFirst("EngineVersion")));
            ReplicationGroup group = service.modifyReplicationGroup(groupId,
                    userGroupIdsToAdd.isEmpty() ? null : userGroupIdsToAdd,
                    userGroupIdsToRemove.isEmpty() ? null : userGroupIdsToRemove,
                    Boolean.parseBoolean(params.getFirst("RemoveUserGroups")),
                    AuthTokenUpdate.of(params.getFirst("AuthToken"), params.getFirst("AuthTokenUpdateStrategy")),
                    settings,
                    optionalSecurityGroupIds(params));
            String result = replicationGroupXml(group);
            return Response.ok(AwsQueryResponse.envelope("ModifyReplicationGroup", AwsNamespaces.EC, result)).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleReplicaCount(MultivaluedMap<String, String> params, boolean increase) {
        String action = increase ? "IncreaseReplicaCount" : "DecreaseReplicaCount";
        try {
            if (!increase && !extractMemberList(params, "ReplicasToRemove.member.").isEmpty()) {
                throw new AwsException("InvalidParameterValue",
                        "Floci decreases the replica count by NewReplicaCount only, not by ReplicasToRemove.", 400);
            }
            ReplicationGroup group = service.changeReplicaCount(params.getFirst("ReplicationGroupId"),
                    intParam(params, "NewReplicaCount"), boolParam(params, "ApplyImmediately"), increase);
            return Response.ok(AwsQueryResponse.envelope(action, AwsNamespaces.EC, replicationGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleTestFailover(MultivaluedMap<String, String> params) {
        try {
            ReplicationGroup group = service.testFailover(params.getFirst("ReplicationGroupId"),
                    params.getFirst("NodeGroupId"));
            return Response.ok(AwsQueryResponse.envelope("TestFailover", AwsNamespaces.EC,
                    replicationGroupXml(group))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    // ── Users ─────────────────────────────────────────────────────────────────

    private Response handleCreateUser(MultivaluedMap<String, String> params) {
        String userId = params.getFirst("UserId");
        String userName = params.getFirst("UserName");
        String accessString = params.getFirst("AccessString");
        String engine = params.getFirst("Engine");

        if (userId == null || userId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "UserId is required.", AwsNamespaces.EC, 400);
        }
        if (userName == null || userName.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "UserName is required.", AwsNamespaces.EC, 400);
        }

        try {
            // A request naming no authentication at all keeps Floci's previous implicit no-password-required.
            UserAuthentication auth = resolveUserAuthentication(params);
            AuthMode authMode = auth != null ? auth.mode() : AuthMode.NO_AUTH;
            List<String> passwords = auth != null ? auth.passwords() : List.of();
            ElastiCacheUser user = service.createUser(userId, userName, authMode, passwords, accessString, engine,
                    parseTags(params));
            return Response.ok(AwsQueryResponse.envelope("CreateUser", AwsNamespaces.EC, userXml(user))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDescribeUsers(MultivaluedMap<String, String> params) {
        String filterId = params.getFirst("UserId");
        String filterEngine = params.getFirst("Engine");
        try {
            Collection<ElastiCacheUser> users = service.listUsers(filterId, filterEngine);
            XmlBuilder xml = new XmlBuilder().start("Users");
            for (ElastiCacheUser u : users) {
                xml.start("member").raw(userXml(u)).end("member");
            }
            xml.end("Users");
            return Response.ok(AwsQueryResponse.envelope("DescribeUsers", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleModifyUser(MultivaluedMap<String, String> params) {
        String userId = params.getFirst("UserId");
        String engine = params.getFirst("Engine");
        if (userId == null || userId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "UserId is required.", AwsNamespaces.EC, 400);
        }
        String accessString = params.getFirst("AccessString");
        String appendAccessString = params.getFirst("AppendAccessString");
        if (accessString != null && appendAccessString != null) {
            return AwsQueryResponse.error("InvalidParameterCombination",
                    "AccessString and AppendAccessString cannot be specified together.", AwsNamespaces.EC, 400);
        }
        try {
            UserAuthentication auth = resolveUserAuthentication(params);
            ElastiCacheUser user = service.modifyUser(userId,
                    auth != null ? auth.mode() : null,
                    auth != null ? auth.passwords() : null,
                    accessString, appendAccessString, engine);
            return Response.ok(AwsQueryResponse.envelope("ModifyUser", AwsNamespaces.EC, userXml(user))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDeleteUser(MultivaluedMap<String, String> params) {
        String userId = params.getFirst("UserId");
        if (userId == null || userId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue", "UserId is required.", AwsNamespaces.EC, 400);
        }
        try {
            ElastiCacheUser user = service.getUser(userId);
            service.deleteUser(userId);
            return Response.ok(AwsQueryResponse.envelope("DeleteUser", AwsNamespaces.EC, userXml(user))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    // ── User groups ───────────────────────────────────────────────────────────

    private Response handleCreateUserGroup(MultivaluedMap<String, String> params, String region) {
        try {
            ElastiCacheUserGroup userGroup = service.createUserGroup(params.getFirst("UserGroupId"),
                    params.getFirst("Engine"), extractMemberList(params, "UserIds.member."), region,
                    parseTags(params));
            return Response.ok(AwsQueryResponse.envelope("CreateUserGroup", AwsNamespaces.EC,
                    userGroupXml(userGroup))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDescribeUserGroups(MultivaluedMap<String, String> params) {
        try {
            Collection<ElastiCacheUserGroup> userGroups = service.listUserGroups(params.getFirst("UserGroupId"));
            XmlBuilder xml = new XmlBuilder().start("UserGroups");
            for (ElastiCacheUserGroup userGroup : userGroups) {
                xml.start("member").raw(userGroupXml(userGroup)).end("member");
            }
            xml.end("UserGroups");
            return Response.ok(AwsQueryResponse.envelope("DescribeUserGroups", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleModifyUserGroup(MultivaluedMap<String, String> params) {
        try {
            ElastiCacheUserGroup userGroup = service.modifyUserGroup(params.getFirst("UserGroupId"),
                    extractMemberList(params, "UserIdsToAdd.member."),
                    extractMemberList(params, "UserIdsToRemove.member."),
                    params.getFirst("Engine"));
            return Response.ok(AwsQueryResponse.envelope("ModifyUserGroup", AwsNamespaces.EC,
                    userGroupXml(userGroup))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDeleteUserGroup(MultivaluedMap<String, String> params) {
        try {
            ElastiCacheUserGroup userGroup = service.deleteUserGroup(params.getFirst("UserGroupId"));
            return Response.ok(AwsQueryResponse.envelope("DeleteUserGroup", AwsNamespaces.EC,
                    userGroupXml(userGroup))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private String userGroupXml(ElastiCacheUserGroup g) {
        XmlBuilder xml = new XmlBuilder()
                .elem("UserGroupId", g.getUserGroupId())
                .elem("Status", g.getStatus())
                .elem("Engine", g.getEngine());
        xml.start("UserIds");
        for (String userId : g.getUserIds()) {
            xml.elem("member", userId);
        }
        xml.end("UserIds");
        // MinimumEngineVersion: the only value AWS documents, as on users.
        xml.elem("MinimumEngineVersion", "6.0");
        xml.start("ReplicationGroups");
        for (String replicationGroupId : service.replicationGroupIdsUsing(g.getUserGroupId())) {
            xml.elem("member", replicationGroupId);
        }
        xml.end("ReplicationGroups");
        xml.raw(memberListXml("ServerlessCaches", g.getServerlessCacheEngines().keySet().stream()
                .map(key -> key.contains("/") ? key.substring(key.indexOf('/') + 1) : key)
                .distinct()
                .toList()));
        xml.elem("ARN", g.getArn());
        return xml.build();
    }

    // ── Engine Versions ───────────────────────────────────────────────────────

    private Response handleDescribeCacheEngineVersions(MultivaluedMap<String, String> params) {
        PaginatedResult<ElastiCacheService.CacheEngineVersion> page;
        try {
            page = service.describeCacheEngineVersions(
                    params.getFirst("Engine"), params.getFirst("EngineVersion"),
                    params.getFirst("CacheParameterGroupFamily"), Boolean.TRUE.equals(ElastiCacheServerlessQueryHandler.bool(params, "DefaultOnly")),
                    intParam(params, "MaxRecords"), params.getFirst("Marker"));
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
        XmlBuilder xml = new XmlBuilder().start("CacheEngineVersions");
        for (ElastiCacheService.CacheEngineVersion v : page.items()) {
            xml.start("CacheEngineVersion")
                    .elem("Engine", v.engine())
                    .elem("EngineVersion", v.engineVersion())
                    .elem("CacheParameterGroupFamily", v.family())
                    .elem("CacheEngineDescription", v.engine())
                    .elem("CacheEngineVersionDescription", v.engine() + " version " + v.engineVersion())
                    .end("CacheEngineVersion");
        }
        xml.end("CacheEngineVersions");
        if (page.nextToken() != null) {
            xml.elem("Marker", page.nextToken());
        }
        return Response.ok(AwsQueryResponse.envelope("DescribeCacheEngineVersions", AwsNamespaces.EC,
                xml.build())).build();
    }

    // ── Cache Clusters (Memcached, and single-node Redis/Valkey) ──────────────

    private Response handleCreateCacheCluster(MultivaluedMap<String, String> params, String region) {
        String clusterId = params.getFirst("CacheClusterId");
        String engine = params.getFirst("Engine");

        if (clusterId == null || clusterId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "CacheClusterId is required.", AwsNamespaces.EC, 400);
        }
        if (!"memcached".equalsIgnoreCase(engine) && !"redis".equalsIgnoreCase(engine)
                && !"valkey".equalsIgnoreCase(engine)) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "Engine must be 'memcached', 'redis' or 'valkey'.", AwsNamespaces.EC, 400);
        }

        try {
            ElastiCacheService.CreateCacheClusterRequest request = new ElastiCacheService.CreateCacheClusterRequest(
                            clusterId,
                            engine,
                            params.getFirst("EngineVersion"),
                            params.getFirst("CacheNodeType"),
                            intParam(params, "NumCacheNodes"),
                            intParam(params, "Port"),
                            cacheClusterAuthMode(params),
                            params.getFirst("AuthToken"),
                            params.getFirst("CacheParameterGroupName"),
                            params.getFirst("CacheSubnetGroupName"),
                            optionalInt(params.getFirst("SnapshotRetentionLimit")),
                            params.getFirst("SnapshotWindow"),
                            params.getFirst("PreferredMaintenanceWindow"),
                            params.getFirst("PreferredAvailabilityZone"),
                            parseSecurityGroupIds(params),
                            params.getFirst("NetworkType"),
                            params.getFirst("IpDiscovery"),
                            boolParam(params, "AtRestEncryptionEnabled"),
                            region,
                            parseTags(params),
                            boolParam(params, "AutoMinorVersionUpgrade"),
                            boolParam(params, "TransitEncryptionEnabled"));
            CacheCluster cluster = "memcached".equalsIgnoreCase(engine)
                    ? memcachedService.createCacheCluster(request)
                    : service.createCacheCluster(request);
            return Response.ok(AwsQueryResponse.envelope("CreateCacheCluster", AwsNamespaces.EC,
                    cacheClusterXml(cluster, false))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    /** Read exactly as CreateReplicationGroup reads it, so both actions agree about one request. */
    private static AuthMode cacheClusterAuthMode(MultivaluedMap<String, String> params) {
        String authToken = params.getFirst("AuthToken");
        if (authToken != null && !authToken.isBlank()) {
            return AuthMode.PASSWORD;
        }
        // Bug #4502: Open-access TLS clusters remain NO_AUTH
        return AuthMode.NO_AUTH;
    }

    private Response handleDescribeCacheClusters(MultivaluedMap<String, String> params) {
        String filterId = params.getFirst("CacheClusterId");
        boolean showNodeInfo = "true".equalsIgnoreCase(params.getFirst("ShowCacheNodeInfo"));
        boolean filtered = filterId != null && !filterId.isBlank();
        try {
            // Cache clusters are stored per account; like AWS, only the request's Region's are listed.
            List<ElastiCacheService.MemberCacheCluster> members = service.listMemberCacheClusters(filterId);
            List<CacheCluster> clusterList = new ArrayList<>(service.findCacheClusters(filterId).stream()
                    .filter(c -> regionResolver.inRequestRegion(c.getArn())).toList());
            // The Memcached lookup is the one that raises CacheClusterNotFound for an unknown id,
            // which is the right answer only once no other source has answered.
            if (!filtered || (members.isEmpty() && clusterList.isEmpty())) {
                memcachedService.listCacheClusters(filterId).stream()
                        .filter(c -> regionResolver.inRequestRegion(c.getArn()))
                        .forEach(clusterList::add);
                if (filtered && clusterList.isEmpty()) {
                    throw new AwsException("CacheClusterNotFound", "Cache cluster " + filterId + " not found.", 404);
                }
            }
            XmlBuilder xml = new XmlBuilder().start("CacheClusters");
            for (CacheCluster c : clusterList) {
                xml.raw(cacheClusterXml(c, showNodeInfo));
            }
            for (ElastiCacheService.MemberCacheCluster member : members) {
                xml.raw(memberCacheClusterXml(member, showNodeInfo));
            }
            xml.end("CacheClusters");
            return Response.ok(AwsQueryResponse.envelope("DescribeCacheClusters", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private String memberCacheClusterXml(ElastiCacheService.MemberCacheCluster member, boolean showNodeInfo) {
        ReplicationGroup g = member.group();
        boolean authTokenEnabled = authTokenEnabled(g);
        XmlBuilder xml = new XmlBuilder()
                .start("CacheCluster")
                  .elem("CacheClusterId", member.cacheClusterId())
                  .elem("CacheClusterStatus", memberCacheClusterStatus(g))
                  .elem("NumCacheNodes", 1L)
                  .elem("ReplicationGroupId", g.getReplicationGroupId())
                  .elem("AutoMinorVersionUpgrade", true)
                  .elem("AuthTokenEnabled", authTokenEnabled)
                  .elem("TransitEncryptionEnabled", transitEncryptionEnabled(g))
                  .elem("AtRestEncryptionEnabled", g.isAtRestEncryptionEnabled());
        appendPendingAuthToken(xml, g);
        if (g.getTransitEncryptionMode() != null) {
            xml.elem("TransitEncryptionMode", g.getTransitEncryptionMode());
        }
        if (g.getEngine() != null) {
            xml.elem("Engine", g.getEngine());
        }
        if (g.getEngineVersion() != null) {
            xml.elem("EngineVersion", g.getEngineVersion());
        }
        if (g.getCacheNodeType() != null) {
            xml.elem("CacheNodeType", g.getCacheNodeType());
        }
        if (g.getCacheParameterGroupName() != null) {
            xml.start("CacheParameterGroup")
               .elem("CacheParameterGroupName", g.getCacheParameterGroupName())
               .elem("ParameterApplyStatus", "in-sync")
               .end("CacheParameterGroup");
        }
        if (g.getCacheSubnetGroupName() != null) {
            xml.elem("CacheSubnetGroupName", g.getCacheSubnetGroupName());
        }
        appendSecurityGroups(xml, g.getSecurityGroupIds());
        if (showNodeInfo && g.getConfigurationEndpoint() != null) {
            xml.start("CacheNodes")
               .start("CacheNode")
                 .elem("CacheNodeId", "0001")
                 .elem("CacheNodeStatus", "available")
                 .start("Endpoint")
                   .elem("Address", g.getConfigurationEndpoint().address())
                   .elem("Port", (long) member.port())
                 .end("Endpoint")
               .end("CacheNode")
               .end("CacheNodes");
        }
        return xml.end("CacheCluster").build();
    }

    /**
     * Members mirror the group's status, except {@code create-failed}: that value is only legal
     * on ReplicationGroup.Status, so members report the documented {@code restore-failed}.
     */
    private static String memberCacheClusterStatus(ReplicationGroup g) {
        if (g.getStatus() == ReplicationGroupStatus.CREATE_FAILED) {
            return "restore-failed";
        }
        return g.getStatus().wireName();
    }

    private Response handleDeleteCacheCluster(MultivaluedMap<String, String> params) {
        String clusterId = params.getFirst("CacheClusterId");
        if (clusterId == null || clusterId.isBlank()) {
            return AwsQueryResponse.error("InvalidParameterValue",
                    "CacheClusterId is required.", AwsNamespaces.EC, 400);
        }
        try {
            // Standalone redis/valkey clusters are stored apart from Memcached ones, so the id is
            // looked for there first and the Memcached delete keeps raising the not-found fault.
            CacheCluster cluster = service.findCacheClusters(clusterId).isEmpty()
                    ? memcachedService.deleteCacheCluster(clusterId)
                    : service.deleteCacheCluster(clusterId);
            return Response.ok(AwsQueryResponse.envelope("DeleteCacheCluster", AwsNamespaces.EC,
                    cacheClusterXml(cluster, false))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    // ── Subnet / Parameter Groups (read-only describes for resources not modeled) ────

    private Response handleCreateCacheSubnetGroup(MultivaluedMap<String, String> params) {
        try {
            CacheSubnetGroup group = service.createCacheSubnetGroup(
                    params.getFirst("CacheSubnetGroupName"),
                    params.getFirst("CacheSubnetGroupDescription"),
                    parseSubnetIds(params),
                    parseTags(params));
            XmlBuilder xml = new XmlBuilder();
            appendSubnetGroup(xml, group);
            return Response.ok(AwsQueryResponse.envelope("CreateCacheSubnetGroup", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleCreateSnapshot(MultivaluedMap<String, String> params) {
        try {
            ElastiCacheSnapshot snapshot = service.createSnapshot(params.getFirst("SnapshotName"),
                    params.getFirst("ReplicationGroupId"), params.getFirst("CacheClusterId"), parseTags(params));
            XmlBuilder xml = new XmlBuilder();
            appendSnapshot(xml, snapshot);
            return Response.ok(AwsQueryResponse.envelope("CreateSnapshot", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDescribeSnapshots(MultivaluedMap<String, String> params) {
        try {
            PaginatedResult<ElastiCacheSnapshot> page = service.describeSnapshots(params.getFirst("SnapshotName"),
                    params.getFirst("ReplicationGroupId"), params.getFirst("CacheClusterId"),
                    params.getFirst("SnapshotSource"), intParam(params, "MaxRecords"), params.getFirst("Marker"));
            XmlBuilder xml = new XmlBuilder().start("Snapshots");
            page.items().forEach(snapshot -> appendSnapshot(xml, snapshot));
            xml.end("Snapshots");
            if (page.nextToken() != null) {
                xml.elem("Marker", page.nextToken());
            }
            return Response.ok(AwsQueryResponse.envelope("DescribeSnapshots", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDeleteSnapshot(MultivaluedMap<String, String> params) {
        try {
            ElastiCacheSnapshot snapshot = service.deleteSnapshot(params.getFirst("SnapshotName"));
            XmlBuilder xml = new XmlBuilder();
            appendSnapshot(xml, snapshot);
            return Response.ok(AwsQueryResponse.envelope("DeleteSnapshot", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private static void appendSnapshot(XmlBuilder xml, ElastiCacheSnapshot s) {
        String created = s.getCreatedAt() != null ? s.getCreatedAt().toString() : "";
        xml.start("Snapshot")
                .elem("SnapshotName", s.getSnapshotName())
                .elem("ReplicationGroupId", s.getReplicationGroupId())
                .elem("ReplicationGroupDescription", s.getReplicationGroupDescription());
        if (s.getCacheClusterId() != null) {
            xml.elem("CacheClusterId", s.getCacheClusterId());
        }
        xml.elem("SnapshotStatus", s.getSnapshotStatus())
                .elem("SnapshotSource", s.getSnapshotSource())
                .elem("CacheNodeType", s.getCacheNodeType())
                .elem("Engine", s.getEngine())
                .elem("EngineVersion", s.getEngineVersion())
                .elem("NumNodeGroups", 1)
                .elem("ARN", s.getArn())
                .start("NodeSnapshots")
                .start("NodeSnapshot")
                .elem("NodeGroupId", "0001")
                .elem("CacheSize", s.getSizeBytes() + " bytes")
                .elem("SnapshotCreateTime", created)
                .end("NodeSnapshot")
                .end("NodeSnapshots")
                .end("Snapshot");
    }

    private Response handleDescribeCacheSubnetGroups(MultivaluedMap<String, String> params) {
        try {
            List<CacheSubnetGroup> groups =
                    service.describeCacheSubnetGroups(params.getFirst("CacheSubnetGroupName"));
            XmlBuilder xml = new XmlBuilder().start("CacheSubnetGroups");
            groups.forEach(group -> appendSubnetGroup(xml, group));
            xml.end("CacheSubnetGroups");
            return Response.ok(AwsQueryResponse.envelope("DescribeCacheSubnetGroups", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleModifyCacheSubnetGroup(MultivaluedMap<String, String> params) {
        try {
            CacheSubnetGroup group = service.modifyCacheSubnetGroup(
                    params.getFirst("CacheSubnetGroupName"),
                    params.getFirst("CacheSubnetGroupDescription"),
                    parseSubnetIds(params));
            XmlBuilder xml = new XmlBuilder();
            appendSubnetGroup(xml, group);
            return Response.ok(AwsQueryResponse.envelope("ModifyCacheSubnetGroup", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDeleteCacheSubnetGroup(MultivaluedMap<String, String> params) {
        try {
            service.deleteCacheSubnetGroup(params.getFirst("CacheSubnetGroupName"));
            return Response.ok(AwsQueryResponse.envelope("DeleteCacheSubnetGroup", AwsNamespaces.EC, "")).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private void appendSubnetGroup(XmlBuilder xml, CacheSubnetGroup group) {
        xml.start("CacheSubnetGroup")
                .elem("CacheSubnetGroupName", group.getName())
                .elem("CacheSubnetGroupDescription", group.getDescription())
                .elem("VpcId", group.getVpcId())
                .start("Subnets");
        group.getSubnetAvailabilityZones().forEach((subnetId, availabilityZone) -> xml
                .start("Subnet")
                .elem("SubnetIdentifier", subnetId)
                .start("SubnetAvailabilityZone").elem("Name", availabilityZone).end("SubnetAvailabilityZone")
                .start("SupportedNetworkTypes").elem("member", "ipv4").end("SupportedNetworkTypes")
                .end("Subnet"));
        xml.end("Subnets")
                .start("SupportedNetworkTypes").elem("member", "ipv4").end("SupportedNetworkTypes")
                .elem("ARN", AwsArnUtils.Arn.of("elasticache", regionResolver.getRegion(),
                        regionResolver.getAccountId(), "subnetgroup:" + group.getName()).toString())
                .end("CacheSubnetGroup");
    }

    /** Reads the SubnetIds list under every spelling the Query protocol sends it in. */
    private static List<String> parseSubnetIds(MultivaluedMap<String, String> params) {
        List<String> subnetIds = new ArrayList<>();
        for (String prefix : List.of("SubnetIds.SubnetIdentifier", "SubnetIds.member")) {
            for (int i = 1; ; i++) {
                String subnetId = params.getFirst(prefix + "." + i);
                if (subnetId == null) {
                    break;
                }
                subnetIds.add(subnetId);
            }
        }
        return subnetIds;
    }

    /** Reads the SecurityGroupIds list under every spelling the Query protocol sends it in. */
    private static List<String> parseSecurityGroupIds(MultivaluedMap<String, String> params) {
        List<String> securityGroupIds = new ArrayList<>();
        for (String prefix : List.of("SecurityGroupIds.SecurityGroupId", "SecurityGroupIds.member")) {
            for (int i = 1; ; i++) {
                String securityGroupId = params.getFirst(prefix + "." + i);
                if (securityGroupId == null) {
                    break;
                }
                securityGroupIds.add(securityGroupId);
            }
        }
        return securityGroupIds;
    }

    /**
     * A modify that names no SecurityGroupIds leaves the memberships untouched, so the absent
     * list must read as null, never as the empty list a replace would mean.
     */
    private static List<String> optionalSecurityGroupIds(MultivaluedMap<String, String> params) {
        List<String> securityGroupIds = parseSecurityGroupIds(params);
        return securityGroupIds.isEmpty() ? null : securityGroupIds;
    }

private Response handleCreateCacheParameterGroup(MultivaluedMap<String, String> params) {
        try {
            CacheParameterGroup group = service.createCacheParameterGroup(
                    params.getFirst("CacheParameterGroupName"),
                    params.getFirst("CacheParameterGroupFamily"),
                    params.getFirst("Description"),
                    parseTags(params));
            XmlBuilder xml = new XmlBuilder();
            appendParameterGroup(xml, group);
            return Response.ok(AwsQueryResponse.envelope("CreateCacheParameterGroup", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDescribeCacheParameterGroups(MultivaluedMap<String, String> params) {
        try {
            List<CacheParameterGroup> groups =
                    service.describeCacheParameterGroups(params.getFirst("CacheParameterGroupName"));
            XmlBuilder xml = new XmlBuilder().start("CacheParameterGroups");
            groups.forEach(group -> appendParameterGroup(xml, group));
            xml.end("CacheParameterGroups");
            return Response.ok(AwsQueryResponse.envelope("DescribeCacheParameterGroups", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleModifyCacheParameterGroup(MultivaluedMap<String, String> params) {
        try {
            String name = params.getFirst("CacheParameterGroupName");
            service.modifyCacheParameterGroup(name, parseParameterNameValues(params));
            XmlBuilder xml = new XmlBuilder().elem("CacheParameterGroupName", name);
            return Response.ok(AwsQueryResponse.envelope("ModifyCacheParameterGroup", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleDescribeCacheParameters(MultivaluedMap<String, String> params) {
        try {
            CacheParameterGroup group = service.requireParameterGroup(params.getFirst("CacheParameterGroupName"));
            // floci stores only what a caller set, so every parameter it can report has source "user".
            // A request for another source gets the empty list rather than invented defaults.
            String source = params.getFirst("Source");
            boolean includeUserParameters = source == null || source.isBlank() || "user".equals(source);

            XmlBuilder xml = new XmlBuilder().start("Parameters");
            if (includeUserParameters) {
                group.getParameters().forEach((name, value) -> xml
                        .start("Parameter")
                        .elem("ParameterName", name)
                        .elem("ParameterValue", value)
                        .elem("Source", "user")
                        .elem("IsModifiable", true)
                        .end("Parameter"));
            }
            xml.end("Parameters")
                    .start("CacheNodeTypeSpecificParameters").end("CacheNodeTypeSpecificParameters");
            return Response.ok(AwsQueryResponse.envelope("DescribeCacheParameters", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    /**
     * Tags for a resource ARN. Only parameter groups carry tags in floci, so any other ARN reports
     * none — which is what floci knows, rather than a guess at what AWS would hold.
     */
    private Response handleListTagsForResource(MultivaluedMap<String, String> params) {
        try {
            String resourceName = params.getFirst("ResourceName");
            String[] arn = resourceName == null ? new String[0] : resourceName.split(":", -1);
            if (arn.length != 7 || !"arn".equals(arn[0])) {
                throw new AwsException("InvalidARN", "Input ARN string does not have 7 components.", 400);
            }
            // Every component names part of the resource, so each is checked before the name is
            // used: a partition, service, region or account that is not this one asks about a
            // different resource, and answering from the trailing name would describe the wrong.
            String partition = AwsRegions.partitionFor(regionResolver.getRegion());
            if (!partition.equals(arn[1])) {
                throw new AwsException("InvalidARN", "partition field is wrong. Expected value is " + partition, 400);
            }
            if (!"elasticache".equals(arn[2])) {
                throw new AwsException("InvalidARN",
                        "service field is wrong. Expected value is elasticache", 400);
            }
            if (!regionResolver.getRegion().equals(arn[3])) {
                throw new AwsException("InvalidParameterValue",
                        "Unauthorized call. Please check the region or customer id", 400);
            }
            if (!regionResolver.getAccountId().equals(arn[4])) {
                throw new AwsException("InvalidParameterValue",
                        "The resource ARN does not belong to the caller's account.", 400);
            }

            Map<String, String> tags = Map.of();
            if ("serverlesscache".equals(arn[5])) {
                tags = serverlessHandler.getTags(arn[6]);
            }
            if ("replicationgroup".equals(arn[5])) {
                // the store keys groups by id alone; the record must be the one the ARN names
                ReplicationGroup group = service.getReplicationGroup(arn[6]);
                if (group.getArn() != null && !group.getArn().equalsIgnoreCase(resourceName)) {
                    throw new AwsException("ReplicationGroupNotFoundFault",
                            "Replication group " + arn[6] + " not found.", 404);
                }
                tags = group.getTags();
            }
            if ("cluster".equals(arn[5])) {
                CacheCluster cluster = service.findCacheClusters(arn[6]).stream().findFirst().orElse(null);
                if (cluster != null) {
                    // Same shape as the replicationgroup arm: the store keys clusters by id
                    // alone, so the record found must also be the one this ARN names.
                    if (cluster.getArn() != null && !cluster.getArn().equalsIgnoreCase(resourceName)) {
                        throw new AwsException("CacheClusterNotFound",
                                "Cache cluster " + arn[6] + " not found.", 404);
                    }
                    tags = cluster.getTags();
                } else if (service.listMemberCacheClusters(arn[6]).isEmpty()) {
                    CacheCluster mcCluster = memcachedService.getCacheCluster(arn[6]);
                    if (mcCluster.getArn() != null && !mcCluster.getArn().equalsIgnoreCase(resourceName)) {
                        throw new AwsException("CacheClusterNotFound",
                                "Cache cluster " + arn[6] + " not found.", 404);
                    }
                    tags = mcCluster.getTags();
                }
            }
            if ("subnetgroup".equals(arn[5])) {
                tags = service.describeCacheSubnetGroups(arn[6]).getFirst().getTags();
            }
            if ("parametergroup".equals(arn[5])) {
                tags = service.findParameterGroup(arn[6])
                        .orElseThrow(() -> new AwsException("CacheParameterGroupNotFound",
                                arn[6] + " is not present", 404))
                        .getTags();
            }
            if ("user".equals(arn[5])) {
                ElastiCacheUser user = service.getUser(arn[6]);
                if (user.getArn() != null && !user.getArn().equalsIgnoreCase(resourceName)) {
                    throw new AwsException("UserNotFound", "User " + arn[6] + " not found.", 404);
                }
                tags = user.getTags();
            }
            if ("snapshot".equals(arn[5])) {
                ElastiCacheSnapshot snapshot = service.getSnapshot(arn[6]);
                if (snapshot.getArn() != null && !snapshot.getArn().equalsIgnoreCase(resourceName)) {
                    throw new AwsException("SnapshotNotFoundFault", "Snapshot " + arn[6] + " not found.", 404);
                }
                tags = snapshot.getTags();
            }
            if ("usergroup".equals(arn[5])) {
                ElastiCacheUserGroup userGroup = service.getUserGroup(arn[6]);
                if (userGroup.getArn() != null && !userGroup.getArn().equalsIgnoreCase(resourceName)) {
                    throw new AwsException("UserGroupNotFound", "User group " + arn[6] + " not found.", 404);
                }
                tags = userGroup.getTags();
            }
            XmlBuilder xml = new XmlBuilder().start("TagList");
            tags.forEach((key, value) -> xml.start("Tag")
                    .elem("Key", key)
                    .elem("Value", value)
                    .end("Tag"));
            xml.end("TagList");
            return Response.ok(AwsQueryResponse.envelope("ListTagsForResource", AwsNamespaces.EC, xml.build())).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleAddTagsToResource(MultivaluedMap<String, String> params, String region) {
        try {
            String resourceArn = requiredResourceArn(params);
            Map<String, String> tags = parseMutationTags(params);
            Map<String, String> updated = isServerlessResource(resourceArn)
                    ? serverlessHandler.addTagsToResource(resourceArn, tags, region)
                    : service.addTagsToResource(resourceArn, tags, region);
            return Response.ok(AwsQueryResponse.envelope("AddTagsToResource", AwsNamespaces.EC,
                    tagListXml(updated))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private Response handleRemoveTagsFromResource(MultivaluedMap<String, String> params, String region) {
        try {
            String resourceArn = requiredResourceArn(params);
            List<String> tagKeys = extractMemberList(params, "TagKeys.member.");
            if (tagKeys.isEmpty() || tagKeys.stream().anyMatch(key -> key == null || key.isBlank())) {
                throw new AwsException("InvalidParameterValue", "TagKeys must contain at least one key.", 400);
            }
            Map<String, String> tags = isServerlessResource(resourceArn)
                    ? serverlessHandler.removeTagsFromResource(resourceArn, tagKeys, region)
                    : service.removeTagsFromResource(resourceArn, tagKeys, region);
            return Response.ok(AwsQueryResponse.envelope("RemoveTagsFromResource", AwsNamespaces.EC,
                    tagListXml(tags))).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private static String tagListXml(Map<String, String> tags) {
        XmlBuilder xml = new XmlBuilder().start("TagList");
        tags.forEach((key, value) -> xml.start("Tag")
                .elem("Key", key)
                .elem("Value", value)
                .end("Tag"));
        return xml.end("TagList").build();
    }

    private static String requiredResourceArn(MultivaluedMap<String, String> params) {
        String resourceArn = params.getFirst("ResourceName");
        if (resourceArn == null || resourceArn.isBlank()) {
            throw new AwsException("InvalidParameterValue", "ResourceName is required.", 400);
        }
        return resourceArn;
    }

    private static boolean isServerlessResource(String resourceArn) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(resourceArn);
            String resource = arn.resource();
            int separator = resource.indexOf(':');
            return separator > 0 && "serverlesscache".equals(resource.substring(0, separator));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private Response handleDeleteCacheParameterGroup(MultivaluedMap<String, String> params) {
        try {
            service.deleteCacheParameterGroup(params.getFirst("CacheParameterGroupName"));
            return Response.ok(AwsQueryResponse.envelope("DeleteCacheParameterGroup", AwsNamespaces.EC, "")).build();
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), AwsNamespaces.EC, e.getHttpStatus());
        }
    }

    private void appendParameterGroup(XmlBuilder xml, CacheParameterGroup group) {
        xml.start("CacheParameterGroup")
                .elem("CacheParameterGroupName", group.getName())
                .elem("CacheParameterGroupFamily", group.getFamily())
                .elem("Description", group.getDescription())
                .elem("IsGlobal", false)
                .elem("ARN", parameterGroupArn(group.getName()))
                .end("CacheParameterGroup");
    }

    private String parameterGroupArn(String name) {
        return AwsArnUtils.Arn.of("elasticache", regionResolver.getRegion(),
                regionResolver.getAccountId(), "parametergroup:" + name).toString();
    }

    /**
     * Reads a Query-protocol list of pairs under every spelling it arrives in. The member element
     * takes its name from the shape's {@code locationName} — {@code Tag} and
     * {@code ParameterNameValue} here, not {@code member} — and SDKs differ, so each is tried.
     */
    private static Map<String, String> parsePairs(MultivaluedMap<String, String> params,
                                                  List<String> prefixes, String keyName, String valueName) {
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String prefix : prefixes) {
            for (int i = 1; ; i++) {
                String key = params.getFirst(prefix + "." + i + "." + keyName);
                if (key == null) {
                    break;
                }
                pairs.put(key, params.getFirst(prefix + "." + i + "." + valueName));
            }
        }
        return pairs;
    }

    private static Map<String, String> parseTags(MultivaluedMap<String, String> params) {
        return parsePairs(params, List.of("Tags.Tag", "Tags.member", "Tag"), "Key", "Value");
    }

    private static Map<String, String> parseMutationTags(MultivaluedMap<String, String> params) {
        Map<String, String> tags = parseTags(params);
        boolean memberPresent = false;
        for (String prefix : List.of("Tags.Tag", "Tags.member", "Tag")) {
            for (int index = 1; ; index++) {
                String key = params.getFirst(prefix + "." + index + ".Key");
                String value = params.getFirst(prefix + "." + index + ".Value");
                if (key == null && value == null) {
                    break;
                }
                memberPresent = true;
                if (key == null || key.isBlank()) {
                    throw new AwsException("InvalidParameterValue", "Tag key cannot be null or empty.", 400);
                }
                // The AWS model permits a null tag value, so only the key is required here.
            }
        }
        if (!memberPresent || tags.isEmpty()) {
            throw new AwsException("InvalidParameterValue", "At least one tag is required.", 400);
        }
        return tags;
    }

    private static Map<String, String> parseParameterNameValues(MultivaluedMap<String, String> params) {
        return parsePairs(params,
                List.of("ParameterNameValues.ParameterNameValue", "ParameterNameValues.member"),
                "ParameterName", "ParameterValue");
    }

    // ── IAM Token Validation ──────────────────────────────────────────────────

    private Response handleValidateIamAuthToken(MultivaluedMap<String, String> params) {
        String token = params.getFirst("Token");
        if (token == null || token.isBlank()) {
            return AwsQueryResponse.error("InvalidParameter", "Token parameter is required.", AwsNamespaces.EC, 400);
        }
        try {
            boolean valid = sigV4Validator.validate(token, null, null);
            if (!valid) {
                return AwsQueryResponse.error("SignatureDoesNotMatch",
                        "The request signature does not match.", AwsNamespaces.EC, 403);
            }
            String clusterId = extractUriHost(token);
            String userId = extractQueryParam(token, "User");
            LOG.infov("ElastiCache IAM token validated: clusterId={0} userId={1}", clusterId, userId);
            String result = new XmlBuilder()
                    .elem("Valid", true)
                    .elem("ClusterId", clusterId)
                    .elem("UserId", userId)
                    .build();
            return Response.ok(AwsQueryResponse.envelope("ValidateIamAuthToken", AwsNamespaces.EC, result)).build();
        } catch (Exception e) {
            // No message: it can quote the token, with its security token and signature.
            LOG.warnv("ElastiCache token validation error: {0}", e.getClass().getSimpleName());
            return AwsQueryResponse.error("InvalidToken", "Failed to validate token.", AwsNamespaces.EC, 400);
        }
    }

    // ── XML helpers ───────────────────────────────────────────────────────────

    /**
     * A cache cluster as its engine has AWS report it. Memcached carries a ConfigurationEndpoint,
     * the address of its node-discovery endpoint; a single-node redis or valkey cluster has none,
     * and its endpoint is the node's, reported under CacheNodes when the request asks for node
     * info. terraform-provider-aws reads {@code port} from whichever of the two is present, so a
     * redis cluster answering with a ConfigurationEndpoint instead would report itself as the
     * wrong thing.
     */
    private String cacheClusterXml(CacheCluster c, boolean showNodeInfo) {
        Endpoint ep = c.getConfigurationEndpoint();
        XmlBuilder xml = new XmlBuilder()
                .start("CacheCluster")
                  .elem("CacheClusterId", c.getCacheClusterId())
                  .elem("CacheClusterStatus", c.getCacheClusterStatus().wireName())
                  .elem("Engine", c.getEngine())
                  .elem("EngineVersion", c.getEngineVersion())
                  .elem("AutoMinorVersionUpgrade", c.isAutoMinorVersionUpgrade());
        boolean memcached = "memcached".equals(c.getEngine());
        int numCacheNodes = c.getNumCacheNodes();
        if (memcached) {
            if (ep != null) {
                xml.start("ConfigurationEndpoint")
                   .elem("Address", ep.address())
                   .elem("Port", (long) ep.port())
                   .end("ConfigurationEndpoint");
            }
            // A record persisted before node counts were stored reads back 0; the cluster it
            // describes was created with AWS's default of one node.
            numCacheNodes = Math.max(1, numCacheNodes);
            xml.elem("NumCacheNodes", (long) numCacheNodes);
        } else {
            xml.elem("NumCacheNodes", (long) numCacheNodes)
               .elem("AuthTokenEnabled", c.getAuthMode() == AuthMode.PASSWORD)
               .elem("TransitEncryptionEnabled", c.isEncryptedInTransit())
               .elem("AtRestEncryptionEnabled", c.isAtRestEncryptionEnabled())
               .elem("SnapshotRetentionLimit", (long) c.getSnapshotRetentionLimit())
               .elem("SnapshotWindow", c.getSnapshotWindow() != null
                       ? c.getSnapshotWindow() : ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW)
               .elem("PreferredMaintenanceWindow", c.getPreferredMaintenanceWindow() != null
                       ? c.getPreferredMaintenanceWindow() : BackupWindows.DEFAULT_MAINTENANCE_WINDOW);
        }
        if (c.getCacheClusterCreateTime() != null) {
            xml.elem("CacheClusterCreateTime", c.getCacheClusterCreateTime().toString());
        }
        if (c.getPreferredAvailabilityZone() != null) {
            xml.elem("PreferredAvailabilityZone", c.getPreferredAvailabilityZone());
        }
        if (c.getNetworkType() != null) {
            xml.elem("NetworkType", c.getNetworkType());
        }
        if (c.getIpDiscovery() != null) {
            xml.elem("IpDiscovery", c.getIpDiscovery());
        }
        appendSecurityGroups(xml, c.getSecurityGroupIds());
        if (c.getCacheNodeType() != null) {
            xml.elem("CacheNodeType", c.getCacheNodeType());
        }
        if (c.getCacheParameterGroupName() != null) {
            xml.start("CacheParameterGroup")
               .elem("CacheParameterGroupName", c.getCacheParameterGroupName())
               .elem("ParameterApplyStatus", "in-sync")
               .end("CacheParameterGroup");
        }
        if (c.getCacheSubnetGroupName() != null) {
            xml.elem("CacheSubnetGroupName", c.getCacheSubnetGroupName());
        }
        if (c.getArn() != null) {
            xml.elem("ARN", c.getArn());
        }
        if (showNodeInfo && ep != null) {
            // terraform-provider-aws dereferences CacheNodeCreateTime and ParameterGroupStatus
            // without a nil check while adopting the resource, so a node carrying only an
            // endpoint fails the refresh right after a successful create. Both are stable
            // metadata AWS returns on every available node, and both are already known here:
            // a node was created with its cluster, and its parameter group has the same in-sync
            // status reported for the cluster above. A redis cluster has one node; a Memcached
            // cluster has NumCacheNodes, all served by its one container, so every node reports
            // the cluster's endpoint.
            xml.start("CacheNodes");
            for (int node = 1; node <= (memcached ? numCacheNodes : 1); node++) {
                xml.start("CacheNode")
                     .elem("CacheNodeId", String.format("%04d", node))
                     .elem("CacheNodeStatus", "available");
                if (c.getCacheClusterCreateTime() != null) {
                    xml.elem("CacheNodeCreateTime", c.getCacheClusterCreateTime().toString());
                }
                xml.start("Endpoint")
                     .elem("Address", ep.address())
                     .elem("Port", (long) ep.port())
                   .end("Endpoint")
                   .elem("ParameterGroupStatus", "in-sync");
                if (c.getPreferredAvailabilityZone() != null) {
                    xml.elem("CustomerAvailabilityZone", c.getPreferredAvailabilityZone());
                }
                xml.end("CacheNode");
            }
            xml.end("CacheNodes");
        }
        return xml.end("CacheCluster").build();
    }

    private static void appendSecurityGroups(XmlBuilder xml, List<String> securityGroupIds) {
        if (!securityGroupIds.isEmpty()) {
            xml.start("SecurityGroups");
            for (String securityGroupId : securityGroupIds) {
                xml.start("member")
                   .elem("SecurityGroupId", securityGroupId)
                   .elem("Status", "active")
                   .end("member");
            }
            xml.end("SecurityGroups");
        }
    }

    /**
     * TransitEncryptionEnabled is not AuthTokenEnabled. An auth token forces encryption in transit,
     * so a PASSWORD group is always encrypted — but the reverse does not hold: a group created with
     * {@code TransitEncryptionEnabled=true} and no token is encrypted in transit too, and this
     * handler records exactly that request as {@link AuthMode#IAM}. Reporting the auth-token flag
     * for both answers false for such a group, which is permanent drift for Terraform's
     * aws_elasticache_replication_group: it reads transit_encryption_enabled back on every plan.
     */
    private static boolean transitEncryptionEnabled(ReplicationGroup g) {
        return g.isEncryptedInTransit();
    }

    // a cache uses either AUTH or user groups (RBAC), so attaching a user group turns the token off
    private static boolean authTokenEnabled(ReplicationGroup g) {
        return (g.getAuthMode() == AuthMode.PASSWORD || g.getAuthToken() != null) && g.getUserGroupIds().isEmpty();
    }

    /** The group and each of its member clusters say that a ROTATE waits for its SET. */
    private static void appendPendingAuthToken(XmlBuilder xml, ReplicationGroup g) {
        if (authTokenEnabled(g) && g.rotatesAuthToken()) {
            xml.start("PendingModifiedValues").elem("AuthTokenStatus", "ROTATING").end("PendingModifiedValues");
        }
    }

    private static String logDeliveryConfigurationsXml(List<LogDeliveryConfiguration> configurations) {
        XmlBuilder xml = new XmlBuilder().start("LogDeliveryConfigurations");
        for (LogDeliveryConfiguration c : configurations) {
            xml.start("LogDeliveryConfiguration")
                    .elem("LogType", c.logType())
                    .elem("DestinationType", c.destinationType())
                    .start("DestinationDetails");
            if (c.logGroup() != null) {
                xml.start("CloudWatchLogsDetails").elem("LogGroup", c.logGroup()).end("CloudWatchLogsDetails");
            }
            if (c.deliveryStream() != null) {
                xml.start("KinesisFirehoseDetails").elem("DeliveryStream", c.deliveryStream())
                        .end("KinesisFirehoseDetails");
            }
            xml.end("DestinationDetails")
                    .elem("LogFormat", c.logFormat())
                    .elem("Status", c.status())
                    .elem("Message", c.message())
                    .end("LogDeliveryConfiguration");
        }
        return xml.end("LogDeliveryConfigurations").build();
    }

    private String replicationGroupXml(ReplicationGroup g) {
        Endpoint ep = g.getConfigurationEndpoint();
        boolean authTokenEnabled = authTokenEnabled(g);
        List<ElastiCacheService.MemberCacheCluster> members = service.memberCacheClusters(g);
        XmlBuilder xml = new XmlBuilder()
                .start("ReplicationGroup")
                  .elem("ReplicationGroupId", g.getReplicationGroupId())
                  .elem("Description", g.getDescription())
                  .elem("Status", g.getStatus().wireName())
                  .elem("AuthTokenEnabled", authTokenEnabled)
                  .elem("TransitEncryptionEnabled", transitEncryptionEnabled(g))
                  .elem("AtRestEncryptionEnabled", g.isAtRestEncryptionEnabled())
                  .elem("ClusterEnabled", g.isClusterEnabled())
                  .elem("ClusterMode", g.isClusterEnabled() ? "enabled" : "disabled")
                  .elem("MultiAZ", g.isMultiAzEnabled() ? "enabled" : "disabled")
                  .elem("AutomaticFailover", g.isAutomaticFailoverEnabled() ? "enabled" : "disabled")
                  .elem("SnapshotRetentionLimit", (long) g.getSnapshotRetentionLimit());
        appendPendingAuthToken(xml, g);
        if (g.getTransitEncryptionMode() != null) {
            xml.elem("TransitEncryptionMode", g.getTransitEncryptionMode());
        }
        xml.elem("SnapshotWindow", g.getSnapshotWindow() != null
                ? g.getSnapshotWindow() : ReplicationGroupSettings.DEFAULT_SNAPSHOT_WINDOW);
        if (g.getKmsKeyId() != null) {
            xml.elem("KmsKeyId", g.getKmsKeyId());
        }
        if (g.getEngine() != null) {
            xml.elem("Engine", g.getEngine());
        }
        if (g.getCacheNodeType() != null) {
            xml.elem("CacheNodeType", g.getCacheNodeType());
        }
        if (g.getArn() != null) {
            xml.elem("ARN", g.getArn());
        }
        if (!g.getLogDeliveryConfigurations().isEmpty()) {
            xml.raw(logDeliveryConfigurationsXml(g.getLogDeliveryConfigurations()));
        }
        if (!g.getUserGroupIds().isEmpty()) {
            xml.raw(memberListXml("UserGroupIds", g.getUserGroupIds()));
        }
        xml.start("MemberClusters");
        for (ElastiCacheService.MemberCacheCluster member : members) {
            xml.elem("ClusterId", member.cacheClusterId());
        }
        xml.end("MemberClusters");
        xml.start("NodeGroups");
        if (g.isClusterEnabled() && !g.getClusterNodes().isEmpty()) {
            appendClusterModeNodeGroups(xml, g);
        } else {
            appendSingleNodeGroup(xml, g, members, ep);
        }
        xml.end("NodeGroups");
        if (g.isClusterEnabled() && ep != null) {
            xml.start("ConfigurationEndpoint")
               .elem("Address", ep.address())
               .elem("Port", (long) ep.port())
               .end("ConfigurationEndpoint");
        }
        return xml.end("ReplicationGroup").build();
    }

    private static void appendClusterModeNodeGroups(XmlBuilder xml, ReplicationGroup g) {
        Map<String, List<ClusterNode>> byNodeGroup = new LinkedHashMap<>();
        for (ClusterNode node : g.getClusterNodes()) {
            byNodeGroup.computeIfAbsent(node.getNodeGroupId(), key -> new ArrayList<>()).add(node);
        }
        byNodeGroup.forEach((nodeGroupId, nodes) -> {
            xml.start("NodeGroup")
                    .elem("NodeGroupId", nodeGroupId)
                    .elem("Status", "available")
                    .elem("Slots", nodes.getFirst().getSlots())
                    .start("NodeGroupMembers");
            for (ClusterNode node : nodes) {
                xml.start("NodeGroupMember")
                        .elem("CacheClusterId", node.getMemberClusterId())
                        .elem("CacheNodeId", "0001")
                        .end("NodeGroupMember");
            }
            xml.end("NodeGroupMembers").end("NodeGroup");
        });
    }

    private static void appendSingleNodeGroup(XmlBuilder xml, ReplicationGroup g,
                                              List<ElastiCacheService.MemberCacheCluster> members,
                                              Endpoint ep) {
        xml.start("NodeGroup")
                .elem("NodeGroupId", "0001")
                .elem("Status", "available");
        if (ep != null) {
            xml.start("PrimaryEndpoint")
                    .elem("Address", ep.address())
                    .elem("Port", (long) ep.port())
                    .end("PrimaryEndpoint")
                    .start("ReaderEndpoint")
                    .elem("Address", ep.address())
                    .elem("Port", (long) ep.port())
                    .end("ReaderEndpoint");
        }
        xml.start("NodeGroupMembers");
        for (ElastiCacheService.MemberCacheCluster member : members) {
            xml.start("NodeGroupMember")
                    .elem("CacheClusterId", member.cacheClusterId())
                    .elem("CacheNodeId", "0001")
                    .elem("CurrentRole", member.primary() ? "primary" : "replica");
            if (ep != null) {
                xml.start("ReadEndpoint")
                        .elem("Address", ep.address())
                        .elem("Port", (long) member.port())
                        .end("ReadEndpoint");
            }
            xml.end("NodeGroupMember");
        }
        xml.end("NodeGroupMembers").end("NodeGroup");
    }

    private String userXml(ElastiCacheUser u) {
        String authType = switch (u.getAuthMode()) {
            case IAM -> "iam";
            case PASSWORD -> "password";
            case NO_AUTH -> "no-password-required";
        };
        int pwCount = (u.getPasswords() != null) ? u.getPasswords().size() : 0;
        return new XmlBuilder()
                .elem("UserId", u.getUserId())
                .elem("UserName", u.getUserName())
                .elem("Status", u.getStatus())
                .elem("AccessString", u.getAccessString())
                .start("Authentication")
                  .elem("Type", authType)
                  .elem("PasswordCount", (long) pwCount)
                .end("Authentication")
                .elem("Engine", u.getEngine())
                // MinimumEngineVersion: the only value AWS documents; no valkey-specific one is published.
                .elem("MinimumEngineVersion", "6.0")
                .raw(memberListXml("UserGroupIds", service.userGroupIdsContaining(u.getUserId())))
                .elem("ARN", service.userArn(regionResolver.getAccountId(), u))
                .build();
    }

    private static UserAuthentication resolveUserAuthentication(MultivaluedMap<String, String> params) {
        List<String> passwords = extractMemberList(params, "AuthenticationMode.Passwords.member.");
        if (passwords.isEmpty()) {
            passwords = extractMemberList(params, "Passwords.member.");
        }
        return UserAuthentication.resolve(params.getFirst("AuthenticationMode.Type"), passwords,
                Boolean.parseBoolean(params.getFirst("NoPasswordRequired")));
    }

    private static String memberListXml(String name, Collection<String> values) {
        XmlBuilder xml = new XmlBuilder().start(name);
        for (String value : values) {
            xml.elem("member", value);
        }
        return xml.end(name).build();
    }

    private static List<String> extractMemberList(MultivaluedMap<String, String> params, String prefix) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = params.getFirst(prefix + i);
            if (value == null) {
                break;
            }
            values.add(value);
        }
        return values;
    }

    private static String extractUriHost(String token) {
        try {
            return URI.create("http://" + token).getHost();
        } catch (Exception e) {
            return "";
        }
    }

    private static String extractQueryParam(String token, String name) {
        try {
            String rawQuery = URI.create("http://" + token).getRawQuery();
            if (rawQuery == null) {
                return "";
            }
            for (String pair : rawQuery.split("&")) {
                int eq = pair.indexOf('=');
                if (eq >= 0 && name.equals(pair.substring(0, eq))) {
                    return URLDecoder.decode(pair.substring(eq + 1),
                            StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) {}
        return "";
    }
}

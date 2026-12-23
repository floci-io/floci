package io.floci.aws.services.dms;

import io.floci.aws.core.common.AvailabilityZones;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dms.migration.DmsMigrationRun.TableName;
import io.floci.aws.services.dms.migration.DmsMigrationWorker;
import io.floci.aws.services.dms.migration.TableMappings;
import io.floci.aws.services.dms.migration.TaskSettings;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.dms.model.ReplicationSubnetGroup;
import io.floci.aws.services.dms.model.ResourceTag;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

@ApplicationScoped
public class DmsService implements Resettable {

    private static final Logger LOG = Logger.getLogger(DmsService.class);

    private static final Pattern SUBNET_GROUP_IDENTIFIER = Pattern.compile("[A-Za-z0-9._-]+");
    private static final String SUBNET_GROUP_ID_FILTER = "replication-subnet-group-id";
    private static final int MINIMUM_AVAILABILITY_ZONES = 2;
    private static final String SUBNET_GROUP_ARN_RESOURCE_TYPE = "subgrp";
    private static final int DEFAULT_MAX_RECORDS = 100;
    private static final int MINIMUM_MAX_RECORDS = 20;
    private static final int MAXIMUM_MAX_RECORDS = 100;
    private static final Set<String> RESERVED_TAG_PREFIXES = Set.of("aws:", "dms:");

    /** Endpoint, replication instance and task identifiers share one shape in the DMS API reference. */
    private static final Pattern RESOURCE_IDENTIFIER = Pattern.compile("[A-Za-z][0-9A-Za-z-]*");
    private static final int RESOURCE_IDENTIFIER_ARN_MAX = 31;
    private static final String RESOURCE_ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final String TASK_STARTING = "starting";
    private static final String TASK_RUNNING = "running";
    private static final String TASK_STOPPING = "stopping";
    /** The states in which a task cannot be started, modified or deleted. */
    private static final Set<String> ACTIVE_TASK_STATES = Set.of(TASK_STARTING, TASK_RUNNING, TASK_STOPPING);
    private static final String STOP_REASON_NORMAL = "Stop Reason NORMAL";
    private static final String STOP_REASON_FULL_LOAD_FINISHED = "Stop Reason FULL_LOAD_ONLY_FINISHED";
    private static final String STOP_REASON_FATAL_ERROR = "Stop Reason FATAL_ERROR";
    private static final String STOP_REASON_AT_SERVER_TIME = "Stop Reason STOPPED_AT_SERVER_TIME";
    private static final String STOP_REASON_AT_COMMIT_TIME = "Stop Reason STOPPED_AT_COMMIT_TIME";
    /** DescribeTableStatistics pages up to 500 rather than the 100 of the other describes. */
    private static final int TABLE_STATISTICS_MAX_RECORDS = 500;
    private static final Map<String, String> TABLE_STATISTICS_FILTERS = Map.of(
            "schema-name", "SchemaName", "table-name", "TableName", "table-state", "TableState");

    /** Members of {@code Endpoint} that are strings on both CreateEndpoint and ModifyEndpoint. */
    private static final List<String> ENDPOINT_STRING_MEMBERS = List.of("EngineName", "Username",
            "ServerName", "DatabaseName", "ExtraConnectionAttributes", "CertificateArn",
            "ServiceAccessRoleArn", "ExternalTableDefinition");
    /** The engine-specific settings structures CreateEndpoint and ModifyEndpoint accept. */
    private static final List<String> ENDPOINT_SETTINGS = List.of("DynamoDbSettings", "S3Settings",
            "DmsTransferSettings", "MongoDbSettings", "KinesisSettings", "KafkaSettings",
            "ElasticsearchSettings", "NeptuneSettings", "RedshiftSettings", "PostgreSQLSettings",
            "MySQLSettings", "OracleSettings", "SybaseSettings", "MicrosoftSQLServerSettings",
            "IBMDb2Settings", "DocDbSettings", "RedisSettings", "GcpMySQLSettings", "TimestreamSettings");
    /**
     * Every member the DMS model types as {@code SecretString}. DMS accepts them but never returns
     * them, so they are dropped before a settings structure is stored.
     */
    private static final List<String> SECRET_MEMBERS = List.of("AsmPassword", "AuthPassword",
            "CertificatePem", "Password", "S3ObjectUrl", "SaslPassword", "SecurityDbEncryption",
            "SelectionRules", "SslClientKeyPassword");
    private static final Set<String> SSL_MODES = Set.of("none", "require", "verify-ca", "verify-full");
    private static final Set<String> MIGRATION_TYPES = Set.of("full-load", "cdc", "full-load-and-cdc");
    /** The DCU counts the DMS API documents as valid for ComputeConfig's Min and MaxCapacityUnits. */
    private static final List<Integer> CAPACITY_UNITS = List.of(1, 2, 4, 8, 16, 32, 64, 128, 192, 256, 384);
    private static final Set<String> RELOAD_OPTIONS = Set.of("data-reload", "validate-only");
    private static final Set<String> START_TYPES =
            Set.of("start-replication", "resume-processing", "reload-target");

    /** One of the three ARN-addressed resource families and the names DMS uses for it. */
    private record Kind(String label, AccountAwareStorageBackend<DmsResource> store, String arnType,
                        String idMember, String arnMember, int maxIdLength, boolean lowercaseId,
                        Map<String, List<String>> filters) {
    }

    /** A stored resource together with the storage key it lives under. */
    private record Found(Kind kind, String key, DmsResource resource) {
    }

    private final AccountAwareStorageBackend<ReplicationSubnetGroup> subnetGroups;
    private final Kind endpoints;
    private final Kind instances;
    private final Kind tasks;
    private final Kind configs;
    private final Kind certificates;
    /** Per task, under the task's storage key: {@code {"TableStatistics": [...]}}. */
    private final AccountAwareStorageBackend<DmsResource> tableStatistics;
    private final Ec2Service ec2Service;
    private final RegionResolver regionResolver;
    private final DmsTaskRunner taskRunner;
    private final TaskJournal journal = new TaskJournal();

    @Inject
    public DmsService(StorageFactory storageFactory, Ec2Service ec2Service, RegionResolver regionResolver,
                      DmsTaskRunner taskRunner) {
        this.subnetGroups = storageFactory.create("dms", "dms-replication-subnet-groups.json",
                new TypeReference<Map<String, ReplicationSubnetGroup>>() {});
        TypeReference<Map<String, DmsResource>> type = new TypeReference<>() {};
        this.endpoints = new Kind("Endpoint", storageFactory.create("dms", "dms-endpoints.json", type),
                "endpoint", "EndpointIdentifier", "EndpointArn", 255, false,
                Map.of("endpoint-arn", List.of("EndpointArn"),
                        "endpoint-type", List.of("EndpointType"),
                        "endpoint-id", List.of("EndpointIdentifier"),
                        "engine-name", List.of("EngineName")));
        this.instances = new Kind("Replication instance",
                storageFactory.create("dms", "dms-replication-instances.json", type),
                "rep", "ReplicationInstanceIdentifier", "ReplicationInstanceArn", 63, true,
                Map.of("replication-instance-arn", List.of("ReplicationInstanceArn"),
                        "replication-instance-id", List.of("ReplicationInstanceIdentifier"),
                        "replication-instance-class", List.of("ReplicationInstanceClass"),
                        "engine-version", List.of("EngineVersion")));
        this.tasks = new Kind("Replication task",
                storageFactory.create("dms", "dms-replication-tasks.json", type),
                "task", "ReplicationTaskIdentifier", "ReplicationTaskArn", 255, false,
                Map.of("replication-task-arn", List.of("ReplicationTaskArn"),
                        "replication-task-id", List.of("ReplicationTaskIdentifier"),
                        "migration-type", List.of("MigrationType"),
                        "endpoint-arn", List.of("SourceEndpointArn", "TargetEndpointArn"),
                        "replication-instance-arn", List.of("ReplicationInstanceArn")));
        this.configs = new Kind("Replication config",
                storageFactory.create("dms", "dms-replication-configs.json", type),
                "replication-config", "ReplicationConfigIdentifier", "ReplicationConfigArn", Integer.MAX_VALUE, false,
                Map.of("replication-config-arn", List.of("ReplicationConfigArn"),
                        "replication-config-id", List.of("ReplicationConfigIdentifier")));
        this.certificates = new Kind("Certificate",
                storageFactory.create("dms", "dms-certificates.json", type),
                "cert", "CertificateIdentifier", "CertificateArn", 255, false,
                Map.of("certificate-arn", List.of("CertificateArn"),
                        "certificate-id", List.of("CertificateIdentifier")));
        this.tableStatistics = storageFactory.create("dms", "dms-table-statistics.json", type);
        this.ec2Service = ec2Service;
        this.regionResolver = regionResolver;
        this.taskRunner = taskRunner;
    }

    // ---------------------------------------------------------------- endpoints

    public synchronized DmsResource createEndpoint(JsonNode request, String region) {
        String identifier = requireResourceIdentifier(endpoints, request);
        String endpointType = requireEndpointType(request);
        if (text(request, "EngineName") == null || text(request, "EngineName").isBlank()) {
            throw invalidParameter("The parameter EngineName must be provided and must not be blank.");
        }
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        attributes.put("EndpointType", endpointType);
        attributes.put("Status", "active");
        attributes.put("SslMode", "none");
        putText(attributes, request, "KmsKeyId");
        applyEndpointMembers(attributes, request, false);
        String password = text(request, "Password");
        DmsResource created = create(endpoints, region, identifier, attributes, request);
        if (password != null) {
            created.setPassword(password);
            endpoints.store().put(storageKey(region, parseArn(arnOf(endpoints, created), region)[1]), created);
        }
        return created;
    }

    public PaginatedResult<DmsResource> describeEndpoints(JsonNode request, String region) {
        return describe(endpoints, request, region);
    }

    /**
     * Settings structures merge member by member into what is stored, as DMS documents for
     * {@code ExactSettings} false (the default); with {@code ExactSettings} true a structure in the
     * request replaces the stored one.
     */
    public synchronized DmsResource modifyEndpoint(JsonNode request, String region) {
        Found found = requireByArn(endpoints, request, endpoints.arnMember(), region);
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        String password = text(request, "Password");
        rename(endpoints, region, found, attributes, request);
        if (text(request, "EndpointType") != null) {
            attributes.put("EndpointType", requireEndpointType(request));
        }
        applyEndpointMembers(attributes, request, bool(request, "ExactSettings", false));
        if (password != null) {
            found.resource().setPassword(password);
        }
        return save(found, attributes);
    }

    public synchronized DmsResource deleteEndpoint(JsonNode request, String region) {
        Found found = requireByArn(endpoints, request, endpoints.arnMember(), region);
        String arn = arnOf(endpoints, found.resource());
        boolean inUse = Stream.concat(regionScan(tasks, region).stream(),
                        regionScan(configs, region).stream())
                .anyMatch(task -> arn.equals(member(task, "SourceEndpointArn"))
                        || arn.equals(member(task, "TargetEndpointArn")));
        if (inUse) {
            throw invalidState("Endpoint " + arn
                    + " is in use by a replication task or replication config and cannot be deleted.");
        }
        DmsResource removed = remove(found);
        removed.getAttributes().put("Status", "deleting");
        return removed;
    }

    // ---------------------------------------------------------------- replication instances

    /**
     * The instance is {@code available} as soon as it is created: there is no host to provision, and
     * the Terraform waiter accepts {@code available} on its first poll.
     */
    public synchronized DmsResource createReplicationInstance(JsonNode request, String region) {
        String identifier = requireResourceIdentifier(instances, request);
        if (text(request, "ReplicationInstanceClass") == null) {
            throw invalidParameter("The parameter ReplicationInstanceClass must be provided.");
        }
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        attributes.put("ReplicationInstanceStatus", "available");
        attributes.put("AllocatedStorage", 50);
        attributes.put("InstanceCreateTime", now());
        attributes.putArray("VpcSecurityGroups");
        attributes.put("AvailabilityZone", AvailabilityZones.first(region));
        attributes.put("PreferredMaintenanceWindow", "sun:06:00-sun:06:30");
        attributes.put("MultiAZ", false);
        attributes.put("EngineVersion", "3.5.4");
        attributes.put("AutoMinorVersionUpgrade", true);
        attributes.put("PubliclyAccessible", bool(request, "PubliclyAccessible", true));
        attributes.put("NetworkType", "IPV4");
        attributes.putArray("ReplicationInstancePrivateIpAddresses");
        attributes.putArray("ReplicationInstancePublicIpAddresses");
        putText(attributes, request, "AvailabilityZone");
        putText(attributes, request, "KmsKeyId");
        putText(attributes, request, "DnsNameServers");

        applyInstanceMembers(attributes, request);
        // Resolved only once every other check has passed: resolving "default" reads the region's
        // subnets, which seeds its default VPC, and a rejected request must not leave that behind.
        return create(instances, region, identifier, attributes, request,
                () -> attributes.putObject("ReplicationSubnetGroup")
                        .put("ReplicationSubnetGroupIdentifier", resolveInstanceSubnetGroup(request, region)));
    }

    private String resolveInstanceSubnetGroup(JsonNode request, String region) {
        String subnetGroup = text(request, "ReplicationSubnetGroupIdentifier");
        if (subnetGroup == null) {
            // DMS falls back to the account's "default" group, which is why that name is reserved.
            return "default";
        }
        subnetGroup = subnetGroup.toLowerCase(Locale.ROOT);
        // Naming "default" explicitly is how it comes into existence: AWS creates it from the
        // default-VPC subnets on first use, so it is not stored and is not yet listed here.
        boolean exists = "default".equals(subnetGroup)
                ? defaultSubnetGroup(region, subnetGroup).isPresent()
                : subnetGroups.get(storageKey(region, subnetGroup)).isPresent();
        if (!exists) {
            throw notFound(subnetGroup);
        }
        return subnetGroup;
    }

    public PaginatedResult<DmsResource> describeReplicationInstances(JsonNode request, String region) {
        return describe(instances, request, region);
    }

    /**
     * Applied at once whatever {@code ApplyImmediately} says: Floci has no maintenance window to
     * defer to, and a change parked in {@code PendingModifiedValues} would read back as drift.
     */
    public synchronized DmsResource modifyReplicationInstance(JsonNode request, String region) {
        Found found = requireByArn(instances, request, instances.arnMember(), region);
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        rename(instances, region, found, attributes, request);
        applyInstanceMembers(attributes, request);
        return save(found, attributes);
    }

    public synchronized DmsResource deleteReplicationInstance(JsonNode request, String region) {
        Found found = requireByArn(instances, request, instances.arnMember(), region);
        String arn = arnOf(instances, found.resource());
        if (regionScan(tasks, region).stream().anyMatch(task -> arn.equals(member(task, "ReplicationInstanceArn")))) {
            throw invalidState("Replication instance " + arn + " has replication tasks and cannot be deleted.");
        }
        DmsResource removed = remove(found);
        removed.getAttributes().put("ReplicationInstanceStatus", "deleting");
        return removed;
    }

    /**
     * "default" cannot be created, so it is never stored: it resolves to the region's default-VPC
     * subnets at read time, which is the group an instance created without one lands in. AWS only
     * creates that group the first time an instance needs it, so it exists here only while a
     * replication instance in the region uses it. That check comes first, so a region with no such
     * instance never reaches EC2 and never seeds its default VPC.
     */
    public Optional<ReplicationSubnetGroup> findReplicationSubnetGroup(String region, String identifier) {
        if (!"default".equals(identifier)) {
            return subnetGroups.get(storageKey(region, identifier));
        }
        if (!subnetGroupInUse(region, identifier)) {
            return Optional.empty();
        }
        return defaultSubnetGroup(region, identifier);
    }

    private Optional<ReplicationSubnetGroup> defaultSubnetGroup(String region, String identifier) {
        List<String> defaultSubnets = ec2Service.describeSubnets(region, List.of(), Map.of()).stream()
                .filter(Subnet::isDefaultForAz)
                .map(Subnet::getSubnetId)
                .toList();
        if (defaultSubnets.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(buildSubnetGroup(identifier, "default", defaultSubnets, region));
        } catch (AwsException ignored) {
            // Safe to swallow: buildSubnetGroup only rejects the default subnets when they cannot
            // form a valid group (a default VPC trimmed below two AZs, or a subnet with no AZ).
            // There is then no usable default group, so this answers exactly as when the region
            // has no default subnets and the caller falls back to the bare identifier.
            return Optional.empty();
        }
    }

    // ---------------------------------------------------------------- replication tasks

    /** A new task is {@code ready}, the state the Terraform create waiter targets. */
    public synchronized DmsResource createReplicationTask(JsonNode request, String region) {
        String identifier = requireResourceIdentifier(tasks, request);
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        attributes.put("SourceEndpointArn", requireEndpointOfType(request, "SourceEndpointArn", "SOURCE", region));
        attributes.put("TargetEndpointArn", requireEndpointOfType(request, "TargetEndpointArn", "TARGET", region));
        attributes.put("ReplicationInstanceArn",
                arnOf(instances, requireByArn(instances, request, "ReplicationInstanceArn", region).resource()));
        if (text(request, "MigrationType") == null) {
            throw invalidParameter("The parameter MigrationType must be provided.");
        }
        if (text(request, "TableMappings") == null) {
            throw invalidParameter("The parameter TableMappings must be provided.");
        }
        attributes.put("Status", "ready");
        attributes.put("ReplicationTaskCreationDate", now());
        applyTaskMembers(attributes, request);
        return create(tasks, region, identifier, attributes, request);
    }

    public PaginatedResult<DmsResource> describeReplicationTasks(JsonNode request, String region) {
        return describe(tasks, request, region);
    }

    public synchronized DmsResource modifyReplicationTask(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        requireNotRunning(found, member(found.resource(), "Status"), "modified");
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        rename(tasks, region, found, attributes, request);
        applyTaskMembers(attributes, request);
        return save(found, attributes);
    }

    public synchronized DmsResource deleteReplicationTask(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        requireNotRunning(found, member(found.resource(), "Status"), "deleted");
        Optional<DmsMigrationWorker> worker = workerFor(found.resource().getAttributes(), region);
        DmsTaskRunner.Submission capture = worker.isPresent() && worker.get().replicatesChanges()
                && !"full-load".equals(member(found.resource(), "MigrationType"))
                ? submission(found.key(), region, found.resource(), List.of(), Set.of(), false, false, null, null)
                : null;
        DmsResource removed = remove(found);
        deleteTableStatistics(found.key());
        if (capture != null) {
            taskRunner.releaseChanges(capture, worker.get());
        }
        removed.getAttributes().put("Status", "deleting");
        return removed;
    }

    /**
     * A task whose endpoints a {@link io.floci.aws.services.dms.migration.DmsMigrationWorker} supports is
     * {@code starting} and runs in the background, which moves it to {@code running} and, for a full-load task, to
     * {@code stopped} once every table is loaded. Any other task goes straight to {@code running} and stays there
     * until stopped, as no data moves.
     *
     * <p>{@code start-replication} and {@code reload-target} start afresh; {@code resume-processing} keeps the
     * tables an earlier run completed, and starts afresh a task that never ran.
     */
    public synchronized DmsResource startReplicationTask(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        String startType = requireStartSelection(request, "StartReplicationTaskType");
        requireNotRunning(found, member(found.resource(), "Status"), "started");
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        attributes.put("ReplicationTaskStartDate", now());
        attributes.remove(List.of("StopReason", "LastFailureMessage"));
        putText(attributes, request, "CdcStartPosition");
        putText(attributes, request, "CdcStopPosition");
        Double cdcStartTime = request.hasNonNull("CdcStartTime") && request.get("CdcStartTime").isNumber()
                ? request.get("CdcStartTime").asDouble() : null;

        Optional<DmsMigrationWorker> worker = workerFor(attributes, region);
        if (worker.isEmpty()) {
            attributes.put("Status", TASK_RUNNING);
            return save(found, attributes);
        }
        List<ObjectNode> previousTables = storedTables(found.key());
        boolean fresh = !"resume-processing".equals(startType) || !attributes.has("ReplicationTaskStats");
        if (!fresh) {
            previousTables = resumableTables(found, attributes, previousTables);
        }
        ObjectNode stats = fresh ? attributes.putObject("ReplicationTaskStats")
                : (ObjectNode) attributes.get("ReplicationTaskStats");
        double now = now();
        if (fresh) {
            stats.put("FreshStartDate", now);
            attributes.remove("RecoveryCheckpoint");
            previousTables = List.of();
            deleteTableStatistics(found.key());
        }
        saveCheckpoint(found.key(), attributes);
        stats.put("StartDate", now);
        stats.remove(List.of("StopDate", "FullLoadFinishDate"));
        countTables(stats, previousTables);
        attributes.put("Status", TASK_STARTING);
        DmsResource saved = save(found, attributes);
        taskRunner.submit(submission(found.key(), region, saved, previousTables, Set.of(), !fresh, false,
                        member(saved, "CdcStartPosition"), cdcStartTime), worker.get(), journal);
        return saved;
    }

    /**
     * A task with a run in progress is {@code stopping} until its run ends; any other running task is
     * {@code stopped} at once. Either way it ends with {@code Stop Reason NORMAL}.
     */
    public synchronized DmsResource stopReplicationTask(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        if (!TASK_RUNNING.equals(member(found.resource(), "Status"))) {
            throw invalidState("Replication task " + arnOf(tasks, found.resource())
                    + " is currently not running.");
        }
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        if (taskRunner.requestStop(arnOf(tasks, found.resource()))) {
            attributes.put("Status", TASK_STOPPING);
        } else {
            markStopped(attributes, STOP_REASON_NORMAL);
        }
        return save(found, attributes);
    }

    // ---------------------------------------------------------------- replication configs (DMS Serverless)

    /**
     * The config is stored in its {@code ReplicationConfig} wire shape plus a {@code Replication}
     * member holding the state of the replication DMS pairs with it, which the handler strips from
     * the config view and renders as the {@code Replication} DescribeReplications returns. A new
     * replication is {@code created}, which the Terraform provider's stop step treats as nothing to
     * stop and its start step starts with {@code resume-processing}.
     */
    public synchronized DmsResource createReplicationConfig(JsonNode request, String region) {
        String identifier = requireResourceIdentifier(configs, request);
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        attributes.put("SourceEndpointArn", requireEndpointOfType(request, "SourceEndpointArn", "SOURCE", region));
        attributes.put("TargetEndpointArn", requireEndpointOfType(request, "TargetEndpointArn", "TARGET", region));
        for (String required : List.of("ReplicationType", "TableMappings")) {
            if (text(request, required) == null) {
                throw invalidParameter("The parameter " + required + " must be provided.");
            }
        }
        JsonNode compute = request == null ? null : request.get("ComputeConfig");
        if (compute == null || compute.isNull()) {
            throw invalidParameter("The parameter ComputeConfig must be provided.");
        }
        double now = now();
        attributes.put("ReplicationConfigCreateTime", now);
        attributes.put("ReplicationConfigUpdateTime", now);
        applyConfigMembers(attributes, request, region);
        attributes.putObject("Replication").put("Status", "created").put("ReplicationCreateTime", now);
        return create(configs, region, identifier, attributes, request);
    }

    public PaginatedResult<DmsResource> describeReplicationConfigs(JsonNode request, String region) {
        return describe(configs, request, region);
    }

    /** One replication per config, so this is the config describe rendered as replications. */
    public PaginatedResult<DmsResource> describeReplications(JsonNode request, String region) {
        return describe(configs, request, region);
    }

    public synchronized DmsResource modifyReplicationConfig(JsonNode request, String region) {
        Found found = requireByArn(configs, request, configs.arnMember(), region);
        requireNotRunning(found, replicationStatus(found), "modified");
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        rename(configs, region, found, attributes, request);
        if (text(request, "SourceEndpointArn") != null) {
            attributes.put("SourceEndpointArn", requireEndpointOfType(request, "SourceEndpointArn", "SOURCE", region));
        }
        if (text(request, "TargetEndpointArn") != null) {
            attributes.put("TargetEndpointArn", requireEndpointOfType(request, "TargetEndpointArn", "TARGET", region));
        }
        applyConfigMembers(attributes, request, region);
        attributes.put("ReplicationConfigUpdateTime", now());
        return save(found, attributes);
    }

    public synchronized DmsResource deleteReplicationConfig(JsonNode request, String region) {
        Found found = requireByArn(configs, request, configs.arnMember(), region);
        requireNotRunning(found, replicationStatus(found), "deleted");
        return remove(found);
    }

    /** Straight to {@code running}, as tasks do: there is no capacity to provision. */
    public synchronized DmsResource startReplication(JsonNode request, String region) {
        Found found = requireByArn(configs, request, configs.arnMember(), region);
        String startType = requireStartSelection(request, "StartReplicationType");
        requireNotRunning(found, replicationStatus(found), "started");
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        ObjectNode replication = (ObjectNode) attributes.get("Replication");
        replication.put("Status", TASK_RUNNING);
        replication.put("StartReplicationType", startType);
        for (String name : List.of("CdcStartPosition", "CdcStopPosition")) {
            replication.remove(name);
            putText(replication, request, name);
        }
        replication.remove("CdcStartTime");
        if (request.hasNonNull("CdcStartTime")) {
            if (!request.get("CdcStartTime").isNumber()) {
                throw serialization("CdcStartTime must be a timestamp.");
            }
            replication.set("CdcStartTime", request.get("CdcStartTime"));
        }
        replication.put("ReplicationUpdateTime", now());
        replication.remove("StopReason");
        return save(found, attributes);
    }

    public synchronized DmsResource stopReplication(JsonNode request, String region) {
        Found found = requireByArn(configs, request, configs.arnMember(), region);
        if (!TASK_RUNNING.equals(replicationStatus(found))) {
            throw invalidState("Replication " + arnOf(configs, found.resource()) + " is currently not running.");
        }
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        ObjectNode replication = (ObjectNode) attributes.get("Replication");
        double now = now();
        replication.put("Status", "stopped");
        replication.put("StopReason", STOP_REASON_NORMAL);
        replication.put("ReplicationUpdateTime", now);
        replication.put("ReplicationLastStopTime", now);
        return save(found, attributes);
    }

    /** The start type named by {@code typeMember}, once it is allowed and the CDC start selectors do not clash. */
    private static String requireStartSelection(JsonNode request, String typeMember) {
        String startType = text(request, typeMember);
        if (startType == null || !START_TYPES.contains(startType)) {
            throw invalidParameter(typeMember + " must be one of " + START_TYPES + ".");
        }
        if (text(request, "CdcStartPosition") != null && request.hasNonNull("CdcStartTime")) {
            throw invalidParameter("CdcStartPosition and CdcStartTime cannot both be specified.");
        }
        return startType;
    }

    /** The modelled types of {@code ComputeConfig}'s members, so a wrong one is never stored and echoed back. */
    private static void requireComputeMemberTypes(JsonNode compute) {
        Integer min = integer(compute, "MinCapacityUnits");
        Integer max = integer(compute, "MaxCapacityUnits");
        for (Integer units : Arrays.asList(min, max)) {
            if (units != null && !CAPACITY_UNITS.contains(units)) {
                throw invalidParameter("ComputeConfig capacity units must be one of " + CAPACITY_UNITS + ".");
            }
        }
        if (min != null && max != null && min > max) {
            throw invalidParameter("ComputeConfig.MinCapacityUnits cannot exceed MaxCapacityUnits.");
        }
        for (String name : List.of("AvailabilityZone", "DnsNameServers", "KmsKeyId", "PreferredMaintenanceWindow")) {
            text(compute, name);
        }
        JsonNode multiAz = compute.get("MultiAZ");
        if (multiAz != null && !multiAz.isNull() && !multiAz.isBoolean()) {
            throw serialization("ComputeConfig.MultiAZ must be a boolean.");
        }
        if (multiAz != null && multiAz.asBoolean() && text(compute, "AvailabilityZone") != null) {
            throw invalidParameter("ComputeConfig.AvailabilityZone cannot be set when MultiAZ is true.");
        }
        JsonNode groups = compute.get("VpcSecurityGroupIds");
        if (groups != null && !groups.isNull()) {
            stringList(groups, "ComputeConfig.VpcSecurityGroupIds");
        }
    }

    private static String replicationStatus(Found found) {
        return found.resource().getAttributes().path("Replication").path("Status").asText(null);
    }

    private void applyConfigMembers(ObjectNode attributes, JsonNode request, String region) {
        String replicationType = text(request, "ReplicationType");
        if (replicationType != null) {
            if (!MIGRATION_TYPES.contains(replicationType)) {
                throw invalidParameter("ReplicationType must be one of " + MIGRATION_TYPES + ".");
            }
            attributes.put("ReplicationType", replicationType);
        }
        for (String name : List.of("TableMappings", "ReplicationSettings", "SupplementalSettings")) {
            String value = text(request, name);
            if (value != null) {
                requireJsonObject(name, value);
                attributes.put(name, value);
            }
        }
        JsonNode compute = request == null ? null : request.get("ComputeConfig");
        if (compute != null && !compute.isNull()) {
            if (!(compute instanceof ObjectNode config)) {
                throw serialization("ComputeConfig must be a structure.");
            }
            requireComputeMemberTypes(config);
            if (integer(config, "MaxCapacityUnits") == null) {
                throw invalidParameter("The parameter ComputeConfig.MaxCapacityUnits must be provided.");
            }
            String subnetGroup = text(config, "ReplicationSubnetGroupId");
            // A modify names only what changes; the members it leaves out keep their saved values.
            ObjectNode stored = attributes.path("ComputeConfig") instanceof ObjectNode saved
                    ? saved.deepCopy() : JsonNodeFactory.instance.objectNode();
            config.properties().stream().filter(member -> !member.getValue().isNull())
                    .forEach(member -> stored.set(member.getKey(), member.getValue().deepCopy()));
            requireComputeMemberTypes(stored);
            if (subnetGroup != null) {
                subnetGroup = subnetGroup.toLowerCase(Locale.ROOT);
                if (!"default".equals(subnetGroup) && subnetGroups.get(storageKey(region, subnetGroup)).isEmpty()) {
                    throw notFound(subnetGroup);
                }
                stored.put("ReplicationSubnetGroupId", subnetGroup);
            }
            attributes.set("ComputeConfig", stored);
        }
    }

    /**
     * Loads tables of a {@code running} task again. With {@code data-reload}, the default, each named table the task
     * has statistics for reports {@code Table is being reloaded} and {@code FullLoadReloaded} at once, and the task's
     * worker loads the named tables its mappings select: after the pass it is running, or in a run of its own when
     * none is in progress. {@code validate-only} has nothing to do, as data validation is not run, and neither has a
     * task no worker supports.
     *
     * @return the task's ARN
     */
    public synchronized String reloadTables(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        String option = text(request, "ReloadOption");
        if (option != null && !RELOAD_OPTIONS.contains(option)) {
            throw invalidParameter("ReloadOption must be one of " + RELOAD_OPTIONS + ".");
        }
        Set<TableName> reloads = tablesToReload(request);
        String taskArn = arnOf(tasks, found.resource());
        if (!TASK_RUNNING.equals(member(found.resource(), "Status"))) {
            throw invalidState("Replication task " + taskArn + " is currently not running.");
        }
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        Optional<DmsMigrationWorker> worker = workerFor(attributes, region);
        if ("validate-only".equals(option) || worker.isEmpty()) {
            return taskArn;
        }
        if (taskRunner.isActive(taskArn) && !taskRunner.requestReload(taskArn, reloads)) {
            throw invalidState("Replication task " + taskArn + " is finishing its full load; reload its tables "
                    + "once it has finished.");
        }
        ObjectNode stats = attributes.get("ReplicationTaskStats") instanceof ObjectNode existing ? existing : null;
        double now = now();
        for (ObjectNode table : storedTables(found.key())) {
            TableName name = new TableName(JsonNodes.asText(table.path("SchemaName")),
                    JsonNodes.asText(table.path("TableName")));
            if (!reloads.contains(name)) {
                continue;
            }
            String previousState = JsonNodes.asText(table.path("TableState"), "");
            table.put("TableState", DmsTaskRunner.TABLE_RELOADING);
            table.put("FullLoadReloaded", true);
            table.put("LastUpdateTime", now);
            putTableStatistics(found.key(), table);
            if (stats != null) {
                recountTable(stats, previousState, DmsTaskRunner.TABLE_RELOADING);
            }
        }
        DmsResource saved = save(found, attributes);
        if (!taskRunner.isActive(taskArn)) {
            submitRun(found.key(), region, saved, worker.get(), storedTables(found.key()), reloads, true);
        }
        return taskArn;
    }

    private static Set<TableName> tablesToReload(JsonNode request) {
        JsonNode list = request.get("TablesToReload");
        if (list != null && !list.isNull() && !list.isArray()) {
            throw serialization("TablesToReload must be a list of tables.");
        }
        if (list == null || list.isEmpty()) {
            throw invalidParameter("TablesToReload must be provided as a list of at least one table.");
        }
        Set<TableName> tables = new LinkedHashSet<>();
        for (JsonNode table : list) {
            if (!table.isObject()) {
                throw serialization("Each entry of TablesToReload must be an object.");
            }
            String schema = text(table, "SchemaName");
            String name = text(table, "TableName");
            if (schema == null || schema.isEmpty() || name == null || name.isEmpty()) {
                throw invalidParameter("Each entry of TablesToReload must have a SchemaName and a TableName.");
            }
            tables.add(new TableName(schema, name));
        }
        return tables;
    }

    /**
     * The statistics of each table the task's latest run selected, filtered by {@code schema-name},
     * {@code table-name} and {@code table-state} and ordered by schema and table. A task that never ran through a
     * worker has none.
     */
    public synchronized PaginatedResult<ObjectNode> describeTableStatistics(JsonNode request, String region) {
        Found found = requireByArn(tasks, request, tasks.arnMember(), region);
        Integer maxRecords = maxRecords(request, TABLE_STATISTICS_MAX_RECORDS);
        Map<String, List<String>> filters = filters(request, TABLE_STATISTICS_FILTERS.keySet());
        List<ObjectNode> matching = storedTables(found.key()).stream()
                .filter(table -> filters.entrySet().stream().allMatch(filter -> {
                    String value = JsonNodes.asText(table.path(TABLE_STATISTICS_FILTERS.get(filter.getKey())), null);
                    return value != null && filter.getValue().stream().anyMatch(value::equalsIgnoreCase);
                }))
                .map(table -> {
                    ObjectNode shown = table.deepCopy();
                    shown.remove(DmsTaskRunner.CHANGES_COUNTED_THROUGH);
                    return shown;
                })
                .toList();
        return Pagination.paginate(matching,
                table -> tableCursor(JsonNodes.asText(table.path("SchemaName")),
                        JsonNodes.asText(table.path("TableName"))),
                maxRecords, text(request, "Marker"), DEFAULT_MAX_RECORDS, TABLE_STATISTICS_MAX_RECORDS,
                "InvalidParameterValueException", "Marker");
    }

    /**
     * Settles the tasks a restart left mid-run: a task that was stopping is {@code stopped}, and one that was
     * starting or loading runs again as {@code resume-processing} would run it, when a worker supports it. A task
     * whose full load had finished, or that no worker supports, stays {@code running}, as it was.
     */
    public void resumeInterruptedTasks() {
        for (AccountAwareStorageBackend.AccountEntry<DmsResource> entry : tasks.store().scanAllAccountEntries(key -> true)) {
            String status = member(entry.value(), "Status");
            if (!ACTIVE_TASK_STATES.contains(status)) {
                continue;
            }
            String region = entry.key().substring(0, entry.key().indexOf("::"));
            RequestScopes.runAs(entry.accountId(), region, () -> resumeInterruptedTask(entry.key(), region));
        }
    }

    private synchronized void resumeInterruptedTask(String key, String region) {
        Optional<DmsResource> stored = tasks.store().get(key);
        if (stored.isEmpty()) {
            return;
        }
        Found found = new Found(tasks, key, stored.get());
        ObjectNode attributes = found.resource().getAttributes().deepCopy();
        String status = member(found.resource(), "Status");
        Optional<DmsMigrationWorker> worker = workerFor(attributes, region);
        if (TASK_STOPPING.equals(status) || worker.isEmpty() && TASK_STARTING.equals(status)) {
            if (TASK_STOPPING.equals(status)) {
                List<ObjectNode> tables = cancelLoadingTables(key);
                if (attributes.get("ReplicationTaskStats") instanceof ObjectNode stats && !tables.isEmpty()) {
                    countTables(stats, tables);
                }
                markStopped(attributes, STOP_REASON_NORMAL);
            } else {
                attributes.put("Status", TASK_RUNNING);
            }
            save(found, attributes);
            return;
        }
        boolean fullLoadDone = attributes.path("ReplicationTaskStats").has("FullLoadFinishDate");
        if (worker.isEmpty() || taskRunner.isActive(arnOf(tasks, found.resource()))) {
            return;
        }
        Set<TableName> reloads = reloadingTables(key);
        String migrationType = member(found.resource(), "MigrationType");
        if (worker.get().replicatesChanges() && !"full-load".equals(migrationType)) {
            // The source holds the changes no run applied, so the task carries on from its checkpoint.
            boolean loaded = fullLoadDone || "cdc".equals(migrationType);
            LOG.infov("Resuming the changes of replication task {0}, which a restart interrupted",
                    arnOf(tasks, found.resource()));
            attributes.put("Status", TASK_STARTING);
            DmsResource saved = save(found, attributes);
            submitRun(key, region, saved, worker.get(), storedTables(key), loaded ? reloads : Set.of(), loaded);
            return;
        }
        // A cdc task has no full load to finish, so only its reloading tables show a reload was cut off.
        if (fullLoadDone || "cdc".equals(migrationType) && !reloads.isEmpty()) {
            if (!reloads.isEmpty()) {
                LOG.infov("Reloading {0} table(s) of replication task {1}, which a restart interrupted",
                        reloads.size(), arnOf(tasks, found.resource()));
                submitRun(key, region, found.resource(), worker.get(), storedTables(key), reloads, true);
            }
            return;
        }
        LOG.infov("Resuming replication task {0}, which a restart interrupted", arnOf(tasks, found.resource()));
        attributes.put("Status", TASK_STARTING);
        DmsResource saved = save(found, attributes);
        submitRun(key, region, saved, worker.get(), storedTables(key), Set.of(), false);
    }

    private Set<TableName> reloadingTables(String key) {
        Set<TableName> reloading = new LinkedHashSet<>();
        for (ObjectNode table : storedTables(key)) {
            if (DmsTaskRunner.TABLE_RELOADING.equals(JsonNodes.asText(table.path("TableState"), null))) {
                reloading.add(new TableName(JsonNodes.asText(table.path("SchemaName")),
                        JsonNodes.asText(table.path("TableName"))));
            }
        }
        return reloading;
    }

    /** Runs a task a restart interrupted, or tables of it a reload asked for, as the run it carries on from. */
    private void submitRun(String key, String region, DmsResource task, DmsMigrationWorker worker,
                           List<ObjectNode> previousTables, Set<TableName> reloadTables, boolean fullLoadDone) {
        taskRunner.submit(submission(key, region, task, previousTables, reloadTables, true, fullLoadDone, null, null),
                worker, journal);
    }

    private DmsTaskRunner.Submission submission(String key, String region, DmsResource task,
                                                List<ObjectNode> previousTables, Set<TableName> reloadTables,
                                                boolean resumed, boolean fullLoadDone, String cdcStartPosition,
                                                Double cdcStartTime) {
        return new DmsTaskRunner.Submission(regionResolver.getAccountId(), region, key,
                arnOf(tasks, task), member(task, "MigrationType"),
                endpointAttributes(member(task, "SourceEndpointArn"), region),
                endpointAttributes(member(task, "TargetEndpointArn"), region),
                endpointPassword(member(task, "SourceEndpointArn"), region),
                endpointPassword(member(task, "TargetEndpointArn"), region),
                member(task, "TableMappings"), member(task, "ReplicationTaskSettings"), previousTables,
                reloadTables, resumed, fullLoadDone, cdcStartPosition, cdcStartTime,
                member(task, "CdcStopPosition"), member(task, "RecoveryCheckpoint"));
    }

    /**
     * The tables a resumed run carries on from: those the task's mappings still select. Tables an earlier run loaded
     * into another {@code TargetSchema} cannot be carried on from, so the task must be started with
     * {@code reload-target}.
     */
    private List<ObjectNode> resumableTables(Found found, ObjectNode attributes, List<ObjectNode> tables) {
        Optional<DmsResource> checkpoint = tableStatistics.get(found.key());
        if (checkpoint.isPresent()) {
            ObjectNode saved = checkpoint.get().getAttributes();
            if (!Objects.equals(JsonNodes.asText(saved.path("TargetSchema"), null), targetSchema(attributes))) {
                throw invalidState("Replication task " + arnOf(tasks, found.resource())
                        + " has a different TargetSchema than its last run, so it cannot resume processing."
                        + " Start it with reload-target.");
            }
            if (!Objects.equals(JsonNodes.asText(saved.path("TransformationRules"), null),
                    transformationRules(attributes))) {
                throw invalidState("Replication task " + arnOf(tasks, found.resource())
                        + " has different transformation rules than its last run, so it cannot resume processing."
                        + " Start it with reload-target.");
            }
        }
        TableMappings mappings;
        try {
            mappings = TableMappings.parse(JsonNodes.asText(attributes.path("TableMappings"), null));
        } catch (IllegalArgumentException ignored) {
            // Safe to ignore: the run parses the mappings again and reports this as its failure.
            return tables;
        }
        List<ObjectNode> kept = new ArrayList<>();
        for (ObjectNode table : tables) {
            String schema = JsonNodes.asText(table.path("SchemaName"));
            String name = JsonNodes.asText(table.path("TableName"));
            if (mappings.selects(schema, name, false) || mappings.selects(schema, name, true)) {
                kept.add(table);
            } else {
                tableStatistics.delete(tableStatisticsKey(found.key(), schema, name));
            }
        }
        return kept;
    }

    /** Records the {@code TargetSchema} and transformation rules a run loads with; a later resume must match them. */
    private void saveCheckpoint(String key, ObjectNode attributes) {
        DmsResource checkpoint = new DmsResource();
        String targetSchema = targetSchema(attributes);
        if (targetSchema != null) {
            checkpoint.getAttributes().put("TargetSchema", targetSchema);
        }
        String transformationRules = transformationRules(attributes);
        if (transformationRules != null) {
            checkpoint.getAttributes().put("TransformationRules", transformationRules);
        }
        tableStatistics.put(key, checkpoint);
    }

    /** The task's transformation rules as sent, or {@code null} when it has none or its mappings do not parse. */
    private static String transformationRules(ObjectNode attributes) {
        try {
            List<String> rules = TableMappings.parse(JsonNodes.asText(attributes.path("TableMappings"), null))
                    .otherRules().stream()
                    .filter(rule -> "transformation".equals(JsonNodes.asText(rule.path("rule-type"), null)))
                    .map(JsonNode::toString)
                    .toList();
            return rules.isEmpty() ? null : String.join("\n", rules);
        } catch (IllegalArgumentException ignored) {
            // Safe to ignore: the run parses the mappings again and reports this as its failure.
            return null;
        }
    }

    private static String targetSchema(ObjectNode attributes) {
        try {
            return TaskSettings.parse(JsonNodes.asText(attributes.path("ReplicationTaskSettings"), null))
                    .targetSchema();
        } catch (IllegalArgumentException ignored) {
            // Safe to ignore: the run parses the settings again and reports this as its failure.
            return null;
        }
    }

    /** Marks the tables a stopped run left loading as cancelled, and returns every table of the task. */
    private List<ObjectNode> cancelLoadingTables(String key) {
        List<ObjectNode> tables = storedTables(key);
        for (ObjectNode table : tables) {
            String state = JsonNodes.asText(table.path("TableState"), "");
            if (DmsTaskRunner.FULL_LOAD.equals(state) || DmsTaskRunner.TABLE_RELOADING.equals(state)) {
                table.put("TableState", DmsTaskRunner.TABLE_CANCELLED);
                table.put("LastUpdateTime", now());
                putTableStatistics(key, table);
            }
        }
        return tables;
    }

    private Optional<DmsMigrationWorker> workerFor(ObjectNode task, String region) {
        ObjectNode source = endpointAttributes(JsonNodes.asText(task.path("SourceEndpointArn"), null), region);
        ObjectNode target = endpointAttributes(JsonNodes.asText(task.path("TargetEndpointArn"), null), region);
        return taskRunner.workerFor(JsonNodes.asText(source.path("EngineName"), null),
                JsonNodes.asText(target.path("EngineName"), null));
    }

    private String endpointPassword(String arn, String region) {
        if (arn == null) {
            return null;
        }
        String[] parsed = parseArn(arn, region);
        return endpoints.store().get(storageKey(region, parsed[1])).map(DmsResource::getPassword).orElse(null);
    }

    private ObjectNode endpointAttributes(String arn, String region) {
        if (arn == null) {
            return JsonNodeFactory.instance.objectNode();
        }
        String[] parsed = parseArn(arn, region);
        return endpoints.store().get(storageKey(region, parsed[1]))
                .map(endpoint -> endpoint.getAttributes().deepCopy())
                .orElseGet(JsonNodeFactory.instance::objectNode);
    }

    /**
     * A task's table statistics are stored one entry per table, under the task's key followed by the encoded schema
     * and table names, so a run records a change to one table without rewriting the others. The entry under the
     * task's own key is the checkpoint {@link #saveCheckpoint} writes.
     */
    private List<ObjectNode> storedTables(String key) {
        String prefix = key + "/";
        List<ObjectNode> tables = new ArrayList<>();
        tableStatistics.keys().stream().filter(stored -> stored.startsWith(prefix)).sorted()
                .forEach(stored -> tableStatistics.get(stored)
                        .ifPresent(table -> tables.add(table.getAttributes().deepCopy())));
        return tables;
    }

    private void putTableStatistics(String key, ObjectNode table) {
        DmsResource stored = new DmsResource();
        stored.getAttributes().setAll(table);
        tableStatistics.put(tableStatisticsKey(key, JsonNodes.asText(table.path("SchemaName")),
                JsonNodes.asText(table.path("TableName"))), stored);
    }

    private void deleteTableStatistics(String key) {
        String prefix = key + "/";
        tableStatistics.keys().stream().filter(stored -> stored.equals(key) || stored.startsWith(prefix)).toList()
                .forEach(tableStatistics::delete);
    }

    private static String tableStatisticsKey(String key, String schema, String table) {
        return key + "/" + URLEncoder.encode(schema, StandardCharsets.UTF_8) + "/"
                + URLEncoder.encode(table, StandardCharsets.UTF_8);
    }

    /**
     * The paging cursor of a table: its schema and table names, each ended by {@code U+0000 U+0001} with any
     * {@code U+0000} in it written as {@code U+0000 U+0002}. Cursors then order as the (schema, table) pairs do and
     * no two tables share one, whatever characters their names hold.
     */
    static String tableCursor(String schema, String table) {
        return escapeCursorPart(schema) + "\u0000\u0001" + escapeCursorPart(table) + "\u0000\u0001";
    }

    private static String escapeCursorPart(String name) {
        return name.replace("\u0000", "\u0000\u0002");
    }

    private static void markStopped(ObjectNode attributes, String stopReason) {
        attributes.put("Status", "stopped");
        attributes.put("StopReason", stopReason);
        if (attributes.get("ReplicationTaskStats") instanceof ObjectNode stats) {
            double now = now();
            stats.put("StopDate", now);
            updateElapsed(stats, now);
        }
    }

    private static void updateElapsed(ObjectNode stats, double now) {
        JsonNode start = stats.get("StartDate");
        if (start != null && start.isNumber()) {
            stats.put("ElapsedTimeMillis", Math.max(0L, Math.round((now - start.doubleValue()) * 1000)));
        }
    }

    private static final List<String> TABLE_COUNTERS = List.of("TablesQueued", "TablesLoading", "TablesLoaded",
            "TablesErrored");

    /** Fills the table counters and the full-load progress of {@code stats} from the tables' states. */
    private static void countTables(ObjectNode stats, List<ObjectNode> tables) {
        TABLE_COUNTERS.forEach(counter -> stats.put(counter, 0));
        for (ObjectNode table : tables) {
            String counter = tableCounter(JsonNodes.asText(table.path("TableState"), ""));
            stats.put(counter, stats.path(counter).asInt() + 1);
        }
        updateProgress(stats);
    }

    /** Moves one table from the counter of {@code previousState} ({@code null} for a new table) to that of its state. */
    private static void recountTable(ObjectNode stats, String previousState, String state) {
        if (previousState != null) {
            String previous = tableCounter(previousState);
            stats.put(previous, Math.max(0, stats.path(previous).asInt() - 1));
        }
        String counter = tableCounter(state);
        stats.put(counter, stats.path(counter).asInt() + 1);
        updateProgress(stats);
    }

    private static String tableCounter(String state) {
        return switch (state) {
            case DmsTaskRunner.FULL_LOAD, DmsTaskRunner.TABLE_RELOADING -> "TablesLoading";
            case DmsTaskRunner.TABLE_COMPLETED -> "TablesLoaded";
            case DmsTaskRunner.TABLE_ERROR -> "TablesErrored";
            default -> "TablesQueued";
        };
    }

    private static void updateProgress(ObjectNode stats) {
        int total = TABLE_COUNTERS.stream().mapToInt(counter -> stats.path(counter).asInt()).sum();
        stats.put("FullLoadProgressPercent", total == 0 ? 0 : stats.path("TablesLoaded").asInt() * 100 / total);
    }

    /** The journal runs record their progress in; package-private so tests can drive it directly. */
    DmsTaskRunner.Journal journal() {
        return journal;
    }

    /** Records what a run reports, on the task it runs. A task deleted meanwhile is left alone. */
    private final class TaskJournal implements DmsTaskRunner.Journal {

        @Override
        public void running(DmsTaskRunner.Submission run, BooleanSupplier current) {
            update(run, current, attributes -> {
                if (TASK_STARTING.equals(JsonNodes.asText(attributes.path("Status"), null))) {
                    attributes.put("Status", TASK_RUNNING);
                }
                if (!"cdc".equals(JsonNodes.asText(attributes.path("MigrationType"), null))
                        && attributes.get("ReplicationTaskStats") instanceof ObjectNode stats
                        && !stats.has("FullLoadStartDate")) {
                    stats.put("FullLoadStartDate", now());
                }
            });
        }

        @Override
        public void table(DmsTaskRunner.Submission run, BooleanSupplier current, Supplier<ObjectNode> report) {
            update(run, current, attributes -> {
                ObjectNode table = report.get();
                String key = run.key();
                String previousState = tableStatistics.get(tableStatisticsKey(key,
                                JsonNodes.asText(table.path("SchemaName")), JsonNodes.asText(table.path("TableName"))))
                        .map(stored -> JsonNodes.asText(stored.getAttributes().path("TableState"), ""))
                        .orElse(null);
                putTableStatistics(key, table);
                if (attributes.get("ReplicationTaskStats") instanceof ObjectNode stats) {
                    recountTable(stats, previousState, JsonNodes.asText(table.path("TableState"), ""));
                    updateElapsed(stats, now());
                }
            });
        }

        @Override
        public void fullLoadFinished(DmsTaskRunner.Submission run, BooleanSupplier current) {
            update(run, current, attributes -> {
                if (attributes.get("ReplicationTaskStats") instanceof ObjectNode stats) {
                    stats.put("FullLoadFinishDate", now());
                }
            });
        }

        @Override
        public void checkpoint(DmsTaskRunner.Submission run, BooleanSupplier current,
                               String checkpoint) {
            update(run, current, attributes -> attributes.put("RecoveryCheckpoint", checkpoint));
        }

        @Override
        public void finished(DmsTaskRunner.Submission run, BooleanSupplier current, DmsTaskRunner.Outcome outcome,
                             String failure, Runnable release) {
            update(run, current, attributes -> {
                release.run();
                ObjectNode stats = attributes.get("ReplicationTaskStats") instanceof ObjectNode existing
                        ? existing : attributes.putObject("ReplicationTaskStats");
                double now = now();
                // A stop accepted before the outcome is recorded ends the task as a stop, whatever the run decided.
                boolean stopping = TASK_STOPPING.equals(JsonNodes.asText(attributes.path("Status"), null));
                if (stopping && outcome == DmsTaskRunner.Outcome.FAILED) {
                    LOG.warnv("Replication task {0} failed while it was stopping, so it stops: {1}",
                            run.taskArn(), failure);
                }
                if (outcome == DmsTaskRunner.Outcome.FULL_LOAD_FINISHED
                        || outcome == DmsTaskRunner.Outcome.CHANGES_PENDING
                        && !"cdc".equals(JsonNodes.asText(attributes.path("MigrationType"), null))) {
                    stats.put("FullLoadFinishDate", now);
                }
                DmsTaskRunner.Outcome recorded = stopping ? DmsTaskRunner.Outcome.STOPPED : outcome;
                switch (recorded) {
                    case FULL_LOAD_FINISHED -> markStopped(attributes, STOP_REASON_FULL_LOAD_FINISHED);
                    case CHANGES_PENDING -> {
                        attributes.put("Status", TASK_RUNNING);
                        updateElapsed(stats, now);
                    }
                    case STOPPED -> markStopped(attributes, STOP_REASON_NORMAL);
                    case STOPPED_AT_SERVER_TIME -> markStopped(attributes, STOP_REASON_AT_SERVER_TIME);
                    case STOPPED_AT_COMMIT_TIME -> markStopped(attributes, STOP_REASON_AT_COMMIT_TIME);
                    case FAILED -> {
                        markStopped(attributes, STOP_REASON_FATAL_ERROR);
                        attributes.put("Status", "failed");
                        attributes.put("LastFailureMessage", failure);
                    }
                }
            });
        }

        /**
         * Changes the stored task; {@code change} runs under the service lock, and not at all for a deleted task or a
         * run a reset cancelled.
         */
        private void update(DmsTaskRunner.Submission run, BooleanSupplier current, Consumer<ObjectNode> change) {
            synchronized (DmsService.this) {
                if (!current.getAsBoolean()) {
                    return;
                }
                tasks.store().get(run.key()).ifPresent(task -> {
                    ObjectNode attributes = task.getAttributes().deepCopy();
                    change.accept(attributes);
                    save(new Found(tasks, run.key(), task), attributes);
                });
            }
        }
    }

    // ---------------------------------------------------------------- certificates

    /**
     * A PEM is parsed as DMS parses it: what it reports comes from the first certificate in the
     * file, and a PEM holding none, a blank one included, is {@code InvalidCertificateFault}. A
     * wallet is opaque and stored as sent, but only without a PEM: given both, DMS keeps the PEM.
     */
    public synchronized DmsResource importCertificate(JsonNode request, String region) {
        String identifier = requireResourceIdentifier(certificates, request);
        String pem = text(request, "CertificatePem");
        String wallet = text(request, "CertificateWallet");
        boolean hasPem = pem != null && !pem.isEmpty();
        boolean hasWallet = wallet != null && !wallet.isEmpty();
        if (!hasPem && !hasWallet) {
            throw invalidParameter("Please provide a value for either for CertificatePem or for CertificateWallet.");
        }
        if (hasWallet) {
            try {
                Base64.getDecoder().decode(wallet);
            } catch (IllegalArgumentException e) {
                throw serialization("CertificateWallet must be base64-encoded binary data.");
            }
        }
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        attributes.put("CertificateCreationDate", now());
        attributes.put("CertificateOwner", regionResolver.getAccountId());
        if (hasPem) {
            attributes.put("CertificatePem", pem);
            describeX509(attributes, pem);
        } else {
            attributes.put("CertificateWallet", wallet);
        }
        putText(attributes, request, "KmsKeyId");
        return create(certificates, region, identifier, attributes, request);
    }

    public PaginatedResult<DmsResource> describeCertificates(JsonNode request, String region) {
        return describe(certificates, request, region, "No Certificates found matching provided filters");
    }

    /** A value that is not a certificate ARN is a parameter error here, not the not-found other deletes answer. */
    public synchronized DmsResource deleteCertificate(JsonNode request, String region) {
        String requested = text(request, certificates.arnMember());
        if (requested != null && !requested.isBlank() && !isCertificateArn(requested)) {
            throw invalidParameter("Invalid value " + requested + " for CertificateArn");
        }
        Found found;
        try {
            found = requireByArn(certificates, request, certificates.arnMember(), region);
        } catch (AwsException e) {
            if ("ResourceNotFoundFault".equals(e.getErrorCode())) {
                throw new AwsException("ResourceNotFoundFault", "Certificate for " + requested + " not found.", 400);
            }
            throw e;
        }
        String arn = arnOf(certificates, found.resource());
        if (regionScan(endpoints, region).stream().anyMatch(endpoint -> arn.equals(member(endpoint, "CertificateArn")))) {
            throw invalidState("Certificate " + arn + " is being used for one or more endpoints.");
        }
        return remove(found);
    }

    private boolean isCertificateArn(String value) {
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(value);
            return "dms".equals(arn.service()) && arn.resource().startsWith(certificates.arnType() + ":");
        } catch (IllegalArgumentException expected) {
            // Not an ARN at all, which DMS rejects as an invalid CertificateArn value too.
            return false;
        }
    }

    private static void describeX509(ObjectNode attributes, String pem) {
        X509Certificate certificate;
        try {
            certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                    .generateCertificate(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (CertificateException | ClassCastException e) {
            throw new AwsException("InvalidCertificateFault", ".PEM encoded file should be either a valid CA or"
                    + " Public Key Certificate or Private Key Certificate", 400);
        }
        attributes.put("ValidFromDate", EpochSeconds.fromInstant(certificate.getNotBefore().toInstant()));
        attributes.put("ValidToDate", EpochSeconds.fromInstant(certificate.getNotAfter().toInstant()));
        attributes.put("SigningAlgorithm", certificate.getSigAlgName());
        // DMS reports a key length for an RSA key only; an EC certificate has none.
        if (certificate.getPublicKey() instanceof RSAPublicKey rsa) {
            attributes.put("KeyLength", rsa.getModulus().bitLength());
        }
    }

    // ---------------------------------------------------------------- replication subnet groups

    public synchronized ReplicationSubnetGroup createReplicationSubnetGroup(JsonNode request, String region) {
        String identifier = requireIdentifier(request);
        String description = requireDescription(request);
        List<String> subnetIds = requireSubnetIds(request);
        if (subnetGroups.get(storageKey(region, identifier)).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsFault",
                    "The resource you are attempting to create already exists.", 400);
        }

        ReplicationSubnetGroup group = buildSubnetGroup(identifier, description, subnetIds, region);
        group.setTags(readTags(request.get("Tags")));
        subnetGroups.put(storageKey(region, identifier), group);
        return group;
    }

    /**
     * Pages by identifier through the shared opaque-cursor helper, so {@code Marker} stays
     * resumable when a group is created or deleted between requests. DMS documents a default
     * {@code MaxRecords} of 100 and a valid range of 20 to 100, and rejects a value outside that
     * range rather than clamping it. The synthetic {@code default} group is listed and filterable
     * like a stored one whenever {@link #findReplicationSubnetGroup} resolves it, which is only once
     * a replication instance in the region uses it.
     */
    public PaginatedResult<ReplicationSubnetGroup> describeReplicationSubnetGroups(JsonNode request, String region) {
        Integer maxRecords = maxRecords(request);
        String marker = text(request, "Marker");
        List<String> requestedIdentifiers = identifierFilters(request);
        List<ReplicationSubnetGroup> matching;
        if (!requestedIdentifiers.isEmpty()) {
            matching = requestedIdentifiers.stream()
                    .map(identifier -> findReplicationSubnetGroup(region, identifier)
                            .orElseThrow(() -> notFound(identifier)))
                    .toList();
        } else {
            matching = new ArrayList<>(subnetGroups.scan(key -> key.startsWith(region + "::")));
            findReplicationSubnetGroup(region, "default").ifPresent(matching::add);
        }
        return Pagination.paginate(matching, ReplicationSubnetGroup::getReplicationSubnetGroupIdentifier,
                maxRecords, marker, DEFAULT_MAX_RECORDS, MAXIMUM_MAX_RECORDS,
                "InvalidParameterValueException", "Marker");
    }

    public synchronized void deleteReplicationSubnetGroup(JsonNode request, String region) {
        String identifier = requireIdentifier(request);
        String key = storageKey(region, identifier);
        if (subnetGroups.get(key).isEmpty()) {
            throw notFound(identifier);
        }
        if (subnetGroupInUse(region, identifier)) {
            throw invalidState("Replication subnet group " + identifier
                    + " is in use by a replication instance or replication config and cannot be deleted.");
        }
        subnetGroups.delete(key);
    }

    private boolean subnetGroupInUse(String region, String identifier) {
        return regionScan(instances, region).stream()
                .anyMatch(instance -> identifier.equals(JsonNodes.asText(instance.getAttributes()
                        .path("ReplicationSubnetGroup").path("ReplicationSubnetGroupIdentifier"), null)))
                || regionScan(configs, region).stream()
                .anyMatch(config -> identifier.equals(JsonNodes.asText(config.getAttributes()
                        .path("ComputeConfig").path("ReplicationSubnetGroupId"), null)));
    }

    public List<ResourceTag> listTagsForResource(JsonNode request, String region) {
        List<String> arnList = arnList(request);
        if (!arnList.isEmpty()) {
            List<ResourceTag> tags = new ArrayList<>();
            for (String arn : arnList) {
                tagsByArn(arn, region)
                        .forEach((key, value) -> tags.add(new ResourceTag(arn, key, value)));
            }
            return tags;
        }
        String resourceArn = requireResourceArn(request);
        return tagsByArn(resourceArn, region).entrySet().stream()
                .map(entry -> new ResourceTag(null, entry.getKey(), entry.getValue()))
                .toList();
    }

    /**
     * The ARN of the caller's endpoint, replication instance, replication task, replication config, certificate or
     * replication subnet group in {@code region} that {@code value} names, its identifier or the ARN DMS gave it, read in
     * place; empty for another type or a value naming none. An endpoint's, an instance's, a task's, a replication
     * config's or a certificate's ARN ends in the id DMS minted, not in its identifier, so a request naming one by its identifier is checked on the ARN this finds; a
     * subnet group's ends in its identifier. A resource stored before keys carried the account is the default
     * account's and is found too.
     */
    public synchronized Optional<String> storedArn(String type, String value, String region) {
        if ("ReplicationSubnetGroup".equals(type)) {
            String identifier = value.toLowerCase(Locale.ROOT);
            return AccountAwareStorageBackend.readInAccount(subnetGroups, regionResolver.getAccountId(),
                            storageKey(region, identifier))
                    .map(group -> regionResolver.buildArn("dms", region,
                            SUBNET_GROUP_ARN_RESOURCE_TYPE + ":" + identifier));
        }
        Kind kind = switch (type) {
            case "Endpoint" -> endpoints;
            case "ReplicationInstance" -> instances;
            case "ReplicationTask" -> tasks;
            case "ReplicationConfig" -> configs;
            case "Certificate" -> certificates;
            default -> null;
        };
        if (kind == null) {
            return Optional.empty();
        }
        String identifier = kind.lowercaseId() ? value.toLowerCase(Locale.ROOT) : value;
        String account = regionResolver.getAccountId();
        // Every resource of the kind in the Region the handlers can load, pre-multi-account ones of the default account
        // included, each read where it is.
        return AccountAwareStorageBackend.readAllInAccount(kind.store(), account, key -> key.startsWith(region + "::"))
                .stream()
                .filter(resource -> value.equals(JsonNodes.asText(resource.getAttributes().path(kind.arnMember()), null))
                        || identifier.equals(JsonNodes.asText(resource.getAttributes().path(kind.idMember()), null)))
                .map(resource -> JsonNodes.asText(resource.getAttributes().path(kind.arnMember()), null))
                .filter(Objects::nonNull)
                .findFirst();
    }

    /**
     * The tags of the endpoint, replication instance, replication task, replication config, certificate or replication
     * subnet group the ARN names, in the account and Region it names, the ones {@code ListTagsForResource} reads, read in place and copied under the
     * monitor DMS's tag changes hold; empty for an ARN of another account, of a kind DMS holds none of, or naming no
     * resource it holds. The lookups the handlers make move a pre-multi-account entry into the caller's account, which
     * a read made before the request is allowed must not do.
     */
    public synchronized Map<String, String> storedTags(String arn) {
        String region;
        String[] parsed;
        try {
            region = AwsArnUtils.parse(arn).region();
            parsed = parseArn(arn, region);
        } catch (IllegalArgumentException | AwsException expected) {
            // An ARN that names no resource DMS holds has no stored tags for IAM to read.
            return Map.of();
        }
        String account = regionResolver.getAccountId();
        Optional<Map<String, String>> tags;
        if (SUBNET_GROUP_ARN_RESOURCE_TYPE.equals(parsed[0])) {
            tags = AccountAwareStorageBackend.readInAccount(subnetGroups, account,
                    storageKey(region, parsed[1].toLowerCase(Locale.ROOT))).map(ReplicationSubnetGroup::getTags);
        } else {
            tags = Stream.of(endpoints, instances, tasks, configs, certificates).filter(kind -> kind.arnType().equals(parsed[0])).findFirst()
                    .flatMap(kind -> AccountAwareStorageBackend.readInAccount(kind.store(), account,
                            storageKey(region, parsed[1])))
                    .map(DmsResource::getTags);
        }
        return tags.<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    public synchronized void addTagsToResource(JsonNode request, String region) {
        String resourceArn = requireResourceArn(request);
        JsonNode tagsNode = request == null ? null : request.get("Tags");
        if (tagsNode == null || tagsNode.isNull()) {
            throw invalidParameter("The parameter Tags must be provided.");
        }
        Map<String, String> added = readTags(tagsNode);
        updateTags(resourceArn, region, tags -> tags.putAll(added));
    }

    public synchronized void removeTagsFromResource(JsonNode request, String region) {
        String resourceArn = requireResourceArn(request);
        JsonNode keysNode = request == null ? null : request.get("TagKeys");
        if (keysNode == null || keysNode.isNull()) {
            throw invalidParameter("The parameter TagKeys must be provided.");
        }
        List<String> keys = stringList(keysNode, "TagKeys");
        updateTags(resourceArn, region, tags -> keys.forEach(tags::remove));
    }

    /** Cancels the runs in progress before storage is wiped, so none writes to it afterwards. */
    @Override
    public synchronized void beforeReset() {
        taskRunner.cancelAll();
    }

    @Override
    public synchronized void clear() {
        taskRunner.cancelAll();
        subnetGroups.clear();
        endpoints.store().clear();
        instances.store().clear();
        tasks.store().clear();
        configs.store().clear();
        certificates.store().clear();
        tableStatistics.clear();
    }

    // ---------------------------------------------------------------- shared resource plumbing

    private DmsResource create(Kind kind, String region, String identifier, ObjectNode attributes,
                               JsonNode request) {
        return create(kind, region, identifier, attributes, request, () -> { });
    }

    /** {@code beforeStore} runs after every create-time check, so its side effects never follow a rejection. */
    private DmsResource create(Kind kind, String region, String identifier, ObjectNode attributes,
                               JsonNode request, Runnable beforeStore) {
        if (findByIdentifier(kind, region, identifier).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsFault",
                    kind.label() + " " + identifier + " already exists.", 400);
        }
        String resourceId = text(request, "ResourceIdentifier");
        if (resourceId == null) {
            resourceId = randomResourceId();
        } else if (!isValidIdentifier(resourceId, RESOURCE_IDENTIFIER_ARN_MAX)) {
            throw invalidParameter("ResourceIdentifier must be 1-" + RESOURCE_IDENTIFIER_ARN_MAX
                    + " ASCII letters, digits and hyphens, begin with a letter, and not end with a"
                    + " hyphen or contain two consecutive hyphens.");
        }
        String key = storageKey(region, resourceId);
        if (kind.store().get(key).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsFault",
                    "ResourceIdentifier " + resourceId + " is already in use.", 400);
        }
        Map<String, String> tags = readTags(request.get("Tags"));
        beforeStore.run();
        attributes.put(kind.idMember(), identifier);
        attributes.put(kind.arnMember(), regionResolver.buildArn("dms", region, kind.arnType() + ":" + resourceId));
        DmsResource resource = new DmsResource();
        resource.setAttributes(attributes);
        resource.setTags(tags);
        kind.store().put(key, resource);
        return resource;
    }

    /**
     * Filters AND across names and OR across a filter's values. Values compare case-insensitively,
     * so {@code endpoint-type=source} matches the {@code SOURCE} DMS returns. A filter that matches
     * nothing is {@code ResourceNotFoundFault}, which is what the Terraform provider's finders
     * treat as gone; an unfiltered describe of nothing is an empty list.
     */
    private PaginatedResult<DmsResource> describe(Kind kind, JsonNode request, String region) {
        return describe(kind, request, region, "No " + kind.label() + " found matching provided filters.");
    }

    private PaginatedResult<DmsResource> describe(Kind kind, JsonNode request, String region, String noMatch) {
        Integer maxRecords = maxRecords(request);
        String marker = text(request, "Marker");
        Map<String, List<String>> filters = filters(request, kind.filters().keySet());
        List<DmsResource> matching = regionScan(kind, region).stream()
                .filter(resource -> filters.entrySet().stream().allMatch(filter ->
                        kind.filters().get(filter.getKey()).stream()
                                .map(name -> member(resource, name))
                                .anyMatch(value -> value != null && filter.getValue().stream()
                                        .anyMatch(value::equalsIgnoreCase))))
                .toList();
        if (!filters.isEmpty() && matching.isEmpty()) {
            throw new AwsException("ResourceNotFoundFault", noMatch, 400);
        }
        return Pagination.paginate(matching, resource -> member(resource, kind.idMember()),
                maxRecords, marker, DEFAULT_MAX_RECORDS, MAXIMUM_MAX_RECORDS, "InvalidParameterValueException",
                "Marker");
    }

    private void rename(Kind kind, String region, Found found, ObjectNode attributes, JsonNode request) {
        if (text(request, kind.idMember()) == null) {
            return;
        }
        String identifier = requireResourceIdentifier(kind, request);
        if (!identifier.equals(member(found.resource(), kind.idMember()))
                && findByIdentifier(kind, region, identifier).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsFault",
                    kind.label() + " " + identifier + " already exists.", 400);
        }
        attributes.put(kind.idMember(), identifier);
    }

    private DmsResource save(Found found, ObjectNode attributes) {
        found.resource().setAttributes(attributes);
        found.kind().store().put(found.key(), found.resource());
        return found.resource();
    }

    private static DmsResource remove(Found found) {
        found.kind().store().delete(found.key());
        DmsResource removed = new DmsResource();
        removed.setAttributes(found.resource().getAttributes().deepCopy());
        return removed;
    }

    private Optional<DmsResource> findByIdentifier(Kind kind, String region, String identifier) {
        return regionScan(kind, region).stream()
                .filter(resource -> identifier.equals(member(resource, kind.idMember())))
                .findFirst();
    }

    private List<DmsResource> regionScan(Kind kind, String region) {
        return kind.store().scan(key -> key.startsWith(region + "::"));
    }

    /** Resolves the ARN in {@code member} of the request to a stored resource of {@code kind}. */
    private Found requireByArn(Kind kind, JsonNode request, String member, String region) {
        String arn = text(request, member);
        if (arn == null || arn.isBlank()) {
            throw invalidParameter("The parameter " + member + " must be provided and must not be blank.");
        }
        String[] parsed = parseArn(arn, region);
        if (!kind.arnType().equals(parsed[0])) {
            throw notFoundForArn(arn);
        }
        String key = storageKey(region, parsed[1]);
        return kind.store().get(key).map(resource -> new Found(kind, key, resource))
                .orElseThrow(() -> notFoundForArn(arn));
    }

    private Kind kindForArnType(String arnType, String resourceArn) {
        for (Kind kind : List.of(endpoints, instances, tasks, configs, certificates)) {
            if (kind.arnType().equals(arnType)) {
                return kind;
            }
        }
        throw notFoundForArn(resourceArn);
    }

    private String requireResourceIdentifier(Kind kind, JsonNode request) {
        String value = text(request, kind.idMember());
        if (value == null || value.isBlank()) {
            throw invalidParameter("The parameter " + kind.idMember() + " must be provided and must not be blank.");
        }
        if (!isValidIdentifier(value, kind.maxIdLength())) {
            throw invalidParameter(kind.idMember() + " must be "
                    + (kind.maxIdLength() == Integer.MAX_VALUE ? "" : "1-" + kind.maxIdLength() + " ")
                    + "ASCII letters, digits and hyphens, begin with a letter, and not end with a"
                    + " hyphen or contain two consecutive hyphens.");
        }
        return kind.lowercaseId() ? value.toLowerCase(Locale.ROOT) : value;
    }

    private static boolean isValidIdentifier(String value, int maxLength) {
        return value.length() <= maxLength && RESOURCE_IDENTIFIER.matcher(value).matches()
                && !value.contains("--") && !value.endsWith("-");
    }

    private String requireEndpointOfType(JsonNode request, String member, String type, String region) {
        DmsResource endpoint = requireByArn(endpoints, request, member, region).resource();
        String arn = arnOf(endpoints, endpoint);
        if (!type.equals(member(endpoint, "EndpointType"))) {
            throw invalidParameter(member + " " + arn + " is not a " + type.toLowerCase(Locale.ROOT) + " endpoint.");
        }
        return arn;
    }

    /** DMS accepts the lowercase enum value and returns it uppercase. */
    private static String requireEndpointType(JsonNode request) {
        String value = text(request, "EndpointType");
        if (value == null || !Set.of("source", "target").contains(value.toLowerCase(Locale.ROOT))) {
            throw invalidParameter("The parameter EndpointType must be source or target.");
        }
        return value.toUpperCase(Locale.ROOT);
    }

    private static void applyEndpointMembers(ObjectNode attributes, JsonNode request, boolean exactSettings) {
        ENDPOINT_STRING_MEMBERS.forEach(name -> putText(attributes, request, name));
        String sslMode = text(request, "SslMode");
        if (sslMode != null) {
            if (!SSL_MODES.contains(sslMode)) {
                throw invalidParameter("SslMode must be one of " + SSL_MODES + ".");
            }
            attributes.put("SslMode", sslMode);
        }
        Integer port = integer(request, "Port");
        if (port != null) {
            attributes.put("Port", port);
        }
        for (String name : ENDPOINT_SETTINGS) {
            JsonNode settings = request == null ? null : request.get(name);
            if (settings == null || settings.isNull()) {
                continue;
            }
            if (!settings.isObject()) {
                throw serialization(name + " must be a structure.");
            }
            ObjectNode stored = ((ObjectNode) settings).deepCopy();
            stored.remove(SECRET_MEMBERS);
            if (!exactSettings && attributes.get(name) instanceof ObjectNode existing) {
                existing.setAll(stored);
            } else {
                attributes.set(name, stored);
            }
        }
    }

    private static void applyInstanceMembers(ObjectNode attributes, JsonNode request) {
        putText(attributes, request, "ReplicationInstanceClass");
        putText(attributes, request, "PreferredMaintenanceWindow");
        putText(attributes, request, "EngineVersion");
        putText(attributes, request, "NetworkType");
        String instanceClass = JsonNodes.asText(attributes.path("ReplicationInstanceClass"));
        if (!instanceClass.startsWith("dms.")) {
            throw invalidParameter("Invalid ReplicationInstanceClass " + instanceClass + ".");
        }
        Integer storage = integer(request, "AllocatedStorage");
        if (storage != null) {
            if (storage < 5 || storage > 6144) {
                throw invalidParameter("AllocatedStorage must be between 5 and 6144.");
            }
            attributes.put("AllocatedStorage", storage);
        }
        for (String name : List.of("MultiAZ", "AutoMinorVersionUpgrade")) {
            JsonNode value = request == null ? null : request.get(name);
            if (value != null && !value.isNull()) {
                attributes.put(name, bool(request, name, false));
            }
        }
        JsonNode groups = request == null ? null : request.get("VpcSecurityGroupIds");
        if (groups != null && !groups.isNull()) {
            ArrayNode memberships = attributes.putArray("VpcSecurityGroups");
            stringList(groups, "VpcSecurityGroupIds").forEach(id ->
                    memberships.addObject().put("VpcSecurityGroupId", id).put("Status", "active"));
        }
        JsonNode kerberos = request == null ? null : request.get("KerberosAuthenticationSettings");
        if (kerberos != null && !kerberos.isNull()) {
            if (!kerberos.isObject()) {
                throw serialization("KerberosAuthenticationSettings must be a structure.");
            }
            // Only the members DMS models; anything else a caller sends is neither stored nor echoed.
            ObjectNode stored = attributes.putObject("KerberosAuthenticationSettings");
            for (String member : List.of("KeyCacheSecretId", "KeyCacheSecretIamArn", "Krb5FileContents")) {
                putText(stored, kerberos, member);
            }
        }
    }

    private static void applyTaskMembers(ObjectNode attributes, JsonNode request) {
        String migrationType = text(request, "MigrationType");
        if (migrationType != null) {
            if (!MIGRATION_TYPES.contains(migrationType)) {
                throw invalidParameter("MigrationType must be one of " + MIGRATION_TYPES + ".");
            }
            attributes.put("MigrationType", migrationType);
        }
        for (String name : List.of("TableMappings", "ReplicationTaskSettings")) {
            String value = text(request, name);
            if (value != null) {
                requireJsonObject(name, value);
                try {
                    if ("TableMappings".equals(name)) {
                        TableMappings.parse(value);
                    } else {
                        TaskSettings.parse(value);
                    }
                } catch (IllegalArgumentException e) {
                    throw invalidParameter(e.getMessage());
                }
                attributes.put(name, value);
            }
        }
        putText(attributes, request, "CdcStartPosition");
        putText(attributes, request, "CdcStopPosition");
        putText(attributes, request, "TaskData");
    }

    private static void requireJsonObject(String member, String value) {
        try {
            if (JSON.readTree(value) instanceof ObjectNode) {
                return;
            }
        } catch (JacksonException e) {
            // reported below
        }
        throw invalidParameter(member + " must be a JSON object.");
    }

    private static void requireNotRunning(Found found, String status, String verb) {
        if (ACTIVE_TASK_STATES.contains(status)) {
            throw invalidState(found.kind().label() + " " + arnOf(found.kind(), found.resource())
                    + " is " + status + " and cannot be " + verb + ". Stop it first.");
        }
    }

    private static void putText(ObjectNode attributes, JsonNode request, String name) {
        String value = text(request, name);
        if (value != null) {
            attributes.put(name, value);
        }
    }

    private static String member(DmsResource resource, String name) {
        return JsonNodes.asText(resource.getAttributes().path(name), null);
    }

    private static String arnOf(Kind kind, DmsResource resource) {
        return member(resource, kind.arnMember());
    }

    private static Integer integer(JsonNode request, String field) {
        JsonNode node = request == null ? null : request.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw serialization(field + " must be an integer.");
        }
        return JsonNodes.intValue(node);
    }

    private static boolean bool(JsonNode request, String field, boolean defaultValue) {
        JsonNode node = request == null ? null : request.get(field);
        if (node == null || node.isNull()) {
            return defaultValue;
        }
        if (!node.isBoolean()) {
            throw serialization(field + " must be a boolean.");
        }
        return node.booleanValue(false);
    }

    private static double now() {
        return EpochSeconds.fromInstant(Instant.now());
    }

    /** DMS-generated ARN suffixes are 26 characters of the base32 alphabet. */
    private static String randomResourceId() {
        StringBuilder id = new StringBuilder(26);
        for (int i = 0; i < 26; i++) {
            id.append(RESOURCE_ID_ALPHABET.charAt(RANDOM.nextInt(RESOURCE_ID_ALPHABET.length())));
        }
        return id.toString();
    }

    private static AwsException invalidState(String message) {
        return new AwsException("InvalidResourceStateFault", message, 400);
    }

    private ReplicationSubnetGroup buildSubnetGroup(String identifier, String description,
                                                    List<String> subnetIds, String region) {
        Map<String, Subnet> resolved = new LinkedHashMap<>();
        ec2Service.describeSubnets(region, subnetIds, Map.of())
                .forEach(subnet -> resolved.put(subnet.getSubnetId(), subnet));
        List<String> requested = subnetIds.stream().distinct().toList();
        List<String> missing = requested.stream().filter(id -> !resolved.containsKey(id)).toList();
        if (!missing.isEmpty()) {
            throw new AwsException("InvalidSubnet",
                    "The subnet provided is invalid: " + missing + ".", 400);
        }

        // Response order follows the request rather than storage iteration order, so a describe
        // that follows a create returns the same subnet ordering every time.
        Map<String, String> availabilityZones = new LinkedHashMap<>();
        for (String subnetId : requested) {
            String availabilityZone = resolved.get(subnetId).getAvailabilityZone();
            if (availabilityZone == null) {
                throw new AwsException("InvalidSubnet",
                        "Subnet " + subnetId + " has no Availability Zone.", 400);
            }
            availabilityZones.put(subnetId, availabilityZone);
        }

        String vpcId = resolved.get(requested.getFirst()).getVpcId();
        boolean sameVpc = resolved.values().stream()
                .map(Subnet::getVpcId)
                .filter(Objects::nonNull)
                .allMatch(vpcId::equals);
        if (!sameVpc) {
            throw new AwsException("InvalidSubnet",
                    "The subnets provided for replication subnet group " + identifier
                            + " belong to more than one VPC.", 400);
        }

        if (Set.copyOf(availabilityZones.values()).size() < MINIMUM_AVAILABILITY_ZONES) {
            throw new AwsException("ReplicationSubnetGroupDoesNotCoverEnoughAZs",
                    "The replication subnet group does not cover enough Availability Zones (AZs)."
                            + " Edit the replication subnet group and add more AZs.", 400);
        }

        ReplicationSubnetGroup group = new ReplicationSubnetGroup();
        group.setReplicationSubnetGroupIdentifier(identifier);
        group.setReplicationSubnetGroupDescription(description);
        group.setVpcId(vpcId);
        group.setSubnetGroupStatus("Complete");
        group.setSubnetIds(requested);
        group.setSubnetAvailabilityZones(availabilityZones);
        group.setSupportedNetworkTypes(List.of("IPV4"));
        return group;
    }

    /**
     * AWS stores the identifier as a lowercase string, so every lookup normalises the same way:
     * a group created as "MyGroup" is described and deleted as "mygroup".
     */
    private static String requireIdentifier(JsonNode request) {
        String value = text(request, "ReplicationSubnetGroupIdentifier");
        if (value == null || value.isBlank()) {
            throw invalidParameter("The parameter ReplicationSubnetGroupIdentifier must be provided"
                    + " and must not be blank.");
        }
        String identifier = value.toLowerCase(Locale.ROOT);
        if (identifier.length() > 255 || !SUBNET_GROUP_IDENTIFIER.matcher(identifier).matches()) {
            throw invalidParameter("ReplicationSubnetGroupIdentifier must contain no more than 255"
                    + " alphanumeric characters, periods, underscores, or hyphens.");
        }
        if ("default".equals(identifier)) {
            throw invalidParameter("ReplicationSubnetGroupIdentifier must not be \"default\".");
        }
        return identifier;
    }

    /**
     * A description carrying a control character such as 0x01 is rejected here rather than
     * persisted, per the review of the upstream PR; AWS rejects non-printable control characters
     * in this member. Blank and absent stay the same parameter error they were.
     */
    private static String requireDescription(JsonNode request) {
        String description = text(request, "ReplicationSubnetGroupDescription");
        if (description == null || description.isBlank()) {
            throw invalidParameter("The parameter ReplicationSubnetGroupDescription must be provided"
                    + " and must not be blank.");
        }
        if (description.chars().anyMatch(Character::isISOControl)) {
            throw invalidParameter("The parameter ReplicationSubnetGroupDescription must contain only"
                    + " printable characters.");
        }
        return description;
    }

    /**
     * {@code MaxRecords} is modelled as an integer, so a non-integer value is a serialization error
     * rather than a parameter one. A value outside 20 to 100 is rejected, not clamped, which is
     * what a live account does.
     */
    private static Integer maxRecords(JsonNode request) {
        return maxRecords(request, MAXIMUM_MAX_RECORDS);
    }

    private static Integer maxRecords(JsonNode request, int maximum) {
        JsonNode node = request == null ? null : request.get("MaxRecords");
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !JsonNodes.canConvertToInt(node)) {
            throw serialization("MaxRecords must be an integer.");
        }
        int value = JsonNodes.intValue(node);
        if (value < MINIMUM_MAX_RECORDS || value > maximum) {
            throw invalidParameter("Invalid value " + value + " for MaxRecords. Must be between "
                    + MINIMUM_MAX_RECORDS + " and " + maximum + ".");
        }
        return value;
    }

    private static List<String> requireSubnetIds(JsonNode request) {
        JsonNode node = request == null ? null : request.get("SubnetIds");
        if (node == null || node.isNull()) {
            throw invalidParameter("The parameter SubnetIds must be provided and must not be empty.");
        }
        if (!node.isArray()) {
            throw serialization("SubnetIds must be a list of strings.");
        }
        if (node.isEmpty()) {
            throw invalidParameter("The parameter SubnetIds must be provided and must not be empty.");
        }
        List<String> subnetIds = stringList(node, "SubnetIds");
        if (subnetIds.stream().anyMatch(String::isBlank)) {
            throw invalidParameter("The parameter SubnetIds must contain subnet identifiers.");
        }
        return subnetIds;
    }

    private static List<String> identifierFilters(JsonNode request) {
        return filters(request, Set.of(SUBNET_GROUP_ID_FILTER)).getOrDefault(SUBNET_GROUP_ID_FILTER, List.of())
                .stream().map(value -> value.toLowerCase(Locale.ROOT)).toList();
    }

    /** Parses {@code Filters} into name to values, in request order, rejecting a name not in {@code validNames}. */
    private static Map<String, List<String>> filters(JsonNode request, Set<String> validNames) {
        Map<String, List<String>> parsed = new LinkedHashMap<>();
        JsonNode filters = request == null ? null : request.get("Filters");
        if (filters == null || filters.isNull()) {
            return parsed;
        }
        if (!filters.isArray()) {
            throw serialization("Filters must be a list of Name and Values pairs.");
        }
        for (JsonNode filter : filters) {
            if (!filter.isObject()) {
                throw serialization("Filters must be a list of Name and Values pairs.");
            }
            String name = text(filter, "Name");
            if (name == null) {
                throw invalidParameter("Each filter must have a Name.");
            }
            if (!validNames.contains(name)) {
                throw invalidParameter("Invalid filter: " + name + ".");
            }
            JsonNode values = filter.get("Values");
            if (values == null || values.isNull()) {
                throw invalidParameter("The filter " + name + " must have values.");
            }
            if (!values.isArray()) {
                throw serialization("Filter Values must be a list of strings.");
            }
            if (values.isEmpty()) {
                throw invalidParameter("The filter " + name + " must have values.");
            }
            parsed.computeIfAbsent(name, key -> new ArrayList<>()).addAll(stringList(values, "Filter Values"));
        }
        return parsed;
    }

    private static AwsException notFound(String identifier) {
        return new AwsException("ResourceNotFoundFault",
                "Replication subnet group " + identifier + " not found.", 400);
    }

    private static AwsException invalidParameter(String message) {
        return new AwsException("InvalidParameterValueException", message, 400);
    }

    /**
     * Reads a string member. Absent or explicitly null yields null; a member of any other JSON type
     * is a SerializationException, which is what AWS returns when a json-1.1 member will not
     * deserialize to its modelled type. Coercing it instead (asText on an object yields "") would
     * silently store a wrong value.
     */
    private static String text(JsonNode request, String field) {
        JsonNode node = request == null ? null : request.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isString()) {
            throw serialization(field + " must be a string.");
        }
        return node.stringValue(null);
    }

    private static List<String> stringList(JsonNode array, String field) {
        if (!array.isArray()) {
            throw serialization(field + " must be a list of strings.");
        }
        List<String> values = new ArrayList<>();
        for (JsonNode element : array) {
            if (!element.isString()) {
                throw serialization(field + " must be a list of strings.");
            }
            values.add(element.stringValue(null));
        }
        return values;
    }

    private static AwsException serialization(String message) {
        return new AwsException("SerializationException", message, 400);
    }

    private static String storageKey(String region, String identifier) {
        return region + "::" + identifier;
    }

    private void updateTags(String resourceArn, String region,
                            Consumer<Map<String, String>> mutation) {
        String[] parsed = parseArn(resourceArn, region);
        if (SUBNET_GROUP_ARN_RESOURCE_TYPE.equals(parsed[0])) {
            String key = storageKey(region, parsed[1].toLowerCase(Locale.ROOT));
            ReplicationSubnetGroup group = subnetGroups.get(key).orElseThrow(() -> notFoundForArn(resourceArn));
            Map<String, String> tags = new LinkedHashMap<>(group.getTags());
            mutation.accept(tags);
            group.setTags(tags);
            subnetGroups.put(key, group);
            return;
        }
        Kind kind = kindForArnType(parsed[0], resourceArn);
        String key = storageKey(region, parsed[1]);
        DmsResource resource = kind.store().get(key).orElseThrow(() -> notFoundForArn(resourceArn));
        Map<String, String> tags = new LinkedHashMap<>(resource.getTags());
        mutation.accept(tags);
        resource.setTags(tags);
        kind.store().put(key, resource);
    }

    private Map<String, String> tagsByArn(String resourceArn, String region) {
        String[] parsed = parseArn(resourceArn, region);
        if (SUBNET_GROUP_ARN_RESOURCE_TYPE.equals(parsed[0])) {
            return subnetGroups.get(storageKey(region, parsed[1].toLowerCase(Locale.ROOT)))
                    .orElseThrow(() -> notFoundForArn(resourceArn)).getTags();
        }
        return kindForArnType(parsed[0], resourceArn).store().get(storageKey(region, parsed[1]))
                .orElseThrow(() -> notFoundForArn(resourceArn)).getTags();
    }

    /**
     * Splits a DMS ARN into its resource type and resource id. DescribeReplicationSubnetGroups does
     * not return an ARN, so Terraform builds {@code arn:aws:dms:<region>:<account>:subgrp:<id>}
     * itself and tags against that; endpoints ({@code endpoint}), replication instances
     * ({@code rep}), tasks ({@code task}) and replication configs ({@code replication-config}) carry
     * the ARN DMS minted. Anything that is not such an
     * ARN names no DMS resource Floci holds, which is a ResourceNotFoundFault rather than a
     * parameter error.
     *
     * <p>An ARN naming another account or another Region is treated the same way. Tagging is not a
     * cross-account or cross-Region operation on AWS, and here it cannot be one either: storage is
     * scoped to the caller's account and keyed by the caller's Region, so honouring a foreign ARN
     * would silently reach the caller's own resource of that name instead of the one named.
     */
    private String[] parseArn(String resourceArn, String callerRegion) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw notFoundForArn(resourceArn);
        }
        String[] resource = arn.resource().split(":", 2);
        if (!"dms".equals(arn.service()) || resource.length != 2 || resource[1].isBlank()) {
            throw notFoundForArn(resourceArn);
        }
        if (!arn.accountId().isBlank() && !arn.accountId().equals(regionResolver.getAccountId())) {
            throw notFoundForArn(resourceArn);
        }
        if (arn.region() != null && !arn.region().isBlank() && !arn.region().equals(callerRegion)) {
            throw notFoundForArn(resourceArn);
        }
        return resource;
    }

    private static List<String> arnList(JsonNode request) {
        JsonNode node = request == null ? null : request.get("ResourceArnList");
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (!node.isArray()) {
            throw serialization("ResourceArnList must be a list of strings.");
        }
        return stringList(node, "ResourceArnList");
    }

    private static String requireResourceArn(JsonNode request) {
        String resourceArn = text(request, "ResourceArn");
        if (resourceArn == null || resourceArn.isBlank()) {
            throw invalidParameter("The parameter ResourceArn must be provided and must not be blank.");
        }
        return resourceArn;
    }

    private static Map<String, String> readTags(JsonNode node) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (node == null || node.isNull()) {
            return tags;
        }
        if (!node.isArray()) {
            throw serialization("Tags must be a list of Key and Value pairs.");
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                throw serialization("Tags must be a list of Key and Value pairs.");
            }
            String key = text(element, "Key");
            String value = text(element, "Value");
            if (key == null || key.isEmpty() || key.length() > 128 || isReserved(key)) {
                throw invalidParameter("Tag keys must be 1-128 characters and must not start with"
                        + " \"aws:\" or \"dms:\".");
            }
            String tagValue = value == null ? "" : value;
            if (tagValue.length() > 256 || isReserved(tagValue)) {
                throw invalidParameter("Tag values must be at most 256 characters and must not start"
                        + " with \"aws:\" or \"dms:\".");
            }
            tags.put(key, tagValue);
        }
        return tags;
    }

    private static boolean isReserved(String value) {
        return RESERVED_TAG_PREFIXES.stream().anyMatch(value::startsWith);
    }

    private static AwsException notFoundForArn(String resourceArn) {
        return new AwsException("ResourceNotFoundFault",
                "Resource " + resourceArn + " not found.", 400);
    }
}

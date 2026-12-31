package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.mwaa.MwaaRequestShapes;
import io.floci.aws.services.mwaa.MwaaService;
import io.floci.aws.services.mwaa.model.CreateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.EnvironmentStatus;
import io.floci.aws.services.mwaa.model.LoggingConfiguration;
import io.floci.aws.services.mwaa.model.ModuleLoggingConfiguration;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * CloudFormation provisioning for {@code AWS::MWAA::Environment}, through the service the Amazon MWAA API itself uses.
 * {@code Ref} is the environment's name; {@code Fn::GetAtt} gives {@code Arn}, {@code WebserverUrl} and, for one with
 * customer-managed endpoints, the endpoint services.
 *
 * <p>It does what AWS's resource handler does (aws-cloudformation-resource-providers-mwaa): a create refuses a name
 * that is taken and is through once the environment is {@code AVAILABLE}, or {@code PENDING} for the VPC endpoints the
 * same template can then create, an update sends UpdateEnvironment every
 * setting of the template, so one the template drops is left as it is, and then drives the tags the stack manages to
 * the template's, and a delete is through once the environment is gone. {@code Name}, {@code KmsKey},
 * {@code EndpointManagement} and the subnets are create-only: a new name replaces the environment, and a change to
 * another of them under the same name is refused. What UpdateEnvironment does not take in Floci fails the update.
 */
@ApplicationScoped
public class MwaaCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::MWAA::Environment";
    /** What an in-place update is about to change, for {@link #rollbackUpdate} to put back. */
    static final String SNAPSHOT_ATTR = "__FlociMwaaEnvironmentUpdateSnapshot";
    /** The keys of the tags the template gave the environment: an update removes no other. */
    static final String MANAGED_TAGS_ATTR = "__FlociMwaaEnvironmentManagedTagKeys";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String OPTIONS = "AirflowConfigurationOptions";
    private static final String NETWORK = "NetworkConfiguration";
    private static final String TEAMS = "Teams";
    /** The settings UpdateEnvironment takes, by the names the template and the API share. */
    private static final List<String> SETTINGS = List.of("ExecutionRoleArn", "AirflowVersion", "SourceBucketArn",
            "DagS3Path", "PluginsS3Path", "PluginsS3ObjectVersion", "RequirementsS3Path",
            "RequirementsS3ObjectVersion", "StartupScriptS3Path", "StartupScriptS3ObjectVersion",
            "AirflowConfigurationOptions", "EnvironmentClass", "MaxWorkers", "MinWorkers", "MaxWebservers",
            "MinWebservers", "Schedulers", "NetworkConfiguration", "LoggingConfiguration",
            "WeeklyMaintenanceWindowStart", "WebserverAccessMode", "WorkerReplacementStrategy",
            "IdentityCenterConfiguration", "Teams");
    /** The schema's read-only properties, which a user cannot set. */
    private static final List<String> READ_ONLY = List.of("Arn", "WebserverUrl", "CeleryExecutorQueue",
            "DatabaseVpcEndpointService", "WebserverVpcEndpointService");
    /** The timeouts the schema gives the handlers: 180 minutes, and 900 for an update. */
    private static final Duration TIMEOUT = Duration.ofMinutes(180);
    private static final Duration UPDATE_TIMEOUT = Duration.ofMinutes(900);
    private static final int NAME_MAX_LENGTH = 80;
    /** The states an environment takes no update in, and leaves by itself. */
    private static final Set<EnvironmentStatus> BUSY = Set.of(EnvironmentStatus.UPDATING,
            EnvironmentStatus.CREATING_SNAPSHOT, EnvironmentStatus.ROLLING_BACK, EnvironmentStatus.MAINTENANCE);

    private final MwaaService mwaaService;

    @Inject
    public MwaaCfnProvisioner(MwaaService mwaaService) {
        this.mwaaService = mwaaService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    /** An in-place update whose own undo failed keeps its snapshot, so ContinueUpdateRollback can try it again. */
    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT_ATTR);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /** The snapshot is spent only once the restore succeeded, so one that throws can be tried again. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            return true;
        }
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT_ATTR);
        if (snapshot == null) {
            return false;
        }
        restore(resource, snapshot);
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT_ATTR);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        JsonNode template = new CfnPropertyTypes.HandlerReader(ctx.engine()).read(TYPE, props);
        CfnExceptions.refuseReadOnly(template, READ_ONLY);
        String name = template.path("Name").stringValue(null);
        // A stack from before this type had a provisioner holds the dispatcher's stub, which names no environment:
        // taking over its id is a create.
        boolean stub = CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes());
        boolean replaces = ctx.changes(TYPE, props, name, r.getLogicalId(), NAME_MAX_LENGTH, false,
                UnaryOperator.identity(), stub).replaces();
        if (!ctx.isUpdate() || stub || replaces) {
            create(r, ctx, name, template);
        } else {
            updateInPlace(r, ctx, name, template);
        }
    }

    private void create(StackResource r, ProvisionContext ctx, String name, JsonNode template) {
        if (find(name).isPresent()) {
            throw CfnExceptions.alreadyExists(TYPE, name);
        }
        publish(r, mwaaService.createEnvironment(name,
                MAPPER.convertValue(checkedTemplate(template), CreateEnvironmentRequest.class)));
        recordManagedTags(r, strings(template.path("Tags")).keySet());
        CfnRollback.guarded(r, ctx, true, () -> delete(TYPE, name, ctx.region()), () -> { },
                () -> publish(r, awaitCreated(name)));
    }

    /** The template as CreateEnvironment takes it, once it meets that operation's constraints. */
    private static ObjectNode checkedTemplate(JsonNode template) {
        ObjectNode request = MAPPER.createObjectNode();
        template.properties().forEach(property -> request.set(property.getKey(), property.getValue()));
        if (template.has(OPTIONS)) {
            request.set(OPTIONS, MAPPER.valueToTree(strings(template.get(OPTIONS))));
        }
        Map<String, String> tags = strings(template.path("Tags"));
        if (tags.isEmpty()) {
            request.remove("Tags");
        } else {
            request.set("Tags", MAPPER.valueToTree(tags));
        }
        // The schema takes a map without teams, which the operation does not.
        if (request.path(TEAMS).isEmpty()) {
            request.remove(TEAMS);
        }
        MwaaRequestShapes.check("CreateEnvironment", request);
        return request;
    }

    /**
     * The update AWS's handler makes, which fails when the environment is gone. The settings and tags as they are now
     * are snapshotted first, so a later resource's failure puts them back, and so does a failure here.
     */
    private void updateInPlace(StackResource r, ProvisionContext ctx, String name, JsonNode template) {
        Environment live = find(name).orElseThrow(() -> new AwsException("NotFound",
                "Resource of type '" + TYPE + "' with identifier '" + name + "' was not found.", 404));
        String arn = live.getArn();
        // UpdateEnvironment takes no tags, so their limits are checked before anything changes.
        checkedTemplate(template);
        Map<String, String> tags = strings(template.path("Tags"));
        UpdateEnvironmentRequest request = updateRequest(live, template);
        ArrayNode managed = managedTags(r);
        r.getAttributes().put(SNAPSHOT_ATTR, snapshot(live, managed, tags.keySet()).toString());
        publish(r, live);
        CfnRollback.guarded(r, ctx, false, () -> { },
                () -> restore(r, CfnRollback.updateSnapshot(r, SNAPSHOT_ATTR)), () -> {
                    mwaaService.updateEnvironment(name, request);
                    reconcileTags(ctx.region(), arn, texts(managed), tags);
                    recordManagedTags(r, tags.keySet());
                    publish(r, awaitUpdated(name));
                });
    }

    /** Every setting of the template. */
    private static UpdateEnvironmentRequest updateRequest(Environment live, JsonNode template) {
        ObjectNode request = settings(template);
        if (request.has(OPTIONS)) {
            request.set(OPTIONS, MAPPER.valueToTree(strings(request.get(OPTIONS))));
        }
        // UpdateEnvironment takes the security groups alone, and requires them where the template need not have any.
        if (!request.path(NETWORK).has("SecurityGroupIds")) {
            request.remove(NETWORK);
        }
        changeTeams(request, live);
        request.put("Name", live.getName());
        MwaaRequestShapes.check("UpdateEnvironment", request);
        return MAPPER.convertValue(request, UpdateEnvironmentRequest.class);
    }

    /**
     * Turns the teams {@code request} is to leave the environment with into the change UpdateEnvironment takes. One
     * that names no teams at all leaves them as they are.
     */
    private static void changeTeams(ObjectNode request, Environment live) {
        JsonNode teams = request.remove(TEAMS);
        if (teams == null) {
            return;
        }
        ObjectNode change = MAPPER.createObjectNode();
        if (!teams.isEmpty()) {
            change.set("AddOrUpdate", teams);
        }
        List<String> dropped = live.getTeams() == null ? List.of()
                : live.getTeams().keySet().stream().filter(name -> !teams.has(name)).toList();
        if (!dropped.isEmpty()) {
            change.set("Remove", MAPPER.valueToTree(dropped));
        }
        if (!change.isEmpty()) {
            request.set(TEAMS, change);
        }
    }

    /** The settings, and of the tags only those the update may change: the ones the stack manages or now takes over. */
    private static ObjectNode snapshot(Environment live, ArrayNode managedTags, Set<String> newTags) {
        ObjectNode settings = settings(MAPPER.valueToTree(live));
        if (!settings.has(TEAMS)) {
            // Teams an update adds to an environment without any can be taken off again, unlike its other settings.
            settings.putObject(TEAMS);
        }
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("name", live.getName());
        snapshot.put("arn", live.getArn());
        snapshot.set("settings", settings);
        Map<String, String> tags = new LinkedHashMap<>(live.getTags() == null ? Map.of() : live.getTags());
        List<String> managed = texts(managedTags);
        tags.keySet().removeIf(key -> !managed.contains(key) && !newTags.contains(key));
        snapshot.set("tags", MAPPER.valueToTree(tags));
        snapshot.set("managedTags", managedTags);
        snapshot.set("newTags", MAPPER.valueToTree(newTags));
        return snapshot;
    }

    /**
     * Puts back what the snapshot holds. A setting the environment did not have stays as the update left it, as on
     * AWS, whose rollback is an update that sends null for it. As that update does, it fails when the environment is
     * not available afterwards, and the snapshot is then kept. The update it undoes may have failed on something else, such
     * as a tag, while the environment is still updating: that is waited for first.
     */
    private void restore(StackResource r, JsonNode snapshot) {
        String arn = JsonNodes.asText(snapshot.path("arn"));
        String name = JsonNodes.asText(snapshot.path("name"));
        Environment live = awaitNotBusy(name);
        ObjectNode settings = settings(snapshot.path("settings"));
        changeTeams(settings, live);
        mwaaService.updateEnvironment(name, MAPPER.convertValue(settings, UpdateEnvironmentRequest.class));
        reconcileTags(AwsArnUtils.parse(arn).region(), arn,
                texts(snapshot.path("newTags")), strings(snapshot.path("tags")));
        recordManagedTags(r, texts(snapshot.path("managedTags")));
        publish(r, awaitUpdated(name));
        r.getAttributes().remove(SNAPSHOT_ATTR);
    }

    private void reconcileTags(String region, String arn, List<String> managedKeys, Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired,
                dropped -> mwaaService.untagResource(region, arn, dropped),
                tags -> mwaaService.tagResource(region, arn, tags));
    }

    private static ArrayNode managedTags(StackResource r) {
        JsonNode recorded = CfnRollback.updateSnapshot(r, MANAGED_TAGS_ATTR);
        return recorded instanceof ArrayNode keys ? keys : MAPPER.createArrayNode();
    }

    private static void recordManagedTags(StackResource r, Iterable<String> keys) {
        ArrayNode recorded = MAPPER.createArrayNode();
        keys.forEach(recorded::add);
        r.getAttributes().put(MANAGED_TAGS_ATTR, recorded.toString());
    }

    /** The members of {@code source} UpdateEnvironment takes, without the ones that are null. */
    private static ObjectNode settings(JsonNode source) {
        ObjectNode settings = MAPPER.createObjectNode();
        for (String name : SETTINGS) {
            if (source.hasNonNull(name)) {
                settings.set(name, source.get(name));
            }
        }
        return settings;
    }

    /** A free-form object of the template with every value as text, as AWS's handler sends it. */
    private static Map<String, String> strings(JsonNode object) {
        Map<String, String> strings = new LinkedHashMap<>();
        object.properties().forEach(entry -> strings.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return strings;
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(item -> texts.add(JsonNodes.asText(item)));
        return texts;
    }

    private static void publish(StackResource r, Environment environment) {
        r.setPhysicalId(environment.getName());
        r.getAttributes().put("Arn", environment.getArn());
        if (environment.getWebserverUrl() != null) {
            r.getAttributes().put("WebserverUrl", environment.getWebserverUrl());
        }
        // Only an environment with customer-managed endpoints has endpoint services.
        if (environment.getDatabaseVpcEndpointService() != null) {
            r.getAttributes().put("DatabaseVpcEndpointService", environment.getDatabaseVpcEndpointService());
        } else {
            r.getAttributes().remove("DatabaseVpcEndpointService");
        }
        if (environment.getWebserverVpcEndpointService() != null) {
            r.getAttributes().put("WebserverVpcEndpointService", environment.getWebserverVpcEndpointService());
        } else {
            r.getAttributes().remove("WebserverVpcEndpointService");
        }
        LoggingConfiguration logging = environment.getLoggingConfiguration() != null
                ? environment.getLoggingConfiguration() : new LoggingConfiguration();
        publishLogGroup(r, "DagProcessingLogs", logging.getDagProcessingLogs());
        publishLogGroup(r, "SchedulerLogs", logging.getSchedulerLogs());
        publishLogGroup(r, "TaskLogs", logging.getTaskLogs());
        publishLogGroup(r, "WebserverLogs", logging.getWebserverLogs());
        publishLogGroup(r, "WorkerLogs", logging.getWorkerLogs());
    }

    /** The log group of a log type, which one that is not enabled has none of. */
    private static void publishLogGroup(StackResource r, String type, ModuleLoggingConfiguration module) {
        String attribute = "LoggingConfiguration." + type + ".CloudWatchLogGroupArn";
        if (module != null && module.getCloudWatchLogGroupArn() != null) {
            r.getAttributes().put(attribute, module.getCloudWatchLogGroupArn());
        } else {
            r.getAttributes().remove(attribute);
        }
    }

    private Optional<Environment> find(String name) {
        try {
            return Optional.of(mwaaService.getEnvironment(name));
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    private Environment awaitCreated(String name) {
        return await(name, TIMEOUT,
                Map.of(EnvironmentStatus.CREATE_FAILED, "Creation failed"));
    }

    private Environment awaitUpdated(String name) {
        return await(name, UPDATE_TIMEOUT,
                Map.of(EnvironmentStatus.UPDATE_FAILED, "Update failed.",
                        EnvironmentStatus.CREATE_FAILED, "Update failed.",
                        EnvironmentStatus.UNAVAILABLE, "Update failed, Environment unavailable."));
    }

    private Environment awaitNotBusy(String name) {
        Instant deadline = Instant.now().plus(UPDATE_TIMEOUT);
        Environment environment = mwaaService.getEnvironment(name);
        while (BUSY.contains(environment.getStatus())) {
            pause(name, environment.getStatus(), deadline);
            environment = mwaaService.getEnvironment(name);
        }
        return environment;
    }

    /**
     * The environment once it is available, or {@code PENDING} for endpoints that a later resource of the stack may
     * be. One that reaches a status of {@code failures} fails with its message. AWS's handler takes {@code PENDING}
     * for a create alone, which leaves an update of a waiting environment to run into its timeout.
     */
    private Environment await(String name, Duration timeout, Map<EnvironmentStatus, String> failures) {
        Instant deadline = Instant.now().plus(timeout);
        while (true) {
            Environment environment = mwaaService.getEnvironment(name);
            EnvironmentStatus status = environment.getStatus();
            if (status == EnvironmentStatus.AVAILABLE || status == EnvironmentStatus.PENDING) {
                return environment;
            }
            if (failures.containsKey(status)) {
                throw new AwsException("NotStabilized", failures.get(status), 400);
            }
            pause(name, status, deadline);
        }
    }

    /** One wait between two looks at the environment, which fails once {@code deadline} is past. */
    private static void pause(String name, EnvironmentStatus status, Instant deadline) {
        if (Instant.now().isAfter(deadline)) {
            throw new AwsException("NotStabilized", "Resource of type '" + TYPE + "' with identifier '" + name
                    + "' did not stabilize: it is still " + status + ".", 400);
        }
        try {
            Thread.sleep(200);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted waiting for MWAA environment " + name, e);
        }
    }

    /** Deletes the environment and waits until it is gone, as one still starting is deleted once that is through. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete("MWAA environment", physicalId, () -> {
            mwaaService.deleteEnvironment(physicalId);
            Instant deadline = Instant.now().plus(TIMEOUT);
            Optional<Environment> left = find(physicalId);
            while (left.isPresent()) {
                pause(physicalId, left.get().getStatus(), deadline);
                left = find(physicalId);
            }
        }, "ResourceNotFoundException");
    }
}

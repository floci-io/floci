package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.Gen3Integrations;
import io.floci.aws.services.amplifygen3.Gen3NetworkConnectors;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Provisions the network connectors, integrations and integration connections of Amplify Gen 3. {@code Ref} is the ARN
 * of the first two and the ID of a connection, which has nothing to update.
 */
@ApplicationScoped
public class AmplifyGen3ConnectCfnProvisioner implements CfnResourceProvisioner {

    private static final String CONNECTOR = "AWS::AmplifyGen3::NetworkConnector";
    private static final String INTEGRATION = "AWS::AmplifyGen3::IntegrationConfiguration";
    private static final String CONNECTION = "AWS::AmplifyGen3::IntegrationConnection";
    private static final Map<String, List<String>> READ_ONLY = Map.of(
            CONNECTOR, List.of("NetworkConnectorArn", "CreatedAt"),
            INTEGRATION, List.of("IntegrationArn", "CreatedAt"),
            CONNECTION, List.of("ConnectionId", "IntegrationName", "CreatedAt"));
    private static final String SNAPSHOT = CfnRollback.AMPLIFY_GEN3_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AmplifyGen3Service gen3;
    private final Gen3NetworkConnectors connectors;
    private final Gen3Integrations integrations;
    private final EmulatorConfig config;

    @Inject
    public AmplifyGen3ConnectCfnProvisioner(AmplifyGen3Service gen3, Gen3NetworkConnectors connectors,
                                            Gen3Integrations integrations, EmulatorConfig config) {
        this.gen3 = gen3;
        this.connectors = connectors;
        this.integrations = integrations;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return READ_ONLY.keySet();
    }

    @Override
    public boolean serviceDisabled() {
        return !config.services().amplifygen3().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.amplifygen3.enabled";
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        // A snapshot describes the update in flight; one an earlier update left behind is stale.
        r.getAttributes().remove(SNAPSHOT);
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(r);
        }
        String type = r.getResourceType();
        CfnExceptions.refuseReadOnly(props, READ_ONLY.get(type));
        ObjectNode given = (ObjectNode) CfnPropertyTypes.readValidated(type, props, ctx.engine());
        Map<String, String> tags = AmplifyGen3CfnProvisioner.tags(given.path("Tags"));
        ObjectNode body = request(given);
        // A stack from before these types had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(type, props).requiresReplacement()) {
            updateInPlace(r, ctx, body, tags);
            return;
        }
        if (CONNECTION.equals(type)) {
            Gen3IntegrationConnection connection = AmplifyGen3CfnProvisioner.handled(type,
                    JsonNodes.asText(body.get("IntegrationArn")), () -> integrations.connect(body, ctx.region()));
            describe(r, connection);
            return;
        }
        String name = JsonNodes.asText(body.get(CONNECTOR.equals(type) ? "NetworkConnectorName" : "IntegrationName"));
        // The old resource still has the name while the new one is created.
        if (ctx.isUpdate() && named(ctx.priorPhysicalId()).filter(prior -> prior.resourceId().equals(name))
                .isPresent()) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        body.set("Tags", MAPPER.valueToTree(tags));
        AmplifyGen3CfnProvisioner.handled(type, name, () -> {
            if (CONNECTOR.equals(type)) {
                settled(r, connectors.create(body, ctx.region()));
            } else {
                describe(r, integrations.create(body, ctx.region()));
            }
            return name;
        });
    }

    /** The members of the API's requests, which have the names of the properties. */
    private static ObjectNode request(ObjectNode given) {
        ObjectNode request = MAPPER.createObjectNode();
        for (String member : List.of("NetworkConnectorName", "SubnetIds", "SecurityGroupIds",
                "NetworkConnectorRoleArn", "IntegrationName", "IntegrationTypeId", "ResourceConfiguration",
                "EnvironmentVariables", "IntegrationArn", "EnvironmentArn")) {
            if (given.has(member)) {
                request.set(member, given.get(member));
            }
        }
        return request;
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode body, Map<String, String> tags) {
        String type = r.getResourceType();
        String id = ctx.priorPhysicalId();
        r.setPhysicalId(id);
        if (CONNECTION.equals(type)) {
            describe(r, AmplifyGen3CfnProvisioner.handled(type, id,
                    () -> integrations.getConnection(id, ctx.region())));
            return;
        }
        AwsArnUtils.Arn named = AwsArnUtils.parse(id);
        String name = named.resourceId();
        Object before = AmplifyGen3CfnProvisioner.handled(type, id, () -> CONNECTOR.equals(type)
                ? connectors.get(name, named.region()) : integrations.get(name, named.region()));
        r.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(before).toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                () -> AmplifyGen3CfnProvisioner.handled(type, id, () -> {
                    if (before instanceof Gen3Integration integration) {
                        describe(r, integrations.update(name, withDropped(integration, body), named.region()));
                    } else {
                        settled(r, connectors.update(name, body, named.region()));
                    }
                    CfnRollback.reconcileTags(gen3.listTags(named.region(), id).keySet(), tags,
                            dropped -> gen3.untagResource(named.region(), id, dropped),
                            wanted -> gen3.tagResource(named.region(), id, wanted));
                    return id;
                }));
    }

    /** {@code body} with an end to the variables and names the template no longer has, which would stay otherwise. */
    private static ObjectNode withDropped(Gen3Integration before, ObjectNode body) {
        ObjectNode request = body.deepCopy();
        ArrayNode variables = request.withArray("EnvironmentVariables");
        ArrayNode removed = MAPPER.createArrayNode();
        before.variables().forEach((key, variable) -> {
            ObjectNode wanted = null;
            for (JsonNode given : variables) {
                if (key.equals(JsonNodes.asText(given.get("Key")))) {
                    wanted = given.asObject();
                }
            }
            if (wanted == null && (before.resource() == null || before.resource().has("Custom"))) {
                removed.add(key);
            } else if (variable.override() != null && (wanted == null || !wanted.has("KeyOverride"))) {
                (wanted == null ? variables.addObject().put("Key", key) : wanted).put("KeyOverride", key);
            }
        });
        if (!removed.isEmpty()) {
            request.set("RemoveEnvironmentVariableKeys", removed);
        }
        return request;
    }

    /** Describes a connector that was created or changed, and fails the resource when that failed. */
    private static void settled(StackResource r, Gen3NetworkConnector connector) {
        describe(r, connector);
        if (connector.failure() != null) {
            throw new AwsException("NotStabilized", connector.failure(), 400);
        }
    }

    private static void describe(StackResource r, Gen3NetworkConnector connector) {
        r.setPhysicalId(connector.arn());
        r.getAttributes().put("NetworkConnectorArn", connector.arn());
        r.getAttributes().put("CreatedAt", AmplifyGen3CfnProvisioner.dateTime(connector.createdAt()));
    }

    private static void describe(StackResource r, Gen3Integration integration) {
        r.setPhysicalId(integration.arn());
        r.getAttributes().put("IntegrationArn", integration.arn());
        r.getAttributes().put("CreatedAt", AmplifyGen3CfnProvisioner.dateTime(integration.createdAt()));
    }

    private static void describe(StackResource r, Gen3IntegrationConnection connection) {
        r.setPhysicalId(connection.id());
        r.getAttributes().put("ConnectionId", connection.id());
        r.getAttributes().put("IntegrationName", connection.integrationName());
        r.getAttributes().put("CreatedAt", AmplifyGen3CfnProvisioner.dateTime(connection.createdAt()));
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CONNECTION.equals(resourceType)) {
            CfnDeletes.safeDelete(resourceType, physicalId, () -> integrations.disconnect(physicalId, region),
                    "ResourceNotFoundException");
            return;
        }
        named(physicalId).ifPresent(named -> CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (CONNECTOR.equals(resourceType)) {
                connectors.delete(named.resourceId(), named.region());
            } else {
                integrations.delete(named.resourceId(), named.region());
            }
        }, "ResourceNotFoundException"));
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(SNAPSHOT);
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
        CfnRollback.carryFailedUndoSnapshot(previous, attempted, SNAPSHOT);
    }

    /** With neither a replacement nor a snapshot the update failed before it changed anything. */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (!ReplacementCleanup.rollback(resource, this::delete)) {
            restoreSnapshot(resource);
        }
        return true;
    }

    /** The snapshot is spent only once it was written back, so that a restore that fails can be tried again. */
    private void restoreSnapshot(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, SNAPSHOT);
        if (snapshot == null) {
            return;
        }
        try {
            if (CONNECTOR.equals(resource.getResourceType())) {
                connectors.restore(MAPPER.treeToValue(snapshot, Gen3NetworkConnector.class));
            } else {
                integrations.restore(MAPPER.treeToValue(snapshot, Gen3Integration.class));
            }
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Amplify Gen 3 update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(SNAPSHOT);
    }

    /** What {@code physicalId} names. Empty for one that is no ARN of the service, which names nothing. */
    private static Optional<AwsArnUtils.Arn> named(String physicalId) {
        return AwsArnUtils.isArnFor(physicalId, "amplifygen3") ? Optional.of(AwsArnUtils.parse(physicalId))
                : Optional.empty();
    }
}

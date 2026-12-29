package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.amplifygen3.AmplifyGen3Service;
import io.floci.aws.services.amplifygen3.Gen3Domains;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Named;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Provisions {@code AWS::AmplifyGen3::DomainAssociation}, whose {@code Ref} is its ARN. The stack does not wait until
 * the domain is active, as that can take DNS records the caller has yet to add. An update changes the routing and the
 * tags, and every other property makes a new domain.
 */
@ApplicationScoped
public class AmplifyGen3DomainCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::AmplifyGen3::DomainAssociation";
    private static final String SNAPSHOT = CfnRollback.AMPLIFY_GEN3_UPDATE_SNAPSHOT_ATTR;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final Gen3Domains domains;
    private final AmplifyGen3Service gen3;
    private final EmulatorConfig config;

    @Inject
    public AmplifyGen3DomainCfnProvisioner(Gen3Domains domains, AmplifyGen3Service gen3, EmulatorConfig config) {
        this.domains = domains;
        this.gen3 = gen3;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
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
        CfnExceptions.refuseReadOnly(props, List.of("DomainAssociationArn", "CreatedAt"));
        ObjectNode body = (ObjectNode) CfnPropertyTypes.readValidated(TYPE, props, ctx.engine());
        Map<String, String> tags = AmplifyGen3CfnProvisioner.tags(body.path("Tags"));
        ObjectNode request = MAPPER.createObjectNode();
        ObjectNode routing = request.putObject("Routing");
        body.get("Routing").properties().forEach(kind ->
                routing.set("Alias".equals(kind.getKey()) ? "alias" : "redirect", kind.getValue()));
        // A stack from before this type had a provisioner holds a stub here, which names nothing.
        if (ctx.isUpdate() && !CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), r.getAttributes())
                && !ctx.changes(TYPE, props).requiresReplacement()) {
            updateInPlace(r, ctx, request, tags);
            return;
        }
        String app = JsonNodes.asText(body.get("AppName"));
        String name = JsonNodes.asText(body.get("DomainName"));
        String region = ctx.region();
        // The domain is one host name, which the old resource still has while the new one is created.
        if (ctx.isUpdate() && Named.find(ctx.priorPhysicalId()).filter(prior -> prior.domain().equals(name))
                .isPresent()) {
            throw CfnExceptions.customNamedReplacement(name);
        }
        request.put("DomainName", name).set("DnsManagementType", body.get("DnsManagementType"));
        request.set("Tags", MAPPER.valueToTree(tags));
        Gen3Domain created = AmplifyGen3CfnProvisioner.handled(TYPE, name, () -> domains.create(app, request, region));
        r.setPhysicalId(created.arn());
        describe(r, created);
    }

    private void updateInPlace(StackResource r, ProvisionContext ctx, ObjectNode request, Map<String, String> tags) {
        String arn = ctx.priorPhysicalId();
        Named named = named(arn);
        Gen3Domain before = AmplifyGen3CfnProvisioner.handled(TYPE, arn,
                () -> domains.get(named.app(), named.domain(), named.region()));
        r.setPhysicalId(arn);
        r.getAttributes().put(SNAPSHOT, MAPPER.valueToTree(before).toString());
        CfnRollback.guarded(r, ctx, false, () -> { }, () -> restoreSnapshot(r),
                () -> AmplifyGen3CfnProvisioner.handled(TYPE, arn, () -> {
                    describe(r, domains.update(named.app(), named.domain(), request, named.region()));
                    CfnRollback.reconcileTags(gen3.listTags(named.region(), arn).keySet(), tags,
                            dropped -> gen3.untagResource(named.region(), arn, dropped),
                            wanted -> gen3.tagResource(named.region(), arn, wanted));
                    return arn;
                }));
    }

    private static void describe(StackResource r, Gen3Domain domain) {
        r.getAttributes().put("DomainAssociationArn", domain.arn());
        r.getAttributes().put("CreatedAt", AmplifyGen3CfnProvisioner.dateTime(domain.createdAt()));
    }

    @Override
    public void delete(StackResource resource, String region) {
        if (!CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            delete(resource.getResourceType(), resource.getPhysicalId(), region);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        Named.find(physicalId).ifPresent(named -> CfnDeletes.safeDelete(resourceType, physicalId,
                () -> domains.delete(named.app(), named.domain(), named.region()), "ResourceNotFoundException"));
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
            domains.restore(MAPPER.treeToValue(snapshot, Gen3Domain.class));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the Amplify Gen 3 domain update snapshot for "
                    + resource.getLogicalId(), e);
        }
        resource.getAttributes().remove(SNAPSHOT);
    }

    private static Named named(String arn) {
        return Named.find(arn).orElseThrow(() ->
                new IllegalStateException(arn + " is not the ARN of an Amplify Gen 3 domain"));
    }
}

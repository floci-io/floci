package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Sleeper;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ec2.Ec2LaunchTemplateInputs;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2Service.InstanceBlockDeviceMappingChange;
import io.floci.aws.services.ec2.model.GroupIdentifier;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Reservation;
import io.floci.aws.services.ec2.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/**
 * CloudFormation provisioning for {@code AWS::EC2::Instance}. It delegates to {@link Ec2Service} so
 * the instance really launches, and sets the physical id to the real instance id so Ref and exports
 * resolve to a real {@code i-} id rather than a stub.
 */
@ApplicationScoped
public class Ec2InstanceCfnProvisioner implements CfnResourceProvisioner {

    private static final String INSTANCE = "AWS::EC2::Instance";

    // Declared values of createOnly properties, recorded so a later update compares against what
    // the template declared rather than what the instance carries: the launch does not apply
    // AvailabilityZone, and an instance a stack launched before PrivateIpAddress was applied holds
    // an auto-assigned address. The __Floci prefix keeps them off the published Fn::GetAtt attributes.
    private static final String DECLARED_PRIVATE_IP_ATTR = "__FlociDeclaredPrivateIpAddress";
    private static final String DECLARED_AZ_ATTR = "__FlociDeclaredAvailabilityZone";
    // The instance profile declared last time, the instance's own or its launch template's, so an
    // update that drops it can be told from one that never declared one (the profile may have been
    // associated outside the stack).
    private static final String DECLARED_IAM_PROFILE_ATTR = "__FlociDeclaredIamInstanceProfile";
    // The MetadataOptions members declared last time, the instance's own or its launch template's, so
    // an update can return the ones it no longer declares to their launch defaults.
    private static final String DECLARED_METADATA_OPTIONS_ATTR = "__FlociDeclaredMetadataOptions";
    // A launch template version can disappear or move ($Latest) before the next stack update.
    private static final String DECLARED_MAPPINGS_ATTR = "__FlociDeclaredBlockDeviceMappings";
    // The tag keys the last deployment wrote, as Ec2Tags.recordKeys records them, so an update
    // removes only those and keeps a tag added outside the stack.
    static final String DECLARED_TAG_KEYS_ATTR = "__FlociDeclaredTagKeys";
    // The __FlociDeclared records as they stood before a replacing update, for rollbackUpdate to put
    // back with the instance it restores; ReplacementCleanup leaves __Floci attributes alone.
    private static final String PRIOR_DECLARATIONS_ATTR = "__FlociPriorDeclarations";
    // For rollbackUpdate, save the region, __FlociDeclared records and prior values of changed
    // MetadataOptions, instance profile and DeleteOnTermination attachment flags by volume ID.
    // Also record changes with no rollback here (type, groups, user data, tags).
    private static final String PRIOR_IN_PLACE_ATTR = "__FlociPriorInPlaceUpdate";
    // Set while an update owes the instance a start: it has stopped it and not started it again. Holds
    // the region, and the launch time and user data the instance had. A retry starts the instance, and
    // rollbackUpdate does with that user data. Another launch time shows that the instance has been
    // started since, so a stop after it was its user's.
    private static final String OWED_START_ATTR = "__FlociOwedStart";
    private static final String DECLARED_PREFIX = "__FlociDeclared";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final Duration SETTLE_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration SETTLE_POLL = Duration.ofMillis(250);

    private final Ec2Service ec2Service;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;

    @Inject
    public Ec2InstanceCfnProvisioner(Ec2Service ec2Service) {
        this(ec2Service, System::nanoTime, Thread::sleep);
    }

    Ec2InstanceCfnProvisioner(Ec2Service ec2Service, LongSupplier nanoTime, Sleeper sleeper) {
        this.ec2Service = ec2Service;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(INSTANCE);
    }

    /**
     * {@link #canUpdateMappings} keeps the instance for a changed DeleteOnTermination and replaces it for
     * the rest. The registry schema lists the property under {@code conditionalCreateOnlyProperties}.
     */
    @Override
    public Set<String> conditionallyReplacingProperties(String resourceType) {
        return Set.of("BlockDeviceMappings");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> desiredTags = ctx.resolveTags(props, "Tags");
        List<Tag> tags = Ec2Tags.validatedTags(desiredTags);
        Map<String, String> attributesBefore = new HashMap<>(r.getAttributes());
        CloudFormationTemplateEngine engine = ctx.engine();
        String region = ctx.region();
        String imageId = ctx.resolveOptional(props, "ImageId");
        String instanceType = ctx.resolveOptional(props, "InstanceType");
        String keyName = ctx.resolveOptional(props, "KeyName");

        // An instance may reference a LaunchTemplate for its config; fields the
        // properties don't set resolve from the template's data, as on AWS.
        LaunchTemplateData ltData = launchTemplate(props, engine, region);
        if (ltData != null) {
            if (imageId == null || imageId.isBlank()) {
                imageId = ltData.getImageId();
            }
            if (instanceType == null || instanceType.isBlank()) {
                instanceType = ltData.getInstanceType();
            }
            if (keyName == null || keyName.isBlank()) {
                keyName = ltData.getKeyName();
            }
        }
        // The instance's own MetadataOptions win member by member over its template's, as
        // RunInstances merges a request over the launch template it names.
        LaunchTemplateData.MetadataOptions metadataOptions = Ec2CfnMetadataOptions.over(
                ltData != null ? ltData.getMetadataOptions() : null,
                props != null ? Ec2CfnMetadataOptions.read("MetadataOptions", props.get("MetadataOptions"),
                        Ec2CfnMetadataOptions.INSTANCE_SHAPE, engine) : null);
        // Checked before anything changes: a reused instance gets its options last, after its
        // type, groups, user data, profile and tags, so a bad value found there would leave it half
        // updated.
        Ec2Service.validateMetadataOptions(metadataOptions);
        if (instanceType == null || instanceType.isBlank()) {
            instanceType = "t3.micro";
        }
        String subnetId = ctx.resolveOptional(props, "SubnetId");
        List<String> securityGroupIds = ctx.resolveStringList(props, "SecurityGroupIds");
        String privateIpAddress = ctx.resolveOptional(props, "PrivateIpAddress");
        String availabilityZone = ctx.resolveOptional(props, "AvailabilityZone");
        String userData = ctx.resolveOptional(props, "UserData");
        // The property names a profile; it is resolved to the ARN here, at provision time, as the
        // RunInstances handler resolves IamInstanceProfile.Name, so an unknown name fails the resource.
        // Without it the launch template's profile applies, as RunInstances falls back to the
        // template's when the request names none.
        String iamInstanceProfileArn = resolveIamInstanceProfileArn(ctx.resolveOptional(props, "IamInstanceProfile"));
        if (iamInstanceProfileArn == null) {
            iamInstanceProfileArn = ec2Service.iamInstanceProfileArn(ltData);
        }

        List<LaunchTemplateData.BlockDeviceMapping> mappings = blockDeviceMappings(props, engine, ltData);
        // Except for DeleteOnTermination, changing a mapping requires a new instance. A changed
        // ImageId, SubnetId or KeyName replaces it (compared against the instance, which carries
        // them), as does a changed PrivateIpAddress or AvailabilityZone (compared against the value
        // declared last time, see DECLARED_PRIVATE_IP_ATTR). A mutable-only change (tags, and the
        // like) reuses it. Launching unconditionally would leak the prior instance every update. A
        // changed LaunchTemplate reuses it too, where AWS replaces the instance: the change-set
        // preview and the template's own versioning would have to agree on that property first.
        // Changes to the image, key or mappings it supplies follow the same rules as direct inputs.
        Instance prior = ctx.isUpdate() ? findInstance(region, ctx.priorPhysicalId()) : null;
        List<InstanceBlockDeviceMappingChange> mappingChanges = new ArrayList<>();
        if (prior != null && !createOnlyChanged(prior, imageId, subnetId, keyName)
                && !declaredCreateOnlyChanged(attributesBefore, privateIpAddress, availabilityZone)
                && canUpdateMappings(ctx, prior, attributesBefore.get(DECLARED_MAPPINGS_ATTR), mappings, mappingChanges)) {
            // A reused instance still has its mutable properties reconciled to the template rather
            // than left at their prior values; re-read it so the published attributes reflect them.
            LaunchTemplateData.MetadataOptions metadataOptionsToApply = Ec2CfnMetadataOptions.toApply(
                    Ec2CfnMetadataOptions.parseDeclaredMembers(attributesBefore.get(DECLARED_METADATA_OPTIONS_ATTR)),
                    metadataOptions);
            LaunchTemplateData.MetadataOptions optionsBefore = prior.effectiveMetadataOptions();
            boolean metadataOptionsChange = metadataOptionsToApply != null
                    && Ec2CfnMetadataOptions.changes(optionsBefore, metadataOptionsToApply);
            boolean otherChange = reconcileMutableProperties(r, region, prior, instanceType, securityGroupIds,
                    userData, ctx.changes(INSTANCE, props).dropped().contains("UserData"));
            boolean tagsChanged = Ec2Tags.reconcileOwned(ec2Service, region, prior.getInstanceId(),
                    Ec2Tags.ownedKeys(r, DECLARED_TAG_KEYS_ATTR, ctx), desiredTags);
            Map<String, Boolean> flagsBefore = new HashMap<>();
            String profileBefore = prior.getIamInstanceProfileArn();
            boolean profileChange;
            try {
                // A failed provision loses its rollback record. Keep each previous flag as we
                // go in case a later volume has been detached or the profile change fails.
                for (InstanceBlockDeviceMappingChange change : mappingChanges) {
                    flagsBefore.putAll(ec2Service.modifyInstanceBlockDeviceMappings(
                            region, prior.getInstanceId(), List.of(change)));
                }
                profileChange = reconcileIamInstanceProfile(region, prior, iamInstanceProfileArn,
                        attributesBefore.get(DECLARED_IAM_PROFILE_ATTR));
            } catch (RuntimeException failure) {
                restoreMappings(region, prior.getInstanceId(), flagsBefore);
                throw failure;
            }
            // Saved on every update that keeps the instance, also one that changes no EC2 setting but
            // only what is declared, so a rollback can always put the declarations back.
            r.getAttributes().put(PRIOR_IN_PLACE_ATTR, priorInPlaceUpdate(region,
                    metadataOptionsChange ? optionsBefore : null, profileChange, profileBefore, flagsBefore,
                    attributesBefore, otherChange || tagsChanged));
            if (metadataOptionsChange) {
                // The last change the step makes: when an earlier one fails, the engine restores the
                // resource as it was, without the record saved above, so the options must not have
                // changed yet.
                ec2Service.modifyInstanceMetadataOptions(region, prior.getInstanceId(), metadataOptionsToApply);
            }
            Instance reconciled = findInstance(region, prior.getInstanceId());
            Instance current = reconciled != null ? reconciled : prior;
            r.setPhysicalId(current.getInstanceId());
            publishInstanceAttributes(r, current);
            storeDeclaredCreateOnly(r, privateIpAddress, availabilityZone);
            putOrRemove(r, DECLARED_MAPPINGS_ATTR, ltData == null ? null : MAPPER.writeValueAsString(mappings));
            putOrRemove(r, DECLARED_IAM_PROFILE_ATTR, iamInstanceProfileArn);
            putOrRemove(r, DECLARED_METADATA_OPTIONS_ATTR, Ec2CfnMetadataOptions.declaredMembers(metadataOptions));
            Ec2Tags.recordKeys(r, DECLARED_TAG_KEYS_ATTR, desiredTags);
            return;
        }

        JsonNode interfaces = props == null ? null : engine.resolvePropertyShape(props.get("NetworkInterfaces"));
        boolean suppliedInterfaces = interfaces != null && interfaces.isArray() && !interfaces.isEmpty();
        JsonNode primary = suppliedInterfaces ? primaryNetworkInterface(interfaces, ctx) : null;
        // As in RunInstances, supplying interfaces replaces the template's placement.
        LaunchTemplateData.NetworkInterface templatePrimary = suppliedInterfaces || ltData == null
                ? null : ltData.primaryNetworkInterface();
        Ec2LaunchTemplateInputs.validateInstancePlacement(subnetId, privateIpAddress,
                suppliedInterfaces || ltData != null && !ltData.getNetworkInterfaces().isEmpty());
        String launchIp = templatePrimary == null ? ctx.resolveOptionalWritten(primary, "PrivateIpAddress")
                : templatePrimary.getPrivateIpAddress();
        String networkInterfaceId = templatePrimary == null ? ctx.resolveOptionalWritten(primary, "NetworkInterfaceId")
                : templatePrimary.getNetworkInterfaceId();
        // A new interface conflicts only when the instance declares it: SecurityGroupIds override the template's groups.
        List<String> interfaceGroups = ctx.resolveStringList(primary, "GroupSet");
        Ec2LaunchTemplateInputs.validateInstanceGroups(!securityGroupIds.isEmpty(),
                suppliedInterfaces || networkInterfaceId != null && !networkInterfaceId.isBlank());
        Boolean deleteOnTermination = templatePrimary == null ? ctx.resolveOptionalBoolean(primary, "DeleteOnTermination")
                : templatePrimary.getDeleteOnTermination();
        Ec2LaunchTemplateInputs.validateInterfaceDeletion(networkInterfaceId, deleteOnTermination);
        if (subnetId == null) {
            subnetId = templatePrimary == null ? ctx.resolveOptional(primary, "SubnetId") : templatePrimary.getSubnetId();
        }
        if (securityGroupIds.isEmpty()) {
            securityGroupIds = interfaceGroups.isEmpty() && ltData != null
                    ? ltData.effectiveSecurityGroupIds() : interfaceGroups;
        }
        String assocRaw = ctx.resolveOptional(primary, "AssociatePublicIpAddress");
        Boolean associatePublicIp = templatePrimary == null ? null : templatePrimary.getAssociatePublicIpAddress();
        if (assocRaw != null && !assocRaw.isBlank()) {
            associatePublicIp = Boolean.parseBoolean(assocRaw);
        }

        r.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        r.getAttributes().remove(OWED_START_ATTR);
        if (ctx.isUpdate()) {
            r.getAttributes().put(PRIOR_DECLARATIONS_ATTR, declarations(attributesBefore));
        }
        // The options a template cannot set keep the defaults the shorter runInstances overloads
        // give them. A replacement that keeps its PrivateIpAddress fails with InvalidIPAddress.InUse
        // while the prior instance still holds it, as on AWS, which creates the replacement first.
        String encodedUserData = userData == null ? null
                : Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
        Reservation reservation = ec2Service.runInstances(region, imageId, instanceType, 1, 1, keyName,
                securityGroupIds, subnetId, null, tags, userData, iamInstanceProfileArn,
                associatePublicIp, networkInterfaceId, 0, null, metadataOptions, null, encodedUserData, false, null, null,
                mappings, false, launchIp != null ? launchIp : privateIpAddress);
        Instance instance = reservation.getInstances().get(0);
        r.setPhysicalId(instance.getInstanceId());
        r.getAttributes().put("InstanceId", instance.getInstanceId());
        r.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
        ec2Service.awaitContainerLaunch(instance);
        r.getAttributes().remove(CfnRollback.ROLLBACK_OWNED_ATTR);
        // Re-read once the launch settles, as CloudFormation's own stabilization does, so the
        // published State is the settled instance's rather than the pending one RunInstances returned.
        Instance launched = findInstance(region, instance.getInstanceId());
        publishInstanceAttributes(r, launched != null ? launched : instance);
        storeDeclaredCreateOnly(r, privateIpAddress, availabilityZone);
        putOrRemove(r, DECLARED_MAPPINGS_ATTR, ltData == null ? null : MAPPER.writeValueAsString(mappings));
        putOrRemove(r, DECLARED_IAM_PROFILE_ATTR, iamInstanceProfileArn);
        putOrRemove(r, DECLARED_METADATA_OPTIONS_ATTR, Ec2CfnMetadataOptions.declaredMembers(metadataOptions));
        Ec2Tags.recordKeys(r, DECLARED_TAG_KEYS_ATTR, desiredTags);
    }

    private LaunchTemplateData launchTemplate(JsonNode props, CloudFormationTemplateEngine engine, String region) {
        JsonNode ltRef = props != null ? engine.resolveNode(props.get("LaunchTemplate")) : null;
        String ltId = ltRef != null ? JsonNodes.asText(ltRef.path("LaunchTemplateId"), null) : null;
        String ltName = ltRef != null ? JsonNodes.asText(ltRef.path("LaunchTemplateName"), null) : null;
        // Only look one up when the property actually names a template. An Fn::If that selects
        // AWS::NoValue resolves to an empty node here, which on AWS means the property is absent
        // (launch without a template), so it must not turn into an InvalidLaunchTemplateId.NotFound.
        if (ltRef != null && ltRef.isObject() && (ltId != null || ltName != null)) {
            // A LaunchTemplate the stack references but that does not resolve is a real error, as on
            // AWS: let it fail the resource rather than silently launching with default config.
            return ec2Service.resolveLaunchTemplateData(region, ltId, ltName,
                    JsonNodes.asText(ltRef.path("Version"), null), false);
        }
        return null;
    }

    private static List<LaunchTemplateData.BlockDeviceMapping> blockDeviceMappings(
            JsonNode props, CloudFormationTemplateEngine engine, LaunchTemplateData template) {
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(engine);
        JsonNode mappings = types.readProperty(INSTANCE, props, "BlockDeviceMappings");
        types.finish();
        if (mappings == null && template == null) {
            return null;
        }
        List<LaunchTemplateData.BlockDeviceMapping> devices = new ArrayList<>();
        if (mappings != null) {
            for (JsonNode mapping : mappings) {
                ObjectNode device = (ObjectNode) ApiShapeConverter.convert(mapping, ApiShapeConverter.OMIT_NULL_PROPERTIES);
                if (device.has("noDevice")) {
                    // CloudFormation uses an empty map for the empty string EC2 expects.
                    device.put("noDevice", "");
                }
                devices.add(MAPPER.treeToValue(device, LaunchTemplateData.BlockDeviceMapping.class));
            }
        }
        return Ec2LaunchTemplateInputs.launchMappings(template, devices);
    }

    private boolean canUpdateMappings(ProvisionContext ctx, Instance instance, String saved,
                                      List<LaunchTemplateData.BlockDeviceMapping> mappings,
                                      List<InstanceBlockDeviceMappingChange> changes) {
        List<LaunchTemplateData.BlockDeviceMapping> before = saved == null
                ? blockDeviceMappings(ctx.priorProperties(), ctx.priorEngine(), ctx.previouslyDeclared("LaunchTemplate")
                        ? launchTemplate(ctx.priorProperties(), ctx.priorEngine(), ctx.region()) : null)
                : List.of(MAPPER.readValue(saved, LaunchTemplateData.BlockDeviceMapping[].class));
        if ((before == null || before.isEmpty()) && (mappings == null || mappings.isEmpty())) {
            return true;
        }
        List<LaunchTemplateData.BlockDeviceMapping> prior = ec2Service.instanceMappings(ctx.region(), instance, before);
        List<LaunchTemplateData.BlockDeviceMapping> desired = ec2Service.instanceMappings(ctx.region(), instance, mappings);
        Map<String, JsonNode> previous = new HashMap<>();
        for (LaunchTemplateData.BlockDeviceMapping mapping : prior) {
            previous.put(mapping.getDeviceName(), MAPPER.valueToTree(mapping));
        }
        for (LaunchTemplateData.BlockDeviceMapping mapping : Ec2Service.spelledAs(prior, desired)) {
            String device = mapping.getDeviceName();
            JsonNode old = previous.remove(device);
            if (old == null) {
                return false;
            }
            JsonNode current = MAPPER.valueToTree(mapping);
            if (old.equals(current)) {
                continue;
            }
            if (!(old.get("ebs") instanceof ObjectNode was) || !(current.get("ebs") instanceof ObjectNode now)) {
                return false;
            }
            boolean delete = JsonNodes.asBoolean(now.path("deleteOnTermination"), true);
            boolean deletedBefore = JsonNodes.asBoolean(was.path("deleteOnTermination"), true);
            now.remove("deleteOnTermination");
            was.remove("deleteOnTermination");
            if (!old.equals(current)) {
                return false;
            }
            if (delete != deletedBefore) {
                changes.add(new InstanceBlockDeviceMappingChange(device, null, delete));
            }
        }
        return previous.isEmpty();
    }

    private void restoreMappings(String region, String id, Map<String, Boolean> flags) {
        if (!flags.isEmpty()) {
            ec2Service.modifyInstanceBlockDeviceMappings(region, id, flags.entrySet().stream()
                    .map(e -> new InstanceBlockDeviceMappingChange(null, e.getKey(), e.getValue())).toList());
        }
    }

    private Instance findInstance(String region, String instanceId) {
        List<Reservation> reservations = CfnLookups.findOrNull("EC2 instance", instanceId,
                () -> ec2Service.describeInstances(region, List.of(instanceId), null), "InvalidInstanceID.NotFound");
        if (reservations == null) {
            // The prior instance was terminated out of band; treat it as gone so the update
            // creates a fresh one instead of failing outright, the same way delete() tolerates it.
            return null;
        }
        for (Reservation reservation : reservations) {
            for (Instance instance : reservation.getInstances()) {
                if (instanceId.equals(instance.getInstanceId()) && !isTerminated(instance)) {
                    return instance;
                }
            }
        }
        return null;
    }

    // A terminated instance lingers in the store, so reusing it would point Ref at a dead instance.
    private static boolean isTerminated(Instance instance) {
        InstanceState state = instance.getState();
        String name = state == null ? null : state.getName();
        return "terminated".equals(name) || "shutting-down".equals(name);
    }

    private static boolean createOnlyChanged(Instance prior, String imageId, String subnetId, String keyName) {
        return changed(imageId, prior.getImageId())
                || changed(subnetId, prior.getSubnetId())
                || changed(keyName, prior.getKeyName());
    }

    /** A property forces replacement only when the template declares a value that differs. */
    private static boolean changed(String declared, String actual) {
        return declared != null && !declared.equals(actual);
    }

    private static JsonNode primaryNetworkInterface(JsonNode interfaces, ProvisionContext ctx) {
        for (JsonNode entry : interfaces) {
            JsonNode networkInterface = ctx.engine().resolvePropertyShape(entry);
            Integer index = ctx.resolveOptionalInt(networkInterface, "DeviceIndex");
            if (Integer.valueOf(0).equals(index) || (index == null && interfaces.size() == 1)) {
                return networkInterface;
            }
        }
        return null;
    }

    /**
     * Applies the mutable properties CloudFormation allows to change without replacing the instance,
     * through the same Ec2Service calls the API actions use: a changed InstanceType is resized in
     * place, a changed SecurityGroupIds set is reattached, a changed UserData is rewritten the way
     * ModifyInstanceAttribute requires it (the instance stopped first and started again after, the
     * "some interruptions" the property is documented with). Only a declared SecurityGroupIds or
     * UserData is reconciled, so a template that omits them does not strip what the instance already
     * has (it may have been set outside the stack); UserData the previous template declared and this
     * one drops is cleared. An instance that an earlier update stopped and could not start again is
     * started, also when its UserData is the same. Returns whether it changed anything, which a stack
     * rollback has no way to put back here. The IamInstanceProfile and then the MetadataOptions are
     * applied after it, as their "No interruption" updates allow, by the caller, which keeps what they
     * replace for {@link #rollbackUpdate}.
     */
    private boolean reconcileMutableProperties(StackResource r, String region, Instance prior, String instanceType,
                                               List<String> securityGroupIds, String userData,
                                               boolean userDataDropped) {
        boolean changed = false;
        if (instanceType != null && !instanceType.isBlank()
                && !instanceType.equals(prior.getInstanceType())) {
            ec2Service.modifyInstanceAttribute(region, prior.getInstanceId(), "instanceType", instanceType);
            changed = true;
        }
        if (!securityGroupIds.isEmpty() && !sameSecurityGroups(prior, securityGroupIds)) {
            ec2Service.modifyInstanceGroups(region, prior.getInstanceId(), securityGroupIds);
            changed = true;
        }
        if (userData != null && !userData.equals(prior.getUserData())) {
            rewriteUserData(r, region, prior, userData);
            changed = true;
        } else if (userData == null && userDataDropped && prior.getUserData() != null) {
            rewriteUserData(r, region, prior, null);
            changed = true;
        } else if (owesStart(r, prior)) {
            rewriteUserData(r, region, prior, prior.getUserData());
            changed = true;
        }
        r.getAttributes().remove(OWED_START_ATTR);
        return changed;
    }

    /**
     * User data can only be modified on a stopped instance, so a running one is stopped for the
     * rewrite and started again after it, as CloudFormation's "some interruptions" update does; an
     * instance that was already stopped is left stopped, unless an update stopped it and still owes it
     * the start.
     */
    private void rewriteUserData(StackResource r, String region, Instance prior, String userData) {
        String instanceId = prior.getInstanceId();
        boolean stopped = isInState(prior, "stopped") || isInState(prior, "stopping");
        boolean starts = !stopped || owesStart(r, prior);
        if (!stopped) {
            ec2Service.stopInstances(region, List.of(instanceId));
        }
        if (starts) {
            recordOwedStart(r, region, prior);
        }
        awaitStopped(region, instanceId);
        ec2Service.modifyInstanceUserData(region, instanceId, userData);
        if (starts) {
            ec2Service.startInstances(region, List.of(instanceId));
            Instance started = findInstance(region, instanceId);
            ec2Service.awaitContainerStart(started != null ? started : prior);
        }
    }

    /** Keeps the user data an earlier attempt recorded: that is what the stack has to go back to. */
    private static void recordOwedStart(StackResource r, String region, Instance stopped) {
        JsonNode earlier = savedState(r, r.getAttributes().get(OWED_START_ATTR));
        ObjectNode owed = MAPPER.createObjectNode();
        owed.put("region", region);
        owed.put("launchTime", String.valueOf(stopped.getLaunchTime()));
        owed.put("userData", earlier == null ? stopped.getUserData() : JsonNodes.asText(earlier.path("userData"), null));
        r.getAttributes().put(OWED_START_ATTR, owed.toString());
    }

    /**
     * Whether an update stopped the instance and has not started it again. A start that was late is
     * still {@code pending}; any other one since then gave the instance another launch time.
     */
    private static boolean owesStart(StackResource r, Instance instance) {
        JsonNode owed = savedState(r, r.getAttributes().get(OWED_START_ATTR));
        return owed != null && (isInState(instance, "pending")
                || String.valueOf(instance.getLaunchTime()).equals(JsonNodes.asText(owed.path("launchTime"))));
    }

    private static boolean isInState(Instance instance, String name) {
        return instance.getState() != null && name.equals(instance.getState().getName());
    }

    /**
     * Associates the profile {@code desiredArn}, or replaces the instance's with it. With none desired,
     * disassociates the instance's profile only when {@code priorDeclaredArn} says the stack declared
     * one last time, on the instance or its launch template. Returns whether it changed the profile.
     */
    private boolean reconcileIamInstanceProfile(String region, Instance prior, String desiredArn,
                                                String priorDeclaredArn) {
        String currentArn = prior.getIamInstanceProfileArn();
        String associationId = Ec2Service.iamInstanceProfileAssociationId(prior.getInstanceId());
        if (desiredArn != null) {
            if (currentArn == null) {
                ec2Service.associateIamInstanceProfile(region, prior.getInstanceId(), desiredArn);
                return true;
            } else if (!desiredArn.equals(currentArn)) {
                ec2Service.replaceIamInstanceProfileAssociation(region, associationId, desiredArn);
                return true;
            }
        } else if (priorDeclaredArn != null && currentArn != null) {
            ec2Service.disassociateIamInstanceProfile(region, associationId);
            return true;
        }
        return false;
    }

    private String resolveIamInstanceProfileArn(String nameOrArn) {
        if (nameOrArn == null || nameOrArn.isBlank()) {
            return null;
        }
        return AwsArnUtils.looksLikeArn(nameOrArn) ? nameOrArn : ec2Service.resolveIamInstanceProfileName(nameOrArn);
    }

    private static boolean sameSecurityGroups(Instance prior, List<String> desired) {
        List<GroupIdentifier> current = prior.getSecurityGroups();
        if (current == null) {
            return desired.isEmpty();
        }
        Set<String> currentIds = new HashSet<>();
        for (GroupIdentifier group : current) {
            currentIds.add(group.getGroupId());
        }
        return currentIds.equals(new HashSet<>(desired));
    }

    /**
     * Whether a createOnly property recorded as declared (PrivateIpAddress, AvailabilityZone) changed
     * since the last provision. It is compared against the value declared then and recorded on the
     * resource, not the instance's own, for the reasons given at {@link #DECLARED_PRIVATE_IP_ATTR}.
     * A property with no recorded prior value is not treated as changed, so adopting this behavior
     * does not replace instances whose template did not actually change; the value is recorded from
     * this provision on, and a later change to it then forces replacement.
     */
    private static boolean declaredCreateOnlyChanged(Map<String, String> priorAttributes,
                                                     String privateIpAddress, String availabilityZone) {
        return recordedValueChanged(priorAttributes.get(DECLARED_PRIVATE_IP_ATTR), privateIpAddress)
                || recordedValueChanged(priorAttributes.get(DECLARED_AZ_ATTR), availabilityZone);
    }

    private static boolean recordedValueChanged(String priorDeclared, String nowDeclared) {
        String now = (nowDeclared == null || nowDeclared.isBlank()) ? null : nowDeclared;
        return priorDeclared != null && !priorDeclared.equals(now);
    }

    private static void storeDeclaredCreateOnly(StackResource r, String privateIpAddress,
                                                String availabilityZone) {
        putOrRemove(r, DECLARED_PRIVATE_IP_ATTR, privateIpAddress);
        putOrRemove(r, DECLARED_AZ_ATTR, availabilityZone);
    }

    private static void putOrRemove(StackResource r, String key, String value) {
        if (value != null && !value.isBlank()) {
            r.getAttributes().put(key, value);
        } else {
            r.getAttributes().remove(key);
        }
    }

    private void publishInstanceAttributes(StackResource r, Instance instance) {
        // Each attribute is written when present and removed when absent, so a replacement never
        // inherits the prior instance's value: on update the resource still carries the old
        // attributes, so a new instance that lacks a PublicIp must not keep the old one. The put
        // calls stay literal so CfnSchemaCoverageTest still sees these attributes as published.
        r.getAttributes().put("InstanceId", instance.getInstanceId());
        String availabilityZone = instance.getPlacement() != null
                ? instance.getPlacement().getAvailabilityZone() : null;
        if (instance.getPrivateIpAddress() != null) {
            r.getAttributes().put("PrivateIp", instance.getPrivateIpAddress());
        } else {
            r.getAttributes().remove("PrivateIp");
        }
        if (instance.getPublicIpAddress() != null) {
            r.getAttributes().put("PublicIp", instance.getPublicIpAddress());
        } else {
            r.getAttributes().remove("PublicIp");
        }
        if (instance.getPrivateDnsName() != null) {
            r.getAttributes().put("PrivateDnsName", instance.getPrivateDnsName());
        } else {
            r.getAttributes().remove("PrivateDnsName");
        }
        if (instance.getPublicDnsName() != null) {
            r.getAttributes().put("PublicDnsName", instance.getPublicDnsName());
        } else {
            r.getAttributes().remove("PublicDnsName");
        }
        if (availabilityZone != null) {
            r.getAttributes().put("AvailabilityZone", availabilityZone);
        } else {
            r.getAttributes().remove("AvailabilityZone");
        }
        if (instance.getVpcId() != null) {
            r.getAttributes().put("VpcId", instance.getVpcId());
        } else {
            r.getAttributes().remove("VpcId");
        }
        // The schema's State is a nested object, so Fn::GetAtt exposes its members in dotted form
        // (State.Code, State.Name), the same shape as an RDS Endpoint; there is no bare State.
        InstanceState state = instance.getState();
        if (state != null && state.getName() != null) {
            r.getAttributes().put("State.Code", String.valueOf(state.getCode()));
            r.getAttributes().put("State.Name", state.getName());
        } else {
            r.getAttributes().remove("State.Code");
            r.getAttributes().remove("State.Name");
        }
    }

    /** Reconciles the instance tags to the template when the instance is kept in place. */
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
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        ReplacementCleanup.clear(resource);
    }

    /**
     * Undoes a replacement through the cleanup record, and puts back the {@code __FlociDeclared}
     * records of the instance it restores, so a retried update compares against what that instance
     * was declared with. The cleanup names the prior instance again before it deletes the
     * replacement, so when that delete throws the records go back too: a rollback that then skips
     * this resource, or is forced, never calls here again. An attempt that stopped the instance and
     * did not start it again is undone alone: it ended there.
     */
    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (resource.getAttributes().containsKey(OWED_START_ATTR)) {
            restoreOwedStart(resource);
            return true;
        }
        String physicalIdBefore = resource.getPhysicalId();
        boolean replaced;
        try {
            replaced = ReplacementCleanup.rollback(resource, this::delete);
        } catch (RuntimeException e) {
            if (!Objects.equals(physicalIdBefore, resource.getPhysicalId())) {
                try {
                    restoreSavedDeclarations(resource);
                } catch (RuntimeException restoreFailure) {
                    e.addSuppressed(restoreFailure);
                }
            }
            throw e;
        }
        if (replaced) {
            restoreSavedDeclarations(resource);
            resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        }
        resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR);
        return replaced || restoreInPlaceUpdate(resource);
    }

    /** An attempt that still owes the instance a start is kept, for {@link #rollbackUpdate} or a retry. */
    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        return resource.getAttributes().containsKey(OWED_START_ATTR);
    }

    /** Gives the instance back the user data it had before the update stopped it, and starts it if that is owed. */
    private void restoreOwedStart(StackResource resource) {
        JsonNode owed = savedState(resource, resource.getAttributes().get(OWED_START_ATTR));
        String region = JsonNodes.asText(owed.path("region"));
        String userData = JsonNodes.asText(owed.path("userData"), null);
        Instance current = requiredInstance(region, resource.getPhysicalId());
        if (!Objects.equals(userData, current.getUserData()) || owesStart(resource, current)) {
            rewriteUserData(resource, region, current, userData);
        }
        resource.getAttributes().remove(OWED_START_ATTR);
    }

    /**
     * Undoes an update that kept the instance: puts back the attachment flags, MetadataOptions and instance profile
     * it changed, if it changed them, and the instance's {@code __FlociDeclared} records, so a stack
     * rollback leaves neither settings nor declarations the stack no longer has. The rollback counts
     * as done only when nothing else changed in that update: the instance type, groups, user data and
     * tags have no rollback here, and the stack says so for them. An update that changed no EC2
     * setting at all, only what is declared, is undone in full.
     */
    private boolean restoreInPlaceUpdate(StackResource resource) {
        JsonNode prior = savedState(resource, resource.getAttributes().get(PRIOR_IN_PLACE_ATTR));
        if (prior == null) {
            return false;
        }
        Map<String, Boolean> flags = new HashMap<>();
        prior.path("volumes").properties().forEach(e -> flags.put(e.getKey(), e.getValue().booleanValue()));
        restoreMappings(JsonNodes.asText(prior.path("region")), resource.getPhysicalId(), flags);
        JsonNode profile = prior.path("profile");
        if (profile.isObject()) {
            restoreIamInstanceProfile(JsonNodes.asText(prior.path("region")), resource.getPhysicalId(),
                    profile.path("arn").isString() ? JsonNodes.asText(profile.path("arn")) : null);
        }
        JsonNode options = prior.path("options");
        if (options.isObject()) {
            LaunchTemplateData.MetadataOptions restored = new LaunchTemplateData.MetadataOptions();
            restored.setHttpTokens(JsonNodes.asText(options.path("HttpTokens"), null));
            restored.setHttpEndpoint(JsonNodes.asText(options.path("HttpEndpoint"), null));
            restored.setHttpProtocolIpv6(JsonNodes.asText(options.path("HttpProtocolIpv6"), null));
            restored.setInstanceMetadataTags(JsonNodes.asText(options.path("InstanceMetadataTags"), null));
            if (options.path("HttpPutResponseHopLimit").isInt()) {
                restored.setHttpPutResponseHopLimit(JsonNodes.intValue(options.path("HttpPutResponseHopLimit")));
            }
            ec2Service.modifyInstanceMetadataOptions(JsonNodes.asText(prior.path("region")), resource.getPhysicalId(), restored);
        }
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(DECLARED_PREFIX));
        prior.path("declarations").properties().iterator()
                .forEachRemaining(e -> resource.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
        resource.getAttributes().remove(PRIOR_IN_PLACE_ATTR);
        return !JsonNodes.asBoolean(prior.path("otherChanges"), true);
    }

    /**
     * Gives the instance back the profile {@code arnBefore}, or none when it is null. An instance gone
     * since the update fails the rollback rather than reporting a profile it could not put back.
     */
    private void restoreIamInstanceProfile(String region, String instanceId, String arnBefore) {
        Instance current = requiredInstance(region, instanceId);
        // The current profile counts as declared, so it is disassociated when there was none before.
        reconcileIamInstanceProfile(region, current, arnBefore, current.getIamInstanceProfileArn());
    }

    private Instance requiredInstance(String region, String instanceId) {
        Instance instance = findInstance(region, instanceId);
        if (instance == null) {
            throw new AwsException("InvalidInstanceID.NotFound", "The instance ID '" + instanceId + "' does not exist",
                    400);
        }
        return instance;
    }

    /** Reads a JSON object that an earlier update saved on {@code resource}, null for none. */
    private static JsonNode savedState(StackResource resource, String saved) {
        if (saved == null) {
            return null;
        }
        try {
            return MAPPER.readTree(saved);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the saved update of " + resource.getLogicalId(), e);
        }
    }

    /**
     * What {@link #restoreInPlaceUpdate} needs, as a JSON object: {@code options} is the instance's
     * MetadataOptions before the update, or null when the update left them as they were, and
     * {@code profile} holds the instance profile ARN before the update, null for none, only when the
     * update changed it. The volumes hold the prior DeleteOnTermination flags by volume ID.
     */
    private static String priorInPlaceUpdate(String region, LaunchTemplateData.MetadataOptions options,
                                             boolean profileChanged, String profileBefore,
                                             Map<String, Boolean> flagsBefore,
                                             Map<String, String> attributesBefore, boolean otherChanges) {
        ObjectNode saved = MAPPER.createObjectNode();
        saved.put("region", region);
        if (!flagsBefore.isEmpty()) {
            saved.set("volumes", MAPPER.valueToTree(flagsBefore));
        }
        if (options != null) {
            ObjectNode members = saved.putObject("options");
            members.put("HttpTokens", options.getHttpTokens());
            members.put("HttpPutResponseHopLimit", options.getHttpPutResponseHopLimit());
            members.put("HttpEndpoint", options.getHttpEndpoint());
            members.put("HttpProtocolIpv6", options.getHttpProtocolIpv6());
            members.put("InstanceMetadataTags", options.getInstanceMetadataTags());
        }
        if (profileChanged) {
            saved.putObject("profile").put("arn", profileBefore);
        }
        ObjectNode declared = saved.putObject("declarations");
        attributesBefore.forEach((key, value) -> {
            if (key.startsWith(DECLARED_PREFIX) && value != null) {
                declared.put(key, value);
            }
        });
        saved.put("otherChanges", otherChanges);
        return saved.toString();
    }

    /** The {@code __FlociDeclared} attributes of {@code attributes}, as a JSON object. */
    private static String declarations(Map<String, String> attributes) {
        ObjectNode declared = MAPPER.createObjectNode();
        attributes.forEach((key, value) -> {
            if (key.startsWith(DECLARED_PREFIX) && value != null) {
                declared.put(key, value);
            }
        });
        return declared.toString();
    }

    /** Puts back the records {@link #declarations} saved, if any, and drops the saved copy. */
    private static void restoreSavedDeclarations(StackResource resource) {
        JsonNode prior = savedState(resource, resource.getAttributes().remove(PRIOR_DECLARATIONS_ATTR));
        if (prior == null) {
            return;
        }
        resource.getAttributes().keySet().removeIf(key -> key.startsWith(DECLARED_PREFIX));
        prior.properties().iterator().forEachRemaining(e -> resource.getAttributes().put(e.getKey(), JsonNodes.asText(e.getValue())));
    }

    /**
     * Terminates the instance and waits until EC2 reports it {@code terminated} (or gone). With
     * real containers the instance sits in {@code shutting-down} until the container manager's
     * executor finishes, and a subnet or VPC delete that follows in the same stack delete refuses
     * a resident that is still shutting down. In mock mode the terminate is synchronous, so the
     * first describe already sees {@code terminated}.
     */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        // Tolerate an instance already terminated out of band, so DeleteStack does not fail on it.
        CfnDeletes.safeDelete("EC2 instance", physicalId,
                () -> ec2Service.terminateInstances(region, List.of(physicalId)),
                "InvalidInstanceID.NotFound");
        awaitTerminated(region, physicalId);
    }

    private void awaitTerminated(String region, String instanceId) {
        awaitSettled(instanceId, "terminated", () -> isTerminatedOrGone(region, instanceId));
    }

    /** A container takes its time to stop, and the instance is {@code stopping} until then. */
    private void awaitStopped(String region, String instanceId) {
        awaitSettled(instanceId, "stopped", () -> isInState(requiredInstance(region, instanceId), "stopped"));
    }

    private void awaitSettled(String instanceId, String state, BooleanSupplier settled) {
        long started = nanoTime.getAsLong();
        while (!settled.getAsBoolean()) {
            if (nanoTime.getAsLong() - started >= SETTLE_TIMEOUT.toNanos()) {
                throw new AwsException("ValidationError", "Instance " + instanceId
                        + " did not reach " + state + " within " + SETTLE_TIMEOUT.toSeconds() + "s", 400);
            }
            try {
                sleeper.sleep(SETTLE_POLL);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AwsException("ValidationError",
                        "Interrupted while waiting for instance " + instanceId + " to reach " + state, 400);
            }
        }
    }

    private boolean isTerminatedOrGone(String region, String instanceId) {
        List<Reservation> reservations = CfnLookups.findOrNull("EC2 instance", instanceId,
                () -> ec2Service.describeInstances(region, List.of(instanceId), null), "InvalidInstanceID.NotFound");
        if (reservations == null) {
            return true;
        }
        for (Reservation reservation : reservations) {
            for (Instance instance : reservation.getInstances()) {
                if (instanceId.equals(instance.getInstanceId())) {
                    InstanceState state = instance.getState();
                    return state != null && "terminated".equals(state.getName());
                }
            }
        }
        return true;
    }
}

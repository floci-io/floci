package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryBooleans;
import io.floci.aws.core.common.AwsQueryLists;
import io.floci.aws.core.common.AwsQueryLists.IndexedMember;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.QueryJson;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.applicationautoscaling.PredictiveScalingForecaster;
import io.floci.aws.services.autoscaling.model.AsgInstance;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLaunchRequest;
import io.floci.aws.services.autoscaling.model.InstanceLaunchResult;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.InstanceRefresh;
import io.floci.aws.services.autoscaling.model.InstanceRefreshRollback;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationBlockDeviceMapping;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.ScalingActivity;
import io.floci.aws.services.autoscaling.model.ScalingPolicy;
import io.floci.aws.services.autoscaling.model.ScheduledAction;
import io.floci.aws.services.autoscaling.model.WarmPoolConfiguration;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class AutoScalingQueryHandler {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Logger LOG = Logger.getLogger(AutoScalingQueryHandler.class);
    private static final String NS = AwsNamespaces.AUTOSCALING;
    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final AutoScalingService service;
    private final AutoScalingNotifications notifications;
    private final AutoScalingReconciler reconciler;
    private final AutoScalingInstanceLauncher launcher;
    private final PredictiveScalingForecasts forecasts;

    @Inject
    AutoScalingQueryHandler(AutoScalingService service, AutoScalingNotifications notifications,
                            AutoScalingReconciler reconciler, AutoScalingInstanceLauncher launcher,
                            PredictiveScalingForecasts forecasts) {
        this.service = service;
        this.notifications = notifications;
        this.reconciler = reconciler;
        this.launcher = launcher;
        this.forecasts = forecasts;
    }

    public Response handle(String action, MultivaluedMap<String, String> p, String region) {
        LOG.debugv("AutoScaling action: {0}", action);
        try {
            return switch (action) {
                // Launch Configuration
                case "CreateLaunchConfiguration"    -> handleCreateLaunchConfiguration(p, region);
                case "DescribeLaunchConfigurations" -> handleDescribeLaunchConfigurations(p, region);
                case "DeleteLaunchConfiguration"    -> handleDeleteLaunchConfiguration(p, region);
                // ASG
                case "CreateAutoScalingGroup"       -> handleCreateAutoScalingGroup(p, region);
                case "UpdateAutoScalingGroup"       -> handleUpdateAutoScalingGroup(p, region);
                case "DeleteAutoScalingGroup"       -> handleDeleteAutoScalingGroup(p, region);
                case "DescribeAutoScalingGroups"    -> handleDescribeAutoScalingGroups(p, region);
                case "SetDesiredCapacity"           -> handleSetDesiredCapacity(p, region);
                case "SuspendProcesses"             -> handleSuspendProcesses(p, region);
                case "ResumeProcesses"              -> handleResumeProcesses(p, region);
                case "PutWarmPool"                  -> handlePutWarmPool(p, region);
                case "DescribeWarmPool"             -> handleDescribeWarmPool(p, region);
                case "DeleteWarmPool"               -> handleDeleteWarmPool(p, region);
                case "StartInstanceRefresh"         -> handleStartInstanceRefresh(p, region);
                case "DescribeInstanceRefreshes"    -> handleDescribeInstanceRefreshes(p, region);
                case "CancelInstanceRefresh"        -> handleCancelInstanceRefresh(p, region);
                case "RollbackInstanceRefresh"      -> handleRollbackInstanceRefresh(p, region);
                case "CreateOrUpdateTags"           -> handleCreateOrUpdateTags(p, region);
                case "DeleteTags"                   -> handleDeleteTags(p, region);
                case "DescribeTags"                 -> handleDescribeTags(p, region);
                case "EnableMetricsCollection"      -> handleEnableMetricsCollection(p, region);
                case "DisableMetricsCollection"     -> handleDisableMetricsCollection(p, region);
                // Instances
                case "DescribeAutoScalingInstances" -> handleDescribeAutoScalingInstances(p, region);
                case "SetInstanceProtection"        -> handleSetInstanceProtection(p, region);
                case "SetInstanceHealth"            -> handleSetInstanceHealth(p, region);
                case "LaunchInstances"              -> handleLaunchInstances(p, region);
                case "AttachInstances"              -> handleAttachInstances(p, region);
                case "DetachInstances"              -> handleDetachInstances(p, region);
                case "TerminateInstanceInAutoScalingGroup" -> handleTerminateInstance(p, region);
                case "EnterStandby"                 -> handleEnterStandby(p, region);
                case "ExitStandby"                  -> handleExitStandby(p, region);
                // Load balancer attachment
                case "AttachLoadBalancerTargetGroups"    -> handleAttachLoadBalancerTargetGroups(p, region);
                case "DetachLoadBalancerTargetGroups"    -> handleDetachLoadBalancerTargetGroups(p, region);
                case "DescribeLoadBalancerTargetGroups"  -> handleDescribeLoadBalancerTargetGroups(p, region);
                case "AttachLoadBalancers"               -> handleAttachLoadBalancers(p, region);
                case "DetachLoadBalancers"               -> handleDetachLoadBalancers(p, region);
                case "DescribeLoadBalancers"             -> handleDescribeLoadBalancers(p, region);
                case "AttachTrafficSources"              -> handleAttachTrafficSources(p, region);
                case "DetachTrafficSources"               -> handleDetachTrafficSources(p, region);
                case "DescribeTrafficSources"             -> handleDescribeTrafficSources(p, region);
                // Lifecycle hooks
                case "PutLifecycleHook"             -> handlePutLifecycleHook(p, region);
                case "DeleteLifecycleHook"          -> handleDeleteLifecycleHook(p, region);
                case "DescribeLifecycleHooks"       -> handleDescribeLifecycleHooks(p, region);
                case "CompleteLifecycleAction"      -> handleCompleteLifecycleAction(p, region);
                case "RecordLifecycleActionHeartbeat" -> handleRecordLifecycleActionHeartbeat();
                // Scaling policies
                case "PutScalingPolicy"             -> handlePutScalingPolicy(p, region);
                case "DeletePolicy"                 -> handleDeletePolicy(p, region);
                case "ExecutePolicy"                -> handleExecutePolicy(p, region);
                case "DescribePolicies"             -> handleDescribePolicies(p, region);
                case "GetPredictiveScalingForecast" -> handleGetPredictiveScalingForecast(p, region);
                case "PutScheduledUpdateGroupAction" -> handlePutScheduledUpdateGroupAction(p, region);
                case "DeleteScheduledAction"         -> handleDeleteScheduledAction(p, region);
                case "DescribeScheduledActions"      -> handleDescribeScheduledActions(p, region);
                case "BatchPutScheduledUpdateGroupAction" -> handleBatchPutScheduledUpdateGroupAction(p, region);
                case "BatchDeleteScheduledAction"    -> handleBatchDeleteScheduledAction(p, region);
                // Notifications
                case "PutNotificationConfiguration"    -> handlePutNotificationConfiguration(p, region);
                case "DeleteNotificationConfiguration" -> handleDeleteNotificationConfiguration(p, region);
                case "DescribeNotificationConfigurations" -> handleDescribeNotificationConfigurations(p, region);
                // Activities
                case "DescribeScalingActivities"    -> handleDescribeScalingActivities(p, region);
                // Metadata
                case "DescribeAutoScalingNotificationTypes" -> handleDescribeNotificationTypes();
                case "DescribeTerminationPolicyTypes"       -> handleDescribeTerminationPolicyTypes();
                case "DescribeAdjustmentTypes"              -> handleDescribeAdjustmentTypes();
                case "DescribeAccountLimits"                -> handleDescribeAccountLimits();
                case "DescribeAccountSettings"              -> handleDescribeAccountSettings(p, region);
                case "PutAccountSetting"                    -> handlePutAccountSetting(p, region);
                case "DescribeScalingProcessTypes"          -> handleDescribeScalingProcessTypes();
                case "DescribeLifecycleHookTypes"           -> handleDescribeLifecycleHookTypes();
                case "DescribeMetricCollectionTypes"        -> handleDescribeMetricCollectionTypes();
                default -> xmlError("UnsupportedOperation",
                        "Operation " + action + " is not supported.", 400);
            };
        } catch (AwsException e) {
            return xmlError(e.getErrorCode(), e.getMessage(), e.getHttpStatus());
        } catch (Exception e) {
            LOG.warnv("Unexpected error in AutoScaling action {0}: {1}", action, e.getMessage());
            return xmlError("InternalFailure", e.getMessage(), 500);
        }
    }

    // ── Launch Configuration ──────────────────────────────────────────────────

    private Response handleCreateLaunchConfiguration(MultivaluedMap<String, String> p, String region) {
        service.createLaunchConfiguration(region,
                p.getFirst("LaunchConfigurationName"),
                p.getFirst("InstanceId"),
                p.getFirst("ImageId"),
                p.getFirst("InstanceType"),
                p.getFirst("KeyName"),
                memberList(p, "SecurityGroups"),
                p.getFirst("UserData"),
                p.getFirst("IamInstanceProfile"),
                nullableBoolParam(p, "AssociatePublicIpAddress"),
                nullableBoolParam(p, "InstanceMonitoring.Enabled"),
                parseLaunchConfigurationBlockDeviceMappings(p), parseMetadataOptions(p));
        String xml = new XmlBuilder()
                .start("CreateLaunchConfigurationResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("CreateLaunchConfigurationResponse")
                .build();
        return ok(xml);
    }

    private static LaunchTemplateData.MetadataOptions parseMetadataOptions(MultivaluedMap<String, String> p) {
        if (p.keySet().stream().noneMatch(name -> name.startsWith("MetadataOptions."))) {
            return null;
        }
        LaunchTemplateData.MetadataOptions options = new LaunchTemplateData.MetadataOptions();
        options.setHttpTokens(p.getFirst("MetadataOptions.HttpTokens"));
        options.setHttpEndpoint(p.getFirst("MetadataOptions.HttpEndpoint"));
        String hopLimit = p.getFirst("MetadataOptions.HttpPutResponseHopLimit");
        if (hopLimit != null) {
            try {
                options.setHttpPutResponseHopLimit(Integer.valueOf(hopLimit));
            } catch (NumberFormatException invalid) {
                throw new AwsException("MalformedInput", "HttpPutResponseHopLimit must be an integer.", 400);
            }
        }
        return options;
    }

    private Response handleDescribeLaunchConfigurations(MultivaluedMap<String, String> p, String region) {
        List<LaunchConfiguration> lcs = service.describeLaunchConfigurations(
                region, memberList(p, "LaunchConfigurationNames"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLaunchConfigurationsResponse", NS)
                  .start("DescribeLaunchConfigurationsResult")
                    .start("LaunchConfigurations");
        for (LaunchConfiguration lc : lcs) {
            xml.start("member")
               .elem("LaunchConfigurationName", lc.getLaunchConfigurationName())
               .elem("LaunchConfigurationARN", lc.getLaunchConfigurationArn())
               .elem("CreatedTime", ISO_FMT.format(lc.getCreatedTime()));
            // AWS omits the flag entirely when the LC never set it, which is
            // what tells a caller the subnet default still applies.
            if (lc.getAssociatePublicIpAddress() != null) {
                xml.elem("AssociatePublicIpAddress", String.valueOf(lc.getAssociatePublicIpAddress()));
            }
            if (lc.getImageId() != null) { xml.elem("ImageId", lc.getImageId()); }
            if (lc.getInstanceType() != null) { xml.elem("InstanceType", lc.getInstanceType()); }
            if (lc.getKeyName() != null) { xml.elem("KeyName", lc.getKeyName()); }
            if (lc.getUserData() != null) { xml.elem("UserData", lc.getUserData()); }
            if (lc.getIamInstanceProfile() != null) { xml.elem("IamInstanceProfile", lc.getIamInstanceProfile()); }
            xml.start("SecurityGroups");
            for (String sg : lc.getSecurityGroups()) { xml.elem("member", sg); }
            xml.end("SecurityGroups");
            // AWS always returns both structures. A record from before these fields were
            // stored reads back AWS's default of enabled and an empty mapping list.
            xml.start("InstanceMonitoring")
               .elem("Enabled", String.valueOf(
                       lc.getInstanceMonitoringEnabled() != null ? lc.getInstanceMonitoringEnabled() : Boolean.TRUE))
               .end("InstanceMonitoring");
            if (lc.getMetadataOptions() != null) {
                LaunchTemplateData.MetadataOptions metadata = LaunchTemplateData.MetadataOptions.merge(
                        LaunchTemplateData.MetadataOptions.launchDefaults(), lc.getMetadataOptions());
                xml.start("MetadataOptions")
                   .elem("HttpTokens", metadata.getHttpTokens())
                   .elem("HttpEndpoint", metadata.getHttpEndpoint())
                   .elem("HttpPutResponseHopLimit", String.valueOf(metadata.getHttpPutResponseHopLimit()))
                   .end("MetadataOptions");
            }
            writeLaunchConfigurationBlockDeviceMappings(xml, lc.getBlockDeviceMappings());
            xml.end("member");
        }
        xml.end("LaunchConfigurations")
           .end("DescribeLaunchConfigurationsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLaunchConfigurationsResponse");
        return ok(xml.build());
    }

    private Response handleDeleteLaunchConfiguration(MultivaluedMap<String, String> p, String region) {
        service.deleteLaunchConfiguration(region, p.getFirst("LaunchConfigurationName"));
        return ok(new XmlBuilder()
                .start("DeleteLaunchConfigurationResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteLaunchConfigurationResponse").build());
    }

    // ── Auto Scaling Group ────────────────────────────────────────────────────

    private Response handleCreateAutoScalingGroup(MultivaluedMap<String, String> p, String region) {
        ParsedTags parsedTags = parseTags(p);
        AutoScalingGroup asg = service.createAutoScalingGroup(region,
                p.getFirst("AutoScalingGroupName"),
                p.getFirst("LaunchConfigurationName"),
                p.getFirst("InstanceId"),
                p.getFirst("LaunchTemplate.LaunchTemplateId"),
                p.getFirst("LaunchTemplate.LaunchTemplateName"),
                p.getFirst("LaunchTemplate.Version"),
                parseMixedInstancesPolicy(p),
                intParam(p, "MinSize", 0),
                intParam(p, "MaxSize", 0),
                intParam(p, "DesiredCapacity", intParam(p, "MinSize", 0)),
                intParam(p, "DefaultCooldown", 300),
                memberList(p, "AvailabilityZones"),
                commaList(p.getFirst("VPCZoneIdentifier")),
                memberList(p, "TargetGroupARNs"),
                memberList(p, "LoadBalancerNames"),
                p.getFirst("HealthCheckType"),
                intParam(p, "HealthCheckGracePeriod", 0),
                memberList(p, "TerminationPolicies"),
                parsedTags.tags(),
                parsedTags.propagateAtLaunch(),
                parseAsgOptionalFields(p));
        return ok(new XmlBuilder()
                .start("CreateAutoScalingGroupResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("CreateAutoScalingGroupResponse").build());
    }

    private Response handleUpdateAutoScalingGroup(MultivaluedMap<String, String> p, String region) {
        List<String> azs = memberList(p, "AvailabilityZones");
        List<String> tps = memberList(p, "TerminationPolicies");
        List<String> subnetIds = commaList(p.getFirst("VPCZoneIdentifier"));
        service.updateAutoScalingGroup(region,
                p.getFirst("AutoScalingGroupName"),
                p.getFirst("LaunchConfigurationName"),
                p.getFirst("LaunchTemplate.LaunchTemplateId"),
                p.getFirst("LaunchTemplate.LaunchTemplateName"),
                p.getFirst("LaunchTemplate.Version"),
                parseMixedInstancesPolicy(p),
                p.getFirst("MinSize") != null ? Integer.parseInt(p.getFirst("MinSize")) : null,
                p.getFirst("MaxSize") != null ? Integer.parseInt(p.getFirst("MaxSize")) : null,
                p.getFirst("DesiredCapacity") != null ? Integer.parseInt(p.getFirst("DesiredCapacity")) : null,
                p.getFirst("DefaultCooldown") != null ? Integer.parseInt(p.getFirst("DefaultCooldown")) : null,
                azs.isEmpty() ? null : azs,
                subnetIds.isEmpty() ? null : subnetIds,
                p.getFirst("HealthCheckType"),
                p.getFirst("HealthCheckGracePeriod") != null ? Integer.parseInt(p.getFirst("HealthCheckGracePeriod")) : null,
                tps.isEmpty() ? null : tps,
                parseAsgOptionalFields(p));
        return ok(new XmlBuilder()
                .start("UpdateAutoScalingGroupResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("UpdateAutoScalingGroupResponse").build());
    }

    private Response handleDeleteAutoScalingGroup(MultivaluedMap<String, String> p, String region) {
        service.deleteAutoScalingGroup(region,
                p.getFirst("AutoScalingGroupName"),
                "true".equalsIgnoreCase(p.getFirst("ForceDelete")));
        return ok(new XmlBuilder()
                .start("DeleteAutoScalingGroupResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteAutoScalingGroupResponse").build());
    }

    private Response handleDescribeAutoScalingGroups(MultivaluedMap<String, String> p, String region) {
        PaginatedResult<AutoScalingGroup> page = service.describeAutoScalingGroups(region,
                memberList(p, "AutoScalingGroupNames"), parseFilters(p),
                nullableIntParam(p, "MaxRecords"), p.getFirst("NextToken"));
        List<AutoScalingGroup> groups = page.items();
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAutoScalingGroupsResponse", NS)
                  .start("DescribeAutoScalingGroupsResult")
                    .start("AutoScalingGroups");
        for (AutoScalingGroup asg : groups) {
            xml.start("member");
            appendAsgXml(xml, asg);
            xml.end("member");
        }
        xml.end("AutoScalingGroups");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        xml.end("DescribeAutoScalingGroupsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeAutoScalingGroupsResponse");
        return ok(xml.build());
    }

    private void appendAsgXml(XmlBuilder xml, AutoScalingGroup asg) {
        xml.elem("AutoScalingGroupName", asg.getAutoScalingGroupName())
           .elem("AutoScalingGroupARN", asg.getAutoScalingGroupArn())
           .elem("MinSize", String.valueOf(asg.getMinSize()))
           .elem("MaxSize", String.valueOf(asg.getMaxSize()))
           .elem("DesiredCapacity", String.valueOf(asg.getDesiredCapacity()))
           .elem("DefaultCooldown", String.valueOf(asg.getDefaultCooldown()))
           .elem("HealthCheckType", asg.getHealthCheckType())
           .elem("HealthCheckGracePeriod", String.valueOf(asg.getHealthCheckGracePeriod()))
           .elem("CreatedTime", ISO_FMT.format(asg.getCreatedTime()));

        if (asg.getDesiredCapacityType() != null) {
            xml.elem("DesiredCapacityType", asg.getDesiredCapacityType());
        }
        if (asg.getCapacityRebalance() != null) {
            xml.elem("CapacityRebalance", String.valueOf(asg.getCapacityRebalance()));
        }
        if (asg.getMaxInstanceLifetime() != null) {
            xml.elem("MaxInstanceLifetime", String.valueOf(asg.getMaxInstanceLifetime()));
        }
        if (asg.getDefaultInstanceWarmup() != null) {
            xml.elem("DefaultInstanceWarmup", String.valueOf(asg.getDefaultInstanceWarmup()));
        }
        if (asg.getServiceLinkedRoleArn() != null) {
            xml.elem("ServiceLinkedRoleARN", asg.getServiceLinkedRoleArn());
        }
        appendInstanceMaintenancePolicyXml(xml, asg.getInstanceMaintenancePolicy());
        appendAvailabilityZoneDistributionXml(xml, asg.getAvailabilityZoneDistribution());
        appendCapacityReservationSpecificationXml(xml, asg.getCapacityReservationSpecification());
        appendEnabledMetricsXml(xml, asg.getEnabledMetrics());
        if (asg.getLaunchConfigurationName() != null) {
            xml.elem("LaunchConfigurationName", asg.getLaunchConfigurationName());
        }
        if (asg.getLaunchTemplateId() != null || asg.getLaunchTemplateName() != null) {
            xml.start("LaunchTemplate");
            if (asg.getLaunchTemplateId() != null) {
                xml.elem("LaunchTemplateId", asg.getLaunchTemplateId());
            }
            if (asg.getLaunchTemplateName() != null) {
                xml.elem("LaunchTemplateName", asg.getLaunchTemplateName());
            }
            if (asg.getLaunchTemplateVersion() != null) {
                xml.elem("Version", asg.getLaunchTemplateVersion());
            }
            xml.end("LaunchTemplate");
        }
        appendMixedInstancesPolicyXml(xml, asg.getMixedInstancesPolicy());
        // Botocore's own AutoScalingGroup shape documents WarmPoolConfiguration as a member of
        // DescribeAutoScalingGroups' response, not only reachable via DescribeWarmPool -
        // terraform-aws-autoscaling's warm_pool example reads the group's warm pool state this
        // way. Shared with handleDescribeWarmPool so the two never drift.
        appendWarmPoolConfigurationXml(xml, service.warmPoolOf(asg));

        xml.start("AvailabilityZones");
        for (String az : asg.getAvailabilityZones()) { xml.elem("member", az); }
        xml.end("AvailabilityZones");

        if (!asg.getSubnetIds().isEmpty()) {
            xml.elem("VPCZoneIdentifier", String.join(",", asg.getSubnetIds()));
        }

        xml.start("TargetGroupARNs");
        for (String arn : asg.getTargetGroupARNs()) { xml.elem("member", arn); }
        xml.end("TargetGroupARNs");

        xml.start("LoadBalancerNames");
        for (String lb : asg.getLoadBalancerNames()) { xml.elem("member", lb); }
        xml.end("LoadBalancerNames");

        xml.start("TerminationPolicies");
        for (String tp : asg.getTerminationPolicies()) { xml.elem("member", tp); }
        xml.end("TerminationPolicies");

        xml.start("SuspendedProcesses");
        AutoScalingGroup.SuspensionState suspension = asg.suspensionState();
        for (String sp : suspension.processes()) {
            xml.start("member").elem("ProcessName", sp);
            Instant suspendedAt = suspension.times().get(sp);
            if (suspendedAt != null) {
                xml.elem("SuspensionReason", "User suspended at " + suspendedAt);
            }
            xml.end("member");
        }
        xml.end("SuspendedProcesses");

        xml.start("Instances");
        for (AsgInstance inst : asg.getInstances()) {
            xml.start("member")
               .elem("InstanceId", inst.getInstanceId())
               .elem("AvailabilityZone", inst.getAvailabilityZone())
               .elem("LifecycleState", inst.getLifecycleState())
               .elem("HealthStatus", inst.getHealthStatus())
               .elem("ProtectedFromScaleIn", String.valueOf(inst.isProtectedFromScaleIn()));
            if (inst.getLaunchConfigurationName() != null) {
                xml.elem("LaunchConfigurationName", inst.getLaunchConfigurationName());
            }
            appendInstanceLaunchTemplateXml(xml, inst);
            if (inst.getInstanceType() != null) { xml.elem("InstanceType", inst.getInstanceType()); }
            xml.end("member");
        }
        xml.end("Instances");

        xml.start("Tags");
        for (Map.Entry<String, String> tag : asg.getTags().entrySet()) {
            xml.start("member")
               .elem("Key", tag.getKey())
               .elem("Value", tag.getValue())
               .elem("ResourceId", asg.getAutoScalingGroupName())
               .elem("ResourceType", "auto-scaling-group")
               .elem("PropagateAtLaunch", String.valueOf(asg.getTagPropagateAtLaunch().getOrDefault(tag.getKey(), false)))
               .end("member");
        }
        xml.end("Tags");

        if (asg.getStatus() != null) { xml.elem("Status", asg.getStatus()); }
    }

    private Response handleSetDesiredCapacity(MultivaluedMap<String, String> p, String region) {
        service.setDesiredCapacity(region,
                p.getFirst("AutoScalingGroupName"),
                intParam(p, "DesiredCapacity", 0), Boolean.TRUE.equals(nullableBoolParam(p, "HonorCooldown")));
        return ok(new XmlBuilder()
                .start("SetDesiredCapacityResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("SetDesiredCapacityResponse").build());
    }

    private Response handleStartInstanceRefresh(MultivaluedMap<String, String> p, String region) {
        InstanceRefresh refresh = service.startInstanceRefresh(region,
                p.getFirst("AutoScalingGroupName"), parseInstanceRefresh(p));
        return refreshIdResponse("StartInstanceRefresh", refresh.getInstanceRefreshId());
    }

    private Response handleCancelInstanceRefresh(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("CancelInstanceRefresh", p);
        String asgName = p.getFirst("AutoScalingGroupName");
        reconciler.recoverRefreshLaunches(region, asgName);
        return refreshIdResponse("CancelInstanceRefresh", service.cancelInstanceRefresh(region, asgName,
                !Boolean.FALSE.equals(nullableBoolParam(p, "WaitForTransitioningInstances"))));
    }

    private Response handleRollbackInstanceRefresh(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("RollbackInstanceRefresh", p);
        String asgName = p.getFirst("AutoScalingGroupName");
        reconciler.recoverRefreshLaunches(region, asgName);
        return refreshIdResponse("RollbackInstanceRefresh", service.rollbackInstanceRefresh(region, asgName));
    }

    private Response handleLaunchInstances(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("LaunchInstances", p);
        InstanceLaunchRequest request = new InstanceLaunchRequest(p.getFirst("AutoScalingGroupName"),
                parseOptionalInt(p.getFirst("RequestedCapacity"), "RequestedCapacity"),
                indexedMembers(p, "AvailabilityZones"), indexedMembers(p, "AvailabilityZoneIds"),
                indexedMembers(p, "SubnetIds"), p.getFirst("RetryStrategy"));
        String clientToken = p.getFirst("ClientToken");
        InstanceLaunchResult result = launcher.launch(region, clientToken, request);
        XmlBuilder xml = new XmlBuilder()
                .start("LaunchInstancesResponse", NS)
                  .start("LaunchInstancesResult")
                    .elem("AutoScalingGroupName", request.autoScalingGroupName())
                    .elem("ClientToken", clientToken)
                    .start("Instances");
        for (InstanceLaunchResult.Launched launched : result.instances()) {
            xml.start("member");
            appendPlaced(xml, launched.placed());
            xml.start("InstanceIds");
            launched.instanceIds().forEach(instanceId -> xml.elem("member", instanceId));
            xml.end("InstanceIds").end("member");
        }
        xml.end("Instances").start("Errors");
        for (InstanceLaunchResult.Failed failed : result.errors()) {
            xml.start("member");
            appendPlaced(xml, failed.placed());
            xml.elem("ErrorCode", failed.errorCode()).elem("ErrorMessage", failed.errorMessage()).end("member");
        }
        return ok(xml.end("Errors").end("LaunchInstancesResult")
                .raw(AwsQueryResponse.responseMetadata()).end("LaunchInstancesResponse").build());
    }

    private static void appendPlaced(XmlBuilder xml, InstanceLaunchResult.Placed placed) {
        xml.elem("InstanceType", placed.instanceType())
           .elem("MarketType", placed.marketType())
           .elem("SubnetId", placed.subnetId())
           .elem("AvailabilityZone", placed.availabilityZone())
           .elem("AvailabilityZoneId", placed.availabilityZoneId());
    }

    private Response refreshIdResponse(String action, String instanceRefreshId) {
        return ok(new XmlBuilder()
                .start(action + "Response", NS)
                  .start(action + "Result")
                    .elem("InstanceRefreshId", instanceRefreshId)
                  .end(action + "Result")
                  .raw(AwsQueryResponse.responseMetadata())
                .end(action + "Response").build());
    }

    private Response handleDescribeInstanceRefreshes(MultivaluedMap<String, String> p, String region) {
        AutoScalingService.InstanceRefreshPage page = service.describeInstanceRefreshes(region,
                p.getFirst("AutoScalingGroupName"),
                memberList(p, "InstanceRefreshIds"),
                nullableIntParam(p, "MaxRecords"),
                p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeInstanceRefreshesResponse", NS)
                  .start("DescribeInstanceRefreshesResult")
                    .start("InstanceRefreshes");
        for (InstanceRefresh refresh : page.instanceRefreshes()) {
            appendInstanceRefreshXml(xml, refresh);
        }
        xml.end("InstanceRefreshes");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        xml.end("DescribeInstanceRefreshesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeInstanceRefreshesResponse");
        return ok(xml.build());
    }

    private void appendInstanceRefreshXml(XmlBuilder xml, InstanceRefresh refresh) {
        xml.start("member")
           .elem("InstanceRefreshId", refresh.getInstanceRefreshId())
           .elem("AutoScalingGroupName", refresh.getAutoScalingGroupName())
           .elem("Status", refresh.getStatus())
           .elem("StatusReason", refresh.getStatusReason())
           .elem("PercentageComplete", String.valueOf(refresh.getPercentageComplete()))
           .elem("InstancesToUpdate", String.valueOf(refresh.getInstancesToUpdate()))
           .elem("StartTime", ISO_FMT.format(refresh.getStartTime()));
        if (refresh.getEndTime() != null) {
            xml.elem("EndTime", ISO_FMT.format(refresh.getEndTime()));
        }
        if (refresh.getStrategy() != null) {
            xml.elem("Strategy", refresh.getStrategy());
        }
        appendDesiredConfigurationXml(xml, refresh);
        appendPreferencesXml(xml, refresh);
        InstanceRefreshRollback rollback = refresh.getRollback();
        if (rollback != null) {
            xml.start("RollbackDetails")
               .elem("RollbackReason", rollback.reason())
               .elem("RollbackStartTime", ISO_FMT.format(rollback.startTime()))
               .elem("PercentageCompleteOnRollback", intString(rollback.percentageComplete()))
               .elem("InstancesToUpdateOnRollback", intString(rollback.instancesToUpdate()))
               .end("RollbackDetails");
        }
        xml.end("member");
    }

    private void appendDesiredConfigurationXml(XmlBuilder xml, InstanceRefresh refresh) {
        if (!refresh.hasDesiredConfiguration()) {
            return;
        }
        xml.start("DesiredConfiguration")
           .start("LaunchTemplate")
           .elem("LaunchTemplateId", refresh.getDesiredLaunchTemplateId())
           .elem("LaunchTemplateName", refresh.getDesiredLaunchTemplateName())
           .elem("Version", refresh.getDesiredLaunchTemplateVersion())
           .end("LaunchTemplate")
           .end("DesiredConfiguration");
    }

    private void appendPreferencesXml(XmlBuilder xml, InstanceRefresh refresh) {
        xml.start("Preferences")
           .elem("MinHealthyPercentage", intString(refresh.getMinHealthyPercentage()))
           .elem("MaxHealthyPercentage", intString(refresh.getMaxHealthyPercentage()))
           .elem("InstanceWarmup", intString(refresh.getInstanceWarmup()))
           .elem("SkipMatching", boolString(refresh.getSkipMatching()))
           .elem("AutoRollback", boolString(refresh.getAutoRollback()))
           .elem("ScaleInProtectedInstances", refresh.getScaleInProtectedInstances())
           .elem("StandbyInstances", refresh.getStandbyInstances())
           .elem("CheckpointDelay", intString(refresh.getCheckpointDelay()))
           .elem("BakeTime", intString(refresh.getBakeTime()));
        if (!refresh.getCheckpointPercentages().isEmpty()) {
            xml.start("CheckpointPercentages");
            for (Integer percentage : refresh.getCheckpointPercentages()) {
                xml.elem("member", String.valueOf(percentage));
            }
            xml.end("CheckpointPercentages");
        }
        xml.end("Preferences");
    }

    private Response handleCreateOrUpdateTags(MultivaluedMap<String, String> p, String region) {
        List<TagRequest> tags = parseTagRequests(p);
        for (int i = 0; i < tags.size(); i++) {
            if (tags.get(i).propagateAtLaunch() == null) {
                throw new AwsException("ValidationError",
                        tags.get(i).prefix() + ".PropagateAtLaunch is required", 400);
            }
        }
        for (TagRequest tag : tags) {
            service.createOrUpdateTags(
                    region,
                    tag.resourceId(),
                    tag.resourceType(),
                    Map.of(tag.key(), tag.value()),
                    Map.of(tag.key(), tag.propagateAtLaunch()));
        }
        return ok(new XmlBuilder()
                .start("CreateOrUpdateTagsResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("CreateOrUpdateTagsResponse").build());
    }

    private List<Map.Entry<String, List<String>>> parseFilters(MultivaluedMap<String, String> p) {
        List<Map.Entry<String, List<String>>> filters = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "Filters.member." + i;
            String name = p.getFirst(prefix + ".Name");
            boolean hasValues = p.containsKey(prefix + ".Values") || p.containsKey(prefix + ".Values.member.1");
            if (name == null && !hasValues) { break; }
            filters.add(new AbstractMap.SimpleImmutableEntry<>(name,
                    hasValues ? memberList(p, prefix + ".Values") : null));
        }
        return filters;
    }

    private Response handleDescribeTags(MultivaluedMap<String, String> p, String region) {
        List<Map.Entry<String, List<String>>> filters = parseFilters(p);
        String maxRecords = p.getFirst("MaxRecords");
        Integer limit = null;
        if (maxRecords != null) {
            try {
                limit = Integer.parseInt(maxRecords);
            } catch (NumberFormatException e) {
                throw new AwsException("MalformedInput", "MaxRecords '" + maxRecords + "' is not a valid integer.", 400);
            }
        }
        PaginatedResult<AutoScalingService.TagDescription> page = service.describeTags(region, filters,
                limit, p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTagsResponse", NS)
                  .start("DescribeTagsResult")
                    .start("Tags");
        for (AutoScalingService.TagDescription tag : page.items()) {
            xml.start("member")
               .elem("ResourceId", tag.resourceId())
               .elem("ResourceType", "auto-scaling-group")
               .elem("Key", tag.key())
               .elem("Value", tag.value())
               .elem("PropagateAtLaunch", String.valueOf(tag.propagateAtLaunch()))
               .end("member");
        }
        xml.end("Tags");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        xml.end("DescribeTagsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTagsResponse");
        return ok(xml.build());
    }

    private Response handleEnableMetricsCollection(MultivaluedMap<String, String> p, String region) {
        service.enableMetricsCollection(region, p.getFirst("AutoScalingGroupName"),
                memberList(p, "Metrics"), p.getFirst("Granularity"));
        return ok(new XmlBuilder()
                .start("EnableMetricsCollectionResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("EnableMetricsCollectionResponse").build());
    }

    private Response handleDisableMetricsCollection(MultivaluedMap<String, String> p, String region) {
        service.disableMetricsCollection(region, p.getFirst("AutoScalingGroupName"), memberList(p, "Metrics"));
        return ok(new XmlBuilder()
                .start("DisableMetricsCollectionResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DisableMetricsCollectionResponse").build());
    }

    private Response handleDeleteTags(MultivaluedMap<String, String> p, String region) {
        for (TagRequest tag : parseTagRequests(p)) {
            service.deleteTags(region, tag.resourceId(), tag.resourceType(), List.of(tag.key()));
        }
        return ok(new XmlBuilder()
                .start("DeleteTagsResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteTagsResponse").build());
    }

    // ── Instances ─────────────────────────────────────────────────────────────

    private Response handleDescribeAutoScalingInstances(MultivaluedMap<String, String> p, String region) {
        List<AutoScalingService.AutoScalingInstanceDetails> instances = service.describeAutoScalingInstances(
                region, memberList(p, "InstanceIds"), p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAutoScalingInstancesResponse", NS)
                  .start("DescribeAutoScalingInstancesResult")
                    .start("AutoScalingInstances");
        for (AutoScalingService.AutoScalingInstanceDetails details : instances) {
            AsgInstance inst = details.instance();
            // AWS's samples of this API spell health HEALTHY, and UNHEALTHY follows the same rule.
            // DescribeAutoScalingGroups and SetInstanceHealth use the stored Healthy and Unhealthy.
            String healthStatus = inst.getHealthStatus() == null ? null : inst.getHealthStatus().toUpperCase(Locale.ROOT);
            xml.start("member")
               .elem("InstanceId", inst.getInstanceId())
               .elem("AutoScalingGroupName", details.autoScalingGroupName())
               .elem("AvailabilityZone", inst.getAvailabilityZone())
               .elem("LifecycleState", inst.getLifecycleState())
               .elem("HealthStatus", healthStatus)
               .elem("ProtectedFromScaleIn", String.valueOf(inst.isProtectedFromScaleIn()));
            if (inst.getLaunchConfigurationName() != null) {
                xml.elem("LaunchConfigurationName", inst.getLaunchConfigurationName());
            }
            appendInstanceLaunchTemplateXml(xml, inst);
            if (inst.getInstanceType() != null) { xml.elem("InstanceType", inst.getInstanceType()); }
            xml.end("member");
        }
        xml.end("AutoScalingInstances")
           .end("DescribeAutoScalingInstancesResult")
                .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeAutoScalingInstancesResponse");
        return ok(xml.build());
    }

    private Response handleSetInstanceProtection(MultivaluedMap<String, String> p, String region) {
        String groupName = p.getFirst("AutoScalingGroupName");
        List<String> instanceIds = indexedMembers(p, "InstanceIds");
        boolean protectedFromScaleIn = requiredBoolParam(p, "ProtectedFromScaleIn");
        service.setInstanceProtection(region, groupName, instanceIds, protectedFromScaleIn);
        return ok(new XmlBuilder()
                .start("SetInstanceProtectionResponse", NS)
                .raw(AwsQueryResponse.responseMetadata())
                .end("SetInstanceProtectionResponse")
                .build());
    }

    private Response handleSetInstanceHealth(MultivaluedMap<String, String> p, String region) {
        String instanceId = p.getFirst("InstanceId");
        String healthStatus = p.getFirst("HealthStatus");
        // Defaults to true per the 2011-01-01 model: absent means "respect the grace period".
        boolean shouldRespectGracePeriod = Boolean.parseBoolean(
                Optional.ofNullable(p.getFirst("ShouldRespectGracePeriod")).orElse("true"));
        service.setInstanceHealth(region, instanceId, healthStatus, shouldRespectGracePeriod);
        return ok(new XmlBuilder()
                .start("SetInstanceHealthResponse", NS)
                .raw(AwsQueryResponse.responseMetadata())
                .end("SetInstanceHealthResponse")
                .build());
    }

    private static void appendInstanceLaunchTemplateXml(XmlBuilder xml, AsgInstance inst) {
        if (inst.getLaunchTemplateId() == null && inst.getLaunchTemplateName() == null) {
            return;
        }
        xml.start("LaunchTemplate");
        if (inst.getLaunchTemplateId() != null) {
            xml.elem("LaunchTemplateId", inst.getLaunchTemplateId());
        }
        if (inst.getLaunchTemplateName() != null) {
            xml.elem("LaunchTemplateName", inst.getLaunchTemplateName());
        }
        if (inst.getLaunchTemplateVersion() != null) {
            xml.elem("Version", inst.getLaunchTemplateVersion());
        }
        xml.end("LaunchTemplate");
    }

    private static void appendInstanceMaintenancePolicyXml(XmlBuilder xml, InstanceMaintenancePolicy policy) {
        if (policy == null) {
            return;
        }
        xml.start("InstanceMaintenancePolicy");
        if (policy.getMinHealthyPercentage() != null) {
            xml.elem("MinHealthyPercentage", String.valueOf(policy.getMinHealthyPercentage()));
        }
        if (policy.getMaxHealthyPercentage() != null) {
            xml.elem("MaxHealthyPercentage", String.valueOf(policy.getMaxHealthyPercentage()));
        }
        xml.end("InstanceMaintenancePolicy");
    }

    private static void appendAvailabilityZoneDistributionXml(XmlBuilder xml,
                                                              AvailabilityZoneDistribution distribution) {
        if (distribution == null || distribution.getCapacityDistributionStrategy() == null) {
            return;
        }
        xml.start("AvailabilityZoneDistribution")
           .elem("CapacityDistributionStrategy", distribution.getCapacityDistributionStrategy())
           .end("AvailabilityZoneDistribution");
    }

    private static void appendCapacityReservationSpecificationXml(XmlBuilder xml,
                                                                  CapacityReservationSpecification specification) {
        if (specification == null) {
            return;
        }
        xml.start("CapacityReservationSpecification");
        if (specification.getCapacityReservationPreference() != null) {
            xml.elem("CapacityReservationPreference", specification.getCapacityReservationPreference());
        }
        if (specification.hasTarget()) {
            xml.start("CapacityReservationTarget");
            if (!specification.getCapacityReservationIds().isEmpty()) {
                xml.start("CapacityReservationIds");
                for (String id : specification.getCapacityReservationIds()) {
                    xml.elem("member", id);
                }
                xml.end("CapacityReservationIds");
            }
            if (!specification.getCapacityReservationResourceGroupArns().isEmpty()) {
                xml.start("CapacityReservationResourceGroupArns");
                for (String arn : specification.getCapacityReservationResourceGroupArns()) {
                    xml.elem("member", arn);
                }
                xml.end("CapacityReservationResourceGroupArns");
            }
            xml.end("CapacityReservationTarget");
        }
        xml.end("CapacityReservationSpecification");
    }

    private static void appendEnabledMetricsXml(XmlBuilder xml, List<String> enabledMetrics) {
        xml.start("EnabledMetrics");
        for (String metric : enabledMetrics == null ? List.<String>of() : enabledMetrics) {
            xml.start("member")
               .elem("Metric", metric)
               .elem("Granularity", AutoScalingService.METRICS_GRANULARITY)
               .end("member");
        }
        xml.end("EnabledMetrics");
    }

    private static void appendMixedInstancesPolicyXml(XmlBuilder xml, MixedInstancesPolicy policy) {
        if (policy == null) {
            return;
        }
        xml.start("MixedInstancesPolicy");
        MixedInstancesPolicy.LaunchTemplate launchTemplate = policy.getLaunchTemplate();
        if (launchTemplate != null) {
            xml.start("LaunchTemplate");
            appendMixedLaunchTemplateSpecificationXml(xml, launchTemplate.getLaunchTemplateSpecification());
            if (!launchTemplate.getOverrides().isEmpty()) {
                xml.start("Overrides");
                for (MixedInstancesPolicy.LaunchTemplateOverride override : launchTemplate.getOverrides()) {
                    xml.start("member");
                    if (override.getInstanceType() != null) {
                        xml.elem("InstanceType", override.getInstanceType());
                    }
                    if (override.getWeightedCapacity() != null) {
                        xml.elem("WeightedCapacity", override.getWeightedCapacity());
                    }
                    appendInstanceRequirementsXml(xml, override.getInstanceRequirements());
                    xml.end("member");
                }
                xml.end("Overrides");
            }
            xml.end("LaunchTemplate");
        }
        MixedInstancesPolicy.InstancesDistribution distribution = policy.getInstancesDistribution();
        if (distribution != null) {
            xml.start("InstancesDistribution");
            if (distribution.getOnDemandBaseCapacity() != null) {
                xml.elem("OnDemandBaseCapacity", String.valueOf(distribution.getOnDemandBaseCapacity()));
            }
            if (distribution.getOnDemandPercentageAboveBaseCapacity() != null) {
                xml.elem("OnDemandPercentageAboveBaseCapacity",
                        String.valueOf(distribution.getOnDemandPercentageAboveBaseCapacity()));
            }
            if (distribution.getSpotAllocationStrategy() != null) {
                xml.elem("SpotAllocationStrategy", distribution.getSpotAllocationStrategy());
            }
            xml.end("InstancesDistribution");
        }
        xml.end("MixedInstancesPolicy");
    }

    // LaunchTemplateOverrides.InstanceRequirements from botocore's autoscaling model. Every member
    // of that shape is echoed back except BaselinePerformanceFactors, whose nested Reference/item
    // wire names are not covered here.
    private static void appendInstanceRequirementsXml(
            XmlBuilder xml, MixedInstancesPolicy.InstanceRequirements requirements) {
        if (requirements == null || requirements.isEmpty()) {
            return;
        }
        xml.start("InstanceRequirements");
        appendIntRangeXml(xml, "VCpuCount", requirements.getVCpuCount());
        appendIntRangeXml(xml, "MemoryMiB", requirements.getMemoryMiB());
        appendIntRangeXml(xml, "NetworkInterfaceCount", requirements.getNetworkInterfaceCount());
        appendIntRangeXml(xml, "AcceleratorCount", requirements.getAcceleratorCount());
        appendIntRangeXml(xml, "AcceleratorTotalMemoryMiB", requirements.getAcceleratorTotalMemoryMiB());
        appendIntRangeXml(xml, "BaselineEbsBandwidthMbps", requirements.getBaselineEbsBandwidthMbps());
        appendDoubleRangeXml(xml, "MemoryGiBPerVCpu", requirements.getMemoryGiBPerVCpu());
        appendDoubleRangeXml(xml, "TotalLocalStorageGB", requirements.getTotalLocalStorageGB());
        appendDoubleRangeXml(xml, "NetworkBandwidthGbps", requirements.getNetworkBandwidthGbps());
        appendStringMemberListXml(xml, "CpuManufacturers", requirements.getCpuManufacturers());
        appendStringMemberListXml(xml, "ExcludedInstanceTypes", requirements.getExcludedInstanceTypes());
        appendStringMemberListXml(xml, "InstanceGenerations", requirements.getInstanceGenerations());
        appendStringMemberListXml(xml, "LocalStorageTypes", requirements.getLocalStorageTypes());
        appendStringMemberListXml(xml, "AcceleratorTypes", requirements.getAcceleratorTypes());
        appendStringMemberListXml(xml, "AcceleratorManufacturers", requirements.getAcceleratorManufacturers());
        appendStringMemberListXml(xml, "AcceleratorNames", requirements.getAcceleratorNames());
        appendStringMemberListXml(xml, "AllowedInstanceTypes", requirements.getAllowedInstanceTypes());
        if (requirements.getSpotMaxPricePercentageOverLowestPrice() != null) {
            xml.elem("SpotMaxPricePercentageOverLowestPrice", String.valueOf(requirements.getSpotMaxPricePercentageOverLowestPrice()));
        }
        if (requirements.getMaxSpotPriceAsPercentageOfOptimalOnDemandPrice() != null) {
            xml.elem("MaxSpotPriceAsPercentageOfOptimalOnDemandPrice", String.valueOf(requirements.getMaxSpotPriceAsPercentageOfOptimalOnDemandPrice()));
        }
        if (requirements.getOnDemandMaxPricePercentageOverLowestPrice() != null) {
            xml.elem("OnDemandMaxPricePercentageOverLowestPrice", String.valueOf(requirements.getOnDemandMaxPricePercentageOverLowestPrice()));
        }
        if (requirements.getRequireHibernateSupport() != null) {
            xml.elem("RequireHibernateSupport", String.valueOf(requirements.getRequireHibernateSupport()));
        }
        xml.elem("BareMetal", requirements.getBareMetal());
        xml.elem("BurstablePerformance", requirements.getBurstablePerformance());
        xml.elem("LocalStorage", requirements.getLocalStorage());
        xml.end("InstanceRequirements");
    }

    private static void appendIntRangeXml(XmlBuilder xml, String element, MixedInstancesPolicy.IntRange range) {
        if (range == null) {
            return;
        }
        xml.start(element);
        if (range.getMin() != null) {
            xml.elem("Min", String.valueOf(range.getMin()));
        }
        if (range.getMax() != null) {
            xml.elem("Max", String.valueOf(range.getMax()));
        }
        xml.end(element);
    }

    private static void appendDoubleRangeXml(XmlBuilder xml, String element, MixedInstancesPolicy.DoubleRange range) {
        if (range == null) {
            return;
        }
        xml.start(element);
        if (range.getMin() != null) {
            xml.elem("Min", String.valueOf(range.getMin()));
        }
        if (range.getMax() != null) {
            xml.elem("Max", String.valueOf(range.getMax()));
        }
        xml.end(element);
    }

    private static void appendStringMemberListXml(XmlBuilder xml, String element, List<String> values) {
        if (values == null || values.isEmpty()) {
            return;
        }
        xml.start(element);
        for (String value : values) {
            xml.elem("member", value);
        }
        xml.end(element);
    }

    private static void appendMixedLaunchTemplateSpecificationXml(
            XmlBuilder xml, MixedInstancesPolicy.LaunchTemplateSpecification specification) {
        if (specification == null) {
            return;
        }
        xml.start("LaunchTemplateSpecification");
        if (specification.getLaunchTemplateId() != null) {
            xml.elem("LaunchTemplateId", specification.getLaunchTemplateId());
        }
        if (specification.getLaunchTemplateName() != null) {
            xml.elem("LaunchTemplateName", specification.getLaunchTemplateName());
        }
        if (specification.getVersion() != null) {
            xml.elem("Version", specification.getVersion());
        }
        xml.end("LaunchTemplateSpecification");
    }

    private Response handleAttachInstances(MultivaluedMap<String, String> p, String region) {
        service.attachInstances(region, p.getFirst("AutoScalingGroupName"), indexedMembers(p, "InstanceIds"));
        return ok(new XmlBuilder()
                .start("AttachInstancesResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("AttachInstancesResponse").build());
    }

    private Response handleDetachInstances(MultivaluedMap<String, String> p, String region) {
        service.detachInstances(region, p.getFirst("AutoScalingGroupName"),
                indexedMembers(p, "InstanceIds"),
                "true".equalsIgnoreCase(p.getFirst("ShouldDecrementDesiredCapacity")));
        return ok(new XmlBuilder()
                .start("DetachInstancesResponse", NS)
                  .start("DetachInstancesResult")
                    .start("Activities").end("Activities")
                  .end("DetachInstancesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DetachInstancesResponse").build());
    }

    private Response handleTerminateInstance(MultivaluedMap<String, String> p, String region) {
        service.terminateInstanceInAutoScalingGroup(region,
                p.getFirst("InstanceId"),
                "true".equalsIgnoreCase(p.getFirst("ShouldDecrementDesiredCapacity")));
        return ok(new XmlBuilder()
                .start("TerminateInstanceInAutoScalingGroupResponse", NS)
                  .start("TerminateInstanceInAutoScalingGroupResult")
                  .end("TerminateInstanceInAutoScalingGroupResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("TerminateInstanceInAutoScalingGroupResponse").build());
    }

    private Response handleEnterStandby(MultivaluedMap<String, String> p, String region) {
        String groupName = p.getFirst("AutoScalingGroupName");
        String decrement = p.getFirst("ShouldDecrementDesiredCapacity");
        List<String> missing = new ArrayList<>();
        if (groupName == null) {
            missing.add(SmithyValidationErrors.notNull("autoScalingGroupName"));
        }
        if (decrement == null || decrement.isBlank()) {
            missing.add(SmithyValidationErrors.notNull("shouldDecrementDesiredCapacity"));
        }
        if (!missing.isEmpty()) {
            throw SmithyValidationErrors.validationError(missing);
        }
        boolean shouldDecrement = requiredBoolParam(p, "ShouldDecrementDesiredCapacity",
                "shouldDecrementDesiredCapacity");
        return ok(activitiesResponse("EnterStandby",
                service.enterStandby(region, groupName, indexedMembers(p, "InstanceIds"), shouldDecrement)));
    }

    private Response handleExitStandby(MultivaluedMap<String, String> p, String region) {
        String groupName = p.getFirst("AutoScalingGroupName");
        if (groupName == null) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notNull("autoScalingGroupName"));
        }
        return ok(activitiesResponse("ExitStandby",
                service.exitStandby(region, groupName, indexedMembers(p, "InstanceIds"))));
    }

    private static String activitiesResponse(String action, List<ScalingActivity> activities) {
        XmlBuilder xml = new XmlBuilder()
                .start(action + "Response", NS)
                  .start(action + "Result")
                    .start("Activities");
        for (ScalingActivity activity : activities) {
            appendActivityXml(xml, activity);
        }
        xml.end("Activities")
           .end(action + "Result")
           .raw(AwsQueryResponse.responseMetadata())
           .end(action + "Response");
        return xml.build();
    }

    // ── Load balancer attachment ───────────────────────────────────────────────

    private Response handleAttachLoadBalancerTargetGroups(MultivaluedMap<String, String> p, String region) {
        service.attachLoadBalancerTargetGroups(region,
                p.getFirst("AutoScalingGroupName"), memberList(p, "TargetGroupARNs"));
        return ok(new XmlBuilder()
                .start("AttachLoadBalancerTargetGroupsResponse", NS)
                  .start("AttachLoadBalancerTargetGroupsResult").end("AttachLoadBalancerTargetGroupsResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("AttachLoadBalancerTargetGroupsResponse").build());
    }

    private Response handleDetachLoadBalancerTargetGroups(MultivaluedMap<String, String> p, String region) {
        service.detachLoadBalancerTargetGroups(region,
                p.getFirst("AutoScalingGroupName"), memberList(p, "TargetGroupARNs"));
        return ok(new XmlBuilder()
                .start("DetachLoadBalancerTargetGroupsResponse", NS)
                  .start("DetachLoadBalancerTargetGroupsResult").end("DetachLoadBalancerTargetGroupsResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DetachLoadBalancerTargetGroupsResponse").build());
    }

    private Response handleDescribeLoadBalancerTargetGroups(MultivaluedMap<String, String> p, String region) {
        List<String> tgArns = service.describeLoadBalancerTargetGroups(
                region, p.getFirst("AutoScalingGroupName"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLoadBalancerTargetGroupsResponse", NS)
                  .start("DescribeLoadBalancerTargetGroupsResult")
                    .start("LoadBalancerTargetGroups");
        for (String arn : tgArns) {
            xml.start("member")
               .elem("LoadBalancerTargetGroupARN", arn)
               .elem("State", "InService")
               .end("member");
        }
        xml.end("LoadBalancerTargetGroups")
           .end("DescribeLoadBalancerTargetGroupsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLoadBalancerTargetGroupsResponse");
        return ok(xml.build());
    }

    private Response handleAttachLoadBalancers(MultivaluedMap<String, String> p, String region) {
        service.attachLoadBalancers(region,
                p.getFirst("AutoScalingGroupName"), memberList(p, "LoadBalancerNames"));
        return ok(new XmlBuilder()
                .start("AttachLoadBalancersResponse", NS)
                  .start("AttachLoadBalancersResult").end("AttachLoadBalancersResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("AttachLoadBalancersResponse").build());
    }

    private Response handleDetachLoadBalancers(MultivaluedMap<String, String> p, String region) {
        service.detachLoadBalancers(region,
                p.getFirst("AutoScalingGroupName"), memberList(p, "LoadBalancerNames"));
        return ok(new XmlBuilder()
                .start("DetachLoadBalancersResponse", NS)
                  .start("DetachLoadBalancersResult").end("DetachLoadBalancersResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DetachLoadBalancersResponse").build());
    }

    private Response handleDescribeLoadBalancers(MultivaluedMap<String, String> p, String region) {
        String name = p.getFirst("AutoScalingGroupName");
        List<String> lbNames = service.describeLoadBalancers(region, name,
                nullableIntParam(p, "MaxRecords"), p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLoadBalancersResponse", NS)
                  .start("DescribeLoadBalancersResult")
                    .start("LoadBalancers");
        for (String lb : lbNames) {
            xml.start("member")
               .elem("LoadBalancerName", lb)
               .elem("State", "InService")
               .end("member");
        }
        xml.end("LoadBalancers")
           .end("DescribeLoadBalancersResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLoadBalancersResponse");
        return ok(xml.build());
    }

    // ── Lifecycle hooks ────────────────────────────────────────────────────────

    private Response handlePutLifecycleHook(MultivaluedMap<String, String> p, String region) {
        Integer timeout = p.getFirst("HeartbeatTimeout") != null
                ? Integer.parseInt(p.getFirst("HeartbeatTimeout")) : null;
        service.putLifecycleHook(region,
                p.getFirst("AutoScalingGroupName"),
                p.getFirst("LifecycleHookName"),
                p.getFirst("LifecycleTransition"),
                p.getFirst("NotificationTargetARN"),
                p.getFirst("RoleARN"),
                p.getFirst("NotificationMetadata"),
                timeout,
                p.getFirst("DefaultResult"));
        return ok(new XmlBuilder()
                .start("PutLifecycleHookResponse", NS)
                  .start("PutLifecycleHookResult").end("PutLifecycleHookResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("PutLifecycleHookResponse").build());
    }

    private Response handleDeleteLifecycleHook(MultivaluedMap<String, String> p, String region) {
        service.deleteLifecycleHook(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("LifecycleHookName"));
        return ok(new XmlBuilder()
                .start("DeleteLifecycleHookResponse", NS)
                  .start("DeleteLifecycleHookResult").end("DeleteLifecycleHookResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteLifecycleHookResponse").build());
    }

    private Response handleDescribeLifecycleHooks(MultivaluedMap<String, String> p, String region) {
        List<LifecycleHook> hooks = service.describeLifecycleHooks(region,
                p.getFirst("AutoScalingGroupName"), memberList(p, "LifecycleHookNames"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeLifecycleHooksResponse", NS)
                  .start("DescribeLifecycleHooksResult")
                    .start("LifecycleHooks");
        for (LifecycleHook hook : hooks) {
            xml.start("member")
               .elem("LifecycleHookName", hook.getLifecycleHookName())
               .elem("AutoScalingGroupName", hook.getAutoScalingGroupName())
               .elem("LifecycleTransition", hook.getLifecycleTransition())
               .elem("HeartbeatTimeout", String.valueOf(hook.getHeartbeatTimeout()))
               .elem("GlobalTimeout", String.valueOf(hook.getGlobalTimeout()))
               .elem("DefaultResult", hook.getDefaultResult());
            if (hook.getNotificationTargetArn() != null) {
                xml.elem("NotificationTargetARN", hook.getNotificationTargetArn());
            }
            if (hook.getRoleArn() != null) { xml.elem("RoleARN", hook.getRoleArn()); }
            xml.end("member");
        }
        xml.end("LifecycleHooks")
           .end("DescribeLifecycleHooksResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeLifecycleHooksResponse");
        return ok(xml.build());
    }

    private Response handleCompleteLifecycleAction(MultivaluedMap<String, String> p, String region) {
        service.completeLifecycleAction(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("LifecycleHookName"),
                p.getFirst("InstanceId"), p.getFirst("LifecycleActionResult"),
                p.getFirst("LifecycleActionToken"));
        return ok(new XmlBuilder()
                .start("CompleteLifecycleActionResponse", NS)
                  .start("CompleteLifecycleActionResult").end("CompleteLifecycleActionResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("CompleteLifecycleActionResponse").build());
    }

    private Response handleRecordLifecycleActionHeartbeat() {
        return ok(new XmlBuilder()
                .start("RecordLifecycleActionHeartbeatResponse", NS)
                  .start("RecordLifecycleActionHeartbeatResult").end("RecordLifecycleActionHeartbeatResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("RecordLifecycleActionHeartbeatResponse").build());
    }

    // ── Scaling policies ───────────────────────────────────────────────────────

    private Response handlePutScalingPolicy(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("PutScalingPolicy", p);
        ScalingPolicy policy = service.putScalingPolicy(region,
                p.getFirst("AutoScalingGroupName"),
                p.getFirst("PolicyName"),
                p.getFirst("PolicyType"),
                p.getFirst("AdjustmentType"),
                parseOptionalInt(p.getFirst("ScalingAdjustment"), "ScalingAdjustment"),
                parseOptionalInt(p.getFirst("Cooldown"), "Cooldown"),
                nullableIntParam(p, "EstimatedInstanceWarmup"),
                parseTargetTrackingConfiguration(p),
                new ScalingPolicy.Steps(parseStepAdjustments(p),
                        parseOptionalInt(p.getFirst("MinAdjustmentMagnitude"), "MinAdjustmentMagnitude"),
                        p.getFirst("MetricAggregationType"), nullableBoolParam(p, "Enabled")),
                AutoScalingService.predictiveScalingConfiguration(QueryJson.read(p, MAPPER, member -> "string")
                        .path("PredictiveScalingConfiguration")));
        return ok(new XmlBuilder()
                .start("PutScalingPolicyResponse", NS)
                  .start("PutScalingPolicyResult")
                    .elem("PolicyARN", policy.getPolicyArn())
                    // Floci creates no CloudWatch alarm for a policy, so the list it answers is empty.
                    .start("Alarms").end("Alarms")
                  .end("PutScalingPolicyResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("PutScalingPolicyResponse").build());
    }

    private List<ScalingPolicy.StepAdjustment> parseStepAdjustments(MultivaluedMap<String, String> p) {
        List<ScalingPolicy.StepAdjustment> steps = new ArrayList<>();
        for (AwsQueryLists.IndexedMember step : AwsQueryLists.members(p, "StepAdjustments", null)) {
            String member = step.prefix() + ".";
            steps.add(new ScalingPolicy.StepAdjustment(parseOptionalDouble(p, member + "MetricIntervalLowerBound"),
                    parseOptionalDouble(p, member + "MetricIntervalUpperBound"),
                    parseOptionalInt(p.getFirst(member + "ScalingAdjustment"), member + "ScalingAdjustment")));
        }
        return steps;
    }

    private static Double parseOptionalDouble(MultivaluedMap<String, String> p, String name) {
        String value = p.getFirst(name);
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Double.valueOf(value);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", name + " must be a number.", 400);
        }
    }

    private Response handleExecutePolicy(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("ExecutePolicy", p);
        service.executePolicy(region, p.getFirst("AutoScalingGroupName"), p.getFirst("PolicyName"),
                Boolean.TRUE.equals(nullableBoolParam(p, "HonorCooldown")),
                parseOptionalDouble(p, "MetricValue"), parseOptionalDouble(p, "BreachThreshold"));
        return emptyResponse("ExecutePolicyResponse");
    }

    private Response handleDeletePolicy(MultivaluedMap<String, String> p, String region) {
        service.deletePolicy(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("PolicyName"));
        return ok(new XmlBuilder()
                .start("DeletePolicyResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeletePolicyResponse").build());
    }

    private Response handleDescribePolicies(MultivaluedMap<String, String> p, String region) {
        List<ScalingPolicy> policies = service.describePolicies(
                region, p.getFirst("AutoScalingGroupName"), memberList(p, "PolicyNames"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribePoliciesResponse", NS)
                  .start("DescribePoliciesResult")
                    .start("ScalingPolicies");
        for (ScalingPolicy policy : policies) {
            xml.start("member")
               .elem("PolicyName", policy.getPolicyName())
               .elem("PolicyARN", policy.getPolicyArn())
               .elem("AutoScalingGroupName", policy.getAutoScalingGroupName())
               .elem("PolicyType", policy.getPolicyType() != null ? policy.getPolicyType() : "SimpleScaling")
               .elem("ScalingAdjustment", intString(policy.getScalingAdjustment()))
               .elem("Cooldown", intString(policy.getCooldown()))
               .elem("MinAdjustmentMagnitude", intString(policy.getMinAdjustmentMagnitude()))
               .elem("MetricAggregationType", policy.getMetricAggregationType())
               .elem("Enabled", String.valueOf(!Boolean.FALSE.equals(policy.getEnabled())));
            if (!policy.getStepAdjustments().isEmpty()) {
                xml.start("StepAdjustments");
                for (ScalingPolicy.StepAdjustment step : policy.getStepAdjustments()) {
                    xml.start("member")
                       .elem("MetricIntervalLowerBound", doubleString(step.metricIntervalLowerBound()))
                       .elem("MetricIntervalUpperBound", doubleString(step.metricIntervalUpperBound()))
                       .elem("ScalingAdjustment", intString(step.scalingAdjustment()))
                       .end("member");
                }
                xml.end("StepAdjustments");
            }
            if (policy.getAdjustmentType() != null) { xml.elem("AdjustmentType", policy.getAdjustmentType()); }
            if (policy.getEstimatedInstanceWarmup() != null) {
                xml.elem("EstimatedInstanceWarmup", String.valueOf(policy.getEstimatedInstanceWarmup()));
            }
            appendTargetTrackingConfigurationXml(xml, policy.getTargetTrackingConfiguration());
            if (policy.getPredictiveScalingConfiguration() != null) {
                QueryJson.write(xml, "PredictiveScalingConfiguration",
                        MAPPER.valueToTree(policy.getPredictiveScalingConfiguration()));
            }
            xml.end("member");
        }
        xml.end("ScalingPolicies")
           .end("DescribePoliciesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribePoliciesResponse");
        return ok(xml.build());
    }

    private Response handleGetPredictiveScalingForecast(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("GetPredictiveScalingForecast", p);
        Instant start = parseInstant("StartTime", p.getFirst("StartTime"));
        Instant end = parseInstant("EndTime", p.getFirst("EndTime"));
        List<String> missing = new ArrayList<>();
        if (start == null) {
            missing.add(SmithyValidationErrors.notNull("startTime"));
        }
        if (end == null) {
            missing.add(SmithyValidationErrors.notNull("endTime"));
        }
        if (!missing.isEmpty()) {
            throw SmithyValidationErrors.validationError(missing);
        }
        PredictiveScalingForecaster.Forecast forecast = forecasts.forecast(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("PolicyName"), start, end);
        XmlBuilder xml = new XmlBuilder()
                .start("GetPredictiveScalingForecastResponse", NS)
                  .start("GetPredictiveScalingForecastResult")
                    .start("LoadForecast").start("member");
        appendSeries(xml, forecast.timestamps(), forecast.load());
        QueryJson.write(xml, "MetricSpecification", MAPPER.valueToTree(forecast.specification()));
        xml.end("member").end("LoadForecast").start("CapacityForecast");
        appendSeries(xml, forecast.timestamps(), forecast.capacity());
        xml.end("CapacityForecast");
        // AWS leaves the time out while it has made no forecast. Floci makes one at each request.
        if (forecast.load().stream().anyMatch(load -> !load.isNaN())) {
            xml.elem("UpdateTime", ISO_FMT.format(Instant.now()));
        }
        return ok(xml.end("GetPredictiveScalingForecastResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("GetPredictiveScalingForecastResponse").build());
    }

    private static void appendSeries(XmlBuilder xml, List<Instant> timestamps, List<Double> values) {
        xml.start("Timestamps");
        timestamps.forEach(timestamp -> xml.elem("member", ISO_FMT.format(timestamp)));
        xml.end("Timestamps").start("Values");
        values.forEach(value -> xml.elem("member", String.valueOf(value)));
        xml.end("Values");
    }

    private static final String TTC = "TargetTrackingConfiguration.";
    private static final String CUSTOM = TTC + "CustomizedMetricSpecification.";

    private static ScalingPolicy.TargetTrackingConfiguration parseTargetTrackingConfiguration(MultivaluedMap<String, String> p) {
        String predefinedMetricType = p.getFirst(TTC + "PredefinedMetricSpecification.PredefinedMetricType");
        String customMetricName = p.getFirst(CUSTOM + "MetricName");
        String firstMetricQueryId = p.getFirst(CUSTOM + "Metrics.member.1.Id");
        Double targetValue = nullableDoubleParam(p, TTC + "TargetValue");
        String disableScaleIn = p.getFirst(TTC + "DisableScaleIn");
        if (predefinedMetricType == null && customMetricName == null && firstMetricQueryId == null
                && targetValue == null && disableScaleIn == null) {
            return null;
        }
        ScalingPolicy.TargetTrackingConfiguration configuration = new ScalingPolicy.TargetTrackingConfiguration();
        if (predefinedMetricType != null) {
            ScalingPolicy.PredefinedMetricSpecification specification =
                    new ScalingPolicy.PredefinedMetricSpecification();
            specification.setPredefinedMetricType(predefinedMetricType);
            specification.setResourceLabel(
                    p.getFirst(TTC + "PredefinedMetricSpecification.ResourceLabel"));
            configuration.setPredefinedMetricSpecification(specification);
        }
        if (customMetricName != null || firstMetricQueryId != null) {
            configuration.setCustomizedMetricSpecification(parseCustomizedMetricSpecification(p));
        }
        configuration.setTargetValue(targetValue);
        configuration.setDisableScaleIn(
                parseOptionalBoolean(disableScaleIn, "DisableScaleIn"));
        return configuration;
    }

    private static ScalingPolicy.CustomizedMetricSpecification parseCustomizedMetricSpecification(
            MultivaluedMap<String, String> p) {
        ScalingPolicy.CustomizedMetricSpecification spec = new ScalingPolicy.CustomizedMetricSpecification();
        spec.setMetricName(p.getFirst(CUSTOM + "MetricName"));
        spec.setNamespace(p.getFirst(CUSTOM + "Namespace"));
        spec.setStatistic(p.getFirst(CUSTOM + "Statistic"));
        spec.setUnit(p.getFirst(CUSTOM + "Unit"));
        spec.setPeriod(parseMetricPeriod(p.getFirst(CUSTOM + "Period"), "Period"));
        // Numbered members are read from 1 up to the first gap, the same reading the other Query
        // handlers apply. The model requires both Name and Value on a dimension.
        List<ScalingPolicy.MetricDimension> dimensions = new ArrayList<>();
        for (int i = 1; p.getFirst(CUSTOM + "Dimensions.member." + i + ".Name") != null; i++) {
            ScalingPolicy.MetricDimension dimension = new ScalingPolicy.MetricDimension();
            dimension.setName(p.getFirst(CUSTOM + "Dimensions.member." + i + ".Name"));
            dimension.setValue(p.getFirst(CUSTOM + "Dimensions.member." + i + ".Value"));
            dimensions.add(dimension);
        }
        spec.setDimensions(dimensions);
        spec.setMetrics(parseMetricDataQueries(p));
        return spec;
    }

    /**
     * Integer.valueOf on a client-supplied value threw straight out of the handler, so a
     * non-numeric Period was reported as InternalFailure. A bad request member is a parameter
     * error.
     */
    private static Integer parseMetricPeriod(String value, String member) {
        if (value == null || value.isBlank()) {
            return null;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(value.trim());
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError",
                    member + " must be an integer.", 400);
        }
        if (parsed <= 0) {
            throw new AwsException("ValidationError",
                    member + " must be greater than zero.", 400);
        }
        return parsed;
    }

    /** CustomizedMetricSpecification.Metrics, the metric data query form. */
    private static List<ScalingPolicy.TargetTrackingMetricDataQuery> parseMetricDataQueries(
            MultivaluedMap<String, String> p) {
        List<ScalingPolicy.TargetTrackingMetricDataQuery> queries = new ArrayList<>();
        for (int i = 1; p.getFirst(CUSTOM + "Metrics.member." + i + ".Id") != null; i++) {
            String base = CUSTOM + "Metrics.member." + i + ".";
            ScalingPolicy.TargetTrackingMetricDataQuery query =
                    new ScalingPolicy.TargetTrackingMetricDataQuery();
            query.setId(p.getFirst(base + "Id"));
            query.setExpression(p.getFirst(base + "Expression"));
            query.setLabel(p.getFirst(base + "Label"));
            query.setPeriod(parseMetricPeriod(p.getFirst(base + "Period"),
                    "Metrics.member." + i + ".Period"));
            query.setReturnData(parseOptionalBoolean(
                    p.getFirst(base + "ReturnData"), "ReturnData"));
            String stat = p.getFirst(base + "MetricStat.Stat");
            if (stat != null) {
                ScalingPolicy.TargetTrackingMetricStat metricStat =
                        new ScalingPolicy.TargetTrackingMetricStat();
                metricStat.setStat(stat);
                metricStat.setUnit(p.getFirst(base + "MetricStat.Unit"));
                metricStat.setPeriod(parseMetricPeriod(
                        p.getFirst(base + "MetricStat.Period"), "MetricStat.Period"));
                ScalingPolicy.Metric metric = new ScalingPolicy.Metric();
                metric.setNamespace(p.getFirst(base + "MetricStat.Metric.Namespace"));
                metric.setMetricName(p.getFirst(base + "MetricStat.Metric.MetricName"));
                List<ScalingPolicy.MetricDimension> metricDimensions = new ArrayList<>();
                String dimensionBase = base + "MetricStat.Metric.Dimensions.member.";
                for (int d = 1; p.getFirst(dimensionBase + d + ".Name") != null; d++) {
                    ScalingPolicy.MetricDimension dimension = new ScalingPolicy.MetricDimension();
                    dimension.setName(p.getFirst(dimensionBase + d + ".Name"));
                    dimension.setValue(p.getFirst(dimensionBase + d + ".Value"));
                    metricDimensions.add(dimension);
                }
                metric.setDimensions(metricDimensions);
                metricStat.setMetric(metric);
                query.setMetricStat(metricStat);
            }
            queries.add(query);
        }
        return queries;
    }

    private static void appendTargetTrackingConfigurationXml(
            XmlBuilder xml, ScalingPolicy.TargetTrackingConfiguration configuration) {
        if (configuration == null) {
            return;
        }
        xml.start("TargetTrackingConfiguration");
        ScalingPolicy.PredefinedMetricSpecification predefinedMetric =
                configuration.getPredefinedMetricSpecification();
        if (predefinedMetric != null) {
            xml.start("PredefinedMetricSpecification");
            if (predefinedMetric.getPredefinedMetricType() != null) {
                xml.elem("PredefinedMetricType", predefinedMetric.getPredefinedMetricType());
            }
            if (predefinedMetric.getResourceLabel() != null) {
                xml.elem("ResourceLabel", predefinedMetric.getResourceLabel());
            }
            xml.end("PredefinedMetricSpecification");
        }
        appendCustomizedMetricSpecificationXml(xml, configuration.getCustomizedMetricSpecification());
        if (configuration.getTargetValue() != null) {
            xml.elem("TargetValue", String.valueOf(configuration.getTargetValue()));
        }
        if (configuration.getDisableScaleIn() != null) {
            xml.elem("DisableScaleIn", String.valueOf(configuration.getDisableScaleIn()));
        }
        xml.end("TargetTrackingConfiguration");
    }

    private static void appendCustomizedMetricSpecificationXml(
            XmlBuilder xml, ScalingPolicy.CustomizedMetricSpecification spec) {
        if (spec == null) {
            return;
        }
        xml.start("CustomizedMetricSpecification");
        if (!spec.getDimensions().isEmpty()) {
            xml.start("Dimensions");
            for (ScalingPolicy.MetricDimension dimension : spec.getDimensions()) {
                xml.start("member")
                   .elem("Name", dimension.getName())
                   .elem("Value", dimension.getValue())
                   .end("member");
            }
            xml.end("Dimensions");
        }
        if (spec.getMetricName() != null) { xml.elem("MetricName", spec.getMetricName()); }
        if (spec.getNamespace() != null) { xml.elem("Namespace", spec.getNamespace()); }
        if (spec.getStatistic() != null) { xml.elem("Statistic", spec.getStatistic()); }
        if (spec.getUnit() != null) { xml.elem("Unit", spec.getUnit()); }
        if (spec.getPeriod() != null) { xml.elem("Period", String.valueOf(spec.getPeriod())); }
        appendMetricDataQueriesXml(xml, spec.getMetrics());
        xml.end("CustomizedMetricSpecification");
    }

    private static void appendMetricDataQueriesXml(
            XmlBuilder xml, List<ScalingPolicy.TargetTrackingMetricDataQuery> queries) {
        if (queries == null || queries.isEmpty()) {
            return;
        }
        xml.start("Metrics");
        for (ScalingPolicy.TargetTrackingMetricDataQuery query : queries) {
            xml.start("member").elem("Id", query.getId());
            if (query.getExpression() != null) { xml.elem("Expression", query.getExpression()); }
            if (query.getLabel() != null) { xml.elem("Label", query.getLabel()); }
            if (query.getPeriod() != null) {
                xml.elem("Period", String.valueOf(query.getPeriod()));
            }
            if (query.getReturnData() != null) {
                xml.elem("ReturnData", String.valueOf(query.getReturnData()));
            }
            ScalingPolicy.TargetTrackingMetricStat stat = query.getMetricStat();
            if (stat != null) {
                xml.start("MetricStat");
                ScalingPolicy.Metric metric = stat.getMetric();
                if (metric != null) {
                    xml.start("Metric")
                       .elem("Namespace", metric.getNamespace())
                       .elem("MetricName", metric.getMetricName());
                    if (!metric.getDimensions().isEmpty()) {
                        xml.start("Dimensions");
                        for (ScalingPolicy.MetricDimension dimension : metric.getDimensions()) {
                            xml.start("member")
                               .elem("Name", dimension.getName())
                               .elem("Value", dimension.getValue())
                               .end("member");
                        }
                        xml.end("Dimensions");
                    }
                    xml.end("Metric");
                }
                xml.elem("Stat", stat.getStat());
                if (stat.getUnit() != null) { xml.elem("Unit", stat.getUnit()); }
                if (stat.getPeriod() != null) { xml.elem("Period", String.valueOf(stat.getPeriod())); }
                xml.end("MetricStat");
            }
            xml.end("member");
        }
        xml.end("Metrics");
    }

    // ── Activities ────────────────────────────────────────────────────────────

    private Response handleDescribeScalingActivities(MultivaluedMap<String, String> p, String region) {
        List<ScalingActivity> activities = service.describeScalingActivities(
                region, p.getFirst("AutoScalingGroupName"), indexedMembers(p, "ActivityIds"),
                p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeScalingActivitiesResponse", NS)
                  .start("DescribeScalingActivitiesResult")
                    .start("Activities");
        for (ScalingActivity a : activities) {
            appendActivityXml(xml, a);
        }
        xml.end("Activities")
           .end("DescribeScalingActivitiesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeScalingActivitiesResponse");
        return ok(xml.build());
    }

    private static void appendActivityXml(XmlBuilder xml, ScalingActivity a) {
        xml.start("member")
           .elem("ActivityId", a.getActivityId())
           .elem("AutoScalingGroupName", a.getAutoScalingGroupName())
           .elem("StatusCode", a.getStatusCode())
           .elem("Progress", String.valueOf(a.getProgress()))
           .elem("StartTime", ISO_FMT.format(a.getStartTime()));
        if (a.getDescription() != null) { xml.elem("Description", a.getDescription()); }
        if (a.getCause() != null) { xml.elem("Cause", a.getCause()); }
        if (a.getEndTime() != null) { xml.elem("EndTime", ISO_FMT.format(a.getEndTime())); }
        if (a.getStatusMessage() != null) { xml.elem("StatusMessage", a.getStatusMessage()); }
        xml.end("member");
    }

    // ── Metadata responses ────────────────────────────────────────────────────

    private Response handleDescribeNotificationTypes() {
        return ok(new XmlBuilder()
                .start("DescribeAutoScalingNotificationTypesResponse", NS)
                  .start("DescribeAutoScalingNotificationTypesResult")
                    .start("AutoScalingNotificationTypes")
                      .raw(notificationTypes())
                    .end("AutoScalingNotificationTypes")
                  .end("DescribeAutoScalingNotificationTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeAutoScalingNotificationTypesResponse").build());
    }

    private static String notificationTypes() {
        XmlBuilder xml = new XmlBuilder();
        for (AutoScalingNotifications.Type type : AutoScalingNotifications.Type.values()) {
            xml.elem("member", type.event());
        }
        return xml.build();
    }

    private Response handlePutNotificationConfiguration(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("PutNotificationConfiguration", p);
        notifications.put(region, p.getFirst("AutoScalingGroupName"), p.getFirst("TopicARN"),
                memberList(p, "NotificationTypes"));
        return emptyResponse("PutNotificationConfigurationResponse");
    }

    private Response handleDeleteNotificationConfiguration(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("DeleteNotificationConfiguration", p);
        notifications.delete(region, p.getFirst("AutoScalingGroupName"), p.getFirst("TopicARN"));
        return emptyResponse("DeleteNotificationConfigurationResponse");
    }

    private Response emptyResponse(String name) {
        return ok(new XmlBuilder().start(name, NS).raw(AwsQueryResponse.responseMetadata()).end(name).build());
    }

    private Response handleDescribeNotificationConfigurations(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("DescribeNotificationConfigurations", p);
        PaginatedResult<AutoScalingNotifications.Configuration> page = notifications.describe(region,
                memberList(p, "AutoScalingGroupNames"), nullableIntParam(p, "MaxRecords"), p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeNotificationConfigurationsResponse", NS)
                  .start("DescribeNotificationConfigurationsResult")
                    .start("NotificationConfigurations");
        for (AutoScalingNotifications.Configuration configuration : page.items()) {
            xml.start("member")
               .elem("AutoScalingGroupName", configuration.group())
               .elem("TopicARN", configuration.topicArn())
               .elem("NotificationType", configuration.type())
               .end("member");
        }
        xml.end("NotificationConfigurations");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return ok(xml.end("DescribeNotificationConfigurationsResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeNotificationConfigurationsResponse").build());
    }

    private Response handleDescribeScalingProcessTypes() {
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeScalingProcessTypesResponse", NS)
                  .start("DescribeScalingProcessTypesResult")
                    .start("Processes");
        for (String process : AutoScalingService.ALL_SCALING_PROCESSES.stream().sorted().toList()) {
            xml.start("member").elem("ProcessName", process).end("member");
        }
        return ok(xml.end("Processes")
                  .end("DescribeScalingProcessTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeScalingProcessTypesResponse").build());
    }

    private Response handlePutAccountSetting(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("PutAccountSetting", p);
        service.putAccountSetting(region, p.getFirst("Name"), p.getFirst("Value"));
        return ok(new XmlBuilder()
                .start("PutAccountSettingResponse", NS)
                  .start("PutAccountSettingResult").end("PutAccountSettingResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("PutAccountSettingResponse").build());
    }

    private Response handleDescribeAccountSettings(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("DescribeAccountSettings", p);
        PaginatedResult<AutoScalingService.AccountSetting> page = service.describeAccountSettings(region,
                p.getFirst("Name"), nullableIntParam(p, "MaxRecords"), p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeAccountSettingsResponse", NS)
                  .start("DescribeAccountSettingsResult")
                    .start("Settings");
        for (AutoScalingService.AccountSetting setting : page.items()) {
            xml.start("member")
               .elem("Name", setting.name())
               .elem("Value", setting.value())
               .elem("EnforcementType", setting.enforcementType())
               .end("member");
        }
        xml.end("Settings");
        if (page.nextToken() != null) {
            xml.elem("NextToken", page.nextToken());
        }
        return ok(xml.end("DescribeAccountSettingsResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeAccountSettingsResponse").build());
    }

    private Response handleDescribeTerminationPolicyTypes() {
        return ok(new XmlBuilder()
                .start("DescribeTerminationPolicyTypesResponse", NS)
                  .start("DescribeTerminationPolicyTypesResult")
                    .start("TerminationPolicyTypes")
                      .elem("member", "Default")
                      .elem("member", "OldestInstance")
                      .elem("member", "NewestInstance")
                      .elem("member", "OldestLaunchConfiguration")
                      .elem("member", "ClosestToNextInstanceHour")
                    .end("TerminationPolicyTypes")
                  .end("DescribeTerminationPolicyTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeTerminationPolicyTypesResponse").build());
    }

    private Response handleDescribeAdjustmentTypes() {
        return ok(new XmlBuilder()
                .start("DescribeAdjustmentTypesResponse", NS)
                  .start("DescribeAdjustmentTypesResult")
                    .start("AdjustmentTypes")
                      .elem("member", "ChangeInCapacity")
                      .elem("member", "ExactCapacity")
                      .elem("member", "PercentChangeInCapacity")
                    .end("AdjustmentTypes")
                  .end("DescribeAdjustmentTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeAdjustmentTypesResponse").build());
    }

    private Response handleDescribeAccountLimits() {
        return ok(new XmlBuilder()
                .start("DescribeAccountLimitsResponse", NS)
                  .start("DescribeAccountLimitsResult")
                    .elem("MaxNumberOfAutoScalingGroups", "200")
                    .elem("MaxNumberOfLaunchConfigurations", "200")
                    .elem("NumberOfAutoScalingGroups", "0")
                    .elem("NumberOfLaunchConfigurations", "0")
                  .end("DescribeAccountLimitsResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeAccountLimitsResponse").build());
    }

    private Response handleDescribeLifecycleHookTypes() {
        return ok(new XmlBuilder()
                .start("DescribeLifecycleHookTypesResponse", NS)
                  .start("DescribeLifecycleHookTypesResult")
                    .start("LifecycleHookTypes")
                      .elem("member", "autoscaling:EC2_INSTANCE_LAUNCHING")
                      .elem("member", "autoscaling:EC2_INSTANCE_TERMINATING")
                    .end("LifecycleHookTypes")
                  .end("DescribeLifecycleHookTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeLifecycleHookTypesResponse").build());
    }

    private Response handleDescribeMetricCollectionTypes() {
        return ok(new XmlBuilder()
                .start("DescribeMetricCollectionTypesResponse", NS)
                  .start("DescribeMetricCollectionTypesResult")
                    .start("Metrics")
                      .elem("member", "GroupMinSize")
                      .elem("member", "GroupMaxSize")
                      .elem("member", "GroupDesiredCapacity")
                      .elem("member", "GroupInServiceInstances")
                      .elem("member", "GroupTotalInstances")
                    .end("Metrics")
                    .start("Granularities")
                      .elem("member", "1Minute")
                    .end("Granularities")
                  .end("DescribeMetricCollectionTypesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DescribeMetricCollectionTypesResponse").build());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private List<String> memberList(MultivaluedMap<String, String> p, String prefix) {
        List<String> result = new ArrayList<>();
        for (int i = 1; ; i++) {
            String val = p.getFirst(prefix + ".member." + i);
            if (val == null) { break; }
            result.add(val);
        }
        return result;
    }

    private List<String> commaList(String value) {
        if (value == null || value.isBlank()) {
            return List.of();
        }
        return Arrays.stream(value.split(","))
                .map(String::trim)
                .filter(item -> !item.isEmpty())
                .toList();
    }

    private MixedInstancesPolicy parseMixedInstancesPolicy(MultivaluedMap<String, String> p) {
        if (!hasAnyPrefix(p, "MixedInstancesPolicy.")) {
            return null;
        }
        MixedInstancesPolicy policy = new MixedInstancesPolicy();

        MixedInstancesPolicy.LaunchTemplate launchTemplate = new MixedInstancesPolicy.LaunchTemplate();
        MixedInstancesPolicy.LaunchTemplateSpecification specification =
                new MixedInstancesPolicy.LaunchTemplateSpecification();
        specification.setLaunchTemplateId(p.getFirst(
                "MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateId"));
        specification.setLaunchTemplateName(p.getFirst(
                "MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.LaunchTemplateName"));
        specification.setVersion(p.getFirst(
                "MixedInstancesPolicy.LaunchTemplate.LaunchTemplateSpecification.Version"));
        if (specification.getLaunchTemplateId() != null
                || specification.getLaunchTemplateName() != null
                || specification.getVersion() != null) {
            launchTemplate.setLaunchTemplateSpecification(specification);
        }
        launchTemplate.setOverrides(parseMixedLaunchTemplateOverrides(p));
        if (launchTemplate.getLaunchTemplateSpecification() != null || !launchTemplate.getOverrides().isEmpty()) {
            policy.setLaunchTemplate(launchTemplate);
        }

        MixedInstancesPolicy.InstancesDistribution distribution =
                new MixedInstancesPolicy.InstancesDistribution();
        distribution.setOnDemandBaseCapacity(nullableIntParam(
                p, "MixedInstancesPolicy.InstancesDistribution.OnDemandBaseCapacity"));
        distribution.setOnDemandPercentageAboveBaseCapacity(nullableIntParam(
                p, "MixedInstancesPolicy.InstancesDistribution.OnDemandPercentageAboveBaseCapacity"));
        distribution.setSpotAllocationStrategy(
                p.getFirst("MixedInstancesPolicy.InstancesDistribution.SpotAllocationStrategy"));
        if (distribution.getOnDemandBaseCapacity() != null
                || distribution.getOnDemandPercentageAboveBaseCapacity() != null
                || distribution.getSpotAllocationStrategy() != null) {
            policy.setInstancesDistribution(distribution);
        }
        return policy;
    }

    private static boolean hasAnyPrefix(MultivaluedMap<String, String> p, String prefix) {
        for (String key : p.keySet()) {
            if (key.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    // An override that sets only InstanceRequirements is legal, and mutually exclusive with
    // InstanceType, so InstanceType's presence cannot be the loop's "is there another override"
    // signal. Using it as one dropped the whole Overrides list rather than one member of it.
    private List<MixedInstancesPolicy.LaunchTemplateOverride> parseMixedLaunchTemplateOverrides(
            MultivaluedMap<String, String> p) {
        List<MixedInstancesPolicy.LaunchTemplateOverride> result = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "MixedInstancesPolicy.LaunchTemplate.Overrides.member." + i;
            if (!hasAnyPrefix(p, prefix + ".")) {
                break;
            }
            MixedInstancesPolicy.LaunchTemplateOverride override =
                    new MixedInstancesPolicy.LaunchTemplateOverride();
            override.setInstanceType(p.getFirst(prefix + ".InstanceType"));
            override.setWeightedCapacity(p.getFirst(prefix + ".WeightedCapacity"));
            override.setInstanceRequirements(parseInstanceRequirements(p, prefix + ".InstanceRequirements"));
            result.add(override);
        }
        return result;
    }

    private MixedInstancesPolicy.InstanceRequirements parseInstanceRequirements(
            MultivaluedMap<String, String> p, String prefix) {
        if (!hasAnyPrefix(p, prefix + ".")) {
            return null;
        }
        MixedInstancesPolicy.InstanceRequirements requirements =
                new MixedInstancesPolicy.InstanceRequirements();
        requirements.setVCpuCount(parseIntRange(p, prefix + ".VCpuCount"));
        requirements.setMemoryMiB(parseIntRange(p, prefix + ".MemoryMiB"));
        requirements.setNetworkInterfaceCount(parseIntRange(p, prefix + ".NetworkInterfaceCount"));
        requirements.setAcceleratorCount(parseIntRange(p, prefix + ".AcceleratorCount"));
        requirements.setAcceleratorTotalMemoryMiB(parseIntRange(p, prefix + ".AcceleratorTotalMemoryMiB"));
        requirements.setBaselineEbsBandwidthMbps(parseIntRange(p, prefix + ".BaselineEbsBandwidthMbps"));
        requirements.setMemoryGiBPerVCpu(parseDoubleRange(p, prefix + ".MemoryGiBPerVCpu"));
        requirements.setTotalLocalStorageGB(parseDoubleRange(p, prefix + ".TotalLocalStorageGB"));
        requirements.setNetworkBandwidthGbps(parseDoubleRange(p, prefix + ".NetworkBandwidthGbps"));
        requirements.setCpuManufacturers(memberList(p, prefix + ".CpuManufacturers"));
        requirements.setExcludedInstanceTypes(memberList(p, prefix + ".ExcludedInstanceTypes"));
        requirements.setInstanceGenerations(memberList(p, prefix + ".InstanceGenerations"));
        requirements.setLocalStorageTypes(memberList(p, prefix + ".LocalStorageTypes"));
        requirements.setAcceleratorTypes(memberList(p, prefix + ".AcceleratorTypes"));
        requirements.setAcceleratorManufacturers(memberList(p, prefix + ".AcceleratorManufacturers"));
        requirements.setAcceleratorNames(memberList(p, prefix + ".AcceleratorNames"));
        requirements.setAllowedInstanceTypes(memberList(p, prefix + ".AllowedInstanceTypes"));
        requirements.setSpotMaxPricePercentageOverLowestPrice(parseOptionalInt(p.getFirst(prefix + ".SpotMaxPricePercentageOverLowestPrice"), prefix + ".SpotMaxPricePercentageOverLowestPrice"));
        requirements.setMaxSpotPriceAsPercentageOfOptimalOnDemandPrice(parseOptionalInt(p.getFirst(prefix + ".MaxSpotPriceAsPercentageOfOptimalOnDemandPrice"), prefix + ".MaxSpotPriceAsPercentageOfOptimalOnDemandPrice"));
        requirements.setOnDemandMaxPricePercentageOverLowestPrice(parseOptionalInt(p.getFirst(prefix + ".OnDemandMaxPricePercentageOverLowestPrice"), prefix + ".OnDemandMaxPricePercentageOverLowestPrice"));
        requirements.setBareMetal(p.getFirst(prefix + ".BareMetal"));
        requirements.setBurstablePerformance(p.getFirst(prefix + ".BurstablePerformance"));
        requirements.setLocalStorage(p.getFirst(prefix + ".LocalStorage"));
        requirements.setRequireHibernateSupport(parseOptionalBoolean(p.getFirst(prefix + ".RequireHibernateSupport"), prefix + ".RequireHibernateSupport"));
        return requirements.isEmpty() ? null : requirements;
    }

    private MixedInstancesPolicy.IntRange parseIntRange(MultivaluedMap<String, String> p, String prefix) {
        Integer min = parseOptionalInt(p.getFirst(prefix + ".Min"), prefix + ".Min");
        Integer max = parseOptionalInt(p.getFirst(prefix + ".Max"), prefix + ".Max");
        if (min == null && max == null) {
            return null;
        }
        MixedInstancesPolicy.IntRange range = new MixedInstancesPolicy.IntRange();
        range.setMin(min);
        range.setMax(max);
        return range;
    }

    private MixedInstancesPolicy.DoubleRange parseDoubleRange(MultivaluedMap<String, String> p, String prefix) {
        Double min = nullableDoubleParam(p, prefix + ".Min");
        Double max = nullableDoubleParam(p, prefix + ".Max");
        if (min == null && max == null) {
            return null;
        }
        MixedInstancesPolicy.DoubleRange range = new MixedInstancesPolicy.DoubleRange();
        range.setMin(min);
        range.setMax(max);
        return range;
    }

    private AsgOptionalFields parseAsgOptionalFields(MultivaluedMap<String, String> p) {
        return new AsgOptionalFields(
                p.getFirst("DesiredCapacityType"),
                nullableBoolParam(p, "CapacityRebalance"),
                parseOptionalInt(p.getFirst("MaxInstanceLifetime"), "MaxInstanceLifetime"),
                parseOptionalInt(p.getFirst("DefaultInstanceWarmup"), "DefaultInstanceWarmup"),
                p.getFirst("ServiceLinkedRoleARN"),
                parseInstanceMaintenancePolicy(p),
                parseAvailabilityZoneDistribution(p),
                parseCapacityReservationSpecification(p));
    }

    private InstanceMaintenancePolicy parseInstanceMaintenancePolicy(MultivaluedMap<String, String> p) {
        if (!hasAnyPrefix(p, "InstanceMaintenancePolicy.")) {
            return null;
        }
        return new InstanceMaintenancePolicy(
                parseOptionalInt(p.getFirst("InstanceMaintenancePolicy.MinHealthyPercentage"),
                        "InstanceMaintenancePolicy.MinHealthyPercentage"),
                parseOptionalInt(p.getFirst("InstanceMaintenancePolicy.MaxHealthyPercentage"),
                        "InstanceMaintenancePolicy.MaxHealthyPercentage"));
    }

    private AvailabilityZoneDistribution parseAvailabilityZoneDistribution(MultivaluedMap<String, String> p) {
        String strategy = p.getFirst("AvailabilityZoneDistribution.CapacityDistributionStrategy");
        return strategy != null ? new AvailabilityZoneDistribution(strategy) : null;
    }

    private CapacityReservationSpecification parseCapacityReservationSpecification(
            MultivaluedMap<String, String> p) {
        String prefix = "CapacityReservationSpecification.";
        if (!hasAnyPrefix(p, prefix)) {
            return null;
        }
        CapacityReservationSpecification specification = new CapacityReservationSpecification();
        specification.setCapacityReservationPreference(p.getFirst(prefix + "CapacityReservationPreference"));
        specification.setCapacityReservationIds(
                indexedMembers(p, prefix + "CapacityReservationTarget.CapacityReservationIds"));
        specification.setCapacityReservationResourceGroupArns(
                indexedMembers(p, prefix + "CapacityReservationTarget.CapacityReservationResourceGroupArns"));
        return specification;
    }

    private List<String> indexedMembers(MultivaluedMap<String, String> params, String prefix) {
        String memberPrefix = prefix + ".member.";
        return params.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(memberPrefix))
                .filter(entry -> entry.getKey().substring(memberPrefix.length()).matches("[1-9][0-9]*"))
                .sorted(Comparator.comparingInt((Map.Entry<String, List<String>> entry) -> entry.getKey().length())
                        .thenComparing(Map.Entry::getKey))
                .flatMap(entry -> entry.getValue().stream())
                .toList();
    }

    private ParsedTags parseTags(MultivaluedMap<String, String> p) {
        Map<String, String> tags = new LinkedHashMap<>();
        Map<String, Boolean> propagateAtLaunch = new LinkedHashMap<>();
        for (TagRequest tag : parseTagRequests(p)) {
            tags.put(tag.key(), tag.value());
            propagateAtLaunch.put(tag.key(), tag.propagateAtLaunch() == null || tag.propagateAtLaunch());
        }
        return new ParsedTags(tags, propagateAtLaunch);
    }

    private List<TagRequest> parseTagRequests(MultivaluedMap<String, String> p) {
        List<TagRequest> result = new ArrayList<>();
        for (IndexedMember member : AwsQueryLists.members(p, "Tags", null)) {
            String prefix = member.prefix();
            String flag = p.getFirst(prefix + ".PropagateAtLaunch");
            Boolean propagateAtLaunch = flag == null ? null : AwsQueryBooleans.parse(flag);
            String key = p.getFirst(prefix + ".Key");
            if (key == null) {
                throw new AwsException("ValidationError", prefix + ".Key is required", 400);
            }
            String resourceId = p.getFirst(prefix + ".ResourceId");
            String resourceType = p.getFirst(prefix + ".ResourceType");
            String value = p.getFirst(prefix + ".Value");
            result.add(new TagRequest(prefix, resourceId, resourceType, key,
                    value != null ? value : "", propagateAtLaunch));
        }
        return result;
    }

    private record TagRequest(String prefix, String resourceId, String resourceType,
                              String key, String value, Boolean propagateAtLaunch) {}

    private record ParsedTags(Map<String, String> tags, Map<String, Boolean> propagateAtLaunch) {}

    private InstanceRefresh parseInstanceRefresh(MultivaluedMap<String, String> p) {
        InstanceRefresh refresh = new InstanceRefresh();
        refresh.setStrategy(p.getFirst("Strategy"));
        refresh.setDesiredLaunchTemplateId(p.getFirst("DesiredConfiguration.LaunchTemplate.LaunchTemplateId"));
        refresh.setDesiredLaunchTemplateName(p.getFirst("DesiredConfiguration.LaunchTemplate.LaunchTemplateName"));
        refresh.setDesiredLaunchTemplateVersion(p.getFirst("DesiredConfiguration.LaunchTemplate.Version"));
        refresh.setMinHealthyPercentage(nullableIntParam(p, "Preferences.MinHealthyPercentage"));
        refresh.setMaxHealthyPercentage(nullableIntParam(p, "Preferences.MaxHealthyPercentage"));
        refresh.setInstanceWarmup(nullableIntParam(p, "Preferences.InstanceWarmup"));
        refresh.setSkipMatching(nullableBoolParam(p, "Preferences.SkipMatching"));
        refresh.setAutoRollback(nullableBoolParam(p, "Preferences.AutoRollback"));
        refresh.setScaleInProtectedInstances(p.getFirst("Preferences.ScaleInProtectedInstances"));
        refresh.setStandbyInstances(p.getFirst("Preferences.StandbyInstances"));
        refresh.setCheckpointDelay(nullableIntParam(p, "Preferences.CheckpointDelay"));
        refresh.setBakeTime(nullableIntParam(p, "Preferences.BakeTime"));
        refresh.setCheckpointPercentages(memberIntList(p, "Preferences.CheckpointPercentages"));
        return refresh;
    }

    private List<Integer> memberIntList(MultivaluedMap<String, String> p, String prefix) {
        List<Integer> result = new ArrayList<>();
        for (String value : memberList(p, prefix)) {
            try {
                result.add(Integer.parseInt(value));
            } catch (NumberFormatException ignored) {
                // Keep Query parsing permissive like the existing integer helpers.
            }
        }
        return result;
    }

    private int intParam(MultivaluedMap<String, String> p, String key, int defaultValue) {
        String val = p.getFirst(key);
        if (val == null || val.isBlank()) { return defaultValue; }
        try { return Integer.parseInt(val); } catch (NumberFormatException e) { return defaultValue; }
    }

    // ── Suspend/resume scaling processes ────────────────────────────────────

    private Response handleSuspendProcesses(MultivaluedMap<String, String> p, String region) {
        service.suspendProcesses(region,
                p.getFirst("AutoScalingGroupName"),
                memberList(p, "ScalingProcesses"));
        return ok(new XmlBuilder()
                .start("SuspendProcessesResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("SuspendProcessesResponse").build());
    }

    private Response handleResumeProcesses(MultivaluedMap<String, String> p, String region) {
        service.resumeProcesses(region,
                p.getFirst("AutoScalingGroupName"),
                memberList(p, "ScalingProcesses"));
        return ok(new XmlBuilder()
                .start("ResumeProcessesResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("ResumeProcessesResponse").build());
    }

    // ── Warm pools ──────────────────────────────────────────────────────────
    // Parsed against botocore's autoscaling/2011-01-01/service-2.json
    // (PutWarmPoolType, DescribeWarmPoolType, DescribeWarmPoolAnswer,
    // DeleteWarmPoolType, WarmPoolConfiguration, InstanceReusePolicy) rather than
    // docs prose - see AutoScalingService's warm-pool section for the
    // full-replace-with-defaults rationale behind PutWarmPool's parsing here.

    private Response handlePutWarmPool(MultivaluedMap<String, String> p, String region) {
        service.putWarmPool(region,
                p.getFirst("AutoScalingGroupName"),
                nullableIntParam(p, "MaxGroupPreparedCapacity"),
                nullableIntParam(p, "MinSize"),
                p.getFirst("PoolState"),
                nullableBoolParam(p, "InstanceReusePolicy.ReuseOnScaleIn"));
        return ok(new XmlBuilder()
                .start("PutWarmPoolResponse", NS)
                  .start("PutWarmPoolResult").end("PutWarmPoolResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("PutWarmPoolResponse").build());
    }

    private Response handleDescribeWarmPool(MultivaluedMap<String, String> p, String region) {
        WarmPoolConfiguration pool = service.describeWarmPool(region, p.getFirst("AutoScalingGroupName"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeWarmPoolResponse", NS)
                  .start("DescribeWarmPoolResult");
        appendWarmPoolConfigurationXml(xml, pool);
        xml.start("Instances").end("Instances")
           .end("DescribeWarmPoolResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeWarmPoolResponse");
        return ok(xml.build());
    }

    private static void appendWarmPoolConfigurationXml(XmlBuilder xml, WarmPoolConfiguration pool) {
        if (pool == null) {
            return;
        }
        xml.start("WarmPoolConfiguration");
        if (pool.getMaxGroupPreparedCapacity() != null) {
            xml.elem("MaxGroupPreparedCapacity", String.valueOf(pool.getMaxGroupPreparedCapacity()));
        }
        xml.elem("MinSize", String.valueOf(pool.getMinSize()))
           .elem("PoolState", pool.getPoolState())
           .start("InstanceReusePolicy")
             .elem("ReuseOnScaleIn", String.valueOf(pool.isReuseOnScaleIn()))
           .end("InstanceReusePolicy")
           .end("WarmPoolConfiguration");
    }

    private Response handleDeleteWarmPool(MultivaluedMap<String, String> p, String region) {
        service.deleteWarmPool(region,
                p.getFirst("AutoScalingGroupName"),
                "true".equalsIgnoreCase(p.getFirst("ForceDelete")));
        return ok(new XmlBuilder()
                .start("DeleteWarmPoolResponse", NS)
                  .start("DeleteWarmPoolResult").end("DeleteWarmPoolResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteWarmPoolResponse").build());
    }

    // ── Traffic sources ─────────────────────────────────────────────────────
    // AWS's own DescribeTrafficSources doc page example shows a bare, unwrapped
    // <TrafficSources> element per item, which reads as a flattened list - but
    // botocore's actual service-2.json models the TrafficSources list WITHOUT
    // "flattened": true and with member locationName "member" like every other
    // list in this API, so the wire shape is the normal
    // <TrafficSources><member>...</member></TrafficSources>. The doc page's
    // example was simply wrong; trusting it verbatim left the AWS provider's own
    // post-create waiter polling DescribeTrafficSources and never finding the
    // resource it had just attached - the actual wire format, not the docs, is
    // the source of truth here.

    private Response handleAttachTrafficSources(MultivaluedMap<String, String> p, String region) {
        service.attachTrafficSources(region, p.getFirst("AutoScalingGroupName"), parseTrafficSources(p));
        return ok(new XmlBuilder()
                .start("AttachTrafficSourcesResponse", NS)
                  .start("AttachTrafficSourcesResult").end("AttachTrafficSourcesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("AttachTrafficSourcesResponse").build());
    }

    private Response handleDetachTrafficSources(MultivaluedMap<String, String> p, String region) {
        service.detachTrafficSources(region, p.getFirst("AutoScalingGroupName"), parseTrafficSources(p));
        return ok(new XmlBuilder()
                .start("DetachTrafficSourcesResponse", NS)
                  .start("DetachTrafficSourcesResult").end("DetachTrafficSourcesResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DetachTrafficSourcesResponse").build());
    }

    private Response handleDescribeTrafficSources(MultivaluedMap<String, String> p, String region) {
        Map<String, String> sources = service.describeTrafficSources(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("TrafficSourceType"),
                nullableIntParam(p, "MaxRecords"), p.getFirst("NextToken"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeTrafficSourcesResponse", NS)
                  .start("DescribeTrafficSourcesResult")
                    .start("TrafficSources");
        sources.forEach((identifier, type) -> xml.start("member")
               .elem("Identifier", identifier)
               .elem("State", "InService")
               .elem("Type", type)
               .end("member"));
        xml.end("TrafficSources")
           .end("DescribeTrafficSourcesResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeTrafficSourcesResponse");
        return ok(xml.build());
    }

    private List<AutoScalingService.TrafficSourceIdentifier> parseTrafficSources(MultivaluedMap<String, String> p) {
        List<AutoScalingService.TrafficSourceIdentifier> result = new ArrayList<>();
        for (int i = 1; ; i++) {
            String identifier = p.getFirst("TrafficSources.member." + i + ".Identifier");
            if (identifier == null) { break; }
            String type = p.getFirst("TrafficSources.member." + i + ".Type");
            result.add(new AutoScalingService.TrafficSourceIdentifier(identifier, type));
        }
        return result;
    }

    // ── Scheduled actions ───────────────────────────────────────────────────

    private Response handlePutScheduledUpdateGroupAction(MultivaluedMap<String, String> p, String region) {
        service.putScheduledUpdateGroupAction(region,
                p.getFirst("AutoScalingGroupName"),
                p.getFirst("ScheduledActionName"),
                parseInstant("StartTime", p.getFirst("StartTime")),
                parseInstant("EndTime", p.getFirst("EndTime")),
                p.getFirst("Recurrence"),
                p.getFirst("TimeZone"),
                nullableIntParam(p, "MinSize"),
                nullableIntParam(p, "MaxSize"),
                nullableIntParam(p, "DesiredCapacity"));
        return ok(new XmlBuilder()
                .start("PutScheduledUpdateGroupActionResponse", NS)
                  .start("PutScheduledUpdateGroupActionResult").end("PutScheduledUpdateGroupActionResult")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("PutScheduledUpdateGroupActionResponse").build());
    }

    private Response handleBatchPutScheduledUpdateGroupAction(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("BatchPutScheduledUpdateGroupAction", p);
        List<AutoScalingService.ScheduledActionRequest> requests =
                AwsQueryLists.members(p, "ScheduledUpdateGroupActions", null).stream()
                        .map(member -> scheduledActionRequest(p, member.prefix() + "."))
                        .toList();
        return failedScheduledActions("BatchPutScheduledUpdateGroupAction", "FailedScheduledUpdateGroupActions",
                service.batchPutScheduledUpdateGroupAction(region, p.getFirst("AutoScalingGroupName"), requests));
    }

    private AutoScalingService.ScheduledActionRequest scheduledActionRequest(MultivaluedMap<String, String> p,
                                                                             String prefix) {
        return new AutoScalingService.ScheduledActionRequest(
                p.getFirst(prefix + "ScheduledActionName"),
                parseInstant("StartTime", p.getFirst(prefix + "StartTime")),
                parseInstant("EndTime", p.getFirst(prefix + "EndTime")),
                p.getFirst(prefix + "Recurrence"),
                p.getFirst(prefix + "TimeZone"),
                nullableIntParam(p, prefix + "MinSize"),
                nullableIntParam(p, prefix + "MaxSize"),
                nullableIntParam(p, prefix + "DesiredCapacity"));
    }

    private Response handleBatchDeleteScheduledAction(MultivaluedMap<String, String> p, String region) {
        AutoScalingRequestShapes.check("BatchDeleteScheduledAction", p);
        return failedScheduledActions("BatchDeleteScheduledAction", "FailedScheduledActions",
                service.batchDeleteScheduledAction(region, p.getFirst("AutoScalingGroupName"),
                        memberList(p, "ScheduledActionNames")));
    }

    private Response failedScheduledActions(String operation, String list,
                                            List<AutoScalingService.FailedScheduledAction> failed) {
        XmlBuilder xml = new XmlBuilder().start(operation + "Response", NS).start(operation + "Result").start(list);
        for (AutoScalingService.FailedScheduledAction action : failed) {
            xml.start("member")
               .elem("ScheduledActionName", action.name())
               .elem("ErrorCode", action.errorCode())
               .elem("ErrorMessage", action.errorMessage())
               .end("member");
        }
        return ok(xml.end(list).end(operation + "Result").raw(AwsQueryResponse.responseMetadata())
                .end(operation + "Response").build());
    }

    private Response handleDeleteScheduledAction(MultivaluedMap<String, String> p, String region) {
        service.deleteScheduledAction(region,
                p.getFirst("AutoScalingGroupName"), p.getFirst("ScheduledActionName"));
        return ok(new XmlBuilder()
                .start("DeleteScheduledActionResponse", NS)
                  .raw(AwsQueryResponse.responseMetadata())
                .end("DeleteScheduledActionResponse").build());
    }

    private Response handleDescribeScheduledActions(MultivaluedMap<String, String> p, String region) {
        List<ScheduledAction> actions = service.describeScheduledActions(
                region, p.getFirst("AutoScalingGroupName"), memberList(p, "ScheduledActionNames"));
        XmlBuilder xml = new XmlBuilder()
                .start("DescribeScheduledActionsResponse", NS)
                  .start("DescribeScheduledActionsResult")
                    .start("ScheduledUpdateGroupActions");
        for (ScheduledAction action : actions) {
            xml.start("member")
               .elem("ScheduledActionName", action.getScheduledActionName())
               .elem("ScheduledActionARN", action.getScheduledActionArn())
               .elem("AutoScalingGroupName", action.getAutoScalingGroupName());
            if (action.getStartTime() != null) { xml.elem("StartTime", ISO_FMT.format(action.getStartTime())); }
            if (action.getEndTime() != null) { xml.elem("EndTime", ISO_FMT.format(action.getEndTime())); }
            if (action.getRecurrence() != null) { xml.elem("Recurrence", action.getRecurrence()); }
            if (action.getTimeZone() != null) { xml.elem("TimeZone", action.getTimeZone()); }
            if (action.getMinSize() != null) { xml.elem("MinSize", String.valueOf(action.getMinSize())); }
            if (action.getMaxSize() != null) { xml.elem("MaxSize", String.valueOf(action.getMaxSize())); }
            if (action.getDesiredCapacity() != null) {
                xml.elem("DesiredCapacity", String.valueOf(action.getDesiredCapacity()));
            }
            xml.end("member");
        }
        xml.end("ScheduledUpdateGroupActions")
           .end("DescribeScheduledActionsResult")
           .raw(AwsQueryResponse.responseMetadata())
           .end("DescribeScheduledActionsResponse");
        return ok(xml.build());
    }

    private Instant parseInstant(String name, String value) {
        if (value == null || value.isBlank()) { return null; }
        try {
            return Instant.parse(value);
        } catch (DateTimeParseException e) {
            throw new AwsException("ValidationError",
                    name + " '" + value + "' is not a valid ISO 8601 timestamp.", 400);
        }
    }

    private Integer nullableIntParam(MultivaluedMap<String, String> p, String key) {
        String val = p.getFirst(key);
        if (val == null || val.isBlank()) { return null; }
        try { return Integer.parseInt(val); } catch (NumberFormatException e) { return null; }
    }

    private static Double nullableDoubleParam(MultivaluedMap<String, String> p, String key) {
        String val = p.getFirst(key);
        if (val == null || val.isBlank()) { return null; }
        try { return Double.parseDouble(val); } catch (NumberFormatException e) { return null; }
    }

    private Boolean nullableBoolParam(MultivaluedMap<String, String> p, String key) {
        String val = p.getFirst(key);
        if (val == null || val.isBlank()) { return null; }
        return parseOptionalBoolean(val, key);
    }

    private List<LaunchConfigurationBlockDeviceMapping> parseLaunchConfigurationBlockDeviceMappings(
            MultivaluedMap<String, String> p) {
        List<LaunchConfigurationBlockDeviceMapping> mappings = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = "BlockDeviceMappings.member." + i;
            String deviceName = p.getFirst(prefix + ".DeviceName");
            String virtualName = p.getFirst(prefix + ".VirtualName");
            String noDevice = p.getFirst(prefix + ".NoDevice");
            String snapshotId = p.getFirst(prefix + ".Ebs.SnapshotId");
            String volumeSize = p.getFirst(prefix + ".Ebs.VolumeSize");
            String volumeType = p.getFirst(prefix + ".Ebs.VolumeType");
            String deleteOnTermination = p.getFirst(prefix + ".Ebs.DeleteOnTermination");
            String iops = p.getFirst(prefix + ".Ebs.Iops");
            String throughput = p.getFirst(prefix + ".Ebs.Throughput");
            String encrypted = p.getFirst(prefix + ".Ebs.Encrypted");
            boolean hasEbs = snapshotId != null || volumeSize != null || volumeType != null
                    || deleteOnTermination != null || iops != null || throughput != null || encrypted != null;
            if (deviceName == null && virtualName == null && noDevice == null && !hasEbs) {
                break;
            }
            if (deviceName == null || deviceName.isBlank()) {
                throw SmithyValidationErrors.validationError(
                        SmithyValidationErrors.notNull(prefix + ".DeviceName"));
            }
            LaunchConfigurationBlockDeviceMapping mapping = new LaunchConfigurationBlockDeviceMapping();
            mapping.setDeviceName(deviceName);
            mapping.setVirtualName(virtualName);
            mapping.setNoDevice(parseOptionalBoolean(noDevice, prefix + ".NoDevice"));
            if (hasEbs) {
                LaunchConfigurationBlockDeviceMapping.Ebs ebs = new LaunchConfigurationBlockDeviceMapping.Ebs();
                ebs.setSnapshotId(snapshotId);
                ebs.setVolumeSize(parseOptionalInt(volumeSize, prefix + ".Ebs.VolumeSize"));
                ebs.setVolumeType(volumeType);
                ebs.setDeleteOnTermination(parseOptionalBoolean(deleteOnTermination, prefix + ".Ebs.DeleteOnTermination"));
                ebs.setIops(parseOptionalInt(iops, prefix + ".Ebs.Iops"));
                ebs.setThroughput(parseOptionalInt(throughput, prefix + ".Ebs.Throughput"));
                ebs.setEncrypted(parseOptionalBoolean(encrypted, prefix + ".Ebs.Encrypted"));
                mapping.setEbs(ebs);
            }
            mappings.add(mapping);
        }
        return mappings;
    }

    private Integer parseOptionalInt(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationError", name + " must be an integer.", 400);
        }
    }

    private static Boolean parseOptionalBoolean(String value, String name) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return Boolean.parseBoolean(value);
        }
        throw new AwsException("ValidationError", name + " must be true or false.", 400);
    }

    // AWS returns an empty list when the launch configuration carries no mappings, so the
    // element is always present.
    private void writeLaunchConfigurationBlockDeviceMappings(
            XmlBuilder xml, List<LaunchConfigurationBlockDeviceMapping> mappings) {
        xml.start("BlockDeviceMappings");
        for (LaunchConfigurationBlockDeviceMapping mapping : mappings != null ? mappings : List.<LaunchConfigurationBlockDeviceMapping>of()) {
            xml.start("member");
            if (mapping.getVirtualName() != null) { xml.elem("VirtualName", mapping.getVirtualName()); }
            if (mapping.getDeviceName() != null) { xml.elem("DeviceName", mapping.getDeviceName()); }
            if (mapping.getNoDevice() != null) { xml.elem("NoDevice", String.valueOf(mapping.getNoDevice())); }
            LaunchConfigurationBlockDeviceMapping.Ebs ebs = mapping.getEbs();
            if (ebs != null) {
                xml.start("Ebs");
                if (ebs.getSnapshotId() != null) { xml.elem("SnapshotId", ebs.getSnapshotId()); }
                if (ebs.getVolumeSize() != null) { xml.elem("VolumeSize", String.valueOf(ebs.getVolumeSize())); }
                if (ebs.getVolumeType() != null) { xml.elem("VolumeType", ebs.getVolumeType()); }
                if (ebs.getDeleteOnTermination() != null) {
                    xml.elem("DeleteOnTermination", String.valueOf(ebs.getDeleteOnTermination()));
                }
                if (ebs.getIops() != null) { xml.elem("Iops", String.valueOf(ebs.getIops())); }
                if (ebs.getThroughput() != null) { xml.elem("Throughput", String.valueOf(ebs.getThroughput())); }
                if (ebs.getEncrypted() != null) { xml.elem("Encrypted", String.valueOf(ebs.getEncrypted())); }
                xml.end("Ebs");
            }
            xml.end("member");
        }
        xml.end("BlockDeviceMappings");
    }

    /** A required boolean member must be present and exactly "true"/"false" — never silently coerced to false. */
    private boolean requiredBoolParam(MultivaluedMap<String, String> p, String key) {
        return requiredBoolParam(p, key, key);
    }

    /** As {@link #requiredBoolParam(MultivaluedMap, String)}, naming the member {@code path} in the error. */
    private boolean requiredBoolParam(MultivaluedMap<String, String> p, String key, String path) {
        String val = p.getFirst(key);
        if (val == null || val.isBlank()) {
            throw SmithyValidationErrors.validationError(
                    SmithyValidationErrors.notNull(path));
        }
        if (!"true".equalsIgnoreCase(val) && !"false".equalsIgnoreCase(val)) {
            throw SmithyValidationErrors.validationError(
                    "Value '" + val + "' at '" + path
                            + "' failed to satisfy constraint: Member must be a valid boolean");
        }
        return parseOptionalBoolean(val, key);
    }

    private static String doubleString(Double value) {
        return value != null ? String.valueOf(value) : null;
    }

    private String intString(Integer value) {
        return value != null ? String.valueOf(value) : null;
    }

    private String boolString(Boolean value) {
        return value != null ? String.valueOf(value) : null;
    }

    private Response ok(String xml) {
        return Response.ok(xml).type("application/xml").build();
    }

    private Response xmlError(String code, String message, int status) {
        String xml = new XmlBuilder()
                .start("ErrorResponse", NS)
                  .start("Error")
                    .elem("Type", "Sender")
                    .elem("Code", code)
                    .elem("Message", message)
                  .end("Error")
                  .raw(AwsQueryResponse.responseMetadata())
                .end("ErrorResponse")
                .build();
        return Response.status(status).entity(xml).type("application/xml").build();
    }
}

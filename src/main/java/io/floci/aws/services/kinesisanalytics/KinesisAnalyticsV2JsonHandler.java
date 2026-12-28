package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.kinesisanalytics.model.ApplicationVersion;
import io.floci.aws.services.kinesisanalytics.model.FlinkApplication;
import io.floci.aws.services.kinesisanalytics.model.LoggingOption;
import io.floci.aws.services.kinesisanalytics.model.Snapshot;
import io.floci.aws.services.kinesisanalytics.model.VpcConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Dispatches Kinesis Analytics V2 (Managed Service for Apache Flink) actions for the
 * {@code application/x-amz-json-1.1} protocol, routed here by {@code AwsJson11Controller}
 * on the {@code KinesisAnalytics_20180523.} target prefix.
 */
@ApplicationScoped
public class KinesisAnalyticsV2JsonHandler {

    private final KinesisAnalyticsV2Service service;
    private final ApplicationConfigurations configurations;
    private final ObjectMapper objectMapper;

    @Inject
    public KinesisAnalyticsV2JsonHandler(KinesisAnalyticsV2Service service, ApplicationConfigurations configurations,
                                         ObjectMapper objectMapper) {
        this.service = service;
        this.configurations = configurations;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "CreateApplication" -> handleCreateApplication(request, region);
            case "CreateApplicationPresignedUrl" -> handleCreateApplicationPresignedUrl(request, region);
            case "DescribeApplication" -> handleDescribeApplication(request, region);
            case "ListApplications" -> handleListApplications(request, region);
            case "StartApplication" -> handleStartApplication(request, region);
            case "StopApplication" -> handleStopApplication(request, region);
            case "UpdateApplication" -> handleUpdateApplication(request, region);
            case "DeleteApplication" -> handleDeleteApplication(request, region);
            case "TagResource" -> handleTagResource(request);
            case "UntagResource" -> handleUntagResource(request);
            case "ListTagsForResource" -> handleListTagsForResource(request);
            case "CreateApplicationSnapshot" -> handleCreateApplicationSnapshot(request, region);
            case "DescribeApplicationSnapshot" -> handleDescribeApplicationSnapshot(request, region);
            case "ListApplicationSnapshots" -> handleListApplicationSnapshots(request, region);
            case "DeleteApplicationSnapshot" -> handleDeleteApplicationSnapshot(request, region);
            case "ListApplicationVersions" -> handleListApplicationVersions(request, region);
            case "DescribeApplicationVersion" -> handleDescribeApplicationVersion(request, region);
            case "AddApplicationCloudWatchLoggingOption" -> handleAddLoggingOption(request, region);
            case "DeleteApplicationCloudWatchLoggingOption" -> handleDeleteLoggingOption(request, region);
            case "AddApplicationVpcConfiguration" -> handleAddVpcConfiguration(request, region);
            case "DeleteApplicationVpcConfiguration" -> handleDeleteVpcConfiguration(request, region);
            case "UpdateApplicationMaintenanceConfiguration" -> handleUpdateMaintenance(request, region);
            default -> Response.status(400)
                    .entity(new AwsErrorResponse("UnsupportedOperation",
                            "Operation " + action + " is not supported."))
                    .build();
        };
    }

    private Response handleListApplicationVersions(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("ListApplicationVersions", request);
        PaginatedResult<ApplicationVersion> page = service.listApplicationVersions(
                JsonNodes.asText(request.path("ApplicationName")),
                Pagination.parseMaxResults(request, "Limit", "InvalidArgumentException"),
                Pagination.parseNextToken(request, "NextToken", "InvalidArgumentException"), region);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("ApplicationVersionSummaries");
        for (ApplicationVersion version : page.items()) {
            summaries.addObject().put("ApplicationVersionId", version.applicationVersionId())
                    .put("ApplicationStatus", version.applicationStatus().name());
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDescribeApplicationVersion(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("DescribeApplicationVersion", request);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ApplicationVersionDetail", applicationDetailNode(service.describeApplicationVersion(
                JsonNodes.asText(request.path("ApplicationName")),
                JsonNodes.asLong(request.path("ApplicationVersionId"), 0L), region)));
        return Response.ok(response).build();
    }

    private Response handleAddLoggingOption(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("AddApplicationCloudWatchLoggingOption", request);
        return loggingOptionsResponse(configurations.addLoggingOption(request, region));
    }

    private Response handleDeleteLoggingOption(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("DeleteApplicationCloudWatchLoggingOption", request);
        return loggingOptionsResponse(configurations.deleteLoggingOption(request, region));
    }

    private Response handleAddVpcConfiguration(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("AddApplicationVpcConfiguration", request);
        FlinkApplication app = configurations.addVpcConfiguration(request, region);
        ObjectNode response = versionNode(app);
        response.set("VpcConfigurationDescription", vpcConfigurationNode(app.getVpcConfigurations().getLast()));
        return Response.ok(response).build();
    }

    private Response handleDeleteVpcConfiguration(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("DeleteApplicationVpcConfiguration", request);
        return Response.ok(versionNode(configurations.deleteVpcConfiguration(request, region))).build();
    }

    private Response handleUpdateMaintenance(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("UpdateApplicationMaintenanceConfiguration", request);
        String start = JsonNodes.asText(request.path("ApplicationMaintenanceConfigurationUpdate")
                .path("ApplicationMaintenanceWindowStartTimeUpdate"));
        FlinkApplication app = service.updateMaintenanceWindow(
                JsonNodes.asText(request.path("ApplicationName")), start, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("ApplicationARN", app.getApplicationArn());
        putMaintenanceWindow(response, start);
        return Response.ok(response).build();
    }

    private Response loggingOptionsResponse(FlinkApplication app) {
        ObjectNode response = versionNode(app);
        putLoggingOptions(response, app);
        return Response.ok(response).build();
    }

    private ObjectNode versionNode(FlinkApplication app) {
        return objectMapper.createObjectNode().put("ApplicationARN", app.getApplicationArn())
                .put("ApplicationVersionId", app.getApplicationVersionId());
    }

    private static void putLoggingOptions(ObjectNode node, FlinkApplication app) {
        ArrayNode options = node.putArray("CloudWatchLoggingOptionDescriptions");
        for (LoggingOption option : app.getLoggingOptions()) {
            options.addObject().put("CloudWatchLoggingOptionId", option.id())
                    .put("LogStreamARN", option.logStreamArn());
        }
    }

    private static void putMaintenanceWindow(ObjectNode node, String start) {
        node.putObject("ApplicationMaintenanceConfigurationDescription")
                .put("ApplicationMaintenanceWindowStartTime", start)
                .put("ApplicationMaintenanceWindowEndTime", MaintenanceWindows.end(start));
    }

    private ObjectNode vpcConfigurationNode(VpcConfiguration configuration) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("VpcConfigurationId", configuration.id());
        node.put("VpcId", configuration.vpcId());
        configuration.subnetIds().forEach(node.putArray("SubnetIds")::add);
        configuration.securityGroupIds().forEach(node.putArray("SecurityGroupIds")::add);
        return node;
    }

    private Response handleCreateApplication(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("CreateApplication", request);
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        String runtimeEnvironment = JsonNodes.asText(request.path("RuntimeEnvironment"), null);
        String serviceExecutionRole = JsonNodes.asText(request.path("ServiceExecutionRole"), null);
        String applicationDescription = JsonNodes.asText(request.path("ApplicationDescription"), null);
        String applicationMode = JsonNodes.asText(request.path("ApplicationMode"), null);

        // Application code (the Flink JAR in S3) + parallelism, from ApplicationConfiguration.
        JsonNode appConfig = request.path("ApplicationConfiguration");
        JsonNode s3 = appConfig.path("ApplicationCodeConfiguration").path("CodeContent")
                .path("S3ContentLocation");
        String codeBucket = bucketFromArn(JsonNodes.asText(s3.path("BucketARN"), null));
        String codeKey = JsonNodes.asText(s3.path("FileKey"), null);
        String codeVersion = JsonNodes.asText(s3.path("ObjectVersion"), null);
        int parallelism = JsonNodes.asInt(appConfig.path("FlinkApplicationConfiguration")
                .path("ParallelismConfiguration").path("Parallelism"), 1);
        Map<String, Map<String, String>> environmentProperties =
                parsePropertyGroups(appConfig.path("EnvironmentProperties").path("PropertyGroups"));
        JsonNode snapshotsEnabledNode = appConfig.path("ApplicationSnapshotConfiguration").path("SnapshotsEnabled");
        Boolean snapshotsEnabled = snapshotsEnabledNode.isMissingNode() || snapshotsEnabledNode.isNull()
                ? null : JsonNodes.asBoolean(snapshotsEnabledNode, false);

        FlinkApplication app = service.createApplication(applicationName, runtimeEnvironment,
                serviceExecutionRole, applicationDescription, applicationMode,
                codeBucket, codeKey, codeVersion, parallelism, parseTags(request.path("Tags")),
                environmentProperties, snapshotsEnabled,
                configurations.newLoggingOptions(request.path("CloudWatchLoggingOptions"), region),
                configurations.newVpcConfigurations(appConfig.path("VpcConfigurations"), region), region);
        return applicationDetailResponse(app);
    }

    private Response handleCreateApplicationPresignedUrl(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        String urlType = JsonNodes.asText(request.path("UrlType"), null);
        Long sessionExpirationDurationInSeconds = request.hasNonNull("SessionExpirationDurationInSeconds")
                ? JsonNodes.asLong(request.path("SessionExpirationDurationInSeconds"), 0L) : null;
        String url = service.createApplicationPresignedUrl(applicationName, urlType,
                sessionExpirationDurationInSeconds, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("AuthorizedUrl", url);
        return Response.ok(response).build();
    }

    /** Extracts the bucket name from an S3 bucket ARN ({@code arn:aws:s3:::bucket}). */
    private static String bucketFromArn(String bucketArn) {
        if (bucketArn == null) {
            return null;
        }
        return AwsArnUtils.resourceIfArnFor(bucketArn, "s3").orElse(bucketArn);
    }

    private Response handleDescribeApplication(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        return applicationDetailResponse(service.describeApplication(applicationName, region));
    }

    private Response handleListApplications(JsonNode request, String region) {
        Integer limit = Pagination.parseMaxResults(request, "Limit", "InvalidRequestException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidRequestException");
        PaginatedResult<FlinkApplication> page = service.listApplications(region, limit, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("ApplicationSummaries");
        for (FlinkApplication app : page.items()) {
            ObjectNode summary = summaries.addObject();
            summary.put("ApplicationName", app.getApplicationName());
            summary.put("ApplicationARN", app.getApplicationArn());
            summary.put("ApplicationStatus", app.getApplicationStatus().name());
            summary.put("ApplicationVersionId", app.getApplicationVersionId());
            summary.put("RuntimeEnvironment", app.getRuntimeEnvironment());
            if (app.getApplicationMode() != null) {
                summary.put("ApplicationMode", app.getApplicationMode());
            }
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleStartApplication(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        service.startApplication(applicationName, region);
        // AWS StartApplication returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleStopApplication(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        service.stopApplication(applicationName, region);
        // AWS StopApplication returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateApplication(JsonNode request, String region) {
        KinesisAnalyticsRequestShapes.check("UpdateApplication", request);
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        // CurrentApplicationVersionId or ConditionalToken gates the update (optimistic concurrency); the service
        // rejects a stale or missing value.
        long currentVersionId = service.requestedVersion(applicationName, region, request);
        FlinkApplication current = service.describeApplication(applicationName, region);
        String serviceExecutionRole = JsonNodes.asText(request.path("ServiceExecutionRoleUpdate"), null);

        // ApplicationConfigurationUpdate.ApplicationCodeConfigurationUpdate.CodeContentUpdate
        // .S3ContentLocationUpdate: a new JAR location to redeploy in place.
        JsonNode appCfgUpdate = request.path("ApplicationConfigurationUpdate");
        JsonNode s3Update = appCfgUpdate.path("ApplicationCodeConfigurationUpdate")
                .path("CodeContentUpdate").path("S3ContentLocationUpdate");
        String codeBucket = bucketFromArn(JsonNodes.asText(s3Update.path("BucketARNUpdate"), null));
        String codeKey = JsonNodes.asText(s3Update.path("FileKeyUpdate"), null);
        String codeVersion = JsonNodes.asText(s3Update.path("ObjectVersionUpdate"), null);
        JsonNode parallelismUpdate = appCfgUpdate.path("FlinkApplicationConfigurationUpdate")
                .path("ParallelismConfigurationUpdate").path("ParallelismUpdate");
        Integer parallelism = parallelismUpdate.isMissingNode() || parallelismUpdate.isNull()
                ? null : JsonNodes.asInt(parallelismUpdate, 0);
        JsonNode snapshotsEnabledUpdate = appCfgUpdate.path("ApplicationSnapshotConfigurationUpdate")
                .path("SnapshotsEnabledUpdate");
        Boolean snapshotsEnabled = snapshotsEnabledUpdate.isMissingNode() || snapshotsEnabledUpdate.isNull()
                ? null : JsonNodes.asBoolean(snapshotsEnabledUpdate, false);

        return applicationDetailResponse(service.updateApplication(applicationName, currentVersionId,
                serviceExecutionRole, codeBucket, codeKey, codeVersion, parallelism, snapshotsEnabled,
                configurations.updatedLoggingOptions(current, request.path("CloudWatchLoggingOptionUpdates"), region),
                configurations.updatedVpcConfigurations(current, appCfgUpdate.path("VpcConfigurationUpdates"), region),
                region));
    }

    private Response handleDeleteApplication(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        // CreateTimestamp is epoch seconds on the wire (possibly fractional); the service validates it
        // against the stored value.
        Instant createTimestamp = request.hasNonNull("CreateTimestamp")
                ? Instant.ofEpochMilli(Math.round(JsonNodes.asDouble(request.path("CreateTimestamp"), 0.0) * 1000))
                : null;
        service.deleteApplication(applicationName, createTimestamp, region);
        // AWS DeleteApplication returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleCreateApplicationSnapshot(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        String snapshotName = JsonNodes.asText(request.path("SnapshotName"), null);
        service.createApplicationSnapshot(applicationName, snapshotName, region);
        // AWS CreateApplicationSnapshot returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleDescribeApplicationSnapshot(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        String snapshotName = JsonNodes.asText(request.path("SnapshotName"), null);
        Snapshot snapshot = service.describeApplicationSnapshot(applicationName, snapshotName, region);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("SnapshotDetails", snapshotDetailNode(snapshot));
        return Response.ok(response).build();
    }

    private Response handleListApplicationSnapshots(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        Integer limit = Pagination.parseMaxResults(request, "Limit", "InvalidArgumentException");
        String nextToken = Pagination.parseNextToken(request, "NextToken", "InvalidArgumentException");
        PaginatedResult<Snapshot> page = service.listApplicationSnapshots(applicationName, region, limit, nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("SnapshotSummaries");
        for (Snapshot snapshot : page.items()) {
            summaries.add(snapshotDetailNode(snapshot));
        }
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteApplicationSnapshot(JsonNode request, String region) {
        String applicationName = JsonNodes.asText(request.path("ApplicationName"), null);
        String snapshotName = JsonNodes.asText(request.path("SnapshotName"), null);
        Instant snapshotCreationTimestamp = request.hasNonNull("SnapshotCreationTimestamp")
                ? Instant.ofEpochMilli(Math.round(JsonNodes.asDouble(request.path("SnapshotCreationTimestamp"), 0.0) * 1000))
                : null;
        service.deleteApplicationSnapshot(applicationName, snapshotName, snapshotCreationTimestamp, region);
        // AWS DeleteApplicationSnapshot returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private ObjectNode snapshotDetailNode(Snapshot snapshot) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("SnapshotName", snapshot.getSnapshotName());
        node.put("SnapshotStatus", snapshot.getSnapshotStatus().name());
        node.put("ApplicationVersionId", snapshot.getApplicationVersionId());
        if (snapshot.getSnapshotCreationTimestamp() != null) {
            node.put("SnapshotCreationTimestamp", EpochSeconds.fromInstant(snapshot.getSnapshotCreationTimestamp()));
        }
        if (snapshot.getRuntimeEnvironment() != null) {
            node.put("RuntimeEnvironment", snapshot.getRuntimeEnvironment());
        }
        return node;
    }

    private Response handleTagResource(JsonNode request) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        service.tagResource(resourceArn, parseTags(request.path("Tags")));
        // AWS TagResource returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUntagResource(JsonNode request) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        List<String> tagKeys = new ArrayList<>();
        request.path("TagKeys").forEach(k -> tagKeys.add(JsonNodes.asText(k)));
        service.untagResource(resourceArn, tagKeys);
        // AWS UntagResource returns an empty body.
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForResource(JsonNode request) {
        String resourceArn = JsonNodes.asText(request.path("ResourceARN"), null);
        Map<String, String> tags = service.listTagsForResource(resourceArn);
        ObjectNode response = objectMapper.createObjectNode();
        response.set("Tags", tagsNode(tags));
        return Response.ok(response).build();
    }

    /** {@code Tags} is a list of {@code {Key, Value}} objects on this API, not a string map. */
    private Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isArray()) {
            for (JsonNode tag : tagsNode) {
                String key = JsonNodes.asText(tag.path("Key"), null);
                if (key != null) {
                    tags.put(key, JsonNodes.asText(tag.path("Value"), null));
                }
            }
        }
        return tags;
    }

    private ArrayNode tagsNode(Map<String, String> tags) {
        ArrayNode arr = objectMapper.createArrayNode();
        tags.forEach((k, v) -> {
            ObjectNode tag = arr.addObject();
            tag.put("Key", k);
            if (v != null) {
                tag.put("Value", v);
            }
        });
        return arr;
    }

    private Response applicationDetailResponse(FlinkApplication app) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("ApplicationDetail", applicationDetailNode(app));
        return Response.ok(response).build();
    }

    private ObjectNode applicationDetailNode(FlinkApplication app) {
        ObjectNode detail = objectMapper.createObjectNode();
        detail.put("ApplicationARN", app.getApplicationArn());
        detail.put("ApplicationName", app.getApplicationName());
        if (app.getApplicationDescription() != null) {
            detail.put("ApplicationDescription", app.getApplicationDescription());
        }
        detail.put("RuntimeEnvironment", app.getRuntimeEnvironment());
        if (app.getServiceExecutionRole() != null) {
            detail.put("ServiceExecutionRole", app.getServiceExecutionRole());
        }
        detail.put("ApplicationStatus", app.getApplicationStatus().name());
        detail.put("ApplicationVersionId", app.getApplicationVersionId());
        if (app.getApplicationMode() != null) {
            detail.put("ApplicationMode", app.getApplicationMode());
        }
        if (app.getCreateTimestamp() != null) {
            detail.put("CreateTimestamp", EpochSeconds.fromInstant(app.getCreateTimestamp()));
        }
        if (app.getLastUpdateTimestamp() != null) {
            detail.put("LastUpdateTimestamp", EpochSeconds.fromInstant(app.getLastUpdateTimestamp()));
        }
        if (app.getVersionCreateTimestamp() != null) {
            detail.put("ApplicationVersionCreateTimestamp",
                    EpochSeconds.fromInstant(app.getVersionCreateTimestamp()));
        }
        if (app.getApplicationVersionId() > 1) {
            detail.put("ApplicationVersionUpdatedFrom", app.getApplicationVersionId() - 1);
        }
        detail.put("ConditionalToken", KinesisAnalyticsV2Service.conditionalToken(app));
        if (!app.getLoggingOptions().isEmpty()) {
            putLoggingOptions(detail, app);
        }
        Optional.ofNullable(app.getMaintenanceWindowStartTime())
                .or(() -> MaintenanceWindows.defaultStart(AwsArnUtils.parse(app.getApplicationArn()).region()))
                .ifPresent(start -> putMaintenanceWindow(detail, start));
        if (app.hasCode() || !app.getVpcConfigurations().isEmpty()) {
            detail.set("ApplicationConfigurationDescription", applicationConfigurationNode(app));
        }
        return detail;
    }

    private ObjectNode applicationConfigurationNode(FlinkApplication app) {
        ObjectNode config = objectMapper.createObjectNode();
        if (!app.getVpcConfigurations().isEmpty()) {
            ArrayNode descriptions = config.putArray("VpcConfigurationDescriptions");
            app.getVpcConfigurations().forEach(vpc -> descriptions.add(vpcConfigurationNode(vpc)));
        }
        if (!app.hasCode()) {
            return config;
        }

        ObjectNode codeDesc = config.putObject("ApplicationCodeConfigurationDescription");
        codeDesc.put("CodeContentType", "ZIPFILE");
        ObjectNode s3Desc = codeDesc.putObject("CodeContentDescription")
                .putObject("S3ApplicationCodeLocationDescription");
        s3Desc.put("BucketARN", AwsArnUtils.Arn.global(AwsArnUtils.parse(app.getApplicationArn()).partition(),
                "s3", "", app.getCodeS3Bucket()).toString());
        s3Desc.put("FileKey", app.getCodeS3Key());
        if (app.getCodeS3ObjectVersion() != null) {
            s3Desc.put("ObjectVersion", app.getCodeS3ObjectVersion());
        }

        config.putObject("FlinkApplicationConfigurationDescription")
                .putObject("ParallelismConfigurationDescription")
                .put("Parallelism", app.getParallelism())
                .put("CurrentParallelism", app.getParallelism());

        if (!app.getEnvironmentProperties().isEmpty()) {
            ArrayNode groups = config.putObject("EnvironmentPropertyDescriptions")
                    .putArray("PropertyGroupDescriptions");
            app.getEnvironmentProperties().forEach((groupId, properties) -> {
                ObjectNode group = groups.addObject();
                group.put("PropertyGroupId", groupId);
                ObjectNode map = group.putObject("PropertyMap");
                properties.forEach(map::put);
            });
        }

        config.putObject("ApplicationSnapshotConfigurationDescription")
                .put("SnapshotsEnabled", app.isSnapshotsEnabled());

        return config;
    }

    /** {@code ApplicationConfiguration.EnvironmentProperties.PropertyGroups}: a list of
     *  {@code {PropertyGroupId, PropertyMap}} objects, keyed by PropertyGroupId internally since
     *  that's how a Flink app looks a group up via {@code KinesisAnalyticsRuntime.getApplicationProperties()}. */
    private Map<String, Map<String, String>> parsePropertyGroups(JsonNode propertyGroupsNode) {
        Map<String, Map<String, String>> groups = new LinkedHashMap<>();
        if (propertyGroupsNode != null && propertyGroupsNode.isArray()) {
            for (JsonNode group : propertyGroupsNode) {
                String groupId = JsonNodes.asText(group.path("PropertyGroupId"), null);
                if (groupId == null) {
                    continue;
                }
                Map<String, String> properties = new LinkedHashMap<>();
                group.path("PropertyMap").properties().iterator().forEachRemaining(
                        entry -> properties.put(entry.getKey(), JsonNodes.asText(entry.getValue(), null)));
                groups.put(groupId, properties);
            }
        }
        return groups;
    }
}

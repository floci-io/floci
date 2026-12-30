package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonTimestamp;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.codedeploy.model.Application;
import io.floci.aws.services.codedeploy.model.ApplicationRevision;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.codedeploy.model.DeploymentConfig;
import io.floci.aws.services.codedeploy.model.DeploymentGroup;
import io.floci.aws.services.codedeploy.model.OnPremisesInstance;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

@ApplicationScoped
public class CodeDeployJsonHandler {

    private static final Set<String> TAG_FILTER_TYPES = Set.of("KEY_ONLY", "VALUE_ONLY", "KEY_AND_VALUE");

    private final CodeDeployService service;
    private final ObjectMapper mapper;

    @Inject
    public CodeDeployJsonHandler(CodeDeployService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    public Response handle(String action, JsonNode request, String region) throws Exception {
        return switch (action) {
            case "CreateApplication" -> createApplication(request, region);
            case "GetApplication" -> getApplication(request, region);
            case "UpdateApplication" -> updateApplication(request, region);
            case "DeleteApplication" -> deleteApplication(request, region);
            case "ListApplications" -> listApplications(request, region);
            case "BatchGetApplications" -> batchGetApplications(request, region);
            case "RegisterApplicationRevision" -> registerApplicationRevision(request, region);
            case "GetApplicationRevision" -> getApplicationRevision(request, region);
            case "BatchGetApplicationRevisions" -> batchGetApplicationRevisions(request, region);
            case "ListApplicationRevisions" -> listApplicationRevisions(request, region);
            case "ListGitHubAccountTokenNames" -> pagedList("tokenNameList",
                    service.listGitHubAccountTokenNames(region, nextToken(request)), new HashMap<>());
            case "DeleteGitHubAccountToken" -> deleteGitHubAccountToken(request);
            // CloudFormation blue/green deployments, whose resources an external ID links, are not run here.
            case "DeleteResourcesByExternalId" -> Response.ok(Map.of()).build();
            case "CreateDeploymentGroup" -> createDeploymentGroup(request, region);
            case "GetDeploymentGroup" -> getDeploymentGroup(request, region);
            case "UpdateDeploymentGroup" -> updateDeploymentGroup(request, region);
            case "DeleteDeploymentGroup" -> deleteDeploymentGroup(request, region);
            case "ListDeploymentGroups" -> listDeploymentGroups(request, region);
            case "BatchGetDeploymentGroups" -> batchGetDeploymentGroups(request, region);
            case "CreateDeploymentConfig" -> createDeploymentConfig(request, region);
            case "GetDeploymentConfig" -> getDeploymentConfig(request, region);
            case "DeleteDeploymentConfig" -> deleteDeploymentConfig(request, region);
            case "ListDeploymentConfigs" -> listDeploymentConfigs(request, region);
            case "TagResource" -> tagResource(request);
            case "UntagResource" -> untagResource(request);
            case "ListTagsForResource" -> listTagsForResource(request);
            case "CreateDeployment" -> createDeployment(request, region);
            case "GetDeployment" -> getDeployment(request, region);
            case "ListDeployments" -> listDeployments(request, region);
            case "StopDeployment" -> stopDeployment(request, region);
            case "ContinueDeployment" -> Response.ok(Map.of()).build();
            case "BatchGetDeployments" -> batchGetDeployments(request, region);
            case "ListDeploymentTargets" -> listDeploymentTargets(request, region);
            case "BatchGetDeploymentTargets" -> batchGetDeploymentTargets(request, region);
            case "GetDeploymentTarget" -> getDeploymentTarget(request, region);
            case "PutLifecycleEventHookExecutionStatus" -> putLifecycleEventHookExecutionStatus(request);
            case "RegisterOnPremisesInstance" -> registerOnPremisesInstance(request, region);
            case "DeregisterOnPremisesInstance" -> deregisterOnPremisesInstance(request, region);
            case "GetOnPremisesInstance" -> getOnPremisesInstance(request, region);
            case "BatchGetOnPremisesInstances" -> batchGetOnPremisesInstances(request, region);
            case "ListOnPremisesInstances" -> listOnPremisesInstances(request, region);
            case "AddTagsToOnPremisesInstances" -> addTagsToOnPremisesInstances(request, region);
            case "RemoveTagsFromOnPremisesInstances" -> removeTagsFromOnPremisesInstances(request, region);
            default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        };
    }

    private Response createApplication(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("applicationName"), null);
        String computePlatform = req.has("computePlatform") ? JsonNodes.asText(req.path("computePlatform")) : null;
        List<Map<String, String>> tags = parseOptionalTags(req, "tags");
        Application app = service.createApplication(region, name, computePlatform, tags);
        return Response.ok(Map.of("applicationId", app.getApplicationId())).build();
    }

    private Response getApplication(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("applicationName"), null);
        Application app = service.getApplication(region, name);
        return Response.ok(Map.of("application", app)).build();
    }

    private Response updateApplication(JsonNode req, String region) {
        String currentName = JsonNodes.asText(req.path("applicationName"), null);
        String newName = req.has("newApplicationName") ? JsonNodes.asText(req.path("newApplicationName")) : null;
        service.updateApplication(region, currentName, newName);
        return Response.ok(Map.of()).build();
    }

    private Response deleteApplication(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("applicationName"), null);
        service.deleteApplication(region, name);
        return Response.ok(Map.of()).build();
    }

    private Response listApplications(JsonNode request, String region) {
        return pagedList("applications", service.listApplications(region, nextToken(request)), new HashMap<>());
    }

    private static String nextToken(JsonNode request) {
        return Pagination.parseNextToken(request, "nextToken", "InvalidNextTokenException");
    }

    private Response pagedList(String key, PaginatedResult<String> page,
                               Map<String, Object> response) {
        response.put(key, page.items());
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response batchGetApplications(JsonNode req, String region) {
        List<String> names = new ArrayList<>();
        req.path("applicationNames").forEach(n -> names.add(JsonNodes.asText(n)));
        List<Application> apps = service.batchGetApplications(region, names);
        return Response.ok(Map.of("applicationsInfo", apps)).build();
    }

    private Response registerApplicationRevision(JsonNode req, String region) {
        service.registerApplicationRevision(region, JsonNodes.asText(req.path("applicationName"), null),
                JsonNodes.asText(req.path("description"), null), revisionLocation(req.path("revision")));
        return Response.ok(Map.of()).build();
    }

    private Response getApplicationRevision(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        ApplicationRevision revision = service.getApplicationRevision(region, appName,
                revisionLocation(req.path("revision")));
        return Response.ok(Map.of("applicationName", appName, "revision", revision.location(),
                "revisionInfo", revisionInfo(region, appName, revision))).build();
    }

    private Response batchGetApplicationRevisions(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        List<Map<String, Object>> locations = new ArrayList<>();
        req.path("revisions").forEach(location -> locations.add(revisionLocation(location)));
        List<Map<String, Object>> found = service.batchGetApplicationRevisions(region, appName, locations).stream()
                .map(revision -> Map.<String, Object>of("revisionLocation", revision.location(),
                        "genericRevisionInfo", revisionInfo(region, appName, revision)))
                .toList();
        return Response.ok(Map.of("applicationName", appName, "errorMessage", "", "revisions", found)).build();
    }

    private Response listApplicationRevisions(JsonNode req, String region) {
        PaginatedResult<ApplicationRevision> page = service.listApplicationRevisions(region,
                JsonNodes.asText(req.path("applicationName"), null),
                new CodeDeployService.RevisionQuery(JsonNodes.asText(req.path("sortBy"), null),
                        JsonNodes.asText(req.path("sortOrder"), null), JsonNodes.asText(req.path("s3Bucket"), null),
                        JsonNodes.asText(req.path("s3KeyPrefix"), null), JsonNodes.asText(req.path("deployed"), null)),
                nextToken(req));
        Map<String, Object> response = new HashMap<>();
        response.put("revisions", page.items().stream().map(ApplicationRevision::location).toList());
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> revisionLocation(JsonNode location) {
        return location.isObject() ? mapper.treeToValue(location, Map.class) : null;
    }

    private Map<String, Object> revisionInfo(String region, String appName, ApplicationRevision revision) {
        Map<String, Object> info = new HashMap<>();
        info.put("deploymentGroups", service.groupsTargeting(region, appName, revision));
        info.put("registerTime", revision.registerTime());
        if (revision.description() != null) {
            info.put("description", revision.description());
        }
        if (revision.firstUsedTime() != null) {
            info.put("firstUsedTime", revision.firstUsedTime());
            info.put("lastUsedTime", revision.lastUsedTime());
        }
        return info;
    }

    private Response deleteGitHubAccountToken(JsonNode req) {
        String tokenName = JsonNodes.asText(req.path("tokenName"), null);
        service.deleteGitHubAccountToken(tokenName);
        return Response.ok(Map.of("tokenName", tokenName)).build();
    }

    private Response createDeploymentGroup(JsonNode req, String region) throws Exception {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String groupName = JsonNodes.asText(req.path("deploymentGroupName"), null);
        String deploymentConfigName = req.has("deploymentConfigName") ? JsonNodes.asText(req.path("deploymentConfigName")) : null;
        String serviceRoleArn = req.has("serviceRoleArn") ? JsonNodes.asText(req.path("serviceRoleArn")) : null;
        Map<String, Object> fields = extractGroupFields(req);
        List<Map<String, String>> tags = parseOptionalTags(req, "tags");
        DeploymentGroup group = service.createDeploymentGroup(region, appName, groupName,
                deploymentConfigName, serviceRoleArn, fields, tags);
        return Response.ok(Map.of("deploymentGroupId", group.getDeploymentGroupId())).build();
    }

    private Response getDeploymentGroup(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String groupName = JsonNodes.asText(req.path("deploymentGroupName"), null);
        DeploymentGroup group = service.getDeploymentGroup(region, appName, groupName);
        Application application = service.getApplication(region, appName);
        return Response.ok(Map.of("deploymentGroupInfo", deploymentGroupInfo(group, application))).build();
    }

    private Response updateDeploymentGroup(JsonNode req, String region) throws Exception {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String currentGroupName = JsonNodes.asText(req.path("currentDeploymentGroupName"), null);
        String newGroupName = req.has("newDeploymentGroupName") ? JsonNodes.asText(req.path("newDeploymentGroupName")) : null;
        String deploymentConfigName = req.has("deploymentConfigName") ? JsonNodes.asText(req.path("deploymentConfigName")) : null;
        String serviceRoleArn = req.has("serviceRoleArn") ? JsonNodes.asText(req.path("serviceRoleArn")) : null;
        Map<String, Object> fields = extractGroupFields(req);
        DeploymentGroup group = service.updateDeploymentGroup(region, appName, currentGroupName, newGroupName,
                deploymentConfigName, serviceRoleArn, fields);
        return Response.ok(Map.of()).build();
    }

    private Response deleteDeploymentGroup(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String groupName = JsonNodes.asText(req.path("deploymentGroupName"), null);
        service.deleteDeploymentGroup(region, appName, groupName);
        return Response.ok(Map.of("hooksNotCleanedUp", List.of())).build();
    }

    private Response listDeploymentGroups(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String token = nextToken(req);
        PaginatedResult<String> page = service.page("ListDeploymentGroups", region, appName,
                service.listDeploymentGroups(region, appName), token);
        Map<String, Object> response = new HashMap<>();
        response.put("applicationName", appName);
        return pagedList("deploymentGroups", page, response);
    }

    private Response batchGetDeploymentGroups(JsonNode req, String region) {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        List<String> names = new ArrayList<>();
        req.path("deploymentGroupNames").forEach(n -> names.add(JsonNodes.asText(n)));
        List<DeploymentGroup> found = service.batchGetDeploymentGroups(region, appName, names);
        Application application = service.getApplication(region, appName);
        List<ObjectNode> groups = found.stream().map(group -> deploymentGroupInfo(group, application)).toList();
        return Response.ok(Map.of("deploymentGroupsInfo", groups, "errorMessage", "")).build();
    }

    private ObjectNode deploymentGroupInfo(DeploymentGroup group, Application application) {
        ObjectNode info = mapper.valueToTree(group);
        if (group.getComputePlatform() == null) {
            info.put("computePlatform", application.getComputePlatform());
        }
        return info;
    }

    private Response createDeploymentConfig(JsonNode req, String region) throws Exception {
        String name = JsonNodes.asText(req.path("deploymentConfigName"), null);
        Map<String, Object> minimumHealthyHosts = req.has("minimumHealthyHosts")
                ? mapper.treeToValue(req.get("minimumHealthyHosts"), Map.class) : null;
        String computePlatform = req.has("computePlatform") ? JsonNodes.asText(req.path("computePlatform")) : null;
        Map<String, Object> trafficRoutingConfig = req.has("trafficRoutingConfig")
                ? mapper.treeToValue(req.get("trafficRoutingConfig"), Map.class) : null;
        Map<String, Object> zonalConfig = req.has("zonalConfig")
                ? mapper.treeToValue(req.get("zonalConfig"), Map.class) : null;
        DeploymentConfig cfg = service.createDeploymentConfig(region, name, minimumHealthyHosts,
                computePlatform, trafficRoutingConfig, zonalConfig);
        return Response.ok(Map.of("deploymentConfigId", cfg.getDeploymentConfigId())).build();
    }

    private Response getDeploymentConfig(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("deploymentConfigName"), null);
        DeploymentConfig cfg = service.getDeploymentConfig(region, name);
        return Response.ok(Map.of("deploymentConfigInfo", cfg)).build();
    }

    private Response deleteDeploymentConfig(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("deploymentConfigName"), null);
        service.deleteDeploymentConfig(region, name);
        return Response.ok(Map.of()).build();
    }

    private Response listDeploymentConfigs(JsonNode req, String region) {
        PaginatedResult<String> page = service.page("ListDeploymentConfigs", region, "",
                service.listDeploymentConfigs(region), nextToken(req));
        return pagedList("deploymentConfigsList", page, new HashMap<>());
    }

    private Response tagResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        List<Map<String, String>> tags = parseTags(req, "Tags");
        service.tagResource(arn, tags);
        return Response.ok(Map.of()).build();
    }

    private Response untagResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        List<String> keys = new ArrayList<>();
        req.path("TagKeys").forEach(k -> keys.add(JsonNodes.asText(k)));
        service.untagResource(arn, keys);
        return Response.ok(Map.of()).build();
    }

    private Response listTagsForResource(JsonNode req) {
        String arn = JsonNodes.asText(req.path("ResourceArn"), null);
        List<Map<String, String>> tags = service.listTagsForResource(arn);
        return Response.ok(Map.of("Tags", tags)).build();
    }

    private Response createDeployment(JsonNode req, String region) throws Exception {
        String appName = JsonNodes.asText(req.path("applicationName"), null);
        String groupName = JsonNodes.asText(req.path("deploymentGroupName"), null);
        String configName = req.has("deploymentConfigName") ? JsonNodes.asText(req.path("deploymentConfigName")) : null;
        String description = req.has("description") ? JsonNodes.asText(req.path("description")) : null;
        Map<String, Object> revision = req.has("revision")
                ? mapper.treeToValue(req.get("revision"), Map.class) : null;
        String deploymentId = service.createDeployment(region, appName, groupName, configName, revision, description);
        return Response.ok(Map.of("deploymentId", deploymentId)).build();
    }

    private Response getDeployment(JsonNode req, String region) {
        String id = JsonNodes.asText(req.path("deploymentId"), null);
        Deployment d = service.getDeployment(region, id);
        return Response.ok(Map.of("deploymentInfo", d)).build();
    }

    private Response listDeployments(JsonNode req, String region) {
        String appName = req.has("applicationName") ? JsonNodes.asText(req.path("applicationName")) : null;
        String groupName = req.has("deploymentGroupName") ? JsonNodes.asText(req.path("deploymentGroupName")) : null;
        List<String> statuses = new ArrayList<>();
        req.path("includeOnlyStatuses").forEach(n -> statuses.add(JsonNodes.asText(n)));
        JsonNode createTimeRange = req.path("createTimeRange");
        Instant createdFrom = AwsJsonTimestamp.epochSeconds(createTimeRange, "start", "InvalidTimeRangeException");
        Instant createdTo = AwsJsonTimestamp.epochSeconds(createTimeRange, "end", "InvalidTimeRangeException");
        String token = nextToken(req);
        List<String> ids = service.listDeployments(region, appName, groupName, statuses, createdFrom, createdTo);
        return pagedList("deployments", service.page("ListDeployments", region,
                List.of(String.valueOf(appName), String.valueOf(groupName), statuses.toString(),
                        String.valueOf(createdFrom), String.valueOf(createdTo)).toString(), ids, token), new HashMap<>());
    }

    private Response stopDeployment(JsonNode req, String region) {
        String id = JsonNodes.asText(req.path("deploymentId"), null);
        Map<String, String> result = service.stopDeployment(region, id);
        return Response.ok(result).build();
    }

    private Response batchGetDeployments(JsonNode req, String region) {
        List<String> ids = new ArrayList<>();
        req.path("deploymentIds").forEach(n -> ids.add(JsonNodes.asText(n)));
        List<Deployment> deploymentList = service.batchGetDeployments(region, ids);
        return Response.ok(Map.of("deploymentsInfo", deploymentList)).build();
    }

    private Response listDeploymentTargets(JsonNode req, String region) {
        String deploymentId = JsonNodes.asText(req.path("deploymentId"), null);
        Deployment deployment = service.requireTargetDeployment(region, deploymentId);
        JsonNode input = req.path("targetFilters");
        if (req.hasNonNull("targetFilters") && !input.isObject()) {
            return JsonErrorResponseUtils.createSerializationErrorResponse();
        }
        Map<String, Set<String>> filters = new TreeMap<>();
        for (Map.Entry<String, JsonNode> entry : input.properties()) {
            JsonNode values = entry.getValue();
            if (!values.isArray() || values.valueStream().anyMatch(value -> !value.isString())) {
                return JsonErrorResponseUtils.createSerializationErrorResponse();
            }
            filters.put(entry.getKey(), new TreeSet<>(JsonNodes.asTexts(values)));
        }
        List<String> ids = service.listDeploymentTargets(region, deployment, filters);
        String scope = mapper.writeValueAsString(List.of(deploymentId, filters));
        return pagedList("targetIds", service.page("ListDeploymentTargets", region, scope, ids, nextToken(req)),
                new HashMap<>());
    }

    private Response batchGetDeploymentTargets(JsonNode req, String region) {
        String deploymentId = JsonNodes.asText(req.path("deploymentId"), null);
        List<String> targetIds = new ArrayList<>();
        req.path("targetIds").forEach(n -> targetIds.add(JsonNodes.asText(n)));
        List<Map<String, Object>> targets = service.batchGetDeploymentTargets(region, deploymentId, targetIds);
        return Response.ok(Map.of("deploymentTargets", targets)).build();
    }

    private Response getDeploymentTarget(JsonNode req, String region) {
        return Response.ok(Map.of("deploymentTarget", service.getDeploymentTarget(region,
                JsonNodes.asText(req.path("deploymentId"), null), JsonNodes.asText(req.path("targetId"), null)))).build();
    }

    private Response putLifecycleEventHookExecutionStatus(JsonNode req) {
        String deploymentId = JsonNodes.asText(req.path("deploymentId"), null);
        String executionId = JsonNodes.asText(req.path("lifecycleEventHookExecutionId"), null);
        String status = JsonNodes.asText(req.path("status"), "Succeeded");
        String id = service.putLifecycleEventHookExecutionStatus(deploymentId, executionId, status);
        return Response.ok(Map.of("lifecycleEventHookExecutionId", id)).build();
    }

    private Response registerOnPremisesInstance(JsonNode req, String region) {
        String instanceName = JsonNodes.asText(req.path("instanceName"), null);
        String iamSessionArn = req.has("iamSessionArn") ? JsonNodes.asText(req.path("iamSessionArn")) : null;
        String iamUserArn = req.has("iamUserArn") ? JsonNodes.asText(req.path("iamUserArn")) : null;
        service.registerOnPremisesInstance(region, instanceName, iamSessionArn, iamUserArn);
        return Response.ok(Map.of()).build();
    }

    private Response deregisterOnPremisesInstance(JsonNode req, String region) {
        String instanceName = JsonNodes.asText(req.path("instanceName"), null);
        service.deregisterOnPremisesInstance(region, instanceName);
        return Response.ok(Map.of()).build();
    }

    private Response getOnPremisesInstance(JsonNode req, String region) {
        String instanceName = JsonNodes.asText(req.path("instanceName"), null);
        OnPremisesInstance inst = service.getOnPremisesInstance(region, instanceName);
        return Response.ok(Map.of("instanceInfo", inst)).build();
    }

    private Response batchGetOnPremisesInstances(JsonNode req, String region) {
        List<String> names = new ArrayList<>();
        req.path("instanceNames").forEach(n -> names.add(JsonNodes.asText(n)));
        List<OnPremisesInstance> found = service.batchGetOnPremisesInstances(region, names);
        return Response.ok(Map.of("instanceInfos", found)).build();
    }

    private Response listOnPremisesInstances(JsonNode req, String region) {
        String registrationStatus = req.has("registrationStatus") ? JsonNodes.asText(req.path("registrationStatus")) : null;
        List<Map<String, String>> tagFilters = parseTagFilters(req);
        String token = nextToken(req);
        List<String> names = service.listOnPremisesInstances(region, registrationStatus, tagFilters);
        return pagedList("instanceNames", service.page("ListOnPremisesInstances", region,
                registrationStatus + tagFilters, names, token),
                new HashMap<>());
    }

    private Response addTagsToOnPremisesInstances(JsonNode req, String region) {
        List<Map<String, String>> tags = parseTags(req, "tags", "InvalidTagException");
        List<String> names = new ArrayList<>();
        req.path("instanceNames").forEach(n -> names.add(JsonNodes.asText(n)));
        service.addTagsToOnPremisesInstances(region, names, tags);
        return Response.ok(Map.of()).build();
    }

    private Response removeTagsFromOnPremisesInstances(JsonNode req, String region) {
        List<Map<String, String>> tags = parseTags(req, "tags", "InvalidTagException");
        List<String> names = new ArrayList<>();
        req.path("instanceNames").forEach(n -> names.add(JsonNodes.asText(n)));
        service.removeTagsFromOnPremisesInstances(region, names, tags);
        return Response.ok(Map.of()).build();
    }

    private Map<String, Object> extractGroupFields(JsonNode req) throws Exception {
        Map<String, Object> fields = new HashMap<>();
        for (String field : new String[]{"ec2TagFilters", "onPremisesInstanceTagFilters", "autoScalingGroups",
                "deploymentStyle", "blueGreenDeploymentConfiguration", "loadBalancerInfo",
                "ec2TagSet", "onPremisesTagSet", "alarmConfiguration", "autoRollbackConfiguration",
                "triggerConfigurations", "ecsServices", "computePlatform",
                "outdatedInstancesStrategy", "terminationHookEnabled"}) {
            if (req.has(field)) {
                fields.put(field, mapper.treeToValue(req.get(field), Object.class));
            }
        }
        return fields;
    }

    private List<Map<String, String>> parseTagFilters(JsonNode req) {
        if (!req.has("tagFilters") || req.get("tagFilters").isNull()) {
            return List.of();
        }
        JsonNode filterList = req.get("tagFilters");
        if (!filterList.isArray()) {
            throw new AwsException("InvalidTagFilterException", "The specified tag filters are not valid.", 400);
        }
        List<Map<String, String>> result = new ArrayList<>();
        for (JsonNode filter : filterList) {
            if (!filter.isObject()) {
                throw new AwsException("InvalidTagFilterException", "The specified tag filters are not valid.", 400);
            }
            Map<String, String> values = new HashMap<>();
            for (String member : List.of("Key", "Value", "Type")) {
                if (filter.hasNonNull(member)) {
                    JsonNode value = filter.get(member);
                    if (!value.isString()
                            || (member.equals("Type") && !TAG_FILTER_TYPES.contains(JsonNodes.asText(value)))) {
                        throw new AwsException("InvalidTagFilterException", "The specified tag filters are not valid.", 400);
                    }
                    values.put(member, JsonNodes.asText(value));
                }
            }
            result.add(values);
        }
        return result;
    }

    private List<Map<String, String>> parseTags(JsonNode req, String fieldName) {
        return parseTags(req, fieldName, "InvalidTagsToAddException");
    }

    private List<Map<String, String>> parseOptionalTags(JsonNode req, String fieldName) {
        return req.path(fieldName).isNull() ? List.of() : parseTags(req, fieldName);
    }

    private List<Map<String, String>> parseTags(JsonNode req, String fieldName, String invalidType) {
        if (!req.has(fieldName)) {
            return List.of();
        }
        JsonNode tagList = req.get(fieldName);
        if (!tagList.isArray()) {
            throw new AwsException(invalidType, "The specified tags are not valid.", 400);
        }
        List<Map<String, String>> result = new ArrayList<>();
        for (JsonNode tag : tagList) {
            if (!tag.isObject() || !tag.path("Key").isString()
                    || tag.has("Value") && !tag.get("Value").isString()) {
                throw new AwsException(invalidType, "The specified tags are not valid.", 400);
            }
            result.add(Map.of("Key", JsonNodes.asText(tag.get("Key")), "Value", JsonNodes.asText(tag.path("Value"), "")));
        }
        return result;
    }
}

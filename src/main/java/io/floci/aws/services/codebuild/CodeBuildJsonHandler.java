package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestShapeCheck;
import io.floci.aws.services.codebuild.CodeBuildService.BuildPage;
import io.floci.aws.services.codebuild.CodeBuildService.DeletedBuilds;
import io.floci.aws.services.codebuild.CodeBuildService.ProjectPage;
import io.floci.aws.services.codebuild.CodeBuildService.ReportGroupPage;
import io.floci.aws.services.codebuild.CodeBuildService.WebhookChange;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.codebuild.model.ReportGroup;
import io.floci.aws.services.codebuild.model.SourceCredential;
import io.floci.aws.services.codebuild.model.Webhook;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.DeserializationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.module.SimpleModule;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

@ApplicationScoped
public class CodeBuildJsonHandler {

    /**
     * CodeBuild's request bodies, from the vendored {@code aws/codebuild-request-shapes.json}, generated from
     * botocore's CodeBuild model by {@code tools/aws/regen_codebuild_shapes.py}. CodeBuild's own wording has not been
     * measured, so a body is answered with {@link RequestShapeCheck#UNMEASURED_WORDING}: only a boolean member's scalar
     * is checked, and a structure, list or map of the wrong kind is refused too.
     */
    private static final RequestShapeCheck.Operations SHAPES = new RequestShapeCheck.Operations(
            "aws/codebuild-request-shapes.json", "CodeBuild request shapes", RequestShapeCheck.UNMEASURED_WORDING);

    private final CodeBuildService service;
    private final ObjectMapper mapper;

    @Inject
    public CodeBuildJsonHandler(CodeBuildService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper.rebuild()
                .addModule(new SimpleModule().addDeserializer(Boolean.class, new CheckedBooleanDeserializer()))
                .build();
    }

    /**
     * Answers {@code action}, from the API or from a CloudFormation stack. An action this handler does not serve is
     * answered with {@code InvalidAction} before its body is read, whatever it holds. The body of one it serves is
     * checked against CodeBuild's model first ({@link #SHAPES}), so a boolean member the IAM condition keys read no
     * value from, such as a number for {@code environment.privilegedMode}, is never read as one here.
     */
    public Response handle(String action, JsonNode request, String region, String account) throws Exception {
        Served served = switch (action) {
            case "CreateProject" -> () -> createProject(request, region, account);
            case "UpdateProject" -> () -> updateProject(request, region);
            case "DeleteProject" -> () -> deleteProject(request, region);
            case "BatchGetProjects" -> () -> batchGetProjects(request, region);
            case "ListProjects" -> () -> listProjects(request, region);
            case "UpdateProjectVisibility" -> () -> updateProjectVisibility(request, region);
            case "InvalidateProjectCache" -> () -> invalidateProjectCache(request, region);
            case "CreateWebhook" -> () -> createWebhook(request, region, account);
            case "UpdateWebhook" -> () -> updateWebhook(request, region);
            case "DeleteWebhook" -> () -> deleteWebhook(request, region);
            case "PutResourcePolicy" -> () -> putResourcePolicy(request, region);
            case "GetResourcePolicy" -> () -> getResourcePolicy(request, region);
            case "DeleteResourcePolicy" -> () -> deleteResourcePolicy(request, region);
            case "CreateReportGroup" -> () -> createReportGroup(request, region, account);
            case "UpdateReportGroup" -> () -> updateReportGroup(request, region);
            case "DeleteReportGroup" -> () -> deleteReportGroup(request, region);
            case "BatchGetReportGroups" -> () -> batchGetReportGroups(request, region);
            case "ListReportGroups" -> () -> listReportGroups(request, region);
            case "ImportSourceCredentials" -> () -> importSourceCredentials(request, region, account);
            case "ListSourceCredentials" -> () -> listSourceCredentials(region);
            case "DeleteSourceCredentials" -> () -> deleteSourceCredentials(request, region);
            case "ListCuratedEnvironmentImages" -> () -> listCuratedEnvironmentImages();
            case "StartBuild" -> () -> startBuild(request, region, account);
            case "BatchGetBuilds" -> () -> batchGetBuilds(request, region, account);
            case "ListBuilds" -> () -> listBuilds(request, region, account);
            case "ListBuildsForProject" -> () -> listBuildsForProject(request, region, account);
            case "StopBuild" -> () -> stopBuild(request, region, account);
            case "RetryBuild" -> () -> retryBuild(request, region, account);
            case "BatchDeleteBuilds" -> () -> batchDeleteBuilds(request, region, account);
            default -> throw new AwsException("InvalidAction", "Action " + action + " is not supported", 400);
        };
        SHAPES.checkKnown(action, request);
        return served.answer();
    }

    /** An operation this handler serves, answered once its request has been checked. */
    @FunctionalInterface
    private interface Served {
        Response answer() throws Exception;
    }

    /**
     * Reads a boolean member as {@link #SHAPES} lets it through: a JSON boolean, or the text {@code true} or
     * {@code false} in any case, read as {@link JsonBooleanCoercion#deserialized} reads it. Jackson's own binding
     * takes three spellings of each word only, so {@code "fAlse"} would fail after the check had passed it.
     */
    private static final class CheckedBooleanDeserializer extends ValueDeserializer<Boolean> {

        @Override
        public Boolean deserialize(JsonParser parser, DeserializationContext context) {
            return parser.currentToken() == JsonToken.VALUE_STRING
                    ? JsonBooleanCoercion.named(parser.getString())
                    : parser.getBooleanValue();
        }
    }

    private Response createProject(JsonNode req, String region, String account) throws Exception {
        String name = JsonNodes.asText(req.path("name"), null);
        String description = req.has("description") ? JsonNodes.asText(req.path("description")) : null;
        ProjectSource source = req.has("source") ? mapper.treeToValue(req.get("source"), ProjectSource.class) : null;
        List<ProjectSource> secondarySources = parseList(req, "secondarySources", ProjectSource.class);
        String sourceVersion = req.has("sourceVersion") ? JsonNodes.asText(req.path("sourceVersion")) : null;
        ProjectArtifacts artifacts = req.has("artifacts") ? mapper.treeToValue(req.get("artifacts"), ProjectArtifacts.class) : null;
        List<ProjectArtifacts> secondaryArtifacts = parseList(req, "secondaryArtifacts", ProjectArtifacts.class);
        ProjectEnvironment environment = req.has("environment") ? mapper.treeToValue(req.get("environment"), ProjectEnvironment.class) : null;
        String serviceRole = req.has("serviceRole") ? JsonNodes.asText(req.path("serviceRole")) : null;
        Integer timeout = req.has("timeoutInMinutes") ? JsonNodes.asInt(req.path("timeoutInMinutes"), 0) : null;
        Integer queuedTimeout = req.has("queuedTimeoutInMinutes") ? JsonNodes.asInt(req.path("queuedTimeoutInMinutes"), 0) : null;
        String encryptionKey = req.has("encryptionKey") ? JsonNodes.asText(req.path("encryptionKey")) : null;
        List<Map<String, String>> tags = parseTags(req);
        Map<String, Object> logsConfig = req.has("logsConfig") ? mapper.treeToValue(req.get("logsConfig"), Map.class) : null;
        Map<String, Object> vpcConfig = req.has("vpcConfig") ? mapper.treeToValue(req.get("vpcConfig"), Map.class) : null;
        Integer concurrentBuildLimit = req.has("concurrentBuildLimit") ? JsonNodes.asInt(req.path("concurrentBuildLimit"), 0) : null;

        Project project = service.createProject(region, account, name, description,
                source, secondarySources, sourceVersion,
                artifacts, secondaryArtifacts, environment,
                serviceRole, timeout, queuedTimeout, encryptionKey,
                tags, logsConfig, vpcConfig, concurrentBuildLimit);

        return Response.ok(Map.of("project", project)).build();
    }

    private Response updateProject(JsonNode req, String region) throws Exception {
        String name = JsonNodes.asText(req.path("name"), null);
        String description = req.has("description") ? JsonNodes.asText(req.path("description")) : null;
        ProjectSource source = req.has("source") ? mapper.treeToValue(req.get("source"), ProjectSource.class) : null;
        List<ProjectSource> secondarySources = parseList(req, "secondarySources", ProjectSource.class);
        String sourceVersion = req.has("sourceVersion") ? JsonNodes.asText(req.path("sourceVersion")) : null;
        ProjectArtifacts artifacts = req.has("artifacts") ? mapper.treeToValue(req.get("artifacts"), ProjectArtifacts.class) : null;
        List<ProjectArtifacts> secondaryArtifacts = parseList(req, "secondaryArtifacts", ProjectArtifacts.class);
        ProjectEnvironment environment = req.has("environment") ? mapper.treeToValue(req.get("environment"), ProjectEnvironment.class) : null;
        String serviceRole = req.has("serviceRole") ? JsonNodes.asText(req.path("serviceRole")) : null;
        Integer timeout = req.has("timeoutInMinutes") ? JsonNodes.asInt(req.path("timeoutInMinutes"), 0) : null;
        Integer queuedTimeout = req.has("queuedTimeoutInMinutes") ? JsonNodes.asInt(req.path("queuedTimeoutInMinutes"), 0) : null;
        String encryptionKey = req.has("encryptionKey") ? JsonNodes.asText(req.path("encryptionKey")) : null;
        List<Map<String, String>> tags = parseTags(req);
        Map<String, Object> logsConfig = req.has("logsConfig") ? mapper.treeToValue(req.get("logsConfig"), Map.class) : null;
        Map<String, Object> vpcConfig = req.has("vpcConfig") ? mapper.treeToValue(req.get("vpcConfig"), Map.class) : null;
        Integer concurrentBuildLimit = req.has("concurrentBuildLimit") ? JsonNodes.asInt(req.path("concurrentBuildLimit"), 0) : null;

        Project project = service.updateProject(region, name, description,
                source, secondarySources, sourceVersion,
                artifacts, secondaryArtifacts, environment,
                serviceRole, timeout, queuedTimeout, encryptionKey,
                tags, logsConfig, vpcConfig, concurrentBuildLimit);

        return Response.ok(Map.of("project", project)).build();
    }

    private Response deleteProject(JsonNode req, String region) {
        String name = JsonNodes.asText(req.path("name"), null);
        service.deleteProject(region, name);
        return Response.ok(Map.of()).build();
    }

    private Response batchGetProjects(JsonNode req, String region) {
        List<String> names = new ArrayList<>();
        req.path("names").forEach(n -> names.add(JsonNodes.asText(n)));
        List<Project> found = service.batchGetProjects(region, names);
        List<String> foundIdentifiers = found.stream()
                .flatMap(project -> Stream.of(project.getName(), project.getArn()))
                .toList();
        List<String> notFound = names.stream().filter(n -> !foundIdentifiers.contains(n)).toList();
        return Response.ok(Map.of("projects", found, "projectsNotFound", notFound)).build();
    }

    private Response listProjects(JsonNode req, String region) {
        String sortBy = JsonNodes.asText(req.path("sortBy"), null);
        String sortOrder = JsonNodes.asText(req.path("sortOrder"), null);
        JsonNode tokenNode = req.get("nextToken");
        if (tokenNode != null && !tokenNode.isString()) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        String nextToken = tokenNode == null ? null : JsonNodes.asText(tokenNode);
        ProjectPage page = service.listProjectsPage(region, sortBy, sortOrder, nextToken);
        Map<String, Object> result = new HashMap<>();
        result.put("projects", page.projects());
        if (page.nextToken() != null) {
            result.put("nextToken", page.nextToken());
        }
        return Response.ok(result).build();
    }

    private Response updateProjectVisibility(JsonNode req, String region) {
        CodeBuildRequestShapes.check("UpdateProjectVisibility", req);
        Project project = service.updateProjectVisibility(region, JsonNodes.asText(req.path("projectArn")),
                JsonNodes.asText(req.path("projectVisibility")),
                JsonNodes.asText(req.path("resourceAccessRole"), null));
        Map<String, Object> result = new HashMap<>();
        result.put("projectArn", project.getArn());
        result.put("projectVisibility", project.getProjectVisibility());
        if (project.getPublicProjectAlias() != null) {
            result.put("publicProjectAlias", project.getPublicProjectAlias());
        }
        return Response.ok(result).build();
    }

    private Response invalidateProjectCache(JsonNode req, String region) {
        CodeBuildRequestShapes.check("InvalidateProjectCache", req);
        service.invalidateProjectCache(region, JsonNodes.asText(req.path("projectName")));
        return Response.ok(Map.of()).build();
    }

    private Response createWebhook(JsonNode req, String region, String account) {
        CodeBuildRequestShapes.check("CreateWebhook", req);
        WebhookChange created = service.createWebhook(region, account, JsonNodes.asText(req.path("projectName")),
                mapper.treeToValue(req, Webhook.class));
        return webhookResponse(mapper.valueToTree(created.webhook()), created.secret());
    }

    private Response updateWebhook(JsonNode req, String region) {
        CodeBuildRequestShapes.check("UpdateWebhook", req);
        Webhook changes = mapper.treeToValue(req, Webhook.class);
        boolean rotateSecret = req.hasNonNull("rotateSecret")
                && Boolean.TRUE.equals(mapper.treeToValue(req.get("rotateSecret"), Boolean.class));
        WebhookChange updated = service.updateWebhook(region, JsonNodes.asText(req.path("projectName")), changes,
                rotateSecret);
        ObjectNode webhook = mapper.valueToTree(updated.webhook());
        // AWS gives the payload URL in CreateWebhook's answer and in the project alone.
        webhook.remove("payloadUrl");
        return webhookResponse(webhook, updated.secret());
    }

    private static Response webhookResponse(ObjectNode webhook, String secret) {
        if (secret != null) {
            webhook.put("secret", secret);
        }
        return Response.ok(Map.of("webhook", webhook)).build();
    }

    private Response deleteWebhook(JsonNode req, String region) {
        CodeBuildRequestShapes.check("DeleteWebhook", req);
        service.deleteWebhook(region, JsonNodes.asText(req.path("projectName")));
        return Response.ok(Map.of()).build();
    }

    private Response putResourcePolicy(JsonNode req, String region) {
        CodeBuildRequestShapes.check("PutResourcePolicy", req);
        String arn = JsonNodes.asText(req.path("resourceArn"));
        service.putResourcePolicy(region, arn, JsonNodes.asText(req.path("policy")));
        return Response.ok(Map.of("resourceArn", arn)).build();
    }

    private Response getResourcePolicy(JsonNode req, String region) {
        CodeBuildRequestShapes.check("GetResourcePolicy", req);
        return Response.ok(Map.of("policy",
                service.getResourcePolicy(region, JsonNodes.asText(req.path("resourceArn"))))).build();
    }

    private Response deleteResourcePolicy(JsonNode req, String region) {
        CodeBuildRequestShapes.check("DeleteResourcePolicy", req);
        service.deleteResourcePolicy(region, JsonNodes.asText(req.path("resourceArn")));
        return Response.ok(Map.of()).build();
    }

    private Response createReportGroup(JsonNode req, String region, String account) throws Exception {
        String name = JsonNodes.asText(req.path("name"), null);
        String type = JsonNodes.asText(req.path("type"), null);
        Map<String, Object> exportConfig = req.has("exportConfig") ? mapper.treeToValue(req.get("exportConfig"), Map.class) : null;
        List<Map<String, String>> tags = parseTags(req);
        ReportGroup rg = service.createReportGroup(region, account, name, type, exportConfig, tags);
        return Response.ok(Map.of("reportGroup", rg)).build();
    }

    private Response updateReportGroup(JsonNode req, String region) throws Exception {
        String arn = JsonNodes.asText(req.path("arn"), null);
        Map<String, Object> exportConfig = req.has("exportConfig") ? mapper.treeToValue(req.get("exportConfig"), Map.class) : null;
        List<Map<String, String>> tags = parseTags(req);
        ReportGroup rg = service.updateReportGroup(region, arn, exportConfig, tags);
        return Response.ok(Map.of("reportGroup", rg)).build();
    }

    private Response deleteReportGroup(JsonNode req, String region) {
        String arn = JsonNodes.asText(req.path("arn"), null);
        service.deleteReportGroup(region, arn);
        return Response.ok(Map.of()).build();
    }

    private Response batchGetReportGroups(JsonNode req, String region) {
        List<String> arns = new ArrayList<>();
        req.path("reportGroupArns").forEach(a -> arns.add(JsonNodes.asText(a)));
        List<ReportGroup> found = service.batchGetReportGroups(region, arns);
        List<String> foundArns = found.stream().map(ReportGroup::getArn).toList();
        List<String> notFound = arns.stream().filter(a -> !foundArns.contains(a)).toList();
        return Response.ok(Map.of("reportGroups", found, "reportGroupsNotFound", notFound)).build();
    }

    private Response listReportGroups(JsonNode req, String region) {
        JsonNode sizeNode = req.get("maxResults");
        if (sizeNode != null && (!sizeNode.isIntegralNumber() || !JsonNodes.canConvertToInt(sizeNode))) {
            throw new AwsException("InvalidInputException", "Invalid maxResults", 400);
        }
        JsonNode tokenNode = req.get("nextToken");
        if (tokenNode != null && !tokenNode.isString()) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        ReportGroupPage page = service.listReportGroupsPage(region,
                JsonNodes.asText(req.path("sortBy"), null), JsonNodes.asText(req.path("sortOrder"), null),
                sizeNode == null ? 100 : JsonNodes.intValue(sizeNode), tokenNode == null ? null : JsonNodes.asText(tokenNode));
        Map<String, Object> result = new HashMap<>();
        result.put("reportGroups", page.reportGroups());
        if (page.nextToken() != null) {
            result.put("nextToken", page.nextToken());
        }
        return Response.ok(result).build();
    }

    private Response importSourceCredentials(JsonNode req, String region, String account) {
        String token = JsonNodes.asText(req.path("token"), null);
        String serverType = JsonNodes.asText(req.path("serverType"), null);
        String authType = JsonNodes.asText(req.path("authType"), null);
        Boolean shouldOverwrite = req.has("shouldOverwrite") ? JsonNodes.asBoolean(req.path("shouldOverwrite"), false) : null;
        SourceCredential cred = service.importSourceCredentials(region, account, token, serverType, authType, shouldOverwrite);
        return Response.ok(Map.of("arn", cred.getArn())).build();
    }

    private Response listSourceCredentials(String region) {
        List<SourceCredential> creds = service.listSourceCredentials(region);
        return Response.ok(Map.of("sourceCredentialsInfos", creds)).build();
    }

    private Response deleteSourceCredentials(JsonNode req, String region) {
        String arn = JsonNodes.asText(req.path("arn"), null);
        service.deleteSourceCredentials(region, arn);
        return Response.ok(Map.of("arn", arn)).build();
    }

    private Response listCuratedEnvironmentImages() {
        return Response.ok(Map.of("platforms", service.listCuratedEnvironmentImages())).build();
    }

    private Response startBuild(JsonNode req, String region, String account) throws Exception {
        String projectName = JsonNodes.asText(req.path("projectName"), null);
        String buildspecOverride = req.has("buildspecOverride") ? JsonNodes.asText(req.path("buildspecOverride"), null) : null;
        ProjectEnvironment envOverride = req.has("environmentVariablesOverride") || req.has("privilegedModeOverride")
                || req.has("environmentTypeOverride") ? buildEnvOverride(req) : null;
        ProjectArtifacts artifactsOverride = req.has("artifactsOverride")
                ? mapper.treeToValue(req.get("artifactsOverride"), ProjectArtifacts.class) : null;
        String sourceVersion = req.has("sourceVersion") ? JsonNodes.asText(req.path("sourceVersion"), null) : null;
        Integer timeout = req.has("timeoutInMinutes") ? JsonNodes.asInt(req.path("timeoutInMinutes"), 0) : null;
        String imageOverride = req.has("imageOverride") ? JsonNodes.asText(req.path("imageOverride"), null) : null;
        String computeTypeOverride = req.has("computeTypeOverride") ? JsonNodes.asText(req.path("computeTypeOverride"), null) : null;

        Build build = service.startBuild(region, account, projectName, buildspecOverride,
                envOverride, artifactsOverride, sourceVersion, timeout, imageOverride, computeTypeOverride);
        return Response.ok(Map.of("build", build)).build();
    }

    private ProjectEnvironment buildEnvOverride(JsonNode req) throws Exception {
        ProjectEnvironment env = new ProjectEnvironment();
        if (req.has("environmentVariablesOverride")) {
            List<Map<String, String>> vars = new ArrayList<>();
            for (JsonNode v : req.get("environmentVariablesOverride")) {
                Map<String, String> m = new HashMap<>();
                m.put("name", JsonNodes.asText(v.path("name")));
                m.put("value", JsonNodes.asText(v.path("value")));
                m.put("type", JsonNodes.asText(v.path("type"), "PLAINTEXT"));
                vars.add(m);
            }
            env.setEnvironmentVariables(vars);
        }
        if (req.has("imageOverride")) {
            env.setImage(JsonNodes.asText(req.path("imageOverride"), null));
        }
        if (req.has("computeTypeOverride")) {
            env.setComputeType(JsonNodes.asText(req.path("computeTypeOverride"), null));
        }
        if (req.has("privilegedModeOverride")) {
            // The body check left a JSON boolean or "true" or "false" in any case, read as IAM reads it.
            Boolean privileged = JsonBooleanCoercion.deserialized(req.path("privilegedModeOverride"));
            env.setPrivilegedMode(Boolean.TRUE.equals(privileged));
        }
        if (req.has("environmentTypeOverride")) {
            env.setType(JsonNodes.asText(req.path("environmentTypeOverride"), null));
        }
        return env;
    }

    private Response batchGetBuilds(JsonNode req, String region, String account) {
        List<String> ids = new ArrayList<>();
        req.path("ids").forEach(n -> ids.add(JsonNodes.asText(n)));
        List<Build> found = service.batchGetBuilds(region, account, ids);
        List<String> foundIds = found.stream().map(Build::getId).toList();
        List<String> notFound = ids.stream().filter(id -> !foundIds.contains(id)).toList();
        return Response.ok(Map.of("builds", found, "buildsNotFound", notFound)).build();
    }

    private Response listBuilds(JsonNode req, String region, String account) {
        BuildPage page = service.listBuildsPage(region, account,
                JsonNodes.asText(req.path("sortOrder"), null), buildListToken(req));
        return buildListResponse(page);
    }

    private Response listBuildsForProject(JsonNode req, String region, String account) {
        String projectName = JsonNodes.asText(req.path("projectName"), null);
        BuildPage page = service.listBuildsForProjectPage(region, account, projectName,
                JsonNodes.asText(req.path("sortOrder"), null), buildListToken(req));
        return buildListResponse(page);
    }

    private String buildListToken(JsonNode req) {
        JsonNode token = req.get("nextToken");
        if (token != null && !token.isString()) {
            throw new AwsException("InvalidInputException", "Invalid nextToken", 400);
        }
        return token == null ? null : JsonNodes.asText(token);
    }

    private Response buildListResponse(BuildPage page) {
        Map<String, Object> result = new HashMap<>();
        result.put("ids", page.ids());
        if (page.nextToken() != null) {
            result.put("nextToken", page.nextToken());
        }
        return Response.ok(result).build();
    }

    private Response stopBuild(JsonNode req, String region, String account) {
        String id = JsonNodes.asText(req.path("id"), null);
        service.stopBuild(region, account, id);
        Build build = service.getBuild(region, account, id);
        return Response.ok(Map.of("build", build)).build();
    }

    private Response retryBuild(JsonNode req, String region, String account) {
        String id = JsonNodes.asText(req.path("id"), null);
        Build build = service.retryBuild(region, account, id);
        return Response.ok(Map.of("build", build)).build();
    }

    private Response batchDeleteBuilds(JsonNode req, String region, String account) {
        if (req.path("ids").isArray() && req.path("ids").isEmpty()) {
            throw new AwsException("InvalidInputException", "The input build ID list cannot be empty.", 400);
        }
        CodeBuildRequestShapes.check("BatchDeleteBuilds", req);
        DeletedBuilds result = service.batchDeleteBuilds(region, account,
                req.path("ids").valueStream().map(JsonNodes::asText).toList());
        return Response.ok(Map.of("buildsDeleted", result.deleted(), "buildsNotDeleted", result.running().stream()
                .map(arn -> Map.of("id", arn, "statusCode", "BUILD_IN_PROGRESS"))
                .toList())).build();
    }

    private <T> List<T> parseList(JsonNode req, String field, Class<T> type) throws Exception {
        if (!req.has(field) || req.get(field).isNull()) {
            return null;
        }
        List<T> result = new ArrayList<>();
        for (JsonNode node : req.get(field)) {
            result.add(mapper.treeToValue(node, type));
        }
        return result;
    }

    private List<Map<String, String>> parseTags(JsonNode req) {
        if (!req.has("tags") || req.get("tags").isNull()) {
            return null;
        }
        List<Map<String, String>> tags = new ArrayList<>();
        for (JsonNode tag : req.get("tags")) {
            Map<String, String> t = new HashMap<>();
            t.put("key", JsonNodes.asText(tag.path("key")));
            t.put("value", JsonNodes.asText(tag.path("value")));
            tags.add(t);
        }
        return tags;
    }
}

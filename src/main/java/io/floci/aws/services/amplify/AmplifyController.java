package io.floci.aws.services.amplify;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplify.AmplifyDeploymentService.Reserved;
import io.floci.aws.services.amplify.AmplifyService.DeletedApp;
import io.floci.aws.services.amplify.AmplifyService.ProductionBranch;
import io.floci.aws.services.amplify.model.App;
import io.floci.aws.services.amplify.model.BackendEnvironment;
import io.floci.aws.services.amplify.model.Branch;
import io.floci.aws.services.amplify.model.Job;
import io.floci.aws.services.amplify.model.Webhook;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/** Amplify's REST JSON routes, mounted under {@link AmplifyRouteFilter#INTERNAL_PREFIX}. */
@Path(AmplifyRouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyController {

    /** Members AWS answers as null that no supported request sets. */
    private static final List<String> NOT_KEPT_OF_AN_APP = List.of("buildConfiguration", "connectionArn",
            "productionBranch", "wafConfiguration", "webhookCreateTime");
    private static final List<String> NOT_KEPT_OF_A_BRANCH = List.of("associatedResources", "destinationBranch",
            "sourceBranch", "thumbnailUrl");

    private static final String DOMAIN = "domainAssociation";

    private final AmplifyService service;
    private final AmplifyDeploymentService deployments;
    private final AmplifyAccessLogs accessLogs;
    private final AmplifyDomainService domains;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyController(AmplifyService service, AmplifyDeploymentService deployments,
                             AmplifyAccessLogs accessLogs, AmplifyDomainService domains,
                             RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.deployments = deployments;
        this.accessLogs = accessLogs;
        this.domains = domains;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/apps")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createApp(@Context HttpHeaders headers, String body) {
        return one("app", created(appNode(service.createApp(readTree(body), region(headers)))));
    }

    @GET
    @Path("/apps")
    public Response listApps(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                             @QueryParam("nextToken") String nextToken) {
        return page("apps", service.listApps(pageSize(maxResults), nextToken, region(headers)), this::appNode);
    }

    @GET
    @Path("/apps/{appId}")
    public Response getApp(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        return one("app", appNode(service.getApp(appId, region(headers))));
    }

    @POST
    @Path("/apps/{appId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateApp(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("app", appNode(service.updateApp(appId, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}")
    public Response deleteApp(@Context HttpHeaders headers, @PathParam("appId") String appId) {
        DeletedApp deleted = service.deleteApp(appId, region(headers));
        return one("app", deleted(appNode(deleted.app(), deleted.productionBranch(), deleted.webAclArn())));
    }

    @POST
    @Path("/apps/{appId}/accesslogs")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response generateAccessLogs(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        ObjectNode response = objectMapper.createObjectNode();
        return Response.ok(response.put("logUrl", accessLogs.generate(appId, readTree(body), region(headers))))
                .build();
    }

    @POST
    @Path("/apps/{appId}/branches")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createBranch(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("branch",
                created(branchNode(service.createBranch(appId, readTree(body), region(headers)))));
    }

    @GET
    @Path("/apps/{appId}/branches")
    public Response listBranches(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        return page("branches", service.listBranches(appId, pageSize(maxResults), nextToken, region(headers)),
                this::branchNode);
    }

    @GET
    @Path("/apps/{appId}/branches/{branchName}")
    public Response getBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                              @PathParam("branchName") String branchName) {
        return one("branch", branchNode(service.getBranch(appId, branchName, region(headers))));
    }

    @POST
    @Path("/apps/{appId}/branches/{branchName}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("branchName") String branchName, String body) {
        return one("branch",
                branchNode(service.updateBranch(appId, branchName, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}/branches/{branchName}")
    public Response deleteBranch(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @PathParam("branchName") String branchName) {
        return one("branch", deleted(branchNode(service.deleteBranch(appId, branchName, region(headers)))));
    }

    @POST
    @Path("/apps/{appId}/domains")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createDomainAssociation(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                            String body) {
        return one(DOMAIN, domains.create(appId, readTree(body), region(headers)));
    }

    @GET
    @Path("/apps/{appId}/domains")
    public Response listDomainAssociations(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                           @QueryParam("maxResults") String maxResults,
                                           @QueryParam("nextToken") String nextToken) {
        return page("domainAssociations", domains.list(appId, pageSize(maxResults), nextToken, region(headers)),
                Function.identity());
    }

    @GET
    @Path("/apps/{appId}/domains/{domainName}")
    public Response getDomainAssociation(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                         @PathParam("domainName") String domainName) {
        return one(DOMAIN, domains.get(appId, domainName, region(headers)));
    }

    @POST
    @Path("/apps/{appId}/domains/{domainName}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateDomainAssociation(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                            @PathParam("domainName") String domainName, String body) {
        return one(DOMAIN, domains.update(appId, domainName, readTree(body), region(headers)));
    }

    @DELETE
    @Path("/apps/{appId}/domains/{domainName}")
    public Response deleteDomainAssociation(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                            @PathParam("domainName") String domainName) {
        return one(DOMAIN, domains.delete(appId, domainName, region(headers)));
    }

    @POST
    @Path("/apps/{appId}/webhooks")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createWebhook(@Context HttpHeaders headers, @PathParam("appId") String appId, String body) {
        return one("webhook", webhookNode(service.createWebhook(appId, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/webhooks")
    public Response listWebhooks(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        return page("webhooks", service.listWebhooks(appId, pageSize(maxResults), nextToken, region(headers)),
                this::webhookNode);
    }

    @GET
    @Path("/webhooks/{webhookId}")
    public Response getWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId) {
        return one("webhook", webhookNode(service.getWebhook(webhookId, region(headers))));
    }

    @POST
    @Path("/webhooks/{webhookId}")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response updateWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId,
                                  String body) {
        return one("webhook", webhookNode(service.updateWebhook(webhookId, readTree(body), region(headers))));
    }

    @DELETE
    @Path("/webhooks/{webhookId}")
    public Response deleteWebhook(@Context HttpHeaders headers, @PathParam("webhookId") String webhookId) {
        return one("webhook", webhookNode(service.deleteWebhook(webhookId, region(headers))));
    }

    @POST
    @Path("/apps/{appId}/backendenvironments")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                             String body) {
        return one("backendEnvironment",
                environmentNode(service.createBackendEnvironment(appId, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/backendenvironments")
    public Response listBackendEnvironments(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                            @QueryParam("environmentName") String environmentName,
                                            @QueryParam("maxResults") String maxResults,
                                            @QueryParam("nextToken") String nextToken) {
        return page("backendEnvironments", service.listBackendEnvironments(appId, environmentName,
                pageSize(maxResults), nextToken, region(headers)), this::environmentNode);
    }

    @GET
    @Path("/apps/{appId}/backendenvironments/{environmentName}")
    public Response getBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                          @PathParam("environmentName") String environmentName) {
        return one("backendEnvironment",
                environmentNode(service.getBackendEnvironment(appId, environmentName, region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}/backendenvironments/{environmentName}")
    public Response deleteBackendEnvironment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                             @PathParam("environmentName") String environmentName) {
        return one("backendEnvironment",
                environmentNode(service.deleteBackendEnvironment(appId, environmentName, region(headers))));
    }

    @POST
    @Path("/apps/{appId}/branches/{branchName}/deployments")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response createDeployment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                     @PathParam("branchName") String branchName, String body) {
        Reserved reserved = deployments.createDeployment(appId, branchName, readTree(body), region(headers));
        ObjectNode response = objectMapper.createObjectNode();
        response.put("jobId", String.valueOf(reserved.job().number()));
        response.set("fileUploadUrls", objectMapper.valueToTree(reserved.fileUploadUrls()));
        response.put("zipUploadUrl", reserved.zipUploadUrl());
        return Response.ok(response).build();
    }

    @POST
    @Path("/apps/{appId}/branches/{branchName}/deployments/start")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response startDeployment(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                    @PathParam("branchName") String branchName, String body) {
        return one("jobSummary",
                summaryNode(deployments.startDeployment(appId, branchName, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/branches/{branchName}/jobs")
    public Response listJobs(@Context HttpHeaders headers, @PathParam("appId") String appId,
                             @PathParam("branchName") String branchName, @QueryParam("maxResults") String maxResults,
                             @QueryParam("nextToken") String nextToken) {
        return page("jobSummaries", deployments.listJobs(appId, branchName, pageSize(maxResults), nextToken,
                region(headers)), this::summaryNode);
    }

    @POST
    @Path("/apps/{appId}/branches/{branchName}/jobs")
    @Consumes(MediaType.APPLICATION_JSON)
    public Response startJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                             @PathParam("branchName") String branchName, String body) {
        return one("jobSummary", summaryNode(deployments.startJob(appId, branchName, readTree(body), region(headers))));
    }

    @GET
    @Path("/apps/{appId}/branches/{branchName}/jobs/{jobId}")
    public Response getJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                           @PathParam("branchName") String branchName, @PathParam("jobId") String jobId) {
        Job job = deployments.getJob(appId, branchName, jobId, region(headers));
        ObjectNode node = objectMapper.createObjectNode();
        node.set("summary", summaryNode(job));
        ArrayNode steps = node.putArray("steps");
        job.steps().forEach(step -> steps.add(stepNode(job, step)));
        return one("job", node);
    }

    @DELETE
    @Path("/apps/{appId}/branches/{branchName}/jobs/{jobId}")
    public Response deleteJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                              @PathParam("branchName") String branchName, @PathParam("jobId") String jobId) {
        return one("jobSummary", summaryNode(deployments.deleteJob(appId, branchName, jobId, region(headers))));
    }

    @DELETE
    @Path("/apps/{appId}/branches/{branchName}/jobs/{jobId}/stop")
    public Response stopJob(@Context HttpHeaders headers, @PathParam("appId") String appId,
                            @PathParam("branchName") String branchName, @PathParam("jobId") String jobId) {
        return one("jobSummary", summaryNode(deployments.stopJob(appId, branchName, jobId, region(headers))));
    }

    @GET
    @Path("/apps/{appId}/branches/{branchName}/jobs/{jobId}/artifacts")
    public Response listArtifacts(@Context HttpHeaders headers, @PathParam("appId") String appId,
                                  @PathParam("branchName") String branchName, @PathParam("jobId") String jobId,
                                  @QueryParam("maxResults") String maxResults,
                                  @QueryParam("nextToken") String nextToken) {
        return page("artifacts", deployments.listArtifacts(appId, branchName, jobId, pageSize(maxResults), nextToken,
                region(headers)), artifact -> objectMapper.createObjectNode()
                .put("artifactFileName", artifact.fileName()).put("artifactId", artifact.id()));
    }

    @GET
    @Path("/artifacts/{artifactId}")
    public Response getArtifactUrl(@Context HttpHeaders headers, @PathParam("artifactId") String artifactId) {
        return Response.ok(objectMapper.createObjectNode().put("artifactId", artifactId)
                .put("artifactUrl", deployments.testArtifactUrl(artifactId, region(headers)))).build();
    }

    /** A job's summary. AWS answers null for the commit, and the type, of a job that deployed no repository. */
    private ObjectNode summaryNode(Job job) {
        Job.Build build = job.build();
        return objectMapper.createObjectNode()
                .put("jobArn", job.jobArn())
                .put("jobId", String.valueOf(job.number()))
                .put("commitId", build == null ? null : build.commitId())
                .put("commitMessage", build == null ? null : build.commitMessage())
                .put("commitTime", build == null ? null : build.commitTime())
                .put("startTime", job.startTime())
                .put("status", job.status())
                .put("endTime", job.endTime())
                .put("jobType", build == null ? null : build.type())
                .put("sourceUrl", job.sourceUrl())
                .put("sourceUrlType", job.sourceUrlType());
    }

    private ObjectNode stepNode(Job job, Job.Step step) {
        boolean tested = AmplifyDeploymentService.hasTestArtifacts(step);
        return objectMapper.createObjectNode()
                .put("stepName", step.stepName())
                .put("startTime", step.startTime())
                .put("status", step.status())
                .put("endTime", step.endTime())
                .put("logUrl", step.hasFiles() || step.hasLog() ? deployments.logUrl(job, step) : null)
                .put("artifactsUrl", step.hasFiles() && !tested ? deployments.artifactUrl(job) : null)
                .put("testArtifactsUrl", tested ? deployments.testArtifactsUrl(job) : null)
                .put("testConfigUrl", tested ? deployments.testReportUrl(job).orElse(null) : null)
                .putNull("screenshots")
                .put("statusReason", step.statusReason())
                .putNull("context");
    }

    private ObjectNode webhookNode(Webhook webhook) {
        ObjectNode node = objectMapper.valueToTree(webhook);
        node.remove("tags");
        return node;
    }

    private ObjectNode environmentNode(BackendEnvironment environment) {
        return objectMapper.valueToTree(environment);
    }

    private ObjectNode appNode(App app) {
        return appNode(app, service.productionBranch(app), service.webAclArn(app));
    }

    private ObjectNode appNode(App app, Optional<ProductionBranch> productionBranch, Optional<String> webAclArn) {
        ObjectNode node = objectMapper.valueToTree(app);
        NOT_KEPT_OF_AN_APP.forEach(node::putNull);
        productionBranch.ifPresent(branch -> {
            Job deployed = branch.deployed().orElse(null);
            node.putObject("productionBranch")
                    .put("branchName", branch.name())
                    .put("lastDeployTime", deployed == null ? null : deployed.endTime())
                    .put("status", deployed == null ? null : deployed.status())
                    .putNull("thumbnailUrl");
        });
        webAclArn.ifPresent(arn -> node.putObject("wafConfiguration")
                .put("webAclArn", arn)
                .put("wafStatus", "ASSOCIATION_SUCCESS"));
        return node;
    }

    private ObjectNode branchNode(Branch branch) {
        ObjectNode node = objectMapper.valueToTree(branch);
        node.remove("lastJobNumber");
        node.set("customDomains", objectMapper.valueToTree(service.customDomains(branch)));
        NOT_KEPT_OF_A_BRANCH.forEach(node::putNull);
        return node;
    }

    /** A new resource, which reports its tags only when the request set some. */
    private static ObjectNode created(ObjectNode resource) {
        return resource.path("tags").isEmpty() ? resource.putNull("tags") : resource;
    }

    /** A deleted resource, whose tags AWS no longer reports. */
    private static ObjectNode deleted(ObjectNode resource) {
        return resource.putNull("tags");
    }

    private Response one(String member, ObjectNode value) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set(member, value);
        return Response.ok(response).build();
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, ObjectNode> node) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray(member);
        page.items().forEach(item -> items.add(node.apply(item)));
        response.put("nextToken", page.nextToken());
        return Response.ok(response).build();
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private static Integer pageSize(String maxResults) {
        return Pagination.parseMaxResults(maxResults, AmplifyRequestShapes.BAD_REQUEST);
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (JacksonException e) {
            throw new AwsException(AmplifyRequestShapes.BAD_REQUEST, "The request body is not valid JSON.", 400);
        }
    }
}

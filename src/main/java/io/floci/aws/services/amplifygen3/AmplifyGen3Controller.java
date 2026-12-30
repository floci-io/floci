package io.floci.aws.services.amplifygen3;

import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amplify.DomainDns;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.File;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.Folder;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl;
import io.floci.aws.services.amplifygen3.model.Gen3AccessControl.Condition;
import io.floci.aws.services.amplifygen3.model.Gen3Alias;
import io.floci.aws.services.amplifygen3.model.Gen3Alias.Rollout;
import io.floci.aws.services.amplifygen3.model.Gen3App;
import io.floci.aws.services.amplifygen3.model.Gen3Branch;
import io.floci.aws.services.amplifygen3.model.Gen3Branch.Key;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Backend;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.GitSource;
import io.floci.aws.services.amplifygen3.model.Gen3Deployment.Migration;
import io.floci.aws.services.amplifygen3.model.Gen3Domain;
import io.floci.aws.services.amplifygen3.model.Gen3Domain.Failure;
import io.floci.aws.services.amplifygen3.model.Gen3Environment;
import io.floci.aws.services.amplifygen3.model.Gen3Environment.Variable;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.amplifygen3.model.Gen3Integration;
import io.floci.aws.services.amplifygen3.model.Gen3IntegrationConnection;
import io.floci.aws.services.amplifygen3.model.Gen3NetworkConnector;
import io.floci.aws.services.amplifygen3.model.Gen3SourceUpload;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.PATCH;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Amplify Gen 3's REST JSON routes, mounted under {@link AmplifyGen3RouteFilter#INTERNAL_PREFIX}. */
@Path(AmplifyGen3RouteFilter.INTERNAL_PREFIX)
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class AmplifyGen3Controller {

    private static final String ENVIRONMENT = "/apps/{appName}/environments/{environmentName}";
    private static final String IDENTITY_PROVIDER = "/apps/{appName}/identity-provider-config";

    private final AmplifyGen3Service service;
    private final Gen3SourceUploads uploads;
    private final Gen3Deployments deployments;
    private final Gen3Aliases aliases;
    private final Gen3Branches branches;
    private final Gen3ApiKeys apiKeys;
    private final Gen3Restores restores;
    private final Gen3Domains domains;
    private final Gen3Access access;
    private final Gen3NetworkConnectors connectors;
    private final Gen3Integrations integrations;
    private final Gen3GitConnections gitConnections;
    private final Gen3GitDeliveries gitDeliveries;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;

    @Inject
    public AmplifyGen3Controller(AmplifyGen3Service service, Gen3SourceUploads uploads,
                                 Gen3Deployments deployments, Gen3Aliases aliases, Gen3Branches branches,
                                 Gen3ApiKeys apiKeys, Gen3Restores restores, Gen3Domains domains,
                                 Gen3Access access, Gen3NetworkConnectors connectors, Gen3Integrations integrations,
                                 Gen3GitConnections gitConnections, Gen3GitDeliveries gitDeliveries,
                                 RegionResolver regionResolver, ObjectMapper objectMapper) {
        this.service = service;
        this.uploads = uploads;
        this.deployments = deployments;
        this.aliases = aliases;
        this.branches = branches;
        this.apiKeys = apiKeys;
        this.restores = restores;
        this.domains = domains;
        this.access = access;
        this.connectors = connectors;
        this.integrations = integrations;
        this.gitConnections = gitConnections;
        this.gitDeliveries = gitDeliveries;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @POST
    @Path("/apps")
    public Response createApp(@Context HttpHeaders headers, String body) {
        return ok(object().put("AppArn", service.createApp(members(body), region(headers)).arn()));
    }

    @GET
    @Path("/apps")
    public Response listApps(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                             @QueryParam("nextToken") String nextToken) {
        return page("Apps", service.listApps(size(maxResults), nextToken, region(headers)),
                app -> appNode(app).without(List.of("Web", "Backend")));
    }

    @GET
    @Path("/apps/{appName}")
    public Response getApp(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        return ok(appNode(service.getApp(appName, region(headers))));
    }

    @PATCH
    @Path("/apps/{appName}")
    public Response updateApp(@Context HttpHeaders headers, @PathParam("appName") String appName, String body) {
        service.updateApp(appName, members(body), region(headers));
        return ok(object());
    }

    @DELETE
    @Path("/apps/{appName}")
    public Response deleteApp(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        service.deleteApp(appName, region(headers));
        return ok(object());
    }

    @DELETE
    @Path("/apps/{appName}/backend")
    public Response deleteBackendFromApp(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        service.deleteBackend(appName, region(headers));
        return ok(object());
    }

    @POST
    @Path("/apps/{appName}/backend/resume")
    public Response resumeBackend(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        service.resumeBackend(appName, region(headers));
        return ok(object());
    }

    @GET
    @Path(ENVIRONMENT + "/branches")
    public Response listBranches(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                 @PathParam("environmentName") String name,
                                 @QueryParam("maxResults") String maxResults,
                                 @QueryParam("nextToken") String nextToken) {
        return page("Branches", branches.list(appName, name, size(maxResults), nextToken, region(headers)),
                AmplifyGen3Controller::branchNode);
    }

    @GET
    @Path(ENVIRONMENT + "/branches/{branchName}")
    public Response getBranch(@Context HttpHeaders headers, @PathParam("appName") String appName,
                              @PathParam("environmentName") String name, @PathParam("branchName") String branchName) {
        Gen3Branches.Described described = branches.get(appName, name, branchName, region(headers));
        Gen3Branch branch = described.branch();
        ObjectNode node = branchNode(branch).put("AppName", appName).put("EnvironmentName", name);
        ObjectNode backend = node.putObject("Backend").put("Status", branch.status());
        if (branch.database() != null) {
            backend.set("DatabaseConfig", branch.database());
        }
        if (branch.auth() != null) {
            backend.put("Auth", branch.auth());
        }
        if (described.url() != null) {
            backend.put("Url", described.url());
        }
        if (described.endpoint() != null) {
            backend.putObject("DatabaseConnection").put("Host", described.endpoint().host())
                    .put("Port", described.endpoint().port()).put("Username", Gen3Databases.ADMIN)
                    .put("DatabaseName", Gen3Databases.DATABASE);
        }
        return ok(node);
    }

    @DELETE
    @Path(ENVIRONMENT + "/branches/{branchName}")
    public Response deleteBranch(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                 @PathParam("environmentName") String name,
                                 @PathParam("branchName") String branchName) {
        branches.delete(appName, name, branchName, region(headers));
        return ok(object());
    }

    @POST
    @Path("/apps/{appName}/environments")
    public Response createEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      String body) {
        return ok(object().put("EnvironmentArn",
                service.createEnvironment(appName, members(body), region(headers)).arn()));
    }

    @GET
    @Path("/apps/{appName}/environments")
    public Response listEnvironments(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken) {
        return page("Environments", service.listEnvironments(appName, size(maxResults), nextToken, region(headers)),
                environment -> summaryNode(appName, environment));
    }

    @GET
    @Path(ENVIRONMENT)
    public Response getEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                   @PathParam("environmentName") String name) {
        return ok(environmentNode(appName, service.getEnvironment(appName, name, region(headers))));
    }

    /** AWS answers the environment, though its model gives this answer no members. */
    @PATCH
    @Path(ENVIRONMENT)
    public Response updateEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      @PathParam("environmentName") String name, String body) {
        return ok(environmentNode(appName, service.updateEnvironment(appName, name, members(body), region(headers))));
    }

    @DELETE
    @Path(ENVIRONMENT)
    public Response deleteEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                      @PathParam("environmentName") String name) {
        service.deleteEnvironment(appName, name, region(headers));
        return ok(object());
    }

    @PUT
    @Path(ENVIRONMENT + "/environment-variables")
    public Response putEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                            @PathParam("environmentName") String name, String body) {
        service.putVariables(appName, name, members(body), region(headers));
        return ok(object());
    }

    @GET
    @Path(ENVIRONMENT + "/environment-variables")
    public Response listEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                             @PathParam("environmentName") String name,
                                             @QueryParam("maxResults") String maxResults,
                                             @QueryParam("nextToken") String nextToken) {
        return page("EnvironmentVariables",
                service.listVariables(appName, name, size(maxResults), nextToken, region(headers)),
                this::variableNode);
    }

    @DELETE
    @Path(ENVIRONMENT + "/environment-variables")
    public Response deleteEnvironmentVariables(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                               @PathParam("environmentName") String name,
                                               @QueryParam("keys") List<String> keys) {
        service.deleteVariables(appName, name, keys, region(headers));
        return ok(object());
    }

    @PUT
    @Path(IDENTITY_PROVIDER)
    public Response putIdentityProviderConfig(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                              String body) {
        access.putProvider(appName, members(body), region(headers));
        return ok(object().put("Status", Gen3IdentityProvider.ACTIVE));
    }

    @GET
    @Path(IDENTITY_PROVIDER)
    public Response getIdentityProviderConfig(@Context HttpHeaders headers, @PathParam("appName") String appName) {
        return ok(providerNode(access.getProvider(appName, region(headers))));
    }

    @DELETE
    @Path(IDENTITY_PROVIDER)
    public Response deleteIdentityProviderConfig(@Context HttpHeaders headers,
                                                 @PathParam("appName") String appName) {
        access.deleteProvider(appName, region(headers));
        return ok(object());
    }

    @PATCH
    @Path(IDENTITY_PROVIDER + "/secret")
    public Response rotateIdentityProviderSecret(@Context HttpHeaders headers,
                                                 @PathParam("appName") String appName, String body) {
        access.rotateSecret(appName, members(body), region(headers));
        return ok(object());
    }

    /** It is on by now, but AWS answers before it is. */
    @POST
    @Path(ENVIRONMENT + "/access-control")
    public Response enableAccessControl(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                        @PathParam("environmentName") String name, String body) {
        access.enable(appName, name, members(body), region(headers));
        return ok(object().put("Status", Gen3AccessControl.ENABLING));
    }

    @PATCH
    @Path(ENVIRONMENT + "/access-control")
    public Response updateAccessControl(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                        @PathParam("environmentName") String name, String body) {
        boolean ruled = access.update(appName, name, members(body), region(headers));
        return ok(object().put("Status", ruled ? Gen3AccessControl.UPDATING : Gen3AccessControl.ENABLED));
    }

    @DELETE
    @Path(ENVIRONMENT + "/access-control")
    public Response disableAccessControl(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                         @PathParam("environmentName") String name) {
        access.disable(appName, name, region(headers));
        return ok(object());
    }

    @GET
    @Path(ENVIRONMENT + "/access-control")
    public Response getAccessControl(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                     @PathParam("environmentName") String name) {
        Gen3AccessControl control = access.get(appName, name, region(headers));
        return ok(controlNode(control).put("AppName", appName).put("UpdatedAt", control.updatedAt()));
    }

    @GET
    @Path("/apps/{appName}/access-controls")
    public Response listAccessControls(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                       @QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        return page("AccessControls", access.list(appName, size(maxResults), nextToken, region(headers)),
                this::controlNode);
    }

    @GET
    @Path("/violations")
    public Response listPlanViolations(@QueryParam("targetPlan") String targetPlan,
                                       @QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        return page("Violations", service.listPlanViolations(targetPlan, size(maxResults), nextToken),
                this::violationNode);
    }

    @POST
    @Path("/source-uploads")
    public Response createSourceUpload(@Context HttpHeaders headers, String body) {
        Gen3SourceUpload upload = uploads.create(members(body), region(headers));
        ObjectNode answer = object().put("SourceUploadId", upload.id());
        answer.set("ZipUpload", zipNode(upload));
        return ok(answer.put("UploadExpiresAt", upload.expiresAt()));
    }

    @GET
    @Path("/source-uploads")
    public Response listSourceUploads(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                                      @QueryParam("nextToken") String nextToken) {
        String region = region(headers);
        return page("SourceUploads", uploads.list(size(maxResults), nextToken, region),
                upload -> uploadNode(upload, region));
    }

    @GET
    @Path("/source-uploads/{sourceUploadId}")
    public Response getSourceUpload(@Context HttpHeaders headers, @PathParam("sourceUploadId") String id) {
        String region = region(headers);
        Gen3SourceUpload upload = uploads.get(id, region);
        ObjectNode answer = uploadNode(upload, region);
        answer.set("ZipUpload", zipNode(upload));
        return ok(answer);
    }

    @DELETE
    @Path("/source-uploads/{sourceUploadId}")
    public Response deleteSourceUpload(@Context HttpHeaders headers, @PathParam("sourceUploadId") String id) {
        uploads.delete(id, region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/branches/restore-window")
    public Response getRestoreWindow(@Context HttpHeaders headers, @QueryParam("branchArn") String branchArn) {
        ObjectNode node = object();
        restores.window(branchArn, region(headers)).ifPresent(window -> node
                .put("EarliestRestorableTime", window.earliest()).put("LatestRestorableTime", window.latest()));
        return ok(node);
    }

    @POST
    @Path("/branches/restore")
    public Response restoreBranch(@Context HttpHeaders headers, String body) {
        return ok(object().put("BranchArn", restores.restore(members(body), region(headers)).arn()));
    }

    @GET
    @Path("/branches/api-keys")
    public Response listApiKeys(@Context HttpHeaders headers, @QueryParam("branchArn") String branchArn,
                                @QueryParam("status") String status, @QueryParam("maxResults") String maxResults,
                                @QueryParam("nextToken") String nextToken) {
        return page("ApiKeys", apiKeys.list(branchArn, status, size(maxResults), nextToken, region(headers)),
                AmplifyGen3Controller::keyNode);
    }

    @GET
    @Path("/branches/api-keys/{apiKeyId}")
    public Response getApiKey(@Context HttpHeaders headers, @PathParam("apiKeyId") String id,
                              @QueryParam("branchArn") String branchArn) {
        Key key = apiKeys.get(branchArn, id, region(headers));
        return ok(keyNode(key).put("ApiKey", key.value()));
    }

    @POST
    @Path("/branches/api-keys/{apiKeyId}/revoke")
    public Response revokeApiKey(@Context HttpHeaders headers, @PathParam("apiKeyId") String id, String body) {
        Key key = apiKeys.revoke(members(body).path("BranchArn").stringValue(null), id, region(headers));
        return ok(object().put("ApiKeyId", key.id()).put("Status", key.status()));
    }

    @POST
    @Path(ENVIRONMENT + "/deployments")
    public Response createDeployment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                     @PathParam("environmentName") String name, String body) {
        Gen3Deployment deployment = deployments.create(appName, name, members(body), region(headers));
        return ok(object().put("DeploymentId", deployment.id()).put("DeploymentArn", deployment.arn())
                .put("Status", deployment.status()));
    }

    @GET
    @Path(ENVIRONMENT + "/deployments")
    public Response listDeploymentsForEnvironment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                                  @PathParam("environmentName") String name,
                                                  @QueryParam("maxResults") String maxResults,
                                                  @QueryParam("nextToken") String nextToken) {
        return page("Deployments", deployments.list(appName, name, size(maxResults), nextToken, region(headers)),
                this::deploymentNode);
    }

    @GET
    @Path("/apps/{appName}/deployments")
    public Response listDeploymentsForApp(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        return page("Deployments", deployments.list(appName, size(maxResults), nextToken, region(headers)),
                this::deploymentNode);
    }

    @GET
    @Path(ENVIRONMENT + "/deployments/{deploymentId}")
    public Response getDeployment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                  @PathParam("environmentName") String name, @PathParam("deploymentId") String id) {
        Gen3Deployment deployment = deployments.get(appName, name, id, region(headers));
        ObjectNode node = deploymentNode(deployment);
        ArrayNode variables = node.putArray("EnvironmentVariables");
        deployment.variables().entrySet().forEach(variable -> variables.add(variableNode(variable)));
        addSteps(node.putObject("Steps"), deployment);
        if (deployment.role() != null && deployment.role().sessionPolicy() != null) {
            node.put("SessionPolicy", deployment.role().sessionPolicy());
        }
        if (deployment.backend() != null) {
            addBackend(node, deployment);
        }
        ArrayNode serving = node.putArray("Aliases");
        aliases.list(appName, name, null, null, region(headers)).items().stream()
                .filter(alias -> alias.serves(id)).forEach(alias -> serving.add(aliasNode(alias)));
        return ok(node);
    }

    @DELETE
    @Path(ENVIRONMENT + "/deployments/{deploymentId}")
    public Response deleteDeployment(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                     @PathParam("environmentName") String name,
                                     @PathParam("deploymentId") String id) {
        deployments.delete(appName, name, id, region(headers));
        return ok(object());
    }

    @POST
    @Path("/apps/{appName}/fork-pr-authorizations")
    public Response acceptForkPullRequestDeployment(@Context HttpHeaders headers,
                                                    @PathParam("appName") String appName, String body) {
        boolean accepted = gitDeliveries.accept(appName, members(body), region(headers));
        return ok(object().put("Outcome", accepted ? "ACCEPTED" : "ALREADY_ACCEPTED"));
    }

    @GET
    @Path(ENVIRONMENT + "/aliases")
    public Response listAliases(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                @PathParam("environmentName") String name,
                                @QueryParam("maxResults") String maxResults,
                                @QueryParam("nextToken") String nextToken) {
        return page("Aliases", aliases.list(appName, name, size(maxResults), nextToken, region(headers)),
                this::aliasNode);
    }

    @GET
    @Path(ENVIRONMENT + "/aliases/{aliasName}")
    public Response getAlias(@Context HttpHeaders headers, @PathParam("appName") String appName,
                             @PathParam("environmentName") String name, @PathParam("aliasName") String aliasName) {
        Gen3Alias alias = aliases.get(appName, name, aliasName, region(headers));
        ObjectNode node = aliasNode(alias);
        node.putObject("GradualRolloutConfig").putObject("PresetConfig").put("Preset", alias.preset());
        if (alias.rollout() != null) {
            node.set("GradualRolloutState", rolloutNode(alias.rollout()));
        }
        return ok(node);
    }

    @PATCH
    @Path(ENVIRONMENT + "/aliases/{aliasName}")
    public Response updateAliasRouting(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                       @PathParam("environmentName") String name,
                                       @PathParam("aliasName") String aliasName, String body) {
        Gen3Alias alias = aliases.route(appName, name, aliasName, members(body), region(headers));
        ObjectNode node = object();
        if (alias.rollout() != null) {
            node.set("GradualRolloutState", rolloutNode(alias.rollout()));
        }
        return ok(node);
    }

    @DELETE
    @Path(ENVIRONMENT + "/aliases/{aliasName}")
    public Response deleteAlias(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                @PathParam("environmentName") String name, @PathParam("aliasName") String aliasName) {
        aliases.delete(appName, name, aliasName, region(headers));
        return ok(object());
    }

    @POST
    @Path(ENVIRONMENT + "/aliases/{aliasName}/rollout/cancel")
    public Response cancelGradualRollout(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                         @PathParam("environmentName") String name,
                                         @PathParam("aliasName") String aliasName) {
        aliases.cancelRollout(appName, name, aliasName, region(headers));
        return ok(object());
    }

    @POST
    @Path("/apps/{appName}/domains")
    public Response createDomainAssociation(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                            String body) {
        Gen3Domain domain = domains.create(appName, members(body), region(headers));
        ObjectNode answer = object().put("DomainAssociationArn", domain.arn()).put("DomainStatus", domain.status());
        answer.set("DnsRecords", recordsNode(domain));
        return Response.status(201).entity(answer).build();
    }

    @GET
    @Path("/apps/{appName}/domains")
    public Response listDomainAssociationsForApp(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                                 @QueryParam("maxResults") String maxResults,
                                                 @QueryParam("nextToken") String nextToken) {
        return page("DomainAssociations", domains.list(appName, size(maxResults), nextToken, region(headers)),
                this::domainSummaryNode);
    }

    @GET
    @Path("/domains")
    public Response listDomainAssociationsForAccount(@Context HttpHeaders headers,
                                                     @QueryParam("maxResults") String maxResults,
                                                     @QueryParam("nextToken") String nextToken) {
        return page("DomainAssociations", domains.list(size(maxResults), nextToken, region(headers)),
                this::domainSummaryNode);
    }

    @GET
    @Path("/apps/{appName}/domains/{domainName}")
    public Response getDomainAssociation(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                         @PathParam("domainName") String name) {
        return ok(domainNode(domains.get(appName, name, region(headers))));
    }

    @PATCH
    @Path("/apps/{appName}/domains/{domainName}")
    public Response updateDomainAssociation(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                            @PathParam("domainName") String name, String body) {
        domains.update(appName, name, members(body), region(headers));
        return Response.accepted(object().put("DomainStatus", "UPDATING")).build();
    }

    @DELETE
    @Path("/apps/{appName}/domains/{domainName}")
    public Response deleteDomainAssociation(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                            @PathParam("domainName") String name) {
        domains.delete(appName, name, region(headers));
        return Response.accepted(object().put("DomainStatus", "DELETING")).build();
    }

    @GET
    @Path("/apps/{appName}/domains/{domainName}/domain-connect")
    public Response getDomainConnectUrl(@Context HttpHeaders headers, @PathParam("appName") String appName,
                                        @PathParam("domainName") String name,
                                        @QueryParam("callbackUrl") String callbackUrl) {
        domains.checkDomainConnect(appName, name, callbackUrl, region(headers));
        return ok(object().put("Status", "UNSUPPORTED"));
    }

    @POST
    @Path("/runtime/reset-cache")
    public Response resetCache(@Context HttpHeaders headers, String body) {
        deployments.checkCacheRequest("ResetCache", members(body), region(headers));
        return Response.accepted(object()).build();
    }

    @POST
    @Path("/runtime/start-cache-revalidation")
    public Response startCacheRevalidation(@Context HttpHeaders headers, String body) {
        deployments.checkCacheRequest("StartCacheRevalidation", members(body), region(headers));
        return Response.accepted(object()).build();
    }

    @POST
    @Path("/network-connectors")
    public Response createNetworkConnector(@Context HttpHeaders headers, String body) {
        connectors.create(members(body), region(headers));
        return ok(object().put("Status", "CREATING"));
    }

    @GET
    @Path("/network-connectors")
    public Response listNetworkConnectors(@Context HttpHeaders headers, @QueryParam("status") String status,
                                          @QueryParam("maxResults") String maxResults,
                                          @QueryParam("nextToken") String nextToken) {
        return page("NetworkConnectors", connectors.list(status, size(maxResults), nextToken, region(headers)),
                this::connectorSummaryNode);
    }

    @GET
    @Path("/network-connectors/{name}")
    public Response getNetworkConnector(@Context HttpHeaders headers, @PathParam("name") String name) {
        return ok(connectorNode(connectors.get(name, region(headers))));
    }

    @PATCH
    @Path("/network-connectors/{name}")
    public Response updateNetworkConnector(@Context HttpHeaders headers, @PathParam("name") String name, String body) {
        connectors.update(name, members(body), region(headers));
        return ok(object().put("Status", "UPDATING"));
    }

    @DELETE
    @Path("/network-connectors/{name}")
    public Response deleteNetworkConnector(@Context HttpHeaders headers, @PathParam("name") String name) {
        connectors.delete(name, region(headers));
        return ok(object().put("Status", "DELETING"));
    }

    @GET
    @Path("/network-connectors/{name}/environments")
    public Response getEnvironmentsForNetworkConnector(@Context HttpHeaders headers, @PathParam("name") String name,
                                                       @QueryParam("maxResults") String maxResults,
                                                       @QueryParam("nextToken") String nextToken) {
        return page("ConnectorReferences", connectors.environments(name, size(maxResults), nextToken, region(headers)),
                this::referenceNode);
    }

    @GET
    @Path("/integration-types")
    public Response listIntegrationTypes(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                                         @QueryParam("nextToken") String nextToken) {
        return page("IntegrationTypes", integrations.types(size(maxResults), nextToken), this::typeNode);
    }

    @POST
    @Path("/integration-configurations")
    public Response createIntegrationConfiguration(@Context HttpHeaders headers, String body) {
        return ok(object().put("IntegrationArn", integrations.create(members(body), region(headers)).arn()));
    }

    @GET
    @Path("/integration-configurations")
    public Response listIntegrationConfigurations(@Context HttpHeaders headers,
                                                  @QueryParam("maxResults") String maxResults,
                                                  @QueryParam("nextToken") String nextToken) {
        return page("IntegrationConfigurations", integrations.list(size(maxResults), nextToken, region(headers)),
                this::integrationNode);
    }

    @GET
    @Path("/integration-configurations/{name}")
    public Response getIntegrationConfiguration(@Context HttpHeaders headers, @PathParam("name") String name) {
        return ok(integrationNode(integrations.get(name, region(headers))));
    }

    @PATCH
    @Path("/integration-configurations/{name}")
    public Response updateIntegrationConfiguration(@Context HttpHeaders headers, @PathParam("name") String name,
                                                   String body) {
        integrations.update(name, members(body), region(headers));
        return ok(object());
    }

    @DELETE
    @Path("/integration-configurations/{name}")
    public Response deleteIntegrationConfiguration(@Context HttpHeaders headers, @PathParam("name") String name) {
        integrations.delete(name, region(headers));
        return ok(object());
    }

    @POST
    @Path("/integration-connections")
    public Response createIntegrationConnection(@Context HttpHeaders headers, String body) {
        Gen3IntegrationConnection connection = integrations.connect(members(body), region(headers));
        return ok(object().put("ConnectionId", connection.id())
                .put("IntegrationName", connection.integrationName()));
    }

    @GET
    @Path("/integration-connections")
    public Response listIntegrationConnections(@Context HttpHeaders headers,
                                               @QueryParam("integrationArn") String integrationArn,
                                               @QueryParam("environmentArn") String environmentArn,
                                               @QueryParam("maxResults") String maxResults,
                                               @QueryParam("nextToken") String nextToken) {
        return page("IntegrationConnections", integrations.listConnections(integrationArn, environmentArn,
                size(maxResults), nextToken, region(headers)), this::connectionNode);
    }

    @GET
    @Path("/integration-connections/{id}")
    public Response getIntegrationConnection(@Context HttpHeaders headers, @PathParam("id") String id) {
        return ok(connectionNode(integrations.getConnection(id, region(headers))));
    }

    @DELETE
    @Path("/integration-connections/{id}")
    public Response deleteIntegrationConnection(@Context HttpHeaders headers, @PathParam("id") String id) {
        integrations.disconnect(id, region(headers));
        return ok(object());
    }

    @POST
    @Path("/git-connections/authorization/start")
    public Response startAuthorizationFlow(@Context HttpHeaders headers, String body) {
        return ok(object().put("GitProviderAuthorizationUrl",
                gitConnections.startAuthorization(members(body), region(headers))));
    }

    @GET
    @Path("/git-connections/connections")
    public Response listGitConnections(@Context HttpHeaders headers, @QueryParam("maxResults") String maxResults,
                                       @QueryParam("nextToken") String nextToken) {
        return page("GitConnections", gitConnections.list(size(maxResults), nextToken, region(headers)),
                connection -> object().put("Provider", connection.provider()).put("Owner", connection.owner()));
    }

    @DELETE
    @Path("/git-connections/connections")
    public Response deleteGitConnection(@Context HttpHeaders headers, @Context UriInfo uri) {
        gitConnections.delete(gitMembers(uri), region(headers));
        return Response.noContent().build();
    }

    @GET
    @Path("/git-connections/repositories")
    public Response listRepositories(@Context HttpHeaders headers, @Context UriInfo uri,
                                     @QueryParam("maxResults") String maxResults,
                                     @QueryParam("nextToken") String nextToken) {
        ObjectNode request = gitMembers(uri);
        return page("Repositories", gitConnections.repositories(request, size(maxResults), nextToken,
                region(headers)), repository -> {
            ObjectNode node = object().put("Provider", request.get("Provider").stringValue())
                    .put("Owner", request.get("Owner").stringValue()).put("Name", repository.name())
                    .put("DefaultBranch", repository.defaultBranch()).put("RepositoryPath", repository.path());
            if (repository.updatedAt() != null) {
                node.put("UpdatedAt", EpochSeconds.fromInstant(repository.updatedAt()));
            }
            return repository.cloneUrl() == null ? node : node.put("CloneUrl", repository.cloneUrl());
        });
    }

    @GET
    @Path("/git-connections/git-branches")
    public Response listGitBranches(@Context HttpHeaders headers, @Context UriInfo uri,
                                    @QueryParam("maxResults") String maxResults,
                                    @QueryParam("nextToken") String nextToken) {
        return page("Branches", gitConnections.branches(gitMembers(uri), size(maxResults), nextToken,
                region(headers)), branch -> object().put("Name", branch));
    }

    @GET
    @Path("/git-connections/file")
    public Response getFile(@Context HttpHeaders headers, @Context UriInfo uri) {
        ObjectNode request = gitMembers(uri);
        File file = gitConnections.file(request, region(headers));
        return ok(object().put("FilePath", request.get("FilePath").stringValue()).put("Content", file.content())
                .put("Sha", file.sha()).put("Size", file.size()));
    }

    @GET
    @Path("/git-connections/folder")
    public Response getFolder(@Context HttpHeaders headers, @Context UriInfo uri) {
        ObjectNode request = gitMembers(uri);
        Folder folder = gitConnections.folder(request, region(headers));
        ObjectNode answer = object().put("FolderPath", request.get("FolderPath").stringValue());
        references(answer.putArray("SubFolders"), folder.folders());
        references(answer.putArray("Files"), folder.files());
        return ok(answer);
    }

    private static void references(ArrayNode list, List<String> paths) {
        paths.forEach(path -> list.addObject().put("AbsolutePath", path)
                .put("RelativePath", path.substring(path.lastIndexOf('/') + 1)));
    }

    /** The members the requests to a Git provider have in their query. */
    private ObjectNode gitMembers(UriInfo uri) {
        ObjectNode members = object();
        for (String member : List.of("Provider", "Owner", "RepositoryName", "RepositoryPath", "FilePath",
                "FolderPath", "Branch")) {
            String value = uri.getQueryParameters().getFirst(Character.toLowerCase(member.charAt(0))
                    + member.substring(1));
            if (value != null) {
                members.put(member, value);
            }
        }
        return members;
    }

    private ObjectNode domainSummaryNode(Gen3Domain domain) {
        ObjectNode node = object().put("DomainAssociationArn", domain.arn()).put("DomainName", domain.domainName())
                .put("DomainStatus", domain.status());
        ObjectNode routing = node.putObject("Routing");
        if (domain.routing().aliasArn() != null) {
            routing.putObject("alias").put("AliasArn", domain.routing().aliasArn());
        } else {
            routing.putObject("redirect").put("TargetUrl", domain.routing().targetUrl())
                    .put("StatusCode", "HTTP_" + domain.routing().redirectStatus());
        }
        return node;
    }

    private ObjectNode domainNode(Gen3Domain domain) {
        ObjectNode node = domainSummaryNode(domain).put("AppName", domain.appName())
                .put("DnsManagementType", domain.management());
        Failure failure = domain.failure();
        if (failure != null) {
            if (failure.code() != null) {
                node.put("StatusReasonCode", failure.code());
            }
            node.put("StatusMessage", failure.message());
        }
        node.put("OwnershipVerificationStatus", ownership(domain));
        node.put("CertificateStatus", domain.issued() ? "ISSUED" : failure == null ? "PENDING_VERIFICATION" : "FAILED");
        node.set("DnsRecords", recordsNode(domain));
        return node.put("CreatedAt", domain.createdAt()).put("UpdatedAt", domain.updatedAt());
    }

    /** The owner is looked at once the certificate is there, and the routing after that. */
    private static String ownership(Gen3Domain domain) {
        if (domain.challenge() == null) {
            return "VERIFIED";
        }
        if (domain.failure() != null && Gen3DomainStore.OWNERSHIP_TIMEOUT.equals(domain.failure().code())) {
            return "FAILED";
        }
        return domain.issued() && !Gen3Domain.PENDING_OWNERSHIP_VALIDATION.equals(domain.status())
                ? "VERIFIED" : "PENDING_VERIFICATION";
    }

    private ArrayNode recordsNode(Gen3Domain domain) {
        ArrayNode records = objectMapper.createArrayNode();
        String name = DomainDns.absolute(domain.domainName());
        if (Gen3Domain.NS_DELEGATION.equals(domain.management())) {
            domain.zone().nameServers().forEach(server ->
                    addRecord(records, "NS", name, DomainDns.absolute(server), "NAMESERVER_DELEGATION"));
        }
        if (domain.validation() != null) {
            addRecord(records, "CNAME", domain.validation().name(), domain.validation().target(),
                    "CERTIFICATE_VALIDATION");
        }
        Gen3DomainStore.challengeRecord(domain).ifPresent(record ->
                addRecord(records, record.getType(), record.getName(), domain.challenge(), "OWNERSHIP_VERIFICATION"));
        addRecord(records, Gen3DomainStore.routingRecord(domain).getType(), name, DomainDns.absolute(domain.target()),
                "DNS_VALIDATION");
        return records;
    }

    private static void addRecord(ArrayNode records, String type, String name, String value, String purpose) {
        records.addObject().put("Type", type).put("Name", name).put("Value", value).put("Purpose", purpose);
    }

    private ObjectNode aliasNode(Gen3Alias alias) {
        ObjectNode node = object().put("AliasName", alias.name()).put("AliasArn", alias.arn())
                .put("Type", alias.preview() == null ? "ENVIRONMENT" : alias.preview().type())
                .put("Url", "https://" + alias.host());
        node.set("RoutingConfig", routingNode(alias.deploymentId()));
        return node.put("CreatedAt", alias.createdAt()).put("UpdatedAt", alias.updatedAt());
    }

    private ArrayNode routingNode(String deploymentId) {
        ArrayNode routing = objectMapper.createArrayNode();
        routing.addObject().put("DeploymentId", deploymentId).put("Weight", 100);
        return routing;
    }

    private ObjectNode rolloutNode(Rollout rollout) {
        ObjectNode node = object().put("Status", rollout.status());
        node.set("SourceRoutingConfig", routingNode(rollout.sourceId()));
        node.set("TargetRoutingConfig", routingNode(rollout.targetId()));
        ArrayNode schedule = node.putArray("Schedule");
        rollout.stages().forEach(stage -> schedule.addObject().put("Weight", stage.weight())
                .put("EffectiveAt", stage.effectiveAt()));
        node.put("CurrentStageIndex", rollout.stageAt(aliases.now())).put("StartedAt", rollout.startedAt());
        if (rollout.endedAt() != null) {
            node.put("EndedAt", rollout.endedAt());
        }
        return node;
    }

    private ObjectNode deploymentNode(Gen3Deployment deployment) {
        ObjectNode node = object().put("AppName", deployment.appName()).put("DeploymentId", deployment.id())
                .put("DeploymentArn", deployment.arn()).put("EnvironmentName", deployment.environmentName());
        ObjectNode source = node.putObject("SourceConfig");
        if (deployment.git() == null) {
            source.putObject("ManualUploadSource").put("SourceUploadId", deployment.sourceUploadId())
                    .put("SourceType", deployment.sourceType());
        } else {
            GitSource git = deployment.git();
            ObjectNode repository = source.putObject("GitSource").put("GitRef", git.ref())
                    .put("RepositoryUrl", git.repositoryUrl());
            if (git.commitId() != null) {
                repository.put("CommitId", git.commitId()).put("CommitMessage", git.commitMessage())
                        .put("Author", git.author());
            }
        }
        if (deployment.description() != null) {
            node.put("Description", deployment.description());
        }
        node.put("Status", deployment.status());
        if (Gen3Deployment.SUCCEEDED.equals(deployment.status())) {
            node.put("DomainName", Gen3Aliases.hostOf(deployment.id() + "--" + deployment.appName()));
        }
        node.put("CreatedAt", deployment.createdAt());
        times(node, deployment);
        if (deployment.expiredAt() != null) {
            node.put("ExpiredAt", deployment.expiredAt());
        }
        if (deployment.reasonCode() != null) {
            node.put("StatusReason", deployment.reason()).put("StatusReasonCode", deployment.reasonCode());
        }
        return node;
    }

    private static void addBackend(ObjectNode node, Gen3Deployment deployment) {
        Backend backend = deployment.backend();
        ObjectNode settings = node.putObject("Backend").put("MigrationsDirectory", backend.migrationsDirectory());
        if (backend.auth() != null) {
            settings.set("Auth", backend.auth());
        }
        if (backend.database() != null) {
            settings.set("Database", backend.database());
        }
        if (backend.branchName() != null) {
            node.putObject("Branch").put("BranchName", backend.branchName())
                    .put("BranchArn", Gen3Branches.arn(deployment, backend.branchName()));
            if (backend.keyId() != null) {
                node.withObjectProperty("Branch").putObject("Backend").put("PublishableKeyId", backend.keyId());
            }
        }
    }

    private static ObjectNode keyNode(Key key) {
        return AmplifyGen3Service.object().put("ApiKeyId", key.id()).put("Status", key.status())
                .put("CreatedAt", key.createdAt()).put("UpdatedAt", key.updatedAt());
    }

    private static ObjectNode branchNode(Gen3Branch branch) {
        ObjectNode node = AmplifyGen3Service.object().put("BranchName", branch.name()).put("BranchArn", branch.arn())
                .put("CreatedAt", branch.createdAt());
        if (branch.gitBranch() != null) {
            node.put("GitBranchName", branch.gitBranch());
        }
        return node;
    }

    /** The build of a source comes before the deploy step, which starts when the build is done. */
    static void addSteps(ObjectNode steps, Gen3Deployment deployment) {
        String status = switch (deployment.status()) {
            case Gen3Deployment.QUEUED, Gen3Deployment.CANCELLED -> "NOT_STARTED";
            case Gen3Deployment.EXPIRED -> Gen3Deployment.SUCCEEDED;
            default -> deployment.status();
        };
        Double from = deployment.startedAt();
        // One that an earlier version of Floci made succeeded without the step.
        boolean unrecorded = deployment.backend() != null && deployment.backend().migration() == null
                && Gen3Deployment.SUCCEEDED.equals(status);
        if (deployment.backend() != null && !unrecorded) {
            // The database is changed before the build, which waits for it and does not start when that fails.
            Migration migration = deployment.backend().migration();
            addMigration(steps.putObject("Migration"), migration);
            if (migration == null ? !Gen3Deployment.FAILED.equals(status) : !succeeded(migration)) {
                if (deployment.fromSource()) {
                    steps.putObject("Build").put("Status", "NOT_STARTED");
                }
                steps.putObject("Deploy").put("Status", "NOT_STARTED");
                return;
            }
            from = migration == null ? from : migration.endedAt();
        }
        if (!deployment.fromSource()) {
            times(steps.putObject("Deploy").put("Status", status), deployment, from);
        } else if (deployment.builtAt() == null) {
            times(steps.putObject("Build").put("Status", status), deployment, from);
            steps.putObject("Deploy").put("Status", "NOT_STARTED");
        } else {
            steps.putObject("Build").put("Status", Gen3Deployment.SUCCEEDED).put("StartedAt", from)
                    .put("EndedAt", deployment.builtAt());
            ObjectNode deploy = steps.putObject("Deploy").put("Status", status).put("StartedAt", deployment.builtAt());
            if (deployment.endedAt() != null) {
                deploy.put("EndedAt", deployment.endedAt());
            }
        }
    }

    private static boolean succeeded(Migration migration) {
        return Gen3Deployment.SUCCEEDED.equals(migration.status());
    }

    private static void addMigration(ObjectNode node, Migration migration) {
        if (migration == null) {
            node.put("Status", "NOT_STARTED");
            return;
        }
        node.put("Status", migration.status()).put("StartedAt", migration.startedAt());
        if (migration.endedAt() != null) {
            node.put("EndedAt", migration.endedAt());
            migration.applied().forEach(node.putArray("AppliedMigrationNames")::add);
            migration.skipped().forEach(node.putArray("SkippedMigrationNames")::add);
        }
    }

    private static void times(ObjectNode node, Gen3Deployment deployment) {
        times(node, deployment, deployment.startedAt());
    }

    /** A deployment cancelled before it started has an end and no start, which its step then has neither of. */
    private static void times(ObjectNode node, Gen3Deployment deployment, Double from) {
        if (from != null) {
            node.put("StartedAt", from);
        }
        if (deployment.endedAt() != null && (deployment.startedAt() != null || node.has("CreatedAt"))) {
            node.put("EndedAt", deployment.endedAt());
        }
    }

    private ObjectNode uploadNode(Gen3SourceUpload upload, String region) {
        return object().put("SourceUploadId", upload.id()).put("CreatedAt", upload.createdAt())
                .put("UploadExpiresAt", upload.expiresAt()).put("SizeInBytes", uploads.size(upload, region));
    }

    private ObjectNode zipNode(Gen3SourceUpload upload) {
        return object().put("Digest", upload.digest()).put("UploadUrl", upload.url())
                .put("UrlExpiresAt", upload.expiresAt());
    }

    private ObjectNode appNode(Gen3App app) {
        ObjectNode node = object().put("AppName", app.name()).put("AppArn", app.arn());
        node.setAll(app.settings().deepCopy());
        if (node.has("Backend")) {
            // It has nothing of its own to create: each branch has its database.
            node.withObject("Backend").put("Status", "READY");
        }
        return node.put("CreatedAt", app.createdAt()).put("UpdatedAt", app.updatedAt());
    }

    private ObjectNode environmentNode(String appName, Gen3Environment environment) {
        ObjectNode node = object().put("AppName", appName).put("EnvironmentName", environment.name())
                .put("EnvironmentArn", environment.arn()).put("Type", environment.type());
        node.setAll(environment.settings());
        return node.put("CreatedAt", environment.createdAt()).put("UpdatedAt", environment.updatedAt());
    }

    private ObjectNode summaryNode(String appName, Gen3Environment environment) {
        ObjectNode node = environmentNode(appName, environment);
        node.remove(List.of("EnvironmentRoleArn", "EnvironmentRolePermissionMode", "GradualRolloutConfig",
                "NetworkConfig", "Web", "Backend"));
        node.putObject("Web").set("AccessLogConfig", environment.settings().path("Web").path("AccessLogConfig"));
        JsonNode databaseLogs = environment.settings().path("Backend").path("DatabaseLogConfig");
        if (databaseLogs.isObject()) {
            node.putObject("Backend").set("DatabaseLogConfig", databaseLogs);
        }
        return node;
    }

    private ObjectNode providerNode(Gen3IdentityProvider provider) {
        ObjectNode node = object().put("AppName", provider.appName()).put("IdentityProviderName", provider.name());
        ObjectNode config = node.putObject("IdentityProviderConfig");
        if (provider.oidc() == null) {
            ObjectNode team = config.putObject("IamIdentityCenter").put("InstanceArn",
                    provider.team().instanceArn());
            if (provider.team().groupId() != null) {
                team.put("GroupId", provider.team().groupId());
            }
        } else {
            Oidc oidc = provider.oidc();
            ObjectNode settings = config.putObject("Oidc").put("IssuerUrl", oidc.issuerUrl())
                    .put("ClientId", oidc.clientId()).put("TokenType", oidc.tokenType())
                    .put("AuthorizationEndpoint", oidc.authorizationEndpoint())
                    .put("TokenEndpoint", oidc.tokenEndpoint()).put("GrantType", oidc.grantType())
                    .put("RefreshTokenStrategy", oidc.refreshTokenStrategy());
            settings.set("TokenValidations", objectMapper.valueToTree(oidc.tokenValidations()));
            settings.set("AuthorizeRequestParams", objectMapper.valueToTree(oidc.authorizeRequestParams()));
            settings.set("TokenRequestParams", objectMapper.valueToTree(oidc.tokenRequestParams()));
        }
        return node.put("Status", Gen3IdentityProvider.ACTIVE).put("CreatedAt", provider.createdAt())
                .put("UpdatedAt", provider.updatedAt());
    }

    private ObjectNode controlNode(Gen3AccessControl control) {
        ObjectNode node = object().put("EnvironmentName", control.environmentName())
                .put("ProviderType", access.providerOf(control).type()).put("Scope", control.scope());
        ObjectNode rule = node.putObject("Rule");
        if (control.conditions() == null) {
            rule.putObject("AnyAuthenticatedUser");
        } else {
            ArrayNode claims = rule.putArray("UserClaims");
            for (Condition condition : control.conditions()) {
                claims.addObject().put("Key", condition.key()).put("Operator", condition.operator())
                        .put("Value", condition.value());
            }
        }
        return node.put("Status", Gen3AccessControl.ENABLED).put("EnabledAt", control.enabledAt());
    }

    private ObjectNode connectorSummaryNode(Gen3NetworkConnector connector) {
        ObjectNode node = object().put("NetworkConnectorName", connector.name())
                .put("NetworkConnectorArn", connector.arn()).put("Status", connector.status());
        return connector.failure() == null ? node : node.put("StatusReason", connector.failure());
    }

    private ObjectNode connectorNode(Gen3NetworkConnector connector) {
        ObjectNode node = connectorSummaryNode(connector);
        node.set("SubnetIds", objectMapper.valueToTree(connector.subnetIds()));
        node.set("SecurityGroupIds", objectMapper.valueToTree(connector.securityGroupIds()));
        return changedAt(node.put("NetworkConnectorRoleArn", connector.roleArn())
                .put("CreatedAt", connector.createdAt()), connector.updatedAt());
    }

    private ObjectNode referenceNode(Gen3NetworkConnectors.Reference reference) {
        ObjectNode node = object().put("EnvironmentName", reference.environment().name())
                .put("EnvironmentArn", reference.environment().arn()).put("AppName", reference.app().name())
                .put("AppArn", reference.app().arn());
        return node.set("ConnectionTypes", objectMapper.valueToTree(reference.connectionTypes()));
    }

    private ObjectNode typeNode(Gen3Integrations.Type type) {
        ObjectNode node = object().put("Id", type.id()).put("Name", type.title());
        ArrayNode variables = node.putArray("EnvironmentVariables");
        type.variables().forEach(key -> variables.addObject().put("Key", key));
        return node;
    }

    private ObjectNode integrationNode(Gen3Integration integration) {
        ObjectNode node = object().put("IntegrationName", integration.name())
                .put("IntegrationArn", integration.arn()).put("IntegrationTypeId", integration.typeId());
        if (integration.resource() != null) {
            node.set("ResourceConfiguration", integration.resource());
        }
        ArrayNode variables = node.putArray("EnvironmentVariables");
        integration.variables().forEach((key, variable) -> {
            if (variable.value() == null) {
                return;
            }
            ObjectNode entry = variables.addObject().put("Key", key);
            if (variable.override() != null) {
                entry.put("KeyOverride", variable.override());
            }
            if (!"SENSITIVE".equals(variable.type())) {
                entry.put("Value", variable.value());
            }
            entry.put("Type", variable.type());
        });
        return changedAt(node.put("CreatedAt", integration.createdAt()), integration.updatedAt());
    }

    private ObjectNode connectionNode(Gen3IntegrationConnection connection) {
        return object().put("ConnectionId", connection.id()).put("IntegrationName", connection.integrationName())
                .put("IntegrationArn", connection.integrationArn())
                .put("EnvironmentArn", connection.environmentArn()).put("CreatedAt", connection.createdAt());
    }

    private static ObjectNode changedAt(ObjectNode node, Double updatedAt) {
        return updatedAt == null ? node : node.put("UpdatedAt", updatedAt);
    }

    private ObjectNode variableNode(Map.Entry<String, Variable> entry) {
        Variable variable = entry.getValue();
        ObjectNode node = object().put("Key", entry.getKey());
        if (!"SENSITIVE".equals(variable.type())) {
            node.put("Value", variable.value());
        }
        node.put("Type", variable.type());
        if (variable.comment() != null) {
            node.put("Comment", variable.comment());
        }
        return node.put("Scope", variable.scope());
    }

    private ObjectNode violationNode(Gen3PlanViolations.Violation violation) {
        ObjectNode node = object().put("Code", violation.code()).put("Message", violation.message());
        limits(node, "RegionLimits", violation.regions());
        limits(node, "AppLimits", violation.apps());
        if (!violation.resources().isEmpty()) {
            ArrayNode resources = node.putArray("Resources");
            violation.resources().forEach(arn -> resources.addObject().put("Arn", arn));
        }
        return node;
    }

    private static void limits(ObjectNode node, String member, List<Gen3PlanViolations.Limit> limits) {
        if (limits.isEmpty()) {
            return;
        }
        ArrayNode list = node.putArray(member);
        for (Gen3PlanViolations.Limit limit : limits) {
            ObjectNode entry = list.addObject();
            if (limit.arn() != null) {
                entry.put("Arn", limit.arn());
            }
            entry.put("Region", limit.region()).put("Current", limit.current()).put("TargetLimit", limit.target());
        }
    }

    private <T> Response page(String member, PaginatedResult<T> page, Function<T, ObjectNode> toNode) {
        ObjectNode answer = object();
        ArrayNode list = answer.putArray(member);
        page.items().forEach(item -> list.add(toNode.apply(item)));
        if (page.nextToken() != null) {
            answer.put("NextToken", page.nextToken());
        }
        return ok(answer);
    }

    private static Response ok(ObjectNode answer) {
        return Response.ok(answer).build();
    }

    private ObjectNode object() {
        return objectMapper.createObjectNode();
    }

    private static Integer size(String maxResults) {
        return Pagination.parseMaxResults(maxResults, AmplifyGen3RequestShapes.INVALID);
    }

    private String region(HttpHeaders headers) {
        return regionResolver.resolveRegion(headers);
    }

    private ObjectNode members(String body) {
        try {
            JsonNode members = objectMapper.readTree(body == null || body.isBlank() ? "{}" : body);
            if (members instanceof ObjectNode object) {
                return object;
            }
        } catch (JacksonException e) {
            throw Gen3Settings.invalid("The request body is not valid JSON.");
        }
        throw Gen3Settings.invalid("The request body must be a JSON object.");
    }
}

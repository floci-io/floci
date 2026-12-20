package io.floci.aws.services.codeartifact;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonErrorResponseUtils;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StreamingResponses;
import io.floci.aws.services.codeartifact.CodeArtifactService.AuthorizationToken;
import io.floci.aws.services.codeartifact.CodeArtifactService.DomainView;
import io.floci.aws.services.codeartifact.CodeArtifactService.GetAssociatedPackageGroupResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.ListAllowedRepositoriesForGroupResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.ListAssociatedPackagesResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageGroupAllowedRepositoryEdit;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageGroupDescriptionView;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageGroupListResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageVersionAssetStreamResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.PackageVersionReadmeResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.PublishPackageVersionResult;
import io.floci.aws.services.codeartifact.CodeArtifactService.ResourcePolicy;
import io.floci.aws.services.codeartifact.CodeArtifactService.UpdatePackageGroupOriginConfigurationResult;
import io.floci.aws.services.codeartifact.model.CodeArtifactPackageVersion;
import io.floci.aws.services.codeartifact.model.CodeArtifactRepository;
import io.floci.aws.services.codeartifact.model.ExternalConnection;
import io.floci.aws.services.codeartifact.model.PackageAsset;
import io.floci.aws.services.iam.TokenCreator;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class CodeArtifactController {

    private final CodeArtifactService service;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final CodeArtifactPackageAuthorizer packageAuthorizer;

    @Inject
    public CodeArtifactController(CodeArtifactService service, RegionResolver regionResolver,
                                   ObjectMapper objectMapper, CodeArtifactPackageAuthorizer packageAuthorizer) {
        this.service = service;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.packageAuthorizer = packageAuthorizer;
    }

    // ---------------------------------------------------------------- domains

    @POST
    @Path("/v1/domain")
    public Response createDomain(@Context HttpHeaders headers, @QueryParam("domain") String domain, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        DomainView view = service.createDomain(region, domain, text(req, "encryptionKey"), readTagList(req.get("tags")));
        return ok(single("domain", domainDescription(view)));
    }

    @DELETE
    @Path("/v1/domain")
    public Response deleteDomain(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                  @QueryParam("domain-owner") String domainOwner) {
        String region = regionResolver.resolveRegion(headers);
        DomainView view = service.deleteDomain(region, domain, domainOwner);
        return ok(single("domain", domainDescription(view)));
    }

    @GET
    @Path("/v1/domain")
    public Response describeDomain(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                    @QueryParam("domain-owner") String domainOwner) {
        String region = regionResolver.resolveRegion(headers);
        DomainView view = service.describeDomain(region, domain, domainOwner);
        return ok(single("domain", domainDescription(view)));
    }

    @POST
    @Path("/v1/domains")
    public Response listDomains(@Context HttpHeaders headers, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        Integer maxResults = req.hasNonNull("maxResults") ? JsonNodes.asInt(req.get("maxResults"), 0) : null;
        PaginatedResult<DomainView> page = service.listDomains(region, maxResults, text(req, "nextToken"));
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("domains");
        page.items().forEach(view -> items.add(domainSummary(view)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return ok(response);
    }

    @POST
    @Path("/v1/authorization-token")
    @Consumes(MediaType.WILDCARD)
    public Response getAuthorizationToken(@Context HttpHeaders headers, @Context UriInfo uriInfo,
                                           @QueryParam("domain") String domain,
                                           @QueryParam("domain-owner") String domainOwner,
                                           @QueryParam("duration") String durationSeconds) {
        String region = regionResolver.resolveRegion(headers);
        // The token stands for the caller it is issued to, however the request was signed: a package manager's
        // requests carrying it are checked against that caller's policies.
        String authorization = IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters());
        CodeArtifactPackageAuthorizer.TokenSigner signer = packageAuthorizer.tokenSigner(authorization);
        TokenCreator creator = signer.creator();
        // The user guide: "Root users cannot call GetAuthorizationToken." A caller is known only under enforcement.
        if (creator != null && !creator.isUnchecked() && AwsArnShapes.isAccountRoot(creator.caller().callerArn())) {
            throw new AwsException("AccessDeniedException", "Root users cannot call GetAuthorizationToken.", 403);
        }
        AuthorizationToken token = service.getAuthorizationToken(region, domain, domainOwner,
                parseDuration(durationSeconds), creator, signer.roleSessionExpiration());
        ObjectNode response = objectMapper.createObjectNode();
        response.put("authorizationToken", token.token());
        response.put("expiration", token.expirationEpochSeconds());
        return ok(response);
    }

    private static Long parseDuration(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new AwsException("ValidationException", "duration must be an integer.", 400);
        }
    }

    @PUT
    @Path("/v1/domain/permissions/policy")
    public Response putDomainPermissionsPolicy(@Context HttpHeaders headers, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.putDomainPermissionsPolicy(region, text(req, "domain"),
                text(req, "domainOwner"), text(req, "policyDocument"), text(req, "policyRevision"));
        return ok(single("policy", resourcePolicy(policy)));
    }

    @GET
    @Path("/v1/domain/permissions/policy")
    public Response getDomainPermissionsPolicy(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                @QueryParam("domain-owner") String domainOwner) {
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.getDomainPermissionsPolicy(region, domain, domainOwner);
        return ok(single("policy", resourcePolicy(policy)));
    }

    @DELETE
    @Path("/v1/domain/permissions/policy")
    public Response deleteDomainPermissionsPolicy(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                   @QueryParam("domain-owner") String domainOwner,
                                                   @QueryParam("policy-revision") String policyRevision) {
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.deleteDomainPermissionsPolicy(region, domain, domainOwner, policyRevision);
        return ok(single("policy", resourcePolicy(policy)));
    }

    // ------------------------------------------------------------ repositories

    @POST
    @Path("/v1/repository")
    public Response createRepository(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                      @QueryParam("domain-owner") String domainOwner,
                                      @QueryParam("repository") String repository, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.createRepository(region, domain, domainOwner, repository,
                text(req, "description"), readUpstreams(req.get("upstreams")), readTagList(req.get("tags")));
        return ok(single("repository", repositoryDescription(r)));
    }

    @DELETE
    @Path("/v1/repository")
    public Response deleteRepository(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                      @QueryParam("domain-owner") String domainOwner,
                                      @QueryParam("repository") String repository) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.deleteRepository(region, domain, domainOwner, repository);
        return ok(single("repository", repositoryDescription(r)));
    }

    @GET
    @Path("/v1/repository")
    public Response describeRepository(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                        @QueryParam("domain-owner") String domainOwner,
                                        @QueryParam("repository") String repository) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.describeRepository(region, domain, domainOwner, repository);
        return ok(single("repository", repositoryDescription(r)));
    }

    @PUT
    @Path("/v1/repository")
    public Response updateRepository(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                      @QueryParam("domain-owner") String domainOwner,
                                      @QueryParam("repository") String repository, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.updateRepository(region, domain, domainOwner, repository,
                text(req, "description"), req.has("upstreams") ? readUpstreams(req.get("upstreams")) : null);
        return ok(single("repository", repositoryDescription(r)));
    }

    @POST
    @Path("/v1/repositories")
    public Response listRepositories(@Context HttpHeaders headers,
                                      @QueryParam("repository-prefix") String repositoryPrefix,
                                      @QueryParam("max-results") String maxResults,
                                      @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<CodeArtifactRepository> page = service.listRepositories(region, repositoryPrefix,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        return ok(repositorySummaryList(page));
    }

    @POST
    @Path("/v1/domain/repositories")
    public Response listRepositoriesInDomain(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                              @QueryParam("domain-owner") String domainOwner,
                                              @QueryParam("administrator-account") String administratorAccount,
                                              @QueryParam("repository-prefix") String repositoryPrefix,
                                              @QueryParam("max-results") String maxResults,
                                              @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<CodeArtifactRepository> page = service.listRepositoriesInDomain(region, domain, domainOwner,
                administratorAccount, repositoryPrefix, Pagination.parseMaxResults(maxResults, "ValidationException"),
                nextToken);
        return ok(repositorySummaryList(page));
    }

    @GET
    @Path("/v1/repository/endpoint")
    public Response getRepositoryEndpoint(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                           @QueryParam("domain-owner") String domainOwner,
                                           @QueryParam("repository") String repository,
                                           @QueryParam("format") String format,
                                           @QueryParam("endpointType") String endpointType) {
        String region = regionResolver.resolveRegion(headers);
        String endpoint = service.getRepositoryEndpoint(region, domain, domainOwner, repository, format,
                endpointType);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("repositoryEndpoint", endpoint);
        return ok(response);
    }

    @PUT
    @Path("/v1/repository/permissions/policy")
    public Response putRepositoryPermissionsPolicy(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                     @QueryParam("domain-owner") String domainOwner,
                                                     @QueryParam("repository") String repository, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.putRepositoryPermissionsPolicy(region, domain, domainOwner, repository,
                text(req, "policyDocument"), text(req, "policyRevision"));
        return ok(single("policy", resourcePolicy(policy)));
    }

    @GET
    @Path("/v1/repository/permissions/policy")
    public Response getRepositoryPermissionsPolicy(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                     @QueryParam("domain-owner") String domainOwner,
                                                     @QueryParam("repository") String repository) {
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.getRepositoryPermissionsPolicy(region, domain, domainOwner, repository);
        return ok(single("policy", resourcePolicy(policy)));
    }

    @DELETE
    @Path("/v1/repository/permissions/policies")
    public Response deleteRepositoryPermissionsPolicy(@Context HttpHeaders headers,
                                                        @QueryParam("domain") String domain,
                                                        @QueryParam("domain-owner") String domainOwner,
                                                        @QueryParam("repository") String repository,
                                                        @QueryParam("policy-revision") String policyRevision) {
        String region = regionResolver.resolveRegion(headers);
        ResourcePolicy policy = service.deleteRepositoryPermissionsPolicy(region, domain, domainOwner, repository,
                policyRevision);
        return ok(single("policy", resourcePolicy(policy)));
    }

    @POST
    @Path("/v1/repository/external-connection")
    public Response associateExternalConnection(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                  @QueryParam("domain-owner") String domainOwner,
                                                  @QueryParam("repository") String repository,
                                                  @QueryParam("external-connection") String externalConnection) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.associateExternalConnection(region, domain, domainOwner, repository,
                externalConnection);
        return ok(single("repository", repositoryDescription(r)));
    }

    @DELETE
    @Path("/v1/repository/external-connection")
    public Response disassociateExternalConnection(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                     @QueryParam("domain-owner") String domainOwner,
                                                     @QueryParam("repository") String repository,
                                                     @QueryParam("external-connection") String externalConnection) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactRepository r = service.disassociateExternalConnection(region, domain, domainOwner, repository,
                externalConnection);
        return ok(single("repository", repositoryDescription(r)));
    }

    // ------------------------------------------------------- package versions

    @POST
    @Path("/v1/package/version/publish")
    @Consumes(MediaType.WILDCARD)
    public Response publishPackageVersion(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                           @QueryParam("domain-owner") String domainOwner,
                                           @QueryParam("repository") String repository,
                                           @QueryParam("format") String format,
                                           @QueryParam("namespace") String namespace,
                                           @QueryParam("package") String packageName,
                                           @QueryParam("version") String version,
                                           @QueryParam("asset") String assetName,
                                           @QueryParam("unfinished") String unfinished,
                                           @HeaderParam("x-amz-content-sha256") String assetSha256,
                                           InputStream body) {
        String region = regionResolver.resolveRegion(headers);
        PublishPackageVersionResult result = service.publishPackageVersion(region, domain, domainOwner, repository,
                format, namespace, packageName, version, assetName, assetSha256, unfinished, body);
        return ok(publishPackageVersionResponse(result));
    }

    @GET
    @Path("/v1/package")
    public Response describePackage(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                    @QueryParam("domain-owner") String domainOwner,
                                    @QueryParam("repository") String repository,
                                    @QueryParam("format") String format,
                                    @QueryParam("namespace") String namespace,
                                    @QueryParam("package") String packageName) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageDescription described = service.describePackage(region, domain, domainOwner,
                repository, format, namespace, packageName);
        return ok(single("package", packageDescription(described)));
    }

    @DELETE
    @Path("/v1/package")
    public Response deletePackage(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                  @QueryParam("domain-owner") String domainOwner,
                                  @QueryParam("repository") String repository,
                                  @QueryParam("format") String format,
                                  @QueryParam("namespace") String namespace,
                                  @QueryParam("package") String packageName) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageDescription deleted = service.deletePackage(region, domain, domainOwner,
                repository, format, namespace, packageName);
        return ok(single("deletedPackage", deletedPackageDescription(deleted)));
    }

    @POST
    @Path("/v1/package")
    public Response putPackageOriginConfiguration(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                  @QueryParam("domain-owner") String domainOwner,
                                                  @QueryParam("repository") String repository,
                                                  @QueryParam("format") String format,
                                                  @QueryParam("namespace") String namespace,
                                                  @QueryParam("package") String packageName, String body) {
        JsonNode req = readTree(body);
        JsonNode restrictions = req.get("restrictions");
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageDescription described = service.putPackageOriginConfiguration(region, domain,
                domainOwner, repository, format, namespace, packageName, text(restrictions, "publish"),
                text(restrictions, "upstream"));
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode restrictionsNode = response.putObject("originConfiguration").putObject("restrictions");
        restrictionsNode.put("publish", described.publishRestriction());
        restrictionsNode.put("upstream", described.upstreamRestriction());
        return ok(response);
    }

    @GET
    @Path("/v1/package/version")
    public Response describePackageVersion(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                            @QueryParam("domain-owner") String domainOwner,
                                            @QueryParam("repository") String repository,
                                            @QueryParam("format") String format,
                                            @QueryParam("namespace") String namespace,
                                            @QueryParam("package") String packageName,
                                            @QueryParam("version") String version) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactPackageVersion pv = service.describePackageVersion(region, domain, domainOwner, repository,
                format, namespace, packageName, version);
        return ok(single("packageVersion", packageVersionDescription(pv)));
    }

    @GET
    @Path("/v1/package/version/asset")
    public Response getPackageVersionAsset(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                            @QueryParam("domain-owner") String domainOwner,
                                            @QueryParam("repository") String repository,
                                            @QueryParam("format") String format,
                                            @QueryParam("namespace") String namespace,
                                            @QueryParam("package") String packageName,
                                            @QueryParam("version") String version,
                                            @QueryParam("asset") String assetName,
                                            @QueryParam("revision") String revision) {
        String region = regionResolver.resolveRegion(headers);
        PackageVersionAssetStreamResult result = service.getPackageVersionAssetStreamed(region, domain, domainOwner,
                repository, format, namespace, packageName, version, assetName, revision);
        Response.ResponseBuilder builder = Response.ok().type(MediaType.APPLICATION_OCTET_STREAM)
                .header("X-AssetName", result.assetName())
                .header("X-PackageVersion", version)
                .header("X-PackageVersionRevision", result.packageVersionRevision());
        if (result.contentLength() >= 0) {
            builder.header("Content-Length", result.contentLength());
        }
        return StreamingResponses.streamingResponse(result.content(), stream -> builder.entity(stream).build());
    }

    @POST
    @Path("/v1/package/version/assets")
    @Consumes(MediaType.WILDCARD)
    public Response listPackageVersionAssets(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                              @QueryParam("domain-owner") String domainOwner,
                                              @QueryParam("repository") String repository,
                                              @QueryParam("format") String format,
                                              @QueryParam("namespace") String namespace,
                                              @QueryParam("package") String packageName,
                                              @QueryParam("version") String version,
                                              @QueryParam("max-results") String maxResults,
                                              @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageVersionAssetsListResult result = service.listPackageVersionAssets(region, domain,
                domainOwner, repository, format, namespace, packageName, version,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        ObjectNode response = objectMapper.createObjectNode();
        response.put("format", result.format());
        if (result.namespace() != null) {
            response.put("namespace", result.namespace());
        }
        response.put("package", result.packageName());
        response.put("version", result.version());
        response.put("versionRevision", result.versionRevision());
        ArrayNode assets = response.putArray("assets");
        result.assets().forEach(asset -> {
            ObjectNode node = assets.addObject();
            node.put("name", asset.name());
            node.put("size", asset.size());
            ObjectNode hashes = node.putObject("hashes");
            asset.hashes().forEach(hashes::put);
        });
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return ok(response);
    }

    @POST
    @Path("/v1/package/version/dependencies")
    @Consumes(MediaType.WILDCARD)
    public Response listPackageVersionDependencies(@Context HttpHeaders headers,
                                                     @QueryParam("domain") String domain,
                                                     @QueryParam("domain-owner") String domainOwner,
                                                     @QueryParam("repository") String repository,
                                                     @QueryParam("format") String format,
                                                     @QueryParam("namespace") String namespace,
                                                     @QueryParam("package") String packageName,
                                                     @QueryParam("version") String version,
                                                     @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageVersionDependenciesListResult result = service.listPackageVersionDependencies(
                region, domain, domainOwner, repository, format, namespace, packageName, version, nextToken);
        ObjectNode dependenciesResponse = objectMapper.createObjectNode();
        dependenciesResponse.put("format", result.format());
        if (result.namespace() != null) {
            dependenciesResponse.put("namespace", result.namespace());
        }
        dependenciesResponse.put("package", result.packageName());
        dependenciesResponse.put("version", result.version());
        dependenciesResponse.put("versionRevision", result.versionRevision());
        ArrayNode dependencies = dependenciesResponse.putArray("dependencies");
        result.dependencies().forEach(dependency -> {
            ObjectNode node = dependencies.addObject();
            if (dependency.namespace() != null) {
                node.put("namespace", dependency.namespace());
            }
            node.put("package", dependency.packageName());
            if (dependency.dependencyType() != null) {
                node.put("dependencyType", dependency.dependencyType());
            }
            if (dependency.versionRequirement() != null) {
                node.put("versionRequirement", dependency.versionRequirement());
            }
        });
        if (result.nextToken() != null) {
            dependenciesResponse.put("nextToken", result.nextToken());
        }
        return ok(dependenciesResponse);
    }

    @POST
    @Path("/v1/package/versions")
    @Consumes(MediaType.WILDCARD)
    public Response listPackageVersions(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                         @QueryParam("domain-owner") String domainOwner,
                                         @QueryParam("repository") String repository,
                                         @QueryParam("format") String format,
                                         @QueryParam("namespace") String namespace,
                                         @QueryParam("package") String packageName,
                                         @QueryParam("status") String status,
                                         @QueryParam("sortBy") String sortBy,
                                         @QueryParam("max-results") String maxResults,
                                         @QueryParam("next-token") String nextToken,
                                         @QueryParam("originType") String originType) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.ListPackageVersionsResult result = service.listPackageVersions(region, domain,
                domainOwner, repository, format, namespace, packageName, status, sortBy,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken, originType);
        ObjectNode response = objectMapper.createObjectNode();
        if (result.defaultDisplayVersion() != null) {
            response.put("defaultDisplayVersion", result.defaultDisplayVersion());
        }
        response.put("format", result.format());
        if (result.namespace() != null) {
            response.put("namespace", result.namespace());
        }
        response.put("package", result.packageName());
        ArrayNode versions = response.putArray("versions");
        result.versions().forEach(summary -> {
            ObjectNode node = versions.addObject();
            node.put("version", summary.version());
            node.put("revision", summary.revision());
            node.put("status", summary.status());
            ObjectNode origin = node.putObject("origin");
            origin.put("originType", summary.originType());
            ObjectNode domainEntryPoint = origin.putObject("domainEntryPoint");
            if (summary.externalConnectionName() != null) {
                domainEntryPoint.put("externalConnectionName", summary.externalConnectionName());
            } else if (summary.upstreamRepositoryName() != null) {
                domainEntryPoint.put("repositoryName", summary.upstreamRepositoryName());
            } else {
                domainEntryPoint.put("repositoryName", repository);
            }
        });
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return ok(response);
    }

    @POST
    @Path("/v1/packages")
    @Consumes(MediaType.WILDCARD)
    public Response listPackages(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                  @QueryParam("domain-owner") String domainOwner,
                                  @QueryParam("repository") String repository,
                                  @QueryParam("format") String format,
                                  @QueryParam("namespace") String namespace,
                                  @QueryParam("package-prefix") String packagePrefix,
                                  @QueryParam("max-results") String maxResults,
                                  @QueryParam("next-token") String nextToken,
                                  @QueryParam("publish") String publish,
                                  @QueryParam("upstream") String upstream) {
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.ListPackagesResult result = service.listPackages(region, domain, domainOwner,
                repository, format, namespace, packagePrefix,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken, publish, upstream);
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode packages = response.putArray("packages");
        result.packages().forEach(summary -> {
            ObjectNode node = packages.addObject();
            node.put("format", summary.format());
            if (summary.namespace() != null) {
                node.put("namespace", summary.namespace());
            }
            node.put("package", summary.packageName());
            ObjectNode origin = node.putObject("originConfiguration");
            ObjectNode restrictions = origin.putObject("restrictions");
            restrictions.put("publish", summary.publishRestriction());
            restrictions.put("upstream", summary.upstreamRestriction());
        });
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return ok(response);
    }

    @GET
    @Path("/v1/package/version/readme")
    public Response getPackageVersionReadme(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                             @QueryParam("domain-owner") String domainOwner,
                                             @QueryParam("repository") String repository,
                                             @QueryParam("format") String format,
                                             @QueryParam("namespace") String namespace,
                                             @QueryParam("package") String packageName,
                                             @QueryParam("version") String version) {
        String region = regionResolver.resolveRegion(headers);
        PackageVersionReadmeResult result = service.getPackageVersionReadme(region, domain, domainOwner, repository,
                format, namespace, packageName, version);
        return ok(packageVersionReadme(result));
    }

    @POST
    @Path("/v1/package/versions/copy")
    public Response copyPackageVersions(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                         @QueryParam("domain-owner") String domainOwner,
                                         @QueryParam("source-repository") String sourceRepository,
                                         @QueryParam("destination-repository") String destinationRepository,
                                         @QueryParam("format") String format,
                                         @QueryParam("namespace") String namespace,
                                         @QueryParam("package") String packageName, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.CopyPackageVersionsResult result = service.copyPackageVersions(region, domain,
                domainOwner, sourceRepository, destinationRepository, format, namespace, packageName,
                readStringArray(req.get("versions"), "versions"), readStringMap(req.get("versionRevisions")),
                readBoolean(req, "allowOverwrite"), readBoolean(req, "includeFromUpstream"));
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode successfulVersions = response.putObject("successfulVersions");
        result.successfulVersions().forEach((version, outcome) -> {
            ObjectNode node = successfulVersions.putObject(version);
            node.put("revision", outcome.revision());
            node.put("status", outcome.status());
        });
        ObjectNode failedVersions = response.putObject("failedVersions");
        result.failedVersions().forEach((version, failure) -> {
            ObjectNode node = failedVersions.putObject(version);
            node.put("errorCode", failure.errorCode());
            node.put("errorMessage", failure.errorMessage());
        });
        return ok(response);
    }

    @POST
    @Path("/v1/package/versions/update_status")
    public Response updatePackageVersionsStatus(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                                 @QueryParam("domain-owner") String domainOwner,
                                                 @QueryParam("repository") String repository,
                                                 @QueryParam("format") String format,
                                                 @QueryParam("namespace") String namespace,
                                                 @QueryParam("package") String packageName, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageVersionStatusChangeResult result = service.updatePackageVersionsStatus(region,
                domain, domainOwner, repository, format, namespace, packageName,
                readStringArray(req.get("versions"), "versions"), readStringMap(req.get("versionRevisions")),
                JsonNodes.asText(req.path("expectedStatus"), null), JsonNodes.asText(req.path("targetStatus"), null));
        return ok(packageVersionStatusChangeResponse(result));
    }

    @POST
    @Path("/v1/package/versions/dispose")
    public Response disposePackageVersions(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                            @QueryParam("domain-owner") String domainOwner,
                                            @QueryParam("repository") String repository,
                                            @QueryParam("format") String format,
                                            @QueryParam("namespace") String namespace,
                                            @QueryParam("package") String packageName, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageVersionStatusChangeResult result = service.disposePackageVersions(region, domain,
                domainOwner, repository, format, namespace, packageName,
                readStringArray(req.get("versions"), "versions"), readStringMap(req.get("versionRevisions")),
                JsonNodes.asText(req.path("expectedStatus"), null));
        return ok(packageVersionStatusChangeResponse(result));
    }

    /**
     * Unlike {@link #updatePackageVersionsStatus}/{@link #disposePackageVersions}, the real
     * {@code DeletePackageVersionsRequest} has no {@code versionRevisions} member at all
     * (confirmed against the wire model, see {@code CodeArtifactService#deletePackageVersions}'s
     * own javadoc), so nothing here reads one.
     */
    @POST
    @Path("/v1/package/versions/delete")
    public Response deletePackageVersions(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                           @QueryParam("domain-owner") String domainOwner,
                                           @QueryParam("repository") String repository,
                                           @QueryParam("format") String format,
                                           @QueryParam("namespace") String namespace,
                                           @QueryParam("package") String packageName, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        CodeArtifactService.PackageVersionStatusChangeResult result = service.deletePackageVersions(region, domain,
                domainOwner, repository, format, namespace, packageName,
                readStringArray(req.get("versions"), "versions"), JsonNodes.asText(req.path("expectedStatus"), null));
        return ok(packageVersionStatusChangeResponse(result));
    }

    private ObjectNode packageVersionStatusChangeResponse(CodeArtifactService.PackageVersionStatusChangeResult
            result) {
        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode successfulVersions = response.putObject("successfulVersions");
        result.successfulVersions().forEach((version, outcome) -> {
            ObjectNode node = successfulVersions.putObject(version);
            node.put("revision", outcome.revision());
            node.put("status", outcome.status());
        });
        ObjectNode failedVersions = response.putObject("failedVersions");
        result.failedVersions().forEach((version, failure) -> {
            ObjectNode node = failedVersions.putObject(version);
            node.put("errorCode", failure.errorCode());
            node.put("errorMessage", failure.errorMessage());
        });
        return response;
    }

    // -------------------------------------------------------------- package groups

    @POST
    @Path("/v1/package-group")
    public Response createPackageGroup(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                        @QueryParam("domain-owner") String domainOwner, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        PackageGroupDescriptionView view = service.createPackageGroup(region, domain, domainOwner,
                text(req, "packageGroup"), text(req, "contactInfo"), text(req, "description"),
                readTagList(req.get("tags")));
        return ok(single("packageGroup", packageGroupDescription(view)));
    }

    @DELETE
    @Path("/v1/package-group")
    public Response deletePackageGroup(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                        @QueryParam("domain-owner") String domainOwner,
                                        @QueryParam("package-group") String packageGroup) {
        String region = regionResolver.resolveRegion(headers);
        PackageGroupDescriptionView view = service.deletePackageGroup(region, domain, domainOwner, packageGroup);
        return ok(single("packageGroup", packageGroupDescription(view)));
    }

    @GET
    @Path("/v1/package-group")
    public Response describePackageGroup(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                          @QueryParam("domain-owner") String domainOwner,
                                          @QueryParam("package-group") String packageGroup) {
        String region = regionResolver.resolveRegion(headers);
        PackageGroupDescriptionView view = service.describePackageGroup(region, domain, domainOwner, packageGroup);
        return ok(single("packageGroup", packageGroupDescription(view)));
    }

    @PUT
    @Path("/v1/package-group")
    public Response updatePackageGroup(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                        @QueryParam("domain-owner") String domainOwner, String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        PackageGroupDescriptionView view = service.updatePackageGroup(region, domain, domainOwner,
                text(req, "packageGroup"), text(req, "contactInfo"), text(req, "description"));
        return ok(single("packageGroup", packageGroupDescription(view)));
    }

    @PUT
    @Path("/v1/package-group-origin-configuration")
    public Response updatePackageGroupOriginConfiguration(@Context HttpHeaders headers,
                                                           @QueryParam("domain") String domain,
                                                           @QueryParam("domain-owner") String domainOwner,
                                                           @QueryParam("package-group") String packageGroup,
                                                           String body) {
        JsonNode req = readTree(body);
        String region = regionResolver.resolveRegion(headers);
        UpdatePackageGroupOriginConfigurationResult result = service.updatePackageGroupOriginConfiguration(region,
                domain, domainOwner, packageGroup, readPackageGroupRestrictions(req.get("restrictions")),
                readAllowedRepositoryEdits(req.get("addAllowedRepositories"), "addAllowedRepositories"),
                readAllowedRepositoryEdits(req.get("removeAllowedRepositories"), "removeAllowedRepositories"));
        ObjectNode response = objectMapper.createObjectNode();
        response.set("packageGroup", packageGroupDescription(result.packageGroup()));
        response.set("allowedRepositoryUpdates", allowedRepositoryUpdates(result.allowedRepositoryUpdates()));
        return ok(response);
    }

    @POST
    @Path("/v1/package-groups")
    public Response listPackageGroups(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                       @QueryParam("domain-owner") String domainOwner,
                                       @QueryParam("prefix") String prefix,
                                       @QueryParam("max-results") String maxResults,
                                       @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PackageGroupListResult result = service.listPackageGroups(region, domain, domainOwner, prefix,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        return ok(packageGroupListResponse(result));
    }

    @POST
    @Path("/v1/package-groups/sub-groups")
    public Response listSubPackageGroups(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                          @QueryParam("domain-owner") String domainOwner,
                                          @QueryParam("package-group") String packageGroup,
                                          @QueryParam("max-results") String maxResults,
                                          @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        PackageGroupListResult result = service.listSubPackageGroups(region, domain, domainOwner, packageGroup,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        return ok(packageGroupListResponse(result));
    }

    @GET
    @Path("/v1/package-group-allowed-repositories")
    public Response listAllowedRepositoriesForGroup(@Context HttpHeaders headers,
                                                     @QueryParam("domain") String domain,
                                                     @QueryParam("domain-owner") String domainOwner,
                                                     @QueryParam("package-group") String packageGroup,
                                                     @QueryParam("originRestrictionType") String originRestrictionType,
                                                     @QueryParam("max-results") String maxResults,
                                                     @QueryParam("next-token") String nextToken) {
        String region = regionResolver.resolveRegion(headers);
        ListAllowedRepositoriesForGroupResult result = service.listAllowedRepositoriesForGroup(region, domain,
                domainOwner, packageGroup, originRestrictionType,
                Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken);
        return ok(listAllowedRepositoriesForGroupResponse(result));
    }

    @GET
    @Path("/v1/list-associated-packages")
    public Response listAssociatedPackages(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                            @QueryParam("domain-owner") String domainOwner,
                                            @QueryParam("package-group") String packageGroup,
                                            @QueryParam("max-results") String maxResults,
                                            @QueryParam("next-token") String nextToken,
                                            @QueryParam("preview") String preview) {
        String region = regionResolver.resolveRegion(headers);
        ListAssociatedPackagesResult result = service.listAssociatedPackages(region, domain, domainOwner,
                packageGroup, Pagination.parseMaxResults(maxResults, "ValidationException"), nextToken,
                Boolean.parseBoolean(preview));
        return ok(listAssociatedPackagesResponse(result));
    }

    @GET
    @Path("/v1/get-associated-package-group")
    public Response getAssociatedPackageGroup(@Context HttpHeaders headers, @QueryParam("domain") String domain,
                                               @QueryParam("domain-owner") String domainOwner,
                                               @QueryParam("format") String format,
                                               @QueryParam("namespace") String namespace,
                                               @QueryParam("package") String packageName) {
        String region = regionResolver.resolveRegion(headers);
        GetAssociatedPackageGroupResult result = service.getAssociatedPackageGroup(region, domain, domainOwner,
                format, namespace, packageName);
        return ok(getAssociatedPackageGroupResponse(result));
    }

    // -------------------------------------------------------------------- tags

    @POST
    @Path("/v1/tag")
    public Response tagResource(@QueryParam("resourceArn") String resourceArn, String body) {
        JsonNode req = readTree(body);
        service.tagResource(resourceArn, readTagList(req.get("tags")));
        return ok(objectMapper.createObjectNode());
    }

    @POST
    @Path("/v1/untag")
    public Response untagResource(@QueryParam("resourceArn") String resourceArn, String body) {
        JsonNode req = readTree(body);
        List<String> keys = new ArrayList<>();
        if (req.hasNonNull("tagKeys") && req.get("tagKeys").isArray()) {
            req.get("tagKeys").forEach(n -> keys.add(JsonNodes.asText(n)));
        }
        service.untagResource(resourceArn, keys);
        return ok(objectMapper.createObjectNode());
    }

    // ListTagsForResource (POST /v1/tags?resourceArn=) is handled by V1TagsController via
    // CodeArtifactTagHandler; see their javadoc.

    // ----------------------------------------------------------------- helpers

    private ObjectNode domainDescription(DomainView view) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("arn", view.domain().getArn());
        node.put("assetSizeBytes", view.assetSizeBytes());
        node.put("createdTime", view.domain().getCreatedTime());
        node.put("encryptionKey", view.domain().getEncryptionKey());
        node.put("name", view.domain().getName());
        node.put("owner", view.domain().getOwner());
        node.put("repositoryCount", view.repositoryCount());
        // AWS's internal per-domain bucket naming is not publicly documented; this is a synthesized placeholder.
        node.put("s3BucketArn", AwsArnUtils.Arn.global(AwsRegions.partitionFor(view.domain().getRegion()), "s3", "",
                "codeartifact-" + view.domain().getRegion() + "-" + view.domain().getOwner()).toString());
        node.put("status", "Active");
        return node;
    }

    private ObjectNode domainSummary(DomainView view) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", view.domain().getName());
        node.put("owner", view.domain().getOwner());
        node.put("arn", view.domain().getArn());
        node.put("status", "Active");
        node.put("createdTime", view.domain().getCreatedTime());
        node.put("encryptionKey", view.domain().getEncryptionKey());
        return node;
    }

    private ObjectNode repositoryDescription(CodeArtifactRepository r) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("administratorAccount", r.getAdministratorAccount());
        node.put("arn", r.getArn());
        node.put("createdTime", r.getCreatedTime());
        if (r.getDescription() != null) {
            node.put("description", r.getDescription());
        }
        node.put("domainName", r.getDomainName());
        node.put("domainOwner", r.getDomainOwner());
        ArrayNode connections = node.putArray("externalConnections");
        for (ExternalConnection ec : r.getExternalConnections()) {
            ObjectNode c = objectMapper.createObjectNode();
            c.put("externalConnectionName", ec.getExternalConnectionName());
            c.put("packageFormat", ec.getPackageFormat());
            c.put("status", ec.getStatus());
            connections.add(c);
        }
        node.put("name", r.getName());
        ArrayNode upstreams = node.putArray("upstreams");
        for (String upstream : r.getUpstreams()) {
            ObjectNode u = objectMapper.createObjectNode();
            u.put("repositoryName", upstream);
            upstreams.add(u);
        }
        return node;
    }

    private ObjectNode repositorySummary(CodeArtifactRepository r) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", r.getName());
        node.put("administratorAccount", r.getAdministratorAccount());
        node.put("domainName", r.getDomainName());
        node.put("domainOwner", r.getDomainOwner());
        node.put("arn", r.getArn());
        if (r.getDescription() != null) {
            node.put("description", r.getDescription());
        }
        node.put("createdTime", r.getCreatedTime());
        return node;
    }

    private ObjectNode repositorySummaryList(PaginatedResult<CodeArtifactRepository> page) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("repositories");
        page.items().forEach(r -> items.add(repositorySummary(r)));
        if (page.nextToken() != null) {
            response.put("nextToken", page.nextToken());
        }
        return response;
    }

    private ObjectNode publishPackageVersionResponse(PublishPackageVersionResult result) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("format", result.packageVersion().getFormat());
        if (result.packageVersion().getNamespace() != null) {
            node.put("namespace", result.packageVersion().getNamespace());
        }
        node.put("package", result.packageVersion().getPackageName());
        node.put("version", result.packageVersion().getVersion());
        node.put("versionRevision", result.packageVersion().getRevision());
        node.put("status", result.packageVersion().getStatus());
        node.set("asset", assetSummary(result.asset()));
        return node;
    }

    private ObjectNode packageDescription(CodeArtifactService.PackageDescription described) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("format", described.format());
        if (described.namespace() != null) {
            node.put("namespace", described.namespace());
        }
        node.put("name", described.packageName());
        ObjectNode restrictions = node.putObject("originConfiguration").putObject("restrictions");
        restrictions.put("publish", described.publishRestriction());
        restrictions.put("upstream", described.upstreamRestriction());
        return node;
    }

    /**
     * {@code PackageSummary}, real AWS's response type for {@code deletedPackage}, names the
     * package's name field {@code package}, not {@code name}: a different field name than
     * {@code PackageDescription} uses for the same data in {@code DescribePackage}'s response,
     * confirmed against the API reference.
     */
    private ObjectNode deletedPackageDescription(CodeArtifactService.PackageDescription described) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("format", described.format());
        if (described.namespace() != null) {
            node.put("namespace", described.namespace());
        }
        node.put("package", described.packageName());
        ObjectNode restrictions = node.putObject("originConfiguration").putObject("restrictions");
        restrictions.put("publish", described.publishRestriction());
        restrictions.put("upstream", described.upstreamRestriction());
        return node;
    }

    private ObjectNode packageVersionDescription(CodeArtifactPackageVersion pv) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("format", pv.getFormat());
        if (pv.getNamespace() != null) {
            node.put("namespace", pv.getNamespace());
        }
        node.put("packageName", pv.getPackageName());
        node.put("version", pv.getVersion());
        node.put("revision", pv.getRevision());
        node.put("status", pv.getStatus());
        if (pv.getPublishedTime() != null) {
            node.put("publishedTime", pv.getPublishedTime());
        }
        ObjectNode origin = node.putObject("origin");
        origin.put("originType", pv.getOriginType());
        node.putArray("licenses");
        return node;
    }

    private ObjectNode packageVersionReadme(PackageVersionReadmeResult result) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("format", result.format());
        if (result.namespace() != null) {
            node.put("namespace", result.namespace());
        }
        node.put("package", result.packageName());
        node.put("version", result.version());
        node.put("versionRevision", result.versionRevision());
        node.put("readme", result.readme());
        return node;
    }

    private ObjectNode assetSummary(PackageAsset asset) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("name", asset.getName());
        node.put("size", asset.getSize());
        ObjectNode hashes = node.putObject("hashes");
        asset.getHashes().forEach(hashes::put);
        return node;
    }

    private ObjectNode resourcePolicy(ResourcePolicy policy) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("resourceArn", policy.resourceArn());
        node.put("revision", policy.revision());
        node.put("document", policy.document());
        return node;
    }

    private ObjectNode packageGroupDescription(PackageGroupDescriptionView view) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("arn", view.arn());
        node.put("pattern", view.pattern());
        node.put("domainName", view.domainName());
        node.put("domainOwner", view.domainOwner());
        node.put("createdTime", view.createdTime());
        if (view.contactInfo() != null) {
            node.put("contactInfo", view.contactInfo());
        }
        if (view.description() != null) {
            node.put("description", view.description());
        }
        node.set("originConfiguration", packageGroupOriginConfiguration(view.restrictions()));
        if (view.parentPattern() != null) {
            ObjectNode parent = node.putObject("parent");
            parent.put("arn", view.parentArn());
            parent.put("pattern", view.parentPattern());
        }
        return node;
    }

    private ObjectNode packageGroupOriginConfiguration(
            Map<String, CodeArtifactService.PackageGroupOriginRestrictionView> restrictions) {
        ObjectNode configuration = objectMapper.createObjectNode();
        ObjectNode restrictionsNode = configuration.putObject("restrictions");
        restrictions.forEach((type, view) -> {
            ObjectNode r = restrictionsNode.putObject(type);
            r.put("mode", view.mode());
            r.put("effectiveMode", view.effectiveMode());
            if (view.inheritedFromArn() != null) {
                ObjectNode inheritedFrom = r.putObject("inheritedFrom");
                inheritedFrom.put("arn", view.inheritedFromArn());
                inheritedFrom.put("pattern", view.inheritedFromPattern());
            }
            r.put("repositoriesCount", view.repositoriesCount());
        });
        return configuration;
    }

    private ObjectNode packageGroupListResponse(PackageGroupListResult result) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("packageGroups");
        result.packageGroups().forEach(g -> items.add(packageGroupDescription(g)));
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return response;
    }

    private ObjectNode allowedRepositoryUpdates(Map<String, Map<String, List<String>>> updates) {
        ObjectNode node = objectMapper.createObjectNode();
        updates.forEach((type, byUpdateType) -> {
            ObjectNode typeNode = node.putObject(type);
            byUpdateType.forEach((updateType, names) -> {
                ArrayNode items = typeNode.putArray(updateType);
                names.forEach(items::add);
            });
        });
        return node;
    }

    private ObjectNode listAllowedRepositoriesForGroupResponse(ListAllowedRepositoriesForGroupResult result) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("allowedRepositories");
        result.allowedRepositories().forEach(items::add);
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return response;
    }

    private ObjectNode listAssociatedPackagesResponse(ListAssociatedPackagesResult result) {
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode items = response.putArray("packages");
        result.packages().forEach(p -> {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("format", p.format());
            if (p.namespace() != null) {
                node.put("namespace", p.namespace());
            }
            node.put("package", p.packageName());
            node.put("associationType", p.associationType());
            items.add(node);
        });
        if (result.nextToken() != null) {
            response.put("nextToken", result.nextToken());
        }
        return response;
    }

    private ObjectNode getAssociatedPackageGroupResponse(GetAssociatedPackageGroupResult result) {
        ObjectNode response = objectMapper.createObjectNode();
        response.set("packageGroup", packageGroupDescription(result.packageGroup()));
        response.put("associationType", result.associationType());
        return response;
    }

    private Map<String, String> readPackageGroupRestrictions(JsonNode restrictionsNode) {
        Map<String, String> values = new LinkedHashMap<>();
        if (restrictionsNode == null || restrictionsNode.isNull()) {
            return values;
        }
        if (!restrictionsNode.isObject()) {
            throw new AwsException("ValidationException",
                    "restrictions must be an object of restriction type to mode.", 400);
        }
        restrictionsNode.properties().iterator().forEachRemaining(e -> {
            if (!e.getValue().isString()) {
                throw new AwsException("ValidationException",
                        "restrictions['" + e.getKey() + "'] must be a string.", 400);
            }
            values.put(e.getKey(), e.getValue().stringValue(null));
        });
        return values;
    }

    private List<PackageGroupAllowedRepositoryEdit> readAllowedRepositoryEdits(JsonNode arrayNode, String field) {
        List<PackageGroupAllowedRepositoryEdit> edits = new ArrayList<>();
        if (arrayNode == null || arrayNode.isNull()) {
            return edits;
        }
        if (!arrayNode.isArray()) {
            throw new AwsException("ValidationException",
                    field + " must be an array of {repositoryName, originRestrictionType} objects.", 400);
        }
        arrayNode.forEach(n -> edits.add(new PackageGroupAllowedRepositoryEdit(text(n, "repositoryName"),
                text(n, "originRestrictionType"))));
        return edits;
    }

    private ObjectNode single(String field, ObjectNode value) {
        ObjectNode wrapper = objectMapper.createObjectNode();
        wrapper.set(field, value);
        return wrapper;
    }

    private Response ok(ObjectNode body) {
        return Response.ok(body).build();
    }

    private Map<String, String> readTagList(JsonNode tagsArray) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsArray == null || tagsArray.isNull()) {
            return tags;
        }
        if (!tagsArray.isArray()) {
            throw new AwsException("ValidationException", "tags must be an array of {key, value} objects.", 400);
        }
        tagsArray.forEach(n -> tags.put(text(n, "key"), text(n, "value")));
        return tags;
    }

    private List<String> readUpstreams(JsonNode upstreamsArray) {
        List<String> upstreams = new ArrayList<>();
        if (upstreamsArray == null || upstreamsArray.isNull()) {
            return upstreams;
        }
        if (!upstreamsArray.isArray()) {
            throw new AwsException("ValidationException", "upstreams must be an array of {repositoryName} objects.",
                    400);
        }
        upstreamsArray.forEach(n -> upstreams.add(text(n, "repositoryName")));
        return upstreams;
    }

    private List<String> readStringArray(JsonNode arrayNode, String field) {
        List<String> values = new ArrayList<>();
        if (arrayNode == null || arrayNode.isNull()) {
            return values;
        }
        if (!arrayNode.isArray()) {
            throw new AwsException("ValidationException", field + " must be an array of strings.", 400);
        }
        arrayNode.forEach(n -> {
            if (!n.isString()) {
                throw new AwsException("ValidationException", field + " must be an array of strings.", 400);
            }
            values.add(n.stringValue(null));
        });
        return values;
    }

    private Map<String, String> readStringMap(JsonNode objectNode) {
        Map<String, String> values = new LinkedHashMap<>();
        if (objectNode == null || objectNode.isNull()) {
            return values;
        }
        if (!objectNode.isObject()) {
            throw new AwsException("ValidationException",
                    "versionRevisions must be an object of string to string.", 400);
        }
        objectNode.properties().iterator().forEachRemaining(e -> {
            if (!e.getValue().isString()) {
                throw new AwsException("ValidationException",
                        "versionRevisions['" + e.getKey() + "'] must be a string.", 400);
            }
            values.put(e.getKey(), e.getValue().stringValue(null));
        });
        return values;
    }

    private static boolean readBoolean(JsonNode req, String field) {
        JsonNode value = req == null ? null : req.get(field);
        if (value == null || value.isNull()) {
            return false;
        }
        if (!value.isBoolean()) {
            throw new AwsException("ValidationException", field + " must be a boolean.", 400);
        }
        return JsonNodes.asBoolean(value, false);
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isString() ? value.stringValue(null) : null;
    }

    private JsonNode readTree(String body) {
        try {
            return objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(body == null || body.isBlank() ? "{}" : body);
        } catch (Exception e) {
            throw new WebApplicationException(JsonErrorResponseUtils.createSerializationErrorResponse());
        }
    }
}

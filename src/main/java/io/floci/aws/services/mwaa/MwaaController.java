package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.iam.CallerIdentityArn;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.mwaa.model.CreateEnvironmentRequest;
import io.floci.aws.services.mwaa.model.Environment;
import io.floci.aws.services.mwaa.model.InvokeRestApiRequest;
import io.floci.aws.services.mwaa.model.UpdateEnvironmentRequest;
import io.floci.aws.services.mwaa.proxy.AirflowUser;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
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
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MWAA REST-JSON controller.
 *
 * <p>Like EKS, MWAA uses standard HTTP verbs with JSON bodies — not JSON 1.1 (X-Amz-Target)
 * or Query protocol. Paths and verbs mirror the real MWAA API exactly (see botocore's
 * {@code mwaa/2020-07-01/service-2.json}): {@code CreateEnvironment} is a {@code PUT}, not a
 * {@code POST}, and {@code UpdateEnvironment} is a {@code PATCH}.
 */
@Path("/")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class MwaaController {

    private final MwaaService mwaaService;
    private final MwaaKmsKey kmsKeys;
    private final ObjectMapper objectMapper;
    private final IamService iamService;
    private final RegionResolver regionResolver;
    private final RequestContext requestContext;

    @Inject
    public MwaaController(MwaaService mwaaService, MwaaKmsKey kmsKeys, ObjectMapper objectMapper, IamService iamService,
                          RegionResolver regionResolver, RequestContext requestContext) {
        this.mwaaService = mwaaService;
        this.kmsKeys = kmsKeys;
        this.objectMapper = objectMapper;
        this.iamService = iamService;
        this.regionResolver = regionResolver;
        this.requestContext = requestContext;
    }

    @PUT
    @Path("/environments/{name}")
    public Response createEnvironment(@PathParam("name") String name, JsonNode body, @Context HttpHeaders headers,
                                      @Context UriInfo uriInfo) {
        CreateEnvironmentRequest request = checked("CreateEnvironment", name, body, CreateEnvironmentRequest.class);
        String authorization = IamEnforcementFilter.requestAuthorization(
                headers.getHeaderString(HttpHeaders.AUTHORIZATION), uriInfo.getQueryParameters());
        kmsKeys.authorize(name, request.getKmsKey(), regionResolver.getRegion(), authorization);
        Environment environment = mwaaService.createEnvironment(name, request);
        return Response.ok(Map.of("Arn", environment.getArn())).build();
    }

    @GET
    @Path("/environments/{name}")
    public Response getEnvironment(@PathParam("name") String name) {
        Environment environment = mwaaService.getEnvironment(name);
        return Response.ok(Map.of("Environment", environment)).build();
    }

    @GET
    @Path("/environments")
    public Response listEnvironments(@QueryParam("MaxResults") String maxResultsValue,
                                     @QueryParam("NextToken") String nextToken) {
        Integer maxResults = Pagination.parseMaxResults(maxResultsValue, "MaxResults", "ValidationException");
        ObjectNode request = objectMapper.createObjectNode();
        request.put("MaxResults", maxResults);
        request.put("NextToken", nextToken);
        MwaaRequestShapes.check("ListEnvironments", request);
        PaginatedResult<String> page = mwaaService.listEnvironments(maxResults, nextToken);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("Environments", page.items());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /** The body of {@code operation} as its model class, once it and the path's name meet the model's constraints. */
    private <T> T checked(String operation, String name, JsonNode body, Class<T> type) {
        if (body != null && !body.isNull() && !body.isObject()) {
            throw new AwsException("ValidationException", "The request body must be a JSON object", 400);
        }
        ObjectNode request = body instanceof ObjectNode members ? members.deepCopy() : objectMapper.createObjectNode();
        request.put("Name", name);
        MwaaRequestShapes.check(operation, request);
        return objectMapper.treeToValue(request, type);
    }

    @PATCH
    @Path("/environments/{name}")
    public Response updateEnvironment(@PathParam("name") String name, JsonNode body) {
        Environment environment = mwaaService.updateEnvironment(name,
                checked("UpdateEnvironment", name, body, UpdateEnvironmentRequest.class));
        return Response.ok(Map.of("Arn", environment.getArn())).build();
    }

    @DELETE
    @Path("/environments/{name}")
    public Response deleteEnvironment(@PathParam("name") String name) {
        mwaaService.deleteEnvironment(name);
        return Response.ok(Map.of()).build();
    }

    @POST
    @Path("/webtoken/{name}")
    public Response createWebLoginToken(@PathParam("name") String name) {
        return Response.ok(mwaaService.createWebLoginToken(name, callerName(), airflowUser())).build();
    }

    private AirflowUser airflowUser() {
        return AirflowUser.of(callerName(), requestContext.getAuthorizedValues());
    }

    /**
     * The caller's name as CreateWebLoginToken gives it, such as {@code assumed-role/Admin/your-name}: what follows
     * the account in the ARN that GetCallerIdentity reports.
     */
    private String callerName() {
        String arn = CallerIdentityArn.of(iamService, regionResolver, requestContext.getAccessKeyId(),
                regionResolver.getAccountId());
        return AwsArnUtils.parse(arn).resource();
    }

    @POST
    @Path("/clitoken/{name}")
    public Response createCliToken(@PathParam("name") String name) {
        return Response.ok(mwaaService.createCliToken(name)).build();
    }

    @POST
    @Path("/restapi/{name}")
    public Response invokeRestApi(@PathParam("name") String name, InvokeRestApiRequest request) {
        return Response.ok(mwaaService.invokeRestApi(name, request, airflowUser())).build();
    }
}

package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaAlias;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.s3.PreSignedUrlGenerator;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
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
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

import static io.floci.aws.core.common.Strings.blankToNull;

/**
 * AWS Lambda API REST endpoints.
 * All endpoints are under /2015-03-31 matching the AWS Lambda API version.
 */
@Path("/2015-03-31")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
@Consumes(MediaType.APPLICATION_JSON)
public class LambdaController {

    private static final Logger LOG = Logger.getLogger(LambdaController.class);

    private final LambdaService lambdaService;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final PreSignedUrlGenerator presignGenerator;
    private final IamEnforcementFilter iamEnforcementFilter;

    @Inject
    public LambdaController(LambdaService lambdaService, RegionResolver regionResolver, ObjectMapper objectMapper,
                            PreSignedUrlGenerator presignGenerator, IamEnforcementFilter iamEnforcementFilter) {
        this.lambdaService = lambdaService;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.presignGenerator = presignGenerator;
        this.iamEnforcementFilter = iamEnforcementFilter;
    }

    // ──────────────────────────── CreateFunction ────────────────────────────

    @POST
    @Path("/functions")
    public Response createFunction(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            LambdaFunction fn = lambdaService.createFunction(region, request);
            Map<String, Object> configuration = buildFunctionConfiguration(fn);
            unqualifyArn(configuration);
            return Response.status(201)
                    .entity(configuration)
                    .build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── GetFunction ────────────────────────────

    @GET
    @Path("/functions/{functionName}")
    public Response getFunction(@Context HttpHeaders headers,
                                @Context UriInfo uriInfo,
                                @PathParam("functionName") String functionName,
                                @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        LambdaFunction fn = lambdaService.getFunction(region, functionName, qualifier);
        String effectiveQualifier = LambdaArnUtils.resolveWithQualifier(functionName, qualifier).qualifier();

        ObjectNode root = objectMapper.createObjectNode();
        root.set("Configuration", objectMapper.valueToTree(buildReadConfiguration(fn, effectiveQualifier)));
        ObjectNode code = root.putObject("Code");
        // Read as a pair under the lock UpdateFunctionCode writes it under (see LambdaFunctionStore).
        String imageUri;
        String resolvedImageUri;
        if ("Image".equals(fn.getPackageType())) {
            synchronized (lambdaService.lockForImageUriPair(fn.getFunctionArn())) {
                imageUri = fn.getImageUri();
                resolvedImageUri = fn.getResolvedImageUri();
            }
        } else {
            imageUri = null;
            resolvedImageUri = null;
        }
        if ("Image".equals(fn.getPackageType()) && imageUri != null) {
            code.put("RepositoryType", "ECR");
            code.put("ImageUri", imageUri);
            code.put("ResolvedImageUri", resolvedImageUri != null ? resolvedImageUri : imageUri);
        } else {
            String base = uriInfo.getBaseUri().toString();
            if (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            String codeRegion = AwsArnUtils.regionOrDefault(fn.getFunctionArn(), region);
            String location = presignGenerator.generatePresignedUrl(base,
                    LambdaService.tasksBucketName(codeRegion), LambdaService.codeObjectKey(fn),
                    "GET", 0, codeRegion, LambdaService.ownerAccount(fn));
            code.put("Location", location);
            code.put("RepositoryType", "S3");
        }

        // GetFunction carries the function's tags alongside Configuration and Code. Clients read
        // them from here rather than calling ListTags, so omitting the field makes a tagged
        // function read back untagged and diff on every plan. Unlike IAM, Lambda has no
        // list-subset rule to gate this on — ListFunctions returns FunctionConfiguration, which
        // has no Tags field at all.
        Map<String, String> tags = fn.getTags();
        if (tags != null && !tags.isEmpty()) {
            ObjectNode tagsNode = root.putObject("Tags");
            tags.forEach(tagsNode::put);
        }

        Integer reservedConcurrency = fn.getReservedConcurrentExecutions();
        if (effectiveQualifier == null && reservedConcurrency != null) {
            root.putObject("Concurrency").put("ReservedConcurrentExecutions", reservedConcurrency);
        }

        withoutUnallowedMembers(root, fn.getFunctionArn(),
                IamEnforcementFilter.requestAuthorization(headers.getHeaderString(HttpHeaders.AUTHORIZATION),
                        uriInfo.getQueryParameters()));
        return Response.ok(root).build();
    }

    /**
     * Leaves out of {@code response} each member the authorized-actions table says the operation being served
     * ({@link IamEnforcementFilter#servedOperation}) returns only to a caller allowed an action
     * ({@link IamAuthorizedActions#returnedOnlyIf}), where the caller is not allowed it on {@code resource}: "Lambda
     * returns tag data only if you have explicit allow permissions for lambda:ListTags", so a GetFunction by a caller
     * not allowed {@code lambda:ListTags} on the function carries no {@code Tags}. Nothing is left out with IAM
     * enforcement off or for a request carrying no caller credential, which the filter resolves no operation for.
     */
    private void withoutUnallowedMembers(ObjectNode response, String resource, String authorization) {
        Optional<String> served = iamEnforcementFilter == null ? Optional.empty()
                : iamEnforcementFilter.servedOperation();
        if (served.isEmpty()) {
            return;
        }
        String operation = served.get();
        for (IamAuthorizedActions.ReturnedOnlyIf gate : IamAuthorizedActions.returnedOnlyIf(operation)) {
            if (!response.has(gate.member())) {
                continue;
            }
            try {
                iamEnforcementFilter.authorizeEntryResource(authorization, gate.action(), resource);
            } catch (AwsException e) {
                if (!"AccessDenied".equals(e.getErrorCode())) {
                    throw e;
                }
                response.remove(gate.member());
            }
        }
    }

    // ──────────────────────────── ListFunctions ────────────────────────────

    @GET
    @Path("/functions")
    public Response listFunctions(@Context HttpHeaders headers,
                                  @Context UriInfo uriInfo,
                                  @QueryParam("MaxItems") String maxItems,
                                  @QueryParam("Marker") String marker) {
        // Read from the query itself: @QueryParam reports a present but empty FunctionVersion as null, and Lambda
        // validates an empty one.
        String functionVersion = uriInfo.getQueryParameters().getFirst("FunctionVersion");
        String region = regionResolver.resolveRegion(headers);
        PaginatedResult<LambdaFunction> page = lambdaService.listFunctions(region, functionVersion, maxItems, marker);

        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("Functions");
        for (LambdaFunction fn : page.items()) {
            Map<String, Object> configuration = buildFunctionConfiguration(fn);
            // Listed beside its versions, $LATEST carries the qualified ARN; alone it carries the unqualified one.
            if (functionVersion != null && "$LATEST".equals(fn.getVersion())) {
                configuration.put("FunctionArn", configuration.get("FunctionArn") + ":$LATEST");
            }
            items.add(objectMapper.valueToTree(configuration));
        }
        if (page.nextToken() != null) {
            root.put("NextMarker", page.nextToken());
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── GetFunctionConfiguration ────────────────────────────

    @GET
    @Path("/functions/{functionName}/configuration")
    public Response getFunctionConfiguration(@Context HttpHeaders headers,
                                              @PathParam("functionName") String functionName,
                                              @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        LambdaFunction fn = lambdaService.getFunction(region, functionName, qualifier);
        String effectiveQualifier = LambdaArnUtils.resolveWithQualifier(functionName, qualifier).qualifier();
        return Response.ok(buildReadConfiguration(fn, effectiveQualifier)).build();
    }

    // ──────────────────────────── UpdateFunctionConfiguration ────────────────────────────

    @PUT
    @Path("/functions/{functionName}/configuration")
    public Response updateFunctionConfiguration(@Context HttpHeaders headers,
                                                @PathParam("functionName") String functionName,
                                                String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            LambdaFunction fn = lambdaService.updateFunctionConfiguration(region, functionName, request);
            return Response.ok(buildFunctionConfiguration(fn)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── UpdateFunctionCode ────────────────────────────

    @PUT
    @Path("/functions/{functionName}/code")
    public Response updateFunctionCode(@Context HttpHeaders headers,
                                       @PathParam("functionName") String functionName,
                                       String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            // The function is updated in its own account, and its S3 object read in the caller's.
            String codeAccount = regionResolver.getAccountId();
            LambdaFunction fn = lambdaService.inNamedAccountOfFunction(region, functionName,
                    () -> lambdaService.updateFunctionCode(region, functionName, request, codeAccount));
            return Response.ok(buildFunctionConfiguration(fn)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    // ──────────────────────────── DeleteFunction ────────────────────────────

    @DELETE
    @Path("/functions/{functionName}")
    public Response deleteFunction(@Context HttpHeaders headers,
                                   @PathParam("functionName") String functionName,
                                   @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        if (lambdaService.inNamedAccount(region, functionName,
                () -> lambdaService.deleteFunction(region, functionName, qualifier))) {
            return Response.accepted(objectMapper.createObjectNode()).build();
        }
        return Response.noContent().build();
    }

    // ──────────────────────────── Invoke ────────────────────────────

    private static final int SYNC_REQUEST_LIMIT  = 6 * 1024 * 1024;
    private static final int ASYNC_REQUEST_LIMIT = 1 * 1024 * 1024;
    private static final int SYNC_RESPONSE_LIMIT = 6 * 1024 * 1024;

    // A synchronous invocation waits for its function to finish; on a virtual thread that wait does
    // not hold one of the shared request workers.
    @POST
    @Path("/functions/{functionName}/invocations")
    @Consumes(MediaType.WILDCARD)
    @RunOnVirtualThread
    public Response invoke(@Context HttpHeaders headers,
                           @Context UriInfo uriInfo,
                           @PathParam("functionName") String functionName,
                           byte[] payload) {
        // Read from the query itself: @QueryParam reports a present but empty Qualifier as null, which
        // would hide it from the Qualifier validation.
        String qualifier = uriInfo.getQueryParameters().getFirst("Qualifier");
        String region = regionResolver.resolveRegion(headers);
        String invocationTypeHeader = headers.getHeaderString("X-Amz-Invocation-Type");
        String logTypeHeader = headers.getHeaderString("X-Amz-Log-Type");
        LambdaResponseStreamController.validate(blankToNull(logTypeHeader),
                blankToNull(invocationTypeHeader), qualifier);
        InvocationType type = InvocationType.parse(invocationTypeHeader);

        int payloadSize = payload != null ? payload.length : 0;
        if (type == InvocationType.Event && payloadSize > ASYNC_REQUEST_LIMIT) {
            return Response.status(413)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"__type\":\"RequestTooLargeException\",\"message\":\"The request payload exceeded the Invoke request body JSON input quota.\"}")
                    .build();
        }
        if (type != InvocationType.Event && payloadSize > SYNC_REQUEST_LIMIT) {
            return Response.status(413)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"__type\":\"RequestTooLargeException\",\"message\":\"The request payload exceeded the Invoke request body JSON input quota.\"}")
                    .build();
        }
        LambdaPayloads.requireJson(payload);

        String clientContext = type == InvocationType.RequestResponse
                ? decodeClientContext(objectMapper, headers.getHeaderString("X-Amz-Client-Context")) : null;
        String durableExecutionName = headers.getHeaderString("X-Amz-Durable-Execution-Name");

        boolean logTail = type == InvocationType.RequestResponse && "Tail".equals(logTypeHeader);
        InvokeResult result = logTail
                ? lambdaService.invoke(region, functionName, qualifier, payload, type, clientContext,
                        durableExecutionName, headers.getHeaderString("X-Amzn-Trace-Id"), true)
                : lambdaService.invoke(region, functionName, qualifier, payload, type, clientContext,
                        durableExecutionName, headers.getHeaderString("X-Amzn-Trace-Id"));

        if (type != InvocationType.Event
                && result.getPayload() != null
                && result.getPayload().length > SYNC_RESPONSE_LIMIT) {
            return Response.status(413)
                    .type(MediaType.APPLICATION_JSON)
                    .entity("{\"__type\":\"RequestTooLargeException\",\"message\":\"The response payload exceeded the maximum allowed payload size (6 MB).\"}")
                    .build();
        }

        Response.ResponseBuilder builder = Response.status(result.getStatusCode());

        if (result.getFunctionError() != null) {
            builder.header("X-Amz-Function-Error", result.getFunctionError());
        }
        if (logTail && result.getLogResult() != null) {
            builder.header("X-Amz-Log-Result", result.getLogResult());
        }
        builder.header("X-Amz-Executed-Version", result.getExecutedVersion());
        builder.header("X-Amz-Request-Id", result.getRequestId());
        if (result.getDurableExecutionArn() != null) {
            builder.header("X-Amz-Durable-Execution-Arn", result.getDurableExecutionArn());
        }

        if (result.getPayload() != null && result.getPayload().length > 0) {
            builder.entity(result.getPayload())
                    .type(MediaType.APPLICATION_JSON);
        }

        return builder.build();
    }

    static String decodeClientContext(ObjectMapper objectMapper, String encoded) {
        if (encoded == null || encoded.isEmpty()) {
            return null;
        }
        try {
            byte[] decoded = Base64.getDecoder().decode(encoded);
            return objectMapper.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII)
                    .writeValueAsString(objectMapper.readTree(decoded));
        } catch (JacksonException | IllegalArgumentException e) {
            throw new AwsException("InvalidRequestContentException",
                    "Could not parse the client context: it must be base64-encoded JSON.", 400);
        }
    }

    // ──────────────────────────── Event Source Mappings ────────────────────────────

    @POST
    @Path("/event-source-mappings")
    public Response createEventSourceMapping(@Context HttpHeaders headers, String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            EventSourceMapping esm = lambdaService.createEventSourceMapping(region, request);
            return Response.status(202).entity(buildEsmResponse(esm)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/event-source-mappings/{uuid}")
    public Response getEventSourceMapping(@PathParam("uuid") String uuid) {
        EventSourceMapping esm = lambdaService.getEventSourceMapping(uuid);
        return Response.ok(buildEsmResponse(esm)).build();
    }

    @GET
    @Path("/event-source-mappings")
    public Response listEventSourceMappings(@QueryParam("FunctionName") String functionArn,
                                            @QueryParam("EventSourceArn") String eventSourceArn,
                                            @QueryParam("MaxItems") String maxItems,
                                            @QueryParam("Marker") String marker) {
        PaginatedResult<EventSourceMapping> page =
                lambdaService.listEventSourceMappings(functionArn, eventSourceArn, maxItems, marker);
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("EventSourceMappings");
        for (EventSourceMapping esm : page.items()) {
            items.add(objectMapper.valueToTree(buildEsmResponse(esm)));
        }
        if (page.nextToken() != null) {
            root.put("NextMarker", page.nextToken());
        }
        return Response.ok(root).build();
    }

    @PUT
    @Path("/event-source-mappings/{uuid}")
    public Response updateEventSourceMapping(@PathParam("uuid") String uuid, String body) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            EventSourceMapping esm = lambdaService.updateEventSourceMapping(uuid, request);
            return Response.status(202).entity(buildEsmResponse(esm)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/event-source-mappings/{uuid}")
    public Response deleteEventSourceMapping(@PathParam("uuid") String uuid) {
        EventSourceMapping esm = lambdaService.getEventSourceMapping(uuid);
        lambdaService.deleteEventSourceMapping(uuid);
        return Response.status(202).entity(buildEsmResponse(esm)).build();
    }

    Map<String, Object> buildEsmResponse(EventSourceMapping esm) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("UUID", esm.getUuid());
        node.put("EventSourceMappingArn",
                LambdaArnUtils.eventSourceMappingArn(esm.getRegion(), esm.getAccountId(), esm.getUuid()));
        node.put("FunctionArn", esm.getFunctionArn());
        if (esm.getEventSourceArn() != null) {
            node.put("EventSourceArn", esm.getEventSourceArn());
        }
        node.put("BatchSize", esm.getBatchSize());
        if (esm.getMaximumBatchingWindowInSeconds() != null) {
            node.put("MaximumBatchingWindowInSeconds", esm.getMaximumBatchingWindowInSeconds());
        }
        node.put("State", esm.getState());
        node.put("LastModified", EpochSeconds.fromMillis(esm.getLastModified()));
        // Omitted rather than nulled when unset, so a mapping created without a starting position
        // reads back the way AWS returns it - and so Terraform sees the configured value on refresh
        // instead of treating the field as unset and forcing a replacement on every plan.
        if (esm.getStartingPosition() != null) {
            node.put("StartingPosition", esm.getStartingPosition());
        }
        if (esm.getStartingPositionTimestamp() != null) {
            node.put("StartingPositionTimestamp", EpochSeconds.fromMillis(esm.getStartingPositionTimestamp()));
        }
        ArrayNode responseTypes = node.putArray("FunctionResponseTypes");

        if (esm.getBisectBatchOnFunctionError() != null) {
            node.put("BisectBatchOnFunctionError", esm.getBisectBatchOnFunctionError());
        }

        if (esm.getMaximumRetryAttempts() != null) {
            node.put("MaximumRetryAttempts", esm.getMaximumRetryAttempts());
        }
        if (esm.getMaximumRecordAgeInSeconds() != null) {
            node.put("MaximumRecordAgeInSeconds", esm.getMaximumRecordAgeInSeconds());
        }
        // AWS returns ParallelizationFactor on every stream mapping, 1 when none was set.
        if (esm.getParallelizationFactor() != null) {
            node.put("ParallelizationFactor", esm.getParallelizationFactor());
        } else if (LambdaService.isStreamSource(esm.getEventSourceArn())) {
            node.put("ParallelizationFactor", 1);
        }

        if (esm.getDestinationConfig() != null && esm.getDestinationConfig().getOnFailure() != null) {
            ObjectNode destinationConfig = node.putObject("DestinationConfig");
            ObjectNode onFailure = destinationConfig.putObject("OnFailure");
            onFailure.put("Destination", esm.getDestinationConfig().getOnFailure().getDestination());
        }

        if (esm.getSelfManagedEventSource() != null) {
            node.set("SelfManagedEventSource", objectMapper.valueToTree(esm.getSelfManagedEventSource()));
        }

        if (esm.getTopics() != null && !esm.getTopics().isEmpty()) {
            ArrayNode topicsNode = node.putArray("Topics");
            esm.getTopics().forEach(topicsNode::add);
        }

        if (esm.getSourceAccessConfigurations() != null && !esm.getSourceAccessConfigurations().isEmpty()) {
            node.set("SourceAccessConfigurations", objectMapper.valueToTree(esm.getSourceAccessConfigurations()));
        }

        if (esm.getFunctionResponseTypes() != null) {
            esm.getFunctionResponseTypes().forEach(responseTypes::add);
        }
        // Only emit ScalingConfig when a cap is actually set — AWS omits the
        // field entirely on mappings with no MaximumConcurrency rather than
        // returning an empty object.
        Integer maxConcurrency = esm.getMaximumConcurrency();
        if (maxConcurrency != null) {
            ObjectNode scaling = node.putObject("ScalingConfig");
            scaling.put("MaximumConcurrency", maxConcurrency.intValue());
        }
        // Only emit FilterCriteria when filters are configured: AWS omits the field
        // entirely (rather than returning null or an empty object) when no filter is set.
        if (esm.getFilterCriteria() != null && !esm.getFilterCriteria().getFilters().isEmpty()) {
            ObjectNode filterCriteria = node.putObject("FilterCriteria");
            ArrayNode filters = filterCriteria.putArray("Filters");
            for (EventSourceMapping.Filter filter : esm.getFilterCriteria().getFilters()) {
                filters.addObject().put("Pattern", filter.getPattern());
            }
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = objectMapper.convertValue(node, Map.class);
        return result;
    }

    // ──────────────────────────── Versions ────────────────────────────

    @POST
    @Path("/functions/{functionName}/versions")
    public Response publishVersion(@Context HttpHeaders headers,
                                   @PathParam("functionName") String functionName,
                                   String body) {
        String region = regionResolver.resolveRegion(headers);
        String givenDescription = null;
        String givenCodeSha256 = null;
        if (body != null && !body.isBlank()) {
            Map<String, Object> req;
            try {
                @SuppressWarnings("unchecked")
                Map<String, Object> parsed = objectMapper.readValue(body, Map.class);
                req = parsed;
            } catch (Exception e) {
                // Swallowing this would treat a malformed body as an empty one, so a request whose
                // CodeSha256 could not be read would publish instead of failing its precondition.
                throw new AwsException("InvalidParameterValueException",
                        "Could not parse request body: " + e.getMessage(), 400);
            }
            if (req == null) {
                // A literal "null" body parses cleanly to a null map, so it never reaches the catch
                // above. Checked here rather than inside the try, where this exception would be
                // caught by that same catch and rewrapped as a parse failure it is not.
                throw new AwsException("InvalidParameterValueException",
                        "Request body must be a JSON object", 400);
            }
            givenDescription = stringField(req, "Description");
            givenCodeSha256 = stringField(req, "CodeSha256");
        }
        String description = givenDescription;
        String codeSha256 = givenCodeSha256;
        LambdaFunction version = lambdaService.inNamedAccountOfFunction(region, functionName,
                () -> lambdaService.publishVersion(region, functionName, description, codeSha256));
        return Response.status(201).entity(buildFunctionConfiguration(version)).build();
    }

    /**
     * Reads a string field, rejecting a value of the wrong JSON type rather than letting a cast
     * failure be swallowed. A {@code CodeSha256} that arrives as a number or an object is a
     * malformed precondition, and treating it as absent would publish without checking anything.
     */
    private static String stringField(Map<String, Object> req, String name) {
        Object value = req.get(name);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new AwsException("InvalidParameterValueException",
                    name + " must be a string", 400);
        }
        return text;
    }


    @GET
    @Path("/functions/{functionName}/versions")
    public Response listVersionsByFunction(@Context HttpHeaders headers,
                                           @PathParam("functionName") String functionName) {
        String region = regionResolver.resolveRegion(headers);
        List<LambdaFunction> versions = lambdaService.inNamedAccountOfFunction(region, functionName,
                () -> lambdaService.listVersionsByFunction(region, functionName));
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("Versions");
        for (LambdaFunction v : versions) {
            items.add(objectMapper.valueToTree(buildFunctionConfiguration(v)));
        }
        return Response.ok(root).build();
    }

    // ──────────────────────────── Aliases ────────────────────────────

    @POST
    @Path("/functions/{functionName}/aliases")
    public Response createAlias(@Context HttpHeaders headers,
                                @PathParam("functionName") String functionName,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> req = objectMapper.readValue(body, Map.class);
            String name = (String) req.get("Name");
            String functionVersion = (String) req.get("FunctionVersion");
            String description = (String) req.get("Description");
            @SuppressWarnings("unchecked")
            Map<String, Double> routingConfig = extractRoutingConfig((Map<String, Object>) req.get("RoutingConfig"));
            LambdaAlias alias = lambdaService.inNamedAccountOfFunction(region, functionName,
                    () -> lambdaService.createAlias(
                            region, functionName, name, functionVersion, description, routingConfig));
            return Response.status(201).entity(buildAliasResponse(alias)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/functions/{functionName}/aliases/{aliasName}")
    public Response getAlias(@Context HttpHeaders headers,
                             @PathParam("functionName") String functionName,
                             @PathParam("aliasName") String aliasName) {
        String region = regionResolver.resolveRegion(headers);
        LambdaAlias alias = lambdaService.inNamedAccountOfFunction(region, functionName,
                () -> lambdaService.getAlias(region, functionName, aliasName));
        return Response.ok(buildAliasResponse(alias)).build();
    }

    @GET
    @Path("/functions/{functionName}/aliases")
    public Response listAliases(@Context HttpHeaders headers,
                                @PathParam("functionName") String functionName) {
        String region = regionResolver.resolveRegion(headers);
        List<LambdaAlias> aliases = lambdaService.inNamedAccountOfFunction(region, functionName,
                () -> lambdaService.listAliases(region, functionName));
        ObjectNode root = objectMapper.createObjectNode();
        ArrayNode items = root.putArray("Aliases");
        for (LambdaAlias alias : aliases) {
            items.add(objectMapper.valueToTree(buildAliasResponse(alias)));
        }
        return Response.ok(root).build();
    }

    @PUT
    @Path("/functions/{functionName}/aliases/{aliasName}")
    public Response updateAlias(@Context HttpHeaders headers,
                                @PathParam("functionName") String functionName,
                                @PathParam("aliasName") String aliasName,
                                String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> req = objectMapper.readValue(body, Map.class);
            String functionVersion = (String) req.get("FunctionVersion");
            String description = (String) req.get("Description");
            @SuppressWarnings("unchecked")
            Map<String, Double> routingConfig = extractRoutingConfig((Map<String, Object>) req.get("RoutingConfig"));
            LambdaAlias alias = lambdaService.inNamedAccountOfFunction(region, functionName,
                    () -> lambdaService.updateAlias(
                            region, functionName, aliasName, functionVersion, description, routingConfig));
            return Response.ok(buildAliasResponse(alias)).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @DELETE
    @Path("/functions/{functionName}/aliases/{aliasName}")
    public Response deleteAlias(@Context HttpHeaders headers,
                                @PathParam("functionName") String functionName,
                                @PathParam("aliasName") String aliasName) {
        String region = regionResolver.resolveRegion(headers);
        lambdaService.runInNamedAccountOfFunction(region, functionName,
                () -> lambdaService.deleteAlias(region, functionName, aliasName));
        return Response.noContent().build();
    }

    // ──────────────────────────── Permissions (Policy) ────────────────────────────

    @POST
    @Path("/functions/{functionName}/policy")
    public Response addPermission(@Context HttpHeaders headers,
                                  @PathParam("functionName") String functionName,
                                  @QueryParam("Qualifier") String qualifier,
                                  String body) {
        String region = regionResolver.resolveRegion(headers);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> request = objectMapper.readValue(body, Map.class);
            Map<String, Object> statement = lambdaService.addPermission(region, functionName, qualifier, request);
            String statementJson = objectMapper.writeValueAsString(statement);
            ObjectNode root = objectMapper.createObjectNode();
            root.put("Statement", statementJson);
            return Response.status(201).entity(root).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidParameterValueException", e.getMessage(), 400);
        }
    }

    @GET
    @Path("/functions/{functionName}/policy")
    public Response getPolicy(@Context HttpHeaders headers,
                              @PathParam("functionName") String functionName,
                              @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        try {
            Map<String, Object> data = lambdaService.inNamedAccount(region, functionName,
                    () -> lambdaService.getPolicy(region, functionName, qualifier));
            @SuppressWarnings("unchecked")
            Map<String, Object> policy = (Map<String, Object>) data.get("policy");
            String policyJson = objectMapper.writeValueAsString(policy);
            ObjectNode root = objectMapper.createObjectNode();
            root.put("Policy", policyJson);
            root.put("RevisionId", (String) data.get("revisionId"));
            return Response.ok(root).build();
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("ServiceException", e.getMessage(), 500);
        }
    }

    @DELETE
    @Path("/functions/{functionName}/policy/{statementId}")
    public Response removePermission(@Context HttpHeaders headers,
                                     @PathParam("functionName") String functionName,
                                     @PathParam("statementId") String statementId,
                                     @QueryParam("Qualifier") String qualifier) {
        String region = regionResolver.resolveRegion(headers);
        lambdaService.removePermission(region, functionName, qualifier, statementId);
        return Response.noContent().build();
    }

    // ──────────────────────────── Helper ────────────────────────────

    private Map<String, Object> buildAliasResponse(LambdaAlias alias) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Name", alias.getName());
        node.put("FunctionVersion", alias.getFunctionVersion() != null ? alias.getFunctionVersion() : "$LATEST");
        node.put("AliasArn", alias.getAliasArn());
        if (alias.getDescription() != null) node.put("Description", alias.getDescription());
        node.put("RevisionId", alias.getRevisionId());
        if (alias.getRoutingConfig() != null && !alias.getRoutingConfig().isEmpty()) {
            ObjectNode rc = node.putObject("RoutingConfig");
            ObjectNode weights = rc.putObject("AdditionalVersionWeights");
            alias.getRoutingConfig().forEach(weights::put);
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> result = objectMapper.convertValue(node, Map.class);
        return result;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Double> extractRoutingConfig(Map<String, Object> rc) {
        if (rc == null) return null;
        Object weights = rc.get("AdditionalVersionWeights");
        if (weights != null && !(weights instanceof Map)) {
            throw new AwsException("InvalidParameterValueException", "AdditionalVersionWeights must be an object", 400);
        }
        // A present RoutingConfig without weights is the SDK's spelling of "clear": it skips a nil map.
        Map<String, Object> raw = weights instanceof Map ? (Map<String, Object>) weights : Map.of();
        Map<String, Double> result = new HashMap<>();
        raw.forEach((k, v) -> result.put(k, ((Number) v).doubleValue()));
        return result;
    }

    /**
     * CreateFunction reports the version it published but keeps the unqualified ARN, unlike
     * UpdateFunctionCode and PublishVersion which both answer with the qualified form. Measured
     * against the live service; the reference does not distinguish them.
     */
    private static void unqualifyArn(Map<String, Object> configuration) {
        if (configuration.get("FunctionArn") instanceof String arn
                && !"$LATEST".equals(configuration.get("Version"))) {
            configuration.put("FunctionArn", LambdaArnUtils.unqualifiedArn(arn));
        }
    }

    private Map<String, Object> buildReadConfiguration(LambdaFunction fn, String qualifier) {
        Map<String, Object> configuration = buildFunctionConfiguration(fn);
        if (qualifier != null && !"$LATEST".equals(qualifier) && !qualifier.equals(fn.getVersion())) {
            unqualifyArn(configuration);
            configuration.put("FunctionArn", configuration.get("FunctionArn") + ":" + qualifier);
        }
        return configuration;
    }

    private Map<String, Object> buildFunctionConfiguration(LambdaFunction fn) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("FunctionName", fn.getFunctionName());
        node.put("FunctionArn", fn.getFunctionArn());
        if (fn.getRuntime() != null) node.put("Runtime", fn.getRuntime());
        node.put("Role", fn.getRole());
        node.put("Handler", fn.getHandler());
        if (fn.getDescription() != null) node.put("Description", fn.getDescription());
        node.put("Timeout", fn.getTimeout());
        node.put("MemorySize", fn.getMemorySize());
        node.put("State", fn.getState());
        if (fn.getStateReason() != null) node.put("StateReason", fn.getStateReason());
        if (fn.getStateReasonCode() != null) node.put("StateReasonCode", fn.getStateReasonCode());
        node.put("CodeSize", fn.getCodeSizeBytes());
        node.put("CodeSha256", fn.getCodeSha256() != null ? fn.getCodeSha256() : "");
        node.put("PackageType", fn.getPackageType());
        if (fn.getImageUri() != null) node.put("ImageUri", fn.getImageUri());
        boolean hasCommand = fn.getImageConfigCommand() != null && !fn.getImageConfigCommand().isEmpty();
        boolean hasEntryPoint = fn.getImageConfigEntryPoint() != null && !fn.getImageConfigEntryPoint().isEmpty();
        boolean hasWorkingDirectory = fn.getImageConfigWorkingDirectory() != null
                && !fn.getImageConfigWorkingDirectory().isBlank();
        // AWS omits ImageConfigResponse when no override is set; an empty one reads as drift in Terraform.
        if ("Image".equals(fn.getPackageType()) && (hasCommand || hasEntryPoint || hasWorkingDirectory)) {
            ObjectNode imageConfig = node.putObject("ImageConfigResponse").putObject("ImageConfig");
            if (hasCommand) {
                ArrayNode cmdNode = imageConfig.putArray("Command");
                fn.getImageConfigCommand().forEach(cmdNode::add);
            }
            if (hasEntryPoint) {
                ArrayNode epNode = imageConfig.putArray("EntryPoint");
                fn.getImageConfigEntryPoint().forEach(epNode::add);
            }
            if (hasWorkingDirectory) {
                imageConfig.put("WorkingDirectory", fn.getImageConfigWorkingDirectory());
            }
        }
        node.put("LastModified", DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSZ")
                .format(Instant.ofEpochMilli(fn.getLastModified()).atOffset(ZoneOffset.UTC)));
        node.put("RevisionId", fn.getRevisionId());
        node.put("Version", fn.getVersion());
        node.put("LastUpdateStatus", lambdaService.lastUpdateStatus(fn));
        String lastUpdateStatusReason = lambdaService.lastUpdateStatusReason(fn);
        if (lastUpdateStatusReason != null) {
            node.put("LastUpdateStatusReason", lastUpdateStatusReason);
        }

        // Architectures — always present; default x86_64
        ArrayNode archNode = node.putArray("Architectures");
        List<String> archs = fn.getArchitectures();
        (archs != null && !archs.isEmpty() ? archs : List.of("x86_64")).forEach(archNode::add);

        // EphemeralStorage — always present; AWS default 512 MB
        node.putObject("EphemeralStorage").put("Size", fn.getEphemeralStorageSize());

        // TracingConfig — always present
        node.putObject("TracingConfig")
                .put("Mode", fn.getTracingMode() != null ? fn.getTracingMode() : "PassThrough");

        // DeadLetterConfig — only when set
        if (fn.getDeadLetterTargetArn() != null) {
            node.putObject("DeadLetterConfig").put("TargetArn", fn.getDeadLetterTargetArn());
        }

        // Layers — only when non-empty
        if (fn.getLayers() != null && !fn.getLayers().isEmpty()) {
            ArrayNode layersNode = node.putArray("Layers");
            fn.getLayers().forEach(arn -> layersNode.addObject().put("Arn", arn));
        }

        // KMSKeyArn — only when set
        if (fn.getKmsKeyArn() != null) {
            node.put("KMSKeyArn", fn.getKmsKeyArn());
        }

        if (fn.getFileSystemConfigs() != null && !fn.getFileSystemConfigs().isEmpty()) {
            ArrayNode fileSystems = node.putArray("FileSystemConfigs");
            fn.getFileSystemConfigs().forEach(fileSystem -> fileSystems.addObject()
                    .put("Arn", fileSystem.getArn())
                    .put("LocalMountPath", fileSystem.getLocalMountPath()));
        }

        // Environment — omitted entirely when no variables are set, as AWS does. An empty
        // object is not the same answer as absence: the Terraform provider reads one back as
        // an `environment {}` block in state, so a function declared without variables plans a
        // removal on every run. Same rule as Layers, KMSKeyArn and VpcConfig above.
        if (fn.getEnvironment() != null && !fn.getEnvironment().isEmpty()) {
            ObjectNode vars = node.putObject("Environment").putObject("Variables");
            fn.getEnvironment().forEach(vars::put);
        }

        putVpcConfig(node, fn);
        putSnapStart(node, fn);
        putLoggingConfig(node, fn);
        putRuntimeVersionConfig(node, fn);
        putDurableConfig(node, fn);

        @SuppressWarnings("unchecked")
        Map<String, Object> result = objectMapper.convertValue(node, Map.class);
        return result;
    }

    /** Only durable functions carry a DurableConfig; AWS omits the member for every other function. */
    private void putDurableConfig(ObjectNode node, LambdaFunction fn) {
        if (!fn.isDurable()) {
            return;
        }
        ObjectNode durable = node.putObject("DurableConfig");
        durable.put("ExecutionTimeout", fn.getDurableExecutionTimeout());
        durable.put("RetentionPeriodInDays", fn.getDurableRetentionPeriodInDays());
        if (fn.getDurableKmsKeyArn() != null) {
            durable.put("KMSKeyArn", fn.getDurableKmsKeyArn());
        }
    }

    /**
     * VpcConfigResponse, not VpcConfig: the response shape adds VpcId, which the request shape
     * has no member for. Emitted only while the function is actually attached to a VPC — AWS
     * omits the block entirely once the last subnet and security group are removed.
     */
    private void putVpcConfig(ObjectNode node, LambdaFunction fn) {
        Map<String, Object> vpcConfig = fn.getVpcConfig();
        List<String> subnetIds = stringList(vpcConfig, "SubnetIds");
        List<String> securityGroupIds = stringList(vpcConfig, "SecurityGroupIds");
        if (subnetIds.isEmpty() && securityGroupIds.isEmpty()) {
            return;
        }
        ObjectNode vpcNode = node.putObject("VpcConfig");
        ArrayNode subnetNode = vpcNode.putArray("SubnetIds");
        subnetIds.forEach(subnetNode::add);
        ArrayNode securityGroupNode = vpcNode.putArray("SecurityGroupIds");
        securityGroupIds.forEach(securityGroupNode::add);
        if (fn.getVpcId() != null) {
            vpcNode.put("VpcId", fn.getVpcId());
        }
        vpcNode.put("Ipv6AllowedForDualStack",
                Boolean.TRUE.equals(vpcConfig.get("Ipv6AllowedForDualStack")));
    }

    /**
     * SnapStartResponse, not SnapStart: the response adds OptimizationStatus, which the request
     * shape has no member for. AWS only reports {@code On} for a published version whose snapshot
     * has been optimized; {@code $LATEST} is always {@code Off} even with ApplyOn set.
     */
    private void putSnapStart(ObjectNode node, LambdaFunction fn) {
        String applyOn = fn.getSnapStartApplyOn() != null ? fn.getSnapStartApplyOn() : "None";
        boolean optimized = "PublishedVersions".equals(applyOn) && !"$LATEST".equals(fn.getVersion());
        node.putObject("SnapStart")
                .put("ApplyOn", applyOn)
                .put("OptimizationStatus", optimized ? "On" : "Off");
    }

    /**
     * Always present, as on AWS: an unset LoggingConfig still reads back as Text plus the default
     * {@code /aws/lambda/<name>} log group. The two log levels are JSON-format-only.
     */
    private void putLoggingConfig(ObjectNode node, LambdaFunction fn) {
        String logFormat = fn.getLogFormat() != null ? fn.getLogFormat() : "Text";
        ObjectNode logging = node.putObject("LoggingConfig");
        logging.put("LogFormat", logFormat);
        if ("JSON".equals(logFormat)) {
            logging.put("ApplicationLogLevel", fn.applicationLogLevelOrDefault());
            logging.put("SystemLogLevel",
                    fn.getSystemLogLevel() != null ? fn.getSystemLogLevel() : "INFO");
        }
        logging.put("LogGroup", LambdaLogDestinations.logGroup(fn));
    }

    /** Managed-runtime only: AWS omits it for container images, which pin their own runtime. */
    private void putRuntimeVersionConfig(ObjectNode node, LambdaFunction fn) {
        if ("Image".equals(fn.getPackageType()) || fn.getRuntime() == null || fn.getRuntime().isBlank()) {
            return;
        }
        node.putObject("RuntimeVersionConfig")
                .put("RuntimeVersionArn", runtimeVersionArn(fn));
    }

    private String runtimeVersionArn(LambdaFunction fn) {
        String region = regionResolver.regionOf(fn.getFunctionArn());
        return AwsArnUtils.Arn.of("lambda", region, "", "runtime:" + runtimeVersionId(fn.getRuntime())).toString();
    }

    /**
     * AWS identifies a runtime version by a 64-hex digest. Derived from the runtime name so the
     * same runtime keeps the same id across restarts — a value that churned would show up as a
     * perpetual diff in anything that records it.
     */
    private static String runtimeVersionId(String runtime) {
        return Digests.sha256Hex(runtime);
    }

    private static List<String> stringList(Map<String, Object> config, String key) {
        if (config == null || !(config.get(key) instanceof List<?> values)) {
            return List.of();
        }
        return values.stream().filter(Objects::nonNull).map(Object::toString).toList();
    }
}

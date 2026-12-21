package io.floci.aws.core.common;

import com.google.gson.JsonParseException;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.dynamodb.DynamoDbRequestShapes;
import io.floci.aws.services.dynamodb.DynamoDbStreamsJsonHandler;
import io.floci.aws.services.eventbridgev2.EventBridgeV2Handler;
import io.floci.aws.services.kinesis.KinesisJsonHandler;
import io.floci.aws.services.marketplace.MarketplaceEntitlementController;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.stepfunctions.StepFunctionsJsonHandler;
import io.floci.aws.services.translate.TranslateJsonHandler;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.DecimalNode;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.dataformat.cbor.CBORGenerator;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.GZIPInputStream;

/**
 * Generic dispatcher for all AWS services that use the application/cbor protocol,
 * via either smithy-rpc-v2-cbor path routing or the legacy X-Amz-Target header.
 * <p>
 * RPC v2 requests reuse the target-routed JSON service dispatchers. Existing CBOR-only services
 * and legacy X-Amz-Target routes retain their format-specific handlers.
 * <p>
 * Requests run on virtual threads, as in {@link AwsJsonController}, so a ReceiveMessage or
 * GetActivityTask long poll does not hold one of the shared request workers while it waits.
 */
@Path("/")
public class AwsJsonCborController {

    private static final Logger LOG = Logger.getLogger(AwsJsonCborController.class);
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    private static final RpcV2CborCodec RPC_CODEC = RpcV2CborCodec.load();
    private static final String GENERIC_CBOR_MEDIA_TYPE = "application/cbor";
    private static final String EVENT_STREAM_MEDIA_TYPE = "application/vnd.amazon.eventstream";
    private static final String AWS_CBOR_1_1_MEDIA_TYPE = "application/x-amz-cbor-1.1";

    /** The RPC v2 path parameters {@link IamEnforcementFilter} authorizes, as this endpoint dispatches them. */
    static final String RPC_V2_SERVICE_PARAMETER = "serviceId";
    static final String RPC_V2_OPERATION_PARAMETER = "operation";

    private final ObjectMapper objectMapper;
    private final ResolvedServiceCatalog catalog;
    private final RegionResolver regionResolver;
    private final AwsJsonController jsonController;
    private final AwsJson11Controller json11Controller;
    private final DynamoDbJsonHandler dynamoDbJsonHandler;
    private final DynamoDbStreamsJsonHandler dynamoDbStreamsJsonHandler;
    private final SqsJsonHandler sqsJsonHandler;
    private final SnsJsonHandler snsJsonHandler;
    private final KinesisJsonHandler kinesisJsonHandler;
    private final StepFunctionsJsonHandler sfnJsonHandler;
    private final CloudWatchMetricsJsonHandler cloudWatchMetricsJsonHandler;
    private final MarketplaceEntitlementController marketplaceEntitlementController;
    private final EventBridgeV2Handler eventBridgeV2Handler;
    private final TranslateJsonHandler translateJsonHandler;

    @Inject
    public AwsJsonCborController(ObjectMapper objectMapper, ResolvedServiceCatalog catalog,
                                 RegionResolver regionResolver,
                                 DynamoDbJsonHandler dynamoDbJsonHandler,
                                 DynamoDbStreamsJsonHandler dynamoDbStreamsJsonHandler,
                                 SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                                 KinesisJsonHandler kinesisJsonHandler,
                                 StepFunctionsJsonHandler sfnJsonHandler,
                                 CloudWatchMetricsJsonHandler cloudWatchMetricsJsonHandler,
                                 MarketplaceEntitlementController marketplaceEntitlementController,
                                 EventBridgeV2Handler eventBridgeV2Handler,
                                 TranslateJsonHandler translateJsonHandler,
                                 AwsJsonController jsonController, AwsJson11Controller json11Controller) {
        this.objectMapper = objectMapper;
        this.catalog = catalog;
        this.regionResolver = regionResolver;
        this.jsonController = jsonController;
        this.json11Controller = json11Controller;
        this.dynamoDbJsonHandler = dynamoDbJsonHandler;
        this.dynamoDbStreamsJsonHandler = dynamoDbStreamsJsonHandler;
        this.sqsJsonHandler = sqsJsonHandler;
        this.snsJsonHandler = snsJsonHandler;
        this.kinesisJsonHandler = kinesisJsonHandler;
        this.sfnJsonHandler = sfnJsonHandler;
        this.cloudWatchMetricsJsonHandler = cloudWatchMetricsJsonHandler;
        this.marketplaceEntitlementController = marketplaceEntitlementController;
        this.eventBridgeV2Handler = eventBridgeV2Handler;
        this.translateJsonHandler = translateJsonHandler;
    }


    /**
     * Serializes a JsonNode to CBOR bytes for the smithy-rpc-v2-cbor protocol, encoding
     * timestamp shapes with CBOR tag 1 as plain epoch seconds (RFC 8949 section 3.4.2,
     * unmodified) — this protocol uses RFC 8949's own native tag(1) convention, unlike
     * the older, separate {@code application/x-amz-cbor-1.1} dialect (see
     * {@link #nodeToLegacyCbor}), which encodes tag(1) as epoch milliseconds instead.
     * These are two genuinely different wire conventions sharing the same CBOR tag
     * mechanism, not one protocol with an inconsistency — see floci-io/floci#2368's
     * resolution for the investigation that distinguished them (CloudWatch Metrics, on
     * this protocol, needs the value unscaled; Kinesis, on the legacy dialect, needs it
     * scaled to milliseconds).
     * <p>
     * Package-private so the timestamp-tagging behaviour can be unit-tested directly
     * without booting Quarkus.
     */
    static byte[] nodeToSmithyCbor(JsonNode node) throws Exception {
        return nodeToSmithyCbor(node, Set.of());
    }

    /**
     * As {@link #nodeToSmithyCbor(JsonNode)}, also tagging the members named, wherever they appear, as timestamps:
     * a service whose model names its timestamps otherwise than {@link #isTimestampField} expects declares them.
     */
    static byte[] nodeToSmithyCbor(JsonNode node, Set<String> timestampMembers) throws Exception {
        return writeCbor(node, false, timestampMembers);
    }

    /**
     * Serializes a JsonNode to CBOR bytes for the legacy {@code application/x-amz-cbor-1.1}
     * dialect (routed through {@link #handleCborRequest}) — encodes timestamp shapes as
     * CBOR tag(1) epoch <em>milliseconds</em>, AWS's convention for this specific,
     * pre-Smithy dialect. See {@link #nodeToSmithyCbor} for how this differs from the
     * newer smithy-rpc-v2-cbor protocol, and {@link #writeCborTimestamp} for why.
     */
    static byte[] nodeToLegacyCbor(JsonNode node) throws Exception {
        return writeCbor(node, true, Set.of());
    }

    private static byte[] writeCbor(JsonNode node, boolean legacyDialect, Set<String> timestampMembers)
            throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (CBORGenerator gen = (CBORGenerator) CBOR_MAPPER.createGenerator(out)) {
            writeNodeToCbor(gen, node, false, legacyDialect, timestampMembers);
        }
        return out.toByteArray();
    }

    /**
     * Recursively writes a JsonNode to CBOR. The {@code numberIsTimestamp} flag carries
     * timestamp context down the tree (this serializer is schema-less, so it cannot look
     * up the Smithy shape): when set and the node is a number, it is emitted as a CBOR
     * tag(1) timestamp. The flag is set by {@link #isTimestampField(String)} for matching
     * object fields and is propagated into array elements, so both scalar timestamps and
     * elements of timestamp lists are tagged. {@code legacyDialect} selects which of the
     * two wire conventions tag(1) uses - see {@link #nodeToSmithyCbor}/{@link #nodeToLegacyCbor}.
     * {@code timestampMembers} are field names tagged besides those the heuristic matches.
     */
    private static void writeNodeToCbor(CBORGenerator gen, JsonNode node, boolean numberIsTimestamp,
            boolean legacyDialect, Set<String> timestampMembers) throws Exception {
        if (node.isObject()) {
            gen.writeStartObject();
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                gen.writeName(entry.getKey());
                boolean timestamp = isTimestampField(entry.getKey()) || timestampMembers.contains(entry.getKey());
                writeNodeToCbor(gen, entry.getValue(), timestamp, legacyDialect, timestampMembers);
            }
            gen.writeEndObject();
        } else if (node.isArray()) {
            gen.writeStartArray();
            for (JsonNode item : node) {
                // Propagate the timestamp context so every element of a timestamp list
                // (e.g. CloudWatch GetMetricData MetricDataResults[].Timestamps) is tagged.
                writeNodeToCbor(gen, item, numberIsTimestamp, legacyDialect, timestampMembers);
            }
            gen.writeEndArray();
        } else if (numberIsTimestamp && node.isNumber()) {
            writeCborTimestamp(gen, node, legacyDialect);
        } else if (node.isBinary()) {
            // A blob member (e.g. Translate's TranslatedDocument.Content) is a CBOR byte
            // string on the wire, never base64 text.
            gen.writeBinary(node.binaryValue());
        } else if (node.isString()) {
            gen.writeString(node.stringValue(null));
        } else if (node.isDouble() || node.isFloat()) {
            gen.writeNumber(node.doubleValue());
        } else if (node.isLong() || node.isInt()) {
            gen.writeNumber(JsonNodes.longValue(node));
        } else if (node.isBoolean()) {
            gen.writeBoolean(node.booleanValue());
        } else if (node.isNull() || node.isMissingNode()) {
            gen.writeNull();
        } else {
            gen.writeString(JsonNodes.asText(node));
        }
    }

    /**
     * Name-based heuristic for detecting timestamp shapes. Since this serializer is
     * schema-less it cannot consult the Smithy model, so it matches field names by their
     * conventional suffix: AWS timestamp members end in {@code "Timestamp"} (e.g.
     * GetMetricStatistics' scalar {@code Timestamp}, or alarm fields such as
     * {@code StateUpdatedTimestamp}), and list-of-timestamp members end in
     * {@code "Timestamps"} (e.g. CloudWatch GetMetricData's
     * {@code MetricDataResults[].Timestamps}). The flag is propagated into array elements,
     * so both scalar timestamps and timestamp lists are tagged.
     * <p>
     * This is a pragmatic heuristic; a shape carrying a differently-named time value would
     * need to be driven from the Smithy model instead.
     */
    private static boolean isTimestampField(String fieldName) {
        return fieldName.endsWith("Timestamp") || fieldName.endsWith("Timestamps");
    }

    /**
     * Writes a numeric node as a CBOR tag(1) timestamp. On the legacy
     * {@code application/x-amz-cbor-1.1} dialect, converts from this codebase's internal
     * convention (fractional epoch seconds, matching the plain-JSON protocol) to epoch
     * milliseconds - AWS's convention for tag(1) on that specific, pre-Smithy dialect.
     * See floci-io/floci#2368: without this conversion, an unmodified AWS SDK for Java v2
     * Kinesis client (which uses this legacy dialect by default) decodes every timestamp
     * 1000x too small, and an {@code AT_TIMESTAMP} shard iterator built from a corrupted
     * request-side timestamp never matches any real record. On smithy-rpc-v2-cbor,
     * RFC 8949's own tag(1) convention (plain epoch seconds) already applies unmodified -
     * no conversion needed, or correct, there.
     * <p>
     * {@code BigDecimal} (not double arithmetic) preserves millisecond precision exactly
     * and avoids reintroducing the same class of float-precision defect fixed on the
     * read side of this exact value by #2173/#2359 — {@link JsonNode#decimalValue()}
     * already handles both integral and floating-point nodes correctly.
     */
    private static void writeCborTimestamp(CBORGenerator gen, JsonNode node, boolean legacyDialect) throws Exception {
        gen.writeTag(1);
        if (!legacyDialect) {
            if (node.isIntegralNumber()) {
                gen.writeNumber(JsonNodes.longValue(node));
            } else {
                gen.writeNumber(JsonNodes.doubleValue(node));
            }
            return;
        }
        BigDecimal epochSeconds = JsonNodes.decimalValue(node);
        long epochMillis = epochSeconds.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValueExact();
        gen.writeNumber(epochMillis);
    }

    /**
     * Converts every timestamp-shaped field's value in a CBOR request/response decoded
     * off the legacy {@code application/x-amz-cbor-1.1} dialect from epoch milliseconds
     * (that dialect's tag(1) wire representation) back to this codebase's internal
     * convention of fractional epoch seconds — the inverse of {@link #writeCborTimestamp}
     * for that same dialect. See floci-io/floci#2368, and {@link #nodeToSmithyCbor} for
     * why this must NOT be applied to smithy-rpc-v2-cbor traffic (its tag(1) is already
     * plain epoch seconds, unscaled).
     * <p>
     * Jackson's CBOR module does not preserve tag information into the decoded
     * {@link JsonNode} tree ({@link #bodyToJson} uses a plain {@code readTree}), so by
     * the time a request reaches this method the CBOR tag(1) marker is already gone and
     * a decoded timestamp's raw numeric value is indistinguishable from any other number.
     * This reuses the same schema-less field-name heuristic ({@link #isTimestampField})
     * {@link #writeNodeToCbor} already relies on for the identical reason on the response
     * side, so every service handler continues to see the one convention it already
     * expects regardless of which wire protocol (legacy CBOR or plain JSON) actually
     * carried the request — no handler needs to change.
     * <p>
     * Mutates the given tree in place (both {@link ObjectNode} and {@link ArrayNode} are
     * mutable) and returns it, purely for convenient chaining at the call site.
     */
    static JsonNode normalizeLegacyCborTimestampsFromMillis(JsonNode node) {
        normalizeLegacyCborTimestampsFromMillis(node, false);
        return node;
    }

    private static void normalizeLegacyCborTimestampsFromMillis(JsonNode node, boolean isTimestamp) {
        if (node.isObject()) {
            ObjectNode object = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = object.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> entry = fields.next();
                boolean fieldIsTimestamp = isTimestampField(entry.getKey());
                JsonNode value = entry.getValue();
                if (fieldIsTimestamp && value.isNumber()) {
                    object.set(entry.getKey(), millisToSeconds(value));
                } else {
                    normalizeLegacyCborTimestampsFromMillis(value, fieldIsTimestamp);
                }
            }
        } else if (node.isArray()) {
            ArrayNode array = (ArrayNode) node;
            for (int i = 0; i < array.size(); i++) {
                JsonNode item = array.get(i);
                if (isTimestamp && item.isNumber()) {
                    array.set(i, millisToSeconds(item));
                } else {
                    normalizeLegacyCborTimestampsFromMillis(item, isTimestamp);
                }
            }
        }
    }

    /** Exact millis-to-seconds conversion (see {@link #normalizeLegacyCborTimestampsFromMillis}). */
    private static JsonNode millisToSeconds(JsonNode millisNode) {
        BigDecimal epochMillis = JsonNodes.decimalValue(millisNode);
        return DecimalNode.valueOf(epochMillis.movePointLeft(3));
    }

    /**
     * Handles AWS smithy-rpc-v2-cbor protocol requests:
     * POST /service/{serviceName}/operation/{operation} with a CBOR content type,
     * the smithy-protocol header, and no X-Amz-Target. The {serviceName} segment
     * is the Smithy service shape name — for AWS services the X-Amz-Target prefix
     * without its trailing dot (e.g. DynamoDB_20120810, GraniteServiceVersion20100801).
     */
    @POST
    @Path("service/{serviceId}/operation/{operation}")
    @Consumes({GENERIC_CBOR_MEDIA_TYPE, AWS_CBOR_1_1_MEDIA_TYPE})
    @Produces({GENERIC_CBOR_MEDIA_TYPE, AWS_CBOR_1_1_MEDIA_TYPE, EVENT_STREAM_MEDIA_TYPE})
    @RunOnVirtualThread
    public Response handleSmithyRpcV2Cbor(
            @PathParam(RPC_V2_SERVICE_PARAMETER) String serviceId,
            @PathParam(RPC_V2_OPERATION_PARAMETER) String operation,
            @Context HttpHeaders httpHeaders,
            @Context UriInfo uriInfo,
            byte[] body) {

        LOG.debugv("Smithy RPC v2 CBOR: service={0}, operation={1}", serviceId, operation);

        ServiceDescriptor service = catalog.byCborSdkServiceId(serviceId).orElse(null);
        try {
            JsonNode request = bodyToJson(httpHeaders, body);
            boolean modeled = RPC_CODEC.supports(serviceId);
            if (modeled) {
                request = RPC_CODEC.decodeRequest(serviceId, operation, request);
            }
            String region = regionResolver.resolveRegion(httpHeaders);

            Response delegated = dispatchCbor(serviceId, operation, request, region, httpHeaders, uriInfo);
            if (delegated == null) {
                return cborUnknownOperationError("Unknown service or operation: " + serviceId + "." + operation,
                        httpHeaders, service);
            }

            boolean successful = delegated.getStatus() >= 200 && delegated.getStatus() < 300;
            Response.ResponseBuilder response = Response.fromResponse(delegated)
                    .status(successful ? 200 : delegated.getStatus())
                    .header(HttpHeaders.CONTENT_LENGTH, null)
                    .header("X-Amz-Crc32", null)
                    .header("smithy-protocol", "rpc-v2-cbor");
            if (delegated.getMediaType() != null
                    && MediaType.valueOf(EVENT_STREAM_MEDIA_TYPE).isCompatible(delegated.getMediaType())
                    && delegated.getEntity() instanceof byte[] frames) {
                return response.type(EVENT_STREAM_MEDIA_TYPE)
                        .entity(RPC_CODEC.encodeEventStream(serviceId, operation, frames)).build();
            }
            if (modeled && successful && !RPC_CODEC.hasOutput(serviceId, operation)) {
                return response.entity(null).type((String) null).build();
            }
            JsonNode responseNode = responseNode(delegated.getEntity());
            byte[] cborBytes = modeled ? RPC_CODEC.encodeResponse(serviceId, operation, responseNode)
                    : nodeToSmithyCbor(responseNode, timestampMembers(serviceId));
            return response.type(responseContentType(httpHeaders)).entity(cborBytes).build();
        } catch (AwsException e) {
            return cborErrorResponse(e, "smithy-protocol", responseContentType(httpHeaders), service);
        } catch (JacksonException e) {
           return cborErrorResponse(new AwsException("SerializationException", e.getMessage(), 400),
                    "smithy-protocol", responseContentType(httpHeaders), service);
        } catch (Exception e) {
            LOG.error("Error processing Smithy CBOR request: " + serviceId + "." + operation, e);
            return Response.status(500).build();
        }
    }

    JsonNode bodyToJson(HttpHeaders httpHeaders, byte[] body) throws IOException {
        return bodyToJson(httpHeaders, body, false);
    }

    /**
     * {@code legacyDialect} selects whether a decoded numeric timestamp field is
     * interpreted as the legacy {@code application/x-amz-cbor-1.1} dialect's epoch
     * milliseconds ({@link #normalizeLegacyCborTimestampsFromMillis}) or left as-is
     * (smithy-rpc-v2-cbor's own plain epoch seconds, already correct unmodified) — see
     * {@link #nodeToSmithyCbor} for why these differ.
     */
    private JsonNode bodyToJson(HttpHeaders httpHeaders, byte[] body, boolean legacyDialect) throws IOException {
        JsonNode request;
        if (body != null && body.length > 0) {
            if( httpHeaders.getRequestHeader("Content-encoding") != null && isGZipped(httpHeaders.getRequestHeader("Content-encoding"))) {
                body = decodeBody(body);
            }
            JsonNode decoded = CBOR_MAPPER.readTree(body);
            request = legacyDialect ? normalizeLegacyCborTimestampsFromMillis(decoded) : decoded;
        } else {
            request = objectMapper.createObjectNode();
        }
        return request;
    }

    // Shared: PassedRoles reads the same body before this controller runs, and AthenaRestController reads a
    // REST-JSON body as PassedRoles did.
    public static boolean isGZipped(List<String> contentEncodingHeaders) {
        if (contentEncodingHeaders == null) {
            return false;
        }
        for (String header : contentEncodingHeaders) {
            if (header != null && header.toLowerCase(Locale.ROOT).contains("gzip")) {
                return true;
            }
        }
        return false;

    }

    /**
     * Handles AWS services that migrated to the smithy-rpc-v2-cbor protocol at root path.
     * Fallback handler for X-Amz-Target based routing with CBOR body.
     * <p>
     * Confirmed (via a real wire capture, floci-io/floci#2368) that Kinesis reaches this
     * handler using the older, separate {@code application/x-amz-cbor-1.1} dialect, whose
     * tag(1) timestamps are epoch milliseconds rather than smithy-rpc-v2-cbor's plain
     * epoch seconds — see {@link #nodeToLegacyCbor}/{@link #bodyToJson}'s {@code
     * legacyDialect} parameter, applied here for that reason. Not reconfirmed for every
     * other service dispatched below; none currently has test coverage asserting an
     * exact numeric timestamp value over this specific path.
     */
    @POST
    @Consumes({GENERIC_CBOR_MEDIA_TYPE, AWS_CBOR_1_1_MEDIA_TYPE})
    @Produces({GENERIC_CBOR_MEDIA_TYPE, AWS_CBOR_1_1_MEDIA_TYPE})
    @RunOnVirtualThread
    public Response handleCborRequest(
            @HeaderParam("X-Amz-Target") String target,
            @Context HttpHeaders httpHeaders,
            @Context UriInfo uriInfo,
            byte[] body) {

        if (target == null) {
            return cborUnknownOperationError("Missing X-Amz-Target header.", httpHeaders);
        }

        // Symmetric with the JSON 1.0/1.1 controllers: a target this controller cannot
        // dispatch is an unknown operation, not an empty 204. The 204 fallback now applies
        // only to a resolved service whose action this handler does not dispatch.
        ServiceCatalog.TargetMatch targetMatch = catalog.matchTarget(target).orElse(null);
        if (targetMatch == null || targetMatch.jsonOnly()) {
            return cborUnknownOperationError("Unknown operation: " + target, httpHeaders);
        }

        String serviceKey = targetMatch.descriptor().externalKey();
        String action = targetMatch.action();
        LOG.debugv("{0} CBOR action: {1}", serviceKey, action);

        try {
            JsonNode request = bodyToJson(httpHeaders, body, true);
            String region = regionResolver.resolveRegion(httpHeaders);

            Response delegated = switch (serviceKey) {
                case "dynamodb" -> {
                    if (targetMatch.prefix().startsWith("DynamoDBStreams_")) {
                        yield dynamoDbStreamsJsonHandler.handle(action, request, region);
                    }
                    DynamoDbRequestShapes.check(action, request);
                    yield dynamoDbJsonHandler.handle(action, request, region);
                }
                case "sqs" -> sqsJsonHandler.handle(action, request, region);
                case "sns" -> snsJsonHandler.handle(action, request, region);
                case "kinesis" -> kinesisJsonHandler.handle(action, request, region);
                case "states" -> sfnJsonHandler.handle(action, request, region,
                        AwsJson11Controller.requestAuthorization(httpHeaders, uriInfo));
                case "monitoring" -> cloudWatchMetricsJsonHandler.handle(action, request, region);
                default -> throw new AwsException("UnknownOperationException", "Unknown operation: " + target, 404);
            };
            if (delegated == null) {
                return null;
            }

            JsonNode responseNode = delegated.getEntity() instanceof JsonNode
                    ? (JsonNode) delegated.getEntity()
                    : objectMapper.valueToTree(delegated.getEntity());
            byte[] cborBytes = nodeToLegacyCbor(responseNode);
            String responseContentType = responseContentType(httpHeaders);
            return Response.status(delegated.getStatus())
                    .header("smithy-protocol", "rpc-v2-cbor")
                    .type(responseContentType)
                    .entity(cborBytes)
                    .build();
        } catch (AwsException e) {
            return cborErrorResponse(e, "smithy-protocol", responseContentType(httpHeaders));
        } catch (JacksonException e) {
            return cborErrorResponse(new AwsException("SerializationException", e.getMessage(), 400),
                    "smithy-protocol", responseContentType(httpHeaders));
        } catch (Exception e) {
            LOG.error("Error processing CBOR request: " + serviceKey + "." + action, e);
            return Response.status(500).build();
        }
    }

    public static byte[] decodeBody(byte[] compressed) {
        return decodeBody(compressed, 10 * 1024 * 1024, "PayloadTooLargeException");
    }

    static byte[] decodeBody(byte[] compressed, int maxRead, String tooLargeErrorCode) {
        int buffSize = 64 * 1024;
        byte[] buffer = new byte[buffSize]; // 10 MB limit max over all aws services, to avoid OOM. AWS services should not send more than 10 MB in a single request.
        int totalRead = 0;
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            int read;
            while ((read = gis.read(buffer)) != -1) {
                totalRead += read;
                if (totalRead > maxRead) {
                    throw new AwsException(tooLargeErrorCode, "Payload Too Large", 413);
                }
                baos.write(buffer, 0, read);
            }

            return baos.toByteArray();
        } catch (IOException e) {
            throw new AwsException("InvalidRequestException", "Failed to decode request body", 400);
        }
    }

    /**
     * Dispatches a CBOR request to the appropriate service handler by SDK service ID.
     */
    private Response dispatchCbor(String serviceId, String operation, JsonNode request, String region,
            HttpHeaders headers, UriInfo uriInfo) throws Exception {
        ServiceDescriptor descriptor = catalog.byCborSdkServiceId(serviceId).orElse(null);
        if (descriptor == null) {
            return null;
        }
        return switch (descriptor.externalKey()) {
            case "dynamodb" -> {
                if ("DynamoDB Streams".equals(serviceId) || serviceId.startsWith("DynamoDBStreams")) {
                    yield dynamoDbStreamsJsonHandler.handle(operation, request, region);
                }
                DynamoDbRequestShapes.check(operation, request);
                yield dynamoDbJsonHandler.handle(operation, request, region);
            }
            case "sqs" -> sqsJsonHandler.handle(operation, request, region);
            case "sns" -> snsJsonHandler.handle(operation, request, region);
            case "kinesis" -> kinesisJsonHandler.handle(operation, request, region);
            case "states" -> sfnJsonHandler.handle(operation, request, region,
                    AwsJson11Controller.requestAuthorization(headers, uriInfo));
            case "monitoring" -> cloudWatchMetricsJsonHandler.handle(operation, request, region);
            case "marketplace" -> descriptor.cborSdkServiceIds().contains(serviceId)
                    ? marketplaceEntitlementController.handle(operation, request, region)
                    : dispatchJson(serviceId, operation, request, region, headers, uriInfo);
            case "eventsv2" -> eventBridgeV2Handler.handle(operation, request, region,
                    AwsJson11Controller.requestAuthorization(headers, uriInfo));
            case "translate" -> translateJsonHandler.handleCbor(operation, request, region);
            default -> dispatchJson(serviceId, operation, request, region, headers, uriInfo);
        };
    }

    private Response dispatchJson(String serviceId, String operation, JsonNode request, String region,
            HttpHeaders headers, UriInfo uriInfo) throws Exception {
        ServiceCatalog.TargetMatch target = catalog.matchTarget(serviceId + "." + operation).orElse(null);
        if (target == null || target.jsonOnly() || !target.descriptor().supportsProtocol(ServiceProtocol.JSON)) {
            return null;
        }
        if (request == null || !request.isObject()) {
            throw new AwsException("SerializationException", "Request body must be a structure", 400);
        }
        String authorization = AwsJson11Controller.requestAuthorization(headers, uriInfo);
        Response response = json11Controller.dispatch(target, request, region, authorization, uriInfo.getBaseUri());
        return response != null ? response : jsonController.dispatch(target, request, region, authorization, null);
    }

    private JsonNode responseNode(Object entity) throws IOException {
        if (entity instanceof JsonNode node) {
            return node;
        }
        if (entity instanceof String json) {
            return objectMapper.readTree(json);
        }
        if (entity instanceof byte[] json) {
            return objectMapper.readTree(json);
        }
        return objectMapper.valueToTree(entity);
    }

    /** The timestamp members a service's responses carry under names {@link #isTimestampField} does not match. */
    private Set<String> timestampMembers(String serviceId) {
        return catalog.byCborSdkServiceId(serviceId)
                .filter(descriptor -> "eventsv2".equals(descriptor.externalKey()))
                .map(descriptor -> EventBridgeV2Handler.TIMESTAMP_MEMBERS)
                .orElse(Set.of());
    }

    private Response cborUnknownOperationError(String message, HttpHeaders httpHeaders) {
        return cborUnknownOperationError(message, httpHeaders, null);
    }

    private Response cborUnknownOperationError(String message, HttpHeaders httpHeaders, ServiceDescriptor service) {
        return cborErrorResponse(
                new AwsException("UnknownOperationException", message, 404),
                "smithy-protocol", responseContentType(httpHeaders), service);
    }

    private Response cborErrorResponse(AwsException e, String protocolHeader, String mediaType) {
        return cborErrorResponse(e, protocolHeader, mediaType, null);
    }

    private Response cborErrorResponse(AwsException e, String protocolHeader, String mediaType,
                                       ServiceDescriptor service) {
        return CborErrorResponses.of(e, mediaType, service);
    }

    private String responseContentType(HttpHeaders httpHeaders) {
        String requestContentType = httpHeaders.getHeaderString(AwsCborContentTypeFilter.ORIGINAL_CONTENT_TYPE_HEADER);
        if (requestContentType == null) {
            requestContentType = httpHeaders.getHeaderString("Content-Type");
        }
        if (requestContentType != null && requestContentType.contains("x-amz-cbor")) {
            return AWS_CBOR_1_1_MEDIA_TYPE;
        }
        return GENERIC_CBOR_MEDIA_TYPE;
    }
}

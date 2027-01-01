package io.floci.aws.core.common;

import io.floci.aws.services.bcmpricingcalculator.BcmPricingCalculatorJsonHandler;
import io.floci.aws.services.cloudcontrol.CloudControlJsonHandler;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsJsonHandler;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.dynamodb.DynamoDbRequestShapes;
import io.floci.aws.services.dynamodb.DynamoDbResponses;
import io.floci.aws.services.dynamodb.DynamoDbStreamsJsonHandler;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.marketplace.MarketplaceJsonHandler;
import io.floci.aws.services.networkfirewall.NetworkFirewallJsonHandler;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyJsonHandler;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.stepfunctions.StepFunctionsJsonHandler;
import io.floci.aws.services.swf.SwfJsonHandler;
import io.floci.aws.services.timestreaminfluxdb.TimestreamInfluxDbJsonHandler;
import io.floci.aws.services.verifiedpermissions.VerifiedPermissionsJsonHandler;
import io.smallrye.common.annotation.RunOnVirtualThread;
import jakarta.inject.Inject;
import jakarta.ws.rs.Consumes;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.ObjectReader;

/**
 * Generic dispatcher for all AWS services that use the application/x-amz-json-1.0 protocol.
 * Routes requests to the appropriate service handler based on the X-Amz-Target header prefix.
 * <p>
 * Currently supported services:
 * - DynamoDB (DynamoDB_20120810.*)
 * - SQS (AmazonSQS.*)
 * <p>
 * A gzip-encoded CloudWatch {@code PutMetricData} body arrives here decompressed, by
 * {@link CloudWatchGzipReaderInterceptor}.
 * <p>
 * Requests run on virtual threads: SQS ReceiveMessage and Step Functions GetActivityTask wait up
 * to 20 and 60 seconds for work, and that wait must not hold one of the shared request workers.
 */
@Path("/")
@CloudWatchGzipBody
public class AwsJsonController {

    public static final String CONTENT_TYPE_AWS_JSON_1_0 = "application/x-amz-json-1.0";
    private static final Logger LOG = Logger.getLogger(AwsJsonController.class);

    private final ObjectMapper objectMapper;
    private final ObjectReader strictBodyReader;
    private final ObjectReader decimalBodyReader;
    private final ResolvedServiceCatalog catalog;
    private final RegionResolver regionResolver;
    private final DynamoDbJsonHandler dynamoDbJsonHandler;
    private final DynamoDbStreamsJsonHandler dynamoDbStreamsJsonHandler;
    private final SqsJsonHandler sqsJsonHandler;
    private final SnsJsonHandler snsJsonHandler;
    private final StepFunctionsJsonHandler sfnJsonHandler;
    private final CloudWatchMetricsJsonHandler cloudWatchMetricsJsonHandler;
    private final CloudControlJsonHandler cloudControlJsonHandler;
    private final SwfJsonHandler swfJsonHandler;
    private final NetworkFirewallJsonHandler networkFirewallJsonHandler;
    private final PaymentCryptographyJsonHandler paymentCryptographyJsonHandler;
    private final MarketplaceJsonHandler marketplaceJsonHandler;
    private final VerifiedPermissionsJsonHandler verifiedPermissionsJsonHandler;
    private final BcmPricingCalculatorJsonHandler bcmPricingCalculatorJsonHandler;
    private final TimestreamInfluxDbJsonHandler timestreamInfluxDbJsonHandler;
    private final KmsJsonHandler kmsJsonHandler;

    @Inject
    public AwsJsonController(ObjectMapper objectMapper, ResolvedServiceCatalog catalog,
                             RegionResolver regionResolver,
                             DynamoDbJsonHandler dynamoDbJsonHandler,
                             DynamoDbStreamsJsonHandler dynamoDbStreamsJsonHandler,
                             SqsJsonHandler sqsJsonHandler, SnsJsonHandler snsJsonHandler,
                             StepFunctionsJsonHandler sfnJsonHandler,
                             CloudWatchMetricsJsonHandler cloudWatchMetricsJsonHandler,
                             CloudControlJsonHandler cloudControlJsonHandler,
                             SwfJsonHandler swfJsonHandler,
                             NetworkFirewallJsonHandler networkFirewallJsonHandler,
                             PaymentCryptographyJsonHandler paymentCryptographyJsonHandler,
                             MarketplaceJsonHandler marketplaceJsonHandler,
                             VerifiedPermissionsJsonHandler verifiedPermissionsJsonHandler,
                             BcmPricingCalculatorJsonHandler bcmPricingCalculatorJsonHandler,
                             TimestreamInfluxDbJsonHandler timestreamInfluxDbJsonHandler,
                             KmsJsonHandler kmsJsonHandler) {
        this.objectMapper = objectMapper;
        this.strictBodyReader = objectMapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
        this.decimalBodyReader = strictBodyReader.with(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
        this.catalog = catalog;
        this.regionResolver = regionResolver;
        this.dynamoDbJsonHandler = dynamoDbJsonHandler;
        this.dynamoDbStreamsJsonHandler = dynamoDbStreamsJsonHandler;
        this.sqsJsonHandler = sqsJsonHandler;
        this.snsJsonHandler = snsJsonHandler;
        this.sfnJsonHandler = sfnJsonHandler;
        this.cloudWatchMetricsJsonHandler = cloudWatchMetricsJsonHandler;
        this.cloudControlJsonHandler = cloudControlJsonHandler;
        this.swfJsonHandler = swfJsonHandler;
        this.networkFirewallJsonHandler = networkFirewallJsonHandler;
        this.paymentCryptographyJsonHandler = paymentCryptographyJsonHandler;
        this.marketplaceJsonHandler = marketplaceJsonHandler;
        this.verifiedPermissionsJsonHandler = verifiedPermissionsJsonHandler;
        this.bcmPricingCalculatorJsonHandler = bcmPricingCalculatorJsonHandler;
        this.timestreamInfluxDbJsonHandler = timestreamInfluxDbJsonHandler;
        this.kmsJsonHandler = kmsJsonHandler;
    }

    /**
     * Accept plain JSON only for catalog descriptors declaring that format.
     * Keep the wire headers intact and delegate to the same JSON handler.
     */
    @POST
    @Consumes("application/json")
    @Produces(MediaTypes.APPLICATION_JSON_UTF8)
    @RunOnVirtualThread
    public Response handlePlainJsonRequest(
            @HeaderParam("X-Amz-Target") String target,
            @Context HttpHeaders httpHeaders,
            @Context UriInfo uriInfo,
            String body) {
        if (target == null) {
            return JsonErrorResponseUtils.createMissingTargetErrorResponse();
        }
        if (catalog.matchPlainJsonTarget(target).isEmpty()) {
            return JsonErrorResponseUtils.createUnknownOperationErrorResponse(target);
        }
        return Response.fromResponse(handleJsonRequest(target, httpHeaders, uriInfo, body))
                .type("application/json")
                .build();
    }

    @POST
    @Consumes(CONTENT_TYPE_AWS_JSON_1_0)
    @Produces(CONTENT_TYPE_AWS_JSON_1_0)
    @RunOnVirtualThread
    public Response handleJsonRequest(
            @HeaderParam("X-Amz-Target") String target,
            @Context HttpHeaders httpHeaders,
            @Context UriInfo uriInfo,
            String body) {

        if (target == null) {
            return JsonErrorResponseUtils.createMissingTargetErrorResponse();
        }

        ServiceCatalog.TargetMatch targetMatch = catalog.matchTarget(target).orElse(null);
        if (targetMatch == null) {
            return JsonErrorResponseUtils.createUnknownOperationErrorResponse(target);
        }

        String serviceKey = targetMatch.descriptor().externalKey();
        String action = targetMatch.action();
        LOG.debugv("{0} JSON action: {1}", serviceKey, action);

        // DynamoDB drops the fraction of an integer member, which a double could round up first.
        ObjectReader bodyReader = "DynamoDB_20120810.".equals(targetMatch.prefix()) ? decimalBodyReader : strictBodyReader;
        JsonNode request;
        try {
            // No payload is how an operation without input goes over the wire, so it reads as {}.
            request = body == null || body.isBlank()
                    ? objectMapper.createObjectNode()
                    : bodyReader.readTree(body);
        } catch (JacksonException e) {
            return JsonErrorResponseUtils.createSerializationErrorResponse();
        }
        // Input is always a structure: a bare null, array or scalar parses but is still a
        // client serialization error rather than something every handler must guard against.
        if (!request.isObject()) {
            return JsonErrorResponseUtils.createSerializationErrorResponse();
        }

        Response response;
        try {
            String region = regionResolver.resolveRegion(httpHeaders);

            response = dispatch(targetMatch, request, region, AwsJson11Controller.requestAuthorization(httpHeaders,
                    uriInfo), body);
            // catalog.matchTarget is protocol-agnostic: a JSON 1.1 target
            // (e.g. AmazonSSM.*) can match here under @Consumes json-1.0.
            // Return the AWS-style unknown-operation error rather than null.
            if (response == null) {
                return JsonErrorResponseUtils.createUnknownOperationErrorResponse(target);
            }
        } catch (AwsException e) {
            response = JsonErrorResponseUtils.createErrorResponse(e);
        } catch (Exception e) {
            LOG.error("Error processing " + serviceKey + " JSON request", e);
            response = JsonErrorResponseUtils.createErrorResponse(e);
        }

        // Real AWS DynamoDB attaches X-Amz-Crc32 to every response. The Go SDK DynamoDB
        // client verifies this header on body Close() and logs "failed to close HTTP
        // response body" when the header is missing — attach it here at the JSON protocol
        // boundary so other callers of DynamoDbJsonHandler (CBOR, API Gateway proxy,
        // Step Functions tasks) keep their original ObjectNode entity.
        if ("dynamodb".equals(serviceKey)) {
            if (targetMatch.jsonOnly()) {
                response = DynamoDbResponses.withLegacyErrorNamespace(response, objectMapper);
            }
            return DynamoDbResponses.withCrc32(response, objectMapper);
        }
        if ("sqs".equals(serviceKey) && response.getEntity() != null
                && !(response.getEntity() instanceof byte[])) {
            byte[] bodyBytes = JsonResponseBytes.serializeOrNull(response.getEntity(), objectMapper,
                    LOG, "Failed to serialize SQS JSON response");
            if (bodyBytes == null) {
                return response;
            }
            return Response.fromResponse(response)
                    .entity(bodyBytes)
                    .type(CONTENT_TYPE_AWS_JSON_1_0)
                    .build();
        }
        return response;
    }
    /**
     * Dispatches an already-decoded request before HTTP-specific response encoding. {@code authorization} is the
     * caller's credential, for a handler authorizing the caller on a second resource.
     */
    Response dispatch(ServiceCatalog.TargetMatch targetMatch, JsonNode request, String region, String authorization,
                      String body) throws Exception {
        String serviceKey = targetMatch.descriptor().externalKey();
        String action = targetMatch.action();
        return switch (serviceKey) {
            case "dynamodb" -> {
                if (targetMatch.prefix().startsWith("DynamoDBStreams_")) {
                    yield dynamoDbStreamsJsonHandler.handle(action, request, region);
                }
                if (targetMatch.jsonOnly()) {
                    yield dynamoDbJsonHandler.handleLegacy(action, request, region);
                }
                DynamoDbRequestShapes.check(action, request, body);
                yield dynamoDbJsonHandler.handleCallerRequest(action, request, region);
            }
            case "sqs" -> sqsJsonHandler.handle(action, request, region);
            case "sns" -> snsJsonHandler.handle(action, request, region);
            case "states" -> sfnJsonHandler.handle(action, request, region, authorization);
            case "swf" -> swfJsonHandler.handle(action, request, region);
            case "monitoring" -> targetMatch.jsonOnly()
                    ? cloudWatchMetricsJsonHandler.handleLegacy(action, request, region)
                    : cloudWatchMetricsJsonHandler.handle(action, request, region);
            case "cloudcontrol" -> cloudControlJsonHandler.handle(
                                    action, request, region, regionResolver.getAccountId());
            case "network-firewall" -> networkFirewallJsonHandler.handle(
                    action, request, region, regionResolver.getAccountId());
            // The control plane of Payment Cryptography is an awsJson 1.0 service: the
            // AWS SDK sends application/x-amz-json-1.0 and targets
            // PaymentCryptographyControlPlane.<Operation>.
            case "paymentcryptography" -> paymentCryptographyJsonHandler.handle(action, request, region);
            case "marketplace" -> marketplaceJsonHandler.handle(action, request, region);
            case "verifiedpermissions" -> verifiedPermissionsJsonHandler.handle(action, request, region);
            case "bcm-pricing-calculator" -> bcmPricingCalculatorJsonHandler.handle(action, request, region);
            case "timestream-influxdb" -> timestreamInfluxDbJsonHandler.handle(action, request, region);
            case "kms" -> kmsJsonHandler.handle(action, request, region);
            default -> null;
        };
    }

}

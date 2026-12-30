package io.floci.aws.services.s3vectors;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRestJsonErrorHeaderFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.RoutedResource;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RequestBodyReader;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.annotation.Priority;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.Priorities;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerRequestFilter;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ContainerResponseFilter;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Optional;
import java.util.Set;

/**
 * Records each request to a vector bucket that logs, or to one of its indexes, in the bucket's server access log
 * ({@link S3VectorsAccessLogs}), a request IAM refuses included. As the S3 User Guide's "Requests that aren't logged"
 * has it, a request that creates, lists or deletes vector buckets is not recorded, nor is one that fails
 * authentication or input validation, or whose vector bucket can't be told.
 */
@Provider
@ApplicationScoped
// After AwsRequestIdFilter, at the default priority, has set the request IDs this reads: response filters run from the
// highest priority down. As a request filter it runs before IAM, so a refused request still has its start time.
@Priority(Priorities.USER - 100)
public class S3VectorsAccessLogFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(S3VectorsAccessLogFilter.class);
    private static final String STARTED = S3VectorsAccessLogFilter.class.getName() + ".started";
    private static final String SERVICE = "s3vectors";
    private static final Set<String> UNLOGGED_OPERATIONS =
            Set.of("CreateVectorBucket", "ListVectorBuckets", "DeleteVectorBucket");
    private static final Set<String> VALIDATION_ERRORS = Set.of("ValidationException", "SerializationException");
    private static final String ACCESS_DENIED = "AccessDeniedException";

    /** A request to a bucket that logs, as it arrived. */
    private record Started(long nanos, Instant time, S3VectorsAccessLogs.Source source, String operation,
                           String indexName, S3VectorsAccessLogRecord.Query query) {
    }

    /** The log of the bucket a request names, the index it names, null for none, and what its body asks a query. */
    private record Named(S3VectorsAccessLogs.Source source, String indexName, S3VectorsAccessLogRecord.Query query) {
    }

    private final S3VectorsAccessLogs logs;
    private final RegionResolver regionResolver;
    private final AccountResolver accountResolver;
    private final IamService iamService;
    private final CurrentVertxRequest currentVertxRequest;
    private final EmulatorConfig config;
    private final ObjectMapper objectMapper;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3VectorsAccessLogFilter(S3VectorsAccessLogs logs, RegionResolver regionResolver,
                                    AccountResolver accountResolver, IamService iamService,
                                    CurrentVertxRequest currentVertxRequest, EmulatorConfig config,
                                    ObjectMapper objectMapper, @Context ResourceInfo resourceInfo) {
        this.logs = logs;
        this.regionResolver = regionResolver;
        this.accountResolver = accountResolver;
        this.iamService = iamService;
        this.currentVertxRequest = currentVertxRequest;
        this.config = config;
        this.objectMapper = objectMapper;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        if (!config.services().s3vectors().serverAccessLogsEnabled() || !servesVectors(request)) {
            return;
        }
        long nanos = System.nanoTime();
        Instant time = Instant.now();
        try {
            String region = regionResolver.getRegion();
            String operation = IamActionRegistry.routeOperation(SERVICE, request).orElse(null);
            if (operation == null || UNLOGGED_OPERATIONS.contains(operation)) {
                return;
            }
            String tagged = request.getUriInfo().getPathParameters().getFirst("arn");
            Optional<Named> named = tagged != null ? ofArn(tagged, region) : ofBody(request, region);
            named.ifPresent(found -> request.setProperty(STARTED, new Started(nanos, time, found.source(), operation,
                    found.indexName(), "QueryVectors".equals(operation) ? found.query() : null)));
        } catch (AwsException | IllegalArgumentException | JacksonException e) {
            // An ARN or a body the service refuses too, as invalid input, which is not logged.
            LOG.debugv(e, "No server access log record for a request S3 Vectors cannot read");
        }
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (!(request.getProperty(STARTED) instanceof Started started)) {
            return;
        }
        int status = response.getStatus();
        String errorCode = status >= 300
                ? AwsRestJsonErrorHeaderFilter.errorType(response.getEntity()).orElse(null) : null;
        if (!logged(status, errorCode)) {
            return;
        }
        long turnaround = millisSince(started.nanos());
        RoutingContext routing = currentVertxRequest.getCurrent();
        HttpServerRequest http = routing == null ? null : routing.request();
        String authorization = request.getHeaderString("Authorization");
        boolean signed = authorization != null && !authorization.isBlank();
        String bucketArn = started.source().bucketArn();
        boolean noIndex = started.indexName() == null || ("CreateIndex".equals(started.operation()) && status >= 300);
        S3VectorsAccessLogRecord record = new S3VectorsAccessLogRecord(bucketArn,
                started.source().log().sourceBucket(),
                noIndex ? null : bucketArn + S3VectorsService.INDEX_SEGMENT + started.indexName(), started.indexName(),
                started.time(), http == null ? null : RequestSourceAddress.of(http),
                signed ? requester(authorization) : null, response.getHeaderString("x-amz-request-id"),
                started.operation(), status, errorCode, 0, turnaround, turnaround, request.getHeaderString("Referer"),
                request.getHeaderString("User-Agent"),
                signed && authorization.startsWith("AWS4-") ? "SigV4" : null, signed ? "AuthHeader" : null,
                request.getHeaderString("Host"),
                http != null && http.isSSL() && http.sslSession() != null ? http.sslSession().getProtocol() : null,
                started.query());
        if (routing == null) {
            logs.record(started.source(), record);
            return;
        }
        // The body is not written yet, so its size and the total time are known only once the response has ended.
        routing.addEndHandler(ended -> logs.record(started.source(),
                record.sent(routing.response().bytesWritten(), millisSince(started.nanos()))));
    }

    private boolean servesVectors(ContainerRequestContext request) {
        return S3VectorsController.class.equals(RoutedResource.resourceClass(resourceInfo))
                || SigV4CredentialScope.serviceName(request.getHeaderString("Authorization"))
                        .filter(SERVICE::equals).isPresent();
    }

    /** Whether a response is of a request the log records: not one that failed validation or authentication. */
    private static boolean logged(int status, String errorCode) {
        if (status == 401 || (status == 403 && !ACCESS_DENIED.equals(errorCode))) {
            return false;
        }
        return errorCode == null ? status != 400 : !VALIDATION_ERRORS.contains(errorCode);
    }

    /** What {@code arn}, a bucket's or an index's, names; empty when its bucket does not log or is not the caller's. */
    private Optional<Named> ofArn(String arn, String region) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!region.equals(parsed.region()) || !regionResolver.getAccountId().equals(parsed.accountId())) {
            return Optional.empty();
        }
        boolean index = parsed.resource().contains(S3VectorsService.INDEX_SEGMENT);
        String[] parts = S3VectorsService.arnParts(arn, index, "ValidationException");
        return ofBucket(parts[1], index ? parts[3] : null, region);
    }

    private Optional<Named> ofBucket(String bucketName, String indexName, String region) {
        return logs.sourceOf(bucketName, region).map(source -> new Named(source, indexName, null));
    }

    /**
     * What the body names, read member by member without keeping the vectors it may carry. A request names its bucket
     * once, by name or by ARN (one that does both is refused, and so not logged), so reading ends at the name of a
     * bucket that does not log.
     */
    private Optional<Named> ofBody(ContainerRequestContext request, String region) {
        Optional<Named> named = Optional.empty();
        String indexName = null;
        boolean vector = false;
        int texts = 0;
        boolean filter = false;
        boolean nextPage = false;
        try (JsonParser body = objectMapper.createParser(RequestBodyReader.buffer(request))) {
            if (body.nextToken() != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            while (body.nextToken() == JsonToken.PROPERTY_NAME) {
                String member = body.currentName();
                boolean given = body.nextToken() != JsonToken.VALUE_NULL;
                String text = text(body);
                switch (member) {
                    case "vectorBucketName", "vectorBucketArn", "indexArn" -> {
                        if (text != null) {
                            named = "vectorBucketName".equals(member) ? ofBucket(text, null, region)
                                    : ofArn(text, region);
                            if (named.isEmpty()) {
                                return named;
                            }
                        }
                    }
                    case "indexName" -> indexName = text;
                    case "queryVector" -> vector = given;
                    case "queryTexts" -> texts = elements(body);
                    case "filter" -> filter = given;
                    case "nextToken" -> nextPage = text != null;
                    default -> {
                        // The log has no field for it.
                    }
                }
                body.skipChildren();
            }
        }
        String index = indexName;
        S3VectorsAccessLogRecord.Query query = new S3VectorsAccessLogRecord.Query(vector, texts, filter, nextPage);
        return named.map(found -> new Named(found.source(), found.indexName() == null ? index : found.indexName(),
                query));
    }

    /** The string {@code body} is at, or null for a blank one and any other value. */
    private static String text(JsonParser body) {
        String value = body.currentToken() == JsonToken.VALUE_STRING ? body.getString() : null;
        return value == null || value.isBlank() ? null : value;
    }

    /** The number of elements of the array {@code body} is at, which it is read to the end of; 0 for another value. */
    private static int elements(JsonParser body) {
        int count = 0;
        if (body.currentToken() == JsonToken.START_ARRAY) {
            while (body.nextToken() != JsonToken.END_ARRAY) {
                body.skipChildren();
                count++;
            }
        }
        return count;
    }

    /**
     * The ARN of the caller: the root of the account whose ID is used as the access key, as Floci takes it, and of the
     * request's own for Floci's local {@code test} key; null for a key IAM does not hold.
     */
    private String requester(String authorization) {
        String accessKeyId = accountResolver.extractAccessKeyId(authorization);
        if (accessKeyId == null) {
            return null;
        }
        return AccountResolver.rootAccountOf(accessKeyId, regionResolver.getAccountId())
                .map(account -> AwsArnUtils.Arn.global(regionResolver.partitionForRegion(regionResolver.getRegion()),
                        "iam", account, "root").toString())
                .or(() -> iamService.resolveCallerArns(accessKeyId).map(IamService.CallerArns::callerArn))
                .orElse(null);
    }

    private static long millisSince(long nanos) {
        return (System.nanoTime() - nanos) / 1_000_000;
    }
}

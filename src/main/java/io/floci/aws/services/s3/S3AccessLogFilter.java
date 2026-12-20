package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamService;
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
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.ext.Provider;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;

/**
 * Records each request to a bucket that logs in that bucket's server access log ({@link S3AccessLogs}), under the
 * name S3 records its operation under ({@link S3AccessLogOperations}). A copy is also recorded in the log of the
 * bucket it read from, and a {@code DeleteObjects} request once for each object it deleted, as the S3 User Guide
 * describes. A request refused before it reaches the bucket, by IAM say, is recorded as answered.
 */
@Provider
@ApplicationScoped
// After AwsRequestIdFilter, at the default priority, has set the request IDs this reads: response filters run from the
// highest priority down. As a request filter it runs before IAM, so a refused request still has its start time.
@Priority(Priorities.USER - 100)
public class S3AccessLogFilter implements ContainerRequestFilter, ContainerResponseFilter {

    private static final Logger LOG = Logger.getLogger(S3AccessLogFilter.class);
    private static final String STARTED = S3AccessLogFilter.class.getName() + ".started";
    private static final String DELETED = S3AccessLogFilter.class.getName() + ".deleted";

    private record Started(long nanos, Instant time) {
    }

    private final S3Service s3Service;
    private final S3AccessLogs logs;
    private final RegionResolver regionResolver;
    private final AccountResolver accountResolver;
    private final IamService iamService;
    private final CurrentVertxRequest currentVertxRequest;
    private final EmulatorConfig config;
    private final ResourceInfo resourceInfo;

    @Inject
    public S3AccessLogFilter(S3Service s3Service, S3AccessLogs logs, RegionResolver regionResolver,
                             AccountResolver accountResolver, IamService iamService,
                             CurrentVertxRequest currentVertxRequest, EmulatorConfig config,
                             @Context ResourceInfo resourceInfo) {
        this.s3Service = s3Service;
        this.logs = logs;
        this.regionResolver = regionResolver;
        this.accountResolver = accountResolver;
        this.iamService = iamService;
        this.currentVertxRequest = currentVertxRequest;
        this.config = config;
        this.resourceInfo = resourceInfo;
    }

    @Override
    public void filter(ContainerRequestContext request) {
        if (servesBuckets()) {
            request.setProperty(STARTED, new Started(System.nanoTime(), Instant.now()));
        }
    }

    @Override
    public void filter(ContainerRequestContext request, ContainerResponseContext response) {
        if (!servesBuckets() || !config.services().s3().serverAccessLogsEnabled()) {
            return;
        }
        String bucket = request.getUriInfo().getPathParameters().getFirst("bucket");
        if (bucket == null || bucket.isEmpty()) {
            return;
        }
        try {
            Optional<S3AccessLogs.Log> log = s3Service.accessLog(bucket);
            if (log.isEmpty()) {
                return;
            }
            // The operation the request's route calls in botocore's model, which needs no signature to tell.
            String operation = IamActionRegistry.routeOperation("s3", request).orElse(null);
            Optional<String> name = S3AccessLogOperations.forOperation(operation);
            if (name.isEmpty()) {
                return;
            }
            S3AccessLogRecord record = record(request, response, log.get(), operation, name.get());
            if (S3AccessLogOperations.DELETE_OBJECTS.equals(operation)) {
                recordDeletedObjects(log.get(), record);
                return;
            }
            logs.record(log.get(), record);
            // Only a copy that succeeded certainly read its source; one refused or failed may never have reached it.
            if (S3AccessLogOperations.COPY_OBJECT.equals(operation) && response.getStatus() < 300) {
                recordCopySource(request, record);
            }
        } catch (RuntimeException e) {
            // The request is answered either way; a record that could not be made is logged, not raised.
            LOG.debugv(e, "No server access log record for a request to bucket {0}", bucket);
        }
    }

    // Through the helper a response filter reads it with: a request routing turned away can name no class.
    private boolean servesBuckets() {
        return S3SignatureFilterScope.routedToS3(resourceInfo);
    }

    /**
     * Hands the filters the objects a {@code DeleteObjects} request deleted, which a quiet answer does not list: one
     * record each goes to the bucket's log, and one {@code DeleteObject} event each to CloudTrail.
     */
    static void deletedObjects(CurrentVertxRequest currentVertxRequest, List<S3Service.DeleteResult> deleted) {
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        if (current != null) {
            current.put(DELETED, List.copyOf(deleted));
        }
    }

    private S3AccessLogRecord record(ContainerRequestContext request, ContainerResponseContext response,
                                     S3AccessLogs.Log log, String operation, String name) {
        Started started = request.getProperty(STARTED) instanceof Started value ? value : null;
        HttpServerRequest vertxRequest = vertxRequest();
        MultivaluedMap<String, String> query = request.getUriInfo().getQueryParameters();
        String authorization = request.getHeaderString("Authorization");
        boolean headerSigned = authorization != null && !authorization.isBlank();
        boolean querySigned = !headerSigned
                && (query.containsKey("X-Amz-Credential") || query.containsKey("AWSAccessKeyId"));
        int status = response.getStatus();
        return new S3AccessLogRecord(
                AwsCanonicalUserId.forAccount(log.accountId()),
                log.sourceBucket(),
                started != null ? started.time() : Instant.now(),
                vertxRequest != null ? RequestSourceAddress.of(vertxRequest) : null,
                requester(authorization, query),
                response.getHeaderString("x-amz-request-id"),
                name,
                encodedKey(request.getUriInfo().getPathParameters().getFirst("key")),
                requestLine(request, vertxRequest),
                status,
                status >= 300 ? errorCode(response.getEntity()) : null,
                "HEAD".equals(request.getMethod()) ? null : bytesSent(response),
                objectSize(request, response, operation),
                started != null ? (System.nanoTime() - started.nanos()) / 1_000_000 : null,
                request.getHeaderString("Referer"),
                request.getHeaderString("User-Agent"),
                query.getFirst("versionId"),
                response.getHeaderString("x-amz-id-2"),
                signatureVersion(headerSigned ? authorization : null, querySigned, query),
                headerSigned ? "AuthHeader" : querySigned ? "QueryString" : null,
                request.getHeaderString("Host"),
                vertxRequest != null && vertxRequest.isSSL() && vertxRequest.sslSession() != null
                        ? vertxRequest.sslSession().getProtocol() : null);
    }

    // The source of a copy, read from x-amz-copy-source as CopyObject reads it.
    private void recordCopySource(ContainerRequestContext request, S3AccessLogRecord record) {
        String header = request.getHeaderString("x-amz-copy-source");
        if (header == null || header.isBlank()) {
            return;
        }
        S3Controller.CopySourceRef source;
        try {
            source = S3Controller.parseCopySource(header);
        } catch (AwsException e) {
            LOG.debugv("No copy source in the server access log for header {0}: {1}", header, e.getMessage());
            return;
        }
        s3Service.accessLog(source.bucket()).ifPresent(log -> logs.record(log,
                record.inBucket(AwsCanonicalUserId.forAccount(log.accountId()), source.bucket(),
                        S3AccessLogOperations.COPY_OBJECT_GET, encodedKey(source.objectKey()), source.versionId())));
    }

    /** The objects the current {@code DeleteObjects} request deleted, as the controller handed them over. */
    static List<S3Service.DeleteResult> deletedObjects(CurrentVertxRequest currentVertxRequest) {
        RoutingContext current = currentVertxRequest == null ? null : currentVertxRequest.getCurrent();
        if (current == null || !(current.get(DELETED) instanceof List<?> deleted)) {
            return List.of();
        }
        List<S3Service.DeleteResult> results = new ArrayList<>();
        for (Object object : deleted) {
            if (object instanceof S3Service.DeleteResult result) {
                results.add(result);
            }
        }
        return results;
    }

    // One record for each object the request deleted.
    private void recordDeletedObjects(S3AccessLogs.Log log, S3AccessLogRecord record) {
        for (S3Service.DeleteResult result : deletedObjects(currentVertxRequest)) {
            logs.record(log, record.forObject(S3AccessLogOperations.BATCH_DELETE_OBJECT,
                    encodedKey(result.key()), result.versionId()));
        }
    }

    // A key as a request path carries it: URL-encoded, its slashes kept.
    private static String encodedKey(String key) {
        return key == null ? null : SigV4Canonicalization.uriEncode(key).replace("%2F", "/");
    }

    /**
     * The caller's ARN, or the canonical user ID of an account's root, which the S3 User Guide names the requester:
     * root credentials, an account ID used as the access key, as Floci takes it, and Floci's local {@code test} key,
     * the request's own account. Null for an unsigned request.
     */
    private String requester(String authorization, MultivaluedMap<String, String> query) {
        String accessKeyId = authorization != null && !authorization.isBlank()
                ? accountResolver.extractS3AccessKeyId(authorization) : presignedAccessKeyId(query);
        if (accessKeyId == null) {
            return null;
        }
        if (AccountResolver.isAccountId(accessKeyId)) {
            return AwsCanonicalUserId.forAccount(accessKeyId);
        }
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return AwsCanonicalUserId.forAccount(regionResolver.getAccountId());
        }
        return iamService.resolveCallerArns(accessKeyId)
                .map(IamService.CallerArns::callerArn)
                .map(arn -> arn.endsWith(":root") ? AwsCanonicalUserId.forAccount(AwsArnUtils.parse(arn).accountId())
                        : arn)
                .orElse(null);
    }

    private static String presignedAccessKeyId(MultivaluedMap<String, String> query) {
        String credential = query.getFirst("X-Amz-Credential");
        if (credential != null && credential.contains("/")) {
            return credential.substring(0, credential.indexOf('/'));
        }
        return query.getFirst("AWSAccessKeyId");
    }

    private static String signatureVersion(String authorization, boolean querySigned,
                                           MultivaluedMap<String, String> query) {
        if (authorization != null) {
            return authorization.startsWith("AWS4-") ? "SigV4" : authorization.startsWith("AWS ") ? "SigV2" : null;
        }
        if (querySigned) {
            return query.containsKey("X-Amz-Credential") ? "SigV4" : "SigV2";
        }
        return null;
    }

    // The request line as sent: a virtual-hosted request keeps its own path, not the one Floci routes it by.
    private static String requestLine(ContainerRequestContext request, HttpServerRequest vertxRequest) {
        if (vertxRequest == null) {
            return request.getMethod() + " " + request.getUriInfo().getRequestUri().getRawPath() + " HTTP/1.1";
        }
        String version = switch (vertxRequest.version()) {
            case HTTP_1_0 -> "HTTP/1.0";
            case HTTP_2 -> "HTTP/2.0";
            default -> "HTTP/1.1";
        };
        return vertxRequest.method().name() + " " + vertxRequest.uri() + " " + version;
    }

    private static String errorCode(Object entity) {
        String answer = entityText(entity);
        return answer == null ? null : XmlParser.extractFirst(answer, "Code", null);
    }

    private static Long bytesSent(ContainerResponseContext response) {
        Long declared = contentLength(response.getHeaderString("Content-Length"));
        if (declared != null) {
            return declared;
        }
        Object entity = response.getEntity();
        if (entity instanceof byte[] bytes) {
            return (long) bytes.length;
        }
        return entity instanceof String text ? (long) text.getBytes(StandardCharsets.UTF_8).length : null;
    }

    // The size of the object a request reads or writes: the whole object, for a ranged read.
    private static Long objectSize(ContainerRequestContext request, ContainerResponseContext response,
                                   String operation) {
        return switch (operation) {
            case "PutObject", "UploadPart" -> sentSize(request);
            case "GetObject", "HeadObject" -> response.getStatus() >= 300 ? null : servedObjectSize(response);
            default -> null;
        };
    }

    // An aws-chunked body declares the size of the data it carries apart from its own.
    private static Long sentSize(ContainerRequestContext request) {
        Long decoded = contentLength(request.getHeaderString("x-amz-decoded-content-length"));
        return decoded != null ? decoded : contentLength(request.getHeaderString("Content-Length"));
    }

    private static Long servedObjectSize(ContainerResponseContext response) {
        String range = response.getHeaderString("Content-Range");
        if (range != null && range.contains("/") && !range.endsWith("/*")) {
            return contentLength(range.substring(range.lastIndexOf('/') + 1));
        }
        return contentLength(response.getHeaderString("Content-Length"));
    }

    private static Long contentLength(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String entityText(Object entity) {
        if (entity instanceof String text) {
            return text;
        }
        return entity instanceof byte[] bytes ? new String(bytes, StandardCharsets.UTF_8) : null;
    }

    private HttpServerRequest vertxRequest() {
        try {
            RoutingContext current = currentVertxRequest.getCurrent();
            return current != null ? current.request() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }
}

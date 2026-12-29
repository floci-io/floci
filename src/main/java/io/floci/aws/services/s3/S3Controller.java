package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccessPointRequests;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.AwsRequestIds;
import io.floci.aws.core.common.ClosedAccountLookup;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.MultipartFormParser;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConnection;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestSigning;
import io.floci.aws.core.common.RequestSourceAddress;
import io.floci.aws.core.common.RequestTagChecks;
import io.floci.aws.core.common.ResteasyRequests;
import io.floci.aws.core.common.SigV4CredentialScope;
import io.floci.aws.core.common.StreamingResponses;
import io.floci.aws.core.common.UrlEncodedTags;
import io.floci.aws.core.common.UuidShapes;
import io.floci.aws.core.common.XmlBodies;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.core.common.XmlTags;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.ChecksumAlgorithm;
import io.floci.aws.services.s3.model.ChecksumType;
import io.floci.aws.services.s3.model.CopyObjectOptions;
import io.floci.aws.services.s3.model.CopySourceConditions;
import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.GetObjectAttributesParts;
import io.floci.aws.services.s3.model.GetObjectAttributesResult;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.MultipartUpload;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.ObjectAnnotation;
import io.floci.aws.services.s3.model.ObjectAttributeName;
import io.floci.aws.services.s3.model.ObjectLockRetention;
import io.floci.aws.services.s3.model.Part;
import io.floci.aws.services.s3.model.PutObjectOptions;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.RedirectAllRequestsTo;
import io.floci.aws.services.s3.model.S3AccessPoint;
import io.floci.aws.services.s3.model.S3Checksum;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.s3.model.TopicNotification;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.aws.services.sns.SnsQueryHandler;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.ext.web.RoutingContext;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.DELETE;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.HEAD;
import jakarta.ws.rs.HeaderParam;
import jakarta.ws.rs.OPTIONS;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.PUT;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.PathParam;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.QueryParam;
import jakarta.ws.rs.core.Context;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.StreamingOutput;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.logging.Logger;
import org.jboss.resteasy.reactive.server.ServerExceptionMapper;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.StringJoiner;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.floci.aws.services.s3.S3RequestParser.hasQueryParam;

/**
 * S3 controller handling REST-style S3 API requests.
 * Routes: /{bucket} for bucket ops, /{bucket}/{key+} for object ops.
 */
@Path("/")
public class S3Controller {

    /** The one region S3 treats specially in every partition: no LocationConstraint, idempotent CreateBucket. */
    private static final String US_EAST_1 = "us-east-1"; // partition-literal: S3's own global-endpoint rule
    private static final String EU_WEST_1 = "eu-west-1"; // partition-literal: the Region S3's legacy EU location constraint names
    private static final String LEGACY_EU_LOCATION_CONSTRAINT = "EU"; // legacy alias GetBucketLocation reports

    private static final Set<String> BUCKET_NAME_ERROR_CODES = Set.of(
            "NoSuchBucket", "BucketNotEmpty", "BucketAlreadyOwnedByYou", "InvalidBucketName",
            "NoSuchTagSet", "NoSuchBucketPolicy", "NoSuchLifecycleConfiguration",
            "NoSuchCORSConfiguration",
            "NoSuchPublicAccessBlockConfiguration", "NoSuchWebsiteConfiguration",
            "ObjectLockConfigurationNotFoundError", "OwnershipControlsNotFoundError",
            "ReplicationConfigurationNotFoundError");

    /** The errors S3Service answers a read of an object that is not there with. */
    private static final Set<String> MISSING_OBJECT_ERRORS = Set.of("NoSuchBucket", "NoSuchKey", "NoSuchVersion");

    /** The header a CopyObject names whether it copies the source's annotations in, as botocore sends it. */
    private static final String ANNOTATION_DIRECTIVE = "x-amz-object-annotation-directive";
    private static final String SOURCE_EXPECTED_BUCKET_OWNER = "x-amz-source-expected-bucket-owner";
    private static final String DELETE_OBJECTS = "s3:DeleteObjects";
    /** The header and POST form field a write chooses its S3 Bucket Key in. */
    private static final String BUCKET_KEY_HEADER = "x-amz-server-side-encryption-bucket-key-enabled";

    private static final Logger LOG = Logger.getLogger(S3Controller.class);
    /** The end of S3's XML timestamps, after the seconds: {@link #ISO_FORMAT}'s and {@link #isoSeconds}'s. */
    private static final String ISO_MILLIS_SUFFIX = ".000Z";
    /**
     * S3's timestamps in its XML responses, to the second with {@code .000} milliseconds, as the API Reference's
     * examples of ListObjects, ListObjectVersions, ListParts, ListMultipartUploads, CopyObject and UploadPartCopy
     * show them ({@code 2009-10-12T17:50:30.000Z}), and botocore's recorded ListBuckets, ListObjects and
     * ListObjectVersions responses carry them.
     */
    static final DateTimeFormatter ISO_FORMAT = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss'" + ISO_MILLIS_SUFFIX + "'")
            .withZone(ZoneId.of("UTC"));
    /**
     * The timestamps of XML responses no AWS example or recorded response shows, an object's RetainUntilDate and an
     * annotation's LastModified, kept to the second without milliseconds.
     */
    static final DateTimeFormatter ISO_SECONDS_FORMAT = DateTimeFormatter
            .ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'")
            .withZone(ZoneId.of("UTC"));
    static final DateTimeFormatter RFC_822 = DateTimeFormatter
            .ofPattern("EEE, dd MMM yyyy HH:mm:ss z", Locale.US)
            .withZone(ZoneId.of("GMT"));
    private static final String[] DAY_NAMES = {"Mon", "Tue", "Wed", "Thu", "Fri", "Sat", "Sun"};
    private static final String[] MONTH_NAMES = {
        "Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"};
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();

    private final S3Service s3Service;
    private final S3SelectService s3SelectService;
    private final RegionResolver regionResolver;
    private final SnsQueryHandler snsQueryHandler;
    private final io.quarkus.vertx.http.runtime.CurrentVertxRequest currentVertxRequest;
    private final io.floci.aws.services.floci.ui.UiPages uiPages;
    private final CloudTrailService cloudTrailService;
    private final AccountResolver accountResolver;
    private final RequestContext requestContext;
    private final IamService iamService;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final IamConditionContextResolver conditionContextResolver;
    private final Instance<ClosedAccountLookup> closedAccountLookup;
    private final EmulatorConfig config;
    private final S3VirtualHostFilter virtualHostFilter;
    private final Clock clock;

    @Inject
    public S3Controller(S3Service s3Service, S3SelectService s3SelectService,
                        RegionResolver regionResolver,
                        SnsQueryHandler snsQueryHandler,
                        io.quarkus.vertx.http.runtime.CurrentVertxRequest currentVertxRequest,
                        io.floci.aws.services.floci.ui.UiPages uiPages,
                        CloudTrailService cloudTrailService,
                        AccountResolver accountResolver,
                        RequestContext requestContext,
                        IamService iamService,
                        IamEnforcementFilter iamEnforcementFilter,
                        IamConditionContextResolver conditionContextResolver,
                        Instance<ClosedAccountLookup> closedAccountLookup,
                        EmulatorConfig config,
                        S3VirtualHostFilter virtualHostFilter,
                        Clock clock) {
        this.s3Service = s3Service;
        this.s3SelectService = s3SelectService;
        this.regionResolver = regionResolver;
        this.snsQueryHandler = snsQueryHandler;
        this.currentVertxRequest = currentVertxRequest;
        this.uiPages = uiPages;
        this.cloudTrailService = cloudTrailService;
        this.accountResolver = accountResolver;
        this.requestContext = requestContext;
        this.iamService = iamService;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.conditionContextResolver = conditionContextResolver;
        this.closedAccountLookup = closedAccountLookup;
        this.config = config;
        this.virtualHostFilter = virtualHostFilter;
        this.clock = clock;
    }

    private void emitCloudTrailEvent(String eventName, String bucket, String key,
                                     long bytesIn, long bytesOut,
                                     String errorCode, String errorMessage) {
        emitCloudTrailEvent(eventName, bucket, key, bytesIn, bytesOut, errorCode, errorMessage, null);
    }

    /** {@code response} is what a successful call answers, whose headers its record may carry; null for none. */
    private void emitCloudTrailEvent(String eventName, String bucket, String key,
                                     long bytesIn, long bytesOut,
                                     String errorCode, String errorMessage, Response response) {
        if (!cloudTrailService.hasTrails() || !namesThisRequest(eventName, bucket, key)) {
            return;
        }
        try {
            String authHeader = null;
            String userAgent = null;
            String sourceIp = null;
            Map<String, List<String>> queryParameters = new HashMap<>();
            ObjectNode requestHeaders = null;
            try {
                var ctx = currentVertxRequest.getCurrent();
                if (ctx != null) {
                    var req = ctx.request();
                    if (req != null) {
                        authHeader = req.getHeader("Authorization");
                        userAgent = req.getHeader("User-Agent");
                        sourceIp = RequestSourceAddress.of(req);
                        for (String name : req.params().names()) {
                            queryParameters.put(name, req.params().getAll(name));
                        }
                        requestHeaders = S3CloudTrailEvents.recordedRequestHeaders(eventName, req::getHeader);
                    }
                }
            } catch (Exception e) {
                LOG.tracev(e, "CloudTrail: could not extract request context for S3 event {0}/{1}", bucket, key);
            }
            String akid = config.services().iam().enforcementEnabled()
                    ? accountResolver.extractAccessKeyId(authHeader) : accountResolver.extractS3AccessKeyId(authHeader);
            String region = RegionResolver.regionOrDefault(requestContext.getRegion(), regionResolver.getDefaultRegion());
            Map<String, String> query = S3CloudTrailEvents.recordedQueryParameters(queryParameters);
            cloudTrailService.emitS3DataEvent(CloudTrailService.S3EventInput.builder()
                    .region(region)
                    .eventName(eventName)
                    .bucketName(bucket)
                    .key(key)
                    .accessKeyId(akid)
                    .sourceIp(sourceIp)
                    .userAgent(userAgent)
                    .bytesIn(bytesIn)
                    .bytesOut(bytesOut)
                    .errorCode(errorCode)
                    .errorMessage(errorMessage)
                    .eventTimeMillis(System.currentTimeMillis())
                    .queryParameters(query)
                    .requestHeaders(requestHeaders)
                    .responseElements(response == null ? null
                            : S3CloudTrailEvents.responseElements(eventName, response::getHeaderString, query))
                    .build());
        } catch (Exception e) {
            LOG.tracev(e, "CloudTrail event emission failed for {0} {1}/{2}", eventName, bucket, key);
        }
    }

    /**
     * Whether {@code eventName} is the event the current request is recorded as. An operation's
     * error path also catches its sub-resources' errors, which {@link S3CloudTrailFilter} records
     * under their own names.
     */
    private boolean namesThisRequest(String eventName, String bucket, String key) {
        RoutingContext context = currentVertxRequest.getCurrent();
        if (context == null || context.request() == null) {
            return true;
        }
        HttpServerRequest request = context.request();
        if (request.method() == null) {
            return true;
        }
        S3CloudTrailEvents.Event event = S3CloudTrailEvents.of(request.method().name(), bucket, key,
                request.params().names(), request.getHeader("x-amz-copy-source"));
        return event == null || eventName.equals(event.name());
    }

    // --- Bucket operations ---

    @GET
    @Produces({MediaType.APPLICATION_XML, MediaType.TEXT_HTML})
    public Response listBuckets(@HeaderParam("X-Amz-Target") String target,
                                @HeaderParam("Accept") String accept,
                                @Context HttpHeaders httpHeaders,
                                @Context UriInfo uriInfo) {
        if (target != null) {
            return null;
        }
        MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
        String action = queryParams.getFirst("Action");
        // SNS emits SubscribeURL/UnsubscribeURL as plain GET links against the
        // service root, which collides with the S3 ListBuckets endpoint. Delegate
        // those confirmation/unsubscribe GETs to SNS before falling through to S3.
        // The links are unsigned (no Authorization header), so the region must come
        // from the region-bearing ARN they carry, not the request headers.
        if ("ConfirmSubscription".equals(action) || "Unsubscribe".equals(action)) {
            String snsArn = "Unsubscribe".equals(action)
                    ? queryParams.getFirst("SubscriptionArn")
                    : queryParams.getFirst("TopicArn");
            String region = AwsArnUtils.regionOrDefault(snsArn, regionResolver.resolveRegion(httpHeaders));
            return snsQueryHandler.handle(action, queryParams, region);
        }
        // A browser hitting the root endpoint (Accept: text/html) gets the Floci
        // landing page; SDK/CLI callers (no Accept, */*, or an XML/JSON Accept) fall
        // through to the normal S3 ListBuckets behavior untouched.
        if (accept != null && accept.contains(MediaType.TEXT_HTML)) {
            return Response.ok(uiPages.landingHtml(), MediaType.TEXT_HTML).build();
        }
        try {
            s3Service.authorizeWithoutBucketPolicy(requestAuthorization(httpHeaders, uriInfo),
                    IamAuthorizedActions.actionFor("s3", "ListBuckets"), null, regionResolver.getRegion());
            boolean includeRegion = List.of("bucket-region", "continuation-token", "max-buckets", "prefix")
                    .stream().anyMatch(queryParams::containsKey);
            String prefix = queryParams.getFirst("prefix");
            String bucketRegion = queryParams.getFirst("bucket-region");
            if (bucketRegion != null && !bucketRegion.isBlank()) {
                requireBucketRegion(bucketRegion, regionResolver.getRegion());
            }
            PaginatedResult<Bucket> page = s3Service.listBuckets(
                    Pagination.parseMaxResults(queryParams.getFirst("max-buckets"), "InvalidArgument"),
                    queryParams.getFirst("continuation-token"),
                    prefix, bucketRegion);
            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("ListAllMyBucketsResult", AwsNamespaces.S3)
                    .start("Owner")
                    .elem("ID", AwsCanonicalUserId.forAccount(regionResolver.getAccountId()))
                    .elem("DisplayName", S3Service.DEFAULT_OWNER_DISPLAY_NAME)
                    .end("Owner")
                    .start("Buckets");
            for (Bucket b : page.items()) {
                xml.start("Bucket")
                   .elem("Name", b.getName())
                   .elem("CreationDate", ISO_FORMAT.format(b.getCreationDate()));
                if (includeRegion) {
                    xml.elem("BucketRegion", s3Service.listedBucketRegion(b));
                }
                xml.end("Bucket");
            }
            xml.end("Buckets");
            if (page.nextToken() != null) {
                xml.elem("ContinuationToken", page.nextToken());
            }
            if (prefix != null) {
                xml.elem("Prefix", prefix);
            }
            xml.end("ListAllMyBucketsResult");
            return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e);
        }
    }

    /**
     * AWS answers a {@code bucket-region} outside the Regions it publishes, and one naming a Region other
     * than the endpoint the request reached, with {@code InvalidArgument} before it lists anything. The
     * filter can only narrow what this endpoint's account has, so a mismatch is a caller mistake rather than
     * an empty page. {@code requestRegion} is the Region {@code AccountContextFilter} resolved for the
     * request, which for a presigned URL comes from its {@code X-Amz-Credential} because it sends no
     * {@code Authorization} header. An empty value stays the no-filter the request without it sends.
     */
    private void requireBucketRegion(String bucketRegion, String requestRegion) {
        if (!RegionResolver.isKnownRegion(bucketRegion) && !config.partitions().allowUnknownRegions()) {
            throw new AwsException("InvalidArgument",
                    "Argument value " + bucketRegion + " is not a valid AWS Region", 400);
        }
        if (!bucketRegion.equals(requestRegion)) {
            throw new AwsException("InvalidArgument", "Requests with bucket-region specified must be made to"
                    + " the corresponding regional endpoint", 400);
        }
    }

    @HEAD
    @Path("/{bucket}")
    public Response headBucket(@PathParam("bucket") String bucket,
                               @Context UriInfo uriInfo,
                               @Context HttpHeaders httpHeaders) {
        try {
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);
            if (isWebsiteRequest(httpHeaders, uriInfo)) {
                Response websiteResponse = serveWebsiteObject(bucket, "", authorization, false,
                        effectiveScheme(httpHeaders, uriInfo));
                if (websiteResponse != null) {
                    return headOnlyResponse(websiteResponse);
                }
            }
            rejectUnservedSubresource("HEAD", uriInfo);
            s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("HeadBucket"), authorization);
            s3Service.headBucket(bucket);
            String bucketRegion = s3Service.findBucketRegion(bucket).orElse(regionResolver.getDefaultRegion());
            return Response.ok()
                    .header("x-amz-bucket-region", bucketRegion)
                    .build();
        } catch (AwsException e) {
            return Response.status(e.getHttpStatus()).build();
        }
    }

    @PUT
    @Path("/{bucket}")
    public Response createBucket(@PathParam("bucket") String bucket,
                                  @Context UriInfo uriInfo,
                                  @Context HttpHeaders httpHeaders,
                                  byte[] body) {
        try {
            validateRawUri();
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);
            if (hasQueryParam(uriInfo, "notification")) {
                s3Service.authorizeBucketWrite(bucket,
                        S3ObjectActions.forOperation("PutBucketNotificationConfiguration"), authorization);
                return handlePutBucketNotification(bucket, body,
                        Boolean.parseBoolean(httpHeaders.getHeaderString("x-amz-skip-destination-validation")));
            }
            if (hasQueryParam(uriInfo, "versioning")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketVersioning"),
                        authorization);
                return handlePutBucketVersioning(bucket, body);
            }
            if (hasQueryParam(uriInfo, "abac")) {
                s3Service.authorizeBucketWrite(bucket, IamAuthorizedActions.actionFor("s3", "PutBucketAbac"),
                        authorization);
                return handlePutBucketAbac(bucket, body);
            }
            if (hasQueryParam(uriInfo, "tagging")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketTagging"), authorization);
                return handlePutBucketTagging(bucket, body);
            }
            if (hasQueryParam(uriInfo, "object-lock")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutObjectLockConfiguration"),
                        authorization);
                return handlePutObjectLockConfiguration(bucket, body);
            }
            if (hasQueryParam(uriInfo, "website")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketWebsite"), authorization);
                return handlePutBucketWebsite(bucket, body);
            }
            if (hasQueryParam(uriInfo, "logging")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketLogging"), authorization);
                s3Service.putBucketLogging(bucket, xmlBody(body));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "policy")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketPolicy"), authorization);
                s3Service.putBucketPolicy(bucket, new String(body, StandardCharsets.UTF_8),
                        requestContext.getAccessKeyId());
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "cors")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketCors"), authorization);
                s3Service.putBucketCors(bucket, xmlBody(body));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "lifecycle")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketLifecycleConfiguration"),
                        authorization);
                String requestedSize = httpHeaders.getHeaderString("x-amz-transition-default-minimum-object-size");
                String storedSize = s3Service.putBucketLifecycle(bucket, xmlBody(body), requestedSize);
                return Response.ok()
                        .header("x-amz-transition-default-minimum-object-size", storedSize)
                        .build();
            }
            if (hasQueryParam(uriInfo, "acl")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketAcl"), authorization);
                s3Service.putBucketAcl(bucket, xmlBody(body),
                        httpHeaders.getHeaderString("x-amz-acl"),
                        httpHeaders.getHeaderString("x-amz-grant-read"),
                        httpHeaders.getHeaderString("x-amz-grant-write"),
                        httpHeaders.getHeaderString("x-amz-grant-full-control"),
                        httpHeaders.getHeaderString("x-amz-grant-read-acp"),
                        httpHeaders.getHeaderString("x-amz-grant-write-acp"));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "encryption")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketEncryption"),
                        authorization);
                s3Service.putBucketEncryption(bucket, new String(body, StandardCharsets.UTF_8));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "publicAccessBlock")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutPublicAccessBlock"),
                        authorization);
                String configuration = xmlBody(body);
                if (!S3BlockPublicAccessSettings.flagsAreBooleans(configuration)) {
                    throw malformedXml();
                }
                s3Service.putPublicAccessBlock(bucket, configuration);
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "ownershipControls")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketOwnershipControls"),
                        authorization);
                s3Service.putBucketOwnershipControls(bucket, new String(body, StandardCharsets.UTF_8));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "requestPayment")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketRequestPayment"),
                        authorization);
                s3Service.putBucketRequestPayment(bucket, xmlBody(body));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "accelerate")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketAccelerateConfiguration"),
                        authorization);
                s3Service.putBucketAccelerateConfiguration(bucket, new String(body, StandardCharsets.UTF_8));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "replication")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketReplication"),
                        authorization);
                s3Service.putBucketReplication(bucket, new String(body, StandardCharsets.UTF_8));
                return Response.ok().build();
            }
            if (hasQueryParam(uriInfo, "metrics")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketMetricsConfiguration"),
                        authorization);
                return handlePutBucketMetricsConfiguration(bucket, uriInfo, body);
            }
            if (hasQueryParam(uriInfo, "intelligent-tiering")) {
                s3Service.authorizeBucketWrite(bucket,
                        S3ObjectActions.forOperation("PutBucketIntelligentTieringConfiguration"), authorization);
                return handlePutBucketIntelligentTieringConfiguration(bucket, uriInfo, body);
            }
            if (hasQueryParam(uriInfo, "analytics")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketAnalyticsConfiguration"),
                        authorization);
                return handlePutBucketAnalyticsConfiguration(bucket, uriInfo, body);
            }
            if (hasQueryParam(uriInfo, "inventory")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("PutBucketInventoryConfiguration"),
                        authorization);
                return handlePutBucketInventoryConfiguration(bucket, uriInfo, body);
            }
            rejectUnservedSubresource("PUT", uriInfo);

            // Detect a PutObject request that reached this handler before virtual-host rewriting.
            if (isMisplacedObjectPut(httpHeaders, body, bucket)) {
                String actualBucket = resolveActualBucket(httpHeaders, uriInfo);
                if (actualBucket != null && !actualBucket.equalsIgnoreCase(bucket)) {
                    LOG.infov("Rerouting misplaced virtual-hosted PutObject to bucket {0}, key {1}", actualBucket, bucket);
                    MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
                    return putObject(actualBucket, bucket,
                            httpHeaders.getHeaderString("Content-Type"),
                            httpHeaders.getHeaderString("Content-Encoding"),
                            httpHeaders.getHeaderString("x-amz-content-sha256"),
                            httpHeaders.getHeaderString("x-amz-copy-source"),
                            httpHeaders.getHeaderString("x-amz-tagging"),
                            httpHeaders.getHeaderString("If-Match"),
                            httpHeaders.getHeaderString("If-None-Match"),
                            queryParams.getFirst("uploadId"),
                            queryParams.getFirst("partNumber"),
                            uriInfo,
                            httpHeaders,
                            body != null ? new ByteArrayInputStream(body) : null);
                }
                if (bucket.length() > 63) {
                    throw new AwsException("InvalidBucketName", "The specified bucket is not valid.", 400);
                }
                if (body != null && body.length > 0 && !isXmlCreateBucketConfiguration(body)) {
                    throw new AwsException("MalformedXML",
                            "The XML you provided was not well-formed or did not validate against our published schema", 400);
                }
            }

            s3Service.authorizeWithoutBucketPolicy(authorization, IamAuthorizedActions.actionFor("s3", "CreateBucket"),
                    bucket, regionResolver.getRegion());
            String locationConstraint = null;
            Map<String, String> creationTags = Map.of();
            if (body != null && body.length > 0) {
                XmlParser.XmlElement configuration = parseCreateBucketConfiguration(body);
                XmlParser.XmlElement locationNode = configuration.child("LocationConstraint");
                if (locationNode != null) {
                    locationConstraint = locationNode.text().trim();
                    if (locationConstraint.isEmpty()) {
                        locationConstraint = null;
                    } else if (!isValidLocationConstraint(locationConstraint)) {
                        throw new AwsException("InvalidLocationConstraint",
                                "The specified location-constraint is not valid.", 400);
                    }
                }
                // Read as IAM reads them for the check (XmlTags#parse), so the tags applied are the tags checked.
                creationTags = XmlTags.parse(new String(body, StandardCharsets.UTF_8), "Tag", "Key", "Value");
            }
            String region = bucketRegionForCreate(locationConstraint, regionResolver.resolveRegion(httpHeaders));
            s3Service.createBucket(bucket, region,
                    httpHeaders.getHeaderString("x-amz-object-ownership"),
                    httpHeaders.getHeaderString("x-amz-acl"),
                    httpHeaders.getHeaderString("x-amz-grant-read"),
                    httpHeaders.getHeaderString("x-amz-grant-write"),
                    httpHeaders.getHeaderString("x-amz-grant-full-control"),
                    httpHeaders.getHeaderString("x-amz-grant-read-acp"),
                    httpHeaders.getHeaderString("x-amz-grant-write-acp"),
                    // CreateBucketConfiguration may carry a <Tags> array; AWS applies those tags to the new
                    // bucket, so a follow-up GetBucketTagging / ListTagsForResource must return them.
                    creationTags,
                    reportedLocationConstraint(locationConstraint));
            String lockEnabled = httpHeaders.getHeaderString("x-amz-bucket-object-lock-enabled");
            if ("true".equalsIgnoreCase(lockEnabled)) {
                s3Service.enableObjectLockOnCreate(bucket);
            }
            return Response.ok()
                    .header("Location", "/" + bucket)
                    .build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    @DELETE
    @Path("/{bucket}")
    public Response deleteBucket(@PathParam("bucket") String bucket,
                                  @Context UriInfo uriInfo,
                                  @Context HttpHeaders httpHeaders) {
        try {
            validateRawUri();
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);
            if (hasQueryParam(uriInfo, "tagging")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketTagging"),
                        authorization);
                s3Service.deleteBucketTaggingOutsideAbac(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "website")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketWebsite"),
                        authorization);
                s3Service.deleteBucketWebsite(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "policy")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketPolicy"),
                        authorization);
                s3Service.deleteBucketPolicy(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "cors")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketCors"), authorization);
                s3Service.deleteBucketCors(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "lifecycle")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketLifecycle"),
                        authorization);
                s3Service.deleteBucketLifecycle(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "encryption")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketEncryption"),
                        authorization);
                s3Service.deleteBucketEncryption(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "publicAccessBlock")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeletePublicAccessBlock"),
                        authorization);
                s3Service.deletePublicAccessBlock(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "ownershipControls")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketOwnershipControls"),
                        authorization);
                s3Service.deleteBucketOwnershipControls(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "replication")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketReplication"),
                        authorization);
                s3Service.deleteBucketReplication(bucket);
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "metrics")) {
                s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucketMetricsConfiguration"),
                        authorization);
                s3Service.deleteBucketMetricsConfiguration(bucket, requireMetricsId(uriInfo));
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "intelligent-tiering")) {
                s3Service.authorizeBucketWrite(bucket,
                        S3ObjectActions.forOperation("DeleteBucketIntelligentTieringConfiguration"), authorization);
                s3Service.deleteBucketIntelligentTieringConfiguration(bucket,
                        requireIntelligentTieringId(uriInfo));
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "analytics")) {
                s3Service.authorizeBucketWrite(bucket,
                        S3ObjectActions.forOperation("DeleteBucketAnalyticsConfiguration"), authorization);
                s3Service.deleteBucketAnalyticsConfiguration(bucket, requireAnalyticsId(uriInfo));
                return Response.noContent().build();
            }
            if (hasQueryParam(uriInfo, "inventory")) {
                s3Service.authorizeBucketWrite(bucket,
                        S3ObjectActions.forOperation("DeleteBucketInventoryConfiguration"), authorization);
                s3Service.deleteBucketInventoryConfiguration(bucket, requireInventoryId(uriInfo));
                return Response.noContent().build();
            }
            rejectUnservedSubresource("DELETE", uriInfo);
            s3Service.authorizeBucketWrite(bucket, S3ObjectActions.forOperation("DeleteBucket"), authorization);
            s3Service.deleteBucket(bucket);
            return Response.noContent().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    @GET
    @Path("/{bucket}")
    @Produces(MediaType.APPLICATION_XML)
    public Response listObjects(@PathParam("bucket") String bucket,
                                @QueryParam("prefix") String prefix,
                                @QueryParam("delimiter") String delimiter,
                                @QueryParam("max-keys") String maxKeys,
                                @QueryParam("list-type") String listType,
                                @QueryParam("continuation-token") String continuationToken,
                                @QueryParam("start-after") String startAfter,
                                @QueryParam("encoding-type") String encodingType,
                                @QueryParam("key-marker") String keyMarker,
                                @QueryParam("version-id-marker") String versionIdMarker,
                                @QueryParam("marker") String marker,
                                @Context UriInfo uriInfo,
                                @Context HttpHeaders httpHeaders) {
        try {
            S3QueryParams params = new S3QueryParams(uriInfo);
            validateRawUri();
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);
            if (isWebsiteRequest(httpHeaders, uriInfo)) {
                Response website = serveWebsiteObject(bucket, "", authorization, true,
                        effectiveScheme(httpHeaders, uriInfo));
                if (website != null) {
                    return website;
                }
            }
            if (params.has("uploads")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("ListMultipartUploads"),
                        authorization);
                return handleListMultipartUploads(bucket, uriInfo);
            }
            if (params.has("notification")) {
                s3Service.authorizeBucketRead(bucket,
                        S3ObjectActions.forOperation("GetBucketNotificationConfiguration"), authorization);
                return handleGetBucketNotification(bucket);
            }
            if (params.has("versioning")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketVersioning"),
                        authorization);
                return handleGetBucketVersioning(bucket);
            }
            if (params.has("abac")) {
                s3Service.authorizeBucketRead(bucket, IamAuthorizedActions.actionFor("s3", "GetBucketAbac"),
                        authorization);
                return handleGetBucketAbac(bucket);
            }
            if (params.has("versions")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("ListObjectVersions"),
                        authorization);
                return handleListObjectVersions(bucket, prefix, delimiter, maxKeys, keyMarker, versionIdMarker,
                        encodingType, httpHeaders);
            }
            if (params.has("location")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketLocation"), authorization);
                return handleGetBucketLocation(bucket);
            }
            if (params.has("tagging")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketTagging"), authorization);
                return handleGetBucketTagging(bucket);
            }
            if (params.has("object-lock")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetObjectLockConfiguration"),
                        authorization);
                return handleGetObjectLockConfiguration(bucket);
            }
            if (params.has("website")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketWebsite"), authorization);
                return handleGetBucketWebsite(bucket);
            }
            if (params.has("logging")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketLogging"), authorization);
                return Response.ok(s3Service.getBucketLogging(bucket))
                        .type("application/xml")
                        .build();
            }
            if (params.has("policyStatus")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketPolicyStatus"),
                        authorization);
                XmlBuilder xml = new XmlBuilder()
                        .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                        .start("PolicyStatus")
                        .elem("IsPublic", s3Service.isBucketPolicyPublic(bucket))
                        .end("PolicyStatus");
                return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
            }
            if (params.has("policy")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketPolicy"), authorization);
                return Response.ok(s3Service.getBucketPolicy(bucket)).build();
            }
            if (params.has("cors")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketCors"), authorization);
                return Response.ok(s3Service.getBucketCors(bucket)).build();
            }
            if (params.has("lifecycle")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketLifecycleConfiguration"),
                        authorization);
                S3Service.LifecycleConfigurationResult lc = s3Service.getBucketLifecycle(bucket);
                return Response.ok(lc.xml())
                        .header("x-amz-transition-default-minimum-object-size", lc.transitionDefaultMinimumObjectSize())
                        .build();
            }
            if (params.has("acl")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketAcl"), authorization);
                return Response.ok(s3Service.getBucketAcl(bucket)).build();
            }
            if (params.has("encryption")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketEncryption"),
                        authorization);
                return Response.ok(s3Service.getBucketEncryption(bucket)).build();
            }
            if (params.has("publicAccessBlock")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetPublicAccessBlock"),
                        authorization);
                return Response.ok(s3Service.getPublicAccessBlock(bucket)).build();
            }
            if (params.has("ownershipControls")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketOwnershipControls"),
                        authorization);
                return Response.ok(s3Service.getBucketOwnershipControls(bucket)).build();
            }
            if (params.has("requestPayment")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketRequestPayment"),
                        authorization);
                return Response.ok(s3Service.getBucketRequestPayment(bucket)).build();
            }
            if (params.has("accelerate")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketAccelerateConfiguration"),
                        authorization);
                return Response.ok(s3Service.getBucketAccelerateConfiguration(bucket)).build();
            }
            if (params.has("replication")) {
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation("GetBucketReplication"),
                        authorization);
                return Response.ok(s3Service.getBucketReplication(bucket)).build();
            }
            // GetBucketMetricsConfiguration and ListBucketMetricsConfigurations share ?metrics and
            // are told apart by the id, which only the single-configuration read carries.
            if (params.has("metrics")) {
                String id = params.first("id");
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation(id != null
                        ? "GetBucketMetricsConfiguration" : "ListBucketMetricsConfigurations"), authorization);
                String xml = id != null
                        ? s3Service.getBucketMetricsConfiguration(bucket, id)
                        : s3Service.listBucketMetricsConfigurations(bucket);
                return Response.ok(xml).type("application/xml").build();
            }
            // GetBucketIntelligentTieringConfiguration and ListBucketIntelligentTieringConfigurations
            // share ?intelligent-tiering and are told apart by the id, which only the
            // single-configuration read carries.
            if (params.has("intelligent-tiering")) {
                String id = params.first("id");
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation(id != null
                        ? "GetBucketIntelligentTieringConfiguration"
                        : "ListBucketIntelligentTieringConfigurations"), authorization);
                String xml = id != null
                        ? s3Service.getBucketIntelligentTieringConfiguration(bucket, id)
                        : s3Service.listBucketIntelligentTieringConfigurations(bucket);
                return Response.ok(xml).type("application/xml").build();
            }
            // GetBucketAnalyticsConfiguration and ListBucketAnalyticsConfigurations share
            // ?analytics and are told apart by the id, which only the single-configuration read
            // carries.
            if (params.has("analytics")) {
                String id = params.first("id");
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation(id != null
                        ? "GetBucketAnalyticsConfiguration" : "ListBucketAnalyticsConfigurations"), authorization);
                String xml = id != null
                        ? s3Service.getBucketAnalyticsConfiguration(bucket, id)
                        : s3Service.listBucketAnalyticsConfigurations(bucket);
                return Response.ok(xml).type("application/xml").build();
            }
            // GetBucketInventoryConfiguration and ListBucketInventoryConfigurations share
            // ?inventory and are told apart the same way.
            if (params.has("inventory")) {
                String id = params.first("id");
                s3Service.authorizeBucketRead(bucket, S3ObjectActions.forOperation(id != null
                        ? "GetBucketInventoryConfiguration" : "ListBucketInventoryConfigurations"), authorization);
                String xml = id != null
                        ? s3Service.getBucketInventoryConfiguration(bucket, id)
                        : s3Service.listBucketInventoryConfigurations(bucket);
                return Response.ok(xml).type("application/xml").build();
            }

            rejectUnservedSubresource("GET", uriInfo);

            s3Service.authorizeListBucket(bucket, authorization);

            int max = resolveMaxKeys(maxKeys);
            boolean v1 = !"2".equals(listType);
            String effectiveStartAfter = v1 && marker != null ? marker : startAfter;
            String effectiveContinuationToken = v1 ? null : continuationToken;
            S3Service.ListObjectsResult result = s3Service.listObjectsWithPrefixes(
                    bucket, prefix, delimiter, max, effectiveContinuationToken, effectiveStartAfter);
            List<S3Object> objects = result.objects();
            List<String> commonPrefixes = result.commonPrefixes();
            boolean v2 = "2".equals(listType);
            boolean includeRestoreStatus = includesRestoreStatus(httpHeaders);
            String bucketOwnerAccount = (v1 || Boolean.parseBoolean(params.first("fetch-owner")))
                    ? s3Service.getBucketOwnerAccountId(bucket) : null;
            boolean ownershipEnforced = bucketOwnerAccount != null && s3Service.bucketOwnershipIsEnforced(bucket);

            XmlBuilder xml = new XmlBuilder(512 + 256 * (objects.size() + commonPrefixes.size()))
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("ListBucketResult", AwsNamespaces.S3)
                    .elem("Name", bucket)
                    .elem("Prefix", maybeEncode(prefix != null ? prefix : "", encodingType))
                    .elem("Delimiter", maybeEncode(delimiter, encodingType))
                    .elem("MaxKeys", max);
            if (v2) {
                xml.elem("KeyCount", objects.size() + commonPrefixes.size());
            }
            xml.elem("IsTruncated", result.isTruncated());
            long lastModifiedSecond = Long.MIN_VALUE;
            String lastModifiedText = null;
            for (S3Object obj : objects) {
                // Objects written in the same second share one formatted timestamp.
                if (obj.getLastModified().getEpochSecond() != lastModifiedSecond) {
                    lastModifiedSecond = obj.getLastModified().getEpochSecond();
                    lastModifiedText = isoSeconds(obj.getLastModified());
                }
                xml.start("Contents")
                   .elem("Key", maybeEncode(obj.getKey(), encodingType))
                   .elem("LastModified", lastModifiedText)
                   .elem("ETag", obj.getETag())
                   .elem("Size", obj.getSize())
                   .elem("StorageClass", obj.getStorageClass());
                if (includeRestoreStatus) {
                    appendRestoreStatus(xml, obj);
                }
                if (bucketOwnerAccount != null) {
                    xml.start("Owner")
                       .elem("ID", AwsCanonicalUserId.forAccount(S3Service.effectiveObjectOwnerAccount(
                               obj, bucketOwnerAccount, ownershipEnforced)))
                       .elem("DisplayName", S3Service.DEFAULT_OWNER_DISPLAY_NAME)
                       .end("Owner");
                }
                xml.end("Contents");
            }
            for (String cp : commonPrefixes) {
                xml.start("CommonPrefixes")
                   .elem("Prefix", maybeEncode(cp, encodingType))
                   .end("CommonPrefixes");
            }
            if (encodingType != null) {
                xml.elem("EncodingType", encodingType);
            }
            if (v2) {
                if (continuationToken != null) {
                    xml.elem("ContinuationToken", continuationToken);
                }
                if (result.isTruncated()) {
                    xml.elem("NextContinuationToken", result.nextContinuationToken());
                }
                if (startAfter != null) {
                    xml.elem("StartAfter", maybeEncode(startAfter, encodingType));
                }
            } else {
                xml.elem("Marker", maybeEncode(marker != null ? marker : "", encodingType));
                if (result.isTruncated() && result.nextContinuationToken() != null) {
                    xml.elem("NextMarker", maybeEncode(result.nextContinuationToken(), encodingType));
                }
            }
            xml.end("ListBucketResult");
            String body = xml.build();
            emitCloudTrailEvent("ListObjects", bucket, null, 0L, body.length(), null, null);
            return Response.ok(body).build();
        } catch (AwsException e) {
            emitCloudTrailEvent("ListObjects", bucket, null, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    // --- Object operations ---

    @PUT
    @Path("/{bucket}/{key:.+}")
    public Response putObject(@PathParam("bucket") String bucket,
                              @PathParam("key") String key,
                              @HeaderParam("Content-Type") String contentType,
                              @HeaderParam("Content-Encoding") String contentEncoding,
                              @HeaderParam("x-amz-content-sha256") String contentSha256,
                              @HeaderParam("x-amz-copy-source") String copySource,
                              @HeaderParam("x-amz-tagging") String tagging,
                              @HeaderParam("If-Match") String ifMatch,
                              @HeaderParam("If-None-Match") String ifNoneMatch,
                              @QueryParam("uploadId") String uploadId,
                              @QueryParam("partNumber") String partNumber,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders httpHeaders,
                              InputStream body) {
        try {
            S3QueryParams params = new S3QueryParams(uriInfo);
            key = extractObjectKey(uriInfo, bucket, key);
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);

            // The sub-resource actions are checked as IAM checks them: as their version counterpart
            // when the request names a version, and offered the tags or Object Lock settings the
            // body sets.
            String versionId = params.first("versionId");
            if (params.has("tagging")) {
                checkVersionId(bucket, versionId);
                byte[] tags = readWholeBody(body);
                String taggingAction = IamAuthorizedActions.actionFor("s3", "PutObjectTagging");
                List<Map<String, List<String>>> requested = RequestTagChecks.of(taggingAction,
                        httpHeaders::getHeaderString, ResteasyRequests.queryParameters(uriInfo),
                        new String(tags, StandardCharsets.UTF_8)).map(RequestTagChecks::own).orElse(List.of());
                for (Map<String, List<String>> conditions : withRequestTags(null, requested)) {
                    s3Service.authorizeObjectWrite(bucket, key, versionId, taggingAction, authorization,
                            conditions);
                }
                return handlePutObjectTagging(bucket, key, versionId, tags);
            }
            if (params.has("retention")) {
                checkVersionId(bucket, versionId);
                byte[] retentionBody = readWholeBody(body);
                s3Service.authorizeObjectWrite(bucket, key, null, IamAuthorizedActions.actionFor("s3",
                        "PutObjectRetention"), authorization, null);
                String retention = xmlBody(retentionBody);
                // The bypass is needed only for a change that shortens or removes a governance lock.
                boolean bypass = "true".equalsIgnoreCase(
                        httpHeaders.getHeaderString("x-amz-bypass-governance-retention"));
                boolean overrides = bypass && s3Service.retentionChangeOverridesGovernance(
                        bucket, key, versionId, retentionRetainUntil(retention));
                // The action it needs then is the generated table's (IamAuthorizedActions#governanceBypass).
                Optional<IamAuthorizedActions.GovernanceBypass> governance =
                        IamAuthorizedActions.governanceBypass("s3", "PutObjectRetention");
                if (overrides && governance.isPresent() && s3Service.checksAccess(authorization)) {
                    s3Service.authorizeObjectWrite(bucket, key, governance.get().action(), authorization);
                }
                return handlePutObjectRetention(bucket, key, versionId, retention,
                        effectiveBypass(bypass, overrides, authorization));
            }
            if (params.has("legal-hold")) {
                checkVersionId(bucket, versionId);
                byte[] legalHold = readWholeBody(body);
                s3Service.authorizeObjectWrite(bucket, key, null,
                        IamAuthorizedActions.actionFor("s3", "PutObjectLegalHold"), authorization, null);
                return handlePutObjectLegalHold(bucket, key, versionId, legalHold);
            }
            if (params.has("acl")) {
                checkVersionId(bucket, versionId);
                s3Service.authorizeObjectWrite(bucket, key, versionId, IamAuthorizedActions.actionFor("s3",
                        "PutObjectAcl"), authorization, null);
                s3Service.putObjectAcl(bucket, key, versionId, xmlBody(readWholeBody(body)),
                        httpHeaders.getHeaderString("x-amz-acl"),
                        httpHeaders.getHeaderString("x-amz-grant-read"),
                        httpHeaders.getHeaderString("x-amz-grant-write"),
                        httpHeaders.getHeaderString("x-amz-grant-full-control"),
                        httpHeaders.getHeaderString("x-amz-grant-read-acp"),
                        httpHeaders.getHeaderString("x-amz-grant-write-acp"));
                return Response.ok().build();
            }

            if (params.has("annotation")) {
                checkVersionId(bucket, versionId);
                s3Service.authorizeObjectWrite(bucket, key, versionId, IamAuthorizedActions.actionFor("s3",
                        "PutObjectAnnotation"), authorization, null);
                return handlePutObjectAnnotation(bucket, key, readWholeBody(body), uriInfo, httpHeaders);
            }
            rejectUnservedSubresource("PUT", S3BucketSubresources.ofObjects(), uriInfo);

            if (uploadId != null && partNumber != null) {
                String partOperation = copySource != null && !copySource.isEmpty() ? "UploadPartCopy" : "UploadPart";
                s3Service.authorizeMultipartWrite(partOperation, bucket, key, uploadId, authorization,
                        conditionContextResolver::uploadKeysReading);
                int parsedPartNumber = PartRange.parseUploadPartNumber(partNumber);
                if (copySource != null && !copySource.isEmpty()) {
                    return handleUploadPartCopy(copySource, bucket, key, uploadId, parsedPartNumber,
                            httpHeaders, uriInfo, authorization);
                }
                String uploaded = key;
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:UploadPart",
                        () -> s3Service.uploadKmsKey(bucket, uploaded, uploadId), null);
                requireDeclaredSizeWithin(httpHeaders, contentEncoding, contentSha256, S3Service.MAX_PART_SIZE);
                String trailer = trailerHeader(httpHeaders, params);
                Part part = s3Service.storePart(bucket, key, uploadId, parsedPartNumber,
                        decodedBody(body, contentEncoding, contentSha256, trailer),
                        uploadChecksums(httpHeaders, trailer),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key"),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
                Response.ResponseBuilder response = Response.ok().header("ETag", part.getETag());
                // S3 echoes the part checksum only when the upload declared an algorithm.
                MultipartUpload upload = s3Service.getMultipartUpload(bucket, key, uploadId);
                ChecksumAlgorithm declared = upload.getChecksumAlgorithm();
                if (declared != null) {
                    response.header(declared.headerName(), part.getChecksum().valueFor(declared));
                }
                appendServerSideEncryptionHeaders(response, upload);
                appendSseCustomerHeaders(response,
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
                return response.build();
            }

            if (copySource != null && !copySource.isEmpty()) {
                ObjectLockHeaders lock = objectLockHeaders(httpHeaders);
                authorizeObjectCreation(bucket, key, "s3:CopyObject", httpHeaders, uriInfo, authorization);
                authorizePreconditionReads("s3:CopyObject", bucket, key, httpHeaders, uriInfo, authorization);
                return handleCopyObject(copySource, bucket, key, contentType, httpHeaders, uriInfo, authorization,
                        lock);
            }

            rejectUnimplementedPutConditions(ifMatch, ifNoneMatch);

            Map<String, String> inlineTags =
                    UrlEncodedTags.parse(resolveInlineTaggingSource(tagging, params.decoded()));

            ObjectLockHeaders lock = objectLockHeaders(httpHeaders);

            String checksumAlgorithm = getChecksumAlgorithm(httpHeaders);
            String persistedEncoding = toPersistedContentEncoding(contentEncoding);
            String contentDisposition = httpHeaders.getHeaderString("Content-Disposition");
            String cacheControl = httpHeaders.getHeaderString("Cache-Control");
            String serverSideEncryption = httpHeaders.getHeaderString("x-amz-server-side-encryption");
            String sseKmsKeyId = httpHeaders.getHeaderString("x-amz-server-side-encryption-aws-kms-key-id");
            String sseCustomerAlgorithm = httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm");
            String sseCustomerKey = httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key");
            String sseCustomerKeyMd5 = httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5");
            String cannedAcl = httpHeaders.getHeaderString("x-amz-acl");
            String websiteRedirectLocation = S3Service.validatedWebsiteRedirectLocation(
                    httpHeaders.getHeaderString("x-amz-website-redirect-location"));
            authorizeObjectCreation(bucket, key, "s3:PutObject", httpHeaders, uriInfo, authorization);
            String written = key;
            authorizeKmsKeys(httpHeaders, uriInfo, "s3:PutObject",
                    () -> creationKmsKey(bucket, written, httpHeaders::getHeaderString, null), null);
            authorizePreconditionReads("s3:PutObject", bucket, key, httpHeaders, uriInfo, authorization);
            long declaredSize = requireDeclaredSizeWithin(httpHeaders, contentEncoding, contentSha256,
                    S3Service.MAX_PUT_OBJECT_SIZE);
            String trailer = trailerHeader(httpHeaders, params);
            S3Object obj = s3Service.putObject(bucket, key,
                    decodedBody(body, contentEncoding, contentSha256, trailer),
                    uploadChecksums(httpHeaders, trailer), contentType,
                    extractUserMetadata(httpHeaders, params.decoded()),
                    new PutObjectOptions()
                            .withStorageClass(httpHeaders.getHeaderString("x-amz-storage-class"))
                            .withContentEncoding(persistedEncoding)
                            .withObjectLockMode(lock.mode())
                            .withRetainUntilDate(lock.retainUntilDate())
                            .withLegalHoldStatus(lock.legalHoldStatus())
                            .withContentDisposition(contentDisposition)
                            .withCacheControl(cacheControl)
                            .withWebsiteRedirectLocation(websiteRedirectLocation)
                            .withServerSideEncryption(serverSideEncryption)
                            .withSseKmsKeyId(sseKmsKeyId)
                            .withBucketKeyEnabled(bucketKeyChoice(httpHeaders.getHeaderString(BUCKET_KEY_HEADER)))
                            .withSseKmsEncryptionContext(providedEncryptionContext(httpHeaders))
                            .withSseCustomerAlgorithm(sseCustomerAlgorithm)
                            .withSseCustomerKey(sseCustomerKey)
                            .withSseCustomerKeyMd5(sseCustomerKeyMd5)
                            .withAcl(cannedAcl)
                            .withGrantRead(httpHeaders.getHeaderString("x-amz-grant-read"))
                            .withGrantFullControl(httpHeaders.getHeaderString("x-amz-grant-full-control"))
                            .withGrantReadAcp(httpHeaders.getHeaderString("x-amz-grant-read-acp"))
                            .withGrantWriteAcp(httpHeaders.getHeaderString("x-amz-grant-write-acp"))
                            .withChecksumAlgorithm(checksumAlgorithm)
                            .withClientChecksum(extractChecksum(httpHeaders))
                            .withIfMatch(ifMatch)
                            .withIfNoneMatch(ifNoneMatch)
                            .withTagging(inlineTags),
                    declaredSize);
            var resp = Response.ok().header("ETag", obj.getETag());
            if (obj.getVersionId() != null) {
                resp.header("x-amz-version-id", obj.getVersionId());
            }
            appendPutObjectResponseHeaders(resp, obj);
            Response response = resp.build();
            emitCloudTrailEvent("PutObject", bucket, key, obj.getSize(), 0L, null, null, response);
            return response;
        } catch (AwsException e) {
            emitCloudTrailEvent("PutObject", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    @GET
    @Path("/{bucket}/{key:.+}")
    public Response getObject(@PathParam("bucket") String bucket,
                              @PathParam("key") String key,
                              @QueryParam("versionId") String versionId,
                              @QueryParam("uploadId") String uploadId,
                              @QueryParam("max-parts") Integer maxPartsQuery,
                              @QueryParam("part-number-marker") String partNumberMarkerQuery,
                              @QueryParam("response-content-type") String responseContentType,
                              @QueryParam("response-content-language") String responseContentLanguage,
                              @QueryParam("response-expires") String responseExpires,
                              @QueryParam("response-cache-control") String responseCacheControl,
                              @QueryParam("response-content-disposition") String responseContentDisposition,
                              @QueryParam("response-content-encoding") String responseContentEncoding,
                              @HeaderParam("x-amz-object-attributes") String objectAttributesHeader,
                              @HeaderParam("x-amz-max-parts") Integer maxParts,
                              @HeaderParam("x-amz-part-number-marker") Integer partNumberMarker,
                              @HeaderParam("If-Match") String ifMatch,
                              @HeaderParam("If-None-Match") String ifNoneMatch,
                              @HeaderParam("If-Modified-Since") String ifModifiedSince,
                              @HeaderParam("If-Unmodified-Since") String ifUnmodifiedSince,
                              @HeaderParam("Range") String rangeHeader,
                              @HeaderParam("x-amz-checksum-mode") String checksumMode,
                              @Context UriInfo uriInfo,
                              @Context HttpHeaders httpHeaders) {
        S3Service.RequestAuthorization authorization = S3Service.RequestAuthorization.unsigned();
        try {
            S3QueryParams params = new S3QueryParams(uriInfo);
            key = extractObjectKey(uriInfo, bucket, key);
            authorization = requestAuthorization(httpHeaders, uriInfo);

            if (isWebsiteRequest(httpHeaders, uriInfo)) {
                Response website = serveWebsiteObject(bucket, key, authorization, true,
                        effectiveScheme(httpHeaders, uriInfo));
                if (website != null) {
                    return website;
                }
            }

            if (uploadId != null) {
                s3Service.authorizeObjectRead(bucket, key, versionId, S3ObjectActions.forOperation("ListParts"),
                        authorization);
                String listed = key;
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:ListParts",
                        () -> s3Service.uploadKmsKey(bucket, listed, uploadId), null);
                return handleListParts(bucket, key, uploadId, maxPartsQuery, partNumberMarkerQuery);
            }

            checkVersionId(bucket, params.first("versionId"));
            if (params.has("tagging")) {
                s3Service.authorizeObjectRead(bucket, key, versionId, S3ObjectActions.forOperation("GetObjectTagging"),
                        authorization);
                return handleGetObjectTagging(bucket, key, versionId);
            }
            if (params.has("annotation")) {
                // A request naming an annotation is GetObjectAnnotation, as botocore's model, which requires the
                // name, reads it and IAM checks it: an empty name is refused as one, not listed.
                if (params.first("annotationName") != null) {
                    s3Service.authorizeObjectRead(bucket, key, versionId,
                            S3ObjectActions.forOperation("GetObjectAnnotation"), authorization);
                    return handleGetObjectAnnotation(bucket, key, uriInfo, httpHeaders);
                }
                s3Service.authorizeObjectRead(bucket, key, versionId,
                        S3ObjectActions.forOperation("ListObjectAnnotations"), authorization);
                return handleListObjectAnnotations(bucket, key, uriInfo);
            }
            if (params.has("retention")) {
                s3Service.authorizeObjectRead(bucket, key, versionId,
                        S3ObjectActions.forOperation("GetObjectRetention"), authorization);
                return handleGetObjectRetention(bucket, key, versionId);
            }
            if (params.has("legal-hold")) {
                s3Service.authorizeObjectRead(bucket, key, versionId,
                        S3ObjectActions.forOperation("GetObjectLegalHold"), authorization);
                return handleGetObjectLegalHold(bucket, key, versionId);
            }
            if (params.has("acl")) {
                s3Service.authorizeObjectRead(bucket, key, versionId, S3ObjectActions.forOperation("GetObjectAcl"),
                        authorization);
                try {
                    String aclXml = s3Service.getObjectAcl(bucket, key, versionId);
                    emitCloudTrailEvent("GetObjectAcl", bucket, key, 0L,
                            aclXml == null ? 0L : aclXml.length(), null, null);
                    return Response.ok(aclXml).build();
                } catch (AwsException e) {
                    emitCloudTrailEvent("GetObjectAcl", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
                    return xmlErrorResponse(e, bucket);
                }
            }
            if (params.has("attributes")) {
                // GetObjectAttributes needs the read beside its own action, as IAM checks it: the actions the
                // table gives its choice of version beside the read.
                authorizeObjectDataRead(httpHeaders, uriInfo, "GetObjectAttributes", bucket, key, versionId,
                        authorization);
                for (String action : IamAuthorizedActions.versionedAlso("s3:GetObjectAttributes",
                        uriInfo.getQueryParameters())) {
                    s3Service.authorizeObjectRead(bucket, key, versionId, action, authorization);
                }
                String described = key;
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:GetObjectAttributes",
                        () -> s3Service.objectKmsKey(bucket, described, versionId), null);
                // Merge all x-amz-object-attributes header values (SDK may send multiple lines)
                List<String> attrHeaders = httpHeaders.getRequestHeader("x-amz-object-attributes");
                String mergedAttributes = attrHeaders != null ? String.join(",", attrHeaders) : objectAttributesHeader;
                return handleGetObjectAttributes(bucket, key, versionId,
                        mergedAttributes, maxParts, partNumberMarker);
            }
            authorizeObjectDataRead(httpHeaders, uriInfo, "GetObject", bucket, key, versionId, authorization);
            // Open metadata and body as one atomic snapshot: resolving the body lazily at
            // entity-write time races concurrent overwrites and can pair one version's
            // Content-Length/checksum headers with another version's bytes. The open stream keeps
            // serving the snapshot's bytes, and is closed here unless a response took it over.
            S3Service.ObjectRead read = s3Service.openObject(bucket, key, versionId);
            S3Object obj = read.object();
            boolean bodyHandedOff = false;
            try {
                // The key of the version served, which a concurrent overwrite cannot swap for another's.
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:GetObject", () -> s3Service.objectKmsKey(obj), null);
                s3Service.requireArchivedObjectReadable(obj);
                if (hasPreconditions(ifMatch, ifNoneMatch, ifModifiedSince, ifUnmodifiedSince)) {
                    // Evaluate preconditions against the same snapshot that is served: a separate
                    // metadata fetch could approve one version (e.g. If-Match for a CAS read) while a
                    // concurrent overwrite swaps in another before the body is resolved.
                    Response preconditionResponse = checkPreconditions(obj, ifMatch, ifNoneMatch, ifModifiedSince, ifUnmodifiedSince);
                    if (preconditionResponse != null) {
                        return preconditionResponse;
                    }
                }
                S3Service.validateSseCustomerAccess(
                        obj,
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key"),
                        httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
                ResponseHeaderOverrides overrides = new ResponseHeaderOverrides(
                        responseContentType, responseContentLanguage, responseExpires,
                        responseCacheControl, responseContentDisposition, responseContentEncoding);
                if (overrides.hasAny() && !S3RequestAuthorizationParser.isSigned(httpHeaders, uriInfo)) {
                    return xmlErrorResponse(new AwsException("InvalidRequest",
                            "Request specific response headers cannot be used for anonymous GET requests.", 400));
                }

                boolean includeChecksum = "ENABLED".equalsIgnoreCase(
                        resolveHeaderOrQueryParam(checksumMode, params.decoded(), "x-amz-checksum-mode"));
                String partNumber = params.first("partNumber");
                if (partNumber != null) {
                    Response partResponse = handlePartRequest("GetObject", bucket, key, obj, read.body(),
                            partNumber, rangeHeader, overrides, includeChecksum);
                    bodyHandedOff = partResponse.getEntity() instanceof StreamingOutput;
                    return withoutUnallowedHeaders(partResponse, "s3:GetObject", bucket, key, versionId, httpHeaders,
                            uriInfo, authorization);
                }
                if (ByteRange.inBytes(rangeHeader) && ByteRange.rangeApplies(
                        httpHeaders.getHeaderString("If-Range"), obj.getETag(), obj.getLastModified())) {
                    Response rangeResponse = handleRangeRequest(
                            bucket, key, obj, read.body(), rangeHeader, overrides, includeChecksum);
                    bodyHandedOff = rangeResponse.getEntity() instanceof StreamingOutput;
                    return withoutUnallowedHeaders(rangeResponse, "s3:GetObject", bucket, key, versionId, httpHeaders,
                            uriInfo, authorization);
                }

                emitCloudTrailEvent("GetObject", bucket, key, 0L, obj.getSize(), null, null);
                bodyHandedOff = true;
                return withoutUnallowedHeaders(fullObjectResponse(read, overrides, includeChecksum), "s3:GetObject",
                        bucket, key, versionId, httpHeaders, uriInfo, authorization);
            } finally {
                if (!bodyHandedOff) {
                    closeQuietly(read);
                }
            }
        } catch (AwsException caught) {
            AwsException e = deleteMarkerRefusal(caught, versionId, "GET");
            emitCloudTrailEvent("GetObject", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            if (S3Service.isWebsiteErrorDocumentTrigger(e) && isWebsiteRequest(httpHeaders, uriInfo)) {
                Response websiteError = serveWebsiteErrorResponse(bucket, authorization, e);
                if (websiteError != null) {
                    return websiteError;
                }
            }
            return withDeleteMarkerHeaders(xmlErrorResponse(e, bucket), e);
        }
    }

    private Response fullObjectResponse(S3Service.ObjectRead read, ResponseHeaderOverrides overrides,
                                        boolean includeChecksum) {
        byte[] bytes = read.object().getData();
        if (bytes == null) {
            return fullObjectResponse(read.object(), read.body(), overrides, includeChecksum);
        }
        return objectResponseHeaders(Response.ok(bytes), read.object(), overrides, includeChecksum).build();
    }

    /** Streams {@code body}, opened together with {@code obj} by {@link S3Service#openObject}, and closes it. */
    private Response fullObjectResponse(S3Object obj, InputStream body, ResponseHeaderOverrides overrides,
                                        boolean includeChecksum) {
        return StreamingResponses.streamingResponse(body,
                stream -> objectResponseHeaders(Response.ok(stream), obj, overrides, includeChecksum).build());
    }

    /** Applies the standard GetObject response headers derived from {@code obj} to {@code resp}. */
    private Response.ResponseBuilder objectResponseHeaders(Response.ResponseBuilder resp, S3Object obj,
                                                           ResponseHeaderOverrides overrides,
                                                           boolean includeChecksum) {
        return objectResponseHeaders(resp, obj, obj.getSize(), overrides, includeChecksum);
    }

    /** The same headers for a response carrying {@code contentLength} bytes of the object. */
    private Response.ResponseBuilder objectResponseHeaders(Response.ResponseBuilder resp, S3Object obj,
                                                           long contentLength, ResponseHeaderOverrides overrides,
                                                           boolean includeChecksum) {
        resp.header("Content-Type", overrides.contentType() != null ? overrides.contentType() : obj.getContentType())
                .header("Content-Length", contentLength)
                .header("ETag", obj.getETag())
                .header("Last-Modified", rfc822(obj.getLastModified()))
                .header("Accept-Ranges", "bytes");
        if (obj.getVersionId() != null) {
            resp.header("x-amz-version-id", obj.getVersionId());
        }
        appendObjectHeaders(resp, obj, overrides, includeChecksum);
        return resp;
    }

    private Response handleRangeRequest(String bucket, String key, S3Object obj, InputStream body,
                                        String rangeHeader, ResponseHeaderOverrides overrides,
                                        boolean includeChecksum) {
        long totalSize = obj.getSize();
        ByteRange.Resolution resolution = ByteRange.resolve(rangeHeader, totalSize);
        if (resolution.outcome() == ByteRange.Outcome.WHOLE) {
            emitCloudTrailEvent("GetObject", bucket, key, 0L, totalSize, null, null);
            return fullObjectResponse(obj, body, overrides, includeChecksum);
        }
        if (resolution.outcome() == ByteRange.Outcome.NOT_SATISFIABLE) {
            emitCloudTrailEvent("GetObject", bucket, key, 0L, 0L,
                    "InvalidRange", ByteRange.NOT_SATISFIABLE_MESSAGE);
            return invalidRangeResponse(rangeHeader, totalSize);
        }

        ByteRange range = resolution.range();
        emitCloudTrailEvent("GetObject", bucket, key, 0L, range.length(), null, null);
        StreamingOutput stream = output -> {
            try (InputStream in = range.slice(body)) {
                in.transferTo(output);
            }
        };
        Response.ResponseBuilder resp = Response.status(206)
                .entity(stream)
                .header("Content-Range", range.contentRange(totalSize));
        return objectResponseHeaders(resp, obj, range.length(), overrides,
                includeChecksum && rangeCarriesObjectChecksum(range, obj)).build();
    }

    /**
     * Serves part {@code partNumber} of {@code obj}, as GetObject and HeadObject do for a
     * {@code partNumber}: like a range covering that part, with the count of the object's parts when it
     * was uploaded in parts. HeadObject passes no {@code body}. A part of no bytes, which no range
     * describes, is answered as the whole of an empty object would be.
     */
    private Response handlePartRequest(String operation, String bucket, String key, S3Object obj, InputStream body,
                                       String partNumber, String rangeHeader, ResponseHeaderOverrides overrides,
                                       boolean includeChecksum) {
        if (rangeHeader != null) {
            throw new AwsException("InvalidRequest", PartRange.WITH_RANGE_MESSAGE, 400);
        }
        BigInteger requested = PartRange.parsePartNumber(partNumber);
        Optional<PartRange> found = PartRange.of(obj, requested);
        if (found.isEmpty()) {
            emitCloudTrailEvent(operation, bucket, key, 0L, 0L, "InvalidPartNumber", PartRange.NOT_SATISFIABLE_MESSAGE);
            return invalidPartNumberResponse(requested, PartRange.partCount(obj));
        }
        PartRange part = found.get();
        emitCloudTrailEvent(operation, bucket, key, 0L, part.length(), null, null);
        String contentRange = part.contentRange(obj.getSize());
        Function<StreamingOutput, Response> build = stream -> {
            Response.ResponseBuilder resp = Response.status(contentRange != null ? 206 : 200).entity(stream);
            if (contentRange != null) {
                resp.header("Content-Range", contentRange);
            }
            if (part.part() != null) {
                resp.header("x-amz-mp-parts-count", PartRange.partCount(obj));
            }
            objectResponseHeaders(resp, obj, part.length(), overrides, false);
            if (includeChecksum) {
                appendChecksumHeaders(resp, partChecksum(obj, part));
            }
            return resp.build();
        };
        return body == null ? build.apply(null) : StreamingResponses.streamingResponse(part.slice(body), build);
    }

    /**
     * Whether the stored checksum is the checksum of {@code range}: S3 returns a part's checksum for a
     * range aligned with a single part, and the whole of an object stored in one request, or completed
     * from one part, is that part, whose checksum a full-object checksum of the object is. A composite
     * checksum is not that of any one part, nor is a checksum of an object of several parts, so their
     * ranges get none.
     */
    private static boolean rangeCarriesObjectChecksum(ByteRange range, S3Object obj) {
        return range.first() == 0 && range.last() == obj.getSize() - 1 && checksumIsOnlyPartsChecksum(obj);
    }

    /**
     * Whether the stored checksum is that of the object's only part: an object stored in one request, or
     * completed from one part with a full-object checksum. A composite checksum is never one part's own.
     */
    private static boolean checksumIsOnlyPartsChecksum(S3Object obj) {
        S3Checksum checksum = obj.getChecksum();
        return (obj.getParts() == null || obj.getParts().size() <= 1)
                && checksum != null && checksum.getChecksumType() != ChecksumType.COMPOSITE;
    }

    /**
     * The checksum S3 returns with a part: of an object with a composite checksum, the part's own, which
     * the composite is built from, and otherwise the object's when the part is all of the object, as for
     * a range covering it.
     */
    private static S3Checksum partChecksum(S3Object obj, PartRange part) {
        S3Checksum checksum = obj.getChecksum();
        if (checksum != null && checksum.getChecksumType() == ChecksumType.COMPOSITE && part.part() != null) {
            ChecksumAlgorithm algorithm = checksum.algorithm();
            S3Checksum stored = part.part().getChecksum();
            String value = algorithm == null || stored == null ? null : stored.valueFor(algorithm);
            if (value == null) {
                return null;
            }
            S3Checksum partChecksum = new S3Checksum();
            partChecksum.setValueFor(algorithm, value);
            partChecksum.setChecksumType(ChecksumType.COMPOSITE);
            return partChecksum;
        }
        return part.coversObject(obj.getSize()) && checksumIsOnlyPartsChecksum(obj) ? checksum : null;
    }

    private Response websiteObjectResponse(S3Service.ObjectRead read, ResponseHeaderOverrides overrides) {
        try {
            s3Service.requireArchivedObjectReadable(read.object());
        } catch (AwsException e) {
            closeQuietly(read);
            throw e;
        }
        return fullObjectResponse(read, overrides, false);
    }

    private static void closeQuietly(Closeable closeable) {
        try {
            closeable.close();
        } catch (IOException e) {
            LOG.debugv("Failed to close S3 object stream: {0}", e.getMessage());
        }
    }

    private Response invalidRangeResponse(String rangeHeader, long totalSize) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "InvalidRange")
                .elem("Message", ByteRange.NOT_SATISFIABLE_MESSAGE)
                .elem("RangeRequested", rangeHeader)
                .elem("ActualObjectSize", totalSize)
                .elem("RequestId", AwsRequestIds.s3())
                .end("Error")
                .build();
        return Response.status(416)
                .entity(xml)
                .type(MediaType.APPLICATION_XML)
                .header("Content-Range", ByteRange.unsatisfiedContentRange(totalSize))
                .build();
    }

    /** S3's 416 for a part the object does not have, naming the part asked for and how many it has. */
    private static Response invalidPartNumberResponse(BigInteger partNumber, int actualPartCount) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", "InvalidPartNumber")
                .elem("Message", PartRange.NOT_SATISFIABLE_MESSAGE)
                .elem("PartNumberRequested", partNumber.toString())
                .elem("ActualPartCount", actualPartCount)
                .elem("RequestId", AwsRequestIds.s3())
                .end("Error")
                .build();
        return Response.status(416).entity(xml).type(MediaType.APPLICATION_XML).build();
    }

    @HEAD
    @Path("/{bucket}/{key:.+}")
    public Response headObject(@PathParam("bucket") String bucket,
                               @PathParam("key") String key,
                               @QueryParam("versionId") String versionId,
                               @QueryParam("response-content-type") String responseContentType,
                               @QueryParam("response-content-language") String responseContentLanguage,
                               @QueryParam("response-expires") String responseExpires,
                               @QueryParam("response-cache-control") String responseCacheControl,
                               @QueryParam("response-content-disposition") String responseContentDisposition,
                               @QueryParam("response-content-encoding") String responseContentEncoding,
                               @HeaderParam("If-Match") String ifMatch,
                               @HeaderParam("If-None-Match") String ifNoneMatch,
                               @HeaderParam("If-Modified-Since") String ifModifiedSince,
                               @HeaderParam("If-Unmodified-Since") String ifUnmodifiedSince,
                               @HeaderParam("x-amz-checksum-mode") String checksumModeHeader,
                               @Context UriInfo uriInfo,
                               @Context HttpHeaders httpHeaders) {
        S3Service.RequestAuthorization authorization = S3Service.RequestAuthorization.unsigned();
        try {
            S3QueryParams params = new S3QueryParams(uriInfo);
            key = extractObjectKey(uriInfo, bucket, key);
            authorization = requestAuthorization(httpHeaders, uriInfo);
            if (isWebsiteRequest(httpHeaders, uriInfo)) {
                Response websiteResponse = serveWebsiteObject(bucket, key, authorization, false,
                        effectiveScheme(httpHeaders, uriInfo));
                if (websiteResponse != null) {
                    return headOnlyResponse(websiteResponse);
                }
            }
            checkVersionId(bucket, params.first("versionId"));
            // Botocore models no HEAD of an annotation, so a HEAD is HeadObject whatever its query names, as IAM
            // checks it.
            authorizeObjectDataRead(httpHeaders, uriInfo, "HeadObject", bucket, key, versionId, authorization);

            S3Object obj = s3Service.headObject(bucket, key, versionId);
            S3Service.validateSseCustomerAccess(
                    obj,
                    httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                    httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key"),
                    httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
            Response preconditionResponse = checkPreconditions(obj, ifMatch, ifNoneMatch, ifModifiedSince, ifUnmodifiedSince);
            if (preconditionResponse != null) {
                return preconditionResponse;
            }
            ResponseHeaderOverrides overrides = new ResponseHeaderOverrides(
                    responseContentType, responseContentLanguage, responseExpires,
                    responseCacheControl, responseContentDisposition, responseContentEncoding);
            if (overrides.hasAny() && !S3RequestAuthorizationParser.isSigned(httpHeaders, uriInfo)) {
                return xmlErrorResponse(new AwsException("InvalidRequest",
                        "Request specific response headers cannot be used for anonymous GET requests.", 400));
            }
            boolean checksumMode = "ENABLED".equalsIgnoreCase(
                    resolveHeaderOrQueryParam(checksumModeHeader, params.decoded(), "x-amz-checksum-mode"));
            String partNumber = params.first("partNumber");
            if (partNumber != null) {
                return withoutUnallowedHeaders(headOnlyResponse(handlePartRequest("HeadObject", bucket, key, obj,
                        null, partNumber, httpHeaders.getHeaderString("Range"), overrides, checksumMode)),
                        "s3:HeadObject", bucket, key, versionId, httpHeaders, uriInfo, authorization);
            }
            // "If the Range is satisfiable, only the ContentLength is affected in the response. If the
            // Range is not satisfiable, S3 returns a 416." A Range that is not one valid range is ignored.
            long contentLength = obj.getSize();
            boolean checksumDescribesRange = true;
            String rangeHeader = httpHeaders.getHeaderString("Range");
            if (ByteRange.inBytes(rangeHeader) && ByteRange.rangeApplies(
                    httpHeaders.getHeaderString("If-Range"), obj.getETag(), obj.getLastModified())) {
                ByteRange.Resolution resolution = ByteRange.resolve(rangeHeader, obj.getSize());
                if (resolution.outcome() == ByteRange.Outcome.PART) {
                    contentLength = resolution.range().length();
                    checksumDescribesRange = rangeCarriesObjectChecksum(resolution.range(), obj);
                } else if (resolution.outcome() == ByteRange.Outcome.NOT_SATISFIABLE) {
                    emitCloudTrailEvent("HeadObject", bucket, key, 0L, 0L,
                            "InvalidRange", ByteRange.NOT_SATISFIABLE_MESSAGE);
                    return headOnlyResponse(invalidRangeResponse(rangeHeader, obj.getSize()));
                }
            }
            // As on a ranged GetObject, the stored checksum is sent only for a range it describes.
            Response.ResponseBuilder resp = objectResponseHeaders(Response.ok(), obj, contentLength, overrides,
                    checksumDescribesRange && checksumMode);
            emitCloudTrailEvent("HeadObject", bucket, key, 0L, obj.getSize(), null, null);
            return withoutUnallowedHeaders(resp.build(), "s3:HeadObject", bucket, key, versionId, httpHeaders, uriInfo,
                    authorization);
        } catch (AwsException caught) {
            AwsException e = deleteMarkerRefusal(caught, versionId, "HEAD");
            emitCloudTrailEvent("HeadObject", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            if (S3Service.isWebsiteErrorDocumentTrigger(e) && isWebsiteRequest(httpHeaders, uriInfo)) {
                Response websiteError = serveWebsiteErrorResponse(bucket, authorization, e);
                if (websiteError != null) {
                    return headOnlyResponse(websiteError);
                }
            }
            return withDeleteMarkerHeaders(xmlErrorResponse(e, bucket), e);
        }
    }

    // --- CORS preflight ---

    @OPTIONS
    @Path("/{bucket}")
    public Response handleOptionsBucket(@PathParam("bucket") String bucket,
                                         @HeaderParam("Origin") String origin,
                                         @HeaderParam("Access-Control-Request-Method") String requestMethod,
                                         @HeaderParam("Access-Control-Request-Headers") String requestHeadersStr) {
        return handleCorsPreFlight(bucket, origin, requestMethod, requestHeadersStr);
    }

    @OPTIONS
    @Path("/{bucket}/{key:.+}")
    public Response handleOptionsObject(@PathParam("bucket") String bucket,
                                         @PathParam("key") String key,
                                         @HeaderParam("Origin") String origin,
                                         @HeaderParam("Access-Control-Request-Method") String requestMethod,
                                         @HeaderParam("Access-Control-Request-Headers") String requestHeadersStr) {
        return handleCorsPreFlight(bucket, origin, requestMethod, requestHeadersStr);
    }

    private Response handleCorsPreFlight(String bucket, String origin,
                                          String requestMethod, String requestHeadersStr) {
        if (origin == null || origin.isBlank()
                || requestMethod == null || requestMethod.isBlank()) {
            // Not a valid CORS preflight — return a plain 200 with no CORS headers
            return Response.ok().build();
        }
        List<String> requestHeaders = (requestHeadersStr != null && !requestHeadersStr.isBlank())
                ? Arrays.stream(requestHeadersStr.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toList())
                : List.of();

        Optional<S3Service.CorsEvalResult> evalResult =
                s3Service.evaluateCors(bucket, origin, requestMethod, requestHeaders);

        if (evalResult.isEmpty()) {
            String body = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("Error")
                    .elem("Code", "CORSResponse")
                    .elem("Message", "This CORS request is not allowed.")
                    .end("Error")
                    .build();
            return Response.status(403)
                    .entity(body)
                    .type(MediaType.APPLICATION_XML)
                    .build();
        }

        S3Service.CorsEvalResult cors = evalResult.get();
        var builder = Response.ok()
                .header("Access-Control-Allow-Origin", cors.allowedOrigin())
                .header("Access-Control-Allow-Methods", String.join(", ", cors.allowedMethods()));

        if (!"*".equals(cors.allowedOrigin())) {
            builder.header("Access-Control-Allow-Credentials", "true");
        }
        if (cors.maxAgeSeconds() > 0) {
            builder.header("Access-Control-Max-Age", cors.maxAgeSeconds());
        }
        if (cors.allowHeaders() != null) {
            builder.header("Access-Control-Allow-Headers", cors.allowHeaders());
        }
        if (!cors.exposeHeaders().isEmpty()) {
            builder.header("Access-Control-Expose-Headers", String.join(", ", cors.exposeHeaders()));
        }
        return builder.build();
    }

    @DELETE
    @Path("/{bucket}/{key:.+}")
    public Response deleteObject(@PathParam("bucket") String bucket,
                                 @PathParam("key") String key,
                                 @QueryParam("uploadId") String uploadId,
                                 @QueryParam("versionId") String versionId,
                                 @Context UriInfo uriInfo,
                                 @Context HttpHeaders httpHeaders) {
        try {
            S3QueryParams params = new S3QueryParams(uriInfo);
            key = extractObjectKey(uriInfo, bucket, key);
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);

            if (params.has("tagging")) {
                checkVersionId(bucket, params.first("versionId"));
                s3Service.authorizeObjectWrite(bucket, key, versionId, IamAuthorizedActions.actionFor("s3",
                        "DeleteObjectTagging"), authorization, null);
                return withVersionId(Response.noContent(), s3Service.deleteObjectTagging(bucket, key, versionId))
                        .build();
            }
            if (params.has("annotation")) {
                checkVersionId(bucket, params.first("versionId"));
                // The user guide: "The BypassGovernanceRetention permission does not apply to annotation
                // operations", so the bypass header asks for no permission of its own here.
                boolean bypass = "true".equalsIgnoreCase(
                        httpHeaders.getHeaderString("x-amz-bypass-governance-retention"));
                s3Service.authorizeObjectWrite(bucket, key, versionId, IamAuthorizedActions.actionFor("s3",
                        "DeleteObjectAnnotation"), authorization, null);
                return handleDeleteObjectAnnotation(bucket, key, uriInfo, httpHeaders, bypass);
            }
            S3DeleteRefusals.requireNoSubresource(params);
            if (uploadId != null) {
                s3Service.authorizeObjectWrite(bucket, key, S3ObjectActions.forOperation("AbortMultipartUpload"),
                        authorization);
                s3Service.abortMultipartUpload(bucket, key, uploadId);
                return Response.noContent().build();
            }
            rejectUnservedSubresource("DELETE", S3BucketSubresources.ofObjects(), uriInfo);
            checkVersionId(bucket, params.first("versionId"));
            boolean bypass = "true".equalsIgnoreCase(
                    httpHeaders.getHeaderString("x-amz-bypass-governance-retention"));
            String ifMatch = httpHeaders.getHeaderString("If-Match");
            S3DeleteRefusals.requireConditions(httpHeaders::getHeaderString);
            s3Service.authorizeDeleteObject(bucket, key, versionId, authorization);
            if (httpHeaders.getHeaderString(S3DeleteRefusals.BYPASS_HEADER) != null) {
                s3Service.requireObjectLockForBypass(bucket);
            }
            authorizePreconditionReads("s3:DeleteObject", bucket, key, httpHeaders, uriInfo, authorization);
            // The bypass is needed only for a delete that removes a version under a governance lock.
            boolean overrides = bypass && s3Service.deleteOverridesGovernanceRetention(bucket, key, versionId);
            if (overrides && s3Service.checksAccess(authorization)) {
                s3Service.authorizeObjectWrite(bucket, key, governanceBypassAction("DeleteObject"), authorization);
            }
            S3Object result = s3Service.deleteObject(bucket, key, versionId,
                    effectiveBypass(bypass, overrides, authorization), ifMatch);
            var resp = Response.noContent();
            if (result != null) {
                if (result.isDeleteMarker()) {
                    resp.header("x-amz-delete-marker", "true");
                }
                resp.header("x-amz-version-id", result.getVersionId() != null ? result.getVersionId() : "null");
            }
            Response response = resp.build();
            emitCloudTrailEvent("DeleteObject", bucket, key, 0L, 0L, null, null, response);
            return response;
        } catch (AwsException e) {
            emitCloudTrailEvent("DeleteObject", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    // --- Batch Delete (DeleteObjects) ---

    @POST
    @Path("/{bucket}")
    @Produces(MediaType.APPLICATION_XML)
    public Response handleBucketPost(@PathParam("bucket") String bucket,
                                      @HeaderParam("Content-Type") String contentType,
                                      @Context HttpHeaders httpHeaders,
                                      @Context UriInfo uriInfo,
                                      byte[] body) {
        try {
            if (hasQueryParam(uriInfo, "delete")) {
                return handleDeleteObjects(bucket, body, httpHeaders, uriInfo);
            }
            if (browserUpload(contentType)) {
                String effectiveHost = S3VirtualHostFilter.resolveHost(
                        httpHeaders.getHeaderString("Host"),
                        httpHeaders.getHeaderString("X-Forwarded-Host"),
                        uriInfo.getRequestUri());
                boolean virtualHosted = bucket.equalsIgnoreCase(requestContext.getS3VirtualHostBucket());
                return handlePresignedPost(bucket, contentType, body,
                        postObjectBaseUrl(uriInfo, effectiveScheme(httpHeaders, uriInfo), effectiveHost,
                                bucket, virtualHosted));
            }
            if (hasQueryParam(uriInfo, "uploads") || hasQueryParam(uriInfo, "uploadId")) {
                String actualBucket = resolveActualBucket(httpHeaders, uriInfo);
                if (actualBucket != null && !actualBucket.equalsIgnoreCase(bucket)) {
                    LOG.infov("Rerouting misplaced virtual-hosted multipart POST to bucket {0}, key {1}", actualBucket, bucket);
                    MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
                    return handleMultipartPost(actualBucket, bucket,
                            queryParams.getFirst("uploadId"),
                            queryParams.getFirst("versionId"),
                            contentType,
                            httpHeaders.getHeaderString("If-Match"),
                            httpHeaders.getHeaderString("If-None-Match"),
                            httpHeaders,
                            uriInfo,
                            body);
                }
            }
            rejectUnservedSubresource("POST", uriInfo);
            return xmlErrorResponse(new AwsException("InvalidArgument",
                    "POST on bucket requires ?delete parameter.", 400));
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    @POST
    @Path("/{bucket}/{key:.+}")
    @Produces(MediaType.APPLICATION_XML)
    public Response handleMultipartPost(@PathParam("bucket") String bucket,
                                         @PathParam("key") String key,
                                         @QueryParam("uploadId") String uploadId,
                                         @QueryParam("versionId") String versionId,
                                         @HeaderParam("Content-Type") String contentType,
                                         @HeaderParam("If-Match") String ifMatch,
                                         @HeaderParam("If-None-Match") String ifNoneMatch,
                                         @Context HttpHeaders httpHeaders,
                                         @Context UriInfo uriInfo,
                                         byte[] body) {
        try {
            key = extractObjectKey(uriInfo, bucket, key);
            S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);

            if (hasQueryParam(uriInfo, "uploads")) {
                ObjectLockHeaders lock = objectLockHeaders(httpHeaders);
                authorizeObjectCreation(bucket, key, "s3:CreateMultipartUpload", httpHeaders, uriInfo,
                        authorization);
                String initiated = key;
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:CreateMultipartUpload",
                        () -> creationKmsKey(bucket, initiated, httpHeaders::getHeaderString, null), null);
                String multipartWebsiteRedirectLocation = S3Service.validatedWebsiteRedirectLocation(
                        httpHeaders.getHeaderString("x-amz-website-redirect-location"));
                MultipartUpload upload = s3Service.initiateMultipartUpload(bucket, key, contentType,
                        extractUserMetadata(httpHeaders, uriInfo),
                        httpHeaders.getHeaderString("x-amz-checksum-type"),
                        new PutObjectOptions()
                                .withStorageClass(httpHeaders.getHeaderString("x-amz-storage-class"))
                                .withContentDisposition(httpHeaders.getHeaderString("Content-Disposition"))
                                .withContentEncoding(toPersistedContentEncoding(
                                        httpHeaders.getHeaderString("Content-Encoding")))
                                .withCacheControl(httpHeaders.getHeaderString("Cache-Control"))
                                .withWebsiteRedirectLocation(multipartWebsiteRedirectLocation)
                                .withServerSideEncryption(httpHeaders.getHeaderString("x-amz-server-side-encryption"))
                                .withSseKmsKeyId(httpHeaders.getHeaderString(
                                        "x-amz-server-side-encryption-aws-kms-key-id"))
                                .withBucketKeyEnabled(bucketKeyChoice(httpHeaders.getHeaderString(BUCKET_KEY_HEADER)))
                                .withSseKmsEncryptionContext(providedEncryptionContext(httpHeaders))
                                .withSseCustomerAlgorithm(httpHeaders.getHeaderString(
                                        "x-amz-server-side-encryption-customer-algorithm"))
                                .withSseCustomerKey(httpHeaders.getHeaderString(
                                        "x-amz-server-side-encryption-customer-key"))
                                .withSseCustomerKeyMd5(httpHeaders.getHeaderString(
                                        "x-amz-server-side-encryption-customer-key-MD5"))
                                .withChecksumAlgorithm(getChecksumAlgorithm(httpHeaders))
                                .withAcl(httpHeaders.getHeaderString("x-amz-acl"))
                                .withGrantRead(httpHeaders.getHeaderString("x-amz-grant-read"))
                                .withGrantFullControl(httpHeaders.getHeaderString("x-amz-grant-full-control"))
                                .withGrantReadAcp(httpHeaders.getHeaderString("x-amz-grant-read-acp"))
                                .withGrantWriteAcp(httpHeaders.getHeaderString("x-amz-grant-write-acp"))
                                .withObjectLockMode(lock.mode())
                                .withRetainUntilDate(lock.retainUntilDate())
                                .withLegalHoldStatus(lock.legalHoldStatus())
                                .withTagging(UrlEncodedTags.parse(resolveInlineTaggingSource(
                                        httpHeaders.getHeaderString("x-amz-tagging"), uriInfo))));
                String xml = new XmlBuilder()
                        .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                        .start("InitiateMultipartUploadResult", AwsNamespaces.S3)
                        .elem("Bucket", bucket)
                        .elem("Key", key)
                        .elem("UploadId", upload.getUploadId())
                        .end("InitiateMultipartUploadResult")
                        .build();
                Response.ResponseBuilder response = Response.ok(xml);
                if (upload.getChecksumAlgorithm() != null) {
                    response.header("x-amz-checksum-algorithm", upload.getChecksumAlgorithm().name());
                    response.header("x-amz-checksum-type", upload.getChecksumType().name());
                }
                appendServerSideEncryptionHeaders(response, upload);
                appendSseCustomerHeaders(response, upload);
                return response.build();
            }

            if (hasQueryParam(uriInfo, "restore")) {
                checkVersionId(bucket, ResteasyRequests.queryParameters(uriInfo).getFirst("versionId"));
                s3Service.authorizeObjectWrite(bucket, key, S3ObjectActions.forOperation("RestoreObject"),
                        authorization);
                boolean started = s3Service.restoreObject(bucket, key, versionId,
                        new String(body, StandardCharsets.UTF_8));
                return started ? Response.accepted().build() : Response.ok().build();
            }

            // SelectObjectContent is POST ?select&select-type=2, as botocore routes it and IAM checks it, and its
            // request names no version, so it reads the current one.
            if (hasQueryParam(uriInfo, "select")
                    && "2".equals(ResteasyRequests.queryParameters(uriInfo).getFirst("select-type"))) {
                authorizeObjectDataRead(httpHeaders, uriInfo, "SelectObjectContent", bucket, key, null,
                        authorization);
                S3SelectService.DuckCredential duckCredential = selectCredential(httpHeaders, uriInfo, bucket);
                // The object and its metadata are opened as one snapshot, as for GetObject, and the
                // query reads it as the response is written, so the object is never held in memory. The key
                // checked is the snapshot's.
                S3Service.ObjectRead selected = s3Service.openObject(bucket, key, null);
                try {
                    authorizeKmsKeys(httpHeaders, uriInfo, "s3:SelectObjectContent",
                            () -> s3Service.objectKmsKey(selected.object()), null);
                } catch (RuntimeException e) {
                    closeQuietly(selected);
                    throw e;
                }
                S3SelectService.EventStream events = s3SelectService.select(selected, duckCredential,
                        new String(body, StandardCharsets.UTF_8));
                StreamingOutput entity = events::writeTo;
                return Response.ok(entity)
                        .type("application/octet-stream")
                        .build();
            }

            if (uploadId != null) {
                s3Service.authorizeMultipartWrite("CompleteMultipartUpload", bucket, key, uploadId, authorization,
                        conditionContextResolver::uploadKeysReading);
                String completed = key;
                authorizeKmsKeys(httpHeaders, uriInfo, "s3:CompleteMultipartUpload",
                        () -> s3Service.uploadKmsKey(bucket, completed, uploadId), null);
                authorizePreconditionReads("s3:CompleteMultipartUpload", bucket, key, httpHeaders, uriInfo,
                        authorization);
                List<CompletedPart> completedParts = parseCompleteMultipartBody(new String(body, StandardCharsets.UTF_8));
                List<Integer> partNumbers = completedParts.stream().map(CompletedPart::partNumber).toList();
                Response preconditionResponse = checkWritePreconditions(bucket, key, ifMatch, ifNoneMatch);
                if (preconditionResponse != null) {
                    return preconditionResponse;
                }
                String checksumType = httpHeaders.getHeaderString("x-amz-checksum-type");
                S3Checksum expectedChecksum = extractChecksum(httpHeaders);
                S3Object obj = s3Service.completeMultipartUpload(bucket, key, uploadId, partNumbers,
                        completedPartETags(completedParts), completedPartChecksums(completedParts), checksumType,
                        expectedChecksum, multipartObjectSize(httpHeaders, uriInfo), ifMatch, ifNoneMatch);
                String baseUrl = uriInfo.getBaseUri().toString();
                if (baseUrl.endsWith("/")) {
                    baseUrl = baseUrl.substring(0, baseUrl.length() - 1);
                }
                XmlBuilder xmlBuilder = new XmlBuilder()
                        .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                        .start("CompleteMultipartUploadResult", AwsNamespaces.S3)
                        .elem("Location", baseUrl + "/" + bucket + "/" + key)
                        .elem("Bucket", bucket)
                        .elem("Key", key)
                        .elem("ETag", obj.getETag());
                appendChecksumElements(xmlBuilder, obj.getChecksum());
                if (obj.getVersionId() != null) {
                    xmlBuilder.elem("VersionId", obj.getVersionId());
                }
                String xml = xmlBuilder.end("CompleteMultipartUploadResult").build();
                var resp = Response.ok(xml);
                if (obj.getVersionId() != null) {
                    resp.header("x-amz-version-id", obj.getVersionId());
                }
                if (obj.getServerSideEncryption() != null) {
                    resp.header("x-amz-server-side-encryption", obj.getServerSideEncryption());
                }
                if (obj.getSseKmsKeyId() != null) {
                    resp.header("x-amz-server-side-encryption-aws-kms-key-id", obj.getSseKmsKeyId());
                }
                appendBucketKeyHeader(resp, obj);
                appendSseCustomerHeaders(resp, obj);
                return resp.build();
            }

            return xmlErrorResponse(new AwsException("InvalidArgument",
                    "POST requires either ?uploads, ?uploadId, ?restore or ?select parameter.", 400));
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response handleDeleteObjects(String bucket, byte[] body, HttpHeaders httpHeaders, UriInfo uriInfo) {
        XmlParser.XmlElement document =
                XmlParser.parseDocumentElementTree(new String(body, StandardCharsets.UTF_8));
        List<XmlParser.KeyVersion> entries = S3DeleteRefusals.requireBatch(document);
        XmlParser.XmlElement quietElement = document.child("Quiet");
        boolean quiet = quietElement != null && "true".equals(quietElement.rawText());

        boolean bypass = "true".equalsIgnoreCase(
                httpHeaders.getHeaderString("x-amz-bypass-governance-retention"));

        S3Service.RequestAuthorization authorization = requestAuthorization(httpHeaders, uriInfo);
        s3Service.authorizeSignedRequest(authorization);
        String iamCredential = iamCredential(httpHeaders, uriInfo);
        List<XmlParser.KeyVersion> authorizedEntries = new ArrayList<>();
        List<S3Service.DeleteError> authorizationErrors = new ArrayList<>();
        // With an access check on, an entry may bypass a lock only when the bypass was checked for it,
        // so a lock set after the checks is refused rather than bypassed unchecked.
        boolean checked = s3Service.checksAccess(authorization)
                || (config.services().iam().enforcementEnabled() && iamCredential != null);
        Set<XmlParser.KeyVersion> bypassingEntries = new HashSet<>();
        for (XmlParser.KeyVersion entry : entries) {
            try {
                List<String> deletions = entryDeletions(entry);
                List<String> reads = entryPreconditionReads(entry);
                authorizeDeleteEntryIdentity(iamCredential, bucket, entry.key(), deletions, reads);
                for (String deletion : deletions) {
                    s3Service.authorizeObjectWrite(bucket, entry.key(), deletion, authorization);
                }
                for (String read : reads) {
                    s3Service.authorizePreconditionRead(bucket, entry.key(), read, authorization);
                }
                boolean overrides = bypass && s3Service.deleteOverridesGovernanceRetention(
                        bucket, entry.key(), entry.versionId());
                if (overrides) {
                    // The bypass is a permission of its own, so IAM evaluates it against the caller's
                    // policies as it does the delete, not only the bucket-policy check that follows.
                    String bypassAction = governanceBypassAction("DeleteObjects");
                    authorizeEntryIdentity(iamCredential, bypassAction, bucket, entry.key());
                    s3Service.authorizeObjectWrite(bucket, entry.key(), bypassAction, authorization);
                }
                S3DeleteRefusals.requireEntry(entry);
                if (checked ? overrides : bypass) {
                    bypassingEntries.add(entry);
                }
                authorizedEntries.add(entry);
            } catch (AwsException e) {
                authorizationErrors.add(new S3Service.DeleteError(
                        entry.key(), entry.versionId(), e.getErrorCode(), e.getMessage()));
            }
        }

        // Asked once the caller may delete an entry, as the answer tells whether the bucket has Object Lock.
        if (!authorizedEntries.isEmpty() && httpHeaders.getHeaderString(S3DeleteRefusals.BYPASS_HEADER) != null) {
            s3Service.requireObjectLockForBypass(bucket);
        }
        S3Service.DeleteObjectsResult result =
                s3Service.deleteObjects(bucket, authorizedEntries, bypassingEntries::contains);
        S3AccessLogFilter.deletedObjects(currentVertxRequest, result.deleted());

        XmlBuilder builder = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("DeleteResult", AwsNamespaces.S3);
        if (!quiet) {
            for (S3Service.DeleteResult d : result.deleted()) {
                builder.start("Deleted").elem("Key", d.key());
                if (d.versionId() != null) {
                    builder.elem("VersionId", d.versionId());
                }
                if (d.deleteMarker()) {
                    builder.elem("DeleteMarker", true);
                    if (d.deleteMarkerVersionId() != null) {
                        builder.elem("DeleteMarkerVersionId", d.deleteMarkerVersionId());
                    }
                }
                builder.end("Deleted");
            }
        }
        for (S3Service.DeleteError e : authorizationErrors) {
            appendDeleteError(builder, e);
        }
        for (S3Service.DeleteError e : result.errors()) {
            appendDeleteError(builder, e);
        }
        builder.end("DeleteResult");
        return Response.ok(builder.build()).type(MediaType.APPLICATION_XML).build();
    }

    // An entry naming a version reports it back, so a batch naming several versions of one key
    // says which of them failed.
    private static void appendDeleteError(XmlBuilder builder, S3Service.DeleteError error) {
        builder.start("Error").elem("Key", error.key());
        if (error.versionId() != null) {
            builder.elem("VersionId", error.versionId());
        }
        builder.elem("Code", error.code())
               .elem("Message", error.message())
               .end("Error");
    }

    /**
     * The action the IAM table gives the header of {@code operation} that bypasses governance-mode retention
     * ({@code x-amz-bypass-governance-retention}), which the S3 API reference says needs its own permission.
     */
    private static String governanceBypassAction(String operation) {
        return IamAuthorizedActions.governanceBypass("s3", operation)
                .map(IamAuthorizedActions.GovernanceBypass::action)
                .orElseThrow(() -> new IllegalStateException("The IAM authorized action map gives S3's " + operation
                        + " no governance bypass action"));
    }

    /**
     * Checks a PutObject, CopyObject or CreateMultipartUpload, as {@code operation}, against the bucket
     * policy as the enforcement filter checks it against identity policies: s3:PutObject, and the action
     * each setting it applies to the new object needs besides it (see
     * {@link S3ObjectActions#settingActions}), offered the condition keys the request carries, as the request
     * condition key table reads them for {@code operation} (no Object Lock key, see
     * {@link S3ObjectActions#objectCreationConditions}), its tags, and the ARN of the KMS key its encryption header names
     * by its ID or an alias, found in the bucket's Region, where S3 reads it
     * ({@link IamConditionContextResolver#withFoundResourceArns}, {@link S3Service#creationKmsKey}); and the tagging
     * action its tags need, offered the keys
     * the tag-on-create table gives that action ({@link RequestTagChecks}). An anonymous creation that a
     * public bucket ACL admits may apply its settings (see {@link S3Service#authorizeObjectCreationSetting}).
     */
    private void authorizeObjectCreation(String bucket, String key, String operation, HttpHeaders httpHeaders,
                                         UriInfo uriInfo, S3Service.RequestAuthorization authorization) {
        if (!s3Service.checksAccess(authorization)) {
            return;
        }
        Optional<RequestTagChecks> tags = RequestTagChecks.of(operation, httpHeaders::getHeaderString,
                ResteasyRequests.queryParameters(uriInfo), null);
        List<String> actions = S3ObjectActions.settingActions(operation, httpHeaders::getHeaderString);
        Map<String, List<String>> carried = conditionContextResolver.withFoundResourceArns(operation,
                S3ObjectActions.objectCreationConditions(operation, httpHeaders::getHeaderString), null,
                s3Service.findBucketRegion(bucket).orElse(null));
        for (Map<String, List<String>> conditions : withRequestTags(carried,
                tags.map(RequestTagChecks::own).orElse(List.of()))) {
            s3Service.authorizeObjectWrite(bucket, key, null, IamAuthorizedActions.actionFor("s3",
                    operation.substring(operation.indexOf(':') + 1)), authorization, conditions);
            for (String action : actions) {
                s3Service.authorizeObjectCreationSetting(bucket, key, action, authorization, conditions);
            }
        }
        authorizeTaggingChecks(bucket, key, tags.map(RequestTagChecks::tagging).orElse(List.of()), authorization,
                (action, context) -> context, (action, context) -> { });
    }

    /**
     * Authorizes each tagging action a creation needs for each set of tags: {@code identity} first, where the caller's
     * identity policies are checked here, then the bucket's policy. The tagging action is offered its tag keys alone, as
     * the enforcement filter offers them, plus what {@code offered} adds to each context.
     */
    private void authorizeTaggingChecks(String bucket, String key, List<RequestTagChecks.TaggingCheck> checks,
                                        S3Service.RequestAuthorization authorization,
                                        BiFunction<String, Map<String, List<String>>, Map<String, List<String>>> offered,
                                        BiConsumer<String, Map<String, List<String>>> identity) {
        for (RequestTagChecks.TaggingCheck check : checks) {
            for (Map<String, List<String>> tagContext : check.contexts()) {
                Map<String, List<String>> context = offered.apply(check.action(), tagContext);
                identity.accept(check.action(), context);
                s3Service.authorizeObjectCreationSetting(bucket, key, check.action(),
                        authorization.withoutRequestKeys(), context);
            }
        }
    }

    /**
     * {@code conditions} with the keys the tag-on-create table gives the request's own action for its tags
     * ({@code own}, see {@link RequestTagChecks#own}), once for each reading of them, so each is checked;
     * {@code conditions} alone where it gives none. A null map stands for no keys.
     */
    private static List<Map<String, List<String>>> withRequestTags(Map<String, List<String>> conditions,
                                                                   List<Map<String, List<String>>> own) {
        if (own.isEmpty()) {
            return Collections.singletonList(conditions);
        }
        return own.stream().map(keys -> {
            Map<String, List<String>> merged = conditions == null ? new LinkedHashMap<>()
                    : new LinkedHashMap<>(conditions);
            merged.putAll(keys);
            return merged;
        }).toList();
    }

    /**
     * The bypass a DeleteObject or PutObjectRetention passes to S3Service. With no access check on, the
     * header as sent. With one on, only for a request that {@code overrides} a governance lock and whose
     * bypass permission was checked: S3's own check approves it in the handler, for every request under
     * {@code enforce-auth} and an anonymous one under IAM enforcement, and IAM's in IamEnforcementFilter,
     * which records its decision in RequestContext. A lock set after the checks is then refused, not
     * bypassed without the permission.
     */
    private boolean effectiveBypass(boolean bypass, boolean overrides, S3Service.RequestAuthorization authorization) {
        return effectiveBypass(bypass, overrides, s3Service.checksAccess(authorization),
                requestContext.getIamGovernanceBypass());
    }

    // Package-private for unit testing.
    static boolean effectiveBypass(boolean bypass, boolean overrides, boolean s3Checks, Boolean iamDecision) {
        if (!s3Checks && iamDecision == null) {
            return bypass;
        }
        return bypass && overrides && !Boolean.FALSE.equals(iamDecision);
    }

    /**
     * Authorizes against the bucket policy the read of the object that a request of {@code operation}, as
     * {@code <namespace>:<Operation>}, setting a precondition in a header compares against, as the action the S3 user
     * guide names for it ({@link IamAuthorizedActions#headerPreconditionActions}, as IamEnforcementFilter reads it): a
     * PutObject, CopyObject or CompleteMultipartUpload carrying If-Match needs s3:GetObject, as does a DeleteObject
     * carrying an ETag in it, while If-Match: * needs only the delete. IamEnforcementFilter checks the caller's
     * identity policies for it.
     */
    private void authorizePreconditionReads(String operation, String bucket, String key, HttpHeaders headers,
                                            UriInfo uriInfo, S3Service.RequestAuthorization authorization) {
        for (String needed : IamAuthorizedActions.headerPreconditionActions(operation, headers::getHeaderString,
                uriInfo.getQueryParameters()::containsKey)) {
            s3Service.authorizePreconditionRead(bucket, key, needed, authorization);
        }
    }

    /**
     * The actions one DeleteObjects entry is deleted as, those the file gives the operation on each entry
     * ({@link IamAuthorizedActions#perEntry}), each chosen by whether the entry names its version member:
     * s3:DeleteObject, or s3:DeleteObjectVersion for an entry naming a VersionId. A file giving none is refused rather
     * than letting each entry be deleted unchecked.
     */
    private static List<String> entryDeletions(XmlParser.KeyVersion entry) {
        List<IamAuthorizedActions.PerEntry> perEntry = IamAuthorizedActions.perEntry(DELETE_OBJECTS);
        if (perEntry.isEmpty()) {
            throw new IllegalStateException("The IAM authorized action map gives " + DELETE_OBJECTS
                    + " no action on each entry");
        }
        return perEntry.stream()
                .map(each -> each.actionFor(each.versionMember() != null
                        && entry.element(each.versionMember()) != null))
                .toList();
    }

    /**
     * The actions the preconditions one DeleteObjects entry sets in its own elements need beside its deletion
     * ({@link IamAuthorizedActions#preconditions}): s3:GetObject for an ETag, none for an ETag of *.
     */
    private static List<String> entryPreconditionReads(XmlParser.KeyVersion entry) {
        return IamAuthorizedActions.preconditions(DELETE_OBJECTS).stream()
                .filter(precondition -> precondition.entries() != null
                        && precondition.setBy(entry.element(precondition.member())))
                .map(IamAuthorizedActions.Precondition::action)
                .toList();
    }

    /**
     * Evaluates the caller's identity policies for one DeleteObjects entry, which IamEnforcementFilter
     * cannot do: S3 has no s3:DeleteObjects action, the keys arrive only in the request body, and a
     * denial answers that one key with an {@code <Error>} rather than refusing the whole request.
     * Each entry needs the actions it is deleted as ({@link #entryDeletions}), then those its preconditions
     * need ({@link #entryPreconditionReads}).
     *
     * <p>No resource-policy decision is passed, so the filter resolves the bucket policy itself, with
     * its own global condition keys, as it does for a single-key delete. S3's error for a denied entry
     * reads "Access Denied", not the filter's message for a whole-request denial.
     */
    private void authorizeDeleteEntryIdentity(String iamCredential, String bucket, String key, List<String> deletions,
                                              List<String> reads) {
        for (String action : deletions) {
            authorizeEntryIdentity(iamCredential, action, bucket, key);
        }
        for (String action : reads) {
            authorizeEntryIdentity(iamCredential, action, bucket, key);
        }
    }

    /**
     * Evaluates one action on one DeleteObjects entry's object, and first on the object through the access point the
     * request is made through ({@link AccessPointRequests#through}), as a single key's delete is checked on both, each
     * with its own tags ({@link IamEnforcementFilter#authorizeEntryResource}); a denial is answered as S3 does per key.
     */
    private void authorizeEntryIdentity(String iamCredential, String action, String bucket, String key) {
        String object = S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key);
        try {
            for (String resource : throughRequestAccessPoint(object)) {
                iamEnforcementFilter.authorizeEntryResource(iamCredential, action, resource);
            }
        } catch (AwsException e) {
            if ("AccessDenied".equals(e.getErrorCode())) {
                throw new AwsException("AccessDenied", "Access Denied", 403);
            }
            throw e;
        }
    }

    private Response handleListParts(String bucket, String key, String uploadId,
                                      Integer maxPartsParam, String partNumberMarkerParam) {
        MultipartUpload upload = s3Service.listParts(bucket, key, uploadId);
        int maxPartsLimit = (maxPartsParam != null && maxPartsParam > 0) ? maxPartsParam : 1000;
        int markerValue = 0;
        if (partNumberMarkerParam != null && !partNumberMarkerParam.isBlank()) {
            try {
                markerValue = Integer.parseInt(partNumberMarkerParam.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        final int marker = markerValue;

        List<Part> sortedParts = upload.getParts().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .filter(e -> e.getKey() > marker)
                .limit(maxPartsLimit + 1L)
                .map(Map.Entry::getValue)
                .toList();

        boolean truncated = sortedParts.size() > maxPartsLimit;
        List<Part> page = truncated ? sortedParts.subList(0, maxPartsLimit) : sortedParts;
        String nextMarker = truncated ? String.valueOf(page.getLast().getPartNumber()) : null;

        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ListPartsResult", AwsNamespaces.S3)
                .elem("Bucket", bucket)
                .elem("Key", key)
                .elem("UploadId", uploadId)
                .elem("PartNumberMarker", String.valueOf(marker))
                .elem("MaxParts", maxPartsLimit)
                .elem("IsTruncated", truncated);
        if (truncated) {
            xml.elem("NextPartNumberMarker", nextMarker);
        }
        for (Part part : page) {
            xml.start("Part")
               .elem("PartNumber", part.getPartNumber())
               .elem("LastModified", ISO_FORMAT.format(part.getLastModified()))
               .elem("ETag", part.getETag())
               .elem("Size", part.getSize())
               .end("Part");
        }
        String ownerAccountId = upload.getOwnerAccountId() != null
                ? upload.getOwnerAccountId() : s3Service.getBucketOwnerAccountId(bucket);
        String initiatorAccountId = upload.getInitiatorAccountId() != null
                ? upload.getInitiatorAccountId() : ownerAccountId;
        xml.start("Initiator")
           .elem("ID", AwsCanonicalUserId.forAccount(initiatorAccountId))
           .elem("DisplayName", S3Service.DEFAULT_OWNER_DISPLAY_NAME)
           .end("Initiator")
           .start("Owner")
           .elem("ID", AwsCanonicalUserId.forAccount(ownerAccountId))
           .elem("DisplayName", S3Service.DEFAULT_OWNER_DISPLAY_NAME)
           .end("Owner")
           .elem("StorageClass", upload.getStorageClass());
        xml.end("ListPartsResult");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleListMultipartUploads(String bucket, UriInfo uriInfo) {
        MultivaluedMap<String, String> params = ResteasyRequests.queryParameters(uriInfo);
        String prefix = params.getFirst("prefix");
        String delimiter = params.getFirst("delimiter");
        String keyMarker = params.getFirst("key-marker");
        String uploadIdMarker = params.getFirst("upload-id-marker");
        String encodingType = params.getFirst("encoding-type");
        String maxUploads = params.getFirst("max-uploads");
        int max = resolveMaxUploads(maxUploads);
        S3Service.ListMultipartUploadsResult result =
                s3Service.listMultipartUploads(bucket, prefix, delimiter, keyMarker, uploadIdMarker, max);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ListMultipartUploadsResult", AwsNamespaces.S3)
                .elem("Bucket", bucket)
                .elem("KeyMarker", maybeEncode(keyMarker == null ? "" : keyMarker, encodingType))
                .elem("UploadIdMarker", uploadIdMarker == null ? "" : uploadIdMarker)
                .elem("Prefix", maybeEncode(prefix, encodingType))
                .elem("Delimiter", maybeEncode(delimiter, encodingType))
                .elem("MaxUploads", max)
                .elem("IsTruncated", result.isTruncated());
        if (encodingType != null) {
            xml.elem("EncodingType", encodingType);
        }
        if (result.isTruncated()) {
            xml.elem("NextKeyMarker", maybeEncode(result.nextKeyMarker(), encodingType))
               .elem("NextUploadIdMarker", result.nextUploadIdMarker());
        }
        for (S3Service.MultipartListingEntry entry : result.entries()) {
            MultipartUpload upload = entry.upload();
            if (upload == null) {
                xml.start("CommonPrefixes").elem("Prefix", maybeEncode(entry.key(), encodingType))
                   .end("CommonPrefixes");
                continue;
            }
            xml.start("Upload")
               .elem("Key", maybeEncode(upload.getKey(), encodingType))
               .elem("UploadId", upload.getUploadId())
               .elem("Initiated", ISO_FORMAT.format(upload.getInitiated()))
               .end("Upload");
        }
        xml.end("ListMultipartUploadsResult");
        return Response.ok(xml.build()).build();
    }

    private static int resolveMaxUploads(String value) {
        return resolveListingLimit(value, "max-uploads", 1000,
                "Argument max-uploads must be a non-negative integer");
    }

    private record CompletedPart(int partNumber, String eTag, S3Checksum checksum) {}

    private List<CompletedPart> parseCompleteMultipartBody(String xml) {
        if (xml == null || xml.isEmpty()) {
            throw emptyCompleteMultipartXml();
        }
        // The extraction keeps the parts read before a parse error, so a cut-off body is refused here.
        if (xml.isBlank() || XmlBodies.isMalformed(xml)) {
            throw malformedCompleteMultipartXml();
        }
        List<Map<String, String>> parts = XmlParser.extractGroups(xml, "Part");
        if (parts.isEmpty()) {
            if (!"CompleteMultipartUpload".equals(XmlParser.rootElementName(xml))) {
                throw malformedCompleteMultipartXml();
            }
            throw emptyCompleteMultipartXml();
        }
        List<CompletedPart> completedParts = new ArrayList<>();
        for (Map<String, String> part : parts) {
            int partNumber;
            try {
                partNumber = Integer.parseInt(part.getOrDefault("PartNumber", "").trim());
            } catch (NumberFormatException e) {
                throw malformedCompleteMultipartXml();
            }
            String eTag = part.getOrDefault("ETag", "").trim();
            S3Checksum checksum = new S3Checksum();
            for (ChecksumAlgorithm algorithm : ChecksumAlgorithm.values()) {
                checksum.setValueFor(algorithm, part.get("Checksum" + algorithm.name()));
            }
            completedParts.add(new CompletedPart(partNumber, eTag, checksum.hasAnyValue() ? checksum : null));
        }
        return completedParts;
    }

    private static AwsException malformedCompleteMultipartXml() {
        return new AwsException("MalformedXML", "The XML you provided was not well-formed.", 400);
    }

    private static AwsException emptyCompleteMultipartXml() {
        return new AwsException("InvalidRequest", "You must specify at least one part", 400);
    }

    private Map<Integer, S3Checksum> completedPartChecksums(List<CompletedPart> parts) {
        Map<Integer, S3Checksum> checksums = new HashMap<>();
        for (CompletedPart part : parts) {
            if (part.checksum() != null) {
                checksums.put(part.partNumber(), part.checksum());
            }
        }
        return checksums;
    }

    private Map<Integer, String> completedPartETags(List<CompletedPart> parts) {
        Map<Integer, String> eTags = new HashMap<>();
        for (CompletedPart part : parts) {
            eTags.put(part.partNumber(), part.eTag());
        }
        return eTags;
    }

    // --- Versioning Operations ---

    private Response handlePutBucketVersioning(String bucket, byte[] body) {
        String xml = xmlBody(body);
        String status = XmlParser.extractFirst(xml, "Status", null);
        if (status == null) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed.", 400);
        }
        s3Service.putBucketVersioning(bucket, status);
        return Response.ok().build();
    }

    private Response handlePutBucketAbac(String bucket, byte[] body) {
        s3Service.putBucketAbac(bucket, abacStatus(body));
        return Response.ok().build();
    }

    /**
     * The {@code Status} of a PutBucketAbac body, which must be a whole XML document whose root is {@code AbacStatus}
     * holding one {@code Status} of text alone; anything else, a broken document or markup inside {@code Status}
     * among it, is {@code MalformedXML}, the bucket's status left as it was.
     */
    private static String abacStatus(byte[] body) {
        Element root;
        try {
            root = XmlParser.parseDocument(body).getDocumentElement();
        } catch (Exception malformed) {
            // A body no parser reads whole is not the document PutBucketAbac takes; AWS answers it MalformedXML.
            throw S3Service.malformedAbacXml();
        }
        List<Element> statuses = new ArrayList<>();
        for (Node child = root.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element element && "Status".equals(element.getLocalName())) {
                statuses.add(element);
            }
        }
        if (!"AbacStatus".equals(root.getLocalName()) || statuses.size() != 1) {
            throw S3Service.malformedAbacXml();
        }
        Element status = statuses.getFirst();
        for (Node child = status.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof Element) {
                throw S3Service.malformedAbacXml();
            }
        }
        return status.getTextContent();
    }

    private Response handleGetBucketAbac(String bucket) {
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("AbacStatus", AwsNamespaces.S3)
                .elem("Status", s3Service.getBucketAbac(bucket))
                .end("AbacStatus")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleGetBucketVersioning(String bucket) {
        String status = s3Service.getBucketVersioning(bucket);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("VersioningConfiguration", AwsNamespaces.S3);
        if (status != null) {
            xml.elem("Status", status);
        }
        xml.end("VersioningConfiguration");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private Response handleListObjectVersions(String bucket, String prefix, String delimiter, String maxKeys,
                                              String keyMarker, String versionIdMarker, String encodingType,
                                              HttpHeaders httpHeaders) {
        if (hasText(versionIdMarker) && !hasText(keyMarker)) {
            throw new AwsException("InvalidArgument",
                    "A version-id marker cannot be specified without a key marker.", 400);
        }
        int max = resolveMaxKeys(maxKeys);
        S3Service.ListVersionsResult result =
                s3Service.listObjectVersions(bucket, prefix, delimiter, max, keyMarker, versionIdMarker);
        boolean includeRestoreStatus = includesRestoreStatus(httpHeaders);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ListVersionsResult", AwsNamespaces.S3)
                .elem("Name", bucket)
                .elem("Prefix", maybeEncode(prefix, encodingType))
                .elem("KeyMarker", maybeEncode(keyMarker, encodingType))
                // Version ids are opaque, so they are echoed verbatim like ContinuationToken.
                .elem("VersionIdMarker", versionIdMarker);
        if (delimiter != null) {
            xml.elem("Delimiter", maybeEncode(delimiter, encodingType));
        }
        xml.elem("MaxKeys", max)
           .elem("IsTruncated", result.isTruncated());
        if (result.isTruncated()) {
            xml.elem("NextKeyMarker", maybeEncode(result.nextKeyMarker(), encodingType));
            xml.elem("NextVersionIdMarker", result.nextVersionIdMarker());
        }
        for (S3Object obj : result.versions()) {
            if (obj.isDeleteMarker()) {
                xml.start("DeleteMarker")
                   .elem("Key", maybeEncode(obj.getKey(), encodingType))
                   .elem("VersionId", obj.getVersionId() != null ? obj.getVersionId() : "null")
                   .elem("IsLatest", obj.isLatest())
                   .elem("LastModified", ISO_FORMAT.format(obj.getLastModified()))
                   .end("DeleteMarker");
            } else {
                xml.start("Version")
                   .elem("Key", maybeEncode(obj.getKey(), encodingType))
                   .elem("VersionId", obj.getVersionId() != null ? obj.getVersionId() : "null")
                   .elem("IsLatest", obj.isLatest())
                   .elem("LastModified", ISO_FORMAT.format(obj.getLastModified()))
                   .elem("ETag", obj.getETag())
                   .elem("Size", obj.getSize())
                   .elem("StorageClass", obj.getStorageClass());
                if (includeRestoreStatus) {
                    appendRestoreStatus(xml, obj);
                }
                xml.end("Version");
            }
        }
        for (String cp : result.commonPrefixes()) {
            xml.start("CommonPrefixes")
               .elem("Prefix", maybeEncode(cp, encodingType))
               .end("CommonPrefixes");
        }
        if (encodingType != null) {
            xml.elem("EncodingType", encodingType);
        }
        xml.end("ListVersionsResult");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    private static boolean includesRestoreStatus(HttpHeaders httpHeaders) {
        String optionalAttributes = httpHeaders.getHeaderString("x-amz-optional-object-attributes");
        return optionalAttributes != null && Arrays.stream(optionalAttributes.split(","))
                .map(String::trim).anyMatch("RestoreStatus"::equals);
    }

    private void appendRestoreStatus(XmlBuilder xml, S3Object obj) {
        S3Service.RestoreStatus restore = s3Service.restoreStatus(obj);
        if (restore != null) {
            xml.start("RestoreStatus")
               .elem("IsRestoreInProgress", restore.inProgress());
            if (restore.expiryDate() != null) {
                xml.elem("RestoreExpiryDate", DateTimeFormatter.ISO_INSTANT.format(restore.expiryDate()));
            }
            xml.end("RestoreStatus");
        }
    }

    // --- Notification Configuration ---

    private Response handleGetBucketNotification(String bucket) {
        try {
            NotificationConfiguration config = s3Service.getBucketNotificationConfiguration(bucket);
            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("NotificationConfiguration", AwsNamespaces.S3);
            for (QueueNotification qn : config.getQueueConfigurations()) {
                xml.start("QueueConfiguration")
                   .elem("Id", qn.id())
                   .elem("Queue", qn.queueArn());
                for (String event : qn.events()) {
                    xml.elem("Event", event);
                }
                appendFilterRules(xml, qn.filterRules());
                xml.end("QueueConfiguration");
            }
            for (TopicNotification tn : config.getTopicConfigurations()) {
                xml.start("TopicConfiguration")
                   .elem("Id", tn.id())
                   .elem("Topic", tn.topicArn());
                for (String event : tn.events()) {
                    xml.elem("Event", event);
                }
                appendFilterRules(xml, tn.filterRules());
                xml.end("TopicConfiguration");
            }
            for (LambdaNotification ln : config.getLambdaFunctionConfigurations()) {
                xml.start("CloudFunctionConfiguration")
                   .elem("Id", ln.id())
                   .elem("CloudFunction", ln.functionArn());
                for (String event : ln.events()) {
                    xml.elem("Event", event);
                }
                appendFilterRules(xml, ln.filterRules());
                xml.end("CloudFunctionConfiguration");
            }
            if (config.isEventBridgeEnabled()) {
                xml.start("EventBridgeConfiguration").end("EventBridgeConfiguration");
            }
            xml.end("NotificationConfiguration");
            return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response handlePutBucketNotification(String bucket, byte[] body, boolean skipDestinationValidation) {
        try {
            String xml = new String(body, StandardCharsets.UTF_8);
            NotificationConfiguration config = new NotificationConfiguration();

            for (ParsedNotificationGroup parsed : parseNotificationGroups(xml, "QueueConfiguration", "Queue")) {
                config.getQueueConfigurations().add(
                        new QueueNotification(parsed.id, parsed.arn, parsed.events, parsed.filterRules));
            }
            for (ParsedNotificationGroup parsed : parseNotificationGroups(xml, "TopicConfiguration", "Topic")) {
                config.getTopicConfigurations().add(
                        new TopicNotification(parsed.id, parsed.arn, parsed.events, parsed.filterRules));
            }
            for (ParsedNotificationGroup parsed : parseNotificationGroups(xml, "LambdaFunctionConfiguration", "LambdaFunctionArn")) {
                config.getLambdaFunctionConfigurations().add(
                        new LambdaNotification(parsed.id, parsed.arn, parsed.events, parsed.filterRules));
            }
            for (ParsedNotificationGroup parsed : parseNotificationGroups(xml, "CloudFunctionConfiguration", "CloudFunction")) {
                config.getLambdaFunctionConfigurations().add(
                        new LambdaNotification(parsed.id, parsed.arn, parsed.events, parsed.filterRules));
            }

            config.setEventBridgeEnabled(parseEventBridgeConfiguration(xml));

            s3Service.putBucketNotificationConfiguration(bucket, config, skipDestinationValidation);
            return Response.ok().build();
        } catch (AwsException e) {
            return xmlErrorResponse(e, bucket);
        }
    }

    private static boolean parseEventBridgeConfiguration(String xml) {
        if (!"NotificationConfiguration".equals(XmlParser.rootElementName(xml))) {
            throw new AwsException("MalformedXML", "The XML you provided was not well-formed.", 400);
        }
        List<String> children = XmlParser.childElementNames(xml, "NotificationConfiguration");
        long eventBridgeConfigurations = children.stream()
                .filter("EventBridgeConfiguration"::equals)
                .count();
        if (eventBridgeConfigurations > 1) {
            throw new AwsException("MalformedXML", "The XML you provided was not well-formed.", 400);
        }
        return eventBridgeConfigurations == 1;
    }

    private record ParsedNotificationGroup(String id, String arn, List<String> events,
                                            List<FilterRule> filterRules) {}

    private static List<ParsedNotificationGroup> parseNotificationGroups(
            String xml, String groupElement, String arnElement) {
        List<ParsedNotificationGroup> result = new ArrayList<>();
        if (xml == null || xml.isEmpty()) {
            return result;
        }
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(xml);
            while (reader.hasNext()) {
                int event = reader.next();
                if (event == XMLStreamConstants.START_ELEMENT && groupElement.equals(reader.getLocalName())) {
                    ParsedNotificationGroup parsed = readNotificationGroup(reader, groupElement, arnElement);
                    if (parsed.arn() != null && !parsed.events().isEmpty()) {
                        result.add(parsed);
                    }
                }
            }
            reader.close();
        } catch (Exception ignored) {
        }
        return result;
    }

    private static ParsedNotificationGroup readNotificationGroup(
            XMLStreamReader reader, String groupElement, String arnElement) throws XMLStreamException {
        String id = "";
        String arn = null;
        List<String> events = new ArrayList<>();
        List<FilterRule> filterRules = new ArrayList<>();
        int depth = 1;

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String local = reader.getLocalName();
                if (depth == 1 && "Id".equals(local)) {
                    id = reader.getElementText();
                } else if (depth == 1 && arnElement.equals(local)) {
                    arn = reader.getElementText();
                } else if (depth == 1 && "Event".equals(local)) {
                    events.add(reader.getElementText());
                } else if ("FilterRule".equals(local)) {
                    FilterRule rule = readFilterRule(reader);
                    if (rule != null) {
                        filterRules.add(rule);
                    }
                } else {
                    depth++;
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                String local = reader.getLocalName();
                if (groupElement.equals(local) && depth == 1) {
                    break;
                }
                depth--;
            }
        }

        return new ParsedNotificationGroup(id, arn, events, filterRules);
    }

    private static FilterRule readFilterRule(XMLStreamReader reader) throws XMLStreamException {
        String name = null;
        String value = null;
        int depth = 1;

        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                String local = reader.getLocalName();
                if (depth == 1 && "Name".equals(local)) {
                    name = reader.getElementText();
                } else if (depth == 1 && "Value".equals(local)) {
                    value = reader.getElementText();
                } else {
                    depth++;
                }
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                if ("FilterRule".equals(reader.getLocalName()) && depth == 1) {
                    break;
                }
                depth--;
            }
        }

        return name != null && value != null ? new FilterRule(name, value) : null;
    }

    private static void appendFilterRules(XmlBuilder xml, List<FilterRule> rules) {
        if (rules == null || rules.isEmpty()) return;
        xml.start("Filter").start("S3Key");
        for (FilterRule rule : rules) {
            xml.start("FilterRule")
               .elem("Name", rule.name())
               .elem("Value", rule.value())
               .end("FilterRule");
        }
        xml.end("S3Key").end("Filter");
    }

    /**
     * Strips the {@code aws-chunked} token from a {@code Content-Encoding} value before persisting it.
     * {@code aws-chunked} is a transfer-protocol marker used by AWS SDK v2 streaming uploads and is not
     * a real content encoding. For example, {@code gzip,aws-chunked} persists as {@code gzip};
     * a value of only {@code aws-chunked} persists as {@code null}.
     */
    private static String toPersistedContentEncoding(String contentEncoding) {
        if (contentEncoding == null) {
            return null;
        }
        String[] tokens = contentEncoding.split(",");
        StringBuilder result = new StringBuilder();
        for (String token : tokens) {
            String trimmed = token.trim();
            if (!trimmed.equalsIgnoreCase("aws-chunked")) {
                if (!result.isEmpty()) {
                    result.append(",");
                }
                result.append(trimmed);
            }
        }
        return result.isEmpty() ? null : result.toString();
    }

    // --- AWS Chunked Decoding ---

    /**
     * The object data of an upload body, read as it arrives. A streaming payload, and any aws-chunked
     * body that declares {@code x-amz-trailer}, is decoded from its framing on the way through so the
     * trailing checksum can be checked. A Content-Encoding naming aws-chunked without either of those
     * does not guarantee framing, so that body is read whole, failing with EntityTooLarge past the most
     * one array holds, and kept as sent when it does not decode.
     */
    private InputStream decodedBody(InputStream body, String contentEncoding, String contentSha256,
                                    String trailer) {
        InputStream raw = body != null ? body : InputStream.nullInputStream();
        boolean awsChunked = namesAwsChunked(contentEncoding);
        if (declaresStreamingPayload(contentSha256) || (awsChunked && trailer != null && !trailer.isBlank())) {
            return new AwsChunkedInputStream(raw, trailerChecksumAlgorithm(trailer));
        }
        if (awsChunked) {
            byte[] whole = S3Service.readWithin(raw, S3Service.MAX_IN_MEMORY_OBJECT_SIZE, readSoFar -> LOG.warnv(
                    "Rejecting an aws-chunked body of more than {0} bytes: sent without a streaming x-amz-content-sha256 or an x-amz-trailer, it is read whole to be decoded",
                    S3Service.MAX_IN_MEMORY_OBJECT_SIZE));
            return new ByteArrayInputStream(decodeAwsChunked(whole, contentEncoding, contentSha256));
        }
        return raw;
    }

    /**
     * Rejects an upload that declares more data than {@code maxSize} before any of it is read. An
     * aws-chunked body declares its data in {@code x-amz-decoded-content-length}, since its
     * Content-Length also counts the framing. A body that declares no size, or a size that is not a
     * number, is held to the limit as it is read. Returns that size, or -1 for none.
     */
    static long requireDeclaredSizeWithin(HttpHeaders httpHeaders, String contentEncoding, String contentSha256,
                                          long maxSize) {
        long size = declaredBodySize(httpHeaders, contentEncoding, contentSha256);
        if (size > maxSize) {
            throw S3Service.entityTooLarge(size, maxSize);
        }
        return size;
    }

    /** The size the request declares for its body, or -1 when it declares none it can be read as. */
    static long declaredBodySize(HttpHeaders httpHeaders, String contentEncoding, String contentSha256) {
        boolean awsChunked = declaresStreamingPayload(contentSha256) || namesAwsChunked(contentEncoding);
        String declared = httpHeaders.getHeaderString(awsChunked ? "x-amz-decoded-content-length" : "Content-Length");
        if (declared == null) {
            return -1;
        }
        try {
            return Long.parseLong(declared.trim());
        } catch (NumberFormatException ignored) {
            // Not a size, so the body is read without one.
            return -1;
        }
    }

    private static Long multipartObjectSize(HttpHeaders httpHeaders, UriInfo uriInfo) {
        String name = "x-amz-mp-object-size";
        String value = httpHeaders != null ? httpHeaders.getHeaderString(name) : null;
        MultivaluedMap<String, String> queryParams = value == null && uriInfo != null
                ? ResteasyRequests.queryParameters(uriInfo) : null;
        if (queryParams != null) {
            for (Map.Entry<String, List<String>> entry : queryParams.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                    value = entry.getValue().getFirst();
                    break;
                }
            }
        }
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        long size;
        try {
            size = Long.parseLong(normalized);
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidRequest", "Value for x-amz-mp-object-size header is invalid: '"
                    + normalized + "'", 400);
        }
        if (size < 0) {
            throw new AwsException("InvalidRequest", "Value for x-amz-mp-object-size header is less than zero: '"
                    + normalized + "'", 400);
        }
        return size;
    }

    private static String trailerHeader(HttpHeaders httpHeaders, S3QueryParams params) {
        return resolveHeaderOrQueryParam(httpHeaders.getHeaderString("x-amz-trailer"), params.decoded(), "x-amz-trailer");
    }

    /** The whole of a body that is small by nature, such as a subresource's XML. */
    private static byte[] readWholeBody(InputStream body) {
        if (body == null) {
            return new byte[0];
        }
        try {
            return body.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read the request body", e);
        }
    }

    /**
     * Decodes aws-chunked transfer encoding used by AWS SDK v2 with SigV4 chunk signing.
     * Format: hex-size;chunk-signature=sig\r\n data \r\n ... 0;chunk-signature=sig\r\n
     */
    private byte[] decodeAwsChunked(byte[] body, String contentEncoding, String contentSha256) {
        boolean declaresStreamingPayload = declaresStreamingPayload(contentSha256);
        boolean isAwsChunked = declaresStreamingPayload || namesAwsChunked(contentEncoding);
        if (!isAwsChunked) {
            return body;
        }
        if (declaresStreamingPayload) {
            // A streaming payload is always framed, so a body that breaks the framing is rejected
            // rather than stored with its chunk headers as the object's content.
            try (AwsChunkedInputStream decoded = new AwsChunkedInputStream(new ByteArrayInputStream(body))) {
                return decoded.readAllBytes();
            } catch (AwsException e) {
                LOG.debugv("Rejecting malformed aws-chunked body: {0}", e.getMessage());
                throw e;
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to decode an aws-chunked body", e);
            }
        }

        // Without that declaration, a Content-Encoding naming aws-chunked does not guarantee
        // framing, so a body that does not decode is kept as sent.
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            String raw = new String(body, StandardCharsets.ISO_8859_1);
            int pos = 0;
            boolean complete = false;
            while (pos < raw.length()) {
                int lineEnd = raw.indexOf('\n', pos);
                if (lineEnd < 0) break;
                String line = raw.substring(pos, lineEnd).trim();
                int semiColon = line.indexOf(';');
                String hexSize = semiColon >= 0 ? line.substring(0, semiColon) : line;
                int chunkSize = Integer.parseInt(hexSize.trim(), 16);
                if (chunkSize == 0) {
                    complete = true;
                    break;
                }

                int dataStart = lineEnd + 1;
                byte[] chunkData = new byte[chunkSize];
                System.arraycopy(body, dataStart, chunkData, 0, chunkSize);
                out.write(chunkData);

                pos = dataStart + chunkSize;
                if (pos < raw.length() && raw.charAt(pos) == '\r') pos++;
                if (pos < raw.length() && raw.charAt(pos) == '\n') pos++;
            }
            if (!complete) {
                throw new IllegalArgumentException("aws-chunked body ends before its final chunk");
            }
            return out.toByteArray();
        } catch (Exception e) {
            LOG.debugv("Failed to decode aws-chunked body, using raw: {0}", e.getMessage());
            return body;
        }
    }

    /** Whether a Content-Encoding names aws-chunked, alone or with other codings. */
    private static boolean namesAwsChunked(String contentEncoding) {
        return contentEncoding != null && contentEncoding.toLowerCase(Locale.ROOT).contains("aws-chunked");
    }

    /** Whether x-amz-content-sha256 declares a streaming payload, which is always aws-chunked. */
    static boolean declaresStreamingPayload(String contentSha256) {
        return "STREAMING-AWS4-HMAC-SHA256-PAYLOAD".equals(contentSha256)
                || "STREAMING-AWS4-HMAC-SHA256-PAYLOAD-TRAILER".equals(contentSha256)
                || "STREAMING-AWS4-ECDSA-P256-SHA256-PAYLOAD".equals(contentSha256)
                || "STREAMING-AWS4-ECDSA-P256-SHA256-PAYLOAD-TRAILER".equals(contentSha256)
                || "STREAMING-UNSIGNED-PAYLOAD-TRAILER".equals(contentSha256);
    }

    /**
     * S3's CreateBucket region rules, the same in every partition: every regional endpoint but
     * {@code us-east-1} requires a constraint naming exactly its region and answers
     * {@code IllegalLocationConstraintException} otherwise, including for a {@code us-east-1}
     * constraint, so in a China or GovCloud deployment the constraint is de facto required; the
     * {@code us-east-1} endpoint takes any constraint but its own, which is
     * {@code InvalidLocationConstraint}. The S3 model backs the us-east-1 rules on its own:
     * {@code us-east-1} is the one region missing from the {@code BucketLocationConstraint} enum,
     * and {@code GetBucketLocationOutput} gives buckets in {@code us-east-1} a null constraint. The
     * exact error codes and messages come from moto's {@code aws_verified} CreateBucket tests.
     */
    static String bucketRegionForCreate(String locationConstraint, String endpointRegion) {
        boolean globalEndpoint = US_EAST_1.equals(endpointRegion);
        if (isLegacyEuLocationConstraint(locationConstraint)) {
            // The older name of eu-west-1, still accepted: "Configurations using the value EU will
            // create a bucket in eu-west-1" (CreateBucketConfiguration in the S3 API reference).
            locationConstraint = EU_WEST_1;
        }
        if (locationConstraint == null) {
            if (!globalEndpoint) {
                throw new AwsException("IllegalLocationConstraintException",
                        "The unspecified location constraint is incompatible for the region specific "
                                + "endpoint this request was sent to.", 400);
            }
            return US_EAST_1;
        }
        if (!globalEndpoint && !locationConstraint.equalsIgnoreCase(endpointRegion)) {
            throw new AwsException("IllegalLocationConstraintException",
                    "The " + locationConstraint + " location constraint is incompatible for the region "
                            + "specific endpoint this request was sent to.", 400);
        }
        if (US_EAST_1.equalsIgnoreCase(locationConstraint)) {
            throw new AwsException("InvalidLocationConstraint",
                    "The specified location-constraint is not valid.", 400);
        }
        return locationConstraint;
    }

    // --- Bucket Location ---

    private Response handleGetBucketLocation(String bucket) {
        String location = s3Service.getBucketLocation(bucket);
        String xml;
        // Null only for us-east-1, in every partition (GetBucketLocationOutput in the S3 model).
        if (location == null || US_EAST_1.equals(location)) {
            xml = "<LocationConstraint xmlns=\"" + AwsNamespaces.S3 + "\"/>";
        } else {
            xml = new XmlBuilder()
                    .start("LocationConstraint", AwsNamespaces.S3)
                    .raw(XmlBuilder.escape(location))
                    .end("LocationConstraint")
                    .build();
        }
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    // --- Bucket Tagging ---

    private Response handlePutBucketTagging(String bucket, byte[] body) {
        String xml = xmlBody(body);
        XmlTags.requireDistinctKeys(xml, "Tag", "Key");
        Map<String, String> tags = XmlTags.parse(xml, "Tag", "Key", "Value");
        s3Service.putBucketTaggingOutsideAbac(bucket, tags);
        return Response.noContent().build();
    }

    private Response handleGetBucketTagging(String bucket) {
        Map<String, String> tags = s3Service.getBucketTagging(bucket);
        if (tags.isEmpty()) {
            throw new AwsException("NoSuchTagSet", "The TagSet does not exist", 404);
        }
        return Response.ok(buildTaggingXml(tags)).type(MediaType.APPLICATION_XML).build();
    }

    // --- Metrics Configurations ---

    private Response handlePutBucketMetricsConfiguration(String bucket, UriInfo uriInfo, byte[] body) {
        String id = requireMetricsId(uriInfo);
        S3MetricsConfiguration configuration =
                S3MetricsConfiguration.parse(new String(body, StandardCharsets.UTF_8));
        // AWS rejects a body whose Id disagrees with the id in the query string.
        if (!id.equals(configuration.id())) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our "
                            + "published schema", 400);
        }
        s3Service.putBucketMetricsConfiguration(bucket, id, configuration.innerXml());
        return Response.noContent().build();
    }

    /**
     * The id identifies the configuration, so a request without one is refused rather than guessed
     * at. AWS's own answer here was not verified, so floci gives one rejection for both verbs.
     */
    private String requireMetricsId(UriInfo uriInfo) {
        String id = ResteasyRequests.queryParameters(uriInfo).getFirst("id");
        if (id == null) {
            throw new AwsException("InvalidArgument", "The metrics id must be specified.", 400);
        }
        return id;
    }

    // --- Intelligent-Tiering Configurations ---

    private Response handlePutBucketIntelligentTieringConfiguration(String bucket, UriInfo uriInfo,
                                                                    byte[] body) {
        String id = requireIntelligentTieringId(uriInfo);
        String xml = body == null ? null : new String(body, StandardCharsets.UTF_8);
        S3IntelligentTieringConfiguration configuration =
                S3IntelligentTieringConfiguration.parse(xml);
        // AWS rejects a body whose Id disagrees with the id in the query string.
        if (!id.equals(configuration.id())) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our "
                            + "published schema", 400);
        }
        s3Service.putBucketIntelligentTieringConfiguration(bucket, id, configuration.innerXml());
        return Response.noContent().build();
    }

    /**
     * The id identifies the configuration, so a request without one is refused rather than guessed
     * at, mirroring the metrics subresource.
     */
    private String requireIntelligentTieringId(UriInfo uriInfo) {
        String id = ResteasyRequests.queryParameters(uriInfo).getFirst("id");
        if (id == null) {
            throw new AwsException("InvalidArgument",
                    "The intelligent-tiering configuration id must be specified.", 400);
        }
        return id;
    }

    // --- Analytics Configurations ---

    private Response handlePutBucketAnalyticsConfiguration(String bucket, UriInfo uriInfo, byte[] body) {
        String id = requireAnalyticsId(uriInfo);
        String xml = body == null ? null : new String(body, StandardCharsets.UTF_8);
        S3AnalyticsConfiguration configuration = S3AnalyticsConfiguration.parse(xml);
        // AWS rejects a body whose Id disagrees with the id in the query string.
        if (!id.equals(configuration.id())) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our "
                            + "published schema", 400);
        }
        s3Service.putBucketAnalyticsConfiguration(bucket, id, configuration.innerXml());
        return Response.noContent().build();
    }

    /**
     * The id identifies the configuration, so a request without one is refused rather than guessed
     * at, mirroring the metrics subresource.
     */
    private String requireAnalyticsId(UriInfo uriInfo) {
        String id = ResteasyRequests.queryParameters(uriInfo).getFirst("id");
        if (id == null) {
            throw new AwsException("InvalidArgument",
                    "The analytics configuration id must be specified.", 400);
        }
        return id;
    }

    // --- Inventory Configurations ---

    private Response handlePutBucketInventoryConfiguration(String bucket, UriInfo uriInfo, byte[] body) {
        String id = requireInventoryId(uriInfo);
        String xml = body == null ? null : new String(body, StandardCharsets.UTF_8);
        S3InventoryConfiguration configuration = S3InventoryConfiguration.parse(xml);
        // AWS rejects a body whose Id disagrees with the id in the query string.
        if (!id.equals(configuration.id())) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our "
                            + "published schema", 400);
        }
        s3Service.putBucketInventoryConfiguration(bucket, id, configuration.innerXml());
        return Response.noContent().build();
    }

    /**
     * The id identifies the configuration, so a request without one is refused rather than guessed
     * at, mirroring the metrics subresource.
     */
    private String requireInventoryId(UriInfo uriInfo) {
        String id = ResteasyRequests.queryParameters(uriInfo).getFirst("id");
        if (id == null) {
            throw new AwsException("InvalidArgument",
                    "The inventory configuration id must be specified.", 400);
        }
        return id;
    }

    // --- Object Tagging ---

    private Response handlePutObjectTagging(String bucket, String key, String versionId, byte[] body) {
        Map<String, String> tags = parseTaggingXml(new String(body, StandardCharsets.UTF_8));
        return withVersionId(Response.ok(), s3Service.putObjectTagging(bucket, key, versionId, tags)).build();
    }

    private static Map<String, String> parseTaggingXml(String xml) {
        // The S3 API reference for PutObjectTagging and POST Object gives the document as Tagging holding a TagSet of
        // Tags, and an object at most 10 tags; a document that does not parse whole, or lacks that shape, is MalformedXML.
        XmlParser.XmlElement root = XmlParser.parseDocumentElementTree(xml);
        if (root == null || !"Tagging".equals(root.name()) || root.child("TagSet") == null) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema", 400);
        }
        // S3's model requires a tag's Value, so a tag lacking one fails its schema; <Value/> is an empty value.
        if (XmlParser.extractGroups(xml, "Tag").stream().anyMatch(tag -> !tag.containsKey("Value"))) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema", 400);
        }
        XmlTags.requireDistinctKeys(xml, "Tag", "Key");
        // Read as IAM reads them for the check (XmlTags#parse), so the tags stored are the tags checked.
        return UrlEncodedTags.requireWithinLimit(XmlTags.parse(xml, "Tag", "Key", "Value"));
    }

    /**
     * Authorizes the tags a POST upload sets as a PutObject's x-amz-tagging header is ({@link #authorizeObjectCreation}):
     * the upload's own action, which the form credential's policies were offered the keys of the tags for with the
     * rest of its checks, by the bucket's policy too, and the tagging action the tag-on-create table gives them, by both.
     * {@code conditions} are the upload's own with those keys, and {@code signing} how the form is signed, whose keys
     * the tagging action takes as the upload's own check has them.
     */
    private void authorizePostTags(String bucket, String key, RequestTagChecks checks, String formCredential,
                                   String region, String sessionToken, RequestSigning signing,
                                   Map<String, List<String>> conditions) {
        boolean signed = formCredential != null;
        S3Service.RequestAuthorization authorization = fromHere(signed
                ? new S3Service.RequestAuthorization(true, SigV4CredentialScope.accessKeyId(formCredential).orElse(""),
                        sessionToken)
                : S3Service.RequestAuthorization.unsigned());
        String resource = S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key);
        if (!checks.own().isEmpty()) {
            s3Service.authorizeObjectWrite(bucket, key, null, IamAuthorizedActions.postObjectFields(), authorization,
                    conditions);
        }
        authorizeTaggingChecks(bucket, key, checks.tagging(), authorization,
                (action, context) -> signing == null ? context
                        : IamConditionContextResolver.withSigningKeys(context, signing, List.of(action)),
                (action, context) -> {
                    if (signed) {
                        iamEnforcementFilter.authorizePostObjectTagging(formCredential, action, resource, region,
                                context);
                    }
                });
    }

    private Response handleGetObjectTagging(String bucket, String key, String versionId) {
        S3Service.ObjectTaggingResult tagging = s3Service.getObjectTaggingResult(bucket, key, versionId);
        return withVersionId(Response.ok(buildTaggingXml(tagging.tags())), tagging.versionId())
                .type(MediaType.APPLICATION_XML).build();
    }

    /** {@code resp} with the id of the version a request acted on, when that version has one. */
    private static Response.ResponseBuilder withVersionId(Response.ResponseBuilder resp, String versionId) {
        return versionId != null ? resp.header("x-amz-version-id", versionId) : resp;
    }

    private String buildTaggingXml(Map<String, String> tags) {
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Tagging", AwsNamespaces.S3)
                .start("TagSet");
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            xml.start("Tag")
               .elem("Key", entry.getKey())
               .elem("Value", entry.getValue())
               .end("Tag");
        }
        xml.end("TagSet").end("Tagging");
        return xml.build();
    }

    // --- Object Annotations ---

    private Response handlePutObjectAnnotation(String bucket, String key, byte[] body,
                                               UriInfo uriInfo, HttpHeaders httpHeaders) {
        try {
            // Strip aws-chunked framing when present, like the PutObject path this handler
            // mirrors: a streaming-signed request otherwise persists its framing bytes as
            // the annotation payload.
            byte[] payload = decodeAwsChunked(body != null ? body : new byte[0],
                    httpHeaders.getHeaderString("Content-Encoding"),
                    httpHeaders.getHeaderString("x-amz-content-sha256"));
            MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
            String annotationName = queryParams.getFirst("annotationName");
            String versionId = queryParams.getFirst("versionId");
            String algorithmHeader = getChecksumAlgorithm(httpHeaders);
            ChecksumAlgorithm algorithm = ChecksumAlgorithm.fromWireValue(algorithmHeader);
            validateChecksumHeaders(httpHeaders, uriInfo, payload);
            ObjectAnnotation annotation = s3Service.putObjectAnnotation(bucket, key, annotationName,
                    versionId, payload, httpHeaders.getHeaderString("x-amz-object-if-match"), algorithm);
            Response.ResponseBuilder response = Response.ok(putObjectAnnotationXml(annotation))
                    .type(MediaType.APPLICATION_XML)
                    .header("ETag", annotation.getETag());
            if (annotation.getVersionId() != null) {
                response.header("x-amz-object-version-id", annotation.getVersionId());
            }
            appendAnnotationChecksumHeaders(response, annotation);
            appendAnnotationSseHeader(response, annotation);
            emitCloudTrailEvent("PutObjectAnnotation", bucket, key, payload.length, 0L, null, null);
            return response.build();
        } catch (AwsException e) {
            emitCloudTrailEvent("PutObjectAnnotation", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response handleGetObjectAnnotation(String bucket, String key,
                                               UriInfo uriInfo, HttpHeaders httpHeaders) {
        try {
            MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
            String annotationName = queryParams.getFirst("annotationName");
            String versionId = queryParams.getFirst("versionId");
            ObjectAnnotation annotation = s3Service.getObjectAnnotation(bucket, key, annotationName, versionId);
            byte[] payload = s3Service.readObjectAnnotationPayload(annotation);
            Response.ResponseBuilder response = Response.ok((Object) payload)
                    .type(MediaType.APPLICATION_OCTET_STREAM)
                    .header("Content-Length", payload.length)
                    .header("ETag", annotation.getETag())
                    .header("Last-Modified", rfc822(annotation.getLastModified()));
            // No Accept-Ranges: range requests are not honored on annotation payloads.
            if (annotation.getVersionId() != null) {
                response.header("x-amz-object-version-id", annotation.getVersionId());
            }
            if ("ENABLED".equalsIgnoreCase(resolveHeaderOrQueryParam(httpHeaders, uriInfo, "x-amz-checksum-mode"))) {
                appendAnnotationChecksumHeaders(response, annotation);
            }
            appendAnnotationSseHeader(response, annotation);
            emitCloudTrailEvent("GetObjectAnnotation", bucket, key, 0L, payload.length, null, null);
            return response.build();
        } catch (AwsException e) {
            emitCloudTrailEvent("GetObjectAnnotation", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response handleListObjectAnnotations(String bucket, String key, UriInfo uriInfo) {
        try {
            MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
            String versionId = queryParams.getFirst("versionId");
            String prefix = queryParams.getFirst("annotation-prefix");
            String token = queryParams.getFirst("continuation-token");
            String maxRaw = queryParams.getFirst("max-annotation-results");
            Integer max = null;
            if (maxRaw != null && !maxRaw.isBlank()) {
                try {
                    max = Integer.parseInt(maxRaw);
                } catch (NumberFormatException e) {
                    throw new AwsException("InvalidArgument",
                            "max-annotation-results must be an integer.", 400);
                }
            }
            S3Service.ListObjectAnnotationsResult result =
                    s3Service.listObjectAnnotations(bucket, key, prefix, max, token, versionId);
            XmlBuilder xml = new XmlBuilder()
                    .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                    .start("ListObjectAnnotationsOutput", AwsNamespaces.S3)
                    .start("Annotations");
            for (ObjectAnnotation annotation : result.annotations()) {
                xml.start("AnnotationEntry")
                   .elem("AnnotationName", annotation.getAnnotationName())
                   .elem("ChecksumAlgorithm", annotation.getChecksumAlgorithm())
                   .elem("ETag", annotation.getETag())
                   .elem("LastModified", ISO_SECONDS_FORMAT.format(annotation.getLastModified()))
                   .elem("Size", annotation.getSize())
                   .end("AnnotationEntry");
            }
            xml.end("Annotations")
               .elem("Bucket", bucket)
               .elem("Key", key);
            if (prefix != null) {
                xml.elem("AnnotationPrefix", prefix);
            }
            xml.elem("MaxAnnotationResults", result.maxAnnotationResults())
               .elem("AnnotationCount", result.annotations().size())
               .elem("IsTruncated", result.isTruncated());
            if (token != null) {
                xml.elem("ContinuationToken", token);
            }
            if (result.isTruncated()) {
                xml.elem("NextContinuationToken", result.nextContinuationToken());
            }
            xml.end("ListObjectAnnotationsOutput");
            Response.ResponseBuilder response = Response.ok(xml.build()).type(MediaType.APPLICATION_XML);
            String versionIdOfPage = result.annotations().isEmpty()
                    ? versionId : result.annotations().get(0).getVersionId();
            if (versionIdOfPage != null) {
                response.header("x-amz-object-version-id", versionIdOfPage);
            }
            emitCloudTrailEvent("ListObjectAnnotations", bucket, key, 0L, 0L, null, null);
            return response.build();
        } catch (AwsException e) {
            emitCloudTrailEvent("ListObjectAnnotations", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response handleDeleteObjectAnnotation(String bucket, String key,
                                                  UriInfo uriInfo, HttpHeaders httpHeaders,
                                                  boolean bypassGovernance) {
        try {
            MultivaluedMap<String, String> queryParams = ResteasyRequests.queryParameters(uriInfo);
            String annotationName = queryParams.getFirst("annotationName");
            String versionId = queryParams.getFirst("versionId");
            String parentVersionId = s3Service.deleteObjectAnnotation(bucket, key, annotationName, versionId,
                    httpHeaders.getHeaderString("x-amz-object-if-match"), bypassGovernance);
            Response.ResponseBuilder response = Response.noContent();
            if (parentVersionId != null) {
                response.header("x-amz-object-version-id", parentVersionId);
            }
            emitCloudTrailEvent("DeleteObjectAnnotation", bucket, key, 0L, 0L, null, null);
            return response.build();
        } catch (AwsException e) {
            emitCloudTrailEvent("DeleteObjectAnnotation", bucket, key, 0L, 0L, e.getErrorCode(), e.getMessage());
            return xmlErrorResponse(e, bucket);
        }
    }

    private String putObjectAnnotationXml(ObjectAnnotation annotation) {
        return new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("PutObjectAnnotationOutput", AwsNamespaces.S3)
                .elem("Key", annotation.getKey())
                .elem("AnnotationName", annotation.getAnnotationName())
                .end("PutObjectAnnotationOutput")
                .build();
    }

    private void appendAnnotationChecksumHeaders(Response.ResponseBuilder response, ObjectAnnotation annotation) {
        if (annotation.getChecksumAlgorithm() == null || annotation.getChecksumValue() == null) {
            return;
        }
        response.header(ObjectAnnotation.checksumHeaderName(annotation.getChecksumAlgorithm()), annotation.getChecksumValue())
                .header("x-amz-checksum-type", "FULL_OBJECT");
    }

    private void appendAnnotationSseHeader(Response.ResponseBuilder response, ObjectAnnotation annotation) {
        if (annotation.getServerSideEncryption() != null) {
            response.header("x-amz-server-side-encryption", annotation.getServerSideEncryption());
        }
    }

    // --- Object Lock Configuration ---

    private Response handlePutObjectLockConfiguration(String bucket, byte[] body) {
        String xml = xmlBody(body);
        String mode = XmlParser.extractFirst(xml, "Mode", null);
        String daysStr = XmlParser.extractFirst(xml, "Days", null);
        String yearsStr = XmlParser.extractFirst(xml, "Years", null);
        String unit = null;
        int value = 0;
        if (daysStr != null) {
            unit = "Days";
            value = Integer.parseInt(daysStr);
        } else if (yearsStr != null) {
            unit = "Years";
            value = Integer.parseInt(yearsStr);
        }
        s3Service.putObjectLockConfiguration(bucket, mode, unit, value);
        return Response.ok().build();
    }

    private Response handleGetObjectLockConfiguration(String bucket) {
        ObjectLockRetention retention =
                s3Service.getObjectLockConfiguration(bucket);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("ObjectLockConfiguration", AwsNamespaces.S3)
                .elem("ObjectLockEnabled", "Enabled");
        if (retention != null) {
            xml.start("Rule").start("DefaultRetention")
               .elem("Mode", retention.mode());
            if ("Days".equals(retention.unit())) {
                xml.elem("Days", retention.value());
            } else {
                xml.elem("Years", retention.value());
            }
            xml.end("DefaultRetention").end("Rule");
        }
        xml.end("ObjectLockConfiguration");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // --- Object Retention ---

    // The RetainUntilDate of a <Retention> body, null when it has none, which removes the retention.
    private static Instant retentionRetainUntil(String xml) {
        String dateStr = XmlParser.extractFirst(xml, "RetainUntilDate", null);
        try {
            return dateStr != null ? Instant.parse(dateStr) : null;
        } catch (DateTimeParseException | IllegalArgumentException e) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed.", 400);
        }
    }

    private Response handlePutObjectRetention(String bucket, String key, String versionId, String xml,
                                               boolean bypass) {
        String mode = XmlParser.extractFirst(xml, "Mode", null);
        Instant retainUntil = retentionRetainUntil(xml);
        s3Service.putObjectRetention(bucket, key, versionId, mode, retainUntil, bypass);
        return Response.ok().build();
    }

    private Response handleGetObjectRetention(String bucket, String key, String versionId) {
        S3Object obj = s3Service.getObjectRetention(bucket, key, versionId);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Retention", AwsNamespaces.S3)
                .elem("Mode", obj.getObjectLockMode());
        if (obj.getRetainUntilDate() != null) {
            xml.elem("RetainUntilDate", ISO_SECONDS_FORMAT.format(obj.getRetainUntilDate()));
        }
        xml.end("Retention");
        return Response.ok(xml.build()).type(MediaType.APPLICATION_XML).build();
    }

    // --- Legal Hold ---

    private Response handlePutObjectLegalHold(String bucket, String key, String versionId, byte[] body) {
        String xml = xmlBody(body);
        String status = XmlParser.extractFirst(xml, "Status", null);
        if (status == null) {
            return xmlErrorResponse(new AwsException("MalformedXML",
                    "The XML you provided was not well-formed.", 400));
        }
        s3Service.putObjectLegalHold(bucket, key, versionId, status);
        return Response.ok().build();
    }

    private Response handleGetObjectLegalHold(String bucket, String key, String versionId) {
        S3Object obj = s3Service.getObjectLegalHold(bucket, key, versionId);
        String xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("LegalHold", AwsNamespaces.S3)
                .elem("Status", obj.getLegalHoldStatus())
                .end("LegalHold")
                .build();
        return Response.ok(xml).type(MediaType.APPLICATION_XML).build();
    }

    private record ResponseHeaderOverrides(
            String contentType,
            String contentLanguage,
            String expires,
            String cacheControl,
            String contentDisposition,
            String contentEncoding) {
        boolean hasAny() {
            return contentType != null || contentLanguage != null || expires != null
                    || cacheControl != null || contentDisposition != null || contentEncoding != null;
        }

        ResponseHeaderOverrides {
            // Real S3 ignores empty `response-*` values; @QueryParam binds "?foo=" as "" rather than null.
            contentType = emptyToNull(contentType);
            contentLanguage = emptyToNull(contentLanguage);
            expires = emptyToNull(expires);
            cacheControl = emptyToNull(cacheControl);
            contentDisposition = emptyToNull(contentDisposition);
            contentEncoding = emptyToNull(contentEncoding);
        }

        private static String emptyToNull(String s) {
            return s == null || s.isEmpty() ? null : s;
        }
    }

    // PutObject's response body is empty — body-describing headers and x-amz-meta-*
    // must not be emitted, or SDK clients will try to decompress and fail.
    private void appendPutObjectResponseHeaders(Response.ResponseBuilder resp, S3Object obj) {
        if (obj.getStorageClass() != null) {
            resp.header("x-amz-storage-class", obj.getStorageClass());
        }
        if (obj.getServerSideEncryption() != null) {
            resp.header("x-amz-server-side-encryption", obj.getServerSideEncryption());
        }
        if (obj.getSseKmsKeyId() != null) {
            resp.header("x-amz-server-side-encryption-aws-kms-key-id", obj.getSseKmsKeyId());
        }
        appendBucketKeyHeader(resp, obj);
        appendSseCustomerHeaders(resp, obj);
        appendChecksumHeaders(resp, obj.getChecksum());
        appendLockHeaders(resp, obj);
        appendExpirationHeader(resp, obj);
    }

    // includeChecksum must be false for a range the stored checksum does not describe:
    // obj.getChecksum() is the whole-object checksum, which does not match the range bytes
    // returned. SDKs that validate it against the received body fail. Real S3 omits it there.
    private void appendObjectHeaders(Response.ResponseBuilder resp, S3Object obj, ResponseHeaderOverrides overrides,
                                     boolean includeChecksum) {
        if (obj.getStorageClass() != null) {
            resp.header("x-amz-storage-class", obj.getStorageClass());
        }
        S3Service.RestoreStatus restore = s3Service.restoreStatus(obj);
        if (restore != null) {
            String header = "ongoing-request=\"" + restore.inProgress() + "\"";
            if (restore.expiryDate() != null) {
                header += ", expiry-date=\"" + rfc822(restore.expiryDate()) + "\"";
            }
            resp.header("x-amz-restore", header);
        }
        String contentEncoding = overrides.contentEncoding() != null ? overrides.contentEncoding() : obj.getContentEncoding();
        if (contentEncoding != null) {
            resp.header("Content-Encoding", contentEncoding);
        }
        String contentDisposition = overrides.contentDisposition() != null ? overrides.contentDisposition() : obj.getContentDisposition();
        if (contentDisposition != null) {
            resp.header("Content-Disposition", contentDisposition);
        }
        String cacheControl = overrides.cacheControl() != null ? overrides.cacheControl() : obj.getCacheControl();
        if (cacheControl != null) {
            resp.header("Cache-Control", cacheControl);
        }
        if (obj.getWebsiteRedirectLocation() != null) {
            resp.header("x-amz-website-redirect-location", obj.getWebsiteRedirectLocation());
        }
        if (obj.getServerSideEncryption() != null) {
            resp.header("x-amz-server-side-encryption", obj.getServerSideEncryption());
        }
        if (obj.getSseKmsKeyId() != null) {
            resp.header("x-amz-server-side-encryption-aws-kms-key-id", obj.getSseKmsKeyId());
        }
        appendBucketKeyHeader(resp, obj);
        appendSseCustomerHeaders(resp, obj);
        if (overrides.contentLanguage() != null) {
            resp.header("Content-Language", overrides.contentLanguage());
        }
        if (overrides.expires() != null) {
            resp.header("Expires", overrides.expires());
        }
        if (obj.getMetadata() != null) {
            for (Map.Entry<String, String> entry : obj.getMetadata().entrySet()) {
                resp.header("x-amz-meta-" + entry.getKey(), entry.getValue());
            }
        }
        if (includeChecksum) {
            appendChecksumHeaders(resp, obj.getChecksum());
        }
        appendLockHeaders(resp, obj);
        appendExpirationHeader(resp, obj);
    }

    private void appendExpirationHeader(Response.ResponseBuilder resp, S3Object obj) {
        String expiration = s3Service.expirationHeader(obj);
        if (expiration != null) {
            resp.header("x-amz-expiration", expiration);
        }
    }

    private void appendSseCustomerHeaders(Response.ResponseBuilder resp, S3Object obj) {
        appendSseCustomerHeaders(resp, obj.getSseCustomerAlgorithm(), obj.getSseCustomerKeyMd5());
    }

    private static void appendServerSideEncryptionHeaders(Response.ResponseBuilder response, MultipartUpload upload) {
        S3Service.uploadEncryptionHeaders(upload).forEach(response::header);
        appendBucketKeyHeader(response, upload.isBucketKeyEnabled());
    }

    private static void appendBucketKeyHeader(Response.ResponseBuilder response, S3Object object) {
        appendBucketKeyHeader(response, object.isBucketKeyEnabled());
    }

    private static void appendBucketKeyHeader(Response.ResponseBuilder response, boolean enabled) {
        if (enabled) {
            response.header(BUCKET_KEY_HEADER, "true");
        }
    }

    private void appendSseCustomerHeaders(Response.ResponseBuilder resp, MultipartUpload upload) {
        appendSseCustomerHeaders(resp, upload.getSseCustomerAlgorithm(), upload.getSseCustomerKeyMd5());
    }

    private void appendSseCustomerHeaders(Response.ResponseBuilder resp, String algorithm, String keyMd5) {
        if (hasText(algorithm) && hasText(keyMd5)) {
            resp.header("x-amz-server-side-encryption-customer-algorithm", algorithm.trim());
            resp.header("x-amz-server-side-encryption-customer-key-MD5", keyMd5.trim());
        }
    }

    private boolean hasText(String value) {
        return value != null && !value.isBlank();
    }

    private void appendLockHeaders(Response.ResponseBuilder resp, S3Object obj) {
        if (obj.getObjectLockMode() != null) {
            resp.header("x-amz-object-lock-mode", obj.getObjectLockMode());
        }
        if (obj.getRetainUntilDate() != null) {
            resp.header("x-amz-object-lock-retain-until-date",
                    DateTimeFormatter.ISO_INSTANT.format(obj.getRetainUntilDate()));
        }
        if (obj.getLegalHoldStatus() != null) {
            resp.header("x-amz-object-lock-legal-hold", obj.getLegalHoldStatus());
        }
    }

    // --- Helpers ---

    private Response handleCopyObject(String copySource, String destBucket, String destKey,
                                      String contentType, HttpHeaders httpHeaders,
                                      UriInfo uriInfo,
                                      S3Service.RequestAuthorization authorization,
                                      ObjectLockHeaders lock) {
        String copyWebsiteRedirectLocation = S3Service.validatedWebsiteRedirectLocation(
                httpHeaders.getHeaderString("x-amz-website-redirect-location"));
        ResolvedCopySource resolvedSource = resolveCopySource(copySource);
        CopySourceRef sourceObject = resolvedSource.ref();
        String sourceBucket = sourceObject.bucket();
        S3AccessPoint sourceAp = resolvedSource.sourceAccessPoint();
        // The AWS SDK (and real S3) marshal the copy annotation directive as
        // x-amz-object-annotation-directive, which the API reference says a presigned URL may send as a query
        // parameter instead; the user guide also names x-amz-annotation-directive, so it is accepted too.
        String annotationDirective = UrlEncodedTags.headerOrQuery(
                httpHeaders.getHeaderString(ANNOTATION_DIRECTIVE), ResteasyRequests.queryParameters(uriInfo),
                ANNOTATION_DIRECTIVE);
        if (annotationDirective == null) {
            annotationDirective = httpHeaders.getHeaderString("x-amz-annotation-directive");
        }
        if (annotationDirective != null
                && !"COPY".equalsIgnoreCase(annotationDirective)
                && !"EXCLUDE".equalsIgnoreCase(annotationDirective)) {
            throw new AwsException("InvalidRequest",
                    "x-amz-annotation-directive must be COPY or EXCLUDE.", 400);
        }
        withAccessPointRoute(sourceAp,
                () -> authorizeCopySourceRead(httpHeaders, uriInfo, "s3:CopyObject", sourceObject, authorization));
        requireSameRegionThroughAccessPoint(sourceAp, sourceBucket, destBucket);
        authorizeCopiedTags(httpHeaders, uriInfo, sourceObject, sourceAp, destBucket, destKey, authorization);
        authorizeCopiedAnnotations(httpHeaders, uriInfo, sourceObject, sourceAp, destBucket, destKey,
                annotationDirective, authorization);
        authorizeKmsKeys(httpHeaders, uriInfo, "s3:CopyObject",
                () -> creationKmsKey(destBucket, destKey, httpHeaders::getHeaderString, sourceObject, sourceAp),
                () -> withAccessPointRoute(sourceAp,
                        () -> s3Service.objectKmsKey(sourceBucket, sourceObject.objectKey(),
                                sourceObject.versionId())));
        String copyContentEncoding = toPersistedContentEncoding(httpHeaders.getHeaderString("Content-Encoding"));
        String copyContentDisposition = httpHeaders.getHeaderString("Content-Disposition");
        String copyCacheControl = httpHeaders.getHeaderString("Cache-Control");
        String copyServerSideEncryption = httpHeaders.getHeaderString("x-amz-server-side-encryption");
        String copySseKmsKeyId = httpHeaders.getHeaderString("x-amz-server-side-encryption-aws-kms-key-id");
        String cannedAcl = httpHeaders.getHeaderString("x-amz-acl");
        String taggingDirective = httpHeaders.getHeaderString("x-amz-tagging-directive");
        String taggingHeader = resolveInlineTaggingSource(httpHeaders.getHeaderString("x-amz-tagging"), uriInfo);
        Map<String, String> replacementTagging = "REPLACE".equalsIgnoreCase(taggingDirective)
                ? (taggingHeader != null ? UrlEncodedTags.parse(taggingHeader) : Map.of())
                : null;
        S3Service.CopiedObject copied = s3Service.copyObjectVersion(sourceBucket, sourceObject.objectKey(),
                destBucket, destKey, sourceObject.versionId(),
                new CopyObjectOptions()
                        .withMetadataDirective(httpHeaders.getHeaderString("x-amz-metadata-directive"))
                        .withReplacementMetadata(extractUserMetadata(httpHeaders, uriInfo))
                        .withTaggingDirective(taggingDirective)
                        .withReplacementTagging(replacementTagging)
                        .withStorageClass(httpHeaders.getHeaderString("x-amz-storage-class"))
                        .withContentType(contentType)
                        .withContentEncoding(copyContentEncoding)
                        .withContentDisposition(copyContentDisposition)
                        .withCacheControl(copyCacheControl)
                        .withWebsiteRedirectLocation(copyWebsiteRedirectLocation)
                        .withServerSideEncryption(copyServerSideEncryption)
                        .withSseKmsKeyId(copySseKmsKeyId)
                        .withBucketKeyEnabled(bucketKeyChoice(httpHeaders.getHeaderString(BUCKET_KEY_HEADER)))
                        .withSseKmsEncryptionContext(providedEncryptionContext(httpHeaders))
                        .withSseCustomerAlgorithm(httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"))
                        .withSseCustomerKey(httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key"))
                        .withSseCustomerKeyMd5(httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"))
                        .withCopySourceSseCustomerAlgorithm(httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-algorithm"))
                        .withCopySourceSseCustomerKey(httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-key"))
                        .withCopySourceSseCustomerKeyMd5(httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-key-MD5"))
                        .withChecksumAlgorithm(getChecksumAlgorithm(httpHeaders))
                        .withAnnotationDirective(annotationDirective)
                        .withAcl(cannedAcl)
                        .withGrantRead(httpHeaders.getHeaderString("x-amz-grant-read"))
                        .withGrantFullControl(httpHeaders.getHeaderString("x-amz-grant-full-control"))
                        .withGrantReadAcp(httpHeaders.getHeaderString("x-amz-grant-read-acp"))
                        .withGrantWriteAcp(httpHeaders.getHeaderString("x-amz-grant-write-acp"))
                        .withObjectLockMode(lock.mode())
                        .withRetainUntilDate(lock.retainUntilDate())
                        .withLegalHoldStatus(lock.legalHoldStatus())
                        .withIfMatch(httpHeaders.getHeaderString("If-Match"))
                        .withIfNoneMatch(httpHeaders.getHeaderString("If-None-Match"))
                        .withCopySourceConditions(copySourceConditions(httpHeaders)),
                sourceAp);
        S3Object copy = copied.object();
        XmlBuilder xmlBuilder = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("CopyObjectResult", AwsNamespaces.S3)
                .elem("LastModified", ISO_FORMAT.format(copy.getLastModified()))
                .elem("ETag", copy.getETag());
        appendChecksumElements(xmlBuilder, copy.getChecksum());
        String xml = xmlBuilder.end("CopyObjectResult").build();
        Response.ResponseBuilder response = Response.ok(xml).type(MediaType.APPLICATION_XML);
        if (copy.getServerSideEncryption() != null) {
            response.header("x-amz-server-side-encryption", copy.getServerSideEncryption());
        }
        if (copy.getSseKmsKeyId() != null) {
            response.header("x-amz-server-side-encryption-aws-kms-key-id", copy.getSseKmsKeyId());
        }
        appendBucketKeyHeader(response, copy);
        if (copy.getVersionId() != null) {
            response.header("x-amz-version-id", copy.getVersionId());
        }
        appendCopySourceVersionId(response, copied.sourceVersionId());
        appendSseCustomerHeaders(response, copy);
        return response.build();
    }

    // GetObjectAttributes is the one S3 response whose ETag comes without the surrounding quotes.
    private static String unquoted(String eTag) {
        return eTag == null ? null : eTag.replace("\"", "");
    }

    private Response handleUploadPartCopy(String copySource, String destBucket, String destKey,
                                          String uploadId, int partNumber, HttpHeaders httpHeaders,
                                          UriInfo uriInfo, S3Service.RequestAuthorization authorization) {
        ResolvedCopySource resolvedSource = resolveCopySource(copySource);
        CopySourceRef sourceObject = resolvedSource.ref();
        String sourceBucket = sourceObject.bucket();
        S3AccessPoint sourceAp = resolvedSource.sourceAccessPoint();
        withAccessPointRoute(sourceAp,
                () -> authorizeCopySourceRead(httpHeaders, uriInfo, "s3:UploadPartCopy", sourceObject, authorization));
        requireSameRegionThroughAccessPoint(sourceAp, sourceBucket, destBucket);
        authorizeKmsKeys(httpHeaders, uriInfo, "s3:UploadPartCopy",
                () -> s3Service.uploadKmsKey(destBucket, destKey, uploadId),
                () -> withAccessPointRoute(sourceAp,
                        () -> s3Service.objectKmsKey(sourceBucket, sourceObject.objectKey(),
                                sourceObject.versionId())));
        String copySourceRange = httpHeaders.getHeaderString("x-amz-copy-source-range");
        S3Service.CopiedPart copied = s3Service.uploadPartCopy(destBucket, destKey, uploadId, partNumber,
                sourceBucket, sourceObject.objectKey(), sourceObject.versionId(), copySourceRange,
                copySourceSseCustomerHeaders(httpHeaders),
                sseCustomerHeaders(httpHeaders),
                copySourceConditions(httpHeaders),
                sourceAp);
        Part part = copied.part();
        // The destination multipart upload's own SSE settings (captured at
        // CreateMultipartUpload), not anything from this request's headers.
        // UploadPartCopy doesn't take server-side-encryption headers itself,
        // parts always inherit the upload they belong to.
        MultipartUpload destinationUpload = s3Service.listParts(destBucket, destKey, uploadId);
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("CopyPartResult", AwsNamespaces.S3)
                .elem("LastModified", ISO_FORMAT.format(java.time.Instant.now()))
                .elem("ETag", part.getETag());
        ChecksumAlgorithm declared = destinationUpload.getChecksumAlgorithm();
        if (declared != null) {
            xml.elem("Checksum" + declared.name(), part.getChecksum().valueFor(declared));
        }
        Response.ResponseBuilder response = Response.ok(xml.end("CopyPartResult").build())
                .type(MediaType.APPLICATION_XML);
        appendServerSideEncryptionHeaders(response, destinationUpload);
        appendCopySourceVersionId(response, copied.sourceVersionId());
        appendSseCustomerHeaders(response,
                httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
        return response.build();
    }

    /**
     * The version of the source a copy read, which S3 answers "if you have enabled versioning on the
     * source bucket" (UploadPartCopy); a source without a version id gets no header.
     */
    private static void appendCopySourceVersionId(Response.ResponseBuilder response, String sourceVersionId) {
        if (sourceVersionId != null) {
            response.header("x-amz-copy-source-version-id", sourceVersionId);
        }
    }

    private CopySourceConditions copySourceConditions(HttpHeaders httpHeaders) {
        String ifModifiedSince = httpHeaders.getHeaderString("x-amz-copy-source-if-modified-since");
        String ifUnmodifiedSince = httpHeaders.getHeaderString("x-amz-copy-source-if-unmodified-since");
        return new CopySourceConditions(
                httpHeaders.getHeaderString("x-amz-copy-source-if-match"),
                httpHeaders.getHeaderString("x-amz-copy-source-if-none-match"),
                ifModifiedSince != null ? parseHttpDate(ifModifiedSince) : null,
                ifUnmodifiedSince != null ? parseHttpDate(ifUnmodifiedSince) : null);
    }

    private S3Service.SseCustomerHeaders copySourceSseCustomerHeaders(HttpHeaders httpHeaders) {
        return new S3Service.SseCustomerHeaders(
                httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-algorithm"),
                httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-key"),
                httpHeaders.getHeaderString("x-amz-copy-source-server-side-encryption-customer-key-MD5"));
    }

    private S3Service.SseCustomerHeaders sseCustomerHeaders(HttpHeaders httpHeaders) {
        return new S3Service.SseCustomerHeaders(
                httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-algorithm"),
                httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key"),
                httpHeaders.getHeaderString("x-amz-server-side-encryption-customer-key-MD5"));
    }

    private Response handleGetObjectAttributes(String bucket, String key, String versionId,
                                               String objectAttributesHeader, Integer maxParts,
                                               Integer partNumberMarker) {
        Set<ObjectAttributeName> attributes = ObjectAttributeName.parseHeader(objectAttributesHeader);
        GetObjectAttributesResult result = s3Service.getObjectAttributes(bucket, key, versionId,
                attributes, maxParts, partNumberMarker);

        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("GetObjectAttributesResponse", AwsNamespaces.S3)
                .elem("ETag", unquoted(result.getETag()));
        appendChecksum(xml, result.getChecksum());
        appendObjectParts(xml, result.getObjectParts());
        if (result.getStorageClass() != null) {
            xml.elem("StorageClass", result.getStorageClass());
        }
        if (result.getObjectSize() != null) {
            xml.elem("ObjectSize", result.getObjectSize());
        }
        xml.end("GetObjectAttributesResponse");

        Response.ResponseBuilder response = Response.ok(xml.build()).type(MediaType.APPLICATION_XML);
        if (result.getLastModified() != null) {
            response.header("Last-Modified", rfc822(result.getLastModified()));
        }
        if (result.getVersionId() != null) {
            response.header("x-amz-version-id", result.getVersionId());
        }
        return response.build();
    }

    private void appendChecksum(XmlBuilder xml, S3Checksum checksum) {
        if (checksum == null || !checksum.hasAnyValue()) {
            return;
        }
        xml.start("Checksum");
        appendChecksumElements(xml, checksum);
        xml.end("Checksum");
    }

    private void appendChecksumElements(XmlBuilder xml, S3Checksum checksum) {
        if (checksum == null || !checksum.hasAnyValue()) {
            return;
        }
        xml.elem("ChecksumCRC32", checksum.getChecksumCRC32())
                .elem("ChecksumCRC32C", checksum.getChecksumCRC32C())
                .elem("ChecksumCRC64NVME", checksum.getChecksumCRC64NVME())
                .elem("ChecksumSHA1", checksum.getChecksumSHA1())
                .elem("ChecksumSHA256", checksum.getChecksumSHA256())
                .elem("ChecksumType", checksum.getChecksumType() != null ? checksum.getChecksumType().name() : null);
    }

    private void appendObjectParts(XmlBuilder xml, GetObjectAttributesParts objectParts) {
        if (objectParts == null) {
            return;
        }
        xml.start("ObjectParts");
        if (!objectParts.isPartChecksumsAvailable()) {
            xml.elem("PartsCount", objectParts.getPartsCount()).end("ObjectParts");
            return;
        }
        xml.elem("IsTruncated", objectParts.isTruncated())
                .elem("MaxParts", objectParts.getMaxParts())
                .elem("NextPartNumberMarker", objectParts.getNextPartNumberMarker())
                .elem("PartNumberMarker", objectParts.getPartNumberMarker());
        for (Part part : objectParts.getParts()) {
            xml.start("Part")
                    .elem("ChecksumCRC32", part.getChecksum().getChecksumCRC32())
                    .elem("ChecksumCRC32C", part.getChecksum().getChecksumCRC32C())
                    .elem("ChecksumCRC64NVME", part.getChecksum().getChecksumCRC64NVME())
                    .elem("ChecksumSHA1", part.getChecksum().getChecksumSHA1())
                    .elem("ChecksumSHA256", part.getChecksum().getChecksumSHA256())
                    .elem("PartNumber", part.getPartNumber())
                    .elem("Size", part.getSize())
                    .end("Part");
        }
        xml.elem("PartsCount", objectParts.getPartsCount())
                .end("ObjectParts");
    }

    private void appendChecksumHeaders(Response.ResponseBuilder resp, S3Checksum checksum) {
        if (checksum == null) {
            return;
        }
        if (checksum.getChecksumCRC32() != null) {
            resp.header("x-amz-checksum-crc32", checksum.getChecksumCRC32());
        }
        if (checksum.getChecksumCRC32C() != null) {
            resp.header("x-amz-checksum-crc32c", checksum.getChecksumCRC32C());
        }
        if (checksum.getChecksumCRC64NVME() != null) {
            resp.header("x-amz-checksum-crc64nvme", checksum.getChecksumCRC64NVME());
        }
        if (checksum.getChecksumSHA1() != null) {
            resp.header("x-amz-checksum-sha1", checksum.getChecksumSHA1());
        }
        if (checksum.getChecksumSHA256() != null) {
            resp.header("x-amz-checksum-sha256", checksum.getChecksumSHA256());
        }
        if (checksum.getChecksumType() != null && checksum.hasAnyValue()) {
            resp.header("x-amz-checksum-type", checksum.getChecksumType().name());
        }
    }

    /**
     * Reads {@code x-amz-meta-*} user metadata from the request headers and, for presigned URLs
     * whose SDK hoisted them there, from the query string. A query parameter wins over a header
     * with the same key, because the presigned URL signature covers the query value.
     */
    private Map<String, String> extractUserMetadata(HttpHeaders httpHeaders, UriInfo uriInfo) {
        return extractUserMetadata(httpHeaders, uriInfo != null ? ResteasyRequests.queryParameters(uriInfo) : null);
    }

    private Map<String, String> extractUserMetadata(HttpHeaders httpHeaders, MultivaluedMap<String, String> query) {
        Map<String, String> metadata = new LinkedHashMap<>();
        if (query != null) {
            addUserMetadata(metadata, query);
        }
        addUserMetadata(metadata, httpHeaders.getRequestHeaders());
        return metadata;
    }

    private static void addUserMetadata(Map<String, String> metadata, Map<String, List<String>> source) {
        for (Map.Entry<String, List<String>> entry : source.entrySet()) {
            if (!entry.getKey().regionMatches(true, 0, "x-amz-meta-", 0, 11)) {
                continue;
            }
            String key = entry.getKey().toLowerCase(Locale.ROOT).substring(11);
            if (!key.isBlank() && !entry.getValue().isEmpty()) {
                metadata.putIfAbsent(key, entry.getValue().get(0));
            }
        }
    }

    static String resolveHeaderOrQueryParam(HttpHeaders httpHeaders, UriInfo uriInfo, String name) {
        String headerVal = httpHeaders != null ? httpHeaders.getHeaderString(name) : null;
        return resolveHeaderOrQueryParam(headerVal, uriInfo != null ? ResteasyRequests.queryParameters(uriInfo) : null, name);
    }

    static String resolveHeaderOrQueryParam(String headerValue, MultivaluedMap<String, String> query, String name) {
        if (headerValue != null && !headerValue.isBlank()) {
            return headerValue;
        }
        return resolveQueryParam(query, name);
    }

    private static String resolveQueryParam(MultivaluedMap<String, String> queryParams, String name) {
        if (queryParams != null) {
            String val = queryParams.getFirst(name);
            if (val != null && !val.isBlank()) {
                return val;
            }
            for (Map.Entry<String, List<String>> entry : queryParams.entrySet()) {
                if (entry.getKey().equalsIgnoreCase(name) && !entry.getValue().isEmpty()) {
                    String v = entry.getValue().get(0);
                    if (v != null && !v.isBlank()) {
                        return v;
                    }
                }
            }
        }
        return null;
    }

    private S3Checksum extractChecksum(HttpHeaders httpHeaders) {
        // AWS signs hoisted checksum query parameters but does not use them as integrity headers.
        String crc32 = httpHeaders.getHeaderString("x-amz-checksum-crc32");
        String crc32c = httpHeaders.getHeaderString("x-amz-checksum-crc32c");
        String crc64nvme = httpHeaders.getHeaderString("x-amz-checksum-crc64nvme");
        String sha1 = httpHeaders.getHeaderString("x-amz-checksum-sha1");
        String sha256 = httpHeaders.getHeaderString("x-amz-checksum-sha256");
        if (crc32 == null && crc32c == null && crc64nvme == null && sha1 == null && sha256 == null) {
            return null;
        }
        S3Checksum checksum = new S3Checksum();
        checksum.setChecksumCRC32(crc32);
        checksum.setChecksumCRC32C(crc32c);
        checksum.setChecksumCRC64NVME(crc64nvme);
        checksum.setChecksumSHA1(sha1);
        checksum.setChecksumSHA256(sha256);
        checksum.setChecksumType(ChecksumType.FULL_OBJECT);
        return checksum;
    }

    private String getChecksumAlgorithm(HttpHeaders httpHeaders) {
        String algorithm = httpHeaders.getHeaderString("x-amz-checksum-algorithm");
        if (algorithm == null || algorithm.isBlank()) {
            algorithm = httpHeaders.getHeaderString("x-amz-sdk-checksum-algorithm");
        }
        return algorithm;
    }

    private void validateChecksumHeaders(HttpHeaders httpHeaders, UriInfo uriInfo, byte[] data) {
        UploadChecksums checksums = uploadChecksums(httpHeaders, uriInfo);
        checksums.requireWellFormedContentMd5();
        checksums.verify(Digests.md5(data), claimedAlgorithm -> claimedAlgorithm.compute(data));
    }

    private UploadChecksums uploadChecksums(HttpHeaders httpHeaders, UriInfo uriInfo) {
        return uploadChecksums(httpHeaders, resolveHeaderOrQueryParam(httpHeaders, uriInfo, "x-amz-trailer"));
    }

    private UploadChecksums uploadChecksums(HttpHeaders httpHeaders, String trailer) {
        Map<ChecksumAlgorithm, String> claimed = new EnumMap<>(ChecksumAlgorithm.class);
        for (ChecksumAlgorithm algorithm : ChecksumAlgorithm.values()) {
            String value = httpHeaders.getHeaderString(algorithm.headerName());
            if (value != null) {
                claimed.put(algorithm, value);
            }
        }
        return new UploadChecksums(httpHeaders.getHeaderString("Content-MD5"), claimed,
                trailerChecksumAlgorithm(trailer));
    }

    /** The checksum algorithm an {@code x-amz-trailer} value names, as {@code x-amz-checksum-crc32}. */
    private static ChecksumAlgorithm trailerChecksumAlgorithm(String trailer) {
        if (trailer == null || trailer.isBlank()) {
            return null;
        }
        for (String name : trailer.split(",")) {
            ChecksumAlgorithm algorithm = ChecksumAlgorithm.fromChecksumHeader(name.trim());
            if (algorithm != null) {
                return algorithm;
            }
        }
        return null;
    }

    static String rfc822(Instant instant) {
        LocalDateTime time = LocalDateTime.ofEpochSecond(instant.getEpochSecond(), 0, ZoneOffset.UTC);
        int year = time.getYear();
        if (year < 1000 || year > 9999) {
            return RFC_822.format(instant);
        }
        StringBuilder sb = new StringBuilder(29);
        sb.append(DAY_NAMES[time.getDayOfWeek().getValue() - 1]).append(", ");
        appendTwoDigits(sb, time.getDayOfMonth());
        sb.append(' ').append(MONTH_NAMES[time.getMonthValue() - 1]).append(' ');
        appendTwoDigits(sb, year / 100);
        appendTwoDigits(sb, year % 100);
        sb.append(' ');
        appendTwoDigits(sb, time.getHour());
        sb.append(':');
        appendTwoDigits(sb, time.getMinute());
        sb.append(':');
        appendTwoDigits(sb, time.getSecond());
        return sb.append(" GMT").toString();
    }

    static String isoSeconds(Instant instant) {
        LocalDateTime time = LocalDateTime.ofEpochSecond(instant.getEpochSecond(), 0, ZoneOffset.UTC);
        int year = time.getYear();
        if (year < 1000 || year > 9999) {
            return ISO_FORMAT.format(instant);
        }
        StringBuilder sb = new StringBuilder(24);
        appendTwoDigits(sb, year / 100);
        appendTwoDigits(sb, year % 100);
        sb.append('-');
        appendTwoDigits(sb, time.getMonthValue());
        sb.append('-');
        appendTwoDigits(sb, time.getDayOfMonth());
        sb.append('T');
        appendTwoDigits(sb, time.getHour());
        sb.append(':');
        appendTwoDigits(sb, time.getMinute());
        sb.append(':');
        appendTwoDigits(sb, time.getSecond());
        return sb.append(ISO_MILLIS_SUFFIX).toString();
    }

    private static void appendTwoDigits(StringBuilder sb, int value) {
        sb.append((char) ('0' + value / 10)).append((char) ('0' + value % 10));
    }

    static boolean isWebsiteRequest(HttpHeaders httpHeaders, UriInfo uriInfo) {
        // HTTP/2 (RFC 9113) carries no Host header, so fall back to the request URI authority —
        // the same resolution S3VirtualHostFilter applies. Without this, a website bucket reached
        // over HTTP/2 would be served as an API (XML) response instead of website HTML.
        String hostHeader = httpHeaders.getHeaderString("Host");
        String host = S3VirtualHostFilter.resolveHost(hostHeader,
                httpHeaders.getHeaderString("X-Forwarded-Host"),
                hostHeader != null && !hostHeader.isBlank() ? null : uriInfo.getRequestUri());
        return host != null && host.contains("s3-website");
    }

    private static Response headOnlyResponse(Response response) {
        return Response.fromResponse(response)
                .entity(null)
                .build();
    }

    /**
     * Applies S3 static-website index-document resolution to a website-endpoint GET, mirroring how the
     * real {@code <bucket>.s3-website-<region>.amazonaws.com} endpoint serves a site:
     * <ul>
     *   <li>a "directory" request (the site root, or any key ending in {@code /}) serves the index
     *       document for that prefix — e.g. {@code /docs/} serves {@code docs/index.html};</li>
     *   <li>a non-slash path that is not itself an object but has an index document underneath it is a
     *       folder, so it 302-redirects to the slash-terminated form (so the page's relative asset URLs
     *       resolve against the right base);</li>
     *   <li>a missing index document returns the configured error document, or S3's default
     *       website error response when no custom document is configured.</li>
     * </ul>
     * Returns {@code null} when the request should be served by the normal object path — i.e. an exact
     * object hit, or a bucket that has no website configuration at all. The index read is authorized
     * (a no-op unless S3 auth enforcement is enabled), matching the object-serving path.
     */
    private Response serveWebsiteObject(String bucket, String key,
                                        S3Service.RequestAuthorization authorization,
                                        boolean includeBody, String scheme) {
        // The routing layer strips a trailing slash from the object key, so the "directory" intent
        // has to be recovered from the raw request path before handing off to the service.
        String rawPath = currentVertxRequest.getCurrent().request().path();
        try {
            return renderWebsiteResolution(bucket,
                    s3Service.resolveWebsiteRequest(bucket, key, rawPath.endsWith("/"), authorization),
                    rawPath, includeBody, scheme);
        } catch (AwsException e) {
            if (!"InvalidObjectState".equals(e.getErrorCode())) {
                throw e;
            }
            return serveWebsiteErrorResponse(bucket, authorization, e);
        }
    }

    private Response serveWebsiteErrorResponse(String bucket,
                                               S3Service.RequestAuthorization authorization,
                                               AwsException cause) {
        try {
            return renderWebsiteResolution(bucket,
                    s3Service.resolveWebsiteError(bucket, authorization, cause.getHttpStatus()), null, true, null);
        } catch (AwsException websiteException) {
            return xmlErrorResponse(websiteException, bucket);
        }
    }

    /**
     * Render a {@link S3Service.WebsiteResolution} as HTTP. {@code rawPath} is only needed for the
     * directory redirect; pass {@code null} where that outcome cannot occur. Returns {@code null}
     * for {@code NotAWebsite}, meaning "fall through to the normal object path". With
     * {@code includeBody} false (HEAD requests) the served object's bytes are never loaded; the
     * headers come from the resolution's metadata snapshot.
     */
    private Response renderWebsiteResolution(String bucket, S3Service.WebsiteResolution resolution,
                                             String rawPath, boolean includeBody, String scheme) {
        var noOverrides = new ResponseHeaderOverrides(null, null, null, null, null, null);
        return switch (resolution) {
            // A website endpoint serves the index document with no response-header overrides and no
            // checksum headers (no viewer sends response-* or x-amz-checksum-mode to a website endpoint).
            // For GET, the body is re-fetched as one atomic metadata+data snapshot so a concurrent
            // overwrite of the index document cannot tear the response.
            case S3Service.WebsiteResolution.ServeObject(String key, S3Object object) ->
                    includeBody
                            ? websiteObjectResponse(s3Service.openObject(bucket, key, null), noOverrides)
                            : objectResponseHeaders(Response.ok(), object, noOverrides, false).build();
            // The query string is deliberately dropped: real S3 answers
            // GET /photos?code=abc&state=xyz with a bare "Location: /photos/" (verified against a
            // live website endpoint in us-east-1, same for HEAD and for nested prefixes).
            case S3Service.WebsiteResolution.RedirectToDirectory() ->
                    Response.status(Response.Status.FOUND)
                            .header("Location", rawPath + "/")
                            .build();
            case S3Service.WebsiteResolution.RedirectToObjectLocation(String location) ->
                    Response.status(Response.Status.MOVED_PERMANENTLY)
                            .header("Location", location)
                            .build();
            case S3Service.WebsiteResolution.RedirectToHost(String hostName, String protocol) ->
                    Response.status(Response.Status.MOVED_PERMANENTLY)
                            .header("Location", websiteHostRedirectLocation(hostName, protocol, scheme, rawPath))
                            .build();
            case S3Service.WebsiteResolution.ErrorDocument(S3Object object, int status) ->
                    Response.status(status)
                            .entity(object.getData())
                            .type(object.getContentType())
                            .header("Content-Length", object.getSize())
                            .header("x-amz-error-code", websiteErrorCode(status))
                            .header("x-amz-error-message", websiteErrorMessage(status))
                            .build();
            case S3Service.WebsiteResolution.DefaultError(int status) -> defaultWebsiteErrorResponse(status);
            case S3Service.WebsiteResolution.NotAWebsite() -> null;
        };
    }

    private static String websiteHostRedirectLocation(String hostName, String protocol, String scheme, String rawPath) {
        return (protocol != null ? protocol : scheme) + "://" + hostName + rawPath;
    }

    private static Response defaultWebsiteErrorResponse(int status) {
        String body = defaultWebsiteErrorBody(status);
        return Response.status(status)
                .entity(body)
                .type(MediaType.TEXT_HTML)
                .header("Content-Length", body.getBytes(StandardCharsets.UTF_8).length)
                .header("x-amz-error-code", websiteErrorCode(status))
                .header("x-amz-error-message", websiteErrorMessage(status))
                .build();
    }

    private static String websiteErrorCode(int status) {
        return status == 403 ? "AccessDenied" : "NoSuchKey";
    }

    private static String websiteErrorMessage(int status) {
        return status == 403 ? "Access Denied" : "The specified key does not exist.";
    }

    private static String defaultWebsiteErrorBody(int status) {
        String title = status + (status == 403 ? " Forbidden" : " Not Found");
        String code = websiteErrorCode(status);
        String message = websiteErrorMessage(status);
        return "<html><head><title>" + title + "</title></head>\n"
                + "<body><h1>" + title + "</h1>\n"
                + "<ul><li>Code: " + code + "</li><li>Message: " + message + "</li></ul></body></html>";
    }

    // Unhandled failures on S3 routes (e.g. lazy CDI bean instantiation throwing inside an
    // endpoint body) must render S3's InternalError XML contract, never Quarkus's plain-text
    // error page, which SDK REST-XML parsers cannot read. Class-scoped: S3 endpoints only.
    @ServerExceptionMapper
    public Response mapUnhandledThrowable(Throwable t) {
        LOG.error("Unhandled exception processing S3 request", t);
        return xmlErrorResponse(new AwsException("InternalError",
                "We encountered an internal error. Please try again.", 500));
    }

    // An AwsException escaping an endpoint body would otherwise hit the global JSON
    // AwsExceptionMapper (exact-type match wins over the class-scoped Throwable mapper).
    @ServerExceptionMapper
    public Response mapEscapedAwsException(AwsException e) {
        return xmlErrorResponse(e);
    }

    private Response xmlErrorResponse(AwsException e) {
        return xmlErrorResponse(e, null);
    }

    private Response xmlErrorResponse(AwsException e, String bucketName) {
        String condition = e instanceof S3PreconditionFailedException preconditionFailedException
                ? preconditionFailedException.condition()
                : null;
        if (e.getMessage() == null) {
            return Response.status(e.getHttpStatus()).build();
        }
        XmlBuilder xmlBuilder = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("Error")
                .elem("Code", e.getErrorCode())
                .elem("Message", e.getMessage());
        if (bucketName != null && BUCKET_NAME_ERROR_CODES.contains(e.getErrorCode())) {
            xmlBuilder.elem("BucketName", bucketName);
        }
        if (condition != null) {
            xmlBuilder.elem("Condition", condition);
        }
        // S3 InvalidArgument responses carry ArgumentName and ArgumentValue so the SDK can
        // surface which input was rejected, and EntityTooSmall and EntityTooLarge the proposed and
        // allowed sizes. Multipart size errors also identify the rejected part, MethodNotAllowed
        // the method and the kind of resource that refused it, NoSuchKey and NoSuchVersion
        // the key and version that are missing, and InvalidObjectState the storage class. A policy
        // refused for a statement carries the Detail locating it, and NotImplemented the Header it is about.
        // They travel through AwsException.extendedData.
        if (e.getExtendedData() != null) {
            for (String field : List.of("Detail", "Header", "StorageClass", "Key", "VersionId", "Method",
                    "ResourceType", "ProposedSize", "MinSizeAllowed", "MaxSizeAllowed", "PartNumber", "ETag")) {
                Object value = e.getExtendedData().get(field);
                if (value != null) {
                    xmlBuilder.elem(field, value.toString());
                }
            }
            Object resource = e.getExtendedData().get("Resource");
            if (resource != null) {
                xmlBuilder.elem("Resource", resource.toString());
            }
            Object argumentName = e.getExtendedData().get("ArgumentName");
            Object argumentValue = e.getExtendedData().get("ArgumentValue");
            if (argumentName != null) {
                xmlBuilder.elem("ArgumentName", argumentName.toString());
            }
            if (argumentValue != null) {
                xmlBuilder.elem("ArgumentValue", argumentValue.toString());
            }
            for (int index = 1; ; index++) {
                Object numberedName = e.getExtendedData().get("ArgumentName" + index);
                Object numberedValue = e.getExtendedData().get("ArgumentValue" + index);
                if (numberedName == null && numberedValue == null) {
                    break;
                }
                if (numberedName != null) {
                    xmlBuilder.elem("ArgumentName" + index, numberedName.toString());
                }
                if (numberedValue != null) {
                    xmlBuilder.elem("ArgumentValue" + index, numberedValue.toString());
                }
            }
        }
        String xml = xmlBuilder
                .elem("RequestId", AwsRequestIds.s3())
                .end("Error")
                .build();
        Response.ResponseBuilder response = Response.status(e.getHttpStatus())
                .entity(xml).type(MediaType.APPLICATION_XML);
        // A request refused because it reached a delete marker says so in x-amz-delete-marker.
        if (e.getExtendedData() != null && "DeleteMarker".equals(e.getExtendedData().get("ResourceType"))) {
            response.header("x-amz-delete-marker", "true");
        }
        return response.build();
    }

    /**
     * S3 refuses a version id it did not mint, even on a missing key, but reports a missing bucket first.
     * Floci mints every version id as a UUID, so it refuses any other value. The raw query keeps an empty
     * {@code versionId=}, which a {@code @QueryParam} reads as absent.
     */
    private void checkVersionId(String bucket, String versionId) {
        if (versionId == null || "null".equals(versionId) || UuidShapes.matchesLowerCase(versionId)
                || !s3Service.bucketExists(bucket)) {
            return;
        }
        throw new AwsException("InvalidArgument",
                versionId.isEmpty() ? "Version id cannot be the empty string" : "Invalid version id specified",
                400, Map.of("ArgumentName", "versionId", "ArgumentValue", versionId));
    }

    /** A GET or HEAD that names a delete marker by its version id is refused instead of answered as a missing key. */
    private static AwsException deleteMarkerRefusal(AwsException e, String versionId, String method) {
        return e instanceof S3DeleteMarkerException marker && versionId != null ? marker.named(method) : e;
    }

    /** S3 sends the id of the delete marker a GET or HEAD reached, and for one the request named, its time. */
    private static Response withDeleteMarkerHeaders(Response response, AwsException e) {
        if (!(e instanceof S3DeleteMarkerException marker)) {
            return response;
        }
        Response.ResponseBuilder builder = Response.fromResponse(response)
                .header("x-amz-version-id", marker.versionId());
        if (e.getHttpStatus() == 405) {
            // xmlErrorResponse already sends x-amz-delete-marker for this refusal.
            return builder.header("Last-Modified", RFC_822.format(marker.lastModified()))
                    .header("Allow", "DELETE")
                    .build();
        }
        return builder.header("x-amz-delete-marker", "true").build();
    }

    private Response checkPreconditions(S3Object obj, String ifMatch, String ifNoneMatch,
                                         String ifModifiedSince, String ifUnmodifiedSince) {
        String eTag = obj.getETag();
        // Dates compare at second precision, the resolution of an HTTP date and of Last-Modified.
        Instant lastModified = obj.getLastModified().truncatedTo(ChronoUnit.SECONDS);

        if (ifMatch != null && !eTagMatches(ifMatch, eTag)) {
            return preconditionFailedResponse();
        }

        if (ifUnmodifiedSince != null && ifMatch == null) {
            Instant since = parseHttpDate(ifUnmodifiedSince);
            if (since != null && lastModified.isAfter(since)) {
                return preconditionFailedResponse();
            }
        }

        if (ifNoneMatch != null && eTagMatches(ifNoneMatch, eTag)) {
            return notModifiedResponse(eTag, lastModified);
        }

        if (ifModifiedSince != null && ifNoneMatch == null) {
            Instant since = parseHttpDate(ifModifiedSince);
            if (since != null && !lastModified.isAfter(since)) {
                return notModifiedResponse(eTag, lastModified);
            }
        }

        return null;
    }

    private Response checkWritePreconditions(String bucket, String key, String ifMatch, String ifNoneMatch) {
        if (ifMatch == null && ifNoneMatch == null) {
            return null;
        }

        S3Object existing;
        try {
            existing = s3Service.headObject(bucket, key);
        } catch (AwsException e) {
            if ("NoSuchKey".equals(e.getErrorCode()) && ifMatch == null) {
                return null;
            }
            throw e;
        }

        if (ifMatch != null && !eTagMatches(ifMatch, existing.getETag())) {
            return preconditionFailedResponse("If-Match");
        }
        if (ifNoneMatch != null && eTagMatches(ifNoneMatch, existing.getETag())) {
            return preconditionFailedResponse("If-None-Match");
        }
        return null;
    }

    // Members are judged one by one, so a "*" inside an If-Match list cannot stand in for the ETag
    // it is listed beside.
    private static void rejectUnimplementedPutConditions(String ifMatch, String ifNoneMatch) {
        if ((ifMatch != null && anyEntityTag(ifMatch, "*"::equals))
                || (ifNoneMatch != null && anyEntityTag(ifNoneMatch, tag -> !"*".equals(tag)))) {
            throw new AwsException("NotImplemented",
                    "A header you provided implies functionality that is not implemented.", 501);
        }
    }

    private static boolean anyEntityTag(String headerValue, Predicate<String> test) {
        // A limit of -1 keeps empty members, so a header of only commas is still judged.
        for (String candidate : headerValue.split(",", -1)) {
            if (test.test(S3Service.normalizeEntityTag(candidate))) {
                return true;
            }
        }
        return false;
    }

    private boolean hasPreconditions(String ifMatch, String ifNoneMatch,
                                     String ifModifiedSince, String ifUnmodifiedSince) {
        return ifMatch != null || ifNoneMatch != null || ifModifiedSince != null || ifUnmodifiedSince != null;
    }

    private Response notModifiedResponse(String eTag, Instant lastModified) {
        return Response.notModified()
                .header("ETag", eTag)
                .header("Last-Modified", rfc822(lastModified))
                .build();
    }

    private Response preconditionFailedResponse() {
        return preconditionFailedResponse(null);
    }

    private Response preconditionFailedResponse(String condition) {
        return xmlErrorResponse(new S3PreconditionFailedException(condition));
    }

    private boolean eTagMatches(String headerValue, String eTag) {
        String normalizedETag = normalizeEntityTag(eTag);
        for (String candidate : headerValue.split(",")) {
            String normalizedCandidate = normalizeEntityTag(candidate);
            if ("*".equals(normalizedCandidate) || normalizedCandidate.equals(normalizedETag)) {
                return true;
            }
        }
        return false;
    }

    private static String normalizeEntityTag(String value) {
        if (value == null) {
            return "";
        }
        String normalized = value.trim();
        if (normalized.startsWith("W/")) {
            normalized = normalized.substring(2).trim();
        }
        if (normalized.length() >= 2 && normalized.startsWith("\"") && normalized.endsWith("\"")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        return normalized;
    }

    private Instant parseHttpDate(String dateStr) {
        try {
            return RFC_822.parse(dateStr.trim(), Instant::from);
        } catch (Exception e) {
            try {
                return Instant.parse(dateStr.trim());
            } catch (Exception e2) {
                return null;
            }
        }
    }

    /**
     * Whether a POST to a bucket with {@code contentType} is a browser upload, a form, which is served as the operation
     * the generated table gives it ({@link IamAuthorizedActions#postObjectFields}) and checked as that operation is
     * through an access point ({@link S3AccessPointOperationFilter} records it).
     */
    static boolean browserUpload(String contentType) {
        return contentType != null && contentType.startsWith("multipart/form-data");
    }

    private Response handlePresignedPost(String bucket, String contentType, byte[] body, String objectBaseUrl) {
        try {
            return doHandlePresignedPost(bucket, contentType, body, objectBaseUrl);
        } catch (AwsException e) {
            // Presigned POST errors must be returned as XML (matching LocalStack/AWS),
            // not JSON which is what the global AwsExceptionMapper would produce.
            return xmlErrorResponse(e, bucket);
        }
    }

    private Response doHandlePresignedPost(String bucket, String contentType, byte[] body, String objectBaseUrl) {
        String boundary = MultipartFormParser.extractBoundary(contentType).orElseThrow(() ->
                new AwsException("InvalidArgument",
                        "Could not determine multipart boundary from Content-Type.", 400));

        MultipartFormParser.ParsedForm form = MultipartFormParser.parse(body, boundary);
        Map<String, String> fields = form.fields();
        byte[] fileData = form.file().map(MultipartFormParser.FilePart::content).orElse(null);
        String fileContentType = form.file().map(MultipartFormParser.FilePart::contentType).orElse(null);

        String key = fields.get("key");
        if (key == null || key.isEmpty()) {
            throw new AwsException("InvalidArgument",
                    "Bucket POST must contain a field named 'key'.", 400);
        }
        validateKeyNoTraversal(key);

        if (fileData == null) {
            throw new AwsException("InvalidArgument",
                    "Bucket POST must contain a file field.", 400);
        }

        // Build a case-insensitive (lowercased) view of the form fields for policy
        // validation, matching the behaviour of LocalStack and real AWS S3.
        // The AWS SDK sends "Policy" (capital P) while some clients use "policy".
        Map<String, String> lcFields = new LinkedHashMap<>(fields.size());
        for (Map.Entry<String, String> e : fields.entrySet()) {
            lcFields.put(e.getKey().toLowerCase(Locale.ROOT), e.getValue());
        }
        // A form field standing for a header of the operation the form's fields are (postObjectFields: PutObject), as
        // the POST Object page says they are, read as that header is, trimmed, both for the keys the request condition
        // key table reads from the header and for what the upload applies, so the two never differ. A header no form
        // field the page names stands for, If-None-Match or x-amz-acl, is not read from the form.
        Function<String, String> headerField = name -> {
            String value = IamAuthorizedActions.postObjectFormField(name)
                    ? lcFields.get(name.toLowerCase(Locale.ROOT)) : null;
            return value == null ? null : value.trim();
        };
        String encryption = S3Service.normalizeServerSideEncryption(
            lcFields.get("x-amz-server-side-encryption"));
        String kmsKeyId = headerField.apply("x-amz-server-side-encryption-aws-kms-key-id");
        if (S3Service.kmsKeyIdWithoutKmsEncryption(encryption, kmsKeyId)) {
            throw new AwsException("InvalidArgument",
                "KMS key ID requires aws:kms or aws:kms:dsse server-side encryption.", 400);
        }

        /*
         * IamEnforcementFilter's own filter() method only ever sees the Authorization header or,
         * for a presigned URL, the X-Amz-Credential query parameter - a presigned POST's
         * credential arrives only inside this multipart form body, invisible at that JAX-RS
         * filter stage. Evaluate the signing principal's IAM identity policy here whenever a
         * credential is present, independent of whether S3's own presigned-POST signature and
         * condition checks (s3.enforce-auth) are enabled, so an IAM deny is not bypassed by
         * running S3 without its own presigned-POST enforcement. authorizePostObject
         * itself no-ops when IAM enforcement is disabled.
         */
        String credential = lcFields.get("x-amz-credential");
        rejectUnknownPostRegion(credential);
        rejectClosedPostAccount(credential);
        String formCredential = credential == null || credential.isEmpty() ? null : AccountResolver.SIGV4_SCHEME + " Credential=" + credential;
        // The form's fields give the keys the request condition key table reads from the headers they stand for
        // (headerField). Its KMS key is found where S3 reads it: in the bucket's Region and the account of the form's credential, the caller's, read as a
        // request of that account, as KMS reads a caller's own keys, the AWS managed key under alias/aws/s3 included.
        // A form naming none is read in the request's.
        String formAccount = credential == null || credential.isEmpty() ? requestContext.getAccountId()
                : iamEnforcementFilter.credentialAccountId(formCredential);
        String bucketRegion = s3Service.findBucketRegion(bucket).orElse(null);
        Map<String, List<String>> requestConditions = requestContext.asAccount(formAccount,
                () -> conditionContextResolver.withFoundResourceArns(IamAuthorizedActions.postObjectFields(),
                        IamConditionContextResolver.headerConditions(IamAuthorizedActions.postObjectFields(), false,
                                headerField), null, bucketRegion));
        RequestSigning formSigning = null;
        if (credential != null && !credential.isEmpty()) {
            // A form naming a credential is a presigned POST, signed in the form: "presigned POSTs use POST
            // authentication", its date in its x-amz-date field.
            formSigning = RequestSigning.postForm(lcFields.get("x-amz-algorithm"), lcFields.get("x-amz-date"),
                    clock.instant());
            requestConditions = IamConditionContextResolver.withSigningKeys(requestConditions, formSigning,
                    IamAuthorizedActions.postObject());
        }
        String taggingXml = lcFields.get(IamAuthorizedActions.postObjectTaggingField());
        Map<String, String> formTags = taggingXml == null || taggingXml.isBlank()
                ? null : parseTaggingXml(taggingXml);
        // The form's tags are one set, so one reading of them: every check of the upload is offered its tag keys, as a
        // PutObject's own checks are.
        Optional<RequestTagChecks> formChecks = formTags == null || formTags.isEmpty() ? Optional.empty()
                : RequestTagChecks.ofTagSet(IamAuthorizedActions.postObjectFields(),
                        IamAuthorizedActions.postObjectTaggingHeader(), formTags);
        requestConditions = withRequestTags(requestConditions,
                formChecks.map(RequestTagChecks::own).orElse(List.of())).getFirst();
        boolean signedForm = isSignedPost(lcFields);
        String formPolicy = lcFields.get("policy");
        boolean hasPolicy = formPolicy != null && !formPolicy.isEmpty();
        // Under enforce-auth a form carrying a policy or a signature must be a genuine signed one; a form carrying
        // neither is anonymous, as it is under IAM enforcement alone.
        boolean verifiedForm = (s3Service.isAuthEnforced() && (signedForm || hasPolicy))
                || (config.auth().validateSignatures() && signedForm);
        if (!verifiedForm) {
            recordPostKeyUse(credential);
        }
        String formRegion = credential == null || credential.isEmpty() ? null
                : regionResolver.resolveRegionFromPresignedCredential(credential);
        if (credential != null && !credential.isEmpty()) {
            iamEnforcementFilter.authorizePostObject(formCredential,
                    S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key), formRegion,
                    requestConditions);
        }

        if (verifiedForm) {
            validatePresignedPostAuth(lcFields, bucket, key, fileData.length, requestConditions);
        } else {
            if (credential == null || credential.isEmpty()) {
                // A form naming no credential is anonymous, which IamEnforcementFilter leaves to S3: its bucket
                // policy, ACLs and Block Public Access decide it, as they do an anonymous PutObject, which the S3
                // user guide allows "when a bucket has a public bucket policy, or when a bucket ACL grants WRITE".
                authorizePostObjectWrite(bucket, key, S3Service.RequestAuthorization.unsigned(), requestConditions);
            } else if (s3Service.checksAccess()) {
                // IAM has decided the form's credential above, unless it names no key and scope IAM can read, which
                // IAM leaves undecided and which is refused as under enforce-auth, or a key IAM does not hold.
                Optional<String> formKey = SigV4CredentialScope.accessKeyId(formCredential);
                if (formKey.isEmpty() || SigV4CredentialScope.serviceName(formCredential).isEmpty()) {
                    throw new AwsException("AccessDenied", "Access Denied", 403);
                }
                s3Service.authorizeSignedRequest(new S3Service.RequestAuthorization(true, formKey.get(),
                        lcFields.get("x-amz-security-token")));
            }
            // Validate policy conditions if present
            String policy = lcFields.get("policy");
            if (policy != null && !policy.isEmpty()) {
                validatePolicyConditions(policy, bucket, lcFields, fileData.length);
            }
        }

        // Use Content-Type from form fields, fall back to file part Content-Type
        String objectContentType = fields.get("Content-Type");
        if (objectContentType == null || objectContentType.isEmpty()) {
            objectContentType = fileContentType;
        }
        if (objectContentType == null || objectContentType.isEmpty()) {
            objectContentType = "application/octet-stream";
        }

        Map<String, String> metadata = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            String fieldName = entry.getKey().toLowerCase(Locale.ROOT);
            if (fieldName.startsWith("x-amz-meta-")) {
                String metaKey = fieldName.substring("x-amz-meta-".length());
                if (!metaKey.isBlank()) {
                    metadata.put(metaKey, entry.getValue());
                }
            }
        }

        // The form's write asks KMS as the operation the IAM table serves a POST as (PutObject, whose request headers
        // the form's fields are) does: the key it encrypts under, named by the bucket the write goes to, which is read
        // where the write reads it, and found in the form credential's account
        // (IamEnforcementFilter#authorizeForwarded), with the Region and partition the credential names, as a request
        // signed for them runs in. A refusal is recorded as the POST's own are.
        if (credential != null && !credential.isEmpty()) {
            Supplier<S3Service.NamedKmsKey> formKey = () -> creationKmsKey(bucket, key, lcFields::get, null);
            try {
                inRegion(formRegion, () -> authorizeKmsKeys(formCredential, IamAuthorizedActions.postObjectFields(),
                        formKey, null));
            } catch (AwsException e) {
                if ("AccessDenied".equals(e.getErrorCode())) {
                    iamEnforcementFilter.recordPostObjectDenial(formCredential,
                            S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key), formRegion, e);
                }
                throw e;
            }
        }

        if (formChecks.isPresent()) {
            authorizePostTags(bucket, key, formChecks.get(), formCredential, formRegion,
                    lcFields.get("x-amz-security-token"), formSigning, requestConditions);
        }

        // The object is written by the form's account, as a PutObject is by its caller's.
        S3Object obj = s3Service.postObject(formAccount, bucket, key, fileData, objectContentType,
            metadata.isEmpty() ? null : metadata, new PutObjectOptions()
                .withServerSideEncryption(encryption)
                .withSseKmsKeyId(kmsKeyId)
                .withBucketKeyEnabled(bucketKeyChoice(lcFields.get(BUCKET_KEY_HEADER)))
                .withSseKmsEncryptionContext(S3Service.providedEncryptionContext(
                        lcFields.get(S3Service.ENCRYPTION_CONTEXT_HEADER)))
                .withSseCustomerAlgorithm(headerField.apply("x-amz-server-side-encryption-customer-algorithm"))
                .withSseCustomerKey(lcFields.get("x-amz-server-side-encryption-customer-key"))
                .withSseCustomerKeyMd5(lcFields.get("x-amz-server-side-encryption-customer-key-md5"))
                .withTagging(formTags)
                .withStorageClass(headerField.apply("x-amz-storage-class"))
                .withWebsiteRedirectLocation(S3Service.validatedWebsiteRedirectLocation(
                        headerField.apply("x-amz-website-redirect-location"))));
        LOG.infov("Presigned POST upload: {0}/{1} ({2} bytes)", bucket, key, fileData.length);

        String redirectLocation = successRedirectLocation(lcFields, bucket, key, obj.getETag());
        int status = redirectLocation != null
                ? 303
                : successActionStatusCode(lcFields.get("success_action_status"));
        Response.ResponseBuilder response = Response.status(status).header("ETag", obj.getETag());
        if (status == 201) {
            String location = objectBaseUrl + "/" + PreSignedUrlGenerator.awsUriEncodePath(key);
            response.header("Location", location)
                    .entity(new XmlBuilder()
                            .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                            .start("PostResponse")
                            .elem("Location", location)
                            .elem("Bucket", bucket)
                            .elem("Key", key)
                            .elem("ETag", obj.getETag())
                            .end("PostResponse")
                            .build())
                    .type(MediaType.APPLICATION_XML);
        } else {
            response.header("Location", redirectLocation != null ? redirectLocation : bucket + "/" + key);
        }
        if (obj.getServerSideEncryption() != null) {
            response.header("x-amz-server-side-encryption", obj.getServerSideEncryption());
        }
        if (obj.getSseKmsKeyId() != null) {
            response.header("x-amz-server-side-encryption-aws-kms-key-id", obj.getSseKmsKeyId());
        }
        appendBucketKeyHeader(response, obj);
        if (obj.getVersionId() != null) {
            response.header("x-amz-version-id", obj.getVersionId());
        }
        return response.build();
    }

    /**
     * Records the access key the form names as used, as {@code AccessKeyUseFilter} records the key a request is
     * signed with: the form carries its credential in its body, which no request filter reads. A form whose signature
     * is checked is recorded once it verifies, so a forged one is not, and one refused after that, by the bucket's
     * policy or its own policy's conditions, still is. A form whose signature is not checked is recorded as the filter
     * records a request it does not check. The Region is the credential's, the service S3, whose PutObject the upload
     * is.
     */
    private void recordPostKeyUse(String credential) {
        if (credential == null || credential.isEmpty()) {
            return;
        }
        SigV4CredentialScope.accessKeyId(AccountResolver.SIGV4_SCHEME + " Credential=" + credential)
                .ifPresent(accessKeyId -> iamService.recordAccessKeyUse(accessKeyId,
                        regionResolver.resolveRegionFromPresignedCredential(credential), () -> "s3"));
    }

    /**
     * The presigned-POST counterpart of {@code AccountContextFilter}'s unknown-region refusal: the
     * form's {@code x-amz-credential} never reaches that filter. minio runs this credential through
     * the same scope parser as a signed header and answers a wrong region with
     * {@code AuthorizationHeaderMalformed}.
     */
    private void rejectUnknownPostRegion(String credential) {
        if (credential == null || credential.isEmpty()) {
            return;
        }
        String region = regionResolver.resolveRegionFromPresignedCredential(credential);
        boolean ambiguous = RegionResolver.containsArnDelimiter(region);
        if (ambiguous || (!RegionResolver.isKnownRegion(region) && !config.partitions().allowUnknownRegions())) {
            String message = ambiguous ? "The authorization header is malformed; the region '" + region
                    + "' must not contain ':'." : "The authorization header is malformed; "
                    + "the region '" + region + "' is wrong; expecting a region AWS publishes.";
            throw new AwsException("AuthorizationHeaderMalformed", message, 400);
        }
    }

    /**
     * The scheme the client used when a proxy forwards the upload over a different one. Only
     * http and https are trusted; anything else falls back to the request's own scheme.
     */
    private static String effectiveScheme(HttpHeaders httpHeaders, UriInfo uriInfo) {
        String forwarded = httpHeaders.getHeaderString("X-Forwarded-Proto");
        if (forwarded != null && !forwarded.isBlank()) {
            String first = forwarded.split(",", -1)[0].trim();
            if ("https".equalsIgnoreCase(first) || "http".equalsIgnoreCase(first)) {
                return first.toLowerCase(Locale.ROOT);
            }
        }
        return uriInfo.getBaseUri().getScheme();
    }

    /**
     * The URL an object is reachable at, without the key: the request's own host for a
     * virtual-hosted request, whose host already names the bucket, and the bucket as the
     * first path segment otherwise.
     */
    private static String postObjectBaseUrl(UriInfo uriInfo, String scheme, String effectiveHost, String bucket,
                                            boolean virtualHosted) {
        String authority = effectiveHost != null ? effectiveHost : uriInfo.getBaseUri().getAuthority();
        String baseUrl = scheme + "://" + authority;
        return virtualHosted ? baseUrl : baseUrl + "/" + SigV4Canonicalization.uriEncode(bucket);
    }

    /**
     * The {@code Location} a successful POST answers with when the form carries
     * {@code success_action_redirect} or the deprecated {@code redirect}: the client's
     * absolute URL with {@code bucket}, {@code key} and {@code etag} appended, per the
     * POST Object reference. Null when the field is absent or not an interpretable
     * absolute URL, which S3 treats as if the field were not present.
     */
    private static String successRedirectLocation(Map<String, String> fields, String bucket, String key, String eTag) {
        String redirect = fields.get("success_action_redirect");
        if (redirect == null || redirect.isBlank()) {
            redirect = fields.get("redirect");
        }
        if (redirect == null || redirect.isBlank()) {
            return null;
        }
        String url = escapeIllegalUriCharacters(redirect.trim());
        try {
            URI parsed = new URI(url);
            // The authority need not be a DNS name: a Docker Compose service such as
            // http://my_app:3000/done is a URL a browser follows, and so does S3.
            if (!parsed.isAbsolute() || parsed.getRawAuthority() == null) {
                return null;
            }
        } catch (URISyntaxException expected) {
            // "If Amazon S3 cannot interpret the URL, it acts as if the field is not present."
            return null;
        }
        String fragment = null;
        int fragmentStart = url.indexOf('#');
        if (fragmentStart >= 0) {
            fragment = url.substring(fragmentStart + 1);
            url = url.substring(0, fragmentStart);
        }
        int queryStart = url.indexOf('?');
        String separator = "?";
        if (queryStart >= 0) {
            separator = queryStart == url.length() - 1 || url.charAt(url.length() - 1) == '&' ? "" : "&";
        }
        StringBuilder location = new StringBuilder(url)
                .append(separator)
                .append("bucket=").append(formEncode(bucket))
                .append("&key=").append(formEncode(key))
                .append("&etag=").append(formEncode(eTag));
        if (fragment != null) {
            location.append('#').append(fragment);
        }
        return location.toString();
    }

    /**
     * A browser escapes characters it cannot send literally in a URL before following it, and so
     * does S3 when interpreting a {@code success_action_redirect} form value.
     */
    private static String escapeIllegalUriCharacters(String value) {
        return SigV4Canonicalization.percentEncode(value,
                b -> b > 0x20 && b < 0x7F && "\"<>\\^`{|}".indexOf(b) < 0);
    }

    private static String formEncode(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /**
     * The status a successful POST answers with when no redirect applies. The POST Object
     * reference accepts {@code 200}, {@code 201} or {@code 204}, the default; any other
     * value is treated as absent and answers 204 with an empty body.
     */
    private static int successActionStatusCode(String successActionStatus) {
        if (successActionStatus == null) {
            return 204;
        }
        return switch (successActionStatus) {
            case "200" -> 200;
            case "201" -> 201;
            case "204" -> 204;
            default -> 204;
        };
    }

    /**
     * A presigned POST carries its credential in the form, which AccountContextFilter never sees, so a closed
     * account's POST is refused here as the filter refuses its other requests.
     */
    private void rejectClosedPostAccount(String credential) {
        if (credential == null || credential.isEmpty() || !closedAccountLookup.isResolvable()) {
            return;
        }
        String akid = accountResolver.extractPresignedAccessKeyId(credential);
        String accountId = AccountResolver.isAccountId(akid) ? akid : iamService.requestAccountOf(akid).orElse(null);
        if (closedAccountLookup.get().isClosed(accountId)) {
            throw IamEnforcementFilter.unrecognizedClientException("s3");
        }
    }

    /**
     * Whether a browser POST carries any SigV4 form field. Under {@code floci.auth.validate-signatures}
     * such a POST must verify, while one with none of them is anonymous and is left to
     * {@code enforce-auth}, which decides anonymous access from the bucket policy and ACL.
     */
    private static boolean isSignedPost(Map<String, String> fields) {
        return Stream.of("x-amz-algorithm", "x-amz-credential", "x-amz-signature")
                .map(fields::get)
                .anyMatch(value -> value != null && !value.isEmpty());
    }

    /**
     * Enforces real S3 presigned-POST auth: a {@code policy} field must be present and
     * SigV4-signed by a known secret key referenced through {@code x-amz-credential}, matching
     * real S3's behavior of rejecting fabricated or absent credentials with 403 AccessDenied.
     */
    private void validatePresignedPostAuth(Map<String, String> fields, String bucket, String key, int contentLength,
                                          Map<String, List<String>> requestConditions) {
        String policy = fields.get("policy");
        String credential = fields.get("x-amz-credential");
        String signature = fields.get("x-amz-signature");
        String algorithm = fields.get("x-amz-algorithm");
        String date = fields.get("x-amz-date");
        if (policy == null || policy.isEmpty()
                || credential == null || credential.isEmpty()
                || signature == null || signature.isEmpty()
                || algorithm == null || algorithm.isEmpty()
                || date == null || date.isEmpty()) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        if (!"AWS4-HMAC-SHA256".equals(algorithm)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        if (!S3PostPolicySigner.isValidS3CredentialScope(credential)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        if (!S3PostPolicySigner.isConsistentAmzDate(date, credential)) {
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }

        String accessKeyId = credential.split("/", 2)[0];
        String sessionToken = fields.get("x-amz-security-token");
        Optional<String> secretKey = S3PostPolicySigner.resolveSecretKey(iamService, accessKeyId, sessionToken);
        if (secretKey.isEmpty() && S3PostPolicySigner.isExpiredSession(iamService, accessKeyId, sessionToken)) {
            throw new AwsException("ExpiredToken", S3PostPolicySigner.EXPIRED_TOKEN_MESSAGE, 400);
        }
        if (secretKey.isEmpty()
                || !S3PostPolicySigner.verifySignature(policy, credential, signature, secretKey.get())) {
            throw new AwsException("SignatureDoesNotMatch",
                    "The request signature we calculated does not match the signature you provided. "
                            + "Check your key and signing method.", 403);
        }
        recordPostKeyUse(credential);

        // Route through the same bucket-policy/ACL check every other S3 write path uses, so this
        // path automatically inherits any future strengthening there too.
        authorizePostObjectWrite(bucket, key, new S3Service.RequestAuthorization(true, accessKeyId, sessionToken),
                requestConditions);

        validatePolicyExpiration(policy);
        validatePolicyConditions(policy, bucket, fields, contentLength);
    }

    /**
     * Checks a browser POST's write against the bucket policy and ACLs, as every other S3 write is, for each action the
     * IAM table gives a browser POST ({@link IamAuthorizedActions#postObject}), as {@code authorization} sent it.
     */
    private void authorizePostObjectWrite(String bucket, String key, S3Service.RequestAuthorization authorization,
                                          Map<String, List<String>> requestConditions) {
        for (String action : IamAuthorizedActions.postObject()) {
            s3Service.authorizeObjectWrite(bucket, key, null, action, fromHere(authorization), requestConditions);
        }
    }

    private void validatePolicyExpiration(String policyBase64) {
        try {
            byte[] decoded = Base64.getDecoder().decode(policyBase64);
            JsonNode policy = OBJECT_MAPPER.readTree(decoded);
            JsonNode expirationNode = policy.get("expiration");
            if (expirationNode == null || expirationNode.isNull()) {
                throw new AwsException("AccessDenied",
                        "Invalid according to Policy: Policy is missing required field expiration.", 403);
            }
            Instant expiration = Instant.parse(JsonNodes.asText(expirationNode));
            if (Instant.now().isAfter(expiration)) {
                throw new AwsException("AccessDenied",
                        "Invalid according to Policy: Policy expired.", 403);
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("AccessDenied",
                    "Invalid according to Policy: unable to parse policy document.", 403);
        }
    }

    /**
     * Checks a browser POST's policy conditions, its {@code bucket} condition against the name the request gives in
     * place of a bucket: {@code bucket}, or the access point's name the request was routed by
     * ({@link RequestContext#getS3AccessPointRequestedName}), as S3 takes an access point's in place of a bucket's.
     */
    private void validatePolicyConditions(String policyBase64, String routedBucket,
                                           Map<String, String> fields, int contentLength) {
        String requestedName = requestContext == null ? null : requestContext.getS3AccessPointRequestedName();
        String bucket = requestedName != null ? requestedName : routedBucket;
        try {
            byte[] decoded = Base64.getDecoder().decode(policyBase64);
            JsonNode policy = OBJECT_MAPPER.readTree(decoded);
            JsonNode conditions = policy.get("conditions");
            if (conditions == null || !conditions.isArray()) {
                return;
            }
            for (JsonNode condition : conditions) {
                if (condition.isObject()) {
                    validateExactMatchCondition(condition, bucket, fields);
                } else if (condition.isArray()) {
                    validateArrayCondition(condition, bucket, fields, contentLength);
                }
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            LOG.debugv("Failed to parse presigned POST policy: {0}", e.getMessage());
        }
    }

    private void validateExactMatchCondition(JsonNode condition, String bucket, Map<String, String> fields) {
        Iterator<Map.Entry<String, JsonNode>> fieldIter = condition.properties().iterator();
        while (fieldIter.hasNext()) {
            Map.Entry<String, JsonNode> entry = fieldIter.next();
            String fieldName = entry.getKey();
            String expectedValue = JsonNodes.asText(entry.getValue());
            String actualValue;
            String lookupKey = fieldName.toLowerCase(Locale.ROOT);
            if ("bucket".equals(lookupKey)) {
                actualValue = bucket;
            } else {
                actualValue = fields.get(lookupKey);
            }
            if (actualValue == null || !actualValue.equals(expectedValue)) {
                throw policyConditionFailed("[\"eq\", \"$" + fieldName + "\", \"" + expectedValue + "\"]");
            }
        }
    }

    private void validateArrayCondition(JsonNode condition, String bucket,
                                        Map<String, String> fields, int contentLength) {
        if (condition.size() < 3) {
            return;
        }
        String operator = JsonNodes.asText(condition.get(0)).toLowerCase(Locale.ROOT);
        if ("content-length-range".equals(operator)) {
            long min = contentLengthBound(condition, 1);
            long max = contentLengthBound(condition, 2);
            if (contentLength < min) {
                throw S3Service.entityTooSmall(contentLength, min);
            }
            if (contentLength > max) {
                throw S3Service.entityTooLarge(contentLength, max);
            }
        } else if ("eq".equals(operator)) {
            String fieldRef = JsonNodes.asText(condition.get(1));
            String expectedValue = JsonNodes.asText(condition.get(2));
            String fieldName = fieldRef.startsWith("$") ? fieldRef.substring(1) : fieldRef;
            String actualValue = resolveFieldValue(fieldName.toLowerCase(Locale.ROOT), bucket, fields);
            if (actualValue == null || !actualValue.equals(expectedValue)) {
                throw policyConditionFailed("[\"eq\", \"$" + fieldName + "\", \"" + expectedValue + "\"]");
            }
        } else if ("starts-with".equals(operator)) {
            String fieldRef = JsonNodes.asText(condition.get(1));
            String prefix = JsonNodes.asText(condition.get(2));
            String fieldName = fieldRef.startsWith("$") ? fieldRef.substring(1) : fieldRef;
            String actualValue = resolveFieldValue(fieldName.toLowerCase(Locale.ROOT), bucket, fields);
            if (actualValue == null || !actualValue.startsWith(prefix)) {
                throw policyConditionFailed("[\"starts-with\", \"$" + fieldName + "\", \"" + prefix + "\"]");
            }
        }
    }

    /**
     * One bound of a content-length-range condition: a number that fits in a long, any fraction dropped,
     * or a string holding a whole number that does. Any other bound fails the condition, as S3 answers
     * {@code ["content-length-range", "test", "10"]}.
     */
    private static long contentLengthBound(JsonNode condition, int index) {
        JsonNode bound = condition.get(index);
        if (bound.isNumber() && JsonNodes.canConvertToLong(bound)) {
            return JsonNodes.longValue(bound);
        }
        if (bound.isString()) {
            try {
                return Long.parseLong(bound.stringValue(null));
            } catch (NumberFormatException e) {
                throw policyConditionFailed(policyConditionText(condition));
            }
        }
        throw policyConditionFailed(policyConditionText(condition));
    }

    /** A policy condition as S3 quotes it in an error: its elements as JSON, comma-separated. */
    private static String policyConditionText(JsonNode condition) {
        StringJoiner elements = new StringJoiner(", ", "[", "]");
        for (JsonNode element : condition) {
            elements.add(element.toString());
        }
        return elements.toString();
    }

    private static AwsException policyConditionFailed(String condition) {
        return new AwsException("AccessDenied",
                "Invalid according to Policy: Policy Condition failed: " + condition, 403);
    }

    private static String resolveFieldValue(String fieldName, String bucket, Map<String, String> fields) {
        if ("bucket".equals(fieldName)) {
            return bucket;
        }
        return fields.get(fieldName);
    }

    /** The Object Lock settings a PutObject, CopyObject or CreateMultipartUpload asks for in its headers. */
    private record ObjectLockHeaders(String mode, Instant retainUntilDate, String legalHoldStatus) {
    }

    /**
     * Reads the Object Lock headers of a PutObject, CopyObject or CreateMultipartUpload, refusing
     * them as S3 was recorded refusing them, with InvalidArgument naming the header: a mode and a
     * retain-until date come together or not at all, checked first, and the mode is GOVERNANCE or
     * COMPLIANCE. A date that is not an ISO 8601 timestamp is refused the same way; S3 was not
     * recorded on that one, so its message is floci's.
     */
    private static ObjectLockHeaders objectLockHeaders(HttpHeaders httpHeaders) {
        String mode = httpHeaders.getHeaderString("x-amz-object-lock-mode");
        String retainUntil = httpHeaders.getHeaderString("x-amz-object-lock-retain-until-date");
        if ((mode == null) != (retainUntil == null)) {
            throw new AwsException("InvalidArgument",
                    "x-amz-object-lock-retain-until-date and x-amz-object-lock-mode must both be supplied", 400,
                    Map.of("ArgumentName",
                            mode == null ? "x-amz-object-lock-mode" : "x-amz-object-lock-retain-until-date"));
        }
        if (mode != null && !"GOVERNANCE".equals(mode) && !"COMPLIANCE".equals(mode)) {
            throw new AwsException("InvalidArgument", "Unknown wormMode directive.", 400,
                    Map.of("ArgumentName", "x-amz-object-lock-mode", "ArgumentValue", mode));
        }
        Instant retainUntilDate = null;
        if (retainUntil != null) {
            try {
                retainUntilDate = Instant.parse(retainUntil);
            } catch (DateTimeParseException e) {
                throw new AwsException("InvalidArgument",
                        "The x-amz-object-lock-retain-until-date header must be an ISO 8601 timestamp.", 400,
                        Map.of("ArgumentName", "x-amz-object-lock-retain-until-date", "ArgumentValue", retainUntil));
            }
        }
        return new ObjectLockHeaders(mode, retainUntilDate,
                httpHeaders.getHeaderString("x-amz-object-lock-legal-hold"));
    }

    /**
     * Resolves the inline {@code x-amz-tagging} value for PutObject, CreateMultipartUpload and
     * a CopyObject that replaces its source's tags, from the same source the policy checks read it
     * from ({@link UrlEncodedTags#headerOrQuery}), so a policy sees the tags the object gets. The signed
     * request header wins; otherwise the value comes from the {@code x-amz-tagging}
     * query parameter, where SDK presigners hoist the header while signing only {@code host}.
     * JAX-RS decodes the query value once, which yields the same URL-encoded {@code k=v&k=v}
     * string the header form carries, so both sources feed
     * {@link UrlEncodedTags#parse} unchanged. Real S3 honors both forms.
     */
    private static String resolveInlineTaggingSource(String taggingHeader, UriInfo uriInfo) {
        return resolveInlineTaggingSource(taggingHeader, ResteasyRequests.queryParameters(uriInfo));
    }

    private static String resolveInlineTaggingSource(String taggingHeader, MultivaluedMap<String, String> query) {
        return UrlEncodedTags.headerOrQuery(taggingHeader, query, "x-amz-tagging");
    }

    /**
     * Extracts the object key from the raw Vert.x request path, preserving leading slashes
     * that JAX-RS path normalization would otherwise strip.
     */
    private String extractObjectKey(UriInfo uriInfo, String bucket) {
        return extractObjectKey(uriInfo, bucket, null);
    }

    private String extractObjectKey(UriInfo uriInfo, String bucket, String fallbackKey) {
        validateRawUri();
        String rawPath = currentVertxRequest.getCurrent().request().path();
        // A virtual-hosted raw path is the key alone (see S3ObjectKeys.isVirtualHostedRawPath):
        // searching it for "/<bucket>/" finds that string only when the KEY happens to contain the
        // bucket's name as a segment, and everything up to that segment was then dropped from the key.
        String key = S3ObjectKeys.fromRawPath(rawPath, uriInfo.getRequestUri().getPath(), bucket);
        if (key == null) {
            // Should not happen on standard /{bucket}/{key:.+} routes, but can happen when
            // requests are rerouted from a single-segment route (e.g. createBucket / handleBucketPost)
            String pathKey = uriInfo.getPathParameters().getFirst("key");
            key = pathKey != null ? pathKey : fallbackKey;
        }
        validateKeyNoTraversal(key);
        return key;
    }

    private void validateKeyNoTraversal(String key) {
        if (key == null) return;
        // Only a ".." segment can leave the sandbox below, and only NUL makes the key an invalid path.
        if (key.indexOf("..") < 0 && key.indexOf('\0') < 0) {
            return;
        }
        try {
            // Use a dummy root to mirror the service pattern, allowing leading slashes but keeping them in sandbox
            java.nio.file.Path dummyRoot = java.nio.file.Path.of("/s3-sandbox");
            String safeKey = key;
            while (safeKey.startsWith("/")) {
                safeKey = safeKey.substring(1);
            }
            java.nio.file.Path resolved = dummyRoot.resolve(safeKey).normalize();
            if (!resolved.startsWith(dummyRoot)) {
                throw new AwsException("InvalidKey", "The specified key is invalid.", 400);
            }
        } catch (java.nio.file.InvalidPathException e) {
            throw new AwsException("InvalidKey", "The specified key contains invalid characters.", 400);
        }
    }

    /**
     * Refuses a bucket request that names a sub-resource the handler above did not serve, rather than running the
     * bucket's own operation in its place, which would create, list or delete the bucket.
     */
    private static void rejectUnservedSubresource(String method, UriInfo uriInfo) {
        rejectUnservedSubresource(method, S3BucketSubresources.vendored(), uriInfo);
    }

    /**
     * Refuses a request that names one of {@code subresources} the handler above did not serve: one S3 defines for the
     * method is not implemented here, and one it defines for other methods only is not allowed. The names are read
     * from the parsed query parameters, as the IAM check reads them, so an escaped {@code &} inside a value, as in
     * {@code ?prefix=reports%26abac}, names no sub-resource.
     */
    private static void rejectUnservedSubresource(String method, S3BucketSubresources subresources, UriInfo uriInfo) {
        MultivaluedMap<String, String> params = ResteasyRequests.queryParameters(uriInfo);
        boolean named = false;
        for (String name : subresources.names()) {
            if (params.containsKey(name)) {
                if (!subresources.operations(method, name).isEmpty()) {
                    throw new AwsException("NotImplemented",
                            "A header you provided implies functionality that is not implemented.", 501);
                }
                named = true;
            }
        }
        if (named) {
            throw new AwsException("MethodNotAllowed",
                    "The specified method is not allowed against this resource.", 405);
        }
    }

    private void validateRawUri() {
        String rawPath = currentVertxRequest.getCurrent().request().path();
        String decodedPath;
        try {
            decodedPath = S3ObjectKeys.decodePath(rawPath);
        }
        catch (IllegalArgumentException e) {
            throw new AwsException("BadRequest", null, 400);
        }
        if (decodedPath.indexOf("..") < 0) {
            return;
        }

        String[] segments = decodedPath.split("/", -1);
        int firstKeySegment = decodedPath.startsWith("/") ? 2 : 1;
        if (segments.length <= firstKeySegment) {
            return;
        }

        int depth = 0;
        for (int index = firstKeySegment; index < segments.length; index++) {
            String segment = segments[index];
            if (segment.isEmpty() || ".".equals(segment)) {
                continue;
            }
            if ("..".equals(segment)) {
                if (depth == 0) {
                    throw new AwsException("BadRequest", null, 400);
                }
                depth--;
            }
            else {
                depth++;
            }
        }
    }

    private Response handleGetBucketWebsite(String bucket) {
        WebsiteConfiguration config = s3Service.getBucketWebsite(bucket);
        if (config.getRedirectAllRequestsTo() != null) {
            return Response.ok(redirectAllWebsiteXml(config.getRedirectAllRequestsTo())).build();
        }
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("WebsiteConfiguration", AwsNamespaces.S3)
                .start("IndexDocument")
                .elem("Suffix", config.getIndexDocument())
                .end("IndexDocument");
        if (config.getErrorDocument() != null) {
            xml.start("ErrorDocument")
               .elem("Key", config.getErrorDocument())
               .end("ErrorDocument");
        }
        xml.end("WebsiteConfiguration");
        return Response.ok(xml.build()).build();
    }

    /**
     * AWS accepts any integer from 0 to {@link Integer#MAX_VALUE} for {@code max-keys} and treats
     * a missing parameter as 1000. Zero is a valid request for an empty page. Anything else,
     * negative, non-numeric or overflowing, is rejected with the same InvalidArgument response.
     */
    private static int resolveMaxKeys(String value) {
        return resolveListingLimit(value, "maxKeys", Integer.MAX_VALUE,
                "Argument maxKeys must be an integer between 0 and 2147483647");
    }

    private static int resolveListingLimit(String value, String argumentName, int cap, String message) {
        if (value == null) {
            return 1000;
        }
        if (value.matches("\\d{1,10}") && Long.parseLong(value) <= Integer.MAX_VALUE) {
            return Math.min(cap, Integer.parseInt(value));
        }
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("ArgumentName", argumentName);
        detail.put("ArgumentValue", value);
        throw new AwsException("InvalidArgument", message, 400, detail);
    }

    private Response handlePutBucketWebsite(String bucket, byte[] body) {
        String xml = xmlBody(body);
        List<String> children = XmlParser.childElementNames(xml, "WebsiteConfiguration");
        if (children.contains("RedirectAllRequestsTo")) {
            s3Service.putBucketWebsite(bucket, redirectAllConfiguration(body, xml, children));
            return Response.ok().build();
        }
        String indexDoc = XmlParser.extractFirst(xml, "Suffix", null);
        String errorDoc = XmlParser.extractFirst(xml, "Key", null);
        if (indexDoc == null) {
            throw new AwsException("MalformedXML", "IndexDocument.Suffix is required.", 400);
        }
        s3Service.putBucketWebsite(bucket, new WebsiteConfiguration(indexDoc, errorDoc));
        return Response.ok().build();
    }

    private static WebsiteConfiguration redirectAllConfiguration(byte[] body, String xml, List<String> children) {
        try {
            XmlParser.parseDocument(body);
        } catch (Exception malformed) {
            throw new AwsException("MalformedXML",
                    "The XML you provided was not well-formed or did not validate against our published schema.", 400);
        }
        if (children.size() != 1) {
            throw new AwsException("MalformedXML",
                    "RedirectAllRequestsTo cannot be combined with IndexDocument, ErrorDocument or RoutingRules.", 400);
        }
        String hostName = trimmedOrEmpty(XmlParser.extractFirst(xml, "HostName", null));
        if (!isRedirectHostName(hostName)) {
            throw new AwsException("MalformedXML", "RedirectAllRequestsTo.HostName must be a host name.", 400);
        }
        String protocol = trimmedOrEmpty(XmlParser.extractFirst(xml, "Protocol", null));
        if (protocol.isEmpty()) {
            protocol = null;
        } else if (!"http".equals(protocol) && !"https".equals(protocol)) {
            throw new AwsException("MalformedXML", "RedirectAllRequestsTo.Protocol must be http or https.", 400);
        }
        return new WebsiteConfiguration(new RedirectAllRequestsTo(hostName, protocol));
    }

    private static String trimmedOrEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private static boolean isRedirectHostName(String hostName) {
        return !hostName.isEmpty() && hostName.chars().noneMatch(c ->
                Character.isWhitespace(c) || c == '/' || c == '?' || c == '#' || c == '@');
    }

    private static String redirectAllWebsiteXml(RedirectAllRequestsTo redirect) {
        XmlBuilder xml = new XmlBuilder()
                .raw("<?xml version=\"1.0\" encoding=\"UTF-8\"?>")
                .start("WebsiteConfiguration", AwsNamespaces.S3)
                .start("RedirectAllRequestsTo")
                .elem("HostName", redirect.getHostName());
        if (redirect.getProtocol() != null) {
            xml.elem("Protocol", redirect.getProtocol());
        }
        return xml.end("RedirectAllRequestsTo")
                .end("WebsiteConfiguration")
                .build();
    }

    /**
     * Authorizes the read of the CopyObject/UploadPartCopy source the IAM table gives {@code operation}
     * ({@link IamAuthorizedActions#copySource}), {@code s3:GetObject}, or {@code s3:GetObjectVersion} for a copy
     * naming the source's version, which only ever appears
     * in the {@code x-amz-copy-source} header and is otherwise invisible to the request-level IAM filter
     * that authorizes the destination from the URL path. Real S3 requires both permissions: a caller
     * allowed to write to the destination bucket must not be able to exfiltrate an object it cannot read.
     * IAM checks it against the request's credential, the header's or a presigned URL's, as the filter
     * checks the destination. A no-op when IAM enforcement is disabled, matching
     * {@link IamEnforcementFilter}'s own bypass rules. Each companion the generated table gives
     * {@code operation} on the source ({@link IamAuthorizedActions.Companion#source}) that the request sets is
     * checked on it as well, as the source's version where the copy names one. A read that is allowed is still
     * refused when the bucket's owner is not the one {@code x-amz-source-expected-bucket-owner} names, sent as a
     * header or in a presigned URL's query.
     */
    private void authorizeCopySourceRead(HttpHeaders httpHeaders, UriInfo uriInfo, String operation,
                                         CopySourceRef source, S3Service.RequestAuthorization authorization) {
        String read = IamAuthorizedActions.copySource("s3", operation.substring(operation.indexOf(':') + 1))
                .orElseThrow(() -> new IllegalStateException("The IAM authorized action map gives " + operation
                        + " no read of its source"))
                .forVersion(source.versionId());
        List<String> actions = new ArrayList<>(List.of(read));
        for (IamAuthorizedActions.Companion companion : IamAuthorizedActions.companions(operation)) {
            String action = S3ObjectActions.forVersion(companion.action(), source.versionId());
            if (companion.source() && !companion.copied() && companion.setIn(httpHeaders::getHeaderString)
                    && !actions.contains(action)) {
                actions.add(action);
            }
        }
        String throughPoint = requestContext == null ? null : requestContext.getS3AccessPointArn();
        S3AccessPointService points = throughPoint == null ? null : s3Service.resolveAccessPointService();
        S3AccessPoint sourcePoint = points == null ? null : points.findByArn(throughPoint).orElse(null);
        if (sourcePoint != null && !s3Service.connectionAllowedBy(sourcePoint,
                RequestConnection.ofCurrent(currentVertxRequest), read)) {
            // The source's access point "will only allow connections from the specified VPC ID".
            throw new AwsException("AccessDenied", "Access Denied", 403);
        }
        String credential = iamCredential(httpHeaders, uriInfo);
        for (String action : actions) {
            authorizeSourceIdentity(credential, source, action, authorization);
        }
        s3Service.authorizeCopySourceRead(source.bucket(), source.objectKey(), source.versionId(), read,
                authorization);
        for (String action : actions.subList(1, actions.size())) {
            s3Service.authorizeObjectRead(source.bucket(), source.objectKey(), source.versionId(), action,
                    authorization);
        }
        s3Service.requireExpectedBucketOwner(source.bucket(), source.objectKey(),
                UrlEncodedTags.headerOrQuery(httpHeaders.getHeaderString(SOURCE_EXPECTED_BUCKET_OWNER),
                        ResteasyRequests.queryParameters(uriInfo), SOURCE_EXPECTED_BUCKET_OWNER));
    }

    /**
     * The credential a query floci-duck runs for SelectObjectContent reads the object with. Where S3 checks
     * signatures it is the caller's own, which S3 verified on this request and checks the read against as it
     * checked the request. An unsigned caller has none: the local {@code test} key, which S3 accepts and which
     * reads the default account's buckets, reads the object when that account holds it. Elsewhere it is the id of
     * the account whose bucket holds the object, which routes the read to that account's buckets, as Athena's
     * reads are routed.
     */
    private S3SelectService.DuckCredential selectCredential(HttpHeaders httpHeaders, UriInfo uriInfo, String bucket) {
        String owner = s3Service.getBucketOwnerAccountId(bucket);
        if (s3Service.isAuthEnforced() || config.auth().validateSignatures()) {
            S3Service.RequestAuthorization caller = S3RequestAuthorizationParser.parse(httpHeaders, uriInfo);
            if (caller.accessKeyId() == null && owner.equals(config.defaultAccountId())) {
                return new S3SelectService.DuckCredential(SigV4RequestValidator.LEGACY_ACCESS_KEY_ID,
                        SigV4RequestValidator.LEGACY_SECRET_KEY, null);
            }
            if (caller.accessKeyId() != null) {
                Optional<String> secret = S3PostPolicySigner.resolveSecretKey(iamService, caller.accessKeyId(),
                        caller.sessionToken());
                if (secret.isPresent()) {
                    return new S3SelectService.DuckCredential(caller.accessKeyId(), secret.get(),
                            caller.sessionToken());
                }
            }
        }
        return S3SelectService.DuckCredential.account(owner);
    }

    /**
     * Authorizes a read of an object's data or metadata by {@code operation}: GetObject, HeadObject,
     * GetObjectAttributes or SelectObjectContent, which AWS answers for a missing key, or one whose current version is
     * a delete marker, with {@code NoSuchKey} only when the caller may also take the action the IAM table gives the
     * operation for telling a missing object apart ({@link IamAuthorizedActions#missingObject}), and with
     * {@code AccessDenied} otherwise. S3's own check covers the bucket policy (see
     * {@link S3Service#authorizeObjectDataRead}); IAM, when it enforces, checks that action here against the caller's
     * identity policies, as request-level IAM checks only the read, on the access point the read is made through as
     * well. A version a request names is not covered, nor is an unsigned request, which IAM does not check.
     */
    private void authorizeObjectDataRead(HttpHeaders httpHeaders, UriInfo uriInfo, String operation, String bucket,
                                         String key, String versionId, S3Service.RequestAuthorization authorization) {
        s3Service.authorizeObjectDataRead(operation, bucket, key, versionId, authorization);
        String credential = iamCredential(httpHeaders, uriInfo);
        Optional<String> listing = IamAuthorizedActions.missingObject("s3", operation);
        if (versionId != null || credential == null || listing.isEmpty() || !iamEnforcementFilter.enforces()
                || !s3Service.currentObjectMissing(bucket, key)) {
            return;
        }
        // IAM resolves the bucket policy and its owner itself, with the request's global condition keys and the
        // bucket's tags, as it does for an ordinary listing, first on the access point the read is made through, by
        // its policy, as a listing through it is.
        String resource = S3ResourceArns.bucket(s3Service.bucketPartition(bucket), bucket);
        try {
            for (String checked : throughRequestAccessPoint(resource, listing.get())) {
                iamEnforcementFilter.authorizeEntryResource(credential, listing.get(), checked);
            }
        } catch (AwsException e) {
            if ("AccessDenied".equals(e.getErrorCode())) {
                throw new AwsException("AccessDenied", "Access Denied", 403);
            }
            throw e;
        }
    }

    /**
     * {@code response} without each header the generated table says {@code operation} returns only to a caller
     * allowed an action ({@link IamAuthorizedActions#returnedOnlyIf}), where the caller is not allowed it on the
     * object: HeadObject's {@code x-amz-object-lock-mode} "is only returned if the requester has the
     * s3:GetObjectRetention permission". IAM decides it under enforcement for a request naming a credential, as it
     * decides a Lambda GetFunction's tags, and S3 itself where it checks the request's access, against the bucket
     * policy. A check that fails for any reason withholds the header, so a response whose body is handed off is
     * still returned.
     */
    private Response withoutUnallowedHeaders(Response response, String operation, String bucket, String key,
                                             String versionId, HttpHeaders httpHeaders, UriInfo uriInfo,
                                             S3Service.RequestAuthorization authorization) {
        Response.ResponseBuilder withheld = null;
        for (IamAuthorizedActions.ReturnedOnlyIf gate : IamAuthorizedActions.returnedOnlyIf(operation)) {
            if (gate.header() == null || !response.getHeaders().containsKey(gate.header())
                    || allowsObjectRead(gate.action(), bucket, key, versionId, httpHeaders, uriInfo, authorization)) {
                continue;
            }
            withheld = withheld == null ? Response.fromResponse(response) : withheld;
            withheld.header(gate.header(), null);
        }
        return withheld == null ? response : withheld.build();
    }

    /**
     * Whether the caller is allowed {@code action} on the object, as {@link #withoutUnallowedHeaders} asks it, and
     * first on the object through the access point the request is made through ({@link #throughRequestAccessPoint}),
     * which the access point's policy decides.
     */
    private boolean allowsObjectRead(String action, String bucket, String key, String versionId,
                                     HttpHeaders httpHeaders, UriInfo uriInfo,
                                     S3Service.RequestAuthorization authorization) {
        try {
            String credential = iamCredential(httpHeaders, uriInfo);
            if (credential != null && iamEnforcementFilter.enforces()) {
                String checkedAction = S3ObjectActions.forVersion(action, versionId);
                for (String checked : throughRequestAccessPoint(
                        S3ResourceArns.object(s3Service.bucketPartition(bucket), bucket, key))) {
                    iamEnforcementFilter.authorizeEntryResource(credential, checkedAction, checked);
                }
            }
            s3Service.authorizeObjectRead(bucket, key, versionId, action, authorization);
            return true;
        } catch (AwsException e) {
            LOG.debugv("{0} is withheld from the response: {1}", action, e.getErrorCode());
            return false;
        }
    }

    /**
     * A copy under the default {@code COPY} tagging directive gives the new object the source's tags,
     * and the permissions table makes a copy that puts the object with tags need s3:PutObjectTagging
     * on the destination, as an object created with tags does. IamEnforcementFilter checks the tags a
     * request sends; only the source tells whether a copy carries any, so this checks them here, once
     * {@link #authorizeCopySourceRead} has allowed the source to be read, against IAM and against the
     * bucket policy S3 checks itself, under {@code floci.services.s3.enforce-auth} and for an anonymous
     * request under IAM enforcement. The source is read only when one of them applies: IAM enforcement is
     * on and the request names a credential, the header's or a presigned URL's, or S3's own check is.
     */
    private void authorizeCopiedTags(HttpHeaders httpHeaders, UriInfo uriInfo, CopySourceRef source,
                                     S3AccessPoint sourceAp, String destBucket, String destKey,
                                     S3Service.RequestAuthorization authorization) {
        String credential = iamCredential(httpHeaders, uriInfo);
        boolean checksIdentity = config.services().iam().enforcementEnabled() && credential != null;
        if ((!checksIdentity && !s3Service.checksAccess(authorization))
                || "REPLACE".equalsIgnoreCase(httpHeaders.getHeaderString("x-amz-tagging-directive"))) {
            return;
        }
        Map<String, String> sourceTags;
        try {
            sourceTags = withAccessPointRoute(sourceAp,
                    () -> s3Service.getObjectTagging(source.bucket(), source.objectKey(), source.versionId()));
        } catch (AwsException e) {
            if (!MISSING_OBJECT_ERRORS.contains(e.getErrorCode())) {
                throw e;
            }
            // A missing source has no tags to copy, and the copy reports it missing.
            return;
        }
        if (sourceTags.isEmpty()) {
            return;
        }
        // The tagging action a copy putting the object with tags needs, from the tag-on-create table.
        for (String action : IamConditionContextResolver.taggingActions(IamAuthorizedActions.actionFor("s3",
                "CopyObject"))) {
            authorizeCopiedTag(credential, checksIdentity, action, destBucket, destKey, authorization);
        }
    }

    private void authorizeCopiedTag(String credential, boolean checksIdentity, String action, String destBucket,
                                    String destKey, S3Service.RequestAuthorization authorization) {
        if (checksIdentity) {
            authorizeDestinationIdentity(credential, action, destBucket, destKey, authorization);
        }
        s3Service.authorizeObjectCreationSetting(destBucket, destKey, action, authorization.withoutRequestKeys(), null);
    }

    /**
     * IAM's check of {@code action} on a copy's destination object for the caller {@code credential} names, against
     * the caller's policies and the bucket's policy, and first on the object through the access point the copy writes
     * through ({@link #throughRequestAccessPoint}), which the access point's policy decides with the access point's
     * tags ({@link IamEnforcementFilter#authorizeEntryResource}).
     */
    private void authorizeDestinationIdentity(String credential, String action, String destBucket, String destKey,
                                              S3Service.RequestAuthorization authorization) {
        String resource = S3ResourceArns.object(s3Service.bucketPartition(destBucket), destBucket, destKey);
        for (String checked : throughRequestAccessPoint(resource)) {
            if (!checked.equals(resource)) {
                iamEnforcementFilter.authorizeEntryResource(credential, action, checked);
            }
        }
        S3Service.SignedPrincipalResourcePolicyEvaluation resourcePolicyEvaluation =
                s3Service.signedPrincipalResourcePolicyDecision(destBucket, action, resource, authorization);
        iamEnforcementFilter.authorizeAdditionalResource(credential, action, resource,
                resourcePolicyEvaluation.decision(), resourcePolicyEvaluation.resourceOwnerAccountId());
    }

    /**
     * {@code resource} and first the resource through the access point the request is made through that it pairs
     * with for the request's operation ({@link AccessPointRequests#through}); {@code resource} alone for a request
     * made through none.
     */
    private List<String> throughRequestAccessPoint(String resource) {
        return throughRequestAccessPoint(resource, null);
    }

    /**
     * {@link #throughRequestAccessPoint(String)} for a check of {@code action} the request makes besides its own
     * ({@link AccessPointRequests#through(String, String, List, String)}).
     */
    private List<String> throughRequestAccessPoint(String resource, String action) {
        return requestContext == null ? List.of(resource)
                : AccessPointRequests.through(requestContext.getS3AccessPointOperation(), action, List.of(resource),
                        requestContext.getS3AccessPointArn());
    }

    /**
     * IAM's check of {@code action} on a copy's source object for the caller {@code credential} names, against the
     * caller's policies and the source bucket's policy together, each with the tags of the version the copy reads as
     * {@code s3:ExistingObjectTag/<key>}, as that version's own read is checked; nothing for a request naming no
     * credential, or with IAM enforcement off. A source read through an access point is checked first on the object
     * through it, against the access point's policy ({@link S3Service#signedPrincipalAccessPointDecision}).
     */
    private void authorizeSourceIdentity(String credential, CopySourceRef source, String action,
                                         S3Service.RequestAuthorization authorization) {
        String resource = S3ResourceArns.object(
                s3Service.bucketPartition(source.bucket()), source.bucket(), source.objectKey());
        S3Service.ThroughAccessPointEvaluation through = s3Service.signedPrincipalAccessPointDecision(
                source.bucket(), source.objectKey(), source.versionId(), action, resource, authorization);
        if (through != null) {
            // The source's tags are its object's, read from the bucket, while it is checked through the access point.
            iamEnforcementFilter.authorizeObjectResource(credential, action, through.resourceArn(), resource,
                    source.versionId(), through.evaluation().decision(),
                    through.evaluation().resourceOwnerAccountId());
        }
        S3Service.SignedPrincipalResourcePolicyEvaluation resourcePolicyEvaluation =
                s3Service.signedPrincipalResourcePolicyDecision(source.bucket(), source.objectKey(),
                        source.versionId(), action, resource, authorization);
        iamEnforcementFilter.authorizeObjectResource(credential, action, resource, source.versionId(),
                resourcePolicyEvaluation.decision(), resourcePolicyEvaluation.resourceOwnerAccountId());
    }

    /**
     * A copy under the {@code COPY} annotation directive, which a request naming none is under ("If this header
     * isn't specified, COPY is the default behavior."), gives the new object the source's annotations, and the API
     * reference says it then needs s3:GetObjectAnnotation on the source and s3:PutObjectAnnotation on the destination:
     * the companions the generated table gives CopyObject for what it carries over
     * ({@link IamAuthorizedActions.Companion#copied}). Only the source tells whether a copy carries any, so they are
     * checked here, as {@link #authorizeCopiedTags} checks copied tags, for a source holding annotations, each on the
     * object it names, against IAM and against the bucket policy S3 checks itself. {@code directive} is the one the
     * copy applies, null where the request names none.
     */
    private void authorizeCopiedAnnotations(HttpHeaders httpHeaders, UriInfo uriInfo, CopySourceRef source,
                                            S3AccessPoint sourceAp, String destBucket, String destKey,
                                            String directive, S3Service.RequestAuthorization authorization) {
        String credential = iamCredential(httpHeaders, uriInfo);
        boolean checksIdentity = config.services().iam().enforcementEnabled() && credential != null;
        if (!checksIdentity && !s3Service.checksAccess(authorization)) {
            return;
        }
        List<IamAuthorizedActions.Companion> carried = IamAuthorizedActions.companions("s3:CopyObject").stream()
                .filter(companion -> companion.copied() && ANNOTATION_DIRECTIVE.equals(companion.header())
                        && companion.setIn(name -> directive))
                .toList();
        if (carried.isEmpty()) {
            return;
        }
        try {
            boolean hasAnnotations = withAccessPointRoute(sourceAp,
                    () -> s3Service.hasObjectAnnotations(source.bucket(), source.objectKey(), source.versionId()));
            if (!hasAnnotations) {
                return;
            }
        } catch (AwsException e) {
            if (!MISSING_OBJECT_ERRORS.contains(e.getErrorCode())) {
                throw e;
            }
            // A missing source has no annotations to copy, and the copy reports it missing.
            return;
        }
        for (IamAuthorizedActions.Companion companion : carried) {
            String action = companion.source()
                    ? S3ObjectActions.forVersion(companion.action(), source.versionId()) : companion.action();
            if (checksIdentity && companion.source()) {
                withAccessPointRoute(sourceAp,
                        () -> authorizeSourceIdentity(credential, source, action, authorization));
            } else if (checksIdentity) {
                authorizeDestinationIdentity(credential, action, destBucket, destKey, authorization);
            }
            if (companion.source()) {
                withAccessPointRoute(sourceAp,
                        () -> s3Service.authorizeObjectRead(source.bucket(), source.objectKey(), source.versionId(),
                                action, authorization));
            } else {
                s3Service.authorizeObjectCreationSetting(destBucket, destKey, action, authorization, null);
            }
        }
    }

    /**
     * Checks the requests S3 makes to KMS as the caller for {@code operation}, which the generated table gives it from
     * the S3 user guide ({@link IamAuthorizedActions#forwarded}): each action on the KMS key what the operation writes
     * or reads is encrypted with ({@code target}), a customer managed key or the AWS managed key one naming none uses
     * ({@link S3Service#creationKmsKey}), or, for one needed on a copy's source, the key the source is encrypted with
     * ({@code source}); a PutObject encrypting with one needs {@code kms:GenerateDataKey}
     * on it, and a GetObject reading an object encrypted with one {@code kms:Decrypt}. IAM decides each under
     * enforcement for a request naming a credential, the header's or a presigned URL's
     * ({@link IamEnforcementFilter#authorizeForwarded}); a key is looked up only then, and a null one, or a null
     * supplier, needs nothing.
     */
    private void authorizeKmsKeys(HttpHeaders httpHeaders, UriInfo uriInfo, String operation,
                                  Supplier<S3Service.NamedKmsKey> target, Supplier<S3Service.NamedKmsKey> source) {
        if (!IamAuthorizedActions.forwarded(operation).isEmpty() && iamEnforcementFilter.enforces()) {
            authorizeKmsKeys(iamCredential(httpHeaders, uriInfo), operation, target, source);
        }
    }

    /**
     * As {@link #authorizeKmsKeys(HttpHeaders, UriInfo, String, Supplier, Supplier)}, for a request whose credential
     * is {@code credential}, as a browser POST's form carries it; null for none, which needs nothing.
     */
    private void authorizeKmsKeys(String credential, String operation, Supplier<S3Service.NamedKmsKey> target,
                                  Supplier<S3Service.NamedKmsKey> source) {
        List<IamAuthorizedActions.Forwarded> uses = IamAuthorizedActions.forwarded(operation);
        if (credential == null || uses.isEmpty() || !iamEnforcementFilter.enforces()) {
            return;
        }
        for (IamAuthorizedActions.Forwarded use : uses) {
            Supplier<S3Service.NamedKmsKey> named = use.source() ? source : target;
            S3Service.NamedKmsKey key = named == null ? null : named.get();
            if (key != null) {
                iamEnforcementFilter.authorizeForwarded(credential, use, key.name(), key.account(), key.region(),
                        s3Service.forwardedKmsRequest(use.context(), key));
            }
        }
    }

    /**
     * The KMS key an object a PutObject, CopyObject, CreateMultipartUpload or browser POST writes to {@code bucket} is
     * encrypted with, by the encryption its headers name, read through {@code header} (a POST's form fields, the
     * headers' names in lower case), else the bucket's default ({@link S3Service#creationKmsKey}), with the S3 Bucket
     * Key and the encryption context pairs its headers give it, a copy keeping the Bucket Key of its {@code source}
     * ({@link S3Service#copiedBucketKey(Boolean, String, String, String)}; null for no copy). A write is under a
     * customer-provided key, not the bucket's default, as the write reads its SSE-C headers
     * ({@link S3Service#namesCustomerKey}): a blank one asks for none.
     */
    private S3Service.NamedKmsKey creationKmsKey(String bucket, String key, Function<String, String> header,
                                                 CopySourceRef source) {
        return creationKmsKey(bucket, key, header, source, null);
    }

    private S3Service.NamedKmsKey creationKmsKey(String bucket, String key, Function<String, String> header,
                                                 CopySourceRef source, S3AccessPoint sourceAp) {
        Boolean requested = bucketKeyChoice(header.apply(BUCKET_KEY_HEADER));
        return s3Service.creationKmsKey(bucket, key, header.apply("x-amz-server-side-encryption"),
                header.apply("x-amz-server-side-encryption-aws-kms-key-id"),
                S3Service.namesCustomerKey(header.apply("x-amz-server-side-encryption-customer-algorithm"),
                        header.apply("x-amz-server-side-encryption-customer-key"),
                        header.apply("x-amz-server-side-encryption-customer-key-md5")),
                source == null ? requested
                        : withAccessPointRoute(sourceAp,
                                () -> s3Service.copiedBucketKey(requested, source.bucket(), source.objectKey(),
                                        source.versionId())),
                S3Service.providedEncryptionContext(header.apply(S3Service.ENCRYPTION_CONTEXT_HEADER)));
    }

    /**
     * Runs {@code work} with the request in {@code region} and that Region's partition, as a request signed for it
     * runs ({@link RequestContext#applyRegion}), and the request's own back after it; as it is for a null one.
     */
    private void inRegion(String region, Runnable work) {
        if (region == null) {
            work.run();
            return;
        }
        String ownRegion = requestContext.getRegion();
        String ownPartition = requestContext.getPartition();
        requestContext.applyRegion(region, regionResolver);
        try {
            work.run();
        } finally {
            requestContext.setRegion(ownRegion);
            requestContext.setPartition(ownPartition);
        }
    }

    /** A write's {@link #BUCKET_KEY_HEADER} choice: {@code true} or {@code false}, null where it sends none. */
    private static Boolean bucketKeyChoice(String header) {
        return header == null ? null : Boolean.valueOf(header.trim());
    }

    /** The encryption context pairs a write provides ({@link S3Service#providedEncryptionContext}). */
    private static Map<String, String> providedEncryptionContext(HttpHeaders httpHeaders) {
        return S3Service.providedEncryptionContext(httpHeaders.getHeaderString(S3Service.ENCRYPTION_CONTEXT_HEADER));
    }

    /** The caller S3's own checks see (see {@link S3RequestAuthorizationParser#parseIfRequired}). */
    private S3Service.RequestAuthorization requestAuthorization(HttpHeaders httpHeaders, UriInfo uriInfo) {
        return fromHere(S3RequestAuthorizationParser.parseIfRequired(
                s3Service.isAuthEnforced(), s3Service.checksAccess(), httpHeaders, uriInfo));
    }

    /**
     * {@code authorization} for the request this controller is answering, over the connection it arrived on and
     * carrying the condition keys {@link S3RequestKeysFilter} read from it.
     */
    private S3Service.RequestAuthorization fromHere(S3Service.RequestAuthorization authorization) {
        return authorization.over(RequestConnection.ofCurrent(currentVertxRequest),
                S3RequestKeysFilter.of(ResteasyRequests.current()));
    }

    /**
     * The credential IAM evaluates a check S3Controller makes itself against: the Authorization header,
     * or a presigned request's query credential. A blank header counts as absent, as it does in
     * IamEnforcementFilter.filter(), so a presigned request cannot shed its query credential, and with
     * it the check, by adding one.
     */
    private static String iamCredential(HttpHeaders httpHeaders, UriInfo uriInfo) {
        String authorizationHeader = httpHeaders.getHeaderString("Authorization");
        if (authorizationHeader != null && authorizationHeader.isBlank()) {
            authorizationHeader = null;
        }
        return IamEnforcementFilter.requestAuthorization(authorizationHeader, ResteasyRequests.queryParameters(uriInfo));
    }

    /**
     * Splits a raw {@code x-amz-copy-source} header into decoded source bucket, object key and optional
     * {@code versionId}. Shared by {@code CopyObject} and {@code UploadPartCopy}.
     *
     * <p>The bucket/key separator may arrive as a literal {@code '/'} or percent-encoded as {@code %2F}:
     * the AWS SDK for .NET encodes the whole copy source, so a v4 client sends
     * {@code bucket%2Ffolder%2Fkey.txt} with no literal slash at all. Both forms name the same object, so
     * whichever separator appears first delimits the bucket. Bucket names admit neither {@code '/'} nor
     * {@code '%'}, so the first occurrence of either is unambiguously the separator and never part of the
     * bucket name.
     *
     * <p>The split still happens before decoding, so an encoded {@code %2F} inside the key stays key
     * content instead of being promoted to a path separator. {@code parseCopySourceObject} documents how
     * the remainder is split into key and {@code versionId}.
     *
     * @param copySource raw header value, with or without a leading separator
     * @return decoded bucket, key and {@code versionId} ({@code null} version when absent)
     * @throws AwsException {@code InvalidArgument} when no separator follows a non-empty bucket, or when a
     *                      component is not valid percent-encoding
     */
    static CopySourceRef parseCopySource(String copySource) {
        String source = stripLeadingSeparator(copySource);
        CopySourceRef apRef = parseAccessPointArnCopySource(source, copySource);
        if (apRef != null) {
            return apRef;
        }
        int separator = indexOfBucketSeparator(source);
        if (separator <= 0) {
            throw new AwsException("InvalidArgument", "Invalid copy source: " + copySource, 400);
        }
        int keyStart = separator + (source.charAt(separator) == '/' ? 1 : 3);
        String bucket = decodeCopySourceComponent(source.substring(0, separator), copySource);
        ParsedCopySource object = parseCopySourceObject(source.substring(keyStart), copySource);
        return new CopySourceRef(bucket, object.objectKey(), object.versionId());
    }

    private static CopySourceRef parseAccessPointArnCopySource(String source, String originalCopySource) {
        String lower = source.toLowerCase(Locale.ROOT);
        if (!AwsArnUtils.looksLikeArn(lower) && !lower.startsWith("arn%3a")) {
            return null;
        }
        int afterMarker = findAccessPointArnNameStart(lower);
        if (afterMarker < 0) {
            return null;
        }
        int nameEnd = indexOfBucketSeparatorFrom(source, afterMarker);
        if (nameEnd <= afterMarker) {
            throw new AwsException("InvalidArgument", "Invalid copy source: " + originalCopySource, 400);
        }
        String apArn = decodeCopySourceComponent(source.substring(0, nameEnd), originalCopySource);
        if (!AwsArnUtils.isArnFor(apArn, "s3", "accesspoint")) {
            return null;
        }
        int afterName = nameEnd + (source.charAt(nameEnd) == '/' ? 1 : 3);
        String remainder = source.substring(afterName);
        if (remainder.startsWith("object/")) {
            remainder = remainder.substring("object/".length());
        } else if (remainder.length() >= 9 && remainder.regionMatches(true, 0, "object%2f", 0, 9)) {
            remainder = remainder.substring(9);
        }
        ParsedCopySource object = parseCopySourceObject(remainder, originalCopySource);
        return new CopySourceRef(apArn, object.objectKey(), object.versionId());
    }

    private static int findAccessPointArnNameStart(String lower) {
        int pos = 0;
        for (int colons = 0; colons < 5; colons++) {
            int literal = lower.indexOf(':', pos);
            int encoded = lower.indexOf("%3a", pos);
            if (literal >= 0 && (encoded < 0 || literal < encoded)) {
                pos = literal + 1;
            } else if (encoded >= 0) {
                pos = encoded + 3;
            } else {
                return -1;
            }
        }
        if (lower.startsWith("accesspoint/", pos)) {
            return pos + "accesspoint/".length();
        }
        if (lower.startsWith("accesspoint%2f", pos)) {
            return pos + "accesspoint%2f".length();
        }
        return -1;
    }

    private static int indexOfBucketSeparatorFrom(String source, int fromIndex) {
        int literal = source.indexOf('/', fromIndex);
        int encoded = -1;
        for (int i = fromIndex; i + 2 < source.length(); i++) {
            if (source.charAt(i) == '%' && source.charAt(i + 1) == '2'
                    && (source.charAt(i + 2) == 'F' || source.charAt(i + 2) == 'f')) {
                encoded = i;
                break;
            }
        }
        if (literal < 0) {
            return encoded;
        }
        if (encoded < 0) {
            return literal;
        }
        return Math.min(literal, encoded);
    }

    private record ResolvedCopySource(CopySourceRef ref, S3AccessPoint sourceAccessPoint) {
    }

    private ResolvedCopySource resolveCopySource(String copySource) {
        CopySourceRef parsed = parseCopySource(copySource);
        String bucket = parsed.bucket();
        if (!AwsArnUtils.isArnFor(bucket, "s3", "accesspoint") && !bucket.endsWith("-s3alias")) {
            return new ResolvedCopySource(parsed, null);
        }
        S3AccessPointService apService = s3Service.resolveAccessPointService();
        Optional<S3AccessPoint> found = apService == null
                ? Optional.empty()
                : (AwsArnUtils.isArnFor(bucket, "s3", "accesspoint")
                        ? apService.findByArn(bucket)
                        : apService.findByAlias(bucket));
        S3AccessPoint ap = found.orElseThrow(S3AccessPointService::noSuchAccessPoint);
        return new ResolvedCopySource(
                new CopySourceRef(ap.getBucket(), parsed.objectKey(), parsed.versionId()), ap);
    }

    /**
     * Refuses a copy that reads its source or writes its destination through an access point between buckets of two
     * Regions, as the API reference says of CopyObject's and UploadPartCopy's {@code x-amz-copy-source}: "Amazon S3
     * supports copy operations using Access points only when the source and destination buckets are in the same AWS
     * Region". It documents no error for one that is not, which Floci answers with {@code 400 InvalidRequest}, the
     * code of a request an access point does not serve, and that sentence. A copy between buckets alone crosses
     * Regions as before, and a bucket that is missing is left for the copy to report.
     */
    private void requireSameRegionThroughAccessPoint(S3AccessPoint sourceAp, String sourceBucket, String destBucket) {
        if (sourceAp == null && (requestContext == null || requestContext.getS3AccessPointArn() == null)) {
            return;
        }
        Optional<String> sourceRegion = withAccessPointRoute(sourceAp, () -> s3Service.findBucketRegion(sourceBucket));
        Optional<String> destRegion = s3Service.findBucketRegion(destBucket);
        if (sourceRegion.isPresent() && destRegion.isPresent() && !sourceRegion.get().equals(destRegion.get())) {
            throw new AwsException("InvalidRequest", "Amazon S3 supports copy operations using Access points only "
                    + "when the source and destination buckets are in the same AWS Region.", 400);
        }
    }

    private void withAccessPointRoute(S3AccessPoint accessPoint, Runnable action) {
        withAccessPointRoute(accessPoint, () -> {
            action.run();
            return null;
        });
    }

    private <T> T withAccessPointRoute(S3AccessPoint accessPoint, Supplier<T> action) {
        if (requestContext == null) {
            return action.get();
        }
        String previousArn = requestContext.getS3AccessPointArn();
        String previousBucket = requestContext.getS3AccessPointBucket();
        String previousAccount = requestContext.getS3AccessPointBucketAccountId();
        requestContext.setS3AccessPointRoute(
                accessPoint != null ? accessPoint.arn() : null,
                accessPoint != null ? accessPoint.getBucket() : null,
                accessPoint != null ? accessPoint.getBucketAccountId() : null);
        try {
            return action.get();
        } finally {
            requestContext.setS3AccessPointRoute(previousArn, previousBucket, previousAccount);
        }
    }

    /** Drops the optional leading separator, in either its literal or percent-encoded form. */
    private static String stripLeadingSeparator(String copySource) {
        if (copySource.startsWith("/")) {
            return copySource.substring(1);
        }
        if (indexOfEncodedSlash(copySource) == 0) {
            return copySource.substring(3);
        }
        return copySource;
    }

    /** Index of the bucket/key separator: the first literal {@code '/'} or {@code %2F}, or -1 if neither. */
    private static int indexOfBucketSeparator(String source) {
        int literal = source.indexOf('/');
        int encoded = indexOfEncodedSlash(source);
        if (literal < 0) {
            return encoded;
        }
        if (encoded < 0) {
            return literal;
        }
        return Math.min(literal, encoded);
    }

    /** Index of the first {@code %2F} or {@code %2f} sequence, or -1 when there is none. */
    private static int indexOfEncodedSlash(String source) {
        for (int i = source.indexOf('%'); i >= 0 && i + 2 < source.length(); i = source.indexOf('%', i + 1)) {
            if (source.charAt(i + 1) == '2' && (source.charAt(i + 2) == 'F' || source.charAt(i + 2) == 'f')) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Splits the raw {@code CopyObject}/{@code UploadPartCopy} copy-source remainder into decoded S3 object
     * key and optional source {@code versionId}.
     * <ul>
     *   <li><b>Input:</b> raw {@code x-amz-copy-source} with bucket already removed (substring after
     *   the {@code '/'} that follows the bucket). Both {@code handleCopyObject} and
     *   {@code handleUploadPartCopy} compute this as {@code pathAfterBucket}.</li>
     *   <li><b>Key:</b> the decoded full path unless a trailing query string contains {@code versionId=}.
     *   Literal {@code '?'} characters in the key (encoded as {@code %3F} or raw) are preserved because the
     *   split happens before decoding.</li>
     *   <li><b>{@code versionId}:</b> first decoded {@code versionId} query pair, when present. Other query
     *   pairs are ignored and do not cause the key to be truncated.</li>
     * </ul>
     *
     * @param pathAfterBucket    raw object key alone, or key with query (for example {@code dir/k.txt?versionId=uuid})
     * @param originalCopySource original header value, used for error messages on malformed encoding
     * @return key without trailing query plus {@code versionId} value, or {@code null} version when absent
     */
    private static ParsedCopySource parseCopySourceObject(String pathAfterBucket, String originalCopySource) {
        int queryStart = pathAfterBucket.indexOf('?');
        if (queryStart < 0) {
            return new ParsedCopySource(decodeCopySourceComponent(pathAfterBucket, originalCopySource), null);
        }

        String query = pathAfterBucket.substring(queryStart + 1);
        String versionId = extractVersionId(query, originalCopySource);
        if (versionId == null) {
            return new ParsedCopySource(decodeCopySourceComponent(pathAfterBucket, originalCopySource), null);
        }

        String objectKey = decodeCopySourceComponent(pathAfterBucket.substring(0, queryStart), originalCopySource);
        return new ParsedCopySource(objectKey, versionId);
    }

    private static String extractVersionId(String query, String originalCopySource) {
        if (!query.contains("versionId=")) {
            return null;
        }

        String versionId = null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = decodeCopySourceComponent(pair.substring(0, eq), originalCopySource);
            String value = decodeCopySourceComponent(pair.substring(eq + 1), originalCopySource);
            if ("versionId".equals(name)) {
                versionId = value;
                break;
            }
        }
        return versionId;
    }

    private static String decodeCopySourceComponent(String value, String originalCopySource) {
        try {
            return URLDecoder.decode(value.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidArgument", "Invalid copy source: " + originalCopySource, 400);
        }
    }

    private record ParsedCopySource(String objectKey, String versionId) {
    }

    record CopySourceRef(String bucket, String objectKey, String versionId) {
    }

    /**
     * Form-encodes a response field (a space is {@code +}, {@code /} stays literal) when the request asked for {@code encoding-type=url}.
     *
     * <p>Applied only to the fields AWS encodes ({@code Key}, {@code Prefix}, {@code Delimiter},
     * {@code StartAfter}, {@code Marker}/{@code NextMarker} and {@code KeyMarker}/{@code NextKeyMarker}).
     * Opaque tokens such as {@code ContinuationToken} and version ids are returned verbatim so clients can
     * feed them straight back as query parameters.
     */
    private String maybeEncode(String val, String encodingType) {
        if (val == null) {
            return null;
        }
        if ("url".equalsIgnoreCase(encodingType)) {
            return S3Service.formEncodedKey(val);
        }
        return val;
    }

    private String resolveActualBucket(HttpHeaders httpHeaders, UriInfo uriInfo) {
        String host = S3VirtualHostFilter.resolveHost(
                httpHeaders.getHeaderString("Host"),
                httpHeaders.getHeaderString("X-Forwarded-Host"),
                uriInfo.getRequestUri());
        if (host == null || virtualHostFilter.isEndpointRoot(host)) {
            return null;
        }
        String bucket = S3VirtualHostFilter.extractBucketFromExisting(host, s3Service);
        if (bucket != null) {
            return bucket;
        }
        return S3VirtualHostFilter.extractBucket(host, "localhost", Set.of("localhost"));
    }

    private static boolean isMisplacedObjectPut(HttpHeaders httpHeaders, byte[] body, String bucket) {
        if (bucket != null && bucket.length() > 63) {
            return true;
        }
        String contentSha256 = httpHeaders.getHeaderString("x-amz-content-sha256");
        if (contentSha256 != null && contentSha256.startsWith("STREAMING-")) {
            return true;
        }
        if (namesAwsChunked(httpHeaders.getHeaderString("Content-Encoding"))) {
            return true;
        }
        if (httpHeaders.getHeaderString("x-amz-decoded-content-length") != null
                || httpHeaders.getHeaderString("x-amz-trailer") != null
                || httpHeaders.getHeaderString("Content-Disposition") != null
                || httpHeaders.getHeaderString("x-amz-storage-class") != null
                || httpHeaders.getHeaderString("x-amz-copy-source") != null) {
            return true;
        }
        MultivaluedMap<String, String> requestHeaders = httpHeaders.getRequestHeaders();
        if (requestHeaders != null) {
            for (String headerName : requestHeaders.keySet()) {
                if (headerName.toLowerCase(Locale.ROOT).startsWith("x-amz-meta-")) {
                    return true;
                }
            }
        }
        String contentType = httpHeaders.getHeaderString("Content-Type");
        if (contentType != null && !contentType.isBlank()) {
            String lowerType = contentType.toLowerCase(Locale.ROOT);
            if (!lowerType.contains("xml") && !lowerType.contains("form-urlencoded")
                    && (body != null && body.length > 0 || httpHeaders.getHeaderString("Content-Length") != null)) {
                return true;
            }
        }
        return body != null && body.length > 0 && !isXmlCreateBucketConfiguration(body);
    }

    private static boolean isXmlCreateBucketConfiguration(byte[] body) {
        if (body == null || body.length == 0) {
            return true;
        }
        String text = new String(body, StandardCharsets.UTF_8).trim();
        return text.startsWith("<") && text.contains("CreateBucketConfiguration");
    }

    /**
     * Validates a non-empty CreateBucket body before any bucket state is created. A malformed
     * document, a root other than {@code CreateBucketConfiguration}, or an unknown root child is a
     * {@code MalformedXML} error.
     */
    private static XmlParser.XmlElement parseCreateBucketConfiguration(byte[] body) {
        String xml = new String(body, StandardCharsets.UTF_8);
        if (!"CreateBucketConfiguration".equals(XmlParser.rootElementName(xml))) {
            throw malformedXml();
        }
        XmlParser.XmlElement configuration = XmlParser.extractElementTree(xml, "CreateBucketConfiguration");
        if (configuration == null) {
            throw malformedXml();
        }
        for (XmlParser.XmlElement child : configuration.children()) {
            String name = child.name();
            if (!"LocationConstraint".equals(name) && !"Location".equals(name)
                    && !"Bucket".equals(name) && !"Tags".equals(name)) {
                throw malformedXml();
            }
        }
        return configuration;
    }

    /**
     * The text of a request's XML body, refused as {@code MalformedXML} when it is not well-formed as a whole: read
     * element by element, a cut-off body gives the elements before the cut. An empty body is the caller's to judge.
     */
    private static String xmlBody(byte[] body) {
        String xml = new String(body, StandardCharsets.UTF_8);
        if (XmlBodies.isMalformed(xml)) {
            throw malformedXml();
        }
        return xml;
    }

    static AwsException malformedXml() {
        return new AwsException("MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema", 400);
    }

    private static boolean isLegacyEuLocationConstraint(String value) {
        return LEGACY_EU_LOCATION_CONSTRAINT.equalsIgnoreCase(value);
    }

    private static String reportedLocationConstraint(String locationConstraint) {
        return isLegacyEuLocationConstraint(locationConstraint) ? LEGACY_EU_LOCATION_CONSTRAINT : null;
    }

    private static boolean isValidLocationConstraint(String value) {
        return isLegacyEuLocationConstraint(value) || AwsRegions.isRegionId(value);
    }
}

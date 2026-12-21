package io.floci.aws.services.s3;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.XmlParser;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * The CloudTrail event an S3 request is recorded as, from the operations the S3 User Guide lists
 * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/cloudtrail-logging-s3-info.html): object-level
 * operations, {@code ListObjectVersions}, {@code DeleteObjects} and {@code HeadBucket} are data events,
 * and bucket-level operations and {@code ListBuckets} management events, under the event names that
 * page gives them, which are not always the API's ({@code PutBucketLifecycleConfiguration} is
 * {@code PutBucketLifecycle}, {@code PutObjectRetention} is {@code PutObjectLockRetention}). The other
 * Object Lock calls are named the same way ({@code GetObjectLockRetention},
 * {@code GetObjectLockLegalHold}, {@code PutObjectLockLegalHold}), as AWS's sample events and its
 * EventBridge schema for S3's CloudTrail events name them. {@code ListMultipartUploads}, which that page
 * does not list, is a management event, as S3 "logs all control plane operations as management events"
 * and as records captured from S3 in 2026 carry it. Another request that page does not list has no event.
 */
public final class S3CloudTrailEvents {

    private static final Logger LOG = Logger.getLogger(S3CloudTrailEvents.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Whether CloudTrail records an event as a data event or a management event. */
    public enum Category { DATA, MANAGEMENT }

    /**
     * One event: its name, its category, and the sub-resource the request named, which CloudTrail
     * carries in {@code requestParameters} as an empty value (null for a request that named none).
     */
    public record Event(String name, Category category, String subresource) {

        /** A read: CloudTrail "considers an action read-only if it does not have any mutating effect". */
        public boolean readOnly() {
            return name.startsWith("Get") || name.startsWith("List") || name.startsWith("Head")
                    || "SelectObjectContent".equals(name);
        }
    }

    /** The data events {@code S3Controller} records itself, on each operation's own success and error paths. */
    static final Set<String> RECORDED_BY_CONTROLLER = Set.of("PutObject", "GetObject", "HeadObject", "DeleteObject",
            "ListObjects", "GetObjectAcl", "PutObjectAnnotation", "GetObjectAnnotation", "ListObjectAnnotations",
            "DeleteObjectAnnotation");

    /** A bucket sub-resource's events for GET, PUT and DELETE, null where the guide lists none. */
    private record BucketEvents(String get, String put, String delete) {
    }

    private static final Map<String, BucketEvents> BUCKET_SUBRESOURCES = Map.ofEntries(
            Map.entry("accelerate", new BucketEvents("GetAccelerateConfiguration", "PutAccelerateConfiguration", null)),
            Map.entry("acl", new BucketEvents("GetBucketAcl", "PutBucketAcl", null)),
            Map.entry("analytics", new BucketEvents("GetBucketAnalyticsConfiguration",
                    "PutBucketAnalyticsConfiguration", "DeleteBucketAnalyticsConfiguration")),
            Map.entry("cors", new BucketEvents("GetBucketCors", "PutBucketCors", "DeleteBucketCors")),
            Map.entry("encryption", new BucketEvents("GetBucketEncryption", "PutBucketEncryption",
                    "DeleteBucketEncryption")),
            Map.entry("intelligent-tiering", new BucketEvents("GetBucketIntelligentTieringConfiguration",
                    "PutBucketIntelligentTieringConfiguration", "DeleteBucketIntelligentTieringConfiguration")),
            Map.entry("inventory", new BucketEvents("GetBucketInventoryConfiguration",
                    "PutBucketInventoryConfiguration", "DeleteBucketInventoryConfiguration")),
            Map.entry("lifecycle", new BucketEvents("GetBucketLifecycle", "PutBucketLifecycle",
                    "DeleteBucketLifecycle")),
            Map.entry("location", new BucketEvents("GetBucketLocation", null, null)),
            Map.entry("logging", new BucketEvents("GetBucketLogging", "PutBucketLogging", null)),
            Map.entry("metrics", new BucketEvents("GetBucketMetricsConfiguration", "PutBucketMetricsConfiguration",
                    "DeleteBucketMetricsConfiguration")),
            Map.entry("notification", new BucketEvents("GetBucketNotification", "PutBucketNotification", null)),
            Map.entry("object-lock", new BucketEvents("GetBucketObjectLockConfiguration",
                    "PutBucketObjectLockConfiguration", null)),
            Map.entry("ownershipControls", new BucketEvents("GetBucketOwnershipControls",
                    "PutBucketOwnershipControls", "DeleteBucketOwnershipControls")),
            Map.entry("policy", new BucketEvents("GetBucketPolicy", "PutBucketPolicy", "DeleteBucketPolicy")),
            Map.entry("policyStatus", new BucketEvents("GetBucketPolicyStatus", null, null)),
            Map.entry("publicAccessBlock", new BucketEvents("GetBucketPublicAccessBlock",
                    "PutBucketPublicAccessBlock", "DeleteBucketPublicAccessBlock")),
            Map.entry("replication", new BucketEvents("GetBucketReplication", "PutBucketReplication",
                    "DeleteBucketReplication")),
            Map.entry("requestPayment", new BucketEvents("GetBucketRequestPayment", "PutBucketRequestPayment", null)),
            Map.entry("tagging", new BucketEvents("GetBucketTagging", "PutBucketTagging", "DeleteBucketTagging")),
            Map.entry("versioning", new BucketEvents("GetBucketVersioning", "PutBucketVersioning", null)),
            Map.entry("website", new BucketEvents("GetBucketWebsite", "PutBucketWebsite", "DeleteBucketWebsite")));

    /** Configurations listed without an {@code id} and read with one: only the read is a listed event. */
    private static final Set<String> NAMED_CONFIGURATIONS = Set.of("analytics", "intelligent-tiering", "inventory",
            "metrics");

    /** The members S3's configurations type as numbers. */
    private static final Set<String> NUMBER_MEMBERS = Set.of("Days", "Years", "Priority", "NoncurrentDays",
            "NewerNoncurrentVersions", "DaysAfterInitiation", "ObjectSizeGreaterThan", "ObjectSizeLessThan",
            "MaxAgeSeconds", "Minutes");
    /** Members whose text is a caller's own, kept as sent. */
    private static final Set<String> TEXT_MEMBERS = Set.of("Key", "Value", "Prefix", "ID", "Suffix");
    private static final Pattern INTEGER = Pattern.compile("-?\\d+");
    /** Far deeper than any S3 configuration nests; a deeper body is left out rather than read recursively. */
    private static final int MAX_BODY_DEPTH = 64;
    private static final String PRESIGNED_PREFIX = "X-Amz-";
    private static final String VERSION_ID = "x-amz-version-id";

    /**
     * The response headers S3 records in a data event's {@code responseElements}: the version a write
     * left or removed, the source version a copy read, and the encryption it applied. Records captured
     * from S3 in 2026 carry these and no other header (no {@code ETag}, checksum or storage class).
     */
    private static final List<String> RECORDED_RESPONSE_HEADERS = List.of(VERSION_ID, "x-amz-delete-marker",
            "x-amz-copy-source-version-id", "x-amz-server-side-encryption",
            "x-amz-server-side-encryption-aws-kms-key-id", "x-amz-server-side-encryption-customer-algorithm");
    /** The writes whose records carry those headers, as S3 answered them. */
    private static final Set<String> RESPONSE_HEADER_EVENTS = Set.of("PutObject", "CopyObject", "DeleteObject",
            "PutObjectTagging", "DeleteObjectTagging", "CreateMultipartUpload", "UploadPart", "UploadPartCopy",
            "CompleteMultipartUpload");
    /** The Object Lock writes whose records carry, as {@code x-amz-version-id}, the version the request named. */
    private static final Set<String> NAMED_VERSION_EVENTS = Set.of("PutObjectLockRetention",
            "PutObjectLockLegalHold");

    private static final String SSE_CUSTOMER_ALGORITHM = "x-amz-server-side-encryption-customer-algorithm";
    private static final String CANNED_ACL = "x-amz-acl";
    private static final String COPY_SOURCE = "x-amz-copy-source";
    private static final List<String> REQUEST_PAYER = List.of("x-amz-request-payer");

    /**
     * The request headers S3 records in {@code requestParameters}, under these names and as sent, by
     * event, as records captured from S3 in 2026 carry them. A header those records leave out although
     * it was sent, such as {@code x-amz-expected-bucket-owner}, a checksum or checksum algorithm,
     * {@code x-amz-tagging}, {@code x-amz-meta-*}, a metadata or tagging directive, {@code Range}, an
     * Object Lock header or an SSE-C key, is not recorded, nor is one they show for no event.
     */
    private static final Map<String, List<String>> RECORDED_REQUEST_HEADERS = Map.ofEntries(
            Map.entry("PutObject", List.of(CANNED_ACL, "If-Match", "x-amz-server-side-encryption",
                    "x-amz-server-side-encryption-aws-kms-key-id", "x-amz-server-side-encryption-context",
                    SSE_CUSTOMER_ALGORITHM, "x-amz-storage-class")),
            Map.entry("CopyObject", List.of(COPY_SOURCE, "x-amz-copy-source-if-match", "If-None-Match")),
            Map.entry("UploadPartCopy", List.of(COPY_SOURCE)),
            Map.entry("GetObject", List.of(SSE_CUSTOMER_ALGORITHM)),
            Map.entry("PutObjectAcl", List.of(CANNED_ACL)),
            Map.entry("CreateBucket", List.of(CANNED_ACL, "x-amz-object-ownership")),
            Map.entry("PutBucketAcl", List.of(CANNED_ACL)),
            Map.entry("GetBucketAcl", REQUEST_PAYER),
            Map.entry("GetBucketCors", REQUEST_PAYER),
            Map.entry("GetBucketLocation", REQUEST_PAYER),
            Map.entry("GetBucketLogging", REQUEST_PAYER),
            Map.entry("GetBucketRequestPayment", REQUEST_PAYER),
            Map.entry("GetBucketVersioning", REQUEST_PAYER),
            Map.entry("GetBucketWebsite", REQUEST_PAYER),
            Map.entry("ListMultipartUploads", REQUEST_PAYER),
            Map.entry("PutBucketRequestPayment", REQUEST_PAYER),
            Map.entry("PutBucketTagging", REQUEST_PAYER));
    /** The grant headers S3 records, as sent, under {@code requestParameters.accessControlList}, by event. */
    private static final Map<String, List<String>> RECORDED_GRANT_HEADERS = Map.of(
            "CreateBucket", List.of("x-amz-grant-full-control", "x-amz-grant-read", "x-amz-grant-write"),
            "PutObject", List.of("x-amz-grant-full-control"));

    private S3CloudTrailEvents() {
    }

    /**
     * The event a request is recorded as, or null for one the guide lists no event for.
     *
     * @param bucket          the bucket the request names, null for a request on the service
     * @param key             the object key the request names, null for a request on a bucket
     * @param queryParameters the names of the request's query parameters
     * @param copySource      the request's {@code x-amz-copy-source} header, null when it sent none
     */
    public static Event of(String method, String bucket, String key, Set<String> queryParameters,
                           String copySource) {
        if (method == null) {
            return null;
        }
        if (bucket == null || bucket.isEmpty()) {
            return "GET".equalsIgnoreCase(method) ? new Event("ListBuckets", Category.MANAGEMENT, null) : null;
        }
        String verb = method.toUpperCase(Locale.ROOT);
        return key == null || key.isEmpty()
                ? bucketEvent(verb, queryParameters)
                : objectEvent(verb, queryParameters, copySource != null && !copySource.isEmpty());
    }

    private static Event bucketEvent(String method, Set<String> query) {
        switch (method) {
            case "HEAD" -> {
                return new Event("HeadBucket", Category.DATA, null);
            }
            case "POST" -> {
                return query.contains("delete") ? new Event("DeleteObjects", Category.DATA, "delete") : null;
            }
            case "GET" -> {
                if (query.contains("versions")) {
                    return new Event("ListObjectVersions", Category.DATA, "versions");
                }
                if (query.contains("uploads")) {
                    return new Event("ListMultipartUploads", Category.MANAGEMENT, "uploads");
                }
            }
            default -> {
                // PUT and DELETE are read off the sub-resource below, as GET is.
            }
        }
        for (Map.Entry<String, BucketEvents> subresource : BUCKET_SUBRESOURCES.entrySet()) {
            if (!query.contains(subresource.getKey())) {
                continue;
            }
            if ("GET".equals(method) && NAMED_CONFIGURATIONS.contains(subresource.getKey()) && !query.contains("id")) {
                return null;
            }
            String name = switch (method) {
                case "GET" -> subresource.getValue().get();
                case "PUT" -> subresource.getValue().put();
                case "DELETE" -> subresource.getValue().delete();
                default -> null;
            };
            return name == null ? null : new Event(name, Category.MANAGEMENT, subresource.getKey());
        }
        if (S3BucketSubresources.vendored().names().stream().anyMatch(query::contains)) {
            // Another of S3's sub-resources, such as ?abac, is not the bucket's own operation.
            return null;
        }
        return switch (method) {
            case "GET" -> new Event("ListObjects", Category.DATA, null);
            case "PUT" -> new Event("CreateBucket", Category.MANAGEMENT, null);
            case "DELETE" -> new Event("DeleteBucket", Category.MANAGEMENT, null);
            default -> null;
        };
    }

    private static Event objectEvent(String method, Set<String> query, boolean copySource) {
        return switch (method) {
            case "GET" -> objectRead(query);
            case "HEAD" -> data("HeadObject", null);
            case "PUT" -> objectWrite(query, copySource);
            case "DELETE" -> {
                if (query.contains("tagging")) {
                    yield data("DeleteObjectTagging", "tagging");
                }
                if (query.contains("annotation")) {
                    yield data("DeleteObjectAnnotation", "annotation");
                }
                yield query.contains("uploadId") ? data("AbortMultipartUpload", null) : data("DeleteObject", null);
            }
            case "POST" -> {
                if (query.contains("uploads")) {
                    yield data("CreateMultipartUpload", "uploads");
                }
                if (query.contains("uploadId")) {
                    yield data("CompleteMultipartUpload", null);
                }
                if (query.contains("restore")) {
                    yield data("RestoreObject", "restore");
                }
                yield query.contains("select") ? data("SelectObjectContent", "select") : null;
            }
            default -> null;
        };
    }

    private static Event objectRead(Set<String> query) {
        for (Map.Entry<String, String> read : List.of(Map.entry("acl", "GetObjectAcl"),
                Map.entry("tagging", "GetObjectTagging"), Map.entry("legal-hold", "GetObjectLockLegalHold"),
                Map.entry("retention", "GetObjectLockRetention"), Map.entry("attributes", "GetObjectAttributes"),
                Map.entry("torrent", "GetObjectTorrent"))) {
            if (query.contains(read.getKey())) {
                return data(read.getValue(), read.getKey());
            }
        }
        if (query.contains("annotation")) {
            // One sub-resource for both reads, as S3Controller serves them: naming an annotation reads it.
            return data(query.contains("annotationName") ? "GetObjectAnnotation" : "ListObjectAnnotations",
                    "annotation");
        }
        return query.contains("uploadId") ? data("ListParts", null) : data("GetObject", null);
    }

    private static Event objectWrite(Set<String> query, boolean copySource) {
        for (Map.Entry<String, String> write : List.of(Map.entry("tagging", "PutObjectTagging"),
                Map.entry("retention", "PutObjectLockRetention"), Map.entry("legal-hold", "PutObjectLockLegalHold"),
                Map.entry("acl", "PutObjectAcl"), Map.entry("annotation", "PutObjectAnnotation"))) {
            if (query.contains(write.getKey())) {
                return data(write.getValue(), write.getKey());
            }
        }
        if (query.contains("uploadId") && query.contains("partNumber")) {
            return data(copySource ? "UploadPartCopy" : "UploadPart", null);
        }
        return data(copySource ? "CopyObject" : "PutObject", null);
    }

    private static Event data(String name, String subresource) {
        return new Event(name, Category.DATA, subresource);
    }

    /**
     * A request's query parameters as its record carries them in {@code requestParameters}, a
     * sub-resource with an empty value, without the signature a presigned URL carries in them.
     */
    public static Map<String, String> recordedQueryParameters(Map<String, ? extends List<String>> parameters) {
        Map<String, String> query = new TreeMap<>();
        parameters.forEach((name, values) -> {
            if (!name.regionMatches(true, 0, PRESIGNED_PREFIX, 0, PRESIGNED_PREFIX.length())) {
                query.put(name, values.isEmpty() || values.getFirst() == null ? "" : values.getFirst());
            }
        });
        return query;
    }

    /**
     * The request headers an event's record carries in {@code requestParameters}, as the request sent
     * them, whether the call succeeded or failed: {@code {"x-amz-copy-source": "src/key"}} for a copy,
     * the encryption, canned ACL, storage class and condition a write asked for, and the grants under
     * {@code accessControlList}. Empty for an event that records none, or a request that sent none.
     *
     * @param requestHeaders a request header's value by name, null for one the request lacks
     */
    public static ObjectNode recordedRequestHeaders(String eventName, Function<String, String> requestHeaders) {
        ObjectNode recorded = MAPPER.createObjectNode();
        putSent(recorded, RECORDED_REQUEST_HEADERS.getOrDefault(eventName, List.of()), requestHeaders);
        ObjectNode grants = MAPPER.createObjectNode();
        putSent(grants, RECORDED_GRANT_HEADERS.getOrDefault(eventName, List.of()), requestHeaders);
        if (!grants.isEmpty()) {
            recorded.set("accessControlList", grants);
        }
        return recorded;
    }

    private static void putSent(ObjectNode node, List<String> names, Function<String, String> requestHeaders) {
        for (String name : names) {
            String value = requestHeaders.apply(name);
            if (value != null) {
                node.put(name, value);
            }
        }
    }

    /**
     * The {@code responseElements} of a data event S3 completed: for a write that leaves, removes or
     * copies a version, the response headers above it answered with
     * ({@code {"x-amz-delete-marker": "true", "x-amz-version-id": "..."}} for a delete that left a
     * marker); for a retention or legal hold set on a version the request named, that version. Null
     * for any other event, as for a read, whose {@code responseElements} CloudTrail leaves out, and for
     * a write that answered none of them, as a delete in an unversioned bucket.
     *
     * @param responseHeaders a response header's value by name, null for one the response lacks
     * @param query           the request's query parameters, as {@link #recordedQueryParameters} records them
     */
    public static ObjectNode responseElements(String eventName, Function<String, String> responseHeaders,
                                              Map<String, String> query) {
        ObjectNode elements = MAPPER.createObjectNode();
        if (RESPONSE_HEADER_EVENTS.contains(eventName)) {
            for (String header : RECORDED_RESPONSE_HEADERS) {
                String value = responseHeaders.apply(header);
                if (value != null) {
                    elements.put(header, value);
                }
            }
        } else if (NAMED_VERSION_EVENTS.contains(eventName)) {
            String version = query.get("versionId");
            if (version != null && !version.isEmpty()) {
                elements.put(VERSION_ID, version);
            }
        }
        return elements.isEmpty() ? null : elements;
    }

    /**
     * A bucket policy as CloudTrail writes it in {@code requestParameters}: the document under
     * {@code bucketPolicy}, as JSON. Null for a body that is not a JSON object.
     */
    static ObjectNode policyBody(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            JsonNode policy = MAPPER.readTree(body);
            if (!(policy instanceof ObjectNode)) {
                return null;
            }
            ObjectNode parameters = MAPPER.createObjectNode();
            parameters.set("bucketPolicy", policy);
            return parameters;
        } catch (JacksonException e) {
            LOG.debugv("CloudTrail: bucket policy is not JSON, left out of requestParameters: {0}", e.getMessage());
            return null;
        }
    }

    /**
     * An XML request body as CloudTrail writes one in {@code requestParameters}: the document element
     * under its own name, each child element under its name, a repeated one as an array, and
     * attributes and namespace declarations as members ({@code "xmlns"}), as the guide's
     * {@code PutBucketAcl} record shows
     * (https://docs.aws.amazon.com/AmazonS3/latest/userguide/cloudtrail-logging-understanding-s3-entries.html).
     * Null for a body that is not one well-formed XML document.
     */
    static ObjectNode xmlBody(byte[] body) {
        if (body == null || body.length == 0) {
            return null;
        }
        try {
            XMLStreamReader reader = XmlParser.newStreamReader(new String(body, StandardCharsets.UTF_8));
            try {
                ObjectNode document = null;
                while (reader.hasNext()) {
                    if (reader.next() == XMLStreamConstants.START_ELEMENT) {
                        if (document != null) {
                            throw new XMLStreamException("a second document element");
                        }
                        document = MAPPER.createObjectNode();
                        String name = reader.getLocalName();
                        document.set(name, readElement(reader, 1));
                    }
                }
                return document;
            } finally {
                reader.close();
            }
        } catch (XMLStreamException e) {
            LOG.debugv("CloudTrail: request body is not XML, left out of requestParameters: {0}", e.getMessage());
            return null;
        }
    }

    private static JsonNode readElement(XMLStreamReader reader, int depth) throws XMLStreamException {
        if (depth > MAX_BODY_DEPTH) {
            throw new XMLStreamException("nested deeper than " + MAX_BODY_DEPTH + " elements");
        }
        String name = reader.getLocalName();
        ObjectNode element = MAPPER.createObjectNode();
        for (int i = 0; i < reader.getNamespaceCount(); i++) {
            String prefix = reader.getNamespacePrefix(i);
            element.put(prefix == null || prefix.isEmpty() ? "xmlns" : "xmlns:" + prefix, reader.getNamespaceURI(i));
        }
        for (int i = 0; i < reader.getAttributeCount(); i++) {
            String prefix = reader.getAttributePrefix(i);
            String attribute = reader.getAttributeLocalName(i);
            element.put(prefix == null || prefix.isEmpty() ? attribute : prefix + ":" + attribute,
                    reader.getAttributeValue(i));
        }
        StringBuilder text = new StringBuilder();
        boolean children = false;
        while (reader.hasNext()) {
            int event = reader.next();
            if (event == XMLStreamConstants.START_ELEMENT) {
                children = true;
                String childName = reader.getLocalName();
                JsonNode child = readElement(reader, depth + 1);
                JsonNode existing = element.get(childName);
                if (existing == null) {
                    element.set(childName, child);
                } else if (existing instanceof ArrayNode array) {
                    array.add(child);
                } else {
                    ArrayNode array = MAPPER.createArrayNode();
                    array.add(existing);
                    array.add(child);
                    element.set(childName, array);
                }
            } else if (event == XMLStreamConstants.CHARACTERS || event == XMLStreamConstants.CDATA) {
                text.append(reader.getText());
            } else if (event == XMLStreamConstants.END_ELEMENT) {
                break;
            }
        }
        if (!children && element.isEmpty()) {
            return leaf(name, text.toString());
        }
        return element;
    }

    /**
     * A value as S3 types it in a record: a boolean as one, a member S3 models as a number as one,
     * anything else as the text sent. A tag's or a filter's text stays text, whatever it reads as,
     * and keeps its spaces, as S3 stores it.
     */
    private static JsonNode leaf(String name, String text) {
        if (TEXT_MEMBERS.contains(name)) {
            return MAPPER.getNodeFactory().stringNode(text);
        }
        String trimmed = text.trim();
        if ("true".equals(trimmed) || "false".equals(trimmed)) {
            return MAPPER.getNodeFactory().booleanNode(Boolean.parseBoolean(trimmed));
        }
        if (NUMBER_MEMBERS.contains(name) && INTEGER.matcher(trimmed).matches()) {
            return MAPPER.getNodeFactory().numberNode(new BigInteger(trimmed));
        }
        return MAPPER.getNodeFactory().stringNode(trimmed);
    }
}

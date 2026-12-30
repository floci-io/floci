package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.XmlParser;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * The object deletes S3 refuses whole, so that nothing is removed: a DELETE naming a sub-resource S3 has no delete for,
 * one with a condition a general purpose bucket doesn't take, and a DeleteObjects document S3 doesn't take.
 */
final class S3DeleteRefusals {
    static final String BYPASS_HEADER = "x-amz-bypass-governance-retention";

    private static final int MAX_BATCH_ENTRIES = 1000;
    private static final String IF_MATCH = "If-Match";
    /** The object sub-resources S3 has no delete for, with the name its refusal gives each. */
    private static final List<Map.Entry<String, String>> SUBRESOURCES = List.of(
            Map.entry("acl", "ACL"),
            Map.entry("retention", "OBJECT_LOCK_RETENTION"),
            Map.entry("legal-hold", "OBJECT_LOCK_LEGALHOLD"),
            Map.entry("torrent", "TORRENT"));
    /** The conditions of a delete that only directory buckets have. */
    private static final List<String> DIRECTORY_BUCKET_HEADERS =
            List.of("x-amz-if-match-size", "x-amz-if-match-last-modified-time");
    private static final List<String> DIRECTORY_BUCKET_ELEMENTS = List.of("Size", "LastModifiedTime");

    private S3DeleteRefusals() {
    }

    /** Refuses a DELETE of an object's sub-resource that would otherwise remove the object itself. */
    static void requireNoSubresource(S3QueryParams params) {
        for (Map.Entry<String, String> subresource : SUBRESOURCES) {
            if (!params.has(subresource.getKey())) {
                continue;
            }
            String versionId = params.first("versionId");
            if ("acl".equals(subresource.getKey()) && versionId != null) {
                throw new AwsException("InvalidArgument", "This operation does not accept a version-id.", 400,
                        Map.of("ArgumentName", "versionId", "ArgumentValue", versionId));
            }
            throw new AwsException("MethodNotAllowed",
                    "The specified method is not allowed against this resource.", 405,
                    Map.of("Method", "DELETE", "ResourceType", subresource.getValue()));
        }
    }

    /** Refuses the conditions a delete can't have, rather than deleting without looking at them. */
    static void requireConditions(UnaryOperator<String> header) {
        for (String name : DIRECTORY_BUCKET_HEADERS) {
            if (header.apply(name) != null) {
                throw new AwsException("NotImplemented",
                        "A header you provided implies functionality that is not implemented", 501,
                        Map.of("Header", name));
            }
        }
        String ifMatch = header.apply(IF_MATCH);
        if (ifMatch != null && S3Service.normalizeEntityTag(ifMatch).isEmpty()) {
            throw new AwsException("InvalidArgument",
                    "The value provided for the If-Match query parameter cannot be empty for this API.", 400,
                    Map.of("ArgumentName", IF_MATCH));
        }
    }

    /**
     * The entries of a DeleteObjects document, which is refused as a whole where it is null for not being well-formed,
     * has no entry or too many, or has one S3 doesn't take.
     */
    static List<XmlParser.KeyVersion> requireBatch(XmlParser.XmlElement document) {
        long count = document == null ? 0 : document.count("Object");
        if (count == 0 || count > MAX_BATCH_ENTRIES || document.children().stream()
                .anyMatch(entry -> "Object".equals(entry.name()) && !isEntry(entry))) {
            throw S3Controller.malformedXml();
        }
        List<XmlParser.KeyVersion> entries = XmlParser.extractDeleteObjectEntries(document);
        if (entries.stream().anyMatch(entry -> entry.key().isEmpty())) {
            throw new AwsException("UserKeyMustBeSpecified", "User key must be specified.", 400);
        }
        return entries;
    }

    /** Whether the element has a key, nothing only directory buckets take, and text alone in what it has. */
    private static boolean isEntry(XmlParser.XmlElement entry) {
        return entry.child("Key") != null && entry.children().stream().allMatch(member ->
                member.children().isEmpty() && !DIRECTORY_BUCKET_ELEMENTS.contains(member.name()));
    }

    /** Refuses the entry of a DeleteObjects document that names a version and the ETag its object must have. */
    static void requireEntry(XmlParser.KeyVersion entry) {
        if (entry.versionId() != null && entry.eTag() != null) {
            throw new AwsException("NotImplemented",
                    "A form field you provided implies functionality that is not implemented", 501);
        }
    }

    /** The refusal of the header that bypasses a governance lock, given to a bucket without Object Lock. */
    static AwsException bypassWithoutObjectLock() {
        return new AwsException("InvalidArgument",
                BYPASS_HEADER + " is only applicable to Object Lock enabled buckets.", 400,
                Map.of("ArgumentName", BYPASS_HEADER));
    }
}

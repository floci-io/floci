package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.XmlParser;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The IAM actions AWS checks for an S3 object request in place of, or besides, the one its operation
 * names, and the condition keys an object creation offers those checks. The sources are the user
 * guide's "Required permissions for S3 API operations" table, and the Service Authorization Reference
 * for the version actions and the condition keys. An object's tags, the s3:PutObjectTagging they need
 * and their {@code s3:RequestObjectTag} keys are read from the tag-on-create table
 * ({@code TagOnCreate}).
 */
public final class S3ObjectActions {

    /**
     * The object actions that have a version counterpart, which AWS checks in their place when the
     * request names a {@code versionId}. Retention, legal hold, restore and the multipart actions
     * have none, and are checked as they are.
     */
    private static final Map<String, String> VERSION_ACTIONS = Map.ofEntries(
            Map.entry("s3:GetObject", "s3:GetObjectVersion"),
            Map.entry("s3:DeleteObject", "s3:DeleteObjectVersion"),
            Map.entry("s3:GetObjectAcl", "s3:GetObjectVersionAcl"),
            Map.entry("s3:PutObjectAcl", "s3:PutObjectVersionAcl"),
            Map.entry("s3:GetObjectTagging", "s3:GetObjectVersionTagging"),
            Map.entry("s3:PutObjectTagging", "s3:PutObjectVersionTagging"),
            Map.entry("s3:DeleteObjectTagging", "s3:DeleteObjectVersionTagging"),
            Map.entry("s3:GetObjectAttributes", "s3:GetObjectVersionAttributes"),
            Map.entry("s3:GetObjectAnnotation", "s3:GetObjectVersionAnnotation"),
            Map.entry("s3:ListObjectAnnotations", "s3:ListObjectVersionAnnotations"),
            Map.entry("s3:PutObjectAnnotation", "s3:PutObjectVersionAnnotation"),
            Map.entry("s3:DeleteObjectAnnotation", "s3:DeleteObjectVersionAnnotation"));

    private static final List<String> GRANT_HEADERS = List.of(
            "x-amz-grant-read", "x-amz-grant-write", "x-amz-grant-read-acp", "x-amz-grant-write-acp",
            "x-amz-grant-full-control");

    private S3ObjectActions() {
    }

    /** What a request naming {@code versionId} is checked as: {@code action}'s version counterpart, if it has one. */
    public static String forVersion(String action, String versionId) {
        return versionId == null ? action : VERSION_ACTIONS.getOrDefault(action, action);
    }

    /** True for an action AWS checks only for a request naming a version, which carries {@code s3:versionid}. */
    public static boolean isVersionAction(String action) {
        return VERSION_ACTIONS.containsValue(action);
    }

    /**
     * The actions a PutObject, CopyObject or CreateMultipartUpload needs besides {@code s3:PutObject},
     * one for each thing its headers set on the new object: an ACL, a retention period, a legal hold.
     * The permissions table marks each one conditionally required for all three operations. The
     * s3:PutObjectTagging the tags it sets need is the tag-on-create table's.
     *
     * @param header reads one request header, null when it is absent
     */
    public static List<String> objectCreationActions(Function<String, String> header) {
        List<String> actions = new ArrayList<>();
        if (header.apply("x-amz-acl") != null || GRANT_HEADERS.stream().anyMatch(name -> header.apply(name) != null)) {
            actions.add("s3:PutObjectAcl");
        }
        if (header.apply("x-amz-object-lock-mode") != null
                || header.apply("x-amz-object-lock-retain-until-date") != null) {
            actions.add("s3:PutObjectRetention");
        }
        if (header.apply("x-amz-object-lock-legal-hold") != null) {
            actions.add("s3:PutObjectLegalHold");
        }
        return actions;
    }

    /**
     * The actions a CreateBucket needs besides {@code s3:CreateBucket}, one for each thing its headers
     * set on the new bucket, as the CreateBucket API reference lists them: an ACL other than
     * {@code private}, or any grant header, needs s3:PutBucketAcl; Object Lock needs
     * s3:PutBucketObjectLockConfiguration and s3:PutBucketVersioning; an Object Ownership needs
     * s3:PutBucketOwnershipControls. A blank header counts as absent.
     *
     * @param header reads one request header, null when it is absent
     */
    public static List<String> bucketCreationActions(Function<String, String> header) {
        List<String> actions = new ArrayList<>();
        String cannedAcl = header.apply("x-amz-acl");
        if ((!isBlank(cannedAcl) && !"private".equals(cannedAcl))
                || GRANT_HEADERS.stream().anyMatch(name -> !isBlank(header.apply(name)))) {
            actions.add("s3:PutBucketAcl");
        }
        if ("true".equalsIgnoreCase(header.apply("x-amz-bucket-object-lock-enabled"))) {
            actions.add("s3:PutBucketObjectLockConfiguration");
            actions.add("s3:PutBucketVersioning");
        }
        if (!isBlank(header.apply("x-amz-object-ownership"))) {
            actions.add("s3:PutBucketOwnershipControls");
        }
        return actions;
    }

    /**
     * The condition keys an object creation offers {@code s3:PutObject} and each of
     * {@link #objectCreationActions} from its headers: the Object Lock keys and the encryption keys.
     * Null when it offers none. Its {@code s3:RequestObjectTag} keys are the tag-on-create table's.
     *
     * @param header reads one request header, null when it is absent
     * @param now    the moment {@code s3:object-lock-remaining-retention-days} counts from
     */
    public static Map<String, List<String>> objectCreationConditions(Function<String, String> header, Instant now) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        Map<String, List<String>> lock = objectLockConditions(header.apply("x-amz-object-lock-mode"),
                header.apply("x-amz-object-lock-retain-until-date"), header.apply("x-amz-object-lock-legal-hold"),
                now);
        if (lock != null) {
            conditions.putAll(lock);
        }
        conditions.putAll(encryptionConditions(header.apply("x-amz-server-side-encryption"),
                header.apply("x-amz-server-side-encryption-aws-kms-key-id")));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * {@code s3:x-amz-server-side-encryption} and {@code s3:x-amz-server-side-encryption-aws-kms-key-id}
     * as the request asks for them, each value as sent: an alias or a bare key id is not resolved to an
     * ARN, and a bucket's default encryption fills neither.
     */
    public static Map<String, List<String>> encryptionConditions(String encryption, String kmsKeyId) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if (encryption != null && !encryption.isBlank()) {
            conditions.put(IamConditionContextResolver.SERVER_SIDE_ENCRYPTION, List.of(encryption));
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            conditions.put(IamConditionContextResolver.SERVER_SIDE_ENCRYPTION_KMS_KEY_ID, List.of(kmsKeyId));
        }
        return conditions;
    }

    /** The Object Lock keys a PutObjectRetention's {@code <Retention>} body sets (see {@link #objectLockConditions}). */
    public static Map<String, List<String>> retentionBodyConditions(String body, Instant now) {
        return objectLockConditions(XmlParser.extractFirst(body, "Mode", null),
                XmlParser.extractFirst(body, "RetainUntilDate", null), null, now);
    }

    /** The Object Lock key a PutObjectLegalHold's {@code <LegalHold>} body sets (see {@link #objectLockConditions}). */
    public static Map<String, List<String>> legalHoldBodyConditions(String body, Instant now) {
        return objectLockConditions(null, null, XmlParser.extractFirst(body, "Status", null), now);
    }

    /**
     * {@code s3:object-lock-mode}, {@code s3:object-lock-retain-until-date},
     * {@code s3:object-lock-remaining-retention-days} and {@code s3:object-lock-legal-hold} from the
     * Object Lock settings a request applies. A setting the request leaves out offers no key, and
     * null is returned when it leaves out all of them.
     */
    public static Map<String, List<String>> objectLockConditions(String mode, String retainUntilDate,
                                                                 String legalHold, Instant now) {
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if (mode != null && !mode.isBlank()) {
            conditions.put(IamConditionContextResolver.OBJECT_LOCK_MODE, List.of(mode));
        }
        if (legalHold != null && !legalHold.isBlank()) {
            conditions.put(IamConditionContextResolver.OBJECT_LOCK_LEGAL_HOLD, List.of(legalHold));
        }
        if (retainUntilDate != null && !retainUntilDate.isBlank()) {
            conditions.put(IamConditionContextResolver.OBJECT_LOCK_RETAIN_UNTIL_DATE, List.of(retainUntilDate));
            Long days = remainingRetentionDays(retainUntilDate, now);
            if (days != null) {
                conditions.put(IamConditionContextResolver.OBJECT_LOCK_REMAINING_RETENTION_DAYS,
                        List.of(Long.toString(days)));
            }
        }
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * Days from {@code now} until {@code retainUntilDate}, a part day counted as a whole one, and 0
     * for a date that has passed. AWS documents the key but not its arithmetic. Rounding up keeps a
     * Deny on retention longer than N days, the user guide's example, from letting through a date
     * some hours past N days. Null for a date S3Controller would not parse either.
     */
    private static Long remainingRetentionDays(String retainUntilDate, Instant now) {
        Instant until;
        try {
            until = Instant.parse(retainUntilDate);
        } catch (DateTimeParseException e) {
            return null;
        }
        Duration remaining = Duration.between(now, until);
        if (remaining.isNegative() || remaining.isZero()) {
            return 0L;
        }
        long days = remaining.toDays();
        return remaining.minusDays(days).isZero() ? days : days + 1;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

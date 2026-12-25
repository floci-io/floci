package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.iam.IamAuthorizedActions;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The IAM actions AWS checks for an S3 request in place of, or besides, the one its operation names, and the
 * condition keys an object creation offers those checks. The actions are the generated table's
 * ({@link IamAuthorizedActions}): a request's version counterparts ({@link IamAuthorizedActions#versionedAction}), and
 * the actions what its headers set needs ({@link IamAuthorizedActions#companions}), which the S3 API reference and the
 * user guide's "Required permissions for Amazon S3 API operations" table give. An object's tags, the
 * s3:PutObjectTagging they need and their {@code s3:RequestObjectTag} keys are read from the tag-on-create table
 * ({@code TagOnCreate}).
 */
public final class S3ObjectActions {

    /** The header a PutObject names the server-side encryption it asks for in. */
    private static final String ENCRYPTION_HEADER = "x-amz-server-side-encryption";
    /** The header a PutObject names the KMS key it asks its object be encrypted with in. */
    private static final String KMS_KEY_HEADER = "x-amz-server-side-encryption-aws-kms-key-id";

    private S3ObjectActions() {
    }

    /**
     * The action the IAM table gives S3's {@code operation} for a request of S3's own API, as IAM checks it: the
     * operation's own name, or the one AWS checks it as (DeleteBucketCors is {@code s3:PutBucketCORS}, S3's
     * GetPublicAccessBlock {@code s3:GetBucketPublicAccessBlock}). A request naming a version is checked as its
     * {@link #forVersion} form.
     */
    public static String forOperation(String operation) {
        return IamAuthorizedActions.actionFor("s3", operation, null, "s3", null);
    }

    /**
     * The action the IAM table gives S3 Control's {@code operation}, as IAM checks a request of S3 Control's API: the
     * operation's own name, or the one AWS checks it as for that model's requests (S3 Control's GetPublicAccessBlock is
     * {@code s3:GetAccountPublicAccessBlock}).
     */
    public static String forControlOperation(String operation) {
        return IamAuthorizedActions.actionFor("s3", operation, null, "s3control", null);
    }

    /** What a request naming {@code versionId} is checked as: {@code action}'s version counterpart, if it has one. */
    public static String forVersion(String action, String versionId) {
        return versionId == null ? action : IamAuthorizedActions.versionedAction(action);
    }

    /**
     * The keys a request for {@code action} naming version {@code versionId} carries, as the request condition key
     * table reads them from the parameter naming the version ({@link IamAuthorizedActions#versionParameter}):
     * {@code s3:versionid} of an {@code s3:GetObjectVersion}. For a request S3 is sent by another service, which no
     * HTTP request carries; none for a request naming no version.
     */
    public static Map<String, List<String>> versionConditions(String action, String versionId) {
        String parameter = IamAuthorizedActions.versionParameter(action);
        return versionId == null || parameter == null ? Map.of()
                : IamConditionContextResolver.withQueryParameter(Map.of(), action, parameter, versionId);
    }

    /**
     * The version a request for {@code action} names, as {@code context} holds it from the parameter naming the
     * version ({@link IamAuthorizedActions#versionParameter}), the way {@link #versionConditions} carries it; null for
     * a request naming none.
     */
    public static String versionNamed(String action, Map<String, List<String>> context) {
        String parameter = IamAuthorizedActions.versionParameter(action);
        return parameter == null ? null : IamConditionContextResolver.queryParameterValue(context, action, parameter);
    }

    /**
     * The actions {@code operation}, as {@code s3:<Operation>}, needs besides its own for what its headers set on what
     * it creates: each companion the generated table gives it that the request sets
     * ({@link IamAuthorizedActions.Companion#setIn}), a CreateBucket's {@code x-amz-object-ownership} needing
     * s3:PutBucketOwnershipControls, and those of {@link #settingActionsNamingNoMember}. The s3:PutObjectTagging the
     * tags it sets need is the tag-on-create table's. A companion needed on a copy's source, or for what a copy
     * carries over from it ({@link IamAuthorizedActions.Companion#copied}), is not among them.
     *
     * @param header reads one request header, null when it is absent
     */
    public static List<String> settingActions(String operation, Function<String, String> header) {
        List<String> actions = new ArrayList<>();
        for (IamAuthorizedActions.Companion companion : IamAuthorizedActions.companions(operation)) {
            if (!companion.source() && !companion.copied() && companion.setIn(header)
                    && !actions.contains(companion.action())) {
                actions.add(companion.action());
            }
        }
        for (String action : settingActionsNamingNoMember(operation, header)) {
            if (!actions.contains(action)) {
                actions.add(action);
            }
        }
        return actions;
    }

    /**
     * The actions {@code operation} needs for what its headers set where no member a companion of the generated table
     * names reads them: each action the user guide's table marks conditionally required for the operation, for any
     * header the table gives it ({@link IamAuthorizedActions#settingHeaders}). An ACL set by a grant header needs
     * s3:PutObjectAcl as one set by {@code x-amz-acl} does, and an Object Lock retention period or legal hold the
     * action setting it on its own needs. A blank header counts as absent.
     *
     * @param header reads one request header, null when it is absent
     */
    public static List<String> settingActionsNamingNoMember(String operation, Function<String, String> header) {
        List<String> actions = new ArrayList<>();
        for (IamAuthorizedActions.SettingHeaders setting : IamAuthorizedActions.settingHeaders(operation)) {
            if (setting.headers().stream().anyMatch(name -> !isBlank(header.apply(name)))
                    && !actions.contains(setting.action())) {
                actions.add(setting.action());
            }
        }
        actions.sort(null);
        return actions;
    }

    /**
     * The condition keys an object creation offers {@code s3:PutObject} and each of
     * {@link #settingActions} from its headers: the Object Lock keys and the encryption keys.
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
        conditions.putAll(encryptionConditions(header.apply(ENCRYPTION_HEADER), header.apply(KMS_KEY_HEADER)));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * {@code s3:x-amz-server-side-encryption} and {@code s3:x-amz-server-side-encryption-aws-kms-key-id}
     * as the request asks for them, each value as sent, which a check reads as the request condition key
     * table does ({@link IamConditionContextResolver#withFoundResourceArns}): the ARN of the KMS key an ID
     * or an alias names. The keys are those the table reads from a PutObject's headers of the same names
     * ({@link IamConditionContextResolver#withHeader}). A bucket's default encryption fills neither.
     */
    public static Map<String, List<String>> encryptionConditions(String encryption, String kmsKeyId) {
        String action = forOperation("PutObject");
        Map<String, List<String>> conditions = new LinkedHashMap<>();
        if (encryption != null && !encryption.isBlank()) {
            conditions = IamConditionContextResolver.withHeader(conditions, action, ENCRYPTION_HEADER, encryption);
        }
        if (kmsKeyId != null && !kmsKeyId.isBlank()) {
            conditions = IamConditionContextResolver.withHeader(conditions, action, KMS_KEY_HEADER, kmsKeyId);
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

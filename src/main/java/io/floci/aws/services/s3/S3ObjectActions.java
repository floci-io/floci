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
import java.util.Set;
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

    /**
     * GetObjectAttributes' own action, which the Service Reference leaves out of the operation's actions, and its
     * version counterpart. Its API reference: "If you pass a version ID in your request, you need both the
     * s3:GetObjectVersion and s3:GetObjectVersionAttributes permissions. If you do not pass a version ID in your
     * request, you need the s3:GetObject and s3:GetObjectAttributes permissions."
     */
    public static final String GET_OBJECT_ATTRIBUTES = "s3:GetObjectAttributes";
    private static final String GET_OBJECT_VERSION_ATTRIBUTES = "s3:GetObjectVersionAttributes";

    /**
     * The grant headers, which set an ACL as the canned ACL's {@code x-amz-acl} does. The table's companion of an ACL
     * reads only the canned ACL's member, {@code ACL}, while each grant is a member of its own.
     */
    /** botocore's member of an S3 request's canned ACL. */
    private static final String ACL_MEMBER = "ACL";

    private static final List<String> GRANT_HEADERS = List.of(
            "x-amz-grant-read", "x-amz-grant-write", "x-amz-grant-read-acp", "x-amz-grant-write-acp",
            "x-amz-grant-full-control");

    /**
     * The headers an object creation sets an Object Lock retention period or a legal hold in, each with the action
     * the user guide's table marks conditionally required for setting it ("Required if you want to set an Object
     * Lock retention configuration on an object", "Required if you want to apply an Object Lock legal hold
     * configuration"), which names no member of the request.
     */
    private static final Map<String, String> OBJECT_LOCK_HEADERS = Map.of(
            "x-amz-object-lock-mode", "s3:PutObjectRetention",
            "x-amz-object-lock-retain-until-date", "s3:PutObjectRetention",
            "x-amz-object-lock-legal-hold", "s3:PutObjectLegalHold");

    private S3ObjectActions() {
    }

    /** What a request naming {@code versionId} is checked as: {@code action}'s version counterpart, if it has one. */
    public static String forVersion(String action, String versionId) {
        if (versionId == null) {
            return action;
        }
        return GET_OBJECT_ATTRIBUTES.equals(action) ? GET_OBJECT_VERSION_ATTRIBUTES
                : IamAuthorizedActions.versionedAction(action);
    }

    /** True for an action AWS checks only for a request naming a version, which carries {@code s3:versionid}. */
    public static boolean isVersionAction(String action) {
        return GET_OBJECT_VERSION_ATTRIBUTES.equals(action) || IamAuthorizedActions.isVersionedAction(action);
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
     * The actions {@code operation} needs for what its headers set where the generated table names no member setting
     * it: an ACL set by a grant header needs the action the table gives the operation's canned ACL, and an Object Lock
     * retention period or legal hold the action the user guide's table marks conditionally required for the operation
     * ({@link IamAuthorizedActions#conditionallyRequired}). A blank header counts as absent.
     *
     * @param header reads one request header, null when it is absent
     */
    public static List<String> settingActionsNamingNoMember(String operation, Function<String, String> header) {
        List<String> actions = new ArrayList<>();
        if (GRANT_HEADERS.stream().anyMatch(name -> !isBlank(header.apply(name)))) {
            IamAuthorizedActions.companions(operation).stream()
                    .filter(companion -> ACL_MEMBER.equals(companion.member()))
                    .map(IamAuthorizedActions.Companion::action).findFirst().ifPresent(actions::add);
        }
        Set<String> conditional = IamAuthorizedActions.conditionallyRequired(operation);
        OBJECT_LOCK_HEADERS.forEach((name, action) -> {
            if (!isBlank(header.apply(name)) && conditional.contains(action) && !actions.contains(action)) {
                actions.add(action);
            }
        });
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
        conditions.putAll(encryptionConditions(header.apply("x-amz-server-side-encryption"),
                header.apply("x-amz-server-side-encryption-aws-kms-key-id")));
        return conditions.isEmpty() ? null : conditions;
    }

    /**
     * {@code s3:x-amz-server-side-encryption} and {@code s3:x-amz-server-side-encryption-aws-kms-key-id}
     * as the request asks for them, each value as sent, which a check reads as the request condition key
     * table does ({@link IamConditionContextResolver#withFoundResourceArns}): the ARN of the KMS key an ID
     * or an alias names. A bucket's default encryption fills neither.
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

package io.floci.aws.services.s3;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.IamAuthorizedActions;

import java.util.ArrayList;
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
     * The condition keys an object creation, a request of {@code entry} ({@code s3:PutObject}, or an operation the
     * request condition key table gives apart, such as {@code s3:CopyObject}), names a resource by in its headers, which
     * S3 finds itself: the KMS key its encryption asks for, which S3 finds in the bucket's Region, the table's
     * {@code arnKeyResources} giving the key and its resource ({@link IamConditionContextResolver#headerConditions}).
     * Null when it names none. Its other headers' keys are the table's reading of the request, and its
     * {@code s3:RequestObjectTag} keys the tag-on-create table's. A bucket's default encryption fills none. The Object
     * Lock keys ({@code s3:object-lock-mode} and the others) are not read: no AWS source says which value of a request
     * each holds.
     *
     * @param header reads one request header, null when it is absent
     */
    public static Map<String, List<String>> objectCreationConditions(String entry, Function<String, String> header) {
        Map<String, List<String>> conditions = IamConditionContextResolver.headerConditions(entry, true, header);
        return conditions.isEmpty() ? null : conditions;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}

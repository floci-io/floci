package io.floci.aws.services.ses;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What SES may do to another service's resource, acting as {@code ses.amazonaws.com} or through a role it assumes, as
 * the guides give the grants (the generated tables of {@link IamAuthorizedActions}), each call naming what SES acts
 * for as {@code aws:SourceArn} and its owner as {@code aws:SourceAccount}: a receipt rule, a configuration set, an
 * identity.
 */
@ApplicationScoped
public class SesServiceAccess {

    private static final String SES = "ses";
    private static final String CREATE_IMPORT_JOB = "CreateImportJob";

    /**
     * What SES finds when it looks at a topic it is to publish to. Whether the topic exists ({@code NOT_FOUND}) is its
     * caller's to tell, before it asks {@link #topicAccess}.
     */
    public enum TopicAccess { PUBLISHABLE, NOT_FOUND, DENIED, KEY_DENIED }

    /**
     * What SES finds when it looks at a role it is to deliver through and what it delivers to. Whether that exists
     * ({@code NOT_FOUND}) is its caller's to tell, after {@link #roleAccess}: SES tells a role it cannot use first.
     */
    public enum DeliveryAccess { USABLE, CANNOT_ASSUME, CANNOT_ACCESS, NOT_FOUND }

    private final EmulatorConfig config;
    private final SnsService snsService;
    private final KmsService kmsService;
    private final S3Service s3Service;
    private final ServiceCallAuthorizer serviceCallAuthorizer;
    private final ServiceRoleAuthorizer serviceRoleAuthorizer;
    private final IamConditionContextResolver conditionContext;

    @Inject
    public SesServiceAccess(EmulatorConfig config, SnsService snsService, KmsService kmsService, S3Service s3Service,
                            ServiceCallAuthorizer serviceCallAuthorizer, ServiceRoleAuthorizer serviceRoleAuthorizer,
                            IamConditionContextResolver conditionContext) {
        this.config = config;
        this.snsService = snsService;
        this.kmsService = kmsService;
        this.s3Service = s3Service;
        this.serviceCallAuthorizer = serviceCallAuthorizer;
        this.serviceRoleAuthorizer = serviceRoleAuthorizer;
        this.conditionContext = conditionContext;
    }

    /**
     * Whether SES may publish to {@code topicArn} for {@code sourceArn}, owned by {@code sourceAccount}: the topic's
     * policy allows SES every action the SES developer guide's topic policy does ({@link IamAuthorizedActions#grantedTo}),
     * and, for a topic encrypted under a key, the key's policy allows SES every action the Amazon SNS developer guide
     * gives an AWS service publishing to an encrypted topic ({@link IamAuthorizedActions#topicKeyGrantedTo}). The
     * topic's existence is the caller's to check.
     */
    public TopicAccess topicAccess(String topicArn, String sourceArn, String sourceAccount) {
        if (!granted(IamAuthorizedActions.grantedTo(SES, "sns"), topicArn, sourceArn, sourceAccount)) {
            return TopicAccess.DENIED;
        }
        if (!AwsArnUtils.isArnFor(topicArn, "sns")) {
            return TopicAccess.PUBLISHABLE;
        }
        Optional<String> key = snsService.findTopicKey(topicArn);
        if (key.isEmpty()) {
            return TopicAccess.PUBLISHABLE;
        }
        AwsArnUtils.Arn topic = AwsArnUtils.parse(topicArn);
        return mayUseKey(key.get(), topic.accountId(), topic.region(), IamAuthorizedActions.topicKeyGrantedTo(SES),
                sourceArn, sourceAccount) ? TopicAccess.PUBLISHABLE : TopicAccess.KEY_DENIED;
    }

    /**
     * Whether SES may use the key {@code keyIdOrArn} names, in {@code account}'s {@code region}, to encrypt what it
     * stores for {@code sourceArn}, owned by {@code sourceAccount}: SES's own AWS managed key needs nothing, as
     * botocore's documentation of a receipt rule's {@code S3Action.KmsKeyArn} gives it ("To use the Amazon Web
     * Services managed key, provide an ARN in the form of arn:aws:kms:REGION:ACCOUNT-ID-WITHOUT-HYPHENS:alias/aws/ses
     * ... If you use the Amazon Web Services managed key, you don't need to perform any extra steps to give Amazon SES
     * permission to use the key"), and any other key's policy must allow SES each of {@code actions} ("ensure that
     * you add a statement to your key's policy to give Amazon SES permission to use it"), another service's AWS
     * managed key included.
     */
    public boolean mayStoreWithKey(String keyIdOrArn, String account, String region, List<String> actions,
                                   String sourceArn, String sourceAccount) {
        Optional<String> keyArn = kmsService.findKeyArnOfAccount(keyIdOrArn, account, region);
        if (keyArn.isPresent() && kmsService.isAwsManagedKeyOf(keyArn.get(), SES)) {
            return true;
        }
        return mayUseKey(keyIdOrArn, account, region, actions, sourceArn, sourceAccount);
    }

    /**
     * Whether the policy of the bucket holding {@code objectArn} lets SES read {@code object}, the version of the
     * object it opened (null where S3 holds none), for an import job of {@code account}, as the SES developer guide's
     * import steps give the grant ({@link IamAuthorizedActions#grantedForOperation}): what they give SES on the object,
     * under the condition keys they condition it on, each valued at the account the import runs in
     * ({@code aws:Referer}), with the version's tags as {@code s3:ExistingObjectTag/<key>} where the action takes them
     * ({@link IamConditionContextResolver#existingObjectTags(String, Map)}). With IAM enforcement off every read is
     * allowed.
     */
    public boolean mayReadForImport(String objectArn, S3Object object, String account) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        IamAuthorizedActions.OperationGrant grant = IamAuthorizedActions.grantedForOperation(SES, CREATE_IMPORT_JOB,
                "s3");
        return allowsEach(grant.actions(), action -> {
            Map<String, List<String>> keys = new HashMap<>(grant.requestKeys(account));
            Map<String, List<String>> tags = object == null ? null
                    : IamConditionContextResolver.existingObjectTags(action, object.getTags());
            if (tags != null) {
                keys.putAll(tags);
            }
            return serviceCallAuthorizer.authorize(SES, action, objectArn, null, null, keys);
        });
    }

    /**
     * Whether the policy of the bucket {@code bucketArn} lets SES tell an object S3 holds none of apart from one it may
     * not read, for an import job of {@code account}: S3 answers a read of a missing object "404 Not Found" only to a
     * caller also granted the action the S3 API reference gives for that ({@link IamAuthorizedActions#missingObjectOf}:
     * s3:ListBucket for the s3:GetObject the guide's import steps give SES), and Access Denied otherwise. Decided on
     * the bucket under the condition keys the steps condition SES's read on. True where the reference gives the read
     * no such action, and with IAM enforcement off.
     */
    public boolean mayTellMissingForImport(String bucketArn, String account) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        IamAuthorizedActions.OperationGrant grant = IamAuthorizedActions.grantedForOperation(SES, CREATE_IMPORT_JOB,
                "s3");
        return grant.actions().stream().map(IamAuthorizedActions::missingObjectOf).flatMap(Optional::stream)
                .distinct().allMatch(listing -> serviceCallAuthorizer.authorize(SES, listing, bucketArn, null, null,
                        grant.requestKeys(account)) == Decision.ALLOW);
    }

    /**
     * Whether the policy of {@code key}, the KMS key the object an import job of {@code account} reads is encrypted
     * under, lets S3 decrypt the object for SES: each request S3 sends KMS for such an object on a read the guide's
     * import steps give SES on the object ({@link IamAuthorizedActions#forwarded}: kms:Decrypt for s3:GetObject), for
     * an action they give SES on the key, made as SES with the condition keys S3 sends it, the object's encryption
     * context (the bucket's ARN for an object under an S3 Bucket Key) and the S3 endpoint it comes through among them.
     * An AWS managed key's policy lets only the account's own principals use it through its service, so it refuses
     * SES, as the guide says: "SES can only attain permission from a customer managed key, not a default KMS key". With
     * IAM enforcement off every read is allowed.
     */
    public boolean mayDecryptForImport(S3Service.NamedKmsKey key, String account) {
        if (!config.services().iam().enforcementEnabled()) {
            return true;
        }
        IamAuthorizedActions.OperationGrant grant = IamAuthorizedActions.grantedForOperation(SES, CREATE_IMPORT_JOB,
                "kms");
        List<IamAuthorizedActions.Forwarded> sent = IamAuthorizedActions.grantedForOperation(SES, CREATE_IMPORT_JOB,
                        "s3").actions().stream()
                .flatMap(read -> IamAuthorizedActions.forwarded(read).stream())
                .filter(use -> grant.actions().contains(use.action()))
                .toList();
        String keyArn = keyArn(key.name(), key.account(), key.region());
        String partition = s3Service.bucketPartition(key.bucket());
        return allowsEach(sent, use -> {
            Map<String, List<String>> keys = new HashMap<>(conditionContext.forwardedConditions(use, keyArn,
                    key.region(), partition, account, s3Service.forwardedKmsRequest(use.context(), key)));
            keys.putAll(grant.requestKeys(account));
            return serviceCallAuthorizer.authorize(SES, use.action(), keyArn, null, null, keys);
        });
    }

    /**
     * Whether the policy of {@code resourceArn} allows SES each of {@code actions} for {@code sourceArn}, owned by
     * {@code sourceAccount}: false when there are none to allow, there being no grant to read.
     */
    public boolean granted(List<String> actions, String resourceArn, String sourceArn, String sourceAccount) {
        return allowsEach(actions, action -> serviceCallAuthorizer.authorize(SES, action, resourceArn, sourceArn,
                sourceAccount));
    }

    /**
     * Whether {@code decision} allows SES each of {@code uses}, the actions a grant gives it or the requests made for
     * them: false when there are none to allow, there being no grant to read.
     */
    private static <T> boolean allowsEach(List<T> uses, Function<T, Decision> decision) {
        return !uses.isEmpty() && uses.stream().allMatch(use -> decision.apply(use) == Decision.ALLOW);
    }

    /**
     * Whether SES may deliver to {@code resourceArn} through {@code roleArn} for {@code sourceArn}, in
     * {@code accountId}: the role exists in that account and trusts SES for {@code sourceArn}, and its policies allow
     * it what the SES developer guide's policy for such a role gives on a resource of that type
     * ({@link IamAuthorizedActions#roleGrantedOn}). Where the guide gives the role nothing on {@code resourceArn}
     * (an ARN of no type it names), there is no grant to read and only the trust decides.
     */
    public DeliveryAccess roleAccess(String roleArn, String accountId, String sourceArn, String resourceArn) {
        String principal = ServicePrincipals.of(SES);
        if (serviceRoleAuthorizer.refusal(roleArn, accountId, principal, sourceArn, List.of()).isPresent()) {
            return DeliveryAccess.CANNOT_ASSUME;
        }
        List<ServiceRoleAuthorizer.Permission> permissions = IamAuthorizedActions
                .roleGrantedOn(SES, sourceArn, resourceArn).stream()
                .map(action -> new ServiceRoleAuthorizer.Permission(action, resourceArn)).toList();
        return serviceRoleAuthorizer.refusal(roleArn, accountId, principal, sourceArn, permissions).isPresent()
                ? DeliveryAccess.CANNOT_ACCESS : DeliveryAccess.USABLE;
    }

    private boolean mayUseKey(String keyIdOrArn, String account, String region, List<String> actions,
                              String sourceArn, String sourceAccount) {
        return granted(actions, keyArn(keyIdOrArn, account, region), sourceArn, sourceAccount);
    }

    /** The ARN of the key {@code keyIdOrArn} names in {@code region} of {@code account}, or it as given for none. */
    private String keyArn(String keyIdOrArn, String account, String region) {
        return kmsService.findKeyArnOfAccount(keyIdOrArn, account, region).orElse(keyIdOrArn);
    }
}

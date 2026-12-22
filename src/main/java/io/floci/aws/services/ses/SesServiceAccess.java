package io.floci.aws.services.ses;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.sns.SnsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * What SES may do to another service's resource, acting as {@code ses.amazonaws.com} or through a role it assumes, as
 * the guides give the grants (the generated tables of {@link IamAuthorizedActions}), each call naming what SES acts
 * for as {@code aws:SourceArn} and its owner as {@code aws:SourceAccount}: a receipt rule, a configuration set, an
 * identity.
 */
@ApplicationScoped
public class SesServiceAccess {

    private static final String SES = "ses";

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

    private final SnsService snsService;
    private final KmsService kmsService;
    private final ServiceCallAuthorizer serviceCallAuthorizer;
    private final ServiceRoleAuthorizer serviceRoleAuthorizer;

    @Inject
    public SesServiceAccess(SnsService snsService, KmsService kmsService,
                            ServiceCallAuthorizer serviceCallAuthorizer, ServiceRoleAuthorizer serviceRoleAuthorizer) {
        this.snsService = snsService;
        this.kmsService = kmsService;
        this.serviceCallAuthorizer = serviceCallAuthorizer;
        this.serviceRoleAuthorizer = serviceRoleAuthorizer;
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
     * Whether the policy of {@code resourceArn} allows SES each of {@code actions} for {@code sourceArn}, owned by
     * {@code sourceAccount}: false when there are none to allow, there being no grant to read.
     */
    public boolean granted(List<String> actions, String resourceArn, String sourceArn, String sourceAccount) {
        return !actions.isEmpty() && actions.stream().allMatch(action -> serviceCallAuthorizer.authorize(
                SES, action, resourceArn, sourceArn, sourceAccount) == Decision.ALLOW);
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
        String keyArn = kmsService.findKeyArnOfAccount(keyIdOrArn, account, region).orElse(keyIdOrArn);
        return granted(actions, keyArn, sourceArn, sourceAccount);
    }
}

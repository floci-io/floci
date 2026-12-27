package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.CognitoSesSender;
import io.floci.aws.services.iam.IamAuthorizedActions.CognitoSesSenders;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Whether a user pool may send as Amazon Cognito from the SES identity its email configuration names, as the Amazon
 * Cognito developer guide gives it ({@link IamAuthorizedActions#cognitoSesSenders}): "If you use a custom address,
 * Amazon Cognito needs additional permissions to email users from that address. These permissions are granted by a
 * sending authorization policy for the address or domain in Amazon SES."
 *
 * <p>The identity must be in one of the SES Regions the guide's Regions table gives the user pool's Region, or, where
 * the table marks one with its footnote, be given in the footnote's format, standing for the identity in each of them
 * ("Amazon Cognito distributes email messages among verified identities with the same email address in each Region").
 * Recorded against AWS: an identity in another Region, or with a wildcard Region where the table marks none, is
 * refused on CreateUserPool and UpdateUserPool with {@code InvalidParameterException} "Invalid
 * EmailConfiguration.SourceArn. Provided SourceArn must be in one of the following SES regions: ...", before SES is
 * consulted. Then the policy of each identity must allow the service principal the table gives the user pool's Region
 * each of its actions, for the user pool ({@code aws:SourceArn}) of its account ({@code aws:SourceAccount}); recorded,
 * one that does not is refused with {@code InvalidEmailRoleAccessPolicyException} "Cognito is not allowed to use your
 * email identity", the user pool left as it was.
 *
 * <p>A request leaving the member out sends as Cognito too: botocore calls {@code COGNITO_DEFAULT} "the default
 * option", UpdateUserPool sets a value left out "to its default value", and Floci's user pool sends with Cognito's
 * account unless the member names another.
 */
final class CognitoSesIdentityAccess {

    private final ServiceCallAuthorizer authorizer;

    /**
     * With what decides whether an identity's policy allows Cognito; with none, as with IAM enforcement off, the
     * identity's Region is still checked and its policy is not.
     */
    CognitoSesIdentityAccess(ServiceCallAuthorizer authorizer) {
        this.authorizer = authorizer;
    }

    /**
     * Refuses the email configuration {@code request} gives the user pool {@code poolArn} when the user pool may not
     * send as Cognito from the identity it names. A request giving none, setting the member to another value or naming
     * no identity, or a user pool in a Region the guide's table does not list, has nothing to check.
     *
     * @throws AwsException {@code InvalidParameterException} for an identity in a Region the user pool's does not
     *                      send from, {@code InvalidEmailRoleAccessPolicyException} for one whose policy does not
     *                      allow Cognito
     */
    void check(Map<String, Object> request, String poolArn) {
        CognitoSesSenders senders = IamAuthorizedActions.cognitoSesSenders();
        if (!(request.get(senders.configuration()) instanceof Map<?, ?> configuration)
                || configuration.get(senders.member()) != null
                && !senders.value().equals(configuration.get(senders.member()))
                || !(configuration.get(senders.sourceArn()) instanceof String sourceArn)
                || !AwsArnUtils.isArn(sourceArn)) {
            return;
        }
        AwsArnUtils.Arn pool = AwsArnUtils.parse(poolArn);
        Optional<CognitoSesSender> found = senders.sender(pool.region());
        if (found.isEmpty()) {
            return;
        }
        CognitoSesSender sender = found.get();
        List<String> identities = identities(senders, sender, AwsArnUtils.parse(sourceArn));
        if (authorizer == null) {
            return;
        }
        for (String identity : identities) {
            for (String action : sender.actions()) {
                if (authorizer.authorize(sender.principal(), action, identity, poolArn, pool.accountId())
                        != Decision.ALLOW) {
                    throw new AwsException("InvalidEmailRoleAccessPolicyException",
                            "Cognito is not allowed to use your email identity", 400);
                }
            }
        }
    }

    /** The identities {@code source} stands for, in the SES Regions {@code sender} gives. */
    private static List<String> identities(CognitoSesSenders senders, CognitoSesSender sender,
                                           AwsArnUtils.Arn source) {
        if (source.region().equals(sender.anyRegion())) {
            return sender.ses().stream().map(region -> new AwsArnUtils.Arn(source.partition(), source.service(),
                    region, source.accountId(), source.resource()).toString()).toList();
        }
        if (sender.ses().contains(source.region())) {
            return List.of(source.toString());
        }
        throw new AwsException("InvalidParameterException", "Invalid " + senders.configuration() + "."
                + senders.sourceArn() + ". Provided " + senders.sourceArn() + " must be in one of the following SES"
                + " regions: " + String.join(", ", sender.ses()) + ".", 400);
    }
}

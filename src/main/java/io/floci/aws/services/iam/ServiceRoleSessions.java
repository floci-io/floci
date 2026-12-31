package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.iam.AssumeRolePolicyEvaluator.ASSUME_ROLE_ACTION;

/**
 * Opens a role session for a caller that an AWS service authenticated itself and that holds no AWS credentials, as IAM
 * Roles Anywhere does for the holder of an X.509 certificate: the service performs the {@code sts:AssumeRole}.
 *
 * <p>The role's trust policy is read whether IAM enforcement is on or not, as it is for a web identity token or a SAML
 * assertion: it is what decides which authenticated callers may take the role.
 */
@ApplicationScoped
public class ServiceRoleSessions {

    private static final String ASSUME_ROLE = ASSUME_ROLE_ACTION.substring(ASSUME_ROLE_ACTION.indexOf(':') + 1);

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustPolicyEvaluator;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    @Inject
    public ServiceRoleSessions(IamService iamService, AssumeRolePolicyEvaluator trustPolicyEvaluator, Clock clock) {
        this.iamService = iamService;
        this.trustPolicyEvaluator = trustPolicyEvaluator;
        this.clock = clock;
    }

    /**
     * The session a service asks for. It gets no source identity and no session tags, though its role has to allow
     * setting both.
     *
     * @param servicePrincipal the principal the service assumes the role as
     * @param sourceArn the resource it assumes the role for, as {@code aws:SourceArn}
     * @param sourceAccount the account of that resource, as {@code aws:SourceAccount}
     * @param sessionPolicy the inline session policy, or null for none
     */
    public record Request(String roleArn, String sessionName, int durationSeconds,
                          String sessionPolicy, List<String> managedPolicyArns, String servicePrincipal,
                          String sourceArn, String sourceAccount) {
    }

    /** An opened session. {@code packedPolicySize} is the percentage AssumeRole answers for the same session. */
    public record Session(String accessKeyId, String secretAccessKey, String sessionToken, Instant expiration,
                          String roleArn, String assumedRoleArn, String assumedRoleId, int packedPolicySize) {
    }

    /** Why a session was refused, for the service to log and to answer in its own words. */
    public static final class RefusedException extends RuntimeException {

        private RefusedException(String reason) {
            super(reason);
        }
    }

    /** What AssumeRole's model finds wrong with {@code name} as a role session name; empty for nothing. */
    public static List<String> roleSessionNameViolations(String name) {
        return StsRequestShapes.valueViolations(ASSUME_ROLE, "RoleSessionName", name);
    }

    /**
     * Opens the session {@code request} asks for, in the calling scope's account.
     *
     * @throws RefusedException when AssumeRole would refuse it
     */
    public Session open(Request request) {
        IamRole role = trustingRole(request);
        if (request.durationSeconds() > role.getMaxSessionDuration()) {
            throw new RefusedException("the duration of " + request.durationSeconds()
                    + " seconds exceeds the role's MaxSessionDuration of " + role.getMaxSessionDuration());
        }
        for (String policyArn : request.managedPolicyArns()) {
            if (!iamService.managedSessionPolicyExists(request.roleArn(), policyArn)) {
                throw new RefusedException("the managed session policy " + policyArn + " does not exist");
            }
        }
        AssembledSession assembled = AssembledSession.of(StsQueryHandler.SESSION_TOKEN_LENGTH,
                request.sessionPolicy(), request.managedPolicyArns(), List.of());
        if (assembled.tooLarge()) {
            throw new RefusedException("the session policies make a token of " + assembled.bytes()
                    + " bytes, over the limit of " + AssembledSession.LIMIT);
        }

        String roleArn = AwsArnUtils.isArn(role.getArn()) ? role.getArn() : request.roleArn();
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
        String assumedRoleArn = AwsArnUtils.Arn.global(parsed.partition(), "sts", parsed.accountId(),
                "assumed-role/" + role.getRoleName() + "/" + request.sessionName()).toString();
        String assumedRoleId = StsQueryHandler.assumedRoleId(role, request.sessionName());
        String accessKeyId = "ASIA" + StsQueryHandler.randomId(16);
        String secretAccessKey = StsQueryHandler.randomSecret(secureRandom, 40);
        String sessionToken = StsQueryHandler.randomSecret(secureRandom, StsQueryHandler.SESSION_TOKEN_LENGTH);
        Instant expiration = clock.instant().truncatedTo(ChronoUnit.SECONDS).plusSeconds(request.durationSeconds());

        iamService.registerSession(accessKeyId, secretAccessKey, sessionToken, roleArn, expiration,
                request.sessionPolicy(), request.sourceAccount(), request.sessionName(), assumedRoleId);
        iamService.recordManagedSessionPolicies(accessKeyId, request.managedPolicyArns());
        return new Session(accessKeyId, secretAccessKey, sessionToken, expiration, roleArn, assumedRoleArn,
                assumedRoleId, assembled.utilization());
    }

    /** The role, once its trust policy allows the service the assume and what it sets on the session. */
    private IamRole trustingRole(Request request) {
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(request.roleArn(),
                () -> new RefusedException("the role is not named by an ARN"));
        Optional<IamRole> found = AwsArnShapes.roleName(arn)
                .flatMap(name -> iamService.findRole(arn.accountId(), name))
                .filter(role -> IamService.roleArnMatches(request.roleArn(), role));
        IamRole role = found.orElseThrow(() -> new RefusedException("the role does not exist"));

        ServiceCaller caller = new ServiceCaller(List.of(request.servicePrincipal()), null, request.sourceArn(),
                request.sourceAccount(), requestKeys(request));
        StsQueryHandler.sourceIdentityCompanion().ifPresent(
                companion -> requireTrust(companion.action(), role, caller));
        requireTrust(ASSUME_ROLE_ACTION, role, caller);
        for (String tagging : IamConditionContextResolver.taggingActions(ASSUME_ROLE_ACTION)) {
            requireTrust(tagging, role, caller);
        }
        return role;
    }

    private void requireTrust(String action, IamRole role, ServiceCaller caller) {
        if (!trustPolicyEvaluator.allowsServiceCompanion(action, role, caller)) {
            throw new RefusedException("its trust policy does not allow " + caller.description() + " " + action);
        }
    }

    private static Map<String, List<String>> requestKeys(Request request) {
        return IamConditionContextResolver.withCarriedMember(Map.of(), ASSUME_ROLE_ACTION, "RoleSessionName",
                request.sessionName());
    }
}

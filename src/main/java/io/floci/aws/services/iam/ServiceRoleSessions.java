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
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Opens a role session for a caller that an AWS service authenticated itself and that holds no AWS credentials, as IAM
 * Roles Anywhere does for the holder of an X.509 certificate: the service performs the assume, as the generated
 * {@code roleSessions} gives it for the service's principal ({@link IamAuthorizedActions#roleSession}).
 *
 * <p>The role's trust policy is read whether IAM enforcement is on or not, as it is for a web identity token or a SAML
 * assertion: it is what decides which authenticated callers may take the role. It has to grant every trust action the
 * service's guide names, each read with the session's source identity, as the guide's key, and its principal tags, each
 * under the guide's prefix, beside the keys the members passed into the assume set.
 */
@ApplicationScoped
public class ServiceRoleSessions {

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
     * The session a service asks for.
     *
     * @param sessionPolicy the inline session policy, or null for none
     * @param servicePrincipal the principal the service assumes the role as
     * @param sourceArn the resource it assumes the role for, as {@code aws:SourceArn}
     * @param sourceAccount the account of that resource, as {@code aws:SourceAccount}
     * @param passed each member of the service's own request it passes into the assume, with its value
     * @param sourceIdentity the source identity the service sets
     * @param principalTags the principal tags the service sets, each by its key
     */
    public record Request(String roleArn, String sessionName, int durationSeconds,
                          String sessionPolicy, List<String> managedPolicyArns, String servicePrincipal,
                          String sourceArn, String sourceAccount, Map<String, String> passed, String sourceIdentity,
                          Map<String, String> principalTags) {
    }

    /**
     * An opened session. {@code packedPolicySize} is the percentage AssumeRole answers for the same session, and
     * {@code sourceIdentity} the one it was opened with.
     */
    public record Session(String accessKeyId, String secretAccessKey, String sessionToken, Instant expiration,
                          String roleArn, String assumedRoleArn, String assumedRoleId, int packedPolicySize,
                          String sourceIdentity) {
    }

    /** Why a session was refused, for the service to log and to answer in its own words. */
    public static final class RefusedException extends RuntimeException {

        private RefusedException(String reason) {
            super(reason);
        }
    }

    /**
     * What the model of the request {@code principal} assumes a role with finds wrong with {@code value} as the member
     * its own {@code member} is passed into; empty for nothing, or for a member it does not pass.
     */
    public static List<String> passedViolations(String principal, String member, String value) {
        return IamAuthorizedActions.roleSession(principal)
                .filter(session -> session.assume().members().containsKey(member))
                .map(session -> StsRequestShapes.valueViolations(session.assume().operation(),
                        session.assume().members().get(member), value))
                .orElse(List.of());
    }

    /**
     * Opens the session {@code request} asks for, in the calling scope's account.
     *
     * @throws RefusedException when the assume would refuse it
     */
    public Session open(Request request) {
        IamAuthorizedActions.RoleSession session = IamAuthorizedActions.roleSession(request.servicePrincipal())
                .orElseThrow(() -> new RefusedException("the generated table gives " + request.servicePrincipal()
                        + " no session"));
        Map<String, String> tags = passableTags(session, request.principalTags());
        IamRole role = trustingRole(request, session, tags);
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
                request.sessionPolicy(), request.managedPolicyArns(), tags.isEmpty() ? List.of() : List.of(tags));
        if (assembled.tooLarge()) {
            throw new RefusedException("the session policies and tags make a token of " + assembled.bytes()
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
        iamService.recordSessionTags(accessKeyId, tags, List.of());
        if (request.sourceIdentity() != null) {
            carriedSourceIdentity(session, request.sourceIdentity()).ifPresent(
                    carried -> iamService.recordCarriedKeys(accessKeyId, Map.of(carried, request.sourceIdentity())));
        }
        return new Session(accessKeyId, secretAccessKey, sessionToken, expiration, roleArn, assumedRoleArn,
                assumedRoleId, assembled.utilization(), request.sourceIdentity());
    }

    /**
     * The tags the service sets that the session can carry: each held to the model's shape of a tag's key and value in
     * the assume's request, as the tag-on-create table names its tag list. One that breaks it is left out where the
     * guide says the service ignores it, and refuses the session otherwise.
     */
    private static Map<String, String> passableTags(IamAuthorizedActions.RoleSession session,
                                                    Map<String, String> tags) {
        Map<String, String> passable = new LinkedHashMap<>();
        List<IamConditionContextResolver.TagFields> fields =
                IamConditionContextResolver.tagFields(session.assume().action());
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            boolean holds = !fields.isEmpty() && fields.stream().allMatch(field -> StsRequestShapes.elementViolations(
                    session.assume().operation(), field.list(), field.key(), tag.getKey()).isEmpty()
                    && StsRequestShapes.elementViolations(session.assume().operation(), field.list(), field.value(),
                    tag.getValue()).isEmpty());
            if (holds) {
                passable.put(tag.getKey(), tag.getValue());
            } else if (!session.principalTags().unmatchedIgnored()) {
                throw new RefusedException("the principal tag " + tag.getKey() + " is no session tag");
            }
        }
        return passable;
    }

    /** The role, once its trust policy allows the service every trust action its guide names. */
    private IamRole trustingRole(Request request, IamAuthorizedActions.RoleSession session, Map<String, String> tags) {
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(request.roleArn(),
                () -> new RefusedException("the role is not named by an ARN"));
        Optional<IamRole> found = AwsArnShapes.roleName(arn)
                .flatMap(name -> iamService.findRole(arn.accountId(), name))
                .filter(role -> IamService.roleArnMatches(request.roleArn(), role));
        IamRole role = found.orElseThrow(() -> new RefusedException("the role does not exist"));

        ServiceCaller caller = new ServiceCaller(List.of(request.servicePrincipal()), null, request.sourceArn(),
                request.sourceAccount(), requestKeys(request, session, tags));
        for (String action : session.trustActions()) {
            if (!trustPolicyEvaluator.allowsServiceCompanion(action, role, caller)) {
                throw new RefusedException("its trust policy does not allow " + caller.description() + " " + action);
            }
        }
        return role;
    }

    /**
     * The keys the trust policy reads: those each member passed into the assume sets there, the source identity as the
     * guide's key, and each principal tag under the guide's prefix ("aws:PrincipalTag/x509Subject/CN").
     */
    private static Map<String, List<String>> requestKeys(Request request, IamAuthorizedActions.RoleSession session,
                                                         Map<String, String> tags) {
        Map<String, List<String>> keys = new HashMap<>();
        for (Map.Entry<String, String> passed : request.passed().entrySet()) {
            String member = session.assume().members().get(passed.getKey());
            if (member == null) {
                throw new IllegalArgumentException(request.servicePrincipal() + " passes no member "
                        + passed.getKey() + " into " + session.assume().action());
            }
            if (passed.getValue() != null) {
                keys.putAll(IamConditionContextResolver.withCarriedMember(Map.of(), session.assume().action(), member,
                        passed.getValue()));
            }
        }
        if (request.sourceIdentity() != null) {
            keys.put(session.sourceIdentity().key(), List.of(request.sourceIdentity()));
        }
        tags.forEach((key, value) -> keys.put(session.principalTags().prefix() + key, List.of(value)));
        return keys;
    }

    /**
     * The key the session's requests carry its source identity as: that of the companion of the assume whose member
     * sets the guide's key, as the request condition key table maps the member.
     */
    private static Optional<String> carriedSourceIdentity(IamAuthorizedActions.RoleSession session,
                                                          String sourceIdentity) {
        String action = session.assume().action();
        return IamAuthorizedActions.companions(action).stream()
                .filter(companion -> companion.member() != null && companion.carried() != null
                        && IamConditionContextResolver.withCarriedMember(Map.of(), action, companion.member(),
                        sourceIdentity).containsKey(session.sourceIdentity().key()))
                .map(IamAuthorizedActions.Companion::carried)
                .findFirst();
    }
}

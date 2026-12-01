package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.services.lambda.model.LambdaFunction;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.util.Optional;

/** Mints and revokes the IAM sessions used by Lambda execution environments. */
@ApplicationScoped
public class LambdaExecutionRoleCredentials {

    private static final String UPPER_ALPHANUMERIC = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String SECRET_CHARACTERS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

    /**
     * These values are what {@code IamEnforcementFilter} authorizes a caller against, so they are
     * minted from a CSPRNG rather than a predictable generator.
     */
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final IamService iamService;

    @Inject
    public LambdaExecutionRoleCredentials(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * Account that owns a function's execution-role session. Falls back to the function ARN because
     * a published version carries no {@code accountId}: {@code publishVersion} builds the snapshot
     * field by field and leaves it null, so keying off the field alone would hand every
     * version-qualified invoke the placeholder credentials and silently skip IAM enforcement while
     * {@code $LATEST} enforced it. Callers must resolve the account through here so the session is
     * unregistered under the account it was registered with.
     */
    public static String sessionAccountId(LambdaFunction function) {
        String accountId = function.getAccountId();
        if (accountId != null && !accountId.isBlank()) {
            return accountId;
        }
        return AwsArnUtils.accountOrDefault(function.getFunctionArn(), null);
    }

    /**
     * Mints a non-expiring session for a known execution role. Unknown or malformed roles retain
     * the existing container credential fallback rather than becoming an implicit deny-all caller.
     */
    public Optional<SessionCreds> forFunction(LambdaFunction function) {
        return forRole(function.getRole(), sessionAccountId(function), function.getFunctionName());
    }

    /** A session for {@code roleArn} assumed on behalf of {@code functionName} in {@code functionAccountId}. */
    public Optional<SessionCreds> forRole(String roleArn, String functionAccountId, String functionName) {
        return forRole(roleArn, functionAccountId, functionName, null);
    }

    /**
     * A session for {@code roleArn} assumed on behalf of {@code functionName} in {@code functionAccountId}, its
     * permissions scoped by the inline {@code sessionPolicy} as an assumed role's are by the one it is assumed with;
     * none where it is null.
     */
    public Optional<SessionCreds> forRole(String roleArn, String functionAccountId, String functionName,
                                          String sessionPolicy) {
        if (roleArn == null || roleArn.isBlank()
                || functionAccountId == null || functionAccountId.isBlank()) {
            return Optional.empty();
        }

        String roleName;
        try {
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
            if (!"iam".equals(parsed.service()) || !parsed.resource().startsWith("role/")) {
                return Optional.empty();
            }
            roleName = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        if (roleName.isBlank()) {
            return Optional.empty();
        }

        String roleAccountId = AwsArnUtils.accountOrDefault(roleArn, functionAccountId);
        Optional<IamRole> role = iamService.findRole(roleAccountId, roleName);
        if (role.isEmpty()) {
            return Optional.empty();
        }

        SessionCreds credentials = mint();
        String assumedRoleId = role.get().getRoleId() != null ? role.get().getRoleId() + ":" + functionName : null;
        iamService.registerLambdaExecutionRoleSession(
                functionAccountId, credentials.accessKeyId(), credentials.secretAccessKey(),
                credentials.sessionToken(), roleArn, functionName, assumedRoleId, sessionPolicy);
        return Optional.of(credentials);
    }

    /**
     * A session of {@code accountId}'s root that assumes no role, as GetSessionToken mints for the root, for a
     * workload that runs with IAM enforcement off and a role IAM does not hold. It acts as the account's fallback
     * credentials do, and its own access key tells its calls apart from every other caller of the account.
     * Revoked with {@link #unregister}.
     */
    public SessionCreds forAccount(String accountId) {
        SessionCreds credentials = mint();
        // The account id is a key IAM holds nowhere, so it names the account root as the session's issuer.
        RequestScopes.runAs(accountId, () -> iamService.registerIssuedSession(credentials.accessKeyId(),
                credentials.secretAccessKey(), credentials.sessionToken(), null, null, null, accountId, accountId));
        return credentials;
    }

    private static SessionCreds mint() {
        return new SessionCreds(
                "ASIA" + random(UPPER_ALPHANUMERIC, 16),
                random(SECRET_CHARACTERS, 40),
                random(SECRET_CHARACTERS, 200));
    }

    public void unregister(String accountId, String accessKeyId) {
        iamService.unregisterSession(accountId, accessKeyId);
    }

    private static String random(String characters, int length) {
        StringBuilder value = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            value.append(characters.charAt(SECURE_RANDOM.nextInt(characters.length())));
        }
        return value.toString();
    }
}

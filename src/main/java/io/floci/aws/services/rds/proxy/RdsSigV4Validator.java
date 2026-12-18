package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.URI;
import java.util.List;
import java.util.Optional;

/**
 * Validates RDS IAM auth tokens (SigV4 presigned URLs).
 * RDS tokens sign {@code host:port} in the canonical host header, unlike ElastiCache
 * which signs only the cluster hostname. The token format is:
 * {@code hostname:port/?Action=connect&DBUser=user&X-Amz-*=...}
 * The SigV4 signature verification itself lives in {@link SigV4RequestValidator}, shared
 * with {@code SigV4Validator} (ElastiCache); this class only handles the RDS-specific
 * token shape. Reused as-is by Redshift, whose IAM auth works identically.
 */
@ApplicationScoped
public class RdsSigV4Validator {

    private static final Logger LOG = Logger.getLogger(RdsSigV4Validator.class);

    private final IamService iamService;
    private final SigV4RequestValidator requestValidator;
    private final IamAuthTokenAuthorizer authorizer;

    @Inject
    public RdsSigV4Validator(IamService iamService, IamAuthTokenAuthorizer authorizer) {
        this.iamService = iamService;
        this.requestValidator = new SigV4RequestValidator(iamService);
        this.authorizer = authorizer;
    }

    /**
     * Validates an RDS IAM auth token.
     * The token is a presigned URL without the scheme, e.g.:
     * {@code hostname:port/?Action=connect&DBUser=admin&X-Amz-Signature=...}
     *
     * @param token the presigned URL token
     * @param clientUsername the username from the client's startup or handshake message;
     *                       must match the {@code DBUser} in the token
     * @param binding what the proxy the token arrived at publishes; a token without one is
     *                refused, since there is nothing to check it against
     * @return true if the token signature is valid, by a key of the database's account, the DBUser
     *         matches, the token is not expired, it names the bound endpoint when the binding
     *         requires that, and with IAM enforcement on its principal is allowed
     *         {@code rds-db:connect} on the DBUser
     */
    public boolean validate(String token, String clientUsername, RdsProxyBinding binding) {
        if (binding == null) {
            LOG.warn("Refusing an RDS IAM token that arrived without a proxy binding to validate it against");
            return false;
        }
        try {
            URI uri = URI.create("http://" + token);
            String host = uri.getHost();
            int port = uri.getPort();
            String rawQuery = uri.getRawQuery();

            if (host == null || rawQuery == null) {
                LOG.debugv("RDS IAM token missing host or query string");
                return false;
            }

            // RDS tokens sign host:port in the canonical host header
            String authority = (port > 0) ? host + ":" + port : host;

            String[] credential = credentialScope(rawQuery);
            if (credential == null) {
                LOG.debugv("RDS IAM token missing its credential scope");
                return false;
            }
            if (binding.tokensBoundToEndpoint() && (!binding.acceptsHost(host)
                    || binding.publishedPort() != port
                    || !binding.region().equals(credential[2])
                    || !"rds-db".equals(credential[3]))) {
                return false;
            }

            if (!requestValidator.validate(rawQuery, authority, "DBUser", true, clientUsername, "RDS IAM token",
                    binding.accountId())) {
                return false;
            }
            return isAllowedToConnect(rawQuery, credential[0], clientUsername, binding);
        } catch (Exception e) {
            // Only the class: a URI parser's message quotes the whole token, security token and signature included.
            LOG.debugv("RDS IAM token validation error: {0}", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * The check AWS runs after the token signature is verified: the token's principal must be allowed to connect as
     * {@code dbUser} to the bound database, the shared check of an IAM authentication token ({@link
     * IamAuthTokenAuthorizer}) with the action the RDS guide names ("Specify rds-db:connect to allow connections to the
     * DB instance") on the database user's ARN. A refusal is logged in RDS's words, with the reason the check gives:
     * a service control policy, a permissions boundary or a session policy refuses it as the caller's own policy does.
     */
    private boolean isAllowedToConnect(String rawQuery, String accessKeyId, String dbUser, RdsProxyBinding binding) {
        String resource = AwsArnUtils.Arn.of("rds-db", binding.region(), binding.accountId(),
                "dbuser:" + binding.resourceId() + "/" + dbUser).toString();
        Optional<String> refusal = authorizer.refusal(rawQuery, dbUser, List.of(resource), null);
        if (refusal.isPresent()) {
            LOG.warnv("Failed to authorize the connection request for user {0} because the IAM policy "
                            + "assumed by the caller ''{1}'' is not authorized to perform {2} on {3}: {4}",
                    SigV4RequestValidator.sanitizeForLog(dbUser),
                    iamService.resolveCallerArn(accessKeyId).orElse(SigV4RequestValidator.sanitizeForLog(accessKeyId)),
                    IamAuthorizedActions.authTokenAction("rds-db", dbUser),
                    SigV4RequestValidator.sanitizeForLog(resource), SigV4RequestValidator.sanitizeForLog(refusal.get()));
            return false;
        }
        return true;
    }

    /**
     * The {@code X-Amz-Credential} scope split into its parts
     * ({@code accessKeyId/date/region/service/aws4_request}), or {@code null} if absent or malformed.
     * Read as the signature check reads it, so the key authorized is the key that signed.
     */
    private static String[] credentialScope(String rawQuery) {
        String credential = SigV4RequestValidator.queryParameter(rawQuery, "X-Amz-Credential");
        if (credential == null) {
            return null;
        }
        String[] parts = credential.split("/");
        return parts.length >= 5 ? parts : null;
    }
}

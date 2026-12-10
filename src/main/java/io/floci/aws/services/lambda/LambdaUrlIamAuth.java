package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SessionTokenCheck;
import io.floci.aws.core.common.auth.SigV4Canonicalization;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4SignedRequest;
import io.floci.aws.core.common.auth.SigV4SignedRequest.Freshness;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_ACCESS_KEY_ID;
import static io.floci.aws.core.common.auth.SigV4RequestValidator.LEGACY_SECRET_KEY;

/**
 * Authenticates a request to a Function URL whose {@code AuthType} is {@code AWS_IAM}: a SigV4
 * signature for the service {@code lambda} in the function's region, made with a key Floci issued.
 * The caller it identifies becomes {@code requestContext.authorizer.iam} of the event, as on AWS.
 *
 * <p>Whether the caller may invoke the URL ({@code lambda:InvokeFunctionUrl}) is not evaluated.
 */
@ApplicationScoped
public class LambdaUrlIamAuth {

    private static final Logger LOG = Logger.getLogger(LambdaUrlIamAuth.class);
    private static final String SERVICE = "lambda";

    /** The caller as the Function URL event reports it. */
    public record Identity(String accessKey, String accountId, String userArn, String userId) {
    }

    private final IamService iamService;

    @Inject
    public LambdaUrlIamAuth(IamService iamService) {
        this.iamService = iamService;
    }

    /**
     * The caller who signed the request, or empty when the request is unsigned or the signature
     * does not hold. {@code rawPath} is the path the client signed, {@code rawQuery} may be null.
     */
    public Optional<Identity> authenticate(String method, String rawPath, String rawQuery, HttpHeaders headers,
                                           byte[] body, String region, String functionAccountId) {
        String authorization = headers.getHeaderString("Authorization");
        SigV4SignedRequest signed = authorization == null ? null
                : SigV4SignedRequest.fromHeader(authorization, headers.getHeaderString("X-Amz-Date"));
        if (signed == null) {
            return Optional.empty();
        }
        CredentialScope scope = CredentialScope.parse(signed.credential());
        if (scope == null || !SERVICE.equals(scope.service()) || !region.equals(scope.region())
                || !signed.amzDate().startsWith(scope.date())
                || !SigV4RequestValidator.containsHeader(signed.signedHeaders(), "host")
                || signed.freshness(Instant.now()) != Freshness.FRESH) {
            return Optional.empty();
        }
        String secretKey = secretKey(scope.accessKeyId(), headers.getHeaderString("X-Amz-Security-Token"));
        if (secretKey == null) {
            LOG.debugv("A Function URL request names an unknown access key {0}",
                    SigV4RequestValidator.sanitizeForLog(scope.accessKeyId()));
            return Optional.empty();
        }
        boolean matches;
        try {
            String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                    name -> String.join(",", values(headers, name)));
            String canonicalQuery = SigV4Canonicalization.canonicalQueryString(rawQuery == null ? "" : rawQuery, false);
            String payloadHash = SigV4Canonicalization.payloadHash(
                    headers.getHeaderString("X-Amz-Content-SHA256"), signed.signedHeaders(), body, false);
            matches = SigV4Canonicalization.signatureMatches(method, rawPath, canonicalQuery, canonicalHeaders,
                    signed.signedHeaders(), payloadHash, signed.amzDate(), scope, secretKey, signed.signature());
        } catch (IllegalArgumentException e) {
            LOG.debugv("A Function URL request has a query that does not decode: {0}", e.getMessage());
            return Optional.empty();
        } catch (Exception e) {
            throw new IllegalStateException("Could not compute a SigV4 signature", e);
        }
        return matches ? Optional.of(identity(scope.accessKeyId(), functionAccountId, region)) : Optional.empty();
    }

    private static List<String> values(HttpHeaders headers, String name) {
        List<String> values = headers.getRequestHeader(name);
        return values == null ? List.of() : values;
    }

    /** The secret of a key Floci issued, when the session token fits it. The local {@code test} key signs with {@code test}. */
    private String secretKey(String accessKeyId, String sessionToken) {
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return LEGACY_SECRET_KEY;
        }
        if (SessionTokenCheck.of(iamService, accessKeyId, sessionToken) != SessionTokenCheck.VALID) {
            return null;
        }
        return iamService.findSecretKeyInAnyAccount(accessKeyId, sessionToken)
                .map(OwnedSecretKey::secretAccessKey)
                .orElse(null);
    }

    /** The IAM user, the assumed-role session, or for the local {@code test} key the account root. */
    private Identity identity(String accessKeyId, String functionAccountId, String region) {
        String partition = AwsRegions.partitionFor(region);
        if (LEGACY_ACCESS_KEY_ID.equals(accessKeyId)) {
            return new Identity(accessKeyId, functionAccountId,
                    Arn.global(partition, "iam", functionAccountId, "root").toString(), functionAccountId);
        }
        String account = iamService.resolveAccountId(accessKeyId).orElse(functionAccountId);
        Optional<CallerArns> arns = iamService.resolveCallerArns(accessKeyId);
        String userArn = arns.map(CallerArns::callerArn).orElseGet(() -> Arn.global(partition, "iam", account, "root").toString());
        String userId = arns.map(CallerArns::userId).orElse(account);
        return new Identity(accessKeyId, account, userArn, userId);
    }
}

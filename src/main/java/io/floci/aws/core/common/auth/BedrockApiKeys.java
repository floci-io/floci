package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

/**
 * Amazon Bedrock API keys, the bearer tokens a caller sends in the {@code Authorization} header in place of a SigV4
 * signature, read as the credential they stand for. The Amazon Bedrock guide gives two kinds:
 *
 * <ul>
 *   <li>A short-term key, which "Inherits permissions from the IAM principal used to generate it", and which "You
 *   can use [...] only in the AWS Region where you generated it". AWS's token generators (Python, Java and
 *   JavaScript alike) build one by presigning a {@code POST} to {@code https://bedrock.amazonaws.com/} with
 *   {@code Action=CallWithBearerToken} for the {@code bedrock} service, for at most 12 hours, then appending
 *   {@code &Version=1} outside the signature, base64-encoding the URL without its scheme, and prefixing
 *   {@code bedrock-api-key-}. Its signature is verified with the secret of the key it names, which it then acts as,
 *   in the Region its credential scope names.</li>
 *   <li>A long-term key, the secret of a service-specific credential for {@code bedrock.amazonaws.com}
 *   ({@code CreateServiceSpecificCredential}), which acts as the IAM user the credential belongs to.</li>
 * </ul>
 *
 * <p>Either is verified whether or not Floci checks signatures, as the other tokens that stand for a credential (an
 * EKS token, an RDS or ElastiCache IAM authentication token) are: the token is the credential, with no signature
 * around it to check instead.
 */
@ApplicationScoped
public class BedrockApiKeys {

    /** The property a request whose bearer token is a usable API key carries it under, an {@link ApiKey}. */
    public static final String PROPERTY = "floci.bedrock.apiKey";
    /**
     * The service a short-term key is signed for, which a request made with either kind of key is authorized as
     * signed for, as Bedrock's and Bedrock Runtime's own clients sign.
     */
    public static final String SIGNING_NAME = "bedrock";

    private static final String SHORT_TERM_PREFIX = "bedrock-api-key-";
    /** The host a short-term key is signed for, which every AWS token generator signs whatever the Region. */
    private static final String TOKEN_HOST = "bedrock.amazonaws.com"; // partition-literal: fixed by AWS's token format
    private static final String TOKEN_URL_PREFIX = TOKEN_HOST + "/?";
    private static final String TOKEN_VERSION = "&Version=1";
    private static final SigV4RequestValidator.PresignedRequest SHORT_TERM_TOKEN =
            new SigV4RequestValidator.PresignedRequest("POST", TOKEN_HOST, "CallWithBearerToken",
                    SIGNING_NAME, Duration.ofHours(12));
    /** The service a long-term key is a service-specific credential for. */
    private static final String LONG_TERM_SERVICE = ServicePrincipals.of(SIGNING_NAME);

    /**
     * The credential an API key stands for: the id of the key it acts as, an access key id for a short-term key and
     * the service-specific credential's id for a long-term one ({@link IamService#findApiKey}); the session token a
     * short-term key signed with a temporary key carries; the {@code X-Amz-Credential} a short-term key was signed
     * with, which names its Region; the account holding a long-term key, or the long-term access key that signed a
     * short-term one; and which kind of key it is.
     */
    public record ApiKey(String accessKeyId, String sessionToken, String credential, String keyAccountId,
                         boolean shortTerm) {
    }

    private final IamService iamService;
    private final SigV4RequestValidator validator;

    @Inject
    public BedrockApiKeys(IamService iamService) {
        this.iamService = iamService;
        this.validator = new SigV4RequestValidator(iamService);
    }

    /**
     * The usable API key {@code authorization} carries as a bearer token: a short-term key whose signature its key's
     * secret verifies and that has not expired, or the secret of an active, unexpired long-term key; empty for any
     * other token, and for a header that carries none.
     */
    public Optional<ApiKey> resolve(String authorization) {
        String token = BearerTokens.token(authorization);
        if (token.isEmpty()) {
            return Optional.empty();
        }
        if (token.startsWith(SHORT_TERM_PREFIX)) {
            return shortTerm(token.substring(SHORT_TERM_PREFIX.length()));
        }
        return iamService.findApiKey(LONG_TERM_SERVICE, token)
                .map(key -> new ApiKey(key.credentialId(), null, null, key.accountId(), false));
    }

    private Optional<ApiKey> shortTerm(String encoded) {
        String url;
        try {
            url = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException notBase64) {
            return Optional.empty();
        }
        if (!url.startsWith(TOKEN_URL_PREFIX)) {
            return Optional.empty();
        }
        String query = url.substring(TOKEN_URL_PREFIX.length());
        if (query.endsWith(TOKEN_VERSION)) {
            query = query.substring(0, query.length() - TOKEN_VERSION.length());
        }
        return validator.verifyFromAnyAccount(query, SHORT_TERM_TOKEN, "Bedrock API key")
                .map(signed -> new ApiKey(signed.accessKeyId(), signed.sessionToken(), signed.credential(),
                        signed.keyAccountId(), true));
    }
}

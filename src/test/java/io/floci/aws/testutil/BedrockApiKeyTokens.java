package io.floci.aws.testutil;

import software.amazon.awssdk.http.SdkHttpFullRequest;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

/**
 * Short-term Amazon Bedrock API keys built exactly as AWS's Java token generator
 * ({@code aws-bedrock-token-generator-java}, {@code BedrockTokenGenerator.getToken}) builds one: a {@code POST} to
 * {@code https://bedrock.amazonaws.com/} with {@code Action=CallWithBearerToken}, presigned with the SDK's own signer
 * for the {@code bedrock} service, then {@code &Version=1} appended outside the signature, the URL base64-encoded
 * without its scheme, and {@code bedrock-api-key-} prefixed.
 */
public final class BedrockApiKeyTokens {

    public static final String PREFIX = "bedrock-api-key-";

    private BedrockApiKeyTokens() {
    }

    /** A key signed with {@code credentials} in {@code region}, valid for {@code expiry} from {@code signedAt}. */
    public static String shortTermKey(AwsCredentialsIdentity credentials, String region, Duration expiry,
                                      Instant signedAt) {
        SdkHttpFullRequest request = SdkHttpFullRequest.builder()
                .method(SdkHttpMethod.POST)
                .protocol("https")
                .host("bedrock.amazonaws.com")
                .encodedPath("/")
                .appendHeader("host", "bedrock.amazonaws.com")
                .putRawQueryParameter("Action", "CallWithBearerToken")
                .build();
        SdkHttpRequest signed = AwsV4HttpSigner.create().sign(sign -> sign
                .identity(credentials)
                .request(request)
                .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME, "bedrock")
                .putProperty(AwsV4HttpSigner.REGION_NAME, region)
                .putProperty(AwsV4HttpSigner.AUTH_LOCATION, AwsV4FamilyHttpSigner.AuthLocation.QUERY_STRING)
                .putProperty(AwsV4HttpSigner.EXPIRATION_DURATION, expiry)
                .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(signedAt, ZoneOffset.UTC))).request();
        return encode(signed.getUri().toString().substring("https://".length()) + "&Version=1");
    }

    /** A key signed now with {@code credentials} in {@code region}, valid for 12 hours, the generator's default. */
    public static String shortTermKey(AwsCredentialsIdentity credentials, String region) {
        return shortTermKey(credentials, region, Duration.ofHours(12), Instant.now());
    }

    /** The key a token URL makes, without its scheme. */
    public static String encode(String url) {
        return PREFIX + Base64.getEncoder().encodeToString(url.getBytes(StandardCharsets.UTF_8));
    }

    /** The token URL a key carries. */
    public static String decode(String key) {
        return new String(Base64.getDecoder().decode(key.substring(PREFIX.length())), StandardCharsets.UTF_8);
    }
}

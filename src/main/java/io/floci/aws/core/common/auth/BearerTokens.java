package io.floci.aws.core.common.auth;

/** Bearer tokens in an {@code Authorization} header, the {@code Bearer} scheme of RFC 6750. */
public final class BearerTokens {

    private static final String SCHEME = "Bearer ";

    private BearerTokens() {
    }

    /** Whether {@code authorization} carries a bearer token, its scheme {@code Bearer} in any case. */
    public static boolean isBearerToken(String authorization) {
        return authorization != null && authorization.regionMatches(true, 0, SCHEME, 0, SCHEME.length());
    }

    /** The token {@code authorization} carries, trimmed; empty when it carries no bearer token. */
    public static String token(String authorization) {
        return isBearerToken(authorization) ? authorization.substring(SCHEME.length()).trim() : "";
    }
}

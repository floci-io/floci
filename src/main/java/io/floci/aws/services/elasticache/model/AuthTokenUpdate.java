package io.floci.aws.services.elasticache.model;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Pattern;

/**
 * How a {@code ModifyReplicationGroup} changes the AUTH token; {@code token} is the new one, null where there is none.
 * "The ROTATE strategy adds an additional AUTH token to the server while retaining the previous token. The SET strategy
 * updates the server to support just a single AUTH token."
 * (https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth.html#auth-modifyng-token)
 */
public record AuthTokenUpdate(Strategy strategy, String token) {

    public enum Strategy { NONE, ROTATE, SET, DELETE }

    public static final AuthTokenUpdate NONE = new AuthTokenUpdate(Strategy.NONE, null);
    public static final AuthTokenUpdate DELETE = new AuthTokenUpdate(Strategy.DELETE, null);

    /** 16 to 128 printable ASCII characters, but none of {@code /}, {@code "}, {@code @} and {@code %}. */
    private static final Pattern TOKEN = Pattern.compile("[ -~&&[^/\"@%]]{16,128}");

    /** The change {@code AuthToken} and {@code AuthTokenUpdateStrategy} of a request ask for, ROTATE by default. */
    public static AuthTokenUpdate of(String token, String strategy) {
        if (token == null && strategy == null) {
            return NONE;
        }
        if ("DELETE".equals(strategy)) {
            return DELETE;
        }
        if (strategy != null && !"ROTATE".equals(strategy) && !"SET".equals(strategy)) {
            throw new AwsException("InvalidParameterValue",
                    "AuthTokenUpdateStrategy must be ROTATE, SET or DELETE.", 400);
        }
        if (token == null) {
            throw new AwsException("InvalidParameterCombination",
                    "AuthTokenUpdateStrategy " + strategy + " must be specified with an AuthToken.", 400);
        }
        if (!TOKEN.matcher(token).matches()) {
            throw new AwsException("InvalidParameterValue", "Invalid AuthToken provided.", 400);
        }
        return new AuthTokenUpdate(strategy == null ? Strategy.ROTATE : Strategy.valueOf(strategy), token);
    }

    /** Whether the request names the token the group is to take. */
    public boolean givesToken() {
        return token != null;
    }
}

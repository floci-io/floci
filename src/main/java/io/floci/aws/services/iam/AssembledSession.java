package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryResponse;
import jakarta.ws.rs.core.Response;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

/**
 * What a request's session token comes to, and what that costs against the limit it is held
 * to.
 *
 * <p>AWS "serializes and compresses your session policies and tags when assembling the token",
 * refuses a token that will not fit with {@code PackedPolicyTooLarge} 400, whose "error
 * message reports the session token size and the maximum allowed size, both in bytes", and
 * reports what a session that does fit consumed: {@code SessionTokenUtilization} is "the
 * percentage of the 4,096-byte limit consumed", and {@code PackedPolicySize} "now reports the
 * same value as SessionTokenUtilization", kept "for backward compatibility" where the API
 * reference calls it deprecated. This emulator refused nothing and published that member as a
 * flat zero on every session, so a caller could neither see what its session cost nor be told
 * it was over.
 *
 * <p>The measure is this emulator's own: the token it will mint for the request, whose length
 * {@code MinimumSessionTokenSize} can ask to be raised, plus the state the request asks to
 * carry into it, in UTF-8 bytes. AWS's assembly is unpublished and its size does not read off
 * the input in either direction, since "compression results vary based on the actual content,
 * not just its length" and "two sets of tags with identical character counts can produce
 * different token sizes", while the one size recorded here ran larger than the bytes going in,
 * 26092 for a request carrying about 19000. So this number will differ from AWS's, and
 * {@code docs/services/iam.md} records the figure that was recorded so a later one can
 * calibrate the reading.
 */
record AssembledSession(int bytes) {

    /**
     * The one limit AWS enforces on a session token, which its refusal names as well. AWS "has
     * replaced the packed policy size and the overall session token size limits with a single
     * token size limit of 4,096 bytes": "the assembled session token must fit within 4,096 bytes",
     * and "the separate packed policy limit, which made failures hard to predict, has been
     * removed". The figure is read from the generated STS shapes, where it is the most a request can
     * ask of {@code MinimumSessionTokenSize}.
     */
    static final int LIMIT = StsRequestShapes.sessionTokenLimit();

    /**
     * The session of a token of {@code tokenLength} characters carrying {@code policy}, null for none, the managed
     * policies {@code policyArns} name and each map of {@code tags}.
     */
    static AssembledSession of(int tokenLength, String policy, List<String> policyArns,
                               List<Map<String, String>> tags) {
        StringBuilder state = new StringBuilder();
        if (policy != null) {
            state.append(policy);
        }
        policyArns.forEach(state::append);
        tags.forEach(set -> set.forEach((key, value) -> state.append(key).append(value)));
        return new AssembledSession(tokenLength + state.toString().getBytes(StandardCharsets.UTF_8).length);
    }

    boolean tooLarge() {
        return bytes > LIMIT;
    }

    /**
     * The member's own unit, truncated as AWS's own published pairs report it: session tokens
     * of 1428, 1105 and 856 bytes are published as 34, 26 and 20, and the one pair recorded
     * here reports 2532 bytes as 61.
     */
    int utilization() {
        return bytes * 100 / LIMIT;
    }

    Response refusal() {
        return AwsQueryResponse.error("PackedPolicyTooLarge",
                "Serialized token too large for session. Token size of " + bytes
                        + " bytes exceeds the maximum allowed limit of "
                        + LIMIT + " bytes.", AwsNamespaces.STS, 400);
    }
}

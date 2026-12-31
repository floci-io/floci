package io.floci.aws.services.s3;

import jakarta.enterprise.context.ApplicationScoped;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Marks a presigned request that a CloudFront distribution relays to its S3 origin. The relay sends it to Floci's
 * own listener under the origin's host, {@code <bucket>.s3.<region>.amazonaws.com}, which is the host a client of
 * AWS signs for. A client of Floci signs for Floci's host for the same bucket instead, with the port it reaches
 * Floci on, so S3 also verifies a marked request against those, with the listener's port and the viewer's. The marker is a secret drawn when Floci starts, so no viewer can send it.
 */
@ApplicationScoped
public class S3PresignRelay {

    public static final String HEADER = "X-Floci-S3-Presign-Relay";

    /** The port the viewer reached the distribution on, sent with {@link #HEADER} and read only beside it. */
    public static final String VIEWER_PORT_HEADER = "X-Floci-S3-Presign-Relay-Viewer-Port";

    private final String token;

    public S3PresignRelay() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.token = HexFormat.of().formatHex(bytes);
    }

    /** The value the relay sends in {@link #HEADER}. */
    public String token() {
        return token;
    }

    /** Whether {@code headerValue} is this process's relay marker. */
    boolean marks(String headerValue) {
        return headerValue != null && MessageDigest.isEqual(
                token.getBytes(StandardCharsets.UTF_8), headerValue.getBytes(StandardCharsets.UTF_8));
    }
}

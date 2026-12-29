package io.floci.aws.core.common;

import java.nio.charset.StandardCharsets;

/** The {@code X-Hub-Signature-256} header of what GitHub delivers to a webhook. */
public final class GitHubSignature {

    private static final String PREFIX = "sha256=";

    private GitHubSignature() {
    }

    /** Whether {@code header} is the signature of {@code body} with the webhook's secret. */
    public static boolean verifies(String header, String secret, String body) {
        return header != null && header.startsWith(PREFIX)
                && new LinkSigner(secret.getBytes(StandardCharsets.UTF_8))
                        .verifies(header.substring(PREFIX.length()), body);
    }
}

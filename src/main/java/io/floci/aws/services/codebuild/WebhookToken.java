package io.floci.aws.services.codebuild;

import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Optional;

/** The {@code t} parameter of a payload URL: the project the deliveries are for, and a value only its URL holds. */
record WebhookToken(String account, String region, String projectName, String nonce) {

    private static final int RANDOM_BYTES = 32;

    /** Creates the generator in the factory method so that a native image holds no seeded one. */
    static WebhookToken create(String account, String region, String projectName) {
        return new WebhookToken(account, region, projectName, randomHex());
    }

    static String randomHex() {
        byte[] bytes = new byte[RANDOM_BYTES];
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    static Optional<WebhookToken> decode(String text) {
        if (text == null) {
            return Optional.empty();
        }
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8).split("/", -1);
            return parts.length == 4 ? Optional.of(new WebhookToken(parts[0], parts[1], parts[2], parts[3]))
                    : Optional.empty();
        } catch (IllegalArgumentException ignored) {
            // Not Base64, so no URL of a webhook holds it.
            return Optional.empty();
        }
    }

    String encode() {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(
                String.join("/", account, region, projectName, nonce).getBytes(StandardCharsets.UTF_8));
    }
}

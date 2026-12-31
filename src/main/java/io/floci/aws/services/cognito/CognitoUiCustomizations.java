package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.UiCustomization;
import io.floci.aws.services.cognito.model.UserPool;
import io.floci.aws.services.cognito.model.UserPoolClient;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Optional;

/**
 * Classic hosted UI branding: the CSS and logo of a user pool ({@code ClientId} {@code ALL}, or none) and of single
 * app clients. A client without branding of its own takes the user pool's.
 */
final class CognitoUiCustomizations {

    /** The {@code ClientId} that names the user pool's own branding. */
    static final String ALL_CLIENTS = "ALL";
    /** AWS's recorded limit: a logo of exactly 100 KiB is stored, and one byte more is refused. */
    private static final int MAX_IMAGE_BYTES = 100 * 1024;
    private static final DateTimeFormatter VERSION = DateTimeFormatter.ofPattern("yyyyMMddHHmmss")
            .withZone(ZoneOffset.UTC);

    private final CognitoService service;
    private final Clock clock;

    CognitoUiCustomizations(CognitoService service, Clock clock) {
        this.service = service;
        this.clock = clock;
    }

    /** A customization with the {@code ClientId} it was set for. */
    record Applied(String clientId, UiCustomization customization) {
    }

    /** A stored logo: its bytes and the media type its first bytes show. */
    record Logo(byte[] bytes, String mediaType) {
    }

    /** Replaces the branding whole: AWS does not set the CSS and the logo apart from each other. */
    Applied set(JsonNode request) {
        CognitoRequestShapes.check("SetUICustomization", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        requireTarget(poolId, clientId);
        String css = emptyToNull(JsonNodes.asText(request.path("CSS"), null));
        String image = image(request.path("ImageFile"));
        if (ALL_CLIENTS.equals(clientId)) {
            return service.changeUserPool(poolId, pool -> {
                UiCustomization set = replacing(pool.getUiCustomization(), css, image);
                pool.setUiCustomization(set);
                return new Applied(ALL_CLIENTS, set);
            });
        }
        return service.changeUserPoolClient(poolId, clientId, client -> {
            UiCustomization set = replacing(client.getUiCustomization(), css, image);
            client.setUiCustomization(set);
            return new Applied(clientId, set);
        });
    }

    /** The branding in effect for the request's client or user pool, empty when none was ever set. */
    Optional<Applied> get(JsonNode request) {
        CognitoRequestShapes.check("GetUICustomization", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), ALL_CLIENTS);
        requireTarget(poolId, clientId);
        UserPool pool = service.describeUserPool(poolId);
        return ALL_CLIENTS.equals(clientId)
                ? Optional.ofNullable(pool.getUiCustomization()).map(own -> new Applied(ALL_CLIENTS, own))
                : inEffect(pool, service.describeUserPoolClient(poolId, clientId));
    }

    /** The client's own branding, or the user pool's when the client has none to apply. */
    static Optional<Applied> inEffect(UserPool pool, UserPoolClient client) {
        UiCustomization own = client.getUiCustomization();
        UiCustomization shared = pool.getUiCustomization();
        if (shared != null && shared.brands() && (own == null || !own.brands())) {
            return Optional.of(new Applied(ALL_CLIENTS, shared));
        }
        return Optional.ofNullable(own).map(customization -> new Applied(client.getClientId(), customization));
    }

    /** The logo at the {@code ImageUrl} of {@code version}, empty once another customization replaced it. */
    Optional<Logo> logo(String poolId, String clientId, String version) {
        UiCustomization stored = ALL_CLIENTS.equals(clientId)
                ? service.describeUserPool(poolId).getUiCustomization()
                : service.describeUserPoolClient(poolId, clientId).getUiCustomization();
        if (stored == null || stored.image() == null || !stored.cssVersion().equals(version)) {
            return Optional.empty();
        }
        byte[] bytes = Base64.getDecoder().decode(stored.image());
        return Optional.of(new Logo(bytes, mediaType(bytes)));
    }

    /** PNG or JPEG, the formats the developer guide takes; anything else is served as bytes no browser renders. */
    private static String mediaType(byte[] bytes) {
        if (startsWith(bytes, 0x89, 'P', 'N', 'G')) {
            return "image/png";
        }
        return startsWith(bytes, 0xFF, 0xD8, 0xFF) ? "image/jpeg" : "application/octet-stream";
    }

    private static boolean startsWith(byte[] bytes, int... signature) {
        if (bytes.length < signature.length) {
            return false;
        }
        for (int i = 0; i < signature.length; i++) {
            if ((bytes[i] & 0xFF) != signature[i]) {
                return false;
            }
        }
        return true;
    }

    private void requireTarget(String poolId, String clientId) {
        service.describeUserPool(poolId);
        if (!ALL_CLIENTS.equals(clientId)) {
            service.describeUserPoolClient(poolId, clientId);
        }
        if (service.domainsOf(poolId).isEmpty()) {
            throw new AwsException("InvalidParameterException",
                    "There has to be an existing domain associated with this user pool", 400);
        }
    }

    private UiCustomization replacing(UiCustomization stored, String css, String image) {
        Instant now = clock.instant();
        long seconds = now.getEpochSecond();
        return new UiCustomization(css, image, version(stored, now),
                stored == null ? seconds : stored.creationDate(), seconds);
    }

    /**
     * The time of the change, as AWS's versions read, or the second after the stored version when that is not over
     * yet: the version is part of the logo's URL, and a replaced logo needs another one.
     */
    private static String version(UiCustomization stored, Instant now) {
        String version = VERSION.format(now);
        if (stored == null || stored.cssVersion().compareTo(version) < 0) {
            return version;
        }
        return VERSION.format(VERSION.parse(stored.cssVersion(), Instant::from).plusSeconds(1));
    }

    private static String image(JsonNode file) {
        String encoded = emptyToNull(JsonNodes.asText(file, null));
        if (encoded == null) {
            return null;
        }
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(encoded);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "ImageFile is not Base64-encoded data.", 400);
        }
        if (bytes.length > MAX_IMAGE_BYTES) {
            throw new AwsException("InvalidParameterException", "The image must be less than 100KB.", 400);
        }
        return encoded;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }
}

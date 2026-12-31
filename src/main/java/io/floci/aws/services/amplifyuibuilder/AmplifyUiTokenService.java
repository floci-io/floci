package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;

/**
 * UI Builder's {@code ExchangeCodeForToken} and {@code RefreshToken}, as Floci reads them: AWS says only that they are
 * for internal use. Their one provider is Figma, and their members are those of Figma's OAuth 2 token endpoints
 * (developers.figma.com/docs/rest-api/oauth-apps), so AWS is taken to pass the login of a Figma import on to Figma.
 * Floci calls no one: it makes the tokens up, and refreshes for the refresh tokens it gave out. Whoever finds what
 * AWS does can correct this.
 */
@ApplicationScoped
public class AmplifyUiTokenService implements Resettable {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    /** How long Figma's access tokens last. */
    private static final Duration LIFETIME = Duration.ofDays(90);

    /** The provider of each refresh token. Figma's can be used any number of times. */
    private final AccountAwareStorageBackend<String> refreshTokens;
    private final Clock clock;

    @Inject
    public AmplifyUiTokenService(StorageFactory storageFactory, Clock clock) {
        this(storageFactory.create(AmplifyUiBuilderService.SERVICE, "amplifyuibuilder-refresh-tokens.json",
                new TypeReference<Map<String, String>>() {}), clock);
    }

    AmplifyUiTokenService(AccountAwareStorageBackend<String> refreshTokens, Clock clock) {
        this.refreshTokens = refreshTokens;
        this.clock = clock;
    }

    public ObjectNode exchange(String provider, JsonNode body, String region) {
        AmplifyUiBuilderService.checked("ExchangeCodeForToken", "request", provider(provider), body);
        String refreshToken = newToken();
        refreshTokens.put(key(region, refreshToken), provider);
        return accessToken().put("refreshToken", refreshToken);
    }

    public ObjectNode refresh(String provider, JsonNode body, String region) {
        String token = AmplifyUiBuilderService.checked("RefreshToken", "refreshTokenBody", provider(provider), body)
                .path("token").stringValue();
        if (refreshTokens.get(key(region, token)).filter(provider::equals).isEmpty()) {
            throw AmplifyUiBuilderService.untyped(400, "The refresh token is not valid.");
        }
        return accessToken();
    }

    @Override
    public void clear() {
        refreshTokens.clear();
    }

    private static ObjectNode provider(String provider) {
        return MAPPER.createObjectNode().put("provider", provider);
    }

    /** A new access token. AWS documents {@code expiresIn} as the date and time it expires, not as a duration. */
    private ObjectNode accessToken() {
        return MAPPER.createObjectNode().put("accessToken", newToken())
                .put("expiresIn", clock.instant().plus(LIFETIME).getEpochSecond());
    }

    private static String newToken() {
        return "floci-" + UUID.randomUUID();
    }

    private static String key(String region, String token) {
        return region + "::" + token;
    }
}

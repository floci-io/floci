package io.floci.aws.services.amplifyuibuilder;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyUiTokenServiceTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String FIGMA = "figma";
    private static final String CODE = "{\"code\":\"abc\",\"redirectUri\":\"https://studio.example.com/figma\"}";

    private final MutableClock clock = new MutableClock();
    private final AmplifyUiTokenService service = new AmplifyUiTokenService(
            AccountAwareStorageBackend.inMemory("000000000000"), clock);

    @Test
    void aRefreshTokenGetsANewAccessTokenEachTime() {
        JsonNode exchanged = service.exchange(FIGMA, json(CODE), REGION);
        long expiresAt = clock.instant().plus(Duration.ofDays(90)).getEpochSecond();
        assertEquals(expiresAt, exchanged.path("expiresIn").longValue());

        clock.advance(Duration.ofSeconds(5));
        JsonNode refreshed = refresh(exchanged.path("refreshToken").stringValue(), REGION);

        assertEquals(expiresAt + 5, refreshed.path("expiresIn").longValue());
        assertTrue(refreshed.path("refreshToken").isMissingNode());
        assertNotEquals(exchanged.path("accessToken"), refreshed.path("accessToken"));
        assertNotEquals(refreshed.path("accessToken"),
                refresh(exchanged.path("refreshToken").stringValue(), REGION).path("accessToken"));
    }

    @Test
    void onlyARefreshTokenThatFlociGaveOutInTheRegionIsTaken() {
        JsonNode exchanged = service.exchange(FIGMA, json(CODE), REGION);
        String token = exchanged.path("refreshToken").stringValue();

        refused("The refresh token is not valid.", () -> refresh("unknown", REGION));
        refused("The refresh token is not valid.", () -> refresh(exchanged.path("accessToken").stringValue(), REGION));
        refused("The refresh token is not valid.", () -> refresh(token, "eu-west-1"));
        service.clear();
        refused("The refresh token is not valid.", () -> refresh(token, REGION));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"code\":\"abc\"}", "{\"redirectUri\":\"https://studio.example.com/figma\"}"})
    void anExchangeNeedsACodeAndWhereItWasSent(String body) {
        refused("", () -> service.exchange(FIGMA, json(body), REGION));
    }

    @Test
    void figmaIsTheOnlyProvider() {
        refused("", () -> service.exchange("github", json(CODE), REGION));
        refused("", () -> service.refresh("github", json("{\"token\":\"abc\"}"), REGION));
    }

    private JsonNode refresh(String token, String region) {
        return service.refresh(FIGMA, MAPPER.createObjectNode().put("token", token), region);
    }

    private static void refused(String message, Runnable call) {
        AwsException refusal = assertThrows(AwsException.class, call::run);
        assertEquals(400, refusal.getHttpStatus());
        assertEquals(message, refusal.getMessage());
    }

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }
}

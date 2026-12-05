package io.floci.aws.services.iot;

import io.floci.aws.testing.ServicesOffSettingsProfile;
import io.floci.aws.testing.TcpListenerProbe;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(ServicesOffSettingsProfile.class)
class IotMqttLazyStartupIntegrationTest {

    private static final int PORT = ServicesOffSettingsProfile.MQTT_PORT;
    private static final InetSocketAddress LISTENER = new InetSocketAddress("127.0.0.1", PORT);

    @Inject
    IotMqttBrokerService mqttBrokerService;

    @BeforeEach
    @AfterEach
    void stopBroker() {
        mqttBrokerService.stop();
        MqttListenerWait.awaitClosed(PORT);
    }

    @Test
    void enabledMqttDoesNotListenUntilEndpointDiscovery() {
        assertFalse(TcpListenerProbe.accepts(LISTENER, 250), "MQTT already accepts connections on " + LISTENER);

        given()
        .when()
            .get("/endpoint")
        .then()
            .statusCode(200);

        assertTrue(TcpListenerProbe.accepts(LISTENER, 2_000), "expected MQTT to accept connections on " + LISTENER);
    }

    @Test
    void createThingStartsMqttWhenEnabled() {
        assertFalse(TcpListenerProbe.accepts(LISTENER, 250), "MQTT already accepts connections on " + LISTENER);

        given()
            .contentType("application/json")
            .body("{}")
        .when()
            .post("/things/phase-six-lazy-create")
        .then()
            .statusCode(200)
            .body("thingName", equalTo("phase-six-lazy-create"));

        assertTrue(TcpListenerProbe.accepts(LISTENER, 2_000), "expected MQTT to accept connections on " + LISTENER);
    }
}

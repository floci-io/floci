package io.floci.aws.services.iot;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.IotDataRequests;
import io.floci.aws.testing.IotMqttTlsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallback;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.eclipse.paho.mqttv5.client.IMqttToken;
import org.eclipse.paho.mqttv5.client.MqttClientException;
import org.eclipse.paho.mqttv5.client.MqttConnectionOptions;
import org.eclipse.paho.mqttv5.client.MqttDisconnectResponse;
import org.eclipse.paho.mqttv5.common.packet.MqttProperties;
import org.eclipse.paho.mqttv5.common.packet.UserProperty;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.iotdataplane.IotDataPlaneClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IotMqttTlsProfile.class)
class IotMqttEnabledIntegrationTest {

    static final int AWS_MAX_PAYLOAD = 128 * 1024;
    private static final String BROKER_URI = "tcp://127.0.0.1:" + IotMqttTlsProfile.PLAIN_PORT;
    private static final ObjectMapper OBJECT_MAPPER = JacksonConfig.jsonMapper();
    private static final String BUILDING_RULE_SQL = "SELECT *, topic() AS topic, clientid() AS cid "
            + "FROM '$aws/things/+/shadow/name/building/update/accepted' WHERE endswith(clientToken, 'inbound')";
    private static final String TKLOCAL_CONNECTED_SQL =
            "SELECT * FROM '$aws/events/presence/connected/+' WHERE startswith(clientId, 'tklocal-')";
    private static final String TKLOCAL_DISCONNECTED_SQL =
            "SELECT * FROM '$aws/events/presence/disconnected/+' WHERE startswith(clientId, 'tklocal-')";

    @Inject
    IotPublishEventRecorder eventRecorder;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void clearEvents() {
        eventRecorder.clear();
    }

    @Test
    void enabledMqttAcceptsConnect() throws Exception {
        try (MqttTestClient client = connectMqtt("phase6-connect")) {
            assertTrue(client.isConnected());
        }
    }

    @Test
    void enabledMqttAcceptsMqtt5Connect() throws Exception {
        try (Mqtt5TestClient client = connectMqtt5("phase6-connect-v5")) {
            assertTrue(client.isConnected());
        }
    }

    @Test
    void deleteConnectionClosesConnectedMqttClient() throws Exception {
        String clientId = "phase6-delete-" + System.nanoTime();

        try (MqttTestClient client = connectMqttClientId(clientId)) {
            given()
                .queryParam("cleanSession", true)
            .when()
                .delete("/connections/{clientId}", clientId)
            .then()
                .statusCode(200);

            awaitDisconnected(client::isConnected);
        }

        given()
        .when()
            .delete("/connections/{clientId}", clientId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void aSubscriberReceivesTheWillWhenADeviceDropsWithoutDisconnect() throws Exception {
        String clientId = uniqueClientId("lost");
        String topic = "devices/" + clientId + "/status";
        byte[] payload = json("offline");

        try (MqttTestClient subscriber = connectMqtt("will-sub")) {
            subscriber.subscribe(topic);
            MqttTestClient device = MqttTestClient.connect(clientId, topic, payload);
            device.closeWithoutDisconnect();

            subscriber.assertNextPublish(topic, payload);
        }
    }

    @Test
    void deleteConnectionDeliversTheWillUnlessPreventWillMessageIsTrue() throws Exception {
        String clientId = uniqueClientId("will");
        String topic = "devices/" + clientId + "/status";
        byte[] payload = json("offline");
        List<UserProperty> sent = List.of(new UserProperty("device", clientId));
        MqttProperties properties = new MqttProperties();
        properties.setUserProperties(sent);

        try (Mqtt5TestClient subscriber = connectMqtt5("will-sub");
             IotDataPlaneClient iotData = IotDataRequests.iotDataClient("test")) {
            subscriber.subscribe(topic, 1);
            try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, topic, payload, properties)) {
                iotData.deleteConnection(request -> request.clientId(clientId));
                awaitDisconnected(device::isConnected);
                MqttPublish received = subscriber.takePublish();
                assertEquals(topic, received.topic());
                assertArrayEquals(payload, received.payload());
                assertEquals(1, received.qos());
                assertEquals(sent, received.userProperties());
            }

            try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, topic, payload, properties)) {
                iotData.deleteConnection(request -> request.clientId(clientId).preventWillMessage(true));
                awaitDisconnected(device::isConnected);
                awaitSessionsEnded(clientId, 2);
                subscriber.publish(topic, json("after"));
                assertArrayEquals(json("after"), subscriber.takePublish().payload());
            }
        }
    }

    @Test
    void connectionApisReturnLiveMqttStateAndSendDirectMessage() throws Exception {
        String clientId = "phase6-connection-" + System.nanoTime();
        String topic = "phase6/direct/" + System.nanoTime();
        byte[] payload = "direct-payload".getBytes(StandardCharsets.UTF_8);

        try (MqttTestClient client = connectMqttClientId(clientId)) {
            client.subscribe(topic);

            given()
                .queryParam("includeSocketInformation", true)
            .when()
                .get("/connections/{clientId}", clientId)
            .then()
                .statusCode(200)
                .body("clientId", equalTo(clientId))
                .body("connected", equalTo(true))
                .body("cleanSession", equalTo(true))
                .body("sourceIp", equalTo("127.0.0.1"));

            given()
            .when()
                .get("/connections/{clientId}/subscriptions", clientId)
            .then()
                .statusCode(200)
                .body("subscriptions[0].topicFilter", equalTo(topic))
                .body("subscriptions[0].qos", equalTo(0));

            given()
                .queryParam("topic", topic)
                .body(payload)
            .when()
                .post("/connections/{clientId}/messages", clientId)
            .then()
                .statusCode(200)
                .body("message", equalTo("OK"));

            MqttPublish received = client.takePublish();
            assertEquals(topic, received.topic());
            assertArrayEquals(payload, received.payload());
        }

        given()
        .when()
            .get("/connections/{clientId}", clientId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void mqttPublishEmitsEventAndDeliversToSubscriber() throws Exception {
        String topic = "phase6/devices/one/events";
        byte[] payload = "hello-phase-six".getBytes(StandardCharsets.UTF_8);

        try (MqttTestClient subscriber = connectMqtt("phase6-sub")) {
            subscriber.subscribe(topic);

            try (MqttTestClient publisher = connectMqtt("phase6-pub")) {
                publisher.publish(topic, payload);
            }

            MqttPublish received = subscriber.takePublish();
            assertEquals(topic, received.topic());
            assertArrayEquals(payload, received.payload());
        }

        awaitPublishedEvent(topic, payload);
    }

    @Test
    void mqttQos1PublishIsAcknowledgedAndDelivered() throws Exception {
        String topic = "phase6/devices/qos1/events";
        byte[] payload = "hello-qos-one".getBytes(StandardCharsets.UTF_8);

        try (MqttTestClient subscriber = connectMqtt("phase6-qos1-sub")) {
            subscriber.subscribe(topic, 1);

            try (MqttTestClient publisher = connectMqtt("phase6-qos1-pub")) {
                publisher.publish(topic, payload, 1);
            }

            MqttPublish received = subscriber.takePublish();
            assertEquals(topic, received.topic());
            assertArrayEquals(payload, received.payload());
            assertEquals(1, received.qos(), "measured on AWS IoT: the lower of the publish and subscription QoS");
        }

        awaitPublishedEvent(topic, payload);
    }

    /** As documented for AWS IoT: one member of a shared subscription group gets each message. */
    @Test
    void sharedSubscriptionGroupGetsEachPublishOnceWhileAPlainSubscriberGetsEveryOne() throws Exception {
        String topic = "shared/" + uniqueClientId("group") + "/events";
        String sharedFilter = "$share/workers/" + topic;
        String markerTopic = topic + "/done";
        List<String> sent = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            sent.add(Integer.toString(i));
        }

        try (MqttTestClient first = connectMqtt("shared-first");
             MqttTestClient second = connectMqtt("shared-second");
             MqttTestClient plain = connectMqtt("shared-plain")) {
            for (MqttTestClient member : List.of(first, second)) {
                member.subscribe(sharedFilter);
                member.subscribe(markerTopic);
            }
            plain.subscribe(topic);

            try (MqttTestClient publisher = connectMqtt("shared-pub")) {
                for (String message : sent) {
                    publisher.publish(topic, json(message));
                }
                publisher.publish(markerTopic, json("done"));
            }

            for (String message : sent) {
                plain.assertNextPublish(topic, json(message));
            }
            // Each member's copies arrive in publish order, so its marker comes after its share.
            List<String> shared = new ArrayList<>();
            for (MqttTestClient member : List.of(first, second)) {
                for (MqttPublish publish : member.takePublishesUntil(markerTopic)) {
                    assertEquals(topic, publish.topic());
                    shared.add(new String(publish.payload(), StandardCharsets.UTF_8));
                }
            }
            shared.sort(Comparator.comparingInt(Integer::parseInt));
            assertEquals(sent, shared);
        }
    }

    @Test
    void eachSharedSubscriptionGroupGetsItsOwnCopy() throws Exception {
        String topic = "shared/" + uniqueClientId("groups") + "/events";
        byte[] payload = json("{}");

        try (MqttTestClient alpha = connectMqtt("shared-alpha");
             MqttTestClient beta = connectMqtt("shared-beta")) {
            alpha.subscribe("$share/alpha/shared/+/events");
            beta.subscribe("$share/beta/" + topic);

            try (MqttTestClient publisher = connectMqtt("shared-groups-pub")) {
                publisher.publish(topic, payload);
            }

            alpha.assertNextPublish(topic, payload);
            beta.assertNextPublish(topic, payload);
        }
    }

    /**
     * As documented for AWS IoT: a share name is required and is at most 128 characters. Paho refuses a
     * + or # in it before sending, so {@code IotMqttBrokerServiceTest} covers those.
     */
    @Test
    void subscribeRefusesASharedSubscriptionWithoutAValidShareName() throws Exception {
        List<String> invalid = List.of(
                "$share/devices",
                "$share//devices/#",
                "$share/" + "s".repeat(129) + "/devices/#");

        try (MqttTestClient client = connectMqtt("shared-invalid")) {
            for (String filter : invalid) {
                assertThrows(MqttException.class, () -> client.subscribe(filter), filter);
            }
            client.subscribe("$share/" + "s".repeat(128) + "/devices/#");
        }
    }

    /** Measured on AWS IoT: a data plane Publish reaches every matching subscriber and runs the matching rule once. */
    @Test
    void dataPlanePublishReachesAWildcardSubscriberAndFiresItsRuleOnce() throws Exception {
        String prefix = "dataplane/" + System.nanoTime();
        String queueUrl = createQueue("dataplane-rule-" + System.nanoTime());
        String rule = "dataPlaneRule" + System.nanoTime();
        createSqsRule(rule, "SELECT * FROM '" + prefix + "/b'", queueUrl);
        try (MqttTestClient subscriber = connectMqtt("dataplane-sub");
             IotDataPlaneClient iotData = IotDataRequests.iotDataClient("test")) {
            subscriber.subscribe(prefix + "/#", 1);

            iotData.publish(request -> request.topic(prefix + "/b").qos(1).payload(SdkBytes.fromUtf8String("{\"cmd\":\"on\"}")));

            MqttPublish received = subscriber.takePublish();
            assertEquals(prefix + "/b", received.topic());
            assertEquals("{\"cmd\":\"on\"}", new String(received.payload(), StandardCharsets.UTF_8));
            assertEquals(1, received.qos());
            assertFalse(received.retained(), "a live copy carries RETAIN 0");
            List<JsonNode> fired = awaitMessages(queueUrl, 1);
            assertEquals(1, fired.size(), "the rule fired once: " + fired);
            assertEquals("on", fired.get(0).path("cmd").asString());
        } finally {
            deleteRule(rule);
        }
    }

    /**
     * Measured on AWS IoT: a retained data plane Publish reaches a current subscriber as a live copy, and a later
     * subscriber of its exact topic as the retained message, each at the lower of the publish and subscription QoS.
     */
    @Test
    void retainedDataPlanePublishReachesACurrentAndALaterSubscriber() throws Exception {
        String prefix = "dataplane/" + System.nanoTime();
        String topic = prefix + "/config";
        try (MqttTestClient current = connectMqtt("dataplane-current");
             IotDataPlaneClient iotData = IotDataRequests.iotDataClient("test")) {
            current.subscribe(prefix + "/#", 0);

            iotData.publish(request -> request.topic(topic).qos(1).retain(true).payload(SdkBytes.fromUtf8String("config-v1")));
            cleanup.register(() -> given().contentType("application/octet-stream").queryParam("retain", true)
                    .body(new byte[0]).when().post("/topics/" + topic).then().statusCode(200));

            MqttPublish live = current.takePublish();
            assertEquals("config-v1", new String(live.payload(), StandardCharsets.UTF_8));
            assertEquals(0, live.qos());
            assertFalse(live.retained(), "a live copy carries RETAIN 0");

            try (MqttTestClient later = connectMqtt("dataplane-later")) {
                later.subscribe(topic, 1);

                MqttPublish retained = later.takePublish();
                assertEquals(topic, retained.topic());
                assertEquals("config-v1", new String(retained.payload(), StandardCharsets.UTF_8));
                assertEquals(1, retained.qos());
                assertTrue(retained.retained());
            }
        }
    }

    @Test
    void publishOfTheAwsMaximumPayloadIsDelivered() throws Exception {
        String topic = "phase6/limit/" + System.nanoTime();
        byte[] payload = randomPayload(AWS_MAX_PAYLOAD);

        try (MqttTestClient subscriber = connectMqtt("limit-sub")) {
            subscriber.subscribe(topic, 1);
            try (MqttTestClient publisher = connectMqtt("limit-pub")) {
                publisher.publish(topic, payload, 1);
            }
            assertArrayEquals(payload, subscriber.takePublish().payload());
        }

        awaitPublishedEvent(topic, payload);
    }

    @Test
    void publishAboveTheAwsMaximumPayloadDisconnectsWithoutAckOrDelivery() throws Exception {
        String topic = "phase6/over-limit/" + System.nanoTime();
        byte[] after = "after".getBytes(StandardCharsets.UTF_8);

        try (MqttTestClient subscriber = connectMqtt("over-limit-sub")) {
            subscriber.subscribe(topic, 1);
            try (MqttTestClient publisher = connectMqtt("over-limit-pub")) {
                assertThrows(MqttException.class, () -> publisher.publish(topic, randomPayload(AWS_MAX_PAYLOAD + 1), 1));
                awaitDisconnected(publisher::isConnected);
            }
            try (MqttTestClient next = connectMqtt("over-limit-next")) {
                next.publish(topic, after);
            }
            assertArrayEquals(after, subscriber.takePublish().payload(), "the oversized publish is never delivered");
        }

        awaitPublishedEvent(topic, after);
        assertEquals(1, eventRecorder.recentEvents().stream().filter(event -> topic.equals(event.topic())).count(),
                "the oversized publish reaches no rule");
    }

    @Test
    void mqtt5PublishAtTheAwsPropertyAndPayloadMaximumsIsDelivered() throws Exception {
        String topic = "phase6/mqtt5-limit/" + System.nanoTime();
        byte[] payload = randomPayload(AWS_MAX_PAYLOAD);

        try (Mqtt5TestClient subscriber = connectMqtt5("mqtt5-limit-sub")) {
            subscriber.subscribe(topic);
            try (Mqtt5TestClient publisher = connectMqtt5("mqtt5-limit-pub")) {
                publisher.publish(topic, payload, 1, awsMaximumProperties(8 * 1024));
            }
            assertArrayEquals(payload, subscriber.takePublish().payload());
        }
    }

    @Test
    void mqtt5PublishAboveTheAwsPacketMaximumDisconnectsWithoutAck() throws Exception {
        String topic = "phase6/mqtt5-over-limit/" + System.nanoTime();

        try (Mqtt5TestClient publisher = connectMqtt5("mqtt5-over-limit-pub")) {
            org.eclipse.paho.mqttv5.common.MqttException thrown = assertThrows(
                    org.eclipse.paho.mqttv5.common.MqttException.class,
                    () -> publisher.publish(topic, randomPayload(AWS_MAX_PAYLOAD), 1, awsMaximumProperties(16 * 1024)));
            assertEquals(MqttClientException.REASON_CODE_CONNECTION_LOST, thrown.getReasonCode());
        }
    }

    /**
     * AWS IoT forwards an MQTT 5 publish's user properties to an MQTT 5 subscriber unchanged, a repeated name
     * included, in the order they were sent; an MQTT 3.1.1 subscriber gets the message without them.
     */
    @Test
    void mqtt5UserPropertiesReachTheSubscriberUnchangedAndInOrder() throws Exception {
        String topic = "phase6/mqtt5-user-properties/" + System.nanoTime();
        byte[] payload = "segment".getBytes(StandardCharsets.UTF_8);
        List<UserProperty> sent = List.of(
                new UserProperty("seg", "1"),
                new UserProperty("total", "3"),
                new UserProperty("cid", "c-" + System.nanoTime()),
                new UserProperty("seg", "2"));
        MqttProperties properties = new MqttProperties();
        properties.setUserProperties(sent);

        try (Mqtt5TestClient subscriber = connectMqtt5("mqtt5-user-properties-sub");
             MqttTestClient mqtt3Subscriber = connectMqtt("mqtt5-user-properties-sub-v3")) {
            subscriber.subscribe(topic);
            mqtt3Subscriber.subscribe(topic);
            try (Mqtt5TestClient publisher = connectMqtt5("mqtt5-user-properties-pub")) {
                publisher.publish(topic, payload, 1, properties);
            }

            MqttPublish received = subscriber.takePublish();
            assertArrayEquals(payload, received.payload());
            assertEquals(sent, received.userProperties());
            assertArrayEquals(payload, mqtt3Subscriber.takePublish().payload());
        }
    }

    /** 8 KB correlation data plus user properties of the given key and value size, as AWS counts them. */
    private static MqttProperties awsMaximumProperties(int userPropertiesSize) {
        MqttProperties properties = new MqttProperties();
        properties.setCorrelationData(randomPayload(8 * 1024));
        properties.setUserProperties(List.of(
                new UserProperty("k", "v".repeat(userPropertiesSize - 1))));
        return properties;
    }

    @Test
    void shadowUpdateTopicPublishesAcceptedResponse() throws Exception {
        try (MqttTestClient subscriber = connectMqtt("phase7-update-sub")) {
            subscriber.subscribe("$aws/things/phase7Thing/shadow/update/accepted");

            try (MqttTestClient publisher = connectMqtt("phase7-update-pub")) {
                publisher.publish("$aws/things/phase7Thing/shadow/update",
                        json("{\"state\":{\"desired\":{\"color\":\"blue\"}},\"clientToken\":\"token-1\"}"));
                removeShadowAfterTheTest("phase7Thing");
            }

            MqttPublish accepted = subscriber.takePublish();
            JsonNode payload = readJson(accepted.payload());
            assertEquals("$aws/things/phase7Thing/shadow/update/accepted", accepted.topic());
            assertEquals("blue", payload.path("state").path("desired").path("color").asString());
            assertEquals("token-1", payload.path("clientToken").asString());
        }
    }

    @Test
    void mqtt5ShadowUpdateTopicPublishesAcceptedResponse() throws Exception {
        try (Mqtt5TestClient subscriber = connectMqtt5("phase7-mqtt5-update-sub")) {
            subscriber.subscribe("$aws/things/phase7Mqtt5Thing/shadow/update/accepted");

            try (Mqtt5TestClient publisher = connectMqtt5("phase7-mqtt5-update-pub")) {
                publisher.publish("$aws/things/phase7Mqtt5Thing/shadow/update",
                        json("{\"state\":{\"desired\":{\"color\":\"purple\"}},\"clientToken\":\"mqtt5-token\"}"));
                removeShadowAfterTheTest("phase7Mqtt5Thing");
            }

            MqttPublish accepted = subscriber.takePublish();
            JsonNode payload = readJson(accepted.payload());
            assertEquals("$aws/things/phase7Mqtt5Thing/shadow/update/accepted", accepted.topic());
            assertEquals("purple", payload.path("state").path("desired").path("color").asString());
            assertEquals("mqtt5-token", payload.path("clientToken").asString());
        }
    }


    @Test
    void malformedShadowUpdateTopicPublishesRejectedResponse() throws Exception {
        try (MqttTestClient subscriber = connectMqtt("phase7-rejected-sub")) {
            subscriber.subscribe("$aws/things/phase7Thing/shadow/update/rejected");

            try (MqttTestClient publisher = connectMqtt("phase7-rejected-pub")) {
                publisher.publish("$aws/things/phase7Thing/shadow/update", "{".getBytes(StandardCharsets.UTF_8));
            }

            MqttPublish rejected = subscriber.takePublish();
            JsonNode payload = readJson(rejected.payload());
            assertEquals("$aws/things/phase7Thing/shadow/update/rejected", rejected.topic());
            assertEquals(400, payload.path("code").asInt());
            assertTrue(payload.path("code").isInt(), payload.toString());
            assertEquals("Invalid JSON", payload.path("message").asString());
        }
    }

    @Test
    void shadowGetAndDeleteTopicsPublishAcceptedResponses() throws Exception {
        try (MqttTestClient subscriber = connectMqtt("phase7-get-delete-sub")) {
            subscriber.subscribe("$aws/things/phase7GetDelete/shadow/get/accepted");
            subscriber.subscribe("$aws/things/phase7GetDelete/shadow/delete/accepted");

            try (MqttTestClient publisher = connectMqtt("phase7-get-delete-pub")) {
                publisher.publish("$aws/things/phase7GetDelete/shadow/update",
                        json("{\"state\":{\"reported\":{\"online\":true}}}"));
                publisher.publish("$aws/things/phase7GetDelete/shadow/get", json("{\"clientToken\":\"get-token\"}"));
                MqttPublish getAccepted = subscriber.takePublish();
                JsonNode getPayload = readJson(getAccepted.payload());
                assertEquals("$aws/things/phase7GetDelete/shadow/get/accepted", getAccepted.topic());
                assertTrue(getPayload.path("state").path("reported").path("online").asBoolean());
                assertEquals("get-token", getPayload.path("clientToken").asString());

                publisher.publish("$aws/things/phase7GetDelete/shadow/delete", json("{\"clientToken\":\"delete-token\"}"));
                MqttPublish deleteAccepted = subscriber.takePublish();
                JsonNode deletePayload = readJson(deleteAccepted.payload());
                assertEquals("$aws/things/phase7GetDelete/shadow/delete/accepted", deleteAccepted.topic());
                assertEquals(getPayload.path("version").asLong(), deletePayload.path("version").asLong());
                assertTrue(deletePayload.path("timestamp").isNumber(), deletePayload.toString());
                assertEquals("delete-token", deletePayload.path("clientToken").asString());
                assertTrue(deletePayload.path("state").isMissingNode(), deletePayload.toString());
            }
        }
    }

    @Test
    void shadowUpdatePublishesDocumentsAndDeltaResponses() throws Exception {
        try (MqttTestClient subscriber = connectMqtt("phase7-docs-delta-sub")) {
            subscriber.subscribe("$aws/things/phase7Documents/shadow/update/documents");
            subscriber.subscribe("$aws/things/phase7Documents/shadow/update/delta");

            try (MqttTestClient publisher = connectMqtt("phase7-docs-delta-pub")) {
                publisher.publish("$aws/things/phase7Documents/shadow/update",
                        json("{\"state\":{\"reported\":{\"color\":\"red\"}}}"));
                removeShadowAfterTheTest("phase7Documents");
                subscriber.takePublish();

                publisher.publish("$aws/things/phase7Documents/shadow/update",
                        json("{\"state\":{\"desired\":{\"color\":\"blue\"}}}"));
                MqttPublish documents = subscriber.takePublish();
                MqttPublish delta = subscriber.takePublish();
                if (documents.topic().endsWith("/delta")) {
                    MqttPublish swap = documents;
                    documents = delta;
                    delta = swap;
                }

                JsonNode documentsPayload = readJson(documents.payload());
                JsonNode deltaPayload = readJson(delta.payload());
                assertEquals("$aws/things/phase7Documents/shadow/update/documents", documents.topic());
                assertEquals("$aws/things/phase7Documents/shadow/update/delta", delta.topic());
                assertEquals("red", documentsPayload.path("previous").path("state").path("reported").path("color").asString());
                assertEquals("blue", documentsPayload.path("current").path("state").path("desired").path("color").asString());
                assertEquals("blue", deltaPayload.path("state").path("color").asString());
            }
        }
    }

    @Test
    void namedShadowTopicsPublishAcceptedResponses() throws Exception {
        String thingName = "phase7NamedThing";
        String updateTopic = "$aws/things/" + thingName + "/shadow/name/settings/update";
        String getTopic = "$aws/things/" + thingName + "/shadow/name/settings/get";

        try (MqttTestClient subscriber = connectMqtt("phase7-named-sub")) {
            subscriber.subscribe(updateTopic + "/accepted");
            subscriber.subscribe(getTopic + "/accepted");

            try (MqttTestClient publisher = connectMqtt("phase7-named-pub")) {
                publisher.publish(updateTopic,
                        json("{\"state\":{\"desired\":{\"mode\":\"auto\"}},\"clientToken\":\"named-update\"}"));
                cleanup.register(() -> given().queryParam("name", "settings")
                        .when().delete("/things/" + thingName + "/shadow").then().statusCode(200));
                MqttPublish updateAccepted = subscriber.takePublish();
                JsonNode updatePayload = readJson(updateAccepted.payload());
                assertEquals(updateTopic + "/accepted", updateAccepted.topic());
                assertEquals("auto", updatePayload.path("state").path("desired").path("mode").asString());
                assertEquals("named-update", updatePayload.path("clientToken").asString());

                publisher.publish(getTopic, json("{\"clientToken\":\"named-get\"}"));
                MqttPublish getAccepted = subscriber.takePublish();
                JsonNode getPayload = readJson(getAccepted.payload());
                assertEquals(getTopic + "/accepted", getAccepted.topic());
                assertEquals("auto", getPayload.path("state").path("desired").path("mode").asString());
                assertEquals("named-get", getPayload.path("clientToken").asString());
            }
        }
    }

    @Test
    void topicRuleRepublishPublishesToMqttSubscribers() throws Exception {
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT * FROM 'devices/phase8/mqtt/source'",
                    "actions": [
                      {
                        "republish": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "topic": "devices/phase8/mqtt/target"
                        }
                      }
                    ]
                  }
                }
                """)
        .when()
            .put("/rules/phase8MqttRepublishRule")
        .then()
            .statusCode(200);
        cleanup.register(() -> given().when().delete("/rules/phase8MqttRepublishRule").then().statusCode(200));

        try (MqttTestClient subscriber = connectMqtt("phase8-republish-sub")) {
            subscriber.subscribe("devices/phase8/mqtt/target");

            try (MqttTestClient publisher = connectMqtt("phase8-republish-pub")) {
                publisher.publish("devices/phase8/mqtt/source", "mqtt-rule-payload".getBytes(StandardCharsets.UTF_8));
            }

            MqttPublish republished = subscriber.takePublish();
            assertEquals("devices/phase8/mqtt/target", republished.topic());
            assertArrayEquals("mqtt-rule-payload".getBytes(StandardCharsets.UTF_8), republished.payload());
        }
    }

    @Test
    void clientidIsTheMqttClientThatPublishedTheMessage() throws Exception {
        given()
            .contentType("application/json")
            .body("""
                {
                  "topicRulePayload": {
                    "sql": "SELECT clientid() AS client, topic() AS topic FROM 'devices/phase8/mqtt/clientid'",
                    "actions": [
                      {
                        "republish": {
                          "roleArn": "arn:aws:iam::000000000000:role/iot-rule-role",
                          "topic": "devices/phase8/mqtt/clientid-target"
                        }
                      }
                    ]
                  }
                }
                """)
        .when()
            .put("/rules/phase8MqttClientIdRule")
        .then()
            .statusCode(200);
        cleanup.register(() -> given().when().delete("/rules/phase8MqttClientIdRule").then().statusCode(200));

        try (MqttTestClient subscriber = connectMqtt("phase8-clientid-sub")) {
            subscriber.subscribe("devices/phase8/mqtt/clientid-target");
            String publisherId = uniqueClientId("phase8-clientid-pub");

            try (MqttTestClient publisher = connectMqttClientId(publisherId)) {
                publisher.publish("devices/phase8/mqtt/clientid", "{}".getBytes(StandardCharsets.UTF_8));
            }

            MqttPublish republished = subscriber.takePublish();
            assertEquals("{\"client\":\"" + publisherId + "\",\"topic\":\"devices/phase8/mqtt/clientid\"}",
                    new String(republished.payload(), StandardCharsets.UTF_8));
        }
    }

    @Test
    void restNamedShadowUpdateReachesARuleOnItsAcceptedTopic() throws Exception {
        String thing = "shadowRuleRest" + System.nanoTime();
        String queueUrl = createQueue("shadow-rule-rest-" + System.nanoTime());
        String rule = "shadowRuleRest" + System.nanoTime();
        createSqsRule(rule, BUILDING_RULE_SQL, queueUrl);
        try {
            updateShadow(thing, "building", "{\"state\":{\"desired\":{\"temp\":21}},\"clientToken\":\"x:inbound\"}");

            List<String> bodies = receiveMessages(queueUrl);
            assertEquals(1, bodies.size(), "one message per matching update: " + bodies);
            JsonNode message = OBJECT_MAPPER.readTree(bodies.get(0));
            assertEquals("$aws/things/" + thing + "/shadow/name/building/update/accepted", message.path("topic").asString());
            assertEquals("N/A", message.path("cid").asString());
            assertEquals("x:inbound", message.path("clientToken").asString());
            assertEquals(21, message.at("/state/desired/temp").asInt());
            assertTrue(message.at("/metadata/desired/temp/timestamp").isNumber(), message.toString());
            assertEquals(1, message.path("version").asInt());
            assertTrue(message.path("timestamp").isNumber(), message.toString());

            updateShadow(thing, "building", "{\"state\":{\"desired\":{\"temp\":22}},\"clientToken\":\"x:outbound\"}");

            assertEquals(List.of(), receiveMessages(queueUrl), "a nonmatching clientToken reaches no rule");
        } finally {
            deleteRule(rule);
        }
    }

    @Test
    void mqttNamedShadowUpdateReachesARuleOnItsAcceptedTopic() throws Exception {
        String thing = "shadowRuleMqtt" + System.nanoTime();
        String queueUrl = createQueue("shadow-rule-mqtt-" + System.nanoTime());
        String rule = "shadowRuleMqtt" + System.nanoTime();
        createSqsRule(rule, BUILDING_RULE_SQL, queueUrl);
        try {
            try (MqttTestClient publisher = connectMqtt("shadow-rule-pub")) {
                String update = "$aws/things/" + thing + "/shadow/name/building/update";
                publisher.publish(update, json("{\"state\":{\"desired\":{\"temp\":20}},\"clientToken\":\"x:outbound\"}"));
                publisher.publish(update, json("{\"state\":{\"desired\":{\"temp\":21}},\"clientToken\":\"x:inbound\"}"));
            }

            // One worker runs the rules in publish order, so the outbound update was evaluated before the inbound one.
            List<String> bodies = awaitMessages(queueUrl);
            assertEquals(1, bodies.size(), "one message per matching update: " + bodies);
            JsonNode message = OBJECT_MAPPER.readTree(bodies.get(0));
            assertEquals("$aws/things/" + thing + "/shadow/name/building/update/accepted", message.path("topic").asString());
            assertEquals("N/A", message.path("cid").asString());
            assertEquals("x:inbound", message.path("clientToken").asString());
            assertEquals(21, message.at("/state/desired/temp").asInt());
            assertEquals(2, message.path("version").asInt());
            assertEquals(List.of(), receiveMessages(queueUrl), "a nonmatching clientToken reaches no rule");
        } finally {
            deleteRule(rule);
        }
    }

    @Test
    void restClassicShadowUpdateAndDeleteReachRulesOnTheirAcceptedTopics() throws Exception {
        String thing = "shadowRuleClassic" + System.nanoTime();
        String queueUrl = createQueue("shadow-rule-classic-" + System.nanoTime());
        String updateRule = "shadowClassicUpdate" + System.nanoTime();
        String deleteRule = "shadowClassicDelete" + System.nanoTime();
        createSqsRule(updateRule, "SELECT *, topic() AS topic FROM '$aws/things/+/shadow/update/accepted' "
                + "WHERE topic(3) = '" + thing + "'", queueUrl);
        createSqsRule(deleteRule, "SELECT *, topic() AS topic FROM '$aws/things/+/shadow/delete/accepted' "
                + "WHERE topic(3) = '" + thing + "'", queueUrl);
        try {
            updateShadow(thing, null, "{\"state\":{\"reported\":{\"online\":true}}}");
            given()
            .when()
                .delete("/things/" + thing + "/shadow")
            .then()
                .statusCode(200)
                .body("version", equalTo(1));

            Map<String, JsonNode> byTopic = new HashMap<>();
            for (String body : receiveMessages(queueUrl)) {
                JsonNode message = OBJECT_MAPPER.readTree(body);
                byTopic.put(message.path("topic").asString(), message);
            }
            JsonNode updated = byTopic.get("$aws/things/" + thing + "/shadow/update/accepted");
            JsonNode deleted = byTopic.get("$aws/things/" + thing + "/shadow/delete/accepted");
            assertEquals(2, byTopic.size(), byTopic.toString());
            assertTrue(updated.at("/state/reported/online").asBoolean(), updated.toString());
            assertEquals(1, updated.path("version").asInt());
            assertEquals(1, deleted.path("version").asInt());
            assertTrue(deleted.path("timestamp").isNumber(), deleted.toString());
        } finally {
            deleteRule(updateRule);
            deleteRule(deleteRule);
        }
    }

    @Test
    void tklocalPresenceRulesReceiveTheConnectAndCleanDisconnectOfATklocalClientOnly() throws Exception {
        long suffix = System.nanoTime();
        String queueUrl = createQueue("presence-clean-" + suffix);
        String connectedRule = "presenceConnected" + suffix;
        String disconnectedRule = "presenceDisconnected" + suffix;
        createSqsRule(connectedRule, TKLOCAL_CONNECTED_SQL, queueUrl);
        createSqsRule(disconnectedRule, TKLOCAL_DISCONNECTED_SQL, queueUrl);
        try {
            String clientId = "tklocal-" + suffix;
            try (MqttTestClient other = connectMqttClientId("other-" + suffix)) {
                assertTrue(other.isConnected());
            }
            try (MqttTestClient client = connectMqttClientId(clientId)) {
                assertTrue(client.isConnected());
            }

            // One worker runs the rules in publish order, so the other client's events were evaluated first.
            List<JsonNode> messages = awaitMessages(queueUrl, 2);
            assertEquals(2, messages.size(), "only the tklocal client's two events: " + messages);
            Map<String, JsonNode> byType = new HashMap<>();
            for (JsonNode message : messages) {
                assertEquals(clientId, message.path("clientId").asString(), message.toString());
                byType.put(message.path("eventType").asString(), message);
            }
            JsonNode connected = byType.get("connected");
            JsonNode disconnected = byType.get("disconnected");
            assertEquals(Set.of("connected", "disconnected"), byType.keySet());
            assertEquals(connected.path("sessionIdentifier").asString(), disconnected.path("sessionIdentifier").asString());
            assertEquals(0, connected.path("versionNumber").asLong());
            assertEquals(0, disconnected.path("versionNumber").asLong());
            assertEquals("127.0.0.1", connected.path("ipAddress").asString());
            assertTrue(disconnected.path("clientInitiatedDisconnect").asBoolean(), disconnected.toString());
            assertEquals("CLIENT_INITIATED_DISCONNECT", disconnected.path("disconnectReason").asString());
        } finally {
            deleteRule(connectedRule);
            deleteRule(disconnectedRule);
        }
    }

    @Test
    void mqttSubscriberReceivesTheAcceptedEventOfARestShadowUpdate() throws Exception {
        String thing = "shadowRestToMqtt" + System.nanoTime();
        String accepted = "$aws/things/" + thing + "/shadow/name/building/update/accepted";

        try (MqttTestClient subscriber = connectMqtt("shadow-rest-sub")) {
            subscriber.subscribe(accepted);

            updateShadow(thing, "building", "{\"state\":{\"desired\":{\"temp\":21}},\"clientToken\":\"rest-token\"}");

            MqttPublish received = subscriber.takePublish();
            JsonNode payload = readJson(received.payload());
            assertEquals(accepted, received.topic());
            assertEquals(21, payload.at("/state/desired/temp").asInt());
            assertEquals("rest-token", payload.path("clientToken").asString());
            assertEquals(1, payload.path("version").asInt());
        }
    }

    @Test
    void tklocalDisconnectedRuleReceivesConnectionLostWhenTheClientVanishesWithoutDisconnect() throws Exception {
        long suffix = System.nanoTime();
        String queueUrl = createQueue("presence-lost-" + suffix);
        String disconnectedRule = "presenceLost" + suffix;
        createSqsRule(disconnectedRule, TKLOCAL_DISCONNECTED_SQL, queueUrl);
        try {
            String clientId = "tklocal-lost-" + suffix;
            MqttTestClient client = connectMqttClientId(clientId);
            client.closeWithoutDisconnect();

            List<JsonNode> messages = awaitMessages(queueUrl, 1);
            assertEquals(1, messages.size(), messages.toString());
            JsonNode disconnected = messages.get(0);
            assertEquals(clientId, disconnected.path("clientId").asString());
            assertEquals("CONNECTION_LOST", disconnected.path("disconnectReason").asString());
            assertTrue(disconnected.path("clientInitiatedDisconnect").isBoolean(), disconnected.toString());
            assertFalse(disconnected.path("clientInitiatedDisconnect").asBoolean());
        } finally {
            deleteRule(disconnectedRule);
        }
    }

    @Test
    void tklocalDisconnectedRuleReceivesKeepAliveTimeoutWhenTheClientFallsSilent() throws Exception {
        long suffix = System.nanoTime();
        String queueUrl = createQueue("presence-silent-" + suffix);
        String disconnectedRule = "presenceSilent" + suffix;
        createSqsRule(disconnectedRule, TKLOCAL_DISCONNECTED_SQL, queueUrl);
        try (Socket socket = rawConnect("tklocal-silent-" + suffix, 1)) {
            List<JsonNode> messages = awaitMessages(queueUrl, 1);

            assertEquals(1, messages.size(), messages.toString());
            JsonNode disconnected = messages.get(0);
            assertEquals("tklocal-silent-" + suffix, disconnected.path("clientId").asString());
            assertEquals("MQTT_KEEP_ALIVE_TIMEOUT", disconnected.path("disconnectReason").asString());
            assertTrue(disconnected.path("clientInitiatedDisconnect").isBoolean(), disconnected.toString());
            assertFalse(disconnected.path("clientInitiatedDisconnect").asBoolean());
        } finally {
            deleteRule(disconnectedRule);
        }
    }

    @Test
    void tklocalDisconnectedRuleReceivesConnectionLostWhenAPingingClientDrops() throws Exception {
        long suffix = System.nanoTime();
        String queueUrl = createQueue("presence-pinging-" + suffix);
        String disconnectedRule = "presencePinging" + suffix;
        createSqsRule(disconnectedRule, TKLOCAL_DISCONNECTED_SQL, queueUrl);
        try {
            try (Socket socket = rawConnect("tklocal-pinging-" + suffix, 1)) {
                Instant pingUntil = Instant.now().plusMillis(2_500);
                while (Instant.now().isBefore(pingUntil)) {
                    socket.getOutputStream().write(new byte[] {(byte) 0xc0, 0x00});
                    assertArrayEquals(new byte[] {(byte) 0xd0, 0x00}, socket.getInputStream().readNBytes(2), "PINGRESP");
                    Thread.sleep(400);
                }
            }

            List<JsonNode> messages = awaitMessages(queueUrl, 1);
            assertEquals(1, messages.size(), messages.toString());
            assertEquals("CONNECTION_LOST", messages.get(0).path("disconnectReason").asString());
            assertFalse(messages.get(0).path("clientInitiatedDisconnect").asBoolean());
        } finally {
            deleteRule(disconnectedRule);
        }
    }

    @Test
    void persistentSessionResumesItsSubscriptionsAndReceivesTheQos1MessagesQueuedWhileOffline() throws Exception {
        String clientId = uniqueClientId("persistent");
        String topic = "devices/" + clientId + "/commands";
        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            assertFalse(device.sessionPresent());
            device.subscribe(topic, 1);
        }
        awaitSessionsEnded(clientId, 1);

        try (MqttTestClient publisher = connectMqtt("persistent-pub")) {
            publisher.publish(topic, json("{\"seq\":0}"), 0);
            publisher.publish(topic, json("{\"seq\":1}"), 1);
        }

        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            assertTrue(device.sessionPresent());
            MqttPublish queued = device.takePublish();
            assertEquals(topic, queued.topic());
            assertArrayEquals(json("{\"seq\":1}"), queued.payload());
            assertEquals(1, queued.qos());

            try (MqttTestClient publisher = connectMqtt("persistent-live-pub")) {
                publisher.publish(topic, json("{\"seq\":2}"), 1);
            }
            device.assertNextPublish(topic, json("{\"seq\":2}"));
        }
    }

    @Test
    void persistentSessionDeliversAStoredMessageCarryingAnExpiryInterval() throws Exception {
        String clientId = uniqueClientId("persistent-expiry");
        String topic = "devices/" + clientId + "/commands";
        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            device.subscribe(topic, 1);
        }
        awaitSessionsEnded(clientId, 1);

        MqttProperties properties = new MqttProperties();
        properties.setMessageExpiryInterval(60L);
        try (Mqtt5TestClient publisher = connectMqtt5("persistent-expiry-pub")) {
            publisher.publish(topic, json("{\"seq\":1}"), 1, properties);
        }

        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            assertTrue(device.sessionPresent());
            device.assertNextPublish(topic, json("{\"seq\":1}"));
        }
    }

    @Test
    void cleanSessionConnectDiscardsThePersistentSession() throws Exception {
        String clientId = uniqueClientId("persistent-discarded");
        String topic = "devices/" + clientId + "/commands";
        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            device.subscribe(topic, 1);
        }
        awaitSessionsEnded(clientId, 1);
        try (MqttTestClient publisher = connectMqtt("persistent-discarded-pub")) {
            publisher.publish(topic, json("{}"), 1);
        }

        byte[] marker = json("{\"marker\":true}");
        try (MqttTestClient device = MqttTestClient.connect(clientId, true)) {
            assertFalse(device.sessionPresent());
            device.subscribe(topic, 1);
            try (MqttTestClient publisher = connectMqtt("persistent-discarded-pub")) {
                publisher.publish(topic, marker, 1);
            }
            device.assertNextPublish(topic, marker);
        }
        awaitSessionsEnded(clientId, 2);

        String markerTopic = "devices/" + clientId + "/marker";
        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            assertFalse(device.sessionPresent());
            device.subscribe(markerTopic, 1);
            try (MqttTestClient publisher = connectMqtt("persistent-discarded-pub")) {
                publisher.publish(topic, json("{}"), 1);
                publisher.publish(markerTopic, marker, 1);
            }
            device.assertNextPublish(markerTopic, marker);
        }
    }

    @Test
    void listSubscriptionsReportsADisconnectedPersistentSession() throws Exception {
        String clientId = uniqueClientId("persistent-listed");
        String topic = "devices/" + clientId + "/commands";
        try (MqttTestClient device = MqttTestClient.connect(clientId, false)) {
            device.subscribe(topic, 1);
        }
        awaitSessionsEnded(clientId, 1);

        given()
        .when()
            .get("/connections/{clientId}/subscriptions", clientId)
        .then()
            .statusCode(200)
            .body("subscriptions[0].topicFilter", equalTo(topic));

        MqttTestClient.connect(clientId, true).close();
        awaitSessionsEnded(clientId, 2);

        given()
        .when()
            .get("/connections/{clientId}/subscriptions", clientId)
        .then()
            .statusCode(404)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    @Test
    void mqtt5SessionWithAnExpiryIntervalResumesWithItsQueuedMessages() throws Exception {
        String clientId = uniqueClientId("mqtt5-persistent");
        String topic = "devices/" + clientId + "/commands";
        try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, false, 60L)) {
            assertFalse(device.sessionPresent());
            device.subscribe(topic, 1);
        }
        awaitSessionsEnded(clientId, 1);
        try (MqttTestClient publisher = connectMqtt("mqtt5-persistent-pub")) {
            publisher.publish(topic, json("{}"), 1);
        }

        try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, false, 60L)) {
            assertTrue(device.sessionPresent());
            MqttPublish queued = device.takePublish();
            assertEquals(topic, queued.topic());
            assertEquals(1, queued.qos());
        }
    }

    @Test
    void mqtt5SessionWithoutAnExpiryIntervalEndsWithItsConnection() throws Exception {
        String clientId = uniqueClientId("mqtt5-ephemeral");
        try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, false, null)) {
            device.subscribe("devices/" + clientId + "/commands", 1);
        }
        awaitSessionsEnded(clientId, 1);

        try (Mqtt5TestClient device = Mqtt5TestClient.connect(clientId, false, null)) {
            assertFalse(device.sessionPresent());
        }
    }

    private static void awaitDisconnected(BooleanSupplier connected) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(2));
        while (Instant.now().isBefore(deadline)) {
            if (!connected.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("MQTT connection stayed open");
    }

    private void awaitSessionsEnded(String clientId, int count) throws InterruptedException {
        String topic = "$aws/events/presence/disconnected/" + clientId;
        awaitPublishedEvents(event -> topic.equals(event.topic()), count, "MQTT session of " + clientId + " did not end");
    }

    private String createQueue(String queueName) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateQueue")
            .formParam("QueueName", queueName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private List<String> receiveMessages(String queueUrl) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ReceiveMessage")
            .formParam("QueueUrl", queueUrl)
            .formParam("MaxNumberOfMessages", "10")
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().xmlPath().getList("ReceiveMessageResponse.ReceiveMessageResult.Message.Body", String.class);
    }

    /** The first non-empty receive on the queue within two seconds. */
    private List<String> awaitMessages(String queueUrl) throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(2));
        while (Instant.now().isBefore(deadline)) {
            List<String> received = receiveMessages(queueUrl);
            if (!received.isEmpty()) {
                return received;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("No message arrived on " + queueUrl);
    }

    /** Receives until {@code count} messages arrived or ten seconds passed, then once more, so a surplus one shows too. */
    private List<JsonNode> awaitMessages(String queueUrl, int count) throws Exception {
        List<JsonNode> messages = new ArrayList<>();
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (messages.size() < count && Instant.now().isBefore(deadline)) {
            for (String body : receiveMessages(queueUrl)) {
                messages.add(OBJECT_MAPPER.readTree(body));
            }
            if (messages.size() < count) {
                Thread.sleep(50);
            }
        }
        for (String body : receiveMessages(queueUrl)) {
            messages.add(OBJECT_MAPPER.readTree(body));
        }
        return messages;
    }

    private void createSqsRule(String ruleName, String sql, String queueUrl) {
        ObjectNode sqs = OBJECT_MAPPER.createObjectNode()
                .put("roleArn", "arn:aws:iam::000000000000:role/iot-rule-role")
                .put("queueUrl", queueUrl);
        ObjectNode payload = OBJECT_MAPPER.createObjectNode()
                .put("sql", sql)
                .put("awsIotSqlVersion", "2016-03-23")
                .put("ruleDisabled", false);
        payload.putArray("actions").addObject().set("sqs", sqs);
        ObjectNode body = OBJECT_MAPPER.createObjectNode();
        body.set("topicRulePayload", payload);
        given()
            .contentType("application/json")
            .body(body.toString())
        .when()
            .put("/rules/" + ruleName)
        .then()
            .statusCode(200);
    }

    private void deleteRule(String ruleName) {
        given()
        .when()
            .delete("/rules/" + ruleName)
        .then()
            .statusCode(200);
    }

    private void updateShadow(String thingName, String shadowName, String body) {
        RequestSpecification request = given()
            .contentType("application/json")
            .body(body);
        if (shadowName != null) {
            request.queryParam("name", shadowName);
        }
        request
        .when()
            .post("/things/" + thingName + "/shadow")
        .then()
            .statusCode(200);
    }

    private MqttTestClient connectMqtt(String clientId) throws MqttException {
        return connectMqttClientId(uniqueClientId(clientId));
    }

    private MqttTestClient connectMqttClientId(String clientId) throws MqttException {
        return MqttTestClient.connect(clientId);
    }

    private String uniqueClientId(String clientId) {
        return clientId + "-" + System.nanoTime();
    }

    private Mqtt5TestClient connectMqtt5(String clientId) throws org.eclipse.paho.mqttv5.common.MqttException {
        return Mqtt5TestClient.connect(uniqueClientId(clientId));
    }

    private void removeShadowAfterTheTest(String thingName) {
        cleanup.register(() -> given().when().delete("/things/" + thingName + "/shadow").then().statusCode(200));
    }

    static byte[] randomPayload(int size) {
        byte[] payload = new byte[size];
        new Random(size).nextBytes(payload);
        return payload;
    }

    private byte[] json(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    private JsonNode readJson(byte[] payload) throws IOException {
        return OBJECT_MAPPER.readTree(payload);
    }

    private void awaitPublishedEvent(String topic, byte[] payload) throws InterruptedException {
        awaitPublishedEvents(event -> topic.equals(event.topic()) && Arrays.equals(payload, event.payload()), 1,
                "MQTT publish event was not recorded");
    }

    private void awaitPublishedEvents(Predicate<IotPublishEvent> matches, int count, String failure)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(2));
        while (Instant.now().isBefore(deadline)) {
            if (eventRecorder.recentEvents().stream().filter(matches).count() >= count) {
                return;
            }
            Thread.sleep(25);
        }
        throw new AssertionError(failure);
    }

    /** An MQTT 3.1.1 CONNECT over a plain socket, so the test decides exactly which packets follow it. */
    private static Socket rawConnect(String clientId, int keepAliveSeconds) throws IOException {
        Socket socket = new Socket();
        socket.connect(new InetSocketAddress("127.0.0.1", IotMqttTlsProfile.PLAIN_PORT), 5_000);
        socket.setSoTimeout(5_000);
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeUtf8(body, "MQTT");
        body.write(0x04);
        body.write(0x02);
        body.write(keepAliveSeconds >>> 8);
        body.write(keepAliveSeconds & 0xff);
        writeUtf8(body, clientId);
        ByteArrayOutputStream connect = new ByteArrayOutputStream();
        connect.write(0x10);
        connect.write(body.size());
        connect.writeBytes(body.toByteArray());
        socket.getOutputStream().write(connect.toByteArray());
        assertArrayEquals(new byte[] {0x20, 0x02, 0x00, 0x00}, socket.getInputStream().readNBytes(4), "CONNACK accepted");
        return socket;
    }

    private static void writeUtf8(ByteArrayOutputStream out, String value) {
        byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
        out.write(bytes.length >>> 8);
        out.write(bytes.length & 0xff);
        out.writeBytes(bytes);
    }

    private record MqttPublish(String topic, byte[] payload, int qos, boolean retained, List<UserProperty> userProperties) {
    }

    private static final class MqttTestClient implements AutoCloseable {
        private final MqttClient client;
        private final BlockingQueue<MqttPublish> publishes = new LinkedBlockingQueue<>();
        private boolean sessionPresent;

        private MqttTestClient(MqttClient client) {
            this.client = client;
        }

        static MqttTestClient connect(String clientId) throws MqttException {
            return connect(clientId, true);
        }

        static MqttTestClient connect(String clientId, boolean cleanSession) throws MqttException {
            return connect(clientId, connectOptions(cleanSession));
        }

        static MqttTestClient connect(String clientId, String willTopic, byte[] willPayload) throws MqttException {
            MqttConnectOptions options = connectOptions(true);
            options.setWill(willTopic, willPayload, 0, false);
            return connect(clientId, options);
        }

        private static MqttTestClient connect(String clientId, MqttConnectOptions options) throws MqttException {
            MqttClient client = new MqttClient(BROKER_URI, clientId, new MemoryPersistence());
            client.setTimeToWait(10_000);
            MqttTestClient testClient = new MqttTestClient(client);
            client.setCallback(new MqttCallback() {
                @Override
                public void connectionLost(Throwable cause) {
                }

                @Override
                public void messageArrived(String topic, MqttMessage message) {
                    testClient.publishes.add(new MqttPublish(topic, message.getPayload(), message.getQos(), message.isRetained(), List.of()));
                }

                @Override
                public void deliveryComplete(IMqttDeliveryToken token) {
                }
            });
            testClient.sessionPresent = client.connectWithResult(options).getSessionPresent();
            return testClient;
        }

        boolean isConnected() {
            return client.isConnected();
        }

        boolean sessionPresent() {
            return sessionPresent;
        }

        void subscribe(String topic) throws MqttException {
            subscribe(topic, 0);
        }

        void subscribe(String topic, int qos) throws MqttException {
            client.subscribe(topic, qos);
        }

        void publish(String topic, byte[] payload) throws MqttException {
            publish(topic, payload, 0);
        }

        void publish(String topic, byte[] payload, int qos) throws MqttException {
            client.publish(topic, payload, qos, false);
        }

        MqttPublish takePublish() throws InterruptedException {
            return Optional.ofNullable(publishes.poll(2, TimeUnit.SECONDS))
                    .orElseThrow(() -> new AssertionError("No MQTT publish received"));
        }

        /** Every publish before the first one on {@code markerTopic}, which is consumed. */
        List<MqttPublish> takePublishesUntil(String markerTopic) throws InterruptedException {
            List<MqttPublish> taken = new ArrayList<>();
            MqttPublish next;
            while (!(next = takePublish()).topic().equals(markerTopic)) {
                taken.add(next);
            }
            return taken;
        }

        void assertNextPublish(String topic, byte[] payload) throws InterruptedException {
            MqttPublish next = takePublish();
            assertEquals(topic, next.topic());
            assertArrayEquals(payload, next.payload());
        }

        /** Drops the TCP connection without sending DISCONNECT, as a crashed device would. */
        void closeWithoutDisconnect() throws MqttException {
            client.disconnectForcibly(0, 0, false);
            client.close();
        }

        @Override
        public void close() throws MqttException {
            if (client.isConnected()) {
                client.disconnect();
            }
            client.close();
        }

        private static MqttConnectOptions connectOptions(boolean cleanSession) {
            MqttConnectOptions options = new MqttConnectOptions();
            options.setCleanSession(cleanSession);
            options.setConnectionTimeout(2);
            options.setKeepAliveInterval(60);
            options.setAutomaticReconnect(false);
            return options;
        }
    }

    private static final class Mqtt5TestClient implements AutoCloseable {
        private final org.eclipse.paho.mqttv5.client.MqttClient client;
        private final BlockingQueue<MqttPublish> publishes = new LinkedBlockingQueue<>();
        private boolean sessionPresent;

        private Mqtt5TestClient(org.eclipse.paho.mqttv5.client.MqttClient client) {
            this.client = client;
        }

        static Mqtt5TestClient connect(String clientId) throws org.eclipse.paho.mqttv5.common.MqttException {
            return connect(clientId, true, null);
        }

        static Mqtt5TestClient connect(String clientId, boolean cleanStart, Long sessionExpiryInterval)
                throws org.eclipse.paho.mqttv5.common.MqttException {
            return connect(clientId, connectOptions(cleanStart, sessionExpiryInterval));
        }

        // The MQTT 3 and MQTT 5 clients both define MqttMessage and MqttException.
        static Mqtt5TestClient connect(String clientId, String willTopic, byte[] willPayload, MqttProperties willProperties)
                throws org.eclipse.paho.mqttv5.common.MqttException {
            MqttConnectionOptions options = connectOptions(true, null);
            options.setWill(willTopic, new org.eclipse.paho.mqttv5.common.MqttMessage(willPayload));
            options.setWillMessageProperties(willProperties);
            return connect(clientId, options);
        }

        private static Mqtt5TestClient connect(String clientId, MqttConnectionOptions options)
                throws org.eclipse.paho.mqttv5.common.MqttException {
            org.eclipse.paho.mqttv5.client.MqttClient client =
                    new org.eclipse.paho.mqttv5.client.MqttClient(BROKER_URI, clientId, null);
            Mqtt5TestClient testClient = new Mqtt5TestClient(client);
            client.setCallback(new org.eclipse.paho.mqttv5.client.MqttCallback() {
                @Override
                public void disconnected(MqttDisconnectResponse disconnectResponse) {
                }

                @Override
                public void mqttErrorOccurred(org.eclipse.paho.mqttv5.common.MqttException exception) {
                }

                @Override
                public void messageArrived(String topic, org.eclipse.paho.mqttv5.common.MqttMessage message) {
                    testClient.publishes.add(new MqttPublish(topic, message.getPayload(), message.getQos(), message.isRetained(),
                            message.getProperties().getUserProperties()));
                }

                @Override
                public void deliveryComplete(IMqttToken token) {
                }

                @Override
                public void connectComplete(boolean reconnect, String serverURI) {
                }

                @Override
                public void authPacketArrived(int reasonCode, MqttProperties properties) {
                }
            });
            client.setTimeToWait(10_000);
            testClient.sessionPresent = client.connectWithResult(options).getSessionPresent();
            return testClient;
        }

        boolean isConnected() {
            return client.isConnected();
        }

        boolean sessionPresent() {
            return sessionPresent;
        }

        void subscribe(String topic) throws org.eclipse.paho.mqttv5.common.MqttException {
            subscribe(topic, 0);
        }

        void subscribe(String topic, int qos) throws org.eclipse.paho.mqttv5.common.MqttException {
            client.subscribe(topic, qos);
        }

        void publish(String topic, byte[] payload) throws org.eclipse.paho.mqttv5.common.MqttException {
            publish(topic, payload, 0, new MqttProperties());
        }

        void publish(String topic, byte[] payload, int qos, MqttProperties properties)
                throws org.eclipse.paho.mqttv5.common.MqttException {
            org.eclipse.paho.mqttv5.common.MqttMessage message = new org.eclipse.paho.mqttv5.common.MqttMessage(payload);
            message.setQos(qos);
            message.setProperties(properties);
            client.publish(topic, message);
        }

        MqttPublish takePublish() throws InterruptedException {
            return Optional.ofNullable(publishes.poll(2, TimeUnit.SECONDS))
                    .orElseThrow(() -> new AssertionError("No MQTT publish received"));
        }

        @Override
        public void close() throws org.eclipse.paho.mqttv5.common.MqttException {
            if (client.isConnected()) {
                client.disconnect();
            }
            client.close();
        }

        private static MqttConnectionOptions connectOptions(boolean cleanStart, Long sessionExpiryInterval) {
            MqttConnectionOptions options =
                    new MqttConnectionOptions();
            options.setCleanStart(cleanStart);
            options.setSessionExpiryInterval(sessionExpiryInterval);
            options.setConnectionTimeout(2);
            options.setKeepAliveInterval(60);
            options.setAutomaticReconnect(false);
            return options;
        }
    }
}

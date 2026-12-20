package io.floci.aws.services.iot;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class IotPolicyVariablesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static JsonNode json(String text) {
        return MAPPER.readTree(text);
    }

    @Test
    void theGeneratedTableReadsEveryVariableFromWhereTheConnectionCarriesIt() {
        JsonNode event = IotCustomAuthorizer.protocolData("example.com", "sensor-1", "user", "secret", null);
        Map<String, JsonNode> outputs = Map.of(
                "GetThingConnectivityData", json("{\"sourceIp\":\"203.0.113.7\"}"),
                "DescribeThing", json("{\"thingName\":\"sensor-1\",\"thingTypeName\":\"meter\","
                        + "\"attributes\":{\"envType\":\"prod\",\"floor\":\"3\"}}"));

        Map<String, String> variables = IotPolicyVariables.of(event, outputs, Map.of("AttachThingPrincipal", true));

        assertEquals(Map.of(
                "aws:SourceIp", "203.0.113.7",
                "iot:ClientId", "sensor-1",
                "iot:DomainName", "example.com",
                "iot:Connection.Thing.ThingName", "sensor-1",
                "iot:Connection.Thing.ThingTypeName", "meter",
                "iot:Connection.Thing.Attributes[envType]", "prod",
                "iot:Connection.Thing.Attributes[floor]", "3",
                "iot:Connection.Thing.IsAttached", "true"), variables);
        assertEquals("sensor-1", IotPolicyVariables.thingName(event));
    }

    @Test
    void aVariableTheConnectionDoesNotGiveIsLeftOut() {
        JsonNode event = IotCustomAuthorizer.protocolData(null, "sensor-1", null, null, null);

        Map<String, String> variables = IotPolicyVariables.of(event,
                Map.of("GetThingConnectivityData", json("{}")), Map.of());

        assertEquals(Map.of("iot:ClientId", "sensor-1"), variables);
    }

    @Test
    void anUnattachedThingGivesOnlyThatItIsNotAttached() {
        JsonNode event = IotCustomAuthorizer.protocolData(null, "sensor-1", null, null, null);

        Map<String, String> variables = IotPolicyVariables.of(event, Map.of(), Map.of("AttachThingPrincipal", false));

        assertEquals(Map.of("iot:ClientId", "sensor-1", "iot:Connection.Thing.IsAttached", "false"), variables);
    }

    @Test
    void aNullMemberIsLeftOut() {
        JsonNode event = IotCustomAuthorizer.protocolData(null, "sensor-1", null, null, null);

        Map<String, String> variables = IotPolicyVariables.of(event,
                Map.of("DescribeThing", json("{\"thingName\":\"sensor-1\",\"thingTypeName\":null,\"attributes\":null}")),
                Map.of());

        assertEquals(Map.of("iot:ClientId", "sensor-1", "iot:Connection.Thing.ThingName", "sensor-1"), variables);
    }

    @Test
    void aConnectionWithoutAClientIdNamesNoThing() {
        assertNull(IotPolicyVariables.thingName(IotCustomAuthorizer.protocolData(null, null, null, null, null)));
    }

    @Test
    void aTableWithoutAThingFieldOrVariablesIsRefused() {
        assertThrows(IllegalStateException.class, () -> new IotPolicyVariables(json("{\"variables\":{}}")));
        assertThrows(IllegalStateException.class,
                () -> new IotPolicyVariables(json("{\"thing\":{\"event\":\"mqtt.clientId\"},\"variables\":{}}")));
    }
}

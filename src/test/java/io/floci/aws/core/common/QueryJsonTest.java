package io.floci.aws.core.common;

import io.floci.core.xml.XmlBuilder;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;

class QueryJsonTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void readsNestedMembersAndListsInTheOrderOfTheirNumbers() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Policy.Metrics.member.10.Name", "last");
        params.putSingle("Policy.Metrics.member.2.Name", "first");
        params.putSingle("Policy.Count", "3");
        params.putSingle("Policy.On", "true");

        JsonNode read = QueryJson.read(params, MAPPER, name -> switch (name) {
            case "Count" -> "integer";
            case "On" -> "boolean";
            default -> "string";
        });

        assertEquals(MAPPER.readTree("""
                {"Policy": {"Metrics": [{"Name": "first"}, {"Name": "last"}], "Count": 3, "On": true}}"""), read);
    }

    @Test
    void leavesOutANameNestedDeeperThanAnyShape() {
        MultivaluedMap<String, String> params = new MultivaluedHashMap<>();
        params.putSingle("Policy" + ".a".repeat(100_000), "deep");
        params.putSingle("Name", "web");

        assertEquals(MAPPER.readTree("""
                {"Name": "web"}"""), QueryJson.read(params, MAPPER, name -> "string"));
    }

    @Test
    void writesAReplacementForACharacterXmlCannotCarry() {
        assertEquals("<P><Name>a\uFFFDb&amp;</Name></P>",
                written(MAPPER.createObjectNode().put("Name", "a\u0001b&"), false));
    }

    @Test
    void writesListsAsMembersAndEachScalarAsTheTextGivenForItsName() {
        JsonNode value = MAPPER.readTree("""
                {"Metrics": [{"Name": "a"}], "Names": ["b"], "Target": 40.0}""");

        assertEquals("<P><Metrics><member><Name>a</Name></member></Metrics><Names><member>b</member></Names>"
                + "<Target>40.0</Target></P>", written(value, false));
        assertEquals("<P><Metrics><member><Name>Name=a</Name></member></Metrics>"
                + "<Names><member>Names=b</member></Names><Target>Target=40.0</Target></P>", written(value, true));
    }

    private static String written(JsonNode value, boolean named) {
        XmlBuilder xml = new XmlBuilder();
        if (named) {
            QueryJson.write(xml, "P", value, (name, scalar) -> name + "=" + scalar.asString());
        } else {
            QueryJson.write(xml, "P", value);
        }
        return xml.build();
    }
}

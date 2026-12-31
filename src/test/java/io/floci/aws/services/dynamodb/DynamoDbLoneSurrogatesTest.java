package io.floci.aws.services.dynamodb;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

class DynamoDbLoneSurrogatesTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void replacesLoneSurrogatesInStringAndSetValues() throws Exception {
        JsonNode request = mapper.readTree(
                "{\"Item\":{\"a\":{\"S\":\"\\udc00x\\ud801\"},\"l\":{\"SS\":[\"\\ud800\"]}}}");

        JsonNode replaced = DynamoDbLoneSurrogates.replace(request);

        assertEquals("?x?", replaced.path("Item").path("a").path("S").asString());
        assertEquals("?", replaced.path("Item").path("l").path("SS").get(0).asString());
    }

    @Test
    void keepsWhatComesBeforeTheFirstReplacement() throws Exception {
        JsonNode request = mapper.readTree("{\"a\":\"kept\",\"l\":[\"first\",\"\\ud800\"],\"z\":\"last\"}");

        assertEquals(mapper.readTree("{\"a\":\"kept\",\"l\":[\"first\",\"?\"],\"z\":\"last\"}"),
                DynamoDbLoneSurrogates.replace(request));
    }

    @Test
    void keepsARequestWithoutLoneSurrogatesAsItIs() throws Exception {
        JsonNode request = mapper.readTree("{\"Item\":{\"pk\":{\"S\":\"\\ud83d\\ude00\"}}}");

        assertSame(request, DynamoDbLoneSurrogates.replace(request));
    }
}

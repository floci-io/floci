package io.floci.aws.compat;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FixtureLoaderTest {

    @Test
    void load_signUpHappy_returnsCanonicalShape() throws Exception {
        JsonNode fixture = FixtureLoader.load("sign-up.happy");

        assertEquals("sign-up.happy", fixture.path("name").asString());
        JsonNode response = fixture.path("response");
        assertFalse(response.isMissingNode(), "response present");
        assertFalse(response.path("UserConfirmed").asBoolean(true), "UserConfirmed=false on real AWS");
        JsonNode cdd = response.path("CodeDeliveryDetails");
        assertEquals("EMAIL", cdd.path("DeliveryMedium").asString());
        assertEquals("email", cdd.path("AttributeName").asString());
        assertTrue(cdd.path("Destination").asString().contains("@"), "destination is masked email");
    }

    @Test
    void load_codeMismatchError_returnsErrorShape() throws Exception {
        JsonNode fixture = FixtureLoader.load("confirm-sign-up.error.code-mismatch");

        JsonNode error = fixture.path("error");
        assertFalse(error.isMissingNode());
        assertEquals("CodeMismatchException", error.path("name").asString());
        assertEquals(400, error.path("$metadata").path("httpStatusCode").asInt());
    }

    @Test
    void normalize_stripsVolatileFields() throws Exception {
        JsonNode fixture = FixtureLoader.load("sign-up.happy");
        JsonNode response = fixture.path("response");
        assertNotNull(response.get("$metadata"));

        FixtureLoader.normalize(response);

        // Volatile fields removed from the response
        assertTrue(response.path("$metadata").isMissingNode(), "$metadata removed");
        assertTrue(response.path("UserSub").isMissingNode(), "UserSub removed");
        // Structural fields preserved
        assertFalse(response.path("CodeDeliveryDetails").isMissingNode(), "CDD preserved");
        assertFalse(response.path("UserConfirmed").isMissingNode(), "UserConfirmed preserved");
    }
}

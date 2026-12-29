package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.instanceOf;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class VendoredResourcesTest {

    private static final String PRESENT = "aws/iam-authorized-actions.json";

    @Test
    void aPresentResourceIsHandedToTheParser() {
        int firstByte = VendoredResources.read(PRESENT, "test map", in -> in.read());

        assertEquals('{', firstByte);
    }

    @Test
    void aMissingResourceIsABuildDefect() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> VendoredResources.read("aws/absent.json", "test map", in -> in.read()));

        assertEquals("test map resource not found: aws/absent.json", e.getMessage());
    }

    @Test
    void anUnreadableResourceKeepsItsCause() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> VendoredResources.read(PRESENT, "test map", in -> {
                    throw new IOException("truncated");
                }));

        assertThat(e.getMessage(), containsString(PRESENT));
        assertThat(e.getCause(), instanceOf(IOException.class));
    }

    @Test
    void aSentenceIsWordedInOnePassAndAPlaceNothingFillsIsADefect() {
        assertEquals("call '{other}' $1 refused", VendoredResources.worded(PRESENT, "call '{name}' {cost} refused",
                Map.of("name", "{other}", "cost", "$1")));

        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> VendoredResources.worded(PRESENT, "call {name}", Map.of()));

        assertEquals(PRESENT + " words {name}, which nothing fills", e.getMessage());
    }

    @Test
    void aFieldOfAnotherKindIsADefectNamingTheResourceAndTheField() {
        JsonNode node = JacksonConfig.jsonMapper().readTree("""
                {"code": "AccessDenied", "empty": "", "status": 403, "asCaller": false}
                """);

        assertAll(
                () -> assertEquals("AccessDenied", VendoredResources.text(PRESENT, node, "code")),
                () -> assertEquals(403, VendoredResources.number(PRESENT, node, "status")),
                () -> assertFalse(VendoredResources.flag(PRESENT, node, "asCaller")),
                () -> assertEquals(PRESENT + " gives empty that is no text", assertThrows(IllegalStateException.class,
                        () -> VendoredResources.text(PRESENT, node, "empty")).getMessage()),
                () -> assertEquals(PRESENT + " gives code that is no number", assertThrows(IllegalStateException.class,
                        () -> VendoredResources.number(PRESENT, node, "code")).getMessage()),
                () -> assertEquals(PRESENT + " gives status that is no flag", assertThrows(IllegalStateException.class,
                        () -> VendoredResources.flag(PRESENT, node, "status")).getMessage()),
                () -> assertEquals(PRESENT + " gives absent that is no flag", assertThrows(IllegalStateException.class,
                        () -> VendoredResources.flag(PRESENT, node, "absent")).getMessage()));
    }
}

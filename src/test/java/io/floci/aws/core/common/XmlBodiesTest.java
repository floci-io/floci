package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class XmlBodiesTest {

    @ParameterizedTest
    @ValueSource(strings = {"<A><B>b</B>", "<A><B>b</B", "<A><B>b</A>", "<A/><", "<A/><B/>", "text", "{}"})
    void aBodyThatIsNotOneWholeDocumentIsMalformed(String body) {
        assertTrue(XmlBodies.isMalformed(body));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " \n", "<A/>", "<?xml version=\"1.0\"?>\n<A xmlns=\"u\"><B>b</B></A>\n"})
    void aWholeDocumentOrNoBodyIsNotMalformed(String body) {
        assertFalse(XmlBodies.isMalformed(body));
    }

    @Test
    void aDeeplyNestedCutOffBodyIsMalformed() {
        assertTrue(XmlBodies.isMalformed("<a>".repeat(200_000)));
    }
}

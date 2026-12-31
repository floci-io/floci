package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

class XmlCharactersTest {

    @Test
    void firstDisallowedIsMinusOneWhenEveryCharacterIsAllowed() {
        String text = codePoints(0x9, 0xA, 0xD, 0x20, 0x7F, 0x85, 0xD7FF, 0xE000, 0xFFFD, 0x10000, 0x10FFFF);

        assertEquals(-1, XmlCharacters.firstDisallowed(text));
    }

    @ParameterizedTest
    @ValueSource(ints = {0x0, 0x8, 0xB, 0xC, 0x1F, 0xD800, 0xDFFF, 0xFFFE, 0xFFFF})
    void firstDisallowedNamesTheFirstCharacterOutsideTheSet(int c) {
        String text = codePoints('a', c, 0x1);

        assertEquals(c, XmlCharacters.firstDisallowed(text));
    }

    private static String codePoints(int... codePoints) {
        return new String(codePoints, 0, codePoints.length);
    }
}

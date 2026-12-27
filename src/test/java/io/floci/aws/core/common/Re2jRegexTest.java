package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class Re2jRegexTest {

    @Test
    void countsHexEscapesUnicodeClassesRepeatsAndGroups() {
        assertEquals(200, Re2jRegex.size("\\x{61}{200}", 10_000L, 1000));
        assertEquals(Re2jRegex.UNICODE_CLASS_SIZE, Re2jRegex.size("\\pL", 10_000L, 1000));
        assertEquals(1 + Re2jRegex.UNICODE_CLASS_SIZE, Re2jRegex.size("[\\pL]", 10_000L, 1000));
        assertEquals(8, Re2jRegex.size("a{2,5}", 10_000L, 1000));
        assertEquals(3, Re2jRegex.size("()", 10_000L, 1000));
        assertEquals(5, Re2jRegex.size("(|)", 10_000L, 1000));
        assertEquals(1, Re2jRegex.size("(?:a)", 10_000L, 1000));
        assertEquals(3, Re2jRegex.size("(?P<x>a)", 10_000L, 1000));
    }

    @Test
    void findsTheEndOfAnEscapeQuotedBlockOrCharacterClass() {
        assertEquals(3, Re2jRegex.literalOrClassEnd("a\\*b", 1));
        assertEquals(6, Re2jRegex.literalOrClassEnd("\\Qa*\\E|b", 0));
        assertEquals(5, Re2jRegex.literalOrClassEnd("[]|*]*", 0));
        assertEquals(2, Re2jRegex.literalOrClassEnd("[a", 0));
        assertEquals(1, Re2jRegex.literalOrClassEnd("a*", 1));
    }

    @Test
    void enforcesCustomMaxSize() {
        assertEquals(200, Re2jRegex.size("\\x{61}{200}", 200L, 1000));

        IllegalArgumentException overBound = assertThrows(IllegalArgumentException.class,
                () -> Re2jRegex.size("\\x{61}{201}", 200L, 1000));
        assertEquals("expression too large", overBound.getMessage());

        IllegalArgumentException nestedRepeats = assertThrows(IllegalArgumentException.class,
                () -> Re2jRegex.size("((a{100}){100}){100}", 10_000L, 1000));
        assertEquals("expression too large", nestedRepeats.getMessage());
    }

    @Test
    void enforcesCustomMaxHeight() {
        assertEquals(7, Re2jRegex.size("(((a)))", 10_000L, 4));

        IllegalArgumentException tooDeep = assertThrows(IllegalArgumentException.class,
                () -> Re2jRegex.size("((((a))))", 10_000L, 4));
        assertEquals("expression nests too deeply", tooDeep.getMessage());
    }
}

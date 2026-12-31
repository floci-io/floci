package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpHeaderFieldsTest {

    @ParameterizedTest
    @ValueSource(strings = {
            "a\r\nSet-Cookie: session=x", "a\r\n folded", "a\r\n\tfolded", "a\rb", "a\nb", "a\u0000b",
            "a\u0001b", "a\u001fb", "a\u007fb"
    })
    void refusesAValueWithAControlCharacterOtherThanTab(String value) {
        assertFalse(HttpHeaderFields.isValidValue(value));
        assertFalse(HttpHeaderFields.isValid("X-Echo", value));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "", "plain", "a\tb", "session=x; Expires=Wed, 21 Oct 2026 07:28:00 GMT; Path=/",
            "attachment; filename=\"r.csv\"", "café", "€ 5", "~!@#$%^&*()_+{}|:\"<>?`-=[]\\;',./"
    })
    void acceptsAValueWithNoControlCharacterButTab(String value) {
        assertTrue(HttpHeaderFields.isValidValue(value));
        assertTrue(HttpHeaderFields.isValid("X-Echo", value));
    }

    @Test
    void refusesAMissingValue() {
        assertFalse(HttpHeaderFields.isValidValue(null));
    }

    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"X Echo", "X-Echo:", "X-Echo\r\nX-Injected", "(X)", "X/Y", "café", "X\tY"})
    void refusesANameThatIsNotAToken(String name) {
        assertFalse(HttpHeaderFields.isValidName(name));
        assertFalse(HttpHeaderFields.isValid(name, "plain"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"X-Echo", "x-amz-meta-a_b", "Set-Cookie", "!#$%&'*+.^_`|~09AZaz-"})
    void acceptsATokenName(String name) {
        assertTrue(HttpHeaderFields.isValidName(name));
    }

    // tchar of RFC 9110, section 5.6.2: the 15 characters it lists, DIGIT and ALPHA.
    @Test
    void aNameHoldsOnlyTheTokenCharactersOfRfc9110() {
        StringBuilder accepted = new StringBuilder();
        for (int c = Character.MIN_VALUE; c <= Character.MAX_VALUE; c++) {
            if (HttpHeaderFields.isValidName((char) c + "a" + (char) c)) {
                accepted.append((char) c);
            }
        }
        assertEquals("!#$%&'*+-.0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZ^_`abcdefghijklmnopqrstuvwxyz|~",
                accepted.toString());
    }
}

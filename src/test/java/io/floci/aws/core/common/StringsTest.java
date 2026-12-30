package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class StringsTest {

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", " ", "\t\n"})
    void blankToNullReadsAMissingOrBlankValueAsNull(String value) {
        assertNull(Strings.blankToNull(value));
    }

    @Test
    void blankToNullKeepsAValueWithTextAsItIs() {
        assertEquals(" padded ", Strings.blankToNull(" padded "));
    }
}

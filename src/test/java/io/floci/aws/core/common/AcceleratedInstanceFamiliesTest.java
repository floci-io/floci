package io.floci.aws.core.common;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AcceleratedInstanceFamiliesTest {

    @ParameterizedTest
    @ValueSource(strings = {"g4dn", "g4ad", "g5", "g5g", "g6e", "g6f", "gr6", "gr6f", "p3", "p3dn", "p4d", "p5en",
            "p6-b200", "p6e-gb200", "inf1", "inf2", "trn1", "trn1n", "trn2"})
    void acceleratedFamiliesAreRecognised(String family) {
        assertTrue(AcceleratedInstanceFamilies.isAccelerated(family), family);
    }

    @ParameterizedTest
    @ValueSource(strings = {"t3", "m5", "c7i", "i3", "r6g", "gp3", "geospatial", "g", "p", "inf", "trn", "gx5", "G5"})
    void otherFamiliesAndLookAlikesAreNot(String family) {
        // A family is its letters followed by a generation digit, so a name that only starts with
        // g or p (gp3, geospatial) is not accelerated, and AWS names are exact lower-case tokens.
        assertFalse(AcceleratedInstanceFamilies.isAccelerated(family), family);
    }

    @ParameterizedTest
    @NullAndEmptySource
    void missingFamilyIsNotAccelerated(String family) {
        assertFalse(AcceleratedInstanceFamilies.isAccelerated(family));
    }
}

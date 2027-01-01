package io.floci.aws.services.transcribe;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.assertTrue;

class VocabularyKindTest {

    /** A reset tells by the start of a store's file name whose storage mode decides whether the file stays. */
    @ParameterizedTest
    @EnumSource
    void theStoresAreNamedAfterTheService(VocabularyKind kind) {
        assertTrue(kind.store().startsWith("transcribe"), kind.store());
    }
}

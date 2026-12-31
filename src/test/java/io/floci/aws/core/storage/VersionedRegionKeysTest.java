package io.floci.aws.core.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class VersionedRegionKeysTest {

    @Test
    void framesArbitraryRegionsWithoutConsumingTheLogicalKey() {
        List<String> regions = List.of("us-east-1", "lab-cd-1", "lab/a", "x:y", "é-1", "😀");
        List<String> keys = List.of("", "plain", "us-east-1/item", "1:x/marker", "lab/a/b:c", "\u0000");
        for (String region : regions) {
            for (String key : keys) {
                String prefix = VersionedRegionKeys.INSTANCE.prefix(region);
                String stored = prefix + key;
                assertEquals(Optional.of(region), VersionedRegionKeys.INSTANCE.scopeOf(stored));
                assertEquals(key, stored.substring(prefix.length()));
                for (String other : regions) {
                    assertEquals(region.equals(other), stored.startsWith(VersionedRegionKeys.INSTANCE.prefix(other)));
                }
            }
        }
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "us-east-1/key", "0:/key", "01:x/key", "-1:x/key", "1:x", "1:xy/key",
            "2:x/key", "1:x?key", "2147483648:x/key", "99999999999:x/key", "1.0:x/key"})
    void malformedFramesCannotBecomeDefaultRegionKeys(String key) {
        assertTrue(VersionedRegionKeys.INSTANCE.scopeOf(key).isEmpty());
        assertThrows(IllegalStateException.class, () -> VersionedRegionKeys.INSTANCE.requireScope(key));
    }
}

package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.PointInTimeChange;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PackedJsonTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final PackedJson<PointInTimeChange> json =
            new PackedJson<>(MAPPER, PointInTimeChange.class, BlockCompression.gzip(Deflater.BEST_SPEED));

    @Test
    void theValuesComeBackInTheirOrder() {
        List<PointInTimeChange> changes = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            ObjectNode item = MAPPER.createObjectNode();
            item.putObject("pk").put("S", "k" + i);
            item.putObject("text").put("S", "line\nquote\" \u017elu\u0165 \ud83d\ude00 lone \ud800 end");
            item.putObject("n").put("N", "1.50");
            item.putObject("nothing").put("NULL", true);
            changes.add(new PointInTimeChange(i, Instant.ofEpochMilli(i), "k" + i, i % 5 == 0 ? null : item));
        }

        byte[] packed = json.pack(changes);

        assertEquals(changes.stream().map(MAPPER::writeValueAsString).toList(),
                json.unpack(packed).stream().map(MAPPER::writeValueAsString).toList());
        assertTrue(packed.length < MAPPER.writeValueAsBytes(changes).length / 4, () -> "packed: " + packed.length);
    }

    @Test
    void nothingPacksToNothing() {
        assertEquals(List.of(), json.unpack(json.pack(List.of())));
    }

    @Test
    void bytesThatAreCutOffAreRefused() {
        byte[] packed = json.pack(List.of(new PointInTimeChange(1, Instant.EPOCH, "k", null)));

        assertThrows(UncheckedIOException.class, () -> json.unpack(new byte[0]));
        assertThrows(RuntimeException.class, () -> json.unpack(Arrays.copyOf(packed, packed.length / 2)));
    }
}

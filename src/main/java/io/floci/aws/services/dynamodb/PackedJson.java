package io.floci.aws.services.dynamodb;

import tools.jackson.databind.MappingIterator;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.util.List;

/** Packs objects or strings that are kept but seldom read, as compressed JSON, one value after the other. */
final class PackedJson<T> {

    /** What a block should take before it is packed. Larger ones hardly pack better: deflate looks back 32 KiB. */
    static final int BLOCK_BYTES = 64 * 1024;

    private final ObjectMapper mapper;
    private final Class<T> type;
    private final BlockCompression compression;

    PackedJson(ObjectMapper mapper, Class<T> type, BlockCompression compression) {
        this.mapper = mapper;
        this.type = type;
        this.compression = compression;
    }

    byte[] pack(List<T> values) {
        ByteArrayOutputStream json = new ByteArrayOutputStream();
        for (T value : values) {
            json.writeBytes(mapper.writeValueAsBytes(value));
        }
        return compress(json.toByteArray());
    }

    /** @param json the values as JSON, one after the other */
    byte[] compress(byte[] json) {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (OutputStream block = compression.compress(packed)) {
            block.write(json);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return packed.toByteArray();
    }

    List<T> unpack(byte[] packed) {
        try (InputStream json = compression.decompress(new ByteArrayInputStream(packed));
             MappingIterator<T> values = mapper.readerFor(type).readValues(json)) {
            return values.readAll();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

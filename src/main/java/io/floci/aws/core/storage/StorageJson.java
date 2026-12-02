package io.floci.aws.core.storage;

import io.floci.aws.core.common.JacksonConfig;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.cfg.DateTimeFeature;
import tools.jackson.databind.json.JsonMapper;

/**
 * The JSON form the file storages keep records in: Java time types, written as ISO-8601 text rather than numbers.
 * Their mappers are built here, and so are copies of a record through that form.
 */
public final class StorageJson {

    private static final ObjectMapper COPIES = mapper();

    private StorageJson() {
    }

    /** A mapper that reads and writes records as the file storages do. */
    public static ObjectMapper mapper() {
        return builder().build();
    }

    /** A builder of {@link #mapper()}, for a storage that writes its file differently (indented). */
    static JsonMapper.Builder builder() {
        return JacksonConfig.jsonMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS);
    }

    /** As {@link #mapper()}, in CBOR, as the write-ahead log's records are. */
    static ObjectMapper cborMapper() {
        return JacksonConfig.cborMapperBuilder().disable(DateTimeFeature.WRITE_DATES_AS_TIMESTAMPS).build();
    }

    /**
     * A copy of {@code record} through its stored form: a record of its own, as storage would read it back, so
     * changing one doesn't change the other.
     */
    @SuppressWarnings("unchecked")
    public static <V> V copy(V record) {
        return (V) COPIES.convertValue(record, record.getClass());
    }
}

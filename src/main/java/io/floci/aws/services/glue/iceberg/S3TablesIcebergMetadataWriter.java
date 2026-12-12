package io.floci.aws.services.glue.iceberg;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3tables.IcebergTableMetadataWriter;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The first metadata file of a table S3 Tables' {@code CreateTable} describes with {@code metadata.iceberg}, as S3
 * Tables writes it: the format version its {@code format-version} property names (2 unless given, or 3), the
 * schema's fields numbered from 1 in order, unpartitioned and unsorted, and its other properties with the Parquet
 * compression codec S3 Tables sets unless one is given. Like S3 Tables, it refuses with the one
 * {@code BadRequestException} a request without a schema, a field without a name or a type, a name given twice, ids
 * given for some fields only or given twice, a type that is not an Iceberg primitive of the table's format version, a
 * decimal precision above 38 or below its scale, a {@code fixed} length of 0, and a required {@code unknown} field.
 * A format version 1 table, which S3 Tables also creates, is checked the same way but gets no file: the metadata
 * written here has the version 2 layout, so the table is left without metadata until a client commits some.
 */
@ApplicationScoped
public class S3TablesIcebergMetadataWriter implements IcebergTableMetadataWriter {

    static final String COMPRESSION_CODEC = "write.parquet.compression-codec";
    static final String DEFAULT_COMPRESSION_CODEC = "zstd";
    static final String INVALID_METADATA = "The specified metadata is not valid";
    private static final String FORMAT_VERSION = "format-version";
    private static final int UNWRITTEN_FORMAT_VERSION = 1;
    private static final String UNKNOWN = "unknown";
    private static final int MAX_DECIMAL_PRECISION = 38;
    private static final Set<String> PRIMITIVE_TYPES = Set.of("boolean", "int", "long", "float", "double", "date",
            "time", "timestamp", "timestamptz", "string", "uuid", "binary");
    private static final Set<String> V3_PRIMITIVE_TYPES = Set.of("timestamp_ns", "timestamptz_ns", "variant",
            UNKNOWN, "geometry", "geography");
    private static final Pattern DECIMAL = Pattern.compile("decimal\\(\\s*(\\d{1,9})\\s*,\\s*(\\d{1,9})\\s*\\)");
    private static final Pattern FIXED = Pattern.compile("fixed\\[\\s*(\\d{1,9})\\s*\\]");

    private final S3Service s3;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Inject
    public S3TablesIcebergMetadataWriter(S3Service s3, ObjectMapper mapper) {
        this(s3, mapper, Clock.systemUTC());
    }

    S3TablesIcebergMetadataWriter(S3Service s3, ObjectMapper mapper, Clock clock) {
        this.s3 = s3;
        this.mapper = mapper;
        this.clock = clock;
    }

    @Override
    public String writeInitialMetadata(String warehouseLocation, Map<?, ?> iceberg) {
        ObjectNode request = createRequest(iceberg);
        if (request.path("properties").path(FORMAT_VERSION).asInt() == UNWRITTEN_FORMAT_VERSION) {
            return null;
        }
        String location = IcebergGlueTables.stripTrailingSlash(warehouseLocation);
        ObjectNode metadata = IcebergTableMetadata.forCreate(request, location, clock.millis());
        metadata.withObject("properties").remove(FORMAT_VERSION);
        String metadataLocation = location + "/metadata/00000-" + UUID.randomUUID() + ".metadata.json";
        IcebergGlueTables.S3Location target = IcebergGlueTables.s3Location(metadataLocation);
        byte[] json;
        try {
            json = mapper.writeValueAsString(metadata).getBytes(StandardCharsets.UTF_8);
        } catch (JacksonException e) {
            throw new AwsException("InternalServerErrorException", "Cannot serialize table metadata: "
                    + e.getMessage(), 500);
        }
        s3.putObject(target.bucket(), target.key(), json, "application/json", null);
        return metadataLocation;
    }

    /**
     * The {@code CreateTableRequest} {@code metadata.iceberg} amounts to. Its fields are numbered from 1 in order, as
     * S3 Tables numbers them whatever ids the request gives.
     */
    private ObjectNode createRequest(Map<?, ?> iceberg) {
        Map<String, String> properties = properties(iceberg.get("properties"));
        int formatVersion = formatVersion(properties.get(FORMAT_VERSION));
        if (!(iceberg.get("schema") instanceof Map<?, ?> schema) || !(schema.get("fields") instanceof List<?> given)) {
            throw invalid();
        }
        ObjectNode request = mapper.createObjectNode();
        ArrayNode fields = request.putObject("schema").put("type", "struct").put("schema-id", 0).putArray("fields");
        requireIdsGivenForAllOrNone(given);
        Set<String> names = new HashSet<>();
        int id = 0;
        for (Object element : given) {
            id++;
            if (!(element instanceof Map<?, ?> field) || !(field.get("name") instanceof String name)
                    || name.isBlank() || !names.add(name) || !(field.get("type") instanceof String type)) {
                throw invalid();
            }
            Object required = field.get("required");
            if (required != null && !(required instanceof Boolean)) {
                throw invalid();
            }
            String icebergType = primitiveType(type, formatVersion);
            if (Boolean.TRUE.equals(required) && UNKNOWN.equals(icebergType)) {
                throw invalid();
            }
            fields.addObject()
                    .put("id", id)
                    .put("name", name)
                    .put("required", Boolean.TRUE.equals(required))
                    .put("type", icebergType);
        }
        ObjectNode requestProperties = request.putObject("properties");
        properties.forEach(requestProperties::put);
        requestProperties.put(FORMAT_VERSION, formatVersion);
        if (!properties.containsKey(COMPRESSION_CODEC)) {
            requestProperties.put(COMPRESSION_CODEC, DEFAULT_COMPRESSION_CODEC);
        }
        return request;
    }

    private static Map<String, String> properties(Object given) {
        Map<String, String> properties = new LinkedHashMap<>();
        if (given == null) {
            return properties;
        }
        if (!(given instanceof Map<?, ?> map)) {
            throw invalid();
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String key) || !(entry.getValue() instanceof String value)) {
                throw invalid();
            }
            properties.put(key, value);
        }
        return properties;
    }

    private static int formatVersion(String given) {
        if (given == null) {
            return IcebergTableMetadata.DEFAULT_FORMAT_VERSION;
        }
        return switch (given.trim()) {
            case "1" -> 1;
            case "2" -> 2;
            case "3" -> 3;
            default -> throw invalid();
        };
    }

    /** Ids a request gives for some fields only, or for two fields alike, are refused; ids given for all are not kept. */
    private static void requireIdsGivenForAllOrNone(List<?> fields) {
        Set<Object> ids = new HashSet<>();
        int given = 0;
        for (Object element : fields) {
            Object id = element instanceof Map<?, ?> field ? field.get("id") : null;
            if (id != null) {
                if (!(id instanceof Integer || id instanceof Long) || !ids.add(((Number) id).longValue())) {
                    throw invalid();
                }
                given++;
            }
        }
        if (given != 0 && given != fields.size()) {
            throw invalid();
        }
    }

    /** The Iceberg primitive {@code type} names, as Iceberg writes it, when the table's format version has it. */
    private static String primitiveType(String type, int formatVersion) {
        String lower = type.trim().toLowerCase(Locale.ROOT);
        if (PRIMITIVE_TYPES.contains(lower) || formatVersion >= 3 && V3_PRIMITIVE_TYPES.contains(lower)) {
            return lower;
        }
        Matcher decimal = DECIMAL.matcher(lower);
        if (decimal.matches()) {
            int precision = Integer.parseInt(decimal.group(1));
            int scale = Integer.parseInt(decimal.group(2));
            if (precision < 1 || precision > MAX_DECIMAL_PRECISION || scale > precision) {
                throw invalid();
            }
            return "decimal(" + precision + ", " + scale + ")";
        }
        Matcher fixed = FIXED.matcher(lower);
        if (fixed.matches()) {
            int length = Integer.parseInt(fixed.group(1));
            if (length < 1) {
                throw invalid();
            }
            return "fixed[" + length + "]";
        }
        throw invalid();
    }

    private static AwsException invalid() {
        return new AwsException("BadRequestException", INVALID_METADATA, 400);
    }
}

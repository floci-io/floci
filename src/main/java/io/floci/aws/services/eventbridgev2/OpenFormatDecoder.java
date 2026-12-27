package io.floci.aws.services.eventbridgev2;

import com.google.protobuf.CodedInputStream;
import com.google.protobuf.Descriptors;
import com.google.protobuf.DynamicMessage;
import com.google.protobuf.util.JsonFormat;
import com.squareup.wire.schema.internal.parser.ProtoParser;
import io.apicurio.registry.utils.protobuf.schema.FileDescriptorUtils;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService.VersionWithSchema;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.io.Decoder;
import org.apache.avro.io.DecoderFactory;
import org.apache.avro.io.ResolvingDecoder;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads the Avro and Protobuf entries of {@code PutRawEvents}: the bytes are in the Glue wire format and the schema
 * version they name is looked up in the Glue Schema Registry Floci emulates, or they are in the Confluent wire format
 * and the schema is fetched from the Confluent registry the request names.
 */
@ApplicationScoped
public class OpenFormatDecoder {
    private static final Logger LOG = Logger.getLogger(OpenFormatDecoder.class);
    private static final String GLUE_REGISTRY = "Glue";
    private static final int HEADER_LENGTH = 18;
    private static final byte VERSION = 3;
    private static final byte UNCOMPRESSED = 0;
    private static final byte ZLIB = 5;
    private static final String CONFLUENT_REGISTRY = "Confluent";
    private static final int CONFLUENT_HEADER_LENGTH = 5;

    private final GlueSchemaRegistryService glue;
    private final IamEnforcementFilter iamEnforcementFilter;
    private final ConfluentSchemaRegistry confluent;
    private final EventBridgeService events;
    private final RegionResolver regionResolver;

    @Inject
    public OpenFormatDecoder(GlueSchemaRegistryService glue, IamEnforcementFilter iamEnforcementFilter,
                             ConfluentSchemaRegistry confluent, EventBridgeService events,
                             RegionResolver regionResolver) {
        this.glue = glue;
        this.iamEnforcementFilter = iamEnforcementFilter;
        this.confluent = confluent;
        this.events = events;
        this.regionResolver = regionResolver;
    }

    private record FetchKey(String registryUri, String connectionArn, int schemaId) {
    }

    /** A reader for the entries of one request: a schema it fetched from a Confluent registry is fetched once. */
    RawEvents.OpenFormat reader(String region, String authorization) {
        Map<FetchKey, ConfluentSchemaRegistry.Result> fetched = new HashMap<>();
        return (registry, contentType, data) -> read(registry, contentType, data, region, authorization, fetched);
    }

    RawEvents.Entry read(JsonNode registry, String contentType, byte[] data, String region, String authorization) {
        return reader(region, authorization).read(registry, contentType, data);
    }

    private RawEvents.Entry read(JsonNode registry, String contentType, byte[] data, String region,
                                 String authorization, Map<FetchKey, ConfluentSchemaRegistry.Result> fetched) {
        if (registry.isMissingNode() || registry.isNull()) {
            return RawEvents.Entry.refused("SchemaRegistryConfiguration is required for open-format events");
        }
        String uri = JsonNodes.asText(registry.path("RegistryUri"));
        if (uri.startsWith("https://")) {
            return readConfluent(registry, uri, contentType, data, region, authorization, fetched);
        }
        if (!region.equals(AwsArnUtils.parse(uri).region())) {
            return RawEvents.Entry.refused("Cross-region registry ARN not supported. Expected region: " + region);
        }
        if (data.length < HEADER_LENGTH || data[0] != VERSION || data[1] != UNCOMPRESSED && data[1] != ZLIB) {
            return RawEvents.Entry.refused("Malformed Glue wire format");
        }
        ByteBuffer header = ByteBuffer.wrap(data, 2, 16);
        String schemaId = new UUID(header.getLong(), header.getLong()).toString();
        byte[] body = Arrays.copyOfRange(data, HEADER_LENGTH, data.length);
        if (data[1] == ZLIB) {
            Optional<byte[]> inflated = inflate(body);
            if (inflated.isEmpty()) {
                return RawEvents.Entry.refused("Malformed payload");
            }
            body = inflated.get();
        }
        Optional<VersionWithSchema> found = glue.findSchemaVersion(schemaId, region);
        Map<String, String> resources = found.map(f -> Map.of("registry", f.schema().getRegistryArn(),
                "schema", f.version().getSchemaArn())).orElse(Map.of("registry", "*", "schema", "*"));
        if (!mayRead(GLUE_REGISTRY, resources, authorization)) {
            return RawEvents.Entry.refusedCounted(accessDenied(schemaId), data.length);
        }
        if (found.isEmpty()) {
            return RawEvents.Entry.refusedCounted("Schema not found in registry: " + schemaId, data.length);
        }
        boolean avro = RawEvents.AVRO.equals(contentType);
        if (!found.get().version().getDataFormat().equals(avro ? "AVRO" : "PROTOBUF")) {
            return RawEvents.Entry.refusedCounted(formatMismatch(contentType), data.length);
        }
        String definition = found.get().version().getSchemaDefinition();
        Decoded decoded = avro
                ? decodeAvro(definition, body, nonConforming(true))
                : decodeProtobuf(definition, body, nonConforming(false), OpenFormatDecoder::glueMessage);
        return finished(decoded, avro, data.length, schemaId, GLUE_REGISTRY);
    }

    private RawEvents.Entry readConfluent(JsonNode registry, String uri, String contentType, byte[] data,
                                          String region, String authorization,
                                          Map<FetchKey, ConfluentSchemaRegistry.Result> fetched) {
        JsonNode configuration = registry.path("ConfluentPublicRegistryConfiguration");
        if (configuration.isMissingNode() || configuration.isNull()) {
            return RawEvents.Entry.refused("ConfluentPublicRegistryConfiguration is required when RegistryUri is a URL");
        }
        String connectionArn = JsonNodes.asText(configuration.path("ConnectionArn"));
        AwsArnUtils.Arn connectionParts = AwsArnUtils.parse(connectionArn);
        if (!regionResolver.getAccountId().equals(connectionParts.accountId())) {
            return RawEvents.Entry.refused("ConnectionArn must belong to the calling account");
        }
        if (!region.equals(connectionParts.region())) {
            return RawEvents.Entry.refused("Cross-region ConnectionArn not supported. Expected region: " + region);
        }
        if (data.length < CONFLUENT_HEADER_LENGTH) {
            return RawEvents.Entry.refused("Malformed Confluent wire format: payload shorter than header");
        }
        if (data[0] != 0) {
            return RawEvents.Entry.refused("Malformed Confluent wire format: unexpected magic byte " + data[0]);
        }
        int schemaId = ByteBuffer.wrap(data, 1, 4).getInt();
        String accessDenied = accessDenied(Integer.toString(schemaId));
        Optional<Connection> connection = events.connection(connectionArn, region);
        if (connection.isEmpty() || !mayRead(CONFLUENT_REGISTRY, Map.of("connection", connectionArn,
                "Secret", connection.get().getSecretArn()), authorization)) {
            return RawEvents.Entry.refusedCounted(accessDenied, data.length);
        }
        ConfluentSchemaRegistry.Result result = fetched.computeIfAbsent(new FetchKey(uri, connectionArn, schemaId),
                key -> confluent.fetch(uri, connection.get(), schemaId));
        if (result.status() == ConfluentSchemaRegistry.Status.ACCESS_DENIED) {
            return RawEvents.Entry.refusedCounted(accessDenied, data.length);
        }
        if (result.status() == ConfluentSchemaRegistry.Status.NOT_FOUND) {
            return RawEvents.Entry.refusedCounted("Schema not found in registry: " + schemaId, data.length);
        }
        if (result.format().equals("JSON")) {
            return RawEvents.Entry.refusedCounted("Unsupported schema data format: JSON", data.length);
        }
        boolean avro = RawEvents.AVRO.equals(contentType);
        if (!result.format().equals(avro ? "AVRO" : "PROTOBUF")) {
            return RawEvents.Entry.refusedCounted(formatMismatch(contentType), data.length);
        }
        byte[] body = Arrays.copyOfRange(data, CONFLUENT_HEADER_LENGTH, data.length);
        Decoded decoded = avro
                ? decodeAvro(result.schema(), body, "Malformed Avro schema definition")
                : decodeProtobuf(result.schema(), body, "Malformed Protobuf schema definition",
                        OpenFormatDecoder::confluentMessage);
        return finished(decoded, avro, data.length, Integer.toString(schemaId), CONFLUENT_REGISTRY);
    }

    private static RawEvents.Entry finished(Decoded decoded, boolean avro, int dataLength, String schemaId,
                                            String registryType) {
        if (decoded.refusal() != null) {
            return RawEvents.Entry.refusedCounted(decoded.refusal(), dataLength);
        }
        String text = decoded.text();
        int textSize = text.getBytes(StandardCharsets.UTF_8).length;
        if (textSize > RawEvents.MAX_TOTAL_BYTES) {
            throw RawEvents.overTheSizeLimit();
        }
        if (RawEvents.exceedsDepth(text)) {
            return RawEvents.Entry.refusedCounted("Data exceeds the maximum supported JSON nesting depth of "
                    + RawEvents.MAX_JSON_DEPTH, dataLength);
        }
        Optional<JsonNode> value = WebhookEvents.parseText(text);
        if (value.isEmpty()) {
            return RawEvents.Entry.refusedCounted(nonConforming(avro), dataLength);
        }
        return new RawEvents.Entry(null, value.get(), text, schemaId, registryType, textSize);
    }

    private static String nonConforming(boolean avro) {
        return (avro ? "Avro" : "Protobuf") + " payload does not conform to schema";
    }

    private static Optional<byte[]> inflate(byte[] body) {
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(body);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            long inflated = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(chunk);
                if (count == 0 && (inflater.needsInput() || inflater.needsDictionary())) {
                    return Optional.empty();
                }
                inflated += count;
                if (inflated <= RawEvents.MAX_TOTAL_BYTES) {
                    out.write(chunk, 0, count);
                }
            }
            if (inflated > RawEvents.MAX_TOTAL_BYTES) {
                throw RawEvents.overTheSizeLimit();
            }
            return Optional.of(out.toByteArray());
        } catch (DataFormatException e) {
            LOG.debugv("A zlib payload does not inflate: {0}", e.getMessage());
            return Optional.empty();
        } finally {
            inflater.end();
        }
    }

    private static String named(Map<String, String> resources, String type) {
        String resource = resources.get(type);
        if (resource == null) {
            throw new IllegalStateException("Reading a schema needs an action on a " + type + ", which none is named for");
        }
        return resource;
    }

    private static String accessDenied(String schemaId) {
        return "Access denied to schema registry for schema: " + schemaId;
    }

    private static String formatMismatch(String contentType) {
        return "Content type " + contentType + " does not match the registered schema format";
    }

    /**
     * Whether the publishing caller has what the user guide says reading a schema of {@code registry} needs, on the
     * resources of each type {@code resources} gives.
     */
    private boolean mayRead(String registry, Map<String, String> resources, String authorization) {
        if (authorization == null || !iamEnforcementFilter.enforces()) {
            return true;
        }
        try {
            for (IamAuthorizedActions.RegistryRead read : IamAuthorizedActions.schemaRegistryReads(registry)) {
                for (String resource : read.types().stream().map(type -> named(resources, type)).distinct().toList()) {
                    iamEnforcementFilter.authorizeForwardedEntryResource(authorization, read.action(), resource,
                            read.keys());
                }
            }
            return true;
        } catch (AwsException e) {
            if (!"AccessDenied".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    private record Decoded(String text, String refusal) {

        static Decoded of(String text) {
            return new Decoded(text, null);
        }

        static Decoded refused(String refusal) {
            return new Decoded(null, refusal);
        }
    }

    private static Decoded decodeAvro(String definition, byte[] body, String malformedSchema) {
        Schema schema;
        try {
            schema = new Schema.Parser().parse(definition);
        } catch (StackOverflowError e) {
            return Decoded.refused("Avro payload is too deeply nested to decode");
        } catch (RuntimeException e) {
            LOG.debugv(e, "An Avro schema does not parse: {0}", e.toString());
            return Decoded.refused(malformedSchema);
        }
        try {
            BoundedData data = new BoundedData();
            Object datum = new AwsOrderReader(schema, data).read(null, DecoderFactory.get().binaryDecoder(body, null));
            return Decoded.of(data.toString(datum));
        } catch (AwsException e) {
            throw e;
        } catch (StackOverflowError e) {
            return Decoded.refused("Avro payload is too deeply nested to decode");
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "An Avro payload does not read with its schema: {0}", e.toString());
            return Decoded.refused(nonConforming(true));
        }
    }

    /** The message of the file the payload starts with, or null when it names none. */
    @FunctionalInterface
    private interface MessageChoice {
        Descriptors.Descriptor choose(Descriptors.FileDescriptor file, CodedInputStream input) throws IOException;
    }

    private static Decoded decodeProtobuf(String definition, byte[] body, String malformedSchema,
                                          MessageChoice choice) {
        Descriptors.FileDescriptor file;
        try {
            file = FileDescriptorUtils.protoFileToFileDescriptor(
                    ProtoParser.Companion.parse(FileDescriptorUtils.DEFAULT_LOCATION, definition));
        } catch (RuntimeException | Descriptors.DescriptorValidationException e) {
            LOG.debugv(e, "A Protobuf schema does not parse: {0}", e.toString());
            return Decoded.refused(malformedSchema);
        } catch (StackOverflowError e) {
            LOG.debugv("A Protobuf schema nests too deeply to parse");
            return Decoded.refused(malformedSchema);
        }
        try {
            CodedInputStream input = CodedInputStream.newInstance(body);
            Descriptors.Descriptor chosen = choice.choose(file, input);
            if (chosen == null) {
                return Decoded.refused(nonConforming(false));
            }
            DynamicMessage message = DynamicMessage.parseFrom(chosen, input);
            BoundedAppendable out = new BoundedAppendable();
            JsonFormat.printer().includingDefaultValueFields().preservingProtoFieldNames()
                    .omittingInsignificantWhitespace().appendTo(message, out);
            return Decoded.of(out.toString());
        } catch (AwsException e) {
            throw e;
        } catch (IOException | RuntimeException e) {
            LOG.debugv(e, "A Protobuf payload does not read with its schema: {0}", e.toString());
            return Decoded.refused(nonConforming(false));
        }
    }

    private static Descriptors.Descriptor glueMessage(Descriptors.FileDescriptor file, CodedInputStream input)
            throws IOException {
        List<Descriptors.Descriptor> messages = new ArrayList<>();
        file.getMessageTypes().forEach(message -> collect(message, messages));
        messages.sort(Comparator.comparing(Descriptors.Descriptor::getFullName));
        int index = input.readUInt32();
        if (index < 0 || index >= messages.size()) {
            LOG.debugv("A Protobuf payload names message {0} of the {1} its schema has", index, messages.size());
            return null;
        }
        return messages.get(index);
    }

    private static Descriptors.Descriptor confluentMessage(Descriptors.FileDescriptor file, CodedInputStream input)
            throws IOException {
        int count = input.readSInt32();
        if (count < 0) {
            return null;
        }
        Descriptors.Descriptor chosen = null;
        for (int step = 0; step < Math.max(count, 1); step++) {
            int index = count == 0 ? 0 : input.readSInt32();
            List<Descriptors.Descriptor> candidates = chosen == null ? file.getMessageTypes() : chosen.getNestedTypes();
            if (index < 0 || index >= candidates.size()) {
                return null;
            }
            chosen = candidates.get(index);
        }
        return chosen;
    }

    private static void collect(Descriptors.Descriptor message, List<Descriptors.Descriptor> into) {
        into.add(message);
        message.getNestedTypes().forEach(nested -> collect(nested, into));
    }

    private static final class BoundedAppendable implements Appendable {
        private final StringBuilder text = new StringBuilder();

        @Override
        public Appendable append(CharSequence sequence) {
            text.append(sequence);
            return checked();
        }

        @Override
        public Appendable append(CharSequence sequence, int start, int end) {
            text.append(sequence, start, end);
            return checked();
        }

        @Override
        public Appendable append(char c) {
            text.append(c);
            return checked();
        }

        private Appendable checked() {
            if (text.length() > RawEvents.MAX_TOTAL_BYTES) {
                throw RawEvents.overTheSizeLimit();
            }
            return this;
        }

        @Override
        public String toString() {
            return text.toString();
        }
    }

    private static final class BoundedData extends GenericData {

        // Avro's fast reader ignores the overrides of AwsOrderReader.
        BoundedData() {
            setFastReaderEnabled(false);
        }

        @Override
        protected void toString(Object datum, StringBuilder buffer, IdentityHashMap<Object, Object> seen) {
            if (buffer.length() > RawEvents.MAX_TOTAL_BYTES) {
                throw RawEvents.overTheSizeLimit();
            }
            super.toString(datum, buffer, seen);
        }
    }

    private static final class AwsOrderReader extends GenericDatumReader<Object> {
        private long values;

        AwsOrderReader(Schema schema, GenericData data) {
            super(schema, schema, data);
        }

        @Override
        protected Object readWithoutConversion(Object old, Schema expected, ResolvingDecoder in)
                throws IOException {
            if (expected.getType() != Schema.Type.UNION && ++values > RawEvents.MAX_TOTAL_BYTES) {
                throw RawEvents.overTheSizeLimit();
            }
            return super.readWithoutConversion(old, expected, in);
        }

        @Override
        protected Object newArray(Object old, int size, Schema schema) {
            return super.newArray(old, Math.min(size, RawEvents.MAX_TOTAL_BYTES), schema);
        }

        @Override
        protected Object newMap(Object old, int size) {
            return new HashMap<>(Math.min(size, RawEvents.MAX_TOTAL_BYTES));
        }

        @Override
        protected Object readMapKey(Object old, Schema expected, Decoder in) throws IOException {
            return new MapKey(in.readString());
        }
    }

    /** Hashes as Avro 1.11's Utf8, whose order AWS delivers map entries in. */
    private record MapKey(String text) {

        @Override
        public int hashCode() {
            int hash = 0;
            for (byte b : text.getBytes(StandardCharsets.UTF_8)) {
                hash = hash * 31 + b;
            }
            return hash;
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof MapKey key && key.text.equals(text);
        }

        @Override
        public String toString() {
            return text;
        }
    }
}

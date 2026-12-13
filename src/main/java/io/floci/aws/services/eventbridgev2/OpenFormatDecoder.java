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
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService.VersionWithSchema;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.avro.Schema;
import org.apache.avro.generic.GenericData;
import org.apache.avro.generic.GenericDatumReader;
import org.apache.avro.io.Decoder;
import org.apache.avro.io.DecoderFactory;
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
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads the Avro and Protobuf entries of {@code PutRawEvents}: the bytes are in the Glue wire format, and the schema
 * version they name is looked up in the Glue Schema Registry Floci emulates.
 */
@ApplicationScoped
public class OpenFormatDecoder {
    private static final Logger LOG = Logger.getLogger(OpenFormatDecoder.class);
    private static final String AVRO = "application/avro";
    private static final String GLUE_REGISTRY = "Glue";
    private static final int HEADER_LENGTH = 18;
    private static final byte VERSION = 3;
    private static final byte UNCOMPRESSED = 0;
    private static final byte ZLIB = 5;
    private static final String ACCESS_ACTION = "glue:GetSchemaVersion";

    private final GlueSchemaRegistryService glue;
    private final IamEnforcementFilter iamEnforcementFilter;

    @Inject
    public OpenFormatDecoder(GlueSchemaRegistryService glue, IamEnforcementFilter iamEnforcementFilter) {
        this.glue = glue;
        this.iamEnforcementFilter = iamEnforcementFilter;
    }

    RawEvents.Entry read(JsonNode registry, String contentType, byte[] data, String region, String authorization) {
        String refusal = registryRefusal(registry, contentType, region);
        if (refusal != null) {
            return RawEvents.Entry.refused(refusal);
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
        List<String> resources = found.map(f -> List.of(f.schema().getRegistryArn(), f.version().getSchemaArn()))
                .orElse(List.of("*"));
        if (authorization != null && iamEnforcementFilter.enforces() && !mayRead(resources, authorization)) {
            return RawEvents.Entry.refused("Access denied to schema registry for schema: " + schemaId);
        }
        if (found.isEmpty()) {
            return RawEvents.Entry.refused("Schema not found in registry: " + schemaId);
        }
        boolean avro = AVRO.equals(contentType);
        if (!found.get().version().getDataFormat().equals(avro ? "AVRO" : "PROTOBUF")) {
            return RawEvents.Entry.refused("Content type " + contentType
                    + " does not match the registered schema format");
        }
        String definition = found.get().version().getSchemaDefinition();
        Optional<String> text = avro ? decodeAvro(definition, body) : decodeProtobuf(definition, body);
        Optional<JsonNode> value = text.flatMap(WebhookEvents::parseText);
        if (value.isEmpty()) {
            return RawEvents.Entry.refused((avro ? "Avro" : "Protobuf") + " payload does not conform to schema");
        }
        return new RawEvents.Entry(null, value.get(), text.get(), schemaId, GLUE_REGISTRY);
    }

    private static String registryRefusal(JsonNode registry, String contentType, String region) {
        if (registry.isMissingNode() || registry.isNull()) {
            return "SchemaRegistryConfiguration is required for open-format events";
        }
        String uri = JsonNodes.asText(registry.path("RegistryUri"));
        if (uri.startsWith("https://")) {
            return registry.hasNonNull("ConfluentPublicRegistryConfiguration")
                    ? "Floci does not deserialize " + contentType + " events from a Confluent registry."
                    : "ConfluentPublicRegistryConfiguration is required when RegistryUri is a URL";
        }
        if (!region.equals(AwsArnUtils.parse(uri).region())) {
            return "Cross-region registry ARN not supported. Expected region: " + region;
        }
        return null;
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

    private boolean mayRead(List<String> resources, String authorization) {
        try {
            for (String resource : resources) {
                iamEnforcementFilter.authorizeForwardedEntryResource(authorization, ACCESS_ACTION, resource);
            }
            return true;
        } catch (AwsException e) {
            if (!"AccessDenied".equals(e.getErrorCode())) {
                throw e;
            }
            return false;
        }
    }

    private static Optional<String> decodeAvro(String definition, byte[] body) {
        try {
            Schema schema = new Schema.Parser().parse(definition);
            Object datum = new AwsOrderReader(schema).read(null, DecoderFactory.get().binaryDecoder(body, null));
            return Optional.of(GenericData.get().toString(datum));
        } catch (IOException | RuntimeException e) {
            LOG.debugv("An Avro payload does not read with its schema: {0}", e.toString());
            return Optional.empty();
        }
    }

    private static Optional<String> decodeProtobuf(String definition, byte[] body) {
        try {
            Descriptors.FileDescriptor file = FileDescriptorUtils.protoFileToFileDescriptor(
                    ProtoParser.Companion.parse(FileDescriptorUtils.DEFAULT_LOCATION, definition));
            List<Descriptors.Descriptor> messages = new ArrayList<>();
            file.getMessageTypes().forEach(message -> collect(message, messages));
            messages.sort(Comparator.comparing(Descriptors.Descriptor::getFullName));
            CodedInputStream input = CodedInputStream.newInstance(body);
            int index = input.readUInt32();
            if (index < 0 || index >= messages.size()) {
                LOG.debugv("A Protobuf payload names message {0} of the {1} its schema has", index, messages.size());
                return Optional.empty();
            }
            DynamicMessage message = DynamicMessage.parseFrom(messages.get(index), input);
            return Optional.of(JsonFormat.printer().includingDefaultValueFields().preservingProtoFieldNames()
                    .omittingInsignificantWhitespace().print(message));
        } catch (IOException | RuntimeException | Descriptors.DescriptorValidationException e) {
            LOG.debugv("A Protobuf payload does not read with its schema: {0}", e.toString());
            return Optional.empty();
        }
    }

    private static void collect(Descriptors.Descriptor message, List<Descriptors.Descriptor> into) {
        into.add(message);
        message.getNestedTypes().forEach(nested -> collect(nested, into));
    }

    private static final class AwsOrderReader extends GenericDatumReader<Object> {

        AwsOrderReader(Schema schema) {
            super(schema, schema, withoutFastReader());
        }

        // Avro's fast reader ignores the overrides below.
        private static GenericData withoutFastReader() {
            GenericData data = new GenericData();
            data.setFastReaderEnabled(false);
            return data;
        }

        @Override
        protected Object newMap(Object old, int size) {
            return new HashMap<>(size);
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

package io.floci.aws.services.eventbridgev2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService.VersionWithSchema;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;
import java.util.zip.Deflater;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class OpenFormatDecoderTest {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ID = "01234567-89ab-cdef-0123-456789abcdef";
    private static final String AUTH = "AWS4-HMAC-SHA256 Credential=AKIA/20260101/us-east-1/events/aws4_request";
    private static final String ACTION = "glue:GetSchemaVersion";
    private static final String REGISTRY_ARN = "arn:aws:glue:us-east-1:000000000000:registry/reg";
    static final String SCHEMA_ARN = "arn:aws:glue:us-east-1:000000000000:schema/reg/s";
    private static final String AVRO = "application/avro";
    private static final String PROTOBUF = "application/protobuf";
    private static final JsonNode GLUE_REGISTRY = json("{\"RegistryUri\":\"" + REGISTRY_ARN + "\"}");
    private static final String ACCESS_DENIED = "Access denied to schema registry for schema: " + ID;
    private static final String NOT_FOUND = "Schema not found in registry: " + ID;
    private static final String MALFORMED_FORMAT = "Malformed Glue wire format";

    static final String SCHEMA_AVRO_RECORD =
            "{\"type\": \"record\", \"name\": \"Order\", \"namespace\": \"ex\", \"fields\": [{\"name\": \"s\", \"type\": \"string\"}, {\"name\": \"i\", \"type\": \"int\"}, {\"name\": \"l\", \"type\": \"long\"}, {\"name\": \"f\", \"type\": \"float\"}, {\"name\": \"d\", \"type\": \"double\"}, {\"name\": \"b\", \"type\": \"boolean\"}, {\"name\": \"n\", \"type\": \"null\"}, {\"name\": \"by\", \"type\": \"bytes\"}, {\"name\": \"fx\", \"type\": {\"type\": \"fixed\", \"name\": \"F4\", \"size\": 4}}, {\"name\": \"e\", \"type\": {\"type\": \"enum\", \"name\": \"Color\", \"symbols\": [\"RED\", \"GREEN\"]}}, {\"name\": \"a\", \"type\": {\"type\": \"array\", \"items\": \"int\"}}, {\"name\": \"m\", \"type\": {\"type\": \"map\", \"values\": \"string\"}}, {\"name\": \"u1\", \"type\": [\"null\", \"string\"]}, {\"name\": \"u2\", \"type\": [\"null\", \"string\"]}, {\"name\": \"u3\", \"type\": [\"int\", \"string\"]}, {\"name\": \"ts\", \"type\": {\"type\": \"long\", \"logicalType\": \"timestamp-millis\"}}, {\"name\": \"dt\", \"type\": {\"type\": \"int\", \"logicalType\": \"date\"}}, {\"name\": \"dec\", \"type\": {\"type\": \"bytes\", \"logicalType\": \"decimal\", \"precision\": 5, \"scale\": 2}}, {\"name\": \"uid\", \"type\": {\"type\": \"string\", \"logicalType\": \"uuid\"}}, {\"name\": \"sub\", \"type\": {\"type\": \"record\", \"name\": \"Sub\", \"fields\": [{\"name\": \"x\", \"type\": \"int\"}]}}, {\"name\": \"us\", \"type\": [\"null\", \"Sub\"]}, {\"name\": \"ea\", \"type\": {\"type\": \"array\", \"items\": \"string\"}}]}";

    static final String SCHEMA_AVRO_ESCAPES =
            "{\"type\": \"record\", \"name\": \"Esc\", \"fields\": [{\"name\": \"s\", \"type\": \"string\"}, {\"name\": \"by\", \"type\": \"bytes\"}, {\"name\": \"m\", \"type\": {\"type\": \"map\", \"values\": \"int\"}}, {\"name\": \"fx\", \"type\": {\"type\": \"fixed\", \"name\": \"F2\", \"size\": 2}}, {\"name\": \"f\", \"type\": \"float\"}, {\"name\": \"d\", \"type\": \"double\"}, {\"name\": \"big\", \"type\": \"double\"}]}";

    static final String SCHEMA_AVRO_NAN =
            "{\"type\": \"record\", \"name\": \"Nan\", \"fields\": [{\"name\": \"d\", \"type\": \"double\"}, {\"name\": \"f\", \"type\": \"float\"}]}";

    static final String SCHEMA_AVRO_STRING =
            "\"string\"";

    static final String SCHEMA_AVRO_ARRAY =
            "{\"type\": \"array\", \"items\": \"long\"}";

    static final String SCHEMA_PROTO_ORDER =
            "syntax = \"proto3\";\npackage ex;\nmessage Order {\n  string order_id = 1;\n  int32 i = 2;\n  int64 l = 3;\n  uint64 ul = 4;\n  float f = 5;\n  double d = 6;\n  bool b = 7;\n  bytes by = 8;\n  Color color = 9;\n  repeated int32 nums = 10;\n  map<string, string> tags = 11;\n  Sub sub = 12;\n  oneof choice {\n    string cs = 13;\n    int32 ci = 14;\n  }\n  int32 zero = 15;\n  string empty = 16;\n  sint32 si = 18;\n  fixed64 fx = 19;\n  repeated Sub subs = 20;\n  optional int32 opt = 21;\n  message Inner {\n    int32 v = 1;\n  }\n  Inner inner = 22;\n  Color color0 = 23;\n  repeated string none = 24;\n  Sub unset = 25;\n}\nenum Color {\n  RED = 0;\n  GREEN = 1;\n}\nmessage Sub {\n  int32 x = 1;\n}\n";

    static final String SCHEMA_PROTO_WELL_KNOWN =
            "syntax = \"proto3\";\npackage w;\nimport \"google/protobuf/timestamp.proto\";\nimport \"google/protobuf/duration.proto\";\nimport \"google/protobuf/wrappers.proto\";\nmessage M {\n  google.protobuf.Timestamp ts = 1;\n  google.protobuf.Duration du = 2;\n  google.protobuf.Int32Value iv = 3;\n  google.protobuf.StringValue sv = 4;\n  double dn = 5;\n  float fi = 6;\n  string s = 7;\n  google.protobuf.Timestamp unset = 8;\n}\n";

    static final String SCHEMA_PROTO2_DEFAULTS =
            "syntax = \"proto2\";\npackage q;\nmessage N {\n  optional int32 a = 1 [default = 5];\n  optional string b = 2;\n  required int32 c = 3;\n  repeated int32 d = 4;\n  optional E e = 5;\n  enum E { X = 1; Y = 2; }\n}\n";

    static final Vector[] VECTORS = {
        new Vector("AVRO_RECORD", "AVRO", SCHEMA_AVRO_RECORD, "1068656c6c6f20c3a9098280808080808020cdcccc3d9a9999999999b93f010600ff41010203040204020400060262023102610232026302330002027800020279f6a1abfef962e8b3020430394831323365343536372d653839622d313264332d613435362d3432363631343137343030300e021000",
                "{\"s\": \"hello \u00e9\", \"i\": -5, \"l\": 9007199254740993, \"f\": 0.1, \"d\": 0.1, \"b\": true, \"n\": null, \"by\": \"\\u0000\u00ffA\", \"fx\": [1, 2, 3, 4], \"e\": \"GREEN\", \"a\": [1, 2], \"m\": {\"a\": \"2\", \"b\": \"1\", \"c\": \"3\"}, \"u1\": \"x\", \"u2\": null, \"u3\": \"y\", \"ts\": 1700000000123, \"dt\": 19700, \"dec\": \"09\", \"uid\": \"123e4567-e89b-12d3-a456-426614174000\", \"sub\": {\"x\": 7}, \"us\": {\"x\": 8}, \"ea\": []}"),
        new Vector("AVRO_ESCAPES", "AVRO", SCHEMA_AVRO_ESCAPES, "467122625c732f080c0a0d09011f7fc280c29fe280a8e280a93c3e263d27c3a9f09f988010225c7f809fa0ff011a0a6b6579313000086b65793202047a7a0402410602620804c3a90a0ce697a5e69cac0c045a390e046161100461621206782d79140431301602321800ff809ec97f7f48afbc9af2d77a3e50efe2d6e41a4b44",
                "{\"s\": \"q\\\"b\\\\s/\\b\\f\\n\\r\\t\\u0001\\u001F\\u007F\\u0080\\u009F\\u2028\\u2029<>&='\u00e9\ud83d\ude00\", \"by\": \"\\\"\\\\\\u007F\\u0080\\u009F\u00a0\u00ff\\u0001\", \"m\": {\"zz\": 2, \"aa\": 8, \"key2\": 1, \"A\": 3, \"ab\": 9, \"b\": 4, \"x-y\": 10, \"key10\": 0, \"\u65e5\u672c\": 6, \"2\": 12, \"\u00e9\": 5, \"Z9\": 7, \"10\": 11}, \"fx\": [-1, -128], \"f\": 3.4E38, \"d\": 1.0E-7, \"big\": 1.0E21}"),
        new Vector("AVRO_NAN", "AVRO", SCHEMA_AVRO_NAN, "000000000000f87f0000807f",
                "{\"d\": \"NaN\", \"f\": \"Infinity\"}"),
        new Vector("AVRO_STRING", "AVRO", SCHEMA_AVRO_STRING, "16746f7020226c6576656c22",
                "\"top \\\"level\\\"\""),
        new Vector("AVRO_ARRAY", "AVRO", SCHEMA_AVRO_ARRAY, "04020300",
                "[1, -2]"),
        new Vector("PROTO_ORDER", "PROTOBUF", SCHEMA_PROTO_ORDER, "000a036f2d3110fbffffffffffffffff0118818080808080801020ffffffffffffffffff012dcdcccc3d319a9999999999b93f3801420300ff41480152030102035a060a016b1201765a060a0161120177620208076a016390010599010000000000000080a201020801a201020802a80100b20100",
                "{\"order_id\":\"o-1\",\"i\":-5,\"l\":\"9007199254740993\",\"ul\":\"18446744073709551615\",\"f\":0.1,\"d\":0.1,\"b\":true,\"by\":\"AP9B\",\"color\":\"GREEN\",\"nums\":[1,2,3],\"tags\":{\"k\":\"v\",\"a\":\"w\"},\"sub\":{\"x\":7},\"cs\":\"c\",\"zero\":0,\"empty\":\"\",\"si\":-3,\"fx\":\"9223372036854775808\",\"subs\":[{\"x\":1},{\"x\":2}],\"opt\":0,\"inner\":{\"v\":0},\"color0\":\"RED\",\"none\":[]}"),
        new Vector("PROTO_EMPTY", "PROTOBUF", SCHEMA_PROTO_ORDER, "00",
                "{\"order_id\":\"\",\"i\":0,\"l\":\"0\",\"ul\":\"0\",\"f\":0.0,\"d\":0.0,\"b\":false,\"by\":\"\",\"color\":\"RED\",\"nums\":[],\"tags\":{},\"zero\":0,\"empty\":\"\",\"si\":0,\"fx\":\"0\",\"subs\":[],\"color0\":\"RED\",\"none\":[]}"),
        new Vector("PROTO_INNER", "PROTOBUF", SCHEMA_PROTO_ORDER, "010809",
                "{\"v\":9}"),
        new Vector("PROTO_SUB", "PROTOBUF", SCHEMA_PROTO_ORDER, "030807",
                "{\"x\":7}"),
        new Vector("PROTO_WELL_KNOWN", "PROTOBUF", SCHEMA_PROTO_WELL_KNOWN, "000a0b0880e2cfaa0610c0a9d33a120808031080cab5ee011a0022040a02686929000000000000f87f350000807f3a237122625c732f080c0a0d09011f7fc280c29fe280a8e280a93c3e263d27c3a9f09f9880",
                "{\"ts\":\"2023-11-14T22:13:20.123Z\",\"du\":\"3.500s\",\"iv\":0,\"sv\":\"hi\",\"dn\":\"NaN\",\"fi\":\"Infinity\",\"s\":\"q\\\"b\\\\s/\\b\\f\\n\\r\\t\\u0001\\u001f\u007f\u0080\u009f\\u2028\\u2029\\u003c\\u003e\\u0026\\u003d\\u0027\u00e9\ud83d\ude00\"}"),
        new Vector("PROTO2_DEFAULTS", "PROTOBUF", SCHEMA_PROTO2_DEFAULTS, "001804",
                "{\"a\":5,\"b\":\"\",\"c\":4,\"d\":[],\"e\":\"X\"}")
    };

    private GlueSchemaRegistryService glue;
    private IamEnforcementFilter iam;
    private OpenFormatDecoder decoder;

    @BeforeEach
    void setUp() {
        glue = mock(GlueSchemaRegistryService.class);
        iam = mock(IamEnforcementFilter.class);
        decoder = new OpenFormatDecoder(glue, iam);
    }

    record Vector(String name, String format, String schema, String bodyHex, String expected) {
    }

    private static Stream<Vector> vectors() {
        return Stream.of(VECTORS);
    }

    static Vector vector(String name) {
        return Stream.of(VECTORS).filter(vector -> vector.name().equals(name)).findFirst().orElseThrow();
    }

    @ParameterizedTest
    @MethodSource("vectors")
    void everyMeasuredCaseDecodesToTheTextAwsDelivered(Vector vector) {
        register(vector.format(), vector.schema());

        RawEvents.Entry read = decoder.read(GLUE_REGISTRY, contentType(vector.format()),
                wire((byte) 0, HexFormat.of().parseHex(vector.bodyHex())), REGION, null);

        assertNull(read.refusal(), vector.name());
        assertEquals(vector.expected(), read.rawData(), vector.name());
        assertEquals(WebhookEvents.parseText(vector.expected()).orElseThrow(), read.data(), vector.name());
        assertEquals(ID, read.schemaId());
        assertEquals("Glue", read.registryType());
    }

    @Test
    void aZlibCompressedBodyGivesTheSameText() {
        Vector vector = VECTORS[0];
        register(vector.format(), vector.schema());

        RawEvents.Entry read = decoder.read(GLUE_REGISTRY, AVRO,
                wire((byte) 5, deflate(HexFormat.of().parseHex(vector.bodyHex()))), REGION, null);

        assertNull(read.refusal());
        assertEquals(vector.expected(), read.rawData());
    }

    @Test
    void aMissingRegistryIsRefused() {
        assertEquals("SchemaRegistryConfiguration is required for open-format events",
                read(MAPPER.missingNode(), AVRO, validAvro()).refusal());
        assertEquals("SchemaRegistryConfiguration is required for open-format events",
                read(MAPPER.nullNode(), PROTOBUF, validAvro()).refusal());
    }

    @Test
    void aUrlRegistryNeedsAConfluentConfigurationAndThenFlociStops() {
        JsonNode url = json("{\"RegistryUri\":\"https://registry.example.com\"}");
        JsonNode confluent = json("{\"RegistryUri\":\"https://registry.example.com\","
                + "\"ConfluentPublicRegistryConfiguration\":{\"ConnectionArn\":\"arn:aws:events:us-east-1:"
                + "000000000000:connection/c\"}}");
        JsonNode nullConfluent = json("{\"RegistryUri\":\"https://registry.example.com\","
                + "\"ConfluentPublicRegistryConfiguration\":null}");

        assertEquals("ConfluentPublicRegistryConfiguration is required when RegistryUri is a URL",
                read(url, AVRO, validAvro()).refusal());
        assertEquals("ConfluentPublicRegistryConfiguration is required when RegistryUri is a URL",
                read(nullConfluent, AVRO, validAvro()).refusal());
        assertEquals("Floci does not deserialize application/avro events from a Confluent registry.",
                read(confluent, AVRO, validAvro()).refusal());
        assertEquals("Floci does not deserialize application/protobuf events from a Confluent registry.",
                read(confluent, PROTOBUF, validAvro()).refusal());
    }

    @Test
    void aRegistryOfAnotherRegionIsRefused() {
        JsonNode other = json("{\"RegistryUri\":\"arn:aws:glue:eu-west-1:000000000000:registry/reg\"}");

        assertEquals("Cross-region registry ARN not supported. Expected region: us-east-1",
                read(other, AVRO, validAvro()).refusal());
    }

    @Test
    void theRegistryNameAndAccountOfTheArnAreIgnored() {
        register("AVRO", "\"string\"");
        JsonNode other = json("{\"RegistryUri\":\"arn:aws:glue:us-east-1:999999999999:registry/missing\"}");

        assertNull(read(other, AVRO, validAvro()).refusal());
    }

    @Test
    void aMalformedHeaderIsRefused() {
        byte[] shortData = new byte[17];
        shortData[0] = 3;
        byte[] wrongVersion = validAvro();
        wrongVersion[0] = 2;
        byte[] wrongCompression = validAvro();
        wrongCompression[1] = 1;

        assertEquals(MALFORMED_FORMAT, read(GLUE_REGISTRY, AVRO, new byte[0]).refusal());
        assertEquals(MALFORMED_FORMAT, read(GLUE_REGISTRY, AVRO, shortData).refusal());
        assertEquals(MALFORMED_FORMAT, read(GLUE_REGISTRY, AVRO, wrongVersion).refusal());
        assertEquals(MALFORMED_FORMAT, read(GLUE_REGISTRY, AVRO, wrongCompression).refusal());
    }

    @Test
    void aBodyThatDoesNotInflateToTheEndOfAZlibStreamIsMalformed() {
        byte[] compressed = deflate(new byte[] {2, 'a'});
        byte[] truncated = Arrays.copyOf(compressed, compressed.length - 3);

        assertEquals("Malformed payload", read(GLUE_REGISTRY, AVRO, wire((byte) 5, new byte[] {1, 2, 3, 4}))
                .refusal());
        assertEquals("Malformed payload", read(GLUE_REGISTRY, AVRO, wire((byte) 5, truncated)).refusal());
        assertEquals("Malformed payload", read(GLUE_REGISTRY, AVRO, wire((byte) 5, new byte[0])).refusal());
    }

    @Test
    void aZlibBodyMayInflateToTheSizeLimit() {
        assertEquals(NOT_FOUND, read(GLUE_REGISTRY, AVRO, wire((byte) 5, deflate(new byte[1_048_576]))).refusal());
    }

    @Test
    void aZlibBodyInflatingPastTheSizeLimitFailsTheRequest() {
        AwsException e = assertThrows(AwsException.class,
                () -> read(GLUE_REGISTRY, AVRO, wire((byte) 5, deflate(new byte[1_048_577]))));

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
        verifyNoInteractions(glue);
    }

    @Test
    void aBrokenChecksumPastTheSizeLimitIsMalformed() {
        byte[] compressed = deflate(new byte[2 * 1_048_576]);
        compressed[compressed.length - 1] ^= (byte) 0xff;

        assertEquals("Malformed payload", read(GLUE_REGISTRY, AVRO, wire((byte) 5, compressed)).refusal());
    }

    @Test
    void anUnknownVersionIdIsRefused() {
        assertEquals(NOT_FOUND, read(GLUE_REGISTRY, AVRO, validAvro()).refusal());
    }

    @Test
    void aVersionOfTheOtherFormatIsRefused() {
        register("PROTOBUF", "syntax = \"proto3\"; message M {}");
        register("AVRO", "\"string\"");

        assertEquals("Content type application/protobuf does not match the registered schema format",
                read(GLUE_REGISTRY, PROTOBUF, validAvro()).refusal());
    }

    @Test
    void aVersionThatFailedStillDecodes() {
        register("AVRO", "\"string\"");
        glue.findSchemaVersion(ID, REGION).orElseThrow().version().setStatus("FAILURE");

        assertEquals("\"a\"", read(GLUE_REGISTRY, AVRO, validAvro()).rawData());
    }

    @Test
    void anAvroBodyThatDoesNotConformIsRefused() {
        register("AVRO", "\"string\"");

        assertEquals("Avro payload does not conform to schema", read(GLUE_REGISTRY, AVRO, wire((byte) 0,
                new byte[0])).refusal());
        assertEquals("Avro payload does not conform to schema", read(GLUE_REGISTRY, AVRO, wire((byte) 0,
                new byte[] {10, 'a'})).refusal());
    }

    @Test
    void aStoredAvroSchemaThatDoesNotParseIsAFailureToDecode() {
        register("AVRO", "{not a schema");

        assertEquals("Avro payload does not conform to schema", read(GLUE_REGISTRY, AVRO, validAvro()).refusal());
    }

    @Test
    void aProtobufBodyThatDoesNotConformIsRefused() {
        register("PROTOBUF", "syntax = \"proto2\";\nmessage N {\n  required int32 c = 3;\n}\n");
        String refusal = "Protobuf payload does not conform to schema";

        assertEquals(refusal, read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[0])).refusal());
        assertEquals(refusal, read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {(byte) 0x80})).refusal());
        assertEquals(refusal, read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {1, 0x18, 4})).refusal());
        assertEquals(refusal, read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {0, 0x18})).refusal());
        assertEquals(refusal, read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {0})).refusal());
        assertEquals("{\"c\":4}", read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {0, 0x18, 4})).rawData());
    }

    @Test
    void aStoredProtobufSchemaThatDoesNotParseIsAFailureToDecode() {
        register("PROTOBUF", "this is not a proto file");

        assertEquals("Protobuf payload does not conform to schema",
                read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, new byte[] {0})).refusal());
    }

    @Test
    void aRegistryOfAnotherRegionBeatsAMalformedHeader() {
        JsonNode other = json("{\"RegistryUri\":\"arn:aws:glue:eu-west-1:000000000000:registry/reg\"}");

        assertEquals("Cross-region registry ARN not supported. Expected region: us-east-1",
                read(other, AVRO, new byte[3]).refusal());
    }

    @Test
    void aMalformedHeaderBeatsAnUnknownId() {
        assertEquals(MALFORMED_FORMAT, read(GLUE_REGISTRY, AVRO, new byte[18]).refusal());
    }

    @Test
    void aMalformedPayloadBeatsAnUnknownId() {
        assertEquals("Malformed payload", read(GLUE_REGISTRY, AVRO, wire((byte) 5, new byte[] {1})).refusal());
    }

    @Test
    void theIamRefusalBeatsAnUnknownId() {
        enforce();
        doThrow(new AwsException("AccessDenied", "no", 403)).when(iam)
                .authorizeForwardedEntryResource(AUTH, ACTION, "*");

        assertEquals(ACCESS_DENIED, readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());
    }

    @Test
    void theFormatMismatchBeatsABadBody() {
        register("PROTOBUF", "syntax = \"proto3\"; message M {}");

        assertEquals("Content type application/avro does not match the registered schema format",
                read(GLUE_REGISTRY, AVRO, wire((byte) 0, new byte[0])).refusal());
    }

    @Test
    void nothingIsCheckedWithIamEnforcementOff() {
        register("AVRO", "\"string\"");
        when(iam.enforces()).thenReturn(false);

        assertNull(readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());
        verify(iam, never()).authorizeForwardedEntryResource(any(), any(), any());
    }

    @Test
    void aCallerAllowedOnBothTheRegistryAndTheSchemaDecodes() {
        register("AVRO", "\"string\"");
        enforce();

        assertNull(readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());
        verify(iam).authorizeForwardedEntryResource(AUTH, ACTION, REGISTRY_ARN);
        verify(iam).authorizeForwardedEntryResource(AUTH, ACTION, SCHEMA_ARN);
    }

    @Test
    void aRefusalOnTheRegistryArnGivesTheAccessMessage() {
        register("AVRO", "\"string\"");
        enforce();
        doThrow(new AwsException("AccessDenied", "no", 403)).when(iam)
                .authorizeForwardedEntryResource(AUTH, ACTION, REGISTRY_ARN);

        assertEquals(ACCESS_DENIED, readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());
        verify(iam, never()).authorizeForwardedEntryResource(AUTH, ACTION, SCHEMA_ARN);
    }

    @Test
    void aRefusalOnTheSchemaArnGivesTheAccessMessage() {
        register("AVRO", "\"string\"");
        enforce();
        doThrow(new AwsException("AccessDenied", "no", 403)).when(iam)
                .authorizeForwardedEntryResource(AUTH, ACTION, SCHEMA_ARN);

        assertEquals(ACCESS_DENIED, readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());
    }

    @Test
    void anotherErrorOfTheCheckIsRethrown() {
        register("AVRO", "\"string\"");
        enforce();
        doThrow(new AwsException("InvalidClientTokenId", "bad", 403)).when(iam)
                .authorizeForwardedEntryResource(eq(AUTH), eq(ACTION), any());

        assertThrows(AwsException.class, () -> readAs(GLUE_REGISTRY, AVRO, validAvro()));
    }

    @Test
    void anUnknownIdIsCheckedOnEveryResource() {
        enforce();
        doThrow(new AwsException("AccessDenied", "no", 403)).when(iam)
                .authorizeForwardedEntryResource(AUTH, ACTION, "*");
        assertEquals(ACCESS_DENIED, readAs(GLUE_REGISTRY, AVRO, validAvro()).refusal());

        IamEnforcementFilter allowing = mock(IamEnforcementFilter.class);
        when(allowing.enforces()).thenReturn(true);
        OpenFormatDecoder allowed = new OpenFormatDecoder(glue, allowing);
        assertEquals(NOT_FOUND, allowed.read(GLUE_REGISTRY, AVRO, validAvro(), REGION, AUTH).refusal());
        verify(allowing).authorizeForwardedEntryResource(AUTH, ACTION, "*");
    }

    @Test
    void aNullAuthorizationIsNotChecked() {
        register("AVRO", "\"string\"");
        enforce();

        assertNull(read(GLUE_REGISTRY, AVRO, validAvro()).refusal());
        verify(iam, never()).authorizeForwardedEntryResource(any(), any(), any());
    }

    @Test
    void theRegistryOfAnotherRegionIsNeverLookedUp() {
        JsonNode other = json("{\"RegistryUri\":\"arn:aws:glue:eu-west-1:000000000000:registry/reg\"}");

        read(other, AVRO, validAvro());

        verifyNoInteractions(glue);
    }

    @Test
    void decodedTextOverTheLimitFailsTheRequest() {
        register("AVRO", "{\"type\":\"record\",\"name\":\"R\",\"fields\":[{\"name\":\"b\",\"type\":\"bytes\"}]}");
        byte[] body = concat(zigzag(200_000), new byte[200_000]);

        assertOverTheLimit(() -> read(GLUE_REGISTRY, AVRO, wire((byte) 0, body)));
    }

    @Test
    void decodedTextMayReachTheLimitAsOnAws() {
        register("AVRO", "{\"type\":\"record\",\"name\":\"A\",\"fields\":[{\"name\":\"a\","
                + "\"type\":{\"type\":\"array\",\"items\":\"null\"}}]}");

        assertEquals(1_048_573, read(GLUE_REGISTRY, AVRO, wire((byte) 0, concat(zigzag(174_761), zigzag(0)))).size());
        assertOverTheLimit(() -> read(GLUE_REGISTRY, AVRO, wire((byte) 0, concat(zigzag(174_762), zigzag(0)))));
    }

    @Test
    void anArrayOfNullsPastTheLimitFailsTheRequest() {
        register("AVRO", "{\"type\":\"array\",\"items\":\"null\"}");

        assertOverTheLimit(() -> read(GLUE_REGISTRY, AVRO, wire((byte) 0, concat(zigzag(2_000_000), zigzag(0)))));
    }

    @Test
    void anArrayOfNullsPastAvroItsOwnLimitDoesNotConform() {
        register("AVRO", "{\"type\":\"array\",\"items\":\"null\"}");

        assertEquals("Avro payload does not conform to schema",
                read(GLUE_REGISTRY, AVRO, wire((byte) 0, zigzag(1 << 30))).refusal());
    }

    @Test
    void aMapClaimingAHugeBlockThenEndingDoesNotConform() {
        register("AVRO", "{\"type\":\"map\",\"values\":\"string\"}");

        assertEquals("Avro payload does not conform to schema",
                read(GLUE_REGISTRY, AVRO, wire((byte) 0, zigzag(1 << 30))).refusal());
    }

    @Test
    void anArrayOfRecordsOfManyNullFieldsFailsTheRequest() {
        StringBuilder fields = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            fields.append(i == 0 ? "" : ",").append("{\"name\":\"f").append(i).append("\",\"type\":\"null\"}");
        }
        register("AVRO", "{\"type\":\"array\",\"items\":{\"type\":\"record\",\"name\":\"R\",\"fields\":["
                + fields + "]}}");
        byte[] body = concat(zigzag(300_000), zigzag(0));

        assertOverTheLimit(() -> read(GLUE_REGISTRY, AVRO, wire((byte) 0, body)));
    }

    @Test
    void aRecordWhoseRequiredFieldIsItsOwnTypeIsTooDeeplyNested() {
        register("AVRO", "{\"type\":\"record\",\"name\":\"N\",\"fields\":[{\"name\":\"n\",\"type\":\"N\"}]}");

        assertEquals("Avro payload is too deeply nested to decode",
                read(GLUE_REGISTRY, AVRO, validAvro()).refusal());
    }

    @Test
    void anOptionalSelfReferenceNested100000LevelsIsTooDeeplyNested() {
        register("AVRO", "{\"type\":\"record\",\"name\":\"N\",\"fields\":[{\"name\":\"n\","
                + "\"type\":[\"null\",\"N\"]}]}");
        byte[] body = new byte[100_001];
        Arrays.fill(body, 0, 100_000, (byte) 2);

        RawEvents.Entry read = read(GLUE_REGISTRY, AVRO, wire((byte) 0, body));

        assertEquals("Avro payload is too deeply nested to decode", read.refusal());
        assertEquals(body.length + 18, read.size());
    }

    @Test
    void aNestingOf498ArrayLevelsDecodesAndOneMoreExceedsTheJsonDepth() {
        register("AVRO", "{\"type\":\"record\",\"name\":\"T\",\"fields\":[{\"name\":\"c\","
                + "\"type\":{\"type\":\"array\",\"items\":\"T\"}}]}");

        assertNull(read(GLUE_REGISTRY, AVRO, wire((byte) 0, nestedArrays(498))).refusal());
        assertEquals("Data exceeds the maximum supported JSON nesting depth of 999",
                read(GLUE_REGISTRY, AVRO, wire((byte) 0, nestedArrays(499))).refusal());
    }

    @Test
    void aProtobufNestingOf100LevelsDecodesAndOneMoreDoesNotConform() {
        register("PROTOBUF", "syntax = \"proto3\";\nmessage N {\n  N n = 1;\n}\n");

        assertNull(read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, nestedMessages(100))).refusal());
        assertEquals("Protobuf payload does not conform to schema",
                read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, nestedMessages(101))).refusal());
    }

    @Test
    void protobufItemsAtDefaultValuesPastTheLimitFailTheRequest() {
        register("PROTOBUF", "syntax = \"proto3\";\nmessage Item {\n  int32 a = 1;\n  int32 b = 2;\n  int32 c = 3;\n"
                + "  string d = 4;\n  string e = 5;\n  bool f = 6;\n}\nmessage Parent {\n  repeated Item items = 1;\n}\n");
        byte[] body = new byte[1 + 2 * 30_000];
        body[0] = 1;
        for (int i = 0; i < 30_000; i++) {
            body[1 + 2 * i] = 0x0a;
        }

        assertOverTheLimit(() -> read(GLUE_REGISTRY, PROTOBUF, wire((byte) 0, body)));
    }

    @Test
    void theSizeOfADecodedEntryIsTheUtf8LengthOfItsText() {
        register("AVRO", "\"string\"");

        RawEvents.Entry read = read(GLUE_REGISTRY, AVRO, wire((byte) 0, new byte[] {4, (byte) 0xc3, (byte) 0xa9}));

        assertEquals("\"\u00e9\"", read.rawData());
        assertEquals(4, read.size());
    }

    @Test
    void aMalformedWireFormatIsNotCountedAndAMissingSchemaCountsItsBytes() {
        assertEquals(RawEvents.NOT_COUNTED, read(GLUE_REGISTRY, AVRO, new byte[3]).size());
        byte[] data = validAvro();

        assertEquals(data.length, read(GLUE_REGISTRY, AVRO, data).size());
    }

    private static void assertOverTheLimit(Executable read) {
        AwsException e = assertThrows(AwsException.class, read);

        assertEquals("InvalidInputException", e.getErrorCode());
        assertEquals(400, e.getHttpStatus());
        assertEquals("Total size of the entries in the request is over the limit.", e.getMessage());
    }

    private static byte[] zigzag(long value) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        long rest = (value << 1) ^ (value >> 63);
        while ((rest & ~0x7fL) != 0) {
            out.write((int) ((rest & 0x7f) | 0x80));
            rest >>>= 7;
        }
        out.write((int) rest);
        return out.toByteArray();
    }

    private static byte[] concat(byte[] first, byte[] second) {
        byte[] joined = Arrays.copyOf(first, first.length + second.length);
        System.arraycopy(second, 0, joined, first.length, second.length);
        return joined;
    }

    private static byte[] nestedArrays(int levels) {
        byte[] body = new byte[2 * levels + 1];
        Arrays.fill(body, 0, levels, (byte) 2);
        return body;
    }

    private static byte[] nestedMessages(int levels) {
        byte[] message = new byte[0];
        for (int i = 0; i < levels; i++) {
            message = concat(concat(new byte[] {0x0a}, varint(message.length)), message);
        }
        return concat(new byte[] {0}, message);
    }

    private static byte[] varint(int length) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int rest = length;
        while (rest > 0x7f) {
            out.write((rest & 0x7f) | 0x80);
            rest >>>= 7;
        }
        out.write(rest);
        return out.toByteArray();
    }

    private void enforce() {
        when(iam.enforces()).thenReturn(true);
    }

    private RawEvents.Entry read(JsonNode registry, String contentType, byte[] data) {
        return decoder.read(registry, contentType, data, REGION, null);
    }

    private RawEvents.Entry readAs(JsonNode registry, String contentType, byte[] data) {
        return decoder.read(registry, contentType, data, REGION, AUTH);
    }

    private void register(String format, String definition) {
        SchemaVersion version = new SchemaVersion();
        version.setSchemaVersionId(ID);
        version.setSchemaArn(SCHEMA_ARN);
        version.setDataFormat(format);
        version.setSchemaDefinition(definition);
        version.setStatus("AVAILABLE");
        Schema schema = new Schema();
        schema.setRegistryArn(REGISTRY_ARN);
        schema.setSchemaArn(SCHEMA_ARN);
        schema.setDataFormat(format);
        when(glue.findSchemaVersion(ID, REGION)).thenReturn(Optional.of(new VersionWithSchema(version, schema)));
    }

    private static String contentType(String format) {
        return "AVRO".equals(format) ? AVRO : PROTOBUF;
    }

    private static byte[] validAvro() {
        return wire((byte) 0, new byte[] {2, 'a'});
    }

    private static byte[] wire(byte compression, byte[] body) {
        UUID id = UUID.fromString(ID);
        ByteBuffer buffer = ByteBuffer.allocate(18 + body.length);
        buffer.put((byte) 3).put(compression).putLong(id.getMostSignificantBits())
                .putLong(id.getLeastSignificantBits()).put(body);
        return buffer.array();
    }

    private static byte[] deflate(byte[] body) {
        Deflater deflater = new Deflater();
        deflater.setInput(body);
        deflater.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] chunk = new byte[1024];
        while (!deflater.finished()) {
            out.write(chunk, 0, deflater.deflate(chunk));
        }
        deflater.end();
        return out.toByteArray();
    }

    private static JsonNode json(String value) {
        return MAPPER.readTree(value);
    }
}

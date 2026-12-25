package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;

import static io.floci.aws.testing.GzipFixtures.gzip;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The document a request's body holds, as the operation serving the request reads it. */
class RequestBodyReaderTest {

    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final JsonNode DOCUMENT =
            JSON.readTree("{\"KeyId\":\"alias/\u00e9\ufffd\",\"Tags\":[{\"Key\":\"a\"}]}");

    private final ContainerRequestContext request = mock(ContainerRequestContext.class);

    static List<byte[]> documents() {
        String json = DOCUMENT.toString();
        // RFC 8949, section 3.4.6: the tag a CBOR document may start with to tell what it is.
        String selfDescribed = "d9d9f7" + HexFormat.of().formatHex(CBOR.writeValueAsBytes(DOCUMENT));
        return List.of(utf8(json), utf8("\r\n\t " + json), utf8("\ufeff" + json), CBOR.writeValueAsBytes(DOCUMENT),
                HexFormat.of().parseHex(selfDescribed));
    }

    @ParameterizedTest
    @MethodSource("documents")
    void aDocumentIsToldByItsBytes(byte[] body) {
        assertEquals(DOCUMENT, RequestBodyReader.document(request, body, JSON));
    }

    /** No body is both: a JSON text starts with none of the bytes a CBOR map, list or tagged item starts with. */
    @Test
    void aBodyStartingAsACborListMapOrTagIsNoJson() {
        for (int first = 0x80; first <= 0xDB; first++) {
            String text = new String(new byte[] {(byte) first, '{', '}'}, StandardCharsets.UTF_8);
            assertThrows(RuntimeException.class, () -> JSON.readTree(text));
        }
    }

    @Test
    void aBodyIsDecompressedWhereItSaysSoAndIsCompressed() throws IOException {
        byte[] json = utf8(DOCUMENT.toString());
        assertNull(RequestBodyReader.document(request, gzip(json), JSON));

        when(request.getHeaderString(HttpHeaders.CONTENT_ENCODING)).thenReturn("GZIP");
        assertEquals(DOCUMENT, RequestBodyReader.document(request, gzip(json), JSON));
        assertEquals(DOCUMENT, RequestBodyReader.document(request, gzip(CBOR.writeValueAsBytes(DOCUMENT)), JSON));
        assertEquals(DOCUMENT, RequestBodyReader.document(request, json, JSON));
        assertNull(RequestBodyReader.document(request, new byte[] {0x1F, (byte) 0x8B, 0}, JSON));
    }

    /**
     * No UTF-8: single bytes, a surrogate pair of two characters, an {@code a} of two bytes and one of three, and a
     * value over U+10FFFF. An operation reading its body as text serves each, in a name as in a value.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ff", "e9", "eda0bdedb880", "c1a1", "e081a1", "f4908080"})
    void aSequenceThatIsNoUtf8IsReadAsTheTextHasIt(String sequence) {
        for (String document : List.of("{\"KeyId\":\"alias/%\"}", "{\"KeyId\":\"alias/a\",\"%\":1}")) {
            HexFormat hex = HexFormat.of();
            int at = document.indexOf('%');
            byte[] body = hex.parseHex(hex.formatHex(utf8(document.substring(0, at))) + sequence
                    + hex.formatHex(utf8(document.substring(at + 1))));
            assertEquals(JSON.readTree(new String(body, StandardCharsets.UTF_8)),
                    RequestBodyReader.document(request, body, JSON));
        }
    }

    @Test
    void aBodyThatIsNoDocumentHoldsNone() {
        assertNull(RequestBodyReader.document(request, null, JSON));
        assertNull(RequestBodyReader.document(request, new byte[0], JSON));
        assertNull(RequestBodyReader.document(request, utf8("no document"), JSON));
        assertNull(RequestBodyReader.document(request, new byte[] {(byte) 0xA1, 0x61}, JSON));
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

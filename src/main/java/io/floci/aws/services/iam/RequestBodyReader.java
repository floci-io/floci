package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsJsonCborController;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ProtocolErrorResponses;
import io.floci.aws.core.common.QueryFormDecoder;
import io.floci.aws.core.common.ResteasyRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MediaType;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;

public final class RequestBodyReader {

    private static final Logger LOG = Logger.getLogger(RequestBodyReader.class);
    private static final ObjectMapper CBOR_MAPPER = JacksonConfig.cborMapper();
    /** The first bytes of a CBOR list, map or tagged item: major types 4 to 6 (RFC 8949, section 3.1). */
    private static final int CBOR_FIRST_LIST = 0x80;
    private static final int CBOR_LAST_TAG = 0xDB;
    private static final String BUFFERED_BODY_PROPERTY = RequestBodyReader.class.getName() + ".bufferedBody";

    private RequestBodyReader() {
    }

    /** The request's body, read once and left in place for whatever reads the request next. */
    public static byte[] buffer(ContainerRequestContext ctx) {
        Object cached = ctx.getProperty(BUFFERED_BODY_PROPERTY);
        if (cached instanceof byte[] bytes) {
            return bytes;
        }
        InputStream in = ctx.getEntityStream();
        byte[] body;
        if (in == null) {
            body = new byte[0];
        } else {
            try {
                body = in.readAllBytes();
            } catch (IOException e) {
                LOG.debugv(e, "Failed to buffer request body for IAM enforcement");
                body = new byte[0];
            }
        }
        ctx.setEntityStream(new ByteArrayInputStream(body));
        ctx.setProperty(BUFFERED_BODY_PROPERTY, body);
        return body;
    }

    static boolean isForm(ContainerRequestContext ctx) {
        return ProtocolErrorResponses.isFormEncoded(ResteasyRequests.mediaType(ctx));
    }

    public static String formField(ContainerRequestContext ctx, String key) {
        if ("GET".equalsIgnoreCase(ctx.getMethod()) && IamActionRegistry.isQueryRequest(ctx)) {
            return ctx.getUriInfo().getQueryParameters().getFirst(key);
        }
        MediaType mt = ResteasyRequests.mediaType(ctx);
        if (!ProtocolErrorResponses.isFormEncoded(mt)) {
            return null;
        }
        byte[] body = buffer(ctx);
        if (body.length == 0) {
            return null;
        }
        Charset charset = resolveCharset(mt);
        String form = new String(body, charset);
        for (String pair : form.split("&")) {
            int eq = pair.indexOf('=');
            String pairKey = eq < 0 ? pair : pair.substring(0, eq);
            if (!key.equals(QueryFormDecoder.decode(pairKey, charset, ctx))) {
                continue;
            }
            return eq < 0 ? "" : QueryFormDecoder.decode(pair.substring(eq + 1), charset, ctx);
        }
        return null;
    }

    /**
     * The JSON or CBOR document {@code body} holds, read as the request's operation reads it, so that a request is
     * decided on the members it is served with; null for an empty body, and for one that is no document, which the
     * operation refuses or takes as a payload.
     *
     * <p>The bytes tell the format, not the {@code Content-Type}: an operation whose route takes any content type
     * reads its body as JSON whatever that says, and no JSON text starts with the byte a CBOR map, list or tagged item
     * starts with. A body is decompressed when it is said to be compressed and is: the operations that take a
     * compressed one do the same, and the others read it as sent.
     */
    public static JsonNode document(ContainerRequestContext ctx, byte[] body, ObjectMapper json) {
        if (body == null || body.length == 0) {
            return null;
        }
        byte[] content;
        try {
            content = isGzip(ctx, body) ? AwsJsonCborController.decodeBody(body) : body;
        } catch (AwsException e) {
            LOG.debugv(e, "Request body can't be decompressed, so it is no document");
            return null;
        }
        int first = content.length == 0 ? 0 : content[0] & 0xFF;
        return first >= CBOR_FIRST_LIST && first <= CBOR_LAST_TAG ? parsed(() -> CBOR_MAPPER.readTree(content))
                : jsonDocument(content, json);
    }

    private static boolean isGzip(ContainerRequestContext ctx, byte[] body) {
        String encoding = ctx.getHeaderString(HttpHeaders.CONTENT_ENCODING);
        return encoding != null && AwsJsonCborController.isGZipped(List.of(encoding))
                && body.length > 1 && (body[0] & 0xFF) == 0x1F && (body[1] & 0xFF) == 0x8B;
    }

    /**
     * A JSON document, read from its bytes, or from its text where the bytes hold a sequence that is no UTF-8: Jackson
     * refuses such bytes, but most operations read their body as text, in which a replacement character stands for it.
     * They read it as UTF-8 whatever charset its {@code Content-Type} names, so this does too.
     */
    private static JsonNode jsonDocument(byte[] body, ObjectMapper json) {
        JsonNode document = parsed(() -> json.readTree(body));
        return document != null ? document : parsed(() -> json.readTree(new String(body, StandardCharsets.UTF_8)));
    }

    private static JsonNode parsed(Supplier<JsonNode> read) {
        try {
            return read.get();
        } catch (JacksonException e) {
            LOG.debugv(e, "Request body is no document");
            return null;
        }
    }

    private static Charset resolveCharset(MediaType mt) {
        String name = mt.getParameters().get("charset");
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (RuntimeException e) {
            return StandardCharsets.UTF_8;
        }
    }
}

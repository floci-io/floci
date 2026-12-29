package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;

/**
 * The form body of a Query request. What authorizes the request and what serves it both read it here, so the action
 * and the values that are decided are the ones that run. The parameters keep the order they were sent in: a parameter
 * sent more than once has its first value first, however its name was encoded each time. A value is everything after
 * its name's {@code =}, further ones included.
 */
public final class QueryForm {

    private QueryForm() {
    }

    /** The parameters {@code body} holds; none where the request's content type is no form. */
    static MultivaluedMap<String, String> parameters(byte[] body, ContainerRequestContext ctx) {
        MultivaluedMap<String, String> parameters = new Sent(new LinkedHashMap<>());
        Charset charset = charset(ctx);
        for (String pair : pairs(body, charset)) {
            if (!pair.isEmpty()) {
                parameters.add(name(pair, charset, ctx), value(pair, charset, ctx));
            }
        }
        return parameters;
    }

    /** The first value of the parameter {@code name}, as {@link #parameters} gives it; null where none is sent. */
    public static String first(byte[] body, String name, ContainerRequestContext ctx) {
        Charset charset = charset(ctx);
        for (String pair : pairs(body, charset)) {
            if (!pair.isEmpty() && name.equals(name(pair, charset, ctx))) {
                return value(pair, charset, ctx);
            }
        }
        return null;
    }

    private static final class Sent extends AbstractMultivaluedMap<String, String> {

        private Sent(LinkedHashMap<String, List<String>> values) {
            super(values);
        }
    }

    private static String[] pairs(byte[] body, Charset charset) {
        return body == null || body.length == 0 || charset == null
                ? new String[0] : new String(body, charset).split("&");
    }

    private static String name(String pair, Charset charset, ContainerRequestContext ctx) {
        int equals = pair.indexOf('=');
        return QueryFormDecoder.decode(equals < 0 ? pair : pair.substring(0, equals), charset, ctx);
    }

    private static String value(String pair, Charset charset, ContainerRequestContext ctx) {
        int equals = pair.indexOf('=');
        return equals < 0 ? "" : QueryFormDecoder.decode(pair.substring(equals + 1), charset, ctx);
    }

    /** The charset the form is sent in, UTF-8 where it names none that is known; null where the body is no form. */
    private static Charset charset(ContainerRequestContext ctx) {
        MediaType mediaType = ResteasyRequests.mediaType(ctx);
        if (!ProtocolErrorResponses.isFormEncoded(mediaType)) {
            return null;
        }
        String name = mediaType.getParameters().get("charset");
        if (name == null || name.isBlank()) {
            return StandardCharsets.UTF_8;
        }
        try {
            return Charset.forName(name);
        } catch (IllegalArgumentException e) {
            return StandardCharsets.UTF_8;
        }
    }
}

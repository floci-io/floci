package io.floci.aws.core.common;

import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.AbstractMultivaluedMap;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedMap;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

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
        sent(body, ctx).forEach(parameter -> parameters.add(parameter.getKey(), parameter.getValue()));
        return parameters;
    }

    /** The first value of the parameter {@code name}, as {@link #parameters} gives it; null where none is sent. */
    public static String first(byte[] body, String name, ContainerRequestContext ctx) {
        return sent(body, ctx).filter(parameter -> parameter.getKey().equals(name))
                .map(Map.Entry::getValue).findFirst().orElse(null);
    }

    /** Every name and value in the order they were sent, each decoded when it is reached. */
    private static Stream<Map.Entry<String, String>> sent(byte[] body, ContainerRequestContext ctx) {
        Charset charset = charset(ctx);
        if (body == null || body.length == 0 || charset == null) {
            return Stream.empty();
        }
        return Arrays.stream(new String(body, charset).split("&")).filter(pair -> !pair.isEmpty())
                .map(pair -> Map.entry(name(pair, charset, ctx), value(pair, charset, ctx)));
    }

    private static final class Sent extends AbstractMultivaluedMap<String, String> {

        private Sent(LinkedHashMap<String, List<String>> values) {
            super(values);
        }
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

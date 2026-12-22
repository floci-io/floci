package io.floci.aws.core.common;

import jakarta.ws.rs.core.MediaType;

import java.io.IOException;
import java.io.InputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The parameters of a request to a Prometheus HTTP API, "passed in the URL query string for GET requests, or as
 * form-encoded body fields for POST requests", read as Prometheus reads them with Go's form parser: a body only when its
 * content type is {@code application/x-www-form-urlencoded}, and none longer than 10 MiB ("http: POST too large"). A
 * field the API does not read is dropped as it is read, so a body of many such fields holds nothing. CloudWatch's
 * Prometheus-compatible API and AMP's PreviewAnomalyDetector read their parameters with it.
 */
public final class PrometheusForm {

    /** The longest form body Go's form parser reads: "10 MB is a lot of text". */
    public static final int MAX_FORM_BYTES = 10 << 20;

    private PrometheusForm() {
    }

    /** A form Prometheus refuses, as {@code bad_data}, with the message Prometheus gives. */
    public static final class InvalidException extends RuntimeException {

        InvalidException(String message) {
            super(message);
        }
    }

    /**
     * Adds the fields named in {@code names} of a form-encoded {@code body} to {@code values}, in their order. A body of
     * any other {@code contentType}, or none, is not read.
     */
    public static void addBody(MediaType contentType, InputStream body, Set<String> names,
                               Map<String, List<String>> values) {
        if (body != null && contentType != null
                && contentType.isCompatible(MediaType.APPLICATION_FORM_URLENCODED_TYPE)) {
            addEncoded(new String(read(body), StandardCharsets.UTF_8), names, values);
        }
    }

    /**
     * Adds the fields named in {@code names} of {@code encoded}, a form body or a URL query string as sent, to
     * {@code values}, in their order.
     */
    public static void addEncoded(String encoded, Set<String> names, Map<String, List<String>> values) {
        if (encoded == null) {
            return;
        }
        int start = 0;
        while (start < encoded.length()) {
            int end = encoded.indexOf('&', start);
            String field = encoded.substring(start, end < 0 ? encoded.length() : end);
            int equals = field.indexOf('=');
            String key = decode(equals < 0 ? field : field.substring(0, equals));
            if (!field.isEmpty() && names.contains(key)) {
                String value = equals < 0 ? "" : decode(field.substring(equals + 1));
                values.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            }
            start = end < 0 ? encoded.length() : end + 1;
        }
    }

    /** {@code value} in double quotes with its backslashes and quotes escaped, as Prometheus quotes one in an error. */
    public static String quote(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static byte[] read(InputStream body) {
        try {
            byte[] bytes = body.readNBytes(MAX_FORM_BYTES + 1);
            if (bytes.length > MAX_FORM_BYTES) {
                throw new InvalidException("error parsing form values: http: POST too large");
            }
            return bytes;
        } catch (IOException e) {
            throw new InvalidException("error parsing form values: " + e.getMessage());
        }
    }

    private static String decode(String encoded) {
        try {
            return URLDecoder.decode(encoded, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new InvalidException("error parsing form values: invalid URL escape in " + quote(encoded));
        }
    }
}

package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a file vendored on the classpath, such as the IAM data generated from AWS's Service
 * Reference, and the fields of the JSON it holds. A missing, unreadable or malformed resource is a
 * build defect, not a runtime condition, so it fails with {@link IllegalStateException} rather than
 * leaving the caller to degrade to an empty catalog.
 */
public final class VendoredResources {

    private static final Pattern PLACE = Pattern.compile("\\{(\\w+)}");

    /** Reads the resource's content into what the caller keeps. */
    @FunctionalInterface
    public interface Parser<T> {
        T parse(InputStream in) throws IOException;
    }

    private VendoredResources() {
    }

    /** The resource {@code name} as {@code parser} reads it; {@code description} names it in a failure. */
    public static <T> T read(String name, String description, Parser<T> parser) {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(name)) {
            if (in == null) {
                throw new IllegalStateException(description + " resource not found: " + name);
            }
            return parser.parse(in);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read the " + description + " " + name, e);
        }
    }

    /**
     * {@code template}, a sentence the resource {@code name} words with named places ({@code {place}}), with each place
     * filled from {@code values} in one pass, so a value naming a place is not read as one. A place nothing fills is a
     * defect of the resource.
     */
    public static String worded(String name, String template, Map<String, String> values) {
        Matcher place = PLACE.matcher(template);
        StringBuilder worded = new StringBuilder();
        while (place.find()) {
            String value = values.get(place.group(1));
            if (value == null) {
                throw new IllegalStateException(name + " words " + place.group() + ", which nothing fills");
            }
            place.appendReplacement(worded, Matcher.quoteReplacement(value));
        }
        return place.appendTail(worded).toString();
    }

    /** The text, never empty, {@code node} gives as {@code field} in the resource {@code name}. */
    public static String text(String name, JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.stringValue().isEmpty()) {
            throw new IllegalStateException(name + " gives " + field + " that is no text");
        }
        return value.stringValue();
    }

    /** The flag {@code node} gives as {@code field} in the resource {@code name}. */
    public static boolean flag(String name, JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isBoolean()) {
            throw new IllegalStateException(name + " gives " + field + " that is no flag");
        }
        return value.booleanValue();
    }

    /** The whole number {@code node} gives as {@code field} in the resource {@code name}. */
    public static int number(String name, JsonNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isInt()) {
            throw new IllegalStateException(name + " gives " + field + " that is no number");
        }
        return value.intValue();
    }
}

package io.floci.aws.services.apigatewayv2.proxy;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Substitutes {paramName} and {paramName+} placeholders in URI templates
 * against a map of captured path parameters. Used by HttpProxyInvoker to
 * resolve the target URL from an integration's IntegrationUri (e.g.
 * {@code http://backend/{proxy}} or {@code http://backend/{proxy+}}) and by
 * RequestParameterMapper to apply overwrite:path values.
 *
 * <p>Both {@code {name}} and {@code {name+}} resolve to the same parameter
 * keyed by {@code name} — the trailing {@code +} is AWS's "greedy" marker
 * used in route keys (e.g. {@code "ANY /wallet/{proxy+}"}) to capture
 * multi-segment suffixes, and it's accepted in IntegrationUri templates
 * too so the URI can mirror the route shape verbatim.
 *
 * <p>Missing parameters are replaced with the empty string, mirroring AWS
 * API Gateway's behavior for unresolved placeholders.
 */
public final class PathTemplateResolver {
    private static final Pattern PLACEHOLDER = Pattern.compile("\\{([a-zA-Z_][a-zA-Z0-9_]*)\\+?\\}");

    /** RFC 3986 pchar without pct-encoded, plus the {@code /} a greedy value carries between segments. */
    private static final String PATH_SAFE = "-._~!$&'()*+,;=:@/";
    private static final char[] HEX = "0123456789ABCDEF".toCharArray();

    private PathTemplateResolver() {}

    public static String resolve(String template, Map<String, String> pathParams) {
        if (template == null) return null;
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String value = pathParams == null ? "" : pathParams.getOrDefault(key, "");
            m.appendReplacement(out, Matcher.quoteReplacement(value));
        }
        m.appendTail(out);
        return out.toString();
    }

    /** Percent-encodes a decoded value for a URL path, keeping the {@code /} between its segments. */
    public static String encodePathValue(String value) {
        if (value == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xFF);
            if (isAsciiAlphanumeric(c) || PATH_SAFE.indexOf(c) >= 0) {
                out.append(c);
            } else {
                out.append('%').append(HEX[c >> 4]).append(HEX[c & 0xF]);
            }
        }
        return out.toString();
    }

    /** Decodes a raw path value, keeping literal plus signs, or returns null for missing or malformed input. */
    public static String decodePathValue(String rawValue) {
        if (rawValue == null) {
            return null;
        }
        try {
            return URLDecoder.decode(rawValue.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException expected) {
            return null;
        }
    }

    /** Checks that a raw capture belongs to the same parameter as the value from the decoded route. */
    public static boolean pathValueDecodesTo(String rawValue, String value) {
        return value != null && value.equals(decodePathValue(rawValue));
    }

    private static boolean isAsciiAlphanumeric(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }
}

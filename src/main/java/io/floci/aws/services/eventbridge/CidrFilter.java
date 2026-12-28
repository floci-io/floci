package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.net.InetAddress;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The {@code cidr} filter of an event pattern. Amazon EventBridge User Guide, Comparison operators for use in
 * event patterns, IP address matching: an IPv4 or IPv6 block matches the addresses inside it.
 */
final class CidrFilter {

    /**
     * The spellings aws/event-ruler reads as an address. It leaves out some that the JDK also parses: {@code 10.5},
     * a bare number, a zone, and any IPv6 address with a dotted tail such as {@code ::ffff:10.0.0.5}. The same
     * address in hex, {@code ::ffff:a00:5}, passes and counts as {@code 10.0.0.5}, as it does in event-ruler.
     */
    private static final Pattern ADDRESS = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}|[0-9A-Fa-f:]*:[0-9A-Fa-f:]*");

    private CidrFilter() {
    }

    /** Why EventBridge refuses {@code cidr} as a block, in its own words, or empty for a block it accepts. */
    static Optional<String> refusal(JsonNode cidr) {
        if (!cidr.isString()) {
            return Optional.of("prefix match pattern must be a string");
        }
        String[] parts = JsonNodes.asText(cidr).split("/", -1);
        if (parts.length != 2) {
            return Optional.of("Malformed CIDR, one '/' required");
        }
        int maskBits;
        try {
            maskBits = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return Optional.of("Malformed CIDR, mask bits must be an integer");
        }
        if (maskBits < 0) {
            return Optional.of("Malformed CIDR, mask bits must not be negative");
        }
        Optional<InetAddress> address = address(parts[0]);
        if (address.isEmpty()) {
            return Optional.of("Nonstandard IP address: " + parts[0]);
        }
        int width = address.get().getAddress().length * Byte.SIZE;
        if (maskBits >= width) {
            return Optional.of((width == 32 ? "IPv4" : "IPv6") + " mask bits must be < " + width);
        }
        return Optional.empty();
    }

    /** Whether {@code value} is an address inside the block. A {@code /0} block holds the addresses of both families. */
    static boolean matches(JsonNode cidr, String value) {
        if (value == null || address(value).isEmpty() || refusal(cidr).isPresent()) {
            return false;
        }
        String block = JsonNodes.asText(cidr);
        return Integer.parseInt(block.substring(block.indexOf('/') + 1)) == 0
                || CidrCanonicalizer.contains(block, value);
    }

    private static Optional<InetAddress> address(String text) {
        if (!ADDRESS.matcher(text).matches()) {
            return Optional.empty();
        }
        try {
            return Optional.of(InetAddress.ofLiteral(text));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}

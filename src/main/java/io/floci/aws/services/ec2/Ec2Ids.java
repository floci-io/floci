package io.floci.aws.services.ec2;

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/** The resource ids EC2 mints: their random parts, and the shape AWS gives them. */
public final class Ec2Ids {

    private static final String HEX = "0123456789abcdef";

    private Ec2Ids() {
    }

    /** An EC2 id as AWS forms it: {@code prefix} (a literal or an alternation), a hyphen and 8 or 17 hex digits. */
    public static Pattern wellFormedId(String prefix) {
        return Pattern.compile("^" + prefix + "-[0-9a-f]{8}([0-9a-f]{9})?$");
    }

    /** {@code length} lowercase hex digits, as the suffix of an id like {@code subnet-0a1b2c3d}. */
    static String randomHex(int length) {
        StringBuilder sb = new StringBuilder(length);
        ThreadLocalRandom random = ThreadLocalRandom.current();
        for (int i = 0; i < length; i++) {
            sb.append(HEX.charAt(random.nextInt(HEX.length())));
        }
        return sb.toString();
    }

    /** Deterministic 17-hex-digit suffix from a seed string, stable across restarts. */
    static String stableHex(String seed) {
        String hex = UUID.nameUUIDFromBytes(seed.getBytes(StandardCharsets.UTF_8))
                .toString().replace("-", "");
        return hex.substring(0, 17);
    }

    /** Deterministic ENI id from a seed string, stable across restarts. */
    static String eniIdFromSeed(String seed) {
        return "eni-" + stableHex(seed);
    }
}

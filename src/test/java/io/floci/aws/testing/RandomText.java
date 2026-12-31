package io.floci.aws.testing;

import java.util.Base64;
import java.util.Random;

/** Text for tests of packed data that must not pack to nothing. */
public final class RandomText {

    private RandomText() {
    }

    /**
     * Base64 text that does not pack below three quarters of its size. The same seed gives the same text.
     *
     * @param length a multiple of 4
     */
    public static String of(long seed, int length) {
        byte[] random = new byte[length / 4 * 3];
        new Random(seed).nextBytes(random);
        return Base64.getEncoder().encodeToString(random);
    }
}

package io.floci.aws.testing;

import java.time.Instant;

/** Self-signed X.509 certificates the DMS and Roles Anywhere tests import, and what DMS reports for them. */
public final class DmsTestCertificate {

    /** A self-signed RSA 2048 / SHA-256 certificate. */
    public static final String PEM = String.join("\n",
            "-----BEGIN CERTIFICATE-----",
            "MIIC9DCCAdygAwIBAgIUfzabzD8tJ09yniczWJ44kUZYWkAwDQYJKoZIhvcNAQEL",
            "BQAwGTEXMBUGA1UEAwwOZmxvY2ktZG1zLXRlc3QwIBcNMjYxMjA0MDk1MjQ4WhgP",
            "MjEyNjExMTAwOTUyNDhaMBkxFzAVBgNVBAMMDmZsb2NpLWRtcy10ZXN0MIIBIjAN",
            "BgkqhkiG9w0BAQEFAAOCAQ8AMIIBCgKCAQEAwEHVZstYNZkxX7NTJlTVtN2nW+zH",
            "JVBBatmvj1zTABrltJze1Ue1qSkWQt1Tr2+YAxM74cGj4x+f8DVjCjv1apWylaZw",
            "rVrTSly7SNC0LUXcj1GBmyblNHlQADrgMN8gG0hvjcr3cTlBgofNVAcMjWozCr0B",
            "DCH5mS0lYK+Ue8F96xgkhuIIMD23G/eK9iFi6Iglq9y7kmLx/51Qq8dX0v7KmSWe",
            "fUjfvZYUfTe+1wheE0w7DqxOx7NxmtwbpdMV8MauHD8mJpOBTIb/Se684POwm2n+",
            "bKUe0fFtolePb84p5E5ygFokpavBJvFYZkNGwST9GQjBmTHuhh1jXG2pUQIDAQAB",
            "ozIwMDAdBgNVHQ4EFgQUxsp1n5i+NT4QZYrTjvM/i97p+qswDwYDVR0TAQH/BAUw",
            "AwEB/zANBgkqhkiG9w0BAQsFAAOCAQEAG9zQOyfzKTQe8JhySyrVleUdtiIcwwfL",
            "92DVu0HPciz5stlULtPuc40Y2kpIwWjCkFA+gP26W/h9tEYL0nMoKEYoD8Rnxuw+",
            "8GXZrMI2cGYTXuberP5vTnRmcUUuyjVx4Ewd0FhZKFl9tlkdDUWAfyG0nN1b8yGC",
            "TDohLdOgEQBkpvwwhi/liTJZgGd2IDums1E2wkgvOnYWxAZwVzECFbLJPrRvhCfu",
            "eJEDR/wl9qt+TI8+F3R+6WOqdlG1gy8gEtxH/q2Gpii/6oM1sig8Q/XUlKIdEQ9T",
            "WjMC6tpZFTPj5/7onCJQx/lu6aM5rGd8w+5yDDXlRJok3kXIHzBLMw==",
            "-----END CERTIFICATE-----") + "\n";
    /** {@link #PEM} escaped for a JSON string. */
    public static final String PEM_JSON = PEM.replace("\n", "\\n");
    public static final Instant NOT_BEFORE = Instant.parse("2026-12-04T09:52:48Z");
    public static final Instant NOT_AFTER = Instant.parse("2126-11-10T09:52:48Z");
    public static final String SIGNING_ALGORITHM = "SHA256withRSA";
    public static final int KEY_LENGTH = 2048;

    /** A self-signed EC P-256 / SHA-256 certificate: DMS reports no key length for an EC key. */
    public static final String EC_PEM = String.join("\n",
            "-----BEGIN CERTIFICATE-----",
            "MIIBbjCCARSgAwIBAgIUA/SuCpO79dm2jSdeejhMwB0ae28wCgYIKoZIzj0EAwIw",
            "HDEaMBgGA1UEAwwRZmxvY2ktZG1zLXRlc3QtZWMwIBcNMjYxMjA0MTE1OTQxWhgP",
            "MjEyNjExMTAxMTU5NDFaMBwxGjAYBgNVBAMMEWZsb2NpLWRtcy10ZXN0LWVjMFkw",
            "EwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEs07ubTh6WSQILE68ZxKdxMUUb9R4l45N",
            "ngvFH8QbDVP+Tpf2uTTY5zeUxAs6HQwa8V3mt46VI+a87qV/mvYbhKMyMDAwHQYD",
            "VR0OBBYEFOSC6l2SekyPVtjmNCJAV0/EMdACMA8GA1UdEwEB/wQFMAMBAf8wCgYI",
            "KoZIzj0EAwIDSAAwRQIgCI9CgjzQTp0c0VjHSUKVcfq9drcGZRAuCr7SYGzwLj8C",
            "IQDaB+8eH1w9kLjOiXCwc4k+2pFTFR5wugaQ66PiW9ijUA==",
            "-----END CERTIFICATE-----") + "\n";
    public static final String EC_SIGNING_ALGORITHM = "SHA256withECDSA";

    private DmsTestCertificate() {
    }
}

package io.floci.aws.testing;

import io.floci.aws.core.common.Digests;
import io.restassured.response.ValidatableResponse;

import java.net.URI;
import java.util.Base64;

import static io.restassured.RestAssured.given;

/** Puts objects to presigned URLs that sign the SHA-256 checksum of what they take. */
public final class PresignedUploads {

    private PresignedUploads() {
    }

    /** The checksum of {@code body} as S3 has it, in base64. */
    public static String sha256(byte[] body) {
        return Base64.getEncoder().encodeToString(Digests.sha256(body));
    }

    public static ValidatableResponse put(URI url, String sha256, byte[] body) {
        return given().urlEncodingEnabled(false).header("Host", url.getAuthority()).contentType("application/zip")
                .header("x-amz-checksum-sha256", sha256).body(body)
                .when().put(url.getRawPath() + "?" + url.getRawQuery()).then();
    }
}

package io.floci.aws.testing;

import java.util.Base64;

public final class LambdaCodeFixtures {

    private LambdaCodeFixtures() {
    }

    public static byte[] nodeJsZip(String handlerSource) {
        return ZipFixtures.zipOf("index.js", handlerSource);
    }

    public static String nodeJsZipBase64(String handlerSource) {
        return Base64.getEncoder().encodeToString(nodeJsZip(handlerSource));
    }
}

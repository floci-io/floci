package io.floci.aws.services.lambda;

import java.util.HashMap;
import java.util.Map;

/** The CreateFunction request of an image function, shared by the Lambda service tests. */
final class LambdaImageRequests {

    private LambdaImageRequests() {
    }

    static Map<String, Object> imageRequest(String name, String imageUri) {
        return new HashMap<>(Map.of("FunctionName", name, "Role", "arn:aws:iam::000000000000:role/test-role",
                "PackageType", "Image", "Code", new HashMap<>(Map.of("ImageUri", imageUri))));
    }
}

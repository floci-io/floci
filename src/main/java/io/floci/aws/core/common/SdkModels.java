package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * What a request to any AWS SDK action is built from, by the name a universal target ({@code aws-sdk:<service>:<action>})
 * gives the service. {@code tools/aws/regen_sdk_models.py} generates one file per service Floci serves from botocore's models into
 * {@code src/main/aws-sdk-models}, and the build packs them into one archive. A service is read when first asked for.
 */
public final class SdkModels {

    static final String RESOURCE_NAME = "aws/sdk-models.zip";

    private static final Map<String, Optional<JsonNode>> SERVICES = new ConcurrentHashMap<>();

    private SdkModels() {
    }

    /** The model of {@code service}, or empty when none is vendored for it. */
    public static Optional<JsonNode> service(String service) {
        return SERVICES.computeIfAbsent(service, SdkModels::read);
    }

    static String protocol(JsonNode model) {
        return model.path("metadata").path("protocol").stringValue("");
    }

    /** The service name of the credential scope a request to the service of {@code model} is signed with. */
    static String signingName(JsonNode model) {
        JsonNode metadata = model.path("metadata");
        return metadata.path("signingName").stringValue(metadata.path("endpointPrefix").stringValue());
    }

    /** The model's name of the operation {@code action} names, which starts with a capital. */
    public static String operationName(String action) {
        return Character.toUpperCase(action.charAt(0)) + action.substring(1);
    }

    /** The shape {@code action} of {@code model} answers with, or {@code null} when it has no output. */
    public static String outputName(JsonNode model, String action) {
        return model.path("operations").path(action).path("output").stringValue(null);
    }

    private static Optional<JsonNode> read(String service) {
        String entryName = service + ".json";
        return VendoredResources.read(RESOURCE_NAME, "AWS SDK models", in -> {
            try (ZipInputStream zip = new ZipInputStream(in)) {
                for (ZipEntry entry = zip.getNextEntry(); entry != null; entry = zip.getNextEntry()) {
                    if (entry.getName().equals(entryName)) {
                        return Optional.of(JacksonConfig.jsonMapper().readTree(zip.readAllBytes()));
                    }
                }
                return Optional.<JsonNode>empty();
            } catch (IOException e) {
                throw new IllegalStateException("Failed to read " + entryName + " from " + RESOURCE_NAME, e);
            }
        });
    }
}

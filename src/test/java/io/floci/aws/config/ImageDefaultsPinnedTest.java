package io.floci.aws.config;

import io.floci.aws.core.common.JacksonConfig;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every container image Floci defaults to names an exact version. {@code ImageCacheService} never
 * pulls a tag it already has again, so a moving tag such as {@code latest} or {@code 2022-latest},
 * or no tag at all (which Docker reads as {@code latest}), leaves each machine on whatever the tag
 * pointed to at its first pull, and a new upstream release can break a fresh install with no Floci
 * change. A digest ({@code @sha256:...}) counts as pinned.
 */
class ImageDefaultsPinnedTest {

    private static final List<Path> CONFIGS = List.of(
            Path.of("src/main/resources/application.yml"),
            Path.of("src/test/resources/application.yml"));

    private static final Pattern IMAGE_REFERENCE = Pattern.compile("[a-z0-9][a-z0-9._/:@%-]*");
    private static final Pattern MOVING_TAG = Pattern.compile("(^|[-_.])latest($|[-_.])");

    @Test
    void applicationYmlImageDefaultsNameAnExactVersion() throws IOException {
        List<String> moving = new ArrayList<>();
        for (Path config : CONFIGS) {
            collectMovingYamlImages(JacksonConfig.yamlMapper().readTree(config.toFile()), config.toString(), moving);
        }

        assertTrue(moving.isEmpty(),
                "Image defaults must name an exact version, not a moving tag or no tag: " + moving);
    }

    @Test
    void withDefaultImageDefaultsNameAnExactVersion() {
        List<String> moving = new ArrayList<>();
        collectMovingAnnotatedImages(EmulatorConfig.class, moving);

        assertTrue(moving.isEmpty(),
                "@WithDefault images must name an exact version, not a moving tag or no tag: " + moving);
    }

    @Test
    void movingTagDetectionCoversTheLatestVariants() {
        for (String image : List.of("redpandadata/redpanda:latest", "mcr.microsoft.com/mssql/server:2022-latest",
                "container-registry.oracle.com/database/free:latest-26ai", "example/image:LATEST")) {
            assertTrue(isUnpinned(image), image);
        }
        for (String image : List.of("redpandadata/redpanda:v26.3.1", "rancher/k3s:v1.34.1-k3s1",
                "mcr.microsoft.com/mssql/server:2022-CU28-ubuntu-22.04", "registry.example.com:5000/latest-tools:1.0",
                "trinodb/trino:%s")) {
            assertFalse(isUnpinned(image), image);
        }
    }

    @Test
    void untaggedImagesCountAsMovingAndDigestsAsPinned() {
        for (String image : List.of("redpandadata/redpanda", "alpine/socat", "busybox",
                "registry.example.com:5000/tools", "registry.example.com:5000/team/tools")) {
            assertTrue(isUnpinned(image), image);
        }
        String digest = "@sha256:c95c67c1b486a8a5bc8c2a8cdc1b1c4d6ae77a8f4f8a6d9e2c1a2b3c4d5e6f70";
        for (String image : List.of("registry.example.com:5000/tools:1.0", "alpine/socat" + digest,
                "registry.example.com:5000/tools:1.0" + digest)) {
            assertFalse(isUnpinned(image), image);
        }
    }

    private static void collectMovingYamlImages(JsonNode node, String path, List<String> moving) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.properties().iterator();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String fieldPath = path + " -> " + field.getKey();
                JsonNode value = field.getValue();
                if (value.isString() && isImageKey(field.getKey()) && isUnpinned(value.asString())) {
                    moving.add(fieldPath + " = " + value.asString());
                }
                collectMovingYamlImages(value, fieldPath, moving);
            }
        } else if (node.isArray()) {
            for (JsonNode element : node) {
                collectMovingYamlImages(element, path, moving);
            }
        }
    }

    private static void collectMovingAnnotatedImages(Class<?> type, List<String> moving) {
        for (Method method : type.getDeclaredMethods()) {
            WithDefault fallback = method.getAnnotation(WithDefault.class);
            if (fallback != null && isImageKey(method.getName()) && isUnpinned(fallback.value())) {
                moving.add(type.getName() + "#" + method.getName() + " = " + fallback.value());
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collectMovingAnnotatedImages(nested, moving);
        }
    }

    // Keys that hold an image reference: "socat-image", "defaultImage", "image-version". Not
    // "image-pull-behavior" or "prefer-local-images", whose values are settings, not images.
    private static boolean isImageKey(String key) {
        String normalized = key.replace("-", "").toLowerCase(Locale.ROOT);
        return normalized.endsWith("image") || normalized.endsWith("imageversion");
    }

    private static boolean isUnpinned(String image) {
        String value = image.trim().replace("\"", "");
        if (!IMAGE_REFERENCE.matcher(value.toLowerCase(Locale.ROOT)).matches()) {
            return false;
        }
        if (value.contains("@sha256:")) {
            return false;
        }
        // A colon before the last slash is a registry port (host:5000/img), not a tag.
        int lastSlash = value.lastIndexOf('/');
        int tagStart = value.indexOf(':', lastSlash + 1);
        if (tagStart < 0) {
            return true;
        }
        String tag = value.substring(tagStart + 1).toLowerCase(Locale.ROOT);
        return MOVING_TAG.matcher(tag).find();
    }
}

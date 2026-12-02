package io.floci.aws.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.dataformat.yaml.YAMLMapper;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every container image Floci defaults to names an exact version. {@code ImageCacheService} never
 * pulls a tag it already has again, so a moving tag such as {@code latest} or {@code 2022-latest}
 * leaves each machine on whatever the tag pointed to at its first pull, and a new upstream release
 * can break a fresh install with no Floci change.
 */
class ImageDefaultsPinnedTest {

    private static final List<Path> CONFIGS = List.of(
            Path.of("src/main/resources/application.yml"),
            Path.of("src/test/resources/application.yml"));

    /**
     * Defaults still on a moving tag, each tracked separately until its image publishes versioned
     * releases Floci can pin. Do not add to this list: pin the image instead.
     */
    private static final Set<String> TRACKED_MOVING_TAGS = Set.of(
            "floci/floci-duck:latest",
            "ghcr.io/aiven-open/karapace:latest");

    private static final Pattern IMAGE_REFERENCE = Pattern.compile("[a-z0-9][a-z0-9._/:%-]*");
    private static final Pattern MOVING_TAG = Pattern.compile("(^|[-_.])latest($|[-_.])");

    @Test
    void applicationYmlImageDefaultsNameAnExactVersion() throws IOException {
        List<String> moving = new ArrayList<>();
        for (Path config : CONFIGS) {
            collectMovingYamlImages(new YAMLMapper().readTree(config.toFile()), config.toString(), moving);
        }

        assertTrue(moving.isEmpty(), "Image defaults must name an exact version, not a moving tag: " + moving);
    }

    @Test
    void withDefaultImageDefaultsNameAnExactVersion() {
        List<String> moving = new ArrayList<>();
        collectMovingAnnotatedImages(EmulatorConfig.class, moving);

        assertTrue(moving.isEmpty(), "@WithDefault images must name an exact version, not a moving tag: " + moving);
    }

    @Test
    void movingTagDetectionCoversTheLatestVariants() {
        for (String image : List.of("redpandadata/redpanda:latest", "mcr.microsoft.com/mssql/server:2022-latest",
                "container-registry.oracle.com/database/free:latest-26ai", "example/image:LATEST")) {
            assertTrue(isMovingTag(image), image);
        }
        for (String image : List.of("redpandadata/redpanda:v26.3.1", "rancher/k3s:v1.34.1-k3s1",
                "mcr.microsoft.com/mssql/server:2022-CU28-ubuntu-22.04", "localhost:5000/latest-tools:1.0",
                "trinodb/trino:%s")) {
            assertFalse(isMovingTag(image), image);
        }
    }

    private static void collectMovingYamlImages(JsonNode node, String path, List<String> moving) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                String fieldPath = path + " -> " + field.getKey();
                JsonNode value = field.getValue();
                if (value.isTextual() && isImageKey(field.getKey()) && isMovingTag(value.asText())) {
                    moving.add(fieldPath + " = " + value.asText());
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
            if (fallback != null && isImageKey(method.getName()) && isMovingTag(fallback.value())) {
                moving.add(type.getName() + "#" + method.getName() + " = " + fallback.value());
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collectMovingAnnotatedImages(nested, moving);
        }
    }

    private static boolean isImageKey(String key) {
        return key.toLowerCase(Locale.ROOT).contains("image");
    }

    private static boolean isMovingTag(String image) {
        String value = image.trim().replace("\"", "");
        if (TRACKED_MOVING_TAGS.contains(value) || !IMAGE_REFERENCE.matcher(value.toLowerCase(Locale.ROOT)).matches()) {
            return false;
        }
        int lastSlash = value.lastIndexOf('/');
        int tagStart = value.indexOf(':', lastSlash + 1);
        if (tagStart < 0) {
            return false;
        }
        String tag = value.substring(tagStart + 1).toLowerCase(Locale.ROOT);
        return MOVING_TAG.matcher(tag).find();
    }
}

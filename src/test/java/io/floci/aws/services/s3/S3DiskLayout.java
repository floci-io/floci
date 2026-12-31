package io.floci.aws.services.s3;

import io.floci.aws.services.s3.model.S3Object;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Where an {@link S3Service} in disk mode keeps the default account's bodies under its data root, for the tests that
 * look at the files themselves, with the bucket named {@link #BUCKET}.
 */
final class S3DiskLayout {

    static final String BUCKET = "bucket";
    static final String DATA_SUFFIX = ".s3data";

    private S3DiskLayout() {
    }

    static Path objectsDirectory(Path dataRoot) {
        return dataRoot.resolve(".accounts").resolve("000000000000").resolve(BUCKET);
    }

    static Path versionsDirectory(Path dataRoot) {
        return dataRoot.resolve(".accounts").resolve("000000000000").resolve(".versions").resolve(BUCKET);
    }

    /** The body files under {@code directory}, none when it is missing. */
    static List<Path> bodyFiles(Path directory) throws IOException {
        if (!Files.exists(directory)) {
            return List.of();
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            return paths.filter(Files::isRegularFile).filter(path -> path.toString().endsWith(DATA_SUFFIX)).toList();
        }
    }

    static S3Object put(S3Service s3Service, String key, String body) {
        return s3Service.putObject(BUCKET, key, bytes(body), "text/plain", Map.of());
    }

    static void assertBody(S3Service s3Service, String key, String body) {
        assertArrayEquals(bytes(body), s3Service.getObject(BUCKET, key).getData(), key);
    }

    static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}

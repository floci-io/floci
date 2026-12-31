package io.floci.aws.services.s3;

import io.floci.aws.testing.Bzip2Fixtures;
import io.floci.aws.testing.GzipFixtures;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/** SelectObjectContent requests and the compressed objects they read, as S3 Select's tests send them. */
final class S3SelectRequests {

    private S3SelectRequests() {
    }

    /** An input serialization of {@code format} that names {@code compressionType}. */
    static String compressed(String compressionType, String format) {
        return "<CompressionType>" + compressionType + "</CompressionType>" + format;
    }

    /**
     * {@code parts}, each compressed with {@code compressionType} as a member or stream of its own, joined. ZSTD, which
     * S3 Select does not read, only puts the magic number of a frame first.
     */
    static byte[] compress(String compressionType, String... parts) throws IOException {
        ByteArrayOutputStream object = new ByteArrayOutputStream();
        for (String part : parts) {
            byte[] bytes = part.getBytes(StandardCharsets.UTF_8);
            object.writeBytes(switch (compressionType) {
                case "GZIP" -> GzipFixtures.gzip(bytes);
                case "BZIP2" -> Bzip2Fixtures.bzip2(bytes);
                case "ZSTD" -> ("\u0028\u00b5\u002f\u00fd" + part).getBytes(StandardCharsets.ISO_8859_1);
                default -> bytes;
            });
        }
        return object.toByteArray();
    }

    /** A request running {@code expression}, with its input and output serializations given as their XML. */
    static String body(String expression, String inputSerialization, String outputSerialization) {
        return """
                <SelectObjectContentRequest>
                    <Expression>%s</Expression>
                    <ExpressionType>SQL</ExpressionType>
                    <InputSerialization>%s</InputSerialization>
                    <OutputSerialization>%s</OutputSerialization>
                </SelectObjectContentRequest>
                """.formatted(expression.replace("&", "&amp;").replace("<", "&lt;"), inputSerialization,
                outputSerialization);
    }
}

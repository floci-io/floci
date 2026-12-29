package io.floci.aws.testing;

import org.apache.commons.compress.compressors.bzip2.BZip2CompressorOutputStream;

import java.io.ByteArrayOutputStream;
import java.io.IOException;

/** Bzip2 bodies shared by S3 object tests. */
public final class Bzip2Fixtures {

    private Bzip2Fixtures() {
    }

    public static byte[] bzip2(byte[] body) throws IOException {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        try (BZip2CompressorOutputStream stream = new BZip2CompressorOutputStream(output)) {
            stream.write(body);
        }
        return output.toByteArray();
    }
}

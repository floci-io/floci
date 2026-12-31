package io.floci.aws.services.amplify;

import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The limits of a zip whose files another service deploys. */
class AmplifySiteFilesTest {

    private final S3Service s3 = mock(S3Service.class);
    private final AmplifySiteFiles files = new AmplifySiteFiles(s3, AmplifyTestServices.allowing(), new ZipExtractor());

    @BeforeEach
    void storeTheZip() throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (String name : new String[] {"index.html", "css/site.css"}) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(new byte[10]);
            }
        }
        when(s3.openObject("bucket", "up.zip", null)).thenReturn(
                new S3Service.ObjectRead(new S3Object(), new ByteArrayInputStream(bytes.toByteArray())));
    }

    @Test
    void filesAreStoredUnderTheFolder() throws IOException {
        files.deployZip("bucket", "up.zip", "site/", 2, 10, () -> true);

        verify(s3).putObjectFromStream(eq("bucket"), eq("site/index.html"), any(), eq("text/html"), any());
        verify(s3).putObjectFromStream(eq("bucket"), eq("site/css/site.css"), any(), eq("text/css"), any());
    }

    @Test
    void tooManyOrTooLargeFilesAreRefused() throws IOException {
        assertEquals("The upload has more than 1 files.", assertThrows(IOException.class,
                () -> files.deployZip("bucket", "up.zip", "site/", 1, 10, () -> true)).getMessage());
        storeTheZip();
        assertThrows(IOException.class, () -> files.deployZip("bucket", "up.zip", "site/", 2, 9, () -> true));
        verify(s3, never()).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }

    @Test
    void nothingIsStoredOnceItIsNoLongerWanted() throws IOException {
        files.deployZip("bucket", "up.zip", "site/", 2, 10, () -> false);

        verify(s3, never()).putObjectFromStream(anyString(), anyString(), any(), anyString(), any());
    }
}

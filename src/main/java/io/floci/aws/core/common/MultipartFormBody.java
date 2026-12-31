package io.floci.aws.core.common;

import java.io.ByteArrayOutputStream;
import java.io.FileNotFoundException;
import java.net.http.HttpRequest.BodyPublisher;
import java.net.http.HttpRequest.BodyPublishers;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

/**
 * A {@code multipart/form-data} body Floci writes itself, so that a sidecar is handed the parts Floci read from a
 * client's form and nothing else: text fields and small file parts held in memory, then one file part streamed from
 * a staged file. Passing the client's own body on instead lets the sidecar's form parser pick a part Floci's did not
 * check. The boundary is random, so no content a client chose can end a part early.
 */
public final class MultipartFormBody {

    private static final byte[] CRLF = "\r\n".getBytes(StandardCharsets.UTF_8);

    private final String boundary = "floci-" + UUID.randomUUID().toString().replace("-", "");
    private final ByteArrayOutputStream head = new ByteArrayOutputStream();

    /** Adds a text field. */
    public MultipartFormBody field(String name, String value) {
        writePartHeader(head, name, null);
        head.writeBytes(value.getBytes(StandardCharsets.UTF_8));
        head.writeBytes(CRLF);
        return this;
    }

    /** Adds a file part held in memory. */
    public MultipartFormBody file(String name, String filename, byte[] content) {
        writePartHeader(head, name, filename);
        head.writeBytes(content);
        head.writeBytes(CRLF);
        return this;
    }

    /** The body's {@code Content-Type}, naming its boundary. */
    public String contentType() {
        return "multipart/form-data; boundary=" + boundary;
    }

    /**
     * The whole body: the parts added so far, then a last file part of field {@code name} whose content is streamed
     * from {@code staged}. A name or filename a quoted header parameter cannot carry, one with a quote, a backslash or
     * a line break, is refused with an {@link IllegalArgumentException}.
     */
    public BodyPublisher endingWith(String name, String filename, Path staged) throws FileNotFoundException {
        ByteArrayOutputStream start = new ByteArrayOutputStream();
        start.writeBytes(head.toByteArray());
        writePartHeader(start, name, filename);
        byte[] end = ("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8);
        return BodyPublishers.concat(BodyPublishers.ofByteArray(start.toByteArray()), BodyPublishers.ofFile(staged),
                BodyPublishers.ofByteArray(end));
    }

    private void writePartHeader(ByteArrayOutputStream out, String name, String filename) {
        StringBuilder header = new StringBuilder("--").append(boundary)
                .append("\r\nContent-Disposition: form-data; name=").append(quoted(name));
        if (filename != null) {
            header.append("; filename=").append(quoted(filename)).append("\r\nContent-Type: application/octet-stream");
        }
        out.writeBytes(header.append("\r\n\r\n").toString().getBytes(StandardCharsets.UTF_8));
    }

    private static String quoted(String value) {
        if (value.chars().anyMatch(c -> c == '"' || c == '\\' || c == '\r' || c == '\n')) {
            throw new IllegalArgumentException("A multipart header parameter cannot carry a quote, a backslash or a "
                    + "line break.");
        }
        return "\"" + value + "\"";
    }
}

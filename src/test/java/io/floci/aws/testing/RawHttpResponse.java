package io.floci.aws.testing;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A response to one HTTP request sent over a plain socket and read as bytes, for requests an HTTP client
 * does not send and checks it would hide: a folded header line, or a control character in a header.
 *
 * @param statusLine  the status line as sent
 * @param headerLines the header lines as sent, one per CRLF-terminated line
 * @param body        the body, read as ISO-8859-1 up to the server closing the connection
 */
public record RawHttpResponse(String statusLine, List<String> headerLines, String body) {

    /**
     * Sends {@code GET target} to the loopback {@code port} with {@code extraHeaderLines} and
     * {@code Connection: close}, and reads the response as {@link #exchange} does.
     */
    public static RawHttpResponse get(int port, String target, String... extraHeaderLines) throws IOException {
        StringBuilder request = new StringBuilder("GET ").append(target).append(" HTTP/1.1\r\nHost: 127.0.0.1\r\n");
        for (String line : extraHeaderLines) {
            request.append(line).append("\r\n");
        }
        return exchange(port, request.append("Connection: close\r\n\r\n").toString());
    }

    /**
     * Sends {@code request} as it stands to the loopback {@code port}, and reads the response until the server
     * closes the connection or thirty seconds pass without a byte.
     */
    public static RawHttpResponse exchange(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(30_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.US_ASCII));
            out.flush();
            ByteArrayOutputStream received = new ByteArrayOutputStream();
            InputStream in = socket.getInputStream();
            byte[] buffer = new byte[4096];
            for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
                received.write(buffer, 0, read);
            }
            return parse(received.toString(StandardCharsets.ISO_8859_1));
        }
    }

    private static RawHttpResponse parse(String response) {
        int end = response.indexOf("\r\n\r\n");
        assertTrue(end > 0, "no complete response head: " + response);
        List<String> lines = Arrays.asList(response.substring(0, end).split("\r\n", -1));
        return new RawHttpResponse(lines.get(0), lines.subList(1, lines.size()), response.substring(end + 4));
    }

    public int status() {
        return Integer.parseInt(statusLine.split(" ")[1]);
    }

    /** The first value sent for {@code name}, matched case-insensitively, or null when none was. */
    public String header(String name) {
        String prefix = name.toLowerCase(Locale.ROOT) + ":";
        return headerLines.stream()
                .filter(line -> line.toLowerCase(Locale.ROOT).startsWith(prefix))
                .map(line -> line.substring(prefix.length()).trim())
                .findFirst()
                .orElse(null);
    }

    /**
     * Fails unless every header line is a {@code name: value} line of its own, not a folded
     * continuation, holding no control character besides tab.
     */
    public void assertEveryHeaderLineStandsAlone() {
        for (String line : headerLines) {
            assertTrue(line.indexOf(':') > 0 && line.charAt(0) != ' ' && line.charAt(0) != '\t',
                    "not a header line: " + line);
            assertTrue(line.chars().noneMatch(c -> (c < ' ' && c != '\t') || c == 0x7F),
                    "control character in: " + line);
        }
    }
}

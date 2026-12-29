package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException;
import io.floci.aws.services.amplifygen3.Gen3GitProvider.GitProviderException.Kind;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpHead;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.Header;
import org.apache.hc.core5.http.HttpHeaders;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Sends requests to the APIs of the Git providers. It follows no redirect, so a token goes to no other host. */
@ApplicationScoped
public class Gen3GitClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BYTES = 16 * 1024 * 1024;
    private static final Logger LOG = Logger.getLogger(Gen3GitClient.class);

    private final CloseableHttpClient client;
    private final ObjectMapper objectMapper;

    @Inject
    public Gen3GitClient(EmulatorConfig config, ObjectMapper objectMapper) {
        this.client = Gen3OidcClient.httpClient(config);
        this.objectMapper = objectMapper;
    }

    /** @param more whether the provider links to a next page */
    record Answer(JsonNode body, boolean more) {
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }

    Answer get(String url, String token, Map<String, String> headers) throws GitProviderException {
        return send(new HttpGet(URI.create(url)), token, headers, response -> {
            byte[] body = response.getEntity() == null ? new byte[0]
                    : response.getEntity().getContent().readNBytes(MAX_BYTES);
            Header link = response.getFirstHeader("Link");
            return new Answer(objectMapper.readTree(body), link != null && link.getValue().contains("rel=\"next\""));
        });
    }

    /** The body of the answer as it is. */
    byte[] bytes(String url, String token) throws GitProviderException {
        return send(new HttpGet(URI.create(url)), token, Map.of(), response -> response.getEntity() == null
                ? new byte[0] : response.getEntity().getContent().readNBytes(MAX_BYTES));
    }

    /** The values of the headers {@code names} in the answer to a {@code HEAD} request. */
    List<String> headers(String url, String token, String... names) throws GitProviderException {
        return send(new HttpHead(URI.create(url)), token, Map.of(), response -> {
            List<String> values = new ArrayList<>();
            for (String name : names) {
                Header found = response.getFirstHeader(name);
                if (found == null) {
                    throw new IOException("the answer has no header " + name);
                }
                values.add(found.getValue());
            }
            return values;
        });
    }

    private interface Reader<T> {
        T read(ClassicHttpResponse response) throws IOException;
    }

    private <T> T send(HttpUriRequestBase request, String token, Map<String, String> headers, Reader<T> reader)
            throws GitProviderException {
        request.setHeader(HttpHeaders.AUTHORIZATION, "Bearer " + token);
        headers.forEach(request::setHeader);
        String host = request.getAuthority().toString();
        try {
            return Gen3HttpExchange.within(TIMEOUT, request, () -> client.execute(request, response -> {
                if (response.getCode() == 200) {
                    return new Outcome<>(reader.read(response), null);
                }
                return new Outcome<T>(null, new GitProviderException(kind(response), host
                        + " answered with the status " + response.getCode() + "."));
            })).orThrow();
        } catch (IOException | JacksonException e) {
            LOG.debugv("No answer from {0}: {1}", host, e.getMessage());
            throw new GitProviderException(Kind.FAILED, host + " could not be reached or gave no usable answer.");
        }
    }

    private record Outcome<T>(T value, GitProviderException refusal) {

        T orThrow() throws GitProviderException {
            if (refusal != null) {
                throw refusal;
            }
            return value;
        }
    }

    /** GitHub also answers with a 403 when a token has no requests left. */
    private static Kind kind(ClassicHttpResponse response) {
        Header left = response.getFirstHeader("x-ratelimit-remaining");
        return switch (response.getCode()) {
            case 429 -> Kind.LIMITED;
            case 403 -> response.containsHeader(HttpHeaders.RETRY_AFTER) || left != null && "0".equals(left.getValue())
                    ? Kind.LIMITED : Kind.REFUSED;
            case 401, 404 -> Kind.REFUSED;
            default -> Kind.FAILED;
        };
    }

    static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** {@code value} as a path, whose slashes stay. */
    static String encodedPath(String value) {
        return encoded(value).replace("%2F", "/");
    }
}

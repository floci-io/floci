package io.floci.aws.services.firehose;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.HttpHeaderFields;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.ValidatingDnsResolver;
import io.floci.aws.services.firehose.model.HttpEndpointDestination;
import io.floci.aws.services.firehose.model.HttpEndpointDestination.CommonAttribute;
import io.floci.aws.services.firehose.model.HttpEndpointDestination.EndpointConfiguration;
import io.floci.aws.services.firehose.model.HttpEndpointDestination.RequestConfiguration;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.util.Timeout;
import org.jboss.logging.Logger;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

@ApplicationScoped
class FirehoseHttpDelivery implements AutoCloseable {
    private static final Logger LOG = Logger.getLogger(FirehoseHttpDelivery.class);
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private final CloseableHttpClient client;

    @Inject
    FirehoseHttpDelivery(EmulatorConfig config) {
        ValidatingDnsResolver resolver = new ValidatingDnsResolver(SystemDefaultDnsResolver.INSTANCE, (host, addresses) -> {
            try {
                SsrfProtection.rejectMetadataAddresses(addresses, host);
            } catch (IOException e) {
                UnknownHostException failure = new UnknownHostException("Blocked Firehose destination");
                failure.initCause(e);
                throw failure;
            }
        });
        PoolingHttpClientConnectionManagerBuilder pool = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(5))
                        .setSocketTimeout(Timeout.ofSeconds(15)).build());
        ContainerCaBundle.sslContext(config).ifPresent(context -> pool.setTlsSocketStrategy(
                ClientTlsStrategyBuilder.create().setSslContext(context).buildClassic()));
        client = HttpClients.custom().setConnectionManager(pool.build())
                .disableRedirectHandling().disableAutomaticRetries().disableCookieManagement()
                .disableContentCompression().disableAuthCaching().build();
    }

    void deliver(HttpEndpointDestination destination, String arn, List<byte[]> records, Instant now,
                 String id) throws IOException {
        String context = "Firehose request " + id;
        String failure;
        try {
            HttpPost post = request(destination, arn, records, now, id);
            // A socket timeout alone lets a slow response hold the stream indefinitely.
            ScheduledFuture<?> deadline = ForkJoinPool.commonPool().schedule(post::cancel, 3, TimeUnit.MINUTES);
            try (ClassicHttpResponse response = client.executeOpen(null, post, null)) {
                if (response.getCode() == 413) {
                    post.cancel();
                    LOG.warnv("Firehose endpoint rejected oversized request {0} for {1} permanently", id, arn);
                    return;
                }
                context += " received HTTP " + response.getCode();
                try {
                    failure = acknowledgementFailure(response, id);
                } catch (IOException | RuntimeException e) {
                    post.cancel();
                    throw e;
                }
                if (failure != null) {
                    // Closing a rejected response can otherwise drain an unbounded body.
                    post.cancel();
                }
            } finally {
                deadline.cancel(false);
            }
        } catch (IOException | RuntimeException e) {
            // The URL, headers and response may contain credentials.
            throw new IOException(context + " (" + e.getClass().getSimpleName() + ")", e);
        }
        if (failure != null) {
            throw new IOException(context + " (" + failure + ")");
        }
    }

    private static HttpPost request(HttpEndpointDestination destination, String arn, List<byte[]> records,
                                    Instant now, String id) throws IOException {
        EndpointConfiguration endpoint = destination.getEndpointConfiguration();
        URI uri = URI.create(endpoint.getUrl());
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getUserInfo() != null
                || uri.getFragment() != null) {
            throw new IOException("Invalid Firehose HTTPS destination");
        }
        if ((destination.getSecretsManagerConfiguration() != null
                && Boolean.TRUE.equals(destination.getSecretsManagerConfiguration().getEnabled()))
                || (destination.getProcessingConfiguration() != null
                && Boolean.TRUE.equals(destination.getProcessingConfiguration().getEnabled()))) {
            throw new IOException("HTTP delivery requires direct credentials and unprocessed records");
        }
        HttpPost post = new HttpPost(uri);
        post.setHeader("X-Amz-Firehose-Request-Id", id);
        post.setHeader("X-Amz-Firehose-Protocol-Version", "1.0");
        post.setHeader("X-Amz-Firehose-Source-Arn", arn);
        if (endpoint.getAccessKey() != null) {
            if (!HttpHeaderFields.isValidValue(endpoint.getAccessKey())) {
                throw new IOException("Invalid Firehose access key header");
            }
            post.setHeader("X-Amz-Firehose-Access-Key", endpoint.getAccessKey());
        }
        RequestConfiguration config = destination.getRequestConfiguration();
        if (config != null && config.getCommonAttributes() != null) {
            Map<String, String> attributes = new LinkedHashMap<>();
            for (CommonAttribute attribute : config.getCommonAttributes()) {
                attributes.put(attribute.getAttributeName(), attribute.getAttributeValue());
            }
            post.setHeader("X-Amz-Firehose-Common-Attributes",
                    JSON.writer().with(JsonWriteFeature.ESCAPE_NON_ASCII)
                            .writeValueAsString(Map.of("commonAttributes", attributes)));
        }
        byte[] body = JSON.writeValueAsBytes(Map.of("requestId", id, "timestamp", now.toEpochMilli(),
                "records", records.stream().map(data -> Map.of("data", data)).toList()));
        if (config != null && "GZIP".equals(config.getContentEncoding())) {
            body = FirehoseCompression.GZIP.compress(body);
            post.setHeader("Content-Encoding", "gzip");
        }
        post.setEntity(new ByteArrayEntity(body, ContentType.create("application/json")));
        return post;
    }

    private static String acknowledgementFailure(ClassicHttpResponse response, String id) throws IOException {
        if (response.getCode() != 200) {
            return "unexpected status";
        }
        if (response.containsHeader("Content-Encoding")
                || !response.containsHeader("Content-Length") || response.getEntity() == null
                || response.getEntity().getContentLength() > MAX_RESPONSE_BYTES
                || response.getEntity().getContentLength() <= 0
                || !ContentType.APPLICATION_JSON.isSameMimeType(ContentType.parse(response.getEntity().getContentType()))) {
            return "invalid response headers";
        }
        JsonNode answer = JSON.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                .readTree(response.getEntity().getContent().readNBytes(MAX_RESPONSE_BYTES + 1));
        if (!id.equals(answer.path("requestId").asString())) {
            return "mismatched request ID";
        }
        return answer.path("timestamp").isIntegralNumber() ? null : "invalid timestamp";
    }

    @Override
    @PreDestroy
    public void close() throws IOException {
        client.close();
    }
}

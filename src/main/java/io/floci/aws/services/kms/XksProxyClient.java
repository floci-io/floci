package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.ValidatingDnsResolver;
import io.floci.aws.core.common.auth.SigV4Signer;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.ConnectTimeoutException;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.config.TlsConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.io.entity.ByteArrayEntity;
import org.apache.hc.core5.http2.HttpVersionPolicy;
import org.apache.hc.core5.util.Timeout;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLException;
import java.io.IOException;
import java.io.InputStream;
import java.net.ConnectException;
import java.net.InetAddress;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Calls an external key store proxy's {@code GetHealthStatus} ({@code POST <endpoint><path>/health}) as KMS does when
 * it connects the store: SigV4-signed with the store's credential for the {@code kms-xks-proxy} service, answered
 * within the 250 ms the XKS proxy API specification gives every call, and read into the {@code ConnectionErrorCode}
 * KMS reports for the outcome.
 *
 * <p>The proxy is a URL the caller chose, so the call refuses an IP-literal endpoint and a host that resolves to a
 * loopback, private, link-local or metadata address, follows no redirect and reads at most
 * {@value #MAX_RESPONSE_BYTES} bytes. A host named in {@code floci.services.kms.xks.allowed-private-proxy-hosts} may
 * resolve to a loopback or private address, never to a link-local or metadata one.
 */
@ApplicationScoped
public class XksProxyClient {

    private static final Logger LOG = Logger.getLogger(XksProxyClient.class);

    static final Duration DEADLINE = Duration.ofMillis(250);
    static final int MAX_RESPONSE_BYTES = 64 * 1024;
    static final String SIGNING_SERVICE = "kms-xks-proxy";

    static final String NOT_REACHABLE = "XKS_PROXY_NOT_REACHABLE";
    static final String TIMED_OUT = "XKS_PROXY_TIMED_OUT";
    static final String INVALID_RESPONSE = "XKS_PROXY_INVALID_RESPONSE";
    static final String INVALID_CONFIGURATION = "XKS_PROXY_INVALID_CONFIGURATION";
    static final String INVALID_TLS_CONFIGURATION = "XKS_PROXY_INVALID_TLS_CONFIGURATION";
    static final String ACCESS_DENIED = "XKS_PROXY_ACCESS_DENIED";
    static final String INVALID_CREDENTIALS = "INVALID_CREDENTIALS";

    /** The XKS endpoint pattern admits dotted digits, which Java reads as an IPv4 address rather than a name. */
    private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9.]+");
    private static final Set<String> EKM_HEALTH = Set.of("ACTIVE", "DEGRADED", "UNAVAILABLE");
    private static final int MAX_EKM_FLEET_DETAILS = 10;
    /** The host lookups that may run at once; a lookup past its deadline keeps its thread until the resolver answers. */
    private static final int MAX_LOOKUPS = 16;

    /** The proxy credential a request is signed with. */
    record Credential(String accessKeyId, String secretAccessKey) {
    }

    private final CloseableHttpClient client;
    private final ScheduledExecutorService deadlines;
    private final ThreadPoolExecutor lookups;
    private final Duration deadline;
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Inject
    public XksProxyClient(EmulatorConfig config) {
        this(SystemDefaultDnsResolver.INSTANCE,
                config.services().kms().xks().allowedPrivateProxyHosts().orElse(List.of()), null, DEADLINE);
    }

    XksProxyClient(DnsResolver delegate, Collection<String> allowedPrivateProxyHosts, SSLContext sslContext,
                   Duration deadline) {
        this.deadline = deadline;
        this.deadlines = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "kms-xks-proxy-deadline");
            thread.setDaemon(true);
            return thread;
        });
        this.lookups = new ThreadPoolExecutor(0, MAX_LOOKUPS, 30, TimeUnit.SECONDS, new SynchronousQueue<>(), runnable -> {
            Thread thread = new Thread(runnable, "kms-xks-proxy-lookup");
            thread.setDaemon(true);
            return thread;
        });
        Timeout timeout = Timeout.of(deadline);
        PoolingHttpClientConnectionManagerBuilder connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(validatingResolver(withDeadline(delegate), allowedPrivateProxyHosts))
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(timeout)
                        .setSocketTimeout(timeout)
                        .build())
                .setDefaultTlsConfig(TlsConfig.custom()
                        .setHandshakeTimeout(timeout)
                        .setVersionPolicy(HttpVersionPolicy.FORCE_HTTP_1)
                        .build());
        if (sslContext != null) {
            connections.setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(sslContext).buildClassic());
        }
        this.client = HttpClients.custom()
                .setConnectionManager(connections.build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(timeout)
                        .setResponseTimeout(timeout)
                        .setRedirectsEnabled(false)
                        .setContentCompressionEnabled(false)
                        .build())
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .disableContentCompression()
                .disableCookieManagement()
                .build();
    }

    /**
     * Asks the proxy at {@code uriEndpoint} and {@code uriPath} for its health, in {@code region}, for the KMS
     * operation {@code kmsOperation} whose request id is {@code kmsRequestId}.
     *
     * @return {@code null} when the proxy answers with a health status, otherwise the {@code ConnectionErrorCode}
     */
    String checkHealth(String uriEndpoint, String uriPath, String region, Credential credential,
                       String kmsRequestId, String kmsOperation) {
        URI uri = URI.create(uriEndpoint + uriPath + "/health");
        if (uri.getHost() == null || IPV4_LITERAL.matcher(uri.getHost()).matches()) {
            return NOT_REACHABLE;
        }
        HttpPost post;
        try {
            byte[] body = mapper.writeValueAsBytes(Map.of("requestMetadata",
                    Map.of("kmsRequestId", kmsRequestId, "kmsOperation", kmsOperation)));
            post = new HttpPost(uri);
            Map<String, List<String>> headers = SigV4Signer.sign("POST", uri, body, region, SIGNING_SERVICE,
                    credential.accessKeyId(), credential.secretAccessKey(), null,
                    Map.of("content-type", List.of("application/json")), Instant.now());
            headers.forEach((name, values) -> values.forEach(value -> post.addHeader(name, value)));
            post.setEntity(new ByteArrayEntity(body, null));
        } catch (Exception e) {
            throw new IllegalStateException("Could not sign the GetHealthStatus request to " + uriEndpoint, e);
        }
        ScheduledFuture<?> cancellation = deadlines.schedule(post::cancel, deadline.toMillis(), TimeUnit.MILLISECONDS);
        try {
            // Closing the response unread discards the connection, so an answer refused on its status is never read.
            try (ClassicHttpResponse response = client.executeOpen(null, post, null)) {
                int status = response.getCode();
                if (status == 401) {
                    return INVALID_CREDENTIALS;
                }
                if (status == 403) {
                    return ACCESS_DENIED;
                }
                return outcome(status, read(response.getEntity()));
            }
        } catch (IOException e) {
            String code = post.isCancelled() ? TIMED_OUT : failure(e);
            LOG.debugv(e, "GetHealthStatus to {0} failed: {1}", uriEndpoint, code);
            return code;
        } finally {
            cancellation.cancel(false);
        }
    }

    private static String failure(IOException e) {
        return switch (e) {
            case LookupTimeoutException ignored -> TIMED_OUT;
            case ConnectTimeoutException ignored -> NOT_REACHABLE;
            case UnknownHostException ignored -> NOT_REACHABLE;
            case ConnectException ignored -> NOT_REACHABLE;
            case NoRouteToHostException ignored -> NOT_REACHABLE;
            case SSLException ignored -> INVALID_TLS_CONFIGURATION;
            case SocketTimeoutException ignored -> TIMED_OUT;
            case ResponseTooLargeException ignored -> INVALID_RESPONSE;
            default -> NOT_REACHABLE;
        };
    }

    private String outcome(int status, byte[] payload) {
        JsonNode body = parse(payload);
        if (status == 200) {
            if (!isHealthStatus(body)) {
                return INVALID_RESPONSE;
            }
            return everyKeyManagerUnavailable(body) ? NOT_REACHABLE : null;
        }
        String errorName = body == null ? "" : body.path("errorName").asString("");
        return switch (errorName) {
            case "AuthenticationFailedException" -> INVALID_CREDENTIALS;
            case "AccessDeniedException" -> ACCESS_DENIED;
            case "InvalidUriPathException" -> INVALID_CONFIGURATION;
            case "ThrottlingException", "DependencyTimeoutException" -> NOT_REACHABLE;
            default -> INVALID_RESPONSE;
        };
    }

    /** Whether {@code body} carries every member the specification requires of a GetHealthStatus response. */
    private static boolean isHealthStatus(JsonNode body) {
        if (body == null || !body.isObject()) {
            return false;
        }
        JsonNode fleetSize = body.path("xksProxyFleetSize");
        if (!fleetSize.isIntegralNumber() || fleetSize.asLong() <= 0) {
            return false;
        }
        for (String member : List.of("xksProxyVendor", "xksProxyModel", "ekmVendor")) {
            if (!body.path(member).isString()) {
                return false;
            }
        }
        JsonNode details = body.path("ekmFleetDetails");
        if (!details.isArray() || details.isEmpty() || details.size() > MAX_EKM_FLEET_DETAILS) {
            return false;
        }
        for (JsonNode detail : details) {
            if (!detail.path("id").isString() || !detail.path("model").isString()
                    || !EKM_HEALTH.contains(detail.path("healthStatus").asString(""))) {
                return false;
            }
        }
        return true;
    }

    /**
     * Whether every external key manager of a well-formed GetHealthStatus {@code body} is {@code UNAVAILABLE}, which
     * fails a connection with {@code XKS_PROXY_NOT_REACHABLE}.
     */
    private static boolean everyKeyManagerUnavailable(JsonNode body) {
        for (JsonNode detail : body.path("ekmFleetDetails")) {
            if (!"UNAVAILABLE".equals(detail.path("healthStatus").asString(""))) {
                return false;
            }
        }
        return true;
    }

    private JsonNode parse(byte[] payload) {
        try {
            return payload.length == 0 ? null : mapper.readTree(payload);
        } catch (RuntimeException e) {
            LOG.debugv(e, "The external key store proxy answered with a body that is not JSON");
            return null;
        }
    }

    private static byte[] read(HttpEntity entity) throws IOException {
        if (entity == null) {
            return new byte[0];
        }
        try (InputStream in = entity.getContent()) {
            byte[] bytes = in.readNBytes(MAX_RESPONSE_BYTES + 1);
            if (bytes.length > MAX_RESPONSE_BYTES) {
                throw new ResponseTooLargeException();
            }
            return bytes;
        }
    }

    /**
     * {@code delegate} held to the deadline: a lookup that has not answered by then, or one that finds every lookup
     * thread taken, fails at once, so a slow resolver cannot hold the threads that connect stores.
     */
    private DnsResolver withDeadline(DnsResolver delegate) {
        return new DnsResolver() {
            @Override
            public InetAddress[] resolve(String host) throws UnknownHostException {
                Future<InetAddress[]> lookup;
                try {
                    lookup = lookups.submit(() -> delegate.resolve(host));
                } catch (RejectedExecutionException e) {
                    throw unresolved(new UnknownHostException("Too many external key store proxy lookups are "
                            + "running to resolve " + host), e);
                }
                try {
                    return lookup.get(deadline.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    lookup.cancel(true);
                    throw unresolved(new LookupTimeoutException(host, deadline), e);
                } catch (ExecutionException e) {
                    if (e.getCause() instanceof UnknownHostException unknown) {
                        throw unknown;
                    }
                    throw unresolved(new UnknownHostException("Could not resolve " + host), e.getCause());
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    lookup.cancel(true);
                    throw unresolved(new UnknownHostException("Interrupted resolving " + host), e);
                }
            }

            @Override
            public String resolveCanonicalHostname(String host) throws UnknownHostException {
                return delegate.resolveCanonicalHostname(host);
            }
        };
    }

    private static UnknownHostException unresolved(UnknownHostException failure, Throwable cause) {
        failure.initCause(cause);
        return failure;
    }

    private static DnsResolver validatingResolver(DnsResolver delegate, Collection<String> allowedPrivateProxyHosts) {
        Set<String> allowed = allowedPrivateProxyHosts.stream().map(XksProxyClient::normalizeHost)
                .collect(Collectors.toUnmodifiableSet());
        return new ValidatingDnsResolver(delegate, (host, addresses) -> {
            boolean privateAllowed = allowed.contains(normalizeHost(host));
            for (InetAddress address : addresses) {
                if (SsrfProtection.isMetadataAddress(address)
                        || (!privateAllowed && SsrfProtection.isBlockedAddress(address))) {
                    throw new UnknownHostException("External key store proxy host " + normalizeHost(host)
                            + " resolves to an address Floci does not call");
                }
            }
        }, XksProxyClient::normalizeHost);
    }

    /** {@code host} lowercased, without a trailing dot. The endpoint pattern admits ASCII names alone. */
    static String normalizeHost(String host) {
        String normalized = host.trim().toLowerCase(Locale.ROOT);
        while (normalized.endsWith(".")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return normalized;
    }

    @PreDestroy
    void close() {
        deadlines.shutdownNow();
        lookups.shutdownNow();
        try {
            client.close();
        } catch (IOException e) {
            LOG.debugv(e, "Closing the external key store proxy client failed");
        }
    }

    /** The proxy host did not resolve within the deadline. */
    private static final class LookupTimeoutException extends UnknownHostException {
        LookupTimeoutException(String host, Duration deadline) {
            super("External key store proxy host " + host + " did not resolve within " + deadline.toMillis() + " ms");
        }
    }

    /** The proxy's answer is longer than any GetHealthStatus response the specification describes. */
    private static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException() {
            super("The external key store proxy response exceeds " + MAX_RESPONSE_BYTES + " bytes");
        }
    }
}

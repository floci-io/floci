package io.floci.aws.services.cognito;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.ValidatingDnsResolver;
import io.floci.aws.services.cognito.model.IdentityProvider;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.DnsResolver;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.routing.RoutingSupport;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.HttpEntity;
import org.apache.hc.core5.http.HttpException;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;

/**
 * Fetches an identity provider's endpoints for hosted-UI federation. Floci makes these requests itself, so it
 * connects only to the address it checked, refuses link-local and instance-metadata addresses, and follows no
 * redirect. Loopback and private addresses stay reachable for a local identity provider.
 */
@ApplicationScoped
public class CognitoOidcClient implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(CognitoOidcClient.class);
    private static final Timeout CONNECT_TIMEOUT = Timeout.ofSeconds(10);
    private static final Timeout REQUEST_TIMEOUT = Timeout.ofSeconds(15);
    private static final Duration REQUEST_DEADLINE = Duration.ofSeconds(15);
    private static final int MAX_RESPONSE_BYTES = 1024 * 1024;
    private static final String GOOGLE_ISSUER = "https://accounts.google.com";

    private final CloseableHttpClient httpClient;
    private final ObjectMapper objectMapper;
    private final String googleIssuer;
    private final Duration requestDeadline;
    // The system resolver may ignore interruption, so a slow lookup runs here while the caller waits only until the
    // deadline. The pool also bounds how many such lookups can be outstanding, and idle workers exit.
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(16), runnable -> {
        Thread thread = new Thread(runnable, "cognito-idp-request");
        thread.setDaemon(true);
        return thread;
    });

    @Inject
    public CognitoOidcClient(ObjectMapper objectMapper, EmulatorConfig config) {
        this(SystemDefaultDnsResolver.INSTANCE, ContainerCaBundle.sslContext(config).orElse(null), objectMapper,
                config.services().cognito().googleIssuer(), REQUEST_DEADLINE);
    }

    CognitoOidcClient(ObjectMapper objectMapper) {
        this(SystemDefaultDnsResolver.INSTANCE, objectMapper, GOOGLE_ISSUER);
    }

    CognitoOidcClient(ObjectMapper objectMapper, String googleIssuer) {
        this(SystemDefaultDnsResolver.INSTANCE, objectMapper, googleIssuer);
    }

    /** Injects the DNS boundary so tests can check the address policy without external DNS. */
    CognitoOidcClient(DnsResolver dnsResolver, ObjectMapper objectMapper, String googleIssuer) {
        this(dnsResolver, null, objectMapper, googleIssuer, REQUEST_DEADLINE);
    }

    /** Also shortens the wall-clock deadline of each exchange, so tests can check it without waiting 15 seconds. */
    CognitoOidcClient(DnsResolver dnsResolver, ObjectMapper objectMapper, String googleIssuer,
                      Duration requestDeadline) {
        this(dnsResolver, null, objectMapper, googleIssuer, requestDeadline);
    }

    private CognitoOidcClient(DnsResolver dnsResolver, SSLContext sslContext, ObjectMapper objectMapper,
                              String googleIssuer, Duration requestDeadline) {
        this.httpClient = httpClient(checkedResolver(dnsResolver), sslContext);
        this.objectMapper = objectMapper;
        this.googleIssuer = googleIssuer;
        this.requestDeadline = requestDeadline;
        workers.allowCoreThreadTimeOut(true);
    }

    private static CloseableHttpClient httpClient(DnsResolver resolver, SSLContext sslContext) {
        PoolingHttpClientConnectionManagerBuilder connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(resolver)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(CONNECT_TIMEOUT)
                        .setSocketTimeout(REQUEST_TIMEOUT)
                        .build());
        if (sslContext != null) {
            connections.setTlsSocketStrategy(ClientTlsStrategyBuilder.create().setSslContext(sslContext).buildClassic());
        }
        return HttpClients.custom()
                .setConnectionManager(connections.build())
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(CONNECT_TIMEOUT)
                        .setResponseTimeout(REQUEST_TIMEOUT)
                        .setRedirectsEnabled(false)
                        .build())
                .disableRedirectHandling()
                .disableAutomaticRetries()
                .disableCookieManagement()
                .build();
    }

    /**
     * Hands the connection the addresses it checked, so a name that answers differently the second time cannot
     * reach a metadata address.
     */
    static DnsResolver checkedResolver(DnsResolver delegate) {
        return new ValidatingDnsResolver(delegate, (host, addresses) -> {
            for (InetAddress address : addresses) {
                if (SsrfProtection.isMetadataAddress(address)) {
                    throw new BlockedEndpointAddressException(host);
                }
            }
        });
    }

    /** An identity provider endpoint's host resolves to a link-local or instance-metadata address. */
    static final class BlockedEndpointAddressException extends UnknownHostException {

        BlockedEndpointAddressException(String host) {
            super("Identity provider endpoint resolves to a link-local or metadata address: " + host);
        }
    }

    @PreDestroy
    @Override
    public void close() {
        workers.shutdownNow();
        try {
            httpClient.close();
        } catch (IOException e) {
            LOG.debugv("Could not close the identity provider client: {0}", e.getMessage());
        }
    }

    IdentityProvider googleProvider(IdentityProvider provider) {
        Map<String, String> details = new LinkedHashMap<>(provider.getProviderDetails());
        details.putAll(googleEndpoints(provider.getProviderName()));
        IdentityProvider resolved = new IdentityProvider();
        resolved.setUserPoolId(provider.getUserPoolId());
        resolved.setProviderName(provider.getProviderName());
        resolved.setProviderType(provider.getProviderType());
        resolved.setProviderDetails(details);
        resolved.setAttributeMapping(provider.getAttributeMapping());
        resolved.setIdpIdentifiers(provider.getIdpIdentifiers());
        resolved.setCreationDate(provider.getCreationDate());
        resolved.setLastModifiedDate(provider.getLastModifiedDate());
        return resolved;
    }

    private Map<String, String> googleEndpoints(String providerName) {
        if (GOOGLE_ISSUER.equals(googleIssuer)) {
            return Map.of("authorize_url", "https://accounts.google.com/o/oauth2/v2/auth",
                    "token_url", "https://oauth2.googleapis.com/token",
                    "attributes_url", "https://openidconnect.googleapis.com/v1/userinfo",
                    "oidc_issuer", GOOGLE_ISSUER);
        }
        validateGoogleIssuer(providerName);
        String discoveryUrl = googleIssuer + (googleIssuer.endsWith("/") ? "" : "/")
                + ".well-known/openid-configuration";
        HttpUriRequestBase request = buildRequest(discoveryUrl, providerName, "discovery", uri -> {
            HttpGet get = new HttpGet(uri);
            get.addHeader("Accept", "application/json");
            return get;
        });
        JsonNode discovery = send(request, providerName, "discovery", "discovery request");
        if (!googleIssuer.equals(JsonNodes.asText(discovery.path("issuer")))) {
            throw new AwsException("InvalidParameterException", "Identity provider discovery issuer does not match "
                    + "the configured Google issuer", 400);
        }
        Map<String, String> endpoints = new LinkedHashMap<>();
        endpoints.put("authorize_url", discoveryEndpoint(discovery, "authorization_endpoint", providerName));
        endpoints.put("token_url", discoveryEndpoint(discovery, "token_endpoint", providerName));
        endpoints.put("attributes_url", discoveryEndpoint(discovery, "userinfo_endpoint", providerName));
        endpoints.put("oidc_issuer", googleIssuer);
        return endpoints;
    }

    private void validateGoogleIssuer(String providerName) {
        try {
            URI issuer = URI.create(googleIssuer);
            if (issuer.getRawQuery() != null || issuer.getRawFragment() != null || issuer.getUserInfo() != null) {
                throw new IllegalArgumentException("Issuer must not contain query, fragment or user info");
            }
            buildRequest(googleIssuer, providerName, "issuer", HttpGet::new);
        } catch (IllegalArgumentException exception) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid Google issuer configured", 400);
        }
    }

    private String discoveryEndpoint(JsonNode discovery, String name, String providerName) {
        JsonNode endpoint = discovery.get(name);
        if (endpoint == null || !endpoint.isString() || JsonNodes.asText(endpoint).isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider discovery is missing " + name, 400);
        }
        String value = JsonNodes.asText(endpoint);
        buildRequest(value, providerName, name, HttpGet::new);
        return value;
    }

    public JsonNode exchangeCode(IdentityProvider provider, String code, String redirectUri) {
        String tokenEndpoint = requiredEndpoint(provider, "token_url", "token");
        Map<String, String> form = new LinkedHashMap<>();
        form.put("grant_type", "authorization_code");
        form.put("client_id", requiredProviderDetail(provider, "client_id"));
        String clientSecret = provider.getProviderDetails().get("client_secret");
        if (clientSecret != null && !clientSecret.isBlank()) {
            form.put("client_secret", clientSecret);
        }
        form.put("code", code);
        form.put("redirect_uri", redirectUri);

        HttpUriRequestBase request = buildRequest(tokenEndpoint, provider.getProviderName(), "token", uri -> {
            HttpPost post = new HttpPost(uri);
            post.addHeader("Accept", "application/json");
            post.setEntity(new StringEntity(formEncode(form), ContentType.create("application/x-www-form-urlencoded")));
            return post;
        });
        return send(request, provider.getProviderName(), "token", "token exchange");
    }

    public JsonNode fetchClaims(IdentityProvider provider, String accessToken) {
        String claimsEndpoint = requiredEndpoint(provider, "attributes_url", "claims");
        if (accessToken == null || accessToken.isBlank()) {
            throw new AwsException("NotAuthorizedException", "Identity provider did not return an access token", 400);
        }

        HttpUriRequestBase request = buildRequest(claimsEndpoint, provider.getProviderName(), "claims", uri -> {
            HttpGet get = new HttpGet(uri);
            get.addHeader("Accept", "application/json");
            get.addHeader("Authorization", "Bearer " + accessToken);
            return get;
        });
        return send(request, provider.getProviderName(), "claims", "claims request");
    }

    private JsonNode send(HttpUriRequestBase request, String providerName, String endpointName, String operation) {
        // The client's timeouts bound each wait for bytes; the deadline bounds the whole exchange, the DNS lookup
        // included, as the JDK client's request timeout did.
        Future<IdpResponse> pending;
        try {
            pending = workers.submit(() -> exchange(request));
        } catch (RejectedExecutionException e) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
        }
        IdpResponse response;
        boolean completed = false;
        try {
            response = pending.get(requestDeadline.toMillis(), TimeUnit.MILLISECONDS);
            completed = true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " was interrupted",
                    400);
        } catch (TimeoutException e) {
            LOG.debugv("Identity provider {0} {1} endpoint did not answer within {2}", providerName, endpointName,
                    requestDeadline);
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof BlockedEndpointAddressException blocked) {
                LOG.debugv("Refused identity provider {0} {1} endpoint: {2}", providerName, endpointName,
                        blocked.getMessage());
                throw new AwsException("InvalidParameterException", "Identity provider " + providerName + " "
                        + endpointName + " endpoint resolves to a link-local or metadata address", 400);
            }
            if (e.getCause() instanceof IOException || e.getCause() instanceof IllegalArgumentException) {
                throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
            }
            if (e.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("Identity provider " + operation + " failed unexpectedly", e.getCause());
        } finally {
            if (!completed) {
                request.cancel();
                pending.cancel(true);
            }
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
        }
        if (response.body() == null) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation
                    + " returned an invalid response", 400);
        }
        JsonNode responseJson;
        try {
            responseJson = objectMapper.readTree(response.body());
        } catch (JacksonException e) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation + " failed", 400);
        }
        if (responseJson == null || !responseJson.isObject()) {
            throw new AwsException("NotAuthorizedException", "Identity provider " + operation
                    + " returned an invalid response", 400);
        }
        return responseJson;
    }

    /**
     * Reads a successful answer's body up to {@link #MAX_RESPONSE_BYTES}; the body is null when it is larger. An
     * answer whose body is not read in full cancels the request, so its connection is dropped rather than drained.
     */
    private IdpResponse exchange(HttpUriRequestBase request) throws IOException {
        ClassicHttpResponse response;
        try {
            response = httpClient.executeOpen(RoutingSupport.determineHost(request), request, null);
        } catch (HttpException e) {
            throw new IOException("Identity provider endpoint has no target host", e);
        }
        boolean complete = false;
        try {
            int status = response.getCode();
            HttpEntity entity = response.getEntity();
            if (status < 200 || status >= 300) {
                return new IdpResponse(status, null);
            }
            if (entity == null) {
                complete = true;
                return new IdpResponse(status, new byte[0]);
            }
            byte[] body = entity.getContentLength() > MAX_RESPONSE_BYTES
                    ? null
                    : entity.getContent().readNBytes(MAX_RESPONSE_BYTES + 1);
            if (body == null || body.length > MAX_RESPONSE_BYTES) {
                LOG.debugv("Identity provider response from {0} exceeds {1} bytes", request.getAuthority(),
                        MAX_RESPONSE_BYTES);
                return new IdpResponse(status, null);
            }
            complete = true;
            return new IdpResponse(status, body);
        } finally {
            if (complete) {
                response.close();
            } else {
                request.cancel();
                closeAborted(response);
            }
        }
    }

    /** Closes a response whose request was cancelled; reading the rest of it fails, as it should. */
    private static void closeAborted(ClassicHttpResponse response) {
        try {
            response.close();
        } catch (IOException e) {
            LOG.debugv("Closed an unfinished identity provider response: {0}", e.getMessage());
        }
    }

    private record IdpResponse(int statusCode, byte[] body) {
    }

    private String requiredEndpoint(IdentityProvider provider, String detailName, String endpointName) {
        String endpoint = provider.getProviderDetails().get(detailName);
        if (endpoint == null || endpoint.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " does not have a " + endpointName + " endpoint configured", 400);
        }
        return endpoint;
    }

    private HttpUriRequestBase buildRequest(String endpoint, String providerName, String endpointName,
                                            Function<URI, HttpUriRequestBase> requestFactory) {
        try {
            URI uri = URI.create(endpoint);
            if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
                throw new IllegalArgumentException("Unsupported URI scheme");
            }
            if (uri.getHost() == null || uri.getHost().isBlank() || uri.getRawUserInfo() != null) {
                throw new IllegalArgumentException("Endpoint must name a host and no user info");
            }
            return requestFactory.apply(uri);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameterException", "Identity provider " + providerName
                    + " has an invalid " + endpointName + " endpoint", 400);
        }
    }

    private String requiredProviderDetail(IdentityProvider provider, String detailName) {
        String value = provider.getProviderDetails().get(detailName);
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidParameterException", "Identity provider " + provider.getProviderName()
                    + " does not have " + detailName + " configured", 400);
        }
        return value;
    }

    private String formEncode(Map<String, String> form) {
        StringBuilder encoded = new StringBuilder();
        for (Map.Entry<String, String> entry : form.entrySet()) {
            if (!encoded.isEmpty()) {
                encoded.append('&');
            }
            encoded.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
            encoded.append('=');
            encoded.append(URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8));
        }
        return encoded.toString();
    }
}

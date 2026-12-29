package io.floci.aws.services.amplifygen3;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.ValidatingDnsResolver;
import io.floci.aws.services.amplifygen3.model.Gen3IdentityProvider.Oidc;
import io.floci.aws.services.cognito.CognitoService;
import io.quarkus.vertx.http.HttpServer;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.hc.client5.http.SystemDefaultDnsResolver;
import org.apache.hc.client5.http.classic.methods.HttpGet;
import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.classic.methods.HttpUriRequestBase;
import org.apache.hc.client5.http.entity.UrlEncodedFormEntity;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.client5.http.ssl.ClientTlsStrategyBuilder;
import org.apache.hc.core5.http.HttpHeaders;
import org.apache.hc.core5.http.NameValuePair;
import org.apache.hc.core5.http.message.BasicNameValuePair;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.URLEncoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.IntSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Asks an OpenID Connect provider for its discovery document and for tokens. */
@ApplicationScoped
public class Gen3OidcClient {

    /** Amplify User Guide, "Use an OIDC provider". */
    private static final Duration DISCOVERY_TIMEOUT = Duration.ofSeconds(3);
    private static final Duration TOKEN_TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_BYTES = 1024 * 1024;
    private static final Logger LOG = Logger.getLogger(Gen3OidcClient.class);
    private static final Pattern USER_POOL =
            Pattern.compile("https://cognito-idp\\.([a-z0-9-]+)\\.([a-z0-9.-]+)/([\\w-]+)/?");

    private final CloseableHttpClient client;
    private final CognitoService cognito;
    private final EmulatorConfig config;
    private final IntSupplier port;
    private final ObjectMapper objectMapper;

    @Inject
    public Gen3OidcClient(CognitoService cognito, EmulatorConfig config, HttpServer server,
                          ObjectMapper objectMapper) {
        this(cognito, config, server::getPort, objectMapper);
    }

    /** @param port what Floci listens on */
    Gen3OidcClient(CognitoService cognito, EmulatorConfig config, IntSupplier port, ObjectMapper objectMapper) {
        this.cognito = cognito;
        this.config = config;
        this.port = port;
        this.objectMapper = objectMapper;
        PoolingHttpClientConnectionManagerBuilder connections = PoolingHttpClientConnectionManagerBuilder.create()
                .setDnsResolver(new ValidatingDnsResolver(SystemDefaultDnsResolver.INSTANCE,
                        Gen3OidcClient::refuseMetadata));
        ContainerCaBundle.sslContext(config).ifPresent(trusted -> connections.setTlsSocketStrategy(
                ClientTlsStrategyBuilder.create().setSslContext(trusted).buildClassic()));
        this.client = HttpClients.custom().setConnectionManager(connections.build()).disableRedirectHandling()
                .disableAutomaticRetries().disableCookieManagement().build();
    }

    /** The provider gave no answer that can be used. */
    static final class ProviderException extends Exception {

        ProviderException(String message) {
            super(message);
        }
    }

    /** The members of a discovery document Amplify has a use for. {@code claims} is null when it lists none. */
    record Discovery(String issuer, String authorizationEndpoint, String tokenEndpoint, List<String> claims,
                     boolean secretInForm) {
    }

    @PreDestroy
    void close() throws IOException {
        client.close();
    }

    private static void refuseMetadata(String host, InetAddress[] addresses) throws UnknownHostException {
        for (InetAddress address : addresses) {
            if (SsrfProtection.isMetadataAddress(address)) {
                throw new UnknownHostException(host + " leads to a link-local or metadata address");
            }
        }
    }

    Discovery discover(String issuerUrl) throws ProviderException {
        JsonNode document = send(new HttpGet(uri(issuer(issuerUrl).replaceFirst("/+$", "")
                + "/.well-known/openid-configuration")), DISCOVERY_TIMEOUT);
        JsonNode methods = document.path("token_endpoint_auth_methods_supported");
        String authorizationEndpoint = text(document, "authorization_endpoint");
        String tokenEndpoint = text(document, "token_endpoint");
        // The secret goes there, and the tokens are trusted since they come from there.
        if (!isOwn(issuer(issuerUrl)) && !(isSecure(authorizationEndpoint) && isSecure(tokenEndpoint))) {
            throw new ProviderException("The identity provider has an endpoint that is not at an https URL.");
        }
        return new Discovery(text(document, "issuer"), authorizationEndpoint, tokenEndpoint,
                document.path("claims_supported").isArray() ? texts(document.get("claims_supported")) : null,
                methods.isArray() && !texts(methods).contains("client_secret_basic")
                        && texts(methods).contains("client_secret_post"));
    }

    /** Floci's own user pools are also known by the issuer they have on AWS. */
    private String issuer(String url) {
        Matcher pool = USER_POOL.matcher(url);
        return pool.matches() && pool.group(2).equals(AwsRegions.dnsSuffixFor(pool.group(1)))
                ? cognito.getIssuer(pool.group(3)) : url;
    }

    /** The answer of the token endpoint to {@code grant}. */
    JsonNode tokens(Oidc provider, Map<String, String> grant) throws ProviderException {
        HttpPost request = new HttpPost(uri(provider.tokenEndpoint()));
        List<NameValuePair> form = new ArrayList<>();
        provider.tokenRequestParams().forEach((name, value) -> {
            if (!grant.containsKey(name)) {
                form.add(new BasicNameValuePair(name, value));
            }
        });
        grant.forEach((name, value) -> form.add(new BasicNameValuePair(name, value)));
        form.add(new BasicNameValuePair("client_id", provider.clientId()));
        if (provider.secretInForm()) {
            form.add(new BasicNameValuePair("client_secret", provider.clientSecret()));
        } else {
            // OAuth 2.0 (RFC 6749, section 2.3.1) encodes both. Cognito takes them as they are, so Floci's does too.
            String login = isOwn(provider.tokenEndpoint()) ? provider.clientId() + ":" + provider.clientSecret()
                    : encoded(provider.clientId()) + ":" + encoded(provider.clientSecret());
            request.setHeader(HttpHeaders.AUTHORIZATION, "Basic "
                    + Base64.getEncoder().encodeToString(login.getBytes(StandardCharsets.UTF_8)));
        }
        request.setEntity(new UrlEncodedFormEntity(form, StandardCharsets.UTF_8));
        return send(request, TOKEN_TIMEOUT);
    }

    private boolean isOwn(String url) {
        return url.startsWith(config.effectiveBaseUrl() + "/");
    }

    private static boolean isSecure(String url) {
        return url.regionMatches(true, 0, "https://", 0, 8);
    }

    /** A URL of Floci's own is asked for on this machine: its host and port are those its clients know it by. */
    private URI uri(String url) throws ProviderException {
        try {
            return URI.create(isOwn(url) ? "http://127.0.0.1:" + port.getAsInt()
                    + url.substring(config.effectiveBaseUrl().length()) : url);
        } catch (IllegalArgumentException e) {
            throw new ProviderException("The identity provider has an endpoint that is no URL.");
        }
    }

    private JsonNode send(HttpUriRequestBase request, Duration timeout) throws ProviderException {
        request.setHeader(HttpHeaders.ACCEPT, "application/json");
        FutureTask<JsonNode> exchange = new FutureTask<>(() -> client.execute(request, response -> {
            byte[] body = response.getEntity() == null ? new byte[0]
                    : response.getEntity().getContent().readNBytes(MAX_BYTES);
            if (response.getCode() != 200) {
                throw new IOException("it answered with the status " + response.getCode());
            }
            return objectMapper.readTree(body);
        }));
        // The client has a limit for each wait only, and none for looking up the host.
        Thread.ofVirtual().start(exchange);
        try {
            JsonNode answer = exchange.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (answer.isObject()) {
                return answer;
            }
            throw new ProviderException("The identity provider did not answer with a JSON object.");
        } catch (TimeoutException e) {
            request.cancel();
            throw new ProviderException("The identity provider did not answer in time.");
        } catch (InterruptedException e) {
            request.cancel();
            Thread.currentThread().interrupt();
            throw new ProviderException("The request to the identity provider was interrupted.");
        } catch (ExecutionException e) {
            if (!(e.getCause() instanceof IOException) && !(e.getCause() instanceof JacksonException)) {
                throw new IllegalStateException(e.getCause());
            }
            LOG.debugv("No answer from the identity provider at {0}: {1}", request.getAuthority(),
                    e.getCause().getMessage());
            throw new ProviderException("The identity provider refused the request or could not be reached.");
        }
    }

    private static String text(JsonNode document, String member) throws ProviderException {
        String text = document.path(member).stringValue("");
        if (text.isBlank()) {
            throw new ProviderException("The discovery document of the identity provider has no " + member + ".");
        }
        return text;
    }

    /** A claim is one value or a list of them, and so is each list of a discovery document read. */
    static List<String> texts(JsonNode value) {
        if (value.isArray()) {
            return value.valueStream().map(entry -> entry.asString("")).toList();
        }
        return value.isMissingNode() || value.isNull() || value.isObject() ? List.of() : List.of(value.asString());
    }

    static String encoded(String text) {
        return URLEncoder.encode(text, StandardCharsets.UTF_8);
    }
}

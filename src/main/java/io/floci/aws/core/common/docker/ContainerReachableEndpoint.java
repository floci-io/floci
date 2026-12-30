package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.core.docker.DockerHostResolver;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;

import java.util.Optional;

/**
 * Computes the Floci base URL reachable from <em>inside</em> a Docker container that Floci launches.
 *
 * <p>When the embedded DNS server is active, containers built with
 * {@code ContainerBuilder.Builder.withEmbeddedDns()} have it wired as their resolver and can reach Floci by
 * the configured hostname (or the default DNS suffix). Otherwise we fall back to the raw Docker host
 * address (e.g. {@code host.docker.internal} or the bridge IP) resolved by {@link DockerHostResolver}.
 *
 * <p>This is the single definition of "how a container reaches Floci", shared by:
 * <ul>
 *   <li>{@code LaunchedContainerAwsEnv}, which sets the AWS endpoint for Lambda, ECS, Flink and MWAA
 *       containers</li>
 *   <li>{@code Ec2ContainerManager}, for the {@code AWS_ENDPOINT_URL} of EC2 instance containers</li>
 *   <li>{@code CustomResourceCfnProvisioner}, for the {@code ResponseURL} a custom resource
 *       Lambda PUTs its result to</li>
 *   <li>{@code FlociDuckClient}, for the S3 endpoint the DuckDB sidecar calls</li>
 *   <li>{@code EksPodIdentityWebhook}, for the {@code AWS_ENDPOINT_URL} of EKS pods, through
 *       {@link #baseUrl(boolean)}: without the embedded DNS server when the Docker host is an IP address, and with
 *       it, when it is a name, for a cluster whose pods resolve through that server</li>
 *   <li>{@code EksClusterManager}, for the URL the k3s API server calls the Pod Identity admission webhook
 *       on, through {@link #httpsBaseUrl(boolean)}</li>
 *   <li>{@code ContainerLauncher}, for the https {@code AWS_ENDPOINT_URL} of a Lambda function on a managed
 *       runtime, through {@link #httpsBaseUrl(boolean)}</li>
 * </ul>
 *
 * <p>Lambda pods on Kubernetes do not use it: {@code KubernetesFlociAddressResolver} builds their
 * endpoint without the embedded DNS server.
 *
 * <p>Shared code: floci-core has this class too. Replace this copy once {@code floci-core.version} includes it, see
 * <a href="https://github.com/floci-io/floci/issues/12918">#12918</a>.
 */
@ApplicationScoped
public class ContainerReachableEndpoint {

    private final EmulatorConfig config;
    private final DockerHostResolver dockerHostResolver;
    private final EmbeddedDnsServer embeddedDnsServer;
    private final TlsCertificateManager tlsCertificates;
    private final int httpPort;

    @Inject
    public ContainerReachableEndpoint(EmulatorConfig config,
                                      DockerHostResolver dockerHostResolver,
                                      EmbeddedDnsServer embeddedDnsServer,
                                      TlsCertificateManager tlsCertificates,
                                      @ConfigProperty(name = "quarkus.http.port") int httpPort) {
        this.config = config;
        this.dockerHostResolver = dockerHostResolver;
        this.embeddedDnsServer = embeddedDnsServer;
        this.tlsCertificates = tlsCertificates;
        this.httpPort = httpPort;
    }

    /**
     * The Floci {@code http://host:port} base URL reachable from inside a launched Docker container.
     *
     * <p>The port is the one Floci listens on, not the port in {@code floci.base-url}: base-url
     * advertises the host-facing address, which differs under a port mapping such as
     * {@code -p 4811:4566} and is refused inside the Docker network. That is
     * {@code quarkus.http.port}, which defaults to {@code floci.port} but can be overridden on its
     * own; with TLS enabled the HTTP server moves to a loopback-only internal port and the public
     * listener is {@code TlsProxyServer} on {@code floci.port}.
     */
    public String baseUrl() {
        return baseUrl(true);
    }

    /** Uses the Docker host when the container does not receive Floci's DNS resolver. */
    public String baseUrl(boolean useEmbeddedDns) {
        return "http://" + host(useEmbeddedDns) + ":" + port();
    }

    private String host(boolean useEmbeddedDns) {
        return useEmbeddedDns && embeddedDnsServer.getServerIp().isPresent()
                ? config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX)
                : dockerHostResolver.resolve();
    }

    /** The port of {@link #baseUrl()}: the one a launched container can reach Floci on. */
    public int port() {
        return config.tls().enabled() ? config.port() : httpPort;
    }

    /**
     * The base URL a custom resource's {@code ResponseURL} names: {@link #baseUrl()}, over https
     * where Floci serves TLS under a certificate that names the host.
     *
     * <p>AWS hands a custom resource a presigned Amazon S3 URL to PUT its response to
     * (CloudFormation User Guide, CloudFormation custom resource request and response reference,
     * ResponseURL), so a handler that PUTs with Node's {@code https} module, as AWS's own
     * {@code cfn-response} does, refuses an http URL ({@code Protocol "http:" not supported}). With
     * TLS enabled, {@code TlsProxyServer} serves https beside http on {@link EmulatorConfig#port()},
     * and every container Floci launches trusts Floci's CA through {@code NODE_EXTRA_CA_CERTS} and
     * the other bundle variables, so the https URL is reachable with no shim in the handler. A host
     * the certificate does not name, an IP from {@code docker.host-override} or the container-IP
     * fallback when the embedded DNS server cannot start, would fail the handler's certificate
     * check where http works, so that URL stays http.
     */
    public String customResourceResponseBaseUrl() {
        return httpsBaseUrl(true).orElseGet(this::baseUrl);
    }

    /**
     * {@link #baseUrl(boolean)} over https, when Floci serves TLS under a certificate that names its host, so
     * a client that verifies the name accepts it. Empty otherwise: with TLS off, or for a host the certificate
     * does not name, such as an IP from {@code docker.host-override}, the container-IP fallback, or a
     * name a user-provided certificate was not issued for.
     */
    public Optional<String> httpsBaseUrl(boolean useEmbeddedDns) {
        if (!config.tls().enabled()) {
            return Optional.empty();
        }
        String host = host(useEmbeddedDns);
        return tlsCertificates.serves(host) ? Optional.of("https://" + host + ":" + port()) : Optional.empty();
    }
}

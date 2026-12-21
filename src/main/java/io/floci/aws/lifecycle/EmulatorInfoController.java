package io.floci.aws.lifecycle;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.config.FlociVersion;
import io.floci.aws.core.common.ContainerTeardowns;
import io.floci.aws.core.common.MediaTypes;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.pricing.PricingService;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.InitLifecycleState;
import io.floci.core.lifecycle.InitializationHook;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.POST;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.Produces;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

@Path("{prefix:(_floci|_localstack)}")
@Produces(MediaTypes.APPLICATION_JSON_UTF8)
public class EmulatorInfoController {

    private static final Logger LOG = Logger.getLogger(EmulatorInfoController.class);
    static final int MANIFEST_VERSION = 1;
    static final int CONSOLE_CONTRACT = 2;
    private static final String PEM_FILE = "application/x-pem-file";

    private final ServiceRegistry serviceRegistry;
    private final InitLifecycleState initLifecycleState;
    private final String version;

    private final StorageFactory storageFactory;
    private final Instance<Resettable> resettables;
    private final Instance<ContainerTeardown> containerTeardowns;
    private final FlociCertificateAuthority certificateAuthority;
    private final EmulatorConfig config;
    private final Instance<InfoContributor> infoContributors;

    @Inject
    public EmulatorInfoController(ServiceRegistry serviceRegistry,
                                  InitLifecycleState initLifecycleState,
                                  StorageFactory storageFactory,
                                  Instance<Resettable> resettables,
                                  Instance<ContainerTeardown> containerTeardowns,
                                  FlociCertificateAuthority certificateAuthority,
                                  EmulatorConfig config,
                                  Instance<InfoContributor> infoContributors) {
        this.serviceRegistry = serviceRegistry;
        this.initLifecycleState = initLifecycleState;
        this.storageFactory = storageFactory;
        this.resettables = resettables;
        this.containerTeardowns = containerTeardowns;
        this.certificateAuthority = certificateAuthority;
        this.config = config;
        this.infoContributors = infoContributors;
        this.version = FlociVersion.current();
    }

    @GET
    @Path("/health")
    public Response health() {
        return Response.ok(HealthController.body(serviceRegistry.getServices(), version)).build();
    }

    @GET
    @Path("/init")
    public Response init() {
        Map<String, Object> completed = new LinkedHashMap<>();
        completed.put("boot", initLifecycleState.isBootCompleted());
        completed.put("start", initLifecycleState.isStartCompleted());
        completed.put("ready", initLifecycleState.isReadyCompleted());
        completed.put("shutdown", initLifecycleState.isShutdownStarted());

        Map<String, Object> scripts = new LinkedHashMap<>();
        for (InitializationHook hook : InitializationHook.values()) {
            scripts.put(hook.getResponseKey(), initLifecycleState.getScripts(hook).stream()
                    .map(r -> Map.of("script", r.script(), "state", r.state(), "return_code", r.returnCode()))
                    .toList());
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("completed", completed);
        body.put("scripts", scripts);
        return Response.ok(body).build();
    }

    /**
     * The emulator manifest of the Floci Console Contract v2: what a web console, or a script, needs to
     * know about this emulator. Additive over the original {@code version}, {@code edition},
     * {@code original_edition} and {@code dynamodb_backend} keys, which stay as they were. Services add
     * their own fields through {@link InfoContributor}s, each at its section's place in the object.
     */
    @GET
    @Path("/info")
    public Response info() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("manifest_version", MANIFEST_VERSION);
        body.put("console_contract", CONSOLE_CONTRACT);
        body.put("cloud", HealthController.CLOUD);
        body.put("emulator", "floci");
        body.put("version", version);
        body.put("edition", "community");
        body.put("original_edition", "floci-always-free");
        contribute(InfoContributor.Section.IDENTITY, body);
        body.put("endpoint", config.effectiveBaseUrl());
        body.put("health_url", "/_floci/health");
        body.put("tls", Map.of("enabled", config.tls().enabled()));
        body.put("services", manifestServices(serviceRegistry.getServices()));

        Map<String, Object> defaults = new LinkedHashMap<>();
        defaults.put("region", config.defaultRegion());
        defaults.put("account_id", config.defaultAccountId());
        body.put("defaults", defaults);

        contribute(InfoContributor.Section.TRAILING, body);
        return Response.ok(body).build();
    }

    /**
     * Calls the contributors of one section, sorted by class name: CDI hands them over in no fixed order,
     * and the manifest's field order must not change from one start to the next.
     */
    private void contribute(InfoContributor.Section section, Map<String, Object> body) {
        List<InfoContributor> contributors = new ArrayList<>();
        for (InfoContributor contributor : infoContributors) {
            if (contributor.section() == section) {
                contributors.add(contributor);
            }
        }
        contributors.sort(Comparator.comparing(contributor -> contributor.getClass().getName()));
        contributors.forEach(contributor -> contributor.contribute(body));
    }

    /**
     * The health map's {@code running} and {@code available}, as the manifest's {@code enabled} and
     * {@code disabled}.
     */
    static Map<String, String> manifestServices(Map<String, String> healthServices) {
        Map<String, String> services = new TreeMap<>();
        healthServices.forEach((name, status) -> services.put(name, "running".equals(status) ? "enabled" : "disabled"));
        return services;
    }

    @GET
    @Path("/diagnose")
    public Response diagnose() {
        return Response.ok(Map.of()).build();
    }

    @GET
    @Path("/config")
    public Response config() {
        return Response.ok(Map.of()).build();
    }

    /**
     * The PEM a client needs to trust Floci. With the default configuration that is the local root
     * CA alone: it signs the HTTPS certificate and every certificate Floci issues. With a
     * user-provided certificate ({@code floci.tls.cert-path}) the HTTPS endpoint is signed by that
     * certificate's issuer instead, so the response is a bundle: the certificates in the user
     * certificate file first (never a private key that file may also hold), then the local CA,
     * which still signs what Floci itself issues. Trust the file once ({@code AWS_CA_BUNDLE},
     * {@code NODE_EXTRA_CA_CERTS}, a keychain) and both validate.
     */
    @GET
    @Path("/ca.pem")
    @Produces(MediaType.TEXT_PLAIN)
    public String caPem() throws IOException, GeneralSecurityException {
        return trustBundle();
    }

    /**
     * The certificate a client must trust for this emulator's HTTPS endpoint, at the path every Floci
     * emulator serves it under: the same PEM as {@code ca.pem}, as {@code application/x-pem-file}. With
     * TLS off there is no HTTPS endpoint to trust, so it answers the 404 the other emulators answer;
     * {@code ca.pem} keeps serving the local CA, which still signs the certificates Floci issues.
     */
    @GET
    @Path("/tls-cert")
    @Produces({PEM_FILE, MediaTypes.APPLICATION_JSON_UTF8})
    public Response tlsCert() {
        if (!config.tls().enabled()) {
            return tlsCertUnavailable(false, "TLS is not enabled",
                    "Floci is serving plain HTTP only. Set FLOCI_TLS_ENABLED=true and restart to serve HTTPS "
                            + "on the same port. GET /_floci/ca.pem serves the local CA either way.");
        }
        try {
            return Response.ok(trustBundle()).type(PEM_FILE).build();
        } catch (IOException | GeneralSecurityException e) {
            LOG.warnv(e, "Cannot read the TLS certificate served at /_floci/tls-cert");
            return tlsCertUnavailable(true, "TLS certificate not available",
                    "TLS is enabled but the certificate cannot be read. Check floci.tls.cert-path and the "
                            + "startup logs.");
        }
    }

    private static Response tlsCertUnavailable(boolean tlsEnabled, String error, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tlsEnabled", tlsEnabled);
        body.put("error", error);
        body.put("message", message);
        return Response.status(Response.Status.NOT_FOUND).type(MediaType.APPLICATION_JSON).entity(body).build();
    }

    private String trustBundle() throws IOException, GeneralSecurityException {
        return ContainerCaBundle.endpointTrustPem(config, certificateAuthority.caPem());
    }

    @POST
    @Path("/state/reset")
    public Response reset() {
        performReset();
        return Response.ok(Map.of("status", "OK")).build();
    }

    private static void checkReset(List<Resettable> services) {
        List<Resettable> checked = new ArrayList<>();
        try {
            for (Resettable service : services) {
                checked.add(service);
                service.checkReset();
            }
        } catch (RuntimeException refusal) {
            for (Resettable service : checked.reversed()) {
                try {
                    service.cancelResetCheck();
                } catch (RuntimeException cleanupFailure) {
                    refusal.addSuppressed(cleanupFailure);
                }
            }
            throw refusal;
        }
    }

    private synchronized void performReset() {
        // Resolve live instances before taking any storage locks. Serialize resets so one reset
        // cannot resume a publisher while another is still wiping its storage.
        List<Resettable> services = new ArrayList<>();
        for (Resettable service : resettables) {
            services.add(service);
        }
        checkReset(services);
        // Containers next: they are tracked independently of StorageBackend, so this can run
        // in any order relative to the storage wipe below, but stopping them here means a
        // client's reset actually reflects a clean slate instead of leaving Batch, CodeBuild,
        // or SageMaker containers running with no record of them left in the store.
        ContainerTeardowns.stopAll(containerTeardowns, LOG);
        RuntimeException failure = null;
        try {
            for (Resettable service : services) {
                service.beforeReset();
            }
            // Storage still precedes clear(): services recreate their bootstrap state there.
            storageFactory.clearAll(keptPaths());
            for (Resettable service : services) {
                service.clear();
            }
        } catch (RuntimeException e) {
            failure = e;
        } finally {
            // Every service, not only those whose beforeReset() ran: the teardowns above already
            // shut down the pools that afterReset() restores, and a beforeReset() that throws
            // would otherwise leave every later service with its pool terminated for good.
            for (Resettable service : services.reversed()) {
                try {
                    service.afterReset();
                } catch (RuntimeException e) {
                    if (failure == null) {
                        failure = e;
                    } else {
                        failure.addSuppressed(e);
                    }
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * Paths in the data directory that reset keeps. Core deletes every unopened JSON file there, and these are
     * downloaded AWS price lists, which take long to fetch again, or fixtures the user configured.
     */
    // Qualify the filesystem Path because jakarta.ws.rs.Path names the endpoint annotation.
    private Set<java.nio.file.Path> keptPaths() {
        Set<java.nio.file.Path> kept = new HashSet<>();
        kept.add(java.nio.file.Path.of(config.storage().persistentPath(), PricingService.AWS_PRICE_LIST_DIRECTORY));
        Stream.of(config.aiMockConfigFile(), config.services().stepfunctions().mockConfigFile(),
                        config.services().pricing().snapshotPath())
                .flatMap(Optional::stream)
                .map(java.nio.file.Path::of)
                .forEach(kept::add);
        return kept;
    }
}

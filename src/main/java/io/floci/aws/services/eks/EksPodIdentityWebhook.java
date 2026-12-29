package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Admission logic behind the EKS Pod Identity mutating webhook, which, as the Amazon EKS pod identity webhook does,
 * makes both mutations: EKS Pod Identity's and IAM roles for service accounts'.
 *
 * <p>Real EKS mutates a pod at admission when its service account has a pod identity association
 * and the {@code eks-pod-identity-agent} addon is installed. The mutation projects a service
 * account token with the pod identity audience and sets the two container credentials environment
 * variables the AWS SDKs read, so the SDK credential chain reaches the container credentials
 * provider instead of falling through. Floci reproduces exactly that mutation, and also points the
 * SDK at Floci with {@code AWS_ENDPOINT_URL} and {@code AWS_ENDPOINT_URL_STS}, as it does for every
 * container it launches itself: otherwise the pod's calls, signed with Floci credentials, go to AWS.
 *
 * <p>A pod that does not get that mutation gets the IAM roles for service accounts one when its service account
 * carries {@value #ANNOTATION_ROLE_ARN}: a projected token for STS and the web identity environment variables, read
 * from the service account's annotations and the pod's, as the upstream webhook reads them. The webhook is handed
 * only the pod, so it answers from the cluster's service accounts as Floci last read them, which it reads again in
 * the background, as the upstream webhook answers from the cache its informer keeps.
 * Pod Identity takes precedence, as the upstream webhook's container credentials do, and the two are never injected
 * together.
 *
 * <p>This class injects the plumbing only. {@link #CREDENTIALS_FULL_URI} answers while the addon is
 * installed: {@link EksClusterManager} forwards its address in the node to
 * {@link EksPodIdentityCredentialsController}, which hands the pod its association's credentials.
 *
 * <p>Every path here admits the pod. A cluster that is gone, an addon that is not installed, a
 * malformed review and an internal error all return {@code allowed: true} with no patch, which is
 * what {@code failurePolicy: Ignore} promises on the k3s side.
 */
@ApplicationScoped
public class EksPodIdentityWebhook {

    private static final Logger LOG = Logger.getLogger(EksPodIdentityWebhook.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> MAP_TYPE = new TypeReference<>() {};

    /** Real EKS only injects when the pod identity agent is installed on the cluster. */
    static final String POD_IDENTITY_ADDON = "eks-pod-identity-agent";

    static final String TOKEN_VOLUME_NAME = "eks-pod-identity-token";
    static final String TOKEN_AUDIENCE = "pods.eks.amazonaws.com"; // partition-literal: pod-identity token audience; no source outside the commercial partition (P9)
    static final String TOKEN_MOUNT_PATH = "/var/run/secrets/pods.eks.amazonaws.com/serviceaccount"; // partition-literal: the projected-token mount path the EKS agent hardcodes
    static final String TOKEN_FILE_NAME = "eks-pod-identity-token";
    static final String TOKEN_FILE_PATH = TOKEN_MOUNT_PATH + "/" + TOKEN_FILE_NAME;
    static final int TOKEN_EXPIRATION_SECONDS = 86400;
    static final int TOKEN_DEFAULT_MODE = 420;

    static final String ENV_CREDENTIALS_FULL_URI = "AWS_CONTAINER_CREDENTIALS_FULL_URI";
    static final String ENV_AUTHORIZATION_TOKEN_FILE = "AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE";
    static final String CREDENTIALS_FULL_URI = "http://169.254.170.23/v1/credentials";
    static final String ENV_ENDPOINT_URL = "AWS_ENDPOINT_URL";
    /**
     * Set beside the global variable because the AWS SDK for Go v2 builds the STS client of its web
     * identity provider before it reads {@code AWS_ENDPOINT_URL}.
     */
    static final String ENV_ENDPOINT_URL_STS = "AWS_ENDPOINT_URL_STS";

    /** The service account annotations and pod annotations of IAM roles for service accounts. */
    static final String ANNOTATION_PREFIX = "eks.amazonaws.com/"; // partition-literal: a Kubernetes annotation prefix, not a host; EKS uses it in every partition
    static final String ANNOTATION_ROLE_ARN = ANNOTATION_PREFIX + "role-arn";
    static final String ANNOTATION_AUDIENCE = ANNOTATION_PREFIX + "audience";
    static final String ANNOTATION_STS_REGIONAL_ENDPOINTS = ANNOTATION_PREFIX + "sts-regional-endpoints";
    static final String ANNOTATION_TOKEN_EXPIRATION = ANNOTATION_PREFIX + "token-expiration";
    static final String ANNOTATION_SKIP_CONTAINERS = ANNOTATION_PREFIX + "skip-containers";

    static final String IRSA_VOLUME_NAME = "aws-iam-token";
    static final String IRSA_MOUNT_PATH = "/var/run/secrets/" + ANNOTATION_PREFIX + "serviceaccount";
    static final String IRSA_TOKEN_FILE_NAME = "token";
    static final String IRSA_TOKEN_FILE = IRSA_MOUNT_PATH + "/" + IRSA_TOKEN_FILE_NAME;
    static final long IRSA_DEFAULT_TOKEN_EXPIRATION = 86400;
    /** The shortest service account token the API server issues, which the upstream webhook raises shorter ones to. */
    static final long IRSA_MIN_TOKEN_EXPIRATION = 600;

    static final String ENV_ROLE_ARN = "AWS_ROLE_ARN";
    static final String ENV_WEB_IDENTITY_TOKEN_FILE = "AWS_WEB_IDENTITY_TOKEN_FILE";
    static final String ENV_STS_REGIONAL_ENDPOINTS = "AWS_STS_REGIONAL_ENDPOINTS";
    static final String ENV_REGION = "AWS_REGION";
    static final String ENV_DEFAULT_REGION = "AWS_DEFAULT_REGION";

    /**
     * How long a pod waits for a service account Floci has not read yet, inside the webhook's own three-second
     * timeout.
     */
    static final int SERVICE_ACCOUNT_LOOKUP_SECONDS = 2;
    /** How long a read of a cluster's service accounts may take: it runs in the background, where no pod waits. */
    static final int SERVICE_ACCOUNTS_READ_SECONDS = 30;
    /**
     * How often a cluster's service accounts are read again, so a change to one reaches the pods created after the
     * next read: the upstream webhook's informer cache is current within moments instead.
     */
    static final Duration SERVICE_ACCOUNT_REFRESH = Duration.ofSeconds(10);

    private static final String DEFAULT_API_VERSION = "admission.k8s.io/v1";
    private static final String DEFAULT_SERVICE_ACCOUNT = "default";

    /** Reads every service account of a cluster, as {@code kubectl get serviceaccounts --output json} lists them. */
    @FunctionalInterface
    interface ServiceAccountReader {
        EksClusterManager.ServiceAccountRead read(Cluster cluster);
    }

    /**
     * A cluster's service accounts as last read: their annotations by {@code namespace/name}, null until a read
     * succeeds. {@code running} is the read in flight and {@code queued} the one that follows it, which is the first
     * to start after a pod asked for a service account the last read did not hold.
     */
    private static final class KnownAccounts {
        private final Supplier<Optional<Cluster>> cluster;
        private volatile Map<String, Map<String, String>> annotations;
        private CompletableFuture<Void> running;
        private CompletableFuture<Void> queued;

        private KnownAccounts(Supplier<Optional<Cluster>> cluster) {
            this.cluster = cluster;
        }
    }

    /** What the service account's and the pod's annotations ask of the IAM roles for service accounts mutation. */
    record WebIdentity(String roleArn, String audience, long tokenExpiration, boolean regionalSts) {}

    private final EksService eks;
    private final EksAddonService addons;
    private final EksPodIdentityAssociationService associations;
    private final Function<Cluster, String> flociEndpoint;
    private final ServiceAccountReader serviceAccounts;
    private final Function<Cluster, String> regionOf;
    private final Duration lookupTimeout;
    /**
     * How long a pod waits for the endpoint, which may read the cluster's container: past it the pod gets its
     * credentials without one, inside the API server's three seconds beside a service account read.
     */
    static final Duration ENDPOINT_LOOKUP = Duration.ofMillis(800);
    private final Map<String, KnownAccounts> knownAccounts = new ConcurrentHashMap<>();
    // A read runs apart from the admission request, so a Docker call that hangs before kubectl even starts still
    // leaves the webhook answering within lookupTimeout.
    private final ExecutorService lookups = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService refresher = Executors.newSingleThreadScheduledExecutor(
            r -> new Thread(r, "eks-pod-identity-service-accounts"));

    /**
     * The endpoint is the Docker host address a launched container gets when it is an IP address, else Floci's
     * hostname where the cluster's pods resolve it through Floci's embedded DNS.
     */
    @Inject
    public EksPodIdentityWebhook(EksService eks, EksAddonService addons,
                                 EksPodIdentityAssociationService associations,
                                 ContainerReachableEndpoint endpoint, EksClusterManager clusterManager) {
        this(eks, addons, associations, cluster -> podReachableEndpoint(endpoint.baseUrl(false),
                        () -> clusterManager.podsResolveThroughFloci(cluster) ? endpoint.baseUrl(true) : null),
                cluster -> clusterManager.serviceAccounts(cluster, SERVICE_ACCOUNTS_READ_SECONDS),
                clusterManager::clusterRegion, Duration.ofSeconds(SERVICE_ACCOUNT_LOOKUP_SECONDS));
    }

    EksPodIdentityWebhook(EksService eks, EksAddonService addons,
                          EksPodIdentityAssociationService associations, Function<Cluster, String> flociEndpoint,
                          ServiceAccountReader serviceAccounts, Function<Cluster, String> regionOf,
                          Duration lookupTimeout) {
        this.eks = eks;
        this.addons = addons;
        this.associations = associations;
        this.flociEndpoint = flociEndpoint;
        this.serviceAccounts = serviceAccounts;
        this.regionOf = regionOf;
        this.lookupTimeout = lookupTimeout;
    }

    /**
     * Reviews one pod CREATE and returns the {@code AdmissionReview} to hand back to the API server.
     * The account comes from the URL because the k3s API server calls this anonymously: without it
     * the cluster would only ever be looked up in the default account.
     */
    public Map<String, Object> review(String clusterName, String accountId, Map<String, Object> admissionReview) {
        return review(clusterName, accountId, null, admissionReview);
    }

    /**
     * As {@link #review(String, String, Map)}, for the cluster in {@code region}: cluster names are
     * unique only within a Region. A null Region, from a route registered before the Region was
     * part of it, resolves the cluster created before Regional names that registered it.
     */
    public Map<String, Object> review(String clusterName, String accountId, String region,
                                      Map<String, Object> admissionReview) {
        String apiVersion = admissionReview != null && admissionReview.get("apiVersion") instanceof String version
                ? version : DEFAULT_API_VERSION;
        Map<String, Object> request = admissionReview == null ? null : asMap(admissionReview.get("request"));
        String uid = request != null && request.get("uid") instanceof String value ? value : "";
        try {
            return admissionReview(apiVersion, uid, decide(clusterName, accountId, region, request));
        } catch (RuntimeException e) {
            LOG.warnv("EKS pod-identity-webhook: admitting pod unchanged for cluster {0} after an "
                    + "internal error: {1}", clusterName, e.toString());
            return admissionReview(apiVersion, uid, List.of());
        }
    }

    private List<Map<String, Object>> decide(String clusterName, String accountId, String region,
                                             Map<String, Object> request) {
        if (request == null) {
            return List.of();
        }
        Map<String, Object> pod = asMap(request.get("object"));
        if (pod == null) {
            return List.of();
        }
        String namespace = namespaceOf(request, pod);
        if (namespace == null) {
            return List.of();
        }
        // A route without a Region was registered by a cluster created before cluster names became
        // Regional, so that cluster answers it, not a same-named one created since.
        Supplier<Optional<Cluster>> lookup = () -> region == null
                ? eks.findPreRegionalCluster(accountId, clusterName)
                : eks.findAuthenticationCluster(accountId, region, clusterName);
        Optional<Cluster> cluster = lookup.get();
        if (cluster.isEmpty()) {
            return List.of();
        }
        String serviceAccount = serviceAccountOf(pod);
        return RequestScopes.callAs(accountId, () -> {
            boolean addon = addons.isInstalled(cluster.get(), POD_IDENTITY_ADDON);
            boolean podIdentity = (addon || builtInAgent(cluster.get()))
                    && hasAssociation(cluster.get(), namespace, serviceAccount);
            if (podIdentity && (addon || EksClusterManager.nodeIsAutoMode(cluster.get()))) {
                return buildPatch(pod, endpointFor(cluster.get(), pod));
            }
            // With only Auto Mode's built-in agent, a cluster node kept from before compute was turned on doesn't
            // answer the Pod Identity address, while IAM roles for service accounts answer on every node: those keep
            // working there. Everywhere else Pod Identity takes precedence, as on AWS.
            Optional<WebIdentity> webIdentity = webIdentity(cluster.get(), lookup, namespace, serviceAccount, pod);
            if (webIdentity.isPresent()) {
                return buildWebIdentityPatch(pod, webIdentity.get(), regionOf.apply(cluster.get()),
                        endpointFor(cluster.get(), pod));
            }
            return podIdentity ? buildPatch(pod, endpointFor(cluster.get(), pod)) : List.<Map<String, Object>>of();
        });
    }

    /**
     * The IAM roles for service accounts mutation the pod asks for, from its service account's annotations and its
     * own; empty when the service account carries no role ARN or cannot be read. A token for an audience other than
     * {@code sts.amazonaws.com}, which Floci's STS takes no other audience for a cluster's tokens in place of, could
     * never be exchanged, so its pod is left as it is, with a warning.
     */
    private Optional<WebIdentity> webIdentity(Cluster cluster, Supplier<Optional<Cluster>> lookup, String namespace,
                                              String serviceAccount, Map<String, Object> pod) {
        Optional<WebIdentity> identity = webIdentity(
                serviceAccountAnnotations(cluster, lookup, namespace, serviceAccount), annotationsOf(pod));
        if (identity.isPresent() && !EksOidcService.STS_AUDIENCE.equals(identity.get().audience())) {
            LOG.warnv("EKS pod-identity-webhook: service account {0}/{1} of cluster {2} asks for audience {3}, which "
                    + "Floci''s STS does not exchange a cluster''s tokens for, so its pods get no IAM role injected",
                    namespace, serviceAccount, cluster.getName(), identity.get().audience());
            return Optional.empty();
        }
        return identity;
    }

    /**
     * The annotations of the service account as Floci last read the cluster's, without asking the cluster: reading
     * them is what a busy node is slow at, and the pod is created unchanged when its admission takes too long. Only
     * a service account that read did not hold, created since or asked for before the first read ended, waits, up
     * to {@code lookupTimeout}, for a read that starts now; one that still holds none leaves the pod unchanged.
     */
    private Map<String, String> serviceAccountAnnotations(Cluster cluster, Supplier<Optional<Cluster>> lookup,
                                                          String namespace, String name) {
        KnownAccounts known = knownAccounts.computeIfAbsent(
                cluster.getArn() != null ? cluster.getArn() : cluster.getName(), ignored -> new KnownAccounts(lookup));
        String account = namespace + "/" + name;
        Map<String, Map<String, String>> read = known.annotations;
        if (read != null && read.containsKey(account)) {
            return read.get(account);
        }
        try {
            readAgain(known).get(lookupTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            LOG.warnv("EKS pod-identity-webhook: reading the service accounts of cluster {0} took over {1} ms, so "
                    + "this pod of {2} gets no IAM role injected", cluster.getName(), lookupTimeout.toMillis(),
                    account);
            return Map.of();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Map.of();
        } catch (ExecutionException e) {
            LOG.warnv(e.getCause(), "EKS pod-identity-webhook: could not read the service accounts of cluster {0}",
                    cluster.getName());
            return Map.of();
        }
        read = known.annotations;
        return read == null ? Map.of() : read.getOrDefault(account, Map.of());
    }

    /**
     * A read of the cluster's service accounts that starts from now on: the one this call starts, or, with one in
     * flight, the single read that follows it, which every caller arriving meanwhile shares. So a cluster is never
     * asked twice at once, however many pods are waiting.
     */
    private CompletableFuture<Void> readAgain(KnownAccounts known) {
        synchronized (known) {
            if (known.running != null && known.running.isDone() && known.queued != null) {
                known.running = known.queued;
                known.queued = null;
            }
            if (known.running == null || known.running.isDone()) {
                known.running = CompletableFuture.runAsync(() -> read(known), lookups);
                return known.running;
            }
            if (known.queued == null) {
                known.queued = known.running.handle((done, failure) -> null)
                        .thenRunAsync(() -> read(known), lookups);
            }
            return known.queued;
        }
    }

    /** A read that fails keeps what the last one held; a cluster that is gone is no longer read. */
    private void read(KnownAccounts known) {
        Optional<Cluster> cluster = known.cluster.get();
        if (cluster.isEmpty()) {
            knownAccounts.values().remove(known);
            return;
        }
        EksClusterManager.ServiceAccountRead read = serviceAccounts.read(cluster.get());
        if (!read.succeeded()) {
            return;
        }
        if (read.json() == null) {
            known.annotations = Map.of();
            return;
        }
        try {
            known.annotations = annotationsByAccount(MAPPER.readValue(read.json(), MAP_TYPE));
        } catch (JacksonException e) {
            LOG.warnv(e, "EKS pod-identity-webhook: could not parse the service accounts of cluster {0}",
                    cluster.get().getName());
        }
    }

    private static Map<String, Map<String, String>> annotationsByAccount(Map<String, Object> serviceAccounts) {
        Map<String, Map<String, String>> byAccount = new LinkedHashMap<>();
        if (serviceAccounts.get("items") instanceof List<?> items) {
            for (Object item : items) {
                Map<String, Object> account = asMap(item);
                Map<String, Object> metadata = account == null ? null : asMap(account.get("metadata"));
                if (metadata != null && metadata.get("namespace") instanceof String namespace
                        && metadata.get("name") instanceof String name) {
                    byAccount.put(namespace + "/" + name, annotationsOf(account));
                }
            }
        }
        return byAccount;
    }

    /**
     * Reads again the service accounts of every cluster a pod was reviewed for. The returned future ends with the
     * reads.
     */
    CompletableFuture<Void> readKnownAccounts() {
        List<CompletableFuture<Void>> reads = new ArrayList<>();
        for (KnownAccounts known : knownAccounts.values()) {
            reads.add(readAgain(known));
        }
        return CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new));
    }

    @PostConstruct
    void start() {
        refresher.scheduleWithFixedDelay(() -> {
            try {
                readKnownAccounts();
            } catch (RuntimeException e) {
                LOG.warnv(e, "EKS pod-identity-webhook: could not read the clusters'' service accounts again");
            }
        }, SERVICE_ACCOUNT_REFRESH.toSeconds(), SERVICE_ACCOUNT_REFRESH.toSeconds(), TimeUnit.SECONDS);
    }

    @PreDestroy
    void stop() {
        refresher.shutdownNow();
        lookups.shutdownNow();
    }

    /**
     * Reads the annotations as the upstream webhook does. The audience defaults to {@code sts.amazonaws.com}. The
     * token lifetime is the service account's, then the pod's, in seconds, 86400 by default, a value that is not a
     * whole number leaving the one before, and a shorter one than 600 raised to 600. Regional STS endpoints are on
     * unless the service account turns them off, as EKS clusters default to them, and a value that is not a boolean
     * leaves the default.
     */
    static Optional<WebIdentity> webIdentity(Map<String, String> serviceAccount, Map<String, String> pod) {
        String roleArn = serviceAccount.get(ANNOTATION_ROLE_ARN);
        if (roleArn == null || roleArn.isBlank()) {
            return Optional.empty();
        }
        String audience = serviceAccount.get(ANNOTATION_AUDIENCE);
        long expiration = tokenExpiration(pod.get(ANNOTATION_TOKEN_EXPIRATION),
                tokenExpiration(serviceAccount.get(ANNOTATION_TOKEN_EXPIRATION), IRSA_DEFAULT_TOKEN_EXPIRATION));
        Boolean regional = parseBoolean(serviceAccount.get(ANNOTATION_STS_REGIONAL_ENDPOINTS));
        return Optional.of(new WebIdentity(roleArn, audience == null || audience.isBlank()
                ? EksOidcService.STS_AUDIENCE : audience, expiration, regional == null || regional));
    }

    private static long tokenExpiration(String value, long otherwise) {
        if (value == null) {
            return otherwise;
        }
        try {
            return Math.max(Long.parseLong(value), IRSA_MIN_TOKEN_EXPIRATION);
        } catch (NumberFormatException e) {
            return otherwise;
        }
    }

    /** The values Go's {@code strconv.ParseBool} takes, which the upstream webhook reads booleans with. */
    private static Boolean parseBoolean(String value) {
        if (value == null) {
            return null;
        }
        return switch (value) {
            case "1", "t", "T", "TRUE", "true", "True" -> Boolean.TRUE;
            case "0", "f", "F", "FALSE", "false", "False" -> Boolean.FALSE;
            default -> null;
        };
    }

    private static Map<String, String> annotationsOf(Map<String, Object> object) {
        Map<String, Object> metadata = asMap(object.get("metadata"));
        Map<String, Object> annotations = metadata == null ? null : asMap(metadata.get("annotations"));
        Map<String, String> values = new LinkedHashMap<>();
        if (annotations != null) {
            annotations.forEach((key, value) -> {
                if (value instanceof String text) {
                    values.put(key, text);
                }
            });
        }
        return values;
    }

    /**
     * The endpoint for this pod: the cluster's, unless that is a name and the pod names its own nameservers
     * ({@link #usesClusterResolvers}), which needn't answer Floci's names.
     */
    private String endpointFor(Cluster cluster, Map<String, Object> pod) {
        String endpoint = boundedEndpoint(cluster);
        if (endpoint == null || isIpEndpoint(endpoint) || usesClusterResolvers(pod)) {
            return endpoint;
        }
        return null;
    }

    /** The cluster's endpoint, read apart from the admission request and given up after {@link #ENDPOINT_LOOKUP}. */
    private String boundedEndpoint(Cluster cluster) {
        Future<String> endpoint = lookups.submit(() -> flociEndpoint.apply(cluster));
        try {
            return endpoint.get(ENDPOINT_LOOKUP.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            endpoint.cancel(true);
            LOG.warnv("EKS pod-identity-webhook: Floci's endpoint for cluster {0} took over {1} ms; this pod gets "
                    + "no endpoint", cluster.getName(), ENDPOINT_LOOKUP.toMillis());
        } catch (ExecutionException e) {
            LOG.warnv("EKS pod-identity-webhook: Floci's endpoint for cluster {0} failed: {1}; this pod gets no "
                    + "endpoint", cluster.getName(), String.valueOf(e.getCause()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return null;
    }

    /** Whether {@code url}'s host is an IPv4 address; a host {@link URI} can't parse is a name. */
    private static boolean isIpEndpoint(String url) {
        String host = URI.create(url).getHost();
        return host != null && EksClusterManager.isIpv4Literal(host);
    }

    /**
     * Whether the pod resolves through the cluster's resolvers: cluster DNS, which forwards to the kubelet's resolver
     * file, or that file itself, which kubelet hands a {@code Default} pod and a host network one under
     * {@code ClusterFirst}. Only a {@code None} pod names its own nameservers.
     */
    static boolean usesClusterResolvers(Map<String, Object> pod) {
        Map<String, Object> spec = asMap(pod.get("spec"));
        return spec == null || !"None".equals(spec.get("dnsPolicy"));
    }

    /**
     * A pod resolves names through CoreDNS, which never sees the cluster container's
     * {@code /etc/hosts}, where {@code host.docker.internal} lives on Linux. Floci's hostname resolves
     * in a pod only when the cluster hands its pods Floci's embedded DNS server: without it, a custom
     * Docker network's resolver is {@code 127.0.0.11}, which k3s rejects as loopback and replaces with
     * a public resolver, so the name resolves to {@code 127.0.0.1}. An IP address is reachable either
     * way, and that is what {@code baseUrl(false)} returns whenever Floci runs in a container, unless the Docker
     * host is configured as a name. Only then is {@code embeddedDnsUrl} asked: where the pods resolve through
     * Floci's DNS it gives the base URL by the name that DNS answers ({@code baseUrl(true)}), else null. No
     * endpoint is injected otherwise, which leaves the SDK default.
     */
    static String podReachableEndpoint(String baseUrl, Supplier<String> embeddedDnsUrl) {
        if (isIpEndpoint(baseUrl)) {
            return baseUrl;
        }
        String byName = embeddedDnsUrl.get();
        if (byName != null) {
            return byName;
        }
        LOG.debugv("EKS pod-identity-webhook: pods cannot resolve {0}, injecting no endpoint", baseUrl);
        return null;
    }

    /** Whether a cluster without the add-on runs the agent built in: EKS Auto Mode compute is on, as on AWS. */
    private boolean builtInAgent(Cluster cluster) {
        if (EksClusterManager.computeOn(cluster)) {
            return true;
        }
        LOG.debugv("EKS pod-identity-webhook: cluster {0} has no {1} addon and no Auto Mode compute, admitting pods unchanged",
                cluster.getName(), POD_IDENTITY_ADDON);
        return false;
    }

    private boolean hasAssociation(Cluster cluster, String namespace, String serviceAccount) {
        try {
            return !associations.list(cluster, namespace, serviceAccount, 1, null).associations().isEmpty();
        } catch (AwsException e) {
            LOG.debugv("EKS pod-identity-webhook: could not list associations for {0}/{1} on cluster {2} ({3})",
                    namespace, serviceAccount, cluster.getName(), e.getMessage());
            return false;
        }
    }

    /**
     * The JSONPatch that turns a pod into an injected pod: one projected token volume, then a mount,
     * the two credentials environment variables and the two endpoint variables on every init
     * container and container. An entry the pod already carries under the same name is left alone,
     * matching the real webhook, which never overrides a value the workload set itself. A container
     * that sets {@code AWS_ENDPOINT_URL} gets no {@code AWS_ENDPOINT_URL_STS} either, since the
     * service-specific variable would take its STS calls away from the endpoint it chose.
     */
    static List<Map<String, Object>> buildPatch(Map<String, Object> pod, String endpointUrl) {
        return patch(pod, tokenVolume(), tokenMount(), Set.of(), container -> {
            List<Object> env = asList(container.get("env"));
            List<Map<String, Object>> missing = new ArrayList<>();
            for (Map<String, Object> variable : credentialsEnv()) {
                if (env == null || !containsNamed(env, String.valueOf(variable.get("name")))) {
                    missing.add(variable);
                }
            }
            missing.addAll(missingEndpointEnv(container, endpointUrl));
            return missing;
        });
    }

    /**
     * The JSONPatch of IAM roles for service accounts, as the upstream webhook makes it: a projected token for STS,
     * mounted read-only in every init container and container not named in {@value #ANNOTATION_SKIP_CONTAINERS},
     * with {@code AWS_ROLE_ARN} and {@code AWS_WEB_IDENTITY_TOKEN_FILE}, {@code AWS_STS_REGIONAL_ENDPOINTS} while
     * regional endpoints are on, and {@code AWS_REGION} and {@code AWS_DEFAULT_REGION} set to the cluster's Region,
     * which the SDK needs for its STS call. A container setting either variable of a pair gets neither, as upstream,
     * and Floci's endpoint variables follow {@link #buildPatch}'s rules.
     */
    static List<Map<String, Object>> buildWebIdentityPatch(Map<String, Object> pod, WebIdentity identity,
                                                           String region, String endpointUrl) {
        boolean tokenVolumeUsable = tokenVolumeUsable(pod);
        return patch(pod, webIdentityVolume(identity), webIdentityMount(), skippedContainers(pod), container -> {
            List<Object> env = asList(container.get("env"));
            List<Map<String, Object>> missing = new ArrayList<>();
            if (tokenVolumeUsable && tokenMountUsable(container)
                    && !sets(env, ENV_ROLE_ARN) && !sets(env, ENV_WEB_IDENTITY_TOKEN_FILE)) {
                missing.add(Map.of("name", ENV_ROLE_ARN, "value", identity.roleArn()));
                missing.add(Map.of("name", ENV_WEB_IDENTITY_TOKEN_FILE, "value", IRSA_TOKEN_FILE));
            }
            if (identity.regionalSts() && !sets(env, ENV_STS_REGIONAL_ENDPOINTS)) {
                missing.add(Map.of("name", ENV_STS_REGIONAL_ENDPOINTS, "value", "regional"));
            }
            if (region != null && !sets(env, ENV_REGION) && !sets(env, ENV_DEFAULT_REGION)) {
                missing.add(Map.of("name", ENV_DEFAULT_REGION, "value", region));
                missing.add(Map.of("name", ENV_REGION, "value", region));
            }
            missing.addAll(missingEndpointEnv(container, endpointUrl));
            return missing;
        });
    }

    /**
     * The pod volume unless the pod has one of its name, then for every init container and container not in
     * {@code skipped}, the mount unless it has one of its name and the environment variables {@code missingEnv}
     * finds it lacks.
     */
    private static List<Map<String, Object>> patch(Map<String, Object> pod, Map<String, Object> volume,
                                                   Map<String, Object> mount, Set<String> skipped,
                                                   Function<Map<String, Object>, List<Map<String, Object>>> missingEnv) {
        Map<String, Object> spec = asMap(pod.get("spec"));
        if (spec == null) {
            return List.of();
        }
        List<Map<String, Object>> patch = new ArrayList<>();
        List<Object> volumes = asList(spec.get("volumes"));
        String volumeName = String.valueOf(volume.get("name"));
        if (volumes == null) {
            patch.add(operation("/spec/volumes", List.of(volume)));
        } else if (!containsNamed(volumes, volumeName)) {
            patch.add(operation("/spec/volumes/-", volume));
        }
        for (String field : List.of("initContainers", "containers")) {
            List<Object> containers = asList(spec.get(field));
            if (containers == null) {
                continue;
            }
            for (int index = 0; index < containers.size(); index++) {
                Map<String, Object> container = asMap(containers.get(index));
                if (container == null || skipped.contains(String.valueOf(container.get("name")))) {
                    continue;
                }
                String path = "/spec/" + field + "/" + index;
                List<Object> mounts = asList(container.get("volumeMounts"));
                if (mounts == null) {
                    patch.add(operation(path + "/volumeMounts", List.of(mount)));
                } else if (!containsNamed(mounts, volumeName)) {
                    patch.add(operation(path + "/volumeMounts/-", mount));
                }
                List<Map<String, Object>> missing = missingEnv.apply(container);
                if (missing.isEmpty()) {
                    continue;
                }
                if (container.get("env") == null) {
                    patch.add(operation(path + "/env", missing));
                } else {
                    for (Map<String, Object> variable : missing) {
                        patch.add(operation(path + "/env/-", variable));
                    }
                }
            }
        }
        return patch;
    }

    /**
     * Whether the pod's {@value #IRSA_VOLUME_NAME} volume, which the patch keeps when the pod has one, projects a
     * service account token at {@value #IRSA_TOKEN_FILE_NAME}; true when it has none, as the patch adds it. A volume
     * of that name holding anything else would leave {@code AWS_WEB_IDENTITY_TOKEN_FILE} naming no token, so the
     * role pair is not injected then.
     */
    private static boolean tokenVolumeUsable(Map<String, Object> pod) {
        Map<String, Object> spec = asMap(pod.get("spec"));
        List<Object> volumes = spec == null ? null : asList(spec.get("volumes"));
        Map<String, Object> volume = volumes == null ? null : named(volumes, IRSA_VOLUME_NAME);
        if (volume == null) {
            return true;
        }
        Map<String, Object> projected = asMap(volume.get("projected"));
        List<Object> sources = projected == null ? null : asList(projected.get("sources"));
        if (sources == null) {
            return false;
        }
        for (Object source : sources) {
            Map<String, Object> entry = asMap(source);
            Map<String, Object> token = entry == null ? null : asMap(entry.get("serviceAccountToken"));
            if (token != null && IRSA_TOKEN_FILE_NAME.equals(token.get("path"))) {
                return true;
            }
        }
        return false;
    }

    /** Whether the container's {@value #IRSA_VOLUME_NAME} mount, kept when it has one, is at the token's path. */
    private static boolean tokenMountUsable(Map<String, Object> container) {
        List<Object> mounts = asList(container.get("volumeMounts"));
        Map<String, Object> mount = mounts == null ? null : named(mounts, IRSA_VOLUME_NAME);
        return mount == null || IRSA_MOUNT_PATH.equals(mount.get("mountPath"));
    }

    /** The endpoint variables the container lacks, under the rules {@link #buildPatch} describes. */
    private static List<Map<String, Object>> missingEndpointEnv(Map<String, Object> container, String endpointUrl) {
        if (endpointUrl == null || endpointUrl.isBlank()) {
            return List.of();
        }
        List<Object> env = asList(container.get("env"));
        List<Object> envFrom = asList(container.get("envFrom"));
        if (envFrom != null && !envFrom.isEmpty()) {
            return List.of();
        }
        if (sets(env, ENV_ENDPOINT_URL)) {
            return List.of();
        }
        List<Map<String, Object>> missing = new ArrayList<>();
        missing.add(Map.of("name", ENV_ENDPOINT_URL, "value", endpointUrl));
        if (!sets(env, ENV_ENDPOINT_URL_STS)) {
            missing.add(Map.of("name", ENV_ENDPOINT_URL_STS, "value", endpointUrl));
        }
        return missing;
    }

    private static boolean sets(List<Object> env, String name) {
        return env != null && containsNamed(env, name);
    }

    /** The names {@value #ANNOTATION_SKIP_CONTAINERS} lists, comma-separated, in the pod's annotations. */
    private static Set<String> skippedContainers(Map<String, Object> pod) {
        String names = annotationsOf(pod).get(ANNOTATION_SKIP_CONTAINERS);
        Set<String> skipped = new HashSet<>();
        if (names != null) {
            for (String name : names.split(",")) {
                if (!name.isBlank()) {
                    skipped.add(name.trim());
                }
            }
        }
        return skipped;
    }

    static Map<String, Object> webIdentityVolume(WebIdentity identity) {
        return Map.of(
                "name", IRSA_VOLUME_NAME,
                "projected", Map.of("sources", List.of(Map.of("serviceAccountToken", Map.of(
                        "audience", identity.audience(),
                        "expirationSeconds", identity.tokenExpiration(),
                        "path", IRSA_TOKEN_FILE_NAME)))));
    }

    static Map<String, Object> webIdentityMount() {
        return Map.of("name", IRSA_VOLUME_NAME, "mountPath", IRSA_MOUNT_PATH, "readOnly", true);
    }

    static Map<String, Object> tokenVolume() {
        return Map.of(
                "name", TOKEN_VOLUME_NAME,
                "projected", Map.of(
                        "defaultMode", TOKEN_DEFAULT_MODE,
                        "sources", List.of(Map.of("serviceAccountToken", Map.of(
                                "audience", TOKEN_AUDIENCE,
                                "expirationSeconds", TOKEN_EXPIRATION_SECONDS,
                                "path", TOKEN_FILE_NAME)))));
    }

    static Map<String, Object> tokenMount() {
        return Map.of("name", TOKEN_VOLUME_NAME, "mountPath", TOKEN_MOUNT_PATH, "readOnly", true);
    }

    static List<Map<String, Object>> credentialsEnv() {
        return List.of(
                Map.of("name", ENV_CREDENTIALS_FULL_URI, "value", CREDENTIALS_FULL_URI),
                Map.of("name", ENV_AUTHORIZATION_TOKEN_FILE, "value", TOKEN_FILE_PATH));
    }

    private static Map<String, Object> operation(String path, Object value) {
        return Map.of("op", "add", "path", path, "value", value);
    }

    private static Map<String, Object> admissionReview(String apiVersion, String uid,
                                                       List<Map<String, Object>> patch) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("uid", uid);
        response.put("allowed", true);
        if (!patch.isEmpty()) {
            response.put("patchType", "JSONPatch");
            response.put("patch", encodePatch(patch));
        }
        return Map.of("apiVersion", apiVersion, "kind", "AdmissionReview", "response", response);
    }

    private static String encodePatch(List<Map<String, Object>> patch) {
        try {
            return Base64.getEncoder().encodeToString(MAPPER.writeValueAsBytes(patch));
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not serialize the pod identity JSONPatch", e);
        }
    }

    /**
     * The namespace the admission decision is made against: the API server always sets it on the
     * request, and the pod's own metadata is the fallback for a hand-made review.
     */
    private static String namespaceOf(Map<String, Object> request, Map<String, Object> pod) {
        if (request.get("namespace") instanceof String namespace && !namespace.isBlank()) {
            return namespace;
        }
        Map<String, Object> metadata = asMap(pod.get("metadata"));
        if (metadata != null && metadata.get("namespace") instanceof String namespace && !namespace.isBlank()) {
            return namespace;
        }
        return null;
    }

    /** Kubernetes defaults an omitted service account to {@code default} before webhooks run. */
    private static String serviceAccountOf(Map<String, Object> pod) {
        Map<String, Object> spec = asMap(pod.get("spec"));
        if (spec != null && spec.get("serviceAccountName") instanceof String name && !name.isBlank()) {
            return name;
        }
        return DEFAULT_SERVICE_ACCOUNT;
    }

    private static boolean containsNamed(List<Object> entries, String name) {
        return named(entries, name) != null;
    }

    private static Map<String, Object> named(List<Object> entries, String name) {
        for (Object entry : entries) {
            Map<String, Object> map = asMap(entry);
            if (map != null && name.equals(map.get("name"))) {
                return map;
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asList(Object value) {
        return value instanceof List<?> list ? (List<Object>) list : null;
    }
}

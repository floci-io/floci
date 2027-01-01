package io.floci.aws.services.elbv2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.VpcAddressRelays;
import io.floci.aws.services.ec2.VpcDependencyProvider;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.DrainingTarget;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.services.elbv2.model.TargetHealth;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.net.InetAddress;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class ElbV2Service implements ResourceProvider, ServerCertificateReferenceProvider, VpcDependencyProvider {

    private static final Logger LOG = Logger.getLogger(ElbV2Service.class);
    private static final String ONE_CERTIFICATE_REQUIRED = "You must provide exactly one certificate.";
    private static final String DEFAULT_SSL_POLICY = "ELBSecurityPolicy-2016-08";
    private static final String DEFAULT_GRPC_MATCHER = "12";
    private static final String DEFAULT_GRPC_HEALTH_CHECK_PATH = "/AWS.ALB/healthcheck";
    private static final Pattern GRPC_MATCHER = Pattern.compile("[0-9]{1,2}(?:-[0-9]{1,2})?(?:,[0-9]{1,2}(?:-[0-9]{1,2})?)*");
    /** {@code targetgroup/<name>/<id>}. */
    private static final Pattern TARGET_GROUP_RESOURCE = Pattern.compile("targetgroup/[^/]+/[^/]+");
    /**
     * "Certificates per Application Load Balancer (excluding default certificates)", the one
     * certificate quota the reference publishes a number for, and the number
     * {@code DescribeAccountLimits} reports.
     */
    public static final int CERTIFICATES_PER_LOAD_BALANCER = 25;
    /** {@code LoadBalancerTypeEnum}, in the model's order. */
    private static final List<String> LOAD_BALANCER_TYPES = List.of("application", "network", "gateway");
    /** The longest {@code deregistration_delay.timeout_seconds} AWS takes. */
    private static final long MAX_DEREGISTRATION_DELAY_SECONDS = 3600;

    @Inject
    ElbV2DataPlane dataPlane;

    @Inject
    ElbV2HealthChecker healthChecker;

    @Inject
    RegionResolver regionResolver;

    @Inject
    Ec2Service ec2Service;

    @Inject
    StorageFactory storageFactory;

    @Inject
    EmulatorConfig config;

    /**
     * Left null by the unit tests, which wire this service without IAM or ACM. A referrer with no
     * resolver keeps the behaviour it had before the check existed, rather than refusing every
     * certificate because it cannot look one up.
     */
    @Inject
    CertificateReferenceResolver certificateResolver;

    @Inject
    ElbV2AccessLogs accessLogs;

    /**
     * Left null by the unit tests that wire this service without it: a deregistered target then leaves its group at
     * once, as it did before targets drained.
     */
    @Inject
    ElbV2TargetDrains drains;

    /** Null for the unit tests that wire this service without load balancer addresses in the VPC. */
    private final ElbV2LoadBalancerAddresses addresses;

    // region → ARN → resource
    private Map<String, Map<String, LoadBalancer>> loadBalancers = new ConcurrentHashMap<>();
    private Map<String, Map<String, TargetGroup>> targetGroups = new ConcurrentHashMap<>();
    private Map<String, Map<String, Listener>> listeners = new ConcurrentHashMap<>();
    private Map<String, Map<String, Rule>> rules = new ConcurrentHashMap<>();

    // The stores behind the maps above, which only see the current account; null without a StorageFactory
    private AccountAwareStorageBackend<Map<String, LoadBalancer>> loadBalancerStore;
    private AccountAwareStorageBackend<Map<String, TargetGroup>> targetGroupStore;
    private AccountAwareStorageBackend<Map<String, Listener>> listenerStore;
    private AccountAwareStorageBackend<Map<String, Rule>> ruleStore;
    private AccountAwareStorageBackend<Map<String, String>> tagStore;

    // indexes
    private final Map<String, List<String>> lbToListeners   = new ConcurrentHashMap<>(); // LB-ARN → listener ARNs
    private final Map<String, List<String>> listenerToRules  = new ConcurrentHashMap<>(); // Listener-ARN → rule ARNs
    private final Map<String, Set<String>>  tgToLbs          = new ConcurrentHashMap<>(); // TG-ARN → LB-ARNs

    // tags: resource-ARN → {key → value}
    private Map<String, Map<String, String>> tags = new ConcurrentHashMap<>();

    /** For the unit tests, which wire the other collaborators themselves. */
    public ElbV2Service() {
        this(null);
    }

    @Inject
    public ElbV2Service(ElbV2LoadBalancerAddresses addresses) {
        this.addresses = addresses;
    }

    /** DNS selects the resource owner independently of a management request's account. */
    List<LoadBalancer> findByDnsName(String name) {
        if (name == null || name.isBlank()) {
            return List.of();
        }
        String normalized = name.endsWith(".") ? name.substring(0, name.length() - 1) : name;
        if (normalized.regionMatches(true, 0, "dualstack.", 0, "dualstack.".length())) {
            normalized = normalized.substring("dualstack.".length());
        }
        String target = normalized;
        Collection<Map<String, LoadBalancer>> regions = allAccounts(loadBalancers, loadBalancerStore);
        return regions.stream().flatMap(region -> region.values().stream())
                .filter(lb -> target.equalsIgnoreCase(lb.getDnsName()))
                .toList();
    }

    @PostConstruct
    void initializeStorage()
    {
        if (storageFactory == null) {
            return;
        }
        this.loadBalancerStore = storageFactory.create("elbv2", "elbv2-load-balancers.json",
                new TypeReference<Map<String, Map<String, LoadBalancer>>>() {});
        this.targetGroupStore = storageFactory.create("elbv2", "elbv2-target-groups.json",
                new TypeReference<Map<String, Map<String, TargetGroup>>>() {});
        this.listenerStore = storageFactory.create("elbv2", "elbv2-listeners.json",
                new TypeReference<Map<String, Map<String, Listener>>>() {});
        this.ruleStore = storageFactory.create("elbv2", "elbv2-rules.json",
                new TypeReference<Map<String, Map<String, Rule>>>() {});
        this.loadBalancers = new StorageBackedMap<>(loadBalancerStore);
        this.targetGroups = new StorageBackedMap<>(targetGroupStore);
        this.listeners = new StorageBackedMap<>(listenerStore);
        this.rules = new StorageBackedMap<>(ruleStore);
        this.tagStore = storageFactory.create("elbv2", "elbv2-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.tags = new StorageBackedMap<>(tagStore);
        normalizeRegionMaps(loadBalancers);
        normalizeRegionMaps(targetGroups);
        normalizeRegionMaps(listeners);
        normalizeRegionMaps(rules);
        normalizeRegionMaps(tags);
        rebuildIndexes();
    }

    private <V> void normalizeRegionMaps(Map<String, Map<String, V>> resources) {
        for (Map.Entry<String, Map<String, V>> entry : new ArrayList<>(resources.entrySet())) {
            if (!(entry.getValue() instanceof ConcurrentHashMap)) {
                resources.put(entry.getKey(), new ConcurrentHashMap<>(entry.getValue()));
            }
        }
    }

    /**
     * Drops one entry from an ARN index. The list has to be looked up rather than defaulted:
     * {@code getOrDefault(key, List.of())} hands back an immutable list whose {@code remove}
     * throws, which the Query path reports as an {@code InternalFailure}.
     */
    private static void removeFromIndex(Map<String, List<String>> index, String key, String value) {
        List<String> entries = index.get(key);
        if (entries != null) {
            entries.remove(value);
        }
    }

    private <V> void persistRegion(Map<String, Map<String, V>> resources, String region) {
        Map<String, V> regionResources = resources.get(region);
        if (regionResources != null) {
            resources.put(region, regionResources);
        }
    }

    /**
     * Rebuilds the in-memory indexes from the storage-backed maps. Pure and in-process on purpose:
     * nothing reachable from {@link #initializeStorage()} may call an injected collaborator, because
     * {@link ElbV2DataPlane} calls back into this service and CDI has not registered the instance in
     * the ApplicationScoped context yet — re-entering bean creation instead (issue #1913). Runtime
     * side effects belong in {@link #restorePersistedRuntime()}.
     */
    private void rebuildIndexes()
    {
        lbToListeners.clear();
        listenerToRules.clear();
        tgToLbs.clear();

        for (Map<String, Listener> regionListeners : allAccounts(listeners, listenerStore)) {
            for (Listener listener : regionListeners.values()) {
                lbToListeners.computeIfAbsent(listener.getLoadBalancerArn(), k -> new CopyOnWriteArrayList<>())
                        .add(listener.getListenerArn());
            }
        }
        for (Map<String, Rule> regionRules : allAccounts(rules, ruleStore)) {
            for (Rule rule : regionRules.values()) {
                listenerToRules.computeIfAbsent(rule.getListenerArn(), k -> new CopyOnWriteArrayList<>())
                        .add(rule.getRuleArn());
            }
        }
        for (Map<String, TargetGroup> regionTargetGroups : allAccounts(targetGroups, targetGroupStore)) {
            for (TargetGroup targetGroup : regionTargetGroups.values()) {
                tgToLbs.computeIfAbsent(targetGroup.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet())
                        .addAll(targetGroup.getLoadBalancerArns());
            }
        }
    }

    /** Every account's region maps; the indexes are keyed by ARN, which already names the account. */
    private static <V> Collection<Map<String, V>> allAccounts(Map<String, Map<String, V>> resources,
                                                              AccountAwareStorageBackend<Map<String, V>> store) {
        return store == null ? resources.values() : store.scanAllAccounts();
    }

    /**
     * Brings the data plane and health checks back up for state restored from disk. Invoked from
     * {@link ElbV2StartupHook} once the bean is fully constructed, alongside the other services that
     * restore persisted runtime after {@code storageFactory.loadAll()}. Startup has no request, so each
     * account that stored anything is restored as itself rather than as the default account.
     */
    public void restorePersistedRuntime()
    {
        if (config != null) {
            ElbV2DataPlane.validateConfiguration(config.services().elbv2());
        }
        if (addresses != null) {
            addresses.recoverRelays();
        }
        if (loadBalancerStore == null) {
            restoreAccountRuntime();
            return;
        }
        Set<String> accountIds = new TreeSet<>();
        for (AccountAwareStorageBackend<?> store : List.of(loadBalancerStore, targetGroupStore, listenerStore, ruleStore)) {
            store.scanAllAccountEntries(key -> true).forEach(entry -> accountIds.add(entry.accountId()));
        }
        for (String accountId : accountIds) {
            RequestScopes.runAs(accountId, this::restoreAccountRuntime);
        }
    }

    private void restoreAccountRuntime()
    {
        refreshCanonicalHostedZones();
        dropMissingTargets();
        if (healthChecker != null) {
            for (Map<String, TargetGroup> regionTargetGroups : targetGroups.values()) {
                for (TargetGroup targetGroup : regionTargetGroups.values()) {
                    healthChecker.startMonitoring(targetGroup);
                    if (!targetGroup.getTargets().isEmpty()) {
                        healthChecker.addTargets(targetGroup.getTargetGroupArn(), targetGroup.getTargets(), targetGroup);
                    }
                }
            }
        }
        if (drains != null) {
            for (Map.Entry<String, Map<String, TargetGroup>> regionEntry : targetGroups.entrySet()) {
                for (TargetGroup targetGroup : regionEntry.getValue().values()) {
                    resumeDrains(regionEntry.getKey(), targetGroup);
                }
            }
        }
        if (dataPlane != null) {
            for (Map.Entry<String, Map<String, Listener>> regionEntry : listeners.entrySet()) {
                String region = regionEntry.getKey();
                for (Listener listener : regionEntry.getValue().values()) {
                    try {
                        restoreListener(region, listener.getListenerArn());
                    } catch (RuntimeException failure) {
                        LOG.warnv("ELBv2 saved listener {0} could not be restored ({1}: {2}); its configuration is retained",
                                listener.getListenerArn(), failure.getClass().getSimpleName(), failure.getMessage());
                    }
                }
            }
        }
        for (Map.Entry<String, Map<String, LoadBalancer>> regionEntry : loadBalancers.entrySet()) {
            for (String loadBalancerArn : List.copyOf(regionEntry.getValue().keySet())) {
                serveNodes(regionEntry.getKey(), loadBalancerArn, Set.of());
            }
        }
    }

    /**
     * Serves the load balancer's nodes in its VPC, with addresses in the VPC on, each relaying every listener port
     * of the load balancer to that listener's own socket, after removing its nodes in {@code subnetsLeft} that it
     * has left. Runs after each change to the load balancer's subnets or listeners, under its node lock, so the
     * listeners of the last change are the ones served whatever order concurrent changes finish in. A listener whose
     * socket cannot start is logged and left out, and the next change tries again.
     */
    private void serveNodes(String region, String loadBalancerArn, Collection<String> subnetsLeft) {
        if (addresses == null) {
            return;
        }
        synchronized (addresses.lock(loadBalancerArn)) {
            LoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(loadBalancerArn);
            Set<String> left = new HashSet<>(subnetsLeft);
            if (lb != null) {
                lb.getAvailabilityZones().forEach(zone -> left.remove(zone.getSubnetId()));
            }
            addresses.discard(loadBalancerArn, left);
            if (lb == null || dataPlane == null || !addresses.inVpc(lb)) {
                return;
            }
            List<Listener> served = listeners.getOrDefault(region, Map.of()).values().stream()
                    .filter(listener -> loadBalancerArn.equals(listener.getLoadBalancerArn())
                            && listener.getPort() != null)
                    .sorted(Comparator.comparing(Listener::getPort))
                    .toList();
            List<VpcAddressRelays.Forward> forwards = new ArrayList<>();
            for (Listener listener : served) {
                try {
                    int port = dataPlane.dedicatedPort(listener.getListenerArn(), addresses::targetsPort);
                    if (port > 0) {
                        forwards.add(new VpcAddressRelays.Forward(listener.getPort(), port));
                    }
                } catch (RuntimeException e) {
                    LOG.warnv(e, "ELBv2 listener {0} is not served at its load balancer''s addresses",
                            listener.getListenerArn());
                }
            }
            if (addresses.serve(lb, AwsArnUtils.parse(loadBalancerArn).accountId(), region, forwards)) {
                persistRegion(loadBalancers, region);
            }
        }
    }

    // ── Load Balancers ────────────────────────────────────────────────────────

    /**
     * The subnets a CreateLoadBalancer or SetSubnets request names: {@code Subnets}, or else the subnet
     * of each {@code SubnetMappings} entry. The two are alternatives, so a request that names subnets
     * both ways is refused with the error AWS gives; an empty one does not count.
     */
    public static List<String> requestedSubnets(List<String> subnets, List<String> mappingSubnetIds) {
        if (!subnets.isEmpty() && !mappingSubnetIds.isEmpty()) {
            throw new AwsException("ValidationError",
                    "You can specify either subnets or subnet mappings, not both", 400);
        }
        return mappingSubnetIds.isEmpty() ? subnets : mappingSubnetIds;
    }

    /**
     * Resolving the subnets and publishing the balancer happen under EC2's subnet lock, so a
     * DeleteSubnet cannot pass its dependency check in between and leave the balancer on a subnet
     * that is gone. A {@code Type} outside the model's enum is refused, as AWS refuses it, rather
     * than read as an application load balancer, which is not the one IAM checks the request for.
     */
    public LoadBalancer createLoadBalancer(String region, String name, String scheme,
                                           String type, String ipAddressType,
                                           List<String> subnets, List<String> securityGroups,
                                           Map<String, String> initialTags) {
        return createLoadBalancer(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, false);
    }

    /**
     * CreateLoadBalancer as a client sends it. AWS documents the call as idempotent: a request
     * naming an existing load balancer with the same type, scheme, IP address type, subnets,
     * security groups and tags succeeds and returns that load balancer, so an SDK or Terraform
     * retry after a lost response does not fail. A request that changes any of them gets
     * DuplicateLoadBalancerName with the message AWS gives for different settings. Internal callers keep {@link #createLoadBalancer}, which always
     * refuses a taken name, because CloudFormation tells a balancer it created from one it found
     * by that error.
     */
    public LoadBalancer createLoadBalancerRequest(String region, String name, String scheme,
                                                  String type, String ipAddressType,
                                                  List<String> subnets, List<String> securityGroups,
                                                  Map<String, String> initialTags) {
        return createLoadBalancer(region, name, scheme, type, ipAddressType, subnets, securityGroups,
                initialTags, true);
    }

    private LoadBalancer createLoadBalancer(String region, String name, String scheme,
                                            String type, String ipAddressType,
                                            List<String> subnets, List<String> securityGroups,
                                            Map<String, String> initialTags, boolean returnMatching) {
        if (type != null && !LOAD_BALANCER_TYPES.contains(type)) {
            throw SmithyValidationErrors.validationError(SmithyValidationErrors.notInEnum(type, "type", LOAD_BALANCER_TYPES));
        }
        AtomicBoolean existed = new AtomicBoolean();
        LoadBalancer lb = ec2Service.supplyWithSubnetReferencesHeld(region, () -> createLoadBalancerWithSubnetsHeld(
                region, name, scheme, type, ipAddressType, subnets, securityGroups, initialTags,
                returnMatching, existed));
        if (!existed.get()) {
            serveNodes(region, lb.getLoadBalancerArn(), Set.of());
        }
        return lb;
    }

    private LoadBalancer createLoadBalancerWithSubnetsHeld(String region, String name, String scheme,
                                                           String type, String ipAddressType,
                                                           List<String> subnets, List<String> securityGroups,
                                                           Map<String, String> initialTags,
                                                           boolean returnMatching, AtomicBoolean existed) {
        validateName(name, "load balancer");
        Map<String, LoadBalancer> regionLbs = loadBalancers.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        String lbType = type != null ? type : "application";
        String lbScheme = scheme != null ? scheme : "internet-facing";
        String ipType = ipAddressType != null ? ipAddressType : "ipv4";
        LoadBalancer existing = regionLbs.values().stream()
                .filter(lb -> lb.getLoadBalancerName().equals(name))
                .findFirst()
                .orElse(null);
        if (existing != null) {
            if (returnMatching) {
                if (sameCreateSettings(existing, lbType, lbScheme, ipType, subnets, securityGroups, initialTags)) {
                    existed.set(true);
                    return existing;
                }
                throw new AwsException("DuplicateLoadBalancerName",
                        "A load balancer with the same name '" + name + "' exists, but with different settings", 400);
            }
            throw new AwsException("DuplicateLoadBalancerName",
                    "A load balancer with name '" + name + "' already exists.", 400);
        }

        String typePrefix = lbTypePrefix(lbType);
        String id = randomHex16();
        String arn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), "loadbalancer/" + typePrefix + "/" + name + "/" + id).toString();
        String dnsName = name + "-" + id + ".elb." + loadBalancerDnsSuffix();
        requireSubnets(region, lbType, subnets);
        String vpcId = resolveSubnetVpcId(region, lbType, subnets);

        LoadBalancer lb = new LoadBalancer();
        lb.setLoadBalancerArn(arn);
        lb.setDnsName(dnsName);
        lb.setCanonicalHostedZoneId(canonicalHostedZoneId(lbType, region));
        lb.setCreatedTime(Instant.now());
        lb.setLoadBalancerName(name);
        lb.setScheme(lbScheme);
        lb.setVpcId(vpcId);
        lb.setState("active");
        lb.setType(lbType);
        lb.setIpAddressType(ipType);
        lb.setRegion(region);
        lb.setAvailabilityZones(resolveAvailabilityZones(region, subnets));
        if (securityGroups != null) lb.setSecurityGroups(new ArrayList<>(securityGroups));

        regionLbs.put(arn, lb);
        loadBalancers.put(region, regionLbs);
        lbToListeners.put(arn, new ArrayList<>());
        if (!initialTags.isEmpty()) {
            tags.put(arn, new LinkedHashMap<>(initialTags));
        }
        return lb;
    }

    private boolean sameCreateSettings(LoadBalancer existing, String type, String scheme,
                                       String ipAddressType, List<String> subnets,
                                       List<String> securityGroups, Map<String, String> requestedTags) {
        Set<String> existingSubnets = existing.getAvailabilityZones() == null ? Set.of()
                : existing.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId)
                        .collect(Collectors.toSet());
        Set<String> existingGroups = existing.getSecurityGroups() == null ? Set.of()
                : new HashSet<>(existing.getSecurityGroups());
        List<String> requestedSubnets = subnets == null ? List.of() : subnets;
        if (new HashSet<>(requestedSubnets).size() != requestedSubnets.size()) {
            return false;
        }
        return type.equals(existing.getType())
                && scheme.equals(existing.getScheme())
                && ipAddressType.equals(existing.getIpAddressType())
                && existingSubnets.equals(new HashSet<>(requestedSubnets))
                && existingGroups.equals(securityGroups == null ? Set.of() : new HashSet<>(securityGroups))
                && tags.getOrDefault(existing.getLoadBalancerArn(), Map.of())
                        .equals(requestedTags == null ? Map.of() : requestedTags);
    }

    /**
     * Every load balancer type takes {@code Subnets} or {@code SubnetMappings}, and an Application Load
     * Balancer takes at least two by default, so a CreateLoadBalancer with fewer is refused before anything is
     * created, with the message AWS gives an Application or a Network Load Balancer. A Gateway Load
     * Balancer, which takes subnets the way a Network Load Balancer does, gets the Network one. AWS
     * counts before it looks a subnet up, so one subnet that does not exist gets this error too, not
     * SubnetNotFound. On create this runs after the duplicate-name check, because a CloudFormation stack
     * update finds the balancer it keeps through DuplicateLoadBalancerName, whatever subnets its
     * template names. SetSubnets takes the same subnets, so {@link #setSubnetsFromRequest} runs this on
     * a SetSubnets that names none, and {@link #setSubnets} on a list that names some, once it has the
     * balancer's type; whether the subnets span two Availability Zones is checked after they are looked
     * up. No public report shows what AWS answers a SetSubnets with one subnet, so it gets the create
     * message and order. Explicit global or regional single-zone overrides reduce the minimum to one.
     */
    private void requireSubnets(String region, String lbType, List<String> subnets) {
        int count = subnets == null ? 0 : subnets.size();
        if ("application".equals(lbType) && requiresTwoAlbZones(region) && count < 2) {
            throw new AwsException("ValidationError",
                    "At least two subnets in two different Availability Zones must be specified", 400);
        }
        if (count == 0) {
            throw new AwsException("ValidationError", "At least one subnet must be specified", 400);
        }
    }

    /** Whether Application Load Balancers require subnets in two zones in this region. */
    public boolean requiresTwoAlbZones(String region) {
        EmulatorConfig.AlbZoneRule rule = EmulatorConfig.AlbZoneRule.AWS;
        if (config != null) {
            EmulatorConfig.ElbV2ServiceConfig settings = config.services().elbv2();
            if (settings.albZoneRule() != null) {
                rule = settings.albZoneRule();
            }
            Map<String, EmulatorConfig.AlbZoneRule> regions = settings.albZoneRuleByRegion();
            if (regions != null) {
                rule = regions.getOrDefault(region, rule);
            }
        }
        return switch (rule) {
            case AWS -> true;
            case ALLOW_SINGLE_ZONE -> false;
        };
    }

    /** Checks a replacement ALB subnet set before its existing load balancer is removed. */
    public void validateAlbSubnets(String region, List<String> subnetIds) {
        requireSubnets(region, "application", subnetIds);
        resolveSubnetVpcId(region, "application", subnetIds);
    }

    /**
     * A subnet is in use while a load balancer is configured with it. Account-scoped through the
     * request-scoped storage, and a target group does not count: it pins nothing in AWS either.
     */
    @Override
    public boolean hasSubnetDependency(String region, String subnetId) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .anyMatch(lb -> lb.getAvailabilityZones().stream()
                        .anyMatch(zone -> subnetId.equals(zone.getSubnetId())));
    }

    @Override
    public boolean hasVpcDependency(String region, String vpcId) {
        return loadBalancers.getOrDefault(region, Map.of()).values().stream()
                .anyMatch(lb -> vpcId.equals(lb.getVpcId()));
    }

    private String loadBalancerDnsSuffix() {
        if (config == null) {
            return EmbeddedDnsServer.DEFAULT_SUFFIX;
        }
        return config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }

    public List<LoadBalancer> describeLoadBalancers(String region, List<String> arns, List<String> names,
                                                     String marker, Integer pageSize) {
        Map<String, LoadBalancer> regionLbs = loadBalancers.getOrDefault(region, Map.of());
        List<LoadBalancer> result = new ArrayList<>(regionLbs.values());

        if (arns != null && !arns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(arns);
            result = result.stream().filter(lb -> arnSet.contains(lb.getLoadBalancerArn())).collect(Collectors.toList());
            if (result.size() != arnSet.size()) {
                throw new AwsException("LoadBalancerNotFound",
                        "One or more load balancers not found.", 400);
            }
        }
        if (names != null && !names.isEmpty()) {
            Set<String> nameSet = new HashSet<>(names);
            result = result.stream().filter(lb -> nameSet.contains(lb.getLoadBalancerName())).collect(Collectors.toList());
            if (result.size() != nameSet.size()) {
                throw new AwsException("LoadBalancerNotFound",
                        "One or more load balancers not found.", 400);
            }
        }
        return result;
    }

    public void deleteLoadBalancer(String region, String arn) {
        Map<String, LoadBalancer> regionLbs = loadBalancers.get(region);
        if (regionLbs == null) {
            return; // AWS silently ignores non-existent LBs on delete
        }
        LoadBalancer lb = regionLbs.get(arn);
        if (lb == null) {
            return;
        }
        List<String> listenerArns;
        synchronized (lb) {
            if (!regionLbs.remove(arn, lb)) {
                return;
            }
            listenerArns = listeners.getOrDefault(region, Map.of()).values().stream()
                    .filter(listener -> arn.equals(listener.getLoadBalancerArn()))
                    .map(Listener::getListenerArn).toList();
            lbToListeners.remove(arn);
        }
        for (String listenerArn : listenerArns) {
            deleteListener(region, listenerArn);
        }
        serveNodes(region, arn, lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId)
                .filter(Objects::nonNull).toList());
        // remove from TG index
        tgToLbs.values().forEach(lbSet -> lbSet.remove(arn));
        tags.remove(arn);
        loadBalancers.put(region, regionLbs);
    }

    public Map<String, String> describeLoadBalancerAttributes(String region, String arn) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        return ElbV2DefaultAttributes.merge(ElbV2DefaultAttributes.forLoadBalancer(lb), lb.getAttributes());
    }

    public void modifyLoadBalancerAttributes(String region, String arn, Map<String, String> newAttrs) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        requireValidAttributeValue(newAttrs, ElbV2ForwardedHeaders.XFF_MODE_ATTRIBUTE, ElbV2ForwardedHeaders.XFF_MODES);
        requireBooleanAttribute(newAttrs, ElbV2ForwardedHeaders.XFF_CLIENT_PORT_ATTRIBUTE);
        requireBooleanAttribute(newAttrs, ElbV2AccessLogs.ENABLED_ATTRIBUTE);
        requireBooleanAttribute(newAttrs, ElbV2DataPlane.HTTP2_ENABLED_ATTRIBUTE);
        requireDeliverableAccessLogs(region, lb, newAttrs);
        lb.getAttributes().putAll(newAttrs);
        persistRegion(loadBalancers, region);
    }

    /**
     * A change to a load balancer's access logs that leaves them on is refused when it names no bucket or a prefix in
     * the {@code AWSLogs} folder, or, with delivery on, unless Elastic Load Balancing could deliver them, which it
     * checks by writing its test file to the bucket; the attributes then stay as they were.
     */
    private void requireDeliverableAccessLogs(String region, LoadBalancer lb, Map<String, String> newAttrs) {
        Map<String, String> defaults = ElbV2DefaultAttributes.forLoadBalancer(lb);
        if (!defaults.containsKey(ElbV2AccessLogs.ENABLED_ATTRIBUTE)
                || newAttrs.keySet().stream().noneMatch(ElbV2AccessLogs.ATTRIBUTES::contains)) {
            return;
        }
        Map<String, String> after = ElbV2DefaultAttributes.merge(defaults, lb.getAttributes());
        after.putAll(newAttrs);
        ElbV2AccessLogs.requireValid(after);
        if (!config.services().elbv2().accessLogsEnabled()) {
            return;
        }
        String arn = lb.getLoadBalancerArn();
        ElbV2AccessLogs.logOf(AwsArnUtils.parse(arn).accountId(), region, arn, after)
                .ifPresent(accessLogs::requireDeliverable);
    }

    // As Elastic Load Balancing words its refusal of a value other than true or false for a switch attribute.
    private static void requireBooleanAttribute(Map<String, String> attributes, String key) {
        String value = attributes.get(key);
        if (value != null && !"true".equals(value) && !"false".equals(value)) {
            throw new AwsException("ValidationError",
                    "The value of '" + key + "' must be 'true' or 'false', but was '" + value + "'", 400);
        }
    }

    private static void requireValidAttributeValue(Map<String, String> attributes, String key, Set<String> allowed) {
        String value = attributes.get(key);
        if (value != null && !allowed.contains(value)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Load balancer attribute '" + key + "' cannot have the value '" + value + "'", 400);
        }
    }

    LoadBalancer getLoadBalancer(String region, String arn) {
        return loadBalancers.getOrDefault(region, Map.of()).get(arn);
    }

    boolean hasNetworkNodes(String region, String arn) {
        LoadBalancer lb = getLoadBalancer(region, arn);
        return addresses != null && lb != null && "network".equals(lb.getType()) && addresses.inVpc(lb);
    }

    Listener getListener(String region, String arn) {
        return listeners.getOrDefault(region, Map.of()).get(arn);
    }

    /** Capacity reservation status for a load balancer. All fields are {@code null} when no
     *  capacity is reserved, which is always the case in Floci (capacity cannot be reserved). */
    public record CapacityReservation(Integer decreaseRequestsRemaining,
                                      Integer minimumCapacityUnits,
                                      Instant lastModifiedTime) {}

    public CapacityReservation describeCapacityReservation(String region, String arn) {
        requireLoadBalancer(region, arn);
        // Floci does not reserve load balancer capacity, so there is never a reservation to report.
        return new CapacityReservation(null, null, null);
    }

    public void setSecurityGroups(String region, String arn, List<String> sgIds) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        lb.setSecurityGroups(new ArrayList<>(sgIds));
        persistRegion(loadBalancers, region);
    }

    /**
     * The SetSubnets action, for the Query handler. A request with neither {@code Subnets} nor
     * {@code SubnetMappings} is refused and the balancer stays on its subnets, with the error
     * CreateLoadBalancer gives a balancer of its type with neither; AWS gives a Network Load Balancer
     * that error for SetSubnets too. The balancer is looked up first, as the message depends on its
     * type. Only an empty list is refused here; a request that names subnets is checked by
     * {@link #setSubnets}.
     */
    void setSubnetsFromRequest(String region, String arn, List<String> subnets) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        if (subnets.isEmpty()) {
            requireSubnets(region, lb.getType(), subnets);
        }
        setSubnets(region, arn, subnets);
    }

    /**
     * Under EC2's subnet lock for the same reason as {@link #createLoadBalancer}. Unlike the SetSubnets
     * action, this takes an empty list: CloudFormation moves balancers through it, and its rollback
     * moves a balancer an earlier Floci version saved without subnets back onto none.
     */
    public void setSubnets(String region, String arn, List<String> subnets) {
        setSubnets(region, arn, subnets, false);
    }

    /** Restores CloudFormation's saved subnet snapshot, including legacy duplicate-zone assignments. */
    public void restoreSubnetSnapshot(String region, String arn, List<String> subnets) {
        setSubnets(region, arn, subnets, true);
    }

    private void setSubnets(String region, String arn, List<String> subnets, boolean restoreSnapshot) {
        Set<String> subnetsLeft = new HashSet<>();
        ec2Service.runWithSubnetReferencesHeld(region, () -> {
            LoadBalancer lb = requireLoadBalancer(region, arn);
            // Counted as on create, before any subnet is looked up; an empty list is taken, as above.
            if (subnets != null && !subnets.isEmpty()) {
                requireSubnets(region, lb.getType(), subnets);
            }
            String vpcId = resolveSubnetVpcId(region, lb.getType(), subnets, restoreSnapshot);
            if (vpcId != null && lb.getVpcId() != null && !lb.getVpcId().equals(vpcId)) {
                throw new AwsException("InvalidConfigurationRequest",
                        "All subnets must belong to the load balancer VPC.", 400);
            }
            List<AvailabilityZone> before = lb.getAvailabilityZones();
            List<AvailabilityZone> after = resolveAvailabilityZones(region, subnets);
            // A node in a subnet the load balancer keeps stays at its address.
            for (AvailabilityZone zone : after) {
                before.stream().filter(kept -> Objects.equals(kept.getSubnetId(), zone.getSubnetId())).findFirst()
                        .ifPresent(kept -> zone.setNodeAddress(kept.getNodeAddress()));
            }
            subnetsLeft.addAll(ElbV2LoadBalancerAddresses.subnetsLeft(before, after));
            lb.setAvailabilityZones(after);
            if (vpcId != null) {
                lb.setVpcId(vpcId);
            }
            persistRegion(loadBalancers, region);
        });
        serveNodes(region, arn, subnetsLeft);
    }

    public void setIpAddressType(String region, String arn, String ipAddressType) {
        LoadBalancer lb = requireLoadBalancer(region, arn);
        lb.setIpAddressType(ipAddressType);
        persistRegion(loadBalancers, region);
    }

    // ── Target Groups ─────────────────────────────────────────────────────────

    public TargetGroup createTargetGroup(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String ipAddressType,
                                          Map<String, String> initialTags) {
        return createTargetGroup(region, name, protocol, protocolVersion, port, vpcId, targetType,
                healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath, healthCheckInterval,
                healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, null, ipAddressType, initialTags);
    }

    public TargetGroup createTargetGroup(String region, String name, String protocol, String protocolVersion,
                                          Integer port, String vpcId, String targetType,
                                          String healthCheckProtocol, String healthCheckPort,
                                          Boolean healthCheckEnabled, String healthCheckPath,
                                          Integer healthCheckInterval, Integer healthCheckTimeout,
                                          Integer healthyThreshold, Integer unhealthyThreshold,
                                          String matcher, String grpcMatcher, String ipAddressType,
                                          Map<String, String> initialTags) {
        validateHealthCheckTimeout(healthCheckTimeout);
        validateHealthCheckInterval(healthCheckInterval);
        validatePort(port, "port");
        validateName(name, "target group");
        if (port == null && !"lambda".equals(targetType)) {
            throw new AwsException("ValidationError", "A port must be specified", 400);
        }
        validateHealthCheckPort(healthCheckPort);
        String groupProtocol = protocol != null ? protocol : "HTTP";
        String groupTargetType = targetType != null ? targetType : "instance";
        validateHealthCheckProtocol(healthCheckProtocol, groupProtocol, groupTargetType);
        String checkProtocol = healthCheckProtocol != null ? healthCheckProtocol
                : defaultHealthCheckProtocol(groupProtocol, groupTargetType);
        validateLayer7Members(checkProtocol, healthCheckPath, matcher != null ? matcher : grpcMatcher);
        boolean layer7Check = isHttpProtocol(checkProtocol);
        validateHealthCheckEnabled(groupTargetType, healthCheckEnabled);
        Map<String, TargetGroup> regionTgs = targetGroups.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        boolean duplicate = regionTgs.values().stream()
                .anyMatch(tg -> tg.getTargetGroupName().equals(name));
        if (duplicate) {
            throw new AwsException("DuplicateTargetGroupName",
                    "A target group with name '" + name + "' already exists.", 400);
        }

        String id = randomHex16();
        String arn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), "targetgroup/" + name + "/" + id).toString();

        TargetGroup tg = new TargetGroup();
        tg.setTargetGroupArn(arn);
        tg.setTargetGroupName(name);
        tg.setProtocol(groupProtocol);
        tg.setProtocolVersion(protocolVersion != null ? protocolVersion : "HTTP1");
        tg.setPort(port);
        tg.setVpcId(vpcId);
        tg.setTargetType(groupTargetType);
        tg.setIpAddressType(ipAddressType != null ? ipAddressType : "ipv4");
        tg.setRegion(region);

        // health check defaults
        tg.setHealthCheckEnabled(healthCheckEnabled != null ? healthCheckEnabled : !"lambda".equals(groupTargetType));
        tg.setHealthCheckProtocol(checkProtocol);
        tg.setHealthCheckPort(healthCheckPort != null ? healthCheckPort : "traffic-port");
        tg.setHealthCheckPath(!layer7Check ? null : healthCheckPath != null ? healthCheckPath
                : ElbV2ProtocolVersions.servesGrpc(tg) ? DEFAULT_GRPC_HEALTH_CHECK_PATH : "/");
        tg.setHealthCheckIntervalSeconds(healthCheckInterval != null ? healthCheckInterval : 30);
        tg.setHealthCheckTimeoutSeconds(healthCheckTimeout != null ? healthCheckTimeout : 5);
        tg.setHealthyThresholdCount(healthyThreshold != null ? healthyThreshold : 5);
        tg.setUnhealthyThresholdCount(unhealthyThreshold != null ? unhealthyThreshold : 2);
        tg.setMatcher(layer7Check ? (matcher != null ? matcher : "200") : null);
        if (ElbV2ProtocolVersions.servesGrpc(tg)) {
            tg.setGrpcMatcher(grpcMatcher);
        }

        regionTgs.put(arn, tg);
        targetGroups.put(region, regionTgs);
        tgToLbs.put(arn, ConcurrentHashMap.newKeySet());
        if (!initialTags.isEmpty()) {
            tags.put(arn, new LinkedHashMap<>(initialTags));
        }
        healthChecker.startMonitoring(tg);
        return tg;
    }

    public List<TargetGroup> describeTargetGroups(String region, String lbArn, List<String> tgArns,
                                                    List<String> names) {
        Map<String, TargetGroup> regionTgs = targetGroups.getOrDefault(region, Map.of());
        List<TargetGroup> result = new ArrayList<>(regionTgs.values());

        if (lbArn != null && !lbArn.isEmpty()) {
            requireLoadBalancer(region, lbArn);
            result = result.stream()
                    .filter(tg -> tgToLbs.getOrDefault(tg.getTargetGroupArn(), Set.of()).contains(lbArn))
                    .collect(Collectors.toList());
        }
        if (tgArns != null && !tgArns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(tgArns);
            result = result.stream().filter(tg -> arnSet.contains(tg.getTargetGroupArn())).collect(Collectors.toList());
            if (result.size() != arnSet.size()) {
                throw new AwsException("TargetGroupNotFound", "One or more target groups not found.", 400);
            }
        }
        if (names != null && !names.isEmpty()) {
            Set<String> nameSet = new HashSet<>(names);
            result = result.stream().filter(tg -> nameSet.contains(tg.getTargetGroupName())).collect(Collectors.toList());
            if (result.size() != nameSet.size()) {
                throw new AwsException("TargetGroupNotFound", "One or more target groups not found.", 400);
            }
        }
        return result;
    }

    public void deleteTargetGroup(String region, String arn) {
        TargetGroup tg;
        synchronized (tgToLbs) {
            tg = targetGroups.getOrDefault(region, Map.of()).get(arn);
            if (tg == null) {
                return;
            }
            Set<String> lbRefs = tgToLbs.getOrDefault(arn, Set.of());
            if (!lbRefs.isEmpty()) {
                throw new AwsException("ResourceInUse", "Target group '" + tg.getTargetGroupName()
                        + "' is currently in use by a listener or rule.", 400);
            }
            targetGroups.getOrDefault(region, Map.of()).remove(arn);
            persistRegion(targetGroups, region);
            tgToLbs.remove(arn);
        }
        healthChecker.stopMonitoring(arn);
        tags.remove(arn);
        // Deleting the group ends the drains of its targets and refuses new requests; connections close only when the
        // group terminates them.
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> drainingTargets = new ArrayList<>(tg.getDrainingTargets());
            tg.setTargets(new ArrayList<>());
            tg.setDrainingTargets(new ArrayList<>());
            for (TargetDescription target : registered) {
                cut.addAll(connectionsToClose(arn, target, tg));
            }
            drainingTargets.forEach(target -> cut.addAll(connectionsToClose(arn, target.getTarget(), tg)));
        }
        cut.forEach(ElbV2TargetDrains.Connection::close);
    }

    public void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher) {
        modifyTargetGroup(region, arn, healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath,
                healthCheckInterval, healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, null);
    }

    public void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher, String grpcMatcher) {
        modifyTargetGroup(region, arn, healthCheckProtocol, healthCheckPort, healthCheckEnabled, healthCheckPath,
                healthCheckInterval, healthCheckTimeout, healthyThreshold, unhealthyThreshold, matcher, grpcMatcher, true);
    }

    private void modifyTargetGroup(String region, String arn, String healthCheckProtocol,
                                   String healthCheckPort, Boolean healthCheckEnabled,
                                   String healthCheckPath, Integer healthCheckInterval,
                                   Integer healthCheckTimeout, Integer healthyThreshold,
                                   Integer unhealthyThreshold, String matcher, String grpcMatcher,
                                   boolean enforceIntervalRange) {
        validateHealthCheckTimeout(healthCheckTimeout);
        if (enforceIntervalRange) {
            validateHealthCheckInterval(healthCheckInterval);
        }
        TargetGroup tg = requireTargetGroup(region, arn);
        validateHealthCheckPort(healthCheckPort);
        validateHealthCheckEnabled(tg.getTargetType(), healthCheckEnabled);
        validateHealthCheckProtocol(healthCheckProtocol, tg.getProtocol(), tg.getTargetType());
        String checkProtocol = healthCheckProtocol != null ? healthCheckProtocol : tg.getHealthCheckProtocol();
        validateLayer7Members(checkProtocol, healthCheckPath, matcher != null ? matcher : grpcMatcher);
        if (isHttpProtocol(healthCheckProtocol) && !isHttpProtocol(tg.getHealthCheckProtocol())
                && (healthCheckPath == null || matcher == null)) {
            throw new AwsException("ValidationError", "Path and return code are required for layer 7 health checks.",
                    400);
        }
        Integer previousInterval = tg.getHealthCheckIntervalSeconds();
        if (healthCheckProtocol != null) tg.setHealthCheckProtocol(healthCheckProtocol);
        if (!isHttpProtocol(checkProtocol)) {
            tg.setHealthCheckPath(null);
            tg.setMatcher(null);
        }
        if (healthCheckPort != null)     tg.setHealthCheckPort(healthCheckPort);
        if (healthCheckEnabled != null)  tg.setHealthCheckEnabled(healthCheckEnabled);
        if (healthCheckPath != null)     tg.setHealthCheckPath(healthCheckPath);
        if (healthCheckInterval != null) tg.setHealthCheckIntervalSeconds(healthCheckInterval);
        if (healthCheckTimeout != null)  tg.setHealthCheckTimeoutSeconds(healthCheckTimeout);
        if (healthyThreshold != null)    tg.setHealthyThresholdCount(healthyThreshold);
        if (unhealthyThreshold != null)  tg.setUnhealthyThresholdCount(unhealthyThreshold);
        if (matcher != null)             tg.setMatcher(matcher);
        if (grpcMatcher != null && ElbV2ProtocolVersions.servesGrpc(tg)) {
            tg.setGrpcMatcher(grpcMatcher);
        }
        persistRegion(targetGroups, region);
        if (!Objects.equals(previousInterval, tg.getHealthCheckIntervalSeconds())) {
            healthChecker.startMonitoring(tg);
        }
    }

    /**
     * Puts back the health check {@code prior} holds, as a CloudFormation rollback does. A TCP check has no path or
     * matcher, so the ones a target group saved before TCP checks dropped them still holds are not put back. The
     * interval range is not enforced here: a group saved before the range was validated must still roll back.
     */
    public void restoreHealthCheck(String region, String arn, TargetGroup prior) {
        boolean layer7Check = isHttpProtocol(prior.getHealthCheckProtocol());
        String grpcMatcher = layer7Check && ElbV2ProtocolVersions.servesGrpc(requireTargetGroup(region, arn))
                ? effectiveGrpcMatcher(prior) : null;
        modifyTargetGroup(region, arn, prior.getHealthCheckProtocol(), prior.getHealthCheckPort(),
                prior.getHealthCheckEnabled(), layer7Check ? prior.getHealthCheckPath() : null,
                prior.getHealthCheckIntervalSeconds(), prior.getHealthCheckTimeoutSeconds(),
                prior.getHealthyThresholdCount(), prior.getUnhealthyThresholdCount(),
                layer7Check ? prior.getMatcher() : null, grpcMatcher, false);
    }

    static String effectiveGrpcMatcher(TargetGroup group) {
        if (group.getGrpcMatcher() != null) {
            return group.getGrpcMatcher();
        }
        // Older CloudFormation groups stored GrpcCode in the HTTP matcher slot.
        String legacy = group.getMatcher();
        return legacy != null && GRPC_MATCHER.matcher(legacy).matches() ? legacy : DEFAULT_GRPC_MATCHER;
    }

    /**
     * The health check protocol a target group gets when the request names none: "For Application Load Balancers,
     * the default is HTTP. For Network Load Balancers and Gateway Load Balancers, the default is TCP." An HTTP or
     * HTTPS target group is an Application Load Balancer's, and one whose target is an Application Load Balancer
     * supports only HTTP and HTTPS checks.
     */
    static String defaultHealthCheckProtocol(String protocol, String targetType) {
        return isHttpProtocol(protocol) || "alb".equals(targetType) ? "HTTP" : "TCP";
    }

    /**
     * A health check uses HTTP, HTTPS or TCP: "The GENEVE, TLS, UDP, TCP_UDP, QUIC, and TCP_QUIC protocols are not
     * supported for health checks", "the TCP protocol is not supported for health checks if the protocol of the
     * target group is HTTP or HTTPS", and for a target type of {@code alb} "the supported health check protocols are
     * HTTP and HTTPS". A protocol outside them is refused naming the ones the target group takes, as AWS refuses a
     * TCP check of an HTTP target group: "Health check protocol 'TCP' must be one of 'HTTP, HTTPS'".
     */
    private static void validateHealthCheckProtocol(String healthCheckProtocol, String protocol, String targetType) {
        if (healthCheckProtocol == null) {
            return;
        }
        List<String> supported = isHttpProtocol(protocol) || "alb".equals(targetType)
                ? List.of("HTTP", "HTTPS") : List.of("HTTP", "HTTPS", "TCP");
        if (!supported.contains(healthCheckProtocol)) {
            throw new AwsException("ValidationError", "Health check protocol '" + healthCheckProtocol
                    + "' must be one of '" + String.join(", ", supported) + "'", 400);
        }
    }

    /**
     * {@code HealthCheckPath} and {@code Matcher} are "[HTTP/HTTPS health checks]" members, so a TCP check, which
     * only opens a connection, carries neither. {@code protocol} is the protocol of the check the request leaves.
     */
    private static void validateLayer7Members(String protocol, String healthCheckPath, String matcher) {
        if (isHttpProtocol(protocol)) {
            return;
        }
        if (healthCheckPath != null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check paths are not supported for " + protocol + " health checks", 400);
        }
        if (matcher != null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check matchers are not supported for " + protocol + " health checks", 400);
        }
    }

    /** Whether {@code protocol} is HTTP or HTTPS, the protocols whose health checks have a path and a matcher. */
    static boolean isHttpProtocol(String protocol) {
        return "HTTP".equals(protocol) || "HTTPS".equals(protocol);
    }

    private static void validateHealthCheckEnabled(String targetType, Boolean enabled) {
        if (Boolean.FALSE.equals(enabled) && !"lambda".equals(targetType)) {
            throw new AwsException("InvalidConfigurationRequest",
                    "Health check enabled must be true for target groups with target type '" + targetType + "'", 400);
        }
    }

    private static void validateHealthCheckTimeout(Integer timeout) {
        validateMemberRange(timeout, "healthCheckTimeoutSeconds", 2, 120);
    }

    private static void validateHealthCheckInterval(Integer interval) {
        validateMemberRange(interval, "healthCheckIntervalSeconds", 5, 300);
    }

    static void validateMemberRange(Integer value, String member, int min, int max) {
        if (value != null && (value < min || value > max)) {
            String constraint = value < min ? "greater than or equal to " + min : "less than or equal to " + max;
            throw new AwsException("ValidationError", "1 validation error detected: Value '" + value
                    + "' at '" + member + "' failed to satisfy constraint: Member must have value " + constraint, 400);
        }
    }

    public Map<String, String> describeTargetGroupAttributes(String region, String arn) {
        return effectiveAttributes(requireTargetGroup(region, arn));
    }

    public void modifyTargetGroupAttributes(String region, String arn, Map<String, String> newAttrs) {
        TargetGroup tg = requireTargetGroup(region, arn);
        requireBooleanAttribute(newAttrs, ElbV2DataPlane.LAMBDA_MULTI_VALUE_HEADERS_ATTRIBUTE);
        requireBooleanAttribute(newAttrs, ElbV2DefaultAttributes.CONNECTION_TERMINATION);
        requireDeregistrationDelay(newAttrs);
        putTargetGroupAttributes(region, tg, newAttrs);
    }

    /**
     * Puts back target group attributes a failed CloudFormation update had changed, including a value an earlier
     * version stored that {@link #modifyTargetGroupAttributes} now refuses.
     */
    public void restoreTargetGroupAttributes(String region, String arn, Map<String, String> attributes) {
        putTargetGroupAttributes(region, requireTargetGroup(region, arn), attributes);
    }

    private void putTargetGroupAttributes(String region, TargetGroup tg, Map<String, String> newAttrs) {
        synchronized (tg) {
            // Published as a new map: a request on a listener reads the attributes without this lock.
            Map<String, String> updated = new LinkedHashMap<>(tg.getAttributes());
            updated.putAll(newAttrs);
            tg.setAttributes(updated);
            persistRegion(targetGroups, region);
        }
    }

    /** Refuses a {@code deregistration_delay.timeout_seconds} that is not a whole number of seconds from 0 to 3600. */
    private static void requireDeregistrationDelay(Map<String, String> attributes) {
        String value = attributes.get(ElbV2DefaultAttributes.DEREGISTRATION_DELAY);
        if (value == null) {
            return;
        }
        boolean valid = !value.isEmpty() && value.chars().allMatch(c -> c >= '0' && c <= '9');
        if (valid) {
            try {
                valid = Long.parseLong(value) <= MAX_DEREGISTRATION_DELAY_SECONDS;
            } catch (NumberFormatException e) {
                valid = false;
            }
        }
        if (!valid) {
            throw new AwsException("ValidationError",
                    "The value of '" + ElbV2DefaultAttributes.DEREGISTRATION_DELAY
                            + "' must be a whole number of seconds between 0 and 3600, but was '" + value + "'", 400);
        }
    }

    // ── Listeners ─────────────────────────────────────────────────────────────

    public Listener createListener(String region, String lbArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy,
                                    Map<String, String> initialTags) {
        validatePort(port, "port");
        requireOneDefaultCertificate(certificates);
        requireGatewayListenerSettings(requireLoadBalancer(region, lbArn), protocol, port);
        requireForwardTargetGroups(region, defaultActions);
        requireListenerProtocolVersion(region, protocol, defaultActions);

        Map<String, Listener> regionListeners = listeners.computeIfAbsent(region, k -> new ConcurrentHashMap<>());

        // check duplicate port on same LB
        boolean portExists = regionListeners.values().stream()
                .filter(l -> l.getLoadBalancerArn().equals(lbArn))
                .anyMatch(l -> Objects.equals(l.getPort(), port));
        if (portExists) {
            throw new AwsException("DuplicateListener",
                    "A listener already exists on port " + port + " for this load balancer.", 400);
        }

        // Fail fast, then again under the guard the listener is published inside: this one keeps
        // the error precedence, and only the one holding the lock is atomic with the write.
        requireListenerCertificates(region, protocol, certificates);

        LoadBalancer lb = requireLoadBalancer(region, lbArn);
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String lbId = arnId(lbArn);
        String listenerId = randomHex16();
        String listenerArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), "listener/" + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId).toString();

        Listener listener = new Listener();
        listener.setListenerArn(listenerArn);
        listener.setLoadBalancerArn(lbArn);
        listener.setPort(port);
        listener.setProtocol(protocol != null ? protocol : ("gateway".equals(lbType) ? "GENEVE" : "HTTP"));
        listener.setSslPolicy(sslPolicy == null && servesCertificates(listener.getProtocol())
                ? DEFAULT_SSL_POLICY : sslPolicy);
        listener.setDefaultCertificate(defaultCertificateOf(certificates));
        listener.setDefaultActions(defaultActions != null ? new ArrayList<>(defaultActions) : new ArrayList<>());
        listener.setAlpnPolicy(alpnPolicy != null ? new ArrayList<>(alpnPolicy) : new ArrayList<>());

        Rule defaultRule = buildDefaultRule(region, listenerArn, lb, lbId, listenerId, defaultActions);
        while (true) {
            requireListenerCertificates(region, protocol, certificates);
            requireCompatibleListenerProtocol(listenerArn, port, listener.getProtocol());
            boolean applied = publishListener(listener, region, port, () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    requireAvailableListenerPort(regionListeners, lbArn, listenerArn, port);
                    linkForwardTargetGroups(region, defaultActions, lbArn);
                    regionListeners.put(listenerArn, listener);
                    listeners.put(region, regionListeners);
                    lbToListeners.computeIfAbsent(lbArn, ignored -> new CopyOnWriteArrayList<>()).add(listenerArn);
                    Map<String, Rule> regionRules = rules.computeIfAbsent(region, ignored -> new ConcurrentHashMap<>());
                    regionRules.put(defaultRule.getRuleArn(), defaultRule);
                    rules.put(region, regionRules);
                    listenerToRules.computeIfAbsent(listenerArn, ignored -> new CopyOnWriteArrayList<>())
                            .add(defaultRule.getRuleArn());
                    if (!initialTags.isEmpty()) {
                        tags.put(listenerArn, new LinkedHashMap<>(initialTags));
                    }
                    return true;
                }
            }, operation -> supplyCertificatesHeld(certificates, () -> {
                requireListenerCertificates(region, protocol, certificates);
                return operation.get();
            }));
            if (applied) {
                break;
            }
        }
        serveNodes(region, lbArn, Set.of());
        return listener;
    }

    public List<Listener> describeListeners(String region, String lbArn, List<String> listenerArns) {
        Map<String, Listener> regionListeners = listeners.getOrDefault(region, Map.of());
        List<Listener> result = new ArrayList<>(regionListeners.values());

        if (lbArn != null && !lbArn.isEmpty()) {
            requireLoadBalancer(region, lbArn);
            result = result.stream()
                    .filter(l -> l.getLoadBalancerArn().equals(lbArn))
                    .collect(Collectors.toList());
        }
        if (listenerArns != null && !listenerArns.isEmpty()) {
            Set<String> arnSet = new HashSet<>(listenerArns);
            for (String arn : arnSet) {
                requireListener(region, arn);
            }
            result = result.stream().filter(l -> arnSet.contains(l.getListenerArn())).collect(Collectors.toList());
        }
        return result;
    }

    public Map<String, String> describeListenerAttributes(String region, String arn) {
        Listener listener = requireListener(region, arn);
        return new LinkedHashMap<>(listener.getAttributes());
    }

    public void modifyListenerAttributes(String region, String arn, Map<String, String> newAttrs) {
        Listener listener = requireListener(region, arn);
        validateListenerAttributes(newAttrs);
        listener.getAttributes().putAll(newAttrs);
        persistRegion(listeners, region);
    }

    private void validateListenerAttributes(Map<String, String> newAttrs) {
        if (newAttrs == null) {
            return;
        }
        for (Map.Entry<String, String> entry : newAttrs.entrySet()) {
            if (ElbV2DataPlane.TCP_IDLE_TIMEOUT_ATTRIBUTE.equals(entry.getKey())) {
                String value = entry.getValue();
                long seconds = -1;
                try {
                    seconds = Long.parseLong(value != null ? value.trim() : "");
                } catch (NumberFormatException ignored) {
                    // Handled by range check below
                }
                if (seconds < ElbV2DataPlane.MIN_TCP_IDLE_TIMEOUT_SECONDS
                        || seconds > ElbV2DataPlane.MAX_TCP_IDLE_TIMEOUT_SECONDS) {
                    throw new AwsException("InvalidConfigurationRequest",
                            "The attribute 'tcp.idle_timeout.seconds' must be between 60 and 6000", 400);
                }
            }
        }
    }

    public void deleteListener(String region, String listenerArn) {
        while (true) {
            Map<String, Listener> regionListeners = listeners.get(region);
            Listener listener = regionListeners == null ? null : regionListeners.get(listenerArn);
            if (listener == null) {
                return;
            }
            ListenerState expected = listenerState(listener);
            LoadBalancer lb = loadBalancerOf(region, listener);
            BooleanSupplier removal = () -> {
                if (!isCurrentListener(region, expected)) {
                    return false;
                }
                regionListeners.remove(listenerArn, listener);
                removeFromIndex(lbToListeners, listener.getLoadBalancerArn(), listenerArn);
                Map<String, Rule> regionRules = rules.computeIfAbsent(region, ignored -> new ConcurrentHashMap<>());
                List<String> ruleArns = listenerToRules.remove(listenerArn);
                if (ruleArns != null) {
                    ruleArns.forEach(regionRules::remove);
                }
                listeners.put(region, regionListeners);
                rules.put(region, regionRules);
                tags.remove(listenerArn);
                unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                return true;
            };
            boolean removed = dataPlane.removeListener(listenerArn, expected.port(),
                    () -> underLoadBalancerLock(lb, removal::getAsBoolean));
            if (removed) {
                serveNodes(region, listener.getLoadBalancerArn(), Set.of());
                return;
            }
        }
    }

    public Listener modifyListener(String region, String listenerArn, String protocol, Integer port,
                                    String sslPolicy, List<String> certificates,
                                    List<Action> defaultActions, List<String> alpnPolicy) {
        validatePort(port, "port");
        requireOneDefaultCertificate(certificates);
        requireListener(region, listenerArn);
        requireForwardTargetGroups(region, defaultActions);
        while (true) {
            Listener initial = requireListener(region, listenerArn);
            LoadBalancer initialLb = requireLoadBalancer(region, initial.getLoadBalancerArn());
            requireGatewayListenerSettings(initialLb, protocol, port);
            ListenerState initialState = listenerState(initial, initialLb);
            requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()), initial.getLoadBalancerArn(),
                    listenerArn, port != null ? port : initialState.port());
            if (validateExistingListener(region, initialState, initialLb, () -> {
                requireListenerProtocolTransition(initialState.protocol(), protocol, sslPolicy, certificates);
                requireListenerCertificates(region, protocol != null ? protocol : initialState.protocol(),
                        certificates != null ? certificates : initialState.certificates());
            })) {
                break;
            }
        }
        while (true) {
            Listener listener = requireListener(region, listenerArn);
            LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
            ListenerState expected = listenerState(listener, lb);
            Listener prospective = prospectiveListener(expected, protocol, port,
                    defaultCertificateOf(certificates), null);
            boolean clearSecuritySettings = clearsSecuritySettings(expected.protocol(), protocol);
            requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()), listener.getLoadBalancerArn(),
                    listenerArn, prospective.getPort());
            if (!validateExistingListener(region, expected, lb, () -> {
                requireListenerProtocolTransition(expected.protocol(), protocol, sslPolicy, certificates);
                requireListenerCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                requireCompatibleListenerProtocol(listenerArn, prospective.getPort(), prospective.getProtocol());
            })) {
                continue;
            }
            BooleanSupplier publication = () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    if (!isCurrentListener(region, expected)) {
                        return false;
                    }
                    requireAvailableListenerPort(listeners.getOrDefault(region, Map.of()),
                            listener.getLoadBalancerArn(), listenerArn, prospective.getPort());
                    if (certificates != null || clearSecuritySettings) {
                        // A default the certificate list holds as well is not counted while it is
                        // the default, so replacing it starts counting it and the ceiling has to be
                        // asked about, which is why this operation models TooManyCertificates too.
                        requireCertificateQuota(region, expected, prospective.getDefaultCertificate(),
                                prospective.getCertificateList());
                    }
                    requireListenerProtocolVersions(region, listener, protocol, defaultActions);
                    linkForwardTargetGroups(region, defaultActions, listener.getLoadBalancerArn());
                    if (port != null) {
                        listener.setPort(port);
                    }
                    if (protocol != null) {
                        listener.setProtocol(protocol);
                    }
                    if (clearSecuritySettings) {
                        listener.setSslPolicy(null);
                    } else if (sslPolicy != null) {
                        listener.setSslPolicy(sslPolicy);
                    }
                    if (certificates != null || clearSecuritySettings) {
                        listener.setDefaultCertificate(prospective.getDefaultCertificate());
                        listener.setCertificateList(new ArrayList<>(prospective.getCertificateList()));
                    }
                    if (alpnPolicy != null) {
                        listener.setAlpnPolicy(new ArrayList<>(alpnPolicy));
                    }
                    if (defaultActions != null) {
                        listener.setDefaultActions(new ArrayList<>(defaultActions));
                        listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                                .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                                .filter(rule -> rule != null && rule.isDefault())
                                .forEach(rule -> rule.setActions(new ArrayList<>(defaultActions)));
                        unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                    }
                    persistRegion(listeners, region);
                    persistRegion(rules, region);
                    return true;
                }
            };
            boolean restart = port != null || protocol != null || certificates != null;
            boolean applied = restart
                    ? publishExistingListener(prospective, region, expected, lb,
                            () -> requireCertificates(region, prospective.getProtocol(),
                                    certificates != null ? certificates : prospective.servedCertificates()), publication)
                    : supplyCertificatesHeld(prospective.servedCertificates(), () -> {
                        synchronized (lb) {
                            if (!isCurrentListener(region, expected)) {
                                return false;
                            }
                        }
                        requireCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        requirePublishedCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        return dataPlane.updateListener(expected.port(), publication);
                    });
            if (applied) {
                break;
            }
        }
        if (defaultActions != null) {
            dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        }
        Listener modified = requireListener(region, listenerArn);
        if (port != null || protocol != null || (certificates != null && "TLS".equalsIgnoreCase(modified.getProtocol()))) {
            serveNodes(region, modified.getLoadBalancerArn(), Set.of());
        }
        return modified;
    }

    // ── Rules ─────────────────────────────────────────────────────────────────

    public Rule createRule(String region, String listenerArn, List<RuleCondition> conditions,
                            int priority, List<Action> actions, Map<String, String> initialTags) {
        Listener listener = requireListener(region, listenerArn);
        if (priority < 1 || priority > 50000) {
            throw new AwsException("ValidationError", "Priority must be between 1 and 50000.", 400);
        }
        requireForwardTargetGroups(region, actions);

        Map<String, Rule> regionRules = rules.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        List<String> existingRuleArns = listenerToRules.getOrDefault(listenerArn, List.of());
        String priorityStr = String.valueOf(priority);
        boolean priorityTaken = existingRuleArns.stream()
                .map(regionRules::get)
                .filter(Objects::nonNull)
                .anyMatch(r -> priorityStr.equals(r.getPriority()));
        if (priorityTaken) {
            throw new AwsException("PriorityInUse",
                    "The specified priority is already in use.", 400);
        }

        LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String lbId = arnId(listener.getLoadBalancerArn());
        String listenerId = arnId(listenerArn);
        String ruleId = randomHex16();
        String ruleArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), "listener-rule/" + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId + "/" + ruleId).toString();

        Rule rule = new Rule();
        rule.setRuleArn(ruleArn);
        rule.setListenerArn(listenerArn);
        rule.setPriority(priorityStr);
        rule.setConditions(conditions != null ? new ArrayList<>(conditions) : new ArrayList<>());
        rule.setActions(actions != null ? new ArrayList<>(actions) : new ArrayList<>());
        rule.setDefault(false);

        synchronized (lb) {
            requireListenerProtocolVersion(region, listener.getProtocol(), rule.getActions());
            linkForwardTargetGroups(region, rule.getActions(), listener.getLoadBalancerArn());
            regionRules.put(ruleArn, rule);
            rules.put(region, regionRules);
            listenerToRules.computeIfAbsent(listenerArn, k -> new CopyOnWriteArrayList<>()).add(ruleArn);
        }

        if (!initialTags.isEmpty()) {
            tags.put(ruleArn, new LinkedHashMap<>(initialTags));
        }
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        return rule;
    }

    public List<Rule> describeRules(String region, String listenerArn, List<String> ruleArns) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());

        if (ruleArns != null && !ruleArns.isEmpty()) {
            return ruleArns.stream()
                    .map(arn -> requireRule(region, arn))
                    .collect(Collectors.toList());
        }
        if (listenerArn != null && !listenerArn.isEmpty()) {
            return listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                    .map(regionRules::get)
                    .filter(Objects::nonNull)
                    .sorted(Comparator.comparing(r -> prioritySortKey(r.getPriority())))
                    .collect(Collectors.toList());
        }
        return new ArrayList<>(regionRules.values());
    }

    public void deleteRule(String region, String ruleArn) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());
        Rule rule = regionRules.get(ruleArn);
        if (rule == null) {
            return;
        }
        if (rule.isDefault()) {
            throw new AwsException("OperationNotPermitted",
                    "The default rule for a listener cannot be deleted.", 400);
        }
        String listenerArn = rule.getListenerArn();
        Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
        underLoadBalancerLock(loadBalancerOf(region, listener), () -> {
            regionRules.remove(ruleArn);
            rules.put(region, regionRules);
            removeFromIndex(listenerToRules, listenerArn, ruleArn);
            tags.remove(ruleArn);
            if (listener != null) {
                unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
            }
            return rule;
        });
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
    }

    public Rule modifyRule(String region, String ruleArn, List<RuleCondition> conditions, List<Action> actions) {
        Rule rule = requireRule(region, ruleArn);
        requireForwardTargetGroups(region, actions);
        String listenerArn = rule.getListenerArn();
        Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
        underLoadBalancerLock(loadBalancerOf(region, listener), () -> {
            if (listener != null) {
                requireListenerProtocolVersion(region, listener.getProtocol(), actions);
                linkForwardTargetGroups(region, actions, listener.getLoadBalancerArn());
            }
            if (conditions != null) {
                rule.setConditions(new ArrayList<>(conditions));
            }
            if (actions != null) {
                rule.setActions(new ArrayList<>(actions));
                if (listener != null) {
                    // As for ModifyListener's default actions, a target group nothing routes to any more can be deleted.
                    unlinkUnreferencedTargetGroups(region, listener.getLoadBalancerArn());
                }
            }
            persistRegion(rules, region);
            return rule;
        });
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
        return rule;
    }

    /** The load balancer {@code listener} belongs to; null when the listener or its load balancer is gone. */
    private LoadBalancer loadBalancerOf(String region, Listener listener) {
        return listener == null ? null : loadBalancers.getOrDefault(region, Map.of()).get(listener.getLoadBalancerArn());
    }

    /**
     * Runs {@code change} holding {@code lb}'s monitor, as every change to the actions of the load balancer's
     * listeners and rules does, so that unlinking the target groups nothing routes to any more sees each rule as
     * the other changes left it; unlocked when there is no load balancer, as for a listener whose one is gone.
     */
    private <T> T underLoadBalancerLock(LoadBalancer lb, Supplier<T> change) {
        if (lb == null) {
            return change.get();
        }
        synchronized (lb) {
            return change.get();
        }
    }

    public void setRulePriorities(String region, Map<String, Integer> arnToPriority) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());

        // validate all rules exist and are not default before touching anything
        for (Map.Entry<String, Integer> e : arnToPriority.entrySet()) {
            Rule rule = regionRules.get(e.getKey());
            if (rule == null) {
                throw new AwsException("RuleNotFound", "Rule not found: " + e.getKey(), 400);
            }
            if (rule.isDefault()) {
                throw new AwsException("OperationNotPermitted", "Cannot change priority of the default rule.", 400);
            }
            int p = e.getValue();
            if (p < 1 || p > 50000) {
                throw new AwsException("ValidationError", "Priority must be between 1 and 50000.", 400);
            }
        }

        // priorities are unique per listener, so collisions are only checked among rules of the same listener
        Map<String, Set<Integer>> newPrioritiesByListener = new HashMap<>();
        for (Map.Entry<String, Integer> e : arnToPriority.entrySet()) {
            String listenerArn = regionRules.get(e.getKey()).getListenerArn();
            if (!newPrioritiesByListener.computeIfAbsent(listenerArn, k -> new HashSet<>()).add(e.getValue())) {
                throw new AwsException("PriorityInUse",
                        "Priority " + e.getValue() + " is already in use.", 400);
            }
        }
        // iterate the concurrent region map, not the listener index lists, which CreateRule/DeleteRule mutate
        for (Rule existing : regionRules.values()) {
            if (existing.isDefault() || arnToPriority.containsKey(existing.getRuleArn())) {
                continue;
            }
            Set<Integer> newPriorities = newPrioritiesByListener.get(existing.getListenerArn());
            if (newPriorities == null) {
                continue;
            }
            int existingPriority = Integer.parseInt(existing.getPriority());
            if (newPriorities.contains(existingPriority)) {
                throw new AwsException("PriorityInUse",
                        "Priority " + existingPriority + " is already in use.", 400);
            }
        }

        // commit
        arnToPriority.forEach((arn, priority) -> regionRules.get(arn).setPriority(String.valueOf(priority)));
        rules.put(region, regionRules);

        Set<String> affectedListeners = arnToPriority.keySet().stream()
                .map(arn -> regionRules.get(arn).getListenerArn())
                .collect(Collectors.toSet());
        affectedListeners.forEach(la -> dataPlane.recompileRules(la, () -> getListenerRules(region, la)));
    }

    // ── Targets ───────────────────────────────────────────────────────────────

    /** Gives the group a new list of its registrations and {@code targets}, one target call at a time per group. */
    public void registerTargets(String region, String tgArn, List<TargetDescription> targets) {
        validateTargetPorts(targets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, targets);
        if (!"lambda".equals(tg.getTargetType())) {
            for (TargetDescription t : targets) {
                requireNotMetadataAddress(t.getId());
            }
        }
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> draining = new ArrayList<>(tg.getDrainingTargets());
            for (TargetDescription t : targets) {
                if (!"lambda".equals(tg.getTargetType()) && t.getPort() == null && tg.getPort() != null) {
                    t.setPort(tg.getPort());
                }
                // replace if same id+port already registered; a draining target is registered again
                registered.removeIf(e -> ElbV2HealthChecker.sameTarget(e, t, tg));
                draining.removeIf(d -> ElbV2HealthChecker.sameTarget(d.getTarget(), t, tg));
                registered.add(t);
            }
            tg.setTargets(registered);
            tg.setDrainingTargets(draining);
            persistRegion(targetGroups, region);
            healthChecker.addTargets(tgArn, targets, tg);
        }
    }

    private static void requireNotMetadataAddress(String targetId) {
        if (!ElbV2TargetResolver.isIpLiteral(targetId)) {
            return;
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(targetId), targetId);
        } catch (IOException e) {
            throw new AwsException("InvalidTarget",
                    "The IP address '" + targetId + "' is not a valid target", 400);
        }
    }

    /**
     * Deregisters {@code targets}. Each registered one drains for the group's
     * {@code deregistration_delay.timeout_seconds}: it gets no new requests and reports {@code draining}, and once the
     * delay runs out it leaves the group and what is still open to it is closed (see {@link #endDrains}). With no
     * delay, as for a Lambda target, it leaves at once. A target that is draining already, or not registered, is
     * left as it is.
     */
    public void deregisterTargets(String region, String tgArn, List<TargetDescription> targets) {
        validateTargetPorts(targets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, targets);
        Duration delay = drains == null ? Duration.ZERO : deregistrationDelay(tg);
        Instant until = delay.isZero() ? null : drains.now().plus(delay);
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        boolean draining = false;
        synchronized (tg) {
            List<TargetDescription> registered = new ArrayList<>(tg.getTargets());
            List<DrainingTarget> drainingTargets = new ArrayList<>(tg.getDrainingTargets());
            List<TargetDescription> immediate = new ArrayList<>();
            for (TargetDescription t : targets) {
                List<TargetDescription> deregistered = registered.stream()
                        .filter(e -> ElbV2HealthChecker.sameTarget(e, t, tg))
                        .toList();
                registered.removeAll(deregistered);
                for (TargetDescription target : deregistered) {
                    if (until == null) {
                        immediate.add(target);
                    } else {
                        drainingTargets.add(new DrainingTarget(target, until));
                        draining = true;
                    }
                }
            }
            tg.setTargets(registered);
            tg.setDrainingTargets(drainingTargets);
            for (TargetDescription target : immediate) {
                cut.addAll(connectionsToClose(tgArn, target, tg));
            }
            persistRegion(targetGroups, region);
            healthChecker.removeTargets(tgArn, targets, tg);
        }
        cut.forEach(ElbV2TargetDrains.Connection::close);
        if (draining) {
            scheduleEndDrains(region, tgArn, until);
        }
    }

    /**
     * How long a target deregistered from the target group {@code tgArn} drains, which is how long ECS waits before it
     * stops a task whose target it deregistered.
     */
    public Duration deregistrationDelay(String region, String tgArn) {
        return deregistrationDelay(requireTargetGroup(region, tgArn));
    }

    /**
     * How long a target deregistered from {@code tg} drains: its {@code deregistration_delay.timeout_seconds}, within
     * the 0 to 3600 seconds AWS takes. A Lambda target group has no such attribute and drains nothing, and a value
     * that is not a whole number of seconds drains nothing either.
     */
    private Duration deregistrationDelay(TargetGroup tg) {
        if ("lambda".equals(tg.getTargetType())) {
            return Duration.ZERO;
        }
        String delay = effectiveAttributes(tg).get(ElbV2DefaultAttributes.DEREGISTRATION_DELAY);
        if (delay == null) {
            return Duration.ZERO;
        }
        try {
            return Duration.ofSeconds(Math.clamp(Long.parseLong(delay.trim()), 0, MAX_DEREGISTRATION_DELAY_SECONDS));
        } catch (NumberFormatException e) {
            LOG.warnv("Target group {0} has deregistration delay {1}, not a number of seconds: its targets leave at once",
                    tg.getTargetGroupArn(), delay);
            return Duration.ZERO;
        }
    }

    /**
     * Ends the drains in {@code tgArn} whose delay has run out: those targets leave the group, and what the load
     * balancer still has open to them is closed. Runs when a delay runs out, in the target group's account.
     */
    void endDrains(String region, String tgArn) {
        TargetGroup tg = getTargetGroup(region, tgArn);
        if (tg == null) {
            return;
        }
        Instant now = drains.now();
        List<ElbV2TargetDrains.Connection> cut = new ArrayList<>();
        synchronized (tg) {
            // A drain stored without its end, as by a damaged file, has ended.
            Map<Boolean, List<DrainingTarget>> ended = tg.getDrainingTargets().stream().collect(
                    Collectors.partitioningBy(target -> target.getUntil() == null || !now.isBefore(target.getUntil())));
            if (ended.get(true).isEmpty()) {
                return;
            }
            ended.get(true).forEach(target -> cut.addAll(connectionsToClose(tgArn, target.getTarget(), tg)));
            tg.setDrainingTargets(new ArrayList<>(ended.get(false)));
        }
        persistRegion(targetGroups, region);
        cut.forEach(ElbV2TargetDrains.Connection::close);
    }

    /**
     * Times again the drains a restart found in {@code tg}. Nothing is open to their targets after a restart, so the
     * targets only wait out what is left of their delay, and a delay that ran out while Floci was stopped ends now.
     */
    private void resumeDrains(String region, TargetGroup tg) {
        Instant now = drains.now();
        List<Instant> ends;
        synchronized (tg) {
            ends = tg.getDrainingTargets().stream()
                    .map(target -> target.getUntil() == null ? now : target.getUntil())
                    .distinct()
                    .toList();
        }
        String tgArn = tg.getTargetGroupArn();
        for (Instant until : ends) {
            scheduleEndDrains(region, tgArn, until);
        }
    }

    /** Runs {@link #endDrains} for {@code tgArn} once {@code until} comes, in the target group's account. */
    private void scheduleEndDrains(String region, String tgArn, Instant until) {
        drains.at(until, () -> RequestScopes.runAs(AwsArnUtils.parse(tgArn).accountId(),
                () -> endDrains(region, tgArn)));
    }

    /**
     * What the load balancer closes once the delay of {@code target} has run out: what is open to it now, taken while
     * the target group is locked, so a request sent after a RegisterTargets names the target again is not among it.
     * An Application Load Balancer closes it; a Network Load Balancer only with
     * {@code deregistration_delay.connection_termination.enabled}, and otherwise leaves each connection to end by itself.
     */
    private List<ElbV2TargetDrains.Connection> connectionsToClose(String tgArn, TargetDescription target,
                                                                 TargetGroup tg) {
        boolean terminate = ElbV2DefaultAttributes.application(tg) || Boolean.parseBoolean(
                effectiveAttributes(tg).get(ElbV2DefaultAttributes.CONNECTION_TERMINATION));
        return terminate && drains != null ? drains.openTo(tgArn, target, tg) : List.of();
    }

    /** The group's attributes as DescribeTargetGroupAttributes reports them: those set, over AWS's defaults. */
    private static Map<String, String> effectiveAttributes(TargetGroup tg) {
        return ElbV2DefaultAttributes.merge(ElbV2DefaultAttributes.forTargetGroup(tg), tg.getAttributes());
    }

    public List<TargetHealth> describeTargetHealth(String region, String tgArn,
                                                     List<TargetDescription> filterTargets) {
        validateTargetPorts(filterTargets);
        TargetGroup tg = requireTargetGroup(region, tgArn);
        validateLambdaTargetPorts(tg, filterTargets);
        boolean hasFilterTargets = filterTargets != null && !filterTargets.isEmpty();
        List<TargetDescription> registered;
        List<TargetDescription> draining;
        synchronized (tg) {
            registered = List.copyOf(tg.getTargets());
            draining = tg.getDrainingTargets().stream().map(DrainingTarget::getTarget).toList();
        }
        List<TargetDescription> candidates = hasFilterTargets ? filterTargets
                : Stream.concat(registered.stream(), draining.stream()).toList();

        boolean isLambdaTg = "lambda".equals(tg.getTargetType());
        return candidates.stream().map(t -> {
            TargetHealth th = new TargetHealth();
            th.setTarget(t);
            if (isLambdaTg) {
                th.setHealthCheckPort("N/A");
                if (Boolean.FALSE.equals(tg.getHealthCheckEnabled())) {
                    th.setState("unavailable");
                    th.setReason("Target.HealthCheckDisabled");
                    th.setDescription("Health checks are disabled for the target group");
                } else {
                    th.setState("healthy");
                }
                return th;
            }
            int port = ElbV2HealthChecker.effectivePort(t, tg);
            th.setHealthCheckPort(String.valueOf(port));
            if (containsTarget(draining, t, tg)) {
                th.setState("draining");
                th.setReason("Target.DeregistrationInProgress");
                th.setDescription("Target deregistration is in progress");
                return th;
            }
            if (hasFilterTargets && !containsTarget(registered, t, tg)) {
                th.setState("unused");
                th.setReason("Target.NotRegistered");
                th.setDescription("Target is not registered to the target group");
                return th;
            }
            ElbV2HealthChecker.TargetHealthStatus health = healthChecker.getHealth(tgArn, t.getId(), port);
            th.setState(health.state());
            th.setReason(health.reason());
            th.setDescription(health.description());
            return th;
        }).collect(Collectors.toList());
    }

    private static boolean containsTarget(List<TargetDescription> targets, TargetDescription candidate,
                                          TargetGroup targetGroup) {
        return targets.stream().anyMatch(target -> ElbV2HealthChecker.sameTarget(target, candidate, targetGroup));
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /**
     * Gives each resource a new map holding its tags and {@code newTags}. Tag calls run one at a time, so two of them
     * never lose one's tags, and a lookup reads one whole set.
     */
    public synchronized void addTags(List<String> resourceArns, Map<String, String> newTags) {
        for (String arn : resourceArns) {
            Map<String, String> merged = new LinkedHashMap<>(tags.getOrDefault(arn, Map.of()));
            merged.putAll(newTags);
            tags.put(arn, merged);
        }
    }

    /** Gives each resource holding tags a new map without {@code tagKeys}, one tag call at a time. */
    public synchronized void removeTags(List<String> resourceArns, List<String> tagKeys) {
        for (String arn : resourceArns) {
            Map<String, String> resourceTags = tags.get(arn);
            if (resourceTags != null) {
                Map<String, String> remaining = new LinkedHashMap<>(resourceTags);
                tagKeys.forEach(remaining::remove);
                tags.put(arn, remaining);
            }
        }
    }

    /**
     * The tags of the load balancer, target group, listener or rule whose ARN is {@code arn}, in {@code account}, read
     * in place under the ARN they are kept under, for IAM's lookup of stored tags. A resource's tags go with it when it
     * is deleted, so a deleted resource's ARN reads none.
     */
    public Map<String, String> tagsInAccount(String account, String arn) {
        if (tagStore == null) {
            return tags.getOrDefault(arn, Map.of());
        }
        return AccountAwareStorageBackend.readInAccount(tagStore, account, arn).orElse(Map.of());
    }

    public Map<String, Map<String, String>> describeTags(List<String> resourceArns) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String arn : resourceArns) {
            result.put(arn, tags.getOrDefault(arn, Map.of()));
        }
        return result;
    }

    // ── Listener Certificates ─────────────────────────────────────────────────

    @Override
    public List<Reference> serverCertificateReferences() {
        List<Reference> references = new ArrayList<>();
        for (Map<String, Listener> regionListeners : listeners.values()) {
            for (Listener listener : regionListeners.values()) {
                for (String certificate : listener.servedCertificates()) {
                    references.add(new Reference(certificate, "listener " + listener.getListenerArn()));
                }
            }
        }
        return references;
    }

    /**
     * The certificate list as the add leaves it, which is what the operation answers with: "the
     * certificates in the certificate list", rather than the certificates the call named.
     *
     * <p>The reference's member says one certificate per call, and the Application Load Balancers
     * guide adds three in one call of its own, so a list is taken.
     */
    public List<String> addListenerCertificates(String region, String listenerArn, List<String> certArns) {
        Listener initial = requireListener(region, listenerArn);
        requireCertificates(region, initial.getProtocol(), certArns);
        return changeListenerCertificates(region, listenerArn, certArns, false);
    }

    public void removeListenerCertificates(String region, String listenerArn, List<String> certArns) {
        changeListenerCertificates(region, listenerArn, certArns, true);
    }

    private List<String> changeListenerCertificates(String region, String listenerArn,
                                                    List<String> requested, boolean remove) {
        while (true) {
            Listener listener = requireListener(region, listenerArn);
            LoadBalancer lb = requireLoadBalancer(region, listener.getLoadBalancerArn());
            ListenerState expected = listenerState(listener, lb);
            List<String> certificates = new ArrayList<>(expected.certificateList());
            boolean namesTheDefault = remove && expected.defaultCertificate() != null
                    && requested.contains(expected.defaultCertificate());
            if (remove) {
                if (servesCertificates(expected.protocol()) && namesTheDefault) {
                    throw new AwsException("OperationNotPermitted",
                            "The default listener certificate cannot be removed.", 400);
                }
                certificates.removeAll(requested);
            } else {
                if (!validateExistingListener(region, expected, lb,
                        () -> requireCertificates(region, expected.protocol(), requested))) {
                    continue;
                }
                for (String arn : requested) {
                    if (!certificates.contains(arn)) {
                        certificates.add(arn);
                    }
                }
                requireCertificateQuota(region, expected, certificates);
            }
            Listener prospective = prospectiveListener(expected, null, null, null, certificates);
            if (namesTheDefault) {
                prospective.setDefaultCertificate(null);
            }
            if (publishExistingListener(prospective, region, expected, lb, () -> {
                if (!remove) {
                    requireCertificates(region, expected.protocol(), requested);
                    requireCertificateQuota(region, expected, certificates);
                }
            }, () -> {
                synchronized (lb) {
                    requireCanonicalLoadBalancer(region, lb);
                    if (!isCurrentListener(region, expected)) {
                        return false;
                    }
                    if (!remove) {
                        // The ceiling belongs to the load balancer rather than to the listener, so
                        // it is counted here as well, under the lock every certificate write takes:
                        // two adds on sibling listeners would otherwise each count the other's list
                        // as it was before the other wrote and pass the ceiling together.
                        requireCertificateQuota(region, expected, certificates);
                    }
                    listener.setCertificateList(certificates);
                    if (namesTheDefault) {
                        // Only a listener of a protocol the member does not describe reaches here,
                        // the throw above refusing the removal otherwise, and it keeps the
                        // behaviour this service had before the default was held apart.
                        listener.setDefaultCertificate(null);
                    }
                    persistRegion(listeners, region);
                    return true;
                }
            })) {
                return certificates;
            }
        }
    }

    /**
     * The quota the reference publishes is per load balancer and excludes the default certificates,
     * so a listener's own default is not counted where its certificate list holds it as well, and
     * the listeners of one load balancer share the ceiling. The default the count is taken against
     * is the one the write leaves behind rather than the one the listener holds now, since
     * replacing a default the certificate list also holds starts counting it. The number in hand is
     * the Application Load Balancer one; a TLS listener on a Network Load Balancer is held to the
     * same ceiling, which is Floci's reading rather than a sentence of its own.
     */
    private void requireCertificateQuota(String region, ListenerState expected, List<String> certificateList) {
        requireCertificateQuota(region, expected, expected.defaultCertificate(), certificateList);
    }

    private void requireCertificateQuota(String region, ListenerState expected, String defaultCertificate,
                                         List<String> certificateList) {
        String loadBalancerArn = expected.listener().getLoadBalancerArn();
        String listenerArn = expected.listener().getListenerArn();
        int held = countedCertificates(defaultCertificate, certificateList);
        for (Listener other : listeners.getOrDefault(region, Map.of()).values()) {
            if (loadBalancerArn.equals(other.getLoadBalancerArn())
                    && !listenerArn.equals(other.getListenerArn())) {
                held += countedCertificates(other.getDefaultCertificate(), other.getCertificateList());
            }
        }
        if (held > CERTIFICATES_PER_LOAD_BALANCER) {
            throw new AwsException("TooManyCertificates",
                    "You've reached the limit on the number of certificates per load balancer.", 400);
        }
    }

    private static int countedCertificates(String defaultCertificate, List<String> certificateList) {
        return (int) certificateList.stream().filter(arn -> !arn.equals(defaultCertificate)).count();
    }

    /**
     * The default certificate and then the certificate list, a default the list holds as well
     * named twice, "once with IsDefault set to true and once with IsDefault set to false".
     */
    public List<ListenerCertificate> describeListenerCertificates(String region, String listenerArn) {
        Listener listener = requireListener(region, listenerArn);
        List<ListenerCertificate> certificates = new ArrayList<>();
        if (listener.getDefaultCertificate() != null) {
            certificates.add(new ListenerCertificate(listener.getDefaultCertificate(), true));
        }
        for (String certificate : listener.getCertificateList()) {
            certificates.add(new ListenerCertificate(certificate, false));
        }
        return certificates;
    }

    /** A certificate {@code DescribeListenerCertificates} names, and the part it plays. */
    public record ListenerCertificate(String certificateArn, boolean isDefault) {}

    /**
     * The member both create and modify read as the listener's default certificate, where the
     * reference says "You must provide exactly one certificate." No source gives the code a longer
     * list is answered with, so it is the {@code ValidationError} this service answers a request
     * shape with, which is Floci's reading.
     */
    private static void requireOneDefaultCertificate(List<String> certificates) {
        if (certificates != null && certificates.size() > 1) {
            throw new AwsException("ValidationError",
                    ONE_CERTIFICATE_REQUIRED, 400);
        }
    }

    private static String defaultCertificateOf(List<String> certificates) {
        return certificates == null || certificates.isEmpty() ? null : certificates.getFirst();
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private record ListenerState(Listener listener, Integer port, String protocol,
                                 String defaultCertificate, List<String> certificateList,
                                 List<String> certificates) {}

    private static ListenerState listenerState(Listener listener) {
        return new ListenerState(listener, listener.getPort(), listener.getProtocol(),
                listener.getDefaultCertificate(), new ArrayList<>(listener.getCertificateList()),
                listener.servedCertificates());
    }

    private static ListenerState listenerState(Listener listener, LoadBalancer lb) {
        synchronized (lb) {
            return listenerState(listener);
        }
    }

    private boolean isCurrentListener(String region, ListenerState expected) {
        Listener current = listeners.getOrDefault(region, Map.of()).get(expected.listener().getListenerArn());
        return current == expected.listener() && Objects.equals(current.getPort(), expected.port())
                && Objects.equals(current.getProtocol(), expected.protocol())
                && Objects.equals(current.getDefaultCertificate(), expected.defaultCertificate())
                && current.getCertificateList().equals(expected.certificateList());
    }

    private static Listener prospectiveListener(ListenerState expected, String protocol, Integer port,
                                                String defaultCertificate, List<String> certificateList) {
        Listener prospective = new Listener();
        prospective.setListenerArn(expected.listener().getListenerArn());
        prospective.setLoadBalancerArn(expected.listener().getLoadBalancerArn());
        prospective.setPort(port != null ? port : expected.port());
        prospective.setProtocol(protocol != null ? protocol : expected.protocol());
        if (!clearsSecuritySettings(expected.protocol(), protocol)) {
            prospective.setDefaultCertificate(defaultCertificate != null ? defaultCertificate
                    : expected.defaultCertificate());
            prospective.setCertificateList(new ArrayList<>(certificateList != null ? certificateList
                    : expected.certificateList()));
        }
        return prospective;
    }

    private static boolean clearsSecuritySettings(String currentProtocol, String newProtocol) {
        return ("HTTPS".equalsIgnoreCase(currentProtocol) && "HTTP".equalsIgnoreCase(newProtocol))
                || ("TLS".equalsIgnoreCase(currentProtocol) && "TCP".equalsIgnoreCase(newProtocol));
    }

    private static void requireListenerProtocolTransition(String currentProtocol, String newProtocol,
                                                          String sslPolicy, List<String> certificates) {
        boolean requiresSecuritySettings =
                ("HTTP".equalsIgnoreCase(currentProtocol) && "HTTPS".equalsIgnoreCase(newProtocol))
                || ("TCP".equalsIgnoreCase(currentProtocol) && "TLS".equalsIgnoreCase(newProtocol));
        if (!requiresSecuritySettings) {
            return;
        }
        if (certificates == null || certificates.isEmpty()) {
            throw new AwsException("InvalidConfigurationRequest",
                    "A default certificate is required when changing the listener protocol to " + newProtocol + ".", 400);
        }
        if (sslPolicy == null) {
            throw new AwsException("InvalidConfigurationRequest",
                    "An SSL policy is required when changing the listener protocol to " + newProtocol + ".", 400);
        }
    }

    private void requireCanonicalLoadBalancer(String region, LoadBalancer lb) {
        if (loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb) {
            throw new AwsException("LoadBalancerNotFound", "One or more load balancers not found.", 400);
        }
    }

    private static void requireAvailableListenerPort(Map<String, Listener> regionListeners, String lbArn,
                                                     String listenerArn, Integer port) {
        if (regionListeners.values().stream().anyMatch(listener -> lbArn.equals(listener.getLoadBalancerArn())
                && !listenerArn.equals(listener.getListenerArn()) && Objects.equals(listener.getPort(), port))) {
            throw new AwsException("DuplicateListener",
                    "A listener already exists on port " + port + " for this load balancer.", 400);
        }
    }

    private static void requireGatewayListenerSettings(LoadBalancer loadBalancer, String protocol, Integer port) {
        if (port != null && "gateway".equals(loadBalancer.getType())) {
            throw new AwsException("InvalidConfigurationRequest",
                    "You can't specify a port for a Gateway Load Balancer.", 400);
        }
        if (protocol != null && "gateway".equals(loadBalancer.getType())) {
            throw new AwsException("InvalidConfigurationRequest",
                    "You can't specify a protocol for a Gateway Load Balancer.", 400);
        }
    }

    private void requireCompatibleListenerProtocol(String listenerArn, Integer port, String protocol) {
        if (port == null) {
            return;
        }
        try {
            dataPlane.requireCompatibleListenerProtocol(listenerArn, port, protocol);
        } catch (ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            throw new ListenerProtocolConflict(conflict);
        }
    }

    private boolean publishListener(Listener prospective, String region, Integer previousPort,
                                    BooleanSupplier publication, Function<Supplier<Boolean>, Boolean> admission) {
        try {
            return dataPlane.publishListener(prospective, region, previousPort, publication,
                    () -> getListenerRules(region, prospective.getListenerArn()), admission);
        } catch (ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            throw new ListenerProtocolConflict(conflict);
        }
    }

    private static final class ListenerProtocolConflict extends AwsException {
        private ListenerProtocolConflict(ElbV2DataPlane.IncompatibleListenerProtocolException conflict) {
            super("InvalidConfigurationRequest", conflict.getMessage(), 400);
        }
    }

    private boolean staleListenerPreparation(String region, ListenerState expected, LoadBalancer lb,
                                             AwsException failure) {
        if (!(failure instanceof ListenerProtocolConflict) && !"CertificateNotFound".equals(failure.getErrorCode())) {
            return false;
        }
        synchronized (lb) {
            return !isCurrentListener(region, expected)
                    || loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb;
        }
    }

    private boolean validateExistingListener(String region, ListenerState expected, LoadBalancer lb,
                                             Runnable validation) {
        try {
            validation.run();
            return true;
        } catch (AwsException failure) {
            if (staleListenerPreparation(region, expected, lb, failure)) {
                return false;
            }
            throw failure;
        }
    }

    private boolean publishExistingListener(Listener prospective, String region, ListenerState expected,
                                            LoadBalancer lb, Runnable referenceValidation, BooleanSupplier publication) {
        try {
            return publishListener(prospective, region, expected.port(), publication,
                    operation -> supplyCertificatesHeld(prospective.servedCertificates(), () -> {
                        synchronized (lb) {
                            if (!isCurrentListener(region, expected)
                                    || loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) != lb) {
                                return false;
                            }
                        }
                        referenceValidation.run();
                        requirePublishedCertificates(region, prospective.getProtocol(), prospective.servedCertificates());
                        return operation.get();
                    }));
        } catch (AwsException failure) {
            if (staleListenerPreparation(region, expected, lb, failure)) {
                return false;
            }
            throw failure;
        }
    }

    private void restoreListener(String region, String listenerArn) {
        while (true) {
            Listener listener = listeners.getOrDefault(region, Map.of()).get(listenerArn);
            if (listener == null) {
                return;
            }
            LoadBalancer lb = loadBalancerOf(region, listener);
            if (lb == null) {
                return;
            }
            ListenerState expected = listenerState(listener, lb);
            if (publishExistingListener(prospectiveListener(expected, null, null, null, null), region, expected, lb,
                    () -> { }, () -> {
                synchronized (lb) {
                    return loadBalancers.getOrDefault(region, Map.of()).get(lb.getLoadBalancerArn()) == lb
                            && isCurrentListener(region, expected);
                }
            })) {
                return;
            }
        }
    }

    private void requirePublishedCertificates(String region, String protocol, List<String> certificateArns) {
        if (servesCertificates(protocol) && (certificateArns == null || certificateArns.isEmpty())) {
            throw new AwsException("InvalidConfigurationRequest", "HTTPS".equalsIgnoreCase(protocol)
                    ? "An HTTPS listener requires a default certificate." : ONE_CERTIFICATE_REQUIRED, 400);
        }
        if (certificateResolver != null && certificateArns != null && servesCertificates(protocol)) {
            for (String arn : certificateArns) {
                if (arn != null && AwsArnUtils.isArn(arn) && "acm".equals(AwsArnUtils.parse(arn).service())
                        && !certificateResolver.isUsableAcmCertificate(region, arn)) {
                    throw new AwsException("CertificateNotFound", "The specified certificate is not available for use.", 400);
                }
            }
        }
    }

    /**
     * Refuses a certificate the account does not have. {@code CertificateNotFound} is modeled on
     * {@code CreateListener}, {@code ModifyListener} and {@code AddListenerCertificates} alone,
     * and the reference gives it one sentence, so that sentence is the message rather than one
     * naming the ARN.
     *
     * <p>Only for the listener types the member belongs to. The reference marks {@code
     * Certificates} "[HTTPS and TLS listeners]" and the user guide scopes the certificate list to
     * an HTTPS listener, so a certificate on a listener of any other protocol is a configuration
     * AWS does not describe, and what it answers there is not {@code CertificateNotFound} on any
     * evidence here. Such a request keeps the behaviour it had rather than being refused with a
     * code read off the wrong case.
     *
     * <p>A blank entry is refused like any other. {@code Certificates} is a list of the
     * certificates the listener serves, and an empty value in it names one no better than a value
     * that is no ARN at all, so letting it through would store a certificate the listener cannot
     * serve.
     */
    private void requireCertificates(String region, String protocol,
                                     List<String> certificateArns) {
        if (certificateResolver == null || certificateArns == null || !servesCertificates(protocol)) {
            return;
        }
        for (String certificateArn : certificateArns) {
            if (certificateArn == null || certificateArn.isBlank()
                    || !certificateResolver.exists(region, certificateArn)) {
                throw new AwsException("CertificateNotFound",
                        "The specified certificate does not exist.", 400);
            }
        }
    }

    private void requireListenerCertificates(String region, String protocol, List<String> certificateArns) {
        requireCertificates(region, protocol, certificateArns);
        requirePublishedCertificates(region, protocol, certificateArns);
    }

    /** The listener protocols a certificate belongs to, per the reference's own bracket. */
    private static boolean servesCertificates(String protocol) {
        return "HTTPS".equalsIgnoreCase(protocol) || "TLS".equalsIgnoreCase(protocol);
    }

    private <T> T supplyCertificatesHeld(List<String> certificateArns, Supplier<T> action) {
        return certificateResolver == null ? action.get() : certificateResolver.supplyWhileHeld(certificateArns, action);
    }

    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (Map<String, Listener> regionListeners : listeners.values()) {
            for (Listener listener : regionListeners.values()) {
                for (String certificateArn : listener.servedCertificates()) {
                    references.add(new CertificateReference(certificateArn, listener.getLoadBalancerArn()));
                }
            }
        }
        return references;
    }

    public void certificateReimported(String certificateArn, String region) {
        for (Listener listener : listeners.getOrDefault(region, Map.of()).values()) {
            if (listener.servedCertificates().contains(certificateArn)) {
                try {
                    restoreListener(region, listener.getListenerArn());
                } catch (RuntimeException failure) {
                    LOG.warnv("ELBv2 certificate refresh for listener {0} failed ({1}: {2}); its configuration is retained",
                            listener.getListenerArn(), failure.getClass().getSimpleName(), failure.getMessage());
                }
            }
        }
    }

    private LoadBalancer requireLoadBalancer(String region, String arn) {
        LoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(arn);
        if (lb == null) {
            throw new AwsException("LoadBalancerNotFound",
                    "One or more load balancers not found.", 400);
        }
        return lb;
    }

    private List<AvailabilityZone> resolveAvailabilityZones(String region, List<String> subnetIds) {
        if (subnetIds == null || subnetIds.isEmpty()) {
            return new ArrayList<>();
        }

        Map<String, Subnet> subnetsById = resolveSubnetsById(region, subnetIds);
        List<AvailabilityZone> availabilityZones = new ArrayList<>();
        for (String subnetId : subnetIds) {
            Subnet subnet = subnetsById.get(subnetId);
            AvailabilityZone availabilityZone = new AvailabilityZone();
            availabilityZone.setSubnetId(subnet.getSubnetId());
            availabilityZone.setZoneName(subnet.getAvailabilityZone());
            availabilityZones.add(availabilityZone);
        }
        return availabilityZones;
    }

    private String resolveSubnetVpcId(String region, String lbType, List<String> subnetIds) {
        return resolveSubnetVpcId(region, lbType, subnetIds, false);
    }

    private String resolveSubnetVpcId(String region, String lbType, List<String> subnetIds,
                                      boolean restoreSnapshot) {
        if (subnetIds == null || subnetIds.isEmpty()) {
            return null;
        }

        Map<String, Subnet> subnetsById = resolveSubnetsById(region, subnetIds);

        if ("application".equals(lbType)) {
            long distinctAvailabilityZones = subnetIds.stream()
                    .map(subnetsById::get)
                    .map(Subnet::getAvailabilityZone)
                    .distinct()
                    .count();
            if (requiresTwoAlbZones(region) && distinctAvailabilityZones < 2) {
                throw new AwsException("InvalidConfigurationRequest",
                        "Application Load Balancers must be attached to subnets in at least two Availability Zones.", 400);
            }
            if (!restoreSnapshot && distinctAvailabilityZones < subnetIds.size()) {
                throw new AwsException("InvalidConfigurationRequest",
                        "A load balancer cannot be attached to multiple subnets in the same Availability Zone", 400);
            }
        }

        Set<String> vpcIds = subnetIds.stream()
                .map(subnetsById::get)
                .map(Subnet::getVpcId)
                .collect(Collectors.toCollection(LinkedHashSet::new));

        if (vpcIds.size() > 1) {
            throw new AwsException("InvalidConfigurationRequest",
                    "All subnets must belong to the same VPC.", 400);
        }

        return vpcIds.iterator().next();
    }

    private Map<String, Subnet> resolveSubnetsById(String region, List<String> subnetIds) {
        List<Subnet> subnets = ec2Service.describeSubnets(region, subnetIds, Map.of());
        Map<String, Subnet> subnetsById = subnets.stream()
                .collect(Collectors.toMap(Subnet::getSubnetId, subnet -> subnet, (left, right) -> left));

        for (String subnetId : subnetIds) {
            if (!subnetsById.containsKey(subnetId)) {
                throw new AwsException("SubnetNotFound",
                        "The subnet ID '" + subnetId + "' does not exist", 400);
            }
        }
        return subnetsById;
    }

    /** Every forward action names a target group, in {@code TargetGroupArn} or {@code ForwardConfig}, that exists. */
    private void requireForwardTargetGroups(String region, List<Action> actions) {
        for (Action action : actions == null ? List.<Action>of() : actions) {
            if (!"forward".equals(action.getType())) {
                continue;
            }
            List<String> arns = new ArrayList<>();
            if (action.getTargetGroupArn() != null) {
                arns.add(action.getTargetGroupArn());
            }
            action.getTargetGroups().forEach(tuple -> arns.add(tuple.getTargetGroupArn()));
            if (arns.isEmpty()) {
                throw new AwsException("ValidationError", "A target group ARN must be specified", 400);
            }
            for (String arn : arns) {
                if (!AwsArnUtils.isArnFor(arn, "elasticloadbalancing", "targetgroup")
                        || !TARGET_GROUP_RESOURCE.matcher(AwsArnUtils.parse(arn).resource()).matches()) {
                    throw new AwsException("ValidationError", "'" + arn + "' is not a valid target group ARN", 400);
                }
                requireTargetGroup(region, arn);
            }
        }
    }

    /**
     * An HTTP listener cannot forward to a target group whose protocol version is HTTP2 or GRPC: "The only supported
     * listener protocol is HTTPS".
     */
    private void requireListenerProtocolVersion(String region, String protocol, List<Action> actions) {
        if (actions == null || (protocol != null && !"HTTP".equalsIgnoreCase(protocol))) {
            return;
        }
        for (Action action : actions) {
            Stream.concat(Stream.ofNullable(action.getTargetGroupArn()),
                            action.getTargetGroups().stream().map(Action.TargetGroupTuple::getTargetGroupArn))
                    .map(arn -> getTargetGroup(region, arn))
                    .filter(group -> group != null && ElbV2ProtocolVersions.sendsHttp2(group))
                    .findFirst()
                    .ifPresent(group -> {
                        throw new AwsException("InvalidLoadBalancerAction", "Listener protocol 'HTTP' is not supported "
                                + "with a target group with the protocol-version '" + group.getProtocolVersion() + "'",
                                400);
                    });
        }
    }

    /**
     * What a change to {@code listener} would leave it forwarding to must suit its protocol after the change: its
     * default actions and, when the protocol changes, each of its rules. Runs under the load balancer's monitor, as
     * the same check of CreateRule and ModifyRule does, so neither misses what the other is changing. AWS documents
     * the refusal for the actions a call gives; that it holds for the rules a listener already has is Floci's reading.
     */
    private void requireListenerProtocolVersions(String region, Listener listener, String protocol,
                                                 List<Action> defaultActions) {
        boolean changesProtocol = protocol != null && !protocol.equals(listener.getProtocol());
        String effective = protocol != null ? protocol : listener.getProtocol();
        if (defaultActions != null || changesProtocol) {
            requireListenerProtocolVersion(region, effective,
                    defaultActions != null ? defaultActions : listener.getDefaultActions());
        }
        if (changesProtocol) {
            listenerToRules.getOrDefault(listener.getListenerArn(), List.of()).stream()
                    .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                    .filter(rule -> rule != null && !rule.isDefault())
                    .forEach(rule -> requireListenerProtocolVersion(region, effective, rule.getActions()));
        }
    }

    /**
     * Records that the load balancer uses the target groups {@code actions} forward to, checked again with the record:
     * {@link #deleteTargetGroup} looks for a use and deletes under the same lock, so no action is left naming a group
     * deleted meanwhile. Runs under the load balancer's monitor before the change it is for, which a refusal prevents.
     */
    private void linkForwardTargetGroups(String region, List<Action> actions, String lbArn) {
        if (actions == null) {
            return;
        }
        synchronized (tgToLbs) {
            requireForwardTargetGroups(region, actions);
            actions.forEach(action -> linkTgToLb(action, lbArn));
        }
    }

    private TargetGroup requireTargetGroup(String region, String arn) {
        TargetGroup tg = targetGroups.getOrDefault(region, Map.of()).get(arn);
        if (tg == null) {
            throw new AwsException("TargetGroupNotFound",
                    "One or more target groups not found.", 400);
        }
        return tg;
    }

    private Listener requireListener(String region, String arn) {
        Listener l = listeners.getOrDefault(region, Map.of()).get(arn);
        if (l == null) {
            throw new AwsException("ListenerNotFound",
                    "One or more listeners not found.", 400);
        }
        return l;
    }

    private Rule requireRule(String region, String arn) {
        Rule r = rules.getOrDefault(region, Map.of()).get(arn);
        if (r == null) {
            throw new AwsException("RuleNotFound", "One or more rules not found.", 400);
        }
        return r;
    }

    public TargetGroup getTargetGroup(String region, String arn) {
        return targetGroups.getOrDefault(region, Map.of()).get(arn);
    }

    public TargetGroup getTargetGroupByName(String region, String name) {
        return targetGroups.getOrDefault(region, Map.of()).values().stream()
                .filter(tg -> tg.getTargetGroupName().equals(name))
                .findFirst()
                .orElse(null);
    }

    public void shiftListenerForward(String region, String listenerArn,
                                     String blueTgArn, String greenTgArn, int greenWeightPct) {
        Rule defaultRule = listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                .map(arn -> rules.getOrDefault(region, Map.of()).get(arn))
                .filter(r -> r != null && r.isDefault())
                .findFirst()
                .orElse(null);
        if (defaultRule == null) {
            return;
        }
        Action action = new Action();
        action.setType("forward");
        if (greenWeightPct >= 100) {
            action.setTargetGroupArn(greenTgArn);
        } else {
            Action.TargetGroupTuple blueTuple = new Action.TargetGroupTuple();
            blueTuple.setTargetGroupArn(blueTgArn);
            blueTuple.setWeight(100 - greenWeightPct);
            Action.TargetGroupTuple greenTuple = new Action.TargetGroupTuple();
            greenTuple.setTargetGroupArn(greenTgArn);
            greenTuple.setWeight(greenWeightPct);
            action.setTargetGroups(List.of(blueTuple, greenTuple));
        }
        defaultRule.setActions(List.of(action));
        dataPlane.recompileRules(listenerArn, () -> getListenerRules(region, listenerArn));
    }

    private List<Rule> getListenerRules(String region, String listenerArn) {
        Map<String, Rule> regionRules = rules.getOrDefault(region, Map.of());
        return listenerToRules.getOrDefault(listenerArn, List.of()).stream()
                .map(regionRules::get)
                .filter(Objects::nonNull)
                .sorted(Comparator.comparingInt(r -> {
                    if ("default".equals(r.getPriority())) return Integer.MAX_VALUE;
                    try { return Integer.parseInt(r.getPriority()); } catch (NumberFormatException e) { return Integer.MAX_VALUE; }
                }))
                .collect(Collectors.toList());
    }

    private static void validateLambdaTargetPorts(TargetGroup group, List<TargetDescription> targets) {
        if (!"lambda".equals(group.getTargetType()) || targets == null) {
            return;
        }
        for (TargetDescription target : targets) {
            if (target.getPort() != null) {
                throw new AwsException("ValidationError", "Port cannot be specified for Lambda function targets", 400);
            }
        }
    }

    private static void validateTargetPorts(List<TargetDescription> targets) {
        if (targets == null) {
            return;
        }
        List<String> violations = new ArrayList<>();
        for (int i = 0; i < targets.size(); i++) {
            addPortViolation(violations, targets.get(i).getPort(), "targets." + (i + 1) + ".member.port");
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    static void validatePort(Integer port, String member) {
        List<String> violations = new ArrayList<>();
        addPortViolation(violations, port, member);
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.validationError(violations);
        }
    }

    private static void addPortViolation(List<String> violations, Integer port, String member) {
        if (port == null) {
            return;
        }
        String violation = SmithyValidationErrors.outOfRange(member, port, 1, 65535);
        if (violation != null) {
            violations.add(violation);
        }
    }

    /** {@code HealthCheckPort} is either {@code traffic-port} or a port number from 1 to 65535. */
    private static void validateHealthCheckPort(String healthCheckPort) {
        if (healthCheckPort == null || "traffic-port".equals(healthCheckPort)) {
            return;
        }
        if (ElbV2HealthChecker.parsePort(healthCheckPort) == null) {
            throw new AwsException("ValidationError",
                    "Health check port '" + healthCheckPort + "' must be 'traffic-port' or a port number from 1 to 65535.", 400);
        }
    }

    private static void validateName(String name, String resource) {
        if (name == null || name.isEmpty()) {
            throw new AwsException("ValidationError", "Name is required for " + resource + ".", 400);
        }
        if (name.length() > 32) {
            throw new AwsException("ValidationError",
                    "Name '" + name + "' exceeds 32 characters.", 400);
        }
        if (!name.matches("[a-zA-Z0-9-]+")) {
            throw new AwsException("ValidationError",
                    "Name '" + name + "' contains invalid characters. Use alphanumeric characters and hyphens.", 400);
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            throw new AwsException("ValidationError",
                    "Name '" + name + "' cannot start or end with a hyphen.", 400);
        }
    }

    private static String randomHex16() {
        return UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    }

    /**
     * A load balancer stored before the hosted zones were looked up per region and type still
     * carries the one fixed zone every balancer used to report, so restored balancers take the
     * zone of their region and type again, written back so the stored copy agrees.
     */
    private void refreshCanonicalHostedZones() {
        for (String region : List.copyOf(loadBalancers.keySet())) {
            Map<String, LoadBalancer> regionLoadBalancers = loadBalancers.get(region);
            if (regionLoadBalancers == null) {
                continue;
            }
            for (LoadBalancer lb : regionLoadBalancers.values()) {
                String lbType = lb.getType() != null ? lb.getType() : "application";
                lb.setCanonicalHostedZoneId(canonicalHostedZoneId(lbType, region));
            }
            loadBalancers.put(region, regionLoadBalancers);
        }
    }

    /** A list saved with a missing entry is restored without it and written back, not left a hole (#12642). */
    private void dropMissingTargets() {
        for (String region : List.copyOf(targetGroups.keySet())) {
            Map<String, TargetGroup> regionTargetGroups = targetGroups.get(region);
            if (regionTargetGroups == null) {
                continue;
            }
            boolean repaired = false;
            for (TargetGroup targetGroup : regionTargetGroups.values()) {
                List<TargetDescription> registered = targetGroup.getTargets();
                if (registered != null && registered.contains(null)) {
                    targetGroup.setTargets(registered.stream().filter(Objects::nonNull)
                            .collect(Collectors.toCollection(ArrayList::new)));
                    repaired = true;
                }
            }
            if (repaired) {
                persistRegion(targetGroups, region);
            }
        }
    }

    /**
     * Network load balancers have their own hosted zone per region, distinct from the one
     * Application (and Classic) load balancers share; a gateway load balancer has none.
     */
    private static String canonicalHostedZoneId(String type, String region) {
        return switch (type) {
            case "network" -> AwsRegionFacts.nlbHostedZoneId(region).orElse(null);
            case "gateway" -> null;
            default -> AwsRegionFacts.albHostedZoneId(region).orElse(null);
        };
    }

    private static String lbTypePrefix(String type) {
        return switch (type) {
            case "network" -> "net";
            case "gateway" -> "gwy";
            default -> "app";
        };
    }

    // extracts the last path segment of an ARN (the random hex ID)
    private static String arnId(String arn) {
        int last = arn.lastIndexOf('/');
        return last >= 0 ? arn.substring(last + 1) : arn;
    }

    static String ruleOrderKey(Rule rule) {
        return String.format("%010d/%s", prioritySortKey(rule.getPriority()), rule.getRuleArn());
    }

    private static int prioritySortKey(String priority) {
        if ("default".equals(priority)) return Integer.MAX_VALUE;
        try { return Integer.parseInt(priority); } catch (NumberFormatException e) { return Integer.MAX_VALUE; }
    }

    private Rule buildDefaultRule(String region, String listenerArn, LoadBalancer lb, String lbId,
                                   String listenerId, List<Action> defaultActions) {
        String lbType = lb.getType() != null ? lb.getType() : "application";
        String typePrefix = lbTypePrefix(lbType);
        String ruleId = randomHex16();
        String ruleArn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(), "listener-rule/" + typePrefix + "/" + lb.getLoadBalancerName() + "/" + lbId + "/" + listenerId + "/" + ruleId).toString();

        Rule rule = new Rule();
        rule.setRuleArn(ruleArn);
        rule.setListenerArn(listenerArn);
        rule.setPriority("default");
        rule.setConditions(new ArrayList<>());
        rule.setActions(defaultActions != null ? new ArrayList<>(defaultActions) : new ArrayList<>());
        rule.setDefault(true);
        return rule;
    }

    private void linkTgToLb(Action action, String lbArn) {
        if ("forward".equals(action.getType())) {
            if (action.getTargetGroupArn() != null) {
                tgToLbs.computeIfAbsent(action.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet()).add(lbArn);
                addLoadBalancerReference(action.getTargetGroupArn(), lbArn);
            }
            for (Action.TargetGroupTuple t : action.getTargetGroups()) {
                if (t.getTargetGroupArn() != null) {
                    tgToLbs.computeIfAbsent(t.getTargetGroupArn(), k -> ConcurrentHashMap.newKeySet()).add(lbArn);
                    addLoadBalancerReference(t.getTargetGroupArn(), lbArn);
                }
            }
        }
    }

    private void addLoadBalancerReference(String targetGroupArn, String loadBalancerArn) {
        for (Map.Entry<String, Map<String, TargetGroup>> entry : targetGroups.entrySet()) {
            TargetGroup targetGroup = entry.getValue().get(targetGroupArn);
            if (targetGroup != null) {
                if (!targetGroup.getLoadBalancerArns().contains(loadBalancerArn)) {
                    targetGroup.getLoadBalancerArns().add(loadBalancerArn);
                    targetGroups.put(entry.getKey(), entry.getValue());
                }
                return;
            }
        }
    }

    /**
     * Drops {@code lbArn} from every target group that is no longer referenced by any of the
     * load balancer's remaining listeners or rules. Called after a listener or rule is removed
     * so a target group can be deleted once nothing routes to it (avoids a stale "in use" guard
     * during teardown).
     */
    private void unlinkUnreferencedTargetGroups(String region, String lbArn) {
        Set<String> referenced = new HashSet<>();
        Map<String, Listener> regionListeners = listeners.getOrDefault(region, Map.of());
        for (Listener listener : regionListeners.values()) {
            if (lbArn.equals(listener.getLoadBalancerArn())) {
                listener.getDefaultActions().forEach(a -> collectActionTargetGroups(a, referenced));
            }
        }
        for (Rule rule : rules.getOrDefault(region, Map.of()).values()) {
            Listener listener = regionListeners.get(rule.getListenerArn());
            if (listener != null && lbArn.equals(listener.getLoadBalancerArn())) {
                rule.getActions().forEach(a -> collectActionTargetGroups(a, referenced));
            }
        }
        tgToLbs.forEach((tgArn, lbSet) -> {
            if (!referenced.contains(tgArn)) {
                lbSet.remove(lbArn);
                removeLoadBalancerReference(tgArn, lbArn);
            }
        });
    }

    private void removeLoadBalancerReference(String targetGroupArn, String loadBalancerArn) {
        for (Map.Entry<String, Map<String, TargetGroup>> entry : targetGroups.entrySet()) {
            TargetGroup targetGroup = entry.getValue().get(targetGroupArn);
            if (targetGroup != null && targetGroup.getLoadBalancerArns().remove(loadBalancerArn)) {
                targetGroups.put(entry.getKey(), entry.getValue());
                return;
            }
        }
    }

    private static void collectActionTargetGroups(Action action, Set<String> out) {
        if (action.getTargetGroupArn() != null) {
            out.add(action.getTargetGroupArn());
        }
        for (Action.TargetGroupTuple t : action.getTargetGroups()) {
            if (t.getTargetGroupArn() != null) {
                out.add(t.getTargetGroupArn());
            }
        }
    }

    // ─── Resource Explorer 2 ───────────────────────────────────────────────────

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Map<String, LoadBalancer> regionLoadBalancers : loadBalancers.values()) {
            for (LoadBalancer loadBalancer : regionLoadBalancers.values()) {
                addExplorerResource(resources, loadBalancer.getLoadBalancerArn(),
                        "elasticloadbalancing:loadbalancer", loadBalancer.getCreatedTime());
            }
        }
        for (Map<String, TargetGroup> regionTargetGroups : targetGroups.values()) {
            for (TargetGroup targetGroup : regionTargetGroups.values()) {
                addExplorerResource(resources, targetGroup.getTargetGroupArn(),
                        "elasticloadbalancing:targetgroup", null);
            }
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("elasticloadbalancing:loadbalancer", "elasticloadbalancing", true),
                new SupportedResourceType("elasticloadbalancing:targetgroup", "elasticloadbalancing", true));
    }

    private void addExplorerResource(List<ExplorerResource> out, String arn, String resourceType,
                                     Instant createdAt) {
        if (arn == null) {
            return;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        out.add(new ExplorerResource(arn, resourceType, "elasticloadbalancing",
                parsed.region(), parsed.accountId(),
                createdAt != null ? createdAt : Instant.now(),
                tags.getOrDefault(arn, Map.of())));
    }
}

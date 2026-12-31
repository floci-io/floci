package io.floci.aws.services.elb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegionFacts;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.AcmCertificateReferenceProvider.CertificateReference;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.elb.model.ClassicHealthCheck;
import io.floci.aws.services.elb.model.ClassicListener;
import io.floci.aws.services.elb.model.ClassicLoadBalancer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.core.storage.StorageBackedMap;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * State and behaviour for Classic (2012-06-01) Elastic Load Balancing.
 *
 * <p>Kept apart from {@code ElbV2Service} on purpose. The two APIs share an endpoint host and a
 * credential scope but not a data model: a Classic load balancer is keyed by name and has no ARN,
 * carries its listeners inline rather than through listener and target-group resources, and holds
 * one structured attribute record instead of a key/value list. Answering a Classic request from
 * the v2 store is exactly the defect this class exists to remove.
 *
 * <p>Scope is deliberately the operations the AWS provider drives for {@code aws_elb} and for an
 * Auto Scaling group attached to one. Stickiness and backend-server policies are not implemented;
 * {@code ElbClassicQueryHandler} answers those with {@code UnsupportedOperation} rather than
 * inventing a result.
 */
@ApplicationScoped
public class ElbClassicService implements ServerCertificateReferenceProvider {

    private static final Logger LOG = Logger.getLogger(ElbClassicService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private final Ec2Service ec2Service;
    private final ElbClassicHealthChecker healthChecker;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final IamService iamService;
    private final CertificateReferenceResolver certificates;

    // region → load balancer name → record, in the calling account
    private final Map<String, Map<String, ClassicLoadBalancer>> loadBalancers;
    // The store behind loadBalancers, for the startup passes that must reach every account; null
    // without a StorageFactory, when loadBalancers is a plain in-memory map
    private final AccountAwareStorageBackend<Map<String, ClassicLoadBalancer>> loadBalancerStore;

    /** Serializes listener writes against each other; see {@link #createLoadBalancerListeners}. */
    private final Object listenerLock = new Object();

    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config) {
        this(ec2Service, healthChecker, storageFactory, config, null, null, null);
    }

    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config,
                             RegionResolver regionResolver) {
        this(ec2Service, healthChecker, storageFactory, config, regionResolver, null, null);
    }

    @Inject
    public ElbClassicService(Ec2Service ec2Service,
                             ElbClassicHealthChecker healthChecker,
                             StorageFactory storageFactory,
                             EmulatorConfig config,
                             RegionResolver regionResolver,
                             IamService iamService,
                             AcmService acmService) {
        this.ec2Service = ec2Service;
        this.healthChecker = healthChecker;
        this.config = config;
        this.regionResolver = regionResolver;
        this.iamService = iamService;
        this.certificates = new CertificateReferenceResolver(iamService, acmService);
        this.loadBalancerStore = storageFactory != null
                ? storageFactory.create("elb", "elb-load-balancers.json",
                        new TypeReference<Map<String, Map<String, ClassicLoadBalancer>>>() {})
                : null;
        this.loadBalancers = loadBalancerStore != null
                ? new StorageBackedMap<>(loadBalancerStore)
                : new ConcurrentHashMap<>();
    }

    @PostConstruct
    void initializeStorage() {
        if (loadBalancerStore == null) {
            return;
        }
        // Region maps read back from disk are plain maps; the name check in createLoadBalancer and
        // the certificate scan rely on concurrent ones, in every account.
        for (StoredRegion stored : storedRegions()) {
            if (!(stored.regionLbs() instanceof ConcurrentHashMap)) {
                storeRegion(stored.accountId(), stored.region(), new ConcurrentHashMap<>(stored.regionLbs()));
            }
        }
    }

    /**
     * Restarts health checking for the load balancers of every account restored from disk.
     * Called from {@link ElbClassicStartupHook} once the bean is constructed, because nothing
     * reachable from {@link #initializeStorage()} may touch an injected collaborator.
     */
    public void restorePersistedRuntime() {
        for (StoredRegion stored : storedRegions()) {
            for (ClassicLoadBalancer lb : stored.regionLbs().values()) {
                // A balancer stored before balancers recorded their account belongs to the account
                // it is stored under, which its health state and instance lookups go by.
                if (lb.getAccountId() == null) {
                    lb.setAccountId(stored.accountId());
                }
                // A balancer stored before the zone was looked up per region still carries the one
                // fixed zone every balancer used to report; take the region's zone again.
                lb.setCanonicalHostedZoneNameId(
                        AwsRegionFacts.classicElbHostedZoneId(stored.region()).orElse(null));
                healthChecker.startMonitoring(lb);
                healthChecker.registerInstances(lb, lb.getInstanceIds());
            }
            // Stores back the account and zone set above.
            storeRegion(stored.accountId(), stored.region(), stored.regionLbs());
        }
    }

    /** One account's load balancers in one region, as stored. */
    private record StoredRegion(String accountId, String region, Map<String, ClassicLoadBalancer> regionLbs) {}

    /**
     * Every stored region map with the account that owns it, taken from its raw key,
     * {@code <account>/<region>}. {@code loadBalancers} shows only the account of the current
     * request, or the default one outside a request, and the service can first be created inside
     * any account's request. The account-aware scans recognize only 12-digit account prefixes, but
     * the default account id is configurable and AssumeRole takes the account from the role ARN.
     * A region never contains a slash, so the account is everything before the last one; every
     * key here has an account, since this store is younger than account-aware storage.
     */
    private List<StoredRegion> storedRegions() {
        List<StoredRegion> regions = new ArrayList<>();
        if (loadBalancerStore == null) {
            loadBalancers.forEach((region, regionLbs) -> regions.add(new StoredRegion(null, region, regionLbs)));
            return regions;
        }
        loadBalancerStore.scanAllAccountsWithRawKeys().forEach((rawKey, regionLbs) -> {
            int slash = rawKey.lastIndexOf('/');
            if (slash > 0) {
                regions.add(new StoredRegion(rawKey.substring(0, slash), rawKey.substring(slash + 1), regionLbs));
            }
        });
        return regions;
    }

    private void storeRegion(String accountId, String region, Map<String, ClassicLoadBalancer> regionLbs) {
        if (loadBalancerStore != null) {
            loadBalancerStore.putForAccount(accountId, region, regionLbs);
        } else {
            loadBalancers.put(region, regionLbs);
        }
    }

    // ── Load balancers ────────────────────────────────────────────────────────

    public ClassicLoadBalancer createLoadBalancer(String region, String name,
                                                  List<ClassicListener> listeners,
                                                  List<String> availabilityZones,
                                                  List<String> subnets,
                                                  List<String> securityGroups,
                                                  String scheme,
                                                  Map<String, String> tags) {
        validateName(name);
        if (listeners == null || listeners.isEmpty()) {
            // Listeners is a required member of CreateAccessPointInput, and unlike LoadBalancerName
            // the model gives its member shape required fields — an empty list cannot be honoured.
            throw new AwsException("ValidationError",
                    "At least one listener must be specified.", 400);
        }
        for (ClassicListener listener : listeners) {
            validateListener(listener);
        }
        requireCertificates(region, listeners);

        Map<String, ClassicLoadBalancer> regionLbs =
                loadBalancers.computeIfAbsent(region, k -> new ConcurrentHashMap<>());
        if (regionLbs.containsKey(name)) {
            throw duplicateLoadBalancerName(name);
        }

        String id = randomHex();
        String dnsName = name + "-" + id + ".elb." + dnsSuffix();

        ClassicLoadBalancer lb = new ClassicLoadBalancer();
        lb.setLoadBalancerName(name);
        lb.setRegion(region);
        if (regionResolver != null && regionResolver.getAccountId() != null) {
            lb.setAccountId(regionResolver.getAccountId());
        }
        lb.setDnsName(dnsName);
        lb.setCanonicalHostedZoneName(dnsName);
        lb.setCanonicalHostedZoneNameId(AwsRegionFacts.classicElbHostedZoneId(region).orElse(null));
        lb.setScheme(scheme != null && !scheme.isBlank() ? scheme : "internet-facing");
        lb.setCreatedTime(Instant.now());
        lb.setListeners(new ArrayList<>(listeners));
        lb.setSecurityGroups(securityGroups != null ? new ArrayList<>(securityGroups) : new ArrayList<>());
        lb.setHealthCheck(ClassicHealthCheck.defaults());
        if (tags != null && !tags.isEmpty()) {
            lb.setTags(new LinkedHashMap<>(tags));
        }

        if (subnets != null && !subnets.isEmpty()) {
            lb.setSubnets(new ArrayList<>(subnets));
            Map<String, Subnet> byId = resolveSubnets(region, subnets);
            lb.setVpcId(singleVpcId(byId.values()));
            lb.setAvailabilityZones(byId.values().stream()
                    .map(Subnet::getAvailabilityZone)
                    .distinct()
                    .collect(Collectors.toCollection(ArrayList::new)));
        } else if (availabilityZones != null) {
            lb.setAvailabilityZones(new ArrayList<>(availabilityZones));
        }
        if (lb.getVpcId() != null && lb.getSecurityGroups().isEmpty()) {
            // AWS associates a security group with a VPC load balancer created without one; for a
            // non-default VPC that is the VPC's default group. (In a default VPC AWS creates a
            // default_elb_<id> group instead; not modelled, see docs/services/elb-classic.md.)
            ec2Service.defaultSecurityGroupOf(region, lb.getVpcId())
                    .ifPresent(sg -> lb.getSecurityGroups().add(sg.getGroupId()));
        }
        populateSourceSecurityGroup(region, lb);

        whileCertificatesHeld(listeners, () -> {
            // The certificate check again, and this is the one that counts. The one above it
            // fails fast and keeps AWS's error precedence, but a check made before the lock says
            // nothing about the moment of the write. The unique name is a separate problem that
            // putIfAbsent settles on its own, lock or no lock: checked and then written as two
            // steps, two creates of one name both pass and only the second survives.
            requireCertificates(region, listeners);
            if (regionLbs.putIfAbsent(name, lb) != null) {
                throw duplicateLoadBalancerName(name);
            }
            loadBalancers.put(region, regionLbs);
        });
        healthChecker.startMonitoring(lb);
        return lb;
    }

    public List<ClassicLoadBalancer> describeLoadBalancers(String region, List<String> names) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.getOrDefault(region, Map.of());
        if (names == null || names.isEmpty()) {
            return new ArrayList<>(regionLbs.values());
        }
        List<ClassicLoadBalancer> result = new ArrayList<>();
        for (String name : names) {
            ClassicLoadBalancer lb = regionLbs.get(name);
            if (lb == null) {
                throw new AwsException("LoadBalancerNotFound",
                        "There is no ACTIVE Load Balancer named '" + name + "'", 400);
            }
            result.add(lb);
        }
        return result;
    }

    private void populateSourceSecurityGroup(String region, ClassicLoadBalancer lb) {
        if (lb.getSecurityGroups() == null || lb.getSecurityGroups().isEmpty()) {
            lb.setSourceSecurityGroupOwnerAlias(null);
            lb.setSourceSecurityGroupName(null);
            return;
        }

        String sourceGroupId = lb.getSecurityGroups().getFirst();
        List<SecurityGroup> matches = ec2Service.describeSecurityGroups(
                region, List.of(sourceGroupId), List.of(), Map.of());
        if (matches.isEmpty()) {
            lb.setSourceSecurityGroupOwnerAlias(null);
            lb.setSourceSecurityGroupName(null);
            return;
        }

        SecurityGroup sourceGroup = matches.getFirst();
        lb.setSourceSecurityGroupOwnerAlias(
                regionResolver != null ? regionResolver.getAccountId() : sourceGroup.getOwnerId());
        lb.setSourceSecurityGroupName(sourceGroup.getGroupName());
    }

    /** Deletes a load balancer. Deleting one that does not exist succeeds, as it does on AWS. */
    public void deleteLoadBalancer(String region, String name) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.get(region);
        if (regionLbs == null) {
            return;
        }
        ClassicLoadBalancer removed = regionLbs.remove(name);
        if (removed != null) {
            healthChecker.stopMonitoring(removed);
            loadBalancers.put(region, regionLbs);
        }
    }

    public boolean hasLoadBalancer(String region, String name) {
        return loadBalancers.getOrDefault(region, Map.of()).containsKey(name);
    }

    public ClassicLoadBalancer requireLoadBalancer(String region, String name) {
        ClassicLoadBalancer lb = loadBalancers.getOrDefault(region, Map.of()).get(name);
        if (lb == null) {
            throw new AwsException("LoadBalancerNotFound",
                    "There is no ACTIVE Load Balancer named '" + name + "'", 400);
        }
        return lb;
    }

    // ── Listeners ─────────────────────────────────────────────────────────────

    public void createLoadBalancerListeners(String region, String name, List<ClassicListener> listeners) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        for (ClassicListener listener : listeners) {
            validateListener(listener);
        }
        requireCertificates(region, listeners);
        whileCertificatesHeld(listeners, () -> {
            requireCertificates(region, listeners);
            // The port of an existing listener decides whether this one is added, so the walk and
            // the add are one step. Two threads adding the same port would otherwise both find it
            // absent and both add it, and a removal landing in between would drop a listener this
            // call has already decided to keep.
            synchronized (listenerLock) {
                for (ClassicListener listener : listeners) {
                    ClassicListener existing = lb.getListeners().stream()
                            .filter(l -> l.getLoadBalancerPort().equals(listener.getLoadBalancerPort()))
                            .findFirst()
                            .orElse(null);
                    if (existing != null) {
                        // AWS accepts a repeat of an identical listener and rejects a conflicting one.
                        if (!sameListener(existing, listener)) {
                            throw new AwsException("DuplicateListener",
                                    "A listener already exists for " + name + " with LoadBalancerPort "
                                            + listener.getLoadBalancerPort()
                                            + ", but with a different InstancePort, Protocol, or "
                                            + "SSLCertificateId", 400);
                        }
                        continue;
                    }
                    lb.getListeners().add(listener);
                }
                persist(region);
            }
        });
    }

    public void deleteLoadBalancerListeners(String region, String name, List<Integer> loadBalancerPorts) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        // Under the same monitor as the add, so a removal cannot land between that method's look
        // at the port and its decision. No certificate lock: removing a listener can only drop a
        // reference to a certificate, never record one, and a delete that reads the list while
        // this runs reads a snapshot of it.
        synchronized (listenerLock) {
            lb.getListeners().removeIf(l -> loadBalancerPorts.contains(l.getLoadBalancerPort()));
            persist(region);
        }
    }

    // ── Health ────────────────────────────────────────────────────────────────

    public ClassicHealthCheck configureHealthCheck(String region, String name, ClassicHealthCheck healthCheck) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        validateHealthCheck(healthCheck);
        lb.setHealthCheck(healthCheck);
        persist(region);
        healthChecker.healthCheckChanged(lb);
        return healthCheck;
    }

    public List<String> registerInstances(String region, String name, List<String> instanceIds) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        lb.registerInstanceIds(instanceIds);
        persist(region);
        healthChecker.registerInstances(lb, instanceIds);
        return List.copyOf(lb.getInstanceIds());
    }

    public List<String> deregisterInstances(String region, String name, List<String> instanceIds) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        lb.getInstanceIds().removeAll(instanceIds);
        persist(region);
        healthChecker.deregisterInstances(lb, instanceIds);
        return List.copyOf(lb.getInstanceIds());
    }

    /**
     * Returns health for the named instances, or for current registrations when no IDs are supplied.
     * Both forms omit terminated instances.
     */
    public Map<String, ElbClassicHealthChecker.InstanceHealth> describeInstanceHealth(
            String region, String name, List<String> instanceIds) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        boolean describeAll = instanceIds == null || instanceIds.isEmpty();
        List<String> registered = List.copyOf(lb.getInstanceIds());
        List<String> wanted = describeAll ? registered : instanceIds;
        Map<String, ElbClassicHealthChecker.InstanceHealth> result = new LinkedHashMap<>();
        for (String id : wanted) {
            Instance instance = ec2Service.findInstanceForAccount(lb.getAccountId(), region, id).orElse(null);
            if (instance != null && instance.getState() != null && "terminated".equals(instance.getState().getName())) {
                continue;
            }
            if (describeAll || registered.contains(id)) {
                result.put(id, healthChecker.getHealth(lb, id));
            } else if (instance != null) {
                result.put(id, ElbClassicHealthChecker.InstanceHealth.notRegistered());
            } else {
                throw new AwsException("InvalidInstance", "Could not find EC2 instance " + id + ".", 400);
            }
        }
        return result;
    }

    // ── Attributes, zones, subnets, security groups ───────────────────────────

    public ClassicLoadBalancer modifyLoadBalancerAttributes(String region, String name,
                                                            AttributeUpdate update) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        update.applyTo(lb.getAttributes());
        persist(region);
        return lb;
    }

    /** The subset of {@code LoadBalancerAttributes} a request actually carried; unset stays unset. */
    public record AttributeUpdate(Boolean crossZoneEnabled,
                                  Boolean accessLogEnabled,
                                  String accessLogS3BucketName,
                                  String accessLogS3BucketPrefix,
                                  Integer accessLogEmitInterval,
                                  Boolean connectionDrainingEnabled,
                                  Integer connectionDrainingTimeout,
                                  Integer idleTimeout,
                                  Map<String, String> additionalAttributes) {

        void applyTo(io.floci.aws.services.elb.model.ClassicLoadBalancerAttributes attrs) {
            if (crossZoneEnabled != null) attrs.setCrossZoneLoadBalancingEnabled(crossZoneEnabled);
            if (accessLogEnabled != null) attrs.setAccessLogEnabled(accessLogEnabled);
            if (accessLogS3BucketName != null) attrs.setAccessLogS3BucketName(accessLogS3BucketName);
            if (accessLogS3BucketPrefix != null) attrs.setAccessLogS3BucketPrefix(accessLogS3BucketPrefix);
            if (accessLogEmitInterval != null) attrs.setAccessLogEmitInterval(accessLogEmitInterval);
            if (connectionDrainingEnabled != null) attrs.setConnectionDrainingEnabled(connectionDrainingEnabled);
            if (connectionDrainingTimeout != null) attrs.setConnectionDrainingTimeout(connectionDrainingTimeout);
            if (idleTimeout != null) attrs.setIdleTimeout(idleTimeout);
            if (additionalAttributes != null && !additionalAttributes.isEmpty()) {
                attrs.getAdditionalAttributes().putAll(additionalAttributes);
            }
        }
    }

    public List<String> applySecurityGroups(String region, String name, List<String> securityGroups) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        lb.setSecurityGroups(new ArrayList<>(securityGroups));
        populateSourceSecurityGroup(region, lb);
        persist(region);
        return List.copyOf(lb.getSecurityGroups());
    }

    public List<String> attachToSubnets(String region, String name, List<String> subnets) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        resolveSubnets(region, subnets);
        for (String subnet : subnets) {
            if (!lb.getSubnets().contains(subnet)) {
                lb.getSubnets().add(subnet);
            }
        }
        refreshZonesFromSubnets(region, lb);
        persist(region);
        return List.copyOf(lb.getSubnets());
    }

    public List<String> detachFromSubnets(String region, String name, List<String> subnets) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        lb.getSubnets().removeAll(subnets);
        refreshZonesFromSubnets(region, lb);
        persist(region);
        return List.copyOf(lb.getSubnets());
    }

    public List<String> enableAvailabilityZones(String region, String name, List<String> zones) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        for (String zone : zones) {
            if (!lb.getAvailabilityZones().contains(zone)) {
                lb.getAvailabilityZones().add(zone);
            }
        }
        persist(region);
        return List.copyOf(lb.getAvailabilityZones());
    }

    public List<String> disableAvailabilityZones(String region, String name, List<String> zones) {
        ClassicLoadBalancer lb = requireLoadBalancer(region, name);
        lb.getAvailabilityZones().removeAll(zones);
        persist(region);
        return List.copyOf(lb.getAvailabilityZones());
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    /**
     * Gives each load balancer a new map holding its tags and {@code tags}. Tag calls run one at a time, so two of them
     * never lose one's tags, and a lookup reads one whole set.
     */
    public synchronized void addTags(String region, List<String> names, Map<String, String> tags) {
        for (String name : names) {
            ClassicLoadBalancer lb = requireLoadBalancer(region, name);
            Map<String, String> merged = new LinkedHashMap<>(lb.getTags());
            merged.putAll(tags);
            lb.setTags(merged);
        }
        persist(region);
    }

    /** Gives each load balancer a new map without {@code tagKeys}, one tag call at a time. */
    public synchronized void removeTags(String region, List<String> names, Collection<String> tagKeys) {
        for (String name : names) {
            ClassicLoadBalancer lb = requireLoadBalancer(region, name);
            Map<String, String> remaining = new LinkedHashMap<>(lb.getTags());
            remaining.keySet().removeAll(tagKeys);
            lb.setTags(remaining);
        }
        persist(region);
    }

    /**
     * The tags of the load balancer {@code name} in {@code account} and {@code region}, read in place, for IAM's
     * lookup of stored tags; none when there is no such load balancer, or the one of that name records another
     * account, which a service without storage keeps beside every account's in one map.
     */
    public Map<String, String> tagsInAccount(String account, String region, String name) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancerStore != null
                ? AccountAwareStorageBackend.readInAccount(loadBalancerStore, account, region).orElse(Map.of())
                : loadBalancers.getOrDefault(region, Map.of());
        ClassicLoadBalancer lb = regionLbs.get(name);
        return lb == null || lb.getAccountId() != null && !lb.getAccountId().equals(account) ? Map.of() : lb.getTags();
    }

    public Map<String, Map<String, String>> describeTags(String region, List<String> names) {
        Map<String, Map<String, String>> result = new LinkedHashMap<>();
        for (String name : names) {
            result.put(name, Map.copyOf(requireLoadBalancer(region, name).getTags()));
        }
        return result;
    }

    // ── Internals ─────────────────────────────────────────────────────────────

    private void persist(String region) {
        Map<String, ClassicLoadBalancer> regionLbs = loadBalancers.get(region);
        if (regionLbs != null) {
            loadBalancers.put(region, regionLbs);
        }
    }

    private void refreshZonesFromSubnets(String region, ClassicLoadBalancer lb) {
        if (lb.getSubnets().isEmpty()) {
            lb.setAvailabilityZones(new ArrayList<>());
            return;
        }
        Map<String, Subnet> byId = resolveSubnets(region, lb.getSubnets());
        lb.setVpcId(singleVpcId(byId.values()));
        lb.setAvailabilityZones(byId.values().stream()
                .map(Subnet::getAvailabilityZone)
                .distinct()
                .collect(Collectors.toCollection(ArrayList::new)));
    }

    private Map<String, Subnet> resolveSubnets(String region, List<String> subnetIds) {
        Map<String, Subnet> byId = ec2Service.describeSubnets(region, subnetIds, Map.of()).stream()
                .collect(Collectors.toMap(Subnet::getSubnetId, s -> s, (l, r) -> l,
                        LinkedHashMap::new));
        for (String subnetId : subnetIds) {
            if (!byId.containsKey(subnetId)) {
                throw new AwsException("SubnetNotFound",
                        "The subnet ID '" + subnetId + "' does not exist", 400);
            }
        }
        return byId;
    }

    private static String singleVpcId(Collection<Subnet> subnets) {
        Set<String> vpcIds = subnets.stream()
                .map(Subnet::getVpcId)
                .collect(Collectors.toCollection(LinkedHashSet::new));
        if (vpcIds.size() > 1) {
            // CreateLoadBalancer's own Errors table documents InvalidConfigurationRequest at 409,
            // not 400: a client that retries on 409 but fails hard on 400 needs the real status.
            throw new AwsException("InvalidConfigurationRequest",
                    "All subnets must belong to the same VPC.", 409);
        }
        return vpcIds.isEmpty() ? null : vpcIds.iterator().next();
    }

    private String dnsSuffix() {
        if (config == null) {
            return EmbeddedDnsServer.DEFAULT_SUFFIX;
        }
        return config.hostname().orElse(EmbeddedDnsServer.DEFAULT_SUFFIX);
    }

    private static String randomHex() {
        byte[] bytes = new byte[5];
        RANDOM.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Rejects a load balancer name AWS would reject.
     *
     * <p>{@code LoadBalancerName} is a required member, and required means present — the model
     * declares no {@code min} on {@code AccessPointName}, so an empty string is a missing name
     * only in the sense that the member was not supplied. The 32-character ceiling and the
     * alphanumeric-and-hyphen rule are AWS's documented constraints for Classic names.
     */
    private static void validateName(String name) {
        if (name == null) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName is required for load balancer.", 400);
        }
        if (name.isEmpty() || name.length() > 32) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName must be between 1 and 32 characters long.", 400);
        }
        if (!name.matches("[a-zA-Z0-9-]+")) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName '" + name + "' contains invalid characters. Use alphanumeric "
                            + "characters and hyphens.", 400);
        }
        if (name.startsWith("-") || name.endsWith("-")) {
            throw new AwsException("ValidationError",
                    "LoadBalancerName '" + name + "' cannot start or end with a hyphen.", 400);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>Takes no monitor of this service, which is what keeps the ordering with IAM one way: the
     * delete calls this while holding its certificate lock. Safe without one because both maps
     * walked here are concurrent and the listener list iterates a snapshot.
     */
    @Override
    public List<Reference> serverCertificateReferences() {
        List<Reference> references = new ArrayList<>();
        for (ListenerCertificate served : listenerCertificates()) {
            references.add(new Reference(served.certificateId(),
                    "load balancer " + served.loadBalancer().getLoadBalancerName()));
        }
        return references;
    }

    /**
     * The ACM certificates the listeners serve, each held by its load balancer, so ACM lists the load
     * balancer in {@code InUseBy} and refuses to delete the certificate. Like
     * {@link #serverCertificateReferences} it takes no monitor of this service.
     */
    public List<CertificateReference> acmCertificateReferences() {
        List<CertificateReference> references = new ArrayList<>();
        for (ListenerCertificate served : listenerCertificates()) {
            ClassicLoadBalancer lb = served.loadBalancer();
            String loadBalancerArn = AwsArnUtils.Arn.of("elasticloadbalancing", lb.getRegion(),
                    lb.getAccountId(), "loadbalancer/" + lb.getLoadBalancerName()).toString();
            references.add(new CertificateReference(served.certificateId(), loadBalancerArn));
        }
        return references;
    }

    private record ListenerCertificate(ClassicLoadBalancer loadBalancer, String certificateId) {
    }

    /** Every certificate a listener names, skipping the empty id Terraform sends for a plain listener. */
    private List<ListenerCertificate> listenerCertificates() {
        List<ListenerCertificate> served = new ArrayList<>();
        for (Map<String, ClassicLoadBalancer> regionLbs : loadBalancers.values()) {
            for (ClassicLoadBalancer lb : regionLbs.values()) {
                for (ClassicListener listener : lb.getListeners()) {
                    String certificateId = listener.getSslCertificateId();
                    if (certificateId != null && !certificateId.isBlank()) {
                        served.add(new ListenerCertificate(lb, certificateId));
                    }
                }
            }
        }
        return served;
    }

    private static AwsException duplicateLoadBalancerName(String name) {
        return new AwsException("DuplicateLoadBalancerName",
                "Load balancer named " + name + " already exists and is not compatible with the "
                        + "requested configuration.", 400);
    }

    /**
     * Runs a listener write under {@link CertificateReferenceResolver#runWhileHeld}, so an IAM
     * server certificate it records cannot be deleted between the check and the write. The
     * callers re-check inside the guard: the fail-fast check above it keeps the error precedence
     * AWS has, and only the one under the guard is atomic with the commit.
     *
     * <p>This class's own invariants do not ride on that lock. The unique load balancer name is
     * carried by {@code putIfAbsent} and the listener list by {@link #listenerLock}, both of
     * which hold whether or not IAM is present, which is what the unit tests build.
     */
    private void whileCertificatesHeld(List<ClassicListener> listeners, Runnable action) {
        certificates.runWhileHeld(certificateIdsOf(listeners), action);
    }

    private void requireCertificates(String region, List<ClassicListener> listeners) {
        for (ClassicListener listener : listeners) {
            String certificateId = listener.getSslCertificateId();
            if (certificateId == null || (certificateId.isBlank() && !terminatesTls(listener))) {
                continue;
            }
            if (!certificates.exists(region, certificateId)) {
                throw new AwsException("CertificateNotFound",
                        "Server Certificate not found for the key: " + certificateId, 400);
            }
        }
    }

    private static boolean terminatesTls(ClassicListener listener) {
        return "HTTPS".equalsIgnoreCase(listener.getProtocol()) || "SSL".equalsIgnoreCase(listener.getProtocol());
    }

    private static List<String> certificateIdsOf(List<ClassicListener> listeners) {
        List<String> certificateIds = new ArrayList<>();
        for (ClassicListener listener : listeners) {
            if (listener.getSslCertificateId() != null) {
                certificateIds.add(listener.getSslCertificateId());
            }
        }
        return certificateIds;
    }

    private static void validateListener(ClassicListener listener) {
        if (listener.getProtocol() == null || listener.getLoadBalancerPort() == null
                || listener.getInstancePort() == null) {
            throw new AwsException("ValidationError",
                    "Protocol, LoadBalancerPort and InstancePort are required for each listener.", 400);
        }
        if (listener.getInstancePort() < 1 || listener.getInstancePort() > 65535) {
            throw new AwsException("ValidationError",
                    "InstancePort must be between 1 and 65535.", 400);
        }
    }

    /**
     * Rejects a health check outside the ranges the model declares — {@code Interval} 5–300,
     * {@code Timeout} 2–60, both thresholds 2–10 — and one with no {@code Target}, which the model
     * marks required.
     */
    private static void validateHealthCheck(ClassicHealthCheck hc) {
        if (hc.getTarget() == null || hc.getTarget().isBlank()) {
            throw new AwsException("ValidationError",
                    "HealthCheck.Target is required.", 400);
        }
        requireRange("HealthCheck.Interval", hc.getInterval(), 5, 300);
        requireRange("HealthCheck.Timeout", hc.getTimeout(), 2, 60);
        requireRange("HealthCheck.UnhealthyThreshold", hc.getUnhealthyThreshold(), 2, 10);
        requireRange("HealthCheck.HealthyThreshold", hc.getHealthyThreshold(), 2, 10);
    }

    private static void requireRange(String member, Integer value, int min, int max) {
        if (value == null) {
            throw new AwsException("ValidationError", member + " is required.", 400);
        }
        if (value < min || value > max) {
            throw new AwsException("ValidationError",
                    member + " must be between " + min + " and " + max + ".", 400);
        }
    }

    private static boolean sameListener(ClassicListener a, ClassicListener b) {
        return java.util.Objects.equals(a.getProtocol(), b.getProtocol())
                && java.util.Objects.equals(a.getInstancePort(), b.getInstancePort())
                && java.util.Objects.equals(a.getInstanceProtocol(), b.getInstanceProtocol())
                && java.util.Objects.equals(a.getSslCertificateId(), b.getSslCertificateId());
    }
}

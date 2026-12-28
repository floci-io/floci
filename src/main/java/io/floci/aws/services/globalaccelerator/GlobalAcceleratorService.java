package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.globalaccelerator.model.Accelerator;
import io.floci.aws.services.globalaccelerator.model.AcceleratorAttributes;
import io.floci.aws.services.globalaccelerator.model.AttachmentResource;
import io.floci.aws.services.globalaccelerator.model.CrossAccountAttachment;
import io.floci.aws.services.globalaccelerator.model.EndpointDescription;
import io.floci.aws.services.globalaccelerator.model.EndpointGroup;
import io.floci.aws.services.globalaccelerator.model.IpSet;
import io.floci.aws.services.globalaccelerator.model.Listener;
import io.floci.aws.services.globalaccelerator.model.PortOverride;
import io.floci.aws.services.globalaccelerator.model.PortRange;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

/**
 * AWS Global Accelerator management plane.
 *
 * <p>Global Accelerator is a global service. Its ARNs carry an empty region segment
 * ({@code arn:aws:globalaccelerator::<account>:accelerator/<id>}) and listener and endpoint
 * group ARNs extend the accelerator ARN, which is how the real service expresses the
 * parent/child relationship. Parent lookups therefore need no back-reference field: an
 * accelerator's listeners are the stored ARNs prefixed by it. Nothing is keyed by region,
 * so the signing region the SDK happens to use does not partition the state.
 *
 * <p>Accelerators are {@code DEPLOYED} and endpoints are {@code HEALTHY} as soon as a create
 * returns, so provider waiters complete on their first poll. The static IP addresses come
 * from the address ranges Global Accelerator advertises but route no traffic.
 */
@ApplicationScoped
public class GlobalAcceleratorService implements StoredResourceArns {

    private static final Logger LOG = Logger.getLogger(GlobalAcceleratorService.class);
    private static final String ID_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789";
    private static final String HEX = "0123456789abcdef";

    private static final String STATUS_DEPLOYED = "DEPLOYED";
    private static final String HEALTH_STATE_HEALTHY = "HEALTHY";
    private static final String LISTENER_SEGMENT = "/listener/";
    private static final String ENDPOINT_GROUP_SEGMENT = "/endpoint-group/";
    private static final String ATTACHMENT_SEGMENT = ":" + CrossAccountAttachments.RESOURCE_PREFIX;
    private static final String DNS_SUFFIX = ".awsglobalaccelerator.com";
    private static final String DUAL_STACK_DNS_SUFFIX = ".dualstack.awsglobalaccelerator.com";

    private static final Set<String> IP_ADDRESS_TYPES = Set.of("IPV4", "DUAL_STACK");
    private static final Set<String> PROTOCOLS = Set.of("TCP", "UDP");
    private static final Set<String> CLIENT_AFFINITIES = Set.of("NONE", "SOURCE_IP");
    private static final Set<String> HEALTH_CHECK_PROTOCOLS = Set.of("TCP", "HTTP", "HTTPS");

    private static final int MAX_PORT_RANGES = 10;
    private static final int MAX_ENDPOINT_CONFIGURATIONS = 10;
    private static final int MAX_PORT_OVERRIDES = 10;
    private static final int MAX_IP_ADDRESSES = 2;
    private static final int MAX_HEALTH_CHECK_PATH_LENGTH = 255;
    private static final Pattern HEALTH_CHECK_PATH_PATTERN =
            Pattern.compile("^/[-a-zA-Z0-9@:%_\\+.~#?&/=]*$");

    private final StorageBackend<String, Accelerator> accelerators;
    private final StorageBackend<String, AcceleratorAttributes> acceleratorAttributes;
    private final StorageBackend<String, Listener> listeners;
    private final StorageBackend<String, EndpointGroup> endpointGroups;
    private final StorageBackend<String, Map<String, String>> tags;
    private final CrossAccountAttachments attachments;
    private final RegionResolver regionResolver;

    @Inject
    public GlobalAcceleratorService(StorageFactory storageFactory, RegionResolver regionResolver) {
        this.accelerators = storageFactory.create("globalaccelerator", "globalaccelerator-accelerators.json",
                new TypeReference<Map<String, Accelerator>>() {});
        this.acceleratorAttributes = storageFactory.create("globalaccelerator",
                "globalaccelerator-accelerator-attributes.json",
                new TypeReference<Map<String, AcceleratorAttributes>>() {});
        this.listeners = storageFactory.create("globalaccelerator", "globalaccelerator-listeners.json",
                new TypeReference<Map<String, Listener>>() {});
        this.endpointGroups = storageFactory.create("globalaccelerator", "globalaccelerator-endpoint-groups.json",
                new TypeReference<Map<String, EndpointGroup>>() {});
        this.tags = storageFactory.create("globalaccelerator", "globalaccelerator-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.attachments = new CrossAccountAttachments(storageFactory, regionResolver);
        this.regionResolver = regionResolver;
    }

    public Accelerator createAccelerator(String name, String ipAddressType, List<String> ipAddresses,
                                         Boolean enabled, Map<String, String> requestTags) {
        requireArgument(name, "Name");
        String resolvedIpAddressType = ipAddressType != null ? ipAddressType : "IPV4";
        requireIpAddressType(resolvedIpAddressType);
        validateIpAddresses(ipAddresses);

        long now = Instant.now().getEpochSecond();
        String dnsPrefix = "a" + randomHex(16);

        Accelerator accelerator = new Accelerator();
        accelerator.setAcceleratorArn(regionResolver.buildArn("globalaccelerator", "",
                "accelerator/" + UUID.randomUUID()));
        accelerator.setName(name);
        accelerator.setIpAddressType(resolvedIpAddressType);
        accelerator.setEnabled(enabled == null || enabled);
        accelerator.setIpSets(buildIpSets(resolvedIpAddressType, ipAddresses));
        accelerator.setDnsName(dnsPrefix + DNS_SUFFIX);
        if ("DUAL_STACK".equals(resolvedIpAddressType)) {
            accelerator.setDualStackDnsName(dnsPrefix + DUAL_STACK_DNS_SUFFIX);
        }
        accelerator.setStatus(STATUS_DEPLOYED);
        accelerator.setCreatedTime(now);
        accelerator.setLastModifiedTime(now);

        accelerators.put(accelerator.getAcceleratorArn(), accelerator);
        acceleratorAttributes.put(accelerator.getAcceleratorArn(), defaultAttributes());
        tags.put(accelerator.getAcceleratorArn(),
                requestTags != null ? new LinkedHashMap<>(requestTags) : new LinkedHashMap<>());
        LOG.infov("Created Global Accelerator accelerator: {0}", accelerator.getAcceleratorArn());
        return accelerator;
    }

    public Accelerator describeAccelerator(String acceleratorArn) {
        requireArgument(acceleratorArn, "AcceleratorArn");
        return accelerators.get(acceleratorArn)
                .orElseThrow(() -> new AwsException("AcceleratorNotFoundException",
                        "Accelerator " + acceleratorArn + " does not exist.", 400));
    }

    public Accelerator updateAccelerator(String acceleratorArn, String name, String ipAddressType,
                                         List<String> ipAddresses, Boolean enabled) {
        Accelerator accelerator = describeAccelerator(acceleratorArn);
        if (ipAddressType != null) {
            requireIpAddressType(ipAddressType);
        }
        validateIpAddresses(ipAddresses);
        if (name != null) {
            accelerator.setName(name);
        }
        if (ipAddressType != null) {
            accelerator.setIpAddressType(ipAddressType);
            accelerator.setIpSets(buildIpSets(ipAddressType, ipAddresses != null
                    ? ipAddresses
                    : firstIpv4Addresses(accelerator)));
            if ("DUAL_STACK".equals(ipAddressType)) {
                if (accelerator.getDualStackDnsName() == null) {
                    accelerator.setDualStackDnsName(
                            accelerator.getDnsName().replace(DNS_SUFFIX, DUAL_STACK_DNS_SUFFIX));
                }
            } else {
                accelerator.setDualStackDnsName(null);
            }
        } else if (ipAddresses != null && !ipAddresses.isEmpty()) {
            accelerator.setIpSets(buildIpSets(accelerator.getIpAddressType(), ipAddresses));
        }
        if (enabled != null) {
            accelerator.setEnabled(enabled);
        }
        accelerator.setStatus(STATUS_DEPLOYED);
        accelerator.setLastModifiedTime(Instant.now().getEpochSecond());
        accelerators.put(acceleratorArn, accelerator);
        return accelerator;
    }

    public void deleteAccelerator(String acceleratorArn) {
        Accelerator accelerator = describeAccelerator(acceleratorArn);
        if (Boolean.TRUE.equals(accelerator.getEnabled())) {
            throw new AwsException("AcceleratorNotDisabledException",
                    "The accelerator must be disabled before it can be deleted.", 400);
        }
        if (!listenersOf(acceleratorArn).isEmpty()) {
            throw new AwsException("AssociatedListenerFoundException",
                    "The accelerator has associated listeners and cannot be deleted.", 400);
        }
        accelerators.delete(acceleratorArn);
        acceleratorAttributes.delete(acceleratorArn);
        tags.delete(acceleratorArn);
        LOG.infov("Deleted Global Accelerator accelerator: {0}", acceleratorArn);
    }

    public List<Accelerator> listAccelerators() {
        return accelerators.scan(key -> true);
    }

    public PaginatedResult<Accelerator> listAccelerators(Integer maxResults, String nextToken) {
        checkPageRequest(maxResults, nextToken);
        String namespace = "ListAccelerators:" + regionResolver.getPartition() + ":" + regionResolver.getAccountId();
        return Pagination.paginate(listAccelerators(), Accelerator::getAcceleratorArn, pageSize(maxResults),
                nextToken, namespace, GlobalAcceleratorService::invalidNextToken);
    }

    public AcceleratorAttributes describeAcceleratorAttributes(String acceleratorArn) {
        describeAccelerator(acceleratorArn);
        return acceleratorAttributes.get(acceleratorArn).orElseGet(GlobalAcceleratorService::defaultAttributes);
    }

    /**
     * Flow logs need a destination bucket. AWS rejects an update that leaves
     * {@code FlowLogsEnabled} true with no {@code FlowLogsS3Bucket}, so the emulator does too:
     * accepting it would persist an attribute set the real service cannot produce.
     */
    public AcceleratorAttributes updateAcceleratorAttributes(String acceleratorArn, Boolean flowLogsEnabled,
                                                             String flowLogsS3Bucket, String flowLogsS3Prefix) {
        AcceleratorAttributes stored = describeAcceleratorAttributes(acceleratorArn);
        AcceleratorAttributes updated = new AcceleratorAttributes();
        updated.setFlowLogsEnabled(flowLogsEnabled != null ? flowLogsEnabled : stored.getFlowLogsEnabled());
        updated.setFlowLogsS3Bucket(flowLogsS3Bucket != null ? flowLogsS3Bucket : stored.getFlowLogsS3Bucket());
        updated.setFlowLogsS3Prefix(flowLogsS3Prefix != null ? flowLogsS3Prefix : stored.getFlowLogsS3Prefix());
        if (Boolean.TRUE.equals(updated.getFlowLogsEnabled())
                && (updated.getFlowLogsS3Bucket() == null || updated.getFlowLogsS3Bucket().isBlank())) {
            throw new AwsException("InvalidArgumentException",
                    "FlowLogsS3Bucket is required when FlowLogsEnabled is true.", 400);
        }
        acceleratorAttributes.put(acceleratorArn, updated);
        return updated;
    }

    public Listener createListener(String acceleratorArn, List<PortRange> portRanges, String protocol,
                                   String clientAffinity) {
        describeAccelerator(acceleratorArn);
        validatePortRanges(portRanges);
        requireArgument(protocol, "Protocol");
        requireProtocol(protocol);
        requireClientAffinity(clientAffinity);

        Listener listener = new Listener();
        listener.setListenerArn(acceleratorArn + LISTENER_SEGMENT + randomId(8));
        listener.setPortRanges(portRanges);
        listener.setProtocol(protocol);
        listener.setClientAffinity(clientAffinity != null ? clientAffinity : "NONE");

        listeners.put(listener.getListenerArn(), listener);
        LOG.infov("Created Global Accelerator listener: {0}", listener.getListenerArn());
        return listener;
    }

    public Listener describeListener(String listenerArn) {
        requireArgument(listenerArn, "ListenerArn");
        return listeners.get(listenerArn)
                .orElseThrow(() -> new AwsException("ListenerNotFoundException",
                        "Listener " + listenerArn + " does not exist.", 400));
    }

    public Listener updateListener(String listenerArn, List<PortRange> portRanges, String protocol,
                                   String clientAffinity) {
        Listener listener = describeListener(listenerArn);
        if (portRanges != null && !portRanges.isEmpty()) {
            validatePortRanges(portRanges);
            listener.setPortRanges(portRanges);
        }
        if (protocol != null) {
            requireProtocol(protocol);
            listener.setProtocol(protocol);
        }
        if (clientAffinity != null) {
            requireClientAffinity(clientAffinity);
            listener.setClientAffinity(clientAffinity);
        }
        listeners.put(listenerArn, listener);
        return listener;
    }

    public void deleteListener(String listenerArn) {
        describeListener(listenerArn);
        if (!endpointGroupsOf(listenerArn).isEmpty()) {
            throw new AwsException("AssociatedEndpointGroupFoundException",
                    "The listener has associated endpoint groups and cannot be deleted.", 400);
        }
        listeners.delete(listenerArn);
        tags.delete(listenerArn);
        LOG.infov("Deleted Global Accelerator listener: {0}", listenerArn);
    }

    public List<Listener> listListeners(String acceleratorArn) {
        describeAccelerator(acceleratorArn);
        return listenersOf(acceleratorArn);
    }

    public PaginatedResult<Listener> listListeners(String acceleratorArn, Integer maxResults, String nextToken) {
        checkPageRequest(maxResults, nextToken);
        describeAccelerator(acceleratorArn);
        return Pagination.paginate(listenersOf(acceleratorArn), listener -> idOf(listener.getListenerArn()),
                pageSize(maxResults), nextToken, "ListListeners:" + idOf(acceleratorArn),
                GlobalAcceleratorService::invalidNextToken);
    }

    public synchronized EndpointGroup createEndpointGroup(
            String listenerArn, String endpointGroupRegion, JsonNode endpointConfigurations,
            Float trafficDialPercentage, Integer healthCheckPort, String healthCheckProtocol, String healthCheckPath,
            Integer healthCheckIntervalSeconds, Integer thresholdCount, List<PortOverride> portOverrides) {
        Listener listener = describeListener(listenerArn);
        requireArgument(endpointGroupRegion, "EndpointGroupRegion");
        validateHealthCheck(healthCheckProtocol, healthCheckPort, healthCheckIntervalSeconds, thresholdCount);
        validateHealthCheckPath(healthCheckPath);
        validateTrafficDial(trafficDialPercentage);
        validatePortOverrides(portOverrides);
        boolean regionTaken = endpointGroupsOf(listenerArn).stream()
                .anyMatch(group -> endpointGroupRegion.equals(group.getEndpointGroupRegion()));
        if (regionTaken) {
            throw new AwsException("EndpointGroupAlreadyExistsException",
                    "An endpoint group for Region " + endpointGroupRegion + " already exists on this listener.", 400);
        }

        EndpointGroup group = new EndpointGroup();
        group.setEndpointGroupArn(listenerArn + ENDPOINT_GROUP_SEGMENT + randomId(12));
        group.setEndpointGroupRegion(endpointGroupRegion);
        group.setEndpointDescriptions(toEndpointDescriptions(listenerArn, endpointConfigurations));
        group.setTrafficDialPercentage(trafficDialPercentage != null ? trafficDialPercentage : 100.0f);
        group.setHealthCheckPort(healthCheckPort != null ? healthCheckPort : defaultHealthCheckPort(listener));
        group.setHealthCheckProtocol(healthCheckProtocol != null ? healthCheckProtocol : "TCP");
        group.setHealthCheckPath(healthCheckPath != null ? healthCheckPath : "/");
        group.setHealthCheckIntervalSeconds(healthCheckIntervalSeconds != null ? healthCheckIntervalSeconds : 30);
        group.setThresholdCount(thresholdCount != null ? thresholdCount : 3);
        group.setPortOverrides(portOverrides != null ? portOverrides : new ArrayList<>());

        endpointGroups.put(group.getEndpointGroupArn(), group);
        LOG.infov("Created Global Accelerator endpoint group: {0}", group.getEndpointGroupArn());
        return group;
    }

    public EndpointGroup describeEndpointGroup(String endpointGroupArn) {
        requireArgument(endpointGroupArn, "EndpointGroupArn");
        return endpointGroups.get(endpointGroupArn)
                .orElseThrow(() -> new AwsException("EndpointGroupNotFoundException",
                        "Endpoint group " + endpointGroupArn + " does not exist.", 400));
    }

    public synchronized EndpointGroup updateEndpointGroup(
            String endpointGroupArn, JsonNode endpointConfigurations, Float trafficDialPercentage,
            Integer healthCheckPort, String healthCheckProtocol, String healthCheckPath,
            Integer healthCheckIntervalSeconds, Integer thresholdCount, List<PortOverride> portOverrides) {
        EndpointGroup group = describeEndpointGroup(endpointGroupArn);
        validateHealthCheck(healthCheckProtocol, healthCheckPort, healthCheckIntervalSeconds, thresholdCount);
        validateHealthCheckPath(healthCheckPath);
        validateTrafficDial(trafficDialPercentage);
        validatePortOverrides(portOverrides);
        if (endpointConfigurations != null && endpointConfigurations.isArray()) {
            group.setEndpointDescriptions(toEndpointDescriptions(endpointGroupArn, endpointConfigurations));
        }
        if (trafficDialPercentage != null) {
            group.setTrafficDialPercentage(trafficDialPercentage);
        }
        if (healthCheckPort != null) {
            group.setHealthCheckPort(healthCheckPort);
        }
        if (healthCheckProtocol != null) {
            group.setHealthCheckProtocol(healthCheckProtocol);
        }
        if (healthCheckPath != null) {
            group.setHealthCheckPath(healthCheckPath);
        }
        if (healthCheckIntervalSeconds != null) {
            group.setHealthCheckIntervalSeconds(healthCheckIntervalSeconds);
        }
        if (thresholdCount != null) {
            group.setThresholdCount(thresholdCount);
        }
        if (portOverrides != null) {
            group.setPortOverrides(portOverrides);
        }
        endpointGroups.put(endpointGroupArn, group);
        return group;
    }

    public synchronized void deleteEndpointGroup(String endpointGroupArn) {
        describeEndpointGroup(endpointGroupArn);
        endpointGroups.delete(endpointGroupArn);
        tags.delete(endpointGroupArn);
        LOG.infov("Deleted Global Accelerator endpoint group: {0}", endpointGroupArn);
    }

    public List<EndpointGroup> listEndpointGroups(String listenerArn) {
        describeListener(listenerArn);
        return endpointGroupsOf(listenerArn);
    }

    public PaginatedResult<EndpointGroup> listEndpointGroups(String listenerArn, Integer maxResults,
                                                             String nextToken) {
        checkPageRequest(maxResults, nextToken);
        describeListener(listenerArn);
        return Pagination.paginate(endpointGroupsOf(listenerArn), group -> idOf(group.getEndpointGroupArn()),
                pageSize(maxResults), nextToken, "ListEndpointGroups:" + idOf(listenerArn),
                GlobalAcceleratorService::invalidNextToken);
    }

    public synchronized EndpointGroup addEndpoints(String endpointGroupArn, JsonNode endpointConfigurations) {
        EndpointGroup group = describeEndpointGroup(endpointGroupArn);
        if (endpointConfigurations == null || !endpointConfigurations.isArray()) {
            throw new AwsException("InvalidArgumentException", "EndpointConfigurations is required.", 400);
        }
        List<EndpointDescription> merged = new ArrayList<>(group.getEndpointDescriptions());
        for (EndpointDescription added : toEndpointDescriptions(endpointGroupArn, endpointConfigurations)) {
            merged.removeIf(existing -> existing.getEndpointId() != null
                    && existing.getEndpointId().equals(added.getEndpointId()));
            merged.add(added);
        }
        group.setEndpointDescriptions(merged);
        endpointGroups.put(endpointGroupArn, group);
        return group;
    }

    public synchronized void removeEndpoints(String endpointGroupArn, List<String> endpointIds) {
        EndpointGroup group = describeEndpointGroup(endpointGroupArn);
        if (endpointIds == null || endpointIds.isEmpty()) {
            throw new AwsException("InvalidArgumentException", "EndpointIdentifiers is required.", 400);
        }
        List<EndpointDescription> remaining = new ArrayList<>(group.getEndpointDescriptions());
        remaining.removeIf(endpoint -> endpointIds.contains(endpoint.getEndpointId()));
        group.setEndpointDescriptions(remaining);
        endpointGroups.put(endpointGroupArn, group);
    }

    public synchronized CrossAccountAttachment createCrossAccountAttachment(
            String token, String name, List<String> principals, List<AttachmentResource> resources,
            Map<String, String> requestTags) {
        Optional<CrossAccountAttachment> replayed = attachments.createdWith(token);
        if (replayed.isPresent()) {
            return replayed.get();
        }
        CrossAccountAttachment attachment = attachments.create(token, name, principals, resources);
        tags.put(attachment.attachmentArn(),
                requestTags != null ? new LinkedHashMap<>(requestTags) : new LinkedHashMap<>());
        return attachment;
    }

    public CrossAccountAttachment describeCrossAccountAttachment(String attachmentArn) {
        return attachments.describe(attachmentArn);
    }

    /** Changes an attachment, and takes the endpoints only it permitted from the accelerators that lose them. */
    public synchronized CrossAccountAttachment updateCrossAccountAttachment(
            String attachmentArn, String name, List<String> addPrincipals, List<String> removePrincipals,
            List<AttachmentResource> addResources, List<AttachmentResource> removeResources) {
        CrossAccountAttachment before = attachments.describe(attachmentArn);
        CrossAccountAttachment updated = attachments.update(attachmentArn, name, addPrincipals, removePrincipals,
                addResources, removeResources);
        if (!updated.principals().containsAll(before.principals())
                || !updated.resources().containsAll(before.resources())) {
            removeRevokedEndpoints(before);
        }
        return updated;
    }

    public synchronized void deleteCrossAccountAttachment(String attachmentArn) {
        CrossAccountAttachment before = attachments.describe(attachmentArn);
        attachments.delete(attachmentArn);
        tags.delete(attachmentArn);
        removeRevokedEndpoints(before);
    }

    PaginatedResult<CrossAccountAttachment> listCrossAccountAttachments(Integer maxResults, String nextToken) {
        return attachments.list(maxResults, nextToken);
    }

    PaginatedResult<CrossAccountAttachments.SharedResource> listCrossAccountResources(
            String owner, String acceleratorArn, Integer maxResults, String nextToken) {
        if (acceleratorArn != null) {
            describeAccelerator(acceleratorArn);
        }
        return attachments.listResources(owner, acceleratorArn, maxResults, nextToken);
    }

    public List<String> listCrossAccountResourceAccounts() {
        return attachments.listOwners();
    }

    /** Removes, in every account, the endpoints that only {@code before} permitted. */
    private void removeRevokedEndpoints(CrossAccountAttachment before) {
        for (AccountAwareStorageBackend.AccountEntry<EndpointGroup> entry
                : AccountAwareStorageBackend.entriesOnceInEveryAccount(endpointGroups,
                        regionResolver.getDefaultAccountId(), key -> true)) {
            EndpointGroup group = entry.value();
            List<EndpointDescription> kept = new ArrayList<>(group.getEndpointDescriptions());
            if (kept.removeIf(endpoint -> attachments.isRevoked(before, entry.accountId(),
                    acceleratorArnOf(group.getEndpointGroupArn()), endpoint.getEndpointId()))) {
                group.setEndpointDescriptions(kept);
                AccountAwareStorageBackend.putInRecordAccount(endpointGroups, entry.accountId(), entry.key(), group);
            }
        }
    }

    /** The accelerator a listener or an endpoint group belongs to. */
    private static String acceleratorArnOf(String childArn) {
        return childArn.substring(0, childArn.indexOf(LISTENER_SEGMENT));
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        requireResourceExists(resourceArn);
        return tags.get(resourceArn).orElseGet(LinkedHashMap::new);
    }

    /**
     * Stores a new map holding the resource's tags and {@code newTags}. Tag calls run one at a time, so two of them
     * never lose one's tags.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> newTags) {
        requireResourceExists(resourceArn);
        if (newTags == null || newTags.isEmpty()) {
            throw new AwsException("InvalidArgumentException", "Tags is required.", 400);
        }
        Map<String, String> existing = new LinkedHashMap<>(tags.get(resourceArn).orElseGet(LinkedHashMap::new));
        existing.putAll(newTags);
        tags.put(resourceArn, existing);
    }

    /** Stores a new map without {@code tagKeys}, one tag call at a time, as {@link #tagResource}. */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys) {
        requireResourceExists(resourceArn);
        if (tagKeys == null || tagKeys.isEmpty()) {
            throw new AwsException("InvalidArgumentException", "TagKeys is required.", 400);
        }
        Map<String, String> existing = new LinkedHashMap<>(tags.get(resourceArn).orElseGet(LinkedHashMap::new));
        tagKeys.forEach(existing::remove);
        tags.put(resourceArn, existing);
    }

    @Override
    public String namespace() {
        return "globalaccelerator";
    }

    /** A request names an accelerator, a listener or an endpoint group by its ARN: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the accelerator, the listener or the endpoint group whose ARN is {@code arn}, in the request's
     * account, where the tag handlers read: an ARN of another account names none. The resource is found in place under
     * the ARN itself, which it and its tags are stored under, as the tag handlers find it, a resource stored before
     * storage was account-aware included, so tags left for a resource since deleted read nothing. A cross-account
     * attachment's ARN reads nothing, Floci holding none. Tag calls store a new map, so the read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "globalaccelerator")) {
            return Map.of();
        }
        String account = regionResolver.getAccountId();
        if (!AwsArnUtils.parse(arn).accountId().equals(account)) {
            return Map.of();
        }
        StorageBackend<String, ?> resources = arn.contains(ENDPOINT_GROUP_SEGMENT) ? endpointGroups
                : arn.contains(LISTENER_SEGMENT) ? listeners
                : arn.contains(ATTACHMENT_SEGMENT) ? attachments.store() : accelerators;
        if (AccountAwareStorageBackend.readInAccount(resources, account, arn).isEmpty()) {
            return Map.of();
        }
        return new LinkedHashMap<>(AccountAwareStorageBackend.readInAccount(tags, account, arn).orElse(Map.of()));
    }

    private List<Listener> listenersOf(String acceleratorArn) {
        return listeners.scan(key -> key.startsWith(acceleratorArn + LISTENER_SEGMENT));
    }

    private List<EndpointGroup> endpointGroupsOf(String listenerArn) {
        return endpointGroups.scan(key -> key.startsWith(listenerArn + ENDPOINT_GROUP_SEGMENT));
    }

    /**
     * A listing cursor carries ids, not ARNs. Two full ARNs inside one token run past the 255 characters
     * the API allows for {@code NextToken}, so the longest listing would refuse the token it just issued.
     * Every ARN of one parent shares that parent's prefix, so ordering the children by their own id orders
     * them the same way their ARNs would.
     */
    private static String idOf(String arn) {
        return AwsArnUtils.parse(arn).resourceId();
    }

    /**
     * Bounds the three list operations share: the API model declares {@code MaxResults} from 1 to 100
     * and an opaque {@code NextToken} of at most 255 characters, and both violations surface as the
     * operation's own exception rather than a generic malformed-request error.
     */
    private static void checkPageRequest(Integer maxResults, String nextToken) {
        if (maxResults != null && (maxResults < 1 || maxResults > 100)) {
            throw new AwsException("InvalidArgumentException", "MaxResults must be between 1 and 100", 400);
        }
        if (nextToken != null && nextToken.length() > 255) {
            throw new AwsException("InvalidNextTokenException", "Invalid NextToken", 400);
        }
    }

    static int pageSize(Integer maxResults) {
        return maxResults != null ? maxResults : 10;
    }

    static AwsException invalidNextToken(String token) {
        return new AwsException("InvalidNextTokenException", "Invalid NextToken", 400);
    }

    private void requireResourceExists(String resourceArn) {
        requireArgument(resourceArn, "ResourceArn");
        if (resourceArn.contains(ENDPOINT_GROUP_SEGMENT)) {
            describeEndpointGroup(resourceArn);
        } else if (resourceArn.contains(LISTENER_SEGMENT)) {
            describeListener(resourceArn);
        } else if (resourceArn.contains(ATTACHMENT_SEGMENT)) {
            attachments.describe(resourceArn);
        } else {
            describeAccelerator(resourceArn);
        }
    }

    private static Integer defaultHealthCheckPort(Listener listener) {
        for (PortRange range : listener.getPortRanges()) {
            if (range.getFromPort() != null) {
                return range.getFromPort();
            }
        }
        return null;
    }

    /** The endpoints of a request on the listener or endpoint group {@code parentArn} names. */
    private List<EndpointDescription> toEndpointDescriptions(String parentArn, JsonNode endpointConfigurations) {
        List<EndpointDescription> descriptions = new ArrayList<>();
        if (endpointConfigurations == null || !endpointConfigurations.isArray()) {
            return descriptions;
        }
        requireAtMost(endpointConfigurations.size(), MAX_ENDPOINT_CONFIGURATIONS, "EndpointConfigurations");
        for (JsonNode configuration : endpointConfigurations) {
            EndpointDescription description = new EndpointDescription();
            String endpointId = JsonNodes.asText(configuration.path("EndpointId"), null);
            if (endpointId == null || endpointId.isBlank()) {
                throw new AwsException("InvalidArgumentException",
                        "EndpointId is required on every endpoint configuration.", 400);
            }
            attachments.requirePermitted(JsonNodes.asText(configuration.path("AttachmentArn"), null),
                    acceleratorArnOf(parentArn), endpointId);
            description.setEndpointId(endpointId);
            description.setWeight(configuration.has("Weight")
                    ? requireWeight(JsonNodes.asInt(configuration.get("Weight"), 0))
                    : 128);
            description.setClientIpPreservationEnabled(configuration.has("ClientIPPreservationEnabled")
                    ? JsonNodes.asBoolean(configuration.get("ClientIPPreservationEnabled"), false)
                    : endpointId.contains(":loadbalancer/app/"));
            description.setHealthState(HEALTH_STATE_HEALTHY);
            descriptions.add(description);
        }
        return descriptions;
    }

    private static int requireWeight(int weight) {
        if (weight < 0 || weight > 255) {
            throw new AwsException("InvalidArgumentException", "Weight must be between 0 and 255.", 400);
        }
        return weight;
    }

    private static void validatePortRanges(List<PortRange> portRanges) {
        if (portRanges == null || portRanges.isEmpty()) {
            throw new AwsException("InvalidArgumentException", "PortRanges is required.", 400);
        }
        requireAtMost(portRanges.size(), MAX_PORT_RANGES, "PortRanges");
        for (PortRange range : portRanges) {
            Integer from = range.getFromPort();
            Integer to = range.getToPort();
            if (from == null || to == null || from < 1 || to > 65535 || from > to) {
                throw new AwsException("InvalidPortRangeException",
                        "The port range is not valid. FromPort must be between 1 and ToPort, "
                                + "and ToPort must not exceed 65535.", 400);
            }
        }
    }

    private static void validatePortOverrides(List<PortOverride> portOverrides) {
        if (portOverrides == null) {
            return;
        }
        requireAtMost(portOverrides.size(), MAX_PORT_OVERRIDES, "PortOverrides");
        for (PortOverride override : portOverrides) {
            if (!isPort(override.getListenerPort()) || !isPort(override.getEndpointPort())) {
                throw new AwsException("InvalidPortRangeException",
                        "A port override must carry a ListenerPort and an EndpointPort between 1 and 65535.", 400);
            }
        }
    }

    private static boolean isPort(Integer port) {
        return port != null && port >= 1 && port <= 65535;
    }

    private static void validateHealthCheck(String healthCheckProtocol, Integer healthCheckPort,
                                            Integer healthCheckIntervalSeconds, Integer thresholdCount) {
        if (healthCheckProtocol != null && !HEALTH_CHECK_PROTOCOLS.contains(healthCheckProtocol)) {
            throw new AwsException("InvalidArgumentException",
                    "HealthCheckProtocol must be TCP, HTTP or HTTPS.", 400);
        }
        if (healthCheckPort != null && !isPort(healthCheckPort)) {
            throw new AwsException("InvalidArgumentException",
                    "HealthCheckPort must be between 1 and 65535.", 400);
        }
        if (healthCheckIntervalSeconds != null
                && (healthCheckIntervalSeconds < 10 || healthCheckIntervalSeconds > 30)) {
            throw new AwsException("InvalidArgumentException",
                    "HealthCheckIntervalSeconds must be between 10 and 30.", 400);
        }
        if (thresholdCount != null && (thresholdCount < 1 || thresholdCount > 10)) {
            throw new AwsException("InvalidArgumentException",
                    "ThresholdCount must be between 1 and 10.", 400);
        }
    }

    private static void validateHealthCheckPath(String healthCheckPath) {
        if (healthCheckPath == null) {
            return;
        }
        if (healthCheckPath.length() > MAX_HEALTH_CHECK_PATH_LENGTH) {
            throw new AwsException("InvalidArgumentException",
                    "HealthCheckPath must not exceed " + MAX_HEALTH_CHECK_PATH_LENGTH + " characters.", 400);
        }
        if (!HEALTH_CHECK_PATH_PATTERN.matcher(healthCheckPath).matches()) {
            throw new AwsException("InvalidArgumentException",
                    "HealthCheckPath must begin with / and contain only URL path characters.", 400);
        }
    }

    private static void validateIpAddresses(List<String> ipAddresses) {
        if (ipAddresses == null) {
            return;
        }
        requireAtMost(ipAddresses.size(), MAX_IP_ADDRESSES, "IpAddresses");
    }

    private static void requireAtMost(int size, int max, String field) {
        if (size > max) {
            throw new AwsException("InvalidArgumentException",
                    field + " must not contain more than " + max + " members.", 400);
        }
    }

    private static void validateTrafficDial(Float trafficDialPercentage) {
        if (trafficDialPercentage != null && (trafficDialPercentage < 0f || trafficDialPercentage > 100f)) {
            throw new AwsException("InvalidArgumentException",
                    "TrafficDialPercentage must be between 0 and 100.", 400);
        }
    }

    private static void requireIpAddressType(String ipAddressType) {
        if (!IP_ADDRESS_TYPES.contains(ipAddressType)) {
            throw new AwsException("InvalidArgumentException", "IpAddressType must be IPV4 or DUAL_STACK.", 400);
        }
    }

    private static void requireProtocol(String protocol) {
        if (!PROTOCOLS.contains(protocol)) {
            throw new AwsException("InvalidArgumentException", "Protocol must be TCP or UDP.", 400);
        }
    }

    private static void requireClientAffinity(String clientAffinity) {
        if (clientAffinity != null && !CLIENT_AFFINITIES.contains(clientAffinity)) {
            throw new AwsException("InvalidArgumentException", "ClientAffinity must be NONE or SOURCE_IP.", 400);
        }
    }

    private static List<IpSet> buildIpSets(String ipAddressType, List<String> requestedIpv4Addresses) {
        List<IpSet> ipSets = new ArrayList<>();
        IpSet ipv4 = new IpSet();
        ipv4.setIpFamily("IPv4");
        ipv4.setIpAddressFamily("IPv4");
        ipv4.setIpAddresses(staticIpv4Addresses(requestedIpv4Addresses));
        ipSets.add(ipv4);

        if ("DUAL_STACK".equals(ipAddressType)) {
            IpSet ipv6 = new IpSet();
            ipv6.setIpFamily("IPv6");
            ipv6.setIpAddressFamily("IPv6");
            ipv6.setIpAddresses(List.of(randomIpv6(), randomIpv6()));
            ipSets.add(ipv6);
        }
        return ipSets;
    }

    private static List<String> firstIpv4Addresses(Accelerator accelerator) {
        return accelerator.getIpSets().stream()
                .filter(set -> "IPv4".equals(set.getIpAddressFamily()))
                .findFirst()
                .map(IpSet::getIpAddresses)
                .orElseGet(ArrayList::new);
    }

    /**
     * Global Accelerator assigns two static IPv4 addresses per accelerator, drawn from the
     * ranges it advertises. A caller that brought its own address pool (BYOIP) may pin one or
     * both, in which case the request wins and any shortfall is filled from the service pool.
     */
    private static List<String> staticIpv4Addresses(List<String> requested) {
        List<String> addresses = new ArrayList<>();
        if (requested != null) {
            requested.stream().filter(address -> address != null && !address.isBlank()).forEach(addresses::add);
        }
        String[] pools = {"75.2", "99.83"};
        int poolIndex = 0;
        while (addresses.size() < 2) {
            addresses.add(pools[poolIndex % pools.length] + "."
                    + ThreadLocalRandom.current().nextInt(256) + "."
                    + ThreadLocalRandom.current().nextInt(256));
            poolIndex++;
        }
        return addresses;
    }

    private static String randomIpv6() {
        StringBuilder address = new StringBuilder("2600:9000:a400");
        for (int group = 0; group < 5; group++) {
            address.append(':').append(randomHex(4));
        }
        return address.toString();
    }

    private static AcceleratorAttributes defaultAttributes() {
        AcceleratorAttributes attributes = new AcceleratorAttributes();
        attributes.setFlowLogsEnabled(false);
        return attributes;
    }

    private static void requireArgument(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new AwsException("InvalidArgumentException", field + " is required.", 400);
        }
    }

    private static String randomId(int length) {
        StringBuilder id = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            id.append(ID_ALPHABET.charAt(ThreadLocalRandom.current().nextInt(ID_ALPHABET.length())));
        }
        return id.toString();
    }

    private static String randomHex(int length) {
        StringBuilder hex = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            hex.append(HEX.charAt(ThreadLocalRandom.current().nextInt(HEX.length())));
        }
        return hex.toString().toLowerCase(Locale.ROOT);
    }
}

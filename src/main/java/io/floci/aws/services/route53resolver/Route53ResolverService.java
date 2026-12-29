package io.floci.aws.services.route53resolver;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Route 53 Resolver: DNS Firewall (managed + custom domain lists), resolver
 * endpoints, resolver rules, and resolver rule / VPC associations.
 *
 * <p>LZA's {@code Custom::ResolverManagedDomainList} Lambda resolves a managed
 * list's Id by Name via {@code ListFirewallDomainLists}, so the AWS-managed
 * lists must exist without any create call. Their ids are derived
 * deterministically from region+name so they are stable across restarts
 * without needing storage — this predates the rest of this class and is left
 * untouched; only custom (created) resources use the stores below.</p>
 *
 * <p>All create/update operations complete synchronously: real AWS transitions
 * resources through CREATING/UPDATING before a terminal state; this emulator
 * returns the terminal state immediately (same convention as
 * {@code ServiceCatalogService.copyProduct} and others — see CS-021).</p>
 */
@ApplicationScoped
public class Route53ResolverService {

    private static final Logger LOG = Logger.getLogger(Route53ResolverService.class);

    public static final String MANAGED_OWNER_NAME = "Route 53 Resolver DNS Firewall";

    /**
     * Route 53 Resolver models two error vocabularies, and which one applies is per-operation.
     * The resolver endpoint / rule / association operations list the singular
     * {@code InvalidParameterException}; the later DNS Firewall operations list
     * {@code ValidationException} and do not model {@code InvalidParameterException} at all
     * (see {@code CreateFirewallDomainList} and {@code ListFirewallDomainLists} in botocore's
     * route53resolver/2018-04-01 model). The plural {@code InvalidParametersException} this
     * service used to raise belongs to Service Catalog and exists nowhere in this model.
     */
    private static final String INVALID_PARAMETER = "InvalidParameterException";
    /** The DNS Firewall family's parameter-rejection error. See {@link #INVALID_PARAMETER}. */
    private static final String VALIDATION = "ValidationException";

    private static final int MAX_DOMAINS_PER_UPDATE = 1000;

    /** The modelled {@code ResourceType} member the DNS Firewall errors carry for a domain list. */
    private static final Map<String, Object> DOMAIN_LIST_TYPE = Map.of("ResourceType", "FirewallDomainList");

    /**
     * A domain specification: an optional leading asterisk (which may be followed by a dot), then dot-separated labels
     * of letters, digits, hyphens and underscores, optionally rooted with a trailing dot; or a bare asterisk, which
     * matches every domain.
     */
    private static final Pattern FIREWALL_DOMAIN = Pattern.compile(
            "\\*|(\\*\\.?)?[A-Za-z0-9_-]{1,63}(\\.[A-Za-z0-9_-]{1,63})*\\.?");

    /** The ListResolverRules filter names, lower-cased without underscores, and the rule field each one reads. */
    private static final Map<String, String> RULE_FILTER_FIELDS = Map.of(
            "creatorrequestid", "CreatorRequestId",
            "domainname", "DomainName",
            "name", "Name",
            "resolverendpointid", "ResolverEndpointId",
            "status", "Status",
            "type", "RuleType");

    /** The config fields the DNSSEC listing filters on, keyed as the normalized filter name. */
    private static final Map<String, String> DNSSEC_FILTER_FIELDS = Map.of(
            "id", "Id",
            "ownerid", "OwnerId",
            "resourceid", "ResourceId",
            "validationstatus", "ValidationStatus");

    /** The endpoint fields the endpoint listing filters on, keyed as the normalized filter name. */
    private static final Map<String, String> ENDPOINT_FILTER_FIELDS = Map.of(
            "creatorrequestid", "CreatorRequestId",
            "direction", "Direction",
            "hostvpcid", "HostVPCId",
            "ipaddresscount", "IpAddressCount",
            "name", "Name",
            "securitygroupids", "SecurityGroupIds",
            "status", "Status");

    /** The association fields the association listing filters on, keyed as the normalized filter name. */
    private static final Map<String, String> ASSOCIATION_FILTER_FIELDS = Map.of(
            "name", "Name",
            "resolverruleid", "ResolverRuleId",
            "status", "Status",
            "vpcid", "VPCId");

    /** The AWS-managed domain lists available in commercial regions. */
    static final List<String> AWS_MANAGED_DOMAIN_LIST_NAMES = List.of(
            "AWSManagedDomainsAggregateThreatList",
            "AWSManagedDomainsAmazonGuardDutyThreatList",
            "AWSManagedDomainsBotnetCommandandControl",
            "AWSManagedDomainsMalwareDomainList");

    /** botocore {@code RuleTypeOption}. */
    private static final List<String> RULE_TYPES = List.of("FORWARD", "SYSTEM", "RECURSIVE", "DELEGATE");

    /** botocore {@code ResolverEndpointType}. */
    private static final List<String> ENDPOINT_TYPES = List.of("IPV6", "IPV4", "DUALSTACK");

    public record FirewallDomainList(String id, String arn, String name, String managedOwnerName) {
    }

    private final StorageBackend<String, ObjectNode> domainListStore;
    private final StorageBackend<String, ObjectNode> endpointStore;
    private final StorageBackend<String, ObjectNode> ruleStore;
    private final StorageBackend<String, ObjectNode> ruleAssociationStore;
    private final StorageBackend<String, ObjectNode> dnssecConfigStore;
    /**
     * The {@code IpAddressRequests} each endpoint was created with, keyed by endpoint id.
     * Kept beside the endpoint rather than on it: the modeled {@code ResolverEndpoint} shape
     * carries {@code IpAddressCount} and no IP list, and the handlers return the stored node
     * verbatim, so holding the addresses on the resource would put an unmodeled member on the
     * wire. Read by the CreatorRequestId conflict check and ListResolverEndpointIpAddresses.
     * Also holds the endpoint's region and, in {@code NetworkInterfaces}, the EC2 interface
     * behind each address (see {@link #createEndpointInterfaces}).
     */
    private final StorageBackend<String, ObjectNode> endpointIpRequestStore;
    /**
     * Tags keyed by resource ARN, each an object of key to value. Kept apart from the resources
     * for the same reason as {@link #endpointIpRequestStore}: none of the modeled resource
     * shapes carries {@code Tags}, and the handlers return stored nodes verbatim.
     */
    private final StorageBackend<String, ObjectNode> tagStore;
    private final ObjectMapper objectMapper;
    /** Null only in hermetic tests built without one; subnets are then treated as unknown. */
    private final Ec2Service ec2Service;

    @Inject
    public Route53ResolverService(StorageFactory storageFactory, ObjectMapper objectMapper, Ec2Service ec2Service) {
        this.domainListStore = storageFactory.create("route53resolver", "route53resolver-domain-lists.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.endpointStore = storageFactory.create("route53resolver", "route53resolver-endpoints.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.ruleStore = storageFactory.create("route53resolver", "route53resolver-rules.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.ruleAssociationStore = storageFactory.create("route53resolver",
                "route53resolver-rule-associations.json", new TypeReference<Map<String, ObjectNode>>() {});
        this.dnssecConfigStore = storageFactory.create("route53resolver",
                "route53resolver-dnssec-configs.json", new TypeReference<Map<String, ObjectNode>>() {});
        this.endpointIpRequestStore = storageFactory.create("route53resolver",
                "route53resolver-endpoint-ip-requests.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.tagStore = storageFactory.create("route53resolver", "route53resolver-tags.json",
                new TypeReference<Map<String, ObjectNode>>() {});
        this.objectMapper = objectMapper;
        this.ec2Service = ec2Service;
    }

    // Package-private for hermetic tests: pass in-memory StorageBackends directly, so a test
    // can put a store into a state the public API cannot produce (e.g. an endpoint whose
    // IpAddressRequests record is missing).
    Route53ResolverService(StorageBackend<String, ObjectNode> domainListStore,
                           StorageBackend<String, ObjectNode> endpointStore,
                           StorageBackend<String, ObjectNode> ruleStore,
                           StorageBackend<String, ObjectNode> ruleAssociationStore,
                           StorageBackend<String, ObjectNode> dnssecConfigStore,
                           StorageBackend<String, ObjectNode> endpointIpRequestStore,
                           StorageBackend<String, ObjectNode> tagStore,
                           ObjectMapper objectMapper) {
        this(domainListStore, endpointStore, ruleStore, ruleAssociationStore, dnssecConfigStore,
                endpointIpRequestStore, tagStore,
                objectMapper, null);
    }

    Route53ResolverService(StorageBackend<String, ObjectNode> domainListStore,
                           StorageBackend<String, ObjectNode> endpointStore,
                           StorageBackend<String, ObjectNode> ruleStore,
                           StorageBackend<String, ObjectNode> ruleAssociationStore,
                           StorageBackend<String, ObjectNode> dnssecConfigStore,
                           StorageBackend<String, ObjectNode> endpointIpRequestStore,
                           StorageBackend<String, ObjectNode> tagStore,
                           ObjectMapper objectMapper, Ec2Service ec2Service) {
        this.domainListStore = domainListStore;
        this.endpointStore = endpointStore;
        this.ruleStore = ruleStore;
        this.ruleAssociationStore = ruleAssociationStore;
        this.dnssecConfigStore = dnssecConfigStore;
        this.endpointIpRequestStore = endpointIpRequestStore;
        this.tagStore = tagStore;
        this.objectMapper = objectMapper;
        this.ec2Service = ec2Service;
    }

    public List<FirewallDomainList> listFirewallDomainLists(String region) {
        return AWS_MANAGED_DOMAIN_LIST_NAMES.stream()
                .map(name -> managedList(region, name))
                .toList();
    }

    public FirewallDomainList getFirewallDomainList(String region, String id) {
        for (FirewallDomainList list : listFirewallDomainLists(region)) {
            if (list.id().equals(id)) {
                return list;
            }
        }
        throw new AwsException("ResourceNotFoundException", "Firewall domain list not found: " + id, 404);
    }

    // ---------- Custom firewall domain lists ----------

    public synchronized ObjectNode createFirewallDomainList(JsonNode request, String region, String accountId) {
        String name = requireText(request, "Name", VALIDATION);
        JsonNode tags = validatedTags(request.get("Tags"), VALIDATION);
        Optional<ObjectNode> replay = replayOf(domainListStore, request, region);
        if (replay.isPresent()) {
            return publicView(replay.get());
        }
        String id = id("rslvr-fdl");
        ObjectNode list = objectMapper.createObjectNode();
        list.put("Id", id);
        list.put("Arn", AwsArnUtils.Arn.of("route53resolver", region, accountId, "firewall-domain-list/" + id).toString());
        list.put("Name", name);
        list.put("DomainCount", 0);
        list.put("Status", "COMPLETE");
        list.put("CreatorRequestId", text(request, "CreatorRequestId"));
        list.put("ManagedOwnerName", (String) null);
        list.put("CreationTime", Instant.now().toString());
        list.put("ModificationTime", Instant.now().toString());
        domainListStore.put(id, list);
        putTags(list, tags);
        return publicView(list);
    }

    public synchronized ObjectNode deleteFirewallDomainList(String id, String region) {
        ObjectNode list = customDomainList(id, region);
        domainListStore.delete(id);
        tagStore.delete(text(list, "Arn"));
        ObjectNode result = publicView(list);
        result.put("Status", "DELETING");
        return result;
    }

    public List<ObjectNode> listCustomFirewallDomainLists(String region) {
        return recordsIn(domainListStore, region).stream().map(Route53ResolverService::publicView).toList();
    }

    public Optional<ObjectNode> getCustomFirewallDomainList(String id, String region) {
        return domainListStore.get(id).filter(list -> inRegion(list, region)).map(Route53ResolverService::publicView);
    }

    /** The stored {@code Domains} are read through {@link #listFirewallDomains}, so a list's own views omit them. */
    private static ObjectNode publicView(ObjectNode list) {
        ObjectNode view = list.deepCopy();
        view.remove("Domains");
        return view;
    }

    /** A domain as AWS lists it: one trailing root dot, except the bare asterisk, which has no root to hang one on. */
    private static String storedForm(String domain) {
        String key = domainKey(domain);
        return "*".equals(key) ? key : key + ".";
    }

    private static String domainKey(String domain) {
        String lower = domain.toLowerCase(Locale.ROOT);
        return lower.endsWith(".") ? lower.substring(0, lower.length() - 1) : lower;
    }

    /**
     * Adds, removes or replaces the domains of a custom list. A domain is stored lowercased with exactly one trailing
     * root dot, as AWS lists it, and two spellings of one name ({@code Example.COM.} and {@code example.com}) are one
     * domain. The change lands at once where AWS applies it asynchronously, so the response reports {@code UPDATING}
     * and a read already sees {@code COMPLETE}; there is therefore no window in which a second update can conflict.
     * The per-request limit is checked first, then each domain's form, then the operation.
     *
     * @see <a href="https://docs.aws.amazon.com/Route53/latest/APIReference/API_UpdateFirewallDomains.html">UpdateFirewallDomains</a>
     */
    public synchronized ObjectNode updateFirewallDomains(JsonNode request, String region) {
        String id = requireText(request, "FirewallDomainListId", VALIDATION);
        String operation = requireText(request, "Operation", VALIDATION);
        JsonNode domains = request.get("Domains");
        if (domains == null || !domains.isArray()) {
            throw new AwsException(VALIDATION, "Domains is required", 400);
        }
        if (domains.size() > MAX_DOMAINS_PER_UPDATE) {
            throw new AwsException("LimitExceededException",
                    "Domains carries at most " + MAX_DOMAINS_PER_UPDATE + " domains per request", 400, DOMAIN_LIST_TYPE);
        }
        Map<String, String> requested = new LinkedHashMap<>();
        for (JsonNode node : domains) {
            String domain = node.isString() ? JsonNodes.asText(node) : null;
            if (domain == null || domain.isEmpty() || domain.length() > 255 || !FIREWALL_DOMAIN.matcher(domain).matches()) {
                throw new AwsException(VALIDATION, "Domains carries \"" + domain
                        + "\", which is not a domain specification", 400);
            }
            requested.putIfAbsent(domainKey(domain), storedForm(domain));
        }
        if (!List.of("ADD", "REMOVE", "REPLACE").contains(operation)) {
            throw new AwsException(VALIDATION, "Operation must be one of ADD, REMOVE, REPLACE", 400);
        }
        ObjectNode list = customDomainList(id, region).deepCopy();
        Map<String, String> stored = new LinkedHashMap<>();
        for (JsonNode domain : list.path("Domains")) {
            stored.put(domainKey(JsonNodes.asText(domain)), JsonNodes.asText(domain));
        }
        switch (operation) {
            case "ADD" -> requested.forEach(stored::putIfAbsent);
            case "REMOVE" -> stored.keySet().removeAll(requested.keySet());
            default -> {
                stored.clear();
                stored.putAll(requested);
            }
        }
        ArrayNode updated = list.putArray("Domains");
        stored.values().forEach(updated::add);
        list.put("DomainCount", stored.size());
        list.put("ModificationTime", Instant.now().toString());
        domainListStore.put(id, list);
        ObjectNode result = objectMapper.createObjectNode();
        result.put("Id", id);
        result.put("Name", text(list, "Name"));
        result.put("Status", "UPDATING");
        return result;
    }

    /**
     * One page of a custom list's domains. {@link Pagination} orders a listing by its cursor, so the domains come back
     * alphabetically, not in the order they were added. The domains of an AWS-managed list are not the caller's to
     * read, which is {@code AccessDeniedException}; a token the listing did not mint is {@code ValidationException},
     * the only token error this operation models.
     */
    public synchronized ObjectNode listFirewallDomains(JsonNode request, String region) {
        String id = requireText(request, "FirewallDomainListId", VALIDATION);
        JsonNode max = request.get("MaxResults");
        if (max != null && !max.isNull() && (!max.isIntegralNumber() || !JsonNodes.canConvertToInt(max) || JsonNodes.intValue(max) < 1
                || JsonNodes.intValue(max) > 5000)) {
            throw new AwsException(VALIDATION, "MaxResults must be an integer between 1 and 5000", 400);
        }
        if (listFirewallDomainLists(region).stream().anyMatch(managed -> managed.id().equals(id))) {
            throw new AwsException("AccessDeniedException", "You don't have a permission to list the domains inside a "
                    + "Route 53 Resolver DNS Firewall managed list.", 400);
        }
        String nextToken = text(request, "NextToken");
        if (nextToken != null && nextToken.isEmpty()) {
            throw new AwsException(VALIDATION, "The NextToken you provided was not issued by this service "
                    + "for this firewall domain list", 400);
        }
        ObjectNode list = customDomainList(id, region);
        List<String> domains = new ArrayList<>();
        list.path("Domains").forEach(domain -> domains.add(JsonNodes.asText(domain)));
        return page(domains, domain -> domain, max == null || max.isNull() ? 100 : JsonNodes.intValue(max),
                nextToken, "firewall-domains/" + id, "Domains", ArrayNode::add,
                token -> new AwsException(VALIDATION, "The NextToken you provided was not issued by this service "
                        + "for this firewall domain list", 400));
    }

    /** The stored custom list; AWS words its absence with the RSLVR-02025 text the shared {@code require} lacks. */
    private ObjectNode customDomainList(String id, String region) {
        return domainListStore.get(id).filter(list -> inRegion(list, region))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "[RSLVR-02025] Can\u2019t find the resource with ID \"" + id + "\".", 400, DOMAIN_LIST_TYPE));
    }

    // ---------- DNS Firewall configuration ----------

    /**
     * The DNS Firewall configuration of the VPC {@code resourceId}. AWS answers this for any VPC the
     * caller can see whether or not anyone has configured it: the model has no create, and
     * {@code FirewallFailOpen} reads as its documented default, {@code DISABLED}, until
     * {@code UpdateFirewallConfig} changes it. That operation is not modelled here, so nothing can
     * move the value away from the default and the configuration is derived instead of stored. Its
     * id comes from region plus VPC, so repeated reads of an untouched VPC answer with the same one,
     * as the AWS-managed domain lists derive theirs from region plus name.
     *
     * <p>A missing {@code ResourceId} is refused with {@link #VALIDATION}, which is what the DNS
     * Firewall family models. A VPC EC2 does not know is refused as not found rather than with the
     * {@code AccessDeniedException} the DNSSEC configuration reads answer there: AWS records this
     * read naming the VPC it cannot find, so the two families do not share a refusal.</p>
     *
     * @see <a href="https://docs.aws.amazon.com/Route53/latest/APIReference/API_GetFirewallConfig.html">GetFirewallConfig</a>
     */
    public ObjectNode getFirewallConfig(String resourceId, String region, String accountId) {
        if (resourceId == null || resourceId.isBlank()) {
            throw new AwsException(VALIDATION, "ResourceId is required", 400);
        }
        Vpc vpc = requireFirewallVpc(resourceId, region);
        ObjectNode config = objectMapper.createObjectNode();
        config.put("Id", "rslvr-fc-" + deterministicHex(region + "|" + resourceId, 16));
        config.put("ResourceId", resourceId);
        config.put("OwnerId", vpc != null ? vpc.getOwnerId() : accountId);
        config.put("FirewallFailOpen", "DISABLED");
        return config;
    }

    // ---------- Resolver endpoints ----------

    public synchronized ObjectNode createResolverEndpoint(JsonNode request, String region, String accountId) {
        requireText(request, "Name", INVALID_PARAMETER);
        String direction = requireText(request, "Direction", INVALID_PARAMETER);
        String idPrefix = endpointIdPrefix(direction);
        JsonNode ipAddresses = ipAddressesOf(request);
        JsonNode tags = validatedTags(request.get("Tags"), INVALID_PARAMETER);
        if (!ipAddresses.isArray() || ipAddresses.isEmpty()) {
            throw new AwsException(INVALID_PARAMETER, "IpAddresses is required", 400);
        }
        // IpAddresses is modeled list min 2 / max 20: a resolver endpoint needs at
        // least two addresses for redundancy.
        int ipAddressCount = ipAddresses.size();
        if (ipAddressCount < 2) {
            throw new AwsException(INVALID_PARAMETER,
                    "IpAddresses must contain at least two IP addresses.", 400);
        }
        if (ipAddressCount > 20) {
            throw new AwsException(INVALID_PARAMETER,
                    "IpAddresses must contain at most twenty IP addresses.", 400);
        }
        Optional<ObjectNode> replay = replayOf(endpointStore, request, region);
        if (replay.isPresent()) {
            ObjectNode existing = replay.get();
            requireReplayMatches(existing, request, "Name", "Direction", "SecurityGroupIds");
            requireSameIpRequests(existing, request, ipAddresses);
            return existing;
        }
        String id = id(idPrefix);
        ObjectNode endpoint = objectMapper.createObjectNode();
        endpoint.put("Id", id);
        endpoint.put("Arn", AwsArnUtils.Arn.of("route53resolver", region, accountId, "resolver-endpoint/" + id).toString());
        endpoint.put("Name", text(request, "Name"));
        endpoint.put("Direction", direction);
        endpoint.set("SecurityGroupIds", request.path("SecurityGroupIds").deepCopy());
        endpoint.put("IpAddressCount", ipAddresses.size());
        ArrayNode normalized = normalizedIpRequests(ipAddresses);
        Map<String, Subnet> subnets = subnetsOf(normalized, region);
        // AWS: HostVPCId is the VPC of the endpoint's subnets (first subnet in request order).
        // When EC2 knows none of them the invented vpc-<hex> is kept purely for back-compat with
        // Floci's earlier accept-any-subnet behaviour; what AWS does there is unverified.
        String hostVpc = null;
        for (JsonNode r : ipAddresses) {
            Subnet known = subnets.get(text(r, "SubnetId"));
            if (known != null) {
                hostVpc = known.getVpcId();
                break;
            }
        }
        endpoint.put("HostVPCId", hostVpc != null ? hostVpc : "vpc-" + deterministicHex(id, 8));
        endpoint.put("Status", "OPERATIONAL");
        endpoint.put("CreatorRequestId", text(request, "CreatorRequestId"));
        endpoint.put("CreationTime", Instant.now().toString());
        endpoint.put("ModificationTime", Instant.now().toString());
        // Before anything is stored, so an address EC2 refuses leaves no endpoint behind.
        ArrayNode interfaces = createEndpointInterfaces(id, normalized, subnets,
                securityGroupIdsOf(request), region);
        endpointStore.put(id, endpoint);
        ObjectNode record = objectMapper.createObjectNode();
        record.set("IpAddressRequests", normalized);
        record.put("Region", region);
        record.set("NetworkInterfaces", interfaces);
        endpointIpRequestStore.put(id, record);
        putTags(endpoint, tags);
        return endpoint.deepCopy();
    }

    private Map<String, Subnet> subnetsOf(JsonNode requests, String region) {
        List<String> ids = new ArrayList<>();
        requests.forEach(r -> {
            String subnetId = text(r, "SubnetId");
            if (subnetId != null && !ids.contains(subnetId)) {
                ids.add(subnetId);
            }
        });
        Map<String, Subnet> found = new LinkedHashMap<>();
        if (ec2Service != null && !ids.isEmpty()) {
            ec2Service.describeSubnets(region, ids, Map.of()).forEach(sn -> found.put(sn.getSubnetId(), sn));
        }
        return found;
    }

    private List<String> securityGroupIdsOf(JsonNode request) {
        List<String> ids = new ArrayList<>();
        request.path("SecurityGroupIds").forEach(sg -> ids.add(JsonNodes.asText(sg)));
        return ids;
    }

    /**
     * One EC2 network interface per address, which is how AWS backs a resolver endpoint ("Resolver
     * creates a network interface for each subnet and IP address", Route 53 developer guide), made
     * the way ECS makes an awsvpc task's: created in the address's subnet with the request's
     * {@code Ip}, or one EC2 picks, and the endpoint's security groups, then held for the service so
     * the account cannot delete it from under the endpoint. EC2's allocator then keeps instances,
     * other interfaces and other endpoints off the address, and refuses an explicit one in use.
     *
     * <p>Entries line up with {@code requests}: the interface's id and address, or null where none
     * is made, for a subnet EC2 does not know (Floci has always accepted those) or an IPv6-only
     * request. ponytail: Floci's EC2 interfaces are IPv4 only; IPv6 addresses are kept as given.
     * A refusal deletes the interfaces already made and is raised in Route 53 Resolver's codes.
     */
    private ArrayNode createEndpointInterfaces(String endpointId, JsonNode requests, Map<String, Subnet> subnets,
                                               List<String> securityGroupIds, String region) {
        ArrayNode out = objectMapper.createArrayNode();
        requests.forEach(r -> out.addNull());
        List<String> created = new ArrayList<>();
        try {
            // Explicit addresses first, so an address EC2 picks for one entry is never one that a
            // later entry asks for; the stored list keeps the request order.
            for (boolean explicitPass : new boolean[] {true, false}) {
                for (int i = 0; i < requests.size(); i++) {
                    JsonNode r = requests.get(i);
                    String subnetId = text(r, "SubnetId");
                    String ip = text(r, "Ip");
                    if ((ip != null) != explicitPass || !subnets.containsKey(subnetId)
                            || (ip == null && text(r, "Ipv6") != null)) {
                        continue;
                    }
                    NetworkInterface eni = ec2Service.createNetworkInterface(region, subnetId,
                            "Route 53 Resolver: " + endpointId, ip, List.of(), securityGroupIds, List.of());
                    created.add(eni.getNetworkInterfaceId());
                    ec2Service.holdNetworkInterfaceForService(region, eni.getNetworkInterfaceId());
                    out.set(i, objectMapper.createObjectNode()
                            .put("NetworkInterfaceId", eni.getNetworkInterfaceId())
                            .put("Ip", eni.getPrivateIpAddress()));
                }
            }
        } catch (RuntimeException e) {
            // Any failure, not only EC2's refusals, would otherwise leave the interfaces made so far.
            deleteEndpointInterfaces(region, created);
            throw e instanceof AwsException refusal ? asResolverRejection(refusal) : e;
        }
        return out;
    }

    /**
     * EC2's refusal in a code CreateResolverEndpoint models. The model names no error for an
     * address already in use or a subnet with none left, so those take InvalidRequestException
     * ("The request is invalid"); anything else EC2 refuses here (an address outside the subnet, a
     * security group it does not know) is a parameter that is not valid.
     */
    private static AwsException asResolverRejection(AwsException e) {
        String code = switch (e.getErrorCode()) {
            case "InvalidIPAddress.InUse", "InsufficientFreeAddressesInSubnet" -> "InvalidRequestException";
            default -> INVALID_PARAMETER;
        };
        return new AwsException(code, e.getMessage(), 400);
    }

    /**
     * Releases and deletes the interfaces, the way ECS tears down a task's. One that is already gone
     * is skipped silently; any other failure is logged and the rest are still deleted, so one
     * interface EC2 will not delete does not strand the others.
     */
    private void deleteEndpointInterfaces(String region, List<String> interfaceIds) {
        for (String eniId : interfaceIds) {
            try {
                ec2Service.releaseNetworkInterfaceFromService(region, eniId);
                ec2Service.deleteNetworkInterface(region, eniId);
            } catch (AwsException e) {
                if ("InvalidNetworkInterfaceID.NotFound".equals(e.getErrorCode())) {
                    // Expected: the interface is already deleted, so there is nothing left to free.
                    continue;
                }
                LOG.warnv("Could not delete network interface {0} of a Route 53 Resolver endpoint: {1}",
                        eniId, e.getMessage());
            }
        }
    }

    // Synchronized with createResolverEndpoint, which stores the endpoint before its record: a delete
    // between the two would find no interfaces to delete, and the create would then store the record.
    public synchronized ObjectNode deleteResolverEndpoint(String id, String region) {
        ObjectNode endpoint = require(endpointStore, id, "resolver endpoint", region);
        // A record written before endpoints had interfaces has no NetworkInterfaces, so none to delete.
        endpointIpRequestStore.get(id).ifPresent(record -> {
            List<String> interfaceIds = new ArrayList<>();
            record.path("NetworkInterfaces").forEach(eni -> {
                if (text(eni, "NetworkInterfaceId") != null) {
                    interfaceIds.add(text(eni, "NetworkInterfaceId"));
                }
            });
            if (ec2Service != null) {
                deleteEndpointInterfaces(text(record, "Region"), interfaceIds);
            }
        });
        endpointStore.delete(id);
        endpointIpRequestStore.delete(id);
        tagStore.delete(text(endpoint, "Arn"));
        ObjectNode result = endpoint.deepCopy();
        result.put("Status", "DELETING");
        return result;
    }

    public ObjectNode getResolverEndpoint(String id, String region) {
        return require(endpointStore, id, "resolver endpoint", region).deepCopy();
    }

    /**
     * A page of {@code region}'s resolver endpoints matching every filter of {@code filters}, resuming
     * after the endpoint {@code nextToken} names. A filter name may also be given in the legacy
     * upper-case form ({@code HOST_VPC_ID}), and a name the operation does not list filters nothing.
     */
    public ObjectNode listResolverEndpoints(JsonNode filters, JsonNode maxResults, String nextToken,
                                            String region) {
        List<ObjectNode> matching = filtered(recordsIn(endpointStore, region), filters, ENDPOINT_FILTER_FIELDS,
                field -> false);
        return page(matching, endpoint -> text(endpoint, "Id"), pageSize(maxResults), nextToken,
                "resolver-endpoints", "ResolverEndpoints", ArrayNode::add);
    }

    /**
     * The endpoint's addresses as AWS {@code IpAddressResponse} entries, built from the
     * {@code IpAddresses} recorded at create time. {@code IpId} is derived from the endpoint,
     * the entry and its position in the recorded list, so it is stable across calls. {@code Ip}
     * is the address of the EC2 interface behind the entry; an entry with no interface (see
     * {@link #createEndpointInterfaces}) has the request's {@code Ip}, or none.
     */
    public List<ObjectNode> listResolverEndpointIpAddresses(String id, String region) {
        ObjectNode endpoint = require(endpointStore, id, "resolver endpoint", region);
        // Read once, so the requests and their interfaces come from the same record.
        JsonNode record = endpointIpRequestStore.get(id).orElse(null);
        JsonNode recorded = record == null ? null : record.get("IpAddressRequests");
        // A missing record would otherwise read as an empty list beside a nonzero
        // IpAddressCount; fail loudly with the modeled InternalServiceErrorException instead.
        if (recorded == null || !recorded.isArray()) {
            throw new AwsException("InternalServiceErrorException",
                    "No IP addresses recorded for resolver endpoint: " + id, 400);
        }
        JsonNode interfaces = record.path("NetworkInterfaces");
        List<ObjectNode> addresses = new ArrayList<>();
        for (int i = 0; i < recorded.size(); i++) {
            JsonNode request = recorded.get(i);
            ObjectNode address = objectMapper.createObjectNode();
            // The index keeps repeated entries (two addresses in one subnet, both left for AWS
            // to pick) distinct; the stored list is normalised once at create, so it is stable.
            address.put("IpId", "rni-" + deterministicHex(id + "|" + i + "|" + canonicalKey(request), 17));
            String ip = text(interfaces.path(i), "Ip");
            putIfSet(address, "SubnetId", text(request, "SubnetId"));
            putIfSet(address, "Ip", ip != null ? ip : text(request, "Ip"));
            putIfSet(address, "Ipv6", text(request, "Ipv6"));
            address.put("Status", "ATTACHED");
            address.put("StatusMessage", "This IP address is operational.");
            address.set("CreationTime", endpoint.get("CreationTime"));
            address.set("ModificationTime", endpoint.get("CreationTime"));
            addresses.add(address);
        }
        return addresses;
    }

    private static void putIfSet(ObjectNode target, String field, String value) {
        if (value != null) {
            target.put(field, value);
        }
    }

    public ObjectNode updateResolverEndpoint(String id, JsonNode request, String region) {
        ObjectNode endpoint = require(endpointStore, id, "resolver endpoint", region);
        String endpointType = text(request, "ResolverEndpointType");
        if (endpointType != null) {
            requireEnum(endpointType, "ResolverEndpointType", ENDPOINT_TYPES, INVALID_PARAMETER);
        }
        copyIfPresent(request, endpoint, "Name", "ResolverEndpointType");
        endpoint.put("ModificationTime", Instant.now().toString());
        endpointStore.put(id, endpoint);
        return endpoint.deepCopy();
    }

    // ---------- Resolver rules ----------

    public synchronized ObjectNode createResolverRule(JsonNode request, String region, String accountId) {
        requireEnum(requireText(request, "RuleType", INVALID_PARAMETER), "RuleType", RULE_TYPES,
                INVALID_PARAMETER);
        // TargetIps is modeled list min 1: present-but-empty is invalid, absent is
        // allowed (SYSTEM rules carry no targets).
        JsonNode targetIps = request.path("TargetIps");
        if (targetIps.isArray() && targetIps.isEmpty()) {
            throw new AwsException(INVALID_PARAMETER,
                    "TargetIps must contain at least one target address.", 400);
        }
        String domainName = text(request, "DomainName");
        JsonNode tags = validatedTags(request.get("Tags"), INVALID_PARAMETER);
        Optional<ObjectNode> replay = replayOf(ruleStore, request, region);
        if (replay.isPresent()) {
            requireReplayMatches(replay.get(), request,
                    "Name", "RuleType", "DomainName", "TargetIps", "ResolverEndpointId");
            return replay.get();
        }
        String id = id("rslvr-rr");
        ObjectNode rule = objectMapper.createObjectNode();
        rule.put("Id", id);
        rule.put("Arn", AwsArnUtils.Arn.of("route53resolver", region, accountId, "resolver-rule/" + id).toString());
        rule.put("DomainName", domainName);
        rule.put("Status", "COMPLETE");
        rule.put("RuleType", text(request, "RuleType"));
        rule.put("Name", text(request, "Name"));
        rule.set("TargetIps", request.path("TargetIps").deepCopy());
        rule.put("ResolverEndpointId", text(request, "ResolverEndpointId"));
        rule.put("OwnerId", accountId);
        rule.put("ShareStatus", "NOT_SHARED");
        rule.put("CreatorRequestId", text(request, "CreatorRequestId"));
        rule.put("CreationTime", Instant.now().toString());
        rule.put("ModificationTime", Instant.now().toString());
        ruleStore.put(id, rule);
        putTags(rule, tags);
        return rule.deepCopy();
    }

    /**
     * Deletes a rule no VPC is associated with. AWS refuses one that still is, with {@code ResourceInUseException}:
     * a rule is disassociated from every VPC it was associated with before it is deleted. Deleting it would leave
     * associations whose rule, and so whose Region, is gone. {@code synchronized} with
     * {@link #associateResolverRule}, so an association can't be stored between the check and the deletion.
     */
    public synchronized ObjectNode deleteResolverRule(String id, String region) {
        ObjectNode rule = require(ruleStore, id, "resolver rule", region);
        boolean associated = ruleAssociationStore.scan(key -> true).stream()
                .anyMatch(association -> id.equals(text(association, "ResolverRuleId")));
        if (associated) {
            throw new AwsException("ResourceInUseException",
                    "Resolver rule " + id + " is associated with one or more VPCs.", 400);
        }
        ruleStore.delete(id);
        tagStore.delete(text(rule, "Arn"));
        ObjectNode result = rule.deepCopy();
        result.put("Status", "DELETING");
        return result;
    }

    public ObjectNode getResolverRule(String id, String region) {
        return require(ruleStore, id, "resolver rule", region).deepCopy();
    }

    /**
     * A page of {@code region}'s rules matching every filter of {@code filters}, a rule matching a filter when its field
     * equals any of the filter's values, resuming after the rule {@code nextToken} names. A filter name may also be
     * given in the legacy upper-case form ({@code CREATOR_REQUEST_ID}); a name the operation does not list filters
     * nothing.
     */
    public ObjectNode listResolverRules(JsonNode filters, JsonNode maxResults, String nextToken, String region) {
        List<ObjectNode> matching = filtered(recordsIn(ruleStore, region), filters, RULE_FILTER_FIELDS,
                "DomainName"::equals);
        return page(matching, rule -> text(rule, "Id"), pageSize(maxResults), nextToken,
                "resolver-rules", "ResolverRules", ArrayNode::add);
    }

    public ObjectNode updateResolverRule(String id, JsonNode config, String region) {
        ObjectNode rule = require(ruleStore, id, "resolver rule", region);
        copyIfPresent(config, rule, "Name", "TargetIps", "ResolverEndpointId");
        rule.put("ModificationTime", Instant.now().toString());
        ruleStore.put(id, rule);
        return rule.deepCopy();
    }

    // ---------- Resolver rule associations ----------

    public synchronized ObjectNode associateResolverRule(JsonNode request, String region) {
        String ruleId = requireText(request, "ResolverRuleId", INVALID_PARAMETER);
        String vpcId = requireText(request, "VPCId", INVALID_PARAMETER);
        require(ruleStore, ruleId, "resolver rule", region);
        String id = id("rslvr-rrassoc");
        ObjectNode association = objectMapper.createObjectNode();
        association.put("Id", id);
        association.put("ResolverRuleId", ruleId);
        association.put("Name", text(request, "Name"));
        association.put("VPCId", vpcId);
        association.put("Status", "COMPLETE");
        ruleAssociationStore.put(id, association);
        return association.deepCopy();
    }

    public ObjectNode disassociateResolverRule(JsonNode request, String region) {
        String ruleId = requireText(request, "ResolverRuleId", INVALID_PARAMETER);
        String vpcId = requireText(request, "VPCId", INVALID_PARAMETER);
        ObjectNode association = ruleAssociationStore.scan(key -> true).stream()
                .filter(a -> ruleId.equals(text(a, "ResolverRuleId")) && vpcId.equals(text(a, "VPCId")))
                .filter(a -> inRegion(a, region))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "No association between resolver rule " + ruleId + " and VPC " + vpcId, 400));
        ruleAssociationStore.delete(text(association, "Id"));
        ObjectNode result = association.deepCopy();
        result.put("Status", "DELETING");
        return result;
    }

    public ObjectNode getResolverRuleAssociation(String id, String region) {
        return require(ruleAssociationStore, id, "resolver rule association", region).deepCopy();
    }

    /**
     * A page of {@code region}'s rule associations matching every filter of {@code filters}, resuming
     * after the association {@code nextToken} names. As in {@link #listResolverEndpoints}, a filter
     * name may be given in the legacy upper-case form ({@code VPC_ID}) and a name the operation does
     * not list filters nothing.
     */
    public ObjectNode listResolverRuleAssociations(JsonNode filters, JsonNode maxResults, String nextToken,
                                                   String region) {
        List<ObjectNode> matching = filtered(recordsIn(ruleAssociationStore, region), filters,
                ASSOCIATION_FILTER_FIELDS, field -> false);
        return page(matching, association -> text(association, "Id"), pageSize(maxResults), nextToken,
                "resolver-rule-associations", "ResolverRuleAssociations", ArrayNode::add);
    }

    // ---------- VPC DNSSEC validation ----------

    public synchronized ObjectNode updateResolverDnssecConfig(JsonNode request, String region, String accountId) {
        String resourceId = requireText(request, "ResourceId", INVALID_PARAMETER);
        String validation = requireText(request, "Validation", INVALID_PARAMETER);
        requireEnum(validation, "Validation", List.of("ENABLE", "DISABLE", "USE_LOCAL_RESOURCE_SETTING"),
                INVALID_PARAMETER);
        requireDnssecVpc(resourceId, region);
        String key = region + "::" + resourceId;
        ObjectNode config = dnssecConfigStore.get(key).map(ObjectNode::deepCopy)
                .orElseGet(() -> newDnssecConfig(resourceId, accountId));
        String validationStatus = switch (validation) {
            case "ENABLE" -> "ENABLED";
            case "DISABLE" -> "DISABLED";
            case "USE_LOCAL_RESOURCE_SETTING" -> "USE_LOCAL_RESOURCE_SETTING";
            default -> throw new IllegalStateException("Unexpected DNSSEC validation: " + validation);
        };
        config.put("ValidationStatus", validationStatus);
        dnssecConfigStore.put(key, config);
        return config.deepCopy();
    }

    public synchronized ObjectNode getResolverDnssecConfig(String resourceId, String region) {
        if (resourceId == null || resourceId.isBlank()) {
            throw new AwsException(INVALID_PARAMETER, "ResourceId is required", 400);
        }
        Vpc vpc = requireDnssecVpc(resourceId, region);
        return dnssecConfigStore.get(region + "::" + resourceId)
                .orElseGet(() -> {
                    if (vpc == null) {
                        throw new AwsException("ResourceNotFoundException",
                                "DNSSEC configuration not found for VPC: " + resourceId, 400);
                    }
                    ObjectNode config = newDnssecConfig(resourceId, vpc.getOwnerId());
                    config.put("ValidationStatus", "DISABLED");
                    dnssecConfigStore.put(region + "::" + resourceId, config);
                    return config;
                }).deepCopy();
    }

    /**
     * One page of the region's DNSSEC validation configurations, filtered as {@link #listResolverRules}
     * filters rules. A disabled configuration is left out, as the model says the response "doesn't contain
     * disabled DNSSEC configurations": that covers a VPC only ever read through
     * {@link #getResolverDnssecConfig} and one updated to {@code DISABLE}. The page cursor is the config id.
     */
    public synchronized ObjectNode listResolverDnssecConfigs(JsonNode filters, JsonNode maxResults,
                                                             String nextToken, String region) {
        List<ObjectNode> configs = dnssecConfigStore.scan(key -> key.startsWith(region + "::")).stream()
                .filter(config -> !"DISABLED".equals(text(config, "ValidationStatus")))
                .map(ObjectNode::deepCopy).toList();
        List<ObjectNode> matching = filtered(configs, filters, DNSSEC_FILTER_FIELDS, field -> false);
        return page(matching, config -> text(config, "Id"), pageSize(maxResults), nextToken, "dnssec-configs",
                "ResolverDnssecConfigs", ArrayNode::add);
    }

    private Vpc requireDnssecVpc(String resourceId, String region) {
        return findVisibleVpc(resourceId, region, () -> new AwsException("AccessDeniedException",
                "Unable to access VPC: " + resourceId, 400));
    }

    private Vpc requireFirewallVpc(String resourceId, String region) {
        return findVisibleVpc(resourceId, region, () -> new AwsException("ResourceNotFoundException",
                "Firewall configuration not found for VPC: " + resourceId, 400));
    }

    /**
     * The VPC {@code resourceId}, as the caller's region can see it; a VPC EC2 does not know is
     * refused with {@code notVisible}, which each family names with the error AWS answers there.
     * The {@code null} this returns when no EC2 service is wired is the fallback the VPC-scoped
     * reads use for the owner id, not a missing VPC.
     */
    private Vpc findVisibleVpc(String resourceId, String region, Supplier<AwsException> notVisible) {
        if (ec2Service == null) {
            return null;
        }
        return ec2Service.describeVpcs(region, List.of(resourceId), Map.of()).stream()
                .findFirst().orElseThrow(notVisible);
    }

    private ObjectNode newDnssecConfig(String resourceId, String accountId) {
        ObjectNode config = objectMapper.createObjectNode();
        config.put("Id", "rdsc-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        config.put("OwnerId", accountId);
        config.put("ResourceId", resourceId);
        return config;
    }

    /**
     * The ids of the rules {@code accountId} has associated with {@code vpcId}. The DNS server reads
     * these off the packet path, where there is no caller, so the account comes from the resource the
     * query originated on rather than from a request context.
     *
     * <p>Scoped to that one account deliberately. A {@code VPCId} is not proof of ownership:
     * {@code AssociateResolverRule} stores whatever VPC id the caller names, so an association made
     * by another account naming this account's VPC must not steer its queries. Restricting the
     * lookup to the querying account's partition is the boundary, and it costs nothing because
     * {@code AssociateResolverRule} can only reference a rule that exists in the caller's own
     * partition, so an association and its rule always share an account.
     *
     * <p>Returns ids rather than the association nodes so the DNS path does not copy a record per
     * association on every query when all it needs is which rules to look at.
     */
    public List<String> resolverRuleIdsAssociatedWith(String accountId, String vpcId) {
        if (accountId == null || accountId.isBlank() || vpcId == null || vpcId.isBlank()) {
            return List.of();
        }
        List<String> ruleIds = new ArrayList<>();
        for (ObjectNode association : associationsForAccount(accountId)) {
            String ruleId = text(association, "ResolverRuleId");
            if (ruleId != null && !ruleIds.contains(ruleId) && vpcId.equals(text(association, "VPCId"))) {
                ruleIds.add(ruleId);
            }
        }
        return List.copyOf(ruleIds);
    }

    private List<ObjectNode> associationsForAccount(String accountId) {
        if (ruleAssociationStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<ObjectNode> accountAware =
                    (AccountAwareStorageBackend<ObjectNode>) rawAccountAware;
            return accountAware.scanForAccount(accountId, key -> true);
        }
        return ruleAssociationStore.scan(key -> true);
    }

    /**
     * One of an account's resolver rules by id, but only if it belongs to {@code region}. Fetched
     * rather than scanned for, so the DNS path reads only the rules an association actually named.
     *
     * <p>Route 53 Resolver is regional: a rule created in one region governs nothing in another. The
     * stores carry no region in their keys, so the rule's own region comes from the ARN this service
     * minted for it, the same place {@link #replayOf} reads it from. A stored rule with no parseable
     * ARN, which no create path can produce, has no region to claim and belongs to none, rather than
     * to every region that asks.
     */
    public Optional<ObjectNode> resolverRuleIn(String accountId, String region, String ruleId) {
        if (accountId == null || accountId.isBlank() || region == null || region.isBlank()
                || ruleId == null || ruleId.isBlank()) {
            return Optional.empty();
        }
        return storedRule(accountId, ruleId)
                .filter(rule -> arnNamesRegion(rule, region))
                .map(ObjectNode::deepCopy);
    }

    private Optional<ObjectNode> storedRule(String accountId, String ruleId) {
        if (ruleStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<ObjectNode> accountAware =
                    (AccountAwareStorageBackend<ObjectNode>) rawAccountAware;
            return accountAware.getForAccount(accountId, ruleId);
        }
        return ruleStore.get(ruleId);
    }

    // ---------- Tagging ----------

    public synchronized void tagResource(String arn, JsonNode tags, String region, String accountId) {
        if (tags == null || tags.isNull()) {
            throw new AwsException(INVALID_PARAMETER, "Tags is required", 400);
        }
        requireAtMostPerRequest(tags, "Tags", INVALID_PARAMETER);
        JsonNode validated = validatedTags(tags, "InvalidTagException");
        putTags(requireTaggable(arn, region, accountId), validated);
    }

    public synchronized void untagResource(String arn, JsonNode tagKeys, String region, String accountId) {
        if (tagKeys == null || !tagKeys.isArray()) {
            throw new AwsException(INVALID_PARAMETER, "TagKeys is required", 400);
        }
        requireAtMostPerRequest(tagKeys, "TagKeys", INVALID_PARAMETER);
        for (JsonNode key : tagKeys) {
            if (!key.isString()) {
                throw new AwsException(INVALID_PARAMETER, "TagKeys must be a list of strings", 400);
            }
        }
        requireTaggable(arn, region, accountId);
        ObjectNode stored = tagStore.get(arn).orElse(null);
        if (stored == null) {
            return;
        }
        tagKeys.forEach(key -> stored.remove(JsonNodes.asText(key)));
        tagStore.put(arn, stored);
    }

    /**
     * One page of a resource's tags as modeled {@code Tag} entries, paged on the tag key, with
     * {@code MaxResults} read by {@link #pageSize}.
     *
     * <p>The stored tag node is copied under the monitor {@link #tagResource} and
     * {@link #untagResource} mutate it under, so a concurrent tag change can neither break the
     * iteration nor show a half-applied page.</p>
     */
    public ObjectNode listTagsForResource(String arn, JsonNode maxResults, String nextToken,
                                          String region, String accountId) {
        int pageSize = pageSize(maxResults);
        ObjectNode snapshot;
        synchronized (this) {
            requireTaggable(arn, region, accountId);
            snapshot = tagStore.get(arn).map(ObjectNode::deepCopy).orElse(null);
        }
        List<Map.Entry<String, JsonNode>> all = new ArrayList<>();
        if (snapshot != null) {
            snapshot.properties().iterator().forEachRemaining(all::add);
        }
        return page(all, Map.Entry::getKey, pageSize, nextToken, "tags", "Tags",
                (tags, tag) -> tags.addObject().put("Key", tag.getKey()).set("Value", tag.getValue()));
    }

    /**
     * The stored resource an ARN names. The ARN must name the caller's own partition, region and
     * account before anything is read, the id is looked up in the caller's account partition,
     * and the stored resource's ARN must match the request exactly; anything else is not found
     * rather than resolved to a resource that happens to share its id. A pre-multi-account
     * (unprefixed) entry is migrated into the caller's partition only once its own ARN proves
     * the caller owns it, so another account cannot claim it by naming its ARN. AWS-managed
     * firewall domain lists are not stored and so are not taggable here.
     */
    /**
     * The tags of the caller's endpoint, rule or firewall domain list the ARN names, by key, as {@link #tagResource}
     * set them; empty for a resource of another account, Region or ARN, or one this service holds none of. Read under
     * the monitor tag changes hold, so the set read is one whole set.
     */
    public synchronized Map<String, String> storedTags(String arn, String accountId) {
        if (!AwsArnUtils.isArnFor(arn, "route53resolver")) {
            return Map.of();
        }
        String region = AwsArnUtils.parse(arn).region();
        try {
            requireTaggable(arn, region, accountId);
        } catch (AwsException expected) {
            // A resource the service does not hold has no stored tags for IAM to read.
            return Map.of();
        }
        ObjectNode stored = tagStore.get(arn).orElse(null);
        if (stored == null) {
            return Map.of();
        }
        Map<String, String> tags = new LinkedHashMap<>();
        stored.properties().iterator().forEachRemaining(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue(), "")));
        return tags;
    }

    private ObjectNode requireTaggable(String arn, String region, String accountId) {
        if (arn == null || arn.isBlank()) {
            throw new AwsException(INVALID_PARAMETER, "ResourceArn is required", 400);
        }
        String resource = AwsArnUtils.parseIfArnIn(arn, "route53resolver", region)
                .filter(parsed -> parsed.accountId().equals(accountId))
                .map(AwsArnUtils.Arn::resource)
                .orElse("");
        int slash = resource.indexOf('/');
        StorageBackend<String, ObjectNode> store = slash < 0 ? null : switch (resource.substring(0, slash)) {
            case "resolver-endpoint" -> endpointStore;
            case "resolver-rule" -> ruleStore;
            case "firewall-domain-list" -> domainListStore;
            default -> null;
        };
        return Optional.ofNullable(store)
                .flatMap(s -> ownedBy(s, accountId, resource.substring(slash + 1),
                        stored -> arn.equals(text(stored, "Arn"))))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Resource not found: " + arn, 400));
    }

    /**
     * The caller's resource by id. Unlike {@link StorageBackend#get}, which migrates an unprefixed
     * legacy entry into whichever account reads it first, a legacy entry moves only when
     * {@code owner} accepts it.
     */
    private static Optional<ObjectNode> ownedBy(StorageBackend<String, ObjectNode> store, String accountId,
                                                String id, Predicate<ObjectNode> owner) {
        if (store instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<ObjectNode> accountAware =
                    (AccountAwareStorageBackend<ObjectNode>) rawAccountAware;
            return accountAware.getForAccountMigratingLegacy(accountId, id, owner);
        }
        return store.get(id).filter(owner);
    }

    /**
     * Checks a modeled {@code TagList}: each {@code Tag} requires {@code Key} (1-128 chars) and
     * {@code Value} (0-256 chars). Returns {@code null} for an absent list. Called before a
     * create allocates anything, so an invalid tag never leaves a resource behind.
     *
     * <p>{@code InvalidTagException} is modeled only on {@code TagResource}; the create
     * operations reject with their own parameter error (see {@link #INVALID_PARAMETER}).</p>
     */
    private JsonNode validatedTags(JsonNode tags, String errorCode) {
        if (tags == null || tags.isNull()) {
            return null;
        }
        if (!tags.isArray()) {
            throw new AwsException(errorCode, "Tags must be a list", 400);
        }
        requireAtMostPerRequest(tags, "Tags", errorCode);
        for (JsonNode tag : tags) {
            if (!tag.path("Key").isString() || !tag.path("Value").isString()) {
                throw new AwsException(errorCode, "Each tag needs a string Key and a string Value.", 400);
            }
            String key = text(tag, "Key");
            String value = text(tag, "Value");
            if (key == null || key.isEmpty() || key.length() > 128 || value == null || value.length() > 256) {
                throw new AwsException(errorCode,
                        "Each tag needs a Key of 1-128 characters and a Value of at most 256 characters.", 400);
            }
        }
        return tags;
    }

    /**
     * The model caps {@code TagList} and {@code TagKeyList} at 200 entries per request. That is
     * the only tag-count limit the model states; a per-resource total is not modeled, so none
     * is enforced.
     */
    private static void requireAtMostPerRequest(JsonNode list, String name, String errorCode) {
        if (list.isArray() && list.size() > 200) {
            throw new AwsException(errorCode, name + " must contain at most 200 entries", 400);
        }
    }

    private void putTags(ObjectNode resource, JsonNode tags) {
        if (tags == null || tags.isEmpty()) {
            return;
        }
        String arn = text(resource, "Arn");
        ObjectNode stored = tagStore.get(arn).orElseGet(objectMapper::createObjectNode);
        tags.forEach(tag -> stored.put(text(tag, "Key"), text(tag, "Value")));
        tagStore.put(arn, stored);
    }

    /**
     * AWS gives a resolver endpoint a direction-specific id prefix: {@code rslvr-in-} for
     * inbound endpoints, {@code rslvr-out-} for outbound. {@code INBOUND_DELEGATION} is an
     * inbound variant and shares the inbound prefix. Anything outside
     * {@code ResolverEndpointDirection} is rejected rather than defaulted.
     */
    private static String endpointIdPrefix(String direction) {
        return switch (direction) {
            case "INBOUND", "INBOUND_DELEGATION" -> "rslvr-in";
            case "OUTBOUND" -> "rslvr-out";
            default -> throw new AwsException(INVALID_PARAMETER,
                    "Direction must be one of INBOUND, OUTBOUND, INBOUND_DELEGATION: " + direction, 400);
        };
    }

    // ---------- Shared helpers ----------

    /**
     * Route 53 Resolver creates are idempotent on {@code CreatorRequestId}: replaying a
     * token returns the resource it originally created rather than allocating a second
     * one. Called after the request's own validation so a replayed token never excuses a
     * malformed body. A blank/absent token opts out — those creates always allocate.
     *
     * <p>The scan-then-put pair is only atomic because every create method is
     * {@code synchronized} — two overlapping retries with the same token would otherwise
     * both miss the scan and persist twice.</p>
     *
     * <p>Idempotency is scoped to one region, as in AWS: Route 53 Resolver is regional, so
     * the same token in {@code us-east-1} and {@code us-west-2} identifies two independent
     * resources. The stores are account-partitioned by {@code AccountAwareStorageBackend}
     * but carry no region in their keys, so the candidate's region comes from the ARN this
     * service built for it — keeping the region off the wire response, which the modeled
     * shapes have no field for. Same intent as {@code FisService.idempotencyKey} and
     * {@code BedrockAgentCoreControlService.tokenKey}, which fold the region into the key.</p>
     */
    private Optional<ObjectNode> replayOf(StorageBackend<String, ObjectNode> store, JsonNode request,
                                                    String region) {
        String creatorRequestId = text(request, "CreatorRequestId");
        if (creatorRequestId == null || creatorRequestId.isBlank()) {
            return Optional.empty();
        }
        return store.scan(key -> true).stream()
                .filter(existing -> creatorRequestId.equals(text(existing, "CreatorRequestId")))
                .filter(existing -> AwsArnUtils.parseIfArnIn(text(existing, "Arn"), "route53resolver", region)
                        .isPresent())
                .findFirst()
                .map(ObjectNode::deepCopy);
    }

    /**
     * A retried create must describe the same resource it originally created. AWS models
     * {@code ResourceExistsException} on {@code CreateResolverEndpoint} and
     * {@code CreateResolverRule} for a {@code CreatorRequestId} replayed with different
     * parameters, rather than returning the original and leaving the caller holding a
     * success response whose attributes are not the ones it asked for.
     *
     * <p>Only members the retry actually supplies are compared, so omitting an optional
     * one is not read as a disagreement.</p>
     *
     * <p>{@code CreateFirewallDomainList} deliberately does not call this: its modeled error
     * list carries no conflict error at all, so there is nothing faithful to raise and the
     * lenient replay stands. Tracked in
     * {@code issues/route53resolver-firewall-domain-list-retry-conflict.md} and pinned by a
     * test so it cannot drift silently.</p>
     */
    private void requireReplayMatches(ObjectNode existing, JsonNode request, String... fields) {
        for (String field : fields) {
            JsonNode requested = request.get(field);
            if (requested == null || requested.isNull()) {
                continue;
            }
            JsonNode stored = existing.get(field);
            if (stored == null || !stored.equals(requested)) {
                throw replayConflict(request, existing, field);
            }
        }
    }

    /**
     * A retry that keeps the IP-request count but changes a subnet or address describes a
     * different endpoint, so it is a conflict rather than a replay. Compared against the
     * addresses recorded at create time, since the stored resource keeps only
     * {@code IpAddressCount}.
     *
     * <p>Order is not significant — the request list is a set of addresses, and a retry that
     * merely reorders it is the same request — so both sides are normalised before comparing.</p>
     *
     * <p>A stored endpoint with no recorded addresses is reported as a conflict rather than
     * waved through. Falling back to comparing {@code IpAddressCount} would accept a retry
     * that kept the count but changed a subnet or address — the precise case this check
     * exists to catch — so the weaker comparison is not a lenient version of this check, it
     * is a silently wrong one. With nothing to compare against, the honest answer is that
     * sameness cannot be established: a spurious {@code ResourceExistsException} is loud and
     * recoverable, a wrong success is neither. No released build can reach this state — the
     * endpoint store itself is new in the same change as this record — so the only ways in
     * are a write interrupted between the two stores, or state left by an intermediate build
     * of this branch.</p>
     */
    private void requireSameIpRequests(ObjectNode existing, JsonNode request, JsonNode ipAddresses) {
        // The store's member name is deliberately left as IpAddressRequests: it is internal
        // state, and renaming it would make every record written by an earlier build read as
        // absent, which this method reports as a replay conflict.
        JsonNode recorded = endpointIpRequestStore.get(text(existing, "Id"))
                .map(node -> node.get("IpAddressRequests"))
                .orElse(null);
        // Both sides are re-normalised here rather than trusting the stored order, so a record
        // written before the ordering was corrected still compares as equal.
        if (recorded == null
                || !normalizedIpRequests(recorded).equals(normalizedIpRequests(ipAddresses))) {
            throw replayConflict(request, existing, "IpAddresses");
        }
    }

    /**
     * The IP addresses a {@code CreateResolverEndpoint} request carries.
     *
     * <p>AWS names this member {@code IpAddresses}; its list shape is
     * {@code IpAddressesRequest} and each element is an {@code IpAddressRequest}, which
     * is the name the wrong wire spelling came from. {@code IpAddressRequests} is still
     * accepted so anything written against the emulator's earlier behaviour keeps
     * working, but it is undocumented and the error message names only the AWS member.</p>
     */
    private static JsonNode ipAddressesOf(JsonNode request) {
        JsonNode aws = request.path("IpAddresses");
        return aws.isMissingNode() || aws.isNull() ? request.path("IpAddressRequests") : aws;
    }

    /**
     * The IP requests in a stable order, so a reordered retry is not read as a change.
     *
     * <p>Ordered by {@link #canonicalKey}, not by {@code toString}: a node serialises its
     * members in insertion order, so two requests carrying the same addresses written with
     * their members in a different order sort differently and compare unequal — an
     * equivalent retry rejected as a conflict. JSON member order is not significant, so the
     * key must not depend on it.</p>
     */
    private ArrayNode normalizedIpRequests(JsonNode ipAddresses) {
        List<JsonNode> entries = new ArrayList<>();
        ipAddresses.forEach(entries::add);
        entries.sort(Comparator.comparing(Route53ResolverService::canonicalKey));
        ArrayNode normalized = objectMapper.createArrayNode();
        entries.forEach(normalized::add);
        return normalized;
    }

    /** A node's contents as a string that does not depend on the order its members were written in. */
    private static String canonicalKey(JsonNode node) {
        if (node.isObject()) {
            List<String> names = new ArrayList<>();
            node.propertyNames().iterator().forEachRemaining(names::add);
            Collections.sort(names);
            StringBuilder key = new StringBuilder("{");
            for (String name : names) {
                key.append(name).append('=').append(canonicalKey(node.get(name))).append(';');
            }
            return key.append('}').toString();
        }
        if (node.isArray()) {
            StringBuilder key = new StringBuilder("[");
            node.forEach(element -> key.append(canonicalKey(element)).append(';'));
            return key.append(']').toString();
        }
        return JsonNodes.asText(node);
    }

    private AwsException replayConflict(JsonNode request, ObjectNode existing, String field) {
        return new AwsException("ResourceExistsException",
                "CreatorRequestId " + text(request, "CreatorRequestId") + " was already used to create "
                        + text(existing, "Id") + " with a different " + field + ".", 400);
    }

    /** The record {@code id} names in {@code region}; one of another Region is not found, as Resolver is Regional. */
    private ObjectNode require(StorageBackend<String, ObjectNode> store, String id, String type, String region) {
        return store.get(id).filter(record -> inRegion(record, region))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Unknown " + type + ": " + id, 400));
    }

    /** {@code store}'s records of {@code region}, copied. */
    private List<ObjectNode> recordsIn(StorageBackend<String, ObjectNode> store, String region) {
        return store.scan(key -> true).stream().filter(record -> inRegion(record, region))
                .map(ObjectNode::deepCopy).toList();
    }

    /**
     * The records matching every filter of {@code filters}, a record matching a filter when its field equals any of
     * the filter's values, or, for a field holding a list, when one of its members does. A filter name is read
     * case-insensitively and without underscores, so the legacy upper-case form ({@code CREATOR_REQUEST_ID}) works
     * too, and a name {@code fields} does not list filters nothing. A field {@code domainField} accepts compares as a
     * domain name.
     */
    private List<ObjectNode> filtered(List<ObjectNode> records, JsonNode filters, Map<String, String> fields,
                                      Predicate<String> domainField) {
        if (filters == null || filters.isNull()) {
            return records;
        }
        if (!filters.isArray()) {
            throw new AwsException(INVALID_PARAMETER, "Filters must be a list of filters.", 400);
        }
        List<ObjectNode> matching = records;
        for (JsonNode filter : filters) {
            if (!filter.isObject()) {
                throw new AwsException(INVALID_PARAMETER, "Filters must be a list of filters.", 400);
            }
            String name = JsonNodes.asText(filter.path("Name"), "");
            if (name.isEmpty() || name.length() > 64) {
                throw new AwsException(INVALID_PARAMETER, "Filter Name must be 1 to 64 characters long.", 400);
            }
            JsonNode filterValues = filter.path("Values");
            if (!filterValues.isMissingNode() && !filterValues.isNull() && !filterValues.isArray()) {
                throw new AwsException(INVALID_PARAMETER, "Filter Values must be a list of strings.", 400);
            }
            List<String> values = new ArrayList<>();
            for (JsonNode value : filterValues) {
                if (!value.isString()) {
                    throw new AwsException(INVALID_PARAMETER, "Filter Values must be a list of strings.", 400);
                }
                if (JsonNodes.asText(value).isEmpty() || JsonNodes.asText(value).length() > 600) {
                    throw new AwsException(INVALID_PARAMETER, "Filter Values must be 1 to 600 characters long.", 400);
                }
                values.add(JsonNodes.asText(value));
            }
            String field = fields.get(name.replace("_", "").toLowerCase(Locale.ROOT));
            if (field == null) {
                continue;
            }
            boolean domain = domainField.test(field);
            matching = matching.stream().filter(record -> matches(record, field, values, domain)).toList();
        }
        return matching;
    }

    /**
     * Whether {@code record}'s {@code field} answers {@code values}. A list field, such as an endpoint's
     * {@code SecurityGroupIds}, answers when one of its members equals a value, which is how AWS reads that filter:
     * the value names an endpoint having the group. Any other field answers when its text equals a value, and a
     * domain field is compared after both sides are normalized.
     */
    private boolean matches(ObjectNode record, String field, List<String> values, boolean domain) {
        JsonNode stored = record.path(field);
        if (stored.isArray()) {
            List<String> members = new ArrayList<>();
            stored.forEach(member -> members.add(JsonNodes.asText(member)));
            return values.stream().anyMatch(members::contains);
        }
        String held = text(record, field);
        return values.stream().anyMatch(value -> domain
                ? DnsLookupHelper.normalizeTarget(value).equalsIgnoreCase(DnsLookupHelper.normalizeTarget(held))
                : value.equals(held));
    }

    /**
     * {@code MaxResults} as a page size: the modeled 100 when absent. It arrives as a JSON value, so it is
     * type-checked rather than parsed from a string: {@code 1.5}, {@code true} and {@code "1"} are not the modeled
     * integer.
     */
    private static int pageSize(JsonNode maxResults) {
        if (maxResults == null || maxResults.isNull()) {
            return 100;
        }
        if (!maxResults.isIntegralNumber() || !JsonNodes.canConvertToInt(maxResults)
                || JsonNodes.intValue(maxResults) < 1 || JsonNodes.intValue(maxResults) > 100) {
            throw new AwsException(INVALID_PARAMETER, "MaxResults must be an integer between 1 and 100", 400);
        }
        return JsonNodes.intValue(maxResults);
    }

    /**
     * One page of {@code items} under {@code member}, cursored by {@code cursor} through {@link Pagination#paginate},
     * with a {@code NextToken} only when another page remains. A token the listing did not mint is the modeled
     * {@code InvalidNextTokenException}, and AWS says which token it could not read and why: an invalid version.
     */
    private <T> ObjectNode page(List<T> items, Function<T, String> cursor, int pageSize, String nextToken,
                                String namespace, String member, BiConsumer<ArrayNode, T> write) {
        return page(items, cursor, pageSize, nextToken, namespace, member, write,
                token -> new AwsException("InvalidNextTokenException", "[RSLVR-00302] Invalid next token: \""
                        + token + "\", invalid version.", 400));
    }

    private <T> ObjectNode page(List<T> items, Function<T, String> cursor, int pageSize, String nextToken,
                                String namespace, String member, BiConsumer<ArrayNode, T> write,
                                Function<String, AwsException> invalidToken) {
        PaginatedResult<T> paged = Pagination.paginate(items, cursor, pageSize, nextToken, namespace, invalidToken);
        ObjectNode result = objectMapper.createObjectNode();
        ArrayNode page = result.putArray(member);
        for (T item : paged.items()) {
            write.accept(page, item);
        }
        if (paged.nextToken() != null) {
            result.put("NextToken", paged.nextToken());
        }
        return result;
    }

    /**
     * Whether a stored record belongs to {@code region}. The stores carry no Region in their keys, so it comes from the
     * ARN this service minted for the record, read as {@link #resolverRuleIn} reads a rule's on the DNS path, and for a
     * rule association, which has no ARN, from its rule. An association whose rule is gone, which only a rule deleted
     * before such deletes were refused leaves, has no Region to claim and belongs to none, rather than to every Region.
     * So does a record whose ARN is missing or does not parse, which no create path can produce.
     */
    private boolean inRegion(ObjectNode record, String region) {
        String ruleId = text(record, "ResolverRuleId");
        if (!record.has("Arn") && ruleId != null) {
            return ruleStore.get(ruleId).map(rule -> inRegion(rule, region)).orElse(false);
        }
        return arnNamesRegion(record, region);
    }

    private boolean arnNamesRegion(ObjectNode record, String region) {
        return AwsArnUtils.regionIfArn(text(record, "Arn")).filter(region::equals).isPresent();
    }

    /**
     * Rejects a value the botocore model does not list in the member's enum. Accepting one
     * stores a resource AWS would never have created — a rule whose {@code RuleType} is not
     * a {@code RuleTypeOption} is then handed back by Get/List as though it were real.
     *
     * <p>The caller passes the error code its own operation models, because the two families
     * in this service do not share one — see {@link #INVALID_PARAMETER} and
     * {@link #VALIDATION}.</p>
     */
    private static void requireEnum(String value, String field, List<String> allowed, String errorCode) {
        if (!allowed.contains(value)) {
            throw new AwsException(errorCode,
                    field + " must be one of " + String.join(", ", allowed) + ": " + value, 400);
        }
    }

    private String requireText(JsonNode node, String field, String errorCode) {
        String value = text(node, field);
        if (value == null || value.isBlank()) {
            throw new AwsException(errorCode, field + " is required", 400);
        }
        return value;
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    private void copyIfPresent(JsonNode source, ObjectNode target, String... fields) {
        for (String field : fields) {
            if (source.has(field)) {
                target.set(field, source.get(field).deepCopy());
            }
        }
    }

    private String id(String prefix) {
        return prefix + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 13);
    }

    private static FirewallDomainList managedList(String region, String name) {
        String id = "rslvr-fdl-" + deterministicHex(region + "|" + name, 17);
        // Managed lists are AWS-owned: their ARNs carry no account id.
        String arn = AwsArnUtils.Arn.of("route53resolver", region, "", "firewall-domain-list/" + id).toString();
        return new FirewallDomainList(id, arn, name, MANAGED_OWNER_NAME);
    }

    private static String deterministicHex(String seed, int length) {
        return Digests.sha256Hex(seed).substring(0, length);
    }
}

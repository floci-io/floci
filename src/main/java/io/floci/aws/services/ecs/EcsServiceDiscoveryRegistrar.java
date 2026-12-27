package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AvailabilityZoneIds;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.cloudmap.model.Namespace;
import io.floci.aws.services.cloudmap.model.Service;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.EcsServiceConnectProxy;
import io.floci.aws.services.ecs.model.Container;
import io.floci.aws.services.ecs.model.ContainerDefinition;
import io.floci.aws.services.ecs.model.EcsRegisteredInstances;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.EcsTaskAddress;
import io.floci.aws.services.ecs.model.NetworkBinding;
import io.floci.aws.services.ecs.model.PortMapping;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import io.floci.aws.services.ecs.model.ServiceConnectServiceResource;
import io.floci.aws.services.ecs.model.TaskDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * Bridges ECS services to Cloud Map: when an ECS service declares a {@code serviceRegistries}
 * block, this registrar registers each running task as an instance of the named Cloud Map
 * service, and deregisters it when the task stops. Together with Cloud Map answering DNS for
 * its namespaces, that is what makes {@code <cloud-map-service>.<namespace>} resolve to a task.
 * <p>
 * One-way dependency ECS to Cloud Map, mirroring {@link EcsLoadBalancerRegistrar}. Cloud Map
 * never calls back into ECS, so there is no cycle.
 * <p>
 * {@code serviceRegistries} is stored as raw maps, since nothing else in ECS acts on it. The
 * three members read here are the ones AWS uses to place the instance.
 * <p>
 * It also creates and deletes the Cloud Map services behind a Service Connect configuration's
 * endpoints, in the namespace the ECS service joined, and registers each running task of the
 * service as an instance of them, as ECS does.
 */
@ApplicationScoped
public class EcsServiceDiscoveryRegistrar {

    private static final Logger LOG = Logger.getLogger(EcsServiceDiscoveryRegistrar.class);

    private final CloudMapService cloudMapService;
    private final EcsContainerManager containerManager;
    // taskArn → the instance registered for it, persisted so it can be released after a restart
    private final AccountAwareStorageBackend<EcsRegisteredInstances> ledger;
    // namespace ARN → held while a service's Service Connect discovery names are checked and taken
    private final StripedLocks serviceConnectNamespaceLocks = new StripedLocks(256);
    /**
     * The client aliases each service checked by {@link #claimClientAliases} holds until it is stored, by its ARN: in
     * memory only, as a request in flight does not outlive the process.
     */
    private final Map<String, ClaimedAliases> claimedAliases = new ConcurrentHashMap<>();

    private record ClaimedAliases(String namespaceArn, List<AliasPair> pairs) {}

    /**
     * Held only while {@link #storeServiceConnect} sets a service's Service Connect fields and while
     * {@link #claimClientAliases} reads them, taking no other lock inside: the namespace locks are taken before it,
     * never inside it.
     */
    private static final Object SERVICE_CONNECT_FIELDS = new Object();
    // Cloud Map service id → held while a task registers in it, and while its instances are released and it is deleted
    private final StripedLocks cloudMapServiceLocks = new StripedLocks(256);
    // task ARN → held while its ledger record is read and written back
    private final StripedLocks ledgerLocks = new StripedLocks(256);

    /** The most characters a label of a Cloud Map service name holds. */
    private static final int MAX_LABEL = 63;
    /** The tag ECS puts on the Cloud Map services it creates for Service Connect (measured on AWS). */
    static final String ECS_MANAGED_TAG = "AmazonECSManaged";
    /** A discovery name ECS takes: up to 64 lowercase letters, numbers, underscores and hyphens, no hyphen first. */
    private static final Pattern DISCOVERY_NAME = Pattern.compile("[a-z0-9_][a-z0-9_-]{0,63}");
    /**
     * A client alias name a hosts file entry can carry: any {@link #ALIAS_DNS_NAME} takes, a trailing hyphen
     * included, and uppercase, which a configuration stored before ECS's rule was checked may hold.
     */
    private static final Pattern HOST_NAME = Pattern.compile("[A-Za-z0-9_]([A-Za-z0-9_.-]{0,252}[A-Za-z0-9_-])?");
    /** ECS's answer for a discovery name outside {@link #DISCOVERY_NAME} (measured on AWS). */
    static final String INVALID_DISCOVERY_NAME = "The discovery name that you provided is invalid. This must be "
            + "unique within the AWS Cloud Map namespace. Up to 64 characters are allowed. The characters can "
            + "include lowercase letters, numbers, underscores (_), and hyphens (-). A hyphen can\u2019t be the "
            + "first character.";
    /** A client alias {@code dnsName} ECS takes: up to 127 lowercase letters, numbers, underscores, hyphens and
     * periods, in labels, no hyphen first and no period last (measured on AWS). */
    private static final Pattern ALIAS_DNS_NAME = Pattern.compile("(?=.{1,127}$)[a-z0-9_][a-z0-9_-]*(\\.[a-z0-9_-]+)*");
    /** ECS's answer for a client alias {@code dnsName} outside {@link #ALIAS_DNS_NAME} (measured on AWS). */
    static final String INVALID_ALIAS_DNS_NAME = "The DNS name that you provided is invalid. The name must be a "
            + "valid DNS name but doesn\u2019t need to be fully-qualified. Up to 127 characters are allowed. The "
            + "characters can include lowercase letters, numbers, underscores (_), hyphens (-), and periods (.). A "
            + "hyphen can\u2019t be the first character.";

    @Inject
    public EcsServiceDiscoveryRegistrar(CloudMapService cloudMapService, EcsContainerManager containerManager,
                                        StorageFactory storageFactory) {
        this.cloudMapService = cloudMapService;
        this.containerManager = containerManager;
        this.ledger = storageFactory.create("ecs", "ecs-registered-instances.json",
                new TypeReference<Map<String, EcsRegisteredInstances>>() {});
    }

    /** As below, without the task definition, so without the Service Connect endpoints. */
    public void registerTask(EcsTask task, EcsServiceModel svc, String region) {
        registerTask(task, svc, null, region);
    }

    /**
     * Registers the task as a Cloud Map instance of every service registry the ECS service declares,
     * and of the Cloud Map service behind each of its Service Connect endpoints ({@link
     * #serviceConnectEndpoints}). The registrations are recorded before they are made, so a process
     * killed in between still leaves a record for the next run to release; releasing one that never
     * registered is harmless.
     *
     * @return the Cloud Map services the task was to register in
     */
    public Set<String> registerTask(EcsTask task, EcsServiceModel svc, TaskDefinition taskDefinition,
                                    String region) {
        String instanceId = instanceId(task);
        Map<String, Map<String, String>> planned = new LinkedHashMap<>();
        for (Map<String, Object> registry : registries(svc)) {
            String cloudMapServiceId = cloudMapServiceId(registry);
            if (cloudMapServiceId == null) {
                continue;
            }
            Map<String, String> attributes = instanceAttributes(task, svc, registry, region);
            if (attributes.isEmpty()) {
                LOG.warnv("ECS task {0} has no address to register into Cloud Map service {1}",
                        task.getTaskArn(), cloudMapServiceId);
                continue;
            }
            planned.putIfAbsent(cloudMapServiceId, attributes);
        }
        for (ServiceConnectEndpoint endpoint : serviceConnectEndpoints(svc, taskDefinition)) {
            Map<String, String> attributes = serviceConnectAttributes(task, svc, endpoint, region);
            if (attributes.isEmpty()) {
                LOG.warnv("ECS task {0} has no address to register into Cloud Map service {1}",
                        task.getTaskArn(), endpoint.cloudMapServiceId());
                continue;
            }
            planned.putIfAbsent(endpoint.cloudMapServiceId(), attributes);
        }
        String taskArn = task.getTaskArn();
        // Registering only ever adds: what the task's record and list already hold stays in them, since its instance
        // is still there. Only reregisterTask takes a Cloud Map service out, once the task is deregistered from it.
        Set<String> recordedBefore = new LinkedHashSet<>();
        if (!planned.isEmpty() && taskArn != null) {
            synchronized (ledgerLocks.lockFor(taskArn)) {
                ledger.get(taskArn).map(EcsRegisteredInstances::cloudMapServiceIds).ifPresent(recordedBefore::addAll);
                Set<String> recorded = new LinkedHashSet<>(planned.keySet());
                recorded.addAll(recordedBefore);
                ledger.put(taskArn, new EcsRegisteredInstances(region, instanceId, List.copyOf(recorded)));
            }
        }
        Set<String> registered = new LinkedHashSet<>();
        for (Map.Entry<String, Map<String, String>> entry : planned.entrySet()) {
            String cloudMapServiceId = entry.getKey();
            Map<String, String> attributes = entry.getValue();
            try {
                synchronized (cloudMapServiceLocks.lockFor(cloudMapServiceId)) {
                    cloudMapService.registerInstance(cloudMapServiceId, instanceId, null, attributes, region);
                }
                registered.add(cloudMapServiceId);
                LOG.infov("Registered ECS task {0} as a Cloud Map instance of {1} at {2}",
                        task.getTaskArn(), cloudMapServiceId, attributes.get("AWS_INSTANCE_IPV4"));
            } catch (Exception e) {
                LOG.warnv("Could not register ECS task {0} into Cloud Map service {1}: {2}",
                        task.getTaskArn(), cloudMapServiceId, e.getMessage());
            }
        }
        Set<String> held = new LinkedHashSet<>(task.getServiceDiscoveryServiceIds());
        held.addAll(registered);
        task.setServiceDiscoveryServiceIds(List.copyOf(held));
        if (taskArn == null || registered.size() == planned.size()) {
            return planned.keySet();
        }
        synchronized (ledgerLocks.lockFor(taskArn)) {
            Set<String> recorded = new LinkedHashSet<>(registered);
            recorded.addAll(recordedBefore);
            recorded.addAll(held);
            if (recorded.isEmpty()) {
                ledger.delete(taskArn);
            } else {
                ledger.put(taskArn, new EcsRegisteredInstances(region, instanceId, List.copyOf(recorded)));
            }
        }
        return planned.keySet();
    }

    /**
     * Registers a running task again for what the ECS service now declares, as after its registries or endpoints
     * changed: each instance is registered anew first, which Cloud Map takes as an update of the one already there,
     * and only then is the task deregistered from the Cloud Map services it no longer belongs in, so an unchanged
     * one never goes without the task meanwhile. One whose new registration failed keeps the instance it had, and so
     * does one the ECS service still has, as an endpoint whose port mapping only a newer task definition names; a
     * deregistration that fails keeps the instance recorded, for the task's stop or the next release.
     */
    public void reregisterTask(EcsTask task, EcsServiceModel svc, TaskDefinition taskDefinition, String region) {
        List<String> before = List.copyOf(task.getServiceDiscoveryServiceIds());
        Set<String> planned = registerTask(task, svc, taskDefinition, region);
        Set<String> registered = new LinkedHashSet<>(task.getServiceDiscoveryServiceIds());
        List<String> stillOffered = cloudMapServiceIds(svc);
        String instanceId = instanceId(task);
        for (String cloudMapServiceId : before) {
            if (planned.contains(cloudMapServiceId) || stillOffered.contains(cloudMapServiceId)) {
                continue;
            }
            try {
                cloudMapService.deregisterInstance(cloudMapServiceId, instanceId, region);
                registered.remove(cloudMapServiceId);
            } catch (AwsException e) {
                if ("InstanceNotFound".equals(e.getErrorCode()) || "ServiceNotFound".equals(e.getErrorCode())) {
                    registered.remove(cloudMapServiceId);
                } else {
                    LOG.warnv("Could not deregister ECS task {0} from Cloud Map service {1}: {2}",
                            task.getTaskArn(), cloudMapServiceId, e.getMessage());
                }
            } catch (RuntimeException e) {
                LOG.warnv("Could not deregister ECS task {0} from Cloud Map service {1}: {2}",
                        task.getTaskArn(), cloudMapServiceId, e.getMessage());
            }
        }
        task.setServiceDiscoveryServiceIds(List.copyOf(registered));
        if (task.getTaskArn() != null) {
            synchronized (ledgerLocks.lockFor(task.getTaskArn())) {
                if (registered.isEmpty()) {
                    ledger.delete(task.getTaskArn());
                } else {
                    ledger.put(task.getTaskArn(), new EcsRegisteredInstances(region, instanceId,
                            List.copyOf(registered)));
                }
            }
        }
    }

    /** Deregisters the task from the Cloud Map services it actually registered in. */
    public void deregisterTask(EcsTask task, String region) {
        String instanceId = instanceId(task);
        for (String cloudMapServiceId : task.getServiceDiscoveryServiceIds()) {
            try {
                cloudMapService.deregisterInstance(cloudMapServiceId, instanceId, region);
                LOG.infov("Deregistered ECS task {0} from Cloud Map service {1}",
                        task.getTaskArn(), cloudMapServiceId);
            } catch (Exception e) {
                // An instance that never registered, or one a previous stop already removed, is
                // the ordinary case here rather than a failure worth failing the stop over.
                LOG.debugv("Could not deregister ECS task {0} from Cloud Map service {1}: {2}",
                        task.getTaskArn(), cloudMapServiceId, e.getMessage());
            }
        }
        task.setServiceDiscoveryServiceIds(List.of());
        if (task.getTaskArn() != null) {
            synchronized (ledgerLocks.lockFor(task.getTaskArn())) {
                ledger.delete(task.getTaskArn());
            }
        }
    }

    /**
     * Deregisters every Cloud Map instance ECS recorded for a task, in every account. Only for
     * startup, when ECS holds no task at all: task state is memory-only, so none of them can still
     * be a live task. Instances ECS did not register, including ones registered through the Cloud
     * Map API, are never touched.
     */
    public void releaseRecordedInstances() {
        for (AccountAwareStorageBackend.AccountEntry<EcsRegisteredInstances> entry
                : ledger.scanAllAccountEntries(key -> true)) {
            EcsRegisteredInstances recorded = entry.value();
            List<String> cloudMapServiceIds = recorded.cloudMapServiceIds() != null
                    ? recorded.cloudMapServiceIds() : List.of();
            RequestScopes.runAs(entry.accountId(), () -> {
                for (String cloudMapServiceId : cloudMapServiceIds) {
                    try {
                        cloudMapService.deregisterInstance(cloudMapServiceId, recorded.instanceId(),
                                recorded.region());
                        LOG.infov("Deregistered Cloud Map instance {0} of {1} left by a previous ECS task",
                                recorded.instanceId(), cloudMapServiceId);
                    } catch (Exception e) {
                        // Already gone, as when its Cloud Map service was deleted: nothing left to release.
                        LOG.debugv("Could not deregister Cloud Map instance {0} of {1}: {2}",
                                recorded.instanceId(), cloudMapServiceId, e.getMessage());
                    }
                }
            });
            ledger.deleteForAccount(entry.accountId(), entry.key());
        }
    }

    /**
     * Deregisters, from the given Cloud Map services, each instance at one of a starting task's
     * addresses that no ECS task recorded. The counterpart of
     * {@link EcsLoadBalancerRegistrar#evictUnrecordedTargets}: such an instance was left by a task
     * that is gone, as one registered by a Floci version that kept no record, and would now resolve
     * the service's name to this task. An instance a live task recorded stays, and an address
     * scoped to a VPC counts only in a Cloud Map service whose namespace is in that VPC.
     *
     * @return the Cloud Map services an instance was deregistered from
     */
    public Set<String> evictUnrecordedInstances(EcsTask task, Collection<String> cloudMapServiceIds,
                                                Collection<EcsTaskAddress> addresses, String region) {
        Set<String> evicted = new LinkedHashSet<>();
        if (cloudMapServiceIds.isEmpty() || addresses.isEmpty()) {
            return evicted;
        }
        Set<String> recorded = new HashSet<>();
        for (EcsRegisteredInstances entry : ledger.scan(key -> true)) {
            if (entry.cloudMapServiceIds() != null) {
                entry.cloudMapServiceIds().forEach(id -> recorded.add(id + "/" + entry.instanceId()));
            }
        }
        for (String cloudMapServiceId : cloudMapServiceIds) {
            List<Instance> instances;
            List<EcsTaskAddress> scoped;
            try {
                String vpc = cloudMapService.getNamespace(
                        cloudMapService.getService(cloudMapServiceId, region).getNamespaceId(), region).getVpc();
                scoped = addresses.stream().filter(a -> a.appliesTo(vpc)).toList();
                instances = cloudMapService.listInstances(cloudMapServiceId, region);
            } catch (Exception e) {
                // A Cloud Map service deleted while an ECS service still names it: nothing to evict.
                LOG.debugv("Could not list the instances of Cloud Map service {0}: {1}", cloudMapServiceId,
                        e.getMessage());
                continue;
            }
            for (Instance instance : instances) {
                Map<String, String> attributes = instance.getAttributes() != null ? instance.getAttributes() : Map.of();
                String ip = attributes.get("AWS_INSTANCE_IPV4");
                Integer port = parsePort(attributes.get("AWS_INSTANCE_PORT"));
                if (ip == null || scoped.stream().noneMatch(a -> a.matches(ip, port))
                        || recorded.contains(cloudMapServiceId + "/" + instance.getInstanceId())) {
                    continue;
                }
                try {
                    cloudMapService.deregisterInstance(cloudMapServiceId, instance.getInstanceId(), region);
                    evicted.add(cloudMapServiceId);
                    LOG.warnv("Deregistered stale Cloud Map instance {0} of {1} at {2}: no ECS task registered it,"
                            + " and its address now belongs to ECS task {3}", instance.getInstanceId(),
                            cloudMapServiceId, ip, task.getTaskArn());
                } catch (Exception e) {
                    LOG.warnv("Could not deregister stale Cloud Map instance {0} of {1}: {2}",
                            instance.getInstanceId(), cloudMapServiceId, e.getMessage());
                }
            }
        }
        return evicted;
    }

    /** The ARN of the Region's Cloud Map namespace that a name or ARN gives; null when there is none. */
    public String namespaceArn(String nameOrArn, String region) {
        Namespace namespace = namespace(nameOrArn, region);
        return namespace == null ? null : namespace.getArn();
    }

    /** The Region's Cloud Map namespace that a name or ARN gives; null when there is none. */
    private Namespace namespace(String nameOrArn, String region) {
        for (Namespace namespace : cloudMapService.listNamespaces(region)) {
            if (nameOrArn.equals(namespace.getName()) || nameOrArn.equals(namespace.getArn())) {
                return namespace;
            }
        }
        return null;
    }

    /**
     * The names of the Cloud Map services a Service Connect configuration gives the service {@code serviceArn},
     * in its order: each {@code services[]} entry's {@code discoveryName}, or its {@code portName} when it has
     * none, and for a client configuration, with no entries, the one Cloud Map service ECS creates for the
     * client ({@link #clientDiscoveryName}). None for a configuration that leaves Service Connect off, and none for
     * an entry without a name.
     */
    public static List<String> discoveryNames(Map<String, Object> configuration, String serviceArn) {
        if (configuration == null || !Boolean.TRUE.equals(configuration.get("enabled"))) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        boolean client = !(configuration.get("services") instanceof List<?> listed) || listed.isEmpty();
        if (configuration.get("services") instanceof List<?> services) {
            for (Object entry : services) {
                if (entry instanceof Map<?, ?> service) {
                    String name = discoveryNameOf(service);
                    if (name != null && !name.isBlank()) {
                        names.add(name);
                    }
                }
            }
        }
        return client && serviceArn != null ? List.of(clientDiscoveryName(serviceArn)) : names;
    }

    /** The Cloud Map service name of a Service Connect {@code services[]} entry: its discoveryName, else its portName. */
    private static String discoveryNameOf(Map<?, ?> service) {
        if (service.get("discoveryName") instanceof String discoveryName && !discoveryName.isBlank()) {
            return discoveryName;
        }
        return service.get("portName") instanceof String portName ? portName : null;
    }

    /** The id of the Cloud Map service named {@code discoveryName} among {@code resources}; null when ECS made none. */
    private static String cloudMapServiceIdNamed(List<ServiceConnectServiceResource> resources, String discoveryName) {
        return resources.stream()
                .filter(resource -> discoveryName.equals(resource.discoveryName()))
                .map(resource -> serviceIdOf(resource.discoveryArn()))
                .filter(Objects::nonNull)
                .findFirst().orElse(null);
    }

    /**
     * The Cloud Map service ECS creates for a Service Connect client, which offers no endpoint:
     * {@code aws-ecs-sc.client.<UUID>.<service name>}, the service name cut to its first 63 characters, a Cloud
     * Map label's most, as measured on AWS. How AWS derives the UUID isn't documented (it is none of the
     * name-based UUIDs of the service's ARN or names); Floci derives one from the service's ARN, so the service
     * keeps it across updates, as on AWS.
     */
    static String clientDiscoveryName(String serviceArn) {
        String serviceName = nameFromArn(serviceArn);
        return "aws-ecs-sc.client." + UUID.nameUUIDFromBytes(serviceArn.getBytes(StandardCharsets.UTF_8)) + "."
                + serviceName.substring(0, Math.min(serviceName.length(), MAX_LABEL));
    }

    /**
     * Refuses, with {@code errorCode}, a Service Connect configuration ECS refuses before it looks in the
     * namespace, with ECS's messages (measured on AWS): a {@code discoveryName} outside the naming rule, a
     * name its entries give more than once, or {@code clientAliases} ECS refuses ({@link #validateClientAliases}).
     * CreateService answers {@code ClientException} and UpdateService {@code InvalidParameterException}.
     */
    public static void validateDiscoveryNames(Map<String, Object> configuration, String errorCode) {
        if (configuration == null || !Boolean.TRUE.equals(configuration.get("enabled"))
                || !(configuration.get("services") instanceof List<?> services)) {
            return;
        }
        for (Object entry : services) {
            if (entry instanceof Map<?, ?> service && service.get("discoveryName") instanceof String name
                    && !DISCOVERY_NAME.matcher(name).matches()) {
                throw new AwsException(errorCode, INVALID_DISCOVERY_NAME, 400);
            }
        }
        refuseRepeatedNames(discoveryNames(configuration, null), false, errorCode);
        validateClientAliases(services, errorCode);
    }

    /**
     * Refuses an entry's {@code clientAliases} ECS refuses, with ECS's messages, in ECS's order (measured on AWS): an
     * alias on port 0, the first one when several are; then a list of other than one alias; then a {@code dnsName}
     * outside {@link #ALIAS_DNS_NAME}. An empty {@code dnsName} is ECS's default, {@code <discoveryName>.<namespace>}.
     * A port above 65535 isn't refused here: ECS answers it with a {@code ServerException}, not a validation error.
     */
    private static void validateClientAliases(List<?> services, String errorCode) {
        for (Object entry : services) {
            if (!(entry instanceof Map<?, ?> service) || !(service.get("clientAliases") instanceof List<?> aliases)) {
                continue;
            }
            for (Object alias : aliases) {
                if (alias instanceof Map<?, ?> fields && fields.get("port") instanceof Number port
                        && port.doubleValue() == 0) {
                    throw new AwsException(errorCode,
                            "Port 0 is an invalid value for ServiceConnectClientAlias#port", 400);
                }
            }
            if (aliases.size() != 1) {
                throw new AwsException(errorCode, aliases.isEmpty() ? "clientAliases must have 1 element."
                        : aliases.size() + " clientAliases exceeds the max limit of 1", 400);
            }
            if (aliases.getFirst() instanceof Map<?, ?> alias && alias.get("dnsName") instanceof String dnsName
                    && !dnsName.isEmpty() && !ALIAS_DNS_NAME.matcher(dnsName).matches()) {
                throw new AwsException(errorCode, INVALID_ALIAS_DNS_NAME, 400);
            }
        }
    }

    /**
     * Refuses names a configuration gives more than once, with ECS's message (measured on AWS); compared without
     * case when {@code ignoreCase}, as a DNS namespace's Cloud Map compares them.
     */
    private static void refuseRepeatedNames(List<String> names, boolean ignoreCase, String errorCode) {
        Set<String> seen = new HashSet<>();
        Set<String> twice = new LinkedHashSet<>();
        for (String name : names) {
            if (!seen.add(ignoreCase ? name.toLowerCase(Locale.ROOT) : name)) {
                twice.add(name);
            }
        }
        if (!twice.isEmpty()) {
            throw new AwsException(errorCode,
                    "The following discoveryNames are defined more than once: " + List.copyOf(twice) + ".", 400);
        }
    }

    /**
     * Refuses, with {@code errorCode}, discovery names {@code namespace} cannot take for a service holding
     * {@code current}: one a Cloud Map service in the namespace already has that is not among {@code current},
     * since "all discovery names must be unique within a namespace". Names compare as Cloud Map compares them,
     * without case in a DNS namespace.
     */
    private void checkDiscoveryNames(List<ServiceConnectServiceResource> current, List<String> discoveryNames,
                                     Namespace namespace, String region, String errorCode) {
        Set<String> own = new HashSet<>();
        current.forEach(resource -> own.add(resource.discoveryArn()));
        for (String name : discoveryNames) {
            cloudMapService.findServiceByName(name, namespace.getId(), region)
                    .filter(existing -> !own.contains(existing.getArn()))
                    .ifPresent(existing -> {
                        throw nameTaken(existing, namespace, errorCode);
                    });
        }
    }

    /**
     * ECS's answer for a discovery name the namespace already holds (measured on AWS): its own, naming the
     * namespace, when another ECS service's endpoint holds it, and otherwise Cloud Map's refusal of its
     * CreateService call, with the details the SDK adds to it.
     */
    private static AwsException nameTaken(Service existing, Namespace namespace, String errorCode) {
        boolean ecsManaged = existing.getTags() != null && "true".equals(existing.getTags().get(ECS_MANAGED_TAG));
        return new AwsException(errorCode, ecsManaged ? "SC service is already used by " + namespace.getArn()
                : cloudMapServiceExists(), 400);
    }

    private static String cloudMapServiceExists() {
        return "Service already exists. (Service: ServiceDiscovery, Status Code: 400, Request ID: "
                + UUID.randomUUID() + ") (SDK Attempt Count: 1)";
    }

    /**
     * Brings the Cloud Map services behind a service's Service Connect endpoints in line with
     * {@code discoveryNames}: a name {@code current} already holds keeps its Cloud Map service, a new
     * one gets a Cloud Map service created in the namespace, and one {@code current} holds that is no
     * longer named has its Cloud Map service deleted. The names are checked first, under a lock for
     * the namespace, so a refusal creates nothing and two ECS services cannot take one name at once; a
     * creation that still fails, as when a Cloud Map CreateService took the name in between, deletes
     * what this call created and leaves {@code current} as it was. A refusal carries {@code errorCode}. The
     * Cloud Map services are of type HTTP, with no DNS records: Service Connect "doesn't use or create DNS
     * hosted zones in Amazon Route 53". Each is described "Managed by" the ECS service {@code serviceArn} and
     * tagged {@code AmazonECSManaged}, as ECS creates them (measured on AWS).
     *
     * @return the resources for {@code discoveryNames}, in their order; none without a namespace
     */
    public List<ServiceConnectServiceResource> syncServiceConnectServices(
            List<ServiceConnectServiceResource> current, List<String> discoveryNames, String namespaceArn,
            String region, String serviceArn, String errorCode) {
        Namespace namespace = namespaceArn == null ? null : namespace(namespaceArn, region);
        List<ServiceConnectServiceResource> resources = new ArrayList<>();
        if (namespace != null && !discoveryNames.isEmpty()) {
            synchronized (serviceConnectNamespaceLocks.lockFor(namespace.getArn())) {
                // A portName, which the naming rule doesn't hold to lowercase, can repeat a name in a case of its own.
                refuseRepeatedNames(discoveryNames, CloudMapService.isDnsNamespace(namespace), errorCode);
                checkDiscoveryNames(current, discoveryNames, namespace, region, errorCode);
                Set<String> own = new HashSet<>();
                current.forEach(resource -> own.add(resource.discoveryArn()));
                List<ServiceConnectServiceResource> created = new ArrayList<>();
                for (String name : discoveryNames) {
                    Service existing = cloudMapService.findServiceByName(name, namespace.getId(), region)
                            .orElse(null);
                    if (existing != null && !own.contains(existing.getArn())) {
                        // The check let through only a name that was free or this service's own: a Cloud Map
                        // CreateService took it since, and that service isn't ECS's to take over or delete.
                        deleteServiceConnectServices(created);
                        throw nameTaken(existing, namespace, errorCode);
                    }
                    if (existing == null) {
                        try {
                            existing = cloudMapService.createService(name, namespace.getId(), null,
                                    "Managed by " + serviceArn, null, null, null, null,
                                    Map.of(ECS_MANAGED_TAG, "true"), region);
                        } catch (AwsException e) {
                            deleteServiceConnectServices(created);
                            throw "ServiceAlreadyExists".equals(e.getErrorCode())
                                    ? new AwsException(errorCode, cloudMapServiceExists(), 400) : e;
                        }
                        created.add(new ServiceConnectServiceResource(name, existing.getArn()));
                    }
                    resources.add(new ServiceConnectServiceResource(name, existing.getArn()));
                }
            }
        }
        Set<String> kept = new HashSet<>();
        resources.forEach(resource -> kept.add(resource.discoveryArn()));
        deleteServiceConnectServices(current.stream()
                .filter(resource -> !kept.contains(resource.discoveryArn())).toList());
        return resources;
    }

    /**
     * Deletes the Cloud Map services behind Service Connect endpoints a service no longer offers,
     * after deregistering the instances ECS registered in them for its tasks, as ECS deletes them
     * while its tasks still run. One already gone is skipped; one Cloud Map refuses to delete,
     * because instances were registered in it through the Cloud Map API, is left in place, and its
     * name stays taken.
     */
    public void deleteServiceConnectServices(List<ServiceConnectServiceResource> resources) {
        for (ServiceConnectServiceResource resource : resources) {
            String id = serviceIdOf(resource.discoveryArn());
            String region = AwsArnUtils.regionIfArn(resource.discoveryArn()).orElse(null);
            if (id == null || region == null) {
                continue;
            }
            // Under the service's lock, so a task starting meanwhile registers before the release or fails after the
            // deletion, and never leaves an instance that keeps the service from being deleted.
            synchronized (cloudMapServiceLocks.lockFor(id)) {
                try {
                    cloudMapService.getService(id, region);
                    releaseRecordedInstancesOf(id);
                    cloudMapService.deleteService(id, region);
                } catch (AwsException e) {
                    if (!"ServiceNotFound".equals(e.getErrorCode())) {
                        LOG.warnv("Could not delete Cloud Map service {0} of Service Connect endpoint {1}: {2}",
                                id, resource.discoveryName(), e.getMessage());
                    }
                }
            }
        }
    }

    /**
     * Deregisters, from the Cloud Map service {@code cloudMapServiceId}, every instance ECS recorded
     * for a task there, and drops the service from those records.
     */
    private void releaseRecordedInstancesOf(String cloudMapServiceId) {
        for (String taskArn : ledger.keys()) {
            synchronized (ledgerLocks.lockFor(taskArn)) {
                EcsRegisteredInstances recorded = ledger.get(taskArn).orElse(null);
                if (recorded == null || recorded.cloudMapServiceIds() == null
                        || !recorded.cloudMapServiceIds().contains(cloudMapServiceId)) {
                    continue;
                }
                try {
                    cloudMapService.deregisterInstance(cloudMapServiceId, recorded.instanceId(), recorded.region());
                } catch (AwsException e) {
                    if (!"InstanceNotFound".equals(e.getErrorCode()) && !"ServiceNotFound".equals(e.getErrorCode())) {
                        // Left registered, the instance keeps Cloud Map from deleting the service: keep the record.
                        LOG.warnv("Could not deregister Cloud Map instance {0} of {1}: {2}", recorded.instanceId(),
                                cloudMapServiceId, e.getMessage());
                        continue;
                    }
                } catch (RuntimeException e) {
                    LOG.warnv("Could not deregister Cloud Map instance {0} of {1}: {2}", recorded.instanceId(),
                            cloudMapServiceId, e.getMessage());
                    continue;
                }
                List<String> left = recorded.cloudMapServiceIds().stream()
                        .filter(id -> !id.equals(cloudMapServiceId)).toList();
                if (left.isEmpty()) {
                    ledger.delete(taskArn);
                } else {
                    ledger.put(taskArn, new EcsRegisteredInstances(recorded.region(), recorded.instanceId(), left));
                }
            }
        }
    }

    public boolean hasRegistries(EcsServiceModel svc) {
        return !registries(svc).isEmpty();
    }

    /** Whether the task of the ECS service registers in Cloud Map: for a service registry, or a Service Connect endpoint. */
    public boolean registersTasks(EcsServiceModel svc, TaskDefinition taskDefinition) {
        return hasRegistries(svc) || !serviceConnectEndpoints(svc, taskDefinition).isEmpty();
    }

    /** The Cloud Map services the ECS service's registries name, and those behind its Service Connect endpoints. */
    public List<String> cloudMapServiceIds(EcsServiceModel svc) {
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> registry : registries(svc)) {
            String id = cloudMapServiceId(registry);
            if (id != null) {
                ids.add(id);
            }
        }
        if (svc.getServiceConnectResources() != null) {
            for (ServiceConnectServiceResource resource : svc.getServiceConnectResources()) {
                String id = serviceIdOf(resource.discoveryArn());
                if (id != null && !ids.contains(id)) {
                    ids.add(id);
                }
            }
        }
        return ids;
    }

    /**
     * The client aliases a task of a service in the namespace {@code namespaceArn} resolves: each {@code
     * clientAliases} entry of each Service Connect endpoint of the services among {@code services} that joined it,
     * by its {@code dnsName}, or {@code <discoveryName>.<namespace name>} when it names none, as ECS defaults it, on its
     * {@code port}, each name at a loopback address of its own ({@link EcsServiceConnectProxy#aliasAddress}), which
     * its aliases on several ports share. An endpoint without its Cloud Map service yet offers none.
     */
    public List<ServiceConnectAlias> clientAliases(String namespaceArn, Collection<EcsServiceModel> services,
                                                   String region) {
        Namespace namespace = namespaceArn == null ? null : namespace(namespaceArn, region);
        if (namespace == null) {
            return List.of();
        }
        List<ServiceConnectAlias> aliases = new ArrayList<>();
        Set<String> taken = new HashSet<>();
        Map<String, String> addresses = new LinkedHashMap<>();
        List<EcsServiceModel> members = services.stream()
                .filter(svc -> namespaceArn.equals(svc.getServiceConnectNamespaceArn()))
                .filter(svc -> !"INACTIVE".equals(svc.getStatus()))
                .sorted(Comparator.comparing(EcsServiceModel::getServiceArn))
                .toList();
        for (EcsServiceModel svc : members) {
            for (AliasPair pair : aliasPairs(svc.getServiceConnectConfiguration(), namespace.getName())) {
                String cloudMapServiceId = cloudMapServiceIdNamed(serviceConnectResourcesOf(svc),
                        pair.discoveryName());
                // An endpoint without its Cloud Map service yet offers none; a pair an earlier service has resolves
                // to that one.
                if (cloudMapServiceId != null && taken.add(pair.key())) {
                    String address = addresses.computeIfAbsent(pair.dnsName().toLowerCase(Locale.ROOT),
                            name -> EcsServiceConnectProxy.aliasAddress(addresses.size()));
                    aliases.add(new ServiceConnectAlias(pair.dnsName(), pair.port(), address, cloudMapServiceId));
                }
            }
        }
        return aliases;
    }

    /**
     * A client alias as a task resolves it: its {@code dnsName}, or {@code <discoveryName>.<namespace name>} when it
     * names none, as ECS defaults it, on its {@code port}, offered by the endpoint named {@code discoveryName}.
     */
    private record AliasPair(String dnsName, int port, String discoveryName) {

        /** Names resolve case-insensitively, so a name in another case on the same port is the same pair. */
        String key() {
            return dnsName.toLowerCase(Locale.ROOT) + ":" + port;
        }

        @Override
        public String toString() {
            return dnsName + ":" + port;
        }
    }

    /**
     * The client aliases of an enabled Service Connect configuration in the namespace named {@code namespaceName}, in
     * their order. One not on a whole port in a port's range, which no listener can answer, or whose name a hosts
     * file can't hold, which resolves nowhere, is left out: ECS's own validation refuses them, but a configuration
     * stored before it was checked may have them.
     */
    private static List<AliasPair> aliasPairs(Map<String, Object> configuration, String namespaceName) {
        if (configuration == null || !Boolean.TRUE.equals(configuration.get("enabled"))
                || !(configuration.get("services") instanceof List<?> entries)) {
            return List.of();
        }
        List<AliasPair> pairs = new ArrayList<>();
        for (Object entry : entries) {
            if (!(entry instanceof Map<?, ?> service) || !(service.get("portName") instanceof String)
                    || !(service.get("clientAliases") instanceof List<?> clientAliases)) {
                continue;
            }
            String discoveryName = discoveryNameOf(service);
            for (Object clientAlias : clientAliases) {
                if (!(clientAlias instanceof Map<?, ?> alias) || !(alias.get("port") instanceof Number port)
                        || port.doubleValue() != port.longValue() || port.longValue() < 1
                        || port.longValue() > 65535) {
                    continue;
                }
                String dnsName = alias.get("dnsName") instanceof String named && !named.isBlank()
                        ? named : discoveryName + "." + namespaceName;
                if (HOST_NAME.matcher(dnsName).matches()) {
                    pairs.add(new AliasPair(dnsName, port.intValue(), discoveryName));
                }
            }
        }
        return pairs;
    }

    /** The client aliases of {@code svc} a task resolves: those whose endpoint has its Cloud Map service. */
    private static List<AliasPair> resolvedPairs(EcsServiceModel svc, String namespaceName) {
        List<ServiceConnectServiceResource> resources = serviceConnectResourcesOf(svc);
        return aliasPairs(svc.getServiceConnectConfiguration(), namespaceName).stream()
                .filter(pair -> cloudMapServiceIdNamed(resources, pair.discoveryName()) != null)
                .toList();
    }

    /** A pair and the service, stored or checked, that has it. */
    private record HeldPair(String serviceArn, AliasPair pair) {}

    /**
     * Refuses, with {@code errorCode}, client aliases of the configuration the service {@code serviceArn} is about to
     * take that the namespace cannot give it, with ECS's messages (measured on AWS): a name and port pair the
     * configuration gives twice, or one another service of the namespace among {@code services} resolves, as
     * {@link #clientAliases} gives it out (the first service by ARN, and only an endpoint with its Cloud Map service),
     * its default name compared when it names none. Then holds the pairs for the service until
     * {@link #releaseClientAliases}, so two requests checked at once cannot both take a pair before either is stored. A service the namespace has
     * stopped counting (INACTIVE) holds none. A discovery name the namespace cannot take for a service holding
     * {@code current} is refused first, as {@link #syncServiceConnectServices} refuses it: ECS answers for the name
     * when its endpoint's default alias is taken with it (measured on AWS).
     */
    public void claimClientAliases(String serviceArn, Map<String, Object> configuration, String namespaceArn,
                                   List<ServiceConnectServiceResource> current,
                                   Supplier<? extends Collection<EcsServiceModel>> services, String region,
                                   String errorCode) {
        Namespace namespace = namespaceArn == null ? null : namespace(namespaceArn, region);
        if (namespace == null) {
            claimedAliases.remove(serviceArn);
            return;
        }
        List<String> discoveryNames = discoveryNames(configuration, serviceArn);
        List<AliasPair> pairs = aliasPairs(configuration, namespace.getName());
        synchronized (serviceConnectNamespaceLocks.lockFor(namespace.getArn())) {
            refuseRepeatedNames(discoveryNames, CloudMapService.isDnsNamespace(namespace), errorCode);
            checkDiscoveryNames(current, discoveryNames, namespace, region, errorCode);
            // Each pair given more than once is named once, as the configuration first gives it.
            Map<String, AliasPair> first = new LinkedHashMap<>();
            Set<String> twice = new LinkedHashSet<>();
            for (AliasPair pair : pairs) {
                if (first.putIfAbsent(pair.key(), pair) != null) {
                    twice.add(pair.key());
                }
            }
            if (!twice.isEmpty()) {
                throw new AwsException(errorCode, "The following dnsNames: "
                        + twice.stream().map(first::get).toList() + " have been declared more than once.", 400);
            }
            // The claims first, then the services: a claim is let go of only once its service is stored, so a
            // request that stores its service meanwhile is in one or the other.
            Map<String, AliasPair> claimed = new LinkedHashMap<>();
            Map.copyOf(claimedAliases).forEach((claimant, claim) -> {
                if (!claimant.equals(serviceArn) && claim.namespaceArn().equals(namespace.getArn())) {
                    claim.pairs().forEach(pair -> claimed.putIfAbsent(pair.key(), pair));
                }
            });
            // Each service's namespace, configuration and endpoints as storeServiceConnect left them together.
            Map<String, HeldPair> resolved = new LinkedHashMap<>();
            synchronized (SERVICE_CONNECT_FIELDS) {
                services.get().stream()
                        .filter(svc -> namespace.getArn().equals(svc.getServiceConnectNamespaceArn()))
                        .filter(svc -> !"INACTIVE".equals(svc.getStatus()))
                        .sorted(Comparator.comparing(EcsServiceModel::getServiceArn))
                        .forEach(svc -> resolvedPairs(svc, namespace.getName()).forEach(
                                pair -> resolved.putIfAbsent(pair.key(), new HeldPair(svc.getServiceArn(), pair))));
            }
            for (AliasPair pair : pairs) {
                // Another request's claim, or another service the pair resolves to: the service itself keeps a pair
                // it resolves, though others stored before this check share it.
                HeldPair resolver = resolved.get(pair.key());
                AliasPair holder = claimed.containsKey(pair.key()) ? claimed.get(pair.key())
                        : resolver != null && !resolver.serviceArn().equals(serviceArn) ? resolver.pair() : null;
                if (holder != null) {
                    throw new AwsException(errorCode, "ClientAlias " + pair + " is already used by service with "
                            + "discovery name " + holder.discoveryName() + " in namespace " + namespace.getArn(), 400);
                }
            }
            claimedAliases.put(serviceArn, new ClaimedAliases(namespace.getArn(), pairs));
        }
    }

    /**
     * Stores a stored service's Service Connect namespace, configuration and endpoints as one change, so
     * {@link #claimClientAliases} never reads one of them changed and another not yet: a service moving to another
     * namespace would otherwise show its new aliases on its old endpoints in the old one.
     */
    public static void storeServiceConnect(EcsServiceModel svc, Map<String, Object> configuration,
                                           String namespaceArn, List<ServiceConnectServiceResource> resources) {
        synchronized (SERVICE_CONNECT_FIELDS) {
            svc.setServiceConnectConfiguration(configuration);
            svc.setServiceConnectNamespaceArn(namespaceArn);
            svc.setServiceConnectResources(resources);
        }
    }

    /** Lets go of the pairs {@link #claimClientAliases} held for the service, once it is stored or refused. */
    public void releaseClientAliases(String serviceArn) {
        claimedAliases.remove(serviceArn);
    }

    /** A service stored before the field existed reads back with none. */
    static List<ServiceConnectServiceResource> serviceConnectResourcesOf(EcsServiceModel svc) {
        return svc.getServiceConnectResources() == null ? List.of() : svc.getServiceConnectResources();
    }

    /** A Service Connect endpoint a task offers: the Cloud Map service behind it, and the port mapping it names. */
    record ServiceConnectEndpoint(String cloudMapServiceId, String containerName, int containerPort) {
    }

    /**
     * The Service Connect endpoints a task of {@code svc} running {@code taskDefinition} offers: for each {@code
     * services[]} entry of its configuration, the Cloud Map service ECS created for its discovery name, and the
     * container and {@code containerPort} of the port mapping its {@code portName} names. An entry whose port mapping
     * or Cloud Map service is missing offers none; a client configuration, with no entries, none at all.
     */
    List<ServiceConnectEndpoint> serviceConnectEndpoints(EcsServiceModel svc, TaskDefinition taskDefinition) {
        Map<String, Object> configuration = svc.getServiceConnectConfiguration();
        List<ServiceConnectServiceResource> resources = svc.getServiceConnectResources();
        if (taskDefinition == null || taskDefinition.getContainerDefinitions() == null || configuration == null
                || !Boolean.TRUE.equals(configuration.get("enabled")) || resources == null || resources.isEmpty()
                || !(configuration.get("services") instanceof List<?> services)) {
            return List.of();
        }
        List<ServiceConnectEndpoint> endpoints = new ArrayList<>();
        for (Object entry : services) {
            if (!(entry instanceof Map<?, ?> service) || !(service.get("portName") instanceof String portName)) {
                continue;
            }
            String cloudMapServiceId = cloudMapServiceIdNamed(resources, discoveryNameOf(service));
            if (cloudMapServiceId == null) {
                continue;
            }
            portMapping(taskDefinition, portName).ifPresent(named -> endpoints.add(
                    new ServiceConnectEndpoint(cloudMapServiceId, named.container(), named.containerPort())));
        }
        return endpoints;
    }

    private record NamedPort(String container, int containerPort) {
    }

    private static Optional<NamedPort> portMapping(TaskDefinition taskDefinition, String portName) {
        for (ContainerDefinition definition : taskDefinition.getContainerDefinitions()) {
            if (definition.getPortMappings() == null) {
                continue;
            }
            for (PortMapping mapping : definition.getPortMappings()) {
                if (portName.equals(mapping.name())) {
                    return Optional.of(new NamedPort(definition.getName(), mapping.containerPort()));
                }
            }
        }
        return Optional.empty();
    }

    private static Integer parsePort(String port) {
        if (port == null) {
            return null;
        }
        try {
            return Integer.valueOf(port);
        } catch (NumberFormatException e) {
            LOG.debugv("Ignoring a Cloud Map instance port that is not a number: {0}", port);
            return null;
        }
    }

    private List<Map<String, Object>> registries(EcsServiceModel svc) {
        List<Map<String, Object>> registries = svc.getServiceRegistries();
        return registries != null ? registries : List.of();
    }

    /**
     * Builds the instance attributes AWS records for an ECS-registered instance. On AWS the
     * address of an awsvpc task is its ENI address, because that is where the task answers. In
     * Floci the ENI address is held at most on the VPC's Docker network, which peers outside that
     * VPC cannot reach, so an awsvpc task registers the address its container holds on
     * the network it was created on, and falls back to the ENI address only
     * when no running container can say what it holds. A bridge-mode task has no ENI and is
     * registered at the container's host address, as before.
     *
     * <p>The metadata attributes alongside it are the ones the ECS service discovery
     * documentation lists, so a caller can filter a {@code DiscoverInstances} response by them
     * the way it would on AWS. {@code EC2_INSTANCE_ID} is not among them: Floci runs every task
     * as a container rather than on a registered EC2 host, so there is no instance id to name.
     */
    private Map<String, String> instanceAttributes(EcsTask task, EcsServiceModel svc,
                                                   Map<String, Object> registry, String region) {
        Container container = containerFor(task, string(registry, "containerName"));
        String address = address(task, container);
        if (address == null || address.isBlank()) {
            return Map.of();
        }

        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("AWS_INSTANCE_IPV4", address);
        Integer port = instancePort(container, registry, address);
        if (port != null) {
            attributes.put("AWS_INSTANCE_PORT", String.valueOf(port));
        }
        putIfPresent(attributes, "AVAILABILITY_ZONE", task.getAvailabilityZone());
        putIfPresent(attributes, "REGION", region);
        putIfPresent(attributes, "ECS_SERVICE_NAME", svc.getServiceName());
        putIfPresent(attributes, "ECS_CLUSTER_NAME", nameFromArn(task.getClusterArn()));
        putIfPresent(attributes, "ECS_TASK_DEFINITION_FAMILY", familyFromArn(task.getTaskDefinitionArn()));
        return attributes;
    }

    /**
     * The attributes ECS gives the instance of a Service Connect endpoint (measured on AWS): the address and
     * port where the task answers, {@code AvailabilityZone}, {@code AvailabilityZoneId}, and {@code DeploymentId},
     * the ARN of the task set of the deployment that started the task. On AWS the port is the port mapping's
     * {@code containerPort}, where the task's Service Connect proxy listens; Floci runs no proxy on the serving side,
     * and the application listens there itself. The address is chosen as for a service registry ({@link
     * #address}), and a bridge-mode task advertises the host port its {@code containerPort} was published
     * on.
     */
    private Map<String, String> serviceConnectAttributes(EcsTask task, EcsServiceModel svc,
                                                         ServiceConnectEndpoint endpoint, String region) {
        Container container = containerFor(task, endpoint.containerName());
        String address = address(task, container);
        if (address == null || address.isBlank()) {
            return Map.of();
        }
        Map<String, String> attributes = new LinkedHashMap<>();
        attributes.put("AWS_INSTANCE_IPV4", address);
        attributes.put("AWS_INSTANCE_PORT", String.valueOf(publishedPort(container, endpoint.containerPort(), address)));
        if (task.getAvailabilityZone() != null && !task.getAvailabilityZone().isBlank()) {
            attributes.put("AvailabilityZone", task.getAvailabilityZone());
            attributes.put("AvailabilityZoneId", AvailabilityZoneIds.forZoneName(region, task.getAvailabilityZone()));
        }
        putIfPresent(attributes, "DeploymentId", taskSetArn(task, svc));
        return attributes;
    }

    /**
     * {@code arn:<partition>:ecs:<region>:<account>:task-set/<cluster>/<service>/<deployment id>}, from the service's
     * ARN; null for a task without a deployment or a service without a {@code service/<cluster>/<service>} ARN.
     */
    private static String taskSetArn(EcsTask task, EcsServiceModel svc) {
        if (task.getDeploymentId() == null || !AwsArnUtils.isArnFor(svc.getServiceArn(), "ecs", "service")
                || AwsArnUtils.parse(svc.getServiceArn()).resourceAfterType().indexOf('/') < 0) {
            return null;
        }
        return EcsService.taskSetArn(svc.getServiceArn(), task.getDeploymentId());
    }

    /** What {@link EcsContainerManager#resolveContainerHost} answers for the Docker host's published ports. */
    private static final String PUBLISHED_HOST = "127.0.0.1";

    /** Whether the task has an ENI address, as an awsvpc task does. */
    private static boolean isAwsvpc(EcsTask task) {
        return task.getPrivateIpAddress() != null && !task.getPrivateIpAddress().isBlank();
    }

    /**
     * Where a peer reaches the task's {@code container}: an awsvpc task at the address the container holds on the
     * network it was created on, or its ENI address when no running container can say; a bridge-mode task at the
     * container's host. Null when there is none.
     */
    private String address(EcsTask task, Container container) {
        if (isAwsvpc(task)) {
            return containerManager.resolvePeerAddress(container).orElse(task.getPrivateIpAddress());
        }
        return container != null ? containerManager.resolveContainerHost(container) : null;
    }

    private static void putIfPresent(Map<String, String> attributes, String key, String value) {
        if (value != null && !value.isBlank()) {
            attributes.put(key, value);
        }
    }

    /** The trailing name of an ECS ARN, which for a cluster ARN is the cluster name. */
    private static String nameFromArn(String arn) {
        if (arn == null) {
            return null;
        }
        return AwsArnUtils.resourceIfArnFor(arn, "ecs")
                .map(resource -> resource.substring(resource.lastIndexOf('/') + 1))
                .orElse(arn);
    }

    /** The family out of {@code .../task-definition/<family>:<revision>}, without the revision. */
    private static String familyFromArn(String taskDefinitionArn) {
        String name = nameFromArn(taskDefinitionArn);
        if (name == null) {
            return null;
        }
        int colon = name.lastIndexOf(':');
        return colon > 0 ? name.substring(0, colon) : name;
    }

    private Container containerFor(EcsTask task, String containerName) {
        if (task.getContainers() == null || task.getContainers().isEmpty()) {
            return null;
        }
        return task.getContainers().stream()
                .filter(c -> containerName == null || containerName.equals(c.getName()))
                .findFirst()
                .orElse(null);
    }

    /**
     * The port an SRV record would carry. An explicit {@code port} wins, as it does on AWS.
     * An awsvpc task is registered at its container's own address, where it listens on the
     * {@code containerPort} itself, even when Floci also published that port on a dynamic host
     * port. A bridge-mode task is registered at the host, so it advertises the host port its
     * {@code containerPort} was published on, falling back to the {@code containerPort} when
     * there is no matching binding.
     */
    private Integer instancePort(Container container, Map<String, Object> registry, String address) {
        Integer port = integer(registry, "port");
        if (port != null) {
            return port;
        }
        Integer containerPort = integer(registry, "containerPort");
        return containerPort == null ? null : publishedPort(container, containerPort, address);
    }

    /**
     * The port a peer reaches {@code containerPort} on at {@code address}: at the Docker host, the host port it was
     * published on, or the port itself without a matching binding; at an address of the container's own, as an
     * awsvpc task's, or a bridge-mode task's when Floci runs in Docker and reaches it on its network, the port itself.
     */
    private static int publishedPort(Container container, int containerPort, String address) {
        if (!PUBLISHED_HOST.equals(address) || container == null || container.getNetworkBindings() == null) {
            return containerPort;
        }
        return container.getNetworkBindings().stream()
                .filter(b -> containerPort == b.containerPort())
                .map(NetworkBinding::hostPort)
                .findFirst()
                .orElse(containerPort);
    }

    /**
     * The Cloud Map service id inside a registry ARN
     * ({@code arn:<partition>:servicediscovery:<region>:<account>:service/srv-xxxxxxxx}). Returns
     * {@code null} for an entry that names no service, which leaves it unregistered rather than
     * failing the task the caller asked for.
     */
    private String cloudMapServiceId(Map<String, Object> registry) {
        String registryArn = string(registry, "registryArn");
        if (registryArn == null || registryArn.isBlank()) {
            return null;
        }
        String serviceId = serviceIdOf(registryArn);
        if (serviceId == null) {
            LOG.warnv("Ignoring an ECS service registry whose registryArn names no Cloud Map service: {0}",
                    registryArn);
        }
        return serviceId;
    }

    /** The service id in a Cloud Map service ARN, {@code ...:service/srv-xxxxxxxx}; null for any other value. */
    static String serviceIdOf(String serviceArn) {
        String serviceId = AwsArnUtils.resourceIfArnFor(serviceArn, "servicediscovery")
                .filter(resource -> resource.startsWith("service/"))
                .map(resource -> resource.substring("service/".length()))
                .orElse("");
        return serviceId.isEmpty() || serviceId.contains("/") ? null : serviceId;
    }

    /** ECS registers a task under its task id, so a replacement task supersedes its predecessor. */
    private String instanceId(EcsTask task) {
        return nameFromArn(task.getTaskArn());
    }

    private static String string(Map<String, Object> registry, String key) {
        return registry.get(key) instanceof String value ? value : null;
    }

    private static Integer integer(Map<String, Object> registry, String key) {
        return registry.get(key) instanceof Number value ? value.intValue() : null;
    }
}

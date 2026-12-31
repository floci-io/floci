package io.floci.aws.services.eks;

import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.MissingNode;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * EKS Auto Mode's load balancing capability for Ingresses: while a cluster has it on, an Ingress whose IngressClass
 * names the {@code eks.amazonaws.com/alb} controller gets an Application Load Balancer, as on AWS (measured):
 *
 * <ul>
 *   <li>named {@code k8s-<namespace>-<name>-<hash>}, with the scheme and subnets of the class's
 *   {@code IngressClassParams}, else the {@code alb.ingress.kubernetes.io/scheme} annotation and one cluster subnet
 *   per Availability Zone with the scheme's load balancer role tag, and {@code internal} by default;</li>
 *   <li>an HTTP listener on port 80 whose default answers a fixed 404 ({@code text/plain}), or forwards to the
 *   Ingress's default backend;</li>
 *   <li>a rule per host and path, in order, forwarding to a target group of the backend Service: {@code Prefix /} is
 *   the path pattern {@code /*}, as AWS makes it, another {@code Prefix} path {@code /p} is {@code /p} and
 *   {@code /p/*}, and an {@code Exact} one is itself;</li>
 *   <li>target groups of the target type of the class's {@code IngressClassParams}, else the
 *   {@code alb.ingress.kubernetes.io/target-type} annotation, {@code ip} by default as on Auto Mode: an {@code ip}
 *   group registers the Service's ready endpoints at their pod addresses and ports, an {@code instance} group sits
 *   on the Service's NodePort with the cluster's node registered; each with an HTTP health check on the traffic
 *   port at the {@code alb.ingress.kubernetes.io/healthcheck-path} annotation's path, {@code /} by default, every
 *   15 seconds with a 5 second timeout;</li>
 *   <li>the tags Auto Mode sets, {@code eks:eks-cluster-name}, {@code ingress.eks.amazonaws.com/stack} and
 *   {@code ingress.eks.amazonaws.com/resource};</li>
 *   <li>its DNS name in the Ingress's {@code status.loadBalancer} once it can serve.</li>
 * </ul>
 *
 * <p>Floci's load balancers reach pods only on the VPC pod network, where pods hold addresses of the node's VPC
 * prefixes. A node on k3s's own network serves an {@code ip} Ingress as {@code instance}, through its Services'
 * NodePorts, and a route whose Service has no NodePort is left out, with a warning. Only port 80 is served: HTTPS
 * listeners and certificates aren't.
 */
final class EksAutoModeIngresses {

    private static final Logger LOG = Logger.getLogger(EksAutoModeIngresses.class);
    static final String ALB_CONTROLLER = "eks.amazonaws.com/alb"; // partition-literal: a Kubernetes controller name
    static final String STACK_TAG = "ingress.eks.amazonaws.com/stack"; // partition-literal: a tag key, not a host
    static final String RESOURCE_TAG = "ingress.eks.amazonaws.com/resource"; // partition-literal: a tag key
    static final String SCHEME_ANNOTATION = "alb.ingress.kubernetes.io/scheme";
    static final String TARGET_TYPE_ANNOTATION = "alb.ingress.kubernetes.io/target-type";
    static final String HEALTH_CHECK_PATH_ANNOTATION = "alb.ingress.kubernetes.io/healthcheck-path";
    private static final String PARAMS_GROUP = "eks.amazonaws.com"; // partition-literal: a Kubernetes API group
    private static final String DEFAULT_CLASS_ANNOTATION = "ingressclass.kubernetes.io/is-default-class";
    /** What Ingress names hash besides the Ingress, so a Service of the same name gets another name. */
    static final String KIND = "ingress/";
    /**
     * What an {@code ip} target group's name hashes instead of {@link #KIND}, so turning an Ingress from one target
     * type to the other makes a new group, as a group's target type can't change, while the old one still serves.
     */
    static final String IP_KIND = "ingress-ip/";
    static final String SERVICE_NAME_LABEL = "kubernetes.io/service-name";

    private final Ec2Service ec2;
    private final ElbV2Service elb;
    private final EksAutoModeElb resources;
    private final EksAutoModeKubectl kubectl;
    /** The warnings logged once per Ingress, by its stack and UID and the warning, so a pass every 10 s repeats none. */
    private final Set<String> warned = ConcurrentHashMap.newKeySet();

    EksAutoModeIngresses(Ec2Service ec2, ElbV2Service elb, EksAutoModeElb resources, EksAutoModeKubectl kubectl) {
        this.ec2 = ec2;
        this.elb = elb;
        this.resources = resources;
        this.kubectl = kubectl;
    }

    /**
     * A Service port an Ingress forwards to: its number and name, which its EndpointSlices' ports carry, the pod port
     * it forwards to when that is a number (0 when it names a container port), and the NodePort the node serves it
     * on (0 without one).
     */
    record Backend(String service, int port, int nodePort, String portName, int targetPort) {

        Backend(String service, int port, int nodePort) {
            this(service, port, nodePort, "", port);
        }

        String resource(AlbIngress ingress) {
            return ingress.stack() + "-" + service + ":" + port;
        }
    }

    /** A pod address and port an {@code ip} target group registers. */
    record Endpoint(String address, int port) { }

    /** A rule: the host it matches, if any, its path patterns, and the backend it forwards to. */
    record Route(String host, List<String> paths, Backend backend) { }

    /**
     * An Ingress that gets an Application Load Balancer, as its class and annotations configure it. A held one's
     * class names IngressClassParams that aren't there, so its load balancer is left as it is.
     */
    record AlbIngress(String namespace, String name, String uid, String scheme, List<String> subnets,
                      String healthCheckPath, String targetType, List<Route> routes, Backend defaultBackend,
                      boolean held) {

        AlbIngress(String namespace, String name, String uid, String scheme, List<String> subnets,
                   String healthCheckPath, String targetType, List<Route> routes, Backend defaultBackend) {
            this(namespace, name, uid, scheme, subnets, healthCheckPath, targetType, routes, defaultBackend, false);
        }

        static AlbIngress held(String namespace, String name, String uid) {
            return new AlbIngress(namespace, name, uid, null, List.of(), null, null, List.of(), null, true);
        }

        String stack() {
            return namespace + "/" + name;
        }

        /** Each backend once, the default one included. */
        List<Backend> backends() {
            Set<Backend> all = new LinkedHashSet<>();
            routes.forEach(route -> all.add(route.backend()));
            if (defaultBackend != null) {
                all.add(defaultBackend);
            }
            return List.copyOf(all);
        }
    }

    /**
     * Makes and updates the load balancers of the cluster's ALB Ingresses, and deletes those of gone ones.
     * {@code podPrefixes} are the VPC prefixes the running node hands its pods, none when it runs another pod
     * network: only then are pods reached, so only then is an Ingress served as {@code ip}. Null when the node's pod
     * network can't be read: the Ingresses that want {@code ip} are then left as they are for the pass.
     */
    void reconcile(Cluster cluster, String region, Instance node, List<String> podPrefixes) {
        JsonNode classes = kubectl.list(cluster, "ingressclasses");
        boolean anyAlbClass = false;
        for (JsonNode item : classes.path("items")) {
            anyAlbClass |= ALB_CONTROLLER.equals(JsonNodes.asText(item.path("spec").path("controller")));
        }
        // Without an ALB class no Ingress gets a load balancer, so the other lists aren't read.
        List<AlbIngress> ingresses = !anyAlbClass ? List.of() : albIngresses(kubectl.list(cluster, "ingresses"),
                classes, ingressClassParams(cluster), kubectl.list(cluster, "services"));
        boolean networkKnown = podPrefixes != null;
        if (!networkKnown && ingresses.stream().anyMatch(ingress -> !ingress.held() && "ip".equals(ingress.targetType()))) {
            LOG.warnv("EKS cluster {0}''s ip Ingresses are left as they are this pass: its node''s pod network "
                    + "can''t be read", cluster.getName());
        }
        boolean podsReachable = networkKnown && !podPrefixes.isEmpty();
        // Only an Ingress served as ip needs the Services' endpoints.
        boolean anyIp = podsReachable
                && ingresses.stream().anyMatch(ingress -> !ingress.held() && "ip".equals(ingress.targetType()));
        Map<String, List<Endpoint>> endpoints = Map.of();
        if (anyIp) {
            try {
                endpoints = readyEndpoints(kubectl.list(cluster, "endpointslices"), podPrefixes, node);
            } catch (IllegalStateException e) {
                // The ip Ingresses keep the targets they have; the others don't need the endpoints.
                LOG.warnv("EKS cluster {0}''s ip Ingresses keep their targets this pass: {1}", cluster.getName(),
                        e.getMessage());
                endpoints = null;
            }
        }
        Set<String> current = new HashSet<>();
        ingresses.forEach(ingress -> current.add(warningPrefix(cluster, ingress)));
        // A gone Ingress's warnings are forgotten, so one made again under its name warns again.
        warned.removeIf(key -> key.startsWith(cluster.getArn() + "\n")
                && !current.contains(key.substring(0, key.lastIndexOf('\n') + 1)));
        Map<String, LoadBalancer> existing = resources.loadBalancersOf(cluster, region, STACK_TAG, KIND, "application");
        for (AlbIngress ingress : ingresses) {
            LoadBalancer lb = existing.remove(ingress.stack());
            // Without the node's pod network, an ip Ingress can't be told apart from one served as instance.
            if (ingress.held() || (!networkKnown && "ip".equals(ingress.targetType()))) {
                continue;
            }
            // One Ingress ELBv2 refuses, for its subnets say, leaves the others served.
            try {
                List<String> replacement = null;
                if (lb != null && !ingress.scheme().equals(lb.getScheme())) {
                    replacement = subnets(cluster, region, ingress);
                    if (replacement.size() < minimumAlbSubnets(region)) {
                        LOG.warnv("Ingress {0} of EKS cluster {1} keeps its load balancer: too few eligible subnets "
                                + "for scheme {2}", ingress.stack(), cluster.getName(), ingress.scheme());
                        continue;
                    }
                    try {
                        elb.validateAlbSubnets(region, replacement);
                    } catch (RuntimeException e) {
                        LOG.warnv("Ingress {0} of EKS cluster {1} keeps its load balancer: replacement subnets "
                                + "are invalid for scheme {2}: {3}", ingress.stack(), cluster.getName(),
                                ingress.scheme(), e.getMessage());
                        continue;
                    }
                    // A load balancer's scheme can't change, so another scheme takes another load balancer.
                    delete(cluster, region, ingress.stack(), lb);
                    lb = null;
                }
                if (lb == null) {
                    lb = createLoadBalancer(cluster, region, ingress, replacement);
                } else {
                    keepSubnets(cluster, region, ingress, lb);
                }
                if (ensureRouting(cluster, region, ingress, lb, node, podsReachable, endpoints)) {
                    kubectl.writeHostname(cluster, "ingress", ingress.namespace(), ingress.name(), ingress.uid(),
                            lb.getDnsName());
                }
            } catch (RuntimeException e) {
                LOG.warnv("Ingress {0} of EKS cluster {1} gets no load balancer: {2}", ingress.stack(),
                        cluster.getName(), e.getMessage());
            }
        }
        existing.forEach((stack, lb) -> delete(cluster, region, stack, lb));
    }

    /**
     * The cluster's IngressClassParams; none on a node started before Floci installed the kind. Any other failed read
     * stops the pass, so no load balancer is made without the settings a class gives it.
     */
    private JsonNode ingressClassParams(Cluster cluster) {
        try {
            return kubectl.list(cluster, "ingressclassparams");
        } catch (IllegalStateException e) {
            if (e.getMessage() != null && e.getMessage().contains("doesn't have a resource type")) {
                return MissingNode.getInstance();
            }
            throw e;
        }
    }

    /** Deletes every load balancer made for the cluster's Ingresses, with their listeners and target groups. */
    void deleteLoadBalancers(Cluster cluster, String region) {
        resources.loadBalancersOf(cluster, region, STACK_TAG, KIND, "application")
                .forEach((stack, lb) -> delete(cluster, region, stack, lb));
    }

    /**
     * The Ingresses of these {@code kubectl get ... -o json} lists that get an Application Load Balancer: those of
     * an IngressClass naming the ALB controller, or of no class while such a class is the default, with a target type
     * other than {@code ip}.
     */
    static List<AlbIngress> albIngresses(JsonNode ingresses, JsonNode classes, JsonNode params, JsonNode services) {
        Map<String, JsonNode> albClasses = new HashMap<>();
        String defaultClass = null;
        for (JsonNode item : classes.path("items")) {
            if (ALB_CONTROLLER.equals(JsonNodes.asText(item.path("spec").path("controller")))) {
                String name = JsonNodes.asText(item.path("metadata").path("name"));
                albClasses.put(name, item);
                if ("true".equals(JsonNodes.asText(item.path("metadata").path("annotations").path(DEFAULT_CLASS_ANNOTATION)))) {
                    defaultClass = name;
                }
            }
        }
        Map<String, JsonNode> paramsByName = new HashMap<>();
        params.path("items").forEach(item -> paramsByName.put(JsonNodes.asText(item.path("metadata").path("name")), item));
        Map<String, JsonNode> servicesByStack = new HashMap<>();
        services.path("items").forEach(item -> servicesByStack.put(JsonNodes.asText(item.path("metadata").path("namespace"))
                + "/" + JsonNodes.asText(item.path("metadata").path("name")), item));

        List<AlbIngress> found = new ArrayList<>();
        for (JsonNode item : ingresses.path("items")) {
            JsonNode metadata = item.path("metadata");
            JsonNode spec = item.path("spec");
            String className = JsonNodes.asText(spec.path("ingressClassName"), defaultClass == null ? "" : defaultClass);
            JsonNode ingressClass = albClasses.get(className);
            if (ingressClass == null) {
                continue;
            }
            JsonNode classParams = paramsOf(ingressClass, paramsByName);
            if (classParams == null) {
                // As the Load Balancer Controller fails such an Ingress: the annotations don't stand in for the
                // class's settings, so its load balancer keeps the ones it has.
                LOG.warnv("Ingress {0}/{1} is left as it is: its IngressClass {2} names IngressClassParams {3}, "
                        + "which aren''t there", JsonNodes.asText(metadata.path("namespace")),
                        JsonNodes.asText(metadata.path("name")),
                        className, JsonNodes.asText(ingressClass.path("spec").path("parameters").path("name")));
                found.add(AlbIngress.held(JsonNodes.asText(metadata.path("namespace")), JsonNodes.asText(metadata.path("name")),
                        JsonNodes.asText(metadata.path("uid"), "")));
                continue;
            }
            JsonNode annotations = metadata.path("annotations");
            // Auto Mode's default target type is ip, not instance (EKS user guide, Auto Mode load balancing).
            String targetType = JsonNodes.asText(classParams.path("targetType"),
                    JsonNodes.asText(annotations.path(TARGET_TYPE_ANNOTATION), "ip"));
            String namespace = JsonNodes.asText(metadata.path("namespace"));
            List<String> subnets = new ArrayList<>();
            classParams.path("subnets").path("ids").forEach(id -> subnets.add(JsonNodes.asText(id)));
            List<Route> routes = new ArrayList<>();
            // As the Load Balancer Controller builds them: the rules in the order the Ingress lists them, and each
            // rule's paths in their precedence.
            for (JsonNode rule : spec.path("rules")) {
                List<JsonNode> paths = new ArrayList<>();
                rule.path("http").path("paths").forEach(paths::add);
                for (int i : precedence(paths)) {
                    Backend backend = backend(paths.get(i).path("backend"), namespace, servicesByStack);
                    if (backend != null) {
                        routes.add(new Route(JsonNodes.asText(rule.path("host"), null), pathPatterns(paths.get(i)), backend));
                    }
                }
            }
            found.add(new AlbIngress(namespace, JsonNodes.asText(metadata.path("name")), JsonNodes.asText(metadata.path("uid"), ""),
                    JsonNodes.asText(classParams.path("scheme"), JsonNodes.asText(annotations.path(SCHEME_ANNOTATION), "internal")),
                    List.copyOf(subnets), JsonNodes.asText(annotations.path(HEALTH_CHECK_PATH_ANNOTATION), "/"),
                    targetType, List.copyOf(routes), backend(spec.path("defaultBackend"), namespace, servicesByStack)));
        }
        return found;
    }

    /**
     * One Ingress rule's paths' indexes in the order they are matched, as the AWS Load Balancer Controller orders
     * them: {@code Exact} paths first, then {@code Prefix} paths longest first, then {@code ImplementationSpecific}
     * ones, each in the order the rule lists them otherwise.
     */
    static List<Integer> precedence(List<JsonNode> paths) {
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < paths.size(); i++) {
            order.add(i);
        }
        order.sort(Comparator.comparingInt((Integer i) -> pathRank(paths.get(i)))
                .thenComparingInt(i -> "Prefix".equals(pathType(paths.get(i)))
                        ? -JsonNodes.asText(paths.get(i).path("path"), "/").length() : 0));
        return order;
    }

    private static int pathRank(JsonNode path) {
        return switch (pathType(path)) {
            case "Exact" -> 0;
            case "Prefix" -> 1;
            default -> 2;
        };
    }

    private static String pathType(JsonNode path) {
        return JsonNodes.asText(path.path("pathType"), "ImplementationSpecific");
    }

    /**
     * The spec of the IngressClassParams a class names, missing when it names none, and null when it names ones that
     * aren't there.
     */
    private static JsonNode paramsOf(JsonNode ingressClass, Map<String, JsonNode> paramsByName) {
        JsonNode reference = ingressClass.path("spec").path("parameters");
        if (!"IngressClassParams".equals(JsonNodes.asText(reference.path("kind")))
                || !PARAMS_GROUP.equals(JsonNodes.asText(reference.path("apiGroup")))) {
            return MissingNode.getInstance();
        }
        JsonNode found = paramsByName.get(JsonNodes.asText(reference.path("name")));
        return found == null ? null : found.path("spec");
    }

    /**
     * The TCP Service port a backend names, by number or name, with its NodePort when it has one; null when the
     * Service or the port isn't there.
     */
    private static Backend backend(JsonNode backend, String namespace, Map<String, JsonNode> servicesByStack) {
        JsonNode service = backend.path("service");
        String name = JsonNodes.asText(service.path("name"), null);
        JsonNode found = name == null ? null : servicesByStack.get(namespace + "/" + name);
        if (found == null) {
            return null;
        }
        JsonNode wanted = service.path("port");
        for (JsonNode port : found.path("spec").path("ports")) {
            boolean matches = (wanted.has("number") ? JsonNodes.asInt(wanted.path("number"), 0) == JsonNodes.asInt(port.path("port"), 0)
                    : JsonNodes.asText(wanted.path("name")).equals(JsonNodes.asText(port.path("name"))))
                    // A port number a Service also serves over UDP takes its TCP NodePort.
                    && "TCP".equals(JsonNodes.asText(port.path("protocol"), "TCP"));
            if (matches) {
                int number = JsonNodes.asInt(port.path("port"), 0);
                JsonNode targetPort = port.path("targetPort");
                // A Service port without a targetPort forwards to its own number; a named one, to a container port.
                int target = targetPort.isMissingNode() || targetPort.isNull() ? number
                        : targetPort.isNumber() ? targetPort.asInt() : 0;
                return new Backend(name, number, Math.max(JsonNodes.asInt(port.path("nodePort"), 0), 0),
                        JsonNodes.asText(port.path("name"), ""), target);
            }
        }
        return null;
    }

    /**
     * The ready endpoints of each Service port, by {@code namespace/service:portName}, from these EndpointSlices:
     * the addresses Floci's load balancers reach, those of the node's VPC prefixes and the node's own, which a
     * {@code hostNetwork} pod holds. An endpoint whose {@code ready} condition is missing counts as ready, as the
     * EndpointSlice API says.
     */
    static Map<String, List<Endpoint>> readyEndpoints(JsonNode slices, List<String> podPrefixes, Instance node) {
        String nodeAddress = node == null ? null : node.getPrivateIpAddress();
        Map<String, List<Endpoint>> found = new HashMap<>();
        for (JsonNode slice : slices.path("items")) {
            JsonNode metadata = slice.path("metadata");
            String service = JsonNodes.asText(metadata.path("labels").path(SERVICE_NAME_LABEL), null);
            if (service == null || !"IPv4".equals(JsonNodes.asText(slice.path("addressType"), "IPv4"))) {
                continue;
            }
            for (JsonNode port : slice.path("ports")) {
                if (!"TCP".equals(JsonNodes.asText(port.path("protocol"), "TCP")) || JsonNodes.asInt(port.path("port"), 0) <= 0) {
                    continue;
                }
                List<Endpoint> ready = found.computeIfAbsent(endpointKey(JsonNodes.asText(metadata.path("namespace")),
                        service, JsonNodes.asText(port.path("name"), "")), k -> new ArrayList<>());
                for (JsonNode endpoint : slice.path("endpoints")) {
                    if (endpoint.path("conditions").path("ready").isBoolean()
                            && !endpoint.path("conditions").path("ready").asBoolean()) {
                        continue;
                    }
                    for (JsonNode address : endpoint.path("addresses")) {
                        String ip = JsonNodes.asText(address, "");
                        if (ip.equals(nodeAddress) || podPrefixes.stream().anyMatch(p -> CidrCanonicalizer.contains(p, ip))) {
                            Endpoint reachable = new Endpoint(ip, JsonNodes.asInt(port.path("port"), 0));
                            if (!ready.contains(reachable)) {
                                ready.add(reachable);
                            }
                        }
                    }
                }
            }
        }
        return found;
    }

    /** The ALB path patterns of an Ingress path: {@code Prefix /} is {@code /*}, as AWS makes it (measured). */
    static List<String> pathPatterns(JsonNode path) {
        String value = JsonNodes.asText(path.path("path"), "/");
        String type = JsonNodes.asText(path.path("pathType"), "ImplementationSpecific");
        if (!"Prefix".equals(type)) {
            return List.of(value);
        }
        if ("/".equals(value)) {
            return List.of("/*");
        }
        String trimmed = value.endsWith("/") ? value.substring(0, value.length() - 1) : value;
        return List.of(trimmed, trimmed + "/*");
    }

    private LoadBalancer createLoadBalancer(Cluster cluster, String region, AlbIngress ingress,
                                            List<String> replacement) {
        List<String> subnets = replacement == null ? subnets(cluster, region, ingress) : replacement;
        LoadBalancer lb = elb.createLoadBalancer(region, EksAutoModeElb.resourceName(cluster, KIND, ingress.stack(), ""),
                ingress.scheme(), "application", "ipv4", subnets, List.of(),
                tags(cluster, ingress, "LoadBalancer"));
        LOG.infov("Created Application Load Balancer {0} for Ingress {1} of EKS cluster {2}",
                lb.getLoadBalancerName(), ingress.stack(), cluster.getName());
        return lb;
    }

    /** The load balancer moves to the subnets the Ingress's class names now, when they differ. */
    private void keepSubnets(Cluster cluster, String region, AlbIngress ingress, LoadBalancer lb) {
        List<String> wanted = subnets(cluster, region, ingress);
        List<String> have = lb.getAvailabilityZones() == null ? List.of()
                : lb.getAvailabilityZones().stream().map(AvailabilityZone::getSubnetId).toList();
        if (ingress.subnets().isEmpty() && wanted.size() < minimumAlbSubnets(region)) {
            LOG.warnv("Ingress {0} of EKS cluster {1} keeps its current subnets: too few eligible subnets",
                    ingress.stack(), cluster.getName());
            return;
        }
        if (!wanted.isEmpty() && !Set.copyOf(wanted).equals(Set.copyOf(have))) {
            elb.setSubnets(region, lb.getLoadBalancerArn(), wanted);
        }
    }

    private int minimumAlbSubnets(String region) {
        return elb.requiresTwoAlbZones(region) ? 2 : 1;
    }

    private List<String> subnets(Cluster cluster, String region, AlbIngress ingress) {
        if (!ingress.subnets().isEmpty()) {
            return ingress.subnets();
        }
        return EksAutoModeSubnets.forScheme(ec2, cluster, region, ingress.scheme());
    }

    /**
     * Makes the Ingress's target groups, the node's registration and the listener where missing, sets its rules to
     * the Ingress's routes when they differ, and removes the target groups no route forwards to any more. Answers
     * whether the load balancer can serve: the node is registered.
     */
    private boolean ensureRouting(Cluster cluster, String region, AlbIngress ingress, LoadBalancer lb, Instance node,
                                  boolean podsReachable, Map<String, List<Endpoint>> endpoints) {
        boolean fellBack = "ip".equals(ingress.targetType()) && !podsReachable;
        boolean ip = "ip".equals(ingress.targetType()) && podsReachable;
        if (fellBack && warnOnce(cluster, ingress, "instance")) {
            LOG.infov("Ingress {0} of EKS cluster {1} is served as target type instance, through its Services'' "
                    + "NodePorts: Floci''s load balancers reach pods only on the VPC pod network "
                    + "(FLOCI_SERVICES_EKS_VPC_POD_NETWORK)", ingress.stack(), cluster.getName());
        }
        Map<String, TargetGroup> groups = targetGroupsOf(cluster, region, ingress.stack());
        Map<Backend, String> groupArns = new HashMap<>();
        Set<String> wanted = new LinkedHashSet<>();
        for (Backend backend : ingress.backends()) {
            if (!ip && backend.nodePort() == 0) {
                if (!warnOnce(cluster, ingress, "no-node-port " + backend.service() + ":" + backend.port())) {
                    continue;
                }
                if (fellBack) {
                    LOG.warnv("Ingress {0} of EKS cluster {1} leaves out its routes to Service {2} port {3}: it has no "
                            + "NodePort, and without the VPC pod network (FLOCI_SERVICES_EKS_VPC_POD_NETWORK) Floci''s "
                            + "load balancers reach the node, not its pods", ingress.stack(), cluster.getName(),
                            backend.service(), String.valueOf(backend.port()));
                } else {
                    LOG.warnv("Ingress {0} of EKS cluster {1} leaves out its routes to Service {2} port {3}: target "
                            + "type instance needs a NodePort, which it has none of", ingress.stack(), cluster.getName(),
                            backend.service(), String.valueOf(backend.port()));
                }
                continue;
            }
            // A failed endpoints read leaves an ip group's targets as they are.
            List<Endpoint> ready = endpoints == null ? null
                    : endpoints.getOrDefault(endpointKey(ingress.namespace(), backend.service(), backend.portName()), List.of());
            String name = ip ? ipGroupName(cluster, ingress.stack(), backend)
                    : EksAutoModeElb.resourceName(cluster, KIND, ingress.stack(), "-" + backend.nodePort());
            wanted.add(name);
            TargetGroup group = groups.get(name);
            if (group == null) {
                String vpcId = cluster.getResourcesVpcConfig() == null ? null : cluster.getResourcesVpcConfig().getVpcId();
                group = elb.createTargetGroup(region, name, "HTTP", null,
                        ip ? ipGroupPort(backend, ready == null ? List.of() : ready) : backend.nodePort(),
                        vpcId, ip ? "ip" : "instance", "HTTP", "traffic-port", true, ingress.healthCheckPath(), 15, 5,
                        null, null, null, "ipv4", tags(cluster, ingress, backend.resource(ingress)));
            } else if (!ingress.healthCheckPath().equals(group.getHealthCheckPath())) {
                elb.modifyTargetGroup(region, group.getTargetGroupArn(), null, null, null, ingress.healthCheckPath(),
                        null, null, null, null, null);
            }
            if (ip) {
                if (ready != null) {
                    setTargets(region, group, ready);
                }
            } else {
                resources.registerNode(region, group, node);
            }
            groupArns.put(backend, group.getTargetGroupArn());
        }
        String defaultGroup = ingress.defaultBackend() == null ? null : groupArns.get(ingress.defaultBackend());
        Action defaultAction = defaultGroup == null ? notFound() : forward(defaultGroup);
        List<Listener> listeners = elb.describeListeners(region, lb.getLoadBalancerArn(), null);
        Listener listener = listeners.stream().filter(l -> Integer.valueOf(80).equals(l.getPort())).findFirst()
                .orElseGet(() -> elb.createListener(region, lb.getLoadBalancerArn(), "HTTP", 80, null, null,
                        List.of(defaultAction), null, tags(cluster, ingress, "LoadBalancer")));
        if (!sameAction(listener.getDefaultActions(), defaultAction)) {
            // A default backend added, changed or dropped since the listener was made.
            elb.modifyListener(region, listener.getListenerArn(), null, null, null, null, List.of(defaultAction), null);
        }
        setRules(region, listener, ingress, groupArns);
        groups.forEach((name, group) -> {
            if (!wanted.contains(name)) {
                elb.deleteTargetGroup(region, group.getTargetGroupArn());
            }
        });
        return ip || node != null;
    }

    /**
     * An {@code ip} target group's name: the Service port's number, with the Service hashed in, as two Services of one
     * Ingress may serve one port number.
     */
    static String ipGroupName(Cluster cluster, String stack, Backend backend) {
        return EksAutoModeElb.resourceName(cluster, IP_KIND + backend.service() + ":", stack, "-" + backend.port());
    }

    /**
     * The target groups made for the Ingress {@code stack}, both types, in one inventory pass: an {@code instance}
     * group's name hashes {@link #KIND}, an {@code ip} group's the Service its resource tag names.
     */
    private Map<String, TargetGroup> targetGroupsOf(Cluster cluster, String region, String stack) {
        return resources.targetGroupsOf(cluster, region, STACK_TAG, tags -> {
            String resource = tags == null ? null : tags.get(RESOURCE_TAG);
            if (resource == null || !resource.startsWith(stack + "-") || resource.lastIndexOf(':') <= stack.length() + 1) {
                return List.of(KIND);
            }
            return List.of(KIND, IP_KIND + resource.substring(stack.length() + 1, resource.lastIndexOf(':')) + ":");
        }, stack);
    }

    /** The key {@link #readyEndpoints} files a Service port's endpoints under. */
    static String endpointKey(String namespace, String service, String portName) {
        return namespace + "/" + service + ":" + portName;
    }

    /**
     * An {@code ip} target group's port: the Service's numeric target port, else, for a named one, the port its
     * first ready endpoint serves, else the Service port. Each target is registered with its own pod port.
     */
    private static int ipGroupPort(Backend backend, List<Endpoint> ready) {
        if (backend.targetPort() > 0) {
            return backend.targetPort();
        }
        return ready.isEmpty() ? backend.port() : ready.getFirst().port();
    }

    /** The group's targets become the Service's ready endpoints: new ones registered, gone ones deregistered. */
    private void setTargets(String region, TargetGroup group, List<Endpoint> ready) {
        Set<Endpoint> missing = new LinkedHashSet<>(ready);
        List<TargetDescription> gone = new ArrayList<>();
        List<TargetDescription> have = group.getTargets() == null ? List.of() : List.copyOf(group.getTargets());
        for (TargetDescription target : have) {
            Integer port = target.getPort() == null ? group.getPort() : target.getPort();
            if (port == null || !missing.remove(new Endpoint(target.getId(), port))) {
                gone.add(target);
            }
        }
        // New pods are registered before gone ones leave, so a rollout that replaces every pod never empties the group.
        if (!missing.isEmpty()) {
            List<TargetDescription> added = new ArrayList<>();
            for (Endpoint endpoint : missing) {
                TargetDescription target = new TargetDescription();
                target.setId(endpoint.address());
                target.setPort(endpoint.port());
                added.add(target);
            }
            elb.registerTargets(region, group.getTargetGroupArn(), added);
        }
        if (!gone.isEmpty()) {
            elb.deregisterTargets(region, group.getTargetGroupArn(), gone);
        }
    }

    private static String warningPrefix(Cluster cluster, AlbIngress ingress) {
        return cluster.getArn() + "\n" + ingress.stack() + " " + ingress.uid() + "\n";
    }

    /** Whether this is the first time the Ingress meets {@code what}, so its warning is logged once. */
    private boolean warnOnce(Cluster cluster, AlbIngress ingress, String what) {
        return warned.add(warningPrefix(cluster, ingress) + what);
    }

    /** The listener's rules become the Ingress's routes, in order from priority 1, when they differ. */
    private void setRules(String region, Listener listener, AlbIngress ingress, Map<Backend, String> groupArns) {
        List<Rule> current = elb.describeRules(region, listener.getListenerArn(), null).stream()
                .filter(rule -> !"default".equals(rule.getPriority())).toList();
        List<String> desired = new ArrayList<>();
        // A route whose backend has no target group, one Floci can't serve, is left out.
        List<Route> routes = ingress.routes().stream().filter(route -> groupArns.containsKey(route.backend())).toList();
        for (Route route : routes) {
            desired.add(route.host() + " " + route.paths() + " " + groupArns.get(route.backend()));
        }
        List<String> have = current.stream().map(EksAutoModeIngresses::describe).toList();
        if (have.equals(desired)) {
            return;
        }
        current.forEach(rule -> elb.deleteRule(region, rule.getRuleArn()));
        int priority = 1;
        for (Route route : routes) {
            List<RuleCondition> conditions = new ArrayList<>();
            if (route.host() != null) {
                conditions.add(condition("host-header", List.of(route.host())));
            }
            conditions.add(condition("path-pattern", route.paths()));
            elb.createRule(region, listener.getListenerArn(), conditions, priority++,
                    List.of(forward(groupArns.get(route.backend()))), Map.of());
        }
    }

    /** A rule as {@link #setRules} compares it: its host, its path patterns and the target group it forwards to. */
    private static String describe(Rule rule) {
        String host = null;
        List<String> paths = List.of();
        for (RuleCondition condition : rule.getConditions()) {
            if ("host-header".equals(condition.getField())) {
                host = condition.getValues().isEmpty() ? null : condition.getValues().getFirst();
            } else if ("path-pattern".equals(condition.getField())) {
                paths = condition.getValues();
            }
        }
        String target = rule.getActions().isEmpty() ? null : rule.getActions().getFirst().getTargetGroupArn();
        return host + " " + paths + " " + target;
    }

    private static RuleCondition condition(String field, List<String> values) {
        RuleCondition condition = new RuleCondition();
        condition.setField(field);
        condition.setValues(new ArrayList<>(values));
        if ("host-header".equals(field)) {
            condition.setHostHeaderValues(new ArrayList<>(values));
        } else {
            condition.setPathPatternValues(new ArrayList<>(values));
        }
        return condition;
    }

    private static boolean sameAction(List<Action> actions, Action wanted) {
        if (actions == null || actions.size() != 1) {
            return false;
        }
        Action have = actions.getFirst();
        return Objects.equals(have.getType(), wanted.getType())
                && Objects.equals(have.getTargetGroupArn(), wanted.getTargetGroupArn())
                && Objects.equals(have.getFixedResponseStatusCode(), wanted.getFixedResponseStatusCode());
    }

    private static Action forward(String targetGroupArn) {
        Action action = new Action();
        action.setType("forward");
        action.setTargetGroupArn(Objects.requireNonNull(targetGroupArn));
        return action;
    }

    /** The listener's default without a default backend: a fixed 404, as AWS makes it (measured). */
    private static Action notFound() {
        Action action = new Action();
        action.setType("fixed-response");
        action.setFixedResponseStatusCode("404");
        action.setFixedResponseContentType("text/plain");
        return action;
    }

    private static Map<String, String> tags(Cluster cluster, AlbIngress ingress, String resource) {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put(EksAutoModeElb.CLUSTER_TAG, cluster.getName());
        tags.put(STACK_TAG, ingress.stack());
        tags.put(RESOURCE_TAG, resource);
        return tags;
    }

    private void delete(Cluster cluster, String region, String stack, LoadBalancer lb) {
        resources.delete(cluster, region, STACK_TAG, KIND, stack, lb);
        targetGroupsOf(cluster, region, stack).values()
                .forEach(group -> elb.deleteTargetGroup(region, group.getTargetGroupArn()));
        LOG.infov("Deleted Application Load Balancer {0} of Ingress {1} of EKS cluster {2}",
                lb.getLoadBalancerName(), stack, cluster.getName());
    }
}

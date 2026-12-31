package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.SequenceNode;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpRequest.BodyPublishers;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Hands Cortex what a workspace holds besides its samples, as the workspace's tenant: its rule groups, through the
 * ruler's configuration API ({@code /api/v1/rules}), and its alert manager definition, through the Alertmanager's
 * ({@code /api/v1/alerts}); and deletes a tenant's whole configuration and blocks when its workspace goes. Both APIs
 * check what they are given as Prometheus and Alertmanager do and answer 400 with the reason when they refuse it,
 * which {@link #put} returns for the caller to answer with.
 *
 * <p>Every call AMP's control plane makes to Cortex goes through here, so a test that runs without Docker replaces
 * this one bean, and an empty {@link #ready()} is what Floci does when no Cortex can be started: the contents are
 * kept, as before Cortex ran them, and handed over when it starts.
 */
@ApplicationScoped
public class CortexAdminClient {

    static final String YAML = "application/yaml";

    private static final Logger LOG = Logger.getLogger(CortexAdminClient.class);

    private final CortexSidecarManager manager;
    private final HttpClient httpClient;

    @Inject
    public CortexAdminClient(CortexSidecarManager manager) {
        this(manager, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build());
    }

    CortexAdminClient(CortexSidecarManager manager, HttpClient httpClient) {
        this.manager = manager;
        this.httpClient = httpClient;
    }

    /** A ready Cortex, starting it if need be; throws when none can start. */
    CortexSidecarManager.Ready require() {
        return manager.ready();
    }

    /** A ready Cortex, starting it if need be; empty, with the reason logged, when none can start. */
    Optional<CortexSidecarManager.Ready> ready() {
        try {
            return Optional.of(manager.ready());
        } catch (RuntimeException e) {
            LOG.warnv("Cortex could not be started, so AMP''s rule groups and alert manager definitions are kept"
                    + " without being run: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /** Whether Cortex is running, so that what is deleted from a workspace must be deleted from it too. */
    boolean isStarted() {
        return manager.isStarted();
    }

    /** The Cortex in use, without starting one: empty while none is. */
    Optional<CortexSidecarManager.InUse> inUse() {
        return manager.inUse();
    }

    /**
     * Cortex's own metrics, every tenant's, in the Prometheus text format {@code /metrics} serves them in; empty when
     * Cortex does not give them. They are read once a minute, so a Cortex that does not answer is logged at debug
     * level, and one that answers with an error as {@link #send} logs it.
     */
    Optional<String> metrics(String url) {
        try {
            return Optional.of(send(url, null, "GET", "/metrics", null, false).body());
        } catch (AwsException e) {
            LOG.debugv("Cortex''s metrics could not be read: {0}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Whether Cortex keeps what it holds from one container to the next, so what was deleted while none ran is deleted
     * from it when it is next used.
     */
    boolean keepsData() {
        return manager.keepsData();
    }

    /** Gives the managed Cortex its runtime configuration; false for a Cortex Floci did not start. */
    boolean writeRuntimeConfig(String yaml) {
        return manager.writeRuntimeConfig(yaml);
    }

    /** Stores a rule group in the tenant's namespace, replacing one of its name; the reason Cortex refused it, or null. */
    String putRuleGroup(String url, String tenant, String namespace, String group) {
        return put(url, tenant, "/api/v1/rules/" + segment(namespace), group);
    }

    /** Deletes the tenant's rule group from its namespace. */
    void deleteRuleGroup(String url, String tenant, String namespace, String group) {
        send(url, tenant, "DELETE", "/api/v1/rules/" + segment(namespace) + "/" + segment(group), null, true);
    }

    /** Deletes the tenant's namespace with every rule group in it. */
    void deleteNamespace(String url, String tenant, String namespace) {
        send(url, tenant, "DELETE", "/api/v1/rules/" + segment(namespace), null, true);
    }

    /** The names of the rule groups Cortex holds in the tenant's namespace. */
    List<String> ruleGroupNames(String url, String tenant, String namespace) {
        Answer answer = send(url, tenant, "GET", "/api/v1/rules/" + segment(namespace), null, true);
        List<String> names = new ArrayList<>();
        if (answer.status() == 404) {
            return names;
        }
        // Cortex answers {namespace: [group, ...]}.
        if (CortexYaml.compose(answer.body()) instanceof MappingNode namespaces) {
            for (NodeTuple entry : namespaces.getValue()) {
                if (entry.getValueNode() instanceof SequenceNode groups) {
                    for (Node group : groups.getValue()) {
                        if (group instanceof MappingNode members) {
                            String name = CortexYaml.scalar(members, "name");
                            if (name != null) {
                                names.add(name);
                            }
                        }
                    }
                }
            }
        }
        return names;
    }

    /**
     * The rule groups namespaces Cortex holds, by tenant: every tenant's, from the ruler's listing of them all, which
     * answers {@code {tenant: {namespace: [group, ...]}}}.
     */
    Map<String, Set<String>> ruleNamespaces(String url) {
        Map<String, Set<String>> held = new HashMap<>();
        if (listing(url, "/ruler/rule_groups") instanceof MappingNode tenants) {
            for (NodeTuple tenant : tenants.getValue()) {
                String name = CortexYaml.text(tenant.getKeyNode());
                if (name == null) {
                    continue;
                }
                Set<String> namespaces = held.computeIfAbsent(name, ignored -> new HashSet<>());
                if (tenant.getValueNode() instanceof MappingNode names) {
                    for (NodeTuple namespace : names.getValue()) {
                        String namespaceName = CortexYaml.text(namespace.getKeyNode());
                        if (namespaceName != null) {
                            namespaces.add(namespaceName);
                        }
                    }
                }
            }
        }
        return held;
    }

    /**
     * The tenants Cortex holds an Alertmanager configuration of, from the Alertmanager's listing of them all, which
     * answers {@code {tenant: {template_files: ..., alertmanager_config: ...}}}.
     */
    Set<String> alertManagerTenants(String url) {
        Set<String> held = new HashSet<>();
        if (listing(url, "/multitenant_alertmanager/configs") instanceof MappingNode tenants) {
            for (NodeTuple tenant : tenants.getValue()) {
                String name = CortexYaml.text(tenant.getKeyNode());
                if (name != null) {
                    held.add(name);
                }
            }
        }
        return held;
    }

    /**
     * One of Cortex's listings of every tenant's configurations, which take no tenant: as big as everything Cortex
     * holds, so read whatever its size.
     */
    private Node listing(String url, String path) {
        String body = send(url, null, "GET", path, null, false).body();
        try {
            return CortexYaml.composeWhole(body);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InternalServerException", "Cortex answered " + path + " with no YAML: "
                    + e.getMessage(), 500);
        }
    }

    /** Stores the tenant's alert manager definition, replacing any; the reason Cortex refused it, or null. */
    String putAlertManagerDefinition(String url, String tenant, String definition) {
        return put(url, tenant, "/api/v1/alerts", definition);
    }

    /** Deletes the tenant's alert manager definition. */
    void deleteAlertManagerDefinition(String url, String tenant) {
        send(url, tenant, "DELETE", "/api/v1/alerts", null, true);
    }

    /**
     * Deletes everything Cortex holds for the tenant: its rule groups, its alert manager definition and state, and its
     * blocks. Best effort: AMP deletes a workspace's data in the background, so a part Cortex fails is logged, and
     * whether every part was deleted is returned.
     */
    boolean deleteTenant(String url, String tenant) {
        boolean deleted = true;
        for (String path : List.of("/ruler/delete_tenant_config", "/multitenant_alertmanager/delete_tenant_config",
                "/purger/delete_tenant")) {
            try {
                send(url, tenant, "POST", path, null, false);
            } catch (AwsException e) {
                LOG.warnv("Cortex did not delete tenant {0} at {1}: {2}", tenant, path, e.getMessage());
                deleted = false;
            }
        }
        return deleted;
    }

    /**
     * Deletes the tenant's samples, its blocks, and nothing else of it: the data a workspace whose key AMP lost the use
     * of loses for good. A refusal is logged.
     */
    void deleteSamples(String url, String tenant) {
        try {
            send(url, tenant, "POST", "/purger/delete_tenant", null, false);
        } catch (AwsException e) {
            LOG.warnv("Cortex did not delete tenant {0}''s samples: {1}", tenant, e.getMessage());
        }
    }

    /** What Cortex answered: its status and its body. */
    private record Answer(int status, String body) {
    }

    private String put(String url, String tenant, String path, String yaml) {
        Answer answer = send(url, tenant, "POST", path, yaml, false);
        if (answer.status() / 100 == 2) {
            return null;
        }
        // Cortex refuses a rule group or an Alertmanager configuration it finds invalid with 400 and its reason. Any
        // other answer, such as an external Cortex's 401 or 403, is Cortex failing, not the request.
        if (answer.status() == 400) {
            return answer.body().strip();
        }
        throw failed(path, answer);
    }

    /**
     * Sends a request as the tenant, or as none when {@code tenant} is null. A server error is thrown, as is any client
     * error but a 404 when {@code notFoundIsAnswer}, Cortex's answer for something already gone.
     */
    private Answer send(String url, String tenant, String method, String path, String yaml, boolean notFoundIsAnswer) {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(url + path))
                .timeout(CortexSidecarManager.HTTP_READ_TIMEOUT.plus(CortexSidecarManager.HTTP_WRITE_TIMEOUT));
        if (tenant != null) {
            request.header(CortexSidecarClient.TENANT_HEADER, tenant);
        }
        if (yaml != null) {
            request.header("Content-Type", YAML).method(method, BodyPublishers.ofString(yaml, StandardCharsets.UTF_8));
        } else {
            request.method(method, BodyPublishers.noBody());
        }
        Answer answer;
        try {
            HttpResponse<String> response = httpClient.send(request.build(), BodyHandlers.ofString(StandardCharsets.UTF_8));
            answer = new Answer(response.statusCode(), response.body());
        } catch (IOException e) {
            throw new AwsException("InternalServerException", "Cortex did not answer: " + e.getMessage(), 500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalServerException", "Interrupted while waiting for Cortex", 500);
        }
        if (yaml != null || answer.status() / 100 == 2 || notFoundIsAnswer && answer.status() == 404) {
            return answer;
        }
        throw failed(path, answer);
    }

    private static AwsException failed(String path, Answer answer) {
        LOG.warnv("Cortex answered {0} with {1}: {2}", path, answer.status(), answer.body().strip());
        return new AwsException("InternalServerException", "Cortex answered " + answer.status() + ": "
                + answer.body().strip(), 500);
    }

    /** A path segment: Cortex decodes each segment of the ruler API's path, so any name round-trips. */
    static String segment(String name) {
        return URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
    }
}

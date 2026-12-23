package io.floci.aws.services.ecs.container;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StripedLocks;
import io.floci.aws.core.common.docker.ContainerExec;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.SocatTcpRelay;
import io.floci.aws.services.cloudmap.CloudMapService;
import io.floci.aws.services.cloudmap.model.Instance;
import io.floci.aws.services.ec2.SecurityGroupFirewallManager;
import io.floci.aws.services.ecs.model.ServiceConnectAlias;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * The Service Connect proxy of an ECS task, as ECS runs one in every task of a service with Service Connect: in the
 * task's one network namespace, it answers each client alias's loopback address and port, and hands each connection
 * to an instance of the alias's endpoint, picked at random.
 *
 * <p>It runs in the helper that holds the namespace, which already carries {@code socat}: one listener per alias,
 * each connection running {@link #CONNECT_SCRIPT} on the alias's target file, a line {@code <address> <port>} per
 * instance. A listener takes a port of its own from {@link #FIRST_LISTENER_PORT}, above Linux's ephemeral port
 * range, where neither the kernel nor applications usually bind, and neither a port the task maps nor an alias
 * port, on the alias's address, and a {@code nat} rule in the namespace sends the alias port there: bound on the alias port itself, it would keep an
 * application of the task from listening on that port on every address, as one serving its own alias does. Floci
 * rewrites a target file whenever the instances of its endpoint's Cloud Map service change, so a connection always
 * goes to one registered at that moment; an endpoint with none closes the connection.
 */
@ApplicationScoped
public class EcsServiceConnectProxy {

    private static final Logger LOG = Logger.getLogger(EcsServiceConnectProxy.class);

    /** Where the proxy keeps its target files, in the helper. */
    static final String DIRECTORY = "/run/floci-service-connect";
    /** Run for each accepted connection with the alias's target file: connects to one of its targets at random. */
    static final String CONNECT_SCRIPT = DIRECTORY + "/connect";
    /** The first port a listener takes on its alias's address. */
    static final int FIRST_LISTENER_PORT = 61000;
    /** The lowest port a listener takes when those from {@link #FIRST_LISTENER_PORT} up are all taken. */
    static final int LOWEST_LISTENER_PORT = 15000;
    /** The nftables table holding the rules that send the alias ports to their listeners. */
    static final String NAT_TABLE = "floci_service_connect";
    /** The exit status of an {@code nft -f} that refused its rules, applying none of them. */
    private static final int NFT_REFUSED = 1;
    /** Run in the task's namespace: deletes the nat rules, if any. */
    static final String DELETE_NAT_SCRIPT = "nft delete table ip " + NAT_TABLE + " 2>/dev/null; true";
    /** The process ids of the running listeners, one per line, so a later start can stop them first. */
    static final String LISTENERS_FILE = DIRECTORY + "/listeners";
    /**
     * A bridge task's containers' addresses, one per line: the only peers its proxy, reachable on the task's Docker
     * network, serves, as an awsvpc task's listeners on loopback serve only the task itself.
     */
    static final String PEERS_FILE = DIRECTORY + "/peers";
    /** How long the listeners get to answer before the task's start fails, in tenths of a second. */
    private static final int LISTEN_TRIES = 50;
    /** Where a bridge task's alias addresses are: 240.255.0.0/16, as its loopback ones are in 127.255.0.0/16. */
    static final String BRIDGE_ALIAS_PREFIX = "240.255.";
    private static final int EXEC_TIMEOUT_SECONDS = 30;
    private static final Pattern IPV4 = Pattern.compile(
            "(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)(\\.(25[0-5]|2[0-4]\\d|1\\d\\d|[1-9]?\\d)){3}");

    private final ContainerLifecycleManager lifecycleManager;
    private final CloudMapService cloudMapService;
    private final SecurityGroupFirewallManager firewallManager;
    // task ARN → held while its proxy's target files are read from Cloud Map and written, so the later write is newer
    private final StripedLocks taskLocks = new StripedLocks(256);
    // the tasks whose listeners started and whose helper still stands: the only ones a refresh writes to
    private final Set<String> started = ConcurrentHashMap.newKeySet();
    // numbers each write of target files, so one that timed out and still runs can't replace a later one's
    private final AtomicLong writes = new AtomicLong();

    @Inject
    public EcsServiceConnectProxy(ContainerLifecycleManager lifecycleManager, CloudMapService cloudMapService,
                                  SecurityGroupFirewallManager firewallManager) {
        this.lifecycleManager = lifecycleManager;
        this.cloudMapService = cloudMapService;
        this.firewallManager = firewallManager;
    }

    /**
     * The loopback address of the {@code index}th alias a task resolves, in 127.255.0.0/16 as ECS's: 127.255.0.1
     * first. Linux answers on every address of 127.0.0.0/8 without one being added.
     */
    public static String aliasAddress(int index) {
        return "127.255." + (index / 254) + "." + (index % 254 + 1);
    }

    /**
     * {@code aliases} as a {@code bridge} task resolves them: each at the same place in 240.255.0.0/16 as its loopback
     * address in 127.255.0.0/16. A container of a bridge task has a namespace of its own, which can't send loopback
     * traffic to the task's proxy in another namespace; an address of the reserved 240.0.0.0/4 leaves the container
     * by its default route, to which its {@code nat} rule ({@link #bridgeNatScript}) sends it to the proxy before it
     * goes anywhere.
     */
    public static List<ServiceConnectAlias> bridgeAliases(List<ServiceConnectAlias> aliases) {
        return aliases.stream().map(alias -> new ServiceConnectAlias(alias.dnsName(), alias.port(),
                alias.address().replaceFirst("^127\\.255\\.", BRIDGE_ALIAS_PREFIX), alias.cloudMapServiceId()))
                .toList();
    }

    /** The hosts file entries, {@code name:address}, that resolve a task's aliases to its proxy. */
    public static List<String> hostEntries(List<ServiceConnectAlias> aliases) {
        return aliases.stream().map(alias -> alias.dnsName() + ":" + alias.address()).distinct().toList();
    }

    /**
     * Starts the listeners of {@code aliases} in the helper {@code helperId} of the task {@code taskArn}, with the
     * instances each endpoint has now. Called before any container of the task starts, so the task's first connection
     * already finds them; throws when a listener doesn't answer, or the alias ports can't be sent to them.
     */
    public void start(String taskArn, String helperId, List<ServiceConnectAlias> aliases,
                      Collection<Integer> taskPorts) {
        synchronized (taskLocks.lockFor(taskArn)) {
            // The listeners answer before the rules exist, so their readiness check reaches them and not a rule.
            List<Integer> listenerPorts = listenerPorts(aliases, taskPorts);
            exec(helperId, new String[]{"sh", "-c", startScript(aliases, listenerPorts)}, List.of());
            Redirect redirect = redirect(taskArn, helperId, aliases, listenerPorts);
            if (redirect != Redirect.IN_PLACE) {
                // The first listeners stop only once no rule can send an alias port to them any more.
                List<Integer> aliasPorts = aliases.stream().map(ServiceConnectAlias::port).toList();
                exec(helperId, new String[]{"sh", "-c",
                        startScript(aliases, aliasPorts, redirect == Redirect.ABSENT)}, List.of());
            }
            writeTargets(taskArn, helperId, aliases);
            started.add(taskArn);
        }
    }

    /**
     * Starts the listeners of a {@code bridge} task's {@code aliases} ({@link #bridgeAliases}) in its proxy's helper
     * {@code helperId}, on {@code listenAddress}, the helper's address on the task's Docker network, where each of the
     * task's containers reaches them by the {@code nat} rule {@link #redirectBridge} gives it. Called before any
     * container of the task starts; throws when a listener doesn't answer.
     *
     * @return the port each alias's listener took, in the order of {@code aliases}
     */
    public List<Integer> startBridge(String taskArn, String helperId, String listenAddress,
                                     List<ServiceConnectAlias> aliases) {
        synchronized (taskLocks.lockFor(taskArn)) {
            List<Integer> listenerPorts = listenerPorts(aliases, List.of());
            List<String> listenAddresses = aliases.stream().map(alias -> listenAddress).toList();
            exec(helperId, new String[]{"sh", "-c",
                    startScript(aliases, listenAddresses, listenerPorts, false, true)}, List.of());
            writeTargets(taskArn, helperId, aliases);
            started.add(taskArn);
            return listenerPorts;
        }
    }

    /**
     * Sends a {@code bridge} task's alias addresses and ports, in the namespace of its container {@code containerId},
     * to the listeners {@link #startBridge} started on {@code proxyAddress} in {@code helperId}, by a {@code nat} rule,
     * once the proxy serves the container's address on the task's network, {@code containerAddress}. Run once the
     * container started, as its namespace exists only then: a connection it makes before the rule is in place goes
     * nowhere. Without the rule, as on a rootless engine or a kernel without {@code nft_chain_nat}, the container's
     * aliases resolve to addresses nothing answers; that is logged, and the task runs on.
     *
     * @return whether the rule is in place
     */
    public boolean redirectBridge(String taskArn, String helperId, String containerId, String containerAddress,
                                  List<ServiceConnectAlias> aliases, String proxyAddress,
                                  List<Integer> listenerPorts) {
        String failure;
        RuntimeException cause = null;
        // Loopback is the container lookup's fallback when it found no address: never the container's own.
        if (containerAddress == null || !IPV4.matcher(containerAddress).matches()
                || containerAddress.startsWith("127.")) {
            LOG.warnv("Could not send the Service Connect aliases of {0} to its proxy from container {1}, which has "
                    + "no IPv4 address on the task's network; that container's aliases go nowhere", taskArn,
                    containerId);
            return false;
        }
        try {
            // Before the rule, so the container's first connection through it is served.
            exec(helperId, new String[]{"sh", "-c", "echo \"$PEER\" >> " + PEERS_FILE},
                    List.of("PEER=" + containerAddress));
            ContainerExec.Result nat = firewallManager.runInNamespace(containerId,
                    bridgeNatScript(aliases, proxyAddress, listenerPorts), EXEC_TIMEOUT_SECONDS);
            if (!nat.timedOut() && nat.exitCode() == 0) {
                return true;
            }
            failure = nat.timedOut() ? "timed out" : nat.summary();
        } catch (RuntimeException e) {
            // As for an awsvpc task's rules, the task runs on without them: its other containers' aliases may work.
            cause = e;
            failure = e.getMessage();
        }
        LOG.warnv(cause, "Could not send the Service Connect aliases of {0} to its proxy from container {1} ({2}); "
                + "that container's aliases go nowhere", taskArn, containerId, failure);
        return false;
    }

    /** Called before the helper of the task {@code taskArn} goes: a later refresh leaves the task alone. */
    public void forget(String taskArn) {
        synchronized (taskLocks.lockFor(taskArn)) {
            started.remove(taskArn);
        }
    }

    /**
     * Sends each alias's port to its listener's, by {@code nat} rules in the task's namespace. Without them, as on a
     * rootless engine or a kernel without {@code nft_chain_nat}, the listeners take the alias ports themselves, and an
     * application of the task can then listen on its alias's port on its own address only. Rules whose outcome is
     * unknown, as when {@code nft} timed out, are deleted first, so none sends an alias port elsewhere.
     *
     * @return whether the rules are in place, known to be absent, or possibly left behind
     */
    private Redirect redirect(String taskArn, String helperId, List<ServiceConnectAlias> aliases,
                             List<Integer> listenerPorts) {
        String failure;
        // nft -f applies its rules atomically: when it refused them (its exit status 1), none exist. One that timed
        // out, was killed or whose outcome is otherwise unknown may have committed them, or may still, so the first
        // listeners stay for whatever rule it left.
        Redirect outcome = Redirect.UNKNOWN;
        try {
            ContainerExec.Result nat = firewallManager.runInNamespace(helperId, natScript(aliases, listenerPorts),
                    EXEC_TIMEOUT_SECONDS);
            if (!nat.timedOut() && nat.exitCode() == 0) {
                return Redirect.IN_PLACE;
            }
            if (!nat.timedOut() && nat.exitCode() == NFT_REFUSED) {
                outcome = Redirect.ABSENT;
            }
            failure = nat.timedOut() ? "timed out" : nat.summary();
        } catch (RuntimeException e) {
            failure = e.getMessage();
        }
        if (outcome == Redirect.UNKNOWN) {
            try {
                firewallManager.runInNamespace(helperId, DELETE_NAT_SCRIPT, EXEC_TIMEOUT_SECONDS);
            } catch (RuntimeException e) {
                LOG.debugv("Could not delete the Service Connect nat rules of {0}: {1}", taskArn, e.getMessage());
            }
        }
        LOG.warnv("Could not send the Service Connect alias ports of {0} to its proxy ({1}); its proxy listens on "
                + "the alias ports themselves, so an application of the task listening on every address on one of "
                + "them can't start", taskArn, failure);
        return outcome;
    }

    /** What became of the rules that send the alias ports to the listeners. */
    private enum Redirect { IN_PLACE, ABSENT, UNKNOWN }

    /**
     * A listener port for each of {@code aliases}, from {@link #FIRST_LISTENER_PORT} up, each a different one. None is
     * one of {@code taskPorts}, the ports the task's containers map, where an application listening on every address
     * would clash with a listener, nor an alias port, which a rule sends elsewhere.
     */
    static List<Integer> listenerPorts(List<ServiceConnectAlias> aliases, Collection<Integer> taskPorts) {
        Set<Integer> taken = new HashSet<>(taskPorts);
        aliases.forEach(alias -> taken.add(alias.port()));
        List<Integer> ports = new ArrayList<>(aliases.size());
        // From FIRST_LISTENER_PORT up, then below it when a task maps most of the ports above.
        for (int i = 0; ports.size() < aliases.size() && i <= 65535 - LOWEST_LISTENER_PORT; i++) {
            int port = LOWEST_LISTENER_PORT + (i + FIRST_LISTENER_PORT - LOWEST_LISTENER_PORT)
                    % (65536 - LOWEST_LISTENER_PORT);
            if (!taken.contains(port)) {
                ports.add(port);
            }
        }
        if (ports.size() < aliases.size()) {
            throw new IllegalStateException("No free port for " + aliases.size() + " Service Connect listeners");
        }
        return ports;
    }

    /**
     * Rewrites the target files of {@code aliases}, every one of them, from the instances their endpoints have now,
     * in {@code helper}, the task {@code taskArn}'s: each write is whole, so a later one replaces an earlier one that
     * timed out. A task whose listeners haven't started, or whose helper is going, has none to rewrite: its start
     * reads the instances itself.
     */
    public void refresh(String taskArn, String helper, List<ServiceConnectAlias> aliases) {
        synchronized (taskLocks.lockFor(taskArn)) {
            if (!started.contains(taskArn)) {
                return;
            }
            writeTargets(taskArn, helper, aliases);
        }
    }

    /**
     * The shell that starts the listeners: it writes {@link #CONNECT_SCRIPT}, creates an empty target file per alias, and starts one detached {@code socat}
     * per alias, so the exec returns while they keep running, once each of them answers. It fails when one doesn't
     * within five seconds, as when its port is taken.
     */
    static String startScript(List<ServiceConnectAlias> aliases, List<Integer> listenerPorts) {
        return startScript(aliases, listenerPorts, false);
    }

    /** As above; with {@code stopEarlier}, it first stops the listeners an earlier start left, which these replace. */
    static String startScript(List<ServiceConnectAlias> aliases, List<Integer> listenerPorts, boolean stopEarlier) {
        return startScript(aliases, aliases.stream().map(ServiceConnectAlias::address).toList(), listenerPorts,
                stopEarlier, false);
    }

    /**
     * As above; each alias's listener on its address in {@code listenAddresses}, not on the alias's own, and with
     * {@code checkPeers}, each connection served only from an address in {@link #PEERS_FILE} (socat's
     * {@code SOCAT_PEERADDR}), which starts empty.
     */
    static String startScript(List<ServiceConnectAlias> aliases, List<String> listenAddresses,
                              List<Integer> listenerPorts, boolean stopEarlier, boolean checkPeers) {
        StringBuilder script = new StringBuilder()
                .append("set -e; mkdir -p ").append(DIRECTORY).append("; ");
        if (stopEarlier) {
            script.append("if [ -f ").append(LISTENERS_FILE).append(" ]; then kill $(cat ").append(LISTENERS_FILE)
                    .append(") 2>/dev/null || true; rm -f ").append(LISTENERS_FILE).append("; fi; ");
        }
        if (checkPeers) {
            script.append(": > ").append(PEERS_FILE).append("; ");
        }
        script.append("printf '%s\\n' '#!/bin/sh' ")
                .append(checkPeers ? "'grep -qxF \"$SOCAT_PEERADDR\" " + PEERS_FILE + " || exit 0' " : "")
                .append("'set -- $(shuf -n 1 \"$1\")' '[ -n \"$2\" ] || exit 0' ")
                .append("'exec socat - \"TCP:$1:$2,nodelay\"' > ").append(CONNECT_SCRIPT).append("; ")
                .append("chmod 755 ").append(CONNECT_SCRIPT).append("; ");
        for (int i = 0; i < aliases.size(); i++) {
            ServiceConnectAlias alias = aliases.get(i);
            String targets = targetFile(i);
            script.append(": > ").append(targets).append("; ")
                    .append("setsid socat '").append(SocatTcpRelay.listen(listenerPorts.get(i), listenAddresses.get(i)))
                    .append("' 'EXEC:").append(CONNECT_SCRIPT).append(' ').append(targets).append("'")
                    .append(" </dev/null >/dev/null 2>&1 & echo $! >> ").append(LISTENERS_FILE).append("; ");
        }
        script.append("for try in $(seq ").append(LISTEN_TRIES).append("); do up=1; ");
        for (int i = 0; i < aliases.size(); i++) {
            script.append("socat -u /dev/null '")
                    .append(SocatTcpRelay.connect(listenAddresses.get(i), listenerPorts.get(i)))
                    .append("' 2>/dev/null || up=0; ");
        }
        return script.append("[ $up = 1 ] && exit 0; sleep 0.1; done; ")
                .append("echo 'a Service Connect listener did not start' >&2; exit 1").toString();
    }

    /** The {@code nft} rules, run in the task's namespace, that send each alias's port to its listener. */
    static String natScript(List<ServiceConnectAlias> aliases, List<Integer> listenerPorts) {
        return natScript(aliases, aliases.stream().map(ServiceConnectAlias::address).toList(), listenerPorts);
    }

    /**
     * The {@code nft} rules, run in the namespace of a {@code bridge} task's container, that send each alias's address
     * and port to its listener at {@code proxyAddress}.
     */
    static String bridgeNatScript(List<ServiceConnectAlias> aliases, String proxyAddress,
                                  List<Integer> listenerPorts) {
        return natScript(aliases, aliases.stream().map(alias -> proxyAddress).toList(), listenerPorts);
    }

    /** The rules sending each alias's address and port to its listener's port on its address in {@code targets}. */
    private static String natScript(List<ServiceConnectAlias> aliases, List<String> targets,
                                    List<Integer> listenerPorts) {
        StringBuilder rules = new StringBuilder()
                .append("add table ip ").append(NAT_TABLE).append("\\n")
                .append("add chain ip ").append(NAT_TABLE)
                .append(" output { type nat hook output priority -100; }\\n");
        for (int i = 0; i < aliases.size(); i++) {
            ServiceConnectAlias alias = aliases.get(i);
            rules.append("add rule ip ").append(NAT_TABLE).append(" output ip daddr ").append(alias.address())
                    .append(" tcp dport ").append(alias.port()).append(" dnat to ").append(targets.get(i))
                    .append(':').append(listenerPorts.get(i)).append("\\n");
        }
        return "printf '" + rules + "' | nft -f -";
    }

    private static String targetFile(int index) {
        return DIRECTORY + "/" + index;
    }

    /** Writes the target files of {@code aliases}. */
    private void writeTargets(String taskArn, String helper, List<ServiceConnectAlias> aliases) {
        String region = AwsArnUtils.regionIfArn(taskArn).orElseThrow();
        StringBuilder indices = new StringBuilder();
        StringBuilder lines = new StringBuilder();
        for (int i = 0; i < aliases.size(); i++) {
            indices.append(i).append(' ');
            for (String target : targets(aliases.get(i).cloudMapServiceId(), region)) {
                lines.append(i).append(' ').append(target).append('\n');
            }
        }
        if (indices.isEmpty()) {
            return;
        }
        exec(helper, new String[]{"sh", "-c", targetsScript(DIRECTORY)},
                List.of("GENERATION=" + writes.incrementAndGet(), "INDICES=" + indices.toString().trim(),
                        "TARGETS=" + lines));
    }

    /**
     * The shell that writes the target files in {@code directory}: line {@code <index> <address> <port>} of {@code
     * $TARGETS} goes to file {@code <index>}, each of {@code $INDICES} rewritten. Each file is written beside its old
     * one and renamed over it, so a connection never reads half of it. A write that timed out may still run: one
     * numbered {@code $GENERATION} below the last write's changes nothing, and each write first stops the one before
     * it, if it still runs.
     */
    static String targetsScript(String directory) {
        return "set -e; cd " + directory + "; "
                + "if [ -f generation ] && [ \"$(cat generation)\" -ge \"$GENERATION\" ]; then exit 0; fi; "
                + "if [ -f writer ]; then kill \"$(cat writer)\" 2>/dev/null || true; fi; "
                + "echo \"$GENERATION\" > generation; echo $$ > writer; "
                // A write that fails takes its process id back, so no later one kills a process given the same id.
                + "trap '[ \"$(cat writer 2>/dev/null)\" != \"$$\" ] || rm -f writer' EXIT; rm -f ./*.next.*; "
                + "for i in $INDICES; do : > \"$i.next.$$\"; done; "
                + "printf '%s' \"$TARGETS\" | awk -v next_file=\".next.$$\" "
                + "'NF == 3 { print $2 \" \" $3 > ($1 next_file) }'; "
                + "for i in $INDICES; do mv \"$i.next.$$\" \"$i\"; done";
    }

    /**
     * The targets of the Cloud Map service {@code cloudMapServiceId}: {@code <address> <port>} for each instance with
     * an IPv4 address and a port. An instance on the Docker host's loopback, as a bridge-mode task is registered when
     * Floci runs on the host, is left out: a task reaches no port published on the host's loopback. A service that
     * is gone has none.
     */
    List<String> targets(String cloudMapServiceId, String region) {
        List<Instance> instances;
        try {
            instances = cloudMapService.listInstances(cloudMapServiceId, region);
        } catch (AwsException e) {
            if ("ServiceNotFound".equals(e.getErrorCode())) {
                // Its endpoint was deleted, as DeleteService does: nothing to route to, as expected.
                LOG.debugv("Cloud Map service {0} of a Service Connect alias is gone: {1}", cloudMapServiceId,
                        e.getMessage());
            } else {
                LOG.warnv(e, "Could not read the instances of Cloud Map service {0} for a Service Connect alias",
                        cloudMapServiceId);
            }
            return List.of();
        }
        List<String> targets = new ArrayList<>();
        for (Instance instance : instances) {
            String address = instance.getAttributes() == null ? null : instance.getAttributes().get("AWS_INSTANCE_IPV4");
            Integer port = instance.getAttributes() == null ? null : port(instance.getAttributes().get("AWS_INSTANCE_PORT"));
            if (address == null || port == null || !IPV4.matcher(address).matches() || address.startsWith("127.")) {
                continue;
            }
            targets.add(address + " " + port);
        }
        return targets;
    }

    private static Integer port(String value) {
        try {
            int port = Integer.parseInt(value);
            return port > 0 && port <= 65535 ? port : null;
        } catch (NumberFormatException | NullPointerException e) {
            return null;
        }
    }

    /** Runs {@code cmd} in {@code container}; throws when it fails. Package-private for tests. */
    void exec(String container, String[] cmd, List<String> env) {
        ContainerExec.Result result = ContainerExec.run(lifecycleManager.getDockerClient(), container, cmd, env,
                EXEC_TIMEOUT_SECONDS).throwIfTimedOut(container);
        if (result.exitCode() != 0) {
            throw new IllegalStateException("The Service Connect proxy in " + container + " failed: "
                    + result.summary());
        }
        LOG.debugv("Service Connect proxy in {0} updated", container);
    }
}

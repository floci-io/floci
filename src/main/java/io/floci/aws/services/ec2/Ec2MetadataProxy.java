package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.ContainerNetwork;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Shared commands and network resolution helpers for link-local metadata proxies.
 */
public final class Ec2MetadataProxy {

    private static final int EC2_IMDS_RELAY_PORT = 42169;
    private static final String EC2_IMDS_ADDRESS = "169.254.169.254";

    /**
     * {@link #metadataAddressScript}'s exit status when the address is on {@code lo} but neither {@code nft} nor
     * {@code iptables} could redirect TCP/80 to the relay port: the relay then listens on port 80 itself.
     */
    static final int ADDRESS_WITHOUT_REDIRECT = 3;

    /** A shell function: whether process {@code $1} is a socat whose arguments hold {@code $2}. */
    private static final List<String> IS_SOCAT_LISTENER = List.of(
            "is_socat_listener() {",
            "  [ \"$(cat \"/proc/$1/comm\" 2>/dev/null)\" = socat ]"
                    + " && tr '\\0' ' ' 2>/dev/null <\"/proc/$1/cmdline\" | grep -Fq \"$2\"",
            "}");

    /**
     * Run first in the shells that install and start these proxies and in the sshd install probe.
     * {@code docker exec} hands the shell the image's environment, so an application's library
     * search path or Python installation would otherwise be what the package manager, {@code socat}
     * and {@code curl} load. Only the helper shell changes; the container's configured environment
     * and its processes keep these variables.
     */
    static final String CLEAR_APPLICATION_PATHS = "unset LD_LIBRARY_PATH PYTHONPATH PYTHONHOME";

    private Ec2MetadataProxy() {}

    /**
     * Moves the exec'd shell, and everything it starts, out of the container's root cgroup into the
     * leaf {@code /sys/fs/cgroup/floci}. A {@code docker exec} lands in the root of the container's
     * cgroup namespace, and a systemd guest runs with a private one. cgroup v2 will not enable
     * controllers in a cgroup's {@code subtree_control} while that cgroup holds processes, so a
     * long-lived socat left in the root kept it empty, and kubelet with the cgroupfs driver then
     * failed to create {@code kubepods.slice} ("pids.max: no such file or directory").
     *
     * <p>Acts only when this shell sits at the root of a cgroup v2 namespace ({@code 0::/}) whose
     * cgroupfs is writable. A host-namespace container reports its full path, cgroup v1 reports one
     * line per hierarchy, and a read-only mount fails {@code -w} (access(2) reports EROFS, even for
     * root); all three run as before. Any {@code mkdir} or write that still fails is swallowed.
     * A plain directory rather than {@code systemd-run}, because the proxy starts while the guest's
     * systemd may still be booting, and systemd neither reaps nor moves a cgroup it did not create.
     */
    static final String LEAVE_ROOT_CGROUP =
            "if [ \"$(cat /proc/self/cgroup 2>/dev/null)\" = 0::/ ] && [ -w /sys/fs/cgroup/cgroup.procs ]; then"
                    + " { mkdir -p /sys/fs/cgroup/floci && echo $$ >/sys/fs/cgroup/floci/cgroup.procs; } 2>/dev/null || true;"
                    + " fi";

    /**
     * Installs what {@link #startEc2Command} runs: the address and NAT tools as well as the relay, for a container
     * that holds {@code CAP_NET_ADMIN} in the namespace, such as a security-group firewall helper.
     */
    static String[] installEc2Command() {
        return installCommand(true);
    }

    /**
     * Installs what {@link #startRelayCommand} runs in an instance's own container: the relay and the probe's
     * {@code curl}, no network tools, since {@link #metadataAddressScript} sets the address and the redirect up.
     */
    static String[] installRelayCommand() {
        return installCommand(false);
    }

    private static String[] installCommand(boolean networkTools) {
        String apt = (networkTools ? "iproute2 " : "") + "socat curl ca-certificates";
        String rpm = (networkTools ? "iproute " : "") + "socat curl ca-certificates";
        List<String> lines = new ArrayList<>(List.of(
                "set -eu",
                LEAVE_ROOT_CGROUP,
                CLEAR_APPLICATION_PATHS,
                "if " + (networkTools ? "command -v ip >/dev/null 2>&1 && " : "")
                        + "command -v socat >/dev/null 2>&1 && command -v curl >/dev/null 2>&1; then exit 0; fi",
                "if command -v apt-get >/dev/null 2>&1; then",
                "  apt-get update -qq >/dev/null",
                "  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends " + apt + " >/dev/null",
                "elif command -v dnf >/dev/null 2>&1; then",
                // --allowerasing lets dnf swap the curl-minimal that
                // public.ecr.aws/amazonlinux/amazonlinux:2023 ships by default for the full
                // curl package this proxy needs. Without it, dnf aborts the whole transaction
                // on a curl/curl-minimal conflict and iproute+socat never install either, even
                // though neither of them conflicts with anything.
                "  dnf install -y --allowerasing " + rpm + " >/dev/null",
                // Same gap as the sshd probe: Amazon Linux 2 has only yum, so on an instance
                // launched from ami-amazonlinux2 this chain reached its else branch and exited 1
                // with "No supported package manager found for IMDS proxy dependencies",
                // leaving the instance without a link-local IMDS endpoint.
                "elif command -v yum >/dev/null 2>&1; then",
                "  yum install -y " + rpm + " >/dev/null",
                "elif command -v apk >/dev/null 2>&1; then",
                "  apk add --no-cache " + apt + " >/dev/null",
                "else",
                "  echo 'No supported package manager found for IMDS proxy dependencies' >&2",
                "  exit 1",
                "fi"));
        if (!networkTools) {
            return new String[]{"sh", "-c", String.join("\n", lines)};
        }
        // A guest without a NAT tool can still use the pre-upgrade TCP/80 relay.
        lines.add("if ! command -v iptables >/dev/null 2>&1 && ! command -v nft >/dev/null 2>&1; then");
        lines.add("  if command -v apt-get >/dev/null 2>&1; then");
        lines.add("    { apt-get update -qq >/dev/null"
                + " && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends"
                + " iptables >/dev/null; } || true");
        lines.add("  elif command -v dnf >/dev/null 2>&1; then");
        lines.add("    dnf install -y --allowerasing iptables-nft >/dev/null || true");
        lines.add("  elif command -v yum >/dev/null 2>&1; then");
        lines.add("    yum install -y iptables >/dev/null || true");
        lines.add("  elif command -v apk >/dev/null 2>&1; then");
        lines.add("    apk add --no-cache iptables >/dev/null || true");
        lines.add("  fi");
        lines.add("fi");
        return new String[]{"sh", "-c", String.join("\n", lines)};
    }

    static String[] startEc2Command(String flociHost, int imdsPort) {
        return startCommand("imds", EC2_IMDS_ADDRESS, EC2_IMDS_RELAY_PORT, flociHost, imdsPort,
                imdsProbeCommand("http://" + EC2_IMDS_ADDRESS));
    }

    /**
     * The part of the link-local endpoint that needs {@code CAP_NET_ADMIN}, for a network helper that joins an
     * instance's namespace ({@link SecurityGroupFirewallManager#runInNamespace}): {@value #EC2_IMDS_ADDRESS} on
     * {@code lo}, and TCP/80 to it redirected to the relay port {@link #startRelayCommand} listens on, with
     * {@code nft}, or {@code iptables} where that fails. The instance's own container then needs no capability beyond
     * Docker's defaults, and cannot take either back out. Both steps leave what is already there, the redirect an
     * earlier Floci added in the guest included. Exits {@value #ADDRESS_WITHOUT_REDIRECT} when only the address could
     * be set up.
     */
    static String metadataAddressScript() {
        String redirect = "ip daddr " + EC2_IMDS_ADDRESS + " tcp dport 80 dnat to " + EC2_IMDS_ADDRESS + ":"
                + EC2_IMDS_RELAY_PORT;
        String marker = "floci-imds-relay-" + EC2_IMDS_RELAY_PORT;
        String ruleMatch = iptablesRedirect(EC2_IMDS_ADDRESS, EC2_IMDS_RELAY_PORT);
        return String.join("\n",
                "set -eu",
                // A failure here must not read as the no-redirect status below.
                "ip addr show dev lo | grep -q '" + EC2_IMDS_ADDRESS + "/32' || ip addr add " + EC2_IMDS_ADDRESS
                        + "/32 dev lo || exit 1",
                "if nft list chain ip floci_imds output 2>/dev/null | grep -F 'comment \"" + marker + "'"
                        + " | grep -Fq '" + redirect + "'; then",
                "  exit 0",
                "fi",
                "if iptables -t nat -C OUTPUT " + ruleMatch + " 2>/dev/null; then",
                "  exit 0",
                "fi",
                "if { nft list table ip floci_imds >/dev/null 2>&1 || nft add table ip floci_imds; }"
                        + " && { nft list chain ip floci_imds output >/dev/null 2>&1"
                        + " || printf '%s\\n' 'add chain ip floci_imds output"
                        + " { type nat hook output priority -100; policy accept; }' | nft -f -; }"
                        + " && printf '%s\\n' 'insert rule ip floci_imds output " + redirect + " comment \"" + marker
                        + "\"' | nft -f -; then",
                "  exit 0",
                "fi",
                "if iptables -t nat -I OUTPUT 1 " + ruleMatch + "; then",
                "  exit 0",
                "fi",
                "exit " + ADDRESS_WITHOUT_REDIRECT);
    }

    /**
     * The relay run in the instance's own container once {@link #metadataAddressScript} has set the address up:
     * socat on {@value #EC2_IMDS_ADDRESS}, on the relay port its redirect reaches, or on port 80 itself when
     * {@code redirected} is false, as the pre-redirect relay did. It binds there because the address is already on
     * {@code lo}, so it needs no capability beyond Docker's defaults, {@code NET_BIND_SERVICE} included. A relay
     * that is still running is kept, and the endpoint is ready once the IMDSv2 probe answers.
     */
    static String[] startRelayCommand(String flociHost, int imdsPort, boolean redirected) {
        int port = redirected ? EC2_IMDS_RELAY_PORT : 80;
        String pidFile = redirected ? "/tmp/floci-imds-proxy-" + EC2_IMDS_RELAY_PORT + ".pid" : relayPidFile("imds");
        String logFile = "/tmp/floci-imds-proxy.log";
        String listener = "TCP-LISTEN:" + port + ",bind=" + EC2_IMDS_ADDRESS + ",";
        List<String> lines = new ArrayList<>(List.of(
                "set -eu",
                LEAVE_ROOT_CGROUP,
                CLEAR_APPLICATION_PATHS));
        lines.addAll(IS_SOCAT_LISTENER);
        lines.add("proxy_running=0");
        lines.add("new_pid=");
        lines.addAll(startSocatUnlessRunning(pidFile, listener, flociHost + ":" + imdsPort, logFile));
        lines.addAll(probeUntilReady(imdsProbeCommand("http://" + EC2_IMDS_ADDRESS), List.of()));
        lines.addAll(stopStartedSocat("", "new_pid", pidFile, listener));
        lines.add("cat " + logFile + " >&2 || true");
        lines.add("exit 1");
        return new String[]{"sh", "-c", String.join("\n", lines)};
    }

    /**
     * Ready once an IMDSv2 token reads the instance ID, which also holds on an instance whose
     * HttpTokens is required. A refused or empty token ends the attempt rather than falling back to
     * a tokenless read, which an empty token header would otherwise become. Both requests bypass
     * any HTTP proxy the image configures: the check is of the link-local path itself.
     */
    static String imdsProbeCommand(String endpoint) {
        return "token=$(curl -fsS --noproxy '*' --max-time 1 -X PUT "
                + "-H 'X-aws-ec2-metadata-token-ttl-seconds: 60' " + endpoint + "/latest/api/token)"
                + " && [ -n \"$token\" ]"
                + " && curl -fsS --noproxy '*' --max-time 1 -H \"X-aws-ec2-metadata-token: $token\" "
                + endpoint + "/latest/meta-data/instance-id >/dev/null && exit 0";
    }

    private static String[] startCommand(String name, String bindIp, int bindPort,
                                         String targetHost, int targetPort, String probeCommand) {
        String legacyPidFile = relayPidFile(name);
        String pidFile = "/tmp/floci-" + name + "-proxy-" + bindPort + ".pid";
        String logFile = "/tmp/floci-" + name + "-proxy.log";
        String listener = "TCP-LISTEN:" + bindPort + ",bind=" + bindIp + ",";
        String ruleMatch = iptablesRedirect(bindIp, bindPort);
        String nftRuleMarker = "floci-imds-relay-" + bindPort;
        List<String> lines = new ArrayList<>(List.of(
                "set -eu",
                LEAVE_ROOT_CGROUP,
                CLEAR_APPLICATION_PATHS,
                "ip addr show dev lo | grep -q '" + bindIp + "/32' || ip addr add " + bindIp + "/32 dev lo"));
        lines.addAll(IS_SOCAT_LISTENER);

        // The writable-layer PID file survives a container restart, so verify the process name and
        // listener arguments before reusing it or retiring a pre-upgrade TCP/80 listener.
        lines.add("legacy_pid=");
        lines.add(socatPidCheck(legacyPidFile, "TCP-LISTEN:80,bind=" + bindIp + ","));
        lines.add("  legacy_pid=$pid");
        lines.add("fi");
        lines.add("proxy_running=0");
        lines.add("new_pid=");
        lines.add("rule_added=0");
        lines.add("rule_backend=");
        lines.add("nft_chain_created=0");
        lines.add("nft_rule_marker=" + nftRuleMarker + "-$$");
        lines.add("legacy_new_pid=");
        lines.add("fallback_legacy=0");
        lines.add("remove_nft_rule() {");
        lines.add("  nft -a list chain ip floci_imds output 2>/dev/null"
                + " | grep -F \"comment \\\"$1\\\"\" | while IFS= read -r rule; do");
        lines.add("    case \"$rule\" in");
        lines.add("      *'# handle '*) nft delete rule ip floci_imds output"
                + " handle \"${rule##*# handle }\" 2>/dev/null || true ;;");
        lines.add("    esac");
        lines.add("  done");
        lines.add("}");
        lines.add("cleanup_new_proxy() {");
        lines.addAll(stopStartedSocat("  ", "new_pid", pidFile, listener));
        lines.add("  if [ \"$rule_added\" -eq 1 ]; then");
        lines.add("    if [ \"$rule_backend\" = nft ]; then");
        lines.add("      remove_nft_rule \"$nft_rule_marker\" || true");
        lines.add("    else");
        lines.add("      iptables -t nat -D OUTPUT " + ruleMatch + " 2>/dev/null || true");
        lines.add("    fi");
        lines.add("  fi");
        lines.add("  if [ \"$nft_chain_created\" -eq 1 ]; then");
        lines.add("    nft delete chain ip floci_imds output 2>/dev/null || true");
        lines.add("  fi");
        lines.addAll(stopStartedSocat("  ", "legacy_new_pid", legacyPidFile, "TCP-LISTEN:80,bind=" + bindIp + ","));
        lines.add("}");
        lines.addAll(startSocatUnlessRunning(pidFile, listener, targetHost + ":" + targetPort, logFile));
        lines.add("if command -v nft >/dev/null 2>&1"
                + " && nft list chain ip floci_imds output 2>/dev/null"
                + " | grep -F 'comment \"" + nftRuleMarker + "'"
                + " | grep -Fq 'ip daddr " + bindIp + " tcp dport 80 dnat to "
                + bindIp + ":" + bindPort + "'; then");
        lines.add("  rule_backend=nft");
        lines.add("fi");
        lines.add("if [ -z \"$rule_backend\" ] && command -v iptables >/dev/null 2>&1; then");
        lines.add("  if iptables -t nat -C OUTPUT " + ruleMatch + " 2>/dev/null; then");
        lines.add("    rule_backend=iptables");
        lines.add("  elif ! { command -v nft >/dev/null 2>&1"
                + " && nft list table ip floci_imds >/dev/null 2>&1; }"
                + " && iptables -t nat -I OUTPUT 1 " + ruleMatch + "; then");
        lines.add("    rule_backend=iptables");
        lines.add("    rule_added=1");
        lines.add("  fi");
        lines.add("fi");
        lines.add("if [ -z \"$rule_backend\" ] && command -v nft >/dev/null 2>&1; then");
        lines.add("  nft_ready=1");
        lines.add("  if ! nft list table ip floci_imds >/dev/null 2>&1; then");
        lines.add("    nft add table ip floci_imds || nft_ready=0");
        lines.add("  fi");
        lines.add("  if [ \"$nft_ready\" -eq 1 ]"
                + " && ! nft list chain ip floci_imds output >/dev/null 2>&1; then");
        lines.add("    if printf '%s\\n'"
                + " 'add chain ip floci_imds output { type nat hook output priority -100; policy accept; }'"
                + " | nft -f -; then");
        lines.add("      nft_chain_created=1");
        lines.add("    else");
        lines.add("      nft_ready=0");
        lines.add("    fi");
        lines.add("  fi");
        lines.add("  if [ \"$nft_ready\" -eq 1 ]; then");
        lines.add("    if printf '%s\\n' \"insert rule ip floci_imds output ip daddr " + bindIp
                + " tcp dport 80 dnat to " + bindIp + ":" + bindPort
                + " comment \\\"$nft_rule_marker\\\"\" | nft -f -; then");
        lines.add("      rule_backend=nft");
        lines.add("      rule_added=1");
        lines.add("    fi");
        lines.add("  fi");
        lines.add("fi");
        lines.add("if [ -z \"$rule_backend\" ] && command -v iptables >/dev/null 2>&1"
                + " && iptables -t nat -I OUTPUT 1 " + ruleMatch + "; then");
        lines.add("  rule_backend=iptables");
        lines.add("  rule_added=1");
        lines.add("fi");
        lines.add("if [ -z \"$rule_backend\" ]; then");
        lines.add("  cleanup_new_proxy");
        lines.add("  fallback_legacy=1");
        lines.add("  if [ -z \"$legacy_pid\" ]; then");
        lines.add("    nohup socat TCP-LISTEN:80,bind=" + bindIp + ",fork,reuseaddr TCP:"
                + targetHost + ":" + targetPort + " >" + logFile + " 2>&1 &");
        lines.add("    legacy_new_pid=$!");
        lines.add("    echo \"$legacy_new_pid\" > " + legacyPidFile);
        lines.add("  fi");
        lines.add("fi");
        lines.addAll(probeUntilReady(probeCommand, List.of(
                "if [ \"$fallback_legacy\" -eq 0 ] && [ -n \"$legacy_pid\" ]"
                        + " && is_socat_listener \"$legacy_pid\" 'TCP-LISTEN:80,bind=" + bindIp + ",'; then",
                "  kill \"$legacy_pid\" 2>/dev/null || true",
                "  if [ \"$(cat " + legacyPidFile + " 2>/dev/null)\" = \"$legacy_pid\" ]; then",
                "    rm -f " + legacyPidFile,
                "  fi",
                "fi")));
        lines.add("cleanup_new_proxy");
        lines.add("cat " + logFile + " >&2 || true");
        lines.add("exit 1");
        return new String[]{"sh", "-c", String.join("\n", lines)};
    }

    /**
     * Shell lines that retire the relay an older Floci ran as {@code name} on {@code bindIp}, port 80, on an EKS
     * node: the socat its PID file names, while that is still the relay, then the
     * PID file and the loopback address the relay was given. A node without the relay, or without {@code ip}, is
     * left as it is.
     */
    public static List<String> stopRelayLines(String name, String bindIp) {
        String pidFile = relayPidFile(name);
        List<String> lines = new ArrayList<>(IS_SOCAT_LISTENER);
        lines.add(socatPidCheck(pidFile, "TCP-LISTEN:80,bind=" + bindIp + ","));
        lines.add("  kill \"$pid\" 2>/dev/null || true");
        lines.add("fi");
        lines.add("rm -f " + pidFile);
        lines.add("if command -v ip >/dev/null 2>&1 && ip addr show dev lo | grep -q '" + bindIp + "/32'; then");
        lines.add("  ip addr del " + bindIp + "/32 dev lo");
        lines.add("fi");
        return lines;
    }

    /** The {@code iptables} match that sends TCP/80 for {@code bindIp} to its relay port. */
    private static String iptablesRedirect(String bindIp, int bindPort) {
        return "-d " + bindIp + "/32 -p tcp --dport 80 -j DNAT --to-destination " + bindIp + ":" + bindPort;
    }

    /**
     * Starts the relay socat, unless the one {@code pidFile} names is still it; sets {@code proxy_running} or
     * {@code new_pid}. The writable-layer PID file survives a container restart, hence the check of the process.
     */
    private static List<String> startSocatUnlessRunning(String pidFile, String listener, String target,
                                                        String logFile) {
        return List.of(
                socatPidCheck(pidFile, listener),
                "  proxy_running=1",
                "fi",
                "if [ \"$proxy_running\" -eq 0 ]; then",
                "  nohup socat " + listener + "fork,reuseaddr TCP:" + target + " >" + logFile + " 2>&1 &",
                "  new_pid=$!",
                "  echo \"$new_pid\" > " + pidFile,
                "fi");
    }

    /** Stops the socat this script started as {@code pidVar}, while it still is one, and drops its PID file. */
    private static List<String> stopStartedSocat(String indent, String pidVar, String pidFile, String listener) {
        return List.of(
                "if [ -n \"$" + pidVar + "\" ]; then",
                "  if is_socat_listener \"$" + pidVar + "\" '" + listener + "'; then",
                "    kill \"$" + pidVar + "\" 2>/dev/null || true",
                "  fi",
                "  if [ \"$(cat " + pidFile + " 2>/dev/null)\" = \"$" + pidVar + "\" ]; then",
                "    rm -f " + pidFile,
                "  fi",
                "fi").stream().map(line -> indent + line).toList();
    }

    /** Twelve one-second attempts at {@code probeCommand}; the first that answers runs {@code onReady}, then exits 0. */
    private static List<String> probeUntilReady(String probeCommand, List<String> onReady) {
        List<String> lines = new ArrayList<>();
        lines.add("for i in 1 2 3 4 5 6 7 8 9 10 11 12; do");
        lines.add("  if (" + probeCommand + "); then");
        onReady.forEach(line -> lines.add("    " + line));
        lines.add("    exit 0");
        lines.add("  fi");
        lines.add("  sleep 1");
        lines.add("done");
        return lines;
    }

    private static String relayPidFile(String name) {
        return "/tmp/floci-" + name + "-proxy.pid";
    }

    private static String socatPidCheck(String pidFile, String listener) {
        return "if [ -f " + pidFile + " ] && pid=\"$(cat " + pidFile + ")\""
                + " && is_socat_listener \"$pid\" '" + listener + "'; then";
    }

    public static Optional<String> preferredMetadataSourceIp(Map<String, ContainerNetwork> networks) {
        if (networks == null || networks.isEmpty()) {
            return Optional.empty();
        }
        Optional<String> configuredNetworkIp = networks.entrySet().stream()
                .filter(entry -> !"bridge".equals(entry.getKey()))
                .map(Map.Entry::getValue)
                .map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank())
                .findFirst();
        if (configuredNetworkIp.isPresent()) {
            return configuredNetworkIp;
        }
        ContainerNetwork bridge = networks.get("bridge");
        if (bridge != null && bridge.getIpAddress() != null && !bridge.getIpAddress().isBlank()) {
            return Optional.of(bridge.getIpAddress());
        }
        return networks.values().stream()
                .map(ContainerNetwork::getIpAddress)
                .filter(ip -> ip != null && !ip.isBlank())
                .findFirst();
    }
}

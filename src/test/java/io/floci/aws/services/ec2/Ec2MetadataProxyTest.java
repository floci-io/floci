package io.floci.aws.services.ec2;

import com.github.dockerjava.api.model.ContainerNetwork;
import com.sun.net.httpserver.HttpServer;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.testing.HelperShellFixture;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.InetSocketAddress;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@ResourceLock(ParallelLocks.PORTS)
class Ec2MetadataProxyTest {

    /** Where the relay {@link Ec2MetadataProxy#startEc2Command} starts keeps its PID. */
    private static final String EC2_RELAY_PID_FILE = "/tmp/floci-imds-proxy-42169.pid";

    @Test
    void everyProxyCommandLeavesTheRootCgroupBeforeItStartsAnything() {
        // A process left in the root of a systemd guest's private cgroup namespace keeps cgroup v2
        // from enabling controllers there, and kubelet (cgroupfs driver) cannot create kubepods.
        String prelude = Ec2MetadataProxy.LEAVE_ROOT_CGROUP;
        assertTrue(prelude.startsWith("if [ \"$(cat /proc/self/cgroup 2>/dev/null)\" = 0::/ ]"
                + " && [ -w /sys/fs/cgroup/cgroup.procs ]; then"));
        assertTrue(prelude.contains("mkdir -p /sys/fs/cgroup/floci && echo $$ >/sys/fs/cgroup/floci/cgroup.procs;"));
        // Best effort: a read-only cgroupfs must not abort a script running under set -e.
        assertTrue(prelude.contains("2>/dev/null || true;"));
        for (String[] command : new String[][]{
                Ec2MetadataProxy.installEc2Command(),
                Ec2MetadataProxy.startEc2Command("10.0.0.1", 9169)}) {
            assertTrue(command[2].startsWith("set -eu\n" + prelude + "\n"), command[2]);
        }
    }

    @ParameterizedTest(name = "{0}")
    @CsvSource(delimiter = '|', value = {
            "private v2 namespace root     | 0::/                            | procs | true",
            "host namespace (full path)    | 0::/system.slice/docker-1.scope | procs | false",
            "cgroup v1 hierarchy line      | 4:pids:/                        | procs | false",
            "cgroupfs not writable         | 0::/                            | none  | false",
            "mkdir fails under set -e      | 0::/                            | block | false"})
    void leaveRootCgroupMovesTheShellOnlyFromAWritableV2NamespaceRoot(String scenario, String selfCgroup,
            String layout, boolean moved, @TempDir Path directory) throws Exception {
        // Runs the real prelude with /proc/self/cgroup and /sys/fs/cgroup pointed at fakes.
        Path proc = directory.resolve("self-cgroup");
        Path root = Files.createDirectories(directory.resolve("cgroup"));
        Files.writeString(proc, selfCgroup + "\n");
        if (!layout.equals("none")) {
            Files.writeString(root.resolve("cgroup.procs"), "");
        }
        if (layout.equals("block")) {
            Files.writeString(root.resolve("floci"), "");  // a file, so mkdir -p fails even as root
        }
        String prelude = Ec2MetadataProxy.LEAVE_ROOT_CGROUP;
        String faked = prelude.replace("/proc/self/cgroup", proc.toString())
                .replace("/sys/fs/cgroup", root.toString());
        assertTrue(prelude.contains("/proc/self/cgroup") && !faked.contains("/sys/fs/cgroup"), faked);

        int exit = HelperShellFixture.run(new String[]{"sh", "-c", "set -eu\n" + faked + "\necho $$"},
                directory, Map.of());

        String output = HelperShellFixture.output(directory);
        assertEquals(0, exit, scenario + ": " + output);
        Path procs = root.resolve("floci/cgroup.procs");
        if (moved) {
            assertEquals(output, Files.readString(procs), "shell pid not written to the leaf cgroup");
        } else {
            assertTrue(Files.notExists(procs), scenario + ": shell moved out of " + selfCgroup);
        }
    }

    @Test
    void installCommandContainsSupportedPackageManagers() {
        String[] command = Ec2MetadataProxy.installEc2Command();
        assertEquals(3, command.length);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);

        String script = command[2];
        assertTrue(script.contains("command -v curl >/dev/null 2>&1; then exit 0; fi"));
        assertTrue(script.contains("apt-get install -y --no-install-recommends iproute2 socat curl ca-certificates"));
        assertTrue(script.contains("dnf install -y --allowerasing iproute socat curl ca-certificates"));
        assertTrue(script.contains("yum install -y iproute socat curl ca-certificates"));
        assertTrue(script.contains("apk add --no-cache iproute2 socat curl ca-certificates"));
        // A NAT tool for the routed relay, only where the guest has neither.
        assertTrue(script.contains(
                "if ! command -v iptables >/dev/null 2>&1 && ! command -v nft >/dev/null 2>&1; then"));
        assertTrue(script.contains("apk add --no-cache iptables >/dev/null || true"));
    }

    @Test
    void startCommandAttachesAddressIdempotentlyAndTargetsHostAndPort() {
        String[] command = Ec2MetadataProxy.startEc2Command("10.0.0.1", 9169);
        assertEquals(3, command.length);
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);

        String script = command[2];
        // Attaches address if missing
        assertTrue(script.contains("ip addr show dev lo | grep -q '169.254.169.254/32' || ip addr add 169.254.169.254/32 dev lo"));
        // Idempotent when pid file exists and process is alive
        assertTrue(script.contains("is_socat_listener() {"), script);
        assertTrue(script.contains("is_socat_listener \"$pid\" 'TCP-LISTEN:42169,bind=169.254.169.254,'; then"
                + "\n  proxy_running=1\nfi"), script);
        // Targets configured Floci host and IMDS port
        assertTrue(script.contains("nohup socat TCP-LISTEN:42169,bind=169.254.169.254,fork,reuseaddr TCP:10.0.0.1:9169 >/tmp/floci-imds-proxy.log 2>&1 &"));
        // Verifies through an IMDSv2 token even when tokenless access is refused.
        assertTrue(script.contains("-X PUT -H 'X-aws-ec2-metadata-token-ttl-seconds: 60'"));
        assertTrue(script.contains("http://169.254.169.254/latest/api/token"));
        assertTrue(script.contains("-H \"X-aws-ec2-metadata-token: $token\" http://169.254.169.254/latest/meta-data/instance-id"));
    }

    @Test
    void imdsStartPrefersRoutedRelay() {
        String script = Ec2ContainerManager.metadataProxyStartCommand("10.0.0.1", 9169)[2];

        assertTrue(script.contains("if [ -z \"$rule_backend\" ]; then"), script);
        assertTrue(script.contains("nohup socat TCP-LISTEN:42169,bind=169.254.169.254,fork,reuseaddr"
                + " TCP:10.0.0.1:9169"), script);
        assertTrue(script.contains("iptables -t nat -C OUTPUT -d 169.254.169.254/32 -p tcp --dport 80"
                + " -j DNAT --to-destination 169.254.169.254:42169"), script);
        assertTrue(script.contains("iptables -t nat -I OUTPUT 1 -d 169.254.169.254/32 -p tcp --dport 80"
                + " -j DNAT --to-destination 169.254.169.254:42169"), script);
        assertTrue(script.contains("/tmp/floci-imds-proxy-42169.pid"), script);
        assertTrue(script.contains("cleanup_new_proxy"), script);
    }

    @Test
    void imdsStartUsesOneSocatListenerCheckAndNoObsoleteRuleCleanup() {
        String script = Ec2ContainerManager.metadataProxyStartCommand("10.0.0.1", 9169)[2];

        assertTrue(script.contains("is_socat_listener() {"), script);
        assertEquals(1L, script.lines().filter(line -> line.contains("/comm")).count(), script);
        assertEquals(1L, script.lines().filter(line -> line.contains("/cmdline")).count(), script);
        assertEquals(5L, script.lines().filter(line -> line.contains("is_socat_listener ")).count(), script);
        assertTrue(script.contains("remove_nft_rule \"$nft_rule_marker\" || true"), script);
        assertFalse(script.contains("remove_nft_rule floci-imds-relay-42169"), script);
    }

    @Test
    void preferredMetadataSourceIpPrefersConfiguredNetworkOverBridge() {
        ContainerNetwork bridge = new ContainerNetwork();
        bridge.withIpv4Address("172.17.0.2");
        ContainerNetwork vpc = new ContainerNetwork();
        vpc.withIpv4Address("10.0.0.2");

        Optional<String> ip = Ec2MetadataProxy.preferredMetadataSourceIp(Map.of("bridge", bridge, "custom-net", vpc));
        assertTrue(ip.isPresent());
        assertEquals("10.0.0.2", ip.get());
    }

    @Test
    void preferredMetadataSourceIpFallsBackToBridge() {
        ContainerNetwork bridge = new ContainerNetwork();
        bridge.withIpv4Address("172.17.0.2");

        Optional<String> ip = Ec2MetadataProxy.preferredMetadataSourceIp(Map.of("bridge", bridge));
        assertTrue(ip.isPresent());
        assertEquals("172.17.0.2", ip.get());
    }

    @Test
    void preferredMetadataSourceIpReturnsEmptyWhenNoNetworks() {
        assertTrue(Ec2MetadataProxy.preferredMetadataSourceIp(null).isEmpty());
        assertTrue(Ec2MetadataProxy.preferredMetadataSourceIp(Map.of()).isEmpty());
    }

    @Test
    void installCommandClearsApplicationPathsBeforeThePackageManagerRuns(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        Path arguments = directory.resolve("arguments");
        HelperShellFixture.writeTool(bin, "dnf", HelperShellFixture.checkedToolEnvironment()
                + "printf '%s\\n' \"$*\" >> \"$TEST_ARGUMENTS\"\n");

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.installEc2Command(), directory,
                HelperShellFixture.applicationEnvironment(Map.of("PATH", bin.toString(),
                        "TEST_RECORD", record.toString(), "TEST_ARGUMENTS", arguments.toString()))),
                HelperShellFixture.output(directory));

        assertEquals("dnf\ndnf\n", Files.readString(record));
        assertEquals("install -y --allowerasing iproute socat curl ca-certificates\n"
                + "install -y --allowerasing iptables-nft\n", Files.readString(arguments));
    }

    @Test
    void ec2InstallUsesExistingNftWithoutNetworkOrPackageManager(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        for (String tool : List.of("ip", "socat", "curl", "nft")) {
            HelperShellFixture.writeTool(bin, tool, "exit 0\n");
        }

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.installEc2Command(), directory,
                Map.of("PATH", bin.toString())), HelperShellFixture.output(directory));
    }

    @Test
    void ec2InstallKeepsExistingImdsToolsWhenOfflineAndNoNatBackend(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path packageCalls = directory.resolve("package-calls");
        for (String tool : List.of("ip", "socat", "curl")) {
            HelperShellFixture.writeTool(bin, tool, "exit 0\n");
        }
        HelperShellFixture.writeTool(bin, "apk", "printf '%s\\n' apk >> \"$TEST_RECORD\"\nexit 1\n");

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.installEc2Command(), directory,
                Map.of("PATH", bin.toString(), "TEST_RECORD", packageCalls.toString())),
                HelperShellFixture.output(directory));
        assertFalse(Files.exists(packageCalls), "a guest with core IMDS tools must not wait on a package repository");
    }

    @Test
    void ec2StartTriesNftWhenIptablesCannotInsertNatRule(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("nft-commands");
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "iptables", "exit 1\n");
        HelperShellFixture.writeTool(bin, "nft", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  '-f -') cat >> \"$TEST_RECORD\" ;;\n"
                + "  'list table ip floci_imds') exit 1 ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            assertTrue(Files.readString(record).contains("insert rule ip floci_imds output"));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    @Test
    void ec2StartReusesIptablesRuleDespiteEmptyNftTable(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("iptables-commands");
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "iptables", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  *' -C OUTPUT '*) exit 0 ;;\n"
                + "  *) exit 1 ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "nft", "case \"$*\" in\n"
                + "  'list table ip floci_imds') exit 0 ;;\n"
                + "  *) exit 1 ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            String commands = Files.readString(record);
            assertTrue(commands.contains("-C OUTPUT"), commands);
            assertFalse(commands.contains("-I OUTPUT"), commands);
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    @Test
    void ec2StartTriesIptablesWhenNftCannotCreateChain(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("iptables-commands");
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "iptables", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  *' -C OUTPUT '*) exit 1 ;;\n"
                + "  *' -I OUTPUT '*) exit 0 ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "nft", "case \"$*\" in\n"
                + "  'list table ip floci_imds') exit 0 ;;\n"
                + "  *) exit 1 ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            assertTrue(Files.readString(record).contains("-I OUTPUT"));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    @Test
    void ec2StartPreservesOtherRulesInExistingNftTable(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("nft-commands");
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "nft", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  'list chain ip floci_imds output') printf '%s\\n'"
                + " 'ip daddr 192.0.2.1 accept comment \"guest-rule\" # handle 7' ;;\n"
                + "  '-f -') cat >> \"$TEST_RECORD\" ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            String commands = Files.readString(record);
            assertFalse(commands.contains("delete table ip floci_imds"), commands);
            assertTrue(commands.contains("insert rule ip floci_imds output"), commands);
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    @Test
    void ec2StartFallsBackToLegacyListenerWhenNoNatBackendExists(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("listeners");
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "socat", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n");
        HelperShellFixture.writeTool(bin, "curl", "grep -q 'TCP-LISTEN:80' \"$TEST_RECORD\" || exit 1\n"
                + "case \"$*\" in\n"
                + "  *'/latest/api/token') printf '%s' fixture-token ;;\n"
                + "  *'/latest/meta-data/instance-id') printf '%s' i-fixture ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            assertTrue(Files.readString(record).contains("TCP-LISTEN:80,bind=169.254.169.254"));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    // Catches: a guest asked to install the address and NAT tools it has no capability to use.
    @Test
    void theRelayInstallAsksForTheRelayAndTheProbeOnly(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        Path arguments = directory.resolve("arguments");
        HelperShellFixture.writeTool(bin, "dnf", HelperShellFixture.checkedToolEnvironment()
                + "printf '%s\\n' \"$*\" >> \"$TEST_ARGUMENTS\"\n");

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.installRelayCommand(), directory,
                HelperShellFixture.applicationEnvironment(Map.of("PATH", bin.toString(),
                        "TEST_RECORD", record.toString(), "TEST_ARGUMENTS", arguments.toString()))),
                HelperShellFixture.output(directory));

        assertEquals("install -y --allowerasing socat curl ca-certificates\n", Files.readString(arguments));
    }

    @Test
    void theRelayInstallLeavesAGuestThatHasSocatAndCurlAlone(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path packageCalls = directory.resolve("package-calls");
        for (String tool : List.of("socat", "curl")) {
            HelperShellFixture.writeTool(bin, tool, "exit 0\n");
        }
        HelperShellFixture.writeTool(bin, "apk", "printf '%s\\n' apk >> \"$TEST_RECORD\"\nexit 1\n");

        assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.installRelayCommand(), directory,
                Map.of("PATH", bin.toString(), "TEST_RECORD", packageCalls.toString())),
                HelperShellFixture.output(directory));
        assertFalse(Files.exists(packageCalls), "a guest with socat and curl must not wait on a package repository");
    }

    // Catches: a guest relay that still runs ip, nft or iptables, which fail without CAP_NET_ADMIN.
    @Test
    void theGuestRelayRunsNoNetworkAdministrationTool(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        for (String tool : List.of("ip", "nft", "iptables")) {
            HelperShellFixture.writeTool(bin, tool, "printf '%s\\n' " + tool + " >> \"$TEST_RECORD\"\nexit 1\n");
        }
        HelperShellFixture.writeTool(bin, "socat", "printf 'socat %s\\n' \"$*\" >> \"$TEST_RECORD\"\n");
        HelperShellFixture.writeTool(bin, "curl", "[ -s \"$TEST_RECORD\" ] || exit 1\n"
                + "case \"$*\" in\n"
                + "  *'/latest/api/token') printf '%s' fixture-token ;;\n"
                + "  *'/latest/meta-data/instance-id') printf '%s' i-fixture ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startRelayCommand("127.0.0.1", 9169, true),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            assertEquals(List.of("socat TCP-LISTEN:42169,bind=169.254.169.254,fork,reuseaddr TCP:127.0.0.1:9169"),
                    Files.readAllLines(record));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    // Catches: a relay left running, and its PID file kept, after the endpoint never answered.
    @Test
    void theGuestRelayStopsTheSocatItStartedWhenTheEndpointNeverAnswers(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        // A socat that stays up as "socat" until it is killed, a probe that never answers, and a sleep that
        // returns at once so the twelve attempts take no time.
        HelperShellFixture.writeTool(bin, "socat", "while :; do /bin/sleep 1; done\n");
        HelperShellFixture.writeTool(bin, "curl", "exit 7\n");
        HelperShellFixture.writeTool(bin, "sleep", "exit 0\n");

        try {
            assertEquals(1, HelperShellFixture.run(Ec2MetadataProxy.startRelayCommand("127.0.0.1", 9169, true),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin")), HelperShellFixture.output(directory));
            assertFalse(Files.exists(Path.of(EC2_RELAY_PID_FILE)), "the failed relay's PID file was kept");
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    // Catches: an address or redirect added again on every setup, or a redirect missing where the guest relay
    // listens.
    @Test
    void theNamespaceScriptAddsTheAddressAndTheRedirectOnlyWhenMissing(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("commands");
        Path state = Files.createDirectory(directory.resolve("state"));
        HelperShellFixture.writeTool(bin, "ip", "printf 'ip %s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  'addr show dev lo') [ -f \"$TEST_STATE/address\" ] && printf '%s\\n'"
                + " '    inet 169.254.169.254/32 scope global lo' ;;\n"
                + "  'addr add 169.254.169.254/32 dev lo') : > \"$TEST_STATE/address\" ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "nft", "printf 'nft %s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  'list chain ip floci_imds output') [ -f \"$TEST_STATE/rule\" ] || exit 1\n"
                + "    cat \"$TEST_STATE/rule\" ;;\n"
                + "  'list table ip floci_imds') [ -f \"$TEST_STATE/table\" ] || exit 1 ;;\n"
                + "  'add table ip floci_imds') : > \"$TEST_STATE/table\" ;;\n"
                + "  '-f -') line=$(cat); printf '%s\\n' \"$line\" >> \"$TEST_RECORD\"\n"
                + "    case \"$line\" in\n"
                + "      'insert rule '*) printf '%s # handle 3\\n' \"${line#insert rule ip floci_imds output }\""
                + " > \"$TEST_STATE/rule\" ;;\n"
                + "    esac ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "iptables", "printf 'iptables %s\\n' \"$*\" >> \"$TEST_RECORD\"\nexit 1\n");
        Map<String, String> environment = Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString(),
                "TEST_STATE", state.toString());
        String[] script = {"sh", "-c", Ec2MetadataProxy.metadataAddressScript()};

        assertEquals(0, HelperShellFixture.run(script, directory, environment), HelperShellFixture.output(directory));
        String first = Files.readString(record);
        assertTrue(first.contains("ip addr add 169.254.169.254/32 dev lo"), first);
        assertTrue(first.contains("add chain ip floci_imds output { type nat hook output priority -100;"), first);
        assertTrue(first.contains("insert rule ip floci_imds output ip daddr 169.254.169.254 tcp dport 80"
                + " dnat to 169.254.169.254:42169 comment \"floci-imds-relay-42169\""), first);

        Files.delete(record);
        assertEquals(0, HelperShellFixture.run(script, directory, environment), HelperShellFixture.output(directory));
        String again = Files.readString(record);
        assertFalse(again.contains("addr add"), again);
        assertFalse(again.contains("insert rule") || again.contains("add table") || again.contains("add chain"),
                again);
        assertFalse(again.contains("iptables"), again);
    }

    // Catches: a namespace left without the redirect where nft cannot add it but iptables can.
    @Test
    void theNamespaceScriptRedirectsWithIptablesWhenNftCannot(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("commands");
        HelperShellFixture.writeTool(bin, "ip", "case \"$*\" in\n"
                + "  'addr show dev lo') printf '%s\\n' '    inet 169.254.169.254/32 scope global lo' ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "nft", "case \"$*\" in '-f -') cat >/dev/null ;; esac\nexit 1\n");
        HelperShellFixture.writeTool(bin, "iptables", "printf '%s\\n' \"$*\" >> \"$TEST_RECORD\"\n"
                + "case \"$*\" in\n"
                + "  *' -C OUTPUT '*) exit 1 ;;\n"
                + "esac\n");

        assertEquals(0, HelperShellFixture.run(new String[]{"sh", "-c", Ec2MetadataProxy.metadataAddressScript()},
                directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                HelperShellFixture.output(directory));
        assertTrue(Files.readString(record).contains("-t nat -I OUTPUT 1 -d 169.254.169.254/32 -p tcp --dport 80"
                + " -j DNAT --to-destination 169.254.169.254:42169"), Files.readString(record));
    }

    // Catches: a namespace that got the address but no redirect reported as a failure, which leaves the instance
    // without IMDS where a relay on port 80 would serve it.
    @Test
    void theNamespaceScriptReportsTheAddressWithoutARedirect(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("commands");
        HelperShellFixture.writeTool(bin, "ip", "printf 'ip %s\\n' \"$*\" >> \"$TEST_RECORD\"\n");
        HelperShellFixture.writeTool(bin, "nft", "case \"$*\" in '-f -') cat >/dev/null ;; esac\nexit 1\n");
        HelperShellFixture.writeTool(bin, "iptables", "exit 1\n");

        assertEquals(Ec2MetadataProxy.ADDRESS_WITHOUT_REDIRECT, HelperShellFixture.run(
                new String[]{"sh", "-c", Ec2MetadataProxy.metadataAddressScript()}, directory,
                Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                HelperShellFixture.output(directory));
        assertTrue(Files.readString(record).contains("ip addr add 169.254.169.254/32 dev lo"));
    }

    // Catches: an address that could not be added read as "address only", so a relay starts that cannot bind.
    @Test
    void aMissingAddressIsNotReportedAsAMissingRedirect(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        // Exits with the no-redirect status itself, so only the script's own handling keeps the two apart.
        HelperShellFixture.writeTool(bin, "ip", "exit " + Ec2MetadataProxy.ADDRESS_WITHOUT_REDIRECT + "\n");
        HelperShellFixture.writeTool(bin, "nft", "exit 0\n");
        HelperShellFixture.writeTool(bin, "iptables", "exit 0\n");

        int exit = HelperShellFixture.run(new String[]{"sh", "-c", Ec2MetadataProxy.metadataAddressScript()},
                directory, Map.of("PATH", bin + ":/usr/bin:/bin"));

        assertNotEquals(0, exit, HelperShellFixture.output(directory));
        assertNotEquals(Ec2MetadataProxy.ADDRESS_WITHOUT_REDIRECT, exit, HelperShellFixture.output(directory));
    }

    // Catches: a relay without a redirect left on the relay port, which nothing sends port 80 to.
    @Test
    void withoutARedirectTheGuestRelayListensOnPort80Itself(@TempDir Path directory) throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        HelperShellFixture.writeTool(bin, "socat", "printf 'socat %s\\n' \"$*\" >> \"$TEST_RECORD\"\n");
        HelperShellFixture.writeTool(bin, "curl", "[ -s \"$TEST_RECORD\" ] || exit 1\n"
                + "case \"$*\" in\n"
                + "  *'/latest/api/token') printf '%s' fixture-token ;;\n"
                + "  *'/latest/meta-data/instance-id') printf '%s' i-fixture ;;\n"
                + "esac\n");

        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startRelayCommand("127.0.0.1", 9169, false),
                    directory, Map.of("PATH", bin + ":/usr/bin:/bin", "TEST_RECORD", record.toString())),
                    HelperShellFixture.output(directory));
            assertEquals(List.of("socat TCP-LISTEN:80,bind=169.254.169.254,fork,reuseaddr TCP:127.0.0.1:9169"),
                    Files.readAllLines(record));
            assertTrue(Files.exists(Path.of("/tmp/floci-imds-proxy.pid")), "the port 80 relay keeps no PID file");
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    private static void writeEc2StartTools(Path bin) throws Exception {
        HelperShellFixture.writeTool(bin, "ip", "printf '%s\\n' 'inet 169.254.169.254/32'\n");
        HelperShellFixture.writeTool(bin, "socat", "exit 0\n");
        HelperShellFixture.writeTool(bin, "curl", "case \"$*\" in\n"
                + "  *'/latest/api/token') printf '%s' fixture-token ;;\n"
                + "  *'/latest/meta-data/instance-id') printf '%s' i-fixture ;;\n"
                + "esac\n");
    }

    /** {@link #writeEc2StartTools}, with a socat that leaves {@code proxyStarted} and IMDS answering only after it. */
    private static void writeEc2StartToolsReadyOnceSocatRuns(Path bin, Path proxyStarted) throws Exception {
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "socat", ": > '" + proxyStarted + "'\n");
        HelperShellFixture.writeTool(bin, "curl", "[ -f '" + proxyStarted + "' ] || exit 1\n"
                + "case \"$*\" in\n"
                + "  *'/latest/api/token') printf '%s' fixture-token ;;\n"
                + "  *'/latest/meta-data/instance-id') printf '%s' i-fixture ;;\n"
                + "esac\n");
        HelperShellFixture.writeTool(bin, "iptables", "exit 0\n");
    }

    private static void deleteEc2ProxyFiles() throws Exception {
        Files.deleteIfExists(Path.of("/tmp/floci-imds-proxy.pid"));
        Files.deleteIfExists(Path.of(EC2_RELAY_PID_FILE));
        Files.deleteIfExists(Path.of("/tmp/floci-imds-proxy.log"));
    }

    @Test
    void startCommandClearsApplicationPathsBeforeAddressProxyAndProbeTools(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path record = directory.resolve("tools");
        Path proxyReady = directory.resolve("proxy-ready");
        HelperShellFixture.writeTool(bin, "ip", HelperShellFixture.checkedToolEnvironment()
                + "printf '%s\\n' 'inet 169.254.169.254/32'\n");
        HelperShellFixture.writeTool(bin, "socat", HelperShellFixture.checkedToolEnvironment()
                + ": > \"$TEST_PROXY_READY\"\n");
        HelperShellFixture.writeTool(bin, "iptables", HelperShellFixture.checkedToolEnvironment());
        HelperShellFixture.writeTool(bin, "curl", HelperShellFixture.checkedToolEnvironment()
                + "for attempt in 1 2 3 4 5 6 7 8 9 10; do\n"
                + "  [ -f \"$TEST_PROXY_READY\" ] && printf '%s' fixture-token && exit 0\n"
                + "  /bin/sleep 0.1\n"
                + "done\nexit 1\n");
        try {
            assertEquals(0, HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169), directory,
                    HelperShellFixture.applicationEnvironment(Map.of("PATH", bin + ":/usr/bin:/bin",
                            "TEST_RECORD", record.toString(), "TEST_PROXY_READY", proxyReady.toString()))),
                    HelperShellFixture.output(directory));
            assertEquals(Set.of("ip", "socat", "iptables", "curl"), Set.copyOf(Files.readAllLines(record)));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    @Test
    void readinessProbeReadsTheInstanceIdWithATokenWhenTheInstanceRequiresOne(@TempDir Path directory)
            throws Exception {
        try (Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture()) {
            startMetadataProbeFixture(fixture);

            assertEquals(0, HelperShellFixture.run(probe(fixture.endpoint()), directory, Map.of()),
                    HelperShellFixture.output(directory));
        }
    }

    /** An image's proxy settings are for its application; the probe checks the link-local path itself. */
    @Test
    void readinessProbeIgnoresTheImagesHttpProxy(@TempDir Path directory) throws Exception {
        List<String> proxied = new CopyOnWriteArrayList<>();
        HttpServer proxy = HelperShellFixture.failingProxy(proxied);
        try (Ec2MetadataTestFixture fixture = new Ec2MetadataTestFixture()) {
            startMetadataProbeFixture(fixture);

            int result = HelperShellFixture.run(probe(fixture.endpoint()), directory, HelperShellFixture.proxyEnvironment(proxy));

            assertEquals(0, result, HelperShellFixture.output(directory));
            assertEquals(List.of(), proxied);
        } finally {
            proxy.stop(0);
        }
    }

    /**
     * Floci's IMDS issues a token for every valid request, so the refused and empty token answers
     * come from a stand-in that records what the probe sent.
     */
    @ParameterizedTest
    @CsvSource({"403, rejected", "200, ''"})
    void readinessProbeNeverFallsBackToATokenlessRead(int tokenStatus, String tokenBody, @TempDir Path directory)
            throws Exception {
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = metadataStandIn(requests, attempt -> tokenStatus, tokenBody);
        try {
            int result = HelperShellFixture.run(probe("http://127.0.0.1:" + server.getAddress().getPort()),
                    directory, Map.of());

            assertNotEquals(0, result, HelperShellFixture.output(directory));
            assertEquals(List.of("PUT token 60"), requests, HelperShellFixture.output(directory));
        } finally {
            server.stop(0);
        }
    }

    /**
     * The proxy's first probes run before socat listens, so a refused token has to end only that
     * attempt: the generated start script, under {@code set -eu}, retries until a token is issued.
     */
    @Test
    void startScriptRetriesTheTokenProbeUntilATokenIsIssued(@TempDir Path directory) throws Exception {
        Path curl = HelperShellFixture.onPath("curl").orElseThrow();
        Path bin = Files.createDirectory(directory.resolve("bin"));
        writeEc2StartTools(bin);
        HelperShellFixture.writeTool(bin, "iptables", "exit 0\n");
        List<String> requests = new CopyOnWriteArrayList<>();
        HttpServer server = metadataStandIn(requests, attempt -> attempt == 1 ? 403 : 200, "fixture-token");
        // The host's curl, with the probe's link-local address sent to the stand-in instead.
        HelperShellFixture.writeTool(bin, "curl", "for argument do\n"
                + "  shift\n"
                + "  case \"$argument\" in\n"
                + "    http://169.254.169.254/*) argument=\"http://127.0.0.1:" + server.getAddress().getPort()
                + "${argument#http://169.254.169.254}\" ;;\n"
                + "  esac\n"
                + "  set -- \"$@\" \"$argument\"\n"
                + "done\n"
                + "exec '" + curl + "' \"$@\"\n");
        try {
            int result = HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169), directory,
                    Map.of("PATH", bin + ":/usr/bin:/bin"));

            assertEquals(0, result, HelperShellFixture.output(directory));
            assertEquals(List.of("PUT token 60", "PUT token 60", "GET metadata fixture-token"), requests,
                    HelperShellFixture.output(directory));
        } finally {
            server.stop(0);
            deleteEc2ProxyFiles();
        }
    }

    /**
     * A stop and start keeps the container's writable layer, pid file included, but not its PID
     * namespace: the recorded pid can belong to an unrelated process by then, and the proxy must
     * still start.
     */
    @Test
    void startScriptStartsTheProxyWhenThePidFileNamesAnUnrelatedLiveProcess(@TempDir Path directory)
            throws Exception {
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path proxyStarted = directory.resolve("proxy-started");
        writeEc2StartToolsReadyOnceSocatRuns(bin, proxyStarted);
        try {
            // This JVM is alive, and it is not the proxy.
            Files.writeString(Path.of(EC2_RELAY_PID_FILE), ProcessHandle.current().pid() + "\n");

            int result = HelperShellFixture.run(Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169), directory,
                    Map.of("PATH", bin + ":/usr/bin:/bin"));

            assertEquals(0, result, HelperShellFixture.output(directory));
            assertTrue(Files.exists(proxyStarted), "socat was never started: " + HelperShellFixture.output(directory));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    /**
     * After a restart the recorded pid can be the shell running this very script, whose command
     * line holds the listener string the check looks for. That shell is not the proxy. Needs a
     * Linux {@code /proc}; elsewhere no pid is ever taken for the proxy.
     */
    @Test
    void startScriptStartsTheProxyWhenThePidFileNamesTheStartShellItself(@TempDir Path directory)
            throws Exception {
        assumeTrue(Files.isDirectory(Path.of("/proc/self")), "needs a Linux /proc");
        Path bin = Files.createDirectory(directory.resolve("bin"));
        Path proxyStarted = directory.resolve("proxy-started");
        writeEc2StartToolsReadyOnceSocatRuns(bin, proxyStarted);
        try {
            String[] command = Ec2MetadataProxy.startEc2Command("127.0.0.1", 9169);
            // The script's own shell takes the recorded pid, as a reused pid would after a restart.
            command[2] = command[2].replaceFirst("set -eu\n", "set -eu\necho \\$\\$ > " + EC2_RELAY_PID_FILE + "\n");

            int result = HelperShellFixture.run(command, directory, Map.of("PATH", bin + ":/usr/bin:/bin"));

            assertEquals(0, result, HelperShellFixture.output(directory));
            assertTrue(Files.exists(proxyStarted), "socat was never started: " + HelperShellFixture.output(directory));
        } finally {
            deleteEc2ProxyFiles();
        }
    }

    /**
     * Answers token requests with the status {@code tokenStatus} picks for each attempt, serves the
     * instance ID to the issued token and, as an instance allowing IMDSv1 would, to a tokenless
     * read, and records what it was sent.
     */
    private static HttpServer metadataStandIn(List<String> requests, TokenStatus tokenStatus, String tokenBody)
            throws Exception {
        AtomicInteger tokenRequests = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/latest/api/token", exchange -> {
            requests.add(exchange.getRequestMethod() + " token "
                    + exchange.getRequestHeaders().getFirst(Ec2MetadataTestFixture.TTL_HEADER));
            byte[] body = tokenBody.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(tokenStatus.forAttempt(tokenRequests.incrementAndGet()),
                    body.length == 0 ? -1 : body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/latest/meta-data/instance-id", exchange -> {
            String token = exchange.getRequestHeaders().getFirst(Ec2MetadataTestFixture.TOKEN_HEADER);
            requests.add(exchange.getRequestMethod() + " metadata " + token);
            byte[] body = "i-fixture".getBytes(StandardCharsets.UTF_8);
            boolean accepted = token == null || !tokenBody.isEmpty() && tokenBody.equals(token);
            exchange.sendResponseHeaders(accepted ? 200 : 401, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    @FunctionalInterface
    private interface TokenStatus {
        int forAttempt(int attempt);
    }

    /** An HTTP proxy that records every request it is sent and answers each with 502. */
    private static String[] probe(String endpoint) {
        return new String[]{"sh", "-c", Ec2MetadataProxy.imdsProbeCommand(endpoint)};
    }

    private static void startMetadataProbeFixture(Ec2MetadataTestFixture fixture) throws Exception {
        LaunchTemplateData.MetadataOptions options = LaunchTemplateData.MetadataOptions.launchDefaults();
        options.setHttpTokens("required");
        fixture.instance().setMetadataOptions(options);
        fixture.start();

        // Warm the local server before the shell probe makes its one-second requests.
        HttpResponse<String> token = fixture.putToken("60");
        assertEquals(200, token.statusCode());
        HttpResponse<String> instanceId = fixture.get("/latest/meta-data/instance-id", token.body());
        assertEquals(200, instanceId.statusCode());
        assertEquals(fixture.instance().getInstanceId(), instanceId.body());
    }
}

package io.floci.aws.services.eks;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * The commands that run EKS Auto Mode's EBS CSI driver, {@code ebs.csi.eks.amazonaws.com}, in a cluster's node.
 *
 * <p>On AWS the driver's controller runs off the cluster and its node part as a process on each Auto Mode node, so
 * Kubernetes sees no pods for either (measured: only its leases in {@code kube-system} and its CSINode entries).
 * Floci runs both as containers in the node's own containerd, in the {@value #NAMESPACE} namespace, which the kubelet
 * neither lists nor collects: the controller with the provisioner, attacher and resizer sidecars, and the node part
 * with the node driver registrar. The controller reaches EC2 at Floci and takes the cluster role's credentials from
 * the EKS Pod Identity address, {@code 169.254.170.23}, with a token Floci gives each start, in a root-only file.
 */
final class EksAutoModeBlockStorageDriver {

    /** The driver's name, as Auto Mode's CSIDriver and StorageClasses name it. */
    static final String DRIVER_NAME = "ebs.csi.eks.amazonaws.com"; // partition-literal: a CSI driver name, not a host

    /**
     * The name of the local-path provisioner that served these claims from the node's disk before Floci ran the
     * driver: the volumes it made carry it once the driver starts, so it keeps deleting them and the driver's
     * provisioner, which can't, never sees them.
     */
    static final String LEGACY_PROVISIONER = "floci.io/auto-mode-local-path";

    /** The containerd namespace the driver's containers run in, apart from the kubelet's {@code k8s.io}. */
    static final String NAMESPACE = "floci";

    /** Where the node keeps the driver's state: the controller's socket and the imported image's ID. */
    static final String STATE_DIR = "/var/lib/floci/ebs-csi";

    /** The file under {@link #STATE_DIR} holding the Docker ID of the image last imported. */
    static final String IMAGE_ID_FILE = STATE_DIR + "/image-id";

    /** The kubelet's plugin directory for the driver, where the node part's socket lives. */
    static final String PLUGIN_DIR = "/var/lib/kubelet/plugins/" + DRIVER_NAME;

    private static final String CREDENTIALS_URI = EksPodIdentityWebhook.CREDENTIALS_FULL_URI;
    private static final String KUBECONFIG = "/etc/rancher/k3s/k3s.yaml";

    /** The local-path provisioner's Deployment, which the block storage manifest runs in {@code kube-system}. */
    static final String LEGACY_DEPLOYMENT = "floci-auto-mode-ebs-provisioner";

    /** Where Floci writes the controller's credentials token in the node, readable by root only. */
    static final String TOKEN_FILE_NAME = "controller-token";
    static final String TOKEN_FILE = STATE_DIR + "/" + TOKEN_FILE_NAME;

    /** Set to {@code false}, the driver's plugin leaves Auto Mode's compute-type topology segment out. */
    static final String COMPUTE_TYPE_TOPOLOGY_ENV = "FLOCI_COMPUTE_TYPE_TOPOLOGY";

    /** The containers, in the order they start; stopped in the reverse order. */
    static final List<String> CONTAINERS = List.of("ebs-controller", "ebs-provisioner", "ebs-attacher",
            "ebs-resizer", "ebs-node", "ebs-registrar");

    /**
     * How long the driver's image may take to build: it pulls Go and the CSI sidecars' images and compiles the driver
     * with the AWS SDK's modules, about two minutes on a warm host and more on a cold, slow one.
     */
    static final Duration BUILD_TIMEOUT = Duration.ofMinutes(30);

    /** Above the relabelling's own waits (a minute for the provisioner's rename, two for its rollout). */
    static final int RELABEL_TIMEOUT_SECONDS = 240;

    /**
     * Above the stop's own waits: ten seconds for a running start to pause, and, in each of the two passes a killed
     * start takes, up to ten seconds for each of the six containers' tasks to go.
     */
    static final int STOP_TIMEOUT_SECONDS = 180;

    /** Above the start's own waits: the stop, and a minute for each of the two sockets. */
    static final int START_TIMEOUT_SECONDS = 360;

    /**
     * Where a start records its script's process ID. A stop ends that script, and the start goes on only while the file
     * names it, so a start Floci stopped waiting for starts nothing after a stop.
     */
    static final String START_PID_FILE = STATE_DIR + "/start.pid";

    /** The start script's first line, by which a stop knows the process it ends is a start and not a reused ID. */
    static final String START_MARKER = ": floci-ebs-csi-start";

    /** How often a start that failed is tried in all, and the first wait between tries, which doubles each time. */
    static final int START_ATTEMPTS = 8;
    static final Duration FIRST_RETRY_WAIT = Duration.ofSeconds(5);
    private static final Duration LONGEST_RETRY_WAIT = Duration.ofMinutes(1);

    /**
     * Runs {@code attempt} until it reports it is done, up to {@code attempts} times, waiting through {@code sleeper}
     * from {@code firstWait}, doubled after each try up to a minute; false when every try failed or a wait was
     * interrupted.
     */
    static boolean untilDone(BooleanSupplier attempt, int attempts, Duration firstWait, Sleeper sleeper) {
        Duration wait = firstWait;
        for (int tried = 1; ; tried++) {
            if (attempt.getAsBoolean()) {
                return true;
            }
            if (tried >= attempts) {
                return false;
            }
            try {
                sleeper.sleep(wait);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            wait = wait.multipliedBy(2).compareTo(LONGEST_RETRY_WAIT) > 0 ? LONGEST_RETRY_WAIT : wait.multipliedBy(2);
        }
    }

    /** Waits {@code duration}, as {@link Thread#sleep(Duration)} does. */
    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration duration) throws InterruptedException;
    }

    // Docker's references by tag: lowercase repositories with '_' in their paths, tags with any letters; no digest.
    private static final Pattern IMAGE = Pattern.compile("[a-z0-9][a-z0-9._/:-]*(:[A-Za-z0-9_][A-Za-z0-9_.-]*)?");
    private static final Pattern CLUSTER_NAME = Pattern.compile("[0-9A-Za-z][A-Za-z0-9_-]*");
    // Any Region Floci accepts, those it allows beyond its partitions' included.
    private static final Pattern REGION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9-]*");
    private static final Pattern URL = Pattern.compile("https?://([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+])(:[0-9]+)?");
    // A Kubernetes node name, as Floci names an instance's node.
    private static final Pattern NODE_NAME = Pattern.compile("[a-z0-9]([a-z0-9.-]*[a-z0-9])?");

    private EksAutoModeBlockStorageDriver() {
    }

    /**
     * The command that imports the driver's image from {@code archive}, a {@code docker save} of the image with the ID
     * {@code imageId} named {@code image} (as containerd names it), into the node's {@value #NAMESPACE} namespace,
     * removes the namespace's other images, which earlier imports left on the node's data volume, records the ID with
     * the name, and removes the archive.
     */
    static String[] importCommand(String archive, String imageId, String image) {
        require(archive, Pattern.compile("/[A-Za-z0-9._/-]+"), "archive");
        require(imageId, Pattern.compile("sha256:[0-9a-f]{64}"), "imageId");
        require(image, IMAGE, "image");
        List<String> lines = new ArrayList<>();
        lines.add("set -eu");
        lines.addAll(runtimeLines());
        lines.addAll(List.of(
                // containerd's transfer service, which an import uses by default, unpacks only for the snapshotters
                // its config names; a local import unpacks for the one set.
                "ctr -n " + NAMESPACE + " images import ${CONTAINERD_SNAPSHOTTER:+--local} '" + archive + "' >/dev/null",
                "rm -f '" + archive + "'",
                "ctr -n " + NAMESPACE + " images ls -q | while read -r ref; do [ \"$ref\" = '" + image + "' ]"
                        + " || ctr -n " + NAMESPACE + " images rm \"$ref\" >/dev/null; done",
                "echo '" + imageId + " " + image + "' > '" + IMAGE_ID_FILE + "'"));
        return sh(lines);
    }

    /**
     * Lines that set up {@code ctr} as the kubelet's runtime runs containers in a node with a containerd of its own (an
     * Auto Mode worker): the snapshotter its CRI unpacks images with ({@code CONTAINERD_SNAPSHOTTER}), which a worker
     * image sets where overlay can't stack on the instance container's own root, and {@code CG} set when its runc
     * uses systemd's cgroups, under which a container gets a cgroup only through a systemd unit ({@code cg <name>}).
     * Where {@code containerd config dump} gives neither, or ctr's own default snapshotter (the k3s node, whose
     * containerd is k3s's), ctr's defaults stay.
     */
    private static List<String> runtimeLines() {
        return List.of(
                "CFG=$(containerd config dump 2>/dev/null || true)",
                "S=$(printf '%s\\n' \"$CFG\" | sed -n \"/io.containerd.cri.v1.images'\\]/,/^ *\\[/s/^ *snapshotter ="
                        + " '\\([A-Za-z0-9_.-]*\\)'.*/\\1/p\" | head -n 1)",
                "[ -z \"$S\" ] || [ \"$S\" = overlayfs ] || export CONTAINERD_SNAPSHOTTER=\"$S\"",
                "CG=''; if printf '%s\\n' \"$CFG\" | grep -q '^ *SystemdCgroup = true'; then CG=1; fi",
                "cg() { [ -z \"$CG\" ] || echo \"--runc-systemd-cgroup --cgroup system.slice:" + NAMESPACE + ":$1\"; }");
    }

    /**
     * The command that starts the driver in the node, replacing containers an earlier start left: {@code image} as
     * containerd names it, the cluster's {@code clusterName} and {@code region}, the {@code flociEndpoint} the node
     * reaches Floci at. The controller reads the token that gets it the cluster role's credentials from
     * {@value #TOKEN_FILE}, which Floci writes before the start, so it is in neither the command nor the container's
     * spec. The node part mounts volumes. On a node Floci keeps as an Auto Mode node ({@code autoModeNode}) the
     * volumes and the node carry Auto Mode's {@code eks.amazonaws.com/compute-type: auto} topology, as on AWS; on the
     * node of a cluster that turned Auto Mode on later neither does, so that node, which on AWS takes no such volume,
     * keeps the volumes main gave it, and isn't relabelled an Auto Mode node.
     */
    static String[] startCommand(String image, String clusterName, String region, String flociEndpoint,
                                 boolean autoModeNode) {
        require(image, IMAGE, "image");
        require(clusterName, CLUSTER_NAME, "clusterName");
        require(region, REGION, "region");
        require(flociEndpoint, URL, "flociEndpoint");
        // containerd's restart monitor starts a container whose task exits again, as the kubelet would a pod's:
        // the CSI sidecars exit when they lose their leader lease.
        String run = "ctr -n " + NAMESPACE + " run -d --net-host --label containerd.io/restart.status=running";
        String kubeconfig = mount(KUBECONFIG, "/kubeconfig", "rbind:ro");
        String controllerSocket = mount(STATE_DIR + "/controller", "/csi", "rbind:rw");
        String topology = autoModeNode ? "" : env(COMPUTE_TYPE_TOPOLOGY_ENV, "false");
        String sidecar = " --csi-address=/csi/csi.sock --kubeconfig=/kubeconfig --leader-election=true"
                + " --leader-election-namespace=kube-system --timeout=60s";

        // Every container start first checks the start is still the one the pid file names: a stop removes it.
        run = "mine; " + run;
        List<String> lines = new ArrayList<>();
        lines.add(START_MARKER);
        lines.addAll(stopLines(true));

        lines.add("mkdir -p '" + STATE_DIR + "/controller' '" + PLUGIN_DIR + "' /var/lib/kubelet/plugins_registry");
        lines.add("mine() { [ \"$(cat '" + START_PID_FILE + "' 2>/dev/null)\" = \"$$\" ] || { echo 'start stopped' >&2;"
                + " exit 1; }; }");
        lines.add("NODE=$(kubectl get nodes -l node-role.kubernetes.io/control-plane"
                + " -o jsonpath='{.items[0].metadata.name}')");
        lines.add("[ -n \"$NODE\" ] || { echo 'no control plane node' >&2; exit 1; }");
        lines.add(run + controllerSocket + kubeconfig
                + env("AWS_REGION", region) + env("AWS_ENDPOINT_URL", flociEndpoint)
                + env("AWS_CONTAINER_CREDENTIALS_FULL_URI", CREDENTIALS_URI)
                + mount(TOKEN_FILE, "/var/run/floci/token", "rbind:ro")
                // The node's names, so a Floci host given by name (host.docker.internal) resolves as in the node.
                + mount("/etc/hosts", "/etc/hosts", "rbind:ro") + mount("/etc/resolv.conf", "/etc/resolv.conf", "rbind:ro")
                + env("AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE", "/var/run/floci/token") + topology
                + log("controller") + " '" + image + "' ebs-controller /bin/aws-ebs-csi-driver controller"
                + " --endpoint=unix:///csi/csi.sock --k8s-tag-cluster-id=" + clusterName
                + " --extra-tags=eks:eks-cluster-name=" + clusterName);
        lines.add(waitForSocket(STATE_DIR + "/controller/csi.sock"));
        lines.add(run + controllerSocket + kubeconfig + log("provisioner") + " '" + image
                + "' ebs-provisioner /bin/csi-provisioner" + sidecar
                + " --extra-create-metadata --feature-gates=Topology=true --default-fstype=ext4");
        for (String sidecarName : List.of("attacher", "resizer")) {
            lines.add(run + controllerSocket + kubeconfig + log(sidecarName) + " '" + image + "' ebs-" + sidecarName
                    + " /bin/csi-" + sidecarName + sidecar);
        }
        // The node part reads the node's instance from its Node, through the server's kubeconfig.
        lines.addAll(nodeLines(run, image, region, topology + kubeconfig, "\"$NODE\"",
                " --kubeconfig=/kubeconfig --metadata-sources=kubernetes", false));
        return sh(withPidFileRemoved(lines));
    }

    /**
     * The command that starts the driver's node part alone, the node plugin and its registrar, in an Auto Mode worker
     * instance whose kubelet registered the node {@code nodeName}, replacing containers an earlier start left:
     * {@code image} as containerd names it, the cluster's {@code region}. The worker holds no kubeconfig of the cluster,
     * so the plugin reads its instance from the instance metadata service, as on AWS; the volumes and the node carry
     * Auto Mode's compute-type topology. Volumes it mounts reach the kubelet through the instance's root mount, made
     * shared first.
     */
    static String[] workerStartCommand(String image, String region, String nodeName) {
        require(image, IMAGE, "image");
        require(region, REGION, "region");
        require(nodeName, NODE_NAME, "nodeName");
        String run = "mine; ctr -n " + NAMESPACE + " run -d --net-host --label containerd.io/restart.status=running";
        List<String> lines = new ArrayList<>();
        lines.add(START_MARKER);
        lines.addAll(stopLines(true));
        lines.add("mkdir -p '" + PLUGIN_DIR + "' /var/lib/kubelet/plugins_registry");
        lines.add("mine() { [ \"$(cat '" + START_PID_FILE + "' 2>/dev/null)\" = \"$$\" ] || { echo 'start stopped' >&2;"
                + " exit 1; }; }");
        lines.add("mount --make-rshared /");
        lines.addAll(runtimeLines());
        lines.addAll(nodeLines(run, image, region, "", "'" + nodeName + "'", " --metadata-sources=imds", true));
        return sh(withPidFileRemoved(lines));
    }

    /**
     * The node plugin's and its registrar's starts, through {@code run}: the plugin with {@code options} (environment
     * and mounts), named {@code nodeName} (a shell word), reading its instance as {@code metadata} says; in a node whose
     * runtime {@link #runtimeLines} read ({@code worker}), each in the cgroup that runtime gives it.
     */
    private static List<String> nodeLines(String run, String image, String region, String options, String nodeName,
                                          String metadata, boolean worker) {
        String nodeSocket = mount(PLUGIN_DIR, "/csi", "rbind:rw");
        String nodeCgroup = worker ? " $(cg ebs-node)" : "";
        String registrarCgroup = worker ? " $(cg ebs-registrar)" : "";
        return List.of(
                run + nodeCgroup + " --privileged --rootfs-propagation rshared"
                        + mount("/var/lib/kubelet", "/var/lib/kubelet", "rbind:rshared:rw") + mount("/dev", "/dev", "rbind:rw")
                        + nodeSocket + options + env("AWS_REGION", region) + " --env CSI_NODE_NAME=" + nodeName
                        + log("node") + " '" + image + "' ebs-node /bin/aws-ebs-csi-driver node"
                        + " --endpoint=unix:///csi/csi.sock" + metadata,
                waitForSocket(PLUGIN_DIR + "/csi.sock"),
                run + registrarCgroup + nodeSocket + mount("/var/lib/kubelet/plugins_registry", "/registration", "rbind:rw")
                        + log("registrar") + " '" + image + "' ebs-registrar /bin/csi-node-driver-registrar"
                        + " --csi-address=/csi/csi.sock --kubelet-registration-path=" + PLUGIN_DIR + "/csi.sock");
    }

    /** {@code lines}, then the start's pid file removed, if it still names this start. */
    private static List<String> withPidFileRemoved(List<String> lines) {
        List<String> all = new ArrayList<>(lines);
        all.add("mine; rm -f '" + START_PID_FILE + "'");
        return all;
    }

    /**
     * The command that hands the volumes the local-path provisioner made under the driver's name, on the node's disk
     * with no CSI source, to that provisioner's own name ({@value #LEGACY_PROVISIONER}), so it keeps serving and
     * deleting them and the driver's provisioner, which can't, never takes them. A volume list kubectl fails to give
     * fails the command.
     */
    static String[] relabelCommand() {
        String select = "printf '%s\\n' \"$PVS\" | while IFS='|' read -r pv by csi path; do"
                + " if [ \"$by\" = '" + DRIVER_NAME + "' ] && [ -z \"$csi\" ] && [ -n \"$path\" ]; then echo \"$pv\"; fi;"
                + " done";
        // Each list is read into a variable first, so the command fails if kubectl does.
        String list = "PVS=$(kubectl get pv -o jsonpath='{range .items[*]}{.metadata.name}|{.metadata.annotations"
                + ".pv\\.kubernetes\\.io/provisioned-by}|{.spec.csi.driver}|{.spec.hostPath.path}{.spec.local.path}"
                + "{\"\\n\"}{end}')";
        List<String> lines = new ArrayList<>();
        lines.add("set -eu");
        lines.add(list);
        // A cluster with none of them needs nothing of the provisioner.
        lines.add("OLD=$(" + select + ")");
        lines.add("[ -n \"$OLD\" ] || exit 0");
        // The provisioner runs under its own name first, so none of its pods makes another volume under the driver's.
        lines.add("D='deployment/" + LEGACY_DEPLOYMENT + "'");
        lines.add("i=0; until kubectl -n kube-system get \"$D\" -o jsonpath='{.spec.template.spec.containers[0]"
                + ".command}' | grep -q '\"" + LEGACY_PROVISIONER + "\"'; do i=$((i+1)); [ $i -le 60 ] || { echo"
                + " 'the local-path provisioner does not run as " + LEGACY_PROVISIONER + "' >&2; exit 1; }; sleep 1; done");
        lines.add("kubectl -n kube-system rollout status \"$D\" --timeout=120s >/dev/null");
        lines.add(list);
        lines.add("for pv in $(" + select + "); do");
        lines.add("  kubectl annotate pv \"$pv\" --overwrite pv.kubernetes.io/provisioned-by=" + LEGACY_PROVISIONER
                + " >/dev/null");
        lines.add("done");
        return sh(lines);
    }

    /**
     * The command that exits 0 when the node holds any of the driver's containers or a start is running, 1 when
     * neither, and 2 when containerd can't be asked.
     */
    static String[] presentCommand() {
        return sh(List.of("[ ! -f '" + START_PID_FILE + "' ] || exit 0",
                "out=$(ctr -n " + NAMESPACE + " containers ls -q) || exit 2", "[ -n \"$out\" ]"));
    }

    /**
     * The command that stops the driver's containers in the node and removes them, and the controller's token; none
     * there is no error, but one still there at the end fails it.
     */
    static String[] stopCommand() {
        List<String> lines = new ArrayList<>(stopLines(false));
        lines.add("rm -f '" + TOKEN_FILE + "'");
        return sh(lines);
    }

    /**
     * Ends a start still running and removes the driver's containers. A start ({@code claim}) puts its own process ID
     * in the pid file in the same step it reads the one before, so a stop that comes while the start is still in these
     * lines finds it; a stop removes the file.
     */
    private static List<String> stopLines(boolean claim) {
        List<String> lines = new ArrayList<>();
        lines.add("set -eu");
        lines.add("C=\"ctr -n " + NAMESPACE + "\"");
        lines.add("mkdir -p '" + STATE_DIR + "'");
        lines.add("p=$(cat '" + START_PID_FILE + "' 2>/dev/null || true); "
                + (claim ? "echo $$ > '" + START_PID_FILE + "'" : "rm -f '" + START_PID_FILE + "'"));
        // A start still running (one Floci stopped waiting for) is ended first: paused, and once it is, so it forks
        // nothing more, its children are found and killed with it. Only a process whose command is a start's is touched.
        lines.add("killed=''");
        lines.add("if [ -n \"$p\" ] && [ \"$p\" != \"$$\" ] && grep -q '" + START_MARKER + "' \"/proc/$p/cmdline\""
                + " 2>/dev/null; then");
        lines.add("  kill -STOP \"$p\" 2>/dev/null || true");
        lines.add("  for i in 1 2 3 4 5 6 7 8 9 10; do s=$(cat \"/proc/$p/stat\" 2>/dev/null) || break; s=${s##*) };"
                + " set -- $s; [ \"$1\" != T ] || break; sleep 1; done");
        lines.add("  kids=''");
        lines.add("  for f in /proc/[0-9]*/stat; do s=$(cat \"$f\" 2>/dev/null) || continue; s=${s##*) };"
                + " set -- $s; if [ \"$2\" = \"$p\" ]; then d=${f#/proc/}; kids=\"$kids ${d%/stat}\"; fi; done");
        lines.add("  kill -KILL \"$p\" $kids 2>/dev/null || true; killed=1");
        lines.add("fi");
        List<String> reversed = new ArrayList<>(CONTAINERS);
        Collections.reverse(reversed);
        // Twice after a start was killed: a create its last ctr asked for may land after the first pass.
        lines.add("for pass in 1 2; do");
        lines.add("for c in " + String.join(" ", reversed) + "; do");
        // Marked stopped first, or containerd's restart monitor starts it again.
        lines.add("  $C containers label \"$c\" containerd.io/restart.status=stopped >/dev/null 2>&1 || true");
        lines.add("  $C tasks kill -s KILL \"$c\" >/dev/null 2>&1 || true");
        lines.add("  for i in 1 2 3 4 5 6 7 8 9 10; do $C tasks ls -q | grep -qx \"$c\" || break;"
                + " $C tasks rm -f \"$c\" >/dev/null 2>&1 || sleep 1; done");
        lines.add("  $C containers rm \"$c\" >/dev/null 2>&1 || true");
        lines.add("done");
        lines.add("[ -n \"$killed\" ] && [ \"$pass\" = 1 ] || break; sleep 2");
        lines.add("done");
        lines.add("rm -f '" + STATE_DIR + "/controller/csi.sock' '" + PLUGIN_DIR + "/csi.sock'");
        // A container containerd kept, or a listing it can't give, fails the stop, so it is tried again.
        lines.add("left=$($C containers ls -q) || { echo 'containerd gives no container list' >&2; exit 1; }");
        lines.add("for c in " + String.join(" ", reversed) + "; do if printf '%s\\n' \"$left\" | grep -qx \"$c\"; then"
                + " echo \"$c is still there\" >&2; exit 1; fi; done");
        return lines;
    }

    private static String waitForSocket(String socket) {
        return "i=0; until [ -S '" + socket + "' ]; do i=$((i+1)); [ $i -le 60 ] || { echo 'no socket at " + socket
                + "' >&2; exit 1; }; sleep 1; done";
    }

    private static String mount(String source, String destination, String options) {
        return " --mount type=bind,src=" + source + ",dst=" + destination + ",options=" + options;
    }

    private static String env(String name, String value) {
        return " --env '" + name + "=" + value + "'";
    }

    private static String log(String part) {
        String uri = "file:///var/log/floci-ebs-" + part + ".log";
        return " --log-uri " + uri + " --label containerd.io/restart.loguri=" + uri;
    }

    private static String[] sh(List<String> lines) {
        return new String[]{"sh", "-c", String.join("\n", lines)};
    }

    private static void require(String value, Pattern pattern, String what) {
        if (value == null || !pattern.matcher(value).matches()) {
            throw new IllegalArgumentException(what + " is not valid: " + value);
        }
    }
}

package io.floci.aws.services.eks;

import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

// Runs the relabelling in a shell process.
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EksAutoModeBlockStorageDriverTest {

    private static final String IMAGE = "docker.io/floci/eks-auto-mode-ebs-csi:local";

    private static List<String> lines(String[] command) {
        assertEquals("sh", command[0]);
        assertEquals("-c", command[1]);
        return List.of(command[2].split("\n"));
    }

    private static String line(List<String> lines, String start) {
        return lines.stream().filter(l -> l.startsWith(start)).findFirst()
                .orElseThrow(() -> new AssertionError("no line starting " + start + " in " + lines));
    }

    private static String line(List<String> lines, String start, String part) {
        return lines.stream().filter(l -> l.startsWith(start) && l.contains(part)).findFirst()
                .orElseThrow(() -> new AssertionError("no line starting " + start + " with " + part + " in " + lines));
    }

    /**
     * The controller runs as AWS's does (measured): tagged for the cluster with {@code eks:eks-cluster-name}, reaching
     * EC2 at Floci and the cluster role's credentials at the EKS Pod Identity address with its token.
     */
    @Test
    void theControllerTagsForTheClusterAndTakesCredentialsFromThePodIdentityAddress() {
        List<String> lines = lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", true));

        assertEquals("mine; ctr -n floci run -d --net-host --label containerd.io/restart.status=running"
                + " --mount type=bind,src=/var/lib/floci/ebs-csi/controller,dst=/csi,options=rbind:rw"
                + " --mount type=bind,src=/etc/rancher/k3s/k3s.yaml,dst=/kubeconfig,options=rbind:ro"
                + " --env 'AWS_REGION=eu-central-1' --env 'AWS_ENDPOINT_URL=http://172.17.0.1:4566'"
                + " --env 'AWS_CONTAINER_CREDENTIALS_FULL_URI=http://169.254.170.23/v1/credentials'"
                + " --mount type=bind,src=/var/lib/floci/ebs-csi/controller-token,dst=/var/run/floci/token,options=rbind:ro"
                + " --mount type=bind,src=/etc/hosts,dst=/etc/hosts,options=rbind:ro"
                + " --mount type=bind,src=/etc/resolv.conf,dst=/etc/resolv.conf,options=rbind:ro"
                + " --env 'AWS_CONTAINER_AUTHORIZATION_TOKEN_FILE=/var/run/floci/token'"
                + " --log-uri file:///var/log/floci-ebs-controller.log"
                + " --label containerd.io/restart.loguri=file:///var/log/floci-ebs-controller.log '" + IMAGE
                + "' ebs-controller"
                + " /bin/aws-ebs-csi-driver controller --endpoint=unix:///csi/csi.sock --k8s-tag-cluster-id=demo"
                + " --extra-tags=eks:eks-cluster-name=demo",
                line(lines, "mine; ctr -n floci run -d --net-host --label containerd.io/restart.status=running --mount type=bind,src=/var/lib/floci/ebs-csi/controller,"
                        + "dst=/csi,options=rbind:rw --mount type=bind,src=/etc/rancher/k3s/k3s.yaml,dst=/kubeconfig,"
                        + "options=rbind:ro --env 'AWS_REGION"));
        assertTrue(line(lines, "mine; ctr -n floci run -d --net-host --label containerd.io/restart.status=running --mount type=bind,src=/var/lib/floci/ebs-csi/controller,"
                + "dst=/csi,options=rbind:rw --mount type=bind,src=/etc/rancher/k3s/k3s.yaml,dst=/kubeconfig,"
                + "options=rbind:ro --log-uri file:///var/log/floci-ebs-provisioner.log --label containerd.io/restart.loguri="
                + "file:///var/log/floci-ebs-provisioner.log")
                .endsWith(" --extra-create-metadata --feature-gates=Topology=true --default-fstype=ext4"));
    }

    /** The node part mounts with shared propagation, which the kubelet needs to see its mounts, and has no credentials. */
    @Test
    void theNodePartSharesItsMountsWithTheKubeletAndHoldsNoCredentials() {
        String node = line(lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", true)), "mine; ctr -n floci run -d --net-host --label containerd.io/restart.status=running --privileged");

        assertTrue(node.contains(" --rootfs-propagation rshared"
                + " --mount type=bind,src=/var/lib/kubelet,dst=/var/lib/kubelet,options=rbind:rshared:rw"), node);
        assertTrue(node.contains(" --env CSI_NODE_NAME=\"$NODE\""), node);
        assertTrue(node.endsWith(" --metadata-sources=kubernetes"), node);
        assertTrue(!node.contains("AWS_CONTAINER") && !node.contains("controller-token"), node);
    }

    /**
     * In an Auto Mode worker the node part runs alone, the plugin and its registrar: no controller, no credentials, no
     * kubeconfig of the cluster. The plugin is named as the worker's node, reads its instance from the instance metadata
     * service as on AWS, and keeps Auto Mode's compute-type topology; the instance's root mount is made shared first.
     */
    @Test
    void aWorkerRunsTheNodePartAloneReadingItsInstanceFromImds() {
        List<String> lines = lines(EksAutoModeBlockStorageDriver.workerStartCommand(IMAGE, "eu-central-1",
                "i-0123456789abcdef0.eu-central-1.compute.internal"));
        String node = line(lines, "mine; ctr -n floci run", " ebs-node ");

        assertTrue(node.contains(" --env CSI_NODE_NAME='i-0123456789abcdef0.eu-central-1.compute.internal'"), node);
        assertTrue(node.endsWith(" --endpoint=unix:///csi/csi.sock --metadata-sources=imds"), node);
        assertTrue(node.contains(" --rootfs-propagation rshared"
                + " --mount type=bind,src=/var/lib/kubelet,dst=/var/lib/kubelet,options=rbind:rshared:rw"), node);
        assertTrue(!node.contains("kubeconfig") && !node.contains("FLOCI_COMPUTE_TYPE_TOPOLOGY"), node);
        line(lines, "mine; ctr -n floci run", " ebs-registrar ");
        assertEquals(2, lines.stream().filter(l -> l.startsWith("mine; ctr -n floci run")).count(), lines.toString());
        assertTrue(lines.indexOf("mount --make-rshared /") < lines.indexOf(node), lines.toString());
        // As the kubelet's runtime runs containers there: its snapshotter, and its cgroups under systemd.
        assertTrue(lines.contains("[ -z \"$S\" ] || [ \"$S\" = overlayfs ] || export CONTAINERD_SNAPSHOTTER=\"$S\""), lines.toString());
        assertTrue(node.startsWith("mine; ctr -n floci run -d --net-host --label containerd.io/restart.status=running"
                + " $(cg ebs-node) --privileged"), node);
        assertTrue(line(lines, "mine; ctr -n floci run", " ebs-registrar ").contains(" $(cg ebs-registrar) "),
                lines.toString());
        assertTrue(lines.stream().noneMatch(l -> l.contains("kubectl") || l.contains("AWS_CONTAINER")
                || l.contains("controller-token")), lines.toString());
        // The same pid file guards it as the cluster node's start, so a stop ends it.
        assertEquals("mine; rm -f '/var/lib/floci/ebs-csi/start.pid'", lines.get(lines.size() - 1));
    }

    /**
     * Volumes the local-path provisioner made under the driver's name are relabelled with its own name by a command of
     * their own, which Floci runs before it builds the driver's image, not by the driver's start.
     */
    @Test
    void oldLocalPathVolumesAreRelabelledApartFromTheDriversStart() {
        List<String> relabel = lines(EksAutoModeBlockStorageDriver.relabelCommand());

        assertEquals("set -eu", relabel.getFirst());
        // Only once the provisioner runs under its own name, so none of its pods makes another volume under the
        // driver's afterwards.
        int rollout = relabel.indexOf(line(relabel, "kubectl -n kube-system rollout status"));
        assertTrue(rollout < relabel.indexOf(line(relabel, "for pv in $(")), relabel.toString());
        assertTrue(rollout < relabel.lastIndexOf(line(relabel, "PVS=$(kubectl get pv")), relabel.toString());
        assertTrue(lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", true)).stream().noneMatch(l -> l.contains("annotate")));
    }

    /**
     * Of the volumes the cluster has, only those on the node's disk under the driver's name are relabelled: not one
     * with a CSI source and no annotation (a volume made by hand for an EBS volume, whose empty field the shell would
     * otherwise merge away), not the driver's own, and not another provisioner's.
     */
    @Test
    void onlyTheNodesDiskVolumesUnderTheDriversNameAreRelabelled(@TempDir Path dir) throws Exception {
        String volumes = String.join("\n",
                "old|ebs.csi.eks.amazonaws.com|||/var/lib/rancher/k3s/storage/old",
                "by-hand||ebs.csi.eks.amazonaws.com|",
                "driver|ebs.csi.eks.amazonaws.com|ebs.csi.eks.amazonaws.com|",
                "other|rancher.io/local-path||/opt/local-path/other");

        assertEquals("annotate pv old --overwrite pv.kubernetes.io/provisioned-by=floci.io/auto-mode-local-path",
                runRelabel(dir, "printf '%s\\n' '" + volumes.replace("\n", "' '") + "'").stdout.strip());
    }

    /**
     * A cluster with no volume to hand over needs nothing of the provisioner, so the driver starts even where its
     * Deployment isn't there or never rolls out.
     */
    @Test
    void withNoOldVolumeTheProvisionerIsNotWaitedFor(@TempDir Path dir) throws Exception {
        Relabel run = runRelabel(dir, "echo 'driver|ebs.csi.eks.amazonaws.com|ebs.csi.eks.amazonaws.com|'",
                "exit 1");

        assertEquals(0, run.exitCode);
        assertEquals("", run.stdout);
    }

    /** A volume list kubectl fails to give stops the start, so no old volume is left to the driver unrelabelled. */
    @Test
    void aVolumeListThatFailsStopsTheStart(@TempDir Path dir) throws Exception {
        Relabel run = runRelabel(dir, "exit 1");

        assertEquals(1, run.exitCode);
        assertEquals("", run.stdout);
    }

    private record Relabel(int exitCode, String stdout) {
    }

    /** Runs the relabelling against a {@code kubectl} whose {@code get} runs {@code list}, printing annotations. */
    private static Relabel runRelabel(Path dir, String list) throws Exception {
        return runRelabel(dir, list, "echo '[\"local-path-provisioner\",\"--provisioner-name\","
                + "\"floci.io/auto-mode-local-path\"]'");
    }

    /** As above; with the provisioner's Deployment answered by {@code deployment}. */
    private static Relabel runRelabel(Path dir, String list, String deployment) throws Exception {
        Path kubectl = dir.resolve("kubectl");
        Files.writeString(kubectl, String.join("\n", "#!/bin/sh", "case \"$*\" in",
                "  *' rollout status '*) ;;",
                "  *' get deployment/floci-auto-mode-ebs-provisioner '*) " + deployment + ";;",
                "  'get pv '*) " + list + ";;",
                "  *) echo \"$@\";;", "esac", ""));
        assertTrue(kubectl.toFile().setExecutable(true));
        String script = EksAutoModeBlockStorageDriver.relabelCommand()[2].replace(" >/dev/null", "");
        ProcessBuilder builder = new ProcessBuilder("sh", "-c", script);
        builder.environment().put("PATH", dir + ":" + System.getenv("PATH"));
        Process process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return new Relabel(process.exitValue(), stdout);
    }

    /**
     * On the node of a cluster that turned Auto Mode on later the node part runs too, and the controller and the node
     * part both leave Auto Mode's compute-type topology out, so that node takes the volumes unrelabelled; on an Auto
     * Mode node neither is told to, and both keep it, as on AWS.
     */
    @Test
    void aNodeThatIsntAnAutoModeNodeTakesVolumesWithoutTheComputeTypeTopology() {
        List<String> other = lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", false));
        List<String> auto = lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", true));
        String off = " --env 'FLOCI_COMPUTE_TYPE_TOPOLOGY=false' ";

        for (String part : List.of(" ebs-controller ", " ebs-node ")) {
            assertTrue(line(other, "mine; ctr -n floci run", part).contains(off), other.toString());
            assertTrue(!line(auto, "mine; ctr -n floci run", part).contains("FLOCI_COMPUTE_TYPE_TOPOLOGY"),
                    auto.toString());
        }
        assertTrue(other.stream().anyMatch(l -> l.contains(" ebs-registrar ")), other.toString());
    }

    /** A start that fails is tried again, waiting longer each time up to a minute, until it works or tries run out. */
    @Test
    void aFailedStartIsTriedAgainWithAGrowingWait() {
        List<Duration> waits = new ArrayList<>();
        int[] tries = {0};

        assertTrue(EksAutoModeBlockStorageDriver.untilDone(() -> ++tries[0] == 3, 8, Duration.ofSeconds(5),
                waits::add));
        assertEquals(List.of(Duration.ofSeconds(5), Duration.ofSeconds(10)), waits);

        waits.clear();
        assertTrue(!EksAutoModeBlockStorageDriver.untilDone(() -> false, 6, Duration.ofSeconds(20), waits::add));
        assertEquals(List.of(Duration.ofSeconds(20), Duration.ofSeconds(40), Duration.ofMinutes(1),
                Duration.ofMinutes(1), Duration.ofMinutes(1)), waits);
    }

    /** A start replaces what an earlier one left, and a stop removes every container, the last started first. */
    @Test
    void startAndStopRemoveTheContainersAnEarlierStartLeft() {
        List<String> stop = lines(EksAutoModeBlockStorageDriver.stopCommand());

        int loop = stop.indexOf(
                "for c in ebs-registrar ebs-node ebs-resizer ebs-attacher ebs-provisioner ebs-controller; do");
        assertTrue(loop > 0, stop.toString());
        // Marked stopped before the kill, or containerd's restart monitor starts it again.
        assertEquals("  $C containers label \"$c\" containerd.io/restart.status=stopped >/dev/null 2>&1 || true",
                stop.get(loop + 1));
        // The stop removes the controller's token; the start, which Floci writes it for, keeps it.
        assertEquals("rm -f '/var/lib/floci/ebs-csi/controller-token'", stop.getLast());
        List<String> start = lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eu-central-1",
                "http://172.17.0.1:4566", true));
        // After the marker by which a stop knows a start.
        assertEquals(": floci-ebs-csi-start", start.getFirst());
        // The same lines, but for the pid file: a start puts its own ID there as it reads the one before, a stop
        // removes it.
        String pid = "p=$(cat '/var/lib/floci/ebs-csi/start.pid' 2>/dev/null || true); ";
        List<String> expected = new ArrayList<>(stop.subList(0, stop.size() - 1));
        expected.set(expected.indexOf(pid + "rm -f '/var/lib/floci/ebs-csi/start.pid'"),
                pid + "echo $$ > '/var/lib/floci/ebs-csi/start.pid'");
        assertEquals(expected, start.subList(1, stop.size()));
        assertTrue(start.stream().noneMatch(l -> l.startsWith("rm -f") && l.contains("controller-token")), start.toString());
    }

    /** Every Region Floci knows names a valid one, the European Sovereign Cloud's four-letter prefix included. */
    @Test
    void theSovereignCloudsRegionIsAccepted() {
        assertTrue(lines(EksAutoModeBlockStorageDriver.startCommand(IMAGE, "demo", "eusc-de-east-1",
                "http://172.17.0.1:4566", true)).stream().anyMatch(l -> l.contains("AWS_REGION=eusc-de-east-1")));
    }

    /** Valid names Docker and Floci accept start the driver: a tag with '_' and capitals, an IPv6 Floci host. */
    @Test
    void validImageNamesRegionsAndHostsAreAccepted() {
        List<String> lines = lines(EksAutoModeBlockStorageDriver.startCommand(
                "registry.local:5000/my_org/ebs-csi:v1.70.0_Floci", "demo", "my-test-region",
                "http://[fd00::1]:4566", true));

        assertTrue(lines.stream().anyMatch(l -> l.contains(" 'registry.local:5000/my_org/ebs-csi:v1.70.0_Floci' ")),
                lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("AWS_ENDPOINT_URL=http://[fd00::1]:4566")), lines.toString());
    }

    /**
     * A stop ends a start still running in the node, its children too, so a start Floci stopped waiting for starts
     * nothing after the stop; a process the pid file names that isn't a start (a reused ID) is left alone.
     */
    @Test
    void aStopEndsAStartStillRunningAndLeavesAReusedProcessIdAlone(@TempDir Path dir) throws Exception {
        Path pidFile = dir.resolve("start.pid");
        Process start = new ProcessBuilder("sh", "-c", ": floci-ebs-csi-start\nsleep 60 & wait").start();
        Process other = new ProcessBuilder("sleep", "60").start();
        try {
            await().atMost(Duration.ofSeconds(10)).until(() -> start.children().findAny().isPresent());
            ProcessHandle child = start.children().findFirst().orElseThrow();

            Files.writeString(pidFile, String.valueOf(start.pid()));
            assertEquals(0, runStopPrelude(dir, pidFile));
            assertTrue(start.waitFor(10, TimeUnit.SECONDS));
            await().atMost(Duration.ofSeconds(10)).until(() -> !child.isAlive());
            assertTrue(!Files.exists(pidFile));

            Files.writeString(pidFile, String.valueOf(other.pid()));
            assertEquals(0, runStopPrelude(dir, pidFile));
            assertTrue(other.isAlive());
        } finally {
            start.destroyForcibly();
            other.destroyForcibly();
        }
    }

    /** Runs the stop's lines up to its container loop, with the pid file at {@code pidFile}. */
    private static int runStopPrelude(Path dir, Path pidFile) throws Exception {
        List<String> stop = lines(EksAutoModeBlockStorageDriver.stopCommand());
        String prelude = String.join("\n", stop.subList(0, stop.indexOf(stop.stream()
                .filter(l -> l.startsWith("for pass in ")).findFirst().orElseThrow())))
                .replace(EksAutoModeBlockStorageDriver.START_PID_FILE, pidFile.toString())
                .replace("mkdir -p '" + EksAutoModeBlockStorageDriver.STATE_DIR + "'", ":");
        Process process = new ProcessBuilder("sh", "-c", prelude).directory(dir.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue();
    }

    /** Whether the driver runs is read from the node's containerd: there, none, or containerd not answering. */
    @Test
    void theDriverIsPresentWhenTheNodeHoldsAnyOfItsContainers(@TempDir Path dir) throws Exception {
        assertEquals(0, runPresent(dir, "echo floci-ebs-controller"));
        assertEquals(1, runPresent(dir, "true"));
        assertEquals(2, runPresent(dir, "exit 1"));
    }

    /** Runs the presence check against a {@code ctr} that runs {@code ctr}. */
    private static int runPresent(Path dir, String ctr) throws Exception {
        Path fake = dir.resolve("ctr");
        Files.writeString(fake, String.join("\n", "#!/bin/sh", ctr, ""));
        assertTrue(fake.toFile().setExecutable(true));
        ProcessBuilder builder = new ProcessBuilder(EksAutoModeBlockStorageDriver.presentCommand());
        builder.environment().put("PATH", dir + ":" + System.getenv("PATH"));
        Process process = builder.redirectError(ProcessBuilder.Redirect.DISCARD).start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return process.exitValue();
    }

    @Test
    void valuesThatCouldBreakOutOfTheCommandAreRefused() {
        assertThrows(IllegalArgumentException.class, () -> EksAutoModeBlockStorageDriver.startCommand("img' x",
                "demo", "eu-central-1", "http://172.17.0.1:4566", true));
        assertThrows(IllegalArgumentException.class, () -> EksAutoModeBlockStorageDriver.startCommand(IMAGE,
                "demo", "eu-central-1", "http://h:1/x'", true));
        assertThrows(IllegalArgumentException.class, () -> EksAutoModeBlockStorageDriver.importCommand(
                "/var/lib/floci/ebs-csi/image.tar", "sha256:nothex", IMAGE));
        assertThrows(IllegalArgumentException.class, () -> EksAutoModeBlockStorageDriver.workerStartCommand(IMAGE,
                "eu-central-1", "node' x"));
        assertThrows(IllegalArgumentException.class, () -> EksAutoModeBlockStorageDriver.workerStartCommand(IMAGE,
                "eu-central-1", "Node-1"));
    }

    /** The import records the image's ID with its name, removes the archive, and the images earlier imports left. */
    @Test
    void theImportRecordsTheImagesIdAndRemovesTheArchiveAndOlderImages() {
        String id = "sha256:" + "a".repeat(64);
        List<String> lines = lines(EksAutoModeBlockStorageDriver.importCommand("/var/lib/floci/ebs-csi/image.tar", id,
                IMAGE));

        assertEquals("set -eu", lines.get(0));
        // Unpacked with the snapshotter the node's kubelet runtime uses, where it names one (a worker's containerd).
        assertTrue(lines.contains("[ -z \"$S\" ] || [ \"$S\" = overlayfs ] || export CONTAINERD_SNAPSHOTTER=\"$S\""), lines.toString());
        assertEquals(List.of(
                        "ctr -n floci images import ${CONTAINERD_SNAPSHOTTER:+--local} '/var/lib/floci/ebs-csi/image.tar'"
                                + " >/dev/null",
                        "rm -f '/var/lib/floci/ebs-csi/image.tar'",
                        "ctr -n floci images ls -q | while read -r ref; do [ \"$ref\" = '" + IMAGE + "' ]"
                                + " || ctr -n floci images rm \"$ref\" >/dev/null; done",
                        "echo '" + id + " " + IMAGE + "' > '/var/lib/floci/ebs-csi/image-id'"),
                lines.subList(lines.size() - 4, lines.size()));
    }

    /** containerd names Docker's short image names with their registry and Docker Hub's library. */
    @Test
    void containerdNamesShortImageNamesInFull() {
        assertEquals("docker.io/floci/eks-auto-mode-ebs-csi:local",
                EksClusterManager.containerdImageName("floci/eks-auto-mode-ebs-csi:local"));
        assertEquals("docker.io/library/busybox:latest", EksClusterManager.containerdImageName("busybox"));
        assertEquals("registry.local:5000/team/ebs:1", EksClusterManager.containerdImageName("registry.local:5000/team/ebs:1"));
        assertEquals("public.ecr.aws/x/y:latest", EksClusterManager.containerdImageName("public.ecr.aws/x/y"));
    }
}

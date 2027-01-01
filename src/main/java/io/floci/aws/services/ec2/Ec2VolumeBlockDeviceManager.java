package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerBuilder;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerLiveness;
import io.floci.aws.core.common.docker.ContainerSpec;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.core.common.docker.LocallyBuiltHelperImage;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.services.ec2.model.VolumeAttachment;
import io.floci.core.docker.ContainerDetector;
import io.floci.core.docker.ContainerExec;
import io.floci.core.docker.ContainerTeardown;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Manages backing files and block device attachments for EC2 EBS volumes.
 *
 * <p>EBS volumes are backed by raw files on persistent storage. When attached to a running
 * instance container (which runs privileged), a Linux kernel loop device is bound to the
 * backing file via a lightweight helper container, and the corresponding device node is
 * created inside the target container at the requested path.
 */
@ApplicationScoped
public class Ec2VolumeBlockDeviceManager implements ContainerTeardown, Resettable {

    private static final Logger LOG = Logger.getLogger(Ec2VolumeBlockDeviceManager.class);
    private static final String HELPER_NETWORK_MODE = "none";
    private static final int DEFAULT_TIMEOUT_SECONDS = 30;

    /** The helper image Floci builds itself, from {@link #HELPER_DOCKERFILE}, when it is the one configured. */
    static final String LOCAL_HELPER_IMAGE = "floci/ec2-volume-helper:local";
    static final String HELPER_DOCKERFILE = "/docker/ec2-volume-helper.Dockerfile";
    /** That Dockerfile's base, the helper when the build fails: volumes keep working, snapshots hold no data. */
    static final String HELPER_BASE_IMAGE = "alpine:3.21";

    private final DockerClient dockerClient;
    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final EmulatorConfig config;

    private final Map<String, String> activeLoopDevices = new ConcurrentHashMap<>();
    private final AtomicBoolean shuttingDown = new AtomicBoolean();
    /** Whether each helper container has zstd, asked once per container: its image does not change. */
    private final Map<String, Boolean> zstdByHelper = new ConcurrentHashMap<>();
    /**
     * Volume id to the container of the instance it is attached to, as EC2 reported it for the process shutdown; null
     * until it does, when which loop devices are in use is unknown.
     */
    private volatile Map<String, String> attachedAtShutdown;
    /** The volumes EC2 has records of, as it reported them for a teardown or a reset. */
    private volatile Set<String> storedVolumes = Set.of();
    /** The files of these records and what was in {@link #undeletedFiles} then, but for {@link #seededFiles}. */
    private volatile Set<String> storedFiles = Set.of();
    /** Whether these records end with the process, as EC2 reported it for its shutdown. */
    private volatile boolean forgottenAtShutdown;
    /** The files of the volumes and snapshots in seed files ({@link #seeded}). */
    private volatile Set<String> seededFiles = Set.of();
    /**
     * The files this process had the helper write and has not deleted, and those that a delete or a reset left behind.
     * A record may no longer name them.
     */
    private final Set<String> undeletedFiles = ConcurrentHashMap.newKeySet();

    private volatile Boolean dockerAvailableCached;
    private volatile long dockerAvailableCheckTime;
    /** ID of the most recent helper this process created or adopted. */
    private String checkedHelperId;

    @Inject
    public Ec2VolumeBlockDeviceManager(DockerClient dockerClient,
                                       ContainerBuilder containerBuilder,
                                       ContainerLifecycleManager lifecycleManager,
                                       ContainerDetector containerDetector,
                                       EmulatorConfig config) {
        this.dockerClient = dockerClient;
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.config = config;
    }

    /**
     * Checks if volume block device support is configured and Docker is reachable.
     */
    public boolean isAvailable() {
        if (!isConfigured() || dockerClient == null || lifecycleManager == null) {
            return false;
        }
        long now = System.currentTimeMillis();
        if (dockerAvailableCached != null && (now - dockerAvailableCheckTime) < 5000) {
            return dockerAvailableCached;
        }
        try {
            dockerClient.pingCmd().exec();
            dockerAvailableCached = true;
        } catch (Exception e) {
            dockerAvailableCached = false;
        }
        dockerAvailableCheckTime = now;
        return dockerAvailableCached;
    }

    private boolean isConfigured() {
        return config != null && config.services() != null && config.services().ec2() != null
                && config.services().ec2().volumeBlockDevices() && !config.services().ec2().mock();
    }

    /**
     * Creates a raw backing file for the given volume.
     */
    public void createVolume(String volumeId, int sizeGib) {
        if (!isAvailable()) {
            return;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} will be created on attach",
                    volumeId);
            return;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String rawFile = "/volumes/" + volumeId + ".raw";
        String cmd = "truncate -s " + effectiveSize + "G " + rawFile;
        ContainerExec.Result result = execInContainer(helperId, new String[]{"sh", "-c", cmd}, DEFAULT_TIMEOUT_SECONDS);
        remember(rawFile);
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to create backing file for volume {0}: {1}", volumeId, result.summary());
        }
    }

    private static final Pattern VALID_DEVICE_PATTERN =
            Pattern.compile("^(/dev/)?[a-zA-Z0-9/_-]+$");

    /**
     * Shell helper function that finds loop devices backing a file across both BusyBox
     * losetup (which outputs `/dev/loopX: 0 /path/file`) and util-linux losetup
     * (which supports {@code losetup -j} and formats {@code losetup -a} as {@code /dev/loopX: [dev]:ino (/path/file)}).
     */
    private static final String SHELL_LOOP_FINDER =
            "find_loops() {\n"
            + "  f=\"$1\"\n"
            + "  if losetup -j \"$f\" >/dev/null 2>&1; then\n"
            + "    losetup -j \"$f\" 2>/dev/null | cut -d: -f1\n"
            + "  else\n"
            + "    losetup -a 2>/dev/null | grep -E \"[ (]$f[) ]?$\" | cut -d: -f1\n"
            + "  fi\n"
            + "}\n";

    private final Object loopAllocationLock = new Object();

    /**
     * Deletes the volume's backing file and releases any associated loop device. A {@link #seeded} volume keeps its file.
     */
    public boolean deleteVolume(String volumeId) {
        if (volumeId == null) {
            return false;
        }
        if (!isAvailable()) {
            return deleted(rawFile(volumeId), false);
        }
        return withVolumeLock(volumeId, () -> {
            String rawFile = rawFile(volumeId);
            String helperId = ensureHelperContainer();
            if (helperId == null) {
                LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} could not be deleted",
                        volumeId);
                return deleted(rawFile, false);
            }
            String script = SHELL_LOOP_FINDER
                    + "raw=\"$1\"\n"
                    + "while true; do\n"
                    + "  loop=$(find_loops \"$raw\" | head -n1)\n"
                    + "  [ -n \"$loop\" ] || break\n"
                    + "  losetup -d \"$loop\" 2>/dev/null || break\n"
                    + "done\n"
                    + (seededFiles.contains(rawFile) ? "" : "rm -f \"$raw\" \"$raw.part\" \"$raw.src\"");
            ContainerExec.Result result = execInContainer(helperId,
                    new String[]{"sh", "-c", script, "delete", rawFile}, DEFAULT_TIMEOUT_SECONDS);
            activeLoopDevices.remove(volumeId);
            return deleted(rawFile, result.exitCode() == 0);
        });
    }

    private static String rawFile(String volumeId) {
        return "/volumes/" + volumeId + ".raw";
    }

    /** Remembers {@code file} for the next reset while it is not {@code deleted}. */
    private boolean deleted(String file, boolean deleted) {
        if (deleted) {
            undeletedFiles.remove(file);
        } else {
            remember(file);
        }
        return deleted;
    }

    /**
     * Remembers {@code file} to be deleted, but for a {@link #seeded} one, and none with block devices off. For a file
     * just written it is called after the write, so a reset that runs meanwhile leaves the file to the next one.
     */
    private void remember(String file) {
        if (isConfigured() && !seededFiles.contains(file)) {
            undeletedFiles.add(file);
        }
    }

    private static final class RefCountedLock {
        private final ReentrantLock lock = new ReentrantLock();
        private final AtomicInteger refCount = new AtomicInteger(1);
    }

    private final ConcurrentHashMap<String, RefCountedLock> volumeLocks = new ConcurrentHashMap<>();

    private <T> T withVolumeLock(String volumeId, Supplier<T> action) {
        if (volumeId == null) {
            return action.get();
        }
        RefCountedLock refLock = volumeLocks.compute(volumeId, (k, v) -> {
            if (v == null) {
                return new RefCountedLock();
            }
            v.refCount.incrementAndGet();
            return v;
        });
        refLock.lock.lock();
        try {
            return action.get();
        } finally {
            refLock.lock.unlock();
            volumeLocks.computeIfPresent(volumeId, (k, v) -> {
                if (v.refCount.decrementAndGet() <= 0) {
                    return null;
                }
                return v;
            });
        }
    }

    /**
     * Resizes the volume's raw backing file and refreshes any associated loop device.
     */
    public boolean resizeVolume(String volumeId, int sizeGib) {
        if (!isAvailable() || volumeId == null) {
            return false;
        }
        return withVolumeLock(volumeId, () -> {
            String helperId = ensureHelperContainer();
            if (helperId == null) {
                LOG.warnv("EC2 volume helper container unavailable; backing file for volume {0} could not be resized",
                        volumeId);
                return false;
            }
            int effectiveSize = sizeGib > 0 ? sizeGib : 8;
            String rawFile = "/volumes/" + volumeId + ".raw";
            String script = SHELL_LOOP_FINDER
                    + "raw=\"$1\"\n"
                    + "size=\"$2\"\n"
                    + "cur_bytes=$(stat -c %s \"$raw\" 2>/dev/null || echo 0)\n"
                    + "target_bytes=$((size * 1024 * 1024 * 1024))\n"
                    + "truncated=0\n"
                    + "if [ \"$cur_bytes\" -lt \"$target_bytes\" ]; then\n"
                    + "  truncate -s \"${size}G\" \"$raw\" || exit 1\n"
                    + "  truncated=1\n"
                    + "fi\n"
                    + "for loop in $(find_loops \"$raw\"); do\n"
                    + "  minor=$(echo \"$loop\" | sed 's/[^0-9]*//g')\n"
                    + "  if [ -n \"$minor\" ] && [ ! -b \"$loop\" ]; then\n"
                    + "    mknod \"$loop\" b 7 \"$minor\" 2>/dev/null || true\n"
                    + "  fi\n"
                    + "  if ! losetup -c \"$loop\"; then\n"
                    + "    if [ \"$truncated\" -eq 1 ]; then\n"
                    + "      if [ \"$cur_bytes\" -gt 0 ]; then\n"
                    + "        truncate -s \"$cur_bytes\" \"$raw\" 2>/dev/null || true\n"
                    + "      else\n"
                    + "        rm -f \"$raw\" 2>/dev/null || true\n"
                    + "      fi\n"
                    + "      for rloop in $(find_loops \"$raw\"); do\n"
                    + "        losetup -c \"$rloop\" 2>/dev/null || true\n"
                    + "      done\n"
                    + "    fi\n"
                    + "    exit 2\n"
                    + "  fi\n"
                    + "done";
            ContainerExec.Result result = execInContainer(helperId,
                    new String[]{"sh", "-c", script, "resize", rawFile, String.valueOf(effectiveSize)},
                    DEFAULT_TIMEOUT_SECONDS);
            remember(rawFile);
            if (result.exitCode() == 1) {
                LOG.warnv("Failed to resize backing file for volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            if (result.exitCode() == 2) {
                LOG.warnv("Failed to refresh loop device for volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            if (result.exitCode() != 0) {
                LOG.warnv("Failed to resize volume {0}: {1}", volumeId, result.summary());
                return false;
            }
            return true;
        });
    }

    /** Where a snapshot's copy of its volume's data is kept: {@code <snapshot id>.raw.zst} under it. */
    static final String SNAPSHOT_DIRECTORY = "/volumes/snapshots";

    /**
     * The zstd command compressing a volume's data, read from descriptor 3, into a snapshot's file: level 3 on every
     * core, which turns a volume's unused space, all zeros, into next to nothing.
     */
    private static final String SHELL_COMPRESS = "zstd -q -T0 -3 -c <&3";

    /**
     * The zstd command writing a snapshot's file, read from descriptor 3, back as a volume's data: sparse, so the
     * zeros the volume held stay holes and cost no space.
     */
    private static final String SHELL_EXPAND = "zstd -q -d --sparse -c <&3";

    /** Shell command telling whether the helper can compress: an image without zstd keeps snapshots without data. */
    static final String SHELL_HAS_ZSTD = "command -v zstd >/dev/null";

    /**
     * The longest a copy of a volume of {@code sizeGib} may run: generous next to the few seconds a GiB takes, so only a
     * copy that hangs is stopped.
     */
    static int copyTimeoutSeconds(int sizeGib) {
        return 60 + 30 * Math.max(sizeGib, 1);
    }

    /**
     * Whether a snapshot can hold its volume's data: the helper is up and has zstd, which every snapshot's file is
     * written with. A helper image without it (one configured in place of Floci's own) keeps snapshots without data,
     * as they are with volume block devices off; that is logged once.
     */
    public boolean copiesSnapshotData() {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        return zstdByHelper.computeIfAbsent(helperId, id -> {
            boolean hasZstd = execInContainer(id, new String[]{"sh", "-c", SHELL_HAS_ZSTD},
                    DEFAULT_TIMEOUT_SECONDS).exitCode() == 0;
            if (!hasZstd) {
                LOG.warnv("EC2 volume helper image {0} has no zstd: EBS snapshots keep no data",
                        config.services().ec2().volumeHelperImage());
            }
            return hasZstd;
        });
    }

    /** Starts the helper container now, when it is not running, so a later quick exec does not wait on it. */
    public void prepareHelper() {
        if (isAvailable()) {
            ensureHelperContainer();
        }
    }

    /**
     * Pins what snapshot {@code snapshotId} is to copy, in the CreateSnapshot call, so a DeleteVolume before the copy
     * starts does not take it away: a hard link to volume {@code volumeId}'s backing file. A launch volume that has yet
     * to get the data of snapshot {@code sourceSnapshotId} gives that data instead: its own pin of it, else the
     * snapshot's file, else its own file, where a copy that just ended put it. Nothing is pinned for a volume with no
     * backing file yet, which has only zeros.
     *
     * @return whether the source is pinned, or there was none to pin; false when the link failed (storage that allows
     *         none), so the snapshot is failed rather than later read from a file a delete may have taken
     */
    public boolean pinForSnapshot(String volumeId, String sourceSnapshotId, String snapshotId) {
        // A pin's name says what it holds: .src a volume's data, .src.zst a snapshot's file, already compressed.
        String file = snapshotFile(snapshotId);
        String raw = file + ".src";
        String compressed = raw + ".zst";
        if (sourceSnapshotId == null) {
            return pin("snapshot " + snapshotId, file, raw, "/volumes/" + volumeId + ".raw");
        }
        // Last the volume's own file: the copy may have put the data in, and taken its pin, just now.
        return pin("snapshot " + snapshotId, file, compressed, "/volumes/" + volumeId + ".raw.src",
                compressed, snapshotFile(sourceSnapshotId), raw, "/volumes/" + volumeId + ".raw");
    }

    /**
     * Pins snapshot {@code snapshotId}'s data for volume {@code volumeId}, in the call that makes the volume, so a
     * DeleteSnapshot before the copy starts does not take it away: a hard link the copy reads instead. Where the storage
     * allows no link the copy reads the snapshot itself, which the caller then holds.
     *
     * @return whether it pinned the data, or the snapshot has no file; false when the link failed or there is no helper
     */
    public boolean pinForRestore(String snapshotId, String volumeId) {
        return pin("volume " + volumeId, rawFile(volumeId), "/volumes/" + volumeId + ".raw.src",
                snapshotFile(snapshotId));
    }

    /**
     * {@link #pinForRestore} for every volume a launch makes from a snapshot, keyed by volume ID, in one exec: a launch
     * pins under a lock DeleteSnapshot takes, which a call per volume would hold the longer.
     *
     * @return whether it pinned them all; false when a link failed or there is no helper
     */
    public boolean pinForRestores(Map<String, String> snapshotIdsByVolumeId) {
        if (snapshotIdsByVolumeId.isEmpty()) {
            return true;
        }
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        String script = "while [ $# -ge 2 ]; do\n"
                + "  pin=\"$1\"; src=\"$2\"; shift 2\n"
                + "  mkdir -p \"${pin%/*}\" || exit 1\n"
                + "  [ -f \"$src\" ] || continue\n"
                + "  ln -f \"$src\" \"$pin\" || exit 1\n"
                + "done";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "pins"));
        snapshotIdsByVolumeId.forEach((volumeId, snapshotId) -> {
            command.add("/volumes/" + volumeId + ".raw.src");
            command.add(snapshotFile(snapshotId));
        });
        ContainerExec.Result result = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        snapshotIdsByVolumeId.keySet().forEach(volumeId -> remember(rawFile(volumeId)));
        if (result.exitCode() != 0) {
            LOG.warnv("Could not pin the data to copy for volumes {0}; their copies read the snapshots themselves: {1}",
                    snapshotIdsByVolumeId.keySet(), result.summary());
            return false;
        }
        return true;
    }

    /**
     * Links the first of {@code pinsAndSources}' sources that exists (pairs: the pin, then its source) as its pin. The
     * pin goes with {@code file}, beside which it lies.
     *
     * @return whether it linked one, or none of the sources exists; false when a link failed or there is no helper
     */
    private boolean pin(String owner, String file, String... pinsAndSources) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        String script = "while [ $# -ge 2 ]; do\n"
                + "  pin=\"$1\"; f=\"$2\"; shift 2\n"
                + "  [ -f \"$f\" ] || continue\n"
                + "  mkdir -p \"${pin%/*}\" || exit 1\n"
                + "  ln -f \"$f\" \"$pin\"\n"
                + "  exit\n"
                + "done";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "pin"));
        command.addAll(List.of(pinsAndSources));
        ContainerExec.Result result = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        remember(file);
        if (result.exitCode() != 0) {
            LOG.warnv("Could not pin the data to copy for {0}: {1}", owner, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Copies volume {@code volumeId}'s data into snapshot {@code snapshotId}'s file, as a sparse file: from what
     * {@link #pinForSnapshot} pinned, else from snapshot {@code sourceSnapshotId}'s file for a launch volume yet to get
     * its data, else from the volume's backing file, read through a descriptor opened first so a delete while the copy runs does
     * not cut it short. The copy is written beside the file and renamed once
     * whole, so the file is either missing or complete. A volume with no backing file (one never attached since it was
     * created without the helper) has only zeros, and so has its snapshot. The copy is not frozen in time: what an
     * instance writes to the volume while it runs may or may not be in it.
     *
     * @return whether the snapshot's file is complete
     */
    public boolean snapshotVolume(String volumeId, String sourceSnapshotId, String snapshotId, int sizeGib) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; snapshot {0} of volume {1} holds no data",
                    snapshotId, volumeId);
            return false;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String script = "dst=\"$1\"; shift\n"
                + "part=\"$dst.part\"; pin=\"$dst.src\"\n"
                + "mkdir -p \"${dst%/*}\" || exit 1\n"
                + "rm -f \"$part\"\n"
                // The pin, else the first source that exists. A volume's data (a pin named .src, a backing file
                // named .raw) is compressed; a snapshot's file, or a volume's pin of one, is already.
                + "src=\n"
                + "for f in \"$pin.zst\" \"$pin\" \"$@\"; do [ -f \"$f\" ] && { src=\"$f\"; break; }; done\n"
                + "if [ -z \"$src\" ]; then\n"
                // Only zeros: an empty file, which a restore grows to the volume's size.
                + "  : | zstd -q -c > \"$part\" || exit 1\n"
                + "else\n"
                + "  exec 3< \"$src\" || exit 1\n"
                + "  case \"$src\" in\n"
                + "    \"$pin\"|*.raw) " + SHELL_COMPRESS + " > \"$part\" ;;\n"
                + "    *) cat <&3 > \"$part\" ;;\n"
                + "  esac || { rm -f \"$part\" \"$pin\" \"$pin.zst\"; exit 1; }\n"
                + "fi\n"
                + "rm -f \"$pin\" \"$pin.zst\"\n"
                + "mv -f \"$part\" \"$dst\"";
        List<String> args = new ArrayList<>(List.of(snapshotFile(snapshotId)));
        if (sourceSnapshotId != null) {
            args.add(snapshotFile(sourceSnapshotId));
        }
        args.add("/volumes/" + volumeId + ".raw");
        ContainerExec.Result result = runCopy(helperId, script, "snapshot", effectiveSize,
                args.toArray(String[]::new));
        remember(snapshotFile(snapshotId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to copy volume {0} into snapshot {1}: {2}", volumeId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Writes snapshot {@code snapshotId}'s data as volume {@code volumeId}'s backing file, sparse, grown to
     * {@code sizeGib} when the snapshot is smaller: from what {@link #pinForRestore} pinned, else from the snapshot's
     * file, read through a descriptor opened first so a DeleteSnapshot while it runs does not cut it short. Written
     * beside the backing file and renamed once whole. With {@code keepExisting}, for a launch volume, a backing file
     * that appeared meanwhile (an attach elsewhere created one, which a loop device may hold) is kept, and the copy
     * fails; otherwise it is replaced, so the volume must not be attached.
     *
     * @return whether the volume's backing file now holds the snapshot's data
     */
    public boolean restoreVolume(String snapshotId, String volumeId, int sizeGib, boolean keepExisting) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; volume {0} could not be restored from snapshot {1}",
                    volumeId, snapshotId);
            return false;
        }
        int effectiveSize = sizeGib > 0 ? sizeGib : 8;
        String script = "snap=\"$1\"; dst=\"$2\"; size=\"$3\"\n"
                + "part=\"$dst.part\"; pin=\"$dst.src\"\n"
                + "rm -f \"$part\"\n"
                + "[ -f \"$pin\" ] && snap=\"$pin\"\n"
                + "exec 3< \"$snap\" || exit 1\n"
                + SHELL_EXPAND + " > \"$part\" || { rm -f \"$part\" \"$pin\"; exit 1; }\n"
                + "[ \"$(stat -c %s \"$part\")\" -ge $((size * 1073741824)) ] || truncate -s \"${size}G\" \"$part\""
                + " || { rm -f \"$part\" \"$pin\"; exit 1; }\n"
                + "rm -f \"$pin\"\n"
                + "if [ \"$4\" = keep ]; then\n"
                // A link fails, at once, on a file that exists; storage without links falls back to a check.
                + "  if ln \"$part\" \"$dst\" 2>/dev/null; then rm -f \"$part\"; exit 0; fi\n"
                + "  [ -e \"$dst\" ] && { rm -f \"$part\"; exit 3; }\n"
                + "fi\n"
                + "mv -f \"$part\" \"$dst\"";
        ContainerExec.Result result = runCopy(helperId, script, "restore", effectiveSize,
                snapshotFile(snapshotId), "/volumes/" + volumeId + ".raw", String.valueOf(effectiveSize),
                keepExisting ? "keep" : "replace");
        remember(rawFile(volumeId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to restore volume {0} from snapshot {1}: {2}", volumeId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Gives snapshot {@code snapshotId} the data of {@code sourceSnapshotId}, for CopySnapshot. A snapshot's file never
     * changes once written, so the copy is a hard link to it where the storage allows one, and a sparse copy elsewhere.
     * The caller reports its end ({@link #snapshotCopyEnded}).
     *
     * @return whether the copy's file is complete
     */
    public boolean copySnapshotData(String sourceSnapshotId, String snapshotId, int sizeGib) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; snapshot {0} could not be copied", sourceSnapshotId);
            return false;
        }
        String script = "src=\"$1\"; dst=\"$2\"\n"
                + "[ -f \"$src\" ] || exit 1\n"
                + "ln -f \"$src\" \"$dst\" 2>/dev/null && exit 0\n"
                + "cat \"$src\" > \"$dst.part\" && mv -f \"$dst.part\" \"$dst\" && exit 0\n"
                + "rm -f \"$dst.part\"\n"
                + "exit 1";
        ContainerExec.Result result = runCopy(helperId, script, "copy", sizeGib > 0 ? sizeGib : 8,
                snapshotFile(sourceSnapshotId), snapshotFile(snapshotId));
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to copy snapshot {0} into {1}: {2}", sourceSnapshotId, snapshotId, result.summary());
            return false;
        }
        return true;
    }

    /**
     * Hard-links snapshot {@code sourceSnapshotId}'s file as snapshot {@code snapshotId}'s, a snapshot's data never
     * changing: a quick exec. The caller reports its end ({@link #snapshotCopyEnded}).
     *
     * @return whether it linked; false where the storage allows no link, or there is no helper
     */
    public boolean linkSnapshotData(String sourceSnapshotId, String snapshotId) {
        if (!isAvailable()) {
            return false;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            return false;
        }
        ContainerExec.Result result = execInContainer(helperId, new String[]{"ln", "-f",
                snapshotFile(sourceSnapshotId), snapshotFile(snapshotId)}, DEFAULT_TIMEOUT_SECONDS);
        return result.exitCode() == 0;
    }

    /**
     * Tells that snapshot {@code snapshotId}, whose file {@link #linkSnapshotData} or {@link #copySnapshotData} wrote,
     * has its record by now, or gets none. A reset finds the file from then on: before, it would delete the file of a
     * record that is stored after it.
     */
    public void snapshotCopyEnded(String snapshotId) {
        remember(snapshotFile(snapshotId));
    }

    /**
     * Deletes snapshot {@code snapshotId}'s data, and any copy into it cut short, or pinned for it. A {@link #seeded}
     * snapshot keeps them.
     */
    public boolean deleteSnapshotData(String snapshotId) {
        if (snapshotId == null) {
            return false;
        }
        String file = snapshotFile(snapshotId);
        if (!isAvailable()) {
            return deleted(file, false);
        }
        if (seededFiles.contains(file)) {
            return true;
        }
        String helperId = ensureHelperContainer();
        if (helperId == null) {
            LOG.warnv("EC2 volume helper container unavailable; the data of snapshot {0} could not be deleted",
                    snapshotId);
            return deleted(file, false);
        }
        ContainerExec.Result result = execInContainer(helperId,
                new String[]{"rm", "-f", file, file + ".part", file + ".src", file + ".src.zst"},
                DEFAULT_TIMEOUT_SECONDS);
        if (result.exitCode() != 0) {
            LOG.warnv("Failed to delete the data of snapshot {0}: {1}", snapshotId, result.summary());
        }
        return deleted(file, result.exitCode() == 0);
    }

    private static String snapshotFile(String snapshotId) {
        return SNAPSHOT_DIRECTORY + "/" + snapshotId + ".raw.zst";
    }

    /** Runs copy {@code script} under BusyBox {@code timeout}, so a copy that hangs ends in the helper too. */
    private ContainerExec.Result runCopy(String helperId, String script, String name, int sizeGib, String... args) {
        int timeout = copyTimeoutSeconds(sizeGib);
        List<String> command = new ArrayList<>(List.of("timeout", String.valueOf(timeout), "sh", "-c", script, name));
        command.addAll(List.of(args));
        return execInContainer(helperId, command.toArray(String[]::new), timeout + DEFAULT_TIMEOUT_SECONDS);
    }

    /**
     * Attaches a volume to a target instance container as a block device.
     *
     * @return the device path inside the container if block device creation succeeded,
     *         or empty for intentional metadata-only tracking.
     * @throws AwsException if physical attachment is attempted but fails
     */
    public Optional<String> attachVolume(Volume volume, Instance instance, String requestedDevice) {
        if (!isAvailable()) {
            LOG.debugv("Volume block devices disabled or unavailable; skipping device creation for volume {0}",
                    volume.getVolumeId());
            return Optional.empty();
        }
        if (instance == null || requestedDevice == null || requestedDevice.isBlank()) {
            return Optional.empty();
        }
        if (!VALID_DEVICE_PATTERN.matcher(requestedDevice).matches() || requestedDevice.contains("..")) {
            LOG.warnv("Rejecting invalid device path {0} for volume {1}", requestedDevice, volume.getVolumeId());
            return Optional.empty();
        }

        if (instance.getState() != null && "stopped".equals(instance.getState().getName())) {
            return Optional.empty();
        }
        String targetContainerId = instance.getDockerContainerId();
        if (targetContainerId == null || targetContainerId.isBlank()) {
            LOG.warnv("Instance {0} has no Docker container ID; volume {1} attached as metadata only",
                    instance.getInstanceId(), volume.getVolumeId());
            return Optional.empty();
        }
        if (!lifecycleManager.isContainerRunning(targetContainerId)) {
            LOG.warnv("Container {0} for instance {1} is not running; volume {2} attached as metadata only",
                    targetContainerId, instance.getInstanceId(), volume.getVolumeId());
            return Optional.empty();
        }

        String helperId = ensureHelperContainer();
        if (helperId == null) {
            throw attachmentFailure(volume, instance, null, null, null, "Volume helper container unavailable");
        }

        int effectiveSize = volume.getSize() > 0 ? volume.getSize() : 8;
        String rawFile = "/volumes/" + volume.getVolumeId() + ".raw";
        String helperScript = SHELL_LOOP_FINDER
                + "file=\"$1\"\n"
                + "size=\"$2\"\n"
                + "[ -f \"$file\" ] || truncate -s \"${size}G\" \"$file\"\n"
                + "allocated=0\n"
                + "loop=$(find_loops \"$file\" | head -n1)\n"
                + "if [ -z \"$loop\" ]; then\n"
                + "  loop=$(losetup -f 2>/dev/null)\n"
                // util-linux appends " (lost)" when the free device has no node inside the helper.
                + "  loop=${loop%\" (lost)\"}\n"
                + "  if [ -n \"$loop\" ]; then\n"
                + "    minor=$(echo \"$loop\" | sed 's/[^0-9]*//g')\n"
                + "    if [ -n \"$minor\" ] && [ ! -b \"$loop\" ]; then\n"
                + "      mknod \"$loop\" b 7 \"$minor\" 2>/dev/null || true\n"
                + "    fi\n"
                + "    losetup \"$loop\" \"$file\" || exit 1\n"
                + "    allocated=1\n"
                + "  else\n"
                + "    exit 1\n"
                + "  fi\n"
                + "fi\n"
                // A reused loop detached while in use (an earlier release's shutdown, or a detach) goes at its last close.
                + "autoclear=0\n"
                + "if [ \"$allocated\" -eq 0 ]; then\n"
                + "  [ \"$(cat \"/sys/block/${loop##*/}/loop/autoclear\" 2>/dev/null)\" = 1 ] && autoclear=1\n"
                + "fi\n"
                + "echo \"$allocated $loop $autoclear\"";

        ContainerExec.Result helperResult;
        synchronized (loopAllocationLock) {
            helperResult = execInContainer(helperId,
                    new String[]{"sh", "-c", helperScript, "helper", rawFile, String.valueOf(effectiveSize)},
                    DEFAULT_TIMEOUT_SECONDS);
        }
        remember(rawFile);
        if (helperResult.exitCode() != 0) {
            throw attachmentFailure(volume, instance, null, null, null, helperResult.summary());
        }

        String[] allocation = helperResult.summary().split("\\s+");
        if (allocation.length != 3 || !("0".equals(allocation[0]) || "1".equals(allocation[0]))
                || !allocation[1].matches("/dev/loop[0-9]+")
                || !("0".equals(allocation[2]) || "1".equals(allocation[2]))) {
            throw attachmentFailure(volume, instance, null, null, null,
                    "Unexpected loop allocation: " + helperResult.summary());
        }
        String loopDev = allocation[1];
        String allocatedLoop = "1".equals(allocation[0]) ? loopDev : null;
        if ("1".equals(allocation[2])) {
            // The flag says only that the loop goes at its last close, not who set it.
            LOG.warnv("The reused loop device {0} of volume {1} on instance {2} is marked to be released when it is"
                    + " last closed, so the volume loses its device at the instance''s next unmount. An earlier"
                    + " Floci''s shutdown, or a detach while the volume was mounted, marks it this way. Stop the"
                    + " instance, or the EKS cluster it belongs to, and restart Floci so the volume gets a new loop"
                    + " device.",
                    loopDev, volume.getVolumeId(), instance.getInstanceId());
        }
        activeLoopDevices.put(volume.getVolumeId(), loopDev);

        String minorStr = loopDev.replaceAll("[^0-9]", "");
        String normalizedDevice = requestedDevice.startsWith("/") ? requestedDevice : "/dev/" + requestedDevice;

        String targetScript = "dev=\"$1\"\n"
                + "loop=\"$2\"\n"
                + "minor=\"$3\"\n"
                + "mkdir -p $(dirname \"$dev\")\n"
                + "if [ -e \"$dev\" ] || [ -L \"$dev\" ]; then\n"
                + "  rm -f \"$dev\"\n"
                + "fi\n"
                + "if [ -n \"$minor\" ]; then\n"
                + "  mknod \"$dev\" b 7 \"$minor\" 2>/dev/null || ln -sf \"$loop\" \"$dev\"\n"
                + "else\n"
                + "  ln -sf \"$loop\" \"$dev\"\n"
                + "fi\n"
                + "[ -b \"$dev\" ]";

        ContainerExec.Result targetResult = execInContainer(targetContainerId,
                new String[]{"sh", "-c", targetScript, "target", normalizedDevice, loopDev, minorStr},
                DEFAULT_TIMEOUT_SECONDS);
        if (targetResult.exitCode() != 0) {
            throw attachmentFailure(volume, instance, helperId, allocatedLoop, normalizedDevice, targetResult.summary());
        }

        LOG.infov("Attached volume {0} as block device {1} (loop device {2}) to instance {3}",
                volume.getVolumeId(), normalizedDevice, loopDev, instance.getInstanceId());
        return Optional.of(normalizedDevice);
    }

    /**
     * Detaches a volume block device from the target container and releases the loop device.
     */
    public void detachVolume(Volume volume, Instance instance, String requestedDevice) {
        if (!isAvailable()) {
            return;
        }
        if (instance != null && requestedDevice != null && !requestedDevice.isBlank()
                && VALID_DEVICE_PATTERN.matcher(requestedDevice).matches() && !requestedDevice.contains("..")) {
            String targetContainerId = instance.getDockerContainerId();
            if (targetContainerId != null && !targetContainerId.isBlank()
                    && lifecycleManager.isContainerRunning(targetContainerId)) {
                String normalizedDevice = requestedDevice.startsWith("/") ? requestedDevice : "/dev/" + requestedDevice;
                execInContainer(targetContainerId, new String[]{"rm", "-f", normalizedDevice}, DEFAULT_TIMEOUT_SECONDS);
            }
        }

        String helperId = ensureHelperContainer();
        if (helperId != null) {
            releaseVolumeLoops(helperId, volume);
        }
    }

    private AwsException attachmentFailure(Volume volume, Instance instance, String helperId,
                                           String allocatedLoop, String targetDevice, String reason) {
        LOG.warnv("Failed to attach volume {0} to instance {1}: {2}",
                volume.getVolumeId(), instance.getInstanceId(), reason);
        if (targetDevice != null) {
            ContainerExec.Result removed = execInContainer(instance.getDockerContainerId(),
                    new String[]{"rm", "-f", targetDevice}, DEFAULT_TIMEOUT_SECONDS);
            if (removed.exitCode() != 0) {
                LOG.warnv("Could not clean up device {0} for volume {1}: {2}",
                        targetDevice, volume.getVolumeId(), removed.summary());
            }
        }
        if (helperId != null && allocatedLoop != null) {
            ContainerExec.Result released = execInContainer(helperId,
                    new String[]{"losetup", "-d", allocatedLoop}, DEFAULT_TIMEOUT_SECONDS);
            if (released.exitCode() != 0) {
                LOG.warnv("Could not release newly allocated loop {0} for volume {1}: {2}",
                        allocatedLoop, volume.getVolumeId(), released.summary());
            } else {
                activeLoopDevices.remove(volume.getVolumeId(), allocatedLoop);
            }
        }
        return new AwsException("InternalError", "Could not attach volume '" + volume.getVolumeId()
                + "' to instance '" + instance.getInstanceId() + "'", 500);
    }

    private void releaseVolumeLoops(String helperId, Volume volume) {
        String script = SHELL_LOOP_FINDER
                + "raw=\"$1\"\n"
                + "failed=0\n"
                + "for loop in $(find_loops \"$raw\"); do\n"
                + "  losetup -d \"$loop\" || failed=1\n"
                + "done\n"
                + "exit $failed";
        ContainerExec.Result released = execInContainer(helperId,
                new String[]{"sh", "-c", script, "detach", "/volumes/" + volume.getVolumeId() + ".raw"},
                DEFAULT_TIMEOUT_SECONDS);
        if (released.exitCode() != 0) {
            LOG.warnv("Could not release loop devices for volume {0}: {1}", volume.getVolumeId(), released.summary());
        } else {
            activeLoopDevices.remove(volume.getVolumeId());
        }
    }

    /**
     * Restores block device nodes inside an instance container after it is started or restarted.
     */
    public void restoreInstanceVolumeDevices(Instance instance,
                                             List<VolumeAttachment> attachments,
                                             Function<String, Optional<Volume>> volumeLookup) {
        if (!isAvailable() || instance == null || attachments == null || attachments.isEmpty()) {
            return;
        }
        for (VolumeAttachment att : attachments) {
            Optional<Volume> volumeOpt = volumeLookup.apply(att.getVolumeId());
            if (volumeOpt.isPresent()) {
                try {
                    attachVolume(volumeOpt.get(), instance, att.getDevice());
                } catch (AwsException e) {
                    LOG.warnv("Could not restore volume {0} on instance {1}: {2}",
                            att.getVolumeId(), instance.getInstanceId(), e.getMessage());
                }
            }
        }
    }

    /**
     * Check the image and network mode once per helper ID. A helper we started with the base-image fallback
     * after a failed build can be reused.
     */
    private boolean adoptsHelper(InspectContainerResponse inspect) {
        String helperId = inspect.getId();
        if (helperId != null && helperId.equals(checkedHelperId)) {
            return true;
        }
        String wanted = config.services().ec2().volumeHelperImage();
        String found = inspect.getConfig() != null ? inspect.getConfig().getImage() : null;
        String networkMode = inspect.getHostConfig() == null ? null : inspect.getHostConfig().getNetworkMode();
        if (wanted != null && found != null && !wanted.equals(found)) {
            LOG.infov("Recreating EC2 volume helper {0} with image {1} (found {2})", inspect.getName(), wanted, found);
        } else if (!HELPER_NETWORK_MODE.equals(networkMode)) {
            LOG.infov("Recreating EC2 volume helper {0} with network mode {1} (found {2})",
                    inspect.getName(), HELPER_NETWORK_MODE, networkMode);
        } else {
            checkedHelperId = helperId;
            return true;
        }
        lifecycleManager.stopAndRemove(helperId, null, 0);
        return false;
    }

    private synchronized String ensureHelperContainer() {
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(helperName).exec();
            if (adoptsHelper(inspect)) {
                if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
                    return inspect.getId();
                }
                dockerClient.startContainerCmd(helperName).exec();
                return inspect.getId();
            }
        } catch (NotFoundException e) {
            // Container does not exist yet; proceed to create it
        } catch (Exception e) {
            LOG.warnv("Failed to inspect EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return null;
        }

        try {
            String helperImage = config.services().ec2().volumeHelperImage();
            try {
                LocallyBuiltHelperImage.ensureBuilt(dockerClient, containerBuilder, helperImage, LOCAL_HELPER_IMAGE,
                        HELPER_DOCKERFILE);
            } catch (RuntimeException e) {
                // Offline, or the package mirror is down: the base alone still backs volumes, only without zstd.
                LOG.warnv(e, "Could not build the EC2 volume helper image {0}, using {1}, so EBS snapshots keep no"
                        + " data", helperImage, HELPER_BASE_IMAGE);
                helperImage = HELPER_BASE_IMAGE;
            }
            ContainerBuilder.Builder builder = containerBuilder.newContainer(helperImage)
                    .withName(helperName)
                    .withPrivileged(true)
                    .withNetworkMode(HELPER_NETWORK_MODE)
                    .withEntrypoint(List.of("sleep", "2147483647"))
                    .withLabels(ContainerStorageHelper.defaultLabels(config))
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels("ec2", "volume-helper", "default", "global"));

            if (ContainerStorageHelper.isNamedVolumeMode(config)) {
                String volumeName = ContainerStorageHelper.dockerName(config, "ec2-volumes");
                ContainerStorageHelper.applyNamedVolume(builder, lifecycleManager, volumeName, "/volumes");
            } else {
                String hostPath = ContainerStorageHelper.hostResourcePath(config, "ec2", "volumes")
                        .toAbsolutePath().toString();
                ContainerStorageHelper.ensureHostDir(containerDetector, hostPath);
                builder.withBind(hostPath, "/volumes");
            }

            ContainerSpec spec = builder.build();
            checkedHelperId = lifecycleManager.createAndStart(spec).containerId();
            return checkedHelperId;
        } catch (Exception e) {
            LOG.warnv("Failed to create and start EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return null;
        }
    }

    /** Marks the coming teardown as the process shutdown, not a reset or nuke (see {@link #stopManagedContainers}). */
    @Override
    public void beginShutdown() {
        shuttingDown.set(true);
    }

    /**
     * Runs after EC2's own teardown, which stops the instance containers it does not keep running: a loop device is
     * held by the instance a volume is attached to, so whether it is still in use is known only once they have stopped.
     */
    @Override
    public int teardownOrder() {
        return 1;
    }

    /**
     * Tells the coming process shutdown which container each attached volume's instance runs in, so the loop devices
     * of the instances still running when it releases them are kept (see {@link #stopManagedContainers}).
     */
    public void attachedAtShutdown(Map<String, String> volumeContainers) {
        attachedAtShutdown = Map.copyOf(volumeContainers);
    }

    /**
     * Names the volumes and snapshots whose records EC2 keeps in memory but read from seed files
     * ({@code floci.storage.memory.load-on-start}) at its start. The files still name them when the process ends, and the
     * next one that reads them finds their storage, so this one never deletes it.
     */
    public void seeded(Collection<String> volumeIds, Collection<String> snapshotIds) {
        seededFiles = files(volumeIds, snapshotIds).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells the coming teardown or reset which volumes and snapshots EC2 has records of. Every Floci on the Docker host
     * without a resource namespace of its own keeps its files in the same Docker volume, and an ID is all that tells
     * whose a file is: only the loop devices of these are released, and a reset deletes only their files and those this
     * process has left by now. What it writes later can have a record that outlives the reset.
     */
    public void stored(Collection<String> volumeIds, Collection<String> snapshotIds) {
        storedVolumes = Set.copyOf(volumeIds);
        storedFiles = Stream.concat(files(volumeIds, snapshotIds).filter(file -> !seededFiles.contains(file)),
                undeletedFiles.stream()).collect(Collectors.toUnmodifiableSet());
    }

    /**
     * Tells the coming process shutdown that the records of the volumes and snapshots ({@link #stored}) end with the
     * process. No later one can find these again, so their storage goes with them (see {@link #stopManagedContainers}).
     */
    public void forgottenAtShutdown() {
        forgottenAtShutdown = true;
    }

    /**
     * Removes the helper container on shutdown and on a state reset. The helper is looked up by name, so one left
     * behind by an earlier process is collected too, and the next volume operation recreates it. Only a process
     * shutdown that ends the records, see below, creates one here and deletes backing files; a reset deletes its own
     * in {@link #clear}. The loop devices released are those of the volumes EC2 has records of ({@link #stored}).
     *
     * <p>On the process shutdown, the loop device of a volume attached to an instance still running (an EKS node
     * kept running with its cluster) stays bound: detaching a device in use only marks it to be released when it is
     * last closed, so the instance's next unmount would release it, and its device node, which a restarted Floci
     * points at the same loop device, would then reach nothing. The restart finds it bound and reuses it. A container
     * whose state Docker could not tell counts as running, and a shutdown EC2 sent no list of attachments for keeps
     * every loop device: one left bound is reused, one released while in use is lost.
     *
     * <p>The process shutdown also deletes the storage of the volumes and snapshots whose records end with it
     * ({@link #forgottenAtShutdown}), but for the volumes still in use and the {@link #seeded} ones. Other files can be
     * an earlier run's, which kept its records, or another Floci's. A cluster's own node still runs here and stops soon
     * after. A volume it has open lasts that long: the kernel keeps the loop device and the data of its deleted file
     * until the last close. Where this process wrote files and there is no helper, one is created to delete them.
     */
    @Override
    public synchronized void stopManagedContainers() {
        if (!isAvailable()) {
            return;
        }
        boolean inventoryUnknown = shuttingDown.get() && attachedAtShutdown == null;
        boolean deletesFiles = shuttingDown.get() && forgottenAtShutdown && !inventoryUnknown;
        if (deletesFiles && !undeletedFiles.isEmpty()) {
            // Another Floci's shutdown removes the helper that both use.
            ensureHelperContainer();
        }
        String helperName = ContainerStorageHelper.resourceName(config, "ec2", null, "volume-helper");
        InspectContainerResponse helper;
        try {
            helper = dockerClient.inspectContainerCmd(helperName).exec();
        } catch (NotFoundException e) {
            LOG.debugv("No EC2 volume helper container {0} to remove", helperName);
            return;
        } catch (Exception e) {
            LOG.warnv("Failed to inspect EC2 volume helper container {0}: {1}", helperName, e.getMessage());
            return;
        }
        if (inventoryUnknown) {
            LOG.warn("EC2 reported no attached volumes for the shutdown, so every loop device is kept");
        }
        if (!inventoryUnknown && Boolean.TRUE.equals(helper.getState().getRunning())) {
            // One pass per file: a loop device something still holds open is only marked to be
            // released on its last close and stays listed, so retrying it until it disappears would
            // spin. Every loop is tried, and one that would not detach fails the script so it is
            // reported.
            String script = SHELL_LOOP_FINDER
                    + "failed=0\n"
                    + "for f in \"$@\"; do\n"
                    + "  [ -f \"$f\" ] || continue\n"
                    + "  for loop in $(find_loops \"$f\"); do\n"
                    + "    losetup -d \"$loop\" 2>/dev/null || { echo \"could not detach $loop from $f\"; failed=1; }\n"
                    + "  done\n"
                    + "done\n"
                    + "exit $failed";
            Set<String> releasable = new TreeSet<>(storedVolumes);
            List<String> inUse = volumesInUseAtShutdown();
            for (String volumeId : inUse) {
                LOG.infov("EC2 volume {0} keeps its loop device: its instance is running, or Docker could not tell",
                        volumeId);
                releasable.remove(volumeId);
            }
            List<String> released = releasable.stream().map(Ec2VolumeBlockDeviceManager::rawFile).toList();
            if (deletesFiles) {
                undeletedFiles.addAll(storedFiles);
                inUse.forEach(volumeId -> undeletedFiles.remove(rawFile(volumeId)));
                deleteFiles(helper.getId(), undeletedFiles);
                released = released.stream().filter(seededFiles::contains).toList();
            }
            if (!released.isEmpty()) {
                List<String> command = new ArrayList<>(List.of("sh", "-c", script, "release"));
                command.addAll(released);
                ContainerExec.Result result = execInContainer(helper.getId(),
                        command.toArray(String[]::new), DEFAULT_TIMEOUT_SECONDS);
                if (result.exitCode() != 0) {
                    LOG.warnv("Failed to release loop devices before removing EC2 volume helper container {0}: {1}",
                            helperName, result.summary());
                }
            }
        }
        // The helper only sleeps and would ignore SIGTERM as PID 1, so do not wait on a graceful stop.
        lifecycleManager.stopAndRemove(helper.getId(), null, 0);
        activeLoopDevices.clear();
    }

    /**
     * On the process shutdown, the volumes attached to an instance whose container Docker does not report stopped or
     * gone; else none. Each container is probed once, however many volumes it holds.
     */
    private List<String> volumesInUseAtShutdown() {
        Map<String, String> attached = attachedAtShutdown;
        if (!shuttingDown.get() || attached == null) {
            return List.of();
        }
        Map<String, ContainerLiveness> liveness = new HashMap<>();
        List<String> inUse = new ArrayList<>();
        attached.forEach((volumeId, containerId) -> {
            if (liveness.computeIfAbsent(containerId, lifecycleManager::probeContainer) != ContainerLiveness.NOT_RUNNING) {
                inUse.add(volumeId);
            }
        });
        inUse.sort(null);
        return inUse;
    }

    private ContainerExec.Result execInContainer(String containerId, String[] cmd, int timeoutSeconds) {
        try {
            return ContainerExec.runMerged(dockerClient, containerId, cmd, timeoutSeconds);
        } catch (RuntimeException e) {
            return new ContainerExec.Result(-1, "", Objects.requireNonNullElse(e.getMessage(), e.toString()), false);
        }
    }

    /**
     * Deletes the storage of the volumes and snapshots EC2 had records of when the reset began ({@link #stored}), and
     * what this process had left without a record by then. Any other file stays, as it can be another Floci's or that of
     * a volume made since, and so does a {@link #seeded} one.
     */
    @Override
    public void clear() {
        activeLoopDevices.clear();
        // The records are gone, so the next reset finds here what this one cannot delete.
        Set<String> files = storedFiles;
        files.forEach(this::remember);
        storedVolumes = Set.of();
        storedFiles = Set.of();
        if (files.isEmpty() || !isAvailable()) {
            return;
        }
        String helperId = ensureHelperContainer();
        if (helperId != null) {
            deleteFiles(helperId, files);
            // The helper was only needed to delete the files, so a reset ends as a shutdown does:
            // without one.
            lifecycleManager.stopAndRemove(helperId, null, 0);
        }
    }

    private static Stream<String> files(Collection<String> volumeIds, Collection<String> snapshotIds) {
        return Stream.concat(volumeIds.stream().map(Ec2VolumeBlockDeviceManager::rawFile),
                snapshotIds.stream().map(Ec2VolumeBlockDeviceManager::snapshotFile));
    }

    /**
     * Deletes {@code undeleted}, of {@link #undeletedFiles}, with a copy cut short and what one was to read. A file whose
     * loop device does not detach stays, as nothing could find that device again.
     */
    private void deleteFiles(String helperId, Collection<String> undeleted) {
        List<String> files = undeleted.stream().sorted().toList();
        if (files.isEmpty()) {
            return;
        }
        String script = SHELL_LOOP_FINDER
                + "failed=0\n"
                + "for f in \"$@\"; do\n"
                + "  if [ -f \"$f\" ]; then\n"
                + "    for loop in $(find_loops \"$f\"); do\n"
                + "      losetup -d \"$loop\" 2>/dev/null"
                + " || { echo \"could not detach $loop from $f\"; failed=1; continue 2; }\n"
                + "    done\n"
                + "  fi\n"
                + "  rm -f \"$f\" \"$f.part\" \"$f.src\" \"$f.src.zst\" || failed=1\n"
                + "done\n"
                + "exit $failed";
        List<String> command = new ArrayList<>(List.of("sh", "-c", script, "delete"));
        command.addAll(files);
        ContainerExec.Result deleted = execInContainer(helperId, command.toArray(String[]::new),
                DEFAULT_TIMEOUT_SECONDS);
        if (deleted.exitCode() == 0) {
            undeletedFiles.removeAll(files);
        } else {
            LOG.warnv("Failed to delete the storage of EC2 volumes and snapshots: {0}", deleted.summary());
        }
    }
}

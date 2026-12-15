package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.core.storage.StorageBackend;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Which instances hold this host's GPU devices, kept so that a launch does not read every stored
 * instance to find them.
 *
 * <p>The devices themselves stay on each instance's stored record, which is the only place they
 * are written. This class remembers no more than which records to read: it is filled from the
 * stored instances the first time it is asked after a start, a launch adds the instances it
 * stores, and a record that turns out to hold nothing any more is dropped the next time it is
 * read. A record listed here that holds nothing costs one lookup; a record that holds devices and
 * is not listed would let them be given out twice, which is why a launch adds its instances under
 * the lock it stores them under and nothing else removes one without reading it first.
 *
 * <p>Whether a container is gone, and what an older container was given, only the daemon can
 * say. That is asked in {@link #settle()}, before a launch takes its locks, and written to the
 * records; {@link #held()}, under the lock, reads the records and never waits on Docker.
 */
final class Ec2GpuDeviceHolds {

    /**
     * What is held when a launch asks.
     *
     * @param devices the devices recorded on each instance that holds any, by instance id
     * @param unidentified the ids of the instances that hold devices which could not be told
     */
    record Held(Map<String, List<String>> devices, Set<String> unidentified) {
        static Held none() {
            return new Held(Map.of(), Set.of());
        }
    }

    private record Holder(String accountId, String key) {
    }

    private final StorageBackend<String, Instance> instances;
    private final String defaultAccountId;
    private final Ec2ContainerManager containerManager;
    private final Ec2InstanceTypeCatalog catalog;
    private final Set<Holder> holders = new LinkedHashSet<>();
    private boolean loaded;

    Ec2GpuDeviceHolds(StorageBackend<String, Instance> instances, String defaultAccountId,
                      Ec2ContainerManager containerManager, Ec2InstanceTypeCatalog catalog) {
        this.instances = instances;
        this.defaultAccountId = defaultAccountId;
        this.containerManager = containerManager;
        this.catalog = catalog;
    }

    /**
     * Notes that the instance just stored under {@code key} was given devices. Called where the
     * instance was stored, so the account is the one the store wrote it under.
     */
    synchronized void add(String key) {
        String accountId = instances instanceof AccountAwareStorageBackend<Instance> aware
                ? aware.accountId() : defaultAccountId;
        holders.add(new Holder(accountId, key));
    }

    /** Starts over from the stored instances, for when the store was replaced underneath. */
    synchronized void forgetAll() {
        holders.clear();
        loaded = false;
    }

    /**
     * Does what needs the daemon, so that {@link #held()} needs none: tries again to remove the
     * container of each terminated instance that still holds devices, and asks the container of
     * each live GPU instance with no devices recorded which it was given, recording the answer on
     * the instance. Such an instance was started before Floci recorded devices, or while it did
     * not choose them.
     *
     * <p>Call it before taking the launch lock. Every launch waits on that lock, so nothing under
     * it may wait on Docker.
     */
    void settle() {
        for (Holder holder : holders()) {
            Optional<Instance> stored = AccountAwareStorageBackend.readInAccount(instances, holder.accountId(),
                    holder.key());
            if (stored.isPresent() && !settle(holder, stored.get())) {
                drop(holder);
            }
        }
    }

    private synchronized void drop(Holder holder) {
        holders.remove(holder);
    }

    /** @return false when the instance's container is found to have been given no GPU */
    private boolean settle(Holder holder, Instance instance) {
        List<String> recorded;
        boolean cannotSay;
        boolean terminated;
        synchronized (instance) {
            if (instance.getState() == null) {
                return true;
            }
            recorded = instance.getGpuDevices();
            cannotSay = instance.isGpuDevicesUnidentified();
            terminated = "terminated".equals(instance.getState().getName());
        }
        if (terminated) {
            if (recorded != null || cannotSay) {
                // Clears what the instance holds, on its record too, once the container is gone.
                containerManager.releaseGpuDevicesOfLeftover(instance);
            }
            return true;
        }
        if (recorded != null) {
            return true;
        }
        Optional<List<String>> given = containerManager.gpuDevicesOfContainer(instance);
        List<String> named = given.filter(devices -> !devices.isEmpty()).orElse(null);
        boolean changed;
        synchronized (instance) {
            // Terminated while the daemon was asked: its teardown has settled what it holds, and
            // an answer from before that must not be written over it.
            if (instance.getGpuDevices() != null || instance.getState() == null
                    || "terminated".equals(instance.getState().getName())) {
                return true;
            }
            changed = named != null || instance.isGpuDevicesUnidentified() != given.isEmpty();
            instance.setGpuDevices(named);
            instance.setGpuDevicesUnidentified(given.isEmpty());
        }
        if (changed) {
            // Stored, so that a restart finds the devices, or that they could not be told.
            AccountAwareStorageBackend.putInAccount(instances, holder.accountId(), holder.key(), instance);
        }
        return given.isEmpty() || named != null;
    }

    /**
     * What is held now, read from the stored records alone: call {@link #settle()} first, outside
     * the launch lock, and this under it. A terminated instance that still has devices recorded
     * has a container that could not be removed, and holds them until it can. A live GPU instance
     * with none recorded holds devices that cannot be identified, unless {@link #settle()} found
     * that its container has none.
     */
    synchronized Held held() {
        if (!loaded) {
            load();
        }
        Map<String, List<String>> devices = new LinkedHashMap<>();
        Set<String> unidentified = new LinkedHashSet<>();
        for (Holder holder : List.copyOf(holders)) {
            Optional<Instance> stored = AccountAwareStorageBackend.readInAccount(instances, holder.accountId(),
                    holder.key());
            if (stored.isEmpty() || !read(stored.get(), devices, unidentified)) {
                holders.remove(holder);
            }
        }
        return new Held(devices, unidentified);
    }

    /**
     * Whether the record of a terminated instance has to stay, because it is all that says devices
     * are still taken: its container, which was given them, could not be removed. The removal is
     * tried again here. The sweep that removes old terminated records asks before it removes one.
     */
    boolean keepsRecord(Instance instance) {
        boolean holds;
        synchronized (instance) {
            holds = instance.getGpuDevices() != null || instance.isGpuDevicesUnidentified();
        }
        return holds && !containerManager.releaseGpuDevicesOfLeftover(instance);
    }

    private synchronized List<Holder> holders() {
        if (!loaded) {
            load();
        }
        return List.copyOf(holders);
    }

    /** @return false when the instance holds nothing, so it need not be read again */
    private boolean read(Instance instance, Map<String, List<String>> devices, Set<String> unidentified) {
        List<String> recorded;
        boolean cannotSay;
        boolean terminated;
        synchronized (instance) {
            if (instance.getState() == null) {
                return false;
            }
            recorded = instance.getGpuDevices();
            cannotSay = instance.isGpuDevicesUnidentified();
            terminated = "terminated".equals(instance.getState().getName());
        }
        if (recorded != null) {
            devices.put(instance.getInstanceId(), List.copyOf(recorded));
            return true;
        }
        if (cannotSay) {
            unidentified.add(instance.getInstanceId());
            return true;
        }
        if (terminated) {
            return false;
        }
        // A live GPU instance whose container has not been asked yet: settle() drops it from the
        // list when its container turns out to have no GPU.
        unidentified.add(instance.getInstanceId());
        return true;
    }

    private void load() {
        for (AccountAwareStorageBackend.AccountEntry<Instance> entry
                : AccountAwareStorageBackend.entriesInEveryAccount(instances, defaultAccountId, key -> true)) {
            Instance instance = entry.value();
            if (instance == null || instance.getState() == null) {
                continue;
            }
            // A cluster node's copy is a view of an instance another service runs, with no
            // container of its own here.
            if (instance.isClusterNodeCopy()) {
                continue;
            }
            boolean live = !"terminated".equals(instance.getState().getName());
            if (instance.getGpuDevices() != null || instance.isGpuDevicesUnidentified()
                    || (live && catalog.gpuCount(instance.getInstanceType()).orElse(0) > 0)) {
                holders.add(new Holder(entry.accountId(), entry.key()));
            }
        }
        loaded = true;
    }
}

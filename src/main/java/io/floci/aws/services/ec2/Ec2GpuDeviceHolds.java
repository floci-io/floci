package io.floci.aws.services.ec2;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.core.storage.StorageBackend;

import java.util.HashSet;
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
 */
final class Ec2GpuDeviceHolds {

    /**
     * What is held when a launch asks.
     *
     * @param devices the devices recorded on each instance that holds any, by instance id
     * @param unidentified how many GPUs each instance holds whose devices could not be told, by
     *                     instance id
     */
    record Held(Map<String, List<String>> devices, Map<String, Integer> unidentified) {
        static Held none() {
            return new Held(Map.of(), Map.of());
        }
    }

    private record Holder(String accountId, String key) {
    }

    private final StorageBackend<String, Instance> instances;
    private final String defaultAccountId;
    private final Ec2ContainerManager containerManager;
    private final Ec2InstanceTypeCatalog catalog;
    private final Set<Holder> holders = new LinkedHashSet<>();
    /** The holders whose container could not say which devices it has, when last asked. */
    private final Set<Holder> unidentifiedHolders = new HashSet<>();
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
        unidentifiedHolders.clear();
        loaded = false;
    }

    /**
     * The devices held now. A terminated instance still listed has a container that could not be
     * removed, so its removal is tried again here and its devices count as held until it succeeds.
     * A live GPU instance with no devices recorded was started before Floci recorded them, or
     * while it did not choose them; its container is asked which devices it was given, and they
     * are recorded on the instance when it can say.
     */
    synchronized Held held() {
        if (!loaded) {
            load();
        }
        Map<String, List<String>> devices = new LinkedHashMap<>();
        Map<String, Integer> unidentified = new LinkedHashMap<>();
        for (Holder holder : List.copyOf(holders)) {
            Optional<Instance> stored = AccountAwareStorageBackend.readInAccount(instances, holder.accountId(),
                    holder.key());
            if (stored.isEmpty() || !read(holder, stored.get(), devices, unidentified)) {
                holders.remove(holder);
                unidentifiedHolders.remove(holder);
            }
        }
        return new Held(devices, unidentified);
    }

    /**
     * Whether the record of a terminated instance has to stay, because it is all that says devices
     * are still taken: its container could not be removed, which is tried again here, or could
     * not say which devices it has and is not established gone. The sweep that removes old
     * terminated records asks before it removes one.
     */
    synchronized boolean keepsRecord(String accountId, String key, Instance instance) {
        if (instance.getGpuDevices() != null) {
            return !containerManager.releaseGpuDevicesOfLeftover(instance);
        }
        if (!unidentifiedHolders.contains(new Holder(accountId, key))) {
            return false;
        }
        Optional<List<String>> given = containerManager.gpuDevicesOfContainer(instance);
        return given.isEmpty() || !given.get().isEmpty();
    }

    /** @return false when the instance holds nothing, so it need not be read again */
    private boolean read(Holder holder, Instance instance, Map<String, List<String>> devices,
                         Map<String, Integer> unidentified) {
        List<String> recorded;
        boolean terminated;
        synchronized (instance) {
            if (instance.getState() == null) {
                return false;
            }
            recorded = instance.getGpuDevices();
            terminated = "terminated".equals(instance.getState().getName());
        }
        if (recorded != null) {
            if (terminated && containerManager.releaseGpuDevicesOfLeftover(instance)) {
                return false;
            }
        } else if (terminated && !unidentifiedHolders.contains(holder)) {
            // Its devices were cleared when its container was removed.
            return false;
        } else {
            // Asked of a terminated instance too when its container could not say before: it has
            // no record to clear, so only its container being gone shows that it holds nothing.
            Optional<List<String>> given = containerManager.gpuDevicesOfContainer(instance);
            if (given.isEmpty()) {
                unidentifiedHolders.add(holder);
                unidentified.put(instance.getInstanceId(), catalog.gpuCount(instance.getInstanceType()).orElse(0));
                return true;
            }
            unidentifiedHolders.remove(holder);
            if (given.get().isEmpty()) {
                return false;
            }
            recorded = given.get();
            synchronized (instance) {
                instance.setGpuDevices(recorded);
            }
            AccountAwareStorageBackend.putInAccount(instances, holder.accountId(), holder.key(), instance);
        }
        devices.put(instance.getInstanceId(), List.copyOf(recorded));
        return true;
    }

    private void load() {
        for (AccountAwareStorageBackend.AccountEntry<Instance> entry
                : AccountAwareStorageBackend.entriesInEveryAccount(instances, defaultAccountId, key -> true)) {
            Instance instance = entry.value();
            if (instance == null || instance.getState() == null) {
                continue;
            }
            boolean live = !"terminated".equals(instance.getState().getName());
            if (instance.getGpuDevices() != null
                    || live && catalog.gpuCount(instance.getInstanceType()).orElse(0) > 0) {
                holders.add(new Holder(entry.accountId(), entry.key()));
            }
        }
        loaded = true;
    }
}

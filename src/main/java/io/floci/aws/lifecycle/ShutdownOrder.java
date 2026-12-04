package io.floci.aws.lifecycle;

/**
 * The phases of the emulator's shutdown, as {@link ShutdownHook#shutdownOrder()} values in ascending order.
 *
 * <p>Each phase owns the values from its constant up to the next one. {@code EmulatorLifecycle}'s own steps sit at
 * fixed values ({@link #STORAGE_FLUSH}, {@link #CONTAINER_TEARDOWN_PREPARE}, {@link #CONTAINER_TEARDOWN},
 * {@link #STORAGE_SHUTDOWN}, and offsets of 10 inside {@link #SERVERS}), so a hook placed with these constants runs
 * at a known point relative to them. Steps inside a phase are spaced by 10 to leave room for later ones.
 */
public final class ShutdownOrder {

    /** Consumers that read a backend and checkpoint into storage: they stop first, so the flush holds their last checkpoint. */
    public static final int STREAM_CONSUMERS = 1_000;

    /** Writes persisted state to disk before any slow teardown, so a SIGKILL during teardown loses nothing. */
    public static final int STORAGE_FLUSH = 2_000;

    /** Marks the shutdown on every container teardown and prepares them, so no new containers start. */
    public static final int CONTAINER_TEARDOWN_PREPARE = 3_000;

    /** Background work and the side servers containers call into, stopped once no new containers start. */
    public static final int SERVERS = 4_000;

    /** Proxies in front of sidecar containers, stopped before the containers behind them. */
    public static final int SIDECAR_PROXIES = 5_000;

    /** Sidecar containers that back a resource, such as a database or a broker. */
    public static final int SIDECAR_CONTAINERS = 6_000;

    /** Containers that serve the emulator as a whole rather than one resource, such as a registry or a UI. */
    public static final int SHARED_CONTAINERS = 7_000;

    /** Stops the containers bound to the process (warm pools, tasks, instances), before the final storage shutdown. */
    public static final int CONTAINER_TEARDOWN = 8_000;

    /** Backends that state is read from and written to, stopped once nothing uses them. */
    public static final int BACKENDS = 9_000;

    /** Stops the flush schedulers and writes whatever the steps before it changed. Always last. */
    public static final int STORAGE_SHUTDOWN = 10_000;

    private ShutdownOrder() {
    }
}

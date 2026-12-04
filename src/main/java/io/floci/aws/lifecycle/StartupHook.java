package io.floci.aws.lifecycle;

/**
 * A step a service adds to the emulator's startup, so {@link EmulatorLifecycle} starts it without depending on it.
 *
 * <p>{@code EmulatorLifecycle.onStart} merges every {@code StartupHook} bean with its own steps (boot hooks,
 * storage load, state recovery, backends, stream consumers, side servers, readiness) and runs them all in
 * ascending {@link #startupOrder()}. The order is the only thing that places a hook: CDI lists beans in no stable
 * order. {@link StartupOrder} names the phases and the positions of the lifecycle's own steps; a hook takes a value
 * inside its phase, distinct from every other step. Two steps of one order run by {@link #startupHookName()}, which
 * keeps a tie deterministic but is not a way to order them.
 *
 * <p>A hook decides for itself whether it has anything to do, such as when its service is disabled, and handles
 * its own failures: an exception that leaves {@link #onStartup()} fails the startup, as a failing step of the
 * lifecycle's own does, so a hook whose failure must not stop the emulator catches and logs it.
 *
 * <p>{@code EmulatorLifecycle} reads {@link #startupOrder()} and {@link #startupHookName()} of every hook before
 * the first step runs, which creates the hook's bean ahead of the storage load. A service whose creation reads its
 * stores or starts work therefore registers through a small bean that defers to it, so the service is still
 * created by the call {@link #onStartup()} makes, at the hook's place in the startup.
 */
public interface StartupHook {

    /** What this hook starts, such as {@code "MemoryDB runtime"}; it names the step, it is not logged. */
    String startupHookName();

    /** Where this hook runs among the startup steps, ascending; see {@link StartupOrder}. */
    int startupOrder();

    /** Starts what the hook owns. Runs once, on the StartupEvent, on the boot thread. */
    void onStartup();
}

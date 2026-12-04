package io.floci.aws.lifecycle;

/**
 * A step a service adds to the emulator's shutdown, so {@link EmulatorLifecycle} stops it without depending on it.
 *
 * <p>{@code EmulatorLifecycle.onStop} merges every {@code ShutdownHook} bean with its own steps (stream consumers,
 * storage flush, container teardown, storage shutdown) and runs them all in ascending {@link #shutdownOrder()}.
 * The order is the only thing that places a hook: CDI lists beans in no stable order. {@link ShutdownOrder} names
 * the phases and the positions of the lifecycle's own steps; a hook takes a value inside its phase, distinct from
 * every other step. Two steps of one order run by {@link #shutdownHookName()}, which keeps a tie deterministic but
 * is not a way to order them.
 *
 * <p>Each hook runs in isolation: an exception from {@link #onShutdown()} is logged as
 * {@code Shutdown cleanup failed for <name>} and the remaining steps still run. {@code EmulatorLifecycle} reads
 * {@link #shutdownOrder()} and {@link #shutdownHookName()} once, before the first step runs, so they must be cheap
 * and must not depend on anything a step stops.
 */
public interface ShutdownHook {

    /** The resource this hook stops, as it appears in the shutdown log, such as {@code "RDS proxy"}. */
    String shutdownHookName();

    /** Where this hook runs among the shutdown steps, ascending; see {@link ShutdownOrder}. */
    int shutdownOrder();

    /** Stops the resource. Runs once, on the ShutdownEvent, after the HTTP server has stopped taking requests. */
    void onShutdown();
}

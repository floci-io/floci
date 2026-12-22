package io.floci.aws.lifecycle;

import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.quarkus.arc.Arc;
import io.quarkus.runtime.Application;
import io.quarkus.runtime.Quarkus;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.main.LaunchResult;
import io.quarkus.test.junit.main.QuarkusMainLauncher;
import io.quarkus.test.junit.main.QuarkusMainTest;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.is;

/**
 * With every container-backed service switched off, no service calls Docker at shutdown either: the
 * teardown that runs when Floci stops lists and removes nothing on the daemon. The test starts Floci,
 * stops it once it has started, and looks at the Docker calls made from then on.
 */
@QuarkusMainTest
@QuarkusTestResource(value = ContainerServicesOffShutdownIntegrationTest.StopOnceStartedResource.class,
        restrictToAnnotatedClass = true)
class ContainerServicesOffShutdownIntegrationTest {

    /**
     * {@link ContainerServicesOffResource}, which also stops Floci as soon as it has started and
     * injects the Docker calls made since into the test's {@code Supplier<List<String>>} field. The
     * test runs in another class loader than Floci and this resource, so it gets them as JDK types.
     */
    public static class StopOnceStartedResource extends ContainerServicesOffResource {

        private volatile int startedCalls = -1;
        /** The request line prefix of Floci's inspection of its own container, or null when it runs in none. */
        private volatile String ownInspect;
        private Thread stopper;

        @Override
        public Map<String, String> start() {
            Map<String, String> overrides = super.start();
            stopper = Thread.ofVirtual().name("stop-once-started").start(this::stopOnceStarted);
            return overrides;
        }

        @Override
        public void inject(TestInjector testInjector) {
            testInjector.injectIntoFields((Supplier<List<String>>) this::shutdownCalls,
                    new TestInjector.MatchesType(Supplier.class));
        }

        @Override
        public void stop() {
            stopper.interrupt();
            super.stop();
        }

        private void stopOnceStarted() {
            try {
                while (Application.currentApplication() == null || !Application.currentApplication().isStarted()) {
                    Thread.sleep(50);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            ownInspect = Arc.container().instance(CurrentContainerNetworkResolver.class).get().resolveContainerId()
                    .map(id -> "GET /containers/" + id + "/json ").orElse(null);
            startedCalls = recorder().requests().size();
            Quarkus.asyncExit(0);
        }

        /**
         * The calls made since Floci started, but Floci's inspection of its own container, which its
         * DNS server makes for its address when Floci runs in one, whatever the services.
         */
        private List<String> shutdownCalls() {
            if (startedCalls < 0) {
                return List.of("(Floci stopped before it had started)");
            }
            List<String> requests = recorder().requests();
            return requests.subList(startedCalls, requests.size()).stream()
                    .filter(request -> ownInspect == null || !request.startsWith(ownInspect))
                    .toList();
        }
    }

    Supplier<List<String>> shutdownCalls;

    @Test
    void shutdownMakesNoDockerCallWhenEveryContainerServiceIsOff(QuarkusMainLauncher launcher) {
        LaunchResult result = launcher.launch();

        assertThat(result.getErrorOutput(), result.exitCode(), is(0));
        assertThat(shutdownCalls.get(), empty());
    }
}

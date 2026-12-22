package io.floci.aws.lifecycle;

import io.floci.aws.core.common.docker.CurrentContainerNetworkResolver;
import io.floci.aws.testing.DockerApiRecorder;
import io.quarkus.test.common.QuarkusTestResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.empty;

/**
 * With every container-backed service switched off, no service calls Docker at startup: none lists,
 * reconciles or removes containers or networks on the daemon Floci is pointed at. The startup steps
 * have all run before the test does, and with ECS off no periodic work is started that could call
 * later, so the calls are checked once.
 */
@QuarkusTest
@QuarkusTestResource(value = ContainerServicesOffResource.class, restrictToAnnotatedClass = true)
class ContainerServicesOffStartupIntegrationTest {

    DockerApiRecorder recorder;

    @Inject
    CurrentContainerNetworkResolver currentContainer;

    @Test
    void startupMakesNoDockerCallWhenEveryContainerServiceIsOff() {
        assertThat(serviceCalls(), empty());
    }

    /**
     * The calls made, but Floci's inspection of its own container, which its DNS server makes for its
     * address when Floci runs in one, whatever the services.
     */
    private List<String> serviceCalls() {
        Optional<String> ownInspect = currentContainer.resolveContainerId()
                .map(id -> "GET /containers/" + id + "/json ");
        return recorder.requests().stream()
                .filter(request -> ownInspect.isEmpty() || !request.startsWith(ownInspect.get()))
                .toList();
    }
}

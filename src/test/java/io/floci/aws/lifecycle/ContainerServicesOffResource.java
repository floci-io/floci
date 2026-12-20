package io.floci.aws.lifecycle;

import io.floci.aws.testing.DockerApiRecorder;
import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

/**
 * Every container-backed service switched off but those a subclass keeps on, at their shipped
 * defaults rather than the test defaults that mock them, and the Docker host pointed at a
 * {@link DockerApiRecorder}, injected into the test's {@code DockerApiRecorder} field. The services
 * are those {@link DockerAvailabilityReport} names as needing Docker, by their configuration keys.
 */
public class ContainerServicesOffResource implements QuarkusTestResourceLifecycleManager {

    /** The configuration keys of the services {@link DockerAvailabilityReport} names without their dash. */
    private static final Map<String, String> DASHED_KEYS = Map.of(
            "timestreaminfluxdb", "timestream-influxdb", "kinesisanalytics", "kinesis-analytics");

    /** The {@code floci.services.<key>} of each container-backed service. */
    private static final List<String> CONTAINER_SERVICES = Stream.concat(
                    DockerAvailabilityReport.METADATA_ONLY.stream(), DockerAvailabilityReport.FAIL_ON_USE.stream())
            .map(service -> DASHED_KEYS.getOrDefault(service, service))
            .toList();

    /** The services the test defaults mock, which run against Docker at their shipped default. */
    private static final List<String> MOCKED_BY_TEST_DEFAULTS = List.of(
            "msk", "amazonmq", "kinesis-analytics", "athena", "opensearch", "ec2", "ecs", "eks", "mwaa",
            "timestream-influxdb");

    private DockerApiRecorder recorder;

    /** The services kept on; none here. */
    protected List<String> enabledServices() {
        return List.of();
    }

    /** The recorder the Docker host points at, once {@link #start()} has run. */
    protected DockerApiRecorder recorder() {
        return recorder;
    }

    @Override
    public Map<String, String> start() {
        try {
            recorder = new DockerApiRecorder();
        } catch (IOException e) {
            throw new IllegalStateException("Cannot start the Docker API recorder", e);
        }
        Map<String, String> overrides = new HashMap<>();
        overrides.put("floci.docker.docker-host", recorder.dockerHost());
        for (String service : CONTAINER_SERVICES) {
            overrides.put("floci.services." + service + ".enabled",
                    Boolean.toString(enabledServices().contains(service)));
        }
        for (String service : MOCKED_BY_TEST_DEFAULTS) {
            overrides.put("floci.services." + service + ".mock", "false");
        }
        overrides.put("floci.services.ec2.vpc-networks.enabled", "true");
        return overrides;
    }

    @Override
    public void inject(TestInjector testInjector) {
        testInjector.injectIntoFields(recorder, new TestInjector.MatchesType(DockerApiRecorder.class));
    }

    @Override
    public void stop() {
        if (recorder != null) {
            try {
                recorder.close();
            } catch (IOException e) {
                throw new IllegalStateException("Cannot stop the Docker API recorder", e);
            }
        }
    }
}

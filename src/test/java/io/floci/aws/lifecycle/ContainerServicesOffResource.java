package io.floci.aws.testing;

import io.quarkus.test.common.QuarkusTestResourceLifecycleManager;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Every container-backed service switched off but those a subclass keeps on, at their shipped
 * defaults rather than the test defaults that mock them, and the Docker host pointed at a
 * {@link DockerApiRecorder}, injected into the test's {@code DockerApiRecorder} field. The services
 * are those {@code DockerAvailabilityReport} names as needing Docker, by their configuration keys.
 */
public class ContainerServicesOffResource implements QuarkusTestResourceLifecycleManager {

    /** The {@code floci.services.<key>} of each container-backed service. */
    public static final List<String> CONTAINER_SERVICES = List.of(
            "rds", "elasticache", "memorydb", "opensearch", "neptune", "docdb", "msk", "eks",
            "timestream-influxdb", "ec2", "lambda", "ecs", "codebuild", "batch", "sagemaker", "appsync", "pipes",
            "mwaa", "amazonmq", "kinesis-analytics", "redshift", "redshift-serverless", "rds-data", "athena", "ecr",
            "codeartifact", "verifiedpermissions");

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

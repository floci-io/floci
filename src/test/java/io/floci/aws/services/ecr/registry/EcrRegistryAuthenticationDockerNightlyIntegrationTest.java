package io.floci.aws.services.ecr.registry;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.core.command.WaitContainerResultCallback;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.docker.ContainerLifecycleManager;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SidecarContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The ECR backing registry takes only Floci's own requests: a container on the registry's own network that starts an
 * upload on it is refused without Floci's credential, the same upload with it starts, and Floci's own push and pull
 * through its registry data plane still work.
 */
@QuarkusTest
@TestProfile(SidecarContainersProfile.class)
@EnabledIfSystemProperty(named = "nightly.checks.enabled", matches = "true")
class EcrRegistryAuthenticationDockerNightlyIntegrationTest {

    private static final String CT = "application/x-amz-json-1.1";
    private static final String PREFIX = "AmazonEC2ContainerRegistry_V20150921.";
    private static final String DOCKER_MANIFEST = "application/vnd.docker.distribution.manifest.v2+json";
    /** The exit status {@link #startUploadFrom} gives for a request the registry refused with 401. */
    private static final int REFUSED = 41;

    @Inject
    DockerClient dockerClient;

    @Inject
    ContainerLifecycleManager lifecycleManager;

    @Inject
    EcrRegistryManager registryManager;

    @Inject
    EmulatorConfig config;

    @ConfigProperty(name = "floci.services.ecr.registry-image")
    String registryImage;

    @BeforeAll
    static void requireDocker() {
        SidecarContainersProfile.requireDockerAndImage("floci.services.ecr.registry-image");
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void theRegistryTakesOnlyFlocisOwnRequests() {
        String repository = "backend-network/" + UUID.randomUUID().toString().substring(0, 8);
        given().header("X-Amz-Target", PREFIX + "CreateRepository").contentType(CT)
                .body("{\"repositoryName\":\"" + repository + "\"}")
                .when().post("/").then().statusCode(200);

        // Floci's own push, through its data plane: a config blob, then a manifest naming it.
        String path = "/v2/000000000000/us-east-1/" + repository;
        byte[] imageConfig = "{\"architecture\":\"amd64\",\"os\":\"linux\"}".getBytes(StandardCharsets.UTF_8);
        String configDigest = "sha256:" + Digests.sha256Hex(imageConfig);
        String upload = given().when().post(path + "/blobs/uploads/").then().statusCode(202)
                .extract().header("Location");
        given().urlEncodingEnabled(false).contentType("application/octet-stream").body(imageConfig)
                .when().put(upload + (upload.contains("?") ? "&" : "?") + "digest=" + configDigest)
                .then().statusCode(201);
        String manifest = """
                {
                  "schemaVersion": 2,
                  "mediaType": "%s",
                  "config": {"mediaType": "application/vnd.docker.container.image.v1+json", "size": %d, "digest": "%s"},
                  "layers": []
                }""".formatted(DOCKER_MANIFEST, imageConfig.length, configDigest);
        String manifestDigest = "sha256:" + Digests.sha256Hex(manifest.getBytes(StandardCharsets.UTF_8));
        given().contentType(DOCKER_MANIFEST).body(manifest).when().put(path + "/manifests/latest")
                .then().statusCode(201);

        // Floci's own pull, through its data plane.
        given().accept(DOCKER_MANIFEST).when().get(path + "/manifests/latest").then().statusCode(200)
                .header("Docker-Content-Digest", manifestDigest);

        // The registry's address on the network it is on.
        String registry = lifecycleManager.findByName(ContainerStorageHelper.dockerName(config, "ecr-registry"))
                .orElseThrow().getId();
        InspectContainerResponse inspected = dockerClient.inspectContainerCmd(registry).exec();
        Map.Entry<String, ContainerNetwork> attachment = inspected.getNetworkSettings().getNetworks().entrySet()
                .iterator().next();
        String network = attachment.getKey();
        String address = attachment.getValue().getIpAddress();

        // A container beside it is refused without Floci's credential; with it, the same request starts an upload.
        assertEquals(REFUSED, startUploadFrom(network, address, null),
                "the registry did not refuse an upload without Floci's credential");
        assertEquals(0, startUploadFrom(network, address, registryManager.httpClient().authorization().orElseThrow()),
                "the control with Floci's credential on " + network + " did not start an upload");
    }

    /**
     * The exit status of a container on {@code network} starting a blob upload on the registry at {@code address},
     * with {@code authorization} when not null: 0 for an upload started, {@value #REFUSED} for a 401, another for
     * anything else, such as no route to the registry.
     */
    private int startUploadFrom(String network, String address, String authorization) {
        String header = authorization == null ? "" : "--header 'Authorization: " + authorization + "' ";
        String script = "out=$(wget -q -T 3 -O /dev/null --post-data= " + header + "'http://" + address
                + ":5000/v2/000000000000/us-east-1/probe/blobs/uploads/' 2>&1) && exit 0; "
                + "case \"$out\" in *401*) exit " + REFUSED + ";; esac; exit 1";
        String id = dockerClient.createContainerCmd(registryImage)
                .withHostConfig(HostConfig.newHostConfig().withNetworkMode(network))
                .withEntrypoint("sh")
                .withCmd("-c", script)
                .exec().getId();
        try {
            dockerClient.startContainerCmd(id).exec();
            return dockerClient.waitContainerCmd(id).exec(new WaitContainerResultCallback())
                    .awaitStatusCode(60, TimeUnit.SECONDS);
        } finally {
            dockerClient.removeContainerCmd(id).withForce(true).exec();
        }
    }
}

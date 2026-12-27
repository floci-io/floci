package io.floci.aws.services.emr;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.exception.NotFoundException;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerStorageHelper;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What the images Floci makes for EMR clusters out of other images share: a release's ({@link EmrReleaseImages}), a
 * cluster's bootstrap ({@link EmrBootstrapRunner}) and a server's beside a primary node ({@link EmrClusterStorage}).
 */
final class EmrMadeImages {

    private static final String SERVICE = "emr";

    private EmrMadeImages() {
    }

    /**
     * The labels of an image Floci makes for EMR clusters, of {@code component}: EMR's, and the deployment's that made
     * it, as on what Floci's sweeps look for. A map of its own, which a caller may add to.
     */
    static Map<String, String> labels(EmulatorConfig config, String component) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put(ContainerStorageHelper.SERVICE_LABEL, SERVICE);
        labels.put(ContainerStorageHelper.COMPONENT_LABEL, component);
        labels.put(ContainerStorageHelper.OWNER_LABEL, ContainerStorageHelper.ownerIdentity(config));
        return labels;
    }

    /**
     * The user an image made out of the image {@code imageId} runs as: that image's own, as a commit of a container that
     * ran as root would run as root otherwise, or root where it names none.
     */
    static String user(DockerClient docker, String imageId) {
        String user = docker.inspectImageCmd(imageId).exec().getConfig().getUser();
        return user == null || user.isBlank() ? "root" : user;
    }

    /** The id of the image {@code image}, a repository and a tag, where the Docker daemon has it, else null. */
    static String existing(DockerClient docker, String image) {
        try {
            return docker.inspectImageCmd(image).exec().getId();
        } catch (NotFoundException e) {
            return null;
        }
    }
}

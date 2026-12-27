package io.floci.aws.core.common.docker;

/**
 * Makes the images containers are created from present on the Docker daemon.
 */
public interface ImageProvider {

    /**
     * Makes the image present for the daemon's own platform, pulling it at most once per process.
     *
     * @return the id of the local image the reference names
     */
    String ensureImageExists(String imageUri);

    /** Whether {@link #ensureImageExists(String)} would pull the image: the daemon has none for its own platform. */
    boolean needsPull(String imageUri);

    /**
     * Makes the image present for a platform, pulling it at most once per process and platform.
     *
     * @param platform the Docker platform, such as {@code linux/amd64}, or null for the daemon's own
     * @return the id of the local image the reference names
     */
    String ensureImageExists(String imageUri, String platform);

    /**
     * Resolves the image a container launch runs, pulling it as the policy says.
     *
     * @param platform the Docker platform the launch runs, or null for the daemon's own
     */
    LaunchImage resolveForLaunch(String imageUri, ImagePullPolicy policy, String platform);
}

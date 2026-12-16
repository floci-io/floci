package io.floci.aws.core.common.docker;

/**
 * The image a launch resolved a reference to.
 *
 * @param imageId the immutable id of the image the launch runs
 * @param manifestDigest the image's manifest digest in the repository it was named by, null when
 *        the image was never pulled from or pushed to that repository (a locally built image)
 */
public record LaunchImage(String imageId, String manifestDigest) {}

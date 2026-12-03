package io.floci.aws.core.common.docker;

/**
 * How a container launch resolves its image: whether it pulls, and what it falls back to when the
 * pull fails. The values mirror the ECS agent's {@code ECS_IMAGE_PULL_BEHAVIOR}, and ECS reads
 * {@code floci.services.ecs.image-pull-behavior} straight into this type.
 */
public enum ImagePullPolicy {
    /** Pull on every launch; when the pull fails, run the cached image if there is one. */
    DEFAULT,
    /** Pull on every launch; when the pull fails, the launch fails. */
    ALWAYS,
    /**
     * Pull when Floci has not pulled the image since it started or the cached image is gone;
     * otherwise run the cached image.
     */
    ONCE,
    /** Pull only when there is no cached image. */
    PREFER_CACHED
}

package io.floci.aws.core.common.docker;

/**
 * The shell line a container runs to make its mounts shared before it hands over to its own program. Docker starts a
 * container with its mounts private; a host that boots normally has them shared, so a mount made under one of them, by a
 * CSI node plugin or a CNI plugin, propagates. {@code mount --make-rshared /} restores that, then {@code exec} gives the
 * program the container's PID and arguments.
 */
public final class SharedMounts {

    private SharedMounts() {
    }

    /**
     * A POSIX {@code sh -c} script making every mount shared, then running {@code program} with the script's arguments.
     * A failed mount is written to stderr rather than swallowed, naming {@code whatBreaks}, so a later failure that
     * depends on it can be traced back here.
     *
     * @param program    the program to exec, with its full path
     * @param whatBreaks what may not work when the mount fails, ending the warning
     */
    public static String thenExec(String program, String whatBreaks) {
        return "mount --make-rshared / || echo 'floci: WARN: mount --make-rshared / failed; " + whatBreaks
                + "' >&2; exec " + program + " \"$@\"";
    }
}

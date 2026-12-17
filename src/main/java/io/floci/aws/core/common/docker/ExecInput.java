package io.floci.aws.core.common.docker;

/**
 * Hands a command run in a container its input through the exec's environment, so the input never
 * becomes part of the exec's command line.
 *
 * <p>Docker records an exec's command line in its {@code exec_create} and {@code exec_start} events
 * and returns it from exec inspect, so anyone who can read the Docker API can see it; neither shows the
 * exec's environment. A statement that sets a password therefore travels in {@link #VARIABLE}.
 * {@link #command} wraps the client in a shell that moves the input into a shell variable, drops it
 * from the environment the client inherits, and pipes it to the client's stdin with the shell's own
 * {@code printf}, so it is never a process's argument either.
 *
 * <p>What this keeps the input out of is Docker's records of the exec. While the exec runs, a process
 * listing that asks for environments ({@code docker top} with ps's {@code e}) still shows it in the
 * shell, which waits for the client, as it shows a password the client itself reads from its
 * environment.
 *
 * <p>Attaching to the exec's stdin is no substitute: docker-java does not half-close the connection
 * when the input ends, so a client reading a script from it would wait for an end of input that never
 * comes.
 */
public final class ExecInput {

    static final String VARIABLE = "FLOCI_EXEC_INPUT";

    private static final String SCRIPT = "input=$" + VARIABLE + "; unset " + VARIABLE
            + "; printf '%s\\n' \"$input\" | exec \"$@\"";

    private ExecInput() {
    }

    /** The exec command that runs {@code client} with the input of {@link #environment} on its stdin. */
    public static String[] command(String... client) {
        String[] cmd = new String[client.length + 4];
        cmd[0] = "sh";
        cmd[1] = "-c";
        cmd[2] = SCRIPT;
        cmd[3] = "sh";
        System.arraycopy(client, 0, cmd, 4, client.length);
        return cmd;
    }

    /** The exec environment entry that carries {@code input} to the client of {@link #command}. */
    public static String environment(String input) {
        return VARIABLE + "=" + input;
    }
}

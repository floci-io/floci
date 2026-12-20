package io.floci.aws.services.emrserverless;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * An {@code aws} for tests of {@link EmrServerlessSparkRunner#AWS}: it answers {@code --version} with the version it
 * was written with, adding a line to {@code aws.asked} beside it each time, and prints any other arguments it gets,
 * each followed by {@code |}.
 */
public final class FakeAwsCli {

    private FakeAwsCli() {
    }

    /** Writes the {@code aws} of {@code version} to {@code folder}, runnable. */
    public static Path write(Path folder, String version) throws IOException {
        Path aws = Files.writeString(folder.resolve("aws"), String.join("\n",
                "#!/bin/sh",
                "if [ \"$1\" = --version ]; then",
                "  echo asked >> \"$0.asked\"",
                "  echo \"aws-cli/" + version + " Python/3.9.25 Linux/6.1\"",
                "  exit 0",
                "fi",
                "printf '%s|' \"$@\"",
                ""));
        if (!aws.toFile().setExecutable(true)) {
            throw new IOException("Could not make " + aws + " runnable");
        }
        return aws;
    }

    /** How many times the {@code aws} in {@code folder} was asked its version. */
    public static int asked(Path folder) throws IOException {
        Path asked = folder.resolve("aws.asked");
        return Files.exists(asked) ? Files.readAllLines(asked).size() : 0;
    }

    /** The wrapper, {@link EmrServerlessSparkRunner#AWS}, written to {@code folder}, runnable. */
    public static Path wrapper(Path folder) throws IOException {
        Path aws = Files.writeString(folder.resolve("aws"), forHost(EmrServerlessSparkRunner.AWS + "\n", folder));
        if (!aws.toFile().setExecutable(true)) {
            throw new IOException("Could not make " + aws + " runnable");
        }
        return aws;
    }

    /** Selects host interpreters for generated container scripts and supplies their Linux stat command. */
    public static String forHost(String script, Path folder) throws IOException {
        Files.createDirectories(folder);
        Path bash = requiredTool("Bash 4 or newer", candidates("bash"),
                "-c", "test \"${BASH_VERSINFO[0]}\" -ge 4");
        List<Path> stats = candidates("stat");
        stats.addAll(candidates("gstat"));
        Path stat = requiredTool("GNU-compatible stat", stats, "-Lc", "%d-%i-%Y", folder.toString());
        Path statCommand = folder.resolve("stat");
        if (!Files.exists(statCommand)) {
            Files.createSymbolicLink(statCommand, stat);
        } else if (!Files.isSameFile(statCommand, stat)) {
            throw new IOException("The shell fixture already has a different stat command: " + statCommand);
        }
        // Keep the container scripts' bodies intact; only their interpreters are selected for this host.
        return script.replace("#!/bin/bash", "#!" + bash);
    }

    private static List<Path> candidates(String name) {
        List<Path> candidates = new ArrayList<>();
        candidates.add(Path.of("/bin", name));
        candidates.add(Path.of("/usr/bin", name));
        for (String directory : System.getenv().getOrDefault("PATH", "").split(File.pathSeparator)) {
            if (!directory.isEmpty()) {
                candidates.add(Path.of(directory, name).toAbsolutePath());
            }
        }
        candidates.add(Path.of("/opt/homebrew/bin", name));
        candidates.add(Path.of("/usr/local/bin", name));
        return candidates;
    }

    private static Path requiredTool(String requirement, List<Path> candidates, String... arguments)
            throws IOException {
        for (Path candidate : candidates) {
            if (!Files.isRegularFile(candidate) || !Files.isExecutable(candidate)) {
                continue;
            }
            List<String> command = new ArrayList<>();
            command.add(candidate.toString());
            command.addAll(List.of(arguments));
            Process probe = new ProcessBuilder(command).redirectOutput(ProcessBuilder.Redirect.DISCARD)
                    .redirectError(ProcessBuilder.Redirect.DISCARD).start();
            try {
                if (probe.waitFor(5, TimeUnit.SECONDS) && probe.exitValue() == 0) {
                    return candidate;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while checking " + requirement, e);
            } finally {
                probe.destroyForcibly();
            }
        }
        throw new IOException("EMR shell fixtures require " + requirement
                + ". On macOS install the test prerequisites with: brew install bash coreutils");
    }

    /** A command running {@code args} with {@code PATH}, {@code AWS_ENDPOINT_URL} unless null, and {@code TMPDIR}. */
    public static ProcessBuilder command(List<String> args, String path, String endpoint, Path tmp) {
        ProcessBuilder command = new ProcessBuilder(args);
        command.environment().put("PATH", path);
        command.environment().remove("AWS_ENDPOINT_URL");
        if (endpoint != null) {
            command.environment().put("AWS_ENDPOINT_URL", endpoint);
        }
        command.environment().put("TMPDIR", tmp.toString());
        return command;
    }
}

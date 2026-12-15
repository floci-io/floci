package io.floci.aws.services.emrserverless;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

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
        Path aws = Files.writeString(folder.resolve("aws"), EmrServerlessSparkRunner.AWS + "\n");
        if (!aws.toFile().setExecutable(true)) {
            throw new IOException("Could not make " + aws + " runnable");
        }
        return aws;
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

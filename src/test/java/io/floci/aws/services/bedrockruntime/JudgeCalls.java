package io.floci.aws.services.bedrockruntime;

import io.floci.aws.testing.ScopedServiceSettingsProfile;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

/** How many classifier calls the cli fixture's {@code cli-guardrail-judge} model has answered, one line each. */
final class JudgeCalls {

    private static final Path FILE = ScopedServiceSettingsProfile.BEDROCK_CLI_CHILD_PID_FILE
            .resolveSibling("judge-calls");

    private JudgeCalls() {
    }

    static long count() {
        try {
            return Files.exists(FILE) ? Files.readAllLines(FILE).size() : 0;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}

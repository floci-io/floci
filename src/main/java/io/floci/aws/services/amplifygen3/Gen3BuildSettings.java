package io.floci.aws.services.amplifygen3;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

/**
 * How an app is built: the {@code deploy} block of its {@code amplify.jsonc}, and what is stored on the app for a
 * property that the block leaves out or empty (Amplify User Guide, "Configuration reference").
 *
 * @param install the command that installs the dependencies, empty for none
 * @param build   the command that builds the app, empty for none
 * @param output  the folder with the files to deploy, relative to that of {@code amplify.jsonc}
 */
record Gen3BuildSettings(String install, String build, String output) {

    /** @throws IllegalArgumentException for a file or an output folder Amplify cannot use, with the reason */
    static Gen3BuildSettings of(Optional<String> file, JsonNode stored) {
        JsonNode deploy = file.map(Gen3SiteRules::read).map(config -> config.path("deploy"))
                .orElseGet(() -> stored.path("none"));
        String output = first(deploy.path("output_directory"), stored.path("OutputDirectory"));
        if (output.startsWith("/") || output.contains("\\") || List.of(output.split("/")).contains("..")) {
            throw new IllegalArgumentException("deploy.output_directory: must be a folder inside the app's own");
        }
        return new Gen3BuildSettings(first(deploy.path("install"), stored.path("InstallCommand")),
                first(deploy.path("build"), stored.path("BuildCommand")), output.isEmpty() ? "." : output);
    }

    private static String first(JsonNode own, JsonNode stored) {
        String value = own.stringValue("");
        return value.isBlank() ? stored.stringValue("") : value;
    }

    /**
     * The script of both commands, which share one shell. It installs the package manager of the lock file where the
     * image lacks it: the build of AWS has the latest pnpm, and runs Bun too.
     */
    String script() {
        StringBuilder script = new StringBuilder("""
                if [ -f pnpm-lock.yaml ]; then npm install --global --silent pnpm@latest; fi
                if [ -f bun.lock ] || [ -f bun.lockb ]; then npm install --global --silent bun@latest; fi
                """);
        for (String command : List.of(install, build)) {
            if (!command.isBlank()) {
                script.append("echo ").append(quoted("# " + command)).append('\n').append(command).append('\n');
            }
        }
        return script.toString();
    }

    /** The script that fails when the build made no folder with the files to deploy. */
    String outputCheck() {
        return """
                if [ ! -d %s ]; then
                  echo %s
                  exit 1
                fi
                """.formatted(quoted("./" + output), quoted(missingOutput()));
    }

    /** The script that puts the files to deploy into {@code target}. */
    String outputScript(String target) {
        return """
                mkdir -p %2$s
                cp -RL %1$s/. %2$s/
                """.formatted(quoted("./" + output), quoted(target));
    }

    String missingOutput() {
        return "The build made no output folder " + output + ".";
    }

    static String quoted(String text) {
        return "'" + text.replace("'", "'\\''") + "'";
    }
}

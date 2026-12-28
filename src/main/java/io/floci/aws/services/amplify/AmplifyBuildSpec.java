package io.floci.aws.services.amplify;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * An app's build specification: {@code amplify.yml}, or the {@code buildSpec} of the app or branch (Amplify Hosting
 * User Guide, "Build specification reference").
 *
 * @param buildPath     where the commands run, relative to the repository
 * @param beforeArtifacts the phases that run before the files to deploy are taken, the backend's first
 * @param baseDirectory the folder of the files to deploy, relative to {@code buildPath}
 * @param files         the patterns of the files to deploy, relative to {@code baseDirectory}
 * @param discardPaths  whether the files to deploy lose the folders they are in
 * @param cached        the paths kept for the next build, relative to {@code buildPath}
 * @param tests         what runs before the deployment, when the specification has tests
 */
record AmplifyBuildSpec(Map<String, String> variables, String buildPath, List<Phase> beforeArtifacts, Phase postBuild,
                        String baseDirectory, List<String> files, boolean discardPaths, List<String> cached,
                        Optional<Tests> tests) {

    private static final ObjectMapper YAML = JacksonConfig.yamlMapper();
    private static final List<String> PHASES = List.of("preBuild", "build", "postBuild");
    // The names of the phases of the tests, which the log gives with their part of the specification.
    static final String PRE_TEST = "test preTest";
    static final String TEST = "test test";
    static final String POST_TEST = "test postTest";

    private static final List<String> TEST_PHASES = List.of("preTest", "test", "postTest");
    // YAML 1.1 reads the guide's "yes" as a boolean, and 1.2 as a text.
    private static final Set<String> YES = Set.of("yes", "true", "on");
    private static final String EVERYTHING_BELOW = "/**/*";

    /** The commands of one phase, under the name the build's log gives it. */
    record Phase(String name, List<String> commands) {
    }

    /**
     * The tests of an app (User Guide, "Setting up end-to-end Cypress tests for your Amplify application").
     *
     * @param baseDirectory the folder of the artifacts, relative to {@code buildPath}
     * @param files         the patterns of the artifacts to keep
     * @param report        the pattern of the file with the generated report, or null
     */
    record Tests(List<Phase> phases, String baseDirectory, List<String> files, String report) {
    }

    /**
     * Reads {@code content}.
     *
     * @param appRoot the value of {@code AMPLIFY_MONOREPO_APP_ROOT}, which names the one of several applications
     * @throws IllegalArgumentException when it is no build specification, or not one for {@code appRoot}
     */
    static AmplifyBuildSpec parse(String content, Optional<String> appRoot) {
        JsonNode root;
        try {
            root = YAML.readTree(content);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("The build specification is not valid YAML: " + e.getOriginalMessage(),
                    e);
        }
        if (!root.isObject()) {
            throw new IllegalArgumentException("The build specification is empty.");
        }
        String path = "";
        if (root.path("applications").isArray()) {
            String wanted = appRoot.orElseThrow(() -> new IllegalArgumentException(
                    "The build specification has several applications, and AMPLIFY_MONOREPO_APP_ROOT names none."));
            root = root.path("applications").valueStream()
                    .filter(application -> wanted.equals(text(application, "appRoot"))).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(
                            "The build specification has no application with the appRoot " + wanted + "."));
            path = wanted;
        }
        JsonNode frontend = root.path("frontend");
        // The guide spells it both ways.
        String buildPath = text(frontend, frontend.has("buildPath") ? "buildPath" : "buildpath");
        List<Phase> before = new ArrayList<>(phases("backend", root.path("backend"), PHASES));
        before.addAll(phases("frontend", frontend, PHASES.subList(0, 2)));
        JsonNode artifacts = frontend.path("artifacts");
        String baseDirectory = text(artifacts, "baseDirectory");
        if (baseDirectory == null) {
            throw new IllegalArgumentException("The build specification names no baseDirectory for its artifacts.");
        }
        List<String> files = texts(artifacts.path("files"));
        return new AmplifyBuildSpec(variables(root), relative(buildPath == null ? path : buildPath), before,
                phase("frontend", frontend, "postBuild"), relative(baseDirectory),
                files.isEmpty() ? List.of("**/*") : files, isYes(text(artifacts, "discard-paths")),
                cached(frontend.path("cache").path("paths")), tests(root.path("test")));
    }

    private static boolean isYes(String value) {
        return value != null && YES.contains(value.toLowerCase(Locale.ROOT));
    }

    /**
     * The paths to keep, a whole folder by its name alone. One that is absolute or leads out of the project is left
     * out without an error, as the guide says of it.
     */
    private static List<String> cached(JsonNode paths) {
        return texts(paths).stream()
                .map(path -> path.endsWith(EVERYTHING_BELOW)
                        ? path.substring(0, path.length() - EVERYTHING_BELOW.length()) : path)
                .filter(path -> !path.isBlank() && !path.startsWith("/")
                        && !List.of(path.split("/")).contains(".."))
                .toList();
    }

    private static Optional<Tests> tests(JsonNode test) {
        List<Phase> phases = phases("test", test, TEST_PHASES);
        if (phases.isEmpty()) {
            return Optional.empty();
        }
        JsonNode artifacts = test.path("artifacts");
        String baseDirectory = text(artifacts, "baseDirectory");
        return Optional.of(new Tests(phases, relative(baseDirectory == null ? "" : baseDirectory),
                texts(artifacts.path("files")), text(artifacts, "configFilePath")));
    }

    private static List<Phase> phases(String part, JsonNode node, List<String> names) {
        return names.stream().map(name -> phase(part, node, name)).filter(phase -> !phase.commands().isEmpty())
                .toList();
    }

    private static Phase phase(String part, JsonNode node, String name) {
        return new Phase(part + " " + name, texts(node.path("phases").path(name).path("commands")));
    }

    private static Map<String, String> variables(JsonNode root) {
        return JsonNodes.asTextMap(root.path("env").path("variables"));
    }

    /** {@code path} without the leading slash by which the guide means the repository's root. */
    private static String relative(String path) {
        String relative = path;
        while (relative.startsWith("/")) {
            relative = relative.substring(1);
        }
        return relative.isEmpty() ? "." : relative;
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node.path(name);
        return value.isMissingNode() || value.isNull() ? null : JsonNodes.asText(value);
    }

    private static List<String> texts(JsonNode list) {
        return list.isValueNode() && !list.isNull() ? List.of(JsonNodes.asText(list)) : JsonNodes.asTexts(list);
    }
}

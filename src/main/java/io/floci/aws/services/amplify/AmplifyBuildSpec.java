package io.floci.aws.services.amplify;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * An app's build specification: {@code amplify.yml}, or the {@code buildSpec} of the app or branch (Amplify Hosting
 * User Guide, "Build specification reference").
 *
 * @param buildPath     where the commands run, relative to the repository
 * @param beforeArtifacts the phases that run before the files to deploy are taken, the backend's first
 * @param baseDirectory the folder of the files to deploy, relative to {@code buildPath}
 * @param files         the patterns of the files to deploy, relative to {@code baseDirectory}
 */
record AmplifyBuildSpec(Map<String, String> variables, String buildPath, List<Phase> beforeArtifacts, Phase postBuild,
                        String baseDirectory, List<String> files, boolean hasTests) {

    private static final ObjectMapper YAML = JacksonConfig.yamlMapper();
    private static final List<String> PHASES = List.of("preBuild", "build", "postBuild");

    /** The commands of one phase, under the name the build's log gives it. */
    record Phase(String name, List<String> commands) {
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
                files.isEmpty() ? List.of("**/*") : files, root.path("test").isObject());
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

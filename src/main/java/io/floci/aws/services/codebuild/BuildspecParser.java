package io.floci.aws.services.codebuild;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

/**
 * Stateless YAML/JSON buildspec parser. Supports version 0.2.
 */
class BuildspecParser {

    private static final ObjectMapper YAML = JacksonConfig.yamlMapper();

    record ParsedBuildspec(
            Map<String, String> envVariables,
            Map<String, String> parameterStoreVars,
            Map<String, String> secretsManagerVars,
            List<String> installCommands,
            List<String> preBuildCommands,
            List<String> buildCommands,
            List<String> postBuildCommands,
            ParsedArtifacts artifacts
    ) {}

    record ParsedArtifacts(
            String type,
            List<String> files,
            String baseDirectory,
            boolean discardPaths,
            String name,
            String packaging
    ) {}

    static ParsedBuildspec parse(String content) {
        if (content == null || content.isBlank()) {
            throw new AwsException("InvalidInputException", "Buildspec content is empty", 400);
        }
        try {
            JsonNode root = YAML.readTree(content);

            JsonNode envNode = root.path("env");
            Map<String, String> envVars = JsonNodes.asTextMap(envNode.path("variables"));
            Map<String, String> paramStore = JsonNodes.asTextMap(envNode.path("parameter-store"));
            Map<String, String> secretsMgr = JsonNodes.asTextMap(envNode.path("secrets-manager"));

            JsonNode phases = root.path("phases");
            List<String> install = JsonNodes.asTexts(phases.path("install").path("commands"));
            List<String> preBuild = JsonNodes.asTexts(phases.path("pre_build").path("commands"));
            List<String> build = JsonNodes.asTexts(phases.path("build").path("commands"));
            List<String> postBuild = JsonNodes.asTexts(phases.path("post_build").path("commands"));

            ParsedArtifacts artifacts = parseArtifacts(root.path("artifacts"));

            return new ParsedBuildspec(envVars, paramStore, secretsMgr,
                    install, preBuild, build, postBuild, artifacts);
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidInputException", "Failed to parse buildspec: " + e.getMessage(), 400);
        }
    }

    private static ParsedArtifacts parseArtifacts(JsonNode node) {
        if (node.isMissingNode() || node.isNull()) {
            return new ParsedArtifacts("NO_ARTIFACTS", List.of(), null, false, null, "ZIP");
        }
        String type = JsonNodes.asText(node.path("type"), "NO_ARTIFACTS");
        List<String> files = JsonNodes.asTexts(node.path("files"));
        String baseDir = node.has("base-directory") ? JsonNodes.asText(node.path("base-directory"), null) : null;
        boolean discardPaths = JsonNodes.asBoolean(node.path("discard-paths"), false);
        String name = node.has("name") ? JsonNodes.asText(node.path("name"), null) : null;
        String packaging = JsonNodes.asText(node.path("packaging"), "ZIP");
        return new ParsedArtifacts(type, files, baseDir, discardPaths, name, packaging);
    }
}

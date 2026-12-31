package io.floci.aws.services.amplify;

import io.floci.aws.services.amplify.AmplifyBuildSpec.Phase;
import io.floci.aws.services.amplify.AmplifyBuildSpec.Tests;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AmplifyBuildSpecTest {

    @Test
    void singleAppRunsItsBackendFirstAtTheRepositorysRoot() {
        AmplifyBuildSpec spec = AmplifyBuildSpec.parse("""
                version: 1
                env:
                  variables:
                    key: value
                    port: 8080
                backend:
                  phases:
                    build:
                      commands: [amplifyPush --simple]
                frontend:
                  phases:
                    preBuild:
                      commands:
                        - cd react-app
                        - npm ci
                    build:
                      commands:
                        - npm run build
                    postBuild:
                      commands: echo done
                  artifacts:
                    baseDirectory: /dist
                test:
                  phases: {}
                """, Optional.empty());

        assertEquals(Map.of("key", "value", "port", "8080"), spec.variables());
        assertEquals(".", spec.buildPath());
        assertEquals(List.of(new Phase("backend build", List.of("amplifyPush --simple")),
                new Phase("frontend preBuild", List.of("cd react-app", "npm ci")),
                new Phase("frontend build", List.of("npm run build"))), spec.beforeArtifacts());
        assertEquals(List.of("echo done"), spec.postBuild().commands());
        assertEquals("dist", spec.baseDirectory());
        assertEquals(List.of("**/*"), spec.files());
        assertEquals(Optional.empty(), spec.tests());
    }

    @Test
    void applicationOfAMonorepoIsTheOneItsAppRootNames() {
        String content = """
                applications:
                  - appRoot: apps/one
                    frontend:
                      artifacts: {baseDirectory: one}
                  - appRoot: apps/two
                    frontend:
                      buildPath: /
                      artifacts: {baseDirectory: two, files: ["*.html"]}
                """;

        assertEquals("apps/one", AmplifyBuildSpec.parse(content, Optional.of("apps/one")).buildPath());
        AmplifyBuildSpec two = AmplifyBuildSpec.parse(content, Optional.of("apps/two"));
        assertEquals(".", two.buildPath());
        assertEquals(List.of("*.html"), two.files());
        assertThrows(IllegalArgumentException.class, () -> AmplifyBuildSpec.parse(content, Optional.empty()));
        assertThrows(IllegalArgumentException.class, () -> AmplifyBuildSpec.parse(content, Optional.of("apps/three")));
    }

    @Test
    void cachedPathsStayInsideTheProjectAndTestsHaveTheirOwnPhases() {
        AmplifyBuildSpec spec = AmplifyBuildSpec.parse("""
                frontend:
                  artifacts: {baseDirectory: dist, discard-paths: yes}
                  cache: {paths: ['node_modules/**/*', '.npm/*.tgz', /root/.npm, a/../../b, '/**/*']}
                test:
                  phases:
                    preTest: {commands: npm ci}
                    test: {commands: [npx cypress run]}
                  artifacts: {baseDirectory: cypress, configFilePath: '**/mochawesome.json', files: ['**/*.png']}
                """, Optional.empty());

        assertTrue(spec.discardPaths());
        assertEquals(List.of("node_modules", ".npm/*.tgz"), spec.cached());
        assertEquals(new Tests(List.of(new Phase("test preTest", List.of("npm ci")),
                new Phase("test test", List.of("npx cypress run"))), "cypress", List.of("**/*.png"),
                "**/mochawesome.json"), spec.tests().orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a: [", "text", "version: 1", "frontend: {artifacts: {files: ['**/*']}}"})
    void contentThatSaysNotWhatToDeployIsRefused(String content) {
        assertThrows(IllegalArgumentException.class, () -> AmplifyBuildSpec.parse(content, Optional.empty()));
    }
}

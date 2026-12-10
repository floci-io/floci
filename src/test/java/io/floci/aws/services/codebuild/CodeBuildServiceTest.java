package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class CodeBuildServiceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Test
    void sharedPaginationResumesAfterDeletingTheDescendingAnchor() {
        CodeBuildPagination.Page<Integer> first = CodeBuildPagination.page(
                List.of(5, 4, 3, 2), Comparator.reverseOrder(), 2, null,
                Integer::valueOf, String::valueOf);
        assertEquals(List.of(5, 4), first.items());
        assertEquals("4", first.nextToken());

        CodeBuildPagination.Page<Integer> second = CodeBuildPagination.page(
                List.of(5, 3, 2), Comparator.reverseOrder(), 2, first.nextToken(),
                Integer::valueOf, String::valueOf);
        assertEquals(List.of(3, 2), second.items());
        assertNull(second.nextToken());
    }

    @Test
    void aPrivilegedProjectBuildIsRefusedBeforeAnythingRunsByDefault() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setPrivilegedMode(true);
        createProject(service, "privileged-project", environment);

        AwsException failure = assertThrows(AwsException.class, () -> service.startBuild(REGION, ACCOUNT,
                "privileged-project", null, null, null, null, null, null, null));

        assertEquals("InvalidInputException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertEquals("Privileged mode requires floci.services.codebuild.allow-privileged-containers"
                + " (FLOCI_SERVICES_CODEBUILD_ALLOW_PRIVILEGED_CONTAINERS) to be enabled.", failure.getMessage());
        verifyNoInteractions(runner);
        assertEquals(List.of(), service.listBuilds(REGION, ACCOUNT, null));
    }

    @Test
    void aPrivilegedModeOverrideIsRefusedByDefault() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
        createProject(service, "plain-project", new ProjectEnvironment());
        ProjectEnvironment override = new ProjectEnvironment();
        override.setPrivilegedMode(true);

        AwsException failure = assertThrows(AwsException.class, () -> service.startBuild(REGION, ACCOUNT,
                "plain-project", null, override, null, null, null, null, null));

        assertEquals("InvalidInputException", failure.getErrorCode());
        verifyNoInteractions(runner);
    }

    @Test
    void aPrivilegedBuildRunsWhenTheOperatorAllowsIt() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().codebuild().allowPrivilegedContainers()).thenReturn(true);
        CodeBuildService service = new CodeBuildService(runner, config, null);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setPrivilegedMode(true);
        createProject(service, "privileged-project", environment);

        service.startBuild(REGION, ACCOUNT, "privileged-project", null, null, null, null, null, null, null);

        verify(runner).startBuild(eq(REGION), any(Build.class), any(Project.class), eq(null));
    }

    /** The runner starts the container from the build's environment, which an UpdateProject must not reach. */
    @Test
    void aProjectUpdateAfterStartBuildLeavesTheBuildUnprivileged() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setImage("aws/codebuild/standard:7.0");
        createProject(service, "updated-project", environment);
        service.startBuild(REGION, ACCOUNT, "updated-project", null, null, null, null, null, null, null);
        ArgumentCaptor<Build> started = ArgumentCaptor.forClass(Build.class);
        verify(runner).startBuild(eq(REGION), started.capture(), any(Project.class), eq(null));

        ProjectEnvironment privileged = new ProjectEnvironment();
        privileged.setImage("aws/codebuild/standard:7.0");
        privileged.setPrivilegedMode(true);
        service.updateProject(REGION, "updated-project", null, null, null, null, null, null, privileged,
                null, null, null, null, null, null, null, null);
        environment.setPrivilegedMode(true);

        assertNotEquals(Boolean.TRUE, started.getValue().getEnvironment().getPrivilegedMode());
        assertEquals("aws/codebuild/standard:7.0", started.getValue().getEnvironment().getImage());
    }

    /** privilegedModeOverride replaces the project's setting for one build, as on AWS. */
    @Test
    void aPrivilegedProjectBuildRunsUnprivilegedWithAFalseOverride() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
        ProjectEnvironment environment = new ProjectEnvironment();
        environment.setPrivilegedMode(true);
        createProject(service, "privileged-project", environment);
        ProjectEnvironment override = new ProjectEnvironment();
        override.setPrivilegedMode(false);

        Build build = service.startBuild(REGION, ACCOUNT, "privileged-project", null, override, null, null, null,
                null, null);

        assertEquals(Boolean.FALSE, build.getEnvironment().getPrivilegedMode());
        verify(runner).startBuild(eq(REGION), any(Build.class), any(Project.class), eq(null));
    }

    private static void createProject(CodeBuildService service, String name, ProjectEnvironment environment) {
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("NO_ARTIFACTS");
        service.createProject(REGION, ACCOUNT, name, null, source, null, null,
                artifacts, null, environment, "arn:aws:iam::000000000000:role/codebuild",
                null, null, null, null, null, null, null);
    }

    @Test
    void retryBuildRetainsOriginalBuildspecOverride() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        CodeBuildService service = new CodeBuildService(runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null);
        ProjectSource source = new ProjectSource();
        source.setType("NO_SOURCE");
        ProjectArtifacts artifacts = new ProjectArtifacts();
        artifacts.setType("NO_ARTIFACTS");

        service.createProject(REGION, ACCOUNT, "retry-project", null, source, null, null,
                artifacts, null, new ProjectEnvironment(), "arn:aws:iam::000000000000:role/codebuild",
                null, null, null, null, null, null, null);

        String buildspec = "version: 0.2\nphases:\n  build:\n    commands:\n      - echo retry\n";
        Build original = service.startBuild(REGION, ACCOUNT, "retry-project", buildspec,
                null, null, null, null, null, null);
        Build retried = service.retryBuild(REGION, ACCOUNT, original.getId());

        assertNotEquals(original.getId(), retried.getId());
        ArgumentCaptor<String> buildspecOverrides = ArgumentCaptor.forClass(String.class);
        verify(runner, times(2)).startBuild(eq(REGION), any(Build.class), any(Project.class),
                buildspecOverrides.capture());
        assertEquals(List.of(buildspec, buildspec), buildspecOverrides.getAllValues());
    }
}

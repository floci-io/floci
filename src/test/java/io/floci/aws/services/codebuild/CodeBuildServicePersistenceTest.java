package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.codebuild.model.Build;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.codebuild.model.ProjectArtifacts;
import io.floci.aws.services.codebuild.model.ProjectEnvironment;
import io.floci.aws.services.codebuild.model.ProjectSource;
import io.floci.aws.services.codebuild.model.ReportGroup;
import io.floci.aws.services.codebuild.model.SourceCredential;
import io.floci.aws.services.codebuild.model.Webhook;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.type.TypeReference;

import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Verifies CodeBuild durable resources survive a restart. Two service instances share the same
 * {@link StorageFactory} backends; the second simulates a process restart reloading from disk.
 */
class CodeBuildServicePersistenceTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111111111111";

    @Test
    void durableResourcesSurviveRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        CodeBuildService first = serviceWithStorage(storage);
        first.createProject(REGION, ACCOUNT, "build-proj", "demo",
                source("GITHUB"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                30, null, null, List.of(Map.of("key", "team", "value", "platform")), null, null, null);
        first.createReportGroup(REGION, ACCOUNT, "rg-1", "TEST", null,
                List.of(Map.of("key", "env", "value", "test")));
        SourceCredential cred = first.importSourceCredentials(REGION, ACCOUNT,
                "tok-secret", "GITHUB", "PERSONAL_ACCESS_TOKEN", true);

        CodeBuildService reloaded = serviceWithStorage(storage);

        List<Project> projects = reloaded.batchGetProjects(REGION, List.of("build-proj"));
        assertEquals(1, projects.size());
        assertEquals("platform", projects.getFirst().getTags().getFirst().get("value"));
        assertEquals(List.of("rg-1"), reloaded.listReportGroups(REGION).stream()
                .map(arn -> reloaded.batchGetReportGroups(REGION, List.of(arn)).getFirst().getName()).toList());
        List<SourceCredential> creds = reloaded.listSourceCredentials(REGION);
        assertEquals(1, creds.size());
        assertEquals(cred.getArn(), creds.getFirst().getArn());
    }

    @Test
    void webhooksSecretsAndPoliciesSurviveRestartAndEndWithTheirProject() {
        SharedStorageFactory storage = new SharedStorageFactory();
        CodeBuildService first = serviceWithStorage(storage);
        String arn = first.createProject(REGION, ACCOUNT, "hooked", null, source("GITHUB_ENTERPRISE"), null, null,
                artifacts("NO_ARTIFACTS"), null, new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null).getArn();
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"111122223333"},
                "Action":"codebuild:BatchGetProjects","Resource":"%s"}]}""".formatted(arn);
        first.putResourcePolicy(REGION, arn, policy);
        CodeBuildService.WebhookChange created = first.createWebhook(REGION, ACCOUNT, "hooked",
                new Webhook(null, "main", null, null, null, null, null, null, null));
        String payloadUrl = created.webhook().payloadUrl();
        String token = payloadUrl.substring(payloadUrl.indexOf("?t=") + 3, payloadUrl.indexOf("&v=1"));

        CodeBuildService reloaded = serviceWithStorage(storage);

        CodeBuildService.WebhookProject target = reloaded.webhookProject(token).orElseThrow();
        assertEquals(created.secret(), target.secret());
        assertEquals(created.webhook(), target.project().getWebhook());
        assertEquals(policy, reloaded.getResourcePolicy(REGION, arn));
        assertEquals(Optional.of(policy), reloaded.storedResourcePolicy(arn));
        reloaded.deleteProject(REGION, "hooked");

        CodeBuildService afterDelete = serviceWithStorage(storage);
        assertEquals(Optional.empty(), afterDelete.webhookProject(token));
        assertEquals(Optional.empty(), afterDelete.storedResourcePolicy(arn));
    }

    /**
     * A project policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}), still after a
     * restart.
     */
    @Test
    void aProjectPolicyKeepsItsPrincipalsByUniqueIdAcrossARestart(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        SharedStorageFactory storage = new SharedStorageFactory();
        CodeBuildService first = serviceWithStorage(storage, fixture.iam());
        String arn = first.createProject(REGION, ACCOUNT, "kept", null, source("GITHUB_ENTERPRISE"), null, null,
                artifacts("NO_ARTIFACTS"), null, new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null).getArn();
        String policy = KeptPrincipalFixture.policy("codebuild:BatchGetProjects", arn);
        first.putResourcePolicy(REGION, arn, policy);
        assertEquals(policy, first.getResourcePolicy(REGION, arn));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, first.getResourcePolicy(REGION, arn));
        CodeBuildService reloaded = serviceWithStorage(storage, fixture.iam());
        assertEquals(kept, reloaded.getResourcePolicy(REGION, arn));
        assertEquals(Optional.of(kept), reloaded.storedResourcePolicy(arn));
    }

    @Test
    void projectUpdateAndDeleteArePersistedAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        CodeBuildService first = serviceWithStorage(storage);
        first.createProject(REGION, ACCOUNT, "p1", "original",
                source("GITHUB"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null);
        // in-place mutation: update must be written back through StorageBackedMap
        first.updateProject(REGION, "p1", "updated", null, null, null, null, null,
                null, null, null, null, null, null, null, null, null);
        first.createProject(REGION, ACCOUNT, "p2", "to-delete",
                source("GITHUB"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null);
        first.deleteProject(REGION, "p2");

        CodeBuildService reloaded = serviceWithStorage(storage);
        assertEquals("updated", reloaded.batchGetProjects(REGION, List.of("p1")).getFirst().getDescription());
        assertTrue(reloaded.batchGetProjects(REGION, List.of("p2")).isEmpty(),
                "deleted project must not reappear after restart");
        assertNull(reloaded.batchGetProjects(REGION, List.of("p2")).stream().findFirst().orElse(null));
    }

    @Test
    void buildNumbersContinueAfterRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        CodeBuildService first = serviceWithStorage(storage);
        first.createProject(REGION, ACCOUNT, "p1", "demo",
                source("NO_SOURCE"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null);
        first.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null);
        Build second = first.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null);

        CodeBuildService reloaded = serviceWithStorage(storage);
        Build third = reloaded.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null);

        assertEquals(2, second.getBuildNumber());
        assertEquals(3, third.getBuildNumber());
        assertEquals("p1:3", third.getId());
    }

    @Test
    void buildNumbersAreIsolatedByAccountAcrossRestart() {
        SharedStorageFactory storage = new SharedStorageFactory();

        CodeBuildService first = serviceWithStorage(storage);
        first.createProject(REGION, ACCOUNT, "p1", "demo",
                source("NO_SOURCE"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null);

        Build accountBuild = first.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null);
        Build otherAccountBuild = first.startBuild(REGION, OTHER_ACCOUNT, "p1", null,
                null, null, null, null, null, null);

        assertEquals(1, accountBuild.getBuildNumber());
        assertEquals(1, otherAccountBuild.getBuildNumber());
        assertEquals(accountBuild.getId(), otherAccountBuild.getId());
        assertEquals(accountBuild.getArn(), first.getBuild(REGION, ACCOUNT, accountBuild.getId()).getArn());
        assertEquals(otherAccountBuild.getArn(),
                first.getBuild(REGION, OTHER_ACCOUNT, otherAccountBuild.getId()).getArn());

        CodeBuildService reloaded = serviceWithStorage(storage);

        assertEquals(2, reloaded.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null).getBuildNumber());
        assertEquals(2, reloaded.startBuild(REGION, OTHER_ACCOUNT, "p1", null,
                null, null, null, null, null, null).getBuildNumber());
    }

    @Test
    void startAndRetryBuildResponsesUseAcceptedBuildSnapshot() {
        CodeBuildRunner runner = mock(CodeBuildRunner.class);
        doAnswer(invocation -> {
            Build build = invocation.getArgument(1, Build.class);
            build.setBuildStatus("FAILED");
            build.setBuildComplete(true);
            build.setCurrentPhase("COMPLETED");
            return null;
        }).when(runner).startBuild(any(), any(), any(), any());

        CodeBuildService service = serviceWithStorage(new SharedStorageFactory(), runner);
        service.createProject(REGION, ACCOUNT, "p1", "demo",
                source("NO_SOURCE"), null, null, artifacts("NO_ARTIFACTS"), null,
                new ProjectEnvironment(), "arn:aws:iam::" + ACCOUNT + ":role/cb",
                null, null, null, null, null, null, null);

        Build startResponse = service.startBuild(REGION, ACCOUNT, "p1", null,
                null, null, null, null, null, null);
        assertEquals("IN_PROGRESS", startResponse.getBuildStatus());
        assertEquals(false, startResponse.getBuildComplete());
        assertEquals("SUBMITTED", startResponse.getCurrentPhase());
        assertEquals("FAILED", service.getBuild(REGION, ACCOUNT, startResponse.getId()).getBuildStatus());

        Build retryResponse = service.retryBuild(REGION, ACCOUNT, startResponse.getId());
        assertEquals("IN_PROGRESS", retryResponse.getBuildStatus());
        assertEquals(false, retryResponse.getBuildComplete());
        assertEquals("SUBMITTED", retryResponse.getCurrentPhase());
        assertTrue(retryResponse.getBuildNumber() > startResponse.getBuildNumber());
        assertEquals("FAILED", service.getBuild(REGION, ACCOUNT, retryResponse.getId()).getBuildStatus());
    }

    private static ProjectSource source(String type) {
        ProjectSource s = new ProjectSource();
        s.setType(type);
        return s;
    }

    private static ProjectArtifacts artifacts(String type) {
        ProjectArtifacts a = new ProjectArtifacts();
        a.setType(type);
        return a;
    }

    private static CodeBuildService serviceWithStorage(StorageFactory storage) {
        return serviceWithStorage(storage, mock(CodeBuildRunner.class));
    }

    private static CodeBuildService serviceWithStorage(StorageFactory storage, IamService iamService) {
        CodeBuildService service = new CodeBuildService(mock(CodeBuildRunner.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), storage, iamService);
        service.initializeStorage();
        return service;
    }

    private static CodeBuildService serviceWithStorage(StorageFactory storage, CodeBuildRunner runner) {
        CodeBuildService service = new CodeBuildService(
                runner, mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), storage);
        service.initializeStorage();
        return service;
    }

    private static final class SharedStorageFactory extends StorageFactory {
        private final Map<String, StorageBackend<String, ?>> stores = new HashMap<>();

        private SharedStorageFactory() {
            super(null, null);
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName,
                                                    String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return (AccountAwareStorageBackend<V>) stores.computeIfAbsent(fileName, ignored -> AccountAwareStorageBackend.inMemory("000000000000"));
        }
    }
}

package io.floci.aws.services.ecr;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.time.Clock;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A repository policy and a registry policy keep each role or user they name by unique id: once one is deleted the
 * policy is shown and decided as that id, still after one is created again under its name, as the IAM User Guide says
 * "the principal ID appears in resource-based policies because AWS can no longer map it back to a valid ARN".
 */
class EcrPolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @TempDir
    Path dir;

    @Test
    void repositoryAndRegistryPoliciesKeepTheirPrincipalsByUniqueId() {
        EmulatorConfig iamConfig = StorageFactories.config(dir.resolve("iam"), ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(iamConfig, "memory"), iamConfig, regionResolver,
                Clock.systemUTC());
        EcrRegistryManager registryManager = Mockito.mock(EcrRegistryManager.class);
        when(registryManager.getRepositoryUri(anyString(), anyString(), anyString())).thenReturn("uri");
        EcrService service = new EcrService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), registryManager, Mockito.mock(EmulatorConfig.class),
                regionResolver, iam);
        String roleId = iam.createRole("puller", "/", EMPTY_TRUST, null, 3600, null).getRoleId();
        String role = "arn:aws:iam::" + ACCOUNT + ":role/puller";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + role + "\"},\"Action\":\"ecr:BatchGetImage\"}]}";
        Repository repo = service.createRepository("kept", null, null, null, null, null, null, REGION);
        service.setRepositoryPolicy("kept", null, policy, REGION);
        service.putRegistryPolicy(policy, REGION);

        assertEquals(Optional.of(policy), service.storedRepositoryPolicy(repo.getRepositoryArn()));

        iam.deleteRole("puller");
        iam.createRole("puller", "/", EMPTY_TRUST, null, 3600, null);
        String kept = policy.replace(role, roleId);
        assertEquals(Optional.of(kept), service.storedRepositoryPolicy(repo.getRepositoryArn()));
        assertEquals(kept, service.repositoryPolicyAsKept(service.getRepositoryPolicy("kept", null, REGION)));
        assertEquals(kept, service.getRegistryPolicy(REGION));
        assertEquals(Optional.of(kept), service.storedRegistryPolicy(ACCOUNT, REGION));

        service.setRepositoryPolicy("kept", null, policy, REGION);
        assertEquals(Optional.of(policy), service.storedRepositoryPolicy(repo.getRepositoryArn()));
    }
}

package io.floci.aws.services.secretsmanager;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A secret's resource policy keeps each role or user it names by unique id: once one is deleted the policy is shown and
 * decided as that id, still after one is created again under its name, as the IAM User Guide says "the principal ID
 * appears in resource-based policies because AWS can no longer map it back to a valid ARN".
 */
class SecretsManagerResourcePolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @TempDir
    Path dir;

    @Test
    void aSecretPolicyKeepsItsPrincipalsByUniqueId() {
        EmulatorConfig config = StorageFactories.config(dir.resolve("iam"), ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(config, "memory"), config, regionResolver,
                Clock.systemUTC());
        SecretsManagerService service = new SecretsManagerService(new InMemoryStorage<>(), 30, regionResolver, null,
                JacksonConfig.jsonMapper(), null, List.of(), null, iam);
        String userId = iam.createUser("reader", "/").getUserId();
        String user = "arn:aws:iam::" + ACCOUNT + ":user/reader";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + user + "\"},\"Action\":\"secretsmanager:GetSecretValue\",\"Resource\":\"*\"}]}";
        Secret secret = service.createSecret("kept", "value", null, null, null, null, REGION);
        service.putResourcePolicy("kept", policy, REGION);

        assertEquals(Optional.of(policy), service.storedResourcePolicy(secret.getArn()));

        iam.deleteUser("reader");
        iam.createUser("reader", "/");
        String kept = policy.replace(user, userId);
        assertEquals(Optional.of(kept), service.storedResourcePolicy(secret.getArn()));
        assertEquals(kept, service.resourcePolicyAsKept(service.getResourcePolicy("kept", REGION)));

        service.putResourcePolicy("kept", policy, REGION);
        assertEquals(Optional.of(policy), service.storedResourcePolicy(secret.getArn()));
    }
}

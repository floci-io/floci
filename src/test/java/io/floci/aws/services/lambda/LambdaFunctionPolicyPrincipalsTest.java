package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A function's policy keeps each role it names by unique id: once the role is deleted the statement is shown and
 * decided as that id, still after a role is created again under its name and after another statement is added, as the
 * IAM User Guide says "the principal ID appears in resource-based policies because AWS can no longer map it back to a
 * valid ARN".
 */
class LambdaFunctionPolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @TempDir
    Path tempDir;

    @Test
    void aFunctionPolicyKeepsItsPrincipalsByUniqueId() {
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        EmulatorConfig iamConfig = StorageFactories.config(tempDir.resolve("iam"), ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(iamConfig, "memory"), iamConfig, regionResolver,
                Clock.systemUTC());
        LambdaService service = service(regionResolver, iam);
        String roleId = iam.createRole("invoker", "/", EMPTY_TRUST, null, 3600, null).getRoleId();
        String role = "arn:aws:iam::" + ACCOUNT + ":role/invoker";
        service.createFunction(REGION, Map.of("FunctionName", "kept", "Runtime", "nodejs20.x",
                "Role", "arn:aws:iam::" + ACCOUNT + ":role/test-role", "Handler", "index.handler"));
        service.addPermission(REGION, "kept", null, Map.of("StatementId", "role", "Action", "lambda:InvokeFunction",
                "Principal", role));

        assertEquals(List.of(role), principals(service.policyStatements(ACCOUNT, REGION, "kept")));

        iam.deleteRole("invoker");
        iam.createRole("invoker", "/", EMPTY_TRUST, null, 3600, null);
        assertEquals(List.of(roleId), principals(service.policyStatements(ACCOUNT, REGION, "kept")));

        service.addPermission(REGION, "kept", null, Map.of("StatementId", "again", "Action", "lambda:InvokeFunction",
                "Principal", role));
        assertEquals(List.of(roleId, role), principals(service.policyStatements(ACCOUNT, REGION, "kept")));
        @SuppressWarnings("unchecked")
        Map<String, Object> policy = (Map<String, Object>) service.getPolicy(REGION, "kept", null).get("policy");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> statements = (List<Map<String, Object>>) policy.get("Statement");
        assertEquals(List.of(roleId, role), principals(statements));
    }

    private static List<Object> principals(List<Map<String, Object>> statements) {
        return statements.stream().<Object>map(statement -> ((Map<?, ?>) statement.get("Principal")).get("AWS"))
                .toList();
    }

    private static LambdaService service(RegionResolver regionResolver, IamService iam) {
        LambdaFunctionStore store = new LambdaFunctionStore(new InMemoryStorage<String, LambdaFunction>());
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(inv -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        LambdaAliasStore aliasStore = new LambdaAliasStore(storageFactory);
        return new LambdaService(store, null, new LambdaConcurrencyLimiter(), new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null, regionResolver,
                new EsmStore(storageFactory), aliasStore, new LambdaTargetResolver(store, aliasStore), null, null, null,
                null, null, storageFactory, null, null, null, null, JacksonConfig.jsonMapper(),
                new LambdaCodeSigningConfigService(storageFactory, regionResolver), null, null, iam);
    }
}

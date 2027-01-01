package io.floci.aws.services.apigateway;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A REST API's policy keeps each role it names by unique id: once the role is deleted the policy is shown and decided
 * as that id, still after a role is created again under its name, until the policy is saved naming the ARN again, as
 * AWS's evaluation suite records {@code GetRestApi} answering and the role created again refused.
 */
class ApiGatewayRestApiPolicyPrincipalsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @TempDir
    Path tempDir;

    @Test
    void aRestApiPolicyKeepsItsPrincipalsByUniqueId() {
        EmulatorConfig iamConfig = StorageFactories.config(tempDir.resolve("iam"), ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(iamConfig, "memory"), iamConfig, regionResolver,
                Clock.systemUTC());
        ApiGatewayService service = service(regionResolver, iam);
        String roleId = iam.createRole("caller", "/", EMPTY_TRUST, null, 3600, null).getRoleId();
        String role = "arn:aws:iam::" + ACCOUNT + ":role/caller";
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + role + "\"},\"Action\":\"execute-api:Invoke\",\"Resource\":\"execute-api:/*\"}]}";
        String apiId = service.createRestApi(REGION, Map.of("name", "kept", "policy", policy)).getId();

        assertEquals(Optional.of(policy), service.findRestApiPolicy(ACCOUNT, REGION, apiId));

        iam.deleteRole("caller");
        String kept = policy.replace(role, roleId);
        assertEquals(Optional.of(kept), service.findRestApiPolicy(ACCOUNT, REGION, apiId));
        iam.createRole("caller", "/", EMPTY_TRUST, null, 3600, null);
        assertEquals(Optional.of(kept), service.findRestApiPolicy(ACCOUNT, REGION, apiId));
        assertEquals(kept, service.policyAsKept(service.getRestApi(REGION, apiId)));

        service.updateRestApi(REGION, apiId, List.of(Map.of("op", "replace", "path", "/policy", "value", policy)));
        assertEquals(Optional.of(policy), service.findRestApiPolicy(ACCOUNT, REGION, apiId));
    }

    private static ApiGatewayService service(RegionResolver regionResolver, IamService iam) {
        Map<String, AccountAwareStorageBackend<?>> stores = new HashMap<>();
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                stores.computeIfAbsent(invocation.getArgument(1, String.class),
                        ignored -> AccountAwareStorageBackend.inMemory(ACCOUNT)));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudfront().domainSuffix()).thenReturn(Optional.empty());
        return new ApiGatewayService(storageFactory, config, mock(TlsCertificateManager.class), regionResolver,
                new ApiGatewayV2Service(storageFactory, config, regionResolver),
                new ApiGatewayClientCertificateService(storageFactory, null, Clock.systemUTC()), Clock.systemUTC(),
                iam);
    }
}

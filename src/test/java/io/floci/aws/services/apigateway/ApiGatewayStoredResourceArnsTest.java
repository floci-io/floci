package io.floci.aws.services.apigateway;

import com.fasterxml.jackson.core.type.TypeReference;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.services.apigateway.model.UsagePlan;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2ServiceFixture;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What IAM reads of the tags API Gateway keeps, by the ARN a request names: each kind of resource its tag operations
 * tag, of the V1 API and of the V2 one, from where the kind's tag operations keep them, and nothing for an ARN naming
 * none.
 */
class ApiGatewayStoredResourceArnsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final ApiGatewayService restApis = new ApiGatewayService(storage, ApiGatewayV2ServiceFixture.config(),
            mock(TlsCertificateManager.class), new RegionResolver(REGION, ACCOUNT));
    private final ApiGatewayV2Service apis = ApiGatewayV2ServiceFixture.service(storage, REGION, ACCOUNT);
    private final ApiGatewayStoredResourceArns stored = new ApiGatewayStoredResourceArns(restApis, apis);

    @Test
    void storedTagsReadEachKindTheArnNames() {
        String restApi = restApis.createRestApi(REGION, Map.of("name", "orders", "tags", Map.of("team", "blue")))
                .getId();
        restApis.createDeployment(REGION, restApi, Map.of("stageName", "prod"));
        restApis.tagStage(REGION, restApi, "prod", Map.of("team", "red"));
        String key = restApis.createApiKey(REGION, Map.of("name", "orders-key")).getId();
        restApis.tagApiKey(REGION, key, Map.of("team", "key"));
        String plan = restApis.createUsagePlan(REGION, Map.of("name", "orders-plan", "tags", Map.of("team", "plan")))
                .getId();
        String api = apis.createApi(REGION, Map.of("name", "http", "protocolType", "HTTP",
                "tags", Map.of("team", "green"))).getApiId();
        apis.createStage(REGION, api, Map.of("stageName", "live", "tags", Map.of("team", "live")));

        assertEquals(Map.of("team", "blue"), stored.storedTags(arn("/restapis/" + restApi)));
        assertEquals(Map.of("team", "red"), stored.storedTags(arn("/restapis/" + restApi + "/stages/prod")));
        assertEquals(Map.of("team", "key"), stored.storedTags(arn("/apikeys/" + key)));
        assertEquals(Map.of("team", "plan"), stored.storedTags(arn("/usageplans/" + plan)));
        assertEquals(Map.of("team", "green"), stored.storedTags(arn("/apis/" + api)));
        assertEquals(Map.of("team", "live"), stored.storedTags(arn("/apis/" + api + "/stages/live")));

        // Another account's, another Region's, a kind no tag operation tags, or nothing held: no tags.
        assertEquals(Map.of(), stored.storedTags("arn:aws:apigateway:us-east-1:111111111111:/restapis/" + restApi));
        assertEquals(Map.of(), stored.storedTags("arn:aws:apigateway:eu-west-1::/restapis/" + restApi));
        assertEquals(Map.of(), stored.storedTags(arn("/restapis/" + restApi + "/resources")));
        assertEquals(Map.of(), stored.storedTags(arn("/restapis/" + restApi + "/stages/missing")));
        assertEquals(Map.of(), stored.storedTags(arn("/restapis/missing")));
        assertEquals(Map.of(), stored.storedTags(arn("/apis/" + restApi)));
        assertEquals(Map.of(), stored.storedTags("arn:aws:lambda:us-east-1:000000000000:function:orders"));
        assertEquals(Map.of(), stored.storedTags("orders"));
    }

    /**
     * A custom domain name's tags are read, and a VPC link's from the API that holds it, the V1 one's or the V2 one's,
     * whose ARNs name a link alike: an untagged V1 link has none, a tagged V2 link its own.
     */
    @Test
    void storedTagsReadACustomDomainAndAVpcLinkOfEitherApi() {
        restApis.createDomainName(REGION, Map.of("domainName", "api.example.com",
                "regionalCertificateArn", "arn:aws:acm:us-east-1:000000000000:certificate/abc",
                "endpointConfiguration", Map.of("types", List.of("REGIONAL"))));
        restApis.tagDomainName(REGION, "api.example.com", Map.of("team", "domain"));
        String restLink = restApis.createVpcLink(REGION, Map.of("name", "rest-link", "targetArns",
                List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/orders/1"))).getId();
        String httpLink = apis.createVpcLink(REGION, Map.of("name", "http-link", "subnetIds", List.of("subnet-1")))
                .getVpcLinkId();
        apis.tagResource(arn("/vpclinks/" + httpLink), Map.of("team", "link"));

        assertEquals(Map.of("team", "domain"), stored.storedTags(arn("/domainnames/api.example.com")));
        assertEquals(Map.of(), stored.storedTags(arn("/vpclinks/" + restLink)));
        assertEquals(Map.of("team", "link"), stored.storedTags(arn("/vpclinks/" + httpLink)));
        assertEquals(Map.of(), stored.storedTags(arn("/domainnames/other.example.com")));
    }

    /**
     * A usage plan stored before keys carried the account is the default account's: IAM reads its tags as the handlers
     * load it, and leaves it under its key, as a read must that runs before the request is allowed.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void storedTagsReadALegacyUsagePlanInPlace() {
        InMemoryStorage<String, UsagePlan> raw = new InMemoryStorage<>();
        StorageFactory legacyStorage = mock(StorageFactory.class);
        when(legacyStorage.create(anyString(), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(legacyStorage.create(anyString(), anyString(), any(TypeReference.class), any(WriteProfile.class)))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        when(legacyStorage.create(eq("apigateway"), eq("apigateway-usageplans.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) new AccountAwareStorageBackend<>(raw, null, ACCOUNT));
        ApiGatewayService withLegacy = new ApiGatewayService(legacyStorage, ApiGatewayV2ServiceFixture.config(),
                mock(TlsCertificateManager.class), new RegionResolver(REGION, ACCOUNT));
        String plan = withLegacy.createUsagePlan(REGION, Map.of("name", "legacy", "tags", Map.of("team", "blue")))
                .getId();
        String prefixed = raw.keys().iterator().next();
        raw.put(prefixed.substring(ACCOUNT.length() + 1), raw.get(prefixed).orElseThrow());
        raw.delete(prefixed);
        Set<String> before = Set.copyOf(raw.keys());

        assertEquals(Map.of("team", "blue"), withLegacy.storedTags(arn("/usageplans/" + plan)));
        assertEquals(before, Set.copyOf(raw.keys()));
    }

    /** A read is a copy: a tag write after it changes what the next read sees, not what an earlier one returned. */
    @Test
    void storedTagsAreACopyOfWhatTheTagWritesReplace() {
        String restApi = restApis.createRestApi(REGION, Map.of("name", "orders", "tags", Map.of("team", "blue")))
                .getId();
        String api = apis.createApi(REGION, Map.of("name", "http", "protocolType", "HTTP",
                "tags", Map.of("team", "green"))).getApiId();
        Map<String, String> restApiTags = stored.storedTags(arn("/restapis/" + restApi));
        Map<String, String> apiTags = stored.storedTags(arn("/apis/" + api));

        restApis.tagResource(REGION, restApi, Map.of("team", "red"));
        apis.untagResource(arn("/apis/" + api), List.of("team"));

        assertEquals(Map.of("team", "blue"), restApiTags);
        assertEquals(Map.of("team", "green"), apiTags);
        assertEquals(Map.of("team", "red"), stored.storedTags(arn("/restapis/" + restApi)));
        assertEquals(Map.of(), stored.storedTags(arn("/apis/" + api)));
    }

    private static String arn(String path) {
        return "arn:aws:apigateway:" + REGION + "::" + path;
    }
}

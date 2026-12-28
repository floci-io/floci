package io.floci.aws.services.aps;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.aps.ApsWorkspaceKeys.Access;
import io.floci.aws.services.aps.model.PrometheusWorkspace;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsJsonHandler;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.testing.KmsKeyFixtures;
import jakarta.enterprise.inject.Instance;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The requests AMP makes to AWS KMS for a workspace's customer managed key: decided as the caller in the order the
 * generated table gives them, from AMP's endpoint in the request's Region, then the key itself; and the grant made as
 * AMP once they pass; then what AMP can do with the workspace's data as the key and that grant stand.
 */
class ApsWorkspaceKeysTest {

    private static final String REGION = "eu-west-1";
    private static final String KEY = "arn:aws:kms:eu-west-1:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20261223/eu-west-1/aps/"
            + "aws4_request, SignedHeaders=host, Signature=0";
    private static final String VIA = "aps.eu-west-1.amazonaws.com";

    private final IamEnforcementFilter iam = mock(IamEnforcementFilter.class);
    private final KmsService kms = mock(KmsService.class);
    private final KmsJsonHandler handler = mock(KmsJsonHandler.class);
    private final CortexAdminClient cortex = mock(CortexAdminClient.class);
    private final ServiceCallAuthorizer serviceCalls = mock(ServiceCallAuthorizer.class);
    private final IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
    private final ApsWorkspaceKeys keys = new ApsWorkspaceKeys(new CallerKeyRequests(iam, kms, handler), kms, cortex,
            serviceCalls, conditions);

    @Test
    void aRequestNamingNoKeyAsksNothingOfKms() {
        keys.authorize("CreateWorkspace", null, REGION, AUTHORIZATION);
        keys.make("CreateWorkspace", null, REGION);
        verifyNoInteractions(iam, kms, handler);
    }

    @Test
    void eachRequestIsDecidedAsTheCallerFromAmpsEndpointInTheRequestsRegionThenTheKey() {
        when(iam.enforces()).thenReturn(true);
        when(iam.forwardedRefusal(anyString(), any(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        keys.authorize("CreateWorkspace", KEY, REGION, AUTHORIZATION);

        ArgumentCaptor<IamAuthorizedActions.Forwarded> uses =
                ArgumentCaptor.forClass(IamAuthorizedActions.Forwarded.class);
        ArgumentCaptor<JsonNode> requests = ArgumentCaptor.forClass(JsonNode.class);
        verify(iam, times(2)).forwardedRefusal(eq(AUTHORIZATION), uses.capture(), eq(KEY), eq("111122223333"),
                eq(REGION), requests.capture());
        assertEquals(List.of("kms:DescribeKey", "kms:CreateGrant"),
                uses.getAllValues().stream().map(IamAuthorizedActions.Forwarded::action).toList());
        assertEquals(KEY, requests.getAllValues().get(0).path("KeyId").asString());
        JsonNode grant = requests.getAllValues().get(1);
        assertEquals(KEY, grant.path("KeyId").asString());
        assertEquals(VIA, grant.path("GranteePrincipal").asString());
        assertEquals(VIA, grant.path("RetiringPrincipal").asString());
        verify(kms).dataKeyRefusal(KEY, "111122223333", REGION);
    }

    @Test
    void aRequestTheCallerIsRefusedIsAnsweredWithKmsWordsAndTheRestAreNotAsked() {
        when(iam.enforces()).thenReturn(true);
        when(iam.forwardedRefusal(anyString(), any(), anyString(), anyString(), anyString(), any()))
                .thenReturn(Optional.of("User: u is not authorized to perform: kms:DescribeKey"));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, REGION, AUTHORIZATION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals("User: u is not authorized to perform: kms:DescribeKey", refused.getMessage());
        verify(iam, times(1)).forwardedRefusal(anyString(), any(), anyString(), anyString(), anyString(), any());
        verify(kms, never()).dataKeyRefusal(anyString(), anyString(), anyString());
    }

    @Test
    void aRequestNamingNoCredentialHasTheKeyAloneChecked() {
        when(iam.enforces()).thenReturn(true);
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(
                "Disabled", new AwsException("DisabledException", KEY + " is disabled.", 400))));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.authorize("CreateWorkspace", KEY, REGION, null));

        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertTrue(refused.getMessage().startsWith(KEY + " is disabled. (Service: Kms, Status Code: 400"),
                refused.getMessage());
        verify(iam, never()).forwardedRefusal(any(), any(), any(), any(), any(), any());
    }

    @Test
    void eachRequestIsMadeAsAmpInTheWorkspacesRegionAndWhatItAnswersRetiresTheGrant() {
        Response described = answer(JacksonConfig.jsonMapper().createObjectNode());
        Response granted = answer(JacksonConfig.jsonMapper().createObjectNode().put("GrantId", "grant-1"));
        when(handler.handle(eq("DescribeKey"), any(), any())).thenReturn(described);
        when(handler.handle(eq("CreateGrant"), any(), any())).thenReturn(granted);

        ApsWorkspaceKeys.Grants grants = keys.make("CreateWorkspace", KEY, REGION);

        ArgumentCaptor<JsonNode> request = ArgumentCaptor.forClass(JsonNode.class);
        InOrder order = inOrder(handler);
        order.verify(handler).handle(eq("DescribeKey"), request.capture(), eq(REGION));
        order.verify(handler).handle(eq("CreateGrant"), request.capture(), eq(REGION));
        assertEquals(KEY, request.getAllValues().get(0).path("KeyId").asString());
        assertEquals(VIA, request.getAllValues().get(1).path("GranteePrincipal").asString());
        verify(kms, never()).retireGrant(any(), any(), any(), any());
        assertEquals(List.of("grant-1"), grants.ids());

        grants.retire().run();
        verify(kms).retireGrant(null, KEY, "grant-1", REGION);
    }

    @Test
    void aWorkspaceWithoutAKeyOrWhoseKeyHoldsItsGrantAndGivesDataKeysIsUsable() {
        assertEquals(Access.USABLE, keys.access(workspace(null, null)));
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        assertEquals(Access.USABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        assertEquals("111122223333_ws-1", keys.readTenant(workspace(KEY, List.of("grant-1")), "111122223333_ws-1"));
        verifyNoInteractions(cortex);
    }

    @Test
    void aKeyAwsKmsRefusesADataKeyOnLeavesTheWorkspaceUnusableWhileItDoes() {
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(
                "Disabled", new AwsException("DisabledException", KEY + " is disabled.", 400))));

        assertEquals(Access.UNUSABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        assertEquals(ApsWorkspaceKeys.UNREADABLE_TENANT,
                keys.readTenant(workspace(KEY, List.of("grant-1")), "111122223333_ws-1"));
        // A workspace stored before Floci kept its grants is read by its key alone.
        assertEquals(Access.UNUSABLE, keys.access(workspace(KEY, null)));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());
        assertEquals(Access.USABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        verifyNoInteractions(cortex);
    }

    // Catches: a key policy denying AMP the data keys it asks for as itself leaving the workspace's data readable.
    @Test
    void aKeyPolicyDenyingAmpOneOfItsOwnRequestsLeavesTheWorkspaceUnusableWhileItDoes() {
        String workspace = "arn:aws:aps:" + REGION + ":111122223333:workspace/ws-1";
        Map<String, List<String>> context = Map.of("kms:EncryptionContext:aws:aps:arn", List.of(workspace));
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());
        when(conditions.jsonRequestConditions(anyString(), any(), eq(REGION), eq("111122223333"))).thenReturn(context);
        when(serviceCalls.enforces()).thenReturn(true);
        when(serviceCalls.authorize("aps", "kms:GenerateDataKey", KEY, null, null, context)).thenReturn(Decision.ALLOW);
        when(serviceCalls.authorize("aps", "kms:Decrypt", KEY, null, null, context)).thenReturn(Decision.DENY);

        assertEquals(Access.UNUSABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        assertEquals(ApsWorkspaceKeys.UNREADABLE_TENANT,
                keys.readTenant(workspace(KEY, List.of("grant-1")), "111122223333_ws-1"));
        ArgumentCaptor<JsonNode> sent = ArgumentCaptor.forClass(JsonNode.class);
        verify(conditions, times(4)).jsonRequestConditions(anyString(), sent.capture(), eq(REGION),
                eq("111122223333"));
        sent.getAllValues().forEach(request ->
                assertEquals(workspace, request.path("EncryptionContext").path("aws:aps:arn").asString()));

        when(serviceCalls.authorize("aps", "kms:Decrypt", KEY, null, null, context)).thenReturn(Decision.ALLOW);
        assertEquals(Access.USABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        verifyNoInteractions(cortex);
    }

    // Catches: AMP's requests and their condition keys worked out on every data-plane request with nothing to refuse.
    @Test
    void withIamEnforcementOffAmpsOwnRequestsAreNotWorkedOut() {
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        assertEquals(Access.USABLE, keys.access(workspace(KEY, List.of("grant-1"))));
        verify(serviceCalls, never()).authorize(anyString(), anyString(), anyString(), any(), any(), any());
        verifyNoInteractions(conditions);
    }

    // Catches: AMP's requests decided without the workspace's ARN as their encryption context, or without its grant.
    @Test
    @SuppressWarnings("unchecked")
    void aDenyOnTheWorkspacesEncryptionContextRefusesAmpWhatItsGrantAllowsAndOnlyForThatWorkspace() {
        ResourcePolicyProvider key = KmsKeyFixtures.keyWithGrant(KEY, "111122223333", KmsKeyFixtures.denying(
                "111122223333", "aps.amazonaws.com", "kms:Decrypt", "aws:aps:arn",
                "arn:aws:aps:" + REGION + ":111122223333:workspace/ws-1"), VIA, List.of("GenerateDataKey", "Decrypt"));
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        Instance<ResourcePolicyProvider> providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(invocation -> List.of(key).iterator());
        Instance<RequestConditionSpelling> spellings = mock(Instance.class);
        when(spellings.isUnsatisfied()).thenReturn(true);
        IamConditionContextResolver resolver = new IamConditionContextResolver(mock(Instance.class),
                mock(Instance.class), mock(Instance.class), mock(Instance.class), mock(Instance.class), spellings,
                mock(Instance.class), mock(Instance.class), new RequestContext(),
                new RegionResolver(REGION, "111122223333"), mock(EmulatorConfig.class), null,
                mock(ResolvedServiceCatalog.class));
        ApsWorkspaceKeys deciding = new ApsWorkspaceKeys(new CallerKeyRequests(iam, kms, handler), kms, cortex,
                new ServiceCallAuthorizer(config, new IamPolicyEvaluator(JacksonConfig.jsonMapper()), providers),
                resolver);
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        assertEquals(Access.UNUSABLE, deciding.access(workspace(KEY, List.of("grant-1"))));
        PrometheusWorkspace other = workspace(KEY, List.of("grant-1"));
        other.setArn("arn:aws:aps:" + REGION + ":111122223333:workspace/ws-2");
        assertEquals(Access.USABLE, deciding.access(other));
    }

    @Test
    void aWorkspaceStoredBeforeFlociKeptItsGrantsIsNotDecidedOnTheKeysPolicy() {
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.empty());

        assertEquals(Access.USABLE, keys.access(workspace(KEY, null)));
        verifyNoInteractions(serviceCalls, conditions);
    }

    // Catches: every grant in the key's account and Region read on each request, where the workspace's own are
    // enough.
    @Test
    void onlyTheWorkspacesOwnGrantsAreReadEachByItsId() {
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.of(grant("grant-1")));

        keys.access(workspace(KEY, List.of("grant-1")));

        verify(kms).findNamedGrant(null, "grant-1", REGION);
        verify(kms, never()).findKeyGrants(any());
    }

    // Catches: concurrent requests to a lost workspace each asking Cortex to delete its samples, or a Cortex refusing
    // the deletion asked again by every request; and a Cortex started later not deleting what was written since.
    @Test
    void aGrantNoLongerOnTheKeyLosesTheWorkspaceAndItsSamplesAreDeletedOnceInEachCortex() {
        String url = "http://cortex.test:9009";
        when(kms.findNamedGrant(null, "grant-1", REGION)).thenReturn(Optional.empty());
        when(cortex.inUse()).thenReturn(Optional.empty())
                .thenReturn(Optional.of(new CortexSidecarManager.InUse(url, 1, true)))
                .thenReturn(Optional.of(new CortexSidecarManager.InUse(url, 1, true)))
                .thenReturn(Optional.of(new CortexSidecarManager.InUse(url, 2, true)));
        PrometheusWorkspace workspace = workspace(KEY, List.of("grant-1"));

        // No Cortex in use, then the first one twice, then the next.
        for (int read = 0; read < 4; read++) {
            assertEquals(Access.LOST, keys.access(workspace));
        }

        verify(cortex, times(2)).deleteSamples(url, "111122223333_ws-1");
    }

    @Test
    void aKeyAwsKmsNoLongerHoldsLosesTheWorkspaceWhetherOrNotItKeptItsGrants() {
        when(kms.dataKeyRefusal(KEY, "111122223333", REGION)).thenReturn(Optional.of(new KmsService.KeyRefusal(
                null, new AwsException("NotFoundException", "Key '" + KEY + "' does not exist", 400))));

        assertEquals(Access.LOST, keys.access(workspace(KEY, List.of("grant-1"))));
        assertEquals(Access.LOST, keys.access(workspace(KEY, null)));
    }

    @Test
    void aKeyKmsRefusesInTheWorkspacesRegionIsAValidationErrorAndNoGrantIsMade() {
        String elsewhere = "arn:aws:kms:us-west-2:111122223333:key/1234abcd-12ab-34cd-56ef-1234567890ab";
        when(handler.handle(eq("DescribeKey"), any(), eq(REGION)))
                .thenThrow(new AwsException("NotFoundException", "Invalid arn us-west-2", 400));

        AwsException refused = assertThrows(AwsException.class,
                () -> keys.make("CreateWorkspace", elsewhere, REGION));

        assertEquals("ValidationException", refused.getErrorCode());
        assertTrue(refused.getMessage().startsWith("Invalid arn us-west-2"), refused.getMessage());
        verify(handler, never()).handle(eq("CreateGrant"), any(), any());
        verify(kms, never()).retireGrant(any(), any(), any(), any());
    }

    private static PrometheusWorkspace workspace(String key, List<String> grants) {
        PrometheusWorkspace workspace = new PrometheusWorkspace();
        workspace.setWorkspaceId("ws-1");
        workspace.setArn("arn:aws:aps:" + REGION + ":111122223333:workspace/ws-1");
        workspace.setKmsKeyArn(key);
        workspace.setKmsGrantIds(grants);
        return workspace;
    }

    private static KmsGrant grant(String id) {
        KmsGrant grant = new KmsGrant();
        grant.setGrantId(id);
        return grant;
    }

    /** A response of AWS KMS's, with {@code body}. */
    private static Response answer(JsonNode body) {
        Response response = mock(Response.class);
        when(response.getEntity()).thenReturn(body);
        return response;
    }
}

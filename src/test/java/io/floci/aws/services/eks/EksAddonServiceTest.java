package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JacksonExceptions;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.eks.model.Addon;
import io.floci.aws.services.eks.model.AddonInfo;
import io.floci.aws.services.eks.model.AddonPodIdentityAssociation;
import io.floci.aws.services.eks.model.AddonVersionInfo;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ClusterStatus;
import io.floci.aws.services.eks.model.CreateAddonRequest;
import io.floci.aws.services.eks.model.Update;
import io.floci.aws.services.eks.model.UpdateAddonRequest;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EksAddonServiceTest {

    private static final String ACCOUNT = "123456789012";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/addon-role";

    @Test
    void createAndDescribeAddon() throws Exception {
        Fixture fixture = fixture();
        CreateAddonRequest request = new CreateAddonRequest(
                "vpc-cni",
                "v1.18.1-eksbuild.1",
                ROLE,
                "OVERWRITE",
                "token-1",
                "{\"env\":{\"foo\":\"bar\"}}",
                Map.of("env", "prod"),
                null
        );

        Addon created = fixture.service.create(fixture.cluster, request);

        assertEquals("vpc-cni", created.addonName());
        assertEquals("test-cluster", created.clusterName());
        assertEquals("v1.18.1-eksbuild.1", created.addonVersion());
        assertEquals("ACTIVE", created.status());
        assertNotNull(created.addonArn());
        assertTrue(created.addonArn().startsWith("arn:aws:eks:us-east-1:123456789012:addon/test-cluster/vpc-cni/"));
        assertEquals(ROLE, created.serviceAccountRoleArn());
        assertEquals("{\"env\":{\"foo\":\"bar\"}}", created.configurationValues());
        assertEquals(Map.of("env", "prod"), created.tags());
        assertNotNull(created.health());
        assertTrue(created.health().issues().isEmpty());
        assertEquals("aws", created.owner());
        assertEquals("eks", created.publisher());
        assertTrue(created.createdAt() > 0);
        assertEquals(created.createdAt(), created.modifiedAt());

        // Serialization roundtrip
        EksAddonService.StoredAddon stored = fixture.storage.scan(k -> true).getFirst();
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        EksAddonService.StoredAddon restored = mapper.readValue(
                mapper.writeValueAsBytes(stored), EksAddonService.StoredAddon.class);
        assertEquals(stored, restored);

        // Describe returns the same addon
        Addon described = fixture.service.describe(fixture.cluster, "vpc-cni");
        assertEquals(created, described);
    }

    @Test
    void createResolvesDefaultVersionWhenOmitted() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");

        CreateAddonRequest request = new CreateAddonRequest(
                "vpc-cni",
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );

        Addon created = fixture.service.create(fixture.cluster, request);
        assertEquals(catalogDefault("vpc-cni", "1.29"), created.addonVersion());
    }

    @Test
    void createRejectsUnknownAddonAndUnsupportedVersion() {
        Fixture fixture = fixture();

        CreateAddonRequest unknownAddon = new CreateAddonRequest(
                "unknown-plugin",
                null,
                null,
                null,
                null,
                null,
                null,
                null
        );
        AwsException ex1 = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, unknownAddon));
        assertEquals("InvalidParameterException", ex1.getErrorCode());
        assertEquals(400, ex1.getHttpStatus());
        assertTrue(ex1.getMessage().contains("unknown-plugin"));

        CreateAddonRequest badVersion = new CreateAddonRequest(
                "vpc-cni",
                "v99.99.99",
                null,
                null,
                null,
                null,
                null,
                null
        );
        AwsException ex2 = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, badVersion));
        assertEquals("InvalidParameterException", ex2.getErrorCode());
        assertEquals(400, ex2.getHttpStatus());
        assertTrue(ex2.getMessage().contains("Addon version specified is not supported"));
    }

    @Test
    void retriesAreIdempotentButConflictingRequestsAndDuplicatesFail() {
        Fixture fixture = fixture();
        CreateAddonRequest request = new CreateAddonRequest(
                "coredns",
                "v1.11.1-eksbuild.4",
                null,
                null,
                "retry-token",
                null,
                Map.of("k", "v"),
                null
        );

        Addon first = fixture.service.create(fixture.cluster, request);
        Addon retry = fixture.service.create(fixture.cluster, request);
        assertEquals(first, retry);

        // Same token with different parameters throws InvalidParameterException
        CreateAddonRequest conflict = new CreateAddonRequest(
                "coredns",
                "v1.11.1-eksbuild.4",
                ROLE,
                null,
                "retry-token",
                null,
                Map.of("k", "v"),
                null
        );
        AwsException exConflict = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, conflict));
        assertEquals("InvalidParameterException", exConflict.getErrorCode());
        assertEquals(400, exConflict.getHttpStatus());

        // Duplicate addon with different token throws ResourceInUseException (409)
        CreateAddonRequest duplicate = new CreateAddonRequest(
                "coredns",
                "v1.11.1-eksbuild.4",
                null,
                null,
                "different-token",
                null,
                Map.of(),
                null
        );
        AwsException exDup = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, duplicate));
        assertEquals("ResourceInUseException", exDup.getErrorCode());
        assertEquals(409, exDup.getHttpStatus());
    }

    @Test
    void updateAddonValidationsAndModifiedAt() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.30");
        CreateAddonRequest createReq = new CreateAddonRequest(
                "vpc-cni",
                "v1.18.1-eksbuild.1",
                null,
                null,
                null,
                null,
                null,
                null
        );
        Addon created = fixture.service.create(fixture.cluster, createReq);

        // Update version to another supported version
        UpdateAddonRequest updateReq = new UpdateAddonRequest(
                "v1.18.5-eksbuild.1",
                ROLE,
                "OVERWRITE",
                "up-token",
                "{\"some\":\"config\"}",
                null
        );
        Update update = fixture.service.update(fixture.cluster, "vpc-cni", updateReq);
        assertEquals("Successful", update.status());
        assertEquals("AddonUpdate", update.type());
        assertNotNull(update.id());
        assertTrue(update.errors().isEmpty());

        Addon updated = fixture.service.describe(fixture.cluster, "vpc-cni");
        assertEquals("v1.18.5-eksbuild.1", updated.addonVersion());
        assertEquals(ROLE, updated.serviceAccountRoleArn());
        assertEquals("{\"some\":\"config\"}", updated.configurationValues());
        assertTrue(updated.modifiedAt() >= created.createdAt());

        // Update with unsupported version fails
        UpdateAddonRequest badUpdate = new UpdateAddonRequest("v0.0.0", null, null, null, null, null);
        AwsException exBad = assertThrows(AwsException.class, () ->
                fixture.service.update(fixture.cluster, "vpc-cni", badUpdate));
        assertEquals("InvalidParameterException", exBad.getErrorCode());

        // Update non-existent addon fails
        assertThrows(AwsException.class, () ->
                fixture.service.update(fixture.cluster, "kube-proxy", updateReq));
    }

    @Test
    void anAddonStaysCreatingUntilItsWorkInTheNodeIsOverThenActive() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "vpc-cni", "v1.18.1-eksbuild.1", null, null, null, null, null, null));

        Addon creating = fixture.service.transition(fixture.cluster, "vpc-cni", "ACTIVE", "CREATING").orElseThrow();
        assertEquals("CREATING", creating.status());
        assertEquals("CREATING", fixture.service.describe(fixture.cluster, "vpc-cni").status());
        // not from a status the add-on is not in
        assertTrue(fixture.service.transition(fixture.cluster, "vpc-cni", "ACTIVE", "CREATING").isEmpty());

        Addon active = fixture.service.transition(fixture.cluster, "vpc-cni", "CREATING", "ACTIVE").orElseThrow();
        assertEquals("ACTIVE", active.status());
        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "vpc-cni").status());
    }

    @Test
    void anUpdateKeepsAnAddonCreatingUntilItsWorkInTheNodeIsOver() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "vpc-cni", "v1.18.1-eksbuild.1", null, null, null, null, null, null));
        fixture.service.transition(fixture.cluster, "vpc-cni", "ACTIVE", "CREATING");
        UpdateAddonRequest update = new UpdateAddonRequest(
                "v1.18.5-eksbuild.1", ROLE, "OVERWRITE", "up-token", "{\"some\":\"config\"}", null);

        fixture.service.update(fixture.cluster, "vpc-cni", update);
        assertEquals("CREATING", fixture.service.describe(fixture.cluster, "vpc-cni").status());

        fixture.service.transition(fixture.cluster, "vpc-cni", "CREATING", "ACTIVE");
        fixture.service.update(fixture.cluster, "vpc-cni", update);
        assertEquals("ACTIVE", fixture.service.describe(fixture.cluster, "vpc-cni").status());
    }

    @Test
    void aTransitionOfADeletedAddonDoesNothing() {
        Fixture fixture = fixture();
        fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "vpc-cni", "v1.18.1-eksbuild.1", null, null, null, null, null, null));
        fixture.service.delete(fixture.cluster, "vpc-cni", false);

        assertTrue(fixture.service.transition(fixture.cluster, "vpc-cni", "ACTIVE", "CREATING").isEmpty());
    }

    @Test
    void deleteAddonReturnsDeletedAndRemovesFromStore() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        CreateAddonRequest request = new CreateAddonRequest("kube-proxy", null, null, null, null, null, null, null);
        Addon created = fixture.service.create(fixture.cluster, request);

        Addon deleted = fixture.service.delete(fixture.cluster, "kube-proxy", false);
        assertEquals("DELETING", deleted.status());
        assertEquals("kube-proxy", deleted.addonName());

        AwsException ex = assertThrows(AwsException.class, () ->
                fixture.service.describe(fixture.cluster, "kube-proxy"));
        assertEquals("ResourceNotFoundException", ex.getErrorCode());
        assertEquals(404, ex.getHttpStatus());

        assertThrows(AwsException.class, () ->
                fixture.service.delete(fixture.cluster, "kube-proxy", false));
    }

    @Test
    void updatesAreListedWhateverTheClustersStatus() {
        Fixture fixture = fixture();
        fixture.service.recordUpdate(fixture.cluster, "LoggingUpdate", List.of(), null);
        fixture.cluster.setStatus(ClusterStatus.UPDATING);

        assertEquals(1, fixture.service.listUpdateIds(fixture.cluster, null, null, null, null).items().size());
    }

    @Test
    void updatesPageOldestFirstWhateverTheLexicalOrderOfTheirIds() {
        Fixture fixture = fixture();
        String prefix = fixture.cluster.getArn() + "/" + fixture.cluster.getCreatedAt() + "/";
        // Created in the order z, m, a: oldest first is not the lexical order of the ids.
        List<String> ids = List.of("z-update", "m-update", "a-update");
        for (int i = 0; i < ids.size(); i++) {
            fixture.updatesStorage.put(prefix + ids.get(i), new EksAddonService.StoredUpdate(
                    new Update(ids.get(i), "Successful", "LoggingUpdate", List.of(), 1_700_000_000.0 + i, List.of()),
                    null, null));
        }

        PaginatedResult<String> first = fixture.service.listUpdateIds(fixture.cluster, null, null, 2, null);
        assertEquals(List.of("z-update", "m-update"), first.items());
        PaginatedResult<String> second = fixture.service.listUpdateIds(fixture.cluster, null, null, 2, first.nextToken());
        assertEquals(List.of("a-update"), second.items());
    }

    @Test
    void anUpdateToAnAddonNamedWithSpacesIsListedUnderTheTrimmedName() {
        Fixture fixture = fixture();
        fixture.service.recordUpdate(fixture.cluster, "AddonUpdate", List.of(), " vpc-cni ");

        assertEquals(1, fixture.service.listUpdateIds(fixture.cluster, "vpc-cni", null, null, null).items().size());
        assertEquals(1, fixture.service.listUpdateIds(fixture.cluster, " VPC-CNI", null, null, null).items().size());
        assertEquals(0, fixture.service.listUpdateIds(fixture.cluster, null, null, null, null).items().size());
    }

    @Test
    void hasAddonFindsAnInstalledAddonWhateverTheCaseOfTheName() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "eks-pod-identity-agent", null, null, null, null, null, null, null));

        assertTrue(fixture.service.hasAddon(fixture.cluster, " EKS-Pod-Identity-Agent "));
        assertFalse(fixture.service.hasAddon(fixture.cluster, "coredns"));
    }

    /** The node asks whether the agent is stored when it starts, which can be while the cluster is not ACTIVE. */
    @Test
    void anAddonIsInstalledWhileItIsStoredWhateverTheClustersStatus() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "eks-pod-identity-agent", null, null, null, null, null, null, null));
        Cluster sameName = new Cluster();
        sameName.setName("test-cluster");
        sameName.setArn(fixture.cluster.getArn());
        sameName.setCreatedAt(Instant.parse("2026-09-21T12:00:00Z"));

        assertTrue(fixture.service.isInstalled(fixture.cluster, "eks-pod-identity-agent"));
        assertTrue(fixture.service.isInstalled(fixture.cluster, " EKS-Pod-Identity-Agent "));
        assertFalse(fixture.service.isInstalled(fixture.cluster, "coredns"));
        assertFalse(fixture.service.isInstalled(fixture.cluster, null));
        assertFalse(fixture.service.isInstalled(null, "eks-pod-identity-agent"));
        // A cluster recreated under the same name starts without the earlier one's add-ons.
        assertFalse(fixture.service.isInstalled(sameName, "eks-pod-identity-agent"));

        fixture.cluster.setStatus(ClusterStatus.UPDATING);
        assertTrue(fixture.service.isInstalled(fixture.cluster, "eks-pod-identity-agent"));

        fixture.cluster.setStatus(ClusterStatus.ACTIVE);
        fixture.service.delete(fixture.cluster, "eks-pod-identity-agent", false);
        assertFalse(fixture.service.isInstalled(fixture.cluster, "eks-pod-identity-agent"));
    }

    /**
     * Restoring a cluster at startup asks whether an add-on is installed with no request, so the request context
     * holds the default account; the add-on is still found in the cluster's account.
     */
    @Test
    void anAddonIsFoundInTheClustersAccountWhateverTheRequestsAccount() {
        RequestContext request = new RequestContext();
        @SuppressWarnings("unchecked")
        Instance<RequestContext> context = mock(Instance.class);
        when(context.get()).thenReturn(request);
        AccountAwareStorageBackend<EksAddonService.StoredAddon> storage =
                new AccountAwareStorageBackend<>(new InMemoryStorage<>(), context, "000000000000");
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        EksAddonService service = new EksAddonService(storage, new InMemoryStorage<>(), new InMemoryStorage<>(),
                fixture.catalog(), fixture.iam(), fixture.podIdentityAssociations());

        request.setAccountId(ACCOUNT);
        service.create(fixture.cluster(), new CreateAddonRequest(
                "eks-pod-identity-agent", null, null, null, null, null, null, null));
        request.setAccountId("000000000000");

        assertTrue(service.isInstalled(fixture.cluster(), "eks-pod-identity-agent"));
    }

    @Test
    void listAddonsWithPagination() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");

        fixture.service.create(fixture.cluster, new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null));
        fixture.service.create(fixture.cluster, new CreateAddonRequest("coredns", null, null, null, null, null, null, null));
        fixture.service.create(fixture.cluster, new CreateAddonRequest("kube-proxy", null, null, null, null, null, null, null));

        // List all
        EksAddonService.AddonNamesPage allPage = fixture.service.list(fixture.cluster, null, null);
        assertEquals(3, allPage.addons().size());
        assertEquals(List.of("coredns", "kube-proxy", "vpc-cni"), allPage.addons());
        assertNull(allPage.nextToken());

        // Paginate limit 1
        EksAddonService.AddonNamesPage p1 = fixture.service.list(fixture.cluster, 1, null);
        assertEquals(1, p1.addons().size());
        assertEquals("coredns", p1.addons().getFirst());
        assertNotNull(p1.nextToken());

        EksAddonService.AddonNamesPage p2 = fixture.service.list(fixture.cluster, 1, p1.nextToken());
        assertEquals(1, p2.addons().size());
        assertEquals("kube-proxy", p2.addons().getFirst());
        assertNotNull(p2.nextToken());

        EksAddonService.AddonNamesPage p3 = fixture.service.list(fixture.cluster, 1, p2.nextToken());
        assertEquals(1, p3.addons().size());
        assertEquals("vpc-cni", p3.addons().getFirst());
        assertNull(p3.nextToken());

        // Invalid maxResults
        assertThrows(AwsException.class, () -> fixture.service.list(fixture.cluster, 0, null));
        assertThrows(AwsException.class, () -> fixture.service.list(fixture.cluster, 101, null));
    }

    @Test
    void clusterDeletionCleansAddonsAndRecreationCannotInheritThem() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        fixture.service.create(fixture.cluster, new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null));

        assertEquals(1, fixture.service.list(fixture.cluster, null, null).addons().size());

        fixture.service.deleteClusterAddons(fixture.cluster);
        assertTrue(fixture.storage.scan(k -> true).isEmpty());

        // Recreated cluster with new createdAt cannot inherit old addons or pagination tokens
        fixture.service.create(fixture.cluster, new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null));
        fixture.service.create(fixture.cluster, new CreateAddonRequest("coredns", null, null, null, null, null, null, null));
        EksAddonService.AddonNamesPage pageBefore = fixture.service.list(fixture.cluster, 1, null);
        assertNotNull(pageBefore.nextToken());

        fixture.cluster.setCreatedAt(fixture.cluster.getCreatedAt().plusSeconds(10));
        assertTrue(fixture.service.list(fixture.cluster, null, null).addons().isEmpty());
    }

    @Test
    void deletedAuthorizationArnIsHiddenFromReadsReplacedOnRecreationAndPurgedWithCluster() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        CreateAddonRequest request = new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null);
        String original = fixture.service.create(fixture.cluster, request).addonArn();
        fixture.service.delete(fixture.cluster, "vpc-cni", false);
        assertEquals(Optional.of(original), fixture.service.authorizationArn(fixture.cluster, "vpc-cni"));
        assertTrue(fixture.service.list(fixture.cluster, null, null).addons().isEmpty());
        assertThrows(AwsException.class, () -> fixture.service.describe(fixture.cluster, "vpc-cni"));
        String replacement = fixture.service.create(fixture.cluster, request).addonArn();
        assertNotEquals(original, replacement);
        assertEquals(Optional.of(replacement), fixture.service.authorizationArn(fixture.cluster, "vpc-cni"));
        fixture.service.delete(fixture.cluster, "vpc-cni", false);
        Instant previousCreation = fixture.cluster.getCreatedAt();
        fixture.cluster.setCreatedAt(previousCreation.plusSeconds(10));
        assertTrue(fixture.service.authorizationArn(fixture.cluster, "vpc-cni").isEmpty());
        fixture.cluster.setCreatedAt(previousCreation);
        fixture.service.deleteClusterAddons(fixture.cluster);
        assertTrue(fixture.service.authorizationArn(fixture.cluster, "vpc-cni").isEmpty());
    }

    @Test
    void inactiveClusterRejectsOperations() {
        Fixture fixture = fixture();
        fixture.cluster.setStatus(ClusterStatus.CREATING);

        CreateAddonRequest request = new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null);
        assertThrows(AwsException.class, () -> fixture.service.create(fixture.cluster, request));
        assertThrows(AwsException.class, () -> fixture.service.describe(fixture.cluster, "vpc-cni"));
        assertThrows(AwsException.class, () -> fixture.service.list(fixture.cluster, null, null));
        assertThrows(AwsException.class, () -> fixture.service.update(fixture.cluster, "vpc-cni", null));
        assertThrows(AwsException.class, () -> fixture.service.delete(fixture.cluster, "vpc-cni", false));
    }

    @Test
    void describeUpdateAndNotFound() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");
        fixture.service.create(fixture.cluster, new CreateAddonRequest("vpc-cni", null, null, null, null, null, null, null));

        Update update = fixture.service.update(fixture.cluster, "vpc-cni",
                new UpdateAddonRequest("v1.18.1-eksbuild.1", null, null, null, null, null));
        assertNotNull(update.id());
        assertEquals("Successful", update.status());
        assertEquals("AddonUpdate", update.type());

        // Describe without addonName filter
        Update fetched = fixture.service.describeUpdate(fixture.cluster, update.id(), null);
        assertEquals(update.id(), fetched.id());
        assertEquals("Successful", fetched.status());

        // Describe with matching addonName filter
        Update fetchedFiltered = fixture.service.describeUpdate(fixture.cluster, update.id(), "vpc-cni");
        assertEquals(update.id(), fetchedFiltered.id());

        // Describe with mismatched addonName filter
        AwsException exMismatch = assertThrows(AwsException.class, () ->
                fixture.service.describeUpdate(fixture.cluster, update.id(), "coredns"));
        assertEquals("ResourceNotFoundException", exMismatch.getErrorCode());
        assertEquals(404, exMismatch.getHttpStatus());

        // Describe nonexistent updateId
        AwsException exNotFound = assertThrows(AwsException.class, () ->
                fixture.service.describeUpdate(fixture.cluster, "missing-update-id", null));
        assertEquals("ResourceNotFoundException", exNotFound.getErrorCode());
        assertEquals(404, exNotFound.getHttpStatus());
    }

    @Test
    void podIdentityAssociationsLifecycle() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");

        AddonPodIdentityAssociation assoc1 = new AddonPodIdentityAssociation(ROLE, "aws-node");
        CreateAddonRequest request = new CreateAddonRequest(
                "vpc-cni", null, null, null, null, null, null, List.of(assoc1));

        Addon created = fixture.service.create(fixture.cluster, request);
        assertEquals(1, created.podIdentityAssociations().size());
        String assocArn = created.podIdentityAssociations().getFirst();

        // Verify association was created in kube-system namespace
        EksPodIdentityAssociationService.Page page = fixture.podIdentityAssociations.list(
                fixture.cluster, "kube-system", "aws-node", null, null);
        assertEquals(1, page.associations().size());
        assertEquals(assocArn, page.associations().getFirst().associationArn());

        // Update with same or new association succeeds without duplicate error
        Update update = fixture.service.update(fixture.cluster, "vpc-cni",
                new UpdateAddonRequest(null, null, null, null, null, List.of(assoc1)));
        assertNotNull(update.id());
        // Verify UpdateParam for PodIdentityAssociations is JSON string, not Java toString()
        assertTrue(update.params().stream().anyMatch(p ->
                "PodIdentityAssociations".equals(p.type())
                && p.value().contains("\"roleArn\"")
                && !p.value().startsWith("AddonPodIdentityAssociation[")
        ));

        // Re-read addon and verify association still present in kube-system
        Addon updated = fixture.service.describe(fixture.cluster, "vpc-cni");
        assertEquals(1, updated.podIdentityAssociations().size());

        // Update with invalid association fails validation BEFORE deleting existing associations
        AddonPodIdentityAssociation invalidAssoc = new AddonPodIdentityAssociation(
                "arn:aws:iam::" + ACCOUNT + ":role/non-existent-role", "aws-node");
        AwsException exInvalidUpdate = assertThrows(AwsException.class, () ->
                fixture.service.update(fixture.cluster, "vpc-cni",
                        new UpdateAddonRequest(null, null, null, null, null, List.of(invalidAssoc))));
        assertEquals("InvalidParameterException", exInvalidUpdate.getErrorCode());
        // Verify existing association was NOT deleted
        Addon afterFailedUpdate = fixture.service.describe(fixture.cluster, "vpc-cni");
        assertEquals(1, afterFailedUpdate.podIdentityAssociations().size());
        EksPodIdentityAssociationService.Page stillThere = fixture.podIdentityAssociations.list(
                fixture.cluster, "kube-system", "aws-node", null, null);
        assertEquals(1, stillThere.associations().size());

        // Delete with preserve=false removes association from cluster
        fixture.service.delete(fixture.cluster, "vpc-cni", false);
        EksPodIdentityAssociationService.Page afterDelete = fixture.podIdentityAssociations.list(
                fixture.cluster, "kube-system", "aws-node", null, null);
        assertTrue(afterDelete.associations().isEmpty());

        // Re-creating addon with the same association now succeeds because old one was deleted
        Addon recreated = fixture.service.create(fixture.cluster, request);
        assertEquals(1, recreated.podIdentityAssociations().size());

        // Delete with preserve=true keeps the association in cluster
        fixture.service.delete(fixture.cluster, "vpc-cni", true);
        EksPodIdentityAssociationService.Page afterPreserveDelete = fixture.podIdentityAssociations.list(
                fixture.cluster, "kube-system", "aws-node", null, null);
        assertEquals(1, afterPreserveDelete.associations().size());
    }

    @Test
    void explicitVersionMustBeCompatibleWithClusterKubernetesVersion() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");

        // v1.14.0-eksbuild.3 is only compatible with k8s 1.28
        CreateAddonRequest reqIncompatible = new CreateAddonRequest(
                "vpc-cni", "v1.14.0-eksbuild.3", null, null, null, null, null, null);
        AwsException exCreate = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, reqIncompatible));
        assertEquals("InvalidParameterException", exCreate.getErrorCode());
        assertEquals(400, exCreate.getHttpStatus());

        // Compatible version works
        CreateAddonRequest reqCompatible = new CreateAddonRequest(
                "vpc-cni", "v1.18.1-eksbuild.1", null, null, null, null, null, null);
        Addon created = fixture.service.create(fixture.cluster, reqCompatible);
        assertEquals("v1.18.1-eksbuild.1", created.addonVersion());

        // Updating to incompatible version fails
        UpdateAddonRequest updateIncompatible = new UpdateAddonRequest(
                "v1.14.0-eksbuild.3", null, null, null, null, null);
        AwsException exUpdate = assertThrows(AwsException.class, () ->
                fixture.service.update(fixture.cluster, "vpc-cni", updateIncompatible));
        assertEquals("InvalidParameterException", exUpdate.getErrorCode());
        assertEquals(400, exUpdate.getHttpStatus());
    }

    @Test
    void clusterVersionOutsideCatalogRangeAllowsCatalogVersionsAndResolvesDefault() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.40");

        // Create with no version resolves a default version from the catalog without error
        CreateAddonRequest reqDefault = new CreateAddonRequest(
                "vpc-cni", null, null, null, null, null, null, null);
        Addon created = fixture.service.create(fixture.cluster, reqDefault);
        assertNotNull(created.addonVersion());
        assertEquals("ACTIVE", created.status());

        // Update with another valid catalog version succeeds
        Update update = fixture.service.update(fixture.cluster, "vpc-cni",
                new UpdateAddonRequest("v1.18.1-eksbuild.1", null, null, null, null, null));
        assertNotNull(update.id());
        Addon updated = fixture.service.describe(fixture.cluster, "vpc-cni");
        assertEquals("v1.18.1-eksbuild.1", updated.addonVersion());

        // Updating with a version NOT in catalog at all still fails
        UpdateAddonRequest updateBad = new UpdateAddonRequest(
                "v99.0.0", null, null, null, null, null);
        AwsException ex = assertThrows(AwsException.class, () ->
                fixture.service.update(fixture.cluster, "vpc-cni", updateBad));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void clusterVersion132SupportedInCatalog() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.32");

        CreateAddonRequest reqKubeProxy = new CreateAddonRequest(
                "kube-proxy", null, null, null, null, null, null, null);
        Addon created = fixture.service.create(fixture.cluster, reqKubeProxy);
        assertEquals(catalogDefault("kube-proxy", "1.32"), created.addonVersion());

        // Incompatible version (v1.14.0 only compatible with 1.28) is rejected
        CreateAddonRequest reqIncompatible = new CreateAddonRequest(
                "vpc-cni", "v1.14.0-eksbuild.3", null, null, null, null, null, null);
        AwsException ex = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, reqIncompatible));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
    }

    @Test
    void everySupportedKubernetesVersionResolvesEveryAddonAndAcceptsItsOldestBuild() {
        Fixture fixture = fixture();
        for (String clusterVersion : catalogClusterVersions()) {
            for (String addon : List.of("vpc-cni", "coredns", "kube-proxy", "eks-pod-identity-agent",
                    "aws-ebs-csi-driver", "amazon-cloudwatch-observability")) {
                assertEquals(Optional.of(catalogDefault(addon, clusterVersion)),
                        fixture.catalog.resolveDefaultVersion(addon, clusterVersion), addon + " " + clusterVersion);
                String oldest = catalogCompatible(addon, clusterVersion).getLast();
                assertTrue(fixture.catalog.isVersionSupported(addon, oldest, clusterVersion), addon + " " + oldest);
            }
        }
        // Infrastructure pins older builds, as paynet does on 1.34 with coredns v1.13.2-eksbuild.10.
        fixture.cluster.setVersion("1.34");
        String pinned = catalogCompatible("coredns", "1.34").getLast();
        assertEquals(pinned, fixture.service.create(fixture.cluster, new CreateAddonRequest(
                "coredns", pinned, null, null, null, null, null, null)).addonVersion());
    }

    @Test
    void versionFilteredAnswerKeepsOnlyThatVersionsCompatibility() {
        Fixture fixture = fixture();
        AddonInfo coredns = fixture.service.describeAddonVersions(
                "coredns", "1.34", null, null, null, null, null).addons().getFirst();
        assertTrue(coredns.addonVersions().stream().flatMap(v -> v.compatibilities().stream())
                .allMatch(c -> "1.34".equals(c.clusterVersion())));
        // The first entry flagged default is 1.34's default, not a newer release that is 1.35's.
        assertEquals(catalogDefault("coredns", "1.34"), coredns.addonVersions().stream()
                .filter(v -> v.compatibilities().stream().anyMatch(c -> Boolean.TRUE.equals(c.defaultVersion())))
                .findFirst().orElseThrow().addonVersion());
    }

    @Test
    void describeAddonVersionsWithFilteringAndPagination() {
        Fixture fixture = fixture();

        // All addons
        EksAddonService.AddonVersionsPage all = fixture.service.describeAddonVersions(
                null, null, null, null, null, null, null);
        assertTrue(all.addons().size() >= 4);

        // Filter by addonName
        EksAddonService.AddonVersionsPage vpcCniOnly = fixture.service.describeAddonVersions(
                "vpc-cni", null, null, null, null, null, null);
        assertEquals(1, vpcCniOnly.addons().size());
        assertEquals("vpc-cni", vpcCniOnly.addons().getFirst().addonName());

        // Filter by kubernetesVersion
        EksAddonService.AddonVersionsPage k8s128 = fixture.service.describeAddonVersions(
                "vpc-cni", "1.28", null, null, null, null, null);
        assertEquals(1, k8s128.addons().size());
        AddonInfo info128 = k8s128.addons().getFirst();
        assertTrue(info128.addonVersions().stream()
                .anyMatch(v -> "v1.16.0-eksbuild.1".equals(v.addonVersion())));

        // Unknown addon returns empty list
        EksAddonService.AddonVersionsPage empty = fixture.service.describeAddonVersions(
                "unknown-addon", null, null, null, null, null, null);
        assertTrue(empty.addons().isEmpty());

        // Pagination
        EksAddonService.AddonVersionsPage page1 = fixture.service.describeAddonVersions(
                null, null, 2, null, null, null, null);
        assertEquals(2, page1.addons().size());
        assertNotNull(page1.nextToken());

        EksAddonService.AddonVersionsPage page2 = fixture.service.describeAddonVersions(
                null, null, 2, page1.nextToken(), null, null, null);
        assertTrue(page2.addons().size() >= 2);
    }

    @Test
    void roleArnAndTagValidations() {
        Fixture fixture = fixture();
        fixture.cluster.setVersion("1.29");

        // Bad role ARN format
        CreateAddonRequest badRoleArn = new CreateAddonRequest(
                "vpc-cni", null, "invalid-arn", null, null, null, null, null);
        AwsException exRole = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, badRoleArn));
        assertEquals("InvalidParameterException", exRole.getErrorCode());

        // Non-existent role
        when(fixture.iam.findRole("123456789012", "missing-role")).thenReturn(Optional.empty());
        CreateAddonRequest missingRole = new CreateAddonRequest(
                "vpc-cni", null, "arn:aws:iam::123456789012:role/missing-role", null, null, null, null, null);
        AwsException exMiss = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, missingRole));
        assertEquals("InvalidParameterException", exMiss.getErrorCode());
        assertTrue(exMiss.getMessage().contains("Role not found"));

        // Too many tags (>50)
        Map<String, String> tooManyTags = new HashMap<>();
        for (int i = 0; i < 51; i++) {
            tooManyTags.put("key" + i, "val" + i);
        }
        CreateAddonRequest tagOver = new CreateAddonRequest(
                "vpc-cni", null, null, null, null, null, tooManyTags, null);
        AwsException exTags = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, tagOver));
        assertEquals("InvalidParameterException", exTags.getErrorCode());
        assertTrue(exTags.getMessage().contains("Too many tags"));
    }

    @Test
    void ebsCsiDriverAddonSupportedAcrossClusterVersions() {
        Fixture fixture = fixture();

        // The default version resolves for each cluster version the catalog covers
        for (String clusterVersion : catalogClusterVersions()) {
            assertEquals(Optional.of(catalogDefault("aws-ebs-csi-driver", clusterVersion)),
                    fixture.catalog.resolveDefaultVersion("aws-ebs-csi-driver", clusterVersion), clusterVersion);
        }

        // CreateAddon for aws-ebs-csi-driver succeeds and DescribeAddon returns it
        fixture.cluster.setVersion("1.30");
        CreateAddonRequest req = new CreateAddonRequest(
                "aws-ebs-csi-driver", null, ROLE, null, null, null, null, null);
        Addon created = fixture.service.create(fixture.cluster, req);
        assertEquals("aws-ebs-csi-driver", created.addonName());
        assertEquals(catalogDefault("aws-ebs-csi-driver", "1.30"), created.addonVersion());
        assertEquals("ACTIVE", created.status());
        assertEquals("aws", created.owner());
        assertEquals("eks", created.publisher());

        Addon described = fixture.service.describe(fixture.cluster, "aws-ebs-csi-driver");
        assertEquals(created, described);

        // DescribeAddonVersions returns the new addon with its versions and compatibilities
        EksAddonService.AddonVersionsPage byName = fixture.service.describeAddonVersions(
                "aws-ebs-csi-driver", null, null, null, null, null, null);
        assertEquals(1, byName.addons().size());
        AddonInfo addonInfo = byName.addons().getFirst();
        assertEquals("aws-ebs-csi-driver", addonInfo.addonName());
        assertEquals("storage", addonInfo.type());
        assertEquals("aws", addonInfo.owner());
        assertEquals("eks", addonInfo.publisher());
        assertTrue(addonInfo.addonVersions().size() > 1);

        // Filtering by addon name and cluster version works
        EksAddonService.AddonVersionsPage byCluster = fixture.service.describeAddonVersions(
                "aws-ebs-csi-driver", "1.32", null, null, null, null, null);
        assertEquals(1, byCluster.addons().size());
        List<AddonVersionInfo> for132 = byCluster.addons().getFirst().addonVersions();
        assertTrue(for132.stream().allMatch(v -> v.compatibilities().stream()
                .allMatch(c -> "1.32".equals(c.clusterVersion()))));
        assertEquals(List.of(catalogDefault("aws-ebs-csi-driver", "1.32")), for132.stream()
                .filter(v -> Boolean.TRUE.equals(v.compatibilities().getFirst().defaultVersion()))
                .map(AddonVersionInfo::addonVersion).toList());

        // The four existing addons are unchanged
        for (String existing : List.of("vpc-cni", "coredns", "kube-proxy", "eks-pod-identity-agent")) {
            assertTrue(fixture.catalog.isKnownAddon(existing));
            assertNotNull(fixture.catalog.findAddon(existing).orElse(null));
        }

        // An addon name that is still not in the catalog is rejected exactly as before
        assertFalse(fixture.catalog.isKnownAddon("unsupported-addon"));
        CreateAddonRequest unsupportedReq = new CreateAddonRequest(
                "unsupported-addon", null, null, null, null, null, null, null);
        AwsException ex = assertThrows(AwsException.class, () ->
                fixture.service.create(fixture.cluster, unsupportedReq));
        assertEquals("InvalidParameterException", ex.getErrorCode());
        assertEquals(400, ex.getHttpStatus());
        assertTrue(ex.getMessage().contains("unsupported-addon"));
    }

    // Expectations read the vendored catalog directly, so a regeneration does not rewrite these tests.
    private static JsonNode catalogAddon(String addon) {
        try (InputStream in = EksAddonServiceTest.class.getResourceAsStream("/eks/addon-versions.json")) {
            for (JsonNode node : JacksonConfig.jsonMapper().readTree(in).path("addons")) {
                if (addon.equals(node.path("addonName").asString())) {
                    return node;
                }
            }
        } catch (JacksonException | IOException exception) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(exception));
        }
        throw new AssertionError("no " + addon + " in the vendored catalog");
    }

    private static List<String> catalogCompatible(String addon, String clusterVersion) {
        List<String> versions = new ArrayList<>();
        for (JsonNode version : catalogAddon(addon).path("addonVersions")) {
            for (JsonNode compatibility : version.path("compatibilities")) {
                if (clusterVersion.equals(compatibility.path("clusterVersion").asString())) {
                    versions.add(version.path("addonVersion").asString());
                }
            }
        }
        return versions;
    }

    static String catalogDefault(String addon, String clusterVersion) {
        List<String> defaults = new ArrayList<>();
        for (JsonNode version : catalogAddon(addon).path("addonVersions")) {
            for (JsonNode compatibility : version.path("compatibilities")) {
                if (clusterVersion.equals(compatibility.path("clusterVersion").asString())
                        && compatibility.path("defaultVersion").asBoolean()) {
                    defaults.add(version.path("addonVersion").asString());
                }
            }
        }
        assertEquals(1, defaults.size(), addon + " defaults for " + clusterVersion);
        return defaults.getFirst();
    }

    // Every version a cluster can run, so a version added to the k3s map without a catalog sync fails here.
    private static Set<String> catalogClusterVersions() {
        return new TreeSet<>(EksClusterManager.SUPPORTED_K8S_VERSIONS.keySet());
    }

    private static Fixture fixture() {
        Cluster cluster = new Cluster();
        cluster.setName("test-cluster");
        cluster.setArn("arn:aws:eks:us-east-1:123456789012:cluster/test-cluster");
        cluster.setCreatedAt(Instant.parse("2026-09-20T12:00:00Z"));
        cluster.setStatus(ClusterStatus.ACTIVE);

        IamService iam = mock(IamService.class);
        IamRole role = new IamRole("AROA-addon", "addon-role", "/", ROLE, "{}");
        when(iam.findRole("123456789012", "addon-role")).thenReturn(Optional.of(role));

        EksAddonCatalog catalog = new EksAddonCatalog();
        InMemoryStorage<String, EksAddonService.StoredAddon> storage = new InMemoryStorage<>();
        InMemoryStorage<String, EksAddonService.StoredUpdate> updatesStorage = new InMemoryStorage<>();
        InMemoryStorage<String, EksPodIdentityAssociationService.StoredAssociation> assocStorage = new InMemoryStorage<>();
        EksPodIdentityAssociationService podIdentityAssociations = new EksPodIdentityAssociationService(
                assocStorage, iam, new RegionResolver("us-east-1", "000000000000"));
        EksAddonService service = new EksAddonService(storage, updatesStorage, new InMemoryStorage<>(), catalog, iam, podIdentityAssociations);

        return new Fixture(cluster, iam, role, storage, updatesStorage, catalog, podIdentityAssociations, service);
    }

    private record Fixture(Cluster cluster, IamService iam, IamRole role,
                           InMemoryStorage<String, EksAddonService.StoredAddon> storage,
                           InMemoryStorage<String, EksAddonService.StoredUpdate> updatesStorage,
                           EksAddonCatalog catalog,
                           EksPodIdentityAssociationService podIdentityAssociations,
                           EksAddonService service) {}
}

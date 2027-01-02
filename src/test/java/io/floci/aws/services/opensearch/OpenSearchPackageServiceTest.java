package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.OpenSearchPackageService.NewPackage;
import io.floci.aws.services.opensearch.OpenSearchPackageService.PackageUpdate;
import io.floci.aws.services.opensearch.OpenSearchPackageService.RequestedAssociation;
import io.floci.aws.services.opensearch.OpenSearchPackageService.Source;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.OpenSearchPackage;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class OpenSearchPackageServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final Source SOURCE = new Source("files", "synonyms.txt");

    private final OpenSearchService domains = mock(OpenSearchService.class);
    private final OpenSearchDomainManager manager = mock(OpenSearchDomainManager.class);
    private final S3Service s3 = mock(S3Service.class);
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private final Domain domain = new Domain();
    private OpenSearchPackageStore store;
    private OpenSearchPackageService service;

    @BeforeEach
    void setUp() {
        store = new OpenSearchPackageStore(storage);
        service = new OpenSearchPackageService(store, domains, manager, s3, new RegionResolver(REGION, ACCOUNT),
                new ManualClock(Instant.parse("2026-12-15T10:00:00Z")));
        domain.setDomainName("search");
        domain.setProcessing(false);
        when(domains.findDomain("search", REGION)).thenReturn(Optional.of(domain));
        when(s3.ownsBucket("files")).thenReturn(true);
        when(s3.findBucketRegion("files")).thenReturn(Optional.of(REGION));
        content("one");
    }

    @Test
    void aDomainsNodeGetsTheDictionaryOfTheVersionItUses() {
        String id = create("synonyms");
        associate(id);
        verify(manager).placeDictionary(domain, id, bytes("one"));
        content("two");
        service.update(new PackageUpdate(id, null, null, SOURCE, null, null), REGION);
        content("three");
        service.update(new PackageUpdate(id, null, null, SOURCE, null, null), REGION);
        assertArrayEquals(bytes("one"), startedWith().get(id));
        OpenSearchPackage stored = store.find(ACCOUNT, REGION, id).orElseThrow();
        assertTrue(store.file(stored, 2).isEmpty(), "no domain uses it, and it is not the current version");
        verify(manager, never()).refreshSearchAnalyzers(any());

        associate(id);
        verify(manager).placeDictionary(domain, id, bytes("three"));
        verify(manager).refreshSearchAnalyzers(domain);
        assertArrayEquals(bytes("three"), startedWith().get(id));
        assertTrue(store.file(stored, 1).isEmpty());

        store.releaseDomain(ACCOUNT, REGION, "search");
        assertTrue(startedWith().isEmpty());
        service.delete(id, REGION);
        assertTrue(store.file(stored, 3).isEmpty());
    }

    @Test
    void aDictionaryThatDoesNotReachTheContainerFailsItsAssociationUntilItIsTriedAgain() {
        String id = create("synonyms");
        doThrow(new IllegalStateException("gone")).when(manager).placeDictionary(eq(domain), eq(id), any());
        associate(id);
        assertEquals("ASSOCIATION_FAILED", service.packagesOf("search", null, null, REGION).items().getFirst()
                .status());
        doNothing().when(manager).placeDictionary(eq(domain), eq(id), any());
        associate(id);
        assertEquals("ACTIVE", service.packagesOf("search", null, null, REGION).items().getFirst().status());
    }

    @Test
    void aProcessingDomainTakesNoPackage() {
        String id = create("synonyms");
        domain.setProcessing(true);
        refused(() -> associate(id));
        assertTrue(service.domainsOf(id, null, null, REGION).items().isEmpty());
        domain.setProcessing(false);
        associate(id);
        domain.setProcessing(true);
        refused(() -> service.dissociateAll(List.of(id), "search", REGION));
        assertEquals(1, service.domainsOf(id, null, null, REGION).items().size());
    }

    @Test
    void aBucketOfAnotherAccountOrRegionIsNotAccessible() {
        when(s3.ownsBucket("files")).thenReturn(false);
        refused(() -> create("synonyms"));
        when(s3.ownsBucket("files")).thenReturn(true);
        when(s3.findBucketRegion("files")).thenReturn(Optional.of("eu-west-1"));
        refused(() -> create("synonyms"));
        assertTrue(service.describe(List.of(), null, null, REGION).items().isEmpty());
    }

    private Map<String, byte[]> startedWith() {
        return new OpenSearchPackageStore(storage).dictionaries(ACCOUNT, REGION, "search");
    }

    private String create(String name) {
        return service.create(new NewPackage(name, OpenSearchPackage.DICTIONARY, null, null, SOURCE, null, null,
                null), REGION).id();
    }

    private void associate(String id) {
        service.associate(new RequestedAssociation(id, null, null), "search", REGION);
    }

    private void content(String text) {
        S3Object object = new S3Object();
        object.setData(bytes(text));
        when(s3.getObject("files", "synonyms.txt")).thenReturn(object);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static void refused(Runnable request) {
        assertEquals("ValidationException", assertThrows(AwsException.class, request::run).getErrorCode());
    }
}

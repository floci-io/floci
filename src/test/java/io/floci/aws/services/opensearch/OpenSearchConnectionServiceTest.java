package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.Filter;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.Properties;
import io.floci.aws.services.opensearch.OpenSearchConnectionService.RequestedPeer;
import io.floci.aws.services.opensearch.model.AdvancedSecurityOptions;
import io.floci.aws.services.opensearch.model.CrossClusterConnection;
import io.floci.aws.services.opensearch.model.CrossClusterConnection.Peer;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.NodeToNodeEncryptionOptions;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.ManualClock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class OpenSearchConnectionServiceTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";

    private final OpenSearchService domains = mock(OpenSearchService.class);
    private final ManualClock clock = new ManualClock(Instant.parse("2026-12-15T10:00:00Z"));
    private final InMemoryStorageFactory storage = new InMemoryStorageFactory(ACCOUNT);
    private OpenSearchConnectionStore store;
    private OpenSearchConnectionService service;

    @BeforeEach
    void setUp() {
        store = new OpenSearchConnectionStore(storage);
        service = new OpenSearchConnectionService(store, domains, new RegionResolver(REGION, ACCOUNT), clock);
        domain("local", REGION, "OpenSearch_2.19", true, true);
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,OpenSearch_2.19,OpenSearch_2.19,true,true,PENDING_ACCEPTANCE",
        "us-east-1,OpenSearch_2.19,OpenSearch_2.9,true,true,PENDING_ACCEPTANCE",
        "us-east-1,OpenSearch_2.9,OpenSearch_2.19,true,true,VALIDATION_FAILED",
        "us-east-1,OpenSearch_2.19,Elasticsearch_7.10,true,true,VALIDATION_FAILED",
        "us-east-1,OpenSearch_2.19,OpenSearch_2.19,false,true,VALIDATION_FAILED",
        "us-east-1,OpenSearch_2.19,OpenSearch_2.19,true,false,VALIDATION_FAILED",
        "us-east-1,Elasticsearch_7.10,Elasticsearch_6.8,true,true,PENDING_ACCEPTANCE",
        "us-east-1,Elasticsearch_7.10,Elasticsearch_6.5,true,true,VALIDATION_FAILED",
        "eu-west-1,Elasticsearch_7.10,Elasticsearch_6.8,true,true,VALIDATION_FAILED",
        "eu-west-1,OpenSearch_2.19,OpenSearch_1.3,true,true,PENDING_ACCEPTANCE"})
    void theDomainsHaveToMeetThePrerequisites(String remoteRegion, String version, String remoteVersion,
                                              boolean fineGrained, boolean encrypted, String status) {
        domain("local", REGION, version, true, true);
        domain("remote", remoteRegion, remoteVersion, fineGrained, encrypted);
        String id = create("remote", remoteRegion, "peer").id();
        assertEquals(status, outbound(id).outbound().status());
    }

    @Test
    void aDeletedConnectionIsListedForFifteenDays() {
        String id = connect("remote", "peer");
        service.deleteOutbound(id, REGION);
        clock.advance(Duration.ofDays(15));
        assertEquals("DELETED", outbound(id).outbound().status());
        assertEquals("DELETED", service.deleteOutbound(id, REGION).outbound().status());
        clock.advance(Duration.ofSeconds(1));
        assertTrue(service.outbound(List.of(), null, null, REGION).items().isEmpty());
        refused("ResourceNotFoundException", () -> service.deleteOutbound(id, REGION));
        String next = create("remote", REGION, "peer").id();
        assertEquals(List.of(next), store.all().stream().map(CrossClusterConnection::id).toList());
    }

    @Test
    void anAliasOrARemoteDomainIsFreeAgainOnceItsConnectionIsGone() {
        String id = connect("remote", "peer");
        domain("other", REGION, "OpenSearch_2.19", true, true);
        refused("ResourceAlreadyExistsException", () -> create("remote", REGION, "second"));
        refused("ResourceAlreadyExistsException", () -> create("other", REGION, "peer"));
        service.deleteOutbound(id, REGION);
        create("remote", REGION, "peer");
    }

    @Test
    void aDomainHasTwentyConnectionsInEachDirection() {
        for (int number = 0; number < 20; number++) {
            connect("remote" + number, "peer" + number);
        }
        refused("LimitExceededException", () -> create("more", REGION, "more"));

        for (int number = 0; number < 21; number++) {
            domain("source" + number, REGION, "OpenSearch_2.19", true, true);
            String id = service.create(peer("source" + number, REGION), peer("local", REGION),
                    new Properties("peer", "DIRECT", "ENABLED", null), REGION).id();
            if (number < 20) {
                service.accept(id, REGION);
            } else {
                refused("LimitExceededException", () -> service.accept(id, REGION));
            }
        }
    }

    @Test
    void onlyAPendingConnectionIsAccepted() {
        String id = connect("remote", "peer");
        service.accept(id, REGION);
        refused("ValidationException", () -> service.accept(id, REGION));
        refused("ValidationException", () -> service.reject(id, REGION));
        refused("ResourceNotFoundException", () -> service.accept(id, "eu-west-1"));
        assertEquals("ACTIVE", outbound(id).outbound().status());
    }

    @Test
    void aDomainIsHeldByItsLiveConnectionsAcrossARestart() {
        String id = connect("remote", "peer");
        OpenSearchConnectionStore reopened = new OpenSearchConnectionStore(storage);
        Peer remote = new Peer(ACCOUNT, "remote", REGION);
        assertFalse(reopened.unlessConnected(remote, () -> { }));
        assertTrue(reopened.unlessConnected(new Peer(ACCOUNT, "remote", "eu-west-1"), () -> { }));
        service.reject(id, REGION);
        assertTrue(reopened.unlessConnected(remote, () -> { }));
    }

    @Test
    void pagesHoldEachConnectionOnceAndATokenIsForItsOwnList() {
        for (int number = 0; number < 5; number++) {
            connect("remote" + number, "peer" + number);
        }
        PaginatedResult<CrossClusterConnection> first = service.outbound(List.of(), 3, null, REGION);
        assertEquals(3, first.items().size());
        service.deleteOutbound(first.items().getLast().id(), REGION);
        assertEquals(2, service.outbound(List.of(), 3, first.nextToken(), REGION).items().size());
        refused("InvalidPaginationTokenException",
                () -> service.inbound(List.of(), 3, first.nextToken(), REGION));
    }

    private String connect(String remote, String alias) {
        domain(remote, REGION, "OpenSearch_2.19", true, true);
        return create(remote, REGION, alias).id();
    }

    private CrossClusterConnection create(String remote, String remoteRegion, String alias) {
        return service.create(peer("local", REGION), peer(remote, remoteRegion),
                new Properties(alias, "DIRECT", "ENABLED", null), REGION);
    }

    private CrossClusterConnection outbound(String id) {
        return service.outbound(List.of(new Filter("connection-id", List.of(id))), null, null, REGION).items()
                .getFirst();
    }

    private static RequestedPeer peer(String domain, String region) {
        return new RequestedPeer("ownerId", ACCOUNT, domain, region);
    }

    private void domain(String name, String region, String version, boolean fineGrained, boolean encrypted) {
        Domain domain = new Domain();
        domain.setDomainName(name);
        domain.setEngineVersion(version);
        AdvancedSecurityOptions security = new AdvancedSecurityOptions();
        security.setEnabled(fineGrained);
        domain.setAdvancedSecurityOptions(security);
        NodeToNodeEncryptionOptions encryption = new NodeToNodeEncryptionOptions();
        encryption.setEnabled(encrypted);
        domain.setNodeToNodeEncryptionOptions(encryption);
        when(domains.findDomainForAccount(ACCOUNT, "arn:aws:es:" + region + ":" + ACCOUNT + ":domain/" + name))
                .thenReturn(Optional.of(domain));
    }

    private static void refused(String code, Executable request) {
        assertEquals(code, assertThrows(AwsException.class, request).getErrorCode());
    }
}

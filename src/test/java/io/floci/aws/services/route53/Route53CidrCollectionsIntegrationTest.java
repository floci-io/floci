package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ChangeStatus;
import software.amazon.awssdk.services.route53.model.CidrBlockSummary;
import software.amazon.awssdk.services.route53.model.CidrCollection;
import software.amazon.awssdk.services.route53.model.CidrCollectionChange;
import software.amazon.awssdk.services.route53.model.CidrCollectionChangeAction;
import software.amazon.awssdk.services.route53.model.CidrRoutingConfig;
import software.amazon.awssdk.services.route53.model.CollectionSummary;
import software.amazon.awssdk.services.route53.model.CreateCidrCollectionResponse;
import software.amazon.awssdk.services.route53.model.ListCidrBlocksResponse;
import software.amazon.awssdk.services.route53.model.LocationSummary;
import software.amazon.awssdk.services.route53.model.NoSuchCidrCollectionException;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;
import software.amazon.awssdk.services.route53.model.Route53Exception;
import software.amazon.awssdk.services.route53.model.VPCRegion;

import java.util.List;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class Route53CidrCollectionsIntegrationTest {

    private static final String ACCOUNT = "741686000045";
    private static final String MISSING = "00000000-0000-0000-0000-000000000000";

    private final String name = "cidr-" + UUID.randomUUID();
    private Route53Client route53;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeEach
    void createClient() {
        route53 = AwsTestClients.create(Route53Client.builder(), ACCOUNT, Region.US_EAST_1);
        cleanup.register(route53::close);
    }

    @Test
    void aCollectionIsCreatedChangedListedAndDeleted() {
        CreateCidrCollectionResponse created = route53.createCidrCollection(r -> r.name(name).callerReference(name));
        CidrCollection collection = created.collection();
        String id = collection.id();
        cleanup.register(() -> remove(id));
        assertEquals("arn:aws:route53:::cidrcollection/" + id, collection.arn());
        assertEquals(1L, collection.version());
        assertTrue(created.location().endsWith("/2013-04-01/cidrcollection/" + id));
        assertEquals(collection, route53.createCidrCollection(r -> r.name(name).callerReference(name)).collection());

        change(id, 1L, put("edge_a", "10.0.0.0/24", "2001:DB8::/32"), put("edge_b", "10.0.1.0/24"));
        assertEquals(2L, version(id));
        assertEquals(List.of("edge_a", "edge_b"), locations(id));
        assertEquals(List.of("10.0.0.0/24", "2001:db8::/32"), blocks(id, "edge_a"));
        assertEquals(List.of(), blocks(id, "edge_c"));

        change(id, null, delete("edge_a", "10.0.0.0/24", "192.0.2.0/24"), delete("edge_a", "2001:db8::/32"));
        assertEquals(List.of("edge_b"), locations(id));

        assertRefused("CidrCollectionInUseException", 400, null, () -> route53.deleteCidrCollection(r -> r.id(id)));
        change(id, 3L, delete("edge_b", "10.0.1.0/24"));
        route53.deleteCidrCollection(r -> r.id(id));
        assertRefused("NoSuchCidrCollectionException", 404, null, () -> locations(id));
    }

    @Test
    void aRefusedChangeLeavesTheCollectionAsItWas() {
        String id = create(name);
        change(id, 1L, put("edge_a", "10.0.0.0/24"));

        assertRefused("CidrBlockInUseException", 400, null,
                () -> change(id, null, put("edge_c", "10.0.9.0/24"), put("edge_b", "10.0.0.0/24")));
        assertRefused("CidrCollectionVersionMismatchException", 409, null,
                () -> change(id, 1L, put("edge_b", "10.0.1.0/24")));
        assertRefused("CidrCollectionAlreadyExistsException", 400, null,
                () -> route53.createCidrCollection(r -> r.name(name).callerReference("another")));

        assertEquals(2L, version(id));
        assertEquals(List.of("edge_a"), locations(id));
        assertEquals(List.of("10.0.0.0/24"), blocks(id, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"198.51.100.0/33", "198.51.100.300/24", "198.51.100.17/24", "198.51.100.0/25", "0.0.0.0/0",
            "198.51.100.0/024", "2001:db8::/49", "2001:db8::1/48", "::/0", "198.51.100.0"})
    void aBlockRoute53DoesNotTakeRefusesTheWholeChange(String block) {
        String id = create(name);

        assertRefused("InvalidInput", 400, "Invalid CIDR Prefix: " + block,
                () -> change(id, 1L, put("edge_a", "10.0.0.0/24", block)));

        assertEquals(1L, version(id));
        assertEquals(List.of(), locations(id));
    }

    @Test
    void moreThanAHundredChangesAreRefused() {
        String id = create(name);
        CidrCollectionChange[] changes = IntStream.rangeClosed(0, 100)
                .mapToObj(i -> put("edge_a", "10.0." + i + ".0/24")).toArray(CidrCollectionChange[]::new);

        Route53Exception refused = assertThrows(Route53Exception.class, () -> change(id, 1L, changes));

        String message = refused.awsErrorDetails().errorMessage();
        assertTrue(message.startsWith("1 validation error detected: Value '[Change(locationName=edge_a, action=PUT, "
                + "cIDRList=[10.0.0.0/24]), Change(locationName=edge_a, action=PUT, cIDRList=[10.0.1.0/24]), "), message);
        assertTrue(message.endsWith("' at 'changes' failed to satisfy constraint: "
                + "Member must have length less than or equal to 100"), message);
        assertEquals(1L, version(id));
    }

    @Test
    void listsArePagedByTokensOnlyTheirOwnListTakes() {
        String id = create(name);
        String other = create(name + "-2");
        change(id, 1L, put("edge_a", "10.0.0.0/24"), put("edge_b", "10.0.1.0/24"), put("edge_c", "10.0.2.0/24"));

        List<String> collections = route53.listCidrCollectionsPaginator(r -> r.maxResults("1")).cidrCollections()
                .stream().map(CollectionSummary::id).filter(List.of(id, other)::contains).sorted().toList();
        assertEquals(List.of(id, other).stream().sorted().toList(), collections);
        assertEquals(List.of("edge_a", "edge_b", "edge_c"),
                route53.listCidrLocationsPaginator(r -> r.collectionId(id).maxResults("2")).cidrLocations().stream()
                        .map(LocationSummary::locationName).toList());
        ListCidrBlocksResponse first = route53.listCidrBlocks(r -> r.collectionId(id).maxResults("2"));
        ListCidrBlocksResponse last = route53.listCidrBlocks(r -> r.collectionId(id).nextToken(first.nextToken()));
        assertEquals("edge_c", last.cidrBlocks().getFirst().locationName());
        assertNull(last.nextToken());

        assertRefused("InvalidInput", 400, null,
                () -> route53.listCidrLocations(r -> r.collectionId(id).nextToken(first.nextToken())));
        assertRefused("InvalidInput", 400, null, () -> route53.listCidrCollections(r -> r.nextToken("never-issued")));
        assertRefused("InvalidInput", 400, "Max items must be a positive integer.",
                () -> route53.listCidrCollections(r -> r.maxResults("-1")));
        for (int length : List.of(257, 1025)) {
            String token = "t".repeat(length);
            assertRefused("InvalidInput", 400, "1 validation error detected: Value '" + token + "' at 'nextToken' failed "
                            + "to satisfy constraint: Member must have length less than or equal to "
                            + (length > 1024 ? 1024 : 256),
                    () -> route53.listCidrBlocks(r -> r.collectionId(id).nextToken(token)));
        }
    }

    @Test
    void malformedNamesAndIdentifiersAreRefused() {
        String badId = "1 validation error detected: Value 'ABC' at 'id' failed to satisfy constraint: Member must "
                + "satisfy regular expression pattern: [0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
        assertRefused("InvalidInput", 400, badId, () -> route53.deleteCidrCollection(r -> r.id("ABC")));
        assertRefused("InvalidInput", 400, badId, () -> locations("ABC"));
        assertRefused("InvalidInput", 400, badId, () -> blocks("ABC", null));
        assertRefused("InvalidInput", 400, badId, () -> change("ABC", 1L, put("edge", "10.0.0.0/24")));
        assertRefused("NoSuchCidrCollectionException", 404, null, () -> route53.deleteCidrCollection(r -> r.id(MISSING)));
        assertRefused("InvalidInput", 400, "1 validation error detected: Value 'edge:west' at 'locationName' failed to "
                + "satisfy constraint: Member must satisfy regular expression pattern: [0-9A-Za-z_\\-]+",
                () -> blocks(MISSING, "edge:west"));

        given().header("Authorization", auth(ACCOUNT, "us-east-1", "route53")).contentType("application/xml")
                .body("<CreateCidrCollectionRequest xmlns=\"https://route53.amazonaws.com/doc/2013-04-01/\">"
                        + "<Name>a.b</Name><CallerReference>r</CallerReference></CreateCidrCollectionRequest>")
                .when().post("/2013-04-01/cidrcollection")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidInput"))
                .body("ErrorResponse.Error.Message", equalTo("Invalid XML ; javax.xml.stream.XMLStreamException: "
                        + "org.xml.sax.SAXParseException; lineNumber: 1; columnNumber: 93; cvc-pattern-valid: Value "
                        + "'a.b' is not facet-valid with respect to pattern '[0-9A-Za-z_\\-]+' for type "
                        + "'CollectionName'."));
    }

    @Test
    void recordSetsRouteByTheLocationsOfOneCollection() {
        String id = create(name);
        String other = create(name + "-2");
        change(id, 1L, put("edge_a", "10.0.0.0/24"));
        change(other, 1L, put("edge_a", "10.0.0.0/24"));
        String zoneName = name + ".test.";
        String zoneId = route53.createHostedZone(r -> r.name(zoneName).callerReference(name)).hostedZone().id();
        cleanup.register(() -> removeZone(zoneId));
        ResourceRecordSet edge = routed(zoneName, "edge", id, "edge_a");
        ResourceRecordSet fallback = routed(zoneName, "fallback", id, "*");
        record(zoneId, ChangeAction.CREATE, edge, fallback);

        List<ResourceRecordSet> listed = route53.listResourceRecordSets(r -> r.hostedZoneId(zoneId)).resourceRecordSets()
                .stream().filter(set -> set.type() == RRType.A).toList();
        assertEquals(List.of(edge, fallback), listed);

        assertRefused("InvalidChangeBatch", 400, "[RRSet with DNS name www." + zoneName + ", type A, SetIdentifier edge, "
                + "and routing to CidrCollectionId=" + other + " CidrLocationId=edge_a cannot be created because a CIDR "
                + "RRSets with a different collection id (" + id + ") already exist]",
                () -> record(zoneId, ChangeAction.CREATE, routed(zoneName, "second", other, "edge_a")));
        assertRefusedRecord(zoneId, routed(zoneName, "unknown", id, "edge_z"));
        assertRefusedRecord(zoneId, routed("other." + zoneName, "unknown", MISSING, "*"));
        assertRefusedRecord(zoneId, routed("other." + zoneName, null, id, "edge_a"));
        assertRefusedRecord(zoneId, edge.toBuilder().setIdentifier("weighted")
                .cidrRoutingConfig((CidrRoutingConfig) null).weight(1L).build());
        given().header("Authorization", auth(ACCOUNT, "us-east-1", "route53")).contentType("application/xml")
                .body("""
                        <ChangeResourceRecordSetsRequest xmlns="https://route53.amazonaws.com/doc/2013-04-01/">
                          <ChangeBatch><Changes><Change><Action>UPSERT</Action><ResourceRecordSet>
                            <Name>www.%s</Name><Type>A</Type><SetIdentifier>extra</SetIdentifier>
                            <CidrRoutingConfig><CollectionId>%s</CollectionId><LocationName>*</LocationName>
                              <Weight>1</Weight></CidrRoutingConfig>
                          </ResourceRecordSet></Change></Changes></ChangeBatch>
                        </ChangeResourceRecordSetsRequest>""".formatted(zoneName, id))
                .when().post("/2013-04-01/hostedzone/" + zoneId + "/rrset")
                .then().statusCode(400)
                .body("ErrorResponse.Error.Message", equalTo("Invalid XML ; cvc-complex-type.2.4.a: Invalid content "
                        + "was found starting with element '{\"https://route53.amazonaws.com/doc/2013-04-01/\":"
                        + "Weight}'."));

        change(id, null, delete("edge_a", "10.0.0.0/24"));
        assertRefused("CidrCollectionInUseException", 400, null, () -> route53.deleteCidrCollection(r -> r.id(id)));
        record(zoneId, ChangeAction.DELETE, edge, fallback);
        route53.deleteCidrCollection(r -> r.id(id));
    }

    @Test
    void aPrivateZoneDoesNotRouteByCidr() {
        String id = create(name);
        change(id, 1L, put("edge_a", "10.0.0.0/24"));
        String zoneName = name + ".private.";
        String zoneId = route53.createHostedZone(r -> r.name(zoneName).callerReference(name)
                .vpc(vpc -> vpc.vpcId("vpc-0a1b2c3d").vpcRegion(VPCRegion.US_EAST_1))).hostedZone().id();
        cleanup.register(() -> removeZone(zoneId));

        assertRefusedRecord(zoneId, routed(zoneName, "edge", id, "edge_a"));
    }

    @Test
    void anotherAccountHasItsOwnCollections() {
        String id = create(name);
        try (Route53Client other = AwsTestClients.create(Route53Client.builder(), "741686000046", Region.US_EAST_1)) {
            assertRefused("NoSuchCidrCollectionException", 404, null,
                    () -> other.listCidrLocations(r -> r.collectionId(id)));
            assertFalse(other.listCidrCollections(r -> r.maxResults("100")).cidrCollections().stream()
                    .anyMatch(held -> id.equals(held.id())));
        }
    }

    private static void assertRefused(String code, int status, String message, Executable call) {
        Route53Exception refused = assertThrows(Route53Exception.class, call);
        assertEquals(code, refused.awsErrorDetails().errorCode());
        assertEquals(status, refused.statusCode());
        if (message != null) {
            assertEquals(message, refused.awsErrorDetails().errorMessage());
        }
    }

    private void assertRefusedRecord(String zoneId, ResourceRecordSet record) {
        assertRefused("InvalidChangeBatch", 400, null, () -> record(zoneId, ChangeAction.UPSERT, record));
        assertTrue(route53.listResourceRecordSets(r -> r.hostedZoneId(zoneId)).resourceRecordSets().stream()
                .noneMatch(set -> record.name().equals(set.name()) && set.setIdentifier() != null
                        && set.setIdentifier().equals(record.setIdentifier())));
    }

    private static ResourceRecordSet routed(String zoneName, String identifier, String collectionId, String location) {
        return ResourceRecordSet.builder().name("www." + zoneName).type(RRType.A).setIdentifier(identifier).ttl(60L)
                .cidrRoutingConfig(routing -> routing.collectionId(collectionId).locationName(location))
                .resourceRecords(ResourceRecord.builder().value("192.0.2.1").build()).build();
    }

    private void record(String zoneId, ChangeAction action, ResourceRecordSet... records) {
        List<Change> changes = List.of(records).stream()
                .map(record -> Change.builder().action(action).resourceRecordSet(record).build()).toList();
        route53.changeResourceRecordSets(r -> r.hostedZoneId(zoneId).changeBatch(batch -> batch.changes(changes)));
    }

    private String create(String collection) {
        String id = route53.createCidrCollection(r -> r.name(collection).callerReference(collection)).collection().id();
        cleanup.register(() -> remove(id));
        return id;
    }

    /** Empties and deletes the collection, unless the test has. */
    private void remove(String id) {
        try {
            for (CidrBlockSummary held : route53.listCidrBlocksPaginator(r -> r.collectionId(id)).cidrBlocks()) {
                change(id, null, delete(held.locationName(), held.cidrBlock()));
            }
            route53.deleteCidrCollection(r -> r.id(id));
        } catch (NoSuchCidrCollectionException e) {
            assertEquals(404, e.statusCode());
        }
    }

    private void removeZone(String zoneId) {
        ResourceRecordSet[] records = route53.listResourceRecordSets(r -> r.hostedZoneId(zoneId)).resourceRecordSets()
                .stream().filter(set -> set.type() == RRType.A).toArray(ResourceRecordSet[]::new);
        if (records.length > 0) {
            record(zoneId, ChangeAction.DELETE, records);
        }
        route53.deleteHostedZone(r -> r.id(zoneId));
    }

    private void change(String id, Long version, CidrCollectionChange... changes) {
        String made = route53.changeCidrCollection(r -> r.id(id).collectionVersion(version).changes(changes)).id();
        assertEquals(ChangeStatus.INSYNC, route53.getChange(r -> r.id(made)).changeInfo().status());
    }

    private static CidrCollectionChange put(String location, String... blocks) {
        return change(CidrCollectionChangeAction.PUT, location, blocks);
    }

    private static CidrCollectionChange delete(String location, String... blocks) {
        return change(CidrCollectionChangeAction.DELETE_IF_EXISTS, location, blocks);
    }

    private static CidrCollectionChange change(CidrCollectionChangeAction action, String location, String... blocks) {
        return CidrCollectionChange.builder().action(action).locationName(location).cidrList(blocks).build();
    }

    private long version(String id) {
        return route53.listCidrCollectionsPaginator(r -> r.maxResults("100")).cidrCollections().stream()
                .filter(collection -> id.equals(collection.id())).findFirst().orElseThrow().version();
    }

    private List<String> locations(String id) {
        return route53.listCidrLocations(r -> r.collectionId(id)).cidrLocations().stream()
                .map(LocationSummary::locationName).toList();
    }

    private List<String> blocks(String id, String location) {
        return route53.listCidrBlocks(r -> r.collectionId(id).locationName(location)).cidrBlocks().stream()
                .map(CidrBlockSummary::cidrBlock).toList();
    }
}

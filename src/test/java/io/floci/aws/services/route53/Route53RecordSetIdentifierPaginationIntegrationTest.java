package io.floci.aws.services.route53;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.Change;
import software.amazon.awssdk.services.route53.model.ChangeAction;
import software.amazon.awssdk.services.route53.model.ListResourceRecordSetsResponse;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecord;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;
import software.amazon.awssdk.services.route53.model.Route53Exception;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A page that ends inside a weighted group names its next record set by SetIdentifier too, and
 * StartRecordIdentifier resumes there, because Route 53 keys record sets on name, type and identifier.
 *
 * <p>The API reference says: "To display the next page of results, get the values of NextRecordName,
 * NextRecordType, and NextRecordIdentifier (if any) from the response. Then submit another
 * ListResourceRecordSets request, and specify those values for StartRecordName, StartRecordType, and
 * StartRecordIdentifier." Name and type alone cannot single out a record set when several share them,
 * which is exactly the case for weighted, latency, failover and geolocation routing policies.
 */
@QuarkusTest
class Route53RecordSetIdentifierPaginationIntegrationTest {

    /** Both names sort after the apex records the zone is created with, and the weighted group before {@link #Z}. */
    private static final String Y = "y";
    private static final String Z = "z";

    @Test
    void aWeightedGroupLargerThanAPageWalksToItsEndWithoutRepeatingARecord() {
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            String zoneName = "weighted-" + UUID.randomUUID() + ".example.test.";
            String zoneId = client.createHostedZone(request -> request.name(zoneName).callerReference(zoneName))
                    .hostedZone().id();
            String weightedName = Y + "." + zoneName;
            List<ResourceRecordSet> recordSets = List.of(
                    weighted(weightedName, "r1", "192.0.2.1"),
                    weighted(weightedName, "r2", "192.0.2.2"),
                    weighted(weightedName, "r3", "192.0.2.3"),
                    weighted(weightedName, "r4", "192.0.2.4"),
                    simple(Z + "." + zoneName, "198.51.100.4"));
            recordSets.forEach(recordSet -> change(client, zoneId, ChangeAction.CREATE, recordSet));
            try {
                ListResourceRecordSetsResponse first = client.listResourceRecordSets(request -> request
                        .hostedZoneId(zoneId).startRecordName(weightedName).maxItems("2"));
                assertEquals(List.of("r1", "r2"), setIdentifiers(first.resourceRecordSets()));
                assertTrue(first.isTruncated(), "two of the four weighted records were listed, but not truncated");
                assertEquals(weightedName, first.nextRecordName());
                assertEquals(RRType.A, first.nextRecordType());
                // Only the identifier places a next record set that shares this name and type.
                assertEquals("r3", first.nextRecordIdentifier());

                ListResourceRecordSetsResponse second = client.listResourceRecordSets(request -> request
                        .hostedZoneId(zoneId).startRecordName(weightedName).startRecordType(RRType.A)
                        .startRecordIdentifier(first.nextRecordIdentifier()).maxItems("2"));
                assertEquals(List.of("r3", "r4"), setIdentifiers(second.resourceRecordSets()));
                assertEquals(List.of("192.0.2.3", "192.0.2.4"), values(second.resourceRecordSets()));
                assertTrue(second.isTruncated(), "the trailing record set was not listed as the next page");
                // The page ends on the group, so name and type alone already place the record set that follows it.
                assertNull(second.nextRecordIdentifier(),
                        "a cursor into the next name and type pair was given an identifier");

                ListResourceRecordSetsResponse third = client.listResourceRecordSets(request -> request
                        .hostedZoneId(zoneId).startRecordName(second.nextRecordName())
                        .startRecordType(second.nextRecordType()).maxItems("2"));
                assertEquals(List.of("198.51.100.4"), values(third.resourceRecordSets()));
                assertFalse(third.isTruncated(), "the last page named another page: " + third.nextRecordName());
            } finally {
                recordSets.reversed().forEach(recordSet -> change(client, zoneId, ChangeAction.DELETE, recordSet));
                client.deleteHostedZone(request -> request.id(zoneId));
            }
        }
    }

    @Test
    void aPageSizeThatSelectsNothingIsRefusedInsteadOfPointingAtItsOwnStart() {
        try (Route53Client client = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            String zoneName = "page-size-" + UUID.randomUUID() + ".example.test.";
            String zoneId = client.createHostedZone(request -> request.name(zoneName).callerReference(zoneName))
                    .hostedZone().id();
            List<ResourceRecordSet> records = List.of(simple(Y + "." + zoneName, "192.0.2.1"),
                    simple(Z + "." + zoneName, "192.0.2.2"));
            records.forEach(recordSet -> change(client, zoneId, ChangeAction.CREATE, recordSet));
            try {
                Route53Exception zero = assertThrows(Route53Exception.class, () -> client.listResourceRecordSets(
                        request -> request.hostedZoneId(zoneId).maxItems("0")));
                assertEquals("InvalidInput", zero.awsErrorDetails().errorCode());

                Route53Exception negative = assertThrows(Route53Exception.class, () -> client.listResourceRecordSets(
                        request -> request.hostedZoneId(zoneId).maxItems("-1")));
                assertEquals("InvalidInput", negative.awsErrorDetails().errorCode());
            } finally {
                records.reversed().forEach(recordSet -> change(client, zoneId, ChangeAction.DELETE, recordSet));
                client.deleteHostedZone(request -> request.id(zoneId));
            }
        }
    }

    private static void change(Route53Client client, String zoneId, ChangeAction action,
                               ResourceRecordSet recordSet) {
        client.changeResourceRecordSets(request -> request.hostedZoneId(zoneId)
                .changeBatch(batch -> batch.changes(Change.builder().action(action).resourceRecordSet(recordSet)
                        .build())));
    }

    private static ResourceRecordSet weighted(String name, String setIdentifier, String value) {
        return ResourceRecordSet.builder().name(name).type(RRType.A).setIdentifier(setIdentifier).weight(1L)
                .ttl(300L).resourceRecords(ResourceRecord.builder().value(value).build()).build();
    }

    private static ResourceRecordSet simple(String name, String value) {
        return ResourceRecordSet.builder().name(name).type(RRType.A).ttl(300L)
                .resourceRecords(ResourceRecord.builder().value(value).build()).build();
    }

    private static List<String> setIdentifiers(List<ResourceRecordSet> recordSets) {
        return recordSets.stream().map(set -> set.setIdentifier() == null ? "" : set.setIdentifier()).toList();
    }

    private static List<String> values(List<ResourceRecordSet> recordSets) {
        return recordSets.stream()
                .map(set -> set.resourceRecords().isEmpty() ? "" : set.resourceRecords().get(0).value())
                .toList();
    }
}

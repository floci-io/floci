package io.github.hectorvent.floci.services.dms;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.github.hectorvent.floci.core.common.AwsException;
import io.github.hectorvent.floci.core.common.PaginatedResult;
import io.github.hectorvent.floci.core.common.RegionResolver;
import io.github.hectorvent.floci.core.storage.AccountAwareStorageBackend;
import io.github.hectorvent.floci.core.storage.StorageFactory;
import io.github.hectorvent.floci.services.dms.model.DmsResource;
import io.github.hectorvent.floci.services.dms.model.ReplicationSubnetGroup;
import io.github.hectorvent.floci.services.dms.model.ResourceTag;
import io.github.hectorvent.floci.services.ec2.Ec2Service;
import io.github.hectorvent.floci.services.ec2.model.Subnet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DmsServiceTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "123456789012";
    private static final String VPC_ID = "vpc-0dms";

    private final ObjectMapper mapper = new ObjectMapper();
    private DmsService service;
    private Ec2Service ec2Service;
    /** What an unfiltered DescribeSubnets returns; empty means the region has no default VPC. */
    private List<Subnet> regionSubnets = List.of();

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        AccountAwareStorageBackend<ReplicationSubnetGroup> store =
                AccountAwareStorageBackend.inMemory(ACCOUNT_ID);
        when(storageFactory.create(eq("dms"), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        when(storageFactory.create(eq("dms"), eq("dms-replication-subnet-groups.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) store);

        ec2Service = mock(Ec2Service.class);
        when(ec2Service.describeSubnets(eq(REGION), anyList(), anyMap())).thenAnswer(invocation -> {
            List<String> requested = invocation.getArgument(1);
            if (requested.isEmpty()) {
                return regionSubnets;
            }
            return requested.stream().map(DmsServiceTest::subnet).filter(Objects::nonNull).toList();
        });
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(regionResolver.buildArn(eq("dms"), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:dms:" + invocation.getArgument(1) + ":" + ACCOUNT_ID + ":" + invocation.getArgument(2));
        service = new DmsService(storageFactory, ec2Service, regionResolver);
    }

    @Test
    void createStoresGroupUnderLowercasedIdentifier() {
        service.createReplicationSubnetGroup(
                createRequest("Tf-Example", "example", "subnet-a", "subnet-b"), REGION);

        List<ReplicationSubnetGroup> described =
                service.describeReplicationSubnetGroups(filterRequest("tf-example"), REGION).items();

        assertEquals(1, described.size());
        ReplicationSubnetGroup group = described.getFirst();
        assertEquals("tf-example", group.getReplicationSubnetGroupIdentifier());
        assertEquals("example", group.getReplicationSubnetGroupDescription());
        assertEquals(VPC_ID, group.getVpcId());
        assertEquals("Complete", group.getSubnetGroupStatus());
        assertEquals(List.of("subnet-a", "subnet-b"), group.getSubnetIds());
        assertEquals(Map.of("subnet-a", "us-east-1a", "subnet-b", "us-east-1b"),
                group.getSubnetAvailabilityZones());
        assertEquals(List.of("IPV4"), group.getSupportedNetworkTypes());
    }

    @Test
    void createRejectsDuplicateIdentifierRegardlessOfCase() {
        service.createReplicationSubnetGroup(createRequest("dup", "first", "subnet-a", "subnet-b"), REGION);

        AwsException duplicate = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("DUP", "second", "subnet-a", "subnet-b"), REGION));
        assertEquals("ResourceAlreadyExistsFault", duplicate.getErrorCode());
    }

    @Test
    void createRejectsUnknownSubnets() {
        AwsException invalid = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("bad-subnets", "example", "subnet-a", "subnet-missing"), REGION));
        assertEquals("InvalidSubnet", invalid.getErrorCode());
    }

    @Test
    void createRejectsSubnetsInASingleAvailabilityZone() {
        AwsException tooFewZones = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("one-az", "example", "subnet-a"), REGION));
        assertEquals("ReplicationSubnetGroupDoesNotCoverEnoughAZs", tooFewZones.getErrorCode());
    }

    @Test
    void createRejectsTwoSubnetsSharingOneAvailabilityZone() {
        AwsException tooFewZones = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("same-az", "example", "subnet-a", "subnet-a2"), REGION));
        assertEquals("ReplicationSubnetGroupDoesNotCoverEnoughAZs", tooFewZones.getErrorCode());
    }

    @Test
    void createRejectsASubnetWithNoAvailabilityZone() {
        AwsException noZone = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("no-az", "example", "subnet-a", "subnet-no-az"), REGION));
        assertEquals("InvalidSubnet", noZone.getErrorCode());
    }

    @Test
    void createRejectsSubnetsSpanningVpcs() {
        AwsException crossVpc = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("cross-vpc", "example", "subnet-a", "subnet-other-vpc"), REGION));
        assertEquals("InvalidSubnet", crossVpc.getErrorCode());
    }

    @Test
    void createRejectsMissingDescription() {
        ObjectNode request = createRequest("no-description", null, "subnet-a", "subnet-b");
        AwsException missing = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("InvalidParameterValueException", missing.getErrorCode());
    }

    @Test
    void createRejectsReservedDefaultIdentifier() {
        AwsException reserved = assertThrows(AwsException.class, () -> service.createReplicationSubnetGroup(
                createRequest("Default", "example", "subnet-a", "subnet-b"), REGION));
        assertEquals("InvalidParameterValueException", reserved.getErrorCode());
    }

    @Test
    void describeIsScopedToTheRequestRegion() {
        service.createReplicationSubnetGroup(createRequest("scoped", "example", "subnet-a", "subnet-b"), REGION);

        assertTrue(service.describeReplicationSubnetGroups(mapper.createObjectNode(), "eu-west-1")
                .items().isEmpty());
    }

    @Test
    void describeFilteredOnDefaultReturnsTheDefaultVpcGroup() {
        useDefaultVpc();
        createInstanceWithoutSubnetGroup();

        List<ReplicationSubnetGroup> described =
                service.describeReplicationSubnetGroups(filterRequest("default"), REGION).items();

        assertEquals(1, described.size());
        ReplicationSubnetGroup group = described.getFirst();
        assertEquals("default", group.getReplicationSubnetGroupIdentifier());
        assertEquals(VPC_ID, group.getVpcId());
        assertEquals(List.of("subnet-a", "subnet-b"), group.getSubnetIds());
    }

    @Test
    void describeListsTheDefaultGroupAlongsideCreatedOnes() {
        useDefaultVpc();
        createInstanceWithoutSubnetGroup();
        service.createReplicationSubnetGroup(createRequest("user-group", "example", "subnet-a", "subnet-b"), REGION);

        List<String> listed = service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION).items()
                .stream().map(ReplicationSubnetGroup::getReplicationSubnetGroupIdentifier).toList();

        assertEquals(List.of("default", "user-group"), listed);
    }

    @Test
    void describeOmitsTheDefaultGroupUntilAnInstanceUsesIt() {
        useDefaultVpc();
        service.createReplicationSubnetGroup(createRequest("user-group", "example", "subnet-a", "subnet-b"), REGION);

        List<String> listed = service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION).items()
                .stream().map(ReplicationSubnetGroup::getReplicationSubnetGroupIdentifier).toList();
        assertEquals(List.of("user-group"), listed);
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(filterRequest("default"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
        // An unfiltered DescribeSubnets is what seeds the region's default VPC in EC2.
        verify(ec2Service, never()).describeSubnets(eq(REGION), eq(List.of()), anyMap());
    }

    @Test
    void describeOmitsTheDefaultGroupWhenTheRegionHasNoDefaultSubnets() {
        createInstanceWithoutSubnetGroup();
        assertTrue(service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION).items().isEmpty());
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(filterRequest("default"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void createInstanceNamingDefaultExplicitlyBringsTheDefaultGroupIntoUse() {
        useDefaultVpc();

        DmsResource instance = service.createReplicationInstance(instanceRequest("Default"), REGION);

        assertEquals("default", instance.getAttributes()
                .path("ReplicationSubnetGroup").path("ReplicationSubnetGroupIdentifier").asText());
        List<ReplicationSubnetGroup> described =
                service.describeReplicationSubnetGroups(filterRequest("default"), REGION).items();
        assertEquals(1, described.size());
        assertEquals(List.of("subnet-a", "subnet-b"), described.getFirst().getSubnetIds());
    }

    @Test
    void createInstanceNamingDefaultFaultsWhenTheRegionHasNoDefaultSubnets() {
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.createReplicationInstance(instanceRequest("default"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
        assertTrue(service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION).items().isEmpty());
    }

    @Test
    void rejectedCreateNamingDefaultNeverReadsTheRegionsSubnets() {
        useDefaultVpc();
        ObjectNode first = instanceRequest("default");
        first.remove("ReplicationSubnetGroupIdentifier");
        service.createReplicationInstance(first, REGION);

        ObjectNode duplicate = instanceRequest("default");
        ObjectNode badResourceId = instanceRequest("default");
        badResourceId.put("ReplicationInstanceIdentifier", "bad-resource-id");
        badResourceId.put("ResourceIdentifier", "1-starts-with-a-digit");
        ObjectNode badTag = instanceRequest("default");
        badTag.put("ReplicationInstanceIdentifier", "bad-tag");
        badTag.putArray("Tags").addObject().put("Key", "aws:reserved").put("Value", "v");

        assertEquals("ResourceAlreadyExistsFault", assertThrows(AwsException.class,
                () -> service.createReplicationInstance(duplicate, REGION)).getErrorCode());
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.createReplicationInstance(badResourceId, REGION)).getErrorCode());
        assertEquals("InvalidParameterValueException", assertThrows(AwsException.class,
                () -> service.createReplicationInstance(badTag, REGION)).getErrorCode());
        // Reading the region's subnets is what seeds its default VPC in the real Ec2Service.
        verify(ec2Service, never()).describeSubnets(eq(REGION), eq(List.of()), anyMap());
    }

    @Test
    void describeOfMissingGroupFaults() {
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(filterRequest("absent"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void describeWalksEveryGroupAcrossPagesWithoutDuplicatesOrOmissions() {
        List<String> created = createGroups(25);

        PaginatedResult<ReplicationSubnetGroup> first =
                service.describeReplicationSubnetGroups(pageRequest(20, null), REGION);
        assertEquals(20, first.items().size());
        assertNotNull(first.nextToken());

        PaginatedResult<ReplicationSubnetGroup> second =
                service.describeReplicationSubnetGroups(pageRequest(20, first.nextToken()), REGION);
        assertEquals(5, second.items().size());
        assertNull(second.nextToken(), "the final page must not carry a Marker");

        List<String> walked = new ArrayList<>();
        first.items().forEach(group -> walked.add(group.getReplicationSubnetGroupIdentifier()));
        second.items().forEach(group -> walked.add(group.getReplicationSubnetGroupIdentifier()));
        assertEquals(created, walked);
    }

    @Test
    void describeResumesAfterTheMarkerEvenWhenAnEarlierGroupIsDeleted() {
        createGroups(25);

        PaginatedResult<ReplicationSubnetGroup> first =
                service.describeReplicationSubnetGroups(pageRequest(20, null), REGION);
        service.deleteReplicationSubnetGroup(identifierRequest("page-00"), REGION);

        PaginatedResult<ReplicationSubnetGroup> second =
                service.describeReplicationSubnetGroups(pageRequest(20, first.nextToken()), REGION);

        assertEquals(List.of("page-20", "page-21", "page-22", "page-23", "page-24"),
                second.items().stream().map(ReplicationSubnetGroup::getReplicationSubnetGroupIdentifier).toList());
    }

    @Test
    void describeRejectsMalformedMarkerNamingMarker() {
        AwsException groups = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(pageRequest(20, "!!!"), REGION));
        assertEquals("InvalidParameterValueException", groups.getErrorCode());
        assertEquals("Invalid Marker.", groups.getMessage());

        AwsException endpoints = assertThrows(AwsException.class,
                () -> service.describeEndpoints(pageRequest(20, "!!!"), REGION));
        assertEquals("InvalidParameterValueException", endpoints.getErrorCode());
        assertEquals("Invalid Marker.", endpoints.getMessage());
    }

    @Test
    void describeDefaultsToOneHundredRecordsPerPage() {
        createGroups(25);

        PaginatedResult<ReplicationSubnetGroup> page =
                service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION);

        assertEquals(25, page.items().size());
        assertNull(page.nextToken());
    }

    @Test
    void describeRejectsMaxRecordsBelowTwenty() {
        AwsException tooSmall = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(pageRequest(19, null), REGION));
        assertEquals("InvalidParameterValueException", tooSmall.getErrorCode());
    }

    @Test
    void describeRejectsMaxRecordsAboveOneHundred() {
        AwsException tooLarge = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(pageRequest(101, null), REGION));
        assertEquals("InvalidParameterValueException", tooLarge.getErrorCode());
    }

    @Test
    void describeRejectsMaxRecordsThatIsNotAnInteger() {
        ObjectNode request = mapper.createObjectNode();
        request.put("MaxRecords", "20");

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void createRejectsADescriptionCarryingAControlCharacter() {
        ObjectNode request = createRequest("control-char", "terraform\u0001managed", "subnet-a", "subnet-b");

        AwsException nonPrintable = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("InvalidParameterValueException", nonPrintable.getErrorCode());
        AwsException notStored = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(filterRequest("control-char"), REGION));
        assertEquals("ResourceNotFoundFault", notStored.getErrorCode());
    }

    @Test
    void deleteRemovesTheGroup() {
        service.createReplicationSubnetGroup(createRequest("doomed", "example", "subnet-a", "subnet-b"), REGION);
        service.deleteReplicationSubnetGroup(identifierRequest("doomed"), REGION);

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(filterRequest("doomed"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void deleteOfMissingGroupFaults() {
        AwsException notFound = assertThrows(AwsException.class,
                () -> service.deleteReplicationSubnetGroup(identifierRequest("absent"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void clearRemovesPersistedState() {
        service.createReplicationSubnetGroup(createRequest("reset-me", "example", "subnet-a", "subnet-b"), REGION);
        service.clear();

        assertTrue(service.describeReplicationSubnetGroups(mapper.createObjectNode(), REGION).items().isEmpty());
    }

    @Test
    void createStoresTagsReadableThroughListTagsForResource() {
        ObjectNode request = createRequest("tagged", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test", "team", "platform");
        service.createReplicationSubnetGroup(request, REGION);

        assertEquals(Map.of("env", "test", "team", "platform"), tagsOf("tagged"));
    }

    @Test
    void addTagsMergesWithExistingTagsAndOverwritesByKey() {
        ObjectNode request = createRequest("merge-me", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode addRequest = mapper.createObjectNode();
        addRequest.put("ResourceArn", arn("merge-me"));
        tagList(addRequest.putArray("Tags"), "env", "prod", "owner", "data");
        service.addTagsToResource(addRequest, REGION);

        assertEquals(Map.of("env", "prod", "owner", "data"), tagsOf("merge-me"));
    }

    @Test
    void removeTagsDropsOnlyTheNamedKeys() {
        ObjectNode request = createRequest("trim-me", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test", "owner", "data");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode removeRequest = mapper.createObjectNode();
        removeRequest.put("ResourceArn", arn("trim-me"));
        removeRequest.putArray("TagKeys").add("env").add("absent-key");
        service.removeTagsFromResource(removeRequest, REGION);

        assertEquals(Map.of("owner", "data"), tagsOf("trim-me"));
    }

    @Test
    void listTagsByArnListCarriesTheOwningArnOnEachTag() {
        ObjectNode request = createRequest("arn-list", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.putArray("ResourceArnList").add(arn("arn-list"));
        List<ResourceTag> tags = service.listTagsForResource(listRequest, REGION);

        assertEquals(List.of(new ResourceTag(arn("arn-list"), "env", "test")), tags);
    }

    @Test
    void listTagsBySingleArnOmitsTheArnOnEachTag() {
        ObjectNode request = createRequest("single-arn", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);

        assertEquals(List.of(new ResourceTag(null, "env", "test")),
                service.listTagsForResource(arnRequest("single-arn"), REGION));
    }

    @Test
    void tagOperationsOnAnUnknownArnFault() {
        String missing = "arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":subgrp:not-there";
        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.put("ResourceArn", missing);

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.listTagsForResource(listRequest, REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void tagOperationsOnAnotherAccountsArnFault() {
        ObjectNode request = createRequest("other-account", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.put("ResourceArn", "arn:aws:dms:" + REGION + ":999999999999:subgrp:other-account");

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.listTagsForResource(listRequest, REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void tagOperationsOnAnotherRegionsArnFault() {
        ObjectNode request = createRequest("other-region", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.put("ResourceArn", "arn:aws:dms:eu-west-1:" + ACCOUNT_ID + ":subgrp:other-region");

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.listTagsForResource(listRequest, REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void tagOperationsOnANonSubnetGroupArnFault() {
        ObjectNode listRequest = mapper.createObjectNode();
        listRequest.put("ResourceArn", "arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":rep:Example");

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.listTagsForResource(listRequest, REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void reservedTagKeyPrefixesAreRejected() {
        ObjectNode request = createRequest("reserved-tag", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "aws:created-by", "someone");

        AwsException reserved = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("InvalidParameterValueException", reserved.getErrorCode());
    }

    @Test
    void deletingAGroupDropsItsTags() {
        ObjectNode request = createRequest("tags-die", "example", "subnet-a", "subnet-b");
        tagList(request.putArray("Tags"), "env", "test");
        service.createReplicationSubnetGroup(request, REGION);
        service.deleteReplicationSubnetGroup(identifierRequest("tags-die"), REGION);

        AwsException notFound = assertThrows(AwsException.class,
                () -> service.listTagsForResource(arnRequest("tags-die"), REGION));
        assertEquals("ResourceNotFoundFault", notFound.getErrorCode());
    }

    @Test
    void createRejectsATagValueThatIsNotAString() {
        ObjectNode request = createRequest("object-tag-value", "example", "subnet-a", "subnet-b");
        request.putArray("Tags").addObject().put("Key", "env").putObject("Value").put("nested", 1);

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void createRejectsATagsMemberThatIsNotAList() {
        ObjectNode request = createRequest("scalar-tags", "example", "subnet-a", "subnet-b");
        request.put("Tags", "env=test");

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void createRejectsASubnetIdThatIsNotAString() {
        ObjectNode request = identifierRequest("numeric-subnet");
        request.put("ReplicationSubnetGroupDescription", "example");
        request.putArray("SubnetIds").add("subnet-a").add(42);

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void describeRejectsFilterValuesThatAreNotAList() {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject();
        filter.put("Name", "replication-subnet-group-id");
        filter.put("Values", "tf-example");

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void describeRejectsAFilterValueThatIsNotAString() {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject();
        filter.put("Name", "replication-subnet-group-id");
        filter.putArray("Values").addObject().put("Value", "tf-example");

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.describeReplicationSubnetGroups(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void listTagsRejectsAnArnListElementThatIsNotAString() {
        ObjectNode request = mapper.createObjectNode();
        request.putArray("ResourceArnList").addObject().put("ResourceArn", arn("whatever"));

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.listTagsForResource(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void removeTagsRejectsATagKeyThatIsNotAString() {
        ObjectNode request = createRequest("bad-tag-keys", "example", "subnet-a", "subnet-b");
        service.createReplicationSubnetGroup(request, REGION);

        ObjectNode removeRequest = mapper.createObjectNode();
        removeRequest.put("ResourceArn", arn("bad-tag-keys"));
        removeRequest.putArray("TagKeys").add(7);

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.removeTagsFromResource(removeRequest, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void createRejectsAnIdentifierThatIsNotAString() {
        ObjectNode request = mapper.createObjectNode();
        request.put("ReplicationSubnetGroupIdentifier", 12345);
        request.put("ReplicationSubnetGroupDescription", "example");
        request.putArray("SubnetIds").add("subnet-a").add("subnet-b");

        AwsException wrongType = assertThrows(AwsException.class,
                () -> service.createReplicationSubnetGroup(request, REGION));
        assertEquals("SerializationException", wrongType.getErrorCode());
    }

    @Test
    void replicationConfigRunsBetweenStartAndStopAndCannotBeDeletedWhileRunning() {
        String config = createReplicationConfig("rc-unit");
        ObjectNode byArn = mapper.createObjectNode().put("ReplicationConfigArn", config);

        assertEquals("created", replicationStatus(config));
        service.startReplication(byArn.deepCopy().put("StartReplicationType", "resume-processing"), REGION);
        assertEquals("running", replicationStatus(config));

        AwsException running = assertThrows(AwsException.class,
                () -> service.deleteReplicationConfig(byArn, REGION));
        assertEquals("InvalidResourceStateFault", running.getErrorCode());
        assertEquals("running", replicationStatus(config));

        service.stopReplication(byArn, REGION);
        assertEquals("stopped", replicationStatus(config));
        AwsException notRunning = assertThrows(AwsException.class,
                () -> service.stopReplication(byArn, REGION));
        assertEquals("InvalidResourceStateFault", notRunning.getErrorCode());

        service.deleteReplicationConfig(byArn, REGION);
        AwsException gone = assertThrows(AwsException.class,
                () -> service.describeReplications(configFilter(config), REGION));
        assertEquals("ResourceNotFoundFault", gone.getErrorCode());
    }

    @Test
    void replicationConfigArnIsTaggable() {
        String config = createReplicationConfig("rc-tags");
        ObjectNode add = mapper.createObjectNode().put("ResourceArn", config);
        tagList(add.putArray("Tags"), "team", "data");
        service.addTagsToResource(add, REGION);

        ObjectNode list = mapper.createObjectNode().put("ResourceArn", config);
        assertEquals(Map.of("team", "data"), service.listTagsForResource(list, REGION).stream()
                .collect(Collectors.toMap(ResourceTag::key, ResourceTag::value)));
    }

    private String createReplicationConfig(String identifier) {
        String source = endpoint(identifier + "-src", "source");
        String target = endpoint(identifier + "-tgt", "target");
        ObjectNode request = mapper.createObjectNode()
                .put("ReplicationConfigIdentifier", identifier)
                .put("SourceEndpointArn", source)
                .put("TargetEndpointArn", target)
                .put("ReplicationType", "full-load")
                .put("TableMappings", "{\"rules\":[]}");
        request.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default");
        String arn = service.createReplicationConfig(request, REGION).getAttributes()
                .path("ReplicationConfigArn").asText();
        assertTrue(arn.startsWith("arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":replication-config:"), arn);
        return arn;
    }

    private String endpoint(String identifier, String type) {
        ObjectNode request = mapper.createObjectNode()
                .put("EndpointIdentifier", identifier)
                .put("EndpointType", type)
                .put("EngineName", "mysql");
        return service.createEndpoint(request, REGION).getAttributes().path("EndpointArn").asText();
    }

    private String replicationStatus(String config) {
        PaginatedResult<DmsResource> page = service.describeReplications(configFilter(config), REGION);
        assertEquals(1, page.items().size());
        return page.items().getFirst().getAttributes().path("Replication").path("Status").asText();
    }

    private ObjectNode configFilter(String config) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject();
        filter.put("Name", "replication-config-arn");
        filter.putArray("Values").add(config);
        return request;
    }

    private Map<String, String> tagsOf(String identifier) {
        return service.listTagsForResource(arnRequest(identifier), REGION).stream()
                .collect(Collectors.toMap(ResourceTag::key, ResourceTag::value));
    }

    private ObjectNode arnRequest(String identifier) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ResourceArn", arn(identifier));
        return request;
    }

    private String arn(String identifier) {
        return "arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":subgrp:" + identifier;
    }

    private static void tagList(ArrayNode tags, String... keysAndValues) {
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.addObject().put("Key", keysAndValues[i]).put("Value", keysAndValues[i + 1]);
        }
    }

    private ObjectNode createRequest(String identifier, String description, String... subnetIds) {
        ObjectNode request = identifierRequest(identifier);
        if (description != null) {
            request.put("ReplicationSubnetGroupDescription", description);
        }
        ArrayNode subnets = request.putArray("SubnetIds");
        for (String subnetId : subnetIds) {
            subnets.add(subnetId);
        }
        return request;
    }

    private ObjectNode identifierRequest(String identifier) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ReplicationSubnetGroupIdentifier", identifier);
        return request;
    }

    private List<String> createGroups(int count) {
        List<String> identifiers = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            String identifier = String.format("page-%02d", i);
            service.createReplicationSubnetGroup(
                    createRequest(identifier, "example", "subnet-a", "subnet-b"), REGION);
            identifiers.add(identifier);
        }
        return identifiers;
    }

    private void createInstanceWithoutSubnetGroup() {
        ObjectNode request = mapper.createObjectNode();
        request.put("ReplicationInstanceIdentifier", "uses-default");
        request.put("ReplicationInstanceClass", "dms.t3.micro");
        service.createReplicationInstance(request, REGION);
    }

    private ObjectNode instanceRequest(String subnetGroup) {
        ObjectNode request = mapper.createObjectNode();
        request.put("ReplicationInstanceIdentifier", "names-default");
        request.put("ReplicationInstanceClass", "dms.t3.micro");
        request.put("ReplicationSubnetGroupIdentifier", subnetGroup);
        return request;
    }

    private void useDefaultVpc() {
        Subnet a = subnet("subnet-a");
        Subnet b = subnet("subnet-b");
        a.setDefaultForAz(true);
        b.setDefaultForAz(true);
        regionSubnets = List.of(a, b);
    }

    private ObjectNode pageRequest(int maxRecords, String marker) {
        ObjectNode request = mapper.createObjectNode();
        request.put("MaxRecords", maxRecords);
        if (marker != null) {
            request.put("Marker", marker);
        }
        return request;
    }

    private ObjectNode filterRequest(String identifier) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject();
        filter.put("Name", "replication-subnet-group-id");
        filter.putArray("Values").add(identifier);
        return request;
    }

    private static Subnet subnet(String subnetId) {
        return switch (subnetId) {
            case "subnet-a" -> subnet(subnetId, VPC_ID, "us-east-1a");
            case "subnet-b" -> subnet(subnetId, VPC_ID, "us-east-1b");
            case "subnet-a2" -> subnet(subnetId, VPC_ID, "us-east-1a");
            case "subnet-no-az" -> subnet(subnetId, VPC_ID, null);
            case "subnet-other-vpc" -> subnet(subnetId, "vpc-0other", "us-east-1b");
            default -> null;
        };
    }

    private static Subnet subnet(String subnetId, String vpcId, String availabilityZone) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(subnetId);
        subnet.setVpcId(vpcId);
        subnet.setAvailabilityZone(availabilityZone);
        subnet.setRegion(REGION);
        return subnet;
    }
}

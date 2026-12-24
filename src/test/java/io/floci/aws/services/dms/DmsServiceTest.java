package io.floci.aws.services.dms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dms.model.DmsResource;
import io.floci.aws.services.dms.model.ReplicationSubnetGroup;
import io.floci.aws.services.dms.model.ResourceTag;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.testing.DmsTestCertificate;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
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
        when(regionResolver.buildArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0) + ":" + invocation.getArgument(1) + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2));
        service = new DmsService(storageFactory, ec2Service, regionResolver, noWorkers());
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
                .path("ReplicationSubnetGroup").path("ReplicationSubnetGroupIdentifier").asString());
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
    void startReplicationRejectsBothCdcSelectorsAndKeepsTheStatus() {
        String config = createReplicationConfig("rc-cdc");
        ObjectNode byArn = mapper.createObjectNode().put("ReplicationConfigArn", config)
                .put("StartReplicationType", "resume-processing");

        AwsException both = assertThrows(AwsException.class, () -> service.startReplication(
                byArn.deepCopy().put("CdcStartPosition", "checkpoint:V1#1").put("CdcStartTime", 1_700_000_000), REGION));
        assertEquals("InvalidParameterValueException", both.getErrorCode());
        assertEquals("created", replicationStatus(config));

        service.startReplication(byArn.deepCopy().put("CdcStartTime", 1_700_000_000), REGION);
        assertEquals("running", replicationStatus(config));
    }

    @Test
    void startReplicationRejectsAnUnknownTypeAndKeepsTheStatus() {
        String config = createReplicationConfig("rc-badtype");
        ObjectNode byArn = mapper.createObjectNode().put("ReplicationConfigArn", config);
        for (ObjectNode bad : List.of(byArn.deepCopy(), byArn.deepCopy().put("StartReplicationType", "bogus"))) {
            assertEquals("InvalidParameterValueException",
                    assertThrows(AwsException.class, () -> service.startReplication(bad, REGION)).getErrorCode());
        }
        assertEquals("created", replicationStatus(config));
    }

    @Test
    void replicationConfigIdentifierHasNoModelledLengthBound() {
        String identifier = "r" + "a".repeat(299);
        ObjectNode request = mapper.createObjectNode()
                .put("ReplicationConfigIdentifier", identifier)
                .put("SourceEndpointArn", endpoint("rc-long-src", "source"))
                .put("TargetEndpointArn", endpoint("rc-long-tgt", "target"))
                .put("ReplicationType", "full-load")
                .put("TableMappings", "{\"rules\":[]}");
        request.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MaxCapacityUnits", 4);
        assertEquals(identifier, service.createReplicationConfig(request, REGION).getAttributes()
                .path("ReplicationConfigIdentifier").asText());
    }

    @Test
    void computeConfigMembersMustHaveTheirModelledTypesOnCreateAndModify() {
        String config = createReplicationConfig("rc-types");
        for (ObjectNode bad : List.of(
                mapper.createObjectNode().put("MaxCapacityUnits", "four"),
                mapper.createObjectNode().put("MinCapacityUnits", 1.5),
                mapper.createObjectNode().put("MultiAZ", "yes"),
                mapper.createObjectNode().put("MaxCapacityUnits", 1L << 40),
                mapper.createObjectNode().put("KmsKeyId", 7),
                mapper.createObjectNode().set("VpcSecurityGroupIds", mapper.createObjectNode()))) {
            bad.put("ReplicationSubnetGroupId", "default");
            ObjectNode modify = mapper.createObjectNode().put("ReplicationConfigArn", config);
            modify.set("ComputeConfig", bad);
            assertEquals("SerializationException",
                    assertThrows(AwsException.class, () -> service.modifyReplicationConfig(modify, REGION))
                            .getErrorCode(), bad.toString());
        }
        ObjectNode good = mapper.createObjectNode().put("ReplicationConfigArn", config);
        good.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MaxCapacityUnits", 4)
                .put("MultiAZ", true).putArray("VpcSecurityGroupIds").add("sg-1");
        assertEquals(4, service.modifyReplicationConfig(good, REGION).getAttributes()
                .path("ComputeConfig").path("MaxCapacityUnits").asInt());
    }

    @Test
    void createAndModifyBothRequireMaxCapacityUnits() {
        ObjectNode request = mapper.createObjectNode()
                .put("ReplicationConfigIdentifier", "rc-no-max")
                .put("SourceEndpointArn", endpoint("rc-no-max-src", "source"))
                .put("TargetEndpointArn", endpoint("rc-no-max-tgt", "target"))
                .put("ReplicationType", "full-load")
                .put("TableMappings", "{\"rules\":[]}");
        request.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default");
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.createReplicationConfig(request, REGION))
                        .getErrorCode());

        String config = createReplicationConfig("rc-partial-modify");
        ObjectNode modify = mapper.createObjectNode().put("ReplicationConfigArn", config);
        modify.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MultiAZ", true);
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.modifyReplicationConfig(modify, REGION))
                        .getErrorCode());
        ((ObjectNode) modify.get("ComputeConfig")).put("MaxCapacityUnits", 4);
        assertTrue(service.modifyReplicationConfig(modify, REGION).getAttributes()
                .path("ComputeConfig").path("MultiAZ").asBoolean());
    }

    @Test
    void modifyChecksASubmittedMaxAgainstTheSavedMin() {
        String config = createReplicationConfig("rc-saved-min");
        ObjectNode setMin = mapper.createObjectNode().put("ReplicationConfigArn", config);
        setMin.putObject("ComputeConfig").put("MaxCapacityUnits", 16).put("MinCapacityUnits", 8);
        service.modifyReplicationConfig(setMin, REGION);
        ObjectNode lowerMax = mapper.createObjectNode().put("ReplicationConfigArn", config);
        lowerMax.putObject("ComputeConfig").put("MaxCapacityUnits", 4);
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.modifyReplicationConfig(lowerMax, REGION))
                        .getErrorCode());
    }

    @Test
    void availabilityZoneCannotBeSetWithMultiAz() {
        String config = createReplicationConfig("rc-az");
        ObjectNode modify = mapper.createObjectNode().put("ReplicationConfigArn", config);
        modify.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MaxCapacityUnits", 4)
                .put("MultiAZ", true).put("AvailabilityZone", "us-east-1a");
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.modifyReplicationConfig(modify, REGION))
                        .getErrorCode());

        ObjectNode single = mapper.createObjectNode().put("ReplicationConfigArn", config);
        single.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MaxCapacityUnits", 4)
                .put("MultiAZ", false).put("AvailabilityZone", "us-east-1a");
        assertEquals("us-east-1a", service.modifyReplicationConfig(single, REGION).getAttributes()
                .path("ComputeConfig").path("AvailabilityZone").asText());
    }

    @Test
    void computeConfigCapacityUnitsMustBePositiveAndMinMustNotExceedMax() {
        String config = createReplicationConfig("rc-units");
        for (ObjectNode bad : List.of(
                mapper.createObjectNode().put("MaxCapacityUnits", 0),
                mapper.createObjectNode().put("MinCapacityUnits", -1),
                mapper.createObjectNode().put("MaxCapacityUnits", 3),
                mapper.createObjectNode().put("MaxCapacityUnits", 1000),
                mapper.createObjectNode().put("MinCapacityUnits", 8).put("MaxCapacityUnits", 4))) {
            bad.put("ReplicationSubnetGroupId", "default");
            ObjectNode modify = mapper.createObjectNode().put("ReplicationConfigArn", config);
            modify.set("ComputeConfig", bad);
            assertEquals("InvalidParameterValueException",
                    assertThrows(AwsException.class, () -> service.modifyReplicationConfig(modify, REGION))
                            .getErrorCode(), bad.toString());
        }
        ObjectNode equal = mapper.createObjectNode().put("ReplicationConfigArn", config);
        equal.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default")
                .put("MinCapacityUnits", 4).put("MaxCapacityUnits", 4);
        assertEquals(4, service.modifyReplicationConfig(equal, REGION).getAttributes()
                .path("ComputeConfig").path("MinCapacityUnits").asInt());
    }

    @Test
    void startReplicationKeepsTheCdcPositionsItWasGiven() {
        String config = createReplicationConfig("rc-cdc-pos");
        ObjectNode start = mapper.createObjectNode().put("ReplicationConfigArn", config)
                .put("StartReplicationType", "start-replication").put("CdcStartPosition", "checkpoint:1")
                .put("CdcStopPosition", "server_time:2026-01-01T00:00:00");
        JsonNode replication = service.startReplication(start, REGION).getAttributes().path("Replication");
        assertEquals("checkpoint:1", replication.path("CdcStartPosition").asText());
        assertEquals("server_time:2026-01-01T00:00:00", replication.path("CdcStopPosition").asText());

        service.stopReplication(mapper.createObjectNode().put("ReplicationConfigArn", config), REGION);
        ObjectNode byTime = mapper.createObjectNode().put("ReplicationConfigArn", config)
                .put("StartReplicationType", "resume-processing").put("CdcStartTime", 1767225600);
        replication = service.startReplication(byTime, REGION).getAttributes().path("Replication");
        assertEquals(1767225600, replication.path("CdcStartTime").asInt());
        assertFalse(replication.has("CdcStartPosition"));

        service.stopReplication(mapper.createObjectNode().put("ReplicationConfigArn", config), REGION);
        ObjectNode badTime = mapper.createObjectNode().put("ReplicationConfigArn", config)
                .put("StartReplicationType", "resume-processing").put("CdcStartTime", "yesterday");
        assertEquals("SerializationException",
                assertThrows(AwsException.class, () -> service.startReplication(badTime, REGION)).getErrorCode());
    }

    @Test
    void storedArnFindsAReplicationConfigByItsIdentifierOrItsArn() {
        String arn = createReplicationConfig("rc-iam");

        assertEquals(Optional.of(arn), service.storedArn("ReplicationConfig", "rc-iam", REGION));
        assertEquals(Optional.of(arn), service.storedArn("ReplicationConfig", arn, REGION));
        assertEquals(Optional.empty(), service.storedArn("ReplicationConfig", "rc-iam", "eu-west-1"));
        assertEquals(Optional.empty(), service.storedArn("Endpoint", "rc-iam", REGION));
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
        assertEquals("Stop Reason NORMAL", service.describeReplications(configFilter(config), REGION).items().getFirst()
                .getAttributes().path("Replication").path("StopReason").asText());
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
        request.putObject("ComputeConfig").put("ReplicationSubnetGroupId", "default").put("MaxCapacityUnits", 4);
        String arn = service.createReplicationConfig(request, REGION).getAttributes()
                .path("ReplicationConfigArn").asText();
        assertTrue(arn.contains(":dms:" + REGION + ":" + ACCOUNT_ID + ":replication-config:"), arn);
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

    /**
     * IAM finds the DMS resource a request names by its identifier or its ARN, read in place: an endpoint's ARN, which
     * ends in the id DMS minted, from its identifier or its ARN; a subnet group's, which ends in its identifier, from
     * the identifier in any case. Another type, another Region or a value naming none finds nothing.
     */
    @Test
    void storedArnFindsAResourceByItsIdentifierOrItsArn() {
        ObjectNode endpoint = mapper.createObjectNode().put("EndpointIdentifier", "src-1")
                .put("EndpointType", "source").put("EngineName", "mysql");
        String arn = service.createEndpoint(endpoint, REGION).getAttributes().path("EndpointArn").asString();
        service.createReplicationSubnetGroup(createRequest("Group-1", "group", "subnet-a", "subnet-b"), REGION);

        assertEquals(Optional.of(arn), service.storedArn("Endpoint", "src-1", REGION));
        assertEquals(Optional.of(arn), service.storedArn("Endpoint", arn, REGION));
        assertEquals(Optional.of("arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":subgrp:group-1"),
                service.storedArn("ReplicationSubnetGroup", "GROUP-1", REGION));
        assertEquals(Optional.empty(), service.storedArn("Endpoint", "src-2", REGION));
        assertEquals(Optional.empty(), service.storedArn("Endpoint", "src-1", "eu-west-1"));
        assertEquals(Optional.empty(), service.storedArn("ReplicationTask", "src-1", REGION));
        assertEquals(Optional.empty(), service.storedArn("Certificate", "src-1", REGION));
    }

    /**
     * IAM reads the tags DMS keeps on a resource by its ARN, in the ARN's account and Region, as a copy; an ARN of
     * another account or Region, of a kind DMS holds none of, or naming nothing it holds has none.
     */
    @Test
    void storedTagsReadTheResourceTheArnNames() {
        ObjectNode request = createRequest("tagged", "tagged", "subnet-a", "subnet-b");
        request.putArray("Tags").addObject().put("Key", "team").put("Value", "blue");
        service.createReplicationSubnetGroup(request, REGION);
        ObjectNode endpoint = mapper.createObjectNode().put("EndpointIdentifier", "tagged-endpoint")
                .put("EndpointType", "source").put("EngineName", "mysql");
        endpoint.putArray("Tags").addObject().put("Key", "team").put("Value", "red");
        String endpointArn = service.createEndpoint(endpoint, REGION).getAttributes().path("EndpointArn").asString();
        String arn = "arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":subgrp:tagged";

        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        assertEquals(Map.of("team", "red"), service.storedTags(endpointArn));
        service.storedTags(arn).put("forged", "yes");
        assertEquals(Map.of("team", "blue"), service.storedTags(arn));
        assertEquals(Map.of(), service.storedTags(arn.replace(REGION, "eu-west-1")));
        assertEquals(Map.of(), service.storedTags(arn.replace(ACCOUNT_ID, "999999999999")));
        assertEquals(Map.of(), service.storedTags(arn.replace(":subgrp:", ":cert:")));
        assertEquals(Map.of(), service.storedTags(arn + "-missing"));
        assertEquals(Map.of(), service.storedTags("not-an-arn"));
    }

    @Test
    void importCertificateReportsWhatThePemHolds() {
        ObjectNode request = certificateRequest("ca-bundle");
        request.putArray("Tags").addObject().put("Key", "team").put("Value", "data");

        ObjectNode imported = service.importCertificate(request, REGION).getAttributes();

        assertEquals("ca-bundle", imported.path("CertificateIdentifier").asString());
        assertTrue(imported.path("CertificateArn").asString()
                .matches("arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":cert:[A-Z2-7]{26}"));
        assertEquals(ACCOUNT_ID, imported.path("CertificateOwner").asString());
        assertEquals(DmsTestCertificate.PEM, imported.path("CertificatePem").asString());
        assertEquals(DmsTestCertificate.NOT_BEFORE.getEpochSecond(), imported.path("ValidFromDate").asDouble());
        assertEquals(DmsTestCertificate.NOT_AFTER.getEpochSecond(), imported.path("ValidToDate").asDouble());
        assertEquals(DmsTestCertificate.SIGNING_ALGORITHM, imported.path("SigningAlgorithm").asString());
        assertEquals(DmsTestCertificate.KEY_LENGTH, imported.path("KeyLength").asInt());
        assertTrue(imported.path("CertificateCreationDate").isNumber());
        assertEquals(Map.of("team", "data"), service.storedTags(imported.path("CertificateArn").asString()));
    }

    @Test
    void importCertificateStoresAWalletAsSent() {
        ObjectNode request = mapper.createObjectNode().put("CertificateIdentifier", "oracle-wallet")
                .put("CertificateWallet", "AQIDBA==");

        ObjectNode imported = service.importCertificate(request, REGION).getAttributes();

        assertEquals("AQIDBA==", imported.path("CertificateWallet").asString());
        assertTrue(imported.path("CertificatePem").isMissingNode());
        assertTrue(imported.path("ValidFromDate").isMissingNode());
    }

    @Test
    void importCertificateReportsNoKeyLengthForAnEcKey() {
        ObjectNode imported = service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "ec-cert").put("CertificatePem", DmsTestCertificate.EC_PEM), REGION)
                .getAttributes();

        assertEquals(DmsTestCertificate.EC_SIGNING_ALGORITHM, imported.path("SigningAlgorithm").asString());
        assertTrue(imported.path("ValidToDate").isNumber());
        assertTrue(imported.path("KeyLength").isMissingNode());
    }

    @Test
    void importCertificateDescribesTheFirstCertificateOfABundle() {
        ObjectNode imported = service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "bundle")
                .put("CertificatePem", DmsTestCertificate.EC_PEM + DmsTestCertificate.PEM), REGION).getAttributes();

        assertEquals(DmsTestCertificate.EC_SIGNING_ALGORITHM, imported.path("SigningAlgorithm").asString());
        assertEquals(DmsTestCertificate.EC_PEM + DmsTestCertificate.PEM, imported.path("CertificatePem").asString());
    }

    @Test
    void importCertificateGivenAPemAndAWalletKeepsOnlyThePem() {
        ObjectNode imported = service.importCertificate(certificateRequest("pem-and-wallet")
                .put("CertificateWallet", "AQIDBA=="), REGION).getAttributes();

        assertEquals(DmsTestCertificate.PEM, imported.path("CertificatePem").asString());
        assertEquals(DmsTestCertificate.KEY_LENGTH, imported.path("KeyLength").asInt());
        assertTrue(imported.path("CertificateWallet").isMissingNode());
    }

    @Test
    void importCertificateRejectsInvalidRequests() {
        assertFault("InvalidCertificateFault", () -> service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "not-x509").put("CertificatePem", "not a certificate"), REGION));
        assertFault("InvalidParameterValueException", () -> service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "no-content"), REGION));
        assertFault("InvalidCertificateFault", () -> service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "blank-pem").put("CertificatePem", "   \n"), REGION));
        assertFault("SerializationException", () -> service.importCertificate(mapper.createObjectNode()
                .put("CertificateIdentifier", "bad-wallet").put("CertificateWallet", "not base64!"), REGION));
        assertFault("InvalidParameterValueException",
                () -> service.importCertificate(certificateRequest("ends-with-"), REGION));
        assertFault("InvalidParameterValueException",
                () -> service.importCertificate(certificateRequest("two--hyphens"), REGION));

        service.importCertificate(certificateRequest("duplicate"), REGION);
        assertFault("ResourceAlreadyExistsFault",
                () -> service.importCertificate(certificateRequest("duplicate"), REGION));
    }

    @Test
    void describeCertificatesFiltersByIdentifierAndArn() {
        String first = certificateArn(service.importCertificate(certificateRequest("cert-a"), REGION));
        service.importCertificate(certificateRequest("cert-b"), REGION);

        assertEquals(List.of("cert-a", "cert-b"), certificateIds(mapper.createObjectNode()));
        assertEquals(List.of("cert-b"), certificateIds(certificateFilter("certificate-id", "cert-b")));
        assertEquals(List.of("cert-a"), certificateIds(certificateFilter("certificate-arn", first)));
        assertEquals("No Certificates found matching provided filters", assertFault("ResourceNotFoundFault",
                () -> service.describeCertificates(certificateFilter("certificate-id", "cert-c"), REGION))
                .getMessage());
        assertFault("InvalidParameterValueException",
                () -> service.describeCertificates(certificateFilter("certificate-owner", ACCOUNT_ID), REGION));
        assertEquals(List.of(), service.describeCertificates(mapper.createObjectNode(), "eu-west-1").items());
    }

    @Test
    void deleteCertificateRefusesOneAnEndpointUses() {
        String arn = certificateArn(service.importCertificate(certificateRequest("in-use"), REGION));
        String endpoint = service.createEndpoint(mapper.createObjectNode().put("EndpointIdentifier", "docdb-target")
                        .put("EndpointType", "target").put("EngineName", "docdb").put("CertificateArn", arn), REGION)
                .getAttributes().path("EndpointArn").asString();
        ObjectNode delete = mapper.createObjectNode().put("CertificateArn", arn);

        assertFault("InvalidResourceStateFault", () -> service.deleteCertificate(delete, REGION));

        service.deleteEndpoint(mapper.createObjectNode().put("EndpointArn", endpoint), REGION);
        assertEquals("in-use", service.deleteCertificate(delete, REGION).getAttributes()
                .path("CertificateIdentifier").asString());
        assertEquals(List.of(), service.describeCertificates(mapper.createObjectNode(), REGION).items());
        assertEquals(Map.of(), service.storedTags(arn));
        assertEquals("Certificate for " + arn + " not found.",
                assertFault("ResourceNotFoundFault", () -> service.deleteCertificate(delete, REGION)).getMessage());
    }

    @Test
    void certificateNotFoundMessagesLeaveOtherKindsUnchanged() {
        ObjectNode filter = mapper.createObjectNode();
        filter.putArray("Filters").addObject().put("Name", "endpoint-id").putArray("Values").add("missing");

        assertEquals("No Endpoint found matching provided filters.", assertFault("ResourceNotFoundFault",
                () -> service.describeEndpoints(filter, REGION)).getMessage());
        String missing = "arn:aws:dms:" + REGION + ":" + ACCOUNT_ID + ":endpoint:MISSING";
        assertEquals("Resource " + missing + " not found.", assertFault("ResourceNotFoundFault",
                () -> service.deleteEndpoint(mapper.createObjectNode().put("EndpointArn", missing), REGION))
                .getMessage());
    }

    @Test
    void deleteCertificateRejectsAnArnOfAnotherKind() {
        String endpoint = service.createEndpoint(mapper.createObjectNode().put("EndpointIdentifier", "src")
                        .put("EndpointType", "source").put("EngineName", "mysql"), REGION)
                .getAttributes().path("EndpointArn").asString();

        assertFault("InvalidParameterValueException", () -> service.deleteCertificate(
                mapper.createObjectNode().put("CertificateArn", endpoint), REGION));
        assertFault("InvalidParameterValueException", () -> service.deleteCertificate(
                mapper.createObjectNode().put("CertificateArn", "not-an-arn"), REGION));
        assertFault("InvalidParameterValueException",
                () -> service.deleteCertificate(mapper.createObjectNode(), REGION));
    }

    @Test
    void storedArnFindsACertificateByItsIdentifierOrItsArn() {
        String arn = certificateArn(service.importCertificate(certificateRequest("iam-cert"), REGION));

        assertEquals(Optional.of(arn), service.storedArn("Certificate", "iam-cert", REGION));
        assertEquals(Optional.of(arn), service.storedArn("Certificate", arn, REGION));
        assertEquals(Optional.empty(), service.storedArn("Certificate", "iam-cert", "eu-west-1"));
        assertEquals(Optional.empty(), service.storedArn("Endpoint", "iam-cert", REGION));
    }

    private ObjectNode certificateRequest(String identifier) {
        return mapper.createObjectNode().put("CertificateIdentifier", identifier)
                .put("CertificatePem", DmsTestCertificate.PEM);
    }

    private ObjectNode certificateFilter(String name, String value) {
        ObjectNode request = mapper.createObjectNode();
        ObjectNode filter = request.putArray("Filters").addObject().put("Name", name);
        filter.putArray("Values").add(value);
        return request;
    }

    private List<String> certificateIds(ObjectNode request) {
        return service.describeCertificates(request, REGION).items().stream()
                .map(certificate -> certificate.getAttributes().path("CertificateIdentifier").asString())
                .toList();
    }

    private static String certificateArn(DmsResource certificate) {
        return certificate.getAttributes().path("CertificateArn").asString();
    }

    private static AwsException assertFault(String code, Executable call) {
        AwsException fault = assertThrows(AwsException.class, call);
        assertEquals(code, fault.getErrorCode());
        return fault;
    }

    /**
     * An endpoint stored before keys carried the account is the default account's: IAM finds it under its identifier,
     * as the handlers load it, and leaves it under its key.
     */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void storedArnFindsALegacyEndpointInPlace() {
        InMemoryStorage<String, DmsResource> raw = new InMemoryStorage<>();
        StorageFactory legacyStorage = mock(StorageFactory.class);
        when(legacyStorage.create(eq("dms"), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory(ACCOUNT_ID));
        AccountAwareStorageBackend<DmsResource> endpointStore = new AccountAwareStorageBackend<>(raw, null, ACCOUNT_ID);
        when(legacyStorage.create(eq("dms"), eq("dms-endpoints.json"), any(TypeReference.class)))
                .thenReturn((AccountAwareStorageBackend) endpointStore);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenReturn(ACCOUNT_ID);
        when(resolver.buildArn(anyString(), anyString(), anyString())).thenAnswer(invocation ->
                "arn:aws:" + invocation.getArgument(0) + ":" + invocation.getArgument(1) + ":" + ACCOUNT_ID + ":"
                        + invocation.getArgument(2));
        DmsService withLegacy = new DmsService(legacyStorage, ec2Service, resolver, noWorkers());
        String arn = withLegacy.createEndpoint(mapper.createObjectNode().put("EndpointIdentifier", "legacy-1")
                .put("EndpointType", "source").put("EngineName", "mysql"), REGION)
                .getAttributes().path("EndpointArn").asString();
        String prefixed = raw.keys().iterator().next();
        raw.put(prefixed.substring(ACCOUNT_ID.length() + 1), raw.get(prefixed).orElseThrow());
        raw.delete(prefixed);
        Set<String> before = Set.copyOf(raw.keys());

        assertEquals(Optional.of(arn), withLegacy.storedArn("Endpoint", "legacy-1", REGION));
        assertEquals(before, Set.copyOf(raw.keys()));
    }

    private static DmsTaskRunner noWorkers() {
        return new DmsTaskRunner(List::of, Runnable::run);
    }
}

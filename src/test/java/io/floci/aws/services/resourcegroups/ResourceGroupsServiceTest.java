package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ResourceGroupsServiceTest {
    static final String ACCOUNT = "111122223333";
    static final String REGION = "eu-west-1";
    static final String CONFIGURATION = """
            [{"Type":"AWS::EC2::CapacityReservationPool"},
             {"Type":"AWS::ResourceGroups::Generic","Parameters":[
               {"Name":"allowed-resource-types","Values":["AWS::EC2::CapacityReservation"]}]}]
            """;
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Map<String, CapacityReservation> reservations = new HashMap<>();
    private final Map<String, Map<String, String>> tagged = new LinkedHashMap<>();
    private ResourceGroupsService service;
    private AccountAwareStorageBackend<ResourceGroup> groups;
    private Ec2Service ec2;
    private Clock clock;

    @BeforeEach
    void setUp() {
        ec2 = mock(Ec2Service.class);
        clock = mock(Clock.class);
        when(clock.millis()).thenReturn(1000L);
        when(ec2.describeCapacityReservations(anyString(), anyList(), anyMap())).thenAnswer(invocation -> {
            List<String> ids = invocation.getArgument(1);
            CapacityReservation reservation = reservations.get(ids.getFirst());
            if (reservation == null) {
                throw new AwsException("InvalidCapacityReservationId.NotFound", "missing", 400);
            }
            return List.of(reservation);
        });
        groups = AccountAwareStorageBackend.inMemory(ACCOUNT);
        service = new ResourceGroupsService(groups, ec2, clock, (region, filters) -> tagged.entrySet().stream()
                .filter(resource -> filters.stream().allMatch(filter -> {
                    String value = resource.getValue().get(filter.key());
                    return value != null && (filter.values().isEmpty() || filter.values().contains(value));
                }))
                .map(Map.Entry::getKey).toList());
    }

    private static String tagQuery(String filters) {
        return "{\"ResourceTypeFilters\":[\"AWS::AllSupported\"],\"TagFilters\":" + filters + "}";
    }

    private ResourceGroup createQueried(String name, String query) {
        return service.create(REGION, ACCOUNT, json(Map.of("Name", name,
                "ResourceQuery", Map.of("Type", "TAG_FILTERS_1_0", "Query", query))));
    }

    private List<String> listedNames(Map<String, Object> request, String maxResults, String nextToken) {
        return service.groups(REGION, ACCOUNT, json(request), maxResults, nextToken).groups().stream()
                .map(ResourceGroup::name).toList();
    }

    private JsonNode json(Object value) {
        return mapper.valueToTree(value);
    }

    private JsonNode createRequest(String name) throws Exception {
        return mapper.readTree("{\"Name\":\"" + name + "\",\"Configuration\":" + CONFIGURATION
                + ",\"Description\":\"capacity pool\",\"Tags\":{\"purpose\":\"test\"}}");
    }

    private ResourceGroup create(String name) throws Exception {
        return service.create(REGION, ACCOUNT, createRequest(name));
    }

    private String reservation(int number) {
        String id = "cr-" + String.format("%017x", number);
        CapacityReservation reservation = new CapacityReservation();
        reservation.setCapacityReservationId(id);
        reservation.setCapacityReservationArn(
                AwsArnUtils.Arn.of("ec2", REGION, ACCOUNT, "capacity-reservation/" + id).toString());
        reservation.setOwnerId(ACCOUNT);
        reservation.setState("active");
        reservations.put(id, reservation);
        return reservation.getCapacityReservationArn();
    }

    private Map<String, Object> add(String group, String... arns) {
        return service.add(REGION, ACCOUNT, json(Map.of("Group", group, "ResourceArns", List.of(arns))));
    }

    private Map<String, Object> list(String group) {
        return service.list(REGION, ACCOUNT, json(Map.of("Group", group)));
    }

    @Test
    void storesConfigurationTagsAndDeprecatedNameSelector() throws Exception {
        ResourceGroup group = create("pool");
        assertEquals("arn:aws:resource-groups:eu-west-1:111122223333:group/pool", group.arn());
        assertEquals("capacity pool", group.description());
        assertEquals(Map.of("purpose", "test"), group.tags());
        assertEquals(2, group.configuration().size());
        assertEquals(group, service.get(REGION, ACCOUNT, json(Map.of("GroupName", "pool"))));
        assertEquals(group, mapper.readValue(mapper.writeValueAsBytes(group), ResourceGroup.class));
        assertThrows(AwsException.class, () -> create("pool"));
    }

    @Test
    void realMembershipIsIdempotentAndDeleteLeavesReservations() throws Exception {
        ResourceGroup group = create("pool");
        String arn = reservation(1);
        Map<String, Object> result = add(group.arn(), arn, arn);
        assertEquals(List.of(arn), result.get("Succeeded"));
        assertEquals(List.of(), result.get("Failed"));
        assertEquals(List.of(), result.get("Pending"));
        assertEquals(result, add("pool", arn));
        Map<String, String> identifier = Map.of("ResourceArn", arn, "ResourceType", ResourceGroupsService.RESOURCE_TYPE);
        assertEquals(List.of(identifier), list("pool").get("ResourceIdentifiers"));
        assertEquals(List.of(Map.of("Identifier", identifier)), list("pool").get("Resources"));
        service.delete(REGION, ACCOUNT, json(Map.of("GroupName", "pool")));
        assertEquals("NotFoundException", assertThrows(AwsException.class,
                () -> list("pool")).getErrorCode());
        assertEquals(1, reservations.size());
        create("pool");
        assertEquals(List.of(), list("pool").get("ResourceIdentifiers"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-gov-west-1", "cn-north-1", "us-iso-east-1", "eusc-de-east-1"})
    void derivesPartitionFromActualRegion(String region) throws Exception {
        ResourceGroup group = service.create(region, ACCOUNT, createRequest("pool"));
        assertEquals(AwsArnUtils.Arn.of("resource-groups", region, ACCOUNT, "group/pool").toString(), group.arn());
        assertEquals(group, service.get(region, ACCOUNT, json(Map.of("Group", "pool"))));
        if (!region.startsWith("eusc-")) {
            assertEquals(group, service.get(region, ACCOUNT, json(Map.of("Group", group.arn()))));
        }
    }

    @Test
    void accountRegionAndFullArnSelectorsAreIsolated() throws Exception {
        ResourceGroup group = create("pool");
        assertThrows(AwsException.class, () -> service.get(REGION, "444455556666", json(Map.of("Group", "pool"))));
        assertThrows(AwsException.class, () -> service.get("us-east-1", ACCOUNT, json(Map.of("Group", "pool"))));
        assertThrows(AwsException.class,
                () -> service.get(REGION, "444455556666", json(Map.of("Group", group.arn()))));
        assertThrows(AwsException.class,
                () -> service.get("us-east-1", ACCOUNT, json(Map.of("Group", group.arn()))));
        ResourceGroup other = service.create(REGION, "444455556666", createRequest("pool"));
        assertNotEquals(group.arn(), other.arn());
    }

    @Test
    void missingForeignAndInactiveReservationsReturnFailedWithoutMembership() throws Exception {
        create("pool");
        String active = reservation(1);
        String cancelled = reservation(2);
        reservations.get("cr-00000000000000002").setState("cancelled");
        String absent = active.replace("00000000000000001", "00000000000000003");
        String foreign = active.replace(ACCOUNT, "444455556666");
        Map<String, Object> result = add("pool", active, cancelled, absent, foreign);
        assertEquals(List.of(active), result.get("Succeeded"));
        List<?> failed = (List<?>) result.get("Failed");
        assertEquals(3, failed.size());
        assertTrue(failed.stream().allMatch(item -> ((Map<?, ?>) item).get("ErrorCode")
                .equals("ResourceGroupsValidationException")));
        assertEquals(1, ((List<?>) list("pool").get("ResourceIdentifiers")).size());
    }

    @ParameterizedTest
    @CsvSource({
            "arn:aws:ec2:us-east-1:111122223333:capacity-reservation/cr-00000000000000001,ValidationException",
            "arn:aws:ec2:eu-west-1:111122223333:instance/i-00000000000000001,ResourceArnValidationException",
            "arn:aws:lambda:eu-west-1:111122223333:function:missing,ResourceArnValidationException",
            "arn:aws:ec2:eu-west-1:111122223333:capacity-reservation/cr-invalid,ResourceGroupsValidationException"
    })
    void unsupportedReservationIdentityUsesTheAwsPerResourceFailure(String arn, String code) throws Exception {
        create("pool");
        Map<String, Object> result = add("pool", arn);
        List<?> failed = (List<?>) result.get("Failed");
        assertEquals(1, failed.size());
        assertEquals(code, ((Map<?, ?>) failed.getFirst()).get("ErrorCode"));
        assertEquals(List.of(), result.get("Succeeded"));
        assertEquals(List.of(), list("pool").get("ResourceIdentifiers"));
    }

    @Test
    void unexpectedLookupOrForeignRecordedOwnerDoesNotCommitEarlierSuccess() throws Exception {
        create("pool");
        String first = reservation(1);
        String second = reservation(2);
        reservations.get("cr-00000000000000002").setOwnerId("444455556666");
        assertThrows(AwsException.class, () -> add("pool", first, second));
        assertEquals(List.of(), list("pool").get("ResourceIdentifiers"));
        when(ec2.describeCapacityReservations(eq(REGION), eq(List.of("cr-00000000000000002")), anyMap()))
                .thenThrow(new AwsException("ServiceUnavailable", "not ready", 503));
        assertEquals(503, assertThrows(AwsException.class, () -> add("pool", first, second)).getHttpStatus());
        assertEquals(List.of(), list("pool").get("ResourceIdentifiers"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}", "[]", "{\"Name\":\"pool\"}", "{\"Name\":\"pool\",\"Configuration\":[]}",
            "{\"Name\":\"pool\",\"Configuration\":[{\"Type\":\"AWS::EC2::HostManagement\"}]}",
            "{\"Name\":\"pool\",\"ResourceQuery\":{}}"
    })
    void unsupportedOrMissingConfigurationFails(String body) throws Exception {
        assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, mapper.readTree(body)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWSreserved", "aWsreserved", "bad/name", "bad name", ""})
    void invalidNamesRefuse(String name) throws Exception {
        assertThrows(AwsException.class, () -> create(name));
    }

    @Test
    void publicSdkNameAndDescriptionBoundsArePreserved() throws Exception {
        JsonNode request = mapper.readTree("{\"Name\":\"" + "p".repeat(300) + "\",\"Description\":\""
                + "a".repeat(1024) + "\",\"Configuration\":" + CONFIGURATION + "}");
        assertEquals(300, service.create(REGION, ACCOUNT, request).name().length());
        assertThrows(AwsException.class, () -> create("p".repeat(301)));
        assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT,
                mapper.readTree(request.toString().replace("a".repeat(1024), "a".repeat(1025)))));
        assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT,
                mapper.readTree(request.toString().replace("a".repeat(1024), "bad/description"))));
    }

    @Test
    void malformedConfigurationParametersAndMixedQueryRefuse() throws Exception {
        String valid = mapper.writeValueAsString(createRequest("pool"));
        for (String changed : List.of(
                valid.replace(ResourceGroupsService.RESOURCE_TYPE, "AWS::EC2::Instance"),
                valid.replace("allowed-resource-types", "unrecognized"),
                valid.replace("AWS::EC2::CapacityReservationPool", "AWS::ResourceGroups::Generic"),
                valid.replace("\"Name\":\"pool\"", "\"Name\":\"pool\",\"ResourceQuery\":{}"))) {
            assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, mapper.readTree(changed)));
        }
    }

    @Test
    void invalidMembershipRequestsFailBeforeAnyChange() throws Exception {
        create("pool");
        String valid = reservation(1);
        assertThrows(AwsException.class, () -> add("pool"));
        assertThrows(AwsException.class, () -> add("pool", valid, "not-an-arn"));
        assertThrows(AwsException.class, () -> add("missing", valid));
        assertThrows(AwsException.class, () -> service.get(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "GroupName", "pool"))));
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "MaxResults", true))));
        assertEquals(List.of(), list("pool").get("ResourceIdentifiers"));
        verifyNoInteractions(ec2);
    }

    @Test
    void ignoresUnknownFieldsAndChecksModeledTagsAndMetadata() throws Exception {
        JsonNode request = createRequest("pool");
        ((ObjectNode) request).put("Group", "ignored");
        ((ObjectNode) request).set("Tags", json(Map.of("équipe /", "a:b@c")));
        ResourceGroup group = service.create(REGION, ACCOUNT, request);
        assertEquals(Map.of("équipe /", "a:b@c"), group.tags());
        assertEquals("pool", group.name());
        for (String field : List.of("Owner", "DisplayName", "Criticality")) {
            JsonNode modeled = createRequest("metadata-" + field);
            ((ObjectNode) modeled).set(field,
                    json(field.equals("Criticality") ? 7 : "valid / +"));
            assertEquals("Unsupported parameter for this operation",
                    assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, modeled)).getMessage());
        }
        for (Map<String, String> tags : List.of(Map.of("bad$", "value"), Map.of("key", "bad$"))) {
            JsonNode invalid = createRequest("bad-tags");
            ((ObjectNode) invalid).set("Tags", json(tags));
            assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, invalid));
        }
        for (int value : List.of(0, 11)) {
            JsonNode invalid = createRequest("bad-criticality");
            ((ObjectNode) invalid).put("Criticality", value);
            assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, invalid));
        }
        assertEquals("pool", service.get(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "Unknown", "ignored", "DisplayName", Map.of()))).name());
    }

    @Test
    void paginationSurvivesRemovalOfTheLastItemOnThePreviousPage() throws Exception {
        ResourceGroup group = create("pool");
        String first = reservation(1);
        String second = reservation(2);
        String third = reservation(3);
        add("pool", first, second, third);
        String token = (String) service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "MaxResults", 2))).get("NextToken");
        groups.putForAccount(ACCOUNT, REGION + "::pool", group.withMembers(List.of(first, third)));
        Map<String, Object> page = service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "NextToken", token)));
        assertEquals(List.of(Map.of("ResourceArn", third, "ResourceType", ResourceGroupsService.RESOURCE_TYPE)),
                page.get("ResourceIdentifiers"));
        assertFalse(page.containsKey("NextToken"));
    }

    @Test
    void paginationKeepsSnapshotScopeReplayAndGroupGeneration() throws Exception {
        create("pool");
        create("other");
        String first = reservation(1);
        String second = reservation(2);
        add("pool", first, second);
        Map<String, Object> firstPage = service.list(REGION, ACCOUNT, json(Map.of("Group", "pool", "MaxResults", 1)));
        String token = (String) firstPage.get("NextToken");
        assertTrue(token.matches("[a-zA-Z0-9+/]*={0,2}"));
        assertDoesNotThrow(() -> Base64.getDecoder().decode(token));
        JsonNode continued = json(Map.of("Group", "pool", "NextToken", token));
        add("pool", reservation(3));
        Map<String, Object> page = service.list(REGION, ACCOUNT, continued);
        assertEquals(List.of(Map.of("ResourceArn", second, "ResourceType", ResourceGroupsService.RESOURCE_TYPE)),
                page.get("ResourceIdentifiers"));
        assertEquals(page, service.list(REGION, ACCOUNT, continued));
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "other", "NextToken", token))));
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "NextToken", token, "Filters",
                        List.of(Map.of("Name", "resource-type", "Values", List.of(ResourceGroupsService.RESOURCE_TYPE)))))));
        service.delete(REGION, ACCOUNT, json(Map.of("Group", "pool")));
        create("pool");
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT, continued));
    }

    @Test
    void paginationHasBoundedExpiryAndAllowsFreshTraversal() throws Exception {
        create("pool");
        add("pool", reservation(1), reservation(2));
        JsonNode request = json(Map.of("Group", "pool", "MaxResults", 1));
        List<String> tokens = new ArrayList<>();
        for (int index = 0; index <= ResourceGroupsService.MAX_PAGES; index++) {
            tokens.add((String) service.list(REGION, ACCOUNT, request).get("NextToken"));
        }
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "NextToken", tokens.getFirst()))));
        when(clock.millis()).thenReturn(ResourceGroupsService.PAGE_IDLE_MILLIS + 1001);
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "NextToken", tokens.getLast()))));
        assertNotNull(service.list(REGION, ACCOUNT, request).get("NextToken"));
    }

    @Test
    void tagQueryGroupKeepsItsQueryAndListsTheResourcesItsTagsMatch() throws Exception {
        String query = tagQuery("[{\"Key\":\"env\",\"Values\":[\"dev\",\"test\"]},{\"Key\":\"team\"}]");
        ResourceGroup group = createQueried("dev", query);
        assertEquals(Map.of("Type", "TAG_FILTERS_1_0", "Query", query), group.resourceQuery());
        assertEquals(List.of(), group.configuration());
        assertEquals(group, service.query(REGION, ACCOUNT, json(Map.of("Group", "dev"))));
        assertEquals(group, mapper.readValue(mapper.writeValueAsBytes(group), ResourceGroup.class));
        String queue = "arn:aws:sqs:eu-west-1:111122223333:dev-queue";
        String topic = "arn:aws:sns:eu-west-1:111122223333:test-topic";
        tagged.put(queue, Map.of("env", "dev", "team", "data"));
        tagged.put(topic, Map.of("env", "test", "team", "web"));
        tagged.put("arn:aws:sqs:eu-west-1:111122223333:prod-queue", Map.of("env", "prod", "team", "data"));
        tagged.put("arn:aws:sqs:eu-west-1:111122223333:untagged-team", Map.of("env", "dev"));
        Map<String, Object> listed = list("dev");
        assertEquals(List.of(Map.of("ResourceArn", queue), Map.of("ResourceArn", topic)),
                listed.get("ResourceIdentifiers"));
        assertEquals(List.of(Map.of("Identifier", Map.of("ResourceArn", queue)),
                Map.of("Identifier", Map.of("ResourceArn", topic))), listed.get("Resources"));
        Map<String, Object> first = service.list(REGION, ACCOUNT, json(Map.of("Group", "dev", "MaxResults", 1)));
        assertEquals(List.of(Map.of("ResourceArn", queue)), first.get("ResourceIdentifiers"));
        tagged.remove(queue);
        assertEquals(List.of(Map.of("ResourceArn", topic)), service.list(REGION, ACCOUNT,
                json(Map.of("Group", "dev", "NextToken", first.get("NextToken")))).get("ResourceIdentifiers"));
        assertEquals(List.of(Map.of("ResourceArn", topic)), list("dev").get("ResourceIdentifiers"));
    }

    @Test
    void aQueryWithoutTagFiltersOrResourceTypesReadsEveryTaggedResource() {
        createQueried("everything", "{}");
        tagged.put("arn:aws:sqs:eu-west-1:111122223333:queue", Map.of("env", "dev"));
        assertEquals(List.of(Map.of("ResourceArn", "arn:aws:sqs:eu-west-1:111122223333:queue")),
                list("everything").get("ResourceIdentifiers"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Type\":\"CLOUDFORMATION_STACK_1_0\",\"Query\":\"{}\"}",
            "{\"Type\":\"UNKNOWN_1_0\",\"Query\":\"{}\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"not json\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"[]\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"{\\\"ResourceTypeFilters\\\":[\\\"AWS::EC2::Instance\\\"]}\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"{\\\"ResourceTypeFilters\\\":\\\"AWS::AllSupported\\\"}\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"{\\\"TagFilters\\\":{}}\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"{\\\"TagFilters\\\":[{\\\"Values\\\":[\\\"dev\\\"]}]}\"}",
            "{\"Type\":\"TAG_FILTERS_1_0\",\"Query\":\"{\\\"TagFilters\\\":[{\\\"Key\\\":\\\"env\\\",\\\"Values\\\":[1]}]}\"}"
    })
    void unsupportedOrMalformedResourceQueriesRefuse(String resourceQuery) throws Exception {
        JsonNode request = mapper.readTree("{\"Name\":\"queried\",\"ResourceQuery\":" + resourceQuery + "}");
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> service.create(REGION, ACCOUNT, request)).getErrorCode());
        assertThrows(AwsException.class, () -> service.get(REGION, ACCOUNT, json(Map.of("Group", "queried"))));
    }

    @Test
    void queriedAndConfiguredGroupsKeepToTheirOwnOperations() throws Exception {
        create("pool");
        createQueried("dev", tagQuery("[{\"Key\":\"env\"}]"));
        JsonNode mixed = createRequest("mixed");
        ((ObjectNode) mixed).set("ResourceQuery", json(Map.of("Type", "TAG_FILTERS_1_0", "Query", "{}")));
        assertEquals("A resource group can contain either a Configuration or a ResourceQuery, but not both.",
                assertThrows(AwsException.class, () -> service.create(REGION, ACCOUNT, mixed)).getMessage());
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> service.query(REGION, ACCOUNT, json(Map.of("Group", "pool")))).getErrorCode());
        assertEquals("NotFoundException", assertThrows(AwsException.class,
                () -> service.query(REGION, ACCOUNT, json(Map.of("Group", "missing")))).getErrorCode());
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> add("dev", reservation(1))).getErrorCode());
        assertEquals("BadRequestException", assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "dev", "Filters", List.of(Map.of("Name", "resource-type",
                        "Values", List.of(ResourceGroupsService.RESOURCE_TYPE))))))).getErrorCode());
        verifyNoInteractions(ec2);
    }

    @Test
    void listGroupsReturnsTheCallersGroupsInNameOrderAndPagesThem() throws Exception {
        create("pool-b");
        createQueried("dev", "{}");
        create("pool-a");
        service.create("us-east-1", ACCOUNT, createRequest("other-region"));
        service.create(REGION, "444455556666", createRequest("other-account"));
        assertEquals(List.of("dev", "pool-a", "pool-b"), listedNames(Map.of(), null, null));
        ResourceGroupsService.GroupPage first = service.groups(REGION, ACCOUNT, json(Map.of()), "2", null);
        assertEquals(List.of("dev", "pool-a"), first.groups().stream().map(ResourceGroup::name).toList());
        assertTrue(first.nextToken().matches("[a-zA-Z0-9+/]*={0,2}"));
        service.delete(REGION, ACCOUNT, json(Map.of("Group", "pool-a")));
        ResourceGroupsService.GroupPage second = service.groups(REGION, ACCOUNT, json(Map.of()), "2",
                first.nextToken());
        assertEquals(List.of("pool-b"), second.groups().stream().map(ResourceGroup::name).toList());
        assertNull(second.nextToken());
        assertNull(service.groups(REGION, ACCOUNT, json(Map.of()), "2", null).nextToken());
    }

    @Test
    void listGroupsTokenIsBoundToTheFiltersItWasIssuedFor() throws Exception {
        create("pool-a");
        create("pool-b");
        createQueried("dev", "{}");
        Map<String, Object> filtered = Map.of("Filters", List.of(
                Map.of("Name", "configuration-type", "Values", List.of("AWS::EC2::CapacityReservationPool"))));
        ResourceGroupsService.GroupPage first = service.groups(REGION, ACCOUNT, json(filtered), "1", null);
        assertEquals(List.of("pool-a"), first.groups().stream().map(ResourceGroup::name).toList());
        assertEquals(List.of("pool-b"), listedNames(filtered, "1", first.nextToken()));
        for (Map<String, Object> other : List.<Map<String, Object>>of(Map.of(), Map.of("Filters", List.of(
                Map.of("Name", "resource-type", "Values", List.of("AWS::AllSupported")))))) {
            assertEquals("BadRequestException", assertThrows(AwsException.class,
                    () -> service.groups(REGION, ACCOUNT, json(other), "1", first.nextToken())).getErrorCode());
        }
        String unfiltered = service.groups(REGION, ACCOUNT, json(Map.of()), "1", null).nextToken();
        assertEquals(List.of("pool-a"), listedNames(Map.of("Filters", List.of()), "1", unfiltered));
    }

    @Test
    void listGroupsFiltersByQueryResourceTypeAndConfigurationType() throws Exception {
        create("pool");
        createQueried("dev", "{}");
        assertEquals(List.of("dev"), listedNames(Map.of("Filters", List.of(
                Map.of("Name", "resource-type", "Values", List.of("AWS::EC2::Instance", "AWS::AllSupported")))),
                null, null));
        assertEquals(List.of(), listedNames(Map.of("Filters", List.of(
                Map.of("Name", "resource-type", "Values", List.of("AWS::EC2::Instance")))), null, null));
        assertEquals(List.of("pool"), listedNames(Map.of("Filters", List.of(
                Map.of("Name", "configuration-type", "Values", List.of("AWS::EC2::CapacityReservationPool")))),
                null, null));
        assertEquals(List.of(), listedNames(Map.of("Filters", List.of(
                Map.of("Name", "configuration-type", "Values", List.of("AWS::EC2::CapacityReservationPool")),
                Map.of("Name", "resource-type", "Values", List.of("AWS::AllSupported")))), null, null));
        for (String name : List.of("owner", "display-name", "criticality")) {
            assertEquals(List.of(), listedNames(Map.of("Filters", List.of(
                    Map.of("Name", name, "Values", List.of("5")))), null, null));
        }
    }

    @ParameterizedTest
    @CsvSource({"0,", "51,", "abc,", "-1,", ",not base64!", ",bm90IGEgbmFtZQ=="})
    void listGroupsRefusesPageSizesAndTokensOutsideTheModel(String maxResults, String nextToken) {
        assertEquals("BadRequestException", assertThrows(AwsException.class,
                () -> service.groups(REGION, ACCOUNT, json(Map.of()), maxResults, nextToken)).getErrorCode());
    }

    @Test
    void listGroupsRefusesFiltersOutsideTheModel() {
        for (Map<String, Object> filter : List.<Map<String, Object>>of(
                Map.of("Name", "unknown", "Values", List.of("value")),
                Map.of("Name", "resource-type"),
                Map.of("Name", "resource-type", "Values", List.of()),
                Map.of("Values", List.of("AWS::AllSupported")))) {
            assertEquals("BadRequestException", assertThrows(AwsException.class, () -> service.groups(REGION, ACCOUNT,
                    json(Map.of("Filters", List.of(filter))), null, null)).getErrorCode());
        }
    }

    @Test
    void clearDropsGroupsAndTokens() throws Exception {
        create("pool");
        add("pool", reservation(1), reservation(2));
        String token = (String) service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "MaxResults", 1))).get("NextToken");
        service.clear();
        assertThrows(AwsException.class, () -> list("pool"));
        create("pool");
        assertThrows(AwsException.class, () -> service.list(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "NextToken", token))));
    }

    private void assertBadRequest(Executable call) {
        assertEquals("BadRequestException", assertThrows(AwsException.class, call).getErrorCode());
    }

    @Test
    void updateGroupReplacesTheDescriptionAndKeepsTheRest() throws Exception {
        ResourceGroup group = create("pool");
        ResourceGroup updated = service.update(REGION, ACCOUNT,
                json(Map.of("Group", group.arn(), "Description", "new text")));
        assertEquals(group.withDescription("new text"), updated);
        assertEquals(updated, service.get(REGION, ACCOUNT, json(Map.of("Group", "pool"))));
        assertEquals(updated, service.update(REGION, ACCOUNT, json(Map.of("GroupName", "pool"))));
        assertBadRequest(() -> service.update(REGION, ACCOUNT, json(Map.of("Group", "pool", "Criticality", 1))));
        assertBadRequest(() -> service.update(REGION, ACCOUNT, json(Map.of("Group", "pool", "Owner", "team"))));
        assertBadRequest(() -> service.update(REGION, ACCOUNT, json(Map.of("Group", "pool", "Description", "a,b"))));
        assertEquals("NotFoundException", assertThrows(AwsException.class, () -> service.update(REGION, ACCOUNT,
                json(Map.of("Group", "absent", "Description", "text")))).getErrorCode());
    }

    @Test
    void updateGroupQueryChangesTheMembers() throws Exception {
        tagged.put("arn:aws:s3:::one", Map.of("env", "dev"));
        tagged.put("arn:aws:s3:::two", Map.of("env", "prod"));
        tagged.put("arn:aws:s3:::three", Map.of("env", "dev"));
        createQueried("queried", tagQuery("[{\"Key\":\"env\",\"Values\":[\"dev\"]}]"));
        Object oldToken = service.list(REGION, ACCOUNT, json(Map.of("Group", "queried", "MaxResults", 1)))
                .get("NextToken");
        String query = tagQuery("[{\"Key\":\"env\",\"Values\":[\"prod\"]}]");
        Map<String, String> resourceQuery = Map.of("Type", "TAG_FILTERS_1_0", "Query", query);
        assertEquals(resourceQuery, service.updateQuery(REGION, ACCOUNT,
                json(Map.of("Group", "queried", "ResourceQuery", resourceQuery))).resourceQuery());
        assertEquals(List.of(Map.of("ResourceArn", "arn:aws:s3:::two")), list("queried").get("ResourceIdentifiers"));
        assertBadRequest(() -> service.list(REGION, ACCOUNT, json(Map.of("Group", "queried", "NextToken", oldToken))));
        assertBadRequest(() -> service.updateQuery(REGION, ACCOUNT, json(Map.of("Group", "queried",
                "ResourceQuery", Map.of("Type", "CLOUDFORMATION_STACK_1_0", "Query", "{}")))));
        create("pool");
        assertBadRequest(() -> service.updateQuery(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "ResourceQuery", resourceQuery))));
    }

    @Test
    void configurationIsReadAndPutOnAConfiguredGroupOnly() throws Exception {
        ResourceGroup group = create("pool");
        String reservation = reservation(1);
        add("pool", reservation);
        service.putConfiguration(REGION, ACCOUNT,
                json(Map.of("Group", group.arn(), "Configuration", mapper.readTree(CONFIGURATION))));
        ResourceGroup configured = service.configured(REGION, ACCOUNT, json(Map.of("Group", "pool")));
        assertEquals(group.configuration(), configured.configuration());
        assertEquals(List.of(reservation), configured.members());
        assertBadRequest(() -> service.putConfiguration(REGION, ACCOUNT, json(Map.of("Group", "pool",
                "Configuration", List.of(Map.of("Type", "AWS::EC2::HostManagement"))))));
        createQueried("queried", tagQuery("[]"));
        assertBadRequest(() -> service.configured(REGION, ACCOUNT, json(Map.of("Group", "queried"))));
        assertBadRequest(() -> service.putConfiguration(REGION, ACCOUNT,
                json(Map.of("Group", "queried", "Configuration", mapper.readTree(CONFIGURATION)))));
    }

    @Test
    void ungroupResourcesRemovesMembersAndReportsTheOthers() throws Exception {
        create("pool");
        String first = reservation(1);
        String second = reservation(2);
        add("pool", first, second);
        Map<String, Object> result = service.remove(REGION, ACCOUNT,
                json(Map.of("Group", "pool", "ResourceArns", List.of(first, first))));
        assertEquals(List.of(first), result.get("Succeeded"));
        assertEquals(List.of(), result.get("Failed"));
        assertEquals(List.of(second), service.get(REGION, ACCOUNT, json(Map.of("Group", "pool"))).members());
        result = service.remove(REGION, ACCOUNT, json(Map.of("Group", "pool", "ResourceArns", List.of(first))));
        assertEquals(List.of(), result.get("Succeeded"));
        assertEquals(first, ((Map<?, ?>) ((List<?>) result.get("Failed")).getFirst()).get("ResourceArn"));
        createQueried("queried", tagQuery("[]"));
        assertBadRequest(() -> service.remove(REGION, ACCOUNT,
                json(Map.of("Group", "queried", "ResourceArns", List.of(first)))));
    }

    @Test
    void searchPagesThroughTheResourcesTheQueryMatches() {
        for (int i = 0; i < 3; i++) {
            tagged.put("arn:aws:s3:::bucket-" + i, Map.of("env", "dev"));
        }
        tagged.put("arn:aws:s3:::other", Map.of("env", "prod"));
        Map<String, Object> request = new HashMap<>(Map.of("MaxResults", 2, "ResourceQuery", Map.of(
                "Type", "TAG_FILTERS_1_0", "Query", tagQuery("[{\"Key\":\"env\",\"Values\":[\"dev\"]}]"))));
        Map<String, Object> page = service.search(REGION, ACCOUNT, json(request));
        assertEquals(List.of(Map.of("ResourceArn", "arn:aws:s3:::bucket-0"),
                Map.of("ResourceArn", "arn:aws:s3:::bucket-1")), page.get("ResourceIdentifiers"));
        assertEquals(List.of(), page.get("QueryErrors"));
        request.put("NextToken", page.get("NextToken"));
        assertBadRequest(() -> service.search(REGION, "444455556666", json(request)));
        assertBadRequest(() -> service.search("us-east-1", ACCOUNT, json(request)));
        Map<String, Object> last = service.search(REGION, ACCOUNT, json(request));
        assertEquals(List.of(Map.of("ResourceArn", "arn:aws:s3:::bucket-2")), last.get("ResourceIdentifiers"));
        assertFalse(last.containsKey("NextToken"));
        request.put("ResourceQuery", Map.of("Type", "TAG_FILTERS_1_0", "Query", tagQuery("[]")));
        assertBadRequest(() -> service.search(REGION, ACCOUNT, json(request)));
    }

    @Test
    void tagsAreMergedRemovedAndLimited() throws Exception {
        String arn = create("pool").arn();
        assertEquals(Map.of("purpose", "changed", "env", "dev"), service.tag(REGION, ACCOUNT,
                json(Map.of("Arn", arn, "Tags", Map.of("purpose", "changed", "env", "dev")))));
        assertEquals(List.of("purpose", "absent"), service.untag(REGION, ACCOUNT,
                json(Map.of("Arn", arn, "Keys", List.of("purpose", "absent")))));
        assertEquals(Map.of("env", "dev"), service.groupTags(REGION, ACCOUNT, json(Map.of("Arn", arn))));
        Map<String, String> fifty = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            fifty.put("key" + i, "");
        }
        assertBadRequest(() -> service.tag(REGION, ACCOUNT, json(Map.of("Arn", arn, "Tags", fifty))));
        assertEquals(Map.of("env", "dev"), service.groupTags(REGION, ACCOUNT, json(Map.of("Arn", arn))));
        assertBadRequest(() -> service.groupTags(REGION, ACCOUNT, json(Map.of("Arn", "pool"))));
        assertEquals("NotFoundException", assertThrows(AwsException.class, () -> service.groupTags(REGION, ACCOUNT,
                json(Map.of("Arn", arn + "-absent")))).getErrorCode());
    }

    @Test
    void lifecycleEventsStayOff() {
        assertDoesNotThrow(() -> service.updateAccountSettings(
                json(Map.of("GroupLifecycleEventsDesiredStatus", "INACTIVE"))));
        assertBadRequest(() -> service.updateAccountSettings(
                json(Map.of("GroupLifecycleEventsDesiredStatus", "ACTIVE"))));
    }
}

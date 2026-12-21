package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.testing.MutableClock;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DynamoDbTimeToLiveTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String NO_TABLE_NAME = "The parameter 'TableName' is required but was not present in the request";
    private static final String NOT_FOUND = "Requested resource not found: Table: Absent not found";
    private static final String INTERVAL = "Time to live has been modified multiple times within a fixed interval";
    private static final String GRIN = new String(Character.toChars(0x1F600));

    private NativeDynamoDbJsonHandler handler;
    private MutableClock clock;
    private DynamoDbService service;

    @BeforeEach
    void setUp() {
        clock = new MutableClock();
        InMemoryStorage<String, TableDefinition> tableStore = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(MAPPER, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, clock);
        service = new DynamoDbService(tableStore, null, null, null, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver(REGION, ACCOUNT), streams, null, null, MAPPER, 0, 0, 0, clock);
        handler = new NativeDynamoDbJsonHandler(service, streams, null, MAPPER);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
    }

    private static String spec(boolean enabled, String name) {
        return "{\"Enabled\":" + enabled + ",\"AttributeName\":" + MAPPER.writeValueAsString(name) + "}";
    }

    private static String update(String table, String specJson) {
        return "{\"TableName\":\"" + table + "\",\"TimeToLiveSpecification\":" + specJson + "}";
    }

    private JsonNode call(String operation, String json) throws Exception {
        Response response = handler.handle(operation, MAPPER.readTree(json), REGION);
        assertEquals(200, response.getStatus());
        return MAPPER.convertValue(response.getEntity(), JsonNode.class);
    }

    private AwsException failure(String operation, String json) {
        return assertThrows(AwsException.class, () -> handler.handle(operation, MAPPER.readTree(json), REGION));
    }

    private void assertRefused(String json, String message) throws Exception {
        AwsException e = failure("UpdateTimeToLive", json);
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(message, e.getMessage());
    }

    private void setTtl(boolean enabled, String name) throws Exception {
        call("UpdateTimeToLive", update("Users", spec(enabled, name)));
    }

    private void assertDescribes(String status, String attributeName) throws Exception {
        JsonNode description = call("DescribeTimeToLive", "{\"TableName\":\"Users\"}").path("TimeToLiveDescription");
        assertEquals(status, description.path("TimeToLiveStatus").asString());
        assertEquals(attributeName, description.path("AttributeName").asString(null));
    }

    private static String notNull(String path) {
        return "Value null at '" + path + "' failed to satisfy constraint: Member must not be null";
    }

    private static String one(String violation) {
        return "1 validation error detected: " + violation;
    }

    private static String shortName(String value) {
        return "Value '" + value + "' at 'timeToLiveSpecification.attributeName' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1";
    }

    private static String longName(String value) {
        return "Value '" + value + "' at 'timeToLiveSpecification.attributeName' failed to satisfy constraint: "
                + "Member must have length less than or equal to 255";
    }

    @ParameterizedTest
    @MethodSource("refusedRequests")
    void updateTimeToLive_refusedRequest_namesEveryViolation(String json, String message) throws Exception {
        assertRefused(json, message);
    }

    static Stream<Arguments> refusedRequests() {
        String spec = "\"TimeToLiveSpecification\":";
        String absent = "{\"TableName\":\"Absent\",";
        String enabledNull = notNull("timeToLiveSpecification.enabled");
        String nameNull = notNull("timeToLiveSpecification.attributeName");
        String a256 = "a".repeat(256);
        String grin256 = GRIN.repeat(256);
        return Stream.of(
                Arguments.of("{}", NO_TABLE_NAME),
                Arguments.of("{" + spec + spec(true, "ttl") + "}", NO_TABLE_NAME),
                Arguments.of("{\"TableName\":null," + spec + spec(true, "ttl") + "}", NO_TABLE_NAME),
                Arguments.of("{\"TableName\":\"ab\"," + spec + "{}}",
                        one("Value 'ab' at 'tableName' failed to satisfy constraint: "
                                + "Member must have length greater than or equal to 3")),
                Arguments.of("{\"TableName\":\"Absent\"}", one(notNull("timeToLiveSpecification"))),
                Arguments.of(absent + spec + "null}", one(notNull("timeToLiveSpecification"))),
                Arguments.of(absent + spec + "{\"AttributeName\":\"ttl\"}}", one(enabledNull)),
                Arguments.of(absent + spec + "{\"Enabled\":null,\"AttributeName\":\"ttl\"}}", one(enabledNull)),
                Arguments.of(absent + spec + "{\"Enabled\":true}}", one(nameNull)),
                Arguments.of(absent + spec + "{\"Enabled\":true,\"AttributeName\":null}}", one(nameNull)),
                Arguments.of(absent + spec + spec(true, "") + "}", one(shortName(""))),
                Arguments.of(absent + spec + spec(false, "") + "}", one(shortName(""))),
                Arguments.of(absent + spec + spec(true, a256) + "}", one(longName(a256))),
                Arguments.of(absent + spec + spec(true, grin256) + "}", one(longName(grin256))),
                Arguments.of(absent + spec + "{}}",
                        "2 validation errors detected: " + nameNull + "; " + enabledNull),
                Arguments.of(absent + spec + "{\"AttributeName\":\"" + a256 + "\"}}",
                        "2 validation errors detected: " + longName(a256) + "; " + enabledNull));
    }

    @Test
    void updateTimeToLive_absentTable_isNotFound() throws Exception {
        AwsException e = failure("UpdateTimeToLive", update("Absent", spec(true, "ttl")));
        assertEquals("ResourceNotFoundException", e.getErrorCode());
        assertEquals(NOT_FOUND, e.getMessage());
    }

    @Test
    void updateTimeToLive_longestName_isAccepted() throws Exception {
        String name = GRIN.repeat(255);
        setTtl(true, name);
        assertDescribes("ENABLED", name);
    }

    @Test
    void updateTimeToLive_disableWhileOff_isRefused() throws Exception {
        assertRefused(update("Users", spec(false, "ttl")), "TimeToLive is already disabled");
        assertRefused(update("Users", spec(false, "other")), "TimeToLive is already disabled");
        assertDescribes("DISABLED", null);
    }

    @Test
    void updateTimeToLive_whileOn_refusesEverythingButDisablingTheSameName() throws Exception {
        setTtl(true, "ttl");
        String different = "TimeToLive is active on a different AttributeName: current AttributeName is ttl";
        assertRefused(update("Users", spec(true, "ttl")), "TimeToLive is already enabled");
        assertRefused(update("Users", spec(true, "TTL")), different);
        assertRefused(update("Users", spec(true, "expiresAt")), different);
        assertRefused(update("Users", spec(false, "expiresAt")), different);
        assertDescribes("ENABLED", "ttl");
    }

    @Test
    void updateTimeToLive_disableThenEnableAnotherName_isAccepted() throws Exception {
        setTtl(true, "ttl");
        setTtl(false, "ttl");
        assertDescribes("DISABLED", null);
        setTtl(true, "expiresAt");
        assertDescribes("ENABLED", "expiresAt");
    }

    @Test
    void updateTimeToLive_withinChangeInterval_refusesTheNextChange() throws Exception {
        service.useTtlChangeInterval(Duration.ofHours(1).toMillis());
        setTtl(true, "ttl");
        assertRefused(update("Users", spec(false, "ttl")), INTERVAL);
        assertDescribes("ENABLED", "ttl");
        clock.advance(Duration.ofMinutes(59));
        assertRefused(update("Users", spec(false, "ttl")), INTERVAL);
        clock.advance(Duration.ofMinutes(1));
        setTtl(false, "ttl");
        assertDescribes("DISABLED", null);
        assertRefused(update("Users", spec(true, "ttl")), INTERVAL);
        clock.advance(Duration.ofHours(1));
        setTtl(true, "expiresAt");
        assertDescribes("ENABLED", "expiresAt");
    }

    @Test
    void updateTimeToLive_withinChangeInterval_stateRefusalsComeFirst() throws Exception {
        service.useTtlChangeInterval(Duration.ofHours(1).toMillis());
        setTtl(true, "ttl");
        clock.advance(Duration.ofMinutes(30));
        String different = "TimeToLive is active on a different AttributeName: current AttributeName is ttl";
        assertRefused(update("Users", spec(true, "ttl")), "TimeToLive is already enabled");
        assertRefused(update("Users", spec(true, "expiresAt")), different);
        assertRefused(update("Users", spec(false, "expiresAt")), different);
        clock.advance(Duration.ofMinutes(30));
        setTtl(false, "ttl");
        assertRefused(update("Users", spec(false, "ttl")), "TimeToLive is already disabled");
    }

    @Test
    void constructor_readsTheTtlChangeIntervalFromConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().dynamodb().ttlChangeIntervalMs()).thenReturn(Duration.ofHours(1).toMillis());
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any(TypeReference.class)))
                .thenAnswer(invocation -> new AccountAwareStorageBackend<>(new InMemoryStorage<>(), null, ACCOUNT));

        DynamoDbService configured = new DynamoDbService(storageFactory, new RegionResolver(REGION, ACCOUNT),
                null, null, null, MAPPER, config);
        configured.createTable("Tbl", List.of(new KeySchemaElement("pk", "HASH")),
                List.of(new AttributeDefinition("pk", "S")), 5L, 5L, REGION);
        configured.updateTimeToLive("Tbl", "ttl", true, REGION);

        AwsException e = assertThrows(AwsException.class, () -> configured.updateTimeToLive("Tbl", "ttl", false, REGION));
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(INTERVAL, e.getMessage());
    }

    @Test
    void describeTimeToLive_withoutTableName_isRefused() throws Exception {
        AwsException e = failure("DescribeTimeToLive", "{}");
        assertEquals("ValidationException", e.getErrorCode());
        assertEquals(NO_TABLE_NAME, e.getMessage());
    }
}

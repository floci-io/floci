package io.floci.aws.services.dynamodb;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.StorageFactories;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;

import static io.floci.aws.services.dynamodb.DynamoDbResourcePolicyFixture.policyOn;
import static io.floci.aws.services.dynamodb.DynamoDbResourcePolicyFixture.request;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A table's resource policy keeps each role or user it names by unique id: once one is deleted the policy is shown and
 * decided as that id, still after one is created again under its name, as the IAM User Guide says "the principal ID
 * appears in resource-based policies because AWS can no longer map it back to a valid ARN".
 */
class DynamoDbPolicyPrincipalsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String TABLE_ARN = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/Users";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/reader";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    @TempDir
    Path dir;

    @Test
    void aTablePolicyKeepsItsPrincipalsByUniqueId() throws Exception {
        EmulatorConfig config = StorageFactories.config(dir.resolve("iam"), ACCOUNT);
        RegionResolver regionResolver = new RegionResolver(REGION, ACCOUNT);
        IamService iam = new IamService(StorageFactories.open(config, "memory"), config, regionResolver,
                Clock.systemUTC());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        InMemoryStorage<String, TableDefinition> tableStore = new InMemoryStorage<>();
        DynamoDbStreamService streams = new DynamoDbStreamService(mapper, tableStore,
                DynamoDbStreamService.Settings.DEFAULTS, new MutableClock());
        DynamoDbService service = new DynamoDbService(tableStore, null, regionResolver, streams, null);
        service.useIamService(iam);
        NativeDynamoDbJsonHandler handler = new NativeDynamoDbJsonHandler(service, streams, null, mapper);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
        String roleId = iam.createRole("reader", "/", EMPTY_TRUST, null, 3600, null).getRoleId();
        String policy = policyOn(TABLE_ARN, "\"" + ROLE + "\"", "\"dynamodb:GetItem\"", null);
        String first = call(handler, mapper, "PutResourcePolicy", policy).get("RevisionId").asString();

        assertTrue(stored(handler, mapper).contains(ROLE));

        iam.deleteRole("reader");
        iam.createRole("reader", "/", EMPTY_TRUST, null, 3600, null);
        assertTrue(stored(handler, mapper).contains(roleId));
        assertFalse(stored(handler, mapper).contains(ROLE));
        assertTrue(service.storedResourcePolicy(TABLE_ARN).orElseThrow().contains(roleId));

        String again = call(handler, mapper, "PutResourcePolicy", policy).get("RevisionId").asString();
        assertNotEquals(first, again);
        assertTrue(stored(handler, mapper).contains(ROLE));
    }

    private static String stored(NativeDynamoDbJsonHandler handler, ObjectMapper mapper) throws Exception {
        return call(handler, mapper, "GetResourcePolicy", null).get("Policy").asString();
    }

    private static JsonNode call(NativeDynamoDbJsonHandler handler, ObjectMapper mapper, String operation,
                                 String policy) throws Exception {
        Response response = handler.handle(operation, request(TABLE_ARN, policy, null), REGION);
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }
}

package io.floci.aws.services.elasticache;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.elasticache.model.AuthMode;
import io.floci.aws.services.elasticache.model.ReplicationGroup;
import io.floci.aws.services.elasticache.proxy.ElastiCacheAuthProxy;
import io.floci.aws.services.elasticache.proxy.SigV4Validator;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * Which AUTH tokens a replication group takes after {@code ModifyReplicationGroup} has changed them, asked of what the
 * group's proxy asks for each client (https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/auth.html).
 */
class ElastiCacheAuthTokenTest {

    private static final String FIRST = "first-token-0123456789";
    private static final String SECOND = "second-token-0123456789";
    private static final String THIRD = "third-token-0123456789";

    private final ElastiCacheServiceFixture fixture = new ElastiCacheServiceFixture();
    private final ElastiCacheQueryHandler handler = new ElastiCacheQueryHandler(mock(SigV4Validator.class),
            fixture.service, mock(ElastiCacheMemcachedService.class), new RegionResolver("us-east-1", "000000000000"),
            mock(ElastiCacheServerlessQueryHandler.class));

    // Catches: a ROTATE or SET that is answered like one done while the group still takes the former token alone.
    @Test
    void aRotatedTokenIsTakenBesideTheOneBeforeItAndASetOneAlone() {
        ElastiCacheAuthProxy.PasswordValidator group = create("AuthToken", FIRST);
        requireTokens(group, List.of(FIRST), List.of(SECOND, THIRD));

        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));
        requireTokens(group, List.of(FIRST, SECOND), List.of(THIRD));

        // ROTATE is the default, and leaves the two newest.
        done(modify("AuthToken", THIRD));
        requireTokens(group, List.of(SECOND, THIRD), List.of(FIRST));
        done(modify("AuthToken", THIRD));
        requireTokens(group, List.of(SECOND, THIRD), List.of(FIRST));

        done(modify("AuthToken", THIRD, "AuthTokenUpdateStrategy", "SET"));
        requireTokens(group, List.of(THIRD), List.of(FIRST, SECOND));
        assertEquals(AuthMode.PASSWORD, group.authMode());
    }

    // Catches: a group that stays open to everybody after the SET that AWS requires the token from.
    @Test
    void aGroupWithoutATokenStaysOpenAfterARotateAndAsksForTheTokenAfterASet() {
        ElastiCacheAuthProxy.PasswordValidator group = create("TransitEncryptionEnabled", "true");
        assertEquals(AuthMode.NO_AUTH, group.authMode());

        assertTrue(done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "ROTATE"))
                .contains("<AuthTokenEnabled>true</AuthTokenEnabled>"));
        assertEquals(AuthMode.NO_AUTH, group.authMode());

        assertTrue(done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "SET"))
                .contains("<AuthTokenEnabled>true</AuthTokenEnabled>"));
        assertEquals(AuthMode.PASSWORD, group.authMode());
        requireTokens(group, List.of(FIRST), List.of(SECOND));
    }

    @Test
    void aGroupThatLeavesItsUserGroupsForATokenIsOpenUntilTheSet() {
        user("DefaultPassword-0123456789");
        ElastiCacheAuthProxy.PasswordValidator group = create("TransitEncryptionEnabled", "true",
                "UserGroupIds.member.1", "app");
        assertTrue(group.hasMembers());

        done(modify("RemoveUserGroups", "true", "AuthToken", FIRST, "AuthTokenUpdateStrategy", "ROTATE"));
        assertFalse(group.hasMembers());
        assertEquals(AuthMode.NO_AUTH, group.authMode());

        done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "SET"));
        assertEquals(AuthMode.PASSWORD, group.authMode());
        requireTokens(group, List.of(FIRST), List.of(SECOND));
    }

    // Catches: a token answered as changed while the group asks its user groups, which counts once they are gone.
    @ParameterizedTest
    @ValueSource(strings = {"ROTATE", "SET"})
    void aGroupWithAUserGroupRefusesAToken(String strategy) {
        user("DefaultPassword-0123456789");
        ElastiCacheAuthProxy.PasswordValidator group = create("AuthToken", FIRST);
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));

        refused("InvalidParameterCombination", modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", strategy,
                "UserGroupIdsToAdd.member.1", "app"));
        assertFalse(group.hasMembers());
        requireTokens(group, List.of(FIRST, SECOND), List.of());

        done(modify("UserGroupIdsToAdd.member.1", "app"));
        refused("InvalidParameterCombination", modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", strategy));
        done(modify("RemoveUserGroups", "true"));
        requireTokens(group, List.of(FIRST, SECOND), List.of());
    }

    // Catches: an optional token that a group asks for without a SET, once it had a user group in between.
    @Test
    void anOptionalTokenStaysOptionalWhenAUserGroupComesAndGoes() {
        user("DefaultPassword-0123456789");
        ElastiCacheAuthProxy.PasswordValidator group = create("TransitEncryptionEnabled", "true");
        done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "ROTATE"));

        done(modify("UserGroupIdsToAdd.member.1", "app"));
        done(modify("RemoveUserGroups", "true"));
        assertEquals(AuthMode.NO_AUTH, group.authMode());

        done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "SET"));
        assertEquals(AuthMode.PASSWORD, group.authMode());
        requireTokens(group, List.of(FIRST), List.of(SECOND));
    }

    // Catches: the token before a ROTATE that survives the move to user groups and is taken once they are gone.
    @Test
    void aDeleteTakesBothTokensAway() {
        user("DefaultPassword-0123456789");
        ElastiCacheAuthProxy.PasswordValidator group = create("AuthToken", FIRST);
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));

        done(modify("AuthTokenUpdateStrategy", "DELETE", "UserGroupIdsToAdd.member.1", "app"));
        done(modify("RemoveUserGroups", "true"));

        requireTokens(group, List.of(), List.of(FIRST, SECOND));
        assertEquals(AuthMode.NO_AUTH, group.authMode());
    }

    @ParameterizedTest
    @CsvSource(quoteCharacter = '`', nullValues = "-", value = {
            // SET is "allowed only after ROTATE".
            "InvalidParameterCombination, second-token-0123456789, SET",
            "InvalidParameterCombination, -, ROTATE",
            "InvalidParameterCombination, -, SET",
            "InvalidParameterValue, second-token-0123456789, REPLACE",
            "InvalidParameterValue, fifteen-letters, ROTATE",
            "InvalidParameterValue, second-token/0123456789, ROTATE",
            "InvalidParameterValue, second-token\"0123456789, ROTATE",
            "InvalidParameterValue, second-token@0123456789, ROTATE",
            "InvalidParameterValue, second-token%0123456789, ROTATE"})
    void aRefusedChangeLeavesTheTokenAsItWas(String error, String token, String strategy) {
        ElastiCacheAuthProxy.PasswordValidator group = create("AuthToken", FIRST);

        MultivaluedMap<String, String> request = group();
        if (token != null) {
            request.add("AuthToken", token);
        }
        request.add("AuthTokenUpdateStrategy", strategy);
        refused(error, handler.handle("ModifyReplicationGroup", request, "us-east-1"));

        requireTokens(group, List.of(FIRST), List.of(SECOND));
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));
        requireTokens(group, List.of(FIRST, SECOND), List.of());
    }

    // Catches: a mistyped token that a SET makes the only one, so that no client gets in any more. The token of a SET is
    // the "same value as the last AUTH token".
    @Test
    void aSetTakesTheTokenOfTheLastRotateAlone() {
        ElastiCacheAuthProxy.PasswordValidator group = create("AuthToken", FIRST);
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));

        for (String other : List.of(FIRST, THIRD)) {
            refused("InvalidParameterValue", modify("AuthToken", other, "AuthTokenUpdateStrategy", "SET"));
            requireTokens(group, List.of(FIRST, SECOND), List.of(THIRD));
        }

        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "SET"));
        requireTokens(group, List.of(SECOND), List.of(FIRST, THIRD));
    }

    @Test
    void aSetTakesTheOptionalTokenAlone() {
        ElastiCacheAuthProxy.PasswordValidator group = create("TransitEncryptionEnabled", "true");
        done(modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "ROTATE"));

        refused("InvalidParameterValue", modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "SET"));

        assertEquals(AuthMode.NO_AUTH, group.authMode());
        requireTokens(group, List.of(FIRST), List.of(SECOND));
    }

    // "ElastiCache must also have encryption in transit enabled and transit encryption mode required."
    @ParameterizedTest
    @ValueSource(strings = {"unencrypted", "preferred", "redis 5.0.5"})
    void aGroupThatCannotHaveATokenRefusesOne(String kind) {
        ElastiCacheAuthProxy.PasswordValidator group = switch (kind) {
            case "unencrypted" -> create();
            case "preferred" -> create("TransitEncryptionEnabled", "true", "TransitEncryptionMode", "preferred");
            default -> create("TransitEncryptionEnabled", "true", "Engine", "redis", "EngineVersion", "5.0.5");
        };

        refused("InvalidParameterCombination", modify("AuthToken", FIRST, "AuthTokenUpdateStrategy", "ROTATE"));

        requireTokens(group, List.of(), List.of(FIRST));
    }

    // Catches: a client that waits for the end of a rotation, or for its start, and reads neither.
    @ParameterizedTest
    @ValueSource(strings = {"AuthToken", "TransitEncryptionEnabled"})
    void aRotationIsPendingUntilItsSet(String before) {
        create(before, "AuthToken".equals(before) ? FIRST : "true");
        assertFalse(described().contains("PendingModifiedValues"));

        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));
        assertTrue(described().contains("<PendingModifiedValues><AuthTokenStatus>ROTATING</AuthTokenStatus>"
                + "</PendingModifiedValues>"));

        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "SET"));
        assertFalse(described().contains("PendingModifiedValues"));
    }

    // Catches: a client that reads the rotation from the member cluster it asks about.
    @Test
    void aMemberClusterTellsOfTheRotation() {
        create("AuthToken", FIRST);
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));
        assertTrue(memberDescribed().contains("<AuthTokenStatus>ROTATING</AuthTokenStatus>"));

        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "SET"));
        assertFalse(memberDescribed().contains("PendingModifiedValues"));
    }

    // Catches: a group without a token that says it has one, and that it is rotating.
    @Test
    void aBlankTokenIsNone() {
        create("AuthToken", "", "TransitEncryptionEnabled", "true");

        assertTrue(described().contains("<AuthTokenEnabled>false</AuthTokenEnabled>"));
        assertFalse(described().contains("PendingModifiedValues"));
        ReplicationGroup stored = JacksonConfig.jsonMapper().readValue("{\"authToken\":\"\"}", ReplicationGroup.class);
        assertFalse(stored.rotatesAuthToken());
        assertFalse(stored.takesAuthToken(""));
    }

    @Test
    void anInvalidTokenIsAnsweredAsOnAws() {
        create("AuthToken", FIRST);

        String body = refused("InvalidParameterValue", modify("AuthToken", "Aa1@34567890ABCD"));

        assertTrue(body.contains("<Message>Invalid AuthToken provided.</Message>"), body);
    }

    @Test
    void bothTokensAreStored() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        create("AuthToken", FIRST);
        done(modify("AuthToken", SECOND, "AuthTokenUpdateStrategy", "ROTATE"));

        ReplicationGroup restored = mapper.readValue(
                mapper.writeValueAsBytes(fixture.service.getReplicationGroup("sessions")), ReplicationGroup.class);

        assertTrue(restored.takesAuthToken(FIRST));
        assertTrue(restored.takesAuthToken(SECOND));
        assertFalse(mapper.readValue("{}", ReplicationGroup.class).takesAuthToken(FIRST));
    }

    /** Creates the group {@code sessions} and returns what its proxy asks. */
    private ElastiCacheAuthProxy.PasswordValidator create(String... parameters) {
        MultivaluedMap<String, String> request = group(parameters);
        request.add("ReplicationGroupDescription", "sessions");
        done(handler.handle("CreateReplicationGroup", request, "us-east-1"));
        ArgumentCaptor<ElastiCacheAuthProxy.PasswordValidator> asked =
                ArgumentCaptor.forClass(ElastiCacheAuthProxy.PasswordValidator.class);
        verify(fixture.proxyManager)
                .startProxy(eq("sessions"), any(), anyInt(), anyString(), anyInt(), asked.capture());
        return asked.getValue();
    }

    private Response modify(String... parameters) {
        return handler.handle("ModifyReplicationGroup", group(parameters), "us-east-1");
    }

    private String described() {
        return done(handler.handle("DescribeReplicationGroups", group(), "us-east-1"));
    }

    /** What the group's first member cluster answers. */
    private String memberDescribed() {
        return done(handler.handle("DescribeCacheClusters", parameters("CacheClusterId", "sessions-001"), "us-east-1"));
    }

    /** The user group {@code app} with a {@code default} user of the password. */
    private void user(String password) {
        done(handler.handle("CreateUser", parameters("UserId", "app-default", "UserName", "default", "Engine", "redis",
                "AccessString", "on ~* +@all", "Passwords.member.1", password), "us-east-1"));
        done(handler.handle("CreateUserGroup", parameters("UserGroupId", "app", "Engine", "redis",
                "UserIds.member.1", "app-default"), "us-east-1"));
    }

    private static MultivaluedMap<String, String> group(String... parameters) {
        MultivaluedMap<String, String> request = parameters(parameters);
        request.add("ReplicationGroupId", "sessions");
        return request;
    }

    private static MultivaluedMap<String, String> parameters(String... parameters) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        for (int i = 0; i < parameters.length; i += 2) {
            request.add(parameters[i], parameters[i + 1]);
        }
        return request;
    }

    private static String done(Response response) {
        String body = (String) response.getEntity();
        assertEquals(200, response.getStatus(), body);
        return body;
    }

    private static String refused(String error, Response response) {
        String body = (String) response.getEntity();
        assertEquals(400, response.getStatus(), body);
        assertTrue(body.contains("<Code>" + error + "</Code>"), body);
        return body;
    }

    private static void requireTokens(ElastiCacheAuthProxy.PasswordValidator group, List<String> taken,
                                      List<String> refused) {
        for (String token : taken) {
            assertTrue(group.validatePassword(null, token), token);
        }
        for (String token : refused) {
            assertFalse(group.validatePassword(null, token), token);
        }
    }
}

package io.floci.aws.services.quicksight;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class QuickSightServiceTest {

    /** What the Amazon Quick Sight developer guide's UpdateDashboardPermissions grants a user on a dashboard. */
    private static final List<String> VIEWER_ACTIONS = List.of("quicksight:DescribeDashboard",
            "quicksight:QueryDashboard", "quicksight:ListDashboardVersions");
    private static final String ACCOUNT = "000000000000";
    private static final Instant START = Instant.parse("2026-01-01T00:00:00Z");
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final Clock clock = mock(Clock.class);
    private QuickSightService service;
    private String principal;

    @BeforeEach
    void setUp() throws Exception {
        when(clock.instant()).thenReturn(START);
        service = new QuickSightService(mapper, new RegionResolver("eu-west-2", ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                "https://localhost:3443", clock);
        principal = service.registerUser(ACCOUNT, "default", mapper.readTree("""
                {"UserName":"reader","Email":"reader@example.com","UserRole":"READER","IdentityType":"QUICKSIGHT"}
                """)).path("User").path("Arn").asString();
        ObjectNode dashboard = mapper.createObjectNode().put("Name", "One");
        dashboard.putObject("Definition");
        dashboard.putArray("Permissions").addObject().put("Principal", principal)
                .set("Actions", mapper.valueToTree(VIEWER_ACTIONS));
        service.create(ACCOUNT, "dashboard", "one", dashboard);
    }

    @Test
    void embedUrlExpiresAtTheFiveMinuteRedemptionDeadline() {
        String token = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        when(clock.instant()).thenReturn(START.plusSeconds(300));
        AwsException error = assertThrows(AwsException.class,
                () -> service.redeem(token, token, "one", "https://localhost:3443", null));
        assertEquals(403, error.getHttpStatus());
    }

    @Test
    void redemptionRejectsADashboardThatWasReplacedWithoutSharing() throws Exception {
        String token = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        service.delete(ACCOUNT, "dashboard", "one");
        service.create(ACCOUNT, "dashboard", "one", mapper.readTree("{\"Name\":\"Private replacement\",\"Definition\":{}}"));
        AwsException error = assertThrows(AwsException.class,
                () -> service.redeem(token, token, "one", "https://localhost:3443", null));
        assertEquals(403, error.getHttpStatus());
    }

    @Test
    void searchRejectsAnUnregisteredUser() {
        ObjectNode request = mapper.createObjectNode();
        request.putArray("Filters").addObject().put("Name", "QUICKSIGHT_USER")
                .put("Operator", "StringEquals").put("Value", principal + "-missing");
        AwsException error = assertThrows(AwsException.class, () -> service.searchDashboards(ACCOUNT, request));
        assertEquals("ResourceNotFoundException", error.getErrorCode());
    }

    @Test
    void responseBodiesOmitTheStatusAwsSendsInTheHttpLine() throws Exception {
        assertEquals(List.of("Arn", "CreationStatus", "DashboardId", "RequestId", "VersionArn"),
                members(service.create(ACCOUNT, "dashboard", "two", mapper.readTree("{\"Name\":\"Two\",\"Definition\":{}}"))));
        assertEquals(List.of("Dashboard", "RequestId"), members(service.describe(ACCOUNT, "dashboard", "two")));
        assertEquals(List.of("Arn", "DataSetId", "RequestId"), members(service.create(ACCOUNT, "dataset", "data", mapper.readTree("""
                {"Name":"Data","ImportMode":"SPICE","PhysicalTableMap":{"table":{"S3Source":{
                  "DataSourceArn":"arn:aws:quicksight:eu-west-2:000000000000:datasource/s3"}}}}"""))));
        assertEquals(List.of("DataSet", "RequestId"), members(service.describe(ACCOUNT, "dataset", "data")));
        assertEquals(List.of("Arn", "IngestionId", "IngestionStatus", "RequestId"),
                members(service.createIngestion(ACCOUNT, "data", "one", mapper.createObjectNode())));
        assertEquals(List.of("Ingestion", "RequestId"), members(service.describeIngestion(ACCOUNT, "data", "one")));
        assertEquals(List.of("Ingestions", "RequestId"), members(service.listIngestions(ACCOUNT, "data", 100, null)));
        assertEquals(List.of("Arn", "CreationStatus", "DataSourceId", "RequestId"),
                members(service.create(ACCOUNT, "datasource", "source", mapper.readTree("{\"Name\":\"Source\",\"Type\":\"S3\"}"))));
        assertEquals(List.of("DataSource", "RequestId"), members(service.describe(ACCOUNT, "datasource", "source")));
        assertEquals(List.of("RequestId", "User"), members(service.describeUser(ACCOUNT, "default", "reader")));
        assertEquals(List.of("RequestId", "UserList"), members(service.listUsers(ACCOUNT, "default", 100, null)));
        ObjectNode search = mapper.createObjectNode();
        search.putArray("Filters").addObject().put("Name", "QUICKSIGHT_USER")
                .put("Operator", "StringEquals").put("Value", principal);
        assertEquals(List.of("DashboardSummaryList", "RequestId"), members(service.searchDashboards(ACCOUNT, search)));
        assertEquals(List.of("EmbedUrl", "RequestId"), members(service.generateEmbedUrl(ACCOUNT, embedRequest())));
        assertEquals(List.of("Group", "RequestId"), members(service.createGroup(ACCOUNT, "default", group("ops", "Operations"))));
        assertEquals(List.of("Group", "RequestId"), members(service.describeGroup(ACCOUNT, "default", "ops")));
        assertEquals(List.of("GroupList", "RequestId"), members(service.listGroups(ACCOUNT, "default", 100, null)));
        assertEquals(List.of("GroupMember", "RequestId"), members(service.createGroupMembership(ACCOUNT, "default", "ops", "reader")));
        assertEquals(List.of("GroupMemberList", "RequestId"), members(service.listGroupMemberships(ACCOUNT, "default", "ops", 100, null)));
        assertEquals(List.of("Namespaces", "RequestId"), members(service.listNamespaces(ACCOUNT, 100, null)));
        assertEquals(List.of("RequestId"), members(service.deleteGroupMembership(ACCOUNT, "default", "ops", "reader")));
        assertEquals(List.of("RequestId"), members(service.deleteGroup(ACCOUNT, "default", "ops")));
        assertEquals(List.of("RequestId"), members(service.deleteUser(ACCOUNT, "default", "reader")));
        assertEquals(List.of("Arn", "DashboardId", "RequestId"), members(service.delete(ACCOUNT, "dashboard", "two")));
        assertEquals(List.of("Arn", "DataSetId", "RequestId"), members(service.delete(ACCOUNT, "dataset", "data")));
        assertEquals(List.of("Arn", "DataSourceId", "RequestId"), members(service.delete(ACCOUNT, "datasource", "source")));
    }

    @Test
    void listUsersIsScopedToItsNamespaceAndDeleteRemovesTheUser() {
        register("beta", "analytics", "AUTHOR");
        register("alpha", "analytics", "READER");
        register("gamma", "default", "ADMIN");
        assertEquals(List.of("alpha", "beta"), names(service.listUsers(ACCOUNT, "analytics", 100, null)));
        assertEquals(List.of("gamma", "reader"), names(service.listUsers(ACCOUNT, "default", 100, null)));
        service.deleteUser(ACCOUNT, "analytics", "alpha");
        assertEquals(List.of("beta"), names(service.listUsers(ACCOUNT, "analytics", 100, null)));
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.deleteUser(ACCOUNT, "analytics", "alpha")).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.deleteUser(ACCOUNT, "default", "beta")).getErrorCode());
    }

    @Test
    void userListPagesByUserNameAndRefusesForeignAndOversizedRequests() {
        for (String name : List.of("charlie", "alpha", "bravo")) {
            register(name, "paged", "READER");
        }
        ObjectNode first = service.listUsers(ACCOUNT, "paged", 2, null);
        assertEquals(List.of("alpha", "bravo"), names(first));
        String token = JsonNodes.asText(first.path("NextToken"));
        assertEquals(List.of("charlie"), names(service.listUsers(ACCOUNT, "paged", 2, token)));
        assertEquals("InvalidNextTokenException",
                assertThrows(AwsException.class, () -> service.listUsers(ACCOUNT, "other", 2, token)).getErrorCode());
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.listUsers(ACCOUNT, "paged", 101, null)).getErrorCode());
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.listUsers(ACCOUNT, "paged", 0, null)).getErrorCode());
    }

    @Test
    void redeemedSessionsRequireTheirCookieAndExpireAtTheSessionDeadline() {
        String token = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        assertThrows(AwsException.class, () -> service.redeem(token, token, "one", "https://other.example", null));
        assertThrows(AwsException.class, () -> service.redeem(token, "wrong", "one", "https://localhost:3443", null));
        assertThrows(AwsException.class, () -> service.redeem(token, token, "other", "https://localhost:3443", null));
        String cookie = service.redeem(token, token, "one", "https://localhost:3443", null).path("_SessionCookie").asString();
        assertThrows(AwsException.class, () -> service.redeem(token, token, "one", "https://localhost:3443", null));
        assertThrows(AwsException.class, () -> service.redeem(token, token, "one", "https://localhost:3443", token));
        when(clock.instant()).thenReturn(START.plusSeconds(899));
        assertEquals("One", service.redeem(token, null, "one", "https://localhost:3443", cookie).path("Name").asString());
        when(clock.instant()).thenReturn(START.plusSeconds(900));
        assertThrows(AwsException.class, () -> service.redeem(token, null, "one", "https://localhost:3443", cookie));
    }

    @Test
    void embeddingRejectsUnknownUsersMissingDashboardsAndUnsharedDashboards() throws Exception {
        ObjectNode request = embedRequest().put("UserArn", principal + "-missing");
        assertEquals(404, assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request)).getHttpStatus());
        request.put("UserArn", principal);
        request.withObject("/ExperienceConfiguration/Dashboard").put("InitialDashboardId", "missing");
        assertEquals(404, assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request)).getHttpStatus());
        service.create(ACCOUNT, "dashboard", "private", mapper.readTree("{\"Name\":\"Private\",\"Definition\":{}}"));
        request.withObject("/ExperienceConfiguration/Dashboard").put("InitialDashboardId", "private");
        assertEquals(401, assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request)).getHttpStatus());
    }

    @Test
    void aUserGrantedLessThanTheGuidesViewerActionsIsNoViewerOfTheDashboard() {
        ObjectNode partial = mapper.createObjectNode().put("Name", "Partial");
        partial.putObject("Definition");
        partial.putArray("Permissions").addObject().put("Principal", principal)
                .putArray("Actions").add("quicksight:DescribeDashboard");
        service.create(ACCOUNT, "dashboard", "partial", partial);
        ObjectNode request = embedRequest().put("UserArn", principal);
        request.withObject("/ExperienceConfiguration/Dashboard").put("InitialDashboardId", "partial");

        AwsException error = assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request));

        assertEquals(401, error.getHttpStatus());
    }

    @Test
    void embeddingEnforcesDomainAndLifetimeLimits() {
        ObjectNode request = embedRequest().put("SessionLifetimeInMinutes", 14);
        assertEquals("SessionLifetimeInMinutesInvalidException", assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request)).getErrorCode());
        request.put("SessionLifetimeInMinutes", 601);
        assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request));
        request.put("SessionLifetimeInMinutes", 15);
        request.putArray("AllowedDomains").add("http://remote.example");
        assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request));
        request.putArray("AllowedDomains");
        assertThrows(AwsException.class, () -> service.generateEmbedUrl(ACCOUNT, request));
    }

    @Test
    void resetRemovesBothResourcesAndEmbeddingSessions() {
        String token = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        service.clear();
        assertEquals(404, assertThrows(AwsException.class, () -> service.describe(ACCOUNT, "dashboard", "one")).getHttpStatus());
        assertEquals(403, assertThrows(AwsException.class,
                () -> service.redeem(token, token, "one", "https://localhost:3443", null)).getHttpStatus());
    }

    @Test
    void cleanupRemovesExpiredSessionsAcrossAccountsAndPreservesLiveSessions() throws Exception {
        String abandoned = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        String foreignAccount = "111122223333";
        String foreignUser = service.registerUser(foreignAccount, "default", mapper.readTree("""
                {"UserName":"reader","Email":"reader@example.com","UserRole":"READER","IdentityType":"QUICKSIGHT"}
                """)).path("User").path("Arn").asString();
        ObjectNode foreignDashboard = mapper.createObjectNode().put("Name", "Foreign");
        foreignDashboard.putObject("Definition");
        foreignDashboard.putArray("Permissions").addObject().put("Principal", foreignUser)
                .set("Actions", mapper.valueToTree(VIEWER_ACTIONS));
        service.create(foreignAccount, "dashboard", "one", foreignDashboard);
        String foreign = token(service.generateEmbedUrl(foreignAccount, embedRequest().put("UserArn", foreignUser))
                .path("EmbedUrl").asString());
        String foreignCookie = service.redeem(foreign, foreign, "one", "https://localhost:3443", null)
                .path("_SessionCookie").asString();

        when(clock.instant()).thenReturn(START.plusSeconds(299));
        assertEquals(0, service.cleanupExpiredSessions(clock.instant()));
        String fresh = token(service.generateEmbedUrl(ACCOUNT, embedRequest()).path("EmbedUrl").asString());
        when(clock.instant()).thenReturn(START.plusSeconds(300));
        assertEquals(1, service.cleanupExpiredSessions(clock.instant()));
        assertEquals(0, service.cleanupExpiredSessions(clock.instant()));
        assertThrows(AwsException.class, () -> service.redeem(abandoned, abandoned, "one", "https://localhost:3443", null));
        String freshCookie = service.redeem(fresh, fresh, "one", "https://localhost:3443", null)
                .path("_SessionCookie").asString();

        when(clock.instant()).thenReturn(START.plusSeconds(600));
        assertEquals(0, service.cleanupExpiredSessions(clock.instant()));
        assertEquals("Foreign", service.redeem(foreign, null, "one", "https://localhost:3443", foreignCookie).path("Name").asString());
        when(clock.instant()).thenReturn(START.plusSeconds(900));
        assertEquals(1, service.cleanupExpiredSessions(clock.instant()));
        assertEquals(0, service.cleanupExpiredSessions(clock.instant()));
        assertThrows(AwsException.class, () -> service.redeem(foreign, null, "one", "https://localhost:3443", foreignCookie));
        assertEquals("One", service.redeem(fresh, null, "one", "https://localhost:3443", freshCookie).path("Name").asString());
        when(clock.instant()).thenReturn(START.plusSeconds(1200));
        assertEquals(1, service.cleanupExpiredSessions(clock.instant()));
        assertEquals(0, service.cleanupExpiredSessions(clock.instant()));
        assertThrows(AwsException.class, () -> service.redeem(fresh, null, "one", "https://localhost:3443", freshCookie));
        assertEquals("One", service.describe(ACCOUNT, "dashboard", "one").path("Dashboard").path("Name").asString());
    }

    @Test
    void groupsRoundTripInsideTheirNamespace() {
        service.createGroup(ACCOUNT, "analytics", group("audit", "Audit trail"));
        service.createGroup(ACCOUNT, "analytics", group("ops", null));
        service.createGroup(ACCOUNT, "default", group("billing", "Billing"));
        assertEquals(List.of("audit", "ops"), groupNames(service.listGroups(ACCOUNT, "analytics", 100, null)));
        assertEquals(List.of("billing"), groupNames(service.listGroups(ACCOUNT, "default", 100, null)));
        JsonNode group = service.describeGroup(ACCOUNT, "analytics", "audit").path("Group");
        assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":group/analytics/audit", group.path("Arn").asString());
        assertEquals("Audit trail", group.path("Description").asString());
        assertFalse(service.describeGroup(ACCOUNT, "analytics", "ops").path("Group").has("Description"));
        assertEquals("ResourceExistsException",
                assertThrows(AwsException.class, () -> service.createGroup(ACCOUNT, "analytics", group("ops", null))).getErrorCode());
        service.deleteGroup(ACCOUNT, "analytics", "audit");
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.describeGroup(ACCOUNT, "analytics", "audit")).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.deleteGroup(ACCOUNT, "analytics", "audit")).getErrorCode());
        assertEquals("ResourceNotFoundException",
                assertThrows(AwsException.class, () -> service.deleteGroup(ACCOUNT, "default", "audit")).getErrorCode());
    }

    @Test
    void membershipsCarryTheUserArnAndDropWithEitherSide() {
        String member = register("member", "team", "READER");
        register("colleague", "team", "AUTHOR");
        service.createGroup(ACCOUNT, "team", group("leads", null));
        JsonNode created = service.createGroupMembership(ACCOUNT, "team", "leads", "member").path("GroupMember");
        assertEquals(member, created.path("Arn").asString());
        assertEquals("member", created.path("MemberName").asString());
        assertEquals(List.of("member"), memberNames(service.listGroupMemberships(ACCOUNT, "team", "leads", 100, null)));
        assertEquals(member, service.createGroupMembership(ACCOUNT, "team", "leads", "member")
                .path("GroupMember").path("Arn").asString());
        assertEquals(List.of("member"), memberNames(service.listGroupMemberships(ACCOUNT, "team", "leads", 100, null)));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.createGroupMembership(ACCOUNT, "team", "missing", "member")).getErrorCode());
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.createGroupMembership(ACCOUNT, "team", "leads", "stranger")).getErrorCode());
        service.createGroupMembership(ACCOUNT, "team", "leads", "colleague");
        service.deleteUser(ACCOUNT, "team", "colleague");
        assertEquals(List.of("member"), memberNames(service.listGroupMemberships(ACCOUNT, "team", "leads", 100, null)));
        service.deleteGroupMembership(ACCOUNT, "team", "leads", "member");
        assertEquals(List.of(), memberNames(service.listGroupMemberships(ACCOUNT, "team", "leads", 100, null)));
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.deleteGroupMembership(ACCOUNT, "team", "leads", "member")).getErrorCode());
        service.createGroupMembership(ACCOUNT, "team", "leads", "member");
        service.deleteGroup(ACCOUNT, "team", "leads");
        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> service.listGroupMemberships(ACCOUNT, "team", "leads", 100, null)).getErrorCode());
    }

    @Test
    void deleteUserSparesMembershipsWhoseNameMerelyEndsTheSame() {
        register("alice", "tail", "READER");
        register("team/alice", "tail", "READER");
        service.createGroup(ACCOUNT, "tail", group("leads", null));
        service.createGroupMembership(ACCOUNT, "tail", "leads", "alice");
        service.createGroupMembership(ACCOUNT, "tail", "leads", "team/alice");
        service.deleteUser(ACCOUNT, "tail", "alice");
        assertEquals(List.of("team/alice"), memberNames(service.listGroupMemberships(ACCOUNT, "tail", "leads", 100, null)));
        assertEquals("team/alice", service.describeUser(ACCOUNT, "tail", "team/alice").path("User").path("UserName").asString());
    }

    @Test
    void groupAndMembershipPagesRefuseForeignTokens() {
        for (String name : List.of("charlie", "alpha", "bravo")) {
            service.createGroup(ACCOUNT, "paged", group(name, null));
        }
        register("member", "paged", "READER");
        ObjectNode first = service.listGroups(ACCOUNT, "paged", 2, null);
        assertEquals(List.of("alpha", "bravo"), groupNames(first));
        String token = JsonNodes.asText(first.path("NextToken"));
        assertEquals(List.of("charlie"), groupNames(service.listGroups(ACCOUNT, "paged", 2, token)));
        assertEquals("InvalidNextTokenException",
                assertThrows(AwsException.class, () -> service.listGroups(ACCOUNT, "other", 2, token)).getErrorCode());
        service.createGroupMembership(ACCOUNT, "paged", "alpha", "member");
        assertEquals("InvalidNextTokenException", assertThrows(AwsException.class,
                () -> service.listGroupMemberships(ACCOUNT, "paged", "alpha", 2, token)).getErrorCode());
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.listGroups(ACCOUNT, "paged", 101, null)).getErrorCode());
        assertEquals("InvalidParameterValueException",
                assertThrows(AwsException.class, () -> service.listGroups(ACCOUNT, "paged", 0, null)).getErrorCode());
    }

    @Test
    void namespacesCoverDefaultAndEveryNamespaceWithMembers() {
        assertEquals(List.of("default"), namespaceNames(service.listNamespaces(ACCOUNT, 100, null)));
        register("member", "analytics", "READER");
        service.createGroup(ACCOUNT, "team", group("leads", null));
        assertEquals(List.of("analytics", "default", "team"), namespaceNames(service.listNamespaces(ACCOUNT, 100, null)));
        ObjectNode page = service.listNamespaces(ACCOUNT, 2, null);
        assertEquals(List.of("analytics", "default"), namespaceNames(page));
        assertEquals(List.of("team"), namespaceNames(service.listNamespaces(ACCOUNT, 2, JsonNodes.asText(page.path("NextToken")))));
        service.deleteUser(ACCOUNT, "analytics", "member");
        service.deleteGroup(ACCOUNT, "team", "leads");
        assertEquals(List.of("default"), namespaceNames(service.listNamespaces(ACCOUNT, 100, null)));
    }

    private ObjectNode embedRequest() {
        ObjectNode request = mapper.createObjectNode().put("UserArn", principal).put("SessionLifetimeInMinutes", 15);
        request.putObject("ExperienceConfiguration").putObject("Dashboard").put("InitialDashboardId", "one");
        request.putArray("AllowedDomains").add("https://localhost:3443");
        return request;
    }

    private String register(String name, String namespace, String role) {
        return service.registerUser(ACCOUNT, namespace, mapper.createObjectNode().put("UserName", name)
                .put("Email", name + "@example.com").put("UserRole", role).put("IdentityType", "QUICKSIGHT"))
                .path("User").path("Arn").asString();
    }

    private ObjectNode group(String name, String description) {
        ObjectNode request = mapper.createObjectNode().put("GroupName", name);
        if (description != null) {
            request.put("Description", description);
        }
        return request;
    }

    private static List<String> names(ObjectNode listUsersResponse) {
        List<String> names = new ArrayList<>();
        listUsersResponse.path("UserList").forEach(value -> names.add(JsonNodes.asText(value.path("UserName"))));
        return names;
    }

    private static List<String> groupNames(ObjectNode response) {
        return values(response.path("GroupList"), "GroupName");
    }

    private static List<String> memberNames(ObjectNode response) {
        return values(response.path("GroupMemberList"), "MemberName");
    }

    private static List<String> namespaceNames(ObjectNode response) {
        return values(response.path("Namespaces"), "Name");
    }

    private static List<String> values(JsonNode list, String field) {
        List<String> names = new ArrayList<>();
        list.forEach(value -> names.add(JsonNodes.asText(value.path(field))));
        return names;
    }

    private static List<String> members(ObjectNode response) {
        List<String> members = new ArrayList<>();
        response.propertyNames().iterator().forEachRemaining(members::add);
        members.sort(Comparator.naturalOrder());
        return members;
    }

    private String token(String url) {
        return URI.create(url).getPath().split("/")[2];
    }
}

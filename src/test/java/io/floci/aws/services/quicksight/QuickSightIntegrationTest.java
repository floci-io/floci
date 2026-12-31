package io.floci.aws.services.quicksight;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.quicksight.QuickSightClient;
import software.amazon.awssdk.services.quicksight.model.AccessDeniedException;
import software.amazon.awssdk.services.quicksight.model.DashboardSearchFilter;
import software.amazon.awssdk.services.quicksight.model.GenerateEmbedUrlForRegisteredUserResponse;
import software.amazon.awssdk.services.quicksight.model.Group;
import software.amazon.awssdk.services.quicksight.model.GroupMember;
import software.amazon.awssdk.services.quicksight.model.IdentityStore;
import software.amazon.awssdk.services.quicksight.model.IdentityType;
import software.amazon.awssdk.services.quicksight.model.InvalidNextTokenException;
import software.amazon.awssdk.services.quicksight.model.InvalidParameterValueException;
import software.amazon.awssdk.services.quicksight.model.ListGroupMembershipsResponse;
import software.amazon.awssdk.services.quicksight.model.ListGroupsResponse;
import software.amazon.awssdk.services.quicksight.model.ListIngestionsResponse;
import software.amazon.awssdk.services.quicksight.model.ListNamespacesResponse;
import software.amazon.awssdk.services.quicksight.model.ListUsersResponse;
import software.amazon.awssdk.services.quicksight.model.NamespaceInfoV2;
import software.amazon.awssdk.services.quicksight.model.NamespaceStatus;
import software.amazon.awssdk.services.quicksight.model.PhysicalTable;
import software.amazon.awssdk.services.quicksight.model.ResourceExistsException;
import software.amazon.awssdk.services.quicksight.model.ResourceNotFoundException;
import software.amazon.awssdk.services.quicksight.model.ResourcePermission;
import software.amazon.awssdk.services.quicksight.model.SearchDashboardsResponse;
import software.amazon.awssdk.services.quicksight.model.SessionLifetimeInMinutesInvalidException;
import software.amazon.awssdk.services.quicksight.model.User;
import software.amazon.awssdk.services.quicksight.model.UserRole;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class QuickSightIntegrationTest {

    /** What the Amazon Quick Sight developer guide's UpdateDashboardPermissions grants a user on a dashboard. */
    private static final List<String> VIEWER_ACTIONS = List.of("quicksight:DescribeDashboard",
            "quicksight:QueryDashboard", "quicksight:ListDashboardVersions");
    private static final String VIEWER_JSON = VIEWER_ACTIONS.stream().map(action -> "\"" + action + "\"")
            .collect(Collectors.joining(",", "[", "]"));
    private static final String ACCOUNT = "000000000000";
    @TestHTTPResource
    URI endpoint;

    @Test
    void embeddingUsesTheAuthenticatedResourceAccount() throws Exception {
        String account = "111122223333";
        String id = "shared-" + UUID.randomUUID();
        try (QuickSightClient client = AwsTestClients.create(QuickSightClient.builder(), account, Region.EU_WEST_2); HttpClient http = HttpClient.newHttpClient()) {
            String principal = client.registerUser(request -> request.awsAccountId(account).namespace("default")
                    .userName(id).email("reader@example.com").identityType("QUICKSIGHT").userRole("READER")).user().arn();
            try {
                client.createDashboard(request -> request.awsAccountId(account).dashboardId(id).name("Other account")
                        .definition(definition -> definition.sheets(List.of()))
                        .permissions(ResourcePermission.builder().principal(principal).actions(VIEWER_ACTIONS)
                                .build()));
                String url = client.generateEmbedUrlForRegisteredUser(request -> request.awsAccountId(account).userArn(principal)
                        .experienceConfiguration(experience -> experience.dashboard(dashboard -> dashboard.initialDashboardId(id)))).embedUrl();
                URI generated = URI.create(url);
                URI local = endpoint.resolve(generated.getRawPath() + "?" + generated.getRawQuery());
                HttpResponse<String> content = http.send(HttpRequest.newBuilder(local).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, content.statusCode(), content.body());
                assertTrue(content.body().contains("Other account"));
            } finally {
                client.deleteDashboard(request -> request.awsAccountId(account).dashboardId(id));
            }
        }
    }

    @Test
    void aCallerCannotCreateReadOrDeleteAnotherAccountsDashboard() {
        String owner = "111122223333";
        String id = "isolated-" + UUID.randomUUID();
        try (QuickSightClient caller = client(Region.EU_WEST_2);
                QuickSightClient target = AwsTestClients.create(QuickSightClient.builder(), owner, Region.EU_WEST_2)) {
            target.createDashboard(request -> request.awsAccountId(owner).dashboardId(id).name("Owner")
                    .definition(definition -> definition.sheets(List.of())));
            try {
                AccessDeniedException read = assertThrows(AccessDeniedException.class,
                        () -> caller.describeDashboard(request -> request.awsAccountId(owner).dashboardId(id)));
                assertEquals(401, read.statusCode());
                assertThrows(AccessDeniedException.class,
                        () -> caller.deleteDashboard(request -> request.awsAccountId(owner).dashboardId(id)));
                assertThrows(AccessDeniedException.class,
                        () -> caller.createDashboard(request -> request.awsAccountId(owner).dashboardId(id + "-new")
                                .name("Intruder").definition(definition -> definition.sheets(List.of()))));
                assertEquals("Owner", target.describeDashboard(request -> request.awsAccountId(owner).dashboardId(id)).dashboard().name());
                assertThrows(ResourceNotFoundException.class,
                        () -> target.describeDashboard(request -> request.awsAccountId(owner).dashboardId(id + "-new")));
            } finally {
                target.deleteDashboard(request -> request.awsAccountId(owner).dashboardId(id));
            }
        }
    }

    @Test
    void searchFiltersDirectSharingAndScopesTokensToUserAccountAndRegion() {
        String id = "scoped-" + UUID.randomUUID();
        String otherAccount = "444455556666";
        try (QuickSightClient client = client(Region.EU_WEST_2); QuickSightClient west = client(Region.US_WEST_2);
                QuickSightClient foreign = AwsTestClients.create(QuickSightClient.builder(), otherAccount, Region.EU_WEST_2)) {
            String user = register(client, ACCOUNT, id);
            String otherUser = register(client, ACCOUNT, "other-" + id);
            String foreignUser = register(foreign, otherAccount, id);
            String westUser = register(west, ACCOUNT, id);
            for (String dashboard : List.of(id + "-a", id + "-b")) {
                client.createDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(dashboard).name("Shared")
                        .definition(definition -> definition.sheets(List.of()))
                        .permissions(ResourcePermission.builder().principal(user).actions(VIEWER_ACTIONS).build()));
            }
            client.createDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id).name("Private")
                    .definition(definition -> definition.sheets(List.of()))
                    .permissions(ResourcePermission.builder().principal(user).actions("quicksight:ListDashboards").build()));
            try {
                List<DashboardSearchFilter> filters = filters(user);
                SearchDashboardsResponse page = client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).maxResults(1));
                assertEquals(id + "-a", page.dashboardSummaryList().getFirst().dashboardId());
                assertNotNull(page.nextToken());
                assertTrue(client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters(otherUser))).dashboardSummaryList().isEmpty());
                assertThrows(InvalidNextTokenException.class, () -> client.searchDashboards(request -> request.awsAccountId(ACCOUNT)
                        .filters(filters(otherUser)).nextToken(page.nextToken())));
                assertThrows(InvalidNextTokenException.class, () -> foreign.searchDashboards(request -> request.awsAccountId(otherAccount)
                        .filters(filters(foreignUser)).nextToken(page.nextToken())));
                assertThrows(InvalidNextTokenException.class, () -> west.searchDashboards(request -> request.awsAccountId(ACCOUNT)
                        .filters(filters(westUser)).nextToken(page.nextToken())));
                assertThrows(ResourceNotFoundException.class, () -> west.describeDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id)));
                assertThrows(ResourceNotFoundException.class, () -> foreign.describeDashboard(request -> request.awsAccountId(otherAccount).dashboardId(id)));
                assertThrows(InvalidParameterValueException.class, () -> client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).maxResults(0)));
                assertThrows(InvalidParameterValueException.class, () -> client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).maxResults(101)));
                assertThrows(AccessDeniedException.class, () -> client.generateEmbedUrlForRegisteredUser(request -> request.awsAccountId(ACCOUNT).userArn(foreignUser)
                        .experienceConfiguration(experience -> experience.dashboard(dashboard -> dashboard.initialDashboardId(id)))));
                client.deleteDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id + "-a"));
                SearchDashboardsResponse remaining = client.searchDashboards(request -> request.awsAccountId(ACCOUNT)
                        .filters(filters).maxResults(1).nextToken(page.nextToken()));
                assertEquals(List.of(id + "-b"), remaining.dashboardSummaryList().stream().map(value -> value.dashboardId()).toList());
            } finally {
                for (String dashboard : List.of(id, id + "-a", id + "-b")) {
                    try {
                        client.deleteDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(dashboard));
                    } catch (ResourceNotFoundException expected) {
                        // The first page's dashboard was deleted to exercise cursor stability.
                    }
                }
            }
        }
    }

    @Test
    void embedPageEscapesMetadataAndChecksOriginAndSessionCookie() throws Exception {
        String id = "html-" + UUID.randomUUID();
        try (QuickSightClient client = client(Region.EU_WEST_2); HttpClient http = HttpClient.newHttpClient()) {
            String user = register(client, ACCOUNT, id);
            client.createDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id).name("<script>bad()</script> & metadata")
                    .definition(definition -> definition.sheets(List.of()))
                    .permissions(ResourcePermission.builder().principal(user).actions(VIEWER_ACTIONS).build()));
            try {
                URI generated = URI.create(client.generateEmbedUrlForRegisteredUser(request -> request.awsAccountId(ACCOUNT).userArn(user)
                        .allowedDomains("https://APP.example.com:443", "https://PORTAL.example.com:443")
                        .experienceConfiguration(experience -> experience.dashboard(dashboard -> dashboard.initialDashboardId(id)))).embedUrl());
                URI local = endpoint.resolve(generated.getRawPath() + "?" + generated.getRawQuery());
                assertEquals(403, http.send(HttpRequest.newBuilder(local).header("Referer", "https://other.example/").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                assertEquals(403, http.send(HttpRequest.newBuilder(local).header("Referer", "https://app.example.com:8443/").build(), HttpResponse.BodyHandlers.ofString()).statusCode());
                HttpResponse<String> page = http.send(HttpRequest.newBuilder(local).header("Referer", "https://app.example.com/reports").build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, page.statusCode());
                assertTrue(page.body().contains("&lt;script&gt;bad()&lt;/script&gt; &amp; metadata"));
                assertFalse(page.body().contains("<script>"));
                assertEquals("no-store", page.headers().firstValue("cache-control").orElseThrow());
                assertEquals("frame-ancestors https://app.example.com https://portal.example.com", page.headers().firstValue("content-security-policy").orElseThrow());
                String cookie = page.headers().firstValue("set-cookie").orElseThrow();
                assertTrue(cookie.contains("HttpOnly; Secure; SameSite=None"));
                HttpRequest reload = HttpRequest.newBuilder(endpoint.resolve(generated.getRawPath()))
                        .header("Referer", "https://APP.EXAMPLE.com:443/reports").header("Cookie", cookie.split(";")[0]).build();
                assertEquals(200, http.send(reload, HttpResponse.BodyHandlers.ofString()).statusCode());
            } finally {
                client.deleteDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id));
            }
        }
    }

    @Test
    void groupsAndTheirMembershipsRoundTripThroughTheirNamespace() {
        String suffix = UUID.randomUUID().toString();
        String namespace = "grp-" + suffix;
        String otherAccount = "444455556666";
        try (QuickSightClient client = client(Region.EU_WEST_2);
                QuickSightClient foreign = AwsTestClients.create(QuickSightClient.builder(), otherAccount, Region.EU_WEST_2)) {
            register(client, ACCOUNT, namespace, "zeta");
            register(client, ACCOUNT, namespace, "alpha");
            register(client, ACCOUNT, "elsewhere-" + namespace, "beta");
            try {
                Group ops = client.createGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops").description("Operations")).group();
                assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":group/" + namespace + "/ops", ops.arn());
                assertEquals("ops", ops.groupName());
                assertEquals("Operations", ops.description());
                client.createGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("audit"));
                assertEquals(List.of("audit", "ops"), groupNames(client.listGroups(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace))));
                assertTrue(client.listGroups(request -> request.awsAccountId(ACCOUNT).namespace("elsewhere-" + namespace))
                        .groupList().isEmpty());
                assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":group/" + namespace + "/audit",
                        client.describeGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("audit"))
                                .group().arn());
                assertNull(client.describeGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("audit"))
                        .group().description());
                assertThrows(ResourceExistsException.class, () -> client.createGroup(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops")));
                GroupMember member = client.createGroupMembership(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops").memberName("alpha")).groupMember();
                assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":user/" + namespace + "/alpha", member.arn());
                assertEquals("alpha", member.memberName());
                assertThrows(ResourceNotFoundException.class, () -> client.createGroupMembership(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("missing").memberName("alpha")));
                assertThrows(ResourceNotFoundException.class, () -> client.createGroupMembership(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops").memberName("stranger")));
                client.createGroupMembership(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops").memberName("zeta"));
                ListGroupMembershipsResponse memberships = client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops").maxResults(1));
                assertEquals(List.of("alpha"), memberNames(memberships));
                assertNotNull(memberships.nextToken());
                assertEquals(List.of("zeta"), memberNames(client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops").maxResults(1).nextToken(memberships.nextToken()))));
                assertThrows(InvalidNextTokenException.class, () -> client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("audit").nextToken(memberships.nextToken())));
                ListGroupsResponse firstGroupPage = client.listGroups(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).maxResults(1));
                assertEquals(List.of("audit"), groupNames(firstGroupPage));
                assertEquals(List.of("ops"), groupNames(client.listGroups(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).maxResults(1).nextToken(firstGroupPage.nextToken()))));
                assertThrows(InvalidNextTokenException.class, () -> client.listGroups(request -> request.awsAccountId(ACCOUNT)
                        .namespace("elsewhere-" + namespace).nextToken(firstGroupPage.nextToken())));
                assertThrows(InvalidParameterValueException.class, () -> client.listGroups(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).maxResults(0)));
                assertThrows(InvalidParameterValueException.class, () -> client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops").maxResults(101)));
                assertThrows(AccessDeniedException.class, () -> client.listGroups(request -> request.awsAccountId(otherAccount)
                        .namespace(namespace)));
                assertTrue(foreign.listGroups(request -> request.awsAccountId(otherAccount).namespace(namespace)).groupList().isEmpty());
                foreign.createGroup(request -> request.awsAccountId(otherAccount).namespace(namespace).groupName("ops"));
                // A token carries the account that made it, so the second account cannot spend it on its own group either.
                assertThrows(InvalidNextTokenException.class, () -> foreign.listGroupMemberships(request -> request.awsAccountId(otherAccount)
                        .namespace(namespace).groupName("ops").nextToken(memberships.nextToken())));
                assertThrows(ResourceNotFoundException.class, () -> client.deleteGroupMembership(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("missing").memberName("alpha")));
                client.deleteGroupMembership(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops").memberName("zeta"));
                assertEquals(List.of("alpha"), memberNames(client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops"))));
                client.createGroupMembership(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops").memberName("zeta"));
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace(namespace).userName("alpha"));
                assertEquals(List.of("zeta"), memberNames(client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops"))));
                client.deleteGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("ops"));
                assertThrows(ResourceNotFoundException.class, () -> client.describeGroup(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops")));
                assertThrows(ResourceNotFoundException.class, () -> client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops")));
                assertThrows(ResourceNotFoundException.class, () -> client.deleteGroup(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).groupName("ops")));
                client.createGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("ops"));
                assertTrue(client.listGroupMemberships(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .groupName("ops")).groupMemberList().isEmpty());
            } finally {
                for (String group : List.of("ops", "audit")) {
                    try {
                        client.deleteGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName(group));
                    } catch (ResourceNotFoundException expected) {
                        // The group may already have been deleted by the round trip.
                    }
                }
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace(namespace).userName("zeta"));
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace("elsewhere-" + namespace).userName("beta"));
                foreign.deleteGroup(request -> request.awsAccountId(otherAccount).namespace(namespace).groupName("ops"));
            }
        }
    }

    @Test
    void namespacesCoverDefaultAndThoseWithMembers() {
        String suffix = UUID.randomUUID().toString();
        String namespace = "nsx-" + suffix;
        String otherAccount = "444455556666";
        try (QuickSightClient client = client(Region.EU_WEST_2);
                QuickSightClient foreign = AwsTestClients.create(QuickSightClient.builder(), otherAccount, Region.EU_WEST_2)) {
            client.createGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("ops"));
            try {
                List<String> listed = namespaceNames(client.listNamespaces(request -> request.awsAccountId(ACCOUNT)));
                assertTrue(listed.contains("default"));
                assertTrue(listed.contains(namespace));
                NamespaceInfoV2 created = client.listNamespaces(request -> request.awsAccountId(ACCOUNT)).namespaces().stream()
                        .filter(value -> value.name().equals(namespace)).findFirst().orElseThrow();
                assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":namespace/" + namespace, created.arn());
                assertEquals("eu-west-2", created.capacityRegion());
                assertEquals(NamespaceStatus.CREATED, created.creationStatus());
                assertEquals(IdentityStore.QUICKSIGHT, created.identityStore());
                List<String> walked = new ArrayList<>();
                String token = null;
                do {
                    String cursor = token;
                    ListNamespacesResponse page = client.listNamespaces(request -> request.awsAccountId(ACCOUNT)
                            .maxResults(1).nextToken(cursor));
                    page.namespaces().forEach(value -> walked.add(value.name()));
                    token = page.nextToken();
                } while (token != null);
                assertEquals(walked.stream().sorted().toList(), walked);
                assertTrue(walked.containsAll(List.of("default", namespace)));
                assertThrows(InvalidParameterValueException.class, () -> client.listNamespaces(request -> request.awsAccountId(ACCOUNT)
                        .maxResults(101)));
                assertThrows(AccessDeniedException.class, () -> client.listNamespaces(request -> request.awsAccountId(otherAccount)));
                assertFalse(namespaceNames(foreign.listNamespaces(request -> request.awsAccountId(otherAccount)))
                        .contains(namespace));
            } finally {
                client.deleteGroup(request -> request.awsAccountId(ACCOUNT).namespace(namespace).groupName("ops"));
            }
            assertFalse(namespaceNames(client.listNamespaces(request -> request.awsAccountId(ACCOUNT))).contains(namespace));
        }
    }

    private QuickSightClient client(Region region) {
        return AwsTestClients.create(QuickSightClient.builder(), ACCOUNT, region);
    }

    @Test
    void usersListPerPageAndNamespaceAndDeleteRemovesThem() {
        String suffix = UUID.randomUUID().toString();
        String namespace = "ns-" + suffix;
        String otherAccount = "444455556666";
        try (QuickSightClient client = client(Region.EU_WEST_2);
                QuickSightClient foreign = AwsTestClients.create(QuickSightClient.builder(), otherAccount, Region.EU_WEST_2)) {
            register(client, ACCOUNT, namespace, "zeta");
            register(client, ACCOUNT, namespace, "alpha");
            register(client, ACCOUNT, "default", "elsewhere-" + suffix);
            try {
                ListUsersResponse listed = client.listUsers(request -> request.awsAccountId(ACCOUNT).namespace(namespace));
                assertEquals(List.of("alpha", "zeta"), listed.userList().stream().map(User::userName).toList());
                User alpha = listed.userList().getFirst();
                assertEquals("alpha@" + namespace + ".example.com", alpha.email());
                assertEquals(UserRole.READER, alpha.role());
                assertEquals(IdentityType.QUICKSIGHT, alpha.identityType());
                assertTrue(alpha.active());
                assertNotNull(alpha.principalId());
                assertEquals("arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":user/" + namespace + "/alpha", alpha.arn());
                ListUsersResponse page = client.listUsers(request -> request.awsAccountId(ACCOUNT).namespace(namespace).maxResults(1));
                assertEquals(List.of("alpha"), page.userList().stream().map(User::userName).toList());
                assertNotNull(page.nextToken());
                assertEquals(List.of("zeta"), client.listUsers(request -> request.awsAccountId(ACCOUNT).namespace(namespace)
                        .maxResults(1).nextToken(page.nextToken())).userList().stream().map(User::userName).toList());
                assertThrows(InvalidNextTokenException.class, () -> client.listUsers(request -> request.awsAccountId(ACCOUNT)
                        .namespace("other-" + suffix).nextToken(page.nextToken())));
                assertThrows(InvalidNextTokenException.class, () -> foreign.listUsers(request -> request.awsAccountId(otherAccount)
                        .namespace(namespace).nextToken(page.nextToken())));
                assertThrows(InvalidParameterValueException.class, () -> client.listUsers(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).maxResults(101)));
                assertThrows(AccessDeniedException.class, () -> client.listUsers(request -> request.awsAccountId(otherAccount)
                        .namespace(namespace)));
                assertTrue(foreign.listUsers(request -> request.awsAccountId(otherAccount).namespace(namespace))
                        .userList().isEmpty());
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace(namespace).userName("alpha"));
                assertEquals(List.of("zeta"), client.listUsers(request -> request.awsAccountId(ACCOUNT).namespace(namespace))
                        .userList().stream().map(User::userName).toList());
                assertThrows(ResourceNotFoundException.class, () -> client.describeUser(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).userName("alpha")));
                assertThrows(ResourceNotFoundException.class, () -> client.deleteUser(request -> request.awsAccountId(ACCOUNT)
                        .namespace(namespace).userName("alpha")));
                assertThrows(ResourceNotFoundException.class, () -> client.deleteUser(request -> request.awsAccountId(ACCOUNT)
                        .namespace("default").userName("alpha")));
            } finally {
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace(namespace).userName("zeta"));
                client.deleteUser(request -> request.awsAccountId(ACCOUNT).namespace("default").userName("elsewhere-" + suffix));
            }
        }
    }

    private String register(QuickSightClient client, String account, String name) {
        return client.registerUser(request -> request.awsAccountId(account).namespace("default").userName(name)
                .email("reader@example.com").identityType("QUICKSIGHT").userRole("READER")).user().arn();
    }

    private void register(QuickSightClient client, String account, String namespace, String name) {
        client.registerUser(request -> request.awsAccountId(account).namespace(namespace).userName(name)
                .email(name + "@" + namespace + ".example.com").identityType("QUICKSIGHT").userRole("READER"));
    }

    private List<DashboardSearchFilter> filters(String principal) {
        return List.of(DashboardSearchFilter.builder().name("QUICKSIGHT_USER").operator("StringEquals").value(principal).build());
    }

    private static List<String> groupNames(ListGroupsResponse response) {
        return response.groupList().stream().map(Group::groupName).toList();
    }

    private static List<String> memberNames(ListGroupMembershipsResponse response) {
        return response.groupMemberList().stream().map(GroupMember::memberName).toList();
    }

    private static List<String> namespaceNames(ListNamespacesResponse response) {
        return response.namespaces().stream().map(NamespaceInfoV2::name).toList();
    }

    @Test
    void sdkProvisioningSearchPaginationDescriptionsIngestionsAndEmbedding() throws Exception {
        try (QuickSightClient client = client(Region.EU_WEST_2)) {
            String suffix = UUID.randomUUID().toString();
            String user = "reader-" + suffix;
            String dataSet = "data-" + suffix;
            String source = "source-" + suffix;
            String first = "a-" + suffix;
            String second = "b-" + suffix;
            String principal = client.registerUser(request -> request.awsAccountId(ACCOUNT).namespace("default")
                    .userName(user).email(user + "@example.com").identityType("QUICKSIGHT").userRole("READER")).user().arn();
            assertEquals(principal, client.describeUser(request -> request.awsAccountId(ACCOUNT).namespace("default").userName(user)).user().arn());
            String sourceArn = client.createDataSource(request -> request.awsAccountId(ACCOUNT).dataSourceId(source).name("Reporting source")
                    .type("S3").dataSourceParameters(parameters -> parameters.s3Parameters(s3 -> s3.manifestFileLocation(location -> location.bucket("reports").key("manifest.json"))))).arn();
            String dataSetArn = client.createDataSet(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).name("Reporting data")
                    .importMode("SPICE").physicalTableMap(Map.of("table", PhysicalTable.builder()
                            .s3Source(s3 -> s3.dataSourceArn(sourceArn).inputColumns(column -> column.name("value").type("STRING"))).build()))).arn();
            client.createIngestion(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).ingestionId("first").ingestionType("FULL_REFRESH"));
            client.createIngestion(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).ingestionId("second").ingestionType("INCREMENTAL_REFRESH"));
            assertEquals("COMPLETED", client.describeIngestion(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).ingestionId("first")).ingestion().ingestionStatusAsString());
            assertEquals("FULL_REFRESH", client.describeIngestion(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).ingestionId("first")).ingestion().requestTypeAsString());
            assertEquals("INCREMENTAL_REFRESH", client.describeIngestion(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).ingestionId("second")).ingestion().requestTypeAsString());
            ListIngestionsResponse firstIngestionPage = client.listIngestions(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet).maxResults(1));
            assertNotNull(firstIngestionPage.nextToken());
            ListIngestionsResponse secondIngestionPage = client.listIngestions(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet)
                    .maxResults(1).nextToken(firstIngestionPage.nextToken()));
            assertEquals(1, secondIngestionPage.ingestions().size());
            assertFalse(firstIngestionPage.ingestions().getFirst().ingestionId().equals(secondIngestionPage.ingestions().getFirst().ingestionId()));
            assertEquals(sourceArn, client.describeDataSource(request -> request.awsAccountId(ACCOUNT).dataSourceId(source)).dataSource().arn());
            assertEquals(dataSetArn, client.describeDataSet(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet)).dataSet().arn());
            assertNotNull(client.listIngestions(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet)).ingestions().getFirst().createdTime());
            List<ResourcePermission> permissions = List.of(ResourcePermission.builder().principal(principal)
                    .actions(VIEWER_ACTIONS).build());
            for (String id : List.of(first, second)) {
                client.createDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(id).name("Dashboard " + id).permissions(permissions)
                        .definition(definition -> definition.dataSetIdentifierDeclarations(declaration -> declaration.identifier("reporting").dataSetArn(dataSetArn))));
            }
            List<DashboardSearchFilter> filters = List.of(DashboardSearchFilter.builder().name("QUICKSIGHT_USER").operator("StringEquals").value(principal).build());
            SearchDashboardsResponse page = client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).maxResults(1));
            assertEquals(1, page.dashboardSummaryList().size());
            assertNotNull(page.dashboardSummaryList().getFirst().createdTime());
            SearchDashboardsResponse next = client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).maxResults(1).nextToken(page.nextToken()));
            assertEquals(second, next.dashboardSummaryList().getFirst().dashboardId());
            assertThrows(InvalidNextTokenException.class, () -> client.searchDashboards(request -> request.awsAccountId(ACCOUNT).filters(filters).nextToken("invalid")));
            assertEquals(List.of(dataSetArn), client.describeDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(first)).dashboard().version().dataSetArns());
            for (long lifetime : List.of(14L, 601L, 4294967311L, Long.MAX_VALUE)) {
                SessionLifetimeInMinutesInvalidException error = assertThrows(SessionLifetimeInMinutesInvalidException.class,
                        () -> client.generateEmbedUrlForRegisteredUser(request -> request.awsAccountId(ACCOUNT).userArn(principal)
                                .sessionLifetimeInMinutes(lifetime).experienceConfiguration(experience -> experience.dashboard(dashboard -> dashboard.initialDashboardId(first)))));
                assertEquals(400, error.statusCode());
            }
            GenerateEmbedUrlForRegisteredUserResponse embed = client.generateEmbedUrlForRegisteredUser(request -> request.awsAccountId(ACCOUNT).userArn(principal)
                    .sessionLifetimeInMinutes(180L).experienceConfiguration(experience -> experience.dashboard(dashboard -> dashboard.initialDashboardId(first))));
            URI generated = URI.create(embed.embedUrl());
            URI local = endpoint.resolve(generated.getRawPath() + "?" + generated.getRawQuery());
            try (HttpClient http = HttpClient.newHttpClient()) {
                HttpResponse<String> content = http.send(HttpRequest.newBuilder(local).GET().build(), HttpResponse.BodyHandlers.ofString());
                assertEquals(200, content.statusCode());
                assertTrue(content.body().contains("Dashboard " + first));
                assertEquals(403, http.send(HttpRequest.newBuilder(local).GET().build(), HttpResponse.BodyHandlers.ofString()).statusCode());
            }
            client.deleteDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(first));
            client.deleteDashboard(request -> request.awsAccountId(ACCOUNT).dashboardId(second));
            client.deleteDataSet(request -> request.awsAccountId(ACCOUNT).dataSetId(dataSet));
            client.deleteDataSource(request -> request.awsAccountId(ACCOUNT).dataSourceId(source));
        }
    }

    @Test
    void responsesSendTheStatusCodeOnlyInTheHttpLine() throws Exception {
        AwsRequestSigner signer = AwsRequestSigner.signedAs(ACCOUNT, "test", "quicksight").inRegion("eu-west-2");
        String id = "wire-" + UUID.randomUUID();
        String namespace = "wire-" + id;
        String principal = "arn:aws:quicksight:eu-west-2:" + ACCOUNT + ":user/" + namespace + "/" + id;
        for (String name : List.of(id, "other-" + id)) {
            assertEquals(201, SignedRestRequests.send(endpoint, signer, "POST",
                    "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/users",
                    "{\"UserName\":\"" + name + "\",\"Email\":\"wire@example.com\",\"IdentityType\":\"QUICKSIGHT\",\"UserRole\":\"READER\"}",
                    "application/json").statusCode());
        }
        assertEquals(List.of("NextToken", "RequestId", "UserList"), members(SignedRestRequests.send(endpoint, signer, "GET",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/users?max-results=1", null, null)));
        assertEquals(List.of("Group", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "POST",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups", "{\"GroupName\":\"ops\"}", "application/json")));
        assertEquals(List.of("GroupList", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "GET",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups", null, null)));
        assertEquals(List.of("Namespaces", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "GET",
                "/accounts/" + ACCOUNT + "/namespaces", null, null)));
        assertEquals(List.of("GroupMember", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "PUT",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups/ops/members/" + id, null, null)));
        assertEquals(List.of("GroupMemberList", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "GET",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups/ops/members", null, null)));
        assertEquals(List.of("RequestId"), members(SignedRestRequests.send(endpoint, signer, "DELETE",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups/ops/members/" + id, null, null)));
        assertEquals(List.of("RequestId"), members(SignedRestRequests.send(endpoint, signer, "DELETE",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/groups/ops", null, null)));
        assertEquals(List.of("Arn", "CreationStatus", "DashboardId", "RequestId", "VersionArn"), members(SignedRestRequests.send(
                endpoint, signer, "POST", "/accounts/" + ACCOUNT + "/dashboards/" + id,
                "{\"Name\":\"Wire\",\"Definition\":{\"Sheets\":[]},\"Permissions\":[{\"Principal\":\"" + principal
                        + "\",\"Actions\":" + VIEWER_JSON + "}]}", "application/json")));
        Response described = SignedRestRequests.send(endpoint, signer, "GET",
                "/accounts/" + ACCOUNT + "/dashboards/" + id, null, null);
        assertEquals(200, described.statusCode());
        assertEquals(List.of("Dashboard", "RequestId"), members(described));
        // A nested Status is part of the resource shape and stays, unlike the request status of the operation.
        assertEquals("CREATION_SUCCESSFUL", described.jsonPath().getString("Dashboard.Version.Status"));
        assertEquals(List.of("RequestId"), members(SignedRestRequests.send(endpoint, signer, "DELETE",
                "/accounts/" + ACCOUNT + "/namespaces/" + namespace + "/users/" + id, null, null)));
        assertEquals(List.of("Arn", "DashboardId", "RequestId"), members(SignedRestRequests.send(endpoint, signer, "DELETE",
                "/accounts/" + ACCOUNT + "/dashboards/" + id, null, null)));
    }

    private static List<String> members(Response response) {
        Map<String, Object> body = response.jsonPath().getMap("$");
        List<String> members = new ArrayList<>(body.keySet());
        members.sort(Comparator.naturalOrder());
        return members;
    }
}

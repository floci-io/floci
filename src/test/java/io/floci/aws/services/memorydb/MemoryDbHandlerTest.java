package io.floci.aws.services.memorydb;

import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.memorydb.model.Acl;
import io.floci.aws.services.memorydb.model.AuthMode;
import io.floci.aws.services.memorydb.model.Cluster;
import io.floci.aws.services.memorydb.model.ClusterStatus;
import io.floci.aws.services.memorydb.model.Endpoint;
import io.floci.aws.services.memorydb.model.User;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MemoryDbHandlerTest {

    private MemoryDbService service;
    private MemoryDbHandler handler;
    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void setUp() {
        service = mock(MemoryDbService.class);
        handler = new MemoryDbHandler(service, mock(MemoryDbGroupService.class), objectMapper);
        when(service.createCluster(any(), any())).thenAnswer(inv -> {
            Cluster spec = inv.getArgument(0);
            spec.setStatus(ClusterStatus.AVAILABLE);
            spec.setClusterEndpoint(new Endpoint("localhost", 6400));
            spec.setCreatedAt(Instant.now());
            return spec;
        });
        when(service.clustersUsingAcl(any())).thenReturn(List.of());
        when(service.aclNamesForUser(any())).thenReturn(List.of());
    }

    @Test
    void createClusterPropagatesAclNameToSpec() throws Exception {
        JsonNode request = objectMapper.readTree(
                "{\"ClusterName\":\"secure\",\"ACLName\":\"app-acl\"}");

        handler.handle("CreateCluster", request, "us-east-1");

        ArgumentCaptor<Cluster> captor = ArgumentCaptor.forClass(Cluster.class);
        verify(service).createCluster(captor.capture(), eq("us-east-1"));
        assertEquals("app-acl", captor.getValue().getAclName());
    }

    /** TLSEnabled is read as IAM reads {@code memorydb:TLSEnabled}: {@code "TRUE"} is true, a number is refused. */
    @Test
    void createClusterReadsTlsEnabledAsIamReadsIt() throws Exception {
        handler.handle("CreateCluster", objectMapper.readTree(
                "{\"ClusterName\":\"tls\",\"ACLName\":\"open-access\",\"TLSEnabled\":\"TRUE\"}"), "us-east-1");
        ArgumentCaptor<Cluster> captor = ArgumentCaptor.forClass(Cluster.class);
        verify(service).createCluster(captor.capture(), eq("us-east-1"));
        assertTrue(captor.getValue().isTlsEnabled());

        Response refused = handler.handle("CreateCluster", objectMapper.readTree(
                "{\"ClusterName\":\"tls-number\",\"ACLName\":\"open-access\",\"TLSEnabled\":1}"), "us-east-1");
        assertEquals(400, refused.getStatus());
        AwsErrorResponse error = (AwsErrorResponse) refused.getEntity();
        assertEquals("SerializationException", error.type());
        assertEquals("NUMBER_VALUE can not be converted to a Boolean", error.message());
        verify(service, times(1)).createCluster(any(), any());
    }

    /**
     * A cluster is created with in-transit encryption unless the request turns it off, as the developer guide says of
     * it, "This is enabled by default", and as IAM reads {@code memorydb:TLSEnabled} where the request gives none: a
     * policy allowing only TLS clusters then allows only clusters that have it.
     */
    @Test
    void createClusterEncryptsInTransitUnlessTheRequestTurnsItOff() throws Exception {
        handler.handle("CreateCluster", objectMapper.readTree(
                "{\"ClusterName\":\"absent\",\"ACLName\":\"open-access\"}"), "us-east-1");
        handler.handle("CreateCluster", objectMapper.readTree(
                "{\"ClusterName\":\"null\",\"ACLName\":\"open-access\",\"TLSEnabled\":null}"), "us-east-1");
        handler.handle("CreateCluster", objectMapper.readTree(
                "{\"ClusterName\":\"off\",\"ACLName\":\"open-access\",\"TLSEnabled\":false}"), "us-east-1");
        ArgumentCaptor<Cluster> captor = ArgumentCaptor.forClass(Cluster.class);
        verify(service, times(3)).createCluster(captor.capture(), eq("us-east-1"));
        assertEquals(List.of(true, true, false), captor.getAllValues().stream().map(Cluster::isTlsEnabled).toList());
    }

    /**
     * An operation MemoryDB's model has and Floci does not serve is answered as unknown whatever its body holds, before
     * the body is checked against the model: DescribeEngineVersions with a number for a boolean.
     */
    @Test
    void anOperationNotServedIsUnknownWhateverItsBodyHolds() throws Exception {
        Response response = handler.handle("DescribeEngineVersions",
                objectMapper.readTree("{\"DefaultOnly\":1}"), "us-east-1");
        assertEquals(400, response.getStatus());
        AwsErrorResponse error = (AwsErrorResponse) response.getEntity();
        assertEquals("UnknownOperationException", error.type());
        assertEquals("Operation DescribeEngineVersions is not supported.", error.message());
    }

    @Test
    void createUserParsesAuthenticationMode() throws Exception {
        when(service.createUser(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        JsonNode request = objectMapper.readTree(
                "{\"UserName\":\"app-user\","
                        + "\"AccessString\":\"on ~* +@all\","
                        + "\"AuthenticationMode\":{\"Type\":\"password\",\"Passwords\":[\"s3cret\"]}}");

        Response response = handler.handle("CreateUser", request, "us-east-1");
        assertEquals(200, response.getStatus());

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(service).createUser(captor.capture(), eq("us-east-1"));
        User spec = captor.getValue();
        assertEquals("app-user", spec.getName());
        assertEquals(AuthMode.PASSWORD, spec.getAuthMode());
        assertEquals(List.of("s3cret"), spec.getPasswords());
    }

    @Test
    void createAclParsesUserNames() throws Exception {
        when(service.createAcl(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        JsonNode request = objectMapper.readTree(
                "{\"ACLName\":\"app-acl\",\"UserNames\":[\"app-user\"]}");

        Response response = handler.handle("CreateACL", request, "us-east-1");
        assertEquals(200, response.getStatus());

        ArgumentCaptor<Acl> captor = ArgumentCaptor.forClass(Acl.class);
        verify(service).createAcl(captor.capture(), eq("us-east-1"));
        assertEquals(List.of("app-user"), captor.getValue().getUserNames());
    }

    @Test
    void createUserAndAclReadTags() throws Exception {
        when(service.createUser(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        when(service.createAcl(any(), any())).thenAnswer(inv -> inv.getArgument(0));
        String tags = "\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]";

        handler.handle("CreateUser", objectMapper.readTree(
                "{\"UserName\":\"tag-user\",\"AccessString\":\"on ~* +@all\","
                        + "\"AuthenticationMode\":{\"Type\":\"iam\"}," + tags + "}"), "us-east-1");
        handler.handle("CreateACL", objectMapper.readTree(
                "{\"ACLName\":\"tag-acl\",\"UserNames\":[\"default\"]," + tags + "}"), "us-east-1");

        ArgumentCaptor<User> user = ArgumentCaptor.forClass(User.class);
        verify(service).createUser(user.capture(), eq("us-east-1"));
        assertEquals(Map.of("team", "red"), user.getValue().getTags());
        ArgumentCaptor<Acl> acl = ArgumentCaptor.forClass(Acl.class);
        verify(service).createAcl(acl.capture(), eq("us-east-1"));
        assertEquals(Map.of("team", "red"), acl.getValue().getTags());
    }

    @Test
    void unknownOperationReturns400() throws Exception {
        JsonNode request = objectMapper.readTree("{}");
        Response response = handler.handle("Bogus", request, "us-east-1");
        assertEquals(400, response.getStatus());
    }

    @Test
    void describeClustersPagesByMaxResultsAndNextToken() throws Exception {
        List<Cluster> clusters = List.of(cluster("a"), cluster("b"), cluster("c"));
        when(service.describeClusters(any(), eq("us-east-1"))).thenReturn(clusters);

        JsonNode first = body(handler.handle("DescribeClusters",
                objectMapper.readTree("{\"MaxResults\":2}"), "us-east-1"));
        assertThat(names(first, "Clusters"), is(List.of("a", "b")));
        String token = first.path("NextToken").asString();

        JsonNode second = body(handler.handle("DescribeClusters",
                objectMapper.readTree("{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}"), "us-east-1"));
        assertThat(names(second, "Clusters"), is(List.of("c")));
        assertThat(second.has("NextToken"), is(false));
    }

    @Test
    void describeUsersPagesByMaxResultsAndNextToken() throws Exception {
        when(service.describeUsers(any(), eq("us-east-1"))).thenReturn(List.of(user("a"), user("b"), user("c")));

        JsonNode first = body(handler.handle("DescribeUsers",
                objectMapper.readTree("{\"MaxResults\":2}"), "us-east-1"));
        assertThat(names(first, "Users"), is(List.of("a", "b")));
        String token = first.path("NextToken").asString();

        JsonNode second = body(handler.handle("DescribeUsers",
                objectMapper.readTree("{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}"), "us-east-1"));
        assertThat(names(second, "Users"), is(List.of("c")));
        assertThat(second.has("NextToken"), is(false));
    }

    @Test
    void describeAclsPagesByMaxResultsAndNextToken() throws Exception {
        when(service.describeAcls(any(), eq("us-east-1"))).thenReturn(List.of(acl("a"), acl("b"), acl("c")));

        JsonNode first = body(handler.handle("DescribeACLs",
                objectMapper.readTree("{\"MaxResults\":2}"), "us-east-1"));
        assertThat(names(first, "ACLs"), is(List.of("a", "b")));
        String token = first.path("NextToken").asString();

        JsonNode second = body(handler.handle("DescribeACLs",
                objectMapper.readTree("{\"MaxResults\":2,\"NextToken\":\"" + token + "\"}"), "us-east-1"));
        assertThat(names(second, "ACLs"), is(List.of("c")));
        assertThat(second.has("NextToken"), is(false));
    }

    @Test
    void describeClustersPagesAtOneHundredByDefaultAndCapsLargerMaxResults() throws Exception {
        List<Cluster> clusters = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            clusters.add(cluster(String.format("c%03d", i)));
        }
        when(service.describeClusters(any(), eq("us-east-1"))).thenReturn(clusters);

        for (String request : List.of("{}", "{\"MaxResults\":500}")) {
            JsonNode first = body(handler.handle("DescribeClusters", objectMapper.readTree(request), "us-east-1"));
            assertEquals(100, names(first, "Clusters").size());
            String token = first.path("NextToken").asString();

            JsonNode second = body(handler.handle("DescribeClusters",
                    objectMapper.readTree("{\"NextToken\":\"" + token + "\"}"), "us-east-1"));
            assertThat(names(second, "Clusters"), is(List.of("c100")));
            assertThat(second.has("NextToken"), is(false));
        }
    }

    @Test
    void describeClustersRefusesATokenFromAnotherOperation() throws Exception {
        when(service.describeClusters(any(), eq("us-east-1"))).thenReturn(List.of(cluster("a"), cluster("b")));
        when(service.describeUsers(any(), eq("us-east-1"))).thenReturn(List.of(user("a"), user("b")));
        String userToken = body(handler.handle("DescribeUsers",
                objectMapper.readTree("{\"MaxResults\":1}"), "us-east-1")).path("NextToken").asString();

        Response response = handler.handle("DescribeClusters",
                objectMapper.readTree("{\"NextToken\":\"" + userToken + "\"}"), "us-east-1");

        assertEquals(400, response.getStatus());
        assertEquals("InvalidParameterValueException", ((AwsErrorResponse) response.getEntity()).type());
    }

    @Test
    void describeUsersChecksPagingBeforeLookingTheNameUp() throws Exception {
        when(service.describeUsers(eq("missing"), eq("us-east-1")))
                .thenThrow(new AwsException("UserNotFoundFault", "User not found.", 400));

        Response response = handler.handle("DescribeUsers",
                objectMapper.readTree("{\"UserName\":\"missing\",\"MaxResults\":0}"), "us-east-1");

        assertEquals(400, response.getStatus());
        assertEquals("InvalidParameterValueException", ((AwsErrorResponse) response.getEntity()).type());
    }

    @Test
    void describeUsersRefusesATokenIssuedForAnotherNameFilter() throws Exception {
        when(service.describeUsers(any(), eq("us-east-1"))).thenReturn(List.of(user("a"), user("b")));
        String token = body(handler.handle("DescribeUsers",
                objectMapper.readTree("{\"MaxResults\":1}"), "us-east-1")).path("NextToken").asString();

        Response response = handler.handle("DescribeUsers",
                objectMapper.readTree("{\"UserName\":\"a\",\"NextToken\":\"" + token + "\"}"), "us-east-1");

        assertEquals(400, response.getStatus());
    }

    @Test
    void describeClustersRefusesAMaxResultsBelowOne() throws Exception {
        when(service.describeClusters(any(), eq("us-east-1"))).thenReturn(List.of(cluster("a")));

        Response response = handler.handle("DescribeClusters",
                objectMapper.readTree("{\"MaxResults\":0}"), "us-east-1");

        assertEquals(400, response.getStatus());
        assertEquals("InvalidParameterValueException", ((AwsErrorResponse) response.getEntity()).type());
    }

    private static Cluster cluster(String name) {
        Cluster cluster = new Cluster();
        cluster.setName(name);
        cluster.setStatus(ClusterStatus.AVAILABLE);
        cluster.setClusterEndpoint(new Endpoint("localhost", 6400));
        cluster.setCreatedAt(Instant.now());
        return cluster;
    }

    private static User user(String name) {
        User user = new User();
        user.setName(name);
        user.setAuthMode(AuthMode.PASSWORD);
        return user;
    }

    private static Acl acl(String name) {
        Acl acl = new Acl();
        acl.setName(name);
        return acl;
    }

    private static JsonNode body(Response response) {
        return (JsonNode) response.getEntity();
    }

    private static List<String> names(JsonNode body, String member) {
        List<String> names = new ArrayList<>();
        for (JsonNode node : body.path(member)) {
            names.add(node.path("Name").asString());
        }
        return names;
    }
}

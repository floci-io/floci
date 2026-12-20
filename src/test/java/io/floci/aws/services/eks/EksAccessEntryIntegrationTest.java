package io.floci.aws.services.eks;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EksRequests.eks;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

@QuarkusTest
class EksAccessEntryIntegrationTest {

    private static final String REGION = "us-east-1";

    @Test
    void nodeEntryRoundTripUsesJsonAndEncodedPrincipalPaths() {
        String account = "135791357913";
        String name = "entries-" + UUID.randomUUID().toString().substring(0, 8);
        String role = "worker-" + name;
        String principal = "arn:aws:iam::" + account + ":role/path/" + role;
        String path = "/clusters/" + name + "/access-entries";
        String entryPath = path + "/" + URLEncoder.encode(principal, StandardCharsets.UTF_8);
        given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", role).formParam("Path", "/path/")
                .formParam("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT).post("/").then().statusCode(200);
        createCluster(account, name, "API");
        try {
            Map<String, Object> request = Map.of("principalArn", principal, "type", "EC2_LINUX",
                    "tags", Map.of("team", "platform"), "clientRequestToken", "retry-token");
            String arn = eks(account, REGION)
                    .body(request).post(path).then().statusCode(200)
                    .body("accessEntry.username", equalTo("system:node:{{EC2PrivateDNSName}}"))
                    .body("accessEntry.createdAt", instanceOf(Number.class))
                    .body("accessEntry.tags.team", equalTo("platform"))
                    .body("accessEntry.principalId", nullValue())
                    .extract().path("accessEntry.accessEntryArn");
            eks(account, REGION)
                    .body(request).post(path).then().statusCode(200)
                    .body("accessEntry.accessEntryArn", equalTo(arn));
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(entryPath).then().statusCode(200).contentType(containsString("application/json"))
                    .body("accessEntry.principalArn", equalTo(principal));
            eks(account, REGION).get(path).then().statusCode(200)
                    .body("accessEntries", contains(principal)).body("nextToken", nullValue());
            eks("246802468024", REGION).get(path).then().statusCode(404);
            eks(account, REGION).urlEncodingEnabled(false)
                    .delete(entryPath).then().statusCode(200).body(equalTo("{}"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(entryPath).then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            eks(account, REGION)
                    .body(request).post(path).then().statusCode(200);
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
            createCluster(account, name, "API");
            eks(account, REGION).get(path).then().statusCode(200)
                    .body("accessEntries", empty());
        } finally {
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
            given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/").then().statusCode(200);
        }
    }

    @Test
    void accessPoliciesRouteToEksWithEncodedPrincipalAndPolicyArns() {
        String account = "135791357913";
        String name = "policies-" + UUID.randomUUID().toString().substring(0, 8);
        String role = "admin-" + name;
        String principal = "arn:aws:iam::" + account + ":role/path/" + role;
        String policy = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSClusterAdminPolicy";
        String entryPath = "/clusters/" + name + "/access-entries/" + URLEncoder.encode(principal, StandardCharsets.UTF_8);
        String policiesPath = entryPath + "/access-policies";
        given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", role).formParam("Path", "/path/")
                .formParam("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT).post("/").then().statusCode(200);
        createCluster(account, name, "API");
        try {
            eks(account, REGION)
                    .body(Map.of("principalArn", principal)).post("/clusters/" + name + "/access-entries")
                    .then().statusCode(200);
            eks(account, REGION)
                    .urlEncodingEnabled(false)
                    .body(Map.of("policyArn", policy, "accessScope", Map.of("type", "cluster")))
                    .post(policiesPath).then().statusCode(200).contentType(containsString("application/json"))
                    .body("clusterName", equalTo(name)).body("principalArn", equalTo(principal))
                    .body("associatedAccessPolicy.policyArn", equalTo(policy))
                    .body("associatedAccessPolicy.accessScope.type", equalTo("cluster"))
                    .body("associatedAccessPolicy.accessScope.namespaces", empty())
                    .body("associatedAccessPolicy.associatedAt", instanceOf(Number.class))
                    .body("associatedAccessPolicy.modifiedAt", instanceOf(Number.class));
            String view = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
            eks(account, REGION)
                    .urlEncodingEnabled(false)
                    .body(Map.of("policyArn", view, "accessScope",
                            Map.of("type", "namespace", "namespaces", List.of("dev-*", "payments"))))
                    .post(policiesPath).then().statusCode(200)
                    .body("associatedAccessPolicy.accessScope.type", equalTo("namespace"))
                    .body("associatedAccessPolicy.accessScope.namespaces", contains("dev-*", "payments"));
            eks(account, REGION).queryParam("associatedPolicyArn", view)
                    .get("/clusters/" + name + "/access-entries").then().statusCode(200)
                    .body("accessEntries", contains(principal));
            eks(account, REGION)
                    .queryParam("associatedPolicyArn", "arn:aws:eks::aws:cluster-access-policy/AmazonEKSEditPolicy")
                    .get("/clusters/" + name + "/access-entries").then().statusCode(200)
                    .body("accessEntries", empty());
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(policiesPath).then().statusCode(200)
                    .body("clusterName", equalTo(name)).body("principalArn", equalTo(principal))
                    .body("associatedAccessPolicies.policyArn", contains(policy, view))
                    .body("associatedAccessPolicies[1].accessScope.namespaces", contains("dev-*", "payments"))
                    .body("nextToken", nullValue());
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(entryPath).then().statusCode(200).body("accessEntry.principalArn", equalTo(principal));
            eks(account, REGION).urlEncodingEnabled(false)
                    .delete(policiesPath + "/" + URLEncoder.encode(policy, StandardCharsets.UTF_8))
                    .then().statusCode(200).body(equalTo("{}"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .delete(policiesPath + "/" + URLEncoder.encode(policy, StandardCharsets.UTF_8))
                    .then().statusCode(200).body(equalTo("{}"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(policiesPath).then().statusCode(200).body("associatedAccessPolicies.policyArn", contains(view));
            eks(account, REGION)
                    .urlEncodingEnabled(false)
                    .body(Map.of("policyArn", policy, "accessScope", Map.of("type", "namespace")))
                    .post(policiesPath).then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .delete(entryPath).then().statusCode(200);
        } finally {
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
            given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/").then().statusCode(200);
        }
    }

    @Test
    void updateAccessEntryChangesGroupsAndUsernameOnTheEncodedPrincipalPath() {
        String account = "135791357913";
        String name = "update-" + UUID.randomUUID().toString().substring(0, 8);
        String role = "dev-" + name;
        String principal = "arn:aws:iam::" + account + ":role/path/" + role;
        String path = "/clusters/" + name + "/access-entries";
        String entryPath = path + "/" + URLEncoder.encode(principal, StandardCharsets.UTF_8);
        String view = "arn:aws:eks::aws:cluster-access-policy/AmazonEKSViewPolicy";
        createRole(account, role, "/path/");
        createCluster(account, name, "API");
        try {
            String arn = eks(account, REGION)
                    .body(Map.of("principalArn", principal, "username", "alice", "kubernetesGroups", List.of("readers"),
                            "tags", Map.of("team", "platform")))
                    .post(path).then().statusCode(200).extract().path("accessEntry.accessEntryArn");
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("username", "bob", "kubernetesGroups", List.of("writers", "auditors"),
                            "clientRequestToken", "retry"))
                    .post(entryPath).then().statusCode(200).contentType(containsString("application/json"))
                    .body("accessEntry.accessEntryArn", equalTo(arn))
                    .body("accessEntry.clusterName", equalTo(name))
                    .body("accessEntry.principalArn", equalTo(principal))
                    .body("accessEntry.type", equalTo("STANDARD"))
                    .body("accessEntry.username", equalTo("bob"))
                    .body("accessEntry.kubernetesGroups", contains("writers", "auditors"))
                    .body("accessEntry.tags.team", equalTo("platform"))
                    .body("accessEntry.modifiedAt", instanceOf(Number.class));
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(entryPath).then().statusCode(200)
                    .body("accessEntry.username", equalTo("bob"))
                    .body("accessEntry.kubernetesGroups", contains("writers", "auditors"));
            // A member the request leaves out goes back to its default: the generated username, no groups.
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("kubernetesGroups", List.of("readers")))
                    .post(entryPath).then().statusCode(200)
                    .body("accessEntry.username", endsWith(":assumed-role/" + role + "/{{SessionName}}"))
                    .body("accessEntry.kubernetesGroups", contains("readers"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("username", "carol"))
                    .post(entryPath).then().statusCode(200)
                    .body("accessEntry.username", equalTo("carol"))
                    .body("accessEntry.kubernetesGroups", empty());
            // The update route must not take the POST that associates an access policy with the same entry.
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("policyArn", view, "accessScope", Map.of("type", "cluster")))
                    .post(entryPath + "/access-policies").then().statusCode(200)
                    .body("associatedAccessPolicy.policyArn", equalTo(view));
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("username", "system:admin"))
                    .post(entryPath).then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .body(Map.of("kubernetesGroups", List.of("writers")))
                    .post(path + "/" + URLEncoder.encode(principal + "-absent", StandardCharsets.UTF_8))
                    .then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
        } finally {
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
            deleteRole(account, role);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"abc", "1.5", "2147483648", "0", "-1", "101"})
    void invalidMaxResultsReturnsAwsJsonError(String maxResults) {
        String account = "135791357913";
        String name = "pagination-" + UUID.randomUUID().toString().substring(0, 8);
        createCluster(account, name, "API");
        try {
            eks(account, REGION).queryParam("maxResults", maxResults)
                    .get("/clusters/" + name + "/access-entries").then().statusCode(400)
                    .contentType(containsString("application/json"))
                    .body("__type", equalTo("InvalidParameterException"))
                    .body("message", not(emptyOrNullString()));
        } finally {
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
        }
    }

    @Test
    void configMapModeRejectsEntriesAndUnknownModeIsRejectedAtCreate() {
        String name = "config-" + UUID.randomUUID().toString().substring(0, 8);
        String account = "135791357913";
        createCluster(account, name, "CONFIG_MAP");
        try {
            eks(account, REGION)
                    .get("/clusters/" + name + "/access-entries").then().statusCode(400)
                    .body("__type", equalTo("InvalidRequestException"));
            eks(account, REGION)
                    .body(Map.of("name", name + "-invalid", "accessConfig", Map.of("authenticationMode", "invalid")))
                    .post("/clusters").then().statusCode(400).body("__type", equalTo("InvalidParameterException"));
        } finally {
            eks(account, REGION).delete("/clusters/" + name)
                    .then().statusCode(200);
        }
    }

    @Test
    void aPrincipalWithAnAccessPoliciesPathSegmentKeepsItsEntryRoutes() {
        // An IAM path or role name may be access-policies. Sent as the SDK sends it, %2F and all, such an entry
        // is still read and deleted as an entry, never as one of a shorter principal's access policies.
        String account = "135791357913";
        String name = "odd-" + UUID.randomUUID().toString().substring(0, 8);
        String runner = "runner-" + name;
        String midPath = "arn:aws:iam::" + account + ":role/ci/access-policies/" + runner;
        String named = "arn:aws:iam::" + account + ":role/" + name + "/access-policies";
        String path = "/clusters/" + name + "/access-entries";
        createRole(account, runner, "/ci/access-policies/");
        createRole(account, "access-policies", "/" + name + "/");
        createCluster(account, name, "API");
        try {
            for (String principal : List.of(midPath, named)) {
                String entryPath = path + "/" + URLEncoder.encode(principal, StandardCharsets.UTF_8);
                eks(account, REGION)
                        .body(Map.of("principalArn", principal)).post(path).then().statusCode(200);
                eks(account, REGION).urlEncodingEnabled(false)
                        .get(entryPath).then().statusCode(200).body("accessEntry.principalArn", equalTo(principal));
                eks(account, REGION).urlEncodingEnabled(false)
                        .get(entryPath + "/access-policies").then().statusCode(200)
                        .body("principalArn", equalTo(principal)).body("associatedAccessPolicies", empty());
                eks(account, REGION).urlEncodingEnabled(false)
                        .delete(entryPath).then().statusCode(200).body(equalTo("{}"));
                eks(account, REGION).urlEncodingEnabled(false)
                        .get(entryPath).then().statusCode(404).body("__type", equalTo("ResourceNotFoundException"));
            }
            // Unencoded, the slashes are the router's: a DELETE is a disassociate only when what follows
            // access-policies is a cluster access policy ARN, so this one still deletes the entry.
            eks(account, REGION)
                    .body(Map.of("principalArn", midPath)).post(path).then().statusCode(200);
            eks(account, REGION).urlEncodingEnabled(false)
                    .delete(path + "/" + midPath).then().statusCode(200).body(equalTo("{}"));
            eks(account, REGION).urlEncodingEnabled(false)
                    .get(path + "/" + URLEncoder.encode(midPath, StandardCharsets.UTF_8)).then().statusCode(404);
        } finally {
            eks(account, REGION).delete("/clusters/" + name).then().statusCode(200);
            deleteRole(account, runner);
            deleteRole(account, "access-policies");
        }
    }

    /**
     * EKS makes the node role's EC2 entry with AmazonEKSAutoNodePolicy when Auto Mode compute is on (measured): at
     * create, when an update turns compute on, and when a cluster with compute on leaves CONFIG_MAP.
     */
    @ParameterizedTest
    @ValueSource(strings = {"create", "update", "authentication"})
    void anAutoModeClustersNodeRoleGetsItsEc2EntryWithTheAutoNodePolicy(String when) {
        String account = "357913579135";
        String name = "auto-node-" + UUID.randomUUID().toString().substring(0, 8);
        String role = "node-" + name;
        String principal = "arn:aws:iam::" + account + ":role/" + role;
        String autoMode = """
                "computeConfig":{"enabled":true,"nodePools":["general-purpose","system"],"nodeRoleArn":"%s"},
                "storageConfig":{"blockStorage":{"enabled":true}},
                "kubernetesNetworkConfig":{"elasticLoadBalancing":{"enabled":true}}""".formatted(principal);
        createRole(account, role, "/");
        try {
            String mode = "authentication".equals(when) ? "CONFIG_MAP" : "API";
            eks(account, REGION).body("""
                    {"name":"%s","roleArn":"arn:aws:iam::%s:role/cluster","accessConfig":{"authenticationMode":"%s"}%s}"""
                    .formatted(name, account, mode, "update".equals(when) ? "" : "," + autoMode))
                    .post("/clusters").then().statusCode(200);
            if ("update".equals(when)) {
                eks(account, REGION).get("/clusters/" + name + "/access-entries").then().statusCode(200)
                        .body("accessEntries", empty());
                eks(account, REGION).body("{" + autoMode + "}").post("/clusters/" + name + "/update-config").then()
                        .statusCode(200);
            }
            if ("authentication".equals(when)) {
                eks(account, REGION).body("{\"accessConfig\":{\"authenticationMode\":\"API_AND_CONFIG_MAP\"}}")
                        .post("/clusters/" + name + "/update-config").then().statusCode(200);
            }
            String entryPath = "/clusters/" + name + "/access-entries/" + URLEncoder.encode(principal, StandardCharsets.UTF_8);

            eks(account, REGION).get("/clusters/" + name + "/access-entries").then().statusCode(200)
                    .body("accessEntries", contains(principal));
            eks(account, REGION).urlEncodingEnabled(false).get(entryPath).then().statusCode(200)
                    .body("accessEntry.type", equalTo("EC2"))
                    .body("accessEntry.username", equalTo("system:node:{{SessionName}}"))
                    .body("accessEntry.kubernetesGroups", contains("system:nodes"));
            eks(account, REGION).urlEncodingEnabled(false).get(entryPath + "/access-policies").then().statusCode(200)
                    .body("associatedAccessPolicies.policyArn",
                            contains("arn:aws:eks::aws:cluster-access-policy/AmazonEKSAutoNodePolicy"))
                    .body("associatedAccessPolicies[0].accessScope.type", equalTo("cluster"));
        } finally {
            eks(account, REGION).delete("/clusters/" + name);
            deleteRole(account, role);
        }
    }

    private static void createRole(String account, String role, String rolePath) {
        given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateRole").formParam("RoleName", role).formParam("Path", rolePath)
                .formParam("AssumeRolePolicyDocument", EMPTY_POLICY_DOCUMENT).post("/").then().statusCode(200);
    }

    private static void deleteRole(String account, String role) {
        given().header("Authorization", auth(account, "iam")).contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteRole").formParam("RoleName", role).post("/").then().statusCode(200);
    }

    private static void createCluster(String account, String name, String mode) {
        eks(account, REGION)
                .body(Map.of("name", name, "roleArn", "arn:aws:iam::" + account + ":role/cluster",
                        "accessConfig", Map.of("authenticationMode", mode, "bootstrapClusterCreatorAdminPermissions", false)))
                .post("/clusters").then().statusCode(200)
                .body("cluster.accessConfig.authenticationMode", equalTo(mode))
                .body("cluster.accessConfig.bootstrapClusterCreatorAdminPermissions", equalTo(false));
    }
}

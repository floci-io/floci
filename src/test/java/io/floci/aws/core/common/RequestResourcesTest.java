package io.floci.aws.core.common;

import io.floci.aws.services.ec2.model.NetworkInterface;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Volume;
import io.floci.aws.testing.MockQueryRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** How {@link RequestResources} builds the ARNs of the resources a request names. */
class RequestResourcesTest {

    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final String MACHINE = "arn:aws:states:us-east-1:000000000000:stateMachine:orders";
    private static final RegionResolver US_EAST_1 = new RegionResolver("us-east-1", "000000000000");

    /** EventBridge as it answers the reader: the Region's default bus, {@code event-bus/default}. */
    private static final StoredResourceArns EVENTS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "events";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Optional<String> findDefault(String type, String region) {
            return "event-bus".equals(type) ? Optional.of("arn:aws:events:" + region + ":000000000000:event-bus/default")
                    : Optional.empty();
        }
    };

    @Test
    void theActionARequestIsCheckedAsOnALayerItGivesIsTheOneTheTableGivesTheLayerVersionType() {
        assertEquals(Optional.of("lambda:GetLayerVersion"),
                RequestResources.actionCheckedOn("lambda", "arn:aws:lambda:us-east-1:111111111111:layer:shared:3"));
        assertTrue(RequestResources.actionCheckedOn("lambda", "arn:aws:s3:::bucket").isEmpty());
        assertTrue(RequestResources.actionCheckedOn("sqs", "arn:aws:lambda:us-east-1:111111111111:layer:shared:3")
                .isEmpty());
    }

    /**
     * A batch whose request names its tables by the keys of {@code RequestItems}, each entry a table's request, is
     * one the table fills a resource's name from a map's keys for; a request naming its resources in a field of a map's
     * values (Fault Injection Service's {@code actions{}.actionId}), or in a member of its own, is not.
     */
    @Test
    void anOperationNamingItsResourcesByAMapsKeysIsOneEachEntryOfWhichIsARequest() {
        assertTrue(RequestResources.namedByMapKeys("dynamodb:BatchGetItem"));
        assertTrue(RequestResources.namedByMapKeys("dynamodb:BatchWriteItem"));
        assertFalse(RequestResources.namedByMapKeys("fis:CreateExperimentTemplate"));
        assertFalse(RequestResources.namedByMapKeys("dynamodb:GetItem"));
        assertFalse(RequestResources.namedByMapKeys("es:CreateDomain"));
        assertFalse(RequestResources.namedByMapKeys("dynamodb:NoSuchOperation"));
    }

    /**
     * The members the table fills an operation's resources from name what it acts on: the map whose keys name a
     * batch's tables, the one member a request's every resource named by name is filled from (a query's index as well
     * as its table, a new table beside the source its ARN names whole), and the one member of a transaction's part
     * checked as an action, within the part. None where its resources share no such member, or are named by ARN alone,
     * a statement's request included.
     */
    @Test
    void aResourceLiesInTheResourceOfATypeWhoseVariablesItsFormatGives() {
        String table = "arn:aws:dynamodb:us-east-1:111122223333:table/orders";
        RequestResources.Within within = new RequestResources.Within(table, Map.of("Partition", "aws",
                "Region", "us-east-1", "Account", "111122223333", "TableName", "orders"));
        assertEquals(Optional.of(within), RequestResources.within(table, "table"));
        assertEquals(Optional.of(within), RequestResources.within(table + "/index/by-date", "table"));
        assertEquals(Optional.of(within), RequestResources.within(table + "/stream/2026-12-26T00:00:00.000", "table"));
        assertEquals(Optional.of(within), RequestResources.within(table + "/backup/01766700000000-abcdefgh", "table"));
        assertEquals(Optional.empty(), RequestResources.within(
                "arn:aws:dynamodb::111122223333:global-table/orders", "table"));
        assertEquals(Optional.empty(), RequestResources.within(table, "no-such-type"));
        assertEquals(Optional.empty(), RequestResources.within("*", "table"));
        assertEquals(Optional.empty(), RequestResources.within("orders", "table"));
    }

    @Test
    void theMembersAnOperationsResourcesAreFilledFromNameWhatItActsOn() {
        assertEquals(Optional.of("RequestItems"), RequestResources.mapKeyedMember("dynamodb:BatchWriteItem"));
        assertEquals(Optional.empty(), RequestResources.mapKeyedMember("dynamodb:GetItem"));
        assertEquals(Optional.of("TableName"), RequestResources.namingMember("dynamodb:GetItem"));
        assertEquals(Optional.of("TableName"), RequestResources.namingMember("dynamodb:Query"));
        assertEquals(Optional.of("TableName"), RequestResources.namingMember("dynamodb:CreateTable"));
        assertEquals(Optional.of("TableName"),
                RequestResources.namingMember("dynamodb:EnableKinesisStreamingDestination"));
        assertEquals(Optional.empty(), RequestResources.namingMember("dynamodb:TagResource"));
        assertEquals(Optional.empty(), RequestResources.namingMember("dynamodb:BatchGetItem"));
        assertEquals(Optional.empty(), RequestResources.namingMember("dynamodb:ExecuteStatement"));
        assertEquals(Optional.empty(), RequestResources.namingMember("dynamodb:NoSuchOperation"));
        assertEquals(Optional.of("TableName"), RequestResources.partNamingMember("dynamodb:TransactWriteItems",
                "dynamodb:ConditionCheckItem"));
        assertEquals(Optional.of("TableName"), RequestResources.partNamingMember("dynamodb:TransactGetItems",
                "dynamodb:GetItem"));
        assertEquals(Optional.empty(), RequestResources.partNamingMember("dynamodb:GetItem", "dynamodb:GetItem"));
    }

    /** A namespace gives the types the Service Reference gives it an ARN format for, and no other's. */
    @Test
    void aNamespaceGivesTheTypesItHasArnFormatsFor() {
        assertTrue(RequestResources.hasTypes("secretsmanager", List.of("Secret")));
        assertTrue(RequestResources.hasTypes("states", List.of("statemachine", "execution")));
        assertFalse(RequestResources.hasTypes("secretsmanager", List.of("Secret", "statemachine")));
        assertFalse(RequestResources.hasTypes("nosuchnamespace", List.of("Secret")));
    }

    /** An ARN is of a type when it fits the type's format; another namespace's, or no type's, it is not. */
    @Test
    void anArnIsOfATypeItsFormatFits() {
        String machine = "arn:aws:states:us-east-1:123456789012:stateMachine:orders";
        assertTrue(RequestResources.isOfType("states", "statemachine", machine));
        assertFalse(RequestResources.isOfType("states", "activity", machine));
        assertFalse(RequestResources.isOfType("lambda", "statemachine", machine));
        assertFalse(RequestResources.isOfType("states", "statemachine", null));
    }

    /**
     * A state machine's version or alias ARN gives the version number or alias name past the state machine's own;
     * the state machine's ARN, another type's or no ARN gives none.
     */
    @Test
    void aVersionOrAliasArnGivesTheQualifierPastItsStateMachine() {
        String machine = "arn:aws:states:us-east-1:123456789012:stateMachine:orders";
        assertEquals("PROD", RequestResources.qualifier("states", "statemachine", machine + ":PROD"));
        assertEquals("3", RequestResources.qualifier("states", "statemachine", machine + ":3"));
        assertNull(RequestResources.qualifier("states", "statemachine", machine));
        assertNull(RequestResources.qualifier("states", "statemachine",
                "arn:aws:states:us-east-1:123456789012:mapRun:orders/run:0123"));
        assertNull(RequestResources.qualifier("states", "statemachine", "PROD"));
        assertNull(RequestResources.qualifier("ssm", "statemachine", machine + ":PROD"));
    }

    /**
     * A check on a type the table checks unqualified names the ARN without its qualifier, as a state machine's version
     * ARN names the state machine; another namespace's type, or none, leaves it as it is.
     */
    @Test
    void anArnIsCheckedAsItsTypeNamesIt() {
        String machine = "arn:aws:states:us-east-1:123456789012:stateMachine:orders";
        assertEquals(machine, RequestResources.checkedAs("states", "statemachine", machine + ":3"));
        assertEquals(machine, RequestResources.checkedAs("states", "statemachine", machine));
        assertEquals(machine + ":3", RequestResources.checkedAs("lambda", "statemachine", machine + ":3"));
        assertNull(RequestResources.checkedAs("states", "statemachine", null));
    }

    /**
     * A member's EC2 Query wire name is the one botocore gives it in that operation: CreateFleet's configs are
     * {@code LaunchTemplateConfigs}, ModifyFleet's, the same list, {@code LaunchTemplateConfig}; none for a member the
     * table reads nothing of.
     */
    @Test
    void aMembersEc2WireNameIsTheOneBotocoreGivesItInItsOperation() {
        assertEquals(Optional.of("LaunchTemplateConfigs"),
                RequestResources.ec2WireName("ec2:CreateFleet", "LaunchTemplateConfigs"));
        assertEquals(Optional.of("LaunchTemplateConfig"),
                RequestResources.ec2WireName("ec2:ModifyFleet", "LaunchTemplateConfigs"));
        assertEquals(Optional.empty(), RequestResources.ec2WireName("ec2:CreateFleet", "TargetCapacitySpecification"));
        assertEquals(Optional.empty(), RequestResources.ec2WireName("ec2:NoSuchOperation", "LaunchTemplateConfigs"));
    }

    /**
     * The ARN a request names fills each variable of its type's format with the request's value, an empty one
     * included, as an npm package with no scope "has the empty string for the namespace field"; and names nothing when
     * the request leaves a variable out or the table has no such type, rather than every resource.
     */
    @Test
    void aNamedArnFillsEveryVariableOfItsTypesFormat() {
        Map<String, String> npm = Map.of("DomainName", "d", "RepositoryName", "r", "PackageFormat", "npm",
                "PackageNamespace", "", "PackageName", "left-pad");
        assertEquals(Optional.of("arn:aws-cn:codeartifact:cn-north-1:111122223333:package/d/r/npm//left-pad"),
                RequestResources.namedArn("codeartifact", "package", npm, "aws-cn", "cn-north-1", "111122223333"));
        assertEquals(Optional.of("arn:aws:codeartifact:us-east-1:111122223333:repository/d/r"),
                RequestResources.namedArn("codeartifact", "repository", npm, "aws", "us-east-1", "111122223333"));

        Map<String, String> unnamed = new HashMap<>(npm);
        unnamed.remove("PackageName");
        assertEquals(Optional.empty(),
                RequestResources.namedArn("codeartifact", "package", unnamed, "aws", "us-east-1", "111122223333"));
        assertEquals(Optional.empty(),
                RequestResources.namedArn("codeartifact", "unknown", npm, "aws", "us-east-1", "111122223333"));
        assertEquals(Optional.empty(),
                RequestResources.namedArn("unknown", "package", npm, "aws", "us-east-1", "111122223333"));
    }

    @Test
    void sqsGetQueueUrlNamesTheOwnerAndIgnoresAnUnrelatedQueueUrl() {
        String request = """
                {"QueueName":"orders","QueueUrl":"http://localhost/111122223333/decoy",
                 "QueueOwnerAWSAccountId":"111122223333"}
                """;
        assertEquals(List.of("arn:aws:sqs:us-east-1:111122223333:orders"),
                of("sqs:GetQueueUrl", json(request)));
        assertEquals(List.of("arn:aws:sqs:us-east-1:000000000000:orders"),
                of("sqs:CreateQueue", json(request)));
        assertEquals(List.of("arn:aws:sqs:us-east-1:111122223333:orders"),
                of("sqs:GetQueueUrl", form("QueueName=orders&QueueOwnerAWSAccountId=111122223333")));
    }

    @Test
    void sqsQueueOwnerDefaultsToTheCallerAndKeepsTheRequestPartition() {
        for (String request : List.of("{\"QueueName\":\"orders\"}",
                "{\"QueueName\":\"orders\",\"QueueOwnerAWSAccountId\":\"\"}",
                "{\"QueueName\":\"orders\",\"QueueOwnerAWSAccountId\":null}")) {
            assertEquals(List.of("arn:aws:sqs:us-east-1:000000000000:orders"),
                    of("sqs:GetQueueUrl", json(request)));
        }
        assertEquals(List.of("arn:aws-us-gov:sqs:us-gov-west-1:111122223333:orders"),
                RequestResources.of("sqs:GetQueueUrl",
                        form("QueueName=orders&QueueOwnerAWSAccountId=111122223333"),
                        "aws-us-gov", "us-gov-west-1", "000000000000"));
    }

    @Test
    void sqsMalformedOwnerNamesNoResourceForTheHandlerToUse() {
        assertEquals(List.of(), of("sqs:GetQueueUrl",
                form("QueueName=orders&QueueOwnerAWSAccountId=not-an-account")));
        assertEquals(List.of(), of("sqs:GetQueueUrl",
                json("{\"QueueName\":\"orders\",\"QueueOwnerAWSAccountId\":\"not-an-account\"}")));
    }


    @Test
    void detachFindsBothAttachmentEndpointsAndKeepsTypedMissingFallbacks() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        // The reader asks with the members' paths too, which a service finding by the values alone leaves to them.
        when(stored.findByMembers(any(), any(), any(), any())).thenCallRealMethod();
        when(stored.findByMembers("instance", List.of("eni-attach-one"), "us-east-1"))
                .thenReturn(Optional.of(prefix + "instance/i-one"));
        when(stored.findByMembers("network-interface", List.of("eni-attach-one"), "us-east-1"))
                .thenReturn(Optional.of(prefix + "network-interface/eni-one"));
        assertEquals(List.of(prefix + "instance/i-one", prefix + "network-interface/eni-one"),
                of("ec2:DetachNetworkInterface", form("AttachmentId=eni-attach-one"), stored));
        List<String> missing = List.of(prefix + "instance/*", prefix + "network-interface/*");
        assertEquals(missing, of("ec2:DetachNetworkInterface", form("AttachmentId=eni-attach-missing"), stored));
        assertEquals(missing, of("ec2:DetachNetworkInterface", form("AttachmentId=eni-attach-one")));
        assertEquals(missing, of("ec2:DetachNetworkInterface", json("{\"AttachmentId\":\"eni-attach-missing\"}"), stored));
    }

    /**
     * RestoreDBClusterFromSnapshot's {@code SnapshotIdentifier} gives a DB cluster snapshot by its name or its ARN
     * and a DB snapshot by its ARN alone, as its documentation says: a name and a cluster snapshot's ARN name that
     * cluster snapshot, and a DB snapshot's ARN that DB snapshot and no cluster snapshot of a name.
     */
    @Test
    void aClusterRestoreNamesTheClusterSnapshotByNameOrArnAndADbSnapshotByItsArnAlone() {
        String prefix = "arn:aws:rds:us-east-1:000000000000:";
        String restore = "Action=RestoreDBClusterFromSnapshot&DBClusterIdentifier=restored&Engine=aurora-postgresql"
                + "&SnapshotIdentifier=";
        assertEquals(Set.of(prefix + "cluster:restored", prefix + "cluster-snapshot:nightly"),
                Set.copyOf(of("rds:RestoreDBClusterFromSnapshot", form(restore + "nightly"))));
        assertEquals(Set.of(prefix + "cluster:restored", prefix + "cluster-snapshot:nightly"), Set.copyOf(
                of("rds:RestoreDBClusterFromSnapshot", form(restore + prefix + "cluster-snapshot:nightly"))));
        assertEquals(Set.of(prefix + "cluster:restored", prefix + "snapshot:nightly"),
                Set.copyOf(of("rds:RestoreDBClusterFromSnapshot", form(restore + prefix + "snapshot:nightly"))));
    }

    @Test
    void ec2ListsUseSdkWireNamesAndIgnoreForgedQuerySpellings() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        List<String> expected = List.of(prefix + "network-interface/*", prefix + "security-group/sg-one",
                prefix + "security-group/sg-two", prefix + "subnet/subnet-one");
        assertEquals(expected, of("ec2:CreateNetworkInterface", form("Action=CreateNetworkInterface"
                + "&SubnetId=subnet-one&SecurityGroupId.1=sg-one&SecurityGroupId.2=sg-two"
                + "&Groups.member.1=sg-forged&Groups.2=sg-forged&Groups=sg-forged")));
        assertEquals(expected, of("ec2:CreateNetworkInterface", json("""
                {"SubnetId":"subnet-one","Groups":["sg-one","sg-two"]}
                """)));
    }

    /**
     * A Query request sends a list whose members botocore names under that name, as an SDK sends Redshift's
     * {@code SnapshotIdentifierList.String.N}, and each is read as one named under {@code member} is.
     */
    @Test
    void queryListsAreReadUnderTheNameBotocoreGivesTheirMembers() {
        String prefix = "arn:aws:redshift:us-east-1:000000000000:snapshot:*/";
        List<String> expected = List.of(prefix + "snap-a", prefix + "snap-b");
        assertEquals(expected, of("redshift:BatchModifyClusterSnapshots", form("Action=BatchModifyClusterSnapshots"
                + "&SnapshotIdentifierList.String.1=snap-a&SnapshotIdentifierList.String.2=snap-b")));
        assertEquals(expected, of("redshift:BatchModifyClusterSnapshots", form("Action=BatchModifyClusterSnapshots"
                + "&SnapshotIdentifierList.member.1=snap-a&SnapshotIdentifierList.member.2=snap-b")));
    }

    /**
     * GetClusterCredentials is checked as redshift:JoinGroup on each group it lists, and as redshift:CreateClusterUser
     * on its user where it creates it, as its botocore documentation says ("If the DbGroups parameter is specified,
     * the IAM policy must allow the redshift:JoinGroup action with access to the listed dbgroups"); as neither where
     * it lists no group and creates no user.
     */
    @Test
    void getClusterCredentialsIsCheckedAsTheActionsItsDocumentationGivesWhatItAsks() {
        String prefix = "arn:aws:redshift:us-east-1:000000000000:";
        String request = "Action=GetClusterCredentials&ClusterIdentifier=main&DbUser=analyst";
        assertEquals(Map.of("redshift:GetClusterCredentials", List.of(prefix + "dbuser:main/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials", form(request), "aws", "us-east-1",
                        "000000000000", null, Map.of())));
        assertEquals(Map.of("redshift:GetClusterCredentials", List.of(prefix + "dbuser:main/analyst"),
                        "redshift:JoinGroup", List.of(prefix + "dbgroup:main/readers", prefix + "dbgroup:main/admins"),
                        "redshift:CreateClusterUser", List.of(prefix + "dbuser:main/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials", form(request
                        + "&DbGroups.DbGroup.1=readers&DbGroups.DbGroup.2=admins&AutoCreate=true"), "aws",
                        "us-east-1", "000000000000", null, Map.of())));
        // Every group the handler reads is checked: past a gap, bare, in both spellings of one index, at any index.
        assertEquals(Set.of("readers", "ops", "admins", "bare", "late", "zero").stream()
                        .map(group -> prefix + "dbgroup:main/" + group).collect(Collectors.toSet()),
                Set.copyOf(checks(RequestResources.targets("redshift:GetClusterCredentials", form(request
                        + "&DbGroups.DbGroup.1=readers&DbGroups.member.1=ops&DbGroups.DbGroup.3=admins"
                        + "&DbGroups.5=bare&DbGroups.DbGroup.07=late&DbGroups.DbGroup.0=zero"), "aws", "us-east-1",
                        "000000000000", null, Map.of())).get("redshift:JoinGroup")));
        // The handler reads the flag letter case aside, so the check does too.
        assertEquals(Map.of("redshift:GetClusterCredentials", List.of(prefix + "dbuser:main/analyst"),
                        "redshift:CreateClusterUser", List.of(prefix + "dbuser:main/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials", form(request + "&AutoCreate=TRUE"),
                        "aws", "us-east-1", "000000000000", null, Map.of())));
        assertEquals(Map.of("redshift:GetClusterCredentials", List.of(prefix + "dbuser:main/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials", form(request + "&AutoCreate=false"),
                        "aws", "us-east-1", "000000000000", null, Map.of())));
    }

    /**
     * CancelMessageMoveTask names its task by handle alone, and the dead-letter queue it moves messages out of is the
     * task's {@code SourceArn}, as ListMessageMoveTasks describes it: the guide's group of actions on the source queue
     * is each checked there. A handle naming no task names no queue.
     */
    @Test
    void cancellingAMoveTaskIsCheckedOnTheSourceQueueItsDescriptionGives() {
        String queue = "arn:aws:sqs:us-east-1:000000000000:dlq";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.described(eq("TaskHandle"), eq("handle"), eq("SourceArn"), any(), eq("us-east-1")))
                .thenReturn(Optional.of(queue));
        when(stored.described(eq("TaskHandle"), eq("none"), eq("SourceArn"), any(), eq("us-east-1")))
                .thenReturn(Optional.empty());
        Map<String, List<String>> expected = new LinkedHashMap<>();
        for (String action : List.of("sqs:CancelMessageMoveTask", "sqs:ReceiveMessage", "sqs:DeleteMessage",
                "sqs:GetQueueAttributes")) {
            expected.put(action, List.of(queue));
        }
        assertEquals(expected, checks(RequestResources.targets("sqs:CancelMessageMoveTask",
                json("{\"TaskHandle\":\"handle\"}"), "aws", "us-east-1", "000000000000", stored, Map.of())));
        assertTrue(checks(RequestResources.targets("sqs:CancelMessageMoveTask", json("{\"TaskHandle\":\"none\"}"),
                "aws", "us-east-1", "000000000000", stored, Map.of())).values().stream().allMatch(List::isEmpty));
    }

    private static Map<String, List<String>> checks(List<RequestResources.Target> targets) {
        Map<String, List<String>> found = new LinkedHashMap<>();
        targets.forEach(target -> found.computeIfAbsent(target.action(), action -> new ArrayList<>())
                .addAll(target.resources()));
        return found;
    }

    /**
     * A launch is checked on the resources of each type a scenario of RunInstances requires that its service's dry run
     * of the request says it uses, asked once with the request's own parameters: the group it takes, by its id, and,
     * open, the volume it makes; beside those it names. None without a service.
     */
    @Test
    void aLaunchIsCheckedOnTheResourcesItsServiceSaysItUses() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        List<Map<String, String>> asked = new ArrayList<>();
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-default");
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                asked.add(request);
                return new PlannedResources.Plan(List.of(new PlannedResources.Made(new Volume(), false)),
                        List.of(group), List.of());
            }
        };
        String launch = "Action=RunInstances&MinCount=1&MaxCount=1&ImageId=ami-0own";
        assertEquals(List.of("arn:aws:ec2:us-east-1::image/ami-0own", prefix + "instance/*",
                prefix + "security-group/sg-default", prefix + "volume/*"),
                of("ec2:RunInstances", form(launch), stored));
        assertEquals(1, asked.size());
        assertEquals("ami-0own", asked.getFirst().get("ImageId"));
        // No service, nothing beyond what the request names.
        assertEquals(List.of("arn:aws:ec2:us-east-1::image/ami-0own", prefix + "instance/*"),
                of("ec2:RunInstances", form(launch)));
    }

    /**
     * A fleet's launches, as its service's dry run tells them, are each read as RunInstances naming the launch's
     * template reads it: the template's ARN from what names it, read by the members the config names it by, its id or
     * its name, and the resources its image, group and subnet give, from what the launch takes; none of them the
     * request's own. None for an operation whose launches the table checks as no other action, or without a service.
     */
    @Test
    void aFleetsLaunchesAreReadAsRunInstancesNamingTheirTemplates() throws Exception {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        ObjectMapper mapper = new ObjectMapper();
        JsonNode taken = mapper.readTree("""
                {"imageId":"ami-0template","networkInterfaces":[{"deviceIndex":0,"subnetId":"subnet-template"}],
                "securityGroupIds":["sg-template"]}""");
        List<String> asked = new ArrayList<>();
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return "launch-template".equals(type) && names.equals(List.of("web"))
                        ? Optional.of(prefix + "launch-template/lt-0named") : Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                asked.add(operation + " " + region);
                return new PlannedResources.Plan(List.of(), List.of(), List.of(
                        new PlannedResources.Launch(mapper.readTree("""
                                {"launchTemplateId":"lt-0abc","version":"1"}"""), taken, List.of(), List.of()),
                        new PlannedResources.Launch(mapper.readTree("""
                                {"launchTemplateName":"web"}"""), mapper.readTree("{}"), List.of(), List.of())));
            }
        };
        String fleet = "Action=CreateFleet&Type=instant"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-0abc";
        List<RequestResources.Launch> launches = RequestResources.launches("ec2:CreateFleet", form(fleet), "aws",
                "us-east-1", "000000000000", stored);
        assertEquals(List.of("ec2:CreateFleet us-east-1"), asked);
        assertEquals(List.of("ec2:RunInstances", "ec2:RunInstances"),
                launches.stream().map(RequestResources.Launch::action).toList());
        RequestResources.Inheritance first = launches.getFirst().inheritance();
        assertEquals(prefix + "launch-template/lt-0abc", first.thing());
        assertEquals(Set.of("arn:aws:ec2:us-east-1::image/ami-0template", prefix + "security-group/sg-template",
                prefix + "subnet/subnet-template"), first.taken());
        assertEquals(Map.of("ec2:IsLaunchTemplateResource", List.of("true"),
                        "ec2:LaunchTemplate", List.of(prefix + "launch-template/lt-0abc")),
                RequestResources.inheritedKeys("ec2:RunInstances", prefix + "subnet/subnet-template", first));
        assertEquals(prefix + "launch-template/lt-0named", launches.getLast().inheritance().thing());
        assertEquals(Set.of(), launches.getLast().inheritance().taken());
        assertEquals(List.of(), RequestResources.launches("ec2:RunInstances",
                form("Action=RunInstances&LaunchTemplate.LaunchTemplateId=lt-0abc"), "aws", "us-east-1",
                "000000000000", stored));
        assertEquals(List.of(), RequestResources.launches("ec2:CreateFleet", form(fleet), "aws", "us-east-1",
                "000000000000", null));
    }

    /**
     * A fleet's launch is read with what its dry run says it uses beside what it takes, of each type the table's
     * {@code inheritedAs} says it is checked as {@code ec2:RunInstances} on ({@code uses}): the interface and volumes
     * it makes, open, and the group it takes, by its id; not of a type RunInstances' rows read as used that the entry
     * leaves out (a subnet), nor a volume the request's own parameters define (an override's), which is the fleet's
     * own. What it makes travels with it, by type.
     */
    @Test
    void aFleetsLaunchIsReadWithWhatItUsesOfTheTypesItsEntryGives() throws Exception {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        NetworkInterface eni = new NetworkInterface();
        Volume volume = new Volume();
        Volume defined = new Volume();
        SecurityGroup group = new SecurityGroup();
        group.setGroupId("sg-0default");
        Subnet subnet = new Subnet();
        subnet.setSubnetId("subnet-0used");
        PlannedResources.Launch made = new PlannedResources.Launch(new ObjectMapper().readTree("""
                {"launchTemplateId":"lt-0abc"}"""), new ObjectMapper().readTree("{}"),
                List.of(new PlannedResources.Made(eni, false), new PlannedResources.Made(volume, false),
                        new PlannedResources.Made(defined, true)), List.of(group, subnet));
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return new PlannedResources.Plan(made.made(), made.used(), List.of(made));
            }
        };
        List<RequestResources.Launch> launches = RequestResources.launches("ec2:CreateFleet", form(
                "Action=CreateFleet&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-0abc"),
                "aws", "us-east-1", "000000000000", stored);
        assertEquals(List.of(prefix + "network-interface/*", prefix + "security-group/sg-0default",
                prefix + "volume/*"), launches.getFirst().used().stream().sorted().toList());
        assertEquals(Map.of("network-interface", List.of(eni), "volume", List.of(volume)),
                launches.getFirst().made());
        assertEquals(Map.of("ec2:IsLaunchTemplateResource", List.of("true"),
                        "ec2:LaunchTemplate", List.of(prefix + "launch-template/lt-0abc")),
                RequestResources.inheritedKeys("ec2:RunInstances", prefix + "volume/*",
                        launches.getFirst().inheritance()));
        // The fleet's own check of the volumes it uses reads those its parameters define; a launch whose resources no
        // other action checks (RunInstances') reads every volume it makes. A type it neither makes nor uses, none.
        PlannedResources.Plan plan = stored.planned("ec2:CreateFleet", Map.of(), "us-east-1");
        assertEquals(List.of(defined), RequestResources.madeRecords("ec2:CreateFleet", "volume", plan));
        assertEquals(List.of(volume, defined), RequestResources.madeRecords("ec2:RunInstances", "volume", plan));
        assertEquals(List.of(), RequestResources.madeRecords("ec2:CreateFleet", "network-interface", plan));
    }

    /**
     * A launch naming a launch template takes the resources of the template's parameters the service answers it takes,
     * given the request's own parameters: the template's image, key pair, groups, interfaces' subnets and capacity
     * reservation group here, and not the subnet of a request sending its own interface. The template, what the launch
     * takes from it and what it makes are not overridden; what the request names itself is.
     */
    @Test
    void aLaunchTakesTheResourcesOfItsTemplatesParametersItGivesNoneOf() throws Exception {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        // What the launch takes from its template, as EC2 answers it for the request (Ec2LaunchTemplateInputs).
        JsonNode template = new ObjectMapper().readTree("""
                {"imageId":"ami-0template","keyName":"kp-template","networkInterfaces":[{"deviceIndex":0,
                "subnetId":"subnet-template","groups":[]}],"securityGroupIds":["sg-template"],
                "capacityReservationSpecification":{"capacityReservationTarget":{
                "capacityReservationResourceGroupArn":"arn:aws:resource-groups:us-east-1:000000000000:group/crg"}}}""");
        JsonNode overriddenTemplate = new ObjectMapper().readTree("""
                {"imageId":"ami-0template","keyName":"kp-template","securityGroupIds":["sg-template"]}""");
        List<Map<String, String>> asked = new ArrayList<>();
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<JsonNode> parameters(String type, Map<String, String> names, Map<String, String> request,
                                                 String region) {
                asked.add(request);
                if (!"launch-template".equals(type) || !"lt-0abc".equals(names.get("LaunchTemplateId"))) {
                    return Optional.empty();
                }
                return Optional.of(request.containsKey("NetworkInterface.1.SubnetId") ? overriddenTemplate : template);
            }
        };
        String launch = "Action=RunInstances&MinCount=1&MaxCount=1&LaunchTemplate.LaunchTemplateId=lt-0abc";
        RequestResources.Inheritance taken = RequestResources.inheritance("ec2:RunInstances", form(launch), "aws",
                "us-east-1", "000000000000", stored).orElseThrow();
        assertEquals(prefix + "launch-template/lt-0abc", taken.thing());
        // Each resource the answer gives, a capacity reservation's group read as an ARN too, is taken.
        assertEquals(Set.of("arn:aws:ec2:us-east-1::image/ami-0template", prefix + "key-pair/kp-template",
                prefix + "subnet/subnet-template", prefix + "security-group/sg-template",
                "arn:aws:resource-groups:us-east-1:000000000000:group/crg"), taken.taken());
        assertTrue(of("ec2:RunInstances", form(launch), stored).contains(prefix + "subnet/subnet-template"));
        // The service is asked with the request's own parameters, which decide what it takes.
        assertEquals("lt-0abc", asked.getLast().get("LaunchTemplate.LaunchTemplateId"));

        RequestResources.Inheritance overridden = RequestResources.inheritance("ec2:RunInstances",
                form(launch + "&NetworkInterface.1.DeviceIndex=0&NetworkInterface.1.SubnetId=subnet-own"), "aws",
                "us-east-1", "000000000000", stored).orElseThrow();
        assertEquals(Set.of("arn:aws:ec2:us-east-1::image/ami-0template", prefix + "key-pair/kp-template",
                prefix + "security-group/sg-template"), overridden.taken());
        assertEquals(Map.of("ec2:IsLaunchTemplateResource", List.of("false"),
                        "ec2:LaunchTemplate", List.of(prefix + "launch-template/lt-0abc")),
                RequestResources.inheritedKeys("ec2:RunInstances", prefix + "subnet/subnet-own", overridden));
        for (String resource : List.of(prefix + "launch-template/lt-0abc", prefix + "instance/*",
                "arn:aws:ec2:us-east-1::image/ami-0template")) {
            assertEquals(List.of("true"), RequestResources.inheritedKeys("ec2:RunInstances", resource, overridden)
                    .get("ec2:IsLaunchTemplateResource"), resource);
        }
        // None for a launch naming no template.
        assertFalse(RequestResources.inheritance("ec2:RunInstances", form("Action=RunInstances&ImageId=ami-1"),
                "aws", "us-east-1", "000000000000", stored).isPresent());
    }

    @Test
    void aFleetIsCheckedOnEachConfigsTemplateAndEachOverridesResourcesPastOneNamingNone() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        // The second config's first override names none of them; its second override is read all the same, as the
        // request's normalization numbers them.
        String fleet = "Action=CreateFleet&Type=instant"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-one"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version=1"
                + "&LaunchTemplateConfigs.1.Overrides.1.SubnetId=subnet-one"
                + "&LaunchTemplateConfigs.1.Overrides.1.ImageId=ami-one"
                + "&LaunchTemplateConfigs.2.LaunchTemplateSpecification.LaunchTemplateId=lt-two"
                + "&LaunchTemplateConfigs.2.LaunchTemplateSpecification.Version=1"
                + "&LaunchTemplateConfigs.2.Overrides.1.InstanceType=t3.micro"
                + "&LaunchTemplateConfigs.2.Overrides.2.SubnetId=subnet-two"
                + "&LaunchTemplateConfigs.2.Overrides.2.Placement.GroupName=spread";
        List<String> checked = of("ec2:CreateFleet", form(fleet));
        assertTrue(checked.containsAll(List.of(prefix + "fleet/*", prefix + "launch-template/lt-one",
                prefix + "launch-template/lt-two", prefix + "subnet/subnet-one", prefix + "subnet/subnet-two",
                "arn:aws:ec2:us-east-1::image/ami-one", prefix + "placement-group/spread")), checked.toString());
    }

    @Test
    void aFleetSubnetIdGivingSeveralSubnetsSeparatedByCommasIsCheckedOnEachOfThem() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:subnet/";
        // Botocore: "Separate multiple subnet IDs using commas (for example, subnet-1234abcdeexample1,
        // subnet-0987cdef6example2)", and a spot fleet's "To specify multiple subnets, separate them using commas".
        List<String> fleet = of("ec2:CreateFleet", form("Action=CreateFleet&Type=maintain"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-one"
                + "&LaunchTemplateConfigs.1.Overrides.1.SubnetId=subnet-one,%20subnet-two,"));
        assertTrue(fleet.containsAll(List.of(prefix + "subnet-one", prefix + "subnet-two")), fleet.toString());
        assertFalse(fleet.stream().anyMatch(arn -> arn.contains(",") || arn.endsWith("/")), fleet.toString());
        List<String> spot = of("ec2:RequestSpotFleet", form("Action=RequestSpotFleet"
                + "&SpotFleetRequestConfig.LaunchSpecifications.1.SubnetId=subnet-one,subnet-two"));
        assertTrue(spot.containsAll(List.of(prefix + "subnet-one", prefix + "subnet-two")), spot.toString());
        // One holding nothing but commas names the subnet the handler takes it as, the value whole.
        List<String> commas = of("ec2:CreateFleet", form("Action=CreateFleet&Type=maintain"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-one"
                + "&LaunchTemplateConfigs.1.Overrides.1.SubnetId=%20,%20"));
        assertTrue(commas.contains(prefix + " , "), commas.toString());
        // A member botocore documents no separator of is read whole.
        List<String> one = of("ec2:RunInstances", form("Action=RunInstances&ImageId=ami-1&SubnetId=subnet-a,subnet-b"));
        assertTrue(one.contains(prefix + "subnet-a,subnet-b"), one.toString());
    }

    @Test
    void aSpotInstanceRequestIsCheckedOnTheSecurityGroupsItsLaunchSpecificationNamesByTheirIds() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:security-group/";
        // Botocore documents its `SecurityGroupIds` as "The IDs of the security groups" and the `SecurityGroups`
        // beside them as "Not supported.", so the ids alone name its groups.
        List<String> checked = of("ec2:RequestSpotInstances", form("Action=RequestSpotInstances"
                + "&LaunchSpecification.ImageId=ami-1&LaunchSpecification.SecurityGroupId.1=sg-one"
                + "&LaunchSpecification.SecurityGroupId.2=sg-two"));
        assertTrue(checked.containsAll(List.of(prefix + "sg-one", prefix + "sg-two")), checked.toString());
    }

    @Test
    void aRuleUpdateNamingNoRuleEndsTheRulesReadAsItsHandlerStopsThere() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:security-group-rule/";
        // A field of each rule is read rule by rule, up to the first naming none of the members read: a first rule
        // giving only a description hides the second's ID, as the handler stops at a rule without one.
        String past = "Action=ModifySecurityGroupRules&GroupId=sg-one"
                + "&SecurityGroupRule.1.SecurityGroupRule.Description=first"
                + "&SecurityGroupRule.2.SecurityGroupRuleId=sgr-second";
        List<String> stopped = of("ec2:ModifySecurityGroupRules", form(past));
        assertFalse(stopped.contains(prefix + "sgr-second"), stopped.toString());
        List<String> both = of("ec2:ModifySecurityGroupRules", form(past
                + "&SecurityGroupRule.1.SecurityGroupRuleId=sgr-first"));
        assertTrue(both.containsAll(List.of(prefix + "sgr-first", prefix + "sgr-second")), both.toString());
    }

    @Test
    void aLaunchIsCheckedOnEachInterfacesGroupsPastAnInterfaceGivingNone() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        // The second interface is an existing one and gives no groups; the third's are read all the same, as AWS
        // launches on each interface the request numbers, though Floci's handler launches on the first alone. Each
        // interface's subnet, a field of the interface itself, was already read so.
        String launch = "Action=RunInstances&MinCount=1&MaxCount=1&ImageId=ami-0own"
                + "&NetworkInterface.1.DeviceIndex=0&NetworkInterface.1.SubnetId=subnet-first"
                + "&NetworkInterface.1.SecurityGroupId.1=sg-first"
                + "&NetworkInterface.2.DeviceIndex=1&NetworkInterface.2.NetworkInterfaceId=eni-existing"
                + "&NetworkInterface.3.DeviceIndex=2&NetworkInterface.3.SubnetId=subnet-third"
                + "&NetworkInterface.3.SecurityGroupId.1=sg-third";
        List<String> checked = of("ec2:RunInstances", form(launch));
        assertTrue(checked.containsAll(List.of(prefix + "security-group/sg-first", prefix + "security-group/sg-third",
                prefix + "subnet/subnet-first", prefix + "subnet/subnet-third")), checked.toString());
    }

    /**
     * A launch naming its template by its name, which the API takes instead of its id, is checked on the template its
     * service finds by that name; one giving the id is checked on that template, the name beside it unread.
     */
    @Test
    void aLaunchNamingItsTemplateByItsNameIsCheckedOnTheTemplateFoundByIt() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        StoredResourceArns stored = templatesByName(prefix);
        String launch = "Action=RunInstances&MinCount=1&MaxCount=1&ImageId=ami-0own";
        assertTrue(of("ec2:RunInstances", form(launch + "&LaunchTemplate.LaunchTemplateName=web"), stored)
                .contains(prefix + "launch-template/lt-web"));
        List<String> byId = of("ec2:RunInstances", form(launch + "&LaunchTemplate.LaunchTemplateId=lt-0id"
                + "&LaunchTemplate.LaunchTemplateName=web"), stored);
        assertTrue(byId.contains(prefix + "launch-template/lt-0id"), byId.toString());
        assertFalse(byId.contains(prefix + "launch-template/lt-web"), byId.toString());
    }

    /**
     * Each config of a fleet naming its template by its name is checked on the template found by it, a config giving
     * the id before it hiding none, and one giving both read by its id alone, as the handler reads it.
     */
    @Test
    void aFleetIsCheckedOnEachConfigsTemplateNamedByItsName() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        String fleet = "Action=CreateFleet&Type=instant&TargetCapacitySpecification.TotalTargetCapacity=1"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.LaunchTemplateId=lt-0first"
                + "&LaunchTemplateConfigs.1.LaunchTemplateSpecification.Version=1"
                + "&LaunchTemplateConfigs.2.LaunchTemplateSpecification.LaunchTemplateName=second"
                + "&LaunchTemplateConfigs.2.LaunchTemplateSpecification.Version=1"
                + "&LaunchTemplateConfigs.3.LaunchTemplateSpecification.LaunchTemplateId=lt-0third"
                + "&LaunchTemplateConfigs.3.LaunchTemplateSpecification.LaunchTemplateName=ignored"
                + "&LaunchTemplateConfigs.3.LaunchTemplateSpecification.Version=1";
        List<String> checked = of("ec2:CreateFleet", form(fleet), templatesByName(prefix));
        assertTrue(checked.containsAll(List.of(prefix + "launch-template/lt-0first",
                prefix + "launch-template/lt-second", prefix + "launch-template/lt-0third")), checked.toString());
        assertFalse(checked.contains(prefix + "launch-template/lt-ignored"), checked.toString());
    }

    /**
     * A JSON body giving a template's id a JSON null names it by its name all the same, as a body leaving the id out
     * does, in a launch's structure and in a fleet's config alike.
     */
    @Test
    void aBodyNullingATemplatesIdBesideItsNameIsCheckedOnTheTemplateFoundByTheName() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        StoredResourceArns stored = templatesByName(prefix);
        List<String> launch = of("ec2:RunInstances", json("""
                {"MinCount":1,"MaxCount":1,"ImageId":"ami-0own",
                 "LaunchTemplate":{"LaunchTemplateId":null,"LaunchTemplateName":"web"}}
                """), stored);
        assertTrue(launch.contains(prefix + "launch-template/lt-web"), launch.toString());
        List<String> fleet = of("ec2:CreateFleet", json("""
                {"Type":"instant","TargetCapacitySpecification":{"TotalTargetCapacity":1},
                 "LaunchTemplateConfigs":[{"LaunchTemplateSpecification":
                   {"LaunchTemplateId":null,"LaunchTemplateName":"second","Version":"1"}}]}
                """), stored);
        assertTrue(fleet.contains(prefix + "launch-template/lt-second"), fleet.toString());
    }

    /**
     * A form spelling a list's structures as Query does ({@code Configs.member.N.}) gives a field nested in one, and
     * each of them is read apart, past one giving none of the field read: a row reading them is not EC2's alone.
     */
    @Test
    void aQueryFormsStructuresAreEachReadForAFieldNestedInThem() throws Exception {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        ContainerRequestContext request = form("Action=Configure&Configs.member.1.Spec.Id=lt-0first"
                + "&Configs.member.2.Spec.Name=second");
        assertEquals(List.of(prefix + "launch-template/lt-second"), RequestResources.resourceArns("ec2:Configure",
                configured("\"when\": {\"Configs[].Spec.Id\": [null]}"), request, "aws", "us-east-1",
                "000000000000", templatesByName(prefix), Map.of()));
        assertEquals(List.of(prefix + "launch-template/lt-first"), RequestResources.resourceArns("ec2:Configure",
                configured("\"when\": {}"), form("Action=Configure&Configs.member.1.Spec.Name=first"), "aws",
                "us-east-1", "000000000000", templatesByName(prefix), Map.of()));
    }

    /** A row of an operation no table reads, finding a template by each config's {@code Spec.Name} {@code beside}. */
    private static RequestResourceMembers.Resource configured(String beside) throws Exception {
        String table = """
                {
                  "namespaces": {"ec2": ["ec2"]},
                  "arnFormats": {"ec2": {
                    "launch-template": "arn:${Partition}:ec2:${Region}:${Account}:launch-template/${LaunchTemplateId}"
                  }},
                  "operations": {"ec2:Configure": {"resources": [
                    {"type": "launch-template", "fill": {}, "find": ["Configs[].Spec.Name"], %s}
                  ]}}
                }
                """.formatted(beside);
        return RequestResourceMembers.parse(new ByteArrayInputStream(table.getBytes(StandardCharsets.UTF_8)))
                .operations().get("ec2:Configure").getFirst();
    }

    /**
     * A spot fleet is checked on what each of its launch specifications names, as a launch is: its image, key pair,
     * placement group, security groups and subnet, the subnet of each of its network interfaces too.
     */
    @Test
    void aSpotFleetIsCheckedOnWhatEachLaunchSpecificationNames() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        String specs = "SpotFleetRequestConfig.LaunchSpecifications.";
        String fleet = "Action=RequestSpotFleet&SpotFleetRequestConfig.TargetCapacity=2"
                + "&" + specs + "1.ImageId=ami-0one&" + specs + "1.KeyName=deploy&" + specs + "1.SubnetId=subnet-0one"
                + "&" + specs + "1.Placement.GroupName=cluster&" + specs + "1.GroupSet.1.GroupId=sg-0one"
                + "&" + specs + "2.ImageId=ami-0two&" + specs + "2.NetworkInterfaceSet.1.SubnetId=subnet-0two";
        assertEquals(Set.of("arn:aws:ec2:us-east-1::image/ami-0one", "arn:aws:ec2:us-east-1::image/ami-0two",
                prefix + "key-pair/deploy", prefix + "placement-group/cluster", prefix + "security-group/sg-0one",
                prefix + "subnet/subnet-0one", prefix + "subnet/subnet-0two", prefix + "spot-fleet-request/*"),
                Set.copyOf(of("ec2:RequestSpotFleet", form(fleet))));
    }

    /**
     * A Capacity Reservation a launch targets is read two structures deep: RunInstances' one, and each of the reserved
     * capacity a fleet targets, one for each value of the list there.
     */
    @Test
    void aCapacityReservationTargetedTwoStructuresDeepIsChecked() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:capacity-reservation/";
        String target = "CapacityReservationSpecification.CapacityReservationTarget.CapacityReservationId";
        assertTrue(of("ec2:RunInstances", form("Action=RunInstances&ImageId=ami-0one&MinCount=1&MaxCount=1&" + target
                + "=cr-0one")).contains(prefix + "cr-0one"));
        String reserved = "ReservedCapacityOptions.CapacityReservationTarget.CapacityReservationId";
        assertTrue(of("ec2:CreateFleet", form("Action=CreateFleet&TargetCapacitySpecification.TotalTargetCapacity=1&"
                + reserved + ".1=cr-0one&" + reserved + ".2=cr-0two")).containsAll(
                List.of(prefix + "cr-0one", prefix + "cr-0two")));
    }

    /**
     * A list inside a top-level structure names one resource for each of its values: each security group an imported
     * instance's launch specification puts it in, sent under the list's wire name.
     */
    @Test
    void anImportedInstanceIsCheckedOnEachSecurityGroupItsLaunchSpecificationNames() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:security-group/";
        assertTrue(of("ec2:ImportInstance", form("Action=ImportInstance&Platform=Windows"
                + "&LaunchSpecification.GroupId.1=sg-0one&LaunchSpecification.GroupId.2=sg-0two")).containsAll(
                List.of(prefix + "sg-0one", prefix + "sg-0two")));
    }

    /**
     * A list inside a top-level structure is read from a JSON body and a form alike, and beside a member a REST request
     * names in its path: each alarm a CloudWatch mute rule mutes, over JSON and Query, and each queue Connect's
     * GetMetricData filters on, in the instance its path names.
     */
    @Test
    void aListInsideATopLevelStructureIsReadFromAJsonBodyAFormAndBesideAPathLabel() {
        String alarm = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:";
        assertTrue(of("cloudwatch:PutAlarmMuteRule", json("{\"Name\":\"rule\",\"MuteTargets\":{\"AlarmNames\":"
                + "[\"one\",\"two\"]}}")).containsAll(List.of(alarm + "one", alarm + "two")));
        assertTrue(of("cloudwatch:PutAlarmMuteRule", form("Action=PutAlarmMuteRule&Name=rule"
                + "&MuteTargets.AlarmNames.member.1=one&MuteTargets.AlarmNames.member.2=two")).containsAll(
                List.of(alarm + "one", alarm + "two")));
        String queue = "arn:aws:connect:us-east-1:000000000000:instance/inst-1/queue/";
        assertEquals(List.of(queue + "q-one", queue + "q-two"), RequestResources.of("connect:GetMetricData",
                rest("POST", "{\"Filters\":{\"Queues\":[\"q-one\",\"q-two\"]}}", Map.of()), "aws", "us-east-1",
                "000000000000", null, Map.of("InstanceId", "inst-1")));
    }

    /**
     * A spot fleet's template configs are read as a fleet's are, inside its request's config: each config's template
     * by its id or by its name where it gives no id, and each override's subnet, from a form or a JSON body alike.
     */
    @Test
    void aSpotFleetIsCheckedOnEachConfigsTemplateByItsIdOrItsName() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        String configs = "SpotFleetRequestConfig.LaunchTemplateConfigs.";
        String fleet = "Action=RequestSpotFleet&SpotFleetRequestConfig.TargetCapacity=1"
                + "&" + configs + "1.LaunchTemplateSpecification.LaunchTemplateId=lt-0first"
                + "&" + configs + "1.Overrides.1.SubnetId=subnet-0override"
                + "&" + configs + "2.LaunchTemplateSpecification.LaunchTemplateName=second"
                + "&" + configs + "3.LaunchTemplateSpecification.LaunchTemplateId=lt-0third"
                + "&" + configs + "3.LaunchTemplateSpecification.LaunchTemplateName=ignored";
        assertEquals(Set.of(prefix + "launch-template/lt-0first", prefix + "launch-template/lt-second",
                prefix + "launch-template/lt-0third", prefix + "subnet/subnet-0override",
                prefix + "spot-fleet-request/*"),
                Set.copyOf(of("ec2:RequestSpotFleet", form(fleet), templatesByName(prefix))));
        assertEquals(Set.of(prefix + "launch-template/lt-0first", prefix + "launch-template/lt-second",
                prefix + "spot-fleet-request/*"), Set.copyOf(of("ec2:RequestSpotFleet", json("""
                {"SpotFleetRequestConfig":{"TargetCapacity":1,"LaunchTemplateConfigs":[
                  {"LaunchTemplateSpecification":{"LaunchTemplateId":"lt-0first","LaunchTemplateName":"ignored"}},
                  {"LaunchTemplateSpecification":{"LaunchTemplateName":"second"}}]}}
                """), templatesByName(prefix))));
    }

    /** EC2's launch templates, each found by its id, or by its name as {@code lt-<name>}. */
    private static StoredResourceArns templatesByName(String prefix) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ec2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                if (!"launch-template".equals(type) || names.size() != 1) {
                    return Optional.empty();
                }
                String name = names.getFirst();
                return Optional.of(prefix + "launch-template/" + (name.startsWith("lt-") ? name : "lt-" + name));
            }
        };
    }

    @Test
    void vpcEndpointModificationChecksAddedAndRemovedResources() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        List<String> expected = List.of(prefix + "route-table/rtb-add", prefix + "security-group/sg-add",
                prefix + "subnet/subnet-add", prefix + "vpc-endpoint/vpce-one",
                prefix + "route-table/rtb-remove", prefix + "security-group/sg-remove",
                prefix + "subnet/subnet-remove");
        assertEquals(expected, of("ec2:ModifyVpcEndpoint", form("VpcEndpointId=vpce-one"
                + "&AddRouteTableId.1=rtb-add&RemoveRouteTableId.1=rtb-remove"
                + "&AddSecurityGroupId.1=sg-add&RemoveSecurityGroupId.1=sg-remove"
                + "&AddSubnetId.1=subnet-add&RemoveSubnetId.1=subnet-remove")));
        assertEquals(expected, of("ec2:ModifyVpcEndpoint", json("""
                {"VpcEndpointId":"vpce-one","AddRouteTableIds":["rtb-add"],
                 "RemoveRouteTableIds":["rtb-remove"],"AddSecurityGroupIds":["sg-add"],
                 "RemoveSecurityGroupIds":["sg-remove"],"AddSubnetIds":["subnet-add"],
                 "RemoveSubnetIds":["subnet-remove"]}
                """)));
    }

    @Test
    void transitGatewayModificationChecksRemovedSubnetsWithItsDistinctWireSpelling() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        List<String> expected = List.of(prefix + "subnet/subnet-add",
                prefix + "transit-gateway-attachment/tgw-attach-one", prefix + "subnet/subnet-remove");
        assertEquals(expected, of("ec2:ModifyTransitGatewayVpcAttachment", form(
                "TransitGatewayAttachmentId=tgw-attach-one&AddSubnetIds.1=subnet-add"
                        + "&RemoveSubnetIds.1=subnet-remove&RemoveSubnetId.1=subnet-forged")));
        assertEquals(expected, of("ec2:ModifyTransitGatewayVpcAttachment", json("""
                {"TransitGatewayAttachmentId":"tgw-attach-one","AddSubnetIds":["subnet-add"],
                 "RemoveSubnetIds":["subnet-remove"]}
                """)));
    }

    @Test
    void createVpcChecksItsNewArnAndOnlyThePoolsPresentInTheRequest() {
        String prefix = "arn:aws:ec2:us-east-1:000000000000:";
        assertEquals(List.of(prefix + "vpc/*"), of("ec2:CreateVpc", json("{\"CidrBlock\":\"10.0.0.0/16\"}")));
        assertEquals(List.of("arn:aws:ec2::000000000000:ipam-pool/ipam-pool-v4",
                        prefix + "ipv6pool-ec2/ipv6pool-one", prefix + "vpc/*",
                        "arn:aws:ec2::000000000000:ipam-pool/ipam-pool-v6"),
                of("ec2:CreateVpc", json("""
                        {"Ipv4IpamPoolId":"ipam-pool-v4","Ipv6IpamPoolId":"ipam-pool-v6",
                         "Ipv6Pool":"ipv6pool-one"}
                        """)));
        assertEquals(List.of(prefix + "vpc/*", "arn:aws:ec2::000000000000:ipam-pool/ipam-pool-v6"),
                of("ec2:CreateVpc", json("{\"Ipv6IpamPoolId\":\"ipam-pool-v6\"}")));
    }

    @Test
    void inferredLandingZoneIdentifiersKeepRawContextAcrossOperations() {
        String arn = "arn:aws:controltower:::landingzone/missing";
        for (String operation : List.of("GetLandingZone", "UpdateLandingZone", "ResetLandingZone", "DeleteLandingZone")) {
            assertEquals(List.of(arn), of("controltower:" + operation,
                    json("{\"landingZoneIdentifier\":\"" + arn + "\"}")));
        }
    }

    @Test
    void controlTowerIdentifiersKeepFullArnsAndLandingZoneIds() {
        String prefix = "arn:aws:controltower:us-east-1:000000000000:";
        for (String operation : List.of("GetLandingZone", "UpdateLandingZone", "ResetLandingZone", "DeleteLandingZone")) {
            for (String identifier : List.of("zone-one", prefix + "landingzone/zone-one")) {
                assertEquals(List.of(prefix + "landingzone/zone-one"), of("controltower:" + operation,
                        json("{\"landingZoneIdentifier\":\"" + identifier + "\"}")));
            }
        }
        for (String kind : List.of("Baseline", "Control")) {
            String member = "enabled" + kind + "Identifier";
            String arn = prefix + "enabled" + kind.toLowerCase() + "/one";
            for (String verb : List.of("Get", "Update", "Reset")) {
                assertEquals(List.of(arn), of("controltower:" + verb + "Enabled" + kind,
                        json("{\"" + member + "\":\"" + arn + "\"}")));
            }
        }
        assertEquals(List.of(prefix + "enabledcontrol/*"), of("controltower:EnableControl",
                json("{\"controlIdentifier\":\"arn:aws:controlcatalog:::control/catalog-one\"}")));
        assertTrue(RequestResources.actsOnNoResource("controltower:ListLandingZones"));
        assertTrue(RequestResources.actsOnNoResource("controltower:CreateLandingZone"));
        assertEquals(List.of("arn:aws-us-gov:controltower:us-gov-west-1:111122223333:landingzone/zone-one"),
                RequestResources.of("controltower:GetLandingZone", json("{\"landingZoneIdentifier\":\"zone-one\"}"),
                        "aws-us-gov", "us-gov-west-1", "111122223333"));
    }

    /**
     * A CreateTokenWithIAM request acts on the application its {@code clientId} names, which botocore documents as
     * "This value is an application ARN that has OAuth grants configured"; a {@code clientId} that is no ARN names
     * none.
     */
    @Test
    void aCreateTokenWithIamRequestActsOnTheApplicationItsClientIdNames() {
        String application = "arn:aws:sso::000000000000:application/ssoins-one/apl-one";
        assertEquals(List.of(application), of("sso-oauth:CreateTokenWithIAM",
                json("{\"clientId\":\"" + application + "\",\"grantType\":\"authorization_code\"}")));
        assertEquals(List.of(), of("sso-oauth:CreateTokenWithIAM",
                json("{\"clientId\":\"route\",\"grantType\":\"authorization_code\"}")));
    }

    @Test
    void inferredControlArnsIgnoreOtherResourceTypesAndKeepTheCreatedWildcard() {
        String enabled = "arn:aws:controltower:us-east-1:000000000000:enabledcontrol/one";
        String references = "\"controlIdentifier\":\"arn:aws:controlcatalog:::control/catalog-one\","
                + "\"targetIdentifier\":\"arn:aws:organizations::111122223333:ou/o-one/ou-one\"";
        assertEquals(List.of(enabled), of("controltower:DisableControl",
                json("{" + references + ",\"enabledControlIdentifier\":\"" + enabled + "\"}")));
        assertEquals(List.of("arn:aws:controltower:us-east-1:000000000000:enabledcontrol/*"),
                of("controltower:EnableControl", json("{" + references + "}")));
    }

    @Test
    void sharedBareTagsReadTheirActualBodyOrQueryWithoutChangingArnPathPrecedence() {
        String arn = "arn:aws:controltower:us-east-1:000000000000:landingzone/one";
        String spoof = arn + "other";
        for (String method : List.of("POST", "GET", "DELETE")) {
            String operation = "controltower:" + switch (method) {
                case "POST" -> "TagResource";
                case "GET" -> "ListTagsForResource";
                default -> "UntagResource";
            };
            ContainerRequestContext bare = rest(method, "{\"resourceArn\":\"" + (method.equals("POST") ? arn : spoof)
                    + "\"}", Map.of("resourceArn", arn));
            when(bare.getUriInfo().getRequestUri()).thenReturn(URI.create("http://localhost/tags///"));
            when(bare.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
            assertEquals(List.of(arn), of(operation, bare));
            ContainerRequestContext path = rest(method, "{\"resourceArn\":\"" + spoof + "\"}", Map.of("resourceArn", spoof));
            when(path.getUriInfo().getRequestUri()).thenReturn(URI.create("http://localhost/tags/" + arn));
            when(path.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
            assertEquals(List.of(arn), RequestResources.of(operation, path, "aws", "us-east-1", "000000000000",
                    null, Map.of("resourceArn", arn)));
            assertEquals(List.of(), of(operation, path));
        }
        ContainerRequestContext absentQuery = rest("GET", "{\"resourceArn\":\"" + arn + "\"}", Map.of());
        when(absentQuery.getUriInfo().getRequestUri()).thenReturn(URI.create("http://localhost/tags"));
        when(absentQuery.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
        assertEquals(List.of(), of("controltower:ListTagsForResource", absentQuery));
    }

    /**
     * A REST request on an older API version's route of an operation the latest has is read as the latest reads it,
     * as the latest's handler serves it: Lambda's GetFunction on {@code /2014-11-13/} takes a partial ARN in its
     * FunctionName as on {@code /2015-03-31/}.
     */
    @Test
    void aRequestOnAnOlderRouteOfAnOperationTheLatestHasIsReadAsTheLatestReadsIt() {
        String name = "111122223333:function:web";
        for (String version : List.of("2015-03-31", "2014-11-13")) {
            assertEquals(List.of("arn:aws:lambda:us-east-1:111122223333:function:web"), getFunction(version, name),
                    version);
            assertEquals(List.of("arn:aws:lambda:us-east-1:000000000000:function:web"), getFunction(version, "web"),
                    version);
        }
    }

    /**
     * An invocation of another account's function is checked on that function alone, which its own policy decides
     * beside the caller's: Lambda invokes the function in the account its ARN names, never the caller's of that name.
     */
    @Test
    void anInvocationOfAnotherAccountsFunctionIsCheckedOnThatFunctionAlone() throws Exception {
        String foreign = "arn:aws:lambda:us-east-1:111122223333:function:worker";
        assertEquals(List.of(foreign + ":PROD"),
                invoke("lambda:Invoke", "{\"FunctionName\":\"" + foreign + "\",\"Qualifier\":\"PROD\"}"));
        assertEquals(List.of(foreign + ":PROD"),
                invoke("lambda:InvokeWithResponseStream", "{\"FunctionName\":\"" + foreign + ":PROD\"}"));
        assertEquals(List.of(foreign), invoke("lambda:Invoke", "{\"FunctionName\":\"111122223333:function:worker\"}"));
        // GetFunction reads that function too; it names it alone.
        assertEquals(List.of(foreign), getFunction("2015-03-31", "111122223333:function:worker"));
    }

    /**
     * A function's ARN naming another partition than the request's is checked as the function of its account and name
     * in the request's partition too, the one a handler reading those two alone acts on, so a Deny there still applies.
     */
    @Test
    void aFunctionArnOfAnotherPartitionIsCheckedAsTheRequestsPartitionsFunctionToo() throws Exception {
        String chinese = "arn:aws-cn:lambda:us-east-1:000000000000:function:worker";
        assertEquals(List.of(chinese, "arn:aws:lambda:us-east-1:000000000000:function:worker"),
                invoke("lambda:Invoke", "{\"FunctionName\":\"" + chinese + "\"}"));
        String foreign = "arn:aws-cn:lambda:us-east-1:111122223333:function:worker";
        assertEquals(List.of(foreign, "arn:aws:lambda:us-east-1:111122223333:function:worker"),
                invoke("lambda:Invoke", "{\"FunctionName\":\"" + foreign + "\"}"));
    }

    /**
     * TagResource takes the ARN of a function or of another Lambda resource in one member: a function's, whose policy
     * can grant another account the call, is checked alone, and a layer's is checked as the caller's too.
     */
    @Test
    void aTaggedFunctionOfAnotherAccountIsCheckedAloneAndAnotherResourceAsTheCallersToo() throws Exception {
        String function = "arn:aws:lambda:us-east-1:111122223333:function:worker";
        assertEquals(List.of(function), invoke("lambda:TagResource", "{\"Resource\":\"" + function + "\"}"));
        String layer = "arn:aws:lambda:us-east-1:111122223333:layer:shared";
        assertEquals(List.of(layer, "arn:aws:lambda:us-east-1:000000000000:layer:shared"),
                invoke("lambda:TagResource", "{\"Resource\":\"" + layer + "\"}"));
    }

    private static List<String> invoke(String operation, String body) throws Exception {
        return RequestResources.ofBody(operation, JacksonConfig.jsonMapper().readTree(body), "aws", "us-east-1",
                "000000000000", null);
    }

    private static List<String> getFunction(String pathVersion, String name) {
        ContainerRequestContext request = RequestResourceMembersTest.servedBy(rest("GET", null, Map.of()), "lambda",
                WireProtocol.REST);
        when(request.getUriInfo().getRequestUri())
                .thenReturn(URI.create("http://localhost/" + pathVersion + "/functions/" + name));
        when(request.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
        return RequestResources.of("lambda:GetFunction", request, "aws", "us-east-1", "000000000000", null,
                Map.of("FunctionName", name));
    }

    @Test
    void sharedSignerBareTagsUseTheSameLocatedMemberContract() {
        String arn = "arn:aws:signer:us-east-1:000000000000:/signing-profiles/profile";
        ContainerRequestContext request = rest("POST", "{\"resourceArn\":\"" + arn + "\"}", Map.of());
        when(request.getUriInfo().getRequestUri()).thenReturn(URI.create("http://localhost/tags"));
        when(request.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
        assertEquals(List.of(arn), of("signer:TagResource", request));
    }

    @Test
    void endpointTagTargetsRetainTheCallerPartitionAndEachResource() throws Exception {
        for (String operation : List.of("ec2:CreateTags", "ec2:DeleteTags")) {
            List<String> expected = List.of(
                    "arn:aws-us-gov:ec2:us-gov-west-1:111111111111:network-interface/eni-11111111",
                    "arn:aws-us-gov:ec2:us-gov-west-1:111111111111:vpc-endpoint/vpce-22222222");
            assertEquals(expected, RequestResources.ofBody(operation,
                    JacksonConfig.jsonMapper().readTree("{\"Resources\":[\"eni-11111111\",\"vpce-22222222\"]}"),
                    "aws-us-gov", "us-gov-west-1", "111111111111", null));
            assertEquals(expected, RequestResources.of(operation,
                    form("ResourceId.1=eni-11111111&ResourceId.2=vpce-22222222"),
                    "aws-us-gov", "us-gov-west-1", "111111111111", null));
            assertEquals(List.of("*", "*"), of(operation,
                    form("ResourceId.1=vpce-svc-22222222&ResourceId.2=eni-attach-11111111")));
        }
    }

    @Test
    void aSentRequestIsReadAsTheServiceItIsSentToReadsIt() throws Exception {
        String bus = "arn:aws:events:us-east-1:000000000000:event-busv2/orders/a1b2c3d4e5f6g7h8i9j0k1l2m";
        SentRequest request = SentRequest.json(JacksonConfig.jsonMapper().readTree(
                "{\"EventBusArn\":\"" + bus + "\",\"Entries\":[{\"Source\":\"my.app\"}]}"));

        assertEquals(List.of(bus), RequestResources.ofRequest("events:PutEvents", request.sentTo("eventsv2"), "aws",
                "us-east-1", "000000000000", EVENTS));
        assertEquals(List.of("arn:aws:events:us-east-1:000000000000:event-bus/default"), RequestResources.ofRequest(
                "events:PutEvents", request.sentTo("events"), "aws", "us-east-1", "000000000000", EVENTS));
    }

    @Test
    void endpointDeletionReadsDistinctEndpointsUsingItsActualQueryListName() throws Exception {
        List<String> expected = List.of(
                "arn:aws:ec2:us-east-1:000000000000:vpc-endpoint/vpce-11111111",
                "arn:aws:ec2:us-east-1:000000000000:vpc-endpoint/vpce-22222222");
        assertEquals(expected, of("ec2:DeleteVpcEndpoints", form("VpcEndpointId.1=vpce-11111111"
                + "&VpcEndpointId.2=vpce-22222222&VpcEndpointId.3=vpce-11111111&ResourceId.1=vpce-33333333")));
        assertEquals(expected, RequestResources.ofBody("ec2:DeleteVpcEndpoints", JacksonConfig.jsonMapper().readTree(
                "{\"VpcEndpointIds\":[\"vpce-11111111\",\"vpce-22222222\",\"vpce-11111111\"]}"),
                "aws", "us-east-1", "000000000000", null));
    }

    /**
     * A Glue request naming a catalog of nested catalogs by its ID names the database and table under the catalog's
     * path, in the account the ID leads with, and that account's root catalog; an ID of an account alone, or a request
     * naming none, names that account's default catalog's. Another account's is named as its ARN would be, in that
     * account and as the caller's, whichever the handler acts on.
     */
    @Test
    void aGlueCatalogIdPutsItsPathBeforeTheDatabaseAndItsAccountOnEachArn() throws Exception {
        String own = "arn:aws:glue:us-east-1:000000000000:";
        List<String> federated = List.of(own + "database/s3tablescatalog/bucket/ns", own + "catalog",
                own + "table/s3tablescatalog/bucket/ns/t");
        List<String> rooted = List.of(own + "database/ns", own + "catalog", own + "table/ns/t");
        assertEquals(federated, getTable("\"CatalogId\":\"s3tablescatalog/bucket\","));
        assertEquals(federated, getTable("\"CatalogId\":\"000000000000:s3tablescatalog/bucket\","));
        assertEquals(rooted, getTable("\"CatalogId\":\"000000000000\","));
        assertEquals(rooted, getTable(""));
        assertEquals(rooted, getTable("\"CatalogId\":null,"));
        assertEquals(rooted, getTable("\"CatalogId\":\"\","));
        String other = "arn:aws:glue:us-east-1:111122223333:";
        assertEquals(List.of(other + "database/s3tablescatalog/bucket/ns", own + "database/s3tablescatalog/bucket/ns",
                other + "catalog", own + "catalog", other + "table/s3tablescatalog/bucket/ns/t",
                own + "table/s3tablescatalog/bucket/ns/t"),
                getTable("\"CatalogId\":\"111122223333:s3tablescatalog/bucket\","));
        // What a create makes is in the catalog it names, as the AWS CLI's create-table makes it.
        assertEquals(List.of(own + "table/s3tablescatalog/my-catalog/my-database/my-table"),
                RequestResources.created("glue:CreateTable", null, JacksonConfig.jsonMapper().readTree(
                        "{\"CatalogId\":\"000000000000:s3tablescatalog/my-catalog\",\"DatabaseName\":\"my-database\","
                                + "\"TableInput\":{\"Name\":\"my-table\"}}"), "aws", "us-east-1", "000000000000"));
    }

    private static List<String> getTable(String catalog) throws Exception {
        return RequestResources.ofBody("glue:GetTable", JacksonConfig.jsonMapper().readTree(
                "{" + catalog + "\"DatabaseName\":\"ns\",\"Name\":\"t\"}"), "aws", "us-east-1", "000000000000", null);
    }

    @Test
    void generatedIdTargetsReadModelListsAndSerializedQueryNamesInOrder() throws Exception {
        String instance = "arn:aws:ec2:us-east-1:000000000000:instance/i-one";
        String image = "arn:aws:ec2:us-east-1::image/ami-one";
        // Each type botocore gives an id prefix is read by id (an image's "ami-"); a key pair's, which it gives none,
        // is not.
        for (String operation : List.of("ec2:CreateTags", "ec2:DeleteTags")) {
            assertTrue(RequestResources.hasIndividualTargets(operation));
            assertFalse(RequestResources.actsOnNoResource(operation));
            assertEquals(List.of(instance, "*", image, instance), of(operation,
                    json("{\"Resources\":[\"i-one\",\"key-one\",\"ami-one\",\"i-one\"]}")));
            assertEquals(List.of(instance, "*", image, instance), RequestResources.ofBody(operation,
                    JacksonConfig.jsonMapper().readTree(
                            "{\"Resources\":[\"i-one\",\"key-one\",\"ami-one\",\"i-one\"]}"),
                    "aws", "us-east-1", "000000000000", null));
            assertEquals(List.of(), of(operation, json("{\"Resources\":\"i-one\"}")));
        }
        assertFalse(RequestResources.hasIndividualTargets("ec2:DescribeInstances"));
        assertEquals(List.of(instance), RequestResources.ofBody("ec2:TerminateInstances",
                JacksonConfig.jsonMapper().readTree("{\"InstanceIds\":[\"i-one\"]}"), "aws", "us-east-1",
                "000000000000", null));
        assertEquals(List.of(), RequestResources.ofBody("ec2:DescribeInstances",
                JacksonConfig.jsonMapper().readTree("{\"InstanceIds\":[\"i-one\"]}"), "aws", "us-east-1",
                "000000000000", null));
    }

    @Test
    void aCreateReadThroughItsTargetsActsOnThemThenOnWhatItMakes() throws Exception {
        String networkInterface = "arn:aws:ec2:us-east-1:000000000000:network-interface/eni-one";
        String vpc = "arn:aws:ec2:us-east-1:000000000000:vpc/vpc-one";
        String subnet = "arn:aws:ec2:us-east-1:000000000000:subnet/subnet-one";
        String flowLog = "arn:aws:ec2:us-east-1:000000000000:vpc-flow-log/*";
        // A VPC's and a subnet's ids, whose prefixes botocore gives, name them; a transit gateway's, whose prefix it
        // gives none of, names none.
        assertEquals(List.of(networkInterface, vpc, subnet, "*", flowLog), of("ec2:CreateFlowLogs", form(
                "Action=CreateFlowLogs&Version=2016-11-15&ResourceId.1=eni-one&ResourceId.2=vpc-one"
                        + "&ResourceId.3=subnet-one&ResourceId.4=tgw-one")));
        assertEquals(List.of(networkInterface, vpc, flowLog), RequestResources.ofBody("ec2:CreateFlowLogs",
                JacksonConfig.jsonMapper().readTree("{\"ResourceIds\":[\"eni-one\",\"vpc-one\"]}"),
                "aws", "us-east-1", "000000000000", null));
        assertTrue(RequestResources.isTarget("ec2:CreateFlowLogs", networkInterface));
        assertTrue(RequestResources.isTarget("ec2:CreateFlowLogs", "*"));
        assertFalse(RequestResources.isTarget("ec2:CreateFlowLogs", flowLog));
        assertFalse(RequestResources.isTarget("ec2:CreateFleet", networkInterface));
    }

    @Test
    void anAssociationOnASharedDocumentGivenByItsArnIsCheckedOnThatArn() throws Exception {
        String shared = "arn:aws:ssm:us-east-1:100000008230:document/shared";
        List<String> arns = RequestResources.ofBody("ssm:CreateAssociation",
                JacksonConfig.jsonMapper().readTree("{\"Name\":\"" + shared + "\"}"), "aws", "us-east-1", "000000000000",
                null);
        assertTrue(arns.contains(shared), arns.toString());
        assertFalse(arns.stream().anyMatch(arn -> arn.contains("document/arn:")), arns.toString());
    }

    @Test
    void startSessionChecksTheTargetAndTheDefaultDocumentForAnOmittedName() {
        String target = "i-0123456789abcdef0";
        String instance = "arn:aws:ec2:us-east-1:000000000000:instance/" + target;
        String document = "arn:aws:ssm:us-east-1:000000000000:document/SSM-SessionManagerRunShell";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.findDefault("document", "us-east-1")).thenReturn(Optional.of(document));
        assertEquals(List.of(document, instance),
                of("ssm:StartSession", json("{\"Target\":\"" + target + "\"}"), stored));
    }

    /**
     * A node an SSM request names by its id is the EC2 instance or the managed node whose id prefix botocore's id
     * patterns give the id, in the request's partition, Region and account.
     */
    @ParameterizedTest
    @CsvSource({
            "ssm:StartSession, Target, i-01234567, arn:aws-us-gov:ec2:us-gov-west-1:111122223333:instance/i-01234567",
            "ssm:StartSession, Target, mi-0123456789abcdef0,"
                    + " arn:aws-us-gov:ssm:us-gov-west-1:111122223333:managed-instance/mi-0123456789abcdef0",
            "ssm:CreateAssociation, InstanceId, i-0123456789abcdef0,"
                    + " arn:aws-us-gov:ec2:us-gov-west-1:111122223333:instance/i-0123456789abcdef0",
            "ssm:CreateAssociation, InstanceId, mi-0123456789abcdef0,"
                    + " arn:aws-us-gov:ssm:us-gov-west-1:111122223333:managed-instance/mi-0123456789abcdef0",
            "ssm:DescribeInstanceAssociationsStatus, InstanceId, mi-0123456789abcdef0,"
                    + " arn:aws-us-gov:ssm:us-gov-west-1:111122223333:managed-instance/mi-0123456789abcdef0"})
    void aNodeNamedByItsIdIsTheTypeItsPrefixGivesInTheRequestsPartition(String operation, String member, String id,
                                                                        String node) {
        List<String> arns = RequestResources.of(operation, json("{\"" + member + "\":\"" + id + "\"}"),
                "aws-us-gov", "us-gov-west-1", "111122223333");
        assertTrue(arns.contains(node), arns.toString());
    }

    /** Each entry of a batch of associations is one, its node read by its {@code InstanceId}'s prefix. */
    @Test
    void eachEntryOfAnAssociationBatchNamesItsNodeByItsPrefix() {
        List<String> arns = RequestResources.of("ssm:CreateAssociationBatch", json("{\"Entries\":["
                + "{\"Name\":\"doc\",\"InstanceId\":\"mi-0123456789abcdef0\"},"
                + "{\"Name\":\"doc\",\"InstanceId\":\"i-0123456789abcdef0\"}]}"), "aws", "us-east-1", "111122223333");
        assertTrue(arns.containsAll(List.of(
                "arn:aws:ssm:us-east-1:111122223333:managed-instance/mi-0123456789abcdef0",
                "arn:aws:ec2:us-east-1:111122223333:instance/i-0123456789abcdef0")), arns.toString());
    }

    /** An id beginning with neither node's prefix, a session's ECS target or an ARN among them, names no node. */
    @ParameterizedTest
    @CsvSource({
            "ssm:StartSession, Target, ecs:cluster_container_runtime",
            "ssm:StartSession, Target, arn:aws:ec2:us-east-1:111122223333:instance/i-0123",
            "ssm:CreateAssociation, InstanceId, ecs:cluster_container_runtime",
            "ssm:CreateAssociation, InstanceId, arn:aws:ec2:us-east-1:111122223333:instance/i-0123",
            "ssm:DescribeInstanceAssociationsStatus, InstanceId, x-0123456789abcdef0"})
    void anIdOfNeitherNodesPrefixNamesNoNode(String operation, String member, String id) {
        List<String> arns = RequestResources.of(operation, json("{\"" + member + "\":\"" + id + "\"}"),
                "aws", "us-east-1", "111122223333");
        assertTrue(arns.stream().noneMatch(arn -> arn.contains("instance/")), arns.toString());
    }

    /**
     * DynamoDB is built by hand, but the table reads {@code ListTables}: AWS was measured to check it on the literal
     * {@code table/*} of the request's partition, Region and account, whatever table its request names, though the
     * Service Reference lists no resource type for it (the generator's {@code MEASURED}).
     */
    @Test
    void listTablesIsCheckedOnTheTableCollectionAwsWasMeasuredToCheck() {
        assertTrue(RequestResources.reads("dynamodb:ListTables"));
        assertEquals(List.of(), RequestResources.of("dynamodb:DescribeLimits", json("{}"), "aws-us-gov",
                "us-gov-west-1", "111122223333"));
        for (String body : List.of("{}", "{\"TableName\":\"ignored\",\"ExclusiveStartTableName\":\"cursor\"}")) {
            assertEquals(List.of("arn:aws-us-gov:dynamodb:us-gov-west-1:111122223333:table/*"),
                    RequestResources.of("dynamodb:ListTables", json(body), "aws-us-gov", "us-gov-west-1",
                            "111122223333"));
        }
    }

    @Test
    void aMemberHoldingAnArnOfATypeTheActionActsOnNamesThatResource() {
        assertEquals(List.of(MACHINE), of("states:DescribeStateMachine",
                json("{\"stateMachineArn\":\"" + MACHINE + "\"}")));
    }

    /** {@code CreateStateMachine}'s {@code roleArn} is an IAM role, no resource of Step Functions. */
    @Test
    void anArnOfAnotherTypeIsNotChecked() {
        assertEquals(List.of(MACHINE), of("states:CreateStateMachine", json(
                "{\"name\":\"orders\",\"roleArn\":\"arn:aws:iam::000000000000:role/sfn\",\"definition\":\"{}\"}")));
    }

    /**
     * A handler may act on the resource the ARN names or on one of that name in the caller's account or the
     * request's Region, or both (ECR's tag handlers keep the ARN's account in the request's Region), so each is
     * checked.
     */
    @Test
    void anArnOfAnotherAccountOrRegionIsCheckedAsGivenAndAsTheCallersOwn() {
        String other = "arn:aws:states:eu-west-1:111122223333:stateMachine:orders";
        assertEquals(List.of(other, "arn:aws:states:us-east-1:111122223333:stateMachine:orders",
                "arn:aws:states:eu-west-1:000000000000:stateMachine:orders", MACHINE), of("states:DescribeStateMachine",
                json("{\"stateMachineArn\":\"" + other + "\"}")));
        assertEquals(List.of("arn:aws:ecr:eu-west-1:111122223333:repository/web",
                "arn:aws:ecr:us-east-1:111122223333:repository/web", "arn:aws:ecr:eu-west-1:000000000000:repository/web",
                "arn:aws:ecr:us-east-1:000000000000:repository/web"), of("ecr:TagResource",
                json("{\"resourceArn\":\"arn:aws:ecr:eu-west-1:111122223333:repository/web\",\"tags\":[]}")));
    }

    /**
     * A resource of a type AWS owns, whose format's account is {@code aws} (an IAM Identity Center application
     * provider), has no copy in the caller's account, so its ARN is checked as given alone; an ARN of any other type
     * giving that account is still checked as the caller's own too.
     */
    @Test
    void anArnOfATypeAwsOwnsIsCheckedInItsAccountAlone() {
        String provider = "arn:aws:sso::aws:applicationProvider/custom";
        assertEquals(List.of(provider), of("sso:DescribeApplicationProvider",
                json("{\"ApplicationProviderArn\":\"" + provider + "\"}")));
        String machine = "arn:aws:states:us-east-1:aws:stateMachine:orders";
        assertEquals(List.of(machine, MACHINE), of("states:DescribeStateMachine",
                json("{\"stateMachineArn\":\"" + machine + "\"}")));
    }

    /**
     * An ARN naming another account whose service acts on that account's resource for the caller (the sink an OAM
     * link is made to, a RAM invitation sent to it) is that resource alone, never the caller's of that name too; one
     * the service holds no such resource under is still checked as the caller's own too. The link {@code CreateLink}
     * makes is the caller's.
     */
    @Test
    void anArnOfAnotherAccountItsServiceActsOnThereIsCheckedAsGivenAlone() {
        String sink = "arn:aws:oam:us-east-1:111122223333:sink/abc";
        String invitation = "arn:aws:ram:us-east-1:111122223333:resource-share-invitation/i-1";
        String link = "{\"SinkIdentifier\":\"" + sink + "\",\"LabelTemplate\":\"$AccountName\"}";
        String accept = "{\"resourceShareInvitationArn\":\"" + invitation + "\"}";

        String made = "arn:aws:oam:us-east-1:000000000000:link/*";
        assertEquals(List.of(sink, made), RequestResources.of("oam:CreateLink", json(link), "aws", "us-east-1",
                "000000000000", reaching("oam", sink)));
        assertEquals(List.of(invitation), RequestResources.of("ram:AcceptResourceShareInvitation", json(accept), "aws",
                "us-east-1", "000000000000", reaching("ram", invitation)));
        String own = "arn:aws:oam:us-east-1:000000000000:sink/abc";
        assertEquals(List.of(sink, own, made), RequestResources.of("oam:CreateLink", json(link), "aws", "us-east-1",
                "000000000000", reaching("oam", "arn:aws:oam:us-east-1:111122223333:sink/x")));
        assertEquals(List.of(sink, own, made), of("oam:CreateLink", json(link)));
    }

    /**
     * A resource the table reads in the account its ARN names ({@code inItsAccount}: an action a resource policy grants
     * another account, as SNS's topic policy grants {@code sns:GetTopicAttributes}) is that account's alone, in each
     * Region, never also the caller's of that name; one of its own account is as it was, and an action no resource
     * policy grants is still checked as the caller's too.
     */
    @Test
    void anArnOfAnotherAccountReadInItsAccountIsThatAccountsAlone() {
        String other = "arn:aws:sns:eu-west-1:111122223333:orders";
        assertEquals(List.of(other, "arn:aws:sns:us-east-1:111122223333:orders"), of("sns:GetTopicAttributes",
                form("Action=GetTopicAttributes&TopicArn=" + other)));
        assertEquals(List.of(other, "arn:aws:sns:us-east-1:111122223333:orders"), of("sns:Publish",
                form("Action=Publish&Message=x&TopicArn=" + other)));
        String own = "arn:aws:sns:us-east-1:000000000000:orders";
        assertEquals(List.of(own), of("sns:DeleteTopic", form("Action=DeleteTopic&TopicArn=" + own)));
        // An action no resource policy source grants is still checked as the caller's own too.
        String machine = "arn:aws:states:us-east-1:111122223333:stateMachine:orders";
        assertEquals(List.of(machine, MACHINE), of("states:DescribeStateMachine",
                json("{\"stateMachineArn\":\"" + machine + "\"}")));
    }

    /**
     * A request leaving out the member naming the resource its service then uses one of its own for is checked on
     * the one the service finds: Resource Explorer's {@code Search} and {@code ListResources} with no {@code ViewArn},
     * on the Region's default view; none when it has none, and the view a request names when it names one.
     */
    @Test
    void aRequestNamingNoViewIsCheckedOnTheDefaultViewItsServiceFinds() {
        String view = "arn:aws:resource-explorer-2:us-east-1:000000000000:view/default-view/1";
        String named = "arn:aws:resource-explorer-2:us-east-1:000000000000:view/other/2";
        StoredResourceArns explorer = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "resource-explorer-2";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> findDefault(String type, String region) {
                return "view".equals(type) && "us-east-1".equals(region) ? Optional.of(view) : Optional.empty();
            }
        };
        for (String operation : List.of("resource-explorer-2:Search", "resource-explorer-2:ListResources")) {
            assertEquals(List.of(view), RequestResources.of(operation, json("{\"QueryString\":\"\"}"), "aws",
                    "us-east-1", "000000000000", explorer));
            assertEquals(List.of(view), RequestResources.of(operation, json("{\"ViewArn\":null}"), "aws",
                    "us-east-1", "000000000000", explorer));
            assertEquals(List.of(named), RequestResources.of(operation, json("{\"ViewArn\":\"" + named + "\"}"), "aws",
                    "us-east-1", "000000000000", explorer));
            assertEquals(List.of(), RequestResources.of(operation, json("{}"), "aws", "eu-west-1", "000000000000",
                    explorer));
            assertEquals(List.of(), of(operation, json("{}")));
        }
    }

    /**
     * A field of each value of a map of structures names one resource each, beside the others its request names: an
     * FIS template's actions, by the {@code actionId} of each, as the template's create and update act on them.
     */
    @Test
    void eachValueOfAMapNamesTheResourceItsFieldNames() {
        String prefix = "arn:aws:fis:us-east-1:000000000000:";
        String actions = "\"actions\":{\"stop\":{\"actionId\":\"aws:ec2:stop-instances\"},"
                + "\"wait\":{\"actionId\":\"aws:fis:wait\",\"parameters\":{\"duration\":\"PT1M\"}}}";
        assertEquals(List.of(prefix + "experiment-template/*", prefix + "action/aws:ec2:stop-instances",
                prefix + "action/aws:fis:wait"), of("fis:CreateExperimentTemplate", json("{" + actions + "}")));
        assertEquals(List.of(prefix + "experiment-template/EXT1", prefix + "action/aws:ec2:stop-instances",
                prefix + "action/aws:fis:wait"), RequestResources.of("fis:UpdateExperimentTemplate",
                json("{" + actions + "}"), "aws", "us-east-1", "000000000000", null, Map.of("id", "EXT1")));
        assertEquals(List.of(prefix + "experiment-template/EXT1"), RequestResources.of("fis:UpdateExperimentTemplate",
                json("{\"actions\":{}}"), "aws", "us-east-1", "000000000000", null, Map.of("id", "EXT1")));
    }

    /**
     * A Converse naming an inference profile in its {@code modelId} is checked on the profile and on what the table
     * routes it to: the models its record lists, each with the profile's ARN and in its own Region, and a global
     * profile's Region-agnostic model too, with {@code unspecified}; one naming a model is checked on it alone, and
     * so is one naming a profile of another Region, which no request in this one uses.
     */
    @Test
    void aRequestNamingAnInferenceProfileIsCheckedOnTheModelsItRoutesToWithTheKeysTheirRouteGives() {
        String account = "000000000000";
        String geographic = "arn:aws:bedrock:us-east-1:" + account + ":inference-profile/us.amazon.nova-micro-v1:0";
        String global = "arn:aws:bedrock:us-east-1:" + account + ":inference-profile/global.anthropic.claude-sonnet-4-6";
        String application = "arn:aws:bedrock:us-east-1:" + account + ":application-inference-profile/abc123";
        String east = "arn:aws:bedrock:us-east-1::foundation-model/amazon.nova-micro-v1:0";
        String west = "arn:aws:bedrock:us-west-2::foundation-model/amazon.nova-micro-v1:0";
        String sonnet = "arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-6";
        String regionless = "arn:aws:bedrock:::foundation-model/anthropic.claude-sonnet-4-6";
        String european = "arn:aws:bedrock:eu-west-1:" + account + ":inference-profile/eu.amazon.nova-micro-v1:0";
        Map<String, List<String>> models = Map.of(geographic, List.of(east, west), global, List.of(sonnet),
                application, List.of(east), european,
                List.of("arn:aws:bedrock:eu-west-1::foundation-model/amazon.nova-micro-v1:0"));
        StoredResourceArns bedrock = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "bedrock";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return List.of(value.startsWith("arn:") ? value
                        : "arn:aws:bedrock:" + region + ":" + account + ":inference-profile/" + value);
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                return members.contains("models.modelArn") && models.containsKey(arn)
                        ? Map.of("models.modelArn", models.get(arn)) : Map.of();
            }
        };

        assertEquals(List.of(geographic, east, west), routedOf(geographic, bedrock, account));
        assertEquals(List.of(new RequestResources.Routed(east, Map.of("bedrock:InferenceProfileArn",
                        List.of(geographic), "aws:RequestedRegion", List.of("us-east-1")), null),
                new RequestResources.Routed(west, Map.of("bedrock:InferenceProfileArn", List.of(geographic),
                        "aws:RequestedRegion", List.of("us-west-2")), null)),
                RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account, bedrock,
                        Map.of("modelId", geographic)));
        assertEquals(List.of(global, sonnet, regionless), routedOf(global, bedrock, account));
        assertEquals(Map.of("bedrock:InferenceProfileArn", List.of(global), "aws:RequestedRegion",
                        List.of("unspecified")),
                RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account, bedrock,
                        Map.of("modelId", global)).getLast().keys());
        // An application profile's models are checked with its ARN, in the Region the request called.
        assertEquals(List.of(new RequestResources.Routed(east, Map.of("bedrock:InferenceProfileArn",
                        List.of(application)), null)),
                RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account, bedrock,
                        Map.of("modelId", application)));
        // A profile of another Region is none a request in this one uses, whatever its record lists or its ARN gives.
        assertEquals(List.of(european), routedOf(european, bedrock, account));
        String westernGlobal = global.replace("us-east-1", "us-west-2");
        assertEquals(List.of(westernGlobal), routedOf(westernGlobal, bedrock, account));
        assertEquals(List.of(east), routedOf(east, bedrock, account));
        assertEquals(List.of(), RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account,
                bedrock, Map.of("modelId", east)));
        assertEquals(List.of(), RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account,
                null, Map.of("modelId", geographic)));
        assertFalse(RequestResources.routes("bedrock:GetInferenceProfile"));
    }

    /**
     * A request naming a cross-Region inference profile of a model whose page in the user guide says a request naming
     * it also needs {@code bedrock:InvokeModel} on the account's default project reaches that project through it, as
     * that action in a check of its own, not as a resource of the operation's own check: a Converse, and a
     * ConverseStream, whose own is {@code bedrock:InvokeModelWithResponseStream}. A GovCloud profile reaches the
     * GovCloud project; a profile of a model whose page says nothing of it reaches none.
     */
    @Test
    void aRequestNamingAProfileOfAModelNeedingTheDefaultProjectReachesItAsInvokeModel() {
        String account = "000000000000";
        String profile = "arn:aws:bedrock:us-east-1:" + account + ":inference-profile/us.openai.gpt-5.5";
        String project = "arn:aws:bedrock:us-east-1:" + account + ":project/default";
        StoredResourceArns bedrock = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "bedrock";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return List.of(value);
            }
        };

        for (String operation : List.of("bedrock:Converse", "bedrock:ConverseStream")) {
            assertEquals(List.of(new RequestResources.Routed(project, Map.of(), "bedrock:InvokeModel")),
                    RequestResources.routed(operation, json("{}"), "aws", "us-east-1", account, bedrock,
                            Map.of("modelId", profile)), operation);
            assertEquals(List.of(profile), RequestResources.of(operation, json("{}"), "aws", "us-east-1", account,
                    bedrock, Map.of("modelId", profile)), operation);
        }
        String govProfile = "arn:aws-us-gov:bedrock:us-gov-west-1:" + account
                + ":inference-profile/us-gov.openai.gpt-5.6-terra";
        assertEquals(List.of(new RequestResources.Routed("arn:aws-us-gov:bedrock:us-gov-west-1:" + account
                        + ":project/default", Map.of(), "bedrock:InvokeModel")),
                RequestResources.routed("bedrock:Converse", json("{}"), "aws-us-gov", "us-gov-west-1", account,
                        bedrock, Map.of("modelId", govProfile)));
        assertEquals(List.of(), RequestResources.routed("bedrock:Converse", json("{}"), "aws", "us-east-1", account,
                bedrock, Map.of("modelId", profile.replace("gpt-5.5", "gpt-oss-120b-1:0"))));
    }

    private static List<String> routedOf(String modelId, StoredResourceArns bedrock, String account) {
        return RequestResources.of("bedrock:Converse", json("{}"), "aws", "us-east-1", account, bedrock,
                Map.of("modelId", modelId)).stream().filter(arn -> !arn.contains(":project/")).toList();
    }

    /**
     * A create whose action acts on no type tags the resource it makes where its tagging action acts on that type,
     * and is itself checked on {@code *}: Resource Explorer's {@code CreateView} tags its view; a Cloud Map namespace
     * create, whose {@code TagResource} acts on no type, tags nothing of its own, so its tags go where it is checked.
     */
    @Test
    void aCreateActingOnNoTypeTagsWhatItMakesWhereItsTaggingActionActsOnIt() {
        ContainerRequestContext view = json("{\"ViewName\":\"team\"}");
        String made = "arn:aws:resource-explorer-2:us-east-1:000000000000:view/team/*";
        assertEquals(List.of(made), RequestResources.created("resource-explorer-2:CreateView",
                "resource-explorer-2:TagResource", view, "aws", "us-east-1", "000000000000", Map.of()));
        assertEquals(List.of(made), created("resource-explorer-2:CreateView", view));
        assertEquals(List.of(), of("resource-explorer-2:CreateView", view));
        assertEquals(List.of("arn:aws:oam:us-east-1:000000000000:sink/*"), RequestResources.created("oam:CreateSink",
                "oam:TagResource", json("{\"Name\":\"s\"}"), "aws", "us-east-1", "000000000000", Map.of()));
        ContainerRequestContext namespace = json("{\"Name\":\"ns\"}");
        assertEquals(List.of(), RequestResources.created("servicediscovery:CreateHttpNamespace",
                "servicediscovery:TagResource", namespace, "aws", "us-east-1", "000000000000", Map.of()));
        assertEquals(List.of("arn:aws:servicediscovery:us-east-1:000000000000:namespace/*"),
                created("servicediscovery:CreateHttpNamespace", namespace));
    }

    /**
     * A create whose action acts on other types tags the resource it makes when its request names it: MemoryDB's
     * {@code CreateCluster} tags its new cluster, not the multi-Region cluster it may join.
     */
    @Test
    void aCreateActingOnOtherTypesTagsTheResourceItMakes() {
        ContainerRequestContext cluster = json("{\"ClusterName\":\"cache\",\"MultiRegionClusterName\":\"global\","
                + "\"ACLName\":\"open-access\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}");
        assertEquals(List.of("arn:aws:memorydb:us-east-1:000000000000:cluster/cache"),
                created("memorydb:CreateCluster", cluster));
    }

    /**
     * A create tags what its tagging action takes of what it makes. Batch's RegisterJobDefinition makes a
     * {@code job-definition}, and {@code batch:TagResource} takes the revision it registers, the type whose format
     * lies within the definition's, its revision open, while the registration itself is checked on the definition;
     * Marketplace's StartChangeSet tags the change set it makes in the catalog the request names.
     */
    @Test
    void aCreateTagsWhatItsTaggingActionTakesOfWhatItMakes() {
        ContainerRequestContext definition = json("{\"jobDefinitionName\":\"nightly\",\"type\":\"container\"}");
        assertEquals(List.of("arn:aws:batch:us-east-1:000000000000:job-definition/nightly:*"),
                RequestResources.created("batch:RegisterJobDefinition", "batch:TagResource", definition, "aws",
                        "us-east-1", "000000000000", Map.of()));
        assertEquals(List.of("arn:aws:batch:us-east-1:000000000000:job-definition/nightly"),
                created("batch:RegisterJobDefinition", definition));
        assertEquals(List.of("arn:aws:aws-marketplace:us-east-1:000000000000:AWSMarketplace/ChangeSet/*"),
                RequestResources.created("aws-marketplace:StartChangeSet", "aws-marketplace:TagResource",
                        json("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[]}"), "aws", "us-east-1",
                        "000000000000", Map.of()));
    }

    /**
     * A batch the reference checks as its single operation's action names in each entry what that operation's request
     * names: BatchDescribeEntities an entity for each entry, by that entry's catalog and id, never one entry's catalog
     * with another's id, its entity type open as DescribeEntity's is, and Discovery's BatchGetProduct and BatchGetOffer
     * a product and an offer for each. StartChangeSet names the entity each change acts on by its {@code Identifier},
     * in the request's catalog, and a change naming none, as one creating it does, the catalog's open entity, as it is
     * when it is the only change; so is an ECS attribute naming no container instance beside one naming its own.
     */
    @Test
    void aBatchOrAChangeSetNamesTheEntityOfEachOfItsEntries() {
        String account = "arn:aws:aws-marketplace:us-east-1:000000000000:";
        assertEquals(List.of(account + "One/*/e-1", account + "Two/*/e-2"), of("aws-marketplace:BatchDescribeEntities",
                json("{\"EntityRequestList\":[{\"Catalog\":\"One\",\"EntityId\":\"e-1\"},"
                        + "{\"Catalog\":\"Two\",\"EntityId\":\"e-2\"}]}")));
        assertEquals(List.of(account + "AWSMarketplace/*/e-1"), of("aws-marketplace:BatchDescribeEntities",
                json("{\"EntityRequestList\":[{\"Catalog\":\"AWSMarketplace\",\"EntityId\":\"e-1\"}]}")));
        assertEquals(List.of("arn:aws:aws-marketplace:::catalog/*/product/prod-1",
                "arn:aws:aws-marketplace:::catalog/*/product/prod-2"), of("aws-marketplace:BatchGetProduct",
                json("{\"requests\":[{\"productId\":\"prod-1\"},{\"productId\":\"prod-2\",\"locale\":\"en\"}]}")));
        assertEquals(List.of("arn:aws:aws-marketplace:::catalog/*/offer/offer-1"), of("aws-marketplace:BatchGetOffer",
                json("{\"requests\":[{\"offerId\":\"offer-1\"}]}")));
        String change = "{\"ChangeType\":\"UpdateInformation\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\","
                + "\"Identifier\":\"%s\"},\"DetailsDocument\":{}}";
        String create = "{\"ChangeType\":\"CreateProduct\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\"}}";
        assertEquals(List.of(account + "AWSMarketplace/*/prod-1", account + "AWSMarketplace/*/prod-2",
                account + "AWSMarketplace/*/*"), of("aws-marketplace:StartChangeSet",
                json("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[" + change.formatted("prod-1") + ","
                        + change.formatted("prod-2") + "," + create + "]}")));
        assertEquals(List.of(account + "AWSMarketplace/*/*"), of("aws-marketplace:StartChangeSet",
                json("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[" + create + "]}")));
        String instances = "arn:aws:ecs:us-east-1:000000000000:container-instance/web/";
        assertEquals(List.of(instances + "ci-1", instances + "*"), of("ecs:PutAttributes",
                json("{\"cluster\":\"web\",\"attributes\":[{\"name\":\"a\",\"targetId\":\"ci-1\"},"
                        + "{\"name\":\"b\"}]}")));
    }

    /** A namespace's stored ARNs that find nothing, and act on the resource {@code arn} names in its own account. */
    private static StoredResourceArns reaching(String namespace, String arn) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return namespace;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public boolean reachedInItsAccount(String reached, String accountId) {
                return reached.equals(arn) && "000000000000".equals(accountId);
            }
        };
    }

    @Test
    void aTypesVariablesAreFilledFromTheRequestAndAListGivesAResourceForEachValue() {
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web",
                "arn:aws:ecr:us-east-1:000000000000:repository/api"), of("ecr:DescribeRepositories", json(
                "{\"repositoryNames\":[\"web\",\"api\"]}")));
        assertEquals(List.of("arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_abc"),
                of("cognito-idp:DescribeUserPool", json("{\"UserPoolId\":\"us-east-1_abc\"}")));
    }

    /** A value that is itself an ARN of the type names that resource. */
    @Test
    void aValueThatIsAnArnOfTheTypeNamesItsResource() {
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web"), of("ecr:DescribeRepositories", json(
                "{\"repositoryNames\":[\"arn:aws:ecr:us-east-1:000000000000:repository/web\"]}")));
    }

    /** The service mints a new target group's id, so it is open. */
    @Test
    void aVariableTheRequestDoesNotFillIsOpen() {
        assertEquals(List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/*"),
                of("elasticloadbalancing:CreateTargetGroup",
                        form("Action=CreateTargetGroup&Name=web&Protocol=HTTP&Port=80")));
    }

    /** A v2 load balancer's type, application when none is given, picks the ARN it is created under. */
    @Test
    void aLoadBalancerIsCreatedUnderTheArnOfItsType() {
        String prefix = "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/";
        assertEquals(List.of(prefix + "app/web/*"), of("elasticloadbalancing:CreateLoadBalancer",
                form("Action=CreateLoadBalancer&Name=web")));
        assertEquals(List.of(prefix + "net/web/*"), of("elasticloadbalancing:CreateLoadBalancer",
                form("Action=CreateLoadBalancer&Name=web&Type=network")));
        assertEquals(List.of(prefix + "gwy/web/*"), of("elasticloadbalancing:CreateLoadBalancer",
                form("Action=CreateLoadBalancer&Name=web&Type=gateway")));
        assertEquals(List.of(), of("elasticloadbalancing:CreateLoadBalancer",
                form("Action=CreateLoadBalancer&Name=web&Type=other")));
        // The classic API names it by LoadBalancerName.
        assertEquals(List.of(prefix + "classic"), of("elasticloadbalancing:CreateLoadBalancer",
                form("Action=CreateLoadBalancer&LoadBalancerName=classic&Listeners.member.1.Protocol=HTTP")));
    }

    /**
     * A listener is made under a load balancer, and a rule under a listener: their ARNs are the parent's with its
     * type word replaced and their own id open, of the parent's type.
     */
    @Test
    void aResourceCreatedUnderAParentIsNamedFromTheParentsArn() {
        String prefix = "arn:aws:elasticloadbalancing:us-east-1:000000000000:";
        assertEquals(List.of(prefix + "listener/app/web/abc/*"), created("elasticloadbalancing:CreateListener", form(
                "Action=CreateListener&LoadBalancerArn=" + prefix + "loadbalancer/app/web/abc&Protocol=HTTP&Port=80")));
        assertEquals(List.of(prefix + "listener/net/web/abc/*"), created("elasticloadbalancing:CreateListener", form(
                "Action=CreateListener&LoadBalancerArn=" + prefix + "loadbalancer/net/web/abc&Protocol=TCP&Port=80")));
        assertEquals(List.of(prefix + "listener-rule/app/web/abc/def/*"), created("elasticloadbalancing:CreateRule",
                form("Action=CreateRule&ListenerArn=" + prefix + "listener/app/web/abc/def&Priority=1")));
        // A parent of another account is named as given and as the caller's own.
        assertEquals(List.of("arn:aws:elasticloadbalancing:us-east-1:111122223333:listener/app/web/abc/*",
                prefix + "listener/app/web/abc/*"), created("elasticloadbalancing:CreateListener", form(
                "Action=CreateListener&LoadBalancerArn=arn:aws:elasticloadbalancing:us-east-1:111122223333:"
                        + "loadbalancer/app/web/abc")));
        // An ARN of no parent, a create of a type its action acts on, and no create name nothing.
        assertEquals(List.of(), created("elasticloadbalancing:CreateListener",
                form("Action=CreateListener&LoadBalancerArn=" + prefix + "targetgroup/web/abc")));
        assertEquals(List.of(), created("elasticloadbalancing:CreateTargetGroup",
                form("Action=CreateTargetGroup&Name=web")));
        assertEquals(List.of(), created("elasticloadbalancing:DeleteListener",
                form("Action=DeleteListener&ListenerArn=" + prefix + "listener/app/web/abc/def")));
    }

    /**
     * The operation is the one the request is dispatched as: an {@code X-Amz-Target} or {@code Action} naming
     * another, whose members name an allowed resource, does not change what it is checked on.
     */
    @Test
    void theOperationIsTheOneTheRequestIsDispatchedAsNotOneTheRequestNames() {
        ContainerRequestContext request = json("{\"name\":\"allowed\",\"stateMachineArn\":\"" + MACHINE + "\"}");
        when(request.getHeaderString("X-Amz-Target")).thenReturn("AWSStepFunctions.CreateStateMachine");
        assertEquals(List.of(MACHINE), of("states:DescribeStateMachine", request));
        String group = "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/1";
        assertEquals(List.of(group), of("elasticloadbalancing:DeleteTargetGroup",
                form("Action=CreateTargetGroup&Name=allowed&TargetGroupArn=" + group)));
        assertEquals(List.of(), created("elasticloadbalancing:DeleteLoadBalancer", form("Action=CreateListener"
                + "&LoadBalancerArn=arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/web/abc")));
    }

    @Test
    void aFormsListIsReadFromOneToTheFirstMissingNumber() {
        String prefix = "arn:aws:elasticbeanstalk:us-east-1:000000000000:application/";
        assertEquals(List.of(prefix + "a", prefix + "b"), of("elasticbeanstalk:DescribeApplications", form(
                "Action=DescribeApplications&ApplicationNames.member.1=a&ApplicationNames.member.2=b"
                        + "&ApplicationNames.member.4=c")));
    }

    /**
     * An Elastic Beanstalk environment a request names by its id alone, its name left out, is the one Elastic
     * Beanstalk finds of that id, or any environment when it finds none; a name given names it, the id beside it read
     * no more.
     */
    @Test
    void anElasticBeanstalkEnvironmentNamedByItsIdAloneIsTheOneOfThatId() {
        String prefix = "arn:aws:elasticbeanstalk:us-east-1:000000000000:environment/";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.findByMembers("environment", List.of("EnvironmentId"), List.of("e-one"), "us-east-1"))
                .thenReturn(Optional.of(prefix + "shop/prod"));
        when(stored.findByMembers("environment", List.of("SourceEnvironmentId"), List.of("e-one"), "us-east-1"))
                .thenReturn(Optional.of(prefix + "shop/prod"));
        for (String operation : List.of("TerminateEnvironment", "UpdateEnvironment", "RestartAppServer")) {
            assertEquals(List.of(prefix + "shop/prod"), of("elasticbeanstalk:" + operation,
                    form("Action=" + operation + "&EnvironmentId=e-one"), stored), operation);
            assertEquals(List.of(prefix + "*/*"), of("elasticbeanstalk:" + operation,
                    form("Action=" + operation + "&EnvironmentId=e-none"), stored), operation);
            assertEquals(List.of(prefix + "*/*"), of("elasticbeanstalk:" + operation,
                    form("Action=" + operation + "&EnvironmentId=e-one")), operation);
            assertEquals(List.of(prefix + "*/test"), of("elasticbeanstalk:" + operation,
                    form("Action=" + operation + "&EnvironmentName=test&EnvironmentId=e-one"), stored), operation);
        }
        assertEquals(List.of(prefix + "shop/prod"), of("elasticbeanstalk:SwapEnvironmentCNAMEs",
                form("Action=SwapEnvironmentCNAMEs&SourceEnvironmentId=e-one&DestinationEnvironmentId=e-two"),
                stored));
    }

    /**
     * A point-in-time restore naming its source DB instance by its resource ID alone, its identifier left out, is
     * checked on the instance RDS finds of that resource ID ("The resource ID of the source DB instance from which to
     * restore"), or on any DB instance when it finds none; an identifier given names it, the resource ID beside it read
     * no more, and a blank one is read as left out.
     */
    @Test
    void aPointInTimeRestoreNamingItsSourceByItsResourceIdIsCheckedOnTheInstanceOfThatId() {
        String prefix = "arn:aws:rds:us-east-1:000000000000:db:";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.findByMembers("db", List.of("SourceDbiResourceId"), List.of("db-SOURCE"), "us-east-1"))
                .thenReturn(Optional.of(prefix + "source"));
        String restore = "Action=RestoreDBInstanceToPointInTime&TargetDBInstanceIdentifier=restored"
                + "&UseLatestRestorableTime=true";
        String operation = "rds:RestoreDBInstanceToPointInTime";
        assertEquals(List.of(prefix + "source"), of(operation, form(restore + "&SourceDbiResourceId=db-SOURCE"),
                stored));
        assertEquals(List.of(prefix + "*"), of(operation, form(restore + "&SourceDbiResourceId=db-GONE"), stored));
        assertEquals(List.of(prefix + "named"), of(operation,
                form(restore + "&SourceDBInstanceIdentifier=named&SourceDbiResourceId=db-SOURCE"), stored));
        assertEquals(List.of(prefix + "source"), of(operation,
                form(restore + "&SourceDBInstanceIdentifier=%20&SourceDbiResourceId=db-SOURCE"), stored));
    }

    /**
     * The table finds a DB instance of the rds namespace by its resource ID alone, as the point-in-time restore's
     * {@code SourceDbiResourceId}: RDS answers each such find by resource ID, so a find by another member must change
     * that reader too.
     */
    @Test
    void theTableFindsADbInstanceByItsResourceIdAlone() {
        Set<List<String>> found = new HashSet<>();
        RequestResourceMembers.table().operations().forEach((operation, resources) -> {
            if (operation.startsWith("rds:")) {
                resources.stream().filter(resource -> List.of("db").equals(resource.types())
                                && !resource.find().isEmpty())
                        .forEach(resource -> found.add(resource.find().stream()
                                .map(RequestResourceMembers.Member::path).toList()));
            }
        });
        assertEquals(Set.of(List.of("SourceDbiResourceId")), found);
    }

    /**
     * Both Elastic Load Balancing APIs' handlers read each list through AwsQueryLists, so each resource a tag call
     * names is checked, the one after a gap too.
     */
    @Test
    void anElasticLoadBalancingFormsListIsReadPastAGapAsItsHandlersReadIt() {
        String first = "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/a/1";
        String second = "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/b/2";
        String third = "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/c/3";
        assertEquals(List.of(first, second, third), of("elasticloadbalancing:AddTags", form("Action=AddTags"
                + "&ResourceArns.member.1=" + first + "&ResourceArns.2=" + second
                + "&ResourceArns.member.4=" + third + "&Tags.member.1.Key=team")));
        // A classic load balancer goes by its name.
        assertEquals(List.of("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/classic"),
                of("elasticloadbalancing:DeleteLoadBalancer",
                        form("Action=DeleteLoadBalancer&LoadBalancerName=classic")));
    }

    /**
     * CloudWatch's Query handler reads each list through AwsQueryLists, every member in index order past a gap and in
     * either spelling, so the alarms and dashboards a delete acts on are each checked, the one after a gap too.
     */
    @Test
    void aCloudWatchFormsListIsReadPastAGapAsItsHandlerReadsIt() {
        String alarm = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:";
        assertEquals(List.of(alarm + "a", alarm + "c", alarm + "b"), of("cloudwatch:DeleteAlarms",
                form("Action=DeleteAlarms&AlarmNames.member.3=b&AlarmNames.member.1=a&AlarmNames.2=c")));
        assertEquals(List.of("arn:aws:cloudwatch::000000000000:dashboard/a",
                "arn:aws:cloudwatch::000000000000:dashboard/b"), of("cloudwatch:DeleteDashboards",
                form("Action=DeleteDashboards&DashboardNames.member.1=a&DashboardNames.member.4=b")));
    }

    /**
     * A member is read as its handler reads it: a list only from a list, so a single name for one gives none, as
     * ECR's handler then lists every repository, a number, boolean or null as its text, and a structure as none.
     */
    @Test
    void aMemberIsReadAsItsHandlerReadsIt() {
        assertEquals(List.of(), of("ecr:DescribeRepositories", json("{\"repositoryNames\":\"allowed\"}")));
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/123",
                "arn:aws:ecr:us-east-1:000000000000:repository/null"),
                of("ecr:DescribeRepositories", json("{\"repositoryNames\":[123,{\"a\":1},null]}")));
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/7"),
                of("ecr:DeleteRepository", json("{\"repositoryName\":7}")));
        assertEquals(List.of(), of("ecr:DeleteRepository", json("{\"repositoryName\":[\"web\"]}")));
    }

    /**
     * ECR's {@code registryId} selects the registry its handler acts in, so the repositories are that account's, and
     * the caller's of that name too, as another account's resource is named, unless the service says it acts on that
     * account's there, as ECR does; one that is no account id names none.
     */
    @Test
    void aRepositoryIsInTheRegistryTheRequestNames() {
        String other = "arn:aws:ecr:us-east-1:111122223333:repository/web";
        assertEquals(List.of(other, "arn:aws:ecr:us-east-1:000000000000:repository/web"),
                of("ecr:DescribeRepositories",
                        json("{\"registryId\":\"111122223333\",\"repositoryNames\":[\"web\"]}")));
        assertEquals(List.of(other), of("ecr:DescribeRepositories",
                json("{\"registryId\":\"111122223333\",\"repositoryNames\":[\"web\"]}"), reaching("ecr", other)));
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web"), of("ecr:DescribeRepositories",
                json("{\"repositoryNames\":[\"web\"]}")));
        assertEquals(List.of(), of("ecr:DescribeRepositories",
                json("{\"registryId\":\"1:2\",\"repositoryNames\":[\"web\"]}")));
        // A JSON null is no registry, as ECR reads it: the caller's.
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web"), of("ecr:DescribeRepositories",
                json("{\"registryId\":null,\"repositoryNames\":[\"web\"]}")));
        // The scanning configuration's request has no registryId: its repositories are the caller's.
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web"),
                of("ecr:BatchGetRepositoryScanningConfiguration",
                        json("{\"registryId\":\"111122223333\",\"repositoryNames\":[\"web\"]}")));
    }

    /**
     * Step Functions Local's {@code <stateMachineArn>#<test case>} is no ARN AWS has, and neither botocore nor the
     * Service Reference says to read it otherwise, so a request giving one is checked on it as given.
     */
    @Test
    void aStateMachinesTestCaseIsCheckedAsGiven() {
        assertEquals(List.of(MACHINE + "#HappyPath"), of("states:StartExecution",
                json("{\"stateMachineArn\":\"" + MACHINE + "#HappyPath\"}")));
        assertEquals(List.of(MACHINE + "#x"), of("states:DescribeStateMachine",
                json("{\"stateMachineArn\":\"" + MACHINE + "#x\"}")));
        assertEquals(List.of("arn:aws:states:us-east-1:000000000000:execution:orders:*"), created("states:StartExecution",
                json("{\"stateMachineArn\":\"" + MACHINE + "\"}")));
    }

    /**
     * Step Functions checks a version or an alias on its state machine's ARN, so a request naming one is checked on
     * the state machine, and an execution it starts is the state machine's; other types keep their ARN whole.
     */
    @Test
    void aVersionOrAnAliasIsCheckedOnItsStateMachine() {
        assertEquals(List.of(MACHINE), of("states:DescribeStateMachineAlias",
                json("{\"stateMachineAliasArn\":\"" + MACHINE + ":PROD\"}")));
        assertEquals(List.of(MACHINE), of("states:DeleteStateMachineVersion",
                json("{\"stateMachineVersionArn\":\"" + MACHINE + ":3\"}")));
        assertEquals(List.of(MACHINE), of("states:DescribeStateMachine", json("{\"stateMachineArn\":\"" + MACHINE + ":1\"}")));
        assertEquals(List.of(MACHINE), of("states:StartExecution",
                json("{\"stateMachineArn\":\"" + MACHINE + ":PROD\"}")));
        assertEquals(List.of("arn:aws:states:us-east-1:000000000000:execution:orders:*"), created("states:StartExecution",
                json("{\"stateMachineArn\":\"" + MACHINE + ":PROD\"}")));
        String execution = "arn:aws:states:us-east-1:000000000000:execution:orders:run-1";
        assertEquals(List.of(execution), of("states:DescribeExecution", json("{\"executionArn\":\"" + execution + "\"}")));
    }

    /**
     * An ARN inside a structure, or inside each of a list's structures, names its resource as a top-level one does:
     * {@code SetRulePriorities} acts on the rules its priorities name, an element without one passed over, as its
     * handler passes over it, and an alias acts on the state machine its versions are of.
     */
    @Test
    void anArnInsideAStructureNamesItsResource() {
        String prefix = "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener-rule/app/web/abc/def/";
        assertEquals(List.of(prefix + "1", prefix + "2", prefix + "4"), of("elasticloadbalancing:SetRulePriorities", form(
                "Action=SetRulePriorities&RulePriorities.member.1.RuleArn=" + prefix + "1&RulePriorities.member.1.Priority=5"
                        + "&RulePriorities.member.2.RuleArn=" + prefix + "2&RulePriorities.member.2.Priority=6"
                        + "&RulePriorities.member.3.Priority=7&RulePriorities.member.4.RuleArn=" + prefix + "4")));
        assertEquals(List.of(prefix + "1"), of("elasticloadbalancing:SetRulePriorities",
                json("{\"RulePriorities\":[{\"RuleArn\":\"" + prefix + "1\"},\"" + prefix + "2\",{\"Priority\":1}]}")));
        assertEquals(List.of(MACHINE), of("states:CreateStateMachineAlias", json("{\"name\":\"PROD\","
                + "\"routingConfiguration\":[{\"stateMachineVersionArn\":\"" + MACHINE + ":1\",\"weight\":90},"
                + "{\"stateMachineVersionArn\":\"" + MACHINE + ":2\",\"weight\":10}]}")));
        assertEquals(List.of(MACHINE), of("states:UpdateStateMachineAlias", json("{\"stateMachineAliasArn\":\""
                + MACHINE + ":PROD\",\"routingConfiguration\":[{\"stateMachineVersionArn\":\"" + MACHINE + ":2\"}]}")));
        // An ARN there of a type the action does not act on is not checked: a rule's target group.
        String listener = "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/web/abc/def";
        assertEquals(List.of(listener), of("elasticloadbalancing:CreateRule", form("Action=CreateRule&ListenerArn="
                + listener + "&Actions.member.1.Type=forward&Actions.member.1.TargetGroupArn="
                + "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/1")));
    }

    /**
     * An EventBridge rule is on the event bus its request names, by name or ARN, or on the default one when it names
     * none, whose rules have no bus in their ARN; a bus of another account names that account's rule, as given and
     * as the caller's own, which Floci acts on.
     */
    @Test
    void aRuleIsOnTheEventBusItsRequestNames() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        assertEquals(List.of(events + "rule/r"), of("events:DescribeRule", json("{\"Name\":\"r\"}"), EVENTS));
        assertEquals(List.of(events + "rule/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":\"default\"}"), EVENTS));
        assertEquals(List.of(events + "rule/orders/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":\"orders\"}"), EVENTS));
        assertEquals(List.of(events + "rule/orders/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":\"" + events + "event-bus/orders\"}"), EVENTS));
        assertEquals(List.of(events + "rule/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":\"" + events + "event-bus/default\"}"), EVENTS));
        assertEquals(List.of("arn:aws:events:eu-west-1:111122223333:rule/orders/r",
                "arn:aws:events:us-east-1:111122223333:rule/orders/r", "arn:aws:events:eu-west-1:000000000000:rule/orders/r",
                events + "rule/orders/r"), of("events:DescribeRule", json("{\"Name\":\"r\",\"EventBusName\":"
                + "\"arn:aws:events:eu-west-1:111122223333:event-bus/orders\"}"), EVENTS));
        // A target's rule is named by Rule.
        assertEquals(List.of(events + "rule/orders/r"), of("events:PutTargets", json("{\"Rule\":\"r\","
                + "\"EventBusName\":\"orders\",\"Targets\":[{\"Id\":\"1\",\"Arn\":\"arn:aws:sqs:us-east-1:000000000000:q\"}]}"), EVENTS));
        // A request naming no event bus describes the default one.
        assertEquals(List.of(events + "event-bus/default"), of("events:DescribeEventBus", json("{}"), EVENTS));
        assertEquals(List.of(events + "event-bus/orders"), of("events:DescribeEventBus", json("{\"Name\":\"orders\"}"), EVENTS));
        assertEquals(List.of(events + "event-bus/orders"), of("events:DescribeEventBus",
                json("{\"Name\":\"" + events + "event-bus/orders\"}"), EVENTS));
    }

    /**
     * A rule on another account's default event bus is that account's, checked as the caller's too, and a bus ARN
     * leaving its account and Region empty, or a null bus, names the caller's, which the handler acts on.
     */
    @Test
    void aRuleIsOnTheEventBusItsHandlerActsOn() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        assertEquals(List.of("arn:aws:events:us-east-1:111122223333:rule/r", events + "rule/r"),
                of("events:DescribeRule", json("{\"Name\":\"r\",\"EventBusName\":"
                + "\"arn:aws:events:us-east-1:111122223333:event-bus/default\"}"), EVENTS));
        assertEquals(List.of(events + "rule/orders/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":\"arn:aws:events:::event-bus/orders\"}"), EVENTS));
        assertEquals(List.of(events + "rule/r"), of("events:DescribeRule",
                json("{\"Name\":\"r\",\"EventBusName\":null}"), EVENTS));
        assertEquals(List.of(events + "event-bus/orders"), of("events:DescribeEventBus",
                json("{\"Name\":\"arn:aws:events:::event-bus/orders\"}"), EVENTS));
        assertEquals(List.of(events + "event-bus/default"), of("events:DescribeEventBus", json("{\"Name\":null}"), EVENTS));
    }

    /**
     * Each {@code PutEvents} entry is published to the event bus it names, by name or ARN, in the account and Region
     * that ARN gives, or to the default one when it names none, gives a null or a blank; a request publishing nothing
     * names no bus.
     */
    @Test
    void eachEntryIsOnTheEventBusItNames() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        // An entry naming no bus is on the default one, which EventBridge gives (StoredResourceArns.findDefault).
        assertEquals(List.of(events + "event-bus/default", events + "event-bus/orders", events + "event-bus/audit"),
                of("events:PutEvents", json("{\"Entries\":[{\"EventBusName\":\"orders\"},{\"Source\":\"s\"},"
                        + "{\"EventBusName\":\"audit\"},{\"EventBusName\":\"orders\"}]}"), EVENTS));
        assertEquals(List.of(events + "event-bus/default"), of("events:PutEvents",
                json("{\"Entries\":[{\"EventBusName\":null},{\"EventBusName\":\"\"},{\"EventBusName\":\" \"}]}"), EVENTS));
        // Each ARN puts its entry's bus in its own account and Region, checked as the caller's too.
        assertEquals(List.of("arn:aws:events:eu-west-1:111122223333:event-bus/orders",
                "arn:aws:events:us-east-1:111122223333:event-bus/orders",
                "arn:aws:events:eu-west-1:000000000000:event-bus/orders", events + "event-bus/orders",
                events + "event-bus/audit", "arn:aws:events:us-east-1:444455556666:event-bus/billing",
                events + "event-bus/billing"), of("events:PutEvents", json("{\"Entries\":["
                + "{\"EventBusName\":\"arn:aws:events:eu-west-1:111122223333:event-bus/orders\"},"
                + "{\"EventBusName\":\"audit\"},"
                + "{\"EventBusName\":\"arn:aws:events:us-east-1:444455556666:event-bus/billing\"}]}"), EVENTS));
        assertEquals(List.of(events + "event-bus/orders"), of("events:PutEvents",
                json("{\"Entries\":[{\"EventBusName\":\"arn:aws:events:::event-bus/orders\"}]}"), EVENTS));
        assertEquals(List.of(), of("events:PutEvents", json("{\"Entries\":[]}"), EVENTS));
        assertEquals(List.of(), of("events:PutEvents", json("{}"), EVENTS));
        // A form's entries run from 1 to the first it gives nothing of.
        assertEquals(List.of(events + "event-bus/default", events + "event-bus/orders"), of("events:PutEvents",
                form("Action=PutEvents&Entries.member.1.EventBusName=orders&Entries.member.2.Source=s"
                        + "&Entries.member.4.EventBusName=late"), EVENTS));
    }

    /**
     * Each entry of a {@code PutEvents}, which AWS authorizes one by one, is a request of its own, on the bus it alone
     * names, read as the request's are, so an entry is checked on no other entry's bus; a form and an action of no
     * list of entries give none.
     */
    @Test
    void eachEntryIsCheckedOnTheEventBusItAloneNames() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        String billing = "arn:aws:events:us-east-1:444455556666:event-bus/billing";
        assertEquals(List.of(List.of(events + "event-bus/orders"), List.of(events + "event-bus/default"),
                        List.of(billing, events + "event-bus/billing"), List.of(events + "event-bus/orders")),
                eachEntry("events:PutEvents", json("{\"Entries\":[{\"EventBusName\":\"orders\"},{\"Source\":\"s\"},"
                        + "{\"EventBusName\":\"" + billing + "\"},{\"EventBusName\":\"orders\"}]}")));
        assertEquals(List.of(List.of(events + "event-bus/orders")),
                eachEntry("events:PutEvents", json("{\"Entries\":[{\"EventBusName\":\"orders\"}]}")));
        assertNull(eachEntry("events:PutEvents", json("{\"Entries\":{\"EventBusName\":\"orders\"}}")));
        assertNull(eachEntry("events:PutEvents",
                form("Action=PutEvents&Entries.member.1.EventBusName=orders&Entries.member.2.EventBusName=audit")));
        assertNull(eachEntry("events:PutRule", json("{\"Name\":\"r\",\"EventBusName\":\"orders\"}")));
    }

    private static List<List<String>> eachEntry(String operation, ContainerRequestContext request) {
        List<ObjectNode> entries = RequestResources.entryRequests(operation, operation, request);
        return entries == null ? null : entries.stream().map(entry -> RequestResources.of(operation, request, entry,
                "aws", "us-east-1", "000000000000", EVENTS, Map.of())).toList();
    }

    /**
     * An EventBridge V2 request, checked as the same {@code events} actions, names its bus or subscriber by ARN and
     * never the default bus, and a create makes an {@code event-busv2}, whose id V2 mints. EventBridge's own requests
     * still name their bus by Name.
     */
    @Test
    void anEventBridgeV2RequestIsOnTheBusOrSubscriberItsArnNames() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        String bus = events + "event-busv2/orders/a1b2c3d4";
        String subscriber = events + "subscriber/audit/e5f6g7h8";
        assertEquals(List.of(bus), of("events:PutEvents",
                v2("{\"EventBusArn\":\"" + bus + "\",\"Entries\":[{\"Source\":\"s\",\"DetailType\":\"d\"}]}")));
        assertEquals(List.of(bus), of("events:DescribeEventBus", v2("{\"EventBusArn\":\"" + bus + "\"}")));
        assertEquals(List.of(bus), of("events:DeleteEventBus", v2("{\"EventBusArn\":\"" + bus + "\"}")));
        assertEquals(List.of(subscriber), of("events:DescribeSubscriber",
                v2("{\"SubscriberArn\":\"" + subscriber + "\"}")));
        assertEquals(List.of(subscriber), of("events:UpdateSubscriber",
                v2("{\"SubscriberArn\":\"" + subscriber + "\",\"State\":\"STOPPED\"}")));
        assertEquals(List.of(subscriber), of("events:DeleteSubscriber",
                v2("{\"SubscriberArn\":\"" + subscriber + "\"}")));
        // A subscriber is made on the bus it names, its target and role naming neither.
        assertEquals(List.of(bus, events + "subscriber/audit/*"), of("events:CreateSubscriber",
                v2("{\"Name\":\"audit\",\"EventBusArn\":\"" + bus + "\",\"InvokeConfiguration\":{"
                        + "\"TargetArn\":\"arn:aws:sqs:us-east-1:000000000000:q\","
                        + "\"RoleArn\":\"arn:aws:iam::000000000000:role/r\"}}")));
        assertEquals(List.of(events + "subscriber/audit/*"), created("events:CreateSubscriber",
                v2("{\"Name\":\"audit\",\"EventBusArn\":\"" + bus + "\"}")));
        assertEquals(List.of(events + "event-busv2/orders/*"), of("events:CreateEventBus",
                v2("{\"Name\":\"orders\"}")));
        assertEquals(List.of(), created("events:CreateEventBus", v2("{\"Name\":\"orders\"}")));

        assertEquals(List.of(events + "event-bus/orders"), of("events:CreateEventBus", v1("{\"Name\":\"orders\"}")));
        assertEquals(List.of(events + "event-bus/orders"), created("events:CreateEventBus",
                v1("{\"Name\":\"orders\",\"DeadLetterConfig\":{\"Arn\":\"" + events + "event-bus/other\"}}")));
        assertEquals(List.of(events + "event-bus/orders"), of("events:DeleteEventBus", v1("{\"Name\":\"orders\"}")));
        assertEquals(List.of(events + "event-bus/orders"), of("events:UpdateEventBus",
                v1("{\"Name\":\"orders\",\"Description\":\"d\"}")));
        assertEquals(List.of("arn:aws:events:us-east-1::event-source/aws.partner/acme/orders"),
                of("events:DescribeEventSource", v1("{\"Name\":\"aws.partner/acme/orders\"}")));
    }

    /**
     * Which API's resources a request is checked on is the API serving it, never a member it gives: an EventBridge
     * request naming a V2 bus's ARN beside its own bus, or giving V2's ClientToken, is checked on the bus its handler
     * acts on, and a request no service is known to serve is checked on both.
     */
    @Test
    void aMemberOfTheOtherApiDoesNotChooseTheResourceChecked() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        String v2Bus = events + "event-busv2/open/a1b2c3d4";
        String withV2Arn = "{\"Name\":\"locked\",\"EventBusArn\":\"" + v2Bus + "\"}";
        for (String operation : List.of("events:DeleteEventBus", "events:DescribeEventBus", "events:UpdateEventBus")) {
            assertEquals(List.of(events + "event-bus/locked"), of(operation, v1(withV2Arn)), operation);
            assertEquals(List.of(v2Bus, events + "event-bus/locked"), of(operation, json(withV2Arn)), operation);
        }
        assertEquals(List.of(events + "event-bus/locked"), of("events:PutEvents", v1("{\"EventBusArn\":\"" + v2Bus
                + "\",\"Entries\":[{\"EventBusName\":\"locked\",\"Source\":\"s\"}]}")));
        assertEquals(List.of(events + "event-bus/locked"), of("events:CreateEventBus",
                v1("{\"Name\":\"locked\",\"ClientToken\":\"t\"}")));
        assertEquals(List.of(v2Bus), of("events:DeleteEventBus", v2(withV2Arn)));
    }

    @Test
    void incompleteStoredSelectorsRetainNoResourceThroughTheDefaultLookup() {
        for (String operation : List.of("events:DescribeConnection", "application-autoscaling:DeleteScalingPolicy",
                "redshift-data:ListSchemas")) {
            AtomicInteger lookups = new AtomicInteger();
            StoredResourceArns stored = new StoredResourceArns() {
                @Override
                public String namespace() {
                    return operation.substring(0, operation.indexOf(':'));
                }

                @Override
                public Optional<String> find(String type, List<String> names, String region) {
                    assertEquals(List.of(), names);
                    lookups.incrementAndGet();
                    return Optional.empty();
                }
            };
            assertEquals(List.of(), RequestResources.of(operation, json("{}"), "aws", "us-east-1",
                    "000000000000", stored), operation);
            assertEquals(operation.startsWith("events:") ? 0 : 1, lookups.get(), operation);
        }
    }

    /**
     * A connection or an API destination, whose ARN EventBridge follows with an id it mints after the name, is the
     * one stored under the name the request gives, and has that id open when none is or nothing looks it up.
     */
    @Test
    void aResourceWhoseIdItsServiceMintsIsTheOneStoredUnderItsName() {
        String events = "arn:aws:events:us-east-1:000000000000:";
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "events";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return List.of("web").equals(names) && "us-east-1".equals(region)
                        ? Optional.of(events + type + "/web/1234") : Optional.empty();
            }
        };
        assertEquals(List.of(events + "connection/web/1234"), RequestResources.of("events:DescribeConnection",
                json("{\"Name\":\"web\"}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(events + "api-destination/web/1234"), RequestResources.of(
                "events:DescribeApiDestination", json("{\"Name\":\"web\"}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(events + "connection/other/*"), RequestResources.of("events:DescribeConnection",
                json("{\"Name\":\"other\"}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(events + "connection/web/*"), of("events:DescribeConnection", json("{\"Name\":\"web\"}")));
        // A create names the connection it uses by its ARN, the id given, and has its own id open.
        assertEquals(List.of(events + "connection/web/1234", events + "api-destination/new/*"), RequestResources.of(
                "events:CreateApiDestination", json("{\"Name\":\"new\",\"ConnectionArn\":\"" + events
                + "connection/web/1234\"}"), "aws", "us-east-1", "000000000000", stored));
    }

    /**
     * A key is named by its id or by an alias, and an alias names the key it points at, so a request naming a key by
     * an alias is checked on the key the alias names, as the handler resolves it: an allow scoped to that key passes
     * and a deny scoped to it holds, whichever of the two names the request used. The alias itself is checked on its
     * own ARN, and the tagging operations on the key their {@code ResourceArn} names.
     */
    @Test
    void aKeyIsCheckedOnTheKeyItsNameNames() {
        String key = "arn:aws:payment-cryptography:us-east-1:000000000000:key/abc123";
        String alias = "arn:aws:payment-cryptography:us-east-1:000000000000:alias/team/card-key";
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "payment-cryptography";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                if (!"us-east-1".equals(region)) {
                    return Optional.empty();
                }
                return switch (type) {
                    case "key" -> List.of("alias/team/card-key").equals(names) || List.of("abc123").equals(names)
                            ? Optional.of(key) : Optional.empty();
                    case "alias" -> List.of("alias/team/card-key").equals(names) ? Optional.of(alias) : Optional.empty();
                    default -> Optional.empty();
                };
            }
        };
        // A key named by an alias is checked on the key the alias points at.
        assertEquals(List.of(key), RequestResources.of("payment-cryptography:GetKey",
                json("{\"KeyIdentifier\":\"alias/team/card-key\"}"), "aws", "us-east-1", "000000000000", stored));
        // A key named by its id is checked on that key.
        assertEquals(List.of(key), RequestResources.of("payment-cryptography:GetKey",
                json("{\"KeyIdentifier\":\"abc123\"}"), "aws", "us-east-1", "000000000000", stored));
        // A key named by its ARN is checked on that ARN.
        assertEquals(List.of(key), RequestResources.of("payment-cryptography:GetKey",
                json("{\"KeyIdentifier\":\"" + key + "\"}"), "aws", "us-east-1", "000000000000", stored));
        // The alias operations are checked on the alias they name.
        assertEquals(List.of(alias), RequestResources.of("payment-cryptography:GetAlias",
                json("{\"AliasName\":\"alias/team/card-key\"}"), "aws", "us-east-1", "000000000000", stored));
        // The tagging operations are checked on the key their ResourceArn names.
        assertEquals(List.of(key), RequestResources.of("payment-cryptography:TagResource",
                json("{\"ResourceArn\":\"" + key + "\"}"), "aws", "us-east-1", "000000000000", stored));
    }

    /**
     * A snapshot another account shares is named by its name and the {@code ownerAccount} of that account: it is that
     * account's snapshot the request acts on, the one {@code findInAccount} gives or else the owner's ARN with its id
     * open, and a request naming no owner acts on the caller's own.
     */
    @Test
    void aResourceFoundByMembersIsInTheAccountItsAccountMemberGives() {
        String own = "arn:aws:redshift-serverless:us-east-1:000000000000:snapshot/own-id";
        String theirs = "arn:aws:redshift-serverless:us-east-1:111111111111:snapshot/their-id";
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "redshift-serverless";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return List.of("snap").equals(names) ? Optional.of(own) : Optional.empty();
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                return "111111111111".equals(account) && List.of("snap").equals(names)
                        ? Optional.of(theirs) : Optional.empty();
            }
        };
        assertEquals(List.of(own), RequestResources.of("redshift-serverless:GetSnapshot",
                json("{\"snapshotName\":\"snap\"}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(theirs), RequestResources.of("redshift-serverless:GetSnapshot",
                json("{\"snapshotName\":\"snap\",\"ownerAccount\":\"111111111111\"}"), "aws", "us-east-1",
                "000000000000", stored));
        // A snapshot the owner has none of by that name has its id open in the owner's account.
        assertEquals(List.of("arn:aws:redshift-serverless:us-east-1:222222222222:snapshot/*"),
                RequestResources.of("redshift-serverless:GetSnapshot",
                        json("{\"snapshotName\":\"other\",\"ownerAccount\":\"222222222222\"}"), "aws",
                        "us-east-1", "000000000000", stored));
        // An owner that is no account id names no resource.
        assertEquals(List.of(), RequestResources.of("redshift-serverless:GetSnapshot",
                json("{\"snapshotName\":\"snap\",\"ownerAccount\":\"nope\"}"), "aws", "us-east-1",
                "000000000000", stored));
    }

    /**
     * A scalable target's ARN is all the id Application Auto Scaling mints, while its requests name it by its service
     * namespace, resource id and scalable dimension: it is the one stored under those, or else has its id open, as a
     * new one has; a request leaving one out names none, and one naming it by its ARN names it as given.
     */
    @Test
    void aResourceWhoseArnIsAllAMintedIdIsTheOneStoredUnderTheMembersNamingIt() {
        String targets = "arn:aws:application-autoscaling:us-east-1:000000000000:scalable-target/";
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "application-autoscaling";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return "ScalableTarget".equals(type) && "us-east-1".equals(region)
                        && List.of("ecs", "service/default/web", "ecs:service:DesiredCount").equals(names)
                        ? Optional.of(targets + "0123abcd") : Optional.empty();
            }
        };
        String web = "\"ServiceNamespace\":\"ecs\",\"ResourceId\":\"service/default/web\","
                + "\"ScalableDimension\":\"ecs:service:DesiredCount\"";
        assertEquals(List.of(targets + "0123abcd"), RequestResources.of("application-autoscaling:PutScalingPolicy",
                json("{\"PolicyName\":\"p\"," + web + "}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(targets + "*"), RequestResources.of("application-autoscaling:RegisterScalableTarget",
                json("{" + web.replace("/web", "/api") + "}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(targets + "*"), of("application-autoscaling:DeregisterScalableTarget", json("{" + web + "}")));
        assertEquals(List.of(), RequestResources.of("application-autoscaling:DeregisterScalableTarget",
                json("{\"ServiceNamespace\":\"ecs\",\"ResourceId\":\"service/default/web\"}"), "aws", "us-east-1",
                "000000000000", stored));
        assertEquals(List.of(), RequestResources.of("application-autoscaling:DeregisterScalableTarget",
                json("{" + web.replace("\"ecs\",", "null,") + "}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(targets + "0123abcd"), RequestResources.of("application-autoscaling:TagResource",
                json("{\"ResourceARN\":\"" + targets + "0123abcd\",\"Tags\":{}}"), "aws", "us-east-1", "000000000000",
                stored));
    }

    /**
     * A Data API request runs on the cluster its {@code ClusterIdentifier} names, or on the serverless workgroup
     * stored under the name or ARN its {@code WorkgroupName} gives, whose ARN ends in the id Redshift Serverless
     * mints; its {@code SecretArn} names neither. A request naming its session by {@code SessionId} runs on the
     * cluster or workgroup the caller's session runs on, as the service gives it, and names none when there is no such
     * session, or the service gives an ARN of neither.
     */
    @Test
    void aDataApiRequestIsOnTheClusterOrTheStoredWorkgroupItNames() {
        String workgroups = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/";
        String cluster = "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse";
        String id = "0f1e2d3c-4b5a-4978-8a9b-0c1d2e3f4a5b";
        Map<String, String> sessions = Map.of("11111111-2222-4333-8444-555555555555", workgroups + id,
                "66666666-7777-4888-9999-000000000000", cluster,
                "77777777-8888-4999-8000-111111111111", "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf");
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "redshift-data";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return "workgroup".equals(type) && "us-east-1".equals(region)
                        && (List.of("analytics").equals(names) || List.of(workgroups + id).equals(names))
                        ? Optional.of(workgroups + id) : Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return "SessionId".equals(member) && "us-east-1".equals(region)
                        ? Optional.ofNullable(sessions.get(value)).stream().toList() : List.of();
            }
        };
        String secret = ",\"SecretArn\":\"arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf\"";
        assertEquals(List.of("arn:aws:redshift:us-east-1:000000000000:cluster:warehouse"), RequestResources.of(
                "redshift-data:ExecuteStatement", json("{\"Sql\":\"select 1\",\"ClusterIdentifier\":\"warehouse\""
                        + secret + "}"), "aws", "us-east-1", "000000000000", stored));
        for (String named : List.of("analytics", workgroups + id)) {
            assertEquals(List.of(workgroups + id), RequestResources.of("redshift-data:ListDatabases",
                    json("{\"Database\":\"dev\",\"WorkgroupName\":\"" + named + "\"" + secret + "}"), "aws",
                    "us-east-1", "000000000000", stored), named);
        }
        assertEquals(List.of(workgroups + "*"), RequestResources.of("redshift-data:ListDatabases",
                json("{\"Database\":\"dev\",\"WorkgroupName\":\"other\"}"), "aws", "us-east-1", "000000000000",
                stored));
        assertEquals(List.of(workgroups + id), RequestResources.of("redshift-data:ExecuteStatement",
                json("{\"Sql\":\"select 1\",\"SessionId\":\"11111111-2222-4333-8444-555555555555\"}"), "aws",
                "us-east-1", "000000000000", stored));
        assertEquals(List.of(workgroups + id), RequestResources.of("redshift-data:ExecuteStatement",
                json("{\"Sql\":\"select 1\",\"SessionId\":\"11111111-2222-4333-8444-555555555555\","
                        + "\"WorkgroupName\":\"analytics\"}"), "aws", "us-east-1", "000000000000", stored));
        assertEquals(List.of(cluster), RequestResources.of("redshift-data:BatchExecuteStatement",
                json("{\"Sqls\":[\"select 1\"],\"SessionId\":\"66666666-7777-4888-9999-000000000000\"}"), "aws",
                "us-east-1", "000000000000", stored));
        for (String session : List.of(id, "77777777-8888-4999-8000-111111111111")) {
            assertEquals(List.of(), RequestResources.of("redshift-data:ExecuteStatement",
                    json("{\"Sql\":\"select 1\",\"SessionId\":\"" + session + "\"}"), "aws", "us-east-1",
                    "000000000000", stored), session);
        }
        assertEquals(List.of(), RequestResources.of("redshift-data:ExecuteStatement",
                json("{\"Sql\":\"select 1\",\"SessionId\":\"11111111-2222-4333-8444-555555555555\"}"), "aws",
                "eu-west-1", "000000000000", stored));
    }

    /**
     * An EMR request modifying instance groups without its {@code ClusterId}, documented as "the cluster to which the
     * instance group belongs", is on the cluster each group is in, as its service finds it, and none for a group in no
     * cluster; with one, on that cluster alone, and with a null one as with none. A permission set provisioned to an
     * account is on that account; provisioned to all the accounts it is provisioned to, on its instance and itself,
     * since nothing botocore or the Service Reference says names those accounts.
     */
    @Test
    void aResourceIsNamedThroughEachValueOfAListAndOnlyWhenTheRequestNamesItNoOtherWay() {
        String clusters = "arn:aws:elasticmapreduce:us-east-1:000000000000:cluster/";
        Map<String, String> groups = Map.of("ig-A", clusters + "j-A", "ig-B", clusters + "j-B");
        StoredResourceArns emr = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "elasticmapreduce";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return "InstanceGroups[].InstanceGroupId".equals(member)
                        ? Optional.ofNullable(groups.get(value)).stream().toList() : List.of();
            }

        };
        String modified = "\"InstanceGroups\":[{\"InstanceGroupId\":\"ig-A\",\"InstanceCount\":2},"
                + "{\"InstanceGroupId\":\"ig-B\",\"InstanceCount\":2},{\"InstanceGroupId\":\"ig-none\"}]";
        assertEquals(List.of(clusters + "j-A", clusters + "j-B"), RequestResources.of(
                "elasticmapreduce:ModifyInstanceGroups", json("{" + modified + "}"), "aws", "us-east-1",
                "000000000000", emr));
        assertEquals(List.of(clusters + "j-A"), RequestResources.of("elasticmapreduce:ModifyInstanceGroups",
                json("{\"ClusterId\":\"j-A\"," + modified + "}"), "aws", "us-east-1", "000000000000", emr));
        // A null ClusterId names no cluster of its own, as the handler reads it; an InstanceGroups that is not a
        // list names no group, which the handler refuses.
        assertEquals(List.of(clusters + "j-A", clusters + "j-B"), RequestResources.of(
                "elasticmapreduce:ModifyInstanceGroups", json("{\"ClusterId\":null," + modified + "}"), "aws",
                "us-east-1", "000000000000", emr));
        assertEquals(List.of(), RequestResources.of("elasticmapreduce:ModifyInstanceGroups",
                json("{\"InstanceGroups\":{\"first\":{\"InstanceGroupId\":\"ig-A\"}}}"), "aws", "us-east-1",
                "000000000000", emr));

        String instance = "arn:aws:sso:::instance/ssoins-1111111111111111";
        String permissionSet = "arn:aws:sso:::permissionSet/ssoins-1111111111111111/ps-2222222222222222";
        StoredResourceArns sso = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "sso";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return "PermissionSetArn".equals(member) && permissionSet.equals(value)
                        ? List.of("arn:aws:sso:::account/111111111111", "arn:aws:sso:::account/222222222222")
                        : List.of();
            }
        };
        String provisioned = "{\"InstanceArn\":\"" + instance + "\",\"PermissionSetArn\":\"" + permissionSet + "\",";
        assertEquals(List.of(instance, permissionSet), RequestResources.of("sso:ProvisionPermissionSet",
                json(provisioned + "\"TargetType\":\"ALL_PROVISIONED_ACCOUNTS\"}"), "aws", "us-east-1",
                "000000000000", sso));
        assertEquals(List.of(instance, permissionSet), RequestResources.of("sso:ProvisionPermissionSet",
                json(provisioned + "\"TargetType\":\"ALL_PROVISIONED_ACCOUNTS\",\"TargetId\":null}"), "aws",
                "us-east-1", "000000000000", sso));
        assertEquals(List.of(instance, permissionSet, "arn:aws:sso:::account/333333333333"), RequestResources.of(
                "sso:ProvisionPermissionSet", json(provisioned + "\"TargetType\":\"AWS_ACCOUNT\","
                        + "\"TargetId\":\"333333333333\"}"), "aws", "us-east-1", "000000000000", sso));
    }

    /**
     * A resource an IAM Identity Center create makes in an instance has the id of the instance its request names by
     * its ARN, and its own id open, so a grant on the instance's permission sets covers it.
     */
    @Test
    void aResourceMadeInAnInstanceHasTheInstancesId() {
        String instance = "arn:aws:sso:::instance/ssoins-1111111111111111";
        assertEquals(List.of(instance, "arn:aws:sso:::permissionSet/ssoins-1111111111111111/*"),
                of("sso:CreatePermissionSet", json("{\"InstanceArn\":\"" + instance + "\",\"Name\":\"admins\"}")));
        assertEquals(List.of("arn:aws:sso:::permissionSet/ssoins-1111111111111111/*"),
                RequestResources.created("sso:CreatePermissionSet",
                        json("{\"InstanceArn\":\"" + instance + "\",\"Name\":\"admins\"}"), "aws", "us-east-1",
                        "000000000000"));
        assertEquals(List.of(instance, "arn:aws:sso::000000000000:trustedTokenIssuer/ssoins-1111111111111111/*"),
                of("sso:CreateTrustedTokenIssuer", json("{\"InstanceArn\":\"" + instance + "\",\"Name\":\"idp\","
                        + "\"TrustedTokenIssuerType\":\"OIDC_JWT\"}")));
    }

    /** A request value is a name, so a {@code ${...}} in it is kept, not read as a variable of the format. */
    @Test
    void aValueIsTakenLiterally() {
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/${Account}"),
                of("ecr:DescribeRepositories", json(
                "{\"repositoryNames\":[\"${Account}\"]}")));
    }

    /**
     * A pipeline is the one its request's {@code pipeline.name} names; its {@code roleArn}, the role CodePipeline
     * assumes, names none, even when it holds a pipeline's ARN. A webhook is the one {@code webhook.name} names, on
     * the pipeline {@code webhook.targetPipeline} names, and its tags go on the webhook alone.
     */
    @Test
    void aPipelineIsTheOneItsStructuresNameNames() {
        String codePipeline = "arn:aws:codepipeline:us-east-1:000000000000:";
        assertEquals(List.of(codePipeline + "b"), of("codepipeline:UpdatePipeline",
                json("{\"pipeline\":{\"name\":\"b\",\"roleArn\":\"" + codePipeline + "a\"}}")));
        assertEquals(List.of(codePipeline + "b"), of("codepipeline:CreatePipeline", form("Action=CreatePipeline"
                + "&pipeline.name=b&pipeline.roleArn=" + codePipeline + "a")));
        assertEquals(List.of(), of("codepipeline:UpdatePipeline", json("{\"pipeline\":{\"roleArn\":\"" + codePipeline
                + "a\"}}")));
        assertEquals(List.of(codePipeline + "webhook:w", codePipeline + "p"), of("codepipeline:PutWebhook",
                json("{\"webhook\":{\"name\":\"w\",\"targetPipeline\":\"p\"}}")));
        // A webhook's tags go on the webhook, not on the pipeline it connects to.
        assertEquals(List.of(codePipeline + "webhook:w"), created("codepipeline:PutWebhook",
                json("{\"webhook\":{\"name\":\"w\",\"targetPipeline\":\"p\"}}")));
    }

    /**
     * A custom action type is {@code Custom}'s: the request gives no owner, and the operation's name gives the one
     * value of the {@code ActionOwner} enum it is (the table's {@code fixed}).
     */
    @Test
    void aCustomActionTypeIsCustoms() {
        assertEquals(List.of("arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/MyProvider/1"),
                of("codepipeline:CreateCustomActionType",
                        json("{\"category\":\"Build\",\"provider\":\"MyProvider\",\"version\":\"1\"}")));
        assertEquals(List.of("arn:aws:codepipeline:us-east-1:000000000000:actiontype:Custom/Build/MyProvider/1"),
                of("codepipeline:DeleteCustomActionType",
                        json("{\"category\":\"Build\",\"provider\":\"MyProvider\",\"version\":\"1\"}")));
        assertEquals(List.of(), of("codepipeline:DeleteCustomActionType", json("{}")));
    }

    /**
     * A Cloud Map service is created in the namespace {@code NamespaceId} names, or {@code DnsConfig.NamespaceId}
     * when it names none or gives a JSON null, as the handler reads them, and tags go on the service it creates,
     * not on the namespace.
     */
    @Test
    void aServiceIsCreatedInTheNamespaceItsHandlerReads() {
        String cloudMap = "arn:aws:servicediscovery:us-east-1:000000000000:";
        assertEquals(List.of(cloudMap + "namespace/ns-a", cloudMap + "service/*"), of("servicediscovery:CreateService",
                json("{\"Name\":\"s\",\"NamespaceId\":\"ns-a\"}")));
        assertEquals(List.of(cloudMap + "namespace/ns-b", cloudMap + "service/*"), of("servicediscovery:CreateService",
                json("{\"Name\":\"s\",\"DnsConfig\":{\"NamespaceId\":\"ns-b\"}}")));
        assertEquals(List.of(cloudMap + "namespace/ns-a", cloudMap + "service/*"), of("servicediscovery:CreateService",
                json("{\"Name\":\"s\",\"NamespaceId\":\"ns-a\",\"DnsConfig\":{\"NamespaceId\":\"ns-b\"}}")));
        // A JSON null is no namespace, as the handler reads it, which then takes DnsConfig's.
        assertEquals(List.of(cloudMap + "namespace/ns-b", cloudMap + "service/*"), of("servicediscovery:CreateService",
                json("{\"Name\":\"s\",\"NamespaceId\":null,\"DnsConfig\":{\"NamespaceId\":\"ns-b\"}}")));
        assertEquals(List.of(cloudMap + "service/*"), created("servicediscovery:CreateService",
                json("{\"Name\":\"s\",\"NamespaceId\":\"ns-a\"}")));
    }

    /**
     * The Bedrock user guide authorizes retrieving, canceling and deleting a stored response of the Responses API
     * "each on the project", and "Only the default project is supported": each is checked on the account's default
     * project, in the request's partition and Region, whatever response its path names.
     */
    @Test
    void aStoredResponseIsCheckedOnTheDefaultProject() {
        Map<String, String> response = Map.of("id", "resp_1");
        for (String operation : List.of("bedrock:GetInvoke", "bedrock:CancelInvoke", "bedrock:DeleteInvoke")) {
            assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/default"),
                    RequestResources.of(operation, rest("GET", null, Map.of()), "aws", "us-east-1", "000000000000",
                            null, response), operation);
            assertEquals(List.of("arn:aws-cn:bedrock:cn-north-1:000000000000:project/default"),
                    RequestResources.of(operation, rest("GET", null, Map.of()), "aws-cn", "cn-north-1",
                            "000000000000", null, response), operation);
        }
    }

    /**
     * The Claude Managed Agents API reference authorizes "An operation on a resource ... on that resource's ARN. The
     * list operations are authorized on the project ARN, and the creates on project-arn/anthropic-type/*", in the
     * project its {@code anthropic-workspace-id} header names, "as a project ID such as default or proj_..., or a
     * project ARN. Without it, the request goes to the default project": an agent its path names is checked in the
     * header's project, the one a project ARN names, or the default project with none.
     */
    @Test
    void aManagedAgentsRequestIsCheckedInTheProjectItsHeaderNames() {
        String agent = "/anthropic/v1/agents/agent_1";
        Map<String, String> agentId = Map.of("id", "agent_1");
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/default/anthropic-agent/agent_1"),
                anthropic("bedrock:GetAnthropicAgent", "GET", agent, agentId, null, "aws", "us-east-1"));
        assertEquals(List.of("arn:aws-cn:bedrock:cn-north-1:000000000000:project/default/anthropic-agent/agent_1"),
                anthropic("bedrock:GetAnthropicAgent", "GET", agent, agentId, null, "aws-cn", "cn-north-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_1/anthropic-agent/agent_1"),
                anthropic("bedrock:GetAnthropicAgent", "GET", agent, agentId, "proj_1", "aws", "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_2/anthropic-agent/agent_1"),
                anthropic("bedrock:GetAnthropicAgent", "GET", agent, agentId,
                        "arn:aws:bedrock:us-east-1:000000000000:project/proj_2", "aws", "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_1/anthropic-memory-store/memstore_1"),
                anthropic("bedrock:GetAnthropicMemory", "GET", "/anthropic/v1/memory_stores/memstore_1/memories/mem_1",
                        Map.of("id", "memstore_1", "memory_id", "mem_1"), "proj_1", "aws", "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_1/anthropic-session/*"),
                anthropic("bedrock:CreateAnthropicSession", "POST", "/anthropic/v1/sessions", Map.of(), "proj_1",
                        "aws", "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/default"),
                anthropic("bedrock:ListAnthropicSessions", "GET", "/anthropic/v1/sessions", Map.of(), null, "aws",
                        "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_2"),
                anthropic("bedrock:ListAnthropicSessions", "GET", "/anthropic/v1/sessions", Map.of(),
                        "arn:aws:bedrock:us-east-1:000000000000:project/proj_2", "aws", "us-east-1"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/proj_1/"
                        + "anthropic-encryption-configuration/default"),
                anthropic("bedrock:GetAnthropicEncryptionConfiguration", "GET",
                        "/anthropic/v1/bedrock/encryption_configuration", Map.of(), "proj_1", "aws", "us-east-1"));
    }

    /**
     * The user guide's security page gives the Claude Managed Agents tag routes the shared tagging actions, "where
     * <type> is agents, memory_stores, or sessions": a tag request is checked on the resource its route names alone,
     * in the header's project or the default one, never on another route's type, though they share the action.
     */
    @Test
    void aManagedAgentsTagRequestIsCheckedOnTheResourceItsRouteNamesAlone() {
        String project = "arn:aws:bedrock:us-east-1:000000000000:project/";
        assertEquals(List.of(project + "default/anthropic-agent/agent_1"),
                anthropic("bedrock:TagResource", "POST", "/anthropic/v1/agents/agent_1/tags", Map.of("id", "agent_1"),
                        null, "aws", "us-east-1"));
        assertEquals(List.of(project + "proj_1/anthropic-memory-store/memstore_1"),
                anthropic("bedrock:UntagResource", "POST", "/anthropic/v1/memory_stores/memstore_1/untag",
                        Map.of("id", "memstore_1"), "proj_1", "aws", "us-east-1"));
        assertEquals(List.of(project + "proj_2/anthropic-session/sesn_1"),
                anthropic("bedrock:ListTagsForResource", "GET", "/anthropic/v1/sessions/sesn_1/tags",
                        Map.of("id", "sesn_1"), project + "proj_2", "aws", "us-east-1"));
    }

    /**
     * The resources of a Claude Managed Agents request on {@code path}, whose route's labels it gives, naming its
     * project in a header if given.
     */
    private static List<String> anthropic(String operation, String method, String path, Map<String, String> labels,
                                          String project, String partition, String region) {
        ContainerRequestContext request = rest(method, null, Map.of());
        when(request.getUriInfo().getRequestUri()).thenReturn(URI.create("http://localhost" + path));
        when(request.getUriInfo().getBaseUri()).thenReturn(URI.create("http://localhost/"));
        when(request.getHeaderString("anthropic-workspace-id")).thenReturn(project);
        return RequestResources.of(operation, request, partition, region, "000000000000", null, labels);
    }

    /** A CodeBuild build is checked on the project its service holds it under, and none for an id it holds none of. */
    @Test
    void aBuildIsCheckedOnItsProject() {
        String project = "arn:aws:codebuild:us-east-1:000000000000:project/";
        Map<String, String> builds = Map.of("a:1", project + "a", "b:2", project + "b", "a:3", project + "a");
        StoredResourceArns codeBuild = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "codebuild";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return "id".equals(member) || "ids[]".equals(member)
                        ? Optional.ofNullable(builds.get(value)).stream().toList() : List.of();
            }
        };
        assertEquals(List.of(project + "a"), of("codebuild:StopBuild", json("{\"id\":\"a:1\"}"), codeBuild));
        assertEquals(List.of(project + "a", project + "b"), of("codebuild:BatchGetBuilds",
                json("{\"ids\":[\"a:1\",\"b:2\",\"a:3\"]}"), codeBuild));
        assertEquals(List.of(project + "a"), of("codebuild:RetryBuild", form("Action=RetryBuild&id=a:1"), codeBuild));
        // An id of no build it holds names none.
        assertEquals(List.of(), of("codebuild:StopBuild", json("{\"id\":\"orphan\"}"), codeBuild));
    }

    /**
     * A restore whose service asks KMS, as the caller, to decrypt with the key its snapshot records is also checked
     * as {@code kms:Decrypt} on that key, found in the snapshot's own account and Region, the caller's or another's;
     * one KMS no longer holds is forwarded as the value the snapshot records, not held, which refuses it; a snapshot
     * recording no key forwards nothing. A key AWS manages is forwarded as any other, its key policy deciding it.
     */
    @Test
    void aRestoreForwardsDecryptOnTheKeyItsSnapshotRecords() {
        String caller = "000000000000";
        String owner = "111122223333";
        String own = "arn:aws:redshift-serverless:us-east-1:" + caller + ":snapshot/mine";
        String shared = "arn:aws:redshift-serverless:eu-west-1:" + owner + ":snapshot/theirs";
        String plain = "arn:aws:redshift-serverless:us-east-1:" + caller + ":snapshot/plain";
        String lost = "arn:aws:redshift-serverless:us-east-1:" + caller + ":snapshot/lost";
        String managed = "arn:aws:redshift-serverless:us-east-1:" + caller + ":snapshot/managed";
        String awsKey = "arn:aws:kms:us-east-1:" + caller + ":key/aws-redshift";
        Map<String, String> keys = Map.of(own, "k-own", shared, "alias/theirs", lost, "deleted",
                managed, "alias/aws/redshift");
        StoredResourceArns serverless = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "redshift-serverless";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> recorded(String arn, String member) {
                return "kmsKeyId".equals(member) ? Optional.ofNullable(keys.get(arn)) : Optional.empty();
            }
        };
        StoredResourceArns kms = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "kms";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                if (!"key".equals(type)) {
                    return Optional.empty();
                }
                return names.equals(List.of("k-own")) ? Optional.of("arn:aws:kms:" + region + ":" + caller + ":key/k-own")
                        : names.equals(List.of("alias/aws/redshift")) ? Optional.of(awsKey) : Optional.empty();
            }

            @Override
            public Optional<String> findInAccount(String type, List<String> names, String account, String region) {
                return "key".equals(type) && names.equals(List.of("alias/theirs"))
                        ? Optional.of("arn:aws:kms:" + region + ":" + account + ":key/k-theirs") : Optional.empty();
            }
        };
        String operation = "redshift-serverless:RestoreFromSnapshot";
        assertEquals(List.of(
                new RequestResources.Forwarded("kms:Decrypt", "arn:aws:kms:us-east-1:" + caller + ":key/k-own",
                        "kms:ViaService", "redshift-serverless", true),
                new RequestResources.Forwarded("kms:Decrypt", "arn:aws:kms:eu-west-1:" + owner + ":key/k-theirs",
                        "kms:ViaService", "redshift-serverless", true),
                new RequestResources.Forwarded("kms:Decrypt", "deleted", "kms:ViaService", "redshift-serverless",
                        false),
                new RequestResources.Forwarded("kms:Decrypt", awsKey, "kms:ViaService", "redshift-serverless", true)),
                RequestResources.forwarded(operation, List.of("*", own, shared, plain, lost, managed), caller,
                        serverless, namespace -> "kms".equals(namespace) ? kms : null));
        // Without the snapshot's or the key's service, or for an operation forwarding nothing, nothing is forwarded.
        assertEquals(List.of(), RequestResources.forwarded(operation, List.of(own), caller, null, namespace -> kms));
        assertEquals(List.of(), RequestResources.forwarded(operation, List.of(own), caller, serverless,
                namespace -> null));
        assertEquals(List.of(), RequestResources.forwarded("redshift-serverless:GetSnapshot", List.of(own), caller,
                serverless, namespace -> kms));
    }

    /**
     * A DDL statement Athena runs against the Glue Data Catalog makes, as the caller, the Glue requests the table gives
     * it from the permissions Athena's user guide gives each statement: each action on the catalog, the database and
     * the table the statement names, in the request's partition, Region and account, partition actions only for a
     * partitioned table, and none for a statement the guide gives no permissions.
     */
    @Test
    void aStatementMakesTheRequestsTheVendoredPermissionsGiveItOnWhatItNames() {
        String operation = "athena:StartQueryExecution";
        // The table keys the statements by the request botocore documents as carrying them.
        assertEquals(operation, RequestResources.statementOperation("athena"));
        assertThrows(IllegalStateException.class, () -> RequestResources.statementOperation("glue"));
        String glue = "arn:aws-cn:glue:cn-north-1:111122223333:";
        Map<String, String> names = Map.of("database", "sales", "table", "orders");
        List<RequestResources.StatementRequest> drop = RequestResources.statementRequests(operation, "DROP TABLE",
                names, false, "aws-cn", "cn-north-1", "111122223333");
        assertEquals(List.of(
                new RequestResources.StatementRequest("glue:GetDatabase", glue + "catalog"),
                new RequestResources.StatementRequest("glue:GetDatabase", glue + "database/sales"),
                new RequestResources.StatementRequest("glue:GetTable", glue + "catalog"),
                new RequestResources.StatementRequest("glue:GetTable", glue + "database/sales"),
                new RequestResources.StatementRequest("glue:GetTable", glue + "table/sales/orders"),
                new RequestResources.StatementRequest("glue:DeleteTable", glue + "catalog"),
                new RequestResources.StatementRequest("glue:DeleteTable", glue + "database/sales"),
                new RequestResources.StatementRequest("glue:DeleteTable", glue + "table/sales/orders")), drop);
        List<String> partitioned = RequestResources.statementRequests(operation, "DROP TABLE", names, true, "aws-cn",
                "cn-north-1", "111122223333").stream().map(RequestResources.StatementRequest::action).distinct().toList();
        assertEquals(List.of("glue:GetDatabase", "glue:GetTable", "glue:DeleteTable", "glue:GetPartitions",
                "glue:GetPartition", "glue:DeletePartition"), partitioned);

        // A wildcard of the guide's policy stays open; the database a statement creates is named by its name.
        assertTrue(RequestResources.statementRequests(operation, "SHOW TABLES", names, false, "aws", "us-east-1",
                "000000000000").contains(new RequestResources.StatementRequest("glue:GetTables",
                "arn:aws:glue:us-east-1:000000000000:table/sales/*")));
        assertEquals(List.of("arn:aws:glue:us-east-1:000000000000:catalog",
                        "arn:aws:glue:us-east-1:000000000000:database/sales"),
                RequestResources.statementRequests(operation, "CREATE DATABASE", Map.of("database", "sales"), false,
                        "aws", "us-east-1", "000000000000").stream()
                        .filter(request -> request.action().equals("glue:CreateDatabase"))
                        .map(RequestResources.StatementRequest::resource).toList());
        assertEquals(List.of(), RequestResources.statementRequests(operation, "VACUUM", names, false, "aws",
                "us-east-1", "000000000000"));
        assertEquals(List.of(), RequestResources.statementRequests("athena:GetWorkGroup", "DROP TABLE", names, false,
                "aws", "us-east-1", "000000000000"));
    }

    /**
     * An ECS request names its cluster by name or ARN, and the default cluster, which ECS gives, when it names none; a
     * service or a task given by its own ARN is that resource, and by its name in the cluster the request names too
     * when that is another, as a handler may read the one or the other; and a task definition is the revision ECS
     * resolves a reference to, a family alone being its latest, each of a list's found on its own, or its revision
     * open when ECS has none.
     */
    @Test
    void anEcsRequestNamesItsClusterOrTheDefaultAndTheRevisionEcsResolves() {
        String prefix = "arn:aws:ecs:us-east-1:000000000000:";
        StoredResourceArns ecs = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ecs";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                if (!"task-definition".equals(type) || names.size() != 1) {
                    return Optional.empty();
                }
                return switch (names.getFirst()) {
                    case "web", "web:3", "arn:aws:ecs:us-east-1:000000000000:task-definition/web:3" ->
                            Optional.of(prefix + "task-definition/web:3");
                    default -> Optional.empty();
                };
            }

            @Override
            public Optional<String> findDefault(String type, String region) {
                return "cluster".equals(type) ? Optional.of(prefix + "cluster/default") : Optional.empty();
            }
        };
        assertEquals(List.of(prefix + "service/default/api"),
                of("ecs:DescribeServices", json("{\"services\":[\"api\"]}"), ecs));
        assertEquals(List.of(prefix + "service/blue/api"),
                of("ecs:DescribeServices", json("{\"cluster\":\"blue\",\"services\":[\"api\"]}"), ecs));
        assertEquals(List.of(prefix + "service/blue/api"), of("ecs:DescribeServices",
                json("{\"cluster\":\"" + prefix + "cluster/blue\",\"services\":[\"api\"]}"), ecs));
        assertEquals(List.of(prefix + "service/blue/api"), of("ecs:DescribeServices",
                json("{\"cluster\":\"blue\",\"services\":[\"" + prefix + "service/blue/api\"]}"), ecs));
        assertEquals(List.of(prefix + "service/green/api", prefix + "service/blue/api"), of("ecs:DescribeServices",
                json("{\"cluster\":\"blue\",\"services\":[\"" + prefix + "service/green/api\"]}"), ecs));
        assertEquals(List.of(prefix + "task/blue/t-2", prefix + "task/default/t-1", prefix + "task/default/t-2"),
                of("ecs:DescribeTasks", json("{\"tasks\":[\"t-1\",\"" + prefix + "task/blue/t-2\"]}"), ecs));
        assertEquals(List.of(prefix + "cluster/default"), of("ecs:DescribeClusters", json("{}"), ecs));
        assertEquals(List.of(prefix + "cluster/blue"), of("ecs:DeleteCluster", json("{\"cluster\":\"blue\"}"), ecs));
        // A cluster given by ARN however the documentation words it ("The ARN or short name of the cluster").
        assertEquals(List.of(prefix + "cluster/blue", prefix + "task/blue/t-1"), of("ecs:ExecuteCommand",
                json("{\"cluster\":\"" + prefix + "cluster/blue\",\"task\":\"t-1\",\"command\":\"ls\"}"), ecs));
        // Each attribute is on the container instance its targetId names.
        assertEquals(List.of(prefix + "container-instance/blue/i-1", prefix + "container-instance/blue/i-2"),
                of("ecs:PutAttributes", json("{\"cluster\":\"blue\",\"attributes\":[{\"name\":\"a\",\"targetId\":\"i-1\"},"
                        + "{\"name\":\"b\",\"targetType\":\"container-instance\",\"targetId\":\"i-2\"}]}"), ecs));
        // Without ECS to give its default, a service of no cluster is in any.
        assertEquals(List.of(prefix + "service/*/api"), of("ecs:DescribeServices", json("{\"services\":[\"api\"]}")));
        for (String reference : List.of("web", "web:3", prefix + "task-definition/web:3")) {
            assertEquals(List.of(prefix + "task-definition/web:3"),
                    of("ecs:RunTask", json("{\"taskDefinition\":\"" + reference + "\"}"), ecs), reference);
        }
        assertEquals(List.of(prefix + "task-definition/*:*"),
                of("ecs:RunTask", json("{\"taskDefinition\":\"gone\"}"), ecs));
        assertEquals(List.of(prefix + "task-definition/web:3", prefix + "task-definition/*:*"),
                of("ecs:DeleteTaskDefinitions", json("{\"taskDefinitions\":[\"web:3\",\"gone:1\"]}"), ecs));
    }

    /**
     * An SSM service setting or OpsMetadata object given by its id names the ARN its service gives it, the id without
     * its leading slash ({@code /ssm/x} is {@code servicesetting/ssm/x}), as botocore documents each; its ARN names
     * itself.
     */
    @Test
    void anSsmIdGivenWithItsLeadingSlashNamesTheArnItsServiceGivesIt() {
        String setting = "arn:aws:ssm:us-east-1:000000000000:servicesetting/ssm/managed-instance/"
                + "default-ec2-instance-management-role";
        for (String id : List.of("/ssm/managed-instance/default-ec2-instance-management-role", setting)) {
            assertEquals(List.of(setting), of("ssm:UpdateServiceSetting",
                    json("{\"SettingId\":\"" + id + "\",\"SettingValue\":\"r\"}")), id);
        }
        String metadata = "arn:aws:ssm:us-east-1:000000000000:opsmetadata/aws/ssm/MyGroup/appmanager";
        for (String id : List.of("/aws/ssm/MyGroup/appmanager", "aws/ssm/MyGroup/appmanager")) {
            assertEquals(List.of(metadata), of("ssm:AddTagsToResource", json("{\"ResourceType\":\"OpsMetadata\","
                    + "\"ResourceId\":\"" + id + "\",\"Tags\":[]}")), id);
        }
    }

    /**
     * A Parameter Store parameter is {@code parameter/<name>} whether its name starts with a slash or not, without the
     * whitespace around it, a name of two leading slashes keeping the second and one beginning {@code /parameter/}
     * keeping that; a version or a label after its name, or after its ARN, is checked on the parameter; a path is
     * checked as given; and the tagging operations act on the resource of the type their {@code ResourceType} picks,
     * a parameter by its name or its ARN, a legacy {@code parameter<name>} ARN being the one the service finds for it,
     * and on none without one.
     */
    @Test
    void aParameterIsNamedWithOrWithoutItsLeadingSlash() {
        String parameter = "arn:aws:ssm:us-east-1:000000000000:parameter/";
        for (String name : List.of("/a", "a")) {
            assertEquals(List.of(parameter + "a"), of("ssm:GetParameter", json("{\"Name\":\"" + name + "\"}")), name);
            assertEquals(List.of(parameter + "a"), of("ssm:GetParameterHistory", json("{\"Name\":\"" + name + "\"}")));
            assertEquals(List.of(parameter + "a"), of("ssm:LabelParameterVersion",
                    json("{\"Name\":\"" + name + "\",\"Labels\":[\"l\"]}")));
        }
        assertEquals(List.of(parameter + "/x"), of("ssm:GetParameter", json("{\"Name\":\"//x\"}")));
        assertEquals(List.of(parameter + "parameter/x"), of("ssm:GetParameter",
                json("{\"Name\":\"/parameter/x\"}")));
        assertEquals(List.of(parameter + "x"), of("ssm:GetParameter", json("{\"Name\":\"x:1\"}")));
        assertEquals(List.of(parameter + "x"), of("ssm:GetParameter", json("{\"Name\":\"/x:prod\"}")));
        assertEquals(List.of(parameter + "x"), of("ssm:GetParameter", json("{\"Name\":\"" + parameter + "x:1\"}")));
        assertEquals(List.of(parameter + "a", parameter + "b"), of("ssm:GetParameters",
                json("{\"Names\":[\"/a\",\"b:2\"]}")));
        assertEquals(List.of(parameter + "a/"), of("ssm:GetParametersByPath", json("{\"Path\":\"/a/\"}")));
        assertEquals(List.of(parameter + "a"), of("ssm:GetParametersByPath", json("{\"Path\":\"/a\"}")));
        assertEquals(List.of(parameter), of("ssm:GetParametersByPath", json("{\"Path\":\"/\"}")));
        assertEquals(List.of(), of("ssm:GetParametersByPath", json("{}")));
        assertEquals(List.of(parameter + "x"), of("ssm:PutParameter", json("{\"Name\":\" x \",\"Value\":\"v\"}")));
        assertEquals(List.of(parameter + "x"), of("ssm:UnlabelParameterVersion",
                json("{\"Name\":\" /x \",\"Labels\":[\"l\"]}")));
        assertEquals(List.of(parameter + "x"), of("ssm:GetParameter", json("{\"Name\":\" x \"}")));
        assertEquals(List.of(parameter + "x"), of("ssm:AddTagsToResource",
                json("{\"ResourceType\":\"Parameter\",\"ResourceId\":\"/x\",\"Tags\":[]}")));
        assertEquals(List.of(parameter + "x"), of("ssm:ListTagsForResource",
                json("{\"ResourceType\":\"Parameter\",\"ResourceId\":\"" + parameter + "x\"}")));
        assertEquals(List.of("arn:aws:ssm:us-east-1:000000000000:document/x"), of("ssm:ListTagsForResource",
                json("{\"ResourceType\":\"Document\",\"ResourceId\":\"x\"}")));
        assertEquals(List.of(), of("ssm:ListTagsForResource", json("{\"ResourceId\":\"x\"}")));

        String legacy = "arn:aws:ssm:us-east-1:000000000000:parameterx";
        StoredResourceArns stored = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ssm";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return List.of(legacy).equals(names) ? Optional.of(parameter + "x") : Optional.empty();
            }
        };
        assertEquals(List.of(parameter + "x"), RequestResources.of("ssm:RemoveTagsFromResource",
                json("{\"ResourceType\":\"Parameter\",\"ResourceId\":\"" + legacy + "\",\"TagKeys\":[\"k\"]}"), "aws",
                "us-east-1", "000000000000", stored));
    }

    /** A list taking a name or an ARN for each value names each value's resource, whichever it gives. */
    @Test
    void aListMixingNamesAndArnsNamesEachValuesResource() {
        String project = "arn:aws:codebuild:us-east-1:000000000000:project/";
        assertEquals(List.of(project + "b", project + "a"), of("codebuild:BatchGetProjects",
                json("{\"names\":[\"a\",\"" + project + "b\"]}")));
        assertEquals(List.of(project + "a", project + "b"), of("codebuild:BatchGetProjects",
                json("{\"names\":[\"" + project + "a\",\"" + project + "b\"]}")));
    }

    @Test
    void identifierInferenceDoesNotAuthorizeUnrelatedArnPatternMembers() {
        String prefix = "arn:aws:";
        assertEquals(List.of(prefix + "athena:us-east-1:000000000000:workgroup/team"), of("athena:StartSession",
                RequestResourceMembersTest.servedBy(json("{\"WorkGroup\":\"team\",\"ExecutionRole\":"
                        + "\"arn:aws:iam::000000000000:role/runner\"}"), "athena")));
        assertEquals(List.of(prefix + "kinesisanalytics:us-east-1:000000000000:application/job"),
                of("kinesisanalytics:UpdateApplication", json("{\"ApplicationName\":\"job\","
                        + "\"ServiceExecutionRoleUpdate\":\"arn:aws:iam::000000000000:role/runner\"}")));
        String subscription = prefix + "ce::000000000000:anomalysubscription/subscription";
        assertEquals(List.of(subscription), of("ce:UpdateAnomalySubscription",
                json("{\"SubscriptionArn\":\"" + subscription + "\",\"MonitorArnList\":["
                        + "\"arn:aws:ce::000000000000:anomalymonitor/monitor\"]}")));
        assertEquals(List.of(prefix + "quicksight:us-east-1:000000000000:dashboard/dashboard"),
                RequestResources.of("quicksight:UpdateDashboardLinks", json("{\"LinkEntities\":["
                        + "\"arn:aws:quicksight:us-east-1:000000000000:analysis/analysis\"]}"),
                        "aws", "us-east-1", "000000000000", null, Map.of("DashboardId", "dashboard")));
        String application = prefix + "sso::000000000000:application/ssoins-1234567890123456/apl-1234567890123456";
        assertEquals(List.of(application), of("sso:PutApplicationAccessScope",
                json("{\"ApplicationArn\":\"" + application + "\",\"AuthorizedTargets\":["
                        + "\"arn:aws:sso::000000000000:application/ssoins-1234567890123456/apl-9999999999999999\"]}")));
    }

    /**
     * A member two resources share names both: Redshift's {@code SnapshotClusterIdentifier} fills the cluster and the
     * snapshot's cluster, the snapshot's name open when the request gives none. GetClusterCredentials' database is
     * named only when its {@code DbName} is given, though {@code ClusterIdentifier} fills its cluster.
     */
    @Test
    void aMemberTwoResourcesShareNamesBoth() {
        String redshift = "arn:aws:redshift:us-east-1:000000000000:";
        assertEquals(List.of(redshift + "cluster:prod", redshift + "snapshot:prod/backup-1"),
                of("redshift:DeleteClusterSnapshot",
                        form("Action=DeleteClusterSnapshot&SnapshotClusterIdentifier=prod&SnapshotIdentifier=backup-1")));
        assertEquals(List.of(redshift + "cluster:prod", redshift + "snapshot:prod/*"),
                of("redshift:DeleteClusterSnapshot", form("Action=DeleteClusterSnapshot&SnapshotClusterIdentifier=prod")));
        assertEquals(Map.of("redshift:GetClusterCredentials", List.of(redshift + "dbuser:prod/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials",
                        form("Action=GetClusterCredentials&ClusterIdentifier=prod&DbUser=analyst"), "aws",
                        "us-east-1", "000000000000", null, Map.of())));
        assertEquals(Map.of("redshift:GetClusterCredentials",
                        List.of(redshift + "dbname:prod/dev", redshift + "dbuser:prod/analyst")),
                checks(RequestResources.targets("redshift:GetClusterCredentials",
                        form("Action=GetClusterCredentials&ClusterIdentifier=prod&DbUser=analyst&DbName=dev"), "aws",
                        "us-east-1", "000000000000", null, Map.of())));
    }

    /**
     * A restore's {@code OwnerAccount} puts the snapshot in that account, and the caller's of that name is named too
     * unless Redshift says it restores that account's snapshot there.
     */
    /**
     * A resource the request names by members is named as the service reads it when the service resolves the ARN to
     * one it stores under another spelling (an AppConfig environment by its name, a PyPI package by a name CodeArtifact
     * normalizes), and as rendered otherwise.
     */
    @Test
    void aResourceIsNamedAsItsServiceReadsTheArnTheRequestsMembersGive() {
        StoredResourceArns lowerCasing = new StoredResourceArns() {
            @Override
            public String namespace() {
                return "ecr";
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public Optional<String> resolveStoredArn(String arn) {
                return arn.endsWith("/Web") ? Optional.of(arn.replace("/Web", "/web")) : Optional.empty();
            }
        };
        assertEquals(List.of("arn:aws:ecr:us-east-1:000000000000:repository/web",
                "arn:aws:ecr:us-east-1:000000000000:repository/api"), of("ecr:DescribeRepositories",
                json("{\"repositoryNames\":[\"Web\",\"api\"]}"), lowerCasing));
    }

    @Test
    void redshiftRestoreFromClusterSnapshotUsesOwnerAccountForSourceSnapshot() {
        String own = "arn:aws:redshift:us-east-1:000000000000:";
        String owner = "arn:aws:redshift:us-east-1:111122223333:";
        String restore = "Action=RestoreFromClusterSnapshot&ClusterIdentifier=restored&SnapshotIdentifier=snap"
                + "&SnapshotClusterIdentifier=source&OwnerAccount=111122223333";
        assertEquals(List.of(own + "cluster:restored", owner + "snapshot:source/snap", own + "snapshot:source/snap"),
                of("redshift:RestoreFromClusterSnapshot", form(restore)));
        assertEquals(List.of(own + "cluster:restored", owner + "snapshot:source/snap"),
                of("redshift:RestoreFromClusterSnapshot", form(restore),
                        reaching("redshift", owner + "snapshot:source/snap")));
        assertEquals(List.of(own + "cluster:restored", own + "snapshot:source/snap"),
                of("redshift:RestoreFromClusterSnapshot",
                        form("Action=RestoreFromClusterSnapshot&ClusterIdentifier=restored&SnapshotIdentifier=snap"
                                + "&SnapshotClusterIdentifier=source")));
    }

    @Test
    void aRequestNamingNoResourceOrOfANamespaceTheTableDoesNotReadIsCheckedOnStar() {
        assertEquals(List.of(), of("ecr:DescribeRepositories", json("{}")));
        assertEquals(List.of(), of("ecr:GetAuthorizationToken", json("{}")));
        assertEquals(List.of(), of("ecr:NoSuchOperation", json("{\"repositoryName\":\"web\"}")));
        assertEquals(List.of(), of(null, json("{\"repositoryName\":\"web\"}")));
        assertEquals(List.of(), of("lambda:GetFunction", json("{\"FunctionName\":\"f\"}")));
    }

    private static List<String> created(String operation, ContainerRequestContext request) {
        return RequestResources.created(operation, request, "aws", "us-east-1", "000000000000");
    }

    @Test
    void layerArnLookupsUseTheStoredCoordinatesAndNumericVersion() {
        String layer = "arn:aws:lambda:us-west-2:000000000000:layer:shared";
        String version = layer + ":1";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.resolveStoredArn(version)).thenReturn(Optional.of(version));
        ContainerRequestContext request = rest("GET", null, Map.of());
        Map<String, String> labels = Map.of("LayerName", layer, "VersionNumber", "01");

        assertEquals(List.of(version), RequestResources.of("lambda:GetLayerVersion", request,
                "aws", "us-east-1", "000000000000", stored, labels));
        assertEquals(List.of(version), RequestResources.of("lambda:GetLayerVersionByArn",
                rest("GET", null, Map.of("Arn", layer + ":01")), "aws", "us-east-1",
                "000000000000", stored, Map.of()));

        when(stored.resolveStoredArn(version)).thenReturn(Optional.empty());
        assertEquals(List.of(version, "arn:aws:lambda:us-east-1:000000000000:layer:shared:1"),
                RequestResources.of("lambda:GetLayerVersion", request, "aws", "us-east-1",
                        "000000000000", stored, labels));
    }

    private static List<String> of(String operation, ContainerRequestContext request) {
        return RequestResources.of(operation, request, "aws", "us-east-1", "000000000000");
    }

    private static List<String> of(String operation, ContainerRequestContext request, StoredResourceArns stored) {
        return RequestResources.of(operation, request, "aws", "us-east-1", "000000000000", stored);
    }

    private static ContainerRequestContext json(String body) {
        return request("application/x-amz-json-1.1", body);
    }

    /**
     * A REST request's member the table locates in its path is read from the labels of the route it was routed by,
     * one it locates in its query from the query, and one in its body from the body beside them: OpenSearch's
     * {@code DescribeDomain} names its domain in the path, {@code ListTags} its ARN in {@code ?arn}, and
     * {@code UpdateDomainConfig} its domain in the path under a JSON body. With no label given, the path member names
     * nothing, so the request is checked on {@code *}; and a located member is read from where it is alone, a body
     * giving it under its name naming nothing: {@code GetCompatibleVersions} with a domain in its body and none in its
     * query, which its handler answers with every domain's versions, names no domain.
     */
    @Test
    void aRestRequestsPathAndQueryMembersAreReadWhereTheTableLocatesThem() {
        String domain = "arn:aws:es:us-east-1:111111111111:domain/logs";
        assertEquals(List.of(domain), RequestResources.of("es:DescribeDomain", rest("GET", null, Map.of()), "aws",
                "us-east-1", "111111111111", null, Map.of("DomainName", "logs")));
        assertEquals(List.of(), RequestResources.of("es:DescribeDomain", rest("GET", null, Map.of()), "aws",
                "us-east-1", "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:ListTags", rest("GET", null, Map.of("arn", domain)), "aws",
                "us-east-1", "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:UpdateDomainConfig",
                rest("POST", "{\"EngineVersion\":\"OpenSearch_2.11\"}", Map.of()), "aws", "us-east-1", "111111111111",
                null, Map.of("DomainName", "logs")));
        assertEquals(List.of(), RequestResources.of("es:GetCompatibleVersions",
                rest("GET", "{\"DomainName\":\"logs\"}", Map.of()), "aws", "us-east-1", "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:GetCompatibleVersions",
                rest("GET", "{\"DomainName\":\"other\"}", Map.of("domainName", "logs")), "aws", "us-east-1",
                "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:DescribeDomain",
                rest("GET", "{\"DomainName\":\"other\"}", Map.of()), "aws", "us-east-1", "111111111111", null,
                Map.of("DomainName", "logs")));
    }

    /**
     * A REST request sent as a form, which a handler that does not refuse one still routes by its path, has the members
     * the table locates read from its path and its query, as a JSON body has: {@code UpdateDomainConfig} names the
     * domain its path gives, not the form's, and with no label given names nothing, a form giving nothing else naming
     * nothing either; {@code GetCompatibleVersions} and {@code ListTags} name the one their query gives, not the form's.
     */
    @Test
    void aRestRequestSentAsAFormIsReadWhereTheTableLocatesItsMembers() {
        String domain = "arn:aws:es:us-east-1:111111111111:domain/logs";
        String form = "application/x-www-form-urlencoded";
        assertEquals(List.of(domain), RequestResources.of("es:UpdateDomainConfig",
                rest("POST", form, "DomainName=other&EngineVersion=OpenSearch_2.11", Map.of()), "aws", "us-east-1",
                "111111111111", null, Map.of("DomainName", "logs")));
        assertEquals(List.of(), RequestResources.of("es:UpdateDomainConfig",
                rest("POST", form, "DomainName=other&EngineVersion=OpenSearch_2.11", Map.of()), "aws", "us-east-1",
                "111111111111", null, Map.of()));
        assertEquals(List.of(), RequestResources.of("es:UpdateDomainConfig", rest("POST", form, "DomainName=other",
                Map.of()), "aws", "us-east-1", "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:GetCompatibleVersions",
                rest("POST", form, "DomainName=other", Map.of("domainName", "logs")), "aws", "us-east-1",
                "111111111111", null, Map.of()));
        assertEquals(List.of(domain), RequestResources.of("es:ListTags",
                rest("POST", form, "ARN=arn:aws:es:us-east-1:111111111111:domain/other", Map.of("arn", domain)),
                "aws", "us-east-1", "111111111111", null, Map.of()));
    }

    /**
     * An Access Analyzer request names its analyzer by the label of its path ({@code GetAnalyzer}) or by its body's
     * {@code analyzerName} ({@code CreateAnalyzer}), and an archive rule by both, {@code CreateArchiveRule} taking the
     * analyzer from its path, where a body's {@code analyzerName} names nothing, and the rule from its body.
     */
    @Test
    void anAccessAnalyzerRequestNamesTheAnalyzerItsPathOrBodyGives() {
        String analyzer = "arn:aws:access-analyzer:us-east-1:111111111111:analyzer/a";
        assertEquals(List.of(analyzer), RequestResources.of("access-analyzer:GetAnalyzer", rest("GET", null, Map.of()),
                "aws", "us-east-1", "111111111111", null, Map.of("analyzerName", "a")));
        assertEquals(List.of(analyzer), RequestResources.of("access-analyzer:CreateAnalyzer",
                rest("PUT", "{\"analyzerName\":\"a\",\"type\":\"ACCOUNT\"}", Map.of()), "aws", "us-east-1",
                "111111111111", null, Map.of()));
        assertEquals(List.of(analyzer + "/archive-rule/r"), RequestResources.of("access-analyzer:CreateArchiveRule",
                rest("PUT", "{\"analyzerName\":\"other\",\"ruleName\":\"r\"}", Map.of()), "aws", "us-east-1",
                "111111111111", null, Map.of("analyzerName", "a")));
    }

    /** An MWAA login is checked on each Airflow role the table lists for the environment its path names. */
    @Test
    void anMwaaLoginNamesEachAirflowRoleOfItsEnvironment() {
        for (String operation : List.of("airflow:CreateWebLoginToken", "airflow:InvokeRestApi")) {
            List<String> roles = RequestResources.of(operation, rest("POST", "{}", Map.of()), "aws", "us-east-1",
                    "111111111111", null, Map.of("Name", "etl"));

            assertTrue(roles.contains("arn:aws:airflow:us-east-1:111111111111:role/etl/Viewer"), roles.toString());
            Map<String, String> oneOf = RequestResources.oneOf(operation, roles);
            assertEquals(roles, List.copyOf(oneOf.keySet()));
            oneOf.forEach((arn, role) -> assertTrue(arn.endsWith(":role/etl/" + role), arn));
        }
        assertEquals(Map.of(), RequestResources.oneOf("airflow:GetEnvironment",
                List.of("arn:aws:airflow:us-east-1:111111111111:environment/etl")));
    }

    private static ContainerRequestContext rest(String method, String body, Map<String, String> query) {
        return rest(method, "application/json", body, query);
    }

    private static ContainerRequestContext rest(String method, String mediaType, String body,
                                                Map<String, String> query) {
        ContainerRequestContext request = body == null ? mock(ContainerRequestContext.class) : request(mediaType, body);
        when(request.getMethod()).thenReturn(method);
        UriInfo uriInfo = mock(UriInfo.class);
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        query.forEach(parameters::add);
        when(uriInfo.getQueryParameters()).thenReturn(parameters);
        when(request.getUriInfo()).thenReturn(uriInfo);
        return request;
    }

    @Test
    void whatATaggingOperationChecksForAResourceHoldsItsArnAsTheRequestPathSpellsIt() {
        String stage = "arn:aws:apigateway:us-east-1::/restapis/abc/stages/dev";
        assertEquals(List.of("arn:aws:apigateway:us-east-1::/tags/"
                        + "arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2Fabc%2Fstages%2Fdev", "*"),
                RequestResources.taggedThrough("apigateway:TagResource", List.of(stage, "*"), "aws", "us-east-1",
                        "123456789012"));
        assertEquals(List.of(stage), RequestResources.taggedThrough("apigateway:GetRestApis", List.of(stage), "aws",
                "us-east-1", "123456789012"));
    }

    @Test
    void aRoutedCreateMakesEachApisOwnFormOfWhatItNames() {
        List<String> made = RequestResources.created("apigateway:CreateStage", null,
                SentRequest.json(JacksonConfig.jsonMapper().readTree("{\"restApiId\":\"abc\",\"stageName\":\"dev\","
                        + "\"deploymentId\":\"d1\"}")), "aws", "us-east-1", "123456789012");
        assertTrue(made.contains("arn:aws:apigateway:us-east-1::/restapis/abc/stages/dev"), made.toString());
        assertFalse(made.contains("arn:aws:apigateway:us-east-1::/apis/abc/stages/dev"), made.toString());
    }

    @Test
    void theArnsOfAnActionsTypesAreThoseOfTheirFormats() {
        String privateDomain = "arn:aws:apigateway:us-east-1:123456789012:/domainnames/private.example.com+abc123";
        assertEquals(List.of(privateDomain), RequestResources.arnsOfTypes("apigateway:CreateAccessAssociation",
                List.of("PrivateDomainName"), List.of(privateDomain,
                        "arn:aws:apigateway:us-east-1::/domainnames/public.example.com", privateDomain)));
    }

    @Test
    void whatARecordHoldsByIdentifierIsOfItsTypeInTheHoldersRegionAndAccount() {
        String cluster = "arn:aws-cn:rds:cn-north-1:123456789012:cluster:c1";
        String elsewhere = "arn:aws:rds:us-east-1:210987654321:db:other";
        assertEquals(List.of("arn:aws-cn:rds:cn-north-1:123456789012:db:i1", elsewhere),
                RequestResources.heldOfTypes("rds:DeleteDBInstance", List.of("db"), List.of("i1", elsewhere),
                        cluster));
        // Of two types, an identifier names neither.
        assertEquals(List.of(), RequestResources.heldOfTypes("rds:DeleteDBInstance", List.of("cluster", "db"),
                List.of("i1"), cluster));
    }

    private static ContainerRequestContext form(String body) {
        return MockQueryRequests.postedToRoot(request("application/x-www-form-urlencoded", body));
    }

    /** The JSON body as EventBridge's JSON 1.1 handler serves it. */
    private static ContainerRequestContext v1(String body) {
        return RequestResourceMembersTest.servedBy(json(body), "events");
    }

    /** The JSON body as EventBridge V2's SDKs send it, in CBOR to the RPC v2 handler that serves it. */
    private static ContainerRequestContext v2(String body) {
        try {
            return RequestResourceMembersTest.servedBy(request("application/cbor",
                    CBOR.writeValueAsBytes(JacksonConfig.jsonMapper().readTree(body))), "eventsv2");
        } catch (JacksonException e) {
            throw new UncheckedIOException(JacksonExceptions.asIOException(e));
        }
    }

    private static ContainerRequestContext request(String mediaType, String body) {
        return request(mediaType, body.getBytes(StandardCharsets.UTF_8));
    }

    private static ContainerRequestContext request(String mediaType, byte[] bytes) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        return request;
    }

    @Test
    void aRequiredArnIsCheckedAloneWithoutEveryResourceOfItsScope() {
        String acl = "arn:aws:wafv2:us-east-1:000000000000:regional/webacl/site/1a2b";
        assertEquals(List.of(acl), of("wafv2:GetSampledRequests",
                json("{\"WebAclArn\":\"" + acl + "\",\"Scope\":\"REGIONAL\",\"RuleMetricName\":\"rule\"}")));
        assertEquals(List.of(acl), of("wafv2:GetLoggingConfiguration",
                json("{\"ResourceArn\":\"" + acl + "\",\"LogScope\":\"CUSTOMER\"}")));

        String report = "arn:aws:pi:us-east-1:000000000000:perf-reports/rds/db-EXAMPLE/report-1";
        for (String operation : List.of("pi:TagResource", "pi:UntagResource")) {
            assertEquals(List.of(report), of(operation,
                    json("{\"ServiceType\":\"RDS\",\"ResourceARN\":\"" + report + "\"}")));
        }
    }

    @Test
    void anOperationTheGuideGivesCrossAccountSupportActsInTheAccountItsTableArnNames() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        String other = "arn:aws:dynamodb:us-east-1:111111111111:table/orders";
        Map<String, String> bodies = Map.of(
                "dynamodb:GetItem", "{\"TableName\":\"" + other + "\",\"Key\":{}}",
                "dynamodb:Query", "{\"TableName\":\"" + other + "\",\"IndexName\":\"byDay\"}",
                "dynamodb:BatchWriteItem", "{\"RequestItems\":{\"" + other + "\":[]}}",
                // A transaction is checked by its items, each as its own action.
                "dynamodb:TransactWriteItems", "{\"TransactItems\":[{\"Put\":{\"TableName\":\"" + other
                        + "\",\"Item\":{}}}]}");
        for (Map.Entry<String, String> call : bodies.entrySet()) {
            assertEquals(Set.of("111111111111"), RequestResources.inItsAccounts(call.getKey(),
                    mapper.readTree(call.getValue()), "aws", "us-east-1", "000000000000", null), call.getKey());
        }
        assertEquals(Set.of("000000000000"), RequestResources.inItsAccounts("dynamodb:GetItem",
                mapper.readTree("{\"TableName\":\"orders\",\"Key\":{}}"), "aws", "us-east-1", "000000000000",
                null));
        // One the guide gives no cross-account support reads none so.
        assertEquals(Set.of(), RequestResources.inItsAccounts("dynamodb:DescribeTimeToLive",
                mapper.readTree("{\"TableName\":\"" + other + "\"}"), "aws", "us-east-1", "000000000000", null));
    }

    @Test
    void aResponseSelectorValueGivesItsActionAndConditionKeysFromTheTable() {
        Map<String, RequestResources.ResponseAction> selected =
                RequestResources.responseActions("pi:ListAvailableResourceDimensions");

        assertEquals(Set.of("DescribeDimensionKeys", "GetDimensionKeyDetails", "GetResourceMetrics"),
                selected.keySet());
        selected.forEach((value, response) -> assertEquals(new RequestResources.ResponseAction("pi:" + value,
                List.of("pi:Dimensions")), response));
        assertEquals(Map.of(), RequestResources.responseActions("pi:GetResourceMetrics"));
    }

    /**
     * An operation AWS's emulator says a Cloud Control create handler makes as its one call makes the resource its
     * request names; another operation of the resource, or a call no create handler makes alone, does not.
     */
    @Test
    void aCreateHandlersOneCallMakesTheResourceItsRequestNames() {
        assertTrue(RequestResources.createCall("s3:CreateBucket"));
        assertTrue(RequestResources.createCall("sqs:CreateQueue"));
        assertFalse(RequestResources.createCall("s3:DeleteBucket"));
        assertFalse(RequestResources.createCall("kinesis:CreateStream"));
        assertFalse(RequestResources.createCall(null));
    }
}

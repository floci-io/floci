package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A JSON request is checked as the enforcement filter checks the same request made directly. */
class RequestChecksTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String APPLICATION = "arn:aws:emr-serverless:us-east-1:000000000000:/applications/a";

    private static List<RequestChecks.Check> checks(String operation, String body) throws Exception {
        return RequestChecks.of(operation, MAPPER.readTree(body), "aws", "us-east-1", "000000000000", null);
    }

    @Test
    void aTaggedCreateGivesItsTagsAsResourceTagsOnlyForAResourceThatDoesNotExist() throws Exception {
        String body = "{\"Name\":\"s\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"blue\"}]}";
        StoredResourceArns stored = mock(StoredResourceArns.class);

        assertTrue(tagContext(body, stored).containsKey("aws:ResourceTag/team"));
        when(stored.exists(anyString())).thenReturn(true);
        assertFalse(tagContext(body, stored).containsKey("aws:ResourceTag/team"));
    }

    private static Map<String, List<String>> tagContext(String body, StoredResourceArns stored) throws Exception {
        return RequestChecks.of("secretsmanager:CreateSecret", MAPPER.readTree(body), "aws", "us-east-1", "000000000000", stored)
                .stream().filter(check -> "secretsmanager:TagResource".equals(check.action())).findFirst().orElseThrow().context();
    }

    @Test
    void anOperationIsCheckedOnTheResourcesItsRequestNames() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", APPLICATION, Map.of())),
                checks("emr-serverless:StartApplication", "{\"applicationId\":\"a\"}"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:CreateApplication", "*", Map.of())),
                checks("emr-serverless:CreateApplication", "{}"));
    }

    /**
     * A Data API request also needs reading the secret it names, as the Aurora user guide says the Data API reads it as
     * its caller ("Data API transparently calls Secrets Manager, which allows (or denies) the user's request for the
     * secret"); a secret named by no ARN of a secret needs nothing more.
     */
    @Test
    void aDataApiRequestAlsoNeedsReadingTheSecretItNames() throws Exception {
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:orders";
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:db-AbCdEf";
        assertEquals(List.of(new RequestChecks.Check("rds-data:ExecuteStatement", cluster, Map.of()),
                        new RequestChecks.Check("secretsmanager:GetSecretValue", secret, Map.of())),
                checks("rds-data:ExecuteStatement",
                        "{\"resourceArn\":\"" + cluster + "\",\"secretArn\":\"" + secret + "\",\"sql\":\"select 1\"}"));
        assertEquals(List.of(new RequestChecks.Check("rds-data:BeginTransaction", cluster, Map.of())),
                checks("rds-data:BeginTransaction", "{\"resourceArn\":\"" + cluster + "\",\"secretArn\":\"db\"}"));
    }

    /** A request naming none of the resources its operation acts on is checked on {@code *}, as the filter does. */
    @Test
    void aRequestNamingNoneOfItsResourcesIsCheckedOnAnyResource() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartApplication", "*", Map.of())),
                checks("emr-serverless:StartApplication", "{}"));
    }

    @Test
    void aJobRunsRoleAndTagsAreCheckedBesideItsAction() throws Exception {
        String role = "arn:aws:iam::000000000000:role/job";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("emr-serverless:StartJobRun", APPLICATION, tagged),
                        new RequestChecks.Check("iam:PassRole", role,
                                Map.of("iam:PassedToService", List.of("emr-serverless.amazonaws.com"))),
                        new RequestChecks.Check("emr-serverless:TagResource", APPLICATION, tagged)),
                checks("emr-serverless:StartJobRun",
                        "{\"applicationId\":\"a\",\"executionRoleArn\":\"" + role + "\",\"tags\":{\"team\":\"data\"}}"));
    }

    /**
     * A create whose tags need several tagging actions is checked for each with the tags, on the resource the page
     * granting them names, as the Aurora User Guide has for a data group: "To add tags when you create a data group,
     * grant rds:AddTagsToResource and rds:AddTagsToDataGroup on *". The create itself is checked on its cluster. The
     * Service Reference lists {@code rds:req-tag/<key>} on the create and on rds:AddTagsToResource alone.
     */
    @Test
    void aCreateWhoseTagsNeedSeveralTaggingActionsIsCheckedForEach() throws Exception {
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        List<RequestChecks.Check> checks = checks("rds:CreateDataGroup", "{\"DBClusterIdentifier\":\"c\","
                + "\"DataGroupIdentifier\":\"g\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}");
        assertEquals(List.of("rds:CreateDataGroup", "rds:AddTagsToDataGroup", "rds:AddTagsToResource"),
                checks.stream().map(RequestChecks.Check::action).distinct().toList());
        Map<String, List<String>> keyed = Map.of("aws:RequestTag/team", List.of("data"),
                "rds:req-tag/team", List.of("data"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(keyed, tagged, keyed), checks.stream().map(RequestChecks.Check::context).toList());
        assertEquals(List.of("arn:aws:rds:us-east-1:000000000000:cluster:c"), checks.stream()
                .filter(check -> check.action().equals("rds:CreateDataGroup")).map(RequestChecks.Check::resource)
                .toList());
        assertEquals(List.of("*", "*"), checks.stream().filter(check -> !check.action().equals("rds:CreateDataGroup"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * An option group's role is read from a body as from a request of its own: the value of each option's
     * {@code IAM_ROLE_ARN} setting, and not that of a setting of another name beside it.
     */
    @Test
    void anOptionGroupPassesTheRoleItsIamRoleSettingHoldsFromABody() throws Exception {
        String role = "arn:aws:iam::000000000000:role/r";
        assertEquals(List.of(role), checks("rds:ModifyOptionGroup", "{\"OptionGroupName\":\"g\",\"OptionsToInclude\":[{"
                + "\"OptionName\":\"SQLSERVER_AUDIT\",\"OptionSettings\":[{\"Name\":\"S3_BUCKET_ARN\","
                + "\"Value\":\"arn:aws:iam::000000000000:role/bucket\"},{\"Name\":\"IAM_ROLE_ARN\",\"Value\":\"" + role
                + "\"}]}]}").stream().filter(check -> check.action().equals("iam:PassRole"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A create whose tags need either of two tagging actions has each one's checks marked as one of those any one of
     * which will do: CreateLogGroup's API reference has "you must have either the logs:TagResource or
     * logs:TagLogGroup permission". Its own action is checked as always. One carrying no tags needs neither.
     */
    @Test
    void aCreateWhoseTagsNeedEitherOfTwoTaggingActionsChecksEachAsAnyOne() throws Exception {
        Map<String, List<Boolean>> anyAction = new TreeMap<>();
        checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\",\"tags\":{\"team\":\"data\"}}").forEach(check ->
                anyAction.computeIfAbsent(check.action(), action -> new ArrayList<>()).add(check.anyAction()));
        assertEquals(Map.of("logs:CreateLogGroup", List.of(false), "logs:TagLogGroup", List.of(true),
                "logs:TagResource", List.of(true)), anyAction);
        assertEquals(List.of("logs:CreateLogGroup"), checks("logs:CreateLogGroup", "{\"logGroupName\":\"g\"}").stream()
                .map(RequestChecks.Check::action).toList());
    }

    /**
     * A transaction is checked as each of its items' actions on that item's table, as the DynamoDB developer guide's
     * "Using IAM with DynamoDB transactions" has it: "Permissions for Put, Update, Delete, and Get actions are governed
     * by the permissions used for the underlying PutItem, UpdateItem, DeleteItem, and GetItem operations". Each check
     * carries its item, for the keys only DynamoDB's reader reads.
     */
    @Test
    void aTransactionIsCheckedAsEachOfItsItemsActions() throws Exception {
        JsonNode body = MAPPER.readTree("{\"TransactItems\":[{\"Put\":{\"TableName\":\"a\",\"Item\":{}}},"
                + "{\"Delete\":{\"TableName\":\"b\",\"Key\":{}}}]}");
        String tables = "arn:aws:dynamodb:us-east-1:000000000000:table/";
        assertEquals(List.of(
                        new RequestChecks.Check("dynamodb:PutItem", tables + "a", Map.of(),
                                body.at("/TransactItems/0/Put")),
                        new RequestChecks.Check("dynamodb:DeleteItem", tables + "b", Map.of(),
                                body.at("/TransactItems/1/Delete"))),
                RequestChecks.of("dynamodb:TransactWriteItems", body, "aws", "us-east-1", "000000000000", null));
    }

    /**
     * A ReEncrypt is checked as {@code kms:ReEncryptFrom} on its source key and {@code kms:ReEncryptTo} on its
     * destination key, each with {@code kms:ReEncryptOnSameKey} saying whether the two are one key.
     */
    @Test
    void aReEncryptIsCheckedAsReEncryptFromAndReEncryptTo() throws Exception {
        String from = "arn:aws:kms:us-east-1:000000000000:key/1111";
        String to = "arn:aws:kms:us-east-1:000000000000:key/2222";
        Map<String, List<String>> differentKeys = Map.of("kms:ReEncryptOnSameKey", List.of("false"));
        assertEquals(List.of(new RequestChecks.Check("kms:ReEncryptFrom", from, differentKeys),
                        new RequestChecks.Check("kms:ReEncryptTo", to, differentKeys)),
                checks("kms:ReEncrypt", "{\"CiphertextBlob\":\"AAAA\",\"SourceKeyId\":\"" + from
                        + "\",\"DestinationKeyId\":\"" + to + "\"}"));
    }

    /**
     * An operation checked as its own action and another's on the same resources is checked as both, the other on what
     * the request names too: a Secrets Manager ValidateResourcePolicy needs {@code secretsmanager:PutResourcePolicy}.
     */
    @Test
    void anOperationCheckedAsItsOwnActionAndAnotherIsCheckedAsBoth() throws Exception {
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:s-AbCdEf";
        assertEquals(List.of(new RequestChecks.Check("secretsmanager:ValidateResourcePolicy", secret, Map.of()),
                        new RequestChecks.Check("secretsmanager:PutResourcePolicy", secret, Map.of())),
                checks("secretsmanager:ValidateResourcePolicy", "{\"SecretId\":\"" + secret
                        + "\",\"ResourcePolicy\":\"{}\"}"));
    }

    /**
     * A check of the request itself takes the keys its request carries of its own action, as the filter gives them,
     * each side of a ReEncrypt included; a part's, a passed role's and a tagging action's take none.
     */
    @Test
    void theKeysOfTheRequestGoToTheChecksOfTheRequestItself() throws Exception {
        for (RequestChecks.Check check : checks("kms:ReEncrypt", "{\"CiphertextBlob\":\"AAAA\","
                + "\"SourceKeyId\":\"arn:aws:kms:us-east-1:000000000000:key/1111\","
                + "\"DestinationKeyId\":\"arn:aws:kms:us-east-1:000000000000:key/2222\"}")) {
            assertEquals(Optional.of(check.action()), RequestChecks.requestKeysOf("kms:ReEncrypt", check));
        }
        JsonNode body = MAPPER.readTree("{\"TransactItems\":[{\"Put\":{\"TableName\":\"a\",\"Item\":{}}}]}");
        RequestChecks.Check item = RequestChecks.of("dynamodb:TransactWriteItems", body, "aws", "us-east-1",
                "000000000000", null).getFirst();
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("dynamodb:TransactWriteItems", item));
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("emr-serverless:StartJobRun",
                new RequestChecks.Check("iam:PassRole", "arn:aws:iam::000000000000:role/job", Map.of())));
        RequestChecks.Check tagging = checks("sns:CreateTopic",
                "{\"Name\":\"t\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"data\"}]}").stream()
                .filter(check -> "sns:TagResource".equals(check.action())).findFirst().orElseThrow();
        assertEquals(Optional.empty(), RequestChecks.requestKeysOf("sns:CreateTopic", tagging));
    }

    /**
     * An action the operation needs beside its own when its request names a member is checked where the request names
     * it, on what the operation is checked on: a CreateSecret naming {@code AddReplicaRegions} needs
     * {@code secretsmanager:ReplicateSecretToRegions}. One not naming it needs nothing more.
     */
    @Test
    void anActionAMemberCallsForIsCheckedWhereTheRequestNamesIt() throws Exception {
        List<RequestChecks.Check> replicated = checks("secretsmanager:CreateSecret",
                "{\"Name\":\"s\",\"AddReplicaRegions\":[{\"Region\":\"us-west-2\"}]}");
        List<String> created = replicated.stream().filter(check -> check.action().equals("secretsmanager:CreateSecret"))
                .map(RequestChecks.Check::resource).toList();
        assertEquals(created, replicated.stream()
                .filter(check -> check.action().equals("secretsmanager:ReplicateSecretToRegions"))
                .map(RequestChecks.Check::resource).toList());
        assertEquals(List.of("secretsmanager:CreateSecret"), checks("secretsmanager:CreateSecret", "{\"Name\":\"s\"}")
                .stream().map(RequestChecks.Check::action).distinct().toList());
    }

    /** An Amplify StartJob retries the job it names, or starts a new one of the branch, whose ID the service makes. */
    @Test
    void aJobTheServiceMakesHasItsIdOpen() throws Exception {
        String jobs = "arn:aws:amplify:us-east-1:000000000000:apps/d1/branches/main/jobs/";
        assertEquals(List.of(jobs + "*"), checks("amplify:StartJob",
                "{\"appId\":\"d1\",\"branchName\":\"main\",\"jobType\":\"RELEASE\"}").stream()
                .map(RequestChecks.Check::resource).toList());
        assertEquals(List.of(jobs + "7"), checks("amplify:StartJob",
                "{\"appId\":\"d1\",\"branchName\":\"main\",\"jobType\":\"RETRY\",\"jobId\":\"7\"}").stream()
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A web ACL is put on a resource with an action of the resource's own service, and on an Amplify app with the
     * permission policy of the web ACL too, as the guides of AWS WAF and Amplify say.
     */
    @Test
    void aWebAclNeedsTheActionsOfTheServiceItsResourceIsOf() throws Exception {
        String acl = "arn:aws:wafv2:us-east-1:000000000000:global/webacl/a/1";
        String app = "arn:aws:amplify:us-east-1:000000000000:apps/d1";
        assertEquals(Map.of("amplify:AssociateWebACL", app, "wafv2:GetPermissionPolicy", acl,
                "wafv2:PutPermissionPolicy", acl), companionsOfAWebAcl(acl, app));
        String gen3 = "arn:aws:amplifygen3:us-east-1:000000000000:app/shop";
        assertEquals(Map.of("amplifygen3:AssociateWebACL", gen3, "wafv2:GetPermissionPolicy", acl,
                "wafv2:PutPermissionPolicy", acl), companionsOfAWebAcl(acl, gen3));
        String pool = "arn:aws:cognito-idp:us-east-1:000000000000:userpool/us-east-1_a";
        assertEquals(Map.of("cognito-idp:AssociateWebACL", pool), companionsOfAWebAcl(acl, pool));

        String balancer = "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/b/1";
        assertEquals(Map.of("elasticloadbalancing:CreateWebACLAssociation", balancer,
                "elasticloadbalancing:SetWebAcl", balancer), companionsOfAWebAcl(acl, balancer));
        assertTrue(webAclChecks(acl, balancer).stream().filter(check -> !check.action().startsWith("wafv2:"))
                .allMatch(RequestChecks.Check::anyAction));
        assertTrue(webAclChecks(acl, app).stream().noneMatch(RequestChecks.Check::anyAction));
    }

    private static Map<String, String> companionsOfAWebAcl(String acl, String resource) throws Exception {
        return webAclChecks(acl, resource).stream().filter(check -> !check.action().equals("wafv2:AssociateWebACL"))
                .collect(Collectors.toMap(RequestChecks.Check::action, RequestChecks.Check::resource));
    }

    private static List<RequestChecks.Check> webAclChecks(String acl, String resource) throws Exception {
        return checks("wafv2:AssociateWebACL",
                "{\"WebACLArn\":\"" + acl + "\",\"ResourceArn\":\"" + resource + "\"}");
    }

    /** One the table checks on what a member names is checked on the ARN the body gives there: a Rerank's model. */
    @Test
    void anActionCheckedOnWhatAMemberNamesIsCheckedOnTheArnTheBodyGives() throws Exception {
        String model = "arn:aws:bedrock:us-east-1::foundation-model/amazon.rerank-v1:0";
        List<RequestChecks.Check> checks = checks("bedrock:Rerank", "{\"rerankingConfiguration\":{"
                + "\"bedrockRerankingConfiguration\":{\"modelConfiguration\":{\"modelArn\":\"" + model + "\"}}},"
                + "\"queries\":[],\"sources\":[]}");
        assertEquals(List.of(model), checks.stream().filter(check -> check.action().equals("bedrock:InvokeModel"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * One the table checks on {@code *} is so checked, with the keys it gives it: a CodeArtifact GetAuthorizationToken
     * needs {@code sts:GetServiceBearerToken} with {@code sts:AWSServiceName}. A member a body cannot carry, the
     * {@code ?duration} query parameter, gives no key.
     */
    @Test
    void anActionCheckedOnAnyResourceIsCheckedWithTheKeysTheTableGivesIt() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("sts:GetServiceBearerToken", "*",
                        Map.of("sts:AWSServiceName", List.of("codeartifact.amazonaws.com")))),
                checks("codeartifact:GetAuthorizationToken", "{\"domain\":\"d\"}").stream()
                        .filter(check -> check.action().equals("sts:GetServiceBearerToken")).toList());
    }

    /**
     * One the table checks in the Region a value names is checked on the operation's resource there, with the keys it
     * gives it: an SES CreateEmailIdentity replicating a parent identity's signing key from us-west-2 needs
     * {@code ses:ReplicateEmailIdentityDkimSigningKey} on the identity in us-west-2, with {@code ses:ReplicaRegion} the
     * Region the call is made in. One naming no Region needs nothing more.
     */
    @Test
    void anActionCheckedInTheRegionAValueNamesIsCheckedOnTheResourceThere() throws Exception {
        assertEquals(List.of(new RequestChecks.Check("ses:ReplicateEmailIdentityDkimSigningKey",
                        "arn:aws:ses:us-west-2:000000000000:identity/example.com",
                        Map.of("ses:ReplicaRegion", List.of("us-east-1")))),
                checks("ses:CreateEmailIdentity", "{\"EmailIdentity\":\"example.com\",\"DkimSigningAttributes\":"
                        + "{\"DomainSigningAttributesOrigin\":\"AWS_SES_US_WEST_2\"}}").stream()
                        .filter(check -> check.action().equals("ses:ReplicateEmailIdentityDkimSigningKey")).toList());
        assertEquals(List.of("ses:CreateEmailIdentity"), checks("ses:CreateEmailIdentity",
                "{\"EmailIdentity\":\"example.com\",\"DkimSigningAttributes\":{\"DomainSigningAttributesOrigin\":"
                        + "\"EXTERNAL\"}}").stream().map(RequestChecks.Check::action).distinct().toList());
    }

    /**
     * One a flag of the body calls for is checked where the body sets it, letter case aside as a handler reads it: a
     * FilterLogEvents setting {@code unmask} needs {@code logs:Unmask} on its log group. One leaving it unset or false
     * needs nothing more.
     */
    @Test
    void anActionAFlagCallsForIsCheckedWhereTheBodySetsIt() throws Exception {
        String group = "arn:aws:logs:us-east-1:000000000000:log-group:g";
        for (String unmask : List.of("true", "\"TRUE\"")) {
            assertEquals(List.of(new RequestChecks.Check("logs:Unmask", group, Map.of())),
                    checks("logs:FilterLogEvents", "{\"logGroupName\":\"g\",\"unmask\":" + unmask + "}").stream()
                            .filter(check -> check.action().equals("logs:Unmask")).toList(), unmask);
        }
        for (String body : List.of("{\"logGroupName\":\"g\",\"unmask\":false}", "{\"logGroupName\":\"g\"}")) {
            assertEquals(List.of("logs:FilterLogEvents"), checks("logs:FilterLogEvents", body).stream()
                    .map(RequestChecks.Check::action).distinct().toList(), body);
        }
    }

    /** A member only a label of a URI sets is none a body sets: a Converse's {@code /modelId} names no prompt here. */
    @Test
    void aMemberOnlyAUriSetsCallsForNothingInABody() throws Exception {
        assertEquals(List.of(), checks("bedrock:Converse", "{\"modelId\":\"arn:aws:bedrock:us-east-1:000000000000:"
                + "prompt/P1\",\"messages\":[]}").stream()
                .filter(check -> check.action().equals("bedrock:RenderPrompt")).toList());
    }

    /**
     * A Converse applying a guardrail needs {@code bedrock:ApplyGuardrail} on it, named by its ID or its ARN, as the
     * filter checks the same request; one applying none needs nothing of it.
     */
    @Test
    void aGuardrailAConverseAppliesIsCheckedForApplyingIt() throws Exception {
        String guardrail = "arn:aws:bedrock:us-east-1:000000000000:guardrail/gr1";
        for (String named : List.of("gr1", guardrail)) {
            assertEquals(List.of(guardrail), checks("bedrock:Converse", "{\"modelId\":\"m\",\"messages\":[],"
                    + "\"guardrailConfig\":{\"guardrailIdentifier\":\"" + named + "\",\"guardrailVersion\":\"1\"}}")
                    .stream().filter(check -> check.action().equals("bedrock:ApplyGuardrail"))
                    .map(RequestChecks.Check::resource).toList());
        }
        assertEquals(List.of(), checks("bedrock:Converse", "{\"modelId\":\"m\",\"messages\":[]}").stream()
                .filter(check -> check.action().equals("bedrock:ApplyGuardrail")).toList());
    }

    /**
     * A Query request's form is read as the filter reads the same request made directly: a CreateTopic's numbered
     * tags need {@code sns:TagResource} with them as {@code aws:RequestTag}, and the role an entry of its
     * {@code Attributes} map names needs {@code iam:PassRole}.
     */
    @Test
    void aQueryFormIsReadAsTheSameRequestMadeDirectly() {
        String role = "arn:aws:iam::000000000000:role/feedback";
        List<RequestChecks.Check> checks = RequestChecks.of("sns:CreateTopic", new SentRequest(null, Map.of(
                "Action", "CreateTopic", "Name", "t", "Tags.member.1.Key", "team", "Tags.member.1.Value", "data",
                "Attributes.entry.1.key", "HTTPSuccessFeedbackRoleArn", "Attributes.entry.1.value", role)),
                "aws", "us-east-1", "000000000000", null, null);

        assertEquals(List.of(List.of("data")), checks.stream().filter(check -> check.action().equals("sns:TagResource"))
                .map(check -> check.context().get("aws:RequestTag/team")).toList());
        assertEquals(List.of(role), checks.stream().filter(check -> check.action().equals("iam:PassRole"))
                .map(RequestChecks.Check::resource).toList());
    }

    /**
     * A Resource Groups Tagging API write needs, beside its own action on {@code *}, the tagging permission of the
     * service owning each resource it names, as its handler checks it ("you must also have the tagging permission
     * defined by the service that created the resource"): the type's action, with the request-tag keys it takes.
     */
    @Test
    void aTaggingApiWriteIsCheckedOnEachResourceForItsOwningServicesTaggingAction() throws Exception {
        String vpc = "arn:aws:ec2:us-east-1:000000000000:vpc/vpc-0a1b2c3d";
        String instance = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";
        Map<String, List<String>> tagged = Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("ec2:CreateTags", vpc, tagged),
                        new RequestChecks.Check("ec2:CreateTags", instance, tagged)),
                checks("tag:TagResources", "{\"ResourceARNList\":[\"" + vpc + "\",\"" + instance + "\"],"
                        + "\"Tags\":{\"team\":\"a\"}}"));
    }

    /**
     * What a tagging API page says a type also needs is checked so as well: the read of a bucket's tags to tag it and
     * of a Glue connection to untag it, neither of which takes a key of the request's.
     */
    @Test
    void aTaggingApiWriteIsCheckedForTheReadAPageSaysTheTypeNeeds() throws Exception {
        String connection = "arn:aws:glue:us-east-1:000000000000:connection/c1";
        String arns = "\"ResourceARNList\":[\"arn:aws:s3:::b1\",\"" + connection + "\"]";
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("s3:GetBucketTagging", "arn:aws:s3:::b1", Map.of())),
                checks("tag:TagResources", "{" + arns + ",\"Tags\":{\"team\":\"a\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("glue:GetConnection", connection, Map.of())),
                checks("tag:UntagResources", "{" + arns + ",\"TagKeys\":[\"team\"]}"));
    }

    /** An untag gives the owning service's action the keys it removes as {@code aws:TagKeys}, and nothing else. */
    @Test
    void aTaggingApiUntagGivesTheOwningServicesActionTheKeysItRemoves() throws Exception {
        String instance = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("ec2:DeleteTags", instance, Map.of("aws:TagKeys", List.of("team")))),
                checks("tag:UntagResources", "{\"ResourceARNList\":[\"" + instance + "\"],\"TagKeys\":[\"team\"]}"));
    }

    /**
     * The role path reads a write's members as its handler does ({@link TaggingApiMembers}): a list given as an object,
     * or tags given as an array, is a member the handler answers as missing, so it names nothing to check either. Tags
     * given as an array give no key: each resource is still checked for its tagging action, with no
     * {@code aws:RequestTag} key and an empty {@code aws:TagKeys}.
     */
    @Test
    void aTaggingApiWritesMembersOfAnotherShapeNameNothingAsTheHandlerReadsThem() throws Exception {
        String instance = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of())),
                checks("tag:TagResources", "{\"ResourceARNList\":{\"a\":\"" + instance + "\"},"
                        + "\"Tags\":{\"team\":\"a\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of()),
                        new RequestChecks.Check("ec2:DeleteTags", instance, Map.of("aws:TagKeys", List.of()))),
                checks("tag:UntagResources", "{\"ResourceARNList\":[\"" + instance + "\"],"
                        + "\"TagKeys\":{\"k\":\"team\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of()),
                        new RequestChecks.Check("ec2:CreateTags", instance, Map.of("aws:TagKeys", List.of()))),
                checks("tag:TagResources", "{\"ResourceARNList\":[\"" + instance + "\"],\"Tags\":[\"team\"]}"));
        assertNull(TaggingApiMembers.tagsOrNull(MAPPER.readTree("[\"team\"]")));
        assertEquals(Map.of("team", "a"), TaggingApiMembers.tagsOrNull(MAPPER.readTree("{\"team\":\"a\"}")));
        assertEquals(null, TaggingApiMembers.stringsOrNull(MAPPER.readTree("{\"k\":\"v\"}")));
    }

    /**
     * A resource the table gives no action for is checked for the write's own action alone, as in its handler: among
     * them an ECS cluster and a log group, whose tagging actions no example of the tagging API's pages gives a side,
     * and an API Gateway REST API.
     */
    @Test
    void aTaggingApiWriteOnAResourceTheTableHasNoActionForIsCheckedForItsOwnActionAlone() throws Exception {
        String arns = "\"ResourceARNList\":[\"arn:aws:sqs:us-east-1:000000000000:q1\","
                + "\"arn:aws:ecs:us-east-1:000000000000:cluster/c1\","
                + "\"arn:aws:nosuchservice:us-east-1:000000000000:thing/t1\",\"arn:aws:s3:::b1/key.txt\","
                + "\"arn:aws:logs:us-east-1:000000000000:log-group:g1\","
                + "\"arn:aws:apigateway:us-east-1::/restapis/a1b2c3\"]";
        assertEquals(List.of(new RequestChecks.Check("tag:TagResources", "*", Map.of())),
                checks("tag:TagResources", "{" + arns + ",\"Tags\":{\"k\":\"v\"}}"));
        assertEquals(List.of(new RequestChecks.Check("tag:UntagResources", "*", Map.of())),
                checks("tag:UntagResources", "{" + arns + ",\"TagKeys\":[\"k\"]}"));
    }

    /**
     * The tagging API writes the role path checks are exactly the operations whose generated per-entry rows name a
     * side of the tagging API action table, each read from the members its row names, taken here from the vendored file
     * itself. A regeneration that dropped TagResources' or UntagResources' row would leave its role-path calls with no
     * per-resource check, so the two are pinned as well.
     */
    @Test
    void theTaggingApiWritesAreTheGeneratedByResourceTypeRows() throws Exception {
        Map<String, List<IamAuthorizedActions.TaggingWrite>> generated = new TreeMap<>();
        try (InputStream in = RequestChecksTest.class.getClassLoader()
                .getResourceAsStream("aws/iam-authorized-actions.json")) {
            MAPPER.readTree(in).path("perEntry").properties().forEach(namespace -> namespace.getValue().properties()
                    .forEach(operation -> {
                        List<IamAuthorizedActions.TaggingWrite> writes = new ArrayList<>();
                        operation.getValue().forEach(row -> {
                            if (row.has("byResourceType")) {
                                writes.add(new IamAuthorizedActions.TaggingWrite(
                                        TaggingApiActions.Side.of(row.path("byResourceType").asString()),
                                        row.path("resources").asString(null), row.path("tags").asString(null),
                                        row.path("tagKeys").asString(null)));
                            }
                        });
                        if (!writes.isEmpty()) {
                            generated.put(namespace.getKey() + ":" + operation.getKey(), List.copyOf(writes));
                        }
                    }));
        }
        assertEquals(generated, new TreeMap<>(RequestChecks.TAGGING_API_WRITES));
        assertEquals(Set.of("tag:TagResources", "tag:UntagResources"), RequestChecks.TAGGING_API_WRITES.keySet());
    }

    /** An operation the request-resource table does not read needs nothing here. */
    @Test
    void anOperationTheTableDoesNotReadNeedsNothing() throws Exception {
        JsonNode body = MAPPER.readTree("{}");
        assertEquals(List.of(), RequestChecks.of("nothing:DoesIt", body, "aws", "us-east-1", "000000000000", null));
    }

    /**
     * A role handed over by a caller allowed some actions goes to the service the roles their requests pass all go to,
     * as the table reads it, the actions matched as IAM matches them; actions passing none, or roles of more than one
     * service, name none.
     */
    @Test
    void aRoleHandedOverGoesToTheOneServiceItsActionsPassRolesTo() {
        Map<String, List<String>> machines = Map.of("iam:PassedToService", List.of("states.amazonaws.com"));
        assertEquals(machines, RequestChecks.passedToContext(List.of("states:CreateStateMachine",
                "states:DescribeStateMachine")));
        assertEquals(machines, RequestChecks.passedToContext(List.of("STATES:createstatemachine")));
        assertEquals(Map.of(), RequestChecks.passedToContext(List.of("sqs:CreateQueue")));
        assertEquals(Map.of(), RequestChecks.passedToContext(List.of("states:CreateStateMachine",
                "lambda:CreateFunction")));
    }
}

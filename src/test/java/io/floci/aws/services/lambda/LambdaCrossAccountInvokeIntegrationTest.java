package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.mockito.ArgumentMatcher;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.lambda.LambdaRestFixtures.addPermission;
import static io.floci.aws.services.lambda.LambdaRestFixtures.lambda;
import static io.floci.aws.services.lambda.LambdaRestFixtures.publishVersionAndAlias;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.hamcrest.Matchers.startsWith;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Under IAM enforcement, a call to a function in another account needs the function policy to allow
 * the caller as well as the caller's own policy (Lambda Developer Guide, function URLs: "If the
 * principal making the request is in a different account, then the principal must have both an
 * identity-based policy ... and permissions granted to them in a resource-based policy"). Lambda
 * authorizes a call against the function, version or alias ARN the call names, so a function addressed
 * by ARN is evaluated as that ARN, in its own account and with its qualifier.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaCrossAccountInvokeIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "444455556666";
    private static final String CALLER = "777788889999";
    private static final String SM_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String INVOKE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""";
    private static final String ROTATE_AND_INVOKE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"secretsmanager:*","Resource":"*"},
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""";

    @InjectMock
    LambdaExecutorService executor;

    /** How to delete each thing the test created, pushed as it is created and run newest first. */
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void stubExecutor() {
        when(executor.invoke(any(), any(), any(), anyInt(), any(), any()))
                .thenReturn(new InvokeResult(200, null, "{}".getBytes(StandardCharsets.UTF_8), null, "req"));
    }

    @Test
    void anotherAccountsFunctionIsRefusedWhenItsPolicyGrantsNothing() {
        String functionArn = createFunction(OWNER, "victim-" + suffix());
        String caller = createUser(CALLER, "invoker-" + suffix(), INVOKE_ANYTHING);

        invoke(caller, functionArn)
                .statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));

        verify(executor, never()).invoke(argThat(isFunction(functionArn)), any(), any(), anyInt(), any(), any());
    }

    @Test
    void aGrantToTheCallersAccountLetsItInvoke() {
        String functionArn = createFunction(OWNER, "shared-" + suffix());
        addPermission(OWNER, functionArn, null, Map.of("Principal", CALLER));
        String caller = createUser(CALLER, "invoker-" + suffix(), INVOKE_ANYTHING);

        invoke(caller, functionArn).statusCode(200);

        verify(executor).invoke(argThat(isFunction(functionArn)), any(), any(), anyInt(), any(), any());
    }

    /**
     * {@code InvokeWithResponseStream}, which Lambda authorizes as {@code lambda:InvokeFunction}, runs the function of
     * another account its ARN names, never the caller's function of that name, once that function's policy grants it.
     */
    @Test
    void aResponseStreamOfAnotherAccountsFunctionRunsThatFunction() {
        when(executor.invokeStreaming(any(), any(), anyInt(), any(), any(), anyBoolean(), any()))
                .thenReturn(new InvokeResult(200, null, "{}".getBytes(StandardCharsets.UTF_8), null, "req"));
        String name = "streamed-" + suffix();
        String functionArn = createFunction(OWNER, name);
        String ownArn = createFunction(CALLER, name);
        String caller = createUser(CALLER, "streamer-" + suffix(), INVOKE_ANYTHING);

        lambda(caller).body("{}").post("/2021-11-15/functions/{name}/response-streaming-invocations", functionArn)
                .then().statusCode(403);

        addPermission(OWNER, functionArn, null, Map.of("Principal", CALLER));
        lambda(caller).body("{}").post("/2021-11-15/functions/{name}/response-streaming-invocations", functionArn)
                .then().statusCode(200);

        verify(executor).invokeStreaming(argThat(isFunction(functionArn)), any(), anyInt(), any(), any(),
                anyBoolean(), any());
        verify(executor, never()).invokeStreaming(argThat(isFunction(ownArn)), any(), anyInt(), any(), any(),
                anyBoolean(), any());
    }

    @Test
    void aGrantDoesNotStandInForTheCallersOwnPolicy() {
        String functionArn = createFunction(OWNER, "shared-" + suffix());
        addPermission(OWNER, functionArn, null, Map.of("Principal", CALLER));
        String caller = createUser(CALLER, "no-lambda-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""");

        invoke(caller, functionArn).statusCode(403);
    }

    @Test
    void aPartialArnReachesTheAccountItNames() {
        String name = "partial-" + suffix();
        String functionArn = createFunction(OWNER, name);
        String caller = createUser(CALLER, "invoker-" + suffix(), INVOKE_ANYTHING);

        invoke(caller, OWNER + ":function:" + name).statusCode(403);

        addPermission(OWNER, functionArn, null, Map.of("Principal", CALLER));
        invoke(caller, OWNER + ":function:" + name).statusCode(200);

        verify(executor).invoke(argThat(isFunction(functionArn)), any(), any(), anyInt(), any(), any());
    }

    @Test
    void aGrantNamingARoleCoversThatRolesSessionsOnly() {
        String functionArn = createFunction(OWNER, "role-scoped-" + suffix());
        String grantedRole = "deploy.bot-" + suffix();
        String otherRole = "other-" + suffix();
        createRole(CALLER, grantedRole, INVOKE_ANYTHING);
        createRole(CALLER, otherRole, INVOKE_ANYTHING);
        addPermission(OWNER, functionArn, null,
                Map.of("Principal", "arn:aws:iam::" + CALLER + ":role/" + grantedRole));

        invoke(assumeRole(CALLER, grantedRole), functionArn).statusCode(200);
        invoke(assumeRole(CALLER, otherRole), functionArn).statusCode(403);
    }

    @Test
    void anAliasGrantCoversThatAliasOnly() {
        String name = "aliased-" + suffix();
        String functionArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        addPermission(OWNER, functionArn, "live", Map.of("Principal", CALLER));
        String caller = createUser(CALLER, "invoker-" + suffix(), INVOKE_ANYTHING);

        invoke(caller, functionArn + ":live").statusCode(200);
        invoke(caller, functionArn).statusCode(403);
        invoke(caller, functionArn + ":1").statusCode(403);
        // A Qualifier names the alias as the name does: AWS allows Qualifier=live under an alias grant (#11687, and
        // AWS's suite check check_invoke_unqualified_under_an_alias_only_resource_policy_denied). Measured in one
        // account; across accounts unmeasured, AWS's refusals naming function:<name>:<qualifier> either way.
        invoke(caller, functionArn, "live").statusCode(200);
    }

    @Test
    void aPublicFunctionUrlGrantDoesNotAdmitADirectInvoke() {
        String functionArn = createFunction(OWNER, "url-only-" + suffix());
        addPermission(OWNER, functionArn, null, Map.of("Principal", "*", "InvokedViaFunctionUrl", true));
        String caller = createUser(CALLER, "invoker-" + suffix(), INVOKE_ANYTHING);

        invoke(caller, functionArn).statusCode(403);
    }

    @Test
    void aDenyOnTheFunctionArnAppliesToAnInvokeByArn() {
        String name = "guarded-" + suffix();
        String functionArn = createFunction(OWNER, name);
        String user = createUser(OWNER, "denied-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(functionArn));

        invoke(user, name).statusCode(403);
        invoke(user, functionArn).statusCode(403);
        invoke(user, OWNER + ":function:" + name).statusCode(403);
        invoke(user, "function:" + name).statusCode(403);
        // An ARN of another partition: the invoke reaches this function by its account and name, so its Deny applies.
        invoke(user, functionArn.replace("arn:aws:", "arn:aws-cn:")).statusCode(403);

        verify(executor, never()).invoke(argThat(isFunction(functionArn)), any(), any(), anyInt(), any(), any());
    }

    @Test
    void aSameAccountFunctionPolicyGrantsOnItsOwn() {
        String functionArn = createFunction(OWNER, "own-grant-" + suffix());
        String userName = "granted-" + suffix();
        String user = createUser(OWNER, userName, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""");
        addPermission(OWNER, functionArn, null, Map.of("Principal", "arn:aws:iam::" + OWNER + ":user/" + userName));

        invoke(user, functionArn).statusCode(200);
    }

    /**
     * An invoke is checked on the function, version or alias its {@code Qualifier} names, {@code $LATEST} included,
     * as one naming it in the function name is, so a grant on the function covers none of them. Measured on AWS in
     * one account (#11687): each is refused on {@code function:<name>:<qualifier>}.
     */
    @Test
    void aFunctionGrantDoesNotCoverAnInvokeNamingAQualifier() {
        String name = "plain-grant-" + suffix();
        String functionArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        String caller = grantedRoleSession(functionArn, null);

        invoke(caller, name).statusCode(200);
        for (String qualifier : List.of("$LATEST", "live", "1")) {
            refused(invoke(caller, name, qualifier), functionArn + ":" + qualifier);
        }
        refused(invoke(caller, name + ":$LATEST"), functionArn + ":$LATEST");
    }

    /**
     * A grant on an alias covers an invoke naming that alias by {@code Qualifier}, or by the function name and
     * {@code Qualifier} both, and not one naming {@code $LATEST}. Measured on AWS in one account (#11687, round 10 for
     * both).
     */
    @Test
    void anAliasGrantCoversAnInvokeNamingTheAliasByQualifier() {
        String name = "alias-grant-" + suffix();
        String functionArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        String caller = grantedRoleSession(functionArn, "live");

        invoke(caller, name, "live").statusCode(200);
        invoke(caller, name + ":live", "live").statusCode(200);
        invoke(caller, functionArn + ":live", "live").statusCode(200);
        refused(invoke(caller, name, "$LATEST"), functionArn + ":$LATEST");
        refused(invoke(caller, name + ":$LATEST"), functionArn + ":$LATEST");
    }

    /**
     * An explicit Deny on an alias refuses an invoke naming it by the function name, by {@code Qualifier} or by both,
     * on the alias, while one naming {@code $LATEST} or the version is allowed. Measured on AWS in one account
     * (#11687, round 10).
     */
    @Test
    void aDenyOnAnAliasRefusesAnInvokeNamingItEitherWay() {
        String name = "alias-deny-" + suffix();
        String functionArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        String role = "alias-denied-" + suffix();
        createRole(OWNER, role, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"%s:live"}]}""".formatted(functionArn));
        String caller = assumeRole(OWNER, role);

        invoke(caller, name).statusCode(200);
        deniedExplicitly(invoke(caller, name + ":live"), functionArn + ":live");
        deniedExplicitly(invoke(caller, name, "live"), functionArn + ":live");
        deniedExplicitly(invoke(caller, name + ":live", "live"), functionArn + ":live");
        invoke(caller, name, "$LATEST").statusCode(200);
        invoke(caller, name, "1").statusCode(200);
    }

    /**
     * An operation the Lambda guide lists among no action a function policy can grant another account acts on the
     * caller's own function of the name an ARN gives, whatever account it names, so it is authorized against that
     * function: a grant from the account the ARN names does not get past a Deny on the function the call changes.
     */
    @Test
    void aManagementCallNamingAnotherAccountsArnIsCheckedAgainstTheFunctionItChanges() {
        String name = "managed-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        String ownArn = createFunction(CALLER, name);
        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER,
                "Action", "lambda:UpdateFunctionConfiguration"));
        String user = createUser(CALLER, "updater-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:*","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:UpdateFunctionConfiguration","Resource":"%s"}]}"""
                .formatted(ownArn));

        lambda(user).body("{\"Description\":\"changed\"}")
                .put("/2015-03-31/functions/{name}/configuration", foreignArn).then().statusCode(403);

        for (String account : List.of(CALLER, OWNER)) {
            lambda(account).get("/2015-03-31/functions/{name}/configuration", name)
                    .then().statusCode(200).body("Description", not(equalTo("changed")));
        }
    }

    /**
     * {@code GetFunction} reads a function named by a qualified ARN in the account the ARN names, so
     * that account's function policy has to allow the caller, as for an invoke.
     */
    @Test
    void aQualifiedReadOfAnotherAccountsFunctionNeedsItsGrant() {
        String name = "read-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        String user = createUser(CALLER, "reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:GetFunction","Resource":"*"}]}""");

        lambda(user).get("/2015-03-31/functions/{name}", foreignArn + ":live").then().statusCode(403);
        lambda(user).queryParam("Qualifier", "live").get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(403);

        // An alias in the function's name is part of the function checked, so a grant on the function does not
        // cover it, and one on the alias does; a Qualifier names nothing for GetFunction, which the Service
        // Reference gives the function alone, so the grant on the function covers that read.
        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER, "Action", "lambda:GetFunction"));
        lambda(user).get("/2015-03-31/functions/{name}", foreignArn + ":live").then().statusCode(403);
        lambda(user).queryParam("Qualifier", "live").get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Configuration.FunctionArn", startsWith(foreignArn));
        addPermission(OWNER, foreignArn, "live", Map.of("Principal", CALLER, "Action", "lambda:GetFunction"));
        lambda(user).get("/2015-03-31/functions/{name}", foreignArn + ":live")
                .then().statusCode(200).body("Configuration.FunctionArn", startsWith(foreignArn));
    }

    /**
     * {@code GetFunction} of another account's function, named by its ARN, reads that function, never the caller's
     * function of that name, and is checked on that function alone, which its policy decides beside the caller's:
     * "you could grant access to lambda:GetFunction to let them download your function code". A caller allowed only
     * the other account's function reads it.
     */
    @Test
    void anUnqualifiedReadOfAnotherAccountsFunctionReadsThatFunction() {
        String name = "shared-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        String ownArn = createFunction(CALLER, name);
        String user = createUser(CALLER, "reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:GetFunction","Resource":"*"}]}""");
        String foreignOnly = createUser(CALLER, "reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:GetFunction","Resource":"%s"}]}""".formatted(foreignArn));

        lambda(user).get("/2015-03-31/functions/{name}", foreignArn).then().statusCode(403);
        lambda(user).get("/2015-03-31/functions/{name}", name)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(ownArn));

        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER, "Action", "lambda:GetFunction"));
        lambda(user).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(foreignArn));
        lambda(user).get("/2015-03-31/functions/{name}", OWNER + ":function:" + name)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(foreignArn));
        lambda(user).get("/2015-03-31/functions/{name}", name)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(ownArn));
        lambda(foreignOnly).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(foreignArn));
    }

    /**
     * The Tags a {@code GetFunction} of another account's function carries are given only to a caller
     * {@code lambda:ListTags} allows on that same function, its own policy deciding as for the read: a grant on the
     * caller's function of that name gives none.
     */
    @Test
    void aReadOfAnotherAccountsFunctionCarriesItsTagsOnlyWhereListTagsIsAllowedOnThatFunction() {
        String name = "tagged-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        String ownArn = createFunction(CALLER, name);
        lambda(OWNER).body("{\"Tags\":{\"team\":\"blue\"}}").post("/2017-03-31/tags/{arn}", foreignArn)
                .then().statusCode(204);
        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER, "Action", "lambda:GetFunction"));
        String ownTags = createUser(CALLER, "reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:GetFunction","Resource":"%s"},
                  {"Effect":"Allow","Action":"lambda:ListTags","Resource":"%s"}]}""".formatted(foreignArn, ownArn));
        String foreignTags = createUser(CALLER, "reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":["lambda:GetFunction","lambda:ListTags"],"Resource":"%s"}]}"""
                .formatted(foreignArn));

        lambda(ownTags).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Configuration.FunctionArn", equalTo(foreignArn)).body("Tags", nullValue());
        // Allowed by the caller's own policy, but not yet by the function's.
        lambda(foreignTags).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Tags", nullValue());
        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER, "Action", "lambda:ListTags"));
        lambda(foreignTags).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Tags.team", equalTo("blue"));
        lambda(ownTags).get("/2015-03-31/functions/{name}", foreignArn)
                .then().statusCode(200).body("Tags", nullValue());
    }

    /**
     * {@code ListAliases} given another account's function ARN lists that function's aliases, so that account's
     * function policy has to allow the caller, as the Lambda guide grants: "you could grant access to
     * {@code lambda:ListAliases} to let an account get a list of aliases".
     */
    @Test
    void aListOfAnotherAccountsAliasesIsThatFunctionsAndNeedsItsGrant() {
        String name = "aliased-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "theirs");
        createFunction(CALLER, name);
        publishVersionAndAlias(CALLER, name, "mine");
        String user = createUser(CALLER, "lister-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:ListAliases","Resource":"*"}]}""");

        lambda(user).get("/2015-03-31/functions/{name}/aliases", foreignArn).then().statusCode(403);

        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER, "Action", "lambda:ListAliases"));
        lambda(user).get("/2015-03-31/functions/{name}/aliases", foreignArn)
                .then().statusCode(200).body("Aliases.AliasArn", contains(foreignArn + ":theirs"));
        lambda(user).get("/2015-03-31/functions/{name}/aliases", name)
                .then().statusCode(200).body("Aliases.Name", contains("mine"));
    }

    @Test
    void unpublishedCapacityValidationPrecedesMissingFunctionLookupAfterIamAuthorization() {
        String name = "absent-capacity-" + suffix();
        String user = createUser(OWNER, "capacity-admin-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:*","Resource":"*"}]}""");
        String path = "/2019-09-30/functions/{name}/provisioned-concurrency";
        lambda(user).queryParam("Qualifier", "$LATEST").body("{\"ProvisionedConcurrentExecutions\":1}")
                .put(path, name).then().statusCode(400)
                .body("__type", equalTo("InvalidParameterValueException"))
                .body("message", equalTo(
                        "Provisioned Concurrency Configs cannot be applied to unpublished function versions."));
        String message = "The function resource provided must be an alias or a published version.";
        lambda(user).queryParam("Qualifier", "$LATEST").get(path, name).then().statusCode(400)
                .body("message", equalTo(message));
        lambda(user).queryParam("Qualifier", "$LATEST").delete(path, name).then().statusCode(400)
                .body("message", equalTo(message));
        lambda(user).queryParam("Qualifier", "1").get(path, name).then().statusCode(404)
                .body("__type", equalTo("ResourceNotFoundException"));

        String denied = createUser(OWNER, "capacity-denied-" + suffix(), INVOKE_ANYTHING);
        lambda(denied).queryParam("Qualifier", "$LATEST").get(path, name).then().statusCode(403)
                .body("__type", equalTo("AccessDeniedException"));
    }

    @Test
    void provisionedConcurrencyRequiresTheOwnersQualifiedGrant() {
        String name = "capacity-" + suffix();
        String arn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        String user = createUser(CALLER, "capacity-reader-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:*","Resource":"*"}]}""");
        String path = "/2019-09-30/functions/{name}/provisioned-concurrency";
        lambda(user).queryParam("Qualifier", "1").get(path, arn).then().statusCode(403);
        addPermission(OWNER, arn, "1", Map.of("Principal", CALLER,
                "Action", "lambda:GetProvisionedConcurrencyConfig"));
        lambda(user).queryParam("Qualifier", "1").get(path, arn).then().statusCode(404)
                .body("__type", equalTo("ProvisionedConcurrencyConfigNotFoundException"));
        lambda(user).queryParam("Qualifier", "live").get(path, arn).then().statusCode(403);
        lambda(user).queryParam("Qualifier", "1").delete(path, arn).then().statusCode(403);
        lambda(user).queryParam("Qualifier", "1").body("{\"ProvisionedConcurrentExecutions\":1}")
                .put(path, arn).then().statusCode(403);
        lambda(OWNER).queryParam("Qualifier", "1").get(path, name).then().statusCode(404);
    }

    @Test
    void provisionedConcurrencyGrantDoesNotReplaceTheCallersIdentityPolicy() {
        String name = "capacity-deny-" + suffix();
        String arn = createFunction(OWNER, name);
        publishVersionAndAlias(OWNER, name, "live");
        addPermission(OWNER, arn, "1", Map.of("Principal", CALLER,
                "Action", "lambda:GetProvisionedConcurrencyConfig"));
        String user = createUser(CALLER, "capacity-denied-" + suffix(), """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""");
        lambda(user).queryParam("Qualifier", "1")
                .get("/2019-09-30/functions/{name}/provisioned-concurrency", arn).then().statusCode(403);
    }

    @Test
    void rotateSecretIsRefusedForAnotherAccountsFunctionThatGrantsNothing() {
        String name = "rotator-" + suffix();
        String foreignArn = createFunction(OWNER, name);
        createFunction(CALLER, name);
        String caller = createUser(CALLER, "rotator-user-" + suffix(), ROTATE_AND_INVOKE);
        String secretName = createSecret(caller, "foreign-" + suffix());

        secretsManager(caller, "RotateSecret",
                "{\"SecretId\":\"" + secretName + "\",\"RotationLambdaARN\":\"" + foreignArn + "\"}")
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));

        verify(executor, never()).invoke(argThat(isFunction(foreignArn)), any(), any(), anyInt(), any(), any());
    }

    @Test
    void rotateSecretRunsAnotherAccountsFunctionThatGrantsTheCaller() {
        String foreignArn = createFunction(OWNER, "rotator-" + suffix());
        addPermission(OWNER, foreignArn, null, Map.of("Principal", CALLER));
        String caller = createUser(CALLER, "rotator-user-" + suffix(), ROTATE_AND_INVOKE);
        String secretName = createSecret(caller, "granted-" + suffix());

        secretsManager(caller, "RotateSecret",
                "{\"SecretId\":\"" + secretName + "\",\"RotationLambdaARN\":\"" + foreignArn + "\"}")
                .statusCode(200);

        verify(executor, timeout(5000).atLeastOnce())
                .invoke(argThat(isFunction(foreignArn)), any(), any(), anyInt(), any(), any());
        awaitRotationFinished(caller, secretName);
    }

    @Test
    void rotateSecretRefusesAnAliasTheFunctionDoesNotHave() {
        String functionArn = createFunction(OWNER, "rotator-" + suffix());
        String user = createUser(OWNER, "rotator-user-" + suffix(), ROTATE_AND_INVOKE);
        String secretName = createSecret(user, "no-alias-" + suffix());

        secretsManager(user, "RotateSecret",
                "{\"SecretId\":\"" + secretName + "\",\"RotationLambdaARN\":\"" + functionArn + ":nosuchalias\"}")
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"));

        verify(executor, never()).invoke(any(), any(), any(), anyInt(), any(), any());
    }

    private static String suffix() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

    private static ArgumentMatcher<LambdaFunction> isFunction(String functionArn) {
        return fn -> fn != null && functionArn.equals(fn.getFunctionArn());
    }

    /**
     * A session of a role in the function's account whose own policy allows no Lambda action, granted by the function
     * policy on the function or the {@code qualifier}, so that grant alone decides.
     */
    private String grantedRoleSession(String functionArn, String qualifier) {
        String role = "granted-" + suffix();
        createRole(OWNER, role, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:ListAllMyBuckets","Resource":"*"}]}""");
        addPermission(OWNER, functionArn, qualifier, Map.of("Principal", "arn:aws:iam::" + OWNER + ":role/" + role));
        return assumeRole(OWNER, role);
    }

    /** AWS's refusal, naming the resource the invoke was checked on. */
    private static void refused(ValidatableResponse response, String resource) {
        response.statusCode(403)
                .body("__type", equalTo("AccessDeniedException"))
                .body("message", containsString("on resource: " + resource + " "));
    }

    /** AWS's refusal under an explicit Deny, naming the resource the invoke was checked on. */
    private static void deniedExplicitly(ValidatableResponse response, String resource) {
        refused(response, resource);
        response.body("message", containsString("with an explicit deny in an identity-based policy"));
    }

    private String createFunction(String account, String name) {
        return LambdaRestFixtures.createFunction(cleanup, account, name);
    }

    private static ValidatableResponse invoke(String accessKeyId, String functionName) {
        return invoke(accessKeyId, functionName, null);
    }

    private static ValidatableResponse invoke(String accessKeyId, String functionName, String qualifier) {
        RequestSpecification spec = given()
                .header("Authorization", authorization(accessKeyId, "lambda"))
                .contentType("application/json")
                .body("{}");
        if (qualifier != null) {
            spec.queryParam("Qualifier", qualifier);
        }
        return spec.when().post("/2015-03-31/functions/{name}/invocations", functionName).then();
    }

    private String createSecret(String accessKeyId, String secretName) {
        secretsManager(accessKeyId, "CreateSecret",
                "{\"Name\":\"" + secretName + "\",\"SecretString\":\"v1\"}").statusCode(200);
        cleanup.register(() -> secretsManager(accessKeyId, "DeleteSecret",
                "{\"SecretId\":\"" + secretName + "\",\"ForceDeleteWithoutRecovery\":true}").statusCode(200));
        return secretName;
    }

    private static ValidatableResponse secretsManager(String accessKeyId, String operation, String body) {
        return given()
                .header("Authorization", authorization(accessKeyId, "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager." + operation)
                .contentType(SM_CONTENT_TYPE)
                .body(body)
        .when()
                .post("/")
        .then();
    }

    /**
     * Lets the rotation finish before cleanup deletes the secret, which it would otherwise go on
     * trying to update.
     */
    private static void awaitRotationFinished(String accessKeyId, String secretName) {
        await().atMost(Duration.ofSeconds(5)).until(() -> secretsManager(accessKeyId, "DescribeSecret",
                "{\"SecretId\":\"" + secretName + "\"}").statusCode(200).extract().path("LastRotatedDate") != null);
    }

    private String createUser(String account, String userName, String policyDocument) {
        iam(account, "CreateUser", Map.of("UserName", userName)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteUser", Map.of("UserName", userName)).statusCode(200));
        iam(account, "PutUserPolicy", Map.of(
                "UserName", userName,
                "PolicyName", "inline",
                "PolicyDocument", policyDocument)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteUserPolicy",
                Map.of("UserName", userName, "PolicyName", "inline")).statusCode(200));
        String accessKeyId = iam(account, "CreateAccessKey", Map.of("UserName", userName))
                .statusCode(200)
                .extract().path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
        cleanup.register(() -> iam(account, "DeleteAccessKey",
                Map.of("UserName", userName, "AccessKeyId", accessKeyId)).statusCode(200));
        return accessKeyId;
    }

    private void createRole(String account, String roleName, String policyDocument) {
        iam(account, "CreateRole", Map.of(
                "RoleName", roleName,
                "AssumeRolePolicyDocument", """
                        {"Version":"2012-10-17","Statement":[
                          {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"sts:AssumeRole"}]}"""
                        .formatted(account))).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteRole", Map.of("RoleName", roleName)).statusCode(200));
        iam(account, "PutRolePolicy", Map.of(
                "RoleName", roleName,
                "PolicyName", "inline",
                "PolicyDocument", policyDocument)).statusCode(200);
        cleanup.register(() -> iam(account, "DeleteRolePolicy",
                Map.of("RoleName", roleName, "PolicyName", "inline")).statusCode(200));
    }

    private static String assumeRole(String account, String roleName) {
        return given()
                .header("Authorization", authorization(account, "sts"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "AssumeRole")
                .formParam("Version", "2011-06-15")
                .formParam("RoleArn", "arn:aws:iam::" + account + ":role/" + roleName)
                .formParam("RoleSessionName", "s1b")
        .when()
                .post("/")
        .then()
                .statusCode(200)
                .extract().path("AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId");
    }

    private static ValidatableResponse iam(String account, String action, Map<String, String> params) {
        RequestSpecification spec = given()
                .header("Authorization", authorization(account, "iam"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
        params.forEach(spec::formParam);
        return spec.when().post("/").then();
    }

    private static String authorization(String accessKeyId, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20261011/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}

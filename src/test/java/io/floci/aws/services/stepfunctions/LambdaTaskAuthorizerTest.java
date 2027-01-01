package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.ScpProvider;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.LambdaResourcePolicyProvider;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LambdaTaskAuthorizerTest {

    private static final String SFN_ACCOUNT = "111122223333";
    private static final String FUNCTION_ACCOUNT = "444455556666";
    private static final String ROLE = "arn:aws:iam::" + SFN_ACCOUNT + ":role/service-role/sfn-exec";
    private static final String ROLE_ID = "AROAEXAMPLESFNEXEC";
    /** The role's session as the Step Functions Developer Guide writes it in an access denied message. */
    private static final String SESSION = "arn:aws:sts::" + SFN_ACCOUNT + ":assumed-role/sfn-exec";
    private static final String FUNCTION = "arn:aws:lambda:us-east-1:" + FUNCTION_ACCOUNT + ":function:worker";
    private static final String ALIAS = FUNCTION + ":live";
    private static final String OWN_FUNCTION = "arn:aws:lambda:us-east-1:" + SFN_ACCOUNT + ":function:worker";
    private static final String INVOKE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"lambda:InvokeFunction","Resource":"*"}]}""";
    private static final String READ_OBJECTS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""";
    /** A role a task's Credentials name, in the function's account as the cross-account tutorial sets it up. */
    private static final String TASK_ROLE = "arn:aws:iam::" + FUNCTION_ACCOUNT + ":role/LambdaRole";
    private static final String OWN_TASK_ROLE = "arn:aws:iam::" + SFN_ACCOUNT + ":role/LambdaRole";
    private static final String STATE_MACHINE = "arn:aws:states:us-east-1:" + SFN_ACCOUNT + ":stateMachine:orders";
    private static final String ASSUME_ANY_ROLE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"sts:AssumeRole","Resource":"*"}]}""";

    private static final String BUCKET = "arn:aws:s3:::orders";
    private static final String PUT_OBJECTS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"s3:PutObject","Resource":"*"}]}""";
    private static final String STATES_DESCRIBE_ANYTHING = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"states:DescribeRegions","Resource":"*"}]}""";
    private static final String CHILD = "arn:aws:states:us-east-1:" + SFN_ACCOUNT + ":execution:child:run-1";
    private static final String STOP_EXECUTIONS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":"states:StopExecution","Resource":"*"}]}""";
    private static final String STATES_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
              "Principal":{"Service":"states.amazonaws.com"}}]}""";

    private IamService iamService;
    private LambdaResourcePolicyProvider functionPolicies;
    private ResourcePolicyProvider bucketPolicies;
    private Instance<ScpProvider> scpProvider;
    private Instance<ResourcePolicyProvider> providers;
    private LambdaTaskAuthorizer authorizer;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        iamService = mock(IamService.class);
        // IAM decides a role's trust by the document the role holds, as it does keeping no principal's id.
        when(iamService.decidedTrustPolicy(any()))
                .thenAnswer(call -> call.<IamRole>getArgument(0).getAssumeRolePolicyDocument());
        functionPolicies = mock(LambdaResourcePolicyProvider.class);
        scpProvider = mock(Instance.class);
        when(functionPolicies.getResourcePolicies(eq("lambda"), anyString()))
                .thenReturn(List.of(new ResourcePolicy(null, FUNCTION_ACCOUNT)));
        when(functionPolicies.getResourcePolicies("lambda", OWN_FUNCTION))
                .thenReturn(List.of(new ResourcePolicy(null, SFN_ACCOUNT)));
        when(functionPolicies.getResourcePolicies(anyString(), anyString(), anyString())).thenCallRealMethod();
        when(functionPolicies.resolveResourceArn(anyString(), anyString())).thenCallRealMethod();
        bucketPolicies = mock(ResourcePolicyProvider.class);
        when(bucketPolicies.getResourcePolicies(anyString(), anyString(), anyString())).thenReturn(List.of());
        when(bucketPolicies.resolveResourceArn(anyString(), anyString())).thenCallRealMethod();
        providers = mock(Instance.class);
        when(providers.iterator()).thenAnswer(call -> List.of(functionPolicies, bucketPolicies).iterator());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(
                iamService, evaluator, providers, scpProvider, new ResourceArnBuilder(),
                mock(IamConditionContextResolver.class));
        authorizer = new LambdaTaskAuthorizer(iamService, evaluator, new AssumeRolePolicyEvaluator(mapper, evaluator),
                providers, access);
    }

    @Test
    void aFunctionPolicyGrantingTheRoleLetsTheRoleInvoke() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aGrantToTheRolesAccountCoversTheRole() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"arn:aws:iam::" + SFN_ACCOUNT + ":root\"}", FUNCTION));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aFunctionWhosePolicyGrantsNothingRefusesTheRole() {
        roleWithPolicies(INVOKE_ANYTHING);

        assertEquals(denied(FUNCTION, "because no resource-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aGrantFromTheFunctionIsNotEnoughWithoutTheRolesOwnPermission() {
        roleWithPolicies(READ_OBJECTS);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "because no identity-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aGrantToTheRolesAccountIsTheFunctionsHalfOnlySoTheRoleNeedsItsOwnPermission() {
        roleWithPolicies(READ_OBJECTS);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"arn:aws:iam::" + SFN_ACCOUNT + ":root\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "because no identity-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aDenyInTheRolesPolicyRefusesAGrantedFunction() {
        roleWithPolicies(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"%s"}]}""".formatted(FUNCTION));
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "with an explicit deny in an identity-based policy"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aDenyInTheFunctionPolicyRefusesTheRole() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%1$s"},"Action":"lambda:InvokeFunction","Resource":"%2$s"},
                  {"Effect":"Deny","Principal":{"AWS":"%1$s"},"Action":"lambda:InvokeFunction","Resource":"%2$s"}]}"""
                .formatted(ROLE, FUNCTION));

        assertEquals(denied(FUNCTION, "with an explicit deny in a resource-based policy"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aGrantOnTheFunctionDoesNotCoverACallToItsAlias() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(ALIAS, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(ALIAS, "because no resource-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, ALIAS));

        functionPolicy(ALIAS, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", ALIAS));
        assertEquals(Optional.empty(), authorizer.refusal(ROLE, ALIAS));
    }

    @Test
    void aGrantConditionedOnThePrincipalArnMatchesTheRole() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"lambda:InvokeFunction",
                  "Resource":"%s","Condition":{"ArnLike":{"aws:PrincipalArn":"arn:aws:iam::*:role/service-role/*"}}}]}"""
                .formatted(SFN_ACCOUNT, FUNCTION));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void inTheRolesOwnAccountTheRolesPermissionIsEnough() {
        roleWithPolicies(INVOKE_ANYTHING);

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, OWN_FUNCTION));
    }

    @Test
    void inTheRolesOwnAccountTheFunctionsGrantIsEnough() {
        roleWithPolicies(READ_OBJECTS);
        functionPolicy(OWN_FUNCTION, SFN_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", OWN_FUNCTION));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, OWN_FUNCTION));
    }

    @Test
    void inTheRolesOwnAccountARoleWithoutPermissionAndNoGrantIsRefused() {
        roleWithPolicies(READ_OBJECTS);

        assertEquals(denied(OWN_FUNCTION, "because no identity-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, OWN_FUNCTION));
    }

    @Test
    void aRoleThatDoesNotExistIsRefused() {
        when(iamService.findRole(SFN_ACCOUNT, "sfn-exec")).thenReturn(Optional.empty());
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "because no identity-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aRoleArnWithAnotherPathIsNotTheRoleAGrantNames() {
        roleWithPolicies(INVOKE_ANYTHING);
        String otherPath = "arn:aws:iam::" + SFN_ACCOUNT + ":role/other/sfn-exec";
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + otherPath + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "because no identity-based policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(otherPath, FUNCTION));
    }

    @Test
    void aRoleArnInAnotherPartitionNamesTheSameRole() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(Optional.empty(),
                authorizer.refusal("arn:aws-cn:iam::" + SFN_ACCOUNT + ":role/service-role/sfn-exec", FUNCTION));
    }

    @Test
    void aServiceControlPolicyDenyingTheCallRefusesIt() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));
        scps("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*"}]}""");

        assertEquals(denied(FUNCTION, "with an explicit deny in a service control policy"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aServiceControlPolicyThatDoesNotAllowTheCallRefusesIt() {
        roleWithPolicies(INVOKE_ANYTHING);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));
        scps("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""");

        assertEquals(denied(FUNCTION, "because no service control policy allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aPermissionsBoundaryThatDoesNotAllowTheCallRefusesIt() {
        roleWithBoundary(INVOKE_ANYTHING, READ_OBJECTS);
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "because no permissions boundary allows the lambda:InvokeFunction action"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aPermissionsBoundaryDenyingTheCallRefusesIt() {
        roleWithBoundary(INVOKE_ANYTHING, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"lambda:InvokeFunction","Resource":"*"}]}""");
        functionPolicy(FUNCTION, FUNCTION_ACCOUNT, grant("{\"AWS\":\"" + ROLE + "\"}", FUNCTION));

        assertEquals(denied(FUNCTION, "with an explicit deny in a permissions boundary"),
                authorizer.refusal(ROLE, FUNCTION));
    }

    @Test
    void aRoleInAnotherAccountTrustingTheExecutionRoleCanBeAssumed() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aRoleInAnotherAccountNeedsTheExecutionRolesOwnPermissionToo() {
        roleWithPolicies(READ_OBJECTS);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(assumeDenied(TASK_ROLE, "because no identity-based policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aRoleWhoseTrustPolicyDoesNotNameTheExecutionRoleCannotBeAssumed() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"arn:aws:iam::" + SFN_ACCOUNT + ":role/someone-else\"}"));

        assertEquals(assumeDenied(TASK_ROLE, "because no role trust policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aDenyInTheTrustPolicyRefusesTheExecutionRole() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"AWS":"%1$s"},"Action":"sts:AssumeRole"},
                  {"Effect":"Deny","Principal":{"AWS":"%1$s"},"Action":"sts:AssumeRole"}]}""".formatted(ROLE));

        assertEquals(assumeDenied(TASK_ROLE, "with an explicit deny in the role trust policy"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void inItsOwnAccountATrustPolicyNamingTheExecutionRoleIsEnough() {
        roleWithPolicies(READ_OBJECTS);
        taskRole(OWN_TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, OWN_TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void inItsOwnAccountARoleWhoseTrustPolicyDoesNotNameTheExecutionRoleCannotBeAssumed() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(OWN_TASK_ROLE, trust("{\"Service\":\"states.amazonaws.com\"}"));

        assertEquals(assumeDenied(OWN_TASK_ROLE, "because no role trust policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, OWN_TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void inItsOwnAccountATrustPolicyNamingTheAccountDelegatesToTheExecutionRolesPolicies() {
        roleWithPolicies(READ_OBJECTS);
        taskRole(OWN_TASK_ROLE, trust("{\"AWS\":\"arn:aws:iam::" + SFN_ACCOUNT + ":root\"}"));

        assertEquals(assumeDenied(OWN_TASK_ROLE, "because no identity-based policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, OWN_TASK_ROLE, STATE_MACHINE));

        roleWithPolicies(ASSUME_ANY_ROLE);
        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, OWN_TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void theTrustPolicyCanRequireTheStateMachineAsTheExternalId() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                  "Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}]}""".formatted(ROLE, STATE_MACHINE));

        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
        assertEquals(assumeDenied(TASK_ROLE, "because no role trust policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE.replace(":orders", ":other")));
    }

    @Test
    void theTrustPolicyCanRequireAnAssumedRoleCaller() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                  "Condition":{"StringEquals":{"aws:PrincipalType":"AssumedRole"}}}]}""".formatted(ROLE));

        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void theTrustPolicyMatchesTheSessionByItsRolesId() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                  "Condition":{"StringLike":{"aws:userid":"%s:*"}}}]}""".formatted(ROLE, ROLE_ID));

        // The session's aws:userid is role-id:session-name, the same one a call the execution role
        // makes on a resource carries.
        assertEquals(Optional.empty(), authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aDenyInTheRolesPolicyMatchesTheSessionsKeysToo() {
        roleWithPolicies(ASSUME_ANY_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Deny","Action":"sts:AssumeRole","Resource":"*",
                  "Condition":{"StringLike":{"aws:userid":"%s:*"}}}]}""".formatted(ROLE_ID));
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(ROLE));

        // The role's own policies read the same request context as the trust policy, session keys included.
        assertEquals(assumeDenied(TASK_ROLE, "with an explicit deny in an identity-based policy"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void theTrustPolicyCannotMatchAnotherRolesSessions() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole",
                  "Condition":{"StringLike":{"aws:userid":"AROAOTHERROLE:*"}}}]}""".formatted(ROLE));

        assertEquals(assumeDenied(TASK_ROLE, "because no role trust policy allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aRoleThatDoesNotExistCannotBeAssumedAndNoPolicyIsNamed() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        when(iamService.findRole(FUNCTION_ACCOUNT, "LambdaRole")).thenReturn(Optional.empty());

        assertEquals(Optional.of("User: " + SESSION + " is not authorized to perform: sts:AssumeRole on resource: "
                + TASK_ROLE), authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aServiceControlPolicyDenyingAssumeRoleRefusesIt() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));
        scps("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"*","Resource":"*"},
                  {"Effect":"Deny","Action":"sts:AssumeRole","Resource":"*"}]}""");

        assertEquals(assumeDenied(TASK_ROLE, "with an explicit deny in a service control policy"),
                authorizer.assumeRefusal(ROLE, TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aPermissionsBoundaryLimitsATrustPolicyNamingTheExecutionRole() {
        roleWithBoundary(ASSUME_ANY_ROLE, READ_OBJECTS);
        taskRole(OWN_TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(assumeDenied(OWN_TASK_ROLE, "because no permissions boundary allows the sts:AssumeRole action"),
                authorizer.assumeRefusal(ROLE, OWN_TASK_ROLE, STATE_MACHINE));
    }

    @Test
    void aPermissionOnAnyResourceNeedsAPolicyOnAnyResource() {
        roleWithPolicies(STATES_DESCRIBE_ANYTHING);
        executionRole(STATES_TRUST);

        authorizer.authorize(machine(), null, "Ec2.AccessDeniedException", List.of(new Permission("states:DescribeRegions", "*")));
    }

    @Test
    void aPolicyOnOneResourceDoesNotCoverAPermissionOnAnyResource() {
        roleWithPolicies("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"states:DescribeRegions","Resource":"%s"}]}""".formatted(BUCKET));
        executionRole(STATES_TRUST);

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, "Ec2.AccessDeniedException",
                        List.of(new Permission("states:DescribeRegions", "*"))));

        assertEquals("Ec2.AccessDeniedException", refused.error);
        assertEquals("User: " + SESSION + " is not authorized to perform: states:DescribeRegions on resource: * "
                + "because no identity-based policy allows the states:DescribeRegions action", refused.cause);
    }

    /** The ARN the policies see is the one the resource's provider resolves, as a direct request's is. */
    @Test
    void aPermissionIsEvaluatedOnTheArnItsProviderResolves() {
        String moved = "arn:aws-cn:s3:::orders";
        when(bucketPolicies.resolveResourceArn("s3", BUCKET)).thenReturn(moved);
        roleWithPolicies("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"s3:PutObject","Resource":"%s"}]}""".formatted(BUCKET));
        executionRole(STATES_TRUST);

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, "S3.AccessDeniedException", List.of(new Permission("s3:PutObject", BUCKET))));

        assertEquals("S3.AccessDeniedException", refused.error);
        assertTrue(refused.cause.contains(moved), refused.cause);
    }

    /** An S3 ARN has no account segment: with no owner known, it is not another account's resource. */
    @Test
    void anS3ArnWithNoAccountIsNotCrossAccount() {
        roleWithPolicies(PUT_OBJECTS);

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, "s3:PutObject", BUCKET));
    }

    @Test
    void anS3BucketOfAnotherAccountIsCrossAccount() {
        roleWithPolicies(PUT_OBJECTS);
        when(bucketPolicies.getResourcePolicies("s3", "s3:PutObject", BUCKET))
                .thenReturn(List.of(new ResourcePolicy(null, FUNCTION_ACCOUNT)));

        assertEquals(Optional.of("User: " + SESSION + " is not authorized to perform: s3:PutObject on resource: " + BUCKET
                + " because no resource-based policy allows the s3:PutObject action"),
                authorizer.refusal(ROLE, "s3:PutObject", BUCKET));
    }

    @Test
    void aResourcePolicyOfAnyServiceCanGrantTheRole() {
        roleWithPolicies(READ_OBJECTS);
        when(bucketPolicies.getResourcePolicies("s3", "s3:PutObject", BUCKET))
                .thenReturn(List.of(new ResourcePolicy("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                          "Action":"s3:PutObject","Resource":"%s"}]}""".formatted(ROLE, BUCKET), SFN_ACCOUNT)));

        assertEquals(Optional.empty(), authorizer.refusal(ROLE, "s3:PutObject", BUCKET));
    }

    @Test
    void aResourcePolicyOfAnyServiceCanRefuseTheRole() {
        roleWithPolicies(PUT_OBJECTS);
        when(bucketPolicies.getResourcePolicies("s3", "s3:PutObject", BUCKET))
                .thenReturn(List.of(new ResourcePolicy("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*",
                          "Action":"s3:PutObject","Resource":"%s"}]}""".formatted(BUCKET), SFN_ACCOUNT)));

        assertEquals(Optional.of("User: " + SESSION + " is not authorized to perform: s3:PutObject on resource: " + BUCKET
                + " with an explicit deny in a resource-based policy"),
                authorizer.refusal(ROLE, "s3:PutObject", BUCKET));
    }

    @Test
    void aPermissionsConditionKeysReachThePolicy() {
        roleWithPolicies("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"states:InvokeHTTPEndpoint",
                  "Resource":"*","Condition":{"StringEquals":{"states:HTTPEndpoint":"https://example.test"}}}]}""");
        executionRole(STATES_TRUST);

        authorizer.authorize(machine(), null, "States.AccessDeniedException", List.of(new Permission("states:InvokeHTTPEndpoint", "*",
                Map.of("states:HTTPEndpoint", List.of("https://example.test")))));
        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, "States.AccessDeniedException", List.of(new Permission(
                        "states:InvokeHTTPEndpoint", "*", Map.of("states:HTTPEndpoint", List.of("https://other.test"))))));
        assertEquals("States.AccessDeniedException", refused.error);
    }

    /** An S3 ARN and {@code *} name no Region, and the task's call still goes to the state machine's. */
    @Test
    void theRequestedRegionIsTheStateMachinesWhateverTheResourceNames() {
        roleWithPolicies("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:PutObject","Resource":"*",
                  "Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}}]}""");
        executionRole(STATES_TRUST);

        authorizer.authorize(machine(), null, "S3.AccessDeniedException", List.of(new Permission("s3:PutObject", BUCKET)));
    }

    @Test
    void anExecutionRoleThatDoesNotExistRefusesTheTask() {
        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, "SQS.AccessDeniedException", List.of()));

        assertEquals("States.Permissions", refused.error);
        assertTrue(refused.cause.contains(ROLE), refused.cause);
    }

    @Test
    void anExecutionRoleThatDoesNotTrustStepFunctionsRefusesTheTaskWhateverItsPolicies() {
        roleWithPolicies(PUT_OBJECTS);
        executionRole(trust("{\"Service\":\"lambda.amazonaws.com\"}"));

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, "S3.AccessDeniedException", List.of(new Permission("s3:PutObject", BUCKET))));

        assertEquals("States.Permissions", refused.error);
        assertTrue(refused.cause.contains(ROLE), refused.cause);
    }

    @Test
    void everyPermissionIsDecidedAsTheRoleTheCredentialsName() {
        roleWithPolicies(ASSUME_ANY_ROLE);
        executionRole(STATES_TRUST);
        taskRole(OWN_TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));
        when(iamService.resolvePrincipalContext(ROLE)).thenReturn(CallerContext.of(List.of(ASSUME_ANY_ROLE)));
        when(iamService.resolvePrincipalContext(OWN_TASK_ROLE)).thenReturn(CallerContext.of(List.of(PUT_OBJECTS)));

        authorizer.authorize(machine(), OWN_TASK_ROLE, "S3.AccessDeniedException", List.of(new Permission("s3:PutObject", BUCKET)));
        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), OWN_TASK_ROLE, "S3.AccessDeniedException", List.of(
                        new Permission("s3:PutObject", BUCKET), new Permission("s3:GetObject", BUCKET))));

        assertEquals("S3.AccessDeniedException", refused.error);
        assertTrue(refused.cause.contains("assumed-role/LambdaRole"), refused.cause);
        assertTrue(refused.cause.contains("s3:GetObject"), refused.cause);
    }

    @Test
    void aRoleTheExecutionRoleCannotAssumeFailsTheTaskInTheNestedForm() {
        roleWithPolicies(PUT_OBJECTS);
        executionRole(STATES_TRUST);
        taskRole(OWN_TASK_ROLE, trust("{\"Service\":\"lambda.amazonaws.com\"}"));

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), OWN_TASK_ROLE, "S3.AccessDeniedException", List.of()));

        assertEquals("States.TaskFailed", refused.error);
        assertEquals("The role " + ROLE + " is not authorized to assume the task state's role, " + OWN_TASK_ROLE + ".",
                refused.cause);
    }

    /**
     * A DynamoDB task's role also needs the request DynamoDB makes as it on the customer managed key of the table the
     * task reads, its {@code kms:Decrypt}: refused, the task fails with the integration's error, as DynamoDB refuses
     * the same request made directly. Permissions given no operation ask for nothing more.
     */
    @Test
    void aDynamoDbTaskNeedsTheRequestItsOperationMakesAsTheRoleOnItsTablesKey() {
        String table = TableKeyFixtures.TABLE;
        String key = TableKeyFixtures.KEY;
        String readTable = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"%s"}]}"""
                .formatted(table);
        roleWithPolicies(readTable);
        executionRole(STATES_TRUST);
        LambdaTaskAuthorizer held = authorizerOverTableKey();
        TaskPermissions read = TaskPermissions.accessDenied("DynamoDB.",
                List.of(new Permission("dynamodb:GetItem", table)));

        held.authorize(machine(), null, read);
        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> held.authorize(machine(), null, read.madeAs("dynamodb:GetItem")));

        assertEquals("DynamoDB.AccessDeniedException", refused.error);
        assertEquals("User: " + SESSION + " is not authorized to perform: kms:Decrypt on resource: " + key
                + " because no identity-based policy allows the kms:Decrypt action", refused.cause);
        roleWithPolicies(readTable, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}]}"""
                .formatted(key));
        executionRole(STATES_TRUST);
        held.authorize(machine(), null, read.madeAs("dynamodb:GetItem"));
    }

    /**
     * A DynamoDB task whose request has DynamoDB create a service-linked role the account has none of yet needs the
     * role's {@code iam:CreateServiceLinkedRole} on it, as the same request made directly does: refused before the task
     * runs, it fails with the integration's error.
     */
    @Test
    void aDynamoDbTaskNeedsTheServiceLinkedRoleItsRequestHasDynamoDbCreate() {
        String table = TableKeyFixtures.TABLE;
        IamAuthorizedActions.CreatedRole created =
                IamAuthorizedActions.createdRoles("dynamodb:UpdateContributorInsights").getFirst();
        String linkedRole = "arn:aws:iam::" + SFN_ACCOUNT + ":role/aws-service-role/" + created.principal() + "/"
                + created.role();
        when(iamService.serviceLinkedRoleArn(created.principal())).thenReturn(linkedRole);
        String updateTable = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:UpdateContributorInsights",
                  "Resource":"%s"}]}""".formatted(table);
        roleWithPolicies(updateTable);
        executionRole(STATES_TRUST);
        ObjectNode enable = JacksonConfig.jsonMapper().createObjectNode().put("TableName", table)
                .put("ContributorInsightsAction", "ENABLE");
        TaskPermissions update = TaskPermissions.accessDenied("DynamoDB.",
                List.of(new Permission("dynamodb:UpdateContributorInsights", table)))
                .madeAs("dynamodb:UpdateContributorInsights", enable);

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorize(machine(), null, update));

        assertEquals("DynamoDB.AccessDeniedException", refused.error);
        assertEquals("User: " + SESSION + " is not authorized to perform: iam:CreateServiceLinkedRole on resource: "
                + linkedRole + " because no identity-based policy allows the iam:CreateServiceLinkedRole action",
                refused.cause);
        roleWithPolicies(updateTable, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"iam:CreateServiceLinkedRole",
                  "Resource":"%s"}]}""".formatted(linkedRole));
        executionRole(STATES_TRUST);
        authorizer.authorize(machine(), null, update);
    }

    /** This test's authorizer, over a DynamoDB table under a customer managed key ({@link TableKeyFixtures}). */
    private LambdaTaskAuthorizer authorizerOverTableKey() {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(mapper);
        RoleResourceAccessAuthorizer access = new RoleResourceAccessAuthorizer(iamService, evaluator, providers,
                scpProvider, TableKeyFixtures.builder(TableKeyFixtures.tables(true), TableKeyFixtures.keys(true)),
                mock(IamConditionContextResolver.class));
        return new LambdaTaskAuthorizer(iamService, evaluator, new AssumeRolePolicyEvaluator(mapper, evaluator),
                providers, access);
    }

    private void executionRole(String trustPolicy) {
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setAssumeRolePolicyDocument(trustPolicy);
        when(iamService.findRole(SFN_ACCOUNT, "sfn-exec")).thenReturn(Optional.of(role));
    }

    /** A refusal fails with the error it is given, and the message says what was refused, on what. */
    @Test
    void aMapRefusalFailsWithTheErrorItIsGiven() {
        roleWithPolicies(READ_OBJECTS);
        executionRole(STATES_TRUST);

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorizeMap(machine(), "States.ResultWriterFailed",
                        List.of(new Permission("s3:PutObject", BUCKET))));

        assertEquals("States.ResultWriterFailed", refused.error);
        assertTrue(refused.cause.contains("s3:PutObject"), refused.cause);
        assertTrue(refused.cause.contains(BUCKET), refused.cause);
    }

    @Test
    void aMapAllowedEveryPermissionPasses() {
        roleWithPolicies(READ_OBJECTS);
        executionRole(STATES_TRUST);

        authorizer.authorizeMap(machine(), "States.ItemReaderFailed", List.of(new Permission("s3:GetObject", BUCKET)));
    }

    @Test
    void aMapsExecutionRoleHasToTrustStepFunctionsWhateverItAsksFor() {
        roleWithPolicies(READ_OBJECTS);
        executionRole(trust("{\"Service\":\"lambda.amazonaws.com\"}"));

        AslExecutor.FailStateException refused = assertThrows(AslExecutor.FailStateException.class,
                () -> authorizer.authorizeMap(machine(), "States.ItemReaderFailed", List.of()));

        assertEquals("States.Permissions", refused.error);
    }

    /** The call cancelling a .sync task's job is the task's role's to make, as the same call made directly is. */
    @Test
    void aCancelCallTheRoleMayMakeIsNotRefused() {
        roleWithPolicies(STOP_EXECUTIONS);

        assertEquals(Optional.empty(), authorizer.cancelRefusal(machine(), null,
                List.of(new Permission("states:StopExecution", CHILD))));
    }

    @Test
    void aCancelCallTheRoleMayNotMakeIsRefusedWithWhy() {
        roleWithPolicies(READ_OBJECTS);

        assertEquals(Optional.of("User: " + SESSION + " is not authorized to perform: states:StopExecution on resource: "
                        + CHILD + " because no identity-based policy allows the states:StopExecution action"),
                authorizer.cancelRefusal(machine(), null, List.of(new Permission("states:StopExecution", CHILD))));
    }

    /** A task's Credentials role makes the call, so the execution role has first to be able to assume it. */
    @Test
    void aCancelCallAsACredentialsRoleTheExecutionRoleCannotAssumeIsRefusedForThat() {
        roleWithPolicies(STOP_EXECUTIONS);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(assumeDenied(TASK_ROLE, "because no identity-based policy allows the sts:AssumeRole action"),
                authorizer.cancelRefusal(machine(), TASK_ROLE, List.of(new Permission("states:StopExecution", CHILD))));
    }

    @Test
    void aCancelCallAsAnAssumedCredentialsRoleIsDecidedOnItsPolicies() {
        roleWithPolicies(ASSUME_ANY_ROLE, STOP_EXECUTIONS);
        taskRole(OWN_TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(Optional.empty(), authorizer.cancelRefusal(machine(), OWN_TASK_ROLE,
                List.of(new Permission("states:StopExecution", CHILD))));
    }

    /** A Credentials role in another account stops a child of this one only where the resource's policy lets it. */
    @Test
    void aCancelCallAsACredentialsRoleOfAnotherAccountNeedsTheResourcesGrantToo() {
        roleWithPolicies(ASSUME_ANY_ROLE, STOP_EXECUTIONS);
        taskRole(TASK_ROLE, trust("{\"AWS\":\"" + ROLE + "\"}"));

        assertEquals(Optional.of("User: arn:aws:sts::" + FUNCTION_ACCOUNT + ":assumed-role/LambdaRole is not authorized "
                        + "to perform: states:StopExecution on resource: " + CHILD
                        + " because no resource-based policy allows the states:StopExecution action"),
                authorizer.cancelRefusal(machine(), TASK_ROLE, List.of(new Permission("states:StopExecution", CHILD))));
    }

    private static StateMachine machine() {
        StateMachine machine = new StateMachine();
        machine.setStateMachineArn(STATE_MACHINE);
        machine.setRoleArn(ROLE);
        return machine;
    }

    private static Optional<String> denied(String functionArn, String reason) {
        return Optional.of("User: " + SESSION + " is not authorized to perform: lambda:InvokeFunction on resource: "
                + functionArn + " " + reason);
    }

    private static Optional<String> assumeDenied(String roleArn, String reason) {
        return Optional.of("User: " + SESSION + " is not authorized to perform: sts:AssumeRole on resource: "
                + roleArn + " " + reason);
    }

    private void taskRole(String roleArn, String trustPolicy) {
        IamRole role = new IamRole();
        role.setArn(roleArn);
        role.setAssumeRolePolicyDocument(trustPolicy);
        when(iamService.findRole(roleArn.split(":")[4], "LambdaRole")).thenReturn(Optional.of(role));
    }

    private static String trust(String principal) {
        return """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":%s,"Action":"sts:AssumeRole"}]}""".formatted(principal);
    }

    private void roleWithPolicies(String... documents) {
        role(CallerContext.of(List.of(documents)));
    }

    private void roleWithBoundary(String policy, String boundary) {
        role(new CallerContext(List.of(policy), null, boundary));
    }

    private void role(CallerContext context) {
        IamRole role = new IamRole();
        role.setArn(ROLE);
        role.setRoleId(ROLE_ID);
        when(iamService.findRole(SFN_ACCOUNT, "sfn-exec")).thenReturn(Optional.of(role));
        when(iamService.resolvePrincipalContext(anyString())).thenReturn(context);
    }

    private void scps(String document) {
        ScpProvider provider = mock(ScpProvider.class);
        when(provider.effectiveScpLevels(SFN_ACCOUNT)).thenReturn(List.of(List.of(document)));
        when(scpProvider.isResolvable()).thenReturn(true);
        when(scpProvider.get()).thenReturn(provider);
        when(iamService.effectiveScpLevels(SFN_ACCOUNT)).thenReturn(List.of(List.of(document)));
    }

    private void functionPolicy(String functionArn, String owner, String document) {
        when(functionPolicies.getResourcePolicies("lambda", functionArn))
                .thenReturn(List.of(new ResourcePolicy(document, owner)));
    }

    private static String grant(String principal, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[{
                  "Effect":"Allow","Principal":%s,"Action":"lambda:InvokeFunction","Resource":"%s"}]}"""
                .formatted(principal, resource);
    }
}

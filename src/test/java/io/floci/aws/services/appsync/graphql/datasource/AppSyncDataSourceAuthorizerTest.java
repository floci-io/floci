package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.TableKeyFixtures;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AppSyncDataSourceAuthorizerTest {

    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/appsync/Resolver";
    private static final String DATA_SOURCE_ARN =
            "arn:aws:appsync:us-east-1:000000000000:apis/example/datasources/Products";
    private static final String TRUST = """
            {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
              "Principal":{"Service":"appsync.amazonaws.com"}}}
            """;

    private final IamService iam = mock(IamService.class);
    private final RegionResolver regionResolver = mock(RegionResolver.class);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamPolicyEvaluator policyEvaluator = new IamPolicyEvaluator(mapper);
    private final EmulatorConfig config = mock(EmulatorConfig.class);
    private final EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
    private final EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
    private final IamConditionContextResolver conditionContext = mock(IamConditionContextResolver.class);
    private final AppSyncDataSourceAuthorizer authorizer = authorizerOver(new ResourceArnBuilder());

    @BeforeEach
    void enableIamEnforcement() {
        when(config.services()).thenReturn(services);
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        when(conditionContext.withResourceContext(any(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0));
    }

    /** An authorizer whose role requests find their resources with {@code arns}. */
    @SuppressWarnings("unchecked")
    private AppSyncDataSourceAuthorizer authorizerOver(ResourceArnBuilder arns) {
        Instance<ResourcePolicyProvider> policies = mock(Instance.class);
        when(policies.iterator()).thenAnswer(call -> List.<ResourcePolicyProvider>of().iterator());
        RoleResourceAccessAuthorizer roleAccess = new RoleResourceAccessAuthorizer(iam, policyEvaluator, policies,
                mock(Instance.class), arns, conditionContext);
        return new AppSyncDataSourceAuthorizer(iam, new AssumeRolePolicyEvaluator(mapper, policyEvaluator),
                policyEvaluator, roleAccess, regionResolver, config);
    }

    private DataSource dataSource(DataSourceType type) {
        DataSource source = new DataSource();
        source.setName("Products");
        source.setType(type);
        source.setDataSourceArn(DATA_SOURCE_ARN);
        source.setServiceRoleArn(ROLE_ARN);
        source.setDynamodbConfig(Map.of("tableName", "Products"));
        source.setLambdaConfig(Map.of("lambdaFunctionArn",
                "arn:aws:lambda:us-east-1:000000000000:function:products"));
        source.setRelationalDatabaseConfig(Map.of("rdsHttpEndpointConfig", Map.of(
                "dbClusterIdentifier", "products", "awsSecretStoreArn",
                "arn:aws:secretsmanager:us-east-1:000000000000:secret:products")));
        return source;
    }

    private void role(String trust, String policy) {
        IamRole role = new IamRole("id", "Resolver", "/appsync/", ROLE_ARN, trust);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        when(iam.resolvePrincipalContext(ROLE_ARN))
                .thenReturn(CallerContext.of(List.of(policy)));
    }

    private static String allow(String action, String resource) {
        return """
                {"Statement":{"Effect":"Allow","Action":"%s","Resource":"%s"}}
                """.formatted(action, resource);
    }

    private static AwsException denied(AppSyncDataSourceAuthorizer authorizer, DataSource source) {
        AwsException error = assertThrows(AwsException.class, () -> authorizer.authorize(source, "us-east-1"));
        assertEquals("AccessDeniedException", error.getErrorCode());
        return error;
    }

    @Test
    void noneNeedsNoRoleOrIamCall() {
        DataSource source = dataSource(DataSourceType.NONE);
        source.setServiceRoleArn(null);
        authorizer.authorize(source, "us-east-1");
        verifyNoInteractions(iam);
    }

    @Test
    void disabledEnforcementPreservesUnmanagedDataSources() {
        when(iamConfig.enforcementEnabled()).thenReturn(false);
        for (DataSourceType type : List.of(DataSourceType.AMAZON_DYNAMODB,
                DataSourceType.AWS_LAMBDA, DataSourceType.RELATIONAL_DATABASE)) {
            DataSource source = dataSource(type);
            source.setServiceRoleArn(null);
            authorizer.authorize(source, "us-east-1");
        }
        verifyNoInteractions(iam);
    }

    @Test
    void missingRoleAndCrossAccountRoleDenyBeforeDispatch() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        source.setServiceRoleArn(null);
        denied(authorizer, source);
        source.setServiceRoleArn("arn:aws:iam::111111111111:role/Resolver");
        denied(authorizer, source);
        verifyNoInteractions(iam);
    }

    @Test
    void untrustedRoleDenialNamesTheOnePrincipalOfEveryPartition() {
        String chinaRoleArn = "arn:aws-cn:iam::000000000000:role/appsync/Resolver";
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        source.setDataSourceArn("arn:aws-cn:appsync:cn-north-1:000000000000:apis/example/datasources/Products");
        source.setServiceRoleArn(chinaRoleArn);
        IamRole role = new IamRole("id", "Resolver", "/appsync/", chinaRoleArn, """
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"lambda.amazonaws.com"}}}
                """);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.of(role));
        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorize(source, "cn-north-1"));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertEquals("AppSync data source Products: service role does not trust appsync.amazonaws.com",
                error.getMessage());
    }

    @Test
    void untrustedRoleDenies() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"lambda.amazonaws.com"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void unknownRoleRemainsPermissiveWhenEnforcementIsEnabled() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.empty());

        authorizer.authorize(source, "us-east-1");

        verify(iam).findRole("000000000000", "Resolver");
        verify(iam, never()).resolvePrincipalContext(ROLE_ARN);
    }

    @Test
    void partialWildcardServicePrincipalCannotTrustAppSync() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.*"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void sourceConditionsRestrictWhichApiCanUseTheRole() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        String policy = allow("lambda:InvokeFunction", "*");
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"StringEquals":{"aws:SourceAccount":"000000000000"},
                               "ArnEquals":{"aws:SourceArn":"arn:aws:appsync:us-east-1:000000000000:apis/example"}}}}
                """, policy);
        authorizer.authorize(source, "us-east-1");
        source.setDataSourceArn(
                "arn:aws:appsync:us-east-1:000000000000:apis/another/datasources/Products");
        denied(authorizer, source);
    }

    @Test
    void unsupportedTrustConditionFailsClosed() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"StringEquals":{"aws:PrincipalTag/team":"admin"}}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void sourceArnConditionsAreCaseSensitive() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"},
                  "Condition":{"ArnLike":{"aws:SourceArn":"arn:aws:appsync:us-east-1:000000000000:apis/EXAMPLE"}}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void missingTrustEffectDoesNotGrantAccess() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":{"Action":"sts:AssumeRole",
                  "Principal":{"Service":"appsync.amazonaws.com"}}}
                """, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void requestedRegionConditionUsesInvocationRegion() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role(TRUST, """
                {"Statement":{"Effect":"Allow","Action":"lambda:InvokeFunction",
                  "Resource":"*","Condition":{"StringEquals":{"aws:RequestedRegion":"us-east-1"}}}}
                """);
        authorizer.authorize(source, "us-east-1");
        assertThrows(AwsException.class,
                () -> authorizer.authorize(source, "eu-west-1"));
    }

    @Test
    void conditionalDenyOnlyAppliesToItsSourceAccount() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role("""
                {"Statement":[
                  {"Effect":"Allow","Action":"sts:AssumeRole",
                   "Principal":{"Service":"appsync.amazonaws.com"}},
                  {"Effect":"Deny","Action":"sts:AssumeRole",
                   "Principal":{"Service":"appsync.amazonaws.com"},
                   "Condition":{"StringEquals":{"aws:SourceAccount":"111111111111"}}}
                ]}
                """, allow("lambda:InvokeFunction", "*"));
        authorizer.authorize(source, "us-east-1");
    }

    @Test
    void missingDataSourceArnCannotBypassSourceConditions() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        source.setDataSourceArn(null);
        role(TRUST, allow("lambda:InvokeFunction", "*"));
        denied(authorizer, source);
    }

    @Test
    void lambdaNeedsInvokeOnTheConfiguredFunction() {
        DataSource source = dataSource(DataSourceType.AWS_LAMBDA);
        role(TRUST, allow("lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:000000000000:function:products"));
        authorizer.authorize(source, "us-east-1");
        role(TRUST, allow("lambda:InvokeFunction",
                "arn:aws:lambda:us-east-1:000000000000:function:other"));
        denied(authorizer, source);
    }

    /**
     * A DynamoDB data source's role is decided on each request its invoker sends, not before: authorizing the data
     * source asks only that AppSync may take the role on.
     */
    @Test
    void aDynamoDbDataSourcesRoleIsDecidedOnTheRequestsItsInvokerSends() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("lambda:InvokeFunction", "*"));

        authorizer.authorize(source, "us-east-1");

        verify(iam, never()).resolvePrincipalContext(ROLE_ARN);
    }

    /** The action and the resource are the generated tables' for the native request: the table it names. */
    @Test
    void aDynamoDbRequestIsDecidedOnTheTableItNames() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role(TRUST, allow("dynamodb:GetItem", "arn:aws:dynamodb:us-east-1:000000000000:table/Products"));
        authorizer.authorizeRequest(source, "dynamodb:GetItem", getItem("Products"), "us-east-1");

        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorizeRequest(source, "dynamodb:GetItem", getItem("Orders"), "us-east-1"));
        assertEquals("AccessDeniedException", error.getErrorCode());
        assertThat(error.getMessage(), startsWith("AppSync data source Products: User: "
                + "arn:aws:sts::000000000000:assumed-role/Resolver"));
        assertThat(error.getMessage(), containsString("is not authorized to perform: dynamodb:GetItem on resource: "
                + "arn:aws:dynamodb:us-east-1:000000000000:table/Orders"));
    }

    /**
     * A query of an index is decided on the index and on its table, as the generated table checks the same query made
     * directly.
     */
    @Test
    void aDynamoDbQueryOfAnIndexIsDecidedOnTheIndexAndItsTable() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        ObjectNode query = getItem("Products").put("IndexName", "byCategory");
        query.remove("Key");
        String table = "arn:aws:dynamodb:us-east-1:000000000000:table/Products";
        String index = table + "/index/byCategory";
        role(TRUST, allow("dynamodb:Query", table));
        assertThat(assertThrows(AwsException.class,
                () -> authorizer.authorizeRequest(source, "dynamodb:Query", query, "us-east-1")).getMessage(),
                containsString("dynamodb:Query on resource: " + index + " "));
        role(TRUST, allow("dynamodb:Query", index));
        assertThat(assertThrows(AwsException.class,
                () -> authorizer.authorizeRequest(source, "dynamodb:Query", query, "us-east-1")).getMessage(),
                containsString("dynamodb:Query on resource: " + table + " "));

        role(TRUST, """
                {"Statement":{"Effect":"Allow","Action":"dynamodb:Query","Resource":["%s","%s"]}}
                """.formatted(table, index));
        authorizer.authorizeRequest(source, "dynamodb:Query", query, "us-east-1");
    }

    /**
     * DynamoDB reads a table under a customer managed key with the key as the caller: the role needs
     * {@code kms:Decrypt} on it as well as the read on the table.
     */
    @Test
    void aReadOfATableUnderACustomerManagedKeyNeedsTheRoleToDecryptWithIt() {
        AppSyncDataSourceAuthorizer keyed = authorizerOver(
                TableKeyFixtures.builder(TableKeyFixtures.tables(true), TableKeyFixtures.keys(true)));
        String account = TableKeyFixtures.ACCOUNT;
        String roleArn = "arn:aws:iam::" + account + ":role/appsync/Resolver";
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        source.setDataSourceArn("arn:aws:appsync:us-east-1:" + account + ":apis/example/datasources/Products");
        source.setServiceRoleArn(roleArn);
        when(iam.findRole(account, "Resolver"))
                .thenReturn(Optional.of(new IamRole("id", "Resolver", "/appsync/", roleArn, TRUST)));
        when(iam.resolvePrincipalContext(anyString()))
                .thenReturn(CallerContext.of(List.of(allow("dynamodb:GetItem", TableKeyFixtures.TABLE))));

        AwsException error = assertThrows(AwsException.class,
                () -> keyed.authorizeRequest(source, "dynamodb:GetItem", getItem("orders"), "us-east-1"));
        assertThat(error.getMessage(), containsString("kms:Decrypt on resource: " + TableKeyFixtures.KEY));

        when(iam.resolvePrincipalContext(anyString())).thenReturn(CallerContext.of(List.of("""
                {"Statement":[{"Effect":"Allow","Action":"dynamodb:GetItem","Resource":"%s"},
                              {"Effect":"Allow","Action":"kms:Decrypt","Resource":"%s"}]}
                """.formatted(TableKeyFixtures.TABLE, TableKeyFixtures.KEY))));
        keyed.authorizeRequest(source, "dynamodb:GetItem", getItem("orders"), "us-east-1");
    }

    /** The role is one AppSync takes on for the data source before any request of it is decided. */
    @Test
    void aDynamoDbRequestOfARoleNotTrustingAppSyncIsRefused() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        role("""
                {"Statement":{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"lambda.amazonaws.com"}}}
                """, allow("dynamodb:GetItem", "*"));

        AwsException error = assertThrows(AwsException.class,
                () -> authorizer.authorizeRequest(source, "dynamodb:GetItem", getItem("Products"), "us-east-1"));
        assertEquals("AppSync data source Products: service role does not trust appsync.amazonaws.com",
                error.getMessage());
    }

    /** Nothing is decided with enforcement off, or for a role IAM does not hold, as the data source's check is. */
    @Test
    void aDynamoDbRequestIsNotDecidedWithEnforcementOffOrForARoleIamDoesNotHold() {
        DataSource source = dataSource(DataSourceType.AMAZON_DYNAMODB);
        when(iam.findRole("000000000000", "Resolver")).thenReturn(Optional.empty());
        authorizer.authorizeRequest(source, "dynamodb:GetItem", getItem("Products"), "us-east-1");
        verify(iam, never()).resolvePrincipalContext(anyString());

        when(iamConfig.enforcementEnabled()).thenReturn(false);
        source.setServiceRoleArn(null);
        authorizer.authorizeRequest(source, "dynamodb:GetItem", getItem("Products"), "us-east-1");
    }

    private ObjectNode getItem(String table) {
        ObjectNode request = mapper.createObjectNode().put("TableName", table);
        request.putObject("Key").putObject("id").put("S", "7");
        return request;
    }

    @Test
    void rdsRequiresBothClusterAndSecretPermissions() {
        DataSource source = dataSource(DataSourceType.RELATIONAL_DATABASE);
        when(regionResolver.getAccountId()).thenReturn("000000000000");
        String cluster = "arn:aws:rds:us-east-1:000000000000:cluster:products";
        String secret = "arn:aws:secretsmanager:us-east-1:000000000000:secret:products";
        role(TRUST, allow("rds-data:ExecuteStatement", cluster));
        denied(authorizer, source);
        role(TRUST, """
                {"Statement":[
                  {"Effect":"Allow","Action":"rds-data:ExecuteStatement","Resource":"%s"},
                  {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"%s"}
                ]}
                """.formatted(cluster, secret));
        authorizer.authorize(source, "us-east-1");
    }

    @Test
    void rdsAuthorizationChecksTheActualTargetAccount() {
        DataSource source = dataSource(DataSourceType.RELATIONAL_DATABASE);
        when(regionResolver.getAccountId()).thenReturn("111111111111");
        role(TRUST, """
                {"Statement":[
                  {"Effect":"Allow","Action":"rds-data:ExecuteStatement",
                   "Resource":"arn:aws:rds:us-east-1:000000000000:cluster:products"},
                  {"Effect":"Allow","Action":"secretsmanager:GetSecretValue","Resource":"*"}
                ]}
                """);
        denied(authorizer, source);
    }
}

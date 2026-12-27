package io.floci.aws.services.appsync.graphql.datasource;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.appsync.model.DataSource;
import io.floci.aws.services.appsync.model.DataSourceType;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AppSyncHttpTestPolicies;
import io.floci.aws.testing.SidecarIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A DynamoDB data source's role decided with IAM enforcement on, through the resolver's invoker and the real
 * DynamoDB handler: the role a data source names, trusting AppSync for its API, is decided on each native request
 * the invoker sends, as the same request made directly is.
 */
@QuarkusTest
@TestProfile(SidecarIamEnforcementProfile.class)
class DynamoDbDataSourceIamIntegrationTest {

    private static final String ACCOUNT = "724600005678";
    private static final String REGION = "us-east-1";
    private static final String API_ARN = "arn:aws:appsync:" + REGION + ":" + ACCOUNT + ":apis/orders";
    private static final String GET_ITEM = """
            {"version":"2018-05-29","operation":"GetItem","key":{"id":{"S":"7"}}}""";
    private static final String QUERY_BY_OWNER = """
            {"version":"2018-05-29","operation":"Query","index":"byOwner",
             "query":{"expression":"#o = :o","expressionNames":{"#o":"owner"},
                      "expressionValues":{":o":{"S":"ana"}}}}""";

    @Inject
    AppSyncDataSourceInvokers invokers;
    @Inject
    IamService iam;
    @Inject
    DynamoDbJsonHandler dynamoDb;

    private String roleName;
    private String table;
    private String tableArn;
    private DataSource source;

    @BeforeEach
    void createTableAndRole() {
        table = "orders-" + UUID.randomUUID();
        tableArn = "arn:aws:dynamodb:" + REGION + ":" + ACCOUNT + ":table/" + table;
        dynamoDb("CreateTable", """
                {"TableName":"%s","BillingMode":"PAY_PER_REQUEST",
                 "AttributeDefinitions":[{"AttributeName":"id","AttributeType":"S"},
                                         {"AttributeName":"owner","AttributeType":"S"}],
                 "KeySchema":[{"AttributeName":"id","KeyType":"HASH"}],
                 "GlobalSecondaryIndexes":[{"IndexName":"byOwner",
                     "KeySchema":[{"AttributeName":"owner","KeyType":"HASH"}],
                     "Projection":{"ProjectionType":"ALL"}}]}""".formatted(table));
        dynamoDb("PutItem", """
                {"TableName":"%s","Item":{"id":{"S":"7"},"owner":{"S":"ana"}}}""".formatted(table));
        roleName = "orders-source-" + UUID.randomUUID();
        String roleArn = RequestScopes.callAs(ACCOUNT, REGION, () -> iam.createRole(roleName, "/appsync/",
                AppSyncHttpTestPolicies.trust(API_ARN, ACCOUNT), null, 3600, Map.of()).getArn());
        source = new DataSource();
        source.setType(DataSourceType.AMAZON_DYNAMODB);
        source.setName("Orders");
        source.setDataSourceArn(API_ARN + "/datasources/Orders");
        source.setServiceRoleArn(roleArn);
        source.setDynamodbConfig(Map.of("tableName", table, "awsRegion", REGION));
    }

    @AfterEach
    void deleteRoleAndTable() {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            iam.deleteRolePolicy(roleName, "orders");
            iam.deleteRole(roleName);
        });
        dynamoDb("DeleteTable", "{\"TableName\":\"%s\"}".formatted(table));
    }

    /** A role allowed the read gets the item through the resolver; one allowed only writes is refused it. */
    @Test
    void aGetItemIsDecidedOnTheTableAsTheDataSourcesRole() {
        allow("dynamodb:GetItem", tableArn);
        assertEquals(Map.of("id", "7", "owner", "ana"), invoke(GET_ITEM));

        allow("dynamodb:PutItem", tableArn);
        AwsException refused = assertThrows(AwsException.class, () -> invoke(GET_ITEM));
        assertEquals("AccessDeniedException", refused.getErrorCode());
    }

    /** A Query of an index needs the role on the index and on its table, as the same request made directly does. */
    @Test
    void aQueryOfAnIndexNeedsTheRoleOnTheIndexAndItsTable() {
        allow("dynamodb:Query", tableArn + "/index/byOwner");
        AwsException refused = assertThrows(AwsException.class, () -> invoke(QUERY_BY_OWNER));
        assertEquals("AccessDeniedException", refused.getErrorCode());

        allow("dynamodb:Query", tableArn, tableArn + "/index/byOwner");
        Map<?, ?> result = (Map<?, ?>) invoke(QUERY_BY_OWNER);
        assertEquals(List.of(Map.of("id", "7", "owner", "ana")), result.get("items"));
    }

    private void allow(String action, String... resources) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":%s}]}
                """.formatted(action, JacksonConfig.jsonMapper().writeValueAsString(List.of(resources)));
        RequestScopes.runAs(ACCOUNT, REGION, () -> iam.putRolePolicy(roleName, "orders", policy));
    }

    @SuppressWarnings("unchecked")
    private Object invoke(String request) {
        Map<String, Object> parsed = JacksonConfig.jsonMapper().readValue(request, Map.class);
        return RequestScopes.callAs(ACCOUNT, REGION, () -> invokers.invoke(source, parsed, REGION));
    }

    private void dynamoDb(String action, String body) {
        RequestScopes.runAs(ACCOUNT, REGION, () -> {
            try {
                dynamoDb.handle(action, JacksonConfig.jsonMapper().readTree(body), REGION);
            } catch (Exception e) {
                throw new IllegalStateException(action + " failed", e);
            }
        });
    }
}

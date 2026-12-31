package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import org.h2.Driver;
import software.amazon.awssdk.services.redshiftdata.RedshiftDataClient;
import software.amazon.awssdk.services.redshiftdata.model.DescribeStatementResponse;
import software.amazon.awssdk.services.redshiftdata.model.StatusString;
import tools.jackson.databind.JsonNode;

import java.sql.SQLException;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

final class RedshiftDataIntegrationFixture {
    private RedshiftDataIntegrationFixture() {
    }

    static void configure(RedshiftDataResourceResolver resolver, RedshiftDataConnectionFactory factory,
                          RegionResolver regions) throws SQLException {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url));
        when(resolver.resolve(any(), any(), any())).thenAnswer(invocation -> {
            JsonNode request = invocation.getArgument(0);
            String region = invocation.getArgument(1);
            boolean serverless = request.has("WorkgroupName");
            String arn = AwsArnUtils.Arn.of(serverless ? "redshift-serverless" : "redshift", region,
                    regions.getAccountId(), serverless ? "workgroup/12345678-1234-1234-1234-123456789012" : "cluster:warehouse").toString();
            return new RedshiftDataResourceResolver.DatabaseTarget(arn, "localhost", 5439, "dev", "admin", "password");
        });
    }

    static DescribeStatementResponse finished(RedshiftDataClient data, String id) {
        DescribeStatementResponse statement = data.describeStatement(request -> request.id(id));
        assertEquals(StatusString.FINISHED, statement.status(), statement.error());
        return statement;
    }
}

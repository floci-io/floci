package io.floci.aws.services.redshiftdata;

import io.floci.aws.services.redshift.spectrum.SpectrumSession;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;

import java.sql.SQLException;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Shared setup for tests that need stored statements but no database: every connection is refused, so statements fail. */
abstract class RedshiftDataUnreachableClusterTestSupport {

    private final String cluster;

    @Inject
    RedshiftDataService service;

    @InjectMock
    RedshiftDataResourceResolver resolver;

    @InjectMock
    RedshiftDataConnectionFactory connectionFactory;

    RedshiftDataUnreachableClusterTestSupport(String cluster) {
        this.cluster = cluster;
    }

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws SQLException {
        when(resolver.resolve(any(), any(), any())).thenReturn(new RedshiftDataResourceResolver.DatabaseTarget(
                "arn:aws:redshift:us-east-1:000000000000:cluster:" + cluster, "127.0.0.1", 5439, "dev", "admin", "x",
                new SpectrumSession("000000000000", "000000000000:" + cluster, "dev", List.of(), false)));
        when(connectionFactory.open(any())).thenThrow(new SQLException("connection refused"));
    }

    @AfterEach
    void clearStatements() {
        service.clear();
    }
}

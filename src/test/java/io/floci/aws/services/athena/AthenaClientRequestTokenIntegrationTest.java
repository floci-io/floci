package io.floci.aws.services.athena;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * AWS: "If another StartQueryExecution request is received, the same response is returned and another query is not
 * created. An error is returned if a parameter, such as QueryString, has changed." The sentences are in
 * {@code tools/aws/sources/client-tokens.json}.
 */
@QuarkusTest
class AthenaClientRequestTokenIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(741680900000L);

    private final String token = UUID.randomUUID().toString();
    private AthenaClient client;

    @BeforeEach
    void openClient() {
        client = AwsTestClients.create(AthenaClient.builder(), Long.toString(ACCOUNTS.incrementAndGet()),
                Region.EU_WEST_2);
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void aRepeatReturnsTheFirstExecutionAndStartsNoOther() {
        String id = start("SELECT 1", token);

        assertEquals(id, start("SELECT 1", token));
        assertEquals(List.of(id), client.listQueryExecutions().queryExecutionIds());
    }

    @Test
    void theSameTokenWithAnotherQueryIsRefused() {
        String id = start("SELECT 1", token);

        assertThrows(InvalidRequestException.class, () -> start("SELECT 2", token));
        assertEquals(List.of(id), client.listQueryExecutions().queryExecutionIds());
    }

    @Test
    void theSameQueryWithAnotherTokenRunsAgain() {
        assertNotEquals(start("SELECT 1", token), start("SELECT 1", UUID.randomUUID().toString()));
    }

    @Test
    void aRefusedQueryLeavesItsTokenUnused() {
        assertThrows(InvalidRequestException.class, () -> client.startQueryExecution(request -> request
                .queryString("SELECT 1").workGroup("missing").clientRequestToken(token)));

        assertEquals(List.of(start("SELECT 1", token)), client.listQueryExecutions().queryExecutionIds());
    }

    private String start(String query, String clientRequestToken) {
        return client.startQueryExecution(request -> request.queryString(query).clientRequestToken(clientRequestToken)
                .resultConfiguration(result -> result.outputLocation("s3://athena-token-results/")))
                .queryExecutionId();
    }
}

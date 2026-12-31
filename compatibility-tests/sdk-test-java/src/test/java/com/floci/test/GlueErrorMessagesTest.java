package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.BatchDeleteConnectionResponse;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@DisplayName("Glue error messages")
class GlueErrorMessagesTest {

    private static final String DB = TestFixtures.uniqueName("err_db");
    private static final String JOB = TestFixtures.uniqueName("err_job");
    private static final String CONN = TestFixtures.uniqueName("err_conn");

    private static GlueClient glue;

    @BeforeAll
    static void setup() {
        glue = TestFixtures.glueClient();
    }

    @AfterAll
    static void cleanup() {
        if (glue != null) {
            glue.close();
        }
    }

    @Test
    @DisplayName("GetDatabase miss names the database")
    void getDatabaseMiss() {
        assertThatThrownBy(() -> glue.getDatabase(r -> r.name(DB)))
                .isInstanceOf(EntityNotFoundException.class)
                .satisfies(e -> assertThat(((EntityNotFoundException) e).awsErrorDetails().errorMessage())
                        .isEqualTo("Database " + DB + " not found."));
    }

    @Test
    @DisplayName("GetTable miss is Entity Not Found")
    void getTableMiss() {
        assertThatThrownBy(() -> glue.getTable(r -> r.databaseName(DB).name("t")))
                .isInstanceOf(EntityNotFoundException.class)
                .satisfies(e -> assertThat(((EntityNotFoundException) e).awsErrorDetails().errorMessage())
                        .isEqualTo("Entity Not Found"));
    }

    @Test
    @DisplayName("GetJob miss is Job not found.")
    void getJobMiss() {
        assertThatThrownBy(() -> glue.getJob(r -> r.jobName(JOB)))
                .isInstanceOf(EntityNotFoundException.class)
                .satisfies(e -> assertThat(((EntityNotFoundException) e).awsErrorDetails().errorMessage())
                        .isEqualTo("Job not found."));
    }

    @Test
    @DisplayName("BatchDeleteConnection reports a missing connection per entry as InternalException")
    void batchDeleteConnectionMiss() {
        BatchDeleteConnectionResponse response = glue.batchDeleteConnection(r -> r.connectionNameList(CONN));

        assertThat(response.errors()).containsKey(CONN);
        assertThat(response.errors().get(CONN).errorCode()).isEqualTo("InternalException");
        assertThat(response.errors().get(CONN).errorMessage())
                .isEqualTo("Connection with name " + CONN + " in account 000000000000 is not found");
    }
}

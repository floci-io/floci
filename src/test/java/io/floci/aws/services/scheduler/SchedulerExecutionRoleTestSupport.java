package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;

import static io.floci.aws.testing.EnforcementFixtures.statement;

/** The harness and the IAM client of a test that fires schedules as the roles it creates. */
abstract class SchedulerExecutionRoleTestSupport {

    static final String ACCOUNT = "000000000000";
    static final String SCHEDULER = "scheduler.amazonaws.com";
    static final String SEND_MESSAGE = statement("Allow", "sqs:SendMessage", "*");

    static IamClient iam;

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    SchedulerTestHarness harness;

    @BeforeEach
    void openHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
        if (iam == null) {
            iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.AWS_GLOBAL);
        }
    }

    @AfterEach
    void cleanUpSchedules() {
        harness.cleanUp();
    }

    @AfterAll
    static void closeIam() {
        iam.close();
        iam = null;
    }
}

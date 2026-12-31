package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.batch.BatchService;
import io.floci.aws.services.cloudfront.CloudFrontService;
import io.floci.aws.services.cloudfront.model.DefaultCacheBehavior;
import io.floci.aws.services.cloudfront.model.Distribution;
import io.floci.aws.services.cloudfront.model.DistributionConfig;
import io.floci.aws.services.cloudfront.model.Invalidation;
import io.floci.aws.services.cloudfront.model.Origin;
import io.floci.aws.services.fis.FisService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SchedulerUniversalTaggingIntegrationTest {

    private static final String UNIVERSAL_PREFIX = "arn:aws:scheduler:::aws-sdk:";
    private static final String SCHEDULE_ARN_PREFIX = "arn:aws:scheduler:us-east-1:000000000000:schedule/default/";
    private static final String CONTEXT_SCHEDULE_ARN = "<aws.scheduler.schedule-arn>";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/fis-role";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    @Inject
    SnsService snsService;

    @Inject
    BatchService batchService;

    @Inject
    FisService fisService;

    @Inject
    CloudFrontService cloudFrontService;

    private SchedulerTestHarness harness;

    @BeforeEach
    void createHarness() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
    }

    @AfterEach
    void cleanUp() {
        harness.cleanUp();
    }

    @Test
    void snsTagResourceTagsTheTopic() {
        Topic topic = snsService.createTopic(uniqueName("utag-topic"), Map.of(), Map.of(), REGION);
        try {
            String scheduleName = harness.fireOnce(UNIVERSAL_PREFIX + "sns:tagResource",
                    "{\"ResourceArn\":\"" + topic.getTopicArn() + "\","
                            + "\"Tags\":[{\"Key\":\"fired\",\"Value\":\"" + CONTEXT_SCHEDULE_ARN + "\"}]}");

            assertEquals(SCHEDULE_ARN_PREFIX + scheduleName,
                    snsService.listTagsForResource(topic.getTopicArn(), REGION).get("fired"));
        } finally {
            snsService.deleteTopic(topic.getTopicArn(), REGION);
        }
    }

    @Test
    void batchTagResourceTagsTheComputeEnvironment() throws Exception {
        String name = uniqueName("utag-ce");
        String arn = batchService.createComputeEnvironment(json(
                "{\"computeEnvironmentName\":\"" + name + "\",\"type\":\"UNMANAGED\",\"state\":\"DISABLED\"}"),
                REGION).path("computeEnvironmentArn").asString();
        try {
            String scheduleName = harness.fireOnce(UNIVERSAL_PREFIX + "batch:tagResource",
                    "{\"ResourceArn\":\"" + arn + "\",\"Tags\":{\"fired\":\"" + CONTEXT_SCHEDULE_ARN + "\"}}");

            assertEquals(SCHEDULE_ARN_PREFIX + scheduleName, batchService.listTagsForResource(arn).get("fired"));
        } finally {
            batchService.deleteComputeEnvironment(json("{\"computeEnvironment\":\"" + arn + "\"}"));
        }
    }

    @Test
    void fisTagResourceTagsTheExperimentTemplate() throws Exception {
        JsonNode template = createTemplate();
        String id = template.path("id").asString();
        try {
            String scheduleName = harness.fireOnce(UNIVERSAL_PREFIX + "fis:tagResource",
                    "{\"ResourceArn\":\"" + template.path("arn").asString() + "\","
                            + "\"Tags\":{\"fired\":\"" + CONTEXT_SCHEDULE_ARN + "\"}}");

            assertEquals(SCHEDULE_ARN_PREFIX + scheduleName, fisService.getExperimentTemplate(REGION, id)
                    .path("experimentTemplate").path("tags").path("fired").asString());
        } finally {
            fisService.deleteExperimentTemplate(REGION, id);
        }
    }

    @Test
    void fisStartExperimentStartsOneExperimentOfTheTemplate() throws Exception {
        String id = createTemplate().path("id").asString();
        try {
            harness.fireOnce(UNIVERSAL_PREFIX + "fis:startExperiment",
                    "{\"ExperimentTemplateId\":\"" + id + "\",\"ClientToken\":\"" + UUID.randomUUID() + "\"}");

            JsonNode experiments = fisService.listExperiments(REGION, null, null, id).path("experiments");
            assertEquals(1, experiments.size());
            assertEquals(id, experiments.get(0).path("experimentTemplateId").asString());
        } finally {
            for (JsonNode experiment : fisService.listExperiments(REGION, null, null, id).path("experiments")) {
                fisService.stopExperiment(REGION, experiment.path("id").asString());
            }
            fisService.deleteExperimentTemplate(REGION, id);
        }
    }

    @Test
    void cloudFrontCreateInvalidationCreatesTheInvalidation() {
        Distribution distribution = createDistribution();
        try {
            harness.fireOnce(UNIVERSAL_PREFIX + "cloudfront:createInvalidation",
                    "{\"DistributionId\":\"" + distribution.getId() + "\",\"InvalidationBatch\":"
                            + "{\"CallerReference\":\"ref-1\",\"Paths\":{\"Quantity\":2,\"Items\":[\"/a\",\"/b\"]}}}");

            List<Invalidation> invalidations = cloudFrontService.listInvalidations(distribution.getId(), null, 100);
            assertEquals(1, invalidations.size());
            assertEquals("ref-1", invalidations.get(0).getCallerReference());
            assertEquals(List.of("/a", "/b"), invalidations.get(0).getPaths());
        } finally {
            cloudFrontService.removeDistribution(distribution.getId());
        }
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void cloudFrontCreateInvalidationOnAMissingDistributionGoesToTheDeadLetterQueue(int quantity) {
        String dlqName = uniqueName("utag-dlq");
        String dlqUrl = harness.createQueue(dlqName);

        harness.fireOnce(UNIVERSAL_PREFIX + "cloudfront:createInvalidation",
                "{\"DistributionId\":\"EMISSING000000\",\"InvalidationBatch\":"
                        + "{\"CallerReference\":\"ref-1\",\"Paths\":{\"Quantity\":" + quantity
                        + ",\"Items\":[\"/a\"]}}}", dlqName);

        Message message = sqsService.receiveMessage(dlqUrl, 10, 30, 0, REGION).getFirst();
        assertEquals("NoSuchDistribution", message.getMessageAttributes().get("ERROR_CODE").getStringValue());
        assertEquals("The specified distribution does not exist.",
                message.getMessageAttributes().get("ERROR_MESSAGE").getStringValue());
        assertEquals("0", message.getMessageAttributes().get("RETRY_ATTEMPTS").getStringValue());
    }

    private JsonNode createTemplate() throws Exception {
        ObjectNode request = json("""
                {
                  "clientToken":"%s",
                  "description":"universal target template",
                  "roleArn":"%s",
                  "stopConditions":[{"source":"none"}],
                  "targets":{},
                  "actions":{"wait":{"actionId":"aws:fis:wait","parameters":{"duration":"PT1M"}}}
                }
                """.formatted(UUID.randomUUID(), ROLE_ARN));
        return fisService.createExperimentTemplate(REGION, request).path("experimentTemplate");
    }

    private Distribution createDistribution() {
        Origin origin = new Origin();
        origin.setId("o");
        origin.setDomainName("utag-bucket.s3." + REGION + ".amazonaws.com");
        origin.setS3OriginConfig(new LinkedHashMap<>(Map.of("OriginAccessIdentity", "")));
        DefaultCacheBehavior behavior = new DefaultCacheBehavior();
        behavior.setTargetOriginId("o");
        behavior.setViewerProtocolPolicy("allow-all");
        DistributionConfig distributionConfig = new DistributionConfig();
        distributionConfig.setEnabled(true);
        distributionConfig.setOrigins(List.of(origin));
        distributionConfig.setDefaultCacheBehavior(behavior);
        Distribution distribution = new Distribution();
        distribution.setConfig(distributionConfig);
        return cloudFrontService.createDistribution(distribution, Map.of());
    }

    private static ObjectNode json(String body) throws Exception {
        return (ObjectNode) JacksonConfig.jsonMapper().readTree(body);
    }
}

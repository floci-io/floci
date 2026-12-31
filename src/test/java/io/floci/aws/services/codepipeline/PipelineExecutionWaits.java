package io.floci.aws.services.codepipeline;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;

import static org.awaitility.Awaitility.await;

record PipelineExecutionWaits(ObjectMapper mapper, String region, String account, Duration timeout) {

    JsonNode getExecution(CodePipelineService service, String pipelineName, String executionId) {
        return service.handle("GetPipelineExecution", mapper.createObjectNode()
                        .put("pipelineName", pipelineName).put("pipelineExecutionId", executionId),
                region, account).path("pipelineExecution");
    }

    JsonNode awaitStatus(CodePipelineService service, String pipelineName, String executionId, String expected) {
        return awaitExecution(service, pipelineName, executionId, expected, false);
    }

    JsonNode awaitStatusAndWorkerExit(CodePipelineService service, String pipelineName, String executionId,
                                      String expected) {
        return awaitExecution(service, pipelineName, executionId, expected, true);
    }

    private JsonNode awaitExecution(CodePipelineService service, String pipelineName, String executionId,
                                    String expected, boolean waitForWorkerExit) {
        String description = "execution " + executionId + " to reach " + expected;
        if (waitForWorkerExit) {
            description += " and its worker to exit";
        }
        String runKey = account + ":" + executionId;
        return await(description).pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10)).atMost(timeout)
                .until(() -> getExecution(service, pipelineName, executionId),
                        execution -> expected.equals(execution.path("status").asString())
                                && (!waitForWorkerExit || !service.activeRuns.contains(runKey)));
    }
}

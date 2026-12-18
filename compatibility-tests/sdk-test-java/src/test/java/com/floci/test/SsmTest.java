package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.AddTagsToResourceRequest;
import software.amazon.awssdk.services.ssm.model.CancelCommandRequest;
import software.amazon.awssdk.services.ssm.model.Command;
import software.amazon.awssdk.services.ssm.model.CommandFilter;
import software.amazon.awssdk.services.ssm.model.CommandFilterKey;
import software.amazon.awssdk.services.ssm.model.CommandInvocationStatus;
import software.amazon.awssdk.services.ssm.model.CommandStatus;
import software.amazon.awssdk.services.ssm.model.DeleteParameterRequest;
import software.amazon.awssdk.services.ssm.model.DeleteParametersRequest;
import software.amazon.awssdk.services.ssm.model.DeleteParametersResponse;
import software.amazon.awssdk.services.ssm.model.DescribeParametersRequest;
import software.amazon.awssdk.services.ssm.model.DescribeParametersResponse;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationRequest;
import software.amazon.awssdk.services.ssm.model.GetCommandInvocationResponse;
import software.amazon.awssdk.services.ssm.model.GetParameterHistoryRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterHistoryResponse;
import software.amazon.awssdk.services.ssm.model.GetParameterRequest;
import software.amazon.awssdk.services.ssm.model.GetParameterResponse;
import software.amazon.awssdk.services.ssm.model.GetParametersByPathRequest;
import software.amazon.awssdk.services.ssm.model.GetParametersByPathResponse;
import software.amazon.awssdk.services.ssm.model.GetParametersRequest;
import software.amazon.awssdk.services.ssm.model.GetParametersResponse;
import software.amazon.awssdk.services.ssm.model.GetServiceSettingRequest;
import software.amazon.awssdk.services.ssm.model.LabelParameterVersionRequest;
import software.amazon.awssdk.services.ssm.model.ListCommandInvocationsRequest;
import software.amazon.awssdk.services.ssm.model.ListCommandInvocationsResponse;
import software.amazon.awssdk.services.ssm.model.ListCommandsRequest;
import software.amazon.awssdk.services.ssm.model.ListCommandsResponse;
import software.amazon.awssdk.services.ssm.model.ListTagsForResourceRequest;
import software.amazon.awssdk.services.ssm.model.ListTagsForResourceResponse;
import software.amazon.awssdk.services.ssm.model.ParameterNotFoundException;
import software.amazon.awssdk.services.ssm.model.ParameterType;
import software.amazon.awssdk.services.ssm.model.PutParameterRequest;
import software.amazon.awssdk.services.ssm.model.PutParameterResponse;
import software.amazon.awssdk.services.ssm.model.RemoveTagsFromResourceRequest;
import software.amazon.awssdk.services.ssm.model.ResetServiceSettingRequest;
import software.amazon.awssdk.services.ssm.model.ResourceTypeForTagging;
import software.amazon.awssdk.services.ssm.model.SendCommandRequest;
import software.amazon.awssdk.services.ssm.model.SendCommandResponse;
import software.amazon.awssdk.services.ssm.model.ServiceSetting;
import software.amazon.awssdk.services.ssm.model.SsmException;
import software.amazon.awssdk.services.ssm.model.UnlabelParameterVersionRequest;
import software.amazon.awssdk.services.ssm.model.UnlabelParameterVersionResponse;
import software.amazon.awssdk.services.ssm.model.UpdateServiceSettingRequest;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@DisplayName("SSM Parameter Store")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class SsmTest {

    private static SsmClient ssm;
    private static final String PARAM_NAME = "/sdk-test/param";
    private static final String PARAM_VALUE = "param-value-123";
    private static final String COMMAND_INSTANCE_ID = "i-sdk-ssm-1";
    private static String commandId;

    @BeforeAll
    static void setup() {
        ssm = TestFixtures.ssmClient();
    }

    @AfterAll
    static void cleanup() {
        if (ssm != null) {
            try {
                ssm.deleteParameter(DeleteParameterRequest.builder().name(PARAM_NAME).build());
            } catch (Exception ignored) {}
            try {
                ssm.deleteParameter(DeleteParameterRequest.builder().name("/sdk-test/param1").build());
            } catch (Exception ignored) {}
            try {
                ssm.deleteParameter(DeleteParameterRequest.builder().name("/sdk-test/param2").build());
            } catch (Exception ignored) {}
            ssm.close();
        }
    }

    @Test
    @Order(1)
    void putParameter() {
        PutParameterResponse response = ssm.putParameter(PutParameterRequest.builder()
                .name(PARAM_NAME)
                .value(PARAM_VALUE)
                .type(ParameterType.STRING)
                .overwrite(true)
                .build());

        assertThat(response.version()).isNotNull().isGreaterThan(0L);
    }

    @Test
    @Order(2)
    void getParameter() {
        GetParameterResponse response = ssm.getParameter(GetParameterRequest.builder()
                .name(PARAM_NAME)
                .withDecryption(false)
                .build());

        assertThat(response.parameter()).isNotNull();
        assertThat(response.parameter().value()).isEqualTo(PARAM_VALUE);
    }

    @Test
    @Order(3)
    void labelParameterVersion() {
        ssm.labelParameterVersion(LabelParameterVersionRequest.builder()
                .name(PARAM_NAME)
                .labels("test-label")
                .parameterVersion(1L)
                .build());
        // No exception means success
    }

    @Test
    void unlabelParameterVersion() {
        String name = "/sdk-test/unlabel";
        ssm.putParameter(PutParameterRequest.builder()
                .name(name)
                .value("v1")
                .type(ParameterType.STRING)
                .overwrite(true)
                .build());
        try {
            ssm.labelParameterVersion(LabelParameterVersionRequest.builder()
                    .name(name)
                    .labels("prod", "stable")
                    .parameterVersion(1L)
                    .build());

            UnlabelParameterVersionResponse response = ssm.unlabelParameterVersion(
                    UnlabelParameterVersionRequest.builder()
                            .name(name)
                            .parameterVersion(1L)
                            .labels("prod", "missing")
                            .build());

            assertThat(response.removedLabels()).containsExactly("prod");
            assertThat(response.invalidLabels()).containsExactly("missing");
            assertThat(ssm.getParameterHistory(GetParameterHistoryRequest.builder().name(name).build())
                    .parameters().get(0).labels()).containsExactly("stable");
        } finally {
            ssm.deleteParameter(DeleteParameterRequest.builder().name(name).build());
        }
    }

    @Test
    @Order(4)
    void getParameterHistory() {
        GetParameterHistoryResponse response = ssm.getParameterHistory(
                GetParameterHistoryRequest.builder()
                        .name(PARAM_NAME)
                        .withDecryption(false)
                        .build());

        assertThat(response.parameters())
                .anyMatch(p -> PARAM_VALUE.equals(p.value()));
    }

    @Test
    @Order(5)
    void getParameters() {
        GetParametersResponse response = ssm.getParameters(
                GetParametersRequest.builder()
                        .names(PARAM_NAME)
                        .build());

        assertThat(response.parameters())
                .anyMatch(p -> PARAM_NAME.equals(p.name()) && PARAM_VALUE.equals(p.value()));
    }

    @Test
    @Order(6)
    void describeParameters() {
        DescribeParametersResponse response = ssm.describeParameters(
                DescribeParametersRequest.builder().build());

        assertThat(response.parameters())
                .anyMatch(p -> PARAM_NAME.equals(p.name()));
    }

    @Test
    @Order(7)
    void getParametersByPath() {
        GetParametersByPathResponse response = ssm.getParametersByPath(
                GetParametersByPathRequest.builder()
                        .path("/sdk-test")
                        .recursive(false)
                        .build());

        assertThat(response.parameters())
                .anyMatch(p -> PARAM_NAME.equals(p.name()));
    }

    @Test
    @Order(8)
    void addTagsToResource() {
        ssm.addTagsToResource(AddTagsToResourceRequest.builder()
                .resourceType("Parameter")
                .resourceId(PARAM_NAME)
                .tags(
                        software.amazon.awssdk.services.ssm.model.Tag.builder().key("env").value("test").build(),
                        software.amazon.awssdk.services.ssm.model.Tag.builder().key("team").value("backend").build()
                )
                .build());
        // No exception means success
    }

    @Test
    @Order(9)
    void listTagsForResource() {
        ListTagsForResourceResponse response = ssm.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .resourceType("Parameter")
                        .resourceId(PARAM_NAME)
                        .build());

        assertThat(response.tagList())
                .anyMatch(t -> "env".equals(t.key()) && "test".equals(t.value()))
                .anyMatch(t -> "team".equals(t.key()) && "backend".equals(t.value()));
    }

    @Test
    @Order(10)
    void removeTagsFromResource() {
        ssm.removeTagsFromResource(RemoveTagsFromResourceRequest.builder()
                .resourceType("Parameter")
                .resourceId(PARAM_NAME)
                .tagKeys("team")
                .build());

        ListTagsForResourceResponse response = ssm.listTagsForResource(
                ListTagsForResourceRequest.builder()
                        .resourceType("Parameter")
                        .resourceId(PARAM_NAME)
                        .build());

        assertThat(response.tagList())
                .anyMatch(t -> "env".equals(t.key()) && "test".equals(t.value()))
                .noneMatch(t -> "team".equals(t.key()));
    }

    @Test
    @Order(11)
    void deleteParameter() {
        ssm.deleteParameter(DeleteParameterRequest.builder()
                .name(PARAM_NAME)
                .build());

        assertThatThrownBy(() -> ssm.getParameter(GetParameterRequest.builder()
                .name(PARAM_NAME)
                .withDecryption(false)
                .build()))
                .isInstanceOf(ParameterNotFoundException.class);
    }

    @Test
    @Order(12)
    void deleteParameters() {
        ssm.putParameter(PutParameterRequest.builder()
                .name("/sdk-test/param1")
                .value("v1")
                .type(ParameterType.STRING)
                .overwrite(true)
                .build());
        ssm.putParameter(PutParameterRequest.builder()
                .name("/sdk-test/param2")
                .value("v2")
                .type(ParameterType.STRING)
                .overwrite(true)
                .build());

        DeleteParametersResponse response = ssm.deleteParameters(
                DeleteParametersRequest.builder()
                        .names("/sdk-test/param1", "/sdk-test/param2")
                        .build());

        assertThat(response.deletedParameters()).hasSize(2);
    }

    @Test
    @Order(13)
    void sendCommandRejectsTimeoutBelowAwsMinimum() {
        assertThatThrownBy(() -> ssm.sendCommand(SendCommandRequest.builder()
                .documentName("AWS-RunShellScript")
                .instanceIds(COMMAND_INSTANCE_ID)
                .parameters(Map.of("commands", List.of("echo floci-sdk")))
                .timeoutSeconds(1)
                .build()))
                .isInstanceOfSatisfying(SsmException.class, error -> {
                    assertThat(error.statusCode()).isEqualTo(400);
                    assertThat(error.awsErrorDetails().serviceName()).isEqualTo("Ssm");
                    assertThat(error.awsErrorDetails().errorCode()).isEqualTo("ValidationException");
                    assertThat(error.awsErrorDetails().errorMessage())
                            .contains("Value '1' at 'timeoutSeconds' failed to satisfy constraint")
                            .contains("greater than or equal to 30");
                });
    }

    @Test
    @Order(14)
    void sendCommandCreatesPendingInvocation() {
        SendCommandResponse response = ssm.sendCommand(SendCommandRequest.builder()
                .documentName("AWS-RunShellScript")
                .instanceIds(COMMAND_INSTANCE_ID)
                .comment("sdk compatibility run command")
                .parameters(Map.of("commands", List.of("echo floci-sdk")))
                .timeoutSeconds(60)
                .build());

        commandId = response.command().commandId();
        assertThat(commandId).isNotBlank();
        assertThat(response.command().documentName()).isEqualTo("AWS-RunShellScript");
        assertThat(response.command().instanceIds()).containsExactly(COMMAND_INSTANCE_ID);
        assertThat(response.command().status()).isEqualTo(CommandStatus.IN_PROGRESS);

        GetCommandInvocationResponse invocation = ssm.getCommandInvocation(
                GetCommandInvocationRequest.builder()
                        .commandId(commandId)
                        .instanceId(COMMAND_INSTANCE_ID)
                        .build());
        assertThat(invocation.status()).isEqualTo(CommandInvocationStatus.PENDING);
        assertThat(invocation.standardOutputContent()).isEmpty();
    }

    @Test
    @Order(15)
    void listRunCommandsAndInvocations() {
        ListCommandsResponse commands = ssm.listCommands(
                ListCommandsRequest.builder().commandId(commandId).build());
        assertThat(commands.commands())
                .singleElement()
                .satisfies(command -> {
                    assertThat(command.commandId()).isEqualTo(commandId);
                    assertThat(command.instanceIds()).contains(COMMAND_INSTANCE_ID);
                    assertThat(command.status()).isEqualTo(CommandStatus.IN_PROGRESS);
                });

        ListCommandInvocationsResponse invocations = ssm.listCommandInvocations(
                ListCommandInvocationsRequest.builder()
                        .commandId(commandId)
                        .instanceId(COMMAND_INSTANCE_ID)
                        .build());
        assertThat(invocations.commandInvocations())
                .singleElement()
                .satisfies(invocation -> {
                    assertThat(invocation.commandId()).isEqualTo(commandId);
                    assertThat(invocation.instanceId()).isEqualTo(COMMAND_INSTANCE_ID);
                    assertThat(invocation.status()).isEqualTo(CommandInvocationStatus.PENDING);
                });
    }

    @Test
    @Order(16)
    void cancelCommandUpdatesInvocationStatus() {
        ssm.cancelCommand(CancelCommandRequest.builder()
                .commandId(commandId)
                .instanceIds(COMMAND_INSTANCE_ID)
                .build());

        GetCommandInvocationResponse invocation = ssm.getCommandInvocation(
                GetCommandInvocationRequest.builder()
                        .commandId(commandId)
                        .instanceId(COMMAND_INSTANCE_ID)
                        .build());
        assertThat(invocation.status()).isEqualTo(CommandInvocationStatus.CANCELLED);

        assertThat(ssm.listCommands(ListCommandsRequest.builder()
                        .instanceId(COMMAND_INSTANCE_ID)
                        .filters(commandFilter(CommandFilterKey.STATUS, "Cancelled"),
                                commandFilter(CommandFilterKey.DOCUMENT_NAME, "AWS-RunShellScript"))
                        .build()).commands())
                .extracting(Command::commandId)
                .contains(commandId);
        assertThat(ssm.listCommands(ListCommandsRequest.builder()
                        .commandId(commandId)
                        .filters(commandFilter(CommandFilterKey.EXECUTION_STAGE, "Executing"))
                        .build()).commands())
                .isEmpty();
        assertThat(ssm.listCommandInvocations(ListCommandInvocationsRequest.builder()
                        .commandId(commandId)
                        .filters(commandFilter(CommandFilterKey.STATUS, "Pending"))
                        .build()).commandInvocations())
                .isEmpty();
        assertThatThrownBy(() -> ssm.listCommandInvocations(ListCommandInvocationsRequest.builder()
                        .filters(commandFilter(CommandFilterKey.EXECUTION_STAGE, "Complete"))
                        .build()))
                .isInstanceOfSatisfying(SsmException.class, e -> {
                    assertThat(e.awsErrorDetails().errorCode()).isEqualTo("InvalidFilterKey");
                    assertThat(e.awsErrorDetails().errorMessage()).isEqualTo("The specified key isn't valid.");
                });
    }

    private static CommandFilter commandFilter(CommandFilterKey key, String value) {
        return CommandFilter.builder().key(key).value(value).build();
    }

    @Test
    @Order(17)
    void topLevelParameterArnHasParameterSlashAndAddressesTags() {
        String name = "sdk-test-arn-" + System.nanoTime();
        ssm.putParameter(PutParameterRequest.builder()
                .name(name)
                .value("v")
                .type(ParameterType.STRING)
                .build());
        try {
            String arn = ssm.getParameter(GetParameterRequest.builder().name(name).build()).parameter().arn();
            assertThat(arn).endsWith(":parameter/" + name);

            ssm.addTagsToResource(AddTagsToResourceRequest.builder()
                    .resourceType(ResourceTypeForTagging.PARAMETER)
                    .resourceId(arn)
                    .tags(tag -> tag.key("env").value("dev"))
                    .build());
            ListTagsForResourceResponse tags = ssm.listTagsForResource(ListTagsForResourceRequest.builder()
                    .resourceType(ResourceTypeForTagging.PARAMETER)
                    .resourceId(arn)
                    .build());
            assertThat(tags.tagList())
                    .singleElement()
                    .satisfies(tag -> {
                        assertThat(tag.key()).isEqualTo("env");
                        assertThat(tag.value()).isEqualTo("dev");
                    });
        } finally {
            ssm.deleteParameter(DeleteParameterRequest.builder().name(name).build());
        }
    }

    @Test
    void paginatorsFollowNextTokenForPathAndHistory() {
        String path = "/sdk-test/paging-" + UUID.randomUUID();
        List<String> names = List.of(path + "/p1", path + "/p2", path + "/p3", path + "/p4", path + "/p5");
        try {
            names.forEach(name -> ssm.putParameter(PutParameterRequest.builder()
                    .name(name).value("v1").type(ParameterType.STRING).overwrite(true).build()));
            for (int version = 2; version <= 3; version++) {
                ssm.putParameter(PutParameterRequest.builder()
                        .name(names.get(0)).value("v" + version).type(ParameterType.STRING).overwrite(true).build());
            }

            List<GetParametersByPathResponse> pathPages = ssm.getParametersByPathPaginator(
                    GetParametersByPathRequest.builder().path(path).maxResults(2).build()).stream().toList();
            assertThat(pathPages).hasSize(3).allSatisfy(page -> assertThat(page.parameters()).hasSizeLessThanOrEqualTo(2));
            assertThat(pathPages.stream().flatMap(page -> page.parameters().stream()).map(p -> p.name()).toList())
                    .containsExactlyInAnyOrderElementsOf(names);

            List<GetParameterHistoryResponse> historyPages = ssm.getParameterHistoryPaginator(
                    GetParameterHistoryRequest.builder().name(names.get(0)).maxResults(1).build()).stream().toList();
            assertThat(historyPages).hasSize(3).allSatisfy(page -> assertThat(page.parameters()).hasSize(1));
            assertThat(historyPages.stream().flatMap(page -> page.parameters().stream()).map(p -> p.version())
                    .toList()).containsExactly(1L, 2L, 3L);
        } finally {
            ssm.deleteParameters(DeleteParametersRequest.builder().names(names).build());
        }
    }

    @Test
    void serviceSettingIsAddressableByItsArn() {
        String settingId = "/ssm/parameter-store/high-throughput-enabled";
        ServiceSetting original = ssm.getServiceSetting(GetServiceSettingRequest.builder().settingId(settingId).build())
                .serviceSetting();
        String arn = original.arn();
        assertThat(arn).endsWith(":servicesetting" + settingId);
        try {
            ssm.updateServiceSetting(UpdateServiceSettingRequest.builder()
                    .settingId(arn).settingValue("true").build());

            ServiceSetting setting = ssm.getServiceSetting(GetServiceSettingRequest.builder().settingId(arn).build())
                    .serviceSetting();
            assertThat(setting.settingId()).isEqualTo(settingId);
            assertThat(setting.arn()).isEqualTo(arn);
            assertThat(setting.settingValue()).isEqualTo("true");
            assertThat(setting.status()).isEqualTo("Customized");
        } finally {
            if ("Customized".equals(original.status())) {
                ssm.updateServiceSetting(UpdateServiceSettingRequest.builder()
                        .settingId(settingId).settingValue(original.settingValue()).build());
            } else {
                ssm.resetServiceSetting(ResetServiceSettingRequest.builder().settingId(arn).build());
            }
        }
    }
}

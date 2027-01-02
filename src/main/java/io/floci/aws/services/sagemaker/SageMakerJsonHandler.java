package io.floci.aws.services.sagemaker;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

@ApplicationScoped
public class SageMakerJsonHandler {
    private final SageMakerService service;
    private final SageMakerDomainService domainService;
    private final SageMakerAsyncInference asyncInference;
    private final SageMakerProcessingService processingService;
    private final SageMakerTransformService transformService;

    @Inject
    public SageMakerJsonHandler(SageMakerService service, SageMakerDomainService domainService,
                                SageMakerAsyncInference asyncInference,
                                SageMakerProcessingService processingService,
                                SageMakerTransformService transformService) {
        this.service = service;
        this.domainService = domainService;
        this.asyncInference = asyncInference;
        this.processingService = processingService;
        this.transformService = transformService;
    }

    public Response handle(String action, JsonNode request, String region) {
        Object entity = switch (action) {
            case "CreateModel" -> service.createModel(request, region);
            case "DescribeModel" -> service.describeModel(request, region);
            case "DeleteModel" -> service.deleteModel(request, region);
            case "ListModels" -> service.listModels(request, region);
            case "CreateEndpointConfig" -> service.createEndpointConfig(request, region);
            case "DescribeEndpointConfig" -> service.describeEndpointConfig(request, region);
            case "DeleteEndpointConfig" -> service.deleteEndpointConfig(request, region);
            case "ListEndpointConfigs" -> service.listEndpointConfigs(request, region);
            case "CreateEndpoint" -> started(service.createEndpoint(request, region), request, region);
            case "DescribeEndpoint" -> service.describeEndpoint(request, region);
            case "DeleteEndpoint" -> service.deleteEndpoint(request, region);
            case "ListEndpoints" -> service.listEndpoints(request, region);
            case "UpdateEndpoint" -> started(service.updateEndpoint(request, region), request, region);
            case "CreateTrainingJob" -> service.createTrainingJob(request, region);
            case "DescribeTrainingJob" -> service.describeTrainingJob(request, region);
            case "ListTrainingJobs" -> service.listTrainingJobs(request, region);
            case "StopTrainingJob" -> service.stopTrainingJob(request, region);
            case "CreateProcessingJob" -> processingService.createProcessingJob(request, region);
            case "DescribeProcessingJob" -> processingService.describeProcessingJob(request, region);
            case "ListProcessingJobs" -> processingService.listProcessingJobs(request, region);
            case "StopProcessingJob" -> processingService.stopProcessingJob(request, region);
            case "CreateTransformJob" -> transformService.createTransformJob(request, region);
            case "DescribeTransformJob" -> transformService.describeTransformJob(request, region);
            case "ListTransformJobs" -> transformService.listTransformJobs(request, region);
            case "StopTransformJob" -> transformService.stopTransformJob(request, region);
            case "CreateDomain" -> domainService.createDomain(request, region);
            case "DescribeDomain" -> domainService.describeDomain(request, region);
            case "ListDomains" -> domainService.listDomains(request, region);
            case "UpdateDomain" -> domainService.updateDomain(request, region);
            case "DeleteDomain" -> domainService.deleteDomain(request, region);
            case "CreateUserProfile" -> domainService.createUserProfile(request, region);
            case "DescribeUserProfile" -> domainService.describeUserProfile(request, region);
            case "ListUserProfiles" -> domainService.listUserProfiles(request, region);
            case "UpdateUserProfile" -> domainService.updateUserProfile(request, region);
            case "DeleteUserProfile" -> domainService.deleteUserProfile(request, region);
            case "AddTags", "ListTags", "DeleteTags" -> handleTags(action, request, region);
            default -> throw SageMakerService.validation("Action " + action + " is not supported");
        };
        return Response.ok(entity).build();
    }

    private ObjectNode handleTags(String action, JsonNode request, String region) {
        String arn = SageMakerService.text(request, "ResourceArn");
        boolean domain = domainService.supportsArn(arn);
        boolean processingJob = processingService.supportsArn(arn);
        boolean transformJob = transformService.supportsArn(arn);
        return switch (action) {
            case "AddTags" -> domain ? domainService.addTags(request, region)
                    : processingJob ? processingService.addTags(request, region)
                    : transformJob ? transformService.addTags(request, region) : service.addTags(request);
            case "ListTags" -> domain ? domainService.listTags(request, region)
                    : processingJob ? processingService.listTags(request, region)
                    : transformJob ? transformService.listTags(request, region) : service.listTags(request);
            default -> domain ? domainService.deleteTags(request, region)
                    : processingJob ? processingService.deleteTags(request, region)
                    : transformJob ? transformService.deleteTags(request, region) : service.deleteTags(request);
        };
    }

    private ObjectNode started(ObjectNode answer, JsonNode request, String region) {
        asyncInference.sendTestNotifications(region, SageMakerService.text(request, "EndpointName"));
        return answer;
    }
}

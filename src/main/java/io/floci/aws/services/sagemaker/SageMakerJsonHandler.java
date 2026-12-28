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

    @Inject
    public SageMakerJsonHandler(SageMakerService service, SageMakerDomainService domainService,
                                SageMakerAsyncInference asyncInference) {
        this.service = service;
        this.domainService = domainService;
        this.asyncInference = asyncInference;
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
            case "AddTags" -> domainService.supportsArn(SageMakerService.text(request, "ResourceArn"))
                    ? domainService.addTags(request, region) : service.addTags(request);
            case "ListTags" -> domainService.supportsArn(SageMakerService.text(request, "ResourceArn"))
                    ? domainService.listTags(request, region) : service.listTags(request);
            case "DeleteTags" -> domainService.supportsArn(SageMakerService.text(request, "ResourceArn"))
                    ? domainService.deleteTags(request, region) : service.deleteTags(request);
            default -> throw SageMakerService.validation("Action " + action + " is not supported");
        };
        return Response.ok(entity).build();
    }

    private ObjectNode started(ObjectNode answer, JsonNode request, String region) {
        asyncInference.sendTestNotifications(region, SageMakerService.text(request, "EndpointName"));
        return answer;
    }
}

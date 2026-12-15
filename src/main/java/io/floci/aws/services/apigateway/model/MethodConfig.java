package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@JsonIgnoreProperties(ignoreUnknown = true)
@RegisterForReflection
public class MethodConfig {

    private String httpMethod;
    private String operationName;
    private String authorizationType;
    private String authorizerId;
    private List<String> authorizationScopes = new ArrayList<>();
    private String requestValidatorId;
    private boolean apiKeyRequired;
    private Map<String, Boolean> requestParameters = new HashMap<>();
    private Map<String, String> requestModels = new HashMap<>();
    private Map<String, MethodResponse> methodResponses = new ConcurrentHashMap<>();
    private Integration methodIntegration;

    public String getHttpMethod() { return httpMethod; }
    public void setHttpMethod(String httpMethod) { this.httpMethod = httpMethod; }

    public String getOperationName() { return operationName; }
    public void setOperationName(String operationName) { this.operationName = operationName; }

    public String getAuthorizationType() { return authorizationType; }
    public void setAuthorizationType(String authorizationType) { this.authorizationType = authorizationType; }

    public String getAuthorizerId() { return authorizerId; }
    public void setAuthorizerId(String authorizerId) { this.authorizerId = authorizerId; }

    public List<String> getAuthorizationScopes() { return authorizationScopes; }
    public void setAuthorizationScopes(List<String> authorizationScopes) {
        this.authorizationScopes = authorizationScopes != null ? new ArrayList<>(authorizationScopes) : new ArrayList<>();
    }

    public String getRequestValidatorId() { return requestValidatorId; }
    public void setRequestValidatorId(String requestValidatorId) { this.requestValidatorId = requestValidatorId; }

    public boolean isApiKeyRequired() { return apiKeyRequired; }
    public void setApiKeyRequired(boolean apiKeyRequired) { this.apiKeyRequired = apiKeyRequired; }

    public Map<String, String> getRequestModels() { return requestModels; }
    public void setRequestModels(Map<String, String> requestModels) {
        this.requestModels = requestModels != null ? requestModels : new HashMap<>();
    }

    public Map<String, Boolean> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(Map<String, Boolean> requestParameters) {
        this.requestParameters = requestParameters != null ? requestParameters : new HashMap<>();
    }

    public Map<String, MethodResponse> getMethodResponses() { return methodResponses; }
    public void setMethodResponses(Map<String, MethodResponse> methodResponses) {
        this.methodResponses = methodResponses != null ? new ConcurrentHashMap<>(methodResponses) : new ConcurrentHashMap<>();
    }

    public Integration getMethodIntegration() { return methodIntegration; }
    public void setMethodIntegration(Integration methodIntegration) { this.methodIntegration = methodIntegration; }
}

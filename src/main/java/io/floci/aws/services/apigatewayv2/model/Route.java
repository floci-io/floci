package io.floci.aws.services.apigatewayv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Route {
    private String routeId;
    private String routeKey;
    private String authorizationType; // NONE, AWS_IAM, CUSTOM, JWT
    private String authorizerId;
    private List<String> authorizationScopes;
    private String target; // integrations/{integrationId}
    private String routeResponseSelectionExpression;
    /** The request parameters the route declares, by their key, such as {@code route.request.querystring.id}. */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Map<String, ParameterConstraints> requestParameters;

    public Route() {}

    public String getRouteId() { return routeId; }
    public void setRouteId(String routeId) { this.routeId = routeId; }

    public String getRouteKey() { return routeKey; }
    public void setRouteKey(String routeKey) { this.routeKey = routeKey; }

    public String getAuthorizationType() { return authorizationType; }
    public void setAuthorizationType(String authorizationType) { this.authorizationType = authorizationType; }

    public String getAuthorizerId() { return authorizerId; }
    public void setAuthorizerId(String authorizerId) { this.authorizerId = authorizerId; }

    public List<String> getAuthorizationScopes() { return authorizationScopes; }
    public void setAuthorizationScopes(List<String> authorizationScopes) { this.authorizationScopes = authorizationScopes; }

    public String getTarget() { return target; }
    public void setTarget(String target) { this.target = target; }

    public String getRouteResponseSelectionExpression() { return routeResponseSelectionExpression; }
    public void setRouteResponseSelectionExpression(String routeResponseSelectionExpression) { this.routeResponseSelectionExpression = routeResponseSelectionExpression; }

    public Map<String, ParameterConstraints> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(Map<String, ParameterConstraints> requestParameters) {
        this.requestParameters = requestParameters;
    }

    /** Whether a request must carry the parameter; null when the route does not say. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record ParameterConstraints(Boolean required) {}
}

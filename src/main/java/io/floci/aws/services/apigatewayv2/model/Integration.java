package io.floci.aws.services.apigatewayv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Integration {
    private String integrationId;
    private String description;
    private String integrationType; // AWS_PROXY, HTTP_PROXY
    private String integrationSubtype;
    private String passthroughBehavior;
    private String contentHandlingStrategy;
    private String connectionType; // INTERNET, VPC_LINK
    private String integrationUri;
    private String payloadFormatVersion; // 1.0, 2.0
    private String integrationMethod;
    private int timeoutInMillis;
    private Map<String, String> requestTemplates;
    private Map<String, String> responseTemplates;
    private String templateSelectionExpression;
    private Map<String, String> requestParameters;
    private Map<String, Map<String, String>> responseParameters;
    private String connectionId;
    private TlsConfig tlsConfig;

    private String credentialsArn;

    public Integration() {}

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TlsConfig {
        private String serverNameToVerify;

        public TlsConfig() {}

        public TlsConfig(String serverNameToVerify) {
            this.serverNameToVerify = serverNameToVerify;
        }

        public String getServerNameToVerify() { return serverNameToVerify; }
        public void setServerNameToVerify(String serverNameToVerify) { this.serverNameToVerify = serverNameToVerify; }
    }

    public String getCredentialsArn() { return credentialsArn; }
    public void setCredentialsArn(String credentialsArn) { this.credentialsArn = credentialsArn; }

    /** Shallow copy. Add new fields here so callers like {@code withResolvedUri} keep them. */
    public Integration(Integration src) {
        this.credentialsArn = src.credentialsArn;
        this.integrationId = src.integrationId;
        this.description = src.description;
        this.integrationType = src.integrationType;
        this.integrationSubtype = src.integrationSubtype;
        this.passthroughBehavior = src.passthroughBehavior;
        this.contentHandlingStrategy = src.contentHandlingStrategy;
        this.connectionType = src.connectionType;
        this.integrationUri = src.integrationUri;
        this.payloadFormatVersion = src.payloadFormatVersion;
        this.integrationMethod = src.integrationMethod;
        this.timeoutInMillis = src.timeoutInMillis;
        this.requestTemplates = src.requestTemplates;
        this.responseTemplates = src.responseTemplates;
        this.templateSelectionExpression = src.templateSelectionExpression;
        this.requestParameters = src.requestParameters;
        this.responseParameters = src.responseParameters;
        this.connectionId = src.connectionId;
        this.tlsConfig = src.tlsConfig;
    }

    public String getIntegrationId() { return integrationId; }
    public void setIntegrationId(String integrationId) { this.integrationId = integrationId; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public String getIntegrationType() { return integrationType; }
    public void setIntegrationType(String integrationType) { this.integrationType = integrationType; }

    public String getIntegrationSubtype() { return integrationSubtype; }
    public void setIntegrationSubtype(String integrationSubtype) { this.integrationSubtype = integrationSubtype; }

    public String getPassthroughBehavior() { return passthroughBehavior; }
    public void setPassthroughBehavior(String passthroughBehavior) { this.passthroughBehavior = passthroughBehavior; }

    public String getContentHandlingStrategy() { return contentHandlingStrategy; }
    public void setContentHandlingStrategy(String contentHandlingStrategy) { this.contentHandlingStrategy = contentHandlingStrategy; }

    public String getConnectionType() { return connectionType; }
    public void setConnectionType(String connectionType) { this.connectionType = connectionType; }

    public String getIntegrationUri() { return integrationUri; }
    public void setIntegrationUri(String integrationUri) { this.integrationUri = integrationUri; }

    public String getPayloadFormatVersion() { return payloadFormatVersion; }
    public void setPayloadFormatVersion(String payloadFormatVersion) { this.payloadFormatVersion = payloadFormatVersion; }

    public String getIntegrationMethod() { return integrationMethod; }
    public void setIntegrationMethod(String integrationMethod) { this.integrationMethod = integrationMethod; }

    public int getTimeoutInMillis() { return timeoutInMillis; }
    public void setTimeoutInMillis(int timeoutInMillis) { this.timeoutInMillis = timeoutInMillis; }

    public Map<String, String> getRequestTemplates() { return requestTemplates; }
    public void setRequestTemplates(Map<String, String> requestTemplates) { this.requestTemplates = requestTemplates; }

    public Map<String, String> getResponseTemplates() { return responseTemplates; }
    public void setResponseTemplates(Map<String, String> responseTemplates) { this.responseTemplates = responseTemplates; }

    public String getTemplateSelectionExpression() { return templateSelectionExpression; }
    public void setTemplateSelectionExpression(String templateSelectionExpression) { this.templateSelectionExpression = templateSelectionExpression; }

    public Map<String, String> getRequestParameters() { return requestParameters; }
    public void setRequestParameters(Map<String, String> requestParameters) { this.requestParameters = requestParameters; }

    public Map<String, Map<String, String>> getResponseParameters() { return responseParameters; }
    public void setResponseParameters(Map<String, Map<String, String>> responseParameters) { this.responseParameters = responseParameters; }

    public String getConnectionId() { return connectionId; }
    public void setConnectionId(String connectionId) { this.connectionId = connectionId; }

    public TlsConfig getTlsConfig() { return tlsConfig; }
    public void setTlsConfig(TlsConfig tlsConfig) { this.tlsConfig = tlsConfig; }
}

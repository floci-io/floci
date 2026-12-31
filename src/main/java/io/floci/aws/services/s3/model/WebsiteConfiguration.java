package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

@RegisterForReflection
public class WebsiteConfiguration {
    private String indexDocument;
    private String errorDocument;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private RedirectAllRequestsTo redirectAllRequestsTo;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private List<WebsiteRoutingRule> routingRules;

    public WebsiteConfiguration() {}

    public WebsiteConfiguration(String indexDocument, String errorDocument) {
        this.indexDocument = indexDocument;
        this.errorDocument = errorDocument;
    }

    public WebsiteConfiguration(RedirectAllRequestsTo redirectAllRequestsTo) {
        this.redirectAllRequestsTo = redirectAllRequestsTo;
    }

    public String getIndexDocument() { return indexDocument; }
    public void setIndexDocument(String indexDocument) { this.indexDocument = indexDocument; }

    public String getErrorDocument() { return errorDocument; }
    public void setErrorDocument(String errorDocument) { this.errorDocument = errorDocument; }

    public RedirectAllRequestsTo getRedirectAllRequestsTo() { return redirectAllRequestsTo; }
    public void setRedirectAllRequestsTo(RedirectAllRequestsTo redirectAllRequestsTo) { this.redirectAllRequestsTo = redirectAllRequestsTo; }

    public List<WebsiteRoutingRule> getRoutingRules() { return routingRules; }
    public void setRoutingRules(List<WebsiteRoutingRule> routingRules) { this.routingRules = routingRules; }
}

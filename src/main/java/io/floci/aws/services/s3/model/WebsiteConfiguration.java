package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class WebsiteConfiguration {
    private String indexDocument;
    private String errorDocument;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private RedirectAllRequestsTo redirectAllRequestsTo;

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
}

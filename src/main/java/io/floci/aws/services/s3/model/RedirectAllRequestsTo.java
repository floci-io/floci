package io.floci.aws.services.s3.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class RedirectAllRequestsTo {
    private String hostName;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String protocol;

    public RedirectAllRequestsTo() {}

    public RedirectAllRequestsTo(String hostName, String protocol) {
        this.hostName = hostName;
        this.protocol = protocol;
    }

    public String getHostName() { return hostName; }
    public void setHostName(String hostName) { this.hostName = hostName; }

    public String getProtocol() { return protocol; }
    public void setProtocol(String protocol) { this.protocol = protocol; }
}

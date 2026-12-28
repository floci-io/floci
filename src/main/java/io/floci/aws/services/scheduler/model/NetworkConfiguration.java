package io.floci.aws.services.scheduler.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
public class NetworkConfiguration {

    private AwsVpcConfiguration awsvpcConfiguration;

    @JsonProperty("awsvpcConfiguration")
    public AwsVpcConfiguration getAwsvpcConfiguration() { return awsvpcConfiguration; }
    public void setAwsvpcConfiguration(AwsVpcConfiguration awsvpcConfiguration) { this.awsvpcConfiguration = awsvpcConfiguration; }
}

package io.floci.aws.services.kinesisanalytics.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;

/** The subnets and security groups an application is given, by the ID the application's version gave them. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public record VpcConfiguration(String id, String vpcId, List<String> subnetIds, List<String> securityGroupIds) {
}

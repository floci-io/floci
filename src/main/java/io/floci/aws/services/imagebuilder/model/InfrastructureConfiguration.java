package io.floci.aws.services.imagebuilder.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** Stored EC2 Image Builder infrastructure configuration. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record InfrastructureConfiguration(
        String arn,
        String name,
        String description,
        List<String> instanceTypes,
        String instanceProfileName,
        List<String> securityGroupIds,
        String subnetId,
        Map<String, Object> logging,
        String keyPair,
        Boolean terminateInstanceOnFailure,
        Boolean terminateInstanceOnCompletion,
        String parentInstance,
        String snsTopicArn,
        String dateCreated,
        String dateUpdated,
        Map<String, String> resourceTags,
        Map<String, Object> instanceMetadataOptions,
        Map<String, Object> placement,
        Map<String, String> tags,
        String region) {

    public InfrastructureConfiguration withTags(Map<String, String> updatedTags) {
        return new InfrastructureConfiguration(
                arn, name, description, instanceTypes, instanceProfileName, securityGroupIds, subnetId,
                logging, keyPair, terminateInstanceOnFailure, terminateInstanceOnCompletion, parentInstance,
                snsTopicArn, dateCreated, dateUpdated, resourceTags, instanceMetadataOptions, placement,
                updatedTags, region);
    }

    public InfrastructureConfiguration withUpdatedFields(
            String newDescription,
            List<String> newInstanceTypes,
            String newInstanceProfileName,
            List<String> newSecurityGroupIds,
            String newSubnetId,
            Map<String, Object> newLogging,
            String newKeyPair,
            Boolean newTerminateInstanceOnFailure,
            Boolean newTerminateInstanceOnCompletion,
            String newParentInstance,
            String newSnsTopicArn,
            String newDateUpdated,
            Map<String, String> newResourceTags,
            Map<String, Object> newInstanceMetadataOptions,
            Map<String, Object> newPlacement) {
        return new InfrastructureConfiguration(
                arn, name, newDescription, newInstanceTypes, newInstanceProfileName, newSecurityGroupIds,
                newSubnetId, newLogging, newKeyPair, newTerminateInstanceOnFailure,
                newTerminateInstanceOnCompletion, newParentInstance, newSnsTopicArn, dateCreated,
                newDateUpdated, newResourceTags, newInstanceMetadataOptions, newPlacement, tags, region);
    }
}

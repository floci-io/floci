package io.floci.aws.services.imagebuilder.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.Map;

/** Stored EC2 Image Builder component: one build of one version. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record Component(
        String arn,
        String name,
        String version,
        String description,
        String changeDescription,
        String type,
        String platform,
        List<String> supportedOsVersions,
        List<ComponentParameter> parameters,
        String owner,
        String data,
        String kmsKeyId,
        String dateCreated,
        Map<String, String> tags,
        String region) {

    public Component withTags(Map<String, String> updatedTags) {
        return new Component(arn, name, version, description, changeDescription, type, platform, supportedOsVersions,
                parameters, owner, data, kmsKeyId, dateCreated, updatedTags, region);
    }
}

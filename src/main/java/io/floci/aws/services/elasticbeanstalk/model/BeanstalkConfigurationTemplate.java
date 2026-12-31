package io.floci.aws.services.elasticbeanstalk.model;

import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A saved configuration of an application: the platform and the option settings an environment can start from. */
@RegisterForReflection
public record BeanstalkConfigurationTemplate(String applicationName, String templateName, String description,
                                             String solutionStackName, String platformArn,
                                             List<ConfigurationOptionSetting> optionSettings,
                                             Map<String, String> tags, Instant dateCreated, Instant dateUpdated) {

    public BeanstalkConfigurationTemplate {
        optionSettings = optionSettings == null ? List.of() : List.copyOf(optionSettings);
        tags = tags == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(tags));
    }

    public BeanstalkConfigurationTemplate withSettings(String newDescription,
                                                       List<ConfigurationOptionSetting> newSettings, Instant updated) {
        return new BeanstalkConfigurationTemplate(applicationName, templateName, newDescription, solutionStackName,
                platformArn, newSettings, tags, dateCreated, updated);
    }

    public BeanstalkConfigurationTemplate withTags(Map<String, String> newTags) {
        return new BeanstalkConfigurationTemplate(applicationName, templateName, description, solutionStackName,
                platformArn, optionSettings, newTags, dateCreated, dateUpdated);
    }
}

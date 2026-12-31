package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.services.elasticbeanstalk.model.BeanstalkConfigurationTemplate;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** The option settings of a configuration template or of an environment, whose other name is null. */
record ConfigurationSettings(String applicationName, String templateName, String environmentName, String description,
                             String solutionStackName, String platformArn, Instant dateCreated, Instant dateUpdated,
                             List<ConfigurationOptionSetting> optionSettings) {

    static ConfigurationSettings of(BeanstalkConfigurationTemplate template) {
        return new ConfigurationSettings(template.applicationName(), template.templateName(), null,
                template.description(), template.solutionStackName(), template.platformArn(), template.dateCreated(),
                template.dateUpdated(), template.optionSettings());
    }

    static ConfigurationSettings of(BeanstalkEnvironment environment) {
        return new ConfigurationSettings(environment.getApplicationName(), null, environment.getEnvironmentName(),
                environment.getDescription(), environment.getSolutionStackName(), environment.getPlatformArn(),
                environment.getDateCreated(), environment.getDateUpdated(),
                List.copyOf(environment.getOptionSettings()));
    }

    /** {@code settings} without the options of {@code removed}, and with those of {@code changed} in their place. */
    static List<ConfigurationOptionSetting> merged(List<ConfigurationOptionSetting> settings,
                                                   List<ConfigurationOptionSetting> changed,
                                                   List<ConfigurationOptionSetting> removed) {
        List<ConfigurationOptionSetting> merged = new ArrayList<>(settings);
        removed.forEach(option -> merged.removeIf(setting -> sameOption(setting, option)));
        for (ConfigurationOptionSetting change : changed) {
            merged.removeIf(setting -> sameOption(setting, change));
            merged.add(change);
        }
        return merged;
    }

    private static boolean sameOption(ConfigurationOptionSetting one, ConfigurationOptionSetting other) {
        return Objects.equals(one.getNamespace(), other.getNamespace())
                && Objects.equals(one.getOptionName(), other.getOptionName())
                && Objects.equals(one.getResourceName(), other.getResourceName());
    }
}

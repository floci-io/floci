package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class CreateEnvironmentRequest {

    // Name is URI-bound in the real MWAA API (PUT /environments/{Name}); kept here only
    // in case a caller also echoes it in the body, which is ignored in favor of the path param.
    @JsonProperty("Name")
    private String name;

    @JsonProperty("ExecutionRoleArn")
    private String executionRoleArn;

    @JsonProperty("KmsKey")
    private String kmsKey;

    @JsonProperty("EndpointManagement")
    private String endpointManagement;

    @JsonProperty("SourceBucketArn")
    private String sourceBucketArn;

    @JsonProperty("DagS3Path")
    private String dagS3Path;

    @JsonProperty("PluginsS3Path")
    private String pluginsS3Path;

    @JsonProperty("PluginsS3ObjectVersion")
    private String pluginsS3ObjectVersion;

    @JsonProperty("RequirementsS3Path")
    private String requirementsS3Path;

    @JsonProperty("RequirementsS3ObjectVersion")
    private String requirementsS3ObjectVersion;

    @JsonProperty("StartupScriptS3Path")
    private String startupScriptS3Path;

    @JsonProperty("StartupScriptS3ObjectVersion")
    private String startupScriptS3ObjectVersion;

    @JsonProperty("NetworkConfiguration")
    private NetworkConfiguration networkConfiguration;

    @JsonProperty("LoggingConfiguration")
    private LoggingConfiguration loggingConfiguration;

    @JsonProperty("AirflowConfigurationOptions")
    private Map<String, String> airflowConfigurationOptions;

    @JsonProperty("EnvironmentClass")
    private String environmentClass;

    @JsonProperty("AirflowVersion")
    private String airflowVersion;

    @JsonProperty("IdentityCenterConfiguration")
    private IdentityCenterConfiguration identityCenterConfiguration;

    @JsonProperty("Teams")
    private Map<String, TeamConfig> teams;

    @JsonProperty("WebserverAccessMode")
    private String webserverAccessMode;

    @JsonProperty("MaxWorkers")
    private Integer maxWorkers;

    @JsonProperty("MinWorkers")
    private Integer minWorkers;

    @JsonProperty("Schedulers")
    private Integer schedulers;

    @JsonProperty("MinWebservers")
    private Integer minWebservers;

    @JsonProperty("MaxWebservers")
    private Integer maxWebservers;

    @JsonProperty("WeeklyMaintenanceWindowStart")
    private String weeklyMaintenanceWindowStart;

    @JsonProperty("Tags")
    private Map<String, String> tags;

    public CreateEnvironmentRequest() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getExecutionRoleArn() { return executionRoleArn; }
    public void setExecutionRoleArn(String executionRoleArn) { this.executionRoleArn = executionRoleArn; }

    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }

    public String getEndpointManagement() { return endpointManagement; }
    public void setEndpointManagement(String endpointManagement) { this.endpointManagement = endpointManagement; }

    public String getSourceBucketArn() { return sourceBucketArn; }
    public void setSourceBucketArn(String sourceBucketArn) { this.sourceBucketArn = sourceBucketArn; }

    public String getDagS3Path() { return dagS3Path; }
    public void setDagS3Path(String dagS3Path) { this.dagS3Path = dagS3Path; }

    public String getPluginsS3Path() { return pluginsS3Path; }
    public void setPluginsS3Path(String pluginsS3Path) { this.pluginsS3Path = pluginsS3Path; }

    public String getPluginsS3ObjectVersion() { return pluginsS3ObjectVersion; }
    public void setPluginsS3ObjectVersion(String pluginsS3ObjectVersion) {
        this.pluginsS3ObjectVersion = pluginsS3ObjectVersion;
    }

    public String getRequirementsS3Path() { return requirementsS3Path; }
    public void setRequirementsS3Path(String requirementsS3Path) { this.requirementsS3Path = requirementsS3Path; }

    public String getRequirementsS3ObjectVersion() { return requirementsS3ObjectVersion; }
    public void setRequirementsS3ObjectVersion(String requirementsS3ObjectVersion) {
        this.requirementsS3ObjectVersion = requirementsS3ObjectVersion;
    }

    public String getStartupScriptS3Path() { return startupScriptS3Path; }
    public void setStartupScriptS3Path(String startupScriptS3Path) { this.startupScriptS3Path = startupScriptS3Path; }

    public String getStartupScriptS3ObjectVersion() { return startupScriptS3ObjectVersion; }
    public void setStartupScriptS3ObjectVersion(String startupScriptS3ObjectVersion) {
        this.startupScriptS3ObjectVersion = startupScriptS3ObjectVersion;
    }

    public NetworkConfiguration getNetworkConfiguration() { return networkConfiguration; }
    public void setNetworkConfiguration(NetworkConfiguration networkConfiguration) { this.networkConfiguration = networkConfiguration; }

    public LoggingConfiguration getLoggingConfiguration() { return loggingConfiguration; }
    public void setLoggingConfiguration(LoggingConfiguration loggingConfiguration) { this.loggingConfiguration = loggingConfiguration; }

    public Map<String, String> getAirflowConfigurationOptions() { return airflowConfigurationOptions; }
    public void setAirflowConfigurationOptions(Map<String, String> airflowConfigurationOptions) { this.airflowConfigurationOptions = airflowConfigurationOptions; }

    public String getEnvironmentClass() { return environmentClass; }
    public void setEnvironmentClass(String environmentClass) { this.environmentClass = environmentClass; }

    public String getAirflowVersion() { return airflowVersion; }
    public void setAirflowVersion(String airflowVersion) { this.airflowVersion = airflowVersion; }

    public String getWebserverAccessMode() { return webserverAccessMode; }
    public void setWebserverAccessMode(String webserverAccessMode) { this.webserverAccessMode = webserverAccessMode; }

    public IdentityCenterConfiguration getIdentityCenterConfiguration() { return identityCenterConfiguration; }
    public void setIdentityCenterConfiguration(IdentityCenterConfiguration identityCenterConfiguration) {
        this.identityCenterConfiguration = identityCenterConfiguration;
    }

    public Map<String, TeamConfig> getTeams() { return teams; }
    public void setTeams(Map<String, TeamConfig> teams) { this.teams = teams; }

    public Integer getMaxWorkers() { return maxWorkers; }
    public void setMaxWorkers(Integer maxWorkers) { this.maxWorkers = maxWorkers; }

    public Integer getMinWorkers() { return minWorkers; }
    public void setMinWorkers(Integer minWorkers) { this.minWorkers = minWorkers; }

    public Integer getSchedulers() { return schedulers; }
    public void setSchedulers(Integer schedulers) { this.schedulers = schedulers; }

    public Integer getMinWebservers() { return minWebservers; }
    public void setMinWebservers(Integer minWebservers) { this.minWebservers = minWebservers; }

    public Integer getMaxWebservers() { return maxWebservers; }
    public void setMaxWebservers(Integer maxWebservers) { this.maxWebservers = maxWebservers; }

    public String getWeeklyMaintenanceWindowStart() { return weeklyMaintenanceWindowStart; }
    public void setWeeklyMaintenanceWindowStart(String weeklyMaintenanceWindowStart) { this.weeklyMaintenanceWindowStart = weeklyMaintenanceWindowStart; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }
}

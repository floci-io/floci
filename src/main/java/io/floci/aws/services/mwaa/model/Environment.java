package io.floci.aws.services.mwaa.model;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Environment {

    @JsonProperty("Name")
    private String name;

    @JsonProperty("Arn")
    private String arn;

    @JsonProperty("CreatedAt")
    @JsonFormat(shape = JsonFormat.Shape.NUMBER)
    private Instant createdAt;

    @JsonProperty("LastUpdate")
    private LastUpdate lastUpdate;

    @JsonProperty("Status")
    private EnvironmentStatus status;

    @JsonProperty("ExecutionRoleArn")
    private String executionRoleArn;

    @JsonProperty("KmsKey")
    private String kmsKey;

    @JsonProperty("EndpointManagement")
    private String endpointManagement;

    @JsonProperty("DatabaseVpcEndpointService")
    private String databaseVpcEndpointService;

    @JsonProperty("WebserverVpcEndpointService")
    private String webserverVpcEndpointService;

    @JsonProperty("AirflowVersion")
    private String airflowVersion;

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

    @JsonProperty("IdentityCenterConfiguration")
    private IdentityCenterConfiguration identityCenterConfiguration;

    @JsonProperty("Teams")
    private Map<String, TeamConfig> teams;

    @JsonProperty("WebserverAccessMode")
    private String webserverAccessMode;

    @JsonProperty("WebserverUrl")
    private String webserverUrl;

    @JsonProperty("EnvironmentClass")
    private String environmentClass;

    @JsonProperty("AirflowConfigurationOptions")
    private Map<String, String> airflowConfigurationOptions;

    @JsonProperty("Tags")
    private Map<String, String> tags;

    // Echo-only fields for SDK compatibility; meaningless under LocalExecutor (single worker,
    // no autoscaling), but round-tripped so SDKs/CLIs that read them back don't choke.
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

    @JsonIgnore
    private String accountId;

    @JsonIgnore
    private String dbContainerId;

    @JsonIgnore
    private String airflowContainerId;

    @JsonIgnore
    private String airflowInternalHost;

    @JsonIgnore
    private int airflowInternalPort;

    @JsonIgnore
    private int proxyPort;

    @JsonIgnore
    private String dbPassword;

    @JsonIgnore
    private String airflowAdminPassword;

    @JsonIgnore
    private String fernetKey;

    /** The settings the update in progress goes back to when it fails; null when none is in progress. */
    @JsonIgnore
    private Environment updatingFrom;

    /** The copy of the metadata database its containers' next start puts back; null when it starts on the one it has. */
    @JsonIgnore
    private String databaseSnapshot;
    /** The access key of the role's session the Airflow container was last handed; null for one started without. */
    @JsonIgnore
    private String executionRoleKeyId;
    @JsonIgnore
    private final List<EnvironmentStatus> unsentStatuses = new ArrayList<>();
    /** When the containers of the update in progress, or of going back from it, were started. */
    @JsonIgnore
    private Instant updateStartedAt;

    public Environment() {}

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public Instant getCreatedAt() { return createdAt; }
    public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

    public LastUpdate getLastUpdate() { return lastUpdate; }
    public void setLastUpdate(LastUpdate lastUpdate) { this.lastUpdate = lastUpdate; }

    public EnvironmentStatus getStatus() { return status; }
    public synchronized void setStatus(EnvironmentStatus status) {
        if (this.status != null && this.status != status) {
            unsentStatuses.add(status);
        }
        this.status = status;
    }

    /** Counts the status it has as a change too: that of a new environment, which reading a stored one is not. */
    public synchronized void announceStatus() {
        unsentStatuses.add(status);
    }

    /** The statuses it went through since this was last asked, in order. */
    public synchronized List<EnvironmentStatus> takeStatusChanges() {
        List<EnvironmentStatus> changes = List.copyOf(unsentStatuses);
        unsentStatuses.clear();
        return changes;
    }

    public String getExecutionRoleArn() { return executionRoleArn; }
    public void setExecutionRoleArn(String executionRoleArn) { this.executionRoleArn = executionRoleArn; }

    public String getAirflowVersion() { return airflowVersion; }
    public void setAirflowVersion(String airflowVersion) { this.airflowVersion = airflowVersion; }

    public String getKmsKey() { return kmsKey; }
    public void setKmsKey(String kmsKey) { this.kmsKey = kmsKey; }

    public String getEndpointManagement() { return endpointManagement; }
    public void setEndpointManagement(String endpointManagement) { this.endpointManagement = endpointManagement; }

    public String getDatabaseVpcEndpointService() { return databaseVpcEndpointService; }
    public void setDatabaseVpcEndpointService(String databaseVpcEndpointService) {
        this.databaseVpcEndpointService = databaseVpcEndpointService;
    }

    public String getWebserverVpcEndpointService() { return webserverVpcEndpointService; }
    public void setWebserverVpcEndpointService(String webserverVpcEndpointService) {
        this.webserverVpcEndpointService = webserverVpcEndpointService;
    }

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

    public String getWebserverAccessMode() { return webserverAccessMode; }
    public void setWebserverAccessMode(String webserverAccessMode) { this.webserverAccessMode = webserverAccessMode; }

    public IdentityCenterConfiguration getIdentityCenterConfiguration() { return identityCenterConfiguration; }
    public void setIdentityCenterConfiguration(IdentityCenterConfiguration identityCenterConfiguration) {
        this.identityCenterConfiguration = identityCenterConfiguration;
    }

    public Map<String, TeamConfig> getTeams() { return teams; }
    public void setTeams(Map<String, TeamConfig> teams) { this.teams = teams; }

    public String getWebserverUrl() { return webserverUrl; }
    public void setWebserverUrl(String webserverUrl) { this.webserverUrl = webserverUrl; }

    public String getEnvironmentClass() { return environmentClass; }
    public void setEnvironmentClass(String environmentClass) { this.environmentClass = environmentClass; }

    public Map<String, String> getAirflowConfigurationOptions() { return airflowConfigurationOptions; }
    public void setAirflowConfigurationOptions(Map<String, String> airflowConfigurationOptions) { this.airflowConfigurationOptions = airflowConfigurationOptions; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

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

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }

    public String getDbContainerId() { return dbContainerId; }
    public void setDbContainerId(String dbContainerId) { this.dbContainerId = dbContainerId; }

    public String getAirflowContainerId() { return airflowContainerId; }
    public void setAirflowContainerId(String airflowContainerId) { this.airflowContainerId = airflowContainerId; }

    public String getAirflowInternalHost() { return airflowInternalHost; }
    public void setAirflowInternalHost(String airflowInternalHost) { this.airflowInternalHost = airflowInternalHost; }

    public int getAirflowInternalPort() { return airflowInternalPort; }
    public void setAirflowInternalPort(int airflowInternalPort) { this.airflowInternalPort = airflowInternalPort; }

    public int getProxyPort() { return proxyPort; }
    public void setProxyPort(int proxyPort) { this.proxyPort = proxyPort; }

    public String getDbPassword() { return dbPassword; }
    public void setDbPassword(String dbPassword) { this.dbPassword = dbPassword; }

    public String getAirflowAdminPassword() { return airflowAdminPassword; }
    public void setAirflowAdminPassword(String airflowAdminPassword) { this.airflowAdminPassword = airflowAdminPassword; }

    public String getFernetKey() { return fernetKey; }
    public void setFernetKey(String fernetKey) { this.fernetKey = fernetKey; }

    public Environment getUpdatingFrom() { return updatingFrom; }
    public void setUpdatingFrom(Environment updatingFrom) { this.updatingFrom = updatingFrom; }

    public String getExecutionRoleKeyId() { return executionRoleKeyId; }
    public void setExecutionRoleKeyId(String executionRoleKeyId) { this.executionRoleKeyId = executionRoleKeyId; }

    public Instant getUpdateStartedAt() { return updateStartedAt; }
    public void setUpdateStartedAt(Instant updateStartedAt) { this.updateStartedAt = updateStartedAt; }

    public String getDatabaseSnapshot() { return databaseSnapshot; }
    public void setDatabaseSnapshot(String databaseSnapshot) { this.databaseSnapshot = databaseSnapshot; }

    /**
     * Takes over every setting UpdateEnvironment can change, as {@code other} has it, and the web server's endpoint
     * service, which comes and goes with the access mode.
     */
    public void copySettingsFrom(Environment other) {
        executionRoleArn = other.executionRoleArn;
        airflowVersion = other.airflowVersion;
        sourceBucketArn = other.sourceBucketArn;
        dagS3Path = other.dagS3Path;
        pluginsS3Path = other.pluginsS3Path;
        pluginsS3ObjectVersion = other.pluginsS3ObjectVersion;
        requirementsS3Path = other.requirementsS3Path;
        requirementsS3ObjectVersion = other.requirementsS3ObjectVersion;
        startupScriptS3Path = other.startupScriptS3Path;
        startupScriptS3ObjectVersion = other.startupScriptS3ObjectVersion;
        networkConfiguration = other.networkConfiguration;
        loggingConfiguration = other.loggingConfiguration;
        airflowConfigurationOptions = other.airflowConfigurationOptions;
        environmentClass = other.environmentClass;
        webserverAccessMode = other.webserverAccessMode;
        identityCenterConfiguration = other.identityCenterConfiguration;
        teams = other.teams;
        webserverVpcEndpointService = other.webserverVpcEndpointService;
        maxWorkers = other.maxWorkers;
        minWorkers = other.minWorkers;
        schedulers = other.schedulers;
        minWebservers = other.minWebservers;
        maxWebservers = other.maxWebservers;
        weeklyMaintenanceWindowStart = other.weeklyMaintenanceWindowStart;
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class LastUpdate {

        @JsonProperty("Status")
        private String status;

        @JsonProperty("CreatedAt")
        @JsonFormat(shape = JsonFormat.Shape.NUMBER)
        private Instant createdAt;

        @JsonProperty("Error")
        private UpdateError error;

        @JsonProperty("WorkerReplacementStrategy")
        private String workerReplacementStrategy;

        public LastUpdate() {}

        public LastUpdate(String status, Instant createdAt, String workerReplacementStrategy) {
            this.status = status;
            this.createdAt = createdAt;
            this.workerReplacementStrategy = workerReplacementStrategy;
        }

        public String getStatus() { return status; }
        public void setStatus(String status) { this.status = status; }

        public Instant getCreatedAt() { return createdAt; }
        public void setCreatedAt(Instant createdAt) { this.createdAt = createdAt; }

        public UpdateError getError() { return error; }
        public void setError(UpdateError error) { this.error = error; }

        public String getWorkerReplacementStrategy() { return workerReplacementStrategy; }
        public void setWorkerReplacementStrategy(String workerReplacementStrategy) {
            this.workerReplacementStrategy = workerReplacementStrategy;
        }
    }

    /** Why the last update failed. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record UpdateError(@JsonProperty("ErrorCode") String errorCode,
                              @JsonProperty("ErrorMessage") String errorMessage) {
    }
}

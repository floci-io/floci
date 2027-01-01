package io.floci.aws.services.lambda.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class LambdaFunction {

    public static final int MIN_MEMORY_MB = 128;
    public static final int MAX_MEMORY_MB = 10240;

    private String functionName;
    private String functionArn;
    private String accountId;
    private String runtime;
    private String role;
    private String handler;
    private String description;
    private int timeout = 3;
    private int memorySize = MIN_MEMORY_MB;
    private String state = "Active";
    private String stateReason;
    private String stateReasonCode;
    private long codeSizeBytes;
    private String packageType = "Zip";
    private String imageUri;
    private String resolvedImageUri;
    private List<String> imageConfigCommand;
    private List<String> imageConfigEntryPoint;
    private String imageConfigWorkingDirectory;
    private String codeLocalPath;
    private String s3Bucket;
    private String s3Key;
    /** The account whose bucket {@code s3Bucket} is, where another than the function's own deployed it from one. */
    private String s3BucketAccountId;
    private Map<String, String> environment = new HashMap<>();
    private volatile Map<String, String> tags = new HashMap<>();
    private List<Map<String, Object>> policies = new ArrayList<>();
    /**
     * The unique id the policy statements keep each role or user they name by, by the ARN they name it with, as IAM
     * reads them when a statement is added. Left out of a stored record when empty.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> policyPrincipalIds;
    private long lastModified;
    private String revisionId;
    /**
     * For a published version, the {@code revisionId} that {@code $LATEST} carried when this
     * version was cut. AWS does not publish a second version when nothing has changed since the
     * last one, and {@code $LATEST}'s revision is regenerated on every code and configuration
     * update, so matching it is exactly the "unchanged since" test (issue #2822). Null on
     * {@code $LATEST} itself, and on versions published before this was recorded.
     */
    private String sourceRevisionId;
    private String version = "$LATEST";
    private LambdaUrlConfig urlConfig;
    private Integer reservedConcurrentExecutions;
    private String recursiveLoop;
    private String updateRuntimeOn;
    private String runtimeVersionArn;
    private List<String> architectures;
    private int ephemeralStorageSize = 512;
    private String tracingMode = "PassThrough";
    private String deadLetterTargetArn;
    private List<String> layers = new ArrayList<>();
    private String kmsKeyArn;
    private Map<String, Object> vpcConfig;
    /**
     * Resolved at attach time from the first VpcConfig subnet. Response-only: the AWS model's
     * VpcConfigResponse carries VpcId, while the VpcConfig request shape does not.
     */
    private String vpcId;
    private String snapStartApplyOn = "None";
    private String logFormat = "Text";
    private String applicationLogLevel;
    private String systemLogLevel;
    private String logGroup;
    private List<LambdaFileSystemConfig> fileSystemConfigs = new ArrayList<>();
    private String codeSha256;
    /** ARN of the code signing configuration attached to this function's $LATEST, if any. */
    private String codeSigningConfigArn;
    /** Non-null only for durable functions: AWS requires ExecutionTimeout whenever DurableConfig is given. */
    private Integer durableExecutionTimeout;
    private Integer durableRetentionPeriodInDays;
    private String durableKmsKeyArn;

    /** Non-null only for hot-reload functions. Holds the Docker-host path bind-mounted into /var/task. */
    private String hotReloadHostPath;

    @JsonIgnore
    private volatile ContainerState containerState = ContainerState.COLD;

    public LambdaFunction() {
    }

    public String getFunctionName() { return functionName; }
    public void setFunctionName(String functionName) { this.functionName = functionName; }

    public String getAccountId() { return accountId; }
    public void setAccountId(String accountId) { this.accountId = accountId; }

    public String getFunctionArn() { return functionArn; }
    public void setFunctionArn(String functionArn) { this.functionArn = functionArn; }

    public String getRuntime() { return runtime; }
    public void setRuntime(String runtime) { this.runtime = runtime; }

    public String getRole() { return role; }
    public void setRole(String role) { this.role = role; }

    public String getHandler() { return handler; }
    public void setHandler(String handler) { this.handler = handler; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public int getTimeout() { return timeout; }
    public void setTimeout(int timeout) { this.timeout = timeout; }

    public int getMemorySize() { return memorySize; }
    public void setMemorySize(int memorySize) { this.memorySize = memorySize; }

    public String getState() { return state; }
    public void setState(String state) { this.state = state; }

    public String getStateReason() { return stateReason; }
    public void setStateReason(String stateReason) { this.stateReason = stateReason; }

    public String getStateReasonCode() { return stateReasonCode; }
    public void setStateReasonCode(String stateReasonCode) { this.stateReasonCode = stateReasonCode; }

    public long getCodeSizeBytes() { return codeSizeBytes; }
    public void setCodeSizeBytes(long codeSizeBytes) { this.codeSizeBytes = codeSizeBytes; }

    public String getPackageType() { return packageType; }
    public void setPackageType(String packageType) { this.packageType = packageType; }

    public String getImageUri() { return imageUri; }
    public void setImageUri(String imageUri) { this.imageUri = imageUri; }
    public String getResolvedImageUri() { return resolvedImageUri; }
    public void setResolvedImageUri(String resolvedImageUri) { this.resolvedImageUri = resolvedImageUri; }

    public List<String> getImageConfigCommand() { return imageConfigCommand; }
    public void setImageConfigCommand(List<String> imageConfigCommand) { this.imageConfigCommand = imageConfigCommand; }

    public List<String> getImageConfigEntryPoint() { return imageConfigEntryPoint; }
    public void setImageConfigEntryPoint(List<String> imageConfigEntryPoint) { this.imageConfigEntryPoint = imageConfigEntryPoint; }

    public String getImageConfigWorkingDirectory() { return imageConfigWorkingDirectory; }
    public void setImageConfigWorkingDirectory(String imageConfigWorkingDirectory) { this.imageConfigWorkingDirectory = imageConfigWorkingDirectory; }

    public String getCodeLocalPath() { return codeLocalPath; }
    public void setCodeLocalPath(String codeLocalPath) { this.codeLocalPath = codeLocalPath; }

    public String getS3Bucket() { return s3Bucket; }
    public void setS3Bucket(String s3Bucket) { this.s3Bucket = s3Bucket; }

    public String getS3Key() { return s3Key; }
    public void setS3Key(String s3Key) { this.s3Key = s3Key; }

    public String getS3BucketAccountId() { return s3BucketAccountId; }
    public void setS3BucketAccountId(String s3BucketAccountId) { this.s3BucketAccountId = s3BucketAccountId; }

    public Map<String, String> getEnvironment() { return environment; }
    public void setEnvironment(Map<String, String> environment) { this.environment = environment; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) { this.tags = tags; }

    public List<Map<String, Object>> getPolicies() { return policies; }
    public void setPolicies(List<Map<String, Object>> policies) { this.policies = policies; }

    public Map<String, String> getPolicyPrincipalIds() { return policyPrincipalIds; }
    public void setPolicyPrincipalIds(Map<String, String> policyPrincipalIds) {
        this.policyPrincipalIds = policyPrincipalIds;
    }

    public long getLastModified() { return lastModified; }
    public void setLastModified(long lastModified) { this.lastModified = lastModified; }

    public String getRevisionId() { return revisionId; }
    public String getSourceRevisionId() { return sourceRevisionId; }
    public void setSourceRevisionId(String sourceRevisionId) { this.sourceRevisionId = sourceRevisionId; }
    public void setRevisionId(String revisionId) { this.revisionId = revisionId; }

    public String getVersion() { return version; }
    public void setVersion(String version) { this.version = version; }

    public LambdaUrlConfig getUrlConfig() { return urlConfig; }
    public void setUrlConfig(LambdaUrlConfig urlConfig) { this.urlConfig = urlConfig; }

    public Integer getReservedConcurrentExecutions() { return reservedConcurrentExecutions; }
    public String getRecursiveLoop() { return recursiveLoop; }
    public void setRecursiveLoop(String recursiveLoop) { this.recursiveLoop = recursiveLoop; }
    public String getUpdateRuntimeOn() { return updateRuntimeOn; }
    public void setUpdateRuntimeOn(String updateRuntimeOn) { this.updateRuntimeOn = updateRuntimeOn; }
    public String getRuntimeVersionArn() { return runtimeVersionArn; }
    public void setRuntimeVersionArn(String runtimeVersionArn) { this.runtimeVersionArn = runtimeVersionArn; }
    public void setReservedConcurrentExecutions(Integer reservedConcurrentExecutions) { this.reservedConcurrentExecutions = reservedConcurrentExecutions; }

    public List<String> getArchitectures() { return architectures; }
    public void setArchitectures(List<String> architectures) { this.architectures = architectures; }

    public int getEphemeralStorageSize() { return ephemeralStorageSize; }
    public void setEphemeralStorageSize(int ephemeralStorageSize) { this.ephemeralStorageSize = ephemeralStorageSize; }

    public String getTracingMode() { return tracingMode; }
    public void setTracingMode(String tracingMode) { this.tracingMode = tracingMode; }

    public String getDeadLetterTargetArn() { return deadLetterTargetArn; }
    public void setDeadLetterTargetArn(String deadLetterTargetArn) { this.deadLetterTargetArn = deadLetterTargetArn; }

    public List<String> getLayers() { return layers; }
    public void setLayers(List<String> layers) { this.layers = layers; }

    public String getKmsKeyArn() { return kmsKeyArn; }
    public void setKmsKeyArn(String kmsKeyArn) { this.kmsKeyArn = kmsKeyArn; }

    public Map<String, Object> getVpcConfig() { return vpcConfig; }
    public void setVpcConfig(Map<String, Object> vpcConfig) { this.vpcConfig = vpcConfig; }

    public String getVpcId() { return vpcId; }
    public void setVpcId(String vpcId) { this.vpcId = vpcId; }

    public String getSnapStartApplyOn() { return snapStartApplyOn; }
    public void setSnapStartApplyOn(String snapStartApplyOn) { this.snapStartApplyOn = snapStartApplyOn; }

    public String getLogFormat() { return logFormat; }
    public void setLogFormat(String logFormat) { this.logFormat = logFormat; }

    public String getApplicationLogLevel() { return applicationLogLevel; }
    public void setApplicationLogLevel(String applicationLogLevel) { this.applicationLogLevel = applicationLogLevel; }

    /**
     * The level a JSON-format function logs at: its own, else INFO, as Lambda reports it. None under
     * Text, where log levels are refused.
     */
    public String applicationLogLevelOrDefault() {
        if (applicationLogLevel != null) {
            return applicationLogLevel;
        }
        return "JSON".equals(logFormat) ? "INFO" : null;
    }

    public String getSystemLogLevel() { return systemLogLevel; }
    public void setSystemLogLevel(String systemLogLevel) { this.systemLogLevel = systemLogLevel; }

    public String getLogGroup() { return logGroup; }
    public void setLogGroup(String logGroup) { this.logGroup = logGroup; }

    public List<LambdaFileSystemConfig> getFileSystemConfigs() { return fileSystemConfigs; }
    public void setFileSystemConfigs(List<LambdaFileSystemConfig> fileSystemConfigs) {
        this.fileSystemConfigs = fileSystemConfigs == null ? new ArrayList<>() : new ArrayList<>(fileSystemConfigs);
    }

    public String getCodeSha256() { return codeSha256; }
    public void setCodeSha256(String codeSha256) { this.codeSha256 = codeSha256; }

    public String getCodeSigningConfigArn() { return codeSigningConfigArn; }
    public void setCodeSigningConfigArn(String codeSigningConfigArn) {
        this.codeSigningConfigArn = codeSigningConfigArn;
    }

    public Integer getDurableExecutionTimeout() { return durableExecutionTimeout; }
    public void setDurableExecutionTimeout(Integer durableExecutionTimeout) {
        this.durableExecutionTimeout = durableExecutionTimeout;
    }

    public Integer getDurableRetentionPeriodInDays() { return durableRetentionPeriodInDays; }
    public void setDurableRetentionPeriodInDays(Integer durableRetentionPeriodInDays) {
        this.durableRetentionPeriodInDays = durableRetentionPeriodInDays;
    }

    public String getDurableKmsKeyArn() { return durableKmsKeyArn; }
    public void setDurableKmsKeyArn(String durableKmsKeyArn) { this.durableKmsKeyArn = durableKmsKeyArn; }

    @JsonIgnore
    public boolean isDurable() { return durableExecutionTimeout != null; }

    public String getHotReloadHostPath() { return hotReloadHostPath; }
    public void setHotReloadHostPath(String hotReloadHostPath) { this.hotReloadHostPath = hotReloadHostPath; }

    @JsonIgnore
    public boolean isHotReload() { return hotReloadHostPath != null; }

    @JsonIgnore
    public ContainerState getContainerState() { return containerState; }
    @JsonIgnore
    public void setContainerState(ContainerState containerState) { this.containerState = containerState; }
}

package io.floci.aws.services.redshiftserverless.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Namespace {
    private String namespaceName;
    private String namespaceId;
    private String namespaceArn;
    private String adminUsername;
    /**
     * Persisted so the workgroup backend can be created and restored with the namespace admin
     * credentials. AWS never returns it, so no response builder may read it.
     */
    private String adminUserPassword;
    private String adminPasswordSecretArn;
    private String adminPasswordSecretKmsKeyId;
    private String dbName;
    private String kmsKeyId;
    private String defaultIamRoleArn;
    private List<String> iamRoles = new ArrayList<>();
    private List<String> logExports = new ArrayList<>();
    private String status;
    private Instant creationDate;
    private Map<String, String> tags = new LinkedHashMap<>();

    public Namespace() {
    }

    /**
     * Deep enough copy that a mutation of the copy cannot be observed through the original:
     * the collections are copied, and every other member is immutable. Services build an
     * updated namespace on a copy and store that, so a reader holding the previous instance
     * never sees a half-applied update.
     */
    public Namespace(Namespace other) {
        this.namespaceName = other.namespaceName;
        this.namespaceId = other.namespaceId;
        this.namespaceArn = other.namespaceArn;
        this.adminUsername = other.adminUsername;
        this.adminUserPassword = other.adminUserPassword;
        this.adminPasswordSecretArn = other.adminPasswordSecretArn;
        this.adminPasswordSecretKmsKeyId = other.adminPasswordSecretKmsKeyId;
        this.dbName = other.dbName;
        this.kmsKeyId = other.kmsKeyId;
        this.defaultIamRoleArn = other.defaultIamRoleArn;
        this.iamRoles = new ArrayList<>(other.iamRoles);
        this.logExports = new ArrayList<>(other.logExports);
        this.status = other.status;
        this.creationDate = other.creationDate;
        this.tags = new LinkedHashMap<>(other.tags);
        this.resourcePolicy = other.resourcePolicy;
        this.resourcePolicyPrincipalIds = other.resourcePolicyPrincipalIds == null ? null
                : new LinkedHashMap<>(other.resourcePolicyPrincipalIds);
    }

    public String getNamespaceName() {
        return namespaceName;
    }

    public void setNamespaceName(String namespaceName) {
        this.namespaceName = namespaceName;
    }

    public String getNamespaceId() {
        return namespaceId;
    }

    public void setNamespaceId(String namespaceId) {
        this.namespaceId = namespaceId;
    }

    public String getNamespaceArn() {
        return namespaceArn;
    }

    public void setNamespaceArn(String namespaceArn) {
        this.namespaceArn = namespaceArn;
    }

    public String getAdminUsername() {
        return adminUsername;
    }

    public void setAdminUsername(String adminUsername) {
        this.adminUsername = adminUsername;
    }

    public String getAdminUserPassword() {
        return adminUserPassword;
    }

    public void setAdminUserPassword(String adminUserPassword) {
        this.adminUserPassword = adminUserPassword;
    }

    public String getDbName() {
        return dbName;
    }

    public String getAdminPasswordSecretArn() {
        return adminPasswordSecretArn;
    }

    public void setAdminPasswordSecretArn(String adminPasswordSecretArn) {
        this.adminPasswordSecretArn = adminPasswordSecretArn;
    }

    public String getAdminPasswordSecretKmsKeyId() {
        return adminPasswordSecretKmsKeyId;
    }

    public void setAdminPasswordSecretKmsKeyId(String adminPasswordSecretKmsKeyId) {
        this.adminPasswordSecretKmsKeyId = adminPasswordSecretKmsKeyId;
    }

    public void setDbName(String dbName) {
        this.dbName = dbName;
    }

    public String getKmsKeyId() {
        return kmsKeyId;
    }

    public void setKmsKeyId(String kmsKeyId) {
        this.kmsKeyId = kmsKeyId;
    }

    public String getDefaultIamRoleArn() {
        return defaultIamRoleArn;
    }

    public void setDefaultIamRoleArn(String defaultIamRoleArn) {
        this.defaultIamRoleArn = defaultIamRoleArn;
    }

    public List<String> getIamRoles() {
        return iamRoles;
    }

    public void setIamRoles(List<String> iamRoles) {
        this.iamRoles = iamRoles;
    }

    public List<String> getLogExports() {
        return logExports;
    }

    public void setLogExports(List<String> logExports) {
        this.logExports = logExports;
    }

    public String getStatus() {
        return status;
    }

    public void setStatus(String status) {
        this.status = status;
    }

    public Instant getCreationDate() {
        return creationDate;
    }

    public void setCreationDate(Instant creationDate) {
        this.creationDate = creationDate;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags;
    }

    /** The Redshift resource policy {@code PutResourcePolicy} set, kept with the namespace so it goes with it. */
    private String resourcePolicy;
    // The unique id the policy keeps each role or user it names by, by the ARN it names it with, as IAM reads them when
    // the policy is saved. Left out of a stored record when empty.
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> resourcePolicyPrincipalIds;

    public Map<String, String> getResourcePolicyPrincipalIds() {
        return resourcePolicyPrincipalIds;
    }

    public void setResourcePolicyPrincipalIds(Map<String, String> resourcePolicyPrincipalIds) {
        this.resourcePolicyPrincipalIds = resourcePolicyPrincipalIds;
    }

    public String getResourcePolicy() {
        return resourcePolicy;
    }

    public void setResourcePolicy(String resourcePolicy) {
        this.resourcePolicy = resourcePolicy;
    }
}

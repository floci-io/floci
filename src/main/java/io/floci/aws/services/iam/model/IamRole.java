package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class IamRole {

    private String roleId;
    private String roleName;
    private String path;
    private String arn;
    private String assumeRolePolicyDocument;
    private String description;
    private int maxSessionDuration = 3600;
    private Instant createDate;
    private Map<String, String> tags = new ConcurrentHashMap<>();
    private List<String> attachedPolicyArns = new CopyOnWriteArrayList<>();
    private Map<String, String> inlinePolicies = new ConcurrentHashMap<>();
    private String permissionsBoundaryArn;
    /** Set only by CreateServiceLinkedRole; the path alone cannot classify a role. */
    private boolean serviceLinkedRole;
    /**
     * Set only for a role IAM Identity Center made: by {@code IamService#createIdentityCenterRole}, or by
     * {@code IamService#markIdentityCenterRole} at startup for a role a stored provisioning made before roles carried
     * the mark. The path and name alone cannot classify a role, as an account may create one on that path itself.
     * Left out of a stored record when unset, so every other role is stored as before.
     */
    @JsonInclude(JsonInclude.Include.NON_DEFAULT)
    private boolean identityCenterRole;
    /**
     * The unique id the trust policy keeps each role or user it names by, by the ARN it names it with, as
     * {@code PolicyPrincipalIds#kept} reads them when the policy is saved. Left out of a stored record when empty, so a
     * role naming none is stored as before.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, String> assumeRolePolicyPrincipalIds;

    public IamRole() {}

    public IamRole(String roleId, String roleName, String path, String arn,
                   String assumeRolePolicyDocument) {
        this.roleId = roleId;
        this.roleName = roleName;
        this.path = path;
        this.arn = arn;
        this.assumeRolePolicyDocument = assumeRolePolicyDocument;
        this.createDate = Instant.now();
    }

    public String getRoleId() { return roleId; }
    public void setRoleId(String roleId) { this.roleId = roleId; }

    public String getRoleName() { return roleName; }
    public void setRoleName(String roleName) { this.roleName = roleName; }

    public String getPath() { return path; }
    public void setPath(String path) { this.path = path; }

    public String getArn() { return arn; }
    public void setArn(String arn) { this.arn = arn; }

    public String getAssumeRolePolicyDocument() { return assumeRolePolicyDocument; }
    public void setAssumeRolePolicyDocument(String assumeRolePolicyDocument) { this.assumeRolePolicyDocument = assumeRolePolicyDocument; }

    public Map<String, String> getAssumeRolePolicyPrincipalIds() { return assumeRolePolicyPrincipalIds; }
    public void setAssumeRolePolicyPrincipalIds(Map<String, String> assumeRolePolicyPrincipalIds) {
        this.assumeRolePolicyPrincipalIds = assumeRolePolicyPrincipalIds;
    }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    public int getMaxSessionDuration() { return maxSessionDuration; }
    public void setMaxSessionDuration(int maxSessionDuration) { this.maxSessionDuration = maxSessionDuration; }

    public Instant getCreateDate() { return createDate; }
    public void setCreateDate(Instant createDate) { this.createDate = createDate; }

    public Map<String, String> getTags() { return tags; }
    public void setTags(Map<String, String> tags) {
        this.tags = new ConcurrentHashMap<>(tags);
    }

    public List<String> getAttachedPolicyArns() { return attachedPolicyArns; }
    public void setAttachedPolicyArns(List<String> attachedPolicyArns) {
        this.attachedPolicyArns = new CopyOnWriteArrayList<>(attachedPolicyArns);
    }

    public Map<String, String> getInlinePolicies() { return inlinePolicies; }
    public void setInlinePolicies(Map<String, String> inlinePolicies) {
        this.inlinePolicies = new ConcurrentHashMap<>(inlinePolicies);
    }

    public String getPermissionsBoundaryArn() { return permissionsBoundaryArn; }
    public void setPermissionsBoundaryArn(String permissionsBoundaryArn) { this.permissionsBoundaryArn = permissionsBoundaryArn; }

    public boolean isServiceLinkedRole() { return serviceLinkedRole; }
    public void setServiceLinkedRole(boolean serviceLinkedRole) { this.serviceLinkedRole = serviceLinkedRole; }
    public boolean isIdentityCenterRole() { return identityCenterRole; }
    public void setIdentityCenterRole(boolean identityCenterRole) { this.identityCenterRole = identityCenterRole; }
}

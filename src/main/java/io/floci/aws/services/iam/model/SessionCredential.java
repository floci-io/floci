package io.floci.aws.services.iam.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class SessionCredential {

    private String accessKeyId;
    private String secretAccessKey;
    private String sessionToken;
    private String roleArn;
    private String roleSessionName;
    private String assumedRoleId;
    private Instant expiration;
    /**
     * When the credentials were issued, the request's {@code aws:TokenIssueTime}. Null for a
     * session stored before Floci recorded it.
     */
    private Instant issuedAt;
    /** Inline session policy passed to AssumeRole/GetFederationToken — further restricts role policies. */
    private String sessionPolicyDocument;
    /**
     * The ARNs the request that made this session named in {@code PolicyArns}, whether or not a policy had them: the
     * managed session policies, which restrict the session as the inline one does. Empty for a session made with none
     * and for one stored before Floci recorded them.
     */
    private List<String> managedSessionPolicyArns = List.of();
    /** The unique IDs of the policies that had those ARNs then, so one created under an ARN later is not it. */
    private List<String> managedSessionPolicyIds = List.of();
    /**
     * Account of the caller that minted this session, captured at mint time. Used to route
     * temporary credentials that carry no role ARN (e.g. GetSessionToken) back to the caller. A
     * delegated session holds the customer's account here instead of the partner's that redeemed
     * the token, that being the account the credentials act in.
     */
    private String originAccountId;
    /** True when this session belongs to a Floci-launched Lambda container. */
    private boolean lambdaExecutionRole;
    private String ec2InstanceId;
    private String ec2RoleId;
    /**
     * Exact ARN of the workload this session was minted for and is served to at the container
     * credentials endpoint: an ECS task's, for a task-role session, or a CodeBuild build's, for a
     * build's service-role session.
     */
    private String ecsTaskArn;
    /**
     * True when that workload's containers can run on while Floci restarts, as an Amazon MWAA environment's can: the
     * session then stays good until it expires, for the clients that hold it.
     */
    private boolean workloadOutlivesFloci;
    /** Exact object action and ARN for an internally generated S3 presigned URL. */
    private String presignedAction;
    private String presignedResourceArn;
    /** Exact object ARN or UUID-scoped prefix permitted for an internal S3 transfer. */
    private String scratchResourceArn;
    /** True for a session Floci signs one request of its own with and removes once the request is answered. */
    private boolean ownRequest;
    /**
     * The long-term identity whose key minted this session through GetSessionToken or
     * GetFederationToken: an IAM user's ARN, or the account root's. Null for every other session.
     */
    private String issuerArn;
    /** The unique ID of the IAM user named by {@link #issuerArn}, so a same-named replacement is not it. */
    private String issuerUserId;
    /**
     * The identity that approved the delegation request these credentials were exchanged for, which
     * AcceptDelegationRequest records as the one "that gets mapped to the delegated credential" and
     * GetDelegatedAccessToken reports as its {@code AssumedPrincipal}. Null for every other
     * session. It is held apart from {@link #roleArn} because it is whatever identity approved the
     * request, an IAM user or the account root as much as a role, and reading it as a role would
     * resolve it by name.
     */
    private String delegatedApproverArn;
    /**
     * The permissions boundaries the delegation request restricts a role to, which is the
     * long-term half of temporary delegation: a role created with this session carries one.
     */
    private List<String> delegatedRoleBoundaryArns = new ArrayList<>();
    /**
     * When the identity behind these credentials last authenticated with an MFA device, which is
     * what {@code aws:MultiFactorAuthAge} counts from and what makes
     * {@code aws:MultiFactorAuthPresent} true. Null for a session minted without MFA, which is a
     * different thing from a long-term key: that session publishes the key as false, where a
     * long-term key publishes no key at all. A session assumed from an MFA session keeps the
     * instant the device was used rather than the instant of the assume, so the age keeps
     * counting from the authentication itself.
     */
    private Instant mfaAuthenticatedAt;
    /**
     * The session tags this session was minted with, which its requests publish as
     * {@code aws:PrincipalTag/<key>} beside the tags of the user or role it acts as. They are the
     * session's own: "session tags are valid only for the current session", and a session carries
     * them whether they came as a request member, as a SAML assertion's attributes or as a web
     * identity token's claims. Empty for a session minted with none and for one stored before
     * Floci recorded them.
     */
    private Map<String, String> sessionTags = new LinkedHashMap<>();
    /**
     * The keys among those session tags the session was asked to set as transitive, in the order
     * the request named them: "if you set a tag key as transitive, the corresponding key and value
     * passes to subsequent sessions in a role chain". A session assumed from this one inherits
     * those tags and keeps their keys transitive, so a chain carries them all the way down. Empty
     * for a session that named none, which is AWS's default: "if you choose not to specify a
     * transitive tag key, then no tags are passed from this session to any subsequent sessions".
     */
    private List<String> transitiveTagKeys = new ArrayList<>();
    /**
     * The global keys this session's requests carry a value it was minted with as, each with the value: a session
     * minted with a source identity carries it as {@code aws:SourceIdentity}, the key the generated
     * {@code iam-authorized-actions.json} gives the value its operation set. "After a source identity is set, the
     * aws:SourceIdentity key is present in all subsequent requests made during the role session", and the value
     * "persists when a role is used to assume another role", so a session assumed from this one carries it too. Empty
     * for a session minted with none and for one stored before Floci recorded them.
     */
    private Map<String, String> carriedKeys = new LinkedHashMap<>();
    /**
     * The keys of the web identity token that opened this session which its requests carry, such as
     * {@code cognito-identity.amazonaws.com:sub}. Unlike {@link #carriedKeys}, a session assumed from this one has
     * none of them.
     */
    private Map<String, List<String>> webIdentityKeys = new LinkedHashMap<>();
    /**
     * The identity provider a web identity session was opened through, as CloudTrail names it in
     * {@code webIdFederationData.federatedProvider}: the IAM OIDC identity provider's ARN when the
     * role's account has one for the token's issuer, and the issuer's name otherwise. Null for every
     * other session, and for one stored before Floci recorded it.
     */
    private String webIdentityProvider;
    /**
     * Whether the caller that assumed this role session authenticated with an MFA device, by
     * presenting one to {@code AssumeRole} or by signing with a session opened with one. CloudTrail
     * records it, while the session's own requests do not publish it as the MFA condition keys
     * ({@link #mfaAuthenticatedAt}): "If the IAM user assumes an IAM role, CloudTrail will also log
     * mfaAuthenticated: true in the sessionContext attributes for actions performed using the assumed
     * role. However, CloudTrail logging is separate from what IAM requires when API calls are made
     * with the assumed role's credentials."
     */
    private boolean assumedWithMfa;
    /**
     * The version of the instance metadata service that delivered an EC2 instance's role
     * credentials, {@code 1.0} for IMDSv1 and {@code 2.0} for IMDSv2, as CloudTrail records it in
     * {@code ec2RoleDelivery}. Null for every other session.
     */
    private String ec2RoleDelivery;

    public SessionCredential() {}

    public SessionCredential(String accessKeyId, String roleArn, Instant expiration) {
        this.accessKeyId = accessKeyId;
        this.roleArn = roleArn;
        this.expiration = expiration;
    }

    public SessionCredential(String accessKeyId, String roleArn, Instant expiration, String sessionPolicyDocument) {
        this.accessKeyId = accessKeyId;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String roleArn, Instant expiration,
                              String sessionPolicyDocument) {
        this(accessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument);
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String sessionToken, String roleArn,
                              Instant expiration, String sessionPolicyDocument) {
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.sessionToken = sessionToken;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String roleArn, Instant expiration,
                              String sessionPolicyDocument, String originAccountId) {
        this(accessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument, originAccountId);
    }

    public SessionCredential(String accessKeyId, String secretAccessKey, String sessionToken, String roleArn,
                              Instant expiration, String sessionPolicyDocument, String originAccountId) {
        this.accessKeyId = accessKeyId;
        this.secretAccessKey = secretAccessKey;
        this.sessionToken = sessionToken;
        this.roleArn = roleArn;
        this.expiration = expiration;
        this.sessionPolicyDocument = sessionPolicyDocument;
        this.originAccountId = originAccountId;
    }

    public String getAccessKeyId() { return accessKeyId; }
    public void setAccessKeyId(String accessKeyId) { this.accessKeyId = accessKeyId; }

    public String getSecretAccessKey() { return secretAccessKey; }
    public void setSecretAccessKey(String secretAccessKey) { this.secretAccessKey = secretAccessKey; }

    public String getSessionToken() { return sessionToken; }
    public void setSessionToken(String sessionToken) { this.sessionToken = sessionToken; }

    public String getRoleArn() { return roleArn; }
    public void setRoleArn(String roleArn) { this.roleArn = roleArn; }

    public String getRoleSessionName() { return roleSessionName; }
    public void setRoleSessionName(String roleSessionName) { this.roleSessionName = roleSessionName; }

    public String getAssumedRoleId() { return assumedRoleId; }
    public void setAssumedRoleId(String assumedRoleId) { this.assumedRoleId = assumedRoleId; }

    public Instant getExpiration() { return expiration; }
    public void setExpiration(Instant expiration) { this.expiration = expiration; }

    public Instant getIssuedAt() { return issuedAt; }
    public void setIssuedAt(Instant issuedAt) { this.issuedAt = issuedAt; }

    public String getSessionPolicyDocument() { return sessionPolicyDocument; }
    public void setSessionPolicyDocument(String sessionPolicyDocument) { this.sessionPolicyDocument = sessionPolicyDocument; }

    public List<String> getManagedSessionPolicyArns() { return managedSessionPolicyArns; }
    public void setManagedSessionPolicyArns(List<String> managedSessionPolicyArns) {
        this.managedSessionPolicyArns =
                managedSessionPolicyArns == null ? List.of() : List.copyOf(managedSessionPolicyArns);
    }

    public List<String> getManagedSessionPolicyIds() { return managedSessionPolicyIds; }
    public void setManagedSessionPolicyIds(List<String> managedSessionPolicyIds) {
        this.managedSessionPolicyIds =
                managedSessionPolicyIds == null ? List.of() : List.copyOf(managedSessionPolicyIds);
    }

    public String getOriginAccountId() { return originAccountId; }
    public void setOriginAccountId(String originAccountId) { this.originAccountId = originAccountId; }

    public String getEc2RoleId() { return ec2RoleId; }
    public void setEc2RoleId(String ec2RoleId) { this.ec2RoleId = ec2RoleId; }

    public String getEc2InstanceId() { return ec2InstanceId; }
    public void setEc2InstanceId(String ec2InstanceId) { this.ec2InstanceId = ec2InstanceId; }

    public String getEcsTaskArn() { return ecsTaskArn; }
    public void setEcsTaskArn(String ecsTaskArn) { this.ecsTaskArn = ecsTaskArn; }

    public boolean isWorkloadOutlivesFloci() { return workloadOutlivesFloci; }
    public void setWorkloadOutlivesFloci(boolean workloadOutlivesFloci) { this.workloadOutlivesFloci = workloadOutlivesFloci; }

    public String getPresignedAction() { return presignedAction; }
    public void setPresignedAction(String presignedAction) { this.presignedAction = presignedAction; }

    public String getPresignedResourceArn() { return presignedResourceArn; }
    public void setPresignedResourceArn(String presignedResourceArn) { this.presignedResourceArn = presignedResourceArn; }

    public boolean isOwnRequest() { return ownRequest; }
    public void setOwnRequest(boolean ownRequest) { this.ownRequest = ownRequest; }

    public String getScratchResourceArn() { return scratchResourceArn; }
    public void setScratchResourceArn(String scratchResourceArn) {
        this.scratchResourceArn = scratchResourceArn;
    }

    public boolean isLambdaExecutionRole() { return lambdaExecutionRole; }
    public void setLambdaExecutionRole(boolean lambdaExecutionRole) { this.lambdaExecutionRole = lambdaExecutionRole; }

    public String getIssuerArn() { return issuerArn; }
    public void setIssuerArn(String issuerArn) { this.issuerArn = issuerArn; }

    public String getIssuerUserId() { return issuerUserId; }
    public void setIssuerUserId(String issuerUserId) { this.issuerUserId = issuerUserId; }

    public String getDelegatedApproverArn() { return delegatedApproverArn; }

    public List<String> getDelegatedRoleBoundaryArns() { return delegatedRoleBoundaryArns; }

    public void setDelegatedRoleBoundaryArns(List<String> delegatedRoleBoundaryArns) {
        this.delegatedRoleBoundaryArns = delegatedRoleBoundaryArns == null
                ? new ArrayList<>() : new ArrayList<>(delegatedRoleBoundaryArns);
    }
    public void setDelegatedApproverArn(String arn) { this.delegatedApproverArn = arn; }

    public Instant getMfaAuthenticatedAt() {
        return mfaAuthenticatedAt;
    }

    public void setMfaAuthenticatedAt(Instant mfaAuthenticatedAt) {
        this.mfaAuthenticatedAt = mfaAuthenticatedAt;
    }

    public Map<String, String> getSessionTags() {
        return sessionTags;
    }

    public void setSessionTags(Map<String, String> sessionTags) {
        this.sessionTags = sessionTags == null ? new LinkedHashMap<>() : new LinkedHashMap<>(sessionTags);
    }

    public List<String> getTransitiveTagKeys() {
        return transitiveTagKeys;
    }

    public void setTransitiveTagKeys(List<String> transitiveTagKeys) {
        this.transitiveTagKeys = transitiveTagKeys == null
                ? new ArrayList<>() : new ArrayList<>(transitiveTagKeys);
    }

    public Map<String, String> getCarriedKeys() {
        return carriedKeys;
    }

    public void setCarriedKeys(Map<String, String> carriedKeys) {
        this.carriedKeys = carriedKeys == null ? new LinkedHashMap<>() : new LinkedHashMap<>(carriedKeys);
    }

    public Map<String, List<String>> getWebIdentityKeys() {
        return webIdentityKeys;
    }

    public void setWebIdentityKeys(Map<String, List<String>> webIdentityKeys) {
        this.webIdentityKeys = webIdentityKeys == null ? new LinkedHashMap<>() : new LinkedHashMap<>(webIdentityKeys);
    }

    public String getWebIdentityProvider() {
        return webIdentityProvider;
    }

    public void setWebIdentityProvider(String webIdentityProvider) {
        this.webIdentityProvider = webIdentityProvider;
    }

    public boolean isAssumedWithMfa() {
        return assumedWithMfa;
    }

    public void setAssumedWithMfa(boolean assumedWithMfa) {
        this.assumedWithMfa = assumedWithMfa;
    }

    public String getEc2RoleDelivery() {
        return ec2RoleDelivery;
    }

    public void setEc2RoleDelivery(String ec2RoleDelivery) {
        this.ec2RoleDelivery = ec2RoleDelivery;
    }
}

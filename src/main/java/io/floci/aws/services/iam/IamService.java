package io.floci.aws.services.iam;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.QueryServiceModels;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.RequestMfaClaim;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SessionAccountLookup;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.common.SshPublicKeyException;
import io.floci.aws.core.common.SshPublicKeys;
import io.floci.aws.core.common.Totp;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.AccessKeyLastUsed;
import io.floci.aws.services.iam.model.AccountPasswordPolicy;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.ContextProviderKeyDefinition;
import io.floci.aws.services.iam.model.CredentialReport;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.LoginProfile;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.OrganizationRootFeatures;
import io.floci.aws.services.iam.model.OutboundWebIdentityFederation;
import io.floci.aws.services.iam.model.PolicySource;
import io.floci.aws.services.iam.model.PolicyVersion;
import io.floci.aws.services.iam.model.ServerCertificate;
import io.floci.aws.services.iam.model.ServiceSpecificCredential;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.iam.model.SigningCertificate;
import io.floci.aws.services.iam.model.SshPublicKey;
import io.floci.aws.services.iam.model.VirtualMfaDevice;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import io.quarkus.runtime.Startup;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Core IAM business logic — users, groups, roles, policies, access keys, instance profiles.
 * IAM is a global service: resources are not region-scoped and storage keys have no region prefix.
 *
 * <p>Eagerly initialized at startup so AWS-managed policies (and the optional deployer principal)
 * are seeded under the default account before any request runs. Seeding is account-namespaced via
 * the request context, so deferring it to the first request would otherwise bind the seed data to
 * whichever account happened to make that call — a real hazard now that {@code AccountContextFilter}
 * resolves the request account through this service.
 */
@Startup
@ApplicationScoped
public class IamService implements SessionAccountLookup, ResourceProvider, AccountPurgeable {

    /** The size quota on an entity's inline policies, and the operation that puts one, which answers past it. */
    private record InlineQuota(String operation, int limit) {
    }

    private static final InlineQuota USER_INLINE_POLICY_QUOTA =
            new InlineQuota("PutUserPolicy", IamQuotas.inlinePolicySize("user"));
    private static final InlineQuota GROUP_INLINE_POLICY_QUOTA =
            new InlineQuota("PutGroupPolicy", IamQuotas.inlinePolicySize("group"));
    private static final InlineQuota ROLE_INLINE_POLICY_QUOTA =
            new InlineQuota("PutRolePolicy", IamQuotas.inlinePolicySize("role"));
    private static final int MAX_POLICY_VERSIONS = IamQuotas.accountQuota("Versions per managed policy");
    private static final int MAX_GROUPS_PER_USER = IamQuotas.accountQuota("IAM groups per user");
    private static final Logger LOG = Logger.getLogger(IamService.class);

    private static final String SERVICE_ROLE_POLICY_NOT_ATTACHABLE_TO_ROLE =
            "Cannot attach a Service Role Policy to a Customer Role";
    private static final String SERVICE_ROLE_POLICY_NOT_ATTACHABLE = "The request failed because AWS service role "
            + "policies can only be attached to the service-linked role for that service.";
    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final String TEMPORARY_ACCESS_KEY_PREFIX = "ASIA";
    private static final String FEDERATED_USER_PREFIX = "federated-user/";
    private static final String ASSUMED_ROLE_PREFIX = "assumed-role/";
    private static final ObjectMapper POLICY_MAPPER = JacksonConfig.jsonMapper();
    private static final String SCOPED_IDENTITY_SESSION_BASE_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}]}";
    private static final String ALLOWS_NOTHING = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    /**
     * What GetFederationToken credentials cannot call, whatever their policies allow, as the STS API reference says:
     * "You cannot call any IAM operations using the AWS CLI or the AWS API." and "You cannot call any AWS STS
     * operations except GetCallerIdentity, GetScopedCredentials, or GetDelegatedAccessToken." A deny of each operation
     * botocore's IAM and STS models define, but the STS operations the vendored reference lets the session call
     * ({@link StsRequestShapes#sessionLimit}), so an action that is no operation, as {@code iam:PassRole} or
     * {@code sts:GetServiceBearerToken}, is the session's policies' to decide. GetFederationToken takes no MFA
     * information, so the session's IAM operations are denied whether or not MFA would let it call them.
     */
    private static final class FederatedUserLimits {
        static final String POLICY = federatedUserLimits();
    }
    /** What the IAM half of that refusal adds, naming what the credentials do not carry. */
    private static final String WITHOUT_MFA_INFORMATION = " that include no MFA information";
    /**
     * AWS's own policy for what the account password policy's {@code AllowUsersToChangePassword} authorizes. The guide:
     * the option "gives users access to the iam:ChangePassword action for only their user and to the
     * iam:GetAccountPasswordPolicy action", and "does not attach a permissions policy to each user. Rather, IAM applies
     * the permissions at the account-level for all users". {@code ${aws:username}} binds it to the caller, so a
     * principal with no user name, a role session or the account root, is given no user by it.
     */
    private static final String CHANGE_OWN_PASSWORD_POLICY = "IAMUserChangePassword";
    private static final String DEFAULT_DEPLOYER_USER = "floci-deployer";
    private static final String DEFAULT_DEPLOYER_ACCESS_KEY_ID = "floci";
    private static final String DEFAULT_DEPLOYER_SECRET_ACCESS_KEY = "floci";
    /** An AccessKeyId as IAM documents it: 16 to 128 characters matching {@code [\w]+}. */
    private static final Pattern ACCESS_KEY_ID_PATTERN = Pattern.compile("\\w{16,128}");
    private static final String ACCOUNT_ALIAS_KEY = "account-alias";
    /** The quotas of an OIDC provider's client IDs and thumbprints, as {@link IamQuotaRefusals} gives them. */
    private static final String OIDC_CLIENT_IDS_QUOTA = "ClientIdsPerOpenIdConnectProvider";
    /** The quota of an instance profile's roles, as {@link IamQuotaRefusals} gives it. */
    private static final String INSTANCE_SESSIONS_QUOTA = "InstanceSessionsPerInstanceProfile";
    private static final String OIDC_THUMBPRINTS_QUOTA = "ThumbprintsPerOpenIdConnectProvider";
    private static final int MAX_OIDC_CLIENT_IDS = IamQuotaRefusals.limit(OIDC_CLIENT_IDS_QUOTA);
    private static final int MAX_OIDC_THUMBPRINTS = IamQuotaRefusals.limit(OIDC_THUMBPRINTS_QUOTA);
    private static final int MAX_OIDC_URL_LENGTH = IamRequestShapes.maximum("CreateOpenIDConnectProvider", "Url");
    private static final Pattern IDENTITY_CENTER_INSTANCE_ARN_PATTERN =
            Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX + ":sso:::instance/(?:sso)?ins-[a-zA-Z0-9-.]{16}");
    private static final String ACCOUNT_PASSWORD_POLICY_KEY = "account-password-policy";
    private static final String STS_PREFERENCES_KEY = "sts-preferences";
    private static final String OUTBOUND_FEDERATION_KEY = "outbound-web-identity-federation";
    /** The issuer URL's first host label: the lowercase UUID {@code UUID.randomUUID()} prints. */
    private static final Pattern ISSUER_ID =
            Pattern.compile("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}");
    /** globalEndpointTokenVersion's only two values. */
    private static final Set<String> GLOBAL_ENDPOINT_TOKEN_VERSIONS = Set.of("v1Token", "v2Token");
    /**
     * The account property namespaces AWS recognises, as its own pages name them.
     *
     * <p>Only {@code RoleManager} is named anywhere: in the API Reference's example for
     * {@code PutAccountProperties}, in the user guide's role manager page, which has the feature
     * "controlled by the account-level property RoleManager/Enabled", and in the guide's policy
     * example for {@code iam:AccountPropertyNamespaces}. Each of the three introduces it as an
     * example, so the whole set is published nowhere, and a namespace AWS recognises but has not
     * written down is refused here until this names it. That is the cost of answering the refusal
     * AWS was recorded giving at all; see {@link #putAccountProperties}.
     */
    private static final Set<String> ACCOUNT_PROPERTY_NAMESPACES = Set.of("RoleManager");
    /**
     * The values each account property AWS publishes a type for takes, which is one property.
     *
     * <p>{@code Properties} says that "the service validates each value based on the property
     * key's expected type. For example, boolean properties expect true or false", and the only
     * property whose type is written down anywhere is role manager's switch: the feature is
     * "controlled by the account-level property RoleManager/Enabled", where "a value of true
     * enables role manager; false disables it". Both spellings are lowercase everywhere they are
     * written, in the guide's two CLI examples, in the API Reference's instruction to call this
     * operation "with the RoleManager/Enabled property set to true or false", and in the response
     * its own example shows.
     *
     * <p>The published values are kept rather than a type, since a type is a thing this would be
     * inventing: what AWS publishes for this property is the pair. A key absent from here takes
     * any value the declared length admits, which is the looser answer where nothing says what the
     * property is for.
     */
    private static final Map<String, List<String>> ACCOUNT_PROPERTY_VALUES =
            Map.of("RoleManager/Enabled", List.of("true", "false"));
    /** AWS-documented bounds for the account password policy's numeric fields. */
    /**
     * AWS's documented {@code passwordType} pattern for Create/UpdateLoginProfile: printable
     * ASCII and Latin-1 Supplement (space through code point 0xFF), plus tab/LF/CR, 1-128 chars.
     */
    private static final Pattern LOGIN_PROFILE_PASSWORD_PATTERN =
            Pattern.compile("[\\t\\n\\r\\x20-\\xff]{1,128}");

    /** Guards the read-modify-write in the OIDC provider mutators. */
    private final Object oidcProviderLock = new Object();

    /**
     * Guards the tag read-modify-write on users, roles, policies and instance profiles, so two
     * requests that each fit the per-resource quota cannot together push a resource past it.
     */
    private final Object tagLock = new Object();

    /**
     * Guards the read-modify-write of a customer managed policy's AttachmentCount. Attaching or
     * detaching one policy on several principals at once would otherwise lose updates, leaving a
     * fully detached policy that DeletePolicy still refuses as attached.
     */
    private final Object policyAttachmentCountLock = new Object();

    private static final ThreadLocal<SessionCredential> KEPT_SESSION = new ThreadLocal<>();

    /** CSPRNG for long-term secret access keys; ordinary resource IDs keep using {@link ThreadLocalRandom}. */
    private final SecureRandom secureRandom = new SecureRandom();

    /** CustomSuffix as AWS constrains it: 1-64 characters of {@code [\w+=,.@-]}. */
    private static final int ROLE_DESCRIPTION_MAX_LENGTH = IamRequestShapes.maximum("CreateRole", "Description");
    /**
     * roleDescriptionType's character set, which AWS writes as
     * {@code [\u0009\u000A\u000D\u0020-\u007E\u00A1-\u00FF]*}: tab, newline, carriage
     * return, printable ASCII and the Latin-1 supplement, and no other control character.
     * Written here the way {@code java.util.regex} reads it.
     */
    private static final Pattern ROLE_DESCRIPTION_PATTERN = Pattern.compile("[\\t\\n\\r\\x20-\\x7E\\xA1-\\xFF]*");
    /** AWS's own spelling of that set, for the message, where the regex form would not be AWS's. */
    private static final String ROLE_DESCRIPTION_PATTERN_TEXT =
            "[\\u0009\\u000A\\u000D\\u0020-\\u007E\\u00A1-\\u00FF]*";
    private static final int ROLE_NAME_MAX_LENGTH = IamRequestShapes.maximum("CreateRole", "RoleName");
    /** roleNameType's character set. Excluding {@code :} is what reserves names such as {@code aws:ec2-instance} for AWS. */
    private static final Pattern ROLE_NAME_PATTERN = Pattern.compile("[\\w+=,.@-]+");
    /** groupNameType / instanceProfileNameType: 1-128 characters of {@code [\w+=,.@-]}. */
    private static final Pattern IAM_RESOURCE_NAME_PATTERN = Pattern.compile("[\\w+=,.@-]{1,128}");
    /**
     * serviceSpecificCredentialId, kept as the model spells it because the pattern is quoted
     * back in the error message. AWS checks the format before it looks for the credential.
     */
    private static final Pattern SERVICE_CREDENTIAL_ID_PATTERN = Pattern.compile("[\\w]+");
    private static final int SERVICE_CREDENTIAL_ID_MIN_LENGTH =
            IamRequestShapes.minimum("ResetServiceSpecificCredential", "ServiceSpecificCredentialId");
    private static final int SERVICE_CREDENTIAL_ID_MAX_LENGTH =
            IamRequestShapes.maximum("ResetServiceSpecificCredential", "ServiceSpecificCredentialId");
    /** pathType: a bare slash, or a slash-delimited run of {@code !}-{@code ~}. */
    private static final Pattern IAM_PATH_PATTERN = Pattern.compile("(/)|(/[\\x21-\\x7E]+/)");
    private static final int IAM_PATH_MAX_LENGTH = IamRequestShapes.maximum("CreateRole", "Path");
    /** The General Reference's table of IAM quotas: "Server certificates per account". */
    private static final int MAX_SERVER_CERTIFICATES = IamQuotas.accountQuota("Server certificates per account");
    /** The General Reference's table of IAM quotas: "Signing certificates per user". */
    private static final int MAX_SIGNING_CERTIFICATES_PER_USER =
            IamQuotas.accountQuota("Signing certificates per user");
    /**
     * The quota of a user's service-specific credentials for one service, as AWS's evaluation suite records IAM naming
     * it ({@link IamQuotaRefusals}): the IAM User Guide's "a maximum of two sets of service-specific credentials for
     * each supported service per IAM user". Per service, so a user may hold two for each of them.
     */
    private static final String SERVICE_CREDENTIALS_QUOTA = "ContextSpecificCredentialsPerUserPerContext";
    private static final int MAX_SERVICE_CREDENTIALS_PER_SERVICE = IamQuotaRefusals.limit(SERVICE_CREDENTIALS_QUOTA);
    /** The unique-ID prefix table gives ACCA for a context-specific credential. */
    private static final String SERVICE_CREDENTIAL_ID_PREFIX = "ACCA";
    private static final int SERVICE_CREDENTIAL_ID_SUFFIX_LENGTH = 16;
    /**
     * The services whose credential is a long-term API key, an alias and a secret rather than a
     * user name and a password. CredentialAgeDays, and so an expiry, is only valid for these.
     *
     * <p>Sourced from the User Guide's worked {@code create-service-specific-credential} block,
     * which creates exactly these four with {@code --credential-age-days}; the API Reference
     * corroborates two of them by naming "Bedrock API keys and CloudWatch Logs API keys" on
     * ServiceCredentialAlias, ServiceCredentialSecret and ExpirationDate.
     */
    private static final Set<String> LONG_TERM_API_KEY_SERVICES = Set.of(
            ServicePrincipals.of("bedrock"),
            ServicePrincipals.of("aws-external-anthropic"),
            ServicePrincipals.of("cloudwatch"),
            ServicePrincipals.of("logs"));
    /**
     * The services that support service-specific credentials. Anything else is {@code NoSuchEntity}
     * with status 404, which is not what the model would suggest: it declares
     * {@code ServiceNotSupportedException} (wire code {@code NotSupportedService}) on both Create
     * and List, and AWS does not raise it. LocalStack's AWS-validated IAM snapshots record
     * {@code NoSuchEntity} for a nonexistent service, a malformed name and an existing but
     * unsupported service alike, all with the message this throws.
     *
     * <p>This is the sourced subset, not a claim of completeness. The User Guide's own
     * enumeration ("AWS currently supports service-specific credentials for the following
     * services:") falls on a page boundary and renders as nothing in the published PDF, so these
     * come from two other passages: CodeCommit and Keyspaces from the
     * {@code iam:ServiceSpecificCredentialServiceName}
     * condition-key list, which gives them "with their exact value formatting", and the four
     * long-term API key services from the CLI block above.
     */
    private static final Set<String> SERVICE_CREDENTIAL_SERVICES = Stream.concat(
                    LONG_TERM_API_KEY_SERVICES.stream(),
                    Stream.of(ServicePrincipals.of("codecommit"), ServicePrincipals.of("cassandra")))
            .collect(Collectors.toUnmodifiableSet());
    /** credentialAgeDays, as the model bounds it. */
    private static final int MIN_CREDENTIAL_AGE_DAYS =
            IamRequestShapes.minimum("CreateServiceSpecificCredential", "CredentialAgeDays");
    private static final int MAX_CREDENTIAL_AGE_DAYS =
            IamRequestShapes.maximum("CreateServiceSpecificCredential", "CredentialAgeDays");
    /** The creation half of a long-term API key's alias. */
    private static final DateTimeFormatter CREDENTIAL_ALIAS_DATE =
            DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    /** The credential report's timestamps, as in the User Guide's example rows: 2014-10-15T16:31:25+00:00. */
    private static final DateTimeFormatter CREDENTIAL_REPORT_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx").withZone(ZoneOffset.UTC);
    /** The General Reference's table of IAM quotas: "SSH Public keys per user". */
    private static final int MAX_SSH_PUBLIC_KEYS_PER_USER = IamQuotas.accountQuota("SSH Public keys per user");
    /** publicKeyIdType is 20 to 128 of [\w]+, and AWS's own examples use the APKA prefix. */
    private static final int SSH_PUBLIC_KEY_ID_SUFFIX_LENGTH = 16;
    private static final int MIN_SSH_PUBLIC_KEY_BITS = 2048;
    private static final int MAX_SSH_PUBLIC_KEY_BODY_LENGTH =
            IamRequestShapes.maximum("UploadSSHPublicKey", "SSHPublicKeyBody");
    /** certificateIdType is 24 to 128 of [\w]+, so a 32-character id sits inside that. */
    private static final int SIGNING_CERTIFICATE_ID_LENGTH = 32;
    /** Two of {@code statusType}'s values, which this service writes itself where the model reads the set. */
    private static final String CREDENTIAL_STATUS_ACTIVE = "Active";
    private static final String CREDENTIAL_STATUS_EXPIRED = "Expired";
    /** The certificate body, private key and chain, as the model bounds each. */
    private static final int MAX_CERTIFICATE_BODY_LENGTH =
            IamRequestShapes.maximum("UploadServerCertificate", "CertificateBody");
    private static final int MAX_PRIVATE_KEY_LENGTH = IamRequestShapes.maximum("UploadServerCertificate", "PrivateKey");
    private static final int MAX_CERTIFICATE_CHAIN_LENGTH =
            IamRequestShapes.maximum("UploadServerCertificate", "CertificateChain");
    private static final int MAX_SIGNING_CERTIFICATE_BODY_LENGTH =
            IamRequestShapes.maximum("UploadSigningCertificate", "CertificateBody");
    /**
     * The General Reference's table of IAM quotas: "MFA devices per user". Floci models only virtual devices, so this
     * bounds those alone.
     */
    private static final int MAX_MFA_DEVICES_PER_USER = IamQuotas.accountQuota("MFA devices per user");
    /**
     * The largest window {@code PasswordReusePrevention} accepts, which the model declares and the
     * constraints read ahead of the operation hold a request to. It stays here for the password
     * history that window bounds: nothing can be asked about a password further back than this.
     */
    private static final int PASSWORD_REUSE_PREVENTION_CEILING =
            IamRequestShapes.maximum("UpdateAccountPasswordPolicy", "PasswordReusePrevention");
    /**
     * {@code serialNumberType}'s maximum, which bounds the serial number a virtual device is minted
     * with rather than one a request sends: that one is read against the model with the rest of the
     * request. The name and the path together make the serial, so neither member's own bound says
     * what the pair may produce.
     */
    private static final int SERIAL_NUMBER_MAX_LENGTH = IamRequestShapes.maximum("EnableMFADevice", "SerialNumber");
    /**
     * How far the code pair may sit from the current 30-second window. Enabling a device is done
     * straight after reading the codes, so a window either side absorbs clock skew and the time
     * spent submitting; resync exists for a device that has drifted much further, and is given
     * five minutes in each direction.
     */
    private static final int ENABLE_DRIFT_STEPS = 1;
    private static final int RESYNC_DRIFT_STEPS = 10;
    private static final String ROOT_FEATURES_KEY = "org-root-features";
    private static final String CREDENTIAL_REPORT_KEY = "credential-report";
    /** AWS generates a fresh report only if the most recent one is older than this. */
    private static final Duration CREDENTIAL_REPORT_MAX_AGE = Duration.ofHours(4);
    /** The credential report's "When an access key is used more than once in a 15-minute span". */
    private static final Duration ACCESS_KEY_USE_SPAN = Duration.ofMinutes(15);
    /**
     * The order a user's keys fill the report's {@code access_key_1_*} and {@code access_key_2_*} columns in. The page
     * names "the first two access keys per user" without saying first by what: by creation, then by key ID, so the
     * report never depends on the order the store lists keys in.
     */
    private static final Comparator<AccessKey> REPORT_ACCESS_KEY_ORDER =
            Comparator.comparing(AccessKey::getCreateDate).thenComparing(AccessKey::getAccessKeyId);
    /**
     * The sentences AWS answers a blocked delete with, each of them entirely fixed text: no
     * entity name, no count, nothing taken from the request. A cleanup routine reads the sentence
     * to choose its next step (detach a managed policy, delete an inline one, or remove a role
     * from its instance profile), so the wording is what names the dependency; one that describes
     * the blocker instead sends the caller after the wrong remedy.
     */
    private static final String MUST_DETACH_POLICIES_FIRST =
            "Cannot delete entity, must detach all policies first.";
    private static final String MUST_DELETE_POLICIES_FIRST =
            "Cannot delete entity, must delete policies first.";
    private static final String MUST_REMOVE_PROFILE_ROLES_FIRST =
            "Cannot delete entity, must remove roles from instance profile first.";
    /**
     * What a managed policy's own delete is refused with while a version other than its default
     * is still stored, three sentences of entirely fixed text: no ARN, no version id, no count.
     * The last of them tells the caller what not to go looking for, the default version being
     * the one version a delete takes with it and the one {@code DeletePolicyVersion} refuses.
     */
    private static final String MUST_DELETE_POLICY_VERSIONS_FIRST =
            "This policy has more than one version. Before you delete a policy, you must delete"
                    + " the policy's versions. The default version is deleted with the policy.";
    /**
     * What a managed policy delete answers while an entity still has it attached, AWS's own
     * sentence. It is also what clearing the policy's other versions answers, since the clearing
     * is only ever on the way to the delete.
     */
    private static final String POLICY_STILL_ATTACHED =
            "Cannot delete a policy attached to entities.";
    public static final String FEATURE_ROOT_CREDENTIALS = "RootCredentialsManagement";
    public static final String FEATURE_ROOT_SESSIONS = "RootSessions";

    private final StorageBackend<String, IamUser> users;
    private final StorageBackend<String, IamGroup> groups;
    private final StorageBackend<String, IamRole> roles;
    private final StorageBackend<String, IamPolicy> policies;
    private final StorageBackend<String, AccessKey> accessKeys;
    private final StorageBackend<String, InstanceProfile> instanceProfiles;
    private final StorageBackend<String, SessionCredential> sessions;
    /**
     * Holds at most one entry per account under {@link #ACCOUNT_ALIAS_KEY} — an account alias is a
     * single value, and the store is already account-namespaced, so no further keying is needed.
     */
    private final StorageBackend<String, String> accountAliases;
    /**
     * Guards the check-then-write in alias create/delete. Unlike a named resource, where two
     * racing creates carry the same name and either winner is equivalent, racing alias creates
     * carry different values — an unguarded race would report success to both callers while
     * silently keeping only one. A single lock across accounts is enough: alias writes are rare.
     */
    private final Object accountAliasLock = new Object();
    /**
     * Holds at most one entry per account under {@link #ACCOUNT_PASSWORD_POLICY_KEY} — same
     * single-value-per-account shape as {@link #accountAliases}.
     */
    private final StorageBackend<String, AccountPasswordPolicy> passwordPolicies;
    /**
     * One entry per account property, keyed by the property key AWS defines
     * ({@code Namespace/PropertyName}). Keyed per property rather than one entry holding a map,
     * because PutAccountProperties sets a subset while GetAccountProperties returns all of them,
     * which a key-per-entry store does without a read-modify-write.
     */
    private final StorageBackend<String, String> accountProperties;
    /**
     * Guards the batch in PutAccountProperties. A request carries several keys and AWS models
     * ConcurrentModification for it, so the keys land together rather than interleaved with
     * another request's.
     */
    private final Object accountPropertiesLock = new Object();
    /**
     * Holds at most one entry per account under {@link #STS_PREFERENCES_KEY}, the value being the
     * global endpoint token version. Same single-value-per-account shape as
     * {@link #accountAliases}.
     */
    private final StorageBackend<String, String> stsPreferences;
    /**
     * Holds at most one entry per account under {@link #OUTBOUND_FEDERATION_KEY}, present once the
     * feature has ever been enabled.
     */
    private final StorageBackend<String, OutboundWebIdentityFederation> outboundFederation;
    /** The access key ids of permanently closed accounts, each with the account it belonged to. */
    private final StorageBackend<String, String> purgedAccessKeys;
    /**
     * Guards the check-then-act in enable and disable. Both answer an error when the feature is
     * already in the state asked for, so two racing enables must not both mint an issuer and both
     * report success.
     */
    private final Object outboundFederationLock = new Object();
    private final StorageBackend<String, LoginProfile> loginProfiles;
    private final StorageBackend<String, OpenIDConnectProvider> oidcProviders;
    /** Deletion is synchronous, so an issued task id is a completed one; the value is its role. */
    private final StorageBackend<String, String> serviceLinkedRoleDeletions;
    private final StorageBackend<String, OrganizationRootFeatures> orgRootFeatures;
    /**
     * Holds at most one report per account and partition, keyed by {@link #credentialReportKey}:
     * the report's root row names the partition it was generated for, so a report generated for
     * one partition is never handed to a caller in another.
     */
    private final StorageBackend<String, CredentialReport> credentialReports;
    /** Virtual MFA devices, keyed by serial number, which for a virtual device is its own ARN. */
    private final StorageBackend<String, VirtualMfaDevice> virtualMfaDevices;
    /** Server certificates, keyed by name, which is unique within the account. */
    private final StorageBackend<String, ServerCertificate> serverCertificates;
    private final StorageBackend<String, SigningCertificate> signingCertificates;
    private final StorageBackend<String, SshPublicKey> sshPublicKeys;
    private final StorageBackend<String, ServiceSpecificCredential> serviceCredentials;
    /**
     * Guards the check-then-write on a server certificate. Upload checks the name is free before
     * storing, and UpdateServerCertificate checks a new name is free before moving to it, so two
     * requests racing the same name would otherwise both pass the check.
     */
    private final Object serverCertificateLock = new Object();
    private final Object signingCertificateLock = new Object();
    private final Object sshPublicKeyLock = new Object();
    private final Object serviceCredentialLock = new Object();
    /**
     * Guards every check-then-write on an access key, the way its three sibling credential
     * families are guarded. Both halves of this family need it: CreateAccessKey counts a user's
     * keys and only then stores another, so two requests racing the quota would both pass a check
     * for two; and UpdateAccessKey reads a key, changes its status and writes it back, so an
     * update racing a delete would store the key the delete had just removed.
     */
    private final Object accessKeyLock = new Object();
    /**
     * Guards every check-then-write on an MFA device. Assignment is the reason it has to exist:
     * EnableMFADevice reads the device to confirm it is unassigned and reads the user's device
     * count to confirm it is under the quota, then writes. Two requests racing the same free
     * device would otherwise both see it unassigned and the second would silently steal it.
     */
    private final Object mfaDeviceLock = new Object();
    private final RegionResolver regionResolver;
    /**
     * The partner permissions boundaries configuration registered, by ARN. Empty unless a file was
     * configured, which is the account that never onboarded with AWS for temporary delegation.
     */
    private final Map<String, String> partnerPermissionBoundaries;
    private final Clock clock;
    private final boolean seedDeployerPrincipal;
    private final String seededDeployerAccessKeyId;
    private final String seededAccountAlias;
    /**
     * The UUID {@code floci.services.iam.outbound-federation-issuer-id} fixes the default account's
     * issuer on, or null to mint one.
     */
    private final String outboundFederationIssuerId;
    /** Guards case-insensitive IAM name uniqueness checks and their corresponding writes. */
    private final Object resourceNameLock = new Object();
    // Undo handles retain their ownership keys; completed attempts leave no permanent history.
    // Both keys and values are weak because each owner itself holds its canonical key.
    private final Map<InlinePolicyKey, WeakReference<InlinePolicyOwner>> inlinePolicyOwners = new WeakHashMap<>();
    /**
     * Which instance profiles hold each role, by storage scope then role name: the reverse of the
     * list each profile carries, so a role delete asks a map instead of reading every profile in
     * the account. The profiles stay the record and this is only an index into them, kept true by
     * being written in the same two places a pairing is, both under {@code resourceNameLock},
     * which is also the only lock under which it may be read. A scope is filled from storage the
     * first time it is asked about, so profiles that were already there, from a restart or a
     * store this process did not write, are in it before the first answer.
     */
    private final Map<String, Map<String, Set<String>>> profilesByRole = new HashMap<>();
    /**
     * Guards every check-then-write on a login profile. ChangePassword is the reason it has to
     * exist: it reads the profile to compare the old password, then writes the new one, so two
     * requests presenting the same valid old password would otherwise both pass the comparison
     * and both report success while only the later write survived. Every writer takes it, since a
     * guard one writer skips guarantees nothing: a racing UpdateLoginProfile would overwrite the
     * password a ChangePassword had just been told it could set.
     */
    private final Object loginProfileLock = new Object();

    /**
     * AWS-managed policies ({@code arn:<partition>:iam::aws:policy/...}), keyed by ARN, one map
     * per partition and built on first use. These are global: not owned by any account, so they
     * live here rather than in the account-partitioned {@link #policies} store, and
     * {@link #getPolicy} resolves them for any caller. The partition comes from the ARN a
     * caller names, so a China ARN resolves under any signing scope and lists in China scope.
     */
    private final Map<String, Map<String, IamPolicy>> awsManagedPoliciesByPartition = new ConcurrentHashMap<>();

    /**
     * Lazy so IAM never depends on Organizations at construction (Organizations already depends on
     * IAM). Null when the service is built by hand, where no organization exists.
     */
    @Inject
    Instance<ScpProvider> scpProvider;

    /**
     * Which delegation requests an identity owns, for the grant the guide gives its holder. Absent
     * in a unit test that builds this service directly, which then writes no such grant.
     */
    @Inject
    Instance<DelegationRequestOwnership> delegationRequestOwnership;

    /**
     * The organization an account's principals are in, read the same lazy way, so the keys that
     * say which organization a caller belongs to are answered by the service that holds it.
     * Absent in a unit test that builds this service directly, which then carries none of them.
     */
    @Inject
    Instance<PrincipalOrganization> principalOrganizations;

    /**
     * The keys that stand for an AWS service acting for one of its resources, which sign, and resolve to an account,
     * as any key does: those of every service issuing them, each over its own store.
     */
    private final Iterable<ServicePrincipalKeys> servicePrincipalKeys;

    /**
     * The service control policy levels that cap {@code accountId}, or null when SCPs do not apply
     * to it, for callers that evaluate a principal outside the request filter.
     */
    public List<List<String>> effectiveScpLevels(String accountId) {
        return scpProvider != null && scpProvider.isResolvable()
                ? scpProvider.get().effectiveScpLevels(accountId) : null;
    }

    /**
     * The organization {@code accountId} is in, for the three keys a request context carries for a
     * principal of that account, or empty when the account is in none and when Organizations is
     * not deployed. The keys are "populated for you" on every path rather than supplied by a
     * caller, which is why they are read here rather than asked of whoever builds the context.
     */
    public Optional<PrincipalOrganization.OrganizationContext> organizationContextOf(String accountId) {
        return principalOrganizations != null && principalOrganizations.isResolvable()
                ? principalOrganizations.get().organizationContextOf(accountId)
                : Optional.empty();
    }

    /** As the one below, issuing no service its keys: for a service built by hand. */
    public IamService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      Clock clock) {
        this(storageFactory, config, regionResolver, clock, List.<ServicePrincipalKeys>of());
    }

    @Inject
    public IamService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                      Clock clock, Instance<ServicePrincipalKeys> servicePrincipalKeys) {
        this(storageFactory, config, regionResolver, clock, (Iterable<ServicePrincipalKeys>) servicePrincipalKeys);
    }

    /** As the one above, with the keys of every service issuing them in {@code servicePrincipalKeys}. */
    private IamService(StorageFactory storageFactory, EmulatorConfig config, RegionResolver regionResolver,
                       Clock clock, Iterable<ServicePrincipalKeys> servicePrincipalKeys) {
        this(
            storageFactory.create("iam", "iam-users.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-groups.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-roles.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-policies.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-access-keys.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-instance-profiles.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-sessions.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-account-aliases.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-password-policy.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-login-profiles.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-oidc-providers.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-slr-deletions.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-org-root-features.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-credential-reports.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-virtual-mfa-devices.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-server-certificates.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-signing-certificates.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-ssh-public-keys.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-service-specific-credentials.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-account-properties.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-sts-preferences.json", new TypeReference<>() {}),
            storageFactory.create("iam", "iam-outbound-federation.json", new TypeReference<>() {}),
            // Kept in Organizations' storage mode, so it lives as long as the record of the closed accounts.
            storageFactory.createGlobal("organizations", "organizations-purged-access-keys.json",
                    new TypeReference<>() {}),
            regionResolver,
            config.services().iam().seedDeployerPrincipal(),
            config.services().iam().seedDeployerAccessKeyId(),
            config.services().iam().accountAlias().orElse(null),
            config.services().iam().outboundFederationIssuerId().orElse(null),
            PartnerPermissionBoundaries.load(config.services().iam().partnerPermissionBoundariesPath())
                    .documentsByArn(),
            clock,
            servicePrincipalKeys
        );
    }

    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               RegionResolver regionResolver) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions, regionResolver, false);
    }

    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions, regionResolver,
                seedDeployerPrincipal, Clock.systemUTC());
    }

    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               Clock clock) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, null, clock);
    }

    // 8-backend constructor (no org-root-features): kept for existing callers/tests;
    // delegates with an in-memory root-features backend.
    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, String> accountAliases,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, OpenIDConnectProvider> oidcProviders,
               StorageBackend<String, String> serviceLinkedRoleDeletions,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               String seededAccountAlias) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions,
                accountAliases, passwordPolicies, new InMemoryStorage<>(), oidcProviders,
                serviceLinkedRoleDeletions, new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, seededAccountAlias);
    }

    // 9-backend constructor (no alias/OIDC/SLR backends): kept for existing callers/tests;
    // delegates with in-memory backends for the omitted stores.
    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, OrganizationRootFeatures> orgRootFeatures,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions,
                new InMemoryStorage<>(), passwordPolicies, new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), orgRootFeatures,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, null);
    }

    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, String> accountAliases,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, LoginProfile> loginProfiles,
               StorageBackend<String, OpenIDConnectProvider> oidcProviders,
               StorageBackend<String, String> serviceLinkedRoleDeletions,
               StorageBackend<String, OrganizationRootFeatures> orgRootFeatures,
               StorageBackend<String, CredentialReport> credentialReports,
               StorageBackend<String, VirtualMfaDevice> virtualMfaDevices,
               StorageBackend<String, ServerCertificate> serverCertificates,
               StorageBackend<String, SigningCertificate> signingCertificates,
               StorageBackend<String, SshPublicKey> sshPublicKeys,
               StorageBackend<String, ServiceSpecificCredential> serviceCredentials,
               StorageBackend<String, String> accountProperties,
               StorageBackend<String, String> stsPreferences,
               StorageBackend<String, OutboundWebIdentityFederation> outboundFederation,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               String seededAccountAlias) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions, accountAliases,
                passwordPolicies, loginProfiles, oidcProviders, serviceLinkedRoleDeletions, orgRootFeatures,
                credentialReports, virtualMfaDevices, serverCertificates, signingCertificates, sshPublicKeys,
                serviceCredentials, accountProperties, stsPreferences, outboundFederation, new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, DEFAULT_DEPLOYER_ACCESS_KEY_ID, seededAccountAlias,
                null, Map.of(),
                Clock.systemUTC(), List.of());
    }

    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, String> accountAliases,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, LoginProfile> loginProfiles,
               StorageBackend<String, OpenIDConnectProvider> oidcProviders,
               StorageBackend<String, String> serviceLinkedRoleDeletions,
               StorageBackend<String, OrganizationRootFeatures> orgRootFeatures,
               StorageBackend<String, CredentialReport> credentialReports,
               StorageBackend<String, VirtualMfaDevice> virtualMfaDevices,
               StorageBackend<String, ServerCertificate> serverCertificates,
               StorageBackend<String, SigningCertificate> signingCertificates,
               StorageBackend<String, SshPublicKey> sshPublicKeys,
               StorageBackend<String, ServiceSpecificCredential> serviceCredentials,
               StorageBackend<String, String> accountProperties,
               StorageBackend<String, String> stsPreferences,
               StorageBackend<String, OutboundWebIdentityFederation> outboundFederation,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               String seededAccountAlias,
               Clock clock) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions, accountAliases,
                passwordPolicies, loginProfiles, oidcProviders, serviceLinkedRoleDeletions, orgRootFeatures,
                credentialReports, virtualMfaDevices, serverCertificates, signingCertificates, sshPublicKeys,
                serviceCredentials, accountProperties, stsPreferences, outboundFederation, new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, DEFAULT_DEPLOYER_ACCESS_KEY_ID, seededAccountAlias,
                null, Map.of(),
                clock, List.of());
    }

    /** As the one below, issuing no service its keys. */
    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, String> accountAliases,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, LoginProfile> loginProfiles,
               StorageBackend<String, OpenIDConnectProvider> oidcProviders,
               StorageBackend<String, String> serviceLinkedRoleDeletions,
               StorageBackend<String, OrganizationRootFeatures> orgRootFeatures,
               StorageBackend<String, CredentialReport> credentialReports,
               StorageBackend<String, VirtualMfaDevice> virtualMfaDevices,
               StorageBackend<String, ServerCertificate> serverCertificates,
               StorageBackend<String, SigningCertificate> signingCertificates,
               StorageBackend<String, SshPublicKey> sshPublicKeys,
               StorageBackend<String, ServiceSpecificCredential> serviceCredentials,
               StorageBackend<String, String> accountProperties,
               StorageBackend<String, String> stsPreferences,
               StorageBackend<String, OutboundWebIdentityFederation> outboundFederation,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               String seededDeployerAccessKeyId,
               String seededAccountAlias,
               String outboundFederationIssuerId,
               Map<String, String> partnerPermissionBoundaries,
               Clock clock) {
        this(users, groups, roles, policies, accessKeys, instanceProfiles, sessions, accountAliases,
                passwordPolicies, loginProfiles, oidcProviders, serviceLinkedRoleDeletions, orgRootFeatures,
                credentialReports, virtualMfaDevices, serverCertificates, signingCertificates, sshPublicKeys,
                serviceCredentials, accountProperties, stsPreferences, outboundFederation, new InMemoryStorage<>(),
                regionResolver, seedDeployerPrincipal, seededDeployerAccessKeyId, seededAccountAlias,
                outboundFederationIssuerId, partnerPermissionBoundaries, clock, List.of());
    }

    /**
     * The same with the permissions boundaries registered for a delegation partner, which no
     * account holds and no caller can create, and with the issuer UUID configured for the default
     * account. Every other constructor takes neither.
     */
    IamService(StorageBackend<String, IamUser> users,
               StorageBackend<String, IamGroup> groups,
               StorageBackend<String, IamRole> roles,
               StorageBackend<String, IamPolicy> policies,
               StorageBackend<String, AccessKey> accessKeys,
               StorageBackend<String, InstanceProfile> instanceProfiles,
               StorageBackend<String, SessionCredential> sessions,
               StorageBackend<String, String> accountAliases,
               StorageBackend<String, AccountPasswordPolicy> passwordPolicies,
               StorageBackend<String, LoginProfile> loginProfiles,
               StorageBackend<String, OpenIDConnectProvider> oidcProviders,
               StorageBackend<String, String> serviceLinkedRoleDeletions,
               StorageBackend<String, OrganizationRootFeatures> orgRootFeatures,
               StorageBackend<String, CredentialReport> credentialReports,
               StorageBackend<String, VirtualMfaDevice> virtualMfaDevices,
               StorageBackend<String, ServerCertificate> serverCertificates,
               StorageBackend<String, SigningCertificate> signingCertificates,
               StorageBackend<String, SshPublicKey> sshPublicKeys,
               StorageBackend<String, ServiceSpecificCredential> serviceCredentials,
               StorageBackend<String, String> accountProperties,
               StorageBackend<String, String> stsPreferences,
               StorageBackend<String, OutboundWebIdentityFederation> outboundFederation,
               StorageBackend<String, String> purgedAccessKeys,
               RegionResolver regionResolver,
               boolean seedDeployerPrincipal,
               String seededDeployerAccessKeyId,
               String seededAccountAlias,
               String outboundFederationIssuerId,
               Map<String, String> partnerPermissionBoundaries,
               Clock clock,
               Iterable<ServicePrincipalKeys> servicePrincipalKeys) {
        this.users = users;
        this.groups = groups;
        this.roles = roles;
        this.policies = policies;
        this.accessKeys = accessKeys;
        this.instanceProfiles = instanceProfiles;
        this.sessions = sessions;
        this.accountAliases = accountAliases;
        this.passwordPolicies = passwordPolicies;
        this.loginProfiles = loginProfiles;
        this.oidcProviders = oidcProviders;
        this.serviceLinkedRoleDeletions = serviceLinkedRoleDeletions;
        this.orgRootFeatures = orgRootFeatures;
        this.credentialReports = credentialReports;
        this.virtualMfaDevices = virtualMfaDevices;
        this.serverCertificates = serverCertificates;
        this.signingCertificates = signingCertificates;
        this.sshPublicKeys = sshPublicKeys;
        this.serviceCredentials = serviceCredentials;
        this.accountProperties = accountProperties;
        this.stsPreferences = stsPreferences;
        this.outboundFederation = outboundFederation;
        this.purgedAccessKeys = purgedAccessKeys;
        this.regionResolver = regionResolver;
        this.seedDeployerPrincipal = seedDeployerPrincipal;
        this.seededDeployerAccessKeyId = seededDeployerAccessKeyId;
        this.seededAccountAlias = seededAccountAlias;
        // A declared-but-empty setting means the same as no setting, which is how a compose file
        // spells "not fixed" once it lists the variable so a stack can override it.
        this.outboundFederationIssuerId = outboundFederationIssuerId == null
                || outboundFederationIssuerId.isBlank() ? null : outboundFederationIssuerId;
        this.partnerPermissionBoundaries = Map.copyOf(partnerPermissionBoundaries);
        this.clock = clock;
        this.servicePrincipalKeys = servicePrincipalKeys;
    }

    @PostConstruct
    void seedDefaults() {
        keepStoredTrustPolicyPrincipals();
        seedAwsManagedPolicies();
        if (seedDeployerPrincipal) {
            seedDefaultDeployerPrincipal();
        }
        seedConfiguredAccountAlias();
        validateConfiguredOutboundFederationIssuer();
        reportIgnoredOutboundFederationIssuer(outboundFederation.get(OUTBOUND_FEDERATION_KEY)
                .map(OutboundWebIdentityFederation::getIssuerIdentifier)
                .orElse(null));
    }

    private Map<String, IamPolicy> awsManagedPolicies(String partition) {
        return awsManagedPoliciesByPartition.computeIfAbsent(partition, IamService::buildAwsManagedPolicies);
    }

    /** The managed policy catalog of the partition an ARN names, or empty for an unpublished one. */
    private Map<String, IamPolicy> awsManagedPoliciesFor(String managedPolicyArn) {
        try {
            return awsManagedPolicies(AwsArnUtils.parse(managedPolicyArn).partition());
        } catch (IllegalArgumentException ignored) {
            // Only reached for an ARN that already matched the managed-policy pattern but names a
            // partition AWS does not publish: no catalog exists there, so no policy resolves.
            return Map.of();
        }
    }

    private static Map<String, IamPolicy> buildAwsManagedPolicies(String partition) {
        Map<String, IamPolicy> catalog = new LinkedHashMap<>();
        for (AwsManagedPolicies.ManagedPolicyDef def : AwsManagedPolicies.forPartition(partition)) {
            String arn = def.arn();
            // The bundled document is the policy's current default version, served under the
            // version id AWS actually reports for it (v3 for AmazonS3ReadOnlyAccess, v1 for
            // AdministratorAccess) so GetPolicy/ListPolicyVersions match a real account.
            // Superseded versions are not bundled, so they resolve to NoSuchEntity.
            Instant now = Instant.now();
            Instant updateDate = def.updateDate() != null ? def.updateDate() : now;
            Instant createDate = def.createDate() != null ? def.createDate() : updateDate;
            PolicyVersion defaultVersion = new PolicyVersion(
                    def.defaultVersionId(), def.document(), true, updateDate);
            catalog.put(arn.toLowerCase(Locale.ROOT), new IamPolicy("ANPA" + randomId(16), def.name(), def.path(), arn,
                    def.description(), defaultVersion, createDate, updateDate));
        }
        return catalog;
    }

    /**
     * Makes the AWS-managed policy catalog available.
     *
     * <p>The catalog itself is the single source of truth: {@link #getPolicy} resolves
     * {@code arn:aws:iam::aws:policy/*} from it directly, and {@link #listPolicies} reads
     * the AWS scope from it too. Earlier versions also mirrored every entry into the
     * default-account store, but that copy was never read back — {@code listPolicies}
     * explicitly filters AWS-managed ARNs out of the local scan to avoid listing them
     * twice — and writing the full published catalog to disk on every start costs about a
     * megabyte of persisted state and several seconds of startup for nothing.
     */
    void seedAwsManagedPolicies() {
        LOG.debugv("AWS managed policy catalog available: {0} policies",
                awsManagedPolicies(regionResolver.getDefaultPartition()).size());
    }

    private void seedConfiguredAccountAlias() {
        if (seededAccountAlias == null || seededAccountAlias.isBlank()) {
            return;
        }
        validateAccountAlias(seededAccountAlias);
        Optional<String> stored = accountAliases.get(ACCOUNT_ALIAS_KEY);
        if (stored.isEmpty()) {
            accountAliases.put(ACCOUNT_ALIAS_KEY, seededAccountAlias);
            LOG.infov("Seeded IAM account alias: {0}", seededAccountAlias);
        } else if (!stored.get().equals(seededAccountAlias)) {
            // Under persistent storage the alias outlives the process, so a changed configuration
            // value is ignored on later starts. Say so rather than leaving it to be puzzled out.
            LOG.debugv("Configured IAM account alias {0} ignored; {1} is already stored",
                    seededAccountAlias, stored.get());
        }
    }

    /**
     * Refuses an issuer UUID configured outside the form IAM mints, at startup rather than on the
     * enable that would have used it. The form is not cosmetic: the discovery routes resolve an
     * issuer back to its account by that UUID, so a setting outside it fixes an issuer no route
     * answers for.
     */
    private void validateConfiguredOutboundFederationIssuer() {
        if (outboundFederationIssuerId != null
                && !ISSUER_ID.matcher(outboundFederationIssuerId).matches()) {
            throw new IllegalArgumentException("floci.services.iam.outbound-federation-issuer-id must be "
                    + "a lowercase UUID, the form IAM mints for an issuer: " + outboundFederationIssuerId);
        }
    }

    /**
     * Reports {@code storedIssuer} overriding the configured one. An issuer is minted once and
     * outlives a disable, so once the default account has one the setting cannot take hold, and
     * both places that find an issuer already stored reach this: the start, where nothing else says
     * the configured one went unused, and the enable re-enabling a disabled feature. Outside a
     * request the store reads the default account, which is the one the setting names.
     */
    private void reportIgnoredOutboundFederationIssuer(String storedIssuer) {
        if (!configuredIssuerApplies() || storedIssuer == null
                || storedIssuer.startsWith("https://" + outboundFederationIssuerId + ".")) {
            return;
        }
        LOG.debugv("Configured outbound web identity issuer {0} ignored; {1} is already stored",
                outboundFederationIssuerId, storedIssuer);
    }

    private void seedDefaultDeployerPrincipal() {
        // The legacy default stays accepted so setups signing with floci / floci keep working.
        // Any other ID IAM would not issue is refused at startup rather than seeded as a key that
        // DeleteAccessKey and UpdateAccessKey could never take.
        if (!DEFAULT_DEPLOYER_ACCESS_KEY_ID.equals(seededDeployerAccessKeyId)
                && (seededDeployerAccessKeyId == null
                        || !ACCESS_KEY_ID_PATTERN.matcher(seededDeployerAccessKeyId).matches())) {
            throw new IllegalArgumentException("floci.services.iam.seed-deployer-access-key-id must be "
                    + DEFAULT_DEPLOYER_ACCESS_KEY_ID + " or 16 to 128 characters matching [\\w]+, as IAM "
                    + "requires of an access key ID: " + seededDeployerAccessKeyId);
        }
        String adminPolicyArn = AwsManagedPolicies.arnPrefix(regionResolver.getDefaultPartition())
                + "/AdministratorAccess";
        IamUser user = users.get(DEFAULT_DEPLOYER_USER)
                .orElseGet(() -> {
                    String userId = "AIDA" + randomId(16);
                    String arn = iamArn("user", "/", DEFAULT_DEPLOYER_USER);
                    IamUser seededUser = new IamUser(userId, DEFAULT_DEPLOYER_USER, "/", arn);
                    users.put(DEFAULT_DEPLOYER_USER, seededUser);
                    LOG.infov("Seeded default IAM deployer user: {0}", DEFAULT_DEPLOYER_USER);
                    return seededUser;
                });
        if (!user.getAttachedPolicyArns().contains(adminPolicyArn)) {
            user.getAttachedPolicyArns().add(adminPolicyArn);
            users.put(DEFAULT_DEPLOYER_USER, user);
        }
        synchronized (accessKeyLock) {
            // Under persistent storage a key seeded under an earlier ID outlives a change of ID. It
            // signs with the same public secret, and while it exists DeleteUser refuses the user, so
            // it goes. A key created for the deployer has a secret of its own and stays.
            for (AccessKey earlier : userAccessKeys(DEFAULT_DEPLOYER_USER)) {
                if (!earlier.getAccessKeyId().equals(seededDeployerAccessKeyId)
                        && DEFAULT_DEPLOYER_SECRET_ACCESS_KEY.equals(earlier.getSecretAccessKey())) {
                    accessKeys.delete(earlier.getAccessKeyId());
                    LOG.infov("Deleted IAM deployer access key seeded under an earlier ID: {0}",
                            earlier.getAccessKeyId());
                }
            }
            if (accessKeys.get(seededDeployerAccessKeyId).isEmpty()) {
                accessKeys.put(seededDeployerAccessKeyId, new AccessKey(
                        seededDeployerAccessKeyId,
                        DEFAULT_DEPLOYER_SECRET_ACCESS_KEY,
                        DEFAULT_DEPLOYER_USER));
                LOG.infov("Seeded default IAM deployer access key: {0}", seededDeployerAccessKeyId);
            }
        }
    }

    // =========================================================================
    // Users
    // =========================================================================

    public IamUser createUser(String userName, String path) {
        return createUser(userName, path, null);
    }

    public IamUser createUser(String userName, String path, String permissionsBoundaryArn) {
        if (permissionsBoundaryArn != null) {
            permissionsBoundaryArn =
                    requirePolicy(permissionsBoundaryArn, PolicyNotFound.BOUNDARY).getArn();
        }
        synchronized (resourceNameLock) {
            if (containsNameIgnoreCase(users, IamUser::getUserName, userName)) {
                throw new AwsException("EntityAlreadyExists",
                        "User with name " + userName + " already exists.", 409);
            }
            String userId = "AIDA" + randomId(16);
            String normalizedPath = normalizePath(path);
            String arn = iamArn("user", normalizedPath, userName);
            IamUser user = new IamUser(userId, userName, normalizedPath, arn);
            user.setPermissionsBoundaryArn(permissionsBoundaryArn);
            users.put(userName, user);
            LOG.infov("Created IAM user: {0}", userName);
            return user;
        }
    }

    public IamUser getUser(String userName) {
        if (userName == null) {
            throw new AwsException("NoSuchEntity",
                    "The user with name null cannot be found.", 404);
        }
        return users.get(userName)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The user with name " + userName + " cannot be found.", 404));
    }

    /** The IAM user that owns the given access key id, when it is a real stored key. */
    public Optional<String> findUserNameByAccessKeyId(String accessKeyId) {
        if (accessKeyId == null) {
            return Optional.empty();
        }
        return accessKeys.get(accessKeyId).map(AccessKey::getUserName);
    }

    /** The account this request's IAM entities are read from, or null outside account-aware storage. */
    public String requestAccountId() {
        return users instanceof AccountAwareStorageBackend<IamUser> aware ? aware.accountId() : null;
    }

    /**
     * The owner of a key in the calling account, for a read that is not the owner's own request.
     * Unlike {@link #findUserNameByAccessKeyId}, this never migrates: an unprefixed
     * pre-multi-account key belongs to the default account and is only read in place, so another
     * account asking (even one with a same-named user) neither learns the owner nor moves the key.
     */
    public Optional<String> findAccessKeyOwnerInThisAccount(String accessKeyId) {
        if (accessKeyId == null) {
            return Optional.empty();
        }
        if (!(accessKeys instanceof AccountAwareStorageBackend<AccessKey>)) {
            return findUserNameByAccessKeyId(accessKeyId);
        }
        return findAccessKeyInThisAccount(accessKeyId).map(AccessKey::getUserName);
    }

    /**
     * A key in the calling account, read as {@link #findAccessKeyOwnerInThisAccount} reads it, for
     * {@code GetAccessKeyLastUsed}, which answers its owner and its last use.
     */
    public Optional<AccessKey> findAccessKeyInThisAccount(String accessKeyId) {
        if (accessKeyId == null) {
            return Optional.empty();
        }
        if (!(accessKeys instanceof AccountAwareStorageBackend<AccessKey> aware)) {
            return accessKeys.get(accessKeyId);
        }
        String accountId = aware.accountId();
        return aware.getForAccount(accountId, accessKeyId)
                .or(() -> aware.getLegacyForAccount(accountId, accessKeyId));
    }

    public void deleteUser(String userName) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            if (!user.getAttachedPolicyArns().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DETACH_POLICIES_FIRST, 409);
            }
            if (!user.getGroupNames().isEmpty()) {
                throw new AwsException("DeleteConflict",
                        "Cannot delete entity, must remove users from group first.", 409);
            }
            if (loginProfiles.get(userName).isPresent()) {
                throw new AwsException("DeleteConflict",
                        "Cannot delete entity, must delete login profile first.", 409);
            }
            if (!user.getInlinePolicies().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DELETE_POLICIES_FIRST, 409);
            }
            // The credential locks are held across the delete rather than just the checks:
            // CreateAccessKey, UploadSigningCertificate and EnableMFADevice each confirm the user
            // under their own lock, so none of them can interleave into a credential owned by a
            // user that is already gone. Access keys are the outermost of the five here, and
            // UpdateUser takes that lock on its own rather than inside the others, so no two of
            // them are ever held in opposite orders.
            synchronized (accessKeyLock) {
                if (!userAccessKeys(userName).isEmpty()) {
                    throw new AwsException("DeleteConflict",
                            "Cannot delete entity, must delete access keys first.", 409);
                }
                synchronized (serviceCredentialLock) {
                    // AWS lists these among the items to remove first, under their CodeCommit
                    // name: "Git credentials (DeleteServiceSpecificCredential)". Unlike the
                    // cases above it has no message of its own: AWS falls back to the generic
                    // referenced-objects wording here.
                    if (!userServiceCredentials(userName).isEmpty()) {
                        throw new AwsException("DeleteConflict",
                                "Cannot delete entity, must remove referenced objects first.", 409);
                    }
                    synchronized (sshPublicKeyLock) {
                        if (!userSshPublicKeys(userName).isEmpty()) {
                            throw new AwsException("DeleteConflict",
                                    "Cannot delete entity, must delete SSH public keys first.", 409);
                        }
                        synchronized (signingCertificateLock) {
                            if (!userSigningCertificates(userName).isEmpty()) {
                                throw new AwsException("DeleteConflict",
                                        "Cannot delete entity, must delete signing certificates first.", 409);
                            }
                            synchronized (mfaDeviceLock) {
                                if (!mfaDevicesForUser(userName).isEmpty()) {
                                    throw new AwsException("DeleteConflict",
                                            "Cannot delete entity, must deactivate MFA device first.", 409);
                                }
                                users.delete(userName);
                            }
                        }
                    }
                }
            }
            LOG.infov("Deleted IAM user: {0}", userName);
        }
    }

    public List<IamUser> listUsers(String pathPrefix) {
        String prefix = pathPrefix != null ? pathPrefix : "/";
        return users.scan(k -> true).stream()
                .filter(u -> u.getPath().startsWith(prefix))
                .sorted(Comparator.comparing(IamUser::getUserName))
                .toList();
    }

    public void updateUser(String userName, String newUserName, String newPath) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            if (newUserName != null && !newUserName.equals(userName)) {
                boolean nameTaken = resourcesInCurrentAccount(users)
                        .filter(existing -> !existing.getUserId().equals(user.getUserId()))
                        .anyMatch(existing -> existing.getUserName().equalsIgnoreCase(newUserName));
                if (nameTaken) {
                    throw new AwsException("EntityAlreadyExists",
                            "User with name " + newUserName + " already exists.", 409);
                }
                // The rename publishes the user under its new name and moves the credentials that
                // DeleteUser refuses to delete a user over: its MFA devices, its signing
                // certificates and its SSH public keys. Each moves under the lock DeleteUser checks it with, because split
                // across that lock a DeleteUser for the new name could land after the user is
                // published but before the credential follows, see none, and delete a user whose
                // credential is about to be reassigned to it. The two locks are taken in the same
                // order DeleteUser takes them, so the nesting cannot deadlock.
                synchronized (serviceCredentialLock) {
                    List<ServiceSpecificCredential> credentialsToMove =
                            userServiceCredentials(userName);
                    synchronized (sshPublicKeyLock) {
                        List<SshPublicKey> sshKeysToMove = userSshPublicKeys(userName);
                        synchronized (signingCertificateLock) {
                            List<SigningCertificate> certificatesToMove = userSigningCertificates(userName);
                            synchronized (mfaDeviceLock) {
                                users.delete(userName);
                                user.setUserName(newUserName);
                                if (newPath != null) {
                                    user.setPath(normalizePath(newPath));
                                }
                                user.setArn(iamArnBeside(user.getArn(), "user", user.getPath(), newUserName));
                                users.put(newUserName, user);
                                for (VirtualMfaDevice device : mfaDevicesForUser(userName)) {
                                    device.setUserName(newUserName);
                                    virtualMfaDevices.put(device.getSerialNumber(), device);
                                }
                            }
                            for (SigningCertificate certificate : certificatesToMove) {
                                certificate.setUserName(newUserName);
                                signingCertificates.put(certificate.getCertificateId(), certificate);
                            }
                        }
                        for (SshPublicKey key : sshKeysToMove) {
                            key.setUserName(newUserName);
                            sshPublicKeys.put(key.getSshPublicKeyId(), key);
                        }
                    }
                    for (ServiceSpecificCredential credential : credentialsToMove) {
                        credential.setUserName(newUserName);
                        serviceCredentials.put(
                                credential.getServiceSpecificCredentialId(), credential);
                    }
                }
                synchronized (loginProfileLock) {
                    loginProfiles.get(userName).ifPresent(profile -> {
                        loginProfiles.delete(userName);
                        profile.setUserName(newUserName);
                        loginProfiles.put(newUserName, profile);
                    });
                }
                synchronized (accessKeyLock) {
                    // Read inside the lock that rewrites them, the way each credential above is
                    // read inside its own: a DeleteAccessKey landing between a read taken earlier
                    // and this loop would be undone, the deleted key coming back under the new
                    // name and still authenticating.
                    for (AccessKey key : userAccessKeys(userName)) {
                        key.setUserName(newUserName);
                        accessKeys.put(key.getAccessKeyId(), key);
                    }
                }
                for (String groupName : user.getGroupNames()) {
                    groups.get(groupName).ifPresent(group -> {
                        group.getUserNames().remove(userName);
                        group.getUserNames().add(newUserName);
                        groups.put(groupName, group);
                    });
                }
            } else {
                if (newPath != null) {
                    user.setPath(normalizePath(newPath));
                    user.setArn(iamArnBeside(user.getArn(), "user", user.getPath(), userName));
                }
                users.put(userName, user);
            }
        }
    }

    /**
     * Runs several changes to the user of this name as one step, as {@link #withRole} does for a role. A
     * group cannot be recreated and the user's tags cannot change in between either.
     */
    public <T> T withUser(String userName, Function<IamUser, T> operation) {
        synchronized (resourceNameLock) {
            synchronized (tagLock) {
                IamUser user = getUser(userName);
                return operation.apply(user);
            }
        }
    }

    public void tagUser(String userName, Map<String, String> newTags) {
        synchronized (tagLock) {
            IamUser user = getUser(userName);
            user.setTags(mergeTagsWithinQuota(user.getTags(), newTags, "TagUser", true));
            users.put(userName, user);
        }
    }

    public void untagUser(String userName, List<String> tagKeys) {
        synchronized (tagLock) {
            IamUser user = getUser(userName);
            removeTagsCaseInsensitive(user.getTags(), tagKeys);
            users.put(userName, user);
        }
    }

    public Map<String, String> listUserTags(String userName) {
        return getUser(userName).getTags();
    }

    // =========================================================================
    // Groups
    // =========================================================================

    public IamGroup createGroup(String groupName, String path) {
        synchronized (resourceNameLock) {
            if (containsNameIgnoreCase(groups, IamGroup::getGroupName, groupName)) {
                throw new AwsException("EntityAlreadyExists",
                        "Group with name " + groupName + " already exists.", 409);
            }
            String groupId = "AGPA" + randomId(16);
            String normalizedPath = normalizePath(path);
            String arn = iamArn("group", normalizedPath, groupName);
            IamGroup group = new IamGroup(groupId, groupName, normalizedPath, arn);
            groups.put(groupName, group);
            LOG.infov("Created IAM group: {0}", groupName);
            return group;
        }
    }

    public IamGroup getGroup(String groupName) {
        return groups.get(groupName).orElseThrow(() -> groupNotFound(groupName));
    }

    private static AwsException groupNotFound(String groupName) {
        return new AwsException("NoSuchEntity", "The group with name " + groupName + " cannot be found.", 404);
    }

    /**
     * Looks up a group by name in a specific account's namespace, without throwing when absent.
     * Mirrors {@link #findUser(String, String)}, and exists for the same reason: a caller
     * resolving a group's ARN has only the name, and the path that completes that ARN is held by
     * the stored group.
     */
    public Optional<IamGroup> findGroup(String accountId, String groupName) {
        if (groups instanceof AccountAwareStorageBackend<IamGroup> aware) {
            return aware.getForAccount(accountId, groupName);
        }
        return groups.get(groupName);
    }

    public void updateGroup(String groupName, String newGroupName, String newPath) {
        validateIamResourceName(groupName, "GroupName");
        if (newGroupName != null) {
            validateIamResourceName(newGroupName, "NewGroupName");
        }
        validateIamPath(newPath, "NewPath");
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            if (newGroupName != null && !newGroupName.equals(groupName)) {
                boolean nameTaken = resourcesInCurrentAccount(groups)
                        .filter(existing -> !existing.getGroupId().equals(group.getGroupId()))
                        .anyMatch(existing -> existing.getGroupName().equalsIgnoreCase(newGroupName));
                if (nameTaken) {
                    throw new AwsException("EntityAlreadyExists",
                            "Group with name " + newGroupName + " already exists.", 409);
                }
                groups.delete(groupName);
                group.setGroupName(newGroupName);
                if (newPath != null) {
                    group.setPath(normalizePath(newPath));
                }
                group.setArn(iamArnBeside(group.getArn(), "group", group.getPath(), newGroupName));
                groups.put(newGroupName, group);
                // Keep member references in sync so group policies still resolve after a rename.
                for (String memberName : group.getUserNames()) {
                    users.get(memberName).ifPresent(member -> {
                        member.getGroupNames().remove(groupName);
                        member.getGroupNames().add(newGroupName);
                        users.put(memberName, member);
                    });
                }
            } else {
                if (newPath != null) {
                    group.setPath(normalizePath(newPath));
                    group.setArn(iamArnBeside(group.getArn(), "group", group.getPath(), groupName));
                }
                groups.put(groupName, group);
            }
        }
    }

    public void deleteGroup(String groupName) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            if (!group.getAttachedPolicyArns().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DETACH_POLICIES_FIRST, 409);
            }
            if (!group.getInlinePolicies().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DELETE_POLICIES_FIRST, 409);
            }
            if (!group.getUserNames().isEmpty()) {
                throw new AwsException("DeleteConflict",
                        "Cannot delete entity, must remove users from group first.", 409);
            }
            groups.delete(groupName);
            LOG.infov("Deleted IAM group: {0}", groupName);
        }
    }

    public List<IamGroup> listGroups(String pathPrefix) {
        String prefix = pathPrefix != null ? pathPrefix : "/";
        return groups.scan(k -> true).stream()
                .filter(g -> g.getPath().startsWith(prefix))
                .sorted(Comparator.comparing(IamGroup::getGroupName))
                .toList();
    }

    public void addUserToGroup(String groupName, String userName) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            IamUser user = getUser(userName);
            // Counted under the lock the add takes, so two adds cannot both see room for one more group; a user
            // already in the group takes no more room.
            if (!user.getGroupNames().contains(groupName) && user.getGroupNames().size() >= MAX_GROUPS_PER_USER) {
                throw IamQuotaRefusals.limitExceeded("AddUserToGroup", userName);
            }
            if (!group.getUserNames().contains(userName)) {
                group.getUserNames().add(userName);
                groups.put(groupName, group);
            }
            if (!user.getGroupNames().contains(groupName)) {
                user.getGroupNames().add(groupName);
                users.put(userName, user);
            }
        }
    }

    public void removeUserFromGroup(String groupName, String userName) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            IamUser user = getUser(userName);
            group.getUserNames().remove(userName);
            groups.put(groupName, group);
            user.getGroupNames().remove(groupName);
            users.put(userName, user);
        }
    }

    public List<IamGroup> listGroupsForUser(String userName) {
        IamUser user = getUser(userName);
        return user.getGroupNames().stream()
                .flatMap(gn -> groups.get(gn).stream())
                .toList();
    }

    // =========================================================================
    // Roles
    // =========================================================================

    public IamRole createRole(String roleName, String path, String assumeRolePolicyDocument,
                              String description, int maxSessionDuration, Map<String, String> tags) {
        return createRole(roleName, path, assumeRolePolicyDocument, description, maxSessionDuration, tags, null);
    }

    public IamRole createRole(String roleName, String path, String assumeRolePolicyDocument,
                              String description, int maxSessionDuration, Map<String, String> tags,
                              String permissionsBoundaryArn) {
        return createRole(roleName, path, assumeRolePolicyDocument, description, maxSessionDuration, tags,
                permissionsBoundaryArn, false);
    }

    /**
     * Creates the role. Only {@link #createServiceLinkedRole} makes a {@code serviceLinked} one, under the path and
     * name prefix CreateRole refuses for any other, with the refusal AWS was recorded answering
     * ({@link ServiceLinkedRoleRefusals#reserved}).
     */
    private IamRole createRole(String roleName, String path, String assumeRolePolicyDocument,
                               String description, int maxSessionDuration, Map<String, String> tags,
                               String permissionsBoundaryArn, boolean serviceLinked) {
        validateRoleName(roleName);
        String normalizedPath = normalizePath(path);
        if (!serviceLinked) {
            // The path the role would be stored under, as a caller giving no leading slash would still put it there.
            ServiceLinkedRoleRefusals.reserved("CreateRole", Map.of("RoleName", roleName, "Path", normalizedPath))
                    .ifPresent(refusal -> {
                        throw refusal;
                    });
        }
        IamPolicyDocuments.checkTrustPolicy(assumeRolePolicyDocument);
        if (!serviceLinked) {
            // The trust document IAM writes for a service-linked role is IAM's own, not a caller's to resolve.
            IamPrincipalRefusals.checkTrustPolicy("CreateRole", assumeRolePolicyDocument, this::holdsPrincipal);
        }
        validateRoleDescription(description);
        if (permissionsBoundaryArn != null) {
            permissionsBoundaryArn = requireBoundaryPolicy(permissionsBoundaryArn); // validate before creation
        }
        synchronized (resourceNameLock) {
            if (containsNameIgnoreCase(roles, IamRole::getRoleName, roleName)) {
                throw new AwsException("EntityAlreadyExists",
                        "Role with name " + roleName + " already exists.", 409);
            }
            String roleId = "AROA" + randomId(16);
            String arn = iamArn("role", normalizedPath, roleName);
            IamRole role = new IamRole(roleId, roleName, normalizedPath, arn, assumeRolePolicyDocument);
            keepTrustPolicyPrincipals(role);
            role.setDescription(description);
            role.setPermissionsBoundaryArn(permissionsBoundaryArn);
            if (maxSessionDuration > 0) {
                role.setMaxSessionDuration(maxSessionDuration);
            }
            if (tags != null) {
                // The count is the request's own bound (botocore's tagListType), refused before the service by
                // the query handler and by the CloudFormation provisioner alike; a new role merges into nothing.
                role.setTags(mergeTags(role.getTags(), tags, true));
            }
            roles.put(roleName, role);
            LOG.infov("Created IAM role: {0}", roleName);
            return role;
        }
    }

    /**
     * Creates a role IAM Identity Center makes, as its service-linked role does (its guide allows it
     * {@code iam:CreateRole} on such a role), and marks it Identity Center's: the one kind of role
     * {@link IdentityCenterRoles} refuses the account changes to. Its name is the prefix and its path starts with the
     * path the guide gives Identity Center's roles ({@link IdentityCenterRoles#madeWith}), each followed by what
     * Identity Center adds to it.
     */
    public IamRole createIdentityCenterRole(String nameSuffix, String subPath, String assumeRolePolicyDocument) {
        IdentityCenterRoles.Reserved reserved = IdentityCenterRoles.madeWith();
        String roleName = reserved.namePrefix() + nameSuffix;
        synchronized (resourceNameLock) {
            IamRole role = createRole(roleName, reserved.path() + subPath, assumeRolePolicyDocument, null, 0, null);
            role.setIdentityCenterRole(true);
            roles.put(roleName, role);
            return role;
        }
    }

    public IamRole getRole(String roleName) {
        return roles.get(roleName)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The role with name " + roleName + " cannot be found.", 404));
    }

    public IamRole getValidatedRole(String roleName) {
        validateRoleName(roleName);
        return getRole(roleName);
    }

    /**
     * Looks up a role by name in a specific account's namespace, without throwing when absent.
     *
     * <p>Roles are account-namespaced, so a cross-account caller (e.g. STS AssumeRole) must resolve
     * the role in its owning account — taken from the role ARN — rather than the request's account.
     */
    public Optional<IamRole> findRole(String accountId, String roleName) {
        if (roles instanceof AccountAwareStorageBackend<IamRole> aware) {
            return aware.getForAccount(accountId, roleName);
        }
        return roles.get(roleName);
    }

    /**
     * Creates the account access role AWS Organizations preconfigures in a member account it
     * just created ({@code CreateAccount}'s {@code RoleName}, default
     * {@code OrganizationAccountAccessRole}), in that account's own namespace: the
     * management account is the caller here, so the whole creation runs inside
     * {@link RequestScopes#callAs(String, Supplier)} as the new account, and
     * {@link #createRole} and {@link #attachRolePolicy} validate the name, mint the ARN
     * and store the role the way every other IAM role goes.
     *
     * <p>The role matches the one AWS creates: it trusts the management account, through the
     * account-root principal AWS's generated trust policy names, and carries the
     * {@code AdministratorAccess} AWS-managed policy. The account is fresh, so the name
     * cannot collide; a role that is there anyway is returned rather than failing an account
     * creation AWS would have completed: {@link #createRole} answers
     * {@code EntityAlreadyExists} for it, that one error is caught here, and anything
     * else propagates.
     */
    public IamRole provisionAccountAccessRole(String accountId, String roleName, String managementAccountId) {
        String trustPolicy = RoleTrustPolicies.managementAccount(
                regionResolver.buildGlobalArn("iam", managementAccountId, "root"));
        String administratorAccess = AwsManagedPolicies.arnPrefix(regionResolver.getPartition())
                + "/AdministratorAccess";
        return RequestScopes.callAs(accountId, () -> {
            try {
                IamRole role = createRole(roleName, "/", trustPolicy, null, 0, null);
                attachRolePolicy(roleName, administratorAccess);
                LOG.infov("Created account access role {0} in account {1}", roleName, accountId);
                return role;
            } catch (AwsException alreadyExists) {
                if (!"EntityAlreadyExists".equals(alreadyExists.getErrorCode())) {
                    throw alreadyExists;
                }
                return getRole(roleName);
            }
        });
    }

    /**
     * roleDescriptionType: at most 1000 characters of the set AWS publishes, which admits tab,
     * newline and carriage return and no other control character. Enforced wherever a role
     * description is taken, so {@code CreateRole}, {@code UpdateRole},
     * {@code UpdateRoleDescription} and {@code CreateServiceLinkedRole} answer the same way, and
     * so a character XML cannot carry never reaches a stored role: {@code XmlBuilder} escapes the
     * five entities and passes everything else through, which would make the {@code Role} this
     * action and {@code GetRole} answer unparsable.
     *
     * <p>The rendering names the member and not the offending value, which is IAM's form
     * throughout. It also keeps the refused description out of the error body, where a control
     * character would break the answer it is being refused for.
     */
    private static void validateRoleDescription(String description) {
        if (description == null) {
            return;
        }
        String constraint;
        if (description.length() > ROLE_DESCRIPTION_MAX_LENGTH) {
            constraint = "Member must have length less than or equal to " + ROLE_DESCRIPTION_MAX_LENGTH;
        } else if (!ROLE_DESCRIPTION_PATTERN.matcher(description).matches()) {
            constraint = "Member must satisfy regular expression pattern: " + ROLE_DESCRIPTION_PATTERN_TEXT;
        } else {
            return;
        }
        throw SmithyValidationErrors.validationError(
                "Value at 'description' failed to satisfy constraint: " + constraint);
    }

    /** roleNameType: 1-64 characters of {@code [\w+=,.@-]}, reported the way AWS reports a model constraint. */
    private static void validateRoleName(String roleName) {
        String constraint;
        if (roleName == null) {
            constraint = "Member must not be null";
        } else if (roleName.isEmpty()) {
            constraint = "Member must have length greater than or equal to 1";
        } else if (roleName.length() > ROLE_NAME_MAX_LENGTH) {
            constraint = "Member must have length less than or equal to " + ROLE_NAME_MAX_LENGTH;
        } else if (!ROLE_NAME_PATTERN.matcher(roleName).matches()) {
            constraint = "Member must satisfy regular expression pattern: " + ROLE_NAME_PATTERN.pattern();
        } else {
            return;
        }
        if (roleName == null) {
            throw IamValidationErrors.notNull("roleName");
        }
        throw IamValidationErrors.validationError("roleName", roleName, constraint);
    }

    /**
     * Whether {@code requestedRoleArn} names {@code role}: same account, same path and name, no region.
     *
     * <p>The ARN's partition only has to be well formed. One process serves several partitions but
     * keeps one IAM namespace per account, so a role ARN from another partition resolves to the
     * account's one role (see the partitions guide). STS AssumeRole and EKS Pod Identity both match
     * role ARNs through here so they accept the same ARNs.
     */
    public static boolean roleArnMatches(String requestedRoleArn, IamRole role) {
        if (requestedRoleArn == null || role == null || !AwsArnUtils.isArn(requestedRoleArn)) {
            return false;
        }
        AwsArnUtils.Arn requested = AwsArnUtils.parse(requestedRoleArn);
        if (!"iam".equals(requested.service())
                || !requested.partition().matches(AwsArnUtils.PARTITION_REGEX)) {
            return false;
        }
        String storedArn = role.getArn();
        if (storedArn != null && AwsArnUtils.isArn(storedArn)) {
            AwsArnUtils.Arn stored = AwsArnUtils.parse(storedArn);
            return requested.accountId().equals(stored.accountId())
                    && requested.region().equals(stored.region())
                    && requested.resource().equals(stored.resource());
        }
        String expectedResource = "role" + normalizePath(role.getPath()) + role.getRoleName();
        return requested.region().isEmpty() && requested.resource().equals(expectedResource);
    }

    /**
     * The ARN IAM holds what an IAM principal ARN names under: the account root as given, or the role or user
     * of the name the ARN ends with in the ARN's account, at its own path. Empty for any other ARN, and for a
     * role or user IAM does not hold.
     */
    public Optional<String> heldPrincipalArn(String principalArn) {
        return heldPrincipal(principalArn).map(HeldPrincipal::arn);
    }

    /**
     * The unique id of the role or user IAM holds under exactly {@code principalArn}, its path included: the id a
     * policy naming it keeps it by, as the IAM User Guide says its ARN "transforms to the role's unique principal ID
     * when you save the policy". Empty when IAM holds none there.
     */
    public Optional<String> heldPrincipalId(String principalArn) {
        return heldPrincipal(principalArn)
                .filter(held -> AwsArnUtils.parse(held.arn()).resource()
                        .equals(AwsArnUtils.parse(principalArn).resource()))
                .map(HeldPrincipal::id);
    }

    /**
     * The ARN, path included, of the role or user of unique id {@code uniqueId} that IAM holds in the account and
     * partition of {@code keptArn}, the ARN a policy named it by when it kept that id: {@code keptArn} itself while IAM
     * holds the principal there, and the ARN it holds it under since otherwise. A policy shows the principal by that
     * ARN, as the IAM User Guide says a policy shows the unique id only "because AWS can no longer map it back to a
     * valid ARN", and that "resource-based policies in Amazon S3 are automatically updated to use the new name and
     * path" of a user renamed. Empty when IAM holds no principal of that id there.
     */
    public Optional<String> heldPrincipalArnById(String keptArn, String uniqueId) {
        if (uniqueId == null || !AwsArnUtils.isArn(keptArn)) {
            return Optional.empty();
        }
        if (heldPrincipalId(keptArn).filter(uniqueId::equals).isPresent()) {
            return Optional.of(keptArn);
        }
        AwsArnUtils.Arn kept = AwsArnUtils.parse(keptArn);
        if (kept.resource().startsWith("role/")) {
            return resourcesInAccount(roles, kept.accountId()).filter(role -> uniqueId.equals(role.getRoleId()))
                    .findFirst().map(role -> heldArn(kept, "role", role.getPath(), role.getRoleName()));
        }
        if (kept.resource().startsWith("user/")) {
            return resourcesInAccount(users, kept.accountId()).filter(user -> uniqueId.equals(user.getUserId()))
                    .findFirst().map(user -> heldArn(kept, "user", user.getPath(), user.getUserName()));
        }
        return Optional.empty();
    }

    /**
     * The unique id IAM holds each role or user {@code policy} names under, by the ARN it names it with, kept as a
     * resource-based policy is saved ({@link PolicyPrincipalIds#kept}).
     */
    public Map<String, String> keptPolicyPrincipals(String policy) {
        return PolicyPrincipalIds.kept(policy, this::heldPrincipalId);
    }

    /**
     * {@code policy}, a resource-based policy keeping {@code kept}, as it is shown and decided
     * ({@link PolicyPrincipalIds#shown}): a principal IAM holds no more by its unique id, which the IAM User Guide says
     * "appears in resource-based policies because AWS can no longer map it back to a valid ARN", and a user renamed by
     * its new ARN.
     */
    public String resourcePolicyAsKept(String policy, Map<String, String> kept) {
        return PolicyPrincipalIds.shown(policy, kept, this::heldPrincipalArnById);
    }

    /**
     * The unique id IAM holds {@code principal} under, a principal a resource-based policy names on its own, as a
     * cross-account permission does, kept as the policy is saved ({@link PolicyPrincipalIds#keptId}); empty for a
     * principal IAM does not resolve.
     */
    public Optional<String> keptPrincipalId(String principal) {
        return PolicyPrincipalIds.keptId(principal, this::heldPrincipalId);
    }

    /**
     * {@code principal}, kept by {@code id}, as it is shown and decided ({@link PolicyPrincipalIds#shownAs}): by its
     * unique id once IAM holds it no more, by its new ARN once renamed; {@code principal} itself when no id is kept.
     */
    public String principalAsKept(String principal, String id) {
        return id == null ? principal : PolicyPrincipalIds.shownAs(principal, id, this::heldPrincipalArnById);
    }

    /** A principal IAM holds: its ARN, and its unique id, none for an account's root. */
    private record HeldPrincipal(String arn, String id) {
    }

    private Optional<HeldPrincipal> heldPrincipal(String principalArn) {
        if (!AwsArnUtils.isArn(principalArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(principalArn);
        String resource = arn.resource();
        if (!"iam".equals(arn.service())) {
            return Optional.empty();
        }
        if ("root".equals(resource)) {
            return Optional.of(new HeldPrincipal(principalArn, null));
        }
        String name = resource.substring(resource.lastIndexOf('/') + 1);
        if (resource.startsWith("role/")) {
            return findRole(arn.accountId(), name).map(role -> new HeldPrincipal(
                    heldArn(arn, "role", role.getPath(), role.getRoleName()), role.getRoleId()));
        }
        if (resource.startsWith("user/")) {
            return findUser(arn.accountId(), name).map(user -> new HeldPrincipal(
                    heldArn(arn, "user", user.getPath(), user.getUserName()), user.getUserId()));
        }
        return Optional.empty();
    }

    /** Whether IAM holds a role or user under exactly {@code principalArn}, its path included. */
    private boolean holdsPrincipal(String principalArn) {
        return matchHeldPrincipalArn(principalArn) == PrincipalArnMatch.EXACT;
    }

    public enum PrincipalArnMatch {
        MISSING, DIFFERENT_RESOURCE, EXACT
    }

    public PrincipalArnMatch matchHeldPrincipalArn(String principalArn) {
        return heldPrincipalArn(principalArn)
                .map(held -> AwsArnUtils.parse(held).resource().equals(AwsArnUtils.parse(principalArn).resource())
                        ? PrincipalArnMatch.EXACT : PrincipalArnMatch.DIFFERENT_RESOURCE)
                .orElse(PrincipalArnMatch.MISSING);
    }

    private static String heldArn(AwsArnUtils.Arn named, String type, String path, String name) {
        return AwsArnUtils.Arn.global(named.partition(), "iam", named.accountId(), type + normalizePath(path) + name)
                .toString();
    }

    /**
     * AWS publishes UnmodifiableEntity on twelve role actions, and its message names the linked
     * service the caller has to go through instead. This guards the ten of them that refuse a
     * service-linked role whatever the request asks for. UpdateRole and UpdateRoleDescription are
     * the other two, and the user guide carves a description out of both, so {@link #updateRole}
     * reaches for this only where a request asks for more than a description. TagRole and
     * UntagRole are deliberately not guarded — AWS does not publish the error on either, and
     * TagRole's reference says the role "can be a regular role or a service-linked role".
     * Within the IAM API, {@link #deleteServiceLinkedRole} is the only way to remove such a role.
     */
    /**
     * The refusal AWS was recorded answering for the one change this package guards on
     * {@code UpdateRole}: {@code <roleName> is an AWS service linked role, max session duration
     * cannot be changed.}, 400 {@code UnmodifiableEntity}, recorded 2026-10-29 with the role's own
     * name substituted and the rest fixed. AWS words the clause after the change it refuses rather
     * than after the service the role is linked to, which is what tells a caller what to stop
     * asking for.
     *
     * <p>The other ten actions this package guards answer through {@link #requireNotServiceLinked}:
     * AWS's own message where its fidelity checks recorded the action's refusal, vendored in
     * {@link ServiceLinkedRoleRefusals}, and this emulator's own sentence for the rest, as the clause
     * AWS would write for each of them is not a thing that can be inferred from another, and some of
     * those actions may not be refused by AWS at all. {@code docs/services/iam.md} says which. The
     * same guard also stands on {@link #replaceRolePolicies}, which no IAM action reaches, so it is
     * not one of the ten.
     */
    private static void requireMaxSessionDurationChangeable(IamRole role, String roleName) {
        refuseIfServiceLinked(role, () -> roleName
                + " is an AWS service linked role, max session duration cannot be changed.");
    }

    /**
     * Refuses {@code operation} on a role IAM Identity Center made, as its guide says IAM answers a change to one
     * ({@link IdentityCenterRoles}), then on a service-linked role as {@link #requireNotServiceLinked} does.
     */
    private static void requireModifiable(IamRole role, String roleName, String operation) {
        IdentityCenterRoles.refusal(operation, role).ifPresent(refusal -> {
            throw refusal;
        });
        requireNotServiceLinked(role, roleName, operation);
    }

    /**
     * Refuses {@code operation} on a service-linked role with the message AWS was recorded answering it with
     * ({@link ServiceLinkedRoleRefusals}), or, for an operation nothing records, this emulator's own. A null
     * {@code operation} is a change no IAM action makes.
     */
    private static void requireNotServiceLinked(IamRole role, String roleName, String operation) {
        refuseIfServiceLinked(role, () -> Optional.ofNullable(operation)
                .flatMap(named -> ServiceLinkedRoleRefusals.message(named, "UnmodifiableEntity",
                        Map.of("RoleName", roleName)))
                .orElseGet(() -> "Role " + roleName + " is a service-linked role for "
                        + linkedServicePrincipal(role) + "; request the change through that service."));
    }

    /**
     * The one place the mark is tested, each caller naming the sentence its own site answers, so a
     * change to what counts as service-linked or to how it is refused is made once. The sentence is
     * built only once the mark is there, since the linked service is read off a path only such a
     * role carries.
     */
    private static void refuseIfServiceLinked(IamRole role, Supplier<String> refusal) {
        if (role.isServiceLinkedRole()) {
            throw new AwsException("UnmodifiableEntity", refusal.get(), 400);
        }
    }

    /** The linked service, recovered from the {@code /aws-service-role/<principal>/} path. */
    private static String linkedServicePrincipal(IamRole role) {
        String path = role.getPath();
        return path.substring(ServiceLinkedRoles.PATH.length(), path.length() - 1);
    }

    public void deleteRole(String roleName) {
        deleteRole(roleName, true);
    }

    /**
     * Deletes a role IAM Identity Center made, as Identity Center does through its service-linked role, which its guide
     * allows {@code iam:DeleteRole} on such a role: the account's own DeleteRole refuses one
     * ({@link IdentityCenterRoles}).
     */
    public void deleteIdentityCenterRole(String roleName) {
        deleteRole(roleName, false);
    }

    /**
     * Marks the request account's role {@code roleName} as one IAM Identity Center made, as
     * {@link #createIdentityCenterRole} marks the roles it makes now, when it has the path and name
     * {@link IdentityCenterRoles#madeWith} gives them. For a role Identity Center made before roles carried the mark,
     * which a provisioning record names; any other role is left as it is.
     *
     * @return whether the role was marked
     */
    public boolean markIdentityCenterRole(String roleName) {
        IdentityCenterRoles.Reserved reserved = IdentityCenterRoles.madeWith();
        synchronized (resourceNameLock) {
            IamRole role = roles.get(roleName).orElse(null);
            if (role == null || role.isIdentityCenterRole() || !roleName.startsWith(reserved.namePrefix())
                    || role.getPath() == null || !role.getPath().startsWith(reserved.path())) {
                return false;
            }
            role.setIdentityCenterRole(true);
            roles.put(roleName, role);
            return true;
        }
    }

    /**
     * One dependency is named at a time, and which one comes first is part of what AWS was
     * recorded answering: a role both held by an instance profile and carrying attached policies
     * is refused for the profile. Attached policies ahead of inline ones is the order
     * {@link #deleteUser} already answers; which of those two AWS reports first is not recorded.
     */
    private void deleteRole(String roleName, boolean byTheAccount) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            if (byTheAccount) {
                requireModifiable(role, roleName, "DeleteRole");
            } else {
                requireNotServiceLinked(role, roleName, "DeleteRole");
            }
            if (heldByAnInstanceProfile(roleName)) {
                throw new AwsException("DeleteConflict", MUST_REMOVE_PROFILE_ROLES_FIRST, 409);
            }
            if (!role.getAttachedPolicyArns().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DETACH_POLICIES_FIRST, 409);
            }
            if (!role.getInlinePolicies().isEmpty()) {
                throw new AwsException("DeleteConflict", MUST_DELETE_POLICIES_FIRST, 409);
            }
            roles.delete(roleName);
            LOG.infov("Deleted IAM role: {0}", roleName);
        }
    }

    /**
     * Whether any instance profile still holds the role. The role itself is not re-read, since
     * the caller resolved it already and a delete must not answer that a role it just found is
     * missing; the membership read takes the profile's own monitor, the one the pairing writes
     * hold. It is reached under {@code resourceNameLock}, which the attach path now takes outside
     * that monitor, so no pairing can land between this answer and the delete that asked for it.
     */
    /**
     * Refuses up front what {@link #deleteRole} refuses for an instance profile. A caller that
     * clears a role's own policies before deleting it asks first: otherwise a role held by a
     * profile it does not own is stripped of its permissions and then cannot be deleted, which
     * leaves it live and weaker than it was. Outside {@link #withRole} the pairing can still
     * be made after this answers, and such a caller is no worse off then than it was before the
     * delete checked at all.
     */
    public void requireNotHeldByAnInstanceProfile(String roleName) {
        synchronized (resourceNameLock) {
            if (heldByAnInstanceProfile(roleName)) {
                throw new AwsException("DeleteConflict", MUST_REMOVE_PROFILE_ROLES_FIRST, 409);
            }
        }
    }

    private boolean heldByAnInstanceProfile(String roleName) {
        return !profilesHolding(roleName).isEmpty();
    }

    /** The profile names holding the role, in this request's storage scope. */
    private Set<String> profilesHolding(String roleName) {
        return pairingIndex().getOrDefault(roleName, Set.of());
    }

    /**
     * The pairing index for the scope this request reads profiles in, filled from those profiles
     * the first time the scope comes up. Callers hold {@code resourceNameLock}: the maps are
     * plain ones, and what they hold has to agree with a storage write taken under that lock.
     */
    private Map<String, Set<String>> pairingIndex() {
        return profilesByRole.computeIfAbsent(instanceProfileScope(), scope -> {
            Map<String, Set<String>> index = new HashMap<>();
            for (InstanceProfile profile : instanceProfiles.scan(k -> true)) {
                List<String> roleNames = profile.getRoleNames();
                synchronized (roleNames) {
                    for (String roleName : roleNames) {
                        index.computeIfAbsent(roleName, name -> new HashSet<>())
                                .add(profile.getInstanceProfileName());
                    }
                }
            }
            return index;
        });
    }

    /**
     * The account profiles are read in, or the empty string outside account-aware storage. The
     * index is scoped exactly as {@code instanceProfiles} is, so one account's pairings are never
     * read as another's.
     */
    private String instanceProfileScope() {
        if (instanceProfiles instanceof AccountAwareStorageBackend<InstanceProfile> aware) {
            String accountId = aware.accountId();
            return accountId == null ? "" : accountId;
        }
        return "";
    }

    private void indexPairing(String instanceProfileName, String roleName) {
        pairingIndex().computeIfAbsent(roleName, name -> new HashSet<>()).add(instanceProfileName);
    }

    private void unindexPairing(String instanceProfileName, String roleName) {
        Map<String, Set<String>> index = pairingIndex();
        Set<String> holding = index.get(roleName);
        if (holding != null && holding.remove(instanceProfileName) && holding.isEmpty()) {
            index.remove(roleName);
        }
    }

    /**
     * The linked service — not the caller and not the principal string — chooses the role-name
     * prefix, so {@code lex.amazonaws.com} yields {@code AWSServiceRoleForLexBots} and the real name
     * cannot be computed from the principal. The emulator mints a deterministic stand-in from the
     * principal's labels instead; callers need the create to succeed and the role to be readable
     * afterwards, which this satisfies, but the name will not match AWS for most services.
     *
     * <p>A {@code CustomSuffix} is joined with an underscore because that is the separator callers
     * parse back out: Terraform recovers {@code custom_suffix} by splitting the role name on
     * {@code _}, and that attribute forces replacement, so a name without one never converges.
     */
    public IamRole createServiceLinkedRole(String awsServiceName, String customSuffix, String description) {
        validateRoleDescription(description);
        // Most services refuse a suffix outright. The table carries what AWS was recorded
        // doing, and UNKNOWN keeps taking one rather than refusing on an inference: the name
        // as the caller sent it, since every recording used the canonical form and the two
        // cannot be told apart from the evidence.
        if (customSuffix != null && !customSuffix.isEmpty()
                && ServiceLinkedRoles.customSuffixSupport(awsServiceName)
                        == ServiceLinkedRoles.CustomSuffixSupport.REFUSED) {
            throw new AwsException("InvalidInput",
                    "Custom suffix is not allowed for " + awsServiceName, 400);
        }
        String roleName = serviceLinkedRoleName(awsServiceName, customSuffix);
        // AWSServiceName allows 128 characters and a CustomSuffix another 64, but AWS caps
        // RoleName at 64, on every action that takes one and on the Role this action returns,
        // so the two together can name a role AWS could not represent. The name is no longer
        // always derived, now that the table carries what AWS mints, and a few of its entries are
        // long enough that a suffix alone breaches the limit. The boundary is pinned by a test
        // rather than counted here, since a margin quoted in a comment goes stale the moment the
        // table changes.
        if (roleName.length() > ROLE_NAME_MAX_LENGTH) {
            throw new AwsException("InvalidInput",
                    "The role name " + roleName + " exceeds the "
                            + ROLE_NAME_MAX_LENGTH + "-character role name limit.", 400);
        }
        synchronized (resourceNameLock) {
            // createRole would answer EntityAlreadyExists, which this action does not document; the
            // duplicate-suffix case is an InvalidInput as far as its published error list is concerned.
            if (containsNameIgnoreCase(roles, IamRole::getRoleName, roleName)) {
                throw new AwsException("InvalidInput",
                        "Service role name " + roleName + " has been taken in this account, "
                                + "please try a different suffix.", 400);
            }
            // A legacy spelling (es.amazonaws.com.cn) names the same role, so its path and trust
            // policy carry the universal principal the name was derived from.
            String trustPolicy = RoleTrustPolicies.serviceLinked(ServicePrincipals.canonical(awsServiceName));
            IamRole role = createRole(roleName, serviceLinkedRolePath(awsServiceName),
                    trustPolicy, description, 0, Map.of(), null, true);
            role.setServiceLinkedRole(true);
            role.getAttachedPolicyArns().addAll(serviceLinkedRolePolicyArns(awsServiceName));
            roles.put(roleName, role);
            return role;
        }
    }

    /**
     * The service-linked role a service creates for itself when it is first used, as GuardDuty does
     * when a detector is created: the account's own when it already has one, and a new one when it
     * has none. Both happen under one lock, so two first uses at once make one role between them.
     */
    public IamRole ensureServiceLinkedRole(String awsServiceName, String customSuffix, String description) {
        synchronized (resourceNameLock) {
            Optional<IamRole> existing = serviceLinkedRole(awsServiceName, customSuffix);
            if (existing.isPresent()) {
                return existing.get();
            }
            return createServiceLinkedRole(awsServiceName, customSuffix, description);
        }
    }

    /**
     * The account's service-linked role of {@code awsServiceName}, under the name AWS gives it, as
     * {@link #ensureServiceLinkedRole} finds it; empty when the account has none.
     */
    public Optional<IamRole> serviceLinkedRole(String awsServiceName) {
        return serviceLinkedRole(awsServiceName, null);
    }

    /**
     * The ARN the service-linked role of {@code awsServiceName} has in this account, made or not: the name AWS gives it
     * under the path of service-linked roles and its service's principal.
     */
    public String serviceLinkedRoleArn(String awsServiceName) {
        return iamArn("role", serviceLinkedRolePath(awsServiceName), serviceLinkedRoleName(awsServiceName, null));
    }

    /**
     * The path of the service-linked role of {@code awsServiceName}: the path of service-linked roles and the universal
     * principal, which a legacy spelling ({@code es.amazonaws.com.cn}) names too.
     */
    private static String serviceLinkedRolePath(String awsServiceName) {
        return ServiceLinkedRoles.PATH + ServicePrincipals.canonical(awsServiceName) + "/";
    }

    private Optional<IamRole> serviceLinkedRole(String awsServiceName, String customSuffix) {
        String principal = ServicePrincipals.canonical(awsServiceName);
        return roles.get(serviceLinkedRoleName(awsServiceName, customSuffix))
                .filter(role -> role.isServiceLinkedRole() && linkedServicePrincipal(role).equals(principal));
    }

    /**
     * Deletes the service-linked role a service made for one of its own resources, as that resource
     * goes. A role the account has deleted already, or one that is not service-linked, is left as it
     * is, and the find and the delete share the lock, so a role deleted in between is not an error.
     */
    public void deleteServiceLinkedRoleIfPresent(String roleName) {
        synchronized (resourceNameLock) {
            if (roles.get(roleName).filter(IamRole::isServiceLinkedRole).isPresent()) {
                deleteServiceLinkedRole(roleName);
            }
        }
    }

    private static String serviceLinkedRoleName(String awsServiceName, String customSuffix) {
        String baseName = ServiceLinkedRoles.roleName(awsServiceName)
                .orElseThrow(() -> new AwsException("InvalidInput",
                        "The request must include a valid AWSServiceName, for example "
                                + "es.amazonaws.com.", 400)); // partition-literal: AWS's own message text
        return baseName + (customSuffix == null || customSuffix.isEmpty() ? "" : "_" + customSuffix);
    }

    /**
     * The ARNs of the AWS managed policies a principal's service-linked role starts with: each one
     * the role table names, as this partition's catalog serves it. A policy the catalog does not
     * hold is left off rather than attached under an ARN nothing resolves.
     */
    private List<String> serviceLinkedRolePolicyArns(String awsServiceName) {
        String partition = regionResolver.getPartition();
        Map<String, IamPolicy> catalog = awsManagedPolicies(partition);
        List<String> arns = new ArrayList<>();
        for (String pathAndName : ServiceLinkedRoles.policies(awsServiceName)) {
            IamPolicy policy = catalog.get(
                    (AwsManagedPolicies.arnPrefix(partition) + pathAndName).toLowerCase(Locale.ROOT));
            if (policy != null) {
                arns.add(policy.getArn());
            }
        }
        return arns;
    }

    /**
     * Deletion is synchronous here, so the task the caller is handed back is already complete —
     * {@link #getServiceLinkedRoleDeletionStatus} answers SUCCEEDED for it immediately.
     */
    public String deleteServiceLinkedRole(String roleName) {
        if (roleName == null) {
            throw new AwsException("NoSuchEntity", "The request must include RoleName.", 404);
        }
        validateRoleName(roleName);
        String servicePrincipal;
        // Under the lock ensureServiceLinkedRole finds or creates under, so a service's first use
        // and a delete of the same role happen one after the other.
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            // The path cannot classify a role — CreateRole will put an ordinary one under the
            // service-role prefix — so only roles minted here are deletable through this action. The
            // error is NoSuchEntity because that is what this action's published list carries.
            if (!role.isServiceLinkedRole()) {
                throw new AwsException("NoSuchEntity",
                        "There is no service-linked role with name " + roleName + ".", 404);
            }
            servicePrincipal = linkedServicePrincipal(role);
            // Not deleteRole: that action refuses a service-linked role outright, and its
            // detach-first conflict is not in this action's published error list either.
            roles.delete(roleName);
        }
        LOG.infov("Deleted service-linked IAM role: {0}", roleName);

        String deletionTaskId = "task" + ServiceLinkedRoles.PATH + servicePrincipal + "/"
                + roleName + "/" + UUID.randomUUID();
        serviceLinkedRoleDeletions.put(deletionTaskId, roleName);
        return deletionTaskId;
    }

    public String getServiceLinkedRoleDeletionStatus(String deletionTaskId) {
        if (deletionTaskId == null || serviceLinkedRoleDeletions.get(deletionTaskId).isEmpty()) {
            throw new AwsException("NoSuchEntity",
                    "The deletion task with id " + deletionTaskId + " cannot be found.", 404);
        }
        return "SUCCEEDED";
    }

    public List<IamRole> listRoles(String pathPrefix) {
        String prefix = pathPrefix != null ? pathPrefix : "/";
        return roles.scan(k -> true).stream()
                .filter(r -> r.getPath().startsWith(prefix))
                .sorted(Comparator.comparing(IamRole::getRoleName))
                .toList();
    }

    /**
     * Updates a role's description, its maximum session duration, or both. A service-linked role
     * takes the description and refuses the duration: "You can edit the description of any role
     * from the IAM console, API, or CLI", and the user guide's procedure for editing one is this
     * action, as {@code aws iam update-role --role-name ROLE-NAME --description DESCRIPTION}. So
     * the protection stands on MaxSessionDuration, the only other member this action takes, and a
     * request carrying both is refused whole, before the description is written.
     */
    public IamRole updateRole(String roleName, String description, int maxSessionDuration) {
        return updateRole("UpdateRole", roleName, description, maxSessionDuration);
    }

    private IamRole updateRole(String operation, String roleName, String description, int maxSessionDuration) {
        validateRoleName(roleName);
        validateRoleDescription(description);
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            IdentityCenterRoles.refusal(operation, role).ifPresent(refusal -> {
                throw refusal;
            });
            if (maxSessionDuration > 0) {
                requireMaxSessionDurationChangeable(role, roleName);
            }
            if (description != null) {
                role.setDescription(description);
            }
            if (maxSessionDuration > 0) {
                role.setMaxSessionDuration(maxSessionDuration);
            }
            roles.put(roleName, role);
            return role;
        }
    }

    /**
     * Runs several changes to the role of this name as one step: neither it nor a policy can be deleted
     * and recreated under the same name until {@code operation} returns.
     */
    public <T> T withRole(String roleName, Function<IamRole, T> operation) {
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            return operation.apply(role);
        }
    }

    /**
     * Modifies only a role's description. AWS documents UpdateRoleDescription as performing "the
     * same function as the Description parameter in the UpdateRole operation", so it is that path
     * with nothing else touched, and it answers the modified role. A service-linked role takes it:
     * the user guide publishes a policy granting {@code iam:UpdateRoleDescription} on
     * {@code arn:aws:iam::*:role/aws-service-role/*} for editing the description of one.
     */
    public IamRole updateRoleDescription(String roleName, String description) {
        return updateRole("UpdateRoleDescription", roleName, description, 0);
    }

    public void updateAssumeRolePolicy(String roleName, String policyDocument) {
        validateRoleName(roleName);
        IamPolicyDocuments.checkTrustPolicy(policyDocument);
        IamPrincipalRefusals.checkTrustPolicy("UpdateAssumeRolePolicy", policyDocument, this::holdsPrincipal);
        IamRole role = getRole(roleName);
        requireModifiable(role, roleName, "UpdateAssumeRolePolicy");
        role.setAssumeRolePolicyDocument(policyDocument);
        keepTrustPolicyPrincipals(role);
        roles.put(roleName, role);
    }

    /**
     * Writes {@code policyDocument} back without holding it to being a policy document, for a caller
     * putting back what this store already held. A failed CloudFormation update restores what it
     * captured before the attempt, and a document an earlier version of Floci accepted must not be
     * refused on the way back: that would leave the role without the policy it was assumed under and the stack unable to
     * roll back. A new write is held to the reading; putting an old one back is
     * not, which is the same rule as reading a stored document exactly as it was.
     */
    public void restoreAssumeRolePolicy(String roleName, String policyDocument) {
        validateRoleName(roleName);
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            role.setAssumeRolePolicyDocument(policyDocument);
            keepTrustPolicyPrincipals(role);
            roles.put(roleName, role);
        }
    }

    /**
     * Keeps, once at startup, each role or user the trust policy of a role stored before trust policies kept them
     * names, by the unique id IAM holds it under then: such a role keeps none, so it would otherwise trust a principal
     * deleted and created again under the ARN it names. A role keeping an id already is left as it is, and so is one
     * whose policy names no principal IAM holds.
     */
    void keepStoredTrustPolicyPrincipals() {
        if (!(roles instanceof AccountAwareStorageBackend<IamRole> aware)) {
            return;
        }
        synchronized (resourceNameLock) {
            for (AccountAwareStorageBackend.AccountEntry<IamRole> entry : aware.scanAllAccountEntries(key -> true)) {
                IamRole role = entry.value();
                Map<String, String> kept = role.getAssumeRolePolicyPrincipalIds();
                if ((kept != null && !kept.isEmpty())
                        || aware.getForAccount(entry.accountId(), entry.key()).isEmpty()) {
                    continue;
                }
                keepTrustPolicyPrincipals(role);
                Map<String, String> keeps = role.getAssumeRolePolicyPrincipalIds();
                if (keeps != null && !keeps.isEmpty()) {
                    aware.putForAccount(entry.accountId(), entry.key(), role);
                }
            }
        }
    }

    /**
     * Keeps each role or user the trust policy of {@code role} names by the unique id IAM holds it under as the policy
     * is saved ({@link PolicyPrincipalIds#kept}).
     */
    private void keepTrustPolicyPrincipals(IamRole role) {
        role.setAssumeRolePolicyPrincipalIds(
                PolicyPrincipalIds.kept(role.getAssumeRolePolicyDocument(), this::heldPrincipalId));
    }

    /**
     * The trust policy of {@code role} as a request is decided against: each role or user it keeps by unique id
     * written as the ARN IAM holds that id under, a user renamed since by its new name and path, and as the id
     * itself, which names no caller, once IAM holds it no more ({@link PolicyPrincipalIds#shown}). The IAM User Guide
     * says "The policy no longer applies, even if you recreate the role", and AWS's evaluation suite records
     * {@code AssumeRole} refusing the user created again under the name of a trusted user deleted.
     */
    public String decidedTrustPolicy(IamRole role) {
        return PolicyPrincipalIds.shown(role.getAssumeRolePolicyDocument(), role.getAssumeRolePolicyPrincipalIds(),
                this::heldPrincipalArnById);
    }

    /**
     * The trust policy of {@code role} as IAM answers it: as {@link #decidedTrustPolicy}, but a principal IAM holds no
     * more shown by the ARN it was named with again once IAM holds a role or user there, and by its id only while IAM
     * holds nothing there, as AWS's evaluation suite records {@code GetRole} answering for a role trusting a role
     * deleted and then created again under its name.
     */
    public String shownTrustPolicy(IamRole role) {
        return PolicyPrincipalIds.shown(role.getAssumeRolePolicyDocument(), role.getAssumeRolePolicyPrincipalIds(),
                (arn, id) -> heldPrincipalArnById(arn, id).or(() -> heldPrincipalId(arn).map(held -> arn)));
    }

    public void tagRole(String roleName, Map<String, String> newTags) {
        validateRoleName(roleName);
        synchronized (tagLock) {
            IamRole role = getRole(roleName);
            role.setTags(mergeTagsWithinQuota(role.getTags(), newTags, "TagRole", true));
            roles.put(roleName, role);
        }
    }

    public void untagRole(String roleName, List<String> tagKeys) {
        validateRoleName(roleName);
        synchronized (tagLock) {
            IamRole role = getRole(roleName);
            removeTagsCaseInsensitive(role.getTags(), tagKeys);
            roles.put(roleName, role);
        }
    }

    public Map<String, String> listRoleTags(String roleName) {
        validateRoleName(roleName);
        return getRole(roleName).getTags();
    }

    // =========================================================================
    // Managed Policies
    // =========================================================================

    public IamPolicy createPolicy(String policyName, String path, String description,
                                  String document, Map<String, String> tags) {
        IamPolicyDocuments.checkManagedPolicy(document);
        synchronized (resourceNameLock) {
            String normalizedPath = normalizePath(path);
            String arn = iamArn("policy", normalizedPath, policyName);
            boolean nameTaken = resourcesInCurrentAccount(policies)
                    .filter(existing -> existing.getArn() == null
                            || !AwsManagedPolicies.isManagedPolicyArn(existing.getArn()))
                    .map(IamPolicy::getPolicyName)
                    .anyMatch(existingName -> existingName != null && existingName.equalsIgnoreCase(policyName));
            if (nameTaken) {
                throw new AwsException("EntityAlreadyExists",
                        "A policy called " + policyName
                                + " already exists. Duplicate names are not allowed.", 409);
            }
            String policyId = "ANPA" + randomId(16);
            IamPolicy policy = new IamPolicy(policyId, policyName, normalizedPath, arn, description, document);
            if (tags != null) policy.getTags().putAll(tags);
            policies.put(arn, policy);
            LOG.infov("Created IAM policy: {0}", arn);
            return policy;
        }
    }

    /** Resolves known policy identity without attachment counts, retaining an unresolved ARN as given. */
    public String canonicalPolicyArn(String policyArn) {
        return resolvePolicy(policyArn).map(IamPolicy::getArn).orElse(policyArn);
    }

    public IamPolicy getPolicy(String policyArn) {
        IamPolicy policy = requirePolicy(policyArn);
        if (AwsManagedPolicies.isManagedPolicyArn(policyArn)) {
            return managedPolicySnapshot(policy, managedPolicyAttachmentCount(policy.getArn()));
        }
        return policy;
    }

    /**
     * The three sentences IAM answers for a managed policy ARN it cannot resolve. They are not
     * interchangeable and the operation decides which it answers, each recorded against a real
     * account: {@code GetPolicy} and {@code TagPolicy} answer {@link #PLAIN}, recorded 2026-10-26,
     * as do the three detach operations, recorded 2026-10-29, while the attach family answers
     * {@link #ATTACHABLE}, recorded on {@code ListEntitiesForPolicy} 2026-10-25 and on
     * {@code CreatePolicyVersion}, {@code GetPolicyVersion} and {@code ListPolicyVersions}
     * 2026-10-29. The clause is what tells the first two apart: one says the ARN names nothing,
     * the other that it names nothing this call could attach, and AWS answers the second for both
     * of its own cases deliberately, so a caller cannot tell them apart either. {@link #BOUNDARY}
     * is the third, answered for a permissions boundary on a user or role, and a version id that
     * names nothing on a policy that exists is named inside {@link #ATTACHABLE}; the AWS Emulator
     * Evaluation Suite asserts both wordings.
     *
     * <p>The operations no recording covers answer with their own family, which is this emulator's
     * reading rather than a measurement: the tag readers with {@code TagPolicy}, and
     * {@code DeletePolicy} with {@code GetPolicy}.
     * {@code docs/services/iam.md} records which is which and what a later recording moves.
     */
    private enum PolicyNotFound {

        /** {@code Policy <arn> was not found.} */
        PLAIN("Policy %s was not found."),

        /** {@code Policy <arn> does not exist or is not attachable.} */
        ATTACHABLE("Policy %s does not exist or is not attachable."),

        /** {@code Scope ARN: <arn> does not exist or is not attachable.}, a permissions boundary. */
        BOUNDARY("Scope ARN: %s does not exist or is not attachable.");

        private final String template;

        PolicyNotFound(String template) {
            this.template = template;
        }

        AwsException of(String policyArn) {
            return new AwsException("NoSuchEntity", template.formatted(policyArn), 404);
        }

        /** {@code GetPolicyVersion} names the version inside the same sentence. */
        AwsException of(String policyArn, String versionId) {
            return new AwsException("NoSuchEntity",
                    template.formatted(policyArn + " version " + versionId), 404);
        }
    }

    /**
     * Refuses an AWS managed policy the catalog records as not attachable, one AWS keeps for the
     * service-linked role of its service. AWS words the role case itself; the user and group
     * cases carry the description AWS documents for {@code PolicyNotAttachable}.
     */
    private static void requireAttachableByCaller(IamPolicy policy, String message) {
        if (AwsManagedPolicies.isManagedPolicyArn(policy.getArn())
                && !AwsManagedPolicies.isAttachable(policy.getPolicyName())) {
            throw new AwsException("PolicyNotAttachable", message, 400);
        }
    }

    private IamPolicy requirePolicy(String policyArn) {
        return requirePolicy(policyArn, PolicyNotFound.PLAIN);
    }

    private IamPolicy requirePolicy(String policyArn, PolicyNotFound notFound) {
        return resolvePolicy(policyArn).orElseThrow(() -> notFound.of(policyArn));
    }

    /**
     * Resolves a policy by ARN without throwing, mirroring {@link #getPolicy} so that
     * AWS-managed policies (arn:aws:iam::aws:policy/...) are served from the global catalog
     * rather than the account-partitioned store. Attached-policy read paths must use this:
     * a managed policy attached to a principal owned by a non-default account is absent from
     * that account's {@link #policies} partition and would otherwise be silently dropped.
     */
    private Optional<IamPolicy> resolvePolicy(String arn) {
        if (AwsManagedPolicies.isManagedPolicyArn(arn)) {
            // Authorization and ListAttached* need policy documents or names, not attachment counts.
            return Optional.ofNullable(awsManagedPoliciesFor(arn).get(arn.toLowerCase(Locale.ROOT)));
        }
        return policies.get(arn);
    }

    /**
     * The document a permissions boundary ARN resolves to, which is the registered partner
     * boundary when configuration holds one and the stored policy's default version otherwise.
     *
     * <p>A registered boundary is read here and nowhere else. It is not a policy of any account:
     * {@code GetPolicy} does not answer it, {@code Attach*Policy} cannot attach it, no list
     * reports it, and a policy someone stores under the same ARN cannot shadow it, because the
     * registration is read first. It caps, and that is all it does.
     */
    private String boundaryDocument(String boundaryArn) {
        if (boundaryArn == null) {
            return null;
        }
        String registered = partnerPermissionBoundaries.get(boundaryArn);
        if (registered != null) {
            return registered;
        }
        return resolvePolicy(boundaryArn).map(IamPolicy::getDefaultDocument).orElse(null);
    }

    /** Whether a boundary ARN is one configuration registered for a delegation partner. */
    boolean registeredPartnerBoundary(String boundaryArn) {
        return boundaryArn != null && partnerPermissionBoundaries.containsKey(boundaryArn);
    }

    /**
     * Holds a boundary ARN to existing, which a registered partner boundary satisfies without
     * being a policy of the account: configuration holds its document and
     * {@link #boundaryDocument} reads it, so every write that sets a boundary accepts the same
     * ARNs rather than the create accepting one the put refuses.
     */
    private String requireBoundaryPolicy(String permissionsBoundaryArn) {
        return registeredPartnerBoundary(permissionsBoundaryArn)
                ? permissionsBoundaryArn
                : requirePolicy(permissionsBoundaryArn, PolicyNotFound.BOUNDARY).getArn();
    }

    private int managedPolicyAttachmentCount(String policyArn) {
        return managedPolicyAttachmentCounts().getOrDefault(policyArn, 0);
    }

    private Map<String, Integer> managedPolicyAttachmentCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        users.scan(k -> true).forEach(user -> tallyManagedPolicyAttachments(user.getAttachedPolicyArns(), counts));
        groups.scan(k -> true).forEach(group -> tallyManagedPolicyAttachments(group.getAttachedPolicyArns(), counts));
        roles.scan(k -> true).forEach(role -> tallyManagedPolicyAttachments(role.getAttachedPolicyArns(), counts));
        return counts;
    }

    private void tallyManagedPolicyAttachments(List<String> policyArns, Map<String, Integer> counts) {
        for (String policyArn : policyArns) {
            if (AwsManagedPolicies.isManagedPolicyArn(policyArn)) {
                counts.merge(policyArn, 1, Integer::sum);
            }
        }
    }

    /** How many of this account's users and roles use each policy as their permissions boundary. */
    public Map<String, Integer> permissionsBoundaryUsageCounts() {
        Map<String, Integer> counts = new LinkedHashMap<>();
        String accountId = requestAccountId();
        AccountAwareStorageBackend.readAllInAccount(users, accountId, k -> true)
                .forEach(user -> tallyBoundaryUsage(user.getPermissionsBoundaryArn(), counts));
        AccountAwareStorageBackend.readAllInAccount(roles, accountId, k -> true)
                .forEach(role -> tallyBoundaryUsage(role.getPermissionsBoundaryArn(), counts));
        return counts;
    }

    private static void tallyBoundaryUsage(String permissionsBoundaryArn, Map<String, Integer> counts) {
        if (permissionsBoundaryArn != null) {
            counts.merge(permissionsBoundaryArn, 1, Integer::sum);
        }
    }

    private IamPolicy managedPolicySnapshot(IamPolicy catalogPolicy, int attachmentCount) {
        IamPolicy snapshot = new IamPolicy();
        snapshot.setPolicyId(catalogPolicy.getPolicyId());
        snapshot.setPolicyName(catalogPolicy.getPolicyName());
        snapshot.setPath(catalogPolicy.getPath());
        snapshot.setArn(catalogPolicy.getArn());
        snapshot.setDescription(catalogPolicy.getDescription());
        snapshot.setDefaultVersionId(catalogPolicy.getDefaultVersionId());
        snapshot.setNextVersionNumber(catalogPolicy.getNextVersionNumber());
        snapshot.setCreateDate(catalogPolicy.getCreateDate());
        snapshot.setUpdateDate(catalogPolicy.getUpdateDate());
        snapshot.setTags(new LinkedHashMap<>(catalogPolicy.getTags()));
        Map<String, PolicyVersion> versions = new LinkedHashMap<>();
        synchronized (catalogPolicy.getVersions()) {
            for (Map.Entry<String, PolicyVersion> entry : catalogPolicy.getVersions().entrySet()) {
                PolicyVersion version = entry.getValue();
                versions.put(entry.getKey(), new PolicyVersion(version.getVersionId(), version.getDocument(),
                        version.isDefaultVersion(), version.getCreateDate()));
            }
        }
        snapshot.setVersions(versions);
        snapshot.setAttachmentCount(attachmentCount);
        return snapshot;
    }

    private void incrementCustomerManagedPolicyAttachmentCount(IamPolicy policy) {
        adjustCustomerManagedPolicyAttachmentCount(policy.getArn(), 1);
    }

    private void decrementCustomerManagedPolicyAttachmentCount(String policyArn) {
        adjustCustomerManagedPolicyAttachmentCount(policyArn, -1);
    }

    private void adjustCustomerManagedPolicyAttachmentCount(String policyArn, int delta) {
        if (AwsManagedPolicies.isManagedPolicyArn(policyArn)) {
            return;
        }
        synchronized (policyAttachmentCountLock) {
            policies.get(policyArn).ifPresent(policy -> {
                policy.setAttachmentCount(Math.max(0, policy.getAttachmentCount() + delta));
                policies.put(policyArn, policy);
            });
        }
    }

    private void rejectIfAwsManaged(String policyArn) {
        if (AwsManagedPolicies.isManagedPolicyArn(policyArn)) {
            throw new AwsException("AccessDenied",
                    "Cannot modify or delete AWS managed policy: " + policyArn, 403);
        }
    }

    /**
     * Deletes a customer-managed policy, which AWS does only once nothing is left on it: no
     * entity attached to it, and no version beside the default one the delete takes with it. A
     * policy an update published a new document for still holds the document before it, and that
     * is enough to refuse the delete, so whoever wants the policy gone clears those versions
     * first; {@link #clearNonDefaultPolicyVersions} is what Floci's own stacks do it with.
     *
     * <p>Which dependency a policy carrying both is told about follows the order AWS's own steps
     * for deleting a managed policy are written in, the attachments and then the versions. That
     * order is a reading rather than a recording, and {@code docs/services/iam.md} says so.
     *
     * <p>Both reads and the delete they decide are under {@code resourceNameLock}, which every
     * write to a policy's versions and attachments takes as well: a version published between the
     * count and the delete would otherwise be deleted along with the policy it was added to.
     */
    public void deletePolicy(String policyArn) {
        synchronized (resourceNameLock) {
            rejectIfAwsManaged(policyArn);
            IamPolicy policy = getPolicy(policyArn);
            if (policy.getAttachmentCount() > 0) {
                throw new AwsException("DeleteConflict", POLICY_STILL_ATTACHED, 409);
            }
            if (hasAVersionBesideItsDefault(policy)) {
                throw new AwsException("DeleteConflict", MUST_DELETE_POLICY_VERSIONS_FIRST, 409);
            }
            policies.delete(policyArn);
            LOG.infov("Deleted IAM policy: {0}", policyArn);
        }
    }

    /**
     * Whether the policy holds anything besides the version a delete would take with it. Every
     * policy carries a default version from the moment it is created and nothing can delete that
     * one on its own, so a second version is exactly what an unfinished cleanup leaves behind.
     */
    private static boolean hasAVersionBesideItsDefault(IamPolicy policy) {
        Map<String, PolicyVersion> versions = policy.getVersions();
        synchronized (versions) {
            return versions.size() > 1;
        }
    }

    /**
     * Drops every version of a managed policy but its default, the work AWS leaves to whoever
     * wants the policy deleted: {@link #deletePolicy} refuses while another version is stored and
     * no IAM operation clears them in one go. Floci's CloudFormation provisioners own the
     * policies their stacks created and publish a new default version on every update, so this is
     * how such a stack takes its own policy down. It is refused while an entity still has the
     * policy attached, with the sentence that delete would answer: the history is worth keeping
     * for a delete that cannot go through anyway, and AWS's own steps detach before they clear.
     *
     * <p>The whole of it is under {@code resourceNameLock}, as the delete it leads to and every
     * write to a policy's versions are, so the write back cannot resurrect a policy another
     * caller deleted in between. The default is read and the rest dropped under the version map's
     * own monitor as well, so a version published while this runs is either kept as the new
     * default or dropped with the old ones, never deleted as a leftover of a default it has
     * itself replaced.
     */
    public void clearNonDefaultPolicyVersions(String policyArn) {
        synchronized (resourceNameLock) {
            rejectIfAwsManaged(policyArn);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            // Asked before a single version goes. The delete this clears the way for is refused
            // while anything still has the policy attached, a principal the caller never recorded
            // included, and a clearing that ran first would have spent the history on a delete
            // that was never going to happen. It is the published order too: detach, then the
            // versions, then the policy.
            if (policy.getAttachmentCount() > 0) {
                throw new AwsException("DeleteConflict", POLICY_STILL_ATTACHED, 409);
            }
            Map<String, PolicyVersion> versions = policy.getVersions();
            boolean cleared;
            synchronized (versions) {
                String defaultVersionId = policy.getDefaultVersionId();
                // No default recorded at all: a policy from a store this version of Floci did not
                // write. Dropping every version would leave the policy with no document to serve.
                if (defaultVersionId == null) {
                    return;
                }
                cleared = versions.keySet()
                        .removeIf(versionId -> !versionId.equals(defaultVersionId));
            }
            if (cleared) {
                policies.put(policyArn, policy);
                LOG.infov("Cleared the non-default versions of IAM policy: {0}", policyArn);
            }
        }
    }

    /** The roles, users and groups a managed policy is currently attached to. */
    public record PolicyEntities(List<IamRole> roles, List<IamUser> users, List<IamGroup> groups) {}

    /**
     * Lists the entities (roles, users, groups) a managed policy is attached to — the read behind
     * IAM's ListEntitiesForPolicy and what a caller must detach before {@link #deletePolicy} will
     * succeed. Attachments are tracked on the principals, so this scans them for the given ARN.
     */
    public PolicyEntities listEntitiesForPolicy(String policyArn) {
        String canonicalArn = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE).getArn();
        List<IamRole> attachedRoles = roles.scan(k -> true).stream()
                .filter(r -> r.getAttachedPolicyArns().contains(canonicalArn))
                .toList();
        List<IamUser> attachedUsers = users.scan(k -> true).stream()
                .filter(u -> u.getAttachedPolicyArns().contains(canonicalArn))
                .toList();
        List<IamGroup> attachedGroups = groups.scan(k -> true).stream()
                .filter(g -> g.getAttachedPolicyArns().contains(canonicalArn))
                .toList();
        return new PolicyEntities(attachedRoles, attachedUsers, attachedGroups);
    }

    /**
     * The roles and users whose permissions boundary is this managed policy: the read behind
     * ListEntitiesForPolicy's {@code PermissionsBoundary} usage filter. A group has no boundary.
     */
    public PolicyEntities listPermissionsBoundaryEntities(String policyArn) {
        String canonicalArn = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE).getArn();
        List<IamRole> boundedRoles = roles.scan(k -> true).stream()
                .filter(r -> canonicalArn.equals(r.getPermissionsBoundaryArn()))
                .toList();
        List<IamUser> boundedUsers = users.scan(k -> true).stream()
                .filter(u -> canonicalArn.equals(u.getPermissionsBoundaryArn()))
                .toList();
        return new PolicyEntities(boundedRoles, boundedUsers, List.of());
    }

    /**
     * The entities ListEntitiesForPolicy answers for a {@code PolicyUsageFilter}: its attachments
     * for {@code PermissionsPolicy}, its boundary holders for {@code PermissionsBoundary}, and both
     * when the filter is absent, an entity that uses the policy both ways listed once.
     */
    public PolicyEntities listEntitiesForPolicy(String policyArn, String policyUsageFilter) {
        if ("PermissionsPolicy".equals(policyUsageFilter)) {
            return listEntitiesForPolicy(policyArn);
        }
        PolicyEntities bounded = listPermissionsBoundaryEntities(policyArn);
        if ("PermissionsBoundary".equals(policyUsageFilter)) {
            return bounded;
        }
        PolicyEntities attached = listEntitiesForPolicy(policyArn);
        return new PolicyEntities(
                union(attached.roles(), bounded.roles(), IamRole::getRoleName),
                union(attached.users(), bounded.users(), IamUser::getUserName),
                attached.groups());
    }

    private static <T> List<T> union(List<T> first, List<T> second, Function<T, String> nameOf) {
        Map<String, T> byName = new LinkedHashMap<>();
        for (T entity : first) {
            byName.put(nameOf.apply(entity), entity);
        }
        for (T entity : second) {
            byName.putIfAbsent(nameOf.apply(entity), entity);
        }
        return List.copyOf(byName.values());
    }

    /** The listing an unfiltered request asks for: every policy the scope and path qualify. */
    public List<IamPolicy> listPolicies(String scope, String pathPrefix) {
        return listPolicies(scope, pathPrefix, false);
    }

    public List<IamPolicy> listPolicies(String scope, String pathPrefix, boolean onlyAttached) {
        if (scope != null && !scope.isBlank()
                && !"All".equalsIgnoreCase(scope)
                && !"AWS".equalsIgnoreCase(scope)
                && !"Local".equalsIgnoreCase(scope)) {
            throw IamValidationErrors.validationError("scope", scope,
                    "Member must satisfy enum value set: [All, AWS, Local]");
        }
        String prefix = pathPrefix != null ? pathPrefix : "/";
        boolean blankScope = scope == null || scope.isBlank();
        boolean includeAws = blankScope || "All".equalsIgnoreCase(scope) || "AWS".equalsIgnoreCase(scope);
        boolean includeLocal = blankScope || "All".equalsIgnoreCase(scope) || "Local".equalsIgnoreCase(scope);

        List<IamPolicy> result = new ArrayList<>();
        if (includeLocal) {
            // Customer-managed policies live in the account-partitioned store. Exclude any
            // AWS-managed ARNs mirrored into the default account at seed time — those are
            // served from the global catalog below so the default account does not see them twice.
            policies.scan(k -> true).stream()
                    .filter(p -> !AwsManagedPolicies.isManagedPolicyArn(p.getArn()))
                    .filter(p -> p.getPath().startsWith(prefix))
                    .filter(p -> !onlyAttached || p.getAttachmentCount() > 0)
                    .sorted(Comparator.comparing(IamPolicy::getPolicyName))
                    .forEach(result::add);
        }
        if (includeAws) {
            // AWS-managed policies are global (account-less arn:aws:iam::aws:policy/... ARN), so
            // every caller sees the full set regardless of the request account — mirroring the
            // getPolicy fix, and keeping the ListPolicies and GetPolicy read paths consistent.
            // OnlyAttached reads that same account-scoped map: a catalog policy's own counter is
            // shared across accounts, so it would answer one account's attachments to another.
            Map<String, Integer> attachmentCounts = managedPolicyAttachmentCounts();
            awsManagedPolicies(regionResolver.getPartition()).values().stream()
                    .filter(p -> p.getPath().startsWith(prefix))
                    .filter(p -> !onlyAttached || attachmentCounts.getOrDefault(p.getArn(), 0) > 0)
                    .map(p -> managedPolicySnapshot(p, attachmentCounts.getOrDefault(p.getArn(), 0)))
                    .forEach(result::add);
        }
        return result;
    }

    /**
     * Entity counts and quotas backing GetAccountSummary. Covers all 34 documented SummaryMap
     * keys; quota values are cross-checked against AWS's published IAM service quotas
     * (docs.aws.amazon.com/general/latest/gr/iam-service.html), though floci itself enforces
     * only the 5-versions-per-policy cap in {@link #createPolicyVersion}. Resources floci does
     * not track at all (the account password) are reported as zero rather than omitted, so
     * callers indexing into the full AWS field set don't hit a missing-key error.
     */
    public Map<String, Long> getAccountSummary() {
        long localPolicyCount = 0;
        long policyVersionsInUse = 0;
        for (IamPolicy policy : policies.scan(k -> true)) {
            if (AwsManagedPolicies.isManagedPolicyArn(policy.getArn())) {
                continue;
            }
            localPolicyCount++;
            policyVersionsInUse += policy.getVersions().size();
        }

        Map<String, Long> summary = new LinkedHashMap<>();
        summary.put("Users", (long) listUsers(null).size());
        summary.put("UsersQuota", 5000L);
        summary.put("Groups", (long) listGroups(null).size());
        summary.put("GroupsQuota", 300L);
        summary.put("GroupsPerUserQuota", 10L);
        summary.put("Roles", (long) listRoles(null).size());
        summary.put("RolesQuota", 1000L);
        summary.put("AssumeRolePolicySizeQuota", 2048L);
        summary.put("Policies", localPolicyCount);
        summary.put("PoliciesQuota", 1500L);
        summary.put("PolicySizeQuota", 6144L);
        summary.put("PolicyVersionsInUse", policyVersionsInUse);
        summary.put("PolicyVersionsInUseQuota", 10000L);
        summary.put("VersionsPerPolicyQuota", 5L);
        summary.put("InstanceProfiles", (long) listInstanceProfiles(null).size());
        summary.put("InstanceProfilesQuota", 1000L);
        summary.put("AttachedPoliciesPerUserQuota", 10L);
        summary.put("AttachedPoliciesPerGroupQuota", 10L);
        summary.put("AttachedPoliciesPerRoleQuota", 20L);
        summary.put("GroupPolicySizeQuota", (long) GROUP_INLINE_POLICY_QUOTA.limit());
        summary.put("UserPolicySizeQuota", (long) USER_INLINE_POLICY_QUOTA.limit());
        summary.put("RolePolicySizeQuota", (long) ROLE_INLINE_POLICY_QUOTA.limit());
        summary.put("AccessKeysPerUserQuota", 2L);
        summary.put("SigningCertificatesPerUserQuota", 2L);
        summary.put("ServerCertificates", (long) serverCertificates.scan(k -> true).size());
        summary.put("ServerCertificatesQuota", 20L);
        summary.put("Providers", (long) oidcProviders.scan(k -> true).size());
        List<VirtualMfaDevice> mfaDevices = virtualMfaDevices.scan(k -> true);
        summary.put("MFADevices", (long) mfaDevices.size());
        summary.put("MFADevicesInUse", mfaDevices.stream().filter(VirtualMfaDevice::isAssigned).count());
        // AWS reports whether the *root* user has MFA enabled, not whether IAM users do. Floci
        // does not model root credentials, so this stays false however many user devices exist,
        // for the same reason AccountAccessKeysPresent below does.
        summary.put("AccountMFAEnabled", 0L);
        // AWS reports whether the root account has access keys, not whether IAM users do.
        // Floci does not model root access keys, so this remains false even when user keys exist.
        summary.put("AccountAccessKeysPresent", 0L);
        summary.put("AccountSigningCertificatesPresent", 0L);
        summary.put("AccountPasswordPresent", 0L);
        // The STS global endpoint (and so the v1/v2 token choice it reports) exists only where
        // the partition publishes one: aws today. Elsewhere AWS has no such entry to report.
        //
        // The value follows SetSecurityTokenServicePreferences, whose own description says the
        // version it sets "is reported in the GlobalEndpointTokenVersion entry of the response of
        // the GetAccountSummary operation". Reporting a constant would leave a caller that set
        // v2Token reading back 1.
        if (AwsPartitions.byId(regionResolver.getPartition()).hasGlobalSts()) {
            summary.put("GlobalEndpointTokenVersion",
                    "v2Token".equals(getGlobalEndpointTokenVersion()) ? 2L : 1L);
        }
        return summary;
    }

    public PolicyVersion createPolicyVersion(String policyArn, String document, boolean setAsDefault) {
        return createPolicyVersion(policyArn, document, setAsDefault, true);
    }

    /**
     * Writes {@code document} back without holding it to being a policy document, for a caller
     * putting back what this store already held. A failed CloudFormation update restores what it
     * captured before the attempt, and a document an earlier version of Floci accepted must not be
     * refused on the way back: that would leave the policy on the document of the failed update. A
     * new write is held to the reading; putting an old one back is not, which is the same rule as
     * reading a stored document exactly as it was.
     */
    public PolicyVersion restorePolicyVersion(String policyArn, String document, boolean setAsDefault) {
        return createPolicyVersion(policyArn, document, setAsDefault, false);
    }

    private PolicyVersion createPolicyVersion(String policyArn, String document, boolean setAsDefault,
                                              boolean heldToBeingAPolicy) {
        if (heldToBeingAPolicy) {
            IamPolicyDocuments.checkManagedPolicy(document);
        }
        synchronized (resourceNameLock) {
            // Under the lock a policy delete reads the version count with, so a version
            // cannot be added between that read and the delete it decides.
            rejectIfAwsManaged(policyArn);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            Map<String, PolicyVersion> versions = policy.getVersions();
            PolicyVersion version;
            synchronized (versions) {
                if (versions.size() >= MAX_POLICY_VERSIONS) {
                    throw IamQuotaRefusals.limitExceeded("CreatePolicyVersion", MAX_POLICY_VERSIONS);
                }
                // AWS version ids are monotonic and never reissued after a DeletePolicyVersion.
                // The live keys' own max is only a floor, not the source of truth: deleting the
                // highest-numbered surviving version would otherwise let a "derive from what's left"
                // computation reissue its id. The stored high-water mark is the real counter.
                int highestSurviving = versions.keySet().stream()
                        .mapToInt(id -> Integer.parseInt(id.substring(1)))
                        .max().orElse(0);
                int nextVersionNum;
                if (policy.getNextVersionNumber() == null) {
                    // A policy persisted before this field existed: the live-key floor alone can't
                    // reveal a version deleted before this field was ever recorded (e.g. v1-v4 live
                    // after a pre-migration DeletePolicyVersion("v5")). Since a policy can never hold
                    // more than 5 concurrent versions, no more than 5 stacked deletions could have
                    // happened at the top between two persists; jump the counter past that worst
                    // case rather than trust the live keys' max + 1 for an unknown history.
                    nextVersionNum = highestSurviving + 1 + 5;
                } else {
                    nextVersionNum = Math.max(policy.getNextVersionNumber(), highestSurviving + 1);
                }
                String versionId = "v" + nextVersionNum;
                version = new PolicyVersion(versionId, document, setAsDefault);
                if (setAsDefault) {
                    versions.values().forEach(v -> v.setDefaultVersion(false));
                    policy.setDefaultVersionId(versionId);
                }
                versions.put(versionId, version);
                policy.setNextVersionNumber(nextVersionNum + 1);
            }
            policy.setUpdateDate(Instant.now());
            policies.put(policyArn, policy);
            return version;
        }
    }

    public PolicyVersion getPolicyVersion(String policyArn, String versionId) {
        IamPolicy policy = resolvePolicy(policyArn)
                .orElseThrow(() -> PolicyNotFound.ATTACHABLE.of(policyArn, versionId));
        PolicyVersion version = policy.getVersions().get(versionId);
        if (version == null) {
            throw PolicyNotFound.ATTACHABLE.of(policyArn, versionId);
        }
        return version;
    }

    public void deletePolicyVersion(String policyArn, String versionId) {
        synchronized (resourceNameLock) {
            rejectIfAwsManaged(policyArn);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            if (versionId.equals(policy.getDefaultVersionId())) {
                throw new AwsException("DeleteConflict",
                        "Cannot delete the default version of a policy.", 409);
            }
            Map<String, PolicyVersion> versions = policy.getVersions();
            synchronized (versions) {
                if (!versions.containsKey(versionId)) {
                    throw PolicyNotFound.ATTACHABLE.of(policyArn, versionId);
                }
                versions.remove(versionId);
            }
            policies.put(policyArn, policy);
        }
    }

    public List<PolicyVersion> listPolicyVersions(String policyArn) {
        Map<String, PolicyVersion> versions =
                requirePolicy(policyArn, PolicyNotFound.ATTACHABLE).getVersions();
        synchronized (versions) {
            return new ArrayList<>(versions.values());
        }
    }

    public void setDefaultPolicyVersion(String policyArn, String versionId) {
        synchronized (resourceNameLock) {
            rejectIfAwsManaged(policyArn);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            Map<String, PolicyVersion> versions = policy.getVersions();
            synchronized (versions) {
                if (!versions.containsKey(versionId)) {
                    throw PolicyNotFound.ATTACHABLE.of(policyArn, versionId);
                }
                versions.values().forEach(v -> v.setDefaultVersion(false));
                versions.get(versionId).setDefaultVersion(true);
                // Inside the monitor with the flags: a clearing of the other versions reads this
                // id to decide what to keep, and between the two writes it would read the one
                // this call has just replaced and drop the version it just made default.
                policy.setDefaultVersionId(versionId);
            }
            policies.put(policyArn, policy);
        }
    }

    public void tagPolicy(String policyArn, Map<String, String> newTags) {
        rejectIfAwsManaged(policyArn);
        synchronized (tagLock) {
            IamPolicy policy = getPolicy(policyArn);
            policy.setTags(mergeTagsWithinQuota(policy.getTags(), newTags, "TagPolicy", false));
            policies.put(policyArn, policy);
        }
    }

    public void untagPolicy(String policyArn, List<String> tagKeys) {
        rejectIfAwsManaged(policyArn);
        synchronized (tagLock) {
            IamPolicy policy = getPolicy(policyArn);
            tagKeys.forEach(policy.getTags()::remove);
            policies.put(policyArn, policy);
        }
    }

    public Map<String, String> listPolicyTags(String policyArn) {
        return requirePolicy(policyArn).getTags();
    }

    // =========================================================================
    // Policy Attachments — Users
    // =========================================================================

    public void attachUserPolicy(String userName, String policyArn) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            if (!user.getAttachedPolicyArns().contains(policy.getArn())) {
                requireAttachableByCaller(policy, SERVICE_ROLE_POLICY_NOT_ATTACHABLE);
                user.getAttachedPolicyArns().add(policy.getArn());
                users.put(userName, user);
                incrementCustomerManagedPolicyAttachmentCount(policy);
            }
        }
    }

    public void detachUserPolicy(String userName, String policyArn) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            String canonicalArn = canonicalPolicyArn(policyArn);
            if (!user.getAttachedPolicyArns().remove(canonicalArn)) {
                throw PolicyNotFound.PLAIN.of(policyArn);
            }
            users.put(userName, user);
            decrementCustomerManagedPolicyAttachmentCount(canonicalArn);
        }
    }

    public List<IamPolicy> listAttachedUserPolicies(String userName, String pathPrefix) {
        return getUser(userName).getAttachedPolicyArns().stream()
                .flatMap(arn -> resolvePolicy(arn).stream())
                .filter(p -> pathPrefix == null || p.getPath().startsWith(pathPrefix))
                .toList();
    }

    // =========================================================================
    // Policy Attachments — Groups
    // =========================================================================

    public void attachGroupPolicy(String groupName, String policyArn) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            if (!group.getAttachedPolicyArns().contains(policy.getArn())) {
                requireAttachableByCaller(policy, SERVICE_ROLE_POLICY_NOT_ATTACHABLE);
                group.getAttachedPolicyArns().add(policy.getArn());
                groups.put(groupName, group);
                incrementCustomerManagedPolicyAttachmentCount(policy);
            }
        }
    }

    public void detachGroupPolicy(String groupName, String policyArn) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            String canonicalArn = canonicalPolicyArn(policyArn);
            if (!group.getAttachedPolicyArns().remove(canonicalArn)) {
                throw PolicyNotFound.PLAIN.of(policyArn);
            }
            groups.put(groupName, group);
            decrementCustomerManagedPolicyAttachmentCount(canonicalArn);
        }
    }

    public List<IamPolicy> listAttachedGroupPolicies(String groupName, String pathPrefix) {
        return getGroup(groupName).getAttachedPolicyArns().stream()
                .flatMap(arn -> resolvePolicy(arn).stream())
                .filter(p -> pathPrefix == null || p.getPath().startsWith(pathPrefix))
                .toList();
    }

    // =========================================================================
    // Policy Attachments — Roles
    // =========================================================================

    public void attachRolePolicy(String roleName, String policyArn) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "AttachRolePolicy");
            IamPolicy policy = requirePolicy(policyArn, PolicyNotFound.ATTACHABLE);
            if (!role.getAttachedPolicyArns().contains(policy.getArn())) {
                requireAttachableByCaller(policy, SERVICE_ROLE_POLICY_NOT_ATTACHABLE_TO_ROLE);
                role.getAttachedPolicyArns().add(policy.getArn());
                roles.put(roleName, role);
                incrementCustomerManagedPolicyAttachmentCount(policy);
            }
        }
    }

    public void detachRolePolicy(String roleName, String policyArn) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "DetachRolePolicy");
            String canonicalArn = canonicalPolicyArn(policyArn);
            if (!role.getAttachedPolicyArns().remove(canonicalArn)) {
                throw PolicyNotFound.PLAIN.of(policyArn);
            }
            roles.put(roleName, role);
            decrementCustomerManagedPolicyAttachmentCount(canonicalArn);
        }
    }

    public List<IamPolicy> listAttachedRolePolicies(String roleName, String pathPrefix) {
        validateRoleName(roleName);
        return getRole(roleName).getAttachedPolicyArns().stream()
                .flatMap(arn -> resolvePolicy(arn).stream())
                .filter(p -> pathPrefix == null || p.getPath().startsWith(pathPrefix))
                .toList();
    }

    /** Reprovisions a service-managed role only after the complete desired policy set validates. */
    public void replaceRolePolicies(String roleName, List<String> policyArns, Map<String, String> inlinePolicies,
                                    String boundaryArn, int maxSessionDuration) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            requireNotServiceLinked(role, roleName, null);
            // These are attachments, so they read with the attach family rather than with the
            // default: a replacement that cannot find one of them is the same answer an attach
            // would have given, which is what the boundary and the counts below already choose.
            List<String> desired = policyArns.stream()
                    .map(arn -> requirePolicy(arn, PolicyNotFound.ATTACHABLE))
                    .map(IamPolicy::getArn).distinct().toList();
            if (boundaryArn != null) {
                boundaryArn = requirePolicy(boundaryArn, PolicyNotFound.BOUNDARY).getArn();
            }
            Map<String, String> checkedInline = new LinkedHashMap<>();
            for (Map.Entry<String, String> entry : inlinePolicies.entrySet()) {
                IamPolicyDocuments.checkInlinePolicy(entry.getValue());
                checkInlinePolicyQuota(checkedInline, entry.getKey(), entry.getValue(),
                        ROLE_INLINE_POLICY_QUOTA, roleName);
                checkedInline.put(entry.getKey(), entry.getValue());
            }
            for (String arn : new ArrayList<>(role.getAttachedPolicyArns())) {
                if (!desired.contains(arn)) {
                    decrementCustomerManagedPolicyAttachmentCount(arn);
                }
            }
            for (String arn : desired) {
                if (!role.getAttachedPolicyArns().contains(arn)) {
                    incrementCustomerManagedPolicyAttachmentCount(
                            requirePolicy(arn, PolicyNotFound.ATTACHABLE));
                }
            }
            Set<String> changedInline = new HashSet<>(role.getInlinePolicies().keySet());
            changedInline.addAll(checkedInline.keySet());
            changedInline.forEach(name -> invalidateInlinePolicyOwner("Role", role.getRoleId(), name));
            role.setAttachedPolicyArns(desired);
            role.setInlinePolicies(checkedInline);
            role.setPermissionsBoundaryArn(boundaryArn);
            if (maxSessionDuration > 0) {
                role.setMaxSessionDuration(maxSessionDuration);
            }
            roles.put(roleName, role);
        }
    }

    // =========================================================================
    // Inline Policies — Users
    // =========================================================================

    public void putUserPolicy(String userName, String policyName, String policyDocument) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            IamPolicyDocuments.checkInlinePolicy(policyDocument);
            Map<String, String> inlinePolicies = user.getInlinePolicies();
            synchronized (inlinePolicies) {
                checkInlinePolicyQuota(inlinePolicies, policyName, policyDocument,
                        USER_INLINE_POLICY_QUOTA, userName);
                inlinePolicies.put(policyName, policyDocument);
                invalidateInlinePolicyOwner("User", user.getUserId(), policyName);
                users.put(userName, user);
            }
        }
    }

    public String getUserPolicy(String userName, String policyName) {
        IamUser user = getUser(userName);
        String doc = user.getInlinePolicies().get(policyName);
        if (doc == null) {
            throw new AwsException("NoSuchEntity",
                    "The user policy with name " + policyName + " cannot be found.", 404);
        }
        return doc;
    }

    public void deleteUserPolicy(String userName, String policyName) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            if (user.getInlinePolicies().remove(policyName) == null) {
                throw new AwsException("NoSuchEntity",
                        "The user policy with name " + policyName + " cannot be found.", 404);
            }
            invalidateInlinePolicyOwner("User", user.getUserId(), policyName);
            users.put(userName, user);
        }
    }

    public List<String> listUserPolicies(String userName) {
        return new ArrayList<>(getUser(userName).getInlinePolicies().keySet());
    }

    // =========================================================================
    // Inline Policies — Groups
    // =========================================================================

    public void putGroupPolicy(String groupName, String policyName, String policyDocument) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            IamPolicyDocuments.checkInlinePolicy(policyDocument);
            Map<String, String> inlinePolicies = group.getInlinePolicies();
            synchronized (inlinePolicies) {
                checkInlinePolicyQuota(inlinePolicies, policyName, policyDocument,
                        GROUP_INLINE_POLICY_QUOTA, groupName);
                inlinePolicies.put(policyName, policyDocument);
                invalidateInlinePolicyOwner("Group", group.getGroupId(), policyName);
                groups.put(groupName, group);
            }
        }
    }

    public String getGroupPolicy(String groupName, String policyName) {
        IamGroup group = getGroup(groupName);
        String doc = group.getInlinePolicies().get(policyName);
        if (doc == null) {
            throw new AwsException("NoSuchEntity",
                    "The group policy with name " + policyName + " cannot be found.", 404);
        }
        return doc;
    }

    public void deleteGroupPolicy(String groupName, String policyName) {
        synchronized (resourceNameLock) {
            IamGroup group = getGroup(groupName);
            if (group.getInlinePolicies().remove(policyName) == null) {
                throw new AwsException("NoSuchEntity",
                        "The group policy with name " + policyName + " cannot be found.", 404);
            }
            invalidateInlinePolicyOwner("Group", group.getGroupId(), policyName);
            groups.put(groupName, group);
        }
    }

    public List<String> listGroupPolicies(String groupName) {
        return new ArrayList<>(getGroup(groupName).getInlinePolicies().keySet());
    }

    // =========================================================================
    // Inline Policies — Roles
    // =========================================================================

    public void putRolePolicy(String roleName, String policyName, String policyDocument) {
        putRolePolicy(roleName, policyName, policyDocument, true);
    }

    /**
     * Writes {@code policyDocument} back without holding it to being a policy document, for a caller
     * putting back what this store already held. A failed CloudFormation update restores what it
     * captured before the attempt, and a document an earlier version of Floci accepted must not be
     * refused on the way back: that would leave the role without the inline policy the rollback removed. A new write is held to the reading; putting an old one back is
     * not, which is the same rule as reading a stored document exactly as it was.
     */
    public void restoreRolePolicy(String roleName, String policyName, String policyDocument) {
        putRolePolicy(roleName, policyName, policyDocument, false);
    }

    private void putRolePolicy(String roleName, String policyName, String policyDocument,
                               boolean heldToBeingAPolicy) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "PutRolePolicy");
            if (heldToBeingAPolicy) {
                IamPolicyDocuments.checkInlinePolicy(policyDocument);
            }
            Map<String, String> inlinePolicies = role.getInlinePolicies();
            synchronized (inlinePolicies) {
                checkInlinePolicyQuota(inlinePolicies, policyName, policyDocument,
                        ROLE_INLINE_POLICY_QUOTA, roleName);
                inlinePolicies.put(policyName, policyDocument);
                invalidateInlinePolicyOwner("Role", role.getRoleId(), policyName);
                roles.put(roleName, role);
            }
        }
    }

    /**
     * CloudFormation compensation captures the stored document with the write. The returned
     * operation can restore that exact historical value, including policies saved before quotas
     * were enforced; it cannot admit a caller-supplied oversized replacement.
     */
    public InlinePolicyChange putUserPolicyWithRollback(String userName, String policyName, String document) {
        return changeInlinePolicy(users, "User", userName, policyName, () -> getUser(userName),
                IamUser::getUserId,
                IamUser::getInlinePolicies, () -> putUserPolicy(userName, policyName, document),
                document, USER_INLINE_POLICY_QUOTA);
    }

    public InlinePolicyChange deleteUserPolicyWithRollback(String userName, String policyName) {
        return changeInlinePolicy(users, "User", userName, policyName, () -> getUser(userName),
                IamUser::getUserId,
                IamUser::getInlinePolicies, () -> deleteUserPolicy(userName, policyName),
                null, USER_INLINE_POLICY_QUOTA);
    }

    public InlinePolicyChange putGroupPolicyWithRollback(String groupName, String policyName, String document) {
        return changeInlinePolicy(groups, "Group", groupName, policyName, () -> getGroup(groupName),
                IamGroup::getGroupId,
                IamGroup::getInlinePolicies, () -> putGroupPolicy(groupName, policyName, document),
                document, GROUP_INLINE_POLICY_QUOTA);
    }

    public InlinePolicyChange deleteGroupPolicyWithRollback(String groupName, String policyName) {
        return changeInlinePolicy(groups, "Group", groupName, policyName, () -> getGroup(groupName),
                IamGroup::getGroupId,
                IamGroup::getInlinePolicies, () -> deleteGroupPolicy(groupName, policyName),
                null, GROUP_INLINE_POLICY_QUOTA);
    }

    public InlinePolicyChange putRolePolicyWithRollback(String roleName, String policyName, String document) {
        return changeInlinePolicy(roles, "Role", roleName, policyName, () -> getValidatedRole(roleName),
                IamRole::getRoleId,
                IamRole::getInlinePolicies, () -> putRolePolicy(roleName, policyName, document),
                document, ROLE_INLINE_POLICY_QUOTA);
    }

    public InlinePolicyChange deleteRolePolicyWithRollback(String roleName, String policyName) {
        return changeInlinePolicy(roles, "Role", roleName, policyName, () -> getValidatedRole(roleName),
                IamRole::getRoleId,
                IamRole::getInlinePolicies, () -> deleteRolePolicy(roleName, policyName),
                null, ROLE_INLINE_POLICY_QUOTA);
    }

    private <T> InlinePolicyChange changeInlinePolicy(StorageBackend<String, T> store, String kind, String principal,
                                                       String policyName, Supplier<T> lookup, Function<T, String> identity,
                                                       Function<T, Map<String, String>> policies,
                                                       Runnable change, String expectedDocument,
                                                       InlineQuota quota) {
        synchronized (resourceNameLock) {
            T original = lookup.get();
            String account = regionResolver.getAccountId();
            String principalId = identity.apply(original);
            Map<String, String> inlinePolicies = policies.apply(original);
            synchronized (inlinePolicies) {
                String previousDocument = inlinePolicies.get(policyName);
                long previousSize = inlinePolicies.values().stream().mapToLong(IamQuotas::policySize).sum();
                Map<String, String> previousSiblings = new LinkedHashMap<>(inlinePolicies);
                previousSiblings.remove(policyName);
                InlinePolicyKey candidateKey = new InlinePolicyKey(account, kind, principalId, policyName);
                InlinePolicyOwner previousOwner = inlinePolicyOwner(candidateKey);
                InlinePolicyKey key = previousOwner == null ? candidateKey : previousOwner.key();
                change.run();
                // Remove an equal stale weak key before installing a new canonical key.
                inlinePolicyOwners.remove(key);
                InlinePolicyOwner owner = new InlinePolicyOwner(key);
                inlinePolicyOwners.put(key, new WeakReference<>(owner));
                return new InlinePolicyChange(previousDocument, previousSize, () -> {
                    synchronized (resourceNameLock) {
                        if (!account.equals(regionResolver.getAccountId())) {
                            throw inlinePolicyRollbackConflict(principal, policyName);
                        }
                        T current = store.get(principal).orElseThrow(() ->
                                inlinePolicyRollbackConflict(principal, policyName));
                        Map<String, String> currentPolicies = policies.apply(current);
                        synchronized (currentPolicies) {
                            if (inlinePolicyOwner(key) != owner
                                    || !Objects.equals(expectedDocument, currentPolicies.get(policyName))) {
                                throw inlinePolicyRollbackConflict(principal, policyName);
                            }
                            if (previousDocument != null) {
                                Map<String, String> currentSiblings = new LinkedHashMap<>(currentPolicies);
                                currentSiblings.remove(policyName);
                                if (!previousSiblings.equals(currentSiblings)) {
                                    checkInlinePolicyQuota(currentPolicies, policyName, previousDocument, quota,
                                            principal);
                                }
                            }
                            if (previousDocument == null) {
                                currentPolicies.remove(policyName);
                            } else {
                                currentPolicies.put(policyName, previousDocument);
                            }
                            store.put(principal, current);
                            inlinePolicyOwners.remove(key);
                            if (previousOwner != null) {
                                inlinePolicyOwners.put(previousOwner.key(), new WeakReference<>(previousOwner));
                            }
                        }
                    }
                });
            }
        }
    }

    private record InlinePolicyKey(String account, String kind, String principalId, String policyName) {}

    private record InlinePolicyOwner(InlinePolicyKey key) {}

    private InlinePolicyOwner inlinePolicyOwner(InlinePolicyKey key) {
        WeakReference<InlinePolicyOwner> owner = inlinePolicyOwners.get(key);
        return owner == null ? null : owner.get();
    }

    private void invalidateInlinePolicyOwner(String kind, String principalId, String policyName) {
        inlinePolicyOwners.remove(new InlinePolicyKey(regionResolver.getAccountId(), kind, principalId, policyName));
    }

    /** {@code previousSize} counts every inline policy the principal had, as its quota does. */
    public record InlinePolicyChange(String previousDocument, long previousSize, Runnable rollback) {}

    /**
     * An {@link InlinePolicyChange} a caller stored, for an undo after its {@code rollback} is gone.
     * {@code refused} is one that {@code rollback} refused already, because of a later write. A change
     * stored before the undo went by the principal's name holds its ID as well, which is not read.
     */
    @RegisterForReflection
    @JsonIgnoreProperties("principalId")
    public record StoredInlinePolicyChange(String before, String after, long previousSize, boolean refused) {}

    /**
     * Undoes {@code change} on the principal of this name while the policy is still the document the change
     * left. A later write is kept and refused with ConcurrentModification. A policy that is as before already,
     * one the change did not alter, and one added to a principal that is gone since have nothing to undo.
     * As in {@link InlinePolicyChange}, a document saved before the quotas were enforced can return, as
     * long as the principal does not end up with more than it had. Without the room it fails with
     * LimitExceeded, and can be tried again once there is.
     */
    public void undoInlinePolicyChange(String kind, String principal, String policyName,
                                       StoredInlinePolicyChange change) {
        switch (kind) {
            case "User" -> undoInlinePolicyChange(users, principal, policyName, change, () -> getUser(principal),
                    IamUser::getUserId, IamUser::getInlinePolicies, kind, USER_INLINE_POLICY_QUOTA);
            case "Group" -> undoInlinePolicyChange(groups, principal, policyName, change, () -> getGroup(principal),
                    IamGroup::getGroupId, IamGroup::getInlinePolicies, kind, GROUP_INLINE_POLICY_QUOTA);
            case "Role" -> undoInlinePolicyChange(roles, principal, policyName, change, () -> getRole(principal),
                    IamRole::getRoleId, IamRole::getInlinePolicies, kind, ROLE_INLINE_POLICY_QUOTA);
            default -> throw new IllegalArgumentException(kind);
        }
    }

    private <T> void undoInlinePolicyChange(StorageBackend<String, T> store, String principal, String policyName,
                                            StoredInlinePolicyChange change, Supplier<T> lookup,
                                            Function<T, String> identity, Function<T, Map<String, String>> policies,
                                            String kind, InlineQuota quota) {
        String before = change.before();
        if (Objects.equals(before, change.after())) {
            return;
        }
        synchronized (resourceNameLock) {
            if (before == null && store.get(principal).isEmpty()) {
                return;
            }
            T current = lookup.get();
            Map<String, String> inlinePolicies = policies.apply(current);
            synchronized (inlinePolicies) {
                String live = inlinePolicies.get(policyName);
                if (Objects.equals(before, live)) {
                    return;
                }
                if (change.refused() || !Objects.equals(change.after(), live)) {
                    throw inlinePolicyRollbackConflict(principal, policyName);
                }
                if (before != null && inlinePolicySize(inlinePolicies, policyName, before) > change.previousSize()) {
                    checkInlinePolicyQuota(inlinePolicies, policyName, before, quota, principal);
                }
                if (before == null) {
                    inlinePolicies.remove(policyName);
                } else {
                    inlinePolicies.put(policyName, before);
                }
                invalidateInlinePolicyOwner(kind, identity.apply(current), policyName);
                store.put(principal, current);
            }
        }
    }

    private static AwsException inlinePolicyRollbackConflict(String principal, String policyName) {
        return new AwsException("ConcurrentModification",
                "Cannot restore inline policy " + policyName + " on " + principal
                        + " because its rollback ownership or state changed after the update.", 409);
    }

    /**
     * Refuses inline policies past {@code quota} once {@code policyDocument} is put as {@code policyName}, in the one
     * message AWS's evaluation suite verifies for the operation that puts it ({@link IamQuotaRefusals}), naming the
     * entity {@code entityName}.
     */
    private static void checkInlinePolicyQuota(Map<String, String> inlinePolicies, String policyName,
                                               String policyDocument, InlineQuota quota, String entityName) {
        long aggregateSize = inlinePolicySize(inlinePolicies, policyName, policyDocument);
        if (aggregateSize > quota.limit()) {
            throw IamQuotaRefusals.limitExceeded(quota.operation(), quota.limit(), entityName);
        }
    }

    private static long inlinePolicySize(Map<String, String> policies, String name, String document) {
        return policies.entrySet().stream()
                .filter(entry -> !entry.getKey().equals(name))
                .mapToLong(entry -> IamQuotas.policySize(entry.getValue()))
                .sum() + IamQuotas.policySize(document);
    }

    public String getRolePolicy(String roleName, String policyName) {
        validateRoleName(roleName);
        IamRole role = getRole(roleName);
        String doc = role.getInlinePolicies().get(policyName);
        if (doc == null) {
            throw new AwsException("NoSuchEntity",
                    "The role policy with name " + policyName + " cannot be found.", 404);
        }
        return doc;
    }

    public void deleteRolePolicy(String roleName, String policyName) {
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "DeleteRolePolicy");
            if (role.getInlinePolicies().remove(policyName) == null) {
                throw new AwsException("NoSuchEntity",
                        "The role policy with name " + policyName + " cannot be found.", 404);
            }
            invalidateInlinePolicyOwner("Role", role.getRoleId(), policyName);
            roles.put(roleName, role);
        }
    }

    public List<String> listRolePolicies(String roleName) {
        validateRoleName(roleName);
        return new ArrayList<>(getRole(roleName).getInlinePolicies().keySet());
    }

    // =========================================================================
    // Access Keys
    // =========================================================================

    public AccessKey createAccessKey(String userName) {
        synchronized (accessKeyLock) {
            // Confirmed under the lock, not before it, the way UploadSigningCertificate confirms
            // its own: DeleteUser checks for access keys holding this same lock, so the two cannot
            // interleave into a key owned by a user that no longer exists.
            getUser(userName);
            long existingCount = userAccessKeys(userName).size();
            if (existingCount >= IamQuotaRefusals.limit("AccessKeysPerUser")) {
                throw IamQuotaRefusals.exceeded("CreateAccessKey", "AccessKeysPerUser");
            }
            String keyId = "AKIA" + randomId(16);
            String secretKey = randomSecret(40);
            AccessKey key = new AccessKey(keyId, secretKey, userName);
            accessKeys.put(keyId, key);
            LOG.infov("Created access key for user: {0}", userName);
            return key;
        }
    }

    public void deleteAccessKey(String userName, String accessKeyId) {
        synchronized (accessKeyLock) {
            AccessKey key = userAccessKey(userName, accessKeyId);
            accessKeys.delete(key.getAccessKeyId());
        }
    }

    public List<AccessKey> listAccessKeys(String userName) {
        getUser(userName); // validates existence
        return userAccessKeys(userName);
    }

    private List<AccessKey> userAccessKeys(String userName) {
        return accessKeys.scan(k -> true).stream()
                .filter(ak -> userName.equals(ak.getUserName()))
                .toList();
    }

    /**
     * Sets an access key's status. The status is held to {@code statusType} ahead of this, by the
     * model the Query front door reads, so a value outside the set and an omitted one are both
     * answered before any key is looked up. The CloudFormation provisioner validates the status it
     * resolves from a template before it calls here, that path having no front door of its own.
     */
    public void updateAccessKey(String userName, String accessKeyId, String status) {
        synchronized (accessKeyLock) {
            AccessKey key = userAccessKey(userName, accessKeyId);
            key.setStatus(status);
            accessKeys.put(accessKeyId, key);
        }
    }

    /**
     * Records a request authenticated with an active long-term access key as the key's last use. The
     * credential report says "When an access key is used more than once in a 15-minute span, only the
     * first use is recorded", so a use within 15 minutes of the recorded one changes nothing, and is
     * answered from one read: {@code serviceName} is worked out, and the lock taken, only for a use
     * that is recorded. The key is read again under the lock that every other write to it holds, so a
     * use recorded meanwhile, a status change or a delete is never undone.
     *
     * <p>Temporary credentials, the {@code test} stand-in and an account-root key are no IAM access
     * key, and are not recorded.
     */
    public void recordAccessKeyUse(String accessKeyId, String region, Supplier<String> serviceName) {
        if (accessKeyId == null || isTemporaryAccessKey(accessKeyId)) {
            return;
        }
        Instant now = clock.instant();
        if (accessKeys.get(accessKeyId).filter(key -> startsAUseSpan(key, now)).isEmpty()) {
            return;
        }
        String service = serviceName.get();
        synchronized (accessKeyLock) {
            accessKeys.get(accessKeyId).filter(key -> startsAUseSpan(key, now)).ifPresent(key -> {
                key.setLastUsed(new AccessKeyLastUsed(now, region, service));
                accessKeys.put(accessKeyId, key);
            });
        }
    }

    private static boolean startsAUseSpan(AccessKey key, Instant now) {
        AccessKeyLastUsed recorded = key.getLastUsed();
        return CREDENTIAL_STATUS_ACTIVE.equals(key.getStatus())
                && (recorded == null || !now.isBefore(recorded.lastUsedDate().plus(ACCESS_KEY_USE_SPAN)));
    }

    /** The user's key with this id, or the NoSuchEntity each of these operations answers. */
    private AccessKey userAccessKey(String userName, String accessKeyId) {
        AccessKey key = accessKeys.get(accessKeyId)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "Access key " + accessKeyId + " not found.", 404));
        if (!key.getUserName().equals(userName)) {
            throw new AwsException("NoSuchEntity",
                    "Access key " + accessKeyId + " does not belong to user " + userName + ".", 404);
        }
        return key;
    }

    // =========================================================================
    // Centralized root access management (org-scoped, IAM Query endpoint)
    // =========================================================================

    // The toggles themselves. Who may read or move them, and which organization's record they
    // belong to, is CentralRootAccess: it is the caller of all five and the only one that should
    // be, these having no caller check of their own.

    /** Currently-enabled centralized root features, in enablement order. Empty for a fresh org. */
    public List<String> listOrganizationsFeatures() {
        return new ArrayList<>(currentRootFeatures().getEnabledFeatures());
    }

    public List<String> enableOrganizationsRootCredentialsManagement() {
        return addRootFeature(FEATURE_ROOT_CREDENTIALS);
    }

    public List<String> enableOrganizationsRootSessions() {
        return addRootFeature(FEATURE_ROOT_SESSIONS);
    }

    public List<String> disableOrganizationsRootCredentialsManagement() {
        return removeRootFeature(FEATURE_ROOT_CREDENTIALS);
    }

    public List<String> disableOrganizationsRootSessions() {
        return removeRootFeature(FEATURE_ROOT_SESSIONS);
    }

    private OrganizationRootFeatures currentRootFeatures() {
        return orgRootFeatures.get(ROOT_FEATURES_KEY).orElseGet(OrganizationRootFeatures::new);
    }

    private List<String> addRootFeature(String feature) {
        OrganizationRootFeatures features = currentRootFeatures();
        features.getEnabledFeatures().add(feature);
        orgRootFeatures.put(ROOT_FEATURES_KEY, features);
        LOG.infov("Enabled centralized root feature {0}", feature);
        return new ArrayList<>(features.getEnabledFeatures());
    }

    private List<String> removeRootFeature(String feature) {
        OrganizationRootFeatures features = currentRootFeatures();
        features.getEnabledFeatures().remove(feature);
        orgRootFeatures.put(ROOT_FEATURES_KEY, features);
        LOG.infov("Disabled centralized root feature {0}", feature);
        return new ArrayList<>(features.getEnabledFeatures());
    }

    // =========================================================================
    // Instance Profiles
    // =========================================================================

    public InstanceProfile createInstanceProfile(String instanceProfileName, String path) {
        synchronized (resourceNameLock) {
            if (containsNameIgnoreCase(
                    instanceProfiles, InstanceProfile::getInstanceProfileName, instanceProfileName)) {
                throw new AwsException("EntityAlreadyExists",
                        "Instance Profile " + instanceProfileName + " already exists.", 409);
            }
            String profileId = "AIPA" + randomId(16);
            String normalizedPath = normalizePath(path);
            String arn = iamArn("instance-profile", normalizedPath, instanceProfileName);
            InstanceProfile profile = new InstanceProfile(profileId, instanceProfileName, normalizedPath, arn);
            instanceProfiles.put(instanceProfileName, profile);
            LOG.infov("Created instance profile: {0}", instanceProfileName);
            return profile;
        }
    }

    /**
     * The instance profile {@code nameOrArn} names in {@code accountId}, read as EC2 reads the profile a request
     * names: by its name, or by its ARN, which must be the profile's own, its path and account included, so an ARN
     * of another account or path names none; empty for one {@code iam} does not hold there. The one reading IAM's
     * passed-role check, EMR's instance profile and an EC2 instance's credentials share, so a profile none of them
     * finds is used by none.
     */
    public static Optional<InstanceProfile> instanceProfileNamed(IamService iam, String accountId, String nameOrArn) {
        if (nameOrArn == null || nameOrArn.isBlank()) {
            return Optional.empty();
        }
        if (!AwsArnUtils.isArn(nameOrArn)) {
            return iam.findInstanceProfile(accountId, nameOrArn);
        }
        return iam.findInstanceProfile(accountId, AwsArnUtils.parse(nameOrArn).resourceId())
                .filter(profile -> nameOrArn.equals(profile.getArn()));
    }

    /**
     * The tags IAM holds on the customer managed policy, instance profile, OpenID Connect provider, server certificate
     * or virtual MFA device the ARN names, read in place in the ARN's account, a pre-multi-account entry of the default
     * account included, so reading them leaves the store as it is; an instance profile or a server certificate, stored
     * by its name, only when its ARN, path included, is the one named. Empty for any other resource, or one IAM does
     * not hold.
     */
    public Map<String, String> heldTags(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String resource = parsed.resource();
        String name = resource.substring(resource.lastIndexOf('/') + 1);
        Optional<Map<String, String>> tags;
        if (resource.startsWith("policy/")) {
            tags = AccountAwareStorageBackend.readInAccount(policies, account, arn).map(IamPolicy::getTags);
        } else if (resource.startsWith("instance-profile/")) {
            tags = AccountAwareStorageBackend.readInAccount(instanceProfiles, account, name)
                    .filter(profile -> arn.equals(profile.getArn())).map(InstanceProfile::getTags);
        } else if (resource.startsWith("oidc-provider/")) {
            tags = AccountAwareStorageBackend.readInAccount(oidcProviders, account, arn)
                    .map(OpenIDConnectProvider::getTags);
        } else if (resource.startsWith("server-certificate/")) {
            tags = AccountAwareStorageBackend.readInAccount(serverCertificates, account, name)
                    .filter(certificate -> arn.equals(certificate.getArn())).map(ServerCertificate::getTags);
        } else if (resource.startsWith("mfa/")) {
            tags = AccountAwareStorageBackend.readInAccount(virtualMfaDevices, account, arn)
                    .map(VirtualMfaDevice::getTags);
        } else {
            tags = Optional.empty();
        }
        return tags.map(Map::copyOf).orElse(Map.of());
    }

    public Optional<InstanceProfile> findInstanceProfile(String accountId, String profileName) {
        if (instanceProfiles instanceof AccountAwareStorageBackend<InstanceProfile> aware) {
            return aware.getForAccount(accountId, profileName);
        }
        return instanceProfiles.get(profileName);
    }

    public InstanceProfile getInstanceProfile(String instanceProfileName) {
        return instanceProfiles.get(instanceProfileName)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "Instance Profile " + instanceProfileName + " cannot be found.", 404));
    }

    public void deleteInstanceProfile(String instanceProfileName) {
        // Decided under the lock the attach path takes, so a role cannot be paired between the
        // membership read and the delete; the profile's own monitor guards the read itself.
        synchronized (resourceNameLock) {
            InstanceProfile profile = getInstanceProfile(instanceProfileName);
            List<String> roleNames = profile.getRoleNames();
            synchronized (roleNames) {
                if (!roleNames.isEmpty()) {
                    throw new AwsException("DeleteConflict", MUST_REMOVE_PROFILE_ROLES_FIRST, 409);
                }
                instanceProfiles.delete(instanceProfileName);
            }
        }
    }

    public List<InstanceProfile> listInstanceProfiles(String pathPrefix) {
        String prefix = pathPrefix != null ? pathPrefix : "/";
        return instanceProfiles.scan(k -> true).stream()
                .filter(p -> p.getPath().startsWith(prefix))
                .toList();
    }

    public void addRoleToInstanceProfile(String instanceProfileName, String roleName) {
        // The lock DeleteRole and DeleteInstanceProfile decide under, taken outside the profile's
        // own monitor as every path here does, so this cannot pair a role with a profile while
        // either delete is between reading the pairing and acting on what it read.
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            InstanceProfile profile = getInstanceProfile(instanceProfileName);
            requireModifiable(getRole(roleName), roleName, "AddRoleToInstanceProfile");
            List<String> roleNames = profile.getRoleNames();
            synchronized (roleNames) {
                if (!roleNames.contains(roleName)) {
                    if (roleNames.size() >= IamQuotaRefusals.limit(INSTANCE_SESSIONS_QUOTA)) {
                        // The quota name is what says which of the operation's limits fired: the one AWS's
                        // evaluation suite records for a second role, rather than a roles-per-profile quota.
                        throw IamQuotaRefusals.exceeded("AddRoleToInstanceProfile", INSTANCE_SESSIONS_QUOTA);
                    }
                    roleNames.add(roleName);
                    instanceProfiles.put(instanceProfileName, profile);
                    indexPairing(instanceProfileName, roleName);
                }
            }
        }
    }

    public void removeRoleFromInstanceProfile(String instanceProfileName, String roleName) {
        // The lock the attach and the two deletes decide under, outside the profile's own monitor
        // as they all take it: the pairing index is written here and read by DeleteRole, and both
        // have to see the same thing the profile's own list says.
        synchronized (resourceNameLock) {
            validateRoleName(roleName);
            InstanceProfile profile = getInstanceProfile(instanceProfileName);
            // Tolerates an already-deleted role that the profile still lists, so guard only what
            // is still there; what the profile never held is a different case and AWS refuses it.
            roles.get(roleName).ifPresent(role -> requireModifiable(role, roleName, "RemoveRoleFromInstanceProfile"));
            List<String> roleNames = profile.getRoleNames();
            // Whether the pairing is there and the removal of it are one decision, taken on the
            // monitor the attach path holds, so a concurrent attach cannot land between them.
            synchronized (roleNames) {
                if (!roleNames.remove(roleName)) {
                    throw new AwsException("NoSuchEntity", "Role " + roleName + " in Instance Profile "
                            + instanceProfileName + " cannot be found.", 404);
                }
                instanceProfiles.put(instanceProfileName, profile);
                unindexPairing(instanceProfileName, roleName);
            }
        }
    }

    public List<InstanceProfile> listInstanceProfilesForRole(String roleName) {
        validateRoleName(roleName);
        getRole(roleName); // validates existence
        return instanceProfiles.scan(k -> true).stream()
                .filter(p -> p.getRoleNames().contains(roleName))
                .toList();
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (IamUser user : users.scan(k -> true)) {
            addIamResource(resources, user.getArn(), "iam:user", user.getCreateDate(), user.getTags());
        }
        for (IamRole role : roles.scan(k -> true)) {
            addIamResource(resources, role.getArn(), "iam:role", role.getCreateDate(), role.getTags());
        }
        return resources;
    }

    private void addIamResource(List<ExplorerResource> out, String arn, String type,
                                Instant createDate, Map<String, String> tags) {
        if (arn == null) {
            return;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        // IAM is a global service: its ARNs carry no region. Resource Explorer reports
        // global resources with the region "global" (not an empty string).
        String region = parsed.region() == null || parsed.region().isEmpty()
                ? "global"
                : parsed.region();
        out.add(new ExplorerResource(
                arn, type, "iam",
                region, parsed.accountId(),
                createDate != null ? createDate : Instant.now(),
                tags != null ? tags : Map.of()));
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(
                new SupportedResourceType("iam:user", "iam", true),
                new SupportedResourceType("iam:role", "iam", true));
    }

    // =========================================================================
    // Account Aliases
    // ==================================================================
    public Optional<String> getAccountAlias() {
        return accountAliases.get(ACCOUNT_ALIAS_KEY);
    }

    /**
     * An account holds one alias, and AWS enforces that by replacement rather than rejection:
     * creating a free alias while another is set silently swaps it. {@code EntityAlreadyExists}
     * means the requested name is taken — globally on AWS, since aliases are unique across all
     * accounts. Only the "you already hold this one" case can arise here, because the store is
     * namespaced per account and holds no other account's aliases.
     */
    public void createAccountAlias(String alias) {
        validateAccountAlias(alias);
        synchronized (accountAliasLock) {
            Optional<String> existing = accountAliases.get(ACCOUNT_ALIAS_KEY);
            if (existing.isPresent() && existing.get().equals(alias)) {
                throw new AwsException("EntityAlreadyExists",
                        "The account alias " + alias + " already exists.", 409);
            }
            accountAliases.put(ACCOUNT_ALIAS_KEY, alias);
        }
        LOG.infov("Set IAM account alias: {0}", alias);
    }

    /**
     * AWS requires the caller to name the alias being removed and rejects a mismatch, so a stale
     * value in a delete call cannot silently clear the current alias.
     */
    public void deleteAccountAlias(String alias) {
        // AWS applies the same pattern constraint to delete as to create, so a malformed value is
        // a ValidationError rather than a miss.
        validateAccountAlias(alias);
        synchronized (accountAliasLock) {
            String existing = accountAliases.get(ACCOUNT_ALIAS_KEY)
                    .orElseThrow(() -> new AwsException("NoSuchEntity",
                            "The account alias " + alias + " cannot be found.", 404));
            if (!existing.equals(alias)) {
                throw new AwsException("NoSuchEntity",
                        "The account alias " + alias + " cannot be found.", 404);
            }
            accountAliases.delete(ACCOUNT_ALIAS_KEY);
        }
        LOG.infov("Deleted IAM account alias: {0}", alias);
    }

    /**
     * An alias held to what a {@code CreateAccountAlias} request naming it is held to ahead of the operation: the
     * model's constraints, and the sentence AWS's evaluation suite records IAM answering one breaking its pattern.
     */
    private void validateAccountAlias(String alias) {
        IamRequestShapes.checkMember("CreateAccountAlias", "AccountAlias", alias);
    }

    // =========================================================================
    // Account Password Policy
    // =========================================================================

    public Optional<AccountPasswordPolicy> getAccountPasswordPolicy() {
        return passwordPolicies.get(ACCOUNT_PASSWORD_POLICY_KEY);
    }

    /**
     * Unlike the account alias, an account password policy is set wholesale — every call replaces
     * the stored policy rather than merging into it, matching AWS: fields the caller omits reset to
     * their documented defaults instead of carrying over the previous policy's value.
     */
    public AccountPasswordPolicy updateAccountPasswordPolicy(AccountPasswordPolicy policy) {
        passwordPolicies.put(ACCOUNT_PASSWORD_POLICY_KEY, policy);
        LOG.infov("Updated IAM account password policy");
        return policy;
    }

    /**
     * AWS raises NoSuchEntity when no custom policy has ever been set, rather than treating the
     * delete as a no-op — DeleteAccountAlias's mismatch case is the same shape of "there is nothing
     * here to remove."
     */
    public void deleteAccountPasswordPolicy() {
        if (passwordPolicies.get(ACCOUNT_PASSWORD_POLICY_KEY).isEmpty()) {
            throw new AwsException("NoSuchEntity",
                    "The account policy with name PasswordPolicy cannot be found.", 404);
        }
        passwordPolicies.delete(ACCOUNT_PASSWORD_POLICY_KEY);
        LOG.infov("Deleted IAM account password policy");
    }

    // =========================================================================
    // Login Profiles
    // =========================================================================

    /** A user holds at most one login profile: creating a second is EntityAlreadyExists. */
    public LoginProfile createLoginProfile(String userName, String password, boolean passwordResetRequired) {
        getUser(userName);
        LoginProfile profile;
        synchronized (loginProfileLock) {
            if (loginProfiles.get(userName).isPresent()) {
                throw new AwsException("EntityAlreadyExists",
                        "Login Profile for User " + userName + " already exists.", 409);
            }
            validatePassword(password, "password");
            // No profile to pass: a password being set for the first time replaces nothing, and a
            // profile deleted and recreated takes its history with it.
            checkPasswordPolicy(password, null);
            profile = new LoginProfile(userName, password, passwordResetRequired);
            // Stamped from the service's clock, as every later password change is, so the
            // credential report compares times read from one timeline.
            Instant now = clock.instant();
            profile.setCreateDate(now);
            profile.setPasswordLastChanged(now);
            loginProfiles.put(userName, profile);
        }
        LOG.infov("Created IAM login profile for user: {0}", userName);
        return profile;
    }

    public LoginProfile getLoginProfile(String userName) {
        getUser(userName);
        return loginProfiles.get(userName)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "Login Profile for User " + userName + " cannot be found.", 404));
    }

    /**
     * Replaces the fields the caller supplies; unlike {@link #updateAccountPasswordPolicy}, an
     * omitted field here carries over its previous value rather than resetting to a default.
     * {@code Password} and {@code PasswordResetRequired} are independently optional on AWS's
     * {@code UpdateLoginProfile}, so a caller rotating only the password must not accidentally
     * clear the reset-required flag, and vice versa.
     */
    public void updateLoginProfile(String userName, String password, Boolean passwordResetRequired) {
        synchronized (loginProfileLock) {
            LoginProfile profile = getLoginProfile(userName);
            if (password != null) {
                validatePassword(password, "password");
                checkPasswordPolicy(password, profile);
                recordSupersededPassword(profile);
                profile.setPassword(password);
                profile.setPasswordLastChanged(clock.instant());
            }
            if (passwordResetRequired != null) {
                profile.setPasswordResetRequired(passwordResetRequired);
            }
            loginProfiles.put(userName, profile);
        }
        LOG.infov("Updated IAM login profile for user: {0}", userName);
    }

    public void deleteLoginProfile(String userName) {
        getUser(userName);
        synchronized (loginProfileLock) {
            if (loginProfiles.get(userName).isEmpty()) {
                throw new AwsException("NoSuchEntity",
                        "Login Profile for User " + userName + " cannot be found.", 404);
            }
            loginProfiles.delete(userName);
        }
        LOG.infov("Deleted IAM login profile for user: {0}", userName);
    }

    /**
     * Changes the password of the IAM user who is calling, which is the only user
     * {@code ChangePassword} can act on: the reference says it "changes the password of the IAM
     * user who is calling this operation" and that "the AWS account root user password is not
     * affected by this operation". The caller is resolved from the signing access key before this
     * is reached, so the user name here is already that user.
     *
     * <p>The old password is checked before the new one is held to the account's policy, so a
     * caller who cannot prove the current password is refused on that alone and learns nothing
     * about what the policy would have required.
     *
     * <p>The comparison and the write are one step under {@code loginProfileLock}, which is what
     * makes the refusal above mean anything: read apart from the write, two requests presenting
     * the same valid old password would both pass the comparison and both be told they had set
     * the password, while only the later write survived.
     *
     * <p>A successful change clears {@code PasswordResetRequired}. The user guide's own reason for
     * the "Password expiration requires administrator reset" option is that it stops users
     * updating their own password through the console, and says that even then "IAM users with
     * iam:ChangePassword permission and active access keys can reset their own IAM user console
     * password programmatically", which is only true if the change itself clears the state the
     * reset left behind.
     *
     * <p>A mismatched old password answers {@link #passwordChangeRefused}, captured from a real
     * account: the reference publishes no error for one, and none of the six this operation
     * declares describes it. The error it does document for a caller that is not an IAM user is
     * {@code InvalidUserType}, raised by the handler. A new password the account's policy refuses
     * is the case the operation does declare an error for, and keeps it.
     */
    public void changePassword(String userName, String oldPassword, String newPassword) {
        validatePassword(oldPassword, "oldPassword");
        validatePassword(newPassword, "newPassword");
        synchronized (loginProfileLock) {
            LoginProfile profile = getLoginProfile(userName);
            if (!oldPassword.equals(profile.getPassword())) {
                throw passwordChangeRefused();
            }
            checkPasswordPolicy(newPassword, profile);
            recordSupersededPassword(profile);
            profile.setPassword(newPassword);
            profile.setPasswordLastChanged(clock.instant());
            profile.setPasswordResetRequired(false);
            loginProfiles.put(userName, profile);
        }
        LOG.infov("Changed the IAM console password of user: {0}", userName);
    }

    /**
     * What a wrong old password is refused with, captured from a real account:
     * {@code AccessDenied} 403 and "Either the new password does not conform to the account
     * password policy or the old password was incorrect.". The sentence is AWS's own and is sent
     * as captured, naming both of the operation's causes without saying which one refused the
     * call, so a caller who cannot prove the current password learns nothing about the policy
     * either.
     *
     * <p>That it names the policy half does not settle the policy half. The capture covers a wrong
     * old password with a conforming new one, nothing records AWS answering this for a password
     * the policy refuses, and the model declares {@code PasswordPolicyViolation} on this operation
     * for exactly that case, so that is what the policy half keeps until a capture says otherwise.
     */
    private static AwsException passwordChangeRefused() {
        return new AwsException("AccessDenied",
                "Either the new password does not conform to the account password policy or the "
                        + "old password was incorrect.", 403);
    }

    /**
     * The account's password policy applied to a password about to be stored, and only when the
     * account has ever set one, matching {@link #getAccountPasswordPolicy}'s own
     * NoSuchEntity-by-default semantics. {@code replacing} is the profile the password is being
     * written over, or null when there is none to reuse a password from.
     *
     * <p>Every caller that stores a password answers it the same way, {@code ChangePassword}
     * included: {@code PasswordPolicyViolation} naming the rule that failed.
     */
    private void checkPasswordPolicy(String password, LoginProfile replacing) {
        getAccountPasswordPolicy().ifPresent(policy -> {
            checkPasswordAgainstPolicy(password, policy);
            if (replacing != null) {
                checkPasswordNotReused(replacing, password, policy);
            }
        });
    }

    /**
     * Refuses a password the account's reuse window still holds. The reference defines
     * {@code PasswordReusePrevention} as "the number of previous passwords that IAM users are
     * prevented from reusing", with no value meaning "IAM users are not prevented from reusing
     * previous passwords", so the window is that many superseded passwords.
     *
     * <p>The sentence is this package's own and stays that way: AWS publishes no wording for a
     * reused password and nothing records one, where the five rules of {@link PasswordRule} carry
     * two recordings between them. A recording moves this one site.
     *
     * <p>The password the profile currently holds is refused alongside them, which the reference
     * does not spell out. Reading it the other way makes a window of 1 refuse nothing a user
     * would attempt: it would leave setting a password to the value it already has allowed, and
     * that is reuse in the only sense the setting exists to stop. Counting the current password
     * first is also what makes the A to B and back to A case refusable at the smallest window the
     * policy accepts.
     */
    private static void checkPasswordNotReused(LoginProfile profile, String password,
                                               AccountPasswordPolicy policy) {
        Integer window = policy.getPasswordReusePrevention();
        if (window == null) {
            return;
        }
        List<String> held = profile.getPreviousPasswords();
        List<String> refused = new ArrayList<>();
        refused.add(profile.getPassword());
        refused.addAll(held.subList(0, Math.min(window, held.size())));
        if (refused.contains(password)) {
            throw new AwsException("PasswordPolicyViolation",
                    "Password does not conform to the account password policy. It must not be the "
                            + "current password or one of the previous " + window
                            + " passwords.", 400);
        }
    }

    /**
     * Moves the password a profile is about to lose into its history, newest first. Bounded at the
     * largest window {@code PasswordReusePrevention} accepts, since nothing can be asked about a
     * password further back than that.
     */
    private static void recordSupersededPassword(LoginProfile profile) {
        List<String> held = profile.getPreviousPasswords();
        held.add(0, profile.getPassword());
        while (held.size() > PASSWORD_REUSE_PREVENTION_CEILING) {
            held.remove(held.size() - 1);
        }
    }

    /**
     * {@code passwordType}, which every password member on every one of these operations shares.
     * The member is named so the message is the one AWS gives for the parameter that failed:
     * {@code ChangePassword} has two of them, and a caller told that 'password' failed has to
     * guess which.
     *
     * <p>An absent member and an empty one are different answers. The pattern requires at least
     * one character, so an empty value fails the constraint, where an absent one was never
     * supplied at all.
     */
    private static void validatePassword(String password, String member) {
        if (password == null) {
            throw IamValidationErrors.notNull(member);
        }
        if (!LOGIN_PROFILE_PASSWORD_PATTERN.matcher(password).matches()) {
            throw SmithyValidationErrors.validationError(
                    "Value at '" + member
                            + "' failed to satisfy constraint: Member must have length less than "
                            + "or equal to 128 and greater than or equal to 1");
        }
    }

    /**
     * One rule of the account password policy, named the way AWS names it. A refusal carries one
     * of these and no more, even where the password breaks several, so the rules are checked in
     * the order a refusal names them: the length first, then the character classes in the order
     * the policy declares them.
     *
     * <p>Two of the five are captured from a real account, both {@code PasswordPolicyViolation}
     * 400 with a sender fault and both on {@code CreateLoginProfile}: the length on 2026-10-29,
     * with the policy's own minimum substituted, and the symbol on 2026-11-11, which is wholly
     * fixed text and names no symbol set. The three character classes left carry no recording and
     * take the same shape, which is this emulator's reading rather than a measurement, and so is
     * the order above. Neither recorded sentence ends in a period.
     */
    private enum PasswordRule {
        MINIMUM_LENGTH,
        UPPERCASE,
        LOWERCASE,
        NUMBER,
        SYMBOL;

        private String sentenceFor(AccountPasswordPolicy policy) {
            return switch (this) {
                case MINIMUM_LENGTH -> "a minimum length of " + policy.getMinimumPasswordLength();
                case UPPERCASE -> "at least one uppercase letter";
                case LOWERCASE -> "at least one lowercase letter";
                case NUMBER -> "at least one number";
                case SYMBOL -> "at least one symbol";
            };
        }

        private boolean isBrokenBy(String password, AccountPasswordPolicy policy) {
            return switch (this) {
                case MINIMUM_LENGTH -> password.length() < policy.getMinimumPasswordLength();
                case UPPERCASE -> policy.isRequireUppercaseCharacters()
                        && password.chars().noneMatch(Character::isUpperCase);
                case LOWERCASE -> policy.isRequireLowercaseCharacters()
                        && password.chars().noneMatch(Character::isLowerCase);
                case NUMBER -> policy.isRequireNumbers()
                        && password.chars().noneMatch(Character::isDigit);
                case SYMBOL -> policy.isRequireSymbols()
                        && password.chars().allMatch(Character::isLetterOrDigit);
            };
        }

        private AwsException refusal(AccountPasswordPolicy policy) {
            return new AwsException("PasswordPolicyViolation",
                    "Password should have " + sentenceFor(policy), 400);
        }
    }

    private void checkPasswordAgainstPolicy(String password, AccountPasswordPolicy policy) {
        for (PasswordRule rule : PasswordRule.values()) {
            if (rule.isBrokenBy(password, policy)) {
                throw rule.refusal(policy);
            }
        }
    }

    /**
     * A name held to the pattern every IAM name type declares. The constraints read ahead of the
     * operation answer this for a request that arrives through the Query protocol, so what reaches
     * here is a caller inside the emulator, a seeded configuration or a template, and the wording
     * is the same either way.
     */
    private void validateIamResourceName(String value, String paramName) {
        if (value == null) {
            throw IamValidationErrors.notNull(memberPath(paramName));
        }
        if (!IAM_RESOURCE_NAME_PATTERN.matcher(value).matches()) {
            throw IamValidationErrors.validationError(memberPath(paramName), value,
                    "Member must satisfy regular expression pattern: "
                            + IAM_RESOURCE_NAME_PATTERN.pattern());
        }
    }

    /** The member's name as a validation message spells it, the request's with a lower first letter. */
    private static String memberPath(String paramName) {
        return Character.toLowerCase(paramName.charAt(0)) + paramName.substring(1);
    }

    /** The same for a path, which the model holds to its own length and pattern. */
    private void validateIamPath(String value, String paramName) {
        if (value == null) return;
        String path = memberPath(paramName);
        if (value.codePointCount(0, value.length()) > IAM_PATH_MAX_LENGTH) {
            throw IamValidationErrors.validationError(path, value,
                    "Member must have length less than or equal to " + IAM_PATH_MAX_LENGTH);
        }
        if (!IAM_PATH_PATTERN.matcher(value).matches()) {
            throw IamValidationErrors.validationError(path, value,
                    "Member must satisfy regular expression pattern: " + IAM_PATH_PATTERN.pattern());
        }
    }

    // Account properties and outbound web identity federation
    // =========================================================================

    /** Every account property, as GetAccountProperties returns them. */
    public Map<String, String> getAccountProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        for (String key : accountProperties.keys()) {
            accountProperties.get(key).ifPresent(value -> properties.put(key, value));
        }
        return properties;
    }

    /**
     * Sets account properties, all of which must be in one namespace AWS recognises.
     *
     * <p>The key is {@code Namespace/PropertyName}: AWS requires exactly one {@code /}, forbids a
     * leading or trailing one, and states that "all keys must belong to the same namespace". A
     * request mixing namespaces is rejected whole rather than partly applied.
     *
     * <p>The one namespace left is then held to the set AWS recognises, which it refuses with
     * {@code Unsupported namespace: <namespace>}, and the rejected write leaves every stored
     * property as it was. Storing the property instead left the account holding a key AWS never
     * accepted, with the caller never told, and a later read reporting it.
     *
     * <p>A value is then held to what its key publishes, where its key publishes anything: "the
     * service validates each value based on the property key's expected type". Only the key says
     * what a value may be, so the key is read first, and a request is refused whole here as it is
     * for its keys, since a property a request was refused for cannot be left stored.
     *
     * <p>The refusals are in that order, so a request naming two namespaces is answered for mixing
     * them whether or not either is recognised: a request names one namespace before there is a
     * namespace to look up, and a value's type before that. Which one AWS answers first is not
     * recorded, so the order is this package's reading, and it is the one that leaves every
     * request already being refused with the answer it already had.
     */
    public void putAccountProperties(Map<String, String> properties) {
        if (properties == null || properties.isEmpty()) {
            throw IamValidationErrors.notNull("properties");
        }
        String namespace = null;
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            String keyNamespace = accountPropertyNamespace(entry.getKey());
            if (namespace == null) {
                namespace = keyNamespace;
            } else if (!namespace.equals(keyNamespace)) {
                throw new AwsException("InvalidInput",
                        "All property keys must belong to the same namespace, but the request "
                                + "names both " + namespace + " and " + keyNamespace + ".", 400);
            }
        }
        if (!ACCOUNT_PROPERTY_NAMESPACES.contains(namespace)) {
            // AWS's own fixed text for this refusal, carrying the namespace half of the key as
            // the request spelled it, so nothing here may reword it or fold its case: which
            // spellings reach it is this package's reading, since only the one namespace is
            // published and nothing says how AWS reads its case.
            throw new AwsException("InvalidInput", "Unsupported namespace: " + namespace, 400);
        }
        for (Map.Entry<String, String> entry : properties.entrySet()) {
            List<String> published = ACCOUNT_PROPERTY_VALUES.get(entry.getKey());
            if (published != null && !published.contains(entry.getValue())) {
                // This package's own sentence: AWS publishes that a value is validated against its
                // key's type and nothing of what it answers when one is not. It names the key and
                // carries the value as the request sent it, as the refusals above carry theirs,
                // and the values in the order every page writes them.
                throw new AwsException("InvalidInput", "Property " + entry.getKey() + " expects "
                        + String.join(" or ", published) + ": " + entry.getValue(), 400);
            }
        }
        synchronized (accountPropertiesLock) {
            for (Map.Entry<String, String> entry : properties.entrySet()) {
                accountProperties.put(entry.getKey(), entry.getValue());
            }
        }
        LOG.infov("Set {0} account property/properties in namespace {1}",
                properties.size(), namespace);
    }

    /**
     * The namespace half of the key, whose own length and pattern, and whose value's length, the
     * model declares and {@code IamRequestShapes} answers ahead of this.
     *
     * <p>What is left here is not the same kind of error as those. The length and the pattern are
     * published constraints on the parameter, and the API Reference defines {@code ValidationError}
     * as the common error for input that "doesn't meet the required format or constraints". The
     * {@code Namespace/PropertyName} rule is not expressible in the published pattern, which admits
     * no slash, several, and a trailing one, so it is a rule the service applies after the format
     * is already satisfied: that is {@code InvalidInput}, "an invalid or out-of-range value".
     */
    private String accountPropertyNamespace(String key) {
        int separator = key == null ? -1 : key.indexOf('/');
        if (separator <= 0 || separator != key.lastIndexOf('/') || separator == key.length() - 1) {
            // AWS's own fixed text for this refusal, carrying the key exactly as the request
            // sent it, so nothing here may reword it or trim the key. Which spellings reach it is
            // this package's reading: no slash, several, and a trailing one share the sentence.
            // The IAM page carries the recording behind it and what it does and does not cover.
            throw new AwsException("InvalidInput",
                    "Property key must be in format Namespace/PropertyName: " + key, 400);
        }
        return key.substring(0, separator);
    }

    /** The account's global endpoint token version, {@code v1Token} or {@code v2Token}. */
    public void setSecurityTokenServicePreferences(String globalEndpointTokenVersion) {
        if (globalEndpointTokenVersion == null
                || !GLOBAL_ENDPOINT_TOKEN_VERSIONS.contains(globalEndpointTokenVersion)) {
            throw IamValidationErrors.validationError("globalEndpointTokenVersion",
                    globalEndpointTokenVersion, "Member must satisfy enum value set: ["
                            + String.join(", ", GLOBAL_ENDPOINT_TOKEN_VERSIONS) + "]");
        }
        stsPreferences.put(STS_PREFERENCES_KEY, globalEndpointTokenVersion);
        LOG.infov("Set the global endpoint token version to {0}", globalEndpointTokenVersion);
    }

    /** The stored token version, which AWS defaults to {@code v1Token} for an existing account. */
    public String getGlobalEndpointTokenVersion() {
        return stsPreferences.get(STS_PREFERENCES_KEY).orElse("v1Token");
    }

    /**
     * Turns on outbound web identity federation and returns the account's issuer URL. Enabling an
     * already-enabled account is {@code FeatureEnabled}, which AWS states directly: "You cannot
     * enable the feature multiple times."
     *
     * <p>The issuer is minted once and kept across a disable, so re-enabling returns the same URL.
     * See {@link OutboundWebIdentityFederation} for why.
     */
    public String enableOutboundWebIdentityFederation() {
        synchronized (outboundFederationLock) {
            OutboundWebIdentityFederation state =
                    outboundFederation.get(OUTBOUND_FEDERATION_KEY).orElse(null);
            if (state != null && state.isEnabled()) {
                throw new AwsException("FeatureEnabled",
                        "Outbound identity federation is already enabled for your AWS account. "
                                + "You cannot enable the feature multiple times.", 409);
            }
            if (state == null) {
                state = new OutboundWebIdentityFederation();
                state.setIssuerIdentifier(mintIssuerIdentifier());
            } else {
                reportIgnoredOutboundFederationIssuer(state.getIssuerIdentifier());
            }
            state.setEnabled(true);
            outboundFederation.put(OUTBOUND_FEDERATION_KEY, state);
            LOG.infov("Enabled outbound web identity federation with issuer {0}",
                    state.getIssuerIdentifier());
            return state.getIssuerIdentifier();
        }
    }

    /** Turns it off. Disabling an already-disabled account is {@code FeatureDisabled}. */
    public void disableOutboundWebIdentityFederation() {
        synchronized (outboundFederationLock) {
            OutboundWebIdentityFederation state = enabledOutboundFederation();
            state.setEnabled(false);
            outboundFederation.put(OUTBOUND_FEDERATION_KEY, state);
            LOG.info("Disabled outbound web identity federation");
        }
    }

    /**
     * The account's federation state while the feature is on, for a caller that answers its own
     * refusal rather than IAM's: STS turns a token request down with
     * {@code OutboundWebIdentityFederationDisabledException}, not with {@code FeatureDisabled}.
     */
    public Optional<OutboundWebIdentityFederation> findEnabledOutboundWebIdentityFederation() {
        synchronized (outboundFederationLock) {
            return outboundFederation.get(OUTBOUND_FEDERATION_KEY)
                    .filter(OutboundWebIdentityFederation::isEnabled);
        }
    }

    /** The issuer URL and whether JWT vending is on, which it is while the feature is enabled. */
    public OutboundWebIdentityFederation getOutboundWebIdentityFederationInfo() {
        synchronized (outboundFederationLock) {
            return enabledOutboundFederation();
        }
    }

    /**
     * The federation state, or {@code FeatureDisabled} when the feature is off. AWS answers the
     * getter with the disable operation's own wording, so a getter reports that the feature cannot
     * be disabled twice. Matched rather than improved.
     */
    private OutboundWebIdentityFederation enabledOutboundFederation() {
        OutboundWebIdentityFederation state =
                outboundFederation.get(OUTBOUND_FEDERATION_KEY).orElse(null);
        if (state == null || !state.isEnabled()) {
            throw new AwsException("FeatureDisabled",
                    "Outbound identity federation is already disabled for your AWS account. You "
                            + "cannot disable the feature multiple times", 404);
        }
        return state;
    }

    /**
     * The account whose issuer URL has {@code issuerId} as its first host label, and that URL, for
     * a request that names an issuer rather than carrying an account: the discovery routes are
     * fetched by relying parties, which hold no AWS credential. The id is the UUID minted for the
     * account, so it names one account across all of them, as AWS's discovery endpoint "serves
     * discovery requests for any issuer UUID in the partition".
     *
     * <p>The issuer is found whether the feature is on or off. It outlives a disable (see
     * {@link OutboundWebIdentityFederation}), and so do the tokens already minted under it, which
     * a relying party still has to verify until they expire.
     *
     * <p>The routes asking are public, so an id that is not a UUID, the only form
     * {@link #mintIssuerIdentifier} produces, is answered without reading the store, and the read
     * itself takes no lock: it only reads, the store is safe to read concurrently, and an issuer
     * URL never changes once minted. The lock serializes enabling and disabling, which a public
     * request has no reason to wait behind.
     */
    public Optional<AccountAwareStorageBackend.AccountEntry<String>> findOutboundWebIdentityIssuer(
            String issuerId) {
        if (issuerId == null || !ISSUER_ID.matcher(issuerId).matches()) {
            return Optional.empty();
        }
        String hostPrefix = "https://" + issuerId + ".";
        if (outboundFederation instanceof AccountAwareStorageBackend<OutboundWebIdentityFederation> aware) {
            return aware.scanAllAccountEntries(OUTBOUND_FEDERATION_KEY::equals).stream()
                    .filter(entry -> entry.value().getIssuerIdentifier() != null
                            && entry.value().getIssuerIdentifier().startsWith(hostPrefix))
                    .findFirst()
                    .map(entry -> new AccountAwareStorageBackend.AccountEntry<>(
                            entry.accountId(), entry.key(), entry.value().getIssuerIdentifier()));
        }
        return outboundFederation.get(OUTBOUND_FEDERATION_KEY)
                .map(OutboundWebIdentityFederation::getIssuerIdentifier)
                .filter(issuer -> issuer != null && issuer.startsWith(hostPrefix))
                .map(issuer -> new AccountAwareStorageBackend.AccountEntry<>(
                        regionResolver.getDefaultAccountId(), OUTBOUND_FEDERATION_KEY, issuer));
    }

    /**
     * The issuer URL AWS mints for an account: a per-account host under
     * {@code tokens.sts.global.<dual-stack suffix>}, which the API Reference shows as
     * {@code https://<uuid>.tokens.sts.global.api.aws}. The suffix comes from the request's
     * partition rather than the literal, since {@code api.aws} is only the commercial one.
     *
     * <p>The UUID is the configured one for the default account, because a stack has to name the
     * issuer, and the key set route keyed by it, to a relying party before that party has seen a
     * token. Any other account still gets a UUID of its own: the discovery routes resolve an issuer
     * back to its account by that UUID alone (see {@link #findOutboundWebIdentityIssuer}), so two
     * accounts sharing one would have their tokens verified against the wrong account's keys.
     */
    private String mintIssuerIdentifier() {
        String suffix = AwsPartitions.find(regionResolver.getPartition())
                .map(AwsPartition::dualStackDnsSuffix)
                .orElseGet(() -> AwsRegions.dnsSuffixFor(regionResolver.getDefaultRegion()));
        String issuerId = configuredIssuerApplies()
                ? outboundFederationIssuerId
                : UUID.randomUUID().toString();
        return "https://" + issuerId + ".tokens.sts.global." + suffix;
    }

    /**
     * Whether this request's account is the one the configured issuer UUID is meant for: the setting
     * fixes the default account's issuer, since an account that is not the default one has to keep an
     * issuer of its own for the routes to resolve it back.
     */
    private boolean configuredIssuerApplies() {
        return outboundFederationIssuerId != null
                && regionResolver.getDefaultAccountId().equals(federationAccount());
    }

    /**
     * The account whose federation state this request reads: the store's own, which is the
     * request's account or, outside a request, the default one. A store that namespaces no accounts
     * holds a single account, which is read as the default one.
     */
    private String federationAccount() {
        return outboundFederation instanceof AccountAwareStorageBackend<?> aware
                ? aware.accountId()
                : regionResolver.getDefaultAccountId();
    }

    // Server certificates
    // =========================================================================

    /**
     * Stores an uploaded server certificate. The PEM material is really parsed and the key really
     * checked against the certificate, so a caller cannot store something unusable: AWS models
     * MalformedCertificate and KeyPairMismatch on this operation, and neither can be answered
     * without reading the material. {@code Expiration} is read off the certificate rather than
     * stored separately, so it cannot drift from what it describes.
     */
    public ServerCertificate uploadServerCertificate(String name, String path, String certificateBody,
                                                     String privateKeyPem, String certificateChain,
                                                     Map<String, String> tags) {
        validateIamResourceName(name, "ServerCertificateName");
        validateIamPath(path, "Path");
        // A required member a request leaves out is answered by the constraints read ahead of the operation; these
        // hold a caller inside the emulator to the same answer.
        if (certificateBody == null) {
            throw IamValidationErrors.notNull("certificateBody");
        }
        if (privateKeyPem == null) {
            throw IamValidationErrors.notNull("privateKey");
        }
        // Length before parsing: an over-long body is a request-shape error, and rejecting it here
        // keeps a multi-megabyte string from reaching the PEM reader at all.
        checkMaterialLength(certificateBody, "CertificateBody", MAX_CERTIFICATE_BODY_LENGTH);
        checkMaterialLength(privateKeyPem, "PrivateKey", MAX_PRIVATE_KEY_LENGTH);
        checkMaterialLength(certificateChain, "CertificateChain", MAX_CERTIFICATE_CHAIN_LENGTH);
        int tagLimit = IamRequestShapes.tagLimit("UploadServerCertificate");
        if (tags != null && tags.size() > tagLimit) {
            throw IamQuotaRefusals.exceeded("UploadServerCertificate", "TagsPerResource", tagLimit);
        }
        X509Certificate certificate = parseUploadedCertificate(certificateBody, "CertificateBody");
        if (certificateChain != null) {
            // An omitted chain is fine, an empty one is not: certificateChainType has a minimum
            // of 1, so a present-but-empty value breaks the request shape. Anything longer is
            // parsed, which is what makes a whitespace-only chain a malformed certificate rather
            // than silently storing no chain at all.
            if (certificateChain.isEmpty()) {
                throw SmithyValidationErrors.validationError(
                        "Value at 'CertificateChain' failed to satisfy "
                                + "constraint: Member must have length greater than or equal to 1");
            }
            parseUploadedChain(certificateChain);
        }
        PrivateKey privateKey;
        try {
            privateKey = Pem.parsePrivateKey(privateKeyPem);
        } catch (CertificateMaterialException e) {
            // The key itself is unreadable, which AWS reports as a malformed certificate too:
            // MalformedCertificate covers the uploaded material, not only the certificate body.
            throw new AwsException("MalformedCertificate",
                    "The private key is not a valid PEM private key.", 400);
        }
        boolean matches;
        try {
            matches = Pem.isPair(privateKey, certificate.getPublicKey());
        } catch (Exception e) {
            // A key and certificate of different algorithms cannot be compared by signing, which
            // is itself a mismatch rather than a server-side failure.
            LOG.debugv("Server certificate key pair could not be verified: {0}", e.getMessage());
            matches = false;
        }
        if (!matches) {
            throw new AwsException("KeyPairMismatch",
                    "The public key certificate and the private key do not match.", 400);
        }

        String normalizedPath = normalizePath(path);
        ServerCertificate stored = new ServerCertificate();
        stored.setServerCertificateName(name);
        stored.setServerCertificateId("ASCA" + randomId(16));
        stored.setPath(normalizedPath);
        stored.setArn(iamArn("server-certificate", normalizedPath, name));
        stored.setCertificateBody(certificateBody);
        stored.setPrivateKey(privateKeyPem);
        stored.setCertificateChain(certificateChain);
        stored.setExpiration(certificate.getNotAfter().toInstant());
        stored.setTags(tags);
        synchronized (serverCertificateLock) {
            if (containsNameIgnoreCase(serverCertificates, ServerCertificate::getServerCertificateName, name)) {
                throw new AwsException("EntityAlreadyExists",
                        "The Server Certificate with name " + name + " already exists.", 409);
            }
            // Counted under the same lock as the write, so concurrent uploads cannot both see
            // room for one more and together exceed the quota.
            if (serverCertificates.scan(k -> true).size() >= MAX_SERVER_CERTIFICATES) {
                throw IamQuotaRefusals.exceeded("UploadServerCertificate", "ServerCertificatesPerAccount",
                        MAX_SERVER_CERTIFICATES);
            }
            serverCertificates.put(name, stored);
        }
        LOG.infov("Uploaded IAM server certificate: {0}", name);
        return stored;
    }

    private void checkMaterialLength(String value, String paramName, int limit) {
        if (value != null && value.length() > limit) {
            throw SmithyValidationErrors.validationError(
                    "Value at '" + paramName
                            + "' failed to satisfy constraint: Member must have length less than "
                            + "or equal to " + limit);
        }
    }

    /**
     * Every certificate in an uploaded chain, not just the first. A PEM reader stops at the first
     * block, so checking the chain with one call would store a chain whose later certificates are
     * unreadable and only surface them when something tried to use it.
     */
    private void parseUploadedChain(String chainPem) {
        int blocks = 0;
        for (String block : chainPem.split("(?<=-----END CERTIFICATE-----)")) {
            if (block.isBlank()) {
                continue;
            }
            parseUploadedCertificate(block, "CertificateChain");
            blocks++;
        }
        if (blocks == 0) {
            throw new AwsException("MalformedCertificate",
                    "CertificateChain is not a valid PEM certificate.", 400);
        }
    }

    /** Parses uploaded PEM, reporting AWS's MalformedCertificate rather than a parse exception. */
    private X509Certificate parseUploadedCertificate(String pem, String paramName) {
        try {
            return Pem.parseCertificate(pem);
        } catch (CertificateMaterialException e) {
            LOG.debugv("Rejected unparseable {0}: {1}", paramName, e.getMessage());
            throw new AwsException("MalformedCertificate",
                    paramName + " is not a valid PEM certificate.", 400);
        }
    }

    /** The certificate, when one is stored under that name, for callers that must not throw. */
    public Optional<ServerCertificate> findServerCertificate(String name) {
        return name == null ? Optional.empty() : serverCertificates.get(name);
    }

    public ServerCertificate getServerCertificate(String name) {
        validateIamResourceName(name, "ServerCertificateName");
        return serverCertificates.get(name)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The Server Certificate with name " + name + " cannot be found.", 404));
    }

    public List<ServerCertificate> listServerCertificates(String pathPrefix) {
        String prefix = pathPrefix != null && !pathPrefix.isEmpty() ? pathPrefix : "/";
        return serverCertificates.scan(k -> true).stream()
                .filter(c -> c.getPath().startsWith(prefix))
                .sorted(Comparator.comparing(ServerCertificate::getServerCertificateName))
                .toList();
    }

    /**
     * Renames or moves a server certificate. The stored material is untouched, so the certificate
     * keeps its id and expiry; only the name, path and the ARN built from them change.
     */
    public ServerCertificate updateServerCertificate(String name, String newName, String newPath) {
        validateIamResourceName(name, "ServerCertificateName");
        if (newName != null) {
            validateIamResourceName(newName, "NewServerCertificateName");
        }
        validateIamPath(newPath, "NewPath");
        synchronized (serverCertificateLock) {
            ServerCertificate existing = getServerCertificate(name);
            String targetName = newName != null ? newName : name;
            // Excluded by id, not by name: a rename that only changes case would otherwise match
            // the certificate against itself, the same reason updateUser compares user ids here.
            boolean taken = resourcesInCurrentAccount(serverCertificates)
                    .filter(other -> !other.getServerCertificateId().equals(existing.getServerCertificateId()))
                    .anyMatch(other -> other.getServerCertificateName().equalsIgnoreCase(targetName));
            if (taken) {
                throw new AwsException("EntityAlreadyExists",
                        "The Server Certificate with name " + targetName + " already exists.", 409);
            }
            if (newPath != null) {
                existing.setPath(normalizePath(newPath));
            }
            existing.setServerCertificateName(targetName);
            String previousArn = existing.getArn();
            existing.setArn(iamArnBeside(previousArn, "server-certificate",
                    existing.getPath(), targetName));
            if (!previousArn.equals(existing.getArn()) && !existing.getFormerArns().contains(previousArn)) {
                existing.getFormerArns().add(previousArn);
            }
            if (!targetName.equals(name)) {
                serverCertificates.delete(name);
            }
            serverCertificates.put(targetName, existing);
            return existing;
        }
    }

    /** The certificate carrying that ServerCertificateId, for callers that reference it by id. */
    public Optional<ServerCertificate> findServerCertificateById(String serverCertificateId) {
        if (serverCertificateId == null) {
            return Optional.empty();
        }
        return serverCertificates.scan(k -> true).stream()
                .filter(c -> serverCertificateId.equals(c.getServerCertificateId()))
                .findFirst();
    }

    public void deleteServerCertificate(String name) {
        deleteServerCertificate(name, List.of());
    }

    /**
     * Runs an action that checks a server certificate and then records a reference to it, holding
     * the lock {@link #deleteServerCertificate} takes so the certificate cannot be deleted in
     * between. Without it the check and the write straddle the delete: the delete sees no
     * reference because the referring resource is not saved yet, removes the certificate, and the
     * resource is then saved pointing at something that is gone.
     *
     * <p>Safe to call from inside a provider's own monitor, because the ordering only ever runs
     * one way. {@code deleteServerCertificate} holds this lock while calling
     * {@link ServerCertificateReferenceProvider#serverCertificateReferences()} on each provider,
     * and those are plain reads over the provider's own store that take no provider monitor, so
     * IAM never waits on a provider while a provider waits on IAM.
     */
    public <T> T supplyWithServerCertificatesHeld(Supplier<T> action) {
        synchronized (serverCertificateLock) {
            return action.get();
        }
    }

    /** {@link #supplyWithServerCertificatesHeld} for an action with no result. */
    public void runWithServerCertificatesHeld(Runnable action) {
        synchronized (serverCertificateLock) {
            action.run();
        }
    }

    /**
     * Deletes a server certificate unless one of the providers reports it in use, in which case
     * AWS answers {@code DeleteConflict} and the certificate stays.
     */
    public void deleteServerCertificate(String name, Collection<ServerCertificateReferenceProvider> providers) {
        validateIamResourceName(name, "ServerCertificateName");
        synchronized (serverCertificateLock) {
            ServerCertificate certificate = getServerCertificate(name);
            Set<String> arnsCarriedByOthers = new HashSet<>();
            for (ServerCertificate other : serverCertificates.scan(k -> true)) {
                if (!other.getServerCertificateId().equals(certificate.getServerCertificateId())) {
                    arnsCarriedByOthers.add(other.getArn());
                }
            }
            for (ServerCertificateReferenceProvider provider : providers) {
                for (ServerCertificateReferenceProvider.Reference reference : provider.serverCertificateReferences()) {
                    String referenced = reference.certificate();
                    if (certificate.getArn().equals(referenced)
                            || certificate.getServerCertificateId().equals(referenced)
                            || (certificate.getFormerArns().contains(referenced)
                                    && !arnsCarriedByOthers.contains(referenced))) {
                        throw new AwsException("DeleteConflict",
                                "Cannot delete entity, must remove referencing " + reference.referrer()
                                        + " first.", 409);
                    }
                }
            }
            serverCertificates.delete(name);
        }
        LOG.infov("Deleted IAM server certificate: {0}", name);
    }

    public void tagServerCertificate(String name, Map<String, String> newTags) {
        validateIamResourceName(name, "ServerCertificateName");
        synchronized (serverCertificateLock) {
            ServerCertificate certificate = getServerCertificate(name);
            certificate.setTags(mergeTagsWithinQuota(certificate.getTags(), newTags,
                    "TagServerCertificate", false));
            serverCertificates.put(certificate.getServerCertificateName(), certificate);
        }
    }

    public void untagServerCertificate(String name, List<String> tagKeys) {
        validateIamResourceName(name, "ServerCertificateName");
        synchronized (serverCertificateLock) {
            ServerCertificate certificate = getServerCertificate(name);
            Map<String, String> remaining = new LinkedHashMap<>(certificate.getTags());
            if (tagKeys != null) {
                tagKeys.forEach(remaining::remove);
            }
            certificate.setTags(remaining);
            serverCertificates.put(certificate.getServerCertificateName(), certificate);
        }
    }

    public Map<String, String> listServerCertificateTags(String name) {
        return getServerCertificate(name).getTags();
    }

    // Signing certificates
    // =========================================================================

    /**
     * Stores an uploaded X.509 signing certificate against a user. The body is really parsed, so a
     * caller cannot store something unusable: the model defines MalformedCertificate on this
     * operation and it cannot be answered without reading the material.
     *
     * <p>Unlike a server certificate there is no private key and no name. The generated
     * {@code CertificateId} is the handle, and its status starts as {@code Active}.
     */
    public SigningCertificate uploadSigningCertificate(String userName, String certificateBody) {
        if (certificateBody == null) {
            throw IamValidationErrors.notNull("certificateBody");
        }
        checkMaterialLength(certificateBody, "CertificateBody", MAX_SIGNING_CERTIFICATE_BODY_LENGTH);
        X509Certificate parsed = parseUploadedCertificate(certificateBody, "CertificateBody");
        synchronized (signingCertificateLock) {
            // Confirmed under the lock, not before it: DeleteUser checks for certificates holding
            // the same lock, so the two cannot interleave into a certificate owned by a user that
            // no longer exists.
            getUser(userName);
            // Counted inside the lock with the write, so two concurrent uploads cannot both see
            // room for one more.
            if (userSigningCertificates(userName).size() >= MAX_SIGNING_CERTIFICATES_PER_USER) {
                throw IamQuotaRefusals.exceeded("UploadSigningCertificate", "SigningCertificatesPerUser",
                        MAX_SIGNING_CERTIFICATES_PER_USER);
            }
            // The model's DuplicateCertificate is account-wide, not per user: "the same
            // certificate is associated with an IAM user in the account".
            if (storedSigningCertificateMatching(parsed)) {
                throw new AwsException("DuplicateCertificate",
                        "The same certificate is associated with an IAM user in the account.", 409);
            }
            SigningCertificate stored = new SigningCertificate();
            stored.setUserName(userName);
            stored.setCertificateId(randomId(SIGNING_CERTIFICATE_ID_LENGTH));
            stored.setCertificateBody(certificateBody);
            stored.setStatus(CREDENTIAL_STATUS_ACTIVE);
            stored.setUploadDate(Instant.now());
            signingCertificates.put(stored.getCertificateId(), stored);
            LOG.infov("Uploaded signing certificate {0} for user {1}",
                    stored.getCertificateId(), userName);
            return stored;
        }
    }

    public List<SigningCertificate> listSigningCertificates(String userName) {
        getUser(userName); // validates existence
        return userSigningCertificates(userName);
    }

    public void updateSigningCertificate(String userName, String certificateId, String status) {
        synchronized (signingCertificateLock) {
            SigningCertificate certificate = userSigningCertificate(userName, certificateId);
            certificate.setStatus(status);
            signingCertificates.put(certificate.getCertificateId(), certificate);
        }
    }

    public void deleteSigningCertificate(String userName, String certificateId) {
        synchronized (signingCertificateLock) {
            SigningCertificate certificate = userSigningCertificate(userName, certificateId);
            signingCertificates.delete(certificate.getCertificateId());
        }
    }

    /**
     * The user's certificate of that id. A certificate belonging to another user is reported as
     * missing rather than as a permission problem, the way an access key of another user is.
     */
    private SigningCertificate userSigningCertificate(String userName, String certificateId) {
        getUser(userName); // validates existence
        SigningCertificate certificate = signingCertificates.get(certificateId)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The Signing Certificate with id " + certificateId
                                + " cannot be found.", 404));
        if (!userName.equals(certificate.getUserName())) {
            throw new AwsException("NoSuchEntity",
                    "The Signing Certificate with id " + certificateId
                            + " cannot be found.", 404);
        }
        return certificate;
    }

    private List<SigningCertificate> userSigningCertificates(String userName) {
        return signingCertificates.scan(key -> true).stream()
                .filter(certificate -> userName.equals(certificate.getUserName()))
                .sorted(Comparator.comparing(SigningCertificate::getCertificateId))
                .toList();
    }

    /**
     * Whether an equivalent certificate is already stored in this account, compared on the encoded
     * form rather than the PEM text so that the same certificate re-wrapped or re-indented still
     * counts as the same one.
     */
    private boolean storedSigningCertificateMatching(X509Certificate candidate) {
        byte[] encoded;
        try {
            encoded = candidate.getEncoded();
        } catch (CertificateEncodingException e) {
            // A certificate that just parsed should always re-encode. Treating it as unique is the
            // safe direction: it refuses nothing the model accepts.
            LOG.debugv("Could not re-encode an uploaded signing certificate: {0}", e.getMessage());
            return false;
        }
        return signingCertificates.scan(key -> true).stream().anyMatch(stored -> {
            try {
                return Arrays.equals(encoded,
                        Pem.parseCertificate(stored.getCertificateBody()).getEncoded());
            } catch (CertificateMaterialException | CertificateEncodingException e) {
                LOG.debugv("Skipping unreadable stored signing certificate {0}: {1}",
                        stored.getCertificateId(), e.getMessage());
                return false;
            }
        });
    }

    // SSH public keys
    // =========================================================================

    /**
     * Stores an SSH public key against a user. AWS accepts the body in {@code ssh-rsa} form or as
     * PEM, so both are read, and the body is kept exactly as it arrived: a caller that uploaded
     * PEM gets that PEM back rather than a re-encoding of it.
     *
     * <p>The encoding is distinguished from the material, because the model separates them:
     * something that is neither form is {@code UnrecognizedPublicKeyEncoding}, while something in
     * a recognised form that will not parse, or a key under the minimum length, is
     * {@code InvalidPublicKey}. Each answers the message AWS's evaluation suite records for it, as
     * {@link IamRecordedRefusals} reads it.
     */
    public SshPublicKey uploadSshPublicKey(String userName, String body) {
        if (body == null) {
            throw IamValidationErrors.notNull("sSHPublicKeyBody");
        }
        checkMaterialLength(body, "SSHPublicKeyBody", MAX_SSH_PUBLIC_KEY_BODY_LENGTH);
        RSAPublicKey key = readSshPublicKey(body);
        if (key.getModulus().bitLength() < MIN_SSH_PUBLIC_KEY_BITS) {
            throw IamRecordedRefusals.refusal("UploadSSHPublicKey", "InvalidPublicKey");
        }
        String fingerprint = SshPublicKeys.openSshFingerprint(SshPublicKeys.openSshBlob(key));
        synchronized (sshPublicKeyLock) {
            // Confirmed under the lock, not before it: DeleteUser checks for keys holding the same
            // lock, so the two cannot interleave into a key owned by a user that no longer exists.
            getUser(userName);
            List<SshPublicKey> existing = userSshPublicKeys(userName);
            if (existing.size() >= MAX_SSH_PUBLIC_KEYS_PER_USER) {
                throw IamQuotaRefusals.exceeded("UploadSSHPublicKey", "SSHPublicKeysPerUser",
                        MAX_SSH_PUBLIC_KEYS_PER_USER);
            }
            // DuplicateSSHPublicKey is per user, not account-wide: "already associated with the
            // specified IAM user". Compared on the fingerprint, so the same key in the other
            // encoding is still the same key.
            if (existing.stream().anyMatch(k -> fingerprint.equals(k.getFingerprint()))) {
                // 400, not 409. DuplicateCertificate next door is 409, but the model gives
                // DuplicateSSHPublicKey a 400, so the neighbouring pattern is the wrong guide.
                throw new AwsException("DuplicateSSHPublicKey",
                        "The SSH public key is already associated with the specified IAM user.",
                        400);
            }
            SshPublicKey stored = new SshPublicKey();
            stored.setUserName(userName);
            stored.setSshPublicKeyId("APKA" + randomId(SSH_PUBLIC_KEY_ID_SUFFIX_LENGTH));
            stored.setFingerprint(fingerprint);
            stored.setSshPublicKeyBody(body);
            stored.setStatus(CREDENTIAL_STATUS_ACTIVE);
            stored.setUploadDate(Instant.now());
            sshPublicKeys.put(stored.getSshPublicKeyId(), stored);
            LOG.infov("Uploaded SSH public key {0} for user {1}",
                    stored.getSshPublicKeyId(), userName);
            return stored;
        }
    }

    /**
     * The key in the requested encoding. {@code Encoding} is required and is one of SSH or PEM, so
     * a stored PEM key asked for as SSH is converted, and the other way round.
     */
    public SshPublicKey getSshPublicKey(String userName, String keyId, String encoding) {
        IamRequestShapes.checkMember("GetSSHPublicKey", "Encoding", encoding);
        synchronized (sshPublicKeyLock) {
            SshPublicKey stored = userSshPublicKey(userName, keyId);
            String body = stored.getSshPublicKeyBody();
            boolean storedAsPem = SshPublicKeys.looksLikePem(body);
            boolean wantPem = "PEM".equals(encoding);
            // Returned unchanged when the encoding already matches, so a body is only ever
            // rewritten to answer a request for the other form. Re-encoding it anyway would drop
            // an OpenSSH line's trailing comment and re-wrap a caller's PEM.
            String wanted = storedAsPem == wantPem
                    ? body
                    : convertSshPublicKey(body, wantPem);
            // A copy, so re-encoding for one reader never rewrites what is stored.
            SshPublicKey view = new SshPublicKey();
            view.setUserName(stored.getUserName());
            view.setSshPublicKeyId(stored.getSshPublicKeyId());
            view.setFingerprint(stored.getFingerprint());
            view.setSshPublicKeyBody(wanted);
            view.setStatus(stored.getStatus());
            view.setUploadDate(stored.getUploadDate());
            return view;
        }
    }

    public List<SshPublicKey> listSshPublicKeys(String userName) {
        getUser(userName); // validates existence
        return userSshPublicKeys(userName);
    }

    public void updateSshPublicKey(String userName, String keyId, String status) {
        synchronized (sshPublicKeyLock) {
            SshPublicKey stored = userSshPublicKey(userName, keyId);
            stored.setStatus(status);
            sshPublicKeys.put(stored.getSshPublicKeyId(), stored);
        }
    }

    public void deleteSshPublicKey(String userName, String keyId) {
        synchronized (sshPublicKeyLock) {
            SshPublicKey stored = userSshPublicKey(userName, keyId);
            sshPublicKeys.delete(stored.getSshPublicKeyId());
        }
    }

    /** The key re-encoded into the other accepted form. */
    private String convertSshPublicKey(String body, boolean toPem) {
        RSAPublicKey key = readSshPublicKey(body);
        return toPem ? SshPublicKeys.toPem(key) : SshPublicKeys.toOpenSsh(key);
    }

    /**
     * Reads either accepted encoding. The distinction the model draws is between an encoding it
     * does not recognise and material in a recognised encoding that will not parse.
     */
    private RSAPublicKey readSshPublicKey(String body) {
        boolean pem = SshPublicKeys.looksLikePem(body);
        // An OpenSSH line is recognised by its key-type token, not by whether something in it
        // base64-decodes: splitting on whitespace and trying the second field would call any two
        // words an OpenSSH key, because a short word is often valid base64.
        boolean openSsh = !pem && !SshPublicKeys.opensAsPem(body)
                && body.stripLeading().startsWith("ssh-");
        if (!pem && !openSsh) {
            throw IamRecordedRefusals.refusal("UploadSSHPublicKey", "UnrecognizedPublicKeyEncoding");
        }
        try {
            if (pem) {
                return SshPublicKeys.fromPem(body);
            }
            byte[] blob = SshPublicKeys.decodeBlob(body);
            // The line's label has to agree with the type inside the blob, and rsaKeyOf only
            // checks the blob. Without this, a line labelled ssh-ed25519 wrapped around a genuine
            // ssh-rsa blob is accepted and stored under that label, and because the uploaded body
            // is preserved, GetSSHPublicKey then hands the wrong label back to every reader.
            String label = body.stripLeading().split("\\s+")[0];
            String blobType = SshPublicKeys.keyType(blob);
            if (!label.equals(blobType)) {
                throw new SshPublicKeyException(
                        "the line is labelled " + label + " but the blob declares " + blobType);
            }
            // A key type other than ssh-rsa reaches rsaKeyOf and fails there: the encoding was
            // recognised, so what is wrong is the key, which is the error the model separates.
            return SshPublicKeys.rsaKeyOf(blob);
        } catch (SshPublicKeyException | NumberFormatException e) {
            LOG.debugv("Rejected an unreadable SSH public key: {0}", e.getMessage());
            throw IamRecordedRefusals.refusal("UploadSSHPublicKey", "InvalidPublicKey");
        }
    }

    /** A key of that id belonging to that user, reported as missing when it belongs to another. */
    private SshPublicKey userSshPublicKey(String userName, String keyId) {
        getUser(userName); // validates existence
        SshPublicKey stored = sshPublicKeys.get(keyId)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The SSH Public Key with id " + keyId + " cannot be found.", 404));
        if (!userName.equals(stored.getUserName())) {
            throw new AwsException("NoSuchEntity",
                    "The SSH Public Key with id " + keyId + " cannot be found.", 404);
        }
        return stored;
    }

    private List<SshPublicKey> userSshPublicKeys(String userName) {
        return sshPublicKeys.scan(key -> true).stream()
                .filter(k -> userName.equals(k.getUserName()))
                .sorted(Comparator.comparing(SshPublicKey::getSshPublicKeyId))
                .toList();
    }

    /** The user an SSH public key of that id belongs to, when one is stored, for callers that must not throw. */
    public Optional<String> findSshPublicKeyOwner(String keyId) {
        return keyId == null ? Optional.empty() : sshPublicKeys.get(keyId).map(SshPublicKey::getUserName);
    }

    /** The user a service-specific credential of that id belongs to, when one is stored, without throwing. */
    public Optional<String> findServiceSpecificCredentialOwner(String credentialId) {
        return credentialId == null ? Optional.empty()
                : serviceCredentials.get(credentialId).map(ServiceSpecificCredential::getUserName);
    }

    /**
     * The ARN of the service-linked role a deletion task of that id deleted, in the request's partition and account:
     * the role's path and name as the id {@link #deleteServiceLinkedRole} minted holds them
     * ({@code task/aws-service-role/<service-principal-name>/<role-name>/<task-uuid>}); empty when no such task is
     * held.
     */
    public Optional<String> findServiceLinkedRoleDeletionArn(String deletionTaskId) {
        if (deletionTaskId == null || serviceLinkedRoleDeletions.get(deletionTaskId).isEmpty()) {
            return Optional.empty();
        }
        String pathAndName = deletionTaskId.substring("task".length(), deletionTaskId.lastIndexOf('/'));
        return Optional.of(regionResolver.buildGlobalArn("iam", "role" + pathAndName));
    }

    // Service-specific credentials
    // =========================================================================

    /**
     * Creates a credential scoped to one service. The shape depends on the service: a long-term
     * API key service gets an alias and a secret, everything else a user name and a password.
     *
     * <p>The secret half is returned here and by the reset, and nowhere else: there is no get
     * operation, and the list is defined without it.
     *
     * <p>A request wrong in both halves is answered for the user: recordings validated against AWS
     * answer a user that does not exist beside a service that is not supported with the user, so
     * the user is confirmed before the service name is read. What the bounds of
     * {@code CredentialAgeDays} say is settled ahead of either, by the constraints every request
     * is held to; what is left here is whether the service this is takes the member at all, which
     * cannot be asked before the service is known.
     */
    public ServiceSpecificCredential createServiceSpecificCredential(
            String userName, String requestedServiceName, Integer credentialAgeDays) {
        synchronized (serviceCredentialLock) {
            // Confirmed under the lock, as the other per-user credentials are: DeleteUser checks
            // for these holding the same lock.
            getUser(userName);
            String serviceName = supportedServiceName(requestedServiceName);
            boolean longTermKey = LONG_TERM_API_KEY_SERVICES.contains(serviceName);
            if (credentialAgeDays != null) {
                if (!longTermKey) {
                    throw new AwsException("ValidationError",
                            "CredentialAgeDays is only valid for services that support long-term "
                                    + "API keys.", 400);
                }
                if (credentialAgeDays < MIN_CREDENTIAL_AGE_DAYS
                        || credentialAgeDays > MAX_CREDENTIAL_AGE_DAYS) {
                    throw IamValidationErrors.validationError("credentialAgeDays",
                            String.valueOf(credentialAgeDays), "Member must be between "
                                    + MIN_CREDENTIAL_AGE_DAYS + " and " + MAX_CREDENTIAL_AGE_DAYS);
                }
            }
            // One scan serves both checks: the quota counts this user's credentials for this
            // service, the name search needs every name in the account, and no write can land
            // between them while this holds the lock.
            List<ServiceSpecificCredential> all = serviceCredentials.scan(key -> true);
            List<ServiceSpecificCredential> existing = all.stream()
                    .filter(c -> userName.equals(c.getUserName()))
                    .filter(c -> serviceName.equals(c.getServiceName()))
                    .toList();
            if (existing.size() >= MAX_SERVICE_CREDENTIALS_PER_SERVICE) {
                throw IamQuotaRefusals.exceeded("CreateServiceSpecificCredential", SERVICE_CREDENTIALS_QUOTA);
            }
            ServiceSpecificCredential credential = new ServiceSpecificCredential();
            credential.setUserName(userName);
            credential.setServiceName(serviceName);
            credential.setServiceSpecificCredentialId(
                    SERVICE_CREDENTIAL_ID_PREFIX + randomId(SERVICE_CREDENTIAL_ID_SUFFIX_LENGTH));
            credential.setStatus(CREDENTIAL_STATUS_ACTIVE);
            credential.setCreateDate(clock.instant());
            int version = freeCredentialVersion(
                    all, userName, longTermKey, credential.getCreateDate());
            if (longTermKey) {
                credential.setServiceCredentialAlias(
                        credentialAliasFor(userName, version, credential.getCreateDate()));
                credential.setServiceCredentialSecret(randomSecret(40));
                if (credentialAgeDays != null) {
                    credential.setExpirationDate(
                            credential.getCreateDate().plus(Duration.ofDays(credentialAgeDays)));
                }
            } else {
                credential.setServiceUserName(serviceUserNameFor(userName, version));
                credential.setServicePassword(randomSecret(40));
            }
            serviceCredentials.put(credential.getServiceSpecificCredentialId(), credential);
            LOG.infov("Created a {0} service-specific credential for user {1}",
                    serviceName, userName);
            return credential;
        }
    }

    /**
     * The service as the allowlist holds it, or {@code NoSuchEntity}. A legacy per-partition form
     * folds to the universal one first, so a China-partition caller naming
     * {@code bedrock.amazonaws.com.cn} is not refused for a service that is supported; a bare
     * {@code codecommit} still is, because AWS documents these values with their exact formatting.
     */
    private String supportedServiceName(String requestedServiceName) {
        String canonical = ServicePrincipals.canonical(requestedServiceName);
        if (canonical == null || !SERVICE_CREDENTIAL_SERVICES.contains(canonical)) {
            // The name as asked for, not the canonical form: AWS echoes what the caller sent.
            throw new AwsException("NoSuchEntity",
                    "No such service " + requestedServiceName
                            + " is supported for Service Specific Credentials", 404);
        }
        return canonical;
    }

    /**
     * The lowest version whose name is not already in use anywhere in the account, which is what
     * keeps two live credentials from sharing the name or alias the caller authenticates with.
     *
     * <p>The comparison has to span the whole store rather than the user's credentials for this
     * service, because three different routes reach the same name otherwise. Taking a count
     * collides as soon as one is deleted out of order: holding only {@code anika+1}, a count of one
     * mints {@code anika+1} again. Scoping to one service lets two services collide, since an alias
     * carries no service and two created on the same day would both be {@code anika+v1-<date>}.
     * Scoping to one user lets a rename collide, because a credential keeps the name it was minted
     * with, so a new user taking the freed IAM name would mint it a second time.
     *
     * <p>Bounded by the names in use, so one of the first {@code taken + 1} candidates is always
     * free. The caller passes the account's credentials rather than this reading them itself,
     * because the quota check needs the same snapshot and one scan under the lock serves both.
     */
    private int freeCredentialVersion(List<ServiceSpecificCredential> accountCredentials,
                                      String userName,
                                      boolean longTermKey,
                                      Instant createDate) {
        Set<String> taken = accountCredentials.stream()
                .map(longTermKey
                        ? ServiceSpecificCredential::getServiceCredentialAlias
                        : ServiceSpecificCredential::getServiceUserName)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        for (int version = 0; version <= taken.size(); version++) {
            String candidate = longTermKey
                    ? credentialAliasFor(userName, version, createDate)
                    : serviceUserNameFor(userName, version);
            if (!taken.contains(candidate)) {
                return version;
            }
        }
        throw new IllegalStateException("no free service-credential version for " + userName);
    }

    /**
     * The service user name AWS derives for a credential: the IAM user name, the account, and a
     * {@code +n} before the account for the second one, which is how two credentials for the same
     * service tell themselves apart. The API Reference's examples show {@code anika-at-<account>}
     * and {@code anika+1-at-<account>}.
     */
    private String serviceUserNameFor(String userName, int version) {
        String suffix = version == 0 ? "" : "+" + version;
        return userName + suffix + "-at-" + regionResolver.getAccountId();
    }

    /**
     * The public half of a long-term API key, which the API Reference describes as including "the
     * IAM user name and a suffix containing version and creation information". The exact format
     * AWS produces is not published, so this is ours: the user name, the version that tells two
     * credentials for one service apart, and the creation date.
     */
    private String credentialAliasFor(String userName, int version, Instant createDate) {
        return userName + "+v" + (version + 1) + "-"
                + CREDENTIAL_ALIAS_DATE.format(createDate);
    }

    /**
     * The status to report for a credential: {@code Expired} once its {@code ExpirationDate} has
     * passed, and the stored status otherwise.
     *
     * <p>Derived on read rather than written back, so the status a caller set is never overwritten
     * and an {@code UpdateServiceSpecificCredential} to {@code Active} cannot make an expired key
     * look usable. Expiry wins over {@code Inactive} too: a key past its expiry is finished either
     * way, and {@code Expired} is the more specific answer.
     *
     * <p>AWS does not document this transition. {@code Expired} is in {@code statusType}, but that
     * enum is shared with access keys, SSH public keys and signing certificates, most of which
     * have no expiry, and the API Reference's prose describes only the other two values. Reporting
     * an expired key as {@code Active} is the worse of the two guesses: it tells a caller a key
     * works when the same response carries the date saying it does not.
     */
    public String reportedStatus(ServiceSpecificCredential credential) {
        Instant expiry = credential.getExpirationDate();
        if (expiry != null && !expiry.isAfter(clock.instant())) {
            return CREDENTIAL_STATUS_EXPIRED;
        }
        return credential.getStatus();
    }

    /** Every credential of a user, or of every user when the caller asked for all of them. */
    public List<ServiceSpecificCredential> listServiceSpecificCredentials(
            String userName, String requestedServiceName, boolean allUsers) {
        // The user before the service name, as on the create: a request wrong in both halves is
        // answered for the user. Under AllUsers there is no user to look up, and the filter is
        // then the only thing the request can be wrong about.
        List<ServiceSpecificCredential> found;
        if (allUsers) {
            found = serviceCredentials.scan(key -> true);
        } else {
            getUser(userName); // validates existence
            found = userServiceCredentials(userName);
        }
        String serviceName = requestedServiceName == null
                ? null : supportedServiceName(requestedServiceName);
        return found.stream()
                .filter(c -> serviceName == null || serviceName.equals(c.getServiceName()))
                .sorted(Comparator.comparing(
                        ServiceSpecificCredential::getServiceSpecificCredentialId))
                .toList();
    }

    public void updateServiceSpecificCredential(String userName, String credentialId,
                                                String status) {
        requireCredentialIdFormat(credentialId);
        synchronized (serviceCredentialLock) {
            ServiceSpecificCredential credential = userServiceCredential(userName, credentialId);
            credential.setStatus(status);
            serviceCredentials.put(credential.getServiceSpecificCredentialId(), credential);
        }
    }

    /**
     * Replaces the secret half and returns the new one. The credential keeps its id, its service
     * and its service user name or alias: only what authenticates with it changes.
     */
    public ServiceSpecificCredential resetServiceSpecificCredential(String userName,
                                                                    String credentialId) {
        requireCredentialIdFormat(credentialId);
        synchronized (serviceCredentialLock) {
            ServiceSpecificCredential credential = userServiceCredential(userName, credentialId);
            if (LONG_TERM_API_KEY_SERVICES.contains(credential.getServiceName())) {
                credential.setServiceCredentialSecret(randomSecret(40));
            } else {
                credential.setServicePassword(randomSecret(40));
            }
            serviceCredentials.put(credential.getServiceSpecificCredentialId(), credential);
            return credential;
        }
    }

    public void deleteServiceSpecificCredential(String userName, String credentialId) {
        requireCredentialIdFormat(credentialId);
        synchronized (serviceCredentialLock) {
            ServiceSpecificCredential credential = userServiceCredential(userName, credentialId);
            serviceCredentials.delete(credential.getServiceSpecificCredentialId());
        }
    }

    /**
     * The id has to satisfy the model before anything looks for it: AWS answers a malformed one
     * with a {@code ValidationError} naming the constraint it broke, and only a well-formed id
     * that matches nothing gets {@code NoSuchEntity}. Different mistakes, different answers.
     *
     * <p>The API Reference publishes a length of 20 to 128 as well as the pattern, so both are
     * checked, and both are reported when both are broken, in the order it prints them.
     *
     * <p>Each message names the one bound the value broke, rather than both at once: every
     * recorded IAM length violation reads that way, "Member must have length less than or equal to
     * 64" for a user name over 64 and "Member must have length greater than or equal to 20" for an
     * ARN under 20, and a short id told about a 128-character ceiling it is nowhere near would be
     * reporting a constraint it did not break. The pattern message is the one recorded against
     * AWS.
     */
    private void requireCredentialIdFormat(String credentialId) {
        String id = credentialId == null ? "" : credentialId;
        List<String> violations = new ArrayList<>();
        if (id.length() < SERVICE_CREDENTIAL_ID_MIN_LENGTH) {
            violations.add("Member must have length greater than or equal to "
                    + SERVICE_CREDENTIAL_ID_MIN_LENGTH);
        } else if (id.length() > SERVICE_CREDENTIAL_ID_MAX_LENGTH) {
            violations.add("Member must have length less than or equal to "
                    + SERVICE_CREDENTIAL_ID_MAX_LENGTH);
        }
        if (!SERVICE_CREDENTIAL_ID_PATTERN.matcher(id).matches()) {
            violations.add("Member must satisfy regular expression pattern: [\\w]+");
        }
        if (violations.isEmpty()) {
            return;
        }
        throw SmithyValidationErrors.validationError(violations.stream()
                .map(violation -> "Value at 'serviceSpecificCredentialId' failed to satisfy constraint: " + violation)
                .toList());
    }

    /** AWS's wording for an id that matches the pattern and no credential. */
    private AwsException noSuchCredential(String credentialId) {
        return new AwsException("NoSuchEntity",
                "No such credential " + credentialId + " exists", 404);
    }

    /** A credential of that id belonging to that user, reported missing when it belongs elsewhere. */
    private ServiceSpecificCredential userServiceCredential(String userName, String credentialId) {
        getUser(userName); // validates existence
        ServiceSpecificCredential credential = serviceCredentials.get(credentialId)
                .orElseThrow(() -> noSuchCredential(credentialId));
        if (!userName.equals(credential.getUserName())) {
            throw noSuchCredential(credentialId);
        }
        return credential;
    }

    private List<ServiceSpecificCredential> userServiceCredentials(String userName) {
        return serviceCredentials.scan(key -> true).stream()
                .filter(c -> userName.equals(c.getUserName()))
                .sorted(Comparator.comparing(
                        ServiceSpecificCredential::getServiceSpecificCredentialId))
                .toList();
    }

    // Virtual MFA devices
    // =========================================================================

    /**
     * Creates an unassigned virtual MFA device. The seed is real randomness, not a placeholder:
     * AWS hands it out as {@code Base32StringSeed} precisely so an authenticator app can be
     * programmed from it, and {@link #enableMfaDevice} then verifies codes actually derived from
     * it. A caller that seeds a TOTP app from a Floci device gets working codes.
     */
    public VirtualMfaDevice createVirtualMfaDevice(String name, String path, Map<String, String> tags) {
        validateIamPath(path, "Path");
        String normalizedPath = normalizePath(path);
        // The serial number is the ARN, and the ARN embeds the path, so two devices of the same
        // name under different paths are genuinely different devices, as AWS says: "Use with
        // path to uniquely identify a virtual MFA device."
        String serialNumber = iamArn("mfa", normalizedPath, name);
        // AWS's own model leaves a gap here: virtualMFADeviceName has no maximum length, but the
        // serial number it mints is a serialNumberType, capped at 256. A long-but-valid name would
        // therefore produce a device whose serial every other MFA operation rejects, so it could
        // never be enabled, tagged or deleted. Floci refuses it at creation instead of handing back
        // an unusable device; the limit named is the serial's, since the name itself has none.
        if (serialNumber.length() > SERIAL_NUMBER_MAX_LENGTH) {
            throw new AwsException("ValidationError",
                    "VirtualMFADeviceName and Path together must produce a serial number of at most "
                            + SERIAL_NUMBER_MAX_LENGTH + " characters; " + serialNumber.length()
                            + " were produced.", 400);
        }
        // The tags' count is the request's own bound (botocore's tagListType), refused by the query handler before
        // the service.
        VirtualMfaDevice device = new VirtualMfaDevice();
        device.setSerialNumber(serialNumber);
        device.setDeviceName(name);
        device.setPath(normalizedPath);
        device.setBase32Seed(Totp.newSecret());
        device.setTags(tags);
        synchronized (mfaDeviceLock) {
            if (virtualMfaDevices.get(serialNumber).isPresent()) {
                throw new AwsException("EntityAlreadyExists",
                        "MFA device already exists.", 409);
            }
            virtualMfaDevices.put(serialNumber, device);
        }
        LOG.infov("Created virtual MFA device: {0}", serialNumber);
        return device;
    }

    /**
     * Every virtual MFA device in the account, filtered by assignment. {@code assignmentStatus}
     * may be {@code Assigned}, {@code Unassigned} or {@code Any}; null defaults to {@code Any}.
     */
    public List<VirtualMfaDevice> listVirtualMfaDevices(String assignmentStatus) {
        String status = assignmentStatus == null || assignmentStatus.isBlank() ? "Any" : assignmentStatus;
        if (!status.equals("Any") && !status.equals("Assigned") && !status.equals("Unassigned")) {
            throw IamValidationErrors.validationError("assignmentStatus", assignmentStatus,
                    "Member must satisfy enum value set: [Any, Unassigned, Assigned]");
        }
        return virtualMfaDevices.scan(k -> true).stream()
                .filter(d -> switch (status) {
                    case "Assigned" -> d.isAssigned();
                    case "Unassigned" -> !d.isAssigned();
                    default -> true;
                })
                .sorted(Comparator.comparing(VirtualMfaDevice::getSerialNumber))
                .toList();
    }

    /**
     * Deletes a virtual MFA device. AWS requires it to be deactivated first: "You must deactivate
     * a user's virtual MFA device before you can delete it", so a still-assigned device is the
     * documented DeleteConflict rather than a silent detach.
     */
    public void deleteVirtualMfaDevice(String serialNumber) {
        synchronized (mfaDeviceLock) {
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            if (device.isAssigned()) {
                throw new AwsException("DeleteConflict",
                        "MFA VirtualDevice in use. Must deactivate first.", 409);
            }
            virtualMfaDevices.delete(serialNumber);
        }
        LOG.infov("Deleted virtual MFA device: {0}", serialNumber);
    }

    /**
     * Assigns a device to a user, after checking the two codes really came from its seed. The
     * codes must be consecutive, which is what AWS asks for ("a subsequent authentication code"),
     * so a caller replaying one code twice is rejected the way a real device's user would be.
     */
    public void enableMfaDevice(String userName, String serialNumber, String code1, String code2) {
        validateIamResourceName(userName, "UserName");
        synchronized (mfaDeviceLock) {
            // The user's existence is confirmed under the same lock DeleteUser checks for devices
            // under. Checked outside it, a DeleteUser that saw no devices could remove the user
            // between that check and this write, leaving a device assigned to nobody, and one
            // that could never be freed, since deactivating it resolves the user first.
            getUser(userName);
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            if (device.isAssigned()) {
                throw new AwsException("EntityAlreadyExists",
                        "Device with serial number " + serialNumber + " is already assigned to user "
                                + device.getUserName() + ".", 409);
            }
            if (mfaDevicesForUser(userName).size() >= MAX_MFA_DEVICES_PER_USER) {
                throw IamQuotaRefusals.exceeded("EnableMFADevice", "MFADevicesPerUser", MAX_MFA_DEVICES_PER_USER);
            }
            // Codes are checked last, so a request that would be rejected for the device's state
            // does not depend on the caller having got the codes right.
            requireConsecutiveCodes(device, code1, code2, ENABLE_DRIFT_STEPS);
            device.setUserName(userName);
            device.setEnableDate(Instant.now());
            virtualMfaDevices.put(serialNumber, device);
        }
        LOG.infov("Enabled MFA device {0} for user {1}", serialNumber, userName);
    }

    /**
     * Detaches a device from its user, leaving the device itself in place. AWS "removes it from
     * association with the user name for which it was originally enabled", it does not delete it.
     * The seed survives, so the same authenticator entry keeps working if it is re-enabled.
     */
    public void deactivateMfaDevice(String userName, String serialNumber) {
        getUser(userName);
        synchronized (mfaDeviceLock) {
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            if (!userName.equals(device.getUserName())) {
                throw new AwsException("NoSuchEntity",
                        "Device with serial number " + serialNumber + " is not assigned to user "
                                + userName + ".", 404);
            }
            device.setUserName(null);
            device.setEnableDate(null);
            virtualMfaDevices.put(serialNumber, device);
        }
        LOG.infov("Deactivated MFA device {0} for user {1}", serialNumber, userName);
    }

    /**
     * Re-synchronizes an assigned device. This is the same pair-of-codes check as
     * {@link #enableMfaDevice}, over a wider drift window: a device needing resync is by
     * definition one whose clock has wandered, so accepting only the current window would reject
     * exactly the case the operation exists to fix.
     */
    public void resyncMfaDevice(String userName, String serialNumber, String code1, String code2) {
        validateIamResourceName(userName, "UserName");
        getUser(userName);
        synchronized (mfaDeviceLock) {
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            if (!userName.equals(device.getUserName())) {
                throw new AwsException("NoSuchEntity",
                        "Device with serial number " + serialNumber + " is not assigned to user "
                                + userName + ".", 404);
            }
            requireConsecutiveCodes(device, code1, code2, RESYNC_DRIFT_STEPS);
        }
    }

    /** The MFA devices assigned to a user, which is what ListMFADevices returns. */
    public List<VirtualMfaDevice> listMfaDevices(String userName) {
        getUser(userName);
        return mfaDevicesForUser(userName);
    }

    public void tagMfaDevice(String serialNumber, Map<String, String> newTags) {
        synchronized (mfaDeviceLock) {
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            device.setTags(mergeTagsWithinQuota(device.getTags(), newTags, "TagMFADevice", false));
            virtualMfaDevices.put(serialNumber, device);
        }
    }

    public void untagMfaDevice(String serialNumber, List<String> tagKeys) {
        synchronized (mfaDeviceLock) {
            VirtualMfaDevice device = getVirtualMfaDevice(serialNumber);
            Map<String, String> remaining = new LinkedHashMap<>(device.getTags());
            if (tagKeys != null) {
                tagKeys.forEach(remaining::remove);
            }
            device.setTags(remaining);
            virtualMfaDevices.put(serialNumber, device);
        }
    }

    public Map<String, String> listMfaDeviceTags(String serialNumber) {
        return getVirtualMfaDevice(serialNumber).getTags();
    }

    public VirtualMfaDevice getVirtualMfaDevice(String serialNumber) {
        if (serialNumber == null) {
            throw new AwsException("NoSuchEntity",
                    "The MFA device with serial number null cannot be found.", 404);
        }
        return virtualMfaDevices.get(serialNumber)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "The MFA device with serial number " + serialNumber + " cannot be found.", 404));
    }

    private List<VirtualMfaDevice> mfaDevicesForUser(String userName) {
        return virtualMfaDevices.scan(k -> true).stream()
                .filter(d -> userName.equals(d.getUserName()))
                .sorted(Comparator.comparing(VirtualMfaDevice::getSerialNumber))
                .toList();
    }

    /**
     * Rejects the request unless the two codes are consecutive outputs of the device's seed,
     * allowing the counter to start anywhere within {@code driftSteps} of the current window.
     */
    private void requireConsecutiveCodes(VirtualMfaDevice device, String code1, String code2, int driftSteps) {
        if (!VirtualMfaCodes.matchesConsecutiveCodes(device.getBase32Seed(), code1, code2,
                driftSteps, Instant.now())) {
            // Recorded on EnableMFADevice and ResyncMFADevice, 2026-11-05, wholly fixed text.
            throw new AwsException("InvalidAuthenticationCode",
                    "Authentication code for device is not valid.", 403);
        }
    }

    /**
     * The MFA claim a request for {@code action} makes, where the STS model documents members its request passes an
     * MFA device and its code in ({@link StsRequestShapes#mfaMembers}), read from its {@code form}: AWS STS "provides
     * two API operations that let users pass MFA information", and the model gives the members of each. Null where
     * the action's request passes none, or the request names neither member; the form is read only for an action
     * whose request passes them.
     */
    public RequestMfaClaim presentedMfaClaim(RequestContext requestContext, String accessKeyId, String action,
                                             Supplier<Map<String, String>> form) {
        Optional<StsRequestShapes.MfaMembers> members = StsRequestShapes.mfaMembers(action);
        if (members.isEmpty()) {
            return null;
        }
        Map<String, String> params = form.get();
        String serialNumber = params.get(members.get().device());
        String tokenCode = params.get(members.get().code());
        if (serialNumber == null && tokenCode == null) {
            return null;
        }
        return requestMfaClaim(requestContext, accessKeyId, serialNumber, tokenCode);
    }

    /**
     * The MFA claim of the request in flight, computed on the first ask and remembered on the
     * request for every later one, since a code is spent when it authenticates and the filter and
     * the operation both have to read one answer.
     */
    public RequestMfaClaim requestMfaClaim(RequestContext requestContext, String accessKeyId,
                                           String serialNumber, String tokenCode) {
        RequestMfaClaim remembered = requestContext == null ? null : requestContext.getMfaClaim();
        if (remembered != null) {
            return remembered;
        }
        RequestMfaClaim claim = claimMfa(accessKeyId, serialNumber, tokenCode);
        if (requestContext != null) {
            requestContext.setMfaClaim(claim);
        }
        return claim;
    }

    /**
     * What the MFA members of one request amount to. A request naming neither claims nothing. One
     * naming either is a claim and has to make it good, since a code naming no device and a device
     * with no code both prove nothing, and the device has to be one the caller can present: AWS
     * takes the device "that is associated with the IAM user who is making the GetSessionToken
     * call", so a serial naming a device enabled for somebody else authenticates nobody.
     *
     * <p>A key IAM does not hold is the one caller whose claim is taken as made. There is no
     * identity behind such a key and so no device of its own to check, and this emulator already
     * reads those keys as the account root acting as itself rather than as nobody: refusing the
     * claim instead would leave a client configured with an MFA profile unable to mint a session
     * against the default credentials at all.
     *
     * <p>The code is held to the device's own seed, as {@code EnableMFADevice} and
     * {@code ResyncMFADevice} hold theirs, with the same one step of drift the enable path allows,
     * and the step it matched is then spent: RFC 6238 says a verifier "MUST NOT accept the second
     * attempt of the OTP generated for the same time step", so the same code cannot mint a second
     * session inside its window. The check and the spending are one step under the device lock, so
     * two racing calls cannot both take the same step.
     *
     * <p>The window is the wall clock's rather than this service's, which is the reading the two
     * IAM actions take as well: the code was produced by a device keeping time of its own, so the
     * step it was generated for is a fact about the world and not about the emulator. What the
     * service clock does measure is the age of the authentication afterwards, which is its own to
     * tell and moves with it.
     */
    RequestMfaClaim claimMfa(String accessKeyId, String serialNumber, String tokenCode) {
        if (serialNumber == null && tokenCode == null) {
            return RequestMfaClaim.NONE;
        }
        if (serialNumber == null || tokenCode == null) {
            // Which half is missing decides the sentence: no code is a code that cannot validate,
            // and no serial is a device nothing can be looked up by.
            return tokenCode == null ? RequestMfaClaim.invalidCode() : RequestMfaClaim.unknownSerial();
        }
        Optional<String> userName = mfaUserName(accessKeyId);
        if (userName.isEmpty()) {
            return holdsKey(accessKeyId)
                    ? RequestMfaClaim.unknownSerial()
                    : RequestMfaClaim.authenticated(clock.instant());
        }
        synchronized (mfaDeviceLock) {
            Optional<VirtualMfaDevice> device = virtualMfaDevices.get(serialNumber)
                    .filter(candidate -> userName.get().equals(candidate.getUserName()));
            if (device.isEmpty()) {
                return RequestMfaClaim.unknownSerial();
            }
            OptionalLong step = Totp.matchingStep(device.get().getBase32Seed(), tokenCode,
                    ENABLE_DRIFT_STEPS, Instant.now());
            Long spent = device.get().getLastUsedTotpStep();
            if (step.isEmpty() || (spent != null && step.getAsLong() <= spent)) {
                return RequestMfaClaim.invalidCode();
            }
            device.get().setLastUsedTotpStep(step.getAsLong());
            virtualMfaDevices.put(serialNumber, device.get());
            return RequestMfaClaim.authenticated(clock.instant());
        }
    }

    /**
     * The user whose devices a credential may present, which is the user an access key belongs to
     * and, for a session that acts as the identity that minted it, that identity. A role session
     * reaches no device: a device is enabled for a user, and the role is not one.
     */
    private Optional<String> mfaUserName(String accessKeyId) {
        Optional<AccessKey> accessKey = accessKeys.get(accessKeyId);
        if (accessKey.isPresent()) {
            return users.get(accessKey.get().getUserName()).map(IamUser::getUserName);
        }
        return findSessionForCallerContext(accessKeyId)
                .filter(session -> session.getRoleArn() == null)
                .flatMap(this::issuingUser)
                .map(IamUser::getUserName);
    }

    /**
     * Records that the session {@code sessionAccessKeyId} names was minted behind an MFA device
     * used at {@code authenticatedAt}, which is what its requests then publish as
     * {@code aws:MultiFactorAuthPresent} and count {@code aws:MultiFactorAuthAge} from.
     */
    public void recordSessionMfa(String sessionAccessKeyId, Instant authenticatedAt) {
        if (sessionAccessKeyId == null || authenticatedAt == null) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setMfaAuthenticatedAt(authenticatedAt);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Records every ARN the request that made the session named in {@code PolicyArns}, and the unique IDs of the
     * policies they name now. An ARN of no policy is kept without an ID, so it still restricts the session.
     */
    void recordManagedSessionPolicies(String sessionAccessKeyId, List<String> policyArns) {
        if (sessionAccessKeyId == null || policyArns.isEmpty()) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setManagedSessionPolicyArns(policyArns);
            session.setManagedSessionPolicyIds(policyArns.stream()
                    .flatMap(arn -> managedSessionPolicy(session, arn).stream()).map(IamPolicy::getPolicyId).toList());
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Records the session tags {@code sessionAccessKeyId} was minted with, which its requests then
     * publish as {@code aws:PrincipalTag/<key>}: "when you request a session, you can specify
     * principal tags as the session tags. The tags apply to requests that you make using the
     * session's credentials." Where they came from is the operation's business, a request member
     * on one, a SAML assertion's attributes or a web identity token's claims on another, and what
     * reaches here is the pairs themselves.
     *
     * <p>Two of those pairs whose keys differ only in case are one tag, the later winning, which is
     * what a tag key is on an identity as well: "you cannot have separate Department and department
     * tag keys", and a second such tag "replaces the first tag. A second tag is not added." Stored
     * as two they would reach a policy as one key with the other's value dropped, and a Deny keyed
     * on that value would stop matching.
     *
     * <p>{@code transitiveTagKeys} are the keys among them the request asked to set as transitive,
     * which is what {@link #callerTransitiveSessionTags} then carries into a session assumed from
     * this one. Only a key naming one of these tags selects anything: a key naming none carries no
     * tag onward, there being no tag of that key in the session to carry, and the keys are matched
     * against the tags the same way a tag key is compared anywhere else here, without regard to
     * case. The spellings kept are the ones the request sent, as the tag keys themselves are, and a
     * key named twice, which a chained request can do by naming one it already inherits, is one
     * key.
     */
    public void recordSessionTags(String sessionAccessKeyId, Map<String, String> tags,
                                  List<String> transitiveTagKeys) {
        if (sessionAccessKeyId == null || tags == null || tags.isEmpty()) {
            return;
        }
        Map<String, String> oneTagPerKey = new LinkedHashMap<>();
        tags.forEach((key, value) -> {
            oneTagPerKey.keySet().removeIf(stored -> stored.equalsIgnoreCase(key));
            oneTagPerKey.put(key, value);
        });
        List<String> transitive = new ArrayList<>();
        if (transitiveTagKeys != null) {
            for (String key : transitiveTagKeys) {
                if (oneTagPerKey.keySet().stream().anyMatch(key::equalsIgnoreCase)
                        && transitive.stream().noneMatch(key::equalsIgnoreCase)) {
                    transitive.add(key);
                }
            }
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setSessionTags(oneTagPerKey);
            session.setTransitiveTagKeys(transitive);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Records the values {@code sessionAccessKeyId} was minted with that its requests carry, under the global keys
     * they are carried as ({@link SessionCredential#getCarriedKeys}): its source identity as
     * {@code aws:SourceIdentity}.
     */
    public void recordCarriedKeys(String sessionAccessKeyId, Map<String, String> keys) {
        if (sessionAccessKeyId == null || keys == null || keys.isEmpty()) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setCarriedKeys(keys);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /** Records the keys of a web identity session's token it carries ({@link SessionCredential#getWebIdentityKeys}). */
    public void recordWebIdentityKeys(String sessionAccessKeyId, Map<String, List<String>> keys) {
        if (sessionAccessKeyId == null || keys == null || keys.isEmpty()) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setWebIdentityKeys(keys);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Records the identity provider the web identity session {@code sessionAccessKeyId} was opened
     * through ({@link SessionCredential#getWebIdentityProvider}).
     */
    public void recordWebIdentityProvider(String sessionAccessKeyId, String provider) {
        if (sessionAccessKeyId == null || provider == null) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setWebIdentityProvider(provider);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Records that the role session {@code sessionAccessKeyId} was assumed by a caller who
     * authenticated with an MFA device ({@link SessionCredential#isAssumedWithMfa}).
     */
    public void recordAssumedWithMfa(String sessionAccessKeyId) {
        if (sessionAccessKeyId == null) {
            return;
        }
        sessions.get(sessionAccessKeyId).ifPresent(session -> {
            session.setAssumedWithMfa(true);
            sessions.put(sessionAccessKeyId, session);
        });
    }

    /**
     * Where the session behind {@code accessKeyId} came from, for a record that describes it: the
     * identity whose key minted it, for a {@code GetFederationToken} or {@code GetSessionToken}
     * session, the identity provider of a web identity session, whether a role session was assumed
     * with MFA, and the metadata service version that delivered an instance's role credentials.
     * Empty for a long-term key and for a session that has expired.
     */
    public Optional<SessionOrigin> findSessionOrigin(String accessKeyId) {
        return currentSession(accessKeyId).map(session -> new SessionOrigin(session.getIssuerArn(),
                issuedByRoot(session) ? AwsArnUtils.parse(session.getIssuerArn()).accountId()
                        : issuingUser(session).map(IamUser::getUserId).orElse(null),
                session.getWebIdentityProvider(), session.isAssumedWithMfa(), session.getEc2RoleDelivery()));
    }

    /**
     * A session's origin ({@link #findSessionOrigin}). {@code issuerArn} and {@code issuerId} are the
     * root's or the user's ARN and ID, the root's ID being its account's, and null for a session no
     * key minted; {@code webIdentityProvider} is null for a session no web identity token opened;
     * {@code assumedWithMfa} is {@link SessionCredential#isAssumedWithMfa}; {@code ec2RoleDelivery}
     * is null for a session no instance metadata service delivered.
     */
    public record SessionOrigin(String issuerArn, String issuerId, String webIdentityProvider,
                                boolean assumedWithMfa, String ec2RoleDelivery) {
    }

    /**
     * The values the credentials {@code accessKeyId} carry under the global keys they are carried as, which a session
     * assumed from them carries on: a source identity "persists when a role is used to assume another role". A
     * long-term key carries none, there being no session behind it.
     */
    public Map<String, String> callerCarriedKeys(String accessKeyId) {
        return findSessionForCallerContext(accessKeyId)
                .map(SessionCredential::getCarriedKeys)
                .map(Map::copyOf)
                .orElseGet(Map::of);
    }

    /**
     * The transitive session tags the credentials {@code accessKeyId} carry, which a session
     * assumed from them inherits: "if you used temporary credentials to perform this operation,
     * the new session inherits any transitive session tags from the calling session".
     *
     * <p>Only session tags are ever in it. A role's own tags are never transitive, which the guide
     * states outright, "you cannot set role tags as transitive", and shows: the second session of
     * its chain inherits the first session's two transitive tags and not the tag attached to the
     * role it assumed. A long-term key carries none, there being no session behind it, and so does
     * a session that named no transitive key.
     */
    public Map<String, String> callerTransitiveSessionTags(String accessKeyId) {
        return findSessionForCallerContext(accessKeyId)
                .map(IamService::transitiveSessionTags)
                .orElseGet(Map::of);
    }

    private static Map<String, String> transitiveSessionTags(SessionCredential session) {
        if (session.getTransitiveTagKeys().isEmpty()) {
            return Map.of();
        }
        Set<String> transitive = session.getTransitiveTagKeys().stream()
                .map(key -> key.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Map<String, String> tags = new LinkedHashMap<>();
        session.getSessionTags().forEach((key, value) -> {
            if (transitive.contains(key.toLowerCase(Locale.ROOT))) {
                tags.put(key, value);
            }
        });
        return tags;
    }

    /**
     * When the credentials {@code accessKeyId} names last authenticated with an MFA device, empty
     * for a session minted without one and for every long-term key. A session assumed from such a
     * session inherits the instant rather than taking the instant of the assume, so the age the
     * new session publishes keeps counting from the authentication itself.
     */
    public Optional<Instant> callerMfaAuthenticatedAt(String accessKeyId) {
        return findSessionForCallerContext(accessKeyId)
                .flatMap(session -> Optional.ofNullable(session.getMfaAuthenticatedAt()));
    }

    // OIDC Identity Providers
    // =========================================================================

    /**
     * AWS identifies a provider by URL, so the ARN is derived from it rather than from a random
     * id, and the scheme is stripped: {@code https://host/path} becomes
     * {@code arn:<partition>:iam::<account>:oidc-provider/host/path}. Creating the same URL twice is
     * therefore a duplicate resource, not a second provider.
     */
    public OpenIDConnectProvider createOpenIDConnectProvider(String url, List<String> clientIdList,
                                                             List<String> thumbprintList,
                                                             Map<String, String> providerTags) {
        return createOpenIDConnectProvider(url, clientIdList, thumbprintList, providerTags, null, null);
    }

    public OpenIDConnectProvider createOpenIDConnectProvider(String url, List<String> clientIdList,
                                                             List<String> thumbprintList,
                                                             Map<String, String> providerTags,
                                                             ContextProvider contextProvider,
                                                             String identityCenterInstanceArn) {
        if (identityCenterInstanceArn != null) {
            validateIdentityCenterInstanceArn(identityCenterInstanceArn);
            if (contextProvider == null) {
                throw new AwsException("InvalidInput",
                        "ContextProvider must be specified when IdentityCenterInstanceArn is provided.", 400);
            }
        }
        if (contextProvider != null) {
            validateContextProvider(contextProvider);
        }
        if (url == null) {
            throw IamValidationErrors.notNull("url");
        }
        if (!url.startsWith("https://")) {
            throw new AwsException("ValidationError",
                    "The OpenID Connect provider URL must begin with https://.", 400);
        }
        if (url.length() > MAX_OIDC_URL_LENGTH) {
            throw new AwsException("ValidationError",
                    "The OpenID Connect provider URL must be at most "
                            + MAX_OIDC_URL_LENGTH + " characters.", 400);
        }
        String normalizedUrl = url.substring("https://".length());
        if (normalizedUrl.isBlank()) {
            throw new AwsException("ValidationError", "The OpenID Connect provider URL is not valid.", 400);
        }
        if (thumbprintList != null && thumbprintList.size() > MAX_OIDC_THUMBPRINTS) {
            throw IamQuotaRefusals.exceeded("CreateOpenIDConnectProvider", OIDC_THUMBPRINTS_QUOTA);
        }
        if (clientIdList != null && clientIdList.size() > MAX_OIDC_CLIENT_IDS) {
            throw IamQuotaRefusals.exceeded("CreateOpenIDConnectProvider", OIDC_CLIENT_IDS_QUOTA);
        }

        String arn = iamArn("oidc-provider", "/", normalizedUrl);
        OpenIDConnectProvider provider = new OpenIDConnectProvider();
        provider.setArn(arn);
        provider.setUrl(normalizedUrl);
        provider.setClientIdList(clientIdList == null ? new ArrayList<>() : new ArrayList<>(clientIdList));
        provider.setThumbprintList(thumbprintList == null ? new ArrayList<>() : new ArrayList<>(thumbprintList));
        provider.setCreateDate(Instant.now());
        if (providerTags != null && !providerTags.isEmpty()) {
            provider.setTags(providerTags);
        }
        if (contextProvider != null) {
            provider.setContextProvider(contextProvider.copy());
        }
        provider.setIdentityCenterInstanceArn(identityCenterInstanceArn);
        // Racing creates collide only on the same URL, but they can carry different client IDs,
        // thumbprints and tags, so an unguarded check-then-write would report success to every
        // caller while storing one arbitrary payload.
        synchronized (oidcProviderLock) {
            if (oidcProviders.get(arn).isPresent()) {
                throw new AwsException("EntityAlreadyExists",
                        "Provider with url " + url + " already exists.", 409);
            }
            oidcProviders.put(arn, provider);
        }
        LOG.infov("Created OIDC provider: {0}", arn);
        return provider;
    }

    public void updateOpenIDConnectProvider(String arn, ContextProvider contextProvider,
                                            String identityCenterInstanceArn,
                                            boolean removeContextProvider,
                                            boolean removeIdentityCenterInstance) {
        requireProviderArn(arn);
        if (contextProvider != null && removeContextProvider) {
            throw new AwsException("InvalidInput",
                    "ContextProvider and RemoveContextProvider cannot both be specified in the same request.", 400);
        }
        if (identityCenterInstanceArn != null && removeIdentityCenterInstance) {
            throw new AwsException("InvalidInput",
                    "IdentityCenterInstanceArn and RemoveIdentityCenterInstance cannot both be specified in the same request.",
                    400);
        }
        boolean contextProviderChange = contextProvider != null || removeContextProvider;
        boolean identityCenterChange = identityCenterInstanceArn != null || removeIdentityCenterInstance;
        if (contextProviderChange && identityCenterChange) {
            throw new AwsException("InvalidInput",
                    "Cannot update both ContextProvider and IAM Identity Center association in the same request.", 400);
        }
        if (contextProvider != null) {
            validateContextProvider(contextProvider);
        }
        if (identityCenterInstanceArn != null) {
            validateIdentityCenterInstanceArn(identityCenterInstanceArn);
        }
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider existing = getOpenIDConnectProvider(arn);
            if (removeContextProvider && existing.getIdentityCenterInstanceArn() != null) {
                throw new AwsException("InvalidInput",
                        "Cannot remove ContextProvider while an IAM Identity Center instance is associated.", 400);
            }
            if (identityCenterInstanceArn != null && existing.getContextProvider() == null) {
                throw new AwsException("InvalidInput",
                        "ContextProvider must be configured before associating an IAM Identity Center instance.", 400);
            }
            OpenIDConnectProvider updated = existing.copy();
            if (contextProvider != null) {
                updated.setContextProvider(contextProvider.copy());
            } else if (removeContextProvider) {
                updated.setContextProvider(null);
            }
            if (identityCenterInstanceArn != null) {
                updated.setIdentityCenterInstanceArn(identityCenterInstanceArn);
            } else if (removeIdentityCenterInstance) {
                updated.setIdentityCenterInstanceArn(null);
            }
            oidcProviders.put(arn, updated);
        }
    }

    private static void validateIdentityCenterInstanceArn(String arn) {
        if (!IDENTITY_CENTER_INSTANCE_ARN_PATTERN.matcher(arn).matches()) {
            throw new AwsException("InvalidInput",
                    "IdentityCenterInstanceArn must be the ARN of an IAM Identity Center instance.", 400);
        }
    }

    private static void validateContextProvider(ContextProvider contextProvider) {
        validateContextProviderKey("contextProvider.subjectSourceKey", contextProvider.getSubjectSourceKey());
        if (contextProvider.getSubjectTypeValue() != null && contextProvider.getSubjectTypeSourceKey() != null) {
            throw new AwsException("InvalidInput",
                    "SubjectTypeValue and SubjectTypeSourceKey are mutually exclusive.", 400);
        }
        if (contextProvider.getSubjectTypeSourceKey() != null) {
            validateContextProviderKey("contextProvider.subjectTypeSourceKey",
                    contextProvider.getSubjectTypeSourceKey());
        }
        if (contextProvider.getKeyDefinitionList() != null) {
            for (ContextProviderKeyDefinition definition : contextProvider.getKeyDefinitionList()) {
                validateContextProviderKey("contextProvider.keyDefinitionList.sourceKey", definition.getSourceKey());
                if (definition.getTargetKey() != null) {
                    validateContextProviderKey("contextProvider.keyDefinitionList.targetKey",
                            definition.getTargetKey());
                }
            }
        }
    }

    /**
     * The model bounds a context provider key's length alone, which the constraints read ahead of
     * the operation hold it to, and records no character a key may not hold.
     */
    private static void validateContextProviderKey(String field, String value) {
        // A required key the request leaves out is answered by the constraints read ahead of the operation.
        if (value == null) {
            throw IamValidationErrors.notNull(field);
        }
    }

    public OpenIDConnectProvider getOpenIDConnectProvider(String arn) {
        requireProviderArn(arn);
        return oidcProviders.get(arn)
                .orElseThrow(() -> new AwsException("NoSuchEntity",
                        "OpenIDConnect Provider not found for arn " + arn, 404));
    }

    /** The OIDC provider {@code accountId} stored under {@code arn}, or empty when it has registered none there. */
    public Optional<OpenIDConnectProvider> findOpenIDConnectProvider(String accountId, String arn) {
        return AccountAwareStorageBackend.getInAccount(oidcProviders, accountId, arn);
    }

    public List<OpenIDConnectProvider> listOpenIDConnectProviders() {
        return oidcProviders.scan(k -> true);
    }

    public void deleteOpenIDConnectProvider(String arn) {
        requireProviderArn(arn);
        synchronized (oidcProviderLock) {
            if (oidcProviders.get(arn).isEmpty()) {
                throw new AwsException("NoSuchEntity",
                        "OpenId connect Provider " + arn + " cannot be found.", 404);
            }
            oidcProviders.delete(arn);
        }
        LOG.infov("Deleted OIDC provider: {0}", arn);
    }

    public void addClientIdToOpenIDConnectProvider(String arn, String clientId) {
        requireProviderArn(arn);
        requireClientId(clientId);
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider provider = getOpenIDConnectProvider(arn);
            // AWS treats adding a client ID that is already present as a no-op success, so this
            // returns rather than reporting a conflict.
            if (provider.getClientIdList().contains(clientId)) {
                return;
            }
            if (provider.getClientIdList().size() >= MAX_OIDC_CLIENT_IDS) {
                throw IamQuotaRefusals.exceeded("AddClientIDToOpenIDConnectProvider", OIDC_CLIENT_IDS_QUOTA);
            }
            List<String> updated = new ArrayList<>(provider.getClientIdList());
            updated.add(clientId);
            provider.setClientIdList(updated);
            oidcProviders.put(arn, provider);
        }
    }

    public void removeClientIdFromOpenIDConnectProvider(String arn, String clientId) {
        requireProviderArn(arn);
        requireClientId(clientId);
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider provider = getOpenIDConnectProvider(arn);
            // Removing a client ID that is not present is a no-op success on AWS, not an error.
            if (!provider.getClientIdList().contains(clientId)) {
                return;
            }
            List<String> updated = new ArrayList<>(provider.getClientIdList());
            updated.remove(clientId);
            provider.setClientIdList(updated);
            oidcProviders.put(arn, provider);
        }
    }

    private void requireProviderArn(String arn) {
        if (arn == null) {
            throw IamValidationErrors.notNull("openIDConnectProviderArn");
        }
    }

    private void requireClientId(String clientId) {
        if (clientId == null) {
            throw IamValidationErrors.notNull("clientID");
        }
    }

    public void updateOpenIDConnectProviderThumbprint(String arn, List<String> thumbprintList) {
        requireProviderArn(arn);
        if (thumbprintList == null || thumbprintList.isEmpty()) {
            throw IamValidationErrors.notNull("thumbprintList");
        }
        if (thumbprintList.size() > MAX_OIDC_THUMBPRINTS) {
            throw IamQuotaRefusals.exceeded("UpdateOpenIDConnectProviderThumbprint", OIDC_THUMBPRINTS_QUOTA);
        }
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider provider = getOpenIDConnectProvider(arn);
            provider.setThumbprintList(new ArrayList<>(thumbprintList));
            oidcProviders.put(arn, provider);
        }
    }

    /**
     * A tag list sent empty reaches this as none, the constraints read ahead answering it as the required member left
     * out: nothing vendored records what AWS answers one.
     */
    public void tagOpenIDConnectProvider(String arn, Map<String, String> newTags) {
        requireProviderArn(arn);
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider provider = getOpenIDConnectProvider(arn);
            provider.setTags(mergeTagsWithinQuota(provider.getTags(), newTags, "TagOpenIDConnectProvider", false));
            oidcProviders.put(arn, provider);
        }
    }

    public void untagOpenIDConnectProvider(String arn, List<String> tagKeys) {
        requireProviderArn(arn);
        synchronized (oidcProviderLock) {
            OpenIDConnectProvider provider = getOpenIDConnectProvider(arn);
            Map<String, String> remaining = new LinkedHashMap<>(provider.getTags());
            tagKeys.forEach(remaining::remove);
            provider.setTags(remaining);
            oidcProviders.put(arn, provider);
        }
    }

    public Map<String, String> listOpenIDConnectProviderTags(String arn) {
        requireProviderArn(arn);
        return getOpenIDConnectProvider(arn).getTags();
    }

    // =========================================================================
    // Internal helpers
    // =========================================================================

    /** Returns the secret for an active access key, an unexpired temporary session or a service's key. */
    public Optional<String> findSecretKey(String accessKeyId) {
        return activeAccessKeySecret(accessKeyId)
                .or(() -> currentSession(accessKeyId).map(SessionCredential::getSecretAccessKey))
                .or(() -> servicePrincipalKey(accessKeyId).map(ServicePrincipalKeys.Key::secretAccessKey));
    }

    /**
     * Returns a temporary session secret only when the issued session token also matches, and a service's key, a
     * long-term key, only when the request carries no session token.
     */
    public Optional<String> findSecretKey(String accessKeyId, String sessionToken) {
        return activeAccessKeySecret(accessKeyId).or(() -> currentSession(accessKeyId)
                .filter(session -> hasMatchingSessionToken(session, sessionToken))
                .map(SessionCredential::getSecretAccessKey))
                .or(() -> sessionToken != null ? Optional.empty()
                        : servicePrincipalKey(accessKeyId).map(ServicePrincipalKeys.Key::secretAccessKey));
    }

    /**
     * The key {@code accessKeyId} names when it stands for an AWS service acting for one of its resources
     * ({@link ServicePrincipalKeys}), none for any other key.
     */
    public Optional<ServicePrincipalKeys.Key> servicePrincipalKey(String accessKeyId) {
        for (ServicePrincipalKeys keys : servicePrincipalKeys) {
            Optional<ServicePrincipalKeys.Key> found = keys.find(accessKeyId);
            if (found.isPresent()) {
                return found;
            }
        }
        return Optional.empty();
    }

    /**
     * Whether this temporary access key and session token are those of a session that has expired
     * on the injected clock but is still stored, which {@link #findSecretKey(String, String)} finds
     * no secret for. AWS answers such a credential as expired, not as a key it does not know. The
     * token has to match, so a caller that does not hold the credential learns nothing about it.
     */
    public boolean isExpiredSessionToken(String accessKeyId, String sessionToken) {
        return findSessionAnyAccount(accessKeyId)
                .filter(session -> isExpired(session, clock.instant()))
                .filter(session -> hasMatchingSessionToken(session, sessionToken))
                .isPresent();
    }

    /** Role chaining requires a live role credential with this request's matching issued token. */
    public boolean isRoleSession(String accessKeyId, String sessionToken) {
        return currentSession(accessKeyId)
                .filter(session -> hasMatchingSessionToken(session, sessionToken))
                .map(SessionCredential::getRoleArn)
                .filter(AwsArnUtils::isArn)
                .map(AwsArnUtils::parse)
                .filter(arn -> "iam".equals(arn.service()) && arn.resource().startsWith("role/"))
                .isPresent();
    }

    /**
     * The session token issued alongside a temporary credential, for callers that must tell a
     * missing token apart from one that does not match.
     *
     * <p>Empty means the token cannot be verified, not that any token is acceptable: the key is
     * not a temporary credential, names no session Floci minted, or names a session stored before
     * tokens were recorded. A caller that treats the token as required must check
     * {@link #isTemporaryAccessKey(String)} separately. Where that distinction does not matter,
     * {@link #findSecretKey(String, String)} resolves the secret and matches the token in one step.
     */
    public Optional<String> findSessionToken(String accessKeyId) {
        return currentSession(accessKeyId)
                .map(SessionCredential::getSessionToken)
                .filter(token -> !token.isBlank());
    }

    /**
     * When the session a temporary access key belongs to expires, for callers that must not hand
     * out something outliving it. Empty for a long-term key, which names no session, and for a
     * session already expired, which no longer resolves.
     */
    public Optional<Instant> findSessionExpiration(String accessKeyId) {
        return currentSession(accessKeyId).map(SessionCredential::getExpiration);
    }

    /**
     * Whether a secret access key is the seeded deployer's, which Floci's documentation publishes.
     * The secret is what makes that credential public, whatever ID the key was seeded under, and
     * only seeding creates a key with it: CreateAccessKey generates a secret of its own.
     */
    public boolean isSeededDeployerSecret(String secretAccessKey) {
        return DEFAULT_DEPLOYER_SECRET_ACCESS_KEY.equals(secretAccessKey);
    }

    /**
     * Like {@link #findSecretKey(String, String)}, but finds a long-term key whichever account owns
     * it. Only for callers with no account in scope that check the owner themselves, such as the
     * EKS token webhook: everywhere else a key from another account must stay unknown.
     */
    public Optional<OwnedSecretKey> findSecretKeyInAnyAccount(String accessKeyId, String sessionToken) {
        Optional<OwnedSecretKey> own = activeAccessKeySecret(accessKeyId)
                .map(secret -> new OwnedSecretKey(secret, accessKeys instanceof AccountAwareStorageBackend<AccessKey> aware
                        ? aware.accountId() : null));
        return own
                .or(() -> currentSession(accessKeyId)
                        .filter(session -> hasMatchingSessionToken(session, sessionToken))
                        .map(session -> new OwnedSecretKey(session.getSecretAccessKey(), null)))
                .or(() -> activeAccessKeyInAnyAccount(accessKeyId)
                        .map(entry -> new OwnedSecretKey(entry.value().getSecretAccessKey(), entry.accountId())));
    }

    /**
     * A secret access key with the account that owns it, so a caller that checks the owner needs no
     * second lookup. The account is null for a temporary key, whose session records its own.
     */
    public record OwnedSecretKey(String secretAccessKey, String accountId) {}

    /**
     * A long-term API key found by its secret: the id of its service-specific credential, which
     * stands for the key wherever an access key id would ({@link #findApiKey}), and the account
     * holding it.
     */
    public record ApiKey(String credentialId, String accountId) {}

    /**
     * The long-term API key a caller presents as a bearer token in place of a signature: the
     * service-specific credential for {@code serviceName} whose secret is {@code secret}, from
     * whichever account holds it, while it is {@code Active} and not past its expiry
     * ({@link #reportedStatus}). The API Reference calls the secret the one "that should be used to
     * authenticate API calls", and the Amazon Bedrock guide says creating such a key associates it
     * with an IAM user, whose permissions it then has: the key's id resolves to that user in the
     * account it routes the request to, as {@link #resolveCallerContext(String)} and the other
     * lookups by access key id read it.
     */
    public Optional<ApiKey> findApiKey(String serviceName, String secret) {
        if (serviceName == null || secret == null || secret.isEmpty()) {
            return Optional.empty();
        }
        byte[] presented = secret.getBytes(StandardCharsets.UTF_8);
        return AccountAwareStorageBackend.entriesInEveryAccount(serviceCredentials, regionResolver.getAccountId(),
                        key -> true).stream()
                .filter(entry -> serviceName.equals(entry.value().getServiceName())
                        && entry.value().getServiceCredentialSecret() != null
                        && MessageDigest.isEqual(presented,
                                entry.value().getServiceCredentialSecret().getBytes(StandardCharsets.UTF_8))
                        && CREDENTIAL_STATUS_ACTIVE.equals(reportedStatus(entry.value())))
                .map(entry -> new ApiKey(entry.value().getServiceSpecificCredentialId(), entry.accountId()))
                .findFirst();
    }

    /**
     * Whether {@code accessKeyId} is the id of a long-term API key's credential in this account
     * rather than an access key id, which {@link #findApiKey} gives a key presented as a bearer
     * token and a signature never carries: enforcement refuses it from a signature as a key it
     * does not know.
     */
    public boolean isApiKeyId(String accessKeyId) {
        return apiKeyCredential(accessKeyId).isPresent();
    }

    /**
     * The user a long-term key with this id belongs to: an access key's, or a usable long-term API
     * key's ({@link #findApiKey}), read in this account, which the key routed the request to.
     */
    private Optional<String> longTermKeyUser(String accessKeyId) {
        Optional<AccessKey> key = accessKeys.get(accessKeyId);
        if (key.isPresent()) {
            return key.map(AccessKey::getUserName);
        }
        return apiKeyCredential(accessKeyId).map(ServiceSpecificCredential::getUserName);
    }

    /**
     * The usable long-term API key credential with this id in this account, read in place: one for a service whose
     * key is presented as a bearer token AWS reads as its user, as the generated {@code bearerTokens} section lists
     * (Amazon Bedrock's), and no other service's long-term key, which stands for nobody here.
     */
    private Optional<ServiceSpecificCredential> apiKeyCredential(String credentialId) {
        if (credentialId == null || !credentialId.startsWith(SERVICE_CREDENTIAL_ID_PREFIX)) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(serviceCredentials, regionResolver.getAccountId(),
                        credentialId)
                .filter(credential -> credential.getServiceCredentialSecret() != null
                        && IamAuthorizedActions.bearerToken(ServicePrincipals.serviceName(credential.getServiceName()))
                                .isPresent()
                        && CREDENTIAL_STATUS_ACTIVE.equals(reportedStatus(credential)));
    }

    /**
     * The account that owns an access key id, in whatever state the key is, which is the lookup STS
     * GetAccessKeyInfo answers from: "This operation does not indicate the state of the access key.
     * The key might be active, inactive, or deleted." {@link #resolveAccountId} is the other
     * question, the one authentication asks, and it takes only an active key and a live session.
     */
    public Optional<String> findAccountForAccessKeyId(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return Optional.empty();
        }
        if (!isTemporaryAccessKey(accessKeyId)) {
            return accessKeyInAnyAccount(accessKeyId)
                    .map(AccountAwareStorageBackend.AccountEntry::accountId);
        }
        return storedSessionAnyAccount(accessKeyId)
                .map(session -> AwsArnUtils.accountOrDefault(session.getRoleArn(), session.getOriginAccountId()))
                .filter(account -> !account.isBlank());
    }

    /** The long-term key with this id from whichever account holds it, Active or not. */
    private Optional<AccountAwareStorageBackend.AccountEntry<AccessKey>> accessKeyInAnyAccount(
            String accessKeyId) {
        return longTermKeysInAnyAccount(accessKeyId).stream().findFirst();
    }

    /** The active long-term key with this ID, from whichever account owns it. */
    private Optional<AccountAwareStorageBackend.AccountEntry<AccessKey>> activeAccessKeyInAnyAccount(
            String accessKeyId) {
        return longTermKeysInAnyAccount(accessKeyId).stream()
                .filter(entry -> "Active".equals(entry.value().getStatus()))
                .findFirst();
    }

    /** Every long-term key stored under this id, across accounts, in whatever state. */
    private List<AccountAwareStorageBackend.AccountEntry<AccessKey>> longTermKeysInAnyAccount(
            String accessKeyId) {
        if (accessKeyId == null || isTemporaryAccessKey(accessKeyId)
                || !(accessKeys instanceof AccountAwareStorageBackend<AccessKey> aware)) {
            return List.of();
        }
        return aware.findAllAccountEntries(accessKeyId);
    }

    private Optional<String> activeAccessKeySecret(String accessKeyId) {
        return accessKeys.get(accessKeyId)
                .filter(accessKey -> "Active".equals(accessKey.getStatus()))
                .map(AccessKey::getSecretAccessKey);
    }

    public record EksSessionIdentity(String accountId, String roleArn, String roleId, String instanceId) {}

    /** Returns only identity metadata, never the session secret or token. */
    public Optional<EksSessionIdentity> findEksSessionIdentity(String accessKeyId) {
        return currentSession(accessKeyId).map(session -> new EksSessionIdentity(
                session.getOriginAccountId(), session.getRoleArn(), session.getEc2RoleId(), session.getEc2InstanceId()));
    }

    public record Ec2InstanceIdentity(String accountId, String instanceId) {}

    /** Returns the instance bound to a live IMDS credential with the matching session token. */
    public Optional<Ec2InstanceIdentity> findEc2InstanceIdentity(String accessKeyId, String sessionToken) {
        if (sessionToken == null || sessionToken.isBlank()) {
            return Optional.empty();
        }
        return currentSession(accessKeyId)
                .filter(session -> session.getEc2InstanceId() != null && !session.getEc2InstanceId().isBlank())
                .filter(session -> hasMatchingSessionToken(session, sessionToken))
                .map(session -> new Ec2InstanceIdentity(session.getOriginAccountId(), session.getEc2InstanceId()));
    }

    private Optional<SessionCredential> currentSession(String accessKeyId) {
        return findSessionAnyAccount(accessKeyId).filter(session -> !isExpired(session, clock.instant()));
    }

    /**
     * Whether {@code session} has expired as of {@code now}: from the instant its expiration names.
     * Every lookup, the enforcement check and the sweep share this boundary.
     */
    private static boolean isExpired(SessionCredential session, Instant now) {
        return session.getExpiration() != null && !session.getExpiration().isAfter(now);
    }

    private static boolean hasMatchingSessionToken(SessionCredential session, String sessionToken) {
        if (sessionToken == null || session.getSessionToken() == null) {
            return false;
        }
        return MessageDigest.isEqual(
                session.getSessionToken().getBytes(StandardCharsets.UTF_8),
                sessionToken.getBytes(StandardCharsets.UTF_8));
    }

    public Optional<AccessKey> findAccessKey(String accessKeyId) {
        return accessKeys.get(accessKeyId);
    }

    public Optional<IamUser> findUser(String userName) {
        return users.get(userName);
    }

    /**
     * Looks up a user by name in a specific account's namespace, without throwing when absent.
     * Mirrors {@link #findRole(String, String)} — users are account-namespaced the same way roles
     * are, so a caller resolving a user from an ARN must use that ARN's account, not the ambient one.
     */
    public Optional<IamUser> findUser(String accountId, String userName) {
        if (users instanceof AccountAwareStorageBackend<IamUser> aware) {
            return aware.getForAccount(accountId, userName);
        }
        return users.get(userName);
    }

    // =========================================================================
    // IAM Enforcement — session tracking and policy collection
    // =========================================================================

    /**
     * Stores an assumed-role session so the enforcement filter can resolve its policies.
     */
    public void registerSession(String sessionAccessKeyId, String roleArn, Instant expiration) {
        sessions.put(sessionAccessKeyId, issuedNow(new SessionCredential(sessionAccessKeyId, roleArn, expiration)));
    }

    /**
     * Stores an assumed-role session with an optional inline session policy document.
     */
    public void registerSession(String sessionAccessKeyId, String roleArn, Instant expiration,
                                String sessionPolicyDocument) {
        sessions.put(sessionAccessKeyId,
                issuedNow(new SessionCredential(sessionAccessKeyId, roleArn, expiration, sessionPolicyDocument)));
    }

    /**
     * Stores an assumed-role session including the temporary secret access key. Token-aware
     * authentication paths use the overload that also records the session token.
     */
    public void registerSession(String sessionAccessKeyId, String secretAccessKey, String roleArn,
                                Instant expiration, String sessionPolicyDocument) {
        registerSession(sessionAccessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument);
    }

    /** Stores a temporary credential including the session token required for authentication. */
    public void registerSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                String roleArn, Instant expiration, String sessionPolicyDocument) {
        sessions.put(sessionAccessKeyId,
                issuedNow(new SessionCredential(sessionAccessKeyId, secretAccessKey, sessionToken, roleArn,
                        expiration, sessionPolicyDocument)));
    }

    /**
     * Stores an assumed-role session and records {@code originAccountId} — the account of the
     * caller that minted it. The origin lets {@link #resolveAccountId(String)} route temporary
     * credentials that carry no role ARN (e.g. GetSessionToken) back to the caller's account.
     */
    public void registerSession(String sessionAccessKeyId, String secretAccessKey, String roleArn,
                                Instant expiration, String sessionPolicyDocument,
                                String originAccountId) {
        registerSession(sessionAccessKeyId, secretAccessKey, null, roleArn, expiration, sessionPolicyDocument,
                originAccountId);
    }

    /** Stores a temporary credential and its origin account. */
    public void registerSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                String roleArn, Instant expiration, String sessionPolicyDocument,
                                String originAccountId) {
        registerSession(sessionAccessKeyId, secretAccessKey, sessionToken, roleArn, expiration,
                sessionPolicyDocument, originAccountId, null, null);
    }

    /** Stores the identity returned to the caller when STS creates an assumed-role session. */
    public void registerSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                String roleArn, Instant expiration, String sessionPolicyDocument,
                                String originAccountId, String roleSessionName, String assumedRoleId) {
        SessionCredential session = new SessionCredential(sessionAccessKeyId, secretAccessKey, sessionToken,
                roleArn, expiration, sessionPolicyDocument, originAccountId);
        session.setRoleSessionName(roleSessionName);
        session.setAssumedRoleId(assumedRoleId);
        sessions.put(sessionAccessKeyId, issuedNow(session));
    }

    /**
     * Stores a session GetSessionToken or GetFederationToken minted, with the identity whose
     * long-term key minted it. An active access key of a user in this account names that user. A
     * key IAM holds nowhere, the legacy {@code test} key or the account id among them, names the
     * account root, which is how Floci treats such a key itself. Any other key IAM holds, such as
     * another session's (both operations take long-term credentials only) or an inactive or
     * foreign access key, leaves the issuer unset, and {@link #resolveCallerContext} then grants
     * the session nothing.
     *
     * @param federatedUserArn the federated user's ARN for GetFederationToken, null for
     *                         GetSessionToken
     */
    public void registerIssuedSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                      String federatedUserArn, Instant expiration, String sessionPolicyDocument,
                                      String originAccountId, String issuingAccessKeyId) {
        SessionCredential session = new SessionCredential(sessionAccessKeyId, secretAccessKey, sessionToken,
                federatedUserArn, expiration, sessionPolicyDocument, originAccountId);
        Optional<IamUser> issuingUser = issuingAccessKeyId == null ? Optional.empty()
                : accessKeys.get(issuingAccessKeyId)
                        .filter(accessKey -> "Active".equals(accessKey.getStatus()))
                        .flatMap(accessKey -> users.get(accessKey.getUserName()));
        if (issuingUser.isPresent()) {
            session.setIssuerArn(issuingUser.get().getArn());
            session.setIssuerUserId(issuingUser.get().getUserId());
        } else if (issuingAccessKeyId == null || !holdsKey(issuingAccessKeyId)) {
            session.setIssuerArn(regionResolver.buildGlobalArn("iam", originAccountId, "root"));
        }
        sessions.put(sessionAccessKeyId, issuedNow(session));
    }

    /**
     * Stores the session GetDelegatedAccessToken exchanges a released token for. It acts in the
     * customer's account as the identity that approved the delegation request: accepting one
     * "records the details and the state of the identity that called this API", and "this is the
     * identity that gets mapped to the delegated credential".
     *
     * <p>The approver is held in its own field rather than in the role ARN slot
     * {@link #registerIssuedSession} fills for a federated user. That slot is read by name: an
     * approver named like a role would borrow that role's permissions, and one named like no role
     * at all would borrow none.
     *
     * <p>The account is the owner's either way. A request is visible only from the account that
     * claimed it, so whatever identity accepted it is an identity in that same account.
     *
     * <p>No issuing key is recorded. The permissions come from the customer's side of the
     * delegation, so the partner key that redeemed the token must not bound the session.
     */
    public void registerDelegatedSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                         String delegatedApproverArn, Instant expiration,
                                         String sessionPolicyDocument, String ownerAccountId) {
        registerDelegatedSession(sessionAccessKeyId, secretAccessKey, sessionToken, delegatedApproverArn,
                expiration, sessionPolicyDocument, ownerAccountId, List.of());
    }

    /**
     * The same with the boundaries the delegation request restricts a role to, which the guide
     * calls the long-term half of the feature: they "limit the permissions of any roles that are
     * created or managed through temporary access", so the session carries them and a role created
     * with it takes one.
     */
    public void registerDelegatedSession(String sessionAccessKeyId, String secretAccessKey, String sessionToken,
                                         String delegatedApproverArn, Instant expiration,
                                         String sessionPolicyDocument, String ownerAccountId,
                                         List<String> roleBoundaryArns) {
        SessionCredential session = new SessionCredential(sessionAccessKeyId, secretAccessKey, sessionToken,
                null, expiration, sessionPolicyDocument, ownerAccountId);
        session.setDelegatedApproverArn(delegatedApproverArn);
        session.setDelegatedRoleBoundaryArns(roleBoundaryArns);
        sessions.put(sessionAccessKeyId, issuedNow(session));
    }

    /**
     * The boundary a role created by {@code callerAccessKeyId} has to carry, or empty for a caller
     * holding no delegated session or one whose request restricted nothing. A request may name
     * several and a role carries one, so the first is the one applied, which this emulator's own
     * reading documents. Only a boundary still registered is applied: a request stored before the
     * registration changed names an ARN with no document, and a role bounded by a document nobody
     * can read would be a role nothing can use.
     */
    public Optional<String> delegatedRoleBoundaryArn(String callerAccessKeyId) {
        if (callerAccessKeyId == null) {
            return Optional.empty();
        }
        // The session was minted in the partner's namespace and the request it bounds runs in the
        // customer's, so this is one of the lookups that has to span accounts, as
        // findSessionAnyAccount describes: an account-scoped get would miss it.
        return findSessionAnyAccount(callerAccessKeyId)
                .map(SessionCredential::getDelegatedRoleBoundaryArns)
                .flatMap(arns -> arns.stream().filter(partnerPermissionBoundaries::containsKey).findFirst());
    }

    /** Stores a temporary session in an explicit account namespace. */
    public void registerSessionForAccount(String accountId, String sessionAccessKeyId, String secretAccessKey,
                                          String roleArn, Instant expiration,
                                          String sessionPolicyDocument) {
        registerSessionForAccount(accountId, sessionAccessKeyId, secretAccessKey, null, roleArn, expiration,
                sessionPolicyDocument);
    }

    /** Stores a temporary credential in an explicit account namespace. */
    public void registerSessionForAccount(String accountId, String sessionAccessKeyId, String secretAccessKey,
                                          String sessionToken, String roleArn, Instant expiration,
                                          String sessionPolicyDocument) {
        registerSessionForAccount(accountId, sessionAccessKeyId, secretAccessKey, sessionToken, roleArn, expiration,
                sessionPolicyDocument, null);
    }

    /**
     * Stores a temporary credential in an explicit account namespace, as a role session named {@code roleSessionName},
     * or with no name of its own when it is null.
     */
    public void registerSessionForAccount(String accountId, String sessionAccessKeyId, String secretAccessKey,
                                          String sessionToken, String roleArn, Instant expiration,
                                          String sessionPolicyDocument, String roleSessionName) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("Session account ID must not be blank");
        }
        SessionCredential session = new SessionCredential(
                sessionAccessKeyId, secretAccessKey, sessionToken, roleArn, expiration, sessionPolicyDocument,
                accountId);
        session.setRoleSessionName(roleSessionName);
        putSessionForAccount(accountId, sessionAccessKeyId, issuedNow(session));
    }

    /** An internal URL credential with both a session policy and an exact action/resource guard. */
    public void registerPresignedUrlSession(String accountId, String accessKeyId, String secretAccessKey,
                                            String sessionToken, Instant expiration, String policyDocument,
                                            String action, String resourceArn) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("Session account ID must not be blank");
        }
        SessionCredential session = new SessionCredential(
                accessKeyId, secretAccessKey, sessionToken, null, expiration, policyDocument, accountId);
        session.setPresignedAction(action);
        session.setPresignedResourceArn(resourceArn);
        putSessionForAccount(accountId, accessKeyId, issuedNow(session));
    }

    /**
     * Records that {@code session} is issued now, which is its {@code aws:TokenIssueTime}: "the
     * exact time at which the temporary security credentials were created" (IAM User Guide,
     * revoking role sessions).
     */
    private SessionCredential issuedNow(SessionCredential session) {
        session.setIssuedAt(clock.instant());
        return session;
    }

    private void putSessionForAccount(String accountId, String sessionAccessKeyId, SessionCredential session) {
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.putForAccount(accountId, sessionAccessKeyId, session);
        } else {
            sessions.put(sessionAccessKeyId, session);
        }
    }

    public record PresignedScope(String action, String resourceArn) {
    }

    public Optional<PresignedScope> presignedScope(String accessKeyId) {
        return currentSession(accessKeyId)
                .filter(session -> session.getPresignedAction() != null
                        && session.getPresignedResourceArn() != null)
                .map(session -> new PresignedScope(
                        session.getPresignedAction(), session.getPresignedResourceArn()));
    }

    /** Marks a session as one Floci signs a request of its own with ({@link #ownRequestSession}). */
    public void recordOwnRequest(String accountId, String accessKeyId) {
        currentSession(accessKeyId).ifPresent(session -> {
            session.setOwnRequest(true);
            putSessionForAccount(accountId, accessKeyId, session);
        });
    }

    /**
     * The session Floci signed a request of its own with, to keep for what the operation does after the answer, when
     * the session itself is gone ({@link #callWithSession}). Empty for any other key, which IAM has to hold still.
     */
    public Optional<SessionCredential> ownRequestSession(String accessKeyId) {
        return currentSession(accessKeyId).filter(SessionCredential::isOwnRequest).map(session -> {
            SessionCredential kept = new SessionCredential(accessKeyId, null, session.getSessionToken(),
                    session.getRoleArn(), null, session.getSessionPolicyDocument(), session.getOriginAccountId());
            kept.setRoleSessionName(session.getRoleSessionName());
            kept.setAssumedRoleId(session.getAssumedRoleId());
            kept.setIssuedAt(session.getIssuedAt());
            return kept;
        });
    }

    /** Runs {@code body} with IAM holding {@code session} on this thread; null for no session. */
    public static <T> T callWithSession(SessionCredential session, Supplier<T> body) {
        SessionCredential previous = KEPT_SESSION.get();
        KEPT_SESSION.set(session);
        try {
            return body.get();
        } finally {
            if (previous == null) {
                KEPT_SESSION.remove();
            } else {
                KEPT_SESSION.set(previous);
            }
        }
    }

    /** Binds, or clears with null, an internal S3 scratch scope for this transfer session. */
    public void registerScratchResource(String accessKeyId, String resourceArn) {
        currentSession(accessKeyId).ifPresent(session -> {
            session.setScratchResourceArn(resourceArn);
            String accountId = session.getOriginAccountId() != null ? session.getOriginAccountId() : "000000000000";
            putSessionForAccount(accountId, accessKeyId, session);
        });
    }

    public void clearScratchResource(String accessKeyId) {
        registerScratchResource(accessKeyId, null);
    }

    public Optional<String> scratchResourceArn(String accessKeyId) {
        return currentSession(accessKeyId).map(SessionCredential::getScratchResourceArn)
                .filter(arn -> arn != null && !arn.isBlank());
    }

    /**
     * Stores a non-expiring session for a Lambda execution role under the function's account.
     * Lambda launches can happen outside request scope, so the account namespace must be explicit.
     */
    public void registerLambdaExecutionRoleSession(String accountId, String sessionAccessKeyId,
                                                   String secretAccessKey, String roleArn) {
        registerLambdaExecutionRoleSession(accountId, sessionAccessKeyId, secretAccessKey, null, roleArn);
    }

    /** Stores a non-expiring Lambda execution-role session with its session token. */
    public void registerLambdaExecutionRoleSession(String accountId, String sessionAccessKeyId,
                                                   String secretAccessKey, String sessionToken, String roleArn) {
        registerLambdaExecutionRoleSession(accountId, sessionAccessKeyId, secretAccessKey, sessionToken, roleArn,
                null, null);
    }

    /** Stores a non-expiring Lambda execution-role session with its session token and assumed role ID. */
    public void registerLambdaExecutionRoleSession(String accountId, String sessionAccessKeyId,
                                                   String secretAccessKey, String sessionToken, String roleArn,
                                                   String roleSessionName, String assumedRoleId) {
        registerLambdaExecutionRoleSession(accountId, sessionAccessKeyId, secretAccessKey, sessionToken, roleArn,
                roleSessionName, assumedRoleId, null);
    }

    /**
     * Stores a non-expiring execution-role session with its session token, assumed role ID and an inline session
     * policy, which scopes it as an assumed role's session policy does; null for none.
     */
    public void registerLambdaExecutionRoleSession(String accountId, String sessionAccessKeyId,
                                                   String secretAccessKey, String sessionToken, String roleArn,
                                                   String roleSessionName, String assumedRoleId,
                                                   String sessionPolicyDocument) {
        SessionCredential session = new SessionCredential(
                sessionAccessKeyId, secretAccessKey, sessionToken, roleArn, null, null, accountId);
        session.setRoleSessionName(roleSessionName);
        session.setAssumedRoleId(assumedRoleId);
        session.setSessionPolicyDocument(sessionPolicyDocument);
        storeWorkloadSession(accountId, session);
        LOG.debugv("Registered Lambda execution-role session {0} under account {1} for {2}",
                sessionAccessKeyId, accountId, roleArn);
    }

    /**
     * Stores a non-expiring session of {@code accountId}'s root, assuming no role, for a workload
     * container that runs with IAM enforcement off and a role IAM does not hold. It carries the same
     * workload mark as an execution-role session, so the startup sweep removes it once the process
     * that ran the container is gone.
     */
    public void registerWorkloadAccountSession(String accountId, String sessionAccessKeyId,
                                               String secretAccessKey, String sessionToken) {
        SessionCredential session = new SessionCredential(
                sessionAccessKeyId, secretAccessKey, sessionToken, null, null, null, accountId);
        session.setIssuerArn(regionResolver.buildGlobalArn("iam", accountId, "root"));
        storeWorkloadSession(accountId, session);
        LOG.debugv("Registered workload account session {0} under account {1}", sessionAccessKeyId, accountId);
    }

    /**
     * Stores a non-expiring session a workload container runs with, under its account and outside request
     * scope, with the mark that lets the startup sweep remove it once the container's process is gone.
     */
    private void storeWorkloadSession(String accountId, SessionCredential session) {
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("Workload session account ID must not be blank");
        }
        session.setLambdaExecutionRole(true);
        issuedNow(session);
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.putForAccount(accountId, session.getAccessKeyId(), session);
        } else {
            sessions.put(session.getAccessKeyId(), session);
        }
    }

    /** Registers an IMDS session in the profile's account, outside request scope. */
    public void registerEc2InstanceSession(SessionCredential session) {
        if (session.getOriginAccountId() == null || session.getOriginAccountId().isBlank()
                || session.getEc2InstanceId() == null || session.getEc2InstanceId().isBlank()) {
            throw new IllegalArgumentException("EC2 session account and instance ID must not be blank");
        }
        issuedNow(session);
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.putForAccount(session.getOriginAccountId(), session.getAccessKeyId(), session);
        } else {
            sessions.put(session.getAccessKeyId(), session);
        }
    }

    /** IMDS registrations are rebuilt on startup; discard credentials from the previous server. */
    public int sweepOrphanedEc2InstanceSessions() {
        List<SessionCredential> stored = sessions instanceof AccountAwareStorageBackend<SessionCredential> aware
                ? aware.scanAllAccounts() : sessions.scan(key -> true);
        int removed = 0;
        for (SessionCredential session : stored) {
            if (session.getEc2InstanceId() != null) {
                deleteSession(session.getAccessKeyId(), session);
                removed++;
            }
        }
        return removed;
    }

    /**
     * Registers a session served at the container credentials endpoint, an ECS task's role or a
     * CodeBuild build's service role, outside request scope.
     */
    public void registerEcsTaskRoleSession(SessionCredential session) {
        if (session.getOriginAccountId() == null || session.getOriginAccountId().isBlank()
                || session.getEcsTaskArn() == null || session.getEcsTaskArn().isBlank()) {
            throw new IllegalArgumentException("ECS task session account and task ARN must not be blank");
        }
        issuedNow(session);
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.putForAccount(session.getOriginAccountId(), session.getAccessKeyId(), session);
        } else {
            sessions.put(session.getAccessKeyId(), session);
        }
    }

    /**
     * The stored sessions minted for a workload under {@link #registerEcsTaskRoleSession}, those of a previous
     * process included, the one that lasts longest last.
     */
    public List<SessionCredential> containerWorkloadSessions(String accountId, String workloadArn) {
        return AccountAwareStorageBackend.scanInAccount(sessions, accountId, key -> true).stream()
                .filter(session -> workloadArn.equals(session.getEcsTaskArn()))
                .sorted(Comparator.comparing(SessionCredential::getExpiration))
                .toList();
    }

    /**
     * No ECS task or CodeBuild build survives a Floci restart; discard credentials from the
     * previous process. A session whose workload can is kept until it expires.
     */
    public int sweepOrphanedEcsTaskRoleSessions() {
        List<SessionCredential> stored = sessions instanceof AccountAwareStorageBackend<SessionCredential> aware
                ? aware.scanAllAccounts() : sessions.scan(key -> true);
        int removed = 0;
        for (SessionCredential session : stored) {
            if (session.getEcsTaskArn() != null && !(session.isWorkloadOutlivesFloci()
                    && session.getExpiration().isAfter(clock.instant()))) {
                deleteSession(session.getAccessKeyId(), session);
                removed++;
            }
        }
        return removed;
    }

    /** Removes a session from an explicit account namespace. */
    public void unregisterSession(String accountId, String sessionAccessKeyId) {
        if (sessionAccessKeyId == null || sessionAccessKeyId.isBlank()) {
            return;
        }
        if (accountId != null && !accountId.isBlank()
                && sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.deleteForAccount(accountId, sessionAccessKeyId);
        } else {
            sessions.delete(sessionAccessKeyId);
        }
        LOG.debugv("Unregistered session {0} from account {1}", sessionAccessKeyId, accountId);
    }

    /**
     * Removes persisted Lambda-owned sessions left behind by a previous process. No Lambda
     * containers survive a Floci restart, so every marked session is orphaned at startup.
     */
    public int sweepOrphanedLambdaExecutionRoleSessions() {
        List<SessionCredential> storedSessions = sessions instanceof AccountAwareStorageBackend<SessionCredential> aware
                ? aware.scanAllAccounts()
                : sessions.scan(key -> true);
        int removed = 0;
        for (SessionCredential session : storedSessions) {
            if (!session.isLambdaExecutionRole()) {
                continue;
            }
            deleteSession(session.getAccessKeyId(), session);
            removed++;
        }
        return removed;
    }

    /**
     * Removes temporary sessions expired on the injected clock, including those left in persistent
     * storage after a restart.
     */
    public int sweepExpiredSessions() {
        return sweepExpiredSessions(clock.instant());
    }

    /** {@link #sweepExpiredSessions()} as of {@code now}. */
    int sweepExpiredSessions(Instant now) {
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            return aware.deleteAllAccountsMatching(session -> isExpired(session, now));
        }
        List<SessionCredential> storedSessions = sessions.scan(key -> true);
        int removed = 0;
        for (SessionCredential session : storedSessions) {
            if (!isExpired(session, now)) {
                continue;
            }
            deleteSession(session.getAccessKeyId(), session);
            removed++;
        }
        return removed;
    }

    /**
     * Resolves the account an IAM or temporary access key belongs to. Long-term IAM access keys
     * resolve from their owning account namespace. Temporary credentials resolve from the account
     * encoded in the session's role (or federated-user) ARN when present, otherwise the caller
     * account captured at mint time. Returns empty for unknown, inactive, or expired credentials.
     */
    @Override
    public Optional<String> resolveAccountId(String accessKeyId) {
        Optional<ServicePrincipalKeys.Key> serviceKey = servicePrincipalKey(accessKeyId);
        if (serviceKey.isPresent()) {
            // A service acting for a resource calls in the account that owns the resource.
            return Optional.of(serviceKey.get().sourceAccount());
        }
        if (!isTemporaryAccessKey(accessKeyId)) {
            return activeAccessKeyInAnyAccount(accessKeyId).map(AccountAwareStorageBackend.AccountEntry::accountId);
        }
        Optional<SessionCredential> sessionOpt = findSessionAnyAccount(accessKeyId);
        if (sessionOpt.isEmpty()) {
            return Optional.empty();
        }
        SessionCredential session = sessionOpt.get();
        if (isExpired(session, clock.instant())) {
            return Optional.empty();
        }
        String account = AwsArnUtils.accountOrDefault(session.getRoleArn(), session.getOriginAccountId());
        return account == null || account.isBlank() ? Optional.empty() : Optional.of(account);
    }

    @Override
    public Optional<String> purgedAccountOf(String accessKeyId) {
        return accessKeyId == null ? Optional.empty() : purgedAccessKeys.get(accessKeyId);
    }

    /**
     * Keeps the ids of the account's access keys, and of the sessions its principals opened, before they are deleted
     * with its records: {@link #purgedAccountOf} goes on naming the account a request that carries one is from.
     */
    @Override
    public void purgeAccount(String accountId) {
        Map<String, String> purged = new HashMap<>();
        for (StorageBackend<String, ?> credentials : List.of(accessKeys, sessions)) {
            if (credentials instanceof AccountAwareStorageBackend<?> aware) {
                aware.keysIncludingLegacyForAccount(accountId, key -> true)
                        .forEach(accessKeyId -> purged.put(accessKeyId, accountId));
            }
        }
        purgedAccessKeys.putAll(purged);
        // On disk before the keys go, or a crash in between would forget whose they were.
        purgedAccessKeys.checkpoint();
    }

    /**
     * Looks up a session by its temporary access key ID independent of the request's account.
     *
     * <p>Sessions are keyed by a globally-unique access key (e.g. {@code ASIA...}) but stored in
     * the minting account's namespace. Account routing must resolve the session <em>before</em> the
     * request's account is known, so a normal account-scoped {@code get} would miss it. The
     * lookup spans all accounts; the access key's global uniqueness keeps the result unambiguous.
     */
    private Optional<SessionCredential> findSessionAnyAccount(String accessKeyId) {
        return storedSessionAnyAccount(accessKeyId).filter(session -> !isOrphanedIssuedSession(session));
    }

    /**
     * The stored session with this key in any account, including an orphaned issued session, or the one
     * {@link #callWithSession} runs with.
     */
    private Optional<SessionCredential> storedSessionAnyAccount(String accessKeyId) {
        if (!isTemporaryAccessKey(accessKeyId)) {
            return Optional.empty();
        }
        SessionCredential kept = KEPT_SESSION.get();
        if (kept != null && accessKeyId.equals(kept.getAccessKeyId())) {
            return Optional.of(kept);
        }
        if (sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            return aware.findAnyAccount(accessKeyId);
        }
        return sessions.get(accessKeyId);
    }

    /** Whether IAM holds this key at all: any account's access key, or any stored session. */
    private boolean holdsKey(String accessKeyId) {
        return isKnownAccessKey(accessKeyId) || sessions.get(accessKeyId).isPresent()
                || storedSessionAnyAccount(accessKeyId).isPresent();
    }

    /**
     * A GetSessionToken or GetFederationToken session whose issuer is gone: none was recorded (it was
     * minted with another session's key, an inactive or another account's key, or stored before the
     * issuer was recorded), or its user has since been deleted or recreated under the same name.
     * Such a session is no credential at all, so that neither a resource policy nor a fallback to the
     * account root can act on its behalf.
     *
     * <p>A delegated session is not one of these. It records its approver rather than an issuer,
     * by design, so it would read as orphaned on the issuer being absent and stop routing to the
     * account it acts in. An approver that has since gone is answered where the session's
     * permissions are resolved, which grants it nothing.
     */
    private boolean isOrphanedIssuedSession(SessionCredential session) {
        if (session.getDelegatedApproverArn() != null) {
            return false;
        }
        boolean issued = isFederatedUserSession(session)
                || (session.getRoleArn() == null && session.getPresignedAction() == null);
        return issued && !issuedByRoot(session) && issuingUser(session).isEmpty();
    }

    /** A session GetFederationToken minted: its role ARN slot holds the federated user's ARN. */
    private static boolean isFederatedUserSession(SessionCredential session) {
        String arn = session.getRoleArn();
        return AwsArnUtils.isArnFor(arn, "sts") && AwsArnUtils.parse(arn).resource().startsWith(FEDERATED_USER_PREFIX);
    }

    private static boolean issuedByRoot(SessionCredential session) {
        String issuerArn = session.getIssuerArn();
        return AwsArnShapes.isAccountRoot(issuerArn);
    }

    /**
     * The IAM user whose key minted the session, found by its user ID, which the IAM User Guide says a rename keeps
     * ("The unique ID for the user remains the same"): so the session goes on acting as a user renamed since, as the
     * user's access keys do, and as nobody once the user is deleted, even when another takes its name. The name the
     * issuer ARN holds is read first, since a user is seldom renamed.
     */
    private Optional<IamUser> issuingUser(SessionCredential session) {
        String issuerArn = session.getIssuerArn();
        String issuerUserId = session.getIssuerUserId();
        if (issuerArn == null || issuerUserId == null) {
            return Optional.empty();
        }
        AwsArnUtils.Arn issuer = AwsArnUtils.parse(issuerArn);
        String accountId = issuer.accountId();
        String userName = issuer.resourceId();
        Optional<IamUser> named = users instanceof AccountAwareStorageBackend<IamUser> aware
                ? aware.getForAccount(accountId, userName)
                : users.get(userName);
        return named.filter(candidate -> issuerUserId.equals(candidate.getUserId()))
                .or(() -> AccountAwareStorageBackend.scanInAccount(users, accountId, key -> true).stream()
                        .filter(candidate -> issuerUserId.equals(candidate.getUserId()))
                        .findFirst());
    }

    /**
     * The sentence a {@code GetSessionToken} session is refused with for an operation its
     * credentials cannot reach, whatever its policies allow, and empty for every other credential.
     * AWS limits them twice over (STS API Reference, GetSessionToken, "Permissions"): "You cannot
     * call any IAM API operations unless MFA authentication information is included in the
     * request", and "You cannot call any AWS STS API except AssumeRole, GetCallerIdentity,
     * GetScopedCredentials, GetWebIdentityToken, or GetDelegatedAccessToken." Both are read from the
     * vendored reference ({@link StsRequestShapes#sessionLimit}).
     *
     * <p>The MFA half reads the device the session was minted behind rather than this request,
     * which is where AWS puts it: such credentials reach IAM "only if you include MFA information
     * in the request for credentials". The STS half is not conditioned on a device, the reference
     * publishing the two bullets apart, so the STS operations it names are reachable either way
     * and no other STS operation is.
     *
     * <p>Asked only about the two namespaces it can refuse, so no request on another service pays
     * for the session read. An operation the reference has called with long-term credentials alone,
     * as "You must call the GetFederationToken operation using the long-term security credentials of
     * an IAM user" has it, is refused to every temporary credential, and by the operation itself with
     * the same sentence where nothing enforces IAM.
     */
    public Optional<String> sessionTokenRefusal(String accessKeyId, String action) {
        if (action == null || !isTemporaryAccessKey(accessKeyId)) {
            return Optional.empty();
        }
        int namespaceEnd = action.indexOf(':');
        if (namespaceEnd <= 0) {
            return Optional.empty();
        }
        String namespace = action.substring(0, namespaceEnd);
        String operation = action.substring(namespaceEnd + 1);
        StsRequestShapes.SessionNamespaces namespaces = StsRequestShapes.sessionNamespaces();
        boolean iamAction = namespaces.iam().equals(namespace);
        if (!iamAction && !namespaces.sts().equals(namespace)) {
            return Optional.empty();
        }
        if (!iamAction && StsRequestShapes.longTermCaller(operation)) {
            return Optional.of(sessionCredentialRefusal(operation));
        }
        StsRequestShapes.SessionLimit limit = StsRequestShapes.sessionLimit("GetSessionToken");
        if (!iamAction && limit.stsOperations().contains(operation)) {
            return Optional.empty();
        }
        Optional<SessionCredential> session = findSessionForCallerContext(accessKeyId)
                .filter(IamService::isSessionTokenSession);
        if (session.isEmpty()
                || (iamAction && limit.iamWithMfa() && session.get().getMfaAuthenticatedAt() != null)) {
            return Optional.empty();
        }
        return Optional.of(iamAction
                ? sessionCredentialRefusal(operation) + WITHOUT_MFA_INFORMATION
                : sessionCredentialRefusal(operation));
    }

    /**
     * What Floci refuses a session credential an operation does not take with. AWS publishes no
     * sentence for any of these, and they are one rule: an operation a session token cannot reach,
     * whether that is {@code GetSessionToken} itself, {@code GetFederationToken}, or another the
     * reference keeps from it.
     */
    public static String sessionCredentialRefusal(String operation) {
        return "Cannot call " + operation + " with session credentials";
    }

    /**
     * A session {@code GetSessionToken} minted, which acts as the identity whose long-term key
     * minted it: nothing in the role ARN slot, so neither a role session nor the federated user
     * {@code GetFederationToken} writes there, no delegation approver, and not one Floci minted
     * for a presigned URL of its own.
     */
    private static boolean isSessionTokenSession(SessionCredential session) {
        return session.getDelegatedApproverArn() == null
                && session.getRoleArn() == null
                && session.getPresignedAction() == null;
    }

    /**
     * GetSessionToken credentials have the permissions of the identity that minted them: an IAM
     * user's own policies and boundary, or the account root's, which the enforcement filter still
     * bounds by the account's service control policies.
     */
    private CallerContext sessionTokenContext(SessionCredential session) {
        if (issuedByRoot(session)) {
            return CallerContext.of(List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY));
        }
        return issuingUser(session)
                .map(user -> new CallerContext(userIdentityPolicies(user.getUserName()), null,
                        resolveUserBoundaryDocument(user.getUserName())))
                .orElse(CallerContext.of(List.of()));
    }

    /**
     * GetFederationToken credentials grant nothing without a session policy. With one, they grant
     * the intersection of that policy and the permissions of the identity that minted them, never
     * those of a role.
     *
     * <p>Without one, inline or managed, the session still answers to its issuer's explicit denies. A resource policy
     * that names the federated user grants to the session directly, past any implicit deny in an
     * identity policy, boundary or session policy, but not past an explicit one (IAM User Guide,
     * "Resource-based policies for AWS STS federated user principal sessions"). So the session
     * carries only the Deny statements of its user's policies and boundary.
     */
    private CallerContext federatedUserContext(SessionCredential session) {
        String sessionPolicy = session.getSessionPolicyDocument();
        List<String> managed = managedSessionPolicies(session);
        if ((sessionPolicy == null || sessionPolicy.isBlank()) && managed.isEmpty()) {
            return issuingUser(session)
                    .map(user -> CallerContext.of(List.of(denyStatementsOf(user.getUserName()))))
                    .orElse(CallerContext.of(List.of()));
        }
        if (issuedByRoot(session)) {
            return new CallerContext(List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY), sessionPolicy, null)
                    .withManagedSessionPolicies(managed);
        }
        return issuingUser(session)
                .map(user -> new CallerContext(collectUserPolicies(user.getUserName()), sessionPolicy,
                        resolveUserBoundaryDocument(user.getUserName())).withManagedSessionPolicies(managed))
                .orElse(CallerContext.of(List.of()));
    }

    /**
     * The document of each managed session policy {@code session} was made with: the policy's default version now. An
     * ARN that named no policy then, or one deleted since, allows nothing, and so still restricts the session, also
     * once another policy has the ARN. A policy managed by AWS is known by its ARN alone: it is never deleted, and
     * Floci gives it a new ID at each start.
     */
    private List<String> managedSessionPolicies(SessionCredential session) {
        return session.getManagedSessionPolicyArns().stream()
                .map(arn -> managedSessionPolicy(session, arn)
                        .filter(policy -> AwsManagedPolicies.isManagedPolicyArn(arn)
                                || session.getManagedSessionPolicyIds().contains(policy.getPolicyId()))
                        .map(IamPolicy::getDefaultDocument).orElse(ALLOWS_NOTHING))
                .toList();
    }

    /** The policy {@code arn} names, one managed by AWS or one of the account of the session's role or user. */
    private Optional<IamPolicy> managedSessionPolicy(SessionCredential session, String arn) {
        return managedPolicyOf(session.getRoleArn(), arn);
    }

    /**
     * Whether {@code arn} names a policy a session of the role or user {@code ownerArn} can be given as a managed
     * session policy: one managed by AWS, or one of that role's or user's account, "The policies must exist in the
     * same account as the role." A null {@code ownerArn} is the caller's account.
     */
    boolean managedSessionPolicyExists(String ownerArn, String arn) {
        return managedPolicyOf(ownerArn, arn).isPresent();
    }

    private Optional<IamPolicy> managedPolicyOf(String ownerArn, String arn) {
        return AwsManagedPolicies.isManagedPolicyArn(arn) ? resolvePolicy(arn)
                : AccountAwareStorageBackend.readInAccount(policies,
                        AwsArnUtils.accountOrDefault(ownerArn, regionResolver.getAccountId()), arn);
    }

    /** The policy of {@link FederatedUserLimits}. */
    private static String federatedUserLimits() {
        Set<String> reached = StsRequestShapes.sessionLimit("GetFederationToken").stsOperations();
        ArrayNode actions = POLICY_MAPPER.createArrayNode();
        QueryServiceModels.operations("iam").stream().sorted().forEach(operation -> actions.add("iam:" + operation));
        QueryServiceModels.operations("sts").stream().filter(operation -> !reached.contains(operation)).sorted()
                .forEach(operation -> actions.add("sts:" + operation));
        ObjectNode deny = POLICY_MAPPER.createObjectNode();
        deny.put("Effect", "Deny");
        deny.set("Action", actions);
        deny.put("Resource", "*");
        ObjectNode policy = POLICY_MAPPER.createObjectNode();
        policy.put("Version", "2012-10-17");
        policy.set("Statement", POLICY_MAPPER.createArrayNode().add(deny));
        return policy.toString();
    }

    /** Adds the IAM and STS limits that bind a federated session on top of whatever it is granted. */
    private static CallerContext withFederatedUserLimits(CallerContext context) {
        List<String> identityPolicies = context.identityPolicies() == null
                ? new ArrayList<>() : new ArrayList<>(context.identityPolicies());
        identityPolicies.add(FederatedUserLimits.POLICY);
        return new CallerContext(identityPolicies, context.sessionPolicyDocument(), context.boundaryPolicyDocument())
                .withManagedSessionPolicies(context.managedSessionPolicyDocuments());
    }

    /**
     * Delegated credentials carry the permissions of the identity that approved the request,
     * within the request's permission policy wherever it holds one. AWS renders that policy from
     * the partner's registered template, which no API registers here, so the approver's own
     * permissions are the whole of the bound today, which is also how the user guide reads it: "if
     * you don't have access to the requested services and actions, the product provider does not
     * receive these permissions when you approve the request". An approver that no longer exists
     * hands over nothing.
     */
    private CallerContext delegatedApproverContext(SessionCredential session) {
        String approverArn = session.getDelegatedApproverArn();
        String sessionPolicy = session.getSessionPolicyDocument();
        if (isAccountRootArn(approverArn)) {
            return new CallerContext(List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY), sessionPolicy, null);
        }
        Optional<IamUser> approver = delegatedApproverUser(approverArn);
        if (approver.isPresent()) {
            return new CallerContext(userIdentityPolicies(approver.get().getUserName()), sessionPolicy,
                    resolveUserBoundaryDocument(approver.get().getUserName()));
        }
        return delegatedApproverRole(approverArn)
                .map(role -> new CallerContext(collectRolePolicies(role.getArn()), sessionPolicy,
                        resolveRoleBoundaryDocument(role.getArn())))
                .orElse(CallerContext.of(List.of()));
    }

    /**
     * The identity delegated credentials report, read off the approver ARN the request recorded:
     * an IAM user answers as itself, with the {@code aws:username} only a user has, an account
     * root as the account, and a role as the role session that approved the request, with that
     * session's {@code aws:userid}. It is the same ARN GetDelegatedAccessToken answered as its
     * {@code AssumedPrincipal}.
     */
    private Optional<CallerArns> delegatedApproverArns(SessionCredential session) {
        String approverArn = session.getDelegatedApproverArn();
        if (isAccountRootArn(approverArn)) {
            return Optional.of(CallerArns.accountRoot(approverArn,
                    AwsArnUtils.accountOrDefault(approverArn, regionResolver.getAccountId())));
        }
        Optional<IamUser> approver = delegatedApproverUser(approverArn);
        if (approver.isPresent()) {
            return Optional.of(callerForUser(approver.get()));
        }
        return delegatedApproverRole(approverArn)
                .map(role -> new CallerArns(approverArn, role.getArn(), CallerArns.TYPE_ASSUMED_ROLE,
                        delegatedApproverRoleUserId(role, approverArn), null,
                        role.getPermissionsBoundaryArn() != null, role.getTags()));
    }

    /** The {@code aws:userid} of delegated credentials: the approver's, in the approver's shape. */
    private Optional<String> delegatedApproverUserId(String approverArn) {
        if (isAccountRootArn(approverArn)) {
            return Optional.of(AwsArnUtils.accountOrDefault(approverArn, regionResolver.getAccountId()));
        }
        Optional<IamUser> user = delegatedApproverUser(approverArn);
        if (user.isPresent()) {
            return user.map(IamUser::getUserId);
        }
        return delegatedApproverRole(approverArn).map(role -> delegatedApproverRoleUserId(role, approverArn));
    }

    /**
     * The {@code aws:userid} of a role that approved a delegation request: "role-id:caller-specified-role-name"
     * for the role session that accepted it, whose name is the last segment of its assumed-role ARN, and
     * the role's ID alone for an approver ARN that names the role itself, which carries no session name.
     * The temporary delegation guide's example of a delegated action records it the same way, its
     * {@code principalId} "AIDACKCEVSQ6C2EXAMPLE:Role-Session-Name" for the session
     * "assumed-role/Role-Name/Role-Session-Name".
     */
    private static String delegatedApproverRoleUserId(IamRole role, String approverArn) {
        String resource = AwsArnUtils.parse(approverArn).resource();
        return resource.startsWith(ASSUMED_ROLE_PREFIX)
                ? role.getRoleId() + ":" + resource.substring(resource.lastIndexOf('/') + 1)
                : role.getRoleId();
    }

    /** The IAM user an approver ARN names, and only where it names one at all. */
    private Optional<IamUser> delegatedApproverUser(String approverArn) {
        return approverArn != null && AwsArnUtils.parse(approverArn).resource().startsWith("user/")
                ? userFromArnOrName(approverArn) : Optional.empty();
    }

    /**
     * The role an approver ARN names, whether it names the role itself or a session assumed from
     * it. An assumed-role ARN carries the role's name in the middle of its resource, the last
     * segment being the session's name, so a lookup by last segment would miss the role entirely.
     */
    private Optional<IamRole> delegatedApproverRole(String approverArn) {
        if (approverArn == null) {
            return Optional.empty();
        }
        String resource = AwsArnUtils.parse(approverArn).resource();
        if (resource.startsWith(ASSUMED_ROLE_PREFIX)) {
            String[] parts = resource.split("/");
            return parts.length < 2 ? Optional.empty()
                    : findRole(AwsArnUtils.accountOrDefault(approverArn, regionResolver.getAccountId()), parts[1]);
        }
        return resource.startsWith("role/") ? roleFromArnOrName(approverArn) : Optional.empty();
    }

    /** Whether an ARN names an account root, the one principal whose resource is a bare word. */
    private static boolean isAccountRootArn(String arn) {
        return AwsArnShapes.isAccountRoot(arn);
    }

    /**
     * One policy document holding only the Deny statements of a user's policies and boundary. A
     * statement is a Deny when its {@code Effect} is that word as written, which is the reading
     * the policy evaluator makes of the same element.
     */
    private String denyStatementsOf(String userName) {
        List<String> documents = new ArrayList<>();
        List<String> userPolicies = collectUserPolicies(userName);
        if (userPolicies != null) {
            documents.addAll(userPolicies);
        }
        String boundary = resolveUserBoundaryDocument(userName);
        if (boundary != null) {
            documents.add(boundary);
        }
        ArrayNode denies = POLICY_MAPPER.createArrayNode();
        for (String document : documents) {
            try {
                JsonNode statements = POLICY_MAPPER.readTree(document).path("Statement");
                for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
                    if ("Deny".equals(JsonNodes.asText(statement.path("Effect")))) {
                        denies.add(statement);
                    }
                }
            } catch (JacksonException e) {
                LOG.warnv("Skipping an unparseable policy of user {0}: {1}", userName, e.getMessage());
            }
        }
        ObjectNode policy = POLICY_MAPPER.createObjectNode();
        policy.put("Version", "2012-10-17");
        policy.set("Statement", denies);
        return policy.toString();
    }

    /**
     * Resolves the full caller context for the given access key, including identity policies,
     * optional session policy, and optional permission boundary.
     *
     * <p>Returns {@code null} if the access key is unknown (bypass — backward-compatible).
     */
    public CallerContext resolveCallerContext(String accessKeyId) {
        return resolveCallerContext(accessKeyId, clock.instant());
    }

    /**
     * {@link #resolveCallerContext(String)} as of {@code now}. Enforcement passes the moment it
     * asked {@link #isExpiredSession} about, so a session that expires between the two calls is
     * neither deleted here nor then answered as a key that exists nowhere.
     */
    public CallerContext resolveCallerContext(String accessKeyId, Instant now) {
        // Check user access keys, and long-term API keys
        Optional<String> keyUser = longTermKeyUser(accessKeyId);
        if (keyUser.isPresent()) {
            String userName = keyUser.get();
            List<String> identityPolicies = userIdentityPolicies(userName);
            String boundaryDoc = resolveUserBoundaryDocument(userName);
            return new CallerContext(identityPolicies, null, boundaryDoc);
        }

        // Check assumed-role sessions. These can be stored under the account that minted the
        // session, while request routing for temporary credentials uses the role's account.
        Optional<SessionCredential> sessionOpt = findSessionForCallerContext(accessKeyId);
        if (sessionOpt.isPresent()) {
            SessionCredential session = sessionOpt.get();
            if (isExpired(session, now)) {
                deleteSession(accessKeyId, session);
                return null; // expired — unknown key → bypass
            }
            return sessionContext(session);
        }

        // Unknown key — bypass
        return null;
    }

    /**
     * The policies a session's credentials act under, read from what IAM holds now for the identity it was minted for;
     * null for a session they cannot be mapped to, which enforcement lets act unchecked.
     */
    private CallerContext sessionContext(SessionCredential session) {
        if (session.getDelegatedApproverArn() != null) {
            return delegatedApproverContext(session);
        }
        if (isFederatedUserSession(session)) {
            return withFederatedUserLimits(federatedUserContext(session));
        }
        if (session.getRoleArn() == null && session.getPresignedAction() != null) {
            // A locally minted identity session can carry a restrictive session policy.
            return session.getSessionPolicyDocument() == null ? null
                    : new CallerContext(List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY),
                            session.getSessionPolicyDocument(), null);
        }
        if (isSessionTokenSession(session)) {
            return sessionTokenContext(session);
        }
        if (isAccountRootArn(session.getRoleArn())) {
            // A privileged session (AssumeRoot) acts as the member account's root user, which
            // no identity policy grants and none denies: collecting role policies for a root
            // ARN finds none, which would refuse everything. What scopes it is its task
            // policy, and the five AWS publishes for the purpose carry Deny statements only,
            // so it is read beside the root's own allow-all rather than as a session policy,
            // where an intersection with nothing to allow would refuse everything too.
            return new CallerContext(session.getSessionPolicyDocument() == null
                    ? List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY)
                    : List.of(SCOPED_IDENTITY_SESSION_BASE_POLICY, session.getSessionPolicyDocument()),
                    null, null);
        }
        // A session that claimed a delegation request is recorded as its owner under its own
        // assumed-role ARN, AssociateDelegationRequest storing "the ARN of the current calling
        // identity", so the owner grant is looked up by that ARN and not by the role's.
        String sessionAccount = AwsArnUtils.accountOrDefault(session.getRoleArn(),
                regionResolver.getAccountId());
        List<String> identityPolicies = withDelegationOwnerGrant(
                collectRolePolicies(session.getRoleArn()), sessionAccount,
                assumedRoleSessionArn(session, session.getRoleArn()));
        String boundaryDoc = resolveRoleBoundaryDocument(session.getRoleArn());
        return new CallerContext(identityPolicies, session.getSessionPolicyDocument(), boundaryDoc)
                .withManagedSessionPolicies(managedSessionPolicies(session));
    }

    /**
     * The identity the credential {@code accessKeyId} acts as, held for a token issued on a request it signed, so the
     * token's uses can be decided on that identity's policies after the credential's session has ended
     * ({@link #tokenCreatorNow}). A credential enforcement lets act unchecked, as it maps it to no policies, gives
     * {@link TokenCreator#unchecked()}; one IAM does not know, or whose session has expired, gives nothing.
     */
    public Optional<TokenCreator> tokenCreator(String accessKeyId, Instant now) {
        if (resolveCallerContext(accessKeyId, now) == null) {
            return isKnownAccessKey(accessKeyId) ? Optional.of(TokenCreator.unchecked()) : Optional.empty();
        }
        Optional<CallerArns> caller = resolveCallerArns(accessKeyId);
        if (caller.isEmpty()) {
            return Optional.empty();
        }
        String accountId = regionResolver.getAccountId();
        if (longTermKeyUser(accessKeyId).isPresent()) {
            return Optional.of(new TokenCreator(caller.get(), accountId, null));
        }
        return findSessionForCallerContext(accessKeyId)
                .map(session -> new TokenCreator(caller.get(), accountId, session));
    }

    /**
     * A token's creator as a use of the token is decided on: the caller with the attributes it has at that use, its
     * identity's tags, organization and permissions boundary and its session's MFA age, and the policies it acts under.
     */
    public record TokenCreatorNow(CallerArns caller, CallerContext context) {
    }

    /**
     * The checked {@code creator} of a token as it is now, read in the account its request ran as: an account root
     * with its implicit allow, the user whose long-term key signed for the token with its current policies, or the
     * identity its session was minted for, whether or not the session is still live. Nothing for an identity IAM no
     * longer holds, which the token then stands for no longer: a user deleted since or replaced by another of the same
     * name, and for a session the role it assumed, the user that minted it or the identity that approved it. A user is
     * found by its user ID, so a token goes on standing for a user renamed since, as the user's access keys do.
     */
    public Optional<TokenCreatorNow> tokenCreatorNow(TokenCreator creator) {
        CallerArns issued = creator.caller();
        return RequestScopes.callAs(creator.accountId(), () -> {
            SessionCredential session = creator.session();
            if (session != null) {
                CallerContext context = sessionIdentityHeld(session) ? sessionContext(session) : null;
                return context == null ? Optional.<TokenCreatorNow>empty() : sessionCaller(session)
                        .map(caller -> new TokenCreatorNow(inOwnOrganization(caller), context));
            }
            if (CallerArns.TYPE_ACCOUNT.equals(issued.principalType())) {
                return Optional.of(new TokenCreatorNow(inOwnOrganization(issued), CallerContext.accountRoot()));
            }
            return resourcesInCurrentAccount(users).filter(user -> user.getUserId().equals(issued.userId())).findFirst()
                    .map(user -> new TokenCreatorNow(inOwnOrganization(callerForUser(user)),
                            new CallerContext(userIdentityPolicies(user.getArn()), null,
                                    resolveUserBoundaryDocument(user.getArn()))));
        });
    }

    /**
     * Whether IAM still holds the identity a session was minted for: the identity that approved its delegation, the
     * user that minted it, or the role it assumed, as the role it was then (a role deleted and created again under the
     * same name has another ID). A session an account root minted, or one Floci mints for its own use, has none to
     * lose.
     */
    private boolean sessionIdentityHeld(SessionCredential session) {
        String approverArn = session.getDelegatedApproverArn();
        if (approverArn != null) {
            return isAccountRootArn(approverArn) || delegatedApproverUser(approverArn).isPresent()
                    || delegatedApproverRole(approverArn).isPresent();
        }
        String roleArn = session.getRoleArn();
        if (isFederatedUserSession(session) || isSessionTokenSession(session)) {
            return issuedByRoot(session) || issuingUser(session).isPresent();
        }
        if (roleArn == null || isAccountRootArn(roleArn)) {
            return true;
        }
        return roleFromArnOrName(roleArn).filter(role -> assumedAs(session, role)).isPresent();
    }

    /** Whether {@code role} is the one {@code session} assumed, by the role ID the session recorded where it did. */
    private static boolean assumedAs(SessionCredential session, IamRole role) {
        String assumedRoleId = session.getAssumedRoleId();
        if (assumedRoleId != null) {
            return assumedRoleId.equals(role.getRoleId()) || assumedRoleId.startsWith(role.getRoleId() + ":");
        }
        return session.getEc2RoleId() == null || session.getEc2RoleId().equals(role.getRoleId());
    }

    /**
     * True when this access key exists anywhere in the emulator: an IAM user's long-term key in
     * any account, or a session credential.
     *
     * <p>{@link #resolveCallerContext} returns null both for a key that does not exist and for a
     * key it cannot map to policies (a session carrying no role ARN). Only the first of those is
     * an unauthenticated caller, so enforcement needs to tell them apart. The lookup spans every
     * account deliberately: a key belonging to another account is a real credential, and denying
     * it here would be a false rejection rather than a closed hole.
     *
     * <p>An inactive key counts too. {@link #registerIssuedSession} relies on that, so a session
     * minted with an inactive key has no issuer rather than acting as the account root, and
     * enforcement refuses the key itself through {@link #isInactiveAccessKey}.
     */
    public boolean isKnownAccessKey(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return false;
        }
        if (findSessionForCallerContext(accessKeyId).isPresent()) {
            return true;
        }
        if (accessKeys.get(accessKeyId).isPresent()) {
            return true;
        }
        return accessKeys instanceof AccountAwareStorageBackend<AccessKey> aware
                && !aware.scanAllAccountEntries(accessKeyId::equals).isEmpty();
    }

    /**
     * True when this is an IAM user's long-term access key, in any account, that is not Active. An
     * inactive key can't be used for API calls (IAM User Guide, "Manage access keys for IAM
     * users"), so enforcement refuses it as it refuses a key that exists nowhere, rather than
     * letting {@link #isKnownAccessKey}, which counts it as a credential, wave it through.
     */
    public boolean isInactiveAccessKey(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank() || isTemporaryAccessKey(accessKeyId)) {
            return false;
        }
        // Routing sends an active key to its own account, so the usual case is answered here
        // without scanning the others. An inactive key lands in the default account instead.
        Optional<AccessKey> routed = accessKeys.get(accessKeyId);
        if (routed.isPresent()) {
            return !"Active".equals(routed.get().getStatus());
        }
        return accessKeys instanceof AccountAwareStorageBackend<AccessKey> aware
                && aware.scanAllAccountEntries(accessKeyId::equals).stream()
                        .anyMatch(entry -> !"Active".equals(entry.value().getStatus()));
    }

    /**
     * True when this temporary access key belongs to a session that had expired by {@code now} but
     * is still stored. AWS answers its use with {@code ExpiredTokenException} rather than as a key
     * it does not know, so enforcement asks before {@link #resolveCallerContext(String, Instant)},
     * which deletes such a session and leaves nothing to tell the two apart.
     */
    public boolean isExpiredSession(String accessKeyId, Instant now) {
        if (!isTemporaryAccessKey(accessKeyId)) {
            return false;
        }
        return findSessionForCallerContext(accessKeyId)
                .filter(session -> isExpired(session, now))
                .isPresent();
    }

    private Optional<SessionCredential> findSessionForCallerContext(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return Optional.empty();
        }
        Optional<SessionCredential> session = sessions.get(accessKeyId);
        if (session.isPresent()) {
            return session.filter(stored -> !isOrphanedIssuedSession(stored));
        }
        if (!isTemporaryAccessKey(accessKeyId)) {
            return Optional.empty();
        }
        return findSessionAnyAccount(accessKeyId);
    }

    /**
     * Collects all identity-based policy documents applicable to the caller identified
     * by {@code accessKeyId}.
     *
     * <p>Returns {@code null} if the access key is unknown (bypass — backward-compatible).
     * Returns an empty list if the key is known but has no policies attached (implicit deny).
     *
     * <p>Order: inline policies first, then attached managed policies.
     */
    public List<String> resolveCallerPolicies(String accessKeyId) {
        CallerContext ctx = resolveCallerContext(accessKeyId);
        return ctx == null ? null : ctx.identityPolicies();
    }

    /**
     * The caller's own ARN alone. It reads the credential without the organization its account
     * belongs to: nothing here fills a request context, so no key is owed, and the lookup that
     * would answer one is not spent.
     */
    public Optional<String> resolveCallerArn(String accessKeyId) {
        return callerArnsOf(accessKeyId).map(CallerArns::callerArn);
    }

    /**
     * The two ARNs a caller's access key stands for, read from one lookup of the key.
     *
     * @param callerArn     the identity the caller acts as: the user's ARN, or for a role session
     *                      its {@code assumed-role} session ARN, as {@link #resolveCallerArn}
     *                      returns it
     * @param principalArn  the request's {@code aws:PrincipalArn}: the user's ARN, or for a role
     *                      session the ARN of the role that was assumed, path included
     * @param principalType the request's {@code aws:PrincipalType}
     * @param userId        the request's {@code aws:userid}, in the shape the guide gives for this
     *                      kind of principal, or null when it publishes none
     * @param userName      the request's {@code aws:username}, which only an IAM user has
     * @param permissionsBoundary whether a permissions boundary is attached to the user, or to the
     *                      role a session assumed, which a Deny's {@code NotPrincipal} never spares
     * @param principalTags the tags this request publishes, snapshotted for it: the stored user's
     *                      or assumed role's, with the session tags its credentials were minted
     *                      with over them
     * @param sessionMfa    what the credentials the request was signed with say about multi-factor
     *                      authentication, or null when they publish neither key
     * @param organization  the organization the principal's account belongs to, whose three keys go
     *                      onto the context beside the ones above, or null when the account is in
     *                      none and when Organizations is not deployed
     * @param tokenIssueTime the request's {@code aws:TokenIssueTime}: when the temporary credentials
     *                      the caller signed with were issued, or null for long-term credentials
     */
    public record CallerArns(String callerArn, String principalArn, String principalType,
                             String userId, String userName, boolean permissionsBoundary,
                             Map<String, String> principalTags, SessionMfa sessionMfa,
                             PrincipalOrganization.OrganizationContext organization,
                             Instant tokenIssueTime, Map<String, String> carriedKeys,
                             Map<String, List<String>> webIdentityKeys) {

        public CallerArns {
            principalTags = Map.copyOf(principalTags);
            carriedKeys = carriedKeys == null ? Map.of() : Map.copyOf(carriedKeys);
            webIdentityKeys = webIdentityKeys == null ? Map.of() : Map.copyOf(webIdentityKeys);
        }

        /** A caller no web identity token vouches for. */
        public CallerArns(String callerArn, String principalArn, String principalType,
                          String userId, String userName, boolean permissionsBoundary,
                          Map<String, String> principalTags, SessionMfa sessionMfa,
                          PrincipalOrganization.OrganizationContext organization, Instant tokenIssueTime,
                          Map<String, String> carriedKeys) {
            this(callerArn, principalArn, principalType, userId, userName, permissionsBoundary, principalTags,
                    sessionMfa, organization, tokenIssueTime, carriedKeys, Map.of());
        }

        /** A caller carrying no value a session was minted with, which every caller but a session's is. */
        public CallerArns(String callerArn, String principalArn, String principalType,
                          String userId, String userName, boolean permissionsBoundary,
                          Map<String, String> principalTags, SessionMfa sessionMfa,
                          PrincipalOrganization.OrganizationContext organization, Instant tokenIssueTime) {
            this(callerArn, principalArn, principalType, userId, userName, permissionsBoundary, principalTags,
                    sessionMfa, organization, tokenIssueTime, Map.of());
        }

        /** A caller whose account's organization has not been read, which every unresolved site gives. */
        public CallerArns(String callerArn, String principalArn, String principalType,
                          String userId, String userName, boolean permissionsBoundary,
                          Map<String, String> principalTags, SessionMfa sessionMfa) {
            this(callerArn, principalArn, principalType, userId, userName, permissionsBoundary,
                    principalTags, sessionMfa, null, null);
        }

        /**
         * What the credentials a request was signed with say about multi-factor authentication.
         * {@code present} is the value of {@code aws:MultiFactorAuthPresent}, and
         * {@code authAgeSeconds} is {@code aws:MultiFactorAuthAge}, meaningful only when the
         * device was used. A null {@code SessionMfa} says the credentials publish neither key,
         * which the guide gives long-term keys: "The aws:MultiFactorAuthPresent key is not present
         * when an API or CLI command is called with long-term credentials, such as user access key
         * pairs."
         */
        public record SessionMfa(boolean present, long authAgeSeconds) {
        }

        /**
         * A caller signing with long-term credentials, whose credentials say nothing about MFA and
         * carry no {@code aws:TokenIssueTime}.
         */
        public CallerArns(String callerArn, String principalArn, String principalType,
                          String userId, String userName, boolean permissionsBoundary,
                          Map<String, String> principalTags) {
            this(callerArn, principalArn, principalType, userId, userName, permissionsBoundary,
                    principalTags, null, null, null);
        }

        /** Copy of this caller with what the session it signed with says about MFA. */
        public CallerArns withSessionMfa(SessionMfa mfa) {
            return new CallerArns(callerArn, principalArn, principalType, userId, userName,
                    permissionsBoundary, principalTags, mfa, organization, tokenIssueTime, carriedKeys,
                    webIdentityKeys);
        }

        /**
         * Copy of this caller in the organization its account belongs to, or this caller unchanged
         * when it is in none: the keys are absent for a principal outside an organization, which
         * is what the published availability of all three says.
         */
        public CallerArns withOrganization(PrincipalOrganization.OrganizationContext context) {
            return context == null ? this : new CallerArns(callerArn, principalArn, principalType,
                    userId, userName, permissionsBoundary, principalTags, sessionMfa, context,
                    tokenIssueTime, carriedKeys, webIdentityKeys);
        }

        /** The same caller, signing with temporary credentials issued at {@code issuedAt}. */
        public CallerArns withTokenIssueTime(Instant issuedAt) {
            return new CallerArns(callerArn, principalArn, principalType, userId, userName,
                    permissionsBoundary, principalTags, sessionMfa, organization, issuedAt, carriedKeys,
                    webIdentityKeys);
        }

        /**
         * The same caller, carrying the values its session was minted with under the global keys they are carried as
         * ({@link SessionCredential#getCarriedKeys}).
         */
        public CallerArns withCarriedKeys(Map<String, String> keys) {
            return new CallerArns(callerArn, principalArn, principalType, userId, userName,
                    permissionsBoundary, principalTags, sessionMfa, organization, tokenIssueTime, keys,
                    webIdentityKeys);
        }

        /** The same caller, on a session opened by a web identity token with these keys. */
        public CallerArns withWebIdentityKeys(Map<String, List<String>> keys) {
            return new CallerArns(callerArn, principalArn, principalType, userId, userName,
                    permissionsBoundary, principalTags, sessionMfa, organization, tokenIssueTime, carriedKeys, keys);
        }

        /**
         * The ARN of the IAM user or role this caller is, a role's for one of its sessions: a principal an access entry
         * can name. Null for another caller, an account's root say.
         */
        public String userOrRoleArn() {
            return TYPE_USER.equals(principalType) || TYPE_ASSUMED_ROLE.equals(principalType) ? principalArn : null;
        }

        /** A caller without stored principal tags, including account-root and federated identities. */
        public CallerArns(String callerArn, String principalArn, String principalType, String userId,
                          String userName, boolean permissionsBoundary) {
            this(callerArn, principalArn, principalType, userId, userName, permissionsBoundary, Map.of());
        }

        /**
         * The {@code aws:PrincipalType} values, generated from the {@code aws:PrincipalType} column
         * of the IAM User Guide's principal key values table, each from the row of its principal.
         */
        public static final String TYPE_ACCOUNT = IamGlobalConditionKeys.principalType("AWS account root user");
        public static final String TYPE_USER = IamGlobalConditionKeys.principalType("IAM user");
        public static final String TYPE_FEDERATED_USER =
                IamGlobalConditionKeys.principalType("AWS STS federated user principal");
        public static final String TYPE_ASSUMED_ROLE = IamGlobalConditionKeys.principalType("Assumed role");

        /** The two ARNs alone, for a caller whose principal keys the site cannot derive. */
        public CallerArns(String callerArn, String principalArn) {
            this(callerArn, principalArn, null, null, null);
        }

        /**
         * Floci's account-root principal, for a credential that names no IAM identity. The
         * guide's principal key values give the root user the account id as its
         * {@code aws:userid}, {@code Account} as its {@code aws:PrincipalType} and no
         * {@code aws:username}.
         */
        public static CallerArns accountRoot(String rootArn, String accountId) {
            return new CallerArns(rootArn, rootArn, TYPE_ACCOUNT, accountId, null);
        }

        /** A caller with no permissions boundary attached. */
        public CallerArns(String callerArn, String principalArn, String principalType, String userId,
                          String userName) {
            this(callerArn, principalArn, principalType, userId, userName, false);
        }

        /**
         * Writes the condition keys that say who is calling onto a request context, so every
         * context a request is evaluated against sees the same principal: the enforcement
         * filter's, one per resource the request names, and the one S3 builds when it evaluates a
         * bucket policy itself.
         *
         * <p>The three keys that name the organization the principal's account is in go on here as
         * well, through the same writer, because they describe the request the same way the keys
         * above it do: their published availability is that each is "included in the request
         * context only if the principal is a member of an organization", so a caller whose account
         * is in one carries them on every context this method fills, and a caller outside one
         * carries none of them.
         *
         * <p>{@code aws:PrincipalType} and {@code aws:userid} are published for every principal,
         * the guide saying both are "included in the request context for all requests, including
         * anonymous requests". {@code aws:username} is not: it is "always included in the request
         * context for IAM users" while "requests that are made using the AWS account root user or
         * IAM roles do not include this key", so it is only put here when the caller is a user. A
         * key left absent is what makes a policy that matches on it fail to match, which is the
         * behaviour AWS documents for a key with no value, so omitting it is the enforcement, not
         * a gap in it.
         *
         * <p>{@code aws:TokenIssueTime} follows the same rule: it is "included in the request
         * context only when the principal uses temporary credentials to make the request" and "is
         * not present in AWS CLI, AWS API, or AWS SDK requests that are made using access keys".
         *
         * <p>So do the keys a session carries a value it was minted with as, {@code aws:SourceIdentity} for its
         * source identity: "after a source identity is set, the aws:SourceIdentity key is present in all subsequent
         * requests made during the role session".
         */
        public void putPrincipalKeys(Map<String, List<String>> context) {
            IamGlobalConditionKeys.put(context, ValueSource.PRINCIPAL_ARN, List.of(principalArn));
            putMfaKeys(context);
            if (principalType != null) {
                IamGlobalConditionKeys.put(context, ValueSource.PRINCIPAL_TYPE, List.of(principalType));
            }
            if (userId != null) {
                IamGlobalConditionKeys.put(context, ValueSource.PRINCIPAL_ID, List.of(userId));
            }
            if (userName != null) {
                IamGlobalConditionKeys.put(context, ValueSource.USER_NAME, List.of(userName));
            }
            String principalTag = IamGlobalConditionKeys.tagKeyPrefix(ValueSource.PRINCIPAL_TAG);
            principalTags.forEach((key, value) -> context.put(principalTag + key, List.of(value)));
            if (organization != null) {
                organization.putOrganizationKeys(context);
            }
            if (tokenIssueTime != null) {
                IamGlobalConditionKeys.put(context, ValueSource.TOKEN_ISSUE_TIME, List.of(tokenIssueTime.toString()));
            }
            carriedKeys.forEach((key, value) -> context.put(key, List.of(value)));
            context.putAll(webIdentityKeys);
        }

        /**
         * The two MFA keys, which say something only about temporary credentials. The guide gives
         * {@code aws:MultiFactorAuthPresent} and {@code aws:MultiFactorAuthAge} the same
         * availability, "included in the request context only when the principal uses temporary
         * credentials to make the request", and is explicit that a session minted without a device
         * still carries the first one: "In these cases, the aws:MultiFactorAuthPresent key is
         * present in the request and set to a value of false." A long-term key carries neither, so
         * a statement matching on one cannot match such a request at all, which is why the guide
         * recommends {@code BoolIfExists} for a deny and warns that plain {@code Bool} on false
         * "is not a reliable way to check whether a request is authenticated using MFA".
         *
         * <p>The age is published only where there is an authentication to measure: the key counts
         * "the number of seconds since the requesting principal was authorized using MFA", so a
         * session that used no device publishes no age rather than a zero one.
         */
        private void putMfaKeys(Map<String, List<String>> context) {
            if (sessionMfa == null) {
                return;
            }
            IamGlobalConditionKeys.put(context, ValueSource.MFA_PRESENT,
                    List.of(Boolean.toString(sessionMfa.present())));
            if (sessionMfa.present()) {
                IamGlobalConditionKeys.put(context, ValueSource.MFA_AGE,
                        List.of(Long.toString(sessionMfa.authAgeSeconds())));
            }
        }
    }

    /**
     * An IAM user acting as itself, whether it signed with its own access key or with a session
     * token it minted: the guide gives this principal, and only this one, an
     * {@code aws:username}, and its {@code aws:userid} is the user's own unique id rather than
     * anything derivable from the ARN.
     */
    private static CallerArns callerForUser(IamUser user) {
        return callerForUser(user, true);
    }

    private static CallerArns callerForUser(IamUser user, boolean includeTags) {
        return new CallerArns(user.getArn(), user.getArn(), CallerArns.TYPE_USER,
                user.getUserId(), user.getUserName(), user.getPermissionsBoundaryArn() != null,
                includeTags ? user.getTags() : Map.of());
    }


    /**
     * The principal keys a policy simulation starts with, for the identity named by a
     * {@code PolicySourceArn}. The simulator does not ask a caller for these: the guide lists
     * {@code aws:PrincipalAccount}, {@code aws:PrincipalId}, {@code aws:PrincipalType},
     * {@code aws:UserId} and {@code aws:UserName} as the principal context it populates, beside
     * the organization context {@link PrincipalOrganization} answers, and says the caller provides
     * "the values for all other condition keys".
     *
     * <p>What a simulation gets here is the principal half of the request context, the same
     * {@link CallerArns#putPrincipalKeys} the enforcement filter writes, so a policy simulates the
     * way it is enforced: {@code aws:PrincipalArn}, {@code aws:PrincipalType},
     * {@code aws:username} and {@code aws:userid}, with the account and the organization added by
     * the caller of this method. The guide's {@code aws:PrincipalId} is not in that context on any
     * request path, so populating it in a simulation alone would answer for a key an enforced
     * request cannot, and it stays absent here too.
     *
     * <p>Only a user source answers here. A role named as a policy source is not a session, so
     * there is no session name to put in an {@code aws:userid} and no documented value for its
     * {@code aws:PrincipalType} in a simulation; those keys stay absent, and a policy that matches
     * on one does not match, which is what an absent key means everywhere else. The keys that
     * describe the account rather than the credential are answered for a role source as well, by
     * the caller of this method.
     */
    public Optional<CallerArns> simulationPrincipalKeys(String principalArn) {
        if (!IamActionResources.typeOfArn(principalArn).filter("user"::equals).isPresent()) {
            return Optional.empty();
        }
        // The simulator requires callers to supply tag context explicitly, even for a tagged user.
        return userFromArnOrName(principalArn).map(user -> callerForUser(user, false));
    }

    /**
     * Both of the caller's ARNs from a single lookup, so they always describe the same credential:
     * two lookups could straddle a session's expiry and answer for it only once. The caller comes
     * back in the organization its account belongs to, so every context
     * {@link CallerArns#putPrincipalKeys} fills carries the keys that name it.
     */
    public Optional<CallerArns> resolveCallerArns(String accessKeyId) {
        return callerArnsOf(accessKeyId).map(this::inOwnOrganization);
    }

    /**
     * The caller in the organization its own account belongs to. The account comes from the
     * principal ARN rather than from the request, which is the account whose policies the
     * organization's levels cap, and a principal whose ARN names none (a caller the site could not
     * resolve) is left as it is.
     *
     */
    private CallerArns inOwnOrganization(CallerArns arns) {
        String account = AwsArnUtils.accountOrDefault(arns.principalArn(), null);
        return account == null || account.isBlank()
                ? arns : arns.withOrganization(organizationContextOf(account).orElse(null));
    }

    private Optional<CallerArns> callerArnsOf(String accessKeyId) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return Optional.empty();
        }

        Optional<String> keyUser = longTermKeyUser(accessKeyId);
        if (keyUser.isPresent()) {
            return keyUser.flatMap(users::get).map(IamService::callerForUser);
        }

        Optional<SessionCredential> sessionOpt = findSessionForCallerContext(accessKeyId);
        if (sessionOpt.isPresent()) {
            SessionCredential session = sessionOpt.get();
            if (isExpired(session, clock.instant())) {
                deleteSession(accessKeyId, session);
                return Optional.empty();
            }
            return sessionCaller(session);
        }

        return Optional.empty();
    }

    /** The caller a session's credentials act as, with what they carry of their own. */
    private Optional<CallerArns> sessionCaller(SessionCredential session) {
        // Whatever identity the session resolves to, the MFA state and the issue time belong
        // to the credentials rather than to the identity, so they are attached once here
        // instead of at each of the identities below.
        CallerArns.SessionMfa mfa = sessionMfa(session);
        return callerForSession(session)
                .map(caller -> caller.withSessionMfa(mfa).withTokenIssueTime(session.getIssuedAt())
                        .withCarriedKeys(session.getCarriedKeys())
                        .withWebIdentityKeys(session.getWebIdentityKeys()));
    }

    /**
     * What the identity behind a session's credentials says about MFA, or null when the session
     * publishes neither key. A federated user is one such session: the guide's note that the keys
     * are "not present for federated identities or requests made using access keys to sign AWS
     * CLI, AWS API, or AWS SDK requests" puts GetFederationToken credentials with the long-term
     * keys rather than with the sessions that can carry a device.
     */
    private CallerArns.SessionMfa sessionMfa(SessionCredential session) {
        if (isFederatedUserSession(session)) {
            return null;
        }
        Instant authenticatedAt = session.getMfaAuthenticatedAt();
        if (authenticatedAt == null) {
            return new CallerArns.SessionMfa(false, 0);
        }
        long age = Duration.between(authenticatedAt, clock.instant()).toSeconds();
        return new CallerArns.SessionMfa(true, Math.max(0, age));
    }

    /** The identity a session's credentials act as, which is what its own fields record. */
    private Optional<CallerArns> callerForSession(SessionCredential session) {
        if (session.getDelegatedApproverArn() != null) {
            return delegatedApproverArns(session);
        }
        if (isFederatedUserSession(session)) {
            // A federated user has no aws:username at all, only the account:name userid. Its
            // principal tags are both halves the guide names: "the session principal tags include
            // the user tags and the passed session tags".
            String federatedArn = session.getRoleArn();
            return Optional.of(new CallerArns(federatedArn, federatedArn,
                    CallerArns.TYPE_FEDERATED_USER,
                    sessionUserId(session).orElse(null), null, false,
                    withSessionTags(issuingUser(session).map(IamUser::getTags).orElse(Map.of()),
                            session.getSessionTags())));
        }
        String roleArn = session.getRoleArn();
        if (roleArn == null) {
            // GetSessionToken credentials act as the identity that minted them.
            if (issuedByRoot(session)) {
                // The account root's aws:userid is the account id, and it has no
                // aws:username: the guide lists it as not present for this principal.
                String issuerArn = session.getIssuerArn();
                return Optional.of(new CallerArns(issuerArn, issuerArn,
                        CallerArns.TYPE_ACCOUNT,
                        AwsArnUtils.accountOrDefault(issuerArn, regionResolver.getAccountId()),
                        null));
            }
            return issuingUser(session).map(IamService::callerForUser);
        }
        if (isAccountRootArn(roleArn)) {
            // A privileged session (AssumeRoot) is the member account's root user, not an
            // assumed role: the ARN it reports is the root ARN it was minted for, and its
            // aws:userid is the account id, as the account root's always is.
            return Optional.of(new CallerArns(roleArn, roleArn, CallerArns.TYPE_ACCOUNT,
                    AwsArnUtils.accountOrDefault(roleArn, regionResolver.getAccountId()), null));
        }
        String sessionArn = assumedRoleSessionArn(session, roleArn);
        Optional<IamRole> role = roleFromArnOrName(roleArn);
        return Optional.of(new CallerArns(sessionArn, roleArn, CallerArns.TYPE_ASSUMED_ROLE,
                sessionUserId(session).orElse(null), null,
                role.map(IamRole::getPermissionsBoundaryArn).isPresent(),
                withSessionTags(role.map(IamRole::getTags).orElse(Map.of()), session.getSessionTags())));
    }

    /**
     * The principal tags a session's requests publish: the tags of the identity it acts as, with
     * its own session tags over them. The guide gives the order and the collision rule both. The
     * principal tags of a session "come from any new session tags, the inherited transitive
     * session tags, and the role tags", a session tag "overrides the role" tag of the same key,
     * and a new session tag replaces an existing one "regardless of character case", which is how
     * IAM compares a tag key on a user or a role as well: "tag key values for IAM users and roles
     * are not case sensitive, but case is preserved", so the session's own spelling is the one
     * published and the identity's tag of that key in any other spelling is the one dropped.
     */
    private static Map<String, String> withSessionTags(Map<String, String> identityTags,
                                                       Map<String, String> sessionTags) {
        if (sessionTags.isEmpty()) {
            return identityTags;
        }
        Set<String> replaced = sessionTags.keySet().stream()
                .map(key -> key.toLowerCase(Locale.ROOT))
                .collect(Collectors.toSet());
        Map<String, String> tags = new LinkedHashMap<>();
        identityTags.forEach((key, value) -> {
            if (!replaced.contains(key.toLowerCase(Locale.ROOT))) {
                tags.put(key, value);
            }
        });
        tags.putAll(sessionTags);
        return tags;
    }

    /**
     * The caller's {@code aws:PrincipalArn}. For an IAM user it is the user's ARN, as
     * {@link #resolveCallerArn} returns. For a role session AWS reports the ARN of the role that
     * was assumed, path included, rather than the assumed-role session ARN, which names the role
     * without its path. That is the ARN the session recorded when it was issued, read back as is:
     * looking the role up by name would hand an old session the ARN of a same-named role created
     * after it. A caller that needs the caller ARN too reads both through {@link #resolveCallerArns}.
     *
     * <p>An ARN is all it answers, so like {@link #resolveCallerArn} it leaves the organization
     * lookup to the contexts that write keys.
     */
    public Optional<String> resolvePrincipalArn(String accessKeyId) {
        return callerArnsOf(accessKeyId).map(CallerArns::principalArn);
    }

    public Optional<String> resolveCallerUserId(String accessKeyId) {
        return resolveCallerUserId(accessKeyId, null);
    }

    public Optional<String> resolveCallerUserId(String accessKeyId, String sessionToken) {
        if (accessKeyId == null || accessKeyId.isBlank()) {
            return Optional.empty();
        }

        Optional<AccessKey> akOpt = accessKeys.get(accessKeyId);
        if (akOpt.isPresent()) {
            String userName = akOpt.get().getUserName();
            return users.get(userName).map(IamUser::getUserId);
        }

        Optional<SessionCredential> sessionOpt = findSessionForCallerContext(accessKeyId);
        if (sessionOpt.isPresent()) {
            SessionCredential session = sessionOpt.get();
            if (isExpired(session, clock.instant())) {
                deleteSession(accessKeyId, session);
                return Optional.empty();
            }
            if (isTemporaryAccessKey(accessKeyId) && session.getSessionToken() != null
                    && !hasMatchingSessionToken(session, sessionToken)) {
                return Optional.empty();
            }
            return sessionUserId(session);
        }

        return Optional.empty();
    }

    /**
     * The {@code aws:userid} of a session, in the shape the IAM User Guide's principal key values
     * list gives the kind of principal that holds it. Shared with {@link #resolveCallerArns}, which
     * reports the same key for the same credential and must not derive it a second way.
     */
    /**
     * The ARN a role session acts as: the {@code assumed-role} ARN, not the role's own. It is the
     * identity its calls are recorded under, which is why a grant written for what a session owns
     * has to be looked up by this ARN rather than by the role that was assumed.
     *
     * <p>The session lives in its role's partition, as AssumeRole issued it, whatever region a
     * later call is signed for.
     */
    private String assumedRoleSessionArn(SessionCredential session, String roleArn) {
        String roleName = roleArn.contains("/") ? roleArn.substring(roleArn.lastIndexOf('/') + 1) : "UnknownRole";
        String accountId = AwsArnUtils.accountOrDefault(roleArn, regionResolver.getAccountId());
        String sessionName = session.getRoleSessionName();
        if (sessionName == null) {
            sessionName = session.getEc2InstanceId() != null
                    ? session.getEc2InstanceId() : "floci-session";
        }
        String partition = AwsArnUtils.partitionOrDefault(roleArn, regionResolver.getPartition());
        return AwsArnUtils.Arn.global(partition, "sts", accountId,
                "assumed-role/" + roleName + "/" + sessionName).toString();
    }

    private Optional<String> sessionUserId(SessionCredential session) {
        if (session.getDelegatedApproverArn() != null) {
            return delegatedApproverUserId(session.getDelegatedApproverArn());
        }
        if (isFederatedUserSession(session)) {
            // account:caller-specified-name, the aws:userid of a federated user.
            AwsArnUtils.Arn federatedUser = AwsArnUtils.parse(session.getRoleArn());
            return Optional.of(federatedUser.accountId() + ":"
                    + federatedUser.resource().substring(FEDERATED_USER_PREFIX.length()));
        }
        if (session.getRoleArn() == null) {
            Optional<IamUser> issuingUser = issuingUser(session);
            if (issuingUser.isPresent()) {
                return Optional.of(issuingUser.get().getUserId());
            }
        }
        if (session.getAssumedRoleId() != null) {
            return Optional.of(session.getAssumedRoleId());
        } else if (session.getEc2RoleId() != null && session.getEc2InstanceId() != null) {
            return Optional.of(session.getEc2RoleId() + ":" + session.getEc2InstanceId());
        } else if (session.getRoleArn() != null) {
            String roleArn = session.getRoleArn();
            String roleName = roleArn.contains("/") ? roleArn.substring(roleArn.lastIndexOf('/') + 1) : roleArn;
            String fallbackAccount = session.getOriginAccountId() != null
                    ? session.getOriginAccountId() : regionResolver.getAccountId();
            String accountId = AwsArnUtils.accountOrDefault(roleArn, fallbackAccount);
            Optional<IamRole> roleOpt = findRole(accountId, roleName);
            String roleId = roleOpt.map(IamRole::getRoleId).filter(id -> !id.isBlank()).orElse(null);
            if (roleId != null) {
                String sessionName = session.getRoleSessionName();
                if (sessionName == null || sessionName.isBlank()) {
                    if (session.getEc2InstanceId() != null) {
                        sessionName = session.getEc2InstanceId();
                    } else if (session.getEcsTaskArn() != null) {
                        String taskArn = session.getEcsTaskArn();
                        sessionName = taskArn.contains("/") ? taskArn.substring(taskArn.lastIndexOf('/') + 1) : taskArn;
                    } else {
                        sessionName = "floci-session";
                    }
                }
                return Optional.of(roleId + ":" + sessionName);
            }
        }

        return Optional.empty();
    }

    /** Temporary credentials are the ones STS mints, distinguished by the {@code ASIA} prefix. */
    public static boolean isTemporaryAccessKey(String accessKeyId) {
        return accessKeyId != null && accessKeyId.startsWith(TEMPORARY_ACCESS_KEY_PREFIX);
    }

    private void deleteSession(String accessKeyId, SessionCredential session) {
        String originAccountId = session.getOriginAccountId();
        if (originAccountId != null && !originAccountId.isBlank()
                && sessions instanceof AccountAwareStorageBackend<SessionCredential> aware) {
            aware.deleteForAccount(originAccountId, accessKeyId);
            return;
        }
        sessions.delete(accessKeyId);
    }

    public CallerContext resolvePrincipalContext(String principalArn) {
        return resolvePrincipalContext(principalArn, PolicyExclusions.NONE);
    }

    /**
     * The same context with a simulation's {@code PolicyExclusionList} applied, which is what
     * {@code SimulatePrincipalPolicy} evaluates: the policies the principal holds less the ones the
     * request asked to leave out, and its permissions boundary unless that was left out too.
     */
    public CallerContext resolvePrincipalContext(String principalArn, PolicyExclusions exclusions) {
        return principalContext("SimulatePrincipalPolicy", principalArn, true, exclusions);
    }

    /**
     * The same context without the account-level grants that apply to an identity without being
     * attached to it, for {@code GetContextKeysForPrincipalPolicy}: AWS scopes that answer to "the
     * identity-based policies attached to the specified entity, and any additional policies that
     * you provide", so the key {@link #CHANGE_OWN_PASSWORD_POLICY} references is not one the
     * caller has to supply. A simulation does evaluate with the grant, the way the request path
     * does, and stays on {@link #resolvePrincipalContext}.
     */
    public CallerContext resolveAttachedPrincipalContext(String principalArn) {
        return principalContext("GetContextKeysForPrincipalPolicy", principalArn, false, PolicyExclusions.NONE);
    }

    /**
     * The policies {@code principalArn} holds, as {@code operation} reads them: the model documents its
     * {@code PolicySourceArn} as "the ARN of a user, group, or role", and what it answers one it cannot read, or one
     * naming nobody the account holds, is what AWS's evaluation suite records it answering
     * ({@link IamRecordedRefusals}).
     */
    private CallerContext principalContext(String operation, String principalArn, boolean withAccountGrants,
                                           PolicyExclusions exclusions) {
        // The member is required, which the constraints read ahead of the operation answer.
        if (principalArn == null) {
            throw IamValidationErrors.notNull("policySourceArn");
        }
        // A value that parses as no ARN, or as the ARN of no user, group or role, is refused rather than resolved
        // out of whatever follows its last slash, which used to simulate an ARN missing its account as the user it
        // ended in.
        if (!AwsArnUtils.isArn(principalArn)) {
            throw IamRecordedRefusals.refusal(operation, "InvalidInput", "PolicySourceArn", principalArn);
        }
        // The IAM resource type whose ARN format, as the Service Reference gives it, describes the source.
        String type = IamActionResources.typeOfArn(principalArn).orElse("");
        if (type.equals("user")) {
            NamedPolicies held = namedUserPolicies(principalArn, exclusions, withAccountGrants);
            if (held == null) {
                throw IamRecordedRefusals.refusal(operation, "NoSuchEntity");
            }
            return CallerContext.named(held.documents(), held.sources(),
                    resolveUserBoundaryDocument(principalArn, exclusions));
        }
        if (type.equals("role")) {
            NamedPolicies held = namedRolePolicies(principalArn, exclusions);
            if (held == null) {
                throw IamRecordedRefusals.refusal(operation, "NoSuchEntity");
            }
            return CallerContext.named(held.documents(), held.sources(),
                    resolveRoleBoundaryDocument(principalArn, exclusions));
        }
        if (type.equals("group")) {
            NamedPolicies held = namedGroupPolicies(principalArn, exclusions);
            if (held == null) {
                throw IamRecordedRefusals.refusal(operation, "NoSuchEntity");
            }
            // The model gives a permissions boundary to users and roles alone.
            return CallerContext.named(held.documents(), held.sources(), null);
        }
        throw IamRecordedRefusals.refusal(operation, "InvalidInput", "PolicySourceArn", principalArn);
    }

    private String resolveUserBoundaryDocument(String userArnOrName) {
        return resolveUserBoundaryDocument(userArnOrName, PolicyExclusions.NONE);
    }

    private String resolveUserBoundaryDocument(String userArnOrName, PolicyExclusions exclusions) {
        return userFromArnOrName(userArnOrName)
                .map(IamUser::getPermissionsBoundaryArn)
                .filter(boundaryArn -> !exclusions.excludesBoundary(boundaryArn))
                .map(this::boundaryDocument)
                .orElse(null);
    }

    private String resolveRoleBoundaryDocument(String roleArn) {
        return resolveRoleBoundaryDocument(roleArn, PolicyExclusions.NONE);
    }

    private String resolveRoleBoundaryDocument(String roleArn, PolicyExclusions exclusions) {
        if (roleArn == null) {
            return null;
        }
        return roleFromArnOrName(roleArn)
                .map(IamRole::getPermissionsBoundaryArn)
                .filter(boundaryArn -> !exclusions.excludesBoundary(boundaryArn))
                .map(this::boundaryDocument)
                .orElse(null);
    }

    // =========================================================================
    // Permission Boundaries
    // =========================================================================

    public void putUserPermissionsBoundary(String userName, String permissionsBoundaryArn) {
        String canonicalArn = requireBoundaryPolicy(permissionsBoundaryArn);
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            user.setPermissionsBoundaryArn(canonicalArn);
            users.put(userName, user);
        }
        LOG.infov("Set permissions boundary for user {0}: {1}", userName, permissionsBoundaryArn);
    }

    public void deleteUserPermissionsBoundary(String userName) {
        synchronized (resourceNameLock) {
            IamUser user = getUser(userName);
            if (user.getPermissionsBoundaryArn() == null) {
                throw new AwsException("NoSuchEntity",
                        "User " + userName + " does not have a permissions boundary.", 404);
            }
            user.setPermissionsBoundaryArn(null);
            users.put(userName, user);
        }
        LOG.infov("Deleted permissions boundary for user: {0}", userName);
    }

    public void putRolePermissionsBoundary(String roleName, String permissionsBoundaryArn) {
        validateRoleName(roleName);
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "PutRolePermissionsBoundary");
            String canonicalArn = requireBoundaryPolicy(permissionsBoundaryArn);
            role.setPermissionsBoundaryArn(canonicalArn);
            roles.put(roleName, role);
        }
        LOG.infov("Set permissions boundary for role {0}: {1}", roleName, permissionsBoundaryArn);
    }

    public void deleteRolePermissionsBoundary(String roleName) {
        validateRoleName(roleName);
        synchronized (resourceNameLock) {
            IamRole role = getRole(roleName);
            requireModifiable(role, roleName, "DeleteRolePermissionsBoundary");
            if (role.getPermissionsBoundaryArn() == null) {
                throw new AwsException("NoSuchEntity",
                        "Role " + roleName + " does not have a permissions boundary.", 404);
            }
            role.setPermissionsBoundaryArn(null);
            roles.put(roleName, role);
        }
        LOG.infov("Deleted permissions boundary for role: {0}", roleName);
    }

    /**
     * Resolves a user for policy collection. Given an ARN, the lookup is scoped to the account the
     * ARN itself names: two accounts can hold a same-named user, and evaluating account A's ARN
     * against account B's policies is a cross-account authorization bypass. Given a bare name —
     * the access-key path, where no ARN exists — the ambient request account still applies.
     */
    private Optional<IamUser> userFromArnOrName(String userArnOrName) {
        if (userArnOrName == null) {
            return Optional.empty();
        }
        if (!userArnOrName.contains("/")) {
            return users.get(userArnOrName);
        }
        String userName = userArnOrName.substring(userArnOrName.lastIndexOf('/') + 1);
        return findUser(AwsArnUtils.accountOrDefault(userArnOrName, regionResolver.getAccountId()), userName);
    }

    /** Role-side counterpart of {@link #userFromArnOrName(String)}. */
    private Optional<IamRole> roleFromArnOrName(String roleArnOrName) {
        if (roleArnOrName == null) {
            return Optional.empty();
        }
        if (!roleArnOrName.contains("/")) {
            return roles.get(roleArnOrName);
        }
        String roleName = roleArnOrName.substring(roleArnOrName.lastIndexOf('/') + 1);
        return findRole(AwsArnUtils.accountOrDefault(roleArnOrName, regionResolver.getAccountId()), roleName);
    }

    /**
     * The policies an IAM user is evaluated with: its own and its groups', plus the account-level
     * grant {@link #CHANGE_OWN_PASSWORD_POLICY} carries when the account password policy allows
     * users to change their own password.
     *
     * <p>{@link #collectUserPolicies} stays the user's own set, which is what the guide means by
     * applying the permissions at the account level rather than attaching a policy: an answer AWS
     * scopes to the policies attached to a user reads the attached set, so the grant is in no
     * policy listing and in no context-key answer. It is in this set, the one authorization is
     * decided from, and in {@link #accountLevelUserGrants}, which a report of what a user can
     * reach adds on top of the attached set.
     */
    private List<String> userIdentityPolicies(String userArnOrName) {
        return userIdentityPolicies(userArnOrName, PolicyExclusions.NONE);
    }

    /**
     * The same set with a simulation's exclusions applied to the policies the user holds. The
     * account-level grant is not one of them: the exclusion list names the policies "actually
     * attached to the principal" and this grant is attached to nothing, so no identifier reaches
     * it and a simulation leaving out every attached policy still carries it.
     */
    private List<String> userIdentityPolicies(String userArnOrName, PolicyExclusions exclusions) {
        NamedPolicies held = namedUserPolicies(userArnOrName, exclusions, true);
        return held == null ? null : held.documents();
    }

    /** A principal's policy documents and, position for position, where each one came from. */
    private record NamedPolicies(List<String> documents, List<PolicySource> sources) {
    }

    /**
     * The policies a user holds, each named by where it came from, and with the account-level
     * grants behind {@code withAccountGrants} appended. Those two are attached to nothing, so no
     * identifier names them and a result reports their statements by position alone.
     */
    private NamedPolicies namedUserPolicies(String userArnOrName, PolicyExclusions exclusions,
                                            boolean withAccountGrants) {
        Optional<IamUser> user = userFromArnOrName(userArnOrName);
        if (user.isEmpty()) {
            return null;
        }
        NamedPolicies attached = named(exclusions.retained(userPolicies(user.get())));
        if (!withAccountGrants) {
            return attached;
        }
        // The flag that answers is the user's own account's, which is the account the lookup above
        // resolved them in: a PolicySourceArn may name another account's user, and that user
        // carries whatever their own account's password policy says, never this one's.
        String account = AwsArnUtils.accountOrDefault(userArnOrName, regionResolver.getAccountId());
        Optional<String> grant = passwordSelfServiceGrant(account);
        Optional<String> delegationGrant = delegationOwnerGrant(account, userArnOrName);
        if (grant.isEmpty() && delegationGrant.isEmpty()) {
            return attached;
        }
        List<String> documents = new ArrayList<>(attached.documents());
        List<PolicySource> sources = new ArrayList<>(attached.sources());
        for (Optional<String> unattached : List.of(grant, delegationGrant)) {
            unattached.ifPresent(document -> {
                documents.add(document);
                sources.add(PolicySource.unnamed());
            });
        }
        return new NamedPolicies(documents, sources);
    }

    /** The policies a group holds, each named by where it came from. */
    private NamedPolicies namedGroupPolicies(String groupArn, PolicyExclusions exclusions) {
        String groupName = groupArn.substring(groupArn.lastIndexOf('/') + 1);
        return findGroup(AwsArnUtils.accountOrDefault(groupArn, regionResolver.getAccountId()), groupName)
                .map(group -> named(exclusions.retained(inlineThenManaged(group.getInlinePolicies(),
                        group.getAttachedPolicyArns(), "group", group.getGroupName()))))
                .orElse(null);
    }

    /** The policies a role holds, each named by where it came from. */
    private NamedPolicies namedRolePolicies(String roleArn, PolicyExclusions exclusions) {
        return roleFromArnOrName(roleArn)
                .map(role -> named(exclusions.retained(rolePolicies(role))))
                .orElse(null);
    }

    /**
     * Each held policy's document beside the identifier a result reports for it: an inline policy
     * by its own name and the type of entity holding it, a managed policy by its name and whether
     * AWS owns it, which is what the published {@code SourcePolicyType} values distinguish.
     */
    private static NamedPolicies named(List<HeldPolicy> held) {
        List<String> documents = new ArrayList<>(held.size());
        List<PolicySource> sources = new ArrayList<>(held.size());
        for (HeldPolicy policy : held) {
            documents.add(policy.document());
            sources.add(policy.policyName() != null
                    ? PolicySource.inline(policy.policyName(), policy.attachmentType())
                    : PolicySource.managed(policyNameOf(policy.arn()),
                            AwsManagedPolicies.isManagedPolicyArn(policy.arn())));
        }
        return new NamedPolicies(documents, sources);
    }

    /** A managed policy's own name, which its ARN ends in, past any path it carries. */
    private static String policyNameOf(String policyArn) {
        if (policyArn == null) {
            return null;
        }
        int lastSlash = policyArn.lastIndexOf('/');
        return lastSlash < 0 ? policyArn : policyArn.substring(lastSlash + 1);
    }

    /**
     * The grant the holder of a delegation request carries over that request, or empty for an
     * identity that owns none: {@link DelegationOwnerPermissions}.
     *
     * <p>The principal is whoever claimed the request, which is an IAM user's ARN or a role
     * session's {@code assumed-role} ARN, so a name is resolved to a user's ARN first and anything
     * else is already the ARN its calls record. A simulation of a role is the one caller this
     * cannot answer for: {@code PolicySourceArn} names the role, never one of its sessions, and
     * the owner recorded is the session, so there is no ARN to match.
     */
    private Optional<String> delegationOwnerGrant(String accountId, String principalArnOrName) {
        if (delegationRequestOwnership == null || delegationRequestOwnership.isUnsatisfied()) {
            return Optional.empty();
        }
        String ownerArn = userFromArnOrName(principalArnOrName).map(IamUser::getArn)
                .orElse(principalArnOrName);
        List<String> owned = delegationRequestOwnership.get().requestIdsOwnedBy(accountId, ownerArn);
        if (owned.isEmpty()) {
            return Optional.empty();
        }
        DelegationOwnerPermissions permissions = DelegationOwnerPermissions.table();
        List<String> requests = owned.stream().map(id -> regionResolver.buildGlobalArn("iam", accountId,
                permissions.resourceType() + "/" + id)).toList();
        return Optional.of(permissions.policy(requests, ownerArn));
    }

    /**
     * {@code documents} with the delegation owner grant beside them, for a principal that holds a
     * request. Returns the list unchanged when it owns none, and {@code null} when the principal
     * itself was not found, as the collectors answer for an identity that does not exist.
     */
    private List<String> withDelegationOwnerGrant(List<String> documents, String accountId,
                                                  String principalArn) {
        if (documents == null) {
            return null;
        }
        Optional<String> grant = delegationOwnerGrant(accountId, principalArn);
        if (grant.isEmpty()) {
            return documents;
        }
        List<String> withGrant = new ArrayList<>(documents);
        withGrant.add(grant.get());
        return withGrant;
    }

    /**
     * The grants an IAM user is authorized by without holding a policy of its own: the account's
     * password self-service grant, and the owner grant over whatever delegation requests the user
     * holds. Separate from {@link #userIdentityPolicies} because a caller reporting on a user
     * needs these without the user's own documents, and because "the policies attached to a user"
     * and "what the user can reach" are different questions that AWS answers from different sets.
     *
     * <p>Both belong here for the same reason: a report that left them out would answer that a
     * user with no attached policy reaches nothing, while authorization lets it reach IAM.
     */
    public List<String> implicitUserGrants(String accountId, String userArnOrName) {
        List<String> grants = new ArrayList<>();
        passwordSelfServiceGrant(accountId).ifPresent(grants::add);
        delegationOwnerGrant(accountId, userArnOrName).ifPresent(grants::add);
        return List.copyOf(grants);
    }

    /**
     * An account's password self-service grant, present only while that account's password policy
     * sets {@code AllowUsersToChangePassword}. One document for every user in the account, its
     * resource ARNs minted for that same account in the request's partition, with
     * {@code ${aws:username}} left for the evaluator to resolve per caller.
     */
    private Optional<String> passwordSelfServiceGrant(String accountId) {
        boolean allowed = accountPasswordPolicy(accountId)
                .map(AccountPasswordPolicy::isAllowUsersToChangePassword)
                .orElse(false);
        if (!allowed) {
            return Optional.empty();
        }
        return Optional.of(AwsManagedPolicies.documentForAccount(CHANGE_OWN_PASSWORD_POLICY,
                regionResolver.getPartition(), accountId));
    }

    /**
     * The password policy of a named account rather than the request's own, for a user that
     * resolved in another one. Mirrors {@link #findUser(String, String)}: the store is
     * account-namespaced, and the request's own account goes through
     * {@link #getAccountPasswordPolicy()}, which also picks up a policy persisted before the
     * store was namespaced.
     */
    private Optional<AccountPasswordPolicy> accountPasswordPolicy(String accountId) {
        if (accountId.equals(regionResolver.getAccountId())) {
            return getAccountPasswordPolicy();
        }
        if (passwordPolicies instanceof AccountAwareStorageBackend<AccountPasswordPolicy> aware) {
            return aware.getForAccount(accountId, ACCOUNT_PASSWORD_POLICY_KEY);
        }
        return passwordPolicies.get(ACCOUNT_PASSWORD_POLICY_KEY);
    }

    /**
     * An identity policy as an access denied message names it, a managed one by its ARN and an
     * inline one by none, and as a simulation's {@code PolicyExclusionList} identifies it: an
     * inline policy by its own name together with the type and name of the entity it is attached
     * to, which is the user itself or one of its groups.
     */
    public record HeldPolicy(String arn, String document, String policyName,
                             String attachmentType, String attachmentName) {

        /** Source-compatible constructor for callers predating the exclusion identity. */
        public HeldPolicy(String arn, String document) {
            this(arn, document, null, null, null);
        }
    }

    /** The identity policies of an IAM user or role, in the order they are collected, and its permissions boundary. */
    public record HeldPolicies(List<HeldPolicy> identity, String permissionsBoundaryArn) {}

    /** What the IAM user or role behind {@code accessKeyId} holds, or nothing for any other caller. */
    public Optional<HeldPolicies> heldPolicies(String accessKeyId) {
        Optional<String> keyUser = longTermKeyUser(accessKeyId);
        if (keyUser.isPresent()) {
            return keyUser.flatMap(users::get).map(this::heldPolicies);
        }
        Optional<SessionCredential> session = findSessionForCallerContext(accessKeyId)
                .filter(found -> found.getDelegatedApproverArn() == null && !isFederatedUserSession(found));
        if (session.isPresent() && session.get().getRoleArn() == null) {
            // GetSessionToken credentials act with the policies of the user that minted them.
            return session.filter(found -> found.getPresignedAction() == null)
                    .flatMap(this::issuingUser)
                    .map(this::heldPolicies);
        }
        return session.flatMap(found -> roleFromArnOrName(found.getRoleArn()))
                .map(role -> new HeldPolicies(rolePolicies(role), role.getPermissionsBoundaryArn()));
    }

    private HeldPolicies heldPolicies(IamUser user) {
        return new HeldPolicies(userPolicies(user), user.getPermissionsBoundaryArn());
    }

    private List<String> collectUserPolicies(String userArnOrName) {
        return collectUserPolicies(userArnOrName, PolicyExclusions.NONE);
    }

    private List<String> collectUserPolicies(String userArnOrName, PolicyExclusions exclusions) {
        NamedPolicies held = namedUserPolicies(userArnOrName, exclusions, false);
        return held == null ? null : held.documents();
    }

    private List<String> collectRolePolicies(String roleArn) {
        return collectRolePolicies(roleArn, PolicyExclusions.NONE);
    }

    private List<String> collectRolePolicies(String roleArn, PolicyExclusions exclusions) {
        NamedPolicies held = namedRolePolicies(roleArn, exclusions);
        return held == null ? null : held.documents();
    }

    /** The user's inline and managed policies, then each group's. */
    private List<HeldPolicy> userPolicies(IamUser user) {
        List<HeldPolicy> held = inlineThenManaged(user.getInlinePolicies(), user.getAttachedPolicyArns(),
                "user", user.getUserName());
        for (String groupName : user.getGroupNames()) {
            groups.get(groupName).ifPresent(group ->
                    held.addAll(inlineThenManaged(group.getInlinePolicies(), group.getAttachedPolicyArns(),
                            "group", group.getGroupName())));
        }
        return held;
    }

    private List<HeldPolicy> rolePolicies(IamRole role) {
        return inlineThenManaged(role.getInlinePolicies(), role.getAttachedPolicyArns(),
                "role", role.getRoleName());
    }

    /**
     * The policies one entity holds, each carrying the entity it came from. The attachment type is
     * spelled the way {@code AttachmentType} declares its values, {@code user}, {@code group} or
     * {@code role}, since that is what an exclusion identifier is compared against.
     */
    private List<HeldPolicy> inlineThenManaged(Map<String, String> inline, List<String> attachedArns,
                                               String attachmentType, String attachmentName) {
        List<HeldPolicy> held = new ArrayList<>();
        inline.forEach((policyName, document) ->
                held.add(new HeldPolicy(null, document, policyName, attachmentType, attachmentName)));
        for (String arn : attachedArns) {
            resolvePolicy(arn).map(IamPolicy::getDefaultDocument)
                    .ifPresent(document ->
                            held.add(new HeldPolicy(arn, document, null, attachmentType, attachmentName)));
        }
        return held;
    }

    /**
     * Mints the ARN of a new IAM resource in the request's partition (the deployment's outside a
     * request, as for the seeded deployer user). An IAM resource then stays in the partition it was
     * created in: AWS never has to choose, since an account belongs to one partition, but Floci
     * keys IAM by account and serves every partition from one process.
     */
    private String iamArn(String resourceType, String path, String name) {
        return regionResolver.buildGlobalArn("iam", resourceType + path + name);
    }

    /** Re-mints a renamed or moved resource's ARN in the partition its current ARN names. */
    private String iamArnBeside(String currentArn, String resourceType, String path, String name) {
        String partition = AwsArnUtils.partitionOrDefault(currentArn, regionResolver.getPartition());
        return AwsArnUtils.Arn.global(partition, "iam", regionResolver.getAccountId(),
                resourceType + path + name).toString();
    }

    private static <T> boolean containsNameIgnoreCase(StorageBackend<String, T> storage,
                                                       Function<T, String> nameExtractor,
                                                       String requestedName) {
        return resourcesInCurrentAccount(storage)
                .map(nameExtractor)
                .anyMatch(existingName -> existingName != null && existingName.equalsIgnoreCase(requestedName));
    }

    private static <T> Stream<T> resourcesInCurrentAccount(StorageBackend<String, T> storage) {
        if (storage instanceof AccountAwareStorageBackend<T> accountAware) {
            return resourcesInAccount(storage, accountAware.accountId());
        }
        return storage.scan(key -> true).stream();
    }

    private static <T> Stream<T> resourcesInAccount(StorageBackend<String, T> storage, String accountId) {
        if (storage instanceof AccountAwareStorageBackend<T> accountAware) {
            // Include unmigrated legacy names, which belong to the configured default account.
            return accountAware.scanAllAccountEntries(key -> true).stream()
                    .filter(entry -> accountId.equals(entry.accountId()))
                    .map(entry -> entry.value());
        }
        return storage.scan(key -> true).stream();
    }

    static String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        String p = path;
        if (!p.startsWith("/")) {
            p = "/" + p;
        }
        if (!p.endsWith("/")) {
            p = p + "/";
        }
        return p;
    }

    private static String randomId(int length) {
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(CHARS.charAt(ThreadLocalRandom.current().nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    private String randomSecret(int length) {
        String secretChars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
        StringBuilder sb = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            sb.append(secretChars.charAt(secureRandom.nextInt(secretChars.length())));
        }
        return sb.toString();
    }

    public void tagInstanceProfile(String instanceProfileName, Map<String, String> newTags) {
        // Name shape before resource lookup, matching untagInstanceProfile.
        validateIamResourceName(instanceProfileName, "InstanceProfileName");
        synchronized (tagLock) {
            InstanceProfile profile = getInstanceProfile(instanceProfileName);
            profile.setTags(mergeTagsWithinQuota(profile.getTags(), newTags, "TagInstanceProfile", false));
            instanceProfiles.put(instanceProfileName, profile);
        }
    }

    /**
     * The tags {@code operation} leaves on a resource holding {@code current}, refused in the one message AWS's
     * evaluation suite verifies for it ({@link IamQuotaRefusals}) when they pass the operation's own bound.
     */
    private static Map<String, String> mergeTagsWithinQuota(Map<String, String> current,
            Map<String, String> newTags, String operation, boolean caseInsensitive) {
        Map<String, String> merged = mergeTags(current, newTags, caseInsensitive);
        if (merged.size() > IamRequestShapes.tagLimit(operation)) {
            throw IamQuotaRefusals.limitExceeded(operation);
        }
        return merged;
    }

    private static Map<String, String> mergeTags(Map<String, String> current, Map<String, String> newTags,
            boolean caseInsensitive) {
        Map<String, String> merged = new LinkedHashMap<>(current);
        if (newTags != null) {
            if (caseInsensitive) {
                for (Map.Entry<String, String> entry : newTags.entrySet()) {
                    String newKey = entry.getKey();
                    String newValue = entry.getValue();
                    String existingKey = storedTagKey(merged, newKey).orElse(null);
                    if (existingKey != null) {
                        merged.keySet().removeIf(k -> k.equalsIgnoreCase(newKey) && !k.equals(existingKey));
                        merged.put(existingKey, newValue);
                    } else {
                        merged.put(newKey, newValue);
                    }
                }
            } else {
                merged.putAll(newTags);
            }
        }
        return merged;
    }

    /**
     * The key {@code tags} holds {@code key} under. A user or a role has one tag per key whatever its
     * case, which is how {@link #tagUser} and {@link #untagUser} find it too.
     */
    public static Optional<String> storedTagKey(Map<String, String> tags, String key) {
        return tags.keySet().stream().filter(stored -> stored.equalsIgnoreCase(key)).findFirst();
    }

    private static void removeTagsCaseInsensitive(Map<String, String> tags, List<String> tagKeys) {
        if (tags == null || tagKeys == null || tags.isEmpty() || tagKeys.isEmpty()) {
            return;
        }
        for (String tagKey : tagKeys) {
            if (tagKey != null) {
                tags.keySet().removeIf(existingKey -> existingKey.equalsIgnoreCase(tagKey));
            }
        }
    }

    public void untagInstanceProfile(String instanceProfileName, List<String> tagKeys) {
        validateIamResourceName(instanceProfileName, "InstanceProfileName");
        synchronized (tagLock) {
            InstanceProfile profile = getInstanceProfile(instanceProfileName);
            tagKeys.forEach(profile.getTags()::remove);
            instanceProfiles.put(instanceProfileName, profile);
        }
    }

    public Map<String, String> listInstanceProfileTags(String instanceProfileName) {
        return getInstanceProfile(instanceProfileName).getTags();
    }

    /**
     * Every user, group and role in the account, plus the policies relevant to them: every
     * local (customer-managed) policy, and every AWS-managed policy actually attached to or
     * used as a boundary by something in the account. Backs GetAccountAuthorizationDetails.
     *
     * <p>{@code attachmentCounts} and {@code permissionsBoundaryUsageCounts} are computed by
     * scanning this account's own users, groups and roles, not read off {@link
     * IamPolicy#getAttachmentCount()}. For an AWS-managed policy that field is shared process-wide
     * across every account (see {@link #awsManagedPolicies}), so trusting it here would leak one
     * account's attachments into another's response. A local policy's own counter is already
     * account-scoped and would agree with this scan; computing it uniformly for both avoids
     * special-casing and keeps this method independent of that stored field either way.
     */
    public AccountAuthorizationDetails getAccountAuthorizationDetails() {
        List<IamUser> allUsers = listUsers(null);
        List<IamGroup> allGroups = listGroups(null);
        List<IamRole> allRoles = listRoles(null);

        Map<String, Integer> attachmentCounts = new LinkedHashMap<>();
        Map<String, Integer> boundaryUsageCounts = new LinkedHashMap<>();
        Set<String> referencedAwsManagedArns = new LinkedHashSet<>();

        for (IamUser user : allUsers) {
            tallyAttachments(user.getAttachedPolicyArns(), attachmentCounts, referencedAwsManagedArns);
            tallyBoundaryUsage(user.getPermissionsBoundaryArn(), boundaryUsageCounts, referencedAwsManagedArns);
        }
        for (IamGroup group : allGroups) {
            tallyAttachments(group.getAttachedPolicyArns(), attachmentCounts, referencedAwsManagedArns);
        }
        for (IamRole role : allRoles) {
            tallyAttachments(role.getAttachedPolicyArns(), attachmentCounts, referencedAwsManagedArns);
            tallyBoundaryUsage(role.getPermissionsBoundaryArn(), boundaryUsageCounts, referencedAwsManagedArns);
        }

        List<IamPolicy> allPolicies = new ArrayList<>(listPolicies("Local", null));
        for (String arn : referencedAwsManagedArns) {
            allPolicies.add(getPolicy(arn));
        }

        return new AccountAuthorizationDetails(
                allUsers, allGroups, allRoles, allPolicies, attachmentCounts, boundaryUsageCounts);
    }

    private void tallyAttachments(List<String> attachedPolicyArns, Map<String, Integer> attachmentCounts,
                                   Set<String> referencedAwsManagedArns) {
        for (String arn : attachedPolicyArns) {
            attachmentCounts.merge(arn, 1, Integer::sum);
            if (AwsManagedPolicies.isManagedPolicyArn(arn)) {
                referencedAwsManagedArns.add(arn);
            }
        }
    }

    private void tallyBoundaryUsage(String permissionsBoundaryArn, Map<String, Integer> boundaryUsageCounts,
                                     Set<String> referencedAwsManagedArns) {
        tallyBoundaryUsage(permissionsBoundaryArn, boundaryUsageCounts);
        if (AwsManagedPolicies.isManagedPolicyArn(permissionsBoundaryArn)) {
            referencedAwsManagedArns.add(permissionsBoundaryArn);
        }
    }

    /**
     * @param attachmentCounts arn -> number of users, groups and roles it is attached to
     * @param permissionsBoundaryUsageCounts arn -> number of users and roles using it as a boundary
     */
    public record AccountAuthorizationDetails(
            List<IamUser> users,
            List<IamGroup> groups,
            List<IamRole> roles,
            List<IamPolicy> policies,
            Map<String, Integer> attachmentCounts,
            Map<String, Integer> permissionsBoundaryUsageCounts) {
    }

    // =========================================================================
    // Credential Report
    // =========================================================================

    public record CredentialReportGeneration(String state, String description) {}

    public record CredentialReportContent(String base64Content, String reportFormat, Instant generatedTime) {}

    /**
     * AWS generates a fresh report only if the most recent one is older than
     * {@link #CREDENTIAL_REPORT_MAX_AGE}; otherwise it downloads the existing one. Building the
     * CSV here is effectively instant, so unlike real AWS this never actually returns
     * {@code INPROGRESS}: a caller polling {@code GetCredentialReport} after this finds the
     * report ready immediately. The {@code STARTED} state and its description text still match
     * AWS's own documented example response for the no-report-exists case.
     */
    public CredentialReportGeneration generateCredentialReport() {
        Instant now = clock.instant();
        Optional<CredentialReport> existing = credentialReports.get(credentialReportKey());
        if (existing.isPresent() && now.isBefore(existing.get().getGeneratedTime().plus(CREDENTIAL_REPORT_MAX_AGE))) {
            return new CredentialReportGeneration("COMPLETE",
                    "Current report has already been generated within the past 4 hours.");
        }
        String csv = buildCredentialReportCsv();
        String base64Content = Base64.getEncoder().encodeToString(csv.getBytes(StandardCharsets.UTF_8));
        credentialReports.put(credentialReportKey(), new CredentialReport(base64Content, now));
        String description = existing.isEmpty()
                ? "No report exists. Starting a new report generation task"
                : "The previous report has expired. Starting a new report generation task";
        return new CredentialReportGeneration("STARTED", description);
    }

    private String credentialReportKey() {
        return CREDENTIAL_REPORT_KEY + "/" + regionResolver.getPartition();
    }

    public CredentialReportContent getCredentialReport() {
        CredentialReport report = credentialReports.get(credentialReportKey())
                .orElseThrow(() -> new AwsException("ReportNotPresent",
                        "The request was rejected because the credential report does not exist. "
                                + "To generate a credential report, use GenerateCredentialReport.", 410));
        if (clock.instant().isAfter(report.getGeneratedTime().plus(CREDENTIAL_REPORT_MAX_AGE))) {
            throw new AwsException("ReportExpired",
                    "The request was rejected because the most recent credential report has expired. "
                            + "To generate a new credential report, use GenerateCredentialReport.", 410);
        }
        return new CredentialReportContent(report.getBase64Content(), "text/csv", report.getGeneratedTime());
    }

    /**
     * The 23 columns AWS documents for the credential report, in order, always led by the
     * {@code <root_account>} row. Floci does not model root account credentials at all (see
     * {@code GetAccountSummary}'s {@code AccountPasswordPresent}/{@code AccountAccessKeysPresent},
     * always zero), so that row is always unused/not-present placeholders, including its
     * {@code mfa_active}, which reports on root rather than on any IAM user's device. X.509
     * signing certificates are not modeled, so those columns are always {@code FALSE}/{@code N/A}
     * for every row.
     */
    private String buildCredentialReportCsv() {
        StringBuilder csv = new StringBuilder(
                "user,arn,user_creation_time,password_enabled,password_last_used,password_last_changed,"
                + "password_next_rotation,mfa_active,access_key_1_active,access_key_1_last_rotated,"
                + "access_key_1_last_used_date,access_key_1_last_used_region,access_key_1_last_used_service,"
                + "access_key_2_active,access_key_2_last_rotated,access_key_2_last_used_date,"
                + "access_key_2_last_used_region,access_key_2_last_used_service,cert_1_active,"
                + "cert_1_last_rotated,cert_2_active,cert_2_last_rotated,additional_credentials_info\n");
        csv.append(rootAccountReportRow()).append('\n');
        for (IamUser user : listUsers(null)) {
            csv.append(userReportRow(user)).append('\n');
        }
        return csv.toString();
    }

    private String rootAccountReportRow() {
        String arn = regionResolver.buildGlobalArn("iam", "root");
        return String.join(",",
                "<root_account>", arn, "N/A",
                "FALSE", "N/A", "N/A", "not_supported",
                "FALSE",
                "FALSE", "N/A", "N/A", "N/A", "N/A",
                "FALSE", "N/A", "N/A", "N/A", "N/A",
                "FALSE", "N/A", "FALSE", "N/A", "");
    }

    private String userReportRow(IamUser user) {
        List<AccessKey> keys = userAccessKeys(user.getUserName()).stream()
                .sorted(REPORT_ACCESS_KEY_ORDER)
                .toList();
        AccessKey key1 = keys.size() > 0 ? keys.get(0) : null;
        AccessKey key2 = keys.size() > 1 ? keys.get(1) : null;
        List<SigningCertificate> certificates = userSigningCertificates(user.getUserName());
        SigningCertificate cert1 = certificates.size() > 0 ? certificates.get(0) : null;
        SigningCertificate cert2 = certificates.size() > 1 ? certificates.get(1) : null;
        Optional<LoginProfile> loginProfile = loginProfiles.get(user.getUserName());
        boolean passwordEnabled = loginProfile.isPresent();

        return String.join(",",
                user.getUserName(),
                user.getArn(),
                isoDate(user.getCreateDate()),
                passwordEnabled ? "TRUE" : "FALSE",
                passwordLastUsedField(user, passwordEnabled),
                passwordEnabled ? isoDate(passwordLastChanged(loginProfile.get())) : "N/A",
                passwordNextRotationField(loginProfile, passwordEnabled),
                mfaDevicesForUser(user.getUserName()).isEmpty() ? "FALSE" : "TRUE",
                accessKeyActiveField(key1), accessKeyRotatedField(key1), accessKeyLastUsedFields(key1),
                accessKeyActiveField(key2), accessKeyRotatedField(key2), accessKeyLastUsedFields(key2),
                signingCertificateActiveField(cert1), signingCertificateRotatedField(cert1),
                signingCertificateActiveField(cert2), signingCertificateRotatedField(cert2),
                additionalCredentialsInfoField(keys));
    }

    /**
     * AWS documents this as naming the count of extra access keys or certificates and the
     * actions to list them, but not the exact wording, so this is Floci's own text, not a
     * verified match. In practice this branch is unreachable through the API: {@link
     * #createAccessKey} already enforces the real 2-key-per-user quota, so more than two keys
     * can only happen through directly-edited persisted state, not anything a caller can do.
     */
    private String additionalCredentialsInfoField(List<AccessKey> keys) {
        return keys.size() > 2 ? (keys.size() - 2) + " additional access key(s)" : "";
    }

    private String passwordLastUsedField(IamUser user, boolean passwordEnabled) {
        if (!passwordEnabled) {
            return "N/A";
        }
        return user.getPasswordLastUsed() != null ? isoDate(user.getPasswordLastUsed()) : "no_information";
    }

    /** AWS documents this as always {@code not_supported} for root; blank when no rotation policy is set. */
    private String passwordNextRotationField(Optional<LoginProfile> loginProfile, boolean passwordEnabled) {
        if (!passwordEnabled) {
            return "N/A";
        }
        return getAccountPasswordPolicy()
                .map(AccountPasswordPolicy::getMaxPasswordAge)
                .map(maxAge -> isoDate(passwordLastChanged(loginProfile.get()).plus(Duration.ofDays(maxAge))))
                .orElse("");
    }

    /** Falls back to createDate for a profile persisted before passwordLastChanged existed. */
    private Instant passwordLastChanged(LoginProfile profile) {
        return profile.getPasswordLastChanged() != null ? profile.getPasswordLastChanged() : profile.getCreateDate();
    }

    private String signingCertificateActiveField(SigningCertificate certificate) {
        return certificate != null && CREDENTIAL_STATUS_ACTIVE.equals(certificate.getStatus())
                ? "TRUE" : "FALSE";
    }

    /**
     * The upload date, and {@code N/A} unless the certificate is Active. The User Guide is
     * explicit that this column is N/A when the user "does not have an active signing
     * certificate", so an Inactive certificate reports no date even though one is stored.
     *
     * <p>It describes the date the certificate "was created or last changed". Floci records only
     * the upload, which is the one of those two it can know: a status change rewrites no material.
     */
    private String signingCertificateRotatedField(SigningCertificate certificate) {
        return certificate != null
                && CREDENTIAL_STATUS_ACTIVE.equals(certificate.getStatus())
                ? isoDate(certificate.getUploadDate()) : "N/A";
    }

    private String accessKeyActiveField(AccessKey key) {
        return key != null && "Active".equals(key.getStatus()) ? "TRUE" : "FALSE";
    }

    private String accessKeyRotatedField(AccessKey key) {
        return key != null ? isoDate(key.getCreateDate()) : "N/A";
    }

    /**
     * The {@code last_used_date}, {@code last_used_region} and {@code last_used_service} columns, all
     * {@code N/A} when "The user does not have an access key" or "The access key has never been used".
     * The region is also {@code N/A} when "The last used service is not Region-specific, such as Amazon
     * S3": S3 is the one service the page names, so it is the one left out.
     */
    private String accessKeyLastUsedFields(AccessKey key) {
        AccessKeyLastUsed used = key != null ? key.getLastUsed() : null;
        if (used == null) {
            return "N/A,N/A,N/A";
        }
        String region = "s3".equals(used.serviceName()) ? "N/A" : used.region();
        return String.join(",", isoDate(used.lastUsedDate()), region, used.serviceName());
    }

    private String isoDate(Instant instant) {
        return instant == null ? "" : CREDENTIAL_REPORT_TIME.format(instant);
    }
}

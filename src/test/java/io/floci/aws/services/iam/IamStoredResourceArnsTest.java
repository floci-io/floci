package io.floci.aws.services.iam;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SshPublicKeys;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.SamlMetadata;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What IAM gives the request-resources table of its own resources: the ARN a name names, path included, the user a key
 * or a credential belongs to, the role a deletion task deleted, the user who signs a request and the tags of each IAM
 * resource type the request-resources table gives resource tag keys.
 */
class IamStoredResourceArnsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TRUST_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
    private static final String POLICY_DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:ListAllMyBuckets\",\"Resource\":\"*\"}]}";

    private IamService iam;
    private IamStoredResourceArns stored;
    private SAMLProviderService saml;

    @BeforeEach
    void setUp() {
        iam = new IamService(
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new RegionResolver("us-east-1", ACCOUNT), false, null);
        @SuppressWarnings("unchecked")
        Instance<IamService> service = mock(Instance.class);
        when(service.get()).thenReturn(iam);
        @SuppressWarnings("unchecked")
        Instance<DelegationRequestOwnership> delegations = mock(Instance.class);
        when(delegations.isUnsatisfied()).thenReturn(true);
        saml = new SAMLProviderService(new InMemoryStorage<>());
        @SuppressWarnings("unchecked")
        Instance<SAMLProviderService> samlProviders = mock(Instance.class);
        when(samlProviders.get()).thenReturn(saml);
        stored = new IamStoredResourceArns(delegations, service, samlProviders, new RegionResolver("us-east-1", ACCOUNT));
    }

    /**
     * A customer managed policy, an instance profile, an OpenID Connect provider, a virtual MFA device and a SAML
     * provider have the tags IAM holds on them, read by their ARN; an instance profile, stored by its name, only by the
     * ARN its stored path gives.
     */
    @Test
    void theTagsOfEachIamResourceTypeAreReadByItsArn() {
        iam.createPolicy("tagged", "/", null, POLICY_DOCUMENT, Map.of("team", "blue"));
        iam.createInstanceProfile("profile", "/apps/");
        iam.tagInstanceProfile("profile", Map.of("team", "green"));
        iam.createOpenIDConnectProvider("https://idp.example.com", List.of("sts.amazonaws.com"), List.of(),
                Map.of("team", "red"));
        iam.createVirtualMfaDevice("token", "/", Map.of("team", "gold"));
        saml.create("aws", ACCOUNT, "corp", SamlMetadata.forEntity("https://idp.example.test/corp", "c2NvcGVk"),
                Map.of("team", "teal"));

        assertEquals(Map.of("team", "blue"), stored.storedTags("arn:aws:iam::000000000000:policy/tagged"));
        assertEquals(Map.of("team", "green"),
                stored.storedTags("arn:aws:iam::000000000000:instance-profile/apps/profile"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:iam::000000000000:instance-profile/profile"));
        assertEquals(Map.of("team", "red"),
                stored.storedTags("arn:aws:iam::000000000000:oidc-provider/idp.example.com"));
        assertEquals(Map.of("team", "gold"), stored.storedTags("arn:aws:iam::000000000000:mfa/token"));
        assertEquals(Map.of("team", "teal"), stored.storedTags("arn:aws:iam::000000000000:saml-provider/corp"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:iam::000000000000:policy/missing"));
    }

    @Test
    void aNameNamesTheArnItIsStoredUnderPathIncluded() {
        iam.createUser("bob", "/team/");
        iam.createRole("app", "/service-role/", TRUST_POLICY, null, 0, null);
        assertEquals(Optional.of("arn:aws:iam::000000000000:user/team/bob"), stored.find("user", List.of("bob"), ""));
        assertEquals(Optional.of("arn:aws:iam::000000000000:role/service-role/app"),
                stored.find("role", List.of("app"), ""));
        assertEquals(Optional.empty(), stored.find("user", List.of("alice"), ""));
        assertEquals(Optional.empty(), stored.find("policy", List.of("bob"), ""));
    }

    @Test
    void aUserOrARoleGivesTheTagsItCarries() {
        iam.createUser("bob", "/team/");
        iam.tagUser("bob", Map.of("status", "terminated"));
        iam.createRole("app", "/service-role/", TRUST_POLICY, null, 0, null);
        iam.tagRole("app", Map.of("Project", "Alpha"));
        assertEquals(Map.of("status", "terminated"), stored.storedTags("arn:aws:iam::000000000000:user/team/bob"));
        assertEquals(Map.of("Project", "Alpha"), stored.storedTags("arn:aws:iam::000000000000:role/service-role/app"));
        // A role's ARN in another partition names the same role, as STS takes it.
        assertEquals(Map.of("Project", "Alpha"),
                stored.storedTags("arn:aws-cn:iam::000000000000:role/service-role/app"));
    }

    @Test
    void anArnNamingNoStoredUserOrRoleGivesNoTags() {
        iam.createRole("app", "/service-role/", TRUST_POLICY, null, 0, null);
        iam.tagRole("app", Map.of("Project", "Alpha"));
        // Another path, another account and another type name none.
        assertEquals(Map.of(), stored.storedTags("arn:aws:iam::000000000000:role/app"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:iam::111111111111:role/service-role/app"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:iam::000000000000:instance-profile/service-role/app"));
        assertEquals(Map.of(), stored.storedTags("arn:aws:s3:::app"));
        assertEquals(Map.of(), stored.storedTags("not-an-arn"));
    }

    @Test
    void aKeyOrACredentialNamesTheUserItBelongsTo() {
        iam.createUser("bob", "/team/");
        String bob = "arn:aws:iam::000000000000:user/team/bob";
        String accessKey = iam.createAccessKey("bob").getAccessKeyId();
        String sshKey = iam.uploadSshPublicKey("bob", SshPublicKeys.toOpenSsh(generated())).getSshPublicKeyId();
        String credential = iam.createServiceSpecificCredential("bob", "codecommit.amazonaws.com", null)
                .getServiceSpecificCredentialId();
        assertEquals(List.of(bob), stored.through("AccessKeyId", accessKey, ""));
        assertEquals(List.of(bob), stored.through("SSHPublicKeyId", sshKey, ""));
        assertEquals(List.of(bob), stored.through("ServiceSpecificCredentialId", credential, ""));
        assertEquals(List.of(), stored.through("AccessKeyId", "AKIANOTHELD", ""));
        assertEquals(List.of(), stored.through("UserName", "bob", ""));
    }

    @Test
    void aDeletionTaskNamesTheRoleItDeleted() {
        IamRole role = iam.createServiceLinkedRole("es.amazonaws.com", null, null);
        String task = iam.deleteServiceLinkedRole(role.getRoleName());
        assertEquals(List.of(role.getArn()), stored.through("DeletionTaskId", task, ""));
        assertEquals(List.of(), stored.through("DeletionTaskId", "task/aws-service-role/es.amazonaws.com/x/y", ""));
    }

    @Test
    void aSigningKeyNamesItsUser() {
        iam.createUser("bob", "/team/");
        String accessKey = iam.createAccessKey("bob").getAccessKeyId();
        assertEquals(Optional.of("arn:aws:iam::000000000000:user/team/bob"), stored.signedBy(accessKey));
        assertEquals(Optional.empty(), stored.signedBy("AKIANOTHELD"));
    }

    private static RSAPublicKey generated() {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            return (RSAPublicKey) generator.generateKeyPair().getPublic();
        } catch (Exception e) {
            throw new IllegalStateException("could not generate a key", e);
        }
    }
}

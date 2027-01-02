package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DatabaseSecretCredentials;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ServiceCaller;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.secretsmanager.RoleSecretReader.Failure;
import io.floci.aws.services.secretsmanager.RoleSecretReader.RoleSecret;
import io.floci.aws.services.secretsmanager.RoleSecretReader.SecretReadException;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class RoleSecretReaderTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::000000000000:role/reader";
    private static final String SERVICE = "dms";
    private static final String PRINCIPAL = "dms.amazonaws.com";
    private static final String SECRET = "arn:aws:secretsmanager:eu-west-1:000000000000:secret:db-AbCdEf";

    private SecretsManagerService secretsManager;
    private ServiceRoleAuthorizer authorizer;
    private RoleSecretReader reader;

    @BeforeEach
    void setUp() {
        secretsManager = mock(SecretsManagerService.class);
        authorizer = mock(ServiceRoleAuthorizer.class);
        when(authorizer.refusal(any(), any(), any(ServiceCaller.class), anyList())).thenReturn(Optional.empty());
        reader = new RoleSecretReader(secretsManager, authorizer, JacksonConfig.jsonMapper());
    }

    private void secret(String secretId, String region, String value) {
        Secret described = new Secret();
        described.setArn(SECRET);
        when(secretsManager.describeSecret(secretId, region)).thenReturn(described);
        SecretVersion version = new SecretVersion();
        version.setSecretString(value);
        when(secretsManager.getSecretValue(SECRET, null, null, region)).thenReturn(version);
    }

    @Test
    void aSecretNamedByNameIsReadInTheFallbackRegionAndCheckedAgainstItsFullArn() {
        secret("db", REGION, "{\"username\":\"svc\",\"password\":\"pw\",\"host\":\"db.local\"}");

        RoleSecret read = reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION);

        assertEquals(SECRET, read.arn());
        assertEquals("db.local", read.value().path("host").asString());
        assertEquals(new DatabaseSecretCredentials("svc", "pw"), read.credentials());
        assertFalse(read.toString().contains("pw"));
        verify(authorizer).refusal(eq(ROLE), eq(ACCOUNT), eq(ServiceCaller.of(PRINCIPAL, null, ACCOUNT)),
                eq(List.of(new Permission("secretsmanager:GetSecretValue", SECRET))));
    }

    /**
     * A federated query's role is checked for the policy the Amazon Redshift database developer guide gives it, "To
     * retrieve the secret, you need list and read actions": the reads on the secret and the lists on no resource.
     */
    @Test
    void aSecretReadForAFederatedQueryIsCheckedForTheListAndReadActionsItsGuideGives() {
        secret("db", REGION, "{\"username\":\"svc\",\"password\":\"pw\"}");
        ServiceCaller redshift = ServiceCaller.of("redshift.amazonaws.com", null, ACCOUNT);

        reader.read("redshift", ROLE, ACCOUNT, redshift, "db", REGION);

        verify(authorizer).refusal(eq(ROLE), eq(ACCOUNT), eq(redshift), eq(List.of(
                new Permission("secretsmanager:GetResourcePolicy", SECRET),
                new Permission("secretsmanager:GetSecretValue", SECRET),
                new Permission("secretsmanager:DescribeSecret", SECRET),
                new Permission("secretsmanager:ListSecretVersionIds", SECRET),
                new Permission("secretsmanager:GetRandomPassword", "*"),
                new Permission("secretsmanager:ListSecrets", "*"))));
    }

    @Test
    void aSecretNamedByArnIsReadInTheRegionOfItsArn() {
        secret(SECRET, "eu-west-1", "{\"username\":\"svc\",\"password\":\"pw\"}");

        assertEquals(SECRET, reader.read(SERVICE, ROLE, ACCOUNT, SECRET, REGION).arn());
        assertEquals("eu-west-1", AwsArnUtils.regionOrDefault(SECRET, REGION));
        assertEquals(REGION, AwsArnUtils.regionOrDefault("db", REGION));
    }

    @Test
    void aRefusedRoleIsAccessDeniedBeforeTheValueIsRead() {
        secret("db", REGION, "{}");
        when(authorizer.refusal(any(), any(), any(ServiceCaller.class), anyList())).thenReturn(Optional.of("not authorized"));

        SecretReadException error = assertThrows(SecretReadException.class,
                () -> reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION));

        assertEquals(Failure.ACCESS_DENIED, error.failure());
        assertEquals("not authorized", error.getMessage());
        verify(secretsManager, never()).getSecretValue(any(), any(), any(), any());
    }

    @Test
    void aSecretSecretsManagerCannotFindIsUnreadable() {
        when(secretsManager.describeSecret("db", REGION))
                .thenThrow(new AwsException("ResourceNotFoundException", "Secret not found", 400));

        SecretReadException error = assertThrows(SecretReadException.class,
                () -> reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION));

        assertEquals(Failure.UNREADABLE, error.failure());
    }

    @Test
    void aValueThatIsNotAJsonObjectIsReportedAsSuch() {
        secret("db", REGION, "plain text");
        assertEquals(Failure.NOT_A_JSON_OBJECT, assertThrows(SecretReadException.class,
                () -> reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION)).failure());

        secret("db", REGION, "[1]");
        assertEquals(Failure.NOT_A_JSON_OBJECT, assertThrows(SecretReadException.class,
                () -> reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION)).failure());
    }

    @Test
    void anObjectWithoutUsernameAndPasswordHasNoCredentials() {
        secret("db", REGION, "{\"username\":\"svc\"}");

        RoleSecret read = reader.read(SERVICE, ROLE, ACCOUNT, "db", REGION);

        assertEquals(Failure.NO_CREDENTIALS, assertThrows(SecretReadException.class, read::credentials).failure());
    }
}

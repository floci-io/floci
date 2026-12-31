package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.ParameterAlreadyExistsException;
import software.amazon.awssdk.services.ssm.model.ParameterHistory;
import software.amazon.awssdk.services.ssm.model.ParameterMetadata;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code LastModifiedUser} on DescribeParameters and GetParameterHistory names the caller that wrote each version. */
@QuarkusTest
class SsmLastModifiedUserIntegrationTest {

    @ParameterizedTest
    @CsvSource({"us-east-1,111111111111,aws", "cn-north-1,333333333333,aws-cn",
            "us-gov-west-1,444444444444,aws-us-gov"})
    void anAccountRootWriterIsTheAccountsRoot(String region, String account, String partition) {
        String name = "/last-modified-user/" + UUID.randomUUID();
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), account, Region.of(region))) {
            ssm.putParameter(r -> r.name(name).type("String").value("v1"));
            try {
                String root = "arn:" + partition + ":iam::" + account + ":root";
                assertEquals(root, metadata(ssm, name).lastModifiedUser());
                assertEquals(List.of(root), writers(ssm, name));
            } finally {
                ssm.deleteParameter(r -> r.name(name));
            }
        }
    }

    @Test
    void eachVersionKeepsItsWriterAndARefusedWriteChangesNothing() {
        String name = "/last-modified-user/" + UUID.randomUUID();
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1)) {
            String alice = "ssm-writer-a-" + UUID.randomUUID().toString().substring(0, 8);
            String bob = "ssm-writer-b-" + UUID.randomUUID().toString().substring(0, 8);
            String aliceArn = iam.createUser(r -> r.userName(alice)).user().arn();
            String bobArn = iam.createUser(r -> r.userName(bob)).user().arn();
            AccessKey aliceKey = iam.createAccessKey(r -> r.userName(alice)).accessKey();
            AccessKey bobKey = iam.createAccessKey(r -> r.userName(bob)).accessKey();
            try (SsmClient asAlice = ssmAs(aliceKey); SsmClient asBob = ssmAs(bobKey)) {
                asAlice.putParameter(r -> r.name(name).type("String").value("v1"));
                try {
                    asBob.putParameter(r -> r.name(name).value("v2").overwrite(true));
                    assertThrows(ParameterAlreadyExistsException.class,
                            () -> asAlice.putParameter(r -> r.name(name).type("String").value("v3")));

                    assertEquals(bobArn, metadata(asBob, name).lastModifiedUser());
                    assertEquals(List.of(aliceArn, bobArn), writers(asBob, name));
                } finally {
                    asBob.deleteParameter(r -> r.name(name));
                }
            }
        }
    }

    @Test
    void aRoleSessionWriterIsItsAssumedRoleSession() {
        String name = "/last-modified-user/" + UUID.randomUUID();
        String role = "ssm-writer-role-" + UUID.randomUUID().toString().substring(0, 8);
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1);
             StsClient sts = AwsTestClients.create(StsClient.builder(), "test", Region.US_EAST_1)) {
            String roleArn = iam.createRole(r -> r.roleName(role).assumeRolePolicyDocument("""
                    {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                     "Principal":{"AWS":"arn:aws:iam::000000000000:root"},"Action":"sts:AssumeRole"}]}
                    """)).role().arn();
            Credentials session = sts.assumeRole(r -> r.roleArn(roleArn).roleSessionName("writer")).credentials();
            try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(),
                    AwsSessionCredentials.create(session.accessKeyId(), session.secretAccessKey(),
                            session.sessionToken()),
                    Region.US_EAST_1, URI.create("http://localhost:" + RestAssured.port))) {
                ssm.putParameter(r -> r.name(name).type("String").value("v1"));
                try {
                    String sessionArn = "arn:aws:sts::000000000000:assumed-role/" + role + "/writer";
                    assertEquals(sessionArn, metadata(ssm, name).lastModifiedUser());
                    assertEquals(List.of(sessionArn), writers(ssm, name));
                } finally {
                    ssm.deleteParameter(r -> r.name(name));
                }
            }
        }
    }

    private static SsmClient ssmAs(AccessKey key) {
        return AwsTestClients.create(SsmClient.builder(), key.accessKeyId(), key.secretAccessKey(), Region.US_EAST_1);
    }

    private static ParameterMetadata metadata(SsmClient ssm, String name) {
        List<ParameterMetadata> parameters = ssm.describeParameters(r -> r.parameterFilters(
                f -> f.key("Name").option("Equals").values(name))).parameters();
        assertEquals(1, parameters.size());
        return parameters.getFirst();
    }

    private static List<String> writers(SsmClient ssm, String name) {
        return ssm.getParameterHistory(r -> r.name(name)).parameters().stream()
                .map(ParameterHistory::lastModifiedUser)
                .toList();
    }
}

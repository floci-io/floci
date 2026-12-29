package io.floci.aws.services.redshift.proxy;

import io.floci.aws.services.iam.ServiceCaller;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RedshiftRoleCallerTest {

    private static final String ACCOUNT = "123456789012";
    private static final String CLUSTER = "arn:aws:redshift:us-west-2:123456789012:cluster:my-cluster";
    private static final String WORKGROUP =
            "arn:aws:redshift-serverless:us-west-2:123456789012:workgroup/11111111-2222-3333-4444-555555555555";

    private static ServiceCaller service(String resourceArn, String user) {
        return new RedshiftRoleCaller(ACCOUNT, List.of(), resourceArn, user).service();
    }

    @Test
    void aClustersUserAssumesTheRoleWithTheirArnAsTheExternalId() {
        ServiceCaller caller = service(CLUSTER, "user1");

        assertEquals(List.of("redshift.amazonaws.com"), caller.principals());
        assertEquals("redshift.us-west-2.amazonaws.com", caller.regionalPrincipal());
        assertEquals(CLUSTER, caller.sourceArn());
        assertEquals(ACCOUNT, caller.sourceAccount());
        assertEquals(Map.of("sts:ExternalId",
                List.of("arn:aws:redshift:us-west-2:123456789012:dbuser:my-cluster/user1")), caller.requestKeys());
    }

    @Test
    void aWorkgroupsUserHasTheServerlessFormAndEitherPrincipal() {
        ServiceCaller caller = service(WORKGROUP, "IAMR:etl");

        assertEquals(List.of("redshift-serverless.amazonaws.com", "redshift.amazonaws.com"), caller.principals());
        assertEquals(WORKGROUP, caller.sourceArn());
        assertEquals(Map.of("sts:ExternalId", List.of("arn:aws:redshift:us-west-2:123456789012:dbuser:"
                + "serverless-123456789012-11111111-2222-3333-4444-555555555555/IAMR:etl")), caller.requestKeys());
    }

    @Test
    void theExternalIdIsInTheClustersPartitionAndTakesAUserNameAsItIs() {
        ServiceCaller caller = service("arn:aws-cn:redshift:cn-north-1:123456789012:cluster:c", "a$1\\b");

        assertEquals(Map.of("sts:ExternalId",
                List.of("arn:aws-cn:redshift:cn-north-1:123456789012:dbuser:c/a$1\\b")), caller.requestKeys());
    }

    @Test
    void withoutAUserThereIsNoExternalIdAndWithoutAClusterNoRegion() {
        assertEquals(Map.of(), service(CLUSTER, null).requestKeys());

        ServiceCaller unknown = new RedshiftRoleCaller(ACCOUNT, List.of()).service();
        assertEquals(List.of("redshift.amazonaws.com"), unknown.principals());
        assertNull(unknown.regionalPrincipal());
        assertNull(unknown.sourceArn());
        assertEquals(Map.of(), unknown.requestKeys());
    }

    @Test
    void aCommandsRoleIsAskedForTheOneActionTheVendoredSourcesGiveIt() {
        // The Database Developer Guide's Lambda UDF page, and AWS's post on a remote inference model.
        assertEquals("lambda:InvokeFunction", RedshiftRoleCaller.commandAction("CREATE EXTERNAL FUNCTION"));
        assertEquals("sagemaker:InvokeEndpoint", RedshiftRoleCaller.commandAction("CREATE MODEL"));
        assertThrows(IllegalStateException.class, () -> RedshiftRoleCaller.commandAction("CREATE LIBRARY"));
    }
}

package io.floci.aws.services.lambda;

import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.LambdaFunctionConfiguration;

import java.net.URI;
import java.util.UUID;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3LambdaDeliveryIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectMock
    LambdaExecutorService executor;

    @Test
    void objectEventNeedsPermissionToInvokeTheFunction() throws Exception {
        String account = "000000000000";
        String name = "delivery-" + UUID.randomUUID();
        Region region = Region.US_EAST_1;
        when(executor.invoke(any(), any(), eq(InvocationType.Event), anyInt(), any(), any()))
                .thenReturn(new InvokeResult());
        try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), account, region);
             S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, region)) {
            String arn = LambdaFunctionUrlFixtures.createFunction(lambda, name, account, region, endpoint, cleanup);
            s3.createBucket(r -> r.bucket(name));
            try {
                s3.putBucketNotificationConfiguration(r -> r.bucket(name).skipDestinationValidation(true)
                        .notificationConfiguration(n -> n.lambdaFunctionConfigurations(LambdaFunctionConfiguration
                                .builder().lambdaFunctionArn(arn).eventsWithStrings("s3:ObjectCreated:*").build())));
                s3.putObject(r -> r.bucket(name).key("blocked"), RequestBody.fromString("first"));
                verify(executor, never()).invoke(any(), any(), eq(InvocationType.Event), anyInt(), any(), any());

                lambda.addPermission(r -> r.functionName(name).statementId("allow-bucket").action("lambda:InvokeFunction")
                        .principal("s3.amazonaws.com").sourceArn("arn:aws:s3:::" + name).sourceAccount(account));
                s3.putObject(r -> r.bucket(name).key("allowed"), RequestBody.fromString("second"));
                verify(executor).invoke(any(), any(), eq(InvocationType.Event), anyInt(), any(), any());
            } finally {
                s3.deleteObject(r -> r.bucket(name).key("blocked"));
                s3.deleteObject(r -> r.bucket(name).key("allowed"));
                s3.deleteBucket(r -> r.bucket(name));
            }
        }
    }
}

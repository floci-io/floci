package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.ServiceDetail;

import java.net.URI;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * An AWS interface service reports the private DNS name its endpoints answer to. Terraform's
 * aws_vpc_endpoint_service data source reads it to name the private hosted zone that shares a
 * centralised endpoint with other VPCs.
 */
@QuarkusTest
class Ec2EndpointServicePrivateDnsNameIntegrationTest {

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void aRequestedServiceReportsItsPrivateDnsName() {
        try (Ec2Client ec2 = client()) {
            ServiceDetail ecrApi = describe(ec2, "com.amazonaws.us-east-1.ecr.api");

            assertEquals("api.ecr.us-east-1.amazonaws.com", ecrApi.privateDnsName());
        }
    }

    @Test
    void theNameFollowsTheServiceNotItsEndpointServiceName() {
        try (Ec2Client ec2 = client()) {
            assertEquals("*.dkr.ecr.us-east-1.amazonaws.com",
                    describe(ec2, "com.amazonaws.us-east-1.ecr.dkr").privateDnsName());
            assertEquals("kinesis.us-east-1.amazonaws.com",
                    describe(ec2, "com.amazonaws.us-east-1.kinesis-streams").privateDnsName());
        }
    }

    @Test
    void aServiceOnTheDualStackSuffixAloneReportsItsNameThere() {
        try (Ec2Client ec2 = client()) {
            assertEquals("eks-auth.us-east-1.api.aws",
                    describe(ec2, "com.amazonaws.us-east-1.eks-auth").privateDnsName());
            assertEquals("eks.us-east-1.amazonaws.com",
                    describe(ec2, "com.amazonaws.us-east-1.eks").privateDnsName());
        }
    }

    /**
     * The hosts botocore's endpoint ruleset gives eks-auth in each partition, and the ones AWS documents
     * for S3 Vectors and Aurora DSQL.
     */
    @ParameterizedTest
    @CsvSource({
            "com.amazonaws.us-east-1.eks-auth, us-east-1, eks-auth.us-east-1.api.aws",
            "com.amazonaws.us-gov-east-1.eks-auth, us-gov-east-1, eks-auth.us-gov-east-1.api.aws",
            "cn.com.amazonaws.cn-north-1.eks-auth, cn-north-1, eks-auth.cn-north-1.api.amazonwebservices.com.cn",
            "com.amazonaws.eusc-de-east-1.eks-auth, eusc-de-east-1, eks-auth.eusc-de-east-1.api.amazonwebservices.eu",
            "com.amazonaws.us-west-2.s3vectors, us-west-2, s3vectors.us-west-2.api.aws",
            "com.amazonaws.us-east-1.dsql, us-east-1, dsql.us-east-1.api.aws"})
    void theDualStackSuffixIsThePartitionsOwn(String serviceName, String region, String expected) {
        assertEquals(expected, Ec2Service.awsServicePrivateDnsName(serviceName, region));
    }

    @Test
    void aServiceNameFilterOverTheCatalogReportsThePrivateDnsName() {
        try (Ec2Client ec2 = client()) {
            List<ServiceDetail> details = ec2.describeVpcEndpointServices(r -> r.filters(
                    Filter.builder().name("service-name").values("com.amazonaws.us-east-1.sts").build()))
                    .serviceDetails();

            assertEquals(1, details.size());
            assertEquals("sts.us-east-1.amazonaws.com", details.get(0).privateDnsName());
        }
    }

    @Test
    void servicesWithoutAModelledPrivateNameReportNone() {
        try (Ec2Client ec2 = client()) {
            for (String name : List.of(
                    "com.amazonaws.us-east-1.iot.data",
                    "com.amazonaws.us-east-1.s3",
                    "com.amazonaws.us-east-1.dynamodb",
                    "com.amazonaws.vpce.us-east-1.vpce-svc-0123456789abcdef0")) {
                assertNull(describe(ec2, name).privateDnsName(), name);
            }
        }
    }

    private static ServiceDetail describe(Ec2Client ec2, String serviceName) {
        List<ServiceDetail> details = ec2.describeVpcEndpointServices(r -> r.serviceNames(serviceName))
                .serviceDetails();
        assertEquals(1, details.size());
        return details.get(0);
    }

    private Ec2Client client() {
        return AwsTestClients.create(Ec2Client.builder(), "000000000000", Region.US_EAST_1, endpoint);
    }
}

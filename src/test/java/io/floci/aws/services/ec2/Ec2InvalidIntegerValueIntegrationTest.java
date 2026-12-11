package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.concurrent.atomic.AtomicLong;

import static io.floci.aws.services.ec2.Ec2QueryCalls.dryRun;
import static io.floci.aws.services.ec2.Ec2QueryCalls.params;
import static org.hamcrest.Matchers.equalTo;

/**
 * An integer or long member that isn't an integer, or is past the integer range, is refused with
 * {@code InvalidParameterValue} "Invalid integer value ...", as AWS refuses it (measured in us-east-1), on the real call
 * and, ahead of {@code DryRunOperation}, on a dry run.
 */
@QuarkusTest
class Ec2InvalidIntegerValueIntegrationTest {

    private static final AtomicLong ACCOUNTS = new AtomicLong(726600000000L);

    private final String account = Long.toString(ACCOUNTS.incrementAndGet());

    /** Measured on AWS's real calls. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeInstances|MaxResults=abc|abc",
            "DescribeInstances|MaxResults=1.5|1.5",
            "DescribeInstances|MaxResults=99999999999|99999999999",
            "DescribeDhcpOptions|MaxResults=abc|abc",
            "DescribeTags|MaxResults=abc|abc",
            "DescribeEgressOnlyInternetGateways|MaxResults=abc|abc",
            "DescribeInstanceTypeOfferings|MaxResults=abc|abc",
            "DescribeNetworkInterfaces|MaxResults=abc|abc",
            "DescribeNetworkInterfacePermissions|MaxResults=abc|abc",
            "DescribeInstanceCreditSpecifications|MaxResults=abc|abc",
            "DescribeSpotPriceHistory|MaxResults=abc|abc",
            "DescribeInstanceConnectEndpoints|MaxResults=abc|abc",
            "GetManagedPrefixListEntries|PrefixListId=pl-12345678&TargetVersion=abc|abc"
    })
    void theRealCallRefusesAnIntegerThatIsNotAnInteger(String action, String query, String value) {
        assertInvalidInteger(QueryRequests.request(account, "ec2", action).formParams(params(query)).post("/"),
                value);
    }

    /** Measured on AWS with dry runs: the value is refused before the dry run is answered. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "CreateNetworkAclEntry|NetworkAclId=acl-12345678&RuleNumber=abc&Protocol=-1&RuleAction=allow"
                    + "&Egress=false&CidrBlock=10.0.0.0/8",
            "CreateManagedPrefixList|PrefixListName=p&MaxEntries=abc&AddressFamily=IPv4",
            "ModifyManagedPrefixList|PrefixListId=pl-12345678&CurrentVersion=abc",
            "AttachNetworkInterface|NetworkInterfaceId=eni-12345678&InstanceId=i-12345678&DeviceIndex=abc",
            "AuthorizeSecurityGroupIngress|GroupId=sg-12345678&IpPermissions.1.IpProtocol=tcp"
                    + "&IpPermissions.1.FromPort=abc&IpPermissions.1.ToPort=22"
                    + "&IpPermissions.1.IpRanges.1.CidrIp=10.0.0.0/8",
            "DescribeNetworkInterfaces|MaxResults=abc",
            "ModifyIpamPool|IpamPoolId=ipam-pool-12345678&AllocationMinNetmaskLength=abc",
            "RunInstances|ImageId=ami-12345678&MinCount=abc&MaxCount=1",
            "CreateCapacityReservation|InstanceType=t3.micro&InstancePlatform=Linux/UNIX"
                    + "&AvailabilityZone=us-east-1a&InstanceCount=abc"
    })
    void aDryRunRefusesAnIntegerThatIsNotAnIntegerFirst(String action, String query) {
        assertInvalidInteger(dryRun(account, action, query), "abc");
    }

    /** The value is echoed, a character an XML document can't carry replaced, so the answer stays readable. */
    @Test
    void aValueWithACharacterXmlCannotCarryIsEchoedReadably() {
        assertInvalidInteger(QueryRequests.request(account, "ec2", "DescribeInstances")
                .formParam("MaxResults", "1\u00012").post("/"), "1\uFFFD2");
    }

    private static void assertInvalidInteger(Response response, String value) {
        response.then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", equalTo("Invalid integer value " + value));
    }
}

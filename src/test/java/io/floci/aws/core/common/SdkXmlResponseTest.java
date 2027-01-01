package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SdkXmlResponseTest {

    private static String read(String target, String xml) {
        String[] action = target.split(":");
        return SdkResponseReader.read(SdkModels.service(action[0]).orElseThrow(), action[1],
                SdkXmlResponse.json(SdkModels.service(action[0]).orElseThrow(), action[1], xml)).toString();
    }

    private static String result(String operation, String content) {
        return "<" + operation + "Response xmlns=\"urn:x\"><" + operation + "Result>" + content + "</" + operation
                + "Result><ResponseMetadata><RequestId>r</RequestId></ResponseMetadata></" + operation + "Response>";
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "GetRole|<Role><Path>/</Path><MaxSessionDuration>3600</MaxSessionDuration><CreateDate>2026-12-28T09:21:20Z</CreateDate><RoleLastUsed/><Description></Description></Role>|{'Role':{'CreateDate':'2026-12-28T09:21:20Z','Description':'','MaxSessionDuration':3600,'Path':'/','RoleLastUsed':{}}}",
            "ListRoles|<IsTruncated>false</IsTruncated><Roles><member><RoleName>a</RoleName></member><member><RoleName>b</RoleName></member></Roles>|{'IsTruncated':false,'Roles':[{'RoleName':'a'},{'RoleName':'b'}]}",
            "ListRoles|<Roles/>|{'Roles':[]}",
            "GetAccountSummary|<SummaryMap><entry><key>Users</key><value>2</value></entry><entry><key>Groups</key><value>0</value></entry></SummaryMap>|{'SummaryMap':{'Users':2,'Groups':0}}",
            "GetRole|<Unknown>1</Unknown>|{}",
    })
    void aQueryAnswer_isReadFromItsResult(String operation, String content, String expected) {
        assertEquals(expected.replace('\'', '"'), read(
                "iam:" + Character.toLowerCase(operation.charAt(0)) + operation.substring(1),
                result(operation, content)));
    }

    @Test
    void aListWhoseItemsHaveANameOfTheirOwn_keepsThem() {
        assertEquals("{\"DbInstances\":[{\"DbInstanceIdentifier\":\"a\"},{\"DbInstanceIdentifier\":\"b\"}]}",
                read("rds:describeDBInstances", result("DescribeDBInstances", "<DBInstances><DBInstance>"
                        + "<DBInstanceIdentifier>a</DBInstanceIdentifier></DBInstance><DBInstance>"
                        + "<DBInstanceIdentifier>b</DBInstanceIdentifier></DBInstance></DBInstances>")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "ec2:describeVpcs|<vpcSet/>|{'Vpcs':[]}",
            "ec2:describeVpcs|<vpcSet><item><vpcId>v</vpcId><isDefault>true</isDefault><tagSet><item><key>k</key><value/></item></tagSet></item></vpcSet>|{'Vpcs':[{'IsDefault':true,'Tags':[{'Key':'k','Value':''}],'VpcId':'v'}]}",
            "ec2:describeLaunchTemplateVersions|<launchTemplateVersionSet><item><launchTemplateData><networkInterfaceSet><item><groupSet><groupId>a</groupId><groupId>b</groupId></groupSet></item></networkInterfaceSet></launchTemplateData></item></launchTemplateVersionSet>|{'LaunchTemplateVersions':[{'LaunchTemplateData':{'NetworkInterfaces':[{'Groups':['a','b']}]}}]}",
            "ec2:describeRegions|<regionInfo><item><regionName>r</regionName><regionEndpoint>e</regionEndpoint></item></regionInfo>|{'Regions':[{'Endpoint':'e','RegionName':'r'}]}",
    })
    void anEc2Answer_isReadFromItsRoot(String target, String content, String expected) {
        assertEquals(expected.replace('\'', '"'),
                read(target, "<Response xmlns=\"urn:x\"><requestId>r</requestId>" + content + "</Response>"));
    }

    @Test
    void anActionWithoutAnOutput_givesNothing() {
        assertEquals("{}", read("iam:deleteRole",
                "<DeleteRoleResponse><ResponseMetadata><RequestId>r</RequestId></ResponseMetadata></DeleteRoleResponse>"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"<vpcSet><item><vpcId>\u0001</vpcId></item></vpcSet>", "<vpcSet><item>"})
    void anAnswerThatIsNotXml_isRefused(String content) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> read("ec2:describeVpcs", "<DescribeVpcsResponse>" + content + "</DescribeVpcsResponse>"));
        assertEquals("The response of DescribeVpcs could not be read: it is not well-formed XML", refusal.getMessage());
    }

    @Test
    void aNumberThatIsNone_isRefused() {
        AwsException refusal = assertThrows(AwsException.class, () -> read("iam:getRole",
                result("GetRole", "<Role><MaxSessionDuration>long</MaxSessionDuration></Role>")));
        assertEquals("The response of GetRole could not be read: For input string: \"long\"", refusal.getMessage());
    }
}

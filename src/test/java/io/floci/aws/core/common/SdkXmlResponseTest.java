package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;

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

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '\0', value = {
            "ec2:describeVpcs|<vpcSet/>|{'Vpcs':[]}",
            "ec2:describeVpcs|<vpcSet><item><vpcId>v</vpcId><isDefault>true</isDefault><tagSet><item><key>k</key><value/></item></tagSet></item></vpcSet>|{'Vpcs':[{'IsDefault':true,'Tags':[{'Key':'k','Value':''}],'VpcId':'v'}]}",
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
}

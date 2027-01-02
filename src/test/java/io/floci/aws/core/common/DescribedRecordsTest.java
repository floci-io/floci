package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Records are read from a listing response as botocore's XML parser reads them, by the layout the table gives. */
class DescribedRecordsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static DescribedRecords.Through through(String layout) {
        JsonNode section = MAPPER.readTree("""
                {"rds": {"ExportTaskIdentifier": {"operation": "DescribeExportTasks", "records": "ExportTasks",
                  "shape": "ExportTask", "arn": "SourceArn", "layouts": {"rds": %s}}}}""".formatted(layout));
        return DescribedRecords.throughs(section).get("rds").get("ExportTaskIdentifier");
    }

    private static DescribedRecords.Finding finding(String spec) {
        JsonNode section = MAPPER.readTree("{\"ec2\": {\"instance\": {\"AttachmentId\": [%s]}}}".formatted(spec));
        return DescribedRecords.findings(section).get("ec2").get("instance").get("AttachmentId").getFirst();
    }

    /**
     * A record holding what a member names gives the id its structure holding it holds: each structure a list
     * {@code within} the record lists, the value found through each entry of a list on its path, and the record itself
     * where the finding names no structure. A client the table lays out no records of finds none.
     */
    @Test
    void theRecordsHoldingAValueGiveTheIdOfEachStructureHoldingIt() {
        DescribedRecords.Finding instances = finding("""
                {"operation": "DescribeInstances", "records": "Reservations",
                  "matches": [{"within": "Instances", "value": "NetworkInterfaces.Attachment.AttachmentId",
                    "id": "InstanceId"}],
                  "layouts": {"ec2": {"records": {"element": "reservationSet", "item": "item"}, "members": {
                    "Instances": {"element": "instancesSet", "item": "item", "members": {
                      "InstanceId": {"element": "instanceId"},
                      "NetworkInterfaces": {"element": "networkInterfaceSet", "item": "item", "members": {
                        "Attachment": {"element": "attachment", "members": {
                          "AttachmentId": {"element": "attachmentId"}}}}}}}}}}}""");
        String response = """
                <DescribeInstancesResponse><requestId>r</requestId><reservationSet><item><instancesSet>
                  <item><instanceId>i-1</instanceId><networkInterfaceSet>
                    <item><attachment><attachmentId>eni-attach-0</attachmentId></attachment></item>
                    <item><attachment><attachmentId>eni-attach-1</attachmentId></attachment></item>
                  </networkInterfaceSet></item>
                  <item><instanceId>i-2</instanceId><networkInterfaceSet>
                    <item><attachment><attachmentId>eni-attach-2</attachmentId></attachment></item>
                  </networkInterfaceSet></item>
                </instancesSet></item></reservationSet></DescribeInstancesResponse>""";
        assertEquals(Set.of("i-1"), DescribedRecords.found(instances, "ec2", response, "eni-attach-1"));
        assertEquals(Set.of("i-2"), DescribedRecords.found(instances, "ec2", response, "eni-attach-2"));
        assertEquals(Set.of(), DescribedRecords.found(instances, "ec2", response, "eni-attach-9"));
        assertEquals(Set.of(), DescribedRecords.found(instances, "rds", response, "eni-attach-1"));

        DescribedRecords.Finding associations = finding("""
                {"operation": "DescribeIamInstanceProfileAssociations", "request": "AssociationId.1",
                  "records": "IamInstanceProfileAssociations",
                  "matches": [{"value": "AssociationId", "id": "InstanceId"}],
                  "layouts": {"ec2": {"records": {"element": "iamInstanceProfileAssociationSet", "item": "item"},
                    "members": {"AssociationId": {"element": "associationId"},
                      "InstanceId": {"element": "instanceId"}}}}}""");
        assertEquals("AssociationId.1", associations.request());
        assertEquals(Set.of("i-3"), DescribedRecords.found(associations, "ec2", """
                <R><iamInstanceProfileAssociationSet><item><associationId>iip-assoc-3</associationId>
                  <instanceId>i-3</instanceId></item></iamInstanceProfileAssociationSet></R>""", "iip-assoc-3"));
    }

    /**
     * A Query response lists the records in its result, each written under its entry's element or any other, each
     * member under its own element or the one the layout names, a list as its entries, a map left out.
     */
    @Test
    void aQueryResponsesRecordsAreReadFromItsResultWhateverEachEntryIsNamed() {
        DescribedRecords.Through exports = through("""
                {"records": {"item": "ExportTask"}, "members": {"SourceArn": {}, "Kind": {"element": "SourceType"},
                  "ExportOnly": {"item": "member"}, "Settings": {"map": true},
                  "Target": {"members": {"Bucket": {"element": "S3Bucket"}}}}}""");
        String response = """
                <DescribeExportTasksResponse xmlns="http://rds.amazonaws.com/doc/2014-10-31/">
                  <DescribeExportTasksResult><ExportTasks>
                    <ExportTask><SourceArn>arn:a</SourceArn><SourceType>SNAPSHOT</SourceType>
                      <ExportOnly><member>db</member><other>db.table</other></ExportOnly>
                      <Settings><entry><key>k</key><value>v</value></entry></Settings>
                      <Target><S3Bucket>bucket</S3Bucket></Target></ExportTask>
                    <member><SourceArn>arn:b</SourceArn><ExportOnly/></member>
                  </ExportTasks></DescribeExportTasksResult>
                  <ResponseMetadata><RequestId>r</RequestId></ResponseMetadata>
                </DescribeExportTasksResponse>""";
        List<JsonNode> records = DescribedRecords.listed(exports, "rds", response);
        assertEquals(2, records.size());
        assertEquals(MAPPER.readTree("""
                {"SourceArn": "arn:a", "Kind": "SNAPSHOT", "ExportOnly": ["db", "db.table"],
                 "Target": {"Bucket": "bucket"}}"""), records.get(0));
        assertEquals(MAPPER.readTree("{\"SourceArn\": \"arn:b\", \"ExportOnly\": []}"), records.get(1));
        assertEquals(List.of(), DescribedRecords.listed(exports, "docdb", response));
    }

    /** An EC2 response lists its records in the root, and a flattened list's entries stand in the record itself. */
    @Test
    void anEc2ResponsesRecordsAreReadFromItsRootAndAFlattenedListFromTheRecord() {
        DescribedRecords.Through exports = through("""
                {"records": {"element": "exportTaskSet", "item": "item"}, "members": {"SourceArn": {},
                  "Groups": {"item": "groupId", "flattened": true}}}""");
        String response = """
                <DescribeExportTasksResponse><requestId>r</requestId><exportTaskSet>
                  <item><SourceArn>arn:c</SourceArn><groupId>g-1</groupId><groupId>g-2</groupId></item>
                </exportTaskSet></DescribeExportTasksResponse>""";
        assertEquals(List.of(MAPPER.readTree("{\"SourceArn\": \"arn:c\", \"Groups\": [\"g-1\", \"g-2\"]}")),
                DescribedRecords.listed(exports, "rds", response));
    }

    /** A scalar written twice in one record is no record botocore reads, and is refused. */
    @Test
    void aScalarWrittenTwiceIsRefused() {
        DescribedRecords.Through exports = through("""
                {"records": {"item": "member"}, "members": {"SourceArn": {}}}""");
        String response = "<R><Result><ExportTasks><member><SourceArn>a</SourceArn><SourceArn>b</SourceArn>"
                + "</member></ExportTasks></Result></R>";
        assertThrows(IllegalStateException.class, () -> DescribedRecords.listed(exports, "rds", response));
    }

    /** A section not laid out as the generator writes one is refused as the table is read. */
    @Test
    void aMalformedSectionIsRefused() {
        assertThrows(IllegalStateException.class, () -> through("{\"records\": {}, \"members\": {}}"));
        assertThrows(IllegalStateException.class, () -> through("""
                {"records": {"item": "member"}, "members": {"SourceArn": {"flattened": false}}}"""));
        assertThrows(IllegalStateException.class, () -> through("""
                {"records": {"item": "member"}, "members": {"SourceArn": {"unknown": "x"}}}"""));
        JsonNode held = MAPPER.readTree("""
                {"rds": {"snapshot": {"operation": "DescribeDBSnapshots", "member": "DBSnapshotIdentifier",
                  "byArn": false, "records": "DBSnapshots", "shape": "DBSnapshot", "held": [[""]],
                  "layouts": {"rds": {"records": {"item": "DBSnapshot"}, "members": {}}}}}}""");
        assertThrows(IllegalStateException.class, () -> DescribedRecords.sources(held));
        assertEquals(Map.of(), DescribedRecords.sources(MAPPER.readTree("{}")));
        String layouts = "\"layouts\": {\"ec2\": {\"records\": {\"item\": \"item\"}, \"members\": {}}}";
        assertThrows(IllegalStateException.class, () -> DescribedRecords.findings(
                MAPPER.readTree("{\"ec2\": {\"instance\": {\"AttachmentId\": []}}}")));
        assertThrows(IllegalStateException.class, () -> finding(
                "{\"operation\": \"D\", \"records\": \"R\", \"matches\": [], " + layouts + "}"));
        assertThrows(IllegalStateException.class, () -> finding("{\"operation\": \"D\", \"records\": \"R\", "
                + "\"matches\": [{\"value\": \"V\"}], " + layouts + "}"));
        assertEquals(Map.of(), DescribedRecords.findings(MAPPER.readTree("{}")));
    }
}

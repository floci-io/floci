package io.floci.aws.services.opensearch;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

/** Cross-cluster connections. Unless a test says otherwise, its statuses and messages were captured from AWS. */
@QuarkusTest
class OpenSearchConnectionIntegrationTest {

    private static final String CC = "/2021-01-01/opensearch/cc";
    private static final String CCS = "/2015-01-01/es/ccs";
    private static final String OTHER_ACCOUNT = "555500003002";

    private final List<String[]> created = new ArrayList<>();

    /** The connections go first: a domain that has one is not deleted. */
    @AfterEach
    void deleteDomains() {
        for (String[] domain : created) {
            List<String> ids = post(domain[0], CC + "/outboundConnection/search", "{}").extract()
                    .path("Connections.ConnectionId");
            ids.forEach(id -> change(domain[0], "delete", CC + "/outboundConnection/" + id));
        }
        created.forEach(domain -> change(domain[0], "delete", "/2021-01-01/opensearch/domain/" + domain[1]));
    }

    @Test
    void aConnectionToAnotherAccountIsAcceptedAndDeleted() {
        String account = "555500003001";
        createDomain(account, "ccs-local", "OpenSearch_2.19");
        createDomain(OTHER_ACCOUNT, "ccs-remote", "OpenSearch_2.17");
        String id = create(account, "ccs-local", OTHER_ACCOUNT, "ccs-remote", "peer").statusCode(200)
                .body("ConnectionStatus.StatusCode", equalTo("VALIDATING"))
                .body("ConnectionStatus.Message", nullValue())
                .body("ConnectionAlias", equalTo("peer"))
                .body("ConnectionMode", equalTo("DIRECT"))
                .body("ConnectionProperties.CrossClusterSearch.SkipUnavailable", equalTo("ENABLED"))
                .body("RemoteDomainInfo.AWSDomainInformation.OwnerId", equalTo(OTHER_ACCOUNT))
                .extract().path("ConnectionId");
        describe(account, "outbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("PENDING_ACCEPTANCE"));
        describe(account, "inbound", "connection-id", id).body("Connections", empty());
        describe(OTHER_ACCOUNT, "inbound", "local-domain-info.domain-name", "ccs-local")
                .body("Connections.ConnectionId", contains(id))
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("PENDING_ACCEPTANCE"))
                .body("Connections[0].ConnectionAlias", nullValue());

        change(account, "put", CC + "/inboundConnection/" + id + "/accept").statusCode(404)
                .body("__type", containsString("ResourceNotFoundException"))
                .body("message", equalTo("Connection ID " + id + " does not exist"));
        change(OTHER_ACCOUNT, "put", CC + "/inboundConnection/" + id + "/accept").statusCode(200)
                .body("Connection.ConnectionStatus.StatusCode", equalTo("APPROVED"));
        describe(OTHER_ACCOUNT, "inbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("ACTIVE"))
                .body("Connections[0].ConnectionStatus.Message", equalTo("None"));
        describe(account, "outbound", "remote-domain-info.owner-id", OTHER_ACCOUNT)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("ACTIVE"));

        for (String[] domain : new String[][] {{account, "ccs-local"}, {OTHER_ACCOUNT, "ccs-remote"}}) {
            change(domain[0], "delete", "/2021-01-01/opensearch/domain/" + domain[1]).statusCode(400)
                    .body("__type", containsString("ValidationException"));
        }
        change(OTHER_ACCOUNT, "delete", CC + "/inboundConnection/" + id).statusCode(200)
                .body("Connection.ConnectionStatus.StatusCode", equalTo("DELETING"))
                .body("Connection.ConnectionStatus.Message", equalTo("None"));
        describe(account, "outbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("DELETED"));
        change(account, "delete", CC + "/outboundConnection/" + id).statusCode(200)
                .body("Connection.ConnectionStatus.StatusCode", equalTo("DELETED"));
        change(account, "delete", "/2021-01-01/opensearch/domain/ccs-local").statusCode(200);
    }

    @Test
    void aRejectedConnectionIsOnlyRemovedFromItsLocalDomain() {
        String account = "555500003003";
        createDomain(account, "ccs-a", "OpenSearch_2.19");
        createDomain(account, "ccs-b", "OpenSearch_2.19");
        String id = create(account, "ccs-a", account, "ccs-b", "peer").statusCode(200).extract().path("ConnectionId");
        create(account, "ccs-a", account, "ccs-b", "other").statusCode(409)
                .body("__type", containsString("ResourceAlreadyExistsException"));

        change(account, "put", CC + "/inboundConnection/" + id + "/reject").statusCode(200)
                .body("Connection.ConnectionStatus.StatusCode", equalTo("REJECTING"));
        describe(account, "outbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("REJECTED"));
        change(account, "put", CC + "/inboundConnection/" + id + "/reject").statusCode(200)
                .body("Connection.ConnectionStatus.StatusCode", equalTo("REJECTED"));
        change(account, "delete", CC + "/inboundConnection/" + id).statusCode(400)
                .body("__type", containsString("ValidationException"))
                .body("message", equalTo("Connection " + id
                        + " existing status is REJECTED, unable to make necessary change"));
        change(account, "delete", CC + "/outboundConnection/" + id).statusCode(200);
        describe(account, "inbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("REJECTED"));
    }

    /** From the Developer Guide's pages on upgrades and node-to-node encryption; the messages are Floci's. */
    @Test
    void aConnectedDomainKeepsWhatItsConnectionNeeds() {
        String account = "555500003007";
        createDomain(account, "ccs-a", "OpenSearch_2.17");
        createDomain(account, "ccs-b", "OpenSearch_2.17");
        String config = "/2021-01-01/opensearch/domain/ccs-b/config";
        String upgrade = "{\"DomainName\":\"%s\",\"TargetVersion\":\"OpenSearch_2.19\"}";
        String id = create(account, "ccs-a", account, "ccs-b", "peer").statusCode(200).extract().path("ConnectionId");
        post(account, "/2021-01-01/opensearch/upgradeDomain", upgrade.formatted("ccs-b")).statusCode(400)
                .body("__type", containsString("ValidationException"));
        post(account, config, "{\"NodeToNodeEncryptionOptions\":{\"Enabled\":false}}").statusCode(400);
        post(account, config, "{\"AdvancedSecurityOptions\":{\"Enabled\":false}}").statusCode(400);
        post(account, "/2021-01-01/opensearch/upgradeDomain", upgrade.formatted("ccs-a")).statusCode(200);
        post(account, "/2021-01-01/opensearch/upgradeDomain", upgrade.formatted("ccs-b")).statusCode(200);
        change(account, "delete", CC + "/outboundConnection/" + id).statusCode(200);
        post(account, config, "{\"NodeToNodeEncryptionOptions\":{\"Enabled\":false}}").statusCode(200);
    }

    @Test
    void aConnectionToAMissingDomainFailsItsValidation() {
        String account = "555500003004";
        String id = create(account, "ccs-none", account, "ccs-nothing", "peer").statusCode(200)
                .body("ConnectionStatus.StatusCode", equalTo("VALIDATING")).extract().path("ConnectionId");
        describe(account, "outbound", "connection-id", id)
                .body("Connections[0].ConnectionStatus.StatusCode", equalTo("VALIDATION_FAILED"))
                .body("Connections[0].ConnectionStatus.Message", notNullValue());
        describe(account, "inbound", "connection-id", id).body("Connections", empty());
    }

    @Test
    void requestsThatAreNotValidAreRefused() {
        String account = "555500003005";
        create(account, "ccs-a", "123456789012", "ccs-b", "peer", "123456789012").statusCode(400)
                .body("message", equalTo("OwnerId for local domain should be the same as caller account id."));
        post(account, CC + "/outboundConnection", "{\"ConnectionAlias\":\"peer\",\"LocalDomainInfo\":{"
                + "\"AWSDomainInformation\":{\"DomainName\":\"ccs-a\"}},\"RemoteDomainInfo\":{"
                + "\"AWSDomainInformation\":{\"DomainName\":\"ccs-b\",\"OwnerId\":\"" + account + "\"}}}")
                .statusCode(400).body("message", equalTo("1 validation error detected: Value null at "
                        + "'localDomainInfo.awsDomainInformation.ownerId' failed to satisfy constraint: "
                        + "Member must not be null"));
        search(account, "inbound", "connection-type", "x").statusCode(400)
                .body("message", equalTo("Invalid input filters provided"));
        post(account, CC + "/inboundConnection/search", "{\"Filters\":[{\"Values\":[\"x\"]}]}").statusCode(400)
                .body("message", equalTo("Invalid input filters provided"));
        search(account, "inbound", "", "x").statusCode(400).body("message", equalTo("2 validation errors detected: "
                + "Value '' at 'filters.1.member.name' failed to satisfy constraint: Member must satisfy regular "
                + "expression pattern: [a-zA-Z0-9\\-\\_\\.]+; Value '' at 'filters.1.member.name' failed to satisfy "
                + "constraint: Member must have length greater than or equal to 1"));
        post(account, CC + "/outboundConnection/search", "{\"NextToken\":\"not-a-token\",\"MaxResults\":10}")
                .statusCode(400).body("__type", containsString("InvalidPaginationTokenException"))
                .body("message", equalTo("Pagination token provided is invalid"));

        change(account, "put", CC + "/inboundConnection/connect-9/accept").statusCode(400)
                .body("message", equalTo("1 validation error detected: Value 'connect-9' at 'connectionId' failed to "
                        + "satisfy constraint: Member must have length greater than or equal to 10"));
        String tooLong = "c".repeat(101);
        change(account, "put", CC + "/inboundConnection/" + tooLong + "/accept").statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '[" + tooLong + "]' at "
                        + "'filters.1.member.values' failed to satisfy constraint: Member must satisfy constraint: "
                        + "[Member must have length less than or equal to 100, Member must have length greater than or "
                        + "equal to 1, Member must satisfy regular expression pattern: [a-zA-Z0-9\\-\\_\\.]+]"));
        for (String path : List.of("/inboundConnection/connection-none", "/outboundConnection/connection-none")) {
            change(account, "delete", CC + path).statusCode(404)
                    .body("message", equalTo("Connection ID connection-none does not exist"));
        }
    }

    @Test
    void theLegacyApiServesTheSameConnections() {
        String account = "555500003006";
        createDomain(account, "ccs-a", "Elasticsearch_7.10");
        createDomain(account, "ccs-b", "Elasticsearch_7.10");
        String domain = "{\"OwnerId\":\"" + account + "\",\"DomainName\":\"%s\"}";
        String id = post(account, CCS + "/outboundConnection", "{\"ConnectionAlias\":\"peer\",\"SourceDomainInfo\":"
                + domain.formatted("ccs-a") + ",\"DestinationDomainInfo\":" + domain.formatted("ccs-b") + "}")
                .statusCode(200)
                .body("ConnectionStatus.StatusCode", equalTo("VALIDATING"))
                .body("SourceDomainInfo.Region", equalTo("us-east-1"))
                .body("ConnectionMode", nullValue())
                .extract().path("CrossClusterSearchConnectionId");
        change(account, "put", CCS + "/inboundConnection/" + id + "/accept").statusCode(200)
                .body("CrossClusterSearchConnection.ConnectionStatus.StatusCode", equalTo("APPROVED"));
        legacySearch(account, "inbound", "cross-cluster-search-connection-id", id).statusCode(200)
                .body("CrossClusterSearchConnections", hasSize(1))
                .body("CrossClusterSearchConnections[0].ConnectionStatus.StatusCode", equalTo("APPROVED"));
        legacySearch(account, "outbound", "destination-domain-info.domain-name", "ccs-b").statusCode(200)
                .body("CrossClusterSearchConnections[0].ConnectionStatus.StatusCode", equalTo("ACTIVE"))
                .body("CrossClusterSearchConnections[0].ConnectionAlias", equalTo("peer"));
        describe(account, "outbound", "connection-id", id).body("Connections", hasSize(1));
        legacySearch(account, "inbound", "connection-id", id).statusCode(400)
                .body("message", equalTo("Invalid input filters provided"));
        legacySearch(account, "inbound", "", id).statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '' at 'filters.1.member.name' failed to "
                        + "satisfy constraint: Member must have length greater than or equal to 1"));
        post(account, CCS + "/inboundConnection/search", "{\"Filters\":[{\"Name\":"
                + "\"destination-domain-info.domain-name\",\"Values\":[]}]}").statusCode(400)
                .body("message", equalTo("1 validation error detected: Value '[]' at 'filters.1.member.values' failed "
                        + "to satisfy constraint: Member must have length greater than or equal to 1"));
        change(account, "delete", CCS + "/outboundConnection/" + id).statusCode(200)
                .body("CrossClusterSearchConnection.ConnectionStatus.StatusCode", equalTo("DELETING"));
        change(account, "delete", CCS + "/inboundConnection/connection-none").statusCode(404);
    }

    private void createDomain(String account, String name, String version) {
        created.add(new String[] {account, name});
        post(account, "/2021-01-01/opensearch/domain", "{\"DomainName\":\"" + name + "\",\"EngineVersion\":\""
                + version + "\",\"NodeToNodeEncryptionOptions\":{\"Enabled\":true},\"EncryptionAtRestOptions\":{"
                + "\"Enabled\":true},\"DomainEndpointOptions\":{\"EnforceHTTPS\":true},"
                + "\"AdvancedSecurityOptions\":{\"Enabled\":true,\"InternalUserDatabaseEnabled\":true,"
                + "\"MasterUserOptions\":{\"MasterUserName\":\"admin\",\"MasterUserPassword\":\"Test-pass-1\"}}}")
                .statusCode(200);
    }

    private static ValidatableResponse create(String account, String local, String remoteOwner, String remote,
                                              String alias) {
        return create(account, local, remoteOwner, remote, alias, account);
    }

    private static ValidatableResponse create(String account, String local, String remoteOwner, String remote,
                                              String alias, String localOwner) {
        String domain = "{\"AWSDomainInformation\":{\"OwnerId\":\"%s\",\"DomainName\":\"%s\",\"Region\":"
                + "\"us-east-1\"}}";
        return post(account, CC + "/outboundConnection", "{\"ConnectionAlias\":\"" + alias + "\",\"LocalDomainInfo\":"
                + domain.formatted(localOwner, local) + ",\"RemoteDomainInfo\":" + domain.formatted(remoteOwner, remote)
                + "}");
    }

    private static ValidatableResponse describe(String account, String side, String filter, String value) {
        return search(account, side, filter, value).statusCode(200).body("NextToken", nullValue());
    }

    private static ValidatableResponse search(String account, String side, String filter, String value) {
        return post(account, CC + "/" + side + "Connection/search", filter(filter, value));
    }

    private static ValidatableResponse legacySearch(String account, String side, String filter, String value) {
        return post(account, CCS + "/" + side + "Connection/search", filter(filter, value));
    }

    private static String filter(String name, String value) {
        return "{\"Filters\":[{\"Name\":\"" + name + "\",\"Values\":[\"" + value + "\"]}]}";
    }

    private static ValidatableResponse post(String account, String path, String body) {
        return signed(account).contentType("application/json").body(body).post(path).then();
    }

    private static ValidatableResponse change(String account, String method, String path) {
        return signed(account).request(method.toUpperCase(), path).then();
    }

    private static RequestSpecification signed(String account) {
        return given().header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                + "/20260101/us-east-1/es/aws4_request");
    }
}

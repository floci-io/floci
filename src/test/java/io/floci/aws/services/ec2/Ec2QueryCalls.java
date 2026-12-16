package io.floci.aws.services.ec2;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.QueryRequests;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import org.w3c.dom.Document;
import org.w3c.dom.NodeList;
import org.w3c.dom.ls.DOMImplementationLS;

import java.util.LinkedHashMap;
import java.util.Map;

/** EC2 query calls the integration tests make in an account of their own. */
final class Ec2QueryCalls {

    private Ec2QueryCalls() {
    }

    /** Calls {@code action} with {@code params} as name and value pairs; it must succeed. */
    static XmlPath ec2(String account, String action, String... params) {
        return QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().xmlPath();
    }

    /** The response to {@code action} without its {@code requestId}, which differs on every call. */
    static String body(String account, String action, String... params) {
        String xml = QueryRequests.request(account, "ec2", action, params).post("/").then().statusCode(200)
                .extract().asString();
        try {
            Document document = XmlParser.parseDocument(xml);
            NodeList requestIds = document.getElementsByTagName("requestId");
            for (int i = requestIds.getLength() - 1; i >= 0; i--) {
                requestIds.item(i).getParentNode().removeChild(requestIds.item(i));
            }
            return ((DOMImplementationLS) document.getImplementation()).createLSSerializer().writeToString(document);
        } catch (Exception e) {
            throw new AssertionError("Unreadable " + action + " response: " + xml, e);
        }
    }

    /** Calls {@code action} with {@code DryRun=true} and the {@code Name=Value&...} pairs of {@code query}. */
    static Response dryRun(String account, String action, String query) {
        return QueryRequests.request(account, "ec2", action).formParams(params(query))
                .formParam("DryRun", "true").post("/");
    }

    /** The {@code Name=Value&...} pairs of {@code query}; none for a null or empty one. */
    static Map<String, String> params(String query) {
        Map<String, String> params = new LinkedHashMap<>();
        if (query != null && !query.isEmpty()) {
            for (String pair : query.split("&")) {
                String[] kv = pair.split("=", 2);
                params.put(kv[0], kv[1]);
            }
        }
        return params;
    }
}

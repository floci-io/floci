package io.floci.aws.services.globalaccelerator;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An owner account shares load balancers with the accelerators of another account. */
@QuarkusTest
class CrossAccountAttachmentsIntegrationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String OWNER = "741649500011";
    private static final String USER = "741649500012";
    private static final String STRANGER = "741649500013";

    private final List<String> attachments = new ArrayList<>();
    private String balancer;
    private String otherBalancer;
    private String accelerator;
    private String listener;
    private String group;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createAccelerator() {
        balancer = balancer(OWNER);
        otherBalancer = balancer(OWNER);
        accelerator = call(USER, "CreateAccelerator", Map.of("Name", "shared", "IdempotencyToken", token()))
                .statusCode(200).extract().path("Accelerator.AcceleratorArn");
        listener = call(USER, "CreateListener", Map.of("AcceleratorArn", accelerator, "Protocol", "TCP",
                "PortRanges", List.of(Map.of("FromPort", 80, "ToPort", 80)), "IdempotencyToken", token()))
                .statusCode(200).extract().path("Listener.ListenerArn");
        group = call(USER, "CreateEndpointGroup", Map.of("ListenerArn", listener, "EndpointGroupRegion", "us-west-2",
                "IdempotencyToken", token())).statusCode(200).extract().path("EndpointGroup.EndpointGroupArn");
    }

    @AfterEach
    void delete() {
        attachments.forEach(arn -> call(OWNER, "DeleteCrossAccountAttachment", Map.of("AttachmentArn", arn)));
        call(USER, "DeleteEndpointGroup", Map.of("EndpointGroupArn", group));
        call(USER, "DeleteListener", Map.of("ListenerArn", listener));
        call(USER, "UpdateAccelerator", Map.of("AcceleratorArn", accelerator, "Enabled", false));
        call(USER, "DeleteAccelerator", Map.of("AcceleratorArn", accelerator));
    }

    @Test
    void anAttachmentIsCreatedReadTaggedChangedAndDeleted() {
        String arn = attach(List.of(USER), List.of(Map.of("EndpointId", balancer, "Region", "us-west-2")));
        call(OWNER, "DescribeCrossAccountAttachment", Map.of("AttachmentArn", arn)).statusCode(200)
                .body("CrossAccountAttachment.AttachmentArn", equalTo(arn))
                .body("CrossAccountAttachment.Principals", equalTo(List.of(USER)))
                .body("CrossAccountAttachment.Resources",
                        equalTo(List.of(Map.of("EndpointId", balancer, "Region", "us-west-2"))));
        call(OWNER, "ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(200)
                .body("Tags", equalTo(List.of(Map.of("Key", "team", "Value", "net"))));

        call(OWNER, "UpdateCrossAccountAttachment", Map.of("AttachmentArn", arn, "Name", "renamed",
                "AddPrincipals", List.of(accelerator), "RemovePrincipals", List.of(USER),
                "AddResources", List.of(Map.of("Cidr", "192.0.2.0/24")),
                "RemoveResources", List.of(Map.of("EndpointId", balancer)))).statusCode(200)
                .body("CrossAccountAttachment.Name", equalTo("renamed"))
                .body("CrossAccountAttachment.Principals", equalTo(List.of(accelerator)))
                .body("CrossAccountAttachment.Resources", equalTo(List.of(Map.of("Cidr", "192.0.2.0/24"))));
        call(OWNER, "ListCrossAccountAttachments", Map.of()).statusCode(200)
                .body("CrossAccountAttachments.AttachmentArn", hasItem(arn));
        call(USER, "ListCrossAccountAttachments", Map.of()).statusCode(200)
                .body("CrossAccountAttachments", empty());

        call(USER, "DeleteCrossAccountAttachment", Map.of("AttachmentArn", arn)).statusCode(400)
                .body("__type", equalTo("AttachmentNotFoundException"));
        call(OWNER, "DeleteCrossAccountAttachment", Map.of("AttachmentArn", arn)).statusCode(200);
        call(OWNER, "DescribeCrossAccountAttachment", Map.of("AttachmentArn", arn)).statusCode(400)
                .body("__type", equalTo("AttachmentNotFoundException"))
                .body("message", equalTo("Attachment " + arn + " not found"));
        String malformed = "arn:aws:globalaccelerator::" + OWNER + ":attachment/missing";
        call(OWNER, "DescribeCrossAccountAttachment", Map.of("AttachmentArn", malformed)).statusCode(400)
                .body("__type", equalTo("InvalidArgumentException"))
                .body("message", equalTo("Invalid Attachment Arn " + malformed));
    }

    @Test
    void aRefusedAttachmentIsNotKept() {
        refused(create(List.of(OWNER), List.of()), "InvalidArgumentException",
                "Principal list must include only principals from other accounts, not the attachment owner's account. "
                        + "The following principal is from the attachment owner's account: " + OWNER);
        // The references give no wording for the refusals below, so it is Floci's.
        for (String principal : List.of("arn:aws:iam::" + USER + ":root",
                accelerator.replace("arn:aws:", "arn:aws-cn:"))) {
            refused(create(List.of(principal), List.of()), "InvalidArgumentException",
                    "Principal " + principal + " is neither an account ID nor the ARN of an accelerator.");
        }
        create(List.of("someone"), List.of()).statusCode(400).body("__type", equalTo("InvalidArgumentException"));
        for (String endpoint : List.of(balancer(USER), balancer.replace("arn:aws:", "arn:aws-cn:"))) {
            refused(create(List.of(), List.of(Map.of("EndpointId", endpoint))), "InvalidArgumentException",
                    "EndpointId " + endpoint + " is not the ARN of a resource of the attachment owner's account.");
        }
        refused(create(List.of(), List.of(Map.of("Region", "us-west-2"))), "InvalidArgumentException",
                "A resource is either an EndpointId or a Cidr.");
        List<String> eleven = IntStream.range(0, 11).mapToObj(i -> "7416495001" + (10 + i)).toList();
        refused(create(eleven, List.of()), "LimitExceededException",
                "A cross-account attachment can have at most 10 principals.");
        call(OWNER, "ListCrossAccountAttachments", Map.of()).statusCode(200)
                .body("CrossAccountAttachments", empty());
    }

    @Test
    void aPrincipalSeesAndUsesWhatIsShared() {
        refused(addEndpoint(balancer, null), "AccessDeniedException", "Endpoint " + balancer
                + " belongs to another account and needs the ARN of a cross-account attachment.");
        String arn = attach(List.of(accelerator), List.of(Map.of("EndpointId", balancer)));
        refused(addEndpoint(otherBalancer, arn), "AccessDeniedException", "Attachment " + arn
                + " does not let accelerator " + accelerator + " use endpoint " + otherBalancer + ".");
        call(USER, "DescribeEndpointGroup", Map.of("EndpointGroupArn", group)).statusCode(200)
                .body("EndpointGroup.EndpointDescriptions", empty());

        addEndpoint(balancer, arn).statusCode(200)
                .body("EndpointDescriptions.EndpointId", equalTo(List.of(balancer)));

        call(USER, "ListCrossAccountResourceAccounts", Map.of()).statusCode(200)
                .body("ResourceOwnerAwsAccountIds", equalTo(List.of(OWNER)));
        call(STRANGER, "ListCrossAccountResourceAccounts", Map.of()).statusCode(200)
                .body("ResourceOwnerAwsAccountIds", empty());
        call(USER, "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER, "AcceleratorArn",
                accelerator)).statusCode(200)
                .body("CrossAccountResources", equalTo(List.of(Map.of("AttachmentArn", arn, "EndpointId", balancer))));
        String toAccount = attach(List.of(USER), List.of(Map.of("Cidr", "192.0.2.0/24")));
        call(USER, "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER, "AcceleratorArn",
                accelerator)).statusCode(200)
                .body("CrossAccountResources.AttachmentArn", containsInAnyOrder(arn, toAccount));
        call(STRANGER, "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER)).statusCode(200)
                .body("CrossAccountResources", empty());
        call(USER, "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER, "AcceleratorArn",
                accelerator + "0")).statusCode(400).body("__type", equalTo("AcceleratorNotFoundException"));
    }

    @Test
    void anEndpointLeavesWithTheLastAttachmentThatPermitsIt() {
        String first = attach(List.of(USER), List.of(Map.of("EndpointId", balancer),
                Map.of("EndpointId", otherBalancer)));
        String second = attach(List.of(accelerator), List.of(Map.of("EndpointId", balancer)));
        addEndpoint(balancer, first).statusCode(200);
        addEndpoint(otherBalancer, first).statusCode(200);

        call(OWNER, "UpdateCrossAccountAttachment", Map.of("AttachmentArn", first, "RemovePrincipals", List.of(USER)))
                .statusCode(200);
        call(USER, "DescribeEndpointGroup", Map.of("EndpointGroupArn", group)).statusCode(200)
                .body("EndpointGroup.EndpointDescriptions.EndpointId", equalTo(List.of(balancer)));

        call(OWNER, "DeleteCrossAccountAttachment", Map.of("AttachmentArn", second)).statusCode(200);
        call(USER, "DescribeEndpointGroup", Map.of("EndpointGroupArn", group)).statusCode(200)
                .body("EndpointGroup.EndpointDescriptions", empty());
    }

    @Test
    void aRepeatedCreateReturnsTheAttachmentItsTokenMade() {
        Map<String, Object> request = Map.of("Name", "shared", "Principals", List.of(USER),
                "IdempotencyToken", token());
        String arn = call(OWNER, "CreateCrossAccountAttachment", request).statusCode(200)
                .extract().path("CrossAccountAttachment.AttachmentArn");
        attachments.add(arn);
        call(OWNER, "TagResource", Map.of("ResourceArn", arn, "Tags", List.of(Map.of("Key", "a", "Value", "b"))))
                .statusCode(200);
        call(OWNER, "CreateCrossAccountAttachment", request).statusCode(200)
                .body("CrossAccountAttachment.AttachmentArn", equalTo(arn));
        call(OWNER, "ListTagsForResource", Map.of("ResourceArn", arn)).statusCode(200)
                .body("Tags", equalTo(List.of(Map.of("Key", "a", "Value", "b"))));
        call(OWNER, "ListCrossAccountAttachments", Map.of()).statusCode(200)
                .body("CrossAccountAttachments", hasSize(1));

        call(OWNER, "DeleteCrossAccountAttachment", Map.of("AttachmentArn", arn)).statusCode(200);
        call(OWNER, "CreateCrossAccountAttachment", request).statusCode(200)
                .body("CrossAccountAttachment.Principals", equalTo(List.of(USER)));
    }

    /** The same account IDs in another partition are other accounts. */
    @Test
    void anAttachmentIsSharedOnlyInItsPartition() {
        String arn = attach(List.of(USER), List.of(Map.of("EndpointId", balancer)));
        call(USER, "cn-north-1", "ListCrossAccountResourceAccounts", Map.of()).statusCode(200)
                .body("ResourceOwnerAwsAccountIds", empty());
        call(USER, "cn-north-1", "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER))
                .statusCode(200).body("CrossAccountResources", empty());
        call(USER, "cn-north-1", "AddEndpoints", Map.of("EndpointGroupArn", group, "EndpointConfigurations",
                List.of(Map.of("EndpointId", balancer, "AttachmentArn", arn)))).statusCode(400);
    }

    @Test
    void resourcesArePagedWithTokensOfTheModeledLength() {
        String longName = "arn:aws:elasticloadbalancing:us-west-2:" + OWNER + ":loadbalancer/net/" + "n".repeat(180);
        attach(List.of(USER), List.of(Map.of("EndpointId", longName), Map.of("EndpointId", balancer),
                Map.of("Cidr", "192.0.2.0/24")));
        Set<Object> seen = new HashSet<>();
        String next = null;
        for (int page = 0; page < 3; page++) {
            Map<String, Object> request = next == null
                    ? Map.of("ResourceOwnerAwsAccountId", OWNER, "AcceleratorArn", accelerator, "MaxResults", 1)
                    : Map.of("ResourceOwnerAwsAccountId", OWNER, "AcceleratorArn", accelerator, "MaxResults", 1,
                            "NextToken", next);
            ValidatableResponse listed = call(USER, "ListCrossAccountResources", request).statusCode(200)
                    .body("CrossAccountResources", hasSize(1));
            seen.add(listed.extract().path("CrossAccountResources[0]"));
            next = listed.extract().path("NextToken");
            assertTrue(next == null || next.length() <= 255, next);
            assertEquals(page == 2, next == null);
        }
        assertEquals(3, seen.size());
        call(OWNER, "ListCrossAccountResources", Map.of("ResourceOwnerAwsAccountId", OWNER, "NextToken", "made-up"))
                .statusCode(400).body("__type", equalTo("InvalidNextTokenException"));
    }

    private String attach(List<String> principals, List<Map<String, String>> resources) {
        String arn = create(principals, resources).statusCode(200)
                .body("CrossAccountAttachment.AttachmentArn",
                        startsWith("arn:aws:globalaccelerator::" + OWNER + ":attachment/"))
                .extract().path("CrossAccountAttachment.AttachmentArn");
        attachments.add(arn);
        return arn;
    }

    private static ValidatableResponse create(List<String> principals, List<Map<String, String>> resources) {
        return call(OWNER, "CreateCrossAccountAttachment", Map.of("Name", "shared", "Principals", principals,
                "Resources", resources, "IdempotencyToken", token(),
                "Tags", List.of(Map.of("Key", "team", "Value", "net"))));
    }

    private ValidatableResponse addEndpoint(String endpoint, String attachment) {
        return call(USER, "AddEndpoints", Map.of("EndpointGroupArn", group, "EndpointConfigurations",
                List.of(attachment == null ? Map.of("EndpointId", endpoint)
                        : Map.of("EndpointId", endpoint, "AttachmentArn", attachment))));
    }

    private static void refused(ValidatableResponse response, String type, String message) {
        response.statusCode(400).body("__type", equalTo(type)).body("message", equalTo(message));
    }

    private static String balancer(String account) {
        return "arn:aws:elasticloadbalancing:us-west-2:" + account + ":loadbalancer/net/web/" + token();
    }

    private static String token() {
        return UUID.randomUUID().toString();
    }

    private static ValidatableResponse call(String account, String action, Map<String, ?> request) {
        return call(account, "us-west-2", action, request);
    }

    private static ValidatableResponse call(String account, String region, String action, Map<String, ?> request) {
        return given().contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "GlobalAccelerator_V20180706." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20260101/" + region + "/globalaccelerator/aws4_request")
                .body(MAPPER.writeValueAsString(request)).when().post("/").then();
    }
}

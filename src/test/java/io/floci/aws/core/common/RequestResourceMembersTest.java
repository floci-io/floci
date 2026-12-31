package io.floci.aws.core.common;

import io.floci.aws.core.common.RequestResourceMembers.ArnFormat;
import io.floci.aws.core.common.RequestResourceMembers.MadeResourceKey;
import io.floci.aws.core.common.RequestResourceMembers.Member;
import io.floci.aws.core.common.RequestResourceMembers.Resource;
import io.floci.aws.testing.MockQueryRequests;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The vendored table of the resources each operation's request names, and that {@link RequestResources} reads every
 * resource it gives, from a JSON body and from Query form parameters.
 */
class RequestResourceMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void aKeyLimitedToPartitionsIsReadInThoseAloneAndRefusedWithoutOne() throws Exception {
        String table = """
                {"namespaces": {"svc": ["svc"]},
                 "arnFormats": {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${Name}"}},
                 "resourceKeys": {"svc": {"thing": {"svc:Type": {"member": "Type", "partitions": %s},
                   "svc:Name": {"member": "Name"}}}},
                 "operations": {"svc:Get": {"resources": [{"type": "thing", "fill": {"Name": "Name"}}]}}}""";
        Map<String, RequestResourceMembers.ResourceKey> keys =
                parse(table.formatted("[\"aws\", \"aws-cn\"]")).resourceKeys().get("svc").get("thing");
        assertTrue(keys.get("svc:Type").readIn("aws-cn"));
        assertFalse(keys.get("svc:Type").readIn("aws-iso"));
        assertTrue(keys.get("svc:Name").readIn("aws-iso"));
        for (String malformed : List.of("[]", "\"aws\"", "null", "{}")) {
            assertThrows(IllegalStateException.class, () -> parse(table.formatted(malformed)), malformed);
        }
    }

    @Test
    void policyActionsAndConditionKeysAreReadForANamespaceTheTableReads() throws Exception {
        String table = """
                {"namespaces": {"svc": ["svc"]},
                 "arnFormats": {"svc": {"thing": "arn:${Partition}:svc:${Region}:${Account}:thing/${Name}"}},
                 "policyActions": {"svc": {"GetThing": ["thing"], "ListThings": []}},
                 "policyConditionKeys": {"svc": {"keys": ["svc:Mode"], "variable": [["svc:Tag/", ""]]}},
                 "operations": {"svc:GetThing": {"resources": [{"type": "thing", "fill": {"Name": "Name"}}]}}}""";
        RequestResourceMembers.Table parsed = parse(table);
        assertEquals(Map.of("getthing", List.of("thing"), "listthings", List.of()),
                parsed.policyActions().get("svc"));
        assertEquals(Set.of("GetThing", "ListThings"), parsed.policyActionNames().get("svc"));
        RequestResourceMembers.PolicyConditionKeys keys = parsed.policyConditionKeys().get("svc");
        assertTrue(keys.lists("svc:Mode"));
        assertTrue(keys.lists("SVC:mode"));
        assertTrue(keys.lists("svc:Tag/team"));
        assertFalse(keys.lists("svc:Tag/"));
        assertFalse(keys.lists("svc:Other"));
        for (String refused : List.of(
                table.replace("\"GetThing\": [\"thing\"]", "\"GetThing\": [\"other\"]"),
                table.replace("\"policyActions\": {\"svc\"", "\"policyActions\": {\"other\""),
                table.replace("\"policyConditionKeys\": {\"svc\"", "\"policyConditionKeys\": {\"other\""),
                table.replace("[[\"svc:Tag/\", \"\"]]", "[[\"svc:Tag/\"]]"))) {
            assertThrows(IllegalStateException.class, () -> parse(refused), refused);
        }
    }

    /**
     * A resource may be named when a field of a structure has a value, and when a field of each of a list's structures
     * has one only beside a find by a field of that list's structures, which is read for each of them apart; that list
     * may be a field of a top-level structure (RequestSpotFleet's
     * {@code SpotFleetRequestConfig.LaunchTemplateConfigs}).
     */
    @Test
    void aResourceIsNamedWhenAFieldOfEachOfAListsStructuresHasAValueOnlyBesideAFindByThatList() throws Exception {
        String byName = "{\"type\": \"launch-template\", \"fill\": {}, "
                + "\"find\": [\"Configs[].Spec.Name\"], \"when\": {\"Configs[].Spec.Id\": [null]}}";
        String nested = "{\"type\": \"launch-template\", \"fill\": {}, "
                + "\"find\": [\"Spec.Name\"], \"when\": {\"Spec.Id\": [null]}}";
        RequestResourceMembers.Resource read = parse(templates(byName)).operations().get("ec2:CreateFleet").getFirst();
        assertEquals("Configs[].Spec.Name", read.find().getFirst().path());
        assertEquals(Map.of("Configs[].Spec.Id", List.of("")), read.when());
        assertEquals("Spec.Name", parse(templates(nested)).operations().get("ec2:CreateFleet").getFirst().find()
                .getFirst().path());
        String inStructure = "{\"type\": \"launch-template\", \"fill\": {}, "
                + "\"find\": [\"Fleet.Configs[].Spec.Name\"], \"when\": {\"Fleet.Configs[].Spec.Id\": [null]}}";
        RequestResourceMembers.Resource deeper = parse(templates(inStructure)).operations().get("ec2:CreateFleet")
                .getFirst();
        assertEquals("Fleet.Configs[].Spec.Name", deeper.find().getFirst().path());
        RequestResourceMembers.Listed listed = RequestResourceMembers.listed(deeper.find().getFirst());
        assertEquals("Fleet.Configs", listed.name());
        assertEquals("Configs[].Spec.Name", listed.list().path());
        for (String refused : List.of(
                "{\"type\": \"launch-template\", \"fill\": {}, \"find\": [\"Fleet.Configs[].Spec.Name\"], "
                        + "\"when\": {\"Configs[].Spec.Id\": [null]}}",
                "{\"type\": \"launch-template\", \"fill\": {}, \"find\": [\"Configs[].Spec.Name\"], "
                        + "\"when\": {\"Fleet.Configs[].Spec.Id\": [null]}}",
                "{\"type\": \"launch-template\", \"fill\": {}, \"find\": [\"Spec.Name\"], "
                        + "\"when\": {\"Configs[].Spec.Id\": [null]}}",
                "{\"type\": \"launch-template\", \"fill\": {}, \"find\": [\"Others[].Spec.Name\"], "
                        + "\"when\": {\"Configs[].Spec.Id\": [null]}}",
                "{\"type\": \"launch-template\", \"fill\": {}, \"find\": [\"Configs[].Spec.Name\"], "
                        + "\"when\": {\"Configs[]\": [null]}}",
                // Nor for a resource read through another, or as the signer, neither found by that list.
                through("Configs[].Spec.Id"), signer("Configs[].Spec.Id"))) {
            assertThrows(IllegalStateException.class, () -> parse(templates(refused)));
        }
        // Which read a field of a structure all the same.
        assertEquals(Map.of("Spec.Id", List.of("")),
                parse(templates(through("Spec.Id"))).operations().get("ec2:CreateFleet").getFirst().when());
        assertEquals(Map.of("Spec.Id", List.of("")),
                parse(templates(signer("Spec.Id"))).operations().get("ec2:CreateFleet").getFirst().when());
    }

    private static String through(String when) {
        return "{\"types\": [\"launch-template\"], \"through\": \"TemplateId\", \"when\": {\"" + when + "\": [null]}}";
    }

    private static String signer(String when) {
        return "{\"types\": [\"launch-template\"], \"signer\": true, \"when\": {\"" + when + "\": [null]}}";
    }

    /**
     * A row read for a {@code route} keeps the path, a row without one has none, and a route that is no path is
     * refused.
     */
    @Test
    void aRowReadForARouteKeepsItsPath() throws Exception {
        Resource read = parse(templates("{\"type\": \"launch-template\", \"fill\": {}, "
                + "\"fixed\": {\"LaunchTemplateId\": \"default\"}, \"route\": \"/v1/metrics\"}"))
                .operations().get("ec2:CreateFleet").getFirst();
        assertEquals("/v1/metrics", read.route());
        assertEquals(Map.of("LaunchTemplateId", "default"), read.fixed());
        assertNull(parse(templates("{\"type\": \"launch-template\", \"fill\": {\"LaunchTemplateId\": \"Id\"}}"))
                .operations().get("ec2:CreateFleet").getFirst().route());
        for (String refused : List.of("\"v1/metrics\"", "\"\"", "[\"/v1/metrics\"]")) {
            assertThrows(IllegalStateException.class, () -> parse(templates("{\"type\": \"launch-template\", "
                    + "\"fill\": {}, \"fixed\": {\"LaunchTemplateId\": \"default\"}, \"route\": " + refused + "}")),
                    refused);
        }
    }

    /**
     * A row read for a {@code route} is read for a request routed at that path alone: PutMetricData sent to
     * CloudWatch's OTLP endpoint acts on the account's dataset, and one sent to the classic endpoint, or by a call that
     * is not an HTTP request of its own (a state machine's task), acts on none, so it is checked on {@code *}.
     */
    @Test
    void aRowReadForARouteIsReadForARequestRoutedAtItAlone() throws Exception {
        assertEquals(List.of("arn:aws:cloudwatch:us-east-1:000000000000:dataset/default"),
                RequestResources.of("cloudwatch:PutMetricData", routedAt(sentWith(json("{}"),
                        new MultivaluedHashMap<>()), "/v1/metrics"), "aws", "us-east-1", "000000000000"));
        assertEquals(List.of(), RequestResources.of("cloudwatch:PutMetricData", routedAt(sentWith(json("{}"),
                new MultivaluedHashMap<>()), "/"), "aws", "us-east-1", "000000000000"));
        assertEquals(List.of(), RequestResources.ofBody("cloudwatch:PutMetricData",
                MAPPER.readTree("{\"Namespace\": \"App\"}"), "aws", "us-east-1", "000000000000", null));
    }

    /** A table of EC2's launch templates, CreateFleet reading {@code resource}. */
    private static String templates(String resource) {
        return """
                {
                  "namespaces": {"ec2": ["ec2"]},
                  "arnFormats": {"ec2": {
                    "launch-template": "arn:${Partition}:ec2:${Region}:${Account}:launch-template/${LaunchTemplateId}"
                  }},
                  "operations": {"ec2:CreateFleet": {"resources": [%s]}}
                }
                """.formatted(resource);
    }

    /**
     * A route from a thing a request names reaches resources of a type of its namespace, those its record lists in a
     * member or those formats of that type filled from the thing's ARN, with keys, or checked as an action of the
     * namespace acting on that type, or both; anything else is refused.
     */
    @Test
    void routesFromWhatARequestNamesAreReadAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"bedrock": ["bedrock-runtime"]},
                  "arnFormats": {"bedrock": {
                    "foundation-model": "arn:${Partition}:bedrock:${Region}::foundation-model/${ResourceId}",
                    "inference-profile": "arn:${Partition}:bedrock:${Region}:${Account}:inference-profile/${ResourceId}",
                    "project": "arn:${Partition}:bedrock:${Region}:${Account}:project/${ResourceId}"
                  }},
                  "routes": {"bedrock:Converse": {"through": "modelId", "types": {"inference-profile": [
                    {"listed": "models.modelArn", "type": "foundation-model", "keys": ["bedrock:InferenceProfileArn"],
                     "regionKey": "aws:RequestedRegion"},
                    {"from": "arn:aws:bedrock:${Region}:${Account}:inference-profile/global.${ModelName}",
                     "to": ["arn:aws:bedrock:${Region}::foundation-model/${ModelName}",
                            "arn:aws:bedrock:::foundation-model/${ModelName}"],
                     "type": "foundation-model", "keys": ["bedrock:InferenceProfileArn"],
                     "regionKey": "aws:RequestedRegion", "regionless": "unspecified"},
                    {"from": "arn:aws:bedrock:${Region}:${Account}:inference-profile/us.openai.gpt-5.5",
                     "to": ["arn:aws:bedrock:${Region}:${Account}:project/default"], "type": "project",
                     "action": "bedrock:InvokeModel"}]}}},
                  "operations": {"bedrock:Converse": {"types": ["foundation-model", "inference-profile"],
                    "resources": [{"types": ["foundation-model", "inference-profile"], "through": "modelId"}]},
                    "bedrock:InvokeModel": {"types": ["foundation-model", "inference-profile", "project"],
                      "resources": [{"types": ["foundation-model", "inference-profile"], "through": "modelId"}]}}
                }
                """);
        RequestResourceMembers.Routes routes = parse(document.toString()).routes().get("bedrock:Converse");
        assertEquals("modelId", routes.through());
        List<RequestResourceMembers.Route> fromProfile = routes.types().get("inference-profile");
        assertEquals(new RequestResourceMembers.Route("models.modelArn", null, List.of(), "foundation-model",
                List.of("bedrock:InferenceProfileArn"), "aws:RequestedRegion", null, null), fromProfile.getFirst());
        assertEquals("bedrock:InvokeModel", fromProfile.get(2).action());
        assertEquals(List.of(), fromProfile.get(2).keys());
        assertEquals(List.of("arn:aws:bedrock:us-east-1:000000000000:project/default"), fromProfile.get(2).filledFrom(
                "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.openai.gpt-5.5"));
        assertEquals(List.of(), fromProfile.get(2).filledFrom(
                "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.openai.gpt-5.5-mini"));
        assertEquals(List.of("arn:aws:bedrock:us-east-1::foundation-model/anthropic.claude-sonnet-4-6",
                        "arn:aws:bedrock:::foundation-model/anthropic.claude-sonnet-4-6"),
                fromProfile.get(1).filledFrom(
                        "arn:aws:bedrock:us-east-1:000000000000:inference-profile/global.anthropic.claude-sonnet-4-6"));
        assertEquals(List.of(), fromProfile.get(1).filledFrom(
                "arn:aws:bedrock:us-east-1:000000000000:inference-profile/us.amazon.nova-micro-v1:0"));
        assertEquals(List.of(), fromProfile.getFirst().filledFrom(
                "arn:aws:bedrock:us-east-1:000000000000:inference-profile/global.anthropic.claude-sonnet-4-6"));

        String profileFormat = "\"from\":\"arn:aws:bedrock:${Region}:${Account}:inference-profile/${Id}\",";
        String keys = ",\"keys\":[\"bedrock:InferenceProfileArn\"]";
        for (String route : List.of(
                "{\"listed\":\"models.modelArn\",\"type\":\"model\"" + keys + "}",
                "{\"listed\":\"models.modelArn\",\"type\":\"foundation-model\",\"keys\":[]}",
                "{\"listed\":\"models[].modelArn\",\"type\":\"foundation-model\"" + keys + "}",
                "{\"listed\":\"models.modelArn\"," + profileFormat
                        + "\"to\":[\"arn:aws:bedrock:${Region}::foundation-model/${Id}\"],\"type\":\"foundation-model\""
                        + keys + "}",
                "{" + profileFormat + "\"to\":[\"arn:aws:bedrock:${Region}:${Account}:inference-profile/${Id}\"],"
                        + "\"type\":\"foundation-model\"" + keys + "}",
                "{" + profileFormat + "\"to\":[\"arn:aws:bedrock:${Region}::foundation-model/${Other}\"],"
                        + "\"type\":\"foundation-model\"" + keys + "}",
                "{\"listed\":\"models.modelArn\",\"type\":\"foundation-model\"" + keys
                        + ",\"regionless\":\"unspecified\"}",
                "{\"listed\":\"models.modelArn\",\"type\":\"foundation-model\",\"action\":\"s3:GetObject\"}",
                "{\"listed\":\"models.modelArn\",\"type\":\"foundation-model\",\"action\":\"bedrock:invoke\"}",
                "{\"listed\":\"models.modelArn\",\"type\":\"project\"" + keys + "}",
                "{\"listed\":\"models.modelArn\",\"type\":\"project\",\"action\":\"bedrock:Converse\"}")) {
            ObjectNode changed = document.deepCopy();
            ((ArrayNode) changed.path("routes").path("bedrock:Converse").path("types").path("inference-profile"))
                    .set(0, MAPPER.readTree(route));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("routes bedrock:Converse"), failure.getMessage());
        }
        ObjectNode unnamed = document.deepCopy();
        ((ObjectNode) unnamed.path("routes").path("bedrock:Converse")).put("through", "model.id");
        ObjectNode unacted = document.deepCopy();
        ((ObjectNode) unacted.path("operations").path("bedrock:Converse")).set("types",
                MAPPER.readTree("[\"foundation-model\"]"));
        for (ObjectNode changed : List.of(unnamed, unacted)) {
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("routes bedrock:Converse"), failure.getMessage());
        }
    }

    /**
     * A member botocore documents as giving several values separated by commas is read with that separator on each
     * resource filled from it; a separator other than a comma, or a member no resource fills from, is refused.
     */
    @Test
    void separatedMembersAreReadOnTheResourcesFilledFromThem() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"ec2": ["ec2"]},
                  "arnFormats": {"ec2": {"subnet": "arn:${Partition}:ec2:${Region}:${Account}:subnet/${SubnetId}"}},
                  "operations": {"ec2:CreateFleet": {"resources": [
                    {"type": "subnet", "fill": {"SubnetId": "LaunchTemplateConfigs[].Overrides[].SubnetId"}}],
                    "separated": {"LaunchTemplateConfigs[].Overrides[].SubnetId": ","}}}
                }
                """);
        Resource subnet = parse(document.toString()).operations().get("ec2:CreateFleet").getFirst();
        assertEquals(Map.of("LaunchTemplateConfigs[].Overrides[].SubnetId", ","), subnet.separated());
        for (String separated : List.of("{\"LaunchTemplateConfigs[].Overrides[].SubnetId\":\";\"}",
                "{\"LaunchTemplateConfigs[].Overrides[].ImageId\":\",\"}")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("operations").path("ec2:CreateFleet")).set("separated",
                    MAPPER.readTree(separated));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("separated members"), failure.getMessage());
        }
    }

    /**
     * A structure key's fill gives the field of each variable of its ARN type's format but the partition, and a
     * create's made resource keys are structure keys of the type it makes, each parameter filling one of the key's
     * variables; anything else is refused.
     */
    @Test
    void structureAndMadeResourceKeysAreReadAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"ec2": ["ec2"]},
                  "arnFormats": {"ec2": {
                    "vpc": "arn:${Partition}:ec2:${Region}:${Account}:vpc/${VpcId}",
                    "vpc-peering-connection":
                      "arn:${Partition}:ec2:${Region}:${Account}:vpc-peering-connection/${VpcPeeringConnectionId}"
                  }},
                  "resourceKeys": {"ec2": {"vpc-peering-connection": {
                    "ec2:AccepterVpc": {"member": "AccepterVpcInfo", "arn": "vpc",
                                        "fill": {"Account": "OwnerId", "Region": "Region", "VpcId": "VpcId"}},
                    "ec2:VpcPeeringConnectionID": {"member": "VpcPeeringConnectionId"}
                  }}},
                  "madeResourceKeys": {"ec2:CreateVpcPeeringConnection": {
                    "ec2:AccepterVpc": {"type": "vpc-peering-connection", "arn": "vpc",
                                        "query": {"Account": "PeerOwnerId", "Region": "PeerRegion",
                                                  "VpcId": "PeerVpcId"}}
                  }},
                  "operations": {
                    "ec2:CreateVpcPeeringConnection": {"resources": [
                      {"type": "vpc-peering-connection", "fill": {}, "made": true}]},
                    "ec2:AcceptVpcPeeringConnection": {"resources": [
                      {"type": "vpc-peering-connection", "fill": {"VpcPeeringConnectionId": "VpcPeeringConnectionId"}}]}
                  }
                }
                """);
        RequestResourceMembers.Table table = parse(document.toString());
        Map<String, RequestResourceMembers.ResourceKey> keys =
                table.resourceKeys().get("ec2").get("vpc-peering-connection");
        assertEquals(Map.of("Account", "OwnerId", "Region", "Region", "VpcId", "VpcId"),
                keys.get("ec2:AccepterVpc").fill());
        assertEquals(Map.of(), keys.get("ec2:VpcPeeringConnectionID").fill());
        assertEquals(new MadeResourceKey("vpc-peering-connection", "vpc",
                        Map.of("Account", "PeerOwnerId", "Region", "PeerRegion", "VpcId", "PeerVpcId")),
                table.madeResourceKeys().get("ec2:CreateVpcPeeringConnection").get("ec2:AccepterVpc"));
        for (String fill : List.of("{\"Region\":\"Region\",\"VpcId\":\"VpcId\"}",
                "{\"Account\":\"OwnerId\",\"Partition\":\"P\",\"Region\":\"Region\",\"VpcId\":\"VpcId\"}",
                "{\"Account\":\"\",\"Region\":\"Region\",\"VpcId\":\"VpcId\"}", "\"OwnerId\"")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("resourceKeys").path("ec2").path("vpc-peering-connection")
                    .path("ec2:AccepterVpc")).set("fill", MAPPER.readTree(fill));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("resource keys"), failure.getMessage());
        }
        ObjectNode unfilled = document.deepCopy();
        ((ObjectNode) unfilled.path("resourceKeys").path("ec2").path("vpc-peering-connection")
                .path("ec2:VpcPeeringConnectionID")).set("fill", MAPPER.readTree("{\"VpcId\":\"VpcId\"}"));
        assertThrows(IllegalStateException.class, () -> parse(unfilled.toString()));
        for (String made : List.of(
                "{\"ec2:CreateVpcPeeringConnection\":{\"ec2:AccepterVpc\":{\"type\":\"vpc\",\"arn\":\"vpc\","
                        + "\"query\":{\"VpcId\":\"PeerVpcId\"}}}}",
                "{\"ec2:CreateVpcPeeringConnection\":{\"ec2:AccepterVpc\":{\"type\":\"vpc-peering-connection\","
                        + "\"arn\":\"vpc-peering-connection\",\"query\":{\"VpcId\":\"PeerVpcId\"}}}}",
                "{\"ec2:CreateVpcPeeringConnection\":{\"ec2:AccepterVpc\":{\"type\":\"vpc-peering-connection\","
                        + "\"arn\":\"vpc\",\"query\":{\"Partition\":\"PeerPartition\"}}}}",
                "{\"ec2:CreateVpcPeeringConnection\":{\"ec2:VpcPeeringConnectionID\":{\"type\":"
                        + "\"vpc-peering-connection\",\"arn\":\"vpc\",\"query\":{}}}}",
                "{\"ec2:AcceptVpcPeeringConnection\":{\"ec2:AccepterVpc\":{\"type\":\"vpc-peering-connection\","
                        + "\"arn\":\"vpc\",\"query\":{\"VpcId\":\"PeerVpcId\"}}}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("madeResourceKeys", MAPPER.readTree(made));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("resource keys"), failure.getMessage());
        }
    }

    @Test
    void anOwnerAccountScopeIsExplicitAndRequiresABoundAccountAndIdentifier() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {"thing": "arn:${Partition}:example:${Region}:${Account}:thing/${Name}"}},
                  "operations": {"example:Read": {"resources": [{
                    "type": "thing", "fill": {"Name": "Name"}, "account": "OwnerAccountId",
                    "accountOnly": true, "apis": ["json/2012-11-05"]
                  }]}}
                }
                """);
        assertTrue(parse(document.toString()).operations().get("example:Read").getFirst().accountOnly());
        ObjectNode implicit = document.deepCopy();
        ((ObjectNode) implicit.path("operations").path("example:Read").path("resources").get(0)).remove("accountOnly");
        assertFalse(parse(implicit.toString()).operations().get("example:Read").getFirst().accountOnly());
        for (int variant = 0; variant < 4; variant++) {
            ObjectNode changed = document.deepCopy();
            ObjectNode resource = (ObjectNode) changed.path("operations").path("example:Read").path("resources").get(0);
            switch (variant) {
                case 0 -> resource.put("accountOnly", false);
                case 1 -> resource.put("accountOnly", "true");
                case 2 -> resource.remove("account");
                default -> resource.putObject("fill");
            }
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("accountOnly"), failure.getMessage());
        }
    }

    /**
     * A resource read in the account its ARN names ({@code inItsAccount}) is one named by an ARN member or by members
     * filling its format, the key true; anything else is refused.
     */
    @Test
    void aResourceReadInItsAccountIsOneAnArnOrItsMembersName() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {"thing": "arn:${Partition}:example:${Region}:${Account}:thing/${Name}"}},
                  "operations": {"example:Read": {"resources": [
                    {"types": ["thing"], "arn": "ThingArn", "apis": ["json/2012-11-05"], "inItsAccount": true},
                    {"type": "thing", "fill": {"Name": "Name"}, "apis": ["json/2012-11-05"], "inItsAccount": true},
                    {"type": "thing", "fill": {"Name": "Other"}, "apis": ["json/2012-11-05"]}
                  ]}}
                }
                """);
        assertEquals(List.of(true, true, false), parse(document.toString()).operations().get("example:Read").stream()
                .map(RequestResourceMembers.Resource::inItsAccount).toList());
        for (int variant = 0; variant < 3; variant++) {
            ObjectNode changed = document.deepCopy();
            ArrayNode resources = (ArrayNode) changed.path("operations").path("example:Read").path("resources");
            switch (variant) {
                case 0 -> ((ObjectNode) resources.get(0)).put("inItsAccount", false);
                case 1 -> ((ObjectNode) resources.get(1)).put("inItsAccount", "true");
                default -> ((ObjectNode) resources.get(1)).putObject("fill");
            }
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("in its account"), failure.getMessage());
        }
    }

    /**
     * A resource in a catalog of nested catalogs reads it from one member of one value and the variable it fills that
     * the catalog's path goes before; one filling none is named by the catalog's account alone. Anything else is
     * refused.
     */
    @Test
    void aCatalogNamesOneMemberAndAVariableItsRowFills() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "root": "arn:${Partition}:example:${Region}:${Account}:catalog",
                    "database": "arn:${Partition}:example:${Region}:${Account}:database/${DatabaseName}"
                  }},
                  "operations": {"example:Read": {"resources": [
                    {"type": "database", "fill": {"DatabaseName": "DatabaseName"},
                     "catalog": {"member": "CatalogId", "variable": "DatabaseName"}},
                    {"type": "root", "fill": {}, "catalog": {"member": "CatalogId"}}
                  ]}}
                }
                """);
        List<RequestResourceMembers.Resource> read = parse(document.toString()).operations().get("example:Read");
        assertEquals(new RequestResourceMembers.Catalog(new Member("CatalogId", false), "DatabaseName"),
                read.get(0).catalog());
        assertEquals(new RequestResourceMembers.Catalog(new Member("CatalogId", false), null), read.get(1).catalog());
        for (String invalid : List.of(
                "0 {\"member\": \"CatalogId\"}",
                "0 {\"member\": \"CatalogId\", \"variable\": \"TableName\"}",
                "1 {\"member\": \"CatalogId\", \"variable\": \"DatabaseName\"}",
                "0 {\"member\": \"CatalogIds[]\", \"variable\": \"DatabaseName\"}",
                "0 {\"member\": \"CatalogId\", \"variable\": \"DatabaseName\", \"path\": \"Path\"}",
                "0 {\"variable\": \"DatabaseName\"}",
                "0 \"CatalogId\"")) {
            ObjectNode changed = document.deepCopy();
            ObjectNode resource = (ObjectNode) changed.path("operations").path("example:Read").path("resources")
                    .get(Integer.parseInt(invalid.substring(0, 1)));
            resource.set("catalog", MAPPER.readTree(invalid.substring(2)));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("reads the catalog"), failure.getMessage());
        }
        // A row whose account a member of its own gives reads no catalog's.
        ObjectNode owned = document.deepCopy();
        ((ObjectNode) owned.path("operations").path("example:Read").path("resources").get(0)).put("account", "Owner");
        IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(owned.toString()));
        assertTrue(failure.getMessage().contains("reads the catalog"), failure.getMessage());
    }

    /** A variable no member fills takes one of the values its row lists, beside its type and its fills alone. */
    @Test
    void aVariableNoMemberFillsTakesOneOfTheValuesItsRowLists() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "role": "arn:${Partition}:example:${Region}:${Account}:role/${EnvironmentName}/${RoleName}"
                  }},
                  "operations": {"example:Login": {"resources": [
                    {"type": "role", "fill": {"EnvironmentName": "Name"}, "oneOf": {"RoleName": ["Admin", "Viewer"]}}
                  ]}}
                }
                """);
        assertEquals(Map.of("RoleName", List.of("Admin", "Viewer")),
                parse(document.toString()).operations().get("example:Login").getFirst().oneOf());
        for (String invalid : List.of("{\"oneOf\": {}}", "{\"oneOf\": {\"RoleName\": []}}",
                "{\"oneOf\": {\"RoleName\": [\"\"]}}", "{\"oneOf\": {\"EnvironmentName\": [\"a\"]}}",
                "{\"oneOf\": {\"Other\": [\"a\"]}}", "{\"when\": {\"Name\": [\"a\"]}}")) {
            ObjectNode changed = document.deepCopy();
            ObjectNode row = (ObjectNode) changed.path("operations").path("example:Login").path("resources").get(0);
            MAPPER.readTree(invalid).properties().forEach(field -> row.set(field.getKey(), field.getValue()));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
    }

    /**
     * The types the table gives as lying within a type's format are its narrower ones, which an ARN fitting both is
     * read as; a list naming a type its namespace has no format for, the type itself, or nothing, is refused.
     */
    @Test
    void theNarrowerFormatsOfATypeAreReadAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "accelerator": "arn:${Partition}:example::${Account}:accelerator/${Id}",
                    "listener": "arn:${Partition}:example::${Account}:accelerator/${Id}/listener/${ListenerId}"
                  }},
                  "narrowerFormats": {"example": {"accelerator": ["listener"]}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        Map<String, ArnFormat> formats = parse(document.toString()).formats().get("example");
        assertEquals(Set.of("listener"), formats.get("accelerator").narrower());
        assertEquals(Set.of(), formats.get("listener").narrower());
        for (String invalid : List.of("{\"example\":{\"accelerator\":[\"unknown\"]}}",
                "{\"example\":{\"unknown\":[\"listener\"]}}", "{\"example\":{\"accelerator\":[\"accelerator\"]}}",
                "{\"example\":{\"accelerator\":[]}}", "{\"example\":{\"accelerator\":\"listener\"}}",
                "{\"unknown\":{\"accelerator\":[\"listener\"]}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("narrowerFormats", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("narrower formats"), failure.getMessage());
        }
    }

    /** A suffix a policy names a type's ARN with is read with its actions, and refused for any not on the type. */
    @Test
    void theSuffixAPolicyNamesATypesArnWithIsReadAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {"group": "arn:${Partition}:example:${Region}:${Account}:group:${Name}"}},
                  "policyActions": {"example": {"ReadGroup": ["group"], "ListGroups": []}},
                  "suffixedFormats": {"example": {"group": {"suffix": ":*", "name": "[a-z]+",
                    "actions": ["ReadGroup"]}}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        RequestResourceMembers.SuffixedFormat suffixed = parse(document.toString()).suffixedFormats().getFirst();
        assertEquals(":*", suffixed.suffix());
        assertEquals(Set.of("example:readgroup"), suffixed.actions());
        assertTrue(suffixed.names("arn:aws:example:us-east-1:123456789012:group:a"));
        assertFalse(suffixed.names("arn:aws:example:us-east-1:123456789012:group:a:b"));
        assertFalse(suffixed.names("arn:aws:example:us-east-1:123456789012:other:a"));
        assertFalse(suffixed.names("arn:aws:other:us-east-1:123456789012:group:a"));
        for (String invalid : List.of("{\"example\":{\"other\":{\"suffix\":\":*\",\"name\":\"a\",\"actions\":[\"ReadGroup\"]}}}",
                "{\"example\":{\"group\":{\"suffix\":\"\",\"name\":\"a\",\"actions\":[\"ReadGroup\"]}}}",
                "{\"example\":{\"group\":{\"suffix\":\":*\",\"name\":\"a\",\"actions\":[]}}}",
                "{\"example\":{\"group\":{\"suffix\":\":*\",\"actions\":[\"ReadGroup\"]}}}",
                "{\"example\":{\"group\":{\"suffix\":\":*\",\"name\":\"a\",\"actions\":[\"ListGroups\"]}}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("suffixedFormats", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
        ObjectNode inside = (ObjectNode) MAPPER.readTree(document.toString().replace("group:${Name}",
                "group:${Name}/part"));
        assertNotEquals(document, inside);
        assertThrows(IllegalStateException.class, () -> parse(inside.toString()));
    }

    /**
     * An ARN fits a type when it fits the type's format or one of the alternate formats the table gives it; a list of
     * a type its namespace has no format for, of anything but ARN formats, or empty, is refused.
     */
    @Test
    void theAlternateFormatsOfATypeAreMatchedAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "point": "arn:${Partition}:${Vendor}:${Region}:${Account}:${ResourceType}:${PointId}"
                  }},
                  "alternateFormats": {"example": {"point": ["arn:${Partition}:ec2:${Region}::snapshot/${PointId}"]}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        ArnFormat format = parse(document.toString()).formats().get("example").get("point");
        for (String arn : List.of("arn:aws:backup:us-east-1:000000000000:recovery-point:1",
                "arn:aws:ec2:us-east-1::snapshot/snap-1")) {
            assertTrue(format.pattern().matcher(arn).matches(), arn);
        }
        assertFalse(format.pattern().matcher("arn:aws:ec2:us-east-1::image/ami-1").matches());
        for (String invalid : List.of(
                "{\"example\":{\"unknown\":[\"arn:${Partition}:ec2:${Region}::snapshot/${Id}\"]}}",
                "{\"example\":{\"point\":[\"snapshot/${Id}\"]}}", "{\"example\":{\"point\":[]}}",
                "{\"example\":{\"point\":\"arn:${Partition}:ec2:${Region}::snapshot/${Id}\"}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("alternateFormats", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("alternate formats"), failure.getMessage());
        }
    }

    /**
     * A type the table gives a tag parent has the parent's ARN filled from its own, each id as short as the ARN
     * allows; an ARN of another type, or of none, has none; a parent of no type of the namespace, the type itself, or
     * with a variable the type's format does not give, is refused.
     */
    @Test
    void theTagParentOfATypeIsFilledFromItsArnAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "api": "arn:${Partition}:example:${Region}::/restapis/${RestApiId}",
                    "stage": "arn:${Partition}:example:${Region}::/restapis/${ApiId}/stages/${StageName}",
                    "rule": "arn:${Partition}:example:${Region}:${Account}:/domains/${Name}/rules/${RuleId}",
                    "domain": "arn:${Partition}:example:${Region}::/domains/${Name}"
                  }},
                  "tagParents": {"example": {
                    "stage": {"type": "api", "arn": "arn:${Partition}:example:${Region}::/restapis/${ApiId}"},
                    "rule": {"type": "domain", "arn": "arn:${Partition}:example:${Region}::/domains/${Name}"}
                  }},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        RequestResourceMembers.Table table = parse(document.toString());
        assertEquals(Optional.of("arn:aws:example:eu-west-1::/restapis/a1"),
                table.tagParent("arn:aws:example:eu-west-1::/restapis/a1/stages/prod/stages/x"));
        assertEquals(Optional.of("arn:aws-cn:example:cn-north-1::/domains/d.example.com"),
                table.tagParent("arn:aws-cn:example:cn-north-1:000000000000:/domains/d.example.com/rules/r1"));
        assertEquals(Optional.empty(), table.tagParent("arn:aws:example:eu-west-1::/restapis/a1"));
        assertEquals(Optional.empty(), table.tagParent("not-an-arn"));
        for (String invalid : List.of("{\"example\":{\"stage\":{\"type\":\"unknown\",\"arn\":\"arn:${Partition}:x\"}}}",
                "{\"example\":{\"api\":{\"type\":\"api\",\"arn\":\"arn:${Partition}:example:${Region}::/x\"}}}",
                "{\"example\":{\"stage\":{\"type\":\"api\",\"arn\":\"arn:${Partition}:example::/r/${RestApiId}\"}}}",
                "{\"example\":{\"unknown\":{\"type\":\"api\",\"arn\":\"arn:${Partition}:example::/r\"}}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("tagParents", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("tag parent"), failure.getMessage());
        }
    }

    /**
     * A resource-tag key named after a type a type's resources lie in ({@code containerTagKeys}) reads the resource of
     * that type: its ARN is the container's format filled from the ARN's own variables. A key not naming its
     * container, a container of no type or the type itself, or a format the type's does not fill is refused.
     */
    @Test
    void aContainerTagKeyIsFilledFromTheArnAndChecked() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "TableBucket": "arn:${Partition}:example:${Region}:${Account}:bucket/${TableBucketName}",
                    "Table": "arn:${Partition}:example:${Region}:${Account}:bucket/${TableBucketName}/table/${TableId}"
                  }},
                  "containerTagKeys": {"example": {"Table": {"example:TableBucketTag/": {"type": "TableBucket",
                    "arn": "arn:${Partition}:example:${Region}:${Account}:bucket/${TableBucketName}"}}}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        RequestResourceMembers.Table table = parse(document.toString());
        assertEquals(Map.of("example:TableBucketTag/", "arn:aws:example:us-east-1:111122223333:bucket/analytics"),
                table.containerTagKeys("arn:aws:example:us-east-1:111122223333:bucket/analytics/table/t-1"));
        assertEquals(Map.of(), table.containerTagKeys("arn:aws:example:us-east-1:111122223333:bucket/analytics"));
        assertEquals(Map.of(), table.containerTagKeys("not-an-arn"));
        String container = "\"arn\":\"arn:${Partition}:example:${Region}:${Account}:bucket/${TableBucketName}\"";
        for (String invalid : List.of(
                "{\"example\":{\"Table\":{\"example:BucketTag/\":{\"type\":\"TableBucket\"," + container + "}}}}",
                "{\"example\":{\"Table\":{\"example:UnknownTag/\":{\"type\":\"Unknown\"," + container + "}}}}",
                "{\"example\":{\"Table\":{\"example:TableTag/\":{\"type\":\"Table\"," + container + "}}}}",
                "{\"example\":{\"Table\":{\"example:TableBucketTag/\":{\"type\":\"TableBucket\","
                        + "\"arn\":\"arn:${Partition}:example:${Region}:${Account}:bucket/${Name}\"}}}}",
                "{\"example\":{\"Missing\":{\"example:TableBucketTag/\":{\"type\":\"TableBucket\","
                        + container + "}}}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("containerTagKeys", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("container tag key"), failure.getMessage());
        }
    }

    /**
     * The keys holding the ARN of the resource a type's resources lie in ({@code containerKeys}) are given with the
     * type an ARN is of and its format; none for an ARN of no such type. A key of another namespace, a container of no
     * type or the type itself, or a format other than the container's is refused.
     */
    @Test
    void aContainerKeyIsTheArnOfTheResourceTheTypesLieIn() throws Exception {
        String application = "arn:${Partition}:example:${Region}:${Account}:application/${ApplicationName}";
        String environment = "arn:${Partition}:example:${Region}:${Account}:environment/${ApplicationName}/"
                + "${EnvironmentName}";
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {"application": "%s", "environment": "%s"}},
                  "containerKeys": {"example": {"environment": {"example:InApplication": {"type": "application",
                    "arn": "%s"}}}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """.formatted(application, environment, application));
        RequestResourceMembers.Table table = parse(document.toString());
        String prefix = "arn:aws:example:us-east-1:111122223333:";
        assertEquals(Optional.of(new RequestResourceMembers.Contained("environment", environment, Map.of(
                "example:InApplication", new RequestResourceMembers.TagParent("application", application)))),
                table.containerKeysOf(prefix + "environment/team/shop/prod"));
        assertEquals(Optional.empty(), table.containerKeysOf(prefix + "application/shop"));
        assertEquals(Optional.empty(), table.containerKeysOf("not-an-arn"));
        String container = "\"arn\":\"" + application + "\"";
        for (String invalid : List.of(
                "{\"example\":{\"environment\":{\"other:InApplication\":{\"type\":\"application\"," + container
                        + "}}}}",
                "{\"example\":{\"environment\":{\"example:InApplication\":{\"type\":\"unknown\"," + container
                        + "}}}}",
                "{\"example\":{\"environment\":{\"example:InApplication\":{\"type\":\"environment\","
                        + container + "}}}}",
                "{\"example\":{\"environment\":{\"example:InApplication\":{\"type\":\"application\","
                        + "\"arn\":\"arn:${Partition}:example:${Region}:${Account}:application/${Name}\"}}}}",
                "{\"example\":{\"missing\":{\"example:InApplication\":{\"type\":\"application\"," + container
                        + "}}}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("containerKeys", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("container key"), failure.getMessage());
        }
    }

    @Test
    void generatedContainerKeysGiveAnElasticBeanstalkResourceItsApplication() {
        String prefix = "arn:aws:elasticbeanstalk:us-east-1:111122223333:";
        String application = "arn:${Partition}:elasticbeanstalk:${Region}:${Account}:application/${ApplicationName}";
        for (String resource : List.of("environment/shop/prod", "applicationversion/shop/v1",
                "configurationtemplate/shop/base")) {
            RequestResourceMembers.Contained contained = RequestResourceMembers.table()
                    .containerKeysOf(prefix + resource).orElseThrow();
            assertEquals(resource.substring(0, resource.indexOf('/')), contained.type());
            assertEquals(Map.of("elasticbeanstalk:InApplication",
                    new RequestResourceMembers.TagParent("application", application)), contained.keys(), resource);
        }
        assertEquals(Optional.empty(), RequestResourceMembers.table().containerKeysOf(prefix + "application/shop"));
    }

    /**
     * An ARN fills a format every way its variables allow: a {@code /} in a name that may hold one splits it each way
     * it can, while the partition, Region and account hold no {@code :}; an ARN fitting no way gives none.
     */
    @Test
    void anArnSplitsIntoAFormatsVariablesEveryWayItCan() {
        String version = "arn:${Partition}:example:${Region}:${Account}:applicationversion/${ApplicationName}/"
                + "${VersionLabel}";
        String prefix = "arn:aws:example:us-east-1:111122223333:applicationversion/";
        Map<String, String> place = Map.of("Partition", "aws", "Region", "us-east-1", "Account", "111122223333");
        assertEquals(List.of(with(place, "ApplicationName", "shop", "VersionLabel", "v1")),
                RequestResourceMembers.splits(version, prefix + "shop/v1"));
        assertEquals(List.of(with(place, "ApplicationName", "a", "VersionLabel", "b/c"),
                        with(place, "ApplicationName", "a/b", "VersionLabel", "c")),
                RequestResourceMembers.splits(version, prefix + "a/b/c"));
        assertEquals(List.of(), RequestResourceMembers.splits(version, prefix + "shop"));
        assertEquals(List.of(), RequestResourceMembers.splits(version,
                "arn:aws:other:us-east-1:1:applicationversion/a/b"));
        assertEquals(List.of(Map.of("Partition", "aws", "Region", "", "Account", "", "Name", "a:b")),
                RequestResourceMembers.splits("arn:${Partition}:example:${Region}:${Account}:thing/${Name}",
                        "arn:aws:example:::thing/a:b"));
        // Past the most ways an ARN splits, it is left unsplit.
        assertEquals(List.of(), RequestResourceMembers.splits(version, prefix + "a/".repeat(20) + "b"));
    }

    private static Map<String, String> with(Map<String, String> place, String name, String value, String other,
                                            String otherValue) {
        Map<String, String> values = new LinkedHashMap<>(place);
        values.put(name, value);
        values.put(other, otherValue);
        return values;
    }

    @Test
    void generatedContainerTagKeysReadTheBucketsOfS3S3TablesAndS3Vectors() {
        assertEquals(Map.of("s3:BucketTag/", "arn:aws:s3:::reports"),
                RequestResourceMembers.table().containerTagKeys("arn:aws:s3:::reports/2026/q4.csv"));
        assertEquals(Map.of("s3tables:TableBucketTag/", "arn:aws:s3tables:us-east-1:111122223333:bucket/analytics"),
                RequestResourceMembers.table().containerTagKeys(
                        "arn:aws:s3tables:us-east-1:111122223333:bucket/analytics/table/t-1"));
        assertEquals(Map.of("s3vectors:VectorBucketTag/", "arn:aws:s3vectors:us-east-1:111122223333:bucket/embeddings"),
                RequestResourceMembers.table().containerTagKeys(
                        "arn:aws:s3vectors:us-east-1:111122223333:bucket/embeddings/index/docs"));
        assertEquals(Map.of(), RequestResourceMembers.table().containerTagKeys("arn:aws:s3:::reports"));
    }

    @Test
    void modeledIntegerArnVariablesNormalizeOnlyTheirOwnValues() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "version": "arn:${Partition}:example:${Region}:${Account}:item:${Name}:${Version}"
                  }},
                  "integerVariables": {"example": {"version": ["Version"]}},
                  "operations": {"example:Read": {"resources": []}}
                }
                """);
        ArnFormat format = parse(document.toString()).formats().get("example").get("version");
        String prefix = "arn:aws-cn:example:cn-north-1:000000000001:item:001:";
        assertEquals(prefix + "1", format.checked(prefix + "01"));
        assertEquals(prefix + "1", format.checked(prefix + "+1"));
        for (String invalid : List.of("latest", "*", "9223372036854775808")) {
            assertEquals(prefix + invalid, format.checked(prefix + invalid));
        }
        for (String invalid : List.of("[]", "{\"unknown\":{\"version\":[\"Version\"]}}",
                "{\"example\":{\"unknown\":[\"Version\"]}}", "{\"example\":{\"version\":[\"Account\"]}}",
                "{\"example\":{\"version\":\"Version\"}}", "{\"example\":{\"version\":[1]}}")) {
            ObjectNode changed = document.deepCopy();
            changed.set("integerVariables", MAPPER.readTree(invalid));
            IllegalStateException failure = assertThrows(IllegalStateException.class, () -> parse(changed.toString()));
            assertTrue(failure.getMessage().contains("integerVariables"), failure.getMessage());
        }
    }

    @Test
    void generatedIdTargetsValidateTheirMemberWireNameAndDiscriminators() throws Exception {
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode document = (ObjectNode) mapper.readTree("""
                {"namespaces":{"ec2":["ec2"]},"arnFormats":{"ec2":{
                "instance":"arn:${Partition}:ec2:${Region}:${Account}:instance/${InstanceId}",
                "volume":"arn:${Partition}:ec2:${Region}:${Account}:volume/${VolumeId}"}},
                "operations":{"ec2:Tag":{"types":["instance","volume"],"resources":[],
                "targets":{"member":"Resources[]","query":"ResourceId","prefixes":{"instance":"i-"}}}}}
                """);
        assertEquals("ResourceId", parse(document.toString()).targets().get("ec2:Tag").query());
        for (String invalid : List.of(
                "{\"member\":\"Resources\",\"query\":\"ResourceId\",\"prefixes\":{\"instance\":\"i-\"}}",
                "{\"member\":\"Resources[]\",\"query\":\"ResourceId.member\",\"prefixes\":{\"instance\":\"i-\"}}",
                "{\"member\":\"Resources[]\",\"query\":\"ResourceId\",\"prefixes\":{\"unknown\":\"i-\"}}",
                "{\"member\":\"Resources[]\",\"query\":\"ResourceId\",\"prefixes\":{\"instance\":\"\"}}",
                "{\"member\":\"Resources[]\",\"query\":\"ResourceId\",\"prefixes\":{\"instance\":\"i-\",\"volume\":\"i-\"}}")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("operations").path("ec2:Tag")).set("targets", mapper.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
    }

    @Test
    void generatedResourceTagKeysValidateTheirPrefixesAndResourceTypes() throws Exception {
        assertEquals(List.of("aws:ResourceTag/", "ec2:ResourceTag/"),
                RequestResourceMembers.table().resourceTagKeys().get("ec2").get("instance"));
        // Secrets Manager writes its key `secretsmanager:ResourceTag/tag-key`, SSM spells the word `resourceTag`.
        assertEquals(List.of("aws:ResourceTag/", "secretsmanager:ResourceTag/"),
                RequestResourceMembers.table().resourceTagKeys().get("secretsmanager").get("Secret"));
        assertEquals(List.of("aws:ResourceTag/", "ssm:resourceTag/"),
                RequestResourceMembers.table().resourceTagKeys().get("ssm").get("parameter"));
        assertEquals(List.of("aws:ResourceTag/", "rds:pg-tag/"),
                RequestResourceMembers.table().resourceTagKeys().get("rds").get("pg"));
        // S3 writes the type before `Tag`: the bucket's own `s3:BucketTag/`.
        assertEquals(List.of("aws:ResourceTag/", "s3:BucketTag/"),
                RequestResourceMembers.table().resourceTagKeys().get("s3").get("bucket"));
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {"namespaces":{"example":["example"]},"arnFormats":{"example":{
                "thing":"arn:${Partition}:example:${Region}:${Account}:thing/${ThingId}"}},
                "resourceTagKeys":{"example":{"thing":["vendor:ResourceTag/"]}},
                "operations":{"example:Read":{"resources":[]}}}
                """);
        assertEquals(List.of("vendor:ResourceTag/"),
                parse(document.toString()).resourceTagKeys().get("example").get("thing"));
        for (String invalid : List.of("{\"missing\":[\"vendor:ResourceTag/\"]}",
                "{\"thing\":\"vendor:ResourceTag/\"}", "{\"thing\":[\"vendor:ResourceTag\"]}",
                "{\"thing\":[\"vendor:ResourceTag/\",\"vendor:ResourceTag/\"]}",
                "{\"thing\":[\"vendor:thing-tag/\"]}", "{\"thing\":[\"example:other-tag/\"]}",
                "{\"thing\":[\"example:req-tag/\"]}")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("resourceTagKeys")).set("example", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
    }

    /**
     * A namespace the table gives a format of a key for a resource's own tag ({@code tagKeyFormats}) may name a type in
     * that format, as DMS names a replication instance's {@code dms:rep-tag/}, and not with the word the format keeps
     * for a request's tags.
     */
    @Test
    void aTagKeyFormatLetsAResourceTagKeyNameItsTypeThatWay() throws Exception {
        assertEquals(List.of("aws:ResourceTag/", "dms:rep-tag/"),
                RequestResourceMembers.table().resourceTagKeys().get("dms").get("ReplicationInstance"));
        assertEquals(List.of("aws:ResourceTag/", "dms:subgrp-tag/"),
                RequestResourceMembers.table().resourceTagKeys().get("dms").get("ReplicationSubnetGroup"));
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {"namespaces":{"example":["example"]},"arnFormats":{"example":{
                "thing":"arn:${Partition}:example:${Region}:${Account}:thing/${ThingId}"}},
                "resourceTagKeys":{"example":{"thing":["example:th-tag/"]}},
                "tagKeyFormats":{"example":{"prefix":"example:","suffix":"-tag/","request":"req"}},
                "operations":{"example:Read":{"resources":[]}}}
                """);
        assertEquals(List.of("example:th-tag/"),
                parse(document.toString()).resourceTagKeys().get("example").get("thing"));
        for (String invalid : List.of("[\"example:req-tag/\"]", "[\"vendor:th-tag/\"]", "[\"example:Th-tag/\"]",
                "[\"example:-tag/\"]", "[\"example:th-label/\"]")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("resourceTagKeys").path("example")).set("thing", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
        for (String invalid : List.of("{\"vendor\":{\"prefix\":\"vendor:\",\"suffix\":\"-tag/\",\"request\":\"req\"}}",
                "{\"example\":{\"prefix\":\"vendor:\",\"suffix\":\"-tag/\",\"request\":\"req\"}}",
                "{\"example\":{\"prefix\":\"example:\",\"suffix\":\"tag/\",\"request\":\"req\"}}",
                "{\"example\":{\"prefix\":\"example:\",\"suffix\":\"-tag/\",\"request\":\"\"}}",
                "{\"example\":{\"prefix\":\"example:\",\"suffix\":\"-tag/\"}}",
                "{\"example\":{\"prefix\":\"example:\",\"suffix\":\"-tag/\",\"request\":\"req\",\"other\":\"x\"}}",
                "{\"example\":\"example:{resource type}-tag/\"}", "[]")) {
            // No key of the format, so the format alone is what is refused.
            ObjectNode changed = document.deepCopy();
            changed.set("resourceTagKeys", MAPPER.readTree("{\"example\":{\"thing\":[\"aws:ResourceTag/\"]}}"));
            parse(changed.toString());
            changed.set("tagKeyFormats", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
    }

    @Test
    void forwardedRequestsJoinTheirActionsRecordedTypeAndViaServiceKeyAndRefuseAnythingElse() throws Exception {
        assertEquals(List.of(new RequestResourceMembers.Forwarded("kms:Decrypt", "key", "snapshot", "kmsKeyId",
                        "redshift-serverless", "kms:ViaService")),
                RequestResourceMembers.table().forwarded().get("redshift-serverless:RestoreFromSnapshot"));
        assertEquals(List.of(new RequestResourceMembers.Forwarded("kms:Decrypt", "key", "snapshot", "KmsKeyId",
                        "redshift", "kms:ViaService")),
                RequestResourceMembers.table().forwarded().get("redshift:RestoreFromClusterSnapshot"));
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {"namespaces":{"example":["example"]},"arnFormats":{"example":{
                "thing":"arn:${Partition}:example:${Region}:${Account}:thing/${ThingId}"}},
                "forwardedActions":{"keys:Decrypt":{"type":"key",
                "format":"arn:${Partition}:keys:${Region}:${Account}:key/${KeyId}"}},
                "operations":{"example:Restore":{"types":["thing"],"resources":[],
                "forwarded":[{"action":"keys:Decrypt","of":"thing","member":"keysKeyId","endpoint":"example"}]}}}
                """);
        assertEquals(List.of(new RequestResourceMembers.Forwarded("keys:Decrypt", "key", "thing", "keysKeyId",
                "example", null)), parse(document.toString()).forwarded().get("example:Restore"));
        for (String invalid : List.of(
                "[{\"action\":\"keys:Encrypt\",\"of\":\"thing\",\"member\":\"keysKeyId\",\"endpoint\":\"example\"}]",
                "[{\"action\":\"keys:Decrypt\",\"of\":\"gadget\",\"member\":\"keysKeyId\",\"endpoint\":\"example\"}]",
                "[{\"action\":\"keys:Decrypt\",\"of\":\"thing\",\"member\":\"Keys[]\",\"endpoint\":\"example\"}]",
                "[{\"action\":\"keys:Decrypt\",\"of\":\"thing\",\"member\":\"keysKeyId\",\"endpoint\":\"\"}]",
                "[{\"action\":\"keys:Decrypt\",\"of\":\"thing\",\"member\":\"keysKeyId\"}]")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("operations").path("example:Restore")).set("forwarded", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
        ObjectNode otherKey = document.deepCopy();
        ((ObjectNode) otherKey.path("forwardedActions").path("keys:Decrypt")).put("viaService", "other:ViaService");
        assertThrows(IllegalStateException.class, () -> parse(otherKey.toString()));
    }

    @Test
    void aRequestAsksWhatTheRecordOfItsResourceHoldsForItAndIsDelegatedOtherwise() throws Exception {
        RequestResourceMembers.RecordUse invoke = new RequestResourceMembers.RecordUse("lambda:InvokeFunction",
                "function", "Configuration.TransformationConfigurations[].ContentTransformation.AwsLambda.FunctionArn",
                "Configuration.TransformationConfigurations[].Actions");
        assertEquals(new RequestResourceMembers.RecordForwarded("objectlambdaaccesspoint",
                        "s3control:GetAccessPointConfigurationForObjectLambda", "s3-object-lambda.amazonaws.com",
                        List.of(invoke), "Configuration.SupportingAccessPoint"),
                RequestResourceMembers.table().recordForwarded().get("s3-object-lambda:GetObject"));
        // A transformation names GetObject, HeadObject, ListObjects and ListObjectsV2 alone.
        assertEquals(List.of(), RequestResourceMembers.table().recordForwarded().get("s3-object-lambda:PutObject")
                .forwarded());
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {"namespaces":{"example":["example"]},"arnFormats":{"example":{
                "view":"arn:${Partition}:example:${Region}:${Account}:view/${ViewName}"}},
                "operations":{"example:Get":{"types":["view"],"resources":[]}},
                "recordForwarded":{"example:Get":{"of":"view","record":"control:GetView",
                "calledVia":"example.amazonaws.com","forwarded":[{"action":"fn:Invoke","type":"function",
                "member":"Steps[].Function","for":"Steps[].Operations"}],"delegated":"Store"}}}
                """);
        assertEquals(new RequestResourceMembers.RecordForwarded("view", "control:GetView",
                "example.amazonaws.com", List.of(new RequestResourceMembers.RecordUse("fn:Invoke", "function",
                "Steps[].Function", "Steps[].Operations")), "Store"),
                parse(document.toString()).recordForwarded().get("example:Get"));
        for (String invalid : List.of(
                "{\"of\":\"gadget\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\",\"delegated\":\"Store\"}",
                "{\"of\":\"view\",\"record\":\"GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\",\"delegated\":\"Store\"}",
                "{\"of\":\"view\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"\",\"delegated\":\"Store\"}",
                "{\"of\":\"view\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\"}",
                "{\"of\":\"view\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\",\"delegated\":\"Store\",\"other\":true}",
                "{\"of\":\"view\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\",\"forwarded\":[{\"action\":\"example:Invoke\","
                        + "\"type\":\"function\",\"member\":\"Steps[].Function\",\"for\":\"Steps[].Operations\"}]}",
                "{\"of\":\"view\",\"record\":\"control:GetView\","
                        + "\"calledVia\":\"example.amazonaws.com\",\"forwarded\":[{\"action\":\"fn:Invoke\","
                        + "\"type\":\"function\",\"member\":\"Function\",\"for\":\"Steps[].Operations\"}]}")) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("recordForwarded")).set("example:Get", MAPPER.readTree(invalid));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid);
        }
    }

    @Test
    void aRequestThroughAMultiRegionAccessPointIsCheckedAsOneThroughAnAccessPointOverTheRoutedBucket()
            throws Exception {
        RequestResourceMembers.MultiRegionAccessPoints s3 = RequestResourceMembers.table().multiRegionAccessPoints()
                .get("s3");
        assertEquals("accesspoint", s3.type());
        assertEquals("bucket", s3.underlying());
        assertEquals(Map.of("object", "accesspointobject"), s3.operations().get("s3:GetObject"));
        assertEquals(Map.of("bucket", "accesspoint"), s3.operations().get("s3:ListObjectsV2"));
        // CopyObject takes one only as the destination its request names.
        assertEquals(Set.of("s3:CopyObject"), s3.copies());
        assertEquals(new RequestResourceMembers.AccessPointKey(null, "Account", null),
                s3.keys().get("s3:DataAccessPointAccount"));
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {"namespaces":{"example":["example"]},"arnFormats":{"example":{
                "point":"arn:${Partition}:example:${Region}:${Account}:point/${PointName}",
                "pointthing":"arn:${Partition}:example:${Region}:${Account}:point/${PointName}/thing/${ThingName}",
                "thing":"arn:${Partition}:example:::${StoreName}/${ThingName}",
                "store":"arn:${Partition}:example:::${StoreName}"}},
                "operations":{"example:Get":{"types":["pointthing","thing"],"resources":[]},
                "example:Copy":{"types":["pointthing","thing"],"resources":[]}},
                "multiRegionAccessPoints":{"example":{"type":"point","operations":{
                "example:Get":{"thing":"pointthing"},"example:Copy":{"thing":"pointthing"}},
                "copies":["example:Copy"],"underlying":"store","keys":{"example:PointArn":{"arn":"point"},
                "example:PointAccount":{"variable":"Account"}}}}}
                """);
        RequestResourceMembers.MultiRegionAccessPoints parsed = parse(document.toString()).multiRegionAccessPoints()
                .get("example");
        assertEquals(new RequestResourceMembers.MultiRegionAccessPoints("point",
                Map.of("example:Get", Map.of("thing", "pointthing"), "example:Copy", Map.of("thing", "pointthing")),
                Set.of("example:Copy"), "store", Map.of(
                        "example:PointArn", new RequestResourceMembers.AccessPointKey("point", null, null),
                        "example:PointAccount", new RequestResourceMembers.AccessPointKey(null, "Account", null))),
                parsed);
        for (Map.Entry<String, String> invalid : List.of(
                Map.entry("type", "\"gadget\""),
                Map.entry("underlying", "\"gadget\""),
                Map.entry("operations", "{\"example:Get\":{\"store\":\"pointthing\"}}"),
                Map.entry("copies", "[\"example:Put\"]"),
                Map.entry("keys", "{\"example:PointArn\":{\"arn\":\"point\",\"variable\":\"Account\"}}"),
                Map.entry("keys", "{\"example:PointAccount\":{\"variable\":\"ThingName\"}}"))) {
            ObjectNode changed = document.deepCopy();
            ((ObjectNode) changed.path("multiRegionAccessPoints").path("example")).set(invalid.getKey(),
                    MAPPER.readTree(invalid.getValue()));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), invalid.toString());
        }
    }

    @Test
    void aRouteTypeIsReadAsAReferenceTypeAndNeverUnderOneOfItsNames() throws Exception {
        // API Gateway's developer guide gives the paths of resources the Service Reference gives no type, and an API
        // Gateway v2 path label holds a hyphen.
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {
                    "Tags": "arn:${Partition}:example:${Region}::/tags/${UrlEncodedResourceARN}"
                  }},
                  "pathFormats": {"example": {
                    "/sdktypes (resource-path-specifier)": "arn:${Partition}:example:${Region}::/sdktypes"
                  }},
                  "operations": {
                    "example:GetSdkTypes": {"resources": [{"type": "/sdktypes (resource-path-specifier)", "fill": {}}]},
                    "example:GetTags": {
                      "resources": [{"type": "Tags", "fill": {"UrlEncodedResourceARN": "ResourceArn"}}],
                      "located": {"ResourceArn": "{resource-arn}"}
                    }
                  }
                }
                """);
        RequestResourceMembers.Table table = parse(document.toString());
        assertEquals(Set.of("Tags", "/sdktypes (resource-path-specifier)"), table.formats().get("example").keySet());
        assertEquals(List.of("/sdktypes (resource-path-specifier)"),
                table.operations().get("example:GetSdkTypes").getFirst().types());
        ObjectNode clash = document.deepCopy();
        ((ObjectNode) clash.path("pathFormats").path("example"))
                .put("Tags", "arn:${Partition}:example:${Region}::/tags");
        assertThrows(IllegalStateException.class, () -> parse(clash.toString()));
    }

    @Test
    void anOperationCheckedAsSeveralActionsHasEachResourceUnderItsAction() throws Exception {
        // KMS's ReEncrypt is authorized by kms:ReEncryptFrom on its source key and kms:ReEncryptTo on its destination.
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"example": ["example"]},
                  "arnFormats": {"example": {"key": "arn:${Partition}:example:${Region}:${Account}:key/${KeyId}"}},
                  "operations": {
                    "example:ReEncrypt": {
                      "actions": {"example:ReEncryptFrom": ["key"], "example:ReEncryptTo": ["key"]},
                      "resources": [
                        {"type": "key", "fill": {"KeyId": "SourceKeyId"}, "action": "example:ReEncryptFrom"},
                        {"types": ["key"], "through": "CiphertextBlob", "when": {"SourceKeyId": [null]},
                         "action": "example:ReEncryptFrom"},
                        {"type": "key", "fill": {"KeyId": "DestinationKeyId"}, "action": "example:ReEncryptTo"}
                      ]
                    }
                  }
                }
                """);
        RequestResourceMembers.Table table = parse(document.toString());
        assertEquals(List.of(), table.operations().get("example:ReEncrypt"));
        Map<String, List<Resource>> checkedAs = table.checkedAs().get("example:ReEncrypt");
        assertEquals(List.of("example:ReEncryptFrom", "example:ReEncryptTo"), List.copyOf(checkedAs.keySet()));
        assertEquals(2, checkedAs.get("example:ReEncryptFrom").size());
        assertEquals(new Member("CiphertextBlob", false), checkedAs.get("example:ReEncryptFrom").get(1).through());
        assertEquals(Map.of("KeyId", new Member("DestinationKeyId", false)),
                checkedAs.get("example:ReEncryptTo").getFirst().fill());
        ObjectNode unrecorded = document.deepCopy();
        ((ObjectNode) unrecorded.path("operations").path("example:ReEncrypt").path("resources").path(0))
                .put("action", "example:ReEncrypt");
        assertThrows(IllegalStateException.class, () -> parse(unrecorded.toString()));
        ObjectNode unchecked = document.deepCopy();
        ((ObjectNode) unchecked.path("operations").path("example:ReEncrypt").path("resources").path(2))
                .remove("action");
        assertThrows(IllegalStateException.class, () -> parse(unchecked.toString()));
    }

    @Test
    void theTableReadsItsNamespacesAndGivesEachTypeItNamesAnArnFormat() {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        assertTrue(table.namespaces().containsAll(List.of("cognito-idp", "ecr", "elasticloadbalancing", "states")));
        assertTrue(table.namespaces().containsAll(List.of("lambda", "logs", "iam")));
        assertEquals(Set.of(), table.operations().keySet().stream()
                .filter(operation -> !table.namespaces().contains(operation.substring(0, operation.indexOf(':'))))
                .collect(Collectors.toSet()), "every operation read is one of a namespace read whole");
        assertTrue(table.namespaces().stream().noneMatch(table.notCovered()::contains));
        assertTrue(table.operations().containsKey("rds:CreateDBParameterGroup"));
        assertTrue(table.operations().containsKey("rds:CreateDBProxy"));
        assertTrue(table.otherNamespaces().stream().noneMatch(table.notCovered()::contains));
        table.operations().forEach((operation, resources) -> {
            Map<String, ArnFormat> formats = table.formats().get(operation.substring(0, operation.indexOf(':')));
            resources.forEach(resource -> assertTrue(formats.keySet().containsAll(resource.types()), operation));
        });
    }

    @Test
    void anArnFormatMatchesAnArnOfItsTypeAndNoOther() {
        ArnFormat group = format("arn:${Partition}:elasticloadbalancing:${Region}:${Account}:targetgroup/${TargetGroupName}/${TargetGroupId}");
        assertTrue(group.pattern().matcher("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/abc").matches());
        assertTrue(group.pattern().matcher("arn:aws-cn:elasticloadbalancing:cn-north-1:000000000000:targetgroup/a/b").matches());
        assertFalse(group.pattern().matcher("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/a/b").matches());
        assertFalse(group.pattern().matcher("arn:aws:iam::000000000000:role/targetgroup/a/b").matches());
        assertFalse(group.pattern().matcher("arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup//b").matches());
    }

    @Test
    void anUnqualifiedTypesArnIsCheckedWithoutItsQualifier() {
        String machine = "arn:aws:states:us-east-1:000000000000:stateMachine:orders";
        String format = "arn:${Partition}:states:${Region}:${Account}:stateMachine:${StateMachineName}";
        ArnFormat unqualified = new ArnFormat(format, RequestResourceMembers.pattern(format), true);
        assertEquals(machine, unqualified.checked(machine + ":PROD"));
        assertEquals(machine, unqualified.checked(machine));
        assertEquals(machine + ":PROD", format(unqualified.format()).checked(machine + ":PROD"));
        assertTrue(RequestResourceMembers.table().formats().get("states").get("statemachine").unqualified());
        assertFalse(RequestResourceMembers.table().formats().get("states").get("execution").unqualified());
    }

    @Test
    void connectionsAndApiDestinationsAreOfTypesWhoseServiceMintsAnIdAfterTheirName() {
        Map<String, ArnFormat> events = RequestResourceMembers.table().formats().get("events");
        assertTrue(events.get("connection").minted());
        assertTrue(events.get("api-destination").minted());
        assertFalse(events.get("event-bus").minted());
        // A secret is followed by the six characters botocore documents Secrets Manager adding after its name.
        assertEquals("-??????",
                RequestResourceMembers.table().formats().get("secretsmanager").get("Secret").mintedSuffix());
        assertNull(events.get("event-bus").mintedSuffix());
    }

    @Test
    void aScalableTargetIsFoundByTheMembersItsServiceReadsNotFilledByItsResourceId() {
        List<Member> triple = List.of(new Member("ServiceNamespace", false), new Member("ResourceId", false),
                new Member("ScalableDimension", false));
        for (String operation : List.of("RegisterScalableTarget", "DeregisterScalableTarget", "PutScalingPolicy",
                "DeleteScalingPolicy", "PutScheduledAction", "DeleteScheduledAction")) {
            Resource target = RequestResourceMembers.table().operations().get("application-autoscaling:" + operation)
                    .stream().filter(resource -> resource.arn() == null).findFirst().orElseThrow();
            assertEquals(triple, target.find(), operation);
            assertTrue(target.fill().isEmpty(), operation);
        }
        String formats = "\"arnFormats\":{\"a\":{\"target\":\"arn:${Partition}:a:${Region}:${Account}:target/${Id}\"}}";
        assertEquals(List.of(new Member("Namespace", false), new Member("Dimension", false)), parseUnchecked(document(
                formats, "{\"type\":\"target\",\"fill\":{},\"find\":[\"Namespace\",\"Dimension\"]}"))
                .operations().get("a:Op").getFirst().find());
        // No members, a list beside another, members beside one filling it, no list of them, or beside members
        // reading it otherwise.
        for (String bad : List.of("\"fill\":{},\"find\":[]", "\"fill\":{},\"find\":[\"Ids[]\",\"Namespace\"]",
                "\"fill\":{\"Id\":\"Id\"},\"find\":[\"Namespace\"]", "\"fill\":{},\"find\":\"Namespace\"",
                "\"fill\":{},\"find\":{\"a\":\"Namespace\"}",
                "\"fill\":{},\"find\":[\"Namespace\"],\"absent\":{\"Namespace\":\"ecs\"}")) {
            assertThrows(IllegalStateException.class,
                    () -> parse(document(formats, "{\"type\":\"target\"," + bad + "}")), bad);
        }
        // The account its member gives is the one it is found in.
        assertEquals(new Member("registryId", false), parseUnchecked(document(formats,
                "{\"type\":\"target\",\"fill\":{},\"find\":[\"Namespace\"],\"account\":\"registryId\"}"))
                .operations().get("a:Op").getFirst().account());
        // Nor beside an ARN member, which names the resource itself.
        assertThrows(IllegalStateException.class, () -> parse(document(formats,
                "{\"types\":[\"target\"],\"arn\":\"TargetArn\",\"find\":[\"Namespace\"]}")));
    }

    @Test
    void aDataApiSessionNamesTheClusterOrWorkgroupItRunsOnThroughItsSessionId() {
        Resource session = new Resource(List.of("cluster", "workgroup"), null, Map.of(), Map.of(), Map.of(), Map.of(),
                null, Map.of(), false, List.of(), null, new Member("SessionId", false));
        for (String operation : List.of("ExecuteStatement", "BatchExecuteStatement")) {
            assertEquals(session, RequestResourceMembers.table().operations().get("redshift-data:" + operation)
                    .getLast().withApis(List.of()), operation);
        }
        assertTrue(RequestResourceMembers.table().operations().get("redshift-data:ListSessions").isEmpty());
        String formats = "\"arnFormats\":{\"a\":{\"cluster\":\"arn:${Partition}:a:${Region}:${Account}:cluster:${Name}\","
                + "\"group\":\"arn:${Partition}:a:${Region}:${Account}:group/${Id}\"}}";
        assertEquals(new Member("SessionId", false), parseUnchecked(document(formats,
                "{\"types\":[\"cluster\",\"group\"],\"through\":\"SessionId\",\"endpoint\":\"a\"}"))
                .operations().get("a:Op").getFirst().through());
        // A list's structures' field names one through each of its values, when another member is absent.
        Resource each = parseUnchecked(document(formats, "{\"types\":[\"group\"],\"through\":\"Parts[].PartId\","
                + "\"when\":{\"GroupId\":[null]}}")).operations().get("a:Op").getFirst();
        assertEquals(new Member("Parts", true, new Member("PartId", false)), each.through());
        assertEquals(Map.of("GroupId", List.of("")), each.when());
        // No types, a type with no format, no member, or beside members reading it otherwise.
        for (String bad : List.of("\"types\":[],\"through\":\"SessionId\"",
                "\"types\":[\"pool\"],\"through\":\"SessionId\"", "\"types\":[\"group\"],\"through\":\"Ids[][]\"",
                "\"types\":[\"group\"],\"through\":\"Session..Name\"",
                "\"types\":[\"group\"],\"through\":\"SessionId\",\"unless\":{\"GroupId\":[null]}",
                "\"types\":[\"group\"],\"through\":\"SessionId\",\"when\":{\"Ids[]\":[\"a\"]}",
                "\"types\":[\"group\"],\"through\":\"SessionId\",\"arn\":\"GroupArn\"",
                "\"types\":[\"group\"],\"through\":\"SessionId\",\"before\":\"#\"",
                "\"type\":\"group\",\"fill\":{},\"through\":\"SessionId\"")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats, "{" + bad + "}")), bad);
        }
    }

    /**
     * A member giving the id of a resource of one of several types names it by the type whose id prefix the value
     * begins with ({@code prefixes}), one for each of its types, none the start of another's.
     */
    @Test
    void aMemberGivingAnIdOfOneOfSeveralTypesIsReadByEachTypesPrefix() {
        String formats = "\"arnFormats\":{\"a\":{"
                + "\"cluster\":\"arn:${Partition}:a:${Region}:${Account}:cluster:${Name}\","
                + "\"group\":\"arn:${Partition}:a:${Region}:${Account}:group/${Id}\"}}";
        Resource node = parseUnchecked(document(formats, "{\"types\":[\"cluster\",\"group\"],\"through\":\"NodeId\","
                + "\"prefixes\":{\"cluster\":\"c-\",\"group\":\"g-\"}}")).operations().get("a:Op").getFirst();
        assertEquals(new Member("NodeId", false), node.through());
        assertEquals(Map.of("cluster", "c-", "group", "g-"), node.prefixes());
        for (String bad : List.of("\"prefixes\":{\"cluster\":\"c-\"}",
                "\"prefixes\":{\"cluster\":\"c-\",\"group\":\"\"}",
                "\"prefixes\":{\"cluster\":\"c-\",\"group\":\"c-x\"}",
                "\"prefixes\":{\"cluster\":\"c-\",\"group\":\"g-\",\"pool\":\"p-\"}",
                "\"prefixes\":{}", "\"prefixes\":[\"c-\"]",
                "\"prefixes\":{\"cluster\":\"c-\",\"group\":\"g-\"},\"described\":\"GroupId\"")) {
            String row = "{\"types\":[\"cluster\",\"group\"],\"through\":\"NodeId\"," + bad + "}";
            assertThrows(IllegalStateException.class, () -> parse(document(formats, row)), bad);
        }
    }

    @Test
    void aMalformedTableFailsToLoad() {
        assertThrows(IllegalStateException.class, () -> parse("{\"operations\":{}}"));
        // An operation of a namespace the file does not read.
        assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]},\"arnFormats\":{},"
                + "\"operations\":{\"b:Op\":{\"resources\":[]}}}"));
        // A type with no format, a variable the format does not have, a member that is no member.
        String formats = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\"}}";
        assertThrows(IllegalStateException.class, () -> parse(document(formats, "{\"types\":[\"other\"],\"arn\":\"Arn\"}")));
        assertThrows(IllegalStateException.class, () -> parse(document(formats, "{\"type\":\"thing\",\"fill\":{\"Other\":\"Name\"}}")));
        assertThrows(IllegalStateException.class, () -> parse(document(formats, "{\"types\":[\"thing\"],\"arn\":\"a..d\"}")));
        assertThrows(IllegalStateException.class, () -> parse(
                "{\"namespaces\":{\"a\":[]},\"arnFormats\":{\"a\":{\"thing\":\"*\"}},\"operations\":{\"a:Op\":{\"resources\":[]}}}"));
        // A type made under a parent whose format it does not extend by one id.
        for (String part : List.of("part/${PartName}", "part/${ThingName}/${A}/${B}", "thing/${ThingName}/${PartId}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]},\"arnFormats\":{\"a\":{"
                    + "\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\","
                    + "\"part\":\"arn:${Partition}:a:${Region}:${Account}:" + part + "\"}},\"operations\":{\"a:Op\":"
                    + "{\"resources\":[],\"creates\":[{\"type\":\"part\",\"parent\":\"thing\",\"arn\":\"ThingArn\"}]}}}"),
                    part);
        }
        // An ARN member and a member filling a variable are read at any depth, past structures, lists and maps (IoT
        // SiteWise's `computationModelDataBinding{}.list[].assetProperty.assetId`); a path of no member is refused.
        Member deep = new Member("Bindings", false, new Member("List", true, new Member("Asset", false,
                new Member("Id", false))), true);
        assertEquals("Bindings{}.List[].Asset.Id", deep.path());
        assertEquals(Map.of("ThingName", deep), parseUnchecked(document(formats,
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"" + deep.path() + "\"}}"))
                .operations().get("a:Op").getFirst().fill());
        assertEquals(deep, parseUnchecked(document(formats, "{\"types\":[\"thing\"],\"arn\":\"" + deep.path() + "\"}"))
                .operations().get("a:Op").getFirst().arn());
        for (String bad : List.of("A[][].Name", "A..Name", "A[]Name", "A.Name.")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats,
                    "{\"types\":[\"thing\"],\"arn\":\"" + bad + "\"}")), bad);
            assertThrows(IllegalStateException.class, () -> parse(document(formats,
                    "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"" + bad + "\"}}")), bad);
        }
        // A list of strings in a top-level structure fills one for each of its values (ImportInstance's
        // `LaunchSpecification.GroupIds[]`), and so does one in a structure inside it (CreateFleet's
        // `ReservedCapacityOptions.CapacityReservationTarget.CapacityReservationIds[]`).
        assertEquals(Map.of("ThingName", new Member("A", false, new Member("Names", true))),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A.Names[]\"}}"))
                        .operations().get("a:Op").getFirst().fill());
        assertEquals(Map.of("ThingName", new Member("A", false, new Member("B", false, new Member("Names", true)))),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A.B.Names[]\"}}"))
                        .operations().get("a:Op").getFirst().fill());
        // A field of each of the structures of a list inside a top-level structure fills one (RequestSpotFleet's
        // `SpotFleetRequestConfig.LaunchSpecifications[].ImageId`).
        assertEquals(Map.of("ThingName", new Member("Fleet", false, new Member("Specs", true,
                        new Member("Groups", true, new Member("Name", false))))),
                parseUnchecked(document(formats,
                        "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Fleet.Specs[].Groups[].Name\"}}"))
                        .operations().get("a:Op").getFirst().fill());
        // A field of each structure a list of each of a list's structures holds fills a variable, or a field of a
        // structure inside it (CreateFleet's `LaunchTemplateConfigs[].Overrides[].Placement.GroupName`).
        assertEquals(Map.of("ThingName", new Member("A", true, new Member("Items", true,
                        new Member("Item", false, new Member("Name", false))))),
                parseUnchecked(document(formats,
                        "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A[].Items[].Item.Name\"}}"))
                        .operations().get("a:Op").getFirst().fill());
        // Each of a list each of a list's structures holds fills a variable, one value each (RunInstances'
        // `NetworkInterfaces[].Groups[]`), and an EC2 Query request sends it under each step's wire name.
        Member listed = new Member("A", true, new Member("Names", true));
        assertEquals(Map.of("ThingName", listed), parseUnchecked(document(formats,
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A[].Names[]\"}}")).operations().get("a:Op")
                .getFirst().fill());
        String ec2 = "{\"namespaces\":{\"ec2\":[]},\"arnFormats\":{\"ec2\":{\"thing\":"
                + "\"arn:${Partition}:ec2:${Region}:${Account}:thing/${ThingName}\"}},\"operations\":{\"ec2:Op\":"
                + "{\"resources\":[{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A[].Names[]\"}}],\"ec2Query\":";
        assertEquals(Map.of(listed, "Item.Name"),
                parseUnchecked(ec2 + "{\"A[].Names[]\":\"Item.Name\"}}}}").ec2Query().get("ec2:Op"));
        for (String bad : List.of("{\"A[].Names[]\":\"Name\"}", "{\"A[].Names[]\":\"Item..Name\"}")) {
            assertThrows(IllegalStateException.class, () -> parse(ec2 + bad + "}}}"), bad);
        }
        // A field of each of a list's structures fills a variable, read as given or as an ARN, which only a member
        // filling a variable is.
        Member each = new Member("A", true, new Member("Name", false));
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", each), Map.of(), Map.of(),
                Map.of("A[].Name", "thing"), null, Map.of(), false, null)),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A[].Name\"},"
                        + "\"arnOf\":{\"A[].Name\":\"thing\"}}"))
                        .operations().get("a:Op"));
        assertEquals("A[].Name", each.path());
        for (String bad : List.of("\"arnOf\":{\"A[].Name\":\"thing\"}")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats,
                    "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"}," + bad + "}")), bad);
        }
        // A field of a structure fills a variable, as one value.
        Member field = new Member("A", false, new Member("Name", false));
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", field), Map.of(), Map.of(),
                Map.of(), null, Map.of(), false, null)),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A.Name\"}}"))
                        .operations().get("a:Op"));
        assertEquals("A.Name", field.path());
        // A variable fixed to the one value its handler uses, or to the empty value AWS writes for one a request
        // leaves out (a CodeArtifact package's namespace), and one fixed that is no variable, that a member fills, or
        // to no text.
        String owned = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${Owner}/${ThingName}\"}}";
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", new Member("Name", false)), Map.of(),
                Map.of(), Map.of(), null, Map.of("Owner", "Custom"), false, null)),
                parseUnchecked(document(owned, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},"
                        + "\"fixed\":{\"Owner\":\"Custom\"}}")).operations().get("a:Op"));
        assertEquals(Map.of("Owner", ""), parseUnchecked(document(owned, "{\"type\":\"thing\",\"fill\":"
                + "{\"ThingName\":\"Name\"},\"fixed\":{\"Owner\":\"\"}}")).operations().get("a:Op").getFirst().fixed());
        for (String bad : List.of("{\"Other\":\"Custom\"}", "{\"ThingName\":\"Custom\"}", "{\"Owner\":1}")) {
            assertThrows(IllegalStateException.class, () -> parse(document(owned,
                    "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},\"fixed\":" + bad + "}")), bad);
        }
        // The resource a create makes, beside others it names, marked made, and a mark that is not true.
        assertTrue(parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},"
                + "\"made\":true}")).operations().get("a:Op").getFirst().made());
        assertTrue(parseUnchecked(document(formats, "{\"types\":[\"thing\"],\"arn\":\"ThingArn\",\"made\":true}"))
                .operations().get("a:Op").getFirst().made());
        for (String bad : List.of("false", "\"true\"", "1")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats,
                    "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},\"made\":" + bad + "}")), bad);
        }
        assertEquals(List.of(new Resource(List.of("thing"), new Member("A", true, new Member("ThingArns", true)), Map.of(),
                Map.of(), Map.of(), Map.of(), null, Map.of(), false, null)), parseUnchecked(document(formats, "{\"types\":[\"thing\"],\"arn\":\"A[].ThingArns[]\"}"))
                .operations().get("a:Op"));
        // A key no resource of its kind has, as one the table no longer writes, fails rather than being ignored.
        for (String bad : List.of("{\"types\":[\"thing\"],\"arn\":\"ThingArn\",\"before\":\"#\"}",
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Id\"},\"before\":\":\"}",
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},\"absent\":{\"Name\":\"default\"}}",
                "{\"types\":[\"thing\"],\"arn\":\"ThingArn\",\"when\":{\"Type\":[\"a\"]}}")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats, bad)), bad);
        }
        // An account from a list, or for a type whose format has no account.
        assertThrows(IllegalStateException.class, () -> parse(document(formats,
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},\"account\":\"Ids[]\"}")));
        assertThrows(IllegalStateException.class, () -> parse(document(
                "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:::thing/${ThingName}\"}}",
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},\"account\":\"registryId\"}")));
        // A type checked without a qualifier that has no format, or not given as a list.
        assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]}," + formats
                + ",\"unqualified\":{\"a\":[\"other\"]},\"operations\":{\"a:Op\":{\"resources\":[]}}}"));
        assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]}," + formats
                + ",\"unqualified\":{\"a\":\"thing\"},\"operations\":{\"a:Op\":{\"resources\":[]}}}"));
        // A type given a minted id that has no format, whose format does not end in its one variable, or not a list.
        String parts = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\","
                + "\"part\":\"arn:${Partition}:a:${Region}:${Account}:part/${ThingName}/${PartId}\"}}";
        for (String bad : List.of("{\"a\":[\"other\"]}", "{\"a\":[\"part\"]}", "{\"a\":\"thing\"}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]}," + parts
                    + ",\"mintedIds\":" + bad + ",\"operations\":{\"a:Op\":{\"resources\":[]}}}"), bad);
        }
        assertTrue(parseUnchecked("{\"namespaces\":{\"a\":[]}," + parts + ",\"mintedIds\":{\"a\":[\"thing\"]},"
                + "\"operations\":{\"a:Op\":{\"resources\":[]}}}").formats().get("a").get("thing").minted());
        // A member read as an ARN of a type with no format or of more than one variable.
        for (String bad : List.of("\"arnOf\":{\"Bus\":\"other\"}", "\"arnOf\":{\"Bus\":\"part\"}",
                "\"unless\":{\"Bus\":[]}")) {
            assertThrows(IllegalStateException.class, () -> parse(document("\"arnFormats\":{\"a\":{"
                    + "\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\","
                    + "\"part\":\"arn:${Partition}:a:${Region}:${Account}:part/${ThingName}/${PartId}\"}}",
                    "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"}," + bad + "}")), bad);
        }
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", new Member("Name", false)),
                Map.of(), Map.of("Bus", List.of("default")), Map.of("Bus", "thing"), null, Map.of(), false, null)),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"},"
                        + "\"unless\":{\"Bus\":[\"default\"]},\"arnOf\":{\"Bus\":\"thing\"}}"))
                        .operations().get("a:Op"));
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", new Member("Names", true)), Map.of(),
                        Map.of(), Map.of(), new Member("registryId", false), Map.of(), false, null)),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Names[]\"},"
                        + "\"account\":\"registryId\"}")).operations().get("a:Op"));
    }

    @Test
    void aDefaultTheResourceACreateMakesAndAMapsFieldsAreReadAsWritten() {
        String formats = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\"}}";
        // The one its service acts on for a request leaving out the member that would name it, read no other way.
        String absent = "\"when\":{\"ThingArn\":[null]}";
        assertTrue(parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{}," + absent + ",\"default\":true}"))
                .operations().get("a:Op").getFirst().byDefault());
        for (String bad : List.of("\"fill\":{}," + absent + ",\"default\":false",
                "\"fill\":{\"ThingName\":\"Name\"}," + absent + ",\"default\":true", "\"fill\":{},\"default\":true",
                "\"fill\":{}," + absent + ",\"default\":true,\"account\":\"registryId\"")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats, "{\"type\":\"thing\"," + bad + "}")),
                    bad);
        }
        // Each of its type its service uses for the request (a launch's security group, the VPC's default where it
        // names none), read no other way.
        assertTrue(parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{},\"used\":true}"))
                .operations().get("a:Op").getFirst().used());
        assertFalse(parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{}}"))
                .operations().get("a:Op").getFirst().used());
        for (String bad : List.of("\"fill\":{},\"used\":false", "\"fill\":{\"ThingName\":\"Name\"},\"used\":true",
                "\"fill\":{},\"used\":true,\"made\":true", "\"fill\":{},\"used\":true," + absent)) {
            assertThrows(IllegalStateException.class,
                    () -> parse(document(formats, "{\"type\":\"thing\"," + bad + "}")), bad);
        }
        // The resource a create acting on no type makes, of its variables alone; and none for a create acting on one.
        String makes = "\"makes\":[{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Name\"}}]";
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", new Member("Name", false)), Map.of(),
                Map.of(), Map.of(), null, Map.of(), false, null)),
                parseUnchecked("{\"namespaces\":{\"a\":[]}," + formats + ",\"operations\":{\"a:Op\":{\"types\":[],"
                        + "\"resources\":[]," + makes + "}}}").makes().get("a:Op"));
        // So does a create acting on other types alone (Glue's CreateConnection, on its connection type).
        String kinds = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:${Region}:${Account}:thing/${ThingName}\","
                + "\"kind\":\"arn:${Partition}:a:${Region}:${Account}:kind/${KindName}\"}}";
        assertEquals(List.of("thing"), parseUnchecked("{\"namespaces\":{\"a\":[]}," + kinds
                + ",\"operations\":{\"a:Op\":{\"types\":[\"kind\"],\"resources\":[]," + makes + "}}}")
                .makes().get("a:Op").getFirst().types());
        for (String bad : List.of("\"types\":[\"thing\"],\"resources\":[]," + makes, "\"types\":[],\"resources\":[],"
                + "\"makes\":[{\"type\":\"thing\",\"fill\":{},\"made\":true}]", "\"types\":[],\"resources\":[],"
                + "\"makes\":[{\"types\":[\"thing\"],\"arn\":\"ThingArn\"}]")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]}," + formats
                    + ",\"operations\":{\"a:Op\":{" + bad + "}}}"), bad);
        }
        // A field of each of a map's structure values fills a variable, one value for each.
        Member each = new Member("A", false, new Member("Name", false), true);
        assertEquals(List.of(new Resource(List.of("thing"), null, Map.of("ThingName", each), Map.of(), Map.of(), Map.of(),
                null, Map.of(), false, null)),
                parseUnchecked(document(formats, "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A{}.Name\"}}"))
                        .operations().get("a:Op"));
        assertEquals("A{}.Name", each.path());
        assertThrows(IllegalStateException.class, () -> parse(document(formats,
                "{\"type\":\"thing\",\"fill\":{\"ThingName\":\"A{}{}.Name\"}}")));
    }

    /**
     * A member filling the one variable of another type's format names that type's default for a request leaving it
     * out ({@code defaults}: an ECS service on the default cluster), and a type its service finds may be found by each
     * value of one list member; a default for a member filling no such variable, or none, and a list beside another
     * member to find by, fail to load.
     */
    @Test
    void aDefaultAMemberNamesWhenLeftOutAndAFindByOneListAreReadAsWritten() {
        String formats = "\"arnFormats\":{\"a\":{"
                + "\"cluster\":\"arn:${Partition}:a:${Region}:${Account}:cluster/${ClusterName}\","
                + "\"service\":\"arn:${Partition}:a:${Region}:${Account}:service/${ClusterName}/${ServiceName}\"}}";
        String fill = "\"fill\":{\"ClusterName\":\"cluster\",\"ServiceName\":\"services[]\"}";
        assertEquals(Map.of("cluster", "cluster"), parseUnchecked(document(formats, "{\"type\":\"service\"," + fill
                + ",\"defaults\":{\"cluster\":\"cluster\"}}")).operations().get("a:Op").getFirst().defaults());
        assertEquals(Map.of(), parseUnchecked(document(formats, "{\"type\":\"service\"," + fill + "}"))
                .operations().get("a:Op").getFirst().defaults());
        for (String bad : List.of("{\"services[]\":\"cluster\"}", "{\"other\":\"cluster\"}", "{\"cluster\":\"service\"}",
                "{\"cluster\":\"none\"}", "{}")) {
            assertThrows(IllegalStateException.class, () -> parse(document(formats, "{\"type\":\"service\"," + fill
                    + ",\"defaults\":" + bad + "}")), bad);
        }
        assertEquals(List.of(new Member("names", true)), parseUnchecked(document(formats,
                "{\"type\":\"service\",\"fill\":{},\"find\":[\"names[]\"]}")).operations().get("a:Op").getFirst().find());
        assertThrows(IllegalStateException.class, () -> parse(document(formats,
                "{\"type\":\"service\",\"fill\":{},\"find\":[\"names[]\",\"cluster\"]}")));
    }

    /**
     * Each resource alone, from a request naming it and nothing else, gives exactly its ARN, in the account its
     * account member names when it has one, with those sharing its explicit member selector, those the operation
     * always names, such as a create's new resource (Cloud Map's {@code CreateService}), those filled from the ARN
     * it is read from (a permission set made in an instance), and those a member it shares fills, their other
     * variables open (Redshift's {@code DeleteClusterSnapshot} names {@code cluster:<id>} by the
     * {@code SnapshotClusterIdentifier} that also fills {@code snapshot:<id>/<name>}); one named through another
     * resource of its service's own, the ARN its service gives for that, and so is one its service acts on for a
     * request naming none of its type (a default view), and one of a type its service uses for the request
     * (RunInstances' security group). One taking one of several values gives an ARN for each. A member the table
     * locates in a REST request's path, query or headers is given there, and a body or a form giving it another value
     * names nothing.
     */
    @TestFactory
    Stream<DynamicTest> everyResourceOfTheTableIsReadFromAJsonBodyAndAForm() {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        // An unread operation names what it acts on in a body the reader does not read, so it reads none of it.
        return table.operations().entrySet().stream().filter(operation -> !table.unread().contains(operation.getKey()))
                .flatMap(operation -> operation.getValue().stream()
                .map(resource -> DynamicTest.dynamicTest(operation.getKey() + " " + resource, () -> {
                    String namespace = operation.getKey().substring(0, operation.getKey().indexOf(':'));
                    String name = operation.getKey().substring(namespace.length() + 1);
                    String type = exampleType(resource, operation.getValue());
                    ArnFormat format = table.formats().get(namespace).get(type);
                    String arn = example(format.format());
                    String account = resource.account() != null ? "111122223333" : "000000000000";
                    // A member giving an id of one of several types names the one whose prefix the id begins with.
                    String id = resource.prefixes().getOrDefault(type, "") + "x";
                    String expected = !resource.prefixes().isEmpty()
                            ? example(format.format().replaceAll("\\$\\{(?!Partition}|Region}|Account})\\w+}", id))
                            : resource.arn() != null || resource.through() != null || resource.byDefault()
                            || resource.used() || resource.signer() ? arn
                            : expected(format.format(), resource, account) + (format.minted() ? "/*"
                                    : format.mintedSuffix() != null && resource.fill().size() == 1
                                    ? format.mintedSuffix() : "");
                    ObjectNode body = MAPPER.createObjectNode();
                    StringBuilder form = new StringBuilder("Action=" + name);
                    Map<Member, String> values = resource.arn() != null ? Map.of(resource.arn(), arn)
                            : resource.through() != null ? Map.of(resource.through(), id)
                            : Stream.of(resource.fill().values().stream(), resource.find().stream(),
                                    Stream.ofNullable(resource.renames())).flatMap(members -> members).distinct()
                                    .collect(Collectors.toMap(m -> m, m -> "x"));
                    Map<Member, String> given = new LinkedHashMap<>(values);
                    if (resource.account() != null) {
                        given.put(resource.account(), account);
                    }
                    resource.when().forEach((member, allowed) -> {
                        if (!allowed.getFirst().isEmpty()) {
                            given.put(new Member(member, false), allowed.getFirst());
                        }
                    });
                    // A member the table locates in a REST request's path, query or headers goes there, where the
                    // reader takes it from, and the body and the form give it another value, which names nothing.
                    // REST map selectors have no Query form encoding, so they are checked only as JSON.
                    Map<String, String> located = table.located().getOrDefault(operation.getKey(), Map.of());
                    Map<String, String> labels = new LinkedHashMap<>();
                    MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
                    Map<String, String> headers = new LinkedHashMap<>();
                    given.forEach((member, value) -> {
                        String where = member.field() == null && !member.list() ? located.get(member.name()) : null;
                        if (where != null && where.startsWith("{")) {
                            labels.put(where.substring(1, where.length() - 1), value);
                        } else if (where != null && where.startsWith("^")) {
                            headers.put(where.substring(1), value);
                        } else if (where != null) {
                            query.add(where.substring(1), value);
                        }
                        String sent = where == null ? value : "other";
                        put(body, member, sent);
                        String ec2Wire = table.ec2Query().getOrDefault(operation.getKey(), Map.of()).get(member);
                        String parameter = ec2Wire == null ? parameter(member) : ec2Parameter(member, ec2Wire);
                        form.append('&').append(parameter).append('=').append(encoded(sent));
                    });
                    // A resource the service uses is one its dry run tells of, for an operation it serves so.
                    Object used = resource.used() ? usedRecord(operation.getKey(), namespace, type) : null;
                    List<String> named = operation.getValue().stream()
                            .filter(other -> other != resource || !resource.used() || used != null)
                            .filter(other -> (other == resource || named(other) && !other.signer()
                                    || signedFor(other, given) || sharesAMember(other, given)
                                    || selectedAlone(other, given)
                                    || fillsFromTheArn(other, resource, type)
                                    || !other.find().isEmpty() && other.find().equals(resource.find())
                                    && other.when().equals(resource.when()) && other.unless().equals(resource.unless()))
                                    && (other.endpoint() == null || resource.endpoint() == null
                                    || other.endpoint().equals(resource.endpoint()))
                                    // The request is routed at the resource's route, or at none.
                                    && (other.route() == null || other.route().equals(resource.route()))
                                    && !readAsAnother(other, resource, type))
                            .flatMap(other -> other == resource && !resource.oneOf().isEmpty()
                                    ? oneOfEach(format.format(), resource, account)
                                    : other == resource
                                    ? withTheCallersToo(inTheRequestsRegionToo(expected, resource), resource).stream()
                                    : other.signer() ? Stream.of(arn)
                                    : withTheCallersToo(List.of(ownArnGiven(table.formats().get(namespace)
                                    .get(other.types().getFirst()), other, given).orElseGet(() -> expected(table
                                    .formats().get(namespace).get(other.types().getFirst()).format(), other,
                                    accountGiven(other, given), given.keySet()))), other).stream())
                            .distinct().toList();
                    StoredResourceArns stored = runningOn(namespace, arn, resource.byDefault(), used);
                    // A request whose members its path, query or headers carry is a REST one.
                    WireProtocol protocol = located.isEmpty() ? WireProtocol.AWS_JSON_1_1 : WireProtocol.REST;
                    ContainerRequestContext sentJson = routedAt(sentWith(servedBy(json(body.toString()),
                            resource.endpoint(), protocol), query, headers), resource.route());
                    assertEquals(beside(named, operation.getKey(), resource, table, namespace, true),
                            RequestResources.of(operation.getKey(), sentJson, "aws", "us-east-1", "000000000000",
                                    stored, labels), body + " " + labels + " " + query + " " + headers);
                    if (given.keySet().stream().noneMatch(Member::map)) {
                        ContainerRequestContext sentForm = routedAt(sentWith(servedBy(form(form.toString()),
                                resource.endpoint(), protocol), query, headers), resource.route());
                        assertEquals(beside(named, operation.getKey(), resource, table, namespace, false),
                                RequestResources.of(operation.getKey(), sentForm, "aws", "us-east-1", "000000000000",
                                        stored, labels), form + " " + labels + " " + query + " " + headers);
                    }
                })));
    }

    /**
     * Each resource a create whose action acts on no type, or on other types alone, makes, from a request naming it,
     * is where its tags go, and a create acting on no type names nothing itself, unless {@code MEASURED} gives it the
     * resource AWS checks (EKS's {@code CreateCluster}).
     */
    @TestFactory
    Stream<DynamicTest> everyResourceACreateMakesIsWhereItsTagsGo() {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return table.makes().entrySet().stream().map(operation -> DynamicTest.dynamicTest(operation.getKey(), () -> {
            String namespace = operation.getKey().substring(0, operation.getKey().indexOf(':'));
            Resource made = operation.getValue().getFirst();
            ObjectNode body = MAPPER.createObjectNode();
            Map<String, String> labels = new LinkedHashMap<>();
            MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
            Map<String, String> headers = new LinkedHashMap<>();
            Map<String, String> located = table.located().getOrDefault(operation.getKey(), Map.of());
            // A member the table locates in a REST request's path, query or headers goes there (CodeArtifact's
            // CreateDomain names its domain in ?domain), where the reader takes it from.
            made.fill().values().forEach(member -> {
                String where = located.get(member.name());
                if (where != null && where.startsWith("{")) {
                    labels.put(where.substring(1, where.length() - 1), "x");
                } else if (where != null && where.startsWith("^")) {
                    headers.put(where.substring(1), "x");
                } else if (where != null) {
                    query.add(where.substring(1), "x");
                } else {
                    put(body, member, "x");
                }
            });
            String expected = expected(table.formats().get(namespace).get(made.types().getFirst()).format(), made,
                    "000000000000");
            assertEquals(List.of(expected), RequestResources.created(operation.getKey(), null,
                    sentWith(json(body.toString()), query, headers), "aws", "us-east-1", "000000000000", labels),
                    body + " " + labels + " " + query + " " + headers);
            if (table.types().getOrDefault(operation.getKey(), List.of()).isEmpty()
                    && table.operations().getOrDefault(operation.getKey(), List.of()).isEmpty()) {
                assertEquals(List.of(), RequestResources.of(operation.getKey(),
                        sentWith(json(body.toString()), query, headers), "aws", "us-east-1", "000000000000", null,
                        labels));
            }
        }));
    }

    /** Each resource a create makes under a parent, from a request naming the parent's ARN, is the parent's own. */
    @TestFactory
    Stream<DynamicTest> everyResourceACreateMakesIsNamedFromItsParentsArn() {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        return table.creates().entrySet().stream().flatMap(operation -> operation.getValue().stream()
                .map(created -> DynamicTest.dynamicTest(operation.getKey() + " " + created.type(), () -> {
                    String namespace = operation.getKey().substring(0, operation.getKey().indexOf(':'));
                    String name = operation.getKey().substring(namespace.length() + 1);
                    String parent = example(table.formats().get(namespace).get(created.parent()).format());
                    String child = example(table.formats().get(namespace).get(created.type()).format());
                    String expected = child.substring(0, child.length() - 1) + "*";
                    // A REST request carrying the parent's ARN in its path names it there alone (S3 Tables'
                    // CreateTable, under /tables/{tableBucketARN}/...), as its handler reads it.
                    String where = table.located().getOrDefault(operation.getKey(), Map.of()).get(created.arn().name());
                    if (where != null && where.startsWith("{")) {
                        assertTrue(RequestResources.created(operation.getKey(), null, json("{}"), "aws", "us-east-1",
                                "000000000000", Map.of(where.substring(1, where.length() - 1), parent))
                                .contains(expected), where + " " + parent);
                        return;
                    }
                    ObjectNode body = MAPPER.createObjectNode();
                    if (created.arn().list()) {
                        body.putArray(created.arn().name()).add(parent);
                    } else {
                        body.put(created.arn().name(), parent);
                    }
                    String form = "Action=" + name + "&" + created.arn().name() + (created.arn().list() ? ".member.1=" : "=")
                            + encoded(parent);
                    assertTrue(RequestResources.created(operation.getKey(), json(body.toString()), "aws",
                            "us-east-1", "000000000000").contains(expected), body.toString());
                    assertTrue(RequestResources.created(operation.getKey(), form(form), "aws", "us-east-1",
                            "000000000000").contains(expected), form);
                })));
    }

    /**
     * The ARNs a resource in another account names, by its account member or by an ARN of a format giving its account
     * as written (Backup's recovery point, {@code *}), each followed by the caller's resource of that name, which the
     * reader names too, as it names an ARN of another account, the test's services acting on none of them in that
     * account; one AWS owns, in the account {@code aws}, is checked in that account alone. A documented owner
     * account marked {@code accountOnly} names only that account's resource.
     */
    private static List<String> withTheCallersToo(List<String> arns, Resource resource) {
        if (resource.accountOnly() || resource.account() == null && resource.arn() == null
                || !resource.find().isEmpty()) {
            return arns;
        }
        // Each ARN as named first, then each of them in the caller's account, as the reader gives them.
        List<String> named = new ArrayList<>(arns);
        for (String arn : arns) {
            if (AwsArnUtils.isArn(arn)) {
                AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
                if (!parsed.accountId().isEmpty() && !"000000000000".equals(parsed.accountId())
                        && !"aws".equals(parsed.accountId())) {
                    named.add(new AwsArnUtils.Arn(parsed.partition(), parsed.service(), parsed.region(),
                            "000000000000", parsed.resource()).toString());
                }
            }
        }
        return named;
    }

    /**
     * The account another resource the request names is in: the one its account member is given (CodeArtifact's
     * {@code domainOwner}, the account of both the package and the repository a copy names), else the caller's.
     */
    private static String accountGiven(Resource resource, Map<Member, String> given) {
        return resource.account() != null && given.containsKey(resource.account()) ? given.get(resource.account())
                : "000000000000";
    }

    /**
     * The type's own ARN a request gives the one member a resource is filled from, which names that resource as it is,
     * every variable of it given (AppConfig's {@code ExtensionIdentifier}, an extension's id or its ARN of two
     * variables); empty for another value, or a resource filled from several members.
     */
    private static Optional<String> ownArnGiven(ArnFormat format, Resource resource, Map<Member, String> given) {
        return resource.fill().size() != 1 ? Optional.empty()
                : Optional.ofNullable(given.get(resource.fill().values().iterator().next()))
                        .filter(value -> format.pattern().matcher(value).matches());
    }

    /**
     * Whether a resource fills its variables from the ARN the other's member holds, as that ARN's type's variable alone
     * (a permission set made in the instance an {@code InstanceArn} names), so a request naming the other by an ARN of
     * the type the test gives names it too.
     */
    private static boolean fillsFromTheArn(Resource resource, Resource other, String type) {
        return other.arn() != null && !resource.fill().isEmpty()
                && resource.fill().values().stream().allMatch(other.arn()::equals)
                && type.equals(resource.arnOf().get(other.arn().path()));
    }

    /**
     * Whether a resource its variables are filled for reads them from the member the other is read from as an ARN of
     * the type the test gives, a type other than its own and not one whose ARN it fills its variables from
     * ({@code arnOf}): that ARN names the other's resource alone (RestoreDBClusterFromSnapshot's
     * {@code SnapshotIdentifier} given a DB snapshot's ARN names no DB cluster snapshot).
     */
    private static boolean readAsAnother(Resource resource, Resource other, String type) {
        return other.arn() != null && resource.arn() == null && resource.find().isEmpty() && resource.path() == null
                && resource.through() == null && resource.statement() == null && !resource.signer()
                && !resource.used() && !resource.byDefault() && resource.fill().containsValue(other.arn())
                && !resource.types().getFirst().equals(type) && !type.equals(resource.arnOf().get(other.arn().path()));
    }

    /**
     * The type of the ARN the test gives a resource's member: for an ARN member that also fills a resource of one of
     * the types it is read as, that resource's type, as the member holds one of those (OAM's {@code CreateLink} reads
     * its {@code SinkIdentifier} as a link or a sink and fills the sink from it); else its first type.
     */
    private static String exampleType(Resource resource, List<Resource> resources) {
        return resource.arn() == null ? resource.types().getFirst() : resources.stream()
                .filter(other -> other.arn() == null && other.fill().containsValue(resource.arn())
                        && !other.arnOf().containsKey(resource.arn().path())
                        && resource.types().contains(other.types().getFirst()))
                .map(other -> other.types().getFirst()).findFirst().orElse(resource.types().getFirst());
    }

    /**
     * Whether a request giving these members names the user who signs it: the resource is that user, and every member
     * it is named {@code when} is absent from them, as each value list holds absent as {@code ""}.
     */
    private static boolean signedFor(Resource resource, Map<Member, String> given) {
        return resource.signer() && selected(resource, given);
    }

    /**
     * Whether a request giving these members names a resource no member fills, finds or holds the ARN of, which only
     * its {@code when} and {@code unless} select: Bedrock's default project, for a {@code Converse} with no
     * {@code projectIdentifier}. A resource its service gives as its default, or as one it uses for the request, is
     * named only where the test's service gives one.
     */
    private static boolean selectedAlone(Resource resource, Map<Member, String> given) {
        return !named(resource) && resource.arn() == null && resource.fill().isEmpty() && resource.find().isEmpty()
                && resource.through() == null && !resource.signer() && !resource.byDefault() && !resource.used()
                && resource.whenDefault().isEmpty() && resource.unlessDefault().isEmpty() && selected(resource, given);
    }

    /**
     * Whether no {@code when} or {@code unless} the request's values fail leaves the resource out: each member given
     * holds its value, any other is absent, which a value list holds as {@code ""}.
     */
    private static boolean selected(Resource resource, Map<Member, String> given) {
        Map<String, String> values = valuesByName(given);
        return resource.when().entrySet().stream()
                .allMatch(when -> when.getValue().contains(values.getOrDefault(when.getKey(), "")))
                && resource.unless().entrySet().stream()
                .noneMatch(unless -> unless.getValue().contains(values.getOrDefault(unless.getKey(), "")));
    }

    private static Map<String, String> valuesByName(Map<Member, String> given) {
        return given.entrySet().stream()
                .collect(Collectors.toMap(entry -> entry.getKey().name(), Map.Entry::getValue, (a, b) -> a));
    }

    /** Whether every request of its operation names the resource: no member names it and no member's value selects it. */
    private static boolean named(Resource resource) {
        return resource.arn() == null && resource.fill().isEmpty() && resource.find().isEmpty()
                && resource.through() == null && resource.when().isEmpty() && resource.unless().isEmpty()
                && !resource.used();
    }

    /**
     * A namespace's stored ARNs that find nothing, and give {@code arn} for whatever a request names a resource
     * through, as the user whose key signs a request and, when {@code defaults}, as the resource of any type the
     * service acts on for a request naming none.
     */
    private static StoredResourceArns runningOn(String namespace, String arn, boolean defaults) {
        return runningOn(namespace, arn, defaults, null);
    }

    /**
     * {@code named}, followed by the resource a condition key the member a {@code through} resource reads carries names
     * by its value {@code x}, as the table's key resources give it for an API of the resource's, from a request
     * encoded as that API's are, a JSON body ({@code json}) for a JSON one and a form for a Query one: an SES v2 send's
     * {@code FromEmailAddress} carries {@code ses:FromAddress}, whose identity the key resources' tests cover. Built
     * from the table alone, so a resource the reader adds beside them fails the test.
     */
    private static List<String> beside(List<String> named, String operation, Resource resource,
                                       RequestResourceMembers.Table table, String namespace, boolean json) {
        if (resource.through() == null) {
            return named;
        }
        Stream<String> keyed = table.keyResources().getOrDefault(operation, List.of()).stream()
                .filter(read -> RequestConditionKeys.members(operation, read.key())
                        .contains(resource.through().path()))
                .filter(read -> read.apis().stream().anyMatch(api -> resource.apis().contains(api)
                        && json == (api.startsWith("json/") || api.startsWith("rest-json/"))))
                .map(read -> example(table.formats().get(namespace).get(read.type()).format()));
        return Stream.concat(named.stream(), keyed).distinct().toList();
    }

    /**
     * A record of the namespace's {@code type} holding the id {@code x}, which the format of an example ARN
     * ({@link #example}) names it by, as its service's model holds one: of the class named as the type's botocore
     * shape, the id in the member the table gives ({@code recordShapes}); null for an operation no dry run serves
     * ({@code dryRuns}), whose service is never asked what it uses.
     */
    private static Object usedRecord(String operation, String namespace, String type)
            throws ReflectiveOperationException {
        RequestResourceMembers.Table table = RequestResourceMembers.table();
        RequestResourceMembers.RecordShape shape = table.recordShapes().getOrDefault(namespace, Map.of()).get(type);
        if (!table.dryRuns().contains(operation)) {
            return null;
        }
        assertNotNull(shape, operation + " uses " + type + ", of no record shape");
        Class<?> model = Class.forName("io.floci.aws.services." + namespace + ".model." + shape.shape());
        Object record = model.getDeclaredConstructor().newInstance();
        model.getMethod("set" + shape.id(), String.class).invoke(record, "x");
        return record;
    }

    /**
     * As {@link #runningOn(String, String, boolean)}, its dry run of a request telling of {@code used}, a record the
     * service holds, as one the request uses, none for null.
     */
    private static StoredResourceArns runningOn(String namespace, String arn, boolean defaults, Object used) {
        return new StoredResourceArns() {
            @Override
            public PlannedResources.Plan planned(String operation, Map<String, String> request, String region) {
                return new PlannedResources.Plan(List.of(), used == null ? List.of() : List.of(used), List.of());
            }

            @Override
            public Optional<String> signedBy(String accessKeyId) {
                return Optional.of(arn);
            }

            @Override
            public Optional<String> findDefault(String type, String region) {
                return defaults ? Optional.of(arn) : Optional.empty();
            }

            @Override
            public String namespace() {
                return namespace;
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return Optional.empty();
            }

            @Override
            public List<String> through(String member, String value, String region) {
                return List.of(arn);
            }

            @Override
            public Optional<String> described(String member, String value, String described, JsonNode request,
                                              String region) {
                return Optional.of(arn);
            }
        };
    }

    /**
     * Whether a request giving these members names the resource too: it fills a variable from one of them, not from
     * the ARN one holds ({@link #fillsFromTheArn} decides those), and no {@code when} or {@code unless} the request's
     * values fail leaves it out (each member given is {@code x}, any other absent, which a value list holds as
     * {@code ""}).
     */
    private static boolean sharesAMember(Resource resource, Map<Member, String> given) {
        // A resource its service finds by several members is found only from a request giving every one of them.
        if (!resource.find().isEmpty() && !given.keySet().containsAll(resource.find())) {
            return false;
        }
        if (resource.arn() != null || Stream.concat(resource.fill().values().stream(), resource.find().stream())
                .noneMatch(member -> given.containsKey(member) && (!resource.arnOf().containsKey(member.path())
                        || !AwsArnUtils.isArn(given.get(member))))) {
            return false;
        }
        Map<String, String> values = valuesByName(given);
        // Of a pair whose formats differ by one variable, the one without it applies when its member is absent (the
        // test's services give no default), the other when the request gives it.
        if (resource.whenDefault().keySet().stream().anyMatch(values::containsKey)
                || resource.unlessDefault().keySet().stream().anyMatch(member -> !values.containsKey(member))) {
            return false;
        }
        return selected(resource, given);
    }

    /**
     * The value at the member's path in a body: in its list's first element, and in its field's structure, which the
     * other fields the request gives of it share ({@code AlternateIdentifier.ExternalId}'s {@code Issuer} and
     * {@code Id}).
     */
    private static void put(ObjectNode body, Member member, String value) {
        if (member.field() == null) {
            if (member.map()) {
                body.putObject(member.name()).putObject(value);
            } else if (member.list()) {
                body.putArray(member.name()).add(value);
            } else {
                body.put(member.name(), value);
            }
        } else if (member.map()) {
            put(body.putObject(member.name()).putObject("table"), member.field(), value);
        } else if (member.list()) {
            put(body.get(member.name()) instanceof ArrayNode list && list.get(0) instanceof ObjectNode first ? first
                    : body.putArray(member.name()).addObject(), member.field(), value);
        } else {
            put(body.get(member.name()) instanceof ObjectNode shared ? shared : body.putObject(member.name()),
                    member.field(), value);
        }
    }

    /** The form parameter of the member's path, its lists' first elements. */
    private static String parameter(Member member) {
        String name = member.name() + (member.list() ? ".member.1" : "");
        return member.field() == null ? name : name + "." + parameter(member.field());
    }

    /**
     * The parameter an EC2 Query request sends a member's first value under: each step under its wire name, a list's
     * first element as {@code Name.1}, so RunInstances' {@code NetworkInterfaces[].Groups[]} as
     * {@code NetworkInterface.1.SecurityGroupId.1}.
     */
    private static String ec2Parameter(Member member, String wire) {
        StringBuilder parameter = new StringBuilder();
        Member step = member;
        for (String name : wire.split("\\.")) {
            parameter.append(parameter.isEmpty() ? "" : ".").append(name).append(step.list() ? ".1" : "");
            step = step.field();
        }
        return parameter.toString();
    }

    /** An ARN of the format in the test's partition, Region and account, each other variable {@code x}. */
    private static String example(String format) {
        return format.replace("${Partition}", "aws").replace("${Region}", "us-east-1")
                .replace("${Account}", "000000000000").replaceAll("\\$\\{\\w+}", "x");
    }

    /** What is expected of the format with each value the resource's {@code oneOf} variable takes, in its order. */
    private static Stream<String> oneOfEach(String format, Resource resource, String account) {
        return resource.oneOf().entrySet().stream().flatMap(variable -> variable.getValue().stream()
                .map(value -> expected(format.replace("${" + variable.getKey() + "}", value), resource, account)));
    }

    /** The format in the account with each variable the resource fills {@code x}, and each other open. */
    private static String expected(String format, Resource resource, String account) {
        return expected(format, resource, account, resource.fill().values());
    }

    /** The format in the account with each variable the resource fills from one of {@code given} {@code x}. */
    private static String expected(String format, Resource resource, String account, Collection<Member> given) {
        String arn = format.replace("${Partition}", "aws").replace("${Region}", "us-east-1")
                .replace("${Account}", account);
        for (Map.Entry<String, Member> variable : resource.fill().entrySet()) {
            if (given.contains(variable.getValue())) {
                arn = arn.replace("${" + variable.getKey() + "}", "x");
            }
        }
        for (Map.Entry<String, String> variable : resource.fixed().entrySet()) {
            arn = arn.replace("${" + variable.getKey() + "}", variable.getValue());
        }
        return arn.replaceAll("\\$\\{\\w+}", "*");
    }

    private static ArnFormat format(String format) {
        return new ArnFormat(format, RequestResourceMembers.pattern(format), false);
    }

    /**
     * A member the clients of an operation locate apart is read for the client whose route a request matched, and an
     * operation naming what it acts on in a body the reader does not read is recorded unread; a malformed entry of
     * either is refused.
     */
    @Test
    void membersLocatedApartAreReadForTheRequestsClientAndUnreadOperationsAreRecorded() throws Exception {
        String formats = "\"arnFormats\":{\"a\":{\"thing\":\"arn:${Partition}:a:::${ThingName}\"}}";
        String operation = "{\"resources\":[{\"type\":\"thing\",\"fill\":{\"ThingName\":\"Bucket\"}}],"
                + "\"located\":{\"Marker\":\"?marker\"},"
                + "\"locatedApart\":{\"one\":{\"Bucket\":\"{Bucket}\"},\"two\":{\"Bucket\":\"{name}\"},"
                + "\"two@2014-11-11\":{\"Bucket\":\"?bucket\"}},"
                + "\"unread\":[\"Delete.Objects[].Key\"]}";
        RequestResourceMembers.Table table = parse("{\"namespaces\":{\"a\":[]}," + formats
                + ",\"operations\":{\"a:Op\":" + operation + "}}");
        assertEquals(Map.of("one", Map.of("Bucket", "{Bucket}"), "two", Map.of("Bucket", "{name}"),
                "two@2014-11-11", Map.of("Bucket", "?bucket")), table.locatedApart().get("a:Op"));
        assertEquals(Set.of("a:Op"), table.unread());
        // An unread operation is one the table does not read: RequestResources.of names nothing from it.
        assertFalse(RequestResources.readable(table, "a:Op"));
        RequestResourceMembers.Table read = parse("{\"namespaces\":{\"a\":[]}," + formats
                + ",\"operations\":{\"a:Op\":{\"resources\":[]}}}");
        assertTrue(RequestResources.readable(read, "a:Op"));
        assertFalse(RequestResources.readable(read, "a:Other"));
        assertEquals(Map.of("Marker", "?marker", "Bucket", "{Bucket}"),
                RequestResources.locatedMembers(table, "a:Op", "one", Map.of()));
        assertEquals(Map.of("Marker", "?marker", "Bucket", "{name}"),
                RequestResources.locatedMembers(table, "a:Op", "two", Map.of()));
        // A request on a route of an older API version of a client reads what that version locates apart.
        assertEquals(Map.of("Marker", "?marker", "Bucket", "?bucket"),
                RequestResources.locatedMembers(table, "a:Op", "two@2014-11-11", Map.of()));
        // A request no route of the operation matched, or one of a client locating nothing apart, reads only what every
        // client locates alike.
        assertEquals(Map.of("Marker", "?marker"), RequestResources.locatedMembers(table, "a:Op", null, Map.of()));
        assertEquals(Map.of("Marker", "?marker"), RequestResources.locatedMembers(table, "a:Op", "three", Map.of()));
        // A generated alternative route still says where its members are.
        assertEquals(Map.of("Bucket", "{name}"),
                RequestResources.locatedMembers(table, "a:Op", "two", Map.of("Marker", "body")));
        for (String bad : List.of("\"locatedApart\":{\"One\":{\"Bucket\":\"{Bucket}\"}}",
                "\"locatedApart\":{\"one@latest\":{\"Bucket\":\"{Bucket}\"}}",
                "\"locatedApart\":{\"one\":{\"Bucket\":\"Bucket\"}}", "\"locatedApart\":{\"one\":{}}",
                "\"locatedApart\":{}", "\"locatedApart\":[]", "\"locatedApart\":\"one\"",
                "\"locatedApart\":{\"one\":\"{Bucket}\"}", "\"locatedApart\":{\"one\":[\"{Bucket}\"]}",
                "\"unread\":[\"Delete..Key\"]", "\"unread\":[1]", "\"unread\":[]", "\"unread\":\"Delete.Key\"",
                "\"unread\":{\"a\":\"Delete.Key\"}")) {
            assertThrows(IllegalStateException.class, () -> parse("{\"namespaces\":{\"a\":[]}," + formats
                    + ",\"operations\":{\"a:Op\":{\"resources\":[]," + bad + "}}}"), bad);
        }
    }

    /**
     * The ARN a request names in a member, and, for one whose format gives it a Region of its own (a Multi-Region
     * Access Point request's, in us-west-2), the same ARN in the request's, us-east-1, where the reader checks a named
     * resource as well.
     */
    private static List<String> inTheRequestsRegionToo(String expected, Resource resource) {
        if (resource.arn() == null || !AwsArnUtils.isArn(expected)) {
            return List.of(expected);
        }
        AwsArnUtils.Arn named = AwsArnUtils.parse(expected);
        return named.region().isEmpty() || named.region().equals("us-east-1") ? List.of(expected)
                : List.of(expected, new AwsArnUtils.Arn(named.partition(), named.service(), "us-east-1",
                        named.accountId(), named.resource()).toString());
    }

    /**
     * An operation taking the parameters of a thing it names (RunInstances' {@code LaunchTemplate}) reads the members
     * naming the thing as members of its request, and the keys a request using one gives; refused where the thing is
     * of a type the operation does not act on, is named by members under another, or a key is neither its ARN nor
     * whether a resource is overridden, or names a type of no format.
     */
    @Test
    void anOperationTakingAThingsParametersReadsItsNamesAndTheKeysItGives() throws Exception {
        String inherits = "{\"member\":\"Template\",\"type\":\"template\",\"names\":[\"Template.TemplateId\","
                + "\"Template.Version\"],\"members\":[\"GroupIds\",\"ImageId\"]}";
        String keys = "{\"a:Template\":{\"value\":\"arn\",\"types\":[\"group\",\"template\"]},"
                + "\"a:IsTemplateResource\":{\"value\":\"specified\",\"types\":[\"group\"]}}";
        RequestResourceMembers.Table table = parse(inheriting(inherits, keys));
        RequestResourceMembers.Inherits read = table.inherits().get("a:Run");
        assertEquals("template", read.type());
        assertEquals(List.of(new Member("Template", false, new Member("TemplateId", false)),
                new Member("Template", false, new Member("Version", false))), read.names());
        assertEquals(Set.of("GroupIds", "ImageId"), read.members());
        assertEquals(Map.of("a:Template", new RequestResourceMembers.InheritedKey(true, Set.of("group", "template")),
                "a:IsTemplateResource", new RequestResourceMembers.InheritedKey(false, Set.of("group"))), read.keys());
        for (String bad : List.of(inherits.replace("\"type\":\"template\"", "\"type\":\"other\""),
                inherits.replace("Template.Version", "Other.Version"),
                inherits.replace("\"members\":[\"GroupIds\",\"ImageId\"]", "\"members\":[]"))) {
            assertThrows(IllegalStateException.class, () -> parse(inheriting(bad, keys)), bad);
        }
        for (String bad : List.of(keys.replace("\"value\":\"arn\"", "\"value\":\"name\""),
                keys.replace("[\"group\"]", "[\"nothing\"]"), keys.replace("[\"group\"]", "[]"))) {
            assertThrows(IllegalStateException.class, () -> parse(inheriting(inherits, bad)), bad);
        }
    }

    /**
     * An operation whose launches' resources from a thing its request names are checked as another action
     * (CreateFleet's, as {@code ec2:RunInstances}) is read with that action, the thing's type and the types the
     * launches use that they are checked as it on; refused where the operation acts on no thing of the type, the
     * action is no operation of the table taking such a thing's parameters, or it acts on no type the launches use.
     */
    @Test
    void anOperationsLaunchesAreCheckedAsAnActionTakingTheThingsParameters() throws Exception {
        String inherits = "{\"member\":\"Template\",\"type\":\"template\",\"names\":[\"Template.TemplateId\"],"
                + "\"members\":[\"GroupIds\",\"ImageId\"]}";
        String keys = "{\"a:Template\":{\"value\":\"arn\",\"types\":[\"group\"]}}";
        String fleet = ",\"a:Fleet\":{\"types\":[\"template\"],\"resources\":[{\"type\":\"template\","
                + "\"fill\":{\"TemplateId\":\"Configs[].TemplateId\"}}]}";
        String launched = launching(inherits, keys, fleet, "{\"a:Fleet\":{\"action\":\"a:Run\",\"type\":\"template\"}}");
        assertEquals(Map.of("a:Fleet", new RequestResourceMembers.InheritedAs("a:Run", "template", Set.of())),
                parse(launched).inheritedAs());
        assertEquals(Map.of("a:Fleet", new RequestResourceMembers.InheritedAs("a:Run", "template", Set.of("group"))),
                parse(launching(inherits, keys, fleet,
                        "{\"a:Fleet\":{\"action\":\"a:Run\",\"type\":\"template\",\"uses\":[\"group\"]}}"))
                        .inheritedAs());
        assertEquals(Map.of(), parse(inheriting(inherits, keys)).inheritedAs());
        assertEquals(Map.of("ec2:CreateFleet", new RequestResourceMembers.InheritedAs("ec2:RunInstances",
                "launch-template", Set.of("network-interface", "security-group", "volume"))),
                RequestResourceMembers.table().inheritedAs());
        for (String bad : List.of("{\"a:Fleet\":{\"action\":\"a:Run\",\"type\":\"group\"}}",
                "{\"a:Fleet\":{\"action\":\"a:Fleet\",\"type\":\"template\"}}",
                "{\"a:Other\":{\"action\":\"a:Run\",\"type\":\"template\"}}",
                "{\"a:Fleet\":{\"action\":\"a:Run\",\"type\":\"template\",\"uses\":[\"volume\"]}}")) {
            assertThrows(IllegalStateException.class, () -> parse(launching(inherits, keys, fleet, bad)), bad);
        }
    }

    /** {@link #inheriting}, with the operations {@code operations} adds and the table's {@code inheritedAs}. */
    private static String launching(String inherits, String keys, String operations, String inheritedAs) {
        String document = inheriting(inherits, keys);
        return document.substring(0, document.length() - 2) + operations + "},\"inheritedAs\":" + inheritedAs + "}";
    }

    private static String inheriting(String inherits, String keys) {
        return "{\"namespaces\":{\"a\":[]},\"arnFormats\":{\"a\":{"
                + "\"group\":\"arn:${Partition}:a:${Region}:${Account}:group/${GroupId}\","
                + "\"template\":\"arn:${Partition}:a:${Region}:${Account}:template/${TemplateId}\"}},"
                + "\"inheritedKeys\":{\"a\":{\"template\":" + keys + "}},"
                + "\"operations\":{\"a:Run\":{\"types\":[\"group\",\"template\"],\"resources\":["
                + "{\"type\":\"template\",\"fill\":{\"TemplateId\":\"Template.TemplateId\"}},"
                + "{\"type\":\"group\",\"fill\":{\"GroupId\":\"GroupIds[]\"}}],\"inherits\":" + inherits + "}}}";
    }

    private static String document(String formats, String resource) {
        return "{\"namespaces\":{\"a\":[]}," + formats + ",\"operations\":{\"a:Op\":{\"resources\":[" + resource + "]}}}";
    }

    private static RequestResourceMembers.Table parse(String document) throws Exception {
        return RequestResourceMembers.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)));
    }

    private static RequestResourceMembers.Table parseUnchecked(String document) {
        try {
            return parse(document);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static String encoded(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** The request as the service of the endpoint prefix serves it; as no known service when there is none. */
    /**
     * A request is read for the members of its own API alone: SES v1's and v2's {@code SendEmail} share the operation,
     * and a Query request naming {@code 2010-12-01} is read for v1's {@code SourceArn}, never v2's
     * {@code FromEmailAddressIdentityArn}, whatever its form carries; one whose API is not known is read for both.
     */
    @Test
    void aRequestIsReadForTheMembersOfItsOwnApi() {
        String a = "arn:aws:ses:us-east-1:000000000000:identity/a@example.com";
        String b = "arn:aws:ses:us-east-1:000000000000:identity/b@example.com";
        String body = "Action=SendEmail&Version=2010-12-01&SourceArn=" + encoded(a) + "&FromEmailAddressIdentityArn="
                + encoded(b);
        ContainerRequestContext query = form(body);
        ServiceDescriptor ses = new ServiceDescriptor("ses", "ses", true, true, null, null, 0L, null,
                ServiceProtocol.QUERY, Set.of(ServiceProtocol.QUERY), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        when(query.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, ses, "SendEmail", null));
        assertEquals(List.of(a), RequestResources.of("ses:SendEmail", query, "aws", "us-east-1", "000000000000"));

        assertEquals(Set.of(a, b), Set.copyOf(RequestResources.of("ses:SendEmail", form(body), "aws", "us-east-1",
                "000000000000")));
        // A Query version no row is read for names nothing apart: the request is read for every row.
        ContainerRequestContext other = form(body.replace("2010-12-01", "2011-01-01"));
        when(other.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, ses, "SendEmail", null));
        assertEquals(Set.of(a, b), Set.copyOf(RequestResources.of("ses:SendEmail", other, "aws", "us-east-1",
                "000000000000")));
    }

    /**
     * SES's v1 {@code SendRawEmail} reads the identity a request leaves {@code SourceArn} out of from the first
     * {@code X-SES-SOURCE-ARN} header of its raw message, as botocore says ("Instead of using this parameter, you can
     * use the X-header X-SES-SOURCE-ARN in the raw message of the email. If you use both the SourceArn parameter and
     * the corresponding X-header, Amazon SES uses the value of the SourceArn parameter"), base64-encoded or not; the
     * member wins when both are given, and a message with no such header is checked on the identity of its From line
     * ({@link #aV1SendNamingNoIdentityIsCheckedOnTheIdentityOfItsFromAddress}). A member given only a blank value or a
     * JSON null is left out, as the send reads it, so the header names the identity then.
     */
    @Test
    void aRawMessageHeaderNamesTheIdentityARequestLeavesItsMemberOutOf() {
        String header = "arn:aws:ses:us-east-1:000000000000:identity/header.example.com";
        String second = "arn:aws:ses:us-east-1:000000000000:identity/second.example.com";
        String member = "arn:aws:ses:us-east-1:000000000000:identity/member.example.com";
        String message = "From: a@header.example.com\r\nx-ses-source-arn: " + header + "\r\nX-SES-SOURCE-ARN: " + second
                + "\r\nSubject: s\r\n\r\nbody";
        String encoded = Base64.getEncoder().encodeToString(message.getBytes(StandardCharsets.UTF_8));
        for (String data : List.of(encoded, message)) {
            assertEquals(List.of(header), RequestResources.of("ses:SendRawEmail",
                    rawEmail("&RawMessage.Data=" + encoded(data)), "aws", "us-east-1", "000000000000"));
        }
        assertEquals(List.of(member), RequestResources.of("ses:SendRawEmail",
                rawEmail("&SourceArn=" + encoded(member) + "&RawMessage.Data=" + encoded(encoded)),
                "aws", "us-east-1", "000000000000"));
        assertEquals(List.of(header), RequestResources.of("ses:SendRawEmail",
                rawEmail("&SourceArn=" + encoded(" ") + "&RawMessage.Data=" + encoded(encoded)),
                "aws", "us-east-1", "000000000000"));
        assertEquals(List.of(header), RequestResources.of("ses:SendEmail",
                json("{\"FromEmailAddressIdentityArn\": null, \"Content\": {\"Raw\": {\"Data\": \"" + encoded
                        + "\"}}}"), "aws", "us-east-1", "000000000000"));
        String plain = Base64.getEncoder().encodeToString("From: a@example.com\r\n\r\nbody"
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of("arn:aws:ses:us-east-1:000000000000:identity/a@example.com"),
                RequestResources.of("ses:SendRawEmail", rawEmail("&RawMessage.Data=" + encoded(plain)), "aws",
                        "us-east-1", "000000000000"));
    }

    /**
     * A v1 send naming no identity ARN is checked on the identity of its From address, as the AWS emulator checks one
     * ({@code identity_arn(region, &send.from_address)}), the address read as {@code ses:FromAddress} is: the bare
     * address of its Source, or of its raw message's first From line where it gives no Source. An ARN member botocore
     * says covers that address names the identity instead ({@code SourceArn}, "permits you to send for the email
     * address specified in the Source parameter", and the From line standing in for a Source left out;
     * SendRawEmail's {@code FromArn}, "a particular "From" address in the header of the raw email", and its X-header,
     * where the From line gives the address), while one naming no identity names none, so the From identity stands;
     * {@code ReturnPathArn} covers the ReturnPath alone. A blank Source is left out and the From line read as an
     * address list, its first mailbox the address, as the send reads both.
     */
    @Test
    void aV1SendNamingNoIdentityIsCheckedOnTheIdentityOfItsFromAddress() {
        String from = "arn:aws:ses:us-east-1:000000000000:identity/sender@example.com";
        String owner = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        String feedback = "arn:aws:ses:us-east-1:000000000000:identity/feedback@example.com";
        String source = "&Source=" + encoded("Sender <sender@example.com>");
        for (String operation : List.of("SendEmail", "SendTemplatedEmail", "SendBulkTemplatedEmail", "SendRawEmail")) {
            assertEquals(List.of(from), sesSend(operation, source), operation);
            assertEquals(List.of(owner), sesSend(operation, source + "&SourceArn=" + encoded(owner)), operation);
            assertEquals(List.of(from), sesSend(operation, source + "&SourceArn=not-an-arn"), operation);
            assertEquals(List.of(feedback, from), sesSend(operation, source + "&ReturnPathArn=" + encoded(feedback)),
                    operation);
        }
        String message = Base64.getEncoder().encodeToString("From: \"Sender\" <sender@example.com>\r\n\r\nbody"
                .getBytes(StandardCharsets.UTF_8));
        String raw = "&RawMessage.Data=" + encoded(message);
        assertEquals(List.of(from), sesSend("SendRawEmail", raw));
        // A blank Source is left out, as the send reads it, so the From line gives the address.
        assertEquals(List.of(from), sesSend("SendRawEmail", "&Source=" + raw));
        assertEquals(List.of(from), sesSend("SendRawEmail", "&Source=%20" + raw));
        // The From line is an address list, and the message is sent from its first mailbox.
        for (String line : List.of("sender@example.com, other@example.com",
                "\"Sender\" <sender@example.com>, Other <other@example.com>",
                "sender@example.com (the sender)")) {
            String listed = Base64.getEncoder().encodeToString(("From: " + line + "\r\n\r\nbody")
                    .getBytes(StandardCharsets.UTF_8));
            assertEquals(List.of(from), sesSend("SendRawEmail", "&RawMessage.Data=" + encoded(listed)), line);
        }
        assertEquals(List.of("arn:aws:ses:us-east-1:000000000000:identity/other@example.com"),
                sesSend("SendRawEmail", "&Source=other%40example.com" + raw));
        assertEquals(List.of(owner), sesSend("SendRawEmail", "&FromArn=" + encoded(owner) + raw));
        assertEquals(List.of(owner), sesSend("SendRawEmail", "&SourceArn=" + encoded(owner) + raw));
        String headed = Base64.getEncoder().encodeToString(("From: sender@example.com\r\nX-SES-FROM-ARN: " + owner
                + "\r\n\r\nbody").getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(owner), sesSend("SendRawEmail", "&RawMessage.Data=" + encoded(headed)));
        // A FromArn covers the From line alone: a send from a Source is checked on the Source's identity still.
        String blocked = "arn:aws:ses:us-east-1:000000000000:identity/a@blocked.example";
        String fromSource = "&Source=" + encoded("a@blocked.example");
        assertEquals(List.of(owner, blocked), sesSend("SendRawEmail", fromSource + "&FromArn=" + encoded(owner) + raw));
        assertEquals(List.of(owner, blocked), sesSend("SendRawEmail", fromSource + "&RawMessage.Data="
                + encoded(headed)));
        // A Query request of another API version is read for every resource, this one with them.
        assertEquals(List.of(from), RequestResources.of("ses:SendEmail", sesQuery("SendEmail", "2011-01-01", source),
                "aws", "us-east-1", "000000000000"));
    }

    /**
     * A send naming no configuration set is checked on the default its sending identity records, as the SES developer
     * guide says a default configuration set "automatically applies its rules to all messages that you send from the
     * email identity" and SES "checks permission for it on every send": each v1 send, from the identity of its Source
     * or, a raw one giving none, of its message's From line, and v2's SendEmail, from its FromEmailAddress, whatever
     * ARN names the identity. A send naming a set, by its member alone, is checked on that set instead; an empty one
     * names none, as the send reads it.
     */
    @Test
    void aSendNamingNoConfigurationSetIsCheckedOnItsSendingIdentitysDefault() {
        String defaulted = "arn:aws:ses:us-east-1:000000000000:configuration-set/defaulted";
        String named = "arn:aws:ses:us-east-1:000000000000:configuration-set/named";
        String from = "arn:aws:ses:us-east-1:000000000000:identity/sender@example.com";
        String owner = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.describedByKey(any(), eq("sender@example.com"), eq("ConfigurationSetName"), any(),
                eq("us-east-1"))).thenReturn(Optional.of(defaulted));
        String source = "&Source=" + encoded("Sender <sender@example.com>");
        for (String operation : List.of("SendEmail", "SendTemplatedEmail", "SendBulkTemplatedEmail", "SendRawEmail")) {
            assertEquals(List.of(defaulted, from), sesSend(operation, source, stored), operation);
            // The identity an ARN names is read with the request's other members, ahead of the key's.
            assertEquals(List.of(owner, defaulted), sesSend(operation, source + "&SourceArn=" + encoded(owner),
                    stored), operation);
            assertEquals(List.of(defaulted, from), sesSend(operation, source + "&ConfigurationSetName=", stored),
                    operation);
            assertEquals(List.of(named, from), sesSend(operation, source + "&ConfigurationSetName=named", stored),
                    operation);
            assertEquals(List.of(from), sesSend(operation, source, null), operation);
        }
        String message = Base64.getEncoder().encodeToString("From: Sender <sender@example.com>\r\n\r\nbody"
                .getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(defaulted, from), sesSend("SendRawEmail", "&RawMessage.Data=" + encoded(message), stored));
        assertEquals(List.of(defaulted, from), RequestResources.of("ses:SendEmail",
                json("{\"FromEmailAddress\": \"Sender <sender@example.com>\"}"), "aws", "us-east-1", "000000000000",
                stored));
        assertEquals(List.of(named, from), RequestResources.of("ses:SendEmail",
                json("{\"FromEmailAddress\": \"sender@example.com\", \"ConfigurationSetName\": \"named\"}"), "aws",
                "us-east-1", "000000000000", stored));
        // An address whose identity records no default names no set.
        assertEquals(List.of("arn:aws:ses:us-east-1:000000000000:identity/other@example.com"),
                sesSend("SendEmail", "&Source=other%40example.com", stored));
    }

    /**
     * A send's default is read with only the members naming its identity instead, and the raw message whose headers
     * stand in for them, as the table gives them for its operation: a member a v1 SendEmail does not read, another
     * account's {@code FromArn} or a {@code RawMessage.Data} naming a set of its own, withholds no default its send
     * uses.
     */
    @Test
    void aSendsDefaultIsReadWithOnlyTheMembersNamingItsIdentityInstead() {
        List<SentRequest> read = new ArrayList<>();
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.describedByKey(any(), any(), any(), any(), any())).thenAnswer(call -> {
            read.add(call.getArgument(3));
            return Optional.empty();
        });
        String message = Base64.getEncoder().encodeToString("X-SES-CONFIGURATION-SET: other\r\nFrom: sender@example.com"
                .concat("\r\n\r\nbody").getBytes(StandardCharsets.UTF_8));
        String members = "&Source=sender%40example.com&Destination.ToAddresses.member.1=to%40example.com"
                + "&SourceArn=" + encoded("arn:aws:ses:us-east-1:000000000000:identity/example.com")
                + "&FromArn=" + encoded("arn:aws:ses:us-east-1:111122223333:identity/example.com")
                + "&ReturnPathArn=" + encoded("arn:aws:ses:us-east-1:111122223333:identity/example.com")
                + "&RawMessage.Data=" + encoded(message);
        Map<String, Set<String>> naming = Map.of("SendEmail", Set.of("SourceArn"), "SendTemplatedEmail",
                Set.of("SourceArn"), "SendBulkTemplatedEmail", Set.of("SourceArn"), "SendRawEmail",
                Set.of("SourceArn", "FromArn", "RawMessage.Data"));
        naming.forEach((operation, kept) -> {
            read.clear();
            sesSend(operation, members, stored);
            assertEquals(1, read.size(), operation);
            assertNull(read.getFirst().body(), operation);
            assertEquals(kept, read.getFirst().form().keySet(), operation);
        });
        read.clear();
        RequestResources.of("ses:SendEmail", json("""
                {"FromEmailAddress": "sender@example.com",
                 "FromEmailAddressIdentityArn": "arn:aws:ses:us-east-1:111122223333:identity/example.com",
                 "FeedbackForwardingEmailAddressIdentityArn": "arn:aws:ses:us-east-1:111122223333:identity/example.com",
                 "Destination": {"ToAddresses": ["to@example.com"]}, "Content": {"Raw": {"Data": "AA=="}}}"""),
                "aws", "us-east-1", "000000000000", stored);
        // Sent with no route, the body is read for the entries of its own wire shape's APIs alone, v2's.
        assertEquals(Set.of(Set.of("FromEmailAddressIdentityArn", "Content")), read.stream()
                .map(request -> request.body().properties().stream().map(Map.Entry::getKey)
                        .collect(Collectors.toSet())).collect(Collectors.toSet()));
    }

    /**
     * The table gives a resource a condition key's value names only of a type with a format, filling one of its
     * variables, from a key the request condition keys table reads the operation's request for, giving way to
     * members the operation reads an ARN from, for named APIs, with what it records by default of a type the operation
     * acts on, read from a member of a description, for a request leaving members out; it refuses any other, which
     * could never be read.
     */
    @Test
    void aKeyResourceIsGivenOnlyForAVariableOfItsTypeFilledFromAKeyItsRequestCarries() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"ses": ["ses"]},
                  "arnFormats": {"ses": {
                    "identity": "arn:${Partition}:ses:${Region}:${Account}:identity/${IdentityName}",
                    "configuration-set": "arn:${Partition}:ses:${Region}:${Account}:configuration-set/${Name}",
                    "template": "arn:${Partition}:ses:${Region}:${Account}:template/${TemplateName}"}},
                  "keyResources": {"ses:SendRawEmail": [{"type": "identity", "variable": "IdentityName",
                    "key": "ses:FromAddress", "unless": [{"member": "SourceArn", "covers": "Source"}],
                    "apis": ["query/2010-12-01"], "defaults": [{"type": "configuration-set",
                      "described": "ConfigurationSetName", "when": {"ConfigurationSetName": [null]}}]}]},
                  "operations": {"ses:SendRawEmail": {"types": ["identity", "configuration-set"],
                    "resources": [{"types": ["identity"], "arn": "SourceArn"}]}}
                }
                """);
        assertEquals(List.of(new RequestResourceMembers.KeyResource("identity", "IdentityName", "ses:FromAddress",
                        "ses:SendRawEmail",
                        List.of(new RequestResourceMembers.Unless(new Member("SourceArn", false), false)),
                        List.of("query/2010-12-01"), List.of(new RequestResourceMembers.KeyDefault("configuration-set",
                                "ConfigurationSetName", List.of(new Member("ConfigurationSetName", false)))))),
                parse(document.toString()).keyResources().get("ses:SendRawEmail"));
        ObjectNode undefaulted = document.deepCopy();
        ((ObjectNode) undefaulted.path("keyResources").path("ses:SendRawEmail").path(0)).remove("defaults");
        assertEquals(List.of(), parse(undefaulted.toString()).keyResources().get("ses:SendRawEmail").getFirst()
                .defaults());
        String set = "{\"type\": \"configuration-set\", \"described\": \"ConfigurationSetName\", "
                + "\"when\": {\"ConfigurationSetName\": [null]}}";
        for (String refused : List.of("{\"type\": \"template\"}", "{\"variable\": \"TemplateName\"}",
                "{\"key\": \"ses:NoSuchKey\"}",
                "{\"unless\": [{\"member\": \"FromArn\", \"covers\": \"Source\"}]}",
                "{\"unless\": [{\"member\": \"SourceArn\", \"covers\": \"ReturnPath\"}]}",
                "{\"unless\": [{\"member\": \"SourceArn\", \"covers\": \"^Sender\"}]}", "{\"apis\": []}",
                "{\"readAs\": \"ses:SendRawEmail\"}", "{\"readAs\": \"ses:SendEmail\"}",
                "{\"apis\": [\"query\"]}", "{\"defaults\": []}", "{\"defaults\": \"configuration-set\"}",
                "{\"defaults\": [" + set.replace("\"configuration-set\"", "\"template\"") + "]}",
                "{\"defaults\": [" + set.replace("\"configuration-set\"", "\"pool\"") + "]}",
                "{\"defaults\": [" + set.replace("\"described\": \"ConfigurationSetName\"", "\"described\": \"a b\"")
                        + "]}",
                "{\"defaults\": [" + set.replace("[null]", "[\"named\"]") + "]}",
                "{\"defaults\": [" + set.replace("{\"ConfigurationSetName\": [null]}", "{}") + "]}")) {
            ObjectNode changed = document.deepCopy();
            ObjectNode spec = (ObjectNode) changed.path("keyResources").path("ses:SendRawEmail").path(0);
            MAPPER.readTree(refused).properties().forEach(field -> spec.set(field.getKey(), field.getValue()));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), refused);
        }
    }

    /**
     * The table gives a resource a condition key's value names read as another operation reads the key where it says
     * so ({@code readAs}), from a key that operation's request carries: SES's v2 SendBulkEmail's
     * {@code ses:FromAddress} read as its v2 SendEmail's, which SendBulkEmail's own request carries for no action.
     */
    @Test
    void aKeyResourceIsReadAsTheOperationItNames() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"ses": ["sesv2"]},
                  "arnFormats": {"ses": {
                    "identity": "arn:${Partition}:ses:${Region}:${Account}:identity/${IdentityName}"}},
                  "keyResources": {"ses:SendBulkEmail": [{"type": "identity", "variable": "IdentityName",
                    "key": "ses:FromAddress", "readAs": "ses:SendEmail",
                    "unless": [{"member": "FromEmailAddressIdentityArn", "covers": "FromEmailAddress"}],
                    "apis": ["rest-json/2019-09-27"]}]},
                  "operations": {
                    "ses:SendBulkEmail": {"types": ["identity"],
                      "resources": [{"types": ["identity"], "arn": "FromEmailAddressIdentityArn"}]},
                    "ses:SendEmail": {"types": ["identity"],
                      "resources": [{"types": ["identity"], "arn": "FromEmailAddressIdentityArn"}]}}
                }
                """);
        assertEquals("ses:SendEmail", parse(document.toString()).keyResources().get("ses:SendBulkEmail").getFirst()
                .readAs());
        ObjectNode own = document.deepCopy();
        ((ObjectNode) own.path("keyResources").path("ses:SendBulkEmail").path(0)).remove("readAs");
        assertThrows(IllegalStateException.class, () -> parse(own.toString()));
    }

    /**
     * A v2 bulk send is checked on the identity and configuration set it uses as a v2 send is, as the SES developer
     * guide grants "ses:SendEmail or ses:SendBulkEmail on the identity and configuration set that the request uses":
     * on the identity of its {@code FromEmailAddress}, read as the send reads {@code ses:FromAddress}, unless its
     * {@code FromEmailAddressIdentityArn}, for "the email address specified in the FromEmailAddress parameter", names
     * one, and, naming no configuration set, on its sending identity's default. Its
     * {@code FeedbackForwardingEmailAddressIdentityArn} covers no From address.
     */
    @Test
    void aV2BulkSendIsCheckedOnTheIdentityAndConfigurationSetItUses() {
        String defaulted = "arn:aws:ses:us-east-1:000000000000:configuration-set/defaulted";
        String named = "arn:aws:ses:us-east-1:000000000000:configuration-set/named";
        String from = "arn:aws:ses:us-east-1:000000000000:identity/sender@example.com";
        String owner = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.describedByKey(any(), eq("sender@example.com"), eq("ConfigurationSetName"), any(),
                eq("us-east-1"))).thenReturn(Optional.of(defaulted));
        String sender = "\"FromEmailAddress\": \"Sender <sender@example.com>\"";
        assertEquals(List.of(defaulted, from), sesV2("SendBulkEmail", sender, stored));
        assertEquals(List.of(from), sesV2("SendBulkEmail", sender, null));
        assertEquals(List.of(owner, defaulted), sesV2("SendBulkEmail",
                sender + ", \"FromEmailAddressIdentityArn\": \"" + owner + "\"", stored));
        assertEquals(List.of(named, from), sesV2("SendBulkEmail", sender + ", \"ConfigurationSetName\": \"named\"",
                stored));
        assertEquals(List.of(owner, from), sesV2("SendBulkEmail",
                sender + ", \"FeedbackForwardingEmailAddressIdentityArn\": \"" + owner + "\"", null));
    }

    /**
     * A v2 raw send leaving its {@code FromEmailAddress} out sends from its message's From line, as a capture on AWS
     * shows ("a From header alone reaches the sender gate naming that address and an explicit FromEmailAddress
     * overrides the header"): it is checked on the identity of the line's first mailbox, and on that identity's
     * default configuration set, unless its {@code FromEmailAddressIdentityArn}, or an X-header standing in for it,
     * names the identity; a {@code FromEmailAddress} it gives wins over the line.
     */
    @Test
    void aV2RawSendLeavingItsFromAddressOutIsCheckedOnTheIdentityOfItsFromLine() {
        String defaulted = "arn:aws:ses:us-east-1:000000000000:configuration-set/defaulted";
        String from = "arn:aws:ses:us-east-1:000000000000:identity/sender@example.com";
        String owner = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        StoredResourceArns stored = mock(StoredResourceArns.class);
        when(stored.describedByKey(any(), eq("sender@example.com"), eq("ConfigurationSetName"), any(),
                eq("us-east-1"))).thenReturn(Optional.of(defaulted));
        String content = "\"Content\": {\"Raw\": {\"Data\": \"" + Base64.getEncoder().encodeToString(
                "From: Sender <sender@example.com>, other@example.com\r\nTo: to@example.com\r\n\r\nbody"
                        .getBytes(StandardCharsets.UTF_8)) + "\"}}";
        assertEquals(List.of(defaulted, from), sesV2("SendEmail", content, stored));
        assertEquals(List.of(from), sesV2("SendEmail", content, null));
        assertEquals(List.of("arn:aws:ses:us-east-1:000000000000:identity/other@example.com"),
                sesV2("SendEmail", content + ", \"FromEmailAddress\": \"other@example.com\"", null));
        assertEquals(List.of(owner), sesV2("SendEmail", content + ", \"FromEmailAddressIdentityArn\": \"" + owner
                + "\"", null));
        String headed = "\"Content\": {\"Raw\": {\"Data\": \"" + Base64.getEncoder().encodeToString(
                ("X-SES-FROM-ARN: " + owner + "\r\nFrom: sender@example.com\r\n\r\nbody")
                        .getBytes(StandardCharsets.UTF_8)) + "\"}}";
        assertEquals(List.of(owner), sesV2("SendEmail", headed, null));
    }

    /** The resources a v2 {@code operation} whose JSON body holds {@code members} is checked on. */
    private static List<String> sesV2(String operation, String members, StoredResourceArns stored) {
        return RequestResources.of("ses:" + operation, json("{" + members + "}"), "aws", "us-east-1", "000000000000",
                stored);
    }

    private static List<String> sesSend(String operation, String members) {
        return sesSend(operation, members, null);
    }

    private static List<String> sesSend(String operation, String members, StoredResourceArns stored) {
        return RequestResources.of("ses:" + operation, sesQuery(operation, "2010-12-01", members), "aws",
                "us-east-1", "000000000000", stored);
    }

    private static ContainerRequestContext sesQuery(String operation, String version, String members) {
        ContainerRequestContext request = form("Action=" + operation + "&Version=" + version + members);
        ServiceDescriptor ses = new ServiceDescriptor("ses", "ses", true, true, null, null, 0L, null,
                ServiceProtocol.QUERY, Set.of(ServiceProtocol.QUERY), Set.of(), Set.of(), Set.of(), Set.of(), Set.of());
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, ses, operation, null));
        return request;
    }

    /**
     * The table gives each header of a raw message standing in for a member the operation reads an ARN from, and
     * refuses one for a member it reads none from, which could never be read.
     */
    @Test
    void aRawMessageHeaderIsGivenOnlyForAMemberAnArnIsReadFrom() throws Exception {
        ObjectNode document = (ObjectNode) MAPPER.readTree("""
                {
                  "namespaces": {"ses": ["ses"]},
                  "arnFormats": {"ses": {"identity": "arn:${Partition}:ses:${Region}:${Account}:identity/${IdentityName}"}},
                  "headerArns": {"ses:SendRawEmail": [
                    {"member": "SourceArn", "header": "X-SES-SOURCE-ARN", "in": "RawMessage.Data"}]},
                  "operations": {"ses:SendRawEmail": {"types": ["identity"],
                    "resources": [{"types": ["identity"], "arn": "SourceArn"}]}}
                }
                """);
        assertEquals(List.of(new RequestResourceMembers.HeaderArn(new Member("SourceArn", false), "X-SES-SOURCE-ARN",
                        new Member("RawMessage", false, new Member("Data", false), false))),
                parse(document.toString()).headerArns().get("ses:SendRawEmail"));
        for (String refused : List.of(
                "{\"member\": \"FromArn\", \"header\": \"X-SES-FROM-ARN\", \"in\": \"RawMessage.Data\"}",
                "{\"member\": \"SourceArn\", \"header\": \"\", \"in\": \"RawMessage.Data\"}",
                "{\"member\": \"SourceArn\", \"header\": \"X-SES-SOURCE-ARN\", \"in\": \"\"}")) {
            ObjectNode changed = document.deepCopy();
            ((ArrayNode) changed.path("headerArns").path("ses:SendRawEmail")).set(0, MAPPER.readTree(refused));
            assertThrows(IllegalStateException.class, () -> parse(changed.toString()), refused);
        }
    }

    private static ContainerRequestContext rawEmail(String members) {
        return sesQuery("SendRawEmail", "2010-12-01", members);
    }

    /**
     * Floci's EC2 handler deletes the key a {@code DeleteKeyPair}'s {@code KeyPairId} names whatever {@code Version} it
     * declares, so a request declaring 2014-09-01, whose model has only {@code KeyName}, is read as the latest's.
     */
    @Test
    void anOlderEc2VersionIsReadAsTheLatestReadsTheKeyItsHandlerDeletes() {
        List<List<String>> read = new ArrayList<>();
        for (String version : List.of("2016-11-15", "2014-09-01")) {
            ContainerRequestContext request = form("Action=DeleteKeyPair&Version=" + version
                    + "&KeyName=allowed&KeyPairId=key-0123456789abcdef0");
            when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                    .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "DeleteKeyPair", null));
            read.add(RequestResources.of("ec2:DeleteKeyPair", request, "aws", "us-east-1", "000000000000"));
        }
        assertEquals(read.get(0), read.get(1));
        assertFalse(read.get(1).contains("arn:aws:ec2:us-east-1:000000000000:key-pair/allowed"));
    }

    /**
     * Floci's EC2 handler launches from the template a {@code RunInstances} names whatever {@code Version} it declares,
     * so a request declaring 2014-09-01, whose model has no {@code LaunchTemplate}, is still checked on it.
     */
    @Test
    void anOlderEc2VersionIsCheckedOnTheLaunchTemplateTheHandlerLaunchesFrom() {
        String template = "arn:aws:ec2:us-east-1:000000000000:launch-template/lt-0123456789abcdef0";
        for (String version : List.of("2016-11-15", "2014-09-01")) {
            ContainerRequestContext request = form("Action=RunInstances&Version=" + version
                    + "&MinCount=1&MaxCount=1&LaunchTemplate.LaunchTemplateId=lt-0123456789abcdef0");
            when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                    .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "RunInstances", null));
            assertTrue(RequestResources.of("ec2:RunInstances", request, "aws", "us-east-1", "000000000000")
                    .contains(template), version);
        }
    }

    /**
     * A {@code RunInstances} is checked on the security groups its {@code SecurityGroupId.N} names and on the placement
     * group its {@code Placement.GroupName} names. Its {@code Placement.GroupId}, the placement group's id, names no
     * security group, and none of its members names a resource group.
     */
    @Test
    void runInstancesIsCheckedOnItsSecurityGroupIdsAndItsPlacementGroup() {
        ContainerRequestContext request = form("Action=RunInstances&Version=2016-11-15&MinCount=1&MaxCount=1"
                + "&ImageId=ami-0123456789abcdef0&SecurityGroupId.1=sg-0123456789abcdef0"
                + "&SecurityGroupId.2=sg-0fedcba9876543210&SecurityGroup.1=web"
                + "&Placement.GroupName=cluster-group&Placement.GroupId=pg-0123456789abcdef0");
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "RunInstances", null));
        List<String> read = RequestResources.of("ec2:RunInstances", request, "aws", "us-east-1", "000000000000");
        assertTrue(read.contains("arn:aws:ec2:us-east-1:000000000000:security-group/sg-0123456789abcdef0"), read::toString);
        assertTrue(read.contains("arn:aws:ec2:us-east-1:000000000000:security-group/sg-0fedcba9876543210"), read::toString);
        assertTrue(read.contains("arn:aws:ec2:us-east-1:000000000000:placement-group/cluster-group"), read::toString);
        assertFalse(read.contains("arn:aws:ec2:us-east-1:000000000000:security-group/pg-0123456789abcdef0"),
                read::toString);
        assertFalse(read.contains("arn:aws:ec2:us-east-1:000000000000:security-group/web"), read::toString);
        assertTrue(read.stream().noneMatch(arn -> arn.contains(":resource-groups:")), read::toString);
    }

    /**
     * A {@code RunInstances} giving its security groups and subnet on its network interface, as the EC2 Query protocol
     * sends them ({@code NetworkInterface.N.SecurityGroupId.N}), is checked on them and on the interface it names.
     */
    @Test
    void runInstancesIsCheckedOnTheGroupsAndSubnetOfItsNetworkInterfaces() {
        ContainerRequestContext request = form("Action=RunInstances&Version=2016-11-15&MinCount=1&MaxCount=1"
                + "&ImageId=ami-0123456789abcdef0&NetworkInterface.1.DeviceIndex=0"
                + "&NetworkInterface.1.SubnetId=subnet-0123456789abcdef0"
                + "&NetworkInterface.1.SecurityGroupId.1=sg-0123456789abcdef0"
                + "&NetworkInterface.1.SecurityGroupId.2=sg-0fedcba9876543210"
                + "&NetworkInterface.2.DeviceIndex=1&NetworkInterface.2.NetworkInterfaceId=eni-0123456789abcdef0");
        when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, null, "RunInstances", null));
        List<String> read = RequestResources.of("ec2:RunInstances", request, "aws", "us-east-1", "000000000000");
        String arn = "arn:aws:ec2:us-east-1:000000000000:";
        for (String named : List.of("security-group/sg-0123456789abcdef0", "security-group/sg-0fedcba9876543210",
                "subnet/subnet-0123456789abcdef0", "network-interface/eni-0123456789abcdef0")) {
            assertTrue(read.contains(arn + named), () -> named + " in " + read);
        }
    }

    static ContainerRequestContext servedBy(ContainerRequestContext request, String endpoint) {
        return servedBy(request, endpoint, WireProtocol.AWS_JSON_1_1);
    }

    /** The request, claimed by the service of the endpoint as one sent over the protocol. */
    static ContainerRequestContext servedBy(ContainerRequestContext request, String endpoint, WireProtocol protocol) {
        if (endpoint != null) {
            ServiceDescriptor service = new ServiceDescriptor(endpoint, endpoint, true, true, null, null, 0L, null,
                    ServiceProtocol.JSON, Set.of(ServiceProtocol.JSON), Set.of(), Set.of(), Set.of(), Set.of(),
                    Set.of());
            when(request.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                    .thenReturn(new ProtocolClaim(protocol, service, null, null));
        }
        return request;
    }

    /** The request with the query it is sent with. */
    private static ContainerRequestContext sentWith(ContainerRequestContext request,
                                                    MultivaluedMap<String, String> query) {
        return sentWith(request, query, Map.of());
    }

    private static ContainerRequestContext sentWith(ContainerRequestContext request,
                                                    MultivaluedMap<String, String> query, Map<String, String> headers) {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(query);
        when(request.getUriInfo()).thenReturn(uriInfo);
        headers.forEach((name, value) -> when(request.getHeaderString(name)).thenReturn(value));
        return request;
    }

    /** The request, routed at {@code route} where one is given: the path the router matched it on. */
    private static ContainerRequestContext routedAt(ContainerRequestContext request, String route) {
        if (route != null) {
            UriInfo uriInfo = request.getUriInfo();
            when(uriInfo.getRequestUri()).thenReturn(URI.create("http://floci.test" + route));
            when(uriInfo.getBaseUri()).thenReturn(URI.create("http://floci.test/"));
        }
        return request;
    }

    private static ContainerRequestContext json(String body) {
        return request("application/x-amz-json-1.1", body);
    }

    private static ContainerRequestContext form(String body) {
        return MockQueryRequests.postedToRoot(request("application/x-www-form-urlencoded", body));
    }

    private static ContainerRequestContext request(String mediaType, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getMethod()).thenReturn("POST");
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        when(request.getHeaderString("Authorization"))
                .thenReturn("AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261123/us-east-1/iam/aws4_request");
        return request;
    }
}

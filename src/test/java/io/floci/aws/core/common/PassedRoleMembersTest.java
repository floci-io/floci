package io.floci.aws.core.common;

import io.floci.aws.core.common.PassedRoleMembers.Into;
import io.floci.aws.core.common.PassedRoleMembers.Member;
import io.floci.aws.core.common.PassedRoleMembers.Step;
import io.floci.aws.core.common.PassedRoles.PassedRole;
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
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.io.ByteArrayInputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * The vendored table of where each operation's request names the roles it passes, and that
 * {@link PassedRoles} reads every member it gives, from a JSON body and from Query form parameters.
 */
class PassedRoleMembersTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ROLE = "arn:aws:iam::111122223333:role/passed";
    private static final String NAMED = "named-role";
    private static final String HELD = "arn:aws:iam::111122223333:role/held/named-role";
    private static final String PROFILE = "passed-profile";
    private static final String TASK_DEFINITION = "passed-task:1";
    private static final String INSTANCE = "i-passed";
    private static final String LAUNCH_TEMPLATE = "lt-passed";
    private static final String GROUP = "passed-group";
    private static final String RUNBOOK = "passed-runbook";

    /** The prefix of a resource that holds, at whatever member, the value the rest of its name gives. */
    private static final String HOLDS = "holds-";

    /**
     * IAM holds {@code named-role} under the path {@code /held/}, the instance profile {@code passed-profile}
     * holding the role {@code passed}, and the task definition {@code passed-task:1} holding it as well; the instance
     * {@code i-passed} and the launch template {@code lt-passed} take that profile, and so does the group
     * {@code passed-group} once a refresh applies that template; the Automation runbook {@code passed-runbook} assumes
     * it; a resource named with {@link #HOLDS} holds the value the rest of its name gives; nothing else is there to look
     * up.
     */
    private static final PassedRoles.Lookups LOOKUPS = new PassedRoles.Lookups() {
        @Override
        public List<String> instanceProfileRoleArns(String profileName, String profileArn) {
            return PROFILE.equals(profileName) ? List.of(ROLE) : List.of();
        }

        @Override
        public List<String> taskDefinitionRoles(String kind, String reference) {
            return TASK_DEFINITION.equals(reference) ? List.of(ROLE) : List.of();
        }

        @Override
        public Optional<String> runbook(String name, String version) {
            return RUNBOOK.equals(name) ? Optional.of("{\"assumeRole\":\"" + ROLE + "\"}") : Optional.empty();
        }

        @Override
        public Optional<String> held(String operation, String resource, String member) {
            return resource.startsWith(HOLDS) ? Optional.of(resource.substring(HOLDS.length())) : Optional.empty();
        }

        @Override
        public Optional<String> launchTemplateInstanceProfile(String templateId, String templateName, String version) {
            return LAUNCH_TEMPLATE.equals(templateId) ? Optional.of(PROFILE) : Optional.empty();
        }

        @Override
        public Optional<String> launchConfigurationInstanceProfile(String instanceId) {
            return INSTANCE.equals(instanceId) ? Optional.of(PROFILE) : Optional.empty();
        }

        @Override
        public Optional<String> instanceRefreshInstanceProfile(String groupName, String templateId,
                                                               String templateName, String version) {
            return GROUP.equals(groupName) && LAUNCH_TEMPLATE.equals(templateId) ? Optional.of(PROFILE)
                    : Optional.empty();
        }

        @Override
        public String roleArn(String roleName) {
            return "arn:aws:iam::111122223333:role/" + roleName;
        }

        @Override
        public String accountId() {
            return "111122223333";
        }

        @Override
        public String partition() {
            return "aws";
        }

        @Override
        public Optional<String> heldRoleArn(String roleName) {
            return NAMED.equals(roleName) ? Optional.of(HELD) : Optional.empty();
        }
    };

    @Test
    void theTableReadsTheOperationsOfEveryNamespaceItCoversOnce() {
        PassedRoleMembers.Table table = PassedRoleMembers.table();
        assertFalse(table.members().isEmpty());
        for (String operation : table.members().keySet()) {
            assertFalse(table.notRead().contains(operation), operation);
            assertTrue(table.namespaces().contains(operation.substring(0, operation.indexOf(':'))), operation);
        }
        assertTrue(table.otherNamespaces().stream().noneMatch(table.namespaces()::contains));
        assertTrue(table.notCovered().stream().noneMatch(table.namespaces()::contains));
    }

    @Test
    void aMemberPathIsReadAsItsSteps() {
        Member list = member("Rule.Actions[].S3Action.IamRoleArn", "ses");
        assertEquals(List.of(new Step("Rule", Into.NONE, null), new Step("Actions", Into.LIST, ""),
                new Step("S3Action", Into.NONE, null), new Step("IamRoleArn", Into.NONE, null)), list.steps());
        assertTrue(list.queryKeys().matcher("Rule.Actions.member.2.S3Action.IamRoleArn").matches());
        assertTrue(list.queryKeys().matcher("Rule.Actions.2.S3Action.IamRoleArn").matches());
        assertFalse(list.queryKeys().matcher("Rule.Actions.S3Action.IamRoleArn").matches());

        Member named = member("AssociatedRoles[DBClusterAssociatedRole].RoleArn", "rds");
        assertTrue(named.queryKeys().matcher("AssociatedRoles.DBClusterAssociatedRole.1.RoleArn").matches());
        assertTrue(named.queryKeys().matcher("AssociatedRoles.member.1.RoleArn").matches());
        assertFalse(named.queryKeys().matcher("AssociatedRoles.Other.1.RoleArn").matches());

        assertTrue(member("Roles{}", null).queryKeys().matcher("Roles.entry.3.value").matches());
        // One key of a map is the value of an entry, whose key parameter is matched apart.
        Member key = member("Definition{AssumeRole}", "servicecatalog");
        assertEquals(new Step("Definition", Into.KEY, "AssumeRole"), key.steps().get(0));
        Matcher entry = key.queryKeys().matcher("Definition.entry.3.value");
        assertTrue(entry.matches());
        assertEquals("Definition.entry.3", entry.group("key0"));
        assertFalse(key.queryKeys().matcher("Definition.entry.3.key").matches());
    }

    /**
     * A map of lists is read value by value, then element by element: the step after the member's own steps into the
     * value it reached, so it names no member.
     */
    @Test
    void aMapOfListsIsReadEachElementOfEachValue() {
        Member actions = member("Actions{}[].RoleArn", "appconfig");
        assertEquals(List.of(new Step("Actions", Into.MAP, null), new Step(null, Into.LIST, ""),
                new Step("RoleArn", Into.NONE, null)), actions.steps());
        assertTrue(actions.queryKeys().matcher("Actions.entry.1.value.member.2.RoleArn").matches());
        assertFalse(actions.queryKeys().matcher("Actions.entry.1.value.RoleArn").matches());
        assertEquals(List.of(new Step("Grid", Into.LIST, ""), new Step(null, Into.LIST, "")),
                PassedRoleMembers.steps("Grid[][]"));
    }

    @Test
    void aMalformedTableFailsToLoad() {
        String passing = "\"passing\":{\"action\":\"iam:PassRole\",\"serviceKey\":\"iam:PassedToService\"},";
        String roleArn = "\"operations\":{\"a:B\":{\"passedTo\":[],\"roles\":[{\"member\":\"RoleArn\"}]}}";
        // Each table is malformed in one way alone, so each is refused by the check it is written for.
        assertRefused("carries no operations", "{" + passing + "\"operations\":{}}");
        assertRefused("says nothing usable for a:B", "{" + passing + "\"operations\":{\"a:B\":{\"passedTo\":[]}}}");
        assertRefused("which is no member path",
                "{" + passing + "\"operations\":{\"a:B\":{\"passedTo\":[],\"roles\":[{\"member\":\"A..B\"}]}}}");
        assertRefused("gives no action passing a role", "{" + roleArn + "}");
        assertRefused("gives no action passing a role",
                "{\"passing\":{\"action\":\"PassRole\",\"serviceKey\":\"iam:PassedToService\"}," + roleArn + "}");
        assertDoesNotThrow(() -> parse("{" + passing + roleArn + "}"));
    }

    private static void assertRefused(String reason, String document) {
        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> parse(document));
        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
    }

    /**
     * The action passing a role and the key naming the service it is passed to are the Service Reference's: the one
     * context key its operations' authorized actions carry, iam:PassedToService, on the one action carrying it.
     */
    @Test
    void theTableGivesTheActionPassingARoleAndTheKeyNamingItsService() {
        assertEquals(new PassedRoleMembers.Passing("iam:PassRole", "iam:PassedToService"), PassedRoleMembers.passing());
        assertEquals("iam:PassRole", PassedRoles.action());
        assertEquals("iam:PassedToService", PassedRoles.passedToServiceKey());
    }

    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableIsReadFromAJsonBody() {
        return PassedRoleMembers.table().members().entrySet().stream()
                .flatMap(operation -> operation.getValue().stream().filter(member -> member.in() == null)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.path(),
                                () -> assertEquals(List.of(expected(member)), PassedRoles.of(operation.getKey(),
                                        json(body(member).toString()), LOOKUPS)))));
    }

    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableAQueryRequestCanCarryIsReadFromItsForm() {
        return PassedRoleMembers.table().members().entrySet().stream()
                .flatMap(operation -> operation.getValue().stream()
                        .filter(member -> member.queryKeys() != null)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.path(),
                                () -> assertEquals(List.of(expected(member)),
                                        PassedRoles.of(operation.getKey(), form(formOf(member, value(member))),
                                                LOOKUPS)))));
    }

    @TestFactory
    Stream<DynamicTest> everyMemberOfTheTableCarriedOutsideTheBodyIsReadFromThereAlone() {
        return PassedRoleMembers.table().members().entrySet().stream()
                .flatMap(operation -> operation.getValue().stream().filter(member -> member.in() != null)
                        .map(member -> DynamicTest.dynamicTest(operation.getKey() + " " + member.in(), () -> {
                            assertEquals(List.of(expected(member)), located(member, value(member)));
                            assertEquals(List.of(), located(member, "arn:aws:s3:::bucket"));
                            // The body names no role of the operation's, whatever it holds under the member's name.
                            assertEquals(List.of(), PassedRoles.of(operation.getKey(),
                                    json(body(member).toString()), LOOKUPS));
                        })));
    }

    @Test
    void aRoleIsReadFromAHeaderAndAMalformedPlaceIsRefused() throws Exception {
        Member header = locatedMember("^x-role-arn");
        assertEquals(List.of(new PassedRole(ROLE, "svc.amazonaws.com")), located(header, ROLE));
        assertThrows(IllegalStateException.class, () -> locatedMember("x-role-arn"));
    }

    private static Member locatedMember(String in) throws Exception {
        return parse("{\"passing\":{\"action\":\"iam:PassRole\",\"serviceKey\":\"iam:PassedToService\"},"
                + "\"operations\":{\"a:B\":{\"passedTo\":[\"svc\"],\"roles\":[{\"member\":\"RoleArn\",\"passedTo\":\"svc\","
                + "\"in\":\"" + in + "\"}]}}}").members().get("a:B").getFirst();
    }

    /** The roles a request naming {@code value} where the member is carried, in its path, query or a header, passes. */
    private static List<PassedRole> located(Member member, String value) {
        String name = member.in().replaceAll("[{}?^]", "");
        ContainerRequestContext request = json("{}");
        UriInfo uri = mock(UriInfo.class);
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        when(request.getUriInfo()).thenReturn(uri);
        when(uri.getQueryParameters()).thenReturn(query);
        if (member.in().startsWith("?")) {
            query.putSingle(name, value);
        } else if (member.in().startsWith("^")) {
            when(request.getHeaderString(name)).thenReturn(value);
        }
        return PassedRoles.fromLocation(List.of(member), request,
                member.in().startsWith("{") ? Map.of(name, value) : Map.of(), LOOKUPS);
    }

    @TestFactory
    Stream<DynamicTest> aMemberHoldingSomethingOtherThanARolePassesNothing() {
        return PassedRoleMembers.table().members().entrySet().stream()
                .flatMap(operation -> operation.getValue().stream().map(member -> DynamicTest.dynamicTest(
                        operation.getKey() + " " + member.path(), () -> assertEquals(List.of(),
                                PassedRoles.of(operation.getKey(),
                                        json(body(member, "arn:aws:s3:::bucket").toString()), LOOKUPS)))));
    }

    /**
     * The role a request names at the member: a JSON document naming it where the member holds one, the instance
     * profile, instance, launch template or task definition holding it where the member names one, by name where the
     * member takes one, else by ARN.
     */
    private static String value(Member member) {
        if (!member.document().isEmpty()) {
            // A JSON document naming the role at its first key.
            PassedRoleMembers.DocumentKey key = member.document().getFirst();
            return nest(key.steps(), StringNode.valueOf(key.byName() ? NAMED : ROLE)).toString();
        }
        if (member.instanceProfile()) {
            return PROFILE;
        }
        if (member.taskDefinition() != null) {
            return TASK_DEFINITION;
        }
        if (member.runbook() != null) {
            return RUNBOOK;
        }
        if (member.instance()) {
            return INSTANCE;
        }
        if (member.launchTemplate() != null) {
            return LAUNCH_TEMPLATE;
        }
        return member.byName() ? NAMED : ROLE;
    }

    private static PassedRole expected(Member member) {
        if (member.pipeline() != null) {
            return new PassedRole(ROLE, ServicePrincipals.of(member.pipeline().sources().get(pipelineSource(member))));
        }
        boolean byName = member.document().isEmpty() ? member.byName() : member.document().getFirst().byName();
        boolean held = member.instanceProfile() || member.taskDefinition() != null || member.runbook() != null
                || member.instance() || member.launchTemplate() != null;
        return new PassedRole(byName && !held ? HELD : ROLE,
                member.passedTo() == null ? null : ServicePrincipals.of(member.passedTo()));
    }

    /** The source type a pipeline configuration is built with: the first the table gives a service. */
    private static String pipelineSource(Member member) {
        return member.pipeline().sources().keySet().stream().sorted().findFirst().orElseThrow();
    }

    private static JsonNode body(Member member) {
        return body(member, value(member));
    }

    private static JsonNode body(Member member, String value) {
        if (member.pipeline() != null) {
            // A pipeline configuration whose source names the role at the first of its parameters naming one.
            ObjectNode configuration = MAPPER.createObjectNode();
            ObjectNode at = configuration.putObject("pipeline").putObject("source").putObject(pipelineSource(member));
            List<Step> parameter = member.pipeline().sourceRoles().getFirst();
            for (Step step : parameter.subList(0, parameter.size() - 1)) {
                at = at.putObject(step.name());
            }
            at.put(parameter.getLast().name(), value);
            value = configuration.toString();
        }
        if (member.openApi() != null) {
            // An OpenAPI definition whose one operation's first role-naming extension names the role.
            Map.Entry<String, String> extension = member.openApi().operation().entrySet().iterator().next();
            ObjectNode definition = MAPPER.createObjectNode();
            definition.putObject("paths").putObject("/things").putObject("get").putObject(extension.getKey())
                    .put(extension.getValue(), value);
            if (member.payload()) {
                return definition;
            }
            value = definition.toString();
        }
        if (member.inHolder()) {
            // A member of a structure the request holds is read beside that structure's own members.
            List<Step> steps = member.steps();
            ObjectNode holder = MAPPER.createObjectNode().put(steps.get(steps.size() - 1).name(), value);
            conditions(member).forEach(holder::put);
            return nest(steps.subList(0, steps.size() - 1), holder);
        }
        // A launch template is named by its id, what it leaves out taken from the group the request names.
        PassedRoleMembers.LaunchTemplate template = member.launchTemplate();
        ObjectNode request = (ObjectNode) nest(member.steps(), template == null ? StringNode.valueOf(value)
                : MAPPER.createObjectNode().put(template.id(), value));
        if (template != null && template.appliedTo() != null) {
            request.put(template.appliedTo(), GROUP);
        }
        // Each other member the member's condition names holds one of its values, or the resource it is read from does.
        conditions(member).forEach(request::put);
        return request;
    }

    /** {@code node} at the end of {@code steps}: a list's first element, a map's value or one key's. */
    private static JsonNode nest(List<Step> steps, JsonNode node) {
        for (int i = steps.size() - 1; i >= 0; i--) {
            Step step = steps.get(i);
            JsonNode inner = switch (step.into()) {
                case NONE -> node;
                case LIST -> MAPPER.createArrayNode().add(node);
                case MATCH -> {
                    String[] match = step.key().split("=", 2);
                    yield MAPPER.createArrayNode().add(((ObjectNode) node).put(match[0], match[1]));
                }
                case MAP -> MAPPER.createObjectNode().set("any", node);
                case KEY -> MAPPER.createObjectNode().set(step.key(), node);
            };
            if (step.name() == null) {
                node = inner;
                continue;
            }
            ObjectNode outer = MAPPER.createObjectNode();
            outer.set(step.name(), inner);
            node = outer;
        }
        return node;
    }

    /**
     * The form a Query request names {@code value} at the member in: its parameter, a list's first element in the
     * generic form and a map's first value, with the key parameter of each map entry it takes one key of, and each
     * other member the member's condition names holding one of its values, beside it in the structure holding it for a
     * member of one.
     */
    private static String formOf(Member member, String value) {
        List<String> parts = new ArrayList<>();
        List<String> parameters = new ArrayList<>();
        for (Step step : member.steps()) {
            if (step.name() != null) {
                parts.add(step.name());
            }
            if (step.into() == Into.LIST) {
                parts.add("member.1");
            } else if (step.into() == Into.MAP) {
                parts.add("entry.1.value");
            } else if (step.into() == Into.KEY) {
                parts.add("entry.1");
                parameters.add(String.join(".", parts) + ".key="
                        + URLEncoder.encode(step.key(), StandardCharsets.UTF_8));
                parts.add("value");
            }
        }
        PassedRoleMembers.LaunchTemplate template = member.launchTemplate();
        if (template != null) {
            parts.add(template.id());
            if (template.appliedTo() != null) {
                parameters.add(template.appliedTo() + "=" + GROUP);
            }
        }
        parameters.addFirst(String.join(".", parts) + "=" + URLEncoder.encode(value, StandardCharsets.UTF_8));
        String holder = member.inHolder() ? String.join(".", parts.subList(0, parts.size() - 1)) + "." : "";
        conditions(member).forEach((name, held) -> parameters.add(
                holder + name + "=" + URLEncoder.encode(held, StandardCharsets.UTF_8)));
        return String.join("&", parameters);
    }

    /**
     * The members of the request the member's condition reads, each holding one of its values, or, for a member read
     * beside a resource ({@code heldBy}), the member naming the resource {@link #HOLDS} that value. A member whose
     * resource only its default reads ({@code fallback}) needs none to read the role it names.
     */
    private static Map<String, String> conditions(Member member) {
        Map<String, String> conditions = new LinkedHashMap<>();
        member.when().forEach((name, values) -> conditions.put(name, values.iterator().next()));
        if (member.heldBy() != null && !conditions.isEmpty()) {
            return Map.of(member.heldBy(), HOLDS + conditions.values().iterator().next());
        }
        return conditions;
    }

    private static Member member(String path, String passedTo) {
        String role = passedTo == null ? "{\"member\":\"" + path + "\"}"
                : "{\"member\":\"" + path + "\",\"passedTo\":\"" + passedTo + "\"}";
        try {
            return parse("{\"passing\":{\"action\":\"iam:PassRole\",\"serviceKey\":\"iam:PassedToService\"},"
                    + "\"operations\":{\"a:B\":{\"passedTo\":[],\"roles\":[" + role + "]}}}")
                    .members().get("a:B").get(0);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    private static PassedRoleMembers.Table parse(String document) throws Exception {
        return PassedRoleMembers.parse(new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8)));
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
        when(request.getMediaType()).thenReturn(MediaType.valueOf(mediaType));
        when(request.getEntityStream()).thenAnswer(invocation -> new ByteArrayInputStream(bytes));
        return request;
    }
}

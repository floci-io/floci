package io.floci.aws.services.iam;

import io.floci.aws.core.common.JsonNodes;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import tools.jackson.databind.node.StringNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StoredPolicyFormTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void documentWithoutVersionGetsTheDefault() {
        ObjectNode document = StoredPolicyForm.document(mapper, null, null, List.of());

        assertThat(document.get("Version").stringValue(), equalTo("2008-10-17"));
        assertThat(document.has("Id"), equalTo(false));
        assertThat(document.get("Statement").isArray(), equalTo(true));
    }

    @Test
    void documentKeepsVersionAndIdAndStatementOrder() {
        ObjectNode first = mapper.createObjectNode().put("Sid", "one");
        ObjectNode second = mapper.createObjectNode().put("Sid", "two");

        ObjectNode document = StoredPolicyForm.document(mapper, StringNode.valueOf("2012-10-17"),
                StringNode.valueOf("policy-id"), List.of(first, second));

        assertThat(names(document), contains("Version", "Id", "Statement"));
        assertThat(document.get("Version").stringValue(), equalTo("2012-10-17"));
        assertThat(document.get("Id").stringValue(), equalTo("policy-id"));
        assertThat(document.get("Statement").get(0).get("Sid").stringValue(), equalTo("one"));
        assertThat(document.get("Statement").get(1).get("Sid").stringValue(), equalTo("two"));
    }

    @Test
    void statementWritesElementsInAwsOrderAndSkipsMissingOnes() {
        ObjectNode given = mapper.createObjectNode();
        given.put("Condition", "c");
        given.put("Resource", "r");
        given.put("Effect", "Allow");
        given.put("Sid", "s");

        ObjectNode kept = StoredPolicyForm.statement(mapper, given, (name, value) -> value);

        assertThat(names(kept), contains("Sid", "Effect", "Resource", "Condition"));
    }

    /** The policy grammar's blocks are read from its rules, as the IAM User Guide writes them. */
    @Test
    void theGrammarsBlocksNameTheirElementsInItsOrder() {
        assertThat(StoredPolicyForm.blockElements("resource"), contains("Resource", "NotResource"));
        assertThat(StoredPolicyForm.blockElements("principal"), contains("Principal", "NotPrincipal"));
        assertThat(StoredPolicyForm.blockElement("statement"), equalTo("Statement"));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.blockElement("resource"));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.blockElements("missing"));
    }

    @Test
    void effectCapitalizesAnyCase() {
        assertThat(StoredPolicyForm.effect(StringNode.valueOf("aLLoW"), IllegalStateException::new), equalTo("Allow"));
        assertThat(StoredPolicyForm.effect(StringNode.valueOf("DENY"), IllegalStateException::new), equalTo("Deny"));
    }

    @Test
    void effectThrowsTheGivenRefusal() {
        JsonNode number = mapper.getNodeFactory().numberNode(1);
        JsonNode missing = mapper.createObjectNode().path("Effect");

        assertThrows(IllegalArgumentException.class,
                () -> StoredPolicyForm.effect(StringNode.valueOf("Maybe"), IllegalArgumentException::new));
        assertThrows(IllegalArgumentException.class,
                () -> StoredPolicyForm.effect(number, IllegalArgumentException::new));
        assertThrows(IllegalArgumentException.class,
                () -> StoredPolicyForm.effect(missing, IllegalArgumentException::new));
    }

    @Test
    void accountAsRootNamesOnlyAnAccountId() {
        assertThat(StoredPolicyForm.accountAsRoot("aws-cn", "123456789012"),
                equalTo("arn:aws-cn:iam::123456789012:root"));
        assertThat(StoredPolicyForm.accountAsRoot("aws", "arn:aws:iam::123456789012:root"),
                equalTo("arn:aws:iam::123456789012:root"));
        assertThat(StoredPolicyForm.accountAsRoot("aws", "*"), equalTo("*"));
    }

    @Test
    void oneOrManyWritesOneValueAsStringAndSeveralAsArray() {
        JsonNode one = StoredPolicyForm.oneOrMany(mapper, List.of("a"));
        JsonNode two = StoredPolicyForm.oneOrMany(mapper, List.of("a", "b"));

        assertThat(one.isString(), equalTo(true));
        assertThat(one.stringValue(), equalTo("a"));
        assertThat(two.isArray(), equalTo(true));
        assertThat(two.size(), equalTo(2));
        assertThat(two.get(1).stringValue(), equalTo("b"));
    }

    @Test
    void inHashMapOrderFollowsTheHashMapNotTheInsertion() {
        Map<String, JsonNode> entries = new LinkedHashMap<>();
        entries.put("b", StringNode.valueOf("1"));
        entries.put("a", StringNode.valueOf("2"));

        assertThat(names(StoredPolicyForm.inHashMapOrder(mapper, entries)), contains("a", "b"));
    }

    @Test
    void inHashMapOrderKeepsInsertionOrderForKeysInOneBucket() {
        Map<String, JsonNode> entries = new LinkedHashMap<>();
        entries.put("BB", StringNode.valueOf("1"));
        entries.put("Aa", StringNode.valueOf("2"));

        assertThat(names(StoredPolicyForm.inHashMapOrder(mapper, entries)), contains("BB", "Aa"));

        Map<String, JsonNode> reversed = new LinkedHashMap<>();
        reversed.put("Aa", StringNode.valueOf("2"));
        reversed.put("BB", StringNode.valueOf("1"));

        assertThat(names(StoredPolicyForm.inHashMapOrder(mapper, reversed)), contains("Aa", "BB"));
    }

    @Test
    void readerKeepingDecimalScaleKeepsTrailingZeros() {
        JsonNode read = StoredPolicyForm.readerKeepingDecimalScale(mapper).readTree("{\"n\":1.50}");

        assertThat(JsonNodes.asText(read.get("n")), equalTo("1.50"));
    }

    @Test
    void compactWritesWithoutWhitespace() {
        ObjectNode node = mapper.createObjectNode().put("a", 1);

        assertThat(StoredPolicyForm.compact(mapper, node), equalTo("{\"a\":1}"));
    }

    @Test
    void principalTypesAreTheOnesThePolicyGrammarGives() {
        assertThat(StoredPolicyForm.principalTypes(), containsInAnyOrder("AWS", "Federated", "Service", "CanonicalUser"));
    }

    @Test
    void principalTypesFileWithoutTypesIsRefused() {
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.principalTypes(mapper.readTree("{}")));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.principalTypes(
                mapper.readTree("{\"principalTypes\":[\"AWS\",1]}")));
    }

    @Test
    void aRoleOrUserArnIsResolvedWhenAPolicyIsSaved() {
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:iam::111122223333:role/app"), equalTo(true));
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:iam::111122223333:role/team/app"), equalTo(true));
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:iam::111122223333:user/alice"), equalTo(true));
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws-cn:iam::111122223333:user/alice"), equalTo(true));
    }

    @Test
    void aPrincipalNamingNoOneRoleOrUserIsNotResolved() {
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:iam::111122223333:root"), equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave("111122223333"), equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave("*"), equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave(null), equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:iam::111122223333:role/app-*"), equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave("arn:aws:sts::111122223333:assumed-role/app/session"),
                equalTo(false));
        assertThat(StoredPolicyForm.resolvedOnSave(
                "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE"), equalTo(false));
    }

    /**
     * The id of an origin access identity is read from the principal the CloudFront Developer Guide gives one in, in
     * any partition, and a principal that is not one, or names a pattern of them, names none.
     */
    @Test
    void anOriginAccessIdentityIsReadFromThePrincipalTheCloudFrontGuideGivesOneIn() {
        assertThat(StoredPolicyForm.originAccessIdentity(
                "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE"),
                equalTo(Optional.of("E2EXAMPLE")));
        assertThat(StoredPolicyForm.originAccessIdentity(
                "arn:aws-cn:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE"),
                equalTo(Optional.of("E2EXAMPLE")));
        assertThat(StoredPolicyForm.originAccessIdentity(
                "arn:aws:iam::111122223333:user/CloudFront Origin Access Identity E2EXAMPLE"),
                equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentity(
                "arn:aws:iam::cloudfront:user/CloudFront Origin Access Identity *"), equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentity("arn:aws:iam::111122223333:role/app"),
                equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentity("*"), equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentity(null), equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentityPrincipal("aws-us-gov", "E2EXAMPLE"),
                equalTo("arn:aws-us-gov:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE"));
    }

    /** An origin access identity read in a partition is one its principal names in that partition, and no other. */
    @Test
    void anOriginAccessIdentityReadInAPartitionIsOneNamedInThatPartition() {
        String principal = "arn:%s:iam::cloudfront:user/CloudFront Origin Access Identity E2EXAMPLE";
        assertThat(StoredPolicyForm.originAccessIdentity("aws", principal.formatted("aws")),
                equalTo(Optional.of("E2EXAMPLE")));
        assertThat(StoredPolicyForm.originAccessIdentity("aws-cn", principal.formatted("aws-cn")),
                equalTo(Optional.of("E2EXAMPLE")));
        assertThat(StoredPolicyForm.originAccessIdentity("aws", principal.formatted("aws-cn")),
                equalTo(Optional.empty()));
        assertThat(StoredPolicyForm.originAccessIdentity("aws", "arn:aws:iam::111122223333:role/app"),
                equalTo(Optional.empty()));
    }

    @Test
    void anOriginAccessIdentityFormNamesTheVariableOfItsId() {
        assertThat(StoredPolicyForm.originAccessIdentityForm(mapper.readTree(
                "{\"originAccessIdentity\":{\"principal\":\"arn:${Partition}:iam::x:user/${Id}\",\"id\":\"Id\"}}")),
                equalTo(new StoredPolicyForm.OriginAccessIdentityForm("arn:${Partition}:iam::x:user/${Id}", "Id")));
        assertThrows(IllegalStateException.class,
                () -> StoredPolicyForm.originAccessIdentityForm(mapper.readTree("{}")));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.originAccessIdentityForm(mapper.readTree(
                "{\"originAccessIdentity\":{\"principal\":\"arn:${Partition}:iam::x:user/${Id}\",\"id\":\"Name\"}}")));
    }

    @Test
    void resolvedTypesAreIamResourceTypes() {
        assertThat(StoredPolicyForm.resolvedTypes(mapper.readTree("{\"resolvedOnSave\":[\"role\",\"user\"]}")),
                containsInAnyOrder("role", "user"));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.resolvedTypes(mapper.readTree("{}")));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.resolvedTypes(
                mapper.readTree("{\"resolvedOnSave\":[\"rolle\"]}")));
    }

    @Test
    void aGroupArnIsNeverAPrincipal() {
        assertThat(StoredPolicyForm.neverPrincipal("arn:aws:iam::111122223333:group/readers"), equalTo(true));
        assertThat(StoredPolicyForm.neverPrincipal("arn:aws:iam::111122223333:group/team/readers"), equalTo(true));
        assertThat(StoredPolicyForm.neverPrincipal("arn:aws:iam::111122223333:user/alice"), equalTo(false));
        assertThat(StoredPolicyForm.neverPrincipal("arn:aws:iam::111122223333:role/app"), equalTo(false));
        assertThat(StoredPolicyForm.neverPrincipal("arn:aws:iam::111122223333:root"), equalTo(false));
        assertThat(StoredPolicyForm.neverPrincipal("111122223333"), equalTo(false));
        assertThat(StoredPolicyForm.neverPrincipal("*"), equalTo(false));
    }

    @Test
    void neverTypesAreIamResourceTypes() {
        assertThat(StoredPolicyForm.neverTypes(mapper.readTree("{\"neverPrincipals\":[\"group\"]}")),
                containsInAnyOrder("group"));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.neverTypes(mapper.readTree("{}")));
        assertThrows(IllegalStateException.class, () -> StoredPolicyForm.neverTypes(
                mapper.readTree("{\"neverPrincipals\":[\"gruop\"]}")));
    }

    private static List<String> names(ObjectNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().forEach(names::add);
        return names;
    }
}

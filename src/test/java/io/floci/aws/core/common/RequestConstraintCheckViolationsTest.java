package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The collecting walk: every violation at once, worded as Smithy words them. */
class RequestConstraintCheckViolationsTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static final String MODEL = """
            {"operations": {"Put": "PutInput", "Blobby": "BlobbyInput", "Listy": "ListyInput", "Mappy": "MappyInput",
                            "Loop": "LoopInput", "Raw": "RawInput", "Bounded": "BoundedInput", "Paged": "PagedInput",
                            "Listed": "ListedInput", "Paired": "PairedInput", "Upload": "UploadInput",
                            "Tagged": "TaggedInput"},
             "shapes": {
               "PutInput": {"type": "structure", "required": ["Name", "Inner"],
                            "members": {"Name": "Name", "Inner": "Inner", "Kind": "Kind", "Count": "Count",
                                        "Ratio": "Ratio", "Flag": "Flag", "Secret": "Secret", "Wide": "Wide",
                                        "Tags": "Tags", "Names": "Names", "Pairs": "Pairs"}},
               "Inner": {"type": "structure", "required": ["Leaf"], "members": {"Leaf": "Name", "Other": "Name"}},
               "Name": {"type": "string", "min": 2, "max": 5, "pattern": "[a-z]+"},
               "Kind": {"type": "string", "enum": ["B", "A"]},
               "Count": {"type": "integer", "min": 1, "max": 900},
               "Wide": {"type": "long", "min": 1},
               "Ratio": {"type": "double", "min": 0, "max": 1},
               "Flag": {"type": "boolean"},
               "Secret": {"type": "string", "min": 6, "sensitive": true},
               "Tags": {"type": "map", "min": 0, "max": 2, "key": "TagKey", "value": "TagValue"},
               "TagKey": {"type": "string", "min": 1, "max": 3, "pattern": "[a-z]+"},
               "TagValue": {"type": "string", "min": 0, "max": 4, "pattern": "[a-z]*"},
               "Names": {"type": "list", "min": 1, "max": 2, "member": "Name"},
               "Pairs": {"type": "list", "member": "Flag"},
               "Longs": {"type": "list", "member": "Wide"},
               "BoundedInput": {"type": "structure", "members": {"Longs": "Longs"}},
               "BlobbyInput": {"type": "structure", "members": {"Data": "Stamp"}},
               "Stamp": {"type": "timestamp"},
               "Data": {"type": "blob"},
               "Secrets": {"type": "blob", "sensitive": true},
               "RawInput": {"type": "structure", "required": ["Data", "Key", "Secret"],
                            "members": {"Data": "Data", "Key": "Secrets", "Secret": "Secret"}},
               "ListyInput": {"type": "structure", "members": {"Items": "Items"}},
               "UploadInput": {"type": "structure", "required": ["File"], "members": {"File": "Upload"}},
               "Upload": {"type": "structure", "required": ["Body", "Name"], "members": {"Name": "Name"}},
               "PagedInput": {"type": "structure", "members": {"Data": "Stamp", "Count": "Count"}},
               "ListedInput": {"type": "structure", "members": {"Few": "Few"}},
               "Few": {"type": "list", "min": 1, "max": 2, "member": "Inner"},
               "PairedInput": {"type": "structure", "members": {"Few": "Few", "Docs": "Docs"}},
               "Docs": {"type": "list", "min": 1, "max": 2, "member": "Inner"},
               "Items": {"type": "list", "member": "Inner"},
               "MappyInput": {"type": "structure", "members": {"Marks": "Marks"}},
               "Marks": {"type": "map", "key": "Name", "value": "Inner"},
               "TaggedInput": {"type": "structure", "members": {"TagSets": "TagSets"}},
               "TagSets": {"type": "list", "min": 0, "max": 2, "member": "Tags"},
               "LoopInput": {"type": "structure", "members": {"Self": "LoopInput", "Name": "Name"}}
             }}
            """;

    private static final RequestConstraintCheck CHECK =
            check(new RequestConstraintCheck.ViolationOrder(true, true, true), null, null);
    private static final RequestConstraintCheck STANDARD =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, null, null);
    private static final RequestConstraintCheck PATTERN_FIRST =
            check(new RequestConstraintCheck.ViolationOrder(true, false, true), null, null);
    private static final RequestConstraintCheck HASH_ORDER =
            check(new RequestConstraintCheck.ViolationOrder(false, true, true), null, null);
    private static final RequestConstraintCheck QUOTED =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, (shapeName, value) -> shapeName + value, null);
    private static final RequestConstraintCheck WITHOUT_VALUES =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, null, SmithyValidationErrors.Violations.WITHOUT_VALUES);
    private static final RequestConstraintCheck QUOTED_WITHOUT_VALUES =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, (shapeName, value) -> shapeName + value,
                    SmithyValidationErrors.Violations.WITHOUT_VALUES);
    private static final RequestConstraintCheck ALWAYS_QUOTED =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, null, SmithyValidationErrors.Violations.QUOTED);
    /** Quotes {@code Few} and leaves {@code Docs}, a list of the same structures, unquoted. */
    private static final RequestConstraintCheck QUOTES_FEW =
            check(RequestConstraintCheck.ViolationOrder.STANDARD, new RequestConstraintCheck.StructureText() {
                @Override
                public String text(String shapeName, JsonNode value) {
                    return shapeName + value;
                }

                @Override
                public boolean quotes(String listShapeName) {
                    return "Few".equals(listShapeName);
                }
            }, SmithyValidationErrors.Violations.WITHOUT_VALUES);

    private static final String REQUIRED_OK = "\"Name\": \"abc\", \"Inner\": {\"Leaf\": \"abc\"}";

    /** The check of {@code MODEL} with the shared messages; only the order, the structure text and the form vary. */
    private static RequestConstraintCheck check(RequestConstraintCheck.ViolationOrder order,
                                                RequestConstraintCheck.StructureText structureText,
                                                SmithyValidationErrors.Violations form) {
        return RequestConstraintCheck.of(json(MODEL), RequestConstraintCheck.standardMessages("InvalidInputException"),
                order, structureText, form);
    }

    @Test
    void emptyRequestReportsEveryRequiredMemberInModelOrder() {
        assertEquals(List.of(
                "Value null at 'name' failed to satisfy constraint: Member must not be null",
                "Value null at 'inner' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Put", json("{}")));
    }

    @Test
    void nullAndMissingRequestsAreEmptyStructures() {
        List<String> expected = CHECK.violations("Put", json("{}"));

        assertEquals(expected, CHECK.violations("Put", null));
        assertEquals(expected, CHECK.violations("Put", json("null")));
    }

    @Test
    void jsonNullMemberIsAbsentAndUnknownMembersAreIgnored() {
        assertEquals(List.of("Value null at 'inner' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Put", json("{\"Name\": \"abc\", \"Inner\": null, \"Kind\": null, \"Extra\": 1}")));
    }

    @Test
    void aRequiredMemberTheModelLeavesOutIsRefusedOnlyWhenMissing() {
        assertEquals(List.of(
                "Value null at 'file.name' failed to satisfy constraint: Member must not be null",
                "Value null at 'file.body' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Upload", json("{\"File\": {}}")));
        assertEquals(List.of(),
                CHECK.violations("Upload", json("{\"File\": {\"Name\": \"abc\", \"Body\": \"AAAA\"}}")));
    }

    @Test
    void nestedMemberPathLowerCasesEachFirstLetter() {
        assertEquals(List.of(
                "Value null at 'inner.leaf' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Put", json("{\"Name\": \"abc\", \"Inner\": {}}")));
    }

    @Test
    void stringReportsPatternThenLengthThenEnumEachIndependently() {
        assertEquals(List.of(
                "Value 'A' at 'name' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-z]+",
                "Value 'A' at 'name' failed to satisfy constraint: Member must have length greater than or equal to 2"),
                CHECK.violations("Put", json("{\"Name\": \"A\", \"Inner\": {\"Leaf\": \"abc\"}}")));
        assertEquals(List.of(
                "Value 'abcdef' at 'name' failed to satisfy constraint: Member must have length less than or equal to 5"),
                CHECK.violations("Put", json("{\"Name\": \"abcdef\", \"Inner\": {\"Leaf\": \"abc\"}}")));
    }

    @Test
    void standardOrderReportsLengthBeforePattern() {
        String request = "{\"Name\": \"A\", \"Inner\": {\"Leaf\": \"abc\"}}";
        String length = "Value 'A' at 'name' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 2";
        String pattern = "Value 'A' at 'name' failed to satisfy constraint: "
                + "Member must satisfy regular expression pattern: [a-z]+";

        assertEquals(List.of(length, pattern), STANDARD.violations("Put", json(request)));
        assertEquals(List.of(length, pattern), HASH_ORDER.violations("Put", json(request)));
        assertEquals(List.of(pattern, length), PATTERN_FIRST.violations("Put", json(request)));
        assertEquals(List.of(pattern, length), CHECK.violations("Put", json(request)));
    }

    @Test
    void standardOrderQuotesAMapInRequestOrder() {
        String request = "{" + REQUIRED_OK + ", \"Tags\": {\"b\": \"x\", \"a\": \"y\", \"c\": \"z\"}}";
        String text = "Value '%s' at 'tags' failed to satisfy constraint: Member must have length less than or equal to 2";

        assertEquals(List.of(String.format(text, "{b=x, a=y, c=z}")), STANDARD.violations("Put", json(request)));
        assertEquals(List.of(String.format(text, "{b=x, a=y, c=z}")), PATTERN_FIRST.violations("Put", json(request)));
        assertEquals(List.of(String.format(text, "{a=y, b=x, c=z}")), HASH_ORDER.violations("Put", json(request)));
        assertEquals(List.of(String.format(text, "{a=y, b=x, c=z}")), CHECK.violations("Put", json(request)));
    }

    @Test
    void modeledKeepsOnlyDeclaredMembersThroughStructuresAndListsOfStructures() {
        JsonNode value = json("{\"Items\": [{\"Leaf\": \"a\", \"Extra\": 1}, {\"Other\": \"b\", \"x\": {}}],"
                + " \"Unknown\": true}");

        assertEquals(json("{\"Items\": [{\"Leaf\": \"a\"}, {\"Other\": \"b\"}]}"),
                CHECK.modeled("ListyInput", value));
    }

    @Test
    void modeledCopiesMapsAndScalarsAsTheyAre() {
        JsonNode marks = json("{\"k\": {\"Leaf\": \"a\", \"Extra\": 1}}");

        assertEquals(marks, CHECK.modeled("Marks", marks));
        assertEquals(json("\"text\""), CHECK.modeled("Name", json("\"text\"")));
        assertEquals(json("{\"Name\": \"a\", \"Self\": {\"Name\": \"b\"}}"),
                CHECK.modeled("LoopInput", json("{\"Name\": \"a\", \"Self\": {\"Name\": \"b\", \"z\": 1}, \"y\": 2}")));
    }

    @Test
    void stringLengthCountsCodePoints() {
        String sixEmoji = "\\ud83d\\ude00".repeat(6);

        assertEquals(List.of(), CHECK.violations("Put",
                json("{" + REQUIRED_OK + ", \"Secret\": \"" + sixEmoji + "\"}")));
    }

    @Test
    void enumValuesKeepTheVendoredOrder() {
        assertEquals(List.of(
                "Value 'C' at 'kind' failed to satisfy constraint: Member must satisfy enum value set: [B, A]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Kind\": \"C\"}")));
    }

    @Test
    void nullRuleOfAnElementIsNamedOnlyForANullOneWhereTheServiceSaysSo() {
        RequestConstraintCheck check =
                check(new RequestConstraintCheck.ViolationOrder(true, false, false), null, null);
        String rules = "Member must satisfy constraint: [Member must have length less than or equal to 5, "
                + "Member must have length greater than or equal to 2, "
                + "Member must satisfy regular expression pattern: [a-z]+";

        assertEquals(List.of("Value '[A1]' at 'names' failed to satisfy constraint: " + rules + "]"),
                check.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"A1\"]}")));
        assertEquals(List.of("Value '[ab, null]' at 'names' failed to satisfy constraint: " + rules
                + ", Member must not be null]"),
                check.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"ab\", null]}")));
    }

    @Test
    void nullElementsPassWhereTheServiceSaysSo() {
        RequestConstraintCheck.ViolationOrder passing =
                new RequestConstraintCheck.ViolationOrder(false, false, false, true);
        RequestConstraintCheck check = check(passing, null, null);
        RequestConstraintCheck quoting = check(passing, (shape, value) -> "Inner", null);

        assertEquals(List.of(), check.violations("Put",
                json("{" + REQUIRED_OK + ", \"Names\": [\"ab\", null], \"Tags\": {\"a\": null}}")));
        assertEquals(List.of(), check.violations("Listed", json("{\"Few\": [null]}")));
        assertEquals(List.of(), quoting.violations("Listed", json("{\"Few\": [null]}")));
        assertEquals(List.of("Value '{a=null, b=toolong}' at 'tags' failed to satisfy constraint: "
                + "Map value must satisfy constraint: [Member must have length less than or equal to 4, "
                + "Member must have length greater than or equal to 0, "
                + "Member must satisfy regular expression pattern: [a-z]*]"),
                check.violations("Put",
                        json("{" + REQUIRED_OK + ", \"Tags\": {\"a\": null, \"b\": \"toolong\"}}")));
    }

    @Test
    void sensitiveStringLeavesItsValueOut() {
        assertEquals(List.of(
                "Value at 'secret' failed to satisfy constraint: Member must have length greater than or equal to 6"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Secret\": \"abc\"}")));
    }

    @Test
    void integerAboveMaxAndBelowMinAreRangeViolations() {
        assertEquals(List.of("Value '901' at 'count' failed to satisfy constraint: "
                + "Member must have value less than or equal to 900"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Count\": 901}")));
        assertEquals(List.of("Value '0' at 'count' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Count\": 0}")));
    }

    @Test
    void integerThatDoesNotFitTheTypeIsATypeErrorBeforeAnyBound() {
        AwsException tooBig = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Count\": 99999999999999999999}")));
        AwsException over32Bits = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Count\": 4294967297}")));

        assertEquals("Invalid parameter at 'Count' failed to satisfy constraint: 'Member must be a integer'",
                tooBig.getMessage());
        assertEquals("Invalid parameter at 'Count' failed to satisfy constraint: 'Member must be a integer'",
                over32Bits.getMessage());
    }

    @Test
    void integerWithoutDeclaredBoundThatDoesNotFitTheTypeIsATypeError() {
        AwsException error = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Wide\": 99999999999999999999}")));

        assertEquals("Invalid parameter at 'Wide' failed to satisfy constraint: 'Member must be a long'",
                error.getMessage());
    }

    @Test
    void fractionalNumberWhereIntegerIsModeledIsATypeError() {
        AwsException error = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Count\": 1.5}")));

        assertEquals("Invalid parameter at 'Count' failed to satisfy constraint: 'Member must be a integer'",
                error.getMessage());
    }

    @Test
    void doubleUsesTheNumbersTextAgainstItsBounds() {
        assertEquals(List.of("Value '1.5' at 'ratio' failed to satisfy constraint: "
                + "Member must have value less than or equal to 1"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Ratio\": 1.5}")));
        assertEquals(List.of("Value '-0.5' at 'ratio' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 0"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Ratio\": -0.5}")));
    }

    @Test
    void booleanChecksTheTypeOnly() {
        assertEquals(List.of(), CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Flag\": false}")));
        AwsException error = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Flag\": \"yes\"}")));

        assertEquals("Invalid parameter at 'Flag' failed to satisfy constraint: 'Member must be a boolean'",
                error.getMessage());
    }

    @Test
    void wrongTypeThrowsAtOnceWithTheModelSpelledPath() {
        AwsException structure = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{\"Name\": \"abc\", \"Inner\": \"x\"}")));
        AwsException element = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"abc\", 3]}")));
        AwsException root = assertThrows(AwsException.class, () -> CHECK.violations("Put", json("[]")));

        assertEquals("Invalid parameter at 'Inner' failed to satisfy constraint: 'Member must be a structure'",
                structure.getMessage());
        assertEquals("Invalid parameter at 'Names' failed to satisfy constraint: 'Member must be a string'",
                element.getMessage());
        assertEquals("Invalid parameter at '' failed to satisfy constraint: 'Member must be a structure'",
                root.getMessage());
    }

    @Test
    void listSizeViolationQuotesTheWholeListAndDropsNullAsText() {
        assertEquals(List.of("Value '[abc, abc, null]' at 'names' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2",
                "Value '[abc, abc, null]' at 'names' failed to satisfy constraint: "
                        + "Member must satisfy constraint: [Member must have length less than or equal to 5, "
                        + "Member must have length greater than or equal to 2, "
                        + "Member must satisfy regular expression pattern: [a-z]+, Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"abc\", \"abc\", null]}")));
    }

    @Test
    void listBelowItsMinimumSizeIsReported() {
        assertEquals(List.of("Value '[]' at 'names' failed to satisfy constraint: "
                + "Member must have length greater than or equal to 1"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": []}")));
    }

    @Test
    void listMemberBreakingItsShapeIsOneViolationForTheWholeList() {
        assertEquals(List.of("Value '[ok, B]' at 'names' failed to satisfy constraint: "
                + "Member must satisfy constraint: [Member must have length less than or equal to 5, "
                + "Member must have length greater than or equal to 2, "
                + "Member must satisfy regular expression pattern: [a-z]+, Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"ok\", \"B\"]}")));
    }

    @Test
    void listOfBooleansWithANullMemberHasOnlyTheNullRule() {
        assertEquals(List.of("Value '[true, null]' at 'pairs' failed to satisfy constraint: "
                + "Member must satisfy constraint: [Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Pairs\": [true, null]}")));
    }

    @Test
    void mapSizeViolationQuotesTheWholeMapInTheOrderOfAHashMapSizedForIt() {
        assertEquals(List.of("Value '{a=y, b=x, c=z}' at 'tags' failed to satisfy constraint: "
                + "Member must have length less than or equal to 2"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Tags\": {\"b\": \"x\", \"a\": \"y\", \"c\": \"z\"}}")));
    }

    @Test
    void mapIsQuotedInTheOrderOfANewHashMapSizedForItsEntryCount() {
        assertEquals(List.of("Value '{ok=v2,  lead=v}' at 'tags' failed to satisfy constraint: "
                + "Map keys must satisfy constraint: [Member must have length less than or equal to 3, "
                + "Member must have length greater than or equal to 1, "
                + "Member must satisfy regular expression pattern: [a-z]+]",
                "Value '{ok=v2,  lead=v}' at 'tags' failed to satisfy constraint: "
                        + "Map value must satisfy constraint: [Member must have length less than or equal to 4, "
                        + "Member must have length greater than or equal to 0, "
                        + "Member must satisfy regular expression pattern: [a-z]*, Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Tags\": {\" lead\": \"v\", \"ok\": \"v2\"}}")));
    }

    @Test
    void mapKeyThenValueViolationsAreOneEachAndOnlyValuesCarryNotNull() {
        assertEquals(List.of(
                "Value '{ k= v}' at 'tags' failed to satisfy constraint: Map keys must satisfy constraint: "
                        + "[Member must have length less than or equal to 3, "
                        + "Member must have length greater than or equal to 1, "
                        + "Member must satisfy regular expression pattern: [a-z]+]",
                "Value '{ k= v}' at 'tags' failed to satisfy constraint: Map value must satisfy constraint: "
                        + "[Member must have length less than or equal to 4, "
                        + "Member must have length greater than or equal to 0, "
                        + "Member must satisfy regular expression pattern: [a-z]*, Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Tags\": {\" k\": \" v\"}}")));
    }

    @Test
    void mapValueThatIsNullIsAValueViolation() {
        assertEquals(List.of(
                "Value '{k=null}' at 'tags' failed to satisfy constraint: Map value must satisfy constraint: "
                        + "[Member must have length less than or equal to 4, "
                        + "Member must have length greater than or equal to 0, "
                        + "Member must satisfy regular expression pattern: [a-z]*, Member must not be null]"),
                CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Tags\": {\"k\": null}}")));
    }

    @Test
    void mapValueOfTheWrongTypeThrowsWithTheKeyInThePath() {
        AwsException error = assertThrows(AwsException.class,
                () -> CHECK.violations("Put", json("{" + REQUIRED_OK + ", \"Tags\": {\"k\": 1}}")));

        assertEquals("Invalid parameter at 'Tags.k' failed to satisfy constraint: 'Member must be a string'",
                error.getMessage());
    }

    @Test
    void everyViolationIsCollectedInMemberOrder() {
        List<String> found = CHECK.violations("Put",
                json("{\"Name\": \"A\", \"Kind\": \"C\", \"Count\": 0, \"Secret\": \"x\"}"));

        assertEquals(List.of(
                "Value 'A' at 'name' failed to satisfy constraint: Member must satisfy regular expression pattern: [a-z]+",
                "Value 'A' at 'name' failed to satisfy constraint: Member must have length greater than or equal to 2",
                "Value null at 'inner' failed to satisfy constraint: Member must not be null",
                "Value 'C' at 'kind' failed to satisfy constraint: Member must satisfy enum value set: [B, A]",
                "Value '0' at 'count' failed to satisfy constraint: Member must have value greater than or equal to 1",
                "Value at 'secret' failed to satisfy constraint: Member must have length greater than or equal to 6"),
                found);
    }

    @Test
    void unknownOperationIsRefused() {
        assertThrows(IllegalArgumentException.class, () -> CHECK.violations("Nope", json("{}")));
    }

    @Test
    void operationHoldingATimestampIsRefusedNamingTheMember() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> CHECK.violations("Blobby", json("{}")));

        assertEquals("Blobby's Data is a timestamp, which this check does not word yet", error.getMessage());
    }

    @Test
    void blobMustBeABinaryValue() {
        ObjectNode request = (ObjectNode) json("{\"Secret\": \"abcdef\"}");
        request.put("Data", new byte[] {1, 2});
        request.put("Key", new byte[] {3});

        assertEquals(List.of(), CHECK.violations("Raw", request));
        request.put("Data", "AQI=");
        AwsException error = assertThrows(AwsException.class, () -> CHECK.violations("Raw", request));
        assertEquals("InvalidInputException", error.getErrorCode());
    }

    @Test
    void missingRequiredMemberReadsInTheFormOfItsOwnShape() {
        assertEquals(List.of(
                "Value null at 'data' failed to satisfy constraint: Member must not be null",
                "Value at 'key' failed to satisfy constraint: Member must not be null",
                "Value at 'secret' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Raw", json("{}")));
    }

    @Test
    void listOfStructuresWordsEachElementsMembersAtItsPositionCountingFromOne() {
        assertEquals(List.of(
                "Value 'A1' at 'items.2.member.leaf' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-z]+",
                "Value null at 'items.3.member.leaf' failed to satisfy constraint: Member must not be null",
                "Value null at 'items.4.member' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Listy", json("{\"Items\": [{\"Leaf\": \"abc\"}, {\"Leaf\": \"A1\"}, {}, null]}")));
    }

    @Test
    void listOfMapsWordsItsSizeAndEachElementAtItsPosition() {
        assertEquals(List.of(), CHECK.violations("Tagged", json("{\"TagSets\": [{\"a\": \"x\"}, {}]}")));
        assertEquals(List.of(
                "Value at 'tagSets' failed to satisfy constraint: Member must have length less than or equal to 2",
                "Value null at 'tagSets.1.member' failed to satisfy constraint: Member must not be null",
                "Value '{a=toolong}' at 'tagSets.3.member' failed to satisfy constraint: "
                        + "Map value must satisfy constraint: [Member must have length less than or equal to 4, "
                        + "Member must have length greater than or equal to 0, "
                        + "Member must satisfy regular expression pattern: [a-z]*, Member must not be null]"),
                CHECK.violations("Tagged", json("{\"TagSets\": [null, {\"a\": \"x\"}, {\"a\": \"toolong\"}]}")));
        assertTrue(CHECK.canWord("Tagged"));
    }

    @Test
    void listOfStructuresWordsItsSizeWithoutQuotingIt() {
        String inner = "{\"Leaf\": \"abc\"}";

        assertEquals(List.of("Value at 'few' failed to satisfy constraint: Member must have length less than or equal to 2"),
                CHECK.violations("Listed", json("{\"Few\": [" + inner + ", " + inner + ", " + inner + "]}")));
        assertEquals(List.of(
                "Value at 'few' failed to satisfy constraint: Member must have length greater than or equal to 1"),
                CHECK.violations("Listed", json("{\"Few\": []}")));
        assertEquals(List.of(), CHECK.violations("Listed", json("{\"Few\": [" + inner + "]}")));
    }

    @Test
    void quotedListOfStructuresQuotesItsSize() {
        String inner = "{\"Leaf\":\"abc\"}";
        String quoted = "Inner" + inner;

        assertEquals(List.of("Value '[" + quoted + ", " + quoted + ", " + quoted + "]' at 'few' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 2"),
                QUOTED.violations("Listed", json("{\"Few\": [" + inner + ", " + inner + ", " + inner + "]}")));
        assertEquals(List.of("Value '[]' at 'few' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1"),
                QUOTED.violations("Listed", json("{\"Few\": []}")));
        assertEquals(List.of(), QUOTED.violations("Listed", json("{\"Few\": [" + inner + "]}")));
    }

    @Test
    void quotedListOfStructuresWithANullElementIsOneViolation() {
        assertEquals(List.of("Value '[Inner{\"Leaf\":\"abc\"}, null]' at 'few' failed to satisfy constraint: "
                        + "Member must satisfy constraint: [Member must not be null]"),
                QUOTED.violations("Listed", json("{\"Few\": [{\"Leaf\": \"abc\"}, null]}")));
    }

    @Test
    void quotedListOfStructuresReportsSizeThenNullThenMembersAtTheirOriginalPosition() {
        String text = "[Inner{\"Leaf\":\"A1\"}, null, Inner{\"Leaf\":\"abc\"}]";

        assertEquals(List.of(
                "Value '" + text + "' at 'few' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2",
                "Value '" + text + "' at 'few' failed to satisfy constraint: "
                        + "Member must satisfy constraint: [Member must not be null]",
                "Value 'A1' at 'few.1.member.leaf' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-z]+"),
                QUOTED.violations("Listed", json("{\"Few\": [{\"Leaf\": \"A1\"}, null, {\"Leaf\": \"abc\"}]}")));
    }

    @Test
    void fixedFormLeavesEveryScalarValueOut() {
        assertEquals(List.of(
                "Value at 'name' failed to satisfy constraint: Member must have length less than or equal to 5",
                "Value at 'kind' failed to satisfy constraint: Member must satisfy enum value set: [B, A]",
                "Value at 'count' failed to satisfy constraint: Member must have value less than or equal to 900"),
                WITHOUT_VALUES.violations("Put", json("{\"Name\": \"abcdef\", \"Inner\": {\"Leaf\": \"abc\"}, "
                        + "\"Kind\": \"C\", \"Count\": 901}")));
    }

    @Test
    void collectionFormLeavesEveryListAndMapValueOut() {
        String request = "{" + REQUIRED_OK + ", \"Names\": [\"abc\", \"def\", \"ghi\"], "
                + "\"Tags\": {\"a\": \"x\", \"b\": \"y\", \"c\": \"z\"}}";
        assertEquals(List.of(
                "Value at 'tags' failed to satisfy constraint: Member must have length less than or equal to 2",
                "Value at 'names' failed to satisfy constraint: Member must have length less than or equal to 2"),
                WITHOUT_VALUES.withCollectionForm(SmithyValidationErrors.Violations.WITHOUT_VALUES)
                        .violations("Put", json(request)));
    }

    @Test
    void fixedFormNamesAMissingRequiredMemberWithoutNull() {
        assertEquals(List.of(
                "Value at 'name' failed to satisfy constraint: Member must not be null",
                "Value at 'inner.leaf' failed to satisfy constraint: Member must not be null"),
                WITHOUT_VALUES.violations("Put", json("{\"Inner\": {}}")));
    }

    @Test
    void fixedFormNamesANullElementOfAListOfStructuresWithoutNull() {
        assertEquals(List.of("Value at 'items.1.member' failed to satisfy constraint: Member must not be null"),
                WITHOUT_VALUES.violations("Listy", json("{\"Items\": [null]}")));
    }

    @Test
    void fixedFormOverridesTheSensitiveFlagOfEachShape() {
        assertEquals(List.of(
                "Value 'abc' at 'secret' failed to satisfy constraint: Member must have length greater than or equal to 6"),
                ALWAYS_QUOTED.violations("Put", json("{" + REQUIRED_OK + ", \"Secret\": \"abc\"}")));
        assertEquals(List.of(
                "Value null at 'data' failed to satisfy constraint: Member must not be null",
                "Value null at 'key' failed to satisfy constraint: Member must not be null",
                "Value null at 'secret' failed to satisfy constraint: Member must not be null"),
                ALWAYS_QUOTED.violations("Raw", json("{}")));
    }

    @Test
    void fixedFormStillQuotesListsAndMapsAsTheirOwnShapesDo() {
        assertEquals(List.of("Value '[abc, abc, abc]' at 'names' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2"),
                WITHOUT_VALUES.violations("Put", json("{" + REQUIRED_OK + ", \"Names\": [\"abc\", \"abc\", \"abc\"]}")));
        assertEquals(List.of("Value '{a=a, b=b, c=c}' at 'tags' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2"),
                WITHOUT_VALUES.violations("Put",
                        json("{" + REQUIRED_OK + ", \"Tags\": {\"a\": \"a\", \"b\": \"b\", \"c\": \"c\"}}")));
    }

    @Test
    void fixedFormQuotesAListOfStructuresWithItsStructureTextButNotItsMembers() {
        String inner = "{\"Leaf\":\"abc\"}";
        String quoted = "Inner" + inner;

        assertEquals(List.of("Value '[" + quoted + ", " + quoted + ", " + quoted + "]' at 'few' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 2"),
                QUOTED_WITHOUT_VALUES.violations("Listed",
                        json("{\"Few\": [" + inner + ", " + inner + ", " + inner + "]}")));
        assertEquals(List.of("Value '[]' at 'few' failed to satisfy constraint: "
                        + "Member must have length greater than or equal to 1"),
                QUOTED_WITHOUT_VALUES.violations("Listed", json("{\"Few\": []}")));
        assertEquals(List.of(
                "Value at 'few.1.member.leaf' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-z]+",
                "Value at 'few.2.member.leaf' failed to satisfy constraint: Member must not be null"),
                QUOTED_WITHOUT_VALUES.violations("Listed", json("{\"Few\": [{\"Leaf\": \"A1\"}, {}]}")));
    }

    @Test
    void fixedFormLeavesAListOfStructuresUnquotedWithoutStructureText() {
        String inner = "{\"Leaf\": \"abc\"}";

        assertEquals(List.of("Value at 'few' failed to satisfy constraint: Member must have length less than or equal to 2"),
                WITHOUT_VALUES.violations("Listed", json("{\"Few\": [" + inner + ", " + inner + ", " + inner + "]}")));
        assertEquals(List.of(
                "Value at 'few' failed to satisfy constraint: Member must have length greater than or equal to 1"),
                WITHOUT_VALUES.violations("Listed", json("{\"Few\": []}")));
    }

    @Test
    void structureTextQuotesOnlyTheListsItChoosesOverTheirMaximum() {
        String inner = "{\"Leaf\":\"abc\"}";
        String quoted = "Inner" + inner;
        String three = "[" + inner + ", " + inner + ", " + inner + "]";

        assertEquals(List.of(
                "Value '[" + quoted + ", " + quoted + ", " + quoted + "]' at 'few' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2",
                "Value at 'docs' failed to satisfy constraint: Member must have length less than or equal to 2"),
                QUOTES_FEW.violations("Paired", json("{\"Few\": " + three + ", \"Docs\": " + three + "}")));
    }

    @Test
    void structureTextQuotesOnlyTheEmptyListsItChooses() {
        assertEquals(List.of(
                "Value '[]' at 'few' failed to satisfy constraint: Member must have length greater than or equal to 1",
                "Value at 'docs' failed to satisfy constraint: Member must have length greater than or equal to 1"),
                QUOTES_FEW.violations("Paired", json("{\"Few\": [], \"Docs\": []}")));
    }

    @Test
    void unquotedListNamesANullElementAtItsElementPath() {
        assertEquals(List.of(
                "Value '[Inner{\"Leaf\":\"abc\"}, null]' at 'few' failed to satisfy constraint: "
                        + "Member must satisfy constraint: [Member must not be null]",
                "Value at 'docs.2.member' failed to satisfy constraint: Member must not be null"),
                QUOTES_FEW.violations("Paired",
                        json("{\"Few\": [{\"Leaf\": \"abc\"}, null], \"Docs\": [{\"Leaf\": \"abc\"}, null]}")));
    }

    @Test
    void quotedAndUnquotedListsStillCheckTheirMembers() {
        String elements = "[{\"Leaf\": \"A1\"}, {}, {\"Leaf\": \"abc\"}]";

        assertEquals(List.of(
                "Value '[Inner{\"Leaf\":\"A1\"}, Inner{}, Inner{\"Leaf\":\"abc\"}]' at 'few' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 2",
                "Value at 'few.1.member.leaf' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-z]+",
                "Value at 'few.2.member.leaf' failed to satisfy constraint: Member must not be null",
                "Value at 'docs' failed to satisfy constraint: Member must have length less than or equal to 2",
                "Value at 'docs.1.member.leaf' failed to satisfy constraint: "
                        + "Member must satisfy regular expression pattern: [a-z]+",
                "Value at 'docs.2.member.leaf' failed to satisfy constraint: Member must not be null"),
                QUOTES_FEW.violations("Paired", json("{\"Few\": " + elements + ", \"Docs\": " + elements + "}")));
    }

    @Test
    void structureTextThatChoosesNoListQuotesEveryList() {
        String inner = "{\"Leaf\":\"abc\"}";
        String text = "[Inner" + inner + ", Inner" + inner + ", Inner" + inner + "]";
        String three = "[" + inner + ", " + inner + ", " + inner + "]";

        assertEquals(List.of(
                "Value '" + text + "' at 'few' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2",
                "Value '" + text + "' at 'docs' failed to satisfy constraint: "
                        + "Member must have length less than or equal to 2"),
                QUOTED.violations("Paired", json("{\"Few\": " + three + ", \"Docs\": " + three + "}")));
    }

    @Test
    void canWordSaysWhetherTheWholeInputCanBeWorded() {
        assertTrue(CHECK.canWord("Listy"));
        assertFalse(CHECK.canWord("Paged"));
        assertFalse(CHECK.canWord("Missing"));
    }

    @Test
    void oneMemberIsWordedBesideAShapeTheWholeWalkRefuses() {
        assertEquals(List.of("Value '901' at 'count' failed to satisfy constraint: "
                + "Member must have value less than or equal to 900"),
                CHECK.violations("Paged", "Count", json("901")));
        assertEquals(List.of(), CHECK.violations("Paged", "Count", json("5")));
        assertEquals(List.of(), CHECK.violations("Paged", "Count", null));
    }

    @Test
    void namedMembersAreCheckedInTheGivenOrderWithAMissingRequiredOne() {
        assertEquals(List.of(
                "Value 'C' at 'kind' failed to satisfy constraint: Member must satisfy enum value set: [B, A]",
                "Value null at 'name' failed to satisfy constraint: Member must not be null"),
                CHECK.violations("Put", List.of("Kind", "Name"), json("{\"Kind\": \"C\"}")));
        assertEquals(List.of("Value 'C' at 'kind' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [B, A]"),
                CHECK.violations("Put", List.of("Kind"), json("{\"Kind\": \"C\", \"Count\": 0}")));
        assertEquals(List.of("Value '0' at 'count' failed to satisfy constraint: "
                + "Member must have value greater than or equal to 1"),
                CHECK.violations("Paged", List.of("Count"), json("{\"Count\": 0}")));
    }

    @Test
    void oneMemberTheInputDoesNotDeclareIsRefused() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> CHECK.violations("Paged", "Missing", json("1")));

        assertEquals("No member Missing in the input of Paged", error.getMessage());
    }

    @Test
    void mapWithStructureValuesIsRefused() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> CHECK.violations("Mappy", json("{}")));

        assertEquals("Mappy's Marks.value is a structure, which this check does not word yet", error.getMessage());
    }

    @Test
    void listOfBoundedNumbersIsRefused() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> CHECK.violations("Bounded", json("{}")));
        assertEquals("Bounded's Longs[] is a long, which this check does not word yet", error.getMessage());
    }

    @Test
    void listOfListsOfStructuresWordsEachMemberAtItsPositionInBoth() {
        RequestConstraintCheck check = RequestConstraintCheck.of(json("""
                {"operations": {"Nested": "NestedInput", "Texts": "TextsInput"},
                 "shapes": {
                   "NestedInput": {"type": "structure", "members": {"Groups": "Groups"}},
                   "Groups": {"type": "list", "member": "Group"},
                   "Group": {"type": "list", "member": "Filter"},
                   "Filter": {"type": "structure", "required": ["Type"], "members": {"Type": "Text"}},
                   "TextsInput": {"type": "structure", "members": {"Rows": "Rows"}},
                   "Rows": {"type": "list", "member": "Row"},
                   "Row": {"type": "list", "member": "Text"},
                   "Text": {"type": "string"}}}
                """), RequestConstraintCheck.standardMessages("InvalidInputException"));

        assertEquals(List.of(), check.violations("Nested", json("{\"Groups\": [[{\"Type\": \"a\"}], []]}")));
        assertEquals(List.of(
                "Value null at 'groups.1.member.2.member.type' failed to satisfy constraint: Member must not be null",
                "Value null at 'groups.2.member' failed to satisfy constraint: Member must not be null"),
                check.violations("Nested", json("{\"Groups\": [[{\"Type\": \"a\"}, {}], null]}")));
        assertThrows(AwsException.class, () -> check.violations("Nested", json("{\"Groups\": [{}]}")));
        assertEquals("Texts's Rows[] is a list, which this check does not word yet",
                assertThrows(IllegalStateException.class, () -> check.violations("Texts", json("{}"))).getMessage());
    }

    @Test
    void listOrMapHoldingASensitiveStringIsRefused() {
        RequestConstraintCheck check = RequestConstraintCheck.of(json("""
                {"operations": {"Listy": "ListyInput", "Mappy": "MappyInput"},
                 "shapes": {
                   "ListyInput": {"type": "structure", "members": {"Tokens": "Tokens"}},
                   "Tokens": {"type": "list", "member": "Token"},
                   "MappyInput": {"type": "structure", "members": {"Marks": "Marks"}},
                   "Marks": {"type": "map", "key": "Plain", "value": "Token"},
                   "Plain": {"type": "string"},
                   "Token": {"type": "string", "sensitive": true}}}
                """), RequestConstraintCheck.standardMessages("InvalidInputException"));

        assertEquals("Listy's Tokens[] is a sensitive string, which this check does not word yet",
                assertThrows(IllegalStateException.class, () -> check.violations("Listy", json("{}"))).getMessage());
        assertEquals("Mappy's Marks.value is a sensitive string, which this check does not word yet",
                assertThrows(IllegalStateException.class, () -> check.violations("Mappy", json("{}"))).getMessage());
    }

    @Test
    void shapeHoldingItselfIsWalkedOnce() {
        assertEquals(List.of(), CHECK.violations("Loop",
                json("{\"Name\": \"abc\", \"Self\": {\"Name\": \"abc\", \"Self\": {}}}")));
    }

    @Test
    void refusalDoesNotAffectCheckOrOtherOperations() {
        CHECK.check("Blobby", json("{}"));
        assertEquals(List.of(), CHECK.violations("Put", json("{" + REQUIRED_OK + "}")));
    }

    private static JsonNode json(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static final String UNION_MODEL = """
            {"operations": {"Pick": "PickInput"},
             "shapes": {
               "PickInput": {"type": "structure", "members": {"Choice": "Choice", "Plain": "Plain"}},
               "Choice": {"type": "structure", "union": true, "members": {"Text": "Word", "Number": "Count"}},
               "Plain": {"type": "structure", "members": {"Text": "Word", "Number": "Count"}},
               "Word": {"type": "string"},
               "Count": {"type": "integer"}}}
            """;

    private static List<String> pick(RequestConstraintCheck.Messages messages, String request) {
        return RequestConstraintCheck.of(json(UNION_MODEL), messages).violations("Pick", json(request));
    }

    @Test
    void aMarkedUnionSetsExactlyOneMember() {
        RequestConstraintCheck.Messages standard = RequestConstraintCheck.standardMessages("ValidationException");

        assertEquals(List.of(), pick(standard, "{\"Choice\": {\"Text\": \"a\", \"Other\": 1}}"));
        AwsException none = assertThrows(AwsException.class, () -> pick(standard, "{\"Choice\": {}}"));
        assertEquals("Invalid parameter at 'Choice' failed to satisfy constraint: 'Member must be a union'",
                none.getMessage());
        assertThrows(AwsException.class, () -> pick(standard, "{\"Choice\": {\"Text\": \"a\", \"Number\": 1}}"));
    }

    @Test
    void aUnionIsWordedAsTheServiceWordsIt() {
        RequestConstraintCheck.Messages own = new RequestConstraintCheck.StandardMessages("ValidationException") {
            @Override
            public AwsException union(String path) {
                return new AwsException("ValidationException", "one of " + path, 400);
            }
        };

        assertEquals("one of Pick.Choice", assertThrows(AwsException.class,
                () -> pick(own, "{\"Choice\": {}}")).getMessage());
    }

    @Test
    void aStructureNotMarkedUnionKeepsAnyNumberOfMembers() {
        RequestConstraintCheck.Messages standard = RequestConstraintCheck.standardMessages("ValidationException");

        assertEquals(List.of(), pick(standard, "{\"Plain\": {}}"));
        assertEquals(List.of(), pick(standard, "{\"Plain\": {\"Text\": \"a\", \"Number\": 1}}"));
    }
}

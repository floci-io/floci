package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.testing.MainSources;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the two halves of what the CloudFormation registry schemas declare and Floci does not
 * implement: the {@code Fn::GetAtt} attributes it does not set, and the writable properties its
 * provisioners never read.
 *
 * <p>A missing attribute is invisible at runtime: {@code resolveGetAttParts} returns the literal
 * {@code "LogicalId.Attr"} when a resource has no such attribute, so a template referencing one
 * receives that string as a value instead of failing. An ignored property is invisible the same
 * way: the template validates and the value goes nowhere. Recording the gaps makes each set a
 * ratchet: closing one deletes a row, and introducing one has to add a row where a reviewer sees it.
 *
 * <p>The schemas are read from {@code schema-surface.tsv}, the part of them this test uses, committed
 * so the check runs on every pull request. {@code make cfn-schema-surface-sync} regenerates it from
 * AWS's published archive and {@code make cfn-schema-surface-verify} compares it, weekly in
 * {@code cfn-schema-drift.yml}.
 *
 * <p>Not a parity assertion. Several rows are attributes Floci cannot set because it does not
 * emulate the underlying behaviour, and each carries the reason. The property rows are generated:
 * {@code make cfn-property-gaps-sync} adds a row, as {@code accepted and ignored}, for each writable
 * property the scan finds no read of, keeps the reason a row already has, and deletes the row of a
 * property that is now read.
 *
 * <p>Known limit: a property counts as read when its name appears as a literal in a read call or in
 * a helper's arguments in the type's reachable code, so the scan can credit a property that is not
 * applied. It is a ratchet on what the sources mention, not proof that a value takes effect.
 *
 * <p>The same scan pins {@code drop-policy.tsv}: one row for each writable property that an arm
 * deciding drops (see {@link #DROP_CALLS}) reads, saying what an update that drops it does. Only the
 * presence of a row and the {@code create-only} rows are checked here; the AppSync values
 * are checked against {@code AppSyncCfnProvisioner.dropPolicy} in {@code AppSyncCfnProvisionerTest},
 * and the EC2 values are not checked against the code.
 */
class CfnSchemaCoverageTest {

    private static final Path INVENTORY =
            Path.of("src/test/resources/cloudformation/supported-resource-types.tsv");
    private static final Path GAPS =
            Path.of("src/test/resources/cloudformation/getatt-attribute-gaps.tsv");
    private static final Path PROPERTY_GAPS =
            Path.of("src/main/resources/cloudformation/writable-property-gaps.tsv");
    /** Set by {@code make cfn-property-gaps-sync}, which has this class write {@link #PROPERTY_GAPS}. */
    private static final String SYNC_PROPERTY_GAPS = "cfn.property-gaps.sync";
    private static final String DEFAULT_GAP_REASON = "accepted and ignored";
    private static final Path ROLLBACK_POLICY =
            Path.of("src/main/resources/cloudformation/rollback-policy.tsv");
    private static final int UNCHECKED_ROLLBACK_POLICIES = 35;
    private static final Path REPLACEMENT_POLICY =
            Path.of("src/main/resources/cloudformation/replacement-policy.tsv");
    // These three counts only go down: a type moves to the engine, or its row is read.
    private static final int PROVISIONER_ROWS = 33;
    private static final int INLINE_ROWS = 19;
    private static final int UNCHECKED_ROWS = 70;
    private static final Path CHANGE_EXEMPT =
            Path.of("src/test/resources/cloudformation/change-exempt.tsv");
    private static final Path SCHEMA_SURFACE =
            Path.of("src/test/resources/cloudformation/schema-surface.tsv");
    private static final Path PROVISIONERS = MainSources.packageDir(CfnResourceProvisioner.class);

    /**
     * Inventory types with no registry schema, the same set as {@code TYPES_WITHOUT_SCHEMA} in
     * {@link CfnResourceInventoryTest} plus {@code Custom::DynamoDBReplica}, a {@code Custom::} type
     * with no registry schema. Any other type without a schema file fails the scan by name.
     */
    private static final Set<String> TYPES_WITHOUT_SCHEMA =
            Set.of("AWS::CDK::Metadata", "Custom::DynamoDBReplica");

    private static final Pattern PUT_ATTRIBUTE =
            Pattern.compile("getAttributes\\(\\)\\.put\\(\\s*\"([^\"]+)\"");
    /** {@code private static final String TOPIC = "AWS::SNS::Topic";} */
    private static final Pattern TYPE_CONSTANT =
            Pattern.compile("String\\s+(\\w+)\\s*=\\s*\"(AWS::[^\"]+)\"");
    /** A method declared at class level, captured so its body can be walked. */
    private static final Pattern METHOD_DECLARATION = Pattern.compile(
            "\\n    (?:public|private|protected)[^\\n=;]*?\\b(\\w+)\\s*\\([^)]*\\)\\s*\\{");
    private static final Pattern METHOD_CALL = Pattern.compile("\\b(\\w+)\\s*\\(");
    /** A call on the class itself: not {@code other.method(}, which may be a same-named method elsewhere. */
    private static final Pattern OWN_METHOD_CALL = Pattern.compile("(?<![\\w.])(\\w+)\\s*\\(");
    private static final Pattern RESOURCE_TYPE_SWITCH =
            Pattern.compile("switch\\s*\\(\\s*\\w+\\.getResourceType\\(\\)\\s*\\)\\s*\\{");
    /**
     * A property name given as a string literal to a call that reads it: {@code props.get("X")},
     * {@code has}/{@code hasNonNull}/{@code path}, any {@code ProvisionContext} {@code resolve*}
     * method ({@code ctx.resolveOptional(props, "X")}), or a helper of the provisioner handed a
     * node first, whose literal arguments are names ({@code parseIntProp(props, "MinSize",
     * ctx, 0)}, {@code putResolvedText(req, "state", props, "State", ctx)}). A name, or a list of
     * names, held in a {@code static final} constant of the class is substituted first, see
     * {@link #inlineConstants}. Names listed in a {@link #PROPERTY_LOOP} count too: a property the
     * loop rejects is handled, not silently ignored.
     */
    private static final Pattern PROPERTY_READ = Pattern.compile(
            "\\b(?:resolve\\w*|has|hasNonNull|get|path)\\("
                    + "\\s*(?:[\\w.]+(?:\\([^()]*\\))?\\s*,\\s*)?\"(\\w+)\"");
    /** A call of a lowercase-named helper whose first argument is a node or variable, not a literal. */
    private static final Pattern PROPERTY_HELPER_CALL = Pattern.compile(
            "\\b[a-z]\\w*\\((?=\\s*[\\w.]+(?:\\([^()]*\\))?\\s*,)");
    /** {@code for (String name : List.of("BatchSize", "FilterCriteria")) { ... props.has(name) ... }} */
    private static final Pattern PROPERTY_LOOP = Pattern.compile(
            "for\\s*\\(\\s*String\\s+\\w+\\s*:\\s*(?:List|Set)\\.of\\(([^)]*)\\)");
    private static final Pattern STRING_LITERAL = Pattern.compile("\"(\\w+)\"");
    /** {@code private static final String API_ID = "ApiId";} */
    private static final Pattern NAME_CONSTANT =
            Pattern.compile("static\\s+final\\s+String\\s+([A-Z][A-Z0-9_]*)\\s*=\\s*(\"[A-Za-z0-9]+\")\\s*;");
    /**
     * {@code private static final List<String> SCALAR_ATTRIBUTES = List.of("DelaySeconds", ...);}
     * A list the class itself names {@code UNSUPPORTED} or {@code NOT_STORED} is a list of properties
     * it warns about and drops, so it is not read credit.
     */
    private static final Pattern NAME_LIST_CONSTANT = Pattern.compile(
            "static\\s+final\\s+(?:List|Set)<String>\\s+"
                    + "((?![A-Z0-9_]*(?:UNSUPPORTED|NOT_STORED))[A-Z][A-Z0-9_]*)\\s*=\\s*"
                    + "((?:List|Set)\\.of\\([^;]*\\))\\s*;");
    /** {@code static final Map<String, String> DEFAULTS = Map.of("A", "1", ...);}, whose keys are names. */
    private static final Pattern NAME_MAP_CONSTANT = Pattern.compile(
            "static\\s+final\\s+Map<String, String>\\s+([A-Z][A-Z0-9_]*)\\s*=\\s*Map\\.of\\(([^;]*)\\)\\s*;");
    private static final Pattern MAP_ENTRY = Pattern.compile("(\"\\w+\")\\s*,\\s*\"[^\"]*\"");
    /**
     * Properties read by a helper class outside the provisioner source, credited to every type whose
     * reachable code calls the helper. Explicit on purpose: a row must never say "read elsewhere".
     * {@code OpenApiDocuments.resolve} reads {@code Body} and {@code BodyS3Location}, and
     * {@code ProvisionContext.resolvePolicyDocument} reads {@code PolicyDocument}. The Amazon MWAA API's
     * {@code CreateEnvironmentRequest} reads the create-only settings, which no update sends.
     */
    private static final Map<String, Set<String>> HELPER_READS = Map.of(
            "CreateEnvironmentRequest.class", Set.of("KmsKey", "EndpointManagement"),
            "OpenApiDocuments.resolve(", Set.of("Body", "BodyS3Location"),
            "ctx.resolvePolicyDocument(", Set.of("PolicyDocument"));
    /**
     * Properties a provisioner reads to weigh a template against the rules of its resource type and never
     * hands to the service, so they stay gaps and keep their warning. {@code DynamoDbCfnProvisioner} checks
     * which consistency mode and table type a {@code AWS::DynamoDB::GlobalTable} template asks for and applies
     * neither. Keyed per type, not per class: the name is credited as read for every type a class serves, and
     * an entry must not free a property another type gets.
     */
    private static final Map<String, Set<String>> CHECK_ONLY_READS = Map.of(
            "AWS::DynamoDB::GlobalTable", Set.of("TableType", "MultiRegionConsistency"));
    /**
     * Calls that hand the whole resolved property object to the service request, so every writable
     * property of the type counts as read without a name appearing in the source. Explicit, one entry
     * per helper: {@code camelisedProperties} (AppSync), {@code ApiShapeConverter} over the resolved node
     * (CodeBuild, CodePipeline), {@code jsonObjectToMap} over it (Cognito user pool), {@code
     * toCamelCase} over it (Lambda web), {@code requestBody} (IoT domain configuration), {@code
     * request} (EventBridge V2).
     */
    private static final Set<String> WHOLESALE_CALLS = Set.of(
            "camelisedProperties(props, ctx)",
            "ApiShapeConverter.convert(ctx.engine().resolveNode(props)",
            "jsonObjectToMap(ctx.engine().resolveNode(props))",
            "toCamelCase(ctx.engine().resolveNodeOmittingNoValue(props)",
            "toCamelCase(resolved,",
            "requestBody(props, ctx)",
            "request(props, ctx)");
    private static final String ALL_PROPERTIES = "*";
    /**
     * The call that makes an arm decide what a dropped property means, see {@code drop-policy.tsv}:
     * the engine's statement, {@code ctx.changes(type, props).dropped()}. An arm reaching it counts.
     */
    private static final List<String> DROP_CALLS = List.of(".dropped()");
    /** A call on the context, so {@code Ec2CfnMetadataOptions.changes(} does not count. */
    private static final String ENGINE_CHANGES_CALL = "ctx.changes(";

    /** What the registry schemas declare for one resource type, see {@link #schemaSurface}. */
    private record SchemaSurface(Set<String> readOnly, Set<String> writable) { }

    /**
     * The committed surface has a row for each inventory type with a schema and for nothing else, so a
     * new type cannot slip past the ratchet for want of a row.
     */
    @Test
    void schemaSurfaceCoversExactlyTheInventory() {
        Set<String> rows = schemaSurface().keySet();
        Set<String> expected = new TreeSet<>(inventory().keySet());
        expected.removeAll(TYPES_WITHOUT_SCHEMA);
        Set<String> missing = new TreeSet<>(expected);
        missing.removeAll(rows);
        Set<String> extra = new TreeSet<>(rows);
        extra.removeAll(expected);

        if (!missing.isEmpty() || !extra.isEmpty()) {
            throw new AssertionError(SCHEMA_SURFACE + " does not match " + INVENTORY + ". No row for: "
                    + missing + ". Row for a type that is not in the inventory or has no schema: " + extra
                    + ". Run 'make cfn-schema-surface-sync' and commit the result; a type with no registry "
                    + "schema is declared in TYPES_WITHOUT_SCHEMA.");
        }
    }

    @Test
    void rollbackPolicyCoversExactlyTheInventory() {
        Map<String, String> policies = readTypeRows(ROLLBACK_POLICY);
        Map<String, String> types = inventory();
        assertSameLines(render(policies), render(types),
                ROLLBACK_POLICY + " does not match " + INVENTORY + ".",
                "(missing types): add a row for each missing type. Use 'replay' when an update "
                        + "writes every property and clears omitted ones, 'own' when the provisioner's rollbackUpdate "
                        + "restores it, or 'none:<reason>' otherwise. Update " + ROLLBACK_POLICY,
                "(extra types): remove their rows from " + ROLLBACK_POLICY);

        Map<String, ProvisionerScan> scans = scanProvisioners();
        List<String> missingRollbackUpdate = policies.entrySet().stream()
                .filter(row -> "own".equals(row.getValue()))
                .map(Map.Entry::getKey)
                .filter(type -> {
                    ProvisionerScan scan = scans.get(types.get(type));
                    return scan == null || !methodBodies(scan.classCode()).containsKey("rollbackUpdate");
                })
                .toList();
        assertTrue(missingRollbackUpdate.isEmpty(),
                "Types with policy 'own' whose provisioner does not declare rollbackUpdate: " + missingRollbackUpdate);

        long unchecked = policies.values().stream().filter(policy -> policy.startsWith("unchecked:")).count();
        assertEquals(UNCHECKED_ROLLBACK_POLICIES, unchecked, "The unchecked rows of " + ROLLBACK_POLICY
                + " only shrink: lower the number when a row is decided, and decide a new type's policy.");
    }

    @Test
    void replacementPolicyCoversExactlyTheRollbackPolicyTypes() {
        Map<String, String> policies = readTypeRows(REPLACEMENT_POLICY);
        assertSameLines(render(policies), render(readTypeRows(ROLLBACK_POLICY)),
                REPLACEMENT_POLICY + " does not match " + ROLLBACK_POLICY + ".",
                "(missing types): add their replacement policies", "(extra types): remove their replacement policies");

        // A file-wide search can attribute calls only when the owner serves exclusively engine types.
        Map<String, List<String>> typesByOwner = inventory().entrySet().stream()
                .collect(Collectors.groupingBy(Map.Entry::getValue,
                        Collectors.mapping(Map.Entry::getKey, Collectors.toList())));
        Map<String, ProvisionerScan> scans = scanProvisioners();
        for (Map.Entry<String, List<String>> owner : typesByOwner.entrySet()) {
            if (owner.getValue().stream().allMatch(type -> "engine".equals(policies.get(type)))) {
                ProvisionerScan scan = scans.get(owner.getKey());
                assertTrue(scan != null, () -> "No provisioner source scanned for " + owner.getKey());
                assertTrue(!scan.classCode().contains("ReplacementCleanup.record("),
                        () -> owner.getKey() + " calls ReplacementCleanup.record but serves only engine types");
            }
        }

        assertEquals(PROVISIONER_ROWS, policies.values().stream().filter("provisioner"::equals).count(),
                "The provisioner rows of " + REPLACEMENT_POLICY + " only shrink");
        assertEquals(INLINE_ROWS, policies.values().stream().filter(policy -> policy.startsWith("inline:")).count(),
                "The inline rows of " + REPLACEMENT_POLICY + " only shrink");
        assertEquals(UNCHECKED_ROWS, policies.values().stream().filter(policy -> policy.startsWith("unchecked:")).count(),
                "The unchecked rows of " + REPLACEMENT_POLICY + " only shrink");
    }

    @Test
    void aDuplicateTypeRowIsRefused() {
        AssertionError e = assertThrows(AssertionError.class, () -> parseSchemaSurface(
                List.of("AWS::SQS::Queue\tQueueUrl\tDelaySeconds", "AWS::SQS::Queue\t\t")));
        assertTrue(e.getMessage().contains("AWS::SQS::Queue"), e.getMessage());
    }

    @Test
    void anEmptyNameIsRefused() {
        for (String row : List.of("AWS::SQS::Queue\ta,,b\t", "AWS::SQS::Queue\t\ta,", "AWS::SQS::Queue\t,a\t")) {
            assertThrows(AssertionError.class, () -> parseSchemaSurface(List.of(row)), row);
        }
    }

    @Test
    void recordedGapsMatchWhatTheProvisionersActuallySet() {
        assertSameLines(render(recordedGaps()), render(actualGaps()));
    }

    /** A row that has been fixed, or was never real, must be deleted rather than left behind. */
    @Test
    void everyRecordedGapIsStillReal() {
        Map<String, String> actual = actualGaps();
        List<String> stale = recordedGaps().keySet().stream()
                .filter(key -> !actual.containsKey(key))
                .sorted()
                .toList();

        if (!stale.isEmpty()) {
            throw new AssertionError("These attributes are now set, so their rows in " + GAPS
                    + " are stale and should be deleted: " + stale);
        }
    }

    @Test
    void everyRecordedGapExplainsItself() {
        List<String> unexplained = recordedGaps().entrySet().stream()
                .filter(e -> e.getValue().isBlank() || e.getValue().startsWith("TODO"))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();

        if (!unexplained.isEmpty()) {
            throw new AssertionError("A recorded gap must say why Floci does not set it, so a "
                    + "reviewer can tell 'not emulated' from 'forgotten': " + unexplained);
        }
    }

    @Test
    @EnabledIfSystemProperty(named = SYNC_PROPERTY_GAPS, matches = "true")
    void syncPropertyGaps() throws IOException {
        Files.writeString(PROPERTY_GAPS, generatedPropertyGaps(recordedPropertyGaps(), actualPropertyGaps()));
    }

    @Test
    @DisabledIfSystemProperty(named = SYNC_PROPERTY_GAPS, matches = "true")
    void thePropertyGapsFileIsAsGenerated() throws IOException {
        assertEquals(generatedPropertyGaps(recordedPropertyGaps(), actualPropertyGaps()),
                Files.readString(PROPERTY_GAPS), "run 'make cfn-property-gaps-sync' and commit the result");
    }

    @Test
    void aGeneratedGapKeepsItsReasonAndANewOneGetsTheDefault() {
        Map<String, String> recorded = Map.of("AWS::Test::Thing\tKept", "rejected with a ValidationError",
                "AWS::Test::Thing\tNowRead", DEFAULT_GAP_REASON);
        Map<String, String> actual = Map.of("AWS::Test::Thing\tKept", "", "AWS::Test::Thing\tAdded", "");

        assertEquals("AWS::Test::Thing\tAdded\taccepted and ignored\n"
                + "AWS::Test::Thing\tKept\trejected with a ValidationError\n", generatedPropertyGaps(recorded, actual));
    }

    @Test
    @DisabledIfSystemProperty(named = SYNC_PROPERTY_GAPS, matches = "true")
    void recordedPropertyGapsMatchWhatTheProvisionersActuallyRead() {
        assertSameLines(render(recordedPropertyGaps()), render(actualPropertyGaps()),
                "The set of ignored writable schema properties changed.",
                "(a provisioner stopped reading a declared property, or a new type arrived with one "
                        + "it ignores): read it, or run 'make cfn-property-gaps-sync' to add its row to "
                        + PROPERTY_GAPS,
                "(now read): run 'make cfn-property-gaps-sync' to delete their rows from " + PROPERTY_GAPS);
    }

    /** A property a provisioner now reads must lose its row rather than keep claiming to be ignored. */
    @Test
    @DisabledIfSystemProperty(named = SYNC_PROPERTY_GAPS, matches = "true")
    void everyRecordedPropertyGapIsStillReal() {
        Map<String, String> actual = actualPropertyGaps();
        List<String> stale = recordedPropertyGaps().keySet().stream()
                .filter(key -> !actual.containsKey(key))
                .sorted()
                .toList();

        if (!stale.isEmpty()) {
            throw new AssertionError("These properties are now read, so their rows in " + PROPERTY_GAPS
                    + " are stale and should be deleted: " + stale);
        }
    }

    @Test
    void everyRecordedPropertyGapExplainsItself() {
        List<String> unexplained = recordedPropertyGaps().entrySet().stream()
                .filter(e -> e.getValue().isBlank() || e.getValue().startsWith("TODO"))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();

        if (!unexplained.isEmpty()) {
            throw new AssertionError("A recorded property gap must say why Floci ignores it, so a "
                    + "reviewer can tell 'not emulated' from 'forgotten': " + unexplained);
        }
    }

    /**
     * The drop-policy rows are the writable properties that the arms that decide drops (see {@link #DROP_CALLS})
     * read, one row each, no more and no fewer. Same scan as the property gaps, so a provisioner that
     * starts reading a property in such an arm, or a new arm that calls it, needs a row.
     */
    @Test
    void dropPolicyRowsMatchTheArmsThatDecideDrops() {
        assertSameLines(render(recordedDropPolicyKeys()), render(actualDropPolicyKeys()),
                "The set of properties with a recorded drop policy changed.",
                "(an arm that decides drops reads a property, or a new such arm arrived): "
                        + "add a row with its policy to " + CfnDropPolicyTable.FILE,
                "(no longer read in an arm that decides drops): delete their rows from "
                        + CfnDropPolicyTable.FILE);
    }

    @Test
    void everyDropPolicyRowIsStillReal() {
        Map<String, String> actual = actualDropPolicyKeys();
        List<String> stale = CfnDropPolicyTable.load().keySet().stream()
                .filter(key -> !actual.containsKey(key))
                .sorted()
                .toList();

        if (!stale.isEmpty()) {
            throw new AssertionError("These properties are no longer read by an arm that "
                    + "decides drops, so their rows in " + CfnDropPolicyTable.FILE
                    + " are stale and should be deleted: " + stale);
        }
    }

    @Test
    void everyKeepPolicyNamesItsReason() {
        List<String> unexplained = CfnDropPolicyTable.load().entrySet().stream()
                .filter(e -> "keep".equals(e.getValue().kind())
                        && (e.getValue().detail().isBlank() || e.getValue().detail().startsWith("TODO")))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();

        if (!unexplained.isEmpty()) {
            throw new AssertionError("A 'keep' policy in " + CfnDropPolicyTable.FILE
                    + " must say why the value stays, as keep:<reason>: " + unexplained);
        }
    }

    /** {@code create-only} is the class: a drop there is skipped or refused, never cleared. */
    @Test
    void everyCreateOnlyPolicyIsACreateOnlyProperty() {
        List<String> wrong = CfnDropPolicyTable.load().entrySet().stream()
                .filter(e -> "create-only".equals(e.getValue().kind()))
                .map(Map.Entry::getKey)
                .filter(key -> {
                    String[] parts = key.split("\t");
                    return !CfnCreateOnlyProperties.isCreateOnly(parts[0], parts[1]);
                })
                .sorted()
                .toList();

        if (!wrong.isEmpty()) {
            throw new AssertionError("These 'create-only' rows in " + CfnDropPolicyTable.FILE
                    + " are not create-only in create-only-properties.json: " + wrong);
        }
    }

    @Test
    void aDuplicateDropPolicyRowIsRefused() {
        AssertionError e = assertThrows(AssertionError.class, () -> CfnDropPolicyTable.parse(List.of(
                "AWS::EC2::Subnet\tTags\tclear", "AWS::EC2::Subnet\tTags\tclear")));
        assertTrue(e.getMessage().contains("AWS::EC2::Subnet Tags"), e.getMessage());
    }

    @Test
    void anUnknownDropPolicyIsRefused() {
        AssertionError e = assertThrows(AssertionError.class,
                () -> CfnDropPolicyTable.parse(List.of("AWS::EC2::Subnet\tTags\tremove")));
        assertTrue(e.getMessage().contains("remove"), e.getMessage());
    }

    /** An entry no provisioner contains credits nothing: a renamed helper must not leave it behind. */
    @Test
    void everyWholesaleCallAndHelperReadStillOccursInAProvisioner() {
        List<String> sources = new ArrayList<>();
        try (Stream<Path> files = Files.list(PROVISIONERS)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith("CfnProvisioner.java"))
                    .toList()) {
                sources.add(withoutComments(Files.readString(file, StandardCharsets.UTF_8)));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot scan " + PROVISIONERS, e);
        }
        List<String> dead = Stream.concat(WHOLESALE_CALLS.stream(), HELPER_READS.keySet().stream())
                .filter(entry -> sources.stream().noneMatch(source -> source.contains(entry)))
                .sorted()
                .toList();

        if (!dead.isEmpty()) {
            throw new AssertionError("These WHOLESALE_CALLS / HELPER_READS entries occur in no "
                    + "provisioner source, so they credit nothing and should be updated or deleted: " + dead);
        }
    }

    /**
     * A property held back as read only to check is read by name somewhere, or the entry carves out nothing
     * and outlives the code it was written for.
     */
    @Test
    void everyCheckOnlyReadIsAPropertyTheProvisionerNames() {
        Map<String, ProvisionerScan> scans = scanProvisioners();
        Map<String, String> types = inventory();
        List<String> dead = new ArrayList<>();
        CHECK_ONLY_READS.forEach((type, properties) -> {
            ProvisionerScan scan = scans.get(types.get(type));
            Set<String> read = scan == null ? Set.of() : scan.propertiesReadBy(type);
            properties.stream().filter(property -> !read.contains(property)).forEach(
                    property -> dead.add(type + "\t" + property));
        });

        if (!dead.isEmpty()) {
            throw new AssertionError("These CHECK_ONLY_READS entries name a property their provisioner never "
                    + "reads, so it is a gap without one and the entry should be deleted: " + dead);
        }
    }

    @Test
    void sesDkimDnsAttributesAreVisibleToTheCoverageScan() {
        Set<String> expected = Set.of("DkimDNSTokenName1", "DkimDNSTokenName2", "DkimDNSTokenName3",
                "DkimDNSTokenValue1", "DkimDNSTokenValue2", "DkimDNSTokenValue3");
        Set<String> actual = scanProvisioners().get("SesCfnProvisioner")
                .attributesFor("AWS::SES::EmailIdentity");
        Set<String> missing = new HashSet<>(expected);
        missing.removeAll(actual);
        if (!missing.isEmpty()) {
            throw new AssertionError("SES DKIM DNS attributes are invisible to schema coverage: " + missing);
        }
    }

    /**
     * Every supported type reads the engine's property changes from its arm, or has a row in
     * {@code change-exempt.tsv} (type, tab, reason), no more and no fewer. A type reads them when its
     * arm calls {@code ctx.changes(}; {@code ctx.changes(...).dropped()} counts because it returns the
     * engine's statement when the engine made one.
     * The file only shrinks: moving a type onto the changes deletes its row. Like the other scans it
     * matches the call in the arm's reachable source text (a class
     * without a type switch is scanned whole). A call that names another type by constant or literal
     * counts for that type, not for this one.
     */
    @Test
    void changeExemptRowsMatchTheTypesThatDoNotReadTheEnginesChanges() {
        assertSameLines(render(readTypeRows(CHANGE_EXEMPT)), render(actualChangeExempt()),
                "The set of types that do not read the engine's property changes changed.",
                "(a type whose arm does not call ctx.changes): add a row with a reason to "
                        + CHANGE_EXEMPT,
                "(this type now reads the engine's changes, or is not supported): delete its row from "
                        + CHANGE_EXEMPT);
    }

    @Test
    void everyChangeExemptRowExplainsItself() {
        List<String> unexplained = readTypeRows(CHANGE_EXEMPT).entrySet().stream()
                .filter(e -> e.getValue().isBlank() || e.getValue().startsWith("TODO"))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();

        if (!unexplained.isEmpty()) {
            throw new AssertionError("A type that does not read the engine's changes must say why, so a "
                    + "reviewer can tell 'not yet moved' from 'forgotten': " + unexplained);
        }
    }

    /** A two-column table: "AWS::SQS::QueuePolicy" -> the reason or policy of its row. */
    private static Map<String, String> readTypeRows(Path path) {
        Map<String, String> rows = new TreeMap<>();
        try {
            for (String line : Files.readAllLines(path, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", 2);
                if (parts.length < 2) {
                    throw new AssertionError("Expected 'type<TAB>value' in " + path + " but found: " + line);
                }
                if (rows.put(parts[0], parts[1]) != null) {
                    throw new AssertionError("Duplicate row for " + parts[0] + " in " + path);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + path, e);
        }
        return rows;
    }

    /** The supported types whose arm does not reach {@code ctx.changes(}. */
    private static Map<String, String> actualChangeExempt() {
        Map<String, ProvisionerScan> scans = scanProvisioners();
        Map<String, String> types = new TreeMap<>();
        for (Map.Entry<String, String> entry : inventory().entrySet()) {
            ProvisionerScan scan = scans.get(entry.getValue());
            if (scan == null) {
                throw new AssertionError("No provisioner source scanned for " + entry.getKey()
                        + ": the inventory maps it to " + entry.getValue());
            }
            if (!scan.readsEngineChanges(entry.getKey())) {
                types.put(entry.getKey(), "");
            }
        }
        return types;
    }

    /** "AWS::SNS::Topic\tTopicArn" -> reason. */
    private static Map<String, String> recordedGaps() {
        Map<String, String> gaps = new TreeMap<>();
        try {
            for (String line : Files.readAllLines(GAPS, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) {
                    throw new AssertionError(
                            "Expected 'type<TAB>attribute<TAB>reason' but found: " + line);
                }
                gaps.put(parts[0] + "\t" + parts[1], parts[2]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + GAPS, e);
        }
        return gaps;
    }

    /** "AWS::SNS::Topic\tDisplayName" -> reason. */
    private static Map<String, String> recordedPropertyGaps() {
        Map<String, String> gaps = new TreeMap<>();
        try {
            for (String line : Files.readAllLines(PROPERTY_GAPS, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", 3);
                if (parts.length < 3) {
                    throw new AssertionError(
                            "Expected 'type<TAB>property<TAB>reason' but found: " + line);
                }
                gaps.put(parts[0] + "\t" + parts[1], parts[2]);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + PROPERTY_GAPS, e);
        }
        return gaps;
    }

    /**
     * The writable properties no provisioner applies, computed from the schemas and the sources. Those read
     * only to weigh a template (see {@link #CHECK_ONLY_READS}) are applied no less ignored than one never
     * named, so their rows stay.
     */
    private static Map<String, String> actualPropertyGaps() {
        Map<String, ProvisionerScan> scans = scanProvisioners();
        Map<String, String> gaps = new TreeMap<>();
        for (Map.Entry<String, String> entry : inventory().entrySet()) {
            String type = entry.getKey();
            ProvisionerScan scan = scans.get(entry.getValue());
            Set<String> read = scan == null ? Set.of() : scan.propertiesReadBy(type);
            Set<String> checkedOnly = CHECK_ONLY_READS.getOrDefault(type, Set.of());
            for (String property : schemaWritableProperties(type)) {
                if (checkedOnly.contains(property)
                        || (!read.contains(ALL_PROPERTIES) && !read.contains(property))) {
                    gaps.put(type + "\t" + property, "");
                }
            }
        }
        return gaps;
    }

    /**
     * {@link #PROPERTY_GAPS} as the schemas and the sources give it: a row for each writable property no
     * provisioner reads, with the reason it already has or {@link #DEFAULT_GAP_REASON}.
     */
    private static String generatedPropertyGaps(Map<String, String> recorded, Map<String, String> actual) {
        return actual.keySet().stream().sorted()
                .map(gap -> gap + "\t" + recorded.getOrDefault(gap, DEFAULT_GAP_REASON) + "\n")
                .collect(Collectors.joining());
    }

    /** "AWS::EC2::Subnet\tTags" for each row of {@code drop-policy.tsv}. */
    private static Map<String, String> recordedDropPolicyKeys() {
        Map<String, String> keys = new TreeMap<>();
        CfnDropPolicyTable.load().keySet().forEach(key -> keys.put(key, ""));
        return keys;
    }

    /**
     * The writable properties read by the arms whose reachable code reaches a drop call (see {@link #DROP_CALLS}),
     * keyed as in {@link CfnDropPolicyTable}.
     */
    private static Map<String, String> actualDropPolicyKeys() {
        Map<String, ProvisionerScan> scans = scanProvisioners();
        Map<String, String> keys = new TreeMap<>();
        for (Map.Entry<String, String> entry : inventory().entrySet()) {
            String type = entry.getKey();
            ProvisionerScan scan = scans.get(entry.getValue());
            if (scan == null || !DROP_CALLS.stream().anyMatch(call -> scan.reaches(type, call))) {
                continue;
            }
            Set<String> read = scan.propertiesReadBy(type);
            for (String property : schemaWritableProperties(type)) {
                if (read.contains(ALL_PROPERTIES) || read.contains(property)) {
                    keys.put(type + "\t" + property, "");
                }
            }
        }
        return keys;
    }

    /** The gaps computed from the schemas and the provisioner sources, keyed the same way. */
    private static Map<String, String> actualGaps() {
        Map<String, ProvisionerScan> scans = scanProvisioners();
        Map<String, String> gaps = new TreeMap<>();
        for (Map.Entry<String, String> entry : inventory().entrySet()) {
            String type = entry.getKey();
            String owner = entry.getValue();
            Set<String> declared = schemaReadOnlyAttributes(type);
            ProvisionerScan scan = scans.get(owner);
            Set<String> set = scan == null ? Set.of() : scan.attributesFor(type);
            for (String attribute : declared) {
                if (!set.contains(attribute)) {
                    gaps.put(type + "\t" + attribute, "");
                }
            }
        }
        return gaps;
    }

    /**
     * What one provisioner class sets, resolved per resource type rather than per class.
     *
     * <p>Per type is the whole point. A class serving several types writes each type's attributes in
     * its own arm of the {@code switch (r.getResourceType())} in {@code provision}, so folding the
     * whole file into one set credits every type with what any one arm sets. That is not a
     * conservative approximation, it is a false negative in the only direction that matters here:
     * the gap this file exists to record stops being reported. It hid a real one, {@code
     * AWS::EC2::NetworkAclEntry}'s {@code Id}, which {@code Ec2NetworkAclCfnProvisioner} sets for
     * {@code NetworkAcl} and never for {@code NetworkAclEntry}.
     *
     * <p>{@code byType} is empty when {@code provision} has no such switch, which means the class
     * has a single provisioning path shared by every type it owns (as
     * {@code Ec2SecurityGroupRuleCfnProvisioner} does, branching on a boolean instead). There
     * {@code classWide} is the accurate answer, not a fallback. When the switch does exist, every
     * type the class owns must have an arm, and {@link #attributesFor} fails loudly otherwise rather
     * than silently reverting to the class-wide reading.
     */
    private record ProvisionerScan(String className, Set<String> classWide,
                                   Map<String, Set<String>> byType, String classCode,
                                   Map<String, String> codeByType, Map<String, String> typeConstants) {

        /**
         * The properties read by the code reachable from the type's arm, attributed like
         * {@link #attributesFor}, plus those a called helper reads (see {@link #HELPER_READS}).
         * {@link #ALL_PROPERTIES} when the arm hands the whole property object to the service
         * request (see {@link #WHOLESALE_CALLS}).
         */
        Set<String> propertiesReadBy(String resourceType) {
            String code = codeByType.isEmpty() ? classCode : codeByType.get(resourceType);
            if (code == null) {
                throw new AssertionError(className + " switches on getResourceType() but has no arm "
                        + "for " + resourceType + ", so its properties cannot be attributed to that "
                        + "type. Add an arm, or give the class one shared provisioning path.");
            }
            if (WHOLESALE_CALLS.stream().anyMatch(code::contains)) {
                return Set.of(ALL_PROPERTIES);
            }
            Set<String> read = new LinkedHashSet<>();
            Matcher call = PROPERTY_READ.matcher(code);
            while (call.find()) {
                read.add(call.group(1));
            }
            Matcher helperCall = PROPERTY_HELPER_CALL.matcher(code);
            while (helperCall.find()) {
                Matcher literal = STRING_LITERAL.matcher(argumentsOf(code, helperCall.end() - 1));
                while (literal.find()) {
                    read.add(literal.group(1));
                }
            }
            Matcher loop = PROPERTY_LOOP.matcher(code);
            while (loop.find()) {
                Matcher literal = STRING_LITERAL.matcher(loop.group(1));
                while (literal.find()) {
                    read.add(literal.group(1));
                }
            }
            HELPER_READS.forEach((helper, properties) -> {
                if (code.contains(helper)) {
                    read.addAll(properties);
                }
            });
            return read;
        }

        /** Whether the code reachable from the type's arm contains {@code call}. */
        boolean reaches(String resourceType, String call) {
            String code = codeByType.isEmpty() ? classCode : codeByType.get(resourceType);
            return code != null && code.contains(call);
        }

        /**
         * Whether the code reachable from the type's arm calls {@code ctx.changes(} for this type. A call
         * whose first argument is a type constant of the class or an {@code "AWS::..."} literal counts
         * for that type only, since an arm can reach a method that serves several types; any other
         * first argument, such as {@code r.getResourceType()}, counts for the arm's type.
         */
        boolean readsEngineChanges(String resourceType) {
            String code = codeByType.isEmpty() ? classCode : codeByType.get(resourceType);
            if (code == null) {
                return false;
            }
            int from = code.indexOf(ENGINE_CHANGES_CALL);
            while (from >= 0) {
                String arguments = argumentsOf(code, from + ENGINE_CHANGES_CALL.length() - 1);
                String first = arguments.split(",", 2)[0].trim();
                String named = first.startsWith("\"")
                        ? first.substring(1, first.length() - 1)
                        : typeConstants.get(first);
                if (named == null || named.equals(resourceType)) {
                    return true;
                }
                from = code.indexOf(ENGINE_CHANGES_CALL, from + 1);
            }
            return false;
        }

        Set<String> attributesFor(String resourceType) {
            if (byType.isEmpty()) {
                return classWide;
            }
            Set<String> attributes = byType.get(resourceType);
            if (attributes == null) {
                throw new AssertionError(className + " switches on getResourceType() but has no arm "
                        + "for " + resourceType + ", so its attributes cannot be attributed to that "
                        + "type. Add an arm, or give the class one shared provisioning path.");
            }
            return attributes;
        }
    }

    private static Map<String, ProvisionerScan> scanProvisioners() {
        Map<String, ProvisionerScan> scans = new TreeMap<>();
        try (Stream<Path> files = Files.list(PROVISIONERS)) {
            for (Path file : files.filter(f -> f.getFileName().toString().endsWith("CfnProvisioner.java"))
                    .sorted()
                    .toList()) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                String className = file.getFileName().toString().replace(".java", "");
                scans.put(className, scan(className, source));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot scan " + PROVISIONERS, e);
        }
        return scans;
    }

    private static ProvisionerScan scan(String className, String source) {
        Set<String> classWide = new LinkedHashSet<>();
        Matcher put = PUT_ATTRIBUTE.matcher(source);
        while (put.find()) {
            classWide.add(put.group(1));
        }

        Map<String, String> methods = methodBodies(source);
        Map<String, String> constants = new HashMap<>();
        Matcher constant = TYPE_CONSTANT.matcher(source);
        while (constant.find()) {
            constants.put(constant.group(1), constant.group(2));
        }

        Map<String, Set<String>> byType = new TreeMap<>();
        Map<String, String> codeByType = new TreeMap<>();
        String provision = methods.get("provision");
        if (provision == null) {
            throw new AssertionError(className + " has no provision method body, but every provisioner "
                    + "implements provision: the method pattern of this scan has broken.");
        }
        Dispatch dispatch = dispatchIn(provision);
        if (dispatch != null) {
            // Anything provision() writes outside the switch is on the path every type takes,
            // so it belongs to all of them. Ec2SecurityGroupRule sets Id there.
            String sharedPath = provision.replace(dispatch.block(), "");
            Set<String> shared = attributesReachableFrom(sharedPath, methods, new HashSet<>());
            String sharedCode = codeReachableFrom(sharedPath, methods, new HashSet<>());
            for (Map.Entry<String, String> arm : dispatch.arms().entrySet()) {
                for (String label : arm.getKey().split(",")) {
                    String token = label.trim();
                    String type = token.startsWith("\"")
                            ? token.substring(1, token.length() - 1)
                            : constants.get(token);
                    if (type != null) {
                        Set<String> attributes = byType.computeIfAbsent(
                                type, t -> new LinkedHashSet<>());
                        attributes.addAll(shared);
                        attributes.addAll(attributesReachableFrom(
                                arm.getValue(), methods, new HashSet<>()));
                        codeByType.merge(type, inlineConstants(sharedCode + codeReachableFrom(
                                arm.getValue(), methods, new HashSet<>()), source), String::concat);
                    }
                }
            }
        }
        return new ProvisionerScan(className, Set.copyOf(classWide), Map.copyOf(byType),
                inlineConstants(withoutComments(source), source), Map.copyOf(codeByType), Map.copyOf(constants));
    }

    /** The {@code getResourceType()} dispatch inside {@code provision}: its whole block, and its arms. */
    private record Dispatch(String block, Map<String, String> arms) { }

    /**
     * The dispatch switch in {@code provision}, or null when there is none.
     *
     * <p>Only a switch in <em>statement</em> position counts. A switch <em>expression</em> such as
     * {@code boolean ingress = switch (r.getResourceType()) { ... }} selects a value on a single
     * shared path, it does not split the method into a path per type, and reading its arms as
     * per-type paths attributes nothing to either type. That is not hypothetical:
     * {@code Ec2SecurityGroupRuleCfnProvisioner} does exactly this and sets {@code Id} after the
     * switch, so treating it as a dispatch reported two gaps that are not real.
     */
    private static Dispatch dispatchIn(String provisionBody) {
        Matcher header = RESOURCE_TYPE_SWITCH.matcher(provisionBody);
        while (header.find()) {
            String before = provisionBody.substring(0, header.start()).stripTrailing();
            if (!before.isEmpty() && ";{}".indexOf(before.charAt(before.length() - 1)) < 0) {
                continue;
            }
            String body = balancedBlock(provisionBody, header.end() - 1);
            return new Dispatch(body, armsOf(body));
        }
        return null;
    }

    private static Map<String, String> armsOf(String body) {

        Map<String, String> arms = new LinkedHashMap<>();
        Matcher label = Pattern.compile("\\bcase\\s+([^>]+?)\\s*->").matcher(body);
        List<int[]> starts = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        while (label.find()) {
            starts.add(new int[] {label.start(), label.end()});
            labels.add(label.group(1));
        }
        for (int i = 0; i < starts.size(); i++) {
            int from = starts.get(i)[1];
            int to = i + 1 < starts.size() ? starts.get(i + 1)[0] : body.length();
            arms.put(labels.get(i), body.substring(from, to));
        }
        return arms;
    }

    /** Attributes written in {@code code}, plus those written by same-class methods it calls. */
    private static Set<String> attributesReachableFrom(String code, Map<String, String> methods,
                                                       Set<String> visited) {
        Set<String> attributes = new LinkedHashSet<>();
        Matcher put = PUT_ATTRIBUTE.matcher(code);
        while (put.find()) {
            attributes.add(put.group(1));
        }
        Matcher call = METHOD_CALL.matcher(code);
        while (call.find()) {
            String callee = call.group(1);
            if (methods.containsKey(callee) && visited.add(callee)) {
                attributes.addAll(attributesReachableFrom(methods.get(callee), methods, visited));
            }
        }
        return attributes;
    }

    /** {@code code} with each name or name-list constant that {@code source} declares replaced by its value. */
    private static String inlineConstants(String code, String source) {
        Matcher constant = NAME_CONSTANT.matcher(source);
        String inlined = code;
        while (constant.find()) {
            inlined = inlined.replaceAll("(?<![\\w\"])" + constant.group(1) + "(?![\\w\"])",
                    Matcher.quoteReplacement(constant.group(2)));
        }
        Matcher list = NAME_LIST_CONSTANT.matcher(source);
        while (list.find()) {
            inlined = inlined.replaceAll("(?<![\\w\"])" + list.group(1) + "(?![\\w\"])",
                    Matcher.quoteReplacement(list.group(2)));
        }
        Matcher map = NAME_MAP_CONSTANT.matcher(source);
        while (map.find()) {
            String names = MAP_ENTRY.matcher(map.group(2)).results().map(entry -> entry.group(1))
                    .collect(Collectors.joining(", ", "List.of(", ")"));
            inlined = inlined.replaceAll("(?<![\\w\"])" + map.group(1) + "\\.keySet\\(\\)",
                    Matcher.quoteReplacement(names));
        }
        return inlined;
    }

    /** The text between {@code code[open]}, which must be '(', and its matching parenthesis. */
    private static String argumentsOf(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return code.substring(open + 1, i);
            }
        }
        return code.substring(open + 1);
    }

    /**
     * {@code code} plus the bodies of the same-class methods it calls, transitively. Comments are
     * dropped first, only unqualified calls are followed, and {@code provision} itself never is: a
     * method that mentions {@code provision(} in prose or logs, or calls {@code other.provision(},
     * would otherwise reach every other arm of the class.
     */
    private static String codeReachableFrom(String code, Map<String, String> methods,
                                            Set<String> visited) {
        String live = withoutComments(code);
        StringBuilder reachable = new StringBuilder(live);
        Matcher call = OWN_METHOD_CALL.matcher(live);
        while (call.find()) {
            String callee = call.group(1);
            if (!"provision".equals(callee) && methods.containsKey(callee) && visited.add(callee)) {
                reachable.append('\n').append(codeReachableFrom(methods.get(callee), methods, visited));
            }
        }
        return reachable.toString();
    }

    private static String withoutComments(String code) {
        return code.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("(?m)(^|\\s)//[^\\n]*", "$1");
    }

    private static Map<String, String> methodBodies(String source) {
        Map<String, String> bodies = new HashMap<>();
        Matcher declaration = METHOD_DECLARATION.matcher(source);
        while (declaration.find()) {
            bodies.put(declaration.group(1), balancedBlock(source, declaration.end() - 1));
        }
        return bodies;
    }

    /** The text between {@code source[open]}, which must be '{', and its matching brace. */
    private static String balancedBlock(String source, int open) {
        int depth = 0;
        for (int i = open; i < source.length(); i++) {
            char c = source.charAt(i);
            if (c == '{') {
                depth++;
            } else if (c == '}' && --depth == 0) {
                return source.substring(open + 1, i);
            }
        }
        return source.substring(open);
    }

    /** No schema row: fine for a declared schema-less type, a failure naming the type otherwise. */
    private static SchemaSurface missingSchema(String resourceType) {
        if (!TYPES_WITHOUT_SCHEMA.contains(resourceType)) {
            throw new AssertionError("No registry schema row for " + resourceType + " in " + SCHEMA_SURFACE
                    + ", so its attributes and properties would go unchecked. Run "
                    + "'make cfn-schema-surface-sync', fix the type name, or declare it in TYPES_WITHOUT_SCHEMA.");
        }
        return new SchemaSurface(Set.of(), Set.of());
    }

    /**
     * Top-level read-only properties only: a nested pointer is not a GetAtt attribute name. They are
     * the attributes the schema declares.
     */
    private static Set<String> schemaReadOnlyAttributes(String resourceType) {
        return surfaceOf(resourceType).readOnly();
    }

    /**
     * Writable top-level properties: every {@code properties} key that is neither a top-level
     * read-only pointer nor deprecated. Write-only properties are writable. Nested members are out,
     * as nested pointers are for the attributes.
     */
    private static Set<String> schemaWritableProperties(String resourceType) {
        return surfaceOf(resourceType).writable();
    }

    private static SchemaSurface surfaceOf(String resourceType) {
        SchemaSurface surface = schemaSurface().get(resourceType);
        return surface != null ? surface : missingSchema(resourceType);
    }

    /**
     * The committed part of the registry schemas this test compares against, one row per type:
     * "type&lt;TAB&gt;read-only attributes&lt;TAB&gt;writable properties", the names comma separated.
     * Generated by {@code make cfn-schema-surface-sync}; see {@code tools/aws/regen_cfn_schema_surface.py}.
     */
    private static Map<String, SchemaSurface> schemaSurface() {
        try {
            return parseSchemaSurface(Files.readAllLines(SCHEMA_SURFACE, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + SCHEMA_SURFACE, e);
        }
    }

    /**
     * Parses the rows of the committed surface. A repeated type or an empty name is refused: a later row
     * would silently replace an earlier one, emptying its checks, and an empty name matches nothing.
     */
    static Map<String, SchemaSurface> parseSchemaSurface(List<String> lines) {
        Map<String, SchemaSurface> surface = new TreeMap<>();
        for (String line : lines) {
            if (line.isBlank()) {
                continue;
            }
            String[] parts = line.split("\t", -1);
            if (parts.length != 3) {
                throw new AssertionError("Expected 'type<TAB>attributes<TAB>properties' in "
                        + SCHEMA_SURFACE + " but found: " + line);
            }
            if (parts[0].isBlank()) {
                throw new AssertionError("A row in " + SCHEMA_SURFACE + " has no type: " + line);
            }
            if (surface.put(parts[0], new SchemaSurface(names(parts[1], line), names(parts[2], line))) != null) {
                throw new AssertionError("Two rows for " + parts[0] + " in " + SCHEMA_SURFACE
                        + "; the later would replace the earlier. Run 'make cfn-schema-surface-sync'.");
            }
        }
        return surface;
    }

    private static Set<String> names(String commaSeparated, String line) {
        if (commaSeparated.isEmpty()) {
            return Set.of();
        }
        Set<String> names = new TreeSet<>();
        for (String name : commaSeparated.split(",", -1)) {
            if (name.isBlank()) {
                throw new AssertionError("An empty name in a row of " + SCHEMA_SURFACE + ": " + line);
            }
            names.add(name);
        }
        return names;
    }

    private static Map<String, String> inventory() {
        Map<String, String> types = new TreeMap<>();
        try {
            for (String line : Files.readAllLines(INVENTORY, StandardCharsets.UTF_8)) {
                if (!line.isBlank()) {
                    String[] parts = line.split("\t", 2);
                    types.put(parts[0], parts[1]);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + INVENTORY, e);
        }
        return types;
    }

    private static String render(Map<String, String> gaps) {
        return gaps.keySet().stream().sorted().collect(Collectors.joining("\n"));
    }

    private static void assertSameLines(String recorded, String actual) {
        assertSameLines(recorded, actual,
                "The set of unset schema attributes changed.",
                "(a provisioner stopped setting a declared attribute, or a new type arrived with one "
                        + "unset): set them, or add a row with a reason to " + GAPS,
                "(now set): delete their rows from " + GAPS);
    }

    private static void assertSameLines(String recorded, String actual, String headline,
                                        String newHint, String closedHint) {
        if (recorded.equals(actual)) {
            return;
        }
        List<String> recordedLines = List.of(recorded.split("\n"));
        List<String> actualLines = List.of(actual.split("\n"));
        List<String> added = new ArrayList<>(actualLines);
        added.removeAll(recordedLines);
        List<String> removed = new ArrayList<>(recordedLines);
        removed.removeAll(actualLines);
        throw new AssertionError(headline + "\n"
                + "  New gaps " + newHint + ":\n    "
                + String.join("\n    ", added.isEmpty() ? List.of("(none)") : added)
                + "\n  Closed gaps " + closedHint + ":\n    "
                + String.join("\n    ", removed.isEmpty() ? List.of("(none)") : removed));
    }
}

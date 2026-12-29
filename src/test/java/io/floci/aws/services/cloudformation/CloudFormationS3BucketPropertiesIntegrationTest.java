package io.floci.aws.services.cloudformation;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.CfnStackWaits.awaitStatus;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code AWS::S3::Bucket} created through CloudFormation carries the configuration its template
 * declares, and an {@code AWS::S3::BucketPolicy} puts its document on the bucket.
 *
 * <p>Before this, {@code S3CfnProvisioner} translated {@code CorsConfiguration} and
 * {@code VersioningConfiguration} and nothing else, and the policy resource took a physical id and
 * stopped, so a stack reported {@code CREATE_COMPLETE} for a bucket with no lifecycle, no
 * public-access block, no default encryption, no tags and no policy. The template below is the
 * shape a bootstrap stack deploys: a versioned bucket, locked down, with a transport policy.
 */
@QuarkusTest
class CloudFormationS3BucketPropertiesIntegrationTest {

    private static String template(String bucket, int noncurrentDays) {
        return """
            {
              "Resources": {
                "recordsBucket": {
                  "Type": "AWS::S3::Bucket",
                  "Properties": {
                    "BucketName": "%s",
                    "VersioningConfiguration": { "Status": "Enabled" },
                    "PublicAccessBlockConfiguration": {
                      "BlockPublicAcls": true, "BlockPublicPolicy": true,
                      "IgnorePublicAcls": true, "RestrictPublicBuckets": true
                    },
                    "LifecycleConfiguration": { "Rules": [ {
                      "Id": "expire-superseded-record-versions",
                      "Status": "Enabled",
                      "NoncurrentVersionExpiration": { "NoncurrentDays": %d },
                      "AbortIncompleteMultipartUpload": { "DaysAfterInitiation": 7 }
                    } ] },
                    "BucketEncryption": { "ServerSideEncryptionConfiguration": [ {
                      "ServerSideEncryptionByDefault": { "SSEAlgorithm": "aws:kms", "KMSMasterKeyID": "arn:aws:kms:us-east-1:000000000000:key/abc" },
                      "BucketKeyEnabled": true
                    } ] },
                    "Tags": [ { "Key": "purpose", "Value": "records" },
                              { "Key": "escaped", "Value": { "Fn::Sub": "${!NotAVariable}-${AWS::Region}" } } ]
                  }
                },
                "recordsBucketPolicy": {
                  "Type": "AWS::S3::BucketPolicy",
                  "Properties": {
                    "Bucket": { "Ref": "recordsBucket" },
                    "PolicyDocument": {
                      "Version": "2012-10-17",
                      "Statement": [ {
                        "Sid": "DenyInsecureTransport", "Effect": "Deny", "Principal": "*", "Action": "s3:*",
                        "Resource": [ { "Fn::GetAtt": ["recordsBucket", "Arn"] }, { "Fn::Sub": "${recordsBucket.Arn}/*" } ],
                        "Condition": { "Bool": { "aws:SecureTransport": "false" } }
                      } ]
                    }
                  }
                }
              }
            }
            """.formatted(bucket, noncurrentDays);
    }

    @Test
    void ownershipControlsFollowTheTemplateWithoutErasingUnmanagedChanges() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-ownership-" + suffix;
        String stackName = "cfn-ownership-stack-" + suffix;
        String stackId = stack("CreateStack", stackName, ownershipTemplate(bucket, "BucketOwnerEnforced", "create"));
        awaitStatus(stackId, "CREATE_COMPLETE");
        bucketGet(bucket, "ownershipControls").body(containsString("<ObjectOwnership>BucketOwnerEnforced</ObjectOwnership>"));
        given().header("x-amz-acl", "private")
            .when().put("/" + bucket + "?acl")
            .then().statusCode(400).body(containsString("AccessControlListNotSupported"));
        bucketGet(bucket, "acl");

        stack("UpdateStack", stackName, ownershipTemplate(bucket, "ObjectWriter", "update"));
        awaitStatus(stackId, "UPDATE_COMPLETE");
        bucketGet(bucket, "ownershipControls").body(containsString("<ObjectOwnership>ObjectWriter</ObjectOwnership>"));

        stack("UpdateStack", stackName, ownershipTemplate(bucket, null, "removed"));
        awaitStatus(stackId, "UPDATE_COMPLETE");
        given().when().get("/" + bucket + "?ownershipControls").then().statusCode(404);

        given().contentType("application/xml")
            .body("<OwnershipControls><Rule><ObjectOwnership>BucketOwnerPreferred</ObjectOwnership></Rule></OwnershipControls>")
        .when().put("/" + bucket + "?ownershipControls").then().statusCode(200);
        stack("UpdateStack", stackName, ownershipTemplate(bucket, null, "unmanaged"));
        awaitStatus(stackId, "UPDATE_COMPLETE");
        bucketGet(bucket, "ownershipControls").body(containsString("<ObjectOwnership>BucketOwnerPreferred</ObjectOwnership>"));
    }

    @Test
    void failedUpdateRestoresChangedOwnershipControls() {
        assertFailedUpdateRestoresOwnershipControls("ObjectWriter");
    }

    @Test
    void failedUpdateRestoresRemovedOwnershipControls() {
        assertFailedUpdateRestoresOwnershipControls(null);
    }

    private static void assertFailedUpdateRestoresOwnershipControls(String attemptedOwnership) {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-ownership-rollback-" + suffix;
        String stackName = "cfn-ownership-rollback-stack-" + suffix;
        String stackId = stack("CreateStack", stackName,
                ownershipTemplate(bucket, "BucketOwnerEnforced", "initial"));
        awaitStatus(stackId, "CREATE_COMPLETE");
        given().body("""
                <CORSConfiguration><CORSRule><AllowedOrigin>https://initial.example</AllowedOrigin>
                  <AllowedMethod>GET</AllowedMethod></CORSRule></CORSConfiguration>
                """)
            .when().put("/" + bucket + "?cors").then().statusCode(200);

        String controls = attemptedOwnership == null ? "" : """
                , "OwnershipControls": { "Rules": [{ "ObjectOwnership": "%s" }] }
                """.formatted(attemptedOwnership);
        String update = """
                { "Resources": {
                    "Bucket": { "Type": "AWS::S3::Bucket",
                        "Properties": { "BucketName": "%s", "Tags": [
                            { "Key": "marker", "Value": "attempted" } ],
                            "VersioningConfiguration": { "Status": "Enabled" },
                            "PublicAccessBlockConfiguration": { "BlockPublicAcls": false }
                            %s } },
                    "Broken": { "Type": "AWS::S3::Bucket", "DependsOn": "Bucket",
                        "Properties": { "BucketName": "cfn-broken-%s",
                            "VersioningConfiguration": { "Status": "Bogus" } } }
                } }
                """.formatted(bucket, controls, suffix);
        stack("UpdateStack", stackName, update);
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");
        bucketGet(bucket, "ownershipControls")
                .body(containsString("<ObjectOwnership>BucketOwnerEnforced</ObjectOwnership>"));
        bucketGet(bucket, "tagging").body(containsString("<Value>initial</Value>"));
        bucketGet(bucket, "versioning").body(not(containsString("<Status>Enabled</Status>")));
        bucketGet(bucket, "publicAccessBlock").body(containsString("<BlockPublicAcls>true</BlockPublicAcls>"));
        bucketGet(bucket, "cors").body(containsString("https://initial.example"));
    }
    private static String ownershipTemplate(String bucket, String ownership, String marker) {
        String controls = ownership == null ? "" : ", \"OwnershipControls\": { \"Rules\": "
                + "[{ \"ObjectOwnership\": \"" + ownership + "\" }] }";
        return "{ \"Resources\": { \"Bucket\": { \"Type\": \"AWS::S3::Bucket\", \"Properties\": { "
                + "\"BucketName\": \"" + bucket + "\", \"Tags\": [{ \"Key\": \"marker\", \"Value\": \""
                + marker + "\" }]" + controls + " } } } }";
    }

    /** A key the registry schema does not define fails the create, and the stack leaves no bucket. */
    @Test
    void anOwnershipRuleWithAKeyTheSchemaDoesNotDefineFailsTheCreate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-ownership-extra-" + suffix;
        String stackId = stack("CreateStack", "cfn-ownership-extra-stack-" + suffix, """
                { "Resources": { "Bucket": { "Type": "AWS::S3::Bucket", "Properties": {
                    "BucketName": "%s",
                    "OwnershipControls": { "Rules": [
                        { "ObjectOwnership": "BucketOwnerEnforced", "Owner": "me" } ] } } } } }
                """.formatted(bucket));
        awaitStatus(stackId, "ROLLBACK_COMPLETE");

        String events = stackEvents(stackId);
        assertTrue(events.contains(
                "Model validation failed (#/OwnershipControls/Rules/0: extraneous key [Owner] is not permitted)"),
                "the create failed on the rule: " + events);
        given().when().head("/" + bucket).then().statusCode(404);
    }

    /**
     * The template is resolved before the schema is checked, so two rules that resolve to the same
     * mode are a repeated rule. The update rolls back and the bucket keeps its tag and mode.
     */
    @Test
    void ownershipRulesThatResolveToTheSameModeFailTheUpdate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-ownership-repeated-" + suffix;
        String stackName = "cfn-ownership-repeated-stack-" + suffix;
        String stackId = stack("CreateStack", stackName, ownershipTemplate(bucket, "BucketOwnerEnforced", "before"));
        awaitStatus(stackId, "CREATE_COMPLETE");

        stack("UpdateStack", stackName, """
                { "Parameters": { "Mode": { "Type": "String", "Default": "ObjectWriter" } },
                  "Resources": { "Bucket": { "Type": "AWS::S3::Bucket", "Properties": {
                    "BucketName": "%s", "Tags": [{ "Key": "marker", "Value": "after" }],
                    "OwnershipControls": { "Rules": [
                        { "ObjectOwnership": { "Ref": "Mode" } }, { "ObjectOwnership": "ObjectWriter" } ] } } } } }
                """.formatted(bucket));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        String events = stackEvents(stackId);
        assertTrue(events.contains("Model validation failed (#/OwnershipControls/Rules: array items are not unique)"),
                "the update failed on the repeated rule: " + events);
        bucketGet(bucket, "ownershipControls")
                .body(containsString("<ObjectOwnership>BucketOwnerEnforced</ObjectOwnership>"));
        bucketGet(bucket, "tagging").body(containsString("<Value>before</Value>"));
    }

    /**
     * A stack update cannot suspend versioning on a bucket that has since had Object Lock enabled: S3
     * refuses it, the update rolls back, and the bucket stays versioned.
     */
    @Test
    void anUpdateSuspendingVersioningOnALockedBucketRollsBack() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-locked-versioning-" + suffix;
        String stackName = "cfn-locked-versioning-stack-" + suffix;
        String bucketTemplate = """
                { "Resources": { "Bucket": { "Type": "AWS::S3::Bucket", "Properties": {
                    "BucketName": "%s", "VersioningConfiguration": { "Status": "%s" } } } } }
                """;
        String stackId = stack("CreateStack", stackName, bucketTemplate.formatted(bucket, "Enabled"));
        awaitStatus(stackId, "CREATE_COMPLETE");
        given().body("<ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled></ObjectLockConfiguration>")
            .when().put("/" + bucket + "?object-lock").then().statusCode(200);

        stack("UpdateStack", stackName, bucketTemplate.formatted(bucket, "Suspended"));
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        String events = stackEvents(stackId);
        assertTrue(events.contains("An Object Lock configuration is present on this bucket"),
                "the update failed on the suspend: " + events);
        bucketGet(bucket, "versioning").body(containsString("<Status>Enabled</Status>"));
    }

    @Test
    void theBucketCarriesWhatItsTemplateDeclares() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-props-bucket-" + suffix;
        String stackId = stack("CreateStack", "cfn-props-stack-" + suffix, template(bucket, 30));
        awaitStatus(stackId, "CREATE_COMPLETE");

        bucketGet(bucket, "versioning").body(containsString("<Status>Enabled</Status>"));

        bucketGet(bucket, "publicAccessBlock")
            .body(containsString("<BlockPublicAcls>true</BlockPublicAcls>"))
            .body(containsString("<IgnorePublicAcls>true</IgnorePublicAcls>"))
            .body(containsString("<BlockPublicPolicy>true</BlockPublicPolicy>"))
            .body(containsString("<RestrictPublicBuckets>true</RestrictPublicBuckets>"));

        bucketGet(bucket, "lifecycle")
            .body(containsString("<ID>expire-superseded-record-versions</ID>"))
            .body(containsString("<Status>Enabled</Status>"))
            .body(containsString("<NoncurrentDays>30</NoncurrentDays>"))
            .body(containsString("<DaysAfterInitiation>7</DaysAfterInitiation>"));

        bucketGet(bucket, "encryption")
            .body(containsString("<SSEAlgorithm>aws:kms</SSEAlgorithm>"))
            .body(containsString("<KMSMasterKeyID>arn:aws:kms:us-east-1:000000000000:key/abc</KMSMasterKeyID>"))
            .body(containsString("<BucketKeyEnabled>true</BucketKeyEnabled>"));

        bucketGet(bucket, "tagging").body(containsString("<Key>purpose</Key>")).body(containsString("<Value>records</Value>"));
        // Fn::Sub: ${!Name} is a literal, ${AWS::Region} a pseudo-parameter, and (in the policy
        // below) ${recordsBucket.Arn} the GetAtt shorthand, which used to come back unresolved.
        bucketGet(bucket, "tagging").body(containsString("<Value>${NotAVariable}-us-east-1</Value>"));

        // The policy is on the bucket, with its intrinsics resolved to the bucket's real ARN.
        bucketGet(bucket, "policy")
            .body(containsString("DenyInsecureTransport"))
            .body(containsString("arn:aws:s3:::" + bucket + "/*"))
            .body(not(containsString("Fn::")));
    }

    /** ObjectLockEnabled and ObjectLockConfiguration reach the bucket the template declares. */
    @Test
    void objectLockFollowsTheTemplate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-object-lock-" + suffix;
        String stackId = stack("CreateStack", "cfn-object-lock-stack-" + suffix,
                objectLockTemplate(bucket, retention("GOVERNANCE", "Days", 1)));
        awaitStatus(stackId, "CREATE_COMPLETE");

        bucketGet(bucket, "object-lock")
            .body(containsString("<ObjectLockEnabled>Enabled</ObjectLockEnabled>"))
            .body(containsString("<Mode>GOVERNANCE</Mode>"))
            .body(containsString("<Days>1</Days>"));
    }

    @Test
    void aStackUpdateChangesTheDefaultRetention() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-object-lock-retention-" + suffix;
        String stackName = "cfn-object-lock-retention-stack-" + suffix;
        String stackId = stack("CreateStack", stackName,
                objectLockTemplate(bucket, retention("GOVERNANCE", "Days", 1)));
        awaitStatus(stackId, "CREATE_COMPLETE");

        stack("UpdateStack", stackName, objectLockTemplate(bucket, retention("COMPLIANCE", "Years", 2)));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        bucketGet(bucket, "object-lock")
            .body(containsString("<Mode>COMPLIANCE</Mode>"))
            .body(containsString("<Years>2</Years>"))
            .body(not(containsString("<Days>")));
    }

    /** A retention a stack update does not declare survives the update: a tag-only one keeps it. */
    @Test
    void anUpdateWithoutAConfigurationKeepsARetentionTheLockCarries() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-object-lock-keep-" + suffix;
        String stackName = "cfn-object-lock-keep-stack-" + suffix;
        String template = objectLockTemplate(bucket, "");
        String stackId = stack("CreateStack", stackName, template);
        awaitStatus(stackId, "CREATE_COMPLETE");
        given().body("""
                <ObjectLockConfiguration><ObjectLockEnabled>Enabled</ObjectLockEnabled>
                  <Rule><DefaultRetention><Mode>GOVERNANCE</Mode><Days>3</Days></DefaultRetention></Rule>
                </ObjectLockConfiguration>
                """)
            .when().put("/" + bucket + "?object-lock").then().statusCode(200);

        stack("UpdateStack", stackName, """
                { "Resources": { "Bucket": { "Type": "AWS::S3::Bucket", "Properties": {
                    "BucketName": "%s", "ObjectLockEnabled": true,
                    "Tags": [{ "Key": "marker", "Value": "after" }] } } } }
                """.formatted(bucket));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        bucketGet(bucket, "object-lock")
            .body(containsString("<Mode>GOVERNANCE</Mode>"))
            .body(containsString("<Days>3</Days>"));
    }

    /** A default retention without a mode is refused, as it requires both a mode and a period. */
    @Test
    void aDefaultRetentionWithoutAModeFailsTheCreate() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stackId = stack("CreateStack", "cfn-object-lock-mode-stack-" + suffix, objectLockTemplate(
                "cfn-object-lock-mode-" + suffix,
                ", \"ObjectLockConfiguration\": { \"ObjectLockEnabled\": \"Enabled\", "
                        + "\"Rule\": { \"DefaultRetention\": { \"Days\": 1 } } }"));
        awaitStatus(stackId, "ROLLBACK_COMPLETE");

        String events = stackEvents(stackId);
        assertTrue(events.contains("Model validation failed (#/ObjectLockConfiguration/Rule/DefaultRetention:"
                + " required key [Mode] not found)"), "the create failed on the missing mode: " + events);
    }

    /** A later failure restores the retention the update attempted to change, as the snapshot carries it. */
    @Test
    void aFailedUpdateRestoresTheDefaultRetention() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-object-lock-rollback-" + suffix;
        String stackName = "cfn-object-lock-rollback-stack-" + suffix;
        String stackId = stack("CreateStack", stackName,
                objectLockTemplate(bucket, retention("GOVERNANCE", "Days", 1)));
        awaitStatus(stackId, "CREATE_COMPLETE");

        String update = """
                { "Resources": {
                    "Bucket": { "Type": "AWS::S3::Bucket",
                        "Properties": { "BucketName": "%s", "ObjectLockEnabled": true,
                            "ObjectLockConfiguration": { "ObjectLockEnabled": "Enabled",
                                "Rule": { "DefaultRetention": { "Mode": "GOVERNANCE", "Days": 7 } } } } },
                    "Broken": { "Type": "AWS::S3::Bucket", "DependsOn": "Bucket",
                        "Properties": { "BucketName": "cfn-broken-%s",
                            "VersioningConfiguration": { "Status": "Bogus" } } }
                } }
                """.formatted(bucket, suffix);
        stack("UpdateStack", stackName, update);
        awaitStatus(stackId, "UPDATE_ROLLBACK_COMPLETE");

        bucketGet(bucket, "object-lock")
            .body(containsString("<Mode>GOVERNANCE</Mode>"))
            .body(containsString("<Days>1</Days>"))
            .body(not(containsString("<Days>7</Days>")));
    }

    private static String objectLockTemplate(String bucket, String objectLock) {
        return """
                { "Resources": { "Bucket": { "Type": "AWS::S3::Bucket", "Properties": {
                    "BucketName": "%s", "ObjectLockEnabled": true%s } } } }
                """.formatted(bucket, objectLock);
    }

    /** The ObjectLockConfiguration property whose rule enables the lock with one default retention. */
    private static String retention(String mode, String unit, int value) {
        return ", \"ObjectLockConfiguration\": { \"ObjectLockEnabled\": \"Enabled\", "
                + "\"Rule\": { \"DefaultRetention\": { \"Mode\": \"" + mode + "\", \"" + unit
                + "\": " + value + " } } }";
    }

    @Test
    void aStackUpdateChangesTheLifecycleWindow() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-props-update-" + suffix;
        String stackName = "cfn-props-update-stack-" + suffix;
        String stackId = stack("CreateStack", stackName, template(bucket, 30));
        awaitStatus(stackId, "CREATE_COMPLETE");

        stack("UpdateStack", stackName, template(bucket, 45));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        bucketGet(bucket, "lifecycle").body(containsString("<NoncurrentDays>45</NoncurrentDays>"));
        bucketGet(bucket, "versioning").body(containsString("<Status>Enabled</Status>"));
    }

    /** Both bounds are exclusive, so an object of exactly either size is none of the rule's. */
    @Test
    void aLifecycleRuleExpiresOnlyObjectsBetweenItsSizes() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-lifecycle-sizes-" + suffix;
        String stackId = stack("CreateStack", "cfn-lifecycle-sizes-stack-" + suffix, """
            { "Resources": { "b": { "Type": "AWS::S3::Bucket", "Properties": { "BucketName": "%s",
              "LifecycleConfiguration": { "Rules": [
                { "Id": "between", "Status": "Enabled", "Prefix": "logs/", "ExpirationInDays": 1,
                  "ObjectSizeGreaterThan": "00000000000000000010", "ObjectSizeLessThan": "12" },
                { "Id": "tagged", "Status": "Enabled", "ExpirationInDays": 1, "ObjectSizeLessThan": "5",
                  "TagFilters": [ { "Key": "class", "Value": "scratch" } ] },
                { "Id": "large", "Status": "Enabled", "ExpirationInDays": 1, "ObjectSizeGreaterThan": "20" }
              ] } } } } }
            """.formatted(bucket));
        awaitStatus(stackId, "CREATE_COMPLETE");

        bucketGet(bucket, "lifecycle")
            .body("LifecycleConfiguration.Rule[0].Filter.And.Prefix", equalTo("logs/"))
            .body("LifecycleConfiguration.Rule[0].Filter.And.ObjectSizeLessThan", equalTo("12"))
            .body("LifecycleConfiguration.Rule[1].Filter.And.Tag.Key", equalTo("class"))
            .body("LifecycleConfiguration.Rule[2].Filter.And.Prefix", equalTo(""))
            .body("LifecycleConfiguration.Rule[2].Filter.And.ObjectSizeGreaterThan", equalTo("20"));
        Map<String, String> ruleOfObject = new LinkedHashMap<>();
        ruleOfObject.put("logs/ten,10,", null);
        ruleOfObject.put("logs/eleven,11,", "between");
        ruleOfObject.put("logs/twelve,12,", null);
        ruleOfObject.put("other/eleven,11,", null);
        ruleOfObject.put("other/four,4,class=scratch", "tagged");
        ruleOfObject.put("other/five,5,class=scratch", null);
        ruleOfObject.put("other/four-untagged,4,", null);
        ruleOfObject.put("other/twenty,20,", null);
        ruleOfObject.put("other/twenty-one,21,", "large");
        ruleOfObject.forEach((object, rule) -> {
            String[] keySizeTags = object.split(",", -1);
            given().header("x-amz-tagging", keySizeTags[2]).body("x".repeat(Integer.parseInt(keySizeTags[1])))
                    .when().put("/" + bucket + "/" + keySizeTags[0]).then().statusCode(200);
            given().when().head("/" + bucket + "/" + keySizeTags[0]).then().statusCode(200)
                    .header("x-amz-expiration", rule == null ? nullValue() : endsWith("rule-id=\"" + rule + "\""));
        });
    }

    /** A size and a tag that name nothing limit the rule to no object, where dropping them would take them all. */
    @Test
    void aLifecycleRuleWithAnEmptyConditionExpiresNothing() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-lifecycle-empty-" + suffix;
        String stackId = stack("CreateStack", "cfn-lifecycle-empty-stack-" + suffix, """
            { "Parameters": { "Least": { "Type": "String", "Default": "" } },
              "Resources": { "b": { "Type": "AWS::S3::Bucket", "Properties": { "BucketName": "%s",
              "LifecycleConfiguration": { "Rules": [
                { "Id": "size", "Status": "Enabled", "Prefix": "size/", "ExpirationInDays": 1,
                  "ObjectSizeGreaterThan": { "Ref": "Least" } },
                { "Id": "tag", "Status": "Enabled", "Prefix": "tag/", "ExpirationInDays": 1,
                  "TagFilters": { "Ref": "Least" } },
                { "Id": "all", "Status": "Enabled", "Prefix": "all/", "ExpirationInDays": 1 }
              ] } } } } }
            """.formatted(bucket));
        awaitStatus(stackId, "CREATE_COMPLETE");

        assertEquals("size: null, tag: null, all: all", Stream.of("size", "tag", "all")
                .map(prefix -> prefix + ": " + expiringRule(bucket, prefix + "/object"))
                .collect(Collectors.joining(", ")));
    }

    /** The id of the lifecycle rule that expires a new object, or null for none. */
    private static String expiringRule(String bucket, String key) {
        given().body("12345").when().put("/" + bucket + "/" + key).then().statusCode(200);
        String expiration = given().when().head("/" + bucket + "/" + key).then().statusCode(200)
                .extract().header("x-amz-expiration");
        return expiration == null ? null : expiration.replaceFirst(".*rule-id=\"(.*)\"$", "$1");
    }

    @Test
    void aBucketDeclaringNoneOfItStaysBare() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-props-bare-" + suffix;
        String stackId = stack("CreateStack", "cfn-props-bare-stack-" + suffix, """
            { "Resources": { "b": { "Type": "AWS::S3::Bucket", "Properties": { "BucketName": "%s" } } } }
            """.formatted(bucket));
        awaitStatus(stackId, "CREATE_COMPLETE");

        given().when().get("/" + bucket + "?versioning").then().statusCode(200).body(not(containsString("<Status>")));
        given().when().get("/" + bucket + "?lifecycle").then().statusCode(404);
        // A bucket nobody configured reports the AWS default rather than a 404.
        given().when().get("/" + bucket + "?publicAccessBlock").then().statusCode(200)
                .body(containsString("<BlockPublicAcls>true</BlockPublicAcls>"));
    }

    @Test
    void droppingThePolicyResourceTakesThePolicyOffTheBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-props-drop-" + suffix;
        String stackName = "cfn-props-drop-stack-" + suffix;
        String stackId = stack("CreateStack", stackName, template(bucket, 30));
        awaitStatus(stackId, "CREATE_COMPLETE");
        bucketGet(bucket, "policy").body(containsString("DenyInsecureTransport"));

        // The same template with the policy resource removed. CloudFormation deletes the dropped
        // resource, which must clear the policy rather than report DELETE_COMPLETE and leave it.
        stack("UpdateStack", stackName, """
            { "Resources": { "recordsBucket": { "Type": "AWS::S3::Bucket",
              "Properties": { "BucketName": "%s" } } } }
            """.formatted(bucket));
        awaitStatus(stackId, "UPDATE_COMPLETE");

        given().when().get("/" + bucket + "?policy").then().statusCode(404);
    }

    @Test
    void thePolicyResourceIsIdentifiedByItsBucket() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-props-ref-" + suffix;
        String stackId = stack("CreateStack", "cfn-props-ref-stack-" + suffix, template(bucket, 30));
        awaitStatus(stackId, "CREATE_COMPLETE");

        // primaryIdentifier in the registry schema is /properties/Bucket, so that is the physical
        // id, and it is what makes the policy findable at delete.
        String xml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackResources")
            .formParam("StackName", stackId)
        .when().post("/").then().statusCode(200).extract().asString();
        assertEquals(bucket, physicalIdOf(xml, "recordsBucketPolicy"),
                "the policy's physical id is its bucket: " + xml);
    }

    private static String yamlPolicyTemplate(String bucket, String statement) {
        return """
            Resources:
              PolicyBucket:
                Type: AWS::S3::Bucket
                Properties:
                  BucketName: %s
              PolicyBucketPolicy:
                Type: AWS::S3::BucketPolicy
                Properties:
                  Bucket: !Ref PolicyBucket
                  PolicyDocument:
                    Version: 2012-10-17
                    Statement:
            %s
            """.formatted(bucket, statement.indent(10).stripTrailing());
    }

    /**
     * An unquoted {@code Version: 2012-10-17} is the string CloudFormation and AWS's own YAML
     * examples use, not a YAML timestamp, so the policy reaches S3 with the version as written.
     */
    @Test
    void aYamlPolicyWithAnUnquotedVersionIsPutAsWritten() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-yaml-policy-" + suffix;
        String stackId = stack("CreateStack", "cfn-yaml-policy-stack-" + suffix, yamlPolicyTemplate(bucket, """
                - Sid: DenyInsecureTransport
                  Effect: Deny
                  Principal: "*"
                  Action: s3:*
                  Resource: !Sub "${PolicyBucket.Arn}/*"
                  Condition:
                    Bool:
                      aws:SecureTransport: "false"
                """));
        awaitStatus(stackId, "CREATE_COMPLETE");

        bucketGet(bucket, "policy")
            .body(containsString("\"Version\":\"2012-10-17\""))
            .body(containsString("DenyInsecureTransport"));
    }

    /** The bucket policy grammar applies to a document from a template as it does to PutBucketPolicy. */
    @Test
    void aYamlPolicyMissingAPrincipalFailsTheCreate() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-yaml-policy-bad-" + suffix;
        String stackId = stack("CreateStack", "cfn-yaml-policy-bad-stack-" + suffix, yamlPolicyTemplate(bucket, """
                - Effect: Allow
                  Action: s3:GetObject
                  Resource: !Sub "${PolicyBucket.Arn}/*"
                """));
        awaitStatus(stackId, "ROLLBACK_COMPLETE");

        String reason = failureReasonOf(stackEvents(stackId), "PolicyBucketPolicy", "CREATE_FAILED");
        assertTrue(reason.contains("Missing required field Principal"),
                "the policy failed on its missing principal: " + reason);
        given().when().head("/" + bucket).then().statusCode(404);
    }

    /** {@code AWS::NoValue} removes the member or item it stands for, so the policy S3 checks has no gap. */
    @Test
    void aPolicyUsingNoValueIsPutWithoutTheOmittedMembers() throws InterruptedException {
        String suffix = Long.toString(System.nanoTime(), 36);
        String bucket = "cfn-novalue-policy-" + suffix;
        String template = """
            Conditions:
              Never: !Equals [a, b]
            Resources:
              PolicyBucket:
                Type: AWS::S3::Bucket
                Properties:
                  BucketName: %s
              PolicyBucketPolicy:
                Type: AWS::S3::BucketPolicy
                Properties:
                  Bucket: !Ref PolicyBucket
                  PolicyDocument:
                    Version: 2012-10-17
                    Statement:
                      - Sid: DenyInsecureTransport
                        Effect: Deny
                        Principal: "*"
                        Action: s3:*
                        Resource: !Sub "${PolicyBucket.Arn}/*"
                        Condition: !If [Never, {Bool: {aws:SecureTransport: "false"}}, !Ref AWS::NoValue]
                      - !If [Never, {Effect: Allow, Principal: "*", Action: s3:GetObject}, !Ref AWS::NoValue]
            """.formatted(bucket);
        String stackId = stack("CreateStack", "cfn-novalue-policy-stack-" + suffix, template);
        awaitStatus(stackId, "CREATE_COMPLETE");

        bucketGet(bucket, "policy")
            .body(containsString("DenyInsecureTransport"))
            .body(not(containsString("Condition")))
            .body(not(containsString("GetObject")));
    }

    /** The ResourceStatusReason of the event for one resource reaching one status. */
    private static String failureReasonOf(String eventsXml, String logicalId, String status) {
        String marker = "<LogicalResourceId>" + logicalId + "</LogicalResourceId>";
        int from = 0;
        while (true) {
            int at = eventsXml.indexOf(marker, from);
            assertTrue(at > 0, logicalId + " never reached " + status + ": " + eventsXml);
            int memberStart = eventsXml.lastIndexOf("<member>", at);
            int memberEnd = eventsXml.indexOf("</member>", at);
            String member = eventsXml.substring(memberStart, memberEnd);
            if (member.contains("<ResourceStatus>" + status + "</ResourceStatus>")) {
                int reasonStart = member.indexOf("<ResourceStatusReason>");
                assertTrue(reasonStart > 0, logicalId + " has no reason: " + member);
                reasonStart += "<ResourceStatusReason>".length();
                return member.substring(reasonStart, member.indexOf("</ResourceStatusReason>", reasonStart));
            }
            from = memberEnd;
        }
    }

    /** The PhysicalResourceId of one member of a DescribeStackResources response. */
    private static String physicalIdOf(String xml, String logicalId) {
        String marker = "<LogicalResourceId>" + logicalId + "</LogicalResourceId>";
        int at = xml.indexOf(marker);
        assertTrue(at > 0, logicalId + " is not in the stack: " + xml);
        int memberStart = xml.lastIndexOf("<member>", at);
        int memberEnd = xml.indexOf("</member>", at);
        String member = xml.substring(memberStart, memberEnd);
        int idStart = member.indexOf("<PhysicalResourceId>");
        assertTrue(idStart > 0, logicalId + " has no physical id: " + member);
        idStart += "<PhysicalResourceId>".length();
        return member.substring(idStart, member.indexOf("</PhysicalResourceId>", idStart));
    }

    private static ValidatableResponse bucketGet(String bucket, String subresource) {
        return given().when().get("/" + bucket + "?" + subresource).then().statusCode(200);
    }

    private static String stackEvents(String stackId) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackEvents")
            .formParam("StackName", stackId)
        .when().post("/").then().statusCode(200).extract().asString();
    }

    private static String stack(String action, String stackName, String template) {
        String xml = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", action)
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .extract().asString();
        int start = xml.indexOf("<StackId>") + "<StackId>".length();
        return xml.substring(start, xml.indexOf("</StackId>", start));
    }
}

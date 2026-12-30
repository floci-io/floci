package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.IntStream;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Configuration templates, version lifecycle settings, tags and the storage bucket, each test in its own account. */
@QuarkusTest
class ElasticBeanstalkTemplatesIntegrationTest {

    private static final String STACK = "64bit Amazon Linux 2023 v4.4.0 running Python 3.13";
    private static final String ROLE = "arn:aws:iam::000000000000:role/eb-service";
    private static final String ENV_VARS = "aws:elasticbeanstalk:application:environment";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();

    @Test
    void aTemplateIsCreatedChangedAndDeleted() {
        application();
        XmlPath created = ok("CreateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "base",
                "SolutionStackName", STACK, "Description", "first",
                "OptionSettings.member.1.Namespace", ENV_VARS, "OptionSettings.member.1.OptionName", "STAGE",
                "OptionSettings.member.1.Value", "one",
                "OptionSettings.member.2.Namespace", "aws:autoscaling:asg",
                "OptionSettings.member.2.OptionName", "MinSize", "OptionSettings.member.2.Value", "2");
        assertEquals("base", created.getString("**.find { it.name() == 'TemplateName' }"));
        assertEquals(List.of("base"), templates());

        refused("CreateConfigurationTemplate", "InvalidParameterValue",
                "Configuration Template base already exists.", "ApplicationName", "shop", "TemplateName", "base",
                "SolutionStackName", STACK, "Description", "second");
        XmlPath read = settings("TemplateName", "base");
        assertEquals("first", text(read, "Description"));
        assertEquals(STACK, text(read, "SolutionStackName"));
        assertEquals("", text(read, "DeploymentStatus"));
        assertEquals("", text(read, "EnvironmentName"));
        assertEquals(Map.of("STAGE", "one", "MinSize", "2"), options(read));

        ok("UpdateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "base", "Description", "",
                "OptionSettings.member.1.Namespace", ENV_VARS, "OptionSettings.member.1.OptionName", "STAGE",
                "OptionSettings.member.1.Value", "two",
                "OptionsToRemove.member.1.Namespace", "aws:autoscaling:asg",
                "OptionsToRemove.member.1.OptionName", "MinSize");
        XmlPath updated = settings("TemplateName", "base");
        assertEquals(Map.of("STAGE", "two"), options(updated));
        assertEquals("", text(updated, "Description"));

        ok("DeleteConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "base");
        assertEquals(List.of(), templates());
        for (String operation : List.of("DescribeConfigurationSettings", "UpdateConfigurationTemplate",
                "DeleteConfigurationTemplate")) {
            refused(operation, "InvalidParameterValue", "No Configuration Template named 'shop/base' found.",
                    "ApplicationName", "shop", "TemplateName", "base");
        }
        refused("CreateConfigurationTemplate", "InvalidParameterValue", "No Application named 'absent' found.",
                "ApplicationName", "absent", "TemplateName", "base", "SolutionStackName", STACK);
        refused("CreateConfigurationTemplate", "InvalidParameterValue", "One of SolutionStackName, PlatformArn, "
                + "SourceConfiguration or EnvironmentId must be specified.",
                "ApplicationName", "shop", "TemplateName", "base");
        assertEquals("ValidationError", text(call(400, "DeleteConfigurationTemplate", "ApplicationName", "shop"),
                "Code"));
    }

    @Test
    void anEnvironmentTakesACopyOfItsTemplate() {
        application();
        template("base", "one", "SolutionStackName", STACK);
        XmlPath created = ok("CreateEnvironment", "ApplicationName", "shop", "EnvironmentName", "shop-prod",
                "TemplateName", "base");
        cleanup.register(() -> ok("TerminateEnvironment", "EnvironmentName", "shop-prod"));
        assertEquals(STACK, text(created, "SolutionStackName"));

        ok("UpdateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "base",
                "OptionSettings.member.1.Namespace", ENV_VARS, "OptionSettings.member.1.OptionName", "STAGE",
                "OptionSettings.member.1.Value", "two");
        assertEquals(Map.of("STAGE", "one"), options(settings("EnvironmentName", "shop-prod")));
        assertEquals("deployed", text(settings("EnvironmentName", "shop-prod"), "DeploymentStatus"));

        // A template made from the environment or from another template starts from its settings.
        template("copy", "three", "EnvironmentId", text(created, "EnvironmentId"));
        assertEquals(STACK, text(settings("TemplateName", "copy"), "SolutionStackName"));
        ok("CreateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", "again",
                "SourceConfiguration.ApplicationName", "shop", "SourceConfiguration.TemplateName", "copy");
        assertEquals(Map.of("STAGE", "three"), options(settings("TemplateName", "again")));
        refused("CreateConfigurationTemplate", "InvalidParameterValue",
                "SolutionStackName must match the solution stack of the source configuration template.",
                "ApplicationName", "shop", "TemplateName", "other", "SolutionStackName", "another stack",
                "SourceConfiguration.ApplicationName", "shop", "SourceConfiguration.TemplateName", "copy");

        ok("UpdateEnvironment", "EnvironmentName", "shop-prod", "TemplateName", "base");
        assertEquals(Map.of("STAGE", "two"), options(settings("EnvironmentName", "shop-prod")));
        ok("UpdateEnvironment", "EnvironmentName", "shop-prod", "OptionsToRemove.member.1.Namespace", ENV_VARS,
                "OptionsToRemove.member.1.OptionName", "STAGE");
        assertEquals(Map.of(), options(settings("EnvironmentName", "shop-prod")));
        String message = "No Configuration Template named 'shop/absent' found.";
        refused("UpdateEnvironment", "InvalidParameterValue", message, "EnvironmentName", "shop-prod",
                "TemplateName", "absent", "Description", "changed");
        assertEquals("", text(settings("EnvironmentName", "shop-prod"), "Description"));
        refused("CreateEnvironment", "InvalidParameterValue", message, "ApplicationName", "shop",
                "EnvironmentName", "shop-test", "TemplateName", "absent");
    }

    @Test
    void deployingATemplateReplacesTheSettingsAndThePlatform() {
        application();
        template("base", "one", "SolutionStackName", STACK);
        template("next", "two", "SolutionStackName", "another stack");
        ok("CreateEnvironment", "ApplicationName", "shop", "EnvironmentName", "shop-prod", "TemplateName", "base",
                "OptionSettings.member.1.Namespace", "aws:autoscaling:asg",
                "OptionSettings.member.1.OptionName", "MinSize", "OptionSettings.member.1.Value", "2");
        cleanup.register(() -> ok("TerminateEnvironment", "EnvironmentName", "shop-prod"));
        assertEquals(Map.of("STAGE", "one", "MinSize", "2"), options(settings("EnvironmentName", "shop-prod")));

        XmlPath updated = ok("UpdateEnvironment", "EnvironmentName", "shop-prod", "TemplateName", "next");
        assertEquals("another stack", text(updated, "SolutionStackName"));
        assertEquals(Map.of("STAGE", "two"), options(settings("EnvironmentName", "shop-prod")));

        updated = ok("UpdateEnvironment", "EnvironmentName", "shop-prod", "TemplateName", "next",
                "SolutionStackName", STACK);
        assertEquals(STACK, text(updated, "SolutionStackName"));
    }

    @Test
    void aVersionsDescriptionChangesAlone() {
        application();
        XmlPath created = ok("CreateApplicationVersion", "ApplicationName", "shop", "VersionLabel", "v1",
                "Description", "before");
        XmlPath updated = ok("UpdateApplicationVersion", "ApplicationName", "shop", "VersionLabel", "v1",
                "Description", "after");
        assertEquals("after", text(updated, "Description"));
        assertEquals(text(created, "DateCreated"), text(updated, "DateCreated"));
        assertEquals(arn("applicationversion/shop/v1"), text(updated, "ApplicationVersionArn"));
        refused("UpdateApplicationVersion", "InvalidParameterValue",
                "Application version with label 'v2' not found in application 'shop'",
                "ApplicationName", "shop", "VersionLabel", "v2", "Description", "after");
    }

    @Test
    void lifecycleSettingsDeleteOldVersionsAndTheirSource() {
        application();
        String noRole = "Parameter ServiceRole is invalid. Must be a valid IAM Role ARN.";
        String rule = "ResourceLifecycleConfig.VersionLifecycleConfig.MaxCountRule.";
        refused("UpdateApplicationResourceLifecycle", "InvalidParameterValue", noRole, "ApplicationName", "shop",
                rule + "Enabled", "true", rule + "MaxCount", "1");
        refused("CreateApplication", "InvalidParameterValue", noRole, "ApplicationName", "none",
                rule + "Enabled", "true", rule + "MaxCount", "1");
        refused("CreateApplication", "MissingParameter", rule + "Enabled is required.", "ApplicationName", "none",
                "ResourceLifecycleConfig.ServiceRole", ROLE, rule + "MaxCount", "1");
        assertEquals("", text(ok("DescribeApplications", "ApplicationNames.member.1", "none"), "ApplicationName"));

        ok("UpdateApplicationResourceLifecycle", "ApplicationName", "shop",
                "ResourceLifecycleConfig.ServiceRole", ROLE, rule + "Enabled", "true", rule + "MaxCount", "5");
        XmlPath updated = ok("UpdateApplicationResourceLifecycle", "ApplicationName", "shop",
                rule + "Enabled", "true", rule + "MaxCount", "1", rule + "DeleteSourceFromS3", "true");
        assertEquals("1", text(updated, "MaxCount"));
        XmlPath described = ok("DescribeApplications", "ApplicationNames.member.1", "shop");
        assertEquals(ROLE, text(described, "ServiceRole"));
        assertEquals("true", text(described, "DeleteSourceFromS3"));

        String bucket = text(ok("CreateStorageLocation"), "S3Bucket");
        cleanup.register(() -> s3(204, "DELETE", "/" + bucket));
        for (String label : List.of("v1", "v2", "v3")) {
            String object = "/" + bucket + "/" + label + ".zip";
            s3(200, "PUT", object);
            cleanup.register(() -> s3(204, "DELETE", object));
            ok("CreateApplicationVersion", "ApplicationName", "shop", "VersionLabel", label,
                    "SourceBundle.S3Bucket", bucket, "SourceBundle.S3Key", label + ".zip");
        }
        assertEquals(List.of("v2", "v3"), all(ok("DescribeApplicationVersions", "ApplicationName", "shop"),
                "VersionLabel"));
        s3(404, "HEAD", "/" + bucket + "/v1.zip");
        s3(200, "HEAD", "/" + bucket + "/v2.zip");
    }

    @Test
    void theStorageBucketIsMadeOnce() {
        String bucket = "elasticbeanstalk-us-east-1-" + account;
        assertEquals(bucket, text(ok("CreateStorageLocation"), "S3Bucket"));
        cleanup.register(() -> s3(204, "DELETE", "/" + bucket));
        assertEquals(bucket, text(ok("CreateStorageLocation"), "S3Bucket"));
        s3(200, "HEAD", "/" + bucket);
    }

    @Test
    void everyResourceIsTaggedByItsArn() {
        application();
        template("base", "one", "SolutionStackName", STACK);
        ok("CreateApplicationVersion", "ApplicationName", "shop", "VersionLabel", "v1");
        ok("CreateEnvironment", "ApplicationName", "shop", "EnvironmentName", "shop-prod");
        cleanup.register(() -> ok("TerminateEnvironment", "EnvironmentName", "shop-prod"));
        for (String resource : List.of("application/shop", "applicationversion/shop/v1",
                "configurationtemplate/shop/base", "environment/shop/shop-prod")) {
            String arn = arn(resource);
            ok("UpdateTagsForResource", "ResourceArn", arn, "TagsToAdd.member.1.Key", "keep",
                    "TagsToAdd.member.1.Value", "1", "TagsToAdd.member.2.Key", "drop", "TagsToAdd.member.2.Value", "1");
            ok("UpdateTagsForResource", "ResourceArn", arn, "TagsToAdd.member.1.Key", "keep",
                    "TagsToAdd.member.1.Value", "2", "TagsToRemove.member.1", "drop",
                    "TagsToRemove.member.2", "absent");
            assertEquals(Map.of("keep", "2"), tags(arn), resource);
        }

        String shop = arn("application/shop");
        refused("UpdateTagsForResource", "InvalidParameterValue",
                "A tag with the same key can't be added and removed in a single operation.", "ResourceArn", shop,
                "TagsToAdd.member.1.Key", "keep", "TagsToAdd.member.1.Value", "3", "TagsToRemove.member.1", "keep");
        String[] many = IntStream.rangeClosed(1, 50).boxed().flatMap(index -> List.of(
                "TagsToAdd.member." + index + ".Key", "k" + index,
                "TagsToAdd.member." + index + ".Value", "v").stream()).toArray(String[]::new);
        String[] request = new String[many.length + 2];
        request[0] = "ResourceArn";
        request[1] = shop;
        System.arraycopy(many, 0, request, 2, many.length);
        refused("UpdateTagsForResource", "TooManyTagsException", "The maximum number of tags per resource is "
                + "exceeded. The number of allowed tags is 50.", request);
        refused("UpdateTagsForResource", "InvalidParameterValue",
                "The tag key 'aws:x' is invalid: keys cannot begin with 'aws:' or 'elasticbeanstalk:'.",
                "ResourceArn", shop, "TagsToAdd.member.1.Key", "aws:x", "TagsToAdd.member.1.Value", "1");
        assertEquals(Map.of("keep", "2"), tags(shop));
    }

    @Test
    void tagsAreCheckedOnCreationAndKeepTheirOrder() {
        application();
        String message = "The tag key 'aws:x' is invalid: keys cannot begin with 'aws:' or 'elasticbeanstalk:'.";
        refused("CreateApplication", "InvalidParameterValue", message, "ApplicationName", "none",
                "Tags.member.1.Key", "aws:x", "Tags.member.1.Value", "1");
        refused("CreateApplicationVersion", "InvalidParameterValue", message, "ApplicationName", "shop",
                "VersionLabel", "v1", "Tags.member.1.Key", "aws:x", "Tags.member.1.Value", "1");
        refused("CreateEnvironment", "InvalidParameterValue", message, "ApplicationName", "shop",
                "EnvironmentName", "shop-prod", "Tags.member.1.Key", "aws:x", "Tags.member.1.Value", "1");
        assertEquals("", text(ok("DescribeApplicationVersions", "ApplicationName", "shop"), "VersionLabel"));
        assertEquals("", text(ok("DescribeEnvironments", "ApplicationName", "shop"), "EnvironmentName"));

        List<String> keys = List.of("zone", "team", "app", "stage", "cost", "owner");
        List<String> request = new ArrayList<>(List.of("ApplicationName", "shop", "TemplateName", "base",
                "SolutionStackName", STACK));
        IntStream.range(0, keys.size()).forEach(index -> request.addAll(List.of(
                "Tags.member." + (index + 1) + ".Key", keys.get(index), "Tags.member." + (index + 1) + ".Value", "v")));
        ok("CreateConfigurationTemplate", request.toArray(String[]::new));
        assertEquals(keys, all(ok("ListTagsForResource", "ResourceArn", arn("configurationtemplate/shop/base")),
                "Key"));
    }

    @Test
    void anArnThatNamesNothingTaggableIsRefused() {
        application();
        String topic = "arn:aws:sns:us-east-1:" + account + ":alerts";
        String stack = "arn:aws:elasticbeanstalk:us-east-1::solutionstack/none";
        refused("ListTagsForResource", "InvalidParameterValue",
                "The name '" + topic + "' isn't a valid ARN of an Elastic Beanstalk resource.", "ResourceArn", topic);
        refused("ListTagsForResource", "ResourceTypeNotSupportedException",
                "Tags aren't supported for the resource type of the ARN '" + stack + "'.", "ResourceArn", stack);
        for (String arn : List.of(arn("application/absent"), arn("applicationversion/shop/v1"),
                arn("configurationtemplate/shop/base"), arn("environment/shop/shop-prod"),
                arn("application/shop").replace("us-east-1", "us-west-2"),
                arn("application/shop").replace(account, "111122223333"))) {
            refused("ListTagsForResource", "ResourceNotFoundException", "Resource not found for ARN '" + arn + "'.",
                    "ResourceArn", arn);
        }
    }

    private void application() {
        ok("CreateApplication", "ApplicationName", "shop");
        cleanup.register(() -> ok("DeleteApplication", "ApplicationName", "shop", "TerminateEnvByForce", "true"));
    }

    private void template(String name, String stage, String source, String value) {
        ok("CreateConfigurationTemplate", "ApplicationName", "shop", "TemplateName", name, source, value,
                "OptionSettings.member.1.Namespace", ENV_VARS, "OptionSettings.member.1.OptionName", "STAGE",
                "OptionSettings.member.1.Value", stage);
    }

    private XmlPath settings(String member, String name) {
        return ok("DescribeConfigurationSettings", "ApplicationName", "shop", member, name);
    }

    private List<String> templates() {
        return ok("DescribeApplications", "ApplicationNames.member.1", "shop")
                .getList("**.findAll { it.name() == 'ConfigurationTemplates' }.member", String.class);
    }

    private Map<String, String> tags(String arn) {
        XmlPath listed = ok("ListTagsForResource", "ResourceArn", arn);
        assertEquals(arn, text(listed, "ResourceArn"));
        return pairs(all(listed, "Key"), all(listed, "Value"));
    }

    private static Map<String, String> options(XmlPath settings) {
        return pairs(all(settings, "OptionName"), all(settings, "Value"));
    }

    private static Map<String, String> pairs(List<String> names, List<String> values) {
        assertEquals(names.size(), values.size());
        Map<String, String> pairs = new TreeMap<>();
        IntStream.range(0, names.size()).forEach(index -> pairs.put(names.get(index), values.get(index)));
        return pairs;
    }

    private static List<String> all(XmlPath answer, String element) {
        return answer.getList("**.findAll { it.name() == '" + element + "' }", String.class);
    }

    /** The first element of the name, empty for none. */
    private static String text(XmlPath answer, String element) {
        List<String> found = all(answer, element);
        return found.isEmpty() ? "" : found.getFirst();
    }

    private String arn(String resource) {
        return "arn:aws:elasticbeanstalk:us-east-1:" + account + ":" + resource;
    }

    private XmlPath ok(String action, String... members) {
        return call(200, action, members);
    }

    private void refused(String action, String code, String message, String... members) {
        XmlPath answer = call(400, action, members);
        assertEquals(code, text(answer, "Code"));
        assertEquals(message, text(answer, "Message"));
    }

    private XmlPath call(int status, String action, String... members) {
        Map<String, String> form = new TreeMap<>(Map.of("Action", action));
        IntStream.range(0, members.length / 2).forEach(index -> form.put(members[2 * index], members[2 * index + 1]));
        return given().header("Authorization", EnforcementFixtures.auth(account, "elasticbeanstalk"))
                .formParams(form).when().post("/").then().statusCode(status).extract().xmlPath();
    }

    private void s3(int status, String method, String path) {
        given().header("Authorization", EnforcementFixtures.auth(account, "s3"))
                .when().request(method, path).then().statusCode(status);
    }
}

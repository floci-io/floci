package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsQueryBooleans;
import io.floci.aws.core.common.AwsQueryResponse;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplication;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkApplicationVersion;
import io.floci.aws.services.elasticbeanstalk.model.BeanstalkEnvironment;
import io.floci.aws.services.elasticbeanstalk.model.ConfigurationOptionSetting;
import io.floci.aws.services.elasticbeanstalk.model.ResourceLifecycle;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@ApplicationScoped
public class ElasticBeanstalkQueryHandler {

    private static final Logger LOG = Logger.getLogger(ElasticBeanstalkQueryHandler.class);
    private static final String NS = AwsNamespaces.ELASTIC_BEANSTALK;
    private static final DateTimeFormatter ISO_FMT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

    private final ElasticBeanstalkService service;

    @Inject
    ElasticBeanstalkQueryHandler(ElasticBeanstalkService service) {
        this.service = service;
    }

    public Response handle(String action, MultivaluedMap<String, String> p, String region) {
        LOG.debugv("Elastic Beanstalk action: {0}", action);
        try {
            ElasticBeanstalkRequestShapes.check(action, p);
            return switch (action) {
                case "CreateApplication" -> createApplication(p, region);
                case "DescribeApplications" -> describeApplications(p, region);
                case "UpdateApplication" -> updateApplication(p, region);
                case "DeleteApplication" -> deleteApplication(p, region);
                case "CreateApplicationVersion" -> createApplicationVersion(p, region);
                case "DescribeApplicationVersions" -> describeApplicationVersions(p, region);
                case "DeleteApplicationVersion" -> deleteApplicationVersion(p, region);
                case "UpdateApplicationVersion" -> updateApplicationVersion(p, region);
                case "UpdateApplicationResourceLifecycle" -> updateApplicationResourceLifecycle(p, region);
                case "CreateConfigurationTemplate" -> createConfigurationTemplate(p, region);
                case "UpdateConfigurationTemplate" -> updateConfigurationTemplate(p, region);
                case "DeleteConfigurationTemplate" -> deleteConfigurationTemplate(p, region);
                case "ListTagsForResource" -> listTagsForResource(p, region);
                case "UpdateTagsForResource" -> updateTagsForResource(p, region);
                case "CreateStorageLocation" -> createStorageLocation(region);
                case "CreateEnvironment" -> createEnvironment(p, region);
                case "DescribeEnvironments" -> describeEnvironments(p, region);
                case "UpdateEnvironment" -> updateEnvironment(p, region);
                case "TerminateEnvironment" -> terminateEnvironment(p, region);
                case "DescribeConfigurationSettings" -> describeConfigurationSettings(p, region);
                case "CheckDNSAvailability" -> checkDnsAvailability(p, region);
                case "ListAvailableSolutionStacks" -> listAvailableSolutionStacks();
                default -> AwsQueryResponse.error("UnsupportedOperation",
                        "Operation " + action + " is not supported.", NS, 400);
            };
        } catch (AwsException e) {
            return AwsQueryResponse.error(e.getErrorCode(), e.getMessage(), NS, e.getHttpStatus());
        } catch (Exception e) {
            LOG.errorv(e, "Unexpected error in Elastic Beanstalk {0}", action);
            return AwsQueryResponse.error("InternalFailure", e.getMessage(), NS, 500);
        }
    }

    private Response createApplication(MultivaluedMap<String, String> p, String region) {
        BeanstalkApplication app = service.createApplication(region, p.getFirst("ApplicationName"),
                p.getFirst("Description"), parseTags(p, "Tags"), parseLifecycle(p));
        return ok(AwsQueryResponse.envelope("CreateApplication", NS,
                new XmlBuilder().start("Application").raw(applicationInnerXml(app, region)).end("Application")
                        .build()));
    }

    private Response describeApplications(MultivaluedMap<String, String> p, String region) {
        XmlBuilder xml = new XmlBuilder().start("Applications");
        for (BeanstalkApplication app : service.describeApplications(region, memberList(p, "ApplicationNames"))) {
            xml.start("member").raw(applicationInnerXml(app, region)).end("member");
        }
        xml.end("Applications");
        return ok(AwsQueryResponse.envelope("DescribeApplications", NS, xml.build()));
    }

    private Response updateApplication(MultivaluedMap<String, String> p, String region) {
        BeanstalkApplication app = service.updateApplication(region, p.getFirst("ApplicationName"),
                p.getFirst("Description"));
        return ok(AwsQueryResponse.envelope("UpdateApplication", NS,
                new XmlBuilder().start("Application").raw(applicationInnerXml(app, region)).end("Application")
                        .build()));
    }

    private Response deleteApplication(MultivaluedMap<String, String> p, String region) {
        service.deleteApplication(region, p.getFirst("ApplicationName"),
                "true".equalsIgnoreCase(p.getFirst("TerminateEnvByForce")));
        return ok(AwsQueryResponse.envelopeEmptyResult("DeleteApplication", NS));
    }

    private Response createApplicationVersion(MultivaluedMap<String, String> p, String region) {
        BeanstalkApplicationVersion version = service.createApplicationVersion(region,
                p.getFirst("ApplicationName"),
                p.getFirst("VersionLabel"),
                p.getFirst("Description"),
                "true".equalsIgnoreCase(p.getFirst("AutoCreateApplication")),
                p.getFirst("SourceBundle.S3Bucket"),
                p.getFirst("SourceBundle.S3Key"),
                parseTags(p, "Tags"));
        return ok(AwsQueryResponse.envelope("CreateApplicationVersion", NS,
                new XmlBuilder().start("ApplicationVersion")
                        .raw(applicationVersionInnerXml(version, region))
                        .end("ApplicationVersion").build()));
    }

    private Response describeApplicationVersions(MultivaluedMap<String, String> p, String region) {
        XmlBuilder xml = new XmlBuilder().start("ApplicationVersions");
        for (BeanstalkApplicationVersion version : service.describeApplicationVersions(region,
                p.getFirst("ApplicationName"), memberList(p, "VersionLabels"))) {
            xml.start("member").raw(applicationVersionInnerXml(version, region)).end("member");
        }
        xml.end("ApplicationVersions");
        return ok(AwsQueryResponse.envelope("DescribeApplicationVersions", NS, xml.build()));
    }

    private Response deleteApplicationVersion(MultivaluedMap<String, String> p, String region) {
        service.deleteApplicationVersion(region, p.getFirst("ApplicationName"), p.getFirst("VersionLabel"));
        return ok(AwsQueryResponse.envelopeEmptyResult("DeleteApplicationVersion", NS));
    }

    private Response createEnvironment(MultivaluedMap<String, String> p, String region) {
        BeanstalkEnvironment env = service.createEnvironment(region,
                p.getFirst("ApplicationName"),
                p.getFirst("EnvironmentName"),
                p.getFirst("Description"),
                p.getFirst("CNAMEPrefix"),
                p.getFirst("SolutionStackName"),
                p.getFirst("PlatformArn"),
                p.getFirst("TemplateName"),
                p.getFirst("VersionLabel"),
                parseOptions(p, "OptionSettings"),
                parseOptions(p, "OptionsToRemove"),
                parseTags(p, "Tags"));
        return ok(AwsQueryResponse.envelope("CreateEnvironment", NS, environmentInnerXml(env)));
    }

    private Response describeEnvironments(MultivaluedMap<String, String> p, String region) {
        XmlBuilder xml = new XmlBuilder().start("Environments");
        for (BeanstalkEnvironment env : service.describeEnvironments(region,
                p.getFirst("ApplicationName"),
                memberList(p, "EnvironmentNames"),
                memberList(p, "EnvironmentIds"),
                p.getFirst("VersionLabel"),
                "true".equalsIgnoreCase(p.getFirst("IncludeDeleted")))) {
            xml.start("member").raw(environmentInnerXml(env)).end("member");
        }
        xml.end("Environments");
        return ok(AwsQueryResponse.envelope("DescribeEnvironments", NS, xml.build()));
    }

    private Response updateEnvironment(MultivaluedMap<String, String> p, String region) {
        BeanstalkEnvironment env = service.updateEnvironment(region,
                p.getFirst("EnvironmentName"),
                p.getFirst("EnvironmentId"),
                p.getFirst("Description"),
                p.getFirst("VersionLabel"),
                p.getFirst("SolutionStackName"),
                p.getFirst("PlatformArn"),
                p.getFirst("TemplateName"),
                parseOptions(p, "OptionSettings"),
                parseOptions(p, "OptionsToRemove"));
        return ok(AwsQueryResponse.envelope("UpdateEnvironment", NS, environmentInnerXml(env)));
    }

    private Response terminateEnvironment(MultivaluedMap<String, String> p, String region) {
        BeanstalkEnvironment env = service.terminateEnvironment(region,
                p.getFirst("EnvironmentName"), p.getFirst("EnvironmentId"));
        return ok(AwsQueryResponse.envelope("TerminateEnvironment", NS, environmentInnerXml(env)));
    }

    private Response describeConfigurationSettings(MultivaluedMap<String, String> p, String region) {
        ConfigurationSettings settings = service.describeConfigurationSettings(region,
                p.getFirst("ApplicationName"), p.getFirst("EnvironmentName"), p.getFirst("TemplateName"));
        return ok(AwsQueryResponse.envelope("DescribeConfigurationSettings", NS, new XmlBuilder()
                .start("ConfigurationSettings").start("member").raw(settingsInnerXml(settings))
                .end("member").end("ConfigurationSettings").build()));
    }

    private Response createConfigurationTemplate(MultivaluedMap<String, String> p, String region) {
        ConfigurationSettings settings = service.createConfigurationTemplate(region,
                p.getFirst("ApplicationName"),
                p.getFirst("TemplateName"),
                new ElasticBeanstalkService.TemplateSource(p.getFirst("SolutionStackName"),
                        p.getFirst("PlatformArn"), p.getFirst("EnvironmentId"),
                        p.getFirst("SourceConfiguration.ApplicationName"),
                        p.getFirst("SourceConfiguration.TemplateName")),
                p.getFirst("Description"),
                parseOptions(p, "OptionSettings"),
                parseTags(p, "Tags"));
        return ok(AwsQueryResponse.envelope("CreateConfigurationTemplate", NS, settingsInnerXml(settings)));
    }

    private Response updateConfigurationTemplate(MultivaluedMap<String, String> p, String region) {
        ConfigurationSettings settings = service.updateConfigurationTemplate(region,
                p.getFirst("ApplicationName"), p.getFirst("TemplateName"), p.getFirst("Description"),
                parseOptions(p, "OptionSettings"), parseOptions(p, "OptionsToRemove"));
        return ok(AwsQueryResponse.envelope("UpdateConfigurationTemplate", NS, settingsInnerXml(settings)));
    }

    private Response deleteConfigurationTemplate(MultivaluedMap<String, String> p, String region) {
        service.deleteConfigurationTemplate(region, p.getFirst("ApplicationName"), p.getFirst("TemplateName"));
        return ok(AwsQueryResponse.envelopeNoResult("DeleteConfigurationTemplate", NS));
    }

    private Response updateApplicationVersion(MultivaluedMap<String, String> p, String region) {
        BeanstalkApplicationVersion version = service.updateApplicationVersion(region,
                p.getFirst("ApplicationName"), p.getFirst("VersionLabel"), p.getFirst("Description"));
        return ok(AwsQueryResponse.envelope("UpdateApplicationVersion", NS,
                new XmlBuilder().start("ApplicationVersion")
                        .raw(applicationVersionInnerXml(version, region))
                        .end("ApplicationVersion").build()));
    }

    private Response updateApplicationResourceLifecycle(MultivaluedMap<String, String> p, String region) {
        String applicationName = p.getFirst("ApplicationName");
        ResourceLifecycle changes = parseLifecycle(p);
        ResourceLifecycle lifecycle = service.updateResourceLifecycle(region, applicationName,
                changes == null ? new ResourceLifecycle(null, null, null) : changes);
        return ok(AwsQueryResponse.envelope("UpdateApplicationResourceLifecycle", NS, new XmlBuilder()
                .elem("ApplicationName", applicationName).raw(lifecycleXml(lifecycle)).build()));
    }

    private Response listTagsForResource(MultivaluedMap<String, String> p, String region) {
        String arn = p.getFirst("ResourceArn");
        XmlBuilder xml = new XmlBuilder().elem("ResourceArn", arn).start("ResourceTags");
        service.listTags(region, arn).forEach((key, value) ->
                xml.start("member").elem("Key", key).elem("Value", value).end("member"));
        return ok(AwsQueryResponse.envelope("ListTagsForResource", NS, xml.end("ResourceTags").build()));
    }

    private Response updateTagsForResource(MultivaluedMap<String, String> p, String region) {
        service.updateTags(region, p.getFirst("ResourceArn"), parseTags(p, "TagsToAdd"),
                memberList(p, "TagsToRemove"));
        return ok(AwsQueryResponse.envelopeNoResult("UpdateTagsForResource", NS));
    }

    private Response createStorageLocation(String region) {
        return ok(AwsQueryResponse.envelope("CreateStorageLocation", NS,
                new XmlBuilder().elem("S3Bucket", service.createStorageLocation(region)).build()));
    }

    private static String settingsInnerXml(ConfigurationSettings settings) {
        XmlBuilder xml = new XmlBuilder()
                .elem("SolutionStackName", settings.solutionStackName())
                .elem("PlatformArn", settings.platformArn())
                .elem("ApplicationName", settings.applicationName())
                .elem("TemplateName", settings.templateName())
                .elem("Description", settings.description())
                .elem("EnvironmentName", settings.environmentName())
                .elem("DeploymentStatus", settings.environmentName() == null ? null : "deployed")
                .elem("DateCreated", ISO_FMT.format(settings.dateCreated()))
                .elem("DateUpdated", ISO_FMT.format(settings.dateUpdated()))
                .start("OptionSettings");
        appendOptionSettings(xml, settings.optionSettings());
        return xml.end("OptionSettings").build();
    }

    private Response checkDnsAvailability(MultivaluedMap<String, String> p, String region) {
        String cnamePrefix = p.getFirst("CNAMEPrefix");
        boolean available = service.isCnameAvailable(cnamePrefix, region);
        String result = new XmlBuilder()
                .elem("Available", available)
                .elem("FullyQualifiedCNAME", cnamePrefix + ".elasticbeanstalk.local")
                .build();
        return ok(AwsQueryResponse.envelope("CheckDNSAvailability", NS, result));
    }

    private Response listAvailableSolutionStacks() {
        XmlBuilder xml = new XmlBuilder()
                .start("SolutionStacks");
        for (String stack : service.listAvailableSolutionStacks()) {
            xml.elem("member", stack);
        }
        xml.end("SolutionStacks").start("SolutionStackDetails").end("SolutionStackDetails");
        return ok(AwsQueryResponse.envelope("ListAvailableSolutionStacks", NS, xml.build()));
    }

    private String applicationInnerXml(BeanstalkApplication app, String region) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ApplicationName", app.getApplicationName())
                .elem("ApplicationArn", app.getApplicationArn())
                .elem("Description", app.getDescription())
                .elem("DateCreated", ISO_FMT.format(app.getDateCreated()))
                .elem("DateUpdated", ISO_FMT.format(app.getDateUpdated()))
                .start("Versions");
        for (String version : app.getVersions()) {
            xml.elem("member", version);
        }
        xml.end("Versions").start("ConfigurationTemplates");
        for (String template : service.templateNames(region, app)) {
            xml.elem("member", template);
        }
        xml.end("ConfigurationTemplates");
        if (app.getResourceLifecycle() != null) {
            xml.raw(lifecycleXml(app.getResourceLifecycle()));
        }
        return xml.build();
    }

    private static String lifecycleXml(ResourceLifecycle lifecycle) {
        XmlBuilder xml = new XmlBuilder().start("ResourceLifecycleConfig")
                .elem("ServiceRole", lifecycle.serviceRole())
                .start("VersionLifecycleConfig");
        appendRule(xml, "MaxCountRule", "MaxCount", lifecycle.maxCount());
        appendRule(xml, "MaxAgeRule", "MaxAgeInDays", lifecycle.maxAge());
        return xml.end("VersionLifecycleConfig").end("ResourceLifecycleConfig").build();
    }

    private static void appendRule(XmlBuilder xml, String name, String limit, ResourceLifecycle.Rule rule) {
        if (rule == null) {
            return;
        }
        xml.start(name).elem("Enabled", rule.enabled());
        if (rule.limit() != null) {
            xml.elem(limit, rule.limit());
        }
        xml.elem("DeleteSourceFromS3", rule.deleteSourceFromS3()).end(name);
    }

    private String applicationVersionInnerXml(BeanstalkApplicationVersion version, String region) {
        XmlBuilder xml = new XmlBuilder()
                .elem("ApplicationVersionArn", service.versionArn(region, version))
                .elem("ApplicationName", version.getApplicationName())
                .elem("VersionLabel", version.getVersionLabel())
                .elem("Description", version.getDescription())
                .elem("DateCreated", ISO_FMT.format(version.getDateCreated()))
                .elem("DateUpdated", ISO_FMT.format(version.getDateUpdated()))
                .elem("Status", version.getStatus());
        if (version.getSourceBundleBucket() != null || version.getSourceBundleKey() != null) {
            xml.start("SourceBundle")
                    .elem("S3Bucket", version.getSourceBundleBucket())
                    .elem("S3Key", version.getSourceBundleKey())
               .end("SourceBundle");
        }
        return xml.build();
    }

    private static String environmentInnerXml(BeanstalkEnvironment env) {
        return new XmlBuilder()
                .elem("EnvironmentName", env.getEnvironmentName())
                .elem("EnvironmentId", env.getEnvironmentId())
                .elem("EnvironmentArn", env.getEnvironmentArn())
                .elem("ApplicationName", env.getApplicationName())
                .elem("VersionLabel", env.getVersionLabel())
                .elem("SolutionStackName", env.getSolutionStackName())
                .elem("PlatformArn", env.getPlatformArn())
                .elem("TemplateName", env.getTemplateName())
                .elem("Description", env.getDescription())
                .elem("EndpointURL", env.getEndpointUrl())
                .elem("CNAME", env.getCname())
                .elem("Status", env.getStatus())
                .elem("Health", env.getHealth())
                .elem("HealthStatus", env.getHealthStatus())
                .elem("AbortableOperationInProgress", false)
                .elem("DateCreated", ISO_FMT.format(env.getDateCreated()))
                .elem("DateUpdated", ISO_FMT.format(env.getDateUpdated()))
                .start("Tier")
                  .elem("Name", "WebServer")
                  .elem("Type", "Standard")
                  .elem("Version", "1.0")
                .end("Tier")
                .build();
    }

    private static void appendOptionSettings(XmlBuilder xml, List<ConfigurationOptionSetting> settings) {
        for (ConfigurationOptionSetting setting : settings) {
            xml.start("member")
                    .elem("Namespace", setting.getNamespace())
                    .elem("OptionName", setting.getOptionName())
                    .elem("ResourceName", setting.getResourceName())
                    .elem("Value", setting.getValue())
               .end("member");
        }
    }

    private static List<String> memberList(MultivaluedMap<String, String> p, String prefix) {
        List<String> values = new ArrayList<>();
        for (int i = 1; ; i++) {
            String value = p.getFirst(prefix + ".member." + i);
            if (value == null) {
                break;
            }
            values.add(value);
        }
        return values;
    }

    /** The {@code ResourceLifecycleConfig} of a request, null when it gives none. */
    private static ResourceLifecycle parseLifecycle(MultivaluedMap<String, String> p) {
        String prefix = "ResourceLifecycleConfig.";
        if (p.keySet().stream().noneMatch(key -> key.startsWith(prefix))) {
            return null;
        }
        return new ResourceLifecycle(p.getFirst(prefix + "ServiceRole"),
                parseRule(p, prefix + "VersionLifecycleConfig.MaxCountRule.", "MaxCount"),
                parseRule(p, prefix + "VersionLifecycleConfig.MaxAgeRule.", "MaxAgeInDays"));
    }

    private static ResourceLifecycle.Rule parseRule(MultivaluedMap<String, String> p, String prefix, String limit) {
        String enabled = p.getFirst(prefix + "Enabled");
        if (enabled == null) {
            if (p.keySet().stream().anyMatch(key -> key.startsWith(prefix))) {
                throw new AwsException("MissingParameter", prefix + "Enabled is required.", 400);
            }
            return null;
        }
        String deleteSource = p.getFirst(prefix + "DeleteSourceFromS3");
        return new ResourceLifecycle.Rule(AwsQueryBooleans.parse(enabled), parseLimit(p, prefix + limit),
                deleteSource != null && AwsQueryBooleans.parse(deleteSource));
    }

    private static Integer parseLimit(MultivaluedMap<String, String> p, String param) {
        String value = p.getFirst(param);
        if (value == null) {
            return null;
        }
        try {
            int limit = Integer.parseInt(value.trim());
            if (limit > 0) {
                return limit;
            }
        } catch (NumberFormatException e) {
            LOG.debugv(e, "{0} is no integer", param);
        }
        throw new AwsException("InvalidParameterValue", "Parameter " + param + " must be a positive integer.", 400);
    }

    private static Map<String, String> parseTags(MultivaluedMap<String, String> p, String list) {
        Map<String, String> tags = new LinkedHashMap<>();
        for (int i = 1; ; i++) {
            String key = p.getFirst(list + ".member." + i + ".Key");
            String value = p.getFirst(list + ".member." + i + ".Value");
            if (key == null && value == null) {
                break;
            }
            if (key != null) {
                tags.put(key, value != null ? value : "");
            }
        }
        return tags;
    }

    private static List<ConfigurationOptionSetting> parseOptions(MultivaluedMap<String, String> p, String list) {
        List<ConfigurationOptionSetting> settings = new ArrayList<>();
        for (int i = 1; ; i++) {
            String prefix = list + ".member." + i + ".";
            String namespace = p.getFirst(prefix + "Namespace");
            String optionName = p.getFirst(prefix + "OptionName");
            String resourceName = p.getFirst(prefix + "ResourceName");
            String value = p.getFirst(prefix + "Value");
            if (namespace == null && optionName == null && resourceName == null && value == null) {
                break;
            }
            settings.add(new ConfigurationOptionSetting(namespace, optionName, resourceName, value));
        }
        return settings;
    }

    private static Response ok(String xml) {
        return Response.ok(xml).build();
    }
}

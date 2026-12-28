package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.SecurityGroup;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.kinesisanalytics.model.FlinkApplication;
import io.floci.aws.services.kinesisanalytics.model.LoggingOption;
import io.floci.aws.services.kinesisanalytics.model.VpcConfiguration;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/** Reads and changes the logging options and VPC configurations of a Managed Service for Apache Flink application. */
@ApplicationScoped
public class ApplicationConfigurations {

    private static final String LOG_GROUP = "log-group:";
    private static final String LOG_STREAM = ":log-stream:";

    private final KinesisAnalyticsV2Service service;
    private final Ec2Service ec2;
    private final RegionResolver regionResolver;

    @Inject
    public ApplicationConfigurations(KinesisAnalyticsV2Service service, Ec2Service ec2,
                                     RegionResolver regionResolver) {
        this.service = service;
        this.ec2 = ec2;
        this.regionResolver = regionResolver;
    }

    /** The log group and stream a log stream's ARN names. */
    public record LogDestination(String accountId, String region, String group, String stream) {
    }

    /** What {@code logStreamArn} names, or empty when it is not the ARN of a log stream. */
    public static Optional<LogDestination> logDestination(String logStreamArn) {
        if (!AwsArnUtils.looksLikeArn(logStreamArn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(logStreamArn);
        } catch (IllegalArgumentException ignored) {
            // Too few fields for a log stream, which the caller refuses.
            return Optional.empty();
        }
        int stream = arn.resource().indexOf(LOG_STREAM);
        if (!"logs".equals(arn.service()) || !arn.resource().startsWith(LOG_GROUP) || stream <= LOG_GROUP.length()
                || stream + LOG_STREAM.length() == arn.resource().length()) {
            return Optional.empty();
        }
        return Optional.of(new LogDestination(arn.accountId(), arn.region(),
                arn.resource().substring(LOG_GROUP.length(), stream),
                arn.resource().substring(stream + LOG_STREAM.length())));
    }

    /** The logging options of a new application. */
    List<LoggingOption> newLoggingOptions(JsonNode options, String region) {
        List<LoggingOption> created = new ArrayList<>();
        for (JsonNode option : options) {
            created.add(new LoggingOption(id(1, created.size() + 1), logStreamArn(option.path("LogStreamARN"), region)));
        }
        return List.copyOf(created);
    }

    /** The VPC configurations of a new application. */
    List<VpcConfiguration> newVpcConfigurations(JsonNode configurations, String region) {
        List<VpcConfiguration> created = new ArrayList<>();
        for (JsonNode configuration : configurations) {
            created.add(vpcConfiguration(id(1, created.size() + 1),
                    JsonNodes.asTexts(configuration.path("SubnetIds")),
                    JsonNodes.asTexts(configuration.path("SecurityGroupIds")), region));
        }
        return List.copyOf(created);
    }

    /** The application's logging options with the streams UpdateApplication gives them, or null when it gives none. */
    List<LoggingOption> updatedLoggingOptions(FlinkApplication app, JsonNode updates, String region) {
        if (updates.isEmpty()) {
            return null;
        }
        List<LoggingOption> options = new ArrayList<>(app.getLoggingOptions());
        for (JsonNode update : updates) {
            String id = JsonNodes.asText(update.path("CloudWatchLoggingOptionId"), null);
            int index = indexOf(options, LoggingOption::id, id, "The CloudWatchLoggingOptionId '" + id
                    + "' that you would like to update doesn't exist, please choose correct CloudWatchLoggingOptionId "
                    + "to update.");
            if (update.hasNonNull("LogStreamARNUpdate")) {
                options.set(index, new LoggingOption(id, logStreamArn(update.path("LogStreamARNUpdate"), region)));
            }
        }
        return List.copyOf(options);
    }

    /** The application's VPC configurations as UpdateApplication changes them, or null when it changes none. */
    List<VpcConfiguration> updatedVpcConfigurations(FlinkApplication app, JsonNode updates, String region) {
        if (updates.isEmpty()) {
            return null;
        }
        List<VpcConfiguration> configurations = new ArrayList<>(app.getVpcConfigurations());
        for (JsonNode update : updates) {
            String id = JsonNodes.asText(update.path("VpcConfigurationId"), null);
            int index = indexOf(configurations, VpcConfiguration::id, id,
                    "The VpcConfigurationId '" + id + "' that you would like to update doesn't exist.");
            VpcConfiguration current = configurations.get(index);
            configurations.set(index, vpcConfiguration(id,
                    update.hasNonNull("SubnetIdUpdates")
                            ? JsonNodes.asTexts(update.path("SubnetIdUpdates")) : current.subnetIds(),
                    update.hasNonNull("SecurityGroupIdUpdates")
                            ? JsonNodes.asTexts(update.path("SecurityGroupIdUpdates")) : current.securityGroupIds(),
                    region));
        }
        return List.copyOf(configurations);
    }

    FlinkApplication addLoggingOption(JsonNode request, String region) {
        String arn = logStreamArn(request.path("CloudWatchLoggingOption").path("LogStreamARN"), region);
        return change(request, region, app -> {
            List<LoggingOption> options = new ArrayList<>(app.getLoggingOptions());
            options.add(new LoggingOption(id(app.getApplicationVersionId() + 1, 1), arn));
            app.setLoggingOptions(List.copyOf(options));
        });
    }

    FlinkApplication deleteLoggingOption(JsonNode request, String region) {
        String id = JsonNodes.asText(request.path("CloudWatchLoggingOptionId"));
        return change(request, region, app -> {
            if (app.getLoggingOptions().isEmpty()) {
                throw invalid("There are no CloudWatchLoggingOptions associated with the Application that you would "
                        + "like to Delete.");
            }
            app.setLoggingOptions(without(app.getLoggingOptions(), LoggingOption::id, id,
                    "The CloudWatchLoggingOptionId '" + id + "' that you would like to delete doesn't exist."));
        });
    }

    FlinkApplication addVpcConfiguration(JsonNode request, String region) {
        JsonNode sent = request.path("VpcConfiguration");
        VpcConfiguration resolved = vpcConfiguration(null, JsonNodes.asTexts(sent.path("SubnetIds")),
                JsonNodes.asTexts(sent.path("SecurityGroupIds")), region);
        return change(request, region, app -> {
            List<VpcConfiguration> configurations = new ArrayList<>(app.getVpcConfigurations());
            configurations.add(new VpcConfiguration(id(app.getApplicationVersionId() + 1, 1), resolved.vpcId(),
                    resolved.subnetIds(), resolved.securityGroupIds()));
            app.setVpcConfigurations(List.copyOf(configurations));
        });
    }

    FlinkApplication deleteVpcConfiguration(JsonNode request, String region) {
        String id = JsonNodes.asText(request.path("VpcConfigurationId"));
        return change(request, region, app -> app.setVpcConfigurations(
                without(app.getVpcConfigurations(), VpcConfiguration::id, id,
                        "The VpcConfigurationId '" + id + "' that you would like to delete doesn't exist.")));
    }

    private FlinkApplication change(JsonNode request, String region,
                                    KinesisAnalyticsV2Service.ConfigurationChange change) {
        String name = JsonNodes.asText(request.path("ApplicationName"));
        return service.changeConfiguration(name, service.requestedVersion(name, region, request), region, change);
    }

    /** An ID as AWS writes it, two numbers: the version that adds the configuration, and its place in the request. */
    private static String id(long version, int place) {
        return version + "." + place;
    }

    /** Where the configuration {@code id} names is in {@code items}, refused with {@code missing} when it is not. */
    private static <T> int indexOf(List<T> items, Function<T, String> idOf, String id, String missing) {
        int index = items.stream().map(idOf).toList().indexOf(id);
        if (index < 0) {
            throw invalid(missing);
        }
        return index;
    }

    private static <T> List<T> without(List<T> items, Function<T, String> idOf, String id, String missing) {
        List<T> kept = new ArrayList<>(items);
        kept.remove(indexOf(items, idOf, id, missing));
        return List.copyOf(kept);
    }

    /** The log stream's ARN, which must be one of the application's own account and Region. */
    private String logStreamArn(JsonNode value, String region) {
        String arn = JsonNodes.asText(value, "");
        if (logDestination(arn).isEmpty()) {
            throw invalid("LogStreamARN '" + arn + "' is not the ARN of a CloudWatch log stream.");
        }
        if (!arn.startsWith(regionResolver.buildArn("logs", region, LOG_GROUP))) {
            throw invalid("LogStreamARN '" + arn + "' is not in the account and Region of the application.");
        }
        return arn;
    }

    private VpcConfiguration vpcConfiguration(String id, List<String> subnetIds, List<String> securityGroupIds,
                                              String region) {
        try {
            List<String> vpcs = subnetIds.stream()
                    .map(subnet -> ec2.requireSubnet(region, subnet)).map(Subnet::getVpcId).distinct().toList();
            if (vpcs.size() != 1) {
                throw invalid("The subnets of a VPC configuration must belong to one VPC.");
            }
            List<SecurityGroup> groups = securityGroupIds.isEmpty() ? List.of()
                    : ec2.describeSecurityGroups(region, securityGroupIds, List.of(), Map.of());
            if (groups.size() != securityGroupIds.stream().distinct().count()
                    || groups.stream().anyMatch(group -> !vpcs.getFirst().equals(group.getVpcId()))) {
                throw invalid("The security groups " + securityGroupIds + " do not all belong to "
                        + vpcs.getFirst() + ".");
            }
            return new VpcConfiguration(id, vpcs.getFirst(), subnetIds, securityGroupIds);
        } catch (AwsException e) {
            throw invalid(e.getMessage());
        }
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidArgumentException", message, 400);
    }
}

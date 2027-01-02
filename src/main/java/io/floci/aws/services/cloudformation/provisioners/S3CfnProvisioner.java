package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsEndpoints;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsNamespaces;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.FilterRule;
import io.floci.aws.services.s3.model.LambdaNotification;
import io.floci.aws.services.s3.model.NotificationConfiguration;
import io.floci.aws.services.s3.model.QueueNotification;
import io.floci.aws.services.s3.model.TopicNotification;
import io.floci.aws.services.s3.model.WebsiteConfiguration;
import io.floci.core.xml.XmlBuilder;
import jakarta.enterprise.context.ApplicationScoped;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Provisions {@code AWS::S3::Bucket} and {@code AWS::S3::BucketPolicy}.
 *
 * <p>A property this class covers is translated into the XML its own S3 API call takes and handed
 * to the same S3 service method used by a direct {@code PutBucket*} request. Ownership controls
 * are validated here before the service stores their XML. A property the template does not declare is left alone, except that
 * an update removing {@code NotificationConfiguration}, {@code LoggingConfiguration},
 * {@code OwnershipControls} or {@code WebsiteConfiguration} clears it.
 *
 * <p>Covered on {@code AWS::S3::Bucket}: {@code BucketName}, {@code BucketNamePrefix} in the
 * {@code account-regional} {@code BucketNamespace}, {@code CorsConfiguration},
 * {@code VersioningConfiguration}, {@code PublicAccessBlockConfiguration},
 * {@code BucketEncryption}, {@code LifecycleConfiguration}, {@code LoggingConfiguration},
 * {@code OwnershipControls}, {@code NotificationConfiguration}, {@code ObjectLockEnabled},
 * {@code ObjectLockConfiguration}, {@code WebsiteConfiguration} and {@code Tags}.
 * {@code NotificationConfiguration} is the exception to the XML translation: its service method
 * takes the parsed model, so the provisioner builds that model instead.
 *
 * <p><b>Silently dropped</b>, each of which has a service method waiting for it:
 * {@code ReplicationConfiguration}, {@code AccelerateConfiguration}, {@code AccessControl}, and
 * the four numbered configuration lists ({@code AnalyticsConfigurations}, {@code IntelligentTieringConfigurations},
 * {@code InventoryConfigurations}, {@code MetricsConfigurations}). Declaring one of these still
 * reports CREATE_COMPLETE for a bucket that does not carry it.
 *
 * <p>{@code WebsiteURL} is reported whether or not website hosting is configured. That is not a
 * gap: the registry schema lists it under {@code readOnlyProperties} and AWS returns the URL for
 * every bucket, hosting or no hosting.
 */
@ApplicationScoped
public class S3CfnProvisioner implements CfnResourceProvisioner {

    private static final Logger LOG = Logger.getLogger(S3CfnProvisioner.class);

    private static final String BUCKET = "AWS::S3::Bucket";
    private static final String BUCKET_POLICY = "AWS::S3::BucketPolicy";
    private static final String RETENTION_POINTER = "#/ObjectLockConfiguration/Rule/DefaultRetention";
    private static final int BUCKET_NAME_MAX_LENGTH = 63;
    private static final String ACCOUNT_REGIONAL_NAMESPACE = "account-regional";
    private static final Pattern BUCKET_NAME_PREFIX_CHARS = Pattern.compile("[a-z0-9][a-z0-9.-]*");

    /** The properties of a lifecycle rule that limit it to objects of a size, in the order S3 returns them. */
    private static final List<String> OBJECT_SIZES = List.of("ObjectSizeGreaterThan", "ObjectSizeLessThan");

    private final S3Service s3Service;

    public S3CfnProvisioner(S3Service s3Service) {
        this.s3Service = s3Service;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BUCKET, BUCKET_POLICY);
    }

    /** A bucket policy is named by its bucket. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return BUCKET_POLICY.equals(resourceType);
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        switch (r.getResourceType()) {
            case BUCKET -> provisionBucket(r, props, ctx);
            case BUCKET_POLICY -> provisionBucketPolicy(r, props, ctx);
            default -> throw new IllegalStateException(
                    "S3CfnProvisioner cannot provision " + r.getResourceType());
        }
    }

    /**
     * The name the template fixes: {@code BucketName}, or {@code BucketNamePrefix} expanded in the
     * account regional namespace to {@code <prefix>-<accountId>-<region>-an}. Null when it fixes none.
     */
    private static String templateBucketName(JsonNode props, ProvisionContext ctx) {
        String name = ctx.resolveOptional(props, "BucketName");
        String prefix = ctx.resolveOptional(props, "BucketNamePrefix");
        if (prefix == null || prefix.isBlank()) {
            return name;
        }
        if (name != null && !name.isBlank()) {
            throw new AwsException("ValidationError",
                    BUCKET + " cannot set both BucketName and BucketNamePrefix", 400);
        }
        if (!ACCOUNT_REGIONAL_NAMESPACE.equals(ctx.resolveOptional(props, "BucketNamespace"))) {
            throw new AwsException("ValidationError",
                    BUCKET + " BucketNamePrefix requires BucketNamespace " + ACCOUNT_REGIONAL_NAMESPACE, 400);
        }
        // AWS: "The name can only consist of lowercase letters, numbers, periods (.), and hyphens (-).
        // Bucket names must begin and end with a letter or number and cannot contain two adjacent periods."
        if (!BUCKET_NAME_PREFIX_CHARS.matcher(prefix).matches() || prefix.contains("..")) {
            throw new AwsException("ValidationError", BUCKET + " BucketNamePrefix " + prefix
                    + " must use only lowercase letters, numbers, periods and hyphens, start with a letter"
                    + " or number and not contain two adjacent periods", 400);
        }
        String derived = prefix + "-" + ctx.accountId() + "-" + ctx.region() + "-an";
        if (derived.length() > BUCKET_NAME_MAX_LENGTH) {
            throw new AwsException("ValidationError", BUCKET + " BucketNamePrefix " + prefix + " makes the name "
                    + derived + ", longer than " + BUCKET_NAME_MAX_LENGTH + " characters", 400);
        }
        return derived;
    }

    private void provisionBucket(StackResource r, JsonNode props, ProvisionContext ctx) {
        Map<String, String> attributesBefore = Map.copyOf(r.getAttributes());
        // The engine's change decides, as it does for the change set's Replacement: BucketName,
        // BucketNamePrefix and BucketNamespace are create-only in the registry. A bucket named in the
        // template cannot be replaced under that name; an unnamed one gets a fresh generated name.
        boolean updatesExisting = ctx.isUpdate() && ctx.priorPhysicalId() != null;
        boolean replaces = updatesExisting && ctx.changes(BUCKET, props).requiresReplacement();
        // An update that keeps the bucket does not decide its name, so a prefix it carries is not
        // derived or refused: one created before the prefix was read has a generated name.
        String explicitName = updatesExisting && !replaces
                ? ctx.resolveOptional(props, "BucketName")
                : templateBucketName(props, ctx);
        if (replaces && explicitName != null && explicitName.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(explicitName);
        }
        String bucketName = replaces && (explicitName == null || explicitName.isBlank())
                ? ctx.generatePhysicalName(r.getLogicalId(), BUCKET_NAME_MAX_LENGTH, true)
                : ctx.stablePhysicalName(explicitName, r.getLogicalId(), BUCKET_NAME_MAX_LENGTH, true);
        // provision is also the update path. CreateBucket on a bucket this account already owns is
        // idempotent only in us-east-1; every other region answers BucketAlreadyOwnedByYou, as on
        // AWS. With the name now stable across updates, the second UpdateStack must skip the create
        // and only reconcile the bucket's configuration. A replacing update derives a different
        // name and still creates, hence reusesPriorEntity rather than isUpdate.
        Unwind unwind = new Unwind();
        boolean replacementCreated = true;
        r.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        try {
            // Built before anything is created, so a configuration that fails validation creates nothing.
            NotificationConfiguration notifications = notificationConfiguration(props, ctx);
            String ownershipControlsXml = ownershipControlsXml(props, ctx);
            String loggingXml = bucketLoggingXml(bucketName, props, ctx);
            WebsiteConfiguration website = websiteConfiguration(props, ctx);
            boolean objectLockEnabledOnCreate = objectLockEnabled(props, ctx);
            if (ctx.reusesPriorEntity(bucketName)) {
                r.getAttributes().put(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR,
                        s3Service.snapshotBucketConfiguration(bucketName));
            }
            if (!ctx.reusesPriorEntity(bucketName)) {
                // In us-east-1 CreateBucket also answers for a bucket the account already owns,
                // which this resource must never delete. Its settings are captured before anything
                // changes them, so a later failure of this provision puts them back instead of
                // leaving a bucket the template did not create with a configuration it declared.
                boolean owned = s3Service.ownsBucket(bucketName);
                if (owned) {
                    unwind.preOwnedSnapshot = s3Service.snapshotBucketConfiguration(bucketName);
                }
                s3Service.createBucket(bucketName, ctx.region());
                unwind.created = !owned;
                replacementCreated = !owned;
                if (objectLockEnabledOnCreate) {
                    s3Service.enableObjectLockOnCreate(bucketName);
                }
            }
            // Ahead of the other properties, so a destination S3 cannot validate fails the resource
            // before any of them has changed the bucket. An unchanged configuration is not put again:
            // each put sends a fresh s3:TestEvent to every queue and topic.
            if (notifications != null) {
                NotificationConfiguration current = s3Service.getBucketNotificationConfiguration(bucketName);
                if (!sameConfiguration(notifications, current)) {
                    s3Service.putBucketNotificationConfiguration(bucketName, notifications);
                    unwind.replacedNotifications = current;
                }
            }
            applyBucketCorsConfiguration(bucketName, props, ctx);
            applyBucketVersioningConfiguration(bucketName, props, ctx);
            applyObjectLockConfiguration(bucketName, props, ctx, objectLockEnabledOnCreate);
            applyPublicAccessBlockConfiguration(bucketName, props, ctx);
            applyBucketEncryption(bucketName, props, ctx);
            applyLifecycleConfiguration(bucketName, props, ctx);
            applyBucketTags(bucketName, props, ctx);
            applyBucketOwnershipControls(bucketName, ownershipControlsXml, ctx);
            applyBucketLoggingConfiguration(bucketName, loggingXml, ctx);
            applyWebsiteConfiguration(bucketName, website, ctx);
        } catch (RuntimeException failure) {
            unwind(r, bucketName, unwind, ctx, failure);
            throw failure;
        }
        r.setPhysicalId(bucketName);
        r.getAttributes().put("Arn",
                AwsArnUtils.Arn.global(AwsRegions.partitionFor(ctx.region()), "s3", "", bucketName).toString());
        r.getAttributes().put("DomainName", AwsEndpoints.s3Host(bucketName, ctx.region()));
        r.getAttributes().put("RegionalDomainName", AwsEndpoints.s3RegionalHost(bucketName, ctx.region()));
        if (AwsPartitions.forRegionOrCommercial(ctx.region()).supportsS3DualStack(ctx.region())) {
            r.getAttributes().put("DualStackDomainName", AwsEndpoints.s3DualStackHost(bucketName, ctx.region()));
        } else {
            // An update arrives with the prior attributes already on the resource.
            r.getAttributes().remove("DualStackDomainName");
        }
        r.getAttributes().put("WebsiteURL", AwsEndpoints.s3WebsiteUrl(bucketName, ctx.region()));
        r.getAttributes().put("BucketName", bucketName);
        // A change to BucketName is create-only, so the engine replaces the resource: this update
        // created the bucket above, and the one the prior physical id named is left for the cleanup
        // once the update commits, or put back when a later resource fails the update. A name the
        // account already owned was not created here, so a rollback must not delete it.
        ReplacementCleanup.record(r, ctx, attributesBefore,
                ctx.isUpdate() && !ctx.priorPhysicalId().equals(r.getPhysicalId()), replacementCreated);
    }

    private void applyBucketCorsConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode corsRules = null;
        if (props != null && props.has("CorsConfiguration") && !props.get("CorsConfiguration").isNull()) {
            corsRules = props.get("CorsConfiguration").get("CorsRules");
        }
        if (corsRules == null || !corsRules.isArray() || corsRules.isEmpty()) {
            s3Service.deleteBucketCors(bucketName);
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("CORSConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : corsRules) {
            xml.start("CORSRule");
            xml.elem("ID", ctx.resolveOptional(rule, "Id"));
            appendCorsRuleElements(xml, rule.get("AllowedHeaders"), "AllowedHeader", ctx);
            appendCorsRuleElements(xml, rule.get("AllowedMethods"), "AllowedMethod", ctx);
            appendCorsRuleElements(xml, rule.get("AllowedOrigins"), "AllowedOrigin", ctx);
            appendCorsRuleElements(xml, rule.get("ExposedHeaders"), "ExposeHeader", ctx);
            String maxAge = ctx.resolveOptional(rule, "MaxAge");
            if (maxAge != null && !maxAge.isBlank()) {
                xml.elem("MaxAgeSeconds", maxAge);
            }
            xml.end("CORSRule");
        }
        xml.end("CORSConfiguration");
        s3Service.putBucketCors(bucketName, xml.build());
    }

    private void appendCorsRuleElements(XmlBuilder xml, JsonNode values, String elementName,
                                        ProvisionContext ctx) {
        if (values == null || !values.isArray()) {
            return;
        }
        for (JsonNode value : values) {
            if (value != null && !value.isNull()) {
                String resolved = ctx.engine().resolve(value);
                if (resolved != null && !resolved.isBlank()) {
                    xml.elem(elementName, resolved);
                }
            }
        }
    }

    private void applyBucketVersioningConfiguration(String bucketName, JsonNode props,
                                                    ProvisionContext ctx) {
        if (props == null || !props.has("VersioningConfiguration")
                || props.get("VersioningConfiguration").isNull()) {
            return;
        }
        String status = ctx.resolveOptional(props.get("VersioningConfiguration"), "Status");
        if (status != null && !status.isBlank()) {
            s3Service.putBucketVersioning(bucketName, status);
        }
    }

    /**
     * The template's {@code ObjectLockEnabled: true}, which {@code enableObjectLockOnCreate} applies
     * beside CreateBucket: it sets versioning {@code Enabled} and the lock in one step, as
     * {@code create-bucket --object-lock-enabled-for-bucket} does.
     */
    private static boolean objectLockEnabled(JsonNode props, ProvisionContext ctx) {
        return Boolean.parseBoolean(ctx.resolveOptional(props, "ObjectLockEnabled"));
    }

    /**
     * The Object Lock configuration the template declares, through the same
     * {@code PutObjectLockConfiguration} call the API takes. A create with
     * {@code ObjectLockEnabled: true} was already enabled beside CreateBucket, so only an update
     * that adds the lock to a bucket it reuses lands in the configuration-less arm, and S3's
     * 409 {@code InvalidBucketState} for one whose versioning is not {@code Enabled} propagates
     * rather than a stack that reports a configuration the bucket does not carry. A
     * {@code DefaultRetention} requires a {@code Mode} and one period, {@code Days} or {@code Years},
     * and takes neither both, so an incomplete one fails the resource instead of silently storing
     * a different configuration, and an update whose template declares no configuration leaves a
     * retention the lock already carries alone.
     */
    private void applyObjectLockConfiguration(String bucketName, JsonNode props, ProvisionContext ctx,
                                              boolean objectLockEnabledOnCreate) {
        JsonNode configuration = declared(props, "ObjectLockConfiguration");
        if (configuration == null) {
            // An update that adds only ObjectLockEnabled: true enables the lock on a bucket it
            // reuses; one already carrying the lock keeps its default retention, which a template
            // declaring no configuration has no business touching.
            if (objectLockEnabledOnCreate && ctx.reusesPriorEntity(bucketName)
                    && !s3Service.isObjectLockEnabled(bucketName)) {
                s3Service.putObjectLockConfiguration(bucketName, null, null, 0);
            }
            return;
        }
        if (!"Enabled".equals(ctx.resolveOptional(configuration, "ObjectLockEnabled"))) {
            return;
        }
        JsonNode retention = configuration.path("Rule").path("DefaultRetention");
        Integer days = ctx.resolveOptionalInt(retention, "Days");
        Integer years = ctx.resolveOptionalInt(retention, "Years");
        if (days != null && years != null) {
            throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": Days and Years cannot both be specified)");
        }
        String mode = ctx.resolveOptional(retention, "Mode");
        if (mode == null || mode.isBlank()) {
            if (days != null || years != null) {
                throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": required key [Mode] not found)");
            }
        } else if (days == null && years == null) {
            throw CfnPropertyTypes.modelValidation(RETENTION_POINTER + ": a period is required, Days or Years)");
        }
        if (days != null) {
            s3Service.putObjectLockConfiguration(bucketName, mode, "Days", days);
        } else if (years != null) {
            s3Service.putObjectLockConfiguration(bucketName, mode, "Years", years);
        } else {
            s3Service.putObjectLockConfiguration(bucketName, mode, null, 0);
        }
    }

    private void applyPublicAccessBlockConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode pab = declared(props, "PublicAccessBlockConfiguration");
        if (pab == null) {
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("PublicAccessBlockConfiguration", AwsNamespaces.S3);
        for (String flag : List.of("BlockPublicAcls", "IgnorePublicAcls", "BlockPublicPolicy",
                "RestrictPublicBuckets")) {
            appendResolved(xml, flag, pab, flag, ctx);
        }
        s3Service.putPublicAccessBlock(bucketName, xml.end("PublicAccessBlockConfiguration").build());
    }

    private void applyBucketEncryption(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode encryption = declared(props, "BucketEncryption");
        if (encryption == null || !encryption.has("ServerSideEncryptionConfiguration")) {
            return;
        }
        XmlBuilder xml = new XmlBuilder().start("ServerSideEncryptionConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : encryption.get("ServerSideEncryptionConfiguration")) {
            xml.start("Rule");
            JsonNode byDefault = rule.get("ServerSideEncryptionByDefault");
            if (byDefault != null && !byDefault.isNull()) {
                xml.start("ApplyServerSideEncryptionByDefault");
                appendResolved(xml, "SSEAlgorithm", byDefault, "SSEAlgorithm", ctx);
                appendResolved(xml, "KMSMasterKeyID", byDefault, "KMSMasterKeyID", ctx);
                xml.end("ApplyServerSideEncryptionByDefault");
            }
            appendResolved(xml, "BucketKeyEnabled", rule, "BucketKeyEnabled", ctx);
            xml.end("Rule");
        }
        s3Service.putBucketEncryption(bucketName, xml.end("ServerSideEncryptionConfiguration").build());
    }

    private void applyLifecycleConfiguration(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode lifecycle = declared(props, "LifecycleConfiguration");
        if (lifecycle == null || !lifecycle.has("Rules")) {
            return;
        }
        s3Service.putBucketLifecycle(bucketName, lifecycleXml(lifecycle.get("Rules"), ctx), null);
    }

    private String bucketLoggingXml(String bucketName, JsonNode props, ProvisionContext ctx) {
        JsonNode logging = ctx.resolvedProperty(props, "LoggingConfiguration");
        if (logging == null) {
            return null;
        }
        String path = "#/LoggingConfiguration";
        requireOnly(requireObject(logging, path), path,
                "DestinationBucketName", "LogFilePrefix", "TargetObjectKeyFormat");
        String destination = declared(logging, "DestinationBucketName") == null
                ? bucketName : required(logging, "DestinationBucketName", path);
        String prefix = declared(logging, "LogFilePrefix") == null ? "" : required(logging, "LogFilePrefix", path);
        XmlBuilder xml = new XmlBuilder().start("BucketLoggingStatus", AwsNamespaces.S3)
                .start("LoggingEnabled").elem("TargetBucket", destination).elem("TargetPrefix", prefix);
        appendLoggingKeyFormat(xml, declared(logging, "TargetObjectKeyFormat"), path + "/TargetObjectKeyFormat");
        return xml.end("LoggingEnabled").end("BucketLoggingStatus").build();
    }

    private static void appendLoggingKeyFormat(XmlBuilder xml, JsonNode format, String path) {
        if (format == null) {
            return;
        }
        requireOnly(requireObject(format, path), path, "SimplePrefix", "PartitionedPrefix");
        JsonNode simple = declared(format, "SimplePrefix");
        JsonNode partitioned = declared(format, "PartitionedPrefix");
        if (simple == null && partitioned == null) {
            throw loggingKeyFormatMismatch(path, 0);
        }
        if (simple != null && partitioned != null) {
            throw loggingKeyFormatMismatch(path, 2);
        }
        if (simple != null) {
            requireOnly(requireObject(simple, path + "/SimplePrefix"), path + "/SimplePrefix");
            xml.start("TargetObjectKeyFormat").start("SimplePrefix").end("SimplePrefix")
                    .end("TargetObjectKeyFormat");
        } else {
            String partitionPath = path + "/PartitionedPrefix";
            requireOnly(requireObject(partitioned, partitionPath), partitionPath, "PartitionDateSource");
            String dateSource = declared(partitioned, "PartitionDateSource") == null
                    ? "EventTime" : required(partitioned, "PartitionDateSource", partitionPath);
            if (!Set.of("EventTime", "DeliveryTime").contains(dateSource)) {
                throw loggingKeyFormatMismatch(path, 0);
            }
            xml.start("TargetObjectKeyFormat").start("PartitionedPrefix")
                    .elem("PartitionDateSource", dateSource).end("PartitionedPrefix")
                    .end("TargetObjectKeyFormat");
        }
    }

    private static AwsException loggingKeyFormatMismatch(String path, int matches) {
        return new AwsException("InvalidRequest",
                "Model validation failed (" + path + ": #: " + matches + " subschemas matched instead of one)", 400);
    }

    private void applyBucketLoggingConfiguration(String bucketName, String loggingXml, ProvisionContext ctx) {
        if (loggingXml != null) {
            s3Service.putBucketLogging(bucketName, loggingXml);
        } else if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("LoggingConfiguration")) {
            s3Service.putBucketLogging(bucketName, new XmlBuilder()
                    .start("BucketLoggingStatus", AwsNamespaces.S3).end("BucketLoggingStatus").build());
        }
    }

    /**
     * The website configuration the template declares, or null when it declares none. What the registry schema refuses
     * fails in the class's {@code Model validation failed} form. The rest is written as the PutBucketWebsite body and
     * read by S3's own check, so a value S3 refuses fails with S3's message.
     */
    private static WebsiteConfiguration websiteConfiguration(JsonNode props, ProvisionContext ctx) {
        JsonNode website = ctx.resolvedProperty(props, "WebsiteConfiguration");
        if (website == null) {
            return null;
        }
        String path = "#/WebsiteConfiguration";
        requireOnly(requireObject(website, path), path,
                "IndexDocument", "ErrorDocument", "RedirectAllRequestsTo", "RoutingRules");
        XmlBuilder xml = new XmlBuilder().start("WebsiteConfiguration", AwsNamespaces.S3);
        if (declared(website, "IndexDocument") != null) {
            xml.start("IndexDocument").elem("Suffix", required(website, "IndexDocument", path)).end("IndexDocument");
        }
        if (declared(website, "ErrorDocument") != null) {
            xml.start("ErrorDocument").elem("Key", required(website, "ErrorDocument", path)).end("ErrorDocument");
        }
        JsonNode redirectAll = declared(website, "RedirectAllRequestsTo");
        if (redirectAll != null) {
            String redirectPath = path + "/RedirectAllRequestsTo";
            requiredNode(requireObject(redirectAll, redirectPath), "HostName", redirectPath);
            appendWebsiteMembers(xml, "RedirectAllRequestsTo", redirectAll, redirectPath, "HostName", "Protocol");
        }
        JsonNode rules = declaredArray(website, "RoutingRules", path);
        if (rules != null && !rules.isEmpty()) {
            xml.start("RoutingRules");
            for (int index = 0; index < rules.size(); index++) {
                appendRoutingRule(xml, rules.get(index), path + "/RoutingRules/" + index);
            }
            xml.end("RoutingRules");
        }
        return S3Service.parseWebsiteConfiguration(xml.end("WebsiteConfiguration").build());
    }

    private static void appendRoutingRule(XmlBuilder xml, JsonNode rule, String path) {
        requireOnly(requireObject(rule, path), path, "RedirectRule", "RoutingRuleCondition");
        JsonNode redirect = requiredNode(rule, "RedirectRule", path);
        JsonNode condition = declared(rule, "RoutingRuleCondition");
        xml.start("RoutingRule");
        if (condition != null) {
            appendWebsiteMembers(xml, "Condition", condition, path + "/RoutingRuleCondition",
                    "KeyPrefixEquals", "HttpErrorCodeReturnedEquals");
        }
        appendWebsiteMembers(xml, "Redirect", redirect, path + "/RedirectRule",
                "Protocol", "HostName", "ReplaceKeyPrefixWith", "ReplaceKeyWith", "HttpRedirectCode");
        xml.end("RoutingRule");
    }

    /** Writes {@code object}, whose members are the strings {@code names} and go by the same names in S3's XML. */
    private static void appendWebsiteMembers(XmlBuilder xml, String element, JsonNode object, String path,
                                             String... names) {
        requireOnly(requireObject(object, path), path, names);
        xml.start(element);
        for (String name : names) {
            if (declared(object, name) == null) {
                continue;
            }
            String value = required(object, name, path);
            if ("Protocol".equals(name) && !Set.of("http", "https").contains(value)) {
                throw CfnPropertyTypes.modelValidation(
                        path + "/Protocol: " + value + " is not a valid enum value)");
            }
            xml.elem(name, value);
        }
        xml.end(element);
    }

    private void applyWebsiteConfiguration(String bucketName, WebsiteConfiguration website, ProvisionContext ctx) {
        if (website != null) {
            s3Service.putBucketWebsite(bucketName, website);
        } else if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("WebsiteConfiguration")) {
            s3Service.deleteBucketWebsite(bucketName);
        }
    }

    /**
     * The document the template declares, or null when it declares none. A key the registry schema
     * does not define, a value of the wrong type, a rule without {@code ObjectOwnership} or a rule
     * listed twice fails in the class's {@code Model validation failed} form. The repeat is checked
     * once every rule passes on its own, so a malformed rule fails for its own fault even when
     * repeated. The document then goes through S3's own check, which answers {@code MalformedXML}
     * for no rule, more than one, or an unknown mode.
     */
    private String ownershipControlsXml(JsonNode props, ProvisionContext ctx) {
        JsonNode controls = ctx.resolvedProperty(props, "OwnershipControls");
        if (controls == null) {
            return null;
        }
        String path = "#/OwnershipControls";
        requireOnly(requireObject(controls, path), path, "Rules");
        JsonNode rules = declaredArray(controls, "Rules", path);
        XmlBuilder xml = new XmlBuilder().start("OwnershipControls", AwsNamespaces.S3);
        for (int index = 0; rules != null && index < rules.size(); index++) {
            String rulePath = path + "/Rules/" + index;
            JsonNode rule = requireOnly(requireObject(rules.get(index), rulePath), rulePath, "ObjectOwnership");
            String ownership = required(rule, "ObjectOwnership", rulePath);
            xml.start("Rule");
            xml.elem("ObjectOwnership", ownership);
            xml.end("Rule");
        }
        requireDistinct(rules, path + "/Rules");
        String document = xml.end("OwnershipControls").build();
        S3Service.validateOwnershipControls(document);
        return document;
    }

    private void applyBucketOwnershipControls(String bucketName, String ownershipControlsXml,
                                              ProvisionContext ctx) {
        if (ownershipControlsXml != null) {
            s3Service.putBucketOwnershipControls(bucketName, ownershipControlsXml);
        } else if (ctx.reusesPriorEntity(bucketName) && ctx.previouslyDeclared("OwnershipControls")) {
            s3Service.deleteBucketOwnershipControls(bucketName);
        }
    }
    private void applyBucketTags(String bucketName, JsonNode props, ProvisionContext ctx) {
        if (declared(props, "Tags") == null) {
            return;
        }
        s3Service.putBucketTagging(bucketName, ctx.resolveTags(props, "Tags"));
    }

    /** What a provision changed that a failure has to undo. */
    private static final class Unwind {
        private boolean created;
        private NotificationConfiguration replacedNotifications;
        // Settings of a bucket us-east-1's create answered for, so a failed provision restores them.
        private String preOwnedSnapshot;
    }

    /** Restores an in-place bucket update or removes a newly created bucket after a failed provision. */
    private void unwind(StackResource r, String bucketName, Unwind unwind, ProvisionContext ctx,
                        RuntimeException failure) {
        try {
            if (unwind.created) {
                s3Service.deleteBucket(bucketName);
            } else if (unwind.preOwnedSnapshot != null) {
                s3Service.restoreBucketConfiguration(bucketName, unwind.preOwnedSnapshot);
            } else if (r.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR)) {
                rollbackUpdate(r);
            } else if (unwind.replacedNotifications != null) {
                // Valid when it was put; its destinations are not checked again on the way back.
                s3Service.putBucketNotificationConfiguration(bucketName, unwind.replacedNotifications, true);
            }
        } catch (RuntimeException e) {
            LOG.warnv("Could not undo the failed provision of bucket {0}: {1}", bucketName, e.getMessage());
            failure.addSuppressed(e);
            if (ctx.isUpdate()) {
                r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR,
                        "Could not restore bucket " + bucketName + ": " + e.getMessage());
                if (unwind.created) {
                    // The bucket this update created stays listed, so a later commit or the stack delete removes it.
                    ReplacementCleanup.recordOrphan(r, bucketName, BUCKET, ctx.region());
                }
            }
        }
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        String snapshot = resource.getAttributes().get(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        if (snapshot != null) {
            s3Service.restoreBucketConfiguration(resource.getPhysicalId(), snapshot);
            resource.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        return ReplacementCleanup.rollback(resource, this::delete);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if (resource.getAttributes().containsKey(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR)) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        resource.getAttributes().remove(CfnRollback.S3_BUCKET_UPDATE_SNAPSHOT_ATTR);
        ReplacementCleanup.clear(resource);
    }

    private static boolean sameConfiguration(NotificationConfiguration desired, NotificationConfiguration current) {
        return desired.getQueueConfigurations().equals(current.getQueueConfigurations())
                && desired.getTopicConfigurations().equals(current.getTopicConfigurations())
                && desired.getLambdaFunctionConfigurations().equals(current.getLambdaFunctionConfigurations())
                && desired.isEventBridgeEnabled() == current.isEventBridgeEnabled();
    }

    /**
     * The configuration to put on the bucket through the same service method as
     * {@code PutBucketNotificationConfiguration}, whose destination validation then fails the
     * resource for a queue, topic or function that does not exist. Empty when the template declares
     * an empty one, and when an update removes the property, both of which clear the bucket's, as
     * on AWS. Null when the stack never declared it: the bucket's own configuration, one put
     * outside the stack, is left alone, as AWS leaves it.
     *
     * <p>CloudFormation names one {@code Event} per entry where the API takes a list, and has no
     * {@code Id}. Each entry becomes one API configuration with a blank id, which is what the
     * service stores for an API request that omits {@code Id}.
     */
    private NotificationConfiguration notificationConfiguration(JsonNode props, ProvisionContext ctx) {
        JsonNode notifications = ctx.resolvedProperty(props, "NotificationConfiguration");
        if (notifications == null) {
            return ctx.previouslyDeclared("NotificationConfiguration") ? new NotificationConfiguration() : null;
        }
        String path = "#/NotificationConfiguration";
        requireObject(notifications, path);
        NotificationConfiguration config = new NotificationConfiguration();
        for (NotificationEntry entry : notificationEntries(notifications, "QueueConfigurations", "Queue", path)) {
            config.getQueueConfigurations().add(
                    new QueueNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        for (NotificationEntry entry : notificationEntries(notifications, "TopicConfigurations", "Topic", path)) {
            config.getTopicConfigurations().add(
                    new TopicNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        for (NotificationEntry entry : notificationEntries(notifications, "LambdaConfigurations", "Function", path)) {
            config.getLambdaFunctionConfigurations().add(
                    new LambdaNotification("", entry.arn(), List.of(entry.event()), entry.filterRules()));
        }
        JsonNode eventBridge = declared(notifications, "EventBridgeConfiguration");
        if (eventBridge != null) {
            String eventBridgePath = path + "/EventBridgeConfiguration";
            JsonNode enabledNode = requiredNode(eventBridge, "EventBridgeEnabled", eventBridgePath);
            String enabled = JsonNodes.asText(enabledNode);
            if (!"true".equalsIgnoreCase(enabled) && !"false".equalsIgnoreCase(enabled)) {
                throw typeMismatch(eventBridgePath + "/EventBridgeEnabled", "Boolean", enabledNode);
            }
            config.setEventBridgeEnabled(Boolean.parseBoolean(enabled));
        }
        return config;
    }

    private record NotificationEntry(String event, String arn, List<FilterRule> filterRules) {}

    private static List<NotificationEntry> notificationEntries(JsonNode notifications, String listName,
                                                               String arnProperty, String path) {
        JsonNode list = declaredArray(notifications, listName, path);
        List<NotificationEntry> entries = new ArrayList<>();
        if (list == null) {
            return entries;
        }
        for (int index = 0; index < list.size(); index++) {
            String entryPath = path + "/" + listName + "/" + index;
            JsonNode entry = requireObject(list.get(index), entryPath);
            String event = required(entry, "Event", entryPath);
            String arn = required(entry, arnProperty, entryPath);
            entries.add(new NotificationEntry(event, arn, filterRules(entry, entryPath)));
        }
        return entries;
    }

    private static List<FilterRule> filterRules(JsonNode entry, String entryPath) {
        JsonNode filter = declared(entry, "Filter");
        if (filter == null) {
            return List.of();
        }
        requireObject(filter, entryPath + "/Filter");
        JsonNode s3Key = requireObject(requiredNode(filter, "S3Key", entryPath + "/Filter"), entryPath + "/Filter/S3Key");
        requiredNode(s3Key, "Rules", entryPath + "/Filter/S3Key");
        JsonNode rules = declaredArray(s3Key, "Rules", entryPath + "/Filter/S3Key");
        List<FilterRule> filterRules = new ArrayList<>();
        for (int index = 0; index < rules.size(); index++) {
            String rulePath = entryPath + "/Filter/S3Key/Rules/" + index;
            JsonNode rule = requireObject(rules.get(index), rulePath);
            filterRules.add(new FilterRule(required(rule, "Name", rulePath), required(rule, "Value", rulePath)));
        }
        return filterRules;
    }

    /**
     * A string the registry schema marks required. Reads a configuration already resolved, so the
     * value is not resolved a second time.
     */
    private static String required(JsonNode props, String name, String path) {
        JsonNode value = requiredNode(props, name, path);
        if (value.isContainer()) {
            throw typeMismatch(path + "/" + name, "String", value);
        }
        return JsonNodes.asText(value);
    }

    /** A key the registry schema marks required, with its JSON pointer in the message. */
    private static JsonNode requiredNode(JsonNode props, String name, String path) {
        JsonNode value = declared(props, name);
        if (value == null) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (" + path + ": required key [" + name + "] not found)", 400);
        }
        return value;
    }

    /**
     * The named list, or null when it is not declared. Anything other than a list fails, as the
     * schema's array type does, rather than being read as an empty one: an empty rule list matches
     * every key.
     */
    private static JsonNode declaredArray(JsonNode props, String name, String path) {
        JsonNode value = declared(props, name);
        if (value != null && !value.isArray()) {
            throw typeMismatch(path + "/" + name, "JSONArray", value);
        }
        return value;
    }

    /** The value itself when it is an object. Anything else fails, rather than reading as an empty one. */
    private static JsonNode requireObject(JsonNode value, String pointer) {
        if (!value.isObject()) {
            throw typeMismatch(pointer, "JSONObject", value);
        }
        return value;
    }

    /**
     * The object itself when it holds no key besides {@code keys}. Any other key fails, as the
     * schema's {@code additionalProperties: false} does, rather than being dropped unread.
     */
    private static JsonNode requireOnly(JsonNode object, String pointer, String... keys) {
        Set<String> allowed = Set.of(keys);
        for (Iterator<String> names = object.propertyNames().iterator(); names.hasNext(); ) {
            String name = names.next();
            if (!allowed.contains(name)) {
                throw new AwsException("InvalidRequest", "Model validation failed (" + pointer
                        + ": extraneous key [" + name + "] is not permitted)", 400);
            }
        }
        return object;
    }

    /**
     * Fails when an item of the list repeats another, as the schema's {@code uniqueItems} does. A
     * list that is not declared, null here, has no repeat.
     */
    private static void requireDistinct(JsonNode items, String pointer) {
        if (items != null && !CfnPropertyTypes.allDistinct(items)) {
            throw new AwsException("InvalidRequest",
                    "Model validation failed (" + pointer + ": array items are not unique)", 400);
        }
    }

    private static AwsException typeMismatch(String pointer, String expected, JsonNode value) {
        return new AwsException("InvalidRequest", "Model validation failed (" + pointer
                + ": expected type: " + expected + ", found: " + schemaTypeName(value) + ")", 400);
    }

    private static String schemaTypeName(JsonNode value) {
        return switch (value.getNodeType()) {
            case OBJECT -> "JSONObject";
            case ARRAY -> "JSONArray";
            case BOOLEAN -> "Boolean";
            case NUMBER -> value.isIntegralNumber() ? "Integer" : "Double";
            default -> "String";
        };
    }

    /** CloudFormation's lifecycle rule property names, spelled as the S3 API's XML. */
    private String lifecycleXml(JsonNode rules, ProvisionContext ctx) {
        XmlBuilder xml = new XmlBuilder().start("LifecycleConfiguration", AwsNamespaces.S3);
        for (JsonNode rule : rules) {
            xml.start("Rule");
            appendResolved(xml, "ID", rule, "Id", ctx);
            appendResolved(xml, "Status", rule, "Status", ctx);

            appendLifecycleFilter(xml, rule, ctx);

            String expirationDays = ctx.resolveOptional(rule, "ExpirationInDays");
            String expirationDate = ctx.resolveOptional(rule, "ExpirationDate");
            String deleteMarker = ctx.resolveOptional(rule, "ExpiredObjectDeleteMarker");
            if (isSet(expirationDays) || isSet(expirationDate) || isSet(deleteMarker)) {
                xml.start("Expiration");
                if (isSet(expirationDays)) {
                    xml.elem("Days", expirationDays);
                }
                if (isSet(expirationDate)) {
                    xml.elem("Date", expirationDate);
                }
                if (isSet(deleteMarker)) {
                    xml.elem("ExpiredObjectDeleteMarker", deleteMarker);
                }
                xml.end("Expiration");
            }
            JsonNode noncurrent = rule.get("NoncurrentVersionExpiration");
            String noncurrentDays = ctx.resolveOptional(rule, "NoncurrentVersionExpirationInDays");
            if (noncurrent != null && !noncurrent.isNull()) {
                xml.start("NoncurrentVersionExpiration");
                appendResolved(xml, "NoncurrentDays", noncurrent, "NoncurrentDays", ctx);
                appendResolved(xml, "NewerNoncurrentVersions", noncurrent, "NewerNoncurrentVersions", ctx);
                xml.end("NoncurrentVersionExpiration");
            } else if (isSet(noncurrentDays)) {
                xml.start("NoncurrentVersionExpiration")
                        .elem("NoncurrentDays", noncurrentDays)
                        .end("NoncurrentVersionExpiration");
            }
            JsonNode abort = rule.get("AbortIncompleteMultipartUpload");
            if (abort != null && !abort.isNull()) {
                xml.start("AbortIncompleteMultipartUpload");
                appendResolved(xml, "DaysAfterInitiation", abort, "DaysAfterInitiation", ctx);
                xml.end("AbortIncompleteMultipartUpload");
            }
            appendLifecycleTransitions(xml, rule.get("Transitions"), "Transition", "Days", ctx);
            appendLifecycleTransitions(xml, rule.get("NoncurrentVersionTransitions"),
                    "NoncurrentVersionTransition", "NoncurrentDays", ctx);
            xml.end("Rule");
        }
        return xml.end("LifecycleConfiguration").build();
    }

    /**
     * What the rule applies to. S3 requires a Filter on every rule and takes more than one condition in an And only.
     * A rule without a condition applies to the whole bucket, which is an empty prefix, and one with an object size
     * alone reaches S3 as an And of an empty prefix and the size, as AWS's evaluation suite records it. A size or a
     * tag that is declared but resolves to nothing is written as it is: S3 then applies the rule to no object, where
     * leaving the condition out would apply it to every one.
     */
    private void appendLifecycleFilter(XmlBuilder xml, JsonNode rule, ProvisionContext ctx) {
        String prefix = Objects.requireNonNullElse(ctx.resolveOptional(rule, "Prefix"), "");
        JsonNode declared = rule.path("TagFilters");
        List<JsonNode> tags = declared.isArray() ? declared.valueStream().toList()
                : rule.hasNonNull("TagFilters") ? List.of(declared) : List.of();
        boolean sized = OBJECT_SIZES.stream().anyMatch(rule::hasNonNull);
        boolean and = sized || tags.size() > (prefix.isEmpty() ? 1 : 0);
        xml.start("Filter");
        if (and) {
            xml.start("And");
        }
        if (sized || tags.isEmpty() || !prefix.isEmpty()) {
            xml.elem("Prefix", prefix);
        }
        tags.forEach(tag -> appendLifecycleTag(xml, tag, ctx));
        for (String size : OBJECT_SIZES) {
            xml.elem(size, ctx.resolveOptional(rule, size));
        }
        if (and) {
            xml.end("And");
        }
        xml.end("Filter");
    }

    private void appendLifecycleTransitions(XmlBuilder xml, JsonNode transitions, String element,
                                            String daysElement, ProvisionContext ctx) {
        if (transitions == null || !transitions.isArray()) {
            return;
        }
        for (JsonNode transition : transitions) {
            xml.start(element);
            appendResolved(xml, daysElement, transition, "TransitionInDays", ctx);
            appendResolved(xml, "StorageClass", transition, "StorageClass", ctx);
            xml.end(element);
        }
    }

    private void appendLifecycleTag(XmlBuilder xml, JsonNode tag, ProvisionContext ctx) {
        xml.start("Tag");
        appendResolved(xml, "Key", tag, "Key", ctx);
        appendResolved(xml, "Value", tag, "Value", ctx);
        xml.end("Tag");
    }

    private void appendResolved(XmlBuilder xml, String element, JsonNode props, String property,
                                ProvisionContext ctx) {
        String value = ctx.resolveOptional(props, property);
        if (isSet(value)) {
            xml.elem(element, value);
        }
    }

    /** The named property when the template declares it with a value, null otherwise. */
    private static JsonNode declared(JsonNode props, String name) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        return props.get(name);
    }

    private static boolean isSet(String value) {
        return value != null && !value.isBlank();
    }

    /**
     * Puts the declared document on the bucket. Before this the policy resource took a physical id
     * and stopped, so a stack reported CREATE_COMPLETE for a bucket that carried no policy at all.
     *
     * <p>The physical id is the bucket name, which is what the registry schema declares:
     * {@code primaryIdentifier} is {@code /properties/Bucket}, and {@code Bucket} is create-only,
     * so a template that repoints the policy replaces the resource and the id follows. The type has
     * no {@code readOnlyProperties}, so it has no {@code Fn::GetAtt} and none is invented here.
     */
    private void provisionBucketPolicy(StackResource r, JsonNode props, ProvisionContext ctx) {
        String bucketName = ctx.resolveOptional(props, "Bucket");
        JsonNode document = declared(props, "PolicyDocument");
        if (bucketName == null || bucketName.isBlank()) {
            r.setPhysicalId(ctx.isUpdate() ? ctx.priorPhysicalId() : r.getLogicalId());
            return;
        }
        r.setPhysicalId(bucketName);
        if (document == null) {
            return;
        }
        String policy = ctx.engine().resolveJsonAttribute(document);
        // The policy is put by the call the type's schema lists for the handler beside its read.
        s3Service.putBucketPolicy(CfnHandlerPermissions.call(BUCKET_POLICY, ctx.isUpdate()
                ? CfnHandlerPermissions.Handler.UPDATE : CfnHandlerPermissions.Handler.CREATE), bucketName, policy);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (BUCKET.equals(resourceType)) {
            // Deleting a non-empty bucket raises BucketNotEmpty, which propagates so the stack
            // reports DELETE_FAILED as AWS does; a bucket already gone is treated as deleted, so a
            // cleanup the update committed reaches an already-removed bucket without failing.
            CfnDeletes.safeDelete("S3 bucket", physicalId,
                    () -> s3Service.deleteBucket(physicalId), "NoSuchBucket");
            return;
        }
        if (BUCKET_POLICY.equals(resourceType)) {
            deleteBucketPolicyIfPresent(physicalId);
        }
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    /**
     * Clears the policy the stack put on the bucket. AWS removes it on stack delete unless the
     * resource carries {@code DeletionPolicy: Retain}, and leaving it behind is how a dropped
     * policy resource reported DELETE_COMPLETE while the bucket kept its policy.
     *
     * <p>A bucket that is already gone is tolerated: the bucket resource in the same stack may be
     * deleted first, and there is then nothing left to clear.
     */
    private void deleteBucketPolicyIfPresent(String bucketName) {
        if (bucketName == null || bucketName.isBlank()) {
            return;
        }
        try {
            s3Service.deleteBucketPolicy(bucketName);
        } catch (AwsException e) {
            if (!"NoSuchBucket".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Bucket {0} is already gone, so its policy needs no removal", bucketName);
        }
    }
}

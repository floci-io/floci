package io.floci.aws.services.iot;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.FlociCertificateAuthority;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CertificateMaterialException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pem;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.BrokerCheck;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iot.model.IotCertificate;
import io.floci.aws.services.iot.model.IotJob;
import io.floci.aws.services.iot.model.IotJobExecution;
import io.floci.aws.services.iot.model.IotPolicy;
import io.floci.aws.services.iot.model.IotRetainedMessage;
import io.floci.aws.services.iot.model.IotShadow;
import io.floci.aws.services.iot.model.IotThingGroup;
import io.floci.aws.services.iot.model.IotThingType;
import io.floci.aws.services.iot.model.IotTopicRule;
import io.floci.aws.services.iot.model.Thing;
import io.floci.aws.services.iot.rules.RuleSql;
import io.floci.aws.services.iot.rules.RuleSqlContext;
import io.floci.aws.services.iot.rules.RuleSqlEvaluator;
import io.floci.aws.services.iot.rules.RuleSqlParseException;
import io.floci.aws.services.iot.rules.RuleSqlParser;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;

@ApplicationScoped
public class IotService {

    private static final Logger LOG = Logger.getLogger(IotService.class);

    public static final String NON_EXCLUSIVE_THING = "NON_EXCLUSIVE_THING";
    private static final String EXCLUSIVE_THING = "EXCLUSIVE_THING";
    /** The AWS IoT Core Developer Guide's "Maximum number of tags per resource". */
    private static final int MAX_TAGS_PER_RESOURCE = 50;

    static final String DEFAULT_ENDPOINT_TYPE = "iot:Data-ATS";

    private static final Pattern THING_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9:_-]{1,128}");
    private static final Pattern THING_TYPE_NAME_PATTERN = Pattern.compile("[a-zA-Z0-9:_-]+");
    private static final Pattern SHADOW_NAME_PATTERN = Pattern.compile("[$a-zA-Z0-9:_-]{1,64}");
    /** The {@code FirehoseSeparator} shape of the IoT API model. */
    private static final Pattern FIREHOSE_SEPARATOR = Pattern.compile("([\\n\\t])|(\\r\\n)|(,)");
    public static final int MAX_POLICY_VERSIONS = 5;

    /** One lock for every policy version write and the policy delete, so a cap check, an append and a delete cannot interleave. */
    private final Object policyWriteLock = new Object();
    /** Makes the duplicate check and the store write of RegisterCertificateWithoutCA one step. */
    private final Object certificateRegistrationLock = new Object();

    /** One lock for every shadow update and delete, so a shadow's previous, current and version stay consistent. */
    private final Object shadowWriteLock = new Object();
    /** One lock for every UpdateThing and DeleteThing, so a merge, a version check and the write are one step. */
    private final Object thingWriteLock = new Object();
    /** One lock for every thing group write, and for an indexing change that depends on which groups exist. */
    private final Object thingGroupWriteLock = new Object();

    /** certificateId to the partition and key it was last found under; see {@link #findRegisteredCertificate}. */
    private final Map<String, CertificateLocation> certificateLocations = new ConcurrentHashMap<>();

    private final StorageBackend<String, Thing> thingStore;
    private final StorageBackend<String, IotCertificate> certificateStore;
    private final StorageBackend<String, IotPolicy> policyStore;
    private final StorageBackend<String, Set<String>> policyAttachmentStore;
    private final StorageBackend<String, Set<String>> thingPrincipalStore;
    private final StorageBackend<String, IotShadow> shadowStore;
    private final StorageBackend<String, IotTopicRule> topicRuleStore;
    private final StorageBackend<String, IotRetainedMessage> retainedMessageStore;
    private final StorageBackend<String, IotJob> jobStore;
    private final StorageBackend<String, IotJobExecution> jobExecutionStore;
    private final StorageBackend<String, IotThingType> thingTypeStore;
    private final StorageBackend<String, IotThingGroup> thingGroupStore;
    private final StorageBackend<String, Set<String>> thingGroupMembershipStore;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final IotPublishEventRecorder publishEventRecorder;
    private final IotMqttBrokerService mqttBrokerService;
    private final SqsService sqsService;
    private final SnsService snsService;
    private final S3Service s3Service;
    private final KinesisService kinesisService;
    private final DynamoDbFacade dynamoDb;
    private final LambdaService lambdaService;
    private final FirehoseService firehoseService;
    private final CloudWatchLogsService cloudWatchLogsService;
    private final FlociCertificateAuthority certificateAuthority;
    private final IamPolicyEvaluator policyEvaluator;
    private final RuleSqlEvaluator ruleSqlEvaluator;
    /** Resolved lazily: fleet indexing reads this service, and dynamic thing groups are its queries. */
    private final Provider<IotFleetIndexingService> fleetIndexing;

    @Inject
    public IotService(StorageFactory storageFactory,
                      EmulatorConfig config,
                      RegionResolver regionResolver,
                       ObjectMapper objectMapper,
                        IotPublishEventRecorder publishEventRecorder,
                        IotMqttBrokerService mqttBrokerService,
                        SqsService sqsService,
                        SnsService snsService,
                        S3Service s3Service,
                        KinesisService kinesisService,
                        DynamoDbFacade dynamoDb,
                        LambdaService lambdaService,
                        FirehoseService firehoseService,
                        CloudWatchLogsService cloudWatchLogsService,
                        FlociCertificateAuthority certificateAuthority,
                        IamPolicyEvaluator policyEvaluator,
                        Provider<IotFleetIndexingService> fleetIndexing) {
        this(storageFactory.create("iot", "iot-things.json", new TypeReference<Map<String, Thing>>() {}),
                storageFactory.create("iot", "iot-certificates.json", new TypeReference<Map<String, IotCertificate>>() {}),
                storageFactory.create("iot", "iot-policies.json", new TypeReference<Map<String, IotPolicy>>() {}),
                storageFactory.create("iot", "iot-policy-attachments.json", new TypeReference<Map<String, Set<String>>>() {}),
                storageFactory.create("iot", "iot-thing-principals.json", new TypeReference<Map<String, Set<String>>>() {}),
                storageFactory.create("iot", "iot-shadows.json", new TypeReference<Map<String, IotShadow>>() {}),
                storageFactory.create("iot", "iot-topic-rules.json", new TypeReference<Map<String, IotTopicRule>>() {}),
                storageFactory.create("iot", "iot-retained-messages.json", new TypeReference<Map<String, IotRetainedMessage>>() {}),
                storageFactory.create("iot", "iot-jobs.json", new TypeReference<Map<String, IotJob>>() {}),
                storageFactory.create("iot", "iot-job-executions.json", new TypeReference<Map<String, IotJobExecution>>() {}),
                storageFactory.create("iot", "iot-thing-types.json", new TypeReference<Map<String, IotThingType>>() {}),
                storageFactory.create("iot", "iot-thing-groups.json", new TypeReference<Map<String, IotThingGroup>>() {}),
                storageFactory.create("iot", "iot-thing-group-memberships.json", new TypeReference<Map<String, Set<String>>>() {}),
                config, regionResolver, objectMapper, publishEventRecorder, mqttBrokerService, sqsService, snsService,
                s3Service, kinesisService, dynamoDb, lambdaService, firehoseService, cloudWatchLogsService, certificateAuthority,
                policyEvaluator, fleetIndexing);
    }

    IotService(StorageBackend<String, Thing> thingStore,
               StorageBackend<String, IotCertificate> certificateStore,
               StorageBackend<String, IotPolicy> policyStore,
                StorageBackend<String, Set<String>> policyAttachmentStore,
                 StorageBackend<String, Set<String>> thingPrincipalStore,
                  StorageBackend<String, IotShadow> shadowStore,
                  StorageBackend<String, IotTopicRule> topicRuleStore,
                  StorageBackend<String, IotRetainedMessage> retainedMessageStore,
                  StorageBackend<String, IotJob> jobStore,
                  StorageBackend<String, IotJobExecution> jobExecutionStore,
                  StorageBackend<String, IotThingType> thingTypeStore,
                  StorageBackend<String, IotThingGroup> thingGroupStore,
                  StorageBackend<String, Set<String>> thingGroupMembershipStore,
                  EmulatorConfig config,
                 RegionResolver regionResolver,
                 ObjectMapper objectMapper,
                  IotPublishEventRecorder publishEventRecorder,
                  IotMqttBrokerService mqttBrokerService,
                  SqsService sqsService,
                  SnsService snsService,
                  S3Service s3Service,
                  KinesisService kinesisService,
                  DynamoDbFacade dynamoDb,
                  LambdaService lambdaService,
                  FirehoseService firehoseService,
                  CloudWatchLogsService cloudWatchLogsService,
                  FlociCertificateAuthority certificateAuthority,
                  IamPolicyEvaluator policyEvaluator,
                  Provider<IotFleetIndexingService> fleetIndexing) {
        this.thingStore = thingStore;
        this.certificateStore = certificateStore;
        this.policyStore = policyStore;
        this.policyAttachmentStore = policyAttachmentStore;
        this.thingPrincipalStore = thingPrincipalStore;
        this.shadowStore = shadowStore;
        this.topicRuleStore = topicRuleStore;
        this.retainedMessageStore = retainedMessageStore;
        this.jobStore = jobStore;
        this.jobExecutionStore = jobExecutionStore;
        this.thingTypeStore = thingTypeStore;
        this.thingGroupStore = thingGroupStore;
        this.thingGroupMembershipStore = thingGroupMembershipStore;
        this.config = config;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.publishEventRecorder = publishEventRecorder;
        this.mqttBrokerService = mqttBrokerService;
        this.sqsService = sqsService;
        this.snsService = snsService;
        this.s3Service = s3Service;
        this.kinesisService = kinesisService;
        this.dynamoDb = dynamoDb;
        this.lambdaService = lambdaService;
        this.firehoseService = firehoseService;
        this.cloudWatchLogsService = cloudWatchLogsService;
        this.certificateAuthority = certificateAuthority;
        this.policyEvaluator = policyEvaluator;
        this.ruleSqlEvaluator = new RuleSqlEvaluator(objectMapper, Clock.systemUTC());
        this.fleetIndexing = fleetIndexing;
    }

    public String describeEndpoint(String endpointType) {
        String effectiveType = endpointType == null || endpointType.isBlank() ? DEFAULT_ENDPOINT_TYPE : endpointType;
        if (!Set.of(DEFAULT_ENDPOINT_TYPE, "iot:Data", "iot:Jobs", "iot:CredentialProvider").contains(effectiveType)) {
            throw new AwsException("InvalidRequestException", "Unsupported endpoint type: " + effectiveType, 400);
        }
        startMqttIfEnabled();
        return config.iotEndpointAddress();
    }

    public Thing createThing(String thingName, Map<String, String> attributes, String region) {
        return createThing(thingName, attributes, null, region);
    }

    public Thing createThing(String thingName, Map<String, String> attributes, String thingTypeName, String region) {
        startMqttIfEnabled();
        validateThingName(thingName);
        if (thingTypeName != null && !thingTypeName.isBlank()) {
            describeThingType(thingTypeName, region);
        }
        String key = thingKey(region, thingName);
        Thing existing = thingStore.get(key).orElse(null);
        if (existing != null) {
            if (existing.getAttributes().equals(attributes)
                    && Objects.equals(existing.getThingTypeName(), blankToNull(thingTypeName))) {
                return existing;
            }
            throw new AwsException("ResourceAlreadyExistsException", "Thing already exists: " + thingName, 409);
        }

        Instant now = Instant.now();
        Thing thing = new Thing();
        thing.setThingName(thingName);
        thing.setThingArn(regionResolver.buildArn("iot", region, "thing/" + thingName));
        thing.setThingId(UUID.randomUUID().toString());
        thing.setAttributes(attributes);
        thing.setThingTypeName(blankToNull(thingTypeName));
        thing.setVersion(1L);
        thing.setCreationDate(now);
        thing.setLastModifiedDate(now);
        thingStore.put(key, thing);
        return thing;
    }

    public Thing describeThing(String thingName, String region) {
        validateThingName(thingName);
        return thingStore.get(thingKey(region, thingName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Thing not found: " + thingName, 404));
    }

    public List<Thing> listThings(String region) {
        String prefix = "thing:" + region + ":";
        return thingStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(Thing::getThingName))
                .toList();
    }

    public Page<Thing> listThings(String region, Integer maxResults, String nextToken) {
        return paginate(listThings(region), maxResults, nextToken);
    }

    public Thing updateThing(String thingName, Map<String, String> attributes, Long expectedVersion, String region) {
        return updateThing(thingName, attributes, false, null, false, expectedVersion, region);
    }

    /** {@code attributes} is null when the request carries none, which leaves the stored ones as they are. */
    public Thing updateThing(String thingName, Map<String, String> attributes, boolean merge, String thingTypeName,
                             boolean removeThingType, Long expectedVersion, String region) {
        if (thingTypeName != null) {
            validateThingTypeName(thingTypeName);
        }
        if (removeThingType && thingTypeName != null) {
            throw new AwsException("InvalidRequestException", "Cannot remove thing type when thing type is not null", 400);
        }
        synchronized (thingWriteLock) {
            Thing thing = describeThing(thingName, region);
            if (thingTypeName != null && describeThingType(thingTypeName, region).isDeprecated()) {
                throw new AwsException("InvalidRequestException",
                        "Can not update a thing to use deprecated thing type: " + thingTypeName, 400);
            }
            requireThingVersion(thing, expectedVersion);
            if (attributes != null) {
                thing.setAttributes(updatedAttributes(thing.getAttributes(), attributes, merge));
            }
            if (thingTypeName != null || removeThingType) {
                thing.setThingTypeName(thingTypeName);
            }
            thing.setVersion(thing.getVersion() + 1);
            thing.setLastModifiedDate(Instant.now());
            thingStore.put(thingKey(region, thingName), thing);
            return thing;
        }
    }

    public void deleteThing(String thingName, String region) {
        deleteThing(thingName, null, region);
    }

    public void deleteThing(String thingName, Long expectedVersion, String region) {
        synchronized (thingWriteLock) {
            requireThingVersion(describeThing(thingName, region), expectedVersion);
            thingStore.delete(thingKey(region, thingName));
            for (String key : thingGroupMembershipStore.keys()) {
                if (key.startsWith("thing-group-membership:" + region + ":")) {
                    Set<String> members = new HashSet<>(thingGroupMembershipStore.get(key).orElse(Set.of()));
                    if (members.remove(thingName)) {
                        thingGroupMembershipStore.put(key, members);
                    }
                }
            }
        }
    }

    public Map<String, String> listTagsForResource(String resourceArn) {
        return new TreeMap<>(taggableForArn(resourceArn).tags());
    }

    public void tagResource(String resourceArn, Map<String, String> tags) {
        TaggableResource resource = taggableForArn(resourceArn);
        Map<String, String> updatedTags = new TreeMap<>(resource.tags());
        updatedTags.putAll(tags);
        resource.updateTags().accept(updatedTags);
    }

    public void untagResource(String resourceArn, List<String> tagKeys) {
        TaggableResource resource = taggableForArn(resourceArn);
        Map<String, String> updatedTags = new TreeMap<>(resource.tags());
        tagKeys.forEach(updatedTags::remove);
        resource.updateTags().accept(updatedTags);
    }

    public IotCertificate createKeysAndCertificate(boolean setAsActive, String region) {
        startMqttIfEnabled();
        return createCertificate(setAsActive, null, region);
    }

    public IotCertificate createCertificateFromCsr(String certificateSigningRequest, boolean setAsActive, String region) {
        if (certificateSigningRequest == null || certificateSigningRequest.isBlank()) {
            throw new AwsException("InvalidRequestException", "certificateSigningRequest is required", 400);
        }
        return createCertificate(setAsActive, certificateSigningRequest, region);
    }

    private IotCertificate createCertificate(boolean setAsActive, String certificateSigningRequest, String region) {
        startMqttIfEnabled();
        IotCertificate certificate = new IotCertificate();
        if (certificateSigningRequest == null) {
            issueFromLocalCa(certificate);
        } else {
            issueFromCsr(certificate, certificateSigningRequest);
        }
        certificate.setCertificateArn(regionResolver.buildArn("iot", region, "cert/" + certificate.getCertificateId()));
        certificate.setStatus(setAsActive ? "ACTIVE" : "INACTIVE");
        certificate.setCreationDate(Instant.now());
        certificateStore.put(certificateKey(region, certificate.getCertificateId()), withoutPrivateKey(certificate));
        return certificate;
    }

    /** As on AWS, the certificate is trusted because it is registered: no CA is checked, and its mode is {@code SNI_ONLY}. */
    public IotCertificate registerCertificateWithoutCa(String certificatePem, String status, String region) {
        startMqttIfEnabled();
        if (certificatePem == null || certificatePem.isBlank()) {
            throw new AwsException("InvalidRequestException", "certificatePem is required", 400);
        }
        String effectiveStatus = status == null ? "INACTIVE" : status;
        validateCertificateStatus(effectiveStatus);
        IotCertificate certificate = new IotCertificate();
        try {
            fill(certificate, Pem.parseCertificate(certificatePem));
        } catch (CertificateMaterialException e) {
            throw new AwsException("CertificateValidationException", e.getMessage(), 400);
        } catch (Exception e) {
            throw new AwsException("InternalFailureException", "Could not read device certificate: " + e.getMessage(), 500);
        }
        String key = certificateKey(region, certificate.getCertificateId());
        certificate.setCertificateArn(regionResolver.buildArn("iot", region, "cert/" + certificate.getCertificateId()));
        certificate.setStatus(effectiveStatus);
        certificate.setCertificateMode("SNI_ONLY");
        certificate.setCreationDate(Instant.now());
        synchronized (certificateRegistrationLock) {
            if (certificateStore.get(key).isPresent()) {
                throw new AwsException("ResourceAlreadyExistsException", "Certificate already exists: " + certificate.getCertificateId(), 409,
                        Map.of("resourceId", certificate.getCertificateId(), "resourceArn", certificate.getCertificateArn()));
            }
            certificateStore.put(key, certificate);
        }
        // A device that connected before may now be registered in a second account.
        certificateLocations.remove(certificate.getCertificateId());
        return certificate;
    }

    /** As on AWS, the private key is returned once and never kept: the stored record has none. */
    private static IotCertificate withoutPrivateKey(IotCertificate certificate) {
        IotCertificate stored = new IotCertificate();
        stored.setCertificateId(certificate.getCertificateId());
        stored.setCertificateArn(certificate.getCertificateArn());
        stored.setCertificatePem(certificate.getCertificatePem());
        stored.setPublicKey(certificate.getPublicKey());
        stored.setStatus(certificate.getStatus());
        stored.setCertificateMode(certificate.getCertificateMode());
        stored.setCreationDate(certificate.getCreationDate());
        stored.setNotBefore(certificate.getNotBefore());
        stored.setNotAfter(certificate.getNotAfter());
        stored.setTags(certificate.getTags());
        return stored;
    }

    /** As on AWS: a fresh RSA 2048 pair, the subject {@code AWS IoT Certificate}, and the private key returned once. */
    private void issueFromLocalCa(IotCertificate certificate) {
        CertificateGenerator.GeneratedCertificate issued = certificateAuthority.issueClientCertificate("AWS IoT Certificate");
        try {
            fill(certificate, Pem.parseCertificate(issued.certificatePem()));
            certificate.setPrivateKey(issued.privateKeyPem());
        } catch (Exception e) {
            throw new AwsException("InternalFailureException", "Could not issue device certificate: " + e.getMessage(), 500);
        }
    }

    /** The device keeps its key: only the certificate and its public key are stored. */
    private void issueFromCsr(IotCertificate certificate, String csrPem) {
        X509Certificate x509;
        try {
            x509 = certificateAuthority.signClientCsr(csrPem);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidRequestException", e.getMessage(), 400);
        }
        try {
            fill(certificate, x509);
        } catch (Exception e) {
            throw new AwsException("InternalFailureException", "Could not encode device certificate: " + e.getMessage(), 500);
        }
    }

    private static void fill(IotCertificate certificate, X509Certificate x509) throws Exception {
        CertificateGenerator pem = new CertificateGenerator();
        certificate.setCertificateId(certificateIdOf(x509));
        certificate.setCertificatePem(pem.toPem(x509));
        certificate.setPublicKey(pem.toPem(x509.getPublicKey()));
        certificate.setNotBefore(x509.getNotBefore().toInstant());
        certificate.setNotAfter(x509.getNotAfter().toInstant());
    }

    /** AWS IoT's certificateId is the lowercase hex SHA-256 of the certificate's DER encoding. */
    private static String certificateIdOf(X509Certificate x509) throws CertificateEncodingException {
        return Digests.sha256Hex(x509.getEncoded());
    }

    public IotCertificate describeCertificate(String certificateId, String region) {
        return certificateStore.get(certificateKey(region, certificateId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Certificate not found: " + certificateId, 404));
    }

    public List<IotCertificate> listCertificates(String region) {
        String prefix = "cert:" + region + ":";
        return certificateStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(IotCertificate::getCertificateId))
                .toList();
    }

    public void updateCertificate(String certificateId, String status, String region) {
        IotCertificate certificate = describeCertificate(certificateId, region);
        validateCertificateStatus(status);
        certificate.setStatus(status);
        certificateStore.put(certificateKey(region, certificateId), certificate);
    }

    public void deleteCertificate(String certificateId, String region) {
        IotCertificate certificate = describeCertificate(certificateId, region);
        if ("ACTIVE".equals(certificate.getStatus())) {
            throw new AwsException("InvalidRequestException", "Cannot delete ACTIVE certificate", 400);
        }
        if (certificateHasAttachments(certificate.getCertificateArn(), region)) {
            throw new AwsException("InvalidRequestException", "Cannot delete attached certificate", 400);
        }
        certificateStore.delete(certificateKey(region, certificateId));
        certificateLocations.remove(certificateId);
    }

    /** A device certificate the registry holds, with the account partition and region it was registered in. */
    public record RegisteredDevice(String accountId, String region, IotCertificate certificate) {
    }

    public record ConnectionPolicies(Supplier<List<String>> documents, Map<String, String> variables, String region, String accountId) {
    }

    private record CertificateLocation(String accountId, String key) {
    }

    /**
     * AWS IoT trusts a device certificate because it is registered, not because of who signed it.
     * The lookup key is the certificateId, which is the SHA-256 of the DER encoding, searched
     * across every account partition: a connecting device carries no request context. The
     * partition and key a certificate was found under are remembered, so a device's next connect
     * is one keyed read; a remembered location that no longer resolves is dropped and the scan
     * runs again. AWS picks the account from the server name; Floci cannot yet, so a certificate
     * registered in more than one account is refused rather than admitted under one of them.
     */
    public Optional<RegisteredDevice> findRegisteredCertificate(X509Certificate presented) {
        String certificateId;
        try {
            certificateId = certificateIdOf(presented);
        } catch (CertificateEncodingException e) {
            LOG.debugv("Could not fingerprint the presented device certificate: {0}", e.getMessage());
            return Optional.empty();
        }
        CertificateLocation known = certificateLocations.get(certificateId);
        if (known != null) {
            Optional<IotCertificate> current = getInAccount(certificateStore, known.accountId(), known.key());
            if (current.isPresent()) {
                return Optional.of(new RegisteredDevice(known.accountId(), regionOfCertificateKey(known.key()), current.get()));
            }
            certificateLocations.remove(certificateId, known);
        }
        // compute serializes this scan with the remove in registerCertificateWithoutCa, so a
        // registration in a second account cannot leave a stale location cached.
        CertificateLocation location = certificateLocations.compute(certificateId, (id, stale) -> locateRegistration(id));
        if (location == null) {
            return Optional.empty();
        }
        return getInAccount(certificateStore, location.accountId(), location.key())
                .map(certificate -> new RegisteredDevice(location.accountId(), regionOfCertificateKey(location.key()), certificate));
    }

    private CertificateLocation locateRegistration(String certificateId) {
        String suffix = ":" + certificateId;
        List<AccountAwareStorageBackend.AccountEntry<IotCertificate>> registrations =
                registeredCertificates(key -> key.startsWith("cert:") && key.endsWith(suffix));
        if (registrations.stream().map(AccountAwareStorageBackend.AccountEntry::accountId).distinct().count() > 1) {
            LOG.debugv("Refusing device certificate {0}: it is registered in more than one account", certificateId);
            return null;
        }
        return registrations.stream()
                .min(Comparator.comparing(AccountAwareStorageBackend.AccountEntry::key))
                .map(entry -> new CertificateLocation(entry.accountId(), entry.key()))
                .orElse(null);
    }

    private static String regionOfCertificateKey(String key) {
        return key.split(":", 3)[1];
    }

    /**
     * Decides {@code iot:Connect} for a client id the way AWS IoT does on a CONNECT: the certificate
     * must be ACTIVE and within its validity dates, the policies are the default versions attached
     * to the certificate in its own account and region, and the connection's policy variables go in
     * as condition keys. No policy means deny; an explicit deny wins.
     */
    public boolean isConnectAllowed(RegisteredDevice device, String clientId, String sourceIp, String domainName) {
        IotCertificate certificate = device.certificate();
        if (clientId == null || clientId.isBlank() || !"ACTIVE".equals(certificate.getStatus()) || !isWithinValidity(certificate)) {
            return false;
        }
        return isAllowed(devicePolicies(device, clientId, sourceIp, domainName), BrokerCheck.CONNECT, clientId);
    }

    /**
     * Decides {@code iot:Connect} for a client a custom authorizer admitted, from the policies its
     * function returned, with the basic connection variables: there is no certificate, so the thing
     * variables do not resolve.
     */
    public boolean isConnectAllowedBy(List<String> documents, String clientId, String sourceIp, String domainName) {
        return isAllowed(authorizerPolicies(documents, clientId, sourceIp, domainName), BrokerCheck.CONNECT, clientId);
    }

    /**
     * The policies of a device's certificate, re-read on every check, so an attach, a detach or a
     * new default version applies to a session that is already open.
     */
    public ConnectionPolicies devicePolicies(RegisteredDevice device, String clientId, String sourceIp, String domainName) {
        return new ConnectionPolicies(() -> attachedPolicyDocuments(device.certificate().getCertificateArn(), device.region(), device.accountId()),
                connectionVariables(device, clientId, sourceIp, domainName), device.region(), device.accountId());
    }

    /** The policies a custom authorizer returned, fixed for the session at connect. */
    public ConnectionPolicies authorizerPolicies(List<String> documents, String clientId, String sourceIp, String domainName) {
        // ponytail: the broker has no request context, so a custom-auth client connects to the default account and region.
        return new ConnectionPolicies(() -> documents, basicConnectionVariables(clientId, sourceIp, domainName),
                regionResolver.getDefaultRegion(), regionResolver.getDefaultAccountId());
    }

    /**
     * Decides what the broker checks for {@code check} ({@link IamAuthorizedActions#brokerAction}) on the IoT ARN of
     * {@code name} in the policies' account and region: {@code iot:Connect} on a client ID, {@code iot:Publish},
     * {@code iot:RetainPublish} and {@code iot:Receive} on a topic, {@code iot:Subscribe} on a filter. The documents are
     * evaluated as they are written, with the connection's variables offered as condition keys. The
     * {@code ${...}} placeholders are the evaluator's to resolve, from that same context, because the
     * developer guide gives IoT no policy language of its own: its policies "follow the same
     * conventions as IAM policies" and "the same policy evaluation logic", and a variable is one
     * "that can be used in AWS IoT Core policies in the Resource or Condition block", which is where
     * that resolver substitutes and the only place AWS says a variable has meaning. No policy means
     * deny; an explicit deny wins.
     */
    public boolean isAllowed(ConnectionPolicies policies, BrokerCheck check, String name) {
        List<String> documents = policies.documents().get();
        if (documents.isEmpty()) {
            return false;
        }
        Map<String, List<String>> conditionContext = new LinkedHashMap<>();
        policies.variables().forEach((key, value) -> conditionContext.put(key, List.of(value)));
        IamAuthorizedActions.BrokerAction checked = IamAuthorizedActions.brokerAction("iot", check);
        String arn = AwsArnUtils.Arn.of("iot", policies.region(), policies.accountId(), checked.on(name)).toString();
        return policyEvaluator.evaluate(CallerContext.of(documents), null, checked.action(), arn, conditionContext)
                == IamPolicyEvaluator.Decision.ALLOW;
    }

    private static boolean isWithinValidity(IotCertificate certificate) {
        Instant now = Instant.now();
        return (certificate.getNotBefore() == null || !now.isBefore(certificate.getNotBefore()))
                && (certificate.getNotAfter() == null || now.isBefore(certificate.getNotAfter()));
    }

    private List<String> attachedPolicyDocuments(String certificateArn, String region, String accountId) {
        String prefix = "policy-attachment:" + region + ":";
        return keysForAccount(policyAttachmentStore, accountId).stream()
                .filter(key -> key.startsWith(prefix))
                .filter(key -> getInAccount(policyAttachmentStore, accountId, key).orElse(Set.of()).contains(certificateArn))
                .map(key -> key.substring(prefix.length()))
                .sorted()
                .map(policyName -> getInAccount(policyStore, accountId, policyKey(region, policyName)))
                .flatMap(Optional::stream)
                .map(IotPolicy::getPolicyDocument)
                .filter(Objects::nonNull)
                .toList();
    }

    /**
     * The policy variables AWS IoT Core gives a device's connection, where {@link IotPolicyVariables} reads each: the
     * basic ones from the connection's fields and address, and the thing ones, which resolve only when the thing the
     * connection names is attached to the certificate, as on AWS, whether it is attached being a variable of its own.
     */
    private Map<String, String> connectionVariables(RegisteredDevice device, String clientId, String sourceIp, String domainName) {
        ObjectNode event = IotCustomAuthorizer.protocolData(domainName, clientId, null, null, null);
        String thingName = IotPolicyVariables.thingName(event);
        Optional<Thing> thing = thingName == null ? Optional.empty()
                : getInAccount(thingStore, device.accountId(), thingKey(device.region(), thingName));
        boolean attached = thing.isPresent()
                && getInAccount(thingPrincipalStore, device.accountId(), thingPrincipalKey(device.region(), thingName))
                        .orElse(Set.of()).contains(device.certificate().getCertificateArn());
        Map<String, JsonNode> outputs = new LinkedHashMap<>(connectionOutputs(sourceIp));
        if (attached) {
            outputs.put("DescribeThing", thingDescription(thing.get()));
        }
        return IotPolicyVariables.of(event, outputs, Map.of("AttachThingPrincipal", attached));
    }

    /** The policy variables of a connection that presented no certificate: the basic ones only. */
    private static Map<String, String> basicConnectionVariables(String clientId, String sourceIp, String domainName) {
        return IotPolicyVariables.of(IotCustomAuthorizer.protocolData(domainName, clientId, null, null, null),
                connectionOutputs(sourceIp), Map.of());
    }

    /** The connection's socket information, as GetThingConnectivityData's output gives it, by that operation. */
    private static Map<String, JsonNode> connectionOutputs(String sourceIp) {
        ObjectNode connectivity = JsonNodeFactory.instance.objectNode();
        if (sourceIp != null) {
            connectivity.put("sourceIp", sourceIp);
        }
        return Map.of("GetThingConnectivityData", connectivity);
    }

    /**
     * The tags IoT keeps on the policy or topic rule an ARN names, read in place in the ARN's account and Region, which
     * IAM's {@code aws:ResourceTag} keys take; empty for any other ARN or one IoT does not hold. The Service Reference
     * gives no such key to a thing or a certificate.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "iot")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        String region = parsed.region();
        String resource = parsed.resource();
        int slash = resource.indexOf('/');
        if (slash < 0) {
            return Map.of();
        }
        String id = resource.substring(slash + 1);
        Optional<Map<String, String>> tags = switch (resource.substring(0, slash)) {
            case "policy" -> AccountAwareStorageBackend.readInAccount(policyStore, account, policyKey(region, id))
                    .filter(policy -> arn.equals(policy.getPolicyArn()))
                    .map(IotPolicy::getTags);
            case "rule" -> AccountAwareStorageBackend.readInAccount(topicRuleStore, account, topicRuleKey(region, id))
                    .filter(rule -> arn.equals(rule.getRuleArn()))
                    .map(IotTopicRule::getTags);
            default -> Optional.empty();
        };
        return tags.<Map<String, String>>map(LinkedHashMap::new).orElse(Map.of());
    }

    /** DescribeThing's output for the thing. */
    public ObjectNode thingDescription(Thing thing) {
        ObjectNode response = objectMapper.createObjectNode();
        response.put("thingName", thing.getThingName());
        response.put("thingArn", thing.getThingArn());
        response.put("thingId", thing.getThingId());
        response.put("thingTypeName", thing.getThingTypeName());
        response.set("attributes", objectMapper.valueToTree(thing.getAttributes()));
        response.put("version", thing.getVersion());
        if (thing.getCreationDate() != null) {
            response.put("creationDate", EpochSeconds.fromInstant(thing.getCreationDate()));
        }
        if (thing.getLastModifiedDate() != null) {
            response.put("lastModifiedDate", EpochSeconds.fromInstant(thing.getLastModifiedDate()));
        }
        return response;
    }

    private List<AccountAwareStorageBackend.AccountEntry<IotCertificate>> registeredCertificates(Predicate<String> keyFilter) {
        return AccountAwareStorageBackend.entriesInEveryAccount(
                certificateStore, regionResolver.getDefaultAccountId(), keyFilter);
    }

    private static <V> Set<String> keysForAccount(StorageBackend<String, V> store, String accountId) {
        return store instanceof AccountAwareStorageBackend<V> aware ? aware.keysForAccount(accountId) : store.keys();
    }

    public IotPolicy createPolicy(String policyName, String policyDocument, String region) {
        startMqttIfEnabled();
        if (policyStore.get(policyKey(region, policyName)).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsException", "Policy already exists: " + policyName, 409);
        }
        IotPolicy policy = new IotPolicy();
        policy.setPolicyName(policyName);
        policy.setPolicyArn(regionResolver.buildArn("iot", region, "policy/" + policyName));
        policy.setPolicyDocument(policyDocument);
        policy.setDefaultVersionId("1");
        policy.setCreationDate(Instant.now());
        IotPolicy.PolicyVersion version = new IotPolicy.PolicyVersion();
        version.setVersionId("1");
        version.setDocument(policyDocument);
        version.setCreateDate(policy.getCreationDate());
        policy.setVersions(List.of(version));
        policyStore.put(policyKey(region, policyName), policy);
        return policy;
    }

    public IotPolicy getPolicy(String policyName, String region) {
        return policyStore.get(policyKey(region, policyName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Policy not found: " + policyName, 404));
    }

    public List<IotPolicy> listPolicies(String region) {
        String prefix = "policy:" + region + ":";
        return policyStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(IotPolicy::getPolicyName))
                .toList();
    }

    public void deletePolicy(String policyName, String region) {
        synchronized (policyWriteLock) {
            getPolicy(policyName, region);
            if (!policyAttachmentStore.get(policyAttachmentKey(region, policyName)).orElse(Set.of()).isEmpty()) {
                throw new AwsException("InvalidRequestException", "Cannot delete attached policy", 400);
            }
            policyStore.delete(policyKey(region, policyName));
            policyAttachmentStore.delete(policyAttachmentKey(region, policyName));
        }
    }

    public IotPolicy.PolicyVersion createPolicyVersion(String policyName, String policyDocument, boolean setAsDefault, String region) {
        synchronized (policyWriteLock) {
            IotPolicy policy = getPolicy(policyName, region);
            if (policy.getVersions().size() >= MAX_POLICY_VERSIONS) {
                throw new AwsException("VersionsLimitExceededException", "The policy " + policyName
                        + " already has the maximum number of versions (" + MAX_POLICY_VERSIONS + ")", 409);
            }
            int next = policy.getVersions().stream()
                    .map(IotPolicy.PolicyVersion::getVersionId)
                    .mapToInt(Integer::parseInt)
                    .max()
                    .orElse(0) + 1;
            IotPolicy.PolicyVersion version = new IotPolicy.PolicyVersion();
            version.setVersionId(Integer.toString(next));
            version.setDocument(policyDocument);
            version.setCreateDate(Instant.now());
            List<IotPolicy.PolicyVersion> versions = new ArrayList<>(policy.getVersions());
            versions.add(version);
            policy.setVersions(versions);
            if (setAsDefault) {
                policy.setDefaultVersionId(version.getVersionId());
                policy.setPolicyDocument(policyDocument);
            }
            policyStore.put(policyKey(region, policyName), policy);
            return version;
        }
    }

    public IotPolicy.PolicyVersion getPolicyVersion(String policyName, String versionId, String region) {
        IotPolicy policy = getPolicy(policyName, region);
        return policy.getVersions().stream()
                .filter(version -> versionId.equals(version.getVersionId()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Policy version not found: " + versionId, 404));
    }

    public List<IotPolicy.PolicyVersion> listPolicyVersions(String policyName, String region) {
        return getPolicy(policyName, region).getVersions().stream()
                .sorted(Comparator.comparing(IotPolicy.PolicyVersion::getVersionId))
                .toList();
    }

    public void setDefaultPolicyVersion(String policyName, String versionId, String region) {
        synchronized (policyWriteLock) {
            IotPolicy policy = getPolicy(policyName, region);
            IotPolicy.PolicyVersion version = getPolicyVersion(policyName, versionId, region);
            policy.setDefaultVersionId(versionId);
            policy.setPolicyDocument(version.getDocument());
            policyStore.put(policyKey(region, policyName), policy);
        }
    }

    public void deletePolicyVersion(String policyName, String versionId, String region) {
        synchronized (policyWriteLock) {
            IotPolicy policy = getPolicy(policyName, region);
            if (versionId.equals(policy.getDefaultVersionId())) {
                throw new AwsException("InvalidRequestException", "Cannot delete default policy version", 400);
            }
            List<IotPolicy.PolicyVersion> versions = policy.getVersions().stream()
                    .filter(version -> !versionId.equals(version.getVersionId()))
                    .toList();
            if (versions.size() == policy.getVersions().size()) {
                throw new AwsException("ResourceNotFoundException", "Policy version not found: " + versionId, 404);
            }
            policy.setVersions(versions);
            policyStore.put(policyKey(region, policyName), policy);
        }
    }

    /**
     * Deletes the oldest versions until one more fits under the cap, which is what the AWS
     * CloudFormation handler means to do once the service refuses a sixth (it sorts version ids as
     * text, so past nine it picks another one). A policy persisted before the cap can hold more
     * than five, so this deletes as many as it takes. A default version cannot be deleted, so when
     * the oldest is the default the newest becomes the default first. One step under the policy
     * write lock, so nothing else can move the selection in between.
     */
    public void makeRoomForPolicyVersion(String policyName, String region) {
        synchronized (policyWriteLock) {
            IotPolicy policy = getPolicy(policyName, region);
            while (policy.getVersions().size() >= MAX_POLICY_VERSIONS) {
                List<IotPolicy.PolicyVersion> versions = policy.getVersions().stream()
                        .sorted(Comparator.comparingInt(version -> Integer.parseInt(version.getVersionId())))
                        .toList();
                String oldest = versions.get(0).getVersionId();
                if (oldest.equals(policy.getDefaultVersionId())) {
                    setDefaultPolicyVersion(policyName, versions.get(versions.size() - 1).getVersionId(), region);
                }
                deletePolicyVersion(policyName, oldest, region);
                policy = getPolicy(policyName, region);
            }
        }
    }

    public void attachPolicy(String policyName, String target, String region) {
        getPolicy(policyName, region);
        Set<String> targets = new HashSet<>(policyAttachmentStore.get(policyAttachmentKey(region, policyName)).orElse(Set.of()));
        targets.add(target);
        policyAttachmentStore.put(policyAttachmentKey(region, policyName), targets);
    }

    public void detachPolicy(String policyName, String target, String region) {
        Set<String> targets = new HashSet<>(policyAttachmentStore.get(policyAttachmentKey(region, policyName)).orElse(Set.of()));
        targets.remove(target);
        policyAttachmentStore.put(policyAttachmentKey(region, policyName), targets);
    }

    public void attachThingPrincipal(String thingName, String principal, String region) {
        describeThing(thingName, region);
        if (principal == null || principal.isBlank()) {
            throw new AwsException("InvalidRequestException", "Principal is required", 400);
        }
        Set<String> principals = new HashSet<>(thingPrincipalStore.get(thingPrincipalKey(region, thingName)).orElse(Set.of()));
        principals.add(principal);
        thingPrincipalStore.put(thingPrincipalKey(region, thingName), principals);
    }

    public void detachThingPrincipal(String thingName, String principal, String region) {
        Set<String> principals = new HashSet<>(thingPrincipalStore.get(thingPrincipalKey(region, thingName)).orElse(Set.of()));
        principals.remove(principal);
        thingPrincipalStore.put(thingPrincipalKey(region, thingName), principals);
    }

    public Set<String> listThingPrincipals(String thingName, String region) {
        describeThing(thingName, region);
        return new TreeSet<>(thingPrincipalStore.get(thingPrincipalKey(region, thingName)).orElse(Set.of()));
    }

    public Set<String> listPrincipalThings(String principal, String region) {
        String prefix = "thing-principal:" + region + ":";
        Set<String> things = new TreeSet<>();
        for (String key : thingPrincipalStore.keys()) {
            if (key.startsWith(prefix) && thingPrincipalStore.get(key).orElse(Set.of()).contains(principal)) {
                things.add(key.substring(prefix.length()));
            }
        }
        return things;
    }

    public Page<String> listThingPrincipalsV2(String thingName, String thingPrincipalType, String region,
                                              Integer maxResults, String nextToken) {
        validateV2PageSize(maxResults);
        return paginate(ofThingPrincipalType(thingPrincipalType, listThingPrincipals(thingName, region)), maxResults, nextToken);
    }

    public Page<String> listPrincipalThingsV2(String principal, String thingPrincipalType, String region,
                                              Integer maxResults, String nextToken) {
        if (principal == null || principal.isBlank()) {
            throw new AwsException("InvalidRequestException", "Principal is required", 400);
        }
        validateV2PageSize(maxResults);
        return paginate(ofThingPrincipalType(thingPrincipalType, listPrincipalThings(principal, region)), maxResults, nextToken);
    }

    /** The V2 principal lists accept 1 to 250 results per page, as on AWS. */
    private static void validateV2PageSize(Integer maxResults) {
        if (maxResults != null && (maxResults < 1 || maxResults > 250)) {
            throw new AwsException("InvalidRequestException", "maxResults must be between 1 and 250", 400);
        }
    }

    /** Exclusive attachment is not modelled, so every attachment is {@code NON_EXCLUSIVE_THING}. */
    private static List<String> ofThingPrincipalType(String thingPrincipalType, Set<String> attachments) {
        if (thingPrincipalType == null || NON_EXCLUSIVE_THING.equals(thingPrincipalType)) {
            return List.copyOf(attachments);
        }
        if (EXCLUSIVE_THING.equals(thingPrincipalType)) {
            return List.of();
        }
        throw new AwsException("InvalidRequestException", "Unsupported thingPrincipalType: " + thingPrincipalType, 400);
    }

    public List<IotPolicy> listAttachedPolicies(String target, String region) {
        String prefix = "policy-attachment:" + region + ":";
        return policyAttachmentStore.keys().stream()
                .filter(key -> key.startsWith(prefix) && policyAttachmentStore.get(key).orElse(Set.of()).contains(target))
                .map(key -> key.substring(prefix.length()))
                .map(policyName -> policyStore.get(policyKey(region, policyName)))
                .flatMap(Optional::stream)
                .sorted(Comparator.comparing(IotPolicy::getPolicyName))
                .toList();
    }

    public Set<String> listTargetsForPolicy(String policyName, String region) {
        getPolicy(policyName, region);
        return new TreeSet<>(policyAttachmentStore.get(policyAttachmentKey(region, policyName)).orElse(Set.of()));
    }

    /**
     * The shadow as AWS's GetThingShadow returns it: the stored state with the delta, when there is
     * one, the stored metadata, the version and the current time. Publishes nothing.
     */
    public JsonNode getThingShadow(String thingName, String shadowName, String region) {
        return getThingShadow(thingName, shadowName, regionResolver.getAccountId(), region);
    }

    /** The shadow as {@link #getThingShadow(String, String, String)} returns it, read in {@code accountId}. */
    JsonNode getThingShadow(String thingName, String shadowName, String accountId, String region) {
        IotShadow shadow = shadowIn(accountId, shadowKey(region, thingName, shadowName))
                .orElseThrow(() -> shadowNotFound(thingName));
        ObjectNode document = storedShadowDocument(shadow);
        ObjectNode state = (ObjectNode) document.get("state");
        ObjectNode delta = shadowDelta(state.path("desired"), state.path("reported"));
        if (!delta.isEmpty()) {
            state.set("delta", delta);
        }
        ObjectNode response = objectMapper.createObjectNode();
        response.set("state", state);
        response.set("metadata", document.get("metadata"));
        response.put("version", shadow.getVersion());
        response.put("timestamp", Instant.now().getEpochSecond());
        return response;
    }

    public JsonNode updateThingShadow(String thingName, String shadowName, JsonNode request, String region) {
        return updateThingShadow(thingName, shadowName, request, regionResolver.getAccountId(), region, Runnable::run);
    }

    /**
     * Applies the update and returns the update/accepted document, which is also the
     * UpdateThingShadow response, after publishing accepted, documents and, when desired and
     * reported differ, delta, each handing its rule evaluation to {@code ruleRunner}.
     */
    JsonNode updateThingShadow(String thingName, String shadowName, JsonNode request, String accountId, String region,
                               Executor ruleRunner) {
        ShadowUpdate update;
        synchronized (shadowWriteLock) {
            update = writeShadowUpdate(thingName, shadowName, request, accountId, region);
        }
        ReservedShadowTopic topics = new ReservedShadowTopic(thingName, shadowName, "update");
        publishShadowEvent(topics.acceptedTopic(), update.accepted(), accountId, region, ruleRunner);
        publishShadowEvent(topics.documentsTopic(), update.documents(), accountId, region, ruleRunner);
        if (update.delta() != null) {
            publishShadowEvent(topics.deltaTopic(), update.delta(), accountId, region, ruleRunner);
        }
        return update.accepted();
    }

    public JsonNode deleteThingShadow(String thingName, String shadowName, String region) {
        return deleteThingShadow(thingName, shadowName, null, regionResolver.getAccountId(), region, Runnable::run);
    }

    /** Deletes the shadow and returns the delete/accepted document after publishing it. */
    JsonNode deleteThingShadow(String thingName, String shadowName, String clientToken, String accountId,
                               String region, Executor ruleRunner) {
        ObjectNode accepted = objectMapper.createObjectNode();
        synchronized (shadowWriteLock) {
            String key = shadowKey(region, thingName, shadowName);
            IotShadow shadow = shadowIn(accountId, key).orElseThrow(() -> shadowNotFound(thingName));
            deleteInAccount(shadowStore, accountId, key);
            accepted.put("version", shadow.getVersion());
        }
        accepted.put("timestamp", Instant.now().getEpochSecond());
        withClientToken(accepted, clientToken);
        publishShadowEvent(new ReservedShadowTopic(thingName, shadowName, "delete").acceptedTopic(), accepted, accountId,
                region, ruleRunner);
        return accepted;
    }

    /** The read-modify-write of one update; the caller holds {@link #shadowWriteLock}. */
    private ShadowUpdate writeShadowUpdate(String thingName, String shadowName, JsonNode request, String accountId,
                                           String region) {
        String key = shadowKey(region, thingName, shadowName);
        IotShadow existing = shadowIn(accountId, key).orElse(null);
        long currentVersion = existing == null ? 0 : existing.getVersion();
        if (request.hasNonNull("version") && JsonNodes.asLong(request.path("version"), 0L) != currentVersion) {
            throw new AwsException("ConflictException", "Version conflict", 409);
        }
        long timestamp = Instant.now().getEpochSecond();
        String clientToken = JsonNodes.asText(request.path("clientToken"), null);
        ObjectNode document = existing == null ? emptyShadowDocument() : storedShadowDocument(existing);
        ObjectNode previous = existing == null ? null : shadowSnapshot(document, currentVersion);
        ObjectNode state = (ObjectNode) document.get("state");
        ObjectNode metadata = (ObjectNode) document.get("metadata");
        JsonNode requestState = request.path("state");
        mergeShadowSection(state, metadata, "desired", requestState.path("desired"), timestamp);
        mergeShadowSection(state, metadata, "reported", requestState.path("reported"), timestamp);
        long version = currentVersion + 1;
        document.put("version", version);
        document.put("timestamp", timestamp);

        IotShadow shadow = new IotShadow();
        shadow.setThingName(thingName);
        shadow.setShadowName(blankToNull(shadowName));
        shadow.setVersion(version);
        shadow.setDocument(document.toString());
        putInAccount(shadowStore, accountId, key, shadow);

        ObjectNode accepted = objectMapper.createObjectNode();
        if (!requestState.isMissingNode()) {
            accepted.set("state", requestState);
            accepted.set("metadata", shadowMetadata(requestState, timestamp));
        }
        accepted.put("version", version);
        accepted.put("timestamp", timestamp);
        withClientToken(accepted, clientToken);

        ObjectNode documents = objectMapper.createObjectNode();
        if (previous == null) {
            documents.putNull("previous");
        } else {
            documents.set("previous", previous);
        }
        documents.set("current", shadowSnapshot(document, version));
        documents.put("timestamp", timestamp);
        withClientToken(documents, clientToken);

        ObjectNode deltaState = shadowDelta(state.path("desired"), state.path("reported"));
        if (deltaState.isEmpty()) {
            return new ShadowUpdate(accepted, documents, null);
        }
        ObjectNode delta = objectMapper.createObjectNode();
        delta.put("version", version);
        delta.put("timestamp", timestamp);
        delta.set("state", deltaState);
        delta.set("metadata", deltaMetadata(deltaState, metadata.path("desired")));
        withClientToken(delta, clientToken);
        return new ShadowUpdate(accepted, documents, delta);
    }

    private AwsException shadowNotFound(String thingName) {
        return new AwsException("ResourceNotFoundException", "Shadow not found: " + thingName, 404);
    }

    private ObjectNode emptyShadowDocument() {
        ObjectNode document = objectMapper.createObjectNode();
        document.putObject("state");
        document.putObject("metadata");
        return document;
    }

    /** The stored document with {@code state} and {@code metadata} objects; one stored before metadata was kept gets metadata stamped with its stored timestamp. */
    private ObjectNode storedShadowDocument(IotShadow shadow) {
        ObjectNode document = readJson(shadow.getDocument()) instanceof ObjectNode stored ? stored : objectMapper.createObjectNode();
        if (!document.path("state").isObject()) {
            document.putObject("state");
        }
        if (!document.path("metadata").isObject()) {
            document.set("metadata", shadowMetadata(document.get("state"), JsonNodes.asLong(document.path("timestamp"), 0L)));
        }
        return document;
    }

    /** The {@code previous} or {@code current} member of update/documents, which carries no timestamp. */
    private ObjectNode shadowSnapshot(ObjectNode document, long version) {
        ObjectNode snapshot = objectMapper.createObjectNode();
        snapshot.set("state", document.get("state").deepCopy());
        snapshot.set("metadata", document.get("metadata").deepCopy());
        snapshot.put("version", version);
        return snapshot;
    }

    /** The desired values whose reported value is missing or different: nested objects compared key by key, arrays and scalars whole. */
    private ObjectNode shadowDelta(JsonNode desired, JsonNode reported) {
        ObjectNode delta = objectMapper.createObjectNode();
        if (!desired.isObject()) {
            return delta;
        }
        desired.properties().iterator().forEachRemaining(entry -> {
            JsonNode desiredValue = entry.getValue();
            JsonNode reportedValue = reported.path(entry.getKey());
            if (desiredValue.isObject() && reportedValue.isObject()) {
                ObjectNode nested = shadowDelta(desiredValue, reportedValue);
                if (!nested.isEmpty()) {
                    delta.set(entry.getKey(), nested);
                }
            } else if (reportedValue.isMissingNode() || !sameShadowValue(desiredValue, reportedValue)) {
                delta.set(entry.getKey(), desiredValue);
            }
        });
        return delta;
    }

    /**
     * As on AWS, two numbers are equal when both their double and long values are; integers beyond long and
     * anything else, arrays included, compare exactly.
     */
    private static boolean sameShadowValue(JsonNode desired, JsonNode reported) {
        if (desired.isNumber() && reported.isNumber() && !desired.isBigInteger() && !reported.isBigInteger()) {
            return desired.doubleValue() == reported.doubleValue() && JsonNodes.longValue(desired) == JsonNodes.longValue(reported);
        }
        return desired.equals(reported);
    }

    /** The stored desired metadata of exactly the values in {@code delta}, following nested objects. */
    private ObjectNode deltaMetadata(JsonNode delta, JsonNode desiredMetadata) {
        ObjectNode metadata = objectMapper.createObjectNode();
        delta.properties().iterator().forEachRemaining(entry -> {
            JsonNode valueMetadata = desiredMetadata.get(entry.getKey());
            if (valueMetadata == null) {
                return;
            }
            if (entry.getValue().isObject() && valueMetadata.isObject()) {
                metadata.set(entry.getKey(), deltaMetadata(entry.getValue(), valueMetadata));
            } else {
                metadata.set(entry.getKey(), valueMetadata.deepCopy());
            }
        });
        return metadata;
    }

    /** AWS's metadata mirror of a state value: every leaf, a null included, becomes the update timestamp. */
    private JsonNode shadowMetadata(JsonNode value, long timestamp) {
        if (value.isObject()) {
            ObjectNode metadata = objectMapper.createObjectNode();
            value.properties().iterator().forEachRemaining(entry -> metadata.set(entry.getKey(), shadowMetadata(entry.getValue(), timestamp)));
            return metadata;
        }
        if (value.isArray()) {
            ArrayNode metadata = objectMapper.createArrayNode();
            value.forEach(element -> metadata.add(shadowMetadata(element, timestamp)));
            return metadata;
        }
        ObjectNode leaf = objectMapper.createObjectNode();
        leaf.put("timestamp", timestamp);
        return leaf;
    }

    /**
     * Publishes one shadow response: fanned out to MQTT subscribers once, recorded once and
     * evaluated once against the topic rules of the account and region that own the shadow, as a
     * message with no MQTT client. The rules and their actions run as that account in that region,
     * since a broker worker has no request of its own.
     */
    private void publishShadowEvent(String topic, JsonNode payload, String accountId, String region,
                                    Executor ruleRunner) {
        byte[] bytes = payload.toString().getBytes(StandardCharsets.UTF_8);
        mqttBrokerService.publishInAccount(accountId, region, topic, bytes);
        handlePublish(topic, bytes, true, region, null,
                rules -> ruleRunner.execute(() -> RequestScopes.runAs(accountId, region, rules)));
    }

    public List<String> listNamedShadowsForThing(String thingName, String region) {
        String prefix = "shadow:" + region + ":" + thingName + ":";
        return shadowStore.scan(key -> key.startsWith(prefix)).stream()
                .map(IotShadow::getShadowName)
                .filter(name -> name != null && !name.isBlank())
                .sorted()
                .toList();
    }

    public void publish(String topic, byte[] payload) {
        publish(topic, payload, false, 0, null, null);
    }

    /**
     * A publish from outside the broker, such as the data plane Publish API: retained, recorded and
     * run through the topic rules before it returns, then delivered to the broker's matching
     * subscribers. {@code clientId} is what a rule's clientid() reports, null for the data plane.
     */
    public void publish(String topic, byte[] payload, boolean retain, int qos, String region, String clientId) {
        if (qos == 2) {
            throw new AwsException("InvalidRequestException", "QoS 2 is currently not supported", 400);
        }
        if (qos != 0 && qos != 1) {
            throw new AwsException("InvalidRequestException", "Invalid QoS value: " + qos, 400);
        }
        publish(topic, payload, retain, qos, region, clientId, Runnable::run);
        mqttBrokerService.publish(topic, payload, qos);
    }

    /**
     * Stores or clears the retained message and records the publish on the calling thread, then
     * hands the topic rule evaluation to {@code ruleRunner}.
     */
    public void publish(String topic, byte[] payload, boolean retain, int qos, String region, String clientId,
                        Executor ruleRunner) {
        byte[] eventPayload = payload == null ? new byte[0] : payload;
        if (retain) {
            if (eventPayload.length == 0) {
                retainedMessageStore.delete(retainedMessageKey(topic));
            } else {
                IotRetainedMessage retained = new IotRetainedMessage();
                retained.setTopic(topic);
                retained.setPayload(Base64.getEncoder().encodeToString(eventPayload));
                retained.setQos(qos);
                retained.setLastModifiedTime(Instant.now());
                retainedMessageStore.put(retainedMessageKey(topic), retained);
            }
        }
        handlePublish(topic, eventPayload, true, region, clientId, ruleRunner);
    }

    public void deleteConnection(String clientId, boolean cleanSession, boolean preventWillMessage) {
        validateMqttClientId(clientId);
        boolean disconnected = mqttBrokerService.disconnectClient(clientId, cleanSession, preventWillMessage);
        if (!disconnected) {
            throw new AwsException("ResourceNotFoundException", "MQTT client is not connected: " + clientId, 404);
        }
    }

    public IotMqttBrokerService.ConnectionInfo getConnection(String clientId) {
        validateMqttClientId(clientId);
        return mqttBrokerService.getConnection(clientId)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "MQTT client is not connected: " + clientId, 404));
    }

    public Page<String> listSubscriptions(String clientId, Integer maxResults, String nextToken, String region) {
        validateMqttClientId(clientId);
        String accountId = regionResolver.getAccountId();
        if (!mqttBrokerService.hasSession(accountId, region, clientId)) {
            throw new AwsException("ResourceNotFoundException", "MQTT client has no session: " + clientId, 404);
        }
        return paginate(mqttBrokerService.listSubscriptions(accountId, region, clientId), maxResults, nextToken);
    }

    public void sendDirectMessage(String clientId, String topic, byte[] payload) {
        getConnection(clientId);
        if (topic == null || topic.isBlank()) {
            throw new AwsException("InvalidRequestException", "topic is required", 400);
        }
        mqttBrokerService.publish(topic, payload == null ? new byte[0] : payload);
    }

    public IotRetainedMessage getRetainedMessage(String topic) {
        return retainedMessageStore.get(retainedMessageKey(topic))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Retained message not found: " + topic, 404));
    }

    public Page<IotRetainedMessage> listRetainedMessages(Integer maxResults, String nextToken) {
        List<IotRetainedMessage> messages = retainedMessageStore.scan(key -> key.startsWith("retained:")).stream()
                .sorted(Comparator.comparing(IotRetainedMessage::getTopic))
                .toList();
        return paginate(messages, maxResults, nextToken);
    }

    public IotThingType createThingType(String thingTypeName, JsonNode properties, String region) {
        String key = thingTypeKey(region, thingTypeName);
        IotThingType existing = thingTypeStore.get(key).orElse(null);
        if (existing != null) {
            if (Objects.equals(existing.getDescription(), JsonNodes.asText(properties.path("thingTypeDescription"), null))
                    && existing.getSearchableAttributes().equals(stringList(properties.path("searchableAttributes")))) {
                return existing;
            }
            throw new AwsException("ResourceAlreadyExistsException", "Thing type already exists: " + thingTypeName, 409);
        }
        IotThingType type = new IotThingType();
        type.setThingTypeName(thingTypeName);
        type.setThingTypeArn(regionResolver.buildArn("iot", region, "thingtype/" + thingTypeName));
        type.setThingTypeId(UUID.randomUUID().toString());
        updateThingTypeProperties(type, properties);
        type.setCreationDate(Instant.now());
        thingTypeStore.put(key, type);
        return type;
    }

    public IotThingType describeThingType(String thingTypeName, String region) {
        return thingTypeStore.get(thingTypeKey(region, thingTypeName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Thing type not found: " + thingTypeName, 404));
    }

    public Page<IotThingType> listThingTypes(String region, Integer maxResults, String nextToken) {
        return paginate(thingTypeStore.scan(key -> key.startsWith("thing-type:" + region + ":")).stream()
                .sorted(Comparator.comparing(IotThingType::getThingTypeName))
                .toList(), maxResults, nextToken);
    }

    public IotThingType updateThingType(String thingTypeName, JsonNode properties, String region) {
        IotThingType type = describeThingType(thingTypeName, region);
        updateThingTypeProperties(type, properties);
        thingTypeStore.put(thingTypeKey(region, thingTypeName), type);
        return type;
    }

    public void deprecateThingType(String thingTypeName, String region) {
        IotThingType type = describeThingType(thingTypeName, region);
        type.setDeprecated(true);
        type.setDeprecatedDate(Instant.now());
        thingTypeStore.put(thingTypeKey(region, thingTypeName), type);
    }

    public void deleteThingType(String thingTypeName, String region) {
        describeThingType(thingTypeName, region);
        boolean inUse = listThings(region).stream().anyMatch(thing -> thingTypeName.equals(thing.getThingTypeName()));
        if (inUse) {
            throw new AwsException("InvalidRequestException", "Cannot delete thing type with associated things", 400);
        }
        thingTypeStore.delete(thingTypeKey(region, thingTypeName));
    }

    public IotThingGroup createThingGroup(String thingGroupName, JsonNode properties, String region) {
        synchronized (thingGroupWriteLock) {
            String key = thingGroupKey(region, thingGroupName);
            IotThingGroup existing = thingGroupStore.get(key).orElse(null);
            if (existing != null) {
                if (!existing.dynamic()
                        && Objects.equals(existing.getDescription(),
                                JsonNodes.asText(properties.path("thingGroupDescription"), null))
                        && existing.getAttributes().equals(parseAttributePayload(properties.path("attributePayload")))) {
                    return existing;
                }
                throw new AwsException("ResourceAlreadyExistsException", "Thing group already exists: " + thingGroupName, 409);
            }
            IotThingGroup group = new IotThingGroup();
            group.setThingGroupName(thingGroupName);
            group.setThingGroupArn(regionResolver.buildArn("iot", region, "thinggroup/" + thingGroupName));
            group.setThingGroupId(UUID.randomUUID().toString());
            group.setCreationDate(Instant.now());
            updateThingGroupProperties(group, properties);
            thingGroupStore.put(key, group);
            return group;
        }
    }

    public IotThingGroup describeThingGroup(String thingGroupName, String region) {
        return thingGroupStore.get(thingGroupKey(region, thingGroupName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Thing group not found: " + thingGroupName, 404));
    }

    public Page<IotThingGroup> listThingGroups(String region, Integer maxResults, String nextToken) {
        return paginate(thingGroupStore.scan(key -> key.startsWith("thing-group:" + region + ":")).stream()
                .sorted(Comparator.comparing(IotThingGroup::getThingGroupName))
                .toList(), maxResults, nextToken);
    }

    public IotThingGroup createDynamicThingGroup(String thingGroupName, JsonNode request, String region) {
        synchronized (thingGroupWriteLock) {
            if (!THING_NAME_PATTERN.matcher(thingGroupName).matches()) {
                throw new AwsException("InvalidRequestException", "Invalid thing group name: " + thingGroupName, 400);
            }
            JsonNode properties = request.path("thingGroupProperties");
            IotThingGroup group = new IotThingGroup();
            group.setThingGroupName(thingGroupName);
            group.setQueryString(JsonNodes.asText(request.path("queryString"), null));
            group.setIndexName(JsonNodes.asText(request.path("indexName"), IotFleetIndexingService.THINGS_INDEX));
            group.setQueryVersion(JsonNodes.asText(request.path("queryVersion"), IotFleetIndexingService.QUERY_VERSION));
            fleetIndexing.get().validateGroupQuery(group.getQueryString(), group.getIndexName(), group.getQueryVersion(),
                    region);
            updateThingGroupProperties(group, properties);
            String key = thingGroupKey(region, thingGroupName);
            IotThingGroup existing = thingGroupStore.get(key).orElse(null);
            if (existing != null) {
                if (Objects.equals(existing.getQueryString(), group.getQueryString())
                        && Objects.equals(existing.getIndexName(), group.getIndexName())
                        && Objects.equals(existing.getQueryVersion(), group.getQueryVersion())
                        && Objects.equals(existing.getDescription(), group.getDescription())
                        && existing.getAttributes().equals(group.getAttributes())) {
                    return existing;
                }
                throw new AwsException("ResourceAlreadyExistsException", "Thing group already exists: " + thingGroupName, 409);
            }
            group.setThingGroupArn(regionResolver.buildArn("iot", region, "thinggroup/" + thingGroupName));
            group.setThingGroupId(UUID.randomUUID().toString());
            group.setCreationDate(Instant.now());
            thingGroupStore.put(key, group);
            return group;
        }
    }

    /** Members of the request that are absent keep their value. */
    public IotThingGroup updateDynamicThingGroup(String thingGroupName, JsonNode request, Long expectedVersion,
                                                 String region) {
        synchronized (thingGroupWriteLock) {
            IotThingGroup group = describeThingGroup(thingGroupName, region);
            requireDynamic(group);
            requireVersion(group, expectedVersion);
            JsonNode properties = request.path("thingGroupProperties");
            if (!properties.isObject()) {
                throw new AwsException("InvalidRequestException", "thingGroupProperties is required", 400);
            }
            String queryString = JsonNodes.asText(request.path("queryString"), group.getQueryString());
            String indexName = JsonNodes.asText(request.path("indexName"), group.getIndexName());
            String queryVersion = JsonNodes.asText(request.path("queryVersion"), group.getQueryVersion());
            fleetIndexing.get().validateGroupQuery(queryString, indexName, queryVersion, region);
            group.setQueryString(queryString);
            group.setIndexName(indexName);
            group.setQueryVersion(queryVersion);
            if (properties.hasNonNull("thingGroupDescription")) {
                group.setDescription(JsonNodes.asText(properties.path("thingGroupDescription"), null));
            }
            JsonNode attributePayload = properties.path("attributePayload");
            if (attributePayload.isObject()) {
                group.setAttributes(updatedAttributes(group.getAttributes(), parseAttributePayload(attributePayload),
                        JsonNodes.asBoolean(attributePayload.path("merge"), false)));
            }
            group.setVersion(group.getVersion() + 1);
            thingGroupStore.put(thingGroupKey(region, thingGroupName), group);
            return group;
        }
    }

    /** Deleting a group that does not exist succeeds: the operation models no not-found error. */
    public void deleteDynamicThingGroup(String thingGroupName, Long expectedVersion, String region) {
        synchronized (thingGroupWriteLock) {
            thingGroupStore.get(thingGroupKey(region, thingGroupName)).ifPresent(group -> {
                requireDynamic(group);
                requireVersion(group, expectedVersion);
                thingGroupStore.delete(thingGroupKey(region, thingGroupName));
            });
        }
    }

    /** Runs a change with no thing group created, updated or deleted meanwhile. */
    void withThingGroupWritesHeld(Runnable change) {
        synchronized (thingGroupWriteLock) {
            change.run();
        }
    }

    boolean hasDynamicThingGroups(String region) {
        return listThingGroups(region, null, null).items().stream().anyMatch(IotThingGroup::dynamic);
    }

    private static void requireDynamic(IotThingGroup group) {
        if (!group.dynamic()) {
            throw new AwsException("InvalidRequestException",
                    group.getThingGroupName() + " is not a dynamic thing group", 400);
        }
    }

    private IotThingGroup requireStatic(String thingGroupName, String region) {
        IotThingGroup group = describeThingGroup(thingGroupName, region);
        if (group.dynamic()) {
            throw new AwsException("InvalidRequestException",
                    "Operation is not allowed on dynamic thing group " + thingGroupName, 400);
        }
        return group;
    }

    private static void requireVersion(IotThingGroup group, Long expectedVersion) {
        if (expectedVersion != null && group.getVersion() != expectedVersion) {
            throw new AwsException("VersionConflictException", "Thing group version does not match expectedVersion", 409);
        }
    }

    public IotThingGroup updateThingGroup(String thingGroupName, JsonNode properties, Long expectedVersion, String region) {
        synchronized (thingGroupWriteLock) {
            IotThingGroup group = requireStatic(thingGroupName, region);
            requireVersion(group, expectedVersion);
            updateThingGroupProperties(group, properties);
            group.setVersion(group.getVersion() + 1);
            thingGroupStore.put(thingGroupKey(region, thingGroupName), group);
            return group;
        }
    }

    public void deleteThingGroup(String thingGroupName, String region) {
        synchronized (thingGroupWriteLock) {
            requireStatic(thingGroupName, region);
            thingGroupStore.delete(thingGroupKey(region, thingGroupName));
            thingGroupMembershipStore.delete(thingGroupMembershipKey(region, thingGroupName));
        }
    }

    public void addThingToThingGroup(String thingGroupName, String thingName, String region) {
        requireStatic(thingGroupName, region);
        describeThing(thingName, region);
        Set<String> members = new HashSet<>(thingGroupMembershipStore.get(thingGroupMembershipKey(region, thingGroupName)).orElse(Set.of()));
        members.add(thingName);
        thingGroupMembershipStore.put(thingGroupMembershipKey(region, thingGroupName), members);
    }

    public void removeThingFromThingGroup(String thingGroupName, String thingName, String region) {
        requireStatic(thingGroupName, region);
        Set<String> members = new HashSet<>(thingGroupMembershipStore.get(thingGroupMembershipKey(region, thingGroupName)).orElse(Set.of()));
        members.remove(thingName);
        thingGroupMembershipStore.put(thingGroupMembershipKey(region, thingGroupName), members);
    }

    public Set<String> listThingsInThingGroup(String thingGroupName, String region) {
        IotThingGroup group = describeThingGroup(thingGroupName, region);
        if (group.dynamic()) {
            return dynamicMembers(group, region);
        }
        return new TreeSet<>(thingGroupMembershipStore.get(thingGroupMembershipKey(region, thingGroupName)).orElse(Set.of()));
    }

    public List<IotThingGroup> listThingGroupsForThing(String thingName, String region) {
        Thing thing = describeThing(thingName, region);
        String prefix = "thing-group-membership:" + region + ":";
        Stream<IotThingGroup> staticGroups = thingGroupMembershipStore.keys().stream()
                .filter(key -> key.startsWith(prefix) && thingGroupMembershipStore.get(key).orElse(Set.of()).contains(thingName))
                .map(key -> key.substring(prefix.length()))
                .map(groupName -> thingGroupStore.get(thingGroupKey(region, groupName)))
                .flatMap(Optional::stream);
        List<IotThingGroup> dynamic = listThingGroups(region, null, null).items().stream()
                .filter(IotThingGroup::dynamic)
                .toList();
        Stream<IotThingGroup> dynamicGroups = dynamic.isEmpty() ? Stream.empty()
                : fleetIndexing.get().groupsMatching(thing, dynamic, regionResolver.getAccountId(), region).stream();
        return Stream.concat(staticGroups, dynamicGroups)
                .sorted(Comparator.comparing(IotThingGroup::getThingGroupName))
                .toList();
    }

    /** A dynamic group's members are whatever its query matches now. */
    private Set<String> dynamicMembers(IotThingGroup group, String region) {
        return fleetIndexing.get().thingsMatching(group.getQueryString(), regionResolver.getAccountId(), region);
    }

    public IotJob createJob(String jobId, JsonNode request, String region) {
        startMqttIfEnabled();
        if (jobStore.get(jobKey(region, jobId)).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsException", "Job already exists: " + jobId, 409);
        }
        JsonNode targetsNode = request.path("targets");
        if (!targetsNode.isArray() || targetsNode.isEmpty()) {
            throw new AwsException("InvalidRequestException", "targets is required", 400);
        }

        Instant now = Instant.now();
        IotJob job = new IotJob();
        job.setJobId(jobId);
        job.setJobArn(regionResolver.buildArn("iot", region, "job/" + jobId));
        job.setDocument(JsonNodes.asText(request.path("document"), null));
        job.setDocumentSource(JsonNodes.asText(request.path("documentSource"), null));
        job.setDescription(JsonNodes.asText(request.path("description"), null));
        job.setJobTemplateArn(JsonNodes.asText(request.path("jobTemplateArn"), null));
        job.setTargetSelection(JsonNodes.asText(request.path("targetSelection"), "SNAPSHOT"));
        job.setCreatedAt(now);
        job.setLastUpdatedAt(now);

        List<String> targets = new ArrayList<>();
        Set<String> thingNames = new TreeSet<>();
        targetsNode.forEach(target -> {
            String value = JsonNodes.asText(target);
            if (value != null && !value.isBlank()) {
                targets.add(value);
                thingNames.addAll(thingNamesForJobTarget(value, region));
            }
        });
        if (thingNames.isEmpty()) {
            throw new AwsException("ResourceNotFoundException", "No job targets found", 404);
        }
        job.setTargets(targets);
        jobStore.put(jobKey(region, jobId), job);

        for (String thingName : thingNames) {
            Thing thing = describeThing(thingName, region);
            IotJobExecution execution = new IotJobExecution();
            execution.setJobId(jobId);
            execution.setThingName(thingName);
            execution.setThingArn(thing.getThingArn());
            execution.setStatus("QUEUED");
            execution.setQueuedAt(now);
            execution.setLastUpdatedAt(now);
            jobExecutionStore.put(jobExecutionKey(region, thingName, jobId), execution);
        }
        return job;
    }

    public IotJob describeJob(String jobId, String region) {
        return jobStore.get(jobKey(region, jobId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Job not found: " + jobId, 404));
    }

    public Page<IotJob> listJobs(String region, Integer maxResults, String nextToken) {
        List<IotJob> jobs = jobStore.scan(key -> key.startsWith("job:" + region + ":")).stream()
                .sorted(Comparator.comparing(IotJob::getJobId))
                .toList();
        return paginate(jobs, maxResults, nextToken);
    }

    public Page<IotJobExecution> listJobExecutionsForThing(String thingName, String region, Integer maxResults, String nextToken) {
        describeThing(thingName, region);
        List<IotJobExecution> executions = jobExecutionStore.scan(key -> key.startsWith("job-execution:" + region + ":" + thingName + ":")).stream()
                .sorted(Comparator.comparing(IotJobExecution::getJobId))
                .toList();
        return paginate(executions, maxResults, nextToken);
    }

    public IotJobExecution describeJobExecution(String thingName, String jobId, String region) {
        describeThing(thingName, region);
        describeJob(jobId, region);
        return jobExecutionStore.get(jobExecutionKey(region, thingName, jobId))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Job execution not found: " + jobId, 404));
    }

    public IotJobExecution startNextPendingJobExecution(String thingName, Map<String, String> statusDetails, String region) {
        IotJobExecution execution = listJobExecutionsForThing(thingName, region, null, null).items().stream()
                .filter(item -> "QUEUED".equals(item.getStatus()) || "IN_PROGRESS".equals(item.getStatus()))
                .findFirst()
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "No pending job executions for thing: " + thingName, 404));
        if ("QUEUED".equals(execution.getStatus())) {
            execution.setStatus("IN_PROGRESS");
            execution.setStartedAt(Instant.now());
            execution.setVersionNumber(execution.getVersionNumber() + 1);
        }
        if (statusDetails != null && !statusDetails.isEmpty()) {
            execution.setStatusDetails(statusDetails);
        }
        execution.setLastUpdatedAt(Instant.now());
        jobExecutionStore.put(jobExecutionKey(region, thingName, execution.getJobId()), execution);
        return execution;
    }

    public IotJobExecution updateJobExecution(String thingName, String jobId, String status, Map<String, String> statusDetails,
                                             Long expectedVersion, String region) {
        IotJobExecution execution = describeJobExecution(thingName, jobId, region);
        validateJobExecutionStatus(status);
        if (expectedVersion != null && execution.getVersionNumber() != expectedVersion) {
            throw new AwsException("VersionConflictException", "Job execution version does not match expectedVersion", 409);
        }
        if (Set.of("SUCCEEDED", "FAILED", "TIMED_OUT", "REJECTED", "REMOVED", "CANCELED").contains(execution.getStatus())) {
            throw new AwsException("InvalidStateTransitionException", "Job execution is already terminal", 409);
        }
        execution.setStatus(status);
        if ("IN_PROGRESS".equals(status) && execution.getStartedAt() == null) {
            execution.setStartedAt(Instant.now());
        }
        if (statusDetails != null) {
            execution.setStatusDetails(statusDetails);
        }
        execution.setVersionNumber(execution.getVersionNumber() + 1);
        execution.setLastUpdatedAt(Instant.now());
        jobExecutionStore.put(jobExecutionKey(region, thingName, jobId), execution);
        return execution;
    }

    public IotTopicRule createTopicRule(String ruleName, JsonNode payload, String region) {
        return createTopicRule(ruleName, payload, Map.of(), region);
    }

    /** A rule created with the tags its request gives it, no more than IoT keeps on a resource. */
    public IotTopicRule createTopicRule(String ruleName, JsonNode payload, Map<String, String> tags, String region) {
        if (tags.size() > MAX_TAGS_PER_RESOURCE) {
            throw new AwsException("InvalidRequestException",
                    "A resource can have at most " + MAX_TAGS_PER_RESOURCE + " tags, not " + tags.size() + ".", 400);
        }
        if (topicRuleStore.get(topicRuleKey(region, ruleName)).isPresent()) {
            throw new AwsException("ResourceAlreadyExistsException", "Topic rule already exists: " + ruleName, 409);
        }
        return buildAndStoreTopicRule(ruleName, payload, tags, region, Instant.now());
    }

    public IotTopicRule replaceTopicRule(String ruleName, JsonNode payload, String region) {
        IotTopicRule existing = getTopicRule(ruleName, region);
        return buildAndStoreTopicRule(ruleName, payload, existing.getTags(), region, existing.getCreatedAt());
    }

    private IotTopicRule buildAndStoreTopicRule(String ruleName, JsonNode payload, Map<String, String> tags,
                                                String region, Instant createdAt) {
        IotTopicRule rule = new IotTopicRule();
        rule.setRuleName(ruleName);
        rule.setTags(tags);
        rule.setRuleArn(regionResolver.buildArn("iot", region, "rule/" + ruleName));
        rule.setSql(JsonNodes.asText(payload.path("sql")));
        rule.setDescription(JsonNodes.asText(payload.path("description"), null));
        rule.setRuleDisabled(JsonNodes.asBoolean(payload.path("ruleDisabled"), false));
        JsonNode actions = payload.path("actions");
        actions.forEach(IotService::validateAction);
        rule.setActionsJson(actions.isArray() ? actions.toString() : "[]");
        rule.setAwsIotSqlVersion(JsonNodes.asText(payload.path("awsIotSqlVersion"), null));
        JsonNode errorAction = payload.path("errorAction");
        validateAction(errorAction);
        rule.setErrorActionJson(errorAction.isObject() ? errorAction.toString() : null);
        rule.setCreatedAt(createdAt == null ? Instant.now() : createdAt);
        rule.setCompiledSql(compileSql(ruleName, rule.getSql(), config.services().iot().ruleSqlStrict()));
        topicRuleStore.put(topicRuleKey(region, ruleName), rule);
        return rule;
    }

    /** The API model restricts the firehose {@code separator} to a newline, tab, Windows newline or comma. */
    private static void validateAction(JsonNode action) {
        JsonNode separator = action.path("firehose").path("separator");
        if (separator.isMissingNode() || separator.isNull()) {
            return;
        }
        if (!FIREHOSE_SEPARATOR.matcher(JsonNodes.asText(separator)).matches()) {
            throw new AwsException("InvalidRequestException",
                    "Invalid firehose separator. Valid values are: '\\n' (newline), '\\t' (tab), '\\r\\n' (Windows newline), ',' (comma)", 400);
        }
    }

    /**
     * Parses a rule's SQL. A statement outside the subset Floci evaluates is not rejected by
     * default: it is stored as it was sent and keeps the behaviour it had before this parser
     * existed, firing on every publish matching its topic filter with the whole payload.
     * Setting {@code floci.services.iot.rule-sql-strict} rejects it the way AWS does.
     */
    private RuleSql.Compilation compileSql(String ruleName, String sql, boolean strict) {
        try {
            return RuleSql.Compilation.of(RuleSqlParser.parse(sql));
        } catch (RuleSqlParseException e) {
            if (strict) {
                throw new AwsException("SqlParseException",
                        "Invalid topic rule SQL for " + ruleName + ": " + e.getMessage(), 400);
            }
            LOG.warnv("Topic rule {0} is not evaluated: its SQL is outside the subset Floci understands ({1}). "
                    + "It keeps firing on every matching topic with the whole payload.", ruleName, e.getMessage());
            return RuleSql.Compilation.PASSTHROUGH;
        }
    }

    public IotTopicRule getTopicRule(String ruleName, String region) {
        return topicRuleStore.get(topicRuleKey(region, ruleName))
                .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Topic rule not found: " + ruleName, 404));
    }

    public List<IotTopicRule> listTopicRules(String region) {
        String prefix = "topic-rule:" + region + ":";
        return topicRuleStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(IotTopicRule::getRuleName))
                .toList();
    }

    public void deleteTopicRule(String ruleName, String region) {
        getTopicRule(ruleName, region);
        topicRuleStore.delete(topicRuleKey(region, ruleName));
    }

    public void setTopicRuleEnabled(String ruleName, boolean enabled, String region) {
        IotTopicRule rule = getTopicRule(ruleName, region);
        rule.setRuleDisabled(!enabled);
        topicRuleStore.put(topicRuleKey(region, ruleName), rule);
    }

    void handlePublish(String topic, byte[] payload, boolean evaluateRules, String region, String clientId,
                       Executor ruleRunner) {
        byte[] eventPayload = payload == null ? new byte[0] : payload;
        publishEventRecorder.record(topic, eventPayload);
        if (!evaluateRules) {
            return;
        }
        ruleRunner.execute(() -> {
            for (IotTopicRule rule : rulesForPublish(region)) {
                if (!rule.isRuleDisabled()) {
                    matchAndProject(rule, topic, clientId, eventPayload)
                            .ifPresent(document -> executeTopicRule(rule, topic, eventPayload, document));
                }
            }
        });
    }

    /**
     * Returns the document the rule's actions should receive, or empty when the rule does not
     * fire for this message. Rules whose SQL could not be parsed take the pre-parser path: the
     * topic filter is read straight out of the SQL and the payload is forwarded untouched.
     */
    private Optional<byte[]> matchAndProject(IotTopicRule rule, String topic, String clientId, byte[] payload) {
        RuleSql query = ruleQuery(rule);
        if (query == null) {
            return topicMatches(extractTopicPattern(rule.getSql()), topic) ? Optional.of(payload) : Optional.empty();
        }
        if (!topicMatches(query.topicFilter(), topic)) {
            return Optional.empty();
        }
        RuleSqlContext context = new RuleSqlContext(topic, clientId,
                AwsArnUtils.accountOrDefault(rule.getRuleArn(), config.defaultAccountId()));
        return ruleSqlEvaluator.evaluate(rule.getRuleName(), query, context, payload);
    }

    /**
     * The rule's parsed statement, or null when its SQL is outside the subset. A rule restored
     * from storage is parsed here on its first publish; one written through the API already
     * carries its parse.
     */
    private RuleSql ruleQuery(IotTopicRule rule) {
        RuleSql.Compilation compiled = rule.getCompiledSql();
        if (compiled == null) {
            compiled = compileSql(rule.getRuleName(), rule.getSql(), false);
            rule.setCompiledSql(compiled);
        }
        return compiled.query();
    }

    private List<IotTopicRule> rulesForPublish(String region) {
        if (region != null) {
            return listTopicRules(region);
        }
        // MQTT and unsigned data-plane publishes carry no region, so every region's rules apply.
        return topicRuleStore.scan(key -> true).stream()
                .sorted(Comparator.comparing(IotTopicRule::getRuleName))
                .toList();
    }

    /**
     * Answers a device shadow request published on an MQTT reserved topic by a session of
     * {@code accountId} in {@code region}, which own the shadow. Every response goes through
     * {@link #publishShadowEvent}, and a failure after the request parsed keeps its clientToken.
     */
    void handleReservedMqttPublish(String topic, byte[] payload, String accountId, String region,
                                   Executor ruleRunner) {
        ReservedShadowTopic shadowTopic = parseReservedShadowTopic(topic);
        if (shadowTopic == null) {
            return;
        }
        JsonNode request;
        try {
            request = objectMapper.readTree(payload == null || payload.length == 0 ? "{}".getBytes(StandardCharsets.UTF_8) : payload);
        } catch (JacksonException e) {
            LOG.debugv("IoT shadow request on {0} is not JSON: {1}", topic, e.getMessage());
            publishShadowRejected(shadowTopic, 400, "Invalid JSON", null, accountId, region, ruleRunner);
            return;
        }
        String clientToken = JsonNodes.asText(request.path("clientToken"), null);
        try {
            switch (shadowTopic.operation()) {
                case "update" -> updateThingShadow(shadowTopic.thingName(), shadowTopic.shadowName(), request, accountId,
                        region, ruleRunner);
                case "get" -> publishShadowEvent(shadowTopic.acceptedTopic(),
                        withClientToken(getThingShadow(shadowTopic.thingName(), shadowTopic.shadowName(), accountId, region),
                                clientToken),
                        accountId, region, ruleRunner);
                case "delete" -> deleteThingShadow(shadowTopic.thingName(), shadowTopic.shadowName(), clientToken,
                        accountId, region, ruleRunner);
                default -> publishShadowRejected(shadowTopic, 400,
                        "Unsupported shadow operation: " + shadowTopic.operation(), clientToken, accountId, region,
                        ruleRunner);
            }
        } catch (AwsException e) {
            publishShadowRejected(shadowTopic, e.getHttpStatus(), e.getMessage(), clientToken, accountId, region,
                    ruleRunner);
        } catch (RuntimeException e) {
            LOG.warnv(e, "IoT shadow request on {0} failed", topic);
            publishShadowRejected(shadowTopic, 400, Objects.requireNonNullElse(e.getMessage(), e.getClass().getSimpleName()),
                    clientToken, accountId, region, ruleRunner);
        }
    }

    private void publishShadowRejected(ReservedShadowTopic topic, int code, String message, String clientToken,
                                       String accountId, String region, Executor ruleRunner) {
        ObjectNode rejected = objectMapper.createObjectNode();
        rejected.put("code", code);
        rejected.put("message", message);
        withClientToken(rejected, clientToken);
        publishShadowEvent(topic.rejectedTopic(), rejected, accountId, region, ruleRunner);
    }

    private void validateThingName(String thingName) {
        if (thingName == null || !THING_NAME_PATTERN.matcher(thingName).matches()) {
            throw new AwsException("InvalidRequestException", "Invalid thing name: " + thingName, 400);
        }
    }

    private static void validateThingTypeName(String thingTypeName) {
        List<String> violations = new ArrayList<>();
        String length = SmithyValidationErrors.lengthOutOfRange("thingTypeName", thingTypeName, 1, 128);
        if (length != null) {
            violations.add(length);
        }
        if (!THING_TYPE_NAME_PATTERN.matcher(thingTypeName).matches()) {
            violations.add(SmithyValidationErrors.pattern("thingTypeName", thingTypeName,
                    THING_TYPE_NAME_PATTERN.pattern()));
        }
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception("InvalidRequestException", violations);
        }
    }

    private static void requireThingVersion(Thing thing, Long expectedVersion) {
        if (expectedVersion != null && thing.getVersion() != expectedVersion) {
            throw new AwsException("VersionConflictException",
                    "The version for thing " + thing.getThingName() + " does not match the expected version.", 409);
        }
    }

    private void validateMqttClientId(String clientId) {
        if (clientId == null || clientId.isBlank() || clientId.length() > 128 || clientId.startsWith("$")) {
            throw new AwsException("InvalidRequestException", "Invalid MQTT clientId: " + clientId, 400);
        }
    }

    private String thingKey(String region, String thingName) {
        return "thing:" + region + ":" + thingName;
    }

    private <T> Page<T> paginate(List<T> items, Integer maxResults, String nextToken) {
        int start = parseNextToken(nextToken);
        if (start > items.size()) {
            start = items.size();
        }
        int limit = maxResults == null ? items.size() - start : Math.max(0, maxResults);
        int end = Math.min(items.size(), start + limit);
        String followingToken = end < items.size() ? Integer.toString(end) : null;
        return new Page<>(items.subList(start, end), followingToken);
    }

    private int parseNextToken(String nextToken) {
        if (nextToken == null || nextToken.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(nextToken));
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidRequestException", "Invalid nextToken", 400);
        }
    }

    private void startMqttIfEnabled() {
        mqttBrokerService.startIfEnabled();
    }

    private String certificateKey(String region, String certificateId) { return "cert:" + region + ":" + certificateId; }
    private String policyKey(String region, String policyName) { return "policy:" + region + ":" + policyName; }
    private String policyAttachmentKey(String region, String policyName) { return "policy-attachment:" + region + ":" + policyName; }
    private String thingPrincipalKey(String region, String thingName) { return "thing-principal:" + region + ":" + thingName; }
    /**
     * The shadow at {@code key} in {@code accountId}. A shadow saved before stores kept accounts apart sits under
     * its bare key and belongs to the default account only, so only the default account finds it, and moves it
     * under its own key on that first read; any other account finds nothing there.
     */
    private Optional<IotShadow> shadowIn(String accountId, String key) {
        if (accountId != null && shadowStore instanceof AccountAwareStorageBackend<IotShadow> aware) {
            return aware.getForAccountMigratingLegacy(accountId, key,
                    legacy -> aware.getLegacyForAccount(accountId, key).isPresent());
        }
        return shadowStore.get(key);
    }

    private String shadowKey(String region, String thingName, String shadowName) {
        if (shadowName == null || shadowName.isEmpty()) {
            return "shadow:" + region + ":" + thingName + ":";
        }
        if (!SHADOW_NAME_PATTERN.matcher(shadowName).matches()) {
            throw new AwsException("InvalidRequestException", "Bad Request", 400);
        }
        if (shadowName.contains("$") && !"$package".equals(shadowName)) {
            throw new AwsException("InvalidRequestException", "Invalid shadow name : " + shadowName, 400);
        }
        return "shadow:" + region + ":" + thingName + ":" + shadowName;
    }
    private String topicRuleKey(String region, String ruleName) { return "topic-rule:" + region + ":" + ruleName; }
    private String retainedMessageKey(String topic) { return "retained:" + topic; }
    private String jobKey(String region, String jobId) { return "job:" + region + ":" + jobId; }
    private String jobExecutionKey(String region, String thingName, String jobId) { return "job-execution:" + region + ":" + thingName + ":" + jobId; }
    private String thingTypeKey(String region, String thingTypeName) { return "thing-type:" + region + ":" + thingTypeName; }
    private String thingGroupKey(String region, String thingGroupName) { return "thing-group:" + region + ":" + thingGroupName; }
    private String thingGroupMembershipKey(String region, String thingGroupName) { return "thing-group-membership:" + region + ":" + thingGroupName; }

    private JsonNode readJson(String json) {
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new AwsException("InvalidRequestException", e.getMessage(), 400);
        }
    }

    /**
     * Runs the actions of a matching rule on the document its SQL produced. One failing action never
     * fails the publish or the actions after it, as on AWS: the failure is logged, and once every
     * action ran the rule's error action, if it has one, receives the failure document listing every
     * action that failed, with the original payload as published.
     */
    private void executeTopicRule(IotTopicRule rule, String topic, byte[] originalPayload, byte[] document) {
        String ruleRegion = regionResolver.regionOf(rule.getRuleArn());
        List<ObjectNode> failures = new ArrayList<>();
        for (JsonNode action : storedJson(rule.getRuleName(), rule.getActionsJson())) {
            String type = actionType(action);
            if (type == null) {
                LOG.warnv("Topic rule {0} has an action without a type, skipping it: {1}", rule.getRuleName(), action);
                continue;
            }
            JsonNode config = action.get(type);
            try {
                runAction(rule, type, config, document, ruleRegion);
            } catch (RuntimeException e) {
                LOG.warnv(e, "Action {0} of topic rule {1} failed", type, rule.getRuleName());
                failures.add(failure(type, config, e));
            }
        }
        if (failures.isEmpty() || rule.getErrorActionJson() == null) {
            return;
        }
        JsonNode errorAction = storedJson(rule.getRuleName(), rule.getErrorActionJson());
        String type = actionType(errorAction);
        if (type == null) {
            LOG.warnv("Topic rule {0} has an error action without a type, skipping it", rule.getRuleName());
            return;
        }
        try {
            runAction(rule, type, errorAction.get(type), failureDocument(rule, topic, originalPayload, failures), ruleRegion);
        } catch (RuntimeException e) {
            LOG.warnv(e, "Error action {0} of topic rule {1} failed", type, rule.getRuleName());
        }
    }

    private JsonNode storedJson(String ruleName, String json) {
        try {
            return objectMapper.readTree(json);
        } catch (JacksonException e) {
            LOG.warnv(e, "Stored actions of topic rule {0} are not JSON and were skipped", ruleName);
            return objectMapper.createArrayNode();
        }
    }

    /** The one member an action object carries, naming its kind, or null when it carries none. */
    private static String actionType(JsonNode action) {
        if (action == null || !action.isObject()) {
            return null;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = action.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> field = fields.next();
            if (field.getValue().isObject()) {
                return field.getKey();
            }
        }
        return null;
    }

    private void runAction(IotTopicRule rule, String type, JsonNode action, byte[] payload, String region) {
        switch (type) {
            case "republish" -> {
                String targetTopic = JsonNodes.asText(action.path("topic"), null);
                if (targetTopic != null && !targetTopic.isBlank()) {
                    handlePublish(targetTopic, payload, false, region, null, Runnable::run);
                    mqttBrokerService.publish(targetTopic, payload);
                }
            }
            case "sqs" -> {
                String queueUrl = JsonNodes.asText(action.path("queueUrl"), null);
                if (queueUrl != null && !queueUrl.isBlank()) {
                    String body = JsonNodes.asBoolean(action.path("useBase64"), false)
                            ? Base64.getEncoder().encodeToString(payload)
                            : new String(payload, StandardCharsets.UTF_8);
                    sqsService.sendMessage(queueUrl, body, null, region);
                }
            }
            case "sns" -> {
                String targetArn = JsonNodes.asText(action.path("targetArn"), null);
                if (targetArn != null && !targetArn.isBlank()) {
                    snsService.publish(targetArn, null, new String(payload, StandardCharsets.UTF_8), null, region);
                }
            }
            case "s3" -> {
                String bucketName = JsonNodes.asText(action.path("bucketName"), null);
                String key = JsonNodes.asText(action.path("key"), null);
                if (bucketName != null && !bucketName.isBlank() && key != null && !key.isBlank()) {
                    s3Service.putObject(bucketName, key, payload, "application/octet-stream", Map.of());
                }
            }
            case "kinesis" -> {
                String streamName = JsonNodes.asText(action.path("streamName"), null);
                String partitionKey = JsonNodes.asText(action.path("partitionKey"), "floci-iot");
                if (streamName != null && !streamName.isBlank()) {
                    kinesisService.putRecord(streamName, payload, partitionKey, region);
                }
            }
            case "dynamoDBv2" -> {
                String tableName = JsonNodes.asText(action.path("putItem").path("tableName"), null);
                if (tableName != null && !tableName.isBlank()) {
                    // An MQTT publish evaluates rules with no request account, so the write names the rule's owner explicitly.
                    Scope scope = new Scope(
                            AwsArnUtils.accountOrDefault(rule.getRuleArn(), config.defaultAccountId()), region);
                    dynamoDb.items().putItem(scope, tableName, toDynamoDbItem(payload), null, null, null);
                }
            }
            case "lambda" -> {
                String functionArn = JsonNodes.asText(action.path("functionArn"), null);
                if (functionArn != null && !functionArn.isBlank()) {
                    lambdaService.invoke(region, functionArn, payload, InvocationType.Event);
                }
            }
            case "firehose" -> {
                String deliveryStreamName = JsonNodes.asText(action.path("deliveryStreamName"), null);
                if (deliveryStreamName != null && !deliveryStreamName.isBlank()) {
                    deliverToFirehose(deliveryStreamName, action, payload);
                }
            }
            case "cloudwatchLogs" -> {
                String logGroupName = JsonNodes.asText(action.path("logGroupName"), null);
                if (logGroupName != null && !logGroupName.isBlank()) {
                    putLogEvents(logGroupName, rule.getRuleName(), action, payload, region);
                }
            }
            default -> LOG.debugv("Topic rule action {0} is not supported and was skipped", type);
        }
    }

    /** One entry of the failure document: the action kind and target as AWS names them. */
    private ObjectNode failure(String type, JsonNode action, RuntimeException e) {
        ObjectNode failure = objectMapper.createObjectNode();
        failure.put("failedAction", Character.toUpperCase(type.charAt(0)) + type.substring(1) + "Action");
        failure.put("failedResource", targetOf(type, action));
        failure.put("errorMessage", e.getMessage() == null ? e.toString() : e.getMessage());
        return failure;
    }

    private static String targetOf(String type, JsonNode action) {
        return switch (type) {
            case "republish" -> JsonNodes.asText(action.path("topic"), "");
            case "sqs" -> JsonNodes.asText(action.path("queueUrl"), "");
            case "sns" -> JsonNodes.asText(action.path("targetArn"), "");
            case "s3" -> JsonNodes.asText(action.path("bucketName"), "");
            case "kinesis" -> JsonNodes.asText(action.path("streamName"), "");
            case "dynamoDBv2" -> JsonNodes.asText(action.path("putItem").path("tableName"), "");
            case "lambda" -> JsonNodes.asText(action.path("functionArn"), "");
            case "firehose" -> JsonNodes.asText(action.path("deliveryStreamName"), "");
            case "cloudwatchLogs" -> JsonNodes.asText(action.path("logGroupName"), "");
            default -> "";
        };
    }

    private byte[] failureDocument(IotTopicRule rule, String topic, byte[] payload, List<ObjectNode> failures) {
        ObjectNode document = objectMapper.createObjectNode();
        document.put("ruleName", rule.getRuleName());
        document.put("topic", topic);
        document.put("base64OriginalPayload", Base64.getEncoder().encodeToString(payload));
        ArrayNode list = document.putArray("failures");
        failures.forEach(list::add);
        return document.toString().getBytes(StandardCharsets.UTF_8);
    }

    /**
     * The firehose action appends {@code separator} to every record. With {@code batchMode} a JSON
     * array payload becomes one record per element, as the rule's SQL result would on AWS; any other
     * payload is one record either way.
     */
    private void deliverToFirehose(String deliveryStreamName, JsonNode action, byte[] payload) {
        byte[] separator = JsonNodes.asText(action.path("separator"), "").getBytes(StandardCharsets.UTF_8);
        JsonNode batch = JsonNodes.asBoolean(action.path("batchMode"), false) ? jsonArrayOrNull(payload) : null;
        if (batch == null) {
            firehoseService.putRecord(deliveryStreamName, new Record(withSeparator(payload, separator)));
            return;
        }
        List<Record> records = new ArrayList<>();
        for (JsonNode element : batch) {
            records.add(new Record(withSeparator(element.toString().getBytes(StandardCharsets.UTF_8), separator)));
        }
        if (!records.isEmpty()) {
            firehoseService.putRecordBatch(deliveryStreamName, records);
        }
    }

    /**
     * The cloudwatchLogs action writes the payload as one log event to a stream named after the
     * rule, creating the stream in the given group on first use. The group itself must exist, as
     * on AWS. With {@code batchMode} a JSON array payload becomes one event per element, each
     * element carrying its own {@code timestamp} and {@code message} as the AWS message format
     * for batched device logs requires.
     */
    private void putLogEvents(String logGroupName, String logStreamName, JsonNode action, byte[] payload, String region) {
        JsonNode batch = JsonNodes.asBoolean(action.path("batchMode"), false) ? jsonArrayOrNull(payload) : null;
        long now = Instant.now().toEpochMilli();
        List<Map<String, Object>> events = new ArrayList<>();
        if (batch == null) {
            events.add(Map.of("timestamp", now, "message", new String(payload, StandardCharsets.UTF_8)));
        } else {
            batch.forEach(element -> events.add(batchedLogEvent(element, now)));
        }
        if (events.isEmpty()) {
            return;
        }
        try {
            cloudWatchLogsService.createLogStream(logGroupName, logStreamName, region);
        } catch (AwsException e) {
            if (!"ResourceAlreadyExistsException".equals(e.getErrorCode())) {
                throw e;
            }
            LOG.debugv("Log stream {0}/{1} already exists", logGroupName, logStreamName);
        }
        cloudWatchLogsService.putLogEvents(logGroupName, logStreamName, events, region);
    }

    /**
     * One batched element is {@code {"timestamp": <epoch milliseconds>, "message": "<text>"}}. An
     * element without a numeric timestamp is stamped with the publish time and one without a
     * message is logged as its own JSON text, so a batch that ignores the format still reaches
     * the log group instead of failing the action.
     */
    private static Map<String, Object> batchedLogEvent(JsonNode element, long now) {
        JsonNode timestamp = element.path("timestamp");
        JsonNode message = element.path("message");
        String text = message.isMissingNode() ? element.toString()
                : message.isValueNode() ? JsonNodes.asText(message) : message.toString();
        return Map.of("timestamp", timestamp.isNumber() ? JsonNodes.asLong(timestamp, 0L) : now, "message", text);
    }

    private JsonNode jsonArrayOrNull(byte[] payload) {
        try {
            JsonNode node = objectMapper.readTree(payload);
            return node != null && node.isArray() ? node : null;
        } catch (JacksonException e) {
            LOG.debugv("Payload is not JSON and is delivered as one record: {0}", e.getMessage());
            return null;
        }
    }

    private static byte[] withSeparator(byte[] data, byte[] separator) {
        if (separator.length == 0) {
            return data;
        }
        byte[] record = Arrays.copyOf(data, data.length + separator.length);
        System.arraycopy(separator, 0, record, data.length, separator.length);
        return record;
    }

    private ObjectNode toDynamoDbItem(byte[] payload) {
        try {
            JsonNode document = objectMapper.readTree(payload);
            if (!document.isObject()) {
                throw new AwsException("InvalidRequestException", "dynamoDBv2 action payload must be a JSON object", 400);
            }
            ObjectNode item = objectMapper.createObjectNode();
            document.properties().iterator().forEachRemaining(entry -> item.set(entry.getKey(), toDynamoDbAttribute(entry.getValue())));
            return item;
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw new AwsException("InvalidRequestException", "dynamoDBv2 action payload must be valid JSON: " + e.getMessage(), 400);
        }
    }

    /** A JSON value as a DynamoDB attribute value; objects and arrays become maps and lists, as on AWS. */
    private ObjectNode toDynamoDbAttribute(JsonNode value) {
        ObjectNode attribute = objectMapper.createObjectNode();
        if (value == null || value.isNull()) {
            attribute.put("NULL", true);
        } else if (value.isBoolean()) {
            attribute.put("BOOL", JsonNodes.asBoolean(value, false));
        } else if (value.isNumber()) {
            attribute.put("N", JsonNodes.asText(value));
        } else if (value.isObject()) {
            ObjectNode map = attribute.putObject("M");
            value.properties().iterator().forEachRemaining(entry -> map.set(entry.getKey(), toDynamoDbAttribute(entry.getValue())));
        } else if (value.isArray()) {
            ArrayNode list = attribute.putArray("L");
            value.forEach(element -> list.add(toDynamoDbAttribute(element)));
        } else {
            attribute.put("S", JsonNodes.asText(value));
        }
        return attribute;
    }

    private String extractTopicPattern(String sql) {
        if (sql == null) {
            return null;
        }
        int from = sql.toUpperCase().indexOf(" FROM ");
        if (from < 0) {
            return null;
        }
        String tail = sql.substring(from + " FROM ".length()).trim();
        if (tail.length() >= 2 && (tail.charAt(0) == '\'' || tail.charAt(0) == '"')) {
            char quote = tail.charAt(0);
            int end = tail.indexOf(quote, 1);
            if (end > 1) {
                return tail.substring(1, end);
            }
        }
        return null;
    }

    private boolean topicMatches(String filter, String topic) {
        if (filter == null || topic == null) {
            return false;
        }
        String[] filterParts = filter.split("/", -1);
        // Measured on AWS IoT: a wildcard first level matches the $aws/things shadow topics but not the lifecycle topics.
        if (topic.startsWith(IotMqttBrokerService.PRESENCE_TOPIC_PREFIX)
                && ("#".equals(filterParts[0]) || "+".equals(filterParts[0]))) {
            return false;
        }
        String[] topicParts = topic.split("/", -1);
        int i = 0;
        for (; i < filterParts.length; i++) {
            String filterPart = filterParts[i];
            if ("#".equals(filterPart)) {
                return i == filterParts.length - 1;
            }
            if (i >= topicParts.length) {
                return false;
            }
            if (!"+".equals(filterPart) && !filterPart.equals(topicParts[i])) {
                return false;
            }
        }
        return i == topicParts.length;
    }

    private ObjectNode withClientToken(JsonNode document, String clientToken) {
        ObjectNode node = document instanceof ObjectNode objectNode ? objectNode : objectMapper.createObjectNode();
        if (clientToken != null && !clientToken.isEmpty()) {
            node.put("clientToken", clientToken);
        }
        return node;
    }

    private ReservedShadowTopic parseReservedShadowTopic(String topic) {
        if (!topic.startsWith("$aws/things/")) {
            return null;
        }
        String[] parts = topic.split("/");
        if (parts.length == 5 && "things".equals(parts[1]) && "shadow".equals(parts[3])) {
            return new ReservedShadowTopic(parts[2], null, parts[4]);
        }
        if (parts.length == 7 && "things".equals(parts[1]) && "shadow".equals(parts[3]) && "name".equals(parts[4])
                && SHADOW_NAME_PATTERN.matcher(parts[5]).matches()) {
            return new ReservedShadowTopic(parts[2], parts[5], parts[6]);
        }
        return null;
    }

    /**
     * Applies one section of an update to the state and its metadata alike. A null section removes the
     * whole section, an object merges through {@link #mergeShadowObject}, and a section left empty is
     * removed, since AWS never keeps an empty {@code desired} or {@code reported}.
     */
    private void mergeShadowSection(ObjectNode state, ObjectNode metadata, String section, JsonNode patch, long timestamp) {
        if (patch.isMissingNode()) {
            return;
        }
        if (patch.isNull()) {
            state.remove(section);
            metadata.remove(section);
            return;
        }
        if (!patch.isObject()) {
            return;
        }
        ObjectNode stateSection = state.withObject("/" + section);
        ObjectNode metadataSection = metadata.withObject("/" + section);
        mergeShadowObject(stateSection, metadataSection, patch, timestamp);
        if (stateSection.isEmpty()) {
            state.remove(section);
            metadata.remove(section);
        }
    }

    /**
     * Merges an update object into a stored object and its metadata key by key, as AWS does. A null
     * removes the key and its metadata. An object onto a stored object merges into it at any depth, and
     * one emptied that way stays as {@code {}}. An object onto a missing key adds its non-null values, so
     * one holding only nulls adds nothing while {@code {}} adds {@code {}}. Anything else, an object onto a
     * scalar or an array included, replaces the stored value as sent, null leaves and all, and stamps
     * each of its leaves.
     */
    private void mergeShadowObject(ObjectNode state, ObjectNode metadata, JsonNode patch, long timestamp) {
        patch.properties().iterator().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            JsonNode stored = state.get(key);
            if (value.isNull()) {
                state.remove(key);
                metadata.remove(key);
            } else if (value.isObject() && (stored == null || stored.isObject())) {
                ObjectNode storedObject = stored instanceof ObjectNode existing ? existing : objectMapper.createObjectNode();
                ObjectNode storedMetadata = metadata.get(key) instanceof ObjectNode existingMetadata
                        ? existingMetadata : objectMapper.createObjectNode();
                mergeShadowObject(storedObject, storedMetadata, value, timestamp);
                if (stored != null || !storedObject.isEmpty() || value.isEmpty()) {
                    state.set(key, storedObject);
                    metadata.set(key, storedMetadata);
                }
            } else {
                state.set(key, value);
                metadata.set(key, shadowMetadata(value, timestamp));
            }
        });
    }

    private TaggableResource taggableForArn(String resourceArn) {
        String resource = resourceFromArn(resourceArn);
        String region = regionFromArn(resourceArn);
        if (resource.startsWith("thing/")) {
            String thingName = resource.substring("thing/".length());
            Thing thing = thingStore.get(thingKey(region, thingName))
                    .orElseThrow(() -> new AwsException("ResourceNotFoundException", "Resource not found: " + resourceArn, 404));
            return new TaggableResource(thing.getTags(), tags -> {
                thing.setTags(tags);
                thingStore.put(thingKey(region, thingName), thing);
            });
        }
        if (resource.startsWith("cert/")) {
            String certificateId = resource.substring("cert/".length());
            IotCertificate certificate = describeCertificate(certificateId, region);
            return new TaggableResource(certificate.getTags(), tags -> {
                certificate.setTags(tags);
                certificateStore.put(certificateKey(region, certificateId), certificate);
            });
        }
        if (resource.startsWith("policy/")) {
            String policyName = resource.substring("policy/".length());
            IotPolicy policy = getPolicy(policyName, region);
            return new TaggableResource(policy.getTags(), tags -> {
                policy.setTags(tags);
                policyStore.put(policyKey(region, policyName), policy);
            });
        }
        if (resource.startsWith("rule/")) {
            String ruleName = resource.substring("rule/".length());
            IotTopicRule rule = getTopicRule(ruleName, region);
            return new TaggableResource(rule.getTags(), tags -> {
                rule.setTags(tags);
                topicRuleStore.put(topicRuleKey(region, ruleName), rule);
            });
        }
        throw new AwsException("InvalidRequestException", "Invalid resource ARN: " + resourceArn, 400);
    }

    private void validateCertificateStatus(String status) {
        if (!Set.of("ACTIVE", "INACTIVE", "REVOKED").contains(status)) {
            throw new AwsException("InvalidRequestException", "Unsupported certificate status: " + status, 400);
        }
    }

    private boolean certificateHasAttachments(String certificateArn, String region) {
        boolean policyAttached = policyAttachmentStore.scan(key -> key.startsWith("policy-attachment:" + region + ":")).stream()
                .anyMatch(targets -> targets.contains(certificateArn));
        boolean thingAttached = thingPrincipalStore.scan(key -> key.startsWith("thing-principal:" + region + ":")).stream()
                .anyMatch(principals -> principals.contains(certificateArn));
        return policyAttached || thingAttached;
    }

    private Set<String> thingNamesForJobTarget(String target, String region) {
        String resource = AwsArnUtils.looksLikeArn(target) ? resourceFromArn(target) : target;
        if (resource.startsWith("thing/")) {
            String thingName = resource.substring("thing/".length());
            describeThing(thingName, region);
            return Set.of(thingName);
        }
        if (resource.startsWith("thinggroup/")) {
            String thingGroupName = resource.substring("thinggroup/".length());
            return listThingsInThingGroup(thingGroupName, region);
        }
        throw new AwsException("ResourceNotFoundException", "Unsupported or missing job target: " + target, 404);
    }

    private void updateThingTypeProperties(IotThingType type, JsonNode properties) {
        type.setDescription(JsonNodes.asText(properties.path("thingTypeDescription"), null));
        type.setSearchableAttributes(stringList(properties.path("searchableAttributes")));
    }

    private void updateThingGroupProperties(IotThingGroup group, JsonNode properties) {
        group.setDescription(JsonNodes.asText(properties.path("thingGroupDescription"), null));
        group.setAttributes(parseAttributePayload(properties.path("attributePayload")));
    }

    private List<String> stringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node != null && node.isArray()) {
            node.forEach(item -> values.add(JsonNodes.asText(item)));
        }
        return values;
    }

    private Map<String, String> parseAttributePayload(JsonNode attributePayload) {
        Map<String, String> attributes = new TreeMap<>();
        JsonNode attributesNode = attributePayload.path("attributes");
        if (attributesNode.isObject()) {
            attributesNode.properties().iterator().forEachRemaining(entry -> attributes.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        }
        return attributes;
    }

    /** The attributes an update leaves: those sent, over the current ones when merging; an empty value removes one. */
    private static Map<String, String> updatedAttributes(Map<String, String> current, Map<String, String> sent,
                                                         boolean merge) {
        Map<String, String> updated = merge ? new HashMap<>(current) : new HashMap<>();
        updated.putAll(sent);
        updated.values().removeIf(String::isEmpty);
        return updated;
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private void validateJobExecutionStatus(String status) {
        if (!Set.of("QUEUED", "IN_PROGRESS", "SUCCEEDED", "FAILED", "TIMED_OUT", "REJECTED", "REMOVED", "CANCELED").contains(status)) {
            throw new AwsException("InvalidRequestException", "Unsupported job execution status: " + status, 400);
        }
    }

    private String regionFromArn(String resourceArn) {
        return parseIotArn(resourceArn).region();
    }

    private String resourceFromArn(String resourceArn) {
        return parseIotArn(resourceArn).resource();
    }

    private AwsArnUtils.Arn parseIotArn(String resourceArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(resourceArn);
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidRequestException", "Invalid resource ARN: " + resourceArn, 400);
        }
        if (!"iot".equals(arn.service()) || arn.region().isBlank() || arn.resource().isBlank()) {
            throw new AwsException("InvalidRequestException", "Invalid resource ARN: " + resourceArn, 400);
        }
        return arn;
    }

    private record ReservedShadowTopic(String thingName, String shadowName, String operation) {
        private String baseTopic() {
            if (shadowName != null && !shadowName.isBlank()) {
                return "$aws/things/" + thingName + "/shadow/name/" + shadowName + "/" + operation;
            }
            return "$aws/things/" + thingName + "/shadow/" + operation;
        }

        private String acceptedTopic() {
            return baseTopic() + "/accepted";
        }

        private String rejectedTopic() {
            return baseTopic() + "/rejected";
        }

        private String documentsTopic() {
            return updateBaseTopic() + "/documents";
        }

        private String deltaTopic() {
            return updateBaseTopic() + "/delta";
        }

        private String updateBaseTopic() {
            if (shadowName != null && !shadowName.isBlank()) {
                return "$aws/things/" + thingName + "/shadow/name/" + shadowName + "/update";
            }
            return "$aws/things/" + thingName + "/shadow/update";
        }
    }

    public record Page<T>(List<T> items, String nextToken) {
    }

    private record ShadowUpdate(ObjectNode accepted, ObjectNode documents, ObjectNode delta) {
    }

    private record TaggableResource(Map<String, String> tags, Consumer<Map<String, String>> updateTags) {
    }
}

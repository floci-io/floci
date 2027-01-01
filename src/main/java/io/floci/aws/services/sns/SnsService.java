package io.floci.aws.services.sns;

import io.floci.aws.config.ContainerCaBundle;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.NetworkExposureGuard;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestResources;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.SsrfProtection;
import io.floci.aws.core.common.StarWildcard;
import io.floci.aws.core.common.XmlBuilder;
import io.floci.aws.core.resource.ExplorerResource;
import io.floci.aws.core.resource.ResourceProvider;
import io.floci.aws.core.resource.SupportedResourceType;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.firehose.FirehoseService;
import io.floci.aws.services.firehose.model.Record;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.sns.model.PlatformApplication;
import io.floci.aws.services.sns.model.PlatformEndpoint;
import io.floci.aws.services.sns.model.PushNotification;
import io.floci.aws.services.sns.model.SentSms;
import io.floci.aws.services.sns.model.SmsSandboxPhoneNumber;
import io.floci.aws.services.sns.model.Subscription;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@ApplicationScoped
public class SnsService implements Resettable, ResourceProvider, AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(SnsService.class);
    private static final Duration FIFO_DEDUP_WINDOW = Duration.ofMinutes(5);
    private static final DateTimeFormatter MESSAGE_TIMESTAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);
    private static final Set<String> SMS_ATTRIBUTE_NAMES = Set.of("MonthlySpendLimit",
            "DeliveryStatusIAMRole", "DeliveryStatusSuccessSamplingRate", "DefaultSenderID",
            "DefaultSMSType", "UsageReportS3Bucket");
    private static final Set<String> READ_ONLY_SUBSCRIPTION_ATTRIBUTES = Set.of("PendingConfirmation",
            "ConfirmationToken", "ConfirmationWasAuthenticated", "SubscriptionArn", "TopicArn", "Protocol",
            "Endpoint", "Owner");
    private static final Set<String> ARN_ENDPOINT_PROTOCOLS = Set.of("sqs", "lambda", "firehose");
    private static final Pattern SMS_SENDER_ID = Pattern.compile("(?=.*[A-Za-z])[A-Za-z0-9]{1,11}");
    /** The format AWS accepts for a number it opts in or checks the opt-out status of. */
    private static final Pattern E164_PHONE_NUMBER = Pattern.compile("\\+[1-9][0-9]{1,14}");
    /** A sandbox destination number, as the {@code PhoneNumberString} shape in SNS's model constrains it. */
    private static final Pattern SANDBOX_PHONE_NUMBER = Pattern.compile("\\+[0-9]{8,}|[0-9]{0,9}");
    private static final int SANDBOX_PHONE_NUMBER_MAX_LENGTH = 20;
    /** The {@code OTPCode} shape in SNS's model. */
    private static final Pattern ONE_TIME_PASSWORD = Pattern.compile("[0-9]{5,8}");
    /** The {@code LanguageCodeString} enum in SNS's model, the languages a verification text can be sent in. */
    private static final Set<String> SANDBOX_LANGUAGE_CODES = Set.of("en-US", "en-GB", "es-419", "es-ES",
            "de-DE", "fr-CA", "fr-FR", "it-IT", "ja-JP", "pt-BR", "kr-KR", "zh-CN", "zh-TW");
    /** An AWS account ID, the only principal {@code AddPermission} takes. */
    private static final Pattern ACCOUNT_ID = Pattern.compile("[0-9]{12}");
    /** The page size of the SNS list operations: {@code ListSMSSandboxPhoneNumbers} caps {@code MaxItems} at it. */
    private static final int PAGE_SIZE = 100;
    private static final int MAX_ORIGINATION_NUMBERS = 30;
    /** The namespace of SNS's actions, whose actions a topic policy statement may grant. */
    private static final String SNS = "sns";
    /** Includes the original send and two immediate retries for local SQS fan-out. */
    private static final int SQS_SUBSCRIPTION_DELIVERY_ATTEMPTS = 3;
    private static final String SUBSCRIPTION_REDRIVE_POLICY = "RedrivePolicy";
    /** Default value of the {@code MaximumMessageSize} topic attribute, and the ceiling below
     *  which a topic carries no subscription restrictions. AWS raised the maximum to 1 MiB in
     *  September 2026 but left the default at 256 KiB, so an unconfigured topic is unchanged. */
    public static final int DEFAULT_MAX_MESSAGE_SIZE = 262_144;
    private static final int MIN_MAX_MESSAGE_SIZE = 1_024;
    private static final int MAX_MAX_MESSAGE_SIZE = 1_048_576;
    private static final int MAX_TAGS_PER_TOPIC = 50;
    /** The only protocols allowed on a topic above {@link #DEFAULT_MAX_MESSAGE_SIZE}. */
    private static final Set<String> LARGE_PAYLOAD_PROTOCOLS = Set.of("sqs", "firehose", "lambda");
    private static final String SUBSCRIPTION_ROLE_ARN = "SubscriptionRoleArn";
    private static final Pattern IAM_ROLE_ARN = Pattern.compile(
            "arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::[0-9]{12}:role/[A-Za-z0-9+=,.@_/-]+");
    /** How many subscriptions a topic above {@link #DEFAULT_MAX_MESSAGE_SIZE} may carry. */
    private static final int LARGE_PAYLOAD_SUBSCRIPTION_LIMIT = 100;
    private static final String MAXIMUM_MESSAGE_SIZE = "MaximumMessageSize";
    private static final String FIFO_TOPIC = "FifoTopic";
    private static final String FIFO_SUFFIX = ".fifo";
    /** The topic attributes that take one of a fixed set of values. */
    private static final Map<String, List<String>> TOPIC_ATTRIBUTE_VALUES = Map.of(
            "SignatureVersion", List.of("1", "2"),
            "TracingConfig", List.of("PassThrough", "Active"));
    private static final int PUSH_CAPTURE_LIMIT = 1000;
    private static final String CONTROL_TOWER_AGGREGATE_SECURITY_TOPIC =
            "aws-controltower-AggregateSecurityNotifications";
    private static final List<String> PENDING_CONFIRMATION_PROTOCOLS =
            List.of("http", "https", "email", "email-json", "sms");
    /** Mobile-push platforms Floci mocks. iOS and Android only — anything else is rejected. */
    private static final Set<String> SUPPORTED_PUSH_PLATFORMS = Set.of(
            "APNS", "APNS_SANDBOX", "GCM", "FCM");
    private static final Pattern PLATFORM_APP_NAME_PATTERN =
            Pattern.compile("[a-zA-Z0-9_.\\-]{1,256}");

    /** The most levels a body policy can descend: how deep a parsed body nests, the limit floci-core sets. */
    private static final int MAX_BODY_POLICY_DEPTH = CoreJackson.JACKSON2_MAX_NESTING_DEPTH;

    /**
     * Reserved names used to distinguish a policy clause in a {@code $or} array from a leaf
     * rule object. A genuine nested {@code $or} is allowed.
     */
    private static final Set<String> RESERVED_POLICY_KEYWORDS = Set.of(
            "$or", "anything-but", "exists", "prefix", "suffix", "numeric", "cidr",
            "equals-ignore-case", "wildcard");
    private static final Set<String> NESTED_EXCLUSION_MATCH_TYPES = Set.of(
            "prefix", "suffix", "equals-ignore-case", "wildcard", "cidr", "numeric");

    private final StorageBackend<String, Topic> topicStore;
    private final StorageBackend<String, Subscription> subscriptionStore;
    private final StorageBackend<String, PlatformApplication> platformAppStore;
    private final StorageBackend<String, PlatformEndpoint> platformEndpointStore;
    private final Deque<PushNotification> pushCapture = new ConcurrentLinkedDeque<>();
    private final StorageBackend<String, SentSms> smsStore;
    private final StorageBackend<String, Map<String, String>> smsAttributesStore;
    private final StorageBackend<String, SmsSandboxPhoneNumber> smsSandboxStore;
    private final SecureRandom random = new SecureRandom();
    private final RegionResolver regionResolver;
    private final SqsService sqsService;
    private final LambdaService lambdaService;
    private final FirehoseService firehoseService;
    private final String baseUrl;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient;
    private final SnsMessageSigner messageSigner;
    // Decides whether an endpoint's resource policy lets SNS deliver to it; null in unit tests, which allow every delivery.
    private final ServiceCallAuthorizer serviceCallAuthorizer;
    /** Keeps the principals a topic's policy names by unique id; none outside a running emulator. */
    private final IamService iamService;
    private final Map<String, Instant> fifoDeduplicationCache = new ConcurrentHashMap<>();
    private final RetryScheduler retryScheduler;
    // HTTP and HTTPS retries waiting on the scheduler, bounded so a failing endpoint cannot pile them up.
    private final Set<PendingRetry> pendingRetries = ConcurrentHashMap.newKeySet();
    // Bumped by reset: a delivery started before it is dropped instead of posted, retried or dead-lettered.
    private final AtomicLong deliveryEpoch = new AtomicLong();
    // Accounts purged since the last reset, whose deliveries still in flight are dropped the same way.
    private final Set<String> purgedAccounts = ConcurrentHashMap.newKeySet();
    private static final HexFormat HEX = HexFormat.of();
    
    public SnsService(StorageFactory storageFactory, EmulatorConfig config,
                      RegionResolver regionResolver, SqsService sqsService,
                      LambdaService lambdaService, FirehoseService firehoseService,
                      ObjectMapper objectMapper, SnsMessageSigner messageSigner,
                      ServiceCallAuthorizer serviceCallAuthorizer) {
        this(storageFactory, config, regionResolver, sqsService, lambdaService, firehoseService, objectMapper,
                messageSigner, serviceCallAuthorizer, null);
    }

    @Inject
    public SnsService(StorageFactory storageFactory, EmulatorConfig config,
                      RegionResolver regionResolver, SqsService sqsService,
                      LambdaService lambdaService, FirehoseService firehoseService,
                      ObjectMapper objectMapper, SnsMessageSigner messageSigner,
                      ServiceCallAuthorizer serviceCallAuthorizer, IamService iamService) {
        this(
                storageFactory.create("sns", "sns-topics.json",
                        new TypeReference<Map<String, Topic>>() {
                        }),
                storageFactory.create("sns", "sns-subscriptions.json",
                        new TypeReference<Map<String, Subscription>>() {
                        }),
                storageFactory.create("sns", "sns-platform-applications.json",
                        new TypeReference<Map<String, PlatformApplication>>() {
                        }),
                storageFactory.create("sns", "sns-platform-endpoints.json",
                        new TypeReference<Map<String, PlatformEndpoint>>() {
                        }),
                storageFactory.create("sns", "sns-sms.json",
                        new TypeReference<Map<String, SentSms>>() {
                        }),
                storageFactory.create("sns", "sns-sms-attributes.json",
                        new TypeReference<Map<String, Map<String, String>>>() {
                        }),
                storageFactory.create("sns", "sns-sms-sandbox.json",
                        new TypeReference<Map<String, SmsSandboxPhoneNumber>>() {
                        }),
                regionResolver,
                sqsService,
                lambdaService,
                firehoseService,
                config.effectiveBaseUrl(),
                objectMapper,
                messageSigner,
                ContainerCaBundle.sslContext(config).orElse(null),
                RetryScheduler.daemon(),
                serviceCallAuthorizer,
                iamService
        );
    }

    /**
     * Package-private constructor for testing (no HTTP client — HTTP delivery is skipped).
     */
    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService) {
        this(topicStore, subscriptionStore, regionResolver, sqsService, lambdaService, null);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService,
               FirehoseService firehoseService) {
        this(topicStore, subscriptionStore,
                new InMemoryStorage<>(),
                new InMemoryStorage<>(),
                regionResolver, sqsService, lambdaService, firehoseService);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore,
                regionResolver, sqsService, lambdaService, null);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService,
               FirehoseService firehoseService) {
        this.topicStore = topicStore;
        this.subscriptionStore = subscriptionStore;
        this.platformAppStore = platformAppStore;
        this.platformEndpointStore = platformEndpointStore;
        this.smsStore = new InMemoryStorage<>();
        this.smsAttributesStore = new InMemoryStorage<>();
        this.smsSandboxStore = new InMemoryStorage<>();
        this.regionResolver = regionResolver;
        this.sqsService = sqsService;
        this.lambdaService = lambdaService;
        this.firehoseService = firehoseService;
        this.baseUrl = "http://localhost:4566";
        this.objectMapper = JacksonConfig.jsonMapper();
        this.httpClient = null;
        this.messageSigner = SnsMessageSigner.inMemory(baseUrl);
        this.retryScheduler = RetryScheduler.daemon();
        this.serviceCallAuthorizer = null;
        this.iamService = null;
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, String baseUrl, ObjectMapper objectMapper) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore,
                smsStore, regionResolver, sqsService, lambdaService, null, baseUrl, objectMapper);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, FirehoseService firehoseService,
               String baseUrl, ObjectMapper objectMapper) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore,
                smsStore, new InMemoryStorage<>(), regionResolver, sqsService,
                lambdaService, firehoseService, baseUrl, objectMapper);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               StorageBackend<String, Map<String, String>> smsAttributesStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, FirehoseService firehoseService,
               String baseUrl, ObjectMapper objectMapper) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore, smsStore,
                smsAttributesStore, regionResolver, sqsService, lambdaService, firehoseService,
                baseUrl, objectMapper, SnsMessageSigner.inMemory(baseUrl));
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               StorageBackend<String, Map<String, String>> smsAttributesStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, FirehoseService firehoseService,
               String baseUrl, ObjectMapper objectMapper, SnsMessageSigner messageSigner) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore, smsStore,
                smsAttributesStore, new InMemoryStorage<>(), regionResolver, sqsService,
                lambdaService, firehoseService, baseUrl, objectMapper, messageSigner);
    }

    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               StorageBackend<String, Map<String, String>> smsAttributesStore,
               StorageBackend<String, SmsSandboxPhoneNumber> smsSandboxStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, FirehoseService firehoseService,
               String baseUrl, ObjectMapper objectMapper, SnsMessageSigner messageSigner) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore, smsStore,
                smsAttributesStore, smsSandboxStore, regionResolver, sqsService, lambdaService,
                firehoseService, baseUrl, objectMapper, messageSigner, null, RetryScheduler.daemon(), null, null);
    }

    /** Package-private constructor for testing with a scheduler that need not wait out real retry delays. */
    SnsService(StorageBackend<String, Topic> topicStore,
               StorageBackend<String, Subscription> subscriptionStore,
               StorageBackend<String, PlatformApplication> platformAppStore,
               StorageBackend<String, PlatformEndpoint> platformEndpointStore,
               StorageBackend<String, SentSms> smsStore,
               StorageBackend<String, Map<String, String>> smsAttributesStore,
               RegionResolver regionResolver, SqsService sqsService,
               LambdaService lambdaService, FirehoseService firehoseService,
               String baseUrl, ObjectMapper objectMapper, SnsMessageSigner messageSigner,
               RetryScheduler retryScheduler) {
        this(topicStore, subscriptionStore, platformAppStore, platformEndpointStore, smsStore,
                smsAttributesStore, new InMemoryStorage<>(), regionResolver, sqsService, lambdaService,
                firehoseService, baseUrl, objectMapper, messageSigner, null, retryScheduler, null, null);
    }

    private SnsService(StorageBackend<String, Topic> topicStore,
                       StorageBackend<String, Subscription> subscriptionStore,
                       StorageBackend<String, PlatformApplication> platformAppStore,
                       StorageBackend<String, PlatformEndpoint> platformEndpointStore,
                       StorageBackend<String, SentSms> smsStore,
                       StorageBackend<String, Map<String, String>> smsAttributesStore,
                       StorageBackend<String, SmsSandboxPhoneNumber> smsSandboxStore,
                       RegionResolver regionResolver, SqsService sqsService,
                       LambdaService lambdaService, FirehoseService firehoseService,
                       String baseUrl, ObjectMapper objectMapper, SnsMessageSigner messageSigner,
                       SSLContext sslContext, RetryScheduler retryScheduler,
                       ServiceCallAuthorizer serviceCallAuthorizer, IamService iamService) {
        this.iamService = iamService;
        this.topicStore = topicStore;
        this.subscriptionStore = subscriptionStore;
        this.platformAppStore = platformAppStore;
        this.platformEndpointStore = platformEndpointStore;
        this.smsStore = smsStore;
        this.smsAttributesStore = smsAttributesStore;
        this.smsSandboxStore = smsSandboxStore;
        this.regionResolver = regionResolver;
        this.sqsService = sqsService;
        this.lambdaService = lambdaService;
        this.firehoseService = firehoseService;
        this.baseUrl = baseUrl;
        this.objectMapper = objectMapper;
        this.httpClient = deliveryClient(sslContext);
        this.messageSigner = messageSigner;
        this.retryScheduler = retryScheduler;
        this.serviceCallAuthorizer = serviceCallAuthorizer;
    }

    // The client HTTP and HTTPS subscriptions are posted to. Pin to HTTP/1.1 like AWS SNS: the default
    // HTTP_2 sends an h2c upgrade to http:// endpoints.
    private static HttpClient deliveryClient(SSLContext sslContext) {
        return ContainerCaBundle.httpClientBuilder(sslContext)
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(5))
                .build();
    }

    public void clear() {
        pushCapture.clear();
        fifoDeduplicationCache.clear();
        cancelPendingRetries();
        purgedAccounts.clear();
    }

    /**
     * Drops the account's captured pushes, the deduplication ids of its topics and its HTTP and HTTPS retries, those
     * its deliveries still in flight would schedule included.
     */
    @Override
    public void purgeAccount(String accountId) {
        pushCapture.removeIf(push -> accountId.equals(AwsArnUtils.accountOrDefault(push.endpointArn(), null)));
        // A key is a topic ARN with the deduplication id after it, so it parses as an ARN of the topic's account.
        fifoDeduplicationCache.keySet()
                .removeIf(key -> accountId.equals(AwsArnUtils.accountOrDefault(key, null)));
        purgedAccounts.add(accountId);
        for (PendingRetry retry : pendingRetries) {
            if (accountId.equals(retry.delivery.accountId())) {
                retry.cancel();
            }
        }
    }

    @PreDestroy
    void shutdown() {
        cancelPendingRetries();
        retryScheduler.shutdown();
    }

    /** Drops every scheduled HTTP or HTTPS retry and marks deliveries still in flight as stale. */
    private void cancelPendingRetries() {
        deliveryEpoch.incrementAndGet();
        for (PendingRetry retry : pendingRetries) {
            retry.cancel();
        }
    }

    /** Drops the scheduled retries of deleted subscriptions, so they stop holding retry slots. */
    private void cancelPendingRetries(Set<String> subscriptionArns) {
        if (subscriptionArns.isEmpty()) {
            return;
        }
        for (PendingRetry retry : pendingRetries) {
            if (subscriptionArns.contains(retry.delivery.subscription().getSubscriptionArn())) {
                retry.cancel();
            }
        }
    }

    public synchronized void setSmsAttributes(Map<String, String> attributes, String region) {
        String key = smsAttributesKey(region);
        Map<String, String> updated = new LinkedHashMap<>(smsAttributesStore.get(key).orElse(Map.of()));
        for (Map.Entry<String, String> entry : attributes.entrySet()) {
            String name = entry.getKey();
            String value = entry.getValue();
            if (!SMS_ATTRIBUTE_NAMES.contains(name) || value == null) {
                throw new AwsException("InvalidParameter", "Invalid SMS attribute: " + name, 400);
            }
            if (value.isEmpty()) {
                updated.remove(name);
                continue;
            }
            if ("DefaultSMSType".equals(name)
                    && !"Promotional".equals(value) && !"Transactional".equals(value)) {
                throw new AwsException("InvalidParameter", "Invalid DefaultSMSType: " + value, 400);
            }
            if ("DefaultSenderID".equals(name) && !SMS_SENDER_ID.matcher(value).matches()) {
                throw new AwsException("InvalidParameter", "Invalid DefaultSenderID: " + value, 400);
            }
            if ("MonthlySpendLimit".equals(name)) {
                try {
                    if (new BigDecimal(value).signum() < 0) {
                        throw new NumberFormatException("negative amount");
                    }
                } catch (NumberFormatException e) {
                    throw new AwsException("InvalidParameter", "Invalid MonthlySpendLimit: " + value, 400);
                }
            }
            if ("DeliveryStatusSuccessSamplingRate".equals(name)) {
                try {
                    int rate = Integer.parseInt(value);
                    if (rate < 0 || rate > 100) {
                        throw new NumberFormatException("out of range");
                    }
                } catch (NumberFormatException e) {
                    throw new AwsException("InvalidParameter",
                            "Invalid DeliveryStatusSuccessSamplingRate: " + value, 400);
                }
            }
            updated.put(name, value);
        }
        smsAttributesStore.put(key, updated);
    }

    public Map<String, String> getSmsAttributes(List<String> names, String region) {
        String key = smsAttributesKey(region);
        Map<String, String> stored = smsAttributesStore.get(key).orElse(Map.of());
        if (names == null || names.isEmpty()) {
            return new LinkedHashMap<>(stored);
        }
        Map<String, String> selected = new LinkedHashMap<>();
        for (String name : names) {
            if (stored.containsKey(name)) {
                selected.put(name, stored.get(name));
            }
        }
        return selected;
    }

    /**
     * Whether the account is in the SMS sandbox, where AWS sends SMS only to verified numbers. A
     * new AWS account starts in it, but Floci delivers SMS to any number, so it answers as an
     * account that has left the sandbox, which is how it actually behaves. The sandbox numbers
     * below still work, without the limits AWS lifts on leaving: ten verified numbers, and no
     * deleting one until 24 hours after its last verification attempt.
     */
    public boolean isInSmsSandbox() {
        return false;
    }

    /**
     * Adds a destination number to the SMS sandbox and texts it a one-time password, which
     * {@code GET /_aws/sns?phone=} then shows, as it does any SMS. The text is Floci's; AWS does
     * not publish its own. A number already pending gets a fresh password, and one already
     * verified stays verified with nothing sent. If the text cannot be recorded, the number is
     * put back as it was, since a password nobody received could never verify it.
     *
     * <p>The sandbox edits are synchronized: each reads a number's record, changes it and writes
     * it back, so two overlapping requests could otherwise lose one's change, or a verification
     * could write back a number deleted meanwhile.
     */
    public synchronized void createSmsSandboxPhoneNumber(String phoneNumber, String languageCode, String region) {
        requireSandboxPhoneNumber(phoneNumber);
        if (languageCode != null && !SANDBOX_LANGUAGE_CODES.contains(languageCode)) {
            throw new AwsException("InvalidParameter", "Invalid parameter: LanguageCode", 400);
        }
        String key = smsSandboxKey(region, phoneNumber);
        SmsSandboxPhoneNumber previous = smsSandboxStore.get(key).orElse(null);
        if (previous != null && SmsSandboxPhoneNumber.VERIFIED.equals(previous.getStatus())) {
            return;
        }
        String oneTimePassword = String.format("%06d", random.nextInt(1_000_000));
        smsSandboxStore.put(key,
                new SmsSandboxPhoneNumber(phoneNumber, SmsSandboxPhoneNumber.PENDING, oneTimePassword));
        try {
            recordSms(phoneNumber, "Your verification code is " + oneTimePassword, null, region);
        } catch (RuntimeException e) {
            try {
                if (previous == null) {
                    smsSandboxStore.delete(key);
                } else {
                    smsSandboxStore.put(key, previous);
                }
            } catch (RuntimeException restoreFailure) {
                e.addSuppressed(restoreFailure);
            }
            throw e;
        }
    }

    /** Verifies a pending sandbox number with the password it was sent. A verified one stays so. */
    public synchronized void verifySmsSandboxPhoneNumber(String phoneNumber, String oneTimePassword, String region) {
        requireSandboxPhoneNumber(phoneNumber);
        if (oneTimePassword == null || !ONE_TIME_PASSWORD.matcher(oneTimePassword).matches()) {
            throw new AwsException("InvalidParameter", "Invalid parameter: OneTimePassword", 400);
        }
        String key = smsSandboxKey(region, phoneNumber);
        SmsSandboxPhoneNumber number = smsSandboxStore.get(key)
                .orElseThrow(SnsService::sandboxPhoneNumberNotFound);
        if (SmsSandboxPhoneNumber.VERIFIED.equals(number.getStatus())) {
            return;
        }
        if (!oneTimePassword.equals(number.getOneTimePassword())) {
            // Status is a required member of the error and AWS documents no values for it, so it carries
            // the number's own verification status, which a wrong password leaves Pending: the only
            // statuses SNS publishes for a sandbox number are Pending and Verified.
            throw new AwsException("VerificationException",
                    "The one-time password does not match the one sent to " + phoneNumber + ".", 400,
                    Map.of("Status", number.getStatus()));
        }
        number.setStatus(SmsSandboxPhoneNumber.VERIFIED);
        number.setOneTimePassword(null);
        smsSandboxStore.put(key, number);
    }

    public synchronized void deleteSmsSandboxPhoneNumber(String phoneNumber, String region) {
        requireSandboxPhoneNumber(phoneNumber);
        String key = smsSandboxKey(region, phoneNumber);
        if (smsSandboxStore.get(key).isEmpty()) {
            throw sandboxPhoneNumberNotFound();
        }
        smsSandboxStore.delete(key);
    }

    public PaginatedResult<SmsSandboxPhoneNumber> listSmsSandboxPhoneNumbers(Integer maxResults,
                                                                             String nextToken,
                                                                             String region) {
        String prefix = smsAttributesKey(region) + "::";
        return Pagination.paginate(smsSandboxStore.scan(key -> key.startsWith(prefix)),
                SmsSandboxPhoneNumber::getPhoneNumber, maxResults, nextToken, PAGE_SIZE,
                "InvalidParameter");
    }

    /**
     * A page of the account's origination numbers, of which there are none: they are bought or registered through
     * services Floci does not have.
     */
    public PaginatedResult<String> listOriginationNumbers(Integer maxResults, String nextToken) {
        return Pagination.paginate(List.of(), Function.identity(), maxResults, nextToken, MAX_ORIGINATION_NUMBERS,
                "InvalidParameter");
    }

    /**
     * Whether a number has opted out of SMS from this account. AWS opts a number out when its
     * owner replies STOP, and nothing reaches Floci that way, so no number is ever opted out.
     */
    public boolean isPhoneNumberOptedOut(String phoneNumber) {
        requireE164PhoneNumber(phoneNumber);
        return false;
    }

    /** The numbers opted out of SMS from this account, which for the reason above is none. */
    public List<String> listPhoneNumbersOptedOut() {
        return List.of();
    }

    /**
     * Opts a number back in to SMS. None is ever opted out here, and AWS answers success for a
     * number that is not opted out, so only the format is checked. AWS's limit of one opt-in per
     * number every 30 days can therefore never apply.
     */
    public void optInPhoneNumber(String phoneNumber) {
        requireE164PhoneNumber(phoneNumber);
    }

    private static void requireE164PhoneNumber(String phoneNumber) {
        if (phoneNumber == null || !E164_PHONE_NUMBER.matcher(phoneNumber).matches()) {
            throw invalidPhoneNumber();
        }
    }

    /**
     * Whether {@code Publish} can text the number: an E.164 number only. A service that sends SMS through
     * this one checks its destination with it before publishing, so both apply the same rule.
     */
    public static boolean isPublishablePhoneNumber(String phoneNumber) {
        return phoneNumber != null && E164_PHONE_NUMBER.matcher(phoneNumber).matches();
    }

    private static void requirePublishablePhoneNumber(String phoneNumber) {
        if (!isPublishablePhoneNumber(phoneNumber)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: PhoneNumber Reason: " + phoneNumber + " is not valid to publish to", 400);
        }
    }

    private static void requireSandboxPhoneNumber(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.isEmpty()
                || phoneNumber.length() > SANDBOX_PHONE_NUMBER_MAX_LENGTH
                || !SANDBOX_PHONE_NUMBER.matcher(phoneNumber).matches()) {
            throw invalidPhoneNumber();
        }
    }

    /** The answer AWS gives {@code OptInPhoneNumber} for a malformed number. */
    private static AwsException invalidPhoneNumber() {
        return new AwsException("InvalidParameter",
                "Invalid parameter: PhoneNumber Reason: input incorrectly formatted", 400);
    }

    private static AwsException sandboxPhoneNumberNotFound() {
        return new AwsException("ResourceNotFound",
                "The phone number is not in the SMS sandbox.", 404);
    }

    public Topic createTopic(String name, Map<String, String> attributes,
                             Map<String, String> tags, String region) {
        return createTopicWithStatus(name, attributes, tags, region).topic();
    }

    public record TopicCreation(Topic topic, boolean created) {
    }

    public synchronized TopicCreation createTopicWithStatus(String name, Map<String, String> attributes,
                                                            Map<String, String> tags, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameter", "Topic name is required.", 400);
        }
        requireNameOfTopicType(name, attributes == null ? null : attributes.get(FIFO_TOPIC));
        if (attributes != null && attributes.containsKey(MAXIMUM_MESSAGE_SIZE)) {
            validateMaximumMessageSize(attributes.get(MAXIMUM_MESSAGE_SIZE), true);
        }
        if (attributes != null) {
            attributes.forEach((attribute, value) -> requireSupportedValue(attribute, value, true));
            requireSnsPolicyActions(attributes.get("Policy"));
        }
        String topicArn = regionResolver.buildArn("sns", region, name);
        String key = topicKey(region, topicArn);

        Topic existing = topicStore.get(key).orElse(null);
        if (existing != null) return new TopicCreation(existing, false);

        requireTagLimit(tags);
        Topic topic = new Topic(name, topicArn);
        if (attributes != null) {
            topic.getAttributes().putAll(attributes);
            keepPolicyPrincipals(topic);
        }
        if (tags != null) topic.getTags().putAll(tags);

        if (isFifoByName(name)) {
            topic.getAttributes().put(FIFO_TOPIC, "true");
            if (attributes != null && attributes.containsKey("ContentBasedDeduplication") && "true".equals(attributes.get("ContentBasedDeduplication"))) {
                topic.getAttributes().putIfAbsent("ContentBasedDeduplication", "true");
            } else {
                topic.getAttributes().putIfAbsent("ContentBasedDeduplication", "false");
            }
        }

        topicStore.put(key, topic);
        LOG.infov("Created SNS topic: {0} in region {1}", name, region);
        return new TopicCreation(topic, true);
    }

    public void deleteTopic(String topicArn, String region) {
        requireSnsArn(topicArn);
        runAsTopicOwner(topicArn, () -> deleteTopicOfOwner(topicArn, region));
    }

    private void deleteTopicOfOwner(String topicArn, String region) {
        String key = topicKey(region, topicArn);
        // AWS documents DeleteTopic as idempotent: a topic that does not exist is not an error.
        if (topicStore.get(key).isEmpty()) {
            return;
        }
        Set<String> deleted = new HashSet<>();
        // Held with subscribe's write so a subscription cannot land after the topic's cleanup.
        synchronized (this) {
            for (Subscription sub : subscriptionsByTopic(topicArn, region)) {
                subscriptionStore.delete(subKey(region, sub.getSubscriptionArn()));
                deleted.add(sub.getSubscriptionArn());
            }
            topicStore.delete(key);
        }
        cancelPendingRetries(deleted);
        LOG.infov("Deleted SNS topic: {0}", topicArn);
    }

    public List<Topic> listTopics(String region) {
        String prefix = "topic::" + region + "::";
        return topicStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Topic> listTopics(String nextToken, String region) {
        return pageOfList(listTopics(region), Topic::getTopicArn, nextToken, "topics");
    }

    public boolean topicExists(String topicArn, String region) {
        return findTopic(topicArn, region).isPresent();
    }

    /** The topic in the account its ARN names, which for a Publish is not necessarily the caller's. */
    private Optional<Topic> findTopic(String topicArn, String region) {
        if (topicStore instanceof AccountAwareStorageBackend<Topic> aware) {
            String accountId = AwsArnUtils.accountOrDefault(topicArn, regionResolver.getAccountId());
            return aware.getForAccountMigratingLegacy(accountId, topicKey(region, topicArn),
                    topic -> topicArn.equals(topic.getTopicArn()));
        }
        return topicStore.get(topicKey(region, topicArn));
    }

    public Map<String, String> getTopicAttributes(String topicArn, String region) {
        return asTopicOwner(topicArn, () -> topicAttributesOfOwner(topicArn, region));
    }

    private Map<String, String> topicAttributesOfOwner(String topicArn, String region) {
        String key = topicKey(region, topicArn);
        Topic topic = topicStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound", "Topic does not exist.", 404));
        LinkedHashMap<String, String> attrs = new LinkedHashMap<>(topic.getAttributes());
        if (attrs.containsKey("Policy")) {
            attrs.put("Policy", policyAsKept(topic));
        }
        List<Subscription> subs = subscriptionsByTopic(topicArn, region);
        long confirmed = subs.stream()
                .filter(s -> !"true".equals(s.getAttributes().get("PendingConfirmation")))
                .count();
        long pending = subs.stream()
                .filter(s -> "true".equals(s.getAttributes().get("PendingConfirmation")))
                .count();
        attrs.put("SubscriptionsConfirmed", String.valueOf(confirmed));
        attrs.put("SubscriptionsPending", String.valueOf(pending));
        attrs.put("SubscriptionsDeleted", "0");
        attrs.put("TopicArn", topicArn);
        attrs.putIfAbsent("DisplayName", "");
        attrs.putIfAbsent("Owner", regionResolver.getAccountId());
        attrs.putIfAbsent("EffectiveDeliveryPolicy", "{\"http\":{\"defaultHealthyRetryPolicy\":{\"minDelayTarget\":20,\"maxDelayTarget\":20,\"numRetries\":3,\"numMaxDelayRetries\":0,\"numNoDelayRetries\":0,\"numMinDelayRetries\":0,\"backoffFunction\":\"linear\"},\"disableSubscriptionOverrides\":false}}");
        if (!attrs.containsKey("Policy") || attrs.get("Policy") == null || attrs.get("Policy").isBlank()) {
            attrs.put("Policy", defaultTopicPolicy(topicArn, regionResolver.getAccountId()).toString());
        }
        return attrs;
    }

    /**
     * The access policy of the topic an ARN names, read in the account and Region the ARN names
     * rather than the caller's: its {@code Policy} attribute, or the default a new topic has when
     * that is not set. Empty when there is no such topic.
     */
    public Optional<String> findTopicPolicy(String topicArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(topicArn);
        String key = topicKey(arn.region(), topicArn);
        Optional<Topic> topic = topicStore instanceof AccountAwareStorageBackend<Topic> aware
                ? aware.getForAccountMigratingLegacy(arn.accountId(), key,
                        stored -> topicArn.equals(stored.getTopicArn()))
                : topicStore.get(key);
        return topic.map(stored -> {
            String policy = policyAsKept(stored);
            return policy == null || policy.isBlank()
                    ? defaultTopicPolicy(topicArn, arn.accountId()).toString()
                    : policy;
        });
    }

    /**
     * The key the topic an ARN names is encrypted under, read in the account and Region the ARN names rather than the
     * caller's: its {@code KmsMasterKeyId} attribute, a key id, alias name or key or alias ARN as it was set. Empty when
     * there is no such topic, or it is not encrypted.
     */
    public Optional<String> findTopicKey(String topicArn) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(topicArn);
        String key = topicKey(arn.region(), topicArn);
        Optional<Topic> topic = topicStore instanceof AccountAwareStorageBackend<Topic> aware
                ? aware.getForAccountMigratingLegacy(arn.accountId(), key,
                        stored -> topicArn.equals(stored.getTopicArn()))
                : topicStore.get(key);
        return topic.map(stored -> stored.getAttributes().get("KmsMasterKeyId"))
                .filter(keyId -> !keyId.isBlank());
    }

    /**
     * The policy a topic has until one is set, as AWS returns it for a new topic: the one the Amazon SNS
     * developer guide's get-topic-attributes example prints ({@link SnsDefaultTopicPolicy}), naming this
     * topic and its owner.
     */
    private static ObjectNode defaultTopicPolicy(String topicArn, String ownerAccountId) {
        return SnsDefaultTopicPolicy.policy(topicArn, ownerAccountId);
    }

    public synchronized void setTopicAttributes(String topicArn, String attributeName,
                                                String attributeValue, String region) {
        runAsTopicOwner(topicArn, () -> setTopicAttributeOfOwner(topicArn, attributeName, attributeValue, region));
    }

    private void setTopicAttributeOfOwner(String topicArn, String attributeName, String attributeValue,
                                          String region) {
        String key = topicKey(region, topicArn);
        Topic topic = topicStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound", "Topic does not exist.", 404));
        if (MAXIMUM_MESSAGE_SIZE.equals(attributeName)
                && validateMaximumMessageSize(attributeValue, false) > DEFAULT_MAX_MESSAGE_SIZE) {
            requireLargePayloadSubscriptions(topicArn, region);
        }
        requireSupportedValue(attributeName, attributeValue, false);
        if ("Policy".equals(attributeName)) {
            requireSnsPolicyActions(attributeValue);
        }
        if (FIFO_TOPIC.equals(attributeName)) {
            requireSameTopicType(topicArn, attributeValue);
            topic.getAttributes().put(FIFO_TOPIC, "true");
        } else {
            topic.getAttributes().put(attributeName, attributeValue);
        }
        if ("Policy".equals(attributeName)) {
            keepPolicyPrincipals(topic);
        }
        topicStore.put(key, topic);
    }

    /** Whether a topic's name, or the ARN that ends in it, is one of a FIFO topic. */
    private static boolean isFifoByName(String nameOrArn) {
        return nameOrArn.endsWith(FIFO_SUFFIX);
    }

    /**
     * Refuses a new topic whose name and {@code FifoTopic} disagree: a name ending in {@code .fifo} needs
     * {@code true}, in any case, and another name cannot have it. A value that is no boolean is refused first.
     */
    private static void requireNameOfTopicType(String name, String fifoTopic) {
        boolean fifo = "true".equalsIgnoreCase(fifoTopic);
        if (fifoTopic != null && !fifo && !"false".equalsIgnoreCase(fifoTopic)) {
            throw new AwsException("InvalidParameter", "Invalid parameter: Attributes Reason: FifoTopic: Invalid value ["
                    + fifoTopic + "]. Must be true or false.", 400);
        }
        if (isFifoByName(name) != fifo) {
            throw new AwsException("InvalidParameter", "Invalid parameter: Topic Name", 400);
        }
    }

    /**
     * Refuses a change of the topic's type, which its name decides: a FIFO topic takes only
     * {@code FifoTopic=true}, in any case, and a standard one has no such attribute.
     */
    private static void requireSameTopicType(String topicArn, String fifoTopic) {
        if (!isFifoByName(topicArn)) {
            throw new AwsException("InvalidParameter", "Invalid parameter: AttributeName", 400);
        }
        if (!"true".equalsIgnoreCase(fifoTopic)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: FifoTopic: Modifying topic type is not supported", 400);
        }
    }

    /**
     * Refuses a topic policy whose statements grant an {@code sns:} action SNS does not have, as
     * AWS does: one a resource policy of SNS may not name ({@link RequestResources#policyActions}, SNS's
     * actions in the AWS Service Reference and {@code Receive}, which no operation has and which AWS's emulator
     * of SNS records a topic policy granting), matched ignoring case. Wildcards, {@code NotAction}, actions of
     * other services and a value that is not JSON are left alone.
     */
    private void requireSnsPolicyActions(String policy) {
        if (policy == null || policy.isBlank()) {
            return;
        }
        JsonNode document;
        try {
            document = objectMapper.readTree(policy);
        } catch (JacksonException ignored) {
            // Not JSON: this check only reads the actions of a policy that parses.
            return;
        }
        for (JsonNode statement : PolicyDocument.statementsOf(document)) {
            JsonNode actions = statement.path("Action");
            for (JsonNode action : actions.isArray() ? actions : List.of(actions)) {
                String name = JsonNodes.asText(action, "").toLowerCase(Locale.ROOT);
                if (name.startsWith(SNS + ":") && !name.contains("*") && !name.contains("?")
                        && !RequestResources.policyActions(SNS).containsKey(name.substring(SNS.length() + 1))) {
                    throw actionOutOfServiceScope();
                }
            }
        }
    }

    private static AwsException actionOutOfServiceScope() {
        return new AwsException("InvalidParameter",
                "Invalid parameter: Policy statement action out of service scope!", 400);
    }

    /** Exists for CloudFormation rollback: SetTopicAttributes cannot unset an attribute. */
    public synchronized void removeTopicAttribute(String topicArn, String attributeName, String region) {
        String key = topicKey(region, topicArn);
        Topic topic = topicStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound", "Topic does not exist.", 404));
        topic.getAttributes().remove(attributeName);
        topicStore.put(key, topic);
    }

    /**
     * Adds a statement to the topic's policy granting {@code accountIds} the named SNS actions,
     * written as AWS writes it: the label is its {@code Sid}, each account becomes its
     * {@code root} principal, and a single account or action is a string rather than a list of
     * one. A topic with no policy set gets the statement added to its default one. Each action is
     * one a resource policy of SNS may name ({@link RequestResources#policyActionNames}), as written.
     *
     * <p>The policy is stored and returned by {@code GetTopicAttributes}, and under IAM enforcement
     * decides requests on the topic as its resource-based policy ({@link SnsResourcePolicyProvider}).
     *
     * <p>This, {@link #removePermission} and {@link #setTopicAttributes} are synchronized: each
     * reads the policy, changes it and writes it back, so overlapping edits would otherwise lose
     * all but the last, and two grants under one label could both pass the duplicate check.
     */
    public synchronized void addPermission(String topicArn, String label, List<String> accountIds,
                                           List<String> actionNames, String region) {
        requirePermissionParameter("TopicArn", topicArn != null && !topicArn.isBlank());
        requirePermissionParameter("Label", label != null && !label.isBlank());
        requirePermissionParameter("AWSAccountId", accountIds != null && !accountIds.isEmpty()
                && accountIds.stream().allMatch(id -> id != null && ACCOUNT_ID.matcher(id).matches()));
        requirePermissionParameter("ActionName", actionNames != null && !actionNames.isEmpty());
        runAsTopicOwner(topicArn, () -> addPermissionOfOwner(topicArn, label, accountIds, actionNames, region));
    }

    private void addPermissionOfOwner(String topicArn, String label, List<String> accountIds,
                                      List<String> actionNames, String region) {
        String key = topicKey(region, topicArn);
        Topic topic = topicStore.get(key).orElseThrow(SnsService::permissionTopicNotFound);
        for (String action : actionNames) {
            if (!RequestResources.policyActionNames(SNS).contains(action)) {
                throw actionOutOfServiceScope();
            }
        }
        ObjectNode policy = topicPolicy(topic, topicArn);
        ArrayNode statements = (ArrayNode) policy.get("Statement");
        for (JsonNode existing : statements) {
            if (label.equals(JsonNodes.asText(existing.path("Sid"), null))) {
                throw new AwsException("InvalidParameter", "Invalid parameter: Statement already exists", 400);
            }
        }
        String partition = AwsRegions.partitionFor(region);
        ObjectNode statement = statements.addObject();
        statement.put("Sid", label);
        statement.put("Effect", "Allow");
        putOneOrMany(statement.putObject("Principal"), "AWS", accountIds.stream()
                .map(accountId -> AwsArnUtils.Arn.global(partition, "iam", accountId, "root").toString())
                .toList());
        putOneOrMany(statement, "Action", actionNames.stream().map(action -> "SNS:" + action).toList());
        statement.put("Resource", topicArn);
        topic.getAttributes().put("Policy", policy.toString());
        keepPolicyPrincipals(topic);
        topicStore.put(key, topic);
    }

    /**
     * Removes the statement {@code label} names from the topic's policy. A label the policy does
     * not hold leaves it as it is: AWS's reference names no error for that case and no recording
     * shows one, so this answers success rather than invent one.
     */
    public synchronized void removePermission(String topicArn, String label, String region) {
        requirePermissionParameter("TopicArn", topicArn != null && !topicArn.isBlank());
        requirePermissionParameter("Label", label != null && !label.isBlank());
        runAsTopicOwner(topicArn, () -> removePermissionOfOwner(topicArn, label, region));
    }

    private void removePermissionOfOwner(String topicArn, String label, String region) {
        String key = topicKey(region, topicArn);
        Topic topic = topicStore.get(key).orElseThrow(SnsService::permissionTopicNotFound);
        ObjectNode policy = topicPolicy(topic, topicArn);
        ArrayNode statements = (ArrayNode) policy.get("Statement");
        boolean removed = false;
        for (int i = statements.size() - 1; i >= 0; i--) {
            if (label.equals(JsonNodes.asText(statements.get(i).path("Sid"), null))) {
                statements.remove(i);
                removed = true;
            }
        }
        if (removed) {
            topic.getAttributes().put("Policy", policy.toString());
            keepPolicyPrincipals(topic);
            topicStore.put(key, topic);
        }
    }

    /**
     * Keeps each role or user the {@code Policy} attribute of {@code topic} names by the unique id IAM holds it under
     * as the policy is saved, as the IAM User Guide says "the principal ID appears in resource-based policies" once one
     * is deleted.
     */
    private void keepPolicyPrincipals(Topic topic) {
        topic.setPolicyPrincipalIds(iamService == null ? null
                : iamService.keptPolicyPrincipals(topic.getAttributes().get("Policy")));
    }

    /** The {@code Policy} attribute of {@code topic} as it is shown and decided, by the ids it keeps. */
    private String policyAsKept(Topic topic) {
        String policy = topic.getAttributes().get("Policy");
        return iamService == null ? policy : iamService.resourcePolicyAsKept(policy, topic.getPolicyPrincipalIds());
    }

    /** The topic's policy as a document to edit, the default one if none is set, with its statements in a list. */
    private ObjectNode topicPolicy(Topic topic, String topicArn) {
        String stored = policyAsKept(topic);
        if (stored == null || stored.isBlank()) {
            return defaultTopicPolicy(topicArn, regionResolver.getAccountId());
        }
        JsonNode parsed;
        try {
            parsed = objectMapper.readTree(stored);
        } catch (JacksonException e) {
            parsed = null;
        }
        if (!(parsed instanceof ObjectNode policy)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Policy Error: the topic's policy is not a JSON object", 400);
        }
        JsonNode statement = policy.get("Statement");
        if (!(statement instanceof ArrayNode)) {
            ArrayNode statements = objectMapper.createArrayNode();
            if (statement != null && !statement.isNull()) {
                statements.add(statement);
            }
            policy.set("Statement", statements);
        }
        return policy;
    }

    private static void putOneOrMany(ObjectNode node, String field, List<String> values) {
        if (values.size() == 1) {
            node.put(field, values.get(0));
        } else {
            values.forEach(node.putArray(field)::add);
        }
    }

    private static void requirePermissionParameter(String name, boolean present) {
        if (!present) {
            throw new AwsException("InvalidParameter", "Invalid parameter: " + name, 400);
        }
    }

    /** What AWS answers {@code AddPermission} and {@code RemovePermission} for a missing topic. */
    private static AwsException permissionTopicNotFound() {
        return new AwsException("NotFound", "Topic does not exist", 404);
    }

    /** Refuses a value outside {@link #TOPIC_ATTRIBUTE_VALUES}; AWS reports an empty one as {@code null}. */
    private static void requireSupportedValue(String attribute, String value, boolean onCreate) {
        List<String> supported = attribute == null ? null : TOPIC_ATTRIBUTE_VALUES.get(attribute);
        String given = value == null || value.isEmpty() ? "null" : value;
        if (supported != null && !supported.contains(given)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: " + (onCreate ? "Attributes Reason: " : "") + attribute
                            + ": Invalid value '[" + given + "]'. Must be " + String.join(" or ", supported) + ".",
                    400);
        }
    }

    /**
     * Parse and range-check a {@code MaximumMessageSize} attribute value, returning it. AWS
     * parses strictly: surrounding whitespace, a decimal point and an empty value are all
     * rejected rather than trimmed, coerced or treated as a reset -- which is where this
     * differs from the SQS attribute of the same name. {@code CreateTopic} reports the same
     * reason behind its own prefix.
     */
    private static int validateMaximumMessageSize(String value, boolean onCreate) {
        int parsed = -1;
        if (value != null) {
            try {
                parsed = Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                parsed = -1;
            }
        }
        if (parsed < MIN_MAX_MESSAGE_SIZE || parsed > MAX_MAX_MESSAGE_SIZE) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: " + (onCreate ? "Attributes Reason: " : "")
                            + MAXIMUM_MESSAGE_SIZE + ": " + (value == null ? "" : value)
                            + " is not an integer between " + MIN_MAX_MESSAGE_SIZE + " and "
                            + MAX_MAX_MESSAGE_SIZE + " bytes", 400);
        }
        return parsed;
    }

    /**
     * Enforce what AWS asks of a topic carrying payloads above 256 KiB: at most 100
     * subscriptions, every one of them Amazon SQS, Amazon Data Firehose or Lambda. Pending
     * confirmations count towards both. Only the protocol half is also checked on Subscribe --
     * AWS lets the count drift past 100 once the attribute is already raised, and catches it
     * the next time the attribute is set.
     */
    private void requireLargePayloadSubscriptions(String topicArn, String region) {
        List<Subscription> subs = subscriptionsByTopic(topicArn, region);
        for (Subscription sub : subs) {
            requireLargePayloadProtocol(sub.getProtocol());
        }
        if (subs.size() > LARGE_PAYLOAD_SUBSCRIPTION_LIMIT) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: A topic with " + MAXIMUM_MESSAGE_SIZE + " greater than "
                            + DEFAULT_MAX_MESSAGE_SIZE + " bytes supports a maximum of "
                            + LARGE_PAYLOAD_SUBSCRIPTION_LIMIT + " subscriptions", 400);
        }
    }

    private static void requireLargePayloadProtocol(String protocol) {
        if (protocol != null && LARGE_PAYLOAD_PROTOCOLS.contains(protocol)) {
            return;
        }
        throw new AwsException("InvalidParameter",
                "Invalid parameter: " + MAXIMUM_MESSAGE_SIZE + " greater than "
                        + DEFAULT_MAX_MESSAGE_SIZE
                        + " bytes is not supported for the following protocol: ["
                        + protocol + "]", 400);
    }

    /** The topic's configured {@code MaximumMessageSize}, or the AWS default when unset. */
    private int topicMaxMessageSize(String topicArn, String region) {
        return topicStore.get(topicKey(region, topicArn))
                .map(SnsService::maxMessageSize)
                .orElse(DEFAULT_MAX_MESSAGE_SIZE);
    }

    /**
     * The read path is deliberately more forgiving than {@link #validateMaximumMessageSize}: a
     * topic persisted before the attribute was known holds whatever the old generic setter
     * accepted, and an out-of-range value there is as unusable as a nonnumeric one. Above the
     * AWS ceiling it would wave a publish past the limit AWS enforces; at zero or below it
     * would reject every publish and silently gate subscriptions. Both fall back to the
     * default rather than being honoured.
     */
    private static int maxMessageSize(Topic topic) {
        String value = topic.getAttributes().get(MAXIMUM_MESSAGE_SIZE);
        if (value == null) {
            return DEFAULT_MAX_MESSAGE_SIZE;
        }
        try {
            int parsed = Integer.parseInt(value);
            if (parsed >= MIN_MAX_MESSAGE_SIZE && parsed <= MAX_MAX_MESSAGE_SIZE) {
                return parsed;
            }
        } catch (NumberFormatException ignored) {
            // Not a number at all: same treatment as out of range, handled below.
        }
        return DEFAULT_MAX_MESSAGE_SIZE;
    }

    private static void requireWithinMaxMessageSize(int payloadSize, int maxMessageSize) {
        if (payloadSize > maxMessageSize) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Message too long", 400);
        }
    }

    public Subscription subscribe(String topicArn, String protocol, String endpoint, String region,
                                  Map<String, String> attributes) {
        return subscribeWithStatus(topicArn, protocol, endpoint, region, attributes).subscription();
    }

    public record SubscriptionCreation(Subscription subscription, boolean created) {
    }

    public SubscriptionCreation subscribeWithStatus(String topicArn, String protocol,
                                                    String endpoint, String region,
                                                    Map<String, String> attributes) {
        if (findTopic(topicArn, region).isEmpty() && !ensureControlTowerManagedTopic(topicArn, region)) {
            throw new AwsException("NotFound", "Topic does not exist.", 404);
        }
        String subscriber = regionResolver.getAccountId();
        requireEndpointOfSubscriber(protocol, endpoint, subscriber, topicArn, attributes);
        // A subscription belongs to the topic, so it is stored with the topic's account, where the
        // topic's own fan-out looks for it, whichever account asked to subscribe.
        return asTopicOwner(topicArn,
                () -> subscribeToTopic(topicArn, protocol, endpoint, region, attributes, subscriber));
    }

    private void requireEndpointOfSubscriber(String protocol, String endpoint, String subscriber, String topicArn,
                                             Map<String, String> attributes) {
        String topicOwner = AwsArnUtils.accountOrDefault(topicArn, subscriber);
        requireDeadLetterQueueOf(subscriber, attributes == null ? null : attributes.get(SUBSCRIPTION_REDRIVE_POLICY),
                topicOwner);
        if (subscriber.equals(topicOwner)) {
            return;
        }
        String endpointOwner = protocol == null || endpoint == null ? subscriber : endpointAccount(protocol, endpoint, topicOwner);
        // A queue of another account is subscribed pending its owner's confirmation; the other
        // ARN-addressed endpoints cannot confirm, so they stay refused.
        boolean endpointForeign = protocol != null && endpoint != null
                && ARN_ENDPOINT_PROTOCOLS.contains(protocol)
                && (endpointOwner == null
                    || (!subscriber.equals(endpointOwner) && !"sqs".equals(protocol)));
        if (endpointForeign) {
            throw new AwsException("AuthorizationError",
                    "Not authorized to subscribe an endpoint of another account to this topic.", 403);
        }
    }

    /** A dead-letter queue is written to without its owner's consent, so it must be the subscription owner's own. */
    private void requireDeadLetterQueueOf(String owner, String redrivePolicy, String topicOwner) {
        String deadLetterArn = deadLetterTargetArn(redrivePolicy, "subscription");
        if (deadLetterArn != null && !owner.equals(queueAccount(deadLetterArn, topicOwner))) {
            throw new AwsException("AuthorizationError",
                    "Not authorized to use a dead-letter queue of another account.", 403);
        }
    }

    /**
     * The account an endpoint delivers into. A queue is read exactly as delivery reads it: its URL is
     * rebuilt as delivery does, and SQS names the account from that URL's last two path segments, so an
     * ARN or URL cannot claim one account for the consent check and reach another at delivery.
     */
    private String endpointAccount(String protocol, String endpoint, String topicOwner) {
        if (!"sqs".equals(protocol)) {
            return AwsArnUtils.isArn(endpoint) ? AwsArnUtils.parse(endpoint).accountId() : null;
        }
        return queueAccount(endpoint, topicOwner);
    }

    /** A bare queue name is completed in the topic owner's account, the account the fan-out runs as. */
    private String queueAccount(String queueEndpoint, String defaultAccount) {
        // A value with a colon that is neither an ARN nor a URL names no queue.
        if (queueEndpoint == null
                || (queueEndpoint.contains(":") && !queueEndpoint.contains("://") && !AwsArnUtils.isArn(queueEndpoint))) {
            return null;
        }
        String url = sqsArnToUrl(queueEndpoint);
        if (!url.contains("://")) {
            url = baseUrl + "/" + defaultAccount + "/" + url;
        }
        return SqsService.queueAccount(url);
    }

    private SubscriptionCreation subscribeToTopic(String topicArn, String protocol, String endpoint, String region,
                                                  Map<String, String> attributes, String subscriber) {
        if (protocol == null || protocol.isBlank()) {
            throw new AwsException("InvalidParameter", "Protocol is required.", 400);
        }
        if (("http".equals(protocol) && endpoint != null && !endpoint.startsWith("http://"))
                || ("https".equals(protocol) && endpoint != null && !endpoint.startsWith("https://"))) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Endpoint scheme does not match protocol '" + protocol + "'.", 400);
        }
        if ("http".equals(protocol) || "https".equals(protocol)) {
            requireDeliverableEndpoint(endpoint);
        }
        if ("firehose".equals(protocol)) {
            requireFirehoseRoleArn(attributes == null ? null : attributes.get(SUBSCRIPTION_ROLE_ARN));
        }
        if (topicMaxMessageSize(topicArn, region) > DEFAULT_MAX_MESSAGE_SIZE) {
            requireLargePayloadProtocol(protocol);
        }

        String queueOwner = "sqs".equals(protocol) && endpoint != null
                ? endpointAccount(protocol, endpoint, AwsArnUtils.accountOrDefault(topicArn, subscriber)) : null;
        boolean foreignQueue = queueOwner != null && !subscriber.equals(queueOwner);
        Subscription subscription;
        synchronized (this) {
            if (topicStore.get(topicKey(region, topicArn)).isEmpty()) {
                throw new AwsException("NotFound", "Topic does not exist.", 404);
            }
            validateFilterMatchTypes(attributes == null ? null : attributes.get("FilterPolicy"), "Attributes");
            for (Subscription existing : subscriptionsByTopic(topicArn, region)) {
                if (protocol.equals(existing.getProtocol())
                        && Objects.equals(endpoint, existing.getEndpoint())) {
                    requireMatchingSubscriptionAttributes(existing, attributes);
                    return new SubscriptionCreation(existing, false);
                }
            }

            String subscriptionArn = topicArn + ":" + UUID.randomUUID().toString();
            subscription = new Subscription(subscriptionArn, topicArn, protocol, endpoint, subscriber);
            subscription.setAccountId(regionResolver.getAccountId());
            if (attributes != null) subscription.getAttributes().putAll(attributes);

            if (PENDING_CONFIRMATION_PROTOCOLS.contains(protocol) || foreignQueue) {
                String token = UUID.randomUUID().toString().replace("-", "")
                        + UUID.randomUUID().toString().replace("-", "");
                subscription.getAttributes().put("PendingConfirmation", "true");
                subscription.getAttributes().put("ConfirmationToken", token);
                LOG.infov("Subscription pending confirmation for {0} ({1}) to topic {2} in {3}",
                        endpoint, protocol, topicArn, region);
            }

            subscriptionStore.put(subKey(region, subscriptionArn), subscription);
        }
        if (attributes == null || attributes.isEmpty()) {
            LOG.infov("Subscribed {0} ({1}) to topic {2} in {3}", endpoint, protocol, topicArn, region);
        } else {
            LOG.infov("Subscribed {0} ({1}) to topic {2} in {3} with attributes: {4}", endpoint, protocol, topicArn, region, attributes);
        }

        if (("http".equals(protocol) || "https".equals(protocol)) && endpoint != null) {
            sendSubscriptionConfirmation(subscription, topicArn, region);
        }
        if (foreignQueue) {
            sendQueueSubscriptionConfirmation(subscription, topicArn, region);
        }

        return new SubscriptionCreation(subscription, true);
    }

    private boolean ensureControlTowerManagedTopic(String topicArn, String region) {
        String expectedArn = regionResolver.buildArn(
                "sns", region, CONTROL_TOWER_AGGREGATE_SECURITY_TOPIC);
        if (!expectedArn.equals(topicArn)) {
            return false;
        }
        createTopic(CONTROL_TOWER_AGGREGATE_SECURITY_TOPIC, Map.of(), Map.of(), region);
        return true;
    }

    public String confirmSubscription(String topicArn, String token, String region) {
        if (findTopic(topicArn, region).isEmpty()) {
            throw new AwsException("NotFound", "Topic does not exist.", 404);
        }
        return asTopicOwner(topicArn, () -> confirmOnTopic(topicArn, token, region));
    }

    private String confirmOnTopic(String topicArn, String token, String region) {
        // Held with topic deletion so a confirmation cannot write a subscription back after its topic is gone.
        synchronized (this) {
            for (Subscription sub : subscriptionsByTopic(topicArn, region)) {
                if (token.equals(sub.getAttributes().get("ConfirmationToken"))) {
                    sub.getAttributes().put("PendingConfirmation", "false");
                    sub.getAttributes().remove("ConfirmationToken");
                    subscriptionStore.put(subKey(region, sub.getSubscriptionArn()), sub);
                    LOG.infov("Confirmed subscription {0} for topic {1}", sub.getSubscriptionArn(), topicArn);
                    return sub.getSubscriptionArn();
                }
            }
        }
        throw new AwsException("AuthorizationError", "Token is invalid for this topic.", 403);
    }

    public void unsubscribe(String subscriptionArn, String region) {
        asSubscriptionHolder(subscriptionArn, region, () -> {
            removeSubscription(subscriptionArn, region);
            return null;
        });
    }

    /**
     * A subscription lives in its topic's account, but the account that subscribed owns it and must be
     * able to manage it. Runs the action in the topic's account when the caller is that subscription's owner.
     */
    private <T> T asSubscriptionHolder(String subscriptionArn, String region, Supplier<T> action) {
        String caller = regionResolver.getAccountId();
        String topicOwner = AwsArnUtils.accountOrDefault(subscriptionArn, caller);
        if (topicOwner == null || topicOwner.equals(caller)) {
            return action.get();
        }
        boolean ownedByCaller = RequestScopes.callAs(topicOwner, () -> subscriptionStore
                .get(subKey(region, subscriptionArn))
                .map(sub -> caller.equals(sub.getOwner()))
                .orElse(false));
        return ownedByCaller ? RequestScopes.callAs(topicOwner, action) : action.get();
    }

    private void removeSubscription(String subscriptionArn, String region) {
        String key = subKey(region, subscriptionArn);
        if (subscriptionStore.get(key).isEmpty()) {
            throw new AwsException("NotFound", "Subscription does not exist.", 404);
        }
        subscriptionStore.delete(key);
        cancelPendingRetries(Set.of(subscriptionArn));
        LOG.infov("Unsubscribed: {0}", subscriptionArn);
    }

    public List<Subscription> listSubscriptions(String region) {
        String prefix = "sub::" + region + "::";
        return subscriptionStore.scan(k -> k.startsWith(prefix));
    }

    public PaginatedResult<Subscription> listSubscriptions(String nextToken, String region) {
        return pageOfList(listSubscriptions(region), Subscription::getSubscriptionArn, nextToken, "subscriptions");
    }

    public List<Subscription> listSubscriptionsByTopic(String topicArn, String region) {
        return asTopicOwner(topicArn, () -> subscriptionsByTopic(topicArn, region));
    }

    public PaginatedResult<Subscription> listSubscriptionsByTopic(String topicArn, String nextToken, String region) {
        if (topicArn != null && findTopic(topicArn, region).isEmpty()) {
            throw new AwsException("NotFound", "Topic does not exist.", 404);
        }
        return pageOfList(asTopicOwner(topicArn, () -> subscriptionsByTopic(topicArn, region)),
                Subscription::getSubscriptionArn, nextToken, "subscriptions:" + topicArn);
    }

    private static <T> PaginatedResult<T> pageOfList(List<T> all, Function<T, String> cursorOf, String nextToken,
                                                     String namespace) {
        return Pagination.paginate(all, cursorOf, PAGE_SIZE, nextToken, namespace,
                token -> new AwsException("InvalidParameter", "Invalid parameter: NextToken", 400));
    }

    // Since this method is called by S3 and EventBridge, this doesn't need "phoneNumber" parameter.
    public String publish(String topicArn, String targetArn, String message,
                          String subject, String region) {
        return publish(topicArn, targetArn, null, message, subject, null, null, null, region);
    }

    public String publish(String topicArn, String targetArn, String phoneNumber, String message,
                          String subject, Map<String, MessageAttributeValue> messageAttributes, String region) {
        return publish(topicArn, targetArn, phoneNumber, message, subject, messageAttributes, null, null, region);
    }

    public String publish(String topicArn, String targetArn, String phoneNumber, String message,
                          String subject, Map<String, MessageAttributeValue> messageAttributes,
                          String messageGroupId, String messageDeduplicationId, String region) {
        return publish(topicArn, targetArn, phoneNumber, message, subject, null,
                messageAttributes, messageGroupId, messageDeduplicationId, region);
    }

    public String publish(String topicArn, String targetArn, String phoneNumber, String message,
                          String subject, String messageStructure,
                          Map<String, MessageAttributeValue> messageAttributes,
                          String messageGroupId, String messageDeduplicationId, String region) {
        if (topicArn == null && targetArn == null && phoneNumber == null) {
            throw new AwsException("InvalidParameter", "TopicArn or TargetArn is required.", 400);
        }
        SnsPublishChecks.requireMembers(message, messageAttributes);
        int payloadSize = computePublishSize(message.getBytes(StandardCharsets.UTF_8).length, messageAttributes);

        if (phoneNumber != null) {
            requirePublishablePhoneNumber(phoneNumber);
        }
        SnsPublishChecks.rejectSurrogates(messageAttributes);
        if (phoneNumber != null) {
            checkContent(message, subject, messageAttributes);
            requireWithinMaxMessageSize(payloadSize, DEFAULT_MAX_MESSAGE_SIZE);
            return recordSms(phoneNumber, message, subject, region);
        }

        String effectiveArn = topicArn != null ? topicArn : targetArn;
        if (isEndpointArn(effectiveArn)) {
            return publishToEndpoint(effectiveArn, message, subject, messageStructure,
                    messageAttributes, payloadSize, region);
        }
        if (isPlatformApplicationArn(effectiveArn)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: TargetArn Reason: Cannot publish directly to a platform application ARN.",
                    400);
        }

        Topic topic = findTopic(effectiveArn, region)
                .orElseThrow(() -> new AwsException("NotFound", "Topic does not exist.", 404));
        return asTopicOwner(effectiveArn, () -> publishToTopic(topic, effectiveArn, payloadSize, message, subject,
                messageStructure, messageAttributes, messageGroupId, messageDeduplicationId, region));
    }

    private static void checkContent(String message, String subject,
                                     Map<String, MessageAttributeValue> messageAttributes) {
        SnsPublishChecks.checkAttributes(messageAttributes);
        SnsPublishChecks.checkEmptyMessage(message);
        SnsPublishChecks.checkSubject(subject);
    }

    /**
     * Runs {@code work} as the account that owns the topic {@code topicArn} names. A request may name another
     * account's topic, as the actions the Amazon SNS developer guide's "Valid Amazon SNS policy actions" table says a
     * topic policy grants do ("the AWS account 1111-2222-3333 will have permission to publish messages to the topic"
     * of 444455556666, its "Grant AWS account access to a topic"), and SNS acts on that topic for it: a publish's
     * fan-out is made on the owner's behalf, and the topic, its subscriptions and its tags are the owner's, so every
     * account-scoped lookup the work makes must see the owner, not the caller.
     */
    private <T> T asTopicOwner(String topicArn, Supplier<T> work) {
        String owner = AwsArnUtils.accountOrDefault(topicArn, regionResolver.getAccountId());
        if (owner == null || owner.equals(regionResolver.getAccountId())) {
            return work.get();
        }
        return RequestScopes.callAs(owner, work);
    }

    /** {@link #asTopicOwner} for work that returns nothing. */
    private void runAsTopicOwner(String topicArn, Runnable work) {
        asTopicOwner(topicArn, () -> {
            work.run();
            return null;
        });
    }

    private String publishToTopic(Topic topic, String effectiveArn, int payloadSize, String message,
                                  String subject, String messageStructure,
                                  Map<String, MessageAttributeValue> messageAttributes,
                                  String messageGroupId, String messageDeduplicationId, String region) {
        checkContent(message, subject, messageAttributes);
        validateTopicMessageStructure(message, messageStructure);

        boolean isFifo = "true".equals(topic.getAttributes().get(FIFO_TOPIC));
        boolean contentBased = "true".equals(topic.getAttributes().get("ContentBasedDeduplication"));
        SnsPublishChecks.checkGroupAndDeduplication(isFifo, contentBased, messageGroupId, messageDeduplicationId);
        requireWithinMaxMessageSize(payloadSize, maxMessageSize(topic));

        String dedupId = deduplicationId(message, messageDeduplicationId, isFifo && contentBased);
        if (isFifo && isDuplicate(effectiveArn, messageGroupId, dedupId, isGroupScopedDeduplication(topic))) {
            LOG.debugv("FIFO dedup: skipping duplicate for topic {0}, dedupId {1}", effectiveArn, dedupId);
            return UUID.randomUUID().toString();
        }

        String messageId = UUID.randomUUID().toString();
        Notification notification = new Notification(messageId,
                MESSAGE_TIMESTAMP.format(Instant.now()), signatureVersion(topic), new HashMap<>());
        JsonNode parsedBody = null;
        boolean bodyParseAttempted = false;
        for (Subscription sub : subscriptionsByTopic(effectiveArn, region)) {
            if ("true".equals(sub.getAttributes().get("PendingConfirmation"))) {
                LOG.debugv("Skipping delivery to pending subscription {0}", sub.getSubscriptionArn());
                continue;
            }
            if (!bodyParseAttempted && isMessageBodyScope(sub)) {
                parsedBody = tryParseBody(message);
                bodyParseAttempted = true;
            }
            if (!matchesFilterPolicy(sub, parsedBody, messageAttributes)) {
                continue;
            }
            deliverMessage(sub, message, subject, messageAttributes, notification, effectiveArn, messageGroupId, dedupId,
                    messageStructure);
        }
        LOG.debugv("Published message {0} to topic {1}", messageId, effectiveArn);
        return messageId;
    }

    private static String deduplicationId(String message, String requestedId, boolean contentBased) {
        boolean requested = requestedId != null && !requestedId.isEmpty();
        return contentBased && !requested ? Digests.sha256Hex(message) : requestedId;
    }

    // --- Mobile push (iOS / Android) ---

    public PlatformApplication createPlatformApplication(String name, String platform,
                                                          Map<String, String> attributes, String region) {
        if (name == null || name.isBlank()) {
            throw new AwsException("InvalidParameter", "Name is required.", 400);
        }
        if (!PLATFORM_APP_NAME_PATTERN.matcher(name).matches()) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Name Reason: must be made up of only uppercase and"
                            + " lowercase ASCII letters, numbers, underscores, hyphens, and"
                            + " periods, and must be between 1 and 256 characters long.",
                    400);
        }
        if (platform == null || !SUPPORTED_PUSH_PLATFORMS.contains(platform)) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Platform Reason: Floci mocks only APNS, APNS_SANDBOX, GCM, and FCM.",
                    400);
        }
        String arn = platformApplicationArn(region, platform, name);
        String key = platformAppKey(region, arn);

        PlatformApplication existing = platformAppStore.get(key).orElse(null);
        if (existing != null) return existing;

        PlatformApplication app = new PlatformApplication(name, arn, platform);
        if (attributes != null) app.getAttributes().putAll(attributes);
        platformAppStore.put(key, app);
        LOG.infov("Created SNS platform application: {0} ({1}) in {2}", name, platform, region);
        return app;
    }

    public void deletePlatformApplication(String arn, String region) {
        String key = platformAppKey(region, arn);
        if (platformAppStore.get(key).isEmpty()) {
            return; // AWS treats DeletePlatformApplication as idempotent
        }
        String endpointPrefix = "endpoint::" + region + "::";
        List<String> toDelete = new ArrayList<>();
        for (String endpointKey : platformEndpointStore.keys()) {
            if (!endpointKey.startsWith(endpointPrefix)) continue;
            platformEndpointStore.get(endpointKey).ifPresent(ep -> {
                if (arn.equals(ep.getPlatformApplicationArn())) toDelete.add(endpointKey);
            });
        }
        toDelete.forEach(platformEndpointStore::delete);
        platformAppStore.delete(key);
        LOG.infov("Deleted SNS platform application: {0}", arn);
    }

    public Map<String, String> getPlatformApplicationAttributes(String arn, String region) {
        String key = platformAppKey(region, arn);
        PlatformApplication app = platformAppStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound",
                        "PlatformApplication does not exist.", 404));
        return new LinkedHashMap<>(app.getAttributes());
    }

    public void setPlatformApplicationAttributes(String arn, Map<String, String> attributes, String region) {
        String key = platformAppKey(region, arn);
        PlatformApplication app = platformAppStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound",
                        "PlatformApplication does not exist.", 404));
        if (attributes != null) app.getAttributes().putAll(attributes);
        platformAppStore.put(key, app);
    }

    public List<PlatformApplication> listPlatformApplications(String region) {
        String prefix = "app::" + region + "::";
        return platformAppStore.scan(k -> k.startsWith(prefix));
    }

    public PlatformEndpoint createPlatformEndpoint(String platformApplicationArn, String token,
                                                   String customUserData, Map<String, String> attributes,
                                                   String region) {
        if (token == null || token.isBlank()) {
            throw new AwsException("InvalidParameter", "Token is required.", 400);
        }
        String appKey = platformAppKey(region, platformApplicationArn);
        PlatformApplication app = platformAppStore.get(appKey)
                .orElseThrow(() -> new AwsException("NotFound",
                        "PlatformApplication does not exist.", 404));
        if ("false".equalsIgnoreCase(app.getAttributes().get("Enabled"))) {
            throw new AwsException("PlatformApplicationDisabled",
                    "Platform application is disabled.", 400);
        }

        String endpointPrefix = "endpoint::" + region + "::";
        for (String key : platformEndpointStore.keys()) {
            if (!key.startsWith(endpointPrefix)) continue;
            PlatformEndpoint existing = platformEndpointStore.get(key).orElse(null);
            if (existing == null) continue;
            if (!platformApplicationArn.equals(existing.getPlatformApplicationArn())) continue;
            if (!token.equals(existing.getToken())) continue;
            // AWS idempotency: same token + same attributes -> return existing; otherwise reject.
            String existingUserData = existing.getAttributes().getOrDefault("CustomUserData", "");
            String newUserData = customUserData != null ? customUserData : "";
            boolean sameAttrs = existingUserData.equals(newUserData)
                    && (attributes == null || matchesExistingAttributes(existing, attributes));
            if (sameAttrs) return existing;
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Token Reason: Endpoint " + existing.getArn()
                            + " already exists with the same Token, but different attributes.",
                    400);
        }

        String endpointArn = platformEndpointArn(region, app.getPlatform(), app.getName());
        PlatformEndpoint endpoint = new PlatformEndpoint(endpointArn, platformApplicationArn, token);
        if (customUserData != null) endpoint.getAttributes().put("CustomUserData", customUserData);
        if (attributes != null) endpoint.getAttributes().putAll(attributes);
        if (isExpiredSentinelToken(token)) {
            // Fast-path for tests: the token is "already expired" — AWS would normally only
            // mark Enabled=false after an async APNS/FCM failure; Floci does it on create.
            endpoint.getAttributes().put("Enabled", "false");
            LOG.infov("Endpoint {0} created with Enabled=false (token matches expired sentinel)", endpointArn);
        }
        platformEndpointStore.put(endpointKey(region, endpointArn), endpoint);
        LOG.infov("Created SNS platform endpoint: {0} for application {1}", endpointArn, platformApplicationArn);
        return endpoint;
    }

    public void deleteEndpoint(String endpointArn, String region) {
        // AWS treats DeleteEndpoint as idempotent — no error if missing.
        platformEndpointStore.delete(endpointKey(region, endpointArn));
        LOG.infov("Deleted SNS platform endpoint: {0}", endpointArn);
    }

    public Map<String, String> getEndpointAttributes(String endpointArn, String region) {
        PlatformEndpoint endpoint = platformEndpointStore.get(endpointKey(region, endpointArn))
                .orElseThrow(() -> new AwsException("NotFound", "Endpoint does not exist.", 404));
        return new LinkedHashMap<>(endpoint.getAttributes());
    }

    public void setEndpointAttributes(String endpointArn, Map<String, String> attributes, String region) {
        String key = endpointKey(region, endpointArn);
        PlatformEndpoint endpoint = platformEndpointStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound", "Endpoint does not exist.", 404));
        if (attributes != null) {
            endpoint.getAttributes().putAll(attributes);
            String newToken = attributes.get("Token");
            if (newToken != null) endpoint.setToken(newToken);
        }
        platformEndpointStore.put(key, endpoint);
    }

    public List<PlatformEndpoint> listEndpointsByPlatformApplication(String platformApplicationArn, String region) {
        String prefix = "endpoint::" + region + "::";
        List<PlatformEndpoint> result = new ArrayList<>();
        for (String key : platformEndpointStore.keys()) {
            if (!key.startsWith(prefix)) continue;
            platformEndpointStore.get(key).ifPresent(ep -> {
                if (platformApplicationArn.equals(ep.getPlatformApplicationArn())) result.add(ep);
            });
        }
        return result;
    }

    /** Returns the most recent captured pushes (newest first), optionally filtered by endpoint ARN. */
    public List<PushNotification> peekPushNotifications(String endpointArn) {
        List<PushNotification> out = new ArrayList<>();
        for (PushNotification p : pushCapture) {
            if (endpointArn != null && !endpointArn.equals(p.endpointArn())) continue;
            out.add(p);
        }
        return out;
    }

    public void clearPushNotifications() {
        pushCapture.clear();
    }

    private String publishToEndpoint(String endpointArn, String message, String subject,
                                     String messageStructure,
                                     Map<String, MessageAttributeValue> messageAttributes,
                                     int payloadSize, String region) {
        PlatformEndpoint endpoint = platformEndpointStore.get(endpointKey(region, endpointArn))
                .orElseThrow(() -> new AwsException("NotFound", "Endpoint does not exist.", 404));
        if (!"true".equalsIgnoreCase(endpoint.getAttributes().getOrDefault("Enabled", "true"))) {
            throw new AwsException("EndpointDisabled",
                    "Endpoint " + endpointArn + " disabled", 400);
        }
        PlatformApplication app = platformAppStore.get(platformAppKey(region, endpoint.getPlatformApplicationArn()))
                .orElseThrow(() -> new AwsException("NotFound",
                        "PlatformApplication does not exist.", 404));
        if ("false".equalsIgnoreCase(app.getAttributes().get("Enabled"))) {
            throw new AwsException("PlatformApplicationDisabled",
                    "Platform application is disabled.", 400);
        }
        checkContent(message, subject, messageAttributes);
        requireWithinMaxMessageSize(payloadSize, DEFAULT_MAX_MESSAGE_SIZE);
        return capturePushForEndpoint(endpoint, app, message, subject, messageStructure, messageAttributes);
    }

    /**
     * Resolves the platform payload and records a captured push for the given endpoint/app.
     * Shared by direct-to-endpoint {@code Publish} and topic fan-out to {@code application}
     * subscriptions, so broadcast pushes surface identically via the retrospection API.
     */
    private String capturePushForEndpoint(PlatformEndpoint endpoint, PlatformApplication app,
                                          String message, String subject, String messageStructure,
                                          Map<String, MessageAttributeValue> messageAttributes) {
        String payload = resolveProtocolPayload(app.getPlatform(), message, messageStructure);
        String messageId = UUID.randomUUID().toString();
        recordPushNotification(new PushNotification(
                endpoint.getArn(), app.getArn(), app.getPlatform(), endpoint.getToken(),
                payload, subject, messageAttributes, messageId, Instant.now()));
        LOG.debugv("Captured push notification {0} -> {1} ({2})", messageId, endpoint.getArn(), app.getPlatform());
        return messageId;
    }

    /**
     * Resolves the payload SNS would forward to a given delivery target.
     * If {@code messageStructure="json"}, pick the target-specific key from the JSON envelope,
     * falling back to {@code default}. The key is the push platform for mobile endpoints
     * ({@code APNS}, {@code APNS_SANDBOX}, {@code GCM}, {@code FCM}) and the subscription
     * protocol for every other subscriber ({@code sqs}, {@code lambda}, {@code http},
     * {@code https}, {@code email}, {@code email-json}, {@code sms}).
     * Otherwise return the raw message.
     */
    private String resolveProtocolPayload(String protocol, String message, String messageStructure) {
        if (!"json".equals(messageStructure)) {
            return message;
        }
        Map<String, String> entries = SnsStructuredMessage.read(objectMapper, message);
        String payload = entries.get(protocol);
        if (payload == null) {
            payload = entries.get("default");
        }
        if (payload == null) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Message Reason: Messages must have a '" + protocol
                            + "' or 'default' key.",
                    400);
        }
        return payload;
    }

    private void validateTopicMessageStructure(String message, String messageStructure) {
        if (!"json".equalsIgnoreCase(messageStructure)) {
            return;
        }
        if (!SnsStructuredMessage.read(objectMapper, message).containsKey("default")) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Message Structure - No default entry in JSON message body", 400);
        }
    }

    private void recordPushNotification(PushNotification notification) {
        pushCapture.addFirst(notification);
        while (pushCapture.size() > PUSH_CAPTURE_LIMIT) {
            pushCapture.pollLast();
        }
    }

    private boolean matchesExistingAttributes(PlatformEndpoint existing, Map<String, String> requested) {
        for (Map.Entry<String, String> entry : requested.entrySet()) {
            String existingValue = existing.getAttributes().get(entry.getKey());
            if (existingValue == null) {
                if (entry.getValue() != null && !entry.getValue().isEmpty()) return false;
            } else if (!existingValue.equals(entry.getValue())) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExpiredSentinelToken(String token) {
        return token != null && token.toUpperCase(Locale.ROOT).contains("EXPIRED");
    }

    private static boolean isEndpointArn(String arn) {
        return arn != null && arn.contains(":endpoint/");
    }

    private static boolean isPlatformApplicationArn(String arn) {
        return arn != null && arn.contains(":app/");
    }

    private String platformApplicationArn(String region, String platform, String name) {
        return regionResolver.buildArn("sns", region, "app/" + platform + "/" + name);
    }

    private String platformEndpointArn(String region, String platform, String appName) {
        return regionResolver.buildArn("sns", region,
                "endpoint/" + platform + "/" + appName + "/" + UUID.randomUUID());
    }

    private static String platformAppKey(String region, String arn) {
        return "app::" + region + "::" + arn;
    }

    private static String endpointKey(String region, String arn) {
        return "endpoint::" + region + "::" + arn;
    }

    private static void requireMatchingSubscriptionAttributes(Subscription existing, Map<String, String> requested) {
        if (requested == null) {
            return;
        }
        for (String attribute : List.of("RawMessageDelivery", "FilterPolicy")) {
            if (!requested.containsKey(attribute)) {
                continue;
            }
            String defaultValue = "RawMessageDelivery".equals(attribute) ? "false" : "{}";
            String current = existing.getAttributes().getOrDefault(attribute, defaultValue);
            String desired = requested.get(attribute);
            if ("FilterPolicy".equals(attribute)) {
                current = current == null || current.isEmpty() ? defaultValue : current;
                desired = desired != null && desired.isEmpty() ? defaultValue : desired;
            }
            if (!Objects.equals(current, desired)) {
                throw new AwsException("InvalidParameter",
                        "Invalid parameter: Attributes Reason: Subscription already exists with different attributes", 400);
            }
        }
    }

    public Map<String, String> getSubscriptionAttributes(String subscriptionArn, String region) {
        return asSubscriptionHolder(subscriptionArn, region, () -> subscriptionAttributes(subscriptionArn, region));
    }

    private Map<String, String> subscriptionAttributes(String subscriptionArn, String region) {
        String key = subKey(region, subscriptionArn);
        Subscription sub = subscriptionStore.get(key)
                .orElseThrow(() -> new AwsException("NotFound", "Subscription does not exist.", 404));
        LinkedHashMap<String, String> attrs = new LinkedHashMap<>(sub.getAttributes());
        attrs.put("SubscriptionArn", sub.getSubscriptionArn());
        attrs.put("TopicArn", sub.getTopicArn());
        attrs.put("Protocol", sub.getProtocol());
        attrs.put("Endpoint", sub.getEndpoint() != null ? sub.getEndpoint() : "");
        attrs.put("Owner", sub.getOwner() != null ? sub.getOwner() : "");
        attrs.put("RawMessageDelivery", attrs.getOrDefault("RawMessageDelivery", "false"));
        attrs.putIfAbsent("PendingConfirmation", "false");
        attrs.putIfAbsent("ConfirmationWasAuthenticated", "false");
        // AWS reports FilterPolicyScope, stored or default, only alongside a filter policy.
        String filterPolicy = attrs.get("FilterPolicy");
        if (filterPolicy == null || filterPolicy.isEmpty()) {
            attrs.remove("FilterPolicyScope");
        } else {
            attrs.putIfAbsent("FilterPolicyScope", "MessageAttributes");
        }
        attrs.remove("ConfirmationToken");
        return attrs;
    }

    public void setSubscriptionAttribute(String subscriptionArn, String attributeName,
                                         String attributeValue, String region) {
        if (SUBSCRIPTION_REDRIVE_POLICY.equals(attributeName)) {
            String caller = regionResolver.getAccountId();
            String owner = RequestScopes.callAs(AwsArnUtils.accountOrDefault(subscriptionArn, caller),
                    () -> subscriptionStore.get(subKey(region, subscriptionArn)).map(Subscription::getOwner)
                            .orElse(caller));
            requireDeadLetterQueueOf(owner == null ? caller : owner, attributeValue,
                    AwsArnUtils.accountOrDefault(subscriptionArn, caller));
        }
        asSubscriptionHolder(subscriptionArn, region, () -> {
            updateSubscriptionAttribute(subscriptionArn, attributeName, attributeValue, region, true);
            return null;
        });
    }

    /**
     * Restores a filter captured from a live subscription by CloudFormation before an update.
     * A policy persisted by older releases may not pass the current write-time validation.
     * This is not an API entry point; ownership and locking are the same as for ordinary writes.
     */
    public void restoreSubscriptionFilterPolicy(String subscriptionArn, String policy, String region) {
        asSubscriptionHolder(subscriptionArn, region, () -> {
            updateSubscriptionAttribute(subscriptionArn, "FilterPolicy", policy, region, false);
            return null;
        });
    }

    private void updateSubscriptionAttribute(String subscriptionArn, String attributeName,
                                             String attributeValue, String region, boolean validatePolicy) {
        if (attributeName == null || attributeName.isBlank()) {
            throw new AwsException("InvalidParameter", "AttributeName is required.", 400);
        }
        if (READ_ONLY_SUBSCRIPTION_ATTRIBUTES.contains(attributeName)) {
            throw new AwsException("InvalidParameter", "Invalid parameter: AttributeName", 400);
        }
        String key = subKey(region, subscriptionArn);
        // Held with topic deletion so an update cannot write a subscription back after its topic is gone.
        synchronized (this) {
            Subscription sub = subscriptionStore.get(key)
                    .orElseThrow(() -> new AwsException("NotFound", "Subscription does not exist.", 404));
            if ("firehose".equals(sub.getProtocol()) && SUBSCRIPTION_ROLE_ARN.equals(attributeName)) {
                requireFirehoseRoleArn(attributeValue);
            }
            if (validatePolicy && "FilterPolicy".equals(attributeName)) {
                validateFilterMatchTypes(attributeValue, "FilterPolicy");
            }
            sub.getAttributes().put(attributeName, attributeValue);
            subscriptionStore.put(key, sub);
        }
    }

    private static void requireFirehoseRoleArn(String roleArn) {
        if (roleArn == null || !IAM_ROLE_ARN.matcher(roleArn).matches()) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: SubscriptionRoleArn must be a valid IAM role ARN for firehose subscriptions.",
                    400);
        }
    }

    public record BatchPublishResult(List<String[]> successful, List<String[]> failed) {
    }

    public void checkBatchMembers(List<Map<String, Object>> entries) {
        SnsPublishChecks.requireBatchMembers(entries);
        for (Map<String, Object> entry : entries) {
            SnsPublishChecks.rejectSurrogates(SnsPublishChecks.attributesOf(entry));
        }
    }

    public BatchPublishResult publishBatch(String topicArn, List<Map<String, Object>> entries, String region) {
        checkBatchMembers(entries);
        Topic topic = findTopic(topicArn, region)
                .orElseThrow(() -> new AwsException("NotFound", "Topic does not exist.", 404));
        return asTopicOwner(topicArn, () -> publishBatchToTopic(topic, topicArn, entries, region));
    }

    private BatchPublishResult publishBatchToTopic(Topic topic, String topicArn, List<Map<String, Object>> entries,
                                                   String region) {
        SnsPublishChecks.checkBatchShape(entries);
        int batchSize = 0;
        for (Map<String, Object> entry : entries) {
            String message = (String) entry.get("Message");
            int entryMessageBytes = message.getBytes(StandardCharsets.UTF_8).length;
            batchSize += computePublishSize(entryMessageBytes, SnsPublishChecks.attributesOf(entry));
        }
        if (batchSize > maxMessageSize(topic)) {
            throw new AwsException("BatchRequestTooLong",
                    "The length of all the messages put together is more than the limit.", 400);
        }
        for (Map<String, Object> entry : entries) {
            SnsPublishChecks.checkAttributes(SnsPublishChecks.attributesOf(entry));
        }

        boolean isFifo = "true".equals(topic.getAttributes().get(FIFO_TOPIC));
        boolean contentBased = "true".equals(topic.getAttributes().get("ContentBasedDeduplication"));
        List<String[]> successful = new ArrayList<>();
        List<String[]> failed = new ArrayList<>();
        List<Map<String, Object>> accepted = new ArrayList<>();
        for (Map<String, Object> entry : entries) {
            try {
                String message = (String) entry.get("Message");
                SnsPublishChecks.checkEmptyMessage(message);
                SnsPublishChecks.checkSubject((String) entry.get("Subject"));
                validateTopicMessageStructure(message, (String) entry.get("MessageStructure"));
                SnsPublishChecks.checkGroupAndDeduplication(isFifo, contentBased,
                        (String) entry.get("MessageGroupId"), (String) entry.get("MessageDeduplicationId"));
                accepted.add(entry);
            } catch (AwsException e) {
                if (isFifo) {
                    throw e;
                }
                failed.add(new String[]{(String) entry.get("Id"), e.getErrorCode(), e.getMessage(), "true"});
            }
        }

        boolean groupScopedDedup = isGroupScopedDeduplication(topic);
        String timestamp = MESSAGE_TIMESTAMP.format(Instant.now());
        String version = signatureVersion(topic);
        List<Subscription> subscriptions = subscriptionsByTopic(topicArn, region);
        for (Map<String, Object> entry : accepted) {
            String id = (String) entry.get("Id");
            String message = (String) entry.get("Message");
            String subject = (String) entry.get("Subject");
            String messageStructure = (String) entry.get("MessageStructure");
            String messageGroupId = (String) entry.get("MessageGroupId");
            String messageDeduplicationId = deduplicationId(message, (String) entry.get("MessageDeduplicationId"),
                    isFifo && contentBased);
            if (isFifo && isDuplicate(topicArn, messageGroupId, messageDeduplicationId, groupScopedDedup)) {
                successful.add(new String[]{id, UUID.randomUUID().toString()});
                continue;
            }

            String messageId = UUID.randomUUID().toString();
            Notification notification = new Notification(messageId, timestamp, version, new HashMap<>());
            Map<String, MessageAttributeValue> attrs = SnsPublishChecks.attributesOf(entry);
            JsonNode parsedBody = null;
            boolean bodyParseAttempted = false;
            for (Subscription sub : subscriptions) {
                if ("true".equals(sub.getAttributes().get("PendingConfirmation"))) continue;
                if (!bodyParseAttempted && isMessageBodyScope(sub)) {
                    parsedBody = tryParseBody(message);
                    bodyParseAttempted = true;
                }
                if (!matchesFilterPolicy(sub, parsedBody, attrs)) continue;
                deliverMessage(sub, message, subject, attrs, notification, topicArn, messageGroupId, messageDeduplicationId,
                        messageStructure);
            }
            LOG.debugv("Batch published message {0} (id={1}) to {2}", messageId, id, topicArn);
            successful.add(new String[]{id, messageId});
        }
        return new BatchPublishResult(successful, failed);
    }

    /**
     * Gives the topic a new map holding its tags and {@code tags}. Tag calls run one at a time, so two of them never
     * lose one's tags, and a lookup reads one whole set. The topic is the one {@code resourceArn} names, in the account
     * that owns it ({@link #asTopicOwner}): the SNS API reference gives the member as "The ARN of the topic to which to
     * add tags", and an ARN names one resource "unambiguously across all of AWS" (IAM User Guide), never the caller's
     * topic of that name.
     */
    public synchronized void tagResource(String resourceArn, Map<String, String> tags, String region) {
        runAsTopicOwner(resourceArn, () -> {
            String key = topicKey(region, resourceArn);
            Topic topic = topicStore.get(key)
                    .orElseThrow(SnsResourceNotFoundException::new);
            if (tags != null) {
                Map<String, String> merged = new LinkedHashMap<>(topic.getTags());
                merged.putAll(tags);
                requireTagLimit(merged);
                topic.setTags(merged);
            }
            topicStore.put(key, topic);
        });
    }

    /** The TagLimitExceeded error of the SNS API reference: "Can't add more than 50 tags to a topic." */
    private static void requireTagLimit(Map<String, String> tags) {
        if (tags != null && tags.size() > MAX_TAGS_PER_TOPIC) {
            throw new AwsException("TagLimitExceeded", "Can't add more than 50 tags to a topic.", 400);
        }
    }

    /**
     * Gives the topic a new map without {@code tagKeys}, one tag call at a time, on the topic {@code resourceArn} names
     * ("The ARN of the topic from which to remove tags"), as {@link #tagResource}.
     */
    public synchronized void untagResource(String resourceArn, List<String> tagKeys, String region) {
        runAsTopicOwner(resourceArn, () -> {
            String key = topicKey(region, resourceArn);
            Topic topic = topicStore.get(key)
                    .orElseThrow(SnsResourceNotFoundException::new);
            if (tagKeys != null) {
                Map<String, String> remaining = new LinkedHashMap<>(topic.getTags());
                tagKeys.forEach(remaining::remove);
                topic.setTags(remaining);
            }
            topicStore.put(key, topic);
        });
    }

    /**
     * The tags of the topic whose ARN is {@code topicArn} in {@code account}, read in place under the key the handlers
     * read for the ARN's Region; none when there is no such topic.
     */
    Map<String, String> topicTagsInAccount(String account, String topicArn) {
        return AccountAwareStorageBackend.readInAccount(topicStore, account,
                        topicKey(AwsArnUtils.parse(topicArn).region(), topicArn))
                .map(Topic::getTags).orElse(Map.of());
    }

    public Map<String, String> listTagsForResource(String resourceArn, String region) {
        return asTopicOwner(resourceArn, () -> new LinkedHashMap<>(topicStore.get(topicKey(region, resourceArn))
                .orElseThrow(SnsResourceNotFoundException::new).getTags()));
    }

    @Override
    public List<ExplorerResource> getResources() {
        List<ExplorerResource> resources = new ArrayList<>();
        for (Topic topic : topicStore.scan(k -> true)) {
            String arn = topic.getTopicArn();
            if (arn == null) {
                continue;
            }
            AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
            resources.add(new ExplorerResource(
                    arn, "sns:topic", "sns",
                    parsed.region(), parsed.accountId(),
                    topic.getCreatedAt() != null ? topic.getCreatedAt() : Instant.now(),
                    topic.getTags() != null ? topic.getTags() : Map.of()));
        }
        return resources;
    }

    @Override
    public Set<SupportedResourceType> getSupportedResourceTypes() {
        return Set.of(new SupportedResourceType("sns:topic", "sns", true));
    }

    /**
     * Evaluates whether a message satisfies the subscription's filter policy.
     * Returns {@code true} if no filter policy is set.
     * Returns {@code false} for malformed filter policies (fail closed).
     * <p>
     * {@code FilterPolicyScope=MessageAttributes} (default) evaluates the policy against
     * the message attribute map. {@code FilterPolicyScope=MessageBody} parses the message
     * body as JSON and evaluates the policy against the parsed tree (with nested-key
     * descent and type-aware matching). A body that is not valid JSON fails closed.
     * <p>
     * All keys in the policy must match (AND logic). Within each key's rule array,
     * any matching element is sufficient (OR logic).
     */
    private static boolean isMessageBodyScope(Subscription sub) {
        return "MessageBody".equals(
                sub.getAttributes().getOrDefault("FilterPolicyScope", "MessageAttributes"));
    }

    /**
     * Per AWS SNS docs, {@code exists:true} requires the key to have a non-null and
     * non-empty value. Empty strings, empty arrays, and empty objects do not count as
     * "exists". Numbers and booleans are always considered non-empty.
     */
    private static boolean isNonEmptyValue(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return false;
        }
        if (node.isString()) {
            return !JsonNodes.asText(node).isEmpty();
        }
        if (node.isContainer()) {
            return !node.isEmpty();
        }
        return true;
    }

    private JsonNode tryParseBody(String message) {
        if (message == null || message.isEmpty()) {
            return null;
        }
        try {
            return objectMapper.readTree(message);
        } catch (Exception e) {
            return null;
        }
    }

    boolean matchesFilterPolicy(Subscription sub, JsonNode parsedBody,
                                Map<String, MessageAttributeValue> messageAttributes) {
        String filterPolicyJson = sub.getAttributes().get("FilterPolicy");
        if (filterPolicyJson == null || filterPolicyJson.isBlank()) {
            return true;
        }
        String scope = sub.getAttributes().getOrDefault("FilterPolicyScope", "MessageAttributes");
        try {
            JsonNode filterPolicy = objectMapper.readTree(filterPolicyJson);
            if (!filterPolicy.isObject()) {
                LOG.warnv("Invalid FilterPolicy (not a JSON object) for {0}", sub.getSubscriptionArn());
                return false;
            }
            if ("MessageBody".equals(scope)) {
                if (parsedBody == null) {
                    LOG.debugv("FilterPolicyScope=MessageBody but body is not valid JSON for {0}; not delivering",
                            sub.getSubscriptionArn());
                    return false;
                }
                return matchesBodyPolicy(filterPolicy, parsedBody);
            }
            return matchesAttributePolicy(filterPolicy,
                    messageAttributes != null ? messageAttributes : Map.of());
        } catch (Exception e) {
            LOG.warnv("Failed to parse filter policy for {0}: {1}", sub.getSubscriptionArn(), e.getMessage());
            return false;
        }
    }

    /**
     * Reject unknown match types before storing a policy. Property names are not match types:
     * descend into nested policy objects and real $or clauses, but inspect object members in
     * ordinary rule arrays. A nonempty policy must also parse as a JSON object.
     */
    private void validateFilterMatchTypes(String policyJson, String parameter) {
        if (policyJson == null || policyJson.isBlank()) {
            return;
        }
        JsonNode policy;
        try {
            policy = objectMapper.readTree(policyJson);
        } catch (JacksonException ignored) {
            throw invalidFilterPolicy(parameter, "failed to parse JSON.");
        }
        if (policy == null || !policy.isObject()) {
            throw invalidFilterPolicy(parameter, "Filter is not an object");
        }
        Deque<JsonNode> pending = new ArrayDeque<>();
        pending.add(policy);
        while (!pending.isEmpty()) {
            for (Map.Entry<String, JsonNode> entry : pending.removeFirst().properties()) {
                JsonNode value = entry.getValue();
                if (isOrOperator(entry.getKey(), value)) {
                    for (JsonNode clause : value) {
                        pending.addLast(clause);
                    }
                } else if (value.isObject()) {
                    pending.addLast(value);
                } else if (value.isArray()) {
                    for (JsonNode rule : value) {
                        if (rule.isObject()) {
                            for (String name : rule.propertyNames()) {
                                requireKnownMatchType(name, parameter);
                            }
                            JsonNode exclusion = rule.get("anything-but");
                            if (exclusion != null && exclusion.isObject()) {
                                for (String name : exclusion.propertyNames()) {
                                    if (!NESTED_EXCLUSION_MATCH_TYPES.contains(name)) {
                                        throw invalidFilterPolicy(parameter, "Unrecognized match type " + XmlBuilder.cleaned(name));
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private static void requireKnownMatchType(String name, String parameter) {
        if (!RESERVED_POLICY_KEYWORDS.contains(name) || "$or".equals(name)) {
            throw invalidFilterPolicy(parameter, "Unrecognized match type " + XmlBuilder.cleaned(name));
        }
    }

    private static AwsException invalidFilterPolicy(String parameter, String reason) {
        String prefix = "Attributes".equals(parameter) ? "Attributes Reason: FilterPolicy" : "FilterPolicy";
        return new AwsException("InvalidParameter", "Invalid parameter: " + prefix + ": " + reason, 400);
    }

    /**
     * Evaluates a filter policy object against a parsed JSON body. AWS matches a body policy on
     * dot-joined paths, so a dot in a policy key names a nested path: {@code {"a.b": [...]}} is the
     * rule {@code {"a": {"b": [...]}}}. A nested policy that meets an array matches when one element
     * satisfies all of it, however the policy spells its keys.
     */
    private boolean matchesBodyPolicy(JsonNode policy, JsonNode body) {
        if (!policy.isObject()) {
            return false;
        }
        BodyPolicy compiled = BodyPolicy.compile(policy, 0);
        return compiled != null && matchesBodyPolicy(compiled, body, new IdentityHashMap<>());
    }

    /**
     * A body policy with its dotted keys split into levels: on each field, the rule arrays that must
     * all hold and the nested policy, and the {@code $or} groups, each needing one clause to hold.
     */
    private record BodyPolicy(Map<String, List<JsonNode>> rules, Map<String, BodyPolicy> nested,
                              List<List<BodyPolicy>> anyOf) {

        private static BodyPolicy empty() {
            return new BodyPolicy(new LinkedHashMap<>(), new LinkedHashMap<>(), new ArrayList<>());
        }

        /**
         * The policy compiled {@code depth} levels into the body, or null when a value in it is
         * neither a rule array nor an object, or its keys name a path deeper than a JSON body can be.
         */
        static BodyPolicy compile(JsonNode policy, int depth) {
            BodyPolicy compiled = empty();
            return compiled.add(policy, depth) ? compiled : null;
        }

        private boolean add(JsonNode policy, int depth) {
            for (Map.Entry<String, JsonNode> entry : policy.properties()) {
                JsonNode value = entry.getValue();
                if (isOrOperator(entry.getKey(), value)) {
                    List<BodyPolicy> clauses = new ArrayList<>();
                    for (JsonNode clause : value) {
                        BodyPolicy compiled = compile(clause, depth);
                        if (compiled != null) {
                            clauses.add(compiled);
                        }
                    }
                    anyOf.add(clauses);
                    continue;
                }
                List<String> path = pathSegments(entry.getKey());
                if (depth + path.size() > MAX_BODY_POLICY_DEPTH) {
                    return false;
                }
                BodyPolicy level = this;
                for (String segment : path.subList(0, path.size() - 1)) {
                    level = level.nested.computeIfAbsent(segment, field -> empty());
                }
                String field = path.getLast();
                if (value.isArray()) {
                    level.rules.computeIfAbsent(field, name -> new ArrayList<>()).add(value);
                } else if (!value.isObject()
                        || !level.nested.computeIfAbsent(field, name -> empty()).add(value, depth + path.size())) {
                    return false;
                }
            }
            return true;
        }
    }

    /**
     * Whether {@code body} satisfies the compiled policy. {@code dottedIndexes} keeps, for each body
     * object met, its dotted keys by first segment, so each object's keys are read once however many
     * fields the policy names.
     */
    private boolean matchesBodyPolicy(BodyPolicy policy, JsonNode body,
                                      Map<JsonNode, Map<String, DottedGroup>> dottedIndexes) {
        if (body != null && body.isArray()) {
            for (JsonNode element : body) {
                if (matchesBodyPolicy(policy, element, dottedIndexes)) {
                    return true;
                }
            }
            return false;
        }
        for (Map.Entry<String, List<JsonNode>> field : policy.rules().entrySet()) {
            JsonNode value = (body != null && body.isObject()) ? body.get(field.getKey()) : null;
            for (JsonNode rules : field.getValue()) {
                if (!matchesBodyRules(value, rules)) {
                    return false;
                }
            }
        }
        for (Map.Entry<String, BodyPolicy> field : policy.nested().entrySet()) {
            JsonNode value = nestedBodyValue(body, field.getKey(), dottedIndexes);
            if (!matchesBodyPolicy(field.getValue(), value, dottedIndexes)) {
                return false;
            }
        }
        for (List<BodyPolicy> clauses : policy.anyOf()) {
            if (clauses.stream().noneMatch(clause -> matchesBodyPolicy(clause, body, dottedIndexes))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The value a nested policy under {@code field} reads. A body key with a dot names a nested path
     * as a policy key does, so the {@code "field.rest"} keys make an object of their {@code rest}s.
     * That object adds the fields an object at {@code field} lacks, is one more element beside an
     * array's, and stands for the field when it holds neither. The field's own value is never
     * changed, so a rule on {@code field} itself still reads it as sent.
     */
    private JsonNode nestedBodyValue(JsonNode body, String field,
                                     Map<JsonNode, Map<String, DottedGroup>> dottedIndexes) {
        if (body == null || !body.isObject()) {
            return null;
        }
        JsonNode value = body.get(field);
        ObjectNode dotted = field.indexOf('.') < 0
                ? remaindersOf(dottedIndexes.computeIfAbsent(body, this::dottedKeysByFirstSegment).get(field), field)
                : dottedKeysUnder(body, field);
        if (dotted == null) {
            return value;
        }
        if (value instanceof ArrayNode elements) {
            ArrayNode withDotted = objectMapper.createArrayNode();
            withDotted.addAll(elements);
            return withDotted.add(dotted);
        }
        if (value instanceof ObjectNode object) {
            ObjectNode view = objectMapper.createObjectNode();
            view.setAll(object);
            for (Map.Entry<String, JsonNode> entry : dotted.properties()) {
                if (!view.has(entry.getKey())) {
                    view.set(entry.getKey(), entry.getValue());
                }
            }
            return view;
        }
        return dotted;
    }

    /**
     * A body object's dotted keys by their first segment: {@code {"a.b.c":1}} is in the group of
     * {@code a}. The index is built once per object, so a policy naming many fields finds each
     * field's keys by lookup rather than by scanning the object again, and a group holds its keys as
     * the object does, so a segment no policy reads costs no copy.
     */
    private Map<String, DottedGroup> dottedKeysByFirstSegment(JsonNode object) {
        Map<String, DottedGroup> byFirstSegment = null;
        for (Map.Entry<String, JsonNode> entry : object.properties()) {
            String key = entry.getKey();
            int dot = key.indexOf('.');
            if (dot >= 0 && dot < key.length() - 1) {
                if (byFirstSegment == null) {
                    byFirstSegment = new HashMap<>();
                }
                byFirstSegment.computeIfAbsent(key.substring(0, dot), segment -> new DottedGroup()).entries.add(entry);
            }
        }
        return byFirstSegment == null ? Map.of() : byFirstSegment;
    }

    /**
     * What follows {@code field.} in a group's keys, as an object: {@code {"a.b.c":1}} gives
     * {@code {"b.c":1}} for {@code a}, which a policy that descends into {@code a} indexes by its own
     * first dot in turn. It is built when a policy first reads the segment and kept, so each key is cut
     * once per level.
     */
    private ObjectNode remaindersOf(DottedGroup group, String field) {
        if (group == null) {
            return null;
        }
        if (group.remainders == null) {
            ObjectNode remainders = objectMapper.createObjectNode();
            for (Map.Entry<String, JsonNode> entry : group.entries) {
                remainders.set(entry.getKey().substring(field.length() + 1), entry.getValue());
            }
            group.remainders = remainders;
        }
        return group.remainders;
    }

    /** A body object's keys that share a first segment, and what follows it once a policy reads it. */
    private static final class DottedGroup {
        private final List<Map.Entry<String, JsonNode>> entries = new ArrayList<>();
        private ObjectNode remainders;
    }

    /**
     * The dotted keys under {@code field} when the field's own name has a dot, which only a policy key
     * ending with a dot keeps: the keys that start with {@code field.} and go on past it.
     */
    private ObjectNode dottedKeysUnder(JsonNode object, String field) {
        String prefix = field + ".";
        ObjectNode dotted = null;
        for (Map.Entry<String, JsonNode> entry : object.properties()) {
            String key = entry.getKey();
            if (key.length() > prefix.length() && key.startsWith(prefix)) {
                if (dotted == null) {
                    dotted = objectMapper.createObjectNode();
                }
                dotted.set(key.substring(prefix.length()), entry.getValue());
            }
        }
        return dotted;
    }

    /**
     * The segments of a dot-joined key, as AWS splits one (measured, us-east-1, 2026-12-11): an empty
     * segment at the start or between two dots is a level named {@code ""}, so {@code a..b} reads
     * {@code {"a":{"":{"b":...}}}}, while a key that ends with a dot is kept whole.
     */
    private static List<String> pathSegments(String key) {
        if (key.indexOf('.') < 0 || key.endsWith(".")) {
            return List.of(key);
        }
        return List.of(key.split("\\.", -1));
    }

    /**
     * Evaluates a rule array against a body value. When the body value is itself an array,
     * the rules are applied to each element (OR over elements), with {@code exists:true}
     * additionally matching the array as a whole.
     */
    private boolean matchesBodyRules(JsonNode actual, JsonNode rules) {
        if (!rules.isArray()) {
            return false;
        }
        if (actual != null && actual.isArray()) {
            boolean nonEmpty = !actual.isEmpty();
            for (JsonNode rule : rules) {
                if (rule.isObject() && rule.has("exists")) {
                    if (JsonNodes.asBoolean(rule.get("exists"), false) == nonEmpty) {
                        return true;
                    }
                } else {
                    for (JsonNode element : actual) {
                        if (matchesSingleBodyRule(element, rule)) {
                            return true;
                        }
                    }
                }
            }
            return false;
        }
        for (JsonNode rule : rules) {
            if (matchesSingleBodyRule(actual, rule)) {
                return true;
            }
        }
        return false;
    }

    private boolean matchesSingleBodyRule(JsonNode actual, JsonNode rule) {
        if (rule.isString()) {
            return actual != null && actual.isString() && JsonNodes.asText(rule).equals(JsonNodes.asText(actual));
        }
        if (rule.isNumber()) {
            if (actual == null || !actual.isNumber()) {
                return false;
            }
            try {
                return new BigDecimal(JsonNodes.asText(actual)).compareTo(JsonNodes.decimalValue(rule)) == 0;
            } catch (NumberFormatException e) {
                return false;
            }
        }
        if (rule.isBoolean()) {
            return actual != null && actual.isBoolean() && rule.booleanValue() == actual.booleanValue();
        }
        if (rule.isNull()) {
            return actual != null && actual.isNull();
        }
        if (rule.isObject()) {
            return matchesObjectRuleForNode(rule, actual);
        }
        return false;
    }

    private boolean matchesObjectRuleForNode(JsonNode rule, JsonNode actual) {
        if (rule.has("exists")) {
            return JsonNodes.asBoolean(rule.get("exists"), false) == isNonEmptyValue(actual);
        }
        boolean present = actual != null && !actual.isMissingNode() && !actual.isNull();
        String stringValue = present && actual.isString() ? JsonNodes.asText(actual) : null;
        if (rule.has("prefix")) {
            return stringValue != null && stringValue.startsWith(JsonNodes.asText(rule.get("prefix")));
        }
        if (rule.has("suffix")) {
            return matchesStringOperator("suffix", rule.get("suffix"), stringValue);
        }
        if (rule.has("equals-ignore-case")) {
            return matchesStringOperator("equals-ignore-case", rule.get("equals-ignore-case"), stringValue);
        }
        if (rule.has("wildcard")) {
            return matchesStringOperator("wildcard", rule.get("wildcard"), stringValue);
        }
        if (rule.has("cidr")) {
            return matchesStringOperator("cidr", rule.get("cidr"), stringValue);
        }
        if (rule.has("anything-but")) {
            JsonNode anythingBut = rule.get("anything-but");
            if (anythingBut.isObject()) {
                // A missing or JSON-null property does not match, even when the nested operator
                // would also reject it. A present value matches only when that operator does not.
                return present && excludesNestedOperator(anythingBut, actual, stringValue, false);
            }
            return matchesAnythingButForNode(anythingBut, actual, stringValue, present);
        }
        if (rule.has("numeric") && present && actual.isNumber()) {
            return evaluateNumericCondition(actual.decimalValue(), rule.get("numeric")).orElse(false);
        }
        return false;
    }

    private boolean matchesAnythingButForNode(JsonNode anythingBut, JsonNode actual,
                                              String stringValue, boolean present) {
        if (!present) {
            return false;
        }
        if (anythingBut.isArray()) {
            for (JsonNode v : anythingBut) {
                if (v.isString() && stringValue != null && JsonNodes.asText(v).equals(stringValue)) {
                    return false;
                }
                if (v.isNumber() && actual.isNumber()
                        && actual.decimalValue().compareTo(v.decimalValue()) == 0) {
                    return false;
                }
            }
            return true;
        }
        if (anythingBut.isString()) {
            return stringValue == null || !stringValue.equals(JsonNodes.asText(anythingBut));
        }
        return false;
    }

    /**
     * Evaluates a filter policy against the message attribute map. Every key must match (AND),
     * except {@code $or}, whose clauses are alternatives (OR) that still AND with their siblings.
     */
    private boolean matchesAttributePolicy(JsonNode policy, Map<String, MessageAttributeValue> attrs) {
        if (!policy.isObject()) {
            return false;
        }
        Iterator<Map.Entry<String, JsonNode>> fields = policy.properties().iterator();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> entry = fields.next();
            String key = entry.getKey();
            JsonNode rules = entry.getValue();
            if (isOrOperator(key, rules)) {
                if (!anyClauseMatches(rules, clause -> matchesAttributePolicy(clause, attrs))) {
                    return false;
                }
                continue;
            }
            if (!matchesAttribute(attrs.get(key), rules)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Applies a rule array to one message attribute. A {@code String.Array} attribute carries a
     * JSON array in its StringValue and AWS matches each element separately, so a positive rule
     * passes when any element matches. {@code anything-but} inverts that: it passes only when no
     * element is listed. {@code exists} asks about the attribute itself, not about its elements.
     */
    private boolean matchesAttribute(MessageAttributeValue attr, JsonNode rules) {
        if (!rules.isArray()) {
            return false;
        }
        List<String> elements = stringArrayElements(attr);
        if (elements == null) {
            return matchesAttributeRules(attr != null ? attr.getStringValue() : null, rules);
        }
        for (JsonNode rule : rules) {
            if (rule.isObject() && rule.has("exists")) {
                if (JsonNodes.asBoolean(rule.get("exists"), false)) {
                    return true;
                }
                continue;
            }
            if (rule.isObject() && rule.has("anything-but")) {
                if (noElementIsListed(rule, elements)) {
                    return true;
                }
                continue;
            }
            for (String element : elements) {
                if (matchesSingleAttributeRule(element, rule)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * True when no element of a {@code String.Array} is named by an {@code anything-but} rule,
     * which is what AWS requires for that rule to match. A JSON null element names nothing, so
     * it cannot veto the match. Note {@link #matchesObjectRule} returns true for a value that is
     * NOT listed, so a false from it is the element that vetoes.
     */
    private boolean noElementIsListed(JsonNode rule, List<String> elements) {
        for (String element : elements) {
            if (element != null && !matchesObjectRule(rule, element)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Returns the elements of a {@code String.Array} attribute, or {@code null} when the attribute
     * is not one -- including when its StringValue does not hold a JSON array. AWS rejects that at
     * publish time; here the value falls back to being matched whole.
     */
    private List<String> stringArrayElements(MessageAttributeValue attr) {
        if (attr == null || !"String.Array".equals(attr.getDataType())
                || attr.getStringValue() == null) {
            return null;
        }
        try {
            // FAIL_ON_TRAILING_TOKENS matters here: without it a value of "[\"a\"] junk" parses as
            // ["a"] and element-matches, instead of falling back to being matched whole.
            JsonNode parsed = objectMapper.reader()
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(attr.getStringValue());
            if (!parsed.isArray()) {
                return null;
            }
            List<String> elements = new ArrayList<>(parsed.size());
            for (JsonNode element : parsed) {
                elements.add(element.isNull() ? null : JsonNodes.asText(element));
            }
            return elements;
        } catch (Exception e) {
            LOG.debugv("String.Array attribute is not a JSON array, matching it whole: {0}",
                    attr.getStringValue());
            return null;
        }
    }

    /**
     * Checks if an attribute value matches a single filter policy rule set.
     * Rules must be a JSON array where ANY element matching means the rule passes (OR logic).
     * Non-array rules are treated as non-matching.
     */
    private boolean matchesAttributeRules(String actualValue, JsonNode rules) {
        if (!rules.isArray()) {
            return false;
        }
        for (JsonNode rule : rules) {
            if (matchesSingleAttributeRule(actualValue, rule)) {
                return true;
            }
        }
        return false;
    }

    /** Evaluates one rule out of a rule array against a single string value. */
    private boolean matchesSingleAttributeRule(String actualValue, JsonNode rule) {
        if (rule.isString()) {
            return JsonNodes.asText(rule).equals(actualValue);
        }
        if (rule.isNumber() && actualValue != null) {
            try {
                return new BigDecimal(actualValue).compareTo(JsonNodes.decimalValue(rule)) == 0;
            } catch (NumberFormatException ignored) {
                // A non-numeric attribute simply does not match a numeric rule.
                return false;
            }
        }
        if (rule.isObject()) {
            return matchesObjectRule(rule, actualValue);
        }
        return false;
    }

    /** True when at least one clause of a {@code $or} array matches. */
    private boolean anyClauseMatches(JsonNode clauses, Predicate<JsonNode> matches) {
        for (JsonNode clause : clauses) {
            if (matches.test(clause)) {
                return true;
            }
        }
        return false;
    }

    /**
     * AWS reads {@code $or} as an operator only when its value is an array holding at least two
     * objects, none of which use a reserved match type as a field name. A genuine nested
     * {@code $or} group is itself an operator, not a reserved field. Anything else is an
     * ordinary key named {@code $or} and is matched as one.
     */
    private static boolean isOrOperator(String key, JsonNode value) {
        if (!"$or".equals(key) || value == null || !value.isArray() || value.size() < 2) {
            return false;
        }
        for (JsonNode clause : value) {
            if (!clause.isObject()) {
                return false;
            }
            Iterator<String> names = clause.propertyNames().iterator();
            while (names.hasNext()) {
                String name = names.next();
                if (RESERVED_POLICY_KEYWORDS.contains(name) && !isOrOperator(name, clause.get(name))) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Evaluates a single object-type filter rule (exists, prefix, suffix, equals-ignore-case,
     * wildcard, cidr, anything-but, numeric) against the actual attribute value.
     */
    private boolean matchesObjectRule(JsonNode rule, String actualValue) {
        if (rule.has("exists")) {
            boolean shouldExist = JsonNodes.asBoolean(rule.get("exists"), false);
            return shouldExist ? actualValue != null : actualValue == null;
        }
        if (rule.has("prefix") && actualValue != null) {
            return actualValue.startsWith(JsonNodes.asText(rule.get("prefix")));
        }
        if (rule.has("suffix")) {
            return matchesStringOperator("suffix", rule.get("suffix"), actualValue);
        }
        if (rule.has("equals-ignore-case")) {
            return matchesStringOperator("equals-ignore-case", rule.get("equals-ignore-case"), actualValue);
        }
        if (rule.has("wildcard")) {
            return matchesStringOperator("wildcard", rule.get("wildcard"), actualValue);
        }
        if (rule.has("cidr")) {
            return matchesStringOperator("cidr", rule.get("cidr"), actualValue);
        }
        if (rule.has("anything-but") && actualValue != null) {
            JsonNode anythingBut = rule.get("anything-but");
            if (anythingBut.isObject()) {
                return excludesNestedOperator(anythingBut, null, actualValue, true);
            }
            return !containsValue(anythingBut, actualValue);
        }
        if (rule.has("numeric") && actualValue != null) {
            try {
                return evaluateNumericCondition(new BigDecimal(actualValue), rule.get("numeric")).orElse(false);
            } catch (NumberFormatException ignored) {
            }
        }
        return false;
    }

    /**
     * suffix, equals-ignore-case, wildcard, and cidr apply to a string the way prefix does.
     * The operand must be textual; numbers and objects are not coerced with {@code asText()}.
     * A null value does not match.
     */
    private static boolean matchesStringOperator(String operator, JsonNode operand, String value) {
        if (value == null || operand == null || !operand.isString()) {
            return false;
        }
        String expected = JsonNodes.asText(operand);
        return switch (operator) {
            case "prefix" -> value.startsWith(expected);
            case "suffix" -> value.endsWith(expected);
            case "equals-ignore-case" -> value.equalsIgnoreCase(expected);
            case "wildcard" -> StarWildcard.matches(expected, value);
            case "cidr" -> cidrContains(expected, value);
            default -> false;
        };
    }

    /**
     * {@code anything-but} of exactly one nested positive operator. A present value matches only
     * when that operator does not. An empty object, an unknown key, more than one key, or a
     * malformed operand fails closed. Does not recurse into {@code anything-but} or {@code exists}.
     *
     * @param attributeValue when true, {@code stringValue} is the attribute and {@code numeric}
     *                       parses it; otherwise {@code numeric} matches only a JSON number
     */
    private boolean excludesNestedOperator(JsonNode operator, JsonNode actual, String stringValue,
                                           boolean attributeValue) {
        if (operator.size() != 1) {
            return false;
        }
        String name = operator.propertyNames().iterator().next();
        if (!NESTED_EXCLUSION_MATCH_TYPES.contains(name)) {
            return false;
        }
        JsonNode operand = operator.get(name);
        if (!"numeric".equals(name)) {
            if (operand == null || !operand.isString()) {
                return false;
            }
            return !matchesStringOperator(name, operand, stringValue);
        }
        BigDecimal number = null;
        try {
            if (attributeValue) {
                if (stringValue != null) {
                    number = new BigDecimal(stringValue);
                }
            } else if (actual != null && actual.isNumber()) {
                number = actual.decimalValue();
            }
        } catch (NumberFormatException ignored) {
        }
        Optional<Boolean> matched = evaluateNumericCondition(number, operand);
        return matched.isPresent() && !matched.get();
    }

    /**
     * True when {@code value} is a literal IP in the same address family as {@code cidr} and the
     * two share the prefix bits. Host bits in the CIDR address are masked off. A zone id, a prefix
     * outside the address width, a family mismatch, or any non-address returns false. The value is
     * never name-resolved.
     */
    private static boolean cidrContains(String cidr, String value) {
        if (cidr == null || value == null) {
            return false;
        }
        int slash = cidr.indexOf('/');
        if (slash <= 0 || slash != cidr.lastIndexOf('/')) {
            return false;
        }
        String prefixText = cidr.substring(slash + 1);
        if (!isDecimalPrefix(prefixText)) {
            return false;
        }
        byte[] network = parseIpLiteral(cidr.substring(0, slash));
        byte[] address = parseIpLiteral(value);
        if (network == null || address == null || network.length != address.length) {
            return false;
        }
        int prefix = Integer.parseInt(prefixText);
        if (prefix > network.length * 8) {
            return false;
        }
        return sameNetwork(network, address, prefix);
    }

    private static boolean isDecimalPrefix(String text) {
        if (text.isEmpty() || text.length() > 3) {
            return false;
        }
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    /** A literal IPv4 or IPv6 address, or null when {@code text} is not one. */
    private static byte[] parseIpLiteral(String text) {
        if (text.indexOf(':') >= 0) {
            return parseIpv6Literal(text);
        }
        return parseIpv4Literal(text);
    }

    private static byte[] parseIpv4Literal(String text) {
        if (text.isEmpty() || text.indexOf('%') >= 0 || text.indexOf('/') >= 0) {
            return null;
        }
        String[] parts = text.split("\\.", -1);
        if (parts.length != 4) {
            return null;
        }
        byte[] address = new byte[4];
        for (int i = 0; i < 4; i++) {
            String part = parts[i];
            if (part.isEmpty() || part.length() > 3 || (part.length() > 1 && part.charAt(0) == '0')) {
                return null;
            }
            int octet = 0;
            for (int c = 0; c < part.length(); c++) {
                char ch = part.charAt(c);
                if (ch < '0' || ch > '9') {
                    return null;
                }
                octet = octet * 10 + (ch - '0');
            }
            if (octet > 255) {
                return null;
            }
            address[i] = (byte) octet;
        }
        return address;
    }

    private static byte[] parseIpv6Literal(String text) {
        if (text.isEmpty() || text.indexOf('%') >= 0 || text.indexOf('/') >= 0) {
            return null;
        }
        String address = text;
        if (text.indexOf('.') >= 0) {
            int lastColon = text.lastIndexOf(':');
            if (lastColon < 0) {
                return null;
            }
            byte[] v4 = parseIpv4Literal(text.substring(lastColon + 1));
            if (v4 == null) {
                return null;
            }
            String high = Integer.toHexString(((v4[0] & 0xff) << 8) | (v4[1] & 0xff));
            String low = Integer.toHexString(((v4[2] & 0xff) << 8) | (v4[3] & 0xff));
            address = text.substring(0, lastColon + 1) + high + ":" + low;
        }
        int compress = address.indexOf("::");
        if (compress != address.lastIndexOf("::")) {
            return null;
        }
        String left = compress < 0 ? address : address.substring(0, compress);
        String right = compress < 0 ? null : address.substring(compress + 2);
        int[] leftGroups = parseHextets(left);
        int[] rightGroups = right == null ? null : parseHextets(right);
        if (leftGroups == null || (right != null && rightGroups == null)) {
            return null;
        }
        int rightCount = rightGroups == null ? 0 : rightGroups.length;
        int total = leftGroups.length + rightCount;
        if (rightGroups == null ? total != 8 : total > 7) {
            return null;
        }
        byte[] out = new byte[16];
        int index = writeHextets(out, 0, leftGroups);
        if (rightGroups != null) {
            writeHextets(out, index + (8 - total) * 2, rightGroups);
        }
        return out;
    }

    /** Hextets of a colon-separated piece, or null when a group is empty or not 1-4 hex digits. */
    private static int[] parseHextets(String part) {
        if (part.isEmpty()) {
            return new int[0];
        }
        String[] groups = part.split(":", -1);
        int[] values = new int[groups.length];
        for (int i = 0; i < groups.length; i++) {
            String group = groups[i];
            if (group.isEmpty() || group.length() > 4) {
                return null;
            }
            int value = 0;
            for (int c = 0; c < group.length(); c++) {
                int digit = Character.digit(group.charAt(c), 16);
                if (digit < 0) {
                    return null;
                }
                value = (value << 4) | digit;
            }
            values[i] = value;
        }
        return values;
    }

    private static int writeHextets(byte[] out, int index, int[] groups) {
        for (int group : groups) {
            out[index++] = (byte) (group >> 8);
            out[index++] = (byte) group;
        }
        return index;
    }

    private static boolean sameNetwork(byte[] network, byte[] address, int prefixBits) {
        int fullBytes = prefixBits / 8;
        int remainder = prefixBits % 8;
        for (int i = 0; i < fullBytes; i++) {
            if (network[i] != address[i]) {
                return false;
            }
        }
        if (remainder == 0) {
            return true;
        }
        int mask = (0xff << (8 - remainder)) & 0xff;
        return (network[fullBytes] & mask) == (address[fullBytes] & mask);
    }

    private boolean containsValue(JsonNode node, String value) {
        if (node.isArray()) {
            for (JsonNode element : node) {
                if (JsonNodes.asText(element).equals(value)) return true;
            }
            return false;
        }
        LOG.warnv("FilterPolicy 'anything-but' expected an array but got a scalar; treating as single-value list");
        return JsonNodes.asText(node).equals(value);
    }

    /**
     * Evaluates a numeric condition array against a value.
     * The conditions array contains alternating operator-target pairs (e.g. [">=", 100, "<", 200]).
     * All pairs must match for the condition to pass (AND logic). Empty when the operand is not
     * comparator/number pairs, so a caller does not negate a malformed condition. A null value
     * misses a well-formed condition.
     */
    private Optional<Boolean> evaluateNumericCondition(BigDecimal value, JsonNode conditions) {
        if (conditions == null || !conditions.isArray() || conditions.size() % 2 != 0) {
            return Optional.empty();
        }
        boolean missed = value == null;
        for (int i = 0; i < conditions.size(); i += 2) {
            JsonNode op = conditions.get(i);
            JsonNode target = conditions.get(i + 1);
            if (!op.isString() || !target.isNumber()) {
                return Optional.empty();
            }
            int cmp = value == null ? 0 : value.compareTo(JsonNodes.decimalValue(target));
            Boolean matches = switch (JsonNodes.asText(op)) {
                case "=" -> cmp == 0;
                case ">" -> cmp > 0;
                case ">=" -> cmp >= 0;
                case "<" -> cmp < 0;
                case "<=" -> cmp <= 0;
                default -> null;
            };
            if (matches == null) {
                return Optional.empty();
            }
            if (!matches) {
                missed = true;
            }
        }
        return Optional.of(!missed);
    }

    /**
     * {@code MessageGroup} narrows deduplication to a single message group. {@code Topic}, the AWS
     * default, keeps it topic-wide.
     */
    private static boolean isGroupScopedDeduplication(Topic topic) {
        return "MessageGroup".equalsIgnoreCase(topic.getAttributes().get("FifoThroughputScope"));
    }

    private boolean isDuplicate(String topicArn, String messageGroupId, String deduplicationId,
                                boolean groupScoped) {
        // The scope is part of the key: the attribute can change inside the deduplication window,
        // and a topic-scoped id must never land on a group-scoped entry. The group is
        // length-prefixed because nothing validates the characters in either id.
        String scopedId = groupScoped
                ? "group:" + messageGroupId.length() + ":" + messageGroupId + deduplicationId
                : "topic:" + deduplicationId;
        String cacheKey = topicArn + ":" + scopedId;
        Instant now = Instant.now();
        Instant existing = fifoDeduplicationCache.get(cacheKey);
        if (existing != null && existing.plus(FIFO_DEDUP_WINDOW).isAfter(now)) {
            return true;
        }
        fifoDeduplicationCache.put(cacheKey, now);
        fifoDeduplicationCache.entrySet().removeIf(e -> e.getValue().plus(FIFO_DEDUP_WINDOW).isBefore(now));
        return false;
    }

    /**
     * Removes all FIFO deduplication cache entries for SNS topics that have an SQS subscription
     * whose endpoint resolves to the same queue path as {@code queueUrl} (used when purging SQS
     * with {@code clearFifoDeduplicationCacheOnPurge}).
     */
    public void clearFifoDeduplicationCacheForSqsQueueSubscriptions(String queueUrl, String region) {
        String queuePath = extractQueuePathFromUrl(queueUrl);
        if (queuePath.isEmpty()) {
            return;
        }
        String subPrefix = "sub::" + region + "::";
        subscriptionStore.keys().stream()
                .filter(key -> key.startsWith(subPrefix))
                .map(key -> subscriptionStore.get(key).orElse(null))
                .filter(Objects::nonNull)
                .filter(sub -> "sqs".equals(sub.getProtocol()))
                .filter(sub -> sqsSubscriptionEndpointMatchesQueuePath(sub.getEndpoint(), queuePath))
                .map(Subscription::getTopicArn)
                .forEach(topicArn ->
                        fifoDeduplicationCache.keySet().removeIf(cacheKey -> cacheKey.startsWith(topicArn + ":")));
    }

    private boolean sqsSubscriptionEndpointMatchesQueuePath(String endpoint, String queuePath) {
        if (endpoint == null) {
            return false;
        }
        String asUrl = sqsArnToUrl(endpoint);
        return extractQueuePathFromUrl(asUrl).equals(queuePath);
    }

    /**
     * Same path extraction as {@code SqsService} queue URL normalization ({@code /accountId/queueName}).
     */
    private static String extractQueuePathFromUrl(String url) {
        if (url == null) {
            return "";
        }
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        int pathStart = url.indexOf('/', schemeEnd + 3);
        if (pathStart < 0) {
            return url;
        }
        return url.substring(pathStart);
    }

    private List<Subscription> subscriptionsByTopic(String topicArn, String region) {
        List<Subscription> result = new ArrayList<>();
        String prefix = "sub::" + region + "::";
        List<Subscription> regional;
        if (subscriptionStore instanceof AccountAwareStorageBackend<Subscription> aware) {
            String rawPrefix = AccountAwareStorageBackend.rawKey(aware.accountId(), prefix);
            regional = aware.scanRaw(raw -> raw.startsWith(rawPrefix));
        } else {
            regional = subscriptionStore.scan(k -> k.startsWith(prefix));
        }
        for (Subscription sub : regional) {
            if (topicArn.equals(sub.getTopicArn())) {
                result.add(sub);
            }
        }
        return result;
    }

    /** What every subscriber of one published message shares. AWS stamps and signs a publish once. */
    private record Notification(String messageId, String timestamp, String signatureVersion,
                                Map<String, String> signatures) { }

    private void deliverMessage(Subscription sub, String message, String subject,
                                Map<String, MessageAttributeValue> messageAttributes, Notification notification,
                                String topicArn, String messageGroupId, String messageDeduplicationId,
                                String messageStructure) {
        String messageId = notification.messageId();
        try {
            // Under MessageStructure="json" every subscriber gets the value under its own
            // protocol key, falling back to "default". The application case resolves against
            // the push platform (APNS/GCM/...) inside capturePushForEndpoint instead.
            String protocolMessage = "application".equals(sub.getProtocol())
                    ? message
                    : resolveProtocolPayload(sub.getProtocol(), message, messageStructure);
            switch (sub.getProtocol()) {
                case "sqs" -> {
                    String region = extractRegionFromArn(sub.getEndpoint());
                    if (region == null) {
                        region = extractRegionFromArn(topicArn);
                    }
                    String queueUrl = sqsArnToUrl(sub.getEndpoint());
                    boolean rawDelivery = "true".equalsIgnoreCase(sub.getAttributes().get("RawMessageDelivery"));
                    String body = rawDelivery
                            ? protocolMessage
                            : buildSnsEnvelope(protocolMessage, subject, messageAttributes, topicArn, notification,
                                    sub.getSubscriptionArn());
                    Map<String, MessageAttributeValue> sqsAttributes = rawDelivery
                            ? toSqsMessageAttributes(messageAttributes)
                            : Collections.emptyMap();
                    deliverToSqsSubscription(sub, queueUrl, body, messageId, messageGroupId,
                            queueUrl.endsWith(".fifo") ? messageDeduplicationId : null, sqsAttributes, region, rawDelivery);
                }
                case "lambda" -> {
                    String region = extractRegionFromArn(sub.getEndpoint());
                    if (!endpointAdmitsTopic("lambda", sub.getEndpoint(), topicArn)) {
                        deadLetterRefusal(sub, "lambda", buildSnsEnvelope(protocolMessage, subject,
                                messageAttributes, topicArn, notification, sub.getSubscriptionArn()), messageId,
                                messageGroupId, Collections.emptyMap(), region);
                        break;
                    }
                    String eventJson = buildSnsLambdaEvent(topicArn, notification, protocolMessage,
                            subject, messageAttributes, sub.getSubscriptionArn());
                    lambdaService.invoke(region, sub.getEndpoint(), eventJson.getBytes(), InvocationType.Event);
                    LOG.debugv("Delivered SNS message to Lambda: {0}", sub.getEndpoint());
                }
                case "http", "https" -> {
                    if (httpClient == null) {
                        break;
                    }
                    boolean rawDelivery = "true".equalsIgnoreCase(sub.getAttributes().get("RawMessageDelivery"));
                    String body = rawDelivery
                            ? protocolMessage
                            : buildSnsHttpNotification(protocolMessage, subject, messageAttributes, topicArn, notification,
                                    sub.getSubscriptionArn());
                    HttpRequest.Builder requestBuilder = HttpRequest.newBuilder()
                            .uri(URI.create(sub.getEndpoint()))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "text/plain; charset=UTF-8")
                            .header("x-amz-sns-message-type", "Notification")
                            .header("x-amz-sns-message-id", messageId)
                            .header("x-amz-sns-topic-arn", topicArn)
                            .header("x-amz-sns-subscription-arn", sub.getSubscriptionArn());
                    if (rawDelivery) {
                        requestBuilder.header("x-amz-sns-rawdelivery", "true");
                    }
                    HttpRequest request = requestBuilder
                            .POST(HttpRequest.BodyPublishers.ofString(body))
                            .build();
                    String region = extractRegionFromArn(topicArn);
                    Map<String, MessageAttributeValue> sqsAttributes = rawDelivery
                            ? toSqsMessageAttributes(messageAttributes)
                            : Collections.emptyMap();
                    HttpDelivery delivery = new HttpDelivery(sub, request, httpDeliveryPolicy(sub, topicArn, region),
                            body, messageId, messageGroupId, sqsAttributes,
                            AwsArnUtils.parse(topicArn).accountId(), region, deliveryEpoch.get());
                    // Posted off this thread: Publish fans out to every subscriber here, and a
                    // slow DNS answer for one endpoint must not hold up the others or the caller.
                    if (deliverable(sub.getEndpoint())) {
                        postNotification(delivery, 0);
                    }
                }
                case "application" -> {
                    String region = extractRegionFromArn(sub.getEndpoint());
                    if (region == null) {
                        region = extractRegionFromArn(topicArn);
                    }
                    String endpointArn = sub.getEndpoint();
                    PlatformEndpoint endpoint = platformEndpointStore.get(endpointKey(region, endpointArn)).orElse(null);
                    if (endpoint == null) {
                        LOG.debugv("Skipping topic fan-out to missing platform endpoint {0}", endpointArn);
                        break;
                    }
                    if (!"true".equalsIgnoreCase(endpoint.getAttributes().getOrDefault("Enabled", "true"))) {
                        LOG.debugv("Skipping topic fan-out to disabled platform endpoint {0}", endpointArn);
                        break;
                    }
                    PlatformApplication app = platformAppStore.get(
                            platformAppKey(region, endpoint.getPlatformApplicationArn())).orElse(null);
                    if (app == null || "false".equalsIgnoreCase(app.getAttributes().get("Enabled"))) {
                        LOG.debugv("Skipping topic fan-out to endpoint {0}: platform application missing or disabled",
                                endpointArn);
                        break;
                    }
                    capturePushForEndpoint(endpoint, app, message, subject, messageStructure, messageAttributes);
                    LOG.debugv("Delivered SNS message to platform endpoint: {0}", endpointArn);
                }
                case "firehose" -> {
                    if (firehoseService == null) {
                        break;
                    }
                    String streamName;
                    String region;
                    String accountId;
                    if (AwsArnUtils.isArn(sub.getEndpoint())) {
                        AwsArnUtils.Arn arn = AwsArnUtils.parse(sub.getEndpoint());
                        region = arn.region().isEmpty() ? extractRegionFromArn(topicArn) : arn.region();
                        accountId = arn.accountId().isEmpty() ? regionResolver.getAccountId() : arn.accountId();
                        String resource = arn.resource();
                        streamName = resource.startsWith("deliverystream/")
                                ? resource.substring("deliverystream/".length())
                                : resource;
                    } else {
                        streamName = sub.getEndpoint();
                        region = extractRegionFromArn(topicArn);
                        accountId = regionResolver.getAccountId();
                    }
                    if (region == null || region.isEmpty()) {
                        region = regionResolver.getDefaultRegion();
                    }
                    if (accountId == null || accountId.isEmpty()) {
                        accountId = regionResolver.getAccountId();
                    }
                    boolean rawDelivery = sub.getAttributes() != null
                            && "true".equalsIgnoreCase(sub.getAttributes().get("RawMessageDelivery"));
                    String body = rawDelivery
                            ? protocolMessage
                            : buildSnsEnvelope(protocolMessage, subject, messageAttributes, topicArn, notification,
                                    null);
                    byte[] data = body.getBytes(StandardCharsets.UTF_8);
                    firehoseService.putRecord(accountId, region, streamName, new Record(data));
                    LOG.debugv("Delivered SNS message to Firehose: {0} ({1}) raw={2}", sub.getEndpoint(), streamName, rawDelivery);
                }
                case "email", "email-json" -> LOG.infov("SNS email delivery (stub): to={0}, subject={1}, message={2}",
                        sub.getEndpoint(), subject, protocolMessage);
                case "sms" -> LOG.infov("SNS SMS delivery (stub): to={0}, message={1}", sub.getEndpoint(), protocolMessage);
                default -> LOG.debugv("Protocol {0} delivery not implemented, skipping: {1}",
                        sub.getProtocol(), sub.getEndpoint());
            }
        } catch (Exception e) {
            // Delivery failures are per-subscriber and never reported to the publisher, which
            // matches AWS. Both SNS and SQS now top out at 1048576 bytes, so a publish at the
            // SNS limit no longer fits a queue at all: the non-raw sqs envelope wraps the body
            // in a few hundred bytes of JSON, and escaping expands every control character
            // below 0x20 to six bytes, so a publish made largely of them can serialize several
            // times larger. A topic left at the 262144-byte default clears an ordinary queue
            // with room to spare; a queue configured with a smaller MaximumMessageSize crosses
            // the limit more easily. Either way the message is dropped here.
            LOG.warnv("Failed to deliver SNS message to {0}: {1}", sub.getEndpoint(), e.getMessage());
        }
    }

    private void deliverToSqsSubscription(Subscription sub, String queueUrl, String body, String messageId,
                                          String messageGroupId, String messageDeduplicationId,
                                          Map<String, MessageAttributeValue> sqsAttributes,
                                          String region, boolean rawDelivery) {
        // The queue delivery reaches, whether the endpoint names it by ARN, URL or bare name: a policy's
        // statements and its lookup both go by the ARN.
        String queueArn = SqsService.queueArn(queueUrl, regionResolver.partitionForRegion(region), region,
                AwsArnUtils.parse(sub.getTopicArn()).accountId());
        if (!endpointAdmitsTopic("sqs", queueArn, sub.getTopicArn())) {
            deadLetterRefusal(sub, "sqs", body, messageId, messageGroupId, sqsAttributes, region);
            return;
        }
        RuntimeException deliveryFailure = null;
        for (int attempt = 1; attempt <= SQS_SUBSCRIPTION_DELIVERY_ATTEMPTS; attempt++) {
            try {
                sqsService.sendMessage(queueUrl, body, null, messageGroupId,
                        messageDeduplicationId, sqsAttributes, null, ServicePrincipals.of("sns"), region);
                LOG.debugv("Delivered SNS message to SQS: {0} ({1}) raw={2}",
                        sub.getEndpoint(), queueUrl, rawDelivery);
                return;
            } catch (RuntimeException e) {
                deliveryFailure = e;
            }
        }

        String failure = deliveryFailure == null ? "unknown failure" : deliveryFailure.getMessage();
        String what = SQS_SUBSCRIPTION_DELIVERY_ATTEMPTS + " attempts";
        if (!sendToSubscriptionDeadLetterQueue(sub, body, messageId, messageGroupId,
                sqsAttributes, region, what)) {
            LOG.warnv("SNS delivery to {0} failed after {1}: {2}", sub.getEndpoint(), what, failure);
        }
    }

    /**
     * Sends a notification SNS gave up delivering to the subscription's RedrivePolicy dead-letter queue.
     * False when the subscription has none or the queue refused it too, both of which are logged.
     */
    private boolean sendToSubscriptionDeadLetterQueue(Subscription sub, String body, String messageId,
                                                      String messageGroupId,
                                                      Map<String, MessageAttributeValue> sqsAttributes,
                                                      String region, String what) {
        String deadLetterTargetArn = subscriptionDeadLetterTargetArn(sub);
        if (deadLetterTargetArn == null || sqsService == null) {
            return false;
        }
        if (!endpointAdmitsTopic("sqs", deadLetterTargetArn, sub.getTopicArn())) {
            LOG.warnv("SNS delivery to {0} failed after {1}; subscription DLQ {2} does not allow {3} from {4}",
                    sub.getEndpoint(), what, deadLetterTargetArn, IamAuthorizedActions.grantedTo("sns", "sqs"),
                    sub.getTopicArn());
            return false;
        }
        try {
            String deadLetterRegion = extractRegionFromArn(deadLetterTargetArn);
            if (deadLetterRegion == null) {
                deadLetterRegion = region;
            }
            boolean fifoDeadLetterQueue = AwsArnUtils.parse(deadLetterTargetArn)
                    .resource().endsWith(".fifo");
            String deadLetterGroupId = messageGroupId;
            String deadLetterDeduplicationId = null;
            if (fifoDeadLetterQueue) {
                if (deadLetterGroupId == null || deadLetterGroupId.isBlank()) {
                    deadLetterGroupId = messageId;
                }
                // Each failed subscription is a distinct DLQ delivery, even when
                // several subscriptions share this queue for the same publish.
                deadLetterDeduplicationId = Digests.sha256Hex(messageId + "\0" + sub.getSubscriptionArn());
            }
            sqsService.sendMessage(sqsArnToUrl(deadLetterTargetArn), body, null,
                    deadLetterGroupId, deadLetterDeduplicationId, sqsAttributes, null,
                    ServicePrincipals.of("sns"), deadLetterRegion);
            LOG.warnv("SNS delivery to {0} failed after {1}; sent notification to subscription DLQ {2}",
                    sub.getEndpoint(), what, deadLetterTargetArn);
            return true;
        } catch (RuntimeException deadLetterFailure) {
            LOG.warnv("SNS delivery to {0} and subscription DLQ {1} failed: {2}",
                    sub.getEndpoint(), deadLetterTargetArn, deadLetterFailure.getMessage());
            return false;
        }
    }

    /**
     * Whether the resource policy of the endpoint, of {@code namespace}, lets SNS deliver the topic's notifications:
     * allows SNS every action the SNS developer guide's queue policy or the Lambda developer guide's function policy
     * does ({@link IamAuthorizedActions#grantedTo}). AWS requires it of every queue and function a topic delivers to,
     * one in the topic's own account included: a queue with no policy, a function with no permission, or one whose
     * statements name another topic as {@code aws:SourceArn} or grant only an account, receives nothing (measured,
     * us-east-1, 2026-12-20). Decided only under IAM enforcement.
     */
    private boolean endpointAdmitsTopic(String namespace, String endpointArn, String topicArn) {
        if (serviceCallAuthorizer == null) {
            return true;
        }
        List<String> actions = IamAuthorizedActions.grantedTo("sns", namespace);
        String topicAccount = AwsArnUtils.parse(topicArn).accountId();
        return !actions.isEmpty() && actions.stream().allMatch(action -> serviceCallAuthorizer.authorize("sns",
                action, endpointArn, topicArn, topicAccount) == Decision.ALLOW);
    }

    /**
     * Sends a notification the endpoint's resource policy refused to the subscription's dead-letter queue, as AWS
     * does, or drops it. A refusal is not retried: the delivery is refused for as long as the policy stands.
     */
    private void deadLetterRefusal(Subscription sub, String namespace, String body, String messageId,
                                   String messageGroupId,
                                   Map<String, MessageAttributeValue> sqsAttributes, String region) {
        if (!sendToSubscriptionDeadLetterQueue(sub, body, messageId, messageGroupId,
                sqsAttributes, region, "a refusal by its resource policy")) {
            LOG.warnv("SNS did not deliver to {0}: its resource policy does not allow {1} from {2}",
                    sub.getEndpoint(), IamAuthorizedActions.grantedTo("sns", namespace), sub.getTopicArn());
        }
    }

    private String subscriptionDeadLetterTargetArn(Subscription sub) {
        return deadLetterTargetArn(sub.getAttributes().get(SUBSCRIPTION_REDRIVE_POLICY), sub.getSubscriptionArn());
    }

    private String deadLetterTargetArn(String redrivePolicy, String subscriptionArn) {
        if (redrivePolicy == null || redrivePolicy.isBlank()) {
            return null;
        }
        try {
            JsonNode policy = objectMapper.readTree(redrivePolicy);
            String targetArn = JsonNodes.asText(policy.path("deadLetterTargetArn"), null);
            return AwsArnUtils.isArnFor(targetArn, "sqs") ? targetArn : null;
        } catch (Exception e) {
            LOG.warnv("Ignoring invalid SNS subscription RedrivePolicy for {0}: {1}",
                    subscriptionArn, e.getMessage());
            return null;
        }
    }

    private String buildSnsLambdaEvent(String topicArn, Notification notification, String message,
                                       String subject, Map<String, MessageAttributeValue> messageAttributes,
                                       String subscriptionArn) {
        try {
            ObjectNode snsNode = objectMapper.createObjectNode();
            snsNode.put("Type", "Notification");
            snsNode.put("MessageId", notification.messageId());
            snsNode.put("TopicArn", topicArn);
            if (subject != null) {
                snsNode.put("Subject", subject);
            } else {
                snsNode.putNull("Subject");
            }
            snsNode.put("Message", message);
            snsNode.put("Timestamp", notification.timestamp());
            messageSigner.sign(snsNode, notification.signatureVersion(), "SigningCertUrl", notification.signatures());
            snsNode.put("UnsubscribeUrl", unsubscribeUrl(subscriptionArn));
            ObjectNode attrs = snsNode.putObject("MessageAttributes");
            if (messageAttributes != null) {
                for (Map.Entry<String, MessageAttributeValue> entry : messageAttributes.entrySet()) {
                    ObjectNode attr = attrs.putObject(entry.getKey());
                    attr.put("Type", entry.getValue().getDataType());
                    if (entry.getValue().getBinaryValue() != null) {
                        attr.put("Value", Base64.getEncoder()
                                .encodeToString(entry.getValue().getBinaryValue()));
                    } else {
                        attr.put("Value", entry.getValue().getStringValue());
                    }
                }
            }
            ObjectNode record = objectMapper.createObjectNode();
            record.put("EventVersion", "1.0");
            record.put("EventSubscriptionArn", subscriptionArn);
            record.put("EventSource", "aws:sns");
            record.set("Sns", snsNode);
            ObjectNode root = objectMapper.createObjectNode();
            root.putArray("Records").add(record);
            return objectMapper.writeValueAsString(root);
        } catch (JacksonException e) {
            return "{\"Records\":[]}";
        }
    }

    private static String extractRegionFromArn(String arn) {
        return AwsArnUtils.regionOrDefault(arn, null);
    }

    /**
     * Forwards SNS message attributes as SQS MessageAttributeValue objects
     * when RawMessageDelivery is enabled, preserving the original DataType.
     */
    private Map<String, MessageAttributeValue> toSqsMessageAttributes(Map<String, MessageAttributeValue> snsAttributes) {
        if (snsAttributes == null || snsAttributes.isEmpty()) {
            return Collections.emptyMap();
        }
        return new HashMap<>(snsAttributes);
    }

    /**
     * The JSON notification envelope SQS and Firehose share. With a {@code subscriptionArn} it is
     * signed and carries {@code UnsubscribeURL}, as a non-raw SQS delivery does; without one it is
     * the unsigned form Firehose receives.
     */
    private String buildSnsEnvelope(String message, String subject,
                                    Map<String, MessageAttributeValue> messageAttributes,
                                    String topicArn, Notification notification, String subscriptionArn) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Type", "Notification");
            node.put("MessageId", notification.messageId());
            node.put("TopicArn", topicArn);
            node.put("Timestamp", notification.timestamp());
            if (subject != null) {
                node.put("Subject", subject);
            }
            node.put("Message", message);
            if (subscriptionArn != null) {
                messageSigner.sign(node, notification.signatureVersion(), "SigningCertURL", notification.signatures());
                node.put("UnsubscribeURL", unsubscribeUrl(subscriptionArn));
            }
            ObjectNode attrs = node.putObject("MessageAttributes");
            if (messageAttributes != null) {
                for (Map.Entry<String, MessageAttributeValue> entry : messageAttributes.entrySet()) {
                    ObjectNode attr = attrs.putObject(entry.getKey());
                    attr.put("Type", entry.getValue().getDataType());
                    if (entry.getValue().getBinaryValue() != null) {
                        attr.put("Value", Base64.getEncoder()
                                .encodeToString(entry.getValue().getBinaryValue()));
                    } else {
                        attr.put("Value", entry.getValue().getStringValue());
                    }
                }
            }
            return objectMapper.writeValueAsString(node);
        } catch (JacksonException e) {
            LOG.warnv("Failed to build SNS envelope for message {0}: {1}", notification.messageId(), e.getMessage());
            return "{}";
        }
    }

    private String unsubscribeUrl(String subscriptionArn) {
        return baseUrl + "/?Action=Unsubscribe&SubscriptionArn=" + subscriptionArn;
    }

    private String signatureVersion(Topic topic) {
        return SnsMessageSigner.normalizeSignatureVersion(
                topic == null ? null : topic.getAttributes().get("SignatureVersion"));
    }

    private String buildSnsHttpNotification(String message, String subject,
                                             Map<String, MessageAttributeValue> messageAttributes,
                                             String topicArn, Notification notification, String subscriptionArn) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("Type", "Notification");
            node.put("MessageId", notification.messageId());
            node.put("TopicArn", topicArn);
            node.put("Timestamp", notification.timestamp());
            if (subject != null) {
                node.put("Subject", subject);
            }
            node.put("Message", message);
            messageSigner.sign(node, notification.signatureVersion(), "SigningCertURL", notification.signatures());
            node.put("UnsubscribeURL", unsubscribeUrl(subscriptionArn));
            ObjectNode attrs = node.putObject("MessageAttributes");
            if (messageAttributes != null) {
                for (Map.Entry<String, MessageAttributeValue> entry : messageAttributes.entrySet()) {
                    ObjectNode attr = attrs.putObject(entry.getKey());
                    attr.put("Type", entry.getValue().getDataType());
                    if (entry.getValue().getBinaryValue() != null) {
                        attr.put("Value", Base64.getEncoder()
                                .encodeToString(entry.getValue().getBinaryValue()));
                    } else {
                        attr.put("Value", entry.getValue().getStringValue());
                    }
                }
            }
            return objectMapper.writeValueAsString(node);
        } catch (JacksonException e) {
            return "{}";
        }
    }

    private void logHttpResult(String action, String endpoint, int statusCode) {
        if (statusCode >= 200 && statusCode < 300) {
            LOG.debugv("{0} to {1}, status={2}", action, endpoint, statusCode);
        } else {
            LOG.warnv("{0} to {1} returned non-success status {2}", action, endpoint, statusCode);
        }
    }

    private String subscriptionConfirmationBody(Subscription subscription, String topicArn, String region) {
        String token = subscription.getAttributes().get("ConfirmationToken");
        ObjectNode node = objectMapper.createObjectNode();
        node.put("Type", "SubscriptionConfirmation");
        node.put("MessageId", UUID.randomUUID().toString());
        node.put("TopicArn", topicArn);
        node.put("Timestamp", MESSAGE_TIMESTAMP.format(Instant.now()));
        node.put("Message", "You have chosen to subscribe to the topic " + topicArn
                + ".\nTo confirm the subscription, visit the SubscribeURL included in this message.");
        node.put("SubscribeURL", baseUrl + "/?Action=ConfirmSubscription&TopicArn=" + topicArn + "&Token=" + token);
        node.put("Token", token);
        messageSigner.sign(node, signatureVersion(topicStore.get(topicKey(region, topicArn)).orElse(null)),
                "SigningCertURL");
        return objectMapper.writeValueAsString(node);
    }

    private void sendSubscriptionConfirmation(Subscription subscription, String topicArn, String region) {
        if (httpClient == null) return;
        try {
            String body = subscriptionConfirmationBody(subscription, topicArn, region);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(subscription.getEndpoint()))
                    .timeout(Duration.ofSeconds(5))
                    .header("Content-Type", "text/plain; charset=UTF-8")
                    .header("x-amz-sns-message-type", "SubscriptionConfirmation")
                    .header("x-amz-sns-topic-arn", topicArn)
                    .header("x-amz-sns-subscription-arn", "PendingConfirmation")
                    .POST(HttpRequest.BodyPublishers.ofString(body))
                    .build();
            postScreenedAsync(request, subscription.getEndpoint(), "Sent SubscriptionConfirmation");
        } catch (Exception e) {
            LOG.warnv("Failed to send SubscriptionConfirmation to {0}: {1}", subscription.getEndpoint(), e.getMessage());
        }
    }

    /** The queue's owner confirms the subscription from the message it receives, as with an HTTP endpoint. */
    private void sendQueueSubscriptionConfirmation(Subscription subscription, String topicArn, String region) {
        if (sqsService == null) {
            return;
        }
        try {
            String body = subscriptionConfirmationBody(subscription, topicArn, region);
            String queueRegion = AwsArnUtils.isArn(subscription.getEndpoint())
                    ? extractRegionFromArn(subscription.getEndpoint()) : region;
            boolean fifoQueue = subscription.getEndpoint().endsWith(".fifo");
            sqsService.sendMessage(sqsArnToUrl(subscription.getEndpoint()), body,
                    null, fifoQueue ? "SubscriptionConfirmation" : null,
                    fifoQueue ? UUID.randomUUID().toString() : null, Map.of(), null,
                    ServicePrincipals.of("sns"), queueRegion != null ? queueRegion : region);
        } catch (RuntimeException e) {
            LOG.warnv("Failed to send SubscriptionConfirmation to queue {0}: {1}",
                    subscription.getEndpoint(), e.getMessage());
        }
    }

    /**
     * Rejects an endpoint that resolves to a link-local or cloud instance-metadata address. Floci
     * posts to a subscribed endpoint itself, so without this an unauthenticated Subscribe turns the
     * emulator into a blind request forwarder against addresses only it can reach. Loopback and
     * private ranges stay allowed: a local topic delivering to a neighbouring container is the
     * normal case here.
     */
    private static void requireDeliverableEndpoint(String endpoint) {
        if (endpoint == null) {
            return;
        }
        String host;
        try {
            host = URI.create(endpoint).getHost();
        } catch (IllegalArgumentException e) {
            throw new AwsException("InvalidParameter", "Invalid parameter: Endpoint is not a valid URL.", 400);
        }
        if (host == null || host.isBlank()) {
            throw new AwsException("InvalidParameter", "Invalid parameter: Endpoint is not a valid URL.", 400);
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(host), host);
        } catch (UnknownHostException e) {
            // Unresolvable now does not mean unresolvable at delivery time, and AWS accepts an
            // endpoint whose DNS is not yet live, so this is not the place to refuse it.
            LOG.debugv("SNS endpoint host {0} did not resolve at subscribe time: {1}", host, e.getMessage());
        } catch (IOException e) {
            throw new AwsException("InvalidParameter",
                    "Invalid parameter: Endpoint " + endpoint + " is not a permitted address.", 400);
        }
    }

    /** Schedules a task after a delay without holding a thread while it waits. */
    interface RetryScheduler {
        /** Runs the task after the delay. Cancelling the returned future drops it. */
        Future<?> schedule(Duration delay, Runnable task);

        /** Stops the scheduler for good. */
        default void shutdown() {
        }

        /** A single daemon thread, started on the first retry, that frees a cancelled retry at once. */
        static RetryScheduler daemon() {
            ScheduledThreadPoolExecutor executor = new ScheduledThreadPoolExecutor(1, task -> {
                Thread thread = new Thread(task, "sns-http-retry");
                thread.setDaemon(true);
                return thread;
            });
            executor.setRemoveOnCancelPolicy(true);
            return new RetryScheduler() {
                @Override
                public Future<?> schedule(Duration delay, Runnable task) {
                    return executor.schedule(task, delay.toMillis(), TimeUnit.MILLISECONDS);
                }

                @Override
                public void shutdown() {
                    executor.shutdownNow();
                }
            };
        }
    }

    /** One notification on its way to an HTTP or HTTPS subscription, with what a retry or the DLQ needs. */
    private record HttpDelivery(Subscription subscription, HttpRequest request, SnsHttpDeliveryPolicy policy,
                                String body, String messageId, String messageGroupId,
                                Map<String, MessageAttributeValue> sqsAttributes,
                                String accountId, String region, long epoch) { }

    /** A retry waiting on the scheduler. Whichever of running and cancelling claims it first wins. */
    private final class PendingRetry implements Runnable {
        private final HttpDelivery delivery;
        private final int retriesDone;
        private volatile Future<?> future;

        PendingRetry(HttpDelivery delivery, int retriesDone) {
            this.delivery = delivery;
            this.retriesDone = retriesDone;
        }

        @Override
        public void run() {
            if (pendingRetries.remove(this) && current(delivery) && stillSubscribed(delivery)) {
                postNotification(delivery, retriesDone);
            }
        }

        void cancel() {
            if (pendingRetries.remove(this)) {
                Future<?> scheduled = future;
                if (scheduled != null) {
                    scheduled.cancel(false);
                }
            }
        }
    }

    /**
     * Schedules a retry. Like AWS, retries are bounded only per message, by the delivery policy; a reset, a
     * shutdown, deleting the subscription or purging its account cancels them. A scheduler already shut down drops
     * the retry, as the emulator is stopping.
     */
    private void scheduleRetry(HttpDelivery delivery, int retriesDone, Duration delay) {
        PendingRetry retry = new PendingRetry(delivery, retriesDone);
        pendingRetries.add(retry);
        try {
            retry.future = retryScheduler.schedule(delay, retry);
        } catch (RejectedExecutionException e) {
            pendingRetries.remove(retry);
        }
    }

    private boolean current(HttpDelivery delivery) {
        return delivery.epoch() == deliveryEpoch.get() && !purgedAccounts.contains(delivery.accountId());
    }

    // A retry stops once its subscription is deleted, with the subscription or with its topic.
    private boolean stillSubscribed(HttpDelivery delivery) {
        String key = subKey(delivery.region(), delivery.subscription().getSubscriptionArn());
        return RequestScopes.callAs(delivery.accountId(), delivery.region(),
                () -> subscriptionStore.get(key).isPresent());
    }

    /** How many HTTP and HTTPS retries are waiting on the scheduler. */
    int pendingRetryCount() {
        return pendingRetries.size();
    }

    private SnsHttpDeliveryPolicy httpDeliveryPolicy(Subscription sub, String topicArn, String region) {
        String topicPolicy = region == null ? null : topicStore.get(topicKey(region, topicArn))
                .map(topic -> topic.getAttributes().get("DeliveryPolicy"))
                .orElse(null);
        return SnsHttpDeliveryPolicy.effective(topicPolicy, sub.getAttributes().get("DeliveryPolicy"), objectMapper);
    }

    /**
     * Posts a notification and, as AWS does, retries a 5xx or 429 answer or a failure to reach the endpoint
     * by the subscription's delivery policy. Any other answer is a permanent failure. A notification SNS
     * gives up on goes to the subscription's dead-letter queue when it has one.
     */
    private void postNotification(HttpDelivery delivery, int retriesDone) {
        String endpoint = delivery.subscription().getEndpoint();
        httpClient.sendAsync(delivery.request(), HttpResponse.BodyHandlers.discarding())
                .whenComplete((response, failure) -> {
                    if (!current(delivery)) {
                        return;
                    }
                    try {
                        int status = failure == null ? response.statusCode() : 0;
                        if (failure == null && status >= 200 && status < 300) {
                            LOG.debugv("Delivered SNS notification to {0}, status={1}", endpoint, status);
                            return;
                        }
                        String reason = failure == null ? "status " + status : failure.getMessage();
                        boolean retryable = failure != null || status >= 500 || status == 429;
                        if (retryable && retriesDone < delivery.policy().numRetries()) {
                            Duration delay = delivery.policy().delayBeforeRetry(retriesDone + 1);
                            scheduleRetry(delivery, retriesDone + 1, delay);
                            LOG.debugv("SNS delivery to {0} failed ({1}); retry {2} of {3} in {4}",
                                    endpoint, reason, retriesDone + 1, delivery.policy().numRetries(), delay);
                            return;
                        }
                        String what = (retriesDone + 1) + (retriesDone == 0 ? " attempt" : " attempts")
                                + " (" + reason + ")";
                        // A response arrives on a client thread, outside the publishing account's request.
                        boolean deadLettered = RequestScopes.callAs(delivery.accountId(), delivery.region(),
                                () -> sendToSubscriptionDeadLetterQueue(delivery.subscription(), delivery.body(),
                                        delivery.messageId(), delivery.messageGroupId(),
                                        delivery.sqsAttributes(), delivery.region(), what));
                        if (!deadLettered) {
                            LOG.warnv("SNS delivery to {0} failed after {1}", endpoint, what);
                        }
                    } catch (RuntimeException e) {
                        LOG.warnv("SNS delivery to {0} failed: {1}", endpoint, e.getMessage());
                    }
                });
    }

    /** Screens the endpoint, then posts. Nothing here resolves a name, so nothing here blocks. */
    private void postScreenedAsync(HttpRequest request, String endpoint, String what) {
        if (!deliverable(endpoint)) {
            return;
        }
        httpClient.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                .thenAccept(response -> logHttpResult(what, endpoint, response.statusCode()))
                .exceptionally(ex -> {
                    LOG.warnv("Failed to reach SNS endpoint {0}: {1}", endpoint, ex.getMessage());
                    return null;
                });
    }

    /**
     * Whether this endpoint may be posted to, judged without resolving anything. Subscribe is where
     * a name gets resolved and screened; this catches the endpoint that names an address outright,
     * including a subscription stored before Subscribe began refusing them.
     *
     * <p>Deliberately not a second DNS lookup. {@link HttpClient} resolves the name again when it
     * connects and cannot be handed the result of a check, so a lookup here could never be the thing
     * that decides where the request goes: it would cost a resolution per delivery and still leave
     * the same rebinding residual.
     */
    static boolean deliverable(String endpoint) {
        String host;
        try {
            host = URI.create(endpoint).getHost();
        } catch (IllegalArgumentException e) {
            LOG.warnv("Refusing to deliver to SNS endpoint {0}: not a valid URL", endpoint);
            return false;
        }
        if (host == null || !isIpLiteral(host)) {
            return true;
        }
        try {
            SsrfProtection.rejectMetadataAddresses(InetAddress.getAllByName(host), host);
            return true;
        } catch (IOException e) {
            LOG.warnv("Refusing to deliver to SNS endpoint {0}: {1}", endpoint, e.getMessage());
            return false;
        }
    }

    /** True for a bracketed IPv6 literal or a dotted IPv4 one, neither of which needs resolving. */
    private static boolean isIpLiteral(String host) {
        String bare = NetworkExposureGuard.unbracket(host);
        return bare.indexOf(':') >= 0 || bare.matches("[0-9.]+");
    }

    private String sqsArnToUrl(String arn) {
        if (arn == null) return null;
        if (arn.startsWith("http")) return arn;
        try { AwsArnUtils.parse(arn); } catch (IllegalArgumentException e) { return arn; }
        return AwsArnUtils.arnToQueueUrl(arn, baseUrl);
    }

    /**
     * Payload size as AWS counts it against {@code MaximumMessageSize}: UTF-8 body bytes plus,
     * per attribute, its name, data type and value. {@code Subject} is excluded -- a publish of
     * exactly the limit succeeds however long its subject is.
     */
    private static int computePublishSize(int messageBytes,
                                          Map<String, MessageAttributeValue> attributes) {
        int total = messageBytes;
        if (attributes != null) {
            for (Map.Entry<String, MessageAttributeValue> entry : attributes.entrySet()) {
                total += entry.getKey().getBytes(StandardCharsets.UTF_8).length;
                MessageAttributeValue value = entry.getValue();
                if (value == null) {
                    continue;
                }
                if (value.getDataType() != null) {
                    total += value.getDataType().getBytes(StandardCharsets.UTF_8).length;
                }
                if (value.getBinaryValue() != null) {
                    total += value.getBinaryValue().length;
                } else if (value.getStringValue() != null) {
                    total += value.getStringValue().getBytes(StandardCharsets.UTF_8).length;
                }
            }
        }
        return total;
    }

    private String smsAttributesKey(String region) {
        return regionResolver.getAccountId() + "::" + region;
    }

    private String smsSandboxKey(String region, String phoneNumber) {
        return smsAttributesKey(region) + "::" + phoneNumber;
    }

    /** Sends an SMS, which here means storing it for {@code GET /_aws/sns} to read back. */
    private String recordSms(String phoneNumber, String message, String subject, String region) {
        String messageId = UUID.randomUUID().toString();
        String effectiveRegion = region != null ? region : regionResolver.getDefaultRegion();
        SentSms sms = new SentSms(messageId, effectiveRegion, phoneNumber, message, subject, Instant.now());
        smsStore.put("sms::" + effectiveRegion + "::" + messageId, sms);
        LOG.debugv("SNS SMS published: messageId={0} phone={1}", messageId, phoneNumber);
        return messageId;
    }

    private static void requireSnsArn(String topicArn) {
        Supplier<AwsException> invalid =
                () -> new AwsException("InvalidParameter", "Invalid parameter: TopicArn", 400);
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(topicArn, invalid);
        if (!"sns".equals(arn.service()) || arn.region().isEmpty()
                || arn.accountId().isEmpty() || arn.resource().isEmpty()) {
            throw invalid.get();
        }
    }

    private static String topicKey(String region, String arn) {
        return "topic::" + region + "::" + arn;
    }

    private static String subKey(String region, String subscriptionArn) {
        return "sub::" + region + "::" + subscriptionArn;
    }

    /** All SMS messages published since last clear, oldest first. Used by SnsInspectionController. */
    public List<SentSms> getSentMessages() {
        return smsStore.scan(k -> k.startsWith("sms::")).stream()
                .sorted(Comparator.comparing(SentSms::getSentAt,
                        Comparator.nullsFirst(Comparator.<Instant>naturalOrder())))
                .toList();
    }

    /** Drop all stored SMS records. Used by SnsInspectionController. */
    public void clearSentMessages() {
        for (String key : smsStore.keys()) {
            if (key.startsWith("sms::")) {
                smsStore.delete(key);
            }
        }
        LOG.info("Cleared all SNS SMS records");
    }
}

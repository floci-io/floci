package io.floci.aws.services.stepfunctions;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.CustomResourceLiveness;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ServiceRegistry;
import io.floci.aws.services.cloudformation.CloudFormationQueryHandler;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsJsonHandler;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.eventbridge.EventBridgeHandler;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.lambda.LambdaExecutorService;
import io.floci.aws.services.lambda.LambdaFunctionStore;
import io.floci.aws.services.lambda.LambdaTargetResolver;
import io.floci.aws.services.rdsdata.RdsDataService;
import io.floci.aws.services.redshiftdata.RedshiftDataJsonHandler;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.scheduler.SchedulerController;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.sns.SnsJsonHandler;
import io.floci.aws.services.sqs.SqsJsonHandler;
import io.floci.aws.services.stepfunctions.model.Execution;
import io.floci.aws.services.stepfunctions.model.HistoryEvent;
import io.floci.aws.services.stepfunctions.model.StateMachine;
import io.vertx.mutiny.core.Vertx;
import jakarta.enterprise.inject.Instance;
import tools.jackson.databind.ObjectMapper;

import java.net.InetAddress;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Builds {@link AslExecutor} for tests, naming only the collaborators a test uses.
 *
 * <p>Every other collaborator defaults to what the convenience constructors pass: a Mockito mock
 * for each integration, the system clock, a real sleeper, {@code System.nanoTime()} for deadlines,
 * no Wait cap override, AWS's 5-minute Express limit, and no RDS Data, Redshift Data, service
 * registry, Lambda task authorizer, EMR or EMR Serverless task invoker. A Lambda target resolver is built over
 * the function store unless a test supplies its own.
 */
final class AslExecutorFixture {

    private static final String ACCOUNT = "000000000000";

    private AslExecutorFixture() {
    }

    static Builder builder() {
        return new Builder();
    }

    /**
     * Runs {@code definition} on {@code input} to its end, as the execution {@code <name>-execution} of
     * the state machine {@code name} in {@code region}, and returns it; its events go to {@code history}.
     */
    static Execution runSync(AslExecutor executor, String region, String name, String definition, String input,
                             List<HistoryEvent> history) {
        StateMachine stateMachine = new StateMachine();
        stateMachine.setName(name);
        stateMachine.setStateMachineArn("arn:aws:states:%s:%s:stateMachine:%s".formatted(region, ACCOUNT, name));
        stateMachine.setRoleArn("arn:aws:iam::%s:role/test-role".formatted(ACCOUNT));
        stateMachine.setDefinition(definition);

        Execution execution = new Execution();
        execution.setName(name + "-execution");
        execution.setExecutionArn("arn:aws:states:%s:%s:execution:%s:%s-execution"
                .formatted(region, ACCOUNT, name, name));
        execution.setStateMachineArn(stateMachine.getStateMachineArn());
        execution.setInput(input);

        executor.executeSync(stateMachine, execution, history, (updated, events) -> { });
        return execution;
    }

    /** The execution a {@code .sync} wait reads to learn whether it was stopped, in {@code status}. */
    static Execution execution(String executionArn, String status) {
        Execution execution = new Execution();
        execution.setExecutionArn(executionArn);
        execution.setStatus(status);
        return execution;
    }

    static final class Builder {

        private LambdaExecutorService lambdaExecutor = mock(LambdaExecutorService.class);
        private LambdaFunctionStore functionStore = mock(LambdaFunctionStore.class);
        private LambdaTargetResolver targetResolver;
        private DynamoDbFacade dynamoDb = mock(DynamoDbFacade.class);
        private DynamoDbJsonHandler dynamoDbJsonHandler = mock(DynamoDbJsonHandler.class);
        private SqsJsonHandler sqsJsonHandler = mock(SqsJsonHandler.class);
        private SnsJsonHandler snsJsonHandler = mock(SnsJsonHandler.class);
        private CloudFormationQueryHandler cloudFormationHandler = mock(CloudFormationQueryHandler.class);
        private Ec2Service ec2Service = mock(Ec2Service.class);
        private S3Service s3Service = mock(S3Service.class);
        private EcsService ecsService = mock(EcsService.class);
        private EcsJsonHandler ecsJsonHandler = mock(EcsJsonHandler.class);
        private EventBridgeHandler eventBridgeHandler = mock(EventBridgeHandler.class);
        private SchedulerService schedulerService = mock(SchedulerService.class);
        private SchedulerController schedulerController = mock(SchedulerController.class);
        private RdsDataService rdsDataService;
        private ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        private JsonataEvaluator jsonataEvaluator;
        @SuppressWarnings("unchecked")
        private Instance<StepFunctionsService> sfnService = mock(Instance.class);
        private EmulatorConfig config = mock(EmulatorConfig.class);
        private Vertx vertx;
        private CustomResourceLiveness customResourceLiveness = mock(CustomResourceLiveness.class);
        private Clock clock = Clock.systemUTC();
        private AslExecutor.Sleeper sleeper = TimeUnit.NANOSECONDS::sleep;
        private Integer maxWaitSeconds;
        private RedshiftDataJsonHandler redshiftDataHandler;
        private ServiceRegistry serviceRegistry;
        private LambdaTaskAuthorizer lambdaTaskAuthorizer;
        private NestedTaskCredentials nestedTaskCredentials;
        private Duration expressMaxExecutionTime;
        private LongSupplier nanoTime;
        private AslExecutor.NestedWaiter nestedWaiter;
        private EmrTaskInvoker emrTaskInvoker;
        private EmrServerlessTaskInvoker emrServerlessTaskInvoker;
        private SageMakerTaskInvoker sageMakerTaskInvoker;
        private EventBridgeInvoker eventBridgeInvoker;
        private AslExecutor.HostResolver hostResolver;

        private Builder() {
        }

        Builder lambdaExecutor(LambdaExecutorService lambdaExecutor) {
            this.lambdaExecutor = lambdaExecutor;
            return this;
        }

        Builder functionStore(LambdaFunctionStore functionStore) {
            this.functionStore = functionStore;
            return this;
        }

        Builder targetResolver(LambdaTargetResolver targetResolver) {
            this.targetResolver = targetResolver;
            return this;
        }

        Builder dynamoDb(DynamoDbFacade dynamoDb) {
            this.dynamoDb = dynamoDb;
            return this;
        }

        Builder dynamoDbJsonHandler(DynamoDbJsonHandler dynamoDbJsonHandler) {
            this.dynamoDbJsonHandler = dynamoDbJsonHandler;
            return this;
        }

        Builder sqsJsonHandler(SqsJsonHandler sqsJsonHandler) {
            this.sqsJsonHandler = sqsJsonHandler;
            return this;
        }

        Builder snsJsonHandler(SnsJsonHandler snsJsonHandler) {
            this.snsJsonHandler = snsJsonHandler;
            return this;
        }

        Builder cloudFormationHandler(CloudFormationQueryHandler cloudFormationHandler) {
            this.cloudFormationHandler = cloudFormationHandler;
            return this;
        }

        Builder ec2Service(Ec2Service ec2Service) {
            this.ec2Service = ec2Service;
            return this;
        }

        Builder s3Service(S3Service s3Service) {
            this.s3Service = s3Service;
            return this;
        }

        Builder ecsService(EcsService ecsService) {
            this.ecsService = ecsService;
            return this;
        }

        Builder ecsJsonHandler(EcsJsonHandler ecsJsonHandler) {
            this.ecsJsonHandler = ecsJsonHandler;
            return this;
        }

        Builder eventBridgeHandler(EventBridgeHandler eventBridgeHandler) {
            this.eventBridgeHandler = eventBridgeHandler;
            return this;
        }

        Builder schedulerService(SchedulerService schedulerService) {
            this.schedulerService = schedulerService;
            return this;
        }

        Builder schedulerController(SchedulerController schedulerController) {
            this.schedulerController = schedulerController;
            return this;
        }

        Builder rdsDataService(RdsDataService rdsDataService) {
            this.rdsDataService = rdsDataService;
            return this;
        }

        Builder objectMapper(ObjectMapper objectMapper) {
            this.objectMapper = objectMapper;
            return this;
        }

        Builder jsonataEvaluator(JsonataEvaluator jsonataEvaluator) {
            this.jsonataEvaluator = jsonataEvaluator;
            return this;
        }

        Builder sfnService(Instance<StepFunctionsService> sfnService) {
            this.sfnService = sfnService;
            return this;
        }

        Builder config(EmulatorConfig config) {
            this.config = config;
            return this;
        }

        Builder vertx(Vertx vertx) {
            this.vertx = vertx;
            return this;
        }

        Builder customResourceLiveness(CustomResourceLiveness customResourceLiveness) {
            this.customResourceLiveness = customResourceLiveness;
            return this;
        }

        Builder clock(Clock clock) {
            this.clock = clock;
            return this;
        }

        Builder sleeper(AslExecutor.Sleeper sleeper) {
            this.sleeper = sleeper;
            return this;
        }

        Builder maxWaitSeconds(Integer maxWaitSeconds) {
            this.maxWaitSeconds = maxWaitSeconds;
            return this;
        }

        Builder redshiftDataHandler(RedshiftDataJsonHandler redshiftDataHandler) {
            this.redshiftDataHandler = redshiftDataHandler;
            return this;
        }

        Builder serviceRegistry(ServiceRegistry serviceRegistry) {
            this.serviceRegistry = serviceRegistry;
            return this;
        }

        Builder lambdaTaskAuthorizer(LambdaTaskAuthorizer lambdaTaskAuthorizer) {
            this.lambdaTaskAuthorizer = lambdaTaskAuthorizer;
            return this;
        }

        Builder nestedTaskCredentials(NestedTaskCredentials nestedTaskCredentials) {
            this.nestedTaskCredentials = nestedTaskCredentials;
            return this;
        }

        Builder expressMaxExecutionTime(Duration expressMaxExecutionTime) {
            this.expressMaxExecutionTime = expressMaxExecutionTime;
            return this;
        }

        Builder nestedWaiter(AslExecutor.NestedWaiter nestedWaiter) {
            this.nestedWaiter = nestedWaiter;
            return this;
        }

        Builder nanoTime(LongSupplier nanoTime) {
            this.nanoTime = nanoTime;
            return this;
        }

        Builder emrTaskInvoker(EmrTaskInvoker emrTaskInvoker) {
            this.emrTaskInvoker = emrTaskInvoker;
            return this;
        }

        Builder emrServerlessTaskInvoker(EmrServerlessTaskInvoker emrServerlessTaskInvoker) {
            this.emrServerlessTaskInvoker = emrServerlessTaskInvoker;
            return this;
        }

        Builder sageMakerTaskInvoker(SageMakerTaskInvoker sageMakerTaskInvoker) {
            this.sageMakerTaskInvoker = sageMakerTaskInvoker;
            return this;
        }

        Builder eventBridgeInvoker(EventBridgeInvoker eventBridgeInvoker) {
            this.eventBridgeInvoker = eventBridgeInvoker;
            return this;
        }

        Builder hostResolver(AslExecutor.HostResolver hostResolver) {
            this.hostResolver = hostResolver;
            return this;
        }

        AslExecutor build() {
            // With a Vertx, the constructor reads the TLS settings for the HTTP Task client; a plain mock has none.
            if (vertx != null && config.tls() == null) {
                when(config.tls()).thenReturn(mock(EmulatorConfig.TlsConfig.class));
            }
            return new AslExecutor(lambdaExecutor,
                    targetResolver != null ? targetResolver : new LambdaTargetResolver(functionStore, null),
                    dynamoDb, dynamoDbJsonHandler, sqsJsonHandler, snsJsonHandler, cloudFormationHandler,
                    ec2Service, s3Service, ecsService, ecsJsonHandler, eventBridgeHandler,
                    schedulerService, schedulerController, rdsDataService, objectMapper,
                    jsonataEvaluator != null ? jsonataEvaluator : new JsonataEvaluator(objectMapper),
                    sfnService, config, vertx, customResourceLiveness, clock, sleeper, maxWaitSeconds,
                    redshiftDataHandler, serviceRegistry,
                    nestedTaskCredentials != null ? nestedTaskCredentials : mock(NestedTaskCredentials.class),
                    lambdaTaskAuthorizer,
                    expressMaxExecutionTime,
                    nanoTime, null, emrTaskInvoker, emrServerlessTaskInvoker, sageMakerTaskInvoker, null, null,
                    nestedWaiter, eventBridgeInvoker, null, null,
                    hostResolver != null ? hostResolver : InetAddress::getAllByName);
        }
    }
}

package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.provisioners.CfnDynamicReferences;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceProvisioner;
import io.floci.aws.services.cloudformation.provisioners.CloudFormationResourceRegistry;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.ssm.SsmService;
import io.floci.aws.testing.InMemoryStorageFactory;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A real {@link CloudFormationService} over in-memory storage, and the steps that run a stack on it. */
public final class CloudFormationServiceFixture {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private CloudFormationServiceFixture() {
    }

    /** A service whose stacks are served by {@code provisioners} alone, through the real dispatcher and registry. */
    public static CloudFormationService create(CfnResourceProvisioner... provisioners) {
        return create(new CfnResourceDispatcher(JacksonConfig.jsonMapper(),
                new CloudFormationResourceRegistry(List.of(provisioners)), null, null));
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher) {
        return create(dispatcher, mock(S3Service.class), Clock.systemUTC(), new InMemoryStorageFactory(ACCOUNT));
    }

    public static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory) {
        return create(dispatcher, s3Service, clock, storageFactory, null);
    }

    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher) {
        return create(dispatcher, s3Service, clock, storageFactory, eventPublisher, null);
    }

    /** As above, with what decides who a stack operation's resource handler calls are made as. */
    static CloudFormationService create(CfnResourceDispatcher dispatcher, S3Service s3Service, Clock clock,
            StorageFactory storageFactory, CloudFormationEventPublisher eventPublisher,
            StackHandlerAuthorizer stackHandlers) {
        ObjectMapper objectMapper = JacksonConfig.jsonMapper();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.defaultAccountId()).thenReturn(ACCOUNT);
        RegionResolver regionResolver = mock(RegionResolver.class);
        when(regionResolver.getAccountId()).thenReturn(ACCOUNT);
        return new CloudFormationService(dispatcher, s3Service, mock(SsmService.class),
                mock(GetStackOutputRoleAuthorizer.class), new CfnDynamicReferences(null, null, objectMapper),
                objectMapper, config, regionResolver, clock, storageFactory, eventPublisher,
                new WaitConditionSignals(), stackHandlers);
    }

    /** Runs {@code template} as a change set of {@code type}, CREATE or UPDATE, and waits until the operation ends. */
    public static void deploy(CloudFormationService service, String stackName, String type, String template)
            throws Exception {
        deploy(service, stackName, type, template, Map.of());
    }

    /** As above, with values for the template's parameters. */
    static void deploy(CloudFormationService service, String stackName, String type, String template,
            Map<String, String> parameters) throws Exception {
        String changeSet = "change-" + UUID.randomUUID();
        service.createChangeSet(stackName, changeSet, type, template, null, parameters, List.of(), Map.of(), REGION,
                ACCOUNT);
        service.executeChangeSet(stackName, changeSet, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
    }

    public static Stack stack(CloudFormationService service, String stackName) {
        return service.describeStacks(stackName, REGION, ACCOUNT).getFirst();
    }

    /** Deploys a template of {@code resources} alone and asserts the status the stack ends in. */
    static void run(CloudFormationService service, String stackName, String type, String resources,
            String expectedStatus) throws Exception {
        deploy(service, stackName, type, "Resources:\n" + resources);
        Stack stack = stack(service, stackName);
        assertEquals(expectedStatus, stack.getStatus(), stack.getStatusReason());
    }

    /** Deletes the stack and asserts that the delete completes. */
    static void deleteStack(CloudFormationService service, String stackName) throws Exception {
        Stack deleted = stack(service, stackName);
        service.deleteStack(stackName, REGION, ACCOUNT).get(30, TimeUnit.SECONDS);
        assertEquals("DELETE_COMPLETE", deleted.getStatus(), deleted.getStatusReason());
    }

    /** Asserts that the resource failed once in the stack's history, with exactly {@code expectedReason}. */
    static void assertRefused(CloudFormationService service, String stackName, String logicalId,
            String expectedReason) {
        assertEquals(List.of(expectedReason), service.describeStackEvents(stackName, REGION).stream()
                .filter(event -> logicalId.equals(event.getLogicalResourceId()))
                .filter(event -> event.getResourceStatus().endsWith("_FAILED"))
                .map(StackEvent::getResourceStatusReason).toList());
    }

    /** The refusal of a {@code Fn::Cidr} count, as AWS's emulator evaluation suite records it for 300. */
    static String cidrCountRefusal(String count) {
        return "Template error: Template error: invalid count (" + count
                + ") of subnets requested. Count must be 1 to 256";
    }

    /** The refusal of a logical id a stack does not have; {@code stack} is the name or id the request gave. */
    static String missingStackResourceMessage(String logicalId, String stack) {
        return "Resource " + logicalId + " does not exist for stack " + stack;
    }

    /** How DescribeStackResources and ListStackResources refuse a stack that does not exist. */
    static String stackResourcesMissingStackMessage(String stack) {
        return "Stack with id " + stack + " does not exist";
    }

    /** DescribeStackResource's refusal of a stack that does not exist; its sibling calls word it differently. */
    static String describeStackResourceMissingStackMessage(String stack) {
        return "Stack '" + stack + "' does not exist";
    }

    /** What the Query handler answers DescribeStackResource with. */
    static Response describeStackResource(CloudFormationService service, String stackName, String logicalId,
            String region) {
        return query(service, "DescribeStackResource",
                Map.of("StackName", stackName, "LogicalResourceId", logicalId), region);
    }

    /** What the Query handler answers {@code action} with. */
    static Response query(CloudFormationService service, String action, Map<String, String> params, String region) {
        return new CloudFormationQueryHandler(service, null, null, null, null)
                .handle(action, new MultivaluedHashMap<>(params), region);
    }
}

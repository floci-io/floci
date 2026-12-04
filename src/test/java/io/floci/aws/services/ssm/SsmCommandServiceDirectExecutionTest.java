package io.floci.aws.services.ssm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ssm.model.Command;
import io.floci.aws.services.ssm.model.CommandInvocation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmCommandServiceDirectExecutionTest {

    private final ObjectMapper objectMapper = JacksonConfig.jsonMapper();
    private final RegionResolver regionResolver = mock(RegionResolver.class);

    @BeforeEach
    void requestRegion() {
        when(regionResolver.getRegion()).thenReturn("us-west-2");
    }


    @Test
    void agentRegistrationChecksEc2BackingOnFirstRegistrationOnly() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        when(executor.isContainerBacked("mi-agent-only")).thenReturn(false);

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        String registration = """
                {
                  "InstanceId": "mi-agent-only",
                  "AgentName": "amazon-ssm-agent",
                  "IPAddress": "172.17.0.9"
                }
                """;
        service.updateInstanceInformation(objectMapper.readTree(registration), "us-west-2");
        service.updateInstanceInformation(objectMapper.readTree(registration), "us-west-2");

        verify(executor, times(1)).isContainerBacked("mi-agent-only");
        assertEquals(1, service.describeInstanceInformation("us-west-2").size());
        assertEquals("mi-agent-only", service.describeInstanceInformation("us-west-2").getFirst().getInstanceId());
    }

    @Test
    void directExecutionCompletesCommandWithoutQueuedAgentMessage() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "Success", "hello\n", "", 0, start, end)));

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("InProgress", command.getStatus());
        assertEquals("In Progress", command.getStatusDetails());
        assertEquals(0, command.getCompletedCount());
        assertEquals("Success", waitForCommandStatus(service, command.getCommandId(), "us-west-2"));

        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2");
        assertEquals("Success", invocation.getStatus());
        assertEquals(0, invocation.getResponseCode());
        assertEquals("hello\n", invocation.getStandardOutputContent());
        assertEquals(start, invocation.getExecutionStartDateTime());
        assertEquals(end, invocation.getExecutionEndDateTime());
        assertTrue(service.getMessages("i-container", "request-id", 30).isEmpty());
    }

    @Test
    void unsupportedDirectExecutionFallsBackToAgentQueue() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        when(executor.supports(any(), eq("i-agent"), eq("AWS-RunShellScript"))).thenReturn(false);

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-agent"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("InProgress", command.getStatus());
        assertEquals("In Progress", command.getStatusDetails());
        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-agent", "us-west-2");
        assertEquals("Pending", invocation.getStatus());
        assertEquals(1, service.getMessages("i-agent", "request-id", 30).size());
    }

    @Test
    void unavailableInstanceFailsQueuedCommandInvocation() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        when(executor.supports(any(), eq("i-stale"), eq("AWS-RunShellScript"))).thenReturn(false);

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-stale"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals(1, service.failActiveInvocationsForInstance("us-west-2", "i-stale", "Undeliverable"));

        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-stale", "us-west-2");
        assertEquals("Failed", invocation.getStatus());
        assertEquals("Undeliverable", invocation.getStatusDetails());
        assertEquals(-1, invocation.getResponseCode());
        assertEquals("Failed", service.listCommands(command.getCommandId(), null, "us-west-2").getFirst().getStatus());
        assertTrue(service.getMessages("i-stale", "request-id", 30).isEmpty());
    }

    @Test
    void unavailableInstancesFailQueuedCommandInvocationsInBulk() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        when(executor.supports(any(), any(), eq("AWS-RunShellScript"))).thenReturn(false);

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-stale-a", "i-stale-b", "i-active"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals(2, service.failActiveInvocationsForInstances(
                "us-west-2", Set.of("i-stale-a", "i-stale-b"), "Undeliverable"));

        assertEquals("Failed", service.getCommandInvocation(command.getCommandId(), "i-stale-a", "us-west-2").getStatus());
        assertEquals("Failed", service.getCommandInvocation(command.getCommandId(), "i-stale-b", "us-west-2").getStatus());
        assertEquals("Pending", service.getCommandInvocation(command.getCommandId(), "i-active", "us-west-2").getStatus());
        assertTrue(service.getMessages("i-stale-a", "request-id", 30).isEmpty());
        assertTrue(service.getMessages("i-stale-b", "request-id", 30).isEmpty());
        assertEquals(1, service.getMessages("i-active", "request-id", 30).size());
    }

    @Test
    void directTimeoutMarksCommandTimedOut() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:30Z");
        when(executor.supports(any(), eq("i-timeout"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-timeout"), eq("AWS-RunShellScript"), any(), eq(30)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "TimedOut", "", "Timed out after 30s", -1, start, end)));

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-timeout"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["sleep 100"],
                    "executionTimeout": ["30"]
                  },
                  "TimeoutSeconds": 30
                }
                """), "us-west-2");

        assertEquals("TimedOut", waitForCommandStatus(service, command.getCommandId(), "us-west-2"));
        Command updatedCommand = service.listCommands(command.getCommandId(), null, "us-west-2").getFirst();
        assertEquals("Execution Timed Out", updatedCommand.getStatusDetails());

        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-timeout", "us-west-2");
        assertEquals("TimedOut", invocation.getStatus());
        assertEquals("Execution Timed Out", invocation.getStatusDetails());
        assertEquals(-1, invocation.getResponseCode());
        assertEquals("Timed out after 30s", invocation.getStandardErrorContent());
    }

    @Test
    void cancelAndConcurrentRollup_areMutuallyExclusiveForTheSameCommand() throws Exception {
        // Regression: even with the self-consistency fix above, cancelCommand's own status +
        // statusDetails write could still land entirely inside updateCommandStatus's window between
        // ITS two field writes - leaving status=Cancelled but statusDetails reflecting the rollup's
        // stale completion status, or the reverse. Both methods now synchronize on the shared Command
        // object (commandStore's get() always returns the same instance for a key) before touching
        // its status fields, so the two calls can't interleave with each other at all, closing this
        // regardless of which field either one happens to write first.
        //
        // Proving this directly rather than by timing: commandStore.put() is called from inside the
        // synchronized block in both methods and is a real interception point (unlike the two setter
        // calls themselves), so a spy can force updateCommandStatus's finalize write to block while
        // it still holds the lock, and assert a concurrent cancelCommand call blocks too rather than
        // racing past it - the same style already used to prove the code-volume lock in
        // ContainerLauncherTest's cleanupAndAConcurrentRollback... test.
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-race"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-race"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "Success", "done\n", "", 0, start, end)));

        CountDownLatch rollupHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseRollup = new CountDownLatch(1);
        AccountAwareStorageBackend<Command> realCommandStore = AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<Command> commandStore = spy(realCommandStore);
        doAnswer(invocation -> {
            Command value = invocation.getArgument(1);
            // Only the finalize write (status=Success) blocks - the initial creation put (status=
            // InProgress) must go through immediately, or sendCommand itself would never return.
            if ("Success".equals(value.getStatus())) {
                rollupHoldingLock.countDown();
                assertTrue(releaseRollup.await(10, TimeUnit.SECONDS),
                        "test did not release the rollup in time");
            }
            return invocation.callRealMethod();
        }).when(commandStore).put(any(), any());

        SsmCommandService service = new SsmCommandService(
                new SingleCommandStoreFactory(commandStore), objectMapper, regionResolver, executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-race"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hi"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertTrue(rollupHoldingLock.await(5, TimeUnit.SECONDS), "rollup never reached its blocking put()");

        AtomicBoolean cancelReturned = new AtomicBoolean(false);
        Thread cancelThread = new Thread(() -> {
            service.cancelCommand(command.getCommandId(), null, "us-west-2");
            cancelReturned.set(true);
        });
        cancelThread.start();

        try {
            awaitBlockedIn(cancelThread, SsmCommandService.class, "cancelCommand");
        } finally {
            releaseRollup.countDown();
            cancelThread.join(5000);
        }
        assertTrue(cancelReturned.get(), "cancelCommand should complete once the rollup releases the lock");

        Command finalCommand = service.listCommands(command.getCommandId(), null, "us-west-2").getFirst();
        assertEquals("Cancelled", finalCommand.getStatus());
        assertEquals("Cancelled", finalCommand.getStatusDetails());
    }

    @Test
    void listCommandsBlocksWhileARollupHoldsTheCommandLock() throws Exception {
        // Regression flagged in review on PR #2477: even with writers now synchronized against each
        // other, SsmJsonHandler.commandToNode() (the ListCommands serializer) used to read Status and
        // StatusDetails from the same live, shared Command object without taking that same lock. A
        // ListCommands call whose two field reads straddled a concurrent writer's update could observe
        // a torn pair - e.g. Status read before the writer's change, StatusDetails read after it
        // completes - reporting a combination that was never actually true at any single instant. This
        // is plausibly the actual path #2264 was originally observed through, since a customer polls
        // status via ListCommands, not the internal rollup directly.
        //
        // Proven the same way as the writer-vs-writer case: commandStore.put() is called from inside
        // the synchronized block that guards the write, so a spy can force the rollup to block while
        // still holding the lock, and this asserts a concurrent ListCommands call (which now also
        // synchronizes on the same object before reading) blocks too rather than observing a torn read.
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-race"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-race"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "Success", "done\n", "", 0, start, end)));

        CountDownLatch rollupHoldingLock = new CountDownLatch(1);
        CountDownLatch releaseRollup = new CountDownLatch(1);
        AccountAwareStorageBackend<Command> realCommandStore = AccountAwareStorageBackend.inMemory("000000000000");
        AccountAwareStorageBackend<Command> commandStore = spy(realCommandStore);
        doAnswer(invocation -> {
            Command value = invocation.getArgument(1);
            if ("Success".equals(value.getStatus())) {
                rollupHoldingLock.countDown();
                assertTrue(releaseRollup.await(10, TimeUnit.SECONDS),
                        "test did not release the rollup in time");
            }
            return invocation.callRealMethod();
        }).when(commandStore).put(any(), any());

        SsmCommandService commandService = new SsmCommandService(
                new SingleCommandStoreFactory(commandStore), objectMapper, regionResolver, executor);
        SsmJsonHandler jsonHandler = new SsmJsonHandler(mock(SsmService.class), commandService, objectMapper,
                null, mock(SsmSessionJsonHandler.class));

        Command command = commandService.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-race"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hi"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertTrue(rollupHoldingLock.await(5, TimeUnit.SECONDS), "rollup never reached its blocking put()");

        ObjectNode listRequest = objectMapper.createObjectNode().put("CommandId", command.getCommandId());
        AtomicBoolean listReturned = new AtomicBoolean(false);
        Thread listThread = new Thread(() -> {
            jsonHandler.handle("ListCommands", listRequest, "us-west-2", null, null);
            listReturned.set(true);
        });
        listThread.start();

        try {
            awaitBlockedIn(listThread, SsmJsonHandler.class, "commandToNode");
        } finally {
            releaseRollup.countDown();
            listThread.join(5000);
        }
        assertTrue(listReturned.get(), "ListCommands should complete once the rollup releases the lock");
    }

    @Test
    void concurrentInstanceCompletions_neverLeaveStatusAndStatusDetailsInconsistent() throws Exception {
        // Regression for #2264: commandStore is a plain ConcurrentHashMap-backed InMemoryStorage
        // whose get() returns the SAME shared Command object on every call, not a defensive copy. A
        // multi-instance command's last two instances completing at (nearly) the same moment can both
        // observe "all done" and both enter updateCommandStatus's finalize branch concurrently on that
        // one shared object. The finalize branch used to re-read command.getStatus() instead of the
        // local variable it had just computed, so whichever thread's write landed last could leave
        // statusDetails reflecting a DIFFERENT status than the one actually stored - exactly the
        // reported symptom (status=TimedOut, statusDetails=In Progress).
        //
        // A CyclicBarrier forces every instance's mocked completion to release as close to
        // simultaneously as Java threads allow, with many instances (not just two) and many trials
        // to make several concurrently reaching the finalize branch as likely as this test can make
        // it. In practice even 1200 such attempts (12 instances x 100 trials) never landed a thread
        // exactly between the old code's setStatus() and its re-read of getStatus() - that gap is a
        // few nanoseconds of adjacent bytecode, far narrower than normal thread-scheduling
        // granularity in a clean, uncontended test JVM. That matches the issue's own report (passes
        // locally, only flakes under real CI load, where GC pauses and dozens of other tests
        // competing for CPU create far more scheduling noise than this test can reproduce alone).
        // This test therefore isn't a fails-before/passes-after reproduction of the historical bug;
        // it's a standing invariant check that concurrent completions never leave status and
        // statusDetails disagreeing, which the fix satisfies by construction: statusDetails is now
        // computed from a local variable no other thread can touch, so the specific TOCTOU window
        // is closed regardless of scheduling, not merely made statistically unlikely to hit.
        int instanceCount = 12;
        int trials = 100;
        for (int trial = 0; trial < trials; trial++) {
            SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
            Instant start = Instant.parse("2026-06-07T00:00:00Z");
            Instant end = Instant.parse("2026-06-07T00:00:01Z");
            CyclicBarrier barrier = new CyclicBarrier(instanceCount);
            List<String> instanceIds = new ArrayList<>();
            for (int i = 0; i < instanceCount; i++) {
                String instanceId = "i-" + i;
                instanceIds.add(instanceId);
                when(executor.supports(any(), eq(instanceId), eq("AWS-RunShellScript"))).thenReturn(true);
                when(executor.executeIfSupported(any(), eq(instanceId), eq("AWS-RunShellScript"), any(), eq(3600)))
                        .thenAnswer(invocation -> {
                            barrier.await(5, TimeUnit.SECONDS);
                            return Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                                    "Success", "done\n", "", 0, start, end));
                        });
            }

            SsmCommandService service = new SsmCommandService(
                    new InMemoryStorageFactory(), objectMapper, regionResolver, executor);

            ObjectNode request = objectMapper.createObjectNode();
            ArrayNode instanceIdsNode = request.putArray("InstanceIds");
            instanceIds.forEach(instanceIdsNode::add);
            request.put("DocumentName", "AWS-RunShellScript");
            request.putObject("Parameters").putArray("commands").add("echo hi");
            request.put("TimeoutSeconds", 60);

            Command command = service.sendCommand(request, "us-west-2");

            String finalStatus = waitForCommandStatus(service, command.getCommandId(), "us-west-2");
            Command updated = service.listCommands(command.getCommandId(), null, "us-west-2").getFirst();
            assertEquals("Success", finalStatus, "trial " + trial + ": command status");
            assertEquals("Success", updated.getStatus(), "trial " + trial + ": command status on re-fetch");
            assertEquals("Success", updated.getStatusDetails(), "trial " + trial + ": statusDetails must match status");
        }
    }

    @Test
    void mixedDirectAndQueuedTargetsRemainInProgress() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.supports(any(), eq("i-agent"), eq("AWS-RunShellScript"))).thenReturn(false);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "Success", "done\n", "", 0, start, end)));

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container", "i-agent"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo done"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("InProgress", command.getStatus());
        assertEquals("In Progress", command.getStatusDetails());
        // The invocation turns Success before the command rollup runs, so wait on the rollup itself.
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertEquals(1,
                service.listCommands(command.getCommandId(), null, "us-west-2").getFirst().getCompletedCount()));
        assertEquals(0, service.listCommands(command.getCommandId(), null, "us-west-2").getFirst().getErrorCount());
        assertEquals("Success",
                service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2").getStatus());
        assertEquals("Pending",
                service.getCommandInvocation(command.getCommandId(), "i-agent", "us-west-2").getStatus());
        assertEquals(1, service.getMessages("i-agent", "request-id", 30).size());
    }

    @Test
    void directExecutionReturnsBeforeContainerCommandCompletes() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenAnswer(invocation -> {
                    started.countDown();
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                    return Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                            "Success", "done\n", "", 0, start, end));
                });

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["sleep 1 && echo done"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("InProgress", command.getStatus());
        assertEquals("In Progress", command.getStatusDetails());
        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2");
        assertEquals("InProgress", invocation.getStatus());
        assertEquals("In Progress", invocation.getStatusDetails());
        assertTrue(started.await(5, TimeUnit.SECONDS));

        release.countDown();
        assertEquals("Success", waitForCommandStatus(service, command.getCommandId(), "us-west-2"));
    }

    @Test
    void directExecutionThatBecomesUnsupportedFallsBackToAgentQueue() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.empty());

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("InProgress", command.getStatus());
        assertEquals(1, waitForMessageCount(service, "i-container"));
        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2");
        assertEquals("Pending", invocation.getStatus());
        assertEquals("Pending", invocation.getStatusDetails());
    }

    @Test
    void directExecutionUsesAwsOutputLimitsFromBeginning() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        String stdout = "o".repeat(24_010) + "tail";
        String stderr = "e".repeat(8_010) + "tail";
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenReturn(Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                        "Failed", stdout, stderr, 1, Instant.parse("2026-06-07T00:00:00Z"), Instant.parse("2026-06-07T00:00:01Z"))));

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(),
                objectMapper,
                regionResolver,
                executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["printf output"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertEquals("Failed", waitForCommandStatus(service, command.getCommandId(), "us-west-2"));
        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2");
        assertEquals(24_000, invocation.getStandardOutputContent().length());
        assertEquals(8_000, invocation.getStandardErrorContent().length());
        assertEquals("o".repeat(24_000), invocation.getStandardOutputContent());
        assertEquals("e".repeat(8_000), invocation.getStandardErrorContent());
    }

    @Test
    void everyDirectExecutionTargetStartsAtOnceOnAVirtualThread() throws Exception {
        int instanceCount = Runtime.getRuntime().availableProcessors() * 4 + 16;
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        CountDownLatch allStarted = new CountDownLatch(instanceCount);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean ranOnPlatformThread = new AtomicBoolean();
        when(executor.supports(any(), any(), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), any(), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenAnswer(invocation -> {
                    if (!Thread.currentThread().isVirtual()) {
                        ranOnPlatformThread.set(true);
                    }
                    allStarted.countDown();
                    assertTrue(release.await(30, TimeUnit.SECONDS), "test did not release executions in time");
                    return Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                            "Success", "done\n", "", 0, start, end));
                });

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(), objectMapper, regionResolver, executor);

        // SendCommand takes at most 50 InstanceIds, so the burst is split across several commands.
        List<Command> commands = new ArrayList<>();
        for (int first = 0; first < instanceCount; first += 50) {
            ObjectNode request = objectMapper.createObjectNode();
            ArrayNode instanceIdsNode = request.putArray("InstanceIds");
            for (int i = first; i < Math.min(first + 50, instanceCount); i++) {
                instanceIdsNode.add("i-burst-" + i);
            }
            request.put("DocumentName", "AWS-RunShellScript");
            request.putObject("Parameters").putArray("commands").add("sleep 60");
            request.put("TimeoutSeconds", 60);
            commands.add(service.sendCommand(request, "us-west-2"));
        }

        try {
            assertTrue(allStarted.await(10, TimeUnit.SECONDS), (instanceCount - allStarted.getCount())
                    + " of " + instanceCount + " targets started while every earlier target was still running");
            assertFalse(ranOnPlatformThread.get(), "a direct execution held a platform thread");
        } finally {
            release.countDown();
        }
        for (Command command : commands) {
            assertEquals("Success", waitForCommandStatus(service, command.getCommandId(), "us-west-2"));
        }
    }

    @Test
    void invocationFailedDuringDirectExecutionStaysFailedWhenExecutionFallsBackToAgentQueue() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        CountDownLatch executing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executionThread = new AtomicReference<>();
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenAnswer(invocation -> {
                    executionThread.set(Thread.currentThread());
                    executing.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS), "test did not release execution in time");
                    return Optional.empty();
                });

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(), objectMapper, regionResolver, executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["echo hello"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertTrue(executing.await(10, TimeUnit.SECONDS), "direct execution did not start");
        assertEquals(1, service.failActiveInvocationsForInstance("us-west-2", "i-container", "Undeliverable"));
        release.countDown();
        assertTrue(executionThread.get().join(Duration.ofSeconds(10)), "direct execution did not finish");

        CommandInvocation invocation = service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2");
        assertEquals("Failed", invocation.getStatus());
        assertTrue(service.getMessages("i-container", "request-id", 30).isEmpty());
    }

    @Test
    void invocationCancelledDuringDirectExecutionStaysCancelledWhenExecutionFinishes() throws Exception {
        SsmDirectCommandExecutor executor = mock(SsmDirectCommandExecutor.class);
        CountDownLatch executing = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicReference<Thread> executionThread = new AtomicReference<>();
        Instant start = Instant.parse("2026-06-07T00:00:00Z");
        Instant end = Instant.parse("2026-06-07T00:00:01Z");
        when(executor.supports(any(), eq("i-container"), eq("AWS-RunShellScript"))).thenReturn(true);
        when(executor.executeIfSupported(any(), eq("i-container"), eq("AWS-RunShellScript"), any(), eq(3600)))
                .thenAnswer(invocation -> {
                    executionThread.set(Thread.currentThread());
                    executing.countDown();
                    assertTrue(release.await(10, TimeUnit.SECONDS), "test did not release execution in time");
                    return Optional.of(new SsmDirectCommandExecutor.ExecutionResult(
                            "Success", "done\n", "", 0, start, end));
                });

        SsmCommandService service = new SsmCommandService(
                new InMemoryStorageFactory(), objectMapper, regionResolver, executor);

        Command command = service.sendCommand(objectMapper.readTree("""
                {
                  "InstanceIds": ["i-container"],
                  "DocumentName": "AWS-RunShellScript",
                  "Parameters": {
                    "commands": ["sleep 60"]
                  },
                  "TimeoutSeconds": 60
                }
                """), "us-west-2");

        assertTrue(executing.await(10, TimeUnit.SECONDS), "direct execution did not start");
        service.cancelCommand(command.getCommandId(), null, "us-west-2");
        release.countDown();
        assertTrue(executionThread.get().join(Duration.ofSeconds(10)), "direct execution did not finish");

        assertEquals("Cancelled",
                service.getCommandInvocation(command.getCommandId(), "i-container", "us-west-2").getStatus());
    }

    private static void awaitBlockedIn(Thread worker, Class<?> owner, String method) {
        await(owner.getSimpleName() + "." + method + " waiting for the command").atMost(Duration.ofSeconds(5))
                .failFast("worker finished before blocking on the command", () -> !worker.isAlive())
                .until(() -> {
                    if (worker.getState() != Thread.State.BLOCKED) {
                        return false;
                    }
                    StackTraceElement[] stack = worker.getStackTrace();
                    return stack.length > 0 && stack[0].getClassName().equals(owner.getName())
                            && stack[0].getMethodName().equals(method);
                });
    }

    private static String waitForCommandStatus(SsmCommandService service, String commandId, String region) {
        return await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(20))
                .until(() -> service.listCommands(commandId, null, region).getFirst().getStatus(),
                        status -> !"InProgress".equals(status));
    }

    private static int waitForMessageCount(SsmCommandService service, String instanceId) {
        return await().atMost(Duration.ofSeconds(5)).pollInterval(Duration.ofMillis(20))
                .until(() -> service.getMessages(instanceId, "request-id", 30).size(), count -> count > 0);
    }

    private static final class InMemoryStorageFactory extends StorageFactory {
        private InMemoryStorageFactory() {
            super(null, null);
        }

        @Override
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            return AccountAwareStorageBackend.inMemory("000000000000");
        }
    }

    /** Like InMemoryStorageFactory, but hands out a caller-supplied backend for ssm-commands.json
     *  specifically, so a test can wrap it (e.g. via Mockito spy) to control its timing. */
    private static final class SingleCommandStoreFactory extends StorageFactory {
        private final AccountAwareStorageBackend<Command> commandStore;

        private SingleCommandStoreFactory(AccountAwareStorageBackend<Command> commandStore) {
            super(null, null);
            this.commandStore = commandStore;
        }

        @Override
        @SuppressWarnings("unchecked")
        public <V> AccountAwareStorageBackend<V> create(String serviceName, String fileName,
                                                    TypeReference<Map<String, V>> typeReference) {
            if ("ssm-commands.json".equals(fileName)) {
                return (AccountAwareStorageBackend<V>) commandStore;
            }
            return AccountAwareStorageBackend.inMemory("000000000000");
        }
    }
}

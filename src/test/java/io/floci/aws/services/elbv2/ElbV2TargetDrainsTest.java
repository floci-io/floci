package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.elbv2.ElbV2ServiceTest.target;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ElbV2TargetDrainsTest {

    private static final String GROUP_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/drains/0123456789abcdef";
    private static final TargetDescription TARGET = target("10.0.0.1", 8080);
    private static final TargetDescription OTHER_PORT = target("10.0.0.1", 8081);

    private final ElbV2DrainTimers timers = new ElbV2DrainTimers();
    private final ElbV2TargetDrains drains = timers.drains;
    private final TargetGroup group = new TargetGroup();

    ElbV2TargetDrainsTest() {
        group.setTargets(new ArrayList<>(List.of(TARGET, OTHER_PORT)));
    }

    @Test
    void closingWhatIsOpenToATargetClosesItsConnectionsOnly() {
        AtomicInteger closed = new AtomicInteger();
        AtomicInteger others = new AtomicInteger();
        List.of(open(), open()).forEach(connection -> connection.closeWith(closed::incrementAndGet));
        drains.open(GROUP_ARN, OTHER_PORT, group).closeWith(others::incrementAndGet);
        drains.open(GROUP_ARN + "-other", TARGET, group).closeWith(others::incrementAndGet);

        closeTarget();
        closeTarget();

        assertEquals(2, closed.get());
        assertEquals(0, others.get());
    }

    @Test
    void aConnectionClosedBeforeItSaysHowIsClosedAsSoonAsItDoes() {
        ElbV2TargetDrains.Connection connection = open();
        closeTarget();
        AtomicInteger request = new AtomicInteger();
        AtomicInteger tunnel = new AtomicInteger();

        connection.closeWith(request::incrementAndGet);
        connection.closeWith(tunnel::incrementAndGet);

        assertEquals(1, request.get());
        assertEquals(1, tunnel.get());
    }

    @Test
    void aConnectionThatIsDoneIsForgottenAndNeverClosed() {
        AtomicInteger closed = new AtomicInteger();
        ElbV2TargetDrains.Connection connection = open();
        connection.closeWith(closed::incrementAndGet);
        open().done();

        connection.done();
        connection.done();
        connection.close();
        connection.closeWith(closed::incrementAndGet);

        assertEquals(0, closed.get());
        assertTrue(drains.openTo(GROUP_ARN, TARGET, group).isEmpty());
    }

    @Test
    void atRunsItsTaskOnceTheTimeHasCome() {
        AtomicInteger later = runAfter(Duration.ofSeconds(2));
        AtomicInteger past = runAfter(Duration.ofSeconds(-1));
        assertEquals(1, past.get());
        assertEquals(0, later.get());

        timers.advance(Duration.ofMillis(1999));
        assertEquals(0, later.get());
        timers.advance(Duration.ofMillis(1));
        assertEquals(1, later.get());
    }

    @Test
    void aTargetThatIsNotRegisteredIsRefusedAndNothingIsRecorded() {
        TargetDescription deregistered = target("10.0.0.2", 8080);

        assertNull(drains.open(GROUP_ARN, deregistered, group));

        assertTrue(drains.openTo(GROUP_ARN, deregistered, group).isEmpty());
    }

    @Test
    void aConnectionIsRecordedBeforeItChecksWhetherItsTargetIsStillRegistered() throws Exception {
        AtomicReference<List<TargetDescription>> current = new AtomicReference<>(new ArrayList<>(List.of(TARGET, OTHER_PORT)));
        CountDownLatch checking = new CountDownLatch(1);
        CountDownLatch proceed = new CountDownLatch(1);
        TargetGroup slowGroup = new TargetGroup() {
            @Override
            public List<TargetDescription> getTargets() {
                checking.countDown();
                try {
                    proceed.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                return current.get();
            }
        };
        AtomicReference<ElbV2TargetDrains.Connection> opened = new AtomicReference<>();
        Thread worker = new Thread(() -> opened.set(drains.open(GROUP_ARN, TARGET, slowGroup)));
        worker.start();
        assertTrue(checking.await(5, TimeUnit.SECONDS));
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertEquals(1, drains.openTo(GROUP_ARN, TARGET, slowGroup).size()));
        current.set(new ArrayList<>(List.of(OTHER_PORT)));
        proceed.countDown();
        worker.join(5000);

        assertNull(opened.get());
        assertTrue(drains.openTo(GROUP_ARN, TARGET, slowGroup).isEmpty());
    }

    @Test
    void openToLeavesOutWhatOpensAfterIt() {
        ElbV2TargetDrains.Connection before = open();

        List<ElbV2TargetDrains.Connection> openBefore = drains.openTo(GROUP_ARN, TARGET, group);
        open();

        assertEquals(List.of(before), openBefore);
    }

    @Test
    void atNeverRunsItsTaskBeforeTheTimeComesWhenLessThanAMillisecondIsLeft() {
        AtomicInteger runs = runAfter(Duration.ofNanos(250_000));
        assertEquals(0, runs.get());

        timers.advance(Duration.ofMillis(1));

        assertEquals(1, runs.get());
    }

    @Test
    void atWaitsAgainWhenItsTimerFiresEarly() {
        AtomicInteger runs = runAfter(Duration.ofSeconds(2));

        timers.fireEarly();

        assertEquals(0, runs.get());
        assertEquals(1, timers.pending());
        timers.advance(Duration.ofSeconds(2));
        assertEquals(1, runs.get());
    }

    private ElbV2TargetDrains.Connection open() {
        return drains.open(GROUP_ARN, TARGET, group);
    }

    private void closeTarget() {
        drains.openTo(GROUP_ARN, TARGET, group).forEach(ElbV2TargetDrains.Connection::close);
    }

    /** Counts the runs of a task {@code at} is given for {@code wait} from now. */
    private AtomicInteger runAfter(Duration wait) {
        AtomicInteger runs = new AtomicInteger();
        drains.at(timers.clock.instant().plus(wait), runs::incrementAndGet);
        return runs;
    }
}

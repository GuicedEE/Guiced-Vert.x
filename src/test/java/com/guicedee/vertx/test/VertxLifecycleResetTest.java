// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.client.Environment;
import com.guicedee.client.services.lifecycle.IGuicePreDestroy;
import com.guicedee.vertx.VertXPostStartup;
import com.guicedee.vertx.VertxEventDefinition;
import com.guicedee.vertx.VertxEventOptions;
import com.guicedee.vertx.spi.VertXPreStartup;
import com.guicedee.vertx.spi.VerticleBuilder;
import com.guicedee.vertx.spi.VertxConsumersStartup;
import com.guicedee.vertx.spi.VertxEventRegistry;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Owner-level evidence for the Vert.x lifecycle reset (GuicedEE/Guiced-Vert.x#7).
 * <p>
 * Each case drives the production owner ({@link VertXPreStartup} through its registered shutdown hook) with
 * disposable in-memory fixtures. Quiescence is asserted from live JVM thread counts and from per-generation
 * callback counters, never from log output.
 */
class VertxLifecycleResetTest {
    private static final String BUS_ADDRESS = "lifecycle.reset.bus";
    private static final String VERTICLE_ADDRESS = "lifecycle.reset.verticle";
    private static final String GROUP_ADDRESS = "lifecycle.reset.group";
    private static final String POOL = "lifecycle-reset-pool";

    @TempDir
    Path directory;

    private Properties original;
    private int baseline;

    private static IGuicePreDestroy<?> hook() {
        return java.util.ServiceLoader.load(IGuicePreDestroy.class).stream()
                .filter(provider -> provider.type() == VertXPostStartup.class)
                .findFirst()
                .orElseThrow()
                .get();
    }

    @BeforeEach
    void isolate() throws Exception {
        original = (Properties) System.getProperties().clone();
        hook().onDestroy();
        System.getProperties().keySet().removeIf(key -> key.toString().startsWith("VERTX_"));
        System.setProperty("user.dir", directory.toString());
        System.setProperty("GUICEDEE_DISCOVERY_MODE", "spi");
        Files.writeString(directory.resolve(".env"), "");
        Environment.reloadDotEnv();
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.OFF;
        baseline = settledThreadCount();
    }

    @AfterEach
    void restore() throws Exception {
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.OFF;
        try {
            hook().onDestroy();
        } finally {
            System.setProperties(original);
            Environment.reloadDotEnv();
        }
    }

    // ---------------------------------------------------------------- helpers

    private static Vertx start() throws Exception {
        for (var future : new VertXPreStartup().onStartup()) await(future);
        return VertXPreStartup.getVertx();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    private static void awaitTrue(BooleanSupplier condition, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) fail("Timed out waiting for: " + message);
            Thread.sleep(20);
        }
    }

    private static List<String> vertxThreads() {
        return Thread.getAllStackTraces().keySet().stream()
                .filter(Thread::isAlive)
                .map(Thread::getName)
                .filter(name -> name.startsWith("vert.x-") || name.startsWith("vertx-") || name.startsWith(POOL))
                .sorted()
                .collect(Collectors.toList());
    }

    private static long threadsNamed(String prefix) {
        return vertxThreads().stream().filter(name -> name.startsWith(prefix)).count();
    }

    /** Waits for two identical samples so threads that are still unwinding are not counted as a baseline. */
    private static int settledThreadCount() throws InterruptedException {
        int previous = -1;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            int current = vertxThreads().size();
            if (current == previous) return current;
            previous = current;
            Thread.sleep(200);
        }
        return vertxThreads().size();
    }

    private void assertQuiescent(String when) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (vertxThreads().size() > baseline && System.nanoTime() < deadline) Thread.sleep(50);
        assertEquals(baseline, vertxThreads().size(), when + ": leaked threads " + vertxThreads());
    }

    /** Everything one generation owns, with counters that prove which generation received which callback. */
    private static final class Generation {
        final Vertx vertx;
        final AtomicInteger starts = new AtomicInteger();
        final AtomicInteger stops = new AtomicInteger();
        final AtomicInteger verticleHits = new AtomicInteger();
        final AtomicInteger busHits = new AtomicInteger();
        final AtomicInteger ticks = new AtomicInteger();
        final AtomicReference<Boolean> workerContextOwnedByGeneration = new AtomicReference<>();
        final AtomicReference<String> workerThread = new AtomicReference<>();
        String deployment;
        long timer;
        WorkerExecutor executor;

        Generation(Vertx vertx) {
            this.vertx = vertx;
        }

        Generation deploy(int workerPoolSize) throws Exception {
            var self = this;
            deployment = await(vertx.deployVerticle(new AbstractVerticle() {
                @Override
                public void start(Promise<Void> ready) {
                    starts.incrementAndGet();
                    vertx.eventBus().consumer(VERTICLE_ADDRESS, message -> verticleHits.incrementAndGet());
                    ready.complete();
                }

                @Override
                public void stop(Promise<Void> done) {
                    // Slow, asynchronous stop: shutdown must wait for it rather than abandon it.
                    vertx.setTimer(200, ignored -> {
                        stops.incrementAndGet();
                        done.complete();
                    });
                }
            }));
            // A consumer registered on the Vert.x event bus directly (no verticle owns it) and a periodic timer.
            vertx.eventBus().consumer(BUS_ADDRESS, message -> busHits.incrementAndGet());
            timer = vertx.setPeriodic(20, ignored -> ticks.incrementAndGet());
            executor = vertx.createSharedWorkerExecutor(POOL, workerPoolSize);
            await(executor.<Void>executeBlocking(() -> {
                Context context = Vertx.currentContext();
                self.workerContextOwnedByGeneration.set(context != null && context.owner() == self.vertx);
                self.workerThread.set(Thread.currentThread().getName());
                return null;
            }));
            return this;
        }

        void publish() {
            vertx.eventBus().publish(VERTICLE_ADDRESS, "probe");
            vertx.eventBus().publish(BUS_ADDRESS, "probe");
        }
    }

    // ------------------------------------------------------------------ tests

    @Test
    void ownedGenerationsAreFullyReleasedAndSecondGenerationUsesChangedSettings() throws Exception {
        System.setProperty("VERTX_EVENT_LOOP_POOL_SIZE", "2");
        System.setProperty("VERTX_WORKER_POOL_SIZE", "3");
        Vertx first = start();
        assertEquals(2, EnvironmentOptionsObserver.observed.getEventLoopPoolSize());
        assertEquals(3, EnvironmentOptionsObserver.observed.getWorkerPoolSize());
        assertTrue(VertXPreStartup.ready());

        Generation a = new Generation(first).deploy(2);
        a.publish();
        awaitTrue(() -> a.verticleHits.get() == 1 && a.busHits.get() == 1 && a.ticks.get() > 2, "A callbacks");
        assertTrue(a.workerContextOwnedByGeneration.get(), "worker task must run in a context owned by A");
        assertTrue(a.workerThread.get().startsWith(POOL), a.workerThread.get());
        assertTrue(vertxThreads().size() > baseline, "A must have created threads");
        assertTrue(threadsNamed("vert.x-eventloop-thread") <= 2, vertxThreads().toString());
        Context staleContext = first.getOrCreateContext();

        long began = System.nanoTime();
        hook().onDestroy();
        assertTrue(TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began) < 15, "teardown must be bounded");

        // Quiescence of generation A.
        assertEquals(1, a.stops.get(), "the slow verticle stop must be awaited exactly once");
        assertFalse(VertXPreStartup.ready());
        assertThrows(IllegalStateException.class, VertXPreStartup::getVertx);
        assertTrue(VertxEventRegistry.getRegisteredAddresses().isEmpty());
        assertTrue(VertxEventRegistry.getEventConsumerDefinitions().isEmpty());
        assertTrue(VerticleBuilder.getVerticlePackages().isEmpty());
        int ticksAtClose = a.ticks.get();
        var late = new AtomicInteger();
        try {
            staleContext.runOnContext(ignored -> late.incrementAndGet());
        } catch (RuntimeException rejected) {
            // Rejection is also an acceptable way for a closed runtime to refuse new work.
        }
        Thread.sleep(250);
        assertEquals(ticksAtClose, a.ticks.get(), "A's periodic timer must stay stopped");
        assertEquals(0, late.get(), "a context captured from A must not run work after A is closed");
        assertQuiescent("after A");

        // Generation B with changed settings.
        System.setProperty("VERTX_EVENT_LOOP_POOL_SIZE", "3");
        System.setProperty("VERTX_WORKER_POOL_SIZE", "5");
        Vertx second = start();
        assertNotSame(first, second);
        assertEquals(3, EnvironmentOptionsObserver.observed.getEventLoopPoolSize());
        assertEquals(5, EnvironmentOptionsObserver.observed.getWorkerPoolSize());
        Generation b = new Generation(second).deploy(4);
        b.publish();
        awaitTrue(() -> b.verticleHits.get() == 1 && b.busHits.get() == 1, "B callbacks");
        Thread.sleep(150);
        assertEquals(1, b.verticleHits.get(), "exactly one verticle callback in B");
        assertEquals(1, b.busHits.get(), "exactly one bus callback in B");
        assertEquals(1, a.verticleHits.get(), "A must not receive B's messages");
        assertEquals(1, a.busHits.get());
        assertEquals(ticksAtClose, a.ticks.get());
        assertTrue(b.workerContextOwnedByGeneration.get());
        assertTrue(
                threadsNamed("vert.x-eventloop-thread") <= 3,
                "only B's event loops may exist: " + vertxThreads());

        hook().onDestroy();
        assertEquals(1, b.stops.get());
        assertEquals(1, a.stops.get(), "A must not be stopped again by B's teardown");
        assertQuiescent("after B");
    }

    @Test
    void callerSuppliedInstanceIsNeverClosedByOwnedResets() throws Exception {
        Vertx borrowed = Vertx.vertx();
        try {
            Generation caller = new Generation(borrowed).deploy(2);
            int borrowedThreads = settledThreadCount();
            assertTrue(borrowedThreads > baseline);

            Vertx ownedA = start();
            assertNotSame(borrowed, ownedA);
            hook().onDestroy();
            assertEquals(borrowedThreads, settledThreadCount(), "A's teardown must not touch the caller's threads");
            System.setProperty("VERTX_EVENT_LOOP_POOL_SIZE", "1");
            Vertx ownedB = start();
            assertNotSame(borrowed, ownedB);
            assertNotSame(ownedA, ownedB);
            hook().onDestroy();
            assertEquals(borrowedThreads, settledThreadCount(), "B's teardown must not touch the caller's threads");

            // The caller's runtime still delivers, ticks and has its deployment intact.
            assertEquals(0, caller.stops.get(), "the caller's verticle must not be stopped");
            assertTrue(borrowed.deploymentIDs().contains(caller.deployment));
            int ticks = caller.ticks.get();
            caller.publish();
            awaitTrue(
                    () -> caller.verticleHits.get() == 1 && caller.busHits.get() == 1 && caller.ticks.get() > ticks,
                    "caller runtime keeps working");
            assertTrue(await(caller.executor.<Boolean>executeBlocking(() -> Vertx.currentContext() != null)));
        } finally {
            await(borrowed.close());
        }
        assertQuiescent("after the caller closed its own instance");
    }

    @Test
    void failedStartupsLeaveNothingBehindAndRetryAfterDestroyUsesFreshState() throws Exception {
        // Failure while composing options.
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.FAIL_OPTIONS;
        var failed = new VertXPreStartup().onStartup();
        var failure = assertThrows(ExecutionException.class, () -> await(failed.getFirst()));
        assertEquals("fixture-options-failure", failure.getCause().getMessage());
        assertEquals(baseline, vertxThreads().size());
        // Characterisation: a failed start is retained until the owner is destroyed.
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.OFF;
        assertThrows(ExecutionException.class, () -> await(new VertXPreStartup().onStartup().getFirst()));
        hook().onDestroy();

        // Failure when the clustered runtime cannot join: nothing may be left running.
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.FAIL_CLUSTER_JOIN;
        var clusterFailed = new VertXPreStartup().onStartup();
        assertThrows(ExecutionException.class, () -> await(clusterFailed.getFirst()));
        hook().onDestroy();
        assertQuiescent("after failed clustered start");

        // A clean generation works afterwards and is reclaimed too.
        LifecycleFixtureConfigurator.mode = LifecycleFixtureConfigurator.Mode.OFF;
        Vertx vertx = start();
        Generation g = new Generation(vertx).deploy(2);
        g.publish();
        awaitTrue(() -> g.busHits.get() == 1, "fresh runtime after failed starts");
        hook().onDestroy();
        assertEquals(1, g.stops.get());
        assertQuiescent("after recovery generation");
    }

    @Test
    void eventConsumerGroupsAreReleasedAndRedeployedWithChangedInstanceCounts() throws Exception {
        Vertx first = start();
        var deliveriesA = new AtomicInteger();
        registerGroup(first, GroupA.class, deliveriesA);
        await(first.deployVerticle(groupParent(first, GroupA.class)));
        first.eventBus().publish(GROUP_ADDRESS, "one");
        awaitTrue(() -> deliveriesA.get() >= 2, "A group deliveries");
        Thread.sleep(150);
        assertEquals(2, deliveriesA.get(), "one publish reaches each of A's two instances exactly once");
        assertTrue(VertxEventRegistry.getRegisteredAddresses().contains(GROUP_ADDRESS));

        hook().onDestroy();
        assertTrue(VertxEventRegistry.getRegisteredAddresses().isEmpty(), "address reservation must be released");
        assertTrue(VertxEventRegistry.getEventConsumerDefinitions().isEmpty());
        assertQuiescent("after consumer group A");

        Vertx second = start();
        var deliveriesB = new AtomicInteger();
        registerGroup(second, GroupB.class, deliveriesB);
        await(second.deployVerticle(groupParent(second, GroupB.class)));
        second.eventBus().publish(GROUP_ADDRESS, "two");
        awaitTrue(() -> deliveriesB.get() >= 3, "B group deliveries");
        Thread.sleep(150);
        assertEquals(3, deliveriesB.get(), "B's changed instance count (3) applies, with no stale A consumers");
        assertEquals(2, deliveriesA.get(), "A's consumers must not receive B's message");
        hook().onDestroy();
        assertQuiescent("after consumer group B");
    }

    /** Teardown is bounded: a stuck verticle stop yields a failure, is not hidden, and can still complete later. */
    @Test
    void stuckStopFailsBoundedAndRuntimeCanBeRestartedOnceItCompletes() throws Exception {
        Vertx vertx = start();
        var release = Promise.<Void>promise();
        await(vertx.deployVerticle(new AbstractVerticle() {
            @Override
            public void stop(Promise<Void> done) {
                release.future().onComplete(done);
            }
        }));
        long began = System.nanoTime();
        assertThrows(IllegalStateException.class, () -> hook().onDestroy());
        long seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - began);
        assertTrue(seconds >= 19 && seconds < 40, "expected the 20s bound, took " + seconds + "s");

        // While the previous generation is still stopping a new start is refused instead of overlapping it.
        assertThrows(ExecutionException.class, () -> await(new VertXPreStartup().onStartup().getFirst()));
        release.complete();
        await(VertXPreStartup.closeVertx());
        assertQuiescent("after the stuck stop released");
        Vertx next = start();
        assertNotSame(vertx, next);
        hook().onDestroy();
        assertQuiescent("after restart");
    }

    // ------------------------------------------------------- consumer groups

    private static void registerGroup(Vertx vertx, Class<?> type, AtomicInteger deliveries) throws Exception {
        var method = type.getMethod("consume");
        VertxEventRegistry.getEventConsumerDefinitions().put(GROUP_ADDRESS, method.getAnnotation(VertxEventDefinition.class));
        VertxEventRegistry.getEventConsumerMethods().put(GROUP_ADDRESS, method);
        VertxEventRegistry.getEventConsumerMethodClasses().put(GROUP_ADDRESS, type);
        // Observe real per-consumer routing without bootstrapping application services.
        vertx.eventBus().addInboundInterceptor(delivery -> {
            if (GROUP_ADDRESS.equals(delivery.message().address())) deliveries.incrementAndGet();
            else delivery.next();
        });
    }

    private static AbstractVerticle groupParent(Vertx vertx, Class<?> type) {
        return new AbstractVerticle() {
            @Override
            public void start(Promise<Void> ready) {
                new VertxConsumersStartup().start(ready, vertx, this, type.getPackageName());
            }
        };
    }

    public static class GroupA {
        @VertxEventDefinition(value = GROUP_ADDRESS, options = @VertxEventOptions(instances = 2))
        public void consume() {}
    }

    public static class GroupB {
        @VertxEventDefinition(value = GROUP_ADDRESS, options = @VertxEventOptions(instances = 3))
        public void consume() {}
    }
}

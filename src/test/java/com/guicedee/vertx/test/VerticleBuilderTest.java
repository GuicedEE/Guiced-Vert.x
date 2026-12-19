// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.vertx.spi.VertXPreStartup;
import com.guicedee.vertx.spi.VerticleBuilder;
import fixtures.vertx.ParentVerticle;
import fixtures.vertx.worker.WorkerStartup;
import io.vertx.core.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class VerticleBuilderTest {
    private static final String PARENT = ParentVerticle.class.getPackageName();
    private static final String CHILD = WorkerStartup.class.getPackageName();
    private static final String THREADING_MODEL = "VERTX_VERTICLE_THREADING_MODEL";
    private static final String WORKER_TIME_UNIT = "VERTX_VERTICLE_MAX_WORKER_EXECUTE_TIME_UNIT";
    private String previousThreadingModel;
    private String previousTimeUnit;

    @BeforeEach
    void start() throws Exception {
        TestFixtureDiscovery.use(ParentVerticle.class, WorkerStartup.class);
        previousThreadingModel = System.getProperty(THREADING_MODEL);
        previousTimeUnit = System.getProperty(WORKER_TIME_UNIT);
        System.setProperty(THREADING_MODEL, "invalid-threading-model");
        System.setProperty(WORKER_TIME_UNIT, "invalid-time-unit");
        await(new VertXPreStartup().onStartup().getFirst());
    }

    @AfterEach
    void stop() throws Exception {
        try {
            new VertXPreStartup().onDestroy();
        } finally {
            WorkerStartup.onStart = null;
            TestFixtureDiscovery.use();
            TestGuiceContext.instance().destroy();
            restore(THREADING_MODEL, previousThreadingModel);
            restore(WORKER_TIME_UNIT, previousTimeUnit);
        }
    }

    @Test
    void nestedWorkerOwnsItsStartupAndDeploymentWaitsForReadiness() throws Exception {
        var started = new CompletableFuture<WorkerStartup.Invocation>();
        var calls = new AtomicInteger();
        WorkerStartup.onStart = invocation -> {
            calls.incrementAndGet();
            started.complete(invocation);
        };

        var builder = new VerticleBuilder();
        var deployed = builder.findVerticles();
        var deployments = VerticleBuilder.getVerticleFutures();
        var child = started.get(10, TimeUnit.SECONDS);
        try {
            assertEquals(Set.of("", PARENT, CHILD), deployed.keySet());
            assertEquals(deployed.keySet(), deployments.keySet());
            assertEquals(CHILD, child.assignedPackage());
            assertTrue(child.workerThread(), "invalid overrides should fall back to the package's worker model");
            await(deployments.get(PARENT));
            await(deployments.get(""));
            assertFalse(deployments.get(CHILD).isComplete());
        } finally {
            child.ready().tryComplete();
        }
        var childDeployment = await(deployments.get(CHILD));
        assertEquals(deployed, builder.findVerticles());
        assertEquals(childDeployment, await(deployments.get(CHILD)));
        assertEquals(1, calls.get());
        assertEquals("coverage-child", VerticleBuilder.getVerticleAnnotation(WorkerStartup.class).orElseThrow().value());
        assertEquals("coverage-parent", VerticleBuilder.getVerticleAnnotation(ParentVerticle.class).orElseThrow().value());
        assertTrue(VerticleBuilder.getVerticleAnnotation(getClass()).isEmpty());
    }

    @Test
    void aThrowingHookFailsItsDeploymentAndOtherVerticlesStillStart() throws Exception {
        var expected = new IllegalStateException("fixture hook failure");
        WorkerStartup.onStart = invocation -> { throw expected; };

        new VerticleBuilder().findVerticles();
        var deployments = VerticleBuilder.getVerticleFutures();
        var failure = assertThrows(ExecutionException.class, () -> await(deployments.get(CHILD)));
        assertSame(expected, failure.getCause());
        assertNotNull(await(deployments.get(PARENT)));
        assertNotNull(await(deployments.get("")));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private static void restore(String property, String value) {
        if (value == null) {
            System.clearProperty(property);
        } else {
            System.setProperty(property, value);
        }
    }
}

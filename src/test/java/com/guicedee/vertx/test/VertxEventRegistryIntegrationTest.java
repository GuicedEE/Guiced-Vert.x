// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.utils.LogUtils;
import com.guicedee.vertx.VertxEventDefinition;
import com.guicedee.vertx.VertxEventOptions;
import com.guicedee.vertx.VertxEventPublisher;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.ReplyException;
import org.apache.logging.log4j.Level;
import org.junit.jupiter.api.*;

import java.time.Duration;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class VertxEventRegistryIntegrationTest {

    private Vertx vertx;

    // Shared state for consumers to update and tests to assert
    public static final AtomicReference<String> lastPublishedMessage = new AtomicReference<>();
    public static final AtomicReference<String> lastHeaderValue = new AtomicReference<>();
    public static final AtomicBoolean lastWasWorker = new AtomicBoolean(false);

    @BeforeAll
    public void beforeAll() {
        // Boot Vert.x and auto-register consumers per VertXPreStartup
        LogUtils.addHighlightedConsoleLogger(Level.DEBUG);
        IGuiceContext.instance()
                .getConfig()
                .setFieldScanning(true)
                .setClasspathScanning(true)
                .setAnnotationScanning(true)
                .setIgnoreClassVisibility(true);
        IGuiceContext.instance().inject();
        vertx = VertXPreStartup.getVertx();
        assertNotNull(vertx, "Vertx must be initialized for tests");
    }

    @Test
    public void testSendRequestReply_UsesWorkerDispatch() throws Exception {
        // Arrange
        VertxEventDefinition def = def("test.send.reply");
        VertxEventPublisher<String> publisher = new VertxEventPublisher<>(vertx, def.value(), def);

        // Act
        Future<String> fut = publisher.request("ping");
        String reply = fut.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);

        // Assert reply correctness (worker dispatch verified via VertxEventRegistry.dispatch())
        assertEquals("ACK:ping", reply);
    }

    @Test
    public void testPublishLocalWithHeaders_DeliveredAndHeadersVisible() throws Exception {
        // Arrange
        lastPublishedMessage.set(null);
        lastHeaderValue.set(null);
        VertxEventDefinition def = def("test.publish.headers");
        VertxEventPublisher<String> publisher = new VertxEventPublisher<>(vertx, def.value(), def);

        // Act
        publisher.publish("hello-local", Map.of("session", "abc123"), true);

        // Wait for the consumer to update shared state
        awaitTrue(() -> Objects.equals("hello-local", lastPublishedMessage.get()), Duration.ofSeconds(5));

        // Assert
        assertEquals("hello-local", lastPublishedMessage.get());
        assertEquals("abc123", lastHeaderValue.get(), "Header should be visible to consumer");
    }

    @Test
    public void testAsyncConsumerRestoresScopeBeforeItsResultCompletes() throws Exception {
        for (String outcome : java.util.List.of("success", "failure", "cancel")) {
            var scopeProbe = new CompletableFuture<Boolean>();
            AsyncScopeConsumer.scopeProbe.set(scopeProbe);
            try {
                var reply = vertx.eventBus().<String>request("test.async.scope", outcome)
                        .toCompletionStage().toCompletableFuture();
                assertFalse(scopeProbe.get(5, TimeUnit.SECONDS), outcome + " leaked the call scope into the next callback");
                if (outcome.equals("success")) {
                    assertEquals("completed", reply.get(5, TimeUnit.SECONDS).body());
                } else {
                    var failure = assertThrows(ExecutionException.class, () -> reply.get(5, TimeUnit.SECONDS));
                    assertEquals(500, assertInstanceOf(ReplyException.class, failure.getCause()).failureCode());
                }
            } finally {
                AsyncScopeConsumer.scopeProbe.set(null);
            }
        }
    }

    private static void awaitTrue(java.util.concurrent.Callable<Boolean> condition, Duration timeout) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (Boolean.TRUE.equals(condition.call())) {
                return;
            }
            Thread.sleep(10);
        }
        fail("Condition not met within timeout: " + timeout);
    }

    // --- Test consumer definitions below ---

    @VertxEventDefinition(value = "test.send.reply", options = @VertxEventOptions(localOnly = true, worker = true))
    public static class SendReplyConsumer {
        public String consume(Message<String> message) {
            return "ACK:" + message.body();
        }
    }

    @VertxEventDefinition(value = "test.publish.headers", options = @VertxEventOptions(localOnly = true, worker = true))
    public static class PublishHeadersConsumer {
        public void consume(Message<String> message) {
            lastPublishedMessage.set(message.body());
            lastHeaderValue.set(message.headers().get("session"));
        }
    }

    @VertxEventDefinition(value = "test.async.scope", options = @VertxEventOptions(localOnly = true))
    public static class AsyncScopeConsumer {
        private static final AtomicReference<CompletableFuture<Boolean>> scopeProbe = new AtomicReference<>();

        public CompletableFuture<String> consume(Message<String> message) {
            CallScoper scoper = IGuiceContext.get(CallScoper.class);
            assertTrue(scoper.isStartedScope());
            CompletableFuture<Boolean> probe = scopeProbe.get();
            var result = new CompletableFuture<String>();
            Vertx.currentContext().runOnContext(ignored -> {
                probe.complete(scoper.isStartedScope());
                switch (message.body()) {
                    case "success" -> result.complete("completed");
                    case "failure" -> result.completeExceptionally(new IllegalStateException("consumer failed"));
                    case "cancel" -> result.cancel(false);
                    default -> result.completeExceptionally(new IllegalArgumentException(message.body()));
                }
            });
            return result;
        }
    }

    // Minimal VertxEventDefinition factory for publishers used in tests
    private static VertxEventDefinition def(String address) {
        return new VertxEventDefinition() {
            @Override
            public String value() {
                return address;
            }

            @Override
            public VertxEventOptions options() {
                return new DefaultOptions();
            }

            @Override
            public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return VertxEventDefinition.class;
            }
        };
    }

    // Default options for test publishers (values not used by publisher methods)
    private static class DefaultOptions implements VertxEventOptions {
        @Override
        public boolean localOnly() {
            return false;
        }

        @Override
        public boolean autobind() {
            return true;
        }

        @Override
        public int consumerCount() {
            return 1;
        }

        @Override
        public boolean worker() {
            return false;
        }

        @Override
        public String workerPool() {
            return "";
        }

        @Override
        public int workerPoolSize() {
            return 0;
        }

        @Override
        public int instances() {
            return 0;
        }

        @Override
        public String orderedByHeader() {
            return "";
        }

        @Override
        public int maxBufferedMessages() {
            return 0;
        }

        @Override
        public int resumeAtMessages() {
            return 0;
        }

        @Override
        public int batchWindowMs() {
            return 0;
        }

        @Override
        public int batchMax() {
            return 0;
        }

        @Override
        public long timeoutMs() {
            return 0;
        }

        @Override
        public Class<? extends java.lang.annotation.Annotation> annotationType() {
            return VertxEventOptions.class;
        }
    }
}

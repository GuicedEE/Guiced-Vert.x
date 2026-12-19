// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.vertx.VertxEventDefinition;
import com.guicedee.vertx.VertxEventOptions;
import com.guicedee.vertx.spi.VertXPreStartup;
import com.guicedee.vertx.spi.VertxEventRegistry;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import io.vertx.core.eventbus.ReplyException;
import io.vertx.core.eventbus.ReplyFailure;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VertxEventDispatchTest {
    private static Vertx vertx;

    @BeforeAll
    static void start() {
        TestGuiceContext.instance().inject();
        vertx = VertXPreStartup.getVertx();
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            await(VertXPreStartup.closeVertx());
        } finally {
            TestGuiceContext.instance().destroy();
        }
    }

    @Test
    void eventLoopRepliesWithEachAsyncResultIncludingNull() throws Exception {
        assertEquals("uni:ping", request("uni", String.class, "ping"));
        assertEquals("future:ping", request("future", String.class, "ping"));
        assertEquals("completion:ping", request("completion", String.class, "ping"));
        assertNull(request("future", String.class, "empty"));
    }

    @Test
    void eventLoopDispatchUsesTheRuntimeSuppliedByItsCaller() throws Exception {
        var independent = Vertx.vertx();
        try {
            assertEquals("independent:ping", request(independent, "runtime", String.class, "ping"));
        } finally {
            await(independent.close());
        }
    }

    @Test
    void eventLoopReportsThrownAndAsyncFailuresToTheRequester() throws Exception {
        assertRecipientFailure("throwing", "thrown failure");
        assertRecipientFailure("uni", "uni failure");
        assertRecipientFailure("future", "future failure");
        assertRecipientFailure("completion", "completion failure");
    }

    @Test
    void namedAndDefaultWorkersReplyFromWorkerThreadsAndReportFailures() throws Exception {
        assertEquals("named:ping", request("namedWorker", String.class, "ping"));
        assertEquals("default:ping", request("defaultWorker", String.class, "ping"));
        assertRecipientFailure("namedWorker", "worker failure");
    }

    @Test
    void convertsGenericMessageBodiesAndListElements() throws Exception {
        var item = new JsonObject().put("label", "apple");
        assertEquals("coverage.dispatch.dto:apple", request("dto", Message.class, item));
        assertEquals("[apple, pear]", request("list", List.class,
                new JsonArray().add(item).add(new JsonObject().put("label", "pear"))));
        assertEquals("[]", request("list", List.class, new JsonArray()));
    }

    private static void assertRecipientFailure(String method, String detail) {
        var failure = assertThrows(ExecutionException.class, () -> request(method, String.class, "fail"));
        var reply = assertInstanceOf(ReplyException.class, failure.getCause());
        assertEquals(ReplyFailure.RECIPIENT_FAILURE, reply.failureType());
        assertEquals(500, reply.failureCode());
        assertEquals(detail, reply.getMessage());
    }

    private static Object request(String name, Class<?> parameter, Object body) throws Exception {
        return request(vertx, name, parameter, body);
    }

    private static Object request(Vertx runtime, String name, Class<?> parameter, Object body) throws Exception {
        String address = "coverage.dispatch." + name;
        var method = Fixture.class.getMethod(name, parameter);
        var options = method.getAnnotation(VertxEventDefinition.class);
        var consumer = runtime.eventBus().localConsumer(address)
                .handler(message -> VertxEventRegistry.dispatch(runtime, message, method, Fixture.class, options));
        try {
            await(consumer.completion());
            return await(runtime.eventBus().request(address, body)).body();
        } finally {
            await(consumer.unregister());
        }
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    public static class Fixture {
        public String runtime(String body) {
            var owner = Vertx.currentContext().owner();
            return (owner == vertx ? "shared:" : "independent:") + body;
        }

        public Uni<String> uni(String body) {
            return "fail".equals(body) ? Uni.createFrom().failure(new IllegalArgumentException("uni failure"))
                    : Uni.createFrom().item("uni:" + body);
        }

        public Future<String> future(String body) {
            return switch (body) {
                case "fail" -> Future.failedFuture("future failure");
                case "empty" -> Future.succeededFuture();
                default -> Future.succeededFuture("future:" + body);
            };
        }

        public CompletableFuture<String> completion(String body) {
            return "fail".equals(body) ? CompletableFuture.failedFuture(new IllegalArgumentException("completion failure"))
                    : CompletableFuture.completedFuture("completion:" + body);
        }

        public String throwing(String body) {
            throw new IllegalArgumentException("thrown failure");
        }

        @VertxEventDefinition(value = "coverage.fixture.named", options = @VertxEventOptions(
                autobind = false, worker = true, workerPool = "coverage-workers", workerPoolSize = 1))
        public String namedWorker(String body) {
            if ("fail".equals(body)) {
                throw new IllegalArgumentException("worker failure");
            }
            return (Context.isOnWorkerThread() ? "named:" : "unexpected thread:") + body;
        }

        @VertxEventDefinition(value = "coverage.fixture.default", options = @VertxEventOptions(
                autobind = false, worker = true))
        public CompletableFuture<String> defaultWorker(String body) {
            return CompletableFuture.completedFuture((Context.isOnWorkerThread() ? "default:" : "unexpected thread:") + body);
        }

        public String dto(Message<Item> message) {
            return message.address() + ":" + message.body().label();
        }

        public String list(List<Item> items) {
            return items.stream().map(Item::label).toList().toString();
        }
    }

    public record Item(String label) {}
}

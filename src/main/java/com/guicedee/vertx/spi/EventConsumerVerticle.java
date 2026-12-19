// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import com.guicedee.vertx.VertxEventDefinition;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.eventbus.MessageConsumer;
import lombok.extern.log4j.Log4j2;

import java.lang.reflect.Method;

@Log4j2
public class EventConsumerVerticle extends AbstractVerticle {

    private final String address;
    private final VertxEventDefinition definition;
    private final Method targetMethod;
    private final Class<?> targetClass;
    private final Runnable onStop;
    private MessageConsumer<?> consumer;

    public EventConsumerVerticle(
            String address, VertxEventDefinition definition, Method targetMethod, Class<?> targetClass) {
        this(address, definition, targetMethod, targetClass, () -> {});
    }

    EventConsumerVerticle(
            String address,
            VertxEventDefinition definition,
            Method targetMethod,
            Class<?> targetClass,
            Runnable onStop) {
        this.address = address;
        this.definition = definition;
        this.targetMethod = targetMethod;
        this.targetClass = targetClass;
        this.onStop = onStop;
    }

    @Override
    public void start(Promise<Void> startPromise) {
        try {
            boolean localOnly = definition != null && definition.options().localOnly();
            if (localOnly) {
                consumer = vertx.eventBus().localConsumer(address);
            } else {
                consumer = vertx.eventBus().consumer(address);
            }

            consumer.handler(message -> vertx.runOnContext(
                    ignored -> VertxEventRegistry.dispatchConsumerMessage(
                            vertx, message, targetMethod, targetClass, definition)));

            log.debug(
                    "Registered consumer on address '{}' in verticle {} (localOnly={})",
                    address,
                    this.getClass().getSimpleName(),
                    localOnly);
            consumer.completion().onComplete(startPromise);
        } catch (RuntimeException t) {
            log.error("Failed to start EventConsumerVerticle for {}", address, t);
            startPromise.tryFail(t);
        }
    }

    @Override
    public void stop(Promise<Void> stopPromise) {
        if (consumer == null) {
            onStop.run();
            stopPromise.tryComplete();
        } else {
            consumer.unregister().onComplete(result -> {
                onStop.run();
                stopPromise.handle(result);
            });
        }
    }
}

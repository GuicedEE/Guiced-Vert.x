// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx;

import com.google.inject.*;
import com.google.inject.name.Names;
import com.guicedee.client.services.lifecycle.IGuiceModule;
import com.guicedee.vertx.spi.VertXPreStartup;
import com.guicedee.vertx.spi.VertxEventRegistry;
import io.vertx.core.Vertx;
import lombok.extern.log4j.Log4j2;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.util.HashSet;
import java.util.Set;

/**
 * Guice module that exposes a shared Vert.x instance and binds event consumers
 * and publishers discovered by {@link VertxEventRegistry}.
 * <p>
 * Bindings are created once per address and exposed for injection, with
 * generic-aware publishers produced via the registry metadata.
 */
@Log4j2
public class VertXModule extends AbstractModule implements IGuiceModule<VertXModule> {
    // Set to track which addresses have already been bound
    private static final Set<String> boundAddresses = new HashSet<>();

    @Override
    protected void configure() {
        try {
            VertxEventRegistry.scanAndRegisterEvents();
        } catch (RuntimeException failure) {
            log.warn("Unable to scan Vert.x event definitions", failure);
        }

        bind(Vertx.class).toInstance(VertXPreStartup.getVertx());
        VertxEventRegistry.getEventConsumerClass().forEach((address, type) -> {
            if (VertxEventRegistry.getEventConsumerDefinitions().containsKey(address)) {
                bindClassConsumer(address, type);
            }
        });
        VertxEventRegistry.getEventConsumerMethodClasses().forEach(this::bindMethodConsumer);
        VertxEventRegistry.getEventPublisherDefinitions().forEach(this::bindPublisher);
    }

    private <T> void bindClassConsumer(String address, Class<T> type) {
        if (boundAddresses.add("consumer:" + address)) {
            bind(type).in(Singleton.class);
            bind(Key.get(type, Names.named(address))).to(type);
        }
    }

    private void bindMethodConsumer(String address, Class<?> type) {
        if (boundAddresses.add("method:" + address)) {
            bind(type).in(Singleton.class);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void bindPublisher(String address, VertxEventDefinition definition) {
        if (!boundAddresses.add("publisher:" + address)) {
            return;
        }
        Key<?> key = VertxEventRegistry.getEventPublisherKeys().get(address);
        Type referenceType = publisherReferenceType(key);
        Provider<VertxEventPublisher<?>> provider =
                () -> new VertxEventPublisher<>(VertXPreStartup.getVertx(), address, definition, referenceType);
        bind((Key) key).toProvider((Provider) provider).in(Singleton.class);
        bind(Key.get(VertxEventPublisher.class, Names.named(address))).to((Key<? extends VertxEventPublisher>) key);
    }

    private static Type publisherReferenceType(Key<?> key) {
        if (key.getTypeLiteral().getType() instanceof ParameterizedType parameterized) {
            Type[] arguments = parameterized.getActualTypeArguments();
            if (arguments.length > 0) {
                return arguments[0];
            }
        }
        return Object.class;
    }
}

// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import com.guicedee.vertx.VertxEventDefinition;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import lombok.extern.log4j.Log4j2;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

/**
 * Verticle startup hook that registers event consumers scoped to the
 * verticle's assigned package.
 */
@Log4j2
public class VertxConsumersStartup implements VerticleStartup<VertxConsumersStartup> {
    @Override
    public void start(Promise<Void> startPromise, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
        Future.<Void>future(ready -> {
            Predicate<String> includeByPackage = VertxEventRegistry.consumerPackageFilter(
                    assignedPackage, VerticleBuilder.getAnnotatedPrefixes());
            List<Future<?>> deployments = new ArrayList<>();
            VertxEventRegistry.getEventConsumerDefinitions().forEach((address, definition) ->
                    deployments.add(Future.<String>future(deployment ->
                                    deployConsumer(vertx, address, definition, includeByPackage).onComplete(deployment))
                            .onFailure(failure -> log.error("Failed to deploy consumer for {}", address, failure))));
            Future.all(deployments).<Void>mapEmpty().onComplete(ready);
        }).onComplete(startPromise);
    }

    private static Future<String> deployConsumer(
            Vertx vertx, String address, VertxEventDefinition definition, Predicate<String> includeByPackage) {
        if (!definition.options().autobind()) {
            return Future.succeededFuture();
        }

        Class<?> consumerClass = VertxEventRegistry.getEventConsumerClass().get(address);
        if (consumerClass != null) {
            if (!includeByPackage.test(consumerClass.getPackageName())) {
                return Future.succeededFuture();
            }
            return deployConsumers(vertx, address, definition, consumeMethod(address, consumerClass), consumerClass,
                    deploymentOptions(definition, consumerClass));
        }

        Class<?> targetClass = VertxEventRegistry.getEventConsumerMethodClasses().get(address);
        Method targetMethod = VertxEventRegistry.getEventConsumerMethods().get(address);
        if (targetClass == null || targetMethod == null) {
            return Future.failedFuture(new IllegalStateException("No consumer target for " + address));
        }
        if (!includeByPackage.test(targetClass.getPackageName())) {
            return Future.succeededFuture();
        }
        return deployConsumers(vertx, address, definition, targetMethod, targetClass,
                deploymentOptions(definition, targetClass));
    }

    private static Method consumeMethod(String address, Class<?> targetClass) {
        try {
            return targetClass.getMethod("consume", Message.class);
        } catch (NoSuchMethodException missing) {
            throw new IllegalStateException("No consume(Message) method for " + address, missing);
        }
    }

    private static DeploymentOptions deploymentOptions(VertxEventDefinition definition, Class<?> targetClass) {
        var event = definition.options();
        int instances = Math.max(1, event.instances() > 0 ? event.instances() : event.consumerCount());
        var deployment = new DeploymentOptions().setInstances(instances);
        if (event.worker()) {
            applyWorkerPool(deployment, event.workerPool(), event.workerPoolSize());
        }
        if (deployment.getWorkerPoolName() == null || deployment.getWorkerPoolName().isEmpty()) {
            VerticleBuilder.getVerticleAnnotation(targetClass).ifPresent(annotation -> {
                if (annotation.value() != null && !annotation.value().isEmpty()) {
                    applyWorkerPool(deployment, annotation.value(), annotation.workerPoolSize());
                }
            });
        }
        return deployment;
    }

    private static void applyWorkerPool(DeploymentOptions deployment, String name, int size) {
        if (name != null && !name.isEmpty()) {
            deployment.setWorkerPoolName(name);
        }
        if (size > 0) {
            deployment.setWorkerPoolSize(size);
        }
    }

    private static Future<String> deployConsumers(
            Vertx vertx,
            String address,
            com.guicedee.vertx.VertxEventDefinition definition,
            java.lang.reflect.Method method,
            Class<?> targetClass,
            DeploymentOptions options) {
        // Reserve the entire group, not each instance: overlapping package startups must not
        // deploy a second group, but every intentional instance must register its own consumer.
        var registered = VertxEventRegistry.getRegisteredAddresses();
        if (!registered.add(address)) {
            return Future.succeededFuture();
        }
        var remaining = new java.util.concurrent.atomic.AtomicInteger(options.getInstances());
        var released = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable release = () -> {
            if (released.compareAndSet(false, true)) registered.remove(address);
        };
        Runnable stopped = () -> {
            if (remaining.decrementAndGet() == 0) release.run();
        };
        return Future.<String>future(deployed ->
                vertx.deployVerticle(() -> new EventConsumerVerticle(address, definition, method, targetClass, stopped),
                        options).onComplete(deployed)).onFailure(ignored -> release.run());
    }
}

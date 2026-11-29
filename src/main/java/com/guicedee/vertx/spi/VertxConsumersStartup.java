package com.guicedee.vertx.spi;

import io.vertx.core.AbstractVerticle;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.eventbus.Message;
import lombok.extern.log4j.Log4j2;

import java.util.ArrayList;
import java.util.List;

/**
 * Verticle startup hook that registers event consumers scoped to the
 * verticle's assigned package.
 */
@Log4j2
public class VertxConsumersStartup implements VerticleStartup<VertxConsumersStartup> {
    @Override
    public void start(Promise<Void> startPromise, Vertx vertx, AbstractVerticle verticle, String assignedPackage) {
        try {
            // Build inclusion predicate matching current assigned package vs. annotated verticles
            var excludedPrefixes = VerticleBuilder.getAnnotatedPrefixes();
            java.util.function.Predicate<String> includeByPackage;
            if (assignedPackage != null && !assignedPackage.isEmpty()) {
                includeByPackage = pkg -> pkg != null && pkg.startsWith(assignedPackage);
            } else {
                java.util.List<String> excludes = excludedPrefixes == null ? java.util.List.of() : excludedPrefixes;
                includeByPackage =
                        pkg -> pkg != null && excludes.stream().noneMatch(p -> !p.isEmpty() && pkg.startsWith(p));
            }

            var definitions = VertxEventRegistry.getEventConsumerDefinitions();
            var classMap = VertxEventRegistry.getEventConsumerClass();
            var methodMap = VertxEventRegistry.getEventConsumerMethods();
            var methodClassMap = VertxEventRegistry.getEventConsumerMethodClasses();

            // Collect deployment futures so startup waits for all consumers to be registered
            List<Future<?>> deploymentFutures = new ArrayList<>();

            // Deploy a dedicated verticle per address (per @VertxEventDefinition)
            definitions.forEach((address, def) -> {
                try {
                    if (!def.options().autobind()) {
                        return; // skip manual bindings
                    }

                    boolean isClassBased = classMap.containsKey(address);
                    boolean isMethodBased = methodMap.containsKey(address);

                    Class<?> targetClass;
                    java.lang.reflect.Method targetMethod = null;

                    if (isClassBased) {
                        targetClass = classMap.get(address);
                        if (!includeByPackage.test(targetClass.getPackageName())) {
                            return;
                        }
                        try {
                            targetMethod = targetClass.getMethod("consume", Message.class);
                        } catch (NoSuchMethodException nsme) {
                            log.error(
                                    "No consume(Message) method found for class {} at address {}",
                                    targetClass.getName(),
                                    address);
                            throw new IllegalStateException("No consume(Message) method for " + address, nsme);
                        }
                    } else if (isMethodBased) {
                        targetMethod = methodMap.get(address);
                        targetClass = methodClassMap.get(address);
                        if (targetClass == null) {
                            log.error("No method class found for address {}", address);
                            throw new IllegalStateException("No method class for " + address);
                        }
                        if (!includeByPackage.test(targetClass.getPackageName())) {
                            return;
                        }
                    } else {
                        // Unknown definition type
                        throw new IllegalStateException("No consumer target for " + address);
                    }

                    int instances = Math.max(
                            1,
                            def.options().instances() > 0
                                    ? def.options().instances()
                                    : def.options().consumerCount());

                    DeploymentOptions options = new DeploymentOptions();
                    if (def.options().worker()) {
                        String pool = def.options().workerPool();
                        int poolSize = def.options().workerPoolSize();
                        if (pool != null && !pool.isEmpty()) {
                            options.setWorkerPoolName(pool);
                        }
                        if (poolSize > 0) {
                            options.setWorkerPoolSize(poolSize);
                        }
                    }

                    // If no explicit worker pool was set by the event options,
                    // inherit from the enclosing @Verticle annotation for this consumer's package
                    if (options.getWorkerPoolName() == null
                            || options.getWorkerPoolName().isEmpty()) {
                        var verticleAnnotation = VerticleBuilder.getVerticleAnnotation(targetClass);
                        if (verticleAnnotation.isPresent()) {
                            var va = verticleAnnotation.get();
                            if (va.value() != null && !va.value().isEmpty()) {
                                options.setWorkerPoolName(va.value());
                                if (va.workerPoolSize() > 0) {
                                    options.setWorkerPoolSize(va.workerPoolSize());
                                }
                                log.trace(
                                        "Event consumer for address {} inheriting worker pool '{}' from @Verticle",
                                        address,
                                        va.value());
                            }
                        }
                    }
                    options.setInstances(instances);

                    var deployFuture = deployConsumers(vertx, address, def, targetMethod, targetClass, options)
                            .onFailure(t -> log.error(
                                    "Failed to deploy consumer verticle for {}: {}", address, t.getMessage(), t))
                            .onSuccess(id -> log.trace(
                                    "Deployed consumer verticle [{}] for address {} (instances={})",
                                    id,
                                    address,
                                    instances));
                    deploymentFutures.add(deployFuture);
                } catch (Throwable t) {
                    log.error("Error while deploying consumer verticle for {}", address, t);
                    deploymentFutures.add(Future.failedFuture(t));
                }
            });

            // Wait for all consumer verticle deployments to complete before signalling startup
            Future.all(deploymentFutures)
                    .onSuccess(v -> log.debug(
                            "VertxConsumersStartup: all {} consumer verticles deployed for assignedPackage='{}'",
                            deploymentFutures.size(),
                            assignedPackage))
                    .onFailure(t -> log.error(
                            "VertxConsumersStartup: some consumer verticles failed to deploy for assignedPackage='{}'",
                            assignedPackage,
                            t))
                    .<Void>mapEmpty()
                    .onComplete(startPromise);
        } catch (Throwable t) {
            log.error("Failed to deploy per-address consumer verticles for assignedPackage='{}'", assignedPackage, t);
            startPromise.tryFail(t);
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
        try {
            return vertx.deployVerticle(
                            () -> new EventConsumerVerticle(address, definition, method, targetClass, stopped), options)
                    .onFailure(ignored -> release.run());
        } catch (Throwable failure) {
            release.run();
            return Future.failedFuture(failure);
        }
    }
}

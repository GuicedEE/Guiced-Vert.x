// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import com.guicedee.client.utils.Discovery;

import com.google.inject.Key;
import com.google.inject.TypeLiteral;
import com.google.inject.name.Names;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.scopes.CallScoper;
import com.guicedee.client.scopes.CallScopeProperties;
import com.guicedee.client.scopes.CallScopeSource;
import com.guicedee.client.utils.JsonRepresentation;
import com.guicedee.vertx.VertxEventDefinition;
import com.guicedee.vertx.VertxEventOptions;
import com.guicedee.vertx.VertxEventPublisher;
import io.smallrye.mutiny.Uni;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.eventbus.Message;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.lang.annotation.Annotation;
import java.lang.reflect.*;
import java.util.List;
import java.util.Map;

/**
 * Registry for Vertx event consumers and publishers
 */
@Log4j2
public class VertxEventRegistry {

    private static final java.util.concurrent.ConcurrentHashMap<String, WorkerExecutor> workerExecutors =
            new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Set of addresses that have already been registered to prevent duplicate consumer registration.
     */
    @Getter
    private static final java.util.Set<String> registeredAddresses = java.util.concurrent.ConcurrentHashMap.newKeySet();

    @Getter
    private static final Map<String, VertxEventDefinition> eventConsumerDefinitions =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Getter
    private static final Map<String, Class> eventConsumerClass = new java.util.concurrent.ConcurrentHashMap<>();

    @Getter
    private static final Map<String, VertxEventDefinition> eventPublisherDefinitions =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Getter
    private static final Map<String, Method> eventConsumerMethods = new java.util.concurrent.ConcurrentHashMap<>();

    @Getter
    private static final Map<String, Class<?>> eventConsumerMethodClasses =
            new java.util.concurrent.ConcurrentHashMap<>();

    @Getter
    private static Map<String, Key<?>> eventPublisherKeys = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Map to store the reference types for consumers
     * Key: address, Value: reference type for the consumer's generic parameter
     */
    @Getter
    private static Map<String, Type> eventConsumerReferenceTypes = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Resets all static state in the registry, allowing re-initialization
     * on the next context boot. Called during context destroy.
     */
    public static void reset() {
        scanned.set(false);
        workerExecutors.clear();
        registeredAddresses.clear();
        eventConsumerDefinitions.clear();
        eventConsumerClass.clear();
        eventPublisherDefinitions.clear();
        eventConsumerMethods.clear();
        eventConsumerMethodClasses.clear();
        eventPublisherKeys.clear();
        eventConsumerReferenceTypes.clear();
    }

    private static VertxEventDefinition wrapEventDefinition(VertxEventDefinition definition) {
        if (definition == null) return null;
        // Capture the original address value before creating the wrapper
        final String originalAddress = definition.value();
        return new VertxEventDefinition() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return VertxEventDefinition.class;
            }

            @Override
            public String value() {
                // Allow per-address override via VERTX_EVENT_ADDRESS_<NORMALIZED_ADDRESS> environment variable
                // e.g., for address "my.event.address", check VERTX_EVENT_ADDRESS_MY_EVENT_ADDRESS
                String normalizedAddress = originalAddress
                        .toUpperCase(java.util.Locale.ROOT)
                        .replace('.', '_')
                        .replace('-', '_');
                String envKey = "VERTX_EVENT_ADDRESS_" + normalizedAddress;
                String addressOverride =
                        com.guicedee.client.Environment.getSystemPropertyOrEnvironment(envKey, originalAddress);
                return (addressOverride != null && !addressOverride.isEmpty()) ? addressOverride : originalAddress;
            }

            @Override
            public VertxEventOptions options() {
                return wrapEventOptions(originalAddress, definition.options());
            }
        };
    }

    /**
     * Resolves an option value with per-address override support.
     * <p>
     * Lookup order:
     * <ol>
     *   <li>{@code VERTX_EVENT_<OPTION>_<NORMALIZED_ADDRESS>} — per-address override</li>
     *   <li>{@code VERTX_EVENT_<OPTION>} — global override for all events</li>
     *   <li>The annotation default value</li>
     * </ol>
     */
    private static String resolveOption(String address, String optionKey, String defaultValue) {
        // 1. Per-address: VERTX_EVENT_WORKER_MY_EVENT_ADDRESS
        String normalizedAddress =
                address.toUpperCase(java.util.Locale.ROOT).replace('.', '_').replace('-', '_');
        String perAddressKey = optionKey + "_" + normalizedAddress;
        return com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                java.util.List.of(perAddressKey, optionKey), defaultValue);
    }

    private static VertxEventOptions wrapEventOptions(String address, VertxEventOptions options) {
        if (options == null) return null;
        return new VertxEventOptions() {
            @Override
            public Class<? extends Annotation> annotationType() {
                return VertxEventOptions.class;
            }

            @Override
            public boolean localOnly() {
                return Boolean.parseBoolean(
                        resolveOption(address, "VERTX_EVENT_LOCAL_ONLY", String.valueOf(options.localOnly())));
            }

            @Override
            public boolean autobind() {
                return Boolean.parseBoolean(
                        resolveOption(address, "VERTX_EVENT_AUTOBIND", String.valueOf(options.autobind())));
            }

            @Override
            public int consumerCount() {
                return Integer.parseInt(
                        resolveOption(address, "VERTX_EVENT_CONSUMER_COUNT", String.valueOf(options.consumerCount())));
            }

            @Override
            public boolean worker() {
                return Boolean.parseBoolean(
                        resolveOption(address, "VERTX_EVENT_WORKER", String.valueOf(options.worker())));
            }

            @Override
            public String workerPool() {
                return resolveOption(address, "VERTX_EVENT_WORKER_POOL", options.workerPool());
            }

            @Override
            public int workerPoolSize() {
                return Integer.parseInt(resolveOption(
                        address, "VERTX_EVENT_WORKER_POOL_SIZE", String.valueOf(options.workerPoolSize())));
            }

            @Override
            public int instances() {
                return Integer.parseInt(
                        resolveOption(address, "VERTX_EVENT_INSTANCES", String.valueOf(options.instances())));
            }

            @Override
            public String orderedByHeader() {
                return resolveOption(address, "VERTX_EVENT_ORDERED_BY_HEADER", options.orderedByHeader());
            }

            @Override
            public int maxBufferedMessages() {
                return Integer.parseInt(resolveOption(
                        address, "VERTX_EVENT_MAX_BUFFERED_MESSAGES", String.valueOf(options.maxBufferedMessages())));
            }

            @Override
            public int resumeAtMessages() {
                return Integer.parseInt(resolveOption(
                        address, "VERTX_EVENT_RESUME_AT_MESSAGES", String.valueOf(options.resumeAtMessages())));
            }

            @Override
            public int batchWindowMs() {
                return Integer.parseInt(
                        resolveOption(address, "VERTX_EVENT_BATCH_WINDOW_MS", String.valueOf(options.batchWindowMs())));
            }

            @Override
            public int batchMax() {
                return Integer.parseInt(
                        resolveOption(address, "VERTX_EVENT_BATCH_MAX", String.valueOf(options.batchMax())));
            }

            @Override
            public long timeoutMs() {
                return Long.parseLong(
                        resolveOption(address, "VERTX_EVENT_TIMEOUT_MS", String.valueOf(options.timeoutMs())));
            }
        };
    }

    /**
     * Guard to ensure scanning only happens once.
     */
    private static final java.util.concurrent.atomic.AtomicBoolean scanned =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    /**
     * Scans for classes with @VertxEventDefinition annotation and registers them.
     * This method is idempotent — subsequent calls after the first are no-ops.
     */
    public static void scanAndRegisterEvents() {
        if (!scanned.compareAndSet(false, true)) {
            log.debug("scanAndRegisterEvents() already completed, skipping re-scan");
            return;
        }
        Discovery.annotatedClasses(VertxEventDefinition.class).stream()
                .filter(Discovery::isConcrete)
                .forEach(VertxEventRegistry::scanConsumerClass);
        Discovery.classesWithMethodAnnotation(VertxEventDefinition.class).stream()
                .filter(Discovery::isConcrete)
                .forEach(VertxEventRegistry::scanConsumerMethods);

        var publisherClasses = new java.util.LinkedHashSet<Class<?>>();
        publisherClasses.addAll(Discovery.classesWithFieldAnnotation(VertxEventDefinition.class));
        publisherClasses.addAll(Discovery.classesWithFieldAnnotation(com.google.inject.name.Named.class));
        publisherClasses.forEach(VertxEventRegistry::scanPublisherFields);
    }

    private static void scanConsumerClass(Class<?> consumerClass) {
        try {
            var definition = wrapEventDefinition(consumerClass.getAnnotation(VertxEventDefinition.class));
            String address = definition.value();
            eventConsumerDefinitions.put(address, definition);
            eventConsumerClass.put(address, consumerClass);
            scanConsumerBodyType(consumerClass, address);
        } catch (RuntimeException failure) {
            log.error("Error registering Vert.x consumer class {}", consumerClass.getName(), failure);
        }
    }

    private static void scanConsumerBodyType(Class<?> consumerClass, String address) {
        try {
            Method consume = consumerClass.getMethod("consume", Message.class);
            if (consume.getGenericParameterTypes()[0] instanceof ParameterizedType messageType) {
                Type[] arguments = messageType.getActualTypeArguments();
                if (arguments.length > 0) {
                    eventConsumerReferenceTypes.put(address, arguments[0]);
                }
            }
        } catch (NoSuchMethodException absent) {
            log.trace("No consume(Message) method found on {}", consumerClass.getName());
        }
    }

    private static void scanConsumerMethods(Class<?> consumerClass) {
        try {
            for (Method method : consumerClass.getDeclaredMethods()) {
                var definition = wrapEventDefinition(method.getAnnotation(VertxEventDefinition.class));
                if (definition != null) {
                    String address = definition.value();
                    eventConsumerDefinitions.put(address, definition);
                    eventConsumerMethods.put(address, method);
                    eventConsumerMethodClasses.put(address, consumerClass);
                    java.util.Arrays.stream(method.getParameters())
                            .filter(parameter -> !Message.class.isAssignableFrom(parameter.getType()))
                            .map(Parameter::getParameterizedType)
                            .findFirst()
                            .ifPresent(type -> eventConsumerReferenceTypes.put(address, type));
                }
            }
        } catch (RuntimeException failure) {
            log.error("Error registering Vert.x consumer methods on {}", consumerClass.getName(), failure);
        }
    }

    private static void scanPublisherFields(Class<?> publisherClass) {
        try {
            for (Field field : publisherClass.getDeclaredFields()) {
                if (field.getType().equals(VertxEventPublisher.class)) {
                    registerPublisherField(field);
                }
            }
        } catch (RuntimeException failure) {
            log.error("Error registering Vert.x publishers on {}", publisherClass.getName(), failure);
        }
    }

    private static void registerPublisherField(Field field) {
        var definition = wrapEventDefinition(field.getAnnotation(VertxEventDefinition.class));
        String address;
        if (definition == null) {
            var named = field.getAnnotation(com.google.inject.name.Named.class);
            if (named == null) {
                return;
            }
            address = named.value();
            definition = createDefaultEventDefinition(address);
        } else {
            address = definition.value();
        }

        if (!eventPublisherKeys.containsKey(address)) {
            eventPublisherDefinitions.put(address, definition);
            eventPublisherKeys.put(address, createGuiceKey(field.getGenericType(), address));
        }
    }

    /**
     * Registers event consumers filtered by assigned package or excluded prefixes, for per-verticle startup.
     *
     * @param assignedPackage  The package assigned to the current verticle. If non-empty, only consumers whose
     *                         classes are under this package are registered. If empty, only consumers NOT under any
     *                         of the excluded prefixes are registered (default verticle).
     * @param excludedPrefixes Package prefixes that are handled by annotated verticles and should be excluded from
     *                         the default verticle registration. May be null or empty.
     */
    public static void registerEventConsumersFiltered(String assignedPackage, List<String> excludedPrefixes) {
        Vertx vertx = VertXPreStartup.getVertx();

        log.trace(
                "registerEventConsumersFiltered called for package='{}', excludedPrefixes={}",
                assignedPackage,
                excludedPrefixes);

        var includeByPackage = consumerPackageFilter(assignedPackage, excludedPrefixes);
        eventConsumerDefinitions.forEach((address, definition) ->
                registerFilteredConsumer(vertx, address, definition, includeByPackage));
    }

    static java.util.function.Predicate<String> consumerPackageFilter(
            String assignedPackage, List<String> excludedPrefixes) {
        if (assignedPackage != null && !assignedPackage.isEmpty()) {
            return pkg -> pkg.startsWith(assignedPackage);
        }
        List<String> excludes = excludedPrefixes == null ? List.of() : excludedPrefixes;
        return pkg -> excludes.stream().noneMatch(prefix -> !prefix.isEmpty() && pkg.startsWith(prefix));
    }

    private static void registerFilteredConsumer(
            Vertx vertx, String address, VertxEventDefinition definition,
            java.util.function.Predicate<String> includeByPackage) {
        if (!definition.options().autobind() || registeredAddresses.contains(address)) {
            return;
        }

        Class<?> targetClass = eventConsumerClass.get(address);
        Method method = eventConsumerMethods.get(address);
        if (targetClass != null && includeByPackage.test(targetClass.getPackageName())) {
            try {
                method = targetClass.getMethod("consume", Message.class);
            } catch (NoSuchMethodException | SecurityException failure) {
                log.error("No accessible consume(Message) method found for class {}", targetClass.getName(), failure);
                return;
            }
        } else {
            targetClass = eventConsumerMethodClasses.get(address);
            if (method == null || targetClass == null || !includeByPackage.test(targetClass.getPackageName())) {
                return;
            }
        }

        registerConsumerInstances(vertx, address, definition, method, targetClass);
        registeredAddresses.add(address);
    }

    private static void registerConsumerInstances(
            Vertx vertx, String address, VertxEventDefinition definition, Method method, Class<?> targetClass) {
        int configuredInstances = definition.options().instances();
        int instances = Math.max(1, configuredInstances > 0 ? configuredInstances : definition.options().consumerCount());
        io.vertx.core.Handler<Message<Object>> handler =
                message -> dispatchConsumerMessage(vertx, message, method, targetClass, definition);
        for (int i = 0; i < instances; i++) {
            if (definition.options().localOnly()) {
                vertx.eventBus().localConsumer(address, handler);
            } else {
                vertx.eventBus().consumer(address, handler);
            }
        }
    }

    static void dispatchConsumerMessage(
            Vertx vertx, Message<?> message, Method method, Class<?> targetClass, VertxEventDefinition definition) {
        dispatch(vertx, message, method, targetClass, definition).subscribe().with(
                ignored -> {
                    // The consumer has already handled the reply.
                },
                failure -> log.error("Error dispatching message for {}", message.address(), failure));
    }

    /**
     * Dispatches a received message according to event options (e.g., worker pool).
     * <p>
     * When the {@code @VertxEventOptions} does not specify a worker pool, the dispatcher
     * falls back to the enclosing {@code @Verticle}'s worker pool for the consumer class.
     */
    public static Uni<Void> dispatch(
            Vertx vertx,
            Message<?> message,
            Method method,
            Class<?> methodClass,
            VertxEventDefinition eventDefinition) {
        try {
            if (eventDefinition == null || !eventDefinition.options().worker()) {
                handleMethodBasedConsumer(vertx, message, method, methodClass);
                return Uni.createFrom().voidItem();
            }

            WorkerPool pool = resolveWorkerPool(methodClass, eventDefinition);
            java.util.concurrent.Callable<Void> invocation = () -> {
                invokeConsumerMethod(message, method, methodClass);
                return null;
            };
            Future<Void> dispatched;
            if (pool.name() == null || pool.name().isEmpty()) {
                dispatched = vertx.executeBlocking(invocation, false);
            } else {
                WorkerExecutor executor = workerExecutors.computeIfAbsent(
                        pool.name(), name -> vertx.createSharedWorkerExecutor(name, pool.size()));
                dispatched = executor.executeBlocking(invocation, false);
            }
            return Uni.createFrom().completionStage(dispatched.toCompletionStage()).onFailure()
                    .invoke(failure -> failConsumerMessage(message, method, methodClass, failure));
        } catch (Exception failure) {
            failConsumerMessage(message, method, methodClass, failure);
            return Uni.createFrom().failure(failure);
        }
    }

    private record WorkerPool(String name, int size) {}

    private static WorkerPool resolveWorkerPool(Class<?> methodClass, VertxEventDefinition definition) {
        var options = definition.options();
        String name = options.workerPool();
        int size = options.workerPoolSize() > 0 ? options.workerPoolSize() : 20;
        if (name != null && !name.isEmpty()) {
            return new WorkerPool(name, size);
        }
        var annotation = VerticleBuilder.getVerticleAnnotation(methodClass);
        if (annotation.isPresent() && annotation.get().value() != null && !annotation.get().value().isEmpty()) {
            var verticle = annotation.get();
            name = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                    "VERTX_VERTICLE_WORKER_POOL_NAME", verticle.value());
            size = verticle.workerPoolSize() > 0 ? verticle.workerPoolSize() : size;
        }
        return new WorkerPool(name, size);
    }

    /**
     * Eagerly invokes a consumer method on the current thread and handles the reply.
     * <p>
     * Used by worker dispatch to ensure the method executes on the worker thread
     * rather than being deferred back to the event-loop via Uni subscription.
     */
    private static void invokeConsumerMethod(Message<?> message, Method method, Class<?> methodClass) {
        CallScoper callScoper = null;
        boolean started = false;
        try {
            callScoper = IGuiceContext.get(CallScoper.class);
            if (!callScoper.isStartedScope()) {
                callScoper.enter();
                started = true;
            }
            CallScopeProperties props = IGuiceContext.get(CallScopeProperties.class);
            if (props.getSource() == null || props.getSource() == CallScopeSource.Unknown) {
                props.setSource(CallScopeSource.VertXConsumer);
            }

            Object instance = IGuiceContext.get(methodClass);
            Object[] params = prepareMethodParameters(method, message);
            Object invocationResult = method.invoke(instance, params);

            handleWorkerReply(message, invocationResult);
        } catch (Exception failure) {
            failConsumerMessage(message, method, methodClass, invocationCause(failure));
        } finally {
            if (started && callScoper != null) {
                callScoper.exit();
            }
        }
    }

    private static void handleWorkerReply(Message<?> message, Object result) {
        if (result instanceof Uni<?> uni) {
            uni.subscribe().asCompletionStage().toCompletableFuture().join();
        } else if (result instanceof Future<?> future) {
            replyToConsumerMessage(message, future.toCompletionStage().toCompletableFuture().join());
        } else if (result instanceof java.util.concurrent.CompletableFuture<?> future) {
            replyToConsumerMessage(message, future.join());
        } else if (result != null) {
            replyToConsumerMessage(message, result);
        }
    }

    private static void handleMethodBasedConsumer(Vertx vertx, Message<?> message, Method method, Class<?> methodClass) {
        vertx.runOnContext(_ -> {
            CallScoper callScoper = null;
            boolean started = false;
            try {
                callScoper = IGuiceContext.get(CallScoper.class);
                if (!callScoper.isStartedScope()) {
                    callScoper.enter();
                    started = true;
                }
                CallScopeProperties props = IGuiceContext.get(CallScopeProperties.class);
                if (props.getSource() == null || props.getSource() == CallScopeSource.Unknown) {
                    props.setSource(CallScopeSource.VertXConsumer);
                }

                Object instance = IGuiceContext.get(methodClass);
                Object result = method.invoke(instance, prepareMethodParameters(method, message));
                handleEventLoopReply(message, method, methodClass, result);
            } catch (Exception failure) {
                failConsumerMessage(message, method, methodClass, invocationCause(failure));
            } finally {
                // Completion may run later or on another thread. Exit on the thread that entered the scope.
                if (started) {
                    callScoper.exit();
                }
            }
        });
    }

    private static void handleEventLoopReply(Message<?> message, Method method, Class<?> methodClass, Object result) {
        Uni<?> asyncResult;
        if (result instanceof Uni<?> uni) {
            asyncResult = uni;
        } else if (result instanceof Future<?> future) {
            asyncResult = Uni.createFrom().completionStage(future.toCompletionStage());
        } else if (result instanceof java.util.concurrent.CompletableFuture<?> future) {
            asyncResult = Uni.createFrom().completionStage(future);
        } else {
            if (result != null) {
                replyToConsumerMessage(message, result);
            }
            return;
        }
        asyncResult.subscribe().with(
                item -> replyToConsumerMessage(message, item),
                failure -> failConsumerMessage(message, method, methodClass, failure));
    }

    private static Throwable invocationCause(Exception failure) {
        return failure instanceof InvocationTargetException && failure.getCause() != null ? failure.getCause() : failure;
    }

    private static void replyToConsumerMessage(Message<?> message, Object result) {
        try {
            message.reply(result);
        } catch (RuntimeException failure) {
            log.error("Failed to reply to message on {}: {}", message.address(), failure.getMessage(), failure);
        }
    }

    private static void failConsumerMessage(Message<?> message, Method method, Class<?> methodClass, Throwable failure) {
        log.error(
                "Error invoking consumer {}.{}() on {}: {}",
                methodClass.getSimpleName(),
                method.getName(),
                message.address(),
                failure.getMessage(),
                failure);
        try {
            message.fail(500, String.valueOf(failure.getMessage()));
        } catch (RuntimeException replyFailure) {
            log.debug("Failed to report consumer failure on {}", message.address(), replyFailure);
        }
    }

    /**
     * Prepares the parameters for a method invocation
     */
    private static Object[] prepareMethodParameters(Method method, Message<?> message) {
        Parameter[] parameters = method.getParameters();
        Object[] arguments = new Object[parameters.length];
        for (int i = 0; i < parameters.length; i++) {
            Parameter parameter = parameters[i];
            arguments[i] = Message.class.isAssignableFrom(parameter.getType())
                    ? convertMessageBody(parameter, message)
                    : convertArgument(parameter, message);
        }
        return arguments;
    }

    private static Message<?> convertMessageBody(Parameter parameter, Message<?> message) {
        if (!(message.body() instanceof JsonObject json)
                || !(parameter.getParameterizedType() instanceof ParameterizedType messageType)) {
            return message;
        }
        Type[] arguments = messageType.getActualTypeArguments();
        if (arguments.length != 1 || !(arguments[0] instanceof Class<?> bodyType) || isDefaultVertxType(bodyType)) {
            return message;
        }
        try {
            return new MessageWrapper<>(message, JsonRepresentation.require().read(json.encode(), bodyType));
        } catch (Exception failure) {
            log.error("Error converting Message body JsonObject to {}", bodyType.getName(), failure);
            return message;
        }
    }

    private static Object convertArgument(Parameter parameter, Message<?> message) {
        Object body = message.body();
        Class<?> type = parameter.getType();
        if (isDefaultVertxType(type)) {
            return body;
        }
        Type storedType = eventConsumerReferenceTypes.get(message.address());
        try {
            if (body instanceof JsonObject json) {
                return storedType != null ? JsonRepresentation.require().read(json.encode(), storedType)
                        : JsonRepresentation.require().read(json.encode(), type);
            }
            if (body instanceof JsonArray json) {
                Type targetType = storedType != null ? storedType : parameter.getParameterizedType();
                return JsonRepresentation.require().read(json.encode(), targetType);
            }
        } catch (Exception failure) {
            log.error("Error converting message body to {}", type.getName(), failure);
        }
        return body;
    }

    /**
     * Checks if a type is a default Vertx published type
     */
    private static boolean isDefaultVertxType(Class<?> type) {
        return type.equals(String.class)
                || type.equals(Object.class)
                || type.equals(JsonObject.class)
                || type.equals(JsonArray.class)
                || type.isPrimitive()
                || Number.class.isAssignableFrom(type)
                || Boolean.class.equals(type)
                || Character.class.equals(type);
    }

    /**
     * Creates a default VertxEventDefinition for fields with only @Named annotation
     *
     * @param address The address from the @Named annotation
     * @return A default VertxEventDefinition
     */
    private static VertxEventDefinition createDefaultEventDefinition(String address) {
        return wrapEventDefinition(new VertxEventDefinition() {
            @Override
            public String value() {
                return address;
            }

            @Override
            public VertxEventOptions options() {
                return new VertxEventOptions() {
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
                        return 0L;
                    }

                    @Override
                    public Class<? extends Annotation> annotationType() {
                        return VertxEventOptions.class;
                    }
                };
            }

            @Override
            public Class<? extends Annotation> annotationType() {
                return VertxEventDefinition.class;
            }
        });
    }

    /**
     * Alternative approach: Create a proper Key for Guice binding with full type information
     */
    private static Key<?> createGuiceKey(Type type, String address) {
        try {
            if (type instanceof Class) {
                return Key.get((Class<?>) type, Names.named(address));
            } else {
                // For complex generic types, use TypeLiteral
                TypeLiteral<?> typeLiteral = TypeLiteral.get(type);
                return Key.get(typeLiteral, Names.named(address));
            }
        } catch (Exception e) {
            log.warn(
                    "Failed to create Guice key for type {} at address {}: {}",
                    type.getTypeName(),
                    address,
                    e.getMessage());
            return Key.get(Object.class, Names.named(address));
        }
    }

    /**
     * A delegating {@link Message} wrapper that overrides {@link #body()} to return
     * a pre-converted value instead of the original {@link JsonObject}.
     * All other methods delegate to the original message.
     *
     * @param <T> the converted body type
     */
    private static class MessageWrapper<T> implements Message<T> {
        private final Message<?> delegate;
        private final T convertedBody;

        MessageWrapper(Message<?> delegate, T convertedBody) {
            this.delegate = delegate;
            this.convertedBody = convertedBody;
        }

        @Override
        public T body() {
            return convertedBody;
        }

        @Override
        public String address() {
            return delegate.address();
        }

        @Override
        public io.vertx.core.MultiMap headers() {
            return delegate.headers();
        }

        @Override
        public String replyAddress() {
            return delegate.replyAddress();
        }

        @Override
        public boolean isSend() {
            return delegate.isSend();
        }

        @Override
        public void reply(Object msg) {
            delegate.reply(msg);
        }

        @Override
        public void reply(Object msg, io.vertx.core.eventbus.DeliveryOptions options) {
            delegate.reply(msg, options);
        }

        @Override
        public <R> Future<Message<R>> replyAndRequest(Object msg) {
            return delegate.replyAndRequest(msg);
        }

        @Override
        public <R> Future<Message<R>> replyAndRequest(Object msg, io.vertx.core.eventbus.DeliveryOptions options) {
            return delegate.replyAndRequest(msg, options);
        }

        @Override
        public void fail(int failureCode, String msg) {
            delegate.fail(failureCode, msg);
        }
    }
}

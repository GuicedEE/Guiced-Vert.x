// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import com.guicedee.client.utils.Discovery;

import com.google.common.base.Strings;
import com.guicedee.client.IGuiceContext;
import io.github.classgraph.AnnotationInfo;
import io.github.classgraph.PackageInfo;
import io.vertx.core.*;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Discovers {@link Verticle} annotations, builds verticle instances, and
 * deploys them with per-annotation {@link DeploymentOptions}.
 * <p>
 * Also maintains the package-to-verticle map and deployment futures so
 * other components can resolve verticles by package prefix.
 */
@Log4j2
public class VerticleBuilder {
    private static final String SPI_PACKAGE = VerticleBuilder.class.getPackageName();

    @Getter
    private static final Map<String, io.vertx.core.Verticle> verticlePackages = new TreeMap<>();

    @Getter
    private static final Map<String, Future<?>> verticleFutures = new TreeMap<>();

    @Getter
    private static final List<String> annotatedPrefixes = new ArrayList<>();

    @Getter
    private static final Map<String, Verticle> verticleAnnotations = new TreeMap<>();

    /**
     * Tracks VerticleStartup classes that have already been dispatched to prevent
     * duplicate registrations when nested @Verticle packages overlap.
     */
    private static final Set<String> dispatchedStartups = ConcurrentHashMap.newKeySet();

    /**
     * Resets all static state, allowing re-initialization on the next context boot.
     */
    public static void reset() {
        verticlePackages.clear();
        verticleFutures.clear();
        annotatedPrefixes.clear();
        verticleAnnotations.clear();
        dispatchedStartups.clear();
    }

    /** Every hook owns its readiness signal; one hook cannot complete another's work. */
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static void startHooks(
            Promise<Void> ready,
            Vertx vertx,
            AbstractVerticle verticle,
            String assignedPackage,
            List<VerticleStartup> startups) {
        List<Future<?>> pending = new ArrayList<>(startups.size());
        for (VerticleStartup startup : startups) {
            pending.add(Future.<Void>future(hook -> startup.start(hook, vertx, verticle, assignedPackage)));
        }
        Future.all(pending).<Void>mapEmpty().onComplete(ready);
    }

    /**
     * Finds and prepares the application's Verticles for deployment.
     * This method scans for all classes annotated with the {@code @Verticle} annotation,
     * dynamically initializes and prepares them for deployment within a Vert.x environment.
     * If no Verticles are found, a default "everything" Verticle is deployed.
     *
     * @return A map where the key is a package name and the value is the corresponding Verticle instance.
     */
    public Map<String, io.vertx.core.Verticle> findVerticles() {
        if (!verticlePackages.isEmpty()) {
            return verticlePackages;
        }
        Map<String, Verticle> annotations = findVerticleAnnotations();
        Map<String, io.vertx.core.Verticle> available = new LinkedHashMap<>();
        if (annotations.isEmpty()) {
            available.put("", startupVerticle("", null, startup -> true, false));
        } else {
            prepareAnnotatedVerticles(annotations, available);
        }

        available.forEach((key, verticle) -> {
            Verticle annotation = annotations.get(key);
            var deployment = VertXPreStartup.getVertx().deployVerticle(verticle, toDeploymentOptions(annotation));
            verticleFutures.put(key, deployment);
        });
        annotatedPrefixes.clear();
        annotatedPrefixes.addAll(available.keySet());
        verticlePackages.putAll(available);
        return available;
    }

    private Map<String, Verticle> findVerticleAnnotations() {
        Map<String, Verticle> annotations = new LinkedHashMap<>();
        for (Class<?> type : Discovery.annotatedClasses(Verticle.class)) {
            annotations.put(type.getPackageName(), type.getDeclaredAnnotation(Verticle.class));
        }
        for (Package pkg : Discovery.registeredPackages()) {
            Verticle annotation = pkg.getDeclaredAnnotation(Verticle.class);
            if (annotation != null) {
                annotations.putIfAbsent(pkg.getName(), annotation);
            }
        }
        var scan = Discovery.scanResult();
        if (scan != null) {
            for (PackageInfo pkg : scan.getPackageInfo()) {
                AnnotationInfo annotation = pkg.getDirectAnnotationInfo(Verticle.class.getName());
                if (annotation != null && !annotations.containsKey(pkg.getName())) {
                    annotations.put(pkg.getName(), reconstructVerticleAnnotation(annotation));
                }
            }
        }
        return annotations;
    }

    private void prepareAnnotatedVerticles(
            Map<String, Verticle> annotations, Map<String, io.vertx.core.Verticle> available) {
        List<String> sortedPackages = annotations.keySet().stream()
                .sorted(java.util.Comparator.comparingLong(VerticleBuilder::packageDepth).reversed())
                .toList();
        List<String> annotatedPackages = new ArrayList<>();
        for (String packageName : sortedPackages) {
            Verticle annotation = annotations.get(packageName);
            List<String> includes = getAppliedPackageNames(packageName, annotation);
            annotatedPackages.addAll(includes);
            verticleAnnotations.put(packageName, annotation);
            List<String> nested = sortedPackages.stream()
                    .filter(other -> !other.equals(packageName) && !other.isEmpty() && other.startsWith(packageName))
                    .toList();
            available.put(packageName, startupVerticle(packageName, annotation,
                    startupPackage -> matchesAnnotatedVerticle(startupPackage, includes, nested), true));
        }
        List<String> prefixes = List.copyOf(annotatedPackages);
        available.put("", startupVerticle("", null,
                startupPackage -> prefixes.stream().noneMatch(prefix ->
                        !prefix.isEmpty() && startupPackage.startsWith(prefix)), true));
    }

    private static long packageDepth(String packageName) {
        return packageName.chars().filter(character -> character == '.').count();
    }

    private static boolean matchesAnnotatedVerticle(
            String packageName, List<String> includes, List<String> nested) {
        return packageName.startsWith(SPI_PACKAGE)
                || includes.stream().anyMatch(packageName::startsWith)
                && nested.stream().noneMatch(packageName::startsWith);
    }

    private static io.vertx.core.Verticle startupVerticle(
            String packageName, Verticle annotation, java.util.function.Predicate<String> include, boolean deduplicate) {
        var started = new java.util.concurrent.atomic.AtomicBoolean();
        return new AbstractVerticle() {
            @Override
            public void start(Promise<Void> ready) {
                if (annotation != null && !started.compareAndSet(false, true)) {
                    ready.tryComplete();
                    return;
                }
                if (annotation != null) {
                    String pool = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                            "VERTX_VERTICLE_WORKER_POOL_NAME", annotation.value());
                    if (!Strings.isNullOrEmpty(pool)) {
                        Thread.currentThread().setName(pool + "-startup");
                    }
                }
                @SuppressWarnings("rawtypes")
                ServiceLoader<VerticleStartup> startups = ServiceLoader.load(VerticleStartup.class);
                startHooks(ready, vertx, this, packageName, startups.stream()
                        .map(ServiceLoader.Provider::get)
                        .filter(startup -> include.test(startup.getClass().getPackageName()))
                        .filter(startup -> !deduplicate || startup.getClass().getPackageName().startsWith(SPI_PACKAGE)
                                || dispatchedStartups.add(startup.getClass().getName()))
                        .toList());
            }
        };
    }

    /**
     * Resolves the {@link Verticle} annotation for the given class based on its package name.
     * The most specific (longest) matching package prefix is returned.
     *
     * @param clazz The class to resolve a Verticle annotation for
     * @return An Optional containing the matching Verticle annotation, or empty if none matches
     */
    public static Optional<Verticle> getVerticleAnnotation(Class<?> clazz) {
        String packageName = clazz.getPackageName();
        return verticleAnnotations.entrySet().stream()
                .filter(entry -> !entry.getKey().isEmpty() && packageName.startsWith(entry.getKey()))
                .max(java.util.Comparator.comparingInt(e -> e.getKey().length()))
                .map(Map.Entry::getValue);
    }

    private List<String> getAppliedPackageNames(String packageName, Verticle annotation) {
        List<String> packageNames = new ArrayList<>();
        packageNames.add(packageName);
        String override = com.guicedee.client.Environment.getSystemPropertyOrEnvironment("VERTX_VERTICLE_CAPABILITIES");
        Verticle.Capabilities[] selected = override == null ? annotation.capabilities()
                : ConfiguredOptions.list(override).stream()
                        .map(name -> ConfiguredOptions.choice(Verticle.Capabilities.class, name))
                        .toArray(Verticle.Capabilities[]::new);
        for (var capability : selected.length == 0 ? Verticle.Capabilities.values() : selected) {
            packageNames.add(capability.getPackageName());
        }
        return packageNames;
    }

    /**
     * Reconstructs a {@link Verticle} annotation instance from ClassGraph's {@link AnnotationInfo}.
     * This is needed because package-level annotations cannot be retrieved via {@code Class.getDeclaredAnnotation()},
     * so we must read the annotation parameter values from ClassGraph's scan results.
     */
    private Verticle reconstructVerticleAnnotation(AnnotationInfo annotationInfo) {
        return new ScannedVerticleAnnotation(annotationInfo.getParameterValues());
    }

    private record ScannedVerticleAnnotation(io.github.classgraph.AnnotationParameterValueList params)
            implements Verticle {
        @Override
        public Class<? extends java.lang.annotation.Annotation> annotationType() {
            return Verticle.class;
        }

        @Override
        public ThreadingModel threadingModel() {
            return declaredEnum(params.getValue("threadingModel"), ThreadingModel.EVENT_LOOP);
        }

        @Override
        public int defaultInstances() {
            Object val = params.getValue("defaultInstances");
            return val != null ? ((Number) val).intValue() : 1;
        }

        @Override
        public boolean ha() {
            Object val = params.getValue("ha");
            return val != null && (Boolean) val;
        }

        @Override
        public String value() {
            Object val = params.getValue("value");
            return val != null ? val.toString() : "";
        }

        @Override
        public int workerPoolSize() {
            Object val = params.getValue("workerPoolSize");
            return val != null ? ((Number) val).intValue() : 20;
        }

        @Override
        public long maxWorkerExecuteTime() {
            Object val = params.getValue("maxWorkerExecuteTime");
            return val != null ? ((Number) val).longValue() : 60000;
        }

        @Override
        public TimeUnit maxWorkerExecuteTimeUnit() {
            return declaredEnum(params.getValue("maxWorkerExecuteTimeUnit"), TimeUnit.MILLISECONDS);
        }

        @Override
        public Capabilities[] capabilities() {
            Object val = params.getValue("capabilities");
            if (val instanceof Object[] arr) {
                Capabilities[] caps = new Capabilities[arr.length];
                for (int i = 0; i < arr.length; i++) {
                    caps[i] = Capabilities.valueOf(
                            ((io.github.classgraph.AnnotationEnumValue) arr[i]).getValueName());
                }
                return caps;
            }
            return new Capabilities[0];
        }
    }

    private static <E extends Enum<E>> E declaredEnum(Object parameter, E fallback) {
        if (parameter instanceof io.github.classgraph.AnnotationEnumValue value) {
            try {
                return Enum.valueOf(fallback.getDeclaringClass(), value.getValueName());
            } catch (IllegalArgumentException unknown) {
                log.debug("Unknown {} value {}; using {}", fallback.getDeclaringClass().getSimpleName(),
                        value.getValueName(), fallback);
            }
        }
        return fallback;
    }

    private DeploymentOptions toDeploymentOptions(Verticle annotation) {
        var resolved = new DeploymentOptions();
        applyThreadOptions(resolved, annotation);
        ConfiguredOptions.configure(resolved);
        int instances = Integer.parseInt(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_VERTICLE_DEFAULT_INSTANCES", String.valueOf(annotation == null ? 1 : annotation.defaultInstances())));
        if (instances != 1) {
            resolved.setInstances(instances);
        }
        if (Boolean.parseBoolean(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_VERTICLE_HA", String.valueOf(annotation != null && annotation.ha())))) {
            resolved.setHa(true);
        }
        return resolved;
    }

    private static void applyThreadOptions(DeploymentOptions resolved, Verticle annotation) {
        ThreadingModel model = envEnum("VERTX_VERTICLE_THREADING_MODEL",
                annotation == null ? ThreadingModel.EVENT_LOOP : annotation.threadingModel());
        if (model != ThreadingModel.EVENT_LOOP) {
            resolved.setThreadingModel(model);
        }
        String pool = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_VERTICLE_WORKER_POOL_NAME", annotation == null ? "" : annotation.value());
        if (!Strings.isNullOrEmpty(pool)) {
            resolved.setWorkerPoolName(pool);
        }
        int poolSize = Integer.parseInt(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_VERTICLE_WORKER_POOL_SIZE", String.valueOf(annotation == null ? 20 : annotation.workerPoolSize())));
        if (poolSize != 20) {
            resolved.setWorkerPoolSize(poolSize);
        }
        resolved.setMaxWorkerExecuteTime(Long.parseLong(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_VERTICLE_MAX_WORKER_EXECUTE_TIME",
                String.valueOf(annotation == null ? 60000L : annotation.maxWorkerExecuteTime()))));
        resolved.setMaxWorkerExecuteTimeUnit(envEnum("VERTX_VERTICLE_MAX_WORKER_EXECUTE_TIME_UNIT",
                annotation == null ? TimeUnit.MILLISECONDS : annotation.maxWorkerExecuteTimeUnit()));
    }

    private static <E extends Enum<E>> E envEnum(String property, E fallback) {
        String configured = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(property, fallback.name());
        try {
            return Enum.valueOf(fallback.getDeclaringClass(), configured);
        } catch (IllegalArgumentException unknown) {
            return fallback;
        }
    }
}

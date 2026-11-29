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
            Promise<Void> hook = Promise.promise();
            pending.add(hook.future());
            try {
                startup.start(hook, vertx, verticle, assignedPackage);
            } catch (Throwable failure) {
                hook.tryFail(failure);
            }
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
        Map<String, io.vertx.core.Verticle> map = new HashMap<>();
        var scanResult = Discovery.scanResult();
        var foundVerticleClasses = Discovery.annotatedClasses(Verticle.class);

        // Also discover package-level @Verticle annotations from package-info.java files
        Map<String, Verticle> packageLevelVerticles = new LinkedHashMap<>();
        for (Package pkg : Discovery.registeredPackages()) {
            Verticle annotation = pkg.getDeclaredAnnotation(Verticle.class);
            if (annotation != null) packageLevelVerticles.put(pkg.getName(), annotation);
        }
        if (scanResult != null)
            for (PackageInfo packageInfo : scanResult.getPackageInfo()) {
                AnnotationInfo annotationInfo = packageInfo.getDirectAnnotationInfo(Verticle.class.getName());
                if (annotationInfo != null) {
                    Verticle reconstructed = reconstructVerticleAnnotation(annotationInfo);
                    packageLevelVerticles.putIfAbsent(packageInfo.getName(), reconstructed);
                    log.debug(
                            "Found package-level Verticle: {} - workerPoolName={}",
                            packageInfo.getName(),
                            reconstructed.value());
                }
            }

        if (foundVerticleClasses.isEmpty() && packageLevelVerticles.isEmpty()) {
            // use and configure everything
            Set<String> packageNames = Set.of("");
            map.put("", new AbstractVerticle() {
                @Override
                public void start(Promise<Void> startPromise) throws Exception {
                    @SuppressWarnings("rawtypes")
                    ServiceLoader<VerticleStartup> startups = ServiceLoader.load(VerticleStartup.class);
                    startHooks(
                            startPromise,
                            vertx,
                            this,
                            "",
                            startups.stream()
                                    .map(ServiceLoader.Provider::get)
                                    .filter(a -> packageNames.stream()
                                            .anyMatch(pkg -> a.getClass()
                                                    .getPackage()
                                                    .getName()
                                                    .startsWith(pkg)))
                                    .toList());
                }
            });
            // Deploy after map fully built (single global verticle)
            map.forEach((key, value) -> {
                log.info("Deploying Global Verticle: {} - global-worker-pool", key);
                var verticalFuture = VertXPreStartup.getVertx().deployVerticle(value, toDeploymentOptions(null));
                verticleFutures.put(key, verticalFuture);
            });
        } else {
            // Collect all annotated verticle package prefixes (including capabilities)
            List<String> allAnnotatedPackages = new ArrayList<>();

            // --- Merge class-level and package-level @Verticle entries into a unified map ---
            // Key = package name, Value = annotation
            Map<String, Verticle> mergedVerticles = new LinkedHashMap<>();

            for (Class<?> classInfo : foundVerticleClasses) {
                var annotation = classInfo.getDeclaredAnnotation(Verticle.class);
                log.debug(
                        "Found Verticle (class-level): {} - {}", classInfo.getPackageName(), classInfo.getSimpleName());
                mergedVerticles.put(classInfo.getPackageName(), annotation);
            }

            for (var pkgEntry : packageLevelVerticles.entrySet()) {
                String pkgName = pkgEntry.getKey();
                if (mergedVerticles.containsKey(pkgName)) {
                    log.debug(
                            "Skipping package-level Verticle for {} — already claimed by class-level annotation",
                            pkgName);
                    continue;
                }
                log.debug("Found Verticle (package-level): {}", pkgName);
                mergedVerticles.put(pkgName, pkgEntry.getValue());
            }

            // --- Sort bottom-up: deepest (most specific) packages first ---
            // This ensures nested @Verticle packages are processed before their parents,
            // so the most specific verticle claims its VerticleStartup implementations first.
            List<Map.Entry<String, Verticle>> sortedEntries = new ArrayList<>(mergedVerticles.entrySet());
            sortedEntries.sort((a, b) -> {
                // Count dots as a proxy for package depth; more dots = deeper
                long depthA = a.getKey().chars().filter(c -> c == '.').count();
                long depthB = b.getKey().chars().filter(c -> c == '.').count();
                return Long.compare(depthB, depthA); // descending (deepest first)
            });

            // Collect all annotated package keys for building the nested-exclusion filter
            List<String> allVerticleKeys =
                    sortedEntries.stream().map(Map.Entry::getKey).toList();

            // Track which verticle entries have already started (guard against double-deploy)
            Set<String> startedVerticleKeys = ConcurrentHashMap.newKeySet();

            for (var entry : sortedEntries) {
                String verticlePkgName = entry.getKey();
                Verticle annotation = entry.getValue();

                List<String> packageNames = getAppliedPackageNames(verticlePkgName, annotation);
                allAnnotatedPackages.addAll(packageNames);
                verticleAnnotations.put(verticlePkgName, annotation);

                // Build the set of more-specific (nested) verticle prefixes that should be excluded
                // from this verticle's startup filter. A prefix P is "nested" if it starts with
                // this verticle's package AND is longer (more specific).
                final List<String> nestedVerticlePrefixes = allVerticleKeys.stream()
                        .filter(k -> !k.equals(verticlePkgName) && !k.isEmpty() && k.startsWith(verticlePkgName))
                        .toList();

                map.put(verticlePkgName, new AbstractVerticle() {
                    @Override
                    public void start(Promise<Void> startPromise) throws Exception {
                        // Name the current thread after the worker pool for observability
                        String poolName = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                                "VERTX_VERTICLE_WORKER_POOL_NAME", annotation.value());
                        if (poolName != null && !poolName.isEmpty()) {
                            Thread.currentThread().setName(poolName + "-startup");
                        }

                        // Guard against double-start
                        if (!startedVerticleKeys.add(verticlePkgName)) {
                            startPromise.tryComplete();
                            return;
                        }

                        @SuppressWarnings("rawtypes")
                        ServiceLoader<VerticleStartup> startups = ServiceLoader.load(VerticleStartup.class);
                        startHooks(
                                startPromise,
                                vertx,
                                this,
                                verticlePkgName,
                                startups.stream()
                                        .map(ServiceLoader.Provider::get)
                                        .filter(a -> {
                                            String startupPkg =
                                                    a.getClass().getPackage().getName();

                                            // Always allow core vertx SPI startups
                                            if (startupPkg.startsWith("com.guicedee.vertx.spi")) {
                                                return true;
                                            }

                                            // Must match this verticle's package or its capabilities
                                            boolean matchesThisVerticle =
                                                    packageNames.stream().anyMatch(startupPkg::startsWith);
                                            if (!matchesThisVerticle) {
                                                return false;
                                            }

                                            // Exclude if a more-specific nested @Verticle claims this startup's package
                                            boolean claimedByNested = nestedVerticlePrefixes.stream()
                                                    .anyMatch(startupPkg::startsWith);
                                            return !claimedByNested;
                                        })
                                        // Exclude any startup that was already dispatched by another verticle.
                                        // Core SPI startups (com.guicedee.vertx.spi) are exempt — they are
                                        // designed to run per-verticle with different assignedPackage values
                                        // (e.g. VertxConsumersStartup deploys consumers scoped to each verticle).
                                        .filter(a -> a.getClass()
                                                        .getPackage()
                                                        .getName()
                                                        .startsWith("com.guicedee.vertx.spi")
                                                || dispatchedStartups.add(
                                                        a.getClass().getName()))
                                        .toList());
                    }
                });
            }

            // Add a default verticle for everything NOT covered by annotated packages
            // Build an immutable snapshot of prefixes to test against
            final List<String> prefixes = List.copyOf(allAnnotatedPackages);
            map.put("", new AbstractVerticle() {
                @Override
                public void start(Promise<Void> startPromise) throws Exception {
                    @SuppressWarnings("rawtypes")
                    ServiceLoader<VerticleStartup> startups = ServiceLoader.load(VerticleStartup.class);
                    startHooks(
                            startPromise,
                            vertx,
                            this,
                            "",
                            startups.stream()
                                    .map(ServiceLoader.Provider::get)
                                    // Only include startups whose package does NOT start with any annotated prefix
                                    .filter(a -> prefixes.stream()
                                            .noneMatch(pkg -> !pkg.isEmpty()
                                                    && a.getClass()
                                                            .getPackage()
                                                            .getName()
                                                            .startsWith(pkg)))
                                    // Exclude any startup already dispatched by a specific verticle.
                                    // Core SPI startups are exempt — they run per-verticle.
                                    .filter(a ->
                                            a.getClass().getPackage().getName().startsWith("com.guicedee.vertx.spi")
                                                    || dispatchedStartups.add(
                                                            a.getClass().getName()))
                                    .toList());
                }
            });

            // Deploy all prepared verticles once after map is complete.
            // Deploy in the same bottom-up order: deepest verticles first, default ("") last.
            List<String> deployOrder = new ArrayList<>(
                    sortedEntries.stream().map(Map.Entry::getKey).toList());
            deployOrder.add(""); // default verticle last
            for (String key : deployOrder) {
                io.vertx.core.Verticle value = map.get(key);
                if (value == null) continue;

                DeploymentOptions opts;
                if (key.isEmpty()) {
                    opts = toDeploymentOptions(null);
                    log.info("🚀 Deploying Default Verticle for non-annotated packages");
                } else {
                    Verticle ann = verticleAnnotations.get(key);
                    opts = ann != null ? toDeploymentOptions(ann) : toDeploymentOptions(null);
                    log.info("🚀 Deploying Verticle: {} - workerPool={}", key, ann != null ? ann.value() : "default");
                }
                var verticalFuture = VertXPreStartup.getVertx().deployVerticle(value, opts);
                verticleFutures.put(key, verticalFuture);
            }
        }
        // Expose annotated prefixes globally for other components (like consumer registration filtering)
        annotatedPrefixes.clear();
        annotatedPrefixes.addAll(map.keySet());
        verticlePackages.putAll(map);
        return map;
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
        if (annotation.capabilities().length == 0) {
            for (Verticle.Capabilities value : Verticle.Capabilities.values()) {
                packageNames.add(value.getPackageName());
            }
        } else {
            for (Verticle.Capabilities capability : annotation.capabilities()) {
                packageNames.add(capability.getPackageName());
            }
        }
        return packageNames;
    }

    /**
     * Reconstructs a {@link Verticle} annotation instance from ClassGraph's {@link AnnotationInfo}.
     * This is needed because package-level annotations cannot be retrieved via {@code Class.getDeclaredAnnotation()},
     * so we must read the annotation parameter values from ClassGraph's scan results.
     */
    private Verticle reconstructVerticleAnnotation(AnnotationInfo annotationInfo) {
        var params = annotationInfo.getParameterValues();
        return new Verticle() {
            @Override
            public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return Verticle.class;
            }

            @Override
            public ThreadingModel threadingModel() {
                Object val = params.getValue("threadingModel");
                if (val != null) {
                    try {
                        return ThreadingModel.valueOf(((io.github.classgraph.AnnotationEnumValue) val).getValueName());
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                return ThreadingModel.EVENT_LOOP;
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
                Object val = params.getValue("maxWorkerExecuteTimeUnit");
                if (val != null) {
                    try {
                        return TimeUnit.valueOf(((io.github.classgraph.AnnotationEnumValue) val).getValueName());
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                return TimeUnit.MILLISECONDS;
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
        };
    }

    private DeploymentOptions toDeploymentOptions(Verticle vertical) {
        Verticle wrapped = new Verticle() {
            @Override
            public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return Verticle.class;
            }

            @Override
            public ThreadingModel threadingModel() {
                String threadingStr = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_THREADING_MODEL",
                        (vertical == null ? ThreadingModel.EVENT_LOOP : vertical.threadingModel()).name());
                try {
                    return ThreadingModel.valueOf(threadingStr);
                } catch (IllegalArgumentException e) {
                    return (vertical == null ? ThreadingModel.EVENT_LOOP : vertical.threadingModel());
                }
            }

            @Override
            public int defaultInstances() {
                return Integer.parseInt(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_DEFAULT_INSTANCES",
                        String.valueOf((vertical == null ? 1 : vertical.defaultInstances()))));
            }

            @Override
            public boolean ha() {
                return Boolean.parseBoolean(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_HA", String.valueOf((vertical == null ? false : vertical.ha()))));
            }

            @Override
            public String value() {
                return com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_WORKER_POOL_NAME", (vertical == null ? "" : vertical.value()));
            }

            @Override
            public int workerPoolSize() {
                return Integer.parseInt(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_WORKER_POOL_SIZE",
                        String.valueOf((vertical == null ? 20 : vertical.workerPoolSize()))));
            }

            @Override
            public long maxWorkerExecuteTime() {
                return Long.parseLong(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_MAX_WORKER_EXECUTE_TIME",
                        String.valueOf((vertical == null ? 60000L : vertical.maxWorkerExecuteTime()))));
            }

            @Override
            public TimeUnit maxWorkerExecuteTimeUnit() {
                String unitStr = com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                        "VERTX_VERTICLE_MAX_WORKER_EXECUTE_TIME_UNIT",
                        (vertical == null ? TimeUnit.MILLISECONDS : vertical.maxWorkerExecuteTimeUnit()).name());
                try {
                    return TimeUnit.valueOf(unitStr);
                } catch (IllegalArgumentException e) {
                    return (vertical == null ? TimeUnit.MILLISECONDS : vertical.maxWorkerExecuteTimeUnit());
                }
            }

            @Override
            public Capabilities[] capabilities() {
                return (vertical == null ? new Capabilities[0] : vertical.capabilities());
            }
        };

        DeploymentOptions d = new DeploymentOptions();
        if (wrapped.ha()) {
            d.setHa(true);
        }
        if (wrapped.threadingModel() != ThreadingModel.EVENT_LOOP) {
            d.setThreadingModel(wrapped.threadingModel());
        }
        if (wrapped.defaultInstances() != 1) {
            d.setInstances(wrapped.defaultInstances());
        }
        if (!Strings.isNullOrEmpty(wrapped.value())) {
            d.setWorkerPoolName(wrapped.value());
        }
        if (wrapped.workerPoolSize() != 20) {
            d.setWorkerPoolSize(wrapped.workerPoolSize());
        }
        d.setMaxWorkerExecuteTime(wrapped.maxWorkerExecuteTime());
        d.setMaxWorkerExecuteTimeUnit(wrapped.maxWorkerExecuteTimeUnit());
        return d;
    }
}

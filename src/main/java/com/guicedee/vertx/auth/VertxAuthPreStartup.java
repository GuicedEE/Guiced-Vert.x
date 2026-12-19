// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.utils.ClassLoading;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.client.services.lifecycle.IGuicePreStartup;
import io.github.classgraph.ClassInfoList;
import io.github.classgraph.ScanResult;
import io.vertx.core.Future;
import io.vertx.ext.auth.ChainAuth;
import io.vertx.ext.auth.KeyStoreOptions;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import io.vertx.ext.auth.authorization.AuthorizationProvider;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.util.*;

/**
 * Discovers {@link AuthOptions} annotations at startup and builds the
 * authentication/authorization provider chain.
 * <p>
 * Runs after {@code VertXPreStartup} (sort order MIN+50) to ensure
 * the Vert.x instance is available.
 */
@Log4j2
public class VertxAuthPreStartup implements IGuicePreStartup<VertxAuthPreStartup> {
    private static AuthOptions authOptions;

    public static synchronized AuthOptions getAuthOptions() {
        return authOptions;
    }

    private static ChainAuth chainAuth;

    public static synchronized ChainAuth getChainAuth() {
        return chainAuth;
    }

    @Getter
    private static final List<AuthenticationProvider> authenticationProviders = new ArrayList<>();

    @Getter
    private static final List<AuthorizationProvider> authorizationProviders = new ArrayList<>();

    private static KeyStoreOptions keyStoreOptions;

    public static synchronized KeyStoreOptions getKeyStoreOptions() {
        return keyStoreOptions;
    }

    @Getter
    private static final List<PubSecKeyOptions> pubSecKeyOptionsList = new ArrayList<>();

    /**
     * Fully-qualified names of the {@code @*Options} auth annotations. Referenced by name (not
     * {@code Class}) so that optional auth modules absent from the module path don't trigger
     * {@link ClassNotFoundException} during the cheap "is any auth configured?" check.
     */
    private static final List<String> AUTH_OPTION_ANNOTATIONS = List.of(
            "com.guicedee.vertx.auth.AuthOptions",
            "com.guicedee.vertx.auth.oauth2.OAuth2Options",
            "com.guicedee.vertx.auth.jwt.JwtAuthOptions",
            "com.guicedee.vertx.auth.abac.AbacOptions",
            "com.guicedee.vertx.auth.otp.OtpAuthOptions",
            "com.guicedee.vertx.auth.properties.PropertyFileAuthOptions",
            "com.guicedee.vertx.auth.ldap.LdapAuthOptions",
            "com.guicedee.vertx.auth.htpasswd.HtpasswdAuthOptions",
            "com.guicedee.vertx.auth.htdigest.HtdigestAuthOptions");

    @Override
    public List<Future<Boolean>> onStartup() {
        return initializeAuthentication();
    }

    private static synchronized List<Future<Boolean>> initializeAuthentication() {
        ScanResult scanResult = Discovery.scanResult();
        authOptions = Discovery.singleAnnotation(AuthOptions.class)
                .map(VertxAuthPreStartup::wrapAuthOptions)
                .orElse(null);

        // Load any explicitly-registered (ServiceLoader / module-info provides) custom providers up
        // front — these are an opt-in signal that auth is wanted, independent of the annotations.
        Set<IGuicedAuthenticationProvider> authProviderSet =
                IGuiceContext.loaderToSetNoInjection(ServiceLoader.load(IGuicedAuthenticationProvider.class));
        Set<IGuicedAuthorizationProvider> authzProviderSet =
                IGuiceContext.loaderToSetNoInjection(ServiceLoader.load(IGuicedAuthorizationProvider.class));

        // Short-circuit: if no auth annotation is present and no custom provider is registered, skip
        // all provider discovery, instantiation and per-provider annotation scans entirely. The auth
        // SPIs are opt-in — there is nothing to wire when nothing requests authentication.
        if (authOptions == null
                && authProviderSet.isEmpty()
                && authzProviderSet.isEmpty()
                && !hasAnyAuthAnnotation(scanResult)) {
            log.debug(
                    "🔐 No @AuthOptions/auth annotations and no auth providers registered — skipping Vert.x auth discovery");
            return List.of(Future.succeededFuture(true));
        }

        if (authOptions != null) {
            applyAuthOptions(authOptions);
        }

        addDiscoveredProviders(IGuicedAuthenticationProvider.class, authProviderSet);
        for (IGuicedAuthenticationProvider spiProvider : authProviderSet) {
            AuthenticationProvider provider = spiProvider.getAuthenticationProvider();
            if (provider != null) {
                authenticationProviders.add(provider);
                log.info("Registered authentication provider: {}", spiProvider.getClass().getName());
            }
        }
        addDiscoveredProviders(IGuicedAuthorizationProvider.class, authzProviderSet);
        for (IGuicedAuthorizationProvider spiProvider : authzProviderSet) {
            AuthorizationProvider provider = spiProvider.getAuthorizationProvider();
            if (provider != null) {
                authorizationProviders.add(provider);
                log.info("Registered authorization provider: {}", spiProvider.getClass().getName());
            }
        }
        buildChain();
        configurePrng();
        log.debug("Vert.x auth startup complete: {} authentication provider(s), {} authorization provider(s)",
                authenticationProviders.size(), authorizationProviders.size());
        return List.of(Future.succeededFuture(true));
    }

    private static <P> void addDiscoveredProviders(Class<P> serviceType, Set<P> providers) {
        for (Class<?> candidate : Discovery.implementations(serviceType)) {
            try {
                Class<? extends P> type = candidate.asSubclass(serviceType);
                if (Discovery.isConcrete(type) && providers.stream().noneMatch(provider -> provider.getClass() == type)) {
                    providers.add(type.getDeclaredConstructor().newInstance());
                    log.debug("Dynamically added {} provider {}", serviceType.getSimpleName(), type.getName());
                }
            } catch (NoClassDefFoundError unavailable) {
                log.debug("Skipping optional provider {}", candidate.getName(), unavailable);
            } catch (ReflectiveOperationException | RuntimeException failure) {
                log.warn("Failed to instantiate provider {}", candidate.getName(), failure);
            }
        }
        IGuiceContext.getAllLoadedServices().put(serviceType, providers);
    }

    private static void buildChain() {
        // Build ChainAuth if there are authentication providers
        if (!authenticationProviders.isEmpty()) {
            AuthOptions.ChainMode mode = authOptions != null ? authOptions.chainMode() : AuthOptions.ChainMode.ANY;
            String modeEnv = env("CHAIN_MODE", mode.name());
            AuthOptions.ChainMode resolvedMode = AuthOptions.ChainMode.valueOf(modeEnv);

            chainAuth = resolvedMode == AuthOptions.ChainMode.ALL ? ChainAuth.all() : ChainAuth.any();
            for (AuthenticationProvider provider : authenticationProviders) {
                chainAuth.add(provider);
            }
            log.info(
                    "Built ChainAuth ({}) with {} authentication provider(s)",
                    resolvedMode,
                    authenticationProviders.size());
        }

    }

    /**
     * Returns {@code true} when any auth {@code @*Options} annotation is present on a class or
     * {@code package-info.java}. Used as a cheap gate to skip provider discovery when auth is
     * not configured. Annotations are looked up by FQN so optional modules absent from the
     * module path are simply not found (rather than failing the scan).
     */
    private static boolean hasAnyAuthAnnotation(ScanResult scanResult) {
        if (AUTH_OPTION_ANNOTATIONS.stream().anyMatch(Discovery::hasRegisteredAnnotation)) return true;
        if (scanResult == null) return false;
        for (String annotationName : AUTH_OPTION_ANNOTATIONS) {
            if (!scanResult.getClassesWithAnnotation(annotationName).isEmpty()
                    || scanResult.getPackageInfo().stream()
                            .anyMatch(pkg -> pkg.getDirectAnnotationInfo(annotationName) != null)) {
                return true;
            }
        }
        return false;
    }

    private static AuthOptions wrapAuthOptions(AuthOptions ann) {
        return new AuthOptions() {
            @Override
            public Class<? extends java.lang.annotation.Annotation> annotationType() {
                return AuthOptions.class;
            }

            @Override
            public ChainMode chainMode() {
                return ChainMode.valueOf(env("CHAIN_MODE", ann.chainMode().name()));
            }

            @Override
            public AuthKeyStore keyStore() {
                return ann.keyStore();
            }

            @Override
            public AuthPubSecKey[] pubSecKeys() {
                return ann.pubSecKeys();
            }

            @Override
            public String prngAlgorithm() {
                return env("PRNG_ALGORITHM", ann.prngAlgorithm());
            }

            @Override
            public long prngSeedInterval() {
                return Long.parseLong(env("PRNG_SEED_INTERVAL", String.valueOf(ann.prngSeedInterval())));
            }

            @Override
            public int prngSeedBits() {
                return Integer.parseInt(env("PRNG_SEED_BITS", String.valueOf(ann.prngSeedBits())));
            }

            @Override
            public int leeway() {
                return Integer.parseInt(env("LEEWAY", String.valueOf(ann.leeway())));
            }
        };
    }

    /** Global fallback for provider JWT clock tolerance, in seconds. */
    public static int resolveLeeway() {
        var options = Discovery.singleAnnotation(AuthOptions.class).orElse(null);
        return Integer.parseInt(com.guicedee.client.Environment.getSystemPropertyOrEnvironment(
                "VERTX_AUTH_LEEWAY", String.valueOf(options == null ? 0 : options.leeway())));
    }

    private static void applyAuthOptions(AuthOptions opts) {
        // KeyStore configuration
        AuthKeyStore ks = opts.keyStore();
        String ksPath = env("KEYSTORE_PATH", ks.path());
        if (!ksPath.isBlank()) {
            keyStoreOptions = new KeyStoreOptions()
                    .setPath(ksPath)
                    .setType(env("KEYSTORE_TYPE", ks.type()))
                    .setPassword(env("KEYSTORE_PASSWORD", ks.password()));

            String alias = env("KEYSTORE_ALIAS", ks.alias());
            String aliasPassword = env("KEYSTORE_ALIAS_PASSWORD", ks.aliasPassword());
            if (!alias.isBlank() && !aliasPassword.isBlank()) {
                keyStoreOptions.putPasswordProtection(alias, aliasPassword);
            }

            log.info("Configured KeyStore: path={}, type={}", ksPath, keyStoreOptions.getType());
        }

        // PubSecKey configuration
        for (int i = 0; i < opts.pubSecKeys().length; i++) {
            AuthPubSecKey psk = opts.pubSecKeys()[i];
            String prefix = "PUBSECKEY_" + i;
            String algorithm = env(prefix + "_ALGORITHM", psk.algorithm());
            String buffer = env(prefix + "_BUFFER", psk.buffer());
            String path = env(prefix + "_PATH", psk.path());

            if (!algorithm.isBlank()) {
                PubSecKeyOptions options = new PubSecKeyOptions().setAlgorithm(algorithm);
                if (!buffer.isBlank()) {
                    options.setBuffer(io.vertx.core.buffer.Buffer.buffer(buffer));
                } else if (!path.isBlank()) {
                    // Load PEM content from file path using Vert.x filesystem
                    try {
                        io.vertx.core.buffer.Buffer fileContent = com.guicedee.vertx.spi.VertXPreStartup.getVertx()
                                .fileSystem()
                                .readFileBlocking(path);
                        options.setBuffer(fileContent);
                        log.info("Loaded PEM key from file: {}", path);
                    } catch (Exception e) {
                        log.error("Failed to load PEM key from file: {}", path, e);
                    }
                }
                pubSecKeyOptionsList.add(options);
                log.info("Configured PubSecKey[{}]: algorithm={}", i, algorithm);
            }
        }
    }

    private static void configurePrng() {
        if (authOptions == null) {
            return;
        }

        String prngAlgorithm = authOptions.prngAlgorithm();
        if (!prngAlgorithm.isBlank()) {
            System.setProperty("io.vertx.ext.auth.prng.algorithm", prngAlgorithm);
            log.info("PRNG algorithm set to: {}", prngAlgorithm);
        }

        long seedInterval = authOptions.prngSeedInterval();
        if (seedInterval > 0) {
            System.setProperty("io.vertx.ext.auth.prng.seed.interval", String.valueOf(seedInterval));
            log.info("PRNG seed interval set to: {}ms", seedInterval);
        }

        int seedBits = authOptions.prngSeedBits();
        if (seedBits > 0) {
            System.setProperty("io.vertx.ext.auth.prng.seed.bits", String.valueOf(seedBits));
            log.info("PRNG seed bits set to: {}", seedBits);
        }
    }

    static String env(String property, String defaultValue) {
        return Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_" + property, defaultValue);
    }

    /**
     * Resets all state — for testing purposes.
     */
    public static synchronized void reset() {
        authOptions = null;
        chainAuth = null;
        authenticationProviders.clear();
        authorizationProviders.clear();
        keyStoreOptions = null;
        pubSecKeyOptionsList.clear();
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 50;
    }
}

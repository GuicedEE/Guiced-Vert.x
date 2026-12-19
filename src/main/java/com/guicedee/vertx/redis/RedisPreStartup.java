// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.redis;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.Environment;
import com.guicedee.client.services.lifecycle.IGuicePreStartup;
import io.vertx.core.Future;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.util.ArrayList;
import java.util.List;

/**
 * Discovers {@link RedisOptions} annotations at startup and builds
 * {@link RedisConnectionInfo} instances that are used by the {@link RedisModule}.
 * <p>
 * Scans all classes and packages for {@code @RedisOptions} annotations,
 * resolves environment variable placeholders, and stores the resulting configurations.
 * <p>
 * Runs after {@code VertXPreStartup} (sort order MIN+60) to ensure
 * the Vert.x instance is available.
 */
@Log4j2
public class RedisPreStartup implements IGuicePreStartup<RedisPreStartup> {

    @Getter
    private static final List<RedisConnectionInfo> discoveredConnections = new ArrayList<>();

    @Override
    public List<Future<Boolean>> onStartup() {
        discoveredConnections.clear();

        for (var annotation : Discovery.annotations(RedisOptions.class))
            processAnnotations(new RedisOptions[] {annotation});

        if (!discoveredConnections.isEmpty()) {
            log.info(
                    "🔴 Discovered {} Redis connection(s) via @RedisOptions annotations", discoveredConnections.size());
        }

        return List.of();
    }

    private void processAnnotations(RedisOptions[] annotations) {
        for (RedisOptions opts : annotations) {
            RedisConnectionInfo info = buildFromAnnotation(opts);
            discoveredConnections.add(info);
            log.debug(
                    "  ↳ Redis connection '{}' — {} [{}]",
                    info.getName(),
                    info.getConnectionString(),
                    info.getRedisMode());
        }
    }

    /**
     * Builds a {@link RedisConnectionInfo} from a {@link RedisOptions} annotation,
     * resolving all environment variable placeholders.
     */
    public static RedisConnectionInfo buildFromAnnotation(RedisOptions opts) {
        RedisConnectionInfo info = new RedisConnectionInfo();

        // Name
        info.setName(resolve(opts.name(), "REDIS_NAME", "default"));

        // Connection string
        info.setConnectionString(resolve(opts.connectionString(), "REDIS_CONNECTION_STRING", "redis://localhost:6379"));

        // Additional endpoints
        String endpoints = Environment.getSystemPropertyOrEnvironment("REDIS_ENDPOINTS", ",", opts.endpoints());
        for (String endpoint : endpoints.split(",")) {
            String resolved = endpoint.trim();
            if (resolved != null && !resolved.isBlank()) {
                info.addEndpoint(resolved);
            }
        }

        info.setRedisMode(connectionMode(opts));

        // Password
        String password = resolve(opts.password(), "REDIS_PASSWORD", "");
        if (!password.isBlank()) {
            info.setPassword(password);
        }

        info.setMaxPoolSize(intOption("REDIS_MAX_POOL_SIZE", opts.maxPoolSize()));
        info.setMaxWaitingHandlers(intOption("REDIS_MAX_WAITING", opts.maxWaitingHandlers()));

        String tlsOverride = Environment.getSystemPropertyOrEnvironment("REDIS_TLS_ENABLED", null);
        info.setTlsEnabled(tlsOverride != null && !tlsOverride.isBlank()
                ? Boolean.parseBoolean(tlsOverride) : opts.tlsEnabled());

        String certPath = resolve(opts.tlsCertPath(), "REDIS_TLS_CERT_PATH", "");
        if (!certPath.isBlank()) {
            info.setTrustCertPath(certPath);
        }

        String verifyHost = resolve(opts.tlsVerifyHost(), "REDIS_TLS_VERIFY_HOST", "");
        info.setHostnameVerificationAlgorithm(verifyHost);

        info.setPreferredProtocol(connectionProtocol(opts));

        // Master name (sentinel)
        info.setMasterName(resolve(opts.masterName(), "REDIS_MASTER_NAME", "mymaster"));

        info.setDatabase(intOption("REDIS_DATABASE", opts.database()));

        // Default connection
        info.setDefaultConnection(Boolean.parseBoolean(Environment.getSystemPropertyOrEnvironment(
                "REDIS_DEFAULT_CONNECTION", Boolean.toString(opts.defaultConnection()))));

        return info;
    }

    private static int intOption(String key, int fallback) {
        String value = Environment.getSystemPropertyOrEnvironment(key, null);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
    }

    private static RedisConnectionInfo.RedisMode connectionMode(RedisOptions options) {
        String override = Environment.getSystemPropertyOrEnvironment("REDIS_MODE", null);
        String name = override == null || override.isBlank() ? options.mode().name()
                : override.toUpperCase(java.util.Locale.ROOT);
        return RedisConnectionInfo.RedisMode.valueOf(name);
    }

    private static RedisConnectionInfo.RedisProtocol connectionProtocol(RedisOptions options) {
        String override = Environment.getSystemPropertyOrEnvironment("REDIS_PROTOCOL", null);
        if (override != null && !override.isBlank()) {
            return RedisConnectionInfo.RedisProtocol.valueOf(override.toUpperCase(java.util.Locale.ROOT));
        }
        return switch (options.protocol()) {
            case AUTO -> null;
            case RESP2 -> RedisConnectionInfo.RedisProtocol.RESP2;
            case RESP3 -> RedisConnectionInfo.RedisProtocol.RESP3;
        };
    }

    /** Resolves the normal option key before interpreting the annotation fallback. */
    private static String resolve(String annotationValue, String envKey, String fallback) {
        return Environment.getSystemPropertyOrEnvironment(
                envKey, annotationValue != null && !annotationValue.isBlank() ? annotationValue : fallback);
    }

    /** Resolves explicit placeholders or a bare configuration name in annotation text. */
    public static String resolveEnvPlaceholders(String value) {
        return com.guicedee.client.Environment.resolveAnnotationValue(value);
    }

    @Override
    public Integer sortOrder() {
        return Integer.MIN_VALUE + 60;
    }
}

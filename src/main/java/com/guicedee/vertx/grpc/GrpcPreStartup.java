// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.grpc;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.Environment;
import com.guicedee.client.services.lifecycle.IGuicePreStartup;
import io.vertx.core.Future;
import lombok.Getter;
import lombok.extern.log4j.Log4j2;

import java.util.ArrayList;
import java.util.List;

/**
 * Discovers {@link GrpcOptions} annotations at startup and builds
 * {@link GrpcConnectionInfo} instances that are used by the GrpcModule.
 * <p>
 * Scans all classes and packages for {@code @GrpcOptions} annotations,
 * resolves environment variable placeholders, and stores the resulting configurations.
 * <p>
 * Runs after {@code VertXPreStartup} (sort order MIN+62) to ensure
 * the Vert.x instance is available.
 */
@Log4j2
public class GrpcPreStartup implements IGuicePreStartup<GrpcPreStartup> {

    @Getter
    private static final List<GrpcConnectionInfo> discoveredConnections = new ArrayList<>();

    @Override
    public List<Future<Boolean>> onStartup() {
        discoveredConnections.clear();

        for (var annotation : Discovery.annotations(GrpcOptions.class))
            processAnnotations(new GrpcOptions[] {annotation});

        if (!discoveredConnections.isEmpty()) {
            log.info(
                    "📡 Discovered {} gRPC configuration(s) via @GrpcOptions annotations",
                    discoveredConnections.size());
        }

        return List.of();
    }

    private void processAnnotations(GrpcOptions[] annotations) {
        for (GrpcOptions opts : annotations) {
            GrpcConnectionInfo info = buildFromAnnotation(opts);
            discoveredConnections.add(info);
            log.debug("  ↳ gRPC config '{}' — {}:{}", info.getName(), info.getHost(), info.getPort());
        }
    }

    /**
     * Builds a {@link GrpcConnectionInfo} from a {@link GrpcOptions} annotation,
     * resolving all environment variable placeholders.
     */
    public static GrpcConnectionInfo buildFromAnnotation(GrpcOptions opts) {
        GrpcConnectionInfo info = new GrpcConnectionInfo();

        // Name
        info.setName(resolve(opts.name(), "GRPC_NAME", "default"));

        // Host
        info.setHost(resolve(opts.host(), "GRPC_HOST", "0.0.0.0"));

        info.setPort(intOption("GRPC_PORT", opts.port()));
        info.setTlsEnabled(booleanOption("GRPC_TLS_ENABLED", opts.tlsEnabled()));
        String certPath = resolve(opts.tlsCertPath(), "GRPC_TLS_CERT_PATH", "");
        if (!certPath.isBlank()) {
            info.setTlsCertPath(certPath);
        }
        String keyPath = resolve(opts.tlsKeyPath(), "GRPC_TLS_KEY_PATH", "");
        if (!keyPath.isBlank()) {
            info.setTlsKeyPath(keyPath);
        }
        info.setMaxMessageSize(intOption("GRPC_MAX_MESSAGE_SIZE", opts.maxMessageSize()));
        info.setDeadlinePropagation(booleanOption("GRPC_DEADLINE_PROPAGATION", opts.deadlinePropagation()));
        info.setScheduleDeadlineAutomatically(booleanOption("GRPC_SCHEDULE_DEADLINE", opts.scheduleDeadlineAutomatically()));
        info.setGrpcWebEnabled(booleanOption("GRPC_WEB_ENABLED", opts.grpcWebEnabled()));
        info.setTranscodingEnabled(booleanOption("GRPC_TRANSCODING_ENABLED", opts.transcodingEnabled()));

        // Default connection
        info.setDefaultConnection(Boolean.parseBoolean(Environment.getSystemPropertyOrEnvironment(
                "GRPC_DEFAULT_CONNECTION", Boolean.toString(opts.defaultConnection()))));

        return info;
    }

    private static int intOption(String key, int fallback) {
        String value = Environment.getSystemPropertyOrEnvironment(key, null);
        return value == null || value.isBlank() ? fallback : Integer.parseInt(value);
    }

    private static boolean booleanOption(String key, boolean fallback) {
        String value = Environment.getSystemPropertyOrEnvironment(key, null);
        return value == null || value.isBlank() ? fallback : Boolean.parseBoolean(value);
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
        return Integer.MIN_VALUE + 62;
    }
}

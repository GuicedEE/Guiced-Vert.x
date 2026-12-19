// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import com.guicedee.client.Environment;
import io.vertx.core.json.JsonObject;
import io.vertx.core.net.*;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/** Apply explicit settings only, preserving native defaults and validation in the Vert.x setters. */
public final class ConfiguredOptions {
    private ConfiguredOptions() {}

    public static void apply(String key, Consumer<String> setter) {
        String text = Environment.getSystemPropertyOrEnvironment(key);
        if (text == null) return;
        try {
            setter.accept(text);
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("Invalid configuration for " + key, invalid);
        }
    }

    public static boolean flag(String value) {
        if ("true".equalsIgnoreCase(value.trim())) return true;
        if ("false".equalsIgnoreCase(value.trim())) return false;
        throw new IllegalArgumentException("Expected true or false");
    }

    public static List<String> list(String value) {
        return Arrays.stream(value.split(",")).map(String::trim).filter(item -> !item.isEmpty()).toList();
    }

    public static <T extends Enum<T>> T choice(Class<T> type, String value) {
        for (T constant : type.getEnumConstants()) {
            if (constant.name().equalsIgnoreCase(value.trim())) return constant;
        }
        throw new IllegalArgumentException("Expected a " + type.getSimpleName() + " constant");
    }

    public static SSLEngineOptions engine(String value) {
        return switch (value.trim().toUpperCase(Locale.ROOT)) {
            case "JDK" -> new JdkSSLEngineOptions();
            case "OPENSSL" -> new OpenSSLEngineOptions();
            default -> throw new IllegalArgumentException("Expected JDK or OPENSSL");
        };
    }

    public static KeyCertOptions certificate(String value) {
        var json = new JsonObject(value);
        return switch (json.getString("type", "JKS").toUpperCase(Locale.ROOT)) {
            case "JKS" -> new JksOptions(json);
            case "PFX", "PKCS12" -> new PfxOptions(json);
            case "PEM" -> new PemKeyCertOptions(json);
            default -> throw new IllegalArgumentException("Expected JKS, PKCS12 or PEM");
        };
    }

    public static TrustOptions trust(String value) {
        var json = new JsonObject(value);
        if ("PEM".equalsIgnoreCase(json.getString("type"))) return new PemTrustOptions(json);
        return (TrustOptions) certificate(value);
    }

    static void configure(io.vertx.core.VertxOptions target) {
        apply("VERTX_ADDRESS_RESOLVER_OPTIONS", value -> target.setAddressResolverOptions(new io.vertx.core.dns.AddressResolverOptions(new JsonObject(value))));
        apply("VERTX_EVENT_BUS_OPTIONS", value -> target.setEventBusOptions(new io.vertx.core.eventbus.EventBusOptions(new JsonObject(value))));
        apply("VERTX_FILE_SYSTEM_OPTIONS", value -> target.setFileSystemOptions(new io.vertx.core.file.FileSystemOptions(new JsonObject(value))));
        apply("VERTX_METRICS_OPTIONS", value -> target.setMetricsOptions(new io.vertx.core.metrics.MetricsOptions(new JsonObject(value))));
        apply("VERTX_TRACING_OPTIONS", value -> target.setTracingOptions(new io.vertx.core.tracing.TracingOptions(new JsonObject(value))));
    }

    static void configure(io.vertx.core.eventbus.EventBusOptions target) {
        apply("VERTX_EVENTBUS_CLUSTER_NODE_METADATA", value -> target.setClusterNodeMetadata(new JsonObject(value)));
        apply("VERTX_EVENTBUS_ENABLED_SECURE_TRANSPORT_PROTOCOLS", value -> target.setEnabledSecureTransportProtocols(java.util.Set.copyOf(list(value))));
        apply("VERTX_EVENTBUS_IDLE_TIMEOUT", value -> target.setIdleTimeout(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_IDLE_TIMEOUT_UNIT", value -> target.setIdleTimeoutUnit(choice(java.util.concurrent.TimeUnit.class, value)));
        apply("VERTX_EVENTBUS_KEY_CERT_OPTIONS", value -> target.setKeyCertOptions(certificate(value)));
        apply("VERTX_EVENTBUS_LOG_ACTIVITY", value -> target.setLogActivity(flag(value)));
        apply("VERTX_EVENTBUS_READ_IDLE_TIMEOUT", value -> target.setReadIdleTimeout(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_RECEIVE_BUFFER_SIZE", value -> target.setReceiveBufferSize(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_REUSE_ADDRESS", value -> target.setReuseAddress(flag(value)));
        apply("VERTX_EVENTBUS_REUSE_PORT", value -> target.setReusePort(flag(value)));
        apply("VERTX_EVENTBUS_SEND_BUFFER_SIZE", value -> target.setSendBufferSize(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_SO_LINGER", value -> target.setSoLinger(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_SSL", value -> target.setSsl(flag(value)));
        apply("VERTX_EVENTBUS_SSL_ENGINE_OPTIONS", value -> target.setSslEngineOptions(engine(value)));
        apply("VERTX_EVENTBUS_SSL_HANDSHAKE_TIMEOUT", value -> target.setSslHandshakeTimeout(Long.parseLong(value.trim())));
        apply("VERTX_EVENTBUS_SSL_HANDSHAKE_TIMEOUT_UNIT", value -> target.setSslHandshakeTimeoutUnit(choice(java.util.concurrent.TimeUnit.class, value)));
        apply("VERTX_EVENTBUS_TCP_CORK", value -> target.setTcpCork(flag(value)));
        apply("VERTX_EVENTBUS_TCP_FAST_OPEN", value -> target.setTcpFastOpen(flag(value)));
        apply("VERTX_EVENTBUS_TCP_KEEP_ALIVE", value -> target.setTcpKeepAlive(flag(value)));
        apply("VERTX_EVENTBUS_TCP_NO_DELAY", value -> target.setTcpNoDelay(flag(value)));
        apply("VERTX_EVENTBUS_TCP_QUICK_ACK", value -> target.setTcpQuickAck(flag(value)));
        apply("VERTX_EVENTBUS_TCP_USER_TIMEOUT", value -> target.setTcpUserTimeout(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_TRAFFIC_CLASS", value -> target.setTrafficClass(Integer.parseInt(value.trim())));
        apply("VERTX_EVENTBUS_TRUST_OPTIONS", value -> target.setTrustOptions(trust(value)));
        apply("VERTX_EVENTBUS_USE_ALPN", value -> target.setUseAlpn(flag(value)));
        apply("VERTX_EVENTBUS_WRITE_IDLE_TIMEOUT", value -> target.setWriteIdleTimeout(Integer.parseInt(value.trim())));
    }

    static void configure(io.vertx.core.dns.AddressResolverOptions target) {
        apply("VERTX_ADDR_RESOLVER_HOSTS_VALUE", value -> target.setHostsValue(io.vertx.core.buffer.Buffer.buffer(value)));
    }

    static void configure(io.vertx.core.DeploymentOptions target) {
        apply("VERTX_VERTICLE_CLASS_LOADER", value -> target.setClassLoader(loader(value)));
        apply("VERTX_VERTICLE_CONFIG", value -> target.setConfig(new JsonObject(value)));
    }

    private static ClassLoader loader(String value) {
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "context" -> Thread.currentThread().getContextClassLoader();
            case "system" -> ClassLoader.getSystemClassLoader();
            case "platform" -> ClassLoader.getPlatformClassLoader();
            default -> throw new IllegalArgumentException("Expected context, system or platform");
        };
    }
}

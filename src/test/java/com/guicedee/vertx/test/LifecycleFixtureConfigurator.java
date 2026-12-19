// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.vertx.spi.ClusterVertxConfigurator;
import io.vertx.core.Completable;
import io.vertx.core.Future;
import io.vertx.core.VertxBuilder;
import io.vertx.core.VertxOptions;
import io.vertx.core.spi.cluster.ClusterManager;

import java.lang.reflect.Proxy;

/**
 * Disposable fixture that lets a test make a start fail at a chosen stage. It is inert
 * ({@link Mode#OFF}) unless a test switches it on, and never touches a real cluster.
 */
public final class LifecycleFixtureConfigurator implements ClusterVertxConfigurator {
    public enum Mode {
        OFF,
        FAIL_OPTIONS,
        FAIL_CLUSTER_JOIN
    }

    static volatile Mode mode = Mode.OFF;

    @Override
    public boolean enabled() {
        return mode == Mode.FAIL_CLUSTER_JOIN;
    }

    @Override
    public VertxOptions options(VertxOptions options) {
        if (mode == Mode.FAIL_OPTIONS) throw new IllegalStateException("fixture-options-failure");
        return options;
    }

    @Override
    public VertxBuilder builder(VertxBuilder builder) {
        return enabled() ? ClusterVertxConfigurator.super.builder(builder) : builder;
    }

    /** A cluster manager that accepts everything and refuses only to join. */
    @Override
    public ClusterManager getClusterManager() {
        return (ClusterManager) Proxy.newProxyInstance(
                ClusterManager.class.getClassLoader(), new Class<?>[] {ClusterManager.class}, (proxy, method, args) -> {
                    for (Object argument : args == null ? new Object[0] : args) {
                        if (argument instanceof Completable<?> completion) {
                            @SuppressWarnings("unchecked")
                            var typed = (Completable<Object>) completion;
                            if (method.getName().equals("join")) typed.fail(new IllegalStateException("fixture-cluster-join"));
                            else typed.succeed(null);
                        }
                    }
                    Class<?> type = method.getReturnType();
                    if (type == Future.class) return Future.succeededFuture();
                    if (type == boolean.class) return false;
                    if (type == int.class) return 0;
                    if (type == long.class) return 0L;
                    if (type == String.class) return "fixture-node";
                    return null;
                });
    }
}

// SPDX-License-Identifier: Apache-2.0
open module guiced.vertx.test {
    requires com.google.guice;
    requires com.guicedee.client;
    requires com.guicedee.vertx;
    requires com.guicedee.jsonrepresentation;
    requires io.vertx.core;
    requires io.vertx.auth.common;
    requires io.vertx.auth.jwt;
    requires io.vertx.auth.oauth2;
    requires io.vertx.auth.properties;
    requires io.vertx.auth.abac;
    requires io.vertx.auth.htpasswd;
    requires io.vertx.auth.otp;
    requires io.vertx.httpproxy;
    requires io.vertx.redis.client;
    requires io.vertx.grpc.server;
    requires io.vertx.grpc.client;
    requires io.vertx.grpc.common;
    requires io.github.classgraph;
    requires org.apache.logging.log4j;
    requires static lombok;
    requires org.junit.jupiter.api;

    exports com.guicedee.vertx.test;
    exports com.guicedee.vertx.spi.test;

    uses io.vertx.core.spi.JsonFactory;

    provides com.guicedee.vertx.spi.VertxConfigurator with
            com.guicedee.vertx.test.EnvironmentOptionsObserver,
            com.guicedee.vertx.test.LifecycleFixtureConfigurator;

    uses com.guicedee.client.services.lifecycle.IGuicePreDestroy;

    provides com.guicedee.client.services.IGuiceProvider with
            com.guicedee.vertx.test.TestGuiceProvider;

    provides com.guicedee.client.services.IGuiceDiscovery with
            com.guicedee.vertx.test.TestFixtureDiscovery;

    provides com.guicedee.vertx.spi.VerticleStartup with fixtures.vertx.worker.WorkerStartup;
}

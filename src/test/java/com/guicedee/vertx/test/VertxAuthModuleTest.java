// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.google.inject.ConfigurationException;
import com.google.inject.Guice;
import com.google.inject.Key;
import com.google.inject.name.Names;
import com.guicedee.vertx.auth.VertxAuthModule;
import com.guicedee.vertx.auth.VertxAuthPreDestroy;
import com.guicedee.vertx.auth.VertxAuthPreStartup;
import com.guicedee.vertx.auth.properties.PropertyFileAuthenticationProvider;
import com.guicedee.vertx.auth.properties.PropertyFileAuthorizationProvider;
import com.guicedee.vertx.spi.VertXPreStartup;
import fixtures.vertx.AuthConfiguration;
import io.vertx.core.Future;
import io.vertx.ext.auth.ChainAuth;
import io.vertx.ext.auth.KeyStoreOptions;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import io.vertx.ext.auth.authentication.UsernamePasswordCredentials;
import io.vertx.ext.auth.authorization.AuthorizationProvider;
import io.vertx.ext.auth.properties.PropertyFileAuthentication;
import io.vertx.ext.auth.properties.PropertyFileAuthorization;
import io.vertx.ext.auth.prng.VertxContextPRNG;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class VertxAuthModuleTest {
    @AfterEach
    void reset() {
        try {
            new VertxAuthPreDestroy().onDestroy();
            new VertXPreStartup().onDestroy();
        } finally {
            TestFixtureDiscovery.use();
            TestGuiceContext.instance().destroy();
        }
    }

    @Test
    void emptyConfigurationLeavesAuthBindingsAbsent() {
        var injector = Guice.createInjector(new VertxAuthModule());

        assertNull(injector.getExistingBinding(Key.get(VertxContextPRNG.class)));
        assertNull(injector.getExistingBinding(Key.get(KeyStoreOptions.class)));
        assertThrows(ConfigurationException.class, () -> injector.getInstance(AuthenticationProvider.class));
        assertThrows(ConfigurationException.class, () -> injector.getInstance(AuthorizationProvider.class));
    }

    @Test
    void bindsSingleProviderDirectlyWhenThereIsNoChain() {
        AuthenticationProvider provider = credentials -> Future.failedFuture("fixture rejection");
        VertxAuthPreStartup.getAuthenticationProviders().add(provider);

        var injector = Guice.createInjector(new VertxAuthModule());

        assertSame(provider, injector.getInstance(AuthenticationProvider.class));
        assertThrows(ConfigurationException.class, () -> injector.getInstance(ChainAuth.class));
    }

    @Test
    void exposesConfiguredChainConcreteProvidersAndIndexedKeyOptions() throws Exception {
        TestFixtureDiscovery.use(AuthConfiguration.class,
                PropertyFileAuthenticationProvider.class, PropertyFileAuthorizationProvider.class);
        await(new VertXPreStartup().onStartup().getFirst());
        for (var startup : new VertxAuthPreStartup().onStartup()) {
            assertTrue(await(startup));
        }

        var injector = Guice.createInjector(new VertxAuthModule());
        var chain = injector.getInstance(ChainAuth.class);
        assertSame(chain, injector.getInstance(AuthenticationProvider.class));
        assertSame(VertxAuthPreStartup.getChainAuth(), chain);
        assertNotNull(await(chain.authenticate(new UsernamePasswordCredentials("tim", "mypassword"))));
        assertThrows(ExecutionException.class,
                () -> await(chain.authenticate(new UsernamePasswordCredentials("tim", "wrongpassword"))));

        var authn = PropertyFileAuthenticationProvider.getPropertyFileAuth();
        var authz = PropertyFileAuthorizationProvider.getPropertyFileAuthz();
        assertNotNull(authn);
        assertNotNull(authz);
        assertSame(authn, injector.getInstance(PropertyFileAuthentication.class));
        assertSame(authz, injector.getInstance(PropertyFileAuthorization.class));
        assertSame(authz, injector.getInstance(AuthorizationProvider.class));
        assertSame(authz, injector.getInstance(Key.get(AuthorizationProvider.class,
                Names.named(authz.getClass().getSimpleName()))));

        assertEquals("jceks", injector.getInstance(KeyStoreOptions.class).getType());
        assertEquals("HS256", injector.getInstance(Key.get(PubSecKeyOptions.class, Names.named("pubSecKey-0"))).getAlgorithm());
        assertEquals("HS512", injector.getInstance(Key.get(PubSecKeyOptions.class, Names.named("pubSecKey-1"))).getAlgorithm());
        assertThrows(ConfigurationException.class,
                () -> injector.getInstance(Key.get(PubSecKeyOptions.class, Names.named("pubSecKey-2"))));
        assertSame(injector.getInstance(VertxContextPRNG.class), injector.getInstance(VertxContextPRNG.class));
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}

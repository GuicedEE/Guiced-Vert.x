// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth;

import com.google.inject.AbstractModule;
import com.google.inject.Singleton;
import com.google.inject.name.Names;
import com.guicedee.client.services.lifecycle.IGuiceModule;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.ext.auth.ChainAuth;
import io.vertx.ext.auth.KeyStoreOptions;
import io.vertx.ext.auth.PubSecKeyOptions;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import io.vertx.ext.auth.authorization.AuthorizationProvider;
import io.vertx.ext.auth.prng.VertxContextPRNG;
import lombok.extern.log4j.Log4j2;

import java.util.List;

/**
 * Guice module that binds Vert.x authentication and authorization types.
 * <p>
 * Bindings created:
 * <ul>
 *   <li>{@code AuthenticationProvider} — the primary authentication provider (or ChainAuth if multiple)</li>
 *   <li>{@code ChainAuth} — the authentication chain (if providers exist)</li>
 *   <li>{@code AuthorizationProvider} — primary authorization provider (first registered)</li>
 *   <li>{@code Set<AuthorizationProvider>} — all registered authorization providers via Multibinder</li>
 *   <li>{@code VertxContextPRNG} — the shared PRNG instance</li>
 *   <li>{@code KeyStoreOptions} — if keystore is configured</li>
 * </ul>
 */
@Log4j2
public class VertxAuthModule extends AbstractModule implements IGuiceModule<VertxAuthModule> {
    @Override
    protected void configure() {
        // Skip all auth bindings if no authentication or authorization providers are registered
        if (VertxAuthPreStartup.getAuthenticationProviders().isEmpty()
                && VertxAuthPreStartup.getAuthorizationProviders().isEmpty()
                && VertxAuthPreStartup.getChainAuth() == null) {
            log.debug("🔐 No auth providers configured — skipping Vert.x Auth Guice bindings");
            return;
        }

        log.info("Configuring Vert.x Auth Guice bindings");

        // Bind VertxContextPRNG as singleton
        bind(VertxContextPRNG.class)
                .toProvider(() -> VertxContextPRNG.current(VertXPreStartup.getVertx()))
                .in(Singleton.class);

        // Bind ChainAuth and AuthenticationProvider
        ChainAuth chainAuth = VertxAuthPreStartup.getChainAuth();
        if (chainAuth != null) {
            bind(ChainAuth.class).toInstance(chainAuth);
            bind(AuthenticationProvider.class).toInstance(chainAuth);
            log.info(
                    "Bound ChainAuth and AuthenticationProvider ({} provider(s))",
                    VertxAuthPreStartup.getAuthenticationProviders().size());
        } else if (!VertxAuthPreStartup.getAuthenticationProviders().isEmpty()) {
            // Single provider — no chain needed
            AuthenticationProvider singleProvider =
                    VertxAuthPreStartup.getAuthenticationProviders().getFirst();
            bind(AuthenticationProvider.class).toInstance(singleProvider);
            log.info("Bound single AuthenticationProvider");
        }

        // Bind authorization providers with @Named qualifiers
        List<AuthorizationProvider> authzProviders = VertxAuthPreStartup.getAuthorizationProviders();
        for (int i = 0; i < authzProviders.size(); i++) {
            AuthorizationProvider provider = authzProviders.get(i);
            String name = provider.getClass().getSimpleName();
            bind(AuthorizationProvider.class).annotatedWith(Names.named(name)).toInstance(provider);
        }

        // Also bind the first as the primary AuthorizationProvider
        if (!authzProviders.isEmpty()) {
            bind(AuthorizationProvider.class).toInstance(authzProviders.getFirst());
            log.info("Bound {} authorization provider(s)", authzProviders.size());
        }

        // Bind KeyStoreOptions if configured
        KeyStoreOptions kso = VertxAuthPreStartup.getKeyStoreOptions();
        if (kso != null) {
            bind(KeyStoreOptions.class).toInstance(kso);
            log.info("Bound KeyStoreOptions");
        }

        // Bind PubSecKeyOptions list if configured
        List<PubSecKeyOptions> pskList = VertxAuthPreStartup.getPubSecKeyOptionsList();
        for (int i = 0; i < pskList.size(); i++) {
            bind(PubSecKeyOptions.class)
                    .annotatedWith(Names.named("pubSecKey-" + i))
                    .toInstance(pskList.get(i));
        }
        if (!pskList.isEmpty()) {
            log.info("Bound {} PubSecKeyOptions with @Named qualifiers", pskList.size());
        }

        // Bind OAuth2Auth if available (optional module)
        bindOptionalProvider("io.vertx.ext.auth.oauth2.OAuth2Auth",
                "com.guicedee.vertx.auth.oauth2.OAuth2AuthenticationProvider", "getOauth2Auth");
        bindOptionalProvider("io.vertx.ext.auth.jwt.JWTAuth",
                "com.guicedee.vertx.auth.jwt.JwtAuthenticationProvider", "getJwtAuth");
        bindOptionalProvider("io.vertx.ext.auth.abac.PolicyBasedAuthorizationProvider",
                "com.guicedee.vertx.auth.abac.AbacAuthorizationProvider", "getPolicyProvider");
        bindOptionalProvider("io.vertx.ext.auth.otp.hotp.HotpAuth",
                "com.guicedee.vertx.auth.otp.OtpAuthenticationProvider", "getOtpAuth");
        bindOptionalProvider("io.vertx.ext.auth.otp.totp.TotpAuth",
                "com.guicedee.vertx.auth.otp.OtpAuthenticationProvider", "getOtpAuth");
        bindOptionalProvider("io.vertx.ext.auth.properties.PropertyFileAuthentication",
                "com.guicedee.vertx.auth.properties.PropertyFileAuthenticationProvider", "getPropertyFileAuth");
        bindOptionalProvider("io.vertx.ext.auth.properties.PropertyFileAuthorization",
                "com.guicedee.vertx.auth.properties.PropertyFileAuthorizationProvider", "getPropertyFileAuthz");
        bindOptionalProvider("io.vertx.ext.auth.ldap.LdapAuthentication",
                "com.guicedee.vertx.auth.ldap.LdapAuthenticationProvider", "getLdapAuth");
        bindOptionalProvider("io.vertx.ext.auth.htpasswd.HtpasswdAuth",
                "com.guicedee.vertx.auth.htpasswd.HtpasswdAuthenticationProvider", "getHtpasswdAuth");
        bindOptionalProvider("io.vertx.ext.auth.htdigest.HtdigestAuth",
                "com.guicedee.vertx.auth.htdigest.HtdigestAuthenticationProvider", "getHtdigestAuth");
    }

    private void bindOptionalProvider(String typeName, String providerName, String getter) {
        try {
            bindIfInstance(Class.forName(typeName), Class.forName(providerName).getMethod(getter).invoke(null));
        } catch (ClassNotFoundException absent) {
            log.trace("Optional authentication binding unavailable for {}", typeName);
        } catch (ReflectiveOperationException | RuntimeException failure) {
            log.debug("Authentication binding skipped for {}", typeName, failure);
        }
    }

    private <T> void bindIfInstance(Class<T> type, Object provider) {
        if (type.isInstance(provider)) {
            bind(type).toInstance(type.cast(provider));
            log.info("Bound {}", type.getSimpleName());
        }
    }
}

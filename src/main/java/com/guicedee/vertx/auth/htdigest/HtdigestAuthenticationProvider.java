// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth.htdigest;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.utils.ClassLoading;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.vertx.auth.IGuicedAuthenticationProvider;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Vertx;
import io.vertx.ext.auth.authentication.AuthenticationProvider;
import lombok.extern.log4j.Log4j2;

/**
 * Auto-discovered htdigest authentication provider for Guiced.
 * <p>
 * Activated <strong>only</strong> when an {@link HtdigestAuthOptions} annotation is found.
 * Authentication only — htdigest provides no authorization.
 *
 * <h2>Environment variable overrides</h2>
 * <ul>
 *   <li>{@code VERTX_AUTH_HTDIGEST_PATH}</li>
 * </ul>
 */
@Log4j2
public class HtdigestAuthenticationProvider implements IGuicedAuthenticationProvider {
    private static io.vertx.ext.auth.htdigest.HtdigestAuth htdigestAuth;

    public static synchronized io.vertx.ext.auth.htdigest.HtdigestAuth getHtdigestAuth() {
        return htdigestAuth;
    }

    private static HtdigestAuthOptions htdigestAuthOptions;

    public static synchronized HtdigestAuthOptions getHtdigestAuthOptions() {
        return htdigestAuthOptions;
    }

    @Override
    public AuthenticationProvider getAuthenticationProvider() {
        return initializeProvider();
    }

    private static synchronized AuthenticationProvider initializeProvider() {
        htdigestAuthOptions = Discovery.singleAnnotation(HtdigestAuthOptions.class).orElse(null);

        if (htdigestAuthOptions == null) {
            log.debug("No @HtdigestAuthOptions annotation found — htdigest provider not activated");
            return null;
        }

        Vertx vertx = VertXPreStartup.getVertx();

        try {
            String path = resolvePath(htdigestAuthOptions);
            htdigestAuth = io.vertx.ext.auth.htdigest.HtdigestAuth.create(vertx, path);
            log.info("htdigest authentication provider created: path={}, realm={}", path, htdigestAuth.realm());
            return htdigestAuth;
        } catch (Exception e) {
            log.error("Failed to create htdigest authentication provider", e);
            return null;
        }
    }

    private static String resolvePath(HtdigestAuthOptions ann) {
        return Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_HTDIGEST_PATH", ann.path());
    }

    public static synchronized void reset() {
        htdigestAuth = null;
        htdigestAuthOptions = null;
    }

    @Override
    public Integer sortOrder() {
        return 150;
    }
}

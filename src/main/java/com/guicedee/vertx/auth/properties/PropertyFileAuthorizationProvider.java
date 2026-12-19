// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth.properties;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.utils.ClassLoading;

import com.guicedee.client.IGuiceContext;
import com.guicedee.vertx.auth.IGuicedAuthorizationProvider;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Vertx;
import io.vertx.ext.auth.authorization.AuthorizationProvider;
import lombok.extern.log4j.Log4j2;

/**
 * Auto-discovered property-file authorization provider for Guiced.
 * <p>
 * Activated <strong>only</strong> when a {@link PropertyFileAuthOptions} annotation is found.
 * Reads roles and permissions from the same Shiro-format properties file used
 * by {@link PropertyFileAuthenticationProvider}.
 */
@Log4j2
public class PropertyFileAuthorizationProvider implements IGuicedAuthorizationProvider {
    /**
     * Default Constructor for PropertyFileAuthorizationProvider
     */
    public PropertyFileAuthorizationProvider() {
        // No config required
    }

    private static io.vertx.ext.auth.properties.PropertyFileAuthorization propertyFileAuthz;

    public static synchronized io.vertx.ext.auth.properties.PropertyFileAuthorization getPropertyFileAuthz() {
        return propertyFileAuthz;
    }

    @Override
    public AuthorizationProvider getAuthorizationProvider() {
        return initializeProvider();
    }

    private static synchronized AuthorizationProvider initializeProvider() {
        PropertyFileAuthOptions ann = Discovery.singleAnnotation(PropertyFileAuthOptions.class).orElse(null);

        if (ann == null) {
            log.debug("No @PropertyFileAuthOptions found — property file authorization not activated");
            return null;
        }

        Vertx vertx = VertXPreStartup.getVertx();
        String path = PropertyFileAuthenticationProvider.resolvePath(ann);

        if (path.isBlank()) {
            return null;
        }

        try {
            propertyFileAuthz = io.vertx.ext.auth.properties.PropertyFileAuthorization.create(vertx, path);
            log.info("Property file authorization provider created: path={}", path);
            return propertyFileAuthz;
        } catch (Exception e) {
            log.error("Failed to create property file authorization provider from: {}", path, e);
            return null;
        }
    }

    public static synchronized void reset() {
        propertyFileAuthz = null;
    }

    @Override
    public Integer sortOrder() {
        return 120;
    }
}

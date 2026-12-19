// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.auth.abac;

import com.guicedee.client.utils.Discovery;

import com.guicedee.client.utils.ClassLoading;

import com.guicedee.client.Environment;
import com.guicedee.client.IGuiceContext;
import com.guicedee.vertx.auth.IGuicedAuthorizationProvider;
import com.guicedee.vertx.spi.VertXPreStartup;
import io.vertx.core.Vertx;
import io.vertx.ext.auth.abac.Policy;
import io.vertx.ext.auth.abac.PolicyBasedAuthorizationProvider;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.authorization.AuthorizationProvider;
import lombok.extern.log4j.Log4j2;

import java.util.ServiceLoader;
import java.util.Set;

/**
 * Auto-discovered ABAC authorization provider for Guiced.
 * <p>
 * Activated <strong>only</strong> when an {@link AbacOptions} annotation is found
 * on a class or {@code package-info.java}. Implements {@link IGuicedAuthorizationProvider}
 * so it is automatically registered into the authorization provider set.
 * <p>
 * Policies are loaded from three sources (all additive):
 * <ol>
 *   <li>Inline JSON strings from {@link AbacOptions#policies()}</li>
 *   <li>JSON files from {@link AbacOptions#policyFiles()}</li>
 *   <li>SPI implementations of {@link IAbacPolicyProvider}</li>
 * </ol>
 *
 * <h2>Environment variable overrides</h2>
 * <ul>
 *   <li>{@code VERTX_AUTH_ABAC_POLICY_FILES} — comma-separated list of policy file paths (overrides annotation)</li>
 * </ul>
 */
@Log4j2
public class AbacAuthorizationProvider implements IGuicedAuthorizationProvider {
    private static PolicyBasedAuthorizationProvider policyProvider;

    public static synchronized PolicyBasedAuthorizationProvider getPolicyProvider() {
        return policyProvider;
    }

    private static AbacOptions abacOptions;

    public static synchronized AbacOptions getAbacOptions() {
        return abacOptions;
    }

    @Override
    public AuthorizationProvider getAuthorizationProvider() {
        return initializeProvider();
    }

    private static synchronized AuthorizationProvider initializeProvider() {
        abacOptions = Discovery.singleAnnotation(AbacOptions.class).orElse(null);

        if (abacOptions == null) {
            log.debug("No @AbacOptions annotation found — ABAC provider not activated");
            return null;
        }

        Vertx vertx = VertXPreStartup.getVertx();

        try {
            var provider = PolicyBasedAuthorizationProvider.create();
            int count = loadInlinePolicies(provider, abacOptions.policies())
                    + loadPolicyFiles(provider, vertx, abacOptions)
                    + loadSpiPolicies(provider);

            if (count == 0) {
                log.warn("ABAC: No policies loaded — provider will grant no authorizations");
            } else {
                log.info("ABAC authorization provider created with {} policy/policies", count);
            }

            policyProvider = provider;
            return provider;
        } catch (Exception e) {
            log.error("Failed to create ABAC authorization provider", e);
            return null;
        }
    }

    private static int loadInlinePolicies(PolicyBasedAuthorizationProvider provider, String[] inlinePolicies) {
        int count = 0;
        String override = Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_ABAC_POLICIES");
        if (override != null) {
            if (override.isBlank()) return 0;
            for (Object entry : new io.vertx.core.json.JsonArray(override)) {
                if (!(entry instanceof JsonObject json)) throw new IllegalArgumentException("Expected ABAC policy objects");
                provider.addPolicy(new Policy(json));
                count++;
            }
            return count;
        }
        for (String policyJson : inlinePolicies) {
            String resolved = resolveEnvPlaceholders(policyJson);
            if (!resolved.isBlank()) {
                var policy = new Policy(new JsonObject(resolved));
                provider.addPolicy(policy);
                count++;
                log.debug("ABAC: Loaded inline policy {}", policy.getName());
            }
        }
        return count;
    }

    private static int loadPolicyFiles(PolicyBasedAuthorizationProvider provider, Vertx vertx, AbacOptions options) {
        String files = Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_ABAC_POLICY_FILES", ",", options.policyFiles());
        int count = 0;
        for (String item : files.split(",")) {
            String path = item.trim();
            if (!path.isBlank()) {
                count += loadPolicyFile(provider, vertx, path);
            }
        }
        return count;
    }

    private static int loadPolicyFile(PolicyBasedAuthorizationProvider provider, Vertx vertx, String path) {
        int count = 0;
        try {
            String content = vertx.fileSystem().readFileBlocking(path).toString().trim();
            JsonArray policies = content.startsWith("[") ? new JsonArray(content) : new JsonArray().add(new JsonObject(content));
            for (int i = 0; i < policies.size(); i++) {
                var policy = new Policy(policies.getJsonObject(i));
                provider.addPolicy(policy);
                count++;
                log.debug("ABAC: Loaded policy from {}: {}", path, policy.getName());
            }
        } catch (Exception failure) {
            log.error("ABAC: Failed to load policy file {}", path, failure);
        }
        return count;
    }

    private static int loadSpiPolicies(PolicyBasedAuthorizationProvider provider) {
        Set<IAbacPolicyProvider> spiProviders = IGuiceContext.instance()
                .getLoader(IAbacPolicyProvider.class, true, ServiceLoader.load(IAbacPolicyProvider.class));
        int count = 0;
        for (IAbacPolicyProvider spiProvider : spiProviders) {
            var policies = spiProvider.getPolicies();
            if (policies != null) {
                for (Policy policy : policies) {
                    provider.addPolicy(policy);
                    count++;
                    log.debug("ABAC: Loaded policy from {}: {}", spiProvider.getClass().getName(), policy.getName());
                }
            }
        }
        return count;
    }

    // ── Env / placeholder helpers ───────────────────────

    static String env(String property, String defaultValue) {
        return Environment.getSystemPropertyOrEnvironment("VERTX_AUTH_ABAC_" + property, defaultValue);
    }

    private static String resolveEnvPlaceholders(String value) {
        return com.guicedee.client.Environment.resolveAnnotationValue(value);
    }

    /**
     * Resets all state — for testing purposes.
     */
    public static synchronized void reset() {
        if (policyProvider != null) {
            policyProvider.clear();
        }
        policyProvider = null;
        abacOptions = null;
    }

    @Override
    public Integer sortOrder() {
        return 80;
    }
}

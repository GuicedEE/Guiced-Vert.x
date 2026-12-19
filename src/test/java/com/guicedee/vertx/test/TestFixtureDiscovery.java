// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.test;

import com.guicedee.client.services.IGuiceDiscovery;
import com.guicedee.client.utils.Discovery;

import java.util.List;

/** Registers opt-in fixtures located outside TestGuiceContext's scan root. */
public class TestFixtureDiscovery implements IGuiceDiscovery<TestFixtureDiscovery> {
    private static List<Class<?>> fixtures = List.of();

    static void use(Class<?>... types) {
        fixtures = List.of(types);
        Discovery.clearRegistration();
    }

    @Override
    public List<Class<?>> classes() {
        return fixtures;
    }
}

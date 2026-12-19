// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.implementations;

import com.guicedee.client.services.IGuiceConfig;
import com.guicedee.client.services.lifecycle.IGuiceConfigurator;

public class VertxClassScanConfig implements IGuiceConfigurator<VertxClassScanConfig> {
    @Override
    public IGuiceConfig<?> configure(IGuiceConfig<?> config) {
        config.setIgnoreClassVisibility(true)
                .setIgnoreMethodVisibility(true)
                .setIgnoreFieldVisibility(true)
                .setAnnotationScanning(true)
                .setClasspathScanning(true);
        return config;
    }
}

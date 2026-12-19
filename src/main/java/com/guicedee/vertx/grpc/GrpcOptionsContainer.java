// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.grpc;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Container annotation for repeatable {@link GrpcOptions} annotations.
 */
@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.TYPE, ElementType.PACKAGE})
public @interface GrpcOptionsContainer {
    GrpcOptions[] value();
}

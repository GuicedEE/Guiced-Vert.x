// SPDX-License-Identifier: Apache-2.0
package com.guicedee.vertx.spi;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

@Retention(RetentionPolicy.RUNTIME)
@Target({ElementType.PACKAGE, ElementType.TYPE})
public @interface FileSystemOptions {
    /**
     * Enables or disables class path resolution.
     * If enabled, Vert.x attempts to resolve files from the classpath when not found on the filesystem.
     *
     * @return {@code true} if class path resolution is enabled, {@code false} otherwise
     */
    boolean classPathResolvingEnabled() default true;

    /**
     * Enables or disables file caching for class path resolution.
     * If enabled, Vert.x stores resolved classpath resources on the filesystem for faster access.
     *
     * @return {@code true} if file caching is enabled, {@code false} otherwise
     */
    boolean fileCachingEnabled() default true;

    /**
     * The directory used for file caching during class path resolution.
     * Empty inherits the upstream cache directory, including Vert.x JVM property overrides.
     *
     * @return the path to the file caching directory (default: system specific)
     */
    String fileCacheDir() default "";

    /** Use the cache directory exactly, without a generated suffix. */
    boolean fileCacheDirAsExactPath() default false;
}

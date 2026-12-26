/*
 * Copyright (c) 2025-2026 Auto1 Group
 * Maintainers: Auto1 DevOps Team
 * Lead Maintainer: Ayd Asraf
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License v3.0.
 *
 * Originally based on Artipie (https://github.com/artipie/artipie), MIT License.
 */
package com.auto1.pantera.http.cache;

import java.util.function.Supplier;

/**
 * Process-wide holder of the supplier of the global file-proxy metadata
 * settings, installed by {@code VertxMain} (same pattern as
 * {@code ClientBaseUrlSettingsRegistry}): {@code files-adapter} cannot reach
 * the database-backed loader of {@code pantera-main}, and reads the active
 * value on every request, so a change applies without a restart.
 *
 * @since 2.2.21
 */
public final class FileProxyMetadataSettingsRegistry {

    /**
     * Installed supplier, or {@code null} when none is.
     */
    private static volatile Supplier<MetadataFreshness> installed;

    private FileProxyMetadataSettingsRegistry() {
    }

    /**
     * Install the supplier; a later call replaces an earlier one.
     *
     * @param supplier Supplier of the current global settings
     */
    public static void install(final Supplier<MetadataFreshness> supplier) {
        FileProxyMetadataSettingsRegistry.installed = supplier;
    }

    /**
     * Clear the supplier (tests, shutdown).
     */
    public static void uninstall() {
        FileProxyMetadataSettingsRegistry.installed = null;
    }

    /**
     * The global settings in force: the installed supplier's, or the
     * defaults when none is installed.
     *
     * @return Settings, never {@code null}
     */
    public static MetadataFreshness active() {
        final Supplier<MetadataFreshness> current = FileProxyMetadataSettingsRegistry.installed;
        return current == null ? MetadataFreshness.defaults() : current.get();
    }
}

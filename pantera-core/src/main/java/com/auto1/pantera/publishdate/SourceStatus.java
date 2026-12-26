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
package com.auto1.pantera.publishdate;

/**
 * What the HTTP status of a date source's answer means. Only a definitive
 * "not found" ({@code 404}, {@code 410}) says the source has no date for the
 * version. Any other answer that is not a success (a {@code 429}, another
 * {@code 4xx}, a {@code 5xx}, a redirect that was not followed) is a failed
 * lookup: cooldown cannot check the version, and a chain of sources does not
 * ask the next one. Every source of a release date over HTTP (the
 * {@link PublishDateSource}s, the file-proxy's {@code HEAD}) follows it.
 *
 * @since 2.2.21
 */
public final class SourceStatus {

    /**
     * Not instantiated.
     */
    private SourceStatus() {
    }

    /**
     * Whether the source said the version is not there.
     *
     * @param status HTTP status
     * @return True for {@code 404} and {@code 410}
     */
    public static boolean notFound(final int status) {
        return status == 404 || status == 410;
    }

    /**
     * Whether the lookup failed: neither a success nor "not found".
     *
     * @param status HTTP status
     * @return True when the answer says nothing about the version
     */
    public static boolean failed(final int status) {
        return !SourceStatus.notFound(status) && (status < 200 || status >= 300);
    }
}

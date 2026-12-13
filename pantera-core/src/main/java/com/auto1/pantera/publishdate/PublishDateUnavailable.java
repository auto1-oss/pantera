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
 * The publish date of a version could not be looked up: its source failed or
 * timed out, or the table of publish dates could not be read. Not "no date":
 * a source that answered without a date answers {@code Optional.empty()}.
 * Cooldown cannot check a version whose date lookup failed.
 *
 * @since 2.2.21
 */
public final class PublishDateUnavailable extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Ctor.
     *
     * @param what What could not be looked up
     * @param cause Failure
     */
    public PublishDateUnavailable(final String what, final Throwable cause) {
        super(what, cause);
    }
}

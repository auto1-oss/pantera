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
 * <p>Only a table that could not be read is a failure of the database
 * ({@link #database()}), which counts against the cooldown circuit breaker.
 * A source that failed, whether just now or remembered from a recent fetch,
 * is not: the database works, only that version cannot be checked.</p>
 *
 * @since 2.2.21
 */
public final class PublishDateUnavailable extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /**
     * Whether the table of publish dates could not be read.
     */
    private final boolean table;

    /**
     * A date source failed or timed out.
     *
     * @param what What could not be looked up
     * @param cause Failure
     */
    public PublishDateUnavailable(final String what, final Throwable cause) {
        this(what, cause, false);
    }

    /**
     * Ctor.
     *
     * @param what What could not be looked up
     * @param cause Failure
     * @param table Whether the table of publish dates could not be read
     */
    private PublishDateUnavailable(final String what, final Throwable cause, final boolean table) {
        super(what, cause);
        this.table = table;
    }

    /**
     * The table of publish dates could not be read: a database failure.
     *
     * @param what What could not be looked up
     * @param cause Failure
     * @return Failure
     */
    public static PublishDateUnavailable ofDatabase(final String what, final Throwable cause) {
        return new PublishDateUnavailable(what, cause, true);
    }

    /**
     * Whether the database failed (the table of publish dates could not be
     * read), not a date source.
     *
     * @return True for a database failure
     */
    public boolean database() {
        return this.table;
    }
}

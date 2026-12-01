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
package com.auto1.pantera.auth.signin;

import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;

/**
 * Where the lines of the sign-in failures report are kept.
 *
 * @since 2.2.15
 */
public interface SignInFailureStore {

    /**
     * Add events to their lines: a line that exists gets the counts added
     * and the texts of the later event, a new one is created.
     *
     * @param events Events, at most one per line
     */
    void save(Collection<SignInFailure> events);

    /**
     * Lines of one kind in the order the query asks for. Lines with the
     * same value in that column come most recent first, then by user,
     * client address and key, so a page never repeats or skips a line.
     *
     * @param query What to list
     * @return The page and the number of lines that match
     */
    Page list(Query query);

    /**
     * Remove the lines whose last event is older than a time.
     *
     * @param before Lines last seen before this are removed
     * @return Number of lines removed
     */
    int purge(Instant before);

    /**
     * Column a list is sorted by.
     *
     * @since 2.2.19
     */
    enum Sort {
        /**
         * Time of the last event.
         */
        LAST_SEEN("last_seen", Comparator.comparing(SignInFailure::lastSeen)),

        /**
         * Time of the first event.
         */
        FIRST_SEEN("first_seen", Comparator.comparing(SignInFailure::firstSeen)),

        /**
         * Events counted on the line: rejected keys, failed logins,
         * unconfirmed second factors.
         */
        COUNT("hits", Comparator.comparingLong(SignInFailure::hits)),

        /**
         * Events refused without a check.
         */
        REFUSED("refused", Comparator.comparingLong(SignInFailure::refused)),

        /**
         * User name.
         */
        USER("username COLLATE \"C\"", Comparator.comparing(SignInFailure::username)),

        /**
         * Client address.
         */
        CLIENT_IP("client_ip COLLATE \"C\"", Comparator.comparing(SignInFailure::clientIp));

        /**
         * Lines with equal values: the most recent first, then by user,
         * client address and key.
         */
        private static final Comparator<SignInFailure> TIES =
            Comparator.comparing(SignInFailure::lastSeen).reversed()
                .thenComparing(SignInFailure::line);

        /**
         * Expression of the column in SQL; text is compared by its bytes,
         * as in memory.
         */
        private final String column;

        /**
         * The same order in memory.
         */
        private final Comparator<SignInFailure> order;

        Sort(final String column, final Comparator<SignInFailure> order) {
            this.column = column;
            this.order = order;
        }

        /**
         * Column of the table, safe to put into SQL: a constant of this
         * type, never a text of the request.
         *
         * @return Expression to sort by
         */
        public String column() {
            return this.column;
        }

        /**
         * Order of lines in memory, ties included.
         *
         * @param descending Whether the largest value comes first
         * @return Comparator
         */
        public Comparator<SignInFailure> order(final boolean descending) {
            final Comparator<SignInFailure> first;
            if (descending) {
                first = this.order.reversed();
            } else {
                first = this.order;
            }
            return first.thenComparing(Sort.TIES);
        }
    }

    /**
     * What to list.
     *
     * @param kind Kind of the lines
     * @param user User name to look for, empty for all
     * @param exact Whether the user name must be equal (true) or may be a
     *  part of the name (false)
     * @param clientIp Part of the client address to look for, empty for all
     * @param verified Whether the line's user is proven (an API key this
     *  installation issued); null for lines of both
     * @param reason Reason of the line's last event, empty for all
     * @param sort Column the lines are sorted by
     * @param descending Whether the largest value comes first
     * @param limit Most lines to return
     * @param offset Lines to skip
     * @since 2.2.15
     */
    record Query(
        String kind, String user, boolean exact, String clientIp, Boolean verified,
        String reason, Sort sort, boolean descending, int limit, int offset
    ) {

        /**
         * Lines of every reason, the most recent first.
         *
         * @param kind Kind of the lines
         * @param user User name to look for, empty for all
         * @param exact Whether the user name must be equal
         * @param clientIp Part of the client address to look for, empty for all
         * @param limit Most lines to return
         * @param offset Lines to skip
         */
        public Query(
            final String kind, final String user, final boolean exact, final String clientIp,
            final int limit, final int offset
        ) {
            this(kind, user, exact, clientIp, null, "", Sort.LAST_SEEN, true, limit, offset);
        }

        /**
         * Whether a line matches.
         *
         * @param line The line
         * @return True when it does
         */
        boolean matches(final SignInFailure line) {
            final String name = this.user.strip().toLowerCase(java.util.Locale.ROOT);
            final boolean named;
            if (name.isEmpty()) {
                named = true;
            } else if (this.exact) {
                named = line.username().equals(name);
            } else {
                named = line.username().contains(name);
            }
            return line.kind().equals(this.kind) && named
                && line.clientIp().contains(this.clientIp.strip())
                && (this.verified == null || line.verified() == this.verified)
                && (this.reason.isEmpty() || line.reason().equals(this.reason));
        }
    }

    /**
     * A page of lines.
     *
     * @param items The lines
     * @param total Number of lines that match the query
     * @since 2.2.15
     */
    record Page(List<SignInFailure> items, int total) {
    }
}

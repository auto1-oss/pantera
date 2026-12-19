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
package com.auto1.pantera.api.v1;

import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.auth.MustChangePassword;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.trace.TraceContextExecutor;
import io.vertx.core.http.HttpMethod;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ForkJoinPool;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The first-login password change on the management API. While the signed-in
 * user must change the password ({@link MustChangePassword}), the
 * {@code /api/v1/*} filter refuses every request with {@code 403
 * PASSWORD_CHANGE_REQUIRED}, except the three the change needs:
 * {@code GET /api/v1/auth/me} (the UI learns that the password must be
 * changed), {@code POST /api/v1/auth/refresh} (the session lasts while the
 * user picks a password) and {@code POST /api/v1/users/<own name>/password}.
 * The rule holds for every token the filter accepts: sessions and API tokens.
 * The routes the filter does not check ({@link PublicApiRoutes}) are not
 * asked here.
 *
 * @since 2.2.21
 */
public final class PasswordChangeGate {

    /**
     * {@code event.reason} of a refusal.
     */
    static final String REASON = "password_change_required";

    /**
     * Logger of the records.
     */
    private static final String LOGGER = "com.auto1.pantera.api.v1";

    /**
     * The own user's route of {@code GET /api/v1/auth/me}.
     */
    private static final String ME = "/api/v1/auth/me";

    /**
     * {@code POST /api/v1/auth/refresh}.
     */
    private static final String REFRESH = "/api/v1/auth/refresh";

    /**
     * {@code POST /api/v1/users/:name/password}; {@code :name} is one path
     * segment, as the router matches it.
     */
    private static final Pattern PASSWORD = Pattern.compile("/api/v1/users/([^/]+)/password");

    /**
     * Flag of the users.
     */
    private final MustChangePassword flags;

    /**
     * Ctor.
     * @param flags Flag of the users; {@link MustChangePassword#NONE} without
     *  a database
     */
    public PasswordChangeGate(final MustChangePassword flags) {
        this.flags = Objects.requireNonNull(flags, "flags");
    }

    /**
     * Reads the flag of the user, off the event loop: on the shared pool, as
     * the token check that resolved the user runs. The answer goes to
     * {@link #refuses(HttpMethod, String, String, AuditContext, PasswordChangeGate.Lookup)}.
     * No request is looked up on an event loop thread.
     *
     * @param method HTTP method
     * @param path Path as the router matches it
     * @param user Signed-in user: the subject of the token
     * @return What the lookup found; never fails for a flag that cannot be
     *  read, which is part of the answer
     */
    public CompletionStage<Lookup> lookupAsync(final HttpMethod method, final String path,
        final String user) {
        return CompletableFuture.supplyAsync(
            TraceContextExecutor.wrapSupplier(() -> this.lookup(method, path, user)),
            ForkJoinPool.commonPool()
        );
    }

    /**
     * Whether the filter refuses the request because its user must change the
     * password first. A refusal is logged here; the caller answers it.
     * The flag is read on the calling thread: for a caller that is not on an
     * event loop; the filter reads it with {@link #lookupAsync}.
     *
     * @param method HTTP method
     * @param path Path as the router matches it:
     *  {@code RoutingContext#normalizedPath()}, with dot segments resolved,
     *  repeated slashes merged and unreserved characters decoded
     * @param user Signed-in user: the subject of the token
     * @param audit Trace id and client address of the request
     * @return True when the request is refused
     */
    public boolean refuses(final HttpMethod method, final String path, final String user,
        final AuditContext audit) {
        return this.refuses(method, path, user, audit, this.lookup(method, path, user));
    }

    /**
     * Whether the filter refuses the request because its user must change the
     * password first, by the flag {@link #lookupAsync} read. A refusal is
     * logged here; the caller answers it.
     *
     * <p>When the flag cannot be read (the database fails), the request is
     * let through, with a {@code WARN} ({@code event.action:
     * password_change_check}) that names the user. Refusing would lock every
     * user out of the API while the database is down, the flag being set for
     * the bootstrap administrator only, and that user needs the database to
     * sign in. A flag the cache holds stays in force: it keeps a user it read
     * as flagged while it cannot read the flag again, until the entry is
     * dropped (10 minutes without a request, restart, eviction).</p>
     *
     * @param method HTTP method
     * @param path Path as the router matches it
     * @param user Signed-in user: the subject of the token
     * @param audit Trace id and client address of the request
     * @param lookup What the lookup of this request found
     * @return True when the request is refused
     * @checkstyle ParameterNumberCheck (6 lines)
     */
    public boolean refuses(final HttpMethod method, final String path, final String user,
        final AuditContext audit, final Lookup lookup) {
        if (lookup.failure() != null) {
            EcsLogger.warn(PasswordChangeGate.LOGGER)
                .message(
                    "Could not read whether the user must change the password;"
                        + " the request is let through"
                )
                .eventCategory("authentication")
                .eventAction("password_change_check")
                .eventOutcome("failure")
                .userContext(user)
                .traceContext(audit.traceId(), audit.clientIp())
                .field("http.request.method", method.name())
                .field("url.path", path)
                .error(lookup.failure())
                .field("log.source", "application")
                .log();
        }
        final boolean flagged = lookup.flagged();
        if (flagged) {
            EcsLogger.info(PasswordChangeGate.LOGGER)
                .message("API request refused: the user must change the password first")
                .eventCategory("authentication")
                .eventAction("api_request")
                .eventOutcome("failure")
                .field("event.reason", PasswordChangeGate.REASON)
                .userContext(user)
                .traceContext(audit.traceId(), audit.clientIp())
                .field("http.request.method", method.name())
                .field("url.path", path)
                .field("http.response.status_code", 403)
                .field("log.source", "application")
                .log();
        }
        return flagged;
    }

    /**
     * Reads the flag on the calling thread, unless the request is one the
     * change needs.
     * @param method HTTP method
     * @param path Normalized path
     * @param user Signed-in user
     * @return What was found
     */
    private Lookup lookup(final HttpMethod method, final String path, final String user) {
        Lookup res = Lookup.NONE;
        if (!PasswordChangeGate.needed(method, path, user)) {
            try {
                res = new Lookup(this.flags.flagged(user), null);
            } catch (final RuntimeException ex) {
                res = new Lookup(false, ex);
            }
        }
        return res;
    }

    /**
     * Whether the request is one the password change needs.
     * @param method HTTP method
     * @param path Normalized path
     * @param user Signed-in user
     * @return True for the three routes, the third for the user's own name
     */
    private static boolean needed(final HttpMethod method, final String path, final String user) {
        final String route = PasswordChangeGate.route(path);
        final boolean res;
        if (HttpMethod.GET.equals(method)) {
            res = PasswordChangeGate.ME.equals(route);
        } else if (HttpMethod.POST.equals(method)) {
            res = PasswordChangeGate.REFRESH.equals(route)
                || PasswordChangeGate.ownPassword(route, user);
        } else {
            res = false;
        }
        return res;
    }

    /**
     * Whether the route is the password change of the user.
     * @param route Route
     * @param user Signed-in user
     * @return True for {@code /api/v1/users/<user>/password}
     */
    private static boolean ownPassword(final String route, final String user) {
        final Matcher matcher = PasswordChangeGate.PASSWORD.matcher(route);
        boolean own = false;
        if (matcher.matches() && user != null) {
            try {
                // Decoded as the router decodes the path parameter the
                // handler compares with the user: '+' stays '+'.
                own = user.equals(
                    URLDecoder.decode(
                        matcher.group(1).replace("+", "%2B"), StandardCharsets.UTF_8
                    )
                );
            } catch (final IllegalArgumentException ex) {
                // A broken escape names nobody.
                own = false;
            }
        }
        return own;
    }

    /**
     * The path as a route: without the trailing slashes the router ignores.
     * @param path Normalized path, nullable
     * @return Route, never null
     */
    private static String route(final String path) {
        String route = path == null ? "" : path;
        while (route.length() > 1 && route.endsWith("/")) {
            route = route.substring(0, route.length() - 1);
        }
        return route;
    }

    /**
     * What the lookup of one request found.
     *
     * @param flagged Whether the user must change the password; false when
     *  the flag was not read
     * @param failure Why the flag could not be read, or null
     * @since 2.2.21
     */
    public record Lookup(boolean flagged, RuntimeException failure) {

        /**
         * Nothing was looked up: the request is one the change needs, or
         * the token was refused before.
         */
        public static final Lookup NONE = new Lookup(false, null);
    }
}

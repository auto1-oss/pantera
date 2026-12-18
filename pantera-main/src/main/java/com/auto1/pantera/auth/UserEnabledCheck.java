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
package com.auto1.pantera.auth;

import com.auto1.pantera.http.auth.LoginSource;
import com.auto1.pantera.http.log.EcsMdc;
import org.slf4j.MDC;

/**
 * Per-request gate that answers whether a user is still enabled.
 *
 * <p>Used by {@link UnifiedJwtAuthHandler} to reject requests whose
 * token is technically valid (signature, expiry, JTI, not blocklisted)
 * but whose subject has been disabled in Pantera since the token was
 * issued. Without this check, a user disabled via the admin UI would
 * keep full access until their access token expires, which for a
 * long-lived refresh or API token could be days or forever.</p>
 *
 * <p>Implementations are expected to cache aggressively; this method
 * is called on every authenticated request.</p>
 *
 * @since 2.1.0
 */
@FunctionalInterface
public interface UserEnabledCheck {

    /**
     * A no-op implementation that always returns {@code true}. Used
     * when no check is configured (e.g. in tests or legacy deployments
     * without a {@code CachedDbPolicy}).
     */
    UserEnabledCheck ALWAYS_ENABLED = username -> true;

    /**
     * @param username The username (JWT {@code sub} claim)
     * @return {@code true} if the user exists and is enabled, {@code false}
     *     otherwise. Implementations must fail closed on errors.
     */
    boolean isEnabled(String username);

    /**
     * Whether the user is locked after failed logins at every client
     * address. For a caller that knows no address: a lock of one address
     * does not count here.
     *
     * @param username The username (JWT {@code sub} claim)
     * @return {@code true} if the user is locked everywhere; the default
     *  knows no lock. Implementations answer from memory.
     */
    default boolean isLocked(final String username) {
        return false;
    }

    /**
     * Whether the user is locked after failed logins at a client address:
     * locked there, or at every address. A locked user can use no
     * credential where the lock holds: the token check refuses a token of
     * such a user with 403 and "Account locked", where a disabled user's
     * token is just invalid.
     *
     * @param username The username (JWT {@code sub} claim)
     * @param address Client address of the request, null or empty when
     *  unknown: such a request is locked by the lock of the requests without
     *  an address, and by the lock of every address
     * @return {@code true} if the user is locked there; the default asks
     *  {@link #isLocked(String)}. Implementations answer from memory: this
     *  is asked on every authenticated request.
     */
    default boolean isLocked(final String username, final String address) {
        return this.isLocked(username);
    }

    /**
     * The client address of the login or request being checked on this
     * thread, for a caller that was handed none: the address of the login
     * {@link LoginSource#current()} holds, else the {@code client.ip} of the
     * thread's logging context.
     *
     * @return Address as the request gave it, empty when neither knows one
     */
    static String requestAddress() {
        String res = LoginSource.current().clientIp();
        if (res.isEmpty()) {
            final String logged = MDC.get(EcsMdc.CLIENT_IP);
            if (logged != null) {
                res = logged;
            }
        }
        return res;
    }
}

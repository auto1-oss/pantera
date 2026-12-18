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

/**
 * Whether a user must change the password before using the management API:
 * the {@code users.must_change_password} flag. The bootstrap administrator is
 * created with it, and a change or reset of the password clears it.
 *
 * <p>The {@code /api/v1/*} filter asks this for the signed-in user; a test
 * gives a fake one.</p>
 *
 * @since 2.2.21
 */
@FunctionalInterface
public interface MustChangePassword {

    /**
     * No flag. A server without a database has none, and looks nothing up.
     */
    MustChangePassword NONE = user -> false;

    /**
     * Whether the user must change the password first.
     *
     * @param user User name: the subject of the token
     * @return True when the flag is set; false when it is not, and for a
     *  user without a row (the user of the {@code env} provider)
     * @throws IllegalStateException When the flag cannot be read
     */
    boolean flagged(String user);
}

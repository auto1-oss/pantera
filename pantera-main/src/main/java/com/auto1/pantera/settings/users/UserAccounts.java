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
package com.auto1.pantera.settings.users;

import java.util.Collection;
import java.util.Map;
import java.util.Optional;

/**
 * Which names are Pantera users. The sign-in failures report counts a
 * name as it was sent, in lower case, whether or not a user has it; an
 * administrator reading the report needs to know which is which.
 *
 * @since 2.2.19
 */
@FunctionalInterface
public interface UserAccounts {

    /**
     * An installation without a store of users: it cannot tell.
     */
    UserAccounts UNKNOWN = names -> Optional.empty();

    /**
     * Find the users among names. A name matches a user whatever the case
     * of either.
     *
     * @param names Names to look for
     * @return The users among them, by the name in lower case; a name
     *  that no user has is missing. Empty when the installation cannot
     *  tell.
     */
    Optional<Map<String, Account>> find(Collection<String> names);

    /**
     * A user.
     *
     * @param name Name as it is stored
     * @param enabled Whether the user is enabled
     * @since 2.2.19
     */
    record Account(String name, boolean enabled) {
    }
}

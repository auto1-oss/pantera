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
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.json.JsonObject;
import javax.json.JsonString;
import javax.json.JsonValue;

/**
 * Which names are users, read from the whole list of users: for an
 * installation that keeps its users in files, where the list is small.
 *
 * @since 2.2.19
 */
public final class ListedUserAccounts implements UserAccounts {

    /**
     * Users.
     */
    private final CrudUsers users;

    /**
     * Ctor.
     *
     * @param users Users
     */
    public ListedUserAccounts(final CrudUsers users) {
        this.users = users;
    }

    @Override
    public Optional<Map<String, Account>> find(final Collection<String> names) {
        final Set<String> wanted = new HashSet<>(names.size());
        for (final String name : names) {
            wanted.add(name.toLowerCase(Locale.ROOT));
        }
        final Map<String, Account> found = new HashMap<>();
        for (final JsonValue value : this.users.list()) {
            if (value.getValueType() == JsonValue.ValueType.OBJECT) {
                final JsonObject user = value.asJsonObject();
                final String name = user.getString("name", "");
                final String key = name.toLowerCase(Locale.ROOT);
                if (wanted.contains(key) && (!found.containsKey(key) || name.equals(key))) {
                    found.put(key, new Account(name, ListedUserAccounts.enabled(user)));
                }
            }
        }
        return Optional.of(found);
    }

    /**
     * Whether a listed user is enabled. A user file holds the flag as text,
     * the list of another store as a boolean; a user without it is enabled.
     *
     * @param user Listed user
     * @return True unless the user is disabled
     */
    private static boolean enabled(final JsonObject user) {
        final JsonValue flag = user.get("enabled");
        final boolean res;
        if (flag == null) {
            res = true;
        } else if (flag.getValueType() == JsonValue.ValueType.STRING) {
            res = !"false".equalsIgnoreCase(((JsonString) flag).getString().strip());
        } else {
            res = flag.getValueType() != JsonValue.ValueType.FALSE;
        }
        return res;
    }
}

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

import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.settings.users.UserAccounts;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Says of each name of a list whether it is a Pantera user: the lists of
 * the sign-in failures page show names as they were sent, and many of
 * them belong to nobody.
 *
 * <p>Each item gets {@code account_status}: {@code enabled} or
 * {@code disabled} for a user, {@code none} for a name no user has (an
 * empty name included), {@code unknown} when the installation cannot
 * tell; and {@code account_name}, the user's name as it is stored, null
 * for anything but a user.</p>
 *
 * @since 2.2.19
 */
final class AccountStatus {

    /**
     * Which names are users.
     */
    private final UserAccounts accounts;

    /**
     * Ctor.
     *
     * @param accounts Which names are users
     */
    AccountStatus(final UserAccounts accounts) {
        this.accounts = accounts;
    }

    /**
     * Describe the name of every item. Blocking: it may ask the database.
     *
     * @param items Items of a list
     * @param field Field of an item that holds the name
     * @return The same items
     */
    JsonArray describe(final JsonArray items, final String field) {
        final Set<String> names = new HashSet<>(items.size());
        for (int idx = 0; idx < items.size(); idx += 1) {
            final String name = AccountStatus.key(items.getJsonObject(idx).getString(field));
            if (!name.isEmpty()) {
                names.add(name);
            }
        }
        final Optional<Map<String, UserAccounts.Account>> found = this.find(names);
        for (int idx = 0; idx < items.size(); idx += 1) {
            final JsonObject item = items.getJsonObject(idx);
            final String name = AccountStatus.key(item.getString(field));
            final String status;
            String stored = null;
            if (name.isEmpty()) {
                status = "none";
            } else if (found.isEmpty()) {
                status = "unknown";
            } else if (found.get().containsKey(name)) {
                final UserAccounts.Account account = found.get().get(name);
                stored = account.name();
                if (account.enabled()) {
                    status = "enabled";
                } else {
                    status = "disabled";
                }
            } else {
                status = "none";
            }
            item.put("account_status", status).put("account_name", stored);
        }
        return items;
    }

    /**
     * The users among names; a lookup that fails leaves every name
     * unknown instead of failing the list.
     *
     * @param names Names in lower case
     * @return Users by name, empty when it cannot be told
     */
    private Optional<Map<String, UserAccounts.Account>> find(final Set<String> names) {
        Optional<Map<String, UserAccounts.Account>> found;
        if (names.isEmpty()) {
            found = Optional.of(Map.of());
        } else {
            try {
                found = this.accounts.find(names);
            } catch (final RuntimeException err) {
                EcsLogger.warn("com.auto1.pantera.api")
                    .message(
                        "Users of the sign-in failures lists could not be looked up;"
                            + " their names are shown without it"
                    )
                    .eventCategory("database")
                    .eventAction("sign_in_report_user_lookup")
                    .eventOutcome("failure")
                    .error(err)
                    .field("log.source", "application")
                    .log();
                found = Optional.empty();
            }
        }
        return found;
    }

    private static String key(final String name) {
        final String res;
        if (name == null) {
            res = "";
        } else {
            res = name.strip().toLowerCase(Locale.ROOT);
        }
        return res;
    }
}

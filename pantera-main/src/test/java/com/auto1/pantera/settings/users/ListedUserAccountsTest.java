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

import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.json.Json;
import javax.json.JsonArray;
import javax.json.JsonObject;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Which names are users, for an installation that keeps its users in
 * files.
 *
 * @since 2.2.19
 */
final class ListedUserAccountsTest {

    @Test
    void usersAreFoundWhateverTheCaseAndKeepTheirState() {
        final JsonArray users = Json.createArrayBuilder()
            .add(Json.createObjectBuilder().add("name", "Alice"))
            .add(Json.createObjectBuilder().add("name", "bob").add("enabled", "false"))
            .add(Json.createObjectBuilder().add("name", "carol").add("enabled", false))
            .add(Json.createObjectBuilder().add("name", "dave").add("enabled", "true"))
            .build();
        MatcherAssert.assertThat(
            new ListedUserAccounts(new ListedUserAccountsTest.Fixed(users))
                .find(List.of("alice", "BOB", "carol", "dave", "nobody")),
            new IsEqual<>(
                Optional.of(
                    Map.of(
                        "alice", new UserAccounts.Account("Alice", true),
                        "bob", new UserAccounts.Account("bob", false),
                        "carol", new UserAccounts.Account("carol", false),
                        "dave", new UserAccounts.Account("dave", true)
                    )
                )
            )
        );
    }

    /**
     * Users that are only listed.
     *
     * @since 2.2.19
     */
    private static final class Fixed implements CrudUsers {

        /**
         * The list.
         */
        private final JsonArray users;

        Fixed(final JsonArray users) {
            this.users = users;
        }

        @Override
        public JsonArray list() {
            return this.users;
        }

        @Override
        public Optional<JsonObject> get(final String uname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void addOrUpdate(final JsonObject info, final String uname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void disable(final String uname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void enable(final String uname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void remove(final String uname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void alterPassword(final String uname, final JsonObject info) {
            throw new UnsupportedOperationException();
        }
    }
}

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
package com.auto1.pantera.db.dao;

import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.settings.users.UserAccounts;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Which names are users, as the sign-in failures lists ask it.
 *
 * @since 2.2.19
 */
@Testcontainers
final class UserDaoAccountsIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    /**
     * Users.
     */
    private UserDao users;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(UserDaoAccountsIT.PG.getJdbcUrl());
        cfg.setUsername(UserDaoAccountsIT.PG.getUsername());
        cfg.setPassword(UserDaoAccountsIT.PG.getPassword());
        cfg.setMaximumPoolSize(2);
        UserDaoAccountsIT.source = new HikariDataSource(cfg);
        DbManager.migrate(UserDaoAccountsIT.source);
    }

    @AfterAll
    static void close() {
        UserDaoAccountsIT.source.close();
    }

    @BeforeEach
    void init() throws Exception {
        try (Connection conn = UserDaoAccountsIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM user_roles");
            stmt.execute("DELETE FROM users");
        }
        this.users = new UserDao(UserDaoAccountsIT.source);
        for (final String name : List.of("Alice@Example.com", "bob", "carol")) {
            this.users.addOrUpdate(
                Json.createObjectBuilder().add("pass", "secret123").add("type", "plain").build(),
                name
            );
        }
        this.users.disable("carol");
    }

    @Test
    void namesAreMatchedWhateverTheirCase() {
        MatcherAssert.assertThat(
            this.users.accounts(List.of("alice@example.com", "BOB", "nobody")),
            new IsEqual<>(
                Map.of(
                    "alice@example.com", new UserAccounts.Account("Alice@Example.com", true),
                    "bob", new UserAccounts.Account("bob", true)
                )
            )
        );
    }

    @Test
    void aDisabledUserIsFoundAsDisabled() {
        MatcherAssert.assertThat(
            this.users.accounts(List.of("carol")),
            new IsEqual<>(Map.of("carol", new UserAccounts.Account("carol", false)))
        );
    }

    @Test
    void anUpdateLeavesADisabledUserDisabled() {
        this.users.addOrUpdate(
            Json.createObjectBuilder()
                .add("pass", "Carol-Secret-12!").add("email", "carol@example.com").build(),
            "carol"
        );
        MatcherAssert.assertThat(
            this.users.accounts(List.of("carol")),
            new IsEqual<>(Map.of("carol", new UserAccounts.Account("carol", false)))
        );
    }

    @Test
    void noNamesFindNoUsers() {
        MatcherAssert.assertThat(this.users.accounts(List.of()), new IsEqual<>(Map.of()));
    }
}

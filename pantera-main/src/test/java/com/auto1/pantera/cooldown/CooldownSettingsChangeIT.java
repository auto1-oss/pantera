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
package com.auto1.pantera.cooldown;

import com.auto1.pantera.LogCapture;
import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.db.dao.SettingsDao;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * A node that learns the stored cooldown settings changed brings the blocks
 * in line for whoever saved them:
 * {@link CooldownSupport#alignAfterSettingsChange}.
 *
 * @since 2.2.18
 */
@Testcontainers
final class CooldownSettingsChangeIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(CooldownSettingsChangeIT.PG.getJdbcUrl());
        cfg.setUsername(CooldownSettingsChangeIT.PG.getUsername());
        cfg.setPassword(CooldownSettingsChangeIT.PG.getPassword());
        cfg.setMaximumPoolSize(2);
        CooldownSettingsChangeIT.source = new HikariDataSource(cfg);
        DbManager.migrate(CooldownSettingsChangeIT.source);
    }

    @AfterAll
    static void close() {
        if (CooldownSettingsChangeIT.source != null) {
            CooldownSettingsChangeIT.source.close();
        }
    }

    @BeforeEach
    void forget() throws SQLException {
        try (Connection conn = CooldownSettingsChangeIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("DELETE FROM settings WHERE key = 'cooldown'");
        }
    }

    @Test
    void blocksAreAlignedForWhoeverSavedTheSettings() {
        new SettingsDao(CooldownSettingsChangeIT.source).put(
            "cooldown", Json.createObjectBuilder().add("enabled", false).build(), "admin"
        );
        final Aligning service = new Aligning();
        CooldownSupport.alignAfterSettingsChange(service, CooldownSettingsChangeIT.source);
        MatcherAssert.assertThat(service.actors, new IsEqual<>(List.of("admin")));
    }

    @Test
    void blocksAreAlignedForTheSystemWhenNoSavedSettingsNameAnyone() {
        final Aligning service = new Aligning();
        CooldownSupport.alignAfterSettingsChange(service, CooldownSettingsChangeIT.source);
        MatcherAssert.assertThat(service.actors, new IsEqual<>(List.of("system")));
    }

    @Test
    void recordOfALoadCountsTheOverridesOfEveryLevel() {
        new SettingsDao(CooldownSettingsChangeIT.source).put(
            "cooldown",
            Json.createObjectBuilder()
                .add("enabled", true)
                .add("minimum_allowed_age", "7d")
                .add(
                    "repo_names",
                    Json.createObjectBuilder().add(
                        "docker_mirror",
                        Json.createObjectBuilder()
                            .add("enabled", false).add("minimum_allowed_age", "7d")
                    )
                )
                .build(),
            "admin"
        );
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.cooldown")) {
            CooldownSupport.loadDbCooldownSettings(
                new CooldownSettings(true, Duration.ofDays(1)), CooldownSettingsChangeIT.source
            );
            MatcherAssert.assertThat(
                String.valueOf(logs.action("cooldown_db_load").get(0).get("message")),
                new StringContains("repo-type overrides: 0, repository overrides: 1")
            );
        }
    }

    /**
     * Cooldown service that records the alignments asked of it.
     *
     * @since 2.2.18
     */
    private static final class Aligning implements CooldownService {

        /**
         * Who asked, in order.
         */
        private final List<String> actors = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<BlockAlignment> alignBlocks(final String actor) {
            this.actors.add(actor);
            return CompletableFuture.completedFuture(BlockAlignment.NONE);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}

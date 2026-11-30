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
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.auto1.pantera.http.log.EcsMdc;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.apache.logging.log4j.ThreadContext;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The records {@link JdbcCooldownService} writes for an admin's action name
 * that admin, also when the caller's thread last worked for another user:
 * the service runs on its own executor, which carries the caller's logging
 * context over.
 *
 * @since 2.2.18
 */
@Testcontainers
final class CooldownAdminRecordsIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Logger of the service.
     */
    private static final String LOGGER = "com.auto1.pantera.cooldown";

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    /**
     * Settings in force.
     */
    private CooldownSettings settings;

    /**
     * Executor of the service.
     */
    private ExecutorService executor;

    /**
     * Service under test.
     */
    private JdbcCooldownService service;

    @BeforeAll
    static void migrate() {
        final HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(CooldownAdminRecordsIT.PG.getJdbcUrl());
        cfg.setUsername(CooldownAdminRecordsIT.PG.getUsername());
        cfg.setPassword(CooldownAdminRecordsIT.PG.getPassword());
        cfg.setMaximumPoolSize(4);
        CooldownAdminRecordsIT.source = new HikariDataSource(cfg);
        DbManager.migrate(CooldownAdminRecordsIT.source);
    }

    @AfterAll
    static void close() {
        if (CooldownAdminRecordsIT.source != null) {
            CooldownAdminRecordsIT.source.close();
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        try (Connection conn = CooldownAdminRecordsIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE artifact_cooldowns, artifact_cooldowns_history");
        }
        final CooldownRepository repository =
            new CooldownRepository(CooldownAdminRecordsIT.source);
        final Instant released = Instant.now().minus(Duration.ofDays(1));
        repository.insertBlock(
            "docker-proxy", "docker_mirror", "node", "24-alpine", CooldownReason.FRESH_RELEASE,
            Instant.now(), released.plus(Duration.ofDays(7)), "system",
            Optional.empty(), Optional.of(released)
        );
        this.settings = new CooldownSettings(true, Duration.ofDays(7));
        this.executor = Executors.newSingleThreadExecutor();
        this.service = new JdbcCooldownService(this.settings, repository, this.executor);
        // The caller's thread last worked for another user.
        ThreadContext.put(EcsMdc.USER_NAME, "someone-else");
    }

    @AfterEach
    void tearDown() {
        ThreadContext.remove(EcsMdc.USER_NAME);
        this.executor.shutdownNow();
    }

    @Test
    void recordOfAManualUnblockNamesTheAdmin() {
        try (LogCapture logs = LogCapture.of(CooldownAdminRecordsIT.LOGGER)) {
            this.service.unblock("docker-proxy", "docker_mirror", "node", "24-alpine", "admin").join();
            MatcherAssert.assertThat(
                CooldownAdminRecordsIT.users(logs.action("block_released")),
                new IsEqual<>(List.of("admin"))
            );
        }
    }

    @Test
    void recordOfAnAlignmentNamesWhoChangedTheSettings() {
        this.settings.setRepoNameOverride("docker_mirror", false, Duration.ofDays(7));
        try (LogCapture logs = LogCapture.of(CooldownAdminRecordsIT.LOGGER)) {
            this.service.alignBlocks("admin").join();
            MatcherAssert.assertThat(
                CooldownAdminRecordsIT.users(logs.action("cooldown_blocks_align")),
                new IsEqual<>(List.of("admin"))
            );
        }
    }

    /**
     * The user each record carries.
     *
     * @param records Records
     * @return User names, in order
     */
    private static List<String> users(final List<Map<String, Object>> records) {
        return records.stream()
            .map(record -> String.valueOf(record.get(EcsMdc.USER_NAME)))
            .toList();
    }
}

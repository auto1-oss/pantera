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

import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * V158 names the cooldown records a file-proxy left before 2.2.21 by the
 * file, as 2.2.21 asks for them: the path with the file name as the version
 * instead of {@code latest}. A block still blocks and a manual unblock
 * still holds; records of other repository types are left alone. A manual
 * unblock is copied, not renamed, so it also holds on a 2.2.20 node, which
 * asks for {@code latest} (rolling upgrade, rollback). Running the migration
 * again changes nothing.
 *
 * @since 2.2.21
 */
@Testcontainers
final class FileProxyCooldownVersionIT {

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
        cfg.setJdbcUrl(FileProxyCooldownVersionIT.PG.getJdbcUrl());
        cfg.setUsername(FileProxyCooldownVersionIT.PG.getUsername());
        cfg.setPassword(FileProxyCooldownVersionIT.PG.getPassword());
        cfg.setMaximumPoolSize(4);
        FileProxyCooldownVersionIT.source = new HikariDataSource(cfg);
        DbManager.migrate(FileProxyCooldownVersionIT.source);
    }

    @AfterAll
    static void close() {
        if (FileProxyCooldownVersionIT.source != null) {
            FileProxyCooldownVersionIT.source.close();
        }
    }

    @Test
    void recordsOfAFileProxyAreNamedByTheFile() throws Exception {
        final long until = Instant.now().plus(Duration.ofDays(5)).toEpochMilli();
        try (Connection conn = FileProxyCooldownVersionIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE artifact_cooldowns, artifact_cooldowns_history");
            stmt.execute(
                String.join(
                    "\n",
                    "INSERT INTO artifact_cooldowns (repo_type, repo_name, artifact, version,",
                    " reason, status, blocked_by, blocked_at, blocked_until, unblocked_at,",
                    " unblocked_by) VALUES",
                    "('file-proxy', 'files', '/tools/blocked-1.0.tar.gz', 'latest',",
                    " 'FRESH_RELEASE', 'ACTIVE', 'system', 1, " + until + ", NULL, NULL),",
                    "('file-proxy', 'files', '/tools/released-1.0.tar.gz', 'latest',",
                    " 'FRESH_RELEASE', 'INACTIVE', 'system', 1, " + until + ", 2, 'admin'),",
                    "('npm-proxy', 'npm', 'lodash', 'latest',",
                    " 'FRESH_RELEASE', 'ACTIVE', 'system', 1, " + until + ", NULL, NULL)"
                )
            );
            stmt.execute(
                String.join(
                    "\n",
                    "INSERT INTO artifact_cooldowns_history (original_id, repo_type, repo_name,",
                    " artifact, version, reason, blocked_by, blocked_at, blocked_until,",
                    " archived_at, archive_reason, archived_by) VALUES",
                    "(1, 'file-proxy', 'files', '/tools/released-1.0.tar.gz', 'latest',",
                    " 'FRESH_RELEASE', 'system', 1, " + until + ", 2, 'MANUAL_UNBLOCK', 'admin')"
                )
            );
            stmt.execute(FileProxyCooldownVersionIT.migration());
        }
        final List<String> live = List.of(
            "files /tools/blocked-1.0.tar.gz blocked-1.0.tar.gz ACTIVE",
            "files /tools/released-1.0.tar.gz latest INACTIVE",
            "files /tools/released-1.0.tar.gz released-1.0.tar.gz INACTIVE",
            "npm lodash latest ACTIVE"
        );
        MatcherAssert.assertThat(
            "the block of the file-proxy is named by the file, its unblock is named both ways,"
                + " others are left alone",
            FileProxyCooldownVersionIT.rows(), new IsEqual<>(live)
        );
        MatcherAssert.assertThat(
            "the copy keeps who released the block, when, and until when",
            FileProxyCooldownVersionIT.released("released-1.0.tar.gz"),
            new IsEqual<>(FileProxyCooldownVersionIT.released("latest"))
        );
        try (Connection conn = FileProxyCooldownVersionIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute(FileProxyCooldownVersionIT.migration());
        }
        MatcherAssert.assertThat(
            "running the migration again changes nothing",
            FileProxyCooldownVersionIT.rows(), new IsEqual<>(live)
        );
        MatcherAssert.assertThat(
            "and so is its history",
            FileProxyCooldownVersionIT.names("artifact_cooldowns_history"),
            new IsEqual<>(List.of("files /tools/released-1.0.tar.gz released-1.0.tar.gz"))
        );
        final ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            final JdbcCooldownService service = new JdbcCooldownService(
                new CooldownSettings(true, Duration.ofDays(7)),
                new CooldownRepository(FileProxyCooldownVersionIT.source), executor
            );
            MatcherAssert.assertThat(
                "the block still blocks the file",
                service.evaluate(
                    FileProxyCooldownVersionIT.request("/tools/blocked-1.0.tar.gz"),
                    FileProxyCooldownVersionIT.fresh()
                ).join().blocked(),
                new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "and the manual unblock still holds",
                service.evaluate(
                    FileProxyCooldownVersionIT.request("/tools/released-1.0.tar.gz"),
                    FileProxyCooldownVersionIT.fresh()
                ).join().blocked(),
                new IsEqual<>(false)
            );
            MatcherAssert.assertThat(
                "also for a 2.2.20 node, which asks for latest",
                service.evaluate(
                    new CooldownRequest(
                        "file-proxy", "files", "/tools/released-1.0.tar.gz", "latest",
                        "anonymous", Instant.now()
                    ),
                    FileProxyCooldownVersionIT.fresh()
                ).join().blocked(),
                new IsEqual<>(false)
            );
        } finally {
            executor.shutdownNow();
        }
    }

    /**
     * The migration under test, run again over rows as 2.2.20 left them.
     *
     * @return Its SQL
     * @throws Exception When it cannot be read
     */
    private static String migration() throws Exception {
        return new String(
            FileProxyCooldownVersionIT.class.getResourceAsStream(
                "/db/migration/V158__file_proxy_cooldown_version.sql"
            ).readAllBytes(),
            StandardCharsets.UTF_8
        );
    }

    /**
     * Repository, artifact, version and status of the live cooldown rows.
     *
     * @return One line per row, sorted
     * @throws SQLException On a database error
     */
    private static List<String> rows() throws SQLException {
        final List<String> res = new ArrayList<>();
        try (Connection conn = FileProxyCooldownVersionIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT repo_name, artifact, version, status FROM artifact_cooldowns"
                    + " ORDER BY repo_name, artifact, version"
            );
            ResultSet rows = stmt.executeQuery()) {
            while (rows.next()) {
                res.add(
                    String.join(
                        " ", rows.getString(1), rows.getString(2), rows.getString(3),
                        rows.getString(4)
                    )
                );
            }
        }
        return res;
    }

    /**
     * What a row of the released file says about its release.
     *
     * @param version Version of the row
     * @return Reason, blocker, block start and end, release time and actor
     * @throws SQLException On a database error
     */
    private static String released(final String version) throws SQLException {
        try (Connection conn = FileProxyCooldownVersionIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT reason, blocked_by, blocked_at, blocked_until, unblocked_at,"
                    + " unblocked_by FROM artifact_cooldowns WHERE repo_name = 'files'"
                    + " AND artifact = '/tools/released-1.0.tar.gz' AND version = ?"
            )) {
            stmt.setString(1, version);
            try (ResultSet rows = stmt.executeQuery()) {
                rows.next();
                return String.join(
                    " ", rows.getString(1), rows.getString(2), rows.getString(3),
                    rows.getString(4), rows.getString(5), rows.getString(6)
                );
            }
        }
    }

    /**
     * Repository, artifact and version of the rows of a table.
     *
     * @param table Table
     * @return One line per row, sorted
     * @throws SQLException On a database error
     */
    private static List<String> names(final String table) throws SQLException {
        final List<String> res = new ArrayList<>();
        try (Connection conn = FileProxyCooldownVersionIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT repo_name, artifact, version FROM " + table
                    + " ORDER BY repo_name, artifact"
            );
            ResultSet rows = stmt.executeQuery()) {
            while (rows.next()) {
                res.add(
                    String.join(" ", rows.getString(1), rows.getString(2), rows.getString(3))
                );
            }
        }
        return res;
    }

    /**
     * The request 2.2.21 makes for a file of the file-proxy.
     *
     * @param path Path of the file
     * @return Request
     */
    private static CooldownRequest request(final String path) {
        return new CooldownRequest(
            "file-proxy", "files", path, path.substring(path.lastIndexOf('/') + 1),
            "anonymous", Instant.now()
        );
    }

    /**
     * Inspector dating every file an hour ago, inside the window.
     *
     * @return Inspector
     */
    private static CooldownInspector fresh() {
        return new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(
                    Optional.of(Instant.now().minus(Duration.ofHours(1)))
                );
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }
}

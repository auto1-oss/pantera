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

import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.PostgreSQLTestConfig;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
 * The stored cooldown blocks follow the settings in force:
 * {@link JdbcCooldownService#alignBlocks(String)} against a real PostgreSQL
 * with the project's migrations.
 *
 * @since 2.2.18
 */
@Testcontainers
final class CooldownBlockAlignmentIT {

    /**
     * Database.
     */
    @Container
    static final PostgreSQLContainer<?> PG = PostgreSQLTestConfig.createContainer();

    /**
     * Docker proxy type.
     */
    private static final String DOCKER = "docker-proxy";

    /**
     * Connection pool.
     */
    private static HikariDataSource source;

    /**
     * Release date of every blocked version: one day ago.
     */
    private Instant released;

    /**
     * Settings in force.
     */
    private CooldownSettings settings;

    /**
     * Block rows.
     */
    private CooldownRepository repository;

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
        cfg.setJdbcUrl(CooldownBlockAlignmentIT.PG.getJdbcUrl());
        cfg.setUsername(CooldownBlockAlignmentIT.PG.getUsername());
        cfg.setPassword(CooldownBlockAlignmentIT.PG.getPassword());
        cfg.setMaximumPoolSize(4);
        CooldownBlockAlignmentIT.source = new HikariDataSource(cfg);
        DbManager.migrate(CooldownBlockAlignmentIT.source);
    }

    @AfterAll
    static void close() {
        if (CooldownBlockAlignmentIT.source != null) {
            CooldownBlockAlignmentIT.source.close();
        }
    }

    @BeforeEach
    void setUp() throws SQLException {
        try (Connection conn = CooldownBlockAlignmentIT.source.getConnection();
            Statement stmt = conn.createStatement()) {
            stmt.execute("TRUNCATE TABLE artifact_cooldowns, artifact_cooldowns_history");
        }
        this.released = Instant.now().truncatedTo(ChronoUnit.MILLIS).minus(Duration.ofDays(1));
        this.settings = new CooldownSettings(true, Duration.ofDays(7));
        this.repository = new CooldownRepository(CooldownBlockAlignmentIT.source);
        this.executor = Executors.newSingleThreadExecutor();
        this.service = new JdbcCooldownService(this.settings, this.repository, this.executor);
    }

    @AfterEach
    void tearDown() {
        this.executor.shutdownNow();
    }

    @Test
    void releasesTheBlocksOfARepositoryWhoseCooldownIsSwitchedOff() {
        final DbBlockRecord off = this.block("docker_mirror", "node", "24-alpine");
        final DbBlockRecord stays = this.block("docker_hub", "library/node", "24-alpine");
        this.settings.setRepoNameOverride("docker_mirror", false, Duration.ofDays(7));
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "one block released", done, new IsEqual<>(new BlockAlignment(1, 0, 0))
        );
        MatcherAssert.assertThat(
            "the block of the repository is gone",
            this.stored(off).isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the history names the admin who saved",
            this.history(off),
            new IsEqual<>(List.of("MANUAL_UNBLOCK by admin"))
        );
        MatcherAssert.assertThat(
            "the block of the other repository stands",
            this.stored(stays).map(DbBlockRecord::status),
            new IsEqual<>(Optional.of(BlockStatus.ACTIVE))
        );
    }

    @Test
    void expiresABlockWhoseShorterWindowHasPassed() {
        final DbBlockRecord block = this.block("docker_mirror", "node", "24-alpine");
        this.settings.setRepoNameOverride("docker_mirror", true, Duration.ofHours(1));
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "one block expired", done, new IsEqual<>(new BlockAlignment(0, 1, 0))
        );
        MatcherAssert.assertThat(
            "the block is gone", this.stored(block).isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the history says it expired, by nobody's hand",
            this.history(block), new IsEqual<>(List.of("EXPIRED by system"))
        );
        MatcherAssert.assertThat(
            "the history carries the end under the new window",
            this.archivedUntil(block),
            new IsEqual<>(this.released.plus(Duration.ofHours(1)))
        );
    }

    @Test
    void recalculatesTheEndOfABlockWhenTheWindowChanges() {
        final DbBlockRecord shorter = this.block("docker_mirror", "node", "24-alpine");
        final DbBlockRecord longer = this.block("docker_hub", "library/node", "24-alpine");
        this.settings.setRepoNameOverride("docker_mirror", true, Duration.ofDays(3));
        this.settings.setRepoNameOverride("docker_hub", true, Duration.ofDays(14));
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "two blocks moved", done, new IsEqual<>(new BlockAlignment(0, 0, 2))
        );
        MatcherAssert.assertThat(
            "ends three days after the release",
            this.stored(shorter).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(this.released.plus(Duration.ofDays(3))))
        );
        MatcherAssert.assertThat(
            "ends fourteen days after the release",
            this.stored(longer).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(this.released.plus(Duration.ofDays(14))))
        );
        MatcherAssert.assertThat(
            "both still block",
            List.of(
                this.stored(shorter).orElseThrow().status(),
                this.stored(longer).orElseThrow().status()
            ),
            new IsEqual<>(List.of(BlockStatus.ACTIVE, BlockStatus.ACTIVE))
        );
    }

    @Test
    void followsTheGlobalWindow() {
        final DbBlockRecord block = this.block("docker_hub", "library/node", "24-alpine");
        this.settings.update(true, Duration.ofDays(30), Map.of());
        this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            this.stored(block).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(this.released.plus(Duration.ofDays(30))))
        );
    }

    @Test
    void keepsTheBlocksOfATypeThatStaysOnWhenTheGlobalSwitchIsOff() {
        final DbBlockRecord docker = this.block("docker_hub", "library/node", "24-alpine");
        final DbBlockRecord npm = this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "left-pad", "9.9.9", CooldownReason.FRESH_RELEASE,
            Instant.now(), this.released.plus(Duration.ofDays(7)), "system",
            Optional.empty(), Optional.of(this.released)
        );
        this.settings.update(
            false, Duration.ofDays(7),
            Map.of("npm-proxy", new CooldownSettings.RepoTypeConfig(true, Duration.ofDays(7)))
        );
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "only the docker block is released", done, new IsEqual<>(new BlockAlignment(1, 0, 0))
        );
        MatcherAssert.assertThat(
            "docker block gone", this.stored(docker).isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "npm block stands",
            this.stored(npm).map(DbBlockRecord::status),
            new IsEqual<>(Optional.of(BlockStatus.ACTIVE))
        );
    }

    @Test
    void keepsAManualUnblockForTheWholeOfALongerWindow() {
        final DbBlockRecord block = this.block("docker_mirror", "node", "24-alpine");
        this.service.unblock(
            CooldownBlockAlignmentIT.DOCKER, "docker_mirror", "node", "24-alpine", "admin"
        ).join();
        this.settings.setRepoNameOverride("docker_mirror", true, Duration.ofDays(14));
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "the released row moved", done, new IsEqual<>(new BlockAlignment(0, 0, 1))
        );
        MatcherAssert.assertThat(
            "still released",
            this.stored(block).map(DbBlockRecord::status),
            new IsEqual<>(Optional.of(BlockStatus.INACTIVE))
        );
        MatcherAssert.assertThat(
            "kept until fourteen days after the release",
            this.stored(block).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(this.released.plus(Duration.ofDays(14))))
        );
        MatcherAssert.assertThat(
            "archived once, at the unblock",
            this.history(block), new IsEqual<>(List.of("MANUAL_UNBLOCK by admin"))
        );
    }

    @Test
    void leavesABlockWithoutReleaseDateAsStored() {
        final Instant until = this.released.plus(Duration.ofDays(7));
        final DbBlockRecord block = this.repository.insertBlock(
            CooldownBlockAlignmentIT.DOCKER, "docker_hub", "library/node", "24-alpine",
            CooldownReason.FRESH_RELEASE, Instant.now(), until, "system",
            Optional.empty(), Optional.empty()
        );
        this.settings.update(true, Duration.ofDays(30), Map.of());
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat("nothing changed", done, new IsEqual<>(BlockAlignment.NONE));
        MatcherAssert.assertThat(
            "the stored end stands",
            this.stored(block).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(until))
        );
    }

    @Test
    void changesNothingUnderTheSettingsTheBlocksWereMadeWith() {
        final DbBlockRecord block = this.block("docker_hub", "library/node", "24-alpine");
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat("nothing changed", done, new IsEqual<>(BlockAlignment.NONE));
        MatcherAssert.assertThat(
            "the block stands as stored",
            this.stored(block).map(DbBlockRecord::blockedUntil),
            new IsEqual<>(Optional.of(block.blockedUntil()))
        );
        MatcherAssert.assertThat(
            "nothing archived", this.history(block), new IsEqual<>(List.of())
        );
    }

    @Test
    void decidesASnapshotVersionByTheSnapshotPolicy() {
        final DbBlockRecord snapshot =
            this.block("maven_snapshots", "com.example.app", "1.0-20261129.141430-1");
        final DbBlockRecord release = this.block("maven_snapshots", "com.example.app", "1.0");
        this.settings.setSnapshotPolicy(CooldownSettings.SnapshotPolicy.of(false, null));
        final BlockAlignment done = this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "only the snapshot is released", done, new IsEqual<>(new BlockAlignment(1, 0, 0))
        );
        MatcherAssert.assertThat(
            "snapshot block gone", this.stored(snapshot).isPresent(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "release block stands", this.stored(release).isPresent(), new IsEqual<>(true)
        );
    }

    @Test
    void alignsMoreBlocksThanOnePageHolds() {
        final List<DbBlockRecord> blocks = new ArrayList<>(5);
        for (int idx = 0; idx < 5; idx += 1) {
            blocks.add(this.block("docker_mirror", "node", "24." + idx));
        }
        this.settings.setRepoNameOverride("docker_mirror", false, Duration.ofDays(7));
        final BlockAlignment done = this.service.align("admin", 2);
        MatcherAssert.assertThat(
            "all five released", done, new IsEqual<>(new BlockAlignment(5, 0, 0))
        );
        MatcherAssert.assertThat(
            "none left",
            blocks.stream().filter(block -> this.stored(block).isPresent()).count(),
            new IsEqual<>(0L)
        );
    }

    @Test
    void forgetsTheCachedDecisionOfAVersionALongerWindowBlocks() {
        final Instant old = Instant.now().minus(Duration.ofDays(8));
        final CooldownRequest request = new CooldownRequest(
            CooldownBlockAlignmentIT.DOCKER, "docker_mirror", "node", "24-alpine", "ci",
            Instant.now()
        );
        final CooldownInspector inspector = new Dated(old);
        MatcherAssert.assertThat(
            "allowed under seven days",
            this.service.evaluate(request, inspector).join().blocked(),
            new IsEqual<>(false)
        );
        this.settings.setRepoNameOverride("docker_mirror", true, Duration.ofDays(14));
        this.service.alignBlocks("admin").join();
        MatcherAssert.assertThat(
            "blocked under fourteen days",
            this.service.evaluate(request, inspector).join().blocked(),
            new IsEqual<>(true)
        );
    }

    /**
     * Store an active block of a version released one day ago, made under
     * the seven-day window.
     *
     * @param repo Repository name
     * @param artifact Artifact name
     * @param version Version
     * @return The stored block
     */
    private DbBlockRecord block(final String repo, final String artifact, final String version) {
        return this.repository.insertBlock(
            CooldownBlockAlignmentIT.DOCKER, repo, artifact, version,
            CooldownReason.FRESH_RELEASE, Instant.now(),
            this.released.plus(Duration.ofDays(7)), "system",
            Optional.empty(), Optional.of(this.released)
        );
    }

    /**
     * The block as stored now.
     *
     * @param block Block
     * @return The row, empty when it is gone
     */
    private Optional<DbBlockRecord> stored(final DbBlockRecord block) {
        return this.repository.find(
            block.repoType(), block.repoName(), block.artifact(), block.version()
        );
    }

    /**
     * History rows of a block, oldest first.
     *
     * @param block Block
     * @return One "REASON by ACTOR" per row
     */
    private List<String> history(final DbBlockRecord block) {
        final List<String> rows = new ArrayList<>(1);
        try (Connection conn = CooldownBlockAlignmentIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT archive_reason, archived_by FROM artifact_cooldowns_history"
                    + " WHERE original_id = ? ORDER BY id"
            )) {
            stmt.setLong(1, block.id());
            try (ResultSet res = stmt.executeQuery()) {
                while (res.next()) {
                    rows.add(res.getString(1) + " by " + res.getString(2));
                }
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        return rows;
    }

    /**
     * End of a block as its history row carries it.
     *
     * @param block Block
     * @return The archived end
     */
    private Instant archivedUntil(final DbBlockRecord block) {
        try (Connection conn = CooldownBlockAlignmentIT.source.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT blocked_until FROM artifact_cooldowns_history WHERE original_id = ?"
            )) {
            stmt.setLong(1, block.id());
            try (ResultSet res = stmt.executeQuery()) {
                if (!res.next()) {
                    throw new IllegalStateException("No history row");
                }
                return Instant.ofEpochMilli(res.getLong(1));
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    /**
     * Inspector that dates every version the same.
     *
     * @since 2.2.18
     */
    private static final class Dated implements CooldownInspector {

        /**
         * Release date.
         */
        private final Instant date;

        /**
         * Ctor.
         *
         * @param date Release date of every version
         */
        Dated(final Instant date) {
            this.date = date;
        }

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.of(this.date));
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}

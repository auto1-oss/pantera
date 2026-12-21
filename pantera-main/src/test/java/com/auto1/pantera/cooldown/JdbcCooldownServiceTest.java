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

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMapping;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.FilteredMetadataCache;
import com.auto1.pantera.db.ArtifactDbFactory;
import com.auto1.pantera.db.DbManager;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.sql.DataSource;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.collection.IsEmptyCollection;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

@Testcontainers(disabledWithoutDocker = true)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
final class JdbcCooldownServiceTest {

    @Container
    @SuppressWarnings("unused")
    private static final PostgreSQLContainer<?> POSTGRES =
        new PostgreSQLContainer<>("postgres:15");

    private DataSource dataSource;

    private CooldownRepository repository;

    private JdbcCooldownService service;

    private ExecutorService executor;

    @BeforeEach
    void setUp() {
        this.dataSource = new ArtifactDbFactory(this.settings(), "cooldowns").initialize();
        // Run Flyway migrations so the V121 artifact_cooldowns_history table
        // exists — archiveAndDelete targets it from expire/release.
        DbManager.migrate(this.dataSource);
        this.repository = new CooldownRepository(this.dataSource);
        this.executor = Executors.newSingleThreadExecutor();
        this.service = new JdbcCooldownService(
            CooldownSettings.defaults(),
            this.repository,
            this.executor
        );
        this.truncate();
    }

    @AfterEach
    void tearDown() {
        this.truncate();
        this.executor.shutdownNow();
        // Close the per-test Hikari pool or the Testcontainers PG container
        // runs out of max_connections around the 20th test. initialize()
        // returns a HikariDataSource internally; cast and close.
        if (this.dataSource instanceof HikariDataSource hikari) {
            hikari.close();
        }
    }

    @Test
    void allowsWhenNewerVersionThanCache() {
        this.insertArtifact("maven-proxy", "central", "com.test.pkg", "1.0.0");
        final CooldownRequest request =
            new CooldownRequest("maven-proxy", "central", "com.test.pkg", "2.0.0", "alice", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult result = this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(result.blocked(), Matchers.is(false));
        MatcherAssert.assertThat(result.block().isEmpty(), Matchers.is(true));
    }

    @Test
    void blocksFreshReleaseWithinWindow() {
        final CooldownRequest request =
            new CooldownRequest("npm-proxy", "npm", "left-pad", "1.1.0", "bob", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(Instant.now().minus(Duration.ofHours(1))));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult result = this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(result.blocked(), Matchers.is(true));
        MatcherAssert.assertThat(result.block().get().reason(), Matchers.is(CooldownReason.FRESH_RELEASE));
        
        // Verify block exists in DB
        final List<CooldownBlock> blocks = this.service.activeBlocks(request.repoType(), request.repoName()).join();
        final List<CooldownBlock> leftPadBlocks = blocks.stream()
            .filter(b -> "left-pad".equals(b.artifact()))
            .collect(java.util.stream.Collectors.toList());
        MatcherAssert.assertThat("Block for left-pad should exist", leftPadBlocks, Matchers.hasSize(1));
    }

    @Test
    void allowsWhenReleaseDateIsUnknown() {
        final CooldownRequest request =
            new CooldownRequest("npm-proxy", "npm", "left-pad", "1.1.0", "bob", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult result = this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(result.blocked(), Matchers.is(false));
    }

    @Test
    void unblockWithoutABlockLeavesTheActiveBlocksGauge() {
        com.auto1.pantera.metrics.MicrometerMetrics.initialize(
            new io.micrometer.core.instrument.simple.SimpleMeterRegistry()
        );
        com.auto1.pantera.cooldown.metrics.CooldownMetrics.getInstance()
            .updateActiveBlocks("file-proxy", "gauge-files", 1);
        // A file-proxy unblock also releases the "latest" block a 2.2.20 node
        // may have written; where there is none, no block was released.
        this.service.unblock(
            "file-proxy", "gauge-files", "/tools/cli-1.0.tar.gz", "latest", "admin"
        ).join();
        MatcherAssert.assertThat(
            com.auto1.pantera.metrics.MicrometerMetrics.getInstance().getRegistry()
                .find("pantera.cooldown.active_blocks.repo")
                .tag("repo_name", "gauge-files").gauge().value(),
            new IsEqual<>(1.0)
        );
    }

    @Test
    void allowsAfterManualUnblock() {
        this.insertArtifact("maven-proxy", "central", "com.test.pkg", "1.0.0");
        final CooldownRequest request =
            new CooldownRequest("maven-proxy", "central", "com.test.pkg", "2.0.0", "alice", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        this.service.evaluate(request, inspector).join();
        this.service.unblock("maven-proxy", "central", "com.test.pkg", "2.0.0", "alice").join();
        final CooldownResult result = this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(result.blocked(), Matchers.is(false));
    }

    @Test
    void unblockAllReleasesForUser() {
        final CooldownRequest request =
            new CooldownRequest("npm-proxy", "npm", "main", "1.0.0", "eve", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(Instant.now()));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        this.service.evaluate(request, inspector).join();
        this.service.unblockAll("npm-proxy", "npm", "eve").join();
        MatcherAssert.assertThat(
            "Record should be released (INACTIVE) after unblock",
            this.statusOf("npm", "main", "1.0.0"),
            new IsEqual<>(Optional.of("INACTIVE"))
        );
    }

    @Test
    void storesSystemAsBlocker() {
        final CooldownRequest request =
            new CooldownRequest("maven-proxy", "central", "com.test.blocked", "3.0.0", "carol", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(Instant.now()));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(
            this.blockedBy("central", "com.test.blocked", "3.0.0"),
            Matchers.is("system")
        );
    }

    private YamlMapping settings() {
        return Yaml.createYamlMappingBuilder().add(
            "artifacts_database",
            Yaml.createYamlMappingBuilder()
                .add(ArtifactDbFactory.YAML_HOST, POSTGRES.getHost())
                .add(ArtifactDbFactory.YAML_PORT, String.valueOf(POSTGRES.getFirstMappedPort()))
                .add(ArtifactDbFactory.YAML_DATABASE, POSTGRES.getDatabaseName())
                .add(ArtifactDbFactory.YAML_USER, POSTGRES.getUsername())
                .add(ArtifactDbFactory.YAML_PASSWORD, POSTGRES.getPassword())
                .build()
        ).build();
    }

    private void insertArtifact(
        final String repoType,
        final String repoName,
        final String name,
        final String version
    ) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "INSERT INTO artifacts(repo_type, repo_name, name, version, size, created_date, owner) VALUES (?,?,?,?,?,?,?)"
            )) {
            stmt.setString(1, repoType);
            stmt.setString(2, repoName);
            stmt.setString(3, name);
            stmt.setString(4, version);
            stmt.setLong(5, 1L);
            stmt.setLong(6, System.currentTimeMillis());
            stmt.setString(7, "tester");
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    private boolean recordExists(final String repo, final String artifact, final String version) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT 1 FROM artifact_cooldowns WHERE repo_name = ? AND artifact = ? AND version = ?"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            stmt.setString(3, version);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next();
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    private String blockedBy(final String repo, final String artifact, final String version) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT blocked_by FROM artifact_cooldowns WHERE repo_name = ? AND artifact = ? AND version = ?"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            stmt.setString(3, version);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getString(1);
                }
            }
            throw new IllegalStateException("Cooldown entry not found");
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    private long blockId(final String repo, final String artifact, final String version) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT id FROM artifact_cooldowns WHERE repo_name = ? AND artifact = ? AND version = ?"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            stmt.setString(3, version);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
            throw new IllegalStateException("Cooldown entry not found");
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }


    @Test
    void perRepoDurationBlocksArtifactReleasedWithinWindow() {
        // Global: 72h; per-repo "my-pypi": P30D (30 days)
        final CooldownSettings settings = CooldownSettings.defaults();
        settings.setRepoNameOverride("my-pypi", true, Duration.ofDays(30));
        final JdbcCooldownService svc = new JdbcCooldownService(
            settings, this.repository, this.executor
        );
        // Artifact released 5 days ago — within the 30-day per-repo window, should be blocked
        final Instant releaseDate = Instant.now().minus(Duration.ofDays(5));
        final CooldownRequest request =
            new CooldownRequest("pypi-proxy", "my-pypi", "requests", "2.31.0", "alice", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(releaseDate));
            }
            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult result = svc.evaluate(request, inspector).join();
        MatcherAssert.assertThat(
            "Artifact released 5 days ago must be blocked under 30-day per-repo cooldown",
            result.blocked(), Matchers.is(true)
        );
    }

    @Test
    void exemptPackageIsAllowedWithoutConsultingTheInspectorOrTheDatabase() {
        final CooldownSettings settings = CooldownSettings.defaults();
        settings.setRepoExemptions(
            "npm",
            new com.auto1.pantera.cooldown.config.CooldownExemptions(List.of(
                new com.auto1.pantera.cooldown.config.CooldownExemptions.Rule(
                    "left-*", Optional.empty(), "", "admin", Instant.EPOCH
                )
            ))
        );
        final JdbcCooldownService svc = new JdbcCooldownService(settings, this.repository, this.executor);
        final java.util.concurrent.atomic.AtomicInteger lookups =
            new java.util.concurrent.atomic.AtomicInteger();
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                lookups.incrementAndGet();
                return CompletableFuture.completedFuture(Optional.of(Instant.now()));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownRequest exempt =
            new CooldownRequest("npm-proxy", "npm", "left-pad", "1.1.0", "bob", Instant.now());
        MatcherAssert.assertThat(
            "exempt fresh release is allowed", svc.evaluate(exempt, inspector).join().blocked(), Matchers.is(false)
        );
        MatcherAssert.assertThat(
            "known-date path allows it too",
            svc.evaluateWithKnownDate(exempt, Optional.of(Instant.now())).join().blocked(), Matchers.is(false)
        );
        MatcherAssert.assertThat("release date never looked up", lookups.get(), Matchers.is(0));
        MatcherAssert.assertThat(
            "no block row written", svc.activeBlocks("npm-proxy", "npm").join(), Matchers.empty()
        );
        MatcherAssert.assertThat(
            "a non-matching package is still blocked",
            svc.evaluate(
                new CooldownRequest("npm-proxy", "npm", "right-pad", "1.0.0", "bob", Instant.now()), inspector
            ).join().blocked(),
            Matchers.is(true)
        );
    }

    @Test
    void exemptionStoreRoundTripsAndReleasesMatchingBlocks() {
        final CooldownInspector fresh = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(Instant.now().minus(Duration.ofHours(1))));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        for (final String pkg : List.of("@auto1/ui", "@auto1/core", "lodash")) {
            this.service.evaluate(
                new CooldownRequest("npm-proxy", "npm", pkg, "1.0.0", "bob", Instant.now()), fresh
            ).join();
        }
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "INSERT INTO repositories (name, type, config) VALUES ('npm', 'npm-proxy', '{}'::jsonb)"
                    + " ON CONFLICT (name) DO NOTHING"
            )) {
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        final CooldownSettings settings = CooldownSettings.defaults();
        final CooldownExemptionStore store = new CooldownExemptionStore(this.dataSource, settings);
        store.replace(
            "npm",
            List.of(
                new com.auto1.pantera.cooldown.config.CooldownExemptions.Rule(
                    "@AUTO1/*", Optional.of(Instant.now().plus(Duration.ofDays(1))), "internal", "admin",
                    Instant.parse("2026-01-01T00:00:00Z")
                )
            )
        );
        MatcherAssert.assertThat("applied in memory", settings.exempt("npm", "@auto1/ui"), Matchers.is(true));
        final CooldownSettings fromDb = CooldownSettings.defaults();
        MatcherAssert.assertThat(
            "loaded by another node", new CooldownExemptionStore(this.dataSource, fromDb).loadAll(), Matchers.is(1)
        );
        MatcherAssert.assertThat("exempt after load", fromDb.exempt("npm", "@auto1/core"), Matchers.is(true));
        MatcherAssert.assertThat("others not exempt", fromDb.exempt("npm", "lodash"), Matchers.is(false));
        MatcherAssert.assertThat(
            "rule fields survive the round trip",
            fromDb.repoExemptions("npm").rules().get(0).reason(), Matchers.is("internal")
        );
        MatcherAssert.assertThat(
            "both @auto1 blocks released",
            this.repository.archiveAndReleaseMatching(
                "npm", List.of(), List.of("@auto1/"), ArchiveReason.MANUAL_UNBLOCK, "admin"
            ),
            Matchers.is(2)
        );
        MatcherAssert.assertThat(
            "only lodash stays blocked",
            this.service.activeBlocks("npm-proxy", "npm").join().stream()
                .map(CooldownBlock::artifact).collect(java.util.stream.Collectors.toList()),
            Matchers.contains("lodash")
        );
        MatcherAssert.assertThat("refresh sees no change", store.refresh(), Matchers.is(false));
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "UPDATE repositories SET name = 'npm-renamed' WHERE name = 'npm'"
            )) {
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        MatcherAssert.assertThat("refresh picks up the rename", store.refresh(), Matchers.is(true));
        MatcherAssert.assertThat("follows the renamed repo", settings.exempt("npm-renamed", "@auto1/ui"), Matchers.is(true));
        MatcherAssert.assertThat("gone from the old name", settings.exempt("npm", "@auto1/ui"), Matchers.is(false));
        store.replace("npm-renamed", List.of());
        MatcherAssert.assertThat("cleared", settings.exempt("npm-renamed", "@auto1/ui"), Matchers.is(false));
    }

    @Test
    void perRepoDisabledOverridesGlobalEnabled() {
        // Global: enabled; per-repo "internal-npm": disabled
        final CooldownSettings settings = CooldownSettings.defaults();
        settings.setRepoNameOverride("internal-npm", false, Duration.ofHours(72));
        final JdbcCooldownService svc = new JdbcCooldownService(
            settings, this.repository, this.executor
        );
        // Artifact released just now — would be blocked globally but repo override disables cooldown
        final CooldownRequest request =
            new CooldownRequest("npm-proxy", "internal-npm", "lodash", "4.17.21", "bob", Instant.now());
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(Instant.now()));
            }
            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult result = svc.evaluate(request, inspector).join();
        MatcherAssert.assertThat(
            "Artifact must be allowed when per-repo cooldown is disabled",
            result.blocked(), Matchers.is(false)
        );
    }

    @Test
    void perRepoDurationDoesNotAffectOtherRepos() {
        // Per-repo "guarded-repo": 30 days; "other-repo": no override (global 72h)
        final CooldownSettings settings = CooldownSettings.defaults();
        settings.setRepoNameOverride("guarded-repo", true, Duration.ofDays(30));
        final JdbcCooldownService svc = new JdbcCooldownService(
            settings, this.repository, this.executor
        );
        // Artifact released 5 days ago — blocked in "guarded-repo" (30d) but NOT in "other-repo" (72h)
        final Instant releaseDate = Instant.now().minus(Duration.ofDays(5));
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.of(releaseDate));
            }
            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        final CooldownResult guarded = svc.evaluate(
            new CooldownRequest("maven-proxy", "guarded-repo", "com.example.lib", "1.0.0", "user", Instant.now()),
            inspector
        ).join();
        final CooldownResult other = svc.evaluate(
            new CooldownRequest("maven-proxy", "other-repo", "com.example.lib", "1.0.0", "user", Instant.now()),
            inspector
        ).join();
        MatcherAssert.assertThat("guarded-repo blocks 5-day-old artifact", guarded.blocked(), Matchers.is(true));
        MatcherAssert.assertThat("other-repo allows 5-day-old artifact (only 72h global)", other.blocked(), Matchers.is(false));
    }

    @Test
    void expireArchivesWithSystemActorAndExpiredReason() {
        // Seed an ACTIVE block whose blocked_until is already in the past.
        final Instant pastBlockedAt = Instant.now().minus(Duration.ofHours(80));
        final Instant pastBlockedUntil = Instant.now().minus(Duration.ofHours(1));
        final DbBlockRecord inserted = this.repository.insertBlock(
            "maven-proxy", "central", "com.expire.me", "1.0.0",
            CooldownReason.FRESH_RELEASE,
            pastBlockedAt, pastBlockedUntil, "system",
            Optional.empty(), Optional.empty()
        );
        // Trigger the expire path: evaluate() -> checkExistingBlockWithTimestamp()
        // sees blocked_until < now and calls expire().
        final CooldownRequest request = new CooldownRequest(
            "maven-proxy", "central", "com.expire.me", "1.0.0", "alice", Instant.now()
        );
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(final String artifact, final String version) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(final String artifact, final String version) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        this.service.evaluate(request, inspector).join();
        MatcherAssert.assertThat(
            "Live row should be gone after expire",
            this.recordExists("central", "com.expire.me", "1.0.0"),
            Matchers.is(false)
        );
        final List<DbHistoryRecord> history = this.repository.findHistoryPaginated(
            Set.of("central"), null, null, null, "archived_at", false, 0, 50
        );
        MatcherAssert.assertThat(
            "History should contain the archived expire row", history, Matchers.hasSize(1)
        );
        MatcherAssert.assertThat(
            history.get(0).archiveReason(), Matchers.is(ArchiveReason.EXPIRED)
        );
        MatcherAssert.assertThat(
            history.get(0).archivedBy(), Matchers.is("system")
        );
        MatcherAssert.assertThat(
            history.get(0).originalId(), Matchers.is(inserted.id())
        );
    }

    @Test
    void releaseArchivesWithProvidedActorAndManualUnblockReason() {
        final Instant now = Instant.now();
        final DbBlockRecord inserted = this.repository.insertBlock(
            "npm-proxy", "npm", "left-pad", "1.1.0",
            CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofHours(72)), "system",
            Optional.empty(), Optional.empty()
        );
        this.service.unblock("npm-proxy", "npm", "left-pad", "1.1.0", "alice").join();
        MatcherAssert.assertThat(
            "Live row should be released (INACTIVE), not deleted",
            this.statusOf("npm", "left-pad", "1.1.0"),
            new IsEqual<>(Optional.of("INACTIVE"))
        );
        final List<DbHistoryRecord> history = this.repository.findHistoryPaginated(
            Set.of("npm"), null, null, null, "archived_at", false, 0, 50
        );
        MatcherAssert.assertThat(
            "History should contain the archived release row", history, Matchers.hasSize(1)
        );
        MatcherAssert.assertThat(
            history.get(0).archiveReason(), Matchers.is(ArchiveReason.MANUAL_UNBLOCK)
        );
        MatcherAssert.assertThat(
            history.get(0).archivedBy(), Matchers.is("alice")
        );
        MatcherAssert.assertThat(
            history.get(0).originalId(), Matchers.is(inserted.id())
        );
    }

    @Test
    void unblockAllForRepoRoutesThroughArchive() {
        // Seed three active blocks in the target repo plus one unrelated row
        // that must be left alone.
        final Instant now = Instant.now();
        final Instant until = now.plus(Duration.ofHours(72));
        for (int i = 0; i < 3; i++) {
            this.repository.insertBlock(
                "npm-proxy", "npm", "pkg" + i, "1.0." + i,
                CooldownReason.FRESH_RELEASE,
                now, until, "system", Optional.empty(), Optional.empty()
            );
        }
        this.repository.insertBlock(
            "npm-proxy", "other-repo", "keep-me", "9.9.9",
            CooldownReason.FRESH_RELEASE,
            now, until, "system", Optional.empty(), Optional.empty()
        );
        this.service.unblockAll("npm-proxy", "npm", "alice").join();
        MatcherAssert.assertThat(
            "All target-repo live rows should be released",
            this.statusOf("npm", "pkg0", "1.0.0"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "pkg1 released",
            this.statusOf("npm", "pkg1", "1.0.1"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "pkg2 released",
            this.statusOf("npm", "pkg2", "1.0.2"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "Unrelated repo's row must remain live",
            this.recordExists("other-repo", "keep-me", "9.9.9"),
            Matchers.is(true)
        );
        final List<DbHistoryRecord> history = this.repository.findHistoryPaginated(
            Set.of("npm", "other-repo"), null, null, null,
            "archived_at", false, 0, 50
        );
        MatcherAssert.assertThat(
            "Three archived rows in history (one per bulk-unblocked live row)",
            history, Matchers.hasSize(3)
        );
        MatcherAssert.assertThat(
            "all history rows tagged MANUAL_UNBLOCK",
            history.stream().allMatch(r -> r.archiveReason() == ArchiveReason.MANUAL_UNBLOCK),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "all history rows tagged with the actor passed in",
            history.stream().allMatch(r -> "alice".equals(r.archivedBy())),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "history rows are for the target repo only",
            history.stream().allMatch(r -> "npm".equals(r.repoName())),
            Matchers.is(true)
        );
    }

    /**
     * Minimal tracking subclass used to verify envelope-invalidation call sites.
     * Tracks per-package invalidate() calls and whole-repo invalidateAll() calls
     * without requiring Mockito (which is not on the classpath).
     */
    private static final class TrackingCache extends FilteredMetadataCache {
        private final List<String> invalidatedPackages = new ArrayList<>();
        private final List<String> invalidatedRepos = new ArrayList<>();

        TrackingCache() {
            super();
        }

        @Override
        public void invalidate(
            final String repoType, final String repoName, final String packageName
        ) {
            this.invalidatedPackages.add(repoType + ":" + repoName + ":" + packageName);
        }

        @Override
        public void invalidateAll(final String repoType, final String repoName) {
            this.invalidatedRepos.add(repoType + ":" + repoName);
        }

        int invalidateCount() {
            return this.invalidatedPackages.size();
        }

        boolean wasInvalidated(
            final String repoType, final String repoName, final String packageName
        ) {
            return this.invalidatedPackages.contains(repoType + ":" + repoName + ":" + packageName);
        }

        boolean wasRepoInvalidated(final String repoType, final String repoName) {
            return this.invalidatedRepos.contains(repoType + ":" + repoName);
        }
    }

    @Test
    void envelopeInvalidatedOnNewBlock() {
        // Arrange: wire a tracking cache as the envelope invalidator
        final TrackingCache trackingCache = new TrackingCache();
        this.service.setEnvelopeInvalidator(trackingCache);
        // Block a fresh artifact — this goes through createBlockInDatabase
        final CooldownRequest request = new CooldownRequest(
            "maven-proxy", "central", "com.test.envelope", "1.0.0", "alice", Instant.now()
        );
        final CooldownInspector inspector = new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(
                final String artifact, final String version
            ) {
                // Released just now → within cooldown window → will be blocked
                return CompletableFuture.completedFuture(Optional.of(Instant.now()));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
        // Act
        final CooldownResult result = this.service.evaluate(request, inspector).join();
        // Assert: artifact was blocked AND envelope was invalidated exactly once
        MatcherAssert.assertThat("artifact must be blocked", result.blocked(), Matchers.is(true));
        MatcherAssert.assertThat(
            "envelope must be invalidated after new block",
            trackingCache.wasInvalidated("maven-proxy", "central", "com.test.envelope"),
            Matchers.is(true)
        );
        MatcherAssert.assertThat(
            "invalidate must be called exactly once",
            trackingCache.invalidateCount(),
            Matchers.is(1)
        );
    }

    @Test
    void envelopeInvalidatedOnMarkAllBlocked() {
        // Arrange
        final TrackingCache trackingCache = new TrackingCache();
        this.service.setEnvelopeInvalidator(trackingCache);
        // Act: markAllBlocked is the simplest state-change path
        this.service.markAllBlocked("maven-proxy", "central", "com.test.mark");
        // Wait briefly for the async CompletableFuture to complete
        try {
            Thread.sleep(200);
        } catch (final InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        // Assert
        MatcherAssert.assertThat(
            "envelope must be invalidated after markAllBlocked",
            trackingCache.wasInvalidated("maven-proxy", "central", "com.test.mark"),
            Matchers.is(true)
        );
    }

    @Test
    void envelopeInvalidatedOnManualUnblock() {
        // Arrange: create an active block, then wire the cache before unblocking
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm", "envelope-pkg", "2.0.0",
            CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofHours(72)), "system",
            Optional.empty(), Optional.empty()
        );
        final TrackingCache trackingCache = new TrackingCache();
        this.service.setEnvelopeInvalidator(trackingCache);
        // Act: manual single-version unblock
        this.service.unblock("npm-proxy", "npm", "envelope-pkg", "2.0.0", "alice").join();
        // Assert: unmarkAllBlockedPackage is called internally; even if wasBlocked=false (no
        // all-blocked row exists) the unblockSingle path fires onBlockRemoved, but envelope
        // invalidation comes from unmarkAllBlockedPackage only if wasBlocked=true.
        // The primary check: after unblockAll (repo-level), invalidateAll is called.
        // For single unblock without prior markAllBlocked, invalidateEnvelope is NOT called
        // from unmarkAllBlockedPackage (wasBlocked=false → no all_blocked row). Instead,
        // the new block invalidation during evaluate() is the main coverage.
        // Test the whole-repo path separately:
        final TrackingCache repoCache = new TrackingCache();
        this.service.setEnvelopeInvalidator(repoCache);
        // Insert another block and unblock entire repo
        this.repository.insertBlock(
            "npm-proxy", "npm", "another-pkg", "3.0.0",
            CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofHours(72)), "system",
            Optional.empty(), Optional.empty()
        );
        this.service.unblockAll("npm-proxy", "npm", "alice").join();
        MatcherAssert.assertThat(
            "invalidateAll must be called on repo-level unblock",
            repoCache.wasRepoInvalidated("npm-proxy", "npm"),
            Matchers.is(true)
        );
    }

    @Test
    void manualUnblockInvalidatesEnvelopeAndFiresOnBlockRemoved() {
        // Arrange: an active block exists AND both the envelope invalidator
        // and the onBlockRemoved callback are wired BEFORE the unblock.
        // This exercises the Gap 1 fix in release(): mirroring the
        // expire() pattern so manual unblock drops the metadata cache the
        // same way natural expiry does.
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "maven-proxy", "central", "com.gap1.pkg", "1.2.3",
            CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofHours(72)), "system",
            Optional.empty(), Optional.empty()
        );
        final TrackingCache trackingCache = new TrackingCache();
        this.service.setEnvelopeInvalidator(trackingCache);
        final List<String> callbackCalls = new ArrayList<>();
        this.service.setOnBlockRemoved((repoType, repoName, artifact, version) ->
            callbackCalls.add(repoType + ":" + repoName + ":" + artifact + ":" + version)
        );
        // Act: manual single-version unblock (release() path inside unblockSingle)
        this.service.unblock("maven-proxy", "central", "com.gap1.pkg", "1.2.3", "alice").join();
        // Assert: envelope invalidator was called for (repoType, repoName, artifact)
        MatcherAssert.assertThat(
            "envelope must be invalidated on manual unblock",
            trackingCache.wasInvalidated("maven-proxy", "central", "com.gap1.pkg"),
            Matchers.is(true)
        );
        // AND onBlockRemoved was called for the full (repoType, repoName, artifact, version)
        MatcherAssert.assertThat(
            "onBlockRemoved must fire on manual unblock with full coordinates",
            callbackCalls,
            Matchers.hasItem("maven-proxy:central:com.gap1.pkg:1.2.3")
        );
    }

    @Test
    void manualUnblockSurvivesDecisionCacheLossOnKnownDatePath() {
        // Prod 2026-09-23: the unblock deleted the row, so once the "allowed"
        // decision aged out of the cache the next metadata filter saw no row,
        // a fresh release date, and re-blocked the version every ~30 minutes.
        final Instant released = Instant.now().minus(Duration.ofHours(17));
        final CooldownRequest request = new CooldownRequest(
            "npm-proxy", "npm_proxy", "@scope/pkg", "2.1.280", "alice", Instant.now()
        );
        MatcherAssert.assertThat(
            "fresh release is blocked before the unblock",
            this.service.evaluateWithKnownDate(request, Optional.of(released)).join().blocked(),
            new IsEqual<>(true)
        );
        this.service.unblock("npm-proxy", "npm_proxy", "@scope/pkg", "2.1.280", "alice").join();
        MatcherAssert.assertThat(
            "re-evaluation with an empty decision cache stays allowed",
            this.freshService().evaluateWithKnownDate(request, Optional.of(released)).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "no new ACTIVE block row is created",
            this.statusOf("npm_proxy", "@scope/pkg", "2.1.280"),
            new IsEqual<>(Optional.of("INACTIVE"))
        );
    }

    @Test
    void manualUnblockSurvivesDecisionCacheLossOnInspectorPath() {
        final CooldownRequest request = new CooldownRequest(
            "npm-proxy", "npm_proxy", "tarball-pkg", "1.0.0", "alice", Instant.now()
        );
        final CooldownInspector inspector = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(2))
        );
        MatcherAssert.assertThat(
            "fresh release is blocked before the unblock",
            this.service.evaluate(request, inspector).join().blocked(),
            new IsEqual<>(true)
        );
        this.service.unblock("npm-proxy", "npm_proxy", "tarball-pkg", "1.0.0", "alice").join();
        MatcherAssert.assertThat(
            "tarball evaluation with an empty decision cache stays allowed",
            this.freshService().evaluate(request, inspector).join().blocked(),
            new IsEqual<>(false)
        );
    }

    @Test
    void adminUnblockedVersionWhoseDateBackfillFailedStaysListed() throws Exception {
        // 2.0.0 and 3.0.0 were blocked; an administrator released 2.0.0.
        // 4.0.0 has no row. The date source is down: the backfill of every
        // undated version fails. The rows decide, as they do a download.
        final Instant young = Instant.now().minus(Duration.ofHours(5));
        for (final String version : List.of("2.0.0", "3.0.0")) {
            MatcherAssert.assertThat(
                version + " is blocked first",
                this.service.evaluateWithKnownDate(
                    new CooldownRequest(
                        "npm-proxy", "npm_proxy", "listed-pkg", version, "alice", Instant.now()
                    ),
                    Optional.of(young)
                ).join().blocked(),
                new IsEqual<>(true)
            );
        }
        this.service.unblock("npm-proxy", "npm_proxy", "listed-pkg", "2.0.0", "admin").join();
        final com.auto1.pantera.publishdate.PublishDateRegistry before =
            com.auto1.pantera.publishdate.PublishDateRegistries.instance();
        com.auto1.pantera.publishdate.PublishDateRegistries.installDefault(
            new com.auto1.pantera.publishdate.PublishDateRegistry() {
                @Override
                public CompletableFuture<Optional<Instant>> publishDate(
                    final String type, final String name, final String version
                ) {
                    return CompletableFuture.failedFuture(
                        new com.auto1.pantera.publishdate.PublishDateUnavailable(
                            "source down", new IllegalStateException("429")
                        )
                    );
                }

                @Override
                public CompletableFuture<Optional<Instant>> publishDate(
                    final String type, final String name, final String version,
                    final Mode mode
                ) {
                    final CompletableFuture<Optional<Instant>> res;
                    if (mode == Mode.CACHE_ONLY) {
                        res = CompletableFuture.completedFuture(Optional.empty());
                    } else {
                        res = this.publishDate(type, name, version);
                    }
                    return res;
                }
            }
        );
        try {
            final byte[] out = new com.auto1.pantera.cooldown.metadata.MetadataFilterService(
                this.freshService(), CooldownSettings.defaults(), new CooldownCache(),
                new FilteredMetadataCache(), java.util.concurrent.ForkJoinPool.commonPool(), 50
            ).filterMetadata(
                "npm-proxy", "npm_proxy", "listed-pkg", new byte[0],
                new Listed(), new Listed(), new Listed()
            ).get();
            MatcherAssert.assertThat(
                "old kept, released kept; blocked and unchecked hidden",
                new String(out, java.nio.charset.StandardCharsets.UTF_8),
                new IsEqual<>("1.0.0,2.0.0")
            );
        } finally {
            com.auto1.pantera.publishdate.PublishDateRegistries.installDefault(before);
        }
    }

    @Test
    void unblockAllSurvivesDecisionCacheLoss() {
        final Instant released = Instant.now().minus(Duration.ofHours(3));
        for (int idx = 0; idx < 3; idx++) {
            this.service.evaluateWithKnownDate(
                new CooldownRequest("npm-proxy", "npm_proxy", "bulk" + idx, "1.0.0", "u", Instant.now()),
                Optional.of(released)
            ).join();
        }
        this.service.unblockAll("npm-proxy", "npm_proxy", "alice").join();
        final JdbcCooldownService fresh = this.freshService();
        for (int idx = 0; idx < 3; idx++) {
            MatcherAssert.assertThat(
                "bulk-unblocked bulk" + idx + " stays allowed after cache loss",
                fresh.evaluateWithKnownDate(
                    new CooldownRequest("npm-proxy", "npm_proxy", "bulk" + idx, "1.0.0", "u", Instant.now()),
                    Optional.of(released)
                ).join().blocked(),
                new IsEqual<>(false)
            );
        }
        MatcherAssert.assertThat(
            "released rows are not counted as active",
            this.repository.countActiveBlocks("npm-proxy", "npm_proxy"),
            new IsEqual<>(0L)
        );
    }

    @Test
    void unblockOnlyReleasesTheNamedVersion() {
        final Instant released = Instant.now().minus(Duration.ofHours(1));
        final CooldownRequest unblocked = new CooldownRequest(
            "npm-proxy", "npm_proxy", "multi", "1.0.0", "u", Instant.now()
        );
        final CooldownRequest sibling = new CooldownRequest(
            "npm-proxy", "npm_proxy", "multi", "1.0.1", "u", Instant.now()
        );
        this.service.evaluateWithKnownDate(unblocked, Optional.of(released)).join();
        this.service.evaluateWithKnownDate(sibling, Optional.of(released)).join();
        this.service.unblock("npm-proxy", "npm_proxy", "multi", "1.0.0", "alice").join();
        final JdbcCooldownService fresh = this.freshService();
        MatcherAssert.assertThat(
            "unblocked version is allowed",
            fresh.evaluateWithKnownDate(unblocked, Optional.of(released)).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "sibling version stays blocked",
            fresh.evaluateWithKnownDate(sibling, Optional.of(released)).join().blocked(),
            new IsEqual<>(true)
        );
    }

    @Test
    void releasedRowIsHiddenFromActiveViewsAndKeepsUnblockActor() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "hidden", "1.0.0", CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofDays(3)), "system", Optional.empty(), Optional.of(now)
        );
        this.service.unblock("npm-proxy", "npm_proxy", "hidden", "1.0.0", "alice").join();
        MatcherAssert.assertThat(
            "activeBlocks omits the released row",
            this.service.activeBlocks("npm-proxy", "npm_proxy").join(),
            new IsEmptyCollection<>()
        );
        MatcherAssert.assertThat(
            "paginated active view omits the released row",
            this.repository.findActivePaginated(
                Set.of("npm_proxy"), null, null, null, "blocked_at", false, 0, 50
            ),
            new IsEmptyCollection<>()
        );
        final DbBlockRecord row = this.repository.find(
            "npm-proxy", "npm_proxy", "hidden", "1.0.0"
        ).orElseThrow();
        MatcherAssert.assertThat("row is INACTIVE", row.status(), new IsEqual<>(BlockStatus.INACTIVE));
        MatcherAssert.assertThat(
            "unblock actor recorded", row.unblockedBy(), new IsEqual<>(Optional.of("alice"))
        );
        MatcherAssert.assertThat(
            "unblock time recorded", row.unblockedAt().isPresent(), new IsEqual<>(true)
        );
    }

    @Test
    void paginatedActiveViewSkipsAllBlockedMarkers() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "listed", "1.0.0", CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofDays(3)), "system", Optional.empty(), Optional.empty()
        );
        this.repository.markAllBlocked("npm-proxy", "npm_proxy", "listed");
        MatcherAssert.assertThat(
            "only the real block is listed",
            this.repository.findActivePaginated(
                Set.of("npm_proxy"), null, null, null, "blocked_at", false, 0, 50
            ).size(),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "count matches the listing",
            this.repository.countActiveBlocks(Set.of("npm_proxy"), null, null, null),
            new IsEqual<>(1L)
        );
    }

    @Test
    void repeatedUnblockWritesOneHistoryRow() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "twice", "1.0.0", CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofDays(3)), "system", Optional.empty(), Optional.empty()
        );
        this.service.unblock("npm-proxy", "npm_proxy", "twice", "1.0.0", "alice").join();
        this.service.unblock("npm-proxy", "npm_proxy", "twice", "1.0.0", "bob").join();
        final List<DbHistoryRecord> history = this.repository.findHistoryPaginated(
            Set.of("npm_proxy"), null, null, null, "archived_at", false, 0, 50
        );
        MatcherAssert.assertThat("one history row", history.size(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "first actor kept", history.get(0).archivedBy(), new IsEqual<>("alice")
        );
    }

    @Test
    void unblockWithoutRowIsHarmless() {
        this.service.unblock("npm-proxy", "npm_proxy", "never-blocked", "1.0.0", "alice").join();
        MatcherAssert.assertThat(
            this.statusOf("npm_proxy", "never-blocked", "1.0.0"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void releasedRowIsPurgedOnlyAfterBlockedUntil() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "gone", "1.0.0", CooldownReason.FRESH_RELEASE,
            now.minus(Duration.ofDays(8)), now.minus(Duration.ofMinutes(1)), "system",
            Optional.empty(), Optional.empty()
        );
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "kept", "1.0.0", CooldownReason.FRESH_RELEASE,
            now, now.plus(Duration.ofDays(3)), "system", Optional.empty(), Optional.empty()
        );
        this.service.unblock("npm-proxy", "npm_proxy", "gone", "1.0.0", "alice").join();
        this.service.unblock("npm-proxy", "npm_proxy", "kept", "1.0.0", "alice").join();
        MatcherAssert.assertThat(
            "one released row is past blocked_until",
            this.repository.purgeReleasedBatch(100), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "expired released row removed",
            this.statusOf("npm_proxy", "gone", "1.0.0"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "still-running released row kept",
            this.statusOf("npm_proxy", "kept", "1.0.0"), new IsEqual<>(Optional.of("INACTIVE"))
        );
    }

    @Test
    void expiryCleanupLeavesReleasedRowsAlone() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "released", "1.0.0", CooldownReason.FRESH_RELEASE,
            now.minus(Duration.ofDays(8)), now.minus(Duration.ofMinutes(1)), "system",
            Optional.empty(), Optional.empty()
        );
        this.service.unblock("npm-proxy", "npm_proxy", "released", "1.0.0", "alice").join();
        MatcherAssert.assertThat(
            "expiry archive only touches ACTIVE rows",
            this.repository.archiveExpiredBatch(100), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "no second (EXPIRED) history row",
            this.repository.findHistoryPaginated(
                Set.of("npm_proxy"), null, null, null, "archived_at", false, 0, 50
            ).size(),
            new IsEqual<>(1)
        );
    }

    @Test
    void expiredBlockIsReleasedOnNextEvaluationAndInvalidatesEnvelope() {
        final Instant now = Instant.now();
        this.repository.insertBlock(
            "npm-proxy", "npm_proxy", "expiring", "1.0.0", CooldownReason.FRESH_RELEASE,
            now.minus(Duration.ofDays(8)), now.minus(Duration.ofSeconds(1)), "system",
            Optional.empty(), Optional.of(now.minus(Duration.ofDays(8)))
        );
        final TrackingCache envelopes = new TrackingCache();
        this.service.setEnvelopeInvalidator(envelopes);
        MatcherAssert.assertThat(
            "block past its window is allowed",
            this.service.evaluateWithKnownDate(
                new CooldownRequest("npm-proxy", "npm_proxy", "expiring", "1.0.0", "u", now),
                Optional.of(now.minus(Duration.ofDays(8)))
            ).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "expired row archived out of the live table",
            this.statusOf("npm_proxy", "expiring", "1.0.0"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "envelope dropped on expiry",
            envelopes.wasInvalidated("npm-proxy", "npm_proxy", "expiring"), new IsEqual<>(true)
        );
    }

    @Test
    void shortenedPolicyReleasesActiveBlockOnNextEvaluation() {
        final Instant released = Instant.now().minus(Duration.ofDays(2));
        final CooldownRequest request = new CooldownRequest(
            "npm-proxy", "npm_proxy", "policy", "1.0.0", "u", Instant.now()
        );
        MatcherAssert.assertThat(
            "blocked under the default 72h policy",
            this.service.evaluateWithKnownDate(request, Optional.of(released)).join().blocked(),
            new IsEqual<>(true)
        );
        final CooldownSettings shorter = CooldownSettings.defaults();
        shorter.update(true, Duration.ofDays(1), java.util.Map.of());
        MatcherAssert.assertThat(
            "block no longer warranted under the 1d policy",
            new JdbcCooldownService(shorter, this.repository, this.executor)
                .evaluateWithKnownDate(request, Optional.of(released)).join().blocked(),
            new IsEqual<>(false)
        );
    }

    @Test
    void unblockingDockerTagReleasesItsDigestsButNoUnrelatedOne() {
        final String repo = "docker_hub_linked";
        final String image = "library/nginx";
        final String index = "sha256:" + "a".repeat(64);
        final String child = "sha256:" + "b".repeat(64);
        final String unrelated = "sha256:" + "c".repeat(64);
        CooldownLinkedVersions.instance().register(
            repo,
            (artifact, version) -> CompletableFuture.completedFuture(
                image.equals(artifact) && "1.27".equals(version)
                    ? List.of(index, child) : List.of()
            )
        );
        final CooldownInspector fresh = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(1))
        );
        // A tag pull evaluates the tag AND the manifest digest it resolves to.
        for (final String version : List.of("1.27", index)) {
            MatcherAssert.assertThat(
                version + " is blocked before the unblock",
                this.service.evaluate(dockerRequest(repo, image, version), fresh).join().blocked(),
                new IsEqual<>(true)
            );
        }
        this.service.unblock("docker-proxy", repo, image, "1.27", "alice").join();
        final JdbcCooldownService after = this.freshService();
        MatcherAssert.assertThat(
            "tag allowed",
            after.evaluate(dockerRequest(repo, image, "1.27"), fresh).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "index digest of the tag allowed",
            after.evaluate(dockerRequest(repo, image, index), fresh).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "child manifest never pulled before is allowed on its first pull",
            after.evaluate(dockerRequest(repo, image, child), fresh).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "unrelated fresh digest of the same image stays blocked",
            after.evaluate(dockerRequest(repo, image, unrelated), fresh).join().blocked(),
            new IsEqual<>(true)
        );
    }

    @Test
    void unblockingAFileProxyFileWritesAReleasedLatestRowForA2220Node() {
        final String repo = "files_unblock";
        final String path = "/tools/cli-1.0.tar.gz";
        final CooldownInspector fresh = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(1))
        );
        MatcherAssert.assertThat(
            "2.2.21 blocks the file under its name",
            this.service.evaluate(fileRequest(repo, path, "cli-1.0.tar.gz"), fresh)
                .join().blocked(),
            new IsEqual<>(true)
        );
        // As the cooldown routes do: the file, then the placeholder of 2.2.20.
        this.service.unblock("file-proxy", repo, path, "cli-1.0.tar.gz", "alice").join();
        this.service.unblock("file-proxy", repo, path, "latest", "alice").join();
        MatcherAssert.assertThat(
            "the block of the file is released",
            this.statusOf(repo, path, "cli-1.0.tar.gz"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "a released latest row is written for a 2.2.20 node, which has none yet",
            this.statusOf(repo, path, "latest"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "so the lookup of a 2.2.20 node (the path and latest) finds the release",
            this.freshService().evaluate(fileRequest(repo, path, "latest"), fresh)
                .join().blocked(),
            new IsEqual<>(false)
        );
    }

    @Test
    void unblockingTheLatestBlockOfA2220NodeWritesAReleasedRowForTheFile() {
        final String repo = "files_unblock_old";
        final String path = "/tools/cli-2.0.tar.gz";
        final CooldownInspector fresh = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(1))
        );
        MatcherAssert.assertThat(
            "a 2.2.20 node blocks the file under latest",
            this.service.evaluate(fileRequest(repo, path, "latest"), fresh).join().blocked(),
            new IsEqual<>(true)
        );
        this.service.unblock("file-proxy", repo, path, "cli-2.0.tar.gz", "alice").join();
        this.service.unblock("file-proxy", repo, path, "latest", "alice").join();
        MatcherAssert.assertThat(
            "the latest block is released",
            this.statusOf(repo, path, "latest"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "a released row is written for the file, which 2.2.21 asks for",
            this.statusOf(repo, path, "cli-2.0.tar.gz"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "so a 2.2.21 node finds the release",
            this.freshService().evaluate(fileRequest(repo, path, "cli-2.0.tar.gz"), fresh)
                .join().blocked(),
            new IsEqual<>(false)
        );
    }

    @Test
    void unblockingAFileProxyFileLeavesOneHistoryRow() {
        final String repo = "files_unblock_history";
        final String path = "/tools/cli-4.0.tar.gz";
        final CooldownInspector fresh = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(1))
        );
        this.service.evaluate(fileRequest(repo, path, "cli-4.0.tar.gz"), fresh).join();
        this.service.unblock("file-proxy", repo, path, "cli-4.0.tar.gz", "alice").join();
        this.service.unblock("file-proxy", repo, path, "latest", "alice").join();
        MatcherAssert.assertThat(
            "one history row, the file's own; none for the latest row the unblock wrote",
            this.historyOf(repo, path),
            new IsEqual<>(java.util.List.of("cli-4.0.tar.gz MANUAL_UNBLOCK alice"))
        );
        MatcherAssert.assertThat(
            "the released latest row is still there for a 2.2.20 node",
            this.statusOf(repo, path, "latest"), new IsEqual<>(Optional.of("INACTIVE"))
        );
        MatcherAssert.assertThat(
            "and it records who released it",
            this.releasedBy(repo, path, "latest"), new IsEqual<>(Optional.of("alice"))
        );
    }

    @Test
    void unblockingTheLatestBlockLeavesOneHistoryRow() {
        final String repo = "files_unblock_history_old";
        final String path = "/tools/cli-5.0.tar.gz";
        final CooldownInspector fresh = JdbcCooldownServiceTest.releasedAt(
            Instant.now().minus(Duration.ofHours(1))
        );
        this.service.evaluate(fileRequest(repo, path, "latest"), fresh).join();
        this.service.unblock("file-proxy", repo, path, "latest", "alice").join();
        MatcherAssert.assertThat(
            "one history row, the block's own; none for the file row the unblock wrote",
            this.historyOf(repo, path),
            new IsEqual<>(java.util.List.of("latest MANUAL_UNBLOCK alice"))
        );
        MatcherAssert.assertThat(
            "the released file row is still there for a 2.2.21 node",
            this.statusOf(repo, path, "cli-5.0.tar.gz"), new IsEqual<>(Optional.of("INACTIVE"))
        );
    }

    @Test
    void unblockingAFileProxyFileThatIsNotBlockedWritesNothing() {
        final String repo = "files_never_blocked";
        final String path = "/tools/cli-3.0.tar.gz";
        this.service.unblock("file-proxy", repo, path, "cli-3.0.tar.gz", "alice").join();
        this.service.unblock("file-proxy", repo, path, "latest", "alice").join();
        MatcherAssert.assertThat(
            "no row for the file",
            this.statusOf(repo, path, "cli-3.0.tar.gz"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "no row for latest",
            this.statusOf(repo, path, "latest"), new IsEqual<>(Optional.empty())
        );
    }

    @Test
    void freshDockerTagIsBlockedFromItsRecordedReleaseDate() {
        final com.auto1.pantera.publishdate.DbPublishDateRegistry dates =
            new com.auto1.pantera.publishdate.DbPublishDateRegistry(this.dataSource, java.util.Map.of());
        com.auto1.pantera.publishdate.PublishDateRegistries.installDefault(dates);
        try {
            // Wired exactly as DockerProxy wires a Docker Hub proxy.
            final com.auto1.pantera.docker.cache.DockerProxyCooldownInspector inspector =
                new com.auto1.pantera.docker.cache.DockerProxyCooldownInspector(
                    new com.auto1.pantera.docker.misc.OfficialImageName(true)
                );
            inspector.setReleaseDateCallback(
                new com.auto1.pantera.adapters.docker.DockerReleaseDates(dates, "docker-proxy")
            );
            // CacheManifests records under the client's trimmed spelling.
            inspector.recordRelease("nginx", "1.28", Instant.now().minus(Duration.ofHours(2)));
            // Another instance / after restart: nothing in the inspector, the
            // date must come from the registry row just persisted.
            MatcherAssert.assertThat(
                this.service.evaluate(
                    dockerRequest("docker_hub_dates", "library/nginx", "1.28"),
                    JdbcCooldownServiceTest.noDate()
                ).join().blocked(),
                new IsEqual<>(true)
            );
        } finally {
            com.auto1.pantera.publishdate.PublishDateRegistries.installDefault(
                (repoType, name, version) -> CompletableFuture.completedFuture(Optional.empty())
            );
        }
    }

    /**
     * A download asked for a version before a list showed it, and nothing
     * knew its release date: it was allowed, and that was remembered. A list
     * then knows the date, and it is inside the window: the version is
     * blocked and the block is recorded, so the Cooldown page shows it and
     * the next download is refused.
     */
    @Test
    void datedListingBlocksAVersionAnUndatedDownloadAllowed() {
        final Instant now = Instant.now();
        final CooldownRequest download = new CooldownRequest(
            "php-proxy", "php_dated", "vendor/pkg", "v1.1.2", "carol", now
        );
        MatcherAssert.assertThat(
            "without a date the download is allowed",
            this.service.evaluate(download, JdbcCooldownServiceTest.noDate()).join().blocked(),
            new IsEqual<>(false)
        );
        final CooldownRequest listing = new CooldownRequest(
            "php-proxy", "php_dated", "vendor/pkg", "v1.1.2", "composer-metadata", now
        );
        MatcherAssert.assertThat(
            "the list knows the version is an hour old",
            this.service.evaluateWithKnownDate(
                listing, Optional.of(now.minus(Duration.ofHours(1)))
            ).join().blocked(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the block is recorded",
            this.statusOf("php_dated", "vendor/pkg", "v1.1.2"),
            new IsEqual<>(Optional.of("ACTIVE"))
        );
        MatcherAssert.assertThat(
            "the next download is refused",
            this.service.evaluate(download, JdbcCooldownServiceTest.noDate()).join().blocked(),
            new IsEqual<>(true)
        );
    }

    /**
     * An admin unblocked a version inside its window: a list that knows the
     * date keeps it, and no new block is written.
     */
    @Test
    void datedListingKeepsAVersionAnAdminUnblocked() {
        final Instant now = Instant.now();
        final Optional<Instant> hourOld = Optional.of(now.minus(Duration.ofHours(1)));
        final CooldownRequest listing = new CooldownRequest(
            "php-proxy", "php_released", "vendor/pkg", "v2.0.0", "composer-metadata", now
        );
        MatcherAssert.assertThat(
            "blocked first",
            this.service.evaluateWithKnownDate(listing, hourOld).join().blocked(),
            new IsEqual<>(true)
        );
        this.service.unblock("php-proxy", "php_released", "vendor/pkg", "v2.0.0", "admin").join();
        MatcherAssert.assertThat(
            "kept after the unblock",
            this.service.evaluateWithKnownDate(listing, hourOld).join().blocked(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the row stays released",
            this.statusOf("php_released", "vendor/pkg", "v2.0.0"),
            Matchers.not(new IsEqual<>(Optional.of("ACTIVE")))
        );
    }

    private static CooldownRequest fileRequest(
        final String repo, final String path, final String version
    ) {
        return new CooldownRequest("file-proxy", repo, path, version, "u", Instant.now());
    }

    private static CooldownRequest dockerRequest(
        final String repo, final String image, final String version
    ) {
        return new CooldownRequest("docker-proxy", repo, image, version, "u", Instant.now());
    }

    private static CooldownInspector noDate() {
        return new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(Optional.empty());
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }

    /**
     * Versions 1.0.0 (released 30 days ago) to 4.0.0 (no inline date); a
     * filter and a writer of them as well (comma-joined).
     */
    private static final class Listed implements
        com.auto1.pantera.cooldown.metadata.MetadataParser<List<String>>,
        com.auto1.pantera.cooldown.metadata.MetadataFilter<List<String>>,
        com.auto1.pantera.cooldown.metadata.MetadataRewriter<List<String>> {

        @Override
        public List<String> parse(final byte[] bytes) {
            return List.of("1.0.0", "2.0.0", "3.0.0", "4.0.0");
        }

        @Override
        public List<String> extractVersions(final List<String> metadata) {
            return metadata;
        }

        @Override
        public Optional<String> getLatestVersion(final List<String> metadata) {
            return Optional.of("1.0.0");
        }

        @Override
        public java.util.Map<String, Instant> extractReleaseDates(final List<String> metadata) {
            return java.util.Map.of("1.0.0", Instant.now().minus(Duration.ofDays(30)));
        }

        @Override
        public List<String> filter(final List<String> metadata, final Set<String> hidden) {
            return metadata.stream().filter(ver -> !hidden.contains(ver)).toList();
        }

        @Override
        public List<String> updateLatest(final List<String> metadata, final String latest) {
            return metadata;
        }

        @Override
        public byte[] rewrite(final List<String> metadata) {
            return String.join(",", metadata).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public String contentType() {
            return "application/json";
        }
    }

    private JdbcCooldownService freshService() {
        return new JdbcCooldownService(CooldownSettings.defaults(), this.repository, this.executor);
    }

    private static CooldownInspector releasedAt(final Instant when) {
        return new CooldownInspector() {
            @Override
            public CompletableFuture<Optional<Instant>> releaseDate(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(Optional.of(when));
            }

            @Override
            public CompletableFuture<List<CooldownDependency>> dependencies(
                final String artifact, final String version
            ) {
                return CompletableFuture.completedFuture(List.of());
            }
        };
    }

    private Optional<String> statusOf(final String repo, final String artifact, final String version) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT status FROM artifact_cooldowns WHERE repo_name = ? AND artifact = ? AND version = ?"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            stmt.setString(3, version);
            try (ResultSet rs = stmt.executeQuery()) {
                if (rs.next()) {
                    return Optional.of(rs.getString(1));
                }
                return Optional.empty();
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    private java.util.List<String> historyOf(final String repo, final String artifact) {
        final java.util.List<String> res = new java.util.ArrayList<>(2);
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT version, archive_reason, archived_by FROM artifact_cooldowns_history"
                    + " WHERE repo_name = ? AND artifact = ? ORDER BY id"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            try (ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    res.add(rs.getString(1) + " " + rs.getString(2) + " " + rs.getString(3));
                }
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
        return res;
    }

    private Optional<String> releasedBy(
        final String repo, final String artifact, final String version
    ) {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "SELECT unblocked_by FROM artifact_cooldowns"
                    + " WHERE repo_name = ? AND artifact = ? AND version = ?"
            )) {
            stmt.setString(1, repo);
            stmt.setString(2, artifact);
            stmt.setString(3, version);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() ? Optional.ofNullable(rs.getString(1)) : Optional.empty();
            }
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }

    private void truncate() {
        try (Connection conn = this.dataSource.getConnection();
            PreparedStatement stmt = conn.prepareStatement(
                "TRUNCATE TABLE artifact_cooldowns, artifact_cooldowns_history, artifacts, cooldown_exemptions, repositories RESTART IDENTITY CASCADE"
            )) {
            stmt.executeUpdate();
        } catch (final SQLException err) {
            throw new IllegalStateException(err);
        }
    }
}

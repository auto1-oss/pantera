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
package com.auto1.pantera;

import com.auto1.pantera.api.RepositoryEvents;
import com.auto1.pantera.api.v1.AsyncApiVerticle;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cooldown.CooldownCleanupFallback;
import com.auto1.pantera.cooldown.CooldownRepository;
import com.auto1.pantera.cooldown.PgCronStatus;
import com.auto1.pantera.http.BaseSlice;
import com.auto1.pantera.http.InternalHeaderScrubSlice;
import com.auto1.pantera.http.MainSlice;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.http.misc.RepoNameMeterFilter;
import com.auto1.pantera.http.misc.StorageExecutors;
import com.auto1.pantera.scheduling.QuartzService;
import com.auto1.pantera.scheduling.ScriptScheduler;
import com.auto1.pantera.settings.ConfigFile;
import com.auto1.pantera.settings.MetricsContext;
import com.auto1.pantera.settings.Settings;
import com.auto1.pantera.settings.SettingsFromPath;
import com.auto1.pantera.settings.repo.DbRepositories;
import com.auto1.pantera.settings.repo.MapRepositories;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.db.DbManager;
import com.auto1.pantera.db.migration.YamlToDbMigrator;
import com.auto1.pantera.vertx.VertxSliceServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.config.MeterFilter;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.VertxOptions;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.micrometer.MicrometerMetricsOptions;
import io.vertx.micrometer.VertxPrometheusOptions;
import io.vertx.micrometer.backends.BackendRegistries;
import io.vertx.reactivex.core.Vertx;
import org.apache.commons.cli.CommandLine;
import org.apache.commons.cli.CommandLineParser;
import org.apache.commons.cli.DefaultParser;
import org.apache.commons.cli.Options;
import org.apache.commons.lang3.tuple.Pair;
import com.auto1.pantera.diagnostics.BlockedThreadDiagnostics;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Vertx server entry point.
 *
 * <p>Multiple distinct error sites in this class — VertxMain is the
 * process boundary and reports every startup / shutdown sub-failure
 * separately so the operator can see which initialisation step
 * actually failed (config load, DB connect, Vertx deploy, scheduler
 * init, etc.). Distinct failure modes — kept separate by design.
 * See audit/aggressive-items.md (Tier 4 B7 duplicate-error bucket).
 *
 * @since 1.0
 */
public final class VertxMain {

    /**
     * Interval of the repository config reload that lets a node converge
     * after a lost repository event.
     */
    private static final long REPO_RELOAD_MS = 30_000L;


    /**
     * Default port to start Pantera Rest API service.
     */
    private static final String DEF_API_PORT = "8086";

    /**
     * Longest wait of the start for a listener that runs as a verticle (the
     * management API, the metrics endpoint) to bind its port. The start fails
     * when the wait runs out.
     */
    static final Duration LISTENER_START_TIMEOUT = Duration.ofMinutes(1);

    /**
     * {@code event.action} of the warning that a configuration asks for HTTP/3.
     */
    private static final String HTTP3_UNAVAILABLE = "http3_unavailable";

    /**
     * Message of the warning that HTTP client settings ask for HTTP/3.
     */
    private static final String HTTP3_CLIENT_UNAVAILABLE =
        "HTTP/3 is not available in this version; outbound requests use HTTP/1.1";

    /**
     * {@code event.reason} of a repository asking for HTTP/3 that is not
     * started because something else claims its port.
     */
    private static final String HTTP3_PORT_SHARED = "http3_port_shared";

    /**
     * Config file path.
     */
    private final Path config;

    /**
     * Server port.
     */
    private final int port;

    /**
     * Servers.
     */
    private final List<VertxSliceServer> servers;
    private QuartzService quartz;

    /**
     * Settings instance - must be closed on shutdown.
     */
    private Settings settings;

    /**
     * Config watch service for hot reload.
     */
    private com.auto1.pantera.settings.ConfigWatchService configWatch;

    /**
     * Vertx-periodic cooldown cleanup fallback. Only started when pg_cron
     * is absent or its cleanup job is not scheduled. Nullable.
     */
    private CooldownCleanupFallback cooldownCleanupFallback;

    /**
     * Vert.x instance - must be closed on shutdown to release event loops and worker threads.
     */
    private Vertx vertx;

    /**
     * Runtime settings cache (LISTEN/NOTIFY-driven snapshot of pantera_settings).
     * Null when no DataSource is configured (DB-less boot, tests).
     */
    private com.auto1.pantera.settings.runtime.RuntimeSettingsCache settingsCache;
    // M2 (analysis/plan/v1/PLAN.md): the prefetch subsystem fields
    // (prefetchCoordinator, prefetchDispatcher, prefetchMetrics) are
    // removed alongside the package. Hook surfaces (onCacheWrite,
    // ProxyCacheWriter.onWrite) remain in place as NO_OP for future
    // observed-coordinate prewarming.

    /**
     * Ctor.
     *
     * @param config Config file path.
     * @param port HTTP port
     */
    public VertxMain(final Path config, final int port) {
        this.config = config;
        this.port = port;
        this.servers = java.util.Collections.synchronizedList(new ArrayList<>(0));
    }

    /**
     * Starts the server. Any failure before the main port listens fails the
     * start, and so does a port that cannot be bound or does not listen in
     * time: the main port, the dedicated port of a repository, the API and the
     * metrics endpoint ({@link ListenerFailure}). Any other failure after the
     * main port listens is logged, and the server keeps serving.
     *
     * @param apiPort Port to run Rest API service on
     * @return Port the servers listening on.
     * @throws IOException In case of error reading settings.
     * @throws ListenerFailure When a port cannot be bound or does not listen in time
     */
    public int start(final int apiPort) throws IOException {
        org.slf4j.MDC.put(
            com.auto1.pantera.http.log.EcsMdc.TRACE_ID,
            com.auto1.pantera.http.trace.SpanContext.generateHex16()
        );
        org.slf4j.MDC.put(
            com.auto1.pantera.http.log.EcsMdc.SPAN_ID,
            com.auto1.pantera.http.trace.SpanContext.generateHex16()
        );
        // RCA-5 (v2.2.0): Vert.x writes a per-process cache dir
        // (vertx.cacheDirBase) on every boot and never cleans up siblings
        // from prior boots. Production was carrying 11k+ orphan tmp-<uuid>
        // directories (4 GB) which slowed FileStorage I/O and bloated the
        // /var/pantera/cache mount. Sweep any tmp-* dir older than 1 hour
        // before Vert.x boots so the only live one will be ours.
        cleanupStaleVertxTmpDirs();
        // Pre-parse YAML to detect DB configuration for Quartz JDBC clustering
        final com.amihaiemil.eoyaml.YamlMapping yamlContent =
            com.amihaiemil.eoyaml.Yaml.createYamlInput(this.config.toFile()).readYamlMapping();
        final com.amihaiemil.eoyaml.YamlMapping meta = yamlContent.yamlMapping("meta");
        final Optional<javax.sql.DataSource> sharedDs;
        final Optional<javax.sql.DataSource> writeDs;
        if (meta != null && meta.yamlMapping("artifacts_database") != null) {
            final com.auto1.pantera.db.ArtifactDbFactory dbFactory =
                new com.auto1.pantera.db.ArtifactDbFactory(meta, "artifacts");
            final javax.sql.DataSource ds = dbFactory.initialize();
            sharedDs = Optional.of(ds);
            writeDs = Optional.of(dbFactory.initializeWritePool());
            DbManager.migrate(ds);
            // Resolve repos and security dirs from YAML config, not relative to config file.
            // pantera.yml may be mounted at /etc/pantera/ while data lives at /var/pantera/.
            final Path configDir = this.config.toAbsolutePath().getParent();
            final com.amihaiemil.eoyaml.YamlMapping storageYaml = meta.yamlMapping("storage");
            final Path reposDir = storageYaml != null && storageYaml.string("path") != null
                ? Path.of(storageYaml.string("path"))
                : configDir.resolve("repo");
            final com.amihaiemil.eoyaml.YamlMapping policyYaml = meta.yamlMapping("policy");
            final com.amihaiemil.eoyaml.YamlMapping policyStorage =
                policyYaml != null ? policyYaml.yamlMapping("storage") : null;
            final Path securityDir = policyStorage != null && policyStorage.string("path") != null
                ? Path.of(policyStorage.string("path"))
                : configDir.resolve("security");
            new YamlToDbMigrator(
                ds, securityDir, reposDir, this.config.toAbsolutePath()
            ).migrate();
            // Runtime-tunable settings: seed defaults on first boot, then start
            // the LISTEN/NOTIFY-backed cache so PATCHes via the Settings API
            // propagate to all consumers without a server restart. Construction
            // happens here (before any verticle deploys or slice warmup) so
            // future subscribers can reliably resolve the singleton via the
            // boot wiring.
            final com.auto1.pantera.db.dao.SettingsDao settingsDao =
                new com.auto1.pantera.db.dao.SettingsDao(ds);
            new com.auto1.pantera.settings.runtime.SettingsBootstrap(settingsDao)
                .seedIfMissing();
            // NOTE: PgListenNotify holds one Hikari connection indefinitely (the LISTEN
            // connection has to stay open). With pool leak detection enabled
            // (PANTERA_DB_LEAK_DETECTION_MS=5000 by default), Hikari logs a WARN every
            // 5s for this connection. The warning is benign — the listener is doing
            // exactly what it's designed to do — but it's noisy in dev logs.
            // TODO(perf-pack): give PgListenNotify a dedicated DriverManager.getConnection
            // (bypass the pool entirely) to silence the warning. Tracked separately.
            this.settingsCache =
                new com.auto1.pantera.settings.runtime.RuntimeSettingsCache(
                    settingsDao, ds
                );
            this.settingsCache.start();
            quartz = new QuartzService(ds);
            EcsLogger.info("com.auto1.pantera")
                .message("Quartz JDBC clustering enabled with shared DataSource")
                .eventCategory("process")
                .eventAction("quartz_jdbc_init")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else {
            sharedDs = Optional.empty();
            writeDs = Optional.empty();
            quartz = new QuartzService();
        }
        // Keys per scope with trust on first use, and the trusted keys of scope
        // maven that Maven/Gradle signature checks (verifyPgp) read: shared by
        // every node through the database; without one they are kept in memory
        // and a restart forgets them.
        com.auto1.pantera.security.pgp.ScopedKeyrings.install(
            sharedDs.<com.auto1.pantera.security.pgp.ScopedKeyring>map(
                com.auto1.pantera.db.dao.JdbcScopedKeyring::new
            ).orElseGet(com.auto1.pantera.security.pgp.InMemoryScopedKeyring::new)
        );
        this.settings = new SettingsFromPath(this.config).find(sharedDs, writeDs);
        // A change of the PGP keyring made through another node's admin API:
        // forget the cached lookups here too, on a worker, never on the
        // pub/sub thread.
        this.settings.cacheInvalidationPubSub().ifPresent(
            bus -> com.auto1.pantera.api.v1.PgpKeyringSync.subscribe(
                bus, com.auto1.pantera.security.pgp.ScopedKeyrings::active,
                com.auto1.pantera.http.context.HandlerExecutor.get()
            )
        );
        // Apply logging configuration from YAML settings
        if (settings.logging().configured()) {
            settings.logging().apply();
            EcsLogger.info("com.auto1.pantera")
                .message("Applied logging configuration from YAML settings")
                .eventCategory("configuration")
                .eventAction("logging_configure")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
        VertxMain.warnHttp3Client(this.settings.httpClientSettings());



        this.vertx = VertxMain.vertx(settings.metrics());
        final com.auto1.pantera.settings.JwtSettings jwtSettings = settings.jwtSettings();
        final com.auto1.pantera.auth.RsaKeyLoader rsaKeys =
            new com.auto1.pantera.auth.RsaKeyLoader(
                jwtSettings.privateKeyPath().orElseThrow(
                    () -> new IllegalStateException(
                        "JWT private key path not configured. Set meta.jwt.private-key-path."
                    )
                ),
                jwtSettings.publicKeyPath().orElseThrow(
                    () -> new IllegalStateException(
                        "JWT public key path not configured. Set meta.jwt.public-key-path."
                    )
                )
            );
        final Repositories repos;
        if (sharedDs.isPresent()) {
            repos = new DbRepositories(
                sharedDs.get(),
                settings.caches().storagesCache(),
                settings.metrics().storage()
            );
            // The artifact index and the storage address a repository by
            // its immutable key; names are translated at those boundaries.
            com.auto1.pantera.settings.repo.RepoKeys.install((DbRepositories) repos);
            // Repository jobs (purge of deleted repositories, rename
            // follow-up): every node runs them, the database lease decides
            // which node works on which job.
            new com.auto1.pantera.repojob.RepoJobRunner(
                sharedDs.get(),
                new com.auto1.pantera.repojob.RepoStorages(settings.caches().storagesCache())
                    .andThen(com.auto1.pantera.repojob.StoragePurgeStore::new),
                VertxMain.nodeId(),
                com.auto1.pantera.repojob.RepoJobRunner.Timing.standard()
            ).share().start();
        } else {
            repos = new MapRepositories(settings);
        }
        final com.auto1.pantera.db.dao.UserTokenDao userTokenDao = sharedDs
            .map(com.auto1.pantera.db.dao.UserTokenDao::new)
            .orElse(null);
        // Per-request enabled-state gate for the JWT filter. When the
        // security Policy is a CachedDbPolicy (i.e. DB-backed), delegate
        // to its cached isEnabled() method — any user disabled via the
        // admin UI has their sessions and API tokens rejected on the
        // next request, even if the token itself hasn't expired. In
        // non-DB modes we fall back to the always-enabled default.
        final com.auto1.pantera.auth.UserEnabledCheck enabled;
        if (settings.authz().policy()
            instanceof com.auto1.pantera.security.policy.CachedDbPolicy cachedPolicy) {
            enabled = cachedPolicy::isEnabled;
        } else {
            enabled = com.auto1.pantera.auth.UserEnabledCheck.ALWAYS_ENABLED;
        }
        // The same gate refuses the tokens of a user locked after failed
        // logins: an API key, a session and a refresh token alike, from the
        // client address that is locked or from anywhere once the user is
        // locked at every address. The lock is answered from memory
        // (FailedLogins.locked).
        final java.util.Optional<com.auto1.pantera.auth.failedlogins.FailedLogins> failedLogins =
            settings.failedLogins();
        final com.auto1.pantera.auth.UserEnabledCheck enabledCheck =
            new com.auto1.pantera.auth.UserEnabledCheck() {
                @Override
                public boolean isEnabled(final String username) {
                    return enabled.isEnabled(username);
                }

                @Override
                public boolean isLocked(final String username) {
                    // No address: only the lock of every address applies.
                    return failedLogins.map(
                        logins -> logins.policy().lockAllCredentials()
                            && logins.fullyLocked(username)
                    ).orElse(false);
                }

                @Override
                public boolean isLocked(final String username, final String address) {
                    return failedLogins.map(logins -> logins.locked(username, address))
                        .orElse(false);
                }
            };
        // Revocation blocklist — DB-durable and Valkey-accelerated (WS2.1,
        // 2.3.0). The DB row (via RevocationDao, the same table
        // DbRevocationBlocklist uses) is always the source of truth;
        // ValkeyRevocationBlocklist additionally hydrates the full
        // active-revocation set from the DB on boot and broadcasts over
        // CacheInvalidationPubSub (channel type "revocation", real
        // remaining TTL embedded in the payload) for near-instant
        // cross-node fan-out when the cluster infra is present. A Valkey
        // outage degrades it to DB-poll speed — never fail-open — because
        // every isRevoked* check still reconciles against the DB on a
        // throttled interval. DB-polling-only fallback when Valkey/pub-sub
        // isn't configured; disabled only in storage-less test boots.
        final com.auto1.pantera.auth.RevocationBlocklist revocationBlocklist;
        if (settings.valkeyConnection().isPresent()
            && settings.cacheInvalidationPubSub().isPresent()) {
            final com.auto1.pantera.auth.ValkeyRevocationBlocklist valkeyBlocklist =
                new com.auto1.pantera.auth.ValkeyRevocationBlocklist(
                    settings.valkeyConnection().get(),
                    settings.cacheInvalidationPubSub().get(),
                    (int) java.time.Duration.ofHours(2).toSeconds(),
                    sharedDs.map(com.auto1.pantera.db.dao.RevocationDao::new).orElse(null)
                );
            // Boot thread: reload live revocations from Valkey (+ the DB
            // copy) so a restart does not forget them (B47).
            valkeyBlocklist.restore();
            revocationBlocklist = valkeyBlocklist;
            EcsLogger.info("com.auto1.pantera")
                .message("Valkey-backed token revocation blocklist active "
                    + "(DB-durable, cross-node broadcast)")
                .eventCategory("configuration")
                .eventAction("revocation_blocklist_init")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else if (sharedDs.isPresent()) {
            revocationBlocklist = new com.auto1.pantera.auth.DbRevocationBlocklist(
                new com.auto1.pantera.db.dao.RevocationDao(sharedDs.get())
            );
            EcsLogger.info("com.auto1.pantera")
                .message("DB-polling token revocation blocklist active (single-node mode)")
                .eventCategory("configuration")
                .eventAction("revocation_blocklist_init")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else {
            revocationBlocklist = null;
            if (settings.valkeyConnection().isPresent()) {
                EcsLogger.warn("com.auto1.pantera")
                    .message("Valkey is configured but no DataSource is present — "
                        + "revocation blocklist disabled (DB durability requires a DataSource)")
                    .eventCategory("configuration")
                    .eventAction("revocation_blocklist_init")
                    .eventOutcome("failure")
                    .field("log.source", "application")
                    .log();
            }
        }
        // SECURITY (2.2.9, SecOps #40): expose the same revocation /
        // JTI-ownership / enabled-state validators to the reflectively-built
        // jwt-password auth provider so a token used as a Basic password is
        // subjected to the same checks as a Bearer token.
        com.auto1.pantera.auth.TokenRevocationRegistry.instance()
            .install(revocationBlocklist, userTokenDao, enabledCheck);
        // SECURITY (2.2.9, SecOps token-revocation #9): the issuer must read
        // the admin-configured access/refresh TTLs (AuthSettingsDao) — it was
        // wired with null, so the admin API's TTL settings never applied.
        final com.auto1.pantera.db.dao.AuthSettingsDao authSettingsDao = sharedDs
            .map(com.auto1.pantera.db.dao.AuthSettingsDao::new)
            .orElse(null);
        // Cross-node disk-cache invalidation (WS1.5): wire the storage
        // invalidation bus over the same CacheInvalidationPubSub the cluster
        // already uses (its own "storage" channel), BEFORE RepositorySlices
        // constructs any CachedBlobStorage — S3StorageFactory reads the active
        // bus at construction time. Absent Valkey/pub-sub this stays the NOOP
        // bus and cross-node cache coherence falls back to freshness-ttl expiry.
        settings.cacheInvalidationPubSub().ifPresent(pubsub ->
            com.auto1.pantera.asto.blob.StorageInvalidationBusRegistry.install(
                new com.auto1.pantera.cache.PubSubStorageInvalidationBus(pubsub)
            )
        );
        final com.auto1.pantera.auth.JwtTokens jwtTokens = new com.auto1.pantera.auth.JwtTokens(
            rsaKeys.privateKey(), rsaKeys.publicKey(), userTokenDao, authSettingsDao,
            revocationBlocklist, enabledCheck,
            // Rejected API keys go to the sign-in failures report, and count
            // as failed logins of their owners when the policy says so.
            settings.failedLogins()
                .flatMap(com.auto1.pantera.auth.failedlogins.FailedLogins::report)
                .orElse(null),
            settings.failedLogins().orElse(null)
        );
        // Install the circuit-breaker settings loader BEFORE constructing
        // RepositorySlices so the default-constructor activeSupplier()
        // picks up the DB-backed loader rather than pure hardcoded
        // defaults.
        //
        // WS8 fixwave-g (2.3.0): installed UNCONDITIONALLY -- dao is null
        // when sharedDs is absent -- no longer gated behind
        // sharedDs.ifPresent. Each field resolves DB row -> env var ->
        // hardcoded default, and a DB-less boot (a documented, supported
        // mode) must keep resolving PANTERA_CIRCUIT_BREAKER_* exactly as a
        // DB-backed boot with an absent row would. Gating this behind
        // sharedDs silently dropped every PANTERA_CIRCUIT_BREAKER_* env var
        // for a DB-less deployment -- the same regression already fixed for
        // UpstreamBreakerSettingsLoader and ClientBaseUrlSettingsLoader
        // below.
        com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Same lifecycle for the OUTBOUND http-client breaker settings
        // (upstream_breaker_* keys) — distinct from the group-member
        // breaker above. RepositorySlices hands the supplier to every
        // JettyClientSlices instance it creates.
        //
        // WS8 fixwave-f (2.3.0): installed UNCONDITIONALLY -- dao is null
        // when sharedDs is absent -- not gated behind sharedDs.ifPresent
        // like the group-member breaker above used to be. Each field
        // resolves DB row -> env var -> hardcoded default, and a DB-less
        // boot (a documented, supported mode) must keep resolving
        // PANTERA_UPSTREAM_BREAKER_* exactly as a DB-backed boot with an
        // absent row would. Gating this behind sharedDs would silently
        // drop every PANTERA_UPSTREAM_BREAKER_* env var for a DB-less
        // deployment -- the same regression already fixed for
        // ClientBaseUrlSettingsLoader below.
        com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Tag refresh age of docker-proxy repositories (docker_tag_refresh_seconds):
        // same lifecycle, installed unconditionally so a DB-less boot still
        // resolves PANTERA_DOCKER_TAG_REFRESH_SECONDS. The install reads the
        // value here, on the boot thread, so a docker request never waits for
        // the database.
        com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Metadata paths of file-proxy repositories and the age of their copy
        // that starts a background refresh (file_proxy_metadata_*): same
        // lifecycle, and the loader feeds files-adapter's registry.
        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        if (sharedDs.isPresent()) {
            // auth_settings sends no change notification: each node re-reads
            // the age every 30 s, so a change saved on one node reaches the
            // others within that time. Off the event loop.
            this.vertx.getDelegate().setPeriodic(
                java.time.Duration.ofSeconds(30).toMillis(),
                id -> java.util.concurrent.CompletableFuture.runAsync(
                    () -> java.util.Optional.ofNullable(
                        com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.installed()
                    ).ifPresent(
                        com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader::refresh
                    )
                )
            );
            this.vertx.getDelegate().setPeriodic(
                java.time.Duration.ofSeconds(30).toMillis(),
                id -> java.util.concurrent.CompletableFuture.runAsync(
                    () -> java.util.Optional.ofNullable(
                        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.installed()
                    ).ifPresent(
                        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader::refresh
                    )
                )
            );
        }
        // 2.2.9 security policy settings (request-body cap + fs storage
        // roots, outbound egress policy, failed logins): DB row -> env
        // -> default per key, admin-editable at runtime. Installed
        // unconditionally for the same DB-less-boot reason as above; the
        // egress loader also feeds http-client's EgressSettingsRegistry.
        com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        com.auto1.pantera.settings.policy.EgressSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Policy of failed sign-ins ("Failed logins" card): the login delay
        // and the account lock after wrong passwords, the pause after
        // unconfirmed second factors. Read by the sign-in chain on every
        // decision.
        com.auto1.pantera.settings.policy.FailedLoginsSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Policy of the sign-in failures report (on or off, retention).
        com.auto1.pantera.settings.policy.SignInReportSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Where each identity provider takes passwords ("Password
        // sign-in" on the provider cards): read on every login.
        com.auto1.pantera.settings.policy.PasswordSignInSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // WS8 fixwave-c (2.3.0): install the client-base URL derivation
        // settings (trust_forwarded_headers, client_base_host_allowlist)
        // consumed by pantera-core's ClientBaseUrl. install(...) also feeds
        // pantera-core's ClientBaseUrlSettingsRegistry — see that loader's
        // Javadoc for why this crosses the module boundary this way.
        //
        // Installed UNCONDITIONALLY -- dao is null when sharedDs is absent
        // -- not gated behind sharedDs.ifPresent like the breaker loaders
        // above: both keys resolve DB row -> env var -> hardcoded default
        // per field, and a DB-less boot (a documented, supported mode) must
        // keep resolving PANTERA_TRUST_FORWARDED_HEADERS /
        // PANTERA_CLIENT_BASE_HOST_ALLOWLIST exactly as the pre-2.3.0
        // static System.getenv read did. Gating this behind sharedDs would
        // silently drop both env vars for every DB-less deployment.
        com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.install(
            sharedDs.map(ds -> new com.auto1.pantera.db.dao.AuthSettingsDao(ds)).orElse(null)
        );
        // Fail LOUD, not closed: an empty/unset host allowlist is
        // permissive by design (upgrading an existing deployment must not
        // suddenly reject every Host), but that posture is worth an
        // operator's attention at every boot, DB-backed or not.
        if (com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.activeSupplier()
            .get().hostAllowlist().isEmpty()) {
            EcsLogger.warn("com.auto1.pantera")
                .message("client_base_host_allowlist is empty — the Host header is trusted "
                    + "unconditionally to derive client-facing base URLs Pantera emits (e.g. "
                    + "npm dist.tarball) for any repository without an explicit url:. Configure "
                    + "client_base_host_allowlist (PUT /api/v1/admin/client-base-url-settings) "
                    + "or PANTERA_CLIENT_BASE_HOST_ALLOWLIST to restrict which Host values are "
                    + "honoured.")
                .eventCategory("configuration")
                .eventAction("client_base_host_allowlist_permissive")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }
        // WS2.3 (2.3.0): broadcast breaker/bulkhead settings-loader
        // invalidation cross-node. Previously loader.invalidate() (called
        // by AdminAuthHandler after a PUT) only ever updated the receiving
        // node's AtomicReference cache — every peer kept serving stale
        // breaker thresholds until its own restart. Subscribe here, once,
        // for the lifetime of the process; AdminAuthHandler publishes on
        // the same channel after every successful settings write.
        settings.cacheInvalidationPubSub().ifPresent(pubSub -> {
            pubSub.subscribe(
                com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.BROADCAST_CHANNEL,
                key -> {
                    final com.auto1.pantera.circuit.CircuitBreakerSettingsLoader loader =
                        com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.installed();
                    if (loader != null) {
                        loader.invalidate();
                    }
                }
            );
            pubSub.subscribe(
                com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.BROADCAST_CHANNEL,
                key -> {
                    final com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader loader =
                        com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.installed();
                    if (loader != null) {
                        loader.invalidate();
                    }
                }
            );
            pubSub.subscribe(
                com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.BROADCAST_CHANNEL,
                key -> {
                    final com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader loader =
                        com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.installed();
                    if (loader != null) {
                        loader.invalidate();
                    }
                }
            );
        });
        // Install singleton PublishDateRegistry. Each adapter slice now resolves
        // canonical publish dates via RegistryBackedInspector(repoType, registry)
        // instead of HEAD-probing upstream — eliminates the per-cooldown-eval
        // round-trip and gives us a single L1+L2 cache shared across adapters.
        sharedDs.ifPresent(ds -> {
            // Publish-date WebClient: pool sizing comes from the same
            // {@code http_client} block in pantera.yml that the proxy clients
            // use, so operators have a single tuning knob. Default Vert.x
            // maxPoolSize of 5 is far too small under `go get` fanout — a
            // hundreds-of-deps resolution times out at the connection layer
            // ("timeout getting a connection") long before any HTTP body
            // arrives. We also negotiate HTTP/2 via ALPN so a few
            // connections can multiplex many concurrent streams.
            //
            // Concurrency is scaled to a quarter of the proxy-traffic budget
            // because publish-date lookups all hit the SAME upstream host
            // (e.g. proxy.golang.org). Slamming a single registry with the
            // full proxy quota triggers per-IP rate-limits / 429s and blocks.
            // 25% keeps us well below the typical anonymous-bot thresholds.
            final com.auto1.pantera.http.client.HttpClientSettings httpClientSettings =
                this.settings.httpClientSettings();
            final double publishDateConcurrencyFactor = 0.25;
            final int maxPool = Math.max(32, (int) Math.round(
                httpClientSettings.maxConnectionsPerDestination()
                    * publishDateConcurrencyFactor));
            final int idleSec = Math.max(30,
                (int) (httpClientSettings.idleTimeout() / 1_000L));
            final int connectMs = Math.max(1_000,
                (int) httpClientSettings.connectTimeout());
            final io.vertx.ext.web.client.WebClient publishDateClient =
                io.vertx.ext.web.client.WebClient.create(
                    this.vertx.getDelegate(),
                    new io.vertx.ext.web.client.WebClientOptions()
                        // Default UA only matters if a source forgets to set
                        // a per-request one — every PublishDateSource above
                        // overrides this with a native ecosystem UA so
                        // upstream registries see e.g. "Go-http-client/1.1"
                        // or "npm/10.5..." rather than a Pantera-branded
                        // identity that gets per-UA-rate-limited at scale.
                        .setUserAgent(com.auto1.pantera.http.EcosystemUserAgents.GO)
                        .setConnectTimeout(connectMs)
                        .setIdleTimeout(idleSec)
                        .setKeepAlive(true)
                        .setMaxPoolSize(maxPool)
                        .setHttp2MaxPoolSize(Math.max(4, maxPool / 8))
                        .setHttp2MultiplexingLimit(100)
                        .setProtocolVersion(io.vertx.core.http.HttpVersion.HTTP_2)
                        .setUseAlpn(true)
                );
            // MavenHeadSource fires a HEAD against Maven Central whenever the
            // publish-date L1+L2 cache misses for an (artifact, version)
            // pair. Every successful cache write enqueues a publish_date row
            // sourced from the response Last-Modified — so steady-state the
            // head-fallback rarely fires. The remaining window is the very
            // first fetch of a brand-new (artifact, version) pair: a HEAD
            // per first-asker. Without it the first asker of a
            // freshly-published version downloads the bytes before the
            // cooldown evaluator catches it on the next request — so the
            // default is ON. Operators with extreme cold-walk concerns can
            // disable via PANTERA_PUBLISH_DATE_HEAD_FALLBACK_ENABLED=false.
            final boolean headFallbackEnabled = com.auto1.pantera.http.misc.ConfigDefaults
                .getBoolean("PANTERA_PUBLISH_DATE_HEAD_FALLBACK_ENABLED", true);
            final java.util.Map<String, com.auto1.pantera.publishdate.PublishDateSource>
                publishSources = new java.util.HashMap<>();
            if (headFallbackEnabled) {
                final com.auto1.pantera.publishdate.sources.MavenHeadSource mavenHead =
                    new com.auto1.pantera.publishdate.sources.MavenHeadSource(publishDateClient);
                final com.auto1.pantera.publishdate.sources.JFrogStorageApiSource jfrogFallback =
                    new com.auto1.pantera.publishdate.sources.JFrogStorageApiSource(
                        publishDateClient,
                        "https://groovy.jfrog.io/artifactory",
                        "plugins-release"
                    );
                final com.auto1.pantera.publishdate.PublishDateSource mavenSource =
                    new com.auto1.pantera.publishdate.sources.ChainedPublishDateSource(
                        mavenHead, jfrogFallback
                    );
                publishSources.put("maven", mavenSource);
                publishSources.put("maven-proxy", mavenSource);
                publishSources.put("gradle", mavenSource);
                publishSources.put("gradle-proxy", mavenSource);
            }
            final com.auto1.pantera.publishdate.sources.GoProxySource goSource =
                new com.auto1.pantera.publishdate.sources.GoProxySource(publishDateClient);
            publishSources.put("go", goSource);
            publishSources.put("go-proxy", goSource);
            EcsLogger.info("com.auto1.pantera.publishdate")
                .message("Publish-date sources configured head_fallback_enabled=" + headFallbackEnabled
                    + " registered=" + String.join(",", publishSources.keySet()))
                .eventCategory("configuration")
                .eventAction("publish_date_init")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
            final com.auto1.pantera.publishdate.DbPublishDateRegistry publishDates =
                new com.auto1.pantera.publishdate.DbPublishDateRegistry(
                    ds, publishSources
                );
            com.auto1.pantera.publishdate.PublishDateRegistries.installDefault(publishDates);
            // Track 5 Phase 3B: register a header-based publish-date
            // extractor for every proxy repo-type. All major upstream
            // registries (Maven Central, npm registry, pypi
            // files.pythonhosted.org, proxy.golang.org, packagist dist URLs,
            // rubygems.org) emit an RFC 1123 Last-Modified header on
            // artifact GETs, so a single parser handles them all. Adapters
            // for ecosystems whose publish date lives in the response
            // BODY rather than headers (docker manifests, nuget catalog,
            // hex registry) need their own body-aware extractor; for now
            // they fall through to the registry's NO_OP which simply
            // skips the populate step (the DB consumer's
            // System.currentTimeMillis() fallback applies).
            final com.auto1.pantera.publishdate.PublishDateExtractor lastModified =
                (headers, name, version) -> {
                    try {
                        return java.util.stream.StreamSupport.stream(
                                headers.spliterator(), false
                            )
                            .filter(h -> "Last-Modified".equalsIgnoreCase(h.getKey()))
                            .findFirst()
                            .map(com.auto1.pantera.http.headers.Header::getValue)
                            .map(val -> java.time.Instant.from(
                                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME
                                    .parse(val)
                            ));
                    } catch (final java.time.format.DateTimeParseException ex) {
                        // EXPECTED: an upstream Last-Modified header that
                        // doesn't match RFC 1123 falls back to the DB
                        // consumer's currentTimeMillis() default — no
                        // diagnostic value in logging every parse miss.
                        return java.util.Optional.empty();
                    }
                };
            final com.auto1.pantera.publishdate.PublishDateExtractors registry =
                com.auto1.pantera.publishdate.PublishDateExtractors.instance();
            registry.register("maven", lastModified);
            registry.register("maven-proxy", lastModified);
            registry.register("gradle", lastModified);
            registry.register("gradle-proxy", lastModified);
            registry.register("npm", lastModified);
            registry.register("npm-proxy", lastModified);
            registry.register("pypi", lastModified);
            registry.register("pypi-proxy", lastModified);
            registry.register("go", lastModified);
            registry.register("go-proxy", lastModified);
            registry.register("composer", lastModified);
            registry.register("composer-proxy", lastModified);
            registry.register("php", lastModified);
            registry.register("php-proxy", lastModified);
            registry.register("gem", lastModified);
            registry.register("gem-proxy", lastModified);
        });
        final RepositorySlices slices = new RepositorySlices(
            settings, repos, jwtTokens,
            com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.activeSupplier()
        );
        // Hot-reload bulkhead tuning: any http_client.bulkhead.* settings
        // change drops the per-repo bulkheads so the next acquire rebuilds
        // with the new permit count / target latency / etc.
        if (this.settingsCache != null) {
            slices.setBulkheadTuningSupplier(this.settingsCache::bulkheadTuning);
            this.settingsCache.addListener("http_client.bulkhead.", changedKey -> {
                EcsLogger.info("com.auto1.pantera")
                    .message("http_client.bulkhead.* setting changed; invalidating per-repo bulkheads key=" + changedKey)
                    .eventCategory("configuration")
                    .eventAction("http_client_settings_change")
                    .field("log.source", "application")
                    .log();
                slices.invalidateBulkheads();
            });
            // Filtered-metadata envelopes are keyed by (repoType, repoName,
            // packageName) and have no built-in dependency on the active
            // cooldown policy. When admins toggle enabled / change
            // minimum_allowed_age / add a repo override, the cached
            // envelopes keep serving versions whose block decisions are
            // stale — for up to the L2 12 h TTL across a restart, because
            // L1 re-hydrates from L2. Drop both layers on every cooldown
            // settings write so the next metadata fetch re-runs the filter
            // with the new policy. PUT /api/v1/settings/cooldown only
            // persists to the DB and never touches the in-memory
            // CooldownSettings snapshot, so re-run the full DB→memory
            // reload first — otherwise the cleared cache re-hydrates
            // against the boot-time policy and the new settings stay
            // invisible until the next process start.
            this.settingsCache.addListener("cooldown", changedKey -> {
                EcsLogger.info("com.auto1.pantera.cooldown")
                    .message("cooldown setting changed; reloading CooldownSettings from DB + clearing filtered-metadata envelopes (L1+L2) key=" + changedKey)
                    .eventCategory("configuration")
                    .eventAction("cooldown_settings_change")
                    .field("log.source", "application")
                    .log();
                sharedDs.ifPresent(ds ->
                    com.auto1.pantera.cooldown.CooldownSupport
                        .loadDbCooldownSettings(settings.cooldown(), ds)
                );
                // The stored blocks were made under the earlier settings:
                // bring them in line with the ones just loaded. The cooldown
                // settings API does so itself before it answers; this covers
                // a save through the generic settings API and is a no-op
                // after either on every other node.
                sharedDs.ifPresent(ds ->
                    com.auto1.pantera.cooldown.CooldownSupport
                        .alignAfterSettingsChange(slices.cooldownService(), ds)
                );
                slices.cooldownMetadataService().clearAll();
                settings.cacheInvalidationPubSub().ifPresent(bus ->
                    bus.publishAll("cooldown-envelope")
                );
            });
        }
        // M2 (analysis/plan/v1/PLAN.md): the prefetch subsystem boot wiring
        // is removed. The PrefetchMetrics / PrefetchCircuitBreaker /
        // PrefetchCoordinator / PrefetchDispatcher classes are deleted from
        // pantera-main/.../prefetch/. CacheWriteCallbackRegistry's shared
        // callback (its only consumer was the dispatcher) is left empty;
        // BaseCachedProxySlice.onCacheWrite and ProxyCacheWriter.onWrite
        // still fire as NO_OPs so a future observed-coordinate prewarming
        // (Phase 4c, 2.3.0) can install a callback without redesigning the
        // hook surface.
        // Cooldown cleanup fallback: if pg_cron is not running the
        // cleanup job, start the Vertx-periodic fallback so expired
        // blocks still get archived and history still gets purged.
        // Requires a DataSource (no DB => no cooldown => no cleanup).
        // RepositorySlices construction above has already called
        // CooldownSupport.create(settings), which runs
        // loadDbCooldownSettings — so settings.cooldown() now reflects
        // the DB-persisted retention/batch values the fallback reads.
        if (sharedDs.isPresent()) {
            final javax.sql.DataSource ds = sharedDs.get();
            final PgCronStatus pgCron = new PgCronStatus(ds);
            if (!pgCron.cleanupJobScheduled()) {
                this.cooldownCleanupFallback = new CooldownCleanupFallback(
                    new CooldownRepository(ds), settings.cooldown()
                );
                this.cooldownCleanupFallback.start(this.vertx.getDelegate());
            } else {
                EcsLogger.info("com.auto1.pantera.cooldown.cleanup")
                    .message("pg_cron cleanup job is scheduled; skipping Vertx fallback")
                    .eventCategory("configuration")
                    .eventAction("cooldown_fallback_skip")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            }
            // Cooldown exemptions: load into the shared CooldownSettings and
            // reload a repository's list when another node announces a change.
            final com.auto1.pantera.cooldown.CooldownExemptionStore exemptions =
                new com.auto1.pantera.cooldown.CooldownExemptionStore(ds, settings.cooldown());
            exemptions.loadAll();
            this.vertx.getDelegate().setPeriodic(
                java.time.Duration.ofMinutes(1).toMillis(),
                id -> java.util.concurrent.CompletableFuture
                    .supplyAsync(exemptions::refresh)
                    .whenComplete((changed, err) -> {
                        if (err != null) {
                            EcsLogger.warn("com.auto1.pantera.cooldown")
                                .message("Periodic cooldown exemption refresh failed")
                                .eventCategory("configuration")
                                .eventAction("cooldown_exemptions_load")
                                .eventOutcome("failure")
                                .error(err)
                                .field("log.source", "application")
                                .log();
                        } else if (changed) {
                            EcsLogger.info("com.auto1.pantera.cooldown")
                                .message("Cooldown exemptions changed in the database; reloaded")
                                .eventCategory("configuration")
                                .eventAction("cooldown_exemptions_load")
                                .eventOutcome("success")
                                .field("log.source", "application")
                                .log();
                        }
                    })
            );
            settings.cacheInvalidationPubSub().ifPresent(bus -> bus.subscribe(
                com.auto1.pantera.cooldown.CooldownExemptionStore.CHANNEL,
                repo -> java.util.concurrent.CompletableFuture
                    .runAsync(() -> exemptions.reload(repo))
                    .whenComplete((ignored, err) -> {
                        if (err != null) {
                            EcsLogger.warn("com.auto1.pantera.cooldown")
                                .message("Failed to reload cooldown exemptions announced by another node")
                                .eventCategory("configuration")
                                .eventAction("cooldown_exemptions_load")
                                .eventOutcome("failure")
                                .field("repository.name", repo)
                                .error(err)
                                .field("log.source", "application")
                                .log();
                        }
                    })
            ));
        }
        if (settings.metrics().http()) {
            try {
                slices.enableJettyMetrics(BackendRegistries.getDefaultNow());
            } catch (final IllegalStateException ex) {
                EcsLogger.warn("com.auto1.pantera")
                    .message("HTTP metrics enabled but MeterRegistry unavailable")
                    .eventCategory("configuration")
                    .eventAction("metrics_configure")
                    .eventOutcome("failure")
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Register HikariCP metrics now that Vert.x/Micrometer is initialized
        if (sharedDs.isPresent()) {
            com.auto1.pantera.db.ArtifactDbFactory.enableMetrics(
                sharedDs.get(), BackendRegistries.getDefaultNow()
            );
        }
        // Ports a repository that asks for HTTP/3 must not take.
        final java.util.Map<String, Integer> listeners =
            VertxMain.ownListeners(this.port, apiPort, settings.metrics());
        // Listen for repository change events to refresh runtime without restart
        this.vertx.getDelegate().eventBus().consumer(
            RepositoryEvents.ADDRESS,
            msg -> {
                try {
                    final String body = String.valueOf(msg.body());
                    final String[] parts = body.split("\\|");
                    if (parts.length >= 2) {
                        final String action = parts[0];
                        final String name = parts[1];
                        if (RepositoryEvents.UPSERT.equals(action)) {
                            repos.refreshAsync().whenComplete(
                                (ignored, err) -> {
                                    if (err != null) {
                                        EcsLogger.error("com.auto1.pantera")
                                            .message("Failed to refresh repositories after UPSERT event")
                                            .eventCategory("web")
                                            .eventAction("event_process")
                                            .eventOutcome("failure")
                                            .error(err)
                                            .field("log.source", "application")
                                            .log();
                                        return;
                                    }
                                    VertxMain.this.vertx.getDelegate().runOnContext(
                                        nothing -> {
                                            slices.invalidateRepo(name);
                                            repos.config(name).ifPresent(
                                                cfg -> {
                                                    VertxMain.warnHttp3(name, cfg);
                                                    cfg.port().ifPresent(
                                                        prt -> VertxMain.http3PortSharedWith(
                                                            name, cfg, listeners, repos.configs()
                                                        ).ifPresentOrElse(
                                                            other -> VertxMain.logHttp3PortShared(
                                                                name, prt, other
                                                            ),
                                                            () -> this.startRepoListener(
                                                                name, prt, slices, settings
                                                            )
                                                        )
                                                    );
                                                }
                                            );
                                        }
                                    );
                                }
                            );
                        } else if (RepositoryEvents.REMOVE.equals(action)) {
                            repos.refreshAsync().whenComplete(
                                (ignored, err) -> {
                                    if (err != null) {
                                        EcsLogger.error("com.auto1.pantera")
                                            .message("Failed to refresh repositories after REMOVE event")
                                            .eventCategory("web")
                                            .eventAction("event_process")
                                            .eventOutcome("failure")
                                            .error(err)
                                            .field("log.source", "application")
                                            .log();
                                        return;
                                    }
                                    VertxMain.this.vertx.getDelegate().runOnContext(
                                        nothing -> {
                                            slices.invalidateRepo(name);
                                            // Unless the name already
                                            // belongs to a new repository.
                                            if (repos.config(name).isEmpty()) {
                                                VertxMain.forgetRepoName(slices, settings, name);
                                            }
                                        }
                                    );
                                }
                            );
                        } else if (RepositoryEvents.MOVE.equals(action) && parts.length >= 3) {
                            final String target = parts[2];
                            repos.refreshAsync().whenComplete(
                                (ignored, err) -> {
                                    if (err != null) {
                                        EcsLogger.error("com.auto1.pantera")
                                            .message("Failed to refresh repositories after MOVE event")
                                            .eventCategory("web")
                                            .eventAction("event_process")
                                            .eventOutcome("failure")
                                            .error(err)
                                            .field("log.source", "application")
                                            .log();
                                        return;
                                    }
                                    VertxMain.this.vertx.getDelegate().runOnContext(
                                        nothing -> {
                                            slices.invalidateRepo(name);
                                            slices.invalidateRepo(target);
                                            // A routable alias keeps the old
                                            // name alive; anything else under
                                            // it is dropped.
                                            if (repos.config(name).isEmpty()) {
                                                VertxMain.forgetRepoName(slices, settings, name);
                                            }
                                        }
                                    );
                                }
                            );
                        }
                    }
                } catch (final Throwable err) {
                    EcsLogger.error("com.auto1.pantera")
                        .message("Failed to process repository event")
                        .eventCategory("web")
                        .eventAction("event_process")
                        .eventOutcome("failure")
                        .error(err)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
        if (repos instanceof DbRepositories dbRepos) {
            // Repository events reach peers over the cluster bus, which may
            // lose a message. Every node also reloads on a timer and drops
            // the state of whatever changed or went away since its last
            // load, so a missed rename or delete is picked up within the
            // interval instead of at the next restart.
            dbRepos.onChange(
                (changed, removed) -> VertxMain.this.vertx.getDelegate().runOnContext(
                    nothing -> {
                        changed.forEach(slices::invalidateRepo);
                        removed.forEach(
                            name -> {
                                slices.invalidateRepo(name);
                                VertxMain.forgetRepoName(slices, settings, name);
                            }
                        );
                    }
                )
            );
            this.vertx.getDelegate().setPeriodic(
                VertxMain.REPO_RELOAD_MS, ignored -> repos.refreshAsync()
            );
        }
        // Warm up all configured repository slices before accepting traffic, so
        // the first request per repo does not block its Vert.x event-loop thread
        // on SharedClient.startFuture.join() during Jetty client initialisation.
        slices.warmUp(java.time.Duration.ofSeconds(30));
        final int main;
        try {
            main = this.listenOn(
                new MainSlice(settings, slices),
                this.port,
                this.vertx,
                settings.metrics(),
                settings.httpServerRequestTimeout(),
                settings.proxyProtocol()
            );
        } catch (final RuntimeException err) {
            throw VertxMain.startFailure(
                String.format("Pantera failed to start on port %d", this.port), this.port, err
            );
        }
        EcsLogger.info("com.auto1.pantera")
            .message("Pantera was started on port")
            .eventCategory("web")
            .eventAction("server_start")
            .eventOutcome("success")
            .field("url.port", main)
            .field("log.source", "application")
            .log();
        try {
            this.startAfterMainPort(repos, slices, listeners, apiPort, sharedDs, jwtTokens, main);
        } catch (final ListenerFailure err) { // NOPMD AvoidRethrowingException - a port that cannot be bound fails the start; any other failure from here on does not
            throw err;
        } catch (final RuntimeException err) {
            // Before the start waited for its ports, such a failure left the
            // main port serving; it still does, and says so.
            EcsLogger.error("com.auto1.pantera")
                .message(
                    String.format(
                        "Pantera listens on port %d, but its start did not complete; it keeps serving: %s",
                        main, java.util.Objects.toString(err.getMessage(), err.getClass().getName())
                    )
                )
                .eventCategory("process")
                .eventAction("server_start")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
        }
        return main;
    }

    /**
     * Starts what serves besides the main port, once the main port listens: the
     * dedicated ports of the repositories, the API, the metrics endpoint, the
     * scheduler and its crontab, and the watch of the configuration. A port
     * that cannot be bound or does not listen in time fails the start with a
     * {@link ListenerFailure}; the metrics endpoint listens before the
     * scheduler starts.
     *
     * @param repos Repositories
     * @param slices Slices cache
     * @param listeners The server's own listeners, see {@link #ownListeners}
     * @param apiPort Port of the API
     * @param sharedDs Database, if any
     * @param jwtTokens Tokens of the API
     * @param main Port the main server listens on
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private void startAfterMainPort(
        final Repositories repos,
        final RepositorySlices slices,
        final java.util.Map<String, Integer> listeners,
        final int apiPort,
        final Optional<javax.sql.DataSource> sharedDs,
        final com.auto1.pantera.auth.JwtTokens jwtTokens,
        final int main
    ) {
        this.startRepos(this.vertx, settings, repos, this.port, slices, listeners);
        
        // Deploy AsyncApiVerticle with multiple instances for CPU scaling
        // Use 2x CPU cores to handle concurrent API requests efficiently
        final int apiInstances = Runtime.getRuntime().availableProcessors() * 2;
        // Admin cache tools reach the serving side through one shared bundle:
        // repository topology, in-process requests through the live slices
        // (the caller's own credentials, below the client entry point), and
        // read-only breaker state. The hostname is resolved once, here.
        final com.auto1.pantera.api.v1.admin.AdminDiagnostics diagnostics =
            new com.auto1.pantera.api.v1.admin.AdminDiagnostics(
                new com.auto1.pantera.api.v1.admin.RepoTopology.FromRepositories(repos),
                new com.auto1.pantera.api.v1.admin.SliceRepoFetch(
                    name -> slices.slice(new Key.From(name), this.port)
                ),
                new com.auto1.pantera.api.v1.admin.BreakerProbe() {
                    @Override
                    public String memberStatus(final String repo) {
                        return slices.memberBreakerStatus(repo);
                    }

                    @Override
                    public java.util.List<Upstream> upstreams(final String repo) {
                        return slices.upstreamBreakers(repo);
                    }
                },
                new com.auto1.pantera.api.v1.admin.AdminDiagnostics().node()
            );
        final DeploymentOptions deployOpts = new DeploymentOptions()
            .setInstances(apiInstances);
        final List<AsyncApiVerticle> apis = new java.util.concurrent.CopyOnWriteArrayList<>();
        // The start waits for the API to listen, as it waits for the main
        // port: a port that cannot be bound fails the start. Each instance
        // binds; when one fails, the deployment fails. Vert.x rolls back only
        // the failed instance: the others listen until Vert.x closes (stop(),
        // or the shutdown hook when main exits).
        VertxMain.awaitListener(
            "AsyncApiVerticle", apiPort,
            this.vertx.getDelegate().deployVerticle(
                () -> {
                    // Every API instance shares the slices' cooldown stack: a
                    // per-verticle stack made unblocks invisible to the serving path.
                    final AsyncApiVerticle api = new AsyncApiVerticle(
                        settings, apiPort, null, sharedDs.orElse(null), jwtTokens,
                        slices.cooldownService(), slices.cooldownMetadataService(), diagnostics,
                        slices.storageMetaCache()
                    );
                    apis.add(api);
                    return api;
                },
                deployOpts
            ),
            VertxMain.LISTENER_START_TIMEOUT
        );
        EcsLogger.info("com.auto1.pantera.api.v1")
            .message("AsyncApiVerticle started")
            .eventCategory("api")
            .eventAction("server_start")
            .eventOutcome("success")
            .field("url.port", apis.get(0).actualPort())
            .field("url.scheme", apis.get(0).scheme())
            .field("log.source", "application")
            .log();
        EcsLogger.info("com.auto1.pantera.api")
            .message("AsyncApiVerticle deployed with " + apiInstances + " instances")
            .eventCategory("api")
            .eventAction("api_deploy")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();

        // Deploy AsyncMetricsVerticle as worker verticle to handle Prometheus scraping off event loop
        // This prevents the blocking issue where scrape() takes 2-10s and stalls all HTTP requests
        // See: docs/PERFORMANCE_ISSUES_ANALYSIS.md Issue #1
        // It listens before the scheduler starts: a metrics port that cannot be
        // bound fails the start before a scheduler, perhaps a clustered one, runs.
        if (settings.metrics().enabled()) {
            final Optional<Pair<String, Integer>> metricsEndpoint = settings.metrics().endpointAndPort();
            if (metricsEndpoint.isPresent()) {
                final int metricsPort = metricsEndpoint.get().getValue();
                final String metricsPath = metricsEndpoint.get().getKey();
                final long metricsCacheTtlMs = 10_000L; // 10 second cache TTL as requested
                final Optional<MeterRegistry> registry =
                    VertxMain.metricsRegistry(settings, metricsPort);
                if (registry.isPresent()) {
                    final MeterRegistry metricsRegistry = registry.get();
                    final DeploymentOptions metricsOpts = new DeploymentOptions()
                        .setWorker(true)
                        .setWorkerPoolName("metrics-scraper")
                        .setWorkerPoolSize(2);

                    // The start waits for the metrics endpoint to listen, as for
                    // the API: a port that cannot be bound fails the start.
                    VertxMain.awaitListener(
                        "AsyncMetricsVerticle", metricsPort,
                        this.vertx.getDelegate().deployVerticle(
                            () -> new com.auto1.pantera.metrics.AsyncMetricsVerticle(
                                metricsRegistry, metricsPort, metricsPath, metricsCacheTtlMs
                            ),
                            metricsOpts
                        ),
                        VertxMain.LISTENER_START_TIMEOUT
                    );
                    EcsLogger.info("com.auto1.pantera.metrics")
                        .message(String.format("AsyncMetricsVerticle deployed as worker verticle with cache TTL %dms", metricsCacheTtlMs))
                        .eventCategory("process")
                        .eventAction("metrics_verticle_deploy")
                        .eventOutcome("success")
                        .field("destination.port", metricsPort)
                        .field("url.path", metricsPath)
                        .field("log.source", "application")
                        .log();
                }
            }
        }

        quartz.start();
        new ScriptScheduler(quartz).loadCrontab(settings, repos);

        // JIT warmup: fire lightweight requests through group code paths so the
        // first real client request doesn't pay ~140ms JIT compilation penalty.
        // Runs on a daemon thread to avoid blocking startup.
        final int warmupPort = main;
        final Thread warmupThread = new Thread(() -> {
            try {
                Thread.sleep(2000); // wait for server to fully bind
                final java.net.http.HttpClient hc = java.net.http.HttpClient.newBuilder()
                    .connectTimeout(java.time.Duration.ofSeconds(3)).build();
                // Hit each group repo once to JIT-compile GroupResolver + index lookup
                for (final com.auto1.pantera.settings.repo.RepoConfig cfg : repos.configs()) {
                    if (cfg.type().endsWith("-group")) {
                        try {
                            final java.net.http.HttpRequest req = java.net.http.HttpRequest.newBuilder()
                                .uri(java.net.URI.create(
                                    String.format("http://localhost:%d/%s/", warmupPort, cfg.name())))
                                .timeout(java.time.Duration.ofSeconds(5))
                                .GET().build();
                            hc.send(req, java.net.http.HttpResponse.BodyHandlers.discarding());
                        } catch (final Exception ignored) {
                            // EXPECTED: JIT warmup failure is non-fatal —
                            // it just means the first real request pays
                            // the JIT cost, which is a performance hint,
                            // not a correctness issue.
                        }
                    }
                }
                EcsLogger.info("com.auto1.pantera")
                    .message("JIT warmup complete for group repositories")
                    .eventCategory("web")
                    .eventAction("jit_warmup")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception ignored) {
                // EXPECTED: outer warmup failure is non-fatal — see
                // inner catch comment above. The success log inside
                // the try ran (or didn't) and that's all we need.
            }
        }, "pantera-jit-warmup");
        warmupThread.setDaemon(true);
        warmupThread.start();

        // Start config watch service for hot reload
        try {
            this.configWatch = new com.auto1.pantera.settings.ConfigWatchService(
                this.config, settings.prefixes()
            );
            this.configWatch.start();
            EcsLogger.info("com.auto1.pantera")
                .message("Config watch service started for hot reload")
                .eventCategory("configuration")
                .eventAction("config_watch_start")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } catch (final IOException | RuntimeException ex) {
            EcsLogger.error("com.auto1.pantera")
                .message("Failed to start config watch service")
                .eventCategory("configuration")
                .eventAction("config_watch_start")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
        }
    }

    public void stop() {
        EcsLogger.info("com.auto1.pantera")
            .message("Stopping Pantera and cleaning up resources")
            .eventCategory("web")
            .eventAction("server_stop")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
        // 1. Stop HTTP/1.1+2 servers
        this.servers.forEach(s -> {
            try {
                s.stop();
                EcsLogger.info("com.auto1.pantera")
                    .message("Pantera's server on port was stopped")
                    .eventCategory("web")
                    .eventAction("server_stop")
                    .eventOutcome("success")
                    .field("destination.port", s.port())
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to stop server")
                    .eventCategory("web")
                    .eventAction("server_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        });
        // 2. Stop QuartzService
        if (quartz != null) {
            try {
                quartz.stop();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to stop QuartzService")
                    .eventCategory("web")
                    .eventAction("quartz_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // 2'. Stop the repository job runner and give back the job in
        //     progress, while the database is still there.
        com.auto1.pantera.repojob.RepoJobRunner.shared().ifPresent(
            runner -> {
                try {
                    runner.close();
                    EcsLogger.info("com.auto1.pantera.repojob")
                        .message("Repository job runner stopped")
                        .eventCategory("process")
                        .eventAction("repo_job_runner_stop")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                } catch (final RuntimeException ex) {
                    EcsLogger.error("com.auto1.pantera.repojob")
                        .message("Failed to stop the repository job runner")
                        .eventCategory("process")
                        .eventAction("repo_job_runner_stop")
                        .eventOutcome("failure")
                        .error(ex)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
        // 2a. Clear any cache-write callback the registry is still holding.
        //     The prefetch subsystem that owned this slot was deleted in M2;
        //     keeping the clear() so a future callback (Phase 4c, 2.3.0
        //     observed-coordinate prewarming) can install one without us
        //     leaking it across restarts.
        com.auto1.pantera.http.cache.CacheWriteCallbackRegistry.instance().clear();
        // 2b. Stop RuntimeSettingsCache (releases LISTEN connection + poller).
        //     Must run before settings.close() / DataSource shutdown so the
        //     listener thread can return its connection to the pool cleanly.
        if (this.settingsCache != null) {
            try {
                this.settingsCache.stop();
                EcsLogger.info("com.auto1.pantera.settings.runtime")
                    .message("RuntimeSettingsCache stopped")
                    .eventCategory("web")
                    .eventAction("settings_cache_stop")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings.runtime")
                    .message("Failed to stop RuntimeSettingsCache")
                    .eventCategory("web")
                    .eventAction("settings_cache_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // 3. Stop ConfigWatchService
        if (this.configWatch != null) {
            try {
                this.configWatch.close();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to close ConfigWatchService")
                    .eventCategory("web")
                    .eventAction("config_watch_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // 4. Shutdown BlockedThreadDiagnostics
        try {
            BlockedThreadDiagnostics.shutdownInstance();
            EcsLogger.info("com.auto1.pantera")
                .message("BlockedThreadDiagnostics shut down")
                .eventCategory("web")
                .eventAction("diagnostics_shutdown")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } catch (final Exception e) {
            EcsLogger.error("com.auto1.pantera")
                .message("Failed to shutdown BlockedThreadDiagnostics")
                .eventCategory("web")
                .eventAction("diagnostics_shutdown")
                .eventOutcome("failure")
                .error(e)
                .field("log.source", "application")
                .log();
        }
        // 5. Close settings (releases storage resources, S3AsyncClient, etc.)
        if (this.settings != null) {
            try {
                this.settings.close();
                EcsLogger.info("com.auto1.pantera")
                    .message("Settings and storage resources closed successfully")
                    .eventCategory("web")
                    .eventAction("resource_cleanup")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to close settings")
                    .eventCategory("web")
                    .eventAction("resource_cleanup")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // 6. The storage executor pools belong to the process, not to this
        //    server: main()'s shutdown hook drains them after stop(). A
        //    server stopped and another started in one JVM (tests, embedding)
        //    keeps working.
        // 6b. Cancel cooldown cleanup fallback timers (must run before
        //     Vert.x close so the timer ids can still be cancelled).
        if (this.cooldownCleanupFallback != null) {
            try {
                this.cooldownCleanupFallback.stop(this.vertx.getDelegate());
                EcsLogger.info("com.auto1.pantera.cooldown.cleanup")
                    .message("Cooldown cleanup fallback stopped")
                    .eventCategory("web")
                    .eventAction("cooldown_fallback_stop")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.cooldown.cleanup")
                    .message("Failed to stop cooldown cleanup fallback")
                    .eventCategory("web")
                    .eventAction("cooldown_fallback_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // 7. Close Vert.x instance (LAST - closes event loops and worker threads)
        if (this.vertx != null) {
            try {
                this.vertx.close();
                EcsLogger.info("com.auto1.pantera")
                    .message("Vert.x instance closed")
                    .eventCategory("web")
                    .eventAction("vertx_close")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to close Vert.x instance")
                    .eventCategory("web")
                    .eventAction("vertx_close")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        EcsLogger.info("com.auto1.pantera")
            .message("Pantera shutdown complete")
            .eventCategory("web")
            .eventAction("server_shutdown")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * The entry of a repository on its dedicated port, for HTTP/1.1 and
     * HTTP/2 alike.
     *
     * @param repo Slice of the repository
     * @return Slice the port's listener serves
     */
    static Slice dedicatedPort(final Slice repo) {
        return new InternalHeaderScrubSlice(repo);
    }

    /**
     * Drains the storage executor pools of the process, at its exit.
     */
    private static void shutdownStoragePools() {
        try {
            com.auto1.pantera.http.misc.StorageExecutors.shutdown();
            EcsLogger.info("com.auto1.pantera")
                .message("Storage executor pools shut down")
                .eventCategory("web")
                .eventAction("executor_shutdown")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } catch (final Exception e) {
            EcsLogger.error("com.auto1.pantera")
                .message("Failed to shutdown storage executor pools")
                .eventCategory("web")
                .eventAction("executor_shutdown")
                .eventOutcome("failure")
                .error(e)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Entry point.
     * @param args CLI args
     * @throws Exception If fails
     */
    public static void main(final String... args) throws Exception {
        // Log4j stops logging in a shutdown hook of its own, which runs
        // beside the one below: every record of the shutdown after the
        // first few milliseconds was lost, and with it the evidence of
        // whether the stop finished. Pantera stops the logging itself,
        // last.
        if (System.getProperty("log4j2.shutdownHookEnabled") == null) {
            System.setProperty("log4j2.shutdownHookEnabled", "false");
        }
        final Path config;
        final int port;
        final int defp = 80;
        final Options options = new Options();
        final String popt = "p";
        final String fopt = "f";
        final String apiport = "ap";
        options.addOption(popt, "port", true, "The port to start Pantera on");
        options.addOption(fopt, "config-file", true, "The path to Pantera configuration file");
        options.addOption(apiport, "api-port", true, "The port to start Pantera Rest API on");
        final CommandLineParser parser = new DefaultParser();
        final CommandLine cmd = parser.parse(options, args);
        if (cmd.hasOption(popt)) {
            port = Integer.parseInt(cmd.getOptionValue(popt));
        } else {
            EcsLogger.info("com.auto1.pantera")
                .message("Using default port")
                .eventCategory("configuration")
                .eventAction("port_configure")
                .eventOutcome("success")
                .field("destination.port", defp)
                .field("log.source", "application")
                .log();
            port = defp;
        }
        if (cmd.hasOption(fopt)) {
            config = Path.of(cmd.getOptionValue(fopt));
        } else {
            throw new IllegalStateException("Storage is not configured");
        }
        EcsLogger.info("com.auto1.pantera")
            .message("Used version of Pantera")
            .eventCategory("web")
            .eventAction("server_start")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
        VertxMain.checkFileLimit();
        final VertxMain app = new VertxMain(config, port);

        // Register shutdown hook to ensure proper cleanup on JVM exit
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            EcsLogger.info("com.auto1.pantera")
                .message("Shutdown hook triggered - cleaning up resources")
                .eventCategory("web")
                .eventAction("shutdown_hook")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
            final long started = System.nanoTime();
            try {
                app.stop();
            } finally {
                VertxMain.shutdownStoragePools();
                EcsLogger.info("com.auto1.pantera")
                    .message(
                        "Pantera stopped in "
                            + java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(
                                System.nanoTime() - started
                            ) + " ms"
                    )
                    .eventCategory("process")
                    .eventAction("server_stopped")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                org.apache.logging.log4j.LogManager.shutdown();
            }
        }, "pantera-shutdown-hook"));

        final int api = Integer.parseInt(cmd.getOptionValue(apiport, VertxMain.DEF_API_PORT));
        // Vert.x threads are not daemon threads: a start that only threw left
        // the process running. The exit runs the shutdown hook above, which
        // stops what the start opened.
        try {
            app.start(api);
        } catch (final ListenerFailure err) {
            // The record of the port has the stack trace; this one names the root cause.
            VertxMain.exitRecord(err).errorSummary(VertxMain.rootCause(err)).log();
            System.exit(1); // NOPMD DoNotTerminateVM - a port that cannot be bound ends the process
        } catch (final Throwable err) {
            // Once the main port listens, start() logs a failure that is not a
            // port and returns: this one came before, or is an Error.
            VertxMain.exitRecord(err).error(err).log();
            System.exit(1); // NOPMD DoNotTerminateVM - a failed start ends the process
        }
        EcsLogger.info("com.auto1.pantera")
            .message("Pantera started successfully. Press Ctrl+C to shutdown.")
            .eventCategory("web")
            .eventAction("server_start")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * Start repository servers.
     *
     * @param vertx Vertx instance
     * @param settings Settings.
     * @param port Pantera service main port
     * @param slices Slices cache
     * @param listeners The server's own listeners, see {@link #ownListeners}
     */
    private void startRepos(
        final Vertx vertx,
        final Settings settings,
        final Repositories repos,
        final int port,
        final RepositorySlices slices,
        final java.util.Map<String, Integer> listeners
    ) {
        final java.util.Collection<RepoConfig> all = repos.configs();
        for (final RepoConfig repo : all) {
            try {
                VertxMain.warnHttp3(new ConfigFile(repo.name()).name(), repo);
                final Optional<String> shared = VertxMain.http3PortSharedWith(
                    new ConfigFile(repo.name()).name(), repo, listeners, all
                );
                if (shared.isPresent()) {
                    VertxMain.logHttp3PortShared(
                        new ConfigFile(repo.name()).name(), repo.port().getAsInt(), shared.get()
                    );
                    continue;
                }
                repo.port().ifPresentOrElse(
                    prt -> {
                        final String name = new ConfigFile(repo.name()).name();
                        // Dedicated ports bypass MainSlice's ApiRoutingSlice/SliceByPath
                        // pipeline entirely, so the internal client-base marker scrub
                        // has to be applied here instead (see InternalHeaderScrubSlice).
                        final Slice slice = VertxMain.dedicatedPort(
                            slices.slice(new Key.From(name), prt)
                        );
                        try {
                            this.listenOn(
                                slice,
                                prt,
                                vertx,
                                settings.metrics(),
                                settings.httpServerRequestTimeout(),
                                settings.proxyProtocol()
                            );
                        } catch (final RuntimeException err) {
                            // A dedicated port fails the start as the main port does.
                            throw VertxMain.repoStartFailure(name, prt, err);
                        }
                        EcsLogger.info("com.auto1.pantera")
                            .message("Pantera repo was started on port")
                            .eventCategory("web")
                            .eventAction("repo_start")
                            .eventOutcome("success")
                            .field("repository.name", name)
                            .field("destination.port", prt)
                            .field("log.source", "application")
                            .log();
                    },
                    () -> EcsLogger.info("com.auto1.pantera")
                        .message("Pantera repo was started on port")
                        .eventCategory("web")
                        .eventAction("repo_start")
                        .eventOutcome("success")
                        .field("repository.name", repo.name())
                        .field("destination.port", port)
                        .field("log.source", "application")
                        .log()
                );
            } catch (final IllegalStateException err) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Invalid repo config file")
                    .eventCategory("web")
                    .eventAction("repo_start")
                    .eventOutcome("failure")
                    .field("repository.name", repo.name())
                    .error(err)
                    .log();
            } catch (final PanteraException err) {
                EcsLogger.error("com.auto1.pantera")
                    .message("Failed to start repo")
                    .eventCategory("web")
                    .eventAction("repo_start")
                    .eventOutcome("failure")
                    .field("repository.name", repo.name())
                    .error(err)
                    .field("log.source", "application")
                    .log();
            }
        }
    }

    /**
     * Event bus of the started server, where repository events
     * ({@link RepositoryEvents#ADDRESS}) are delivered.
     *
     * @return Event bus
     */
    io.vertx.core.eventbus.EventBus eventBus() {
        return this.vertx.getDelegate().eventBus();
    }

    /**
     * Start the dedicated-port listener of a repository created or updated at
     * runtime. Binding blocks until the socket is bound and the bind completes
     * on an event loop, so it runs on a worker thread: running it on the
     * event loop that delivered the repository event deadlocked that loop.
     *
     * @param name Repository name
     * @param prt Dedicated port
     * @param slices Slices cache
     * @param settings Settings
     */
    private void startRepoListener(
        final String name,
        final int prt,
        final RepositorySlices slices,
        final Settings settings
    ) {
        VertxMain.startOnWorker(
            this.vertx.getDelegate(), name, prt,
            () -> {
                // Dedicated ports bypass MainSlice's ApiRoutingSlice/SliceByPath
                // pipeline entirely, so the internal client-base marker scrub has
                // to be applied here instead (see InternalHeaderScrubSlice).
                final Slice slice = VertxMain.dedicatedPort(
                    slices.slice(new Key.From(name), prt)
                );
                synchronized (this.servers) {
                    final boolean exists = this.servers.stream()
                        .anyMatch(srv -> srv.port() == prt);
                    if (!exists) {
                        this.listenOn(
                            slice, prt, this.vertx, settings.metrics(),
                            settings.httpServerRequestTimeout(),
                            settings.proxyProtocol()
                        );
                    }
                }
            }
        );
    }

    /**
     * Start the listener of a repository on a worker thread, and record how it went.
     *
     * @param vertx Vert.x
     * @param name Repository name
     * @param prt Dedicated port
     * @param start Starts the listener
     * @return Completes once the outcome is recorded
     */
    static io.vertx.core.Future<Void> startOnWorker(
        final io.vertx.core.Vertx vertx, final String name, final int prt,
        final Runnable start
    ) {
        return vertx.<Void>executeBlocking(
            () -> {
                start.run();
                return null;
            },
            false
        ).andThen(
            res -> {
                if (res.failed()) {
                    EcsLogger.error("com.auto1.pantera")
                        .message("Failed to start the repository listener on its dedicated port")
                        .eventCategory("web")
                        .eventAction("repo_start")
                        .eventOutcome("failure")
                        .field("repository.name", name)
                        .field("destination.port", prt)
                        .error(res.cause())
                        .field("log.source", "application")
                        .log();
                } else {
                    EcsLogger.info("com.auto1.pantera")
                        .message("Pantera repo was started on port")
                        .eventCategory("web")
                        .eventAction("repo_start")
                        .eventOutcome("success")
                        .field("repository.name", name)
                        .field("destination.port", prt)
                        .field("log.source", "application")
                        .log();
                }
            }
        );
    }

    /**
     * Waits, at most {@code timeout}, until a listener deployed as a verticle
     * listens on its port: the start waits for it as it waits for the bind of
     * the main port. A deployment that fails, or that is not done in time,
     * fails the start with one {@code ERROR} that names the verticle and the
     * port. The caller stops what the start opened ({@link #stop()}; for the
     * process, {@link #main} exits and its shutdown hook stops it).
     *
     * @param verticle Name of the verticle, for the log and the failure
     * @param port Port the verticle listens on
     * @param deployment Its deployment, done once every instance listens
     * @param timeout Longest wait
     * @return Deployment id
     * @throws ListenerFailure When the deployment failed or the wait ran out
     * @throws IllegalStateException When called on a Vert.x event-loop thread
     */
    static String awaitListener(
        final String verticle, final int port,
        final io.vertx.core.Future<String> deployment, final Duration timeout
    ) {
        if (io.vertx.core.Context.isOnEventLoopThread()) {
            // The deployment completes on an event loop: waiting on one could
            // block the very loop it needs until the wait runs out.
            throw new IllegalStateException(
                String.format(
                    "The start waits for %s to listen on port %d and must not run on a"
                        + " Vert.x event-loop thread",
                    verticle, port
                )
            );
        }
        try {
            return deployment.toCompletionStage().toCompletableFuture()
                .get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (final java.util.concurrent.ExecutionException err) {
            throw VertxMain.startFailure(
                String.format("%s failed to start on port %d", verticle, port), port, err
            );
        } catch (final java.util.concurrent.TimeoutException err) {
            throw VertxMain.startFailure(
                String.format(
                    "%s did not listen on port %d within %d s", verticle, port,
                    timeout.toSeconds()
                ),
                port, err
            );
        } catch (final InterruptedException err) {
            Thread.currentThread().interrupt();
            throw VertxMain.startFailure(
                String.format("The start was interrupted while %s bound port %d", verticle, port),
                port, err
            );
        }
    }

    /**
     * Logs a listener that could not start and gives the failure of the start.
     *
     * @param message What failed, naming the port
     * @param port Port
     * @param cause Cause
     * @return Failure to throw, with the cause kept
     */
    private static ListenerFailure startFailure(
        final String message, final int port, final Throwable cause
    ) {
        EcsLogger.error("com.auto1.pantera")
            .message(message)
            .eventCategory("web")
            .eventAction("server_start")
            .eventOutcome("failure")
            .field("url.port", port)
            .error(VertxMain.rootCause(cause))
            .field("log.source", "application")
            .log();
        return new ListenerFailure(message, port, cause);
    }

    /**
     * Logs a repository whose dedicated port could not be bound at the start
     * and gives the failure of the start.
     *
     * @param name Repository name
     * @param port Its dedicated port
     * @param cause Cause
     * @return Failure to throw, with the cause kept
     */
    private static ListenerFailure repoStartFailure(
        final String name, final int port, final Throwable cause
    ) {
        final String message = String.format(
            "Repository %s failed to start on its port %d", name, port
        );
        EcsLogger.error("com.auto1.pantera")
            .message(message)
            .eventCategory("web")
            .eventAction("repo_start")
            .eventOutcome("failure")
            .field("repository.name", name)
            .field("destination.port", port)
            .error(VertxMain.rootCause(cause))
            .field("log.source", "application")
            .log();
        return new ListenerFailure(message, port, cause);
    }

    /**
     * The deepest cause of a failure: the failed bind under the wrappers of a
     * blocking listen or of a deployment.
     *
     * @param err Failure
     * @return Its root cause, itself when it has none
     */
    static Throwable rootCause(final Throwable err) {
        Throwable cur = err;
        // getCause() is null for a throwable that is its own cause.
        for (int depth = 0; depth < 16 && cur.getCause() != null; depth++) {
            cur = cur.getCause();
        }
        return cur;
    }

    /**
     * The record of a process that exits because its start failed, without its error.
     *
     * @param err Failure of the start
     * @return Record to complete with the error and log
     */
    private static EcsLogger exitRecord(final Throwable err) {
        return EcsLogger.error("com.auto1.pantera")
            .message(
                "Pantera did not start and exits with status 1: "
                    + java.util.Objects.toString(err.getMessage(), err.getClass().getName())
            )
            .eventCategory("process")
            .eventAction("server_start")
            .eventOutcome("failure")
            .field("log.source", "application");
    }

    /**
     * The registry the metrics endpoint serves, with the storage executors
     * and the event queue registered on it. A failure here is not a port: it
     * is logged, the metrics endpoint does not start, and Pantera keeps
     * serving, as it did before the start waited for its ports.
     *
     * @param settings Settings
     * @param port Port of the metrics endpoint
     * @return Registry, empty when it could not be set up
     */
    static Optional<MeterRegistry> metricsRegistry(
        final Settings settings, final int port
    ) {
        try {
            final MeterRegistry registry = BackendRegistries.getDefaultNow();
            StorageExecutors.registerMetrics(registry);
            settings.artifactMetadata().ifPresent(
                evtQueues -> io.micrometer.core.instrument.Gauge.builder(
                    "pantera.events.queue.size",
                    evtQueues.eventQueue(),
                    java.util.Queue::size
                ).tag("type", "events")
                    .description("Size of the artifact events queue")
                    .register(registry)
            );
            return Optional.of(registry);
        } catch (final RuntimeException err) {
            EcsLogger.error("com.auto1.pantera.metrics")
                .message(
                    String.format(
                        "The metrics registry could not be set up: the metrics endpoint on"
                            + " port %d does not start; Pantera keeps serving",
                        port
                    )
                )
                .eventCategory("process")
                .eventAction("metrics_verticle_deploy")
                .eventOutcome("failure")
                .field("destination.port", port)
                .error(err)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
    }

    /**
     * A listener of the start that could not bind its port or did not listen
     * in time: the main port, the dedicated port of a repository, the API or
     * the metrics endpoint. It fails the start, and {@link #main} exits with
     * status 1. The {@code ERROR} record written where it was raised names the
     * listener, the port and the root cause.
     *
     * @since 2.2.21
     */
    public static final class ListenerFailure extends RuntimeException {

        /**
         * Serial version.
         */
        private static final long serialVersionUID = 1L;

        /**
         * Port that the listener could not bind or did not listen on.
         */
        private final int port;

        /**
         * Ctor.
         *
         * @param message What failed, naming the listener and the port
         * @param port Port
         * @param cause Cause
         */
        ListenerFailure(final String message, final int port, final Throwable cause) {
            super(message, cause);
            this.port = port;
        }

        /**
         * Port that the listener could not bind or did not listen on.
         *
         * @return Port
         */
        public int port() {
            return this.port;
        }
    }

    /**
     * Starts HTTP server listening on specified port.
     *
     * @param slice Slice.
     * @param serverPort Slice server port.
     * @param vertx Vertx instance
     * @param mctx Metrics context
     * @param requestTimeout Maximum time to process a single request
     * @return Port server started to listen on.
     */
    private int listenOn(
        final Slice slice,
        final int serverPort,
        final Vertx vertx,
        final MetricsContext mctx,
        final Duration requestTimeout
    ) {
        return this.listenOn(slice, serverPort, vertx, mctx, requestTimeout, false);
    }

    /**
     * Starts HTTP server listening on specified port.
     *
     * @param slice Slice.
     * @param serverPort Slice server port.
     * @param vertx Vertx instance
     * @param mctx Metrics context
     * @param requestTimeout Maximum time to process a single request
     * @param useProxyProtocol Whether to enable Proxy Protocol v2 (for AWS NLB)
     * @return Port server started to listen on.
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private int listenOn(
        final Slice slice,
        final int serverPort,
        final Vertx vertx,
        final MetricsContext mctx,
        final Duration requestTimeout,
        final boolean useProxyProtocol
    ) {
        final HttpServerOptions opts = new HttpServerOptions()
            .setPort(serverPort)
            .setIdleTimeout(60)
            .setTcpKeepAlive(true)
            .setTcpNoDelay(true)
            .setUseAlpn(true)
            .setHttp2ClearTextEnabled(true)
            .setInitialSettings(
                new io.vertx.core.http.Http2Settings()
                    .setInitialWindowSize(16 * 1024 * 1024)
            )
            .setHttp2ConnectionWindowSize(128 * 1024 * 1024)
            .setCompressionSupported(true)
            // Level 1, as in VertxSliceServer: deflate holds off GC while it runs.
            .setCompressionLevel(1);
        if (useProxyProtocol) {
            opts.setUseProxyProtocol(true);
            EcsLogger.info("com.auto1.pantera")
                .message("Proxy Protocol v2 enabled on port " + serverPort)
                .eventCategory("configuration")
                .eventAction("proxy_protocol_enable")
                .eventOutcome("success")
                .field("destination.port", serverPort)
                .field("log.source", "application")
                .log();
        }
        final VertxSliceServer server = new VertxSliceServer( // NOPMD CloseResource - lifecycle owned by this.servers list (closed on shutdown)
            vertx,
            new BaseSlice(mctx, slice),
            opts,
            requestTimeout,
            com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader.maxRequestBodyBytes()
        );
        this.servers.add(server);
        return server.start();
    }

    /**
     * Warns, at every start of a repository (the first start and each runtime
     * add or reload), when its configuration asks for HTTP/3: its own
     * {@code http3: true}, served over HTTP/1.1 and HTTP/2 instead, and
     * {@code http_client.http3: true}, whose upstream requests use HTTP/1.1.
     * Neither key changes anything else.
     *
     * @param name Repository name
     * @param cfg Repository configuration
     */
    static void warnHttp3(final String name, final RepoConfig cfg) {
        if (cfg.http3Requested()) {
            EcsLogger.warn("com.auto1.pantera")
                .message(
                    String.format(
                        "HTTP/3 is not available in this version; repository %s is served"
                            + " over HTTP/1.1 and HTTP/2 only",
                        name
                    )
                )
                .eventCategory("configuration")
                .eventAction(VertxMain.HTTP3_UNAVAILABLE)
                .eventOutcome("failure")
                .field("repository.name", name)
                .field("log.source", "application")
                .log();
        }
        if (cfg.http3ClientRequested()) {
            EcsLogger.warn("com.auto1.pantera")
                .message(VertxMain.HTTP3_CLIENT_UNAVAILABLE)
                .eventCategory("configuration")
                .eventAction(VertxMain.HTTP3_UNAVAILABLE)
                .eventOutcome("failure")
                .field("repository.name", name)
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Warns once, at start, when the HTTP client settings of {@code pantera.yml}
     * ask for HTTP/3 ({@code meta.http_client.http3: true}): upstream requests
     * use HTTP/1.1.
     *
     * @param settings HTTP client settings
     */
    static void warnHttp3Client(final com.auto1.pantera.http.client.HttpClientSettings settings) {
        if (settings.http3()) {
            EcsLogger.warn("com.auto1.pantera")
                .message(VertxMain.HTTP3_CLIENT_UNAVAILABLE)
                .eventCategory("configuration")
                .eventAction(VertxMain.HTTP3_UNAVAILABLE)
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * The server's own listeners whose port a repository must not take, by
     * what they are: the main port, the API port and, when metrics are
     * served, the metrics port.
     *
     * @param main Main port
     * @param api API port
     * @param metrics Metrics settings
     * @return Ports by listener, in that order
     */
    static java.util.Map<String, Integer> ownListeners(
        final int main, final int api, final MetricsContext metrics
    ) {
        final java.util.Map<String, Integer> res = new java.util.LinkedHashMap<>();
        res.put("the main port", main);
        res.put("the API port", api);
        metrics.endpointAndPort().ifPresent(
            endpoint -> res.putIfAbsent("the metrics port", endpoint.getValue())
        );
        return res;
    }

    /**
     * What else claims the port of a repository that asks for HTTP/3. Up to
     * 2.2.20 that port was a UDP port, so its number could also be the port
     * of a TCP listener; HTTP/3 is not available now and the repository
     * would bind TCP on it. It never takes a port that anything else also
     * claims: one of the server's own listeners or another repository,
     * whether or not that one asks for HTTP/3 too.
     *
     * @param name Repository name
     * @param cfg Repository configuration
     * @param listeners The server's own listeners, see {@link #ownListeners}
     * @param repos Every repository configuration
     * @return What else claims the port: empty when nothing does, the
     *  repository has no port of its own or does not ask for HTTP/3
     */
    static Optional<String> http3PortSharedWith(
        final String name,
        final RepoConfig cfg,
        final java.util.Map<String, Integer> listeners,
        final java.util.Collection<RepoConfig> repos
    ) {
        Optional<String> res = Optional.empty();
        if (cfg.http3Requested()) {
            final java.util.OptionalInt port = VertxMain.portOf(cfg);
            if (port.isPresent()) {
                final int prt = port.getAsInt();
                res = listeners.entrySet().stream()
                    .filter(listener -> listener.getValue() == prt)
                    .map(java.util.Map.Entry::getKey)
                    .findFirst()
                    .or(
                        () -> repos.stream()
                            .filter(other -> !name.equals(new ConfigFile(other.name()).name()))
                            .filter(other -> VertxMain.portOf(other).equals(port))
                            .map(other -> "repository " + new ConfigFile(other.name()).name())
                            .findFirst()
                    );
            }
        }
        return res;
    }

    /**
     * Logs that a repository asking for HTTP/3 is not started because
     * something else claims its port.
     *
     * @param name Repository name
     * @param prt Its port
     * @param other What else claims the port
     */
    static void logHttp3PortShared(final String name, final int prt, final String other) {
        EcsLogger.error("com.auto1.pantera")
            .message(
                String.format(
                    "Repository %s is not started: it asks for HTTP/3, which is not available"
                        + " in this version, and its port %d is also used by %s",
                    name, prt, other
                )
            )
            .eventCategory("web")
            .eventAction("repo_start")
            .eventOutcome("failure")
            .field("event.reason", VertxMain.HTTP3_PORT_SHARED)
            .field("repository.name", name)
            .field("destination.port", prt)
            .field("log.source", "application")
            .log();
    }

    /**
     * Port of a repository, empty when it has none or it cannot be read.
     *
     * @param cfg Repository configuration
     * @return Port
     */
    private static java.util.OptionalInt portOf(final RepoConfig cfg) {
        java.util.OptionalInt res;
        try {
            res = cfg.port();
        } catch (final RuntimeException err) {
            res = java.util.OptionalInt.empty();
        }
        return res;
    }

    /**
     * Identity of this process in repository job leases: the host name and
     * a suffix that changes at every start, so a restarted node never
     * mistakes its predecessor's lease for its own.
     * @return Node id
     */
    private static String nodeId() {
        String host;
        try {
            host = java.net.InetAddress.getLocalHost().getHostName();
        } catch (final java.net.UnknownHostException ex) {
            host = "pantera";
        }
        return String.format(
            "%s-%s", host, java.util.UUID.randomUUID().toString().substring(0, 6)
        );
    }

    /**
     * Drop what this node keeps under a repository name that no longer
     * names a repository: slices, breaker, bulkhead, negative cache, and
     * the proxy metadata jobs and queues.
     * @param slices Repository slices
     * @param settings Settings
     * @param name Former repository name
     */
    private static void forgetRepoName(
        final RepositorySlices slices, final Settings settings, final String name
    ) {
        slices.forgetRepo(name);
        settings.artifactMetadata().ifPresent(
            queues -> queues.stopProxyMetadataProcessing(name)
        );
    }

    /**
     * Obtain and configure Vert.x instance. If vertx metrics are configured,
     * this method enables Micrometer metrics options with Prometheus. Check
     * <a href="https://vertx.io/docs/3.9.13/vertx-micrometer-metrics/java/#_prometheus">docs</a>.
     * @param mctx Metrics context
     * @return Vert.x instance
     */
    static Vertx vertx(final MetricsContext mctx) {
        final Vertx res;
        final Optional<Pair<String, Integer>> endpoint = mctx.endpointAndPort();
        // NOTE: APM registry removed - using Elastic APM Java Agent via -javaagent (safe mode)
        // Micrometer still used for Prometheus metrics
        final MeterRegistry apm = null;
        
        // Initialize blocked thread diagnostics for root cause analysis
        BlockedThreadDiagnostics.initialize();
        
        // Configure Vert.x options for optimal event loop performance
        final int cpuCores = Runtime.getRuntime().availableProcessors();
        final VertxOptions options = new VertxOptions()
            // Event loop pool size: 2x CPU cores for optimal throughput
            .setEventLoopPoolSize(cpuCores * 2)
            // Worker pool size: for blocking operations (BlockingStorage, etc.)
            .setWorkerPoolSize(Math.max(20, cpuCores * 4))
            // Increase blocked thread check interval to 10s to reduce false positives
            // GC pauses and system load spikes can cause spurious warnings at lower intervals
            .setBlockedThreadCheckInterval(10000)
            // Warn if event loop blocked for more than 5 seconds (increased from 2s)
            // This accounts for GC pauses and reduces false positives in production
            .setMaxEventLoopExecuteTime(5000L * 1000000L) // 5 seconds in nanoseconds
            // Warn if worker thread blocked for more than 120 seconds
            .setMaxWorkerExecuteTime(120000L * 1000000L); // 120 seconds in nanoseconds
        
        if (apm != null || endpoint.isPresent()) {
            final MicrometerMetricsOptions micrometer = new MicrometerMetricsOptions()
                .setEnabled(true)
                // JVM meters (class loader, memory, GC, processor, threads)
                // are bound by Vert.x, once, when the `jvm` metric type is on.
                .setJvmMetricsEnabled(mctx.jvm())
                // Add labels for HTTP metrics (method, status code)
                // NOTE: HTTP_PATH label removed to avoid high cardinality
                // Repository-level metrics use pantera_http_requests_total with repo_name label instead
                .addLabels(io.vertx.micrometer.Label.HTTP_METHOD)
                .addLabels(io.vertx.micrometer.Label.HTTP_CODE)
                // Add labels for pool metrics (pool type, pool name)
                .addLabels(io.vertx.micrometer.Label.POOL_TYPE)
                .addLabels(io.vertx.micrometer.Label.POOL_NAME)
                // Add labels for event bus metrics
                .addLabels(io.vertx.micrometer.Label.EB_ADDRESS)
                .addLabels(io.vertx.micrometer.Label.EB_SIDE)
                .addLabels(io.vertx.micrometer.Label.EB_FAILURE);

            if (apm != null) {
                micrometer.setMicrometerRegistry(apm);
            }

            if (endpoint.isPresent()) {
                // CRITICAL FIX: Disable embedded Prometheus server to prevent event loop blocking.
                // The embedded server runs scrape() on the event loop, which can take 2-10s
                // and blocks ALL HTTP requests. Instead, we deploy AsyncMetricsVerticle
                // as a worker verticle that handles scraping off the event loop.
                // See: docs/PERFORMANCE_ISSUES_ANALYSIS.md Issue #1
                micrometer.setPrometheusOptions(
                    new VertxPrometheusOptions().setEnabled(true)
                        .setStartEmbeddedServer(false)  // Disabled - using AsyncMetricsVerticle instead
                );
            }
            // The registry is created and configured BEFORE Vert.x starts:
            // Vert.x registers its pool, HTTP and JVM meters while it boots,
            // and a common tag or MeterFilter added afterwards does not
            // apply to a meter that already exists (Micrometer warns "A
            // MeterFilter is being configured after a Meter has been
            // registered"), so those meters lacked the job tag, the
            // repo/method cardinality caps and the SLO buckets.
            final MeterRegistry registry;
            if (apm == null) {
                registry = new io.micrometer.prometheus.PrometheusMeterRegistry(
                    io.micrometer.prometheus.PrometheusConfig.DEFAULT
                );
                micrometer.setMicrometerRegistry(registry);
            } else {
                registry = apm;
            }
            VertxMain.configureMeters(registry);
            VertxMain.bindProcessMeters(registry);
            options.setMetricsOptions(micrometer);
            res = Vertx.vertx(options);

            // Initialize MicrometerMetrics with the registry
            com.auto1.pantera.metrics.MicrometerMetrics.initialize(registry);

            // Initialize storage metrics recorder
            com.auto1.pantera.metrics.StorageMetricsRecorder.initialize();

            // WS1.6 (spec sect 3.G): install the BlobStore-tier op recorder and
            // the CachedBlobStorage cache-tier gauge binder BEFORE startRepos()
            // constructs any repository storage — mirrors the WS1.5
            // StorageInvalidationBusRegistry.install() ordering requirement
            // (this method runs at VertxMain construction, well before
            // startRepos()). A DB-less/metrics-disabled boot never observes a
            // behaviour change: every recording call above stays guarded by
            // MicrometerMetrics.isInitialized().
            com.auto1.pantera.metrics.BlobStoreMetricsRecorder.initialize();
            com.auto1.pantera.metrics.CachedBlobStorageMetricsBinder.install();

            // The JVM binders are not bound here: Vert.x binds the same five
            // (setJvmMetricsEnabled above), and binding them twice registered
            // every JVM meter a second time.
            if (endpoint.isPresent()) {
                EcsLogger.info("com.auto1.pantera")
                    .message("Micrometer metrics (JVM, Vert.x, Storage, Cache, Repository) enabled on port " + endpoint.get().getValue())
                    .eventCategory("configuration")
                    .eventAction("metrics_configure")
                    .eventOutcome("success")
                    .field("destination.port", endpoint.get().getValue())
                    .field("url.path", endpoint.get().getKey())
                    .field("log.source", "application")
                    .log();
            }
        } else {
            res = Vertx.vertx(options);
        }

        EcsLogger.info("com.auto1.pantera")
            .message("Vert.x configured with " + options.getEventLoopPoolSize() + " event loop threads and " + options.getWorkerPoolSize() + " worker threads")
            .eventCategory("configuration")
            .eventAction("vertx_configure")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();

        return res;
    }

    /**
     * Binds the open and maximum file descriptor meters
     * ({@code process.files.open}, {@code process.files.max}). The JVM
     * binders Vert.x registers do not include them.
     *
     * @param registry Registry
     */
    static void bindProcessMeters(final MeterRegistry registry) {
        new io.micrometer.core.instrument.binder.system.FileDescriptorMetrics()
            .bindTo(registry);
    }

    /**
     * Whether a file descriptor limit is too low for a busy registry.
     *
     * @param max Limit, negative when unknown
     * @return True when the limit is known and below 65536
     */
    static boolean fileLimitLow(final long max) {
        return max > 0 && max < 65_536L;
    }

    /**
     * Reads the file descriptor limit of the process and warns when it is low.
     */
    static void checkFileLimit() {
        long max = -1L;
        if (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
            instanceof com.sun.management.UnixOperatingSystemMXBean) {
            max = ((com.sun.management.UnixOperatingSystemMXBean)
                java.lang.management.ManagementFactory.getOperatingSystemMXBean())
                .getMaxFileDescriptorCount();
        }
        if (VertxMain.fileLimitLow(max)) {
            EcsLogger.warn("com.auto1.pantera")
                .message(
                    String.format(
                        "File descriptor limit is %d, below the recommended 65536; "
                        + "raise nofile in the container definition",
                        max
                    )
                )
                .eventCategory("host")
                .eventAction("file_descriptor_limit_low")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
        }
    }

    /**
     * Common tags, cardinality caps and histogram ladders of the meter
     * registry. Has to run before the first meter is registered.
     *
     * @param registry Registry without meters
     */
    static void configureMeters(final MeterRegistry registry) {
        // Add common tags to all metrics
        registry.config().commonTags("job", "pantera");

        // Add repo_name cardinality control filter (default max 50 distinct repos)
        registry.config().meterFilter(
            new RepoNameMeterFilter(
                ConfigDefaults.getInt("PANTERA_METRICS_MAX_REPOS", 50)
            )
        );

        // The method tag of the HTTP server metrics is whatever token a
        // client sends, credentials or not: keep it to the methods HTTP
        // defines, or a client can grow the registry without bound.
        registry.config().meterFilter(
            new com.auto1.pantera.http.misc.HttpMethodMeterFilter()
        );

        // Histogram buckets for Timer metrics, opt-in via
        // PANTERA_METRICS_PERCENTILES_HISTOGRAM (default: false).
        //
        // Curated SLO ladders instead of percentilesHistogram(true):
        // Micrometer's auto mode emits ~70 buckets per timer series;
        // these ladders emit 16-18 spent where the SLOs live. Two
        // ladders because the timer families measure different things:
        //
        //  - TRANSFER timers span full body streaming — a multi-GB
        //    docker layer to a slow client legitimately runs minutes,
        //    so the ladder extends to 20 min or p99 clamps at the top
        //    bucket and lies.
        //  - CONTROL-PLANE timers (cooldown, phases, cache ops) live
        //    in the 1-500 ms band and get denser low boundaries; 30 s
        //    is already pathological there.
        //
        // Recording cost is bucket-count-insensitive (binary search +
        // one lock-free increment, single ns); the cost axis is series
        // count at scrape/TSDB time (~buckets+1 series per tag combo).
        // Bucket shapes are fixed at meter creation — changing the
        // ladders requires a restart, unlike DB-backed settings.
        if (Boolean.parseBoolean(
            ConfigDefaults.get("PANTERA_METRICS_PERCENTILES_HISTOGRAM", "false")
        )) {
            final java.util.Set<String> transferTimers = java.util.Set.of(
                "pantera.http.request.duration",
                "pantera.repo.request.duration",
                "pantera.proxy.request.duration",
                "pantera.upstream.request.duration",
                "pantera.storage.operation.duration",
                // Blob-store GET/HEAD/PUT/DELETE/LIST calls stream full
                // artifact bodies on GET/PUT, like the other transfer timers.
                "pantera.storage.blobstore.request.duration",
                "vertx.http.server.response.time"
            );
            final double[] transferSlos = slosNanos(
                10, 25, 50, 100, 250, 500, 750,
                1_000, 2_500, 5_000, 10_000, 20_000, 30_000,
                60_000, 120_000, 300_000, 600_000, 1_200_000
            );
            final double[] controlSlos = slosNanos(
                1, 2.5, 5, 10, 25, 50, 75, 100, 250, 500, 750,
                1_000, 2_500, 5_000, 10_000, 30_000
            );
            registry.config().meterFilter(
                new MeterFilter() {
                    @Override
                    public DistributionStatisticConfig configure(
                        final Meter.Id id,
                        final DistributionStatisticConfig config
                    ) {
                        if (id.getType() == Meter.Type.TIMER) {
                            return DistributionStatisticConfig.builder()
                                .serviceLevelObjectives(
                                    transferTimers.contains(id.getName())
                                        ? transferSlos : controlSlos
                                )
                                .build()
                                .merge(config);
                        }
                        return config;
                    }
                }
            );
        }
    }

    /**
     * Sweep orphan Vert.x cache-dir-base entries left by prior boots.
     *
     * <p>Vert.x creates a {@code tmp-<uuid>} working directory under
     * {@code vertx.cacheDirBase} (defaults to {@code java.io.tmpdir}) on
     * every {@code Vertx.vertx()} call, but does not clean up siblings from
     * earlier processes — a fresh dir is created every boot and the old
     * ones accumulate forever. Production was observed with 11 353
     * orphans (4.1 GB). We remove any {@code tmp-*} entry older than 1
     * hour at startup; the current PID's directory will be created later
     * and is safely beyond that age window.
     */
    /**
     * Convert millisecond boundaries to the nanosecond doubles that
     * {@code DistributionStatisticConfig.serviceLevelObjectives} expects
     * for Timer meters.
     *
     * @param millis Boundary values in milliseconds (fractions allowed).
     * @return Boundaries in nanoseconds.
     */
    private static double[] slosNanos(final double... millis) {
        final double[] nanos = new double[millis.length];
        for (int idx = 0; idx < millis.length; idx = idx + 1) {
            nanos[idx] = millis[idx] * 1_000_000.0;
        }
        return nanos;
    }

    private static void cleanupStaleVertxTmpDirs() {
        final String base = System.getProperty("vertx.cacheDirBase",
            System.getProperty("java.io.tmpdir"));
        if (base == null || base.isBlank()) {
            return;
        }
        final Path baseDir = Path.of(base);
        if (!Files.isDirectory(baseDir)) {
            return;
        }
        final long cutoffMillis =
            System.currentTimeMillis() - java.util.concurrent.TimeUnit.HOURS.toMillis(1);
        final long[] counters = {0L, 0L}; // [removed, bytesFreed]
        try (java.util.stream.Stream<Path> stream = Files.list(baseDir)) {
            stream.filter(p -> p.getFileName().toString().startsWith("tmp-"))
                .filter(Files::isDirectory)
                .forEach(dir -> {
                    try {
                        final java.nio.file.attribute.FileTime mtime = Files.getLastModifiedTime(dir);
                        if (mtime.toMillis() > cutoffMillis) {
                            return;
                        }
                        final long[] subtree = {0L};
                        try (java.util.stream.Stream<Path> walk = Files.walk(dir)) {
                            walk.sorted(java.util.Comparator.reverseOrder())
                                .forEach(p -> {
                                    try {
                                        if (Files.isRegularFile(p)) {
                                            subtree[0] += Files.size(p);
                                        }
                                        Files.deleteIfExists(p);
                                    } catch (final IOException ignored) {
                                        // EXPECTED: best-effort per-file
                                        // cleanup — next boot's sweep
                                        // will retry, and the directory
                                        // total still counts what we did.
                                    }
                                });
                        }
                        counters[0]++;
                        counters[1] += subtree[0];
                    } catch (final IOException ignored) {
                        // EXPECTED: skip this directory and continue —
                        // the outer scan logs a WARN if the whole sweep
                        // fails, but a single inaccessible subtree just
                        // gets skipped this pass.
                    }
                });
        } catch (final IOException ex) {
            EcsLogger.warn("com.auto1.pantera")
                .message("Vert.x tmpdir cleanup scan failed: " + ex.getMessage())
                .eventCategory("process")
                .eventAction("vertx_tmpdir_cleanup")
                .eventOutcome("failure")
                .field("file.directory", base)
                .field("log.source", "application")
                .log();
            return;
        }
        if (counters[0] > 0L) {
            EcsLogger.info("com.auto1.pantera")
                .message("Vert.x tmpdir cleanup: removed=" + counters[0]
                    + " freed_bytes=" + counters[1])
                .eventCategory("process")
                .eventAction("vertx_tmpdir_cleanup")
                .eventOutcome("success")
                .field("file.directory", base)
                .field("log.source", "application")
                .log();
        }
    }

}

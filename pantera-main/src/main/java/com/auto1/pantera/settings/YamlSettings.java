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
package com.auto1.pantera.settings;

import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlNode;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.PanteraException;
import com.auto1.pantera.api.ssl.KeyStore;
import com.auto1.pantera.api.ssl.KeyStoreFactory;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.SubStorage;
import com.auto1.pantera.asto.misc.Cleanable;
import com.auto1.pantera.asto.factory.Config;
import com.auto1.pantera.asto.factory.StoragesLoader;
import com.auto1.pantera.auth.AuthFromDb;
import com.auto1.pantera.auth.AuthFromEnv;
import com.auto1.pantera.auth.CachedMustChangePassword;
import com.auto1.pantera.cache.ArtifactIndexCacheConfig;
import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.cache.GlobalCacheConfig;
import com.auto1.pantera.cache.NegativeCacheConfig;
import com.auto1.pantera.cache.PublishingCleanable;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.cache.ValkeyConnection;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.YamlCooldownSettings;
import com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheConfig;
import com.auto1.pantera.db.ArtifactDbFactory;
import com.auto1.pantera.db.DbConsumer;
import com.auto1.pantera.db.dao.UserDao;
import com.auto1.pantera.auth.failedlogins.CountedKeys;
import com.auto1.pantera.auth.failedlogins.DbFailedLoginStore;
import com.auto1.pantera.auth.failedlogins.FailedLoginStore;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.auth.failedlogins.GuardedPasswords;
import com.auto1.pantera.auth.failedlogins.InMemoryFailedLoginStore;
import com.auto1.pantera.auth.failedlogins.LockedOut;
import com.auto1.pantera.http.auth.ApiKeyOnlyAuth;
import com.auto1.pantera.http.auth.AuthLoader;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.scheduling.LocalEventDrainScheduler;
import com.auto1.pantera.scheduling.MetadataEventQueues;
import com.auto1.pantera.settings.cache.PanteraCaches;
import com.auto1.pantera.settings.cache.CachedUsers;
import com.auto1.pantera.settings.policy.FailedLoginsSettingsLoader;
import com.auto1.pantera.settings.cache.GuavaFiltersCache;
import com.auto1.pantera.settings.cache.PublishingFiltersCache;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.LogSanitizer;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.index.ArtifactIndexCache;
import com.auto1.pantera.index.DbArtifactIndex;
import java.util.Locale;

import javax.sql.DataSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import com.auto1.pantera.asto.factory.StorageFactory;
import com.auto1.pantera.asto.factory.StoragesLoader;

/**
 * Settings built from YAML.
 *
 * <p>Multiple distinct error sites — distinct failure modes per
 * config section (auth providers, storage backends, Valkey,
 * cooldown, http-client). Each reports its own initialisation
 * failure so a misconfigured section can be identified by the
 * operator without re-reading the whole stack.
 * See audit/aggressive-items.md (Tier 4 B7 duplicate-error bucket).
 *
 * @since 0.1
 */
public final class YamlSettings implements Settings {

    /**
     * Seconds between two loads of the locked user names.
     */
    private static final long LOCK_REFRESH_SECONDS = 15L;

    /**
     * Seconds between two writes of the sign-in failures report.
     */
    private static final long REPORT_FLUSH_SECONDS = 60L;

    /**
     * Types of the providers that send a password to an identity provider
     * outside Pantera.
     */
    private static final java.util.Set<String> EXTERNAL =
        java.util.Set.of("okta", "keycloak", "github");

    /**
     * Type of the provider that checks API keys.
     */
    private static final String KEY_PROVIDER = "jwt-password";

    /**
     * Yaml node credentials.
     */
    public static final String NODE_CREDENTIALS = "credentials";

    /**
     * YAML node name `type` for credentials type.
     */
    public static final String NODE_TYPE = "type";

    /**
     * Yaml node policy.
     */
    private static final String NODE_POLICY = "policy";

    /**
     * Yaml node storage.
     */
    private static final String NODE_STORAGE = "storage";

    /**
     * Pantera policy and creds type name.
     */
    private static final String ARTIPIE = "local";

    /**
     * YAML node name for `ssl` yaml section.
     */
    private static final String NODE_SSL = "ssl";

    /**
     * No-op {@link Cleanable} used as the policy cache when the configured
     * {@link com.auto1.pantera.security.policy.Policy} implementation isn't
     * itself {@link Cleanable} — nothing to locally invalidate or broadcast.
     */
    private static final Cleanable<String> NOOP_POLICY_CACHE = new Cleanable<>() {
        @Override
        public void invalidate(final String key) {
            // Intentional no-op — policy implementation has no local cache.
        }

        @Override
        public void invalidateAll() {
            // Intentional no-op — policy implementation has no local cache.
        }
    };

    /**
     * YAML file content.
     */
    private final YamlMapping meta;

    /**
     * Settings for
     */
    private final HttpClientSettings httpClientSettings;

    /**
     * A set of caches for pantera settings.
     */
    private final PanteraCaches acach;

    /**
     * Metrics context.
     */
    private final MetricsContext mctx;

    /**
     * Authentication and policy.
     */
    private final PanteraSecurity security;

    /**
     * Artifacts event queue.
     */
    private final Optional<MetadataEventQueues> events;

    /**
     * Per-node drain of {@link #events}' queue into its DbConsumer batchers.
     * Never scheduled through Quartz — see {@link LocalEventDrainScheduler}
     * (WS2.2, 2.3.0). Null when {@link #events} is empty (no artifacts DB
     * configured).
     */
    private final LocalEventDrainScheduler<ArtifactEvent> eventsDrainScheduler;

    /**
     * Synchronous artifact-index writer. Wired to the same DataSource that
     * backs the async {@link DbConsumer}, but writes inline with each
     * upload so the group resolver sees the artifact immediately. Falls
     * back to {@link com.auto1.pantera.index.SyncArtifactIndexer#NOOP} when
     * no DB is configured.
     */
    private final com.auto1.pantera.index.SyncArtifactIndexer syncIndexer;

    /**
     * Logging context.
     */
    private final LoggingContext lctx;

    /**
     * Cooldown settings.
     */
    private final CooldownSettings cooldown;

    /**
     * Artifacts database data source if configured.
     */
    private final Optional<DataSource> artifactsDb;

    /**
     * Global URL prefixes configuration.
     */
    private final PrefixesConfig prefixesConfig;

    /**
     * HTTP server request timeout.
     */
    private final Duration httpServerRequestTimeout;

    /**
     * JWT token settings.
     */
    private final JwtSettings jwtSettings;

    /**
     * Artifact index (PostgreSQL-backed).
     */
    private final ArtifactIndex artifactIndex;

    /**
     * L1 cache wrapping {@link #artifactIndex}, present only when a real
     * DB-backed index was constructed. Held separately so the sync upload
     * indexer (B7) can reach in and call
     * {@link ArtifactIndexCache#invalidate(String)} after a fresh write.
     */
    private final Optional<ArtifactIndexCache> artifactIndexCache;

    /**
     * Path to pantera.yaml config file.
     */
    private final Path configFilePath;

    /**
     * Redis pub/sub for cross-instance cache invalidation, or null if Valkey is not configured.
     * @since 1.20.13
     */
    private final CacheInvalidationPubSub cachePubSub;

    /**
     * Valkey connection for proper cleanup on shutdown, or null if Valkey is not configured.
     * @since 1.20.13
     */
    private final ValkeyConnection valkeyConn;

    /**
     * Cached enabled-flag filter wrapping {@link com.auto1.pantera.auth.LocalEnabledFilter}.
     * Held so admin handlers (user update/enable/disable/delete) can
     * invalidate the per-user cache entry directly.
     * May be {@code null} when no dataSource is configured.
     * @since 2.2.0
     */
    private final com.auto1.pantera.auth.CachedLocalEnabledFilter cachedLocalEnabledFilter;

    /**
     * Whether a user must change the password before using the management
     * API, cached; {@code null} when no dataSource is configured.
     */
    private final CachedMustChangePassword mustChange;

    /**
     * Failed logins behind the login delay and the account lock.
     */
    private final FailedLogins logins;

    /**
     * Loads the locked user names again every few seconds.
     */
    private final java.util.concurrent.ScheduledExecutorService lockWatch;

    /**
     * Guard flag to make {@link #close()} idempotent without spurious error logs.
     * @since 1.20.13
     */
    private volatile boolean closed;

    /**
     * Tracked storages for proper cleanup.
     * Thread-safe list to track all storage instances created by this settings.
     */
    private final List<Storage> trackedStorages = new CopyOnWriteArrayList<>();

    /**
     * Config storage instance (cached).
     */
    private volatile Storage configStorageInstance;

    /**
     * Ctor.
     * @param content YAML file content.
     * @param path Path to the folder with yaml settings file
     */
    public YamlSettings(final YamlMapping content, final Path path) {
        this(content, path, Optional.empty());
    }

    /**
     * Ctor with optional pre-created DataSource.
     * <p>
     * When a shared DataSource is provided, it is reused instead of creating a
     * new connection pool. This allows VertxMain to share one HikariCP pool
     * between Quartz JDBC clustering and artifact operations.
     *
     * @param content YAML file content.
     * @param path Path to the folder with yaml settings file
     * @param shared Pre-created DataSource to reuse, or empty to create a new one
     * @since 1.20.13
     */
    public YamlSettings(final YamlMapping content, final Path path,
        final Optional<DataSource> shared) {
        this(content, path, shared, Optional.empty());
    }

    /**
     * Ctor with separate write pool for DbConsumer.
     * @param content Yaml settings content
     * @param path Path to settings file
     * @param shared Pre-created API DataSource (auth, admin, Quartz)
     * @param writeDs Dedicated write pool for DbConsumer (empty = use shared)
     */
    public YamlSettings(final YamlMapping content, final Path path,
        final Optional<DataSource> shared,
        final Optional<DataSource> writeDs) {
        // Config file can be pantera.yaml or pantera.yml
        this.configFilePath = YamlSettings.findConfigFile(path);
        this.meta = content.yamlMapping("meta");
        if (this.meta == null) {
            throw new IllegalStateException("Invalid settings: not empty `meta` section is expected");
        }
        this.httpClientSettings = HttpClientSettings.from(this.meta.yamlMapping("http_client"));
        // Parse JWT settings first - needed for auth cache TTL capping
        this.jwtSettings = JwtSettings.fromYaml(this.meta());
        final Optional<ValkeyConnection> valkey = YamlSettings.initValkey(this.meta());
        this.valkeyConn = valkey.orElse(null);
        // Initialize global cache config for all adapters. Pass the
        // `caches` YAML mapping so per-cache config sections (e.g.
        // `auth-enabled`) can be resolved by accessors like
        // GlobalCacheConfig.getInstance().authEnabled().
        GlobalCacheConfig.initialize(valkey, this.meta().yamlMapping("caches"));
        // Initialize cooldown metadata cache config
        FilteredMetadataCacheConfig.initialize(this.meta().yamlMapping("caches"));
        // Parse ArtifactIndexCache tier configs eagerly so the index wiring
        // below can pick them up. These are read directly per-instance rather
        // than via a global singleton (the cache owns its own config).
        final ArtifactIndexCacheConfig indexPositiveCfg = ArtifactIndexCacheConfig.fromYaml(
            this.meta().yamlMapping("caches"), ArtifactIndexCacheConfig.POSITIVE_SUBKEY
        );
        final ArtifactIndexCacheConfig indexNegativeCfg = ArtifactIndexCacheConfig.fromYaml(
            this.meta().yamlMapping("caches"), ArtifactIndexCacheConfig.NEGATIVE_SUBKEY
        );
        // Initialize database early so AuthFromDb can be used in auth chain
        if (shared.isPresent()) {
            this.artifactsDb = shared;
        } else {
            this.artifactsDb = YamlSettings.initArtifactsDb(this.meta());
        }
        // Create the cross-instance pub/sub up front so the
        // CachedLocalEnabledFilter inside the auth chain can subscribe
        // for L1 invalidation broadcasts. Both the pub/sub and the
        // auth chain are ultimately owned by this settings object.
        final CacheInvalidationPubSub psEarly = valkey // NOPMD CloseResource - lifecycle owned by this.cachePubSub field; closed in YamlSettings.close()
            .map(CacheInvalidationPubSub::new)
            .orElse(null);
        this.cachePubSub = psEarly;
        final AuthChain authChain = YamlSettings.initAuth(
            this.meta(), valkey, this.jwtSettings, this.artifactsDb.orElse(null),
            psEarly
        );
        final CachedUsers auth = authChain.cachedUsers();
        this.cachedLocalEnabledFilter = authChain.enabledFilter();
        // One flag cache for every API verticle of the process; a password
        // change drops its entry here and, through psEarly, on the peers.
        this.mustChange = this.artifactsDb
            .map(
                ds -> new CachedMustChangePassword(new UserDao(ds)::mustChangePassword, psEarly)
            )
            .orElse(null);
        this.logins = authChain.logins();
        this.lockWatch = YamlSettings.watchLocks(this.logins);
        this.security = new PanteraSecurity.FromYaml(
            this.meta(), auth, new PolicyStorage(this.meta()).parse(),
            this.artifactsDb.orElse(null)
        );
        // Register cache handlers on the pub/sub created earlier.
        // Policy (roles/permissions) cache — WS2.3 (2.3.0): previously
        // passed raw into PanteraCaches.All with no publisher at all, so
        // RoleHandler/UserHandler mutations only ever invalidated the
        // local node. rawPolicyCache is the same unwrapped instance
        // registered below as the pub/sub *receiver* (so remote messages
        // land directly on it without re-publishing / looping); wrapped in
        // PublishingCleanable — exactly like auth/filters — it becomes the
        // *publisher* every RoleHandler/UserHandler invalidate() call goes
        // through via PanteraCaches#policyCache().
        final Cleanable<String> rawPolicyCache = this.security.policy() instanceof Cleanable
            ? (Cleanable<String>) this.security.policy()
            : YamlSettings.NOOP_POLICY_CACHE;
        if (psEarly != null) {
            psEarly.register("auth", auth);
            final GuavaFiltersCache filters = new GuavaFiltersCache();
            psEarly.register("filters", filters);
            psEarly.register("policy", rawPolicyCache);
            this.acach = new PanteraCaches.All(
                new PublishingCleanable(auth, psEarly, "auth"),
                new StoragesCache(),
                new PublishingCleanable(rawPolicyCache, psEarly, "policy"),
                new PublishingFiltersCache(filters, psEarly)
            );
        } else {
            this.acach = new PanteraCaches.All(
                auth, new StoragesCache(), rawPolicyCache, new GuavaFiltersCache()
            );
        }
        this.mctx = new MetricsContext(this.meta());
        this.lctx = new LoggingContext(this.meta());
        this.cooldown = YamlCooldownSettings.fromMeta(this.meta());
        // Initialize artifact index
        final YamlMapping indexConfig = this.meta.yamlMapping("artifact_index");
        final boolean indexEnabled = indexConfig != null
            && "true".equals(indexConfig.string("enabled"));
        if (indexEnabled && this.artifactsDb.isPresent()) {
            final ArtifactIndexCache cached = new ArtifactIndexCache( // NOPMD CloseResource - lifecycle owned by this.artifactIndex / this.artifactIndexCache fields
                new DbArtifactIndex(this.artifactsDb.get()),
                indexPositiveCfg,
                indexNegativeCfg,
                (indexPositiveCfg.isValkeyEnabled() || indexNegativeCfg.isValkeyEnabled())
                    ? valkey.map(ValkeyConnection::async)
                    : Optional.empty(),
                Optional.ofNullable(psEarly)
            );
            this.artifactIndex = cached;
            this.artifactIndexCache = Optional.of(cached);
        } else if (indexEnabled) {
            throw new IllegalStateException(
                "artifact_index.enabled=true requires artifacts_database to be configured"
            );
        } else if (this.artifactsDb.isPresent()) {
            // Auto-enable DB-backed index when database is configured
            final ArtifactIndexCache cached = new ArtifactIndexCache( // NOPMD CloseResource - lifecycle owned by this.artifactIndex / this.artifactIndexCache fields
                new DbArtifactIndex(this.artifactsDb.get()),
                indexPositiveCfg,
                indexNegativeCfg,
                (indexPositiveCfg.isValkeyEnabled() || indexNegativeCfg.isValkeyEnabled())
                    ? valkey.map(ValkeyConnection::async)
                    : Optional.empty(),
                Optional.ofNullable(psEarly)
            );
            this.artifactIndex = cached;
            this.artifactIndexCache = Optional.of(cached);
        } else {
            this.artifactIndex = ArtifactIndex.NOP;
            this.artifactIndexCache = Optional.empty();
        }
        // Use the dedicated write pool for DbConsumer when provided;
        // fall back to the shared pool so single-pool deployments work unchanged.
        final Optional<DataSource> eventsDs = writeDs.isPresent() ? writeDs : this.artifactsDb;
        final Optional<ArtifactsEventsWiring> eventsWiring = eventsDs.flatMap(
            db -> YamlSettings.initArtifactsEvents(this.meta(), db, this.artifactIndexCache)
        );
        this.events = eventsWiring.map(ArtifactsEventsWiring::queues);
        this.eventsDrainScheduler = eventsWiring.map(ArtifactsEventsWiring::drain).orElse(null);
        this.syncIndexer = eventsDs
            .<com.auto1.pantera.index.SyncArtifactIndexer>map(db ->
                new com.auto1.pantera.db.DbSyncArtifactIndexer(db, this.artifactIndexCache))
            .orElse(com.auto1.pantera.index.SyncArtifactIndexer.NOOP);
        this.prefixesConfig = new PrefixesConfig(YamlSettings.readPrefixes(this.meta()));
        this.httpServerRequestTimeout = YamlSettings.parseRequestTimeout(this.meta());
    }

    @Override
    public Storage configStorage() {
        if (this.configStorageInstance == null) {
            synchronized (this) {
                if (this.configStorageInstance == null) {
                    final YamlMapping yaml = meta().yamlMapping("storage");
                    if (yaml == null) {
                        throw new PanteraException("Failed to find storage configuration in \n" + this);
                    }
                    this.configStorageInstance = this.acach.storagesCache().storage(yaml);
                    this.trackedStorages.add(this.configStorageInstance);
                }
            }
        }
        return this.configStorageInstance;
    }

    @Override
    public PanteraSecurity authz() {
        return this.security;
    }

    @Override
    public YamlMapping meta() {
        return this.meta;
    }

    @Override
    public Storage repoConfigsStorage() {
        return Optional.ofNullable(this.meta().string("repo_configs"))
            .<Storage>map(str -> new SubStorage(new Key.From(str), this.configStorage()))
            .orElse(this.configStorage());
    }

    @Override
    public Optional<KeyStore> keyStore() {
        return Optional.ofNullable(this.meta().yamlMapping(YamlSettings.NODE_SSL))
            .map(KeyStoreFactory::newInstance);
    }

    @Override
    public MetricsContext metrics() {
        return this.mctx;
    }

    @Override
    public PanteraCaches caches() {
        return this.acach;
    }

    @Override
    public com.auto1.pantera.index.SyncArtifactIndexer syncArtifactIndexer() {
        return this.syncIndexer;
    }

    @Override
    public Optional<MetadataEventQueues> artifactMetadata() {
        return this.events;
    }

    @Override
    public Optional<YamlSequence> crontab() {
        return Optional.ofNullable(this.meta().yamlSequence("crontab"));
    }

    @Override
    public LoggingContext logging() {
        return this.lctx;
    }

    @Override
    public HttpClientSettings httpClientSettings() {
        return this.httpClientSettings;
    }

    @Override
    public Duration httpServerRequestTimeout() {
        return this.httpServerRequestTimeout;
    }

    @Override
    public CooldownSettings cooldown() {
        return this.cooldown;
    }

    @Override
    public Optional<DataSource> artifactsDatabase() {
        return this.artifactsDb;
    }

    @Override
    public Optional<ValkeyConnection> valkeyConnection() {
        return Optional.ofNullable(this.valkeyConn);
    }

    @Override
    public Optional<CacheInvalidationPubSub> cacheInvalidationPubSub() {
        return Optional.ofNullable(this.cachePubSub);
    }

    @Override
    public Optional<com.auto1.pantera.auth.CachedLocalEnabledFilter>
        cachedLocalEnabledFilter() {
        return Optional.ofNullable(this.cachedLocalEnabledFilter);
    }

    @Override
    public Optional<CachedMustChangePassword> mustChangePassword() {
        return Optional.ofNullable(this.mustChange);
    }

    @Override
    public Optional<FailedLogins> failedLogins() {
        return Optional.ofNullable(this.logins);
    }

    @Override
    public PrefixesConfig prefixes() {
        return this.prefixesConfig;
    }

    @Override
    public JwtSettings jwtSettings() {
        return this.jwtSettings;
    }

    @Override
    public ArtifactIndex artifactIndex() {
        return this.artifactIndex;
    }

    @Override
    public Optional<ArtifactIndexCache> artifactIndexCache() {
        return this.artifactIndexCache;
    }

    @Override
    public boolean proxyProtocol() {
        final YamlMapping server = this.meta != null
            ? this.meta.yamlMapping("http_server") : null;
        return server != null && "true".equalsIgnoreCase(server.string("proxy_protocol"));
    }

    @Override
    public boolean apiProxyProtocol() {
        final YamlMapping server = this.meta != null
            ? this.meta.yamlMapping("http_server") : null;
        if (server == null) {
            return false;
        }
        final String explicit = server.string("api_proxy_protocol");
        if (explicit == null) {
            // Backward-compatible default — pre-2.1.2 single-flag behaviour.
            return this.proxyProtocol();
        }
        return "true".equalsIgnoreCase(explicit);
    }

    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        EcsLogger.info("com.auto1.pantera.settings")
            .message("Closing YamlSettings and cleaning up storage resources")
            .eventCategory("configuration")
            .eventAction("settings_close")
            .field("log.source", "application")
            .log();
        // Stops reading the locked users before the database closes, and
        // writes the sign-in failures noted since the last minute.
        this.lockWatch.shutdownNow();
        this.logins.report().ifPresent(
            report -> {
                report.flush();
                EcsLogger.info("com.auto1.pantera.settings")
                    .message("Sign-in failures report written at shutdown")
                    .eventCategory("configuration")
                    .eventAction("sign_in_report_flush")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            }
        );
        // Close ordering is critical — dependencies flow downward:
        // 1. Tracked storages (may use DataSource / Valkey indirectly)
        // 2. Artifact index (uses DataSource via its executor)
        // 3. Cache pub/sub (uses ValkeyConnection's pub/sub connections)
        // 4. HikariDataSource (safe after index executor drained)
        // 5. ValkeyConnection (safe after pub/sub closed)
        // 6. Clear tracked storages list
        // Note: VertxMain.stop() closes HTTP servers before calling this,
        // so in-flight requests should have drained by the time we get here.
        for (final Storage storage : this.trackedStorages) {
            try {
                // Try to close via factory first (preferred method)
                final String storageType = detectStorageType(storage);
                if (storageType != null) {
                    final StorageFactory factory = StoragesLoader.STORAGES.getFactory(storageType);
                    factory.closeStorage(storage);
                    EcsLogger.info("com.auto1.pantera.settings")
                        .message("Closed storage via factory (type: " + storageType + ")")
                        .eventCategory("configuration")
                        .eventAction("storage_close")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                } else if (storage instanceof AutoCloseable) {
                    // Fallback: direct close for AutoCloseable storages
                    ((AutoCloseable) storage).close();
                    EcsLogger.info("com.auto1.pantera.settings")
                        .message("Closed storage directly (type: " + storage.getClass().getSimpleName() + ")")
                        .eventCategory("configuration")
                        .eventAction("storage_close")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                }
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings")
                    .message("Failed to close storage")
                    .eventCategory("configuration")
                    .eventAction("storage_close")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Stop the artifact-events drain scheduler before the DataSource it
        // writes through closes. Not a Quartz job — see
        // LocalEventDrainScheduler (WS2.2, 2.3.0) — so it needs its own
        // explicit shutdown here; QuartzService.stop() no longer covers it.
        if (this.eventsDrainScheduler != null) {
            try {
                this.eventsDrainScheduler.close();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings")
                    .message("Failed to stop artifact-events drain scheduler")
                    .eventCategory("configuration")
                    .eventAction("event_drain_stop")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Close artifact index
        if (this.artifactIndex != null && this.artifactIndex != ArtifactIndex.NOP) {
            try {
                this.artifactIndex.close();
                EcsLogger.info("com.auto1.pantera.settings")
                    .message("Closed artifact index")
                    .eventCategory("configuration")
                    .eventAction("index_close")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings")
                    .message("Failed to close artifact index")
                    .eventCategory("configuration")
                    .eventAction("index_close")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Close cache invalidation pub/sub
        if (this.cachePubSub != null) {
            try {
                this.cachePubSub.close();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings")
                    .message("Failed to close cache invalidation pub/sub")
                    .eventCategory("configuration")
                    .eventAction("pubsub_close")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Close artifacts database connection pool
        if (this.artifactsDb.isPresent()) {
            final javax.sql.DataSource ds = this.artifactsDb.get();
            if (ds instanceof AutoCloseable) {
                try {
                    ((AutoCloseable) ds).close();
                    EcsLogger.info("com.auto1.pantera.settings")
                        .message("Closed artifacts database connection pool")
                        .eventCategory("configuration")
                        .eventAction("database_close")
                        .eventOutcome("success")
                        .field("log.source", "application")
                        .log();
                } catch (final Exception e) {
                    EcsLogger.error("com.auto1.pantera.settings")
                        .message("Failed to close artifacts database connection pool")
                        .eventCategory("configuration")
                        .eventAction("database_close")
                        .eventOutcome("failure")
                        .error(e)
                        .field("log.source", "application")
                        .log();
                }
            }
        }
        // Close Valkey connection pool
        if (this.valkeyConn != null) {
            try {
                this.valkeyConn.close();
                EcsLogger.info("com.auto1.pantera.settings")
                    .message("Closed Valkey connection")
                    .eventCategory("configuration")
                    .eventAction("valkey_close")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
            } catch (final Exception e) {
                EcsLogger.error("com.auto1.pantera.settings")
                    .message("Failed to close Valkey connection")
                    .eventCategory("configuration")
                    .eventAction("valkey_close")
                    .eventOutcome("failure")
                    .error(e)
                    .field("log.source", "application")
                    .log();
            }
        }
        this.trackedStorages.clear();
        EcsLogger.info("com.auto1.pantera.settings")
            .message("YamlSettings cleanup complete")
            .eventCategory("configuration")
            .eventAction("settings_close")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * Detect storage type from storage instance.
     * @param storage Storage instance
     * @return Storage type string (e.g., "s3", "fs") or null if unknown
     */
    private String detectStorageType(final Storage storage) {
        Storage target = storage;
        if (target instanceof com.auto1.pantera.http.misc.DispatchedStorage) {
            target = ((com.auto1.pantera.http.misc.DispatchedStorage) target).unwrap();
        }
        final String className = target.getClass().getSimpleName().toLowerCase(Locale.ROOT);
        if (className.contains("s3")) {
            return "s3";
        } else if (className.contains("file")) {
            return "fs";
        }
        return null;
    }

    @Override
    public Path configPath() {
        return this.configFilePath;
    }

    private static Duration parseRequestTimeout(final YamlMapping meta) {
        final YamlMapping server = meta.yamlMapping("http_server");
        final Duration fallback = Duration.ofMinutes(2);
        if (server == null) {
            return fallback;
        }
        final String value = server.string("request_timeout");
        if (value == null) {
            return fallback;
        }
        final String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            return fallback;
        }
        try {
            final Duration parsed = Duration.parse(trimmed);
            if (parsed.isNegative()) {
                throw new IllegalStateException("`http_server.request_timeout` must be zero or positive duration");
            }
            return parsed;
        } catch (final DateTimeParseException ex) {
            try {
                final long millis = Long.parseLong(trimmed);
                if (millis < 0) {
                    throw new IllegalStateException("`http_server.request_timeout` must be zero or positive", ex);
                }
                return Duration.ofMillis(millis);
            } catch (final NumberFormatException num) {
                final IllegalStateException ise = new IllegalStateException(
                    String.format(
                        "Invalid `http_server.request_timeout` value '%s'. Provide ISO-8601 duration (e.g. PT30S) or milliseconds.",
                        trimmed
                    ),
                    ex
                );
                ise.addSuppressed(num);
                throw ise;
            }
        }
    }

    @Override
    public String toString() {
        return String.format("YamlSettings{\n%s\n}", this.meta.toString());
    }

    /**
     * Initialize Valkey connection from configuration.
     * @param settings Yaml settings
     * @return Optional Valkey connection
     */
    private static Optional<ValkeyConnection> initValkey(final YamlMapping settings) {
        final YamlMapping caches = settings.yamlMapping("caches");
        if (caches == null) {
            EcsLogger.debug("com.auto1.pantera.settings")
                .message("No caches configuration found")
                .eventCategory("configuration")
                .eventAction("valkey_init")
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
        final YamlMapping valkeyConfig = caches.yamlMapping("valkey");
        if (valkeyConfig == null) {
            EcsLogger.debug("com.auto1.pantera.settings")
                .message("No valkey configuration found in caches")
                .eventCategory("configuration")
                .eventAction("valkey_init")
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
        final boolean enabled = Optional.ofNullable(valkeyConfig.string("enabled"))
            .map(Boolean::parseBoolean)
            .orElse(false);
        if (!enabled) {
            EcsLogger.info("com.auto1.pantera.settings")
                .message("Valkey is disabled in configuration (enabled: false)")
                .eventCategory("configuration")
                .eventAction("valkey_init")
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
        final String host = Optional.ofNullable(valkeyConfig.string("host"))
            .orElse("localhost");
        final int port = Optional.ofNullable(valkeyConfig.string("port"))
            .map(Integer::parseInt)
            .orElse(6379);
        final Duration timeout = Optional.ofNullable(valkeyConfig.string("timeout"))
            .map(str -> {
                // Parse simple duration formats like "100ms" or ISO-8601 "PT0.1S"
                if (str.endsWith("ms")) {
                    return Duration.ofMillis(Long.parseLong(str.substring(0, str.length() - 2)));
                } else if (str.endsWith("s")) {
                    return Duration.ofSeconds(Long.parseLong(str.substring(0, str.length() - 1)));
                } else {
                    return Duration.parse(str);
                }
            })
            .orElse(Duration.ofMillis(100));

        EcsLogger.info("com.auto1.pantera.settings")
            .message("Initializing Valkey connection (timeout: " + timeout.toMillis() + "ms)")
            .eventCategory("configuration")
            .eventAction("valkey_init")
            .field("destination.address", host)
            .field("destination.port", port)
            .field("log.source", "application")
            .log();
        try {
            return Optional.of(new ValkeyConnection(host, port, timeout));
        } catch (final Exception ex) {
            EcsLogger.error("com.auto1.pantera.settings")
                .message("Failed to initialize Valkey connection")
                .eventCategory("configuration")
                .eventAction("valkey_init")
                .eventOutcome("failure")
                .error(ex)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
    }

    /**
     * Build one YAML-configured auth provider. Okta provisions the users it
     * authenticates, and has to do so where authorization reads them: it is
     * given the database when there is one.
     * @param loader Provider factories
     * @param type Provider type
     * @param settings Settings ({@code meta}) YAML
     * @param dataSource Database (nullable)
     * @param env Environment of the {@code env} provider
     * @return Authentication
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static Authentication newProvider(
        final AuthLoader loader, final String type,
        final YamlMapping settings, final DataSource dataSource,
        final java.util.Map<String, String> env
    ) {
        Authentication auth;
        if ("env".equals(type)) {
            auth = new com.auto1.pantera.auth.AuthFromEnvFactory()
                .getAuthentication(settings, env);
        } else if (dataSource != null && "okta".equals(type)) {
            auth = new com.auto1.pantera.auth.AuthFromOktaFactory()
                .getAuthentication(settings, dataSource);
        } else {
            auth = loader.newObject(type, settings);
        }
        if (YamlSettings.EXTERNAL.contains(type)) {
            // These hand the password to an identity provider outside
            // Pantera: every such check is counted.
            auth = new com.auto1.pantera.auth.CountedProvider(auth, type);
            // And an administrator decides where: on the sign-in form and
            // repository requests, on the form only, or nowhere.
            auth = new com.auto1.pantera.auth.PasswordSignInGate(
                auth, type,
                com.auto1.pantera.settings.policy.PasswordSignInSettingsLoader.activeSupplier()
            );
        }
        return auth;
    }

    /**
     * Whether a credentials entry is the env provider on a server with a
     * database, where it is not used.
     * @param type Provider type
     * @param dataSource Database (nullable)
     * @return True when the entry is ignored
     */
    private static boolean envIgnored(final String type, final DataSource dataSource) {
        return dataSource != null && "env".equals(type);
    }

    /**
     * Say once at start that the env provider is not used.
     */
    private static void logEnvIgnored() {
        EcsLogger.warn("com.auto1.pantera.settings")
            .message(
                "The credentials entry of type env is ignored because a database is "
                    + "configured: PANTERA_USER_NAME and PANTERA_USER_PASS sign nobody in. "
                    + "Remove the entry and sign in as a database user, such as the "
                    + "bootstrap administrator"
            )
            .eventCategory("authentication")
            .eventAction("auth_init")
            .field("event.provider", "env")
            .field("event.reason", "env_ignored_with_database")
            .field("log.source", "application")
            .log();
    }

    /**
     * Report an auth provider that is configured but could not be built.
     * The chain runs without it until the next start, so every login that
     * relies on it fails: an ERROR that says so and what to fix.
     * @param type Provider type
     * @param err Why it could not be built
     */
    private static void logProviderNotLoaded(final String type, final Exception err) {
        EcsLogger.error("com.auto1.pantera.settings")
            .message(
                "Auth provider '" + type + "' is configured but could not be loaded: "
                    + LogSanitizer.sanitizeMessage(err.getMessage())
                    + ". It is DISABLED until the next start: logins that rely on it are"
                    + " rejected. Fix the 'meta.credentials' entry of type '" + type
                    + "' in pantera.yml (and the environment variables it refers to),"
                    + " then restart"
            )
            .eventCategory("authentication")
            .eventAction("auth_init")
            .eventOutcome("failure")
            .field("event.provider", type)
            .field("error.type", err.getClass().getSimpleName())
            .field("error.message", LogSanitizer.sanitizeMessage(err.getMessage()))
            .field("log.source", "application")
            .log();
    }

    /**
     * Keep the set of locked user names current. It is loaded once before
     * this method returns, so a lock set before a restart is in force from
     * the first request, and then every {@link #LOCK_REFRESH_SECONDS}
     * seconds: that picks up a lock or an unlock made on another node, and
     * a lock an operator removed in the database. The same run removes, at
     * most every 5 minutes, the failed logins that no longer count
     * ({@link FailedLogins#refresh()}).
     * @param logins Failed logins
     * @return The scheduler that reloads, to shut down on close
     */
    private static java.util.concurrent.ScheduledExecutorService watchLocks(
        final FailedLogins logins
    ) {
        final Runnable reload = () -> {
            try {
                logins.refresh();
            } catch (final RuntimeException err) {
                // The set as last loaded stays in force: a database that
                // cannot be read unlocks nobody.
                EcsLogger.warn("com.auto1.pantera.settings")
                    .message("Could not load the locked users; the last known set stays in force")
                    .eventCategory("authentication")
                    .eventAction("locked_users_load")
                    .eventOutcome("failure")
                    .error(err)
                    .field("log.source", "application")
                    .log();
            }
        };
        reload.run();
        final java.util.concurrent.ScheduledExecutorService watch =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                task -> {
                    final Thread thread = new Thread(task, "pantera-locked-users");
                    thread.setDaemon(true);
                    return thread;
                }
            );
        watch.scheduleWithFixedDelay(
            reload, YamlSettings.LOCK_REFRESH_SECONDS, YamlSettings.LOCK_REFRESH_SECONDS,
            java.util.concurrent.TimeUnit.SECONDS
        );
        // The sign-in failures noted in memory are written once a minute:
        // a client that repeats a failing request costs one row a minute.
        // flush() records its own failure and keeps what it could not write.
        logins.report().ifPresent(
            report -> watch.scheduleWithFixedDelay(
                report::flush, YamlSettings.REPORT_FLUSH_SECONDS,
                YamlSettings.REPORT_FLUSH_SECONDS, java.util.concurrent.TimeUnit.SECONDS
            )
        );
        return watch;
    }

    /**
     * Add the YAML-configured providers (SSO, env, ...) behind the primary
     * one, and keep API keys apart from passwords: a credential with the
     * form of an API key is answered by the {@code jwt-password} provider
     * alone, in whatever order the providers are listed. A rejected key is
     * therefore never handed to a provider that would present it to an
     * external identity provider as a wrong password.
     * @param primary Primary authenticator
     * @param settings Settings ({@code meta}) YAML
     * @param dataSource Database (nullable)
     * @param enabledCache Enabled provider types (nullable without a database)
     * @param logins Failed logins behind the login delay and the account lock
     * @param env Environment of the {@code env} provider
     * @return The chain
     */
    static Authentication withProviders(
        final Authentication primary,
        final YamlMapping settings,
        final DataSource dataSource,
        final com.auto1.pantera.auth.DbGatedAuth.EnabledTypesCache enabledCache,
        final FailedLogins logins,
        final java.util.Map<String, String> env
    ) {
        Authentication passwords = primary;
        Authentication keys = null;
        final YamlSequence creds = settings.yamlSequence(YamlSettings.NODE_CREDENTIALS);
        if (creds != null && !creds.isEmpty()) {
            final AuthLoader loader = new AuthLoader();
            boolean warned = false;
            for (final YamlNode node : creds.values()) {
                final String type = node.asMapping().string(YamlSettings.NODE_TYPE);
                // Skip "local" file-based auth when DB is primary
                if (dataSource != null && "local".equals(type)) {
                    continue;
                }
                // With a database the env provider is off: users are
                // database users.
                if (YamlSettings.envIgnored(type, dataSource)) {
                    if (!warned) {
                        YamlSettings.logEnvIgnored();
                        warned = true;
                    }
                    continue;
                }
                try {
                    final Authentication auth = YamlSettings.newProvider(
                        loader, type, settings, dataSource, env
                    );
                    // Wrap in DbGatedAuth so disable/delete via the UI
                    // actually takes effect on the running chain.
                    final Authentication gated = enabledCache != null && type != null
                        ? new com.auto1.pantera.auth.DbGatedAuth(
                            auth, type, enabledCache)
                        : auth;
                    if (YamlSettings.KEY_PROVIDER.equals(type)) {
                        // Joined, for its record of the provider that matched.
                        keys = new Authentication.Joined(gated);
                    } else {
                        passwords = new Authentication.Joined(passwords, gated);
                    }
                } catch (final Exception ex) {
                    // B4: YAML node `settings` may carry client_secret /
                    // jwt private-key paths / IdP credentials. Drop the
                    // throwable bundle and emit only sanitized message +
                    // exception class so the secret-bearing scope never
                    // reaches the log document.
                    YamlSettings.logProviderNotLoaded(type, ex);
                }
            }
        }
        // Failed password logins are counted, delayed and locked behind
        // GuardedPasswords; a rejected key counts when the policy says so.
        if (keys == null) {
            // No key provider: a credential with the form of a key is
            // rejected, and counted like any other rejected key.
            keys = (name, key) -> Optional.empty();
        }
        // A locked user can use no credential, a key included.
        return new LockedOut(
            new ApiKeyOnlyAuth(
                new CountedKeys(keys, logins, logins.report().orElse(null)),
                new GuardedPasswords(passwords, logins)
            ),
            logins
        );
    }

    /**
     * Initialise authentication. When a database is available, {@link AuthFromDb}
     * is used as the primary authenticator. File-based and other providers from
     * the YAML credentials section are added as fallbacks.
     * @param settings Yaml settings
     * @param valkey Optional Valkey connection for L2 cache
     * @param jwtSettings JWT settings for cache TTL capping
     * @param dataSource Database data source (nullable)
     * @param cachePubSub Optional cross-instance pub/sub (nullable)
     * @return Authentication
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    private static AuthChain initAuth(
        final YamlMapping settings,
        final Optional<ValkeyConnection> valkey,
        final JwtSettings jwtSettings,
        final DataSource dataSource,
        final com.auto1.pantera.cache.CacheInvalidationPubSub cachePubSub
    ) {
        Authentication res;
        if (dataSource != null) {
            // Database is the primary source of truth for user credentials
            res = new AuthFromDb(dataSource);
            EcsLogger.info("com.auto1.pantera.settings")
                .message("Using AuthFromDb as primary authenticator")
                .eventCategory("authentication")
                .eventAction("auth_init")
                .field("event.provider", "db")
                .field("log.source", "application")
                .log();
        } else {
            res = new AuthFromEnv();
        }
        // Shared cache of currently-enabled auth_providers.type values.
        // Every dynamic provider (SSO, jwt-password, ...) is wrapped in
        // DbGatedAuth with a reference to this cache so UI-driven
        // enable/disable/delete takes effect within seconds (5s TTL)
        // without requiring a server restart.
        final com.auto1.pantera.auth.DbGatedAuth.EnabledTypesCache enabledCache =
            dataSource != null
                ? new com.auto1.pantera.auth.DbGatedAuth.EnabledTypesCache(dataSource)
                : null;
        // The counts live in the database when there is one, so all nodes
        // agree and a restart keeps them; the policy is read from System
        // Settings on every decision.
        final FailedLoginStore failures;
        if (dataSource == null) {
            failures = new InMemoryFailedLoginStore();
        } else {
            failures = new DbFailedLoginStore(dataSource);
        }
        final FailedLogins logins = new FailedLogins(
            failures, FailedLoginsSettingsLoader.activeSupplier()
        );
        // The sign-in failures report: who fails to sign in, with what and
        // from where. Noted in memory, written once a minute.
        final com.auto1.pantera.auth.signin.SignInFailureStore reported;
        if (dataSource == null) {
            reported = new com.auto1.pantera.auth.signin.InMemorySignInFailureStore();
        } else {
            reported = new com.auto1.pantera.auth.signin.DbSignInFailureStore(dataSource);
        }
        logins.reportTo(
            new com.auto1.pantera.auth.signin.SignInFailures(
                reported,
                com.auto1.pantera.settings.policy.SignInReportSettingsLoader.activeSupplier()
            )
        );
        res = YamlSettings.withProviders(
            res, settings, dataSource, enabledCache, logins, System.getenv()
        );
        // Final enabled-state gate on the whole chain. Rejects any
        // successful authentication whose local user row is disabled.
        // This closes the hole where a user disabled in Pantera is
        // still authenticated via basic auth (CLI pulls) using their
        // upstream Keycloak / Okta credentials — AuthFromDb already
        // checks enabled for local users, but SSO providers do not.
        // Order matters: wrap BEFORE CachedUsers so a stale cache
        // entry cannot let a just-disabled user through.
        com.auto1.pantera.auth.CachedLocalEnabledFilter cachedEnabledFilter = null;
        if (dataSource != null) {
            final Authentication local = new com.auto1.pantera.auth.LocalEnabledFilter(
                res, dataSource
            );
            // Cache the enabled-flag lookup so the per-request JDBC hit in
            // LocalEnabledFilter does not fire on every CLI basic-auth pull.
            // Admin toggles (enable/disable/update/delete) call
            // CachedLocalEnabledFilter.invalidate(username) via the hook in
            // UserHandler, and pub/sub broadcasts the invalidation to peer
            // Pantera instances so stale L1 copies drop within ms.
            cachedEnabledFilter = new com.auto1.pantera.auth.CachedLocalEnabledFilter(
                local,
                com.auto1.pantera.cache.GlobalCacheConfig.getInstance(),
                valkey.orElse(null),
                cachePubSub
            );
            res = cachedEnabledFilter;
        }
        // Create CachedUsers with Valkey connection and JWT settings for TTL capping
        final CachedUsers users;
        if (valkey.isPresent()) {
            EcsLogger.info("com.auto1.pantera.settings")
                .message(String.format("Initializing auth cache with Valkey L2 cache and JWT TTL cap: expires=%s, expirySeconds=%d", jwtSettings.expires(), jwtSettings.expirySeconds()))
                .eventCategory("authentication")
                .eventAction("auth_cache_init")
                .field("log.source", "application")
                .log();
            users = new CachedUsers(res, valkey.get(), jwtSettings);
        } else {
            users = new CachedUsers(res, null, jwtSettings);
        }
        // A login the cache remembers must not pass for a locked user, and
        // must not hide a success from the count: while a name has failed
        // logins on record or is locked, the cache steps aside and the
        // chain decides, so the right password ends the count.
        users.bypassFor(logins::pending);
        // Nor may a login remembered from the sign-in form answer a
        // repository request while a provider takes passwords on the
        // form only, or one remembered before that setting changed.
        users.scopedBy(
            () -> com.auto1.pantera.settings.policy.PasswordSignInSettingsLoader.activeSupplier()
                .get().scope(com.auto1.pantera.http.auth.LoginSource.current())
        );
        return new AuthChain(users, cachedEnabledFilter, logins);
    }

    /**
     * Result holder for {@link #initAuth}: the outer {@link CachedUsers}
     * credential cache plus the inner {@link com.auto1.pantera.auth.CachedLocalEnabledFilter}
     * reference so admin handlers can invalidate it directly.
     *
     * @param cachedUsers Outer cached credential chain
     * @param enabledFilter Inner enabled-flag filter (nullable when no DB)
     * @param logins Failed logins of the chain
     */
    private record AuthChain(
        CachedUsers cachedUsers,
        com.auto1.pantera.auth.CachedLocalEnabledFilter enabledFilter,
        FailedLogins logins
    ) { }

    /**
     * Result holder for {@link #initArtifactsEvents}: the artifact-events
     * queue wrapper plus the per-node scheduler draining it into the
     * DbConsumer batchers. Bundled together so both share exactly one
     * {@link ConcurrentLinkedDeque} instance and so {@link #close()} can
     * stop the scheduler.
     *
     * @param queues Artifact/proxy metadata event queue wrapper
     * @param drain Per-node drain scheduler for {@code queues.eventQueue()}
     */
    private record ArtifactsEventsWiring(
        MetadataEventQueues queues, LocalEventDrainScheduler<ArtifactEvent> drain
    ) { }

    /**
     * Initialize the node-local artifact-events queue, its per-node drain
     * scheduler, and the {@link MetadataEventQueues} instance that wraps it
     * (also used for per-repository proxy-package-processor queues, which as
     * of the WS2.2b fix are scheduled the same way — node-local, never
     * Quartz).
     * <p>
     * Neither drain goes through Quartz: clustered Quartz does not pin a
     * repeating trigger to the node that scheduled it, so draining a
     * node-local queue through the cluster-shared job store risked another
     * node acquiring the trigger, finding nothing to resolve, and (pre-2.3.0)
     * deleting the shared job — permanently orphaning the owning node's
     * queue. See {@link LocalEventDrainScheduler} (WS2.2 artifact-events fix,
     * WS2.2b proxy-package-processor fix, both 2.3.0).
     * @param settings Pantera settings
     * @param database Artifact database
     * @param indexCache L1 artifact-index cache for post-commit negative-cache
     *                   invalidation, or empty when no DB-backed index is wired
     * @return Wiring holder, or empty when {@code artifacts_database} is not configured
     */
    private static Optional<ArtifactsEventsWiring> initArtifactsEvents(
        final YamlMapping settings, final DataSource database,
        final Optional<ArtifactIndexCache> indexCache
    ) {
        final YamlMapping prop = settings.yamlMapping("artifacts_database");
        if (prop == null) {
            return Optional.empty();
        }
        final int threads = readPositive(prop.integer("threads_count"), 1);
        final int interval = readPositive(prop.integer("interval_seconds"), 1);

        // Read configurable buffer settings
        final int bufferTimeSeconds = prop.string("buffer_time_seconds") != null
            ? Integer.parseInt(prop.string("buffer_time_seconds"))
            : 2;
        final int bufferSize = prop.string("buffer_size") != null
            ? Integer.parseInt(prop.string("buffer_size"))
            : 50;

        final List<Consumer<ArtifactEvent>> consumers = new ArrayList<>(threads);
        for (int idx = 0; idx < threads; idx = idx + 1) {
            consumers.add(new DbConsumer(
                database, bufferTimeSeconds, bufferSize, indexCache
            ));
        }
        final Queue<ArtifactEvent> queue = new ConcurrentLinkedDeque<>();
        final LocalEventDrainScheduler<ArtifactEvent> drain =
            new LocalEventDrainScheduler<>(queue, consumers, interval);
        return Optional.of(
            new ArtifactsEventsWiring(new MetadataEventQueues(queue), drain)
        );
    }

    /**
     * Initialize artifacts database.
     * @param settings Pantera settings
     * @return Data source if configuration is present
     */
    private static Optional<DataSource> initArtifactsDb(final YamlMapping settings) {
        if (settings.yamlMapping("artifacts_database") == null) {
            return Optional.empty();
        }
        return Optional.of(new ArtifactDbFactory(settings, "artifacts").initialize());
    }

    private static int readPositive(final Integer value, final int fallback) {
        if (value == null || value <= 0) {
            return fallback;
        }
        return value;
    }

    /**
     * Read global_prefixes from meta section.
     * @param meta Meta section of pantera.yml
     * @return List of prefixes
     */
    private static List<String> readPrefixes(final YamlMapping meta) {
        final YamlSequence seq = meta.yamlSequence("global_prefixes");
        if (seq == null || seq.isEmpty()) {
            return Collections.emptyList();
        }
        final List<String> result = new ArrayList<>(seq.size());
        seq.values().forEach(node -> {
            final String value = node.asScalar().value();
            if (value != null && !value.isBlank()) {
                result.add(value);
            }
        });
        return result;
    }

    /**
     * Policy (auth and permissions) storage from config yaml.
     * @since 0.13
     */
    public static class PolicyStorage {

        /**
         * Yaml mapping config.
         */
        private final YamlMapping cfg;

        /**
         * Ctor.
         * @param cfg Settings config
         */
        public PolicyStorage(final YamlMapping cfg) {
            this.cfg = cfg;
        }

        /**
         * Read policy storage from config yaml. Normally policy storage should be configured
         * in `policy` yaml section, but, if policy is absent, storage should be specified in
         * credentials sections for `pantera` credentials type.
         * @return Storage if present
         */
        public Optional<Storage> parse() {
            Optional<Storage> res = Optional.empty();
            final YamlSequence credentials = this.cfg.yamlSequence(YamlSettings.NODE_CREDENTIALS);
            final YamlMapping policy = this.cfg.yamlMapping(YamlSettings.NODE_POLICY);
            if (credentials != null && !credentials.isEmpty()) {
                final Optional<YamlMapping> asto = credentials
                    .values().stream().map(YamlNode::asMapping)
                    .filter(
                        node -> YamlSettings.ARTIPIE.equals(node.string(YamlSettings.NODE_TYPE))
                    ).findFirst().map(node -> node.yamlMapping(YamlSettings.NODE_STORAGE));
                if (asto.isPresent()) {
                    res = Optional.of(
                        StoragesLoader.STORAGES.newObject(
                            asto.get().string(YamlSettings.NODE_TYPE),
                            new Config.YamlStorageConfig(asto.get())
                        )
                    );
                } else if (policy != null
                    && YamlSettings.ARTIPIE.equals(policy.string(YamlSettings.NODE_TYPE))
                    && policy.yamlMapping(YamlSettings.NODE_STORAGE) != null) {
                    res = Optional.of(
                        StoragesLoader.STORAGES.newObject(
                            policy.yamlMapping(YamlSettings.NODE_STORAGE)
                                .string(YamlSettings.NODE_TYPE),
                            new Config.YamlStorageConfig(
                                policy.yamlMapping(YamlSettings.NODE_STORAGE)
                            )
                        )
                    );
                }
            }
            return res;
        }
    }

    /**
     * Find the actual config file (pantera.yaml or pantera.yml).
     * @param dir Directory containing the config file
     * @return Path to the config file
     */
    private static Path findConfigFile(final Path dir) {
        final Path yaml = dir.resolve("pantera.yaml");
        if (Files.exists(yaml)) {
            return yaml;
        }
        final Path yml = dir.resolve("pantera.yml");
        if (Files.exists(yml)) {
            return yml;
        }
        // Default to .yaml if neither exists (will fail later with better error)
        return yaml;
    }

}

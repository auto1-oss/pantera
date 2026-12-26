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

import com.auto1.pantera.adapters.docker.DockerProxy;
import com.auto1.pantera.adapters.file.FileProxy;
import com.auto1.pantera.adapters.go.GoProxy;

import com.auto1.pantera.adapters.maven.MavenProxy;
import com.auto1.pantera.adapters.php.ComposerGroupSlice;
import com.auto1.pantera.adapters.php.ComposerProxy;
import com.auto1.pantera.adapters.pypi.PypiProxy;
import com.auto1.pantera.api.v1.ArtifactDeletion;
import com.auto1.pantera.api.v1.StorageMetaCache;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.SubStorage;
import com.auto1.pantera.auth.LoggingAuth;
import com.auto1.pantera.cache.NegativeCacheConfig;
import com.auto1.pantera.http.cache.NegativeCache;
import com.auto1.pantera.composer.AstoRepository;
import com.auto1.pantera.composer.ComposerBaseUrl;
import com.auto1.pantera.composer.http.PhpComposer;
import com.auto1.pantera.conan.ItemTokenizer;
import com.auto1.pantera.conan.http.ConanSlice;
import com.auto1.pantera.conda.http.CondaSlice;
import com.auto1.pantera.conda.http.CondaUrlTokenSlice;
import com.auto1.pantera.conda.http.UploadTickets;
import com.auto1.pantera.debian.Config;
import com.auto1.pantera.debian.http.DebianSlice;
import com.auto1.pantera.docker.Docker;
import com.auto1.pantera.docker.asto.AstoDocker;
import com.auto1.pantera.docker.asto.RegistryRoot;
import com.auto1.pantera.docker.http.DockerSlice;
import com.auto1.pantera.docker.http.OciErrorsSlice;
import com.auto1.pantera.docker.http.TrimmedDocker;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.CooldownSupport;
import com.auto1.pantera.cooldown.RepoConfigCooldownOverrides;
import com.auto1.pantera.files.FilesSlice;
import com.auto1.pantera.gem.http.GemSlice;

import com.auto1.pantera.helm.http.HelmSlice;
import com.auto1.pantera.hex.http.HexSlice;
import com.auto1.pantera.hex.http.RegistrySigner;
import com.auto1.pantera.http.ContentLengthRestriction;
import com.auto1.pantera.http.DedicatedPortBaseSlice;
import com.auto1.pantera.http.DockerRoutingSlice;
import com.auto1.pantera.http.GoSlice;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.TimeoutSlice;
import com.auto1.pantera.group.GroupResolver;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.auth.BasicAuthScheme;
import com.auto1.pantera.http.auth.CombinedAuthScheme;
import com.auto1.pantera.http.auth.CombinedAuthzSliceWrap;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.auth.OperationControl;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.http.client.ProxySettings;
import com.auto1.pantera.http.client.jetty.JettyClientSlices;
import com.auto1.pantera.http.filter.FilterSlice;
import com.auto1.pantera.http.filter.Filters;
import com.auto1.pantera.http.timeout.AutoBlockRegistry;
import com.auto1.pantera.http.timeout.AutoBlockSettings;
import com.auto1.pantera.http.slice.DeleteRoutingSlice;
import com.auto1.pantera.http.slice.LastModifiedSlice;
import com.auto1.pantera.http.slice.PathPrefixStripSlice;
import com.auto1.pantera.http.slice.ReservedPathSlice;
import com.auto1.pantera.http.slice.NativeDeleteCascadeSlice;
import com.auto1.pantera.http.slice.ProxyEvictSlice;
import com.auto1.pantera.http.slice.ProxyPathCaches;
import com.auto1.pantera.http.slice.RepoDeleteSlice;
import com.auto1.pantera.http.slice.SliceSimple;
import com.auto1.pantera.http.slice.TrimPathSlice;
import com.auto1.pantera.maven.http.MavenSlice;
import com.auto1.pantera.npm.http.NpmSlice;
import com.auto1.pantera.npm.http.PingSlice;
import com.auto1.pantera.npm.http.RegistryInfoSlice;
import com.auto1.pantera.npm.proxy.NpmProxy;
import com.auto1.pantera.npm.proxy.http.NpmProxySlice;
import com.auto1.pantera.nuget.http.NuGet;
import com.auto1.pantera.nuget.http.NuGetApiKeySlice;
import com.auto1.pantera.pypi.http.PySlice;
import com.auto1.pantera.rpm.http.RpmSlice;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.scheduling.MetadataEventQueues;
import com.auto1.pantera.security.AnonymousAccessSlice;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.Settings;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.security.perms.Action;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import com.auto1.pantera.settings.repo.Repositories;
import com.google.common.base.Strings;
import com.google.common.cache.CacheBuilder;
import com.google.common.cache.CacheLoader;
import com.google.common.cache.LoadingCache;
import com.google.common.cache.RemovalListener;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.vertx.core.Vertx;
import org.eclipse.jetty.client.AbstractConnectionPool;
import org.eclipse.jetty.client.Destination;

import java.net.URI;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import java.util.regex.Pattern;

public class RepositorySlices {

    /**
     * Thread counter for the resolve executor pool.
     */
    private static final AtomicInteger RESOLVE_COUNTER = new AtomicInteger(0);

    /**
     * Dedicated executor for blocking slice resolution operations (e.g. Jetty client start).
     * Prevents blocking the Vert.x event loop when proxy repositories are initialized.
     */
    private static final ExecutorService RESOLVE_EXECUTOR =
        Executors.newFixedThreadPool(
            Math.max(4, Runtime.getRuntime().availableProcessors()),
            r -> {
                final Thread t = new Thread(
                    r, "slice-resolve-" + RESOLVE_COUNTER.incrementAndGet()
                );
                t.setDaemon(true);
                return t;
            }
        );

    /**
     * Pattern to trim path before passing it to adapters' slice.
     */
    private static final Pattern PATTERN = Pattern.compile("/(?:[^/]+)(/.*)?");

    /**
     * Repository-relative npm tarball path, scoped or not
     * ({@code /<pkg>/-/<pkg>-<v>.tgz}, {@code /@s/p/-/@s/p-<v>.tgz}), outside
     * the registry's own {@code /-/} namespace and without a {@code -rev}
     * suffix: the paths whose {@code DELETE} takes the generic delete.
     */
    private static final Pattern NPM_TARBALL = Pattern.compile("^/(?!-/).+/-/.+\\.tgz$");

    /**
     * The helm chart API delete ({@code DELETE /charts/<name>[/<version>]}),
     * answered natively by the helm adapter.
     */
    private static final Pattern HELM_CHART_API = Pattern.compile(
        "^/charts/[a-zA-Z\\-\\d.]+/?[a-zA-Z\\-\\d.]*$"
    );

    /**
     * The hex release revert API
     * ({@code DELETE [/api][/repos/<org>]/packages/<name>/releases/<version>},
     * {@code mix hex.publish --revert}), answered natively by the hexpm
     * adapter.
     */
    private static final Pattern HEX_RELEASE_API = Pattern.compile(
        "^(?:/api)?(?:/repos/[^/]+)?/packages/[^/]+/releases/[^/]+/?$"
    );

    /**
     * Cap on the body of an {@code npm audit} of an npm proxy or group, set by
     * {@code PANTERA_NPM_AUDIT_MAX_BODY_BYTES} (16 MiB by default), read once.
     */
    private static final long NPM_AUDIT_MAX_BODY =
        com.auto1.pantera.npm.http.audit.AuditBodyCapSlice.configured();

    /**
     * Pantera settings.
     */
    private final Settings settings;

    private final Repositories repos;

    /**
     * Tokens: authentication and generation.
     */
    private final Tokens tokens;

    /**
     * Slice's cache.
     */
    private final LoadingCache<SliceKey, SliceValue> slices;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown metadata filtering service.
     */
    private final com.auto1.pantera.cooldown.metadata.CooldownMetadataService cooldownMetadata;

    /**
     * Per-repository cooldown windows from the repositories' own configs
     * ({@code cooldown.duration}); nullable when there are no settings.
     */
    private final RepoConfigCooldownOverrides cooldownOverrides;

    /**
     * Shared Jetty HTTP clients keyed by settings signature.
     */
    private final SharedJettyClients sharedClients;

    /**
     * Negative cache configuration loaded from YAML.
     * <p>Read from {@code meta.caches.repo-negative} first; falls back to the
     * legacy {@code meta.caches.group-negative} key with a deprecation WARN.
     * When neither key is present, uses historical defaults (5 min / 10K).
     */
    private final NegativeCacheConfig negativeCacheConfig;

    /**
     * Single shared NegativeCache instance for the entire JVM.
     * All group, proxy, and hosted scopes share this bean. Keyed by
     * {@link com.auto1.pantera.http.cache.NegativeCacheKey}.
     */
    private final NegativeCache sharedNegativeCache;

    /**
     * Shared circuit-breaker registries keyed by physical repo name.
     * One {@link AutoBlockRegistry} per upstream — shared across every group that
     * references that upstream.  When maven-central is a member of both
     * libs-release and libs-snapshot, both groups trip the same circuit after N
     * failures; recovery is also detected once rather than independently per group.
     */
    private final ConcurrentMap<String, AutoBlockRegistry> memberRegistries =
        new ConcurrentHashMap<>();

    /**
     * Per-repo bulkheads keyed by repository name.
     * Each group repository gets exactly one {@link com.auto1.pantera.http.resilience.RepoBulkhead}
     * at first access. Saturation in one repo cannot starve another (WI-09).
     */
    private final ConcurrentMap<String, com.auto1.pantera.http.resilience.RepoBulkhead> repoBulkheads =
        new ConcurrentHashMap<>();

    /**
     * Supplier of bulkhead tuning sourced from the v2.2 runtime settings
     * cache. Read on every {@link #getOrCreateBulkhead(String)} call so a
     * post-{@link #invalidateBulkheads()} miss rebuilds with the latest
     * {@code http_client.bulkhead.*} values. Defaults to
     * {@link com.auto1.pantera.settings.runtime.BulkheadTuning#defaults()}
     * until {@code VertxMain} wires the real supplier in.
     */
    private volatile java.util.function.Supplier<
        com.auto1.pantera.settings.runtime.BulkheadTuning
    > bulkheadTuningSupplier =
        com.auto1.pantera.settings.runtime.BulkheadTuning::defaults;

    /**
     * Supplier of circuit-breaker settings. Every new {@link AutoBlockRegistry}
     * constructed in {@link #getOrCreateMemberRegistry} receives this supplier
     * so admin-time settings updates (via the system-settings UI) flow into
     * existing registries on the next recorded outcome. Defaults to
     * {@link com.auto1.pantera.http.timeout.AutoBlockSettings#defaults()}
     * when the DB-backed loader is not wired at construction time (tests,
     * legacy boot sequences).
     */
    private final java.util.function.Supplier<
        com.auto1.pantera.http.timeout.AutoBlockSettings
    > circuitBreakerSettings;

    /**
     * Tree-view storage metadata cache shared with the management API (see
     * {@link #storageMetaCache()}), so a delete through either entry point
     * evicts what the tree listing shows.
     */
    private final StorageMetaCache metaCache;

    /**
     * The artifact delete shared with the management API: the
     * repository-path {@code DELETE} of hosted repositories and the cache
     * eviction of proxies run it.
     */
    private final ArtifactDeletion deletion;

    /**
     * Pins of the Terraform provider package sums, shared by every
     * terraform-proxy repository: in the database when there is one (every
     * node sees the same pins), else in memory.
     */
    private final com.auto1.pantera.terraform.ShasumPins shasumPins;

    /**
     * @param settings Pantera settings
     * @param repos Repositories
     * @param tokens Tokens: authentication and generation
     */
    public RepositorySlices(
        final Settings settings,
        final Repositories repos,
        final Tokens tokens
    ) {
        this(
            settings, repos, tokens,
            com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.activeSupplier()
        );
    }

    /**
     * @param settings Pantera settings
     * @param repos Repositories
     * @param tokens Tokens: authentication and generation
     * @param circuitBreakerSettings Supplier returning the current circuit-
     *                               breaker settings; used by
     *                               {@link AutoBlockRegistry} on every
     *                               record to pick up admin-time updates
     */
    public RepositorySlices(
        final Settings settings,
        final Repositories repos,
        final Tokens tokens,
        final java.util.function.Supplier<
            com.auto1.pantera.http.timeout.AutoBlockSettings
        > circuitBreakerSettings
    ) {
        this(settings, repos, tokens, circuitBreakerSettings, CooldownSupport.create(settings));
    }

    /**
     * @param settings Pantera settings
     * @param repos Repositories
     * @param tokens Tokens: authentication and generation
     * @param circuitBreakerSettings Supplier returning the current circuit-
     *                               breaker settings
     * @param cooldown Cooldown service of the repositories
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    RepositorySlices(
        final Settings settings,
        final Repositories repos,
        final Tokens tokens,
        final java.util.function.Supplier<
            com.auto1.pantera.http.timeout.AutoBlockSettings
        > circuitBreakerSettings,
        final CooldownService cooldown
    ) {
        this.circuitBreakerSettings = circuitBreakerSettings;
        this.settings = settings;
        this.metaCache = new StorageMetaCache();
        this.deletion = new ArtifactDeletion(
            settings == null ? null : settings.artifactIndex(), this.metaCache
        );
        this.shasumPins = RepositorySlices.shasumPins(settings);
        this.repos = repos;
        this.tokens = tokens;
        this.cooldown = cooldown;
        this.cooldownMetadata = CooldownSupport.createMetadataService(this.cooldown, settings);
        // Register per-repo cooldown durations from repo configurations;
        // kept in sync on every repository change by invalidateRepo().
        this.cooldownOverrides = settings == null || settings.cooldown() == null
            ? null : new RepoConfigCooldownOverrides(settings.cooldown());
        if (repos != null && this.cooldownOverrides != null) {
            for (final RepoConfig cfg : repos.configs()) {
                this.cooldownOverrides.sync(cfg.name(), RepositorySlices.cooldownDuration(cfg));
            }
        }
        this.sharedClients = new SharedJettyClients();
        // Load negative cache config once at construction time.
        // Reads repo-negative first; falls back to group-negative with deprecation WARN.
        this.negativeCacheConfig = loadNegativeCacheConfig(settings);
        // Cross-instance invalidation: wire the pub/sub channel when
        // Valkey is configured so an upload on instance A drops L1 on
        // every peer. Without this, peer L1 entries serve stale 404s
        // for the negative TTL (default 5 minutes) after an upload.
        // Same pattern as CooldownSupport wires for cooldown caches.
        final com.auto1.pantera.cache.CacheInvalidationPubSub negPubsub =
            settings == null ? null : settings.cacheInvalidationPubSub().orElse(null);
        this.sharedNegativeCache = new NegativeCache(this.negativeCacheConfig, negPubsub);
        com.auto1.pantera.http.cache.NegativeCacheRegistry.instance()
            .setSharedCache(this.sharedNegativeCache);
        this.slices = CacheBuilder.newBuilder()
            .maximumSize(500)
            .expireAfterAccess(30, java.util.concurrent.TimeUnit.MINUTES)
            .removalListener(
                (RemovalListener<SliceKey, SliceValue>) notification -> notification.getValue()
                    .client()
                    .ifPresent(SharedJettyClients.Lease::close)
            )
            .build(
                new CacheLoader<>() {
                    @Override
                    public SliceValue load(final SliceKey key) {
                        // Should not normally be used as we avoid caching NOT_FOUND entries
                        return resolve(key.name(), key.port(), 0).orElseGet(
                            () -> new SliceValue(
                                new SliceSimple(
                                    () -> ResponseBuilder.notFound()
                                        .textBody(
                                            String.format(
                                                "Repository '%s' not found",
                                                key.name().string()
                                            )
                                        )
                                        .build()
                                ),
                                Optional.empty()
                            )
                        );
                    }
                }
            );
    }

    /**
     * Resolve slice by name and port (top-level call with depth=0).
     * @param name Repository name
     * @param port Server port
     * @return Resolved slice
     */
    public Slice slice(final Key name, final int port) {
        return slice(name, port, 0);
    }

    /**
     * Resolve slice by name, port, and nesting depth.
     * @param name Repository name
     * @param port Server port
     * @param depth Nesting depth (0 for top-level, incremented in nested groups)
     * @return Resolved slice
     */
    public Slice slice(final Key name, final int port, final int depth) {
        // Every dispatch to a repository goes through here: the main pipeline
        // (SliceByPath), dedicated-port servers and group member walks. The
        // storage lock namespace (.pantera-locks/) is refused for all of them
        // before any adapter can turn such a path into a storage key.
        return new ReservedPathSlice(this.resolved(name, port, depth));
    }

    /**
     * The repository slice itself, from the cache or freshly resolved.
     *
     * @param name Repository name
     * @param port Port
     * @param depth Group nesting depth
     * @return Slice
     */
    private Slice resolved(final Key name, final int port, final int depth) {
        final SliceKey skey = new SliceKey(name, port);
        final SliceValue cached = this.slices.getIfPresent(skey);
        if (cached != null) {
            EcsLogger.debug("com.auto1.pantera.settings")
                .message("Repository slice resolved from cache")
                .eventCategory("web")
                .eventAction("slice_resolve")
                .eventOutcome("success")
                .field("repository.name", name.string())
                .field("url.port", port)
                .field("log.source", "application")
                .log();
            return cached.slice();
        }
        final Optional<SliceValue> resolved = resolve(name, port, depth);
        if (resolved.isPresent()) {
            this.slices.put(skey, resolved.get());
            EcsLogger.debug("com.auto1.pantera.settings")
                .message("Repository slice resolved and cached from config")
                .eventCategory("web")
                .eventAction("slice_resolve")
                .eventOutcome("success")
                .field("repository.name", name.string())
                .field("url.port", port)
                .field("log.source", "application")
                .log();
            return resolved.get().slice();
        }
        // Not found is NOT cached to allow dynamic repo addition without restart.
        // Logged at INFO (v2.1.4 WI-00): this is a client-config error, not a
        // Pantera failure — clients misconfigured with stale repo names produce
        // a steady stream that was previously drowning WARN output (§1.7 F2.2).
        EcsLogger.info("com.auto1.pantera.settings")
            .message("Repository not found in configuration")
            .eventCategory("web")
            .eventAction("slice_resolve")
            .eventOutcome("failure")
            .field("repository.name", name.string())
            .field("url.port", port)
            .field("log.source", "application")
            .log();
        return new SliceSimple(
            () -> ResponseBuilder.notFound()
                .textBody(String.format("Repository '%s' not found", name.string()))
                .build()
        );
    }

    /**
     * Resolve {@link Slice} by provided configuration.
     *
     * @param name Repository name
     * @param port Repository port
     * @param depth Nesting depth for group repositories
     * @return Slice for repo
     */
    private Optional<SliceValue> resolve(final Key name, final int port, final int depth) {
        Optional<RepoConfig> opt = repos.config(name.string());
        if (opt.isPresent()) {
            final RepoConfig cfg = opt.get();
            if (cfg.port().isEmpty() || cfg.port().getAsInt() == port) {
                return Optional.of(sliceFromConfig(cfg, port, depth));
            }
        }
        return Optional.empty();
    }

    /**
     * Invalidate all cached slices for repository name across all ports.
     * @param name Repository name
     */
    public void invalidateRepo(final String name) {
        final Set<String> stale = new HashSet<>();
        stale.add(name);
        final Set<String> groups = this.groupsEmbedding(name);
        stale.addAll(groups);
        this.slices.asMap().keySet().stream()
            .filter(k -> stale.contains(k.name().string()) || this.aliasOf(k.name().string(), stale))
            .forEach(this.slices::invalidate);
        // The rebuilt slice re-registers its raw-metadata revalidation hook;
        // until then the admin refresh must not drive the stale instance.
        com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators.instance().remove(name);
        if (!groups.isEmpty()) {
            EcsLogger.info("com.auto1.pantera")
                .message(
                    "Repository changed; groups embedding it are rebuilt on next request: "
                        + String.join(", ", new java.util.TreeSet<>(groups))
                )
                .eventCategory("configuration")
                .eventAction("group_member_config_change")
                .eventOutcome("success")
                .field("repository.name", name)
                .field("log.source", "application")
                .log();
        }
        this.syncCooldownOverride(name);
    }

    /**
     * Whether a cached slice name is a former name of one of the given
     * repositories: a slice requested under a routable alias is cached under
     * the alias and must go stale with its repository.
     * @param cached Name the slice is cached under
     * @param stale Repository names being invalidated
     * @return True when the name routes to one of them
     */
    private boolean aliasOf(final String cached, final Set<String> stale) {
        return this.repos != null && this.repos.config(cached)
            .map(cfg -> !cfg.name().equals(cached) && stale.contains(cfg.name()))
            .orElse(false);
    }

    /**
     * Drop the runtime state kept under a repository name that no longer
     * names this repository (deleted, or renamed away): its slices, its
     * group-member breaker, its bulkhead and its negative-cache entries. A
     * repository created later under the same name starts clean.
     * @param name Former repository name
     */
    public void forgetRepo(final String name) {
        this.slices.asMap().keySet().stream()
            .filter(k -> k.name().string().equals(name))
            .forEach(this.slices::invalidate);
        this.memberRegistries.remove(name);
        if (this.repoBulkheads.remove(name) != null) {
            com.auto1.pantera.http.resilience.RepoBulkheadRegistry.instance().deregister(name);
        }
        com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators.instance().remove(name);
        this.negativeCache().invalidateMatching(key -> name.equals(key.scope()))
            .exceptionally(
                err -> {
                    EcsLogger.warn("com.auto1.pantera")
                        .message("Negative cache entries of a removed repository name were not all dropped; they expire by TTL")
                        .eventCategory("configuration")
                        .eventAction("repository_forget")
                        .eventOutcome("failure")
                        .field("repository.name", name)
                        .error(err)
                        .field("log.source", "application")
                        .log();
                    return null;
                }
            );
    }

    /**
     * Member slice that serves through the repository's CURRENT slice,
     * resolved on every request, so a group embedding it follows the
     * repository's config changes. Its requests are marked as a group's
     * member calls ({@link com.auto1.pantera.group.MemberCallSlice}) that
     * carry the calling group's anonymous-read decision.
     *
     * @param name Repository name
     * @param port Server port
     * @param group Calling group's anonymous-access policy
     * @param groupName Calling group's name
     * @param readLike Requests of the group that read in meaning
     * @return Delegating slice
     */
    private Slice currentSlice(
        final String name, final int port,
        final AnonymousAccessSlice.Policy group, final String groupName,
        final com.auto1.pantera.http.rt.RtRule readLike
    ) {
        final Key key = new Key.From(name);
        return new com.auto1.pantera.group.MemberCallSlice(
            (line, headers, body) -> this.slice(key, port, 0).response(line, headers, body),
            group, groupName, readLike
        );
    }

    /**
     * Group repositories that embed {@code name}, directly or through
     * nested groups. A group caches its flattened member list, so a nested
     * group's membership change must rebuild every enclosing group.
     *
     * @param name Repository name
     * @return Names of the enclosing groups
     */
    private Set<String> groupsEmbedding(final String name) {
        final Set<String> found = new HashSet<>();
        if (this.repos == null) {
            return found;
        }
        final java.util.Deque<String> pending = new java.util.ArrayDeque<>();
        pending.push(name);
        while (!pending.isEmpty()) {
            final String current = pending.pop();
            for (final RepoConfig cfg : this.repos.configs()) {
                if (cfg.type() != null && cfg.type().endsWith("-group")
                    && cfg.members().contains(current) && found.add(cfg.name())) {
                    pending.push(cfg.name());
                }
            }
        }
        found.remove(name);
        return found;
    }

    /**
     * Re-apply a repository's own {@code cooldown.duration} after it was
     * created, edited, moved or deleted. When the effective window changes,
     * cached cooldown decisions and the repository's filtered metadata are
     * dropped so the new window applies to the next request.
     * @param name Repository name
     */
    private void syncCooldownOverride(final String name) {
        if (this.cooldownOverrides == null || this.repos == null) {
            return;
        }
        final Optional<RepoConfig> cfg = this.repos.config(name);
        final Optional<java.time.Duration> duration =
            cfg.flatMap(RepositorySlices::cooldownDuration);
        if (this.cooldownOverrides.sync(name, duration)) {
            cfg.ifPresent(conf -> this.cooldownMetadata.invalidateAll(conf.type(), name));
            final com.auto1.pantera.cooldown.cache.CooldownCache decisions =
                CooldownSupport.extractCache(this.cooldown);
            if (decisions != null) {
                decisions.invalidateRepo(name);
            }
            EcsLogger.info("com.auto1.pantera")
                .message(
                    duration.map(
                        value -> "Repository cooldown window set from its config: " + value
                    ).orElse("Repository cooldown window from its config removed")
                )
                .eventCategory("configuration")
                .eventAction("repo_cooldown_override_sync")
                .eventOutcome("success")
                .field("repository.name", name)
                .field("log.source", "application")
                .log();
            this.alignCooldownBlocks(name);
        }
    }

    /**
     * Bring the stored cooldown blocks in line with the window a
     * repository's config now gives it. The blocks were made under the
     * earlier window; a block that cannot be changed here follows on the
     * next request for its version.
     * @param name Repository whose window changed
     */
    private void alignCooldownBlocks(final String name) {
        java.util.concurrent.CompletableFuture<
            com.auto1.pantera.cooldown.api.BlockAlignment
        > aligned;
        try {
            aligned = this.cooldown.alignBlocks("system");
        } catch (final RuntimeException ex) {
            aligned = java.util.concurrent.CompletableFuture.failedFuture(ex);
        }
        aligned.exceptionally(
            err -> {
                EcsLogger.warn("com.auto1.pantera")
                    .message(
                        "Cooldown blocks were not brought in line with the repository's"
                            + " new window; each follows on the next request for its version"
                    )
                    .eventCategory("configuration")
                    .eventAction("cooldown_blocks_align")
                    .eventOutcome("failure")
                    .field("repository.name", name)
                    .error(err)
                    .field("log.source", "application")
                    .log();
                return com.auto1.pantera.cooldown.api.BlockAlignment.NONE;
            }
        );
    }

    /**
     * A repository's configured cooldown window; an unparsable value is
     * logged and ignored rather than failing the repository.
     * @param cfg Repository config
     * @return Duration, empty when absent or invalid
     */
    private static Optional<java.time.Duration> cooldownDuration(final RepoConfig cfg) {
        try {
            return cfg.cooldownDuration();
        } catch (final java.time.format.DateTimeParseException bad) {
            EcsLogger.warn("com.auto1.pantera")
                .message("Ignoring invalid repository cooldown.duration")
                .eventCategory("configuration")
                .eventAction("repo_cooldown_override_sync")
                .eventOutcome("failure")
                .field("repository.name", cfg.name())
                .error(bad)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
    }

    public void enableJettyMetrics(final MeterRegistry registry) {
        this.sharedClients.enableMetrics(registry);
    }

    /**
     * Drop every cached upstream Jetty client so subsequent
     * {@link SharedJettyClients#acquire(HttpClientSettings)} calls miss
     * the cache and rebuild with the latest static settings snapshot.
     *
     * <p>Active leases keep using their existing client until released —
     * the eviction marks each {@code SharedClient} so the per-lease
     * {@code release()} path stops the client when its last lease closes.
     * Subsequent acquires after this method returns will see new clients
     * built fresh.</p>
     *
     * <p><b>Slow-drain semantics (intentional).</b> The slice
     * {@link com.google.common.cache.LoadingCache} held in this class
     * caches per-repo lease references; warm slices keep using their
     * already-acquired clients until the slice cache itself evicts (the
     * 30-minute idle-eviction TTL applied via
     * {@code .expireAfterAccess(30, MINUTES)} in the slice-cache builder)
     * or a settings change triggers a slice rebuild. We deliberately do
     * not force-evict warm slices here: doing so would interrupt in-flight
     * upstream requests on those leases.</p>
     */
    public void invalidateUpstreamClients() {
        this.sharedClients.invalidateAll();
    }

    /**
     * Install (or replace) the supplier from which
     * {@link #getOrCreateBulkhead(String)} reads bulkhead tuning. Called by
     * the {@code VertxMain} boot wiring once the runtime settings cache is
     * available; tests and legacy boot paths can leave the default in place.
     *
     * @param supplier Non-null supplier returning the current snapshot.
     */
    public void setBulkheadTuningSupplier(
        final java.util.function.Supplier<
            com.auto1.pantera.settings.runtime.BulkheadTuning
        > supplier
    ) {
        this.bulkheadTuningSupplier = java.util.Objects.requireNonNull(supplier, "supplier");
    }

    /**
     * Replace every per-repo bulkhead by one built from the current
     * {@link com.auto1.pantera.settings.runtime.BulkheadTuning} snapshot.
     *
     * <p>A repository serves through a cached slice that finds its bulkhead
     * by name on each request, so the replacement is registered here, under
     * the same name, before the old bulkhead is closed. Dropping it without a
     * replacement would leave the repository without any limit until its
     * slice is rebuilt. Operations admitted by the old bulkhead finish
     * normally, and those still waiting for one of its permits are let
     * through.
     *
     * <p>Called from the boot wiring's {@code RuntimeSettingsCache} listener
     * on every {@code http_client.bulkhead.*} change.
     */
    public void invalidateBulkheads() {
        final java.util.List<com.auto1.pantera.http.resilience.RepoBulkhead> replaced =
            new java.util.ArrayList<>(this.repoBulkheads.values());
        this.repoBulkheads.clear();
        for (final com.auto1.pantera.http.resilience.RepoBulkhead bh : replaced) {
            this.getOrCreateBulkhead(bh.repo());
            bh.close();
        }
        EcsLogger.info("com.auto1.pantera")
            .message("Per-repo bulkheads replaced from current tuning: " + replaced.size())
            .eventCategory("configuration")
            .eventAction("bulkhead_invalidate")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * Shared cooldown metadata filtering service. Exposed so the boot wiring
     * can flush filter envelopes (L1 and L2) when cooldown settings change.
     *
     * @return the live {@link com.auto1.pantera.cooldown.metadata.CooldownMetadataService}
     *     instance, or a no-op when cooldown is disabled
     */
    public com.auto1.pantera.cooldown.metadata.CooldownMetadataService cooldownMetadataService() {
        return this.cooldownMetadata;
    }

    /**
     * Pre-build slices for every configured repository so their shared Jetty
     * clients finish starting before request traffic begins. Without this,
     * the first request for an uninitialized repo blocks its event-loop thread
     * inside {@code SharedClient.client()} on the {@code startFuture.join()}
     * until SSL context setup and connection-pool construction complete
     * (~100–500 ms).
     *
     * <p>Must be called from startup code (never an event-loop thread). The
     * call builds slices sequentially; slice construction is cheap — the real
     * cost is in async Jetty start which happens on {@code RESOLVE_EXECUTOR}
     * in parallel across all acquired clients, and is then awaited once.
     *
     * @param timeout Maximum time to wait for all clients to finish starting.
     */
    public void warmUp(final java.time.Duration timeout) {
        if (this.repos == null) {
            return;
        }
        int warmed = 0;
        for (final RepoConfig cfg : this.repos.configs()) {
            final int port = cfg.port().orElse(0);
            try {
                this.slice(new Key.From(cfg.name()), port);
                warmed += 1;
            } catch (final RuntimeException ex) {
                EcsLogger.warn("com.auto1.pantera.settings")
                    .message("Repository slice warm-up failed")
                    .eventCategory("configuration")
                    .eventAction("slice_warmup")
                    .eventOutcome("failure")
                    .field("repository.name", cfg.name())
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
        }
        this.sharedClients.awaitAllStarted(timeout);
        EcsLogger.info("com.auto1.pantera.settings")
            .message("Repository slices warmed up (count=" + warmed + ")")
            .eventCategory("configuration")
            .eventAction("slice_warmup")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
    }

    /**
     * Access underlying repositories registry.
     *
     * @return Repositories instance
     */
    public Repositories repositories() {
        return this.repos;
    }

    /**
     * Token authentication shared with the routing layer so the bare
     * {@code /v2/} Docker ping accepts the same Bearer / token-as-password
     * credentials as the repository-scoped Docker endpoints
     * ({@code docker login} validates against {@code /v2/}).
     *
     * @return Token authentication
     */
    public TokenAuthentication tokenAuth() {
        return this.tokens.auth();
    }

    /**
     * Shared {@link NegativeCache} bean. The 404 cache is populated by every
     * proxy adapter; this accessor remains so a future observed-coordinate
     * prewarming subsystem (Phase 4c, 2.3.0) can share the same cache without
     * a redesign. Never null after construction.
     *
     * @return shared NegativeCache instance.
     * @since 2.2.0
     */
    public NegativeCache negativeCache() {
        return this.sharedNegativeCache;
    }

    /**
     * Tree-view storage metadata cache of the repository-path deletes;
     * the management API's tree listing and artifact deletes must use this
     * same instance.
     *
     * @return Shared storage metadata cache
     */
    public StorageMetaCache storageMetaCache() {
        return this.metaCache;
    }

    /**
     * Group-member circuit-breaker status of a repository, read without
     * creating breaker state (admin diagnostics).
     *
     * @param name Repository name
     * @return {@code online}, {@code blocked} or {@code probing}
     */
    public String memberBreakerStatus(final String name) {
        final AutoBlockRegistry registry = this.memberRegistries.get(name);
        return registry == null ? "online" : registry.status(name);
    }

    /**
     * Upstream HTTP circuit breakers of a proxy's remotes that already have
     * state, read without creating any (admin diagnostics).
     *
     * @param name Repository name
     * @return Breaker states
     */
    public java.util.List<com.auto1.pantera.api.v1.admin.BreakerProbe.Upstream> upstreamBreakers(
        final String name
    ) {
        final Optional<RepoConfig> cfg = this.repos.config(name);
        if (cfg.isEmpty() || !cfg.get().type().endsWith("-proxy")) {
            return java.util.List.of();
        }
        final Optional<JettyClientSlices> client = this.sharedClients.peek(
            cfg.get().httpClientSettings().orElseGet(this.settings::httpClientSettings)
        );
        if (client.isEmpty()) {
            return java.util.List.of();
        }
        final java.util.List<com.auto1.pantera.api.v1.admin.BreakerProbe.Upstream> out =
            new java.util.ArrayList<>();
        for (final com.auto1.pantera.http.client.RemoteConfig remote : cfg.get().remotes()) {
            final java.net.URI uri = remote.uri();
            final boolean secure = "https".equalsIgnoreCase(uri.getScheme());
            final int port = uri.getPort() > 0 ? uri.getPort() : (secure ? 443 : 80);
            final String key = (secure ? "https://" : "http://") + uri.getHost() + ':' + port;
            client.get().circuitBreakerRegistry().find(key).ifPresent(
                breaker -> out.add(new com.auto1.pantera.api.v1.admin.BreakerProbe.Upstream(
                    key, breaker.isOpen(),
                    java.util.Optional.ofNullable(breaker.timeRemaining())
                        .map(java.time.Duration::toSeconds).orElse(0L)
                ))
            );
        }
        return out;
    }

    /**
     * Cooldown service used by the proxy adapters.
     *
     * @return shared CooldownService.
     * @since 2.2.0
     */
    public CooldownService cooldownService() {
        return this.cooldown;
    }

    /**
     * Pins of the Terraform provider package sums: in the database when
     * there is one.
     *
     * @param settings Settings, null in some tests
     * @return Pins
     */
    private static com.auto1.pantera.terraform.ShasumPins shasumPins(final Settings settings) {
        final Optional<javax.sql.DataSource> database;
        if (settings == null) {
            database = Optional.empty();
        } else {
            database = settings.artifactsDatabase();
        }
        return database.<com.auto1.pantera.terraform.ShasumPins>map(
            com.auto1.pantera.db.dao.JdbcShasumPins::new
        ).orElseGet(com.auto1.pantera.terraform.InMemoryShasumPins::new);
    }

    /**
     * Cooldown window of a terraform-proxy repository, read on every
     * request so a change of the settings applies at once.
     *
     * @param name Repository name
     * @return The window; zero when cooldown is off for the repository
     */
    private Duration terraformWindow(final String name) {
        final CooldownSettings cds = this.settings == null ? null : this.settings.cooldown();
        final Duration window;
        if (cds == null || !cds.effectiveEnabled("terraform-proxy", name)) {
            window = Duration.ZERO;
        } else {
            window = cds.effectiveMinimumAllowedAge("terraform-proxy", name);
        }
        return window;
    }

    private Optional<Queue<ArtifactEvent>> artifactEvents() {
        return this.settings.artifactMetadata()
            .map(MetadataEventQueues::eventQueue);
    }

    private SliceValue sliceFromConfig(final RepoConfig cfg, final int port, final int depth) {
        Slice slice;
        SharedJettyClients.Lease clientLease = null;
        JettyClientSlices clientSlices = null; // NOPMD CloseResource - lifecycle owned by clientLease (closed in finally); this is just an alias to lease.client()
        try {
            // T-P12: ensure every proxy-shaped repo has a per-repo
            // bulkhead registered so BaseCachedProxySlice.response()
            // discovers a gate by repoName. The check is cheap (string
            // suffix); local-only repos skip entirely. The bulkhead is
            // created lazily via computeIfAbsent so this is safe to
            // call on every hot-reload of the config.
            if (cfg.type() != null && cfg.type().endsWith("-proxy")) {
                getOrCreateBulkhead(cfg.name());
            }
            switch (cfg.type()) {
            case "file":
                slice = browsableTrimPathSlice(
                    this.hostedDelete(
                        cfg,
                        new FilesSlice(
                            cfg.storage(),
                            securityPolicy(),
                            authentication(),
                            tokens.auth(),
                            cfg.name(),
                            artifactEvents(),
                            cfg.downloadPolicy(),
                            cfg.immutable()
                        )
                    ),
                    cfg
                );
                break;
            case "file-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                // SECURITY (2.2.9): CombinedAuthzSliceWrap mirrors php-proxy /
                // maven-proxy / go-proxy. file-proxy was the ONLY proxy type
                // wired without it: the outer AnonymousAccessSlice gate only
                // challenges requests with NO Authorization header and defers
                // validation downstream, so `Authorization: Bearer garbage`
                // sailed straight into the upstream fetch of a deny-by-default
                // private mirror (read + cache population, no credentials).
                final Slice fileProxySlice = new CombinedAuthzSliceWrap(
                    new TimeoutSlice(
                        new FileProxy(clientSlices, cfg, artifactEvents(), this.cooldown),
                        settings.httpClientSettings().proxyTimeout()
                    ),
                    authentication(),
                    tokens.auth(),
                    new OperationControl(
                        securityPolicy(),
                        new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                    )
                );
                // A listing (path ending with a slash) shows the cache and never
                // asks the upstream: FileProxySlice lists the storage in plain
                // text and answers a browser 404, so BrowsableSlice renders its
                // HTML index of the same storage, behind the same credentials.
                // Without storage (valid: nothing is cached) there is no cache
                // to list and the upstream answers listings, as in 2.2.20.
                if (cfg.storageOpt().isPresent()) {
                    slice = browsableTrimPathSlice(this.proxyEvict(cfg, fileProxySlice), cfg);
                } else {
                    slice = trimmed(cfg, this.proxyEvict(cfg, fileProxySlice));
                }
                break;
            case "terraform-proxy":
                clientLease = jettyClientSlices(cfg); // NOPMD CloseResource - lifecycle owned by clientLease (closed in finally/exception handlers)
                clientSlices = clientLease.client();
                // Terraform and OpenTofu CLIs fetch providers anonymously from the
                // download URLs of the registry answers, so the repository requires
                // anonymous_read (checked on save); an Authorization header that is
                // present is still validated, as for every other proxy type.
                // A listing under /releases/ shows the cache and never asks an
                // upstream: ReleasesSlice lists the storage in plain text and
                // answers a browser 404, so BrowsableSlice renders its HTML index
                // of the same storage, behind the same credentials (as file-proxy).
                // Only /releases is browsable: the registry routes keep their 404s.
                slice = trimmed(cfg, this.releasesBrowsable(
                    this.proxyEvict(
                        cfg,
                        new CombinedAuthzSliceWrap(
                            new TimeoutSlice(
                                new com.auto1.pantera.adapters.terraform.TerraformProxy(
                                    clientSlices, cfg, artifactEvents(), this.cooldown,
                                    this.shasumPins, () -> terraformWindow(cfg.name()),
                                    Duration.ofSeconds(
                                        settings.httpClientSettings().proxyTimeout()
                                    )
                                ),
                                settings.httpClientSettings().proxyTimeout()
                            ),
                            authentication(),
                            tokens.auth(),
                            new OperationControl(
                                securityPolicy(),
                                new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                            )
                        )
                    ),
                    cfg
                ));
                break;
            case "npm":
                // `url:` is OPTIONAL for hosted npm since 2.2.6: when absent the
                // client-facing base for dist.tarball and the .npmrc registry line
                // is resolved per request (stamped base -> client_base_url setting
                // -> request origin), which is what lets one hosted repository be
                // served over more than one hostname. A configured url: still wins
                // and still pins every client to that host.
                // Only tarball paths take the generic delete: unpublish,
                // -rev and dist-tag deletes stay with NpmSlice.
                slice = browsableTrimPathSlice(
                    this.hostedDelete(
                        cfg,
                        new NpmSlice(
                            RepositorySlices.optionalUrl(cfg), cfg.storage(), securityPolicy(), authentication(), tokens.auth(), tokens, cfg.name(), artifactEvents(), true,
                            this.settings.syncArtifactIndexer(), this.settings.artifactIndex(),
                            // WS1.7: only .tgz tarballs redirect; packuments and every
                            // metadata route always stream.
                            cfg.downloadPolicy(), cfg.immutable()
                        ),
                        path -> RepositorySlices.NPM_TARBALL.matcher(path).matches()
                    ),
                    cfg
                );
                break;
            case "gem":
                slice = browsableTrimPathSlice(
                    this.hostedDelete(cfg, new GemSlice(
                        cfg.storage(),
                        securityPolicy(),
                        authentication(),
                        tokens.auth(),
                        cfg.name(),
                        artifactEvents(),
                        this.settings.syncArtifactIndexer(),
                        cfg.downloadPolicy(),
                        cfg.immutable()
                    )),
                    cfg
                );
                break;
            case "helm":
                // The chart API (DELETE /charts/<name>/<version>) stays
                // native; any other path (a .tgz, index.yaml) is generic.
                slice = browsableTrimPathSlice(
                    this.hostedDelete(
                        cfg,
                        new HelmSlice(
                            cfg.storage(), cfg.url().toString(), securityPolicy(), authentication(), tokens.auth(), cfg.name(), artifactEvents(),
                            this.settings.syncArtifactIndexer(), cfg.downloadPolicy(), cfg.immutable()
                        ),
                        path -> !RepositorySlices.HELM_CHART_API.matcher(path).matches()
                    ),
                    cfg
                );
                break;
            case "rpm":
                // Native DELETE (repodata upkeep) + search-index cascade.
                slice = browsableTrimPathSlice(
                    this.nativeDelete(
                        cfg,
                        new RpmSlice(cfg.storage(), securityPolicy(), authentication(),
                            tokens.auth(), new com.auto1.pantera.rpm.RepoConfig.FromYaml(cfg.settings(), cfg.name()),
                            artifactEvents(),
                            this.settings.syncArtifactIndexer(),
                            // WS1.7: only .rpm/.drpm package bytes redirect; repodata streams.
                            cfg.downloadPolicy(), cfg.immutable())
                    ),
                    cfg
                );
                break;
            case "php":
                // url: is optional: served dist/metadata links are re-rooted per
                // request (ComposerBaseUrl); a configured url: only fixes the base
                // stored for new uploads and still wins for every client.
                final Optional<String> phpUrl = cfg.settings()
                    .flatMap(yaml -> Optional.ofNullable(yaml.string("url")))
                    .or(() -> RepositorySlices.optionalUrl(cfg).map(java.net.URL::toString));
                // The alias is stripped OUTSIDE the generic delete, so a
                // DELETE through /direct-dists/<x> removes the key <x> that
                // a GET of the same URL serves; plain storage-key paths are
                // left as they are.
                slice = browsableTrimPathSlice(
                    new PathPrefixStripSlice(
                        this.hostedDelete(cfg, new PhpComposer(
                            new AstoRepository(
                                cfg.storage(),
                                phpUrl,
                                Optional.of(cfg.name())
                            ),
                            securityPolicy(),
                            authentication(),
                            tokens.auth(),
                            cfg.name(),
                            artifactEvents(),
                            this.settings.syncArtifactIndexer(),
                            this.settings.artifactIndex(),
                            // WS1.7: only the dist-archive download redirects;
                            // packages.json / provider metadata always stream.
                            cfg.downloadPolicy(),
                            cfg.immutable(),
                            new ComposerBaseUrl(phpUrl, cfg.name())
                        )),
                        "direct-dists"
                    ),
                    cfg
                );
                break;
            case "php-proxy":
                clientLease = jettyClientSlices(cfg); // NOPMD CloseResource - lifecycle owned by clientLease (closed in finally/exception handlers)
                clientSlices = clientLease.client();
                // CombinedAuthzSliceWrap mirrors go-proxy: without it, any
                // request carrying ANY Authorization header sailed past the
                // AnonymousAccessSlice gate (which only challenges requests
                // with NO credentials) into a chain that never validated
                // them — php-proxy was effectively unauthenticated.
                // The alias is stripped OUTSIDE the eviction, so a DELETE
                // through /direct-dists/<x> evicts what a GET of it caches.
                slice = trimmed(cfg, new PathPrefixStripSlice(
                    this.proxyEvict(
                        cfg,
                        new CombinedAuthzSliceWrap(
                            new TimeoutSlice(
                                new ComposerProxy(
                                    clientSlices,
                                    cfg,
                                    settings.artifactMetadata().flatMap(queues -> queues.proxyEventQueues(cfg)),
                                    this.cooldown
                                ),
                                settings.httpClientSettings().proxyTimeout()
                            ),
                            authentication(),
                            tokens.auth(),
                            new OperationControl(
                                securityPolicy(),
                                new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                            )
                        )
                    ),
                    "direct-dists"
                ));
                break;
            case "nuget":
                // DELETE /package/<id>/<version> (dotnet nuget delete) stays
                // native; every other path is the generic delete.
                slice = browsableTrimPathSlice(
                    this.hostedDelete(
                        cfg,
                        new NuGet(
                            cfg.url(), new com.auto1.pantera.nuget.AstoRepository(cfg.storage()),
                            securityPolicy(), authentication(), tokens.auth(), cfg.name(), artifactEvents(),
                            // WS1.7: only .nupkg/.snupkg content redirects; service
                            // index / registration / versions / search stream.
                            this.settings.syncArtifactIndexer(), cfg.downloadPolicy(),
                            cfg.immutable()
                        ),
                        path -> !"/package".equals(path) && !path.startsWith("/package/")
                    ),
                    cfg
                );
                break;
            case "gradle":
            case "maven":
                slice = browsableTrimPathSlice(
                    this.hostedDelete(
                        cfg,
                        new MavenSlice(cfg.storage(), securityPolicy(),
                            authentication(), tokens.auth(), cfg.name(), artifactEvents(),
                            this.settings.syncArtifactIndexer(),
                            // WS4-maven.1/.2: per-repo verifyPgp; release
                            // immutability is the repository's `immutable`
                            // setting (deprecated alias: releaseImmutable).
                            new com.auto1.pantera.maven.http.MavenHostedPolicy(
                                cfg.verifyPgp(), cfg.immutable()
                            ),
                            // WS1.7: only real binary-artifact GETs redirect;
                            // maven-metadata.xml + checksum/signature sidecars stream.
                            cfg.downloadPolicy())
                    ),
                    cfg
                );
                break;
            case "gradle-proxy":
            case "maven-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                final Slice mavenProxySlice = new CombinedAuthzSliceWrap(
                    new TimeoutSlice(
                        new MavenProxy(
                            clientSlices,
                            cfg,
                            settings.artifactMetadata().flatMap(queues -> queues.proxyEventQueues(cfg)),
                            this.cooldown,
                            this.cooldownMetadata
                        ),
                        settings.httpClientSettings().proxyTimeout()
                    ),
                    authentication(),
                    tokens.auth(),
                    new OperationControl(
                        securityPolicy(),
                        new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                    )
                );
                // Browsing disabled for proxy repos - files are fetched on-demand from upstream
                // Directory structure is not meaningful for proxies
                slice = trimmed(cfg, this.proxyEvict(cfg, mavenProxySlice));
                break;
            case "go":
                slice = browsableTrimPathSlice(
                    this.hostedDelete(cfg, new GoSlice(
                        cfg.storage(),
                        securityPolicy(),
                        authentication(),
                        tokens.auth(),
                        cfg.name(),
                        artifactEvents(),
                        this.settings.syncArtifactIndexer(),
                        cfg.downloadPolicy(),
                        cfg.immutable()
                    )),
                    cfg
                );
                break;
            case "go-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                slice = trimmed(cfg, this.proxyEvict(
                    cfg,
                    new CombinedAuthzSliceWrap(
                        new TimeoutSlice(
                            new GoProxy(
                                clientSlices,
                                cfg,
                                settings.artifactMetadata().flatMap(queues -> queues.proxyEventQueues(cfg)),
                                this.cooldown
                            ),
                            settings.httpClientSettings().proxyTimeout()
                        ),
                        authentication(),
                        tokens.auth(),
                        new OperationControl(
                            securityPolicy(),
                            new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                        )
                    )
                ));
                break;
            case "npm-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                final Slice npmProxySlice = new TimeoutSlice(
                    new com.auto1.pantera.adapters.npm.NpmProxyAdapter(
                        clientSlices,
                        cfg,
                        settings.artifactMetadata().flatMap(queues -> queues.proxyEventQueues(cfg)),
                        this.cooldown,
                        this.cooldownMetadata
                    ),
                    settings.httpClientSettings().proxyTimeout()
                );
                // npm-proxy routing: audits and downloads need read access,
                // login is answered by Pantera, other user management is refused.
                // A DELETE of a package path evicts its cached copy; the
                // registry's own /-/ namespace and unpublish (-rev) paths
                // keep their answers (declined / 405).
                slice = trimmed(cfg, this.proxyEvict(
                    cfg,
                    new com.auto1.pantera.http.rt.SliceRoute(
                    // Audit - forwarded to the remotes; SecurityAuditProxySlice
                    // strips the client's headers.
                    this.npmAuditRoute(cfg, npmProxySlice),
                    // npm login / whoami / profile get are answered by
                    // Pantera itself (they concern the Pantera identity, not
                    // the upstream); other user management is refused.
                    // NOTE: Do NOT block generic /auth paths - they conflict with scoped packages
                    // like @verdaccio/auth. Standard NPM auth uses /-/user/ and /-/v1/login.
                    this.npmAccountRoute(cfg, "proxy"),
                    // WS-A: npm token/hook/team have no supported surface on
                    // this registry (any method); npm org is only declined
                    // for its write verbs -- GET (e.g. "npm org ls") is a
                    // genuine upstream passthrough and must keep falling
                    // through to the FALLBACK route below. Mirrors the
                    // local-mode wiring in NpmSlice so local/proxy/group
                    // answer identically. See
                    // repositories/npm.md#unsupported-endpoints.
                    this.declinedNpmRoute(
                        new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/tokens.*"),
                        "npm token management", Action.Standard.READ, cfg.name()
                    ),
                    this.declinedNpmRoute(
                        new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/hooks.*"),
                        "npm registry webhooks", Action.Standard.READ, cfg.name()
                    ),
                    this.declinedNpmRoute(
                        new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/team/.*"),
                        "npm team management", Action.Standard.READ, cfg.name()
                    ),
                    this.declinedNpmRoute(
                        new com.auto1.pantera.http.rt.RtRule.All(
                            new com.auto1.pantera.http.rt.RtRule.Any(
                                com.auto1.pantera.http.rt.MethodRule.PUT,
                                com.auto1.pantera.http.rt.MethodRule.POST,
                                com.auto1.pantera.http.rt.MethodRule.DELETE
                            ),
                            new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/org/.*")
                        ),
                        "npm organization management", Action.Standard.WRITE, cfg.name()
                    ),
                    // A proxy is read-only: publish, unpublish and dist-tag
                    // writes answer 405 (as on a group), not a misleading 404.
                    new com.auto1.pantera.http.rt.RtRulePath(
                        new com.auto1.pantera.http.rt.RtRule.Any(
                            com.auto1.pantera.http.rt.MethodRule.PUT,
                            com.auto1.pantera.http.rt.MethodRule.DELETE
                        ),
                        new CombinedAuthzSliceWrap(
                            new com.auto1.pantera.http.slice.MethodNotAllowedSlice(
                                "GET, HEAD"
                            ),
                            authentication(),
                            tokens.auth(),
                            new OperationControl(
                                securityPolicy(),
                                new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                            )
                        )
                    ),
                    // Downloads - require Keycloak JWT
                    new com.auto1.pantera.http.rt.RtRulePath(
                        com.auto1.pantera.http.rt.RtRule.FALLBACK,
                        new CombinedAuthzSliceWrap(
                            npmProxySlice,
                            authentication(),
                            tokens.auth(),
                            new OperationControl(
                                securityPolicy(),
                                new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                            )
                        )
                    )
                    ),
                    path -> !path.startsWith("/-/") && !path.contains("/-rev/")
                ));
                break;
            case "npm-group":
                final List<String> npmFlatMembers = flattenMembers(cfg.name());
                final Slice npmGroupSlice = new GroupResolver(
                    this.routedMembers(cfg), cfg.name(), npmFlatMembers, port, depth,
                    cfg.groupMemberTimeout().orElse(120L),
                    java.util.Collections.emptyList(),
                    Optional.of(this.settings.artifactIndex()),
                    proxyMembers(npmFlatMembers),
                    "npm-group",
                    this.sharedNegativeCache,
                    this::getOrCreateMemberRegistry,
                    getOrCreateBulkhead(cfg.name()).drainExecutor()
                );
                // Create audit slice that aggregates results from ALL members
                // This is critical for vulnerability scanning - local repos return {},
                // but proxy repos return actual vulnerabilities from upstream, so the
                // proxy members (and nested groups with one) decide the answer.
                // CRITICAL: Pass member NAMES so GroupAuditSlice can rewrite paths!
                // The same member list backs the merged keys and search routes.
                final java.util.List<String> auditMemberNames = cfg.members();
                final java.util.List<Slice> auditMemberSlices = auditMemberNames.stream()
                    .map(name -> this.currentSlice(
                        name, port, anonymousPolicy(cfg), cfg.name(), readLike(cfg)
                    ))
                    .collect(java.util.stream.Collectors.toList());
                final Slice npmGroupAuditSlice = new com.auto1.pantera.npm.http.audit.GroupAuditSlice(
                    cfg.name(), auditMemberNames, auditMemberSlices,
                    proxyMembers(auditMemberNames)
                );
                // npm-group: audits and all other reads need read access,
                // user management is refused.
                slice = trimmed(cfg,
                    new com.auto1.pantera.http.rt.SliceRoute(
                        // Audit - GroupAuditSlice aggregates the answers of all members
                        this.npmAuditRoute(cfg, npmGroupAuditSlice),
                        // npm login / whoami / profile get are answered by
                        // Pantera itself (they concern the Pantera identity,
                        // not any member); other user management is refused.
                        // NOTE: Do NOT block generic /auth paths - they conflict with scoped packages
                        // like @verdaccio/auth. Standard NPM auth uses /-/user/ and /-/v1/login.
                        this.npmAccountRoute(cfg, "group"),
                        // WS-A: npm token/hook/team have no supported surface
                        // on this registry (any method); npm org is only
                        // declined for its write verbs -- GET (e.g. "npm org
                        // ls") is a genuine passthrough and must keep falling
                        // through to the FALLBACK route below. Mirrors the
                        // local-mode wiring in NpmSlice so local/proxy/group
                        // answer identically. See
                        // repositories/npm.md#unsupported-endpoints.
                        this.declinedNpmRoute(
                            new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/tokens.*"),
                            "npm token management", Action.Standard.READ, cfg.name()
                        ),
                        this.declinedNpmRoute(
                            new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/hooks.*"),
                            "npm registry webhooks", Action.Standard.READ, cfg.name()
                        ),
                        this.declinedNpmRoute(
                            new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/team/.*"),
                            "npm team management", Action.Standard.READ, cfg.name()
                        ),
                        this.declinedNpmRoute(
                            new com.auto1.pantera.http.rt.RtRule.All(
                                new com.auto1.pantera.http.rt.RtRule.Any(
                                    com.auto1.pantera.http.rt.MethodRule.PUT,
                                    com.auto1.pantera.http.rt.MethodRule.POST,
                                    com.auto1.pantera.http.rt.MethodRule.DELETE
                                ),
                                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/org/.*")
                            ),
                            "npm organization management", Action.Standard.WRITE, cfg.name()
                        ),
                        // WS8 Bug B3: answered directly from Pantera, not by
                        // walking group members - a group ping must not
                        // depend on any one member (or that member's own
                        // upstream) being reachable.
                        new com.auto1.pantera.http.rt.RtRulePath(
                            new com.auto1.pantera.http.rt.RtRule.All(
                                com.auto1.pantera.http.rt.MethodRule.GET,
                                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/ping$")
                            ),
                            new CombinedAuthzSliceWrap(
                                new PingSlice(),
                                authentication(),
                                tokens.auth(),
                                new OperationControl(
                                    securityPolicy(),
                                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                                )
                            )
                        ),
                        // Signing keys and search are the UNION of every
                        // member's answer (hosted keys + upstream keys, hosted
                        // hits + upstream hits), not the first member's.
                        new com.auto1.pantera.http.rt.RtRulePath(
                            new com.auto1.pantera.http.rt.RtRule.All(
                                com.auto1.pantera.http.rt.MethodRule.GET,
                                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/keys$")
                            ),
                            new CombinedAuthzSliceWrap(
                                new com.auto1.pantera.npm.http.GroupKeysSlice(
                                    cfg.name(), auditMemberNames, auditMemberSlices
                                ),
                                authentication(),
                                tokens.auth(),
                                new OperationControl(
                                    securityPolicy(),
                                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                                )
                            )
                        ),
                        new com.auto1.pantera.http.rt.RtRulePath(
                            new com.auto1.pantera.http.rt.RtRule.All(
                                com.auto1.pantera.http.rt.MethodRule.GET,
                                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/v1/search$")
                            ),
                            new CombinedAuthzSliceWrap(
                                new com.auto1.pantera.npm.http.GroupSearchSlice(
                                    cfg.name(), auditMemberNames, auditMemberSlices
                                ),
                                authentication(),
                                tokens.auth(),
                                new OperationControl(
                                    securityPolicy(),
                                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                                )
                            )
                        ),
                        // WS8 Bug B4: the repository root, also answered
                        // directly from Pantera for the same reason as ping.
                        new com.auto1.pantera.http.rt.RtRulePath(
                            new com.auto1.pantera.http.rt.RtRule.All(
                                com.auto1.pantera.http.rt.MethodRule.GET,
                                new com.auto1.pantera.http.rt.RtRule.ByPath("^/?$")
                            ),
                            new CombinedAuthzSliceWrap(
                                new RegistryInfoSlice(cfg.name()),
                                authentication(),
                                tokens.auth(),
                                new OperationControl(
                                    securityPolicy(),
                                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                                )
                            )
                        ),
                        // All other operations - require JWT
                        new com.auto1.pantera.http.rt.RtRulePath(
                            com.auto1.pantera.http.rt.RtRule.FALLBACK,
                            new CombinedAuthzSliceWrap(
                                npmGroupSlice,
                                authentication(),
                                tokens.auth(),
                                new OperationControl(
                                    securityPolicy(),
                                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                                )
                            )
                        )
                    )
                );
                break;
            case "file-group":
            case "php-group":
                final List<String> composerFlatMembers = flattenMembers(cfg.name());
                final GroupResolver composerDelegate = new GroupResolver(
                    this.routedMembers(cfg), cfg.name(), composerFlatMembers, port, depth,
                    cfg.groupMemberTimeout().orElse(120L),
                    java.util.Collections.emptyList(),
                    Optional.of(this.settings.artifactIndex()),
                    proxyMembers(composerFlatMembers),
                    cfg.type(),
                    this.sharedNegativeCache,
                    this::getOrCreateMemberRegistry,
                    getOrCreateBulkhead(cfg.name()).drainExecutor()
                );
                slice = trimmed(cfg,
                    new CombinedAuthzSliceWrap(
                        new ComposerGroupSlice(
                            composerDelegate,
                            this.routedMembers(cfg), cfg.name(), cfg.members(), port,
                            this.settings.prefixes().prefixes().stream()
                                .findFirst().orElse(""),
                            // Proxy (or proxy-containing) members are asked
                            // for p2 metadata only after the hosted members
                            // have been ruled out as owners of the name.
                            proxyMembers(cfg.members())
                        ),
                        authentication(),
                        tokens.auth(),
                        new OperationControl(
                            securityPolicy(),
                            new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                        )
                    )
                );
                break;
            case "maven-group":
            case "gradle-group":
                // Maven AND Gradle groups need maven-metadata.xml merge —
                // NOT cooldown filtering, which is exclusive to -proxy repos
                // (see MavenGroupSlice class javadoc). Gradle uses the same
                // metadata format as Maven, so it routes through the same
                // slice — previously gradle-group fell into the generic
                // GroupResolver case which can't merge metadata.
                final List<String> mavenFlatMembers = flattenMembers(cfg.name());
                final GroupResolver mavenDelegate = new GroupResolver(
                    this.routedMembers(cfg), cfg.name(), mavenFlatMembers, port, depth,
                    cfg.groupMemberTimeout().orElse(120L),
                    java.util.Collections.emptyList(),
                    Optional.of(this.settings.artifactIndex()),
                    proxyMembers(mavenFlatMembers),
                    cfg.type(),
                    this.sharedNegativeCache,
                    this::getOrCreateMemberRegistry,
                    getOrCreateBulkhead(cfg.name()).drainExecutor()
                );
                slice = trimmed(cfg,
                    new CombinedAuthzSliceWrap(
                        new com.auto1.pantera.group.MavenGroupSlice(
                            mavenDelegate,
                            cfg.name(),
                            cfg.members(),
                            this.routedMembers(cfg),
                            port,
                            depth,
                            new com.auto1.pantera.group.GroupMetadataCache(cfg.name()),
                            // Cooldown is NOT applied at the group: each -proxy
                            // member filters its own maven-metadata.xml and
                            // records blocks under its own repo identity. The
                            // group only relays the winning member's bytes.
                            cfg.type(),
                            cfg.members().stream().filter(
                                name -> this.repos.config(name)
                                    .map(member -> member.type().endsWith("-proxy"))
                                    .orElse(false)
                            ).collect(java.util.stream.Collectors.toSet())
                        ),
                        authentication(),
                        tokens.auth(),
                        new OperationControl(
                            securityPolicy(),
                            new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                        )
                    )
                );
                break;
            case "go-group":
                // go-group merges <module>/@v/list across members (hosted
                // private versions + upstream versions); every other request
                // goes through the generic declared-order walk.
                final List<String> goFlatMembers = flattenMembers(cfg.name());
                slice = trimmed(cfg,
                    new CombinedAuthzSliceWrap(
                        new com.auto1.pantera.group.GoGroupSlice(
                            new GroupResolver(
                                this.routedMembers(cfg), cfg.name(), goFlatMembers, port, depth,
                                cfg.groupMemberTimeout().orElse(120L),
                                java.util.Collections.emptyList(),
                                Optional.of(this.settings.artifactIndex()),
                                proxyMembers(goFlatMembers),
                                cfg.type(),
                                this.sharedNegativeCache,
                                this::getOrCreateMemberRegistry,
                                getOrCreateBulkhead(cfg.name()).drainExecutor()
                            )
                        ),
                        authentication(),
                        tokens.auth(),
                        new OperationControl(
                            securityPolicy(),
                            new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                        )
                    )
                );
                break;
            case "gem-group":
            case "pypi-group":
            case "docker-group":
                final List<String> genericFlatMembers = flattenMembers(cfg.name());
                final GroupResolver genericResolver = new GroupResolver(
                    this.routedMembers(cfg), cfg.name(), genericFlatMembers, port, depth,
                    cfg.groupMemberTimeout().orElse(120L),
                    java.util.Collections.emptyList(),
                    Optional.of(this.settings.artifactIndex()),
                    proxyMembers(genericFlatMembers),
                    cfg.type(),
                    this.sharedNegativeCache,
                    this::getOrCreateMemberRegistry,
                    getOrCreateBulkhead(cfg.name()).drainExecutor()
                );
                slice = trimmed(cfg,
                    new CombinedAuthzSliceWrap(
                        RepositorySlices.genericGroup(cfg.type(), genericResolver),
                        authentication(),
                        tokens.auth(),
                        new OperationControl(
                            securityPolicy(),
                            new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                        )
                    )
                );
                break;
            case "pypi-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                // Inside the /simple strip: a DELETE of /simple/<project>/
                // and of /<project>/ both evict the cached index.
                slice = trimmed(cfg,
                    new PathPrefixStripSlice(
                        this.proxyEvict(cfg, new CombinedAuthzSliceWrap(
                            // pip search (XML-RPC POST) cannot be proxied:
                            // answer an XML-RPC fault, not an empty 405.
                            new com.auto1.pantera.pypi.http.SearchFaultSlice(
                                new TimeoutSlice(
                                    new PypiProxy(
                                        clientSlices,
                                        cfg,
                                        settings.artifactMetadata()
                                            .flatMap(queues -> queues.proxyEventQueues(cfg)),
                                        this.cooldown
                                    ),
                                    settings.httpClientSettings().proxyTimeout()
                                )
                            ),
                            authentication(),
                            tokens.auth(),
                            new OperationControl(
                                securityPolicy(),
                                new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                            )
                        )),
                        "simple"
                    )
                );
                break;
            case "docker":
                final Docker docker = new AstoDocker(
                    cfg.name(),
                    new SubStorage(RegistryRoot.V2, cfg.storage()),
                    cfg.downloadPolicy()
                );
                if (cfg.port().isPresent()) {
                    slice = new DockerSlice(docker, securityPolicy(),
                        new CombinedAuthScheme(authentication(), tokens.auth()), artifactEvents(),
                        this.settings.syncArtifactIndexer());
                } else {
                    slice = new DockerRoutingSlice.Reverted(
                        new DockerSlice(new TrimmedDocker(docker, cfg.name()),
                            securityPolicy(), new CombinedAuthScheme(authentication(), tokens.auth()),
                            artifactEvents(),
                            this.settings.syncArtifactIndexer())
                    );
                }
                break;
            case "docker-proxy":
                clientLease = jettyClientSlices(cfg);
                clientSlices = clientLease.client();
                slice = new TimeoutSlice(
                    new DockerProxy(
                        clientSlices,
                        cfg,
                        securityPolicy(),
                        authentication(),
                        tokens.auth(),
                        artifactEvents(),
                        this.cooldown
                    ),
                    settings.httpClientSettings().proxyTimeout()
                );
                break;
            case "deb":
                // Native DELETE (Packages/Release upkeep) + search-index cascade.
                slice = trimmed(cfg,
                    this.nativeDelete(
                        cfg,
                        new DebianSlice(
                            cfg.storage(), securityPolicy(), authentication(),
                            new com.auto1.pantera.debian.Config.FromYaml(cfg.name(), cfg.settings(), settings.configStorage()),
                            artifactEvents(),
                            this.settings.syncArtifactIndexer(), cfg.downloadPolicy(),
                            cfg.immutable()
                        )
                    )
                );
                break;
            case "conda":
                // Conda routes are repository-relative: on the main port the
                // repository name must be trimmed (package downloads looked
                // up a key that included it and 404ed); a dedicated port
                // serves the repository at its root.
                // DELETE .../authentications (anaconda token revocation)
                // stays native.
                slice = trimUnlessDedicatedPort(
                    cfg,
                    this.hostedDelete(
                        cfg,
                        new CondaSlice(
                            cfg.storage(), securityPolicy(), authentication(), tokens,
                            cfg.url().toString(), cfg.name(), artifactEvents(),
                            this.settings.syncArtifactIndexer(), this.condaUploadTickets(),
                            // WS1.7: only package bytes redirect; repodata.json streams.
                            cfg.downloadPolicy(), cfg.immutable()
                        ),
                        path -> !path.endsWith("authentications")
                    )
                );
                break;
            case "conan":
                // ItemTokenizer signs its own per-item JWTs with the same RS256
                // key pair the main auth flow uses. The Tokens interface does
                // not expose the keys, so the cast is explicit — production
                // always wires a JwtTokens here (see VertxMain).
                final com.auto1.pantera.auth.JwtTokens jwtTokens =
                    (com.auto1.pantera.auth.JwtTokens) tokens;
                // Conan routes (/v1/ping, /v1/conans/...) are anchored at the
                // repository root: trim the repository name on the main port,
                // otherwise no route ever matched there.
                slice = trimUnlessDedicatedPort(
                    cfg,
                    this.hostedDelete(
                        cfg,
                        new ConanSlice(
                            cfg.storage(), securityPolicy(), authentication(), tokens,
                            new ItemTokenizer(
                                Vertx.vertx(), jwtTokens.publicKey(), jwtTokens.privateKey()
                            ),
                            cfg.name(), artifactEvents(), cfg.immutable()
                        )
                    )
                );
                break;
            case "hexpm":
                // The release revert API (mix hex.publish --revert) stays
                // native; every other path is the generic delete.
                slice = trimmed(cfg,
                    this.hostedDelete(
                        cfg,
                        new HexSlice(cfg.storage(), securityPolicy(), authentication(),
                            artifactEvents(), cfg.name(),
                            this.settings.syncArtifactIndexer(), this.hexRegistrySigner(),
                            // WS1.7: only /tarballs/ bytes redirect; registry records
                            // are re-signed and always stream.
                            cfg.downloadPolicy(), cfg.immutable()),
                        path -> !RepositorySlices.HEX_RELEASE_API.matcher(path).matches()
                    )
                );
                break;
            case "pypi":
                // Native DELETE (simple-index upkeep) + search-index cascade,
                // inside the /simple strip: the cascade sees the storage key.
                slice = trimmed(cfg,
                    new PathPrefixStripSlice(
                        this.nativeDelete(
                            cfg,
                            new com.auto1.pantera.pypi.http.PySlice(
                                cfg.storage(), securityPolicy(), authentication(),
                                tokens.auth(), cfg.name(), artifactEvents(),
                                this.settings.syncArtifactIndexer(), cfg.downloadPolicy(),
                                cfg.immutable()
                            )
                        ),
                        "simple"
                    )
                );
                break;
            default:
                throw new IllegalStateException(
                    String.format("Unsupported repository type '%s'", cfg.type())
                );
        }
        return new SliceValue(
            credentialsInClientForm(cfg, wrapIntoCommonSlices(slice, cfg)),
            Optional.ofNullable(clientLease)
        );
        } catch (final RuntimeException | Error ex) {
            if (clientLease != null) {
                clientLease.close();
            }
            throw ex;
        } catch (final Exception ex) {
            if (clientLease != null) {
                clientLease.close();
            }
            throw new IllegalStateException(
                String.format("Failed to construct adapter slice for '%s'", cfg.name()), ex
            );
        }
    }

    private Slice wrapIntoCommonSlices(
        final Slice origin,
        final RepoConfig cfg
    ) {
        Optional<Filters> opt = settings.caches()
            .filtersCache()
            .filters(cfg.name(), cfg.repoYaml());
        // Every served representation carries Last-Modified: generic HTTP
        // clients (CI tool installers, curl -z, wget -N) fail or re-download
        // without it. An adapter that dates its own response keeps its
        // value; the rest get the storage time of the requested object.
        // Docker is left out: registry clients never read the header and a
        // blob path is not a storage key, so every pull would pay a storage
        // lookup for nothing.
        final Slice dated = cfg.type().startsWith("docker")
            ? origin
            : new LastModifiedSlice(
                origin, cfg.storageOpt(),
                new RepoStorageKey(cfg.type(), cfg.port().isPresent())
            );
        Slice filtered = opt.isPresent() ? new FilterSlice(dated, opt.get()) : dated;

        // Wrap with repository metrics to add repo_name and repo_type labels
        final Slice withMetrics = new com.auto1.pantera.http.slice.RepoMetricsSlice(
            filtered, cfg.name(), cfg.type()
        );

        final Slice withContentLength = cfg.contentLengthMax()
            .<Slice>map(limit -> new ContentLengthRestriction(withMetrics, limit))
            .orElse(withMetrics);

        // T-S07: outermost anonymous-access gate. Sits OUTSIDE the
        // adapter's own auth (filters / metrics / content-length) so
        // unauthenticated reads/writes are rejected with 401 before
        // any per-adapter logic runs. Policy defaults: both flags are off
        // everywhere; anonymous_write counts on hosted repositories only.
        // A few client requests cannot carry an Authorization header and
        // are validated downstream instead (see credentialBootstrap); a few
        // are never served as anonymous (see neverGranted).
        final Slice gated = new AnonymousAccessSlice(
            withContentLength, anonymousPolicy(cfg), cfg.name(), credentialBootstrap(cfg),
            neverGranted(cfg), readLike(cfg)
        );
        // Docker clients parse OCI error bodies and the adapter advertises
        // a Basic+Bearer challenge: give the body-less 401/413 produced by
        // the generic gates above the same shape.
        // Outermost: every answer of this repository with a status of 400
        // or above leaves with the reason why it was given, for the access
        // record (and for a group that has this repository as a member).
        return new com.auto1.pantera.http.slice.ReasonSlice(
            cfg.type().startsWith("docker") ? new OciErrorsSlice(gated) : gated,
            cfg.name(), cfg.type()
        );
    }

    /**
     * Requests that pass the anonymous-access gate without an
     * {@code Authorization} header because the client cannot send one and
     * the adapter validates what they carry instead:
     * <ul>
     *   <li>npm login / adduser carry the credentials in the request body
     *   (they are how a client without credentials obtains a token); npm's
     *   web login is declined downstream.</li>
     *   <li>anaconda-client HEADs the conda repository's base URL before
     *   {@code anaconda login}, with no credentials yet, and gives up unless
     *   it gets a 2xx; the adapter answers exactly that HEAD with an empty
     *   200 and nothing else.</li>
     *   <li>Conan 1.x sends no {@code Authorization} to an upload URL that
     *   carries a {@code signature}; the adapter authorises the PUT by that
     *   signature (issued to an authenticated writer of this repository).</li>
     * </ul>
     *
     * @param cfg Repo config
     * @return Credential-bootstrap rule
     */
    private static com.auto1.pantera.http.rt.RtRule credentialBootstrap(final RepoConfig cfg) {
        final com.auto1.pantera.http.rt.RtRule res;
        if (cfg.type().startsWith("npm")) {
            res = com.auto1.pantera.npm.http.auth.OAuthLoginSlice.CREDENTIAL_BOOTSTRAP;
        } else if ("conda".equals(cfg.type())) {
            final java.util.regex.Pattern root;
            if (cfg.port().isPresent()) {
                root = CondaSlice.ROOT;
            } else {
                root = CondaSlice.PREFIXED_ROOT;
            }
            res = new com.auto1.pantera.http.rt.RtRule.All(
                com.auto1.pantera.http.rt.MethodRule.HEAD,
                new com.auto1.pantera.http.rt.RtRule.ByPath(root)
            );
        } else if ("conan".equals(cfg.type())) {
            res = (line, headers) -> line.method() == com.auto1.pantera.http.rq.RqMethod.PUT
                && new com.auto1.pantera.http.rq.RqParams(line.uri()).value("signature")
                    .isPresent();
        } else {
            res = (line, headers) -> false;
        }
        return res;
    }

    /**
     * Requests that read in meaning although their method is not a read, for
     * the anonymous-access gate and the member calls of a group: the
     * {@code POST}s of {@code npm audit} on an npm repository
     * ({@code LocalAuditSlice.READ_LIKE}), so {@code anonymous_read} covers
     * them. Nothing is read-like on any other type.
     *
     * @param cfg Repo config
     * @return Rule of the requests that count as reads
     */
    private static com.auto1.pantera.http.rt.RtRule readLike(final RepoConfig cfg) {
        final com.auto1.pantera.http.rt.RtRule res;
        if (cfg.type().startsWith("npm")) {
            res = com.auto1.pantera.npm.http.audit.LocalAuditSlice.READ_LIKE;
        } else {
            res = (line, headers) -> false;
        }
        return res;
    }

    /**
     * Requests a repository never serves as {@code anonymous}, whatever its
     * {@code anonymous_read} flag: the anonymous-access gate passes them on
     * without the grant, so the adapter asks for credentials as it always
     * did. That is the docker {@code /v2/} ping of a repository on its own
     * port (on the main port {@code DockerRoutingSlice} answers it): a
     * {@code 200} tells a docker client that it needs no credentials, so
     * {@code docker login} would accept anything and {@code docker push}
     * would never send any.
     *
     * @param cfg Repo config
     * @return Rule of the requests never granted
     */
    private static com.auto1.pantera.http.rt.RtRule neverGranted(final RepoConfig cfg) {
        final com.auto1.pantera.http.rt.RtRule res;
        if (cfg.type().startsWith("docker")) {
            res = new com.auto1.pantera.http.rt.RtRule.All(
                new com.auto1.pantera.http.rt.RtRule.Any(
                    com.auto1.pantera.http.rt.MethodRule.GET,
                    com.auto1.pantera.http.rt.MethodRule.HEAD
                ),
                new com.auto1.pantera.http.rt.RtRule.ByPath("^/v2/?$")
            );
        } else {
            res = (line, headers) -> false;
        }
        return res;
    }

    /**
     * Resolve the per-repo anonymous-access policy from YAML. BOTH
     * {@code anonymous_read} and {@code anonymous_write} default to
     * {@code false} (deny-by-default). An admin must explicitly opt in
     * via the per-repo YAML to allow unauthenticated reads (typical for
     * curlable OSS-mirror proxy repos) or unauthenticated uploads
     * (rare; usually wrong). {@code anonymous_write} is for hosted
     * repositories only: on a proxy or a group it is ignored with one WARN
     * ({@link RepoConfig#anonymousWrite()}).
     *
     * <p>This is the more secure default — it matches the deny-by-default
     * stance that Artifactory's hosted-default and Nexus's
     * {@code anonymous} role both use. Operators who want an open
     * curlable proxy mirror set the flag explicitly:</p>
     *
     * <pre>{@code
     * repo:
     *   type: maven-proxy
     *   anonymous_read: true     # allow curl / mvn without credentials
     *   anonymous_write: false   # hosted repositories only; uploads still need auth (default)
     * }</pre>
     *
     * <p><b>Breaking change vs prior 2.2.0 behaviour</b>: proxy repos
     * used to default {@code anonymous_read} to {@code true} when no
     * value was set. Existing proxy YAMLs that relied on that implicit
     * default now require an explicit
     * {@code anonymous_read: true} line. The UI's "Access" card on the
     * per-repo form makes this discoverable; the bulk-policy admin
     * action can roll the flag across many repos at once.</p>
     *
     * @param cfg Repo config.
     * @return Effective anonymous-access policy.
     */
    private static AnonymousAccessSlice.Policy anonymousPolicy(final RepoConfig cfg) {
        final String readYaml = cfg.repoYaml().string("anonymous_read");
        final boolean read = readYaml != null && Boolean.parseBoolean(readYaml);
        return new AnonymousAccessSlice.Policy(read, cfg.anonymousWrite());
    }

    /**
     * The repository's configured {@code url:} as a {@link java.net.URL}, or
     * empty when the key is absent -- unlike {@link RepoConfig#url()}, which
     * throws. Adapters taking this can derive the client-facing base from the
     * request instead (see {@code com.auto1.pantera.npm.RepoBaseUrl}), which is
     * what makes {@code url:} optional for hosted npm repositories.
     *
     * <p>A present-but-malformed value still fails fast, exactly as
     * {@link RepoConfig#url()} does: a typo in {@code url:} must surface as a
     * configuration error, never as silent fallback to request-derived URLs.</p>
     *
     * @param cfg Repo config.
     * @return Configured URL, or empty when unset.
     */
    private static Optional<java.net.URL> optionalUrl(final RepoConfig cfg) {
        return cfg.urlOpt().map(
            str -> {
                try {
                    return java.net.URI.create(str).toURL();
                } catch (final java.net.MalformedURLException ex) {
                    throw new IllegalArgumentException(
                        String.format("Failed to build URL from '%s'", str), ex
                    );
                }
            }
        );
    }

    /**
     * Wrap a global maintenance origin (import / merge) so that each request
     * is authenticated and authorized for a repository-scoped {@code WRITE}
     * on the repository named in the request path.
     *
     * <p>Exposed so {@link com.auto1.pantera.http.MainSlice} can protect the
     * {@code /.import} and {@code /.merge} routes with the same combined
     * Basic/token authentication and repository-scoped authorization every
     * adapter upload path already enforces — without leaking the private
     * authentication / policy primitives.</p>
     *
     * @param origin Origin slice to protect
     * @param repoInPath Pattern capturing the repository name in group 1
     * @return Authenticating, repository-scoped-write decorator
     */
    public Slice repoScopedWrite(
        final Slice origin, final java.util.regex.Pattern repoInPath
    ) {
        return new com.auto1.pantera.http.RepoScopedAuthSlice(
            origin,
            authentication(),
            tokens.auth(),
            securityPolicy(),
            repoInPath,
            com.auto1.pantera.security.perms.Action.Standard.WRITE
        );
    }

    private Authentication authentication() {
        return new LoggingAuth(settings.authz().authentication());
    }

    private Policy<?> securityPolicy() {
        return this.settings.authz().policy();
    }

    /**
     * The {@code npm audit} route of an npm-proxy or npm-group repository. An audit
     * reads in meaning: it asks what the repository knows about the packages it
     * lists. So it needs what a read of the repository needs, credentials of a user
     * who may read it or the grant of its {@code anonymous_read}
     * ({@link AnonymousAccessSlice} treats the audit {@code POST}s as reads), and
     * credentials that do not authenticate get 401, as on every other route.
     *
     * <p>The proxy and the group read the audit body whole and post it to each
     * remote or member, so its size is capped outside them, before anything reads it
     * ({@link com.auto1.pantera.npm.http.audit.AuditBodyCapSlice}): the members of a
     * group get a body within the group's cap.</p>
     *
     * @param cfg Repository config
     * @param target Slice answering the audit: the proxy, or the group's audit slice
     * @return Route matching every audit request
     */
    private com.auto1.pantera.http.rt.RtRulePath npmAuditRoute(
        final RepoConfig cfg, final Slice target
    ) {
        return new com.auto1.pantera.http.rt.RtRulePath(
            new com.auto1.pantera.http.rt.RtRule.All(
                com.auto1.pantera.http.rt.MethodRule.POST,
                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/security/.*")
            ),
            new CombinedAuthzSliceWrap(
                new com.auto1.pantera.npm.http.audit.AuditBodyCapSlice(
                    target,
                    com.auto1.pantera.npm.http.audit.AuditBodyCapSlice.cap(
                        RepositorySlices.NPM_AUDIT_MAX_BODY,
                        cfg.contentLengthMax(),
                        com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader
                            .maxRequestBodyBytes()
                    ),
                    cfg.name()
                ),
                authentication(),
                tokens.auth(),
                new OperationControl(
                    securityPolicy(),
                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                )
            )
        );
    }

    /**
     * Account routes of an npm-proxy or npm-group repository. They concern
     * the caller's Pantera identity, never a member or the upstream, so they
     * are answered here: the legacy {@code npm login} / {@code npm adduser}
     * PUT validates the password in its body and returns a Pantera API
     * token; the web login is declined with a 404 (npm then falls back to
     * the legacy login); {@code npm whoami} and {@code npm profile get}
     * answer from the authenticated identity; {@code npm logout} is declined
     * as on a local repository (404). Any other user-management
     * request is refused with 403.
     *
     * @param cfg Repository config
     * @param mode "proxy" or "group", for the refusal message
     * @return Route matching every account path
     */
    private com.auto1.pantera.http.rt.RtRulePath npmAccountRoute(
        final RepoConfig cfg, final String mode
    ) {
        final OperationControl read = new OperationControl(
            securityPolicy(), new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
        );
        return new com.auto1.pantera.http.rt.RtRulePath(
            new com.auto1.pantera.http.rt.RtRule.Any(
                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/v1/login.*"),
                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/user/.*"),
                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/whoami.*"),
                new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/user$")
            ),
            new com.auto1.pantera.http.rt.SliceRoute(
                new com.auto1.pantera.http.rt.RtRulePath(
                    com.auto1.pantera.npm.http.auth.OAuthLoginSlice.LEGACY_LOGIN,
                    new com.auto1.pantera.npm.http.auth.OAuthLoginSlice(
                        authentication(), this.tokens
                    )
                ),
                new com.auto1.pantera.http.rt.RtRulePath(
                    com.auto1.pantera.npm.http.auth.OAuthLoginSlice.WEB_LOGIN,
                    new com.auto1.pantera.npm.http.auth.LoginBodyCapSlice(
                        new com.auto1.pantera.npm.http.DeclinedEndpointSlice(
                            "npm web login", "repositories/npm.md#logging-in-with-npm-login"
                        )
                    )
                ),
                // npm logout: declined exactly as on a local repository.
                new com.auto1.pantera.http.rt.RtRulePath(
                    com.auto1.pantera.npm.http.auth.OAuthLoginSlice.LOGOUT,
                    new CombinedAuthzSliceWrap(
                        new com.auto1.pantera.npm.http.DeclinedEndpointSlice(
                            "npm logout", "repositories/npm.md#unsupported-endpoints"
                        ),
                        authentication(), tokens.auth(), read
                    )
                ),
                new com.auto1.pantera.http.rt.RtRulePath(
                    new com.auto1.pantera.http.rt.RtRule.All(
                        com.auto1.pantera.http.rt.MethodRule.GET,
                        new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/whoami$")
                    ),
                    new CombinedAuthzSliceWrap(
                        new com.auto1.pantera.npm.http.auth.JwtWhoAmISlice(),
                        authentication(), tokens.auth(), read
                    )
                ),
                new com.auto1.pantera.http.rt.RtRulePath(
                    new com.auto1.pantera.http.rt.RtRule.All(
                        com.auto1.pantera.http.rt.MethodRule.GET,
                        new com.auto1.pantera.http.rt.RtRule.ByPath(".*/-/npm/v1/user$")
                    ),
                    new CombinedAuthzSliceWrap(
                        new com.auto1.pantera.npm.http.auth.ProfileSlice(),
                        authentication(), tokens.auth(), read
                    )
                ),
                new com.auto1.pantera.http.rt.RtRulePath(
                    com.auto1.pantera.http.rt.RtRule.FALLBACK,
                    new com.auto1.pantera.http.slice.SliceSimple(
                        com.auto1.pantera.http.ResponseBuilder.forbidden()
                            .textBody(
                                String.format(
                                    "User management not supported on %s. Use local npm repository.",
                                    mode
                                )
                            )
                            .build()
                    )
                )
            )
        );
    }

    /**
     * Builds one declined-endpoint route for an npm-proxy or npm-group
     * repository, mirroring the local-mode wiring in {@link
     * com.auto1.pantera.npm.http.NpmSlice} so that npm token management,
     * npm registry webhooks, npm team management and npm organization
     * write endpoints answer a fast {@code 404} with {@code
     * X-Pantera-Reason: not_implemented} in every repository mode,
     * instead of an upstream-shaped 404 with no reason header, or (for
     * {@code /-/team/...}) a {@code 5xx} that npm clients retry for
     * roughly 70 seconds. Extracted so the four routes are written once
     * and shared by both {@code npm-proxy} and {@code npm-group} rather
     * than duplicated across the two cases.
     *
     * @param rule Routing rule selecting which requests are declined
     * @param feature Human-readable feature name for the decline message
     * @param action Permission required to reach the decline response
     * @param name Repository name
     * @return Auth-wrapped, permission-checked declined route
     * @checkstyle ParameterNumberCheck (3 lines)
     */
    private com.auto1.pantera.http.rt.RtPath declinedNpmRoute(
        final com.auto1.pantera.http.rt.RtRule rule,
        final String feature,
        final Action action,
        final String name
    ) {
        return new com.auto1.pantera.http.rt.RtRulePath(
            rule,
            new CombinedAuthzSliceWrap(
                new com.auto1.pantera.npm.http.DeclinedEndpointSlice(
                    feature, "repositories/npm.md#unsupported-endpoints"
                ),
                authentication(),
                tokens.auth(),
                new OperationControl(
                    securityPolicy(), new AdapterBasicPermission(name, action)
                )
            )
        );
    }

    private SharedJettyClients.Lease jettyClientSlices(final RepoConfig cfg) {
        final HttpClientSettings effective = cfg.httpClientSettings()
            .orElseGet(settings::httpClientSettings);
        return this.sharedClients.acquire(effective);
    }

    /**
     * Format-specific front of a generic group walk. pip search is XML-RPC
     * POST; a group cannot search, so it answers an XML-RPC fault instead of
     * an empty 405 that crashes pip. A docker group answers its catalog
     * itself (the union of its members under the group's name) and points
     * tags-page links at the group.
     *
     * @param type Repository type
     * @param resolver Group walk
     * @return Group slice
     */
    private static Slice genericGroup(final String type, final GroupResolver resolver) {
        final Slice res;
        if ("pypi-group".equals(type)) {
            res = new com.auto1.pantera.pypi.http.SearchFaultSlice(resolver);
        } else if ("docker-group".equals(type)) {
            res = new com.auto1.pantera.group.DockerGroupSlice(resolver);
        } else {
            res = resolver;
        }
        return res;
    }

    /**
     * Route every {@code DELETE} of a hosted repository to the generic
     * repository-path delete (see {@link #hostedDelete(RepoConfig, Slice,
     * java.util.function.Predicate)}).
     *
     * @param cfg Repository config
     * @param adapter Adapter slice (repository-relative paths)
     * @return Slice
     */
    private Slice hostedDelete(final RepoConfig cfg, final Slice adapter) {
        return this.hostedDelete(cfg, adapter, path -> true);
    }

    /**
     * {@code DELETE /<repo>/<path>} of a hosted repository: the paths
     * {@code generic} accepts go to {@link RepoDeleteSlice} behind the
     * repository's {@code delete} permission, everything else (other
     * methods, the adapter's native delete endpoints) to the adapter.
     *
     * @param cfg Repository config
     * @param adapter Adapter slice (repository-relative paths)
     * @param generic Repository-relative paths whose delete is generic
     * @return Slice
     */
    private Slice hostedDelete(
        final RepoConfig cfg, final Slice adapter,
        final java.util.function.Predicate<String> generic
    ) {
        return new DeleteRoutingSlice(
            adapter,
            this.deletePermission(
                cfg, new RepoDeleteSlice(cfg.name(), cfg.type(), cfg.storage(), this.deletion)
            ),
            generic
        );
    }

    /**
     * Keep an adapter's native {@code DELETE} (pypi, debian, rpm) and add the
     * search-index / tree-view cascade of the shared artifact delete on a
     * {@code 2xx} (see {@link NativeDeleteCascadeSlice}).
     *
     * @param cfg Repository config
     * @param adapter Adapter slice (repository-relative storage paths)
     * @return Slice
     */
    private Slice nativeDelete(final RepoConfig cfg, final Slice adapter) {
        return new NativeDeleteCascadeSlice(adapter, cfg.name(), this.deletion);
    }

    /**
     * {@code DELETE /<repo>/<path>} of a proxy repository evicts the cached
     * copy (see {@link #proxyEvict(RepoConfig, Slice,
     * java.util.function.Predicate)}).
     *
     * @param cfg Repository config
     * @param adapter Proxy slice (repository-relative paths)
     * @return Slice
     */
    private Slice proxyEvict(final RepoConfig cfg, final Slice adapter) {
        return this.proxyEvict(cfg, adapter, path -> true);
    }

    /**
     * {@code DELETE /<repo>/<path>} of a proxy repository: the paths
     * {@code evicted} accepts go to {@link ProxyEvictSlice} behind the
     * repository's {@code delete} permission -- it evicts the cached copy
     * and the repository's caches of the path, never contacting the
     * upstream; everything else reaches the (read-only) proxy.
     *
     * @param cfg Repository config
     * @param adapter Proxy slice (repository-relative paths)
     * @param evicted Repository-relative paths whose delete evicts
     * @return Slice
     */
    private Slice proxyEvict(
        final RepoConfig cfg, final Slice adapter,
        final java.util.function.Predicate<String> evicted
    ) {
        return new DeleteRoutingSlice(
            adapter,
            this.deletePermission(
                cfg,
                new ProxyEvictSlice(
                    cfg.name(), cfg.type(), cfg.storageOpt(), this.deletion,
                    new ProxyPathCaches(
                        cfg.name(), cfg.type(), Optional.of(this.sharedNegativeCache),
                        (type, pkg) -> com.auto1.pantera.cooldown.metadata
                            .FilteredMetadataCacheRegistry.instance()
                            .invalidateAfterProxyRefresh(type, pkg),
                        com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators
                            .instance()::forRepo
                    )
                )
            ),
            evicted
        );
    }

    /**
     * Gate a Pantera-level delete behind the repository's {@code delete}
     * permission, with the Basic + token authentication of the adapters.
     *
     * @param cfg Repository config
     * @param delete Delete slice
     * @return Authenticating, delete-authorizing slice
     */
    private Slice deletePermission(final RepoConfig cfg, final Slice delete) {
        return new CombinedAuthzSliceWrap(
            delete,
            authentication(),
            tokens.auth(),
            new OperationControl(
                securityPolicy(),
                new AdapterBasicPermission(cfg.name(), Action.Standard.DELETE)
            )
        );
    }

    /**
     * Trim the first path segment (the repository name). On a dedicated port
     * the client-facing base is stamped from that segment first, as
     * {@code SliceByPath} does on the main port, so links keep it.
     *
     * @param cfg Repository config
     * @param original Slice to wrap
     * @return Trimming slice
     */
    private static Slice trimmed(final RepoConfig cfg, final Slice original) {
        final Slice trim = trimPathSlice(original);
        final Slice res;
        if (cfg.port().isPresent()) {
            res = new DedicatedPortBaseSlice(trim, cfg);
        } else {
            res = trim;
        }
        return res;
    }

    private static Slice trimPathSlice(final Slice original) {
        return new TrimPathSlice(original, RepositorySlices.PATTERN);
    }

    /**
     * Trim the repository name from the path unless the repository is served
     * on its own port, where requests arrive at the root.
     *
     * @param cfg Repository config
     * @param original Adapter slice with repository-relative routes
     * @return Slice
     */
    private static Slice trimUnlessDedicatedPort(final RepoConfig cfg, final Slice original) {
        final Slice res;
        if (cfg.port().isPresent()) {
            res = original;
        } else {
            res = trimPathSlice(original);
        }
        return res;
    }

    /**
     * Present credentials some clients send outside the {@code Authorization}
     * header as that header, so the anonymous-access gate (which only looks
     * at it) lets them through to the adapter's own credential check:
     * conda's {@code /t/<token>/} URL token and NuGet's
     * {@code X-NuGet-ApiKey}. Nothing is granted here; the adapter still
     * validates the credential.
     *
     * @param cfg Repository config
     * @param gated Repository slice behind the anonymous-access gate
     * @return Slice
     */
    private static Slice credentialsInClientForm(final RepoConfig cfg, final Slice gated) {
        final Slice res;
        if ("conda".equals(cfg.type())) {
            res = new CondaUrlTokenSlice(gated, cfg.port().isEmpty());
        } else if ("nuget".equals(cfg.type())) {
            res = new NuGetApiKeySlice(gated);
        } else {
            res = gated;
        }
        return res;
    }

    /**
     * Hex registry signer using the cluster-wide RSA key pair, so every node
     * signs the registry with the key it serves at {@code /public_key}.
     *
     * @return Registry signer
     */
    private RegistrySigner hexRegistrySigner() {
        final RegistrySigner res;
        if (this.tokens instanceof com.auto1.pantera.auth.JwtTokens jwt) {
            res = new RegistrySigner(jwt.privateKey(), jwt.publicKey());
        } else {
            res = new RegistrySigner();
        }
        return res;
    }

    /**
     * Upload tickets for the anaconda-client form upload, signed with the
     * cluster-wide RS256 key pair so every node accepts them. With Valkey the
     * ticket nonce is consumed with {@code SET NX}, so a ticket is single-use
     * across the cluster; without Valkey (single instance) the ledger is
     * process-local.
     *
     * @return Upload tickets
     */
    private UploadTickets condaUploadTickets() {
        final UploadTickets res;
        if (this.tokens instanceof com.auto1.pantera.auth.JwtTokens jwt) {
            res = this.settings.valkeyConnection()
                .map(
                    valkey -> new UploadTickets(
                        jwt.privateKey(), jwt.publicKey(),
                        new com.auto1.pantera.api.v1.download.ValkeyNonceStore(
                            valkey, UploadTickets.TTL, "pantera:conda-upload-nonce:"
                        )::consume
                    )
                )
                .orElseGet(() -> new UploadTickets(jwt.privateKey(), jwt.publicKey()));
        } else {
            res = new UploadTickets();
        }
        return res;
    }

    /**
     * Wrap slice with BrowsableSlice inside TrimPathSlice.
     * BrowsableSlice must be inside TrimPathSlice so it sees the trimmed path
     * (e.g., "/" instead of "/reponame") when generating directory listings.
     *
     * @param origin Origin slice (the adapter slice)
     * @param cfg Repository config: its storage and name
     * @return Slice chain: TrimPathSlice(BrowsableSlice(origin))
     */
    private Slice browsableTrimPathSlice(final Slice origin, final RepoConfig cfg) {
        return trimmed(cfg, this.browsable(origin, cfg));
    }

    /**
     * A slice that renders the HTML directory listing of the repository
     * storage for a browser whose request the origin answers 404, behind the
     * repository's credential check. It sees the path as the origin does, so
     * it goes inside the {@link TrimPathSlice}.
     *
     * @param origin Origin slice (the adapter slice)
     * @param cfg Repository config: its storage and name
     * @return BrowsableSlice(origin)
     */
    private Slice browsable(final Slice origin, final RepoConfig cfg) {
        return this.browsable(origin, cfg, cfg.storage());
    }

    /**
     * The browse page over a given view of the storage.
     *
     * @param origin Origin slice (the adapter slice)
     * @param cfg Repository config: its name
     * @param listed Storage the page lists
     * @return BrowsableSlice(origin)
     */
    private Slice browsable(
        final Slice origin, final RepoConfig cfg, final com.auto1.pantera.asto.Storage listed
    ) {
        // SECURITY (2.2.9): the directory listing is a repository READ and
        // must be served only after credential VALIDATION — BrowsableSlice
        // used to infer "auth passed" from an origin 404, which an
        // unmatched route hands out before any auth slice runs.
        final java.util.function.UnaryOperator<Slice> gate = browse ->
            new CombinedAuthzSliceWrap(
                browse,
                authentication(),
                tokens.auth(),
                new OperationControl(
                    securityPolicy(),
                    new AdapterBasicPermission(cfg.name(), Action.Standard.READ)
                )
            );
        return new com.auto1.pantera.http.slice.BrowsableSlice(origin, listed, gate);
    }

    /**
     * A terraform-proxy behind the browse page for its {@code /releases}
     * tree only: a browser gets the HTML listing of the cached releases, and
     * every registry route (providers, modules, the {@code v1} API) keeps its
     * own answers, a 404 included.
     *
     * @param terraform The repository's slice, its path trimmed
     * @param cfg Repository config
     * @return Slice
     */
    private Slice releasesBrowsable(final Slice terraform, final RepoConfig cfg) {
        // The page lists what a client can fetch: not the sums the cache
        // keeps beside a stored file, which answer 404.
        final Slice browse = this.browsable(
            terraform, cfg,
            new com.auto1.pantera.terraform.ReleasesListingStorage(cfg.storage())
        );
        return (line, headers, body) -> {
            final String path = line.uri().getPath();
            final Slice target;
            if ("/releases".equals(path) || path.startsWith("/releases/")) {
                target = browse;
            } else {
                target = terraform;
            }
            return target.response(line, headers, body);
        };
    }

    /**
     * Determine which group members are proxy repositories.
     * A member is a proxy if its repo type ends with "-proxy".
     *
     * @param members Member repository names
     * @return Set of member names that are proxy repositories
     */
    /**
     * Resolver of a group's members that applies the group's routing rules:
     * a member that has rules is asked only for the paths they match. Every
     * member slice it gives marks its requests as a group's member calls
     * ({@link com.auto1.pantera.group.MemberCallSlice}), so a member does not
     * count them as requests of clients, and carry the group's anonymous-read
     * decision for reads.
     * @param cfg Group configuration
     * @return Resolver of member slices
     */
    private com.auto1.pantera.group.SliceResolver routedMembers(final RepoConfig cfg) {
        final List<com.auto1.pantera.group.RoutingRule> rules =
            this.routingRules(cfg, new java.util.HashSet<>());
        final com.auto1.pantera.group.SliceResolver members;
        if (rules.isEmpty()) {
            members = this::slice;
        } else {
            members = new com.auto1.pantera.group.RoutedMembers(this::slice, rules);
        }
        final AnonymousAccessSlice.Policy policy = anonymousPolicy(cfg);
        return (name, port, depth) -> new com.auto1.pantera.group.MemberCallSlice(
            members.slice(name, port, depth), policy, cfg.name(), readLike(cfg)
        );
    }

    /**
     * Routing rules of a group and of the groups nested in it. A group
     * walks the repositories of a nested group itself, so the nested
     * group's rules have to come along.
     * @param cfg Group configuration
     * @param seen Names of the groups already visited
     * @return Rules
     */
    private List<com.auto1.pantera.group.RoutingRule> routingRules(
        final RepoConfig cfg, final Set<String> seen
    ) {
        final List<com.auto1.pantera.group.RoutingRule> rules =
            new java.util.ArrayList<>(cfg.routingRules());
        if (seen.add(cfg.name())) {
            for (final String member : cfg.members()) {
                this.repos.config(member)
                    .filter(nested -> nested.type().endsWith("-group"))
                    .ifPresent(nested -> rules.addAll(this.routingRules(nested, seen)));
            }
        }
        return rules;
    }

    private Set<String> proxyMembers(final List<String> members) {
        return members.stream()
            .filter(this::isProxyOrContainsProxy)
            .collect(java.util.stream.Collectors.toSet());
    }

    /**
     * Check if a member is a proxy repo or a group that contains proxy repos.
     * Nested groups that contain proxies must be treated as proxy-like because
     * their content is only indexed after being cached from upstream.
     * @param name Member repository name
     * @return True if proxy or group containing proxies
     */
    private boolean isProxyOrContainsProxy(final String name) {
        return this.repos.config(name)
            .map(c -> {
                final String type = c.type();
                return type.endsWith("-proxy")
                    || type.endsWith("-group")
                        && c.members().stream().anyMatch(this::isProxyOrContainsProxy);
            })
            .orElse(false);
    }


    /**
     * Load negative cache config from YAML.
     *
     * <p>Reads {@code meta.caches.repo-negative} first (the v2.2 canonical key).
     * If absent, falls back to the legacy {@code meta.caches.group-negative} key
     * and emits a deprecation WARN.  When neither key is present, returns the
     * historical defaults (5 min / 10K / in-memory only) to preserve backwards
     * compatibility.
     *
     * @param settings Pantera settings
     * @return Unified negative cache config
     */
    private static NegativeCacheConfig loadNegativeCacheConfig(final Settings settings) {
        final com.amihaiemil.eoyaml.YamlMapping caches = settings != null && settings.meta() != null
            ? settings.meta().yamlMapping("caches")
            : null;
        // Try the new canonical key first
        if (caches != null && caches.yamlMapping("repo-negative") != null) {
            return NegativeCacheConfig.fromYaml(caches, "repo-negative");
        }
        // Fall back to legacy key with deprecation WARN
        if (caches != null && caches.yamlMapping("group-negative") != null) {
            EcsLogger.warn("com.auto1.pantera.settings")
                .message("YAML key 'meta.caches.group-negative' is deprecated; "
                    + "rename to 'meta.caches.repo-negative' — legacy key will be "
                    + "removed in a future release")
                .eventCategory("configuration")
                .eventAction("yaml_deprecation")
                .field("log.source", "application")
                .log();
            return NegativeCacheConfig.fromYaml(caches, "group-negative");
        }
        // Neither key present — preserve pre-YAML defaults
        return new NegativeCacheConfig(
            java.time.Duration.ofMinutes(5),
            10_000,
            false,
            NegativeCacheConfig.DEFAULT_L1_MAX_SIZE,
            NegativeCacheConfig.DEFAULT_L1_TTL,
            NegativeCacheConfig.DEFAULT_L2_MAX_SIZE,
            NegativeCacheConfig.DEFAULT_L2_TTL
        );
    }

    /**
     * Flatten nested group members into leaf repos using GroupMemberFlattener.
     * Returns the flat list of leaf repo names for direct querying.
     *
     * @param groupName Group repository name (for cycle-detection logging)
     * @return Flat, deduplicated list of leaf repo names (no nested groups)
     */
    private List<String> flattenMembers(final String groupName) {
        final com.auto1.pantera.group.GroupMemberFlattener flattener =
            new com.auto1.pantera.group.GroupMemberFlattener(
                name -> this.repos.config(name)
                    .map(c -> c.type() != null && c.type().endsWith("-group"))
                    .orElse(false),
                name -> this.repos.config(name)
                    .map(c -> c.members())
                    .orElse(List.of())
            );
        return flattener.flatten(groupName);
    }

    /**
     * Return the shared {@link AutoBlockRegistry} for {@code memberName}, creating one
     * with default settings on first access.  Subsequent lookups for the same name
     * (from different groups) return the same instance so circuit-breaker state is
     * consolidated across all groups that share a physical upstream.
     *
     * @param memberName Physical leaf repo name
     * @return Shared registry for that upstream
     */
    private AutoBlockRegistry getOrCreateMemberRegistry(final String memberName) {
        return this.memberRegistries.computeIfAbsent(
            memberName,
            n -> {
                EcsLogger.info("com.auto1.pantera")
                    .message("Member circuit-breaker registry created for upstream: " + n
                        + " (total shared registries: " + (this.memberRegistries.size() + 1) + ")")
                    .eventCategory("configuration")
                    .eventAction("circuit_breaker_init")
                    .field("log.source", "application")
                    .log();
                return new AutoBlockRegistry(this.circuitBreakerSettings);
            }
        );
    }

    /**
     * Get or create a per-repo {@link com.auto1.pantera.http.resilience.RepoBulkhead}
     * for the given group repository name (WI-09).
     *
     * @param repoName Group repository name
     * @return Per-repo bulkhead (created on first access with default limits)
     */
    private com.auto1.pantera.http.resilience.RepoBulkhead getOrCreateBulkhead(final String repoName) {
        return this.repoBulkheads.computeIfAbsent(
            repoName,
            n -> {
                final com.auto1.pantera.http.resilience.AdaptiveBulkheadLimits limits =
                    this.bulkheadTuningSupplier.get().toLimits();
                // Detail (repo name, permits, window) is folded into the
                // message string only — "bulkhead.*" is not ECS and would
                // 400 in Elastic. Live values surface via the Prometheus
                // gauge pantera_bulkhead_permits_current{repo}.
                EcsLogger.info("com.auto1.pantera")
                    .message("Per-repo bulkhead created for: " + n
                        + " (adaptive=" + limits.adaptive()
                        + " min=" + limits.minPermits()
                        + " max=" + limits.maxPermits()
                        + " initial=" + limits.initialPermits()
                        + " targetP99Ms=" + limits.targetP99Millis()
                        + " windowSec=" + limits.windowSeconds() + ")")
                    .eventCategory("configuration")
                    .eventAction("bulkhead_init")
                    .field("log.source", "application")
                    .log();
                final com.auto1.pantera.http.resilience.RepoBulkhead bh =
                    new com.auto1.pantera.http.resilience.RepoBulkhead(
                        n, limits, java.util.concurrent.ForkJoinPool.commonPool()
                    );
                // T-P12: publish to the JVM-wide registry so
                // BaseCachedProxySlice.response() can discover the bulkhead
                // without a constructor-time dependency on pantera-main.
                com.auto1.pantera.http.resilience.RepoBulkheadRegistry.instance()
                    .register(n, bh);
                // Expose the permit ceiling and the waiting requests as
                // Prometheus gauges. A gauge is registered once per
                // repository, so it reads whichever bulkhead is registered
                // under the name now, not the instance created here: that
                // one is replaced on a settings change.
                if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                    final com.auto1.pantera.http.resilience.RepoBulkheadRegistry registry =
                        com.auto1.pantera.http.resilience.RepoBulkheadRegistry.instance();
                    com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                        .registerBulkheadPermitsGauge(
                            n,
                            () -> registry.bulkheadFor(n)
                                .map(com.auto1.pantera.http.resilience.RepoBulkhead::currentPermits)
                                .orElse(0)
                        );
                    com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                        .registerBulkheadWaitingGauge(
                            n,
                            () -> registry.bulkheadFor(n)
                                .map(com.auto1.pantera.http.resilience.RepoBulkhead::waitingCount)
                                .orElse(0)
                        );
                }
                return bh;
            }
        );
    }

    /**
     * Slice's cache key.
     */
    record SliceKey(Key name, int port) {
    }

    /**
     * Slice's cache value.
     */
    record SliceValue(Slice slice, Optional<SharedJettyClients.Lease> client) {
    }

    /**
     * Stores and shares Jetty clients per unique HTTP client configuration.
     *
     * <p>Package-private (rather than {@code private}) so unit tests in the
     * same package — see {@code SharedJettyClientsInvalidateTest} — can
     * exercise {@link #invalidateAll} directly without going through the
     * heavyweight slice construction path.</p>
     */
    static final class SharedJettyClients {

        private final ConcurrentMap<HttpClientSettingsKey, SharedClient> clients = new ConcurrentHashMap<>();
        private final AtomicReference<MeterRegistry> metrics = new AtomicReference<>();

        SharedJettyClients() {
            // No supplier needed — the per-destination keep-alive pool cap is
            // sourced from the static HttpClientSettings each acquire builds with.
        }

        /**
         * Test hook: number of currently cached shared clients (one per
         * unique {@link HttpClientSettingsKey}). Drops to zero immediately
         * after {@link #invalidateAll} returns.
         */
        int cachedClientCount() {
            return this.clients.size();
        }

        /**
         * The cached client for these settings, if one exists; never
         * creates or retains one.
         *
         * @param settings HTTP client settings
         * @return Client
         */
        Optional<JettyClientSlices> peek(final HttpClientSettings settings) {
            return Optional.ofNullable(this.clients.get(HttpClientSettingsKey.from(settings)))
                .map(holder -> holder.client);
        }

        Lease acquire(final HttpClientSettings settings) {
            final HttpClientSettingsKey key = HttpClientSettingsKey.from(settings);
            final SharedClient holder = this.clients.compute(
                key,
                (ignored, existing) -> {
                    if (existing == null) {
                        final SharedClient created = new SharedClient(key);
                        created.retain();
                        return created;
                    }
                    existing.retain();
                    return existing;
                }
            );
            final MeterRegistry registry = this.metrics.get();
            if (registry != null) {
                holder.registerMetrics(registry);
            }
            return new Lease(this, key, holder);
        }

        /**
         * Drop every cached client so the next {@link #acquire} miss
         * builds a fresh one. Active leases keep their reference; the
         * per-lease {@code release()} path stops the client once refs
         * hit zero.
         */
        void invalidateAll() {
            // Snapshot keys to avoid concurrent-modification surprises while
            // we mutate the map.
            final java.util.List<HttpClientSettingsKey> keys =
                new java.util.ArrayList<>(this.clients.keySet());
            int evictedNoRefs = 0;
            int evictedHeld = 0;
            for (final HttpClientSettingsKey key : keys) {
                final SharedClient[] removedRef = new SharedClient[1];
                this.clients.computeIfPresent(key, (k, existing) -> {
                    existing.markEvicted();
                    removedRef[0] = existing;
                    return null;
                });
                final SharedClient removed = removedRef[0];
                if (removed != null && removed.referenceCount() == 0) {
                    // Race-safe: stop() is idempotent (guarded by
                    // JettyClientSlices.stopped). If a release() ran
                    // between markEvicted and this check it may have
                    // stopped already; that's fine.
                    removed.stop();
                    evictedNoRefs += 1;
                } else if (removed != null) {
                    evictedHeld += 1;
                }
            }
            EcsLogger.info("com.auto1.pantera")
                .message("Upstream Jetty client pool invalidated evicted_no_refs=" + evictedNoRefs
                    + " evicted_with_active_leases=" + evictedHeld)
                .eventCategory("configuration")
                .eventAction("http_client_invalidate")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        }

        void enableMetrics(final MeterRegistry registry) {
            this.metrics.set(registry);
            this.clients.values().forEach(client -> client.registerMetrics(registry));
        }

        /**
         * Block until every currently-tracked {@link SharedClient} has finished
         * its asynchronous Jetty start. Intended to be called from startup code
         * (never the event-loop) after all repositories have been pre-acquired,
         * so later {@code client()} calls find their {@code startFuture} already
         * complete and return without parking the caller.
         *
         * @param timeout Max time to wait for all clients to start.
         * @throws IllegalStateException if any client fails to start within the
         *     timeout; partially-started clients remain tracked for later retry.
         */
        void awaitAllStarted(final java.time.Duration timeout) {
            final java.util.List<CompletableFuture<Void>> futures = this.clients.values().stream()
                .map(c -> c.startFuture)
                .toList();
            if (futures.isEmpty()) {
                return;
            }
            try {
                CompletableFuture
                    .allOf(futures.toArray(new CompletableFuture[0]))
                    .get(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (final InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(
                    "Interrupted while waiting for Jetty clients to start", ex
                );
            } catch (final java.util.concurrent.ExecutionException
                           | java.util.concurrent.TimeoutException ex) {
                throw new IllegalStateException(
                    "Jetty client warm-up did not complete within " + timeout, ex
                );
            }
        }

        private void release(final HttpClientSettingsKey key, final SharedClient shared) {
            // Evicted clients have already been removed from the cache map;
            // their lifecycle is no longer tied to the map entry. Release
            // the lease's ref and stop when the last lease drops it.
            if (shared.isEvicted()) {
                final int remaining = shared.release();
                if (remaining == 0) {
                    shared.stop();
                }
                return;
            }
            this.clients.computeIfPresent(
                key,
                (ignored, existing) -> {
                    if (existing != shared) { // NOPMD CompareObjectsWithEquals - intentional identity check (cache eviction detection)
                        // The cached entry was replaced (evict + new acquire
                        // for the same key). Drop the lease's ref against
                        // the original SharedClient and stop if last.
                        final int remaining = shared.release();
                        if (remaining == 0) {
                            shared.stop();
                        }
                        return existing;
                    }
                    final int remaining = existing.release();
                    if (remaining == 0) {
                        existing.stop();
                        return null;
                    }
                    return existing;
                }
            );
        }

        static final class Lease implements AutoCloseable {
            private final SharedJettyClients owner;
            private final HttpClientSettingsKey key;
            private final SharedClient shared;
            private final AtomicBoolean closed = new AtomicBoolean(false);

            Lease(
                final SharedJettyClients owner,
                final HttpClientSettingsKey key,
                final SharedClient shared
            ) {
                this.owner = owner;
                this.key = key;
                this.shared = shared;
            }

            JettyClientSlices client() {
                return this.shared.client();
            }

            @Override
            public void close() {
                if (this.closed.compareAndSet(false, true)) {
                    this.owner.release(this.key, this.shared);
                }
            }
        }

        private static final class SharedClient {
            private final HttpClientSettingsKey key;
            private final JettyClientSlices client;
            private final CompletableFuture<Void> startFuture;
            private final AtomicInteger references = new AtomicInteger(0);
            private final AtomicBoolean metricsRegistered = new AtomicBoolean(false);
            /**
             * True once this client has been removed from the cache map by
             * {@link SharedJettyClients#invalidateAll()}. The ref-counted
             * lifecycle still applies — active leases keep using the client
             * until released — but the {@link SharedJettyClients#release}
             * path skips the map lookup and stops directly at refs==0.
             */
            private final AtomicBoolean evicted = new AtomicBoolean(false);

            SharedClient(final HttpClientSettingsKey key) {
                this.key = key;
                // HTTP/1.1 client with the keep-alive pool sized by the static
                // YAML settings.maxConnectionsPerDestination() (typical 20-50).
                this.client = new JettyClientSlices(key.toSettings());
                // DB-backed admin settings for the per-upstream breaker
                // (falls back to hardcoded defaults when no DB).
                this.client.circuitBreakerConfig(
                    com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.activeSupplier()
                );
                // Start the Jetty client on the dedicated resolve executor to avoid
                // blocking the Vert.x event loop. The start() call can take 100ms+
                // due to SSL context initialization and socket setup.
                this.startFuture = CompletableFuture.runAsync(
                    this.client::start, RESOLVE_EXECUTOR
                );
            }

            void retain() {
                this.references.incrementAndGet();
            }

            int release() {
                final int remaining = this.references.updateAndGet(current -> Math.max(0, current - 1));
                if (remaining == 0 && this.references.get() == 0) {
                    EcsLogger.debug("com.auto1.pantera")
                        .message(String.format("Jetty client reference count reached zero for settings key '%s'", this.key.metricId()))
                        .eventCategory("network")
                        .eventAction("client_release")
                        .field("log.source", "application")
                        .log();
                }
                return remaining;
            }

            int referenceCount() {
                return this.references.get();
            }

            void markEvicted() {
                this.evicted.set(true);
            }

            boolean isEvicted() {
                return this.evicted.get();
            }

            JettyClientSlices client() {
                // Ensure the client has finished starting before returning it.
                // The actual start() runs on RESOLVE_EXECUTOR, not the calling thread.
                this.startFuture.join();
                return this.client;
            }

            void registerMetrics(final MeterRegistry registry) {
                if (!this.metricsRegistered.compareAndSet(false, true)) {
                    return;
                }
                Gauge.builder("jetty.connection_pool.active", this, SharedClient::activeConnections)
                    .strongReference(true)
                    .tag("settings", this.key.metricId())
                    .register(registry);
                Gauge.builder("jetty.connection_pool.idle", this, SharedClient::idleConnections)
                    .strongReference(true)
                    .tag("settings", this.key.metricId())
                    .register(registry);
                Gauge.builder("jetty.connection_pool.max", this, SharedClient::maxConnections)
                    .strongReference(true)
                    .tag("settings", this.key.metricId())
                    .register(registry);
                Gauge.builder("jetty.connection_pool.pending", this, SharedClient::pendingConnections)
                    .strongReference(true)
                    .tag("settings", this.key.metricId())
                    .register(registry);
            }

            private double activeConnections() {
                return this.connectionMetric(AbstractConnectionPool::getActiveConnectionCount);
            }

            private double idleConnections() {
                return this.connectionMetric(AbstractConnectionPool::getIdleConnectionCount);
            }

            private double maxConnections() {
                return this.connectionMetric(AbstractConnectionPool::getMaxConnectionCount);
            }

            private double pendingConnections() {
                return this.connectionMetric(AbstractConnectionPool::getPendingConnectionCount);
            }

            private double connectionMetric(final ToIntFunction<AbstractConnectionPool> extractor) {
                return this.client.httpClient().getDestinations().stream()
                    .map(Destination::getConnectionPool)
                    .filter(AbstractConnectionPool.class::isInstance)
                    .map(AbstractConnectionPool.class::cast)
                    .mapToInt(extractor)
                    .sum();
            }

            void stop() {
                // Wait for start to complete before stopping to avoid race conditions.
                this.startFuture.join();
                this.client.stop();
            }
        }
    }

    /**
     * Signature of HTTP client settings used as a cache key.
     */
    private static final class HttpClientSettingsKey {

        private final boolean trustAll;
        private final String jksPath;
        private final String jksPwd;
        private final boolean followRedirects;
        private final long connectTimeout;
        private final long idleTimeout;
        private final long proxyTimeout;
        private final long connectionAcquireTimeout;
        private final int maxConnectionsPerDestination;
        private final int maxRequestsQueuedPerDestination;
        private final List<ProxySettingsKey> proxies;

        private HttpClientSettingsKey(
            final boolean trustAll,
            final String jksPath,
            final String jksPwd,
            final boolean followRedirects,
            final long connectTimeout,
            final long idleTimeout,
            final long proxyTimeout,
            final long connectionAcquireTimeout,
            final int maxConnectionsPerDestination,
            final int maxRequestsQueuedPerDestination,
            final List<ProxySettingsKey> proxies
        ) {
            this.trustAll = trustAll;
            this.jksPath = jksPath;
            this.jksPwd = jksPwd;
            this.followRedirects = followRedirects;
            this.connectTimeout = connectTimeout;
            this.idleTimeout = idleTimeout;
            this.proxyTimeout = proxyTimeout;
            this.connectionAcquireTimeout = connectionAcquireTimeout;
            this.maxConnectionsPerDestination = maxConnectionsPerDestination;
            this.maxRequestsQueuedPerDestination = maxRequestsQueuedPerDestination;
            this.proxies = proxies;
        }

        static HttpClientSettingsKey from(final HttpClientSettings settings) {
            return new HttpClientSettingsKey(
                settings.trustAll(),
                settings.jksPath(),
                settings.jksPwd(),
                settings.followRedirects(),
                settings.connectTimeout(),
                settings.idleTimeout(),
                settings.proxyTimeout(),
                settings.connectionAcquireTimeout(),
                settings.maxConnectionsPerDestination(),
                settings.maxRequestsQueuedPerDestination(),
                settings.proxies()
                    .stream()
                    .map(ProxySettingsKey::from)
                    .collect(Collectors.toUnmodifiableList())
            );
        }

        HttpClientSettings toSettings() {
            final HttpClientSettings copy = new HttpClientSettings()
                .setTrustAll(this.trustAll)
                .setFollowRedirects(this.followRedirects)
                .setConnectTimeout(this.connectTimeout)
                .setIdleTimeout(this.idleTimeout)
                .setProxyTimeout(this.proxyTimeout)
                .setConnectionAcquireTimeout(this.connectionAcquireTimeout)
                .setMaxConnectionsPerDestination(this.maxConnectionsPerDestination)
                .setMaxRequestsQueuedPerDestination(this.maxRequestsQueuedPerDestination);
            if (this.jksPath != null) {
                copy.setJksPath(this.jksPath);
            }
            if (this.jksPwd != null) {
                copy.setJksPwd(this.jksPwd);
            }
            final Set<String> seen = new HashSet<>();
            copy.proxies().forEach(proxy -> seen.add(proxy.uri().toString()));
            for (final ProxySettingsKey proxy : this.proxies) {
                if (seen.add(proxy.uri())) {
                    copy.addProxy(proxy.toProxySettings());
                }
            }
            return copy;
        }

        String metricId() {
            return Integer.toHexString(this.hashCode());
        }

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) {
                return true;
            }
            if (!(obj instanceof HttpClientSettingsKey other)) {
                return false;
            }
            return this.trustAll == other.trustAll
                && this.followRedirects == other.followRedirects
                && this.connectTimeout == other.connectTimeout
                && this.idleTimeout == other.idleTimeout
                && this.proxyTimeout == other.proxyTimeout
                && this.connectionAcquireTimeout == other.connectionAcquireTimeout
                && this.maxConnectionsPerDestination == other.maxConnectionsPerDestination
                && this.maxRequestsQueuedPerDestination == other.maxRequestsQueuedPerDestination
                && Objects.equals(this.jksPath, other.jksPath)
                && Objects.equals(this.jksPwd, other.jksPwd)
                && Objects.equals(this.proxies, other.proxies);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                this.trustAll,
                this.jksPath,
                this.jksPwd,
                this.followRedirects,
                this.connectTimeout,
                this.idleTimeout,
                this.proxyTimeout,
                this.connectionAcquireTimeout,
                this.maxConnectionsPerDestination,
                this.maxRequestsQueuedPerDestination,
                this.proxies
            );
        }
    }

    private record ProxySettingsKey(
        String uri,
        String realm,
        String user,
        String password
    ) {

        static ProxySettingsKey from(final ProxySettings proxy) {
            return new ProxySettingsKey(
                proxy.uri().toString(),
                proxy.basicRealm(),
                proxy.basicUser(),
                proxy.basicPwd()
            );
        }

        ProxySettings toProxySettings() {
            final ProxySettings proxy = new ProxySettings(URI.create(this.uri));
            if (!Strings.isNullOrEmpty(this.realm)) {
                proxy.setBasicRealm(this.realm);
                proxy.setBasicUser(this.user);
                proxy.setBasicPwd(this.password);
            }
            return proxy;
        }

        @Override
        public String toString() {
            return String.format("ProxySettingsKey{uri='%s'}", this.uri);
        }
    }
}

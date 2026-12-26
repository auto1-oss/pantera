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
package com.auto1.pantera.adapters.npm;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.GenericAuthenticator;
import com.auto1.pantera.http.group.RaceSlice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.npm.proxy.NpmProxy;
import com.auto1.pantera.npm.proxy.ReadAhead;
import com.auto1.pantera.npm.proxy.http.CachedNpmProxySlice;
import com.auto1.pantera.npm.proxy.http.NpmProxySlice;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;
import com.auto1.pantera.settings.repo.RepoConfig;

import java.net.MalformedURLException;
import java.net.URI;
import java.net.URL;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * NPM proxy adapter with maven-proxy feature parity.
 * Supports multiple remotes, authentication, priority ordering, and failover.
 *
 * @since 1.0
 */
public final class NpmProxyAdapter implements Slice {

    /**
     * Underlying slice implementation.
     */
    private final Slice slice;

    /**
     * Ctor.
     *
     * @param client HTTP client
     * @param cfg Repository configuration
     * @param queue Proxy artifact events queue
     * @param cooldown Cooldown service
     * @param cooldownMetadata Cooldown metadata filtering service
     */
    public NpmProxyAdapter(
        final ClientSlices client,
        final RepoConfig cfg,
        final Optional<Queue<ProxyArtifactEvent>> queue,
        final CooldownService cooldown,
        final CooldownMetadataService cooldownMetadata
    ) {
        final Optional<Storage> asto = cfg.storageOpt();
        // `url:` is optional for npm-proxy (unlike local npm -- see NpmSlice's
        // consumers): every downstream consumer of baseUrl (NpmProxySlice,
        // DownloadPackageSlice) already falls back to the client-facing base
        // stamped by SliceByPath/ClientBaseUrl when this is empty. Only
        // absence is tolerated here; a configured-but-malformed value still
        // fails fast the same way RepoConfig#url() does.
        final Optional<URL> baseUrl = cfg.urlOpt().map(NpmProxyAdapter::toUrl);
        final java.util.List<NpmProxy> proxies = new java.util.concurrent.CopyOnWriteArrayList<>();
        
        // Support multiple remotes with GroupResolver (similar to maven-proxy).
        // Each remote gets its own NpmProxy + NpmProxySlice, evaluated in
        // priority order.
        this.slice = new com.auto1.pantera.adapters.ReadOnlyProxySlice(new RaceSlice(
            cfg.remotes().stream().map(
                remote -> {
                    // Create authenticated client slice for this remote
                    final Slice remoteSlice = new AuthClientSlice(
                        new UriClientSlice(client, remote.uri()),
                        GenericAuthenticator.create(client, remote.uri(), remote.username(), remote.pwd())
                    );
                    
                    // Create NpmProxy for this remote with the 10-minute packument lifetime.
                    // The cache-write hook is passed as null: its only
                    // previous consumer was the speculative prefetch
                    // subsystem, deleted wholesale in M2 (analysis/plan/v1/PLAN.md).
                    // The packument-write hook IS wired (WS5.2, 2.3.0):
                    // every genuine packument save (cold fetch or a
                    // stale-while-revalidate refresh whose ETag came back
                    // changed) drops the cooldown FilteredMetadataCache
                    // envelope for the package so a version published
                    // upstream during a background refresh is visible on
                    // the next request instead of waiting out the
                    // envelope's own TTL on top of the packument TTL.
                    final Storage npmStorage = asto.orElseThrow(
                        () -> new IllegalStateException(
                            "npm-proxy requires storage to be set"
                        )
                    );
                    // Phase 11.5: wire fine-grained sub-phase profiler so
                    // /metrics/vertx exposes pantera_proxy_phase_seconds for
                    // npm_storage_* sub-phases tagged by repo name.
                    final String repoName = cfg.name();
                    final java.util.function.BiConsumer<String, Long> phaseRecorder =
                        (phase, durationNs) -> {
                            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                                    .recordProxyPhaseDuration(repoName, phase, durationNs);
                            }
                        };
                    final java.util.function.Consumer<String> packumentWriteHook = name ->
                        com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry
                            .instance()
                            .invalidateAfterProxyRefresh(cfg.type(), name);
                    final NpmProxy npmProxy = new NpmProxy(
                        npmStorage,
                        remoteSlice,
                        NpmProxy.DEFAULT_METADATA_TTL,
                        null,
                        packumentWriteHook,
                        phaseRecorder,
                        NpmProxyAdapter.readAhead(repoName)
                    );
                    proxies.add(npmProxy);
                    
                    // Wrap with NpmProxySlice
                    final Slice npmProxySlice = new NpmProxySlice(
                        "",  // Proxy repos don't need path prefix - routing handled by repo name
                        npmProxy,
                        queue,
                        cfg.name(),
                        cfg.type(),
                        cooldown,
                        cooldownMetadata,
                        remoteSlice,  // For security audit pass-through
                        baseUrl
                    );
                    
                    // Wrap with caching layer to prevent repeated 404 requests
                    return new CachedNpmProxySlice(
                        npmProxySlice,
                        asto,
                        cfg.name(),
                        remote.uri().toString(),
                        cfg.type()
                    );
                }
            ).collect(Collectors.toList())
        ), com.auto1.pantera.http.rq.RqMethod.POST);
        // Admin "refresh package": revalidate the cached packument through
        // every remote's own conditional-refresh path.
        com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators.instance().register(
            cfg.name(), pkg -> NpmProxyAdapter.revalidateAll(proxies, pkg)
        );
    }

    /**
     * Packument read-ahead settings of a repository, from the environment
     * ({@link ReadAhead.Settings#fromEnv}), with each outcome counted in
     * {@code pantera_npm_read_ahead_total}.
     *
     * @param repo Repository name
     * @return Settings
     */
    static ReadAhead.Settings readAhead(final String repo) {
        return ReadAhead.Settings.fromEnv(
            repo,
            outcome -> {
                if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                    com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                        .recordNpmReadAhead(repo, outcome);
                }
            }
        );
    }

    /**
     * Revalidate a package against every remote; outcomes are joined.
     *
     * @param proxies Per-remote proxies
     * @param pkg Package name
     * @return Future of the joined outcome
     */
    private static CompletableFuture<String> revalidateAll(
        final java.util.List<NpmProxy> proxies, final String pkg
    ) {
        final java.util.List<CompletableFuture<String>> all = proxies.stream()
            .map(proxy -> proxy.revalidate(pkg).exceptionally(err -> "failed"))
            .collect(Collectors.toList());
        return CompletableFuture.allOf(all.toArray(new CompletableFuture[0]))
            .thenApply(ignored -> all.stream()
                .map(CompletableFuture::join)
                .distinct()
                .collect(Collectors.joining(",")));
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        return this.slice.response(line, headers, body);
    }

    /**
     * Convert a configured {@code url:} string to a {@link URL}, mirroring
     * {@code RepoConfig#url()}'s conversion and exception behaviour exactly
     * -- the difference is only that this is called from inside {@code
     * Optional#map}, so it never runs for an absent value in the first place.
     *
     * @param str Configured URL string
     * @return Parsed URL
     */
    private static URL toUrl(final String str) {
        try {
            return URI.create(str).toURL();
        } catch (final MalformedURLException ex) {
            throw new IllegalArgumentException(
                String.format("Failed to build URL from '%s'", str),
                ex
            );
        }
    }
}

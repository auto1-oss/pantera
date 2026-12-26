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
package com.auto1.pantera.adapters.file;

import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlNode;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.files.FileProxySlice;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.GenericAuthenticator;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.group.RaceSlice;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.settings.repo.RepoConfig;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * File proxy adapter with maven-proxy feature parity.
 * Supports multiple remotes, authentication, priority ordering, and failover.
 */
public final class FileProxy implements Slice {

    private final Slice slice;

    /**
     * @param client HTTP client.
     * @param cfg Repository configuration.
     * @param events Artifact events queue
     * @param cooldown Cooldown service
     */
    public FileProxy(
        ClientSlices client, RepoConfig cfg, Optional<Queue<ArtifactEvent>> events,
        CooldownService cooldown
    ) {
        final Optional<Storage> asto = cfg.storageOpt();
        final Supplier<MetadataFreshness> metadata = FileProxy.metadata(cfg);
        // Support multiple remotes with GroupResolver (like maven-proxy)
        // Each remote gets its own FileProxySlice, evaluated in priority order
        this.slice = new com.auto1.pantera.adapters.ReadOnlyProxySlice(new RaceSlice(
            cfg.remotes().stream().map(
                remote -> new FileProxySlice(
                    new AuthClientSlice(
                        new UriClientSlice(client, remote.uri()),
                        GenericAuthenticator.create(client, remote.uri(), remote.username(), remote.pwd())
                    ),
                    asto.<Cache>map(FromStorageCache::new).orElse(Cache.NOP),
                    asto.<Queue<ArtifactEvent>>flatMap(ignored -> events),
                    cfg.name(),
                    cfg.type(),
                    cooldown,
                    remote.uri().toString(),
                    // Cache-first: a stored copy is served before cooldown or any
                    // upstream request, and cache-only group probes can answer.
                    asto,
                    metadata
                )
            ).collect(Collectors.toList())
        ));
    }

    @Override
    public CompletableFuture<Response> response(
        RequestLine line,
        Headers headers,
        Content body
    ) {
        return slice.response(line, headers, body);
    }

    /**
     * Metadata rule of a repository: its own {@code metadata_paths} and
     * {@code metadata_max_age} where it sets them, else the global settings,
     * read on every request so that a change of the global settings applies
     * at once. The repository API refuses an invalid value on save; one that
     * reaches here anyway (a YAML file) is ignored with a WARN, and the global
     * value applies.
     *
     * @param cfg Repository configuration
     * @return Supplier of the rule in force
     */
    private static Supplier<MetadataFreshness> metadata(final RepoConfig cfg) {
        final YamlMapping yaml = cfg.repoYaml();
        final Optional<List<String>> paths = FileProxy.ownPaths(cfg, yaml);
        final Optional<Duration> age = FileProxy.ownAge(cfg, yaml);
        return () -> {
            final MetadataFreshness global = FileProxyMetadataSettingsRegistry.active();
            return new MetadataFreshness(
                paths.orElse(global.globs()), age.orElse(global.maxAge())
            );
        };
    }

    private static Optional<List<String>> ownPaths(final RepoConfig cfg, final YamlMapping yaml) {
        Optional<List<String>> res = Optional.empty();
        final YamlNode node = yaml == null ? null : yaml.value("metadata_paths");
        if (node instanceof YamlSequence seq) {
            try {
                final List<String> globs = new ArrayList<>();
                seq.values().forEach(item -> globs.add(item.asScalar().value()));
                res = Optional.of(
                    new MetadataFreshness(globs, MetadataFreshness.DEFAULT_MAX_AGE).globs()
                );
            } catch (final IllegalArgumentException | ClassCastException ex) {
                FileProxy.ignored(cfg, "metadata_paths", ex);
            }
        } else if (node != null) {
            FileProxy.ignored(cfg, "metadata_paths", null);
        }
        return res;
    }

    private static Optional<Duration> ownAge(final RepoConfig cfg, final YamlMapping yaml) {
        Optional<Duration> res = Optional.empty();
        final String raw = yaml == null ? null : yaml.string("metadata_max_age");
        if (raw != null) {
            try {
                res = Optional.of(
                    new MetadataFreshness(List.of(), MetadataFreshness.parsePeriod(raw)).maxAge()
                );
            } catch (final IllegalArgumentException ex) {
                FileProxy.ignored(cfg, "metadata_max_age", ex);
            }
        }
        return res;
    }

    private static void ignored(final RepoConfig cfg, final String key, final Throwable err) {
        final EcsLogger log = EcsLogger.warn("com.auto1.pantera.adapters.file")
            .message(
                String.format(
                    "Repository '%s' ignores %s: not valid; the global setting applies",
                    cfg.name(), key
                )
            )
            .eventCategory("configuration")
            .eventAction("repository_config_invalid")
            .eventOutcome("failure")
            .field("event.reason", key)
            .field("repository.name", cfg.name())
            .field("repository.type", cfg.type())
            .field("log.source", "application");
        if (err != null) {
            log.error(err);
        }
        log.log();
    }
}

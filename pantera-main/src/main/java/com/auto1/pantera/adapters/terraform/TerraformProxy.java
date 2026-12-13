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
package com.auto1.pantera.adapters.terraform;

import com.amihaiemil.eoyaml.YamlMapping;
import com.amihaiemil.eoyaml.YamlSequence;
import com.auto1.pantera.adapters.ReadOnlyProxySlice;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyrings;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.terraform.InMemoryShasumPins;
import com.auto1.pantera.terraform.ShasumPins;
import com.auto1.pantera.terraform.TerraformProxySlice;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Terraform and OpenTofu proxy adapter: one remote registry per repository.
 * The repository may set {@code download_hosts}, the hosts a download may be
 * fetched from; the default list applies otherwise.
 *
 * @since 2.2.21
 */
public final class TerraformProxy implements Slice {

    /**
     * Key of the hosts a download may be fetched from.
     */
    static final String DOWNLOAD_HOSTS = "download_hosts";

    /**
     * Underlying slice.
     */
    private final Slice slice;

    /**
     * Ctor.
     *
     * @param client HTTP client
     * @param cfg Repository configuration
     * @param events Artifact events queue
     * @param cooldown Cooldown service
     * @param pins Pins of the package sums
     */
    public TerraformProxy(
        final ClientSlices client, final RepoConfig cfg,
        final Optional<Queue<ArtifactEvent>> events, final CooldownService cooldown,
        final ShasumPins pins
    ) {
        this.slice = new ReadOnlyProxySlice(
            new TerraformProxySlice(
                client,
                cfg.remotes().get(0).uri(),
                cfg.storage(),
                cfg.name(),
                cooldown,
                ScopedKeyrings.active(),
                pins,
                TerraformProxy.downloadHosts(cfg.repoYaml()),
                events
            )
        );
    }

    /**
     * Ctor with pins held in memory.
     *
     * @param client HTTP client
     * @param cfg Repository configuration
     * @param events Artifact events queue
     * @param cooldown Cooldown service
     */
    public TerraformProxy(
        final ClientSlices client, final RepoConfig cfg,
        final Optional<Queue<ArtifactEvent>> events, final CooldownService cooldown
    ) {
        this(client, cfg, events, cooldown, new InMemoryShasumPins());
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        return this.slice.response(line, headers, body);
    }

    /**
     * Hosts a download may be fetched from.
     *
     * @param yaml Repository YAML
     * @return The repository's {@code download_hosts}, else the defaults
     */
    static Set<String> downloadHosts(final YamlMapping yaml) {
        final YamlSequence seq = yaml == null ? null : yaml.yamlSequence(TerraformProxy.DOWNLOAD_HOSTS);
        final Set<String> res;
        if (seq == null || seq.isEmpty()) {
            res = TerraformProxySlice.DEFAULT_DOWNLOAD_HOSTS;
        } else {
            res = new LinkedHashSet<>();
            seq.values().forEach(
                node -> res.add(node.asScalar().value().trim().toLowerCase(java.util.Locale.ROOT))
            );
        }
        return res;
    }
}

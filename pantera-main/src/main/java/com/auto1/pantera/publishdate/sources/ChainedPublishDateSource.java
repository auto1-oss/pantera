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
package com.auto1.pantera.publishdate.sources;

import com.auto1.pantera.publishdate.PublishDateSource;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

/**
 * Composes a primary {@link PublishDateSource} with a fallback.
 *
 * <p>The primary source is tried first. Only when it answered that it has no
 * date ({@code Optional.empty()}: the artifact is not there) is the fallback
 * asked. A primary that failed (timeout, {@code 429}, {@code 5xx}, a
 * connection error) fails the lookup: it said nothing about the artifact, and
 * the fallback's "not found" would be read as "no date", which cooldown
 * allows. A failure of the fallback fails the lookup too.</p>
 *
 * <p>Example: {@link MavenHeadSource} (fast, ~67ms) as primary,
 * {@link JFrogStorageApiSource} (~500ms) as fallback. ~95% of artifacts
 * resolve via the fast primary path.</p>
 */
public final class ChainedPublishDateSource implements PublishDateSource {

    private final PublishDateSource primary;
    private final PublishDateSource fallback;

    public ChainedPublishDateSource(
        final PublishDateSource primary,
        final PublishDateSource fallback
    ) {
        this.primary = primary;
        this.fallback = fallback;
    }

    @Override
    public String repoType() {
        return this.primary.repoType();
    }

    @Override
    public String sourceId() {
        return this.primary.sourceId() + "+" + this.fallback.sourceId();
    }

    @Override
    public CompletableFuture<Optional<Instant>> fetch(
        final String name,
        final String version
    ) {
        return this.primary.fetch(name, version)
            .thenCompose(opt -> {
                if (opt.isPresent()) {
                    return CompletableFuture.completedFuture(opt);
                }
                return this.fallback.fetch(name, version);
            });
    }
}

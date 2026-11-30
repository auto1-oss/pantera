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

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMappingBuilder;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.timeout.AutoBlockSettings;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.TestStoragesCache;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A repository that declares its own cooldown window
 * ({@code cooldown.duration} in its config) has the stored blocks brought in
 * line when that window is set, changed or removed.
 *
 * @since 2.2.18
 */
final class RepoCooldownWindowBlocksTest {

    @Test
    void blocksAreAlignedWhenARepositoryGetsItsOwnWindow(@TempDir final Path tmp) {
        final Repos repos = new Repos();
        repos.put(RepoCooldownWindowBlocksTest.repo("files", tmp, Optional.empty()));
        final Aligning cooldown = new Aligning();
        final RepositorySlices slices = RepoCooldownWindowBlocksTest.slices(repos, cooldown);
        repos.put(RepoCooldownWindowBlocksTest.repo("files", tmp, Optional.of("PT1H")));
        slices.invalidateRepo("files");
        MatcherAssert.assertThat(cooldown.actors, new IsEqual<>(List.of("system")));
    }

    @Test
    void blocksAreAlignedWhenARepositoryLosesItsOwnWindow(@TempDir final Path tmp) {
        final Repos repos = new Repos();
        repos.put(RepoCooldownWindowBlocksTest.repo("files", tmp, Optional.of("PT1H")));
        final Aligning cooldown = new Aligning();
        final RepositorySlices slices = RepoCooldownWindowBlocksTest.slices(repos, cooldown);
        repos.put(RepoCooldownWindowBlocksTest.repo("files", tmp, Optional.empty()));
        slices.invalidateRepo("files");
        MatcherAssert.assertThat(cooldown.actors, new IsEqual<>(List.of("system")));
    }

    @Test
    void nothingIsAlignedWhenARepositoryChangeLeavesItsWindowAlone(@TempDir final Path tmp) {
        final Repos repos = new Repos();
        repos.put(RepoCooldownWindowBlocksTest.repo("files", tmp, Optional.of("PT1H")));
        final Aligning cooldown = new Aligning();
        final RepositorySlices slices = RepoCooldownWindowBlocksTest.slices(repos, cooldown);
        slices.invalidateRepo("files");
        MatcherAssert.assertThat(cooldown.actors, new IsEqual<>(List.of()));
    }

    /**
     * Repository slices over a cooldown service.
     *
     * @param repos Repositories
     * @param cooldown Cooldown service
     * @return Slices
     */
    private static RepositorySlices slices(final Repos repos, final CooldownService cooldown) {
        return new RepositorySlices(
            new TestSettings(), repos, new NoTokens(), AutoBlockSettings::defaults, cooldown
        );
    }

    /**
     * File repository config, with its own cooldown window or without.
     *
     * @param name Name
     * @param dir Storage dir
     * @param window ISO-8601 cooldown window, if the repository declares one
     * @return Config
     */
    private static RepoConfig repo(
        final String name, final Path dir, final Optional<String> window
    ) {
        YamlMappingBuilder repo = Yaml.createYamlMappingBuilder()
            .add("type", "file")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs")
                    .add("path", dir.toString())
                    .build()
            );
        if (window.isPresent()) {
            repo = repo.add(
                "cooldown",
                Yaml.createYamlMappingBuilder().add("duration", window.get()).build()
            );
        }
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name),
            new TestStoragesCache(),
            false
        );
    }

    /**
     * Mutable set of repositories.
     *
     * @since 2.2.18
     */
    private static final class Repos implements Repositories {

        /**
         * Configs by name.
         */
        private final Map<String, RepoConfig> cfgs = new ConcurrentHashMap<>();

        /**
         * Add or replace a config.
         *
         * @param cfg Config
         */
        void put(final RepoConfig cfg) {
            this.cfgs.put(cfg.name(), cfg);
        }

        @Override
        public Optional<RepoConfig> config(final String name) {
            return Optional.ofNullable(this.cfgs.get(name));
        }

        @Override
        public Collection<RepoConfig> configs() {
            return List.copyOf(this.cfgs.values());
        }
    }

    /**
     * Token service that knows no token.
     *
     * @since 2.2.18
     */
    private static final class NoTokens implements Tokens {

        @Override
        public TokenAuthentication auth() {
            return token -> CompletableFuture.completedFuture(Optional.<AuthUser>empty());
        }

        @Override
        public String generate(final AuthUser user) {
            throw new UnsupportedOperationException();
        }
    }

    /**
     * Cooldown service that records the alignments asked of it.
     *
     * @since 2.2.18
     */
    private static final class Aligning implements CooldownService {

        /**
         * Who asked, in order.
         */
        private final List<String> actors = new CopyOnWriteArrayList<>();

        @Override
        public CompletableFuture<BlockAlignment> alignBlocks(final String actor) {
            this.actors.add(actor);
            return CompletableFuture.completedFuture(BlockAlignment.NONE);
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}

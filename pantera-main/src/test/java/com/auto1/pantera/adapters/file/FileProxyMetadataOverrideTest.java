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

import com.amihaiemil.eoyaml.Yaml;
import com.amihaiemil.eoyaml.YamlMappingBuilder;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.http.cache.MetadataFreshness;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.test.TestStoragesCache;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code metadata_paths} / {@code metadata_max_age} of a repository override
 * the global settings of {@link FileProxyMetadataSettingsRegistry}; without
 * them the global settings apply.
 *
 * @since 2.2.21
 */
@Timeout(value = 60, unit = TimeUnit.SECONDS)
final class FileProxyMetadataOverrideTest {

    @AfterEach
    void tearDown() {
        FileProxyMetadataSettingsRegistry.uninstall();
    }

    @Test
    void repositoryValuesOverrideTheGlobalOnes(@TempDir final Path dir) throws Exception {
        FileProxyMetadataSettingsRegistry.install(
            () -> new MetadataFreshness(List.of("**/index.json"), Duration.ofHours(2))
        );
        final RepoConfig cfg = FileProxyMetadataOverrideTest.config(
            dir, Yaml.createYamlSequenceBuilder().add("**/versions.json").build(), "PT1H"
        );
        final AtomicInteger calls = new AtomicInteger();
        final FileProxy proxy = new FileProxy(
            new Clients(calls), cfg, Optional.empty(), NoopCooldownService.INSTANCE
        );
        FileProxyMetadataOverrideTest.stored(dir, cfg, "dist/index.json", Duration.ofHours(5));
        FileProxyMetadataOverrideTest.get(proxy, "/dist/index.json");
        MatcherAssert.assertThat(
            "the global glob no longer applies: index.json is content here",
            calls.get(), new IsEqual<>(0)
        );
        FileProxyMetadataOverrideTest.stored(
            dir, cfg, "dist/versions.json", Duration.ofMinutes(90)
        );
        FileProxyMetadataOverrideTest.get(proxy, "/dist/versions.json");
        FileProxyMetadataOverrideTest.await(calls, 1);
        MatcherAssert.assertThat(
            "90 minutes is stale for the repository's own period of one hour",
            calls.get(), new IsEqual<>(1)
        );
    }

    @Test
    void withoutRepositoryValuesTheGlobalOnesApply(@TempDir final Path dir) throws Exception {
        FileProxyMetadataSettingsRegistry.install(
            () -> new MetadataFreshness(List.of("**/index.json"), Duration.ofHours(2))
        );
        final RepoConfig cfg = FileProxyMetadataOverrideTest.config(dir, null, null);
        final AtomicInteger calls = new AtomicInteger();
        final FileProxy proxy = new FileProxy(
            new Clients(calls), cfg, Optional.empty(), NoopCooldownService.INSTANCE
        );
        FileProxyMetadataOverrideTest.stored(dir, cfg, "dist/index.json", Duration.ofHours(1));
        FileProxyMetadataOverrideTest.get(proxy, "/dist/index.json");
        MatcherAssert.assertThat(
            "one hour is fresh for the global two", calls.get(), new IsEqual<>(0)
        );
        FileProxyMetadataOverrideTest.stored(dir, cfg, "dist/index.json", Duration.ofHours(3));
        FileProxyMetadataOverrideTest.get(proxy, "/dist/index.json");
        FileProxyMetadataOverrideTest.await(calls, 1);
        MatcherAssert.assertThat(
            "three hours is stale for the global two", calls.get(), new IsEqual<>(1)
        );
    }

    @Test
    void invalidRepositoryValuesFallBackToTheGlobalOnes(@TempDir final Path dir)
        throws Exception {
        FileProxyMetadataSettingsRegistry.install(
            () -> new MetadataFreshness(List.of("**/index.json"), Duration.ofHours(2))
        );
        final RepoConfig cfg = FileProxyMetadataOverrideTest.config(
            dir, Yaml.createYamlSequenceBuilder().add("a/[b").build(), "soon"
        );
        final AtomicInteger calls = new AtomicInteger();
        final FileProxy proxy = new FileProxy(
            new Clients(calls), cfg, Optional.empty(), NoopCooldownService.INSTANCE
        );
        FileProxyMetadataOverrideTest.stored(dir, cfg, "dist/index.json", Duration.ofHours(3));
        FileProxyMetadataOverrideTest.get(proxy, "/dist/index.json");
        FileProxyMetadataOverrideTest.await(calls, 1);
        MatcherAssert.assertThat(
            "the global rule applies", calls.get(), new IsEqual<>(1)
        );
    }

    private static void get(final Slice proxy, final String path) {
        proxy.response(new RequestLine(RqMethod.GET, path), Headers.EMPTY, Content.EMPTY)
            .join().body().asBytes();
    }

    private static void await(final AtomicInteger calls, final int expected) throws Exception {
        for (int idx = 0; idx < 400 && calls.get() < expected; idx += 1) {
            TimeUnit.MILLISECONDS.sleep(25L);
        }
        TimeUnit.MILLISECONDS.sleep(100L);
    }

    /**
     * Put a file into the repository's storage and age it.
     */
    private static void stored(
        final Path dir, final RepoConfig cfg, final String key, final Duration age
    ) throws Exception {
        cfg.storageOpt().orElseThrow()
            .save(new Key.From(key), new Content.From("old".getBytes())).join();
        final String name = key.substring(key.lastIndexOf('/') + 1);
        try (Stream<Path> files = Files.walk(dir)) {
            for (final Path file : files
                .filter(path -> path.getFileName().toString().equals(name)).toList()) {
                Files.setLastModifiedTime(file, FileTime.from(Instant.now().minus(age)));
            }
        }
    }

    private static RepoConfig config(
        final Path dir, final com.amihaiemil.eoyaml.YamlSequence paths, final String age
    ) {
        YamlMappingBuilder repo = Yaml.createYamlMappingBuilder()
            .add("type", "file-proxy")
            .add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", "http://upstream.test").build()
                ).build()
            )
            .add(
                "storage",
                Yaml.createYamlMappingBuilder()
                    .add("type", "fs").add("path", dir.toString()).build()
            );
        if (paths != null) {
            repo = repo.add("metadata_paths", paths);
        }
        if (age != null) {
            repo = repo.add("metadata_max_age", age);
        }
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            // a name of its own: refreshes in flight are shared per repository name
            new Key.From(dir.getFileName() + ".yml"), new TestStoragesCache(), false
        );
    }

    /**
     * Client slices whose every upstream counts calls.
     */
    private static final class Clients implements ClientSlices {

        private final AtomicInteger calls;

        Clients(final AtomicInteger calls) {
            this.calls = calls;
        }

        @Override
        public Slice http(final String host) {
            return this.upstream();
        }

        @Override
        public Slice http(final String host, final int port) {
            return this.upstream();
        }

        @Override
        public Slice https(final String host) {
            return this.upstream();
        }

        @Override
        public Slice https(final String host, final int port) {
            return this.upstream();
        }

        private Slice upstream() {
            return (line, headers, body) -> {
                this.calls.incrementAndGet();
                return CompletableFuture.completedFuture(
                    ResponseBuilder.ok().body("new".getBytes()).build()
                );
            };
        }
    }
}

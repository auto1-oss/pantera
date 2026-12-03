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
import com.amihaiemil.eoyaml.YamlSequenceBuilder;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.metrics.MicrometerMetrics;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.TestStoragesCache;
import io.micrometer.prometheus.PrometheusConfig;
import io.micrometer.prometheus.PrometheusMeterRegistry;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Requests a group sends to its members are not counted as requests to the
 * members, whichever group path sends them: every member slice a group gets
 * from {@link RepositorySlices} marks its requests as internal. Read from a
 * Prometheus scrape (one JVM per test class in this module).
 *
 * @since 2.2.20
 */
final class GroupMemberMetricsWiringTest {

    /**
     * Bearer token the test token service accepts.
     */
    private static final String TOKEN = "alice-token";

    /**
     * Registry the metrics endpoint would scrape.
     */
    private static PrometheusMeterRegistry registry;

    @BeforeAll
    static void metrics() {
        GroupMemberMetricsWiringTest.registry =
            new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        MicrometerMetrics.initialize(GroupMemberMetricsWiringTest.registry);
    }

    @Test
    void mavenGroupMetadataWalkCountsTheGroupOnly(@TempDir final Path tmp) throws Exception {
        final RepoConfig hosted = GroupMemberMetricsWiringTest.repo(
            "mhosted", "maven", tmp.resolve("mhosted")
        );
        hosted.storage().save(
            new Key.From("com/example/lib/maven-metadata.xml"),
            new Content.From(
                ("<?xml version=\"1.0\" encoding=\"UTF-8\"?><metadata><groupId>com.example"
                    + "</groupId><artifactId>lib</artifactId><versioning><latest>1.0</latest>"
                    + "<versions><version>1.0</version></versions></versioning></metadata>")
                    .getBytes(StandardCharsets.UTF_8)
            )
        ).join();
        final Repos repos = new Repos();
        repos.put(hosted);
        repos.put(GroupMemberMetricsWiringTest.group("mgroup", "maven-group", "mhosted"));
        final RepositorySlices slices = new RepositorySlices(
            new TestSettings(), repos, new AliceTokens()
        );
        final int status = slices.slice(new Key.From("mgroup"), 8080).response(
            new RequestLine(RqMethod.GET, "/mgroup/com/example/lib/maven-metadata.xml"),
            Headers.from(new Authorization.Bearer(GroupMemberMetricsWiringTest.TOKEN)),
            Content.EMPTY
        ).thenCompose(
            rsp -> rsp.body().asBytesFuture().thenApply(bytes -> rsp.status().code())
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat("the group answered", status, new IsEqual<>(200));
        MatcherAssert.assertThat(
            "the client's request counts for the group",
            GroupMemberMetricsWiringTest.requests("mgroup"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "the group's call to its member does not count for the member",
            GroupMemberMetricsWiringTest.requests("mhosted"), new IsEqual<>(0.0)
        );
    }

    @Test
    void npmGroupAuditCountsTheGroupOnly(@TempDir final Path tmp) throws Exception {
        final Repos repos = new Repos();
        repos.put(GroupMemberMetricsWiringTest.repo("nhosted", "npm", tmp.resolve("nhosted")));
        repos.put(GroupMemberMetricsWiringTest.group("ngroup", "npm-group", "nhosted"));
        final RepositorySlices slices = new RepositorySlices(
            new TestSettings(), repos, new AliceTokens()
        );
        slices.slice(new Key.From("ngroup"), 8080).response(
            new RequestLine(RqMethod.POST, "/ngroup/-/npm/v1/security/audits/quick"),
            Headers.from(new Authorization.Bearer(GroupMemberMetricsWiringTest.TOKEN)),
            new Content.From(
                "{\"name\":\"app\",\"version\":\"1.0.0\",\"requires\":{},\"dependencies\":{}}"
                    .getBytes(StandardCharsets.UTF_8)
            )
        ).thenCompose(rsp -> rsp.body().asBytesFuture()).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the client's audit counts for the group",
            GroupMemberMetricsWiringTest.requests("ngroup"), new IsEqual<>(1.0)
        );
        MatcherAssert.assertThat(
            "the group's audit call to its member does not count for the member",
            GroupMemberMetricsWiringTest.requests("nhosted"), new IsEqual<>(0.0)
        );
    }

    /**
     * Requests of a repository in the scrape, over all methods and statuses.
     * @param repo Repository name
     * @return Sum, 0 when there is no series
     */
    private static double requests(final String repo) {
        return GroupMemberMetricsWiringTest.registry.scrape().lines()
            .filter(line -> line.startsWith("pantera_repo_requests_total{"))
            .filter(line -> line.contains("repo_name=\"" + repo + "\""))
            .mapToDouble(line -> Double.parseDouble(line.substring(line.lastIndexOf(' ') + 1)))
            .sum();
    }

    /**
     * Hosted repository config over a directory.
     * @param name Name
     * @param type Repository type
     * @param dir Storage dir
     * @return Config
     */
    private static RepoConfig repo(final String name, final String type, final Path dir) {
        return GroupMemberMetricsWiringTest.config(
            name,
            Yaml.createYamlMappingBuilder()
                .add("type", type)
                .add(
                    "storage",
                    Yaml.createYamlMappingBuilder()
                        .add("type", "fs")
                        .add("path", dir.toString())
                        .build()
                )
        );
    }

    /**
     * Group config.
     * @param name Name
     * @param type Group type
     * @param members Members
     * @return Config
     */
    private static RepoConfig group(final String name, final String type, final String... members) {
        YamlSequenceBuilder seq = Yaml.createYamlSequenceBuilder();
        for (final String member : members) {
            seq = seq.add(member);
        }
        return GroupMemberMetricsWiringTest.config(
            name,
            Yaml.createYamlMappingBuilder()
                .add("type", type)
                .add("members", seq.build())
        );
    }

    /**
     * Repo config.
     * @param name Name
     * @param repo Repo YAML
     * @return Config
     */
    private static RepoConfig config(final String name, final YamlMappingBuilder repo) {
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
     */
    private static final class Repos implements Repositories {

        /**
         * Configs by name.
         */
        private final Map<String, RepoConfig> cfgs = new ConcurrentHashMap<>();

        /**
         * Add or replace a config.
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
     * Token service accepting one bearer token for "alice".
     */
    private static final class AliceTokens implements Tokens {

        @Override
        public TokenAuthentication auth() {
            return token -> CompletableFuture.completedFuture(
                GroupMemberMetricsWiringTest.TOKEN.equals(token)
                    ? Optional.of(new AuthUser("alice", "test"))
                    : Optional.<AuthUser>empty()
            );
        }

        @Override
        public String generate(final AuthUser user) {
            return "token-for-" + user.name();
        }
    }
}

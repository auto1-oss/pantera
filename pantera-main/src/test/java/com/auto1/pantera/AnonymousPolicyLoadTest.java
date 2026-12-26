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
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.security.perms.EmptyPermissions;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.TestStoragesCache;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A config that carries {@code anonymous_write} on a proxy or a group is
 * loaded with the flag ignored and one WARN; a hosted repository keeps it.
 *
 * @since 2.2.21
 */
final class AnonymousPolicyLoadTest {

    /**
     * Logger of the load-time warning.
     */
    private static final String LOGGER = "com.auto1.pantera.settings";

    /**
     * Artifact path.
     */
    private static final String JAR = "com/x/1.0/x-1.0.jar";

    @Test
    void proxyWriteFlagIgnored(@TempDir final Path tmp) throws Exception {
        final RepoConfig cfg = AnonymousPolicyLoadTest.repo(
            "mproxy", AnonymousPolicyLoadTest.open("maven-proxy", tmp).add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", "http://127.0.0.1:9").build()
                ).build()
            )
        );
        try (LogCapture capture = LogCapture.of(AnonymousPolicyLoadTest.LOGGER)) {
            final Response first = AnonymousPolicyLoadTest.put(cfg);
            final Response second = AnonymousPolicyLoadTest.put(cfg);
            MatcherAssert.assertThat(
                "the flag grants no upload on a proxy",
                first.status().code(), new IsEqual<>(401)
            );
            MatcherAssert.assertThat(
                "again", second.status().code(), new IsEqual<>(401)
            );
            MatcherAssert.assertThat(
                "one WARN per loaded config",
                capture.action("repository_config_invalid").size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "with the reason",
                capture.action("repository_config_invalid").get(0).get("event.reason"),
                new IsEqual<>("anonymous_write_not_hosted")
            );
        }
    }

    @Test
    void hostedKeepsWriteFlagWithoutWarning(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig hosted = AnonymousPolicyLoadTest.repo(
            "mvn", AnonymousPolicyLoadTest.open("maven", tmp)
        );
        try (LogCapture capture = LogCapture.of(AnonymousPolicyLoadTest.LOGGER)) {
            MatcherAssert.assertThat(
                "a hosted repository still takes an anonymous upload",
                AnonymousPolicyLoadTest.put(hosted).status().code(), new IsEqual<>(201)
            );
            MatcherAssert.assertThat(
                "and logs nothing",
                capture.action("repository_config_invalid").size(), new IsEqual<>(0)
            );
        }
    }

    private static YamlMappingBuilder open(final String type, final Path dir) {
        return Yaml.createYamlMappingBuilder()
            .add("type", type)
            .add("anonymous_read", "true")
            .add("anonymous_write", "true")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder().add("type", "fs")
                    .add("path", dir.toString()).build()
            );
    }

    private static RepoConfig repo(final String name, final YamlMappingBuilder repo) {
        return RepoConfig.from(
            Yaml.createYamlMappingBuilder().add("repo", repo.build()).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name),
            new TestStoragesCache(),
            false
        );
    }

    private static Response put(final RepoConfig cfg) throws Exception {
        return new RepositorySlices(
            new TestSettings(user -> EmptyPermissions.INSTANCE),
            new Repositories() {
                @Override
                public Optional<RepoConfig> config(final String name) {
                    return Optional.of(cfg).filter(item -> item.name().equals(name));
                }

                @Override
                public Collection<RepoConfig> configs() {
                    return List.of(cfg);
                }
            },
            new NoTokens()
        ).slice(new Key.From(cfg.name()), 5000)
            .response(
                new RequestLine(RqMethod.PUT, "/" + cfg.name() + "/" + AnonymousPolicyLoadTest.JAR),
                Headers.EMPTY.copy(),
                new Content.From("jar".getBytes(StandardCharsets.UTF_8))
            ).get(30, TimeUnit.SECONDS);
    }

    /**
     * Token service that accepts no token.
     */
    private static final class NoTokens implements Tokens {

        @Override
        public TokenAuthentication auth() {
            return token -> CompletableFuture.completedFuture(Optional.<AuthUser>empty());
        }

        @Override
        public String generate(final AuthUser user) {
            return "unused";
        }
    }
}

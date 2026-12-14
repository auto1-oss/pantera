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
import com.auto1.pantera.asto.SubStorage;
import com.auto1.pantera.docker.ManifestReference;
import com.auto1.pantera.docker.asto.AstoDocker;
import com.auto1.pantera.docker.asto.RegistryRoot;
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
 * The anonymous grant through the REAL {@link RepositorySlices} wiring, with
 * a policy that allows nobody anything: the repository flags alone decide
 * what a request without credentials may do. {@code anonymous_write} covers
 * uploads, never a delete or an eviction, and the docker {@code /v2/} ping
 * of a repository on its own port keeps asking for credentials.
 *
 * @since 2.2.21
 */
final class AnonymousGrantWiringTest {

    /**
     * Stored artifact path, below the repository.
     */
    private static final String JAR = "com/x/1.0/x-1.0.jar";

    /**
     * Port of the docker repository.
     */
    private static final int PORT = 5000;

    @Test
    void anonymousDeleteChallengedOnHostedWithAnonymousWrite(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.repo(
            "mvn", AnonymousGrantWiringTest.open("maven", tmp)
        );
        cfg.storage().save(new Key.From(JAR), new Content.From(new byte[]{1})).join();
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.DELETE, "/mvn/" + JAR)
        );
        MatcherAssert.assertThat(
            "an anonymous delete is challenged", res.status().code(), new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "with a challenge",
            res.headers().find("WWW-Authenticate").isEmpty(), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "the artifact is still stored",
            cfg.storage().exists(new Key.From(JAR)).join(), new IsEqual<>(true)
        );
    }

    @Test
    void anonymousEvictChallengedOnProxyWithAnonymousWrite(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.repo(
            "mproxy",
            AnonymousGrantWiringTest.open("maven-proxy", tmp).add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", "http://127.0.0.1:9").build()
                ).build()
            )
        );
        cfg.storage().save(new Key.From(JAR), new Content.From(new byte[]{1})).join();
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.DELETE, "/mproxy/" + JAR)
        );
        MatcherAssert.assertThat(
            "an anonymous eviction is challenged", res.status().code(), new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the cached copy is kept",
            cfg.storage().exists(new Key.From(JAR)).join(), new IsEqual<>(true)
        );
    }

    @Test
    void anonymousUploadAllowedWithAnonymousWrite(@TempDir final Path tmp) throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.repo(
            "mvn", AnonymousGrantWiringTest.open("maven", tmp)
        );
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.PUT, "/mvn/" + JAR),
            new Content.From("jar".getBytes(StandardCharsets.UTF_8))
        );
        MatcherAssert.assertThat(
            "anonymous_write still serves an upload", res.status().code(), new IsEqual<>(201)
        );
    }

    @Test
    void dockerPingChallengedOnPerPortRepoWithAnonymousRead(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.docker("docker", tmp);
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.GET, "/v2/")
        );
        MatcherAssert.assertThat(
            "the ping without credentials keeps asking for them",
            res.status().code(), new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "with a challenge",
            res.headers().find("WWW-Authenticate").isEmpty(), new IsEqual<>(false)
        );
    }

    @Test
    void dockerProxyPingChallengedOnPerPortRepoWithAnonymousRead(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.docker("docker-proxy", tmp);
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.GET, "/v2/")
        );
        MatcherAssert.assertThat(res.status().code(), new IsEqual<>(401));
    }

    @Test
    void dockerManifestServedOnPerPortRepoWithAnonymousRead(@TempDir final Path tmp)
        throws Exception {
        final RepoConfig cfg = AnonymousGrantWiringTest.docker("docker", tmp);
        new AstoDocker(cfg.name(), new SubStorage(RegistryRoot.V2, cfg.storage()))
            .repo("app").manifests().putUnchecked(
                ManifestReference.fromTag("1.0"),
                new Content.From(
                    ("{\"schemaVersion\":2,"
                        + "\"mediaType\":\"application/vnd.oci.image.index.v1+json\","
                        + "\"manifests\":[]}").getBytes(StandardCharsets.UTF_8)
                )
            ).join();
        final Response res = AnonymousGrantWiringTest.serve(
            cfg, PORT, new RequestLine(RqMethod.GET, "/v2/app/manifests/1.0"),
            Headers.from("Accept", "application/vnd.oci.image.index.v1+json")
        );
        MatcherAssert.assertThat(
            "a manifest read without credentials is served",
            res.status().code(), new IsEqual<>(200)
        );
    }

    /**
     * Docker repository on its own port with {@code anonymous_read}.
     * @param type Repository type
     * @param tmp Storage dir
     * @return Config
     */
    private static RepoConfig docker(final String type, final Path tmp) {
        YamlMappingBuilder yaml = Yaml.createYamlMappingBuilder()
            .add("type", type)
            .add("port", String.valueOf(PORT))
            .add("anonymous_read", "true")
            .add(
                "storage",
                Yaml.createYamlMappingBuilder().add("type", "fs")
                    .add("path", tmp.toString()).build()
            );
        if ("docker-proxy".equals(type)) {
            yaml = yaml.add(
                "remotes",
                Yaml.createYamlSequenceBuilder().add(
                    Yaml.createYamlMappingBuilder().add("url", "http://127.0.0.1:9").build()
                ).build()
            );
        }
        return AnonymousGrantWiringTest.repo("dock", yaml);
    }

    /**
     * Repository YAML with both anonymous flags on and fs storage.
     * @param type Repository type
     * @param dir Storage dir
     * @return Builder
     */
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

    private static Response serve(final RepoConfig cfg, final int port, final RequestLine line)
        throws Exception {
        return AnonymousGrantWiringTest.serve(cfg, port, line, Headers.EMPTY, Content.EMPTY);
    }

    private static Response serve(
        final RepoConfig cfg, final int port, final RequestLine line, final Content body
    ) throws Exception {
        return AnonymousGrantWiringTest.serve(cfg, port, line, Headers.EMPTY, body);
    }

    private static Response serve(
        final RepoConfig cfg, final int port, final RequestLine line, final Headers headers
    ) throws Exception {
        return AnonymousGrantWiringTest.serve(cfg, port, line, headers, Content.EMPTY);
    }

    /**
     * Serve one request without credentials through the repository's slice.
     * @param cfg Repository config
     * @param port Port
     * @param line Request line
     * @param headers Request headers
     * @param body Request body
     * @return Response
     * @throws Exception On failure
     */
    private static Response serve(
        final RepoConfig cfg, final int port, final RequestLine line,
        final Headers headers, final Content body
    ) throws Exception {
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
        ).slice(new Key.From(cfg.name()), port)
            .response(line, headers.copy(), body)
            .get(30, TimeUnit.SECONDS);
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

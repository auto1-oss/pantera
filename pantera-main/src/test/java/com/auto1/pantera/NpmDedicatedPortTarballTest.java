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
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A hosted npm repository without {@code url:} on its dedicated port links
 * its tarballs under the path the client asked by: the port serves the
 * repository below {@code /<repo>}, as it trims the first path segment.
 *
 * @since 2.2.21
 */
final class NpmDedicatedPortTarballTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-npm-port";

    /**
     * Package.
     */
    private static final String PKG = "@hello/simple-npm-project";

    @Test
    void tarballLinkKeepsTheRepositorySegment(@TempDir final Path tmp) throws Exception {
        MatcherAssert.assertThat(
            NpmDedicatedPortTarballTest.packument(tmp, Optional.empty()),
            new StringContains(
                "\"http://pantera:8081/my-npm-port/@hello/simple-npm-project/-/"
            )
        );
    }

    @Test
    void configuredUrlStillWins(@TempDir final Path tmp) throws Exception {
        MatcherAssert.assertThat(
            NpmDedicatedPortTarballTest.packument(
                tmp, Optional.of("http://npm.example.com/registry")
            ),
            new StringContains("\"http://npm.example.com/registry/@hello/simple-npm-project/-/")
        );
    }

    /**
     * The packument the dedicated port answers.
     *
     * @param tmp Storage root
     * @param url Configured url, if any
     * @return Body
     * @throws Exception On error
     */
    private static String packument(final Path tmp, final Optional<String> url)
        throws Exception {
        new FileStorage(tmp).save(
            new Key.From(NpmDedicatedPortTarballTest.REPO, NpmDedicatedPortTarballTest.PKG, "meta.json"),
            new Content.From(
                String.join(
                    "",
                    "{\"name\":\"@hello/simple-npm-project\",",
                    "\"dist-tags\":{\"latest\":\"1.0.1\"},",
                    "\"versions\":{\"1.0.1\":{\"name\":\"@hello/simple-npm-project\",",
                    "\"version\":\"1.0.1\",\"dist\":{\"tarball\":",
                    "\"/@hello/simple-npm-project/-/@hello/simple-npm-project-1.0.1.tgz\"}}}}"
                ).getBytes(StandardCharsets.UTF_8)
            )
        ).get(30, TimeUnit.SECONDS);
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final JwtTokens tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
            null, null, null
        );
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlMappingBuilder().add(
                "repo",
                url.map(
                    value -> Yaml.createYamlMappingBuilder().add("url", value)
                ).orElseGet(Yaml::createYamlMappingBuilder)
                    .add("type", "npm")
                    .add("port", "8081")
                    .add(
                        "storage",
                        Yaml.createYamlMappingBuilder()
                            .add("type", "fs").add("path", tmp.toString()).build()
                    ).build()
            ).build(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(NpmDedicatedPortTarballTest.REPO),
            new StoragesCache(),
            false
        );
        final Response rsp = VertxMain.dedicatedPort(
            new RepositorySlices(new TestSettings(), new Single(cfg), tokens)
                .slice(new Key.From(NpmDedicatedPortTarballTest.REPO), 8081)
        ).response(
            new RequestLine(RqMethod.GET, "/my-npm-port/@hello%2fsimple-npm-project"),
            Headers.from(new Authorization.Bearer(tokens.generate(new AuthUser("alice", "test"))))
                .add("Host", "pantera:8081"),
            Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        return new String(
            rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8
        );
    }

    /**
     * Repositories of one config.
     *
     * @since 2.2.21
     */
    private static final class Single implements Repositories {

        /**
         * The config.
         */
        private final RepoConfig cfg;

        Single(final RepoConfig cfg) {
            this.cfg = cfg;
        }

        @Override
        public Optional<RepoConfig> config(final String name) {
            return this.cfg.name().equals(name) ? Optional.of(this.cfg) : Optional.empty();
        }

        @Override
        public Collection<RepoConfig> configs() {
            return List.of(this.cfg);
        }
    }
}

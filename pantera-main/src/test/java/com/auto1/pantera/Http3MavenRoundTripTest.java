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
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.InternalHeaderScrubSlice;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.jetty.http3.EchoSlice;
import com.auto1.pantera.jetty.http3.Http3Server;
import com.auto1.pantera.jetty.http3.Http3TestClient;
import com.auto1.pantera.settings.MetricsContext;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.Optional;
import org.eclipse.jetty.http.HttpFields;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A hosted Maven repository behind the HTTP/3 listener, wired as {@code VertxMain} wires a
 * repository port: upload over HTTP/3, download over HTTP/3, the same bytes.
 *
 * @since 2.2.21
 */
@Timeout(value = 2L, unit = TimeUnit.MINUTES)
final class Http3MavenRoundTripTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-maven";

    /**
     * Artifact path.
     */
    private static final String JAR =
        "/" + Http3MavenRoundTripTest.REPO + "/org/example/tool/1.0/tool-1.0.jar";

    /**
     * Storage root.
     */
    @TempDir
    Path tmp;

    /**
     * Bearer token of a user.
     */
    private String jwt;

    /**
     * Server.
     */
    private Http3Server server;

    /**
     * Client.
     */
    private Http3TestClient client;

    @BeforeEach
    void init() throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final JwtTokens tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(), null, null, null
        );
        this.jwt = tokens.generate(new AuthUser("alice", "test"));
        final RepositorySlices slices = new RepositorySlices(
            new TestSettings(),
            new SingleRepo(
                RepoConfig.from(
                    Yaml.createYamlMappingBuilder().add(
                        "repo",
                        Yaml.createYamlMappingBuilder()
                            .add("type", "maven")
                            .add(
                                "storage",
                                Yaml.createYamlMappingBuilder()
                                    .add("type", "fs")
                                    .add("path", this.tmp.toString())
                                    .build()
                            )
                            .build()
                    ).build(),
                    new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
                    new Key.From(Http3MavenRoundTripTest.REPO),
                    new StoragesCache(),
                    false
                )
            ),
            tokens
        );
        final int port = Http3TestClient.freePort();
        final InternalHeaderScrubSlice repo = new InternalHeaderScrubSlice(
            slices.slice(new Key.From(Http3MavenRoundTripTest.REPO), port)
        );
        final MetricsContext mctx = new MetricsContext(Yaml.createYamlMappingBuilder().build());
        this.server = new Http3Server(
            (peer, span) -> VertxMain.http3Entry(mctx, repo, peer, span),
            port, Http3TestClient.serverTls(),
            RequestLimitsSettingsLoader.maxRequestBodyBytes(), Duration.ofMinutes(2L)
        );
        this.server.start();
        this.client = Http3TestClient.connect(port);
    }

    @AfterEach
    void stop() throws Exception {
        this.client.close();
        this.server.stop();
    }

    @Test
    void uploadedArtifactDownloadsByteForByte() throws Exception {
        final byte[] jar = EchoSlice.generate(6 * 1024 * 1024 + 3);
        final Http3TestClient.Reply put = this.client.send(
            this.client.request(
                "PUT", Http3MavenRoundTripTest.JAR,
                this.auth().put("Content-Length", String.valueOf(jar.length))
            ),
            jar
        );
        final Http3TestClient.Reply get = this.client.send(
            this.client.request("GET", Http3MavenRoundTripTest.JAR, this.auth()), null
        );
        MatcherAssert.assertThat("upload", put.status(), new IsEqual<>(201));
        MatcherAssert.assertThat("download", get.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "downloaded bytes", EchoSlice.sha256(get.body()), new IsEqual<>(EchoSlice.sha256(jar))
        );
        MatcherAssert.assertThat(
            "stored bytes",
            EchoSlice.sha256(
                Files.readAllBytes(
                    this.tmp.resolve(Http3MavenRoundTripTest.JAR.substring(1))
                )
            ),
            new IsEqual<>(EchoSlice.sha256(jar))
        );
    }

    @Test
    void headOfUploadedArtifactHasItsLengthAndNoBody() throws Exception {
        final byte[] jar = EchoSlice.generate(1024 * 1024);
        this.client.send(
            this.client.request("PUT", Http3MavenRoundTripTest.JAR, this.auth()), jar
        );
        final Http3TestClient.Reply head = this.client.send(
            this.client.request("HEAD", Http3MavenRoundTripTest.JAR, this.auth()), null
        );
        MatcherAssert.assertThat("status", head.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "length", head.header("Content-Length"), new IsEqual<>(String.valueOf(jar.length))
        );
        MatcherAssert.assertThat("no body", head.body().length, new IsEqual<>(0));
    }

    @Test
    void missingArtifactIsNotFound() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/" + Http3MavenRoundTripTest.REPO + "/org/none/1.0/none-1.0.jar",
                    this.auth()
                ),
                null
            ).status(),
            new IsEqual<>(404)
        );
    }

    /**
     * Header fields with the bearer token.
     * @return Fields
     */
    private HttpFields.Mutable auth() {
        return HttpFields.build().put("Authorization", "Bearer " + this.jwt);
    }

    /**
     * Repositories with one repository.
     */
    static final class SingleRepo implements Repositories {

        /**
         * The repository.
         */
        private final RepoConfig cfg;

        SingleRepo(final RepoConfig cfg) {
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

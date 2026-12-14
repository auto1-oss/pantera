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
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import com.auto1.pantera.jetty.http3.Http3Server;
import com.auto1.pantera.jetty.http3.Http3TestClient;
import com.auto1.pantera.settings.MetricsContext;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader;
import com.auto1.pantera.settings.repo.RepoConfig;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import org.eclipse.jetty.http.HttpFields;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A hosted npm repository behind the HTTP/3 listener, wired as {@code VertxMain} wires a
 * repository port: the package metadata it serves over HTTP/3 links its tarballs with
 * {@code https} and the request's {@code :authority}, never with forwarded headers the
 * client wrote.
 *
 * @since 2.2.21
 */
@Timeout(value = 2L, unit = TimeUnit.MINUTES)
final class Http3NpmRoundTripTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-npm";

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
     * Listener port.
     */
    private int port;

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
        // The deployment trusts forwarded headers on its HTTP/1.1 and HTTP/2 listener.
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(true, List.of(), "", "auto")
        );
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final JwtTokens tokens = new JwtTokens(
            (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(), null, null, null
        );
        this.jwt = tokens.generate(new AuthUser("alice", "test"));
        final Path meta = this.tmp.resolve(Http3NpmRoundTripTest.REPO).resolve("tool")
            .resolve("meta.json");
        Files.createDirectories(meta.getParent());
        Files.writeString(
            meta,
            String.join(
                "",
                "{\"name\":\"tool\",\"dist-tags\":{\"latest\":\"1.0.0\"},",
                "\"versions\":{\"1.0.0\":{\"name\":\"tool\",\"version\":\"1.0.0\",",
                "\"dist\":{\"tarball\":\"/tool/-/tool-1.0.0.tgz\"}}}}"
            )
        );
        final RepositorySlices slices = new RepositorySlices(
            new com.auto1.pantera.test.TestSettings(),
            new Http3MavenRoundTripTest.SingleRepo(
                RepoConfig.from(
                    Yaml.createYamlMappingBuilder().add(
                        "repo",
                        Yaml.createYamlMappingBuilder()
                            .add("type", "npm")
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
                    new Key.From(Http3NpmRoundTripTest.REPO),
                    new StoragesCache(),
                    false
                )
            ),
            tokens
        );
        this.port = Http3TestClient.freePort();
        final InternalHeaderScrubSlice repo = new InternalHeaderScrubSlice(
            slices.slice(new Key.From(Http3NpmRoundTripTest.REPO), this.port)
        );
        final MetricsContext mctx = new MetricsContext(Yaml.createYamlMappingBuilder().build());
        this.server = new Http3Server(
            (peer, span) -> VertxMain.http3Entry(mctx, repo, peer, span),
            this.port, Http3TestClient.serverTls(),
            RequestLimitsSettingsLoader.maxRequestBodyBytes(), Duration.ofMinutes(2L)
        );
        this.server.start();
        this.client = Http3TestClient.connect(this.port);
    }

    @AfterEach
    void stop() throws Exception {
        this.client.close();
        this.server.stop();
        ClientBaseUrlSettingsRegistry.uninstall();
    }

    @Test
    void tarballLinkIsHttpsOnTheAuthorityDespiteForwardedHeaders() throws Exception {
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request(
                "GET", "/" + Http3NpmRoundTripTest.REPO + "/tool",
                HttpFields.build()
                    .put("Authorization", "Bearer " + this.jwt)
                    .put("X-Forwarded-Proto", "http")
                    .put("X-Forwarded-Host", "evil.example.com")
                    .put("X-Forwarded-Prefix", "/evil")
            ),
            null
        );
        MatcherAssert.assertThat(
            reply.status() + " " + Json.createReader(
                new StringReader(new String(reply.body(), StandardCharsets.UTF_8))
            ).readObject().getJsonObject("versions").getJsonObject("1.0.0")
                .getJsonObject("dist").getString("tarball"),
            new IsEqual<>(
                // npm roots a dedicated port's links at the origin, as on HTTP/1.1.
                String.format("200 https://127.0.0.1:%d/tool/-/tool-1.0.0.tgz", this.port)
            )
        );
    }
}

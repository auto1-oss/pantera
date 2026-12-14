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
import com.auto1.pantera.asto.Concatenation;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cache.StoragesCache;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.jetty.http3.Http3Server;
import com.auto1.pantera.jetty.http3.Http3Streams;
import com.auto1.pantera.settings.MetricsContext;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.policy.RequestLimitsSettingsLoader;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.test.TestSettings;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A repository on its own port refuses some requests before any credential is checked:
 * a path its route does not match, and a path its filters exclude. A request with an
 * {@code Authorization} header reaches those refusals unchecked, so the body it declares
 * must not size any buffer. Each request declares 1 GiB and sends no DATA; the HTTP/3
 * listener reads its head on the test thread, whose allocations are measured.
 *
 * @since 2.2.21
 */
final class RefusedBodyMemoryTest {

    /**
     * Repository name.
     */
    private static final String REPO = "my-npm";

    /**
     * Declared body: streamed, far above the buffering threshold, within the limit.
     */
    private static final long DECLARED = 1L << 30;

    /**
     * Credentials no one checked yet.
     */
    private static final String UNCHECKED = "Basic Ym9ndXM6Ym9ndXM=";

    @TempDir
    Path tmp;

    @Test
    void pathOutsideTheRouteReservesNothingForTheDeclaredBody() throws Exception {
        final Http3Server server = this.server("");
        MatcherAssert.assertThat(
            RefusedBodyMemoryTest.allocated(server, "/"),
            Matchers.lessThan(Concatenation.MAX_PREALLOCATION / 4L)
        );
    }

    @Test
    void filteredPathReservesNothingForTheDeclaredBody() throws Exception {
        final Http3Server server = this.server(
            String.join(
                "\n",
                "  filters:",
                "    include:",
                "      glob:",
                "        - filter: '**/*.never'",
                "    exclude:",
                ""
            )
        );
        MatcherAssert.assertThat(
            RefusedBodyMemoryTest.allocated(server, "/" + RefusedBodyMemoryTest.REPO + "/tool"),
            Matchers.lessThan(Concatenation.MAX_PREALLOCATION / 4L)
        );
    }

    /**
     * Bytes the thread that reads a request head allocates for it. The same head is read
     * once before, so that what is measured is the request, not class loading.
     * @param server Server
     * @param path Request path
     * @return Allocated bytes
     */
    private static long allocated(final Http3Server server, final String path) {
        final com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long thread = Thread.currentThread().threadId();
        Http3Streams.head(server, RefusedBodyMemoryTest.put(path));
        final long before = threads.getThreadAllocatedBytes(thread);
        Http3Streams.head(server, RefusedBodyMemoryTest.put(path));
        return threads.getThreadAllocatedBytes(thread) - before;
    }

    /**
     * A PUT that declares {@link #DECLARED} bytes, with credentials no one checked yet.
     * @param path Path
     * @return Request head
     */
    private static MetaData.Request put(final String path) {
        return new MetaData.Request(
            "PUT", HttpURI.from("https://127.0.0.1:9443" + path), HttpVersion.HTTP_3,
            HttpFields.build()
                .put(HttpHeader.CONTENT_LENGTH, Long.toString(RefusedBodyMemoryTest.DECLARED))
                .put(HttpHeader.AUTHORIZATION, RefusedBodyMemoryTest.UNCHECKED)
        );
    }

    /**
     * The HTTP/3 listener of a hosted npm repository on its own port, wired as
     * {@code VertxMain} wires it.
     * @param extra More repository settings, as YAML lines
     * @return Server, not started
     * @throws Exception On error
     */
    private Http3Server server(final String extra) throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final RepoConfig cfg = RepoConfig.from(
            Yaml.createYamlInput(
                String.join(
                    "\n",
                    "repo:",
                    "  type: npm",
                    "  port: 9443",
                    "  http3: true",
                    "  storage:",
                    "    type: fs",
                    "    path: " + this.tmp,
                    extra
                )
            ).readYamlMapping(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(RefusedBodyMemoryTest.REPO),
            new StoragesCache(),
            false
        );
        final Slice repo = VertxMain.dedicatedPort(
            new RepositorySlices(
                new TestSettings(), new Http3MavenRoundTripTest.SingleRepo(cfg),
                new JwtTokens(
                    (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
                    null, null, null
                )
            ).slice(new Key.From(RefusedBodyMemoryTest.REPO), 9443)
        );
        final MetricsContext mctx = new MetricsContext(Yaml.createYamlMappingBuilder().build());
        return new Http3Server(
            (peer, span) -> VertxMain.http3Entry(mctx, repo, peer, span), 0, null,
            RequestLimitsSettingsLoader.maxRequestBodyBytes(), Duration.ZERO
        );
    }
}

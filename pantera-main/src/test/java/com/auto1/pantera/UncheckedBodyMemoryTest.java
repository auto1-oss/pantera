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
import com.auto1.pantera.http.misc.ConfigDefaults;
import com.auto1.pantera.jetty.http3.Http3Server;
import com.auto1.pantera.jetty.http3.Http3Streams;
import com.auto1.pantera.settings.MetricsContext;
import com.auto1.pantera.settings.StorageByAlias;
import com.auto1.pantera.settings.repo.RepoConfig;
import com.auto1.pantera.settings.repo.Repositories;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.vertx.VertxSliceServer;
import java.lang.management.ManagementFactory;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A repository on its own port answers or reads some requests before any credential is
 * checked: a path its route does not match, a path its filters exclude, the reserved
 * keys of an npm repository, the {@code npm audit} requests of an npm repository, proxy
 * and group, and the tag list of a docker proxy, which cooldown reads first. A request
 * with an {@code Authorization} header reaches them unchecked; the audit of a proxy and
 * of a group checks credentials, and is reached unchecked without credentials where
 * {@code anonymous_read} is on. So the body a request declares must not size any
 * buffer. Each request declares 1 GiB (the audit of a proxy or a group 1 MiB, within
 * its body cap) and sends no DATA; the HTTP/3 listener reads its head on the test
 * thread, whose allocations are measured.
 * The listener's request-size limit is pinned above the declared body, and each request
 * must reach the read of its body before anything is answered: a request answered first
 * (a 413, a 401) reads nothing, so its measure would prove nothing.
 *
 * @since 2.2.21
 */
final class UncheckedBodyMemoryTest {

    /**
     * Port of the repository under test.
     */
    private static final int PORT = 9443;

    /**
     * Declared body: streamed, far above the buffering threshold, within the limit.
     */
    private static final long DECLARED = 1L << 30;

    /**
     * Declared body of the audit of a proxy or a group: streamed (not below the
     * default buffering threshold; a test assumes the threshold in force is not
     * above it), within any audit body cap and any request-size limit, and still at
     * least 1 MiB, so that a buffer sized from it takes 1 MiB.
     */
    private static final long AUDIT_DECLARED = 1L << 20;

    /**
     * Request-size limit of the listener: the default, whatever the environment sets.
     */
    private static final long LIMIT = 10L << 30;

    /**
     * Credentials no one checked yet.
     */
    private static final String UNCHECKED = "Basic Ym9ndXM6Ym9ndXM=";

    /**
     * No credentials: no {@code Authorization} header.
     */
    private static final String NONE = "";

    /**
     * Path of an {@code npm audit} request below a repository.
     */
    private static final String AUDIT = "/-/npm/v1/security/advisories/bulk";

    /**
     * Most an unread body may cost the thread that reads its head: a buffer sized from
     * the declared length takes at least 1 MiB (the cap of the size hint); reading the
     * head takes a few KiB.
     */
    private static final long BOUND = Concatenation.MAX_PREALLOCATION / 4L;

    @TempDir
    Path tmp;

    @Test
    void pathOutsideTheRouteReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(this.server("my-npm", ""), "PUT", "/"),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void filteredPathReservesNothingForTheDeclaredBody() throws Exception {
        final Http3Server server = this.server(
            "my-npm",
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
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(server, "PUT", "/my-npm/tool"),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void reservedNpmKeyReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(
                this.server("my-npm", ""), "PUT", "/my-npm/.registry-keys.json"
            ),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void npmAuditReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(
                this.server("my-npm", ""), "POST", "/my-npm" + UncheckedBodyMemoryTest.AUDIT
            ),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void npmProxyAuditReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(
                this.server("my-npm-proxy", ""), "POST",
                "/my-npm-proxy" + UncheckedBodyMemoryTest.AUDIT,
                UncheckedBodyMemoryTest.NONE, UncheckedBodyMemoryTest.AUDIT_DECLARED
            ),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void npmGroupAuditReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(
                this.server("my-npm-group", ""), "POST",
                "/my-npm-group" + UncheckedBodyMemoryTest.AUDIT,
                UncheckedBodyMemoryTest.NONE, UncheckedBodyMemoryTest.AUDIT_DECLARED
            ),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    @Test
    void dockerProxyTagListReservesNothingForTheDeclaredBody() throws Exception {
        MatcherAssert.assertThat(
            "no buffer is sized by the declared body",
            UncheckedBodyMemoryTest.allocated(
                this.server("my-docker-proxy", ""), "GET", "/v2/library/alpine/tags/list"
            ),
            Matchers.lessThan(UncheckedBodyMemoryTest.BOUND)
        );
    }

    /**
     * Bytes the thread that reads the head of a request that declares {@link #DECLARED}
     * bytes, with credentials no one checked yet, allocates for it.
     * @param server Server
     * @param method Request method
     * @param path Request path
     * @return Allocated bytes
     */
    private static long allocated(
        final Http3Server server, final String method, final String path
    ) {
        return UncheckedBodyMemoryTest.allocated(
            server, method, path, UncheckedBodyMemoryTest.UNCHECKED,
            UncheckedBodyMemoryTest.DECLARED
        );
    }

    /**
     * Bytes the thread that reads a request head allocates for it. The same head is read
     * once before, so that what is measured is the request, not class loading. The
     * request must have reached the read of its body, with nothing answered before it.
     * @param server Server
     * @param method Request method
     * @param path Request path
     * @param credentials Value of the {@code Authorization} header, {@link #NONE} for none
     * @param declared Declared body size
     * @return Allocated bytes
     */
    private static long allocated(
        final Http3Server server, final String method, final String path,
        final String credentials, final long declared
    ) {
        final com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        Assumptions.assumeTrue(
            threads.isThreadAllocatedMemorySupported()
                && threads.isThreadAllocatedMemoryEnabled(),
            "the JVM measures what a thread allocates"
        );
        Assumptions.assumeTrue(
            ConfigDefaults.getLong(
                "PANTERA_BODY_BUFFER_THRESHOLD", VertxSliceServer.DEFAULT_BODY_BUFFER_THRESHOLD
            ) <= declared,
            "the declared body is not below PANTERA_BODY_BUFFER_THRESHOLD, so the listener"
                + " streams it to the repository instead of buffering it first"
        );
        final long thread = Thread.currentThread().threadId();
        Http3Streams.head(
            server, UncheckedBodyMemoryTest.request(method, path, credentials, declared)
        );
        final long before = threads.getThreadAllocatedBytes(thread);
        final List<String> calls = Http3Streams.head(
            server, UncheckedBodyMemoryTest.request(method, path, credentials, declared)
        );
        final long allocated = threads.getThreadAllocatedBytes(thread) - before;
        MatcherAssert.assertThat(
            String.format(
                "%s %s reached the read of its body before any answer; stream calls: %s",
                method, path, calls
            ),
            UncheckedBodyMemoryTest.readBeforeAnswer(calls),
            new IsEqual<>(true)
        );
        return allocated;
    }

    /**
     * Whether the body was read before any answer was sent.
     * @param calls Methods called on the stream, in order
     * @return True when {@code read} comes before any {@code respond}
     */
    private static boolean readBeforeAnswer(final List<String> calls) {
        final int read = calls.indexOf("read");
        return read >= 0 && !calls.subList(0, read).contains("respond");
    }

    /**
     * A request with a body.
     * @param method Method
     * @param path Path
     * @param credentials Value of the {@code Authorization} header, {@link #NONE} for none
     * @param declared Declared body size
     * @return Request head
     */
    private static MetaData.Request request(
        final String method, final String path, final String credentials, final long declared
    ) {
        final HttpFields.Mutable fields = HttpFields.build()
            .put(HttpHeader.CONTENT_LENGTH, Long.toString(declared))
            .put(HttpHeader.CONTENT_TYPE, "application/json");
        if (!credentials.isEmpty()) {
            fields.put(HttpHeader.AUTHORIZATION, credentials);
        }
        return new MetaData.Request(
            method,
            HttpURI.from("https://127.0.0.1:" + UncheckedBodyMemoryTest.PORT + path),
            HttpVersion.HTTP_3,
            fields
        );
    }

    /**
     * The HTTP/3 listener of a repository on its own port, wired as {@code VertxMain}
     * wires it. The repositories known are an npm repository on the port, a member npm
     * repository, and an npm proxy, a docker proxy and an npm group on the port; the
     * npm proxy and group allow anonymous reads.
     * @param name Repository served
     * @param extra More settings of {@code my-npm}, as YAML lines
     * @return Server, not started
     * @throws Exception On error
     */
    private Http3Server server(final String name, final String extra) throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair keys = gen.generateKeyPair();
        final Map<String, RepoConfig> repos = new LinkedHashMap<>();
        repos.put("my-npm", this.repo("my-npm", "npm", true, extra));
        repos.put("npm-member", this.repo("npm-member", "npm", false, ""));
        repos.put(
            "my-npm-proxy",
            this.repo(
                "my-npm-proxy", "npm-proxy", true,
                String.join(
                    "\n", "  anonymous_read: true", "  remotes:",
                    "    - url: http://127.0.0.1:9", ""
                )
            )
        );
        repos.put(
            "my-docker-proxy",
            this.repo(
                "my-docker-proxy", "docker-proxy", true,
                String.join("\n", "  remotes:", "    - url: http://127.0.0.1:9", "")
            )
        );
        repos.put(
            "my-npm-group",
            this.repo(
                "my-npm-group", "npm-group", true,
                String.join(
                    "\n", "  anonymous_read: true", "  members:", "    - npm-member", ""
                )
            )
        );
        final Slice repo = VertxMain.dedicatedPort(
            new RepositorySlices(
                new TestSettings(), new Repos(repos),
                new JwtTokens(
                    (RSAPrivateKey) keys.getPrivate(), (RSAPublicKey) keys.getPublic(),
                    null, null, null
                )
            ).slice(new Key.From(name), UncheckedBodyMemoryTest.PORT)
        );
        final MetricsContext mctx = new MetricsContext(Yaml.createYamlMappingBuilder().build());
        return new Http3Server(
            (peer, span) -> VertxMain.http3Entry(mctx, repo, peer, span), 0, null,
            () -> UncheckedBodyMemoryTest.LIMIT, Duration.ZERO
        );
    }

    /**
     * Config of a repository.
     * @param name Name
     * @param type Type
     * @param port Whether it is served on {@link #PORT} over HTTP/3
     * @param extra More settings, as YAML lines
     * @return Config
     * @throws Exception On error
     */
    private RepoConfig repo(
        final String name, final String type, final boolean port, final String extra
    ) throws Exception {
        final StringBuilder yaml = new StringBuilder()
            .append("repo:\n")
            .append("  type: ").append(type).append('\n');
        if (port) {
            yaml.append("  port: ").append(UncheckedBodyMemoryTest.PORT).append('\n')
                .append("  http3: true\n");
        }
        yaml.append("  storage:\n")
            .append("    type: fs\n")
            .append("    path: ").append(this.tmp).append('\n')
            .append(extra);
        return RepoConfig.from(
            Yaml.createYamlInput(yaml.toString()).readYamlMapping(),
            new StorageByAlias(Yaml.createYamlMappingBuilder().build()),
            new Key.From(name),
            new StoragesCache(),
            false
        );
    }

    /**
     * Repositories by name.
     *
     * @since 2.2.21
     */
    private static final class Repos implements Repositories {

        /**
         * Configs by name.
         */
        private final Map<String, RepoConfig> all;

        /**
         * Ctor.
         * @param all Configs by name
         */
        Repos(final Map<String, RepoConfig> all) {
            this.all = all;
        }

        @Override
        public Optional<RepoConfig> config(final String name) {
            return Optional.ofNullable(this.all.get(name));
        }

        @Override
        public Collection<RepoConfig> configs() {
            return this.all.values();
        }
    }
}

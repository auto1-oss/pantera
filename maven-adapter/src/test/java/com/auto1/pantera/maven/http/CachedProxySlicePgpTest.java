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
package com.auto1.pantera.maven.http;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.cache.ProxyCacheConfig;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.security.pgp.InMemoryScopedKeyring;
import com.auto1.pantera.security.pgp.KeyringStore;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.ScopedKeyrings;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.bouncycastle.openpgp.PGPPublicKey;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.Every;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * A Maven proxy with {@code verifyPgp} checks the signature of a fetched
 * primary against the trusted keys of scope {@code maven} once the primary is
 * cached, and removes the primary from the cache unless the signature
 * verifies.
 *
 * @since 2.3.0
 */
final class CachedProxySlicePgpTest {

    /**
     * Requested primary artifact.
     */
    private static final String PATH = "/com/example/signed/1.0/signed-1.0.jar";

    /**
     * The primary as the upstream has it.
     */
    private static final byte[] JAR = "signed jar".getBytes(StandardCharsets.UTF_8);

    /**
     * Cache key of the primary.
     */
    private static final Key KEY = new Key.From(CachedProxySlicePgpTest.PATH.substring(1));

    @AfterEach
    void uninstall() {
        ScopedKeyrings.uninstall();
    }

    @Test
    void keepsAPrimaryASigningSubkeyOfATrustedMavenKeySigned() throws Exception {
        final TestPgpKeys signer = TestPgpKeys.withSigningSubkey("signer@example.com");
        final ScopedKeyring keyring = new InMemoryScopedKeyring();
        keyring.add(ScopedKeyring.MAVEN, signer.armored(), null, "admin");
        final Watched watched = new Watched(keyring, null);
        ScopedKeyrings.install(watched.keyring());
        final InMemoryStorage storage = new InMemoryStorage();
        try (LogCapture log = LogCapture.of("com.auto1.pantera.maven.http")) {
            CachedProxySlicePgpTest.fetch(storage, signer.sign(CachedProxySlicePgpTest.JAR));
            MatcherAssert.assertThat(
                "the check verifies the signature",
                log.await("pgp_verification", 10L).get("event.outcome"),
                new IsEqual<>("success")
            );
            MatcherAssert.assertThat(
                "no verification failed",
                log.action("pgp_verification_failed").isEmpty(),
                new IsEqual<>(true)
            );
        }
        MatcherAssert.assertThat(
            "the subkey's signature was looked up by the subkey's id",
            watched.asked(),
            new IsEqual<>(signer.signingKeyId())
        );
        MatcherAssert.assertThat(
            "the verified primary stays cached",
            storage.exists(CachedProxySlicePgpTest.KEY).join(),
            new IsEqual<>(true)
        );
        watched.readMavenOnly();
    }

    @Test
    void removesThePrimaryOfASignerTheMavenScopeDoesNotTrust() throws Exception {
        final TestPgpKeys signer = TestPgpKeys.generate("stranger@example.com");
        final ScopedKeyring keyring = new InMemoryScopedKeyring();
        keyring.add(
            "terraform:registry.example.com/example", signer.armored(), null, "admin"
        );
        final Watched watched = new Watched(keyring, null);
        ScopedKeyrings.install(watched.keyring());
        final InMemoryStorage storage = new InMemoryStorage();
        CachedProxySlicePgpTest.fetch(storage, signer.sign(CachedProxySlicePgpTest.JAR));
        watched.lookup().get(10, TimeUnit.SECONDS);
        CachedProxySlicePgpTest.awaitRemoved(storage);
        watched.readMavenOnly();
    }

    @Test
    void removesThePrimaryWhenTheKeyringCannotBeRead() throws Exception {
        final TestPgpKeys signer = TestPgpKeys.generate("signer@example.com");
        final Watched watched = new Watched(
            null, () -> new IllegalStateException("The keyring cannot be read")
        );
        ScopedKeyrings.install(watched.keyring());
        final InMemoryStorage storage = new InMemoryStorage();
        try (LogCapture log = LogCapture.of("com.auto1.pantera.maven.http")) {
            CachedProxySlicePgpTest.fetch(storage, signer.sign(CachedProxySlicePgpTest.JAR));
            watched.lookup().get(10, TimeUnit.SECONDS);
            CachedProxySlicePgpTest.awaitRemoved(storage);
            MatcherAssert.assertThat(
                "the reason is logged",
                log.action("pgp_verification_failed").stream()
                    .map(rec -> String.valueOf(rec.get("event.reason"))).toList(),
                new IsEqual<>(List.of("keyring_unavailable"))
            );
        }
        watched.readMavenOnly();
    }

    @Test
    void removesThePrimaryWhenTheCheckFailsUnexpectedly() throws Exception {
        final TestPgpKeys signer = TestPgpKeys.generate("signer@example.com");
        final ScopedKeyring keyring = new InMemoryScopedKeyring();
        keyring.add(ScopedKeyring.MAVEN, signer.armored(), null, "admin");
        // An unchecked failure of the check that is not the keyring's
        // IllegalStateException, like a parser error on a malformed .asc.
        final Watched watched = new Watched(
            keyring, () -> new IllegalArgumentException("The signature cannot be checked")
        );
        ScopedKeyrings.install(watched.keyring());
        final InMemoryStorage storage = new InMemoryStorage();
        try (LogCapture log = LogCapture.of("com.auto1.pantera.maven.http")) {
            CachedProxySlicePgpTest.fetch(storage, signer.sign(CachedProxySlicePgpTest.JAR));
            watched.lookup().get(10, TimeUnit.SECONDS);
            CachedProxySlicePgpTest.awaitRemoved(storage);
            MatcherAssert.assertThat(
                "the reason is logged",
                log.action("pgp_verification_failed").stream()
                    .map(rec -> String.valueOf(rec.get("event.reason"))).toList(),
                new IsEqual<>(List.of("verification_error"))
            );
        }
        watched.readMavenOnly();
    }

    /**
     * Fetch the primary through a Maven proxy with {@code verifyPgp}, read the
     * whole answer and wait until the primary is cached.
     * @param storage Cache storage
     * @param asc Signature the upstream serves
     * @throws Exception On failure
     */
    private static void fetch(final InMemoryStorage storage, final byte[] asc) throws Exception {
        final String sha = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-1").digest(CachedProxySlicePgpTest.JAR)
        );
        final Response response = new CachedProxySlice(
            (line, headers, body) -> {
                final String path = line.uri().getPath();
                final Response res;
                if (path.equals(CachedProxySlicePgpTest.PATH)) {
                    res = ResponseBuilder.ok().body(CachedProxySlicePgpTest.JAR).build();
                } else if (path.equals(CachedProxySlicePgpTest.PATH + ".sha1")) {
                    res = ResponseBuilder.ok()
                        .body(sha.getBytes(StandardCharsets.US_ASCII)).build();
                } else if (path.equals(CachedProxySlicePgpTest.PATH + ".asc")) {
                    res = ResponseBuilder.ok().body(asc).build();
                } else {
                    res = ResponseBuilder.notFound().build();
                }
                return CompletableFuture.completedFuture(res);
            },
            (cacheKey, supplier, control) -> supplier.get(),
            Optional.of(new LinkedList<>()),
            "maven_proxy",
            "https://repo.maven.apache.org/maven2",
            "maven-proxy",
            NoopCooldownService.INSTANCE,
            new NoDates(),
            Optional.of(storage),
            ProxyCacheConfig.defaults(),
            null,
            null,
            true
        ).response(
            new RequestLine(RqMethod.GET, CachedProxySlicePgpTest.PATH),
            Headers.EMPTY, Content.EMPTY
        ).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("200", response.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the client gets the primary",
            response.body().asBytesFuture().get(10, TimeUnit.SECONDS),
            new IsEqual<>(CachedProxySlicePgpTest.JAR)
        );
    }

    /**
     * Wait until the primary is no longer cached.
     * @param storage Cache storage
     * @throws InterruptedException When interrupted
     */
    private static void awaitRemoved(final InMemoryStorage storage)
        throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10L);
        while (storage.exists(CachedProxySlicePgpTest.KEY).join()
            && System.nanoTime() < deadline) {
            Thread.sleep(20L);
        }
        MatcherAssert.assertThat(
            "the primary is removed from the cache",
            storage.exists(CachedProxySlicePgpTest.KEY).join(),
            new IsEqual<>(false)
        );
    }

    /**
     * A keyring whose view of a scope tells when it is read and which scope
     * was asked for, or whose lookups fail, as the database keyring when the
     * database is down.
     */
    private static final class Watched {

        /**
         * Keyring the lookups go to, or null for a keyring that cannot be read.
         */
        private final ScopedKeyring origin;

        /**
         * What a lookup throws, or null for lookups that answer.
         */
        private final Supplier<RuntimeException> failure;

        /**
         * Completed with the key id of the first lookup.
         */
        private final CompletableFuture<Long> looked;

        /**
         * Scopes whose trusted keys were asked for.
         */
        private final List<String> scopes;

        Watched(final ScopedKeyring origin, final Supplier<RuntimeException> failure) {
            this.origin = origin;
            this.failure = failure;
            this.looked = new CompletableFuture<>();
            this.scopes = new CopyOnWriteArrayList<>();
        }

        CompletableFuture<Long> lookup() {
            return this.looked;
        }

        long asked() {
            return this.looked.join();
        }

        /**
         * Check, on the test thread, that the slice read the scope maven and
         * no other.
         */
        void readMavenOnly() {
            MatcherAssert.assertThat(
                "the slice read the keyring",
                this.scopes.isEmpty(),
                new IsEqual<>(false)
            );
            MatcherAssert.assertThat(
                "Maven reads the scope maven",
                this.scopes,
                new Every<>(new IsEqual<>(ScopedKeyring.MAVEN))
            );
        }

        ScopedKeyring keyring() {
            return (ScopedKeyring) Proxy.newProxyInstance(
                ScopedKeyring.class.getClassLoader(), new Class<?>[] {ScopedKeyring.class},
                (proxy, method, args) -> {
                    final Object res;
                    if ("trusted".equals(method.getName())) {
                        this.scopes.add((String) args[0]);
                        res = this.store((String) args[0]);
                    } else if (this.origin == null) {
                        throw new IllegalStateException("The keyring cannot be read");
                    } else {
                        try {
                            res = method.invoke(this.origin, args);
                        } catch (final InvocationTargetException err) {
                            throw err.getCause();
                        }
                    }
                    return res;
                }
            );
        }

        private KeyringStore store(final String scope) {
            return new KeyringStore() {
                @Override
                public Optional<PGPPublicKey> findByKeyId(final long keyId) {
                    Watched.this.looked.complete(keyId);
                    if (Watched.this.failure != null) {
                        throw Watched.this.failure.get();
                    }
                    return Watched.this.origin.trusted(scope).findByKeyId(keyId);
                }

                @Override
                public OptionalLong validSeconds(final long keyId) {
                    return Watched.this.origin.trusted(scope).validSeconds(keyId);
                }
            };
        }
    }

    /**
     * Inspector without release dates.
     */
    private static final class NoDates implements CooldownInspector {

        @Override
        public CompletableFuture<Optional<Instant>> releaseDate(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(Optional.empty());
        }

        @Override
        public CompletableFuture<List<CooldownDependency>> dependencies(
            final String artifact, final String version
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}

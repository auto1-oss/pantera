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
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.cache.FromStorageCache;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.api.CooldownDependency;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A primary artifact carries its checksums in {@code X-Checksum-SHA1} and
 * {@code X-Checksum-MD5}, as Maven Central sends them.
 *
 * <p>Maven reads those headers and checks the file against them; without
 * them it asks for {@code <file>.sha1} in a second request, so a build
 * through the proxy made two requests per file where the same build against
 * Central made one. A cache hit carries the SHA-1 stored with the artifact:
 * the same value the proxy answers a {@code .sha1} request with. A miss
 * carries the checksums the upstream sent with the file.</p>
 *
 * @since 2.2.21
 */
final class CachedProxySliceChecksumHeaderTest {

    /**
     * Primary artifact.
     */
    private static final String PATH = "/org/example/lib/1.0/lib-1.0.pom";

    /**
     * Artifact bytes.
     */
    private static final byte[] DATA = "<project/>".getBytes(StandardCharsets.UTF_8);

    /**
     * SHA-1 of the artifact.
     */
    private static final String SHA1 = CachedProxySliceChecksumHeaderTest.hex("SHA-1");

    /**
     * MD5 of the artifact.
     */
    private static final String MD5 = CachedProxySliceChecksumHeaderTest.hex("MD5");

    @Test
    void cacheHitCarriesTheSha1StoredWithTheArtifact(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        CachedProxySliceChecksumHeaderTest.store(
            storage,
            CachedProxySliceChecksumHeaderTest.SHA1.toUpperCase(java.util.Locale.ROOT)
                + "  lib-1.0.pom\n"
        );
        final Response response = CachedProxySliceChecksumHeaderTest.hit(storage);
        MatcherAssert.assertThat(
            "the stored SHA-1 is sent, as the hex digest alone",
            response.headers().values("X-Checksum-SHA1"),
            new IsEqual<>(List.of(CachedProxySliceChecksumHeaderTest.SHA1))
        );
        MatcherAssert.assertThat(
            "the body is the cached artifact",
            response.body().asBytesFuture().get(30, TimeUnit.SECONDS),
            new IsEqual<>(CachedProxySliceChecksumHeaderTest.DATA)
        );
    }

    @Test
    void cacheHitWithoutAStoredSha1CarriesNoChecksum(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        CachedProxySliceChecksumHeaderTest.store(storage, null);
        final Response response = CachedProxySliceChecksumHeaderTest.hit(storage);
        MatcherAssert.assertThat(
            "the artifact is served", response.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "no checksum is claimed",
            response.headers().values("X-Checksum-SHA1"), new IsEqual<>(List.of())
        );
    }

    @Test
    void cacheHitIgnoresAStoredSha1ThatIsNotADigest(@TempDir final Path dir) throws Exception {
        final Storage storage = new FileStorage(dir);
        CachedProxySliceChecksumHeaderTest.store(storage, "<html>Not Found</html>");
        final Response response = CachedProxySliceChecksumHeaderTest.hit(storage);
        MatcherAssert.assertThat(
            "the artifact is served", response.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "a file that is no SHA-1 digest is not sent as one",
            response.headers().values("X-Checksum-SHA1"), new IsEqual<>(List.of())
        );
    }

    @Test
    void cacheHitIsServedWhenTheSha1CannotBeRead(@TempDir final Path dir) throws Exception {
        final Storage files = new FileStorage(dir);
        CachedProxySliceChecksumHeaderTest.store(files, CachedProxySliceChecksumHeaderTest.SHA1);
        final Storage storage = new Storage.Wrap(files) {
            @Override
            public CompletableFuture<Content> value(final Key key) {
                final CompletableFuture<Content> value;
                if (key.string().endsWith(".sha1")) {
                    value = CompletableFuture.failedFuture(
                        new IllegalStateException("storage read failed")
                    );
                } else {
                    value = super.value(key);
                }
                return value;
            }
        };
        final Response response = CachedProxySliceChecksumHeaderTest.hit(storage);
        MatcherAssert.assertThat(
            "the artifact is served", response.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "the body is the cached artifact",
            response.body().asBytesFuture().get(30, TimeUnit.SECONDS),
            new IsEqual<>(CachedProxySliceChecksumHeaderTest.DATA)
        );
        MatcherAssert.assertThat(
            "no checksum is claimed",
            response.headers().values("X-Checksum-SHA1"), new IsEqual<>(List.of())
        );
    }

    @Test
    void cacheMissCarriesTheChecksumsTheUpstreamSent(@TempDir final Path dir) throws Exception {
        final Response response = CachedProxySliceChecksumHeaderTest.miss(
            dir,
            Headers.from(
                "x-checksum-sha1", CachedProxySliceChecksumHeaderTest.SHA1
            ).copy().add("x-checksum-md5", CachedProxySliceChecksumHeaderTest.MD5)
        );
        MatcherAssert.assertThat(
            "the upstream SHA-1 is sent",
            response.headers().values("X-Checksum-SHA1"),
            new IsEqual<>(List.of(CachedProxySliceChecksumHeaderTest.SHA1))
        );
        MatcherAssert.assertThat(
            "the upstream MD5 is sent",
            response.headers().values("X-Checksum-MD5"),
            new IsEqual<>(List.of(CachedProxySliceChecksumHeaderTest.MD5))
        );
        MatcherAssert.assertThat(
            "the body is the upstream artifact",
            response.body().asBytesFuture().get(30, TimeUnit.SECONDS),
            new IsEqual<>(CachedProxySliceChecksumHeaderTest.DATA)
        );
    }

    @Test
    void cacheMissDropsAnUpstreamChecksumThatIsNotADigest(@TempDir final Path dir)
        throws Exception {
        final Response response = CachedProxySliceChecksumHeaderTest.miss(
            dir, Headers.from("X-Checksum-SHA1", "pending").copy().add("X-Checksum-MD5", "")
        );
        MatcherAssert.assertThat(
            "the artifact is served", response.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "a value that is no SHA-1 digest is not passed on",
            response.headers().values("X-Checksum-SHA1"), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "a value that is no MD5 digest is not passed on",
            response.headers().values("X-Checksum-MD5"), new IsEqual<>(List.of())
        );
    }

    /**
     * Store the artifact and, when given, its {@code .sha1} file.
     * @param storage Storage
     * @param sha1 Content of the {@code .sha1} file, or null for none
     * @throws Exception On a storage failure
     */
    private static void store(final Storage storage, final String sha1) throws Exception {
        final Key key = new Key.From(CachedProxySliceChecksumHeaderTest.PATH.substring(1));
        storage.save(key, new Content.From(CachedProxySliceChecksumHeaderTest.DATA))
            .get(30, TimeUnit.SECONDS);
        if (sha1 != null) {
            storage.save(
                new Key.From(key.string() + ".sha1"),
                new Content.From(sha1.getBytes(StandardCharsets.UTF_8))
            ).get(30, TimeUnit.SECONDS);
        }
    }

    /**
     * Ask for the cached artifact; the upstream must not be asked.
     * @param storage Storage holding it
     * @return Response
     * @throws Exception On a failure
     */
    private static Response hit(final Storage storage) throws Exception {
        return CachedProxySliceChecksumHeaderTest.slice(
            (line, headers, body) -> CompletableFuture.failedFuture(
                new AssertionError("upstream must not be asked on a cache hit")
            ),
            storage
        ).response(
            new RequestLine(RqMethod.GET, CachedProxySliceChecksumHeaderTest.PATH),
            Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
    }

    /**
     * Ask for an artifact that is not cached.
     * @param dir Storage directory
     * @param sent Headers the upstream sends with the artifact
     * @return Response
     * @throws Exception On a failure
     */
    private static Response miss(final Path dir, final Headers sent) throws Exception {
        final Slice upstream = (line, headers, body) -> CompletableFuture.completedFuture(
            line.uri().getPath().endsWith(".sha1")
                ? ResponseBuilder.ok()
                    .body(CachedProxySliceChecksumHeaderTest.SHA1.getBytes(StandardCharsets.UTF_8))
                    .build()
                : ResponseBuilder.ok().headers(sent)
                    .body(CachedProxySliceChecksumHeaderTest.DATA).build()
        );
        final Storage storage = new FileStorage(dir);
        final Response response = CachedProxySliceChecksumHeaderTest.slice(upstream, storage)
            .response(
                new RequestLine(RqMethod.GET, CachedProxySliceChecksumHeaderTest.PATH),
                Headers.EMPTY, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        final byte[] body = response.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        // The cache commit runs after the body was streamed: wait for it so
        // the temp directory is not removed under a write in progress.
        final Key sha1 = new Key.From(CachedProxySliceChecksumHeaderTest.PATH.substring(1) + ".sha1");
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (!storage.exists(sha1).get(30, TimeUnit.SECONDS) && System.nanoTime() < deadline) {
            TimeUnit.MILLISECONDS.sleep(10);
        }
        return new Response(response.status(), response.headers(), new Content.From(body));
    }

    private static CachedProxySlice slice(final Slice upstream, final Storage storage) {
        return new CachedProxySlice(
            upstream,
            new FromStorageCache(storage),
            Optional.empty(), "maven_proxy", "https://repo1.maven.org/maven2", "maven-proxy",
            NoopCooldownService.INSTANCE,
            new CooldownInspector() {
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
            },
            Optional.of(storage)
        );
    }

    private static String hex(final String algorithm) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance(algorithm)
                    .digest(CachedProxySliceChecksumHeaderTest.DATA)
            );
        } catch (final java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}

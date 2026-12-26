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
package com.auto1.pantera.http.cache;

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.fault.Fault;
import com.auto1.pantera.http.fault.Fault.ChecksumAlgo;
import com.auto1.pantera.http.fault.Result;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * Digests an index lists for a file (PyPI's {@code #sha256=} and
 * {@code hashes}) checked by {@link ProxyCacheWriter#streamThroughAndCommit}:
 * a file that does not match is not cached, and the digests themselves are
 * never stored next to it.
 *
 * @since 2.2.21
 */
final class ProxyCacheWriterListedDigestTest {

    /**
     * Cached file.
     */
    private static final Key KEY = new Key.From("packages/aa/bb/pkg-1.0-py3-none-any.whl");

    /**
     * File bytes.
     */
    private static final byte[] DATA = "wheel-bytes".getBytes(StandardCharsets.UTF_8);

    @Test
    void fileThatDiffersFromTheListedDigestIsNotCached() throws Exception {
        final Storage cache = new InMemoryStorage();
        final ProxyCacheWriter.StreamedArtifact artifact = ProxyCacheWriterListedDigestTest.stream(
            cache,
            CompletableFuture.completedFuture(Map.of(ChecksumAlgo.SHA256, "ab".repeat(32)))
        );
        MatcherAssert.assertThat(
            "the client still gets the bytes the upstream sent",
            artifact.body().asBytesFuture().get(5, TimeUnit.SECONDS),
            Matchers.equalTo(ProxyCacheWriterListedDigestTest.DATA)
        );
        final Result<Void> outcome = artifact.verificationOutcome()
            .toCompletableFuture().get(5, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "an integrity failure",
            outcome instanceof Result.Err<Void> err ? err.fault() : null,
            Matchers.instanceOf(Fault.UpstreamIntegrity.class)
        );
        MatcherAssert.assertThat(
            "nothing is cached", cache.list(Key.ROOT).join(), Matchers.empty()
        );
    }

    @Test
    void fileThatMatchesTheListedDigestIsCachedWithoutIt() throws Exception {
        final Storage cache = new InMemoryStorage();
        final ProxyCacheWriter.StreamedArtifact artifact = ProxyCacheWriterListedDigestTest.stream(
            cache,
            CompletableFuture.completedFuture(
                Map.of(
                    ChecksumAlgo.SHA256,
                    ProxyCacheWriterListedDigestTest.hex("SHA-256").toUpperCase(java.util.Locale.ROOT)
                )
            )
        );
        artifact.body().asBytesFuture().get(5, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            artifact.verificationOutcome().toCompletableFuture().get(5, TimeUnit.SECONDS),
            Matchers.instanceOf(Result.Ok.class)
        );
        MatcherAssert.assertThat(
            "the file alone is cached",
            cache.list(Key.ROOT).join(),
            Matchers.equalTo(List.of(ProxyCacheWriterListedDigestTest.KEY))
        );
    }

    @Test
    void fileIsCachedWhenTheListedDigestsCannotBeRead() throws Exception {
        final Storage cache = new InMemoryStorage();
        final ProxyCacheWriter.StreamedArtifact artifact = ProxyCacheWriterListedDigestTest.stream(
            cache, CompletableFuture.failedFuture(new IllegalStateException("page unreadable"))
        );
        artifact.body().asBytesFuture().get(5, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            artifact.verificationOutcome().toCompletableFuture().get(5, TimeUnit.SECONDS),
            Matchers.instanceOf(Result.Ok.class)
        );
        MatcherAssert.assertThat(
            cache.exists(ProxyCacheWriterListedDigestTest.KEY).join(), Matchers.is(true)
        );
    }

    @Test
    void fileIsCheckedAgainstEveryListedDigest() throws Exception {
        final Storage cache = new InMemoryStorage();
        final ProxyCacheWriter.StreamedArtifact artifact = ProxyCacheWriterListedDigestTest.stream(
            cache,
            CompletableFuture.completedFuture(
                Map.of(
                    ChecksumAlgo.SHA256, ProxyCacheWriterListedDigestTest.hex("SHA-256"),
                    ChecksumAlgo.MD5, "0".repeat(32)
                )
            )
        );
        artifact.body().asBytesFuture().get(5, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "a matching sha256 does not excuse a wrong md5",
            artifact.verificationOutcome().toCompletableFuture().get(5, TimeUnit.SECONDS),
            Matchers.instanceOf(Result.Err.class)
        );
        MatcherAssert.assertThat(
            cache.exists(ProxyCacheWriterListedDigestTest.KEY).join(), Matchers.is(false)
        );
    }

    /**
     * Stream the file through a writer.
     * @param cache Cache storage
     * @param listed Digests the index lists for the file
     * @return Streamed artifact
     */
    private static ProxyCacheWriter.StreamedArtifact stream(
        final Storage cache, final CompletionStage<Map<ChecksumAlgo, String>> listed
    ) {
        final Result<ProxyCacheWriter.StreamedArtifact> result =
            new ProxyCacheWriter(cache, "pypi-proxy").streamThroughAndCommit(
                ProxyCacheWriterListedDigestTest.KEY,
                "https://files.example/packages/aa/bb/pkg-1.0-py3-none-any.whl",
                Optional.of((long) ProxyCacheWriterListedDigestTest.DATA.length),
                Flowable.just(ByteBuffer.wrap(ProxyCacheWriterListedDigestTest.DATA)),
                Map.of(),
                null,
                listed,
                null
            ).toCompletableFuture().join();
        MatcherAssert.assertThat(result, Matchers.instanceOf(Result.Ok.class));
        return ((Result.Ok<ProxyCacheWriter.StreamedArtifact>) result).value();
    }

    /**
     * Hex digest of the file.
     * @param algo JCA algorithm
     * @return Lower-case hex
     */
    private static String hex(final String algo) {
        try {
            return HexFormat.of().formatHex(
                MessageDigest.getInstance(algo).digest(ProxyCacheWriterListedDigestTest.DATA)
            );
        } catch (final java.security.NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}

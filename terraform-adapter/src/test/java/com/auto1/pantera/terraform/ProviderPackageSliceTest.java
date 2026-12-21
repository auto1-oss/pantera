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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Meta;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.LastModified;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.log.RequestTrace;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import io.reactivex.BackpressureStrategy;
import io.reactivex.Flowable;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import javax.json.Json;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObjectBuilder;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.reactivestreams.Publisher;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * Test for {@link ProviderPackageSlice}, through the routes of
 * {@link TerraformProxySlice}, on a {@link FileStorage}: a package zip is
 * stored only when its SHA-256 is the one the signed {@code SHA256SUMS}
 * lists.
 *
 * @since 2.2.21
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.AvoidDuplicateLiterals"})
final class ProviderPackageSliceTest {

    /**
     * Now, as the cooldown of the tests sees it.
     */
    private static final Instant NOW = Instant.parse("2026-06-10T00:00:00Z");

    /**
     * Scope of the namespace.
     */
    private static final String SCOPE = "terraform:registry.example.com/example";

    /**
     * Directory of the version under the repository.
     */
    private static final String DIR = "providers/example/demo/1.0.0/";

    /**
     * Package of linux_amd64.
     */
    private static final String ZIP = "terraform-provider-demo_1.0.0_linux_amd64.zip";

    /**
     * Package of darwin_arm64.
     */
    private static final String MAC_ZIP = "terraform-provider-demo_1.0.0_darwin_arm64.zip";

    /**
     * Sums of the version.
     */
    private static final String SUMS = "terraform-provider-demo_1.0.0_SHA256SUMS";

    /**
     * Signature of the sums.
     */
    private static final String SIG = ProviderPackageSliceTest.SUMS + ".sig";

    /**
     * Upstream directory of the version.
     */
    private static final String FILES = "https://releases.example.com/demo/1.0.0/";

    /**
     * Key the publisher signs with.
     */
    private static TestPgpKeys publisher;

    /**
     * Directory of the storage.
     */
    @TempDir
    Path dir;

    @BeforeAll
    static void keys() {
        ProviderPackageSliceTest.publisher = TestPgpKeys.generate("publisher@example.com");
    }

    @Test
    void zipServedAndStoredWhenHashMatches() throws Exception {
        final Fixture fix = this.fixture();
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the package's bytes", res.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "the package is stored", fix.stored(ZIP), new IsEqual<>(Optional.of(Fixture.content(ZIP)))
        );
        MatcherAssert.assertThat(
            "the checked sums are stored", fix.stored(SUMS).isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "with their signature", fix.stored(SIG).isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the cache writer keeps the verified sum beside the package",
            fix.stored(ZIP + ".sha256").map(String::strip),
            new IsEqual<>(Optional.of(Fixture.sha(Fixture.content(ZIP))))
        );
        MatcherAssert.assertThat(
            "fetched from the download URL of the platform",
            fix.hosts.count(FILES + ZIP), new IsEqual<>(1L)
        );
        final ArtifactEvent event = fix.awaitEvent();
        MatcherAssert.assertThat(
            "one row for the version, named like the download answer",
            String.join(
                " ", event.repoType(), event.repoName(), event.artifactName(),
                event.artifactVersion(), String.valueOf(event.size()), event.pathPrefix()
            ),
            new IsEqual<>(
                String.format(
                    "terraform-proxy tf example/demo 1.0.0 %d providers/example/demo/1.0.0",
                    Fixture.content(ZIP).length()
                )
            )
        );
        MatcherAssert.assertThat(
            "the release date cooldown judged",
            event.releaseDate(),
            new IsEqual<>(Optional.of(NOW.minus(Duration.ofDays(30)).toEpochMilli()))
        );
        MatcherAssert.assertThat(
            "the verified sum", event.checksum(), new IsEqual<>(Fixture.sha(Fixture.content(ZIP)))
        );
    }

    @Test
    void forgedZipEndingWithEmptyChunkBrokenOffBeforeItsLastByte() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(ZIP, ProviderPackageSliceTest::forgedWithEmptyEnd);
        final Response res = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        MatcherAssert.assertThat(
            "the length the upstream declared",
            res.headers().values("Content-Length"), new IsEqual<>(List.of("3000"))
        );
        final Received got = Received.of(res.body()).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("broken off", got.error().isPresent(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "the client has fewer bytes than the Content-Length",
            got.size() < 3000L, new IsEqual<>(true)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys().contains(DIR + ZIP),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void forgedZipEndingWithEmptyChunkBrokenOffOnReplay() throws Exception {
        final Fixture fix = this.fixture();
        fix.pinPublisher();
        fix.answer(ZIP, ProviderPackageSliceTest::forgedWithEmptyEnd);
        final Response res = fix.response(RqMethod.GET, "/" + DIR + ZIP, Fixture.replay());
        MatcherAssert.assertThat(
            "the length the upstream declared",
            res.headers().values("Content-Length"), new IsEqual<>(List.of("3000"))
        );
        final Received got = Received.of(res.body()).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("broken off", got.error().isPresent(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "the client has fewer bytes than the Content-Length",
            got.size() < 3000L, new IsEqual<>(true)
        );
    }

    @Test
    void genuineZipEndingWithEmptyChunkServedWhole() throws Exception {
        final Fixture fix = this.fixture();
        final byte[] bytes = Fixture.content(ZIP).getBytes(StandardCharsets.US_ASCII);
        final int half = bytes.length / 2;
        fix.answer(
            ZIP,
            () -> ResponseBuilder.ok().body(
                new Content.From(
                    Optional.of((long) bytes.length),
                    Flowable.fromArray(
                        ByteBuffer.wrap(bytes, 0, half),
                        ByteBuffer.wrap(bytes, half, bytes.length - half),
                        ByteBuffer.allocate(0)
                    )
                )
            ).build()
        );
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("whole", res.text(), new IsEqual<>(Fixture.content(ZIP)));
        fix.awaitStored(ZIP);
    }

    @Test
    void emptyZipRefused() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(ZIP, () -> ResponseBuilder.ok().body(new byte[0]).build());
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
        MatcherAssert.assertThat(
            "nothing stored", fix.storedKeys().contains(DIR + ZIP), new IsEqual<>(false)
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    @Timeout(60)
    void unreadDownloadFreesTheWriterSlotAfterTheProxyTimeout() throws Exception {
        final Fixture fix = this.fixture();
        final Slice slice = fix.direct(Duration.ofMillis(200L));
        final Key key = new Key.From(DIR + ZIP);
        // The writer's answer is never read, as when the request timed out
        // before its answer was ready.
        final Response unread = slice.response(
            new RequestLine(RqMethod.GET, "/" + DIR + ZIP), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        Thread.sleep(1000L);
        final Response next = slice.response(
            new RequestLine(RqMethod.GET, "/" + DIR + ZIP), Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the next request is served",
            Received.of(next.body()).get(30, TimeUnit.SECONDS).hex(),
            new IsEqual<>(Fixture.sha(Fixture.content(ZIP)))
        );
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "and stored the package: the unread download no longer holds the key",
            fix.storage.saves(key), new IsEqual<>(1)
        );
        // The unread answer's client is gone: nothing of it is stored.
        unread.body().subscribe(
            new Subscriber<ByteBuffer>() {
                @Override
                public void onSubscribe(final Subscription sub) {
                    sub.cancel();
                }

                @Override
                public void onNext(final ByteBuffer buf) {
                    // cancelled
                }

                @Override
                public void onError(final Throwable err) {
                    // cancelled
                }

                @Override
                public void onComplete() {
                    // cancelled
                }
            }
        );
    }

    @Test
    void forgedZipNotesTampered() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(ZIP, ProviderPackageSliceTest::forgedWithEmptyEnd);
        final String slot = RequestReasons.instance().open();
        final Response res = fix.response(
            RqMethod.GET, "/" + DIR + ZIP, new Headers().add(RequestReasons.SLOT_HEADER, slot)
        );
        Received.of(res.body()).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the access record says why the download broke off",
            RequestReasons.instance().close(slot), new IsEqual<>(Optional.of("tampered"))
        );
    }

    @Test
    @Timeout(60)
    void slowDownloadBeingReadKeepsTheWriterSlot() throws Exception {
        final Fixture fix = this.fixture();
        final Slice slice = fix.direct(Duration.ofMillis(200L));
        final CompletableFuture<Void> release = new CompletableFuture<>();
        final byte[] bytes = Fixture.content(ZIP).getBytes(StandardCharsets.US_ASCII);
        fix.answer(ZIP, () -> Fixture.held(bytes, release));
        // The writer's client reads at once, and the download stays slow
        // past the claim.
        final CompletableFuture<Received> first = Received.of(
            slice.response(
                new RequestLine(RqMethod.GET, "/" + DIR + ZIP), Headers.EMPTY, Content.EMPTY
            ).get(30, TimeUnit.SECONDS).body()
        );
        Thread.sleep(1000L);
        final CompletableFuture<Received> second = Received.of(
            slice.response(
                new RequestLine(RqMethod.GET, "/" + DIR + ZIP), Headers.EMPTY, Content.EMPTY
            ).get(30, TimeUnit.SECONDS).body()
        );
        release.complete(null);
        MatcherAssert.assertThat(
            "the writer's client has the package",
            first.get(30, TimeUnit.SECONDS).hex(), new IsEqual<>(Fixture.sha(bytes))
        );
        MatcherAssert.assertThat(
            "so has the other", second.get(30, TimeUnit.SECONDS).hex(),
            new IsEqual<>(Fixture.sha(bytes))
        );
        fix.awaitStored(ZIP);
        fix.awaitEvent();
        Thread.sleep(300L);
        MatcherAssert.assertThat(
            "a download that is being read keeps its slot: no second writer",
            fix.storage.saves(new Key.From(DIR + ZIP)), new IsEqual<>(1)
        );
        MatcherAssert.assertThat("one event", fix.events.size(), new IsEqual<>(1));
    }

    @Test
    void zipHashMismatchStoresNothing() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(
            ZIP,
            () -> ResponseBuilder.ok().body(
                new Content.From(
                    Optional.of(3000L),
                    Flowable.fromArray(
                        ByteBuffer.wrap(new byte[1000]), ByteBuffer.wrap(new byte[1000]),
                        ByteBuffer.wrap(new byte[1000])
                    )
                )
            ).build()
        );
        final Response res = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        final Received got = Received.of(res.body()).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the body is broken off", got.error().isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "before the client has the whole file", got.size() < 3000L, new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "nothing stored", fix.stored(ZIP), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void zipMissingFromShasumsIsRefused() throws Exception {
        final Fixture fix = this.fixture();
        fix.signedOnly(MAC_ZIP);
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "nothing stored", fix.storedKeys(), new IsEqual<>(List.of())
        );
    }

    @Test
    @Timeout(120)
    void largeZipStreamsWithoutHeapBuffer() throws Exception {
        final Fixture fix = this.fixture();
        final int chunks = 1024;
        final int chunk = 64 * 1024;
        final long total = (long) chunks * chunk;
        final MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (int idx = 0; idx < chunks; ++idx) {
            digest.update(Fixture.chunk(idx, chunk));
        }
        final String hex = HexFormat.of().formatHex(digest.digest());
        final AtomicInteger produced = new AtomicInteger();
        fix.zip(
            ZIP, hex,
            () -> ResponseBuilder.ok().body(
                new Content.From(
                    Optional.of(total),
                    Flowable.<ByteBuffer, Integer>generate(
                        () -> 0,
                        (idx, emitter) -> {
                            if (idx == chunks) {
                                emitter.onComplete();
                            } else {
                                produced.incrementAndGet();
                                emitter.onNext(ByteBuffer.wrap(Fixture.chunk(idx, chunk)));
                            }
                            return idx + 1;
                        }
                    )
                )
            ).build()
        );
        final Response res = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        final AtomicInteger first = new AtomicInteger(-1);
        final Received got = Received.of(res.body(), () -> first.set(produced.get()))
            .get(100, TimeUnit.SECONDS);
        MatcherAssert.assertThat("complete", got.error(), new IsEqual<>(Optional.empty()));
        MatcherAssert.assertThat("every byte", got.size(), new IsEqual<>(total));
        MatcherAssert.assertThat("the signed bytes", got.hex(), new IsEqual<>(hex));
        MatcherAssert.assertThat(
            "the client had its first bytes long before the upstream sent the last",
            first.get() < chunks / 2, new IsEqual<>(true)
        );
        fix.awaitStored(ZIP);
        final Received stored = Received.of(
            fix.storage.value(new Key.From(DIR + ZIP)).join()
        ).get(100, TimeUnit.SECONDS);
        MatcherAssert.assertThat("stored whole", stored.size(), new IsEqual<>(total));
        MatcherAssert.assertThat("stored as signed", stored.hex(), new IsEqual<>(hex));
    }

    @Test
    void unsignedPinMismatchRefused() throws Exception {
        final Fixture fix = this.fixture();
        fix.unsigned();
        fix.pins.pinIfAbsent(SCOPE, "example/demo", "1.0.0", "linux_amd64", "ab".repeat(32));
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("tampered")));
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("not stored", fix.stored(ZIP), new IsEqual<>(Optional.empty()));
    }

    @Test
    void unsignedFirstUsePinsTheSum() throws Exception {
        final Fixture fix = this.fixture();
        fix.unsigned();
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the sum is pinned",
            fix.pins.pinned(SCOPE, "example/demo", "1.0.0", "linux_amd64"),
            new IsEqual<>(Optional.of(Fixture.sha(Fixture.content(ZIP))))
        );
        fix.awaitStored(ZIP);
    }

    @Test
    void pinsUnavailable503() throws Exception {
        final Fixture fix = this.fixture();
        fix.unsigned();
        fix.pins = new ShasumPins() {
            @Override
            public Optional<String> pinIfAbsent(
                final String scope, final String provider, final String version,
                final String platform, final String shasum
            ) {
                throw new IllegalStateException("database down");
            }

            @Override
            public Optional<String> pinned(
                final String scope, final String provider, final String version,
                final String platform
            ) {
                throw new IllegalStateException("database down");
            }
        };
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "unavailable", res.status(), new IsEqual<>(RsStatus.SERVICE_UNAVAILABLE)
        );
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("pins_unavailable"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
    }

    @Test
    void cacheHitOneStorageRead() throws Exception {
        final Fixture fix = this.fixture();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final int asked = fix.hosts.asked().size();
        fix.storage.reset();
        final Answer zip = fix.ask(ZIP);
        MatcherAssert.assertThat("served", zip.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the stored bytes", zip.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        MatcherAssert.assertThat(
            "one storage read for the package", fix.storage.calls(), new IsEqual<>(1)
        );
        fix.storage.reset();
        final Answer sums = fix.ask(SUMS);
        MatcherAssert.assertThat("sums served", sums.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "one storage read for the sums", fix.storage.calls(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the upstream is not asked", fix.hosts.asked().size(), new IsEqual<>(asked)
        );
    }

    @Test
    void cachedZipServedWithoutReverification() throws Exception {
        final Fixture fix = this.fixture();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        fix.keyring.drop(SCOPE, publisher.keyIdHex(), false, "admin");
        fix.cooldown.breakDown();
        final int asked = fix.hosts.asked().size();
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "a stored package was verified when it was stored",
            res.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "nothing is asked again", fix.hosts.asked().size(), new IsEqual<>(asked)
        );
    }

    @Test
    void storedZipWithCooldownOffAsksNobodyAndReadsOnce() throws Exception {
        final Fixture fix = this.fixture();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        final Fixture node = this.fixture(fix);
        node.window = Duration.ZERO;
        node.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        node.storage.reset();
        MatcherAssert.assertThat(
            "served", node.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "one storage read", node.storage.calls(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "neither the registry nor a download host is asked",
            node.hosts.asked(), new IsEqual<>(List.of())
        );
    }

    @Test
    void storedZipRefusedWhenItsVersionIsInsideTheWindowNow() throws Exception {
        final Fixture fix = this.fixture();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final Fixture node = this.fixture(fix);
        final Answer res = node.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "cooldown marker",
            res.response().headers().values("X-Pantera-Cooldown"),
            new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the stored package stays", node.stored(ZIP),
            new IsEqual<>(Optional.of(Fixture.content(ZIP)))
        );
        MatcherAssert.assertThat(
            "the package is not fetched again", node.hosts.count(FILES + ZIP),
            new IsEqual<>(0L)
        );
    }

    @Test
    void storedZipOfUndatedVersionServed() throws Exception {
        final Fixture fix = this.fixture();
        fix.released = Optional.empty();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "no date: allowed", this.fixture(fix).ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void storedZipServedWhenCooldownCannotCheck() throws Exception {
        final Fixture fix = this.fixture();
        fix.ask(ZIP);
        fix.awaitStored(ZIP);
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final Fixture failed = this.fixture(fix);
        failed.cooldown.breakDown();
        MatcherAssert.assertThat(
            "a failed check serves a stored package",
            failed.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
        final Fixture open = this.fixture(fix);
        open.cooldown.openBreaker();
        MatcherAssert.assertThat(
            "so does an open breaker", open.ask(ZIP).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void blockedVersionZip403() throws Exception {
        final Fixture fix = this.fixture();
        fix.released = Optional.of(NOW.minus(Duration.ofDays(2)));
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("blocked", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "cooldown marker",
            res.response().headers().values("X-Pantera-Cooldown"), new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void cooldownFailureFailsClosed() throws Exception {
        final Fixture fix = this.fixture();
        fix.cooldown.breakDown();
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
    }

    @Test
    void uncheckedCooldownFailsClosed() throws Exception {
        final Fixture fix = this.fixture();
        fix.cooldown.openBreaker();
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_unavailable"))
        );
        MatcherAssert.assertThat(
            "the package is never fetched", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void replayStoresNothing() throws Exception {
        final Fixture fix = this.fixture();
        fix.pinPublisher();
        final Answer zip = fix.ask(ZIP, Fixture.replay());
        MatcherAssert.assertThat("the package served", zip.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the package's bytes", zip.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        final Answer sums = fix.ask(SUMS, Fixture.replay());
        MatcherAssert.assertThat("the sums served", sums.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("the sums", sums.text(), new IsEqual<>(fix.sums()));
        MatcherAssert.assertThat(
            "the signature served",
            fix.ask(SIG, Fixture.replay()).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void replayPinsNothing() throws Exception {
        final Fixture fix = this.fixture();
        fix.unsigned();
        final Answer res = fix.ask(ZIP, Fixture.replay());
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "no sum pinned",
            fix.pins.pinned(SCOPE, "example/demo", "1.0.0", "linux_amd64"),
            new IsEqual<>(Optional.empty())
        );
        fix.pins.pinIfAbsent(SCOPE, "example/demo", "1.0.0", "linux_amd64", "ab".repeat(32));
        MatcherAssert.assertThat(
            "a replay sees the pin a client's request would",
            fix.ask(ZIP, Fixture.replay()).reason(), new IsEqual<>(Optional.of("tampered"))
        );
        MatcherAssert.assertThat("nothing stored", fix.storedKeys(), new IsEqual<>(List.of()));
    }

    @Test
    void headLikeGet() throws Exception {
        final Fixture fix = this.fixture();
        final Answer miss = fix.ask(RqMethod.HEAD, ZIP, Headers.EMPTY);
        MatcherAssert.assertThat("HEAD of a miss", miss.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("no body", miss.body().length, new IsEqual<>(0));
        MatcherAssert.assertThat(
            "the length of the package",
            miss.response().headers().values("Content-Length"),
            new IsEqual<>(List.of(String.valueOf(Fixture.content(ZIP).length())))
        );
        fix.awaitStored(ZIP);
        final Answer get = fix.ask(ZIP);
        final Answer hit = fix.ask(RqMethod.HEAD, ZIP, Headers.EMPTY);
        MatcherAssert.assertThat("GET", get.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("HEAD of a hit", hit.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "same length as the GET",
            hit.response().headers().values("Content-Length"),
            new IsEqual<>(get.response().headers().values("Content-Length"))
        );
        MatcherAssert.assertThat("HEAD of a hit has no body", hit.body().length, new IsEqual<>(0));
    }

    @Test
    void sumsMissTakesThePlatformFromTheVersionsList() throws Exception {
        final Fixture fix = this.fixture();
        final Answer sums = fix.ask(SUMS);
        MatcherAssert.assertThat("served", sums.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat("the sums", sums.text(), new IsEqual<>(fix.sums()));
        MatcherAssert.assertThat(
            "the first platform the registry lists for the version is asked",
            fix.hosts.count(
                "https://registry.example.com/v1/providers/example/demo/1.0.0/download/darwin/arm64"
            ),
            new IsEqual<>(1L)
        );
        MatcherAssert.assertThat(
            "the checked sums are stored", fix.stored(SUMS), new IsEqual<>(Optional.of(fix.sums()))
        );
        final Answer sig = fix.ask(SIG);
        MatcherAssert.assertThat("the signature served", sig.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "as stored", Optional.of(sig.text()), new IsEqual<>(fix.stored(SIG))
        );
    }

    @Test
    void signatureMissServedAfterTheCheck() throws Exception {
        final Fixture fix = this.fixture();
        final Answer sig = fix.ask(SIG);
        MatcherAssert.assertThat("served", sig.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the stored signature", Optional.of(sig.text()), new IsEqual<>(fix.stored(SIG))
        );
    }

    @Test
    void versionNotListed404() throws Exception {
        final Fixture fix = this.fixture();
        final Answer res = fix.askPath(
            RqMethod.GET, "/providers/example/demo/9.9.9/terraform-provider-demo_9.9.9_SHA256SUMS",
            Headers.EMPTY
        );
        MatcherAssert.assertThat("not found", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "terraform-provider-demo_1.0.0_linux_amd64.tar.gz",
        "terraform-provider-other_1.0.0_linux_amd64.zip",
        "terraform-provider-demo_1.0.1_linux_amd64.zip",
        "terraform-provider-demo_1.0.0_linux.zip",
        "terraform-provider-demo_1.0.0_linux_amd_64.zip",
        "terraform-provider-demo_1.0.0_LINUX_amd64.zip",
        "terraform-provider-demo_1.0.0_SHA256SUMS.72D7468F.sig",
        "terraform-provider-demo_1.0.0_SHA256SUMS.asc",
        "terraform-provider-demo_1.0.0_SHA256SUMS.zip",
        "index.json"
    })
    void otherFilesAre404(final String file) throws Exception {
        final Fixture fix = this.fixture();
        final Answer res = fix.ask(file);
        MatcherAssert.assertThat("not found", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat("why", res.reason(), new IsEqual<>(Optional.of("not_found")));
        MatcherAssert.assertThat(
            "nothing asked upstream", fix.hosts.asked(), new IsEqual<>(List.of())
        );
    }

    @Test
    void zipFetchedForThePlatformAsked() throws Exception {
        final Fixture fix = this.fixture();
        final Answer res = fix.ask(MAC_ZIP);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the package of the platform", res.text(), new IsEqual<>(Fixture.content(MAC_ZIP))
        );
        MatcherAssert.assertThat(
            "the download answer of the platform asked",
            fix.hosts.count(
                "https://registry.example.com/v1/providers/example/demo/1.0.0/download/darwin/arm64"
            ),
            new IsEqual<>(1L)
        );
        fix.awaitStored(MAC_ZIP);
    }

    @Test
    void redirectToForeignHost502() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(
            ZIP,
            () -> ResponseBuilder.from(RsStatus.MOVED_TEMPORARILY)
                .header("Location", "https://evil.example.net/" + ZIP).build()
        );
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("download_host_not_allowed"))
        );
        MatcherAssert.assertThat(
            "the foreign host is never asked",
            fix.hosts.asked().stream().anyMatch(url -> url.contains("evil.example.net")),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("not stored", fix.stored(ZIP), new IsEqual<>(Optional.empty()));
    }

    @Test
    void upstreamMissingPackage404() throws Exception {
        final Fixture fix = this.fixture();
        fix.answer(ZIP, () -> ResponseBuilder.notFound().build());
        final Answer res = fix.ask(ZIP);
        MatcherAssert.assertThat("not found", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "the download host's answer", res.reason(),
            new IsEqual<>(Optional.of("upstream_status_404"))
        );
    }

    @Test
    @Timeout(60)
    void concurrentMissesStoreOneVerifiedZip() throws Exception {
        final Fixture fix = this.fixture();
        final CompletableFuture<Void> release = new CompletableFuture<>();
        final byte[] bytes = Fixture.content(ZIP).getBytes(StandardCharsets.US_ASCII);
        fix.answer(ZIP, () -> Fixture.held(bytes, release));
        final Response first = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        final CompletableFuture<Received> one = Received.of(first.body());
        // While the first download is under way, the second request is
        // answered at once: it does not wait for another client's download.
        final Response second = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        final CompletableFuture<Received> two = Received.of(second.body());
        release.complete(null);
        MatcherAssert.assertThat(
            "the first client has the package",
            one.get(30, TimeUnit.SECONDS).hex(), new IsEqual<>(Fixture.sha(bytes))
        );
        MatcherAssert.assertThat(
            "so has the second",
            two.get(30, TimeUnit.SECONDS).hex(), new IsEqual<>(Fixture.sha(bytes))
        );
        fix.awaitStored(ZIP);
        fix.awaitEvent();
        MatcherAssert.assertThat(
            "each fetched its own copy", fix.hosts.count(FILES + ZIP), new IsEqual<>(2L)
        );
        MatcherAssert.assertThat(
            "one of them wrote the key", fix.storage.saves(new Key.From(DIR + ZIP)),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the stored package is the signed one",
            fix.stored(ZIP).map(Fixture::sha), new IsEqual<>(Optional.of(Fixture.sha(bytes)))
        );
        MatcherAssert.assertThat("one event", fix.events.size(), new IsEqual<>(1));
    }

    @Test
    @Timeout(120)
    void laterWriterNeverOverwritesACommittedPackage() throws Exception {
        final Key key = new Key.From(DIR + ZIP);
        final GatedStorage gated = new GatedStorage(new FileStorage(this.dir), key);
        final Fixture fix = new Fixture(gated);
        gated.holdChecks(true);
        final Answer res = fix.ask(ZIP);
        // The sum beside the package waits for the package: the commit asks
        // once, when it comes to the package.
        final GatedStorage.Held<?> check = gated.next(
            "the commit of the package asks whether the package is stored"
        );
        // Another writer stored its copy first: one whose slot was freed by
        // its claim or its timeout, or another node.
        gated.save(key, new Content.From("a package stored first".getBytes(StandardCharsets.US_ASCII)))
            .join();
        check.pass();
        gated.holdChecks(false);
        MatcherAssert.assertThat(
            "the client has its own verified copy", res.text(),
            new IsEqual<>(Fixture.content(ZIP))
        );
        MatcherAssert.assertThat(
            "the copy stored first stays",
            fix.stored(ZIP), new IsEqual<>(Optional.of("a package stored first"))
        );
        MatcherAssert.assertThat(
            "no sum of another copy beside it",
            fix.stored(ZIP + ".sha256"), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("this writer saved nothing", fix.storage.saves(key), new IsEqual<>(0));
        MatcherAssert.assertThat("and queued no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    @Timeout(120)
    void slotWinnerReadsStorageAgain() throws Exception {
        final Key key = new Key.From(DIR + ZIP);
        final GatedStorage gated = new GatedStorage(new FileStorage(this.dir), key)
            .holdValues(true);
        final Fixture fix = new Fixture(gated);
        final CompletableFuture<Response> res = fix.slice().response(
            new RequestLine(RqMethod.GET, "/" + DIR + ZIP), Headers.EMPTY, Content.EMPTY
        );
        final GatedStorage.Held<?> read = gated.next("the cache is read");
        // The package is stored after that read, before the writer's slot is
        // taken.
        gated.save(key, new Content.From("a package stored first".getBytes(StandardCharsets.US_ASCII)))
            .join();
        read.fail(new com.auto1.pantera.asto.ValueNotFoundException(key));
        gated.next("the writer's slot is taken, then the cache is read again").pass();
        gated.holdValues(false);
        final Response got = res.get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the stored copy is served",
            new String(got.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.US_ASCII),
            new IsEqual<>("a package stored first")
        );
        MatcherAssert.assertThat(
            "the download host is not asked", fix.hosts.count(FILES + ZIP), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    @Timeout(60)
    void concurrentMissWithTamperedCopyStoresNothingUnverified() throws Exception {
        final Fixture fix = this.fixture();
        final CompletableFuture<Void> release = new CompletableFuture<>();
        final byte[] bytes = Fixture.content(ZIP).getBytes(StandardCharsets.US_ASCII);
        final byte[] evil = Fixture.content(MAC_ZIP).getBytes(StandardCharsets.US_ASCII);
        final AtomicInteger answers = new AtomicInteger();
        // The download host serves the first request a forged package and
        // the second one the signed package.
        fix.answer(
            ZIP,
            () -> {
                final byte[] served;
                if (answers.getAndIncrement() == 0) {
                    served = evil;
                } else {
                    served = bytes;
                }
                return Fixture.held(served, release);
            }
        );
        final Response first = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        final CompletableFuture<Received> one = Received.of(first.body());
        final Response second = fix.response(RqMethod.GET, "/" + DIR + ZIP, Headers.EMPTY);
        final CompletableFuture<Received> two = Received.of(second.body());
        release.complete(null);
        MatcherAssert.assertThat(
            "the forged copy is broken off",
            one.get(30, TimeUnit.SECONDS).error().isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the signed copy is served",
            two.get(30, TimeUnit.SECONDS).hex(), new IsEqual<>(Fixture.sha(bytes))
        );
        MatcherAssert.assertThat(
            "neither is stored: the writer's copy was forged, the other is not stored",
            fix.stored(ZIP), new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
        final Answer later = fix.ask(ZIP);
        MatcherAssert.assertThat(
            "a later request stores the signed copy",
            later.text(), new IsEqual<>(Fixture.content(ZIP))
        );
        fix.awaitStored(ZIP);
        MatcherAssert.assertThat(
            "as signed",
            fix.stored(ZIP).map(Fixture::sha), new IsEqual<>(Optional.of(Fixture.sha(bytes)))
        );
    }

    private Fixture fixture() {
        return new Fixture(new FileStorage(this.dir));
    }

    /**
     * Another fixture over the storage of one, as a node that restarted sees
     * it: the key of the publisher is pinned, the release date is the
     * given one.
     *
     * @param fix Fixture
     * @return Fixture
     */
    private Fixture fixture(final Fixture fix) {
        final Fixture res = new Fixture(fix.storage.origin());
        res.released = fix.released;
        res.pinPublisher();
        return res;
    }

    /**
     * A forged package of 3000 bytes in three chunks, ending with the empty
     * chunk the Jetty client sends at the end of every body.
     *
     * @return Answer of the download host
     */
    private static Response forgedWithEmptyEnd() {
        return ResponseBuilder.ok().body(
            new Content.From(
                Optional.of(3000L),
                Flowable.fromArray(
                    ByteBuffer.wrap(new byte[1000]), ByteBuffer.wrap(new byte[1000]),
                    ByteBuffer.wrap(new byte[1000]), ByteBuffer.allocate(0)
                )
            )
        ).build();
    }

    /**
     * An answer of the repository.
     *
     * @param response Response
     * @param body Its body
     * @param reason Reason noted for the access record
     * @since 2.2.21
     */
    record Answer(Response response, byte[] body, Optional<String> reason) {

        RsStatus status() {
            return this.response.status();
        }

        String text() {
            return new String(this.body, StandardCharsets.US_ASCII);
        }
    }

    /**
     * A registry, a download host, a keyring, a cooldown, pins and a storage,
     * each set up for one test.
     *
     * @since 2.2.21
     */
    static final class Fixture {

        /**
         * Hosts.
         */
        final FakeHosts hosts = new FakeHosts();

        /**
         * Keyring.
         */
        final WatchedKeyring keyring = new WatchedKeyring();

        /**
         * Storage.
         */
        final CountingStorage storage;

        /**
         * Cooldown.
         */
        final ProviderDownloadSliceTest.Cool cooldown = new ProviderDownloadSliceTest.Cool();

        /**
         * Events queued.
         */
        final Queue<ArtifactEvent> events = new ConcurrentLinkedQueue<>();

        /**
         * Pins of the package sums.
         */
        ShasumPins pins = new InMemoryShasumPins();

        /**
         * Release date the registry gives, and the Last-Modified of the sums.
         */
        Optional<Instant> released = Optional.of(NOW.minus(Duration.ofDays(30)));

        /**
         * Cooldown window in force.
         */
        Duration window = Duration.ofDays(7);

        /**
         * Sums the publisher signed, by package name.
         */
        private final Map<String, String> signed = new TreeMap<>();

        /**
         * What the download host answers for a package.
         */
        private final Map<String, Supplier<Response>> answers = new ConcurrentHashMap<>();

        /**
         * Whether the sums are signed.
         */
        private boolean signature = true;

        /**
         * The slice, built on first use and kept, as the repository keeps it.
         */
        private Slice built;

        Fixture(final Storage origin) {
            this.storage = new CountingStorage(origin);
            this.zip(ZIP);
            this.zip(MAC_ZIP);
            this.hosts.serve("registry.example.com", this::registry);
            this.hosts.serve("releases.example.com", this::files);
        }

        /**
         * A package the publisher signed, served as it was signed.
         *
         * @param name Package name
         */
        void zip(final String name) {
            final byte[] bytes = Fixture.content(name).getBytes(StandardCharsets.US_ASCII);
            this.zip(
                name, Fixture.sha(bytes), () -> ResponseBuilder.ok().body(bytes).build()
            );
        }

        /**
         * A package the publisher signed.
         *
         * @param name Package name
         * @param sum Sum the publisher signed
         * @param answer What the download host answers
         */
        void zip(final String name, final String sum, final Supplier<Response> answer) {
            this.signed.put(name, sum);
            this.answers.put(name, answer);
        }

        /**
         * What the download host answers for a package, whatever was signed.
         *
         * @param name Package name
         * @param answer Answer
         */
        void answer(final String name, final Supplier<Response> answer) {
            this.answers.put(name, answer);
        }

        /**
         * Sign the sums of one package only.
         *
         * @param name Package listed
         */
        void signedOnly(final String name) {
            this.signed.keySet().removeIf(key -> !key.equals(name));
        }

        /**
         * No signature, in a scope an admin allowed unsigned packages in.
         */
        void unsigned() {
            this.signature = false;
            this.keyring.setMark(SCOPE, ScopedKeyring.Mark.UNSIGNED_ALLOWED, "admin");
        }

        /**
         * Pin the publisher's key, as an earlier request would have.
         */
        void pinPublisher() {
            this.keyring.offer(SCOPE, publisher.armored(), "earlier");
        }

        /**
         * The sums file as the publisher wrote it.
         *
         * @return Text
         */
        String sums() {
            final StringBuilder out = new StringBuilder();
            this.signed.forEach(
                (name, sum) -> out.append(sum).append("  ").append(name).append('\n')
            );
            return out.toString();
        }

        Answer ask(final String file) throws Exception {
            return this.ask(file, Headers.EMPTY);
        }

        Answer ask(final String file, final Headers extra) throws Exception {
            return this.ask(RqMethod.GET, file, extra);
        }

        Answer ask(final RqMethod method, final String file, final Headers extra)
            throws Exception {
            return this.askPath(method, "/" + DIR + file, extra);
        }

        Answer askPath(final RqMethod method, final String path, final Headers extra)
            throws Exception {
            final String slot = RequestReasons.instance().open();
            final Headers headers = new Headers().add(RequestReasons.SLOT_HEADER, slot);
            headers.addAll(extra);
            final Response res = this.slice().response(
                new RequestLine(method, path), headers, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
            final byte[] body = res.body().asBytesFuture().get(30, TimeUnit.SECONDS);
            return new Answer(res, body, RequestReasons.instance().close(slot));
        }

        Response response(final RqMethod method, final String path, final Headers headers)
            throws Exception {
            return this.slice().response(
                new RequestLine(method, path), headers, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        }

        Optional<String> stored(final String file) {
            final Key key = new Key.From(DIR + file);
            final Optional<String> res;
            if (this.storage.origin().exists(key).join()) {
                res = Optional.of(
                    new String(
                        this.storage.origin().value(key).join().asBytes(),
                        StandardCharsets.US_ASCII
                    )
                );
            } else {
                res = Optional.empty();
            }
            return res;
        }

        List<String> storedKeys() {
            final List<String> res = new ArrayList<>(0);
            for (final Key key : this.storage.origin().list(new Key.From("providers")).join()) {
                res.add(key.string());
            }
            return res;
        }

        /**
         * Wait until the commit of a file is over: the file is stored, then
         * the sum beside it, which the commit saves last ({@link FirstCommit}
         * holds the sum back until the file is in). A test that went on once
         * the file was in raced that last save.
         *
         * @param file File name
         * @throws InterruptedException When interrupted
         */
        void awaitStored(final String file) throws InterruptedException {
            final Key key = new Key.From(DIR + file);
            final Key sum = new Key.From(DIR + file + ".sha256");
            for (int tick = 0; tick < 500 && !this.committed(key, sum); ++tick) {
                Thread.sleep(20L);
            }
            MatcherAssert.assertThat(
                "stored in time", this.storage.origin().exists(key).join(), new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "the sum beside it stored in time",
                this.storage.origin().exists(sum).join(), new IsEqual<>(true)
            );
        }

        private boolean committed(final Key key, final Key sum) {
            return this.storage.origin().exists(key).join()
                && this.storage.origin().exists(sum).join();
        }

        ArtifactEvent awaitEvent() throws InterruptedException {
            for (int tick = 0; tick < 500 && this.events.isEmpty(); ++tick) {
                Thread.sleep(20L);
            }
            MatcherAssert.assertThat(
                "an event in time", this.events.isEmpty(), new IsEqual<>(false)
            );
            return this.events.peek();
        }

        Slice slice() {
            if (this.built == null) {
                this.built = new TerraformProxySlice(
                    this.hosts, URI.create("https://registry.example.com"), this.storage, "tf",
                    this.cooldown, this.keyring, this.pins, Set.of("releases.example.com"),
                    Optional.of(this.events), () -> this.window
                );
            }
            return this.built;
        }

        /**
         * The package files slice alone, with a short wait for a download
         * that stores a package to be read.
         *
         * @param claim How long that download may go unread
         * @return Slice
         */
        Slice direct(final Duration claim) {
            final URI registry = URI.create("https://registry.example.com");
            final RegistryClient client = new RegistryClient(
                this.hosts.https("registry.example.com"), java.time.Clock.systemUTC(), registry
            );
            final DownloadHosts allowed = new DownloadHosts(
                this.hosts, Set.of("releases.example.com"), registry
            );
            return new ProviderPackageSlice(
                new ProviderShasums(
                    client, allowed, this.storage, new ProviderTrust(this.keyring), this.cooldown,
                    () -> Duration.ofDays(7), "tf", "registry.example.com"
                ),
                client, allowed, this.storage, this.pins, Optional.of(this.events), "tf", claim
            );
        }

        static Headers replay() {
            return new Headers().add(RequestTrace.HEADER, "replay");
        }

        /**
         * A package answer whose second half waits for a signal.
         *
         * @param bytes Package
         * @param release Signal
         * @return Answer
         */
        static Response held(final byte[] bytes, final CompletableFuture<Void> release) {
            final int half = bytes.length / 2;
            return ResponseBuilder.ok().body(
                new Content.From(
                    Optional.of((long) bytes.length),
                    Flowable.just(ByteBuffer.wrap(bytes, 0, half)).concatWith(
                        Flowable.create(
                            emitter -> release.thenRun(
                                () -> {
                                    emitter.onNext(
                                        ByteBuffer.wrap(bytes, half, bytes.length - half)
                                    );
                                    emitter.onComplete();
                                }
                            ),
                            BackpressureStrategy.BUFFER
                        )
                    )
                )
            ).build();
        }

        /**
         * Bytes of a small package.
         *
         * @param name Package name
         * @return Content
         */
        static String content(final String name) {
            return "PK zip of " + name;
        }

        /**
         * One chunk of a large package.
         *
         * @param idx Index of the chunk
         * @param size Chunk size
         * @return Bytes
         */
        static byte[] chunk(final int idx, final int size) {
            final byte[] res = new byte[size];
            for (int pos = 0; pos < size; ++pos) {
                res[pos] = (byte) (idx * 31 + pos);
            }
            return res;
        }

        static String sha(final String text) {
            return Fixture.sha(text.getBytes(StandardCharsets.US_ASCII));
        }

        static String sha(final byte[] bytes) {
            try {
                return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
            } catch (final NoSuchAlgorithmException err) {
                throw new IllegalStateException(err);
            }
        }

        private CompletableFuture<Response> registry(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath().toLowerCase(Locale.ROOT);
            final String download = "/v1/providers/example/demo/1.0.0/download/";
            final Response res;
            if ("/v1/providers/example/demo/versions".equals(path)) {
                final JsonObjectBuilder ver = Json.createObjectBuilder()
                    .add("version", "1.0.0")
                    .add("protocols", Json.createArrayBuilder().add("5.0"))
                    .add(
                        "platforms",
                        Json.createArrayBuilder()
                            .add(Json.createObjectBuilder().add("os", "darwin").add("arch", "arm64"))
                            .add(Json.createObjectBuilder().add("os", "linux").add("arch", "amd64"))
                    );
                this.released.ifPresent(when -> ver.add("discovered", when.toString()));
                res = ResponseBuilder.ok().jsonBody(
                    Json.createObjectBuilder()
                        .add("versions", Json.createArrayBuilder().add(ver)).build()
                ).build();
            } else if (path.startsWith(download)) {
                final String[] platform = path.substring(download.length()).split("/");
                res = this.download(platform[0], platform[1]);
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return CompletableFuture.completedFuture(res);
        }

        private Response download(final String os, final String arch) {
            final String name = TerraformArtifact.providerPackage("demo", "1.0.0", os, arch);
            final Response res;
            if (this.answers.containsKey(name)) {
                final JsonArrayBuilder keys = Json.createArrayBuilder();
                if (this.signature) {
                    keys.add(
                        Json.createObjectBuilder()
                            .add("key_id", publisher.keyIdHex())
                            .add(
                                "ascii_armor",
                                new String(publisher.armored(), StandardCharsets.US_ASCII)
                            )
                    );
                }
                final JsonObjectBuilder json = Json.createObjectBuilder()
                    .add("protocols", Json.createArrayBuilder().add("5.0"))
                    .add("os", os)
                    .add("arch", arch)
                    .add("filename", name)
                    .add("download_url", FILES + name)
                    .add("shasums_url", FILES + SUMS)
                    // The registry names the sum the publisher signed; one it
                    // did not sign, the sum of the genuine package.
                    .add(
                        "shasum",
                        this.signed.getOrDefault(name, Fixture.sha(Fixture.content(name)))
                    )
                    .add("signing_keys", Json.createObjectBuilder().add("gpg_public_keys", keys));
                if (this.signature) {
                    json.add("shasums_signature_url", FILES + SIG);
                }
                res = ResponseBuilder.ok().jsonBody(json.build()).build();
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return res;
        }

        private CompletableFuture<Response> files(
            final RequestLine line, final Headers headers, final Content body
        ) {
            final String path = line.uri().getPath();
            final String name = path.substring(path.lastIndexOf('/') + 1);
            final byte[] sums = this.sums().getBytes(StandardCharsets.US_ASCII);
            final Response res;
            if (SUMS.equals(name)) {
                final ResponseBuilder ok = ResponseBuilder.ok().body(sums);
                this.released.ifPresent(when -> ok.header(new LastModified(when)));
                res = ok.build();
            } else if (SIG.equals(name) && this.signature) {
                res = ResponseBuilder.ok().body(publisher.sign(sums)).build();
            } else if (this.answers.containsKey(name)) {
                res = this.answers.get(name).get();
            } else {
                res = ResponseBuilder.notFound().build();
            }
            return CompletableFuture.completedFuture(res);
        }
    }

    /**
     * A storage that counts what is asked of it.
     *
     * @since 2.2.21
     */
    static final class CountingStorage extends Storage.Wrap {

        /**
         * Calls made.
         */
        private final AtomicInteger count = new AtomicInteger();

        /**
         * Saves, by key.
         */
        private final Map<String, AtomicInteger> saved = new ConcurrentHashMap<>();

        CountingStorage(final Storage origin) {
            super(origin);
        }

        Storage origin() {
            return this.delegate();
        }

        int calls() {
            return this.count.get();
        }

        void reset() {
            this.count.set(0);
        }

        int saves(final Key key) {
            return this.saved.getOrDefault(key.string(), new AtomicInteger()).get();
        }

        @Override
        public CompletableFuture<Boolean> exists(final Key key) {
            this.count.incrementAndGet();
            return super.exists(key);
        }

        @Override
        public CompletableFuture<Collection<Key>> list(final Key prefix) {
            this.count.incrementAndGet();
            return super.list(prefix);
        }

        @Override
        public CompletableFuture<Void> save(final Key key, final Content content) {
            this.count.incrementAndGet();
            this.saved.computeIfAbsent(key.string(), none -> new AtomicInteger()).incrementAndGet();
            return super.save(key, content);
        }

        @Override
        public CompletableFuture<Void> move(final Key source, final Key destination) {
            this.count.incrementAndGet();
            return super.move(source, destination);
        }

        @Override
        public CompletableFuture<Long> size(final Key key) {
            this.count.incrementAndGet();
            return super.size(key);
        }

        @Override
        public CompletableFuture<Content> value(final Key key) {
            this.count.incrementAndGet();
            return super.value(key);
        }

        @Override
        public CompletableFuture<Void> delete(final Key key) {
            this.count.incrementAndGet();
            return super.delete(key);
        }

        @Override
        public CompletableFuture<? extends Meta> metadata(final Key key) {
            this.count.incrementAndGet();
            return super.metadata(key);
        }

    }

    /**
     * A body read as it streams: its size, its SHA-256, how it ended.
     *
     * @since 2.2.21
     */
    static final class Received implements Subscriber<ByteBuffer> {

        /**
         * Digest.
         */
        private final MessageDigest digest;

        /**
         * Bytes received.
         */
        private final AtomicLong count = new AtomicLong();

        /**
         * Run on the first chunk.
         */
        private final Runnable first;

        /**
         * Completes when the body ends.
         */
        private final CompletableFuture<Received> done = new CompletableFuture<>();

        /**
         * Failure of the body.
         */
        private volatile Throwable failure;

        /**
         * Whether a chunk came.
         */
        private volatile boolean started;

        /**
         * Hex of the digest, once the body ended.
         */
        private volatile String sum;

        private Received(final Runnable first) {
            this.first = first;
            try {
                this.digest = MessageDigest.getInstance("SHA-256");
            } catch (final NoSuchAlgorithmException err) {
                throw new IllegalStateException(err);
            }
        }

        static CompletableFuture<Received> of(final Publisher<ByteBuffer> body) {
            return Received.of(body, () -> { });
        }

        static CompletableFuture<Received> of(
            final Publisher<ByteBuffer> body, final Runnable first
        ) {
            final Received res = new Received(first);
            body.subscribe(res);
            return res.done;
        }

        long size() {
            return this.count.get();
        }

        String hex() {
            return this.sum;
        }

        Optional<Throwable> error() {
            return Optional.ofNullable(this.failure);
        }

        @Override
        public void onSubscribe(final Subscription subscription) {
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(final ByteBuffer buf) {
            if (!this.started) {
                this.started = true;
                this.first.run();
            }
            this.count.addAndGet(buf.remaining());
            this.digest.update(buf.duplicate());
        }

        @Override
        public void onError(final Throwable err) {
            this.failure = err;
            this.sum = HexFormat.of().formatHex(this.digest.digest());
            this.done.complete(this);
        }

        @Override
        public void onComplete() {
            this.sum = HexFormat.of().formatHex(this.digest.digest());
            this.done.complete(this);
        }
    }
}

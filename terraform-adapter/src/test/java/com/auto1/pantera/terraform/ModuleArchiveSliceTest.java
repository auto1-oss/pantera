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
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ArtifactEvent;
import io.reactivex.BackpressureStrategy;
import io.reactivex.Flowable;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Test for {@link ModuleArchiveSlice}, through the routes of
 * {@link TerraformProxySlice}: the archive of a module version is the one
 * fetched first from codeload, without its top directory.
 *
 * @since 2.2.21
 */
@SuppressWarnings({"PMD.TooManyMethods", "PMD.AvoidDuplicateLiterals"})
@Timeout(value = 120, unit = TimeUnit.SECONDS)
final class ModuleArchiveSliceTest {

    /**
     * Archive path.
     */
    private static final String PATH = "/modules/example/net/aws/1.0.0.tar.gz";

    /**
     * Directory of the storage.
     */
    @TempDir
    Path dir;

    @Test
    void archiveStoredWithoutTopDir() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new FileStorage(this.dir));
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        final Tgz.Read read = Tgz.read(res.body());
        MatcherAssert.assertThat(
            "the top directory is gone",
            read.names(),
            new IsEqual<>(
                List.of(
                    "file main.tf", "dir modules/", "dir modules/vpc/", "file modules/vpc/main.tf"
                )
            )
        );
        MatcherAssert.assertThat(
            "the module's code", read.text("modules/vpc/main.tf"), new IsEqual<>("vpc code\n")
        );
        fix.awaitStored();
        MatcherAssert.assertThat(
            "what was served is stored",
            Arrays.equals(fix.stored().orElseThrow(), res.body()), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "fetched once from codeload", fix.hosts.count(ModuleFixture.ARCHIVE),
            new IsEqual<>(1L)
        );
        final ArtifactEvent event = fix.awaitEvent();
        MatcherAssert.assertThat(
            "one row for the version",
            String.join(
                " ", event.repoType(), event.repoName(), event.artifactName(),
                event.artifactVersion(), String.valueOf(event.size()), event.pathPrefix()
            ),
            new IsEqual<>(
                String.format(
                    "terraform-proxy tf example/net/aws 1.0.0 %d modules/example/net/aws",
                    res.body().length
                )
            )
        );
        MatcherAssert.assertThat(
            "the release date cooldown judged",
            event.releaseDate(),
            new IsEqual<>(Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(30)).toEpochMilli()))
        );
        MatcherAssert.assertThat(
            "the sum of the stored archive",
            event.checksum(),
            new IsEqual<>(
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(res.body()))
            )
        );
        fix.archive = () -> ModuleFixture.tgz(
            new Tgz().dir(ModuleFixture.TOP).file(ModuleFixture.TOP + "main.tf", "moved tag\n")
                .bytes()
        );
        fix.window = Duration.ZERO;
        final int registry = fix.hosts.asked().size();
        final ModuleFixture.Answer again = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat(
            "a moved tag does not change what is served",
            Arrays.equals(again.body(), res.body()), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and nothing is asked upstream for it",
            fix.hosts.asked().size(), new IsEqual<>(registry)
        );
        MatcherAssert.assertThat("one event", fix.events.size(), new IsEqual<>(1));
    }

    @Test
    void replayStoresNothing() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        final ModuleFixture.Answer res =
            fix.ask(ModuleArchiveSliceTest.PATH, ModuleFixture.replay());
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "as a client would get it",
            Tgz.read(res.body()).names().get(0), new IsEqual<>("file main.tf")
        );
        // The body has ended, and a replay is served without a cache writer:
        // nothing can be stored after this point.
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void laterWriterNeverOverwritesACommittedArchive() throws Exception {
        final GatedStorage gated = new GatedStorage(new InMemoryStorage(), ModuleFixture.KEY);
        final ModuleFixture fix = new ModuleFixture(gated);
        gated.holdChecks(true);
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        final GatedStorage.Held<?> check = gated.next("the commit asks whether the key is taken");
        // Another writer stored its copy first: one whose slot was freed by
        // its claim or its timeout, or another node.
        final byte[] earlier = "an archive stored first".getBytes(StandardCharsets.UTF_8);
        gated.holdChecks(false);
        gated.save(ModuleFixture.KEY, new Content.From(earlier)).join();
        check.pass();
        MatcherAssert.assertThat(
            "the client has its own checked copy",
            Tgz.read(res.body()).names().get(0), new IsEqual<>("file main.tf")
        );
        MatcherAssert.assertThat(
            "the copy stored first stays",
            fix.stored().map(bytes -> new String(bytes, StandardCharsets.UTF_8)),
            new IsEqual<>(Optional.of("an archive stored first"))
        );
        MatcherAssert.assertThat(
            "this writer saved nothing", fix.storage.saves(ModuleFixture.KEY), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("and queued no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void slotWinnerReadsStorageAgain() throws Exception {
        final GatedStorage gated = new GatedStorage(new InMemoryStorage(), ModuleFixture.KEY)
            .holdValues(true);
        final ModuleFixture fix = new ModuleFixture(gated);
        final CompletableFuture<Response> res = fix.slice().response(
            new RequestLine(RqMethod.GET, ModuleArchiveSliceTest.PATH),
            fix.headers(RequestReasons.instance().open(), Headers.EMPTY), Content.EMPTY
        );
        final GatedStorage.Held<?> read = gated.next("the cache is read");
        // The archive is stored after that read, before the writer's slot is
        // taken.
        final byte[] earlier = "an archive stored first".getBytes(StandardCharsets.UTF_8);
        gated.save(ModuleFixture.KEY, new Content.From(earlier)).join();
        read.fail(new ValueNotFoundException(ModuleFixture.KEY));
        gated.next("the writer's slot is taken, then the cache is read again").pass();
        gated.holdValues(false);
        final Response got = res.get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the stored copy is served",
            new String(got.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new IsEqual<>("an archive stored first")
        );
        MatcherAssert.assertThat(
            "codeload is not asked", fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat(
            "nothing saved", fix.storage.saves(ModuleFixture.KEY), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void blockedVersionNotFetched() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(2)));
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("403", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "codeload is not asked", fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
    }

    @Test
    void failedCooldownFetchesNothing() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.cooldown.breakDown();
        MatcherAssert.assertThat(
            "refused", fix.ask(ModuleArchiveSliceTest.PATH).status(),
            new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "codeload is not asked", fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
    }

    @Test
    void uncheckedCooldownFetchesNothing() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.cooldown.openBreaker();
        MatcherAssert.assertThat(
            "refused", fix.ask(ModuleArchiveSliceTest.PATH).status(),
            new IsEqual<>(RsStatus.FORBIDDEN)
        );
        MatcherAssert.assertThat(
            "codeload is not asked", fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
    }

    @Test
    void storedArchiveServedWithoutCooldown() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        fix.cooldown.breakDown();
        fix.window = Duration.ZERO;
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "the stored bytes", Arrays.equals(res.body(), new byte[] {1, 2, 3}),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "nobody is asked", fix.hosts.asked().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void storedArchiveWithCooldownOffAsksNobodyAndReadsOnce() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.window = Duration.ZERO;
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(2)));
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        fix.storage.reset();
        MatcherAssert.assertThat(
            "served", fix.ask(ModuleArchiveSliceTest.PATH).status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat("one storage read", fix.storage.calls(), new IsEqual<>(1));
        MatcherAssert.assertThat(
            "nobody is asked", fix.hosts.asked().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void storedArchiveRefusedWhenItsVersionIsInsideTheWindowNow() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(2)));
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("cooldown_active"))
        );
        MatcherAssert.assertThat(
            "cooldown marker", res.header("X-Pantera-Cooldown"),
            new IsEqual<>(Optional.of("blocked"))
        );
        MatcherAssert.assertThat(
            "the stored archive stays",
            fix.storage.origin().exists(ModuleFixture.KEY).join(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "the archive is not fetched", fix.hosts.count(ModuleFixture.ARCHIVE),
            new IsEqual<>(0L)
        );
    }

    @Test
    void storedArchiveOfUndatedVersionServed() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.empty();
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        MatcherAssert.assertThat(
            "no date: allowed",
            fix.ask(ModuleArchiveSliceTest.PATH).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void storedArchiveServedWhenCooldownCannotCheck() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.released = Optional.of(ModuleFixture.NOW.minus(Duration.ofDays(2)));
        fix.cooldown.openBreaker();
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        MatcherAssert.assertThat(
            "an unchecked verdict serves a stored archive",
            fix.ask(ModuleArchiveSliceTest.PATH).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void storedArchiveServedWhenRegistryDatesAreDown() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.v2Down = true;
        fix.storage.origin().save(ModuleFixture.KEY, new Content.From(new byte[] {1, 2, 3}))
            .join();
        MatcherAssert.assertThat(
            "dates that cannot be had serve a stored archive",
            fix.ask(ModuleArchiveSliceTest.PATH).status(), new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void invalidArchive502() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.archive = () -> ModuleFixture.tgz(
            new Tgz().dir("one/").file("one/main.tf", "x").dir("two/").file("two/main.tf", "y")
                .bytes()
        );
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("502", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("module_archive_invalid"))
        );
        // Refused before the answer was made: no cache writer was started.
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void refusalMidStreamStoresNothing() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new FileStorage(this.dir));
        fix.archive = () -> ModuleFixture.tgz(
            new Tgz().dir(ModuleFixture.TOP)
                .file(ModuleFixture.TOP + "big.bin", Tgz.noise(5L, 3 * 1024 * 1024))
                .special(ModuleFixture.TOP + "pipe", TarConstants.LF_FIFO)
                .bytes()
        );
        final String slot = RequestReasons.instance().open();
        final Response res = fix.response(
            ModuleArchiveSliceTest.PATH, fix.headers(slot, Headers.EMPTY)
        );
        MatcherAssert.assertThat("the head went out", res.status(), new IsEqual<>(RsStatus.OK));
        final ProviderPackageSliceTest.Received got =
            ProviderPackageSliceTest.Received.of(res.body()).get(60, TimeUnit.SECONDS);
        MatcherAssert.assertThat("the body fails", got.error().isPresent(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "why", RequestReasons.instance().close(slot),
            new IsEqual<>(Optional.of("module_archive_invalid"))
        );
        // The cache writer sees the failure before the client does (its
        // error hook is upstream of the client's subscriber) and drops its
        // temp file; it commits only on a body that ended whole.
        MatcherAssert.assertThat("nothing stored", fix.stored(), new IsEqual<>(Optional.empty()));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void codeloadNotAllowed502() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.allowed = Set.of("github.com");
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("502", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("download_host_not_allowed"))
        );
        MatcherAssert.assertThat(
            "codeload is not asked", fix.hosts.count(ModuleFixture.ARCHIVE), new IsEqual<>(0L)
        );
    }

    @Test
    void nonGitHubSource502() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.location = "https://archives.example.com/net-1.0.0.tar.gz";
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("502", res.status(), new IsEqual<>(RsStatus.BAD_GATEWAY));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("module_source_unsupported"))
        );
        MatcherAssert.assertThat(
            "only the registry was asked",
            fix.hosts.asked().stream()
                .allMatch(url -> url.startsWith("https://registry.example.com/")),
            new IsEqual<>(true)
        );
    }

    @Test
    void codeloadMissIs404() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        fix.archive = () -> ResponseBuilder.notFound().build();
        final ModuleFixture.Answer res = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat("404", res.status(), new IsEqual<>(RsStatus.NOT_FOUND));
        MatcherAssert.assertThat(
            "why", res.reason(), new IsEqual<>(Optional.of("upstream_status_404"))
        );
    }

    @Test
    void namesInAnyCaseShareTheKey() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        MatcherAssert.assertThat(
            "served", fix.ask("/modules/Example/NET/aws/1.0.0.tar.gz").status(),
            new IsEqual<>(RsStatus.OK)
        );
        fix.awaitStored();
        MatcherAssert.assertThat(
            "under the lower-case key", fix.stored().isPresent(), new IsEqual<>(true)
        );
    }

    @Test
    void concurrentRequestHandsOnItsOwnCopy() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new InMemoryStorage());
        final byte[] tgz = ModuleFixture.repository().bytes();
        final CompletableFuture<Void> release = new CompletableFuture<>();
        fix.archive = () -> ResponseBuilder.ok().body(
            new Content.From(
                Flowable.just(ByteBuffer.wrap(tgz, 0, 10)).concatWith(
                    Flowable.create(
                        emitter -> release.thenRun(
                            () -> {
                                emitter.onNext(ByteBuffer.wrap(tgz, 10, tgz.length - 10));
                                emitter.onComplete();
                            }
                        ),
                        BackpressureStrategy.BUFFER
                    )
                )
            )
        ).build();
        final CompletableFuture<Response> first = fix.slice().response(
            new RequestLine(RqMethod.GET, ModuleArchiveSliceTest.PATH),
            fix.headers(RequestReasons.instance().open(), Headers.EMPTY), Content.EMPTY
        );
        for (int tick = 0; tick < 500 && fix.hosts.count(ModuleFixture.ARCHIVE) == 0; ++tick) {
            Thread.sleep(10L);
        }
        fix.archive = () -> ModuleFixture.tgz(tgz);
        final ModuleFixture.Answer second = fix.ask(ModuleArchiveSliceTest.PATH);
        MatcherAssert.assertThat(
            "the second request is served while the first waits",
            second.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "and stores nothing", fix.stored(), new IsEqual<>(Optional.empty())
        );
        release.complete(null);
        final Response res = first.get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the first is served", res.status(), new IsEqual<>(RsStatus.OK)
        );
        res.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        fix.awaitStored();
        MatcherAssert.assertThat(
            "and stores the archive once",
            fix.storage.saves(ModuleFixture.KEY), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "one event", fix.awaitEvent().artifactVersion(), new IsEqual<>("1.0.0")
        );
        MatcherAssert.assertThat(
            "under the archive's path",
            fix.storage.origin().exists(new Key.From("modules/example/net/aws/1.0.0.tar.gz"))
                .join(),
            new IsEqual<>(true)
        );
    }
}

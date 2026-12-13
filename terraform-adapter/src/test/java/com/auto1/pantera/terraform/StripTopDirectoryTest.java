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

import io.reactivex.Flowable;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsInstanceOf;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Test for {@link StripTopDirectory}.
 *
 * @since 2.2.21
 */
@SuppressWarnings("PMD.TooManyMethods")
@Timeout(value = 60, unit = TimeUnit.SECONDS)
final class StripTopDirectoryTest {

    /**
     * Top directory GitHub names after the repository and the commit.
     */
    private static final String TOP = "terraform-example-net-0123abc/";

    @Test
    void topDirectoryRemoved() throws Exception {
        final byte[] tgz = new Tgz()
            .pax("0123abc0123abc0123abc0123abc0123abc0123a")
            .dir(TOP)
            .file(TOP + "main.tf", "resource \"null_resource\" \"x\" {}\n")
            .dir(TOP + "modules/")
            .dir(TOP + "modules/vpc/")
            .file(TOP + "modules/vpc/main.tf", "variable \"cidr\" {}\n")
            .symlink(TOP + "modules/vpc/shared.tf", "../../main.tf")
            .bytes();
        final StripTopDirectory strip = new StripTopDirectory(StripTopDirectoryTest.chunked(tgz));
        final byte[] out = StripTopDirectoryTest.collect(strip);
        final Tgz.Read read = Tgz.read(out);
        MatcherAssert.assertThat(
            "the first path component is gone, and so are the top directory and the PAX header",
            read.names(),
            new IsEqual<>(
                List.of(
                    "file main.tf",
                    "dir modules/",
                    "dir modules/vpc/",
                    "file modules/vpc/main.tf",
                    "link modules/vpc/shared.tf -> ../../main.tf"
                )
            )
        );
        MatcherAssert.assertThat(
            "files keep their bytes",
            read.text("modules/vpc/main.tf"), new IsEqual<>("variable \"cidr\" {}\n")
        );
        MatcherAssert.assertThat(
            "the top directory GitHub named after the commit",
            strip.top(), new IsEqual<>("terraform-example-net-0123abc")
        );
        MatcherAssert.assertThat(
            "the size of what was produced", strip.size(), new IsEqual<>((long) out.length)
        );
        MatcherAssert.assertThat(
            "and its SHA-256",
            strip.sha256(),
            new IsEqual<>(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(out)))
        );
    }

    @Test
    void largeArchiveStreamsInChunks() throws Exception {
        final byte[] big = Tgz.noise(7L, 3 * 1024 * 1024);
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "big.bin", big)
            .file(TOP + "small.tf", "x").bytes();
        final List<ByteBuffer> chunks = new StripTopDirectory(StripTopDirectoryTest.chunked(tgz))
            .start().get(30, TimeUnit.SECONDS).toList().blockingGet();
        MatcherAssert.assertThat(
            "the output comes in several chunks", chunks.size() > 2, new IsEqual<>(true)
        );
        final Tgz.Read read = Tgz.read(StripTopDirectoryTest.join(chunks));
        MatcherAssert.assertThat(
            "the large file is whole", Arrays.equals(read.files().get("big.bin"), big),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("so is the small one", read.text("small.tf"), new IsEqual<>("x"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "../evil.tf|has a '..' segment",
        "a/../../evil.tf|has a '..' segment",
        "a/b/../../../evil.tf|has a '..' segment",
        "/etc/evil.tf|is absolute",
        "a\\..\\..\\evil.tf|has a backslash",
        "..|has a '..' segment",
        "a/.../evil.tf|ambiguous segment",
        "a/.. /evil.tf|ambiguous segment"
    })
    void zipSlipRefused(final String name, final String why) {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "main.tf", "x")
            .file(TOP + name, "evil").bytes();
        StripTopDirectoryTest.refused(tgz, why);
    }

    @Test
    void absoluteNameRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().file("/etc/evil.tf", "evil").bytes(), "is absolute"
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "../../evil.tf|points outside the archive",
        "../../../evil.tf|points outside the archive",
        "/etc/passwd|points at",
        "\\etc\\passwd|points at",
        "..\\..\\evil.tf|points at",
        "a/../../../evil.tf|points outside the archive",
        "C:/evil.tf|points at",
        "'..../evil.tf'|ambiguous segment"
    })
    void escapingSymlinkRefused(final String target, final String why) {
        final byte[] tgz = new Tgz().dir(TOP).dir(TOP + "modules/")
            .symlink(TOP + "modules/link.tf", target).bytes();
        StripTopDirectoryTest.refused(tgz, why);
    }

    @Test
    void emptySymlinkRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).symlink(TOP + "link.tf", "").bytes(), "points at"
        );
    }

    @Test
    @Timeout(value = 60, unit = TimeUnit.SECONDS)
    void errorWhileStreamingEndsTheBody() throws Exception {
        final byte[] tgz = new Tgz().dir(TOP)
            .file(TOP + "big.bin", Tgz.noise(29L, 3 * 1024 * 1024)).bytes();
        final java.util.concurrent.atomic.AtomicBoolean cancelled =
            new java.util.concurrent.atomic.AtomicBoolean();
        final int slice = 8192;
        final org.reactivestreams.Publisher<ByteBuffer> upstream = subscriber -> subscriber.onSubscribe(
            new org.reactivestreams.Subscription() {
                private int sent;

                @Override
                public void request(final long count) {
                    if (this.sent * slice >= 2 * 1024 * 1024) {
                        throw new OutOfMemoryError("injected");
                    }
                    final int from = this.sent * slice;
                    this.sent += 1;
                    subscriber.onNext(ByteBuffer.wrap(tgz, from, Math.min(slice, tgz.length - from)));
                }

                @Override
                public void cancel() {
                    cancelled.set(true);
                }
            }
        );
        final io.reactivex.Flowable<ByteBuffer> body = new StripTopDirectory(upstream).start()
            .get(30, TimeUnit.SECONDS);
        final Throwable err = body.ignoreElements().blockingGet();
        MatcherAssert.assertThat(
            "the body ends with the Error, not never", err instanceof OutOfMemoryError,
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and the upstream body is cancelled", cancelled.get(), new IsEqual<>(true)
        );
    }

    @Test
    void symlinkThroughSymlinkRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "here", ".")
                .symlink(TOP + "up", "here/..")
                .bytes(),
            "through another link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "up", "here/..")
                .symlink(TOP + "here", ".")
                .bytes(),
            "through another link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "here", ".")
                .symlink(TOP + "here/up", "..")
                .bytes(),
            "is written through the link"
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "d=.;d/e=.;y=e/..|is written through the link",
        "d=.;y=e/..;d/e=.|is written through the link",
        "d/e=.;d=.;y=e/..|takes the place of a directory",
        "d/e=.;y=e/..;d=.|takes the place of a directory",
        "y=e/..;d=.;d/e=.|is written through the link",
        "y=e/..;d/e=.;d=.|takes the place of a directory",
        "d=sub;d/e=.;x=sub/e/../..|is written through the link",
        "d=.;D/E=.;y=e/..|is written through the link"
    })
    void linkWrittenThroughALinkRefused(final String links, final String why) {
        // A link written through another link lands somewhere else on disk:
        // with d -> . the link d/e is e, and y -> e/.. leaves the archive.
        final Tgz tgz = new Tgz().dir(TOP);
        for (final String link : links.split(";")) {
            final String[] parts = link.split("=", 2);
            tgz.symlink(TOP + parts[0], parts[1]);
        }
        StripTopDirectoryTest.refused(tgz.bytes(), why);
    }

    @Test
    void entryUnderASymlinkRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).dir(TOP + "sub/").symlink(TOP + "d", "sub")
                .file(TOP + "d/x", "x").bytes(),
            "is written through the link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).dir(TOP + "sub/").symlink(TOP + "d", "sub")
                .dir(TOP + "D/x/").bytes(),
            "is written through the link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).dir(TOP + "sub/").file(TOP + "d/x", "x")
                .symlink(TOP + "d", "sub").bytes(),
            "takes the place of a directory"
        );
    }

    @Test
    void emptyDirectoryReplacedByALinkKept() throws Exception {
        MatcherAssert.assertThat(
            Tgz.read(
                StripTopDirectoryTest.collect(
                    new StripTopDirectory(
                        StripTopDirectoryTest.chunked(
                            new Tgz().dir(TOP).dir(TOP + "d/").symlink(TOP + "d", ".").bytes()
                        )
                    )
                )
            ).names(),
            new IsEqual<>(List.of("dir d/", "link d -> ."))
        );
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void errorStillCancelsTheUpstream(final boolean fatal) {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "main.tf", "x").bytes();
        final java.util.concurrent.atomic.AtomicBoolean cancelled =
            new java.util.concurrent.atomic.AtomicBoolean();
        final org.reactivestreams.Publisher<ByteBuffer> upstream = subscriber -> subscriber.onSubscribe(
            new org.reactivestreams.Subscription() {
                private int asked;

                @Override
                public void request(final long count) {
                    this.asked += 1;
                    if (this.asked == 1) {
                        subscriber.onNext(ByteBuffer.wrap(tgz, 0, 20));
                    } else if (fatal) {
                        throw new OutOfMemoryError("injected");
                    } else {
                        throw new AssertionError("an Error, not an exception");
                    }
                }

                @Override
                public void cancel() {
                    cancelled.set(true);
                }
            }
        );
        final Exception err = Assertions.assertThrows(
            Exception.class,
            () -> new StripTopDirectory(upstream).start().get(30, TimeUnit.SECONDS)
        );
        MatcherAssert.assertThat(
            "the Error is passed on", err.getCause() instanceof Error, new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "and the upstream body is cancelled first", cancelled.get(), new IsEqual<>(true)
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "D|d",
        "d|D",
        "d.|d",
        "'d '|d",
        "caf\u00e9|cafe\u0301",
        "STRA\u00dfE|strasse"
    })
    void symlinkThroughFoldedNameRefused(final String link, final String walked) {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + link, ".")
                .symlink(TOP + "e", walked + "/..")
                .bytes(),
            "through another link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "e", walked + "/..")
                .symlink(TOP + link, ".")
                .bytes(),
            "through another link"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "terraform-example-net-0123abc/main.tf",
        "../evil.tf",
        "terraform-example-net-0123abc/link"
    })
    void hardLinkRefused(final String target) {
        // git archive writes no hard links: none is read.
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x").symlink(TOP + "link", "main.tf")
                .hardlink(TOP + "copy.tf", target).bytes(),
            "of type '1'"
        );
    }

    @Test
    void twoTopDirectoriesRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir("one/").file("one/main.tf", "x").dir("two/").file("two/main.tf", "y")
                .bytes(),
            "more than one top directory"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x").file("README.md", "y").bytes(),
            "more than one top directory"
        );
        StripTopDirectoryTest.refused(
            new Tgz().file("main.tf", "x").bytes(), "no top directory"
        );
        StripTopDirectoryTest.refused(new Tgz().bytes(), "it has no entry");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "51|of type '3'",
        "52|of type '4'",
        "54|of type '6'",
        "55|of type '7'"
    })
    void deviceEntryRefused(final int flag, final String why) {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x").special(TOP + "dev", (byte) flag)
                .bytes(),
            why
        );
    }

    @Test
    void archiveBombRefused() {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "zeros.bin", new byte[4 * 1024 * 1024])
            .bytes();
        MatcherAssert.assertThat(
            "the archive is small", tgz.length < 64 * 1024, new IsEqual<>(true)
        );
        StripTopDirectoryTest.refused(
            new StripTopDirectory(Flowable.just(ByteBuffer.wrap(tgz)), 1024 * 1024, 100),
            "larger than 1 MiB uncompressed"
        );
        final Tgz many = new Tgz().dir(TOP);
        for (int idx = 0; idx < 11; ++idx) {
            many.file(TOP + "f" + idx + ".tf", "x");
        }
        StripTopDirectoryTest.refused(
            new StripTopDirectory(
                Flowable.just(ByteBuffer.wrap(many.bytes())), 1024 * 1024, 10
            ),
            "more than 10 entries"
        );
    }

    @Test
    void oversizedPaxHeaderRefused() {
        final String target = "a/".repeat(1024 * 1024) + "main.tf";
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x")
                .records("linkpath", target).symlink(TOP + "link.tf", "main.tf").bytes(),
            "a tar header of type 'x' holds"
        );
    }

    @Test
    void oversizedGnuLongNameRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).longName(TOP + "abcdefgh/".repeat(233_017) + "main.tf")
                .file(TOP + "main.tf", "x").bytes(),
            "of type 'L'"
        );
    }

    @Test
    void longNamesUnderTheCapKept() throws Exception {
        final String deep = "a/".repeat(200) + "main.tf";
        final String target = "../" + "a/".repeat(199) + "main.tf";
        for (final Tgz tgz : List.of(new Tgz())) {
            final Tgz.Read read = Tgz.read(
                StripTopDirectoryTest.collect(
                    new StripTopDirectory(
                        StripTopDirectoryTest.chunked(
                            tgz.dir(TOP).file(TOP + deep, "x").symlink(TOP + "a/link.tf", target)
                                .bytes()
                        )
                    )
                )
            );
            MatcherAssert.assertThat(
                "a long name and a long link pass",
                read.names(),
                new IsEqual<>(List.of("file " + deep, "link a/link.tf -> " + target))
            );
        }
    }

    @Test
    void gnuLongNamesRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().gnu().dir(TOP).file(TOP + "a/".repeat(200) + "main.tf", "x").bytes(),
            "of type 'L'"
        );
    }

    @Test
    void paxSizeRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).paxed(TOP + "main.tf", "x", "size", "1").bytes(),
            "the key size"
        );
    }

    @Test
    void notAnArchiveRefused() {
        StripTopDirectoryTest.refused(
            "<html>rate limited</html>".getBytes(StandardCharsets.US_ASCII), "it has no entry"
        );
        StripTopDirectoryTest.refused(
            ("<html>" + "rate limited ".repeat(100) + "</html>").getBytes(StandardCharsets.US_ASCII),
            "cannot be read"
        );
    }

    @Test
    void truncatedArchiveFails() {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "big.bin", Tgz.noise(3L, 512 * 1024))
            .bytes();
        final Exception err = Assertions.assertThrows(
            Exception.class,
            () -> StripTopDirectoryTest.collect(
                new StripTopDirectory(
                    StripTopDirectoryTest.chunked(Arrays.copyOf(tgz, tgz.length - 100))
                )
            )
        );
        MatcherAssert.assertThat(
            "a read failure", StripTopDirectoryTest.cause(err, IOException.class).isPresent(),
            new IsEqual<>(true)
        );
    }

    @Test
    void upstreamFailureFails() {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "main.tf", "x").bytes();
        final Exception err = Assertions.assertThrows(
            Exception.class,
            () -> StripTopDirectoryTest.collect(
                new StripTopDirectory(
                    Flowable.just(ByteBuffer.wrap(tgz, 0, 20))
                        .concatWith(Flowable.error(new IOException("connection reset")))
                )
            )
        );
        final List<String> messages = new ArrayList<>(0);
        for (Throwable cur = err; cur != null; cur = cur.getCause()) {
            messages.add(String.valueOf(cur.getMessage()));
        }
        MatcherAssert.assertThat(
            "the upstream's failure", messages.contains("connection reset"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "which is no refusal of the archive",
            StripTopDirectoryTest.cause(err, StripTopDirectory.Refused.class).isPresent(),
            new IsEqual<>(false)
        );
    }

    @Test
    void refusalAfterTheFirstChunkLeavesNoCompleteArchive() throws Exception {
        final byte[] tgz = new Tgz().dir(TOP)
            .file(TOP + "big.bin", Tgz.noise(11L, 3 * 1024 * 1024))
            .special(TOP + "pipe", TarConstants.LF_FIFO)
            .bytes();
        final Flowable<ByteBuffer> body = new StripTopDirectory(StripTopDirectoryTest.chunked(tgz))
            .start().get(30, TimeUnit.SECONDS);
        final ByteArrayOutputStream got = new ByteArrayOutputStream();
        final Throwable err = body.doOnNext(
            buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.duplicate().get(bytes);
                got.write(bytes);
            }
        ).ignoreElements().blockingGet();
        MatcherAssert.assertThat(
            "the refusal comes after bytes went out", got.size() > 0, new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "it is the refusal", err, new IsInstanceOf(StripTopDirectory.Refused.class)
        );
        Assertions.assertThrows(
            IOException.class,
            () -> {
                try (InputStream in = new GZIPInputStream(
                    new ByteArrayInputStream(got.toByteArray())
                )) {
                    in.transferTo(java.io.OutputStream.nullOutputStream());
                }
            },
            "what went out is not a whole gzip stream"
        );
    }

    @Test
    void linkChainRefusedBeforeItsHeaderGoesOut() throws Exception {
        final byte[] tgz = new Tgz().dir(TOP)
            .file(TOP + "first.bin", Tgz.noise(19L, 2 * 1024 * 1024))
            .symlink(TOP + "here", ".")
            .symlink(TOP + "up", "here/..")
            .file(TOP + "second.bin", Tgz.noise(23L, 2 * 1024 * 1024))
            .bytes();
        final Flowable<ByteBuffer> body = new StripTopDirectory(StripTopDirectoryTest.chunked(tgz))
            .start().get(30, TimeUnit.SECONDS);
        final ByteArrayOutputStream got = new ByteArrayOutputStream();
        final Throwable err = body.doOnNext(
            buf -> {
                final byte[] bytes = new byte[buf.remaining()];
                buf.duplicate().get(bytes);
                got.write(bytes);
            }
        ).ignoreElements().blockingGet();
        MatcherAssert.assertThat(
            "refused after the first megabyte went out", got.size() > 1024 * 1024,
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "for the chain", String.valueOf(err == null ? null : err.getMessage()),
            new StringContains("through another link")
        );
        final String plain = new String(
            StripTopDirectoryTest.inflated(got.toByteArray()), StandardCharsets.ISO_8859_1
        );
        MatcherAssert.assertThat(
            "the header of the refused link never went out",
            plain.contains("here/.."), new IsEqual<>(false)
        );
    }

    /**
     * What a gzip stream that was broken off holds.
     *
     * @param gzip Start of a gzip stream
     * @return The bytes it inflates to
     * @throws IOException When it is not gzip at all
     */
    private static byte[] inflated(final byte[] gzip) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = new GZIPInputStream(new ByteArrayInputStream(gzip))) {
            final byte[] buf = new byte[8192];
            for (int read = in.read(buf); read >= 0; read = in.read(buf)) {
                out.write(buf, 0, read);
            }
        } catch (final java.io.EOFException broken) {
            // The stream was broken off: what came before it is kept.
        }
        return out.toByteArray();
    }

    /**
     * Assert that an archive is refused for the reason expected.
     *
     * @param tgz Archive
     * @param why Part of the refusal's message
     */
    private static void refused(final byte[] tgz, final String why) {
        StripTopDirectoryTest.refused(
            new StripTopDirectory(StripTopDirectoryTest.chunked(tgz)), why
        );
    }

    /**
     * Assert that a re-pack is refused for the reason expected.
     *
     * @param strip Re-pack
     * @param why Part of the refusal's message
     */
    private static void refused(final StripTopDirectory strip, final String why) {
        final Exception err = Assertions.assertThrows(
            Exception.class, () -> StripTopDirectoryTest.collect(strip), why
        );
        MatcherAssert.assertThat(
            "refused: " + why,
            StripTopDirectoryTest.cause(err, StripTopDirectory.Refused.class)
                .map(Throwable::getMessage).orElse("not refused: " + err),
            new StringContains(why)
        );
    }

    /**
     * The output of a re-pack.
     *
     * @param strip Re-pack
     * @return Bytes
     * @throws Exception When it fails
     */
    private static byte[] collect(final StripTopDirectory strip) throws Exception {
        try {
            return StripTopDirectoryTest.join(
                strip.start().thenApply(body -> body.toList().blockingGet())
                    .get(30, TimeUnit.SECONDS)
            );
        } catch (final CompletionException err) {
            throw (Exception) err.getCause();
        }
    }

    private static byte[] join(final List<ByteBuffer> chunks) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final ByteBuffer buf : chunks) {
            final byte[] bytes = new byte[buf.remaining()];
            buf.duplicate().get(bytes);
            out.write(bytes, 0, bytes.length);
        }
        return out.toByteArray();
    }

    /**
     * Bytes in chunks of 8 KiB, as an HTTP client hands them on.
     *
     * @param bytes Bytes
     * @return Publisher
     */
    private static Flowable<ByteBuffer> chunked(final byte[] bytes) {
        final List<ByteBuffer> chunks = new ArrayList<>(0);
        for (int pos = 0; pos < bytes.length; pos += 8192) {
            chunks.add(ByteBuffer.wrap(bytes, pos, Math.min(8192, bytes.length - pos)));
        }
        return Flowable.fromIterable(chunks).map(ByteBuffer::slice);
    }

    /**
     * A cause of a type in a failure's chain.
     *
     * @param err Failure
     * @param type Type
     * @param <T> Type
     * @return The cause, if any
     */
    private static <T extends Throwable> Optional<T> cause(
        final Throwable err, final Class<T> type
    ) {
        Optional<T> res = Optional.empty();
        for (Throwable cur = err; cur != null && res.isEmpty(); cur = cur.getCause()) {
            if (type.isInstance(cur)) {
                res = Optional.of(type.cast(cur));
            }
        }
        return res;
    }
}

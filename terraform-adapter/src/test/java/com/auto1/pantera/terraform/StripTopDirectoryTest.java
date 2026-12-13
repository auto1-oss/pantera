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
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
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
            .hardlink(TOP + "copy.tf", TOP + "main.tf")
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
                    "link modules/vpc/shared.tf -> ../../main.tf",
                    "hard copy.tf -> main.tf"
                )
            )
        );
        MatcherAssert.assertThat(
            "files keep their bytes",
            read.text("modules/vpc/main.tf"), new IsEqual<>("variable \"cidr\" {}\n")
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
    @ValueSource(strings = {
        "../evil.tf",
        "a/../../evil.tf",
        "a/b/../../../evil.tf",
        "/etc/evil.tf",
        "a\\..\\..\\evil.tf",
        ".."
    })
    void zipSlipRefused(final String name) {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "main.tf", "x")
            .file(TOP + name, "evil").bytes();
        StripTopDirectoryTest.refused(tgz, name);
    }

    @Test
    void absoluteNameRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().file("/etc/evil.tf", "evil").bytes(), "an absolute first entry"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "../../evil.tf",
        "../../../evil.tf",
        "/etc/passwd",
        "\\etc\\passwd",
        "..\\..\\evil.tf",
        "a/../../../evil.tf",
        ""
    })
    void escapingSymlinkRefused(final String target) {
        final byte[] tgz = new Tgz().dir(TOP).dir(TOP + "modules/")
            .symlink(TOP + "modules/link.tf", target).bytes();
        StripTopDirectoryTest.refused(tgz, target);
    }

    @Test
    void symlinkThroughSymlinkRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "here", ".")
                .symlink(TOP + "up", "here/..")
                .bytes(),
            "a link whose target leaves through another link"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "up", "here/..")
                .symlink(TOP + "here", ".")
                .bytes(),
            "the same, the links in the other order"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP)
                .symlink(TOP + "here", ".")
                .symlink(TOP + "here/up", "..")
                .bytes(),
            "a link that sits below another link"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "../evil.tf",
        "other/evil.tf",
        "/etc/passwd",
        TOP + "../evil.tf",
        TOP + "link"
    })
    void escapingHardlinkRefused(final String target) {
        final byte[] tgz = new Tgz().dir(TOP).file(TOP + "main.tf", "x")
            .symlink(TOP + "link", "main.tf")
            .hardlink(TOP + "copy.tf", target).bytes();
        StripTopDirectoryTest.refused(tgz, target);
    }

    @Test
    void twoTopDirectoriesRefused() {
        StripTopDirectoryTest.refused(
            new Tgz().dir("one/").file("one/main.tf", "x").dir("two/").file("two/main.tf", "y")
                .bytes(),
            "two top directories"
        );
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x").file("README.md", "y").bytes(),
            "a file beside the top directory"
        );
        StripTopDirectoryTest.refused(
            new Tgz().file("main.tf", "x").bytes(), "a file at the top and no directory"
        );
        StripTopDirectoryTest.refused(
            new Tgz().pax("0123abc").bytes(), "no entry at all"
        );
    }

    @ParameterizedTest
    @ValueSource(bytes = {
        TarConstants.LF_CHR, TarConstants.LF_BLK, TarConstants.LF_FIFO, TarConstants.LF_CONTIG
    })
    void deviceEntryRefused(final byte flag) {
        StripTopDirectoryTest.refused(
            new Tgz().dir(TOP).file(TOP + "main.tf", "x").special(TOP + "dev", flag).bytes(),
            "type " + (char) flag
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
            "more than the uncompressed limit"
        );
        final Tgz many = new Tgz().dir(TOP);
        for (int idx = 0; idx < 11; ++idx) {
            many.file(TOP + "f" + idx + ".tf", "x");
        }
        StripTopDirectoryTest.refused(
            new StripTopDirectory(
                Flowable.just(ByteBuffer.wrap(many.bytes())), 1024 * 1024, 10
            ),
            "more entries than the limit"
        );
    }

    @Test
    void notAnArchiveRefused() {
        StripTopDirectoryTest.refused(
            "<html>rate limited</html>".getBytes(StandardCharsets.US_ASCII), "an HTML page"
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

    /**
     * Assert that an archive is refused.
     *
     * @param tgz Archive
     * @param why Case
     */
    private static void refused(final byte[] tgz, final String why) {
        StripTopDirectoryTest.refused(
            new StripTopDirectory(StripTopDirectoryTest.chunked(tgz)), why
        );
    }

    /**
     * Assert that a re-pack is refused.
     *
     * @param strip Re-pack
     * @param why Case
     */
    private static void refused(final StripTopDirectory strip, final String why) {
        final Exception err = Assertions.assertThrows(
            Exception.class, () -> StripTopDirectoryTest.collect(strip), why
        );
        MatcherAssert.assertThat(
            why, StripTopDirectoryTest.cause(err, StripTopDirectory.Refused.class).isPresent(),
            new IsEqual<>(true)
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

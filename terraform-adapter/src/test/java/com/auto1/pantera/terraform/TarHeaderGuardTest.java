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

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The tar headers of a module archive: only the headers {@code git archive}
 * writes pass, checked on the raw blocks before the tar reader parses them,
 * and every refusal comes before the reader asked for much more than the
 * header bytes one entry may have.
 *
 * @since 2.2.21
 */
@Timeout(value = 120, unit = TimeUnit.SECONDS)
final class TarHeaderGuardTest {

    /**
     * Top directory.
     */
    private static final String TOP = "top/";

    /**
     * Three MiB.
     */
    private static final int BIG = 3 * 1024 * 1024;

    /**
     * A little less than one MiB.
     */
    private static final int ALMOST_MIB = 1024 * 1024 - 1024;

    /**
     * Most bytes a refusal may have asked for: the header bytes of one
     * entry, the chunk read ahead and some slack.
     */
    private static final long MOST = 1024L * 1024L + 512L * 1024L;

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "5|a directory with data",
        "0|ends with /"
    })
    void directoryDataLengthIsTheReaders(final char type, final String why) {
        // The reader reads no data after a directory (type 5, or any entry
        // whose name ends in /), whatever its header's size says: the long
        // name that follows would be a header to it.
        final RawTar tar = new RawTar();
        TarHeaderGuardTest.refused(
            tar,
            RawTar.of(
                Stream.<byte[]>of(RawTar.header(TOP, type, TarHeaderGuardTest.BIG + 4096L)),
                RawTar.filled(
                    "././@LongLink", 'L', (byte) 'a', TarHeaderGuardTest.BIG
                ),
                Stream.<byte[]>of(RawTar.header("short", '0', 0L)),
                RawTar.end()
            ),
            why
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'3 abc='|malformed",
        "'NL'|malformed",
        "''|the key size",
        "'4 aNL'|malformed",
        "'x5 a=bNL'|The archive is refused"
    })
    void hiddenPaxSizeRefused(final String records, final String why) {
        // NL stands for a line feed. A length that is no number the tar
        // reader refuses itself, before the guard has the whole header.
        final String before = records.replace("NL", "\n");
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "PaxHeaders/f", 'x',
                    (before + RawTar.record("size", "0")).getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "f", '0', new byte[1024]),
                RawTar.end()
            ),
            why
        );
    }

    @Test
    void chainedLongNamesRefused() {
        final RawTar tar = new RawTar();
        TarHeaderGuardTest.refused(
            tar,
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                IntStream.range(0, 100).boxed().flatMap(
                    idx -> RawTar.filled(
                        "././@LongLink", 'L', (byte) 'a', TarHeaderGuardTest.ALMOST_MIB
                    )
                ),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            "of type 'L'"
        );
    }

    @Test
    void chainedPaxHeadersRefused() {
        final byte[] pax = RawTar.record("comment", "v".repeat(TarHeaderGuardTest.ALMOST_MIB - 64))
            .getBytes(StandardCharsets.UTF_8);
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                IntStream.range(0, 100).boxed().flatMap(
                    idx -> RawTar.entry("PaxHeaders/f", 'x', pax)
                ),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            "a tar header of type 'x' holds"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                IntStream.range(0, 400).boxed().flatMap(
                    idx -> Stream.<byte[]>of(RawTar.header("PaxHeaders/x", 'x', 0L))
                ),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            "two PAX headers"
        );
    }

    @Test
    void secondGlobalHeaderRefused() {
        final String value = "v".repeat(TarHeaderGuardTest.ALMOST_MIB - 64);
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                IntStream.range(0, 100).boxed().flatMap(
                    idx -> RawTar.entry(
                        "pax_global_header", 'g',
                        RawTar.record("k" + idx, value).getBytes(StandardCharsets.UTF_8)
                    )
                ),
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            "a tar header of type 'g' holds"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "pax_global_header", 'g',
                    RawTar.record("comment", "abc").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "a", '0', new byte[10]),
                RawTar.entry(
                    "pax_global_header", 'g',
                    RawTar.record("comment", "def").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "b", '0', new byte[10]),
                RawTar.end()
            ),
            "only as the first header"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(
                    "pax_global_header", 'g',
                    RawTar.record("comment", "abc").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(
                    "pax_global_header", 'g',
                    RawTar.record("comment", "def").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.end()
            ),
            "only as the first header"
        );
    }

    @Test
    void sparseMapRefused() {
        final long pairs = 5_000_000L;
        final byte[] count = (pairs + "\n").getBytes(StandardCharsets.US_ASCII);
        final long total = count.length + 4L * pairs;
        final long padded = (total + RawTar.BLOCK - 1) / RawTar.BLOCK * RawTar.BLOCK;
        final byte[] pair = "0\n0\n".repeat(16 * 1024).getBytes(StandardCharsets.US_ASCII);
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "PaxHeaders/s", 'x',
                    (
                        RawTar.record("GNU.sparse.major", "1")
                            + RawTar.record("GNU.sparse.minor", "0")
                            + RawTar.record("GNU.sparse.name", TOP + "s")
                            + RawTar.record("GNU.sparse.realsize", "0")
                    ).getBytes(StandardCharsets.US_ASCII)
                ),
                Stream.<byte[]>of(RawTar.header(TOP + "s", '0', padded), count),
                LongStream.range(0L, pairs / (16 * 1024)).mapToObj(idx -> pair),
                Stream.<byte[]>of(new byte[(int) (padded - total)]),
                RawTar.end()
            ),
            "GNU.sparse"
        );
    }

    @Test
    void paxHeadersUpToFourKibKept() throws Exception {
        // A PAX header of 4096 bytes: one path or link path record.
        final String name = TOP + "n".repeat(4085 - TOP.length());
        final String target = "t".repeat(4081);
        MatcherAssert.assertThat(
            "the records fill 4096 bytes",
            List.of(
                RawTar.record("path", name).length(), RawTar.record("linkpath", target).length()
            ),
            new IsEqual<>(List.of(4096, 4096))
        );
        final List<String> names = Tgz.read(
            TarHeaderGuardTest.repacked(
                RawTar.of(
                    RawTar.entry(
                        "pax_global_header", 'g',
                        RawTar.record("comment", "0123abc").getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry(TOP, '5', new byte[0]),
                    RawTar.entry(
                        "PaxHeaders/a", 'x',
                        RawTar.record("path", name).getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry("a", '0', new byte[10]),
                    RawTar.entry(
                        "PaxHeaders/b", 'x',
                        (RawTar.record("linkpath", target)).getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry(TOP + "b", '2', new byte[0]),
                    RawTar.entry(
                        "PaxHeaders/c", 'x',
                        RawTar.record("mtime", "1700000000.5").getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry(TOP + "c", '0', new byte[10]),
                    RawTar.end()
                )
            )
        ).names();
        MatcherAssert.assertThat(
            "what git archive writes passes",
            names,
            new IsEqual<>(
                List.of(
                    "file " + name.substring(TOP.length()), "link b -> " + target, "file c"
                )
            )
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "path|a tar header of type 'x' holds 4097 bytes",
        "linkpath|a tar header of type 'x' holds 4097 bytes",
        "long name|of type 'L'"
    })
    void longerHeadersRefused(final String how, final String why) {
        final Stream<byte[]> entry;
        if ("long name".equals(how)) {
            entry = RawTar.of(
                RawTar.entry(
                    "././@LongLink", 'L',
                    (TOP + "n".repeat(200)).getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry("a", '0', new byte[10])
            );
        } else if ("path".equals(how)) {
            entry = RawTar.of(
                RawTar.entry(
                    "PaxHeaders/a", 'x',
                    RawTar.record("path", TOP + "n".repeat(4086 - TOP.length()))
                        .getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry("a", '0', new byte[10])
            );
        } else {
            entry = RawTar.of(
                RawTar.entry(
                    "PaxHeaders/a", 'x',
                    RawTar.record("linkpath", "t".repeat(4082)).getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "a", '2', new byte[0])
            );
        }
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(RawTar.entry(TOP, '5', new byte[0]), entry, RawTar.end()),
            why
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "1|of type '1'",
        "3|of type '3'",
        "4|of type '4'",
        "6|of type '6'",
        "7|of type '7'",
        "K|of type 'K'",
        "L|of type 'L'",
        "S|of type 'S'",
        "V|of type 'V'",
        "M|of type 'M'",
        "X|of type 'X'",
        "D|of type 'D'",
        "A|of type 'A'"
    })
    void typesGitArchiveDoesNotWriteRefused(final char type, final String why) {
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                Stream.<byte[]>of(RawTar.header(TOP + "x", type, 0L)),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            why
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "comment|the key comment",
        "uname|the key uname",
        "GNU.sparse.map|the key GNU.sparse.map",
        "SCHILY.xattr.x|the key SCHILY.xattr.x"
    })
    void entryPaxKeysGitArchiveDoesNotWriteRefused(final String key, final String why) {
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "PaxHeaders/f", 'x', RawTar.record(key, "v").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "f", '0', new byte[10]),
                RawTar.end()
            ),
            why
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(
                    "pax_global_header", 'g',
                    RawTar.record("path", "x").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.end()
            ),
            "the key path"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"hidden-g", "hidden-size", "hidden-path", "hidden-sparse"})
    void headerHiddenBehindALongLinkNamedLikeADirectoryRefused(final String mode) {
        // A long-link header named k/ is a directory to the reader, which then
        // takes its "data" for the next header.
        final byte[] hidden;
        if ("hidden-g".equals(mode)) {
            hidden = RawTar.record("c", "a".repeat(200)).getBytes(StandardCharsets.UTF_8);
        } else if ("hidden-size".equals(mode)) {
            hidden = RawTar.record("size", "0").getBytes(StandardCharsets.UTF_8);
        } else if ("hidden-path".equals(mode)) {
            hidden = RawTar.record("path", TOP + "a".repeat(200_000) + "/f")
                .getBytes(StandardCharsets.UTF_8);
        } else {
            hidden = (RawTar.record("GNU.sparse.map", "0,1") + RawTar.record("GNU.sparse.size", "1"))
                .getBytes(StandardCharsets.UTF_8);
        }
        final char type;
        if ("hidden-g".equals(mode)) {
            type = 'g';
        } else {
            type = 'x';
        }
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                Stream.<byte[]>of(RawTar.header("k/", 'K', 512L)),
                RawTar.entry("PaxHeaders/x", type, hidden),
                RawTar.entry(TOP + "f", '0', new byte[1024]),
                RawTar.end()
            ),
            "of type 'K'"
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"global-chain", "global-cpu"})
    void largeGlobalHeaderRefused(final String mode) {
        final StringBuilder records = new StringBuilder();
        for (int idx = 0; records.length() < 1024 * 1024 - 2048; idx += 1) {
            records.append(RawTar.record("k" + Integer.toString(idx, 36), "v"));
        }
        final Stream<byte[]> after;
        if ("global-chain".equals(mode)) {
            after = RawTar.of(
                IntStream.range(0, 400).boxed().flatMap(
                    idx -> Stream.<byte[]>of(RawTar.header("PaxHeaders/x", 'x', 0L))
                ),
                RawTar.entry(TOP + "f", '0', new byte[10])
            );
        } else {
            after = IntStream.range(0, 1000).boxed().flatMap(
                idx -> RawTar.entry(TOP + "f" + idx, '0', new byte[0])
            );
        }
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(
                    "pax_global_header", 'g', records.toString().getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP, '5', new byte[0]),
                after,
                RawTar.end()
            ),
            "a tar header of type 'g' holds"
        );
    }

    @Test
    void headersGitArchiveDoesNotWriteRefused() {
        final byte[] gnu = RawTar.header(TOP + "f", '0', 0L);
        System.arraycopy("ustar  \0".getBytes(StandardCharsets.US_ASCII), 0, gnu, 257, 8);
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]), Stream.<byte[]>of(gnu), RawTar.end()
            ),
            "cannot be read"
        );
        final byte[] sum = RawTar.header(TOP + "f", '0', 0L);
        sum[0] = 'T';
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]), Stream.<byte[]>of(sum), RawTar.end()
            ),
            "cannot be read"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                Stream.<byte[]>of(RawTar.header(TOP + "l", '2', 512L), new byte[512]),
                RawTar.end()
            ),
            "a symbolic link with data"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "PaxHeaders/x", 'x', RawTar.record("path", TOP + "x").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.end()
            ),
            "a PAX header without its entry"
        );
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                RawTar.entry(
                    "PaxHeaders/x", 'x', RawTar.record("path", TOP + "d/").getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry("ignored", '0', new byte[512]),
                RawTar.end()
            ),
            "ends with /"
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"a|1", "\u0101|2"})
    void linkTreeBoundedPerArchive(final String first, final int width) {
        // Every entry in a directory of its own, named with 3000 characters:
        // the names of the directories kept for the link checks are bounded
        // (8 MiB, counted as Java holds them: one byte a character, or two).
        final int dirs = 8 * 1024 * 1024 / (3000 * width) + 50;
        final RawTar tar = new RawTar();
        TarHeaderGuardTest.refused(
            tar,
            RawTar.of(
                RawTar.entry(TOP, '5', new byte[0]),
                IntStream.range(0, dirs).boxed().flatMap(
                    idx -> {
                        final String seg = first + "a".repeat(3000 - 1 - 8)
                            + String.format("%08d", idx);
                        return RawTar.of(
                            RawTar.entry(
                                "PaxHeaders/p", 'x',
                                RawTar.record("path", TOP + seg + "/f")
                                    .getBytes(StandardCharsets.UTF_8)
                            ),
                            Stream.<byte[]>of(RawTar.header("x", '0', 0L))
                        );
                    }
                ),
                RawTar.end()
            ),
            "its directories and links are too many or too long",
            // Each directory takes 4096 bytes of the archive: the refusal
            // comes once the budget is reached, before the last ones.
            (long) (dirs - 25) * 4096L
        );
    }

    /**
     * Assert that an archive is refused, for the reason expected, before
     * the reader asked for much more than the header bytes of one entry.
     *
     * @param tar Counter of the archive
     * @param pieces The archive
     * @param why Part of the refusal's message
     */
    private static void refused(final RawTar tar, final Stream<byte[]> pieces, final String why) {
        TarHeaderGuardTest.refused(tar, pieces, why, TarHeaderGuardTest.MOST);
    }

    /**
     * Assert that an archive is refused, for the reason expected, before the
     * reader asked for more than a number of bytes.
     *
     * @param tar Counter of the archive
     * @param pieces The archive
     * @param why Part of the refusal's message
     * @param most Most bytes it may have asked for
     */
    private static void refused(
        final RawTar tar, final Stream<byte[]> pieces, final String why, final long most
    ) {
        final Exception err = Assertions.assertThrows(
            Exception.class,
            () -> new StripTopDirectory(tar.body(pieces)).start()
                .thenApply(body -> body.toList().blockingGet())
                .get(60, TimeUnit.SECONDS),
            why
        );
        Optional<String> msg = Optional.empty();
        for (Throwable cur = err; cur != null && msg.isEmpty(); cur = cur.getCause()) {
            if (cur instanceof StripTopDirectory.Refused) {
                msg = Optional.of(cur.getMessage());
            }
        }
        MatcherAssert.assertThat(
            "refused: " + why, msg.orElse("not refused: " + err), new StringContains(why)
        );
        MatcherAssert.assertThat(
            String.format("asked for %d bytes before the refusal", tar.sent()),
            tar.sent() <= most, new IsEqual<>(true)
        );
    }

    /**
     * The re-packed archive.
     *
     * @param pieces The archive
     * @return tar.gz
     * @throws Exception On failure
     */
    private static byte[] repacked(final Stream<byte[]> pieces) throws Exception {
        final List<ByteBuffer> chunks = new StripTopDirectory(new RawTar().body(pieces)).start()
            .get(60, TimeUnit.SECONDS).toList().blockingGet();
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final ByteBuffer buf : chunks) {
            final byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            out.write(bytes);
        }
        return out.toByteArray();
    }
}

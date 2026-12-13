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
 * The tar headers of a module archive, bounded before the tar reader holds
 * them: every refusal comes before the reader asked for much more than the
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
    @ValueSource(chars = {'5', '0'})
    void directoryDataLengthIsTheReaders(final char type) {
        // The reader reads no data after a directory (type 5, or any entry
        // whose name ends in /), whatever its header's size says: the long
        // name that follows is a header to it.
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
            "type 'L'"
        );
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "'3 abc='|malformed",
        "'NL'|malformed",
        "''|sets the size of an entry",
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
            "type 'L'"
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
            "the tar headers of one entry hold more than"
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
            "a second global PAX header"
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
            "a second global PAX header"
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
    void namesUpToFourKibKept() throws Exception {
        final String name = TOP + "n".repeat(4096 - TOP.length());
        final String target = "t".repeat(4096);
        final List<String> names = Tgz.read(
            TarHeaderGuardTest.repacked(
                RawTar.of(
                    RawTar.entry(TOP, '5', new byte[0]),
                    RawTar.entry(
                        "PaxHeaders/a", 'x',
                        RawTar.record("path", name).getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry("a", '0', new byte[10]),
                    RawTar.entry(
                        "PaxHeaders/b", 'x',
                        RawTar.record("linkpath", target).getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry(TOP + "b", '2', new byte[0]),
                    RawTar.entry(
                        "././@LongLink", 'L',
                        (TOP + "c".repeat(4096 - TOP.length())).getBytes(StandardCharsets.UTF_8)
                    ),
                    RawTar.entry("c", '0', new byte[10]),
                    RawTar.end()
                )
            )
        ).names();
        MatcherAssert.assertThat(
            "names of 4096 bytes pass",
            names,
            new IsEqual<>(
                List.of(
                    "file " + name.substring(TOP.length()),
                    "link b -> " + target,
                    "file " + "c".repeat(4096 - TOP.length())
                )
            )
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {"path", "linkpath", "long name"})
    void nameOfFourKibAndOneRefused(final String how) {
        final String name = TOP + "n".repeat(4097 - TOP.length());
        final Stream<byte[]> entry;
        if ("long name".equals(how)) {
            entry = RawTar.of(
                RawTar.entry("././@LongLink", 'L', name.getBytes(StandardCharsets.UTF_8)),
                RawTar.entry("a", '0', new byte[10])
            );
        } else if ("path".equals(how)) {
            entry = RawTar.of(
                RawTar.entry(
                    "PaxHeaders/a", 'x', RawTar.record("path", name).getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry("a", '0', new byte[10])
            );
        } else {
            entry = RawTar.of(
                RawTar.entry(
                    "PaxHeaders/a", 'x',
                    RawTar.record("linkpath", "t".repeat(4097)).getBytes(StandardCharsets.UTF_8)
                ),
                RawTar.entry(TOP + "a", '2', new byte[0])
            );
        }
        TarHeaderGuardTest.refused(
            new RawTar(),
            RawTar.of(RawTar.entry(TOP, '5', new byte[0]), entry, RawTar.end()),
            "4096"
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
            tar.sent() <= TarHeaderGuardTest.MOST, new IsEqual<>(true)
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

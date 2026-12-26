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
package com.auto1.pantera.npm.misc;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import java.util.stream.Stream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Proves {@link StrictUtf8Input} tells plain UTF-8 (well-formed, no NUL
 * byte, no leading byte order mark) from anything else, as the JDK's strict
 * decoder does, however the bytes are read.
 *
 * @since 2.2.21
 */
final class StrictUtf8InputTest {

    @ParameterizedTest(name = "{0}")
    @MethodSource("plain")
    void acceptsPlainUtf8(final String label, final byte[] bytes) throws IOException {
        MatcherAssert.assertThat(label, StrictUtf8InputTest.plain(bytes, 1), new IsEqual<>(true));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("notPlain")
    void flagsWhatIsNotPlainUtf8(final String label, final byte[] bytes) throws IOException {
        for (final int read : new int[] {1, 2, 3, 4096}) {
            MatcherAssert.assertThat(
                String.format("%s, read %d at a time", label, read),
                StrictUtf8InputTest.plain(bytes, read),
                new IsEqual<>(false)
            );
        }
    }

    @Test
    void agreesWithTheJdkStrictDecoderOnRandomBytes() throws IOException {
        // Bytes around every boundary of the well-formed UTF-8 table.
        final int[] pool = {
            0x00, 0x22, 0x41, 0x7F, 0x80, 0x8F, 0x90, 0x9F, 0xA0, 0xBB, 0xBF, 0xC0, 0xC1,
            0xC2, 0xDF, 0xE0, 0xE1, 0xEC, 0xED, 0xEE, 0xEF, 0xF0, 0xF1, 0xF3, 0xF4, 0xF5, 0xFF,
        };
        final Random random = new Random(20_261_226L);
        for (int run = 0; run < 50_000; run += 1) {
            final byte[] bytes = new byte[random.nextInt(9)];
            for (int idx = 0; idx < bytes.length; idx += 1) {
                bytes[idx] = (byte) pool[random.nextInt(pool.length)];
            }
            final int read = 1 + random.nextInt(4);
            MatcherAssert.assertThat(
                StrictUtf8InputTest.hex(bytes),
                StrictUtf8InputTest.plain(bytes, read),
                new IsEqual<>(StrictUtf8InputTest.jdkPlain(bytes))
            );
        }
    }

    @Test
    void passesTheBytesThroughUnchanged() throws IOException {
        final byte[] bytes = "{\"a\":\"\u00e9\u4e2d\ud83d\ude00\"}".getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (StrictUtf8Input input = new StrictUtf8Input(new ByteArrayInputStream(bytes))) {
            out.write(input.read());
            input.transferTo(out);
        }
        MatcherAssert.assertThat(out.toByteArray(), new IsEqual<>(bytes));
    }

    @Test
    void doesNotHoldAnUnfinishedSequenceAgainstTheBytesNotReadYet() throws IOException {
        final byte[] bytes = {'{', '}', (byte) 0xE2, (byte) 0x82, (byte) 0xAC};
        try (StrictUtf8Input input = new StrictUtf8Input(new ByteArrayInputStream(bytes))) {
            MatcherAssert.assertThat(input.readNBytes(4).length, new IsEqual<>(4));
            MatcherAssert.assertThat(input.plain(), new IsEqual<>(true));
        }
    }

    static Stream<Arguments> plain() {
        return Stream.of(
            Arguments.of("empty", new byte[0]),
            Arguments.of("ascii", "{\"name\":\"x\"}".getBytes(StandardCharsets.UTF_8)),
            Arguments.of(
                "two, three and four byte sequences",
                "\u00e9 \u0800 \u4e2d \uffff \ud800\udc00 \udbff\udfff".getBytes(StandardCharsets.UTF_8)
            ),
            Arguments.of(
                "a byte order mark that does not lead",
                new byte[] {'a', (byte) 0xEF, (byte) 0xBB, (byte) 0xBF}
            )
        );
    }

    static Stream<Arguments> notPlain() {
        return Stream.of(
            Arguments.of("leading byte order mark", new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF, '{', '}'}),
            Arguments.of("NUL byte", new byte[] {'{', 0x00, '}'}),
            Arguments.of("UTF-16 text", "{}".getBytes(StandardCharsets.UTF_16BE)),
            Arguments.of("lone continuation byte", new byte[] {'a', (byte) 0x80}),
            Arguments.of("overlong two byte NUL", new byte[] {(byte) 0xC0, (byte) 0x80}),
            Arguments.of("overlong two byte slash", new byte[] {(byte) 0xC1, (byte) 0xAF}),
            Arguments.of("overlong three byte", new byte[] {(byte) 0xE0, (byte) 0x9F, (byte) 0xBF}),
            Arguments.of("encoded surrogate", new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80}),
            Arguments.of("overlong four byte", new byte[] {(byte) 0xF0, (byte) 0x8F, (byte) 0xBF, (byte) 0xBF}),
            Arguments.of("beyond U+10FFFF", new byte[] {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}),
            Arguments.of("five byte lead", new byte[] {(byte) 0xF8, (byte) 0x88, (byte) 0x80, (byte) 0x80, (byte) 0x80}),
            Arguments.of("invalid lead", new byte[] {(byte) 0xFF}),
            Arguments.of("sequence cut by ascii", new byte[] {(byte) 0xE2, (byte) 0x82, 'a'}),
            Arguments.of("sequence cut by the end", new byte[] {'a', (byte) 0xE2, (byte) 0x82})
        );
    }

    /**
     * Read everything through the input, {@code size} bytes per call, and
     * report what it says.
     *
     * @param bytes Bytes
     * @param size Bytes per read call
     * @return Whether the input saw plain UTF-8
     * @throws IOException Never for an in-memory source
     */
    private static boolean plain(final byte[] bytes, final int size) throws IOException {
        try (StrictUtf8Input input = new StrictUtf8Input(new ByteArrayInputStream(bytes))) {
            final byte[] buf = new byte[size + 2];
            while (input.read(buf, 1, size) != -1) {
                // drain
            }
            return input.plain();
        }
    }

    /**
     * The reference: the JDK's strict decoder accepts the bytes, none
     * decodes to NUL and they do not start with a byte order mark.
     *
     * @param bytes Bytes
     * @return Whether the bytes are plain UTF-8
     */
    private static boolean jdkPlain(final byte[] bytes) {
        final String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString();
        } catch (final CharacterCodingException malformed) {
            return false;
        }
        return text.indexOf('\u0000') < 0 && !text.startsWith("\ufeff");
    }

    /**
     * Bytes as hex, for a failure message.
     *
     * @param bytes Bytes
     * @return Hex
     */
    private static String hex(final byte[] bytes) {
        final StringBuilder out = new StringBuilder();
        for (final byte value : bytes) {
            out.append(String.format("%02X ", value));
        }
        return out.toString();
    }
}

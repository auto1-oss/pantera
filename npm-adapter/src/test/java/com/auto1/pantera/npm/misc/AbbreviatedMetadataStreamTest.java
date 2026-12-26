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

import com.auto1.pantera.asto.test.TestResource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;
import javax.json.Json;
import javax.json.JsonObject;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Proves {@link AbbreviatedMetadataStream} produces the same JSON value, in
 * the same field order, as {@link AbbreviatedMetadata#generate()}, and
 * rejects what the DOM implementation rejects.
 *
 * @since 2.2.11
 */
final class AbbreviatedMetadataStreamTest {

    /**
     * A packument with every section the abbreviation keeps, in registry
     * order (dist-tags and versions before time), and a readme after them.
     */
    private static final String SECTIONS =
        "{\"name\":\"x\",\"dist-tags\":{\"a\":\"1\"},"
            + "\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"readme\":\"r\"}},"
            + "\"time\":{\"modified\":\"m\",\"1.0.0\":\"t\"},\"readme\":\"r\"}";

    /**
     * {@link #SECTIONS} abbreviated, worked out by hand.
     */
    private static final String SECTIONS_ABBREVIATED =
        "{\"name\":\"x\",\"modified\":\"m\",\"time\":{\"modified\":\"m\",\"1.0.0\":\"t\"},"
            + "\"dist-tags\":{\"a\":\"1\"},\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\"}}}";

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    void isEquivalentToTheDomImplementation(final String label, final String doc)
        throws Exception {
        AbbreviatedMetadataStreamTest.assertLikeTheDom(
            label, doc, AbbreviatedMetadataStreamTest.stream(doc)
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("documents")
    void isEquivalentToTheDomImplementationWhenEverySectionIsReadAgain(
        final String label, final String doc
    ) throws Exception {
        AbbreviatedMetadataStreamTest.assertLikeTheDom(
            label,
            doc,
            Json.createReader(
                new StringReader(
                    AbbreviatedMetadataStreamTest.written(
                        doc.getBytes(StandardCharsets.UTF_8), new AtomicInteger(), 0
                    )
                )
            ).readObject()
        );
    }

    @Test
    void readsTheStoredPackumentTwice() throws Exception {
        final AtomicInteger opens = new AtomicInteger();
        MatcherAssert.assertThat(
            AbbreviatedMetadataStreamTest.written(
                AbbreviatedMetadataStreamTest.SECTIONS.getBytes(StandardCharsets.UTF_8), opens, -1
            ),
            new IsEqual<>(AbbreviatedMetadataStreamTest.SECTIONS_ABBREVIATED)
        );
        MatcherAssert.assertThat("times the packument was opened", opens.get(), new IsEqual<>(2));
    }

    @Test
    void readsASectionAgainOnlyWhenItIsTooLargeToHold() throws Exception {
        final AtomicInteger opens = new AtomicInteger();
        // time is 28 characters, over the 16 held; dist-tags is 9.
        MatcherAssert.assertThat(
            AbbreviatedMetadataStreamTest.written(
                AbbreviatedMetadataStreamTest.SECTIONS.getBytes(StandardCharsets.UTF_8), opens, 16
            ),
            new IsEqual<>(AbbreviatedMetadataStreamTest.SECTIONS_ABBREVIATED)
        );
        MatcherAssert.assertThat("times the packument was opened", opens.get(), new IsEqual<>(3));
    }

    @ParameterizedTest(name = "holding {0} characters")
    @ValueSource(ints = {-1, 0, 16})
    void keepsTheLastOfRepeatedSections(final int held) throws Exception {
        // The first time object is 16 characters, the last 24: at 16 only
        // the last one is too large to hold and must be read again.
        MatcherAssert.assertThat(
            AbbreviatedMetadataStreamTest.written(
                (
                    "{\"time\":{\"modified\":\"a\"},\"dist-tags\":{\"x\":\"1\"},\"versions\":{},"
                        + "\"time\":{\"modified\":\"b\",\"1\":\"t\"},\"dist-tags\":{\"y\":\"2\"}}"
                ).getBytes(StandardCharsets.UTF_8),
                new AtomicInteger(),
                held
            ),
            new IsEqual<>(
                "{\"modified\":\"b\",\"time\":{\"modified\":\"b\",\"1\":\"t\"},"
                    + "\"dist-tags\":{\"y\":\"2\"},\"versions\":{}}"
            )
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("malformed")
    void decodesMalformedBytesAsTheTextPathDoes(final String label, final byte[] bad)
        throws Exception {
        final JsonObject actual = AbbreviatedMetadataStreamTest.stream(
            AbbreviatedMetadataStreamTest.bytes(
                "{\"name\":\"x\",\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"deprecated\":\"a",
                bad, "b\"}},\"dist-tags\":{\"latest\":\"c", bad, "d\"}}"
            )
        );
        MatcherAssert.assertThat(
            label + " in a version",
            actual.getJsonObject("versions").getJsonObject("1.0.0").getString("deprecated"),
            new IsEqual<>(
                new String(AbbreviatedMetadataStreamTest.bytes("a", bad, "b"), StandardCharsets.UTF_8)
            )
        );
        MatcherAssert.assertThat(
            label + " in dist-tags",
            actual.getJsonObject("dist-tags").getString("latest"),
            new IsEqual<>(
                new String(AbbreviatedMetadataStreamTest.bytes("c", bad, "d"), StandardCharsets.UTF_8)
            )
        );
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"UTF-16BE", "UTF-16LE", "UTF-16", "UTF-32"})
    void rejectsAPackumentThatIsNotUtf8AsTheTextPathDoes(final String charset) {
        final byte[] doc = "{\"name\":\"x\",\"versions\":{}}".getBytes(Charset.forName(charset));
        Assertions.assertThrows(
            com.fasterxml.jackson.core.JsonParseException.class,
            () -> AbbreviatedMetadataStreamTest.stream(doc)
        );
    }

    /**
     * Assert a streamed abbreviation is what the DOM implementation makes
     * of the same packument, field order included.
     *
     * @param label Case
     * @param doc Full packument
     * @param actual Streamed abbreviation
     */
    private static void assertLikeTheDom(
        final String label, final String doc, final JsonObject actual
    ) {
        final JsonObject expected = new AbbreviatedMetadata(
            Json.createReader(new StringReader(doc)).readObject()
        ).generate();
        MatcherAssert.assertThat(
            label + ": same JSON value",
            actual,
            new IsEqual<>(expected)
        );
        MatcherAssert.assertThat(
            label + ": same top-level field order",
            new ArrayList<>(actual.keySet()),
            new IsEqual<>(new ArrayList<>(expected.keySet()))
        );
        if (expected.containsKey("versions")) {
            final JsonObject versions = expected.getJsonObject("versions");
            MatcherAssert.assertThat(
                label + ": same version order",
                new ArrayList<>(actual.getJsonObject("versions").keySet()),
                new IsEqual<>(new ArrayList<>(versions.keySet()))
            );
            for (final String version : versions.keySet()) {
                MatcherAssert.assertThat(
                    label + ": same field order in " + version,
                    new ArrayList<>(actual.getJsonObject("versions").getJsonObject(version).keySet()),
                    new IsEqual<>(new ArrayList<>(versions.getJsonObject(version).keySet()))
                );
            }
        }
    }

    @Test
    void fallsBackToNowWithoutTimeModified() throws Exception {
        final JsonObject actual = AbbreviatedMetadataStreamTest.stream(
            "{\"name\":\"x\",\"versions\":{}}"
        );
        MatcherAssert.assertThat(
            "modified is present",
            actual.containsKey("modified"),
            new IsEqual<>(true)
        );
        Assertions.assertDoesNotThrow(
            () -> java.time.Instant.parse(actual.getString("modified")),
            "modified is an instant"
        );
    }

    @Test
    void replacesInvalidUtf8InsteadOfFailing() throws Exception {
        final JsonObject actual = AbbreviatedMetadataStreamTest.stream(
            AbbreviatedMetadataStreamTest.bytes(
                "{\"name\":\"x\",\"readme\":\"", new byte[] {(byte) 0xFF, (byte) 0xFE},
                "\",\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"deprecated\":\"a",
                new byte[] {(byte) 0xC3}, "b\"}}}"
            )
        );
        MatcherAssert.assertThat(
            "invalid bytes in a kept field become U+FFFD",
            actual.getJsonObject("versions").getJsonObject("1.0.0").getString("deprecated"),
            new IsEqual<>("a\uFFFDb")
        );
        MatcherAssert.assertThat(
            "invalid bytes in a skipped field do not drop the document",
            actual.getString("name"),
            new IsEqual<>("x")
        );
    }

    @Test
    void replacesLoneSurrogatesInsteadOfFailing() throws Exception {
        final JsonObject actual = AbbreviatedMetadataStreamTest.stream(
            "{\"name\":\"x\",\"versions\":{\"1.0.0\":{\"deprecated\":\"\\ud800x\","
                + "\"description\":\"\\udc00\"}},\"dist-tags\":{\"latest\":\"y\\ud800\"}}"
        );
        MatcherAssert.assertThat(
            "lone surrogate in a version field becomes '?'",
            actual.getJsonObject("versions").getJsonObject("1.0.0").getString("deprecated"),
            new IsEqual<>("?x")
        );
        MatcherAssert.assertThat(
            "lone surrogate at the end of a copied section becomes '?'",
            actual.getJsonObject("dist-tags").getString("latest"),
            new IsEqual<>("y?")
        );
    }

    @Test
    void skipsALeadingByteOrderMark() throws Exception {
        MatcherAssert.assertThat(
            AbbreviatedMetadataStreamTest.stream(
                AbbreviatedMetadataStreamTest.bytes(
                    new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF},
                    "{\"name\":\"bom\",\"versions\":{}}"
                )
            ).getString("name"),
            new IsEqual<>("bom")
        );
    }

    @Test
    void keepsValidNonAsciiTextByteForByte() throws Exception {
        final String doc = "{\"name\":\"\u00e9\u4e2d\",\"time\":{\"modified\":\"m\"},"
            + "\"versions\":{\"1.0.0\":{\"deprecated\":\"\ud83d\ude00 \u00fc\",\"description\":\"\u00e0\",\"version\":\"1.0.0\"}}}";
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        new AbbreviatedMetadataStream(() -> new ByteArrayInputStream(bytes)).writeTo(out);
        MatcherAssert.assertThat(
            out.toString(StandardCharsets.UTF_8),
            new IsEqual<>(
                "{\"name\":\"\u00e9\u4e2d\",\"modified\":\"m\",\"time\":{\"modified\":\"m\"},"
                    + "\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"deprecated\":\"\ud83d\ude00 \u00fc\"}}}"
            )
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejected")
    void rejectsWhatTheDomImplementationRejects(final String label, final String doc) {
        Assertions.assertThrows(
            Exception.class,
            () -> new AbbreviatedMetadata(
                Json.createReader(new StringReader(doc)).readObject()
            ).generate(),
            label + ": DOM implementation rejects"
        );
        Assertions.assertThrows(
            Exception.class,
            () -> AbbreviatedMetadataStreamTest.stream(doc),
            label + ": streaming implementation rejects"
        );
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("rejected")
    void tellsAnInvalidDocumentFromAnUnexpectedShape(final String label, final String doc) {
        final Exception error = Assertions.assertThrows(
            Exception.class, () -> AbbreviatedMetadataStreamTest.stream(doc), label
        );
        MatcherAssert.assertThat(
            label,
            error instanceof com.fasterxml.jackson.core.JsonParseException,
            new IsEqual<>(
                label.startsWith("root") || "truncated".equals(label) || "empty".equals(label)
            )
        );
    }

    @Test
    void reportsASyntaxErrorAfterAShapeProblem() {
        Assertions.assertThrows(
            com.fasterxml.jackson.core.JsonParseException.class,
            () -> AbbreviatedMetadataStreamTest.stream("{\"name\":1,\"versions\":{\"1.0.0\":{\"a\":")
        );
    }

    @Test
    void ignoresContentAfterTheRootObject() throws Exception {
        MatcherAssert.assertThat(
            AbbreviatedMetadataStreamTest.stream(
                "{\"name\":\"x\",\"time\":{\"modified\":\"m\"}} {\"name\":\"y\"} garbage"
            ).getString("name"),
            new IsEqual<>("x")
        );
    }

    /**
     * Documents to compare: label, document.
     *
     * @return Arguments
     */
    static Stream<Arguments> documents() {
        return Stream.of(
            Arguments.of(
                "registry fixture",
                new String(new TestResource("json/original.json").asBytes(), StandardCharsets.UTF_8)
            ),
            Arguments.of(
                "cached fixture",
                new String(new TestResource("json/cached.json").asBytes(), StandardCharsets.UTF_8)
            ),
            Arguments.of(
                "every essential field, shuffled, with noise",
                "{\"versions\":{\"2.0.0\":{\"hasInstallScript\":true,\"readme\":\"long \\\"text\\\" \\u00e9\","
                    + "\"deprecated\":\"use 3\",\"libc\":[\"glibc\"],\"cpu\":[\"x64\"],\"os\":[\"linux\"],"
                    + "\"engines\":{\"node\":\">=18\"},\"bin\":{\"x\":\"bin/x.js\"},"
                    + "\"bundledDependencies\":[\"a\"],\"bundleDependencies\":[\"a\"],"
                    + "\"optionalDependencies\":{\"fsevents\":\"*\"},"
                    + "\"peerDependenciesMeta\":{\"react\":{\"optional\":true}},"
                    + "\"peerDependencies\":{\"react\":\">=16\"},\"devDependencies\":{\"jest\":\"29\"},"
                    + "\"dependencies\":{\"debug\":\"^4\"},\"scripts\":{\"t\":\"x\"},"
                    + "\"dist\":{\"tarball\":\"/x/-/x-2.0.0.tgz\",\"fileCount\":12,\"unpackedSize\":1.5e3,"
                    + "\"signatures\":[{\"keyid\":\"k\",\"sig\":\"s\"}]},\"version\":\"2.0.0\",\"name\":\"x\"},"
                    + "\"1.0.0\":{\"name\":\"x\",\"version\":\"1.0.0\",\"dist\":{\"tarball\":\"/x/-/x-1.0.0.tgz\"},"
                    + "\"engines\":null,\"deprecated\":false}},"
                    + "\"readme\":\"ignored\",\"time\":{\"created\":\"2020-01-01T00:00:00.000Z\","
                    + "\"1.0.0\":\"2020-01-02T00:00:00.000Z\",\"modified\":\"2024-05-05T05:05:05.000Z\"},"
                    + "\"dist-tags\":{\"latest\":\"2.0.0\",\"next\":\"3.0.0-rc.1\"},"
                    + "\"name\":\"x\",\"_id\":\"x\",\"users\":{\"u\":true}}"
            ),
            Arguments.of(
                "numbers of every spelling",
                "{\"name\":\"n\",\"time\":{\"modified\":\"2024-01-01T00:00:00.000Z\"},"
                    + "\"versions\":{\"1.0.0\":{\"version\":\"1.0.0\",\"dist\":{\"a\":0,\"b\":-12,"
                    + "\"c\":1.10,\"d\":1e2,\"e\":-3.5E-7,\"f\":123456789012345678901234567890,"
                    + "\"g\":0.1000000000000000055511151231257827}}}}"
            ),
            Arguments.of(
                "no name, no dist-tags",
                "{\"time\":{\"modified\":\"2024-01-01T00:00:00.000Z\"},\"versions\":{}}"
            ),
            Arguments.of(
                "only a name and a modified time",
                "{\"time\":{\"modified\":\"2024-01-01T00:00:00.000Z\"},\"name\":\"only\"}"
            ),
            Arguments.of(
                "deeply nested essential field",
                "{\"time\":{\"modified\":\"m\"},\"versions\":{\"1\":{\"dist\":"
                    + "{\"a\":[[[{\"b\":[1,[2,{\"c\":null}]]}]]]}}}}"
            )
        );
    }

    /**
     * Documents both implementations reject: label, document.
     *
     * @return Arguments
     */
    static Stream<Arguments> rejected() {
        return Stream.of(
            Arguments.of("root is an array", "[1,2]"),
            Arguments.of("name is a number", "{\"name\":1}"),
            Arguments.of("name is null", "{\"name\":null}"),
            Arguments.of("time is an array", "{\"time\":[]}"),
            Arguments.of("time.modified is a number", "{\"time\":{\"modified\":1}}"),
            Arguments.of("dist-tags is a string", "{\"dist-tags\":\"latest\"}"),
            Arguments.of("versions is an array", "{\"versions\":[]}"),
            Arguments.of("a version is a string", "{\"versions\":{\"1.0.0\":\"x\"}}"),
            Arguments.of("truncated", "{\"name\":\"x\",\"versions\":{\"1.0.0\":{\"name\""),
            Arguments.of("empty", "")
        );
    }

    /**
     * Concatenate text (as UTF-8) and raw byte parts.
     *
     * @param parts Strings and byte arrays
     * @return Bytes
     */
    /**
     * Malformed UTF-8: label, bytes.
     *
     * @return Arguments
     */
    static Stream<Arguments> malformed() {
        return Stream.of(
            Arguments.of("lone continuation byte", new byte[] {(byte) 0x80}),
            Arguments.of("overlong slash", new byte[] {(byte) 0xC0, (byte) 0xAF}),
            Arguments.of("overlong NUL", new byte[] {(byte) 0xC0, (byte) 0x80}),
            Arguments.of("encoded surrogate", new byte[] {(byte) 0xED, (byte) 0xA0, (byte) 0x80}),
            Arguments.of("beyond U+10FFFF", new byte[] {(byte) 0xF4, (byte) 0x90, (byte) 0x80, (byte) 0x80}),
            Arguments.of(
                "five byte lead", new byte[] {(byte) 0xF8, (byte) 0x88, (byte) 0x80, (byte) 0x80, (byte) 0x80}
            ),
            Arguments.of("cut sequence", new byte[] {(byte) 0xE2, (byte) 0x82})
        );
    }

    /**
     * Run the streaming implementation, counting how often it opens the
     * packument.
     *
     * @param bytes Full packument
     * @param opens Incremented on every open
     * @param held Characters of a section held in memory, -1 for the default
     * @return Abbreviated packument as written
     * @throws Exception On rejection
     */
    private static String written(final byte[] bytes, final AtomicInteger opens, final int held)
        throws Exception {
        final java.util.concurrent.Callable<java.io.InputStream> source = () -> {
            opens.incrementAndGet();
            return new ByteArrayInputStream(bytes);
        };
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (held < 0) {
            new AbbreviatedMetadataStream(source).writeTo(out);
        } else {
            new AbbreviatedMetadataStream(source, held).writeTo(out);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static byte[] bytes(final Object... parts) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final Object part : parts) {
            final byte[] chunk;
            if (part instanceof byte[] raw) {
                chunk = raw;
            } else {
                chunk = part.toString().getBytes(StandardCharsets.UTF_8);
            }
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }

    private static JsonObject stream(final byte[] bytes) throws Exception {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        new AbbreviatedMetadataStream(() -> new ByteArrayInputStream(bytes)).writeTo(out);
        return Json.createReader(
            new StringReader(out.toString(StandardCharsets.UTF_8))
        ).readObject();
    }

    /**
     * Run the streaming implementation and parse its output.
     *
     * @param doc Full packument
     * @return Abbreviated packument
     * @throws Exception On rejection
     */
    private static JsonObject stream(final String doc) throws Exception {
        final byte[] bytes = doc.getBytes(StandardCharsets.UTF_8);
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        new AbbreviatedMetadataStream(() -> new ByteArrayInputStream(bytes)).writeTo(out);
        return Json.createReader(
            new StringReader(out.toString(StandardCharsets.UTF_8))
        ).readObject();
    }
}

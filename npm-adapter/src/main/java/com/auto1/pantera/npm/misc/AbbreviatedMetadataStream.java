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

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.core.JsonParseException;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import java.io.CharArrayWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.PushbackReader;
import java.io.Reader;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;

/**
 * Streaming counterpart of {@link AbbreviatedMetadata#generate()} for
 * packuments too large to hold as a DOM.
 *
 * <p>Reads the full packument twice from a re-openable source with a Jackson
 * token parser and writes the abbreviated document with a token generator:
 * {@code name}, {@code modified}, {@code time}, {@code dist-tags},
 * {@code versions} trimmed to {@link AbbreviatedMetadata#ESSENTIAL_FIELDS}
 * in that field order — the same logical content and order as the DOM
 * implementation. The first pass validates the whole document and keeps
 * {@code time} and {@code dist-tags} as text; the second copies
 * {@code versions}. A section longer than the characters held in memory is
 * not kept but read again in a pass of its own. Memory is one parser buffer,
 * the two kept sections and the essential fields of one version; strings
 * outside the kept fields (readmes) are skipped without being
 * materialised.</p>
 *
 * <p>A packument of plain UTF-8 (see {@link StrictUtf8Input}), which is what
 * registries serve, is parsed from its bytes. Anything else is decoded
 * through a Reader as before: invalid UTF-8 becomes U+FFFD, a leading byte
 * order mark is skipped, UTF-16 or UTF-32 text fails as text it is not.
 * Both paths write the same bytes for a plain packument.</p>
 *
 * <p>Fails (throws) exactly where the DOM implementation throws for a
 * well-formed document: a root that is not an object, a non-string
 * {@code name} or {@code time.modified}, a non-object {@code time},
 * {@code dist-tags}, {@code versions} or version entry. Bytes differ from
 * {@code JsonObject.toString()} (escaping, number spelling), the JSON value
 * does not.</p>
 *
 * <p>The validating scan reads the root object to its end whatever it finds,
 * so the failure tells an invalid document from a valid one npm cannot use:
 * a document that is not one JSON object (truncated, invalid syntax, a root
 * that is not an object) fails with a {@link JsonParseException}; a
 * well-formed object of an unexpected shape fails with a plain
 * {@link IOException}. Content after the root object is not read.</p>
 *
 * <p>Blocking: never call it on an event loop.</p>
 *
 * @since 2.2.11
 */
public final class AbbreviatedMetadataStream {

    /**
     * Parser/generator factory shared with the serve path, see {@link PackumentJson}.
     */
    private static final JsonFactory FACTORY = PackumentJson.FACTORY;

    /**
     * Version fields kept, for membership tests.
     */
    private static final Set<String> ESSENTIAL = Set.of(AbbreviatedMetadata.ESSENTIAL_FIELDS);

    /**
     * Top-level key of the publish timestamps.
     */
    private static final String TIME = "time";

    /**
     * Top-level key of the dist-tags.
     */
    private static final String TAGS = "dist-tags";

    /**
     * Top-level key of the versions.
     */
    private static final String VERSIONS = "versions";

    /**
     * Characters of {@code time} or {@code dist-tags} held in memory by
     * default: about 23,000 versions' publish times.
     */
    private static final int HELD = 1 << 20;

    /**
     * Full packument, opened once per pass.
     */
    private final Callable<InputStream> source;

    /**
     * Characters of a kept section held in memory; a longer one is read
     * again.
     */
    private final int held;

    /**
     * Ctor.
     *
     * @param source Opens a fresh stream over the full packument; called
     *  at least twice
     */
    public AbbreviatedMetadataStream(final Callable<InputStream> source) {
        this(source, AbbreviatedMetadataStream.HELD);
    }

    /**
     * Ctor.
     *
     * @param source Opens a fresh stream over the full packument; called
     *  at least twice
     * @param held Characters of {@code time} or {@code dist-tags} held in
     *  memory; a longer section is read again
     */
    AbbreviatedMetadataStream(final Callable<InputStream> source, final int held) {
        this.source = source;
        this.held = held;
    }

    /**
     * Write the abbreviated packument. The target is flushed, not closed.
     *
     * @param out Target
     * @throws JsonParseException When the packument is not one JSON object
     * @throws Exception When the packument cannot be read or has a shape the
     *  DOM implementation rejects
     */
    public void writeTo(final OutputStream out) throws Exception {
        Summary summary = this.plainScan();
        final boolean plain = summary != null;
        if (!plain) {
            summary = this.scan(this.parser(false));
        }
        AbbreviatedMetadataStream.require(summary.shape == null, summary.shape);
        // Encoded by a Writer, not Jackson's UTF-8 generator: a lone surrogate
        // (an upstream "\ud800" escape) becomes '?' instead of failing the document.
        final Writer writer = new OutputStreamWriter(out, StandardCharsets.UTF_8);
        try (JsonGenerator gen = FACTORY.createGenerator(writer)) {
            gen.disable(JsonGenerator.Feature.AUTO_CLOSE_TARGET);
            gen.writeStartObject();
            if (summary.name != null) {
                gen.writeStringField("name", summary.name);
            }
            gen.writeStringField(
                "modified",
                summary.modified == null ? Instant.now().toString() : summary.modified
            );
            this.section(gen, AbbreviatedMetadataStream.TIME, summary.time, summary.times, plain);
            this.section(gen, AbbreviatedMetadataStream.TAGS, summary.tags, summary.tagged, plain);
            this.section(gen, AbbreviatedMetadataStream.VERSIONS, summary.versions, null, plain);
            gen.writeEndObject();
        }
        writer.flush();
    }

    /**
     * Validating pass over the bytes, for a packument of plain UTF-8.
     *
     * @return Summary, or null when the packument is not plain UTF-8 or the
     *  pass failed: the text path then scans it again and fails, if it
     *  fails, exactly as it always did
     */
    private Summary plainScan() {
        Summary summary;
        try (StrictUtf8Input input = new StrictUtf8Input(this.source.call())) {
            summary = this.scan(FACTORY.createParser(input));
            if (!input.plain()) {
                summary = null;
            }
        // @checkstyle IllegalCatchCheck (1 line)
        } catch (final Exception failed) {
            summary = null;
        }
        return summary;
    }

    /**
     * Validating pass: the top-level values the output is derived from. The
     * whole root object is read even after a shape problem, so a syntax
     * error anywhere in it is reported as such. A shape problem is recorded,
     * not thrown.
     *
     * @param opened Parser over the packument, closed here
     * @return Summary
     * @throws JsonParseException When the packument is not one JSON object
     * @throws Exception On unreadable input
     */
    private Summary scan(final JsonParser opened) throws Exception {
        final Summary summary = new Summary();
        try (JsonParser parser = opened) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new JsonParseException(parser, "packument is not a JSON object");
            }
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                final String key = parser.currentName();
                final JsonToken token = parser.nextToken();
                if ("name".equals(key)) {
                    if (summary.check(token == JsonToken.VALUE_STRING, "name")) {
                        summary.name = parser.getText();
                    }
                    parser.skipChildren();
                } else if (AbbreviatedMetadataStream.TIME.equals(key)) {
                    if (summary.check(token == JsonToken.START_OBJECT, key)) {
                        summary.time += 1;
                        final Held text = new Held(this.held);
                        try (JsonGenerator sub = FACTORY.createGenerator(text)) {
                            summary.modified = AbbreviatedMetadataStream.time(parser, sub, summary);
                        }
                        summary.times = text.value();
                    } else {
                        parser.skipChildren();
                    }
                } else if (AbbreviatedMetadataStream.TAGS.equals(key)) {
                    summary.tags += 1;
                    summary.tagged = null;
                    if (summary.check(token == JsonToken.START_OBJECT, key)) {
                        final Held text = new Held(this.held);
                        try (JsonGenerator sub = FACTORY.createGenerator(text)) {
                            AbbreviatedMetadataStream.copy(parser, sub);
                        }
                        summary.tagged = text.value();
                    } else {
                        parser.skipChildren();
                    }
                } else if (AbbreviatedMetadataStream.VERSIONS.equals(key)) {
                    if (summary.check(token == JsonToken.START_OBJECT, key)) {
                        summary.versions += 1;
                        AbbreviatedMetadataStream.checkVersions(parser, summary);
                    } else {
                        parser.skipChildren();
                    }
                } else {
                    parser.skipChildren();
                }
            }
        }
        return summary;
    }

    /**
     * Copy one top-level section into the output, if the packument has it:
     * the text the scan kept, else read again. With duplicate keys the last
     * occurrence wins, as in a DOM.
     *
     * @param gen Output
     * @param key Top-level key
     * @param occurrences How many times the scan saw the key
     * @param kept Text of the last occurrence the scan kept, null when it
     *  did not keep it
     * @param plain Whether to parse the bytes (plain UTF-8) or decoded text
     * @throws Exception On unreadable input
     */
    private void section(
        final JsonGenerator gen, final String key, final int occurrences,
        final String kept, final boolean plain
    ) throws Exception {
        if (occurrences == 0) {
            return;
        }
        if (kept != null) {
            gen.writeFieldName(key);
            gen.writeRawValue(kept);
            return;
        }
        try (JsonParser parser = this.parser(plain)) {
            parser.nextToken();
            int seen = 0;
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                final boolean wanted = key.equals(parser.currentName());
                parser.nextToken();
                if (wanted) {
                    seen += 1;
                }
                if (wanted && seen == occurrences) {
                    gen.writeFieldName(key);
                    if (AbbreviatedMetadataStream.VERSIONS.equals(key)) {
                        AbbreviatedMetadataStream.versions(parser, gen);
                    } else {
                        AbbreviatedMetadataStream.copy(parser, gen);
                    }
                    break;
                }
                parser.skipChildren();
            }
        }
    }

    /**
     * Open a parser over the packument.
     *
     * @param plain Parse the bytes (plain UTF-8 only) instead of decoded text
     * @return Parser
     * @throws Exception On read error
     */
    private JsonParser parser(final boolean plain) throws Exception {
        final JsonParser parser;
        if (plain) {
            parser = FACTORY.createParser(this.source.call());
        } else {
            parser = FACTORY.createParser(this.open());
        }
        return parser;
    }

    /**
     * Open the packument as text. Decoding through a Reader replaces invalid
     * UTF-8 with U+FFFD instead of failing the document, as 2.2.10 did; a
     * leading byte order mark is skipped.
     *
     * @return Packument text
     * @throws Exception On read error
     */
    private Reader open() throws Exception {
        final PushbackReader reader = new PushbackReader(
            new InputStreamReader(this.source.call(), StandardCharsets.UTF_8)
        );
        final int first = reader.read();
        if (first != -1 && first != '\uFEFF') {
            reader.unread(first);
        }
        return reader;
    }

    /**
     * Copy the {@code time} object and read its {@code modified}; the parser
     * is on the object.
     *
     * @param parser Parser
     * @param gen Where the object is copied
     * @param summary Where a shape problem is recorded
     * @return Modified timestamp or null when absent
     * @throws IOException On unreadable input
     */
    private static String time(
        final JsonParser parser, final JsonGenerator gen, final Summary summary
    ) throws IOException {
        String result = null;
        gen.writeStartObject();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            final String field = parser.currentName();
            gen.writeFieldName(field);
            final JsonToken token = parser.nextToken();
            if ("modified".equals(field)
                && summary.check(token == JsonToken.VALUE_STRING, "time.modified")) {
                result = parser.getText();
            }
            AbbreviatedMetadataStream.copy(parser, gen);
        }
        gen.writeEndObject();
        return result;
    }

    /**
     * Check every version entry is an object; the parser is on
     * {@code versions}.
     *
     * @param parser Parser
     * @param summary Where a shape problem is recorded
     * @throws IOException On unreadable input
     */
    private static void checkVersions(final JsonParser parser, final Summary summary)
        throws IOException {
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            summary.check(parser.nextToken() == JsonToken.START_OBJECT, "versions entry");
            parser.skipChildren();
        }
    }

    /**
     * Write the abbreviated versions object; the parser is on {@code versions}.
     *
     * @param parser Parser
     * @param gen Output
     * @throws IOException On unreadable input
     */
    private static void versions(final JsonParser parser, final JsonGenerator gen)
        throws IOException {
        gen.writeStartObject();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            gen.writeFieldName(parser.currentName());
            parser.nextToken();
            AbbreviatedMetadataStream.version(parser, gen);
        }
        gen.writeEndObject();
    }

    /**
     * Write one version trimmed to the essential fields, in
     * {@link AbbreviatedMetadata#ESSENTIAL_FIELDS} order; the parser is on
     * the version object.
     *
     * @param parser Parser
     * @param gen Output
     * @throws IOException On unreadable input
     */
    private static void version(final JsonParser parser, final JsonGenerator gen)
        throws IOException {
        final Map<String, String> kept = new HashMap<>();
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            final String field = parser.currentName();
            parser.nextToken();
            if (AbbreviatedMetadataStream.ESSENTIAL.contains(field)) {
                final StringWriter raw = new StringWriter();
                try (JsonGenerator sub = FACTORY.createGenerator(raw)) {
                    AbbreviatedMetadataStream.copy(parser, sub);
                }
                kept.put(field, raw.toString());
            } else {
                parser.skipChildren();
            }
        }
        gen.writeStartObject();
        for (final String field : AbbreviatedMetadata.ESSENTIAL_FIELDS) {
            final String value = kept.get(field);
            if (value != null) {
                gen.writeFieldName(field);
                gen.writeRawValue(value);
            }
        }
        gen.writeEndObject();
    }

    /**
     * Copy the value the parser is on, keeping numbers as spelled.
     *
     * @param parser Parser on the first token of the value
     * @param gen Output
     * @throws IOException On unreadable input
     */
    private static void copy(final JsonParser parser, final JsonGenerator gen)
        throws IOException {
        int depth = 0;
        JsonToken token = parser.currentToken();
        do {
            if (token == JsonToken.START_OBJECT || token == JsonToken.START_ARRAY) {
                depth += 1;
            } else if (token == JsonToken.END_OBJECT || token == JsonToken.END_ARRAY) {
                depth -= 1;
            }
            if (token == JsonToken.VALUE_NUMBER_INT || token == JsonToken.VALUE_NUMBER_FLOAT) {
                gen.writeNumber(parser.getText());
            } else {
                gen.copyCurrentEvent(parser);
            }
        } while (depth > 0 && (token = parser.nextToken()) != null);
    }

    /**
     * Reject a packument shape the DOM implementation cannot abbreviate.
     *
     * @param condition Expected condition
     * @param what What was checked
     * @throws IOException When the condition does not hold
     */
    private static void require(final boolean condition, final String what) throws IOException {
        if (!condition) {
            throw new IOException("Unexpected packument shape: " + what);
        }
    }

    /**
     * Characters written to it, until there are more than it holds.
     */
    private static final class Held extends CharArrayWriter {

        /**
         * Most characters held.
         */
        private final int limit;

        /**
         * Whether more than {@link #limit} characters were written.
         */
        private boolean over;

        /**
         * Ctor.
         *
         * @param limit Most characters held
         */
        Held(final int limit) {
            super();
            this.limit = limit;
        }

        /**
         * The characters written.
         *
         * @return Text, null when there were more than it holds
         */
        String value() {
            String result = null;
            if (!this.over) {
                result = this.toString();
            }
            return result;
        }

        @Override
        public void write(final int value) {
            if (this.room(1)) {
                super.write(value);
            }
        }

        @Override
        public void write(final char[] chars, final int off, final int len) {
            if (this.room(len)) {
                super.write(chars, off, len);
            }
        }

        @Override
        public void write(final String str, final int off, final int len) {
            if (this.room(len)) {
                super.write(str, off, len);
            }
        }

        /**
         * Whether {@code len} more characters fit; once they do not, nothing
         * more is held.
         *
         * @param len Characters to write
         * @return True when they are to be held
         */
        private boolean room(final int len) {
            if (!this.over && this.size() + len > this.limit) {
                this.over = true;
                this.reset();
            }
            return !this.over;
        }
    }

    /**
     * Result of the validating scan.
     */
    private static final class Summary {

        /**
         * Last top-level {@code name}, null when absent.
         */
        private String name;

        /**
         * {@code modified} of the last {@code time} object, null when absent.
         */
        private String modified;

        /**
         * Occurrences of {@code time}.
         */
        private int time;

        /**
         * Text of the last {@code time} object, null when it was too long
         * to hold.
         */
        private String times;

        /**
         * Text of the last {@code dist-tags} object, null when it was too
         * long to hold or not an object.
         */
        private String tagged;

        /**
         * Occurrences of {@code dist-tags}.
         */
        private int tags;

        /**
         * Occurrences of {@code versions}.
         */
        private int versions;

        /**
         * First shape problem found, null while there is none.
         */
        private String shape;

        /**
         * Record a shape problem unless one is recorded already.
         *
         * @param condition Expected condition
         * @param what What was checked
         * @return The condition
         */
        private boolean check(final boolean condition, final String what) {
            if (!condition && this.shape == null) {
                this.shape = what;
            }
            return condition;
        }
    }
}

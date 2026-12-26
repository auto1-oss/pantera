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
package com.auto1.pantera.pypi.http;

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.ValueNotFoundException;
import com.auto1.pantera.asto.streams.ContentAsStream;
import com.auto1.pantera.http.fault.Fault.ChecksumAlgo;
import com.auto1.pantera.http.log.EcsLogger;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;

/**
 * Digests the stored project page lists for a file of a PyPI proxy: the
 * {@code hashes} of the file's entry in the PEP 691 JSON page, or the
 * {@code #<algorithm>=<digest>} fragment of its link in the HTML page when
 * no JSON page lists it. The page is the one this proxy stored and gave the
 * clients, so these are the digests a client checks the file against; the
 * cache checks it against them too, whatever the upstream.
 *
 * <p>Never fails: without a stored page, for a file the page does not
 * list, or for a page that cannot be read, nothing is listed and the file
 * is cached unchecked. The page is read as a stream on the blocking stream
 * pool and parsed up to the file's entry, never held in memory whole.</p>
 *
 * @since 2.2.21
 */
final class ListedDigests {

    /**
     * Parser factory; leaves the page stream open, so the rest of the page
     * is drained after the file's entry is found.
     */
    private static final JsonFactory JSON = JsonFactory.builder()
        .disable(StreamReadFeature.AUTO_CLOSE_SOURCE)
        .build();

    /**
     * Algorithms a page may name, by their {@code hashlib} names.
     */
    private static final Map<String, ChecksumAlgo> ALGORITHMS = Map.of(
        "md5", ChecksumAlgo.MD5,
        "sha1", ChecksumAlgo.SHA1,
        "sha256", ChecksumAlgo.SHA256,
        "sha512", ChecksumAlgo.SHA512
    );

    /**
     * Hex length of a digest of each algorithm.
     */
    private static final Map<ChecksumAlgo, Integer> LENGTHS = Map.of(
        ChecksumAlgo.MD5, 32,
        ChecksumAlgo.SHA1, 40,
        ChecksumAlgo.SHA256, 64,
        ChecksumAlgo.SHA512, 128
    );

    /**
     * Storage of the proxy: its project pages and files.
     */
    private final Storage storage;

    /**
     * Ctor.
     *
     * @param storage Storage of the proxy
     */
    ListedDigests(final Storage storage) {
        this.storage = storage;
    }

    /**
     * Digests the stored page of the file's project lists for it.
     *
     * @param path Request path of the file; its last segment is the file name
     * @return Lower-case hex digest by algorithm, empty when none is listed
     */
    CompletionStage<Map<ChecksumAlgo, String>> of(final String path) {
        final String file = path.substring(path.lastIndexOf('/') + 1);
        final Optional<String> project;
        if (file.isEmpty()) {
            project = Optional.empty();
        } else {
            project = new DistFilename(file).project();
        }
        final CompletionStage<Map<ChecksumAlgo, String>> res;
        if (project.isPresent()) {
            // Keys of the pages the proxy stores for /<project>/: the PEP
            // 691 page under <project>.json, the HTML page under <project>.
            final String name = project.get();
            res = this.read(new Key.From(name + ".json"), in -> ListedDigests.fromJson(in, file))
                .thenCompose(
                    json -> {
                        final CompletionStage<Map<ChecksumAlgo, String>> found;
                        if (json.isEmpty()) {
                            found = this.read(
                                new Key.From(name), in -> ListedDigests.fromHtml(in, file)
                            );
                        } else {
                            found = CompletableFuture.completedFuture(json);
                        }
                        return found;
                    }
                );
        } else {
            res = CompletableFuture.completedFuture(Map.of());
        }
        return res;
    }

    /**
     * Read a stored page with a parser.
     *
     * @param key Key of the page
     * @param parser Parser of the page stream
     * @return Digests the parser found; empty when the page is not stored or
     *  cannot be read
     */
    private CompletionStage<Map<ChecksumAlgo, String>> read(
        final Key key, final PageParser parser
    ) {
        return this.storage.value(key)
            .thenCompose(
                content -> new ContentAsStream<Map<ChecksumAlgo, String>>(content).process(
                    in -> {
                        Map<ChecksumAlgo, String> found;
                        try {
                            found = parser.parse(in);
                        } catch (final IOException | RuntimeException ex) {
                            found = Map.of();
                        }
                        ListedDigests.drain(in);
                        return found;
                    }
                )
            )
            .exceptionally(
                err -> {
                    if (!(ListedDigests.cause(err) instanceof ValueNotFoundException)) {
                        EcsLogger.debug("com.auto1.pantera.pypi")
                            .message("Project page unreadable: its digests are not checked")
                            .eventCategory("file")
                            .eventAction("index_digest")
                            .eventOutcome("failure")
                            .field("file.path", key.string())
                            .error(err)
                            .field("log.source", "application")
                            .log();
                    }
                    return Map.of();
                }
            );
    }

    /**
     * Digests of the file's entry in a PEP 691 page.
     *
     * @param in Page stream
     * @param file File name
     * @return Digests, empty when no entry names the file
     * @throws IOException On a page that is no JSON
     */
    private static Map<ChecksumAlgo, String> fromJson(final InputStream in, final String file)
        throws IOException {
        Map<ChecksumAlgo, String> res = Map.of();
        try (JsonParser parser = ListedDigests.JSON.createParser(in)) {
            if (parser.nextToken() == JsonToken.START_OBJECT) {
                while (parser.nextToken() == JsonToken.FIELD_NAME) {
                    final String field = parser.currentName();
                    final JsonToken value = parser.nextToken();
                    if ("files".equals(field) && value == JsonToken.START_ARRAY) {
                        res = ListedDigests.entry(parser, file);
                        break;
                    }
                    parser.skipChildren();
                }
            }
        }
        return res;
    }

    /**
     * Digests of the entry naming the file in a {@code files} array.
     *
     * @param parser Parser past the array start
     * @param file File name
     * @return Digests, empty when no entry names the file
     * @throws IOException On a page that is no JSON
     */
    private static Map<ChecksumAlgo, String> entry(final JsonParser parser, final String file)
        throws IOException {
        Map<ChecksumAlgo, String> res = Map.of();
        while (parser.nextToken() == JsonToken.START_OBJECT) {
            String name = null;
            Map<ChecksumAlgo, String> hashes = Map.of();
            while (parser.nextToken() == JsonToken.FIELD_NAME) {
                final String field = parser.currentName();
                final JsonToken value = parser.nextToken();
                if ("filename".equals(field) && value == JsonToken.VALUE_STRING) {
                    name = parser.getText();
                } else if ("hashes".equals(field) && value == JsonToken.START_OBJECT) {
                    hashes = ListedDigests.hashes(parser);
                } else {
                    parser.skipChildren();
                }
            }
            if (file.equals(name)) {
                res = hashes;
                break;
            }
        }
        return res;
    }

    /**
     * Digests of a {@code hashes} object.
     *
     * @param parser Parser past the object start
     * @return Digests of the algorithms the cache computes
     * @throws IOException On a page that is no JSON
     */
    private static Map<ChecksumAlgo, String> hashes(final JsonParser parser) throws IOException {
        final Map<ChecksumAlgo, String> res = new EnumMap<>(ChecksumAlgo.class);
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            final String name = parser.currentName();
            if (parser.nextToken() == JsonToken.VALUE_STRING) {
                ListedDigests.put(res, name, parser.getText());
            } else {
                parser.skipChildren();
            }
        }
        return res;
    }

    /**
     * Digest in the fragment of the file's link in an HTML page.
     *
     * @param in Page stream
     * @param file File name
     * @return Digest, empty when no link names the file
     * @throws IOException On a read failure
     */
    private static Map<ChecksumAlgo, String> fromHtml(final InputStream in, final String file)
        throws IOException {
        final List<String> names = List.of(file + '#', ListedDigests.encoded(file) + '#');
        final Map<ChecksumAlgo, String> res = new EnumMap<>(ChecksumAlgo.class);
        final BufferedReader reader = new BufferedReader(
            new InputStreamReader(in, StandardCharsets.UTF_8)
        );
        boolean linked = false;
        String line = reader.readLine();
        while (line != null && !linked) {
            for (final String name : names) {
                final int at = ListedDigests.link(line, name);
                if (at >= 0) {
                    final int start = at + name.length();
                    int end = start;
                    while (end < line.length() && ListedDigests.inFragment(line.charAt(end))) {
                        end += 1;
                    }
                    final String fragment = line.substring(start, end);
                    final int equals = fragment.indexOf('=');
                    if (equals > 0) {
                        ListedDigests.put(
                            res, fragment.substring(0, equals), fragment.substring(equals + 1)
                        );
                    }
                    linked = true;
                    break;
                }
            }
            line = reader.readLine();
        }
        return res;
    }

    /**
     * Position of a link target ending in the name: the name right after a
     * slash or the opening quote of the attribute.
     *
     * @param line Line of the page
     * @param name File name followed by {@code #}
     * @return Position of the name, -1 when no link ends in it
     */
    private static int link(final String line, final String name) {
        int at = line.indexOf(name);
        while (at > 0) {
            final char before = line.charAt(at - 1);
            if (before == '/' || before == '"' || before == '\'') {
                break;
            }
            at = line.indexOf(name, at + 1);
        }
        final int res;
        if (at > 0) {
            res = at;
        } else {
            res = -1;
        }
        return res;
    }

    /**
     * Whether a character belongs to a {@code <algorithm>=<digest>} fragment.
     *
     * @param chr Character
     * @return True for letters, digits, {@code _} and {@code =}
     */
    private static boolean inFragment(final char chr) {
        return chr >= 'a' && chr <= 'z' || chr >= 'A' && chr <= 'Z'
            || chr >= '0' && chr <= '9' || chr == '_' || chr == '=';
    }

    /**
     * The file name as a link path segment encodes it: every byte other
     * than letters, digits and {@code -._~} as {@code %XX}.
     *
     * @param file File name
     * @return Encoded name
     */
    private static String encoded(final String file) {
        final StringBuilder res = new StringBuilder(file.length() + 8);
        for (final byte chr : file.getBytes(StandardCharsets.UTF_8)) {
            final boolean plain = chr >= 'a' && chr <= 'z' || chr >= 'A' && chr <= 'Z'
                || chr >= '0' && chr <= '9' || chr == '-' || chr == '.' || chr == '_'
                || chr == '~';
            if (plain) {
                res.append((char) chr);
            } else {
                res.append('%').append(String.format("%02X", chr & 0xff));
            }
        }
        return res.toString();
    }

    /**
     * Keep a digest of an algorithm the cache computes, when it is hex of
     * that algorithm's length.
     *
     * @param digests Digests found
     * @param algorithm Algorithm name as the page gives it
     * @param value Digest as the page gives it
     */
    private static void put(
        final Map<ChecksumAlgo, String> digests, final String algorithm, final String value
    ) {
        final ChecksumAlgo algo = ListedDigests.ALGORITHMS.get(algorithm.toLowerCase(Locale.ROOT));
        if (algo != null) {
            final String hex = value.trim().toLowerCase(Locale.ROOT);
            boolean valid = hex.length() == ListedDigests.LENGTHS.get(algo);
            for (int idx = 0; valid && idx < hex.length(); idx += 1) {
                valid = Character.digit(hex.charAt(idx), 16) >= 0;
            }
            if (valid) {
                digests.put(algo, hex);
            }
        }
    }

    /**
     * Read the rest of a page the parser left, so the storage stream that
     * feeds it completes.
     *
     * @param in Page stream
     */
    private static void drain(final InputStream in) {
        try {
            in.transferTo(OutputStream.nullOutputStream());
        } catch (final IOException ignored) {
            // The stream failed: the read reports it.
        }
    }

    /**
     * Cause of a failure, past the wrappers futures add.
     *
     * @param err Failure
     * @return Cause
     */
    private static Throwable cause(final Throwable err) {
        Throwable res = err;
        while (res instanceof CompletionException && res.getCause() != null) {
            res = res.getCause();
        }
        return res;
    }

    /**
     * Parser of a page stream.
     *
     * @since 2.2.21
     */
    @FunctionalInterface
    private interface PageParser {

        /**
         * Digests the page lists for the file.
         *
         * @param in Page stream
         * @return Digests
         * @throws IOException On a read or parse failure
         */
        Map<ChecksumAlgo, String> parse(InputStream in) throws IOException;
    }
}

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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.fault.Fault.ChecksumAlgo;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link ListedDigests}.
 *
 * @since 2.2.21
 */
final class ListedDigestsTest {

    /**
     * A sha256 digest.
     */
    private static final String SHA256 = "5d".repeat(32);

    /**
     * Another sha256 digest.
     */
    private static final String OTHER = "e3".repeat(32);

    /**
     * An md5 digest.
     */
    private static final String MD5 = "9f".repeat(16);

    @Test
    void findsTheDigestsTheJsonPageListsForTheFile() throws Exception {
        final Storage storage = new InMemoryStorage();
        ListedDigestsTest.store(
            storage, "foo-bar.json",
            "{\"meta\":{\"api-version\":\"1.1\"},\"name\":\"foo-bar\",\"files\":["
                + "{\"filename\":\"foo_bar-1.0.tar.gz\",\"url\":\"/r/packages/aa/foo_bar-1.0.tar.gz\","
                + "\"hashes\":{\"sha256\":\"" + ListedDigestsTest.OTHER + "\"}},"
                + "{\"core-metadata\":{\"sha256\":\"" + ListedDigestsTest.OTHER + "\"},"
                + "\"hashes\":{\"sha256\":\"" + ListedDigestsTest.SHA256.toUpperCase(java.util.Locale.ROOT)
                + "\",\"md5\":\"" + ListedDigestsTest.MD5 + "\",\"blake2b_256\":\"" + "ab".repeat(32) + "\"},"
                + "\"yanked\":\"see {notes} \\\"here\\\"\","
                + "\"filename\":\"foo_bar-1.0-py3-none-any.whl\",\"url\":\"/r/packages/bb/foo_bar-1.0-py3-none-any.whl\"}"
                + "],\"versions\":[\"1.0\"]}"
        );
        MatcherAssert.assertThat(
            "the file's own digests, not those of another file or of its metadata",
            ListedDigestsTest.listed(storage, "/packages/bb/foo_bar-1.0-py3-none-any.whl"),
            Matchers.equalTo(
                Map.of(ChecksumAlgo.SHA256, ListedDigestsTest.SHA256, ChecksumAlgo.MD5, ListedDigestsTest.MD5)
            )
        );
    }

    @Test
    void findsTheDigestTheHtmlPageListsWhenNoJsonPageIsStored() throws Exception {
        final Storage storage = new InMemoryStorage();
        ListedDigestsTest.store(
            storage, "torch",
            "<!DOCTYPE html><html><body>\n"
                + "<a href=\"/r/packages/aa/torch-2.0.0-cp311-none-any.whl#sha256="
                + ListedDigestsTest.OTHER + "\">torch-2.0.0-cp311-none-any.whl</a><br/>\n"
                + "<a href=\"/r/packages/bb/torch-2.1.0%2Bcpu-cp311-none-any.whl#sha256="
                + ListedDigestsTest.SHA256 + "\" data-requires-python=\"&gt;=3.8\">"
                + "torch-2.1.0+cpu-cp311-none-any.whl</a><br/>\n</body></html>\n"
        );
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(storage, "/packages/bb/torch-2.1.0+cpu-cp311-none-any.whl"),
            Matchers.equalTo(Map.of(ChecksumAlgo.SHA256, ListedDigestsTest.SHA256))
        );
    }

    @Test
    void listsNothingForAFileThePageDoesNotList() throws Exception {
        final Storage storage = new InMemoryStorage();
        ListedDigestsTest.store(
            storage, "pkg.json",
            "{\"files\":[{\"filename\":\"pkg-1.0.tar.gz\",\"hashes\":{\"sha256\":\""
                + ListedDigestsTest.SHA256 + "\"}}]}"
        );
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(storage, "/packages/aa/pkg-2.0.tar.gz"),
            Matchers.anEmptyMap()
        );
    }

    @Test
    void listsNothingWithoutAStoredPage() throws Exception {
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(new InMemoryStorage(), "/packages/aa/pkg-1.0.tar.gz"),
            Matchers.anEmptyMap()
        );
    }

    @Test
    void listsNothingForAPageThatCannotBeRead() throws Exception {
        final Storage storage = new InMemoryStorage();
        ListedDigestsTest.store(storage, "pkg.json", "{\"files\":[{\"filename\":\"pkg-1.0.tar.gz\",");
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(storage, "/packages/aa/pkg-1.0.tar.gz"),
            Matchers.anEmptyMap()
        );
    }

    @Test
    void leavesOutADigestOfTheWrongLength() throws Exception {
        final Storage storage = new InMemoryStorage();
        ListedDigestsTest.store(
            storage, "pkg.json",
            "{\"files\":[{\"filename\":\"pkg-1.0.tar.gz\",\"hashes\":{\"sha256\":\"abc\",\"md5\":\""
                + ListedDigestsTest.MD5 + "\"}}]}"
        );
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(storage, "/packages/aa/pkg-1.0.tar.gz"),
            Matchers.equalTo(Map.of(ChecksumAlgo.MD5, ListedDigestsTest.MD5))
        );
    }

    @Test
    void listsNothingForAPathThatNamesNoDistribution() throws Exception {
        MatcherAssert.assertThat(
            ListedDigestsTest.listed(new InMemoryStorage(), "/packages/aa/"),
            Matchers.anEmptyMap()
        );
    }

    /**
     * Digests listed for a path.
     * @param storage Storage
     * @param path Request path of the file
     * @return Digests
     * @throws Exception On a failure
     */
    private static Map<ChecksumAlgo, String> listed(final Storage storage, final String path)
        throws Exception {
        return new ListedDigests(storage).of(path).toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    /**
     * Store a page.
     * @param storage Storage
     * @param key Key
     * @param page Page
     */
    private static void store(final Storage storage, final String key, final String page) {
        storage.save(
            new Key.From(key), new Content.From(page.getBytes(StandardCharsets.UTF_8))
        ).join();
    }
}

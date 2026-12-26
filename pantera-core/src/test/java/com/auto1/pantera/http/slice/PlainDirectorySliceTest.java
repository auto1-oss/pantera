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
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link PlainDirectorySlice}.
 * @since 2.2.21
 */
final class PlainDirectorySliceTest {

    /**
     * Storage with two files in a directory.
     */
    private Storage storage;

    @BeforeEach
    void setUp() {
        this.storage = new InMemoryStorage();
        this.storage.save(new Key.From("dir", "a.bin"), new Content.From(new byte[]{1})).join();
        this.storage.save(new Key.From("dir", "sub", "b.bin"), new Content.From(new byte[]{2}))
            .join();
    }

    @Test
    void listsKeysOnePerLineAsPlainText() {
        final Response rsp = this.get("/dir/", Headers.EMPTY);
        MatcherAssert.assertThat(
            "status", rsp.status(), new IsEqual<>(RsStatus.OK)
        );
        MatcherAssert.assertThat(
            "content type", rsp.headers().values("Content-Type"),
            new IsEqual<>(java.util.List.of("text/plain"))
        );
        MatcherAssert.assertThat(
            "body is the keys, one per line",
            new String(rsp.body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>("dir/a.bin\ndir/sub/b.bin")
        );
    }

    @Test
    void listsRoot() {
        MatcherAssert.assertThat(
            "root lists everything",
            new String(this.get("/", Headers.EMPTY).body().asBytes(), StandardCharsets.UTF_8),
            new IsEqual<>("dir/a.bin\ndir/sub/b.bin")
        );
    }

    @Test
    void browserGetsNotFoundSoHtmlIndexCanFollow() {
        MatcherAssert.assertThat(
            this.get(
                "/dir/", Headers.from("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
            ).status(),
            new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @Test
    void wildcardAcceptIsListed() {
        MatcherAssert.assertThat(
            this.get("/dir/", Headers.from("Accept", "*/*")).status(),
            new IsEqual<>(RsStatus.OK)
        );
    }

    @Test
    void pathWithoutTrailingSlashIsNotAListing() {
        MatcherAssert.assertThat(
            this.get("/dir", Headers.EMPTY).status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    private Response get(final String path, final Headers headers) {
        return new PlainDirectorySlice(this.storage).response(
            new RequestLine(RqMethod.GET, path), headers, Content.EMPTY
        ).join();
    }
}

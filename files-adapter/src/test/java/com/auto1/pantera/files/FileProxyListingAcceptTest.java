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
package com.auto1.pantera.files;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A file-proxy listing honours {@code Accept}: {@code application/json} gets
 * the JSON listing, {@code text/html} (q-values parsed) is left to the HTML
 * index (a 404 here), anything else gets the plain list. On a tie the
 * default stays: HTML when it is asked for.
 *
 * @since 2.2.21
 */
final class FileProxyListingAcceptTest {

    @ParameterizedTest
    @ValueSource(strings = {
        "application/json",
        "application/json, text/html;q=0.5",
        "text/html;q=0.4, application/json;q=0.9",
        "application/json;q=0.1, text/html;q=0"
    })
    void jsonIsAnsweredWithTheJsonListing(final String accept) throws Exception {
        final Response rsp = FileProxyListingAcceptTest.list(accept);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "content type",
            rsp.headers().values("Content-Type"), new IsEqual<>(List.of("application/json"))
        );
        MatcherAssert.assertThat(
            "the keys of the cache as a JSON array",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new IsEqual<>("[\"tools/a.zip\"]")
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "text/html",
        "text/html, application/json;q=0.5",
        "application/json;q=0.5, text/html;q=0.5",
        "application/json, text/html"
    })
    void htmlIsLeftToTheHtmlIndex(final String accept) throws Exception {
        MatcherAssert.assertThat(
            "404, so that the HTML index follows",
            FileProxyListingAcceptTest.list(accept).status(), new IsEqual<>(RsStatus.NOT_FOUND)
        );
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "*/*",
        "text/html;q=0, */*",
        "application/json;q=0",
        "text/html;q=0, application/json;q=0",
        "text/plain"
    })
    void otherwiseThePlainListing(final String accept) throws Exception {
        final Response rsp = FileProxyListingAcceptTest.list(accept);
        MatcherAssert.assertThat("status", rsp.status(), new IsEqual<>(RsStatus.OK));
        MatcherAssert.assertThat(
            "content type",
            rsp.headers().values("Content-Type"), new IsEqual<>(List.of("text/plain"))
        );
        MatcherAssert.assertThat(
            "the keys, one per line",
            new String(rsp.body().asBytesFuture().get(30, TimeUnit.SECONDS), StandardCharsets.UTF_8),
            new IsEqual<>("tools/a.zip")
        );
    }

    @Test
    void noAcceptIsThePlainListing() throws Exception {
        MatcherAssert.assertThat(
            "content type",
            FileProxyListingAcceptTest.list(null).headers().values("Content-Type"),
            new IsEqual<>(List.of("text/plain"))
        );
    }

    private static Response list(final String accept) throws Exception {
        final Storage storage = new InMemoryStorage();
        storage.save(new Key.From("tools/a.zip"), new Content.From(new byte[] {1})).join();
        return new FileProxySlice(
            (line, headers, body) -> CompletableFuture.completedFuture(
                ResponseBuilder.internalError().build()
            ),
            com.auto1.pantera.asto.cache.Cache.NOP, Optional.empty(), "files_proxy",
            "file-proxy", NoopCooldownService.INSTANCE, "http://upstream.example.com/",
            Optional.of(storage)
        ).response(
            new RequestLine(RqMethod.GET, "/tools/"),
            accept == null ? Headers.EMPTY : Headers.from("Accept", accept), Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
    }
}

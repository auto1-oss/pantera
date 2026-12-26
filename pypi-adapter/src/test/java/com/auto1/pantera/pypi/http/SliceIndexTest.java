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
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.headers.ContentLength;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.http.hm.ResponseAssert;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.RsStatus;
import org.apache.commons.codec.digest.DigestUtils;
import org.cactoos.map.MapEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Test for {@link SliceIndex}.
 */
class SliceIndexTest {

    /**
     * Full path header name.
     */
    private static final String HDR_FULL_PATH = "X-FullPath";

    private Storage storage;

    @BeforeEach
    void init() {
        this.storage = new InMemoryStorage();
    }

    @Test
    void returnsIndexListForRoot() {
        final String path = "abc/abc-0.1.tar.gz";
        final byte[] bytes = "abc".getBytes();
        this.storage.save(new Key.From(path), new Content.From(bytes)).join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(new MapEntry<>(path, bytes))
        );
    }

    @Test
    void returnsIndexListForRootWithFullPathHeader() {
        final byte[] bytes = "qwerty".getBytes();
        this.storage.save(new Key.From("abc/abc-0.1.tar.gz"), new Content.From(bytes))
            .join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/"),
                Headers.from(SliceIndexTest.HDR_FULL_PATH, "/username/pypi"),
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(new MapEntry<>("username/pypi/abc/abc-0.1.tar.gz", bytes))
        );
    }

    @Test
    void returnsIndexList() {
        final String gzip = "def/def-0.1.tar.gz";
        final String wheel = "def/def-0.2.whl";
        this.storage.save(new Key.From(gzip), new Content.From(gzip.getBytes())).join();
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();
        this.storage.save(
            new Key.From("ghi", "jkl", "hij-0.3.whl"), new Content.From("000".getBytes())
        ).join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/def"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(gzip, gzip.getBytes()), new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    @Test
    void returnsIndexListWithFullPathHeader() {
        final byte[] one = "1".getBytes();
        this.storage.save(new Key.From("def/def-0.1.tar.gz"), new Content.From(one))
            .join();
        final byte[] two = "2".getBytes();
        this.storage.save(new Key.From("def/def-0.2.whl"), new Content.From(two)).join();
        this.storage.save(
            new Key.From("ghi", "jkl", "hij-0.3.whl"), new Content.From("3".getBytes())
        ).join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/def"),
                Headers.from(SliceIndexTest.HDR_FULL_PATH, "/username/repo/def"),
                Content.EMPTY
            ).join(),
                SliceIndexTest.html(
                    new MapEntry<>("username/repo/def/def-0.1.tar.gz", one),
                    new MapEntry<>("username/repo/def/def-0.2.whl", two)
                )
        );
    }

    @Test
    void returnsIndexListForMixedItems() {
        final String rqline = "abc";
        final String one = "abc/file.txt";
        final String two = "abc/folder_one/file.txt";
        final String three = "abc/folder_two/abc/file.txt";
        this.storage.save(new Key.From(two), new Content.From(two.getBytes())).join();
        this.storage.save(new Key.From(one), new Content.From(one.getBytes())).join();
        this.storage.save(new Key.From(three), new Content.From(three.getBytes()))
            .join();
        this.storage.save(
            new Key.From("def", "ghi", "hij-0.3.whl"), new Content.From("sd".getBytes())
        ).join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", String.format("/%s", rqline)),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                    new MapEntry<>(one, one.getBytes()),
                    new MapEntry<>(two, two.getBytes()),
                    new MapEntry<>(three, three.getBytes())
                )
        );
    }

    @Test
    void returnsIndexListForMixedItemsWithFullPath() {
        final byte[] one = "a".getBytes();
        final byte[] two = "b".getBytes();
        final byte[] three = "c".getBytes();
        this.storage.save(new Key.From("abc/folder_one/file.txt"), new Content.From(one)).join();
        this.storage.save(new Key.From("abc/file.txt"), new Content.From(two)).join();
        this.storage.save(new Key.From("abc/folder_two/abc/file.txt"), new Content.From(three))
            .join();
        this.storage.save(
            new Key.From("def", "ghi", "hij-0.3.whl"), new Content.From("w".getBytes())
        ).join();
        new SliceIndex(this.storage).response(
            new RequestLine("GET", "/abc"),
            Headers.from(SliceIndexTest.HDR_FULL_PATH, "/username/pypi/abc"),
            Content.EMPTY
        );
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/abc"),
                Headers.from(SliceIndexTest.HDR_FULL_PATH, "/username/pypi/abc"),
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>("username/pypi/abc/file.txt", two),
                new MapEntry<>("username/pypi/abc/folder_one/file.txt", one),
                new MapEntry<>("username/pypi/abc/folder_two/abc/file.txt", three)
            )
        );
    }

    @Test
    void returnsIndexListForEmptyStorage() {
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/def"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            RsStatus.NOT_FOUND
        );
    }

    @Test
    void returnsIndexListForEmptyStorageWithFullPath() {
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/def"),
                Headers.from(SliceIndexTest.HDR_FULL_PATH, "/username/pypi/def"),
                Content.EMPTY
            ).join(),
            RsStatus.NOT_FOUND
        );
    }

    @Test
    void returnsStatusAndHeaders() {
        final String path = "some";
        this.storage.save(
            new Key.From(path, "abc-0.0.1.tar.gz"), new Content.From(new byte[]{})
        ).join();
        Response r = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/"), Headers.EMPTY, Content.EMPTY
        ).join();
        ResponseAssert.check(r, RsStatus.OK, ContentType.html(), new ContentLength(178));
    }

    @Test
    void returnsIndexFromPypiFolder() {
        // Create artifact in standard location
        final String packageName = "mypackage";
        this.storage.save(
            new Key.From(packageName, "0.1.0", "mypackage-0.1.0.whl"),
            new Content.From("content".getBytes())
        ).join();
        
        // Create index in .pypi/ folder structure
        final String indexHtml = "<!DOCTYPE html>\n<html>\n  <body>\n<a href=\"0.1.0/mypackage-0.1.0.whl#sha256=abc\">mypackage-0.1.0.whl</a><br/>\n</body>\n</html>";
        this.storage.save(
            new Key.From(".pypi", packageName, packageName + ".html"),
            new Content.From(indexHtml.getBytes())
        ).join();
        
        Response r = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/" + packageName),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        
        ResponseAssert.check(r, RsStatus.OK, ContentType.html());
    }

    @Test
    void returnsRepoIndexFromPypiFolder() {
        // Create artifacts
        this.storage.save(
            new Key.From("package1", "0.1.0", "package1-0.1.0.whl"),
            new Content.From("content1".getBytes())
        ).join();
        this.storage.save(
            new Key.From("package2", "0.2.0", "package2-0.2.0.whl"),
            new Content.From("content2".getBytes())
        ).join();
        
        // Create repo-level index in .pypi/simple.html
        final String simpleHtml = "<!DOCTYPE html>\n<html>\n  <body>\n<a href=\"package1/\">package1</a><br/>\n<a href=\"package2/\">package2</a><br/>\n</body>\n</html>";
        this.storage.save(
            new Key.From(".pypi", "simple.html"),
            new Content.From(simpleHtml.getBytes())
        ).join();
        
        Response r = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        
        ResponseAssert.check(r, RsStatus.OK, ContentType.html());
    }

    @Test
    void returnsRepoIndexFromPypiFolderForSimplePath() {
        this.storage.save(
            new Key.From(".pypi", "simple.html"),
            new Content.From("<html></html>".getBytes())
        ).join();
        Response r = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        ResponseAssert.check(r, RsStatus.OK, ContentType.html());
    }

    @Test
    void returnsPackageIndexFromPypiFolderForSimplePath() {
        final String packageName = "pkg";
        this.storage.save(
            new Key.From(".pypi", packageName, packageName + ".html"),
            new Content.From("<html></html>".getBytes())
        ).join();
        Response r = new SliceIndex(this.storage).response(
            new RequestLine("GET", String.format("/simple/%s/", packageName)),
            Headers.EMPTY,
            Content.EMPTY
        ).join();
        ResponseAssert.check(r, RsStatus.OK, ContentType.html());
    }

    @Test
    void returnsIndexListForSimplePackageWhenFallbackUsed() {
        final String gzip = "def/def-0.1.tar.gz";
        final String wheel = "def/def-0.2.whl";
        this.storage.save(new Key.From(gzip), new Content.From(gzip.getBytes())).join();
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/def/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(gzip, gzip.getBytes()),
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    @Test
    void normalizesPackageNameWithHyphens() {
        // Package stored with normalized name (hyphens)
        final String normalized = "sm-pipelines";
        final String gzip = normalized + "/" + normalized + "-0.1.0.tar.gz";
        final String wheel = normalized + "/" + normalized + "-0.2.0.whl";
        this.storage.save(new Key.From(gzip), new Content.From(gzip.getBytes())).join();
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();

        // Request with hyphens should work
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/sm-pipelines/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(gzip, gzip.getBytes()),
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );

        // Request with underscores should also work (normalized to hyphens)
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/sm_pipelines/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(gzip, gzip.getBytes()),
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );

        // Request with mixed case should also work (normalized to lowercase)
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/SM-Pipelines/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(gzip, gzip.getBytes()),
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    @Test
    void normalizesPackageNameWithUnderscores() {
        // Package stored with normalized name (underscores become hyphens)
        final String normalized = "my-package";
        final String wheel = normalized + "/" + normalized + "-1.0.0.whl";
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();

        // Request with underscores should find the hyphenated storage path
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/my_package/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    @Test
    void normalizesPackageNameWithDots() {
        // Package stored with normalized name (dots become hyphens)
        final String normalized = "my-package";
        final String wheel = normalized + "/" + normalized + "-1.0.0.whl";
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();

        // Request with dots should find the hyphenated storage path
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/my.package/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    // ----------------------------------------------------------------
    // PEP 691 JSON Simple API — regression tests for the "pip fails
    // with JSONDecodeError on hosted packages" bug. The old code path
    // served the persisted .pypi/<pkg>/<pkg>.html file verbatim for
    // any Accept header, so a JSON request received HTML bytes with
    // a Content-Type: application/vnd.pypi.simple.v1+json header.
    // ----------------------------------------------------------------

    @Test
    void jsonLinksAFileOfThePackageFolderRelativeToIt() {
        // A file stored directly in the package folder (the layout before
        // version folders): the JSON URL is relative to /<pkg>/, so it is
        // the file name, not <pkg>/<file>.
        this.storage.save(
            new Key.From("def", "def-0.1.tar.gz"), new Content.From("def".getBytes())
        ).join();
        final javax.json.JsonObject parsed = javax.json.Json.createReader(
            new java.io.StringReader(
                readBody(
                    new SliceIndex(this.storage).response(
                        new RequestLine("GET", "/def/"),
                        Headers.from("Accept", "application/vnd.pypi.simple.v1+json"),
                        Content.EMPTY
                    ).join()
                )
            )
        ).readObject();
        org.hamcrest.MatcherAssert.assertThat(
            parsed.getJsonArray("files").getJsonObject(0).getString("url"),
            new org.hamcrest.core.StringStartsWith("def-0.1.tar.gz#sha256=")
        );
    }

    @Test
    void jsonRequestRegeneratesInsteadOfServingCachedHtml() {
        // Arrange: package has both a persisted HTML index AND files
        // underneath it. The bug: JSON requests returned the HTML.
        final String packageName = "hello";
        final byte[] wheel = "content".getBytes();
        this.storage.save(
            new Key.From(packageName, "0.2.0", "hello-0.2.0-py3-none-any.whl"),
            new Content.From(wheel)
        ).join();
        this.storage.save(
            new Key.From(".pypi", packageName, packageName + ".html"),
            new Content.From("<html><body>CACHED HTML</body></html>".getBytes())
        ).join();

        final Response resp = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/" + packageName + "/"),
            Headers.from("Accept", "application/vnd.pypi.simple.v1+json"),
            Content.EMPTY
        ).join();

        final String body = readBody(resp);
        // Must be JSON, not the cached HTML
        org.junit.jupiter.api.Assertions.assertFalse(
            body.contains("CACHED HTML"),
            "JSON request must NOT return cached HTML bytes"
        );
        org.junit.jupiter.api.Assertions.assertFalse(
            body.trim().startsWith("<"),
            "JSON request must not start with '<' (this is the exact "
                + "failure pip reports: JSONDecodeError at line 1 col 1)"
        );
        // Validate it actually parses as JSON and has the PEP 691 shape
        final javax.json.JsonObject parsed = javax.json.Json.createReader(
            new java.io.StringReader(body)
        ).readObject();
        org.junit.jupiter.api.Assertions.assertEquals(
            "hello", parsed.getString("name")
        );
        org.junit.jupiter.api.Assertions.assertNotNull(
            parsed.getJsonObject("meta"),
            "PEP 691 response must carry a meta.api-version"
        );
        org.junit.jupiter.api.Assertions.assertFalse(
            parsed.getJsonArray("files").isEmpty(),
            "JSON response must include the hosted wheel file"
        );
    }

    @Test
    void htmlRequestStillServesCachedHtml() {
        // Non-regression: HTML clients must keep using the fast path
        // that reads the persisted cache verbatim.
        final String packageName = "hello";
        this.storage.save(
            new Key.From(packageName, "0.2.0", "hello-0.2.0-py3-none-any.whl"),
            new Content.From("content".getBytes())
        ).join();
        final String cachedHtml =
            "<!DOCTYPE html>\n<html>\n<body>CACHED HTML BODY</body>\n</html>";
        this.storage.save(
            new Key.From(".pypi", packageName, packageName + ".html"),
            new Content.From(cachedHtml.getBytes())
        ).join();

        final Response resp = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/" + packageName + "/"),
            Headers.EMPTY,
            Content.EMPTY
        ).join();

        final String body = readBody(resp);
        org.junit.jupiter.api.Assertions.assertTrue(
            body.contains("CACHED HTML BODY"),
            "HTML clients must still receive the persisted cache verbatim"
        );
    }

    @Test
    void versionedHtmlRequestIsAnsweredWithTheVersionedHtmlType() {
        // R35: PEP 691 -- a client asking for the versioned HTML
        // serialization (v1 or the latest alias) gets the versioned type,
        // not the legacy text/html.
        this.storage.save(
            new Key.From("hello", "0.2.0", "hello-0.2.0-py3-none-any.whl"),
            new Content.From("content".getBytes())
        ).join();
        for (final String accept : new String[] {
            "application/vnd.pypi.simple.latest+html",
            "application/vnd.pypi.simple.v1+html",
        }) {
            final Response resp = new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/hello/"),
                Headers.from("Accept", accept),
                Content.EMPTY
            ).join();
            org.hamcrest.MatcherAssert.assertThat(
                accept,
                resp.headers().values("Content-Type"),
                new org.hamcrest.core.IsEqual<>(
                    java.util.List.of("application/vnd.pypi.simple.v1+html; charset=utf-8")
                )
            );
        }
    }

    @Test
    void plainHtmlRequestKeepsTextHtml() {
        this.storage.save(
            new Key.From("hello", "0.2.0", "hello-0.2.0-py3-none-any.whl"),
            new Content.From("content".getBytes())
        ).join();
        org.hamcrest.MatcherAssert.assertThat(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/hello/"),
                Headers.from("Accept", "text/html"),
                Content.EMPTY
            ).join().headers().values("Content-Type"),
            new org.hamcrest.core.IsEqual<>(java.util.List.of("text/html; charset=utf-8"))
        );
    }

    @Test
    void jsonRequestWithoutCacheGeneratesDynamically() {
        // No persisted HTML, only raw files. The JSON generator path
        // must still produce valid JSON for the hosted package.
        final String packageName = "hello";
        this.storage.save(
            new Key.From(packageName, "0.2.0", "hello-0.2.0.tar.gz"),
            new Content.From("sdist".getBytes())
        ).join();

        final Response resp = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/" + packageName + "/"),
            Headers.from("Accept", "application/vnd.pypi.simple.v1+json"),
            Content.EMPTY
        ).join();

        final String body = readBody(resp);
        final javax.json.JsonObject parsed = javax.json.Json.createReader(
            new java.io.StringReader(body)
        ).readObject();
        org.junit.jupiter.api.Assertions.assertEquals("hello", parsed.getString("name"));
        org.junit.jupiter.api.Assertions.assertEquals(
            1, parsed.getJsonArray("files").size()
        );
        // S3 from code review: verify the self-healing cache actually
        // persisted the JSON to storage so the next request takes the
        // fast path. The fire-and-forget save runs on the current
        // thread in the InMemoryStorage test fixture, so it completes
        // before we assert here.
        org.junit.jupiter.api.Assertions.assertTrue(
            this.storage.exists(
                new Key.From(".pypi", packageName, packageName + ".json")
            ).join(),
            "self-healing cache must persist the generated JSON to storage"
        );
    }

    private static String readBody(final Response resp) {
        final java.util.concurrent.CompletableFuture<byte[]> future =
            new java.util.concurrent.CompletableFuture<>();
        resp.body().subscribe(
            new org.reactivestreams.Subscriber<java.nio.ByteBuffer>() {
                private final java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream();
                @Override
                public void onSubscribe(final org.reactivestreams.Subscription s) {
                    s.request(Long.MAX_VALUE);
                }
                @Override
                public void onNext(final java.nio.ByteBuffer buf) {
                    final byte[] arr = new byte[buf.remaining()];
                    buf.get(arr);
                    this.out.write(arr, 0, arr.length);
                }
                @Override
                public void onError(final Throwable t) {
                    future.completeExceptionally(t);
                }
                @Override
                public void onComplete() {
                    future.complete(this.out.toByteArray());
                }
            }
        );
        return new String(future.join(), java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    void normalizesPackageNameWithMixedSeparators() {
        // Package stored with normalized name (all separators become single hyphen)
        final String normalized = "my-super-package";
        final String wheel = normalized + "/" + normalized + "-2.0.0.whl";
        this.storage.save(new Key.From(wheel), new Content.From(wheel.getBytes())).join();

        // Request with mixed separators should find the normalized storage path
        ResponseAssert.check(
            new SliceIndex(this.storage).response(
                new RequestLine("GET", "/simple/My._Super__Package/"),
                Headers.EMPTY,
                Content.EMPTY
            ).join(),
            SliceIndexTest.html(
                new MapEntry<>(wheel, wheel.getBytes())
            )
        );
    }

    @SafeVarargs
    private static byte[] html(final Map.Entry<String, byte[]>... items) {
        return
            String.format(
                "<!DOCTYPE html>\n<html>\n  <body>\n%s\n</body>\n</html>",
                Stream.of(items).map(
                    item -> String.format(
                        "<a href=\"/%s#sha256=%s\">%s</a><br/>", item.getKey(),
                        DigestUtils.sha256Hex(item.getValue()),
                        Stream.of(item.getKey().split("/"))
                            .reduce((first, second) -> second).orElse("")
                    )
                ).collect(Collectors.joining())
            ).getBytes();
    }


    @Test
    void dynamicJsonCarriesPep700VersionsAndSize() {
        this.storage.save(
            new Key.From("hello", "0.2.0", "hello-0.2.0.tar.gz"),
            new Content.From("sdist".getBytes())
        ).join();
        final Response resp = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/hello/"),
            Headers.from("Accept", "application/vnd.pypi.simple.v1+json"),
            Content.EMPTY
        ).join();
        final javax.json.JsonObject parsed = javax.json.Json.createReader(
            new java.io.StringReader(readBody(resp))
        ).readObject();
        org.junit.jupiter.api.Assertions.assertEquals(
            "[\"0.2.0\"]", parsed.getJsonArray("versions").toString(),
            "versions must be present (PEP 700)"
        );
        org.junit.jupiter.api.Assertions.assertEquals(
            5L,
            parsed.getJsonArray("files").getJsonObject(0).getJsonNumber("size").longValue(),
            "size must be present (PEP 700)"
        );
    }

    @Test
    void indexResponsesVaryOnAccept() {
        // The same URL serves HTML or PEP 691 JSON depending on Accept, so a
        // shared cache must key on it (B93).
        this.storage.save(
            new Key.From("hello", "0.2.0", "hello-0.2.0.tar.gz"),
            new Content.From("sdist".getBytes())
        ).join();
        final Response generated = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/hello/"), Headers.EMPTY, Content.EMPTY
        ).join();
        readBody(generated);
        final Response cached = new SliceIndex(this.storage).response(
            new RequestLine("GET", "/simple/hello/"), Headers.EMPTY, Content.EMPTY
        ).join();
        readBody(cached);
        org.junit.jupiter.api.Assertions.assertEquals(
            java.util.List.of("Accept"), generated.headers().values("Vary"),
            "a generated index must carry Vary: Accept"
        );
        org.junit.jupiter.api.Assertions.assertEquals(
            java.util.List.of("Accept"), cached.headers().values("Vary"),
            "a persisted index must carry Vary: Accept"
        );
    }
}

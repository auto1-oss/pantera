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

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.headers.Accept;
import com.auto1.pantera.http.headers.ContentType;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.vertx.VertxSliceServer;
import io.vertx.reactivex.core.Vertx;
import io.vertx.reactivex.core.buffer.Buffer;
import io.vertx.reactivex.ext.web.client.HttpResponse;
import io.vertx.reactivex.ext.web.client.WebClient;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

/**
 * Tests for files adapter.
 * @since 0.5
 */
final class FileSliceITCase {

    /**
     * The host to send requests to.
     */
    private static final String HOST = "localhost";

    /**
     * User the client signs in as.
     */
    private static final String USER = "alice";

    /**
     * Password of the user.
     */
    private static final String PASSWORD = "secret";

    /**
     * The port of slice server.
     */
    private int port;

    /**
     * Vertx instance.
     */
    private Vertx vertx;

    /**
     * Storage for server.
     */
    private Storage storage;

    /**
     * Slice server.
     */
    private VertxSliceServer server;

    @BeforeEach
    void setUp() {
        this.vertx = Vertx.vertx();
        this.storage = new InMemoryStorage();
        // A repository serves no one without credentials unless its
        // anonymous access is on: every request below signs in, as a
        // real client does.
        this.server = new VertxSliceServer(
            this.vertx,
            new FilesSlice(
                this.storage,
                Policy.FREE,
                new Authentication.Single(FileSliceITCase.USER, FileSliceITCase.PASSWORD),
                FilesSlice.ANY_REPO,
                Optional.empty()
            )
        );
        this.port = this.server.start();
    }

    @AfterEach
    void tearDown() {
        this.server.stop();
        this.vertx.close();
    }

    @Test
    void testUploadFile() throws Exception {
        final String hello = "Hello world!!!";
        final WebClient web = WebClient.create(this.vertx);
        web.put(this.port, FileSliceITCase.HOST, "/hello.txt")
            .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
            .rxSendBuffer(Buffer.buffer(hello.getBytes()))
            .blockingGet();
        MatcherAssert.assertThat(
            new String(
                new BlockingStorage(this.storage).value(new Key.From("hello.txt")),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(hello)
        );
    }

    @Test
    void testUploadFileWithComplexName() throws Exception {
        final String hello = "Hello world!!!!";
        final WebClient web = WebClient.create(this.vertx);
        web.put(this.port, FileSliceITCase.HOST, "/hello/world.txt")
            .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
            .rxSendBuffer(Buffer.buffer(hello.getBytes()))
            .blockingGet();
        MatcherAssert.assertThat(
            new String(
                new BlockingStorage(this.storage).value(new Key.From("hello/world.txt")),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(hello)
        );
    }

    @Test
    void testDownloadsFilesWithComplexName() throws Exception {
        final String hello = "Hellooo world!!";
        final WebClient web = WebClient.create(this.vertx);
        final String hellot = "hello/world1.txt";
        new BlockingStorage(this.storage).save(new Key.From(hellot), hello.getBytes());
        MatcherAssert.assertThat(
            new String(
                web.get(this.port, FileSliceITCase.HOST, String.format("/%s", hellot))
                    .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
                    .rxSend()
                    .blockingGet()
                    .bodyAsBuffer()
                    .getBytes(),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(hello)
        );
    }

    @Test
    void testDownloadsFile() throws Exception {
        final String hello = "Hello world!!";
        final WebClient web = WebClient.create(this.vertx);
        final String hellot = "hello1.txt";
        new BlockingStorage(this.storage).save(new Key.From(hellot), hello.getBytes());
        MatcherAssert.assertThat(
            new String(
                web.get(this.port, FileSliceITCase.HOST, "/hello1.txt")
                    .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
                    .rxSend()
                    .blockingGet()
                    .bodyAsBuffer()
                    .getBytes(),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(hello)
        );
    }

    @ParameterizedTest
    @ValueSource (strings = { "/foo/bar", "/foo/bar/" })
    void testBlobListInPlainText(final String uri) {
        final WebClient web = WebClient.create(this.vertx);
        final BlockingStorage sto = new BlockingStorage(this.storage);
        final String fone = "foo/bar/file1.txt";
        sto.save(new Key.From(fone), "file 1 content".getBytes());
        final String ftwo = "foo/bar/file2.txt";
        sto.save(new Key.From(ftwo), "file 2 content".getBytes());
        final String fthree = "foo/bar/file3.txt";
        sto.save(new Key.From(fthree), "file 3 content".getBytes());
        final HttpResponse<Buffer> response = web.get(this.port, FileSliceITCase.HOST, uri)
            .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
            .putHeader(Accept.NAME, FilesSlice.PLAIN_TEXT)
            .rxSend()
            .blockingGet();
        MatcherAssert.assertThat(
            "Blobs should be listed in plain text.",
            new String(
                response.bodyAsBuffer().getBytes(),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(
                String.join("\n", fone, ftwo, fthree)
            )
        );
        MatcherAssert.assertThat(
            "Content type should be in plain text.",
            response.headers().get(ContentType.NAME),
            new IsEqual<>(FilesSlice.PLAIN_TEXT)
        );
    }

    @ParameterizedTest
    @ValueSource (strings = { "/foo/barz", "/foo/barz/" })
    void testBlobListInHmlText(final String uri) {
        final WebClient web = WebClient.create(this.vertx);
        final BlockingStorage sto = new BlockingStorage(this.storage);
        sto.save(new Key.From("foo/barz/file1.txt"), "Content 1".getBytes());
        sto.save(new Key.From("foo/barz/file2.txt"), "Content 2".getBytes());
        sto.save(new Key.From("foo/barz/file3.txt"), "Content 3".getBytes());
        final HttpResponse<Buffer> response = web.get(this.port, FileSliceITCase.HOST, uri)
            .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
            .putHeader(Accept.NAME, FilesSlice.HTML_TEXT)
            .rxSend()
            .blockingGet();
        MatcherAssert.assertThat(
            "Blobs should be listed in HTML text.",
            new String(
                response.bodyAsBuffer().getBytes(),
                StandardCharsets.UTF_8
            ),
            new IsEqual<>(
                String.join(
                    "\n",
                    "<!DOCTYPE html>",
                    "<html>",
                    "  <head><meta charset=\"utf-8\"/></head>",
                    "  <body>",
                    "    <ul>",
                    "      <li><a href=\"/foo/barz/file1.txt\">foo/barz/file1.txt</a></li>",
                    "      <li><a href=\"/foo/barz/file2.txt\">foo/barz/file2.txt</a></li>",
                    "      <li><a href=\"/foo/barz/file3.txt\">foo/barz/file3.txt</a></li>",
                    "    </ul>",
                    "  </body>",
                    "</html>"
                )
            )
        );
        MatcherAssert.assertThat(
            "Content type should be in HTML text.",
            response.headers().get(ContentType.NAME),
            new IsEqual<>(FilesSlice.HTML_TEXT)
        );
    }

    @Test
    void testDeletesFile() throws Exception {
        final String hello = "Hello world!";
        final WebClient web = WebClient.create(this.vertx);
        final String hellot = "hell.txt";
        new BlockingStorage(this.storage).save(new Key.From(hellot), hello.getBytes());
        web.delete(this.port, FileSliceITCase.HOST, "/hell.txt")
            .basicAuthentication(FileSliceITCase.USER, FileSliceITCase.PASSWORD)
            .rxSend()
            .blockingGet();
        MatcherAssert.assertThat(
            new BlockingStorage(this.storage).exists(new Key.From(hellot)),
            new IsEqual<>(false)
        );
    }
}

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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.client.jetty.JettyClientSlices;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.vertx.VertxSliceServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.vertx.reactivex.core.Vertx;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.GZIPInputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A module archive through Pantera's own HTTP client ({@link JettyClientSlices})
 * and HTTP server ({@link VertxSliceServer}): the client's body feeds the
 * re-pack, and a client of the server never gets a whole archive that was
 * refused.
 *
 * @since 2.2.21
 */
@Timeout(120)
final class ModuleArchiveJettyTest {

    /**
     * A file large enough to stream in many chunks.
     */
    private static final byte[] BIG = Tgz.noise(17L, 3 * 1024 * 1024);

    /**
     * Directory of the storage.
     */
    @TempDir
    Path dir;

    /**
     * Upstream.
     */
    private HttpServer upstream;

    /**
     * HTTP clients.
     */
    private JettyClientSlices clients;

    /**
     * Archive the upstream serves.
     */
    private byte[] archive;

    /**
     * Whether the upstream sends it without a length.
     */
    private boolean chunked;

    @BeforeEach
    void start() throws IOException {
        this.archive = new Tgz().dir(ModuleFixture.TOP)
            .file(ModuleFixture.TOP + "big.bin", ModuleArchiveJettyTest.BIG)
            .file(ModuleFixture.TOP + "main.tf", "module code\n")
            .bytes();
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext("/", this::answer);
        this.upstream.start();
        this.clients = new JettyClientSlices();
        this.clients.start();
    }

    @AfterEach
    void stop() {
        this.clients.stop();
        this.upstream.stop(0);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void jettyBodyRepacked(final boolean nolength) throws Exception {
        this.chunked = nolength;
        final Response res = this.clients.http("127.0.0.1", this.upstream.getAddress().getPort())
            .response(
                new RequestLine(RqMethod.GET, "/example-org/net/tar.gz/v1"), Headers.EMPTY,
                Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        final List<ByteBuffer> chunks = new StripTopDirectory(res.body()).start()
            .get(30, TimeUnit.SECONDS).toList().blockingGet();
        final java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        for (final ByteBuffer buf : chunks) {
            final byte[] bytes = new byte[buf.remaining()];
            buf.get(bytes);
            out.write(bytes);
        }
        final Tgz.Read read = Tgz.read(out.toByteArray());
        MatcherAssert.assertThat(
            "without the top directory", read.names(),
            new IsEqual<>(List.of("file big.bin", "file main.tf"))
        );
        MatcherAssert.assertThat(
            "the large file is whole",
            Arrays.equals(read.files().get("big.bin"), ModuleArchiveJettyTest.BIG),
            new IsEqual<>(true)
        );
    }

    @Test
    void archiveServedWhole() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new FileStorage(this.dir));
        fix.archive = () -> ModuleFixture.tgz(this.archive);
        final HttpResponse<byte[]> res = ModuleArchiveJettyTest.get(fix);
        MatcherAssert.assertThat("served", res.statusCode(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "whole",
            Arrays.equals(
                Tgz.read(res.body()).files().get("big.bin"), ModuleArchiveJettyTest.BIG
            ),
            new IsEqual<>(true)
        );
        fix.awaitStored();
        MatcherAssert.assertThat(
            "the archive served is the one stored",
            Arrays.equals(fix.stored().orElseThrow(), res.body()), new IsEqual<>(true)
        );
    }

    @Test
    void refusedArchiveNeverReachesTheClientWhole() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new FileStorage(this.dir));
        fix.archive = () -> ModuleFixture.tgz(
            new Tgz().dir(ModuleFixture.TOP)
                .file(ModuleFixture.TOP + "big.bin", ModuleArchiveJettyTest.BIG)
                .special(ModuleFixture.TOP + "pipe", TarConstants.LF_FIFO)
                .bytes()
        );
        try {
            final HttpResponse<byte[]> res = ModuleArchiveJettyTest.get(fix);
            Assertions.assertThrows(
                IOException.class,
                () -> {
                    try (InputStream in = new GZIPInputStream(
                        new ByteArrayInputStream(res.body())
                    )) {
                        in.transferTo(OutputStream.nullOutputStream());
                    }
                },
                "what the client received is not a whole archive"
            );
        } catch (final IOException broken) {
            MatcherAssert.assertThat(
                "the client sees the answer broken off", broken.getMessage() != null,
                new IsEqual<>(true)
            );
        }
        // The cache writer sees the failure before the server breaks the
        // answer off, and commits only on a body that ended whole.
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
        MatcherAssert.assertThat("no event", fix.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void smallRefusedArchiveAnswers502() throws Exception {
        final ModuleFixture fix = new ModuleFixture(new FileStorage(this.dir));
        fix.archive = () -> ModuleFixture.tgz(
            new Tgz().dir(ModuleFixture.TOP).file(ModuleFixture.TOP + "../evil.tf", "x").bytes()
        );
        final HttpResponse<byte[]> res = ModuleArchiveJettyTest.get(fix);
        MatcherAssert.assertThat("bad gateway", res.statusCode(), new IsEqual<>(502));
        MatcherAssert.assertThat(
            "the registry error document",
            new String(res.body(), java.nio.charset.StandardCharsets.UTF_8)
                .contains("an entry name has a '..' segment"),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("nothing stored", fix.anythingStored(), new IsEqual<>(false));
    }

    /**
     * Ask the archive through a Vert.x server in front of the repository.
     *
     * @param fix Repository
     * @return Answer
     * @throws Exception On failure
     */
    private static HttpResponse<byte[]> get(final ModuleFixture fix) throws Exception {
        final Vertx vertx = Vertx.vertx();
        final VertxSliceServer server = new VertxSliceServer(vertx, fix.slice());
        try {
            final int port = server.start();
            return HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(
                    URI.create(
                        String.format(
                            "http://127.0.0.1:%d/modules/example/net/aws/1.0.0.tar.gz", port
                        )
                    )
                ).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
        } finally {
            server.close();
            vertx.close();
        }
    }

    private void answer(final HttpExchange exchange) throws IOException {
        exchange.sendResponseHeaders(200, this.chunked ? 0 : this.archive.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(this.archive);
        }
    }
}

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
import com.auto1.pantera.asto.Key;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.fs.FileStorage;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.jetty.JettyClientSlices;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.TestPgpKeys;
import com.auto1.pantera.vertx.VertxSliceServer;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.reactivex.Flowable;
import io.vertx.reactivex.core.Vertx;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A provider package fetched through Pantera's own HTTP client
 * ({@link JettyClientSlices}) from a local HTTP server: a forged package is
 * broken off before the client has all the bytes its {@code Content-Length}
 * promises, and when nothing was sent yet Pantera's HTTP server
 * ({@link VertxSliceServer}) answers 502. The Jetty client ends every body with an empty chunk, which the
 * test doubles of the other tests do not send unless told to.
 *
 * @since 2.2.21
 */
@Timeout(120)
final class ProviderPackageJettyTest {

    /**
     * Package name.
     */
    private static final String ZIP = "terraform-provider-demo_1.0.0_linux_amd64.zip";

    /**
     * Sums name.
     */
    private static final String SUMS = "terraform-provider-demo_1.0.0_SHA256SUMS";

    /**
     * Publisher's key.
     */
    private static TestPgpKeys publisher;

    /**
     * Directory of the storage.
     */
    @TempDir
    Path dir;

    /**
     * Registry and download host.
     */
    private HttpServer upstream;

    /**
     * HTTP clients of the repository.
     */
    private JettyClientSlices clients;

    /**
     * The repository.
     */
    private Slice slice;

    /**
     * Storage of the repository.
     */
    private Storage storage;

    /**
     * Events queued.
     */
    private final Queue<ArtifactEvent> events = new ConcurrentLinkedQueue<>();

    /**
     * The package the publisher signed.
     */
    private byte[] genuine = ProviderPackageJettyTest.bytes(512 * 1024, 7);

    /**
     * The package the download host serves.
     */
    private byte[] served;

    /**
     * Whether the download host sends the package without a length.
     */
    private boolean chunked;

    /**
     * Whether the download host declares an empty package.
     */
    private boolean empty;

    @BeforeAll
    static void keys() {
        ProviderPackageJettyTest.publisher = TestPgpKeys.generate("publisher@example.com");
    }

    @BeforeEach
    void start() throws IOException {
        this.served = this.genuine;
        this.upstream = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.upstream.createContext("/", this::answer);
        this.upstream.start();
        this.clients = new JettyClientSlices();
        this.clients.start();
        this.storage = new FileStorage(this.dir);
        this.slice = new TerraformProxySlice(
            this.clients, URI.create(this.base()), this.storage, "tf",
            NoopCooldownService.INSTANCE, new WatchedKeyring(), new InMemoryShasumPins(),
            Set.of("127.0.0.1"), Optional.of(this.events), () -> Duration.ZERO
        );
    }

    @AfterEach
    void stop() {
        this.clients.stop();
        this.upstream.stop(0);
    }

    @Test
    void jettyClientEndsBodiesWithAnEmptyChunk() throws Exception {
        final Response res = this.clients.http("127.0.0.1", this.upstream.getAddress().getPort())
            .response(
                new RequestLine(RqMethod.GET, "/files/" + ZIP), Headers.EMPTY, Content.EMPTY
            ).get(30, TimeUnit.SECONDS);
        final List<Integer> sizes = Flowable.fromPublisher(res.body())
            .map(ByteBuffer::remaining).toList().blockingGet();
        MatcherAssert.assertThat(
            "the last chunk is empty: a check that holds back the last chunk must skip it",
            sizes.get(sizes.size() - 1), new IsEqual<>(0)
        );
    }

    @Test
    void genuinePackageServedAndStored() throws Exception {
        final Response res = this.get();
        MatcherAssert.assertThat("served", res.status(), new IsEqual<>(RsStatus.OK));
        final ProviderPackageSliceTest.Received got =
            ProviderPackageSliceTest.Received.of(res.body()).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "whole", got.hex(), new IsEqual<>(ProviderPackageJettyTest.sha(this.genuine))
        );
        final Key key = new Key.From("providers/example/demo/1.0.0/" + ZIP);
        for (int tick = 0; tick < 500 && !this.storage.exists(key).join(); ++tick) {
            Thread.sleep(20L);
        }
        MatcherAssert.assertThat("stored", this.storage.exists(key).join(), new IsEqual<>(true));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void forgedPackageBrokenOffBeforeItsLastByte(final boolean nolength) throws Exception {
        this.chunked = nolength;
        this.served = ProviderPackageJettyTest.bytes(this.genuine.length, 11);
        this.assertBrokenOff();
        MatcherAssert.assertThat(
            "nothing stored",
            this.storage.exists(new Key.From("providers/example/demo/1.0.0/" + ZIP)).join(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("no event", this.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void emptyPackageRefusedFromItsDeclaredLength() throws Exception {
        this.empty = true;
        final String slot = RequestReasons.instance().open();
        final Response res = this.slice.response(
            new RequestLine(RqMethod.GET, "/providers/example/demo/1.0.0/" + ZIP),
            new Headers().add(RequestReasons.SLOT_HEADER, slot), Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
        res.body().asBytesFuture().get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat("refused", res.status(), new IsEqual<>(RsStatus.FORBIDDEN));
        MatcherAssert.assertThat(
            "why", RequestReasons.instance().close(slot), new IsEqual<>(Optional.of("tampered"))
        );
        MatcherAssert.assertThat(
            "nothing stored",
            this.storage.exists(new Key.From("providers/example/demo/1.0.0/" + ZIP)).join(),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat("no event", this.events.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void forgedSmallPackageBrokenOffBeforeItsLastByte() throws Exception {
        this.genuine = ProviderPackageJettyTest.bytes(3000, 7);
        this.served = ProviderPackageJettyTest.bytes(3000, 11);
        this.assertBrokenOff();
    }

    @Test
    void forgedPackageFoundBeforeAnyByteAnswers502() throws Exception {
        this.genuine = ProviderPackageJettyTest.bytes(3000, 7);
        this.served = ProviderPackageJettyTest.bytes(3000, 11);
        final Vertx vertx = Vertx.vertx();
        final VertxSliceServer server = new VertxSliceServer(vertx, this.slice);
        try {
            final int port = server.start();
            final HttpResponse<byte[]> res = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(
                    URI.create(
                        String.format(
                            "http://127.0.0.1:%d/providers/example/demo/1.0.0/%s", port, ZIP
                        )
                    )
                ).GET().build(),
                HttpResponse.BodyHandlers.ofByteArray()
            );
            MatcherAssert.assertThat(
                "the head was not sent yet: a bad gateway", res.statusCode(), new IsEqual<>(502)
            );
            MatcherAssert.assertThat(
                "to be retried", res.headers().firstValue("Retry-After").isPresent(),
                new IsEqual<>(true)
            );
        } finally {
            server.close();
            vertx.close();
        }
    }

    /**
     * Ask for the package and check it is broken off before its last byte.
     *
     * @throws Exception On a failure
     */
    private void assertBrokenOff() throws Exception {
        final Response res = this.get();
        final long promised = res.headers().values("Content-Length").stream()
            .findFirst().map(Long::parseLong).orElse((long) this.served.length);
        final ProviderPackageSliceTest.Received got =
            ProviderPackageSliceTest.Received.of(res.body()).get(30, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the body fails", got.error().isPresent(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "before the client has every byte it was promised",
            got.size() < promised, new IsEqual<>(true)
        );
    }

    private Response get() throws Exception {
        return this.slice.response(
            new RequestLine(RqMethod.GET, "/providers/example/demo/1.0.0/" + ZIP),
            Headers.EMPTY, Content.EMPTY
        ).get(30, TimeUnit.SECONDS);
    }

    private String base() {
        return "http://127.0.0.1:" + this.upstream.getAddress().getPort();
    }

    private void answer(final HttpExchange exchange) throws IOException {
        final String path = exchange.getRequestURI().getPath();
        final byte[] sums = (ProviderPackageJettyTest.sha(this.genuine) + "  " + ZIP + "\n")
            .getBytes(StandardCharsets.US_ASCII);
        if ("/v1/providers/example/demo/versions".equals(path)) {
            ProviderPackageJettyTest.send(
                exchange,
                Json.createObjectBuilder().add(
                    "versions",
                    Json.createArrayBuilder().add(
                        Json.createObjectBuilder()
                            .add("version", "1.0.0")
                            .add("protocols", Json.createArrayBuilder().add("5.0"))
                            .add(
                                "platforms",
                                Json.createArrayBuilder().add(
                                    Json.createObjectBuilder()
                                        .add("os", "linux").add("arch", "amd64")
                                )
                            )
                    )
                ).build().toString().getBytes(StandardCharsets.UTF_8),
                false
            );
        } else if ("/v1/providers/example/demo/1.0.0/download/linux/amd64".equals(path)) {
            final String files = this.base() + "/files/";
            ProviderPackageJettyTest.send(
                exchange,
                Json.createObjectBuilder()
                    .add("protocols", Json.createArrayBuilder().add("5.0"))
                    .add("os", "linux")
                    .add("arch", "amd64")
                    .add("filename", ZIP)
                    .add("download_url", files + ZIP)
                    .add("shasums_url", files + SUMS)
                    .add("shasums_signature_url", files + SUMS + ".sig")
                    .add("shasum", ProviderPackageJettyTest.sha(this.genuine))
                    .add(
                        "signing_keys",
                        Json.createObjectBuilder().add(
                            "gpg_public_keys",
                            Json.createArrayBuilder().add(
                                Json.createObjectBuilder()
                                    .add("key_id", publisher.keyIdHex())
                                    .add(
                                        "ascii_armor",
                                        new String(publisher.armored(), StandardCharsets.US_ASCII)
                                    )
                            )
                        )
                    ).build().toString().getBytes(StandardCharsets.UTF_8),
                false
            );
        } else if (path.equals("/files/" + SUMS)) {
            ProviderPackageJettyTest.send(exchange, sums, false);
        } else if (path.equals("/files/" + SUMS + ".sig")) {
            ProviderPackageJettyTest.send(exchange, publisher.sign(sums), false);
        } else if (path.equals("/files/" + ZIP) && this.empty) {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        } else if (path.equals("/files/" + ZIP)) {
            ProviderPackageJettyTest.send(exchange, this.served, this.chunked);
        } else {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        }
    }

    private static void send(final HttpExchange exchange, final byte[] body, final boolean chunked)
        throws IOException {
        exchange.sendResponseHeaders(200, chunked ? 0 : body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static byte[] bytes(final int size, final int seed) {
        final byte[] res = new byte[size];
        for (int idx = 0; idx < size; ++idx) {
            res[idx] = (byte) (idx * seed);
        }
        return res;
    }

    private static String sha(final byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (final java.security.NoSuchAlgorithmException err) {
            throw new IllegalStateException(err);
        }
    }
}

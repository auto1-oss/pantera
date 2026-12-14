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
package com.auto1.pantera;

import com.amihaiemil.eoyaml.Yaml;
import com.auto1.pantera.http.headers.ClientBaseUrlSettings;
import com.auto1.pantera.http.headers.ClientBaseUrlSettingsRegistry;
import com.auto1.pantera.jetty.http3.EchoSlice;
import com.auto1.pantera.jetty.http3.Http3Server;
import com.auto1.pantera.jetty.http3.Http3TestClient;
import com.auto1.pantera.settings.MetricsContext;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HTTP/3 round trips over real QUIC through the entry chain of a repository port
 * ({@link VertxMain#http3Entry}): the access-log wrapper and {@code BaseSlice} in front
 * of a slice that echoes what it received, with the request-size limit and request
 * timeout of the listener.
 *
 * @since 2.2.21
 */
@Timeout(value = 2L, unit = TimeUnit.MINUTES)
final class Http3EntryRoundTripTest {

    /**
     * Request-size limit of the test listener.
     */
    private static final long LIMIT = 1024L * 1024L;

    /**
     * Request timeout of the test listener.
     */
    private static final Duration TIMEOUT = Duration.ofMillis(300L);

    /**
     * Server.
     */
    private Http3Server server;

    /**
     * Client.
     */
    private Http3TestClient client;

    /**
     * Slice behind the entry chain.
     */
    private EchoSlice echo;

    /**
     * Listener port.
     */
    private int port;

    @BeforeEach
    void init() throws Exception {
        ClientBaseUrlSettingsRegistry.install(
            () -> new ClientBaseUrlSettings(true, List.of(), "", "auto")
        );
        final int port = Http3TestClient.freePort();
        this.port = port;
        final EchoSlice slice = new EchoSlice();
        this.echo = slice;
        final MetricsContext mctx = new MetricsContext(Yaml.createYamlMappingBuilder().build());
        this.server = new Http3Server(
            (peer, span) -> VertxMain.http3Entry(mctx, slice, peer, span),
            port, Http3TestClient.serverTls(), () -> Http3EntryRoundTripTest.LIMIT,
            Http3EntryRoundTripTest.TIMEOUT
        );
        this.server.start();
        this.client = Http3TestClient.connect(port);
    }

    @AfterEach
    void stop() throws Exception {
        this.client.close();
        this.server.stop();
        ClientBaseUrlSettingsRegistry.uninstall();
    }

    @Test
    void sliceSeesQueryAndHost() throws Exception {
        final Http3TestClient.Reply reply = this.client.send("GET", "/echo?q=a%26b&r");
        MatcherAssert.assertThat(
            "target", reply.header("X-Echo-Target"), new IsEqual<>("/echo?q=a%26b&r")
        );
        MatcherAssert.assertThat(
            "Host", reply.header("X-Echo-Host"), Matchers.startsWith("127.0.0.1:")
        );
    }

    @Test
    void passesAuthorizationThrough() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/echo", HttpFields.build().put("Authorization", "Basic YWxpY2U6cHc=")
                ),
                null
            ).header("X-Echo-Authorization"),
            new IsEqual<>("Basic YWxpY2U6cHc=")
        );
    }

    @Test
    void clientAddressIsThePeerEvenWithForwardedFor() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/echo", HttpFields.build().put("X-Forwarded-For", "203.0.113.9")
                ),
                null
            ).header("X-Echo-Client-Ip"),
            new IsEqual<>("127.0.0.1")
        );
    }

    @Test
    void clientBaseIsHttpsOnTheAuthorityDespiteForwardedHeaders() throws Exception {
        // init() trusts forwarded headers, as a deployment behind a proxy does on its
        // HTTP/1.1 listener; on HTTP/3 they are the client's own.
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "GET", "/base",
                    HttpFields.build()
                        .put("X-Forwarded-Proto", "http")
                        .put("X-Forwarded-Host", "evil.example.com")
                        .put("X-Forwarded-Prefix", "/evil")
                ),
                null
            ).header("X-Echo-Base"),
            new IsEqual<>("https://127.0.0.1:" + this.port + "/repo")
        );
    }

    @Test
    void refusesParentSegmentLikeHttp1() throws Exception {
        MatcherAssert.assertThat(
            this.client.send("GET", "/repo/%2e%2e/secret").status(), new IsEqual<>(400)
        );
    }

    @Test
    void sliceThatThrowsInTheChainAnswers500() throws Exception {
        MatcherAssert.assertThat(this.client.send("GET", "/throw").status(), new IsEqual<>(500));
    }

    @Test
    void failedFutureInTheChainAnswers500() throws Exception {
        MatcherAssert.assertThat(this.client.send("GET", "/fail").status(), new IsEqual<>(500));
    }

    @Test
    void refusesDeclaredBodyOverTheLimit() throws Exception {
        final Http3TestClient.Reply reply = this.client.send(
            this.client.request(
                "PUT", "/upload",
                HttpFields.build().put(
                    "Content-Length", String.valueOf(Http3EntryRoundTripTest.LIMIT + 1L)
                )
            ),
            new byte[(int) Http3EntryRoundTripTest.LIMIT + 1]
        );
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(413));
        MatcherAssert.assertThat(
            "message", new String(reply.body(), StandardCharsets.UTF_8),
            Matchers.containsString("exceeds the configured limit of 1048576 bytes")
        );
    }

    @Test
    void refusesUndeclaredBodyOverTheLimit() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request("POST", "/upload", HttpFields.EMPTY),
                new byte[(int) Http3EntryRoundTripTest.LIMIT * 2]
            ).status(),
            new IsEqual<>(413)
        );
    }

    @Test
    void acceptsBodyAtTheLimit() throws Exception {
        final byte[] body = EchoSlice.generate((int) Http3EntryRoundTripTest.LIMIT);
        MatcherAssert.assertThat(
            EchoSlice.sha256(
                this.client.send(this.client.request("PUT", "/upload", HttpFields.EMPTY), body)
                    .body()
            ),
            new IsEqual<>(EchoSlice.sha256(body))
        );
    }

    @Test
    void answers503WhenTheSliceDoesNotAnswerInTime() throws Exception {
        final Http3TestClient.Reply reply = this.client.send("GET", "/never");
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(503));
        MatcherAssert.assertThat(
            "message", new String(reply.body(), StandardCharsets.UTF_8),
            new IsEqual<>("Processing timed out after 300 ms")
        );
    }

    @Test
    void answers503WhenTheSliceDoesNotAnswerASmallUploadInTime() throws Exception {
        MatcherAssert.assertThat(
            this.client.send(
                this.client.request(
                    "PUT", "/never", HttpFields.build().put(HttpHeader.CONTENT_LENGTH, "10")
                ),
                new byte[10]
            ).status(),
            new IsEqual<>(503)
        );
    }

    @Test
    void smallUploadIsTimedFromItsLastByte() throws Exception {
        // As on HTTP/1.1: a small declared body is read whole first, and the request
        // timeout starts once it is in. A client slower than the timeout to send it
        // is not answered 503 for that.
        final Http3TestClient.Exchange exchange = this.client.open(
            this.client.request(
                "PUT", "/upload", HttpFields.build().put(HttpHeader.CONTENT_LENGTH, "10")
            ),
            false
        );
        Thread.sleep(Http3EntryRoundTripTest.TIMEOUT.toMillis() * 3L);
        exchange.upload(java.nio.ByteBuffer.wrap(EchoSlice.generate(10)), 0L);
        exchange.resume();
        final Http3TestClient.Reply reply = exchange.reply()
            .get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
        MatcherAssert.assertThat("length", reply.header("X-Echo-Length"), new IsEqual<>("10"));
    }

    @Test
    void sliceThatReadsTheBodyAndDoesNotAnswerGets503AndItsReadEnds() throws Exception {
        MatcherAssert.assertThat(
            "status",
            this.client.send(
                this.client.request(
                    "PUT", "/read-never", HttpFields.build().put(HttpHeader.CONTENT_LENGTH, "10")
                ),
                new byte[10]
            ).status(),
            new IsEqual<>(503)
        );
        MatcherAssert.assertThat(
            "the read ended with the body",
            this.echo.outcome().get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS),
            Matchers.nullValue()
        );
    }

    @Test
    void streamedUploadIsNotCutByTheRequestTimeout() throws Exception {
        // A body of at least PANTERA_BODY_BUFFER_THRESHOLD (1 MiB by default) is
        // streamed to the slice, without the request timeout, as on HTTP/1.1.
        final byte[] body = EchoSlice.generate((int) Http3EntryRoundTripTest.LIMIT);
        final Http3TestClient.Exchange exchange = this.client.start(
            this.client.request(
                "PUT", "/hold",
                HttpFields.build().put(HttpHeader.CONTENT_LENGTH, String.valueOf(body.length))
            ),
            body
        );
        Thread.sleep(Http3EntryRoundTripTest.TIMEOUT.toMillis() * 3L);
        this.echo.release();
        final Http3TestClient.Reply reply = exchange.reply()
            .get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        MatcherAssert.assertThat("status", reply.status(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "digest", reply.header("X-Echo-Sha256"), new IsEqual<>(EchoSlice.sha256(body))
        );
    }
}

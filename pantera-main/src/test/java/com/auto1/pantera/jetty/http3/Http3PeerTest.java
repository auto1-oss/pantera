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
package com.auto1.pantera.jetty.http3;

import com.auto1.pantera.asto.Concatenation;
import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import java.lang.management.ManagementFactory;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpHeader;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.eclipse.jetty.http3.server.internal.HTTP3SessionServer;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

/**
 * The HTTP/3 bridge hands the address of the QUIC peer to the slice factory, and reads
 * a request body only when the slice asks for it. Uses fake sessions; the real
 * round trips over QUIC are in {@link Http3ServerTest}.
 */
final class Http3PeerTest {

    @Test
    void passesQuicPeerToSliceFactory() throws Exception {
        final AtomicReference<String> seen = new AtomicReference<>("unset");
        final Http3Server server = Http3PeerTest.server(
            peer -> {
                seen.set(peer);
                return new OkSlice();
            }
        );
        final Stream.Server stream = Http3PeerTest.stream(
            new InetSocketAddress(InetAddress.getByName("198.51.100.7"), 4433)
        );
        final Stream.Server.Listener listener = server.listener().onRequest(
            (Session.Server) stream.getSession(), Http3PeerTest.get()
        );
        listener.onRequest(stream, Http3PeerTest.get());
        MatcherAssert.assertThat(seen.get(), new IsEqual<>("198.51.100.7"));
    }

    @Test
    void unknownPeerIsNull() {
        MatcherAssert.assertThat(
            Http3Server.peer(Http3PeerTest.stream(null)),
            new IsNull<>()
        );
    }

    @Test
    void unresolvedPeerIsNull() {
        MatcherAssert.assertThat(
            Http3Server.peer(
                Http3PeerTest.stream(InetSocketAddress.createUnresolved("example.invalid", 1))
            ),
            new IsNull<>()
        );
    }

    @Test
    void bodyIsNotReadUntilTheSliceAsks() throws Exception {
        final Recorder rec = new Recorder();
        final Http3Server server = Http3PeerTest.server(peer -> new OkSlice());
        final Stream.Server stream = Http3PeerTest.stream(null, rec);
        server.listener().onRequest((Session.Server) stream.getSession(), Http3PeerTest.get())
            .onRequest(stream, Http3PeerTest.put());
        MatcherAssert.assertThat("answered", rec.status.get(), new IsEqual<>(200));
        MatcherAssert.assertThat("not read", rec.demanded.get(), new IsEqual<>(false));
    }

    @Test
    void bodyIsDemandedWhenTheSliceReads() throws Exception {
        final Recorder rec = new Recorder();
        final Http3Server server = Http3PeerTest.server(
            peer -> (line, headers, body) -> body.asBytesFuture()
                .thenApply(bytes -> ResponseBuilder.ok().build())
        );
        final Stream.Server stream = Http3PeerTest.stream(null, rec);
        server.listener().onRequest((Session.Server) stream.getSession(), Http3PeerTest.get())
            .onRequest(stream, Http3PeerTest.put());
        MatcherAssert.assertThat(rec.demanded.get(), new IsEqual<>(true));
    }

    @Test
    void failedSliceIsAnswered500() throws Exception {
        final Recorder rec = new Recorder();
        final Http3Server server = Http3PeerTest.server(
            peer -> (line, headers, body) -> CompletableFuture.failedFuture(
                new IllegalStateException("boom")
            )
        );
        final Stream.Server stream = Http3PeerTest.stream(null, rec);
        server.listener().onRequest((Session.Server) stream.getSession(), Http3PeerTest.get())
            .onRequest(stream, Http3PeerTest.get());
        MatcherAssert.assertThat(rec.status.get(), new IsEqual<>(500));
    }

    @Test
    void unreadableHeadIsAnswered400() {
        final Recorder rec = new Recorder();
        final Stream.Server stream = Http3PeerTest.stream(null, rec);
        ((HTTP3SessionServer.Listener) Http3PeerTest.server(peer -> new OkSlice()).listener())
            .onStreamFailure(
                stream,
                new HttpException.RuntimeException(400, "Duplicate pseudo header :path")
            );
        MatcherAssert.assertThat(rec.status.get(), new IsEqual<>(400));
    }

    /**
     * A small body is read whole before the slice runs, but memory for it must come from
     * the bytes that arrive, not from the size the client declares: the head is read
     * before any authentication. The request declares just under the buffering threshold
     * and sends no DATA; the allocations of the thread that reads its head are measured.
     */
    @Test
    void declaredSmallBodyThatIsNotSentReservesNoMemory() {
        final long threshold = 8L << 20;
        final com.sun.management.ThreadMXBean threads =
            (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        final long thread = Thread.currentThread().threadId();
        Http3PeerTest.exchange(threshold).onRequest(
            Http3PeerTest.stream(null), Http3PeerTest.put(1L)
        );
        final long before = threads.getThreadAllocatedBytes(thread);
        Http3PeerTest.exchange(threshold).onRequest(
            Http3PeerTest.stream(null), Http3PeerTest.put(threshold - 1L)
        );
        final long allocated = threads.getThreadAllocatedBytes(thread) - before;
        // A buffer sized from the declared length takes at least 1 MiB (the cap of the
        // size hint); reading the head takes a few KiB. The bound is 4x below the cap.
        MatcherAssert.assertThat(
            allocated, Matchers.lessThan(Concatenation.MAX_PREALLOCATION / 4L)
        );
    }

    /**
     * Server that is never started: its listener is driven with fake streams, with no
     * request timeout to schedule.
     * @param slices Slice factory
     * @return Server
     */
    private static Http3Server server(final Function<String, Slice> slices) {
        return new Http3Server(
            (peer, span) -> slices.apply(peer), 0, null, () -> Long.MAX_VALUE, Duration.ZERO
        );
    }

    private static HeadersFrame put() {
        return new HeadersFrame(
            new MetaData.Request(
                "PUT", HttpURI.from("https://localhost/x"), HttpVersion.HTTP_3,
                HttpFields.EMPTY
            ),
            false
        );
    }

    /**
     * Exchange that buffers a body declared below the threshold, with no timeout.
     * @param threshold Declared size from which a body is streamed
     * @return Exchange
     */
    private static Http3Exchange exchange(final long threshold) {
        return new Http3Exchange(
            (peer, span) -> new OkSlice(), () -> Long.MAX_VALUE,
            new Http3Exchange.Timer(Duration.ZERO, threshold, null)
        );
    }

    private static HeadersFrame put(final long declared) {
        return new HeadersFrame(
            new MetaData.Request(
                "PUT", HttpURI.from("https://localhost/x"), HttpVersion.HTTP_3,
                HttpFields.build().put(HttpHeader.CONTENT_LENGTH, Long.toString(declared))
            ),
            false
        );
    }

    private static HeadersFrame get() {
        return new HeadersFrame(
            new MetaData.Request(
                "GET", HttpURI.from("https://localhost/x"), HttpVersion.HTTP_3,
                HttpFields.EMPTY
            ),
            true
        );
    }

    private static Stream.Server stream(final SocketAddress remote) {
        return Http3PeerTest.stream(remote, new Recorder());
    }

    /**
     * Records what the fake stream was asked to do.
     */
    private static final class Recorder {
        final AtomicReference<Integer> status = new AtomicReference<>();
        final AtomicReference<Boolean> demanded = new AtomicReference<>(false);
    }

    private static Stream.Server stream(final SocketAddress remote, final Recorder rec) {
        final Session session = (Session) Proxy.newProxyInstance(
            Http3PeerTest.class.getClassLoader(),
            new Class<?>[] {Session.Server.class},
            (proxy, method, args) -> {
                final Object res;
                if ("getRemoteSocketAddress".equals(method.getName())) {
                    res = remote;
                } else {
                    res = null;
                }
                return res;
            }
        );
        return (Stream.Server) Proxy.newProxyInstance(
            Http3PeerTest.class.getClassLoader(),
            new Class<?>[] {Stream.Server.class},
            (proxy, method, args) -> {
                final Object res;
                if ("getSession".equals(method.getName())) {
                    res = session;
                } else if ("respond".equals(method.getName())) {
                    rec.status.set(
                        ((MetaData.Response) ((HeadersFrame) args[0]).getMetaData()).getStatus()
                    );
                    res = null;
                } else if ("demand".equals(method.getName())) {
                    rec.demanded.set(true);
                    res = null;
                } else {
                    res = null;
                }
                return res;
            }
        );
    }

    /**
     * Slice that answers 200.
     */
    private static final class OkSlice implements Slice {
        @Override
        public CompletableFuture<Response> response(
            final RequestLine line, final Headers headers, final Content body
        ) {
            return ResponseBuilder.ok().completedFuture();
        }
    }
}

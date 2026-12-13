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

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import java.lang.reflect.Proxy;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http.HttpFields;
import org.eclipse.jetty.http.HttpURI;
import org.eclipse.jetty.http.HttpVersion;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

/**
 * The HTTP/3 bridge hands the address of the QUIC peer to the slice factory.
 * Uses fake sessions, so it needs no native QUIC library.
 */
final class Http3PeerTest {

    @Test
    void passesQuicPeerToSliceFactory() throws Exception {
        final AtomicReference<String> seen = new AtomicReference<>("unset");
        final Http3Server server = new Http3Server(
            peer -> {
                seen.set(peer);
                return new OkSlice();
            },
            0, null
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

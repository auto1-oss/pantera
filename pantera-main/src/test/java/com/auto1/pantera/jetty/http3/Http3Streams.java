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

import java.lang.reflect.Proxy;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.eclipse.jetty.http.MetaData;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.HeadersFrame;

/**
 * Hands a request head to the listener of an HTTP/3 server that is never started, on
 * the calling thread, over a stream that never delivers DATA: what the listener does
 * when the HEADERS frame of a request arrives. The stream records the name of every
 * method the server calls on it, in order: {@code read} is a read of the body,
 * {@code respond} the head of an answer. The round trips over real QUIC are in
 * {@link Http3ServerTest}.
 *
 * @since 2.2.21
 */
public final class Http3Streams {

    /**
     * Utility class.
     */
    private Http3Streams() {
    }

    /**
     * Hand the head of a request with a body to the listener of the server.
     * @param server Server, not started
     * @param request Request head
     * @return Names of the methods the server called on the stream so far, in order;
     *  calls made later, on another thread, are added as they come
     */
    public static List<String> head(final Http3Server server, final MetaData.Request request) {
        final HeadersFrame frame = new HeadersFrame(request, false);
        final List<String> calls = new CopyOnWriteArrayList<>();
        final Stream.Server stream = Http3Streams.stream(calls);
        server.listener().onRequest((Session.Server) stream.getSession(), frame)
            .onRequest(stream, frame);
        return calls;
    }

    /**
     * A stream that accepts everything the listener sends and delivers nothing.
     * @param calls Where the names of the methods called on the stream are added
     * @return Stream
     */
    private static Stream.Server stream(final List<String> calls) {
        final Session session = (Session) Proxy.newProxyInstance(
            Http3Streams.class.getClassLoader(),
            new Class<?>[] {Session.Server.class},
            (proxy, method, args) -> null
        );
        return (Stream.Server) Proxy.newProxyInstance(
            Http3Streams.class.getClassLoader(),
            new Class<?>[] {Stream.Server.class},
            (proxy, method, args) -> {
                final Object res;
                if ("getSession".equals(method.getName())) {
                    res = session;
                } else {
                    calls.add(method.getName());
                    res = null;
                }
                return res;
            }
        );
    }
}

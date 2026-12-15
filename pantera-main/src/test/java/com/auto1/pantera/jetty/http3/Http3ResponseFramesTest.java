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
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import io.reactivex.Flowable;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Proxy;
import java.nio.ByteBuffer;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.eclipse.jetty.http3.api.Session;
import org.eclipse.jetty.http3.api.Stream;
import org.eclipse.jetty.http3.frames.DataFrame;
import org.eclipse.jetty.util.Promise;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * The frames a response body goes out in. Two faults of the QUIC library under Jetty
 * 12.1.16 stall a response for good, and the server shapes its DATA frames so that
 * neither can happen:
 * <ul>
 *   <li>The end of the stream rides on the last bytes of the body. When it goes alone,
 *   in a STREAM frame without data, and that packet is lost together with earlier data,
 *   the library sends the earlier data again but never the end of the stream: the
 *   client has every byte and waits for the end until its timeout.</li>
 *   <li>A DATA frame carries at most 64 KiB. When the library cannot take a frame at
 *   once, Jetty waits until the client lets it send the whole rest of the frame; a
 *   frame of several MiB is more than a client allows ahead, and the stream waits for
 *   good.</li>
 * </ul>
 * Uses a fake stream that records the frames; the round trips over QUIC are in
 * {@link Http3ServerTest}.
 *
 * @since 2.2.21
 */
final class Http3ResponseFramesTest {

    /**
     * Largest DATA frame the server writes.
     */
    private static final int FRAME = 64 * 1024;

    @Test
    void endsTheStreamWithTheLastBytesOfTheBody() throws Exception {
        final byte[] body = EchoSlice.generate(3 * 16 * 1024 + 100);
        final List<DataFrame> frames = Http3ResponseFramesTest.send(
            Flowable.just(
                ByteBuffer.wrap(body, 0, 16 * 1024),
                ByteBuffer.wrap(body, 16 * 1024, 2 * 16 * 1024),
                ByteBuffer.wrap(body, 3 * 16 * 1024, 100)
            )
        );
        final DataFrame end = frames.get(frames.size() - 1);
        MatcherAssert.assertThat("the last frame ends the stream", end.isLast(), new IsEqual<>(true));
        MatcherAssert.assertThat(
            "the last frame carries bytes", end.getByteBuffer().remaining(), Matchers.greaterThan(0)
        );
        MatcherAssert.assertThat(
            "no frame before it ends the stream",
            frames.subList(0, frames.size() - 1).stream().noneMatch(frame -> frame.isLast()),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("whole body", Http3ResponseFramesTest.bytes(frames), new IsEqual<>(body));
    }

    @Test
    void sendsALargeBufferInFramesOfAtMost64KiB() throws Exception {
        final byte[] body = EchoSlice.generate(4 * 1024 * 1024 + 7);
        final List<DataFrame> frames = Http3ResponseFramesTest.send(
            Flowable.just(ByteBuffer.wrap(body))
        );
        MatcherAssert.assertThat(
            "largest frame",
            frames.stream().mapToInt(frame -> frame.getByteBuffer().remaining()).max().orElse(0),
            Matchers.lessThanOrEqualTo(Http3ResponseFramesTest.FRAME)
        );
        MatcherAssert.assertThat(
            "the last frame ends the stream with bytes",
            frames.get(frames.size() - 1).isLast()
                && frames.get(frames.size() - 1).getByteBuffer().hasRemaining(),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat("whole body", Http3ResponseFramesTest.bytes(frames), new IsEqual<>(body));
    }

    @Test
    void keepsTheBytesOfABufferTheBodyFillsAgain() throws Exception {
        final byte[] body = EchoSlice.generate(5 * 1000);
        final ByteBuffer reused = ByteBuffer.allocate(1000);
        final List<DataFrame> frames = Http3ResponseFramesTest.send(
            Flowable.range(0, 5).map(
                idx -> {
                    reused.clear();
                    reused.put(body, idx * 1000, 1000);
                    reused.flip();
                    return reused;
                }
            )
        );
        MatcherAssert.assertThat("whole body", Http3ResponseFramesTest.bytes(frames), new IsEqual<>(body));
    }

    /**
     * Send a 200 response with the given body over a fake stream.
     * @param body Body buffers
     * @return DATA frames written, in order, each with a copy of its bytes
     * @throws Exception On failure
     */
    private static List<DataFrame> send(final Flowable<ByteBuffer> body) throws Exception {
        final List<DataFrame> frames = new CopyOnWriteArrayList<>();
        final Response response = ResponseBuilder.ok().body(new Content.From(body)).build();
        new Http3Connection(Http3ResponseFramesTest.stream(frames)).send(response)
            .get(Http3TestClient.TIMEOUT, TimeUnit.SECONDS);
        return frames;
    }

    /**
     * Bytes of the frames, in order.
     * @param frames DATA frames
     * @return Bytes
     */
    private static byte[] bytes(final List<DataFrame> frames) {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        for (final DataFrame frame : frames) {
            final ByteBuffer data = frame.getByteBuffer().duplicate();
            final byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            out.writeBytes(chunk);
        }
        return out.toByteArray();
    }

    /**
     * A stream that writes every frame at once and records the DATA frames, each with a
     * copy of its bytes taken when it is written.
     * @param frames Where the DATA frames are added
     * @return Stream
     */
    @SuppressWarnings("unchecked")
    private static Stream.Server stream(final List<DataFrame> frames) {
        final Session session = (Session) Proxy.newProxyInstance(
            Http3ResponseFramesTest.class.getClassLoader(),
            new Class<?>[] {Session.Server.class},
            (proxy, method, args) -> null
        );
        return (Stream.Server) Proxy.newProxyInstance(
            Http3ResponseFramesTest.class.getClassLoader(),
            new Class<?>[] {Stream.Server.class},
            (proxy, method, args) -> {
                final Object res;
                if ("getSession".equals(method.getName())) {
                    res = session;
                } else if ("data".equals(method.getName())) {
                    final DataFrame frame = (DataFrame) args[0];
                    final ByteBuffer data = frame.getByteBuffer().duplicate();
                    final ByteBuffer copy = ByteBuffer.allocate(data.remaining());
                    copy.put(data).flip();
                    frames.add(new DataFrame(copy, frame.isLast()));
                    ((Promise<Stream>) args[1]).succeeded((Stream) proxy);
                    res = null;
                } else if ("respond".equals(method.getName())) {
                    ((Promise<Stream>) args[1]).succeeded((Stream) proxy);
                    res = null;
                } else {
                    res = null;
                }
                return res;
            }
        );
    }
}

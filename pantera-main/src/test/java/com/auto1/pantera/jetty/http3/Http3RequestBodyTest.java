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
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.eclipse.jetty.http3.api.Stream;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscriber;
import org.reactivestreams.Subscription;

/**
 * The request body publisher of an HTTP/3 stream.
 *
 * @since 2.2.21
 */
final class Http3RequestBodyTest {

    @Test
    void secondSubscriberIsRefusedWithoutDrivingTheReads() {
        final AtomicInteger reads = new AtomicInteger();
        final Stream stream = (Stream) Proxy.newProxyInstance(
            Http3RequestBodyTest.class.getClassLoader(),
            new Class<?>[] {Stream.class},
            (proxy, method, args) -> {
                if ("read".equals(method.getName())) {
                    reads.incrementAndGet();
                }
                return null;
            }
        );
        final Http3RequestBody body = new Http3RequestBody(stream, -1L);
        body.subscribe(new Http3RequestBodyTest.Recorder());
        final Http3RequestBodyTest.Recorder second = new Http3RequestBodyTest.Recorder();
        body.subscribe(second);
        second.subscription.get().request(5L);
        MatcherAssert.assertThat(
            "refused", second.error.get(), Matchers.instanceOf(IllegalStateException.class)
        );
        MatcherAssert.assertThat(
            "the first subscriber asked for nothing, so nothing is read", reads.get(),
            new IsEqual<>(0)
        );
    }

    /**
     * Subscriber that asks for nothing and records what it gets.
     */
    private static final class Recorder implements Subscriber<ByteBuffer> {

        /**
         * Subscription it got.
         */
        private final AtomicReference<Subscription> subscription = new AtomicReference<>();

        /**
         * Failure it got.
         */
        private final AtomicReference<Throwable> error = new AtomicReference<>();

        @Override
        public void onSubscribe(final Subscription sub) {
            this.subscription.set(sub);
        }

        @Override
        public void onNext(final ByteBuffer item) {
            // Not asked for.
        }

        @Override
        public void onError(final Throwable err) {
            this.error.set(err);
        }

        @Override
        public void onComplete() {
            // Not expected.
        }
    }
}

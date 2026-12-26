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

import io.reactivex.Flowable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.reactivestreams.Publisher;

/**
 * The body of a provider package, checked while it streams against the
 * SHA-256 its signed {@code SHA256SUMS} lists.
 *
 * <p>A chunk is passed on when the next one arrives; the last one is held
 * until the body ends. When the sum of the whole body is the expected one,
 * the last chunk and the end follow. Otherwise the body fails without its
 * last chunk, so a client never receives a whole file that is not the signed
 * one (with a {@code Content-Length}, a body that arrived whole and only then
 * broke off would pass for a complete one), and a cache writer reading this
 * body sees a failure and stores nothing. Empty chunks are dropped: the HTTP
 * client ends every body with one, and holding it back would hold back
 * nothing. Holding one chunk keeps the memory of a body at one chunk,
 * whatever its size.</p>
 *
 * @since 2.2.21
 */
final class CheckedBody {

    /**
     * The body as the upstream sends it.
     */
    private final Publisher<ByteBuffer> origin;

    /**
     * Expected sum, lower-case hex.
     */
    private final String expected;

    /**
     * Told the sum of a body that is not the expected one.
     */
    private final Consumer<String> mismatch;

    /**
     * Bytes received so far.
     */
    private final AtomicLong received;

    /**
     * Ctor.
     *
     * @param origin The body as the upstream sends it
     * @param expected Expected SHA-256, hex
     * @param mismatch Told the sum of a body that is not the expected one,
     *  before the body fails
     */
    CheckedBody(
        final Publisher<ByteBuffer> origin, final String expected,
        final Consumer<String> mismatch
    ) {
        this.origin = origin;
        this.expected = expected.toLowerCase(Locale.ROOT);
        this.mismatch = mismatch;
        this.received = new AtomicLong();
    }

    /**
     * The checked body. It is read once.
     *
     * @return Body that ends only when its sum is the expected one
     */
    Flowable<ByteBuffer> flowable() {
        return Flowable.defer(
            () -> {
                final MessageDigest digest = MessageDigest.getInstance("SHA-256");
                final AtomicReference<ByteBuffer> held = new AtomicReference<>();
                return Flowable.fromPublisher(this.origin)
                    .filter(ByteBuffer::hasRemaining)
                    .concatMap(
                        buf -> {
                            this.received.addAndGet(buf.remaining());
                            digest.update(buf.duplicate());
                            final ByteBuffer prev = held.getAndSet(buf);
                            final Flowable<ByteBuffer> out;
                            if (prev == null) {
                                out = Flowable.empty();
                            } else {
                                out = Flowable.just(prev);
                            }
                            return out;
                        }
                    )
                    .concatWith(Flowable.defer(() -> this.end(digest, held)));
            }
        );
    }

    /**
     * Bytes received so far: the size of the package once the body ended.
     *
     * @return Count
     */
    long size() {
        return this.received.get();
    }

    /**
     * The end of the body: the last chunk when the sum is the expected one,
     * a failure otherwise.
     *
     * @param digest Digest of the whole body
     * @param held Last chunk, if any
     * @return The rest of the body
     */
    private Flowable<ByteBuffer> end(
        final MessageDigest digest, final AtomicReference<ByteBuffer> held
    ) {
        final String actual = HexFormat.of().formatHex(digest.digest());
        final ByteBuffer last = held.getAndSet(null);
        final Flowable<ByteBuffer> res;
        if (this.expected.equals(actual)) {
            if (last == null) {
                res = Flowable.empty();
            } else {
                res = Flowable.just(last);
            }
        } else {
            this.mismatch.accept(actual);
            res = Flowable.error(new Mismatch(this.expected, actual));
        }
        return res;
    }

    /**
     * A package that is not the one its signed {@code SHA256SUMS} lists.
     *
     * @since 2.2.21
     */
    static final class Mismatch extends IOException {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         *
         * @param expected Sum the {@code SHA256SUMS} lists
         * @param actual Sum of the body
         */
        Mismatch(final String expected, final String actual) {
            super(
                String.format(
                    "The package's SHA-256 %s is not %s, the one its SHA256SUMS lists",
                    actual, expected
                )
            );
        }
    }
}

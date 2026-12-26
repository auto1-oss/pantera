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
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;

/**
 * A storage that holds the reads ({@code value}) or the existence checks
 * ({@code exists}) of one key until the test lets each one go, on the
 * test's own thread: what a slice does with the answer has happened when
 * {@link Held#pass()} or {@link Held#fail(Throwable)} returns, as far as it
 * runs without another hop.
 *
 * @since 2.2.21
 */
final class GatedStorage extends Storage.Wrap {

    /**
     * Key whose calls are held.
     */
    private final Key key;

    /**
     * Calls held, in order.
     */
    private final BlockingQueue<Held<?>> held = new LinkedBlockingQueue<>();

    /**
     * Whether reads are held.
     */
    private volatile boolean values;

    /**
     * Whether existence checks are held.
     */
    private volatile boolean checks;

    /**
     * Ctor.
     *
     * @param origin Storage
     * @param key Key whose calls are held
     */
    GatedStorage(final Storage origin, final Key key) {
        super(origin);
        this.key = key;
    }

    /**
     * Hold the reads of the key, or stop holding them.
     *
     * @param hold Whether to hold
     * @return This
     */
    GatedStorage holdValues(final boolean hold) {
        this.values = hold;
        return this;
    }

    /**
     * Hold the existence checks of the key, or stop holding them.
     *
     * @param hold Whether to hold
     * @return This
     */
    GatedStorage holdChecks(final boolean hold) {
        this.checks = hold;
        return this;
    }

    /**
     * The next call held; fails the test when none comes within 30 s.
     *
     * @param what What the call is, for the failure
     * @return Call held
     * @throws InterruptedException When interrupted
     */
    Held<?> next(final String what) throws InterruptedException {
        final Held<?> res = this.held.poll(30L, TimeUnit.SECONDS);
        MatcherAssert.assertThat(what, res != null, new IsEqual<>(true));
        return res;
    }

    @Override
    public CompletableFuture<Content> value(final Key asked) {
        final CompletableFuture<Content> res;
        if (this.values && this.key.string().equals(asked.string())) {
            res = this.hold(() -> super.value(asked));
        } else {
            res = super.value(asked);
        }
        return res;
    }

    @Override
    public CompletableFuture<Boolean> exists(final Key asked) {
        final CompletableFuture<Boolean> res;
        if (this.checks && this.key.string().equals(asked.string())) {
            res = this.hold(() -> super.exists(asked));
        } else {
            res = super.exists(asked);
        }
        return res;
    }

    private <T> CompletableFuture<T> hold(final Supplier<CompletableFuture<T>> call) {
        final Held<T> one = new Held<>(call);
        this.held.add(one);
        return one.future;
    }

    /**
     * A call held.
     *
     * @param <T> Result type
     * @since 2.2.21
     */
    static final class Held<T> {

        /**
         * The real call.
         */
        private final Supplier<CompletableFuture<T>> call;

        /**
         * What the caller waits for.
         */
        private final CompletableFuture<T> future = new CompletableFuture<>();

        Held(final Supplier<CompletableFuture<T>> call) {
            this.call = call;
        }

        /**
         * Let the call through: the storage's answer, handed on on this
         * thread.
         */
        void pass() {
            T res = null;
            Throwable err = null;
            try {
                res = this.call.get().join();
            } catch (final CompletionException failure) {
                err = failure.getCause();
            }
            if (err == null) {
                this.future.complete(res);
            } else {
                this.future.completeExceptionally(err);
            }
        }

        /**
         * Answer the call with a failure, on this thread.
         *
         * @param err Failure
         */
        void fail(final Throwable err) {
            this.future.completeExceptionally(err);
        }
    }
}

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
package com.auto1.pantera.api.v1;

import com.auto1.pantera.asto.misc.Cleanable;
import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.cache.ValkeyConnection;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.test.InMemoryCacheBroadcast;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * A change of the PGP keyring made through one node reaches the keyring of
 * every node: here it is forgotten at once, elsewhere on a worker thread
 * when the change is announced. The round trip over Valkey is gated by
 * {@code VALKEY_HOST}.
 *
 * @since 2.2.21
 */
final class PgpKeyringSyncTest {

    /**
     * A scope.
     */
    private static final String SCOPE = "terraform:registry.example.com/hashicorp";

    @Test
    void changeHereForgetsTheCache() {
        final AtomicInteger invalidated = new AtomicInteger();
        new PgpKeyringSync(Optional.empty()).changed(
            PgpKeyringSyncTest.counting(invalidated), PgpKeyringSyncTest.SCOPE
        );
        MatcherAssert.assertThat(invalidated.get(), new IsEqual<>(1));
    }

    @Test
    void changeHereIsAnnouncedOnTheBroadcast() {
        final InMemoryCacheBroadcast.Bus bus = new InMemoryCacheBroadcast.Bus();
        final InMemoryCacheBroadcast here = new InMemoryCacheBroadcast(bus);
        final InMemoryCacheBroadcast peer = new InMemoryCacheBroadcast(bus);
        final List<String> heard = new CopyOnWriteArrayList<>();
        peer.register(
            PgpKeyringSync.NAMESPACE,
            new Cleanable<>() {
                @Override
                public void invalidate(final String key) {
                    heard.add(key);
                }

                @Override
                public void invalidateAll() {
                    heard.add("*");
                }
            }
        );
        new PgpKeyringSync(Optional.of(here)).changed(
            PgpKeyringSyncTest.counting(new AtomicInteger()), PgpKeyringSyncTest.SCOPE
        );
        MatcherAssert.assertThat(
            "another node hears the changed scope",
            heard, new IsEqual<>(List.of(PgpKeyringSyncTest.SCOPE))
        );
    }

    @Test
    void peerChangeForgetsTheCacheOnAWorker() {
        final AtomicInteger invalidated = new AtomicInteger();
        final List<Runnable> queued = new CopyOnWriteArrayList<>();
        PgpKeyringSync.receiver(() -> PgpKeyringSyncTest.counting(invalidated), queued::add)
            .accept(PgpKeyringSyncTest.SCOPE);
        MatcherAssert.assertThat(
            "nothing runs on the thread that received the message",
            invalidated.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat("one task is handed to the worker", queued.size(), new IsEqual<>(1));
        queued.get(0).run();
        MatcherAssert.assertThat(
            "which forgets the cache", invalidated.get(), new IsEqual<>(1)
        );
    }

    @Test
    void refusedWorkerDoesNotFailTheListener() {
        final AtomicInteger invalidated = new AtomicInteger();
        final Executor full = task -> {
            throw new RejectedExecutionException("queue full");
        };
        Assertions.assertDoesNotThrow(
            () -> PgpKeyringSync.receiver(() -> PgpKeyringSyncTest.counting(invalidated), full)
                .accept(PgpKeyringSyncTest.SCOPE),
            "a full worker queue is logged, the pub/sub listener goes on"
        );
        MatcherAssert.assertThat(
            "the cache expires on its own then", invalidated.get(), new IsEqual<>(0)
        );
    }

    @Test
    @Timeout(20)
    @EnabledIfEnvironmentVariable(named = "VALKEY_HOST", matches = ".+")
    void changeOnOneNodeReachesTheOther() throws InterruptedException {
        final String host = System.getenv("VALKEY_HOST");
        final int port = Integer.parseInt(System.getenv().getOrDefault("VALKEY_PORT", "6379"));
        final AtomicInteger here = new AtomicInteger();
        final AtomicInteger there = new AtomicInteger();
        try (
            ValkeyConnection conna = new ValkeyConnection(host, port, Duration.ofSeconds(2));
            ValkeyConnection connb = new ValkeyConnection(host, port, Duration.ofSeconds(2));
            CacheInvalidationPubSub busa = new CacheInvalidationPubSub(conna);
            CacheInvalidationPubSub busb = new CacheInvalidationPubSub(connb)
        ) {
            PgpKeyringSync.subscribe(busb, () -> PgpKeyringSyncTest.counting(there), Runnable::run);
            new PgpKeyringSync(Optional.of(busa)).changed(
                PgpKeyringSyncTest.counting(here), PgpKeyringSyncTest.SCOPE
            );
            while (there.get() == 0) {
                Thread.sleep(50L);
            }
            MatcherAssert.assertThat("the node of the change forgot", here.get(), new IsEqual<>(1));
            MatcherAssert.assertThat("so did the other node", there.get(), new IsEqual<>(1));
        }
    }

    /**
     * A keyring that counts its invalidations and does nothing else.
     *
     * @param count Invalidations
     * @return Keyring
     */
    private static ScopedKeyring counting(final AtomicInteger count) {
        return (ScopedKeyring) Proxy.newProxyInstance(
            ScopedKeyring.class.getClassLoader(), new Class<?>[] {ScopedKeyring.class},
            (proxy, method, args) -> {
                if (!"invalidate".equals(method.getName())) {
                    throw new UnsupportedOperationException(method.getName());
                }
                count.incrementAndGet();
                return null;
            }
        );
    }
}

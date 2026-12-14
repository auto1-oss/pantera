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

import com.auto1.pantera.cache.CacheBroadcast;
import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Cross-node propagation of PGP keyring changes. The node whose admin API
 * changed the keyring forgets its cached lookups and publishes the scope on
 * the cache-invalidation channel, namespace {@value #NAMESPACE}; every other
 * node forgets its cached lookups on receipt, on a worker thread (the
 * channel filters a node's own messages). Without Valkey there are no other
 * nodes to tell, and a node that misses a message reads the database again
 * after the keyring's cache time (30 seconds).
 *
 * @since 2.2.21
 */
public final class PgpKeyringSync {

    /**
     * Namespace on the cache-invalidation channel.
     */
    public static final String NAMESPACE = "pgp-keyring";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.api.v1";

    /**
     * Cross-node bus, when Valkey is configured.
     */
    private final Optional<? extends CacheBroadcast> bus;

    /**
     * Ctor.
     *
     * @param bus Cross-node bus, when Valkey is configured
     */
    public PgpKeyringSync(final Optional<? extends CacheBroadcast> bus) {
        this.bus = bus;
    }

    /**
     * A scope was changed through this node: forget the cached lookups of the
     * keyring here and tell the other nodes.
     *
     * @param keyring Keyring of this node
     * @param scope Scope, in lower case
     */
    public void changed(final ScopedKeyring keyring, final String scope) {
        keyring.invalidate();
        this.bus.ifPresent(pubsub -> pubsub.publish(PgpKeyringSync.NAMESPACE, scope));
    }

    /**
     * Listen for changes made through other nodes. Call once per process.
     *
     * @param bus Cross-node bus
     * @param keyring Keyring of this node
     * @param worker Executor for the invalidation, never an event loop
     */
    public static void subscribe(
        final CacheInvalidationPubSub bus, final Supplier<ScopedKeyring> keyring,
        final Executor worker
    ) {
        bus.subscribe(PgpKeyringSync.NAMESPACE, PgpKeyringSync.receiver(keyring, worker));
    }

    /**
     * What a node does when another one announces a change: forget the
     * cached lookups of its keyring, on a worker. A worker that refuses the
     * task (full queue) is logged; the cache then expires on its own.
     *
     * @param keyring Keyring of this node
     * @param worker Executor for the invalidation
     * @return Handler of an announced scope
     */
    static Consumer<String> receiver(
        final Supplier<ScopedKeyring> keyring, final Executor worker
    ) {
        return scope -> {
            try {
                CompletableFuture.runAsync(() -> keyring.get().invalidate(), worker)
                    .whenComplete((ignored, err) -> PgpKeyringSync.log(scope, err));
            } catch (final RejectedExecutionException err) {
                PgpKeyringSync.log(scope, err);
            }
        };
    }

    /**
     * Log the outcome of an invalidation another node asked for.
     *
     * @param scope Scope the other node changed
     * @param err Failure, or null
     */
    private static void log(final String scope, final Throwable err) {
        if (err == null) {
            EcsLogger.info(PgpKeyringSync.LOGGER)
                .message(
                    "Forgot the cached PGP keys after another node changed scope " + scope
                )
                .eventCategory("configuration")
                .eventAction("pgp_keyring_invalidate")
                .eventOutcome("success")
                .field("log.source", "application")
                .log();
        } else {
            EcsLogger.warn(PgpKeyringSync.LOGGER)
                .message(
                    "Could not forget the cached PGP keys after another node changed scope "
                        + scope + "; they expire within 30 seconds"
                )
                .eventCategory("configuration")
                .eventAction("pgp_keyring_invalidate")
                .eventOutcome("failure")
                .error(err)
                .field("log.source", "application")
                .log();
        }
    }
}

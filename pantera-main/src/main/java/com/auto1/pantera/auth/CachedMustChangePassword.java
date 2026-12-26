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
package com.auto1.pantera.auth;

import com.auto1.pantera.asto.misc.Cleanable;
import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.http.log.EcsLogger;
import com.github.benmanes.caffeine.cache.CacheLoader;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.LoadingCache;
import com.github.benmanes.caffeine.cache.Ticker;
import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.ForkJoinPool;

/**
 * {@link MustChangePassword} of the {@code /api/v1/*} filter: the flag read
 * from the database, kept in memory so that a request does not query it.
 *
 * <p>One instance serves every API verticle of the process. A flag is read
 * on the first request of a user. Once it is {@link #REFRESH} old, the next
 * request starts a read in the background and still gets the old value, as
 * does every request that arrives while the read runs. So a flag written to
 * the table by hand is seen about {@link #REFRESH} later, once the user has
 * made one more request. A change of the flag through the API
 * ({@code UserHandler}: own password change, reset, delete, enable,
 * disable) drops the entry here at once and on the other nodes through the
 * {@code pantera:cache:invalidate} channel of Valkey, namespace
 * {@link #NAMESPACE}, as the enabled flag of {@link CachedLocalEnabledFilter}
 * is dropped.</p>
 *
 * <p>When the database fails, a flag that was read is kept: a refresh that
 * fails logs a {@code WARN} ({@code event.action: password_change_check})
 * and keeps the value, so a flagged user stays refused while the entry
 * lives. An entry is gone when the user made no request for 10 minutes,
 * after a restart and after an eviction; the read that follows, when it
 * fails, is not cached and its error goes to the caller, which decides
 * ({@code PasswordChangeGate} lets the request through).</p>
 *
 * @since 2.2.21
 */
public final class CachedMustChangePassword implements MustChangePassword, Cleanable<String> {

    /**
     * Pub/sub namespace of the invalidations.
     */
    public static final String NAMESPACE = "auth:must_change_password";

    /**
     * The longest a flag is used without reading it again.
     */
    public static final Duration REFRESH = Duration.ofSeconds(10L);

    /**
     * An entry no request asked for this long is dropped.
     */
    private static final Duration IDLE = Duration.ofMinutes(10L);

    /**
     * Logger of the records.
     */
    private static final String LOGGER = "com.auto1.pantera.auth";

    /**
     * Flag per user.
     */
    private final LoadingCache<String, Boolean> flags;

    /**
     * Pub/sub of the other nodes, nullable without Valkey.
     */
    private final CacheInvalidationPubSub pubsub;

    /**
     * Ctor of the server.
     * @param source The flag in the database: {@code UserDao::mustChangePassword}
     * @param pubsub Pub/sub of the other nodes, nullable without Valkey
     */
    public CachedMustChangePassword(final MustChangePassword source,
        final CacheInvalidationPubSub pubsub) {
        this(source, pubsub, CachedMustChangePassword.REFRESH, ForkJoinPool.commonPool(),
            Ticker.systemTicker());
    }

    /**
     * Ctor.
     * @param source The flag in the database
     * @param pubsub Pub/sub of the other nodes, nullable without Valkey
     * @param refresh The longest a flag is used without reading it again
     * @param executor Executor of the background reads
     * @param ticker Clock of the cache
     */
    public CachedMustChangePassword(final MustChangePassword source,
        final CacheInvalidationPubSub pubsub, final Duration refresh,
        final Executor executor, final Ticker ticker) {
        Objects.requireNonNull(source, "source");
        this.pubsub = pubsub;
        this.flags = Caffeine.newBuilder()
            .maximumSize(10_000L)
            .refreshAfterWrite(refresh)
            .expireAfterAccess(CachedMustChangePassword.IDLE)
            .executor(executor)
            .ticker(ticker)
            .build(new Loader(source));
        if (pubsub != null) {
            pubsub.register(CachedMustChangePassword.NAMESPACE, new Local(this.flags));
        }
    }

    @Override
    public boolean flagged(final String user) {
        return user != null && this.flags.get(user);
    }

    @Override
    public void invalidate(final String user) {
        if (user != null) {
            this.flags.invalidate(user);
            if (this.pubsub != null) {
                this.pubsub.publish(CachedMustChangePassword.NAMESPACE, user);
            }
        }
    }

    @Override
    public void invalidateAll() {
        this.flags.invalidateAll();
        if (this.pubsub != null) {
            this.pubsub.publishAll(CachedMustChangePassword.NAMESPACE);
        }
    }

    /**
     * Reads the flag; a failed refresh keeps the value it had.
     * @since 2.2.21
     */
    private static final class Loader implements CacheLoader<String, Boolean> {

        /**
         * The flag in the database.
         */
        private final MustChangePassword source;

        /**
         * Ctor.
         * @param source The flag in the database
         */
        Loader(final MustChangePassword source) {
            this.source = source;
        }

        @Override
        public Boolean load(final String user) {
            return this.source.flagged(user);
        }

        @Override
        public Boolean reload(final String user, final Boolean old) {
            Boolean flag;
            try {
                flag = this.source.flagged(user);
            } catch (final RuntimeException ex) {
                EcsLogger.warn(CachedMustChangePassword.LOGGER)
                    .message(
                        "Could not read again whether the user must change the password;"
                            + " the value read before is kept: " + old
                    )
                    .eventCategory("authentication")
                    .eventAction("password_change_check")
                    .eventOutcome("failure")
                    .userContext(user)
                    .error(ex)
                    .field("log.source", "application")
                    .log();
                flag = old;
            }
            return flag;
        }
    }

    /**
     * Drops entries of this node only: the receiver of the other nodes'
     * invalidations, which must not be published again.
     * @since 2.2.21
     */
    private static final class Local implements Cleanable<String> {

        /**
         * Flag per user.
         */
        private final LoadingCache<String, Boolean> flags;

        /**
         * Ctor.
         * @param flags Flag per user
         */
        Local(final LoadingCache<String, Boolean> flags) {
            this.flags = flags;
        }

        @Override
        public void invalidate(final String user) {
            this.flags.invalidate(user);
        }

        @Override
        public void invalidateAll() {
            this.flags.invalidateAll();
        }
    }
}

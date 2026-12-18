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

import com.auto1.pantera.cache.CacheInvalidationPubSub;
import com.auto1.pantera.cache.ValkeyConnection;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.awaitility.Awaitility;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * The flag cache on two nodes that share a Valkey: a password change on one
 * node is seen by the other through the invalidation channel, long before
 * the refresh period would show it.
 *
 * @since 2.2.21
 */
@Testcontainers
final class CachedMustChangePasswordValkeyIT {

    /**
     * Valkey of both nodes.
     */
    @Container
    @SuppressWarnings("rawtypes")
    static final GenericContainer VALKEY =
        new GenericContainer<>("valkey/valkey:8.1.4").withExposedPorts(6379);

    /**
     * The {@code users} table both nodes read.
     */
    private final Map<String, Boolean> table = new ConcurrentHashMap<>();

    /**
     * Valkey connection of node A.
     */
    private ValkeyConnection conna;

    /**
     * Valkey connection of node B.
     */
    private ValkeyConnection connb;

    /**
     * Pub/sub of node A.
     */
    private CacheInvalidationPubSub busa;

    /**
     * Pub/sub of node B.
     */
    private CacheInvalidationPubSub busb;

    @BeforeEach
    void setUp() {
        final String host = CachedMustChangePasswordValkeyIT.VALKEY.getHost();
        final int port = CachedMustChangePasswordValkeyIT.VALKEY.getMappedPort(6379);
        this.conna = new ValkeyConnection(host, port, Duration.ofSeconds(5L));
        this.connb = new ValkeyConnection(host, port, Duration.ofSeconds(5L));
        this.busa = new CacheInvalidationPubSub(this.conna);
        this.busb = new CacheInvalidationPubSub(this.connb);
    }

    @AfterEach
    void tearDown() {
        this.busa.close();
        this.busb.close();
        this.conna.close();
        this.connb.close();
    }

    @Test
    void passwordChangeOnOneNodeIsSeenByTheOther() {
        this.table.put("admin", true);
        final CachedMustChangePassword nodea = this.node(this.busa);
        final CachedMustChangePassword nodeb = this.node(this.busb);
        MatcherAssert.assertThat("node A reads the flag", nodea.flagged("admin"), new IsEqual<>(true));
        MatcherAssert.assertThat("node B reads the flag", nodeb.flagged("admin"), new IsEqual<>(true));
        this.table.put("admin", false);
        nodea.invalidate("admin");
        MatcherAssert.assertThat(
            "node A, which changed the password, passes the user at once",
            nodea.flagged("admin"), new IsEqual<>(false)
        );
        Awaitility.await()
            .atMost(5L, TimeUnit.SECONDS)
            .untilAsserted(
                () -> MatcherAssert.assertThat(
                    "node B passes the user once the invalidation arrives",
                    nodeb.flagged("admin"), new IsEqual<>(false)
                )
            );
    }

    /**
     * A node: its flag cache on the shared table, refreshed only after an
     * hour so that only the invalidation can show the change.
     * @param bus Pub/sub of the node
     * @return Cache of the node
     */
    private CachedMustChangePassword node(final CacheInvalidationPubSub bus) {
        return new CachedMustChangePassword(
            user -> this.table.getOrDefault(user, false), bus,
            Duration.ofHours(1L), Runnable::run, System::nanoTime
        );
    }
}

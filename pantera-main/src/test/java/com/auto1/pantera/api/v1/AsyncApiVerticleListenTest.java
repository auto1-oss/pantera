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

import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.PanteraSecurity;
import com.auto1.pantera.test.TestPanteraCaches;
import com.auto1.pantera.test.TestSettings;
import com.auto1.pantera.test.vertxmain.HeldPort;
import com.auto1.pantera.test.vertxmain.TestVertxMainBuilder;
import io.vertx.core.DeploymentOptions;
import io.vertx.core.Vertx;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The bind of the API server decides the start of {@link AsyncApiVerticle}:
 * its deployment completes once the server listens and fails when any of its
 * instances cannot bind its port.
 *
 * @since 2.2.21
 */
@Timeout(120)
final class AsyncApiVerticleListenTest {

    /**
     * Longest wait for a deployment, in seconds.
     */
    private static final long WAIT = 60L;

    /**
     * Vert.x.
     */
    private Vertx vertx;

    /**
     * Tokens of the API.
     */
    private JwtTokens tokens;

    @BeforeEach
    void setUp() throws Exception {
        this.vertx = Vertx.vertx();
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair pair = gen.generateKeyPair();
        this.tokens = new JwtTokens(
            (RSAPrivateKey) pair.getPrivate(), (RSAPublicKey) pair.getPublic(), null, null, null
        );
    }

    @AfterEach
    void tearDown() throws Exception {
        this.vertx.close().toCompletionStage().toCompletableFuture()
            .get(AsyncApiVerticleListenTest.WAIT, TimeUnit.SECONDS);
    }

    @Test
    void theDeploymentIsDoneOnceTheServerListens() throws Exception {
        final int port = TestVertxMainBuilder.freePort();
        final AsyncApiVerticle api = this.verticle(port);
        this.vertx.deployVerticle(api).toCompletionStage().toCompletableFuture()
            .get(AsyncApiVerticleListenTest.WAIT, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the port is known when the deployment is done", api.actualPort(), new IsEqual<>(port)
        );
        MatcherAssert.assertThat("and the scheme", api.scheme(), new IsEqual<>("http"));
    }

    @Test
    void aTakenPortFailsTheDeployment() throws Exception {
        try (HeldPort held = new HeldPort()) {
            final AsyncApiVerticle api = this.verticle(held.port());
            final ExecutionException err = Assertions.assertThrows(
                ExecutionException.class,
                () -> this.vertx.deployVerticle(api).toCompletionStage().toCompletableFuture()
                    .get(AsyncApiVerticleListenTest.WAIT, TimeUnit.SECONDS),
                "the deployment fails"
            );
            MatcherAssert.assertThat(
                "with the failed bind", TestVertxMainBuilder.lostPort(err), new IsEqual<>(true)
            );
            MatcherAssert.assertThat(
                "and no port is reported", api.actualPort(), new IsEqual<>(-1)
            );
        }
    }

    @Test
    void anInstanceThatCannotBindFailsTheDeploymentOfAll() throws Exception {
        final int free = TestVertxMainBuilder.freePort();
        try (HeldPort held = new HeldPort()) {
            final Deque<Integer> ports = new ArrayDeque<>(List.of(free, held.port()));
            final ExecutionException err = Assertions.assertThrows(
                ExecutionException.class,
                () -> this.vertx.deployVerticle(
                    () -> this.verticle(ports.poll()), new DeploymentOptions().setInstances(2)
                ).toCompletionStage().toCompletableFuture()
                    .get(AsyncApiVerticleListenTest.WAIT, TimeUnit.SECONDS),
                "one instance on a taken port fails the deployment"
            );
            MatcherAssert.assertThat(
                "with the failed bind", TestVertxMainBuilder.lostPort(err), new IsEqual<>(true)
            );
        }
        // Vert.x rolls back the failed instance only: an instance that already
        // listens stays until Vert.x closes, which the stop after a failed
        // start does (VertxMain.stop, or the exit of the process).
        this.vertx.close().toCompletionStage().toCompletableFuture()
            .get(AsyncApiVerticleListenTest.WAIT, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the instance that did listen lets its port go when Vert.x closes",
            AsyncApiVerticleListenTest.bindable(free), new IsEqual<>(true)
        );
    }

    /**
     * A DB-less API verticle on the given port.
     * @param port Port
     * @return Verticle
     */
    private AsyncApiVerticle verticle(final int port) {
        final Storage storage = new InMemoryStorage();
        return new AsyncApiVerticle(
            new TestPanteraCaches(), storage, port,
            new PanteraSecurity() {
                @Override
                public Authentication authentication() {
                    return (name, pswd) -> Optional.of(new AuthUser("pantera", "test"));
                }

                @Override
                public Policy<?> policy() {
                    return Policy.FREE;
                }

                @Override
                public Optional<Storage> policyStorage() {
                    return Optional.of(storage);
                }
            },
            Optional.empty(), null, Optional.empty(),
            NoopCooldownService.INSTANCE, NoopCooldownMetadataService.INSTANCE,
            new TestSettings(), ArtifactIndex.NOP, null, this.tokens
        );
    }

    /**
     * Whether a port can be bound again within a few seconds: the port is not
     * free the instant the close of Vert.x is done.
     * @param port Port
     * @return True once it can
     * @throws InterruptedException If interrupted
     */
    private static boolean bindable(final int port) throws InterruptedException {
        final long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        boolean res = false;
        while (!res && System.nanoTime() < deadline) {
            try (ServerSocket socket = new ServerSocket()) {
                socket.setReuseAddress(false);
                socket.bind(new InetSocketAddress(port));
                res = true;
            } catch (final IOException err) {
                Thread.sleep(100L);
            }
        }
        return res;
    }
}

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

import com.auto1.pantera.LogCapture;
import com.auto1.pantera.api.AuthTokenRest;
import com.auto1.pantera.cooldown.api.BlockAlignment;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.security.policy.Policy;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.apache.logging.log4j.ThreadContext;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * A save of the cooldown settings ({@code PUT /api/v1/cooldown/config})
 * brings the stored blocks in line with the new settings before it answers,
 * against the real {@link CooldownHandler} route — no database, no Docker.
 *
 * @since 2.2.18
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class CooldownConfigBlocksTest {

    /**
     * Endpoint path.
     */
    private static final String PATH = "/api/v1/cooldown/config";

    /**
     * Settings in force.
     */
    private CooldownSettings settings;

    /**
     * Cooldown service that records the alignments asked of it.
     */
    private Aligning service;

    /**
     * Filtered-metadata service of the handler.
     */
    private CooldownMetadataService metadata;

    @BeforeEach
    void setUp() {
        this.settings = new CooldownSettings(true, Duration.ofDays(7));
        this.service = new Aligning(this.settings);
        this.metadata = NoopCooldownMetadataService.INSTANCE;
    }

    @Test
    void saveAlignsTheBlocksUnderTheNewSettingsForTheAdminWhoSaved(final Vertx vertx)
        throws Exception {
        final HttpResponse<Buffer> res = CooldownConfigBlocksTest.put(
            vertx, this.serve(vertx)
        ).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("saved", res.statusCode(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "aligned once, for the admin who saved",
            this.service.actors, new IsEqual<>(List.of("alice"))
        );
        MatcherAssert.assertThat(
            "the repository was already off when the blocks were aligned",
            this.service.mirror, new IsEqual<>(List.of(false))
        );
    }

    @Test
    void answerWaitsUntilTheBlocksAreAligned(final Vertx vertx) throws Exception {
        this.service.answer = new CompletableFuture<>();
        final CompletableFuture<HttpResponse<Buffer>> res =
            CooldownConfigBlocksTest.put(vertx, this.serve(vertx));
        MatcherAssert.assertThat(
            "the alignment was asked for",
            this.service.asked.await(10, TimeUnit.SECONDS), new IsEqual<>(true)
        );
        // No answer can come while the alignment is parked: a save that
        // answered first would complete this well inside the wait.
        Assertions.assertThrows(
            TimeoutException.class, () -> res.get(300, TimeUnit.MILLISECONDS)
        );
        this.service.answer.complete(new BlockAlignment(1, 0, 0));
        MatcherAssert.assertThat(
            "saved once the blocks are aligned",
            res.get(10, TimeUnit.SECONDS).statusCode(), new IsEqual<>(200)
        );
    }

    @Test
    void saveStandsWhenTheBlocksCouldNotBeAligned(final Vertx vertx) throws Exception {
        this.service.answer = CompletableFuture.failedFuture(
            new IllegalStateException("database unavailable")
        );
        final HttpResponse<Buffer> res = CooldownConfigBlocksTest.put(
            vertx, this.serve(vertx)
        ).get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat(
            "the settings are saved and in force", res.statusCode(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the repository is off",
            this.settings.effectiveEnabled("docker-proxy", "docker_mirror"), new IsEqual<>(false)
        );
    }

    @Test
    void recordOfASaveNamesTheAdminAndWhatChanged(final Vertx vertx) throws Exception {
        this.service.answer = CompletableFuture.completedFuture(new BlockAlignment(2, 1, 3));
        try (LogCapture logs = LogCapture.of("com.auto1.pantera.cooldown.admin")) {
            CooldownConfigBlocksTest.put(vertx, this.serve(vertx)).get(10, TimeUnit.SECONDS);
            final List<Map<String, Object>> records = logs.action("cooldown_policy_update");
            MatcherAssert.assertThat("one record of the save", records.size(), new IsEqual<>(1));
            MatcherAssert.assertThat(
                "it names the admin, not the user the thread last worked for",
                records.get(0).get(EcsMdc.USER_NAME), new IsEqual<>("alice")
            );
            MatcherAssert.assertThat(
                "it says what changed",
                String.valueOf(records.get(0).get("message")),
                new StringContains("repo_names.docker_mirror.enabled: (unset) -> false")
            );
            MatcherAssert.assertThat(
                "it says what became of the blocks",
                String.valueOf(records.get(0).get("message")),
                new StringContains("2 released, 1 expired, 3 recalculated")
            );
        }
    }

    @Test
    void saveIsAnsweredWhenTheCachesCannotBeCleared(final Vertx vertx) throws Exception {
        this.metadata = (CooldownMetadataService) Proxy.newProxyInstance(
            CooldownMetadataService.class.getClassLoader(),
            new Class<?>[] {CooldownMetadataService.class},
            (proxy, method, args) -> {
                throw new IllegalStateException("cache unavailable");
            }
        );
        MatcherAssert.assertThat(
            "an error is answered, the request is not left open",
            CooldownConfigBlocksTest.put(vertx, this.serve(vertx))
                .get(10, TimeUnit.SECONDS).statusCode(),
            new IsEqual<>(500)
        );
    }

    /**
     * Serve the cooldown routes for an admin named alice, on a thread whose
     * logging context still holds another user.
     *
     * @param vertx Vert.x
     * @return Port
     * @throws Exception On failure
     */
    private int serve(final Vertx vertx) throws Exception {
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.route().handler(
            ctx -> {
                ThreadContext.put(EcsMdc.USER_NAME, "someone-else");
                ctx.setUser(
                    User.create(
                        new JsonObject()
                            .put(AuthTokenRest.SUB, "alice")
                            .put(AuthTokenRest.CONTEXT, "test")
                    )
                );
                ctx.next();
            }
        );
        new CooldownHandler(
            this.service, this.metadata, null, null,
            this.settings, null, Policy.FREE
        ).register(router);
        final HttpServer server = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server.actualPort();
    }

    /**
     * Save settings that switch cooldown off for one repository.
     *
     * @param vertx Vert.x
     * @param port Port
     * @return Response
     */
    private static CompletableFuture<HttpResponse<Buffer>> put(final Vertx vertx, final int port) {
        return WebClient.create(vertx)
            .put(port, "127.0.0.1", CooldownConfigBlocksTest.PATH)
            .sendJsonObject(
                new JsonObject()
                    .put("enabled", true)
                    .put("minimum_allowed_age", "7d")
                    .put(
                        "repo_names",
                        new JsonObject().put(
                            "docker_mirror",
                            new JsonObject().put("enabled", false).put("minimum_allowed_age", "7d")
                        )
                    )
            )
            .toCompletionStage().toCompletableFuture();
    }

    /**
     * Cooldown service that records the alignments asked of it.
     *
     * @since 2.2.18
     */
    private static final class Aligning implements CooldownService {

        /**
         * Who asked, in order.
         */
        private final List<String> actors = new CopyOnWriteArrayList<>();

        /**
         * Whether cooldown was on for docker_mirror at each alignment.
         */
        private final List<Boolean> mirror = new CopyOnWriteArrayList<>();

        /**
         * Released once an alignment was asked for.
         */
        private final CountDownLatch asked = new CountDownLatch(1);

        /**
         * Settings in force.
         */
        private final CooldownSettings settings;

        /**
         * What an alignment answers.
         */
        private volatile CompletableFuture<BlockAlignment> answer =
            CompletableFuture.completedFuture(BlockAlignment.NONE);

        /**
         * Ctor.
         *
         * @param settings Settings in force
         */
        Aligning(final CooldownSettings settings) {
            this.settings = settings;
        }

        @Override
        public CompletableFuture<BlockAlignment> alignBlocks(final String actor) {
            this.actors.add(actor);
            this.mirror.add(this.settings.effectiveEnabled("docker-proxy", "docker_mirror"));
            this.asked.countDown();
            return this.answer;
        }

        @Override
        public CompletableFuture<CooldownResult> evaluate(
            final CooldownRequest request, final CooldownInspector inspector
        ) {
            return CompletableFuture.completedFuture(CooldownResult.allowed());
        }

        @Override
        public CompletableFuture<Void> unblock(
            final String type, final String name, final String artifact,
            final String version, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<Void> unblockAll(
            final String type, final String name, final String actor
        ) {
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletableFuture<List<CooldownBlock>> activeBlocks(
            final String type, final String name
        ) {
            return CompletableFuture.completedFuture(List.of());
        }
    }
}

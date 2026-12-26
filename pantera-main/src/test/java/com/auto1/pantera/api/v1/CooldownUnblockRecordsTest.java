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
import com.auto1.pantera.api.RepositoryName;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.repo.CrudRepoSettings;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import javax.json.JsonStructure;
import org.apache.logging.log4j.ThreadContext;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The record of an unblock names the admin who unblocked, also when the
 * thread it is written on last worked for another user. Against the real
 * {@link CooldownHandler} routes — no database, no Docker.
 *
 * @since 2.2.18
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class CooldownUnblockRecordsTest {

    /**
     * Logger of the cooldown admin records.
     */
    private static final String LOGGER = "com.auto1.pantera.cooldown.admin";

    @Test
    void recordOfAnUnblockNamesTheAdmin(final Vertx vertx) throws Exception {
        try (LogCapture logs = LogCapture.of(CooldownUnblockRecordsTest.LOGGER)) {
            final HttpResponse<Buffer> res = WebClient.create(vertx)
                .post(
                    CooldownUnblockRecordsTest.serve(vertx), "127.0.0.1",
                    "/api/v1/repositories/docker_mirror/cooldown/unblock"
                )
                .sendJsonObject(
                    new JsonObject().put("artifact", "node").put("version", "24-alpine")
                )
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            MatcherAssert.assertThat("unblocked", res.statusCode(), new IsEqual<>(204));
            MatcherAssert.assertThat(
                "the record names the admin",
                CooldownUnblockRecordsTest.users(logs.action("cooldown_unblock")),
                new IsEqual<>(List.of("alice"))
            );
        }
    }

    @Test
    void recordOfAnUnblockOfAWholeRepositoryNamesTheAdmin(final Vertx vertx) throws Exception {
        try (LogCapture logs = LogCapture.of(CooldownUnblockRecordsTest.LOGGER)) {
            final HttpResponse<Buffer> res = WebClient.create(vertx)
                .post(
                    CooldownUnblockRecordsTest.serve(vertx), "127.0.0.1",
                    "/api/v1/repositories/docker_mirror/cooldown/unblock-all"
                )
                .send()
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            MatcherAssert.assertThat("unblocked", res.statusCode(), new IsEqual<>(204));
            MatcherAssert.assertThat(
                "the record names the admin",
                CooldownUnblockRecordsTest.users(logs.action("cooldown_unblock_all")),
                new IsEqual<>(List.of("alice"))
            );
        }
    }

    @Test
    void recordsOfABulkUnblockNameTheAdmin(final Vertx vertx) throws Exception {
        try (LogCapture logs = LogCapture.of(CooldownUnblockRecordsTest.LOGGER)) {
            final HttpResponse<Buffer> res = WebClient.create(vertx)
                .post(
                    CooldownUnblockRecordsTest.serve(vertx), "127.0.0.1",
                    "/api/v1/cooldown/unblock"
                )
                .sendJsonObject(
                    new JsonObject().put(
                        "items",
                        new JsonArray().add(
                            new JsonObject().put("repo", "docker_mirror")
                                .put("artifact", "node").put("version", "24-alpine")
                        )
                    )
                )
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            MatcherAssert.assertThat("answered", res.statusCode(), new IsEqual<>(200));
            MatcherAssert.assertThat(
                "the version is unblocked",
                res.bodyAsJsonObject().getJsonArray("unblocked").size(), new IsEqual<>(1)
            );
            MatcherAssert.assertThat(
                "the record of the version names the admin",
                CooldownUnblockRecordsTest.users(logs.action("cooldown_unblock")),
                new IsEqual<>(List.of("alice"))
            );
            MatcherAssert.assertThat(
                "the record of the request names the admin",
                CooldownUnblockRecordsTest.users(logs.action("cooldown_unblock_bulk")),
                new IsEqual<>(List.of("alice"))
            );
        }
    }

    /**
     * The user each record carries.
     *
     * @param records Records
     * @return User names, in order
     */
    private static List<String> users(final List<Map<String, Object>> records) {
        return records.stream()
            .map(record -> String.valueOf(record.get(EcsMdc.USER_NAME)))
            .toList();
    }

    /**
     * Serve the cooldown routes for an admin named alice, on a thread whose
     * logging context still holds another user.
     *
     * @param vertx Vert.x
     * @return Port
     * @throws Exception On failure
     */
    private static int serve(final Vertx vertx) throws Exception {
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
            new Unblocking(), NoopCooldownMetadataService.INSTANCE, null, new OneDockerProxy(),
            new CooldownSettings(true, Duration.ofDays(7)), null, Policy.FREE
        ).register(router);
        final HttpServer server = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server.actualPort();
    }

    /**
     * Cooldown service whose unblocks succeed.
     *
     * @since 2.2.18
     */
    private static final class Unblocking implements CooldownService {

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

    /**
     * Repository settings holding one docker proxy, {@code docker_mirror}.
     *
     * @since 2.2.18
     */
    private static final class OneDockerProxy implements CrudRepoSettings {

        @Override
        public Collection<String> listAll() {
            return List.of("docker_mirror");
        }

        @Override
        public Collection<String> list(final String uname) {
            return this.listAll();
        }

        @Override
        public boolean exists(final RepositoryName rname) {
            return "docker_mirror".equals(rname.toString());
        }

        @Override
        public JsonStructure value(final RepositoryName name) {
            return Json.createObjectBuilder()
                .add("repo", Json.createObjectBuilder().add("type", "docker-proxy"))
                .build();
        }

        @Override
        public void save(final RepositoryName rname, final JsonStructure value) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void delete(final RepositoryName rname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public void move(final RepositoryName rname, final RepositoryName newrname) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean hasSettingsDuplicates(final RepositoryName rname) {
            return false;
        }
    }
}

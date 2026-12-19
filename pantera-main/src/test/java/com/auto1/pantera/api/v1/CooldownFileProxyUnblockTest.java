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

import com.auto1.pantera.api.AuthTokenRest;
import com.auto1.pantera.api.RepositoryName;
import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.api.CooldownResult;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import javax.json.JsonStructure;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * An unblock of a file-proxy file through the cooldown routes releases the
 * block of the file and the {@code latest} block a 2.2.20 node writes for
 * it, by its name or by {@code latest}, in the single and the bulk unblock.
 * Against the real {@link CooldownHandler} routes, no database.
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class CooldownFileProxyUnblockTest {

    /**
     * The file, as the cooldown block names it.
     */
    private static final String FILE = "/tools/cli-1.0.tar.gz";

    /**
     * Versions released for the file.
     */
    private static final List<String> RELEASED = List.of("cli-1.0.tar.gz", "latest");

    @Test
    void anUnblockByLatestReleasesTheFileAndLatest(final Vertx vertx) throws Exception {
        final Recording svc = new Recording();
        final HttpResponse<Buffer> res = WebClient.create(vertx)
            .post(
                CooldownFileProxyUnblockTest.serve(vertx, svc), "127.0.0.1",
                "/api/v1/repositories/files/cooldown/unblock"
            )
            .sendJsonObject(
                new JsonObject().put("artifact", CooldownFileProxyUnblockTest.FILE)
                    .put("version", "latest")
            )
            .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("unblocked", res.statusCode(), new IsEqual<>(204));
        MatcherAssert.assertThat(
            "the block of the file and the latest block are released",
            svc.versions, new IsEqual<>(CooldownFileProxyUnblockTest.RELEASED)
        );
    }

    @Test
    void aBulkUnblockByNameReleasesTheFileAndLatest(final Vertx vertx) throws Exception {
        final Recording svc = new Recording();
        final HttpResponse<Buffer> res = WebClient.create(vertx)
            .post(
                CooldownFileProxyUnblockTest.serve(vertx, svc), "127.0.0.1",
                "/api/v1/cooldown/unblock"
            )
            .sendJsonObject(
                new JsonObject().put(
                    "items",
                    new JsonArray().add(
                        new JsonObject().put("repo", "files")
                            .put("artifact", CooldownFileProxyUnblockTest.FILE)
                            .put("version", "cli-1.0.tar.gz")
                    )
                )
            )
            .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        MatcherAssert.assertThat("answered", res.statusCode(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "the item is unblocked",
            res.bodyAsJsonObject().getJsonArray("unblocked").size(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "the block of the file and the latest block are released",
            svc.versions, new IsEqual<>(CooldownFileProxyUnblockTest.RELEASED)
        );
    }

    /**
     * Serve the cooldown routes for an admin.
     *
     * @param vertx Vert.x
     * @param svc Cooldown service
     * @return Port
     * @throws Exception On failure
     */
    private static int serve(final Vertx vertx, final CooldownService svc) throws Exception {
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.route().handler(
            ctx -> {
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
            svc, NoopCooldownMetadataService.INSTANCE, null, new OneFileProxy(),
            new CooldownSettings(true, Duration.ofDays(7)), null, Policy.FREE
        ).register(router);
        final HttpServer server = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server.actualPort();
    }

    /**
     * Cooldown service that records the versions it unblocks.
     *
     * @since 2.2.21
     */
    private static final class Recording implements CooldownService {

        /**
         * Versions unblocked, in order.
         */
        private final List<String> versions = new CopyOnWriteArrayList<>();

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
            this.versions.add(version);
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
     * Repository settings holding one file proxy, {@code files}.
     *
     * @since 2.2.21
     */
    private static final class OneFileProxy implements CrudRepoSettings {

        @Override
        public Collection<String> listAll() {
            return List.of("files");
        }

        @Override
        public Collection<String> list(final String uname) {
            return this.listAll();
        }

        @Override
        public boolean exists(final RepositoryName rname) {
            return "files".equals(rname.toString());
        }

        @Override
        public JsonStructure value(final RepositoryName name) {
            return Json.createObjectBuilder()
                .add("repo", Json.createObjectBuilder().add("type", "file-proxy"))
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

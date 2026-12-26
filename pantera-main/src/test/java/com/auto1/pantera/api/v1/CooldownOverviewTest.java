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
import com.auto1.pantera.cooldown.config.CooldownSettings;
import com.auto1.pantera.cooldown.impl.NoopCooldownService;
import com.auto1.pantera.cooldown.metadata.NoopCooldownMetadataService;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.repo.CrudRepoSettings;
import io.vertx.core.Vertx;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.WebClient;
import io.vertx.junit5.VertxExtension;
import java.time.Duration;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import javax.json.JsonStructure;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The cooldown overview ({@code GET /api/v1/cooldown/overview}) lists a
 * repository by the cooldown in force for that repository, which a
 * {@code cooldown: duration:} block of its own can set apart from its type.
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class CooldownOverviewTest {

    @Test
    void listsRepositoryWhoseOwnCooldownIsOnWhileItsTypeIsOff(final Vertx vertx)
        throws Exception {
        final CooldownSettings settings = new CooldownSettings(false, Duration.ofDays(7));
        settings.setRepoNameOverride("tf", true, Duration.ofDays(7));
        final JsonObject entry = CooldownOverviewTest.entries(
            vertx, settings, Map.of("tf", "terraform-proxy")
        ).get("tf");
        MatcherAssert.assertThat("listed", entry, new IsNot<>(new IsNull<>()));
        MatcherAssert.assertThat(
            "with its own window", entry.getString("cooldown"), new IsEqual<>("7d")
        );
    }

    @Test
    void showsTheWindowOfTheRepositoryNotOfItsType(final Vertx vertx) throws Exception {
        final CooldownSettings settings = new CooldownSettings(true, Duration.ofDays(3));
        settings.setRepoNameOverride("npm_a", true, Duration.ofDays(10));
        final Map<String, JsonObject> got = CooldownOverviewTest.entries(
            vertx, settings, Map.of("npm_a", "npm-proxy", "npm_b", "npm-proxy")
        );
        MatcherAssert.assertThat(
            "own window", got.get("npm_a").getString("cooldown"), new IsEqual<>("10d")
        );
        MatcherAssert.assertThat(
            "type window for a repository without its own",
            got.get("npm_b").getString("cooldown"), new IsEqual<>("3d")
        );
    }

    @Test
    void leavesOutRepositoryWhoseOwnCooldownIsOffWhileItsTypeIsOn(final Vertx vertx)
        throws Exception {
        final CooldownSettings settings = new CooldownSettings(true, Duration.ofDays(7));
        settings.setRepoNameOverride("npm_off", false, Duration.ofDays(7));
        final Map<String, JsonObject> got = CooldownOverviewTest.entries(
            vertx, settings, Map.of("npm_off", "npm-proxy", "npm_on", "npm-proxy")
        );
        MatcherAssert.assertThat(
            "off for the repository", got.containsKey("npm_off"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "on for the other one", got.containsKey("npm_on"), new IsEqual<>(true)
        );
    }

    @Test
    void leavesOutRepositoriesThatAreNotProxiesOrHaveNoCooldown(final Vertx vertx)
        throws Exception {
        final CooldownSettings settings = new CooldownSettings(false, Duration.ofDays(7));
        settings.setRepoNameOverride("npm_local", true, Duration.ofDays(7));
        final Map<String, JsonObject> got = CooldownOverviewTest.entries(
            vertx, settings, Map.of("npm_local", "npm", "pypi_a", "pypi-proxy")
        );
        MatcherAssert.assertThat(
            "nothing listed", got.isEmpty(), new IsEqual<>(true)
        );
    }

    /**
     * Ask the overview and index its repositories by name.
     *
     * @param vertx Vert.x
     * @param settings Cooldown settings
     * @param repos Repository name to type
     * @return Entries by name
     * @throws Exception On failure
     */
    private static Map<String, JsonObject> entries(
        final Vertx vertx, final CooldownSettings settings, final Map<String, String> repos
    ) throws Exception {
        final Router router = Router.router(vertx);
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
            NoopCooldownService.INSTANCE, NoopCooldownMetadataService.INSTANCE,
            new Repos(repos), settings, null, Policy.FREE
        ).register(router);
        final int port = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
            .get(10, TimeUnit.SECONDS).actualPort();
        final JsonArray arr = WebClient.create(vertx)
            .get(port, "127.0.0.1", "/api/v1/cooldown/overview")
            .send().toCompletionStage().toCompletableFuture()
            .get(10, TimeUnit.SECONDS).bodyAsJsonObject().getJsonArray("repos");
        final Map<String, JsonObject> res = new HashMap<>();
        for (int idx = 0; idx < arr.size(); idx += 1) {
            res.put(arr.getJsonObject(idx).getString("name"), arr.getJsonObject(idx));
        }
        return res;
    }

    /**
     * Repository settings of a fixed set of repositories.
     *
     * @since 2.2.21
     */
    private static final class Repos implements CrudRepoSettings {

        /**
         * Name to type.
         */
        private final Map<String, String> types;

        /**
         * Ctor.
         * @param types Name to type
         */
        Repos(final Map<String, String> types) {
            this.types = new LinkedHashMap<>(types);
        }

        @Override
        public Collection<String> listAll() {
            return List.copyOf(this.types.keySet());
        }

        @Override
        public Collection<String> list(final String uname) {
            return this.listAll();
        }

        @Override
        public boolean exists(final RepositoryName rname) {
            return this.types.containsKey(rname.toString());
        }

        @Override
        public JsonStructure value(final RepositoryName name) {
            return Json.createObjectBuilder()
                .add(
                    "repo",
                    Json.createObjectBuilder().add("type", this.types.get(name.toString()))
                )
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

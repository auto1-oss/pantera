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

import com.auto1.pantera.api.ManageUsers;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.asto.memory.InMemoryStorage;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.PanteraSecurity;
import com.auto1.pantera.test.TestPanteraCaches;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import javax.json.Json;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * The users API and {@code /auth/me} on a server without a database, whose
 * users are the files of the policy storage ({@link ManageUsers}).
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
final class UsersWithoutDatabaseTest {

    /**
     * Users of the policy storage.
     */
    private ManageUsers users;

    /**
     * API server.
     */
    private HttpServer server;

    /**
     * API client.
     */
    private WebClient client;

    /**
     * Warnings logged by the API.
     */
    private Warnings warnings;

    @BeforeEach
    void setUp(final Vertx vertx) throws Exception {
        this.users = new ManageUsers(new BlockingStorage(new InMemoryStorage()));
        for (final String name : new String[] {"carol", "alice", "bob"}) {
            this.users.addOrUpdate(
                Json.createObjectBuilder()
                    .add("email", name + "@example.com")
                    .add("roles", Json.createArrayBuilder().add("dev"))
                    .build(),
                name
            );
        }
        this.users.disable("bob");
        final PanteraSecurity security = new PanteraSecurity() {
            @Override
            public Authentication authentication() {
                return (name, pass) -> Optional.of(new AuthUser(name, "local"));
            }

            @Override
            public Policy<?> policy() {
                return Policy.FREE;
            }

            @Override
            public Optional<Storage> policyStorage() {
                return Optional.empty();
            }
        };
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        router.route().handler(ctx -> {
            ctx.setUser(User.create(new JsonObject().put("sub", "env-admin").put("context", "env")));
            ctx.next();
        });
        new UserHandler(this.users, new TestPanteraCaches(), security).register(router);
        new AuthHandler(null, security.authentication(), this.users, Policy.FREE, null)
            .registerProtected(router);
        this.server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        this.client = WebClient.create(vertx);
        this.warnings = Warnings.of("com.auto1.pantera");
    }

    @AfterEach
    void tearDown() throws Exception {
        this.warnings.close();
        this.client.close();
        this.server.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    @Test
    void listsTheUsersOfThePolicyStorage() throws Exception {
        final HttpResponse<Buffer> rsp = this.get("/api/v1/users");
        MatcherAssert.assertThat("200", rsp.statusCode(), new IsEqual<>(200));
        final JsonObject body = rsp.bodyAsJsonObject();
        MatcherAssert.assertThat("all of them", body.getInteger("total"), new IsEqual<>(3));
        MatcherAssert.assertThat(
            "sorted by name", UsersWithoutDatabaseTest.names(body.getJsonArray("items")),
            new IsEqual<>(List.of("alice", "bob", "carol"))
        );
        MatcherAssert.assertThat(
            "a user not disabled is enabled",
            body.getJsonArray("items").getJsonObject(0).getBoolean("enabled", true),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a disabled user is listed disabled",
            body.getJsonArray("items").getJsonObject(1).getBoolean("enabled"),
            new IsEqual<>(false)
        );
    }

    @Test
    void pagesSortsAndSearchesTheList() throws Exception {
        final JsonObject second = this.get("/api/v1/users?size=2&page=1")
            .bodyAsJsonObject();
        MatcherAssert.assertThat(
            "the second page", UsersWithoutDatabaseTest.names(second.getJsonArray("items")),
            new IsEqual<>(List.of("carol"))
        );
        MatcherAssert.assertThat("of three", second.getInteger("total"), new IsEqual<>(3));
        MatcherAssert.assertThat(
            "descending",
            UsersWithoutDatabaseTest.names(
                this.get("/api/v1/users?sort_dir=desc").bodyAsJsonObject().getJsonArray("items")
            ),
            new IsEqual<>(List.of("carol", "bob", "alice"))
        );
        final JsonObject found = this.get("/api/v1/users?q=ALI").bodyAsJsonObject();
        MatcherAssert.assertThat(
            "a search matches the name, whatever the case",
            UsersWithoutDatabaseTest.names(found.getJsonArray("items")),
            new IsEqual<>(List.of("alice"))
        );
        MatcherAssert.assertThat("and counts the match", found.getInteger("total"), new IsEqual<>(1));
    }

    @Test
    void aPageNumberPastTheEndIsAnEmptyPageNotAnOverflow() throws Exception {
        final HttpResponse<Buffer> rsp = this.get("/api/v1/users?page=2147483647&size=100");
        MatcherAssert.assertThat("200", rsp.statusCode(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "no users on it",
            rsp.bodyAsJsonObject().getJsonArray("items").size(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "of three", rsp.bodyAsJsonObject().getInteger("total"), new IsEqual<>(3)
        );
        MatcherAssert.assertThat(
            "a negative page is the first",
            UsersWithoutDatabaseTest.names(
                this.get("/api/v1/users?page=-4&size=1").bodyAsJsonObject().getJsonArray("items")
            ),
            new IsEqual<>(List.of("alice"))
        );
    }

    @Test
    void equalSortKeysPageInTheOrderOfTheNames() throws Exception {
        this.users.addOrUpdate(Json.createObjectBuilder().build(), "dave");
        final List<String> paged = new ArrayList<>();
        for (int page = 0; page < 4; page += 1) {
            paged.addAll(
                UsersWithoutDatabaseTest.names(
                    this.get(String.format("/api/v1/users?sort=enabled&size=1&page=%d", page))
                        .bodyAsJsonObject().getJsonArray("items")
                )
            );
        }
        MatcherAssert.assertThat(
            "the disabled user first, the enabled ones by name; a user without an email "
                + "is no problem for the sort",
            paged, new IsEqual<>(List.of("bob", "alice", "carol", "dave"))
        );
        MatcherAssert.assertThat(
            "sorting by an email some users lack",
            UsersWithoutDatabaseTest.names(
                this.get("/api/v1/users?sort=email").bodyAsJsonObject().getJsonArray("items")
            ),
            new IsEqual<>(List.of("dave", "alice", "bob", "carol"))
        );
    }

    @Test
    void meOfAUserWithoutAFileLogsNoWarning() throws Exception {
        MatcherAssert.assertThat(
            "200", this.get("/api/v1/auth/me").statusCode(), new IsEqual<>(200)
        );
        MatcherAssert.assertThat(
            "the env user has no user file and that is no warning, there is no database row",
            this.warnings.seen(), new IsEqual<>(List.of())
        );
    }

    private HttpResponse<Buffer> get(final String path) throws Exception {
        return this.client.get(this.server.actualPort(), "127.0.0.1", path)
            .send().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    private static List<String> names(final JsonArray items) {
        final List<String> names = new ArrayList<>();
        for (int idx = 0; idx < items.size(); idx += 1) {
            names.add(items.getJsonObject(idx).getString("name"));
        }
        return names;
    }

    /**
     * Appender keeping the messages logged at {@code WARN} or above.
     */
    private static final class Warnings extends AbstractAppender implements AutoCloseable {

        /**
         * Messages.
         */
        private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

        /**
         * Logger.
         */
        private final Logger logger;

        private Warnings(final Logger logger) {
            super("UsersWithoutDatabaseTest", null, null, true, Property.EMPTY_ARRAY);
            this.logger = logger;
        }

        static Warnings of(final String name) {
            final Warnings capture = new Warnings((Logger) LogManager.getLogger(name));
            capture.start();
            capture.logger.addAppender(capture);
            return capture;
        }

        List<String> seen() {
            synchronized (this.messages) {
                return new ArrayList<>(this.messages);
            }
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getLevel().isMoreSpecificThan(Level.WARN)) {
                this.messages.add(event.getMessage().getFormattedMessage());
            }
        }

        @Override
        public void close() {
            this.logger.removeAppender(this);
            this.stop();
        }
    }
}

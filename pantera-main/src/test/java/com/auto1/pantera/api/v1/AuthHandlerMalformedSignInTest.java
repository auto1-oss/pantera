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

import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.auth.failedlogins.GuardedPasswords;
import com.auto1.pantera.auth.failedlogins.InMemoryFailedLoginStore;
import com.auto1.pantera.auth.failedlogins.LockedOut;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.policy.FailedLoginsConfig;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.logging.log4j.Level;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.Logger;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A token request that lacks the user name or the password is malformed:
 * it is answered {@code 400 BAD_REQUEST}, never reaches the sign-in chain,
 * is not a failed login and logs no error. A wrong password, for
 * comparison, is one.
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
final class AuthHandlerMalformedSignInTest {

    /**
     * Logins the password provider was asked.
     */
    private final AtomicInteger asked = new AtomicInteger();

    /**
     * Failed logins of the installation.
     */
    private FailedLogins logins;

    /**
     * API server.
     */
    private HttpServer server;

    /**
     * API client.
     */
    private WebClient client;

    /**
     * Errors logged by Pantera.
     */
    private Errors errors;

    @BeforeEach
    void setUp(final Vertx vertx) throws Exception {
        final KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        final KeyPair pair = gen.generateKeyPair();
        this.logins = new FailedLogins(
            new InMemoryFailedLoginStore(), () -> new FailedLoginsConfig(0, 1, 60, 3, 0, 0, false)
        );
        final AuthHandler handler = new AuthHandler(
            new JwtTokens(
                (RSAPrivateKey) pair.getPrivate(), (RSAPublicKey) pair.getPublic(),
                null, null, null
            ),
            new LockedOut(
                new GuardedPasswords(
                    (name, pass) -> {
                        this.asked.incrementAndGet();
                        final Optional<AuthUser> res;
                        if ("alice".equals(name) && "secret".equals(pass)) {
                            res = Optional.of(new AuthUser("alice", "test"));
                        } else {
                            res = Optional.empty();
                        }
                        return res;
                    },
                    this.logins
                ),
                this.logins
            ),
            null, Policy.FREE, null, null, null,
            this.logins
        );
        final Router router = Router.router(vertx);
        router.route().handler(BodyHandler.create());
        handler.register(router);
        this.server = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
        this.client = WebClient.create(vertx);
        this.errors = Errors.of("com.auto1.pantera");
    }

    @AfterEach
    void tearDown() throws Exception {
        this.errors.close();
        this.client.close();
        this.server.close().toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"name\":\"alice\",\"password\":\"secret\"}",
        "{\"name\":\"alice\"}",
        "{\"name\":\"alice\",\"pass\":null}",
        "{\"name\":\"alice\",\"pass\":\"\"}",
        "{\"name\":\"alice\",\"pass\":42}",
        "{\"user\":\"alice\",\"pass\":\"secret\"}",
        "{\"name\":\"\",\"pass\":\"secret\"}",
        "{\"name\":[\"alice\"],\"pass\":\"secret\"}",
        "{}"
    })
    void requestWithoutNameOrPasswordIsMalformed(final String body) throws Exception {
        for (int idx = 0; idx < 4; idx += 1) {
            final HttpResponse<Buffer> rsp = this.signIn(body);
            MatcherAssert.assertThat("400", rsp.statusCode(), new IsEqual<>(400));
            MatcherAssert.assertThat(
                "with the code of a bad request",
                rsp.bodyAsJsonObject().getString("error"), new IsEqual<>("BAD_REQUEST")
            );
        }
        MatcherAssert.assertThat(
            "the password provider is not asked", this.asked.get(), new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "no failed login is counted", this.logins.state("alice").failures(),
            new IsEqual<>(0)
        );
        MatcherAssert.assertThat(
            "the user is not locked", this.logins.hasLock("alice"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "and no error is logged", this.errors.seen(), new IsEqual<>(List.of())
        );
        MatcherAssert.assertThat(
            "the right password still signs in",
            this.signIn("{\"name\":\"alice\",\"pass\":\"secret\"}").statusCode(),
            new IsEqual<>(200)
        );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = '|',
        value = {
            "{\"name\":\"alice\"}|pass",
            "{\"name\":\"alice\",\"pass\":null}|pass",
            "{\"name\":\"alice\",\"pass\":42}|pass",
            "{\"pass\":\"secret\"}|name",
            "{\"name\":null,\"pass\":\"secret\"}|name"
        }
    )
    void messageNamesTheMissingField(final String body, final String field) throws Exception {
        final String message = this.signIn(body).bodyAsJsonObject().getString("message");
        MatcherAssert.assertThat(
            "the message names the field", message, new StringContains("'" + field + "'")
        );
        MatcherAssert.assertThat(
            "and only that one", message.contains(field.equals("pass") ? "'name'" : "'pass'"),
            new IsEqual<>(false)
        );
    }

    @Test
    void wrongPasswordIsAFailedLogin() throws Exception {
        MatcherAssert.assertThat(
            "401", this.signIn("{\"name\":\"alice\",\"pass\":\"wrong\"}").statusCode(),
            new IsEqual<>(401)
        );
        MatcherAssert.assertThat(
            "the failure is counted", this.logins.state("alice").failures(), new IsEqual<>(1)
        );
    }

    /**
     * Post a token request.
     *
     * @param body JSON body
     * @return Response
     * @throws Exception On a failure of the request
     */
    private HttpResponse<Buffer> signIn(final String body) throws Exception {
        return this.client
            .post(this.server.actualPort(), "127.0.0.1", "/api/v1/auth/token")
            .putHeader("Content-Type", "application/json")
            .sendBuffer(Buffer.buffer(body))
            .toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
    }

    /**
     * Appender keeping the messages logged at {@code ERROR} or above by a
     * logger and the loggers below it.
     */
    private static final class Errors extends AbstractAppender implements AutoCloseable {

        /**
         * Messages.
         */
        private final List<String> messages = Collections.synchronizedList(new ArrayList<>());

        /**
         * Logger.
         */
        private final Logger logger;

        /**
         * Ctor.
         *
         * @param logger Logger
         */
        private Errors(final Logger logger) {
            super("AuthHandlerMalformedSignInTest", null, null, true, Property.EMPTY_ARRAY);
            this.logger = logger;
        }

        /**
         * Capture the errors of a logger.
         *
         * @param name Logger name
         * @return Capture
         */
        static Errors of(final String name) {
            final Errors capture = new Errors((Logger) LogManager.getLogger(name));
            capture.start();
            capture.logger.addAppender(capture);
            return capture;
        }

        /**
         * Messages logged so far.
         *
         * @return Messages
         */
        List<String> seen() {
            synchronized (this.messages) {
                return new ArrayList<>(this.messages);
            }
        }

        @Override
        public void append(final LogEvent event) {
            if (event.getLevel().isMoreSpecificThan(Level.ERROR)) {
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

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
import com.auto1.pantera.audit.AuditEvent;
import com.auto1.pantera.audit.AuditService;
import com.auto1.pantera.audit.AuditServiceRegistry;
import com.auto1.pantera.http.cache.FileProxyMetadataSettingsRegistry;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.FileProxyMetadataSettingsLoader;
import com.auto1.pantera.test.InMemoryAuthSettings;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.User;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.client.HttpRequest;
import io.vertx.ext.web.client.HttpResponse;
import io.vertx.ext.web.client.WebClient;
import io.vertx.ext.web.handler.BodyHandler;
import io.vertx.junit5.VertxExtension;
import java.security.PermissionCollection;
import java.security.Permissions;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.StringContains;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

/**
 * HTTP contract of {@code GET}/{@code PUT /api/v1/admin/file-proxy-metadata-settings},
 * against the real {@link AdminAuthHandler} routes over an in-memory
 * {@code auth_settings} table.
 *
 * @since 2.2.21
 */
@ExtendWith(VertxExtension.class)
@Timeout(60)
final class AdminAuthHandlerFileProxyMetadataSettingsTest {

    /**
     * Endpoint path.
     */
    private static final String PATH = "/api/v1/admin/file-proxy-metadata-settings";

    /**
     * Settings table.
     */
    private InMemoryAuthSettings table;

    /**
     * Audit events recorded.
     */
    private final List<AuditEvent> audit = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        this.table = new InMemoryAuthSettings();
        AuditServiceRegistry.instance().setSharedService(
            (AuditService) event -> {
                this.audit.add(event);
                return CompletableFuture.completedFuture(null);
            }
        );
    }

    @AfterEach
    void tearDown() {
        FileProxyMetadataSettingsLoader.uninstall();
        AuditServiceRegistry.instance().clear();
    }

    @Test
    void getAnswersTheDefaultsWithoutARow(final Vertx vertx) throws Exception {
        this.install();
        final HttpResponse<Buffer> res = AdminAuthHandlerFileProxyMetadataSettingsTest.call(
            vertx, this.serve(vertx, Policy.FREE), HttpMethod.GET, null
        );
        MatcherAssert.assertThat("GET answers 200", res.statusCode(), new IsEqual<>(200));
        MatcherAssert.assertThat(
            "the default paths",
            res.bodyAsJsonObject().getJsonArray("file_proxy_metadata_paths").getList(),
            new IsEqual<>(List.of("**/index.json"))
        );
        MatcherAssert.assertThat(
            "the default period, ISO-8601",
            res.bodyAsJsonObject().getString("file_proxy_metadata_max_age"),
            new IsEqual<>("PT2H")
        );
    }

    @Test
    void putWritesRowsReloadsAndAudits(final Vertx vertx) throws Exception {
        this.install();
        final int port = this.serve(vertx, Policy.FREE);
        final HttpResponse<Buffer> put = AdminAuthHandlerFileProxyMetadataSettingsTest.call(
            vertx, port, HttpMethod.PUT,
            new JsonObject()
                .put("file_proxy_metadata_paths", new JsonArray().add("**/versions.json"))
                .put("file_proxy_metadata_max_age", "PT30M")
        );
        MatcherAssert.assertThat("PUT answers 204", put.statusCode(), new IsEqual<>(204));
        MatcherAssert.assertThat(
            "the paths row is a JSON array",
            new JsonArray(this.table.rows().get("file_proxy_metadata_paths")).getList(),
            new IsEqual<>(List.of("**/versions.json"))
        );
        MatcherAssert.assertThat(
            "the period row",
            this.table.rows().get("file_proxy_metadata_max_age"), new IsEqual<>("PT30M")
        );
        MatcherAssert.assertThat(
            "the registry of files-adapter sees the change",
            FileProxyMetadataSettingsRegistry.active().maxAge(),
            new IsEqual<>(Duration.ofMinutes(30))
        );
        MatcherAssert.assertThat(
            "one audit event of the change", this.audit.size(), new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "audit action", this.audit.get(0).action(),
            new IsEqual<>("FILE_PROXY_METADATA_SETTINGS")
        );
        MatcherAssert.assertThat(
            "audit actor", this.audit.get(0).actor(), new IsEqual<>("alice")
        );
        MatcherAssert.assertThat(
            "audit success", this.audit.get(0).success(), new IsEqual<>(true)
        );
    }

    @Test
    void putOneKeyKeepsTheOther(final Vertx vertx) throws Exception {
        this.install();
        final int port = this.serve(vertx, Policy.FREE);
        AdminAuthHandlerFileProxyMetadataSettingsTest.call(
            vertx, port, HttpMethod.PUT, new JsonObject().put("file_proxy_metadata_max_age", "P1D")
        );
        final JsonObject got = AdminAuthHandlerFileProxyMetadataSettingsTest.call(
            vertx, port, HttpMethod.GET, null
        ).bodyAsJsonObject();
        MatcherAssert.assertThat(
            "the period is the new one", got.getString("file_proxy_metadata_max_age"),
            new IsEqual<>("PT24H")
        );
        MatcherAssert.assertThat(
            "the paths are untouched",
            got.getJsonArray("file_proxy_metadata_paths").getList(),
            new IsEqual<>(List.of("**/index.json"))
        );
    }

    @Test
    void putInvalidValuesIsRefusedAndWritesNothing(final Vertx vertx) throws Exception {
        this.install();
        final int port = this.serve(vertx, Policy.FREE);
        final Object[][] cases = {
            {"file_proxy_metadata_paths", new JsonArray().add("a/[b")},
            {"file_proxy_metadata_paths", new JsonArray().add(" ")},
            {"file_proxy_metadata_paths", new JsonArray().add(1)},
            {"file_proxy_metadata_paths", "**/index.json"},
            {"file_proxy_metadata_max_age", "2 hours"},
            {"file_proxy_metadata_max_age", "PT0S"},
            {"file_proxy_metadata_max_age", 7200},
        };
        for (final Object[] one : cases) {
            final HttpResponse<Buffer> res = AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.PUT, new JsonObject().put((String) one[0], one[1])
            );
            MatcherAssert.assertThat(
                String.format("%s=%s is refused with 400", one[0], one[1]),
                res.statusCode(), new IsEqual<>(400)
            );
            MatcherAssert.assertThat(
                String.format("the answer names %s", one[0]),
                res.bodyAsJsonObject().getString("message"), new StringContains((String) one[0])
            );
        }
        MatcherAssert.assertThat(
            "nothing is written", this.table.rows().isEmpty(), new IsEqual<>(true)
        );
        MatcherAssert.assertThat("nothing is audited", this.audit.isEmpty(), new IsEqual<>(true));
    }

    @Test
    void putUnknownKeyNullOrNoBodyIsRefused(final Vertx vertx) throws Exception {
        this.install();
        final int port = this.serve(vertx, Policy.FREE);
        MatcherAssert.assertThat(
            "an unknown key",
            AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.PUT, new JsonObject().put("other", 1)
            ).statusCode(),
            new IsEqual<>(400)
        );
        MatcherAssert.assertThat(
            "a JSON null",
            AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.PUT,
                new JsonObject().putNull("file_proxy_metadata_max_age")
            ).statusCode(),
            new IsEqual<>(400)
        );
        MatcherAssert.assertThat(
            "an empty body",
            AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.PUT, new JsonObject()
            ).statusCode(),
            new IsEqual<>(400)
        );
        MatcherAssert.assertThat(
            "nothing is written", this.table.rows().isEmpty(), new IsEqual<>(true)
        );
    }

    @Test
    void nonAdminIsRefused(final Vertx vertx) throws Exception {
        this.install();
        final Policy<PermissionCollection> none = user -> new Permissions();
        final int port = this.serve(vertx, none);
        MatcherAssert.assertThat(
            "GET is forbidden",
            AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.GET, null
            ).statusCode(),
            new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "PUT is forbidden",
            AdminAuthHandlerFileProxyMetadataSettingsTest.call(
                vertx, port, HttpMethod.PUT,
                new JsonObject().put("file_proxy_metadata_max_age", "PT1H")
            ).statusCode(),
            new IsEqual<>(403)
        );
        MatcherAssert.assertThat(
            "nothing is written", this.table.rows().isEmpty(), new IsEqual<>(true)
        );
    }

    private void install() {
        FileProxyMetadataSettingsLoader.install(this.table.dao());
    }

    private int serve(final Vertx vertx, final Policy<?> policy) throws Exception {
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
        new AdminAuthHandler(this.table.dao(), null, null, policy).register(router);
        final HttpServer server = vertx.createHttpServer().requestHandler(router)
            .listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        return server.actualPort();
    }

    private static HttpResponse<Buffer> call(
        final Vertx vertx, final int port, final HttpMethod method, final JsonObject body
    ) throws Exception {
        final HttpRequest<Buffer> req = WebClient.create(vertx)
            .request(method, port, "127.0.0.1", AdminAuthHandlerFileProxyMetadataSettingsTest.PATH);
        final var future = body == null ? req.send() : req.sendJsonObject(body);
        return future.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}

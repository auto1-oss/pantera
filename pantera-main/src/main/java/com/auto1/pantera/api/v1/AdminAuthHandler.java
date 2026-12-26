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

import com.auto1.pantera.api.AuthzHandler;
import com.auto1.pantera.api.perms.ApiAdminPermission;
import com.auto1.pantera.api.v1.admin.AdminMutation;
import com.auto1.pantera.auth.RevocationBlocklist;
import com.auto1.pantera.cache.CacheBroadcast;
import com.auto1.pantera.db.dao.AuthSettingsDao;
import com.auto1.pantera.db.dao.UserTokenDao;
import com.auto1.pantera.http.context.HandlerExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.security.pgp.ArmoredKey;
import com.auto1.pantera.security.pgp.ScopeSnapshot;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import com.auto1.pantera.security.pgp.ScopedKeyrings;
import com.auto1.pantera.security.policy.Policy;
import io.vertx.core.json.DecodeException;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Admin-only handler for auth settings management and user token revocation.
 * Registers protected endpoints under /api/v1/admin/.
 * @since 2.1.0
 */
public final class AdminAuthHandler {

    /**
     * Minimum allowed value for access_token_ttl_seconds setting.
     */
    private static final int MIN_ACCESS_TOKEN_TTL = 60;

    /**
     * TTL in seconds for user-level revocation blocklist entries (2 hours).
     */
    private static final int REVOKE_USER_TTL_SECONDS = 7200;

    /**
     * Auth settings DAO.
     */
    private final AuthSettingsDao settingsDao;

    /**
     * User token DAO.
     */
    private final UserTokenDao tokenDao;

    /**
     * Revocation blocklist for in-memory/cache invalidation.
     */
    private final RevocationBlocklist blocklist;

    /**
     * Security policy for authorization checks.
     */
    private final Policy<?> policy;

    /**
     * Cross-node cache-invalidation broadcast. Null in single-instance /
     * Valkey-less deployments — breaker/bulkhead settings changes then stay
     * local-node-only exactly as before 2.3.0 (no peers to broadcast to).
     */
    private final CacheBroadcast pubSub;

    /**
     * PGP keyring the keyring routes change.
     */
    private final ScopedKeyring keyring;

    /**
     * Tells the keyring of this node and the other nodes about a change.
     */
    private final PgpKeyringSync sync;

    /**
     * Ctor; the keyring routes use the keyring of the process.
     * @param settingsDao Auth settings DAO
     * @param tokenDao User token DAO
     * @param blocklist Revocation blocklist
     * @param policy Security policy
     */
    public AdminAuthHandler(final AuthSettingsDao settingsDao,
        final UserTokenDao tokenDao, final RevocationBlocklist blocklist,
        final Policy<?> policy) {
        this(settingsDao, tokenDao, blocklist, policy, ScopedKeyrings.active());
    }

    /**
     * Ctor for one node: keyring changes reach no other node.
     * @param settingsDao Auth settings DAO
     * @param tokenDao User token DAO
     * @param blocklist Revocation blocklist
     * @param policy Security policy
     * @param keyring PGP keyring
     */
    public AdminAuthHandler(final AuthSettingsDao settingsDao,
        final UserTokenDao tokenDao, final RevocationBlocklist blocklist,
        final Policy<?> policy, final ScopedKeyring keyring) {
        this(settingsDao, tokenDao, blocklist, policy, keyring, Optional.empty());
    }

    /**
     * Ctor.
     * @param settingsDao Auth settings DAO
     * @param tokenDao User token DAO
     * @param blocklist Revocation blocklist
     * @param policy Security policy
     * @param keyring PGP keyring
     * @param bus Cross-node cache invalidation, when Valkey is configured: a
     *  keyring change is announced on it (namespace {@code pgp-keyring}), and
     *  so is a change of the breaker, bulkhead and client base URL settings
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public AdminAuthHandler(final AuthSettingsDao settingsDao,
        final UserTokenDao tokenDao, final RevocationBlocklist blocklist,
        final Policy<?> policy, final ScopedKeyring keyring,
        final Optional<? extends CacheBroadcast> bus) {
        this.settingsDao = settingsDao;
        this.tokenDao = tokenDao;
        this.blocklist = blocklist;
        this.policy = policy;
        this.pubSub = bus.orElse(null);
        this.keyring = keyring;
        this.sync = new PgpKeyringSync(bus);
    }

    /**
     * Register admin auth routes. All require JWT authentication (via global
     * filter) AND admin-level authorization (ApiUserPermission.DELETE).
     * @param router Router
     */
    public void register(final Router router) {
        final AuthzHandler adminAuthz = new AuthzHandler(
            this.policy, ApiAdminPermission.ADMIN
        );
        router.get("/api/v1/admin/auth-settings")
            .handler(adminAuthz).handler(this::getSettings);
        router.put("/api/v1/admin/auth-settings")
            .handler(adminAuthz).handler(this::updateSettings);
        router.post("/api/v1/admin/revoke-user/:username")
            .handler(adminAuthz).handler(this::revokeUser);
        router.get("/api/v1/admin/circuit-breaker-settings")
            .handler(adminAuthz).handler(this::getCircuitBreakerSettings);
        router.put("/api/v1/admin/circuit-breaker-settings")
            .handler(adminAuthz).handler(this::updateCircuitBreakerSettings);
        router.get("/api/v1/admin/upstream-breaker-settings")
            .handler(adminAuthz).handler(this::getUpstreamBreakerSettings);
        router.put("/api/v1/admin/upstream-breaker-settings")
            .handler(adminAuthz).handler(this::updateUpstreamBreakerSettings);
        router.get("/api/v1/admin/docker-settings")
            .handler(adminAuthz).handler(this::getDockerSettings);
        router.put("/api/v1/admin/docker-settings")
            .handler(adminAuthz).handler(this::updateDockerSettings);
        router.get("/api/v1/admin/client-base-url-settings")
            .handler(adminAuthz).handler(this::getClientBaseUrlSettings);
        router.put("/api/v1/admin/client-base-url-settings")
            .handler(adminAuthz).handler(this::updateClientBaseUrlSettings);
        router.get("/api/v1/admin/file-proxy-metadata-settings")
            .handler(adminAuthz).handler(this::getFileProxyMetadataSettings);
        router.put("/api/v1/admin/file-proxy-metadata-settings")
            .handler(adminAuthz).handler(this::updateFileProxyMetadataSettings);
        router.get("/api/v1/admin/pgp-keys")
            .handler(adminAuthz).handler(this::listPgpKeys);
        router.post("/api/v1/admin/pgp-keys")
            .handler(adminAuthz).handler(this::addPgpKey);
        router.post("/api/v1/admin/pgp-keys/:keyId/approve")
            .handler(adminAuthz).handler(this::approvePgpKey);
        router.delete("/api/v1/admin/pgp-keys/:keyId")
            .handler(adminAuthz).handler(this::dropPgpKey);
        router.get("/api/v1/admin/pgp-scopes")
            .handler(adminAuthz).handler(this::listPgpScopes);
        router.put("/api/v1/admin/pgp-scopes/mark")
            .handler(adminAuthz).handler(this::markPgpScope);
    }

    /**
     * Scope of a key added without one.
     */
    private static final String MAVEN = ScopedKeyring.MAVEN;

    /**
     * Why a key may verify nothing, as the answers of the keyring routes
     * name it.
     */
    private static final String UNUSABLE = "revoked, no valid user id, no signing key, or"
        + " signing subkeys without their back-signature";

    /**
     * Prefix of the scopes that pin a key on first use: the providers of a
     * registry namespace.
     */
    private static final String FIRST_USE = "terraform:";

    /**
     * A 64-bit key id as the keyring routes take it.
     */
    private static final Pattern KEY_ID = Pattern.compile("[0-9A-Fa-f]{16}");

    /**
     * What an approval came to.
     */
    private enum KeyChange {
        /**
         * The key was changed.
         */
        DONE,

        /**
         * The scope holds no such pending key.
         */
        NOT_FOUND,

        /**
         * The key may not sign, so it is not approved.
         */
        UNUSABLE
    }

    /**
     * GET /api/v1/admin/pgp-keys[?scope=] — every stored key, of one scope
     * when {@code scope} is given; never the key material.
     * @param ctx Routing context
     */
    private void listPgpKeys(final RoutingContext ctx) {
        final String raw = ctx.request().getParam("scope");
        final Optional<String> scope;
        if (raw == null) {
            scope = Optional.empty();
        } else {
            scope = AdminAuthHandler.scopeOf(ctx, raw);
            if (scope.isEmpty()) {
                return;
            }
        }
        CompletableFuture.supplyAsync(this.keyring::all, HandlerExecutor.get())
            .whenComplete((all, err) -> {
                if (err != null) {
                    ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
                } else {
                    final JsonArray keys = new JsonArray();
                    for (final ScopedKeyring.ScopedKey key : all) {
                        if (scope.isEmpty() || scope.get().equals(key.scope())) {
                            keys.add(AdminAuthHandler.json(key));
                        }
                    }
                    ctx.response()
                        .setStatusCode(200)
                        .putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("keys", keys).encode());
                }
            });
    }

    /**
     * POST /api/v1/admin/pgp-keys — body {@code {"scope": "maven",
     * "public_key_armored": "...", "description": "..."}}: trust one OpenPGP
     * v4 public key in a scope ({@code maven} when none is given), as kept by
     * {@link ArmoredKey#parse(byte[])}. A key the scope holds (same
     * fingerprint) is joined with the stored copy, whatever the new copy
     * carries, so a revocation in either copy is kept: it becomes trusted
     * when the joined key may sign, and keeps its state when it verifies
     * nothing. Answers 201 with the scope, id and fingerprint of the key,
     * and the old rows of the subkeys it revoked, dropped with it
     * ({@code dropped}, when there are any); 400 when the body is not one v4 public key of at most 64 KiB or the
     * keyring refuses it; 409 {@code pgp_key_unusable} when the key verifies
     * nothing: a key the scope does not hold is not added, the stored copy of
     * a key it holds took the new copy and verifies nothing (the message
     * says which, and names the old rows of the key dropped with it), or
     * nothing is changed because the join or its drop of old rows would let
     * keys verify that are revoked in the scope or by this copy
     * ({@link ScopedKeyring.Widening}; the message names them, and the rows
     * to drop first, in order). The key is parsed on a worker: it verifies
     * every signature the key carries.
     * @param ctx Routing context
     */
    private void addPgpKey(final RoutingContext ctx) {
        final JsonObject body = AdminAuthHandler.jsonBody(ctx);
        if (body == null) {
            return;
        }
        if (!(body.getValue("public_key_armored") instanceof String armored)
            || armored.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "public_key_armored is required");
            return;
        }
        final Object about = body.getValue("description");
        if (about != null && !(about instanceof String)) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "description must be a string");
            return;
        }
        final Optional<String> scope = AdminAuthHandler.scopeOf(
            ctx, body.getValue("scope", AdminAuthHandler.MAVEN)
        );
        if (scope.isEmpty()) {
            return;
        }
        final byte[] data = armored.getBytes(StandardCharsets.UTF_8);
        final String description = (String) about;
        final AdminMutation mutation = new AdminMutation(ctx);
        final String actor = mutation.actor();
        CompletableFuture.supplyAsync(
            () -> this.add(scope.get(), data, description, actor),
            HandlerExecutor.get()
        ).whenComplete((added, err) -> {
            final Throwable cause = AdminAuthHandler.cause(err);
            if (cause instanceof IllegalArgumentException) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "public_key_armored is not accepted: " + cause.getMessage());
            } else if (cause instanceof ScopedKeyring.Widening widening) {
                final String then;
                if (widening.keys().contains(widening.key())) {
                    then = ". Key " + widening.key() + " then verifies nothing. Do not add this"
                        + " copy again: without its designated revoker's key in the scope, its"
                        + " revocation cannot be verified";
                } else {
                    then = ", and the copy can then be added";
                }
                ApiResponse.sendError(ctx, 409, "pgp_key_unusable",
                    "Key " + widening.key() + ": adding this copy would let keys verify that are"
                        + " revoked now, in the scope or by this copy: "
                        + AdminAuthHandler.first(widening) + then);
            } else if (err != null) {
                mutation.record(
                    "pgp_key_add", "PGP_KEY_ADD", "unknown",
                    "Admin failed to add a PGP key to scope " + scope.get(),
                    Map.of("scope", scope.get()), err
                );
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else if (!added.stored()) {
                ApiResponse.sendError(ctx, 409, "pgp_key_unusable",
                    "The key has no key that may sign (" + AdminAuthHandler.UNUSABLE
                        + ") and is not added");
            } else if (!added.verifies()) {
                final ArmoredKey key = added.key();
                final Map<String, Object> details =
                    AdminAuthHandler.added(scope.get(), key, description);
                details.put("verifies", false);
                final String old;
                if (added.dropped().isEmpty()) {
                    old = "";
                } else {
                    details.put("dropped", added.dropped());
                    old = ". The old rows of its keys are dropped: "
                        + String.join(", ", added.dropped());
                }
                mutation.record(
                    "pgp_key_add", "PGP_KEY_ADD", key.keyIdHex(),
                    "Admin added a copy of PGP key " + key.keyIdHex() + " to scope "
                        + scope.get() + "; joined with the stored copy, it verifies nothing"
                        + old,
                    details, null
                );
                ApiResponse.sendError(ctx, 409, "pgp_key_unusable",
                    "Key " + key.keyIdHex() + " has no key that may sign ("
                        + AdminAuthHandler.UNUSABLE + "). The scope holds it: the stored copy"
                        + " took the signatures of this one, its revocations included, and"
                        + " verifies nothing" + old);
            } else {
                final ArmoredKey key = added.key();
                final Map<String, Object> details =
                    AdminAuthHandler.added(scope.get(), key, description);
                final JsonObject entry = new JsonObject()
                    .put("scope", scope.get())
                    .put("key_id_hex", key.keyIdHex())
                    .put("fingerprint", key.fingerprint());
                final String old;
                if (added.dropped().isEmpty()) {
                    old = "";
                } else {
                    details.put("dropped", added.dropped());
                    entry.put("dropped", new JsonArray(added.dropped()));
                    old = "; the old rows of its revoked subkeys are dropped: "
                        + String.join(", ", added.dropped());
                }
                mutation.record(
                    "pgp_key_add", "PGP_KEY_ADD", key.keyIdHex(),
                    "Admin added PGP key " + key.keyIdHex() + " to scope " + scope.get() + old,
                    details, null
                );
                ctx.response()
                    .setStatusCode(201)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject().put("keys", new JsonArray().add(entry)).encode());
            }
        });
    }

    /**
     * POST /api/v1/admin/pgp-keys/:keyId/approve?scope= — trust a pending
     * key. 404 when the scope holds no such pending key; 409
     * {@code pgp_key_unusable} when the key may not sign.
     * @param ctx Routing context
     */
    private void approvePgpKey(final RoutingContext ctx) {
        final Optional<String> id = AdminAuthHandler.keyIdOf(ctx);
        if (id.isEmpty()) {
            return;
        }
        final Optional<String> scope =
            AdminAuthHandler.scopeOf(ctx, ctx.request().getParam("scope"));
        if (scope.isEmpty()) {
            return;
        }
        final AdminMutation mutation = new AdminMutation(ctx);
        final String actor = mutation.actor();
        CompletableFuture.supplyAsync(
            () -> {
                final List<ScopedKeyring.ScopedKey> rows = this.stored(scope.get());
                final Optional<ScopedKeyring.ScopedKey> row = rows.stream()
                    .filter(key -> key.keyIdHex().equals(id.get())).findFirst();
                final KeyChange res;
                if (row.isEmpty() || !ScopeSnapshot.PENDING.equals(row.get().state())) {
                    res = KeyChange.NOT_FOUND;
                } else if (!AdminAuthHandler.usable(row.get(), rows)) {
                    res = KeyChange.UNUSABLE;
                } else if (this.keyring.approve(scope.get(), id.get(), actor)) {
                    this.sync.changed(this.keyring, scope.get());
                    res = KeyChange.DONE;
                } else {
                    res = KeyChange.NOT_FOUND;
                }
                return res;
            },
            HandlerExecutor.get()
        ).whenComplete((change, err) -> {
            if (err != null || change == KeyChange.DONE) {
                mutation.record(
                    "pgp_key_approve", "PGP_KEY_APPROVE", id.get(),
                    "Admin approved PGP key " + id.get() + " in scope " + scope.get(),
                    Map.of("scope", scope.get(), "key_id_hex", id.get()), err
                );
            }
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else if (change == KeyChange.UNUSABLE) {
                ApiResponse.sendError(ctx, 409, "pgp_key_unusable",
                    "Key " + id.get() + " has no key that may sign ("
                        + AdminAuthHandler.UNUSABLE + ") and is not approved");
            } else if (change == KeyChange.NOT_FOUND) {
                ApiResponse.sendError(ctx, 404, "NOT_FOUND",
                    "No pending key " + id.get() + " in scope " + scope.get());
            } else {
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * DELETE /api/v1/admin/pgp-keys/:keyId?scope=[&force=true] — drop a key,
     * trusted or pending, with the old rows (added by hand on 2.2.20 or
     * stored by a 2.3.0 pre-release) that share a key with it
     * ({@link ScopeSnapshot#dropped}); the audit lists every row the keyring
     * removed. 404 when the scope holds no such key; 409
     * {@code last_trusted_key} when the rows the drop would remove hold every
     * trusted key of a {@code terraform:} scope, unless {@code force=true}:
     * without a trusted key, the next key offered for the scope is pinned on
     * first use. The keyring checks this under the lock of the scope. The
     * scope that pins nothing on first use ({@code maven}) never
     * answers it. HashiCorp's releases read the scope of its providers
     * ({@code terraform:registry.terraform.io/hashicorp}), so that scope is
     * guarded like any other. 409 {@code CONFLICT}, in any scope and with
     * {@code force=true} too, when the drop would let keys verify that are
     * revoked in the scope ({@link ScopedKeyring.Widening}): nothing is
     * removed or audited, and the message names the keys and the rows to
     * drop first, in order.
     * @param ctx Routing context
     */
    private void dropPgpKey(final RoutingContext ctx) {
        final Optional<String> id = AdminAuthHandler.keyIdOf(ctx);
        if (id.isEmpty()) {
            return;
        }
        final Optional<String> scope =
            AdminAuthHandler.scopeOf(ctx, ctx.request().getParam("scope"));
        if (scope.isEmpty()) {
            return;
        }
        final boolean force = "true".equalsIgnoreCase(ctx.request().getParam("force"));
        final AdminMutation mutation = new AdminMutation(ctx);
        final String actor = mutation.actor();
        final boolean keep = !force && scope.get().startsWith(AdminAuthHandler.FIRST_USE);
        CompletableFuture.supplyAsync(
            () -> {
                final ScopedKeyring.Dropped res =
                    this.keyring.drop(scope.get(), id.get(), keep, actor);
                if (!res.removed().isEmpty()) {
                    this.sync.changed(this.keyring, scope.get());
                }
                return res;
            },
            HandlerExecutor.get()
        ).whenComplete((dropped, err) -> {
            final Throwable cause = AdminAuthHandler.cause(err);
            final boolean refused = cause instanceof ScopedKeyring.Widening;
            if (!refused && (err != null || !dropped.removed().isEmpty())) {
                mutation.record(
                    "pgp_key_drop", "PGP_KEY_DROP", id.get(),
                    "Admin dropped PGP key " + id.get() + " from scope " + scope.get()
                        + (force ? " (forced)" : ""),
                    Map.of(
                        "scope", scope.get(), "key_id_hex", id.get(), "force", force,
                        "dropped", err == null ? dropped.removed() : List.of()
                    ),
                    err
                );
            }
            if (cause instanceof ScopedKeyring.Widening widening) {
                final String then;
                if (widening.keys().contains(id.get())) {
                    then = "";
                } else {
                    then = ", and key " + id.get() + " can then be dropped";
                }
                ApiResponse.sendError(ctx, 409, "CONFLICT",
                    "Dropping key " + id.get() + " from scope " + scope.get() + " would let keys"
                        + " verify that are revoked now: " + AdminAuthHandler.first(widening)
                        + then);
            } else if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else if (dropped.lastTrusted()) {
                ApiResponse.sendError(ctx, 409, "last_trusted_key",
                    "Dropping key " + id.get() + " would remove the last trusted key of scope "
                        + scope.get() + ": without a trusted key the next key offered for the"
                        + " scope is pinned on first use. Add force=true to drop it");
            } else if (dropped.removed().isEmpty()) {
                ApiResponse.sendError(ctx, 404, "NOT_FOUND",
                    "No key " + id.get() + " in scope " + scope.get());
            } else {
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * GET /api/v1/admin/pgp-scopes — every scope with a mark.
     * @param ctx Routing context
     */
    private void listPgpScopes(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(this.keyring::marks, HandlerExecutor.get())
            .whenComplete((marks, err) -> {
                if (err != null) {
                    ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
                } else {
                    final JsonArray scopes = new JsonArray();
                    for (final ScopedKeyring.ScopeMark mark : marks) {
                        scopes.add(
                            new JsonObject()
                                .put("scope", mark.scope())
                                .put("mark", mark.mark().name().toLowerCase(Locale.ROOT))
                                .put("requested_for", mark.requestedFor())
                                .put("marked_by", mark.markedBy())
                                .put("marked_at", AdminAuthHandler.instant(mark.markedAt()))
                        );
                    }
                    ctx.response()
                        .setStatusCode(200)
                        .putHeader("Content-Type", "application/json")
                        .end(new JsonObject().put("scopes", scopes).encode());
                }
            });
    }

    /**
     * PUT /api/v1/admin/pgp-scopes/mark — body {@code {"scope": "...",
     * "mark": "unsigned_allowed" | "none"}}: allow packages without a
     * signature in a scope, or expect a signature again.
     * @param ctx Routing context
     */
    private void markPgpScope(final RoutingContext ctx) {
        final JsonObject body = AdminAuthHandler.jsonBody(ctx);
        if (body == null) {
            return;
        }
        final Object raw = body.getValue("mark");
        final ScopedKeyring.Mark mark;
        if ("unsigned_allowed".equals(raw)) {
            mark = ScopedKeyring.Mark.UNSIGNED_ALLOWED;
        } else if ("none".equals(raw)) {
            mark = ScopedKeyring.Mark.NONE;
        } else {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "mark must be \"unsigned_allowed\" or \"none\"");
            return;
        }
        final Optional<String> scope = AdminAuthHandler.scopeOf(ctx, body.getValue("scope"));
        if (scope.isEmpty()) {
            return;
        }
        final String name = mark.name().toLowerCase(Locale.ROOT);
        final AdminMutation mutation = new AdminMutation(ctx);
        final String actor = mutation.actor();
        CompletableFuture.runAsync(
            () -> {
                this.keyring.setMark(scope.get(), mark, actor);
                this.sync.changed(this.keyring, scope.get());
            },
            HandlerExecutor.get()
        ).whenComplete((ignored, err) -> {
            mutation.record(
                "pgp_scope_mark", "PGP_SCOPE_MARK", scope.get(),
                "Admin set the mark of PGP key scope " + scope.get() + " to " + name,
                Map.of("scope", scope.get(), "mark", name), err
            );
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * The failure behind a completion.
     * @param err Failure of a future, or null
     * @return Its cause, unwrapped from a {@link java.util.concurrent.CompletionException}
     */
    private static Throwable cause(final Throwable err) {
        Throwable res = err;
        if (res instanceof java.util.concurrent.CompletionException && res.getCause() != null) {
            res = res.getCause();
        }
        return res;
    }

    /**
     * What a change refused because it would let revoked keys verify
     * ({@link ScopedKeyring.Widening}) asks of the admin: the keys, that
     * nothing is changed, and the rows to drop first, in order. They hold
     * those keys, so dropping them takes trust away.
     * @param refused The refusal
     * @return Text for the answer
     */
    private static String first(final ScopedKeyring.Widening refused) {
        return String.join(", ", refused.keys()) + ". Nothing is changed. Drop their rows first,"
            + " in this order: " + String.join(", ", refused.rows()) + "; that takes trust away";
    }

    /**
     * Add a key for an admin. A key the scope holds (same fingerprint, or
     * old rows under its subkeys' ids whose block holds it) is joined with
     * the stored copy,
     * whatever the new copy carries, so the revocations of either copy
     * count, and when it then verifies nothing the keyring drops its old
     * rows, or when it may sign those of the subkeys it revoked
     * ({@link ScopeSnapshot#retired}); a key the scope does not hold is
     * stored only when it may sign.
     * @param scope Scope, in lower case
     * @param data The key as the admin gave it
     * @param description Description, or null
     * @param actor Admin
     * @return What came of it
     */
    private Added add(
        final String scope, final byte[] data, final String description, final String actor
    ) {
        final ArmoredKey key = ArmoredKey.parse(data);
        final List<ScopedKeyring.ScopedKey> rows = this.stored(scope);
        final Optional<ScopedKeyring.ScopedKey> held = AdminAuthHandler.held(rows, key);
        final Added res;
        if (held.isPresent() || !ScopeSnapshot.oldRows(rows, key).isEmpty()) {
            final boolean before = ScopeSnapshot.trusts(rows, key);
            this.keyring.add(scope, data, description, actor);
            this.sync.changed(this.keyring, scope);
            final List<ScopedKeyring.ScopedKey> after = this.stored(scope);
            final boolean verifies = ScopeSnapshot.trusts(after, key);
            if (before && !verifies) {
                ScopeSnapshot.stopped(
                    scope, key.keyIdHex(),
                    AdminAuthHandler.held(after, key).map(ScopedKeyring.ScopedKey::state)
                        .orElse(ScopeSnapshot.TRUSTED),
                    actor
                );
            }
            final Set<String> left = after.stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                .collect(Collectors.toSet());
            res = new Added(
                key, true, verifies,
                rows.stream().map(ScopedKeyring.ScopedKey::keyIdHex)
                    .filter(id -> !left.contains(id)).sorted().collect(Collectors.toList())
            );
        } else if (ScopeSnapshot.usable(key, rows)) {
            this.keyring.add(scope, data, description, actor);
            this.sync.changed(this.keyring, scope);
            res = new Added(key, true, true, List.of());
        } else {
            res = new Added(key, false, false, List.of());
        }
        return res;
    }

    /**
     * Audit details of an add.
     * @param scope Scope
     * @param key The key
     * @param description Description, or null
     * @return Details, to add to
     */
    private static Map<String, Object> added(
        final String scope, final ArmoredKey key, final String description
    ) {
        final Map<String, Object> details = new LinkedHashMap<>();
        details.put("scope", scope);
        details.put("key_id_hex", key.keyIdHex());
        details.put("fingerprint", key.fingerprint());
        if (description != null) {
            details.put("description", description);
        }
        return details;
    }

    /**
     * The row of a scope that holds a key: under its primary key id, with
     * its fingerprint.
     * @param rows Stored keys of the scope
     * @param key The key
     * @return The row, if the scope holds the key
     */
    private static Optional<ScopedKeyring.ScopedKey> held(
        final List<ScopedKeyring.ScopedKey> rows, final ArmoredKey key
    ) {
        return rows.stream()
            .filter(row -> row.keyIdHex().equals(key.keyIdHex()))
            .filter(row -> key.fingerprint().equalsIgnoreCase(row.fingerprint()))
            .findFirst();
    }

    /**
     * The stored keys of a scope, read on a worker.
     * @param scope Scope, in lower case
     * @return Keys of the scope, trusted and pending
     */
    private List<ScopedKeyring.ScopedKey> stored(final String scope) {
        return this.keyring.all().stream()
            .filter(key -> key.scope().equals(scope))
            .collect(Collectors.toList());
    }

    /**
     * Whether a stored key may sign; a key that cannot be read may not. A
     * key revocation by a designated revoker counts when it verifies with
     * the revoker's key from the scope.
     * @param key Stored key
     * @param rows Every stored key of its scope
     * @return Whether it may sign
     */
    private static boolean usable(
        final ScopedKeyring.ScopedKey key, final List<ScopedKeyring.ScopedKey> rows
    ) {
        boolean res;
        try {
            res = ScopeSnapshot.usable(key.armored(), rows);
        } catch (final IllegalArgumentException ex) {
            res = false;
        }
        return res;
    }

    /**
     * A stored key as the list answers it: everything but the key material.
     * @param key Stored key
     * @return JSON
     */
    private static JsonObject json(final ScopedKeyring.ScopedKey key) {
        return new JsonObject()
            .put("scope", key.scope())
            .put("key_id_hex", key.keyIdHex())
            .put("fingerprint", key.fingerprint())
            .put("state", key.state())
            .put("requested_for", key.requestedFor())
            .put("uploaded_by", key.uploadedBy())
            .put("uploaded_at", AdminAuthHandler.instant(key.uploadedAt()))
            .put("description", key.description());
    }

    /**
     * An instant as the keyring routes answer it.
     * @param instant Instant, or null
     * @return ISO-8601 instant, or null
     */
    private static String instant(final Instant instant) {
        final String res;
        if (instant == null) {
            res = null;
        } else {
            res = DateTimeFormatter.ISO_INSTANT.format(instant);
        }
        return res;
    }

    /**
     * The scope a keyring route names, as the keyring keeps it (lower case).
     * @param ctx Routing context, answered 400 when the scope is missing,
     *  blank, too long or not a string
     * @param raw Scope as given
     * @return Scope, or empty when the request was refused
     */
    private static Optional<String> scopeOf(final RoutingContext ctx, final Object raw) {
        Optional<String> res = Optional.empty();
        if (raw instanceof String given) {
            try {
                res = Optional.of(ScopedKeyring.scope(given));
            } catch (final IllegalArgumentException ex) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST", ex.getMessage());
            }
        } else {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "scope is required");
        }
        return res;
    }

    /**
     * The key id of a keyring route, in upper case.
     * @param ctx Routing context, answered 400 when the id is not 16 hex digits
     * @return Key id, or empty when the request was refused
     */
    private static Optional<String> keyIdOf(final RoutingContext ctx) {
        final String raw = ctx.pathParam("keyId");
        Optional<String> res = Optional.empty();
        if (raw != null && AdminAuthHandler.KEY_ID.matcher(raw).matches()) {
            res = Optional.of(ScopedKeyring.keyIdHex(raw));
        } else {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "keyId must be the 16 hex digits of a key id");
        }
        return res;
    }

    /**
     * The JSON object body of a request.
     * @param ctx Routing context, answered 400 when the body is missing or
     *  not a JSON object
     * @return Body, or null when the request was refused
     */
    private static JsonObject jsonBody(final RoutingContext ctx) {
        JsonObject body;
        try {
            body = ctx.body().asJsonObject();
        } catch (final DecodeException | ClassCastException ex) {
            body = null;
        }
        if (body == null) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "A JSON object body is required");
        }
        return body;
    }

    /**
     * Whitelist of keys the circuit-breaker endpoint accepts.
     * Anything outside this set in a PUT body is rejected with 400 —
     * prevents the endpoint from becoming a generic settings-poke hole.
     */
    private static final java.util.Set<String> CB_KEYS = java.util.Set.of(
        "circuit_breaker_failure_rate_threshold",
        "circuit_breaker_minimum_number_of_calls",
        "circuit_breaker_sliding_window_seconds",
        "circuit_breaker_initial_block_seconds",
        "circuit_breaker_max_block_seconds"
    );

    /**
     * GET /api/v1/admin/circuit-breaker-settings — returns the 5 keys
     * (with DB-persisted values; absent keys fall through to the
     * hardcoded defaults on the server side). Response always includes
     * every key so the UI form can populate without extra null checks.
     */
    private void getCircuitBreakerSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(() -> {
            final com.auto1.pantera.http.timeout.AutoBlockSettings current =
                com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.activeSupplier().get();
            final JsonObject result = new JsonObject()
                .put("circuit_breaker_failure_rate_threshold",
                    String.valueOf(current.failureRateThreshold()))
                .put("circuit_breaker_minimum_number_of_calls",
                    String.valueOf(current.minimumNumberOfCalls()))
                .put("circuit_breaker_sliding_window_seconds",
                    String.valueOf(current.slidingWindowSeconds()))
                .put("circuit_breaker_initial_block_seconds",
                    String.valueOf(current.initialBlockDuration().toSeconds()))
                .put("circuit_breaker_max_block_seconds",
                    String.valueOf(current.maxBlockDuration().toSeconds()));
            return result;
        }, HandlerExecutor.get()).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/circuit-breaker-settings — partial updates OK;
     * only keys from the {@link #CB_KEYS} whitelist are persisted.
     * Values are validated by round-tripping through the
     * {@link com.auto1.pantera.http.timeout.AutoBlockSettings} record
     * constructor — if the proposed change would produce an invariant
     * violation (rate > 1.0, negative duration, etc.) the PUT is
     * rejected and nothing is written.
     */
    private void updateCircuitBreakerSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        for (final String key : body.fieldNames()) {
            if (!CB_KEYS.contains(key)) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "Unknown circuit-breaker setting: " + key);
                return;
            }
        }
        // Validate: fetch current settings, overlay the proposed changes,
        // round-trip through AutoBlockSettings constructor (which
        // enforces invariants). If that throws, reject the PUT.
        final com.auto1.pantera.http.timeout.AutoBlockSettings current =
            com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.activeSupplier().get();
        try {
            new com.auto1.pantera.http.timeout.AutoBlockSettings(
                Double.parseDouble(body.getString(
                    "circuit_breaker_failure_rate_threshold",
                    String.valueOf(current.failureRateThreshold())
                )),
                Integer.parseInt(body.getString(
                    "circuit_breaker_minimum_number_of_calls",
                    String.valueOf(current.minimumNumberOfCalls())
                )),
                Integer.parseInt(body.getString(
                    "circuit_breaker_sliding_window_seconds",
                    String.valueOf(current.slidingWindowSeconds())
                )),
                java.time.Duration.ofSeconds(Integer.parseInt(body.getString(
                    "circuit_breaker_initial_block_seconds",
                    String.valueOf(current.initialBlockDuration().toSeconds())
                ))),
                java.time.Duration.ofSeconds(Integer.parseInt(body.getString(
                    "circuit_breaker_max_block_seconds",
                    String.valueOf(current.maxBlockDuration().toSeconds())
                )))
            );
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Invalid circuit-breaker setting: " + ex.getMessage());
            return;
        }
        CompletableFuture.supplyAsync(() -> {
            for (final String key : body.fieldNames()) {
                this.settingsDao.put(key, body.getValue(key).toString());
            }
            // Invalidate the shared loader so the next record outcome
            // across every AutoBlockRegistry picks up the new values.
            final com.auto1.pantera.circuit.CircuitBreakerSettingsLoader loader =
                com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.installed();
            if (loader != null) {
                loader.invalidate();
            }
            // WS2.3 (2.3.0): broadcast so every peer's loader re-reads the
            // DB too — pre-2.3.0 this only ever invalidated the receiving
            // node, leaving peers stale until their own restart.
            if (this.pubSub != null) {
                this.pubSub.publish(
                    com.auto1.pantera.circuit.CircuitBreakerSettingsLoader.BROADCAST_CHANNEL,
                    "changed"
                );
            }
            return null;
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin updated circuit-breaker settings (keys="
                        + String.join(",", body.fieldNames()) + ")")
                    .eventCategory("configuration")
                    .eventAction("circuit_breaker_settings_update")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * Whitelist for the OUTBOUND http-client breaker endpoint —
     * distinct from {@link #CB_KEYS} (group-member breaker).
     */
    private static final java.util.Set<String> UB_KEYS = java.util.Set.of(
        "upstream_breaker_failure_rate_threshold",
        "upstream_breaker_minimum_calls",
        "upstream_breaker_window_seconds",
        "upstream_breaker_seed_backoff_seconds",
        "upstream_breaker_max_backoff_seconds"
    );

    /**
     * GET /api/v1/admin/upstream-breaker-settings — current values for
     * the per-upstream (scheme://host:port) outbound breaker. Always
     * returns every key so the UI form populates without null checks.
     */
    private void getUpstreamBreakerSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(() -> {
            final com.auto1.pantera.http.client.circuitbreaker.CircuitBreakerConfig current =
                com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.activeSupplier().get();
            return new JsonObject()
                .put("upstream_breaker_failure_rate_threshold",
                    String.valueOf(current.failureRateThreshold()))
                .put("upstream_breaker_minimum_calls",
                    String.valueOf(current.minimumCalls()))
                .put("upstream_breaker_window_seconds",
                    String.valueOf(current.windowSeconds()))
                .put("upstream_breaker_seed_backoff_seconds",
                    String.valueOf(current.seedBackoff().toSeconds()))
                .put("upstream_breaker_max_backoff_seconds",
                    String.valueOf(current.maxBackoff().toSeconds()));
        }, HandlerExecutor.get()).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/upstream-breaker-settings — partial updates OK;
     * only {@link #UB_KEYS} accepted. Values validated by round-tripping
     * through the {@code CircuitBreakerConfig} record constructor before
     * anything is written.
     */
    private void updateUpstreamBreakerSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        for (final String key : body.fieldNames()) {
            if (!UB_KEYS.contains(key)) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "Unknown upstream-breaker setting: " + key);
                return;
            }
        }
        final com.auto1.pantera.http.client.circuitbreaker.CircuitBreakerConfig current =
            com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.activeSupplier().get();
        try {
            new com.auto1.pantera.http.client.circuitbreaker.CircuitBreakerConfig(
                java.time.Duration.ofSeconds(Integer.parseInt(body.getString(
                    "upstream_breaker_seed_backoff_seconds",
                    String.valueOf(current.seedBackoff().toSeconds())
                ))),
                java.time.Duration.ofSeconds(Integer.parseInt(body.getString(
                    "upstream_breaker_max_backoff_seconds",
                    String.valueOf(current.maxBackoff().toSeconds())
                ))),
                current.shouldTripOnException(),
                current.shouldTripOnStatus(),
                Double.parseDouble(body.getString(
                    "upstream_breaker_failure_rate_threshold",
                    String.valueOf(current.failureRateThreshold())
                )),
                Integer.parseInt(body.getString(
                    "upstream_breaker_minimum_calls",
                    String.valueOf(current.minimumCalls())
                )),
                Integer.parseInt(body.getString(
                    "upstream_breaker_window_seconds",
                    String.valueOf(current.windowSeconds())
                ))
            );
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Invalid upstream-breaker setting: " + ex.getMessage());
            return;
        }
        CompletableFuture.supplyAsync(() -> {
            for (final String key : body.fieldNames()) {
                this.settingsDao.put(key, body.getValue(key).toString());
            }
            final com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader loader =
                com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.installed();
            if (loader != null) {
                loader.invalidate();
            }
            // WS2.3 (2.3.0): broadcast so every peer's loader re-reads the
            // DB too — pre-2.3.0 this only ever invalidated the receiving
            // node, leaving peers stale until their own restart.
            if (this.pubSub != null) {
                this.pubSub.publish(
                    com.auto1.pantera.circuit.UpstreamBreakerSettingsLoader.BROADCAST_CHANNEL,
                    "changed"
                );
            }
            return null;
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin updated upstream-breaker settings (keys="
                        + String.join(",", body.fieldNames()) + ")")
                    .eventCategory("configuration")
                    .eventAction("upstream_breaker_settings_update")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * Field of the docker-settings endpoint: the tag refresh age of
     * docker-proxy repositories, stored as {@code docker_tag_refresh_seconds}.
     */
    private static final String DOCKER_TAG_REFRESH = "tag_refresh_seconds";

    /**
     * Whitelist of the docker-settings endpoint.
     */
    private static final java.util.Set<String> DOCKER_KEYS = java.util.Set.of(DOCKER_TAG_REFRESH);

    /**
     * GET /api/v1/admin/docker-settings — the tag refresh age in force
     * (DB row, else env var, else default), as an integer of seconds.
     */
    private void getDockerSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(
            () -> new JsonObject().put(
                DOCKER_TAG_REFRESH,
                com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.activeSupplier()
                    .get().toSeconds()
            ),
            HandlerExecutor.get()
        ).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/docker-settings — {@code tag_refresh_seconds} must be
     * a JSON integer in {@code 0..31536000}; any other key is refused. The
     * value is written to {@code docker_tag_refresh_seconds} and the loader
     * reloaded, so the next docker request of this node uses it.
     */
    private void updateDockerSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        for (final String key : body.fieldNames()) {
            if (!DOCKER_KEYS.contains(key)) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Unknown docker setting: " + key);
                return;
            }
        }
        final java.util.OptionalLong seconds =
            AdminAuthHandler.tagRefreshSeconds(body.getValue(DOCKER_TAG_REFRESH));
        if (seconds.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Invalid docker setting: " + DOCKER_TAG_REFRESH + " must be an integer from 0 to "
                    + com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.MAX_SECONDS);
            return;
        }
        CompletableFuture.runAsync(() -> {
            this.settingsDao.put(
                com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.KEY,
                String.valueOf(seconds.getAsLong())
            );
            final com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader loader =
                com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.installed();
            if (loader != null) {
                loader.invalidate();
            }
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin updated docker settings (" + DOCKER_TAG_REFRESH + "="
                        + seconds.getAsLong() + ")")
                    .eventCategory("configuration")
                    .eventAction("docker_settings_update")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * A tag refresh age as the docker-settings endpoint accepts it.
     * @param value JSON value of the field
     * @return Seconds when the value is a JSON integer in range, else empty
     */
    private static java.util.OptionalLong tagRefreshSeconds(final Object value) {
        java.util.OptionalLong res = java.util.OptionalLong.empty();
        if (value instanceof Integer || value instanceof Long) {
            final long seconds = ((Number) value).longValue();
            if (seconds >= 0
                && seconds <= com.auto1.pantera.adapters.docker.DockerTagRefreshSettingsLoader.MAX_SECONDS) {
                res = java.util.OptionalLong.of(seconds);
            }
        }
        return res;
    }

    /**
     * Whitelist for the client-base-URL derivation endpoint — {@link
     * com.auto1.pantera.http.headers.ClientBaseUrl}'s {@code
     * trustForwardedHeaders} / host allowlist / canonical base URL,
     * distinct from both breaker whitelists above.
     */
    private static final java.util.Set<String> CLIENT_BASE_KEYS = java.util.Set.of(
        "trust_forwarded_headers",
        "client_base_host_allowlist",
        "client_base_url",
        "client_base_scheme"
    );

    /**
     * GET /api/v1/admin/client-base-url-settings — current values for the
     * three settings governing {@link com.auto1.pantera.http.headers.ClientBaseUrl}'s
     * derivation of the client-facing base URL Pantera emits (e.g. npm
     * {@code dist.tarball}). {@code client_base_host_allowlist} is returned
     * as a comma-joined string (empty when the allowlist is empty /
     * permissive), the same convention the PUT body accepts.
     * {@code client_base_url} is returned normalized (trailing slash
     * stripped), empty when unset.
     */
    private void getClientBaseUrlSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(() -> {
            final com.auto1.pantera.http.headers.ClientBaseUrlSettings current =
                com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.activeSupplier().get();
            return new JsonObject()
                .put("trust_forwarded_headers", String.valueOf(current.trustForwardedHeaders()))
                .put("client_base_host_allowlist", String.join(",", current.hostAllowlist()))
                .put("client_base_url", current.canonicalBaseUrl())
                .put("client_base_scheme", current.clientBaseScheme());
        }, HandlerExecutor.get()).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/client-base-url-settings — partial updates OK; only
     * {@link #CLIENT_BASE_KEYS} accepted. Values validated by round-tripping
     * through the {@code ClientBaseUrlSettings} record constructor before
     * anything is written — an unparseable boolean, or a {@code
     * client_base_url} that doesn't parse as an absolute {@code http}/
     * {@code https} URL, is rejected outright with {@code 400} since the
     * record itself carries those invariants.
     */
    private void updateClientBaseUrlSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        for (final String key : body.fieldNames()) {
            if (!CLIENT_BASE_KEYS.contains(key)) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "Unknown client-base-url setting: " + key);
                return;
            }
        }
        final com.auto1.pantera.http.headers.ClientBaseUrlSettings current =
            com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.activeSupplier().get();
        final String trustRaw = body.getString(
            "trust_forwarded_headers", String.valueOf(current.trustForwardedHeaders())
        );
        if (!"true".equalsIgnoreCase(trustRaw) && !"false".equalsIgnoreCase(trustRaw)) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "trust_forwarded_headers must be \"true\" or \"false\"");
            return;
        }
        final String allowlistRaw = body.getString(
            "client_base_host_allowlist", String.join(",", current.hostAllowlist())
        );
        final java.util.List<String> allowlist = java.util.Arrays.stream(allowlistRaw.split(","))
            .map(String::trim)
            .filter(host -> !host.isEmpty())
            .toList();
        final String canonicalRaw = body.getString("client_base_url", current.canonicalBaseUrl());
        final String schemeRaw = body.getString("client_base_scheme", current.clientBaseScheme());
        try {
            new com.auto1.pantera.http.headers.ClientBaseUrlSettings(
                Boolean.parseBoolean(trustRaw), allowlist, canonicalRaw, schemeRaw
            );
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Invalid client-base-url setting: " + ex.getMessage());
            return;
        }
        CompletableFuture.supplyAsync(() -> {
            for (final String key : body.fieldNames()) {
                this.settingsDao.put(key, body.getValue(key).toString());
            }
            final com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader loader =
                com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.installed();
            if (loader != null) {
                loader.invalidate();
            }
            // WS2.3-style broadcast: every peer's loader re-reads the DB too,
            // not only the node that received the PUT.
            if (this.pubSub != null) {
                this.pubSub.publish(
                    com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.BROADCAST_CHANNEL,
                    "changed"
                );
            }
            return null;
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin updated client-base-url settings (keys="
                        + String.join(",", body.fieldNames()) + ")")
                    .eventCategory("configuration")
                    .eventAction("client_base_url_settings_update")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * Whitelist of the file-proxy metadata endpoint.
     */
    private static final java.util.Set<String> FILE_PROXY_METADATA_KEYS = java.util.Set.of(
        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_PATHS,
        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_MAX_AGE
    );

    /**
     * GET /api/v1/admin/file-proxy-metadata-settings — the globs of the
     * file-proxy paths that are refreshed in the background
     * ({@code file_proxy_metadata_paths}, a JSON array) and the age that starts
     * a refresh ({@code file_proxy_metadata_max_age}, ISO-8601), as in force.
     */
    private void getFileProxyMetadataSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(
            () -> {
                final com.auto1.pantera.http.cache.MetadataFreshness current =
                    com.auto1.pantera.settings.FileProxyMetadataSettingsLoader
                        .activeSupplier().get();
                return new JsonObject()
                    .put(
                        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_PATHS,
                        new io.vertx.core.json.JsonArray(current.globs())
                    )
                    .put(
                        com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_MAX_AGE,
                        current.maxAge().toString()
                    );
            },
            HandlerExecutor.get()
        ).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/file-proxy-metadata-settings — one or both keys:
     * {@code file_proxy_metadata_paths} a JSON array of valid globs,
     * {@code file_proxy_metadata_max_age} a positive ISO-8601 duration. The
     * values are checked through the {@code MetadataFreshness} constructor
     * before anything is written; the loader is reloaded and the change is
     * audited ({@code FILE_PROXY_METADATA_SETTINGS}).
     */
    private void updateFileProxyMetadataSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        for (final String key : body.fieldNames()) {
            if (!FILE_PROXY_METADATA_KEYS.contains(key)) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "Unknown file-proxy metadata setting: " + key);
                return;
            }
        }
        final String pathsKey =
            com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_PATHS;
        final String ageKey =
            com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.KEY_MAX_AGE;
        final com.auto1.pantera.http.cache.MetadataFreshness current =
            com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.activeSupplier().get();
        final java.util.Map<String, String> rows = new java.util.LinkedHashMap<>();
        String field = pathsKey;
        try {
            java.util.List<String> globs = current.globs();
            java.time.Duration age = current.maxAge();
            if (body.containsKey(pathsKey)) {
                final java.util.List<String> parsed = new java.util.ArrayList<>();
                if (!(body.getValue(pathsKey) instanceof io.vertx.core.json.JsonArray array)) {
                    throw new IllegalArgumentException("must be a JSON array of glob strings");
                }
                for (final Object item : array) {
                    if (!(item instanceof String)) {
                        throw new IllegalArgumentException("must be a JSON array of glob strings");
                    }
                    parsed.add((String) item);
                }
                new com.auto1.pantera.http.cache.MetadataFreshness(parsed, age);
                globs = parsed;
                rows.put(pathsKey, new io.vertx.core.json.JsonArray(parsed).encode());
            }
            if (body.containsKey(ageKey)) {
                field = ageKey;
                if (!(body.getValue(ageKey) instanceof String raw)) {
                    throw new IllegalArgumentException("must be an ISO-8601 duration string");
                }
                age = com.auto1.pantera.http.cache.MetadataFreshness.parsePeriod(raw);
                rows.put(ageKey, age.toString());
            }
            new com.auto1.pantera.http.cache.MetadataFreshness(globs, age);
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Invalid file-proxy metadata setting: " + field + " " + ex.getMessage());
            return;
        }
        final com.auto1.pantera.api.v1.admin.AdminMutation mutation =
            new com.auto1.pantera.api.v1.admin.AdminMutation(ctx);
        final java.util.Map<String, Object> details = new java.util.LinkedHashMap<>(rows);
        CompletableFuture.runAsync(() -> {
            rows.forEach(this.settingsDao::put);
            final com.auto1.pantera.settings.FileProxyMetadataSettingsLoader loader =
                com.auto1.pantera.settings.FileProxyMetadataSettingsLoader.installed();
            if (loader != null) {
                loader.invalidate();
            }
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            mutation.record(
                "file_proxy_metadata_settings_update", "FILE_PROXY_METADATA_SETTINGS",
                "file_proxy_metadata_settings",
                "Admin updated file-proxy metadata settings (keys="
                    + String.join(",", rows.keySet()) + ")",
                details, err
            );
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * GET /api/v1/admin/auth-settings — returns all auth_settings as a JSON object.
     * @param ctx Routing context
     */
    private void getSettings(final RoutingContext ctx) {
        CompletableFuture.supplyAsync(() -> {
            final Map<String, String> all = this.settingsDao.getAll();
            final JsonObject result = new JsonObject();
            for (final Map.Entry<String, String> entry : all.entrySet()) {
                result.put(entry.getKey(), entry.getValue());
            }
            return result;
        }, HandlerExecutor.get()).whenComplete((settings, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(settings.encode());
            }
        });
    }

    /**
     * PUT /api/v1/admin/auth-settings — updates settings from JSON body.
     * Validates access_token_ttl_seconds >= 60 if present.
     * @param ctx Routing context
     */
    private void updateSettings(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null || body.isEmpty()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        if (AdminAuthHandler.refusesNull(ctx, body)) {
            return;
        }
        // Validate access_token_ttl_seconds if provided
        if (body.containsKey("access_token_ttl_seconds")) {
            final Object rawTtl = body.getValue("access_token_ttl_seconds");
            final int ttl;
            try {
                ttl = Integer.parseInt(rawTtl.toString());
            } catch (final NumberFormatException ex) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "access_token_ttl_seconds must be an integer");
                return;
            }
            if (ttl < MIN_ACCESS_TOKEN_TTL) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "access_token_ttl_seconds must be >= " + MIN_ACCESS_TOKEN_TTL);
                return;
            }
        }
        CompletableFuture.supplyAsync(() -> {
            for (final String key : body.fieldNames()) {
                this.settingsDao.put(key, body.getValue(key).toString());
            }
            return null;
        }, HandlerExecutor.get()).whenComplete((ignored, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                // B4: key NAMES are admin-supplied and currently safe to
                // log (operational signal — which settings changed). Pair
                // each name with =<redacted> so any future expansion that
                // accidentally pulls the VALUE in still emits a redaction
                // placeholder, not the credential.
                final StringBuilder redactedKeys = new StringBuilder();
                for (final String name : body.fieldNames()) {
                    if (redactedKeys.length() > 0) {
                        redactedKeys.append(',');
                    }
                    redactedKeys.append(name).append("=<redacted>");
                }
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin updated auth settings (keys="
                        + redactedKeys + ")")
                    .eventCategory("iam")
                    .eventAction("auth_settings_update")
                    .eventOutcome("success")
                    .field("log.source", "application")
                    .log();
                ctx.response().setStatusCode(204).end();
            }
        });
    }

    /**
     * POST /api/v1/admin/revoke-user/:username — revokes all tokens for a user in DB
     * and adds the user to the in-memory blocklist for {@value #REVOKE_USER_TTL_SECONDS} seconds.
     * @param ctx Routing context
     */
    private void revokeUser(final RoutingContext ctx) {
        final String username = ctx.pathParam("username");
        if (username == null || username.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Username is required");
            return;
        }
        CompletableFuture.supplyAsync(
            () -> {
                final int revoked = this.tokenDao.revokeAllForUser(username);
                // On the worker: the blocklist may write through to the DB.
                if (this.blocklist != null) {
                    this.blocklist.revokeUser(username, REVOKE_USER_TTL_SECONDS);
                }
                return revoked;
            },
            HandlerExecutor.get()
        ).whenComplete((count, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("Admin revoked all tokens for user (revoked_count=" + count + ")")
                    .eventCategory("iam")
                    .eventAction("user_revoke")
                    .eventOutcome("success")
                    .field("user.name", username)
                    .field("log.source", "application")
                    .log();
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                        .put("username", username)
                        .put("revoked_count", count)
                        .encode());
            }
        });
    }

    /**
     * Refuse a settings body carrying a JSON {@code null}: it used to fail
     * the write with an NPE (500) after the keys before it were stored.
     * @param ctx Routing context (answered 400 when refused)
     * @param body Request body
     * @return True when the request was refused
     */
    private static boolean refusesNull(final RoutingContext ctx, final JsonObject body) {
        for (final String key : body.fieldNames()) {
            if (body.getValue(key) == null) {
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST", key + " must not be null");
                return true;
            }
        }
        return false;
    }

    /**
     * What an add came to.
     * @param key The key the admin gave
     * @param stored Whether the keyring stored it or joined it with a
     *  stored copy
     * @param verifies Whether the key, as the scope holds it now, may sign
     * @param dropped Ids of the old rows of the key the add dropped
     */
    private record Added(
        ArmoredKey key, boolean stored, boolean verifies, List<String> dropped
    ) {
    }
}

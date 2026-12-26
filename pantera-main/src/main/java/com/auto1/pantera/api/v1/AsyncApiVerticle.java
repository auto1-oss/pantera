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

import com.auto1.pantera.api.ManageRepoSettings;
import com.auto1.pantera.api.ManageRoles;
import com.auto1.pantera.api.ManageUsers;
import com.auto1.pantera.api.ssl.KeyStore;
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.asto.blocking.BlockingStorage;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.cooldown.cache.CooldownCache;
import com.auto1.pantera.cooldown.CooldownSupport;
import com.auto1.pantera.cooldown.metadata.CooldownMetadataService;
import com.auto1.pantera.db.dao.AuthProviderDao;
import com.auto1.pantera.db.dao.AuthSettingsDao;
import com.auto1.pantera.db.dao.RoleDao;
import com.auto1.pantera.db.dao.RepositoryDao;
import com.auto1.pantera.db.dao.StorageAliasDao;
import com.auto1.pantera.db.dao.UserDao;
import com.auto1.pantera.db.dao.UserTokenDao;
import com.auto1.pantera.index.ArtifactIndex;
import com.auto1.pantera.index.reindex.CrudReindexRepos;
import com.auto1.pantera.index.reindex.IndexReindex;
import com.auto1.pantera.index.reindex.JdbcReindexStore;
import com.auto1.pantera.scheduling.MetadataEventQueues;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.PanteraSecurity;
import com.auto1.pantera.settings.RepoData;
import com.auto1.pantera.settings.Settings;
import com.auto1.pantera.settings.cache.PanteraCaches;
import com.auto1.pantera.settings.repo.CrudRepoSettings;
import com.auto1.pantera.settings.users.CrudRoles;
import com.auto1.pantera.settings.users.CrudUsers;
import io.vertx.core.AbstractVerticle;
import io.vertx.core.Promise;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.auth.jwt.JWTAuth;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.handler.BodyHandler;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import javax.sql.DataSource;

/**
 * Unified management API verticle serving /api/v1/* endpoints.
 * Replaces the old RestApi verticle. Uses plain Vert.x Router.
 */
public final class AsyncApiVerticle extends AbstractVerticle {

    /**
     * Pantera caches.
     */
    private final PanteraCaches caches;

    /**
     * Pantera settings storage.
     */
    private final Storage configsStorage;

    /**
     * Application port.
     */
    private final int port;

    /**
     * Actual port the server is listening on (set after listen succeeds).
     */
    private volatile int actualPort = -1;

    /**
     * Scheme the server answers on (set after listen succeeds).
     */
    private volatile String scheme;

    /**
     * Pantera security.
     */
    private final PanteraSecurity security;

    /**
     * SSL KeyStore.
     */
    private final Optional<KeyStore> keystore;

    /**
     * Artifact metadata events queue.
     */
    private final Optional<MetadataEventQueues> events;

    /**
     * Cooldown service.
     */
    private final CooldownService cooldown;

    /**
     * Cooldown metadata filtering service (for cache invalidation on unblock).
     */
    private final CooldownMetadataService cooldownMetadata;

    /**
     * Pantera settings.
     */
    private final Settings settings;

    /**
     * Artifact index for search operations.
     */
    private final ArtifactIndex artifactIndex;

    /**
     * Database data source (nullable). When present, DAO-backed
     * implementations are used instead of YAML-backed ones.
     */
    private final DataSource dataSource;

    /**
     * JWT tokens provider (RS256). Used for token issuance and auth handler.
     */
    private final JwtTokens jwtTokens;

    /**
     * Serving-side access for the admin cache tools (repository topology,
     * in-process repository requests, breaker state, node identity).
     */
    private final com.auto1.pantera.api.v1.admin.AdminDiagnostics diagnostics;

    /**
     * Tree-view storage metadata cache, shared with the repository-path
     * {@code DELETE} of the serving slices so a delete through either entry
     * point evicts what the tree listing shows.
     */
    private final StorageMetaCache metaCache;

    /**
     * Primary constructor.
     * @param caches Pantera settings caches
     * @param configsStorage Pantera settings storage
     * @param port Port to run API on
     * @param security Pantera security
     * @param keystore KeyStore
     * @param jwt JWT authentication provider (Vert.x, for route protection)
     * @param events Artifact metadata events queue
     * @param cooldown Cooldown service — the SAME instance the repository
     *  slices serve traffic with, so an admin unblock updates the decision
     *  cache the serving path reads
     * @param cooldownMetadata Cooldown metadata service — likewise the serving
     *  instance, so an unblock drops the filtered-metadata envelopes clients
     *  are actually served from
     * @param settings Pantera settings
     * @param artifactIndex Artifact index for search
     * @param dataSource Database data source, nullable
     * @param jwtTokens RS256 tokens provider for token issuance
     */
    public AsyncApiVerticle(
        final PanteraCaches caches,
        final Storage configsStorage,
        final int port,
        final PanteraSecurity security,
        final Optional<KeyStore> keystore,
        final JWTAuth jwt,
        final Optional<MetadataEventQueues> events,
        final CooldownService cooldown,
        final CooldownMetadataService cooldownMetadata,
        final Settings settings,
        final ArtifactIndex artifactIndex,
        final DataSource dataSource,
        final JwtTokens jwtTokens
    ) {
        this(
            caches, configsStorage, port, security, keystore, jwt, events, cooldown,
            cooldownMetadata, settings, artifactIndex, dataSource, jwtTokens,
            new com.auto1.pantera.api.v1.admin.AdminDiagnostics(), new StorageMetaCache()
        );
    }

    /**
     * Primary constructor with the admin cache tools' serving-side access.
     * @param caches Pantera settings caches
     * @param configsStorage Pantera settings storage
     * @param port Port to run API on
     * @param security Pantera security
     * @param keystore KeyStore
     * @param jwt JWT authentication provider (Vert.x, for route protection)
     * @param events Artifact metadata events queue
     * @param cooldown Cooldown service shared with the repository slices
     * @param cooldownMetadata Cooldown metadata service shared with the slices
     * @param settings Pantera settings
     * @param artifactIndex Artifact index for search
     * @param dataSource Database data source, nullable
     * @param jwtTokens RS256 tokens provider for token issuance
     * @param diagnostics Serving-side access for the admin cache tools
     * @param metaCache Tree-view storage metadata cache shared with the
     *  serving slices
     * @checkstyle ParameterNumberCheck (20 lines)
     */
    public AsyncApiVerticle(
        final PanteraCaches caches,
        final Storage configsStorage,
        final int port,
        final PanteraSecurity security,
        final Optional<KeyStore> keystore,
        final JWTAuth jwt, // NOPMD UnusedFormalParameter - public API; JWTAuth is reserved for upcoming route-protection wiring
        final Optional<MetadataEventQueues> events,
        final CooldownService cooldown,
        final CooldownMetadataService cooldownMetadata,
        final Settings settings,
        final ArtifactIndex artifactIndex,
        final DataSource dataSource,
        final JwtTokens jwtTokens,
        final com.auto1.pantera.api.v1.admin.AdminDiagnostics diagnostics,
        final StorageMetaCache metaCache
    ) {
        this.diagnostics = diagnostics;
        this.metaCache = metaCache;
        this.caches = caches;
        this.configsStorage = configsStorage;
        this.port = port;
        this.security = security;
        this.keystore = keystore;
        this.events = events;
        this.cooldown = cooldown;
        this.cooldownMetadata = cooldownMetadata;
        this.settings = settings;
        this.artifactIndex = artifactIndex;
        this.dataSource = dataSource;
        this.jwtTokens = jwtTokens;
    }

    /**
     * Convenience constructor for deployment from VertxMain.
     *
     * <p>The cooldown services are injected, never built here: every verticle
     * instance used to call {@code CooldownSupport.create} itself, so admin
     * unblocks mutated a private decision cache and envelope cache while the
     * repository slices kept serving their own stale "blocked" state.</p>
     * @param settings Pantera settings
     * @param port Port to start verticle on
     * @param jwt JWT authentication provider
     * @param dataSource Database data source, nullable
     * @param jwtTokens RS256 tokens provider for token issuance, nullable
     * @param cooldown Serving cooldown service (shared with the slices)
     * @param cooldownMetadata Serving cooldown metadata service (shared)
     * @param diagnostics Serving-side access for the admin cache tools
     * @param metaCache Tree-view storage metadata cache shared with the
     *  serving slices
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public AsyncApiVerticle(final Settings settings, final int port,
        final JWTAuth jwt, final DataSource dataSource,
        final JwtTokens jwtTokens, final CooldownService cooldown,
        final CooldownMetadataService cooldownMetadata,
        final com.auto1.pantera.api.v1.admin.AdminDiagnostics diagnostics,
        final StorageMetaCache metaCache) {
        this(
            settings.caches(), settings.configStorage(),
            port, settings.authz(), settings.keyStore(), jwt,
            settings.artifactMetadata(),
            cooldown,
            cooldownMetadata,
            settings,
            settings.artifactIndex(),
            dataSource,
            jwtTokens,
            diagnostics,
            metaCache
        );
    }

    /**
     * Returns the actual port the server is listening on.
     * Returns -1 if the server has not started yet. A deployment of the verticle
     * completes only once the server listens, so it is set by then.
     * @return Actual port or -1
     */
    public int actualPort() {
        return this.actualPort;
    }

    /**
     * Returns the scheme the server answers on: {@code https} with an enabled
     * key store, else {@code http}. Null until the server listens.
     * @return Scheme or null
     */
    public String scheme() {
        return this.scheme;
    }

    /**
     * Starts the API server. Its bind decides the start: the promise completes
     * once the server listens and fails with the cause when the port cannot be
     * bound, so the deployment of the verticle fails with it. Vert.x runs several
     * instances of this verticle on one port, so the deployer logs the outcome
     * once ({@code VertxMain}), not each instance.
     * @param started Completed once the server listens
     */
    @Override
    public void start(final Promise<Void> started) {
        // T-S04: install the shared AuditService at boot. Admin handlers
        // pick it up via AuditServiceRegistry.instance().sharedService()
        // without taking a direct dependency on the concrete impl.
        if (this.dataSource != null
            && !com.auto1.pantera.audit.AuditServiceRegistry.instance()
                .isSharedServiceSet()) {
            com.auto1.pantera.audit.AuditServiceRegistry.instance()
                .setSharedService(
                    new com.auto1.pantera.audit.JdbcAuditService(this.dataSource)
                );
        }
        final Router router = Router.router(this.vertx);
        // Body handler for all API routes (1MB limit)
        router.route("/api/v1/*").handler(BodyHandler.create().setBodyLimit(1_048_576));
        // Trace context + client.ip MDC setup for all API requests.
        // Must run BEFORE any auth / CORS / handler logic so every log
        // emitted from the request thread carries trace.id, span.id,
        // span.parent.id, and client.ip. The cleanup runs via
        // addEndHandler so we also clear MDC on error paths.
        router.route("/api/v1/*").handler(ctx -> {
            final io.vertx.core.http.HttpServerRequest req = ctx.request();
            // Extract trace context from incoming headers
            final com.auto1.pantera.http.Headers panteraHeaders =
                com.auto1.pantera.http.Headers.from(req.headers().entries());
            final com.auto1.pantera.http.trace.SpanContext span =
                com.auto1.pantera.http.trace.SpanContext.extract(panteraHeaders);
            org.slf4j.MDC.put(
                com.auto1.pantera.http.log.EcsMdc.TRACE_ID, span.traceId()
            );
            org.slf4j.MDC.put(
                com.auto1.pantera.http.log.EcsMdc.SPAN_ID, span.spanId()
            );
            if (span.parentSpanId() != null) {
                org.slf4j.MDC.put(
                    com.auto1.pantera.http.log.EcsMdc.PARENT_SPAN_ID,
                    span.parentSpanId()
                );
            }
            // Client IP for logs/audit. SECURITY (2.2.9): forwarding
            // headers are client-supplied and were honoured unconditionally,
            // letting any caller falsify the audited source address. They
            // count only when the deployment declares a trusted proxy
            // (trust_forwarded_headers, the same setting the client-facing
            // base URL uses); otherwise the TCP peer is recorded.
            final io.vertx.core.net.SocketAddress remote = req.remoteAddress();
            final String clientIp = new com.auto1.pantera.api.ClientIpResolver(
                com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.activeSupplier()
                    .get().trustForwardedHeaders()
            ).resolve(
                remote == null ? null : remote.host(),
                req.getHeader("X-Forwarded-For"),
                req.getHeader("X-Real-IP")
            );
            if (clientIp != null && !clientIp.isBlank()) {
                org.slf4j.MDC.put(
                    com.auto1.pantera.http.log.EcsMdc.CLIENT_IP, clientIp
                );
            }
            // The same values ride on the routing context: MDC does not
            // survive the async auth hop, audit records must still carry them.
            new ApiAuditContext(ctx).bind(span.traceId(), clientIp);
            // Echo the server-generated traceparent in the response so
            // the UI / APM agent can correlate UI transactions with the
            // backend span.
            ctx.response().putHeader(
                "traceparent",
                String.format("00-%s-%s-01", span.traceId(), span.spanId())
            );
            // Clean up MDC when the response completes (success or error).
            ctx.addEndHandler(ignored -> {
                org.slf4j.MDC.remove(com.auto1.pantera.http.log.EcsMdc.TRACE_ID);
                org.slf4j.MDC.remove(com.auto1.pantera.http.log.EcsMdc.SPAN_ID);
                org.slf4j.MDC.remove(com.auto1.pantera.http.log.EcsMdc.PARENT_SPAN_ID);
                org.slf4j.MDC.remove(com.auto1.pantera.http.log.EcsMdc.CLIENT_IP);
                org.slf4j.MDC.remove(com.auto1.pantera.http.log.EcsMdc.USER_NAME);
            });
            ctx.next();
        });
        // CORS headers
        router.route("/api/v1/*").handler(ctx -> {
            ctx.response()
                .putHeader("Access-Control-Allow-Origin", "*")
                .putHeader(
                    "Access-Control-Allow-Methods",
                    "GET,POST,PUT,PATCH,DELETE,HEAD,OPTIONS"
                )
                .putHeader(
                    "Access-Control-Allow-Headers",
                    // traceparent / b3 / X-B3-* are trace propagation
                    // headers sent by the UI axios interceptor. Without
                    // listing them here the browser CORS preflight
                    // rejects EVERY UI→backend request.
                    "Authorization,Content-Type,Accept,"
                        + "traceparent,tracestate,b3,"
                        + "X-B3-TraceId,X-B3-SpanId,X-B3-ParentSpanId,X-B3-Sampled"
                )
                .putHeader(
                    "Access-Control-Expose-Headers",
                    // Let the browser read the traceparent response
                    // header so APM and debugging tools can see the
                    // server-generated span id, and Retry-After, so the
                    // UI can say how long a delayed login has to wait.
                    "traceparent,Retry-After"
                )
                .putHeader("Access-Control-Max-Age", "3600");
            if ("OPTIONS".equals(ctx.request().method().name())) {
                ctx.response().setStatusCode(204).end();
            } else {
                ctx.next();
            }
        });
        // Health endpoint (public, no auth)
        router.get("/api/v1/health").handler(ctx ->
            ctx.response()
                .setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("status", "ok").encode())
        );
        // Resolve DAO implementations
        final BlockingStorage asto = new BlockingStorage(this.configsStorage);
        final CrudRepoSettings crs;
        final ManageRepoSettings manageRepo;
        if (this.dataSource != null) {
            crs = new RepositoryDao(this.dataSource);
            manageRepo = null;
        } else {
            manageRepo = new ManageRepoSettings(asto);
            crs = manageRepo;
        }
        final CrudUsers users;
        final CrudRoles roles;
        if (this.dataSource != null) {
            // Database is the single source of truth
            users = new UserDao(this.dataSource);
            roles = new RoleDao(this.dataSource);
        } else if (this.security.policyStorage().isPresent()) {
            final Storage policyStorage = this.security.policyStorage().get();
            users = new ManageUsers(new BlockingStorage(policyStorage));
            roles = new ManageRoles(new BlockingStorage(policyStorage));
        } else {
            users = null;
            roles = null;
        }
        // Auth handler routes (token generation + providers are public)
        final AuthHandler authHandler = new AuthHandler(
            this.jwtTokens,
            this.security.authentication(),
            users,
            this.security.policy(),
            this.dataSource != null ? new AuthProviderDao(this.dataSource) : null,
            this.dataSource != null ? new UserTokenDao(this.dataSource) : null,
            this.dataSource != null ? new AuthSettingsDao(this.dataSource) : null,
            this.settings.failedLogins().orElse(null)
        );
        authHandler.register(router);
        // JWT auth for all /api/v1/* routes EXCEPT download-direct (uses HMAC token auth).
        // Uses UnifiedJwtAuthHandler (RS256 via Auth0 java-jwt) instead of Vert.x JWTAuthHandler.
        // After validation, bridges the result into ctx.setUser() so all downstream handlers
        // that read ctx.user().principal() continue to work unchanged.
        final com.auto1.pantera.auth.UnifiedJwtAuthHandler unifiedAuth =
            this.jwtTokens != null
                ? (com.auto1.pantera.auth.UnifiedJwtAuthHandler) this.jwtTokens.auth()
                : null;
        // First-login password change (2.2.21): while the signed-in user must
        // change the password, the filter refuses the API but for the change.
        final java.util.Optional<com.auto1.pantera.auth.CachedMustChangePassword> cached =
            this.settings.mustChangePassword();
        final PasswordChangeGate passwordChange = new PasswordChangeGate(
            cached.isPresent() ? cached.get() : com.auto1.pantera.auth.MustChangePassword.NONE
        );
        router.route("/api/v1/*").handler(ctx -> {
            final String path = ctx.request().path();
            // Skip JWT auth ONLY for the exact public routes (registered before
            // this filter). SECURITY (2.2.9): this used to be a substring match,
            // which exempted any protected route whose path merely embedded
            // "/artifact/download-direct" — see PublicApiRoutes.
            if (PublicApiRoutes.exempt(ctx.request().method(), path)) {
                ctx.next();
                return;
            }
            if (unifiedAuth == null) {
                // RS256 key pair is required for the API listener since 2.1.0.
                // Fail fast here — the pre-2.1.0 HS256 JWTAuth fallback was
                // removed in 2.1.2 because it silently masked misconfigurations
                // (server would come up but tokens would never verify).
                throw new IllegalStateException(
                    "RS256 key pair is required for the API listener."
                    + " Set meta.jwt.private-key-path and meta.jwt.public-key-path."
                );
            }
            final String authHeader = ctx.request().getHeader("Authorization");
            if (authHeader == null || !authHeader.startsWith("Bearer ")) {
                ApiResponse.sendError(ctx, 401, "UNAUTHORIZED", "Bearer token required");
                return;
            }
            final String rawToken = authHeader.substring(7);
            // A lock after failed logins holds at the client address the
            // sign-ins are counted at, or everywhere: the token is checked,
            // told apart and counted there.
            final String address = AuthHandler.clientIp(ctx);
            final io.vertx.core.http.HttpMethod method = ctx.request().method();
            final String route = ctx.normalizedPath();
            unifiedAuth.validatedAsync(rawToken, address).toCompletableFuture()
                .thenCompose(
                    validOpt -> validOpt
                        .filter(
                            valid -> com.auto1.pantera.auth.ApiTokenTypeGate.allows(
                                path, valid.type()
                            )
                        )
                        .map(
                            valid -> passwordChange.lookupAsync(method, route, valid.user().name())
                        )
                        .orElseGet(
                            () -> java.util.concurrent.CompletableFuture.completedFuture(
                                PasswordChangeGate.Lookup.NONE
                            )
                        )
                        .thenApply(found -> java.util.Map.entry(validOpt, found))
                )
                .thenAccept(checked -> {
                    final java.util.Optional<
                        com.auto1.pantera.auth.UnifiedJwtAuthHandler.ValidatedToken> validOpt =
                        checked.getKey();
                    if (validOpt.isPresent()) {
                        final com.auto1.pantera.auth.UnifiedJwtAuthHandler.ValidatedToken valid =
                            validOpt.get();
                        // SECURITY (2.2.9, SecOps jwt-token-confusion): enforce
                        // token-purpose scope per route. A REFRESH token only
                        // reaches /auth/refresh; ordinary routes take ACCESS/API.
                        if (!com.auto1.pantera.auth.ApiTokenTypeGate.allows(path, valid.type())) {
                            ApiResponse.sendError(
                                ctx, 401, "UNAUTHORIZED", "Token type not valid for this route"
                            );
                            return;
                        }
                        final com.auto1.pantera.http.auth.AuthUser authUser = valid.user();
                        // Every token of a user who must change the password
                        // reaches /auth/me, /auth/refresh and the own
                        // password change only. The flag was read in the stage
                        // of the token check, off the event loop.
                        if (passwordChange.refuses(
                            method, route, authUser.name(),
                            new ApiAuditContext(ctx).value(), checked.getValue()
                        )) {
                            ApiResponse.sendError(
                                ctx, 403, "PASSWORD_CHANGE_REQUIRED",
                                "Change your password before using the API"
                            );
                            return;
                        }
                        // Bridge into Vert.x User so ctx.user().principal() works
                        // for all downstream handlers (me, generate, list, settings, etc.)
                        // The verified type and JTI ride along so /auth/refresh can
                        // rotate exactly the presented refresh token.
                        final io.vertx.core.json.JsonObject principal = new io.vertx.core.json.JsonObject()
                            .put(com.auto1.pantera.api.AuthTokenRest.SUB, authUser.name())
                            .put(com.auto1.pantera.api.AuthTokenRest.CONTEXT, authUser.authContext())
                            .put(com.auto1.pantera.api.AuthTokenRest.TYPE, valid.type().value())
                            .put(com.auto1.pantera.api.AuthTokenRest.JTI, valid.jti());
                        ctx.setUser(io.vertx.ext.auth.User.fromToken(rawToken));
                        ctx.user().principal().mergeIn(principal);
                        ctx.next();
                    } else if (unifiedAuth.ownerLocked(rawToken, address)) {
                        // The session or key is fine; its user is locked
                        // after failed logins. The UI shows this message.
                        ApiResponse.sendError(
                            ctx, 403, "ACCOUNT_LOCKED",
                            "Account locked. Ask an administrator to unlock it."
                        );
                    } else {
                        // An API key that was rejected goes to the sign-in
                        // failures report, and counts as a failed login of
                        // its owner when the policy says so; a session that
                        // ran out does neither. The one that locks its owner
                        // is answered as the lock.
                        final boolean locked = unifiedAuth.rejected(
                            rawToken,
                            new com.auto1.pantera.http.auth.LoginSource(
                                address, ctx.request().getHeader("User-Agent"), "api"
                            )
                        ).filter(
                            refusal -> refusal.status() == com.auto1.pantera.http.RsStatus.FORBIDDEN
                        ).isPresent();
                        if (locked) {
                            ApiResponse.sendError(
                                ctx, 403, "ACCOUNT_LOCKED",
                                "Account locked. Ask an administrator to unlock it."
                            );
                        } else {
                            ApiResponse.sendError(
                                ctx, 401, "UNAUTHORIZED", "Invalid or expired token"
                            );
                        }
                    }
                })
                .exceptionally(err -> {
                    ApiResponse.sendError(ctx, 401, "UNAUTHORIZED", "Authentication failed");
                    return null;
                });
        });
        // Register protected auth routes (requires JWT)
        authHandler.registerProtected(router);
        // Register all handler groups
        // Repository lifecycle events reach the local consumer AND every
        // peer node (HA): a security-tightening change must not keep
        // applying on one node only until restart (2.2.9).
        final com.auto1.pantera.api.RepositoryEventBroadcaster repoEvents =
            com.auto1.pantera.api.RepositoryEventBroadcaster.attach(
                this.vertx.eventBus(), this.settings.cacheInvalidationPubSub()
            );
        // With a database, rename and delete are metadata transactions and
        // the data purge is a durable background job (repo_jobs); without
        // one the handler keeps its in-request data removal.
        final com.auto1.pantera.repojob.RepoOps repoOps;
        if (this.dataSource == null) {
            repoOps = null;
        } else {
            repoOps = new com.auto1.pantera.repojob.RepoOps(
                this.dataSource,
                com.auto1.pantera.repojob.RepoJobRunner.shared().orElse(null),
                com.auto1.pantera.repojob.RepoOps.retentionOf(
                    System.getenv("PANTERA_REPO_DELETE_RETENTION_HOURS")
                ),
                role -> this.caches.policyCache().invalidate(role),
                new com.auto1.pantera.repojob.RepoStorages(this.caches.storagesCache())
            );
            new RepoJobsHandler(repoOps, this.security.policy(), repoEvents).register(router);
        }
        new RepositoryHandler(
            this.caches.filtersCache(), crs,
            this.repoData(),
            this.security.policy(), this.events,
            this.cooldown,
            repoEvents, this.artifactIndex, repoOps
        ).register(router);
        new BulkAccessPolicyHandler(
            crs, this.security.policy(),
            this.caches.filtersCache(), repoEvents
        ).register(router);
        if (users != null) {
            // Wire the revocation blocklist + token DAO so that
            // disabling a user via the admin UI also immediately
            // blocks any existing access/refresh/API tokens — not
            // just the session cache, which only covers the current
            // login's L1 entry.
            final com.auto1.pantera.auth.RevocationBlocklist blocklist =
                this.jwtTokens != null ? this.jwtTokens.blocklist() : null;
            final com.auto1.pantera.db.dao.UserTokenDao utDao =
                this.dataSource != null
                    ? new com.auto1.pantera.db.dao.UserTokenDao(this.dataSource) : null;
            new UserHandler(
                users, this.caches, this.security, blocklist, utDao,
                this.settings.cachedLocalEnabledFilter().orElse(null),
                this.settings.mustChangePassword().orElse(null)
            ).register(router);
        }
        // Account lock: who is locked, and the unlock of one user or all.
        // A locked name need not be a Pantera user, so these routes do not
        // depend on a users store.
        this.settings.failedLogins().ifPresent(
            logins -> new LockedUsersHandler(
                logins, this.accounts(users), this.security.policy()
            ).register(router)
        );
        // Sign-in failures report: rejected API keys, failed password
        // logins, unconfirmed second factors.
        this.settings.failedLogins().ifPresent(
            logins -> logins.report().ifPresent(
                report -> new SignInFailuresHandler(
                    report, logins, this::keyNames, this.accounts(users),
                    this.security.policy()
                ).register(router)
            )
        );
        if (roles != null) {
            new RoleHandler(
                roles, this.caches.policyCache(), this.security.policy()
            ).register(router);
        }
        new StorageAliasHandler(
            this.caches.storagesCache(), asto, this.security.policy(),
            this.dataSource != null ? new StorageAliasDao(this.dataSource) : null
        ).register(router);
        new SettingsHandler(
            this.port, this.settings, manageRepo, this.dataSource,
            this.security.policy(),
            // Pass the auth chain so provider toggle/delete/edit can
            // flush the credential cache and take effect immediately.
            this.security.authentication()
                instanceof com.auto1.pantera.asto.misc.Cleanable
                ? (com.auto1.pantera.asto.misc.Cleanable<String>)
                    this.security.authentication()
                : null
        ).register(router);
        new DashboardHandler(crs, this.dataSource, this.security.policy()).register(router);
        new ArtifactHandler(
            crs, this.repoData(),
            this.security.policy(), this.dataSource, this.artifactIndex, this.metaCache
        ).register(router);
        new CooldownHandler(
            this.cooldown, this.cooldownMetadata,
            CooldownSupport.extractCache(this.cooldown),
            crs, this.settings.cooldown(), this.dataSource,
            this.security.policy()
        ).register(router);
        if (this.dataSource != null) {
            new CooldownExemptionsHandler(
                new com.auto1.pantera.cooldown.CooldownExemptionStore(
                    this.dataSource, this.settings.cooldown()
                ),
                new com.auto1.pantera.cooldown.CooldownRepository(this.dataSource),
                this.cooldownMetadata, CooldownSupport.extractCache(this.cooldown),
                crs, this.security.policy(), this.settings.cacheInvalidationPubSub()
            ).register(router);
        }
        new SearchHandler(
            this.artifactIndex, this.security.policy(), crs::listAll, this.reindexer(crs)
        ).register(router);
        this.pypiHandler(crs).register(router);
        if (this.dataSource != null) {
            new AdminAuthHandler(
                new AuthSettingsDao(this.dataSource),
                new UserTokenDao(this.dataSource),
                this.jwtTokens != null ? this.jwtTokens.blocklist() : null,
                this.security.policy(),
                com.auto1.pantera.security.pgp.ScopedKeyrings.active(),
                this.settings.cacheInvalidationPubSub()
            ).register(router);
            new SecurityPolicySettingsHandler(
                new AuthSettingsDao(this.dataSource), this.security.policy(),
                com.auto1.pantera.settings.policy.SecurityPolicySettingsSync.attach(
                    this.settings.cacheInvalidationPubSub()
                )
            ).register(router);
        }
        this.cacheTools(router);
        // Start server
        final HttpServer server;
        final String schema;
        // The API listener uses its own PROXYv2 toggle so that operators can
        // run the main port behind an NLB (PROXYv2 on) and the API port behind
        // an ALB (PROXYv2 off, ALB does not emit it). Defaults to the global
        // proxyProtocol() value for backward compatibility.
        final boolean useProxyProtocol = this.settings.apiProxyProtocol();
        if (this.keystore.isPresent() && this.keystore.get().enabled()) {
            final HttpServerOptions sslOptions = this.keystore.get()
                .secureOptions(this.vertx, this.configsStorage);
            sslOptions
                .setTcpNoDelay(true)
                .setTcpKeepAlive(true)
                .setIdleTimeout(60)
                .setUseAlpn(true)
                .setUseProxyProtocol(useProxyProtocol);
            server = this.vertx.createHttpServer(sslOptions);
            schema = "https";
        } else {
            final HttpServerOptions opts = new HttpServerOptions()
                    .setTcpNoDelay(true)
                    .setTcpKeepAlive(true)
                    .setIdleTimeout(60)
                    .setUseAlpn(true)
                    .setHttp2ClearTextEnabled(true)
                    .setUseProxyProtocol(useProxyProtocol);
            server = this.vertx.createHttpServer(opts);
            schema = "http";
        }
        server.requestHandler(router)
            .listen(this.port)
            .onComplete(res -> {
                if (res.succeeded()) {
                    this.actualPort = res.result().actualPort();
                    this.scheme = schema;
                    started.complete();
                } else {
                    started.fail(res.cause());
                }
            });
    }

    /**
     * Admin cache tools: negative cache, cooldown package inspector and
     * refresh, troubleshooter. All admin-only.
     * @param router Router
     */
    private void cacheTools(final Router router) {
        final com.auto1.pantera.http.cache.NegativeCache negative =
            com.auto1.pantera.http.cache.NegativeCacheRegistry.instance().sharedCache();
        final com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry envelopes =
            com.auto1.pantera.cooldown.metadata.FilteredMetadataCacheRegistry.instance();
        final com.auto1.pantera.api.v1.admin.CooldownLookup lookup;
        final com.auto1.pantera.api.v1.admin.SuggestLookup names;
        if (this.dataSource == null) {
            lookup = com.auto1.pantera.api.v1.admin.CooldownLookup.NONE;
            names = com.auto1.pantera.api.v1.admin.SuggestLookup.NONE;
        } else {
            lookup = new com.auto1.pantera.cooldown.CooldownRepository(this.dataSource)
                ::findForPackage;
            names = new com.auto1.pantera.api.v1.admin.JdbcSuggestLookup(this.dataSource);
        }
        final com.auto1.pantera.api.v1.admin.PackageInspector inspector =
            new com.auto1.pantera.api.v1.admin.PackageInspector(
                this.diagnostics, negative, envelopes::sharedCache, lookup
            );
        new com.auto1.pantera.api.v1.admin.NegativeCacheAdminResource(
            this.security.policy(), this.diagnostics
        ).register(router);
        new com.auto1.pantera.api.v1.admin.CooldownInspectResource(
            this.security.policy(), inspector,
            new com.auto1.pantera.api.v1.admin.PackageRefresher(
                inspector, negative, envelopes::sharedCache,
                com.auto1.pantera.cooldown.metadata.ProxyMetadataRevalidators.instance()
            ),
            new com.auto1.pantera.api.v1.admin.PackageSuggester(names)
        ).register(router);
        new com.auto1.pantera.api.v1.admin.TroubleshootResource(
            this.security.policy(),
            new com.auto1.pantera.api.v1.admin.Troubleshooter(this.diagnostics, negative, inspector)
        ).register(router);
    }

    /**
     * PyPI yank/unyank handler. With a database, repositories live in the DB
     * and may name their storage by alias, so the repo storage is resolved
     * alias-aware like the serving path ({@link DbRepoStorage}); otherwise
     * the YAML config (which resolves aliases itself) is used.
     * @param crs Repository settings
     * @return Handler
     */
    private PypiHandler pypiHandler(final CrudRepoSettings crs) {
        final PypiHandler handler;
        if (this.dataSource == null) {
            handler = new PypiHandler(
                crs, new RepoData(this.configsStorage, this.caches.storagesCache()),
                this.security.policy()
            );
        } else {
            handler = new PypiHandler(this.security.policy(), this.dbRepoStorage(crs));
        }
        return handler;
    }

    /**
     * The process-wide search index rebuild job, or null without a database.
     * Repositories live in the DB, so their storage is resolved alias-aware
     * like the serving path ({@link DbRepoStorage}).
     * @param crs Repository settings
     * @return Job, null when there is no database
     */
    private IndexReindex reindexer(final CrudRepoSettings crs) {
        final IndexReindex job;
        if (this.dataSource == null) {
            job = null;
        } else {
            final DataSource source = this.dataSource;
            final DbRepoStorage storages = this.dbRepoStorage(crs);
            job = SharedReindex.obtain(
                source,
                () -> new IndexReindex(
                    new JdbcReindexStore(source), new CrudReindexRepos(crs, storages)
                )
            );
        }
        return job;
    }

    /**
     * Repository storage resolved alias-aware from the DB: global aliases,
     * then the repository's own, as {@code DbRepositories} merges them.
     * @param crs Repository settings
     * @return Storage resolver
     */
    private DbRepoStorage dbRepoStorage(final CrudRepoSettings crs) {
        final StorageAliasDao aliases = new StorageAliasDao(this.dataSource);
        return new DbRepoStorage(
            crs,
            repo -> {
                final List<javax.json.JsonObject> merged =
                    new ArrayList<>(aliases.listGlobal());
                merged.addAll(aliases.listForRepo(repo));
                return merged;
            },
            this.caches.storagesCache()
        );
    }

    /**
     * Repository data management resolving storage aliases like the
     * serving path: database aliases (global, then the repository's own,
     * as {@code DbRepositories} merges them) with the YAML alias files as
     * the fallback.
     * @return Repository data
     */
    private RepoData repoData() {
        if (this.dataSource == null) {
            return new RepoData(this.configsStorage, this.caches.storagesCache());
        }
        final StorageAliasDao aliases = new StorageAliasDao(this.dataSource);
        return new RepoData(
            this.configsStorage, this.caches.storagesCache(),
            repo -> {
                final java.util.List<javax.json.JsonObject> merged =
                    new java.util.ArrayList<>(aliases.listGlobal());
                merged.addAll(aliases.listForRepo(repo));
                return merged;
            }
        );
    }

    /**
     * Which names are Pantera users, for the sign-in failures page: asked
     * of the database, else of the list of users kept in files.
     * @param users Users, null when the installation keeps none
     * @return Lookup
     */
    private com.auto1.pantera.settings.users.UserAccounts accounts(final CrudUsers users) {
        final com.auto1.pantera.settings.users.UserAccounts res;
        if (this.dataSource != null) {
            final UserDao dao = new UserDao(this.dataSource);
            res = names -> java.util.Optional.of(dao.accounts(names));
        } else if (users != null) {
            res = new com.auto1.pantera.settings.users.ListedUserAccounts(users);
        } else {
            res = com.auto1.pantera.settings.users.UserAccounts.UNKNOWN;
        }
        return res;
    }

    /**
     * Names and dates of API keys, for the sign-in failures report.
     * Blocking.
     * @param ids Key ids
     * @return Name and dates by key id; empty without a database
     */
    private java.util.Map<String, SignInFailuresHandler.KeyName> keyNames(
        final java.util.Collection<String> ids
    ) {
        final java.util.Map<String, SignInFailuresHandler.KeyName> names =
            new java.util.HashMap<>();
        if (this.dataSource != null) {
            new UserTokenDao(this.dataSource).byIds(ids).forEach(
                (id, info) -> names.put(
                    id,
                    new SignInFailuresHandler.KeyName(
                        info.label(), info.createdAt(), info.expiresAt()
                    )
                )
            );
        }
        return names;
    }
}

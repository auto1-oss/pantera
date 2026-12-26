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
import com.auto1.pantera.api.perms.ApiAliasPermission;
import com.auto1.pantera.api.perms.ApiCooldownHistoryPermission;
import com.auto1.pantera.api.perms.ApiCooldownPermission;
import com.auto1.pantera.api.perms.ApiRepositoryPermission;
import com.auto1.pantera.api.perms.ApiRolePermission;
import com.auto1.pantera.api.perms.ApiSearchPermission;
import com.auto1.pantera.api.perms.ApiUserPermission;
import com.auto1.pantera.auth.JwtTokens;
import com.auto1.pantera.auth.OktaAuthContext;
import com.auto1.pantera.db.dao.AuthProviderDao;
import com.auto1.pantera.db.dao.AuthSettingsDao;
import com.auto1.pantera.db.dao.UserTokenDao;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.Authentication;
import com.auto1.pantera.http.auth.Tokens;
import com.auto1.pantera.http.context.HandlerExecutor;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.security.policy.Policy;
import com.auto1.pantera.settings.users.CrudUsers;
import io.vertx.core.json.JsonArray;
import io.vertx.core.json.JsonObject;
import io.vertx.ext.web.Router;
import io.vertx.ext.web.RoutingContext;
import java.io.StringReader;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import com.auto1.pantera.security.perms.AdapterBasicPermission;
import java.security.PermissionCollection;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;
import javax.json.JsonString;
import java.util.stream.Collectors;

/**
 * Auth handler for /api/v1/auth/* endpoints.
 */
public final class AuthHandler {

    /**
     * Status of a failed sign-in.
     */
    private static final int UNAUTHORIZED = 401;

    /**
     * Status of a sign-in refused because the account is locked.
     */
    private static final int FORBIDDEN = 403;

    /**
     * Reason of a login that is refused during a login delay.
     */
    private static final String DELAYED = "login_delayed";

    /**
     * Reason of a sign-in refused during the pause after second factors
     * that were not confirmed.
     */
    private static final String PAUSED = "sign_in_paused";

    /**
     * Reason of a token request without a usable user name or password.
     */
    private static final String MISSING_FIELD = "sign_in_field_missing";

    /**
     * Status of a sign-in that could not be checked.
     */
    private static final int UNAVAILABLE = 503;


    /**
     * Default token expiry: 30 days in seconds.
     */
    private static final int DEFAULT_EXPIRY_DAYS = 30;

    /**
     * Auth settings key for maximum API token expiry in days.
     */
    private static final String SETTING_MAX_TOKEN_DAYS = "max_api_token_days";

    /**
     * Sentinel key on the worker-pool result of {@link #buildApiToken} marking
     * that a permanent token was requested while admin policy forbids it, so
     * {@link #generateTokenEndpoint}'s completion handler can answer {@code
     * 400} on the event loop rather than blocking to decide it.
     */
    private static final String REJECTED_PERMANENT = "__rejected_permanent";

    private final Tokens tokens;
    private final Authentication auth;
    private final CrudUsers users;
    private final Policy<?> policy;
    private final AuthProviderDao providerDao;
    private final UserTokenDao tokenDao;
    private final AuthSettingsDao settingsDao;

    /**
     * Failed logins: the delay, the lock and the pause after unconfirmed
     * second factors, null without them. They decide inside the sign-in
     * chain; this handler only asks whether a user may get a session.
     */
    private final com.auto1.pantera.auth.failedlogins.FailedLogins failedLogins;

    /**
     * Per-login OIDC nonces keyed by OAuth state (SecOps sso-oidc): the
     * id_token must carry the nonce this node issued for the browser's
     * authorization request.
     */
    private final com.auto1.pantera.auth.oidc.SsoLoginStateStore logins =
        com.auto1.pantera.auth.oidc.SsoLoginStateStore.forRuntime(java.time.Duration.ofMinutes(10));

    /**
     * Cached JWKS clients per provider JWKS endpoint, so the provider key
     * set is fetched once per TTL rather than once per login.
     */
    private final java.util.concurrent.ConcurrentHashMap<String,
        com.auto1.pantera.auth.oidc.HttpJwkSource> jwkSources =
        new java.util.concurrent.ConcurrentHashMap<>();

    public AuthHandler(final Tokens tokens, final Authentication auth,
        final CrudUsers users, final Policy<?> policy,
        final AuthProviderDao providerDao, final UserTokenDao tokenDao,
        final AuthSettingsDao settingsDao) {
        this(tokens, auth, users, policy, providerDao, tokenDao, settingsDao, null);
    }

    /**
     * Primary ctor.
     *
     * @param tokens Token issuer
     * @param auth Sign-in chain
     * @param users Users store (nullable)
     * @param policy Security policy
     * @param providerDao Auth providers (nullable)
     * @param tokenDao User tokens (nullable)
     * @param settingsDao Auth settings (nullable)
     * @param failedLogins Failed logins behind the delay, the lock and the
     *  pause; null for an installation without them
     * @checkstyle ParameterNumberCheck (5 lines)
     */
    public AuthHandler(final Tokens tokens, final Authentication auth,
        final CrudUsers users, final Policy<?> policy,
        final AuthProviderDao providerDao, final UserTokenDao tokenDao,
        final AuthSettingsDao settingsDao,
        final com.auto1.pantera.auth.failedlogins.FailedLogins failedLogins) {
        this.failedLogins = failedLogins;
        this.tokens = tokens;
        this.auth = auth;
        this.users = users;
        this.policy = policy;
        this.providerDao = providerDao;
        this.tokenDao = tokenDao;
        this.settingsDao = settingsDao;
    }

    public AuthHandler(final Tokens tokens, final Authentication auth,
        final CrudUsers users, final Policy<?> policy,
        final AuthProviderDao providerDao, final UserTokenDao tokenDao) {
        this(tokens, auth, users, policy, providerDao, tokenDao, null);
    }

    public AuthHandler(final Tokens tokens, final Authentication auth,
        final CrudUsers users, final Policy<?> policy,
        final AuthProviderDao providerDao) {
        this(tokens, auth, users, policy, providerDao, null, null);
    }

    /**
     * Register public auth routes (before JWT filter).
     * @param router Router
     */
    public void register(final Router router) {
        router.post("/api/v1/auth/token").handler(this::tokenEndpoint);
        router.get("/api/v1/auth/providers").handler(this::providersEndpoint);
        router.get("/api/v1/auth/providers/:name/redirect").handler(this::redirectEndpoint);
        router.post("/api/v1/auth/callback").handler(this::callbackEndpoint);
    }

    /**
     * Register protected auth routes (after JWT filter).
     * @param router Router
     */
    public void registerProtected(final Router router) {
        router.get("/api/v1/auth/me").handler(this::meEndpoint);
        router.post("/api/v1/auth/token/generate").handler(this::generateTokenEndpoint);
        router.get("/api/v1/auth/tokens").handler(this::listTokensEndpoint);
        router.delete("/api/v1/auth/tokens/:tokenId").handler(this::revokeTokenEndpoint);
        router.post("/api/v1/auth/refresh").handler(this::refreshEndpoint);
    }

    /**
     * POST /api/v1/auth/token — login endpoint, returns a session JWT.
     * Does NOT store in user_tokens — session tokens are ephemeral.
     * Explicit API tokens are created via /auth/token/generate.
     * @param ctx Routing context
     */
    private void tokenEndpoint(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        final Object rawname = body.getValue("name");
        final Object rawpass = body.getValue("pass");
        final boolean noname = !(rawname instanceof String) || ((String) rawname).isEmpty();
        final boolean nopass = !(rawpass instanceof String) || ((String) rawpass).isEmpty();
        if (noname || nopass) {
            // A request without both fields is malformed (a client that
            // sends "password", say): it is not a failed login, is not
            // counted and never reaches the chain.
            final String message;
            if (noname && nopass) {
                message = "Fields 'name' and 'pass' are required";
            } else if (noname) {
                message = "Field 'name' is required and must be a non-empty string";
            } else {
                message = "Field 'pass' is required and must be a non-empty string";
            }
            EcsLogger.info("com.auto1.pantera.api.v1")
                .message("Sign-in request refused: " + message)
                .eventCategory("authentication")
                .eventAction("api_request")
                .eventOutcome("failure")
                .field("event.reason", AuthHandler.MISSING_FIELD)
                .field("http.request.method", "POST")
                .field("url.path", ctx.request().path())
                .field("http.response.status_code", 400)
                .field("log.source", "application")
                .log();
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", message);
            return;
        }
        final String name = (String) rawname;
        final String pass = (String) rawpass;
        final String mfa = body.getString("mfa_code");
        // Failed sign-ins are decided inside the chain, by the failed-logins
        // policy, for this endpoint and for repository clients alike: a
        // wrong password delays and locks, an unconfirmed second factor
        // pauses, and a delayed, paused or locked user is refused before
        // any provider is asked. The address comes from the TCP peer unless
        // a trusted proxy is declared (trust_forwarded_headers).
        final com.auto1.pantera.http.auth.LoginSource source =
            new com.auto1.pantera.http.auth.LoginSource(
                clientIp(ctx), ctx.request().getHeader("User-Agent"), AuthHandler.signInPath(ctx)
            );
        CompletableFuture.supplyAsync(
            (java.util.function.Supplier<com.auto1.pantera.http.auth.PasswordCheck.Outcome>) () -> {
                // A person is signing in: the Okta provider may start a
                // push or verify the typed code. A repository request
                // never marks its thread, and is refused instead.
                OktaAuthContext.setInteractive(true);
                OktaAuthContext.setMfaCode(mfa);
                try {
                    // PasswordCheck puts user.name on the thread for the
                    // records of the chain (AuthFromDb, Keycloak, ...) and
                    // hands back why the chain refused, when it said so.
                    return new com.auto1.pantera.http.auth.PasswordCheck(this.auth, source)
                        .now(name, pass);
                } finally {
                    OktaAuthContext.clear();
                }
            },
            HandlerExecutor.get()
        ).whenComplete((outcome, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR",
                    "Sign-in is temporarily unavailable. Please try again.", err);
            } else if (outcome.user().isPresent()) {
                final Tokens.TokenPair pair = this.tokens.generatePair(outcome.user().get());
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                        .put("token", pair.accessToken())
                        .put("refresh_token", pair.refreshToken())
                        .put("expires_in", pair.expiresIn())
                        .encode());
            } else {
                AuthHandler.refused(ctx, outcome.refusal());
            }
        });
    }

    /**
     * Answer a refused sign-in. A person is told that the account is
     * locked, how long logins are delayed, or that the identity provider
     * cannot be reached: none of these says whether the user exists or the
     * password was right, and without them the person cannot know what to
     * do. Every other refusal is the one generic message; its detail is in
     * the server logs.
     *
     * @param ctx Routing context
     * @param refusal Why the chain refused, when it said so
     */
    private static void refused(
        final RoutingContext ctx,
        final Optional<com.auto1.pantera.http.auth.AuthRefusal> refusal
    ) {
        final int status = refusal
            .map(why -> why.status().code())
            .orElse(AuthHandler.UNAUTHORIZED);
        // A delay, a pause and a lock are all answered 403, as in
        // Artifactory: the code, and the Retry-After of a delay or a pause,
        // tell them apart.
        final String reason = refusal
            .map(com.auto1.pantera.http.auth.AuthRefusal::reason)
            .orElse("");
        if (AuthHandler.DELAYED.equals(reason)) {
            final long seconds = refusal.get().retryAfter().orElse(1L);
            ctx.response().putHeader("Retry-After", Long.toString(seconds));
            ApiResponse.sendError(
                ctx, status, "LOGIN_DELAYED",
                String.format("Too many failed logins. Try again in %d seconds.", seconds)
            );
        } else if (AuthHandler.PAUSED.equals(reason)) {
            final long seconds = refusal.get().retryAfter().orElse(1L);
            ctx.response().putHeader("Retry-After", Long.toString(seconds));
            ApiResponse.sendError(ctx, status, "SIGN_IN_PAUSED", refusal.get().message());
        } else if (status == AuthHandler.FORBIDDEN) {
            ApiResponse.sendError(
                ctx, status, "ACCOUNT_LOCKED",
                "Account locked. Ask an administrator to unlock it."
            );
        } else if (status == AuthHandler.UNAVAILABLE) {
            ApiResponse.sendError(
                ctx, status, "SERVICE_UNAVAILABLE",
                "Sign-in is temporarily unavailable. Please try again."
            );
        } else {
            // Generic message — never disclose whether the user
            // exists, the password is wrong, or MFA failed. Detail
            // is in the server logs from the auth chain.
            ApiResponse.sendError(ctx, AuthHandler.UNAUTHORIZED, "UNAUTHORIZED",
                "Sign-in failed. Check your credentials and try again.");
        }
    }

    /**
     * Sign-in path of a request to the token endpoint: the form when a
     * browser sent it, else the API.
     *
     * @param ctx Routing context
     * @return {@code ui} or {@code api}
     */
    private static String signInPath(final RoutingContext ctx) {
        final String path;
        if (ctx.request().getHeader("Origin") == null
            && ctx.request().getHeader("Referer") == null) {
            path = "api";
        } else {
            path = "ui";
        }
        return path;
    }

    /**
     * The session of a user who signed in through an identity provider's
     * button. A user locked at the client address of the sign-in, or at
     * every address, gets none: the lock holds for every way in.
     *
     * @param username User name
     * @param provider Provider type
     * @param address Client address of the sign-in, null when unknown
     * @return Token pair
     * @throws LockedAccount When the user is locked after failed logins
     */
    Tokens.TokenPair ssoSession(
        final String username, final String provider, final String address
    ) {
        if (this.failedLogins != null && this.failedLogins.locked(username, address)) {
            throw new LockedAccount(username);
        }
        return this.tokens.generatePair(new AuthUser(username, provider));
    }

    /**
     * GET /api/v1/auth/providers — list auth providers.
     * @param ctx Routing context
     */
    private void providersEndpoint(final RoutingContext ctx) {
        final JsonArray providers = new JsonArray();
        // Always include local (username/password) provider
        providers.add(
            new JsonObject()
                .put("type", "local")
                .put("enabled", true)
        );
        // Add SSO providers from the database
        if (this.providerDao != null) {
            for (final javax.json.JsonObject prov : this.providerDao.list()) {
                final String type = prov.getString("type", "");
                // Skip local and jwt-password — they're not SSO providers
                if (!"local".equals(type) && !"jwt-password".equals(type)) {
                    providers.add(
                        new JsonObject()
                            .put("type", type)
                            .put("enabled", prov.getBoolean("enabled", true))
                    );
                }
            }
        }
        ctx.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/json")
            .end(new JsonObject().put("providers", providers).encode());
    }

    /**
     * GET /api/v1/auth/providers/:name/redirect — build OAuth authorize URL.
     * @param ctx Routing context
     */
    private void redirectEndpoint(final RoutingContext ctx) {
        final String name = ctx.pathParam("name");
        final String callbackUrl = ctx.queryParam("callback_url").stream()
            .findFirst().orElse(null);
        if (callbackUrl == null || callbackUrl.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Query parameter 'callback_url' is required");
            return;
        }
        if (this.providerDao == null) {
            ApiResponse.sendError(ctx, 404, "NOT_FOUND", "No auth providers configured");
            return;
        }
        CompletableFuture.supplyAsync((java.util.function.Supplier<JsonObject>) () -> {
            final javax.json.JsonObject provider = findProvider(name);
            if (provider == null) {
                return null;
            }
            final javax.json.JsonObject config = provider.getJsonObject("config");
            final String type = provider.getString("type", "");
            // SECURITY (2.2.9): cryptographically random state, plus a nonce
            // bound to it that the id_token must echo back.
            final String state = this.logins.newState();
            // Worker thread (supplyAsync on HandlerExecutor), so waiting for
            // the store write here is allowed; the redirect must not be
            // returned before the state is durably recorded.
            final String nonce = this.logins.issue(state).toCompletableFuture().join();
            final String authorizeUrl;
            final String clientId;
            final String scope;
            if ("okta".equals(type)) {
                final String issuer = config.getString("issuer", "");
                clientId = config.getString("client-id", "");
                scope = config.getString("scope", "openid profile");
                final String base = issuer.endsWith("/")
                    ? issuer.substring(0, issuer.length() - 1) : issuer;
                final String oidcBase = base.contains("/oauth2") ? base : base + "/oauth2";
                authorizeUrl = oidcBase + "/v1/authorize";
            } else if ("keycloak".equals(type)) {
                final String url = config.getString("url", "");
                final String realm = config.getString("realm", "");
                clientId = config.getString("client-id", "");
                scope = "openid profile";
                final String base = url.endsWith("/")
                    ? url.substring(0, url.length() - 1) : url;
                authorizeUrl = base + "/realms/" + realm
                    + "/protocol/openid-connect/auth";
            } else {
                return new JsonObject().put("error", "Unsupported provider type: " + type);
            }
            final String url = authorizeUrl
                + "?client_id=" + enc(clientId)
                + "&response_type=code"
                + "&scope=" + enc(scope)
                + "&redirect_uri=" + enc(callbackUrl)
                + "&state=" + enc(state)
                + "&nonce=" + enc(nonce);
            return new JsonObject().put("url", url).put("state", state);
        }, HandlerExecutor.get()).whenComplete((result, err) -> {
            if (err != null) {
                // One record: sendError logs the throwable with the request's
                // trace.id; the client gets the fixed sign-in message.
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR",
                    "Sign-in is temporarily unavailable. Please try again.", err);
            } else if (result == null) {
                ApiResponse.sendError(ctx, 404, "NOT_FOUND",
                    "Sign-in provider is not configured.");
            } else if (result.containsKey("error")) {
                EcsLogger.warn("com.auto1.pantera.api.v1")
                    .message("SSO redirect rejected: " + result.getString("error"))
                    .eventCategory("authentication")
                    .eventAction("sso_redirect")
                    .field("log.source", "application")
                    .log();
                ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                    "Sign-in provider is not configured correctly.");
            } else {
                ctx.response().setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(result.encode());
            }
        });
    }

    /**
     * POST /api/v1/auth/callback — exchange OAuth code for Pantera JWT.
     * @param ctx Routing context
     */
    private void callbackEndpoint(final RoutingContext ctx) {
        final JsonObject body = ctx.body().asJsonObject();
        if (body == null) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Request body is required");
            return;
        }
        final String code = body.getString("code");
        final String provider = body.getString("provider");
        final String callbackUrl = body.getString("callback_url");
        final String state = body.getString("state");
        if (code == null || code.isBlank() || provider == null || provider.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Fields 'code' and 'provider' are required");
            return;
        }
        if (callbackUrl == null || callbackUrl.isBlank()) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST",
                "Field 'callback_url' is required");
            return;
        }
        // SECURITY (2.2.9, SecOps sso-oidc): the callback must present the
        // state of a login THIS cluster started; its nonce is consumed here
        // (single use, bounded lifetime, shared across nodes over Valkey)
        // and must match the id_token's nonce. The lookup is asynchronous:
        // this handler runs on the event loop and must never block.
        this.logins.consume(state).whenComplete((expectedNonce, lookupErr) -> {
            if (lookupErr != null || expectedNonce.isEmpty()) {
                EcsLogger.warn("com.auto1.pantera.api.v1")
                    .message("SSO callback rejected: unknown, reused or expired state")
                    .eventCategory("authentication")
                    .eventAction("sso_callback")
                    .eventOutcome("failure")
                    .field("log.source", "application")
                    .log();
                ApiResponse.sendError(ctx, 401, "UNAUTHORIZED",
                    "Sign-in session is invalid or expired. Please start again.");
                return;
            }
            this.completeSsoLogin(ctx, code, provider, callbackUrl, expectedNonce.get());
        });
    }

    /**
     * Second half of the callback, entered once the login state was
     * consumed: code exchange, id_token verification, identity binding and
     * token issue.
     * @param ctx Routing context
     * @param code Authorization code
     * @param provider Provider name
     * @param callbackUrl Redirect URI used for the authorize request
     * @param expectedNonce Nonce bound to this login
     */
    private void completeSsoLogin(
        final RoutingContext ctx, final String code, final String provider,
        final String callbackUrl, final String expectedNonce
    ) {
        // Where the sign-in comes from, read before the hop: a lock of that
        // address refuses the session.
        final String address = AuthHandler.clientIp(ctx);
        CompletableFuture.supplyAsync(
            (java.util.function.Supplier<Tokens.TokenPair>) () -> {
                final javax.json.JsonObject prov = findProvider(provider);
                if (prov == null) {
                    throw new IllegalStateException(
                        String.format("Provider '%s' not found", provider)
                    );
                }
                final javax.json.JsonObject config = prov.getJsonObject("config");
                final String type = prov.getString("type", "");
                final String tokenUrl;
                final String clientId;
                final String clientSecret;
                if ("okta".equals(type)) {
                    final String issuer = config.getString("issuer", "");
                    clientId = config.getString("client-id", "");
                    clientSecret = config.getString("client-secret", "");
                    final String base = issuer.endsWith("/")
                        ? issuer.substring(0, issuer.length() - 1) : issuer;
                    final String oidcBase = base.contains("/oauth2") ? base : base + "/oauth2";
                    tokenUrl = oidcBase + "/v1/token";
                } else if ("keycloak".equals(type)) {
                    final String url = config.getString("url", "");
                    final String realm = config.getString("realm", "");
                    clientId = config.getString("client-id", "");
                    clientSecret = config.getString("client-password",
                        config.getString("client-secret", ""));
                    final String base = url.endsWith("/")
                        ? url.substring(0, url.length() - 1) : url;
                    tokenUrl = base + "/realms/" + realm
                        + "/protocol/openid-connect/token";
                } else {
                    throw new IllegalStateException("Unsupported provider type: " + type);
                }
                // Exchange code for tokens
                final String formBody = "grant_type=authorization_code"
                    + "&code=" + enc(code)
                    + "&redirect_uri=" + enc(callbackUrl);
                final String basic = Base64.getEncoder().encodeToString(
                    (clientId + ":" + clientSecret).getBytes(StandardCharsets.UTF_8)
                );
                final HttpClient http = HttpClient.newHttpClient();
                HttpRequest.Builder reqBuilder = HttpRequest.newBuilder()
                    .uri(URI.create(tokenUrl))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header("Authorization", "Basic " + basic)
                    .POST(HttpRequest.BodyPublishers.ofString(formBody));
                final String[] traceHdrs =
                    com.auto1.pantera.http.trace.TraceHeaders.httpClientHeaders();
                for (int i = 0; i < traceHdrs.length; i += 2) {
                    reqBuilder = reqBuilder.header(traceHdrs[i], traceHdrs[i + 1]);
                }
                final HttpRequest request = reqBuilder.build();
                final HttpResponse<String> resp;
                try {
                    resp = http.send(request, HttpResponse.BodyHandlers.ofString());
                } catch (final Exception ex) {
                    throw new IllegalStateException("Token exchange failed: " + ex.getMessage(), ex);
                }
                if (resp.statusCode() / 100 != 2) {
                    EcsLogger.error("com.auto1.pantera.api.v1")
                        .message("SSO token exchange failed via provider=" + provider)
                        .eventCategory("authentication")
                        .eventAction("sso_callback")
                        .eventOutcome("failure")
                        .field("http.response.status_code", resp.statusCode())
                        .field("log.source", "http")
                        .log();
                    throw new IllegalStateException(
                        "Token exchange failed with status " + resp.statusCode()
                    );
                }
                final javax.json.JsonObject tokenResp;
                try (javax.json.JsonReader reader = Json.createReader(
                    new StringReader(resp.body()))) {
                    tokenResp = reader.readObject();
                }
                final String idToken = tokenResp.getString("id_token", null);
                if (idToken == null) {
                    throw new IllegalStateException("No id_token in response");
                }
                // SECURITY (2.2.9, SecOps sso-oidc): the id_token is VERIFIED
                // — RS256 signature against the provider JWKS, exact issuer,
                // this client as audience, expiry, and the nonce bound to this
                // login — before any claim is trusted. Before 2.2.9 the payload
                // was merely base64-decoded.
                final com.auth0.jwt.interfaces.DecodedJWT verified =
                    this.verifyIdToken(type, config, idToken, expectedNonce);
                final String issuer = verified.getIssuer();
                final String subject = verified.getSubject();
                String username = verified.getClaim("preferred_username").asString();
                if (username == null || username.isEmpty()) {
                    username = subject;
                }
                if (username == null || username.isEmpty()) {
                    throw new IllegalStateException("Cannot determine username from id_token");
                }
                // Case-normalize so SSO logins always reference the same DB row
                // regardless of how Okta capitalizes preferred_username.
                username = username.toLowerCase(java.util.Locale.ROOT);
                // Extract email from id_token
                final String email = verified.getClaim("email").asString();
                // Extract groups from id_token using the configured groups-claim
                final String groupsClaim = config.getString("groups-claim", "groups");
                final List<String> groups = AuthHandler.groupsFrom(verified, groupsClaim);
                if (verified.getClaim(groupsClaim).isMissing()) {
                    EcsLogger.warn("com.auto1.pantera.api.v1")
                        .message("SSO id_token has no groups claim, groups_claim=" + groupsClaim)
                        .eventCategory("authentication")
                        .eventAction("sso_groups")
                        .field("user.name", username)
                        .field("log.source", "application")
                        .log();
                }
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("SSO groups extracted from id_token: groups_claim=" + groupsClaim
                        + " groups_found=[" + String.join(",", groups) + "]"
                        + " groups_count=" + groups.size())
                    .eventCategory("authentication")
                    .eventAction("sso_groups")
                    .field("user.name", username)
                    .field("log.source", "application")
                    .log();
                // ACCESS GATE 1: allowed-groups check.
                // If meta.auth.providers[*].allowed-groups is configured,
                // the user's id_token MUST carry at least one matching group,
                // otherwise the SSO login is rejected with no DB row created.
                // This is the primary control point for "who can access Pantera".
                // If allowed-groups is NOT configured, JIT provisioning is open
                // (any IdP user can log in) — preserved for backward compat,
                // but logged as a warning so admins notice.
                final List<String> allowedGroups = new ArrayList<>();
                if (config.containsKey("allowed-groups")) {
                    final javax.json.JsonValue agVal = config.get("allowed-groups");
                    if (agVal.getValueType() == javax.json.JsonValue.ValueType.ARRAY) {
                        final javax.json.JsonArray agArr = config.getJsonArray("allowed-groups");
                        for (int ai = 0; ai < agArr.size(); ai++) {
                            allowedGroups.add(agArr.getString(ai, ""));
                        }
                    }
                }
                if (!allowedGroups.isEmpty()) {
                    final boolean intersects = groups.stream().anyMatch(allowedGroups::contains);
                    if (!intersects) {
                        EcsLogger.warn("com.auto1.pantera.api.v1")
                            .message("SSO login rejected: user not in any allowed group"
                                + " (user_groups=" + String.join(",", groups)
                                + ", allowed_groups=" + String.join(",", allowedGroups) + ")")
                            .eventCategory("authentication")
                            .eventAction("sso_callback")
                            .eventOutcome("failure")
                            .field("user.name", username)
                            .field("log.source", "application")
                            .log();
                        throw new IllegalStateException(
                            "Access denied: user is not in any allowed group for this provider"
                        );
                    }
                } else {
                    EcsLogger.warn("com.auto1.pantera.api.v1")
                        .message("SSO provider '" + provider + "' has no allowed-groups "
                            + "configured — any authenticated IdP user will be provisioned. "
                            + "This is insecure; configure meta.auth.providers["
                            + provider + "].allowed-groups to restrict access.")
                        .eventCategory("authentication")
                        .eventAction("sso_callback")
                        .field("user.name", username)
                        .field("log.source", "application")
                        .log();
                }
                // ACCESS GATE 2: enabled check.
                // If the user already exists in the DB and is disabled, refuse
                // the login regardless of what Okta says. This lets admins
                // revoke a user's access without needing to remove them from
                // the IdP. New users (no DB row yet) pass this check.
                final com.auto1.pantera.auth.oidc.SsoIdentityBinding.Decision binding;
                if (AuthHandler.this.users != null) {
                    final Optional<javax.json.JsonObject> existing =
                        AuthHandler.this.users.get(username);
                    if (existing.isPresent()
                        && !existing.get().getBoolean("enabled", true)) {
                        EcsLogger.warn("com.auto1.pantera.api.v1")
                            .message("SSO login rejected: user is disabled in Pantera")
                            .eventCategory("authentication")
                            .eventAction("sso_callback")
                            .eventOutcome("failure")
                            .field("user.name", username)
                            .field("log.source", "application")
                            .log();
                        throw new IllegalStateException(
                            "Access denied: user is disabled"
                        );
                    }
                    // ACCESS GATE 3 (2.2.9): the login must map to the identity
                    // (provider, issuer, subject) this username is bound to —
                    // a colliding IdP username must never inherit an existing
                    // local or other-provider account's roles.
                    binding = com.auto1.pantera.auth.oidc.SsoIdentityBinding.resolve(
                        existing, type, issuer, subject
                    );
                    if (binding.kind() == com.auto1.pantera.auth.oidc.SsoIdentityBinding.Kind.REJECT) {
                        EcsLogger.warn("com.auto1.pantera.api.v1")
                            .message("SSO login rejected: identity collision — " + binding.reason())
                            .eventCategory("authentication")
                            .eventAction("sso_callback")
                            .eventOutcome("failure")
                            .field("user.name", username)
                            .field("log.source", "application")
                            .log();
                        throw new IllegalStateException(
                            "Access denied: username is bound to a different identity"
                        );
                    }
                } else {
                    binding = null;
                }
                // Map Okta/IdP groups to Pantera roles using group-roles config.
                // Groups with an explicit mapping use the mapped role name.
                // Groups without a mapping use the group name as the role name
                // (auto-created in DB if it doesn't exist).
                //
                // group-roles in YAML can be either:
                //   a) An array of single-key mappings:
                //        - pantera_readers: reader
                //        - pantera_admins: admin
                //   b) A nested object (legacy):
                //        pantera_readers: reader
                //        pantera_admins: admin
                final List<String> roles = new ArrayList<>();
                final java.util.Map<String, String> groupRolesMap = new java.util.HashMap<>();
                if (config.containsKey("group-roles")) {
                    final javax.json.JsonValue grVal = config.get("group-roles");
                    if (grVal.getValueType() == javax.json.JsonValue.ValueType.ARRAY) {
                        // Array of single-key objects: [{group: role}, ...]
                        final javax.json.JsonArray grArr = config.getJsonArray("group-roles");
                        for (int ai = 0; ai < grArr.size(); ai++) {
                            final javax.json.JsonObject entry = grArr.getJsonObject(ai);
                            for (final String key : entry.keySet()) {
                                groupRolesMap.put(key, entry.getString(key));
                            }
                        }
                    } else if (grVal.getValueType() == javax.json.JsonValue.ValueType.OBJECT) {
                        // Nested object: {group: role, ...}
                        final javax.json.JsonObject grObj = config.getJsonObject("group-roles");
                        for (final String key : grObj.keySet()) {
                            groupRolesMap.put(key, grObj.getString(key));
                        }
                    }
                }
                if (!groupRolesMap.isEmpty()) {
                    EcsLogger.info("com.auto1.pantera.api.v1")
                        .message("SSO group-roles mapping from config: group_roles_keys=["
                            + String.join(",", groupRolesMap.keySet()) + "]")
                        .eventCategory("authentication")
                        .eventAction("sso_role_mapping")
                        .field("user.name", username)
                        .field("log.source", "application")
                        .log();
                }
                // SECURITY (2.2.9, SecOps sso-oidc): DEFAULT DENY — only
                // explicitly mapped groups grant roles; an unmapped IdP group
                // (e.g. one named 'admin') no longer becomes a role. Groups
                // present but none mapped fall to the configured default role.
                // If the IdP sent NO groups at all, default-role is skipped so
                // an existing user's manually-assigned roles are preserved.
                final boolean idTokenHasGroups = !groups.isEmpty();
                roles.addAll(com.auto1.pantera.auth.oidc.SsoRoleMapper.map(
                    groups, groupRolesMap, config.getString("default-role", "reader")
                ));
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("SSO roles resolved (default-deny mapping): roles=["
                        + String.join(",", roles) + "]")
                    .eventCategory("authentication")
                    .eventAction("sso_role_mapping")
                    .field("user.name", username)
                    .field("log.source", "application")
                    .log();
                // Provision user in the database/storage.
                //
                // CRITICAL: only include "roles" in the userInfo when Okta
                // actually sent a groups claim. UserDao.addOrUpdate hard-deletes
                // existing user_roles before reinserting, so passing an empty
                // or stale role list would wipe any roles a Pantera admin
                // assigned manually via the UI. By omitting the key entirely,
                // existing role assignments are preserved.
                if (AuthHandler.this.users != null) {
                    final javax.json.JsonObjectBuilder userInfo = Json.createObjectBuilder()
                        .add("type", type)
                        .add(com.auto1.pantera.auth.oidc.SsoIdentityBinding.SUBJECT_KEY,
                            binding.subject());
                    if (idTokenHasGroups) {
                        final javax.json.JsonArrayBuilder rolesArr = Json.createArrayBuilder();
                        for (final String role : roles) {
                            rolesArr.add(role);
                        }
                        userInfo.add("roles", rolesArr.build());
                    }
                    if (email != null && !email.isEmpty()) {
                        userInfo.add("email", email);
                    }
                    EcsLogger.info("com.auto1.pantera.api.v1")
                        .message("SSO provisioning user via provider=" + provider
                            + " roles=[" + String.join(",", roles) + "]"
                            + " roles_count=" + roles.size()
                            + " preserve_existing_roles=" + (!idTokenHasGroups))
                        .eventCategory("authentication")
                        .eventAction("sso_provision")
                        .field("user.name", username)
                        .field("log.source", "application")
                        .log();
                    AuthHandler.this.users.addOrUpdate(userInfo.build(), username);
                    // Invalidate the cached UserPermissions so the next /me
                    // call sees fresh role/permission data instead of waiting
                    // 3 minutes for the cache to expire.
                    if (AuthHandler.this.policy
                        instanceof com.auto1.pantera.security.policy.CachedDbPolicy) {
                        ((com.auto1.pantera.security.policy.CachedDbPolicy)
                            AuthHandler.this.policy).invalidate(username);
                    }
                } else {
                    EcsLogger.warn("com.auto1.pantera.api.v1")
                        .message("SSO cannot provision user - users store is null")
                        .eventCategory("authentication")
                        .eventAction("sso_provision")
                        .field("user.name", username)
                        .field("log.source", "application")
                        .log();
                }
                EcsLogger.info("com.auto1.pantera.api.v1")
                    .message("SSO authentication successful via provider=" + provider
                        + " groups=[" + String.join(",", groups) + "]"
                        + " roles=[" + String.join(",", roles) + "]")
                    .eventCategory("authentication")
                    .eventAction("sso_callback")
                    .eventOutcome("success")
                    .field("user.name", username)
                    .field("log.source", "application")
                    .log();
                // Generate Pantera JWT pair, unless the user is locked.
                return AuthHandler.this.ssoSession(username, provider, address);
            },
            HandlerExecutor.get()
        ).whenComplete((pair, err) -> {
            if (err == null) {
                ctx.response().setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject()
                        .put("token", pair.accessToken())
                        .put("refresh_token", pair.refreshToken())
                        .put("expires_in", pair.expiresIn())
                        .encode());
            } else {
                // Detailed reason logged server-side for ops/forensics. The
                // client always gets a single generic message: revealing
                // "user is disabled" / "not in allowed group" / "token
                // exchange failed" lets attackers enumerate accounts and
                // probe IdP configuration. The only exception is a missing
                // provider (admin misconfig, not security-sensitive).
                final Throwable cause = err.getCause() != null ? err.getCause() : err;
                final String detail = cause.getMessage() != null
                    ? cause.getMessage() : "SSO callback failed";
                EcsLogger.error("com.auto1.pantera.api.v1")
                    .message("SSO callback failed: " + detail)
                    .eventCategory("authentication")
                    .eventAction("sso_callback")
                    .eventOutcome("failure")
                    .error(cause)
                    .field("log.source", "application")
                    .log();
                if (cause instanceof LockedAccount) {
                    ApiResponse.sendError(
                        ctx, AuthHandler.FORBIDDEN, "ACCOUNT_LOCKED",
                        "Account locked. Ask an administrator to unlock it."
                    );
                } else if (detail.contains("Provider '") && detail.contains("not found")) {
                    ApiResponse.sendError(ctx, 404, "NOT_FOUND",
                        "Sign-in provider is not configured.");
                } else {
                    ApiResponse.sendError(ctx, 401, "UNAUTHORIZED",
                        "Sign-in failed. Please try again or contact your administrator.");
                }
            }
        });
    }

    /**
     * Verify an OIDC id_token against the provider's JWKS, issuer, this
     * client's audience, expiry and the login's nonce. Fails closed on any
     * error (SecOps sso-oidc).
     *
     * @param type Provider type (okta / keycloak)
     * @param config Provider config
     * @param idToken Compact JWS from the token endpoint
     * @param nonce Nonce issued at redirect time
     * @return Verified token
     */
    private com.auth0.jwt.interfaces.DecodedJWT verifyIdToken(
        final String type, final javax.json.JsonObject config,
        final String idToken, final String nonce
    ) {
        final String[] endpoints = AuthHandler.oidcEndpoints(type, config);
        final String expectedIssuer = config.getString("expected-issuer", endpoints[0]);
        final String jwksUri = config.getString("jwks-uri", endpoints[1]);
        final String clientId = config.getString("client-id", "");
        final com.auto1.pantera.auth.oidc.HttpJwkSource keys = this.jwkSources
            .computeIfAbsent(jwksUri, uri ->
                new com.auto1.pantera.auth.oidc.HttpJwkSource(URI.create(uri))
            );
        try {
            return new com.auto1.pantera.auth.oidc.OidcIdTokenVerifier(
                keys, expectedIssuer, clientId
            ).verify(idToken, nonce);
        } catch (final com.auto1.pantera.auth.oidc.OidcVerificationException ex) {
            EcsLogger.error("com.auto1.pantera.api.v1")
                .message("SSO id_token verification failed: " + ex.getMessage())
                .eventCategory("authentication")
                .eventAction("sso_callback")
                .eventOutcome("failure")
                .field("log.source", "application")
                .log();
            throw new IllegalStateException("id_token verification failed", ex);
        }
    }

    /**
     * Expected issuer and JWKS endpoint for a provider type, derived from the
     * same base the token endpoint uses.
     *
     * @param type Provider type
     * @param config Provider config
     * @return {@code [issuer, jwksUri]}
     */
    private static String[] oidcEndpoints(final String type, final javax.json.JsonObject config) {
        if ("okta".equals(type)) {
            final String issuer = config.getString("issuer", "");
            final String base = issuer.endsWith("/")
                ? issuer.substring(0, issuer.length() - 1) : issuer;
            final String oidcBase = base.contains("/oauth2") ? base : base + "/oauth2";
            return new String[]{base, oidcBase + "/v1/keys"};
        }
        if ("keycloak".equals(type)) {
            final String url = config.getString("url", "");
            final String realm = config.getString("realm", "");
            final String base = url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
            final String realmBase = base + "/realms/" + realm;
            return new String[]{realmBase, realmBase + "/protocol/openid-connect/certs"};
        }
        throw new IllegalStateException("Unsupported provider type: " + type);
    }

    /**
     * Groups from a verified id_token claim (array or single string).
     *
     * @param jwt Verified token
     * @param claim Groups claim name
     * @return Groups (never null; empty when absent)
     */
    private static List<String> groupsFrom(
        final com.auth0.jwt.interfaces.DecodedJWT jwt, final String claim
    ) {
        final com.auth0.jwt.interfaces.Claim value = jwt.getClaim(claim);
        final List<String> groups = new ArrayList<>();
        if (value.isMissing() || value.isNull()) {
            return groups;
        }
        final List<String> list = value.asList(String.class);
        if (list != null) {
            for (final String group : list) {
                if (group != null && !group.isEmpty()) {
                    groups.add(group);
                }
            }
        } else if (value.asString() != null && !value.asString().isEmpty()) {
            groups.add(value.asString());
        }
        return groups;
    }

    /**
     * Find auth provider by type name.
     * @param name Provider type name
     * @return Provider JsonObject or null
     */
    private javax.json.JsonObject findProvider(final String name) {
        if (this.providerDao == null) {
            return null; // NOPMD ReturnEmptyCollectionRatherThanNull - JsonObject is a single record, not a collection; null signals "no provider configured"
        }
        for (final javax.json.JsonObject prov : this.providerDao.list()) {
            // SECURITY (2.2.9, SecOps sso-oidc): a DISABLED provider must not
            // be usable for login — match on type AND the enabled flag.
            if (name.equals(prov.getString("type", "")) && this.providerEnabled(prov)) {
                return prov;
            }
        }
        return null; // NOPMD ReturnEmptyCollectionRatherThanNull - JsonObject is a single record, not a collection; null signals "not found"
    }

    /**
     * Whether an SSO provider record is enabled (and non-null). A provider
     * with {@code enabled=false} must not authenticate anyone; a record
     * without the flag defaults to enabled for back-compat.
     *
     * @param prov Provider record, or {@code null}
     * @return {@code true} iff the provider may be used for login
     */
    boolean providerEnabled(final javax.json.JsonObject prov) {
        return prov != null && prov.getBoolean("enabled", true);
    }

    /**
     * URL-encode a value.
     * @param value Value to encode
     * @return Encoded value
     */
    private static String enc(final String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /**
     * POST /api/v1/auth/token/generate — generate API token for authenticated
     * user (no password required since they already have a valid JWT session).
     * Supports SSO users who have no password in the system.
     * @param ctx Routing context
     */
    private void generateTokenEndpoint(final RoutingContext ctx) {
        // SECURITY (2.2.9, B103): only the signed-in session (ACCESS) mints
        // API tokens. Enforced here on the verified type the /api/v1 filter
        // stamps on the principal, so a non-canonical path (trailing or
        // doubled slash) that the router still sends here cannot let an API
        // or refresh token mint a new, possibly permanent, API token.
        final String type = ctx.user() == null ? ""
            : ctx.user().principal().getString(AuthTokenRest.TYPE, "");
        if (!com.auto1.pantera.auth.TokenType.ACCESS.value().equals(type)) {
            ApiResponse.sendError(
                ctx, 401, "UNAUTHORIZED", "A session token is required to generate API tokens"
            );
            return;
        }
        final JsonObject body = ctx.body().asJsonObject();
        final String label = body != null
            ? body.getString("label", "API Token") : "API Token";
        final int requestedDays = body != null
            ? body.getInteger("expiry_days", DEFAULT_EXPIRY_DAYS)
            : DEFAULT_EXPIRY_DAYS;
        final String sub = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String context = ctx.user().principal().getString(
            AuthTokenRest.CONTEXT, "local"
        );
        // The admin-cap reads (settingsDao) and token persistence (tokenDao /
        // JwtTokens) are synchronous JDBC — run them on the worker pool, NEVER
        // the Vert.x event loop (CLAUDE.md thread model), mirroring every other
        // handler in this class. The response is sent from whenComplete.
        CompletableFuture.supplyAsync(
            (java.util.function.Supplier<JsonObject>) () ->
                this.buildApiToken(label, requestedDays, sub, context),
            HandlerExecutor.get()
        ).whenComplete((result, err) -> {
            if (err != null) {
                // One record: sendError logs the throwable with the request's
                // trace.id; the client gets the fixed message.
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR",
                    "Token generation is temporarily unavailable. Please try again.", err);
            } else if (result.containsKey(REJECTED_PERMANENT)) {
                ApiResponse.sendError(ctx, 400, "PERMANENT_TOKENS_DISABLED",
                    "Permanent API tokens are disabled by administrator policy. "
                        + "Provide a positive expiry_days value.");
            } else {
                ctx.response()
                    .setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(result.encode());
            }
        });
    }

    /**
     * Worker-pool body of {@link #generateTokenEndpoint}: reads the
     * admin-configured token caps, enforces them, and mints + persists the
     * token — all synchronous JDBC / signing, kept off the Vert.x event loop.
     * Returns the token JSON, or a sentinel carrying {@link #REJECTED_PERMANENT}
     * when a permanent token was requested while admin policy forbids it.
     *
     * @param label Token label.
     * @param requestedDays Requested expiry in days ({@code <=0} = permanent).
     * @param sub Token subject (username).
     * @param context Auth provider context.
     * @return Token JSON, or a {@link #REJECTED_PERMANENT} sentinel.
     */
    private JsonObject buildApiToken(
        final String label, final int requestedDays, final String sub, final String context
    ) {
        // Read the admin-configured caps. Two keys exist for historical
        // reasons: api_token_max_ttl_seconds is what the UI (SettingsView +
        // /admin/auth-settings) writes; max_api_token_days is a legacy key that
        // preceded the UI. Prefer the UI key so flipping the admin slider
        // enforces at the server — else a user could POST expiry_days directly
        // to bypass the cap, or POST expiry_days=0 to mint a permanent token
        // even when "Allow permanent API tokens" was off.
        int maxTokenDays = 0;
        boolean allowPermanent = true;
        if (this.settingsDao != null) {
            final int maxSeconds = this.settingsDao.getInt("api_token_max_ttl_seconds", 0);
            if (maxSeconds > 0) {
                maxTokenDays = maxSeconds / 86400;
            } else {
                maxTokenDays = this.settingsDao.getInt(SETTING_MAX_TOKEN_DAYS, 0);
            }
            allowPermanent = this.settingsDao.getBool("api_token_allow_permanent", true);
        }
        if (requestedDays <= 0 && !allowPermanent) {
            EcsLogger.info("com.auto1.pantera.api.v1")
                .message("Rejected permanent token request — disabled by admin policy")
                .eventCategory("authentication")
                .eventAction("token_generate")
                .eventOutcome("failure")
                .field("event.reason", "permanent_tokens_disabled")
                .field("log.source", "application")
                .log();
            return new JsonObject().put(REJECTED_PERMANENT, true);
        }
        final int expiryDays;
        if (maxTokenDays > 0 && requestedDays > 0 && requestedDays > maxTokenDays) {
            expiryDays = maxTokenDays;
            EcsLogger.info("com.auto1.pantera.api.v1")
                .message("API token expiry capped by admin limit: requested=" + requestedDays
                    + " max=" + maxTokenDays)
                .eventCategory("authentication")
                .eventAction("token_generate")
                .field("log.source", "application")
                .log();
        } else {
            expiryDays = requestedDays;
        }
        final AuthUser authUser = new AuthUser(sub, context);
        final int expirySecs = expiryDays > 0 ? expiryDays * 86400 : 0;
        final Instant expiresAt = expiryDays > 0
            ? Instant.now().plusSeconds(expirySecs) : null;
        final UUID jti = UUID.randomUUID();
        final String token;
        if (this.tokens instanceof JwtTokens) {
            token = ((JwtTokens) this.tokens).generateApiToken(authUser, expirySecs, jti, label);
        } else {
            token = expiryDays <= 0
                ? this.tokens.generate(authUser, true)
                : this.tokens.generate(authUser);
            if (this.tokenDao != null) {
                this.tokenDao.store(jti, sub, label, token, expiresAt);
            }
        }
        final JsonObject resp = new JsonObject()
            .put("token", token)
            .put("id", jti.toString())
            .put("label", label);
        if (expiresAt != null) {
            resp.put("expires_at", expiresAt.toString());
        }
        resp.put("permanent", expiryDays <= 0);
        return resp;
    }

    /**
     * POST /api/v1/auth/refresh — issue a fresh session JWT pair for the current user.
     *
     * <p>Requires a valid (non-expired) refresh JWT in the Authorization header. Extracts
     * the {@code sub} (username) and {@code context} (auth provider) from the existing
     * token and generates a new access + refresh token pair with a full fresh expiry
     * window. This prevents UI logout caused by silent JWT expiry during active sessions.
     *
     * <p>Response: {@code {"token": "<access>", "refresh_token": "<refresh>", "expires_in": N}}
     *
     * @param ctx Routing context (user principal populated by JWT filter)
     */
    private void refreshEndpoint(final RoutingContext ctx) {
        final String sub = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String context = ctx.user().principal().getString(AuthTokenRest.CONTEXT);
        if (sub == null || sub.isBlank()) {
            ApiResponse.sendError(ctx, 401, "UNAUTHORIZED", "No subject in token");
            return;
        }
        // SECURITY (2.2.9): only a REFRESH token may refresh (the /api/v1
        // filter already gates this; re-checked here so the endpoint fails
        // closed even if the filter wiring changes), and the presented
        // refresh JTI is consumed atomically — a replayed refresh token
        // mints nothing (SecOps token-revocation #23).
        final String type = ctx.user().principal().getString(AuthTokenRest.TYPE, "");
        final String jti = ctx.user().principal().getString(AuthTokenRest.JTI, "");
        if (!com.auto1.pantera.auth.TokenType.REFRESH.value().equals(type) || jti.isBlank()) {
            ApiResponse.sendError(ctx, 401, "UNAUTHORIZED", "A refresh token is required");
            return;
        }
        final Tokens.TokenPair pair = this.tokens.rotate(new AuthUser(sub, context), jti);
        if (pair == null) {
            ApiResponse.sendError(ctx, 401, "UNAUTHORIZED", "Refresh token is no longer valid");
            return;
        }
        EcsLogger.debug("com.auto1.pantera.api.v1")
            .message("JWT refresh issued for user: " + sub)
            .eventCategory("authentication")
            .eventAction("token_refresh")
            .eventOutcome("success")
            .field("log.source", "application")
            .log();
        ctx.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/json")
            .end(new JsonObject()
                .put("token", pair.accessToken())
                .put("refresh_token", pair.refreshToken())
                .put("expires_in", pair.expiresIn())
                .encode());
    }

    /**
     * GET /api/v1/auth/me — current user info (protected).
     * @param ctx Routing context
     */
    private void meEndpoint(final RoutingContext ctx) {
        final String sub = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String context = ctx.user().principal().getString(AuthTokenRest.CONTEXT);
        final AuthUser authUser = new AuthUser(sub, context);
        final PermissionCollection perms = this.policy.getPermissions(authUser);
        final JsonObject permissions = new JsonObject()
            .put("api_repository_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "create", "update", "delete", "move"},
                    new ApiRepositoryPermission[]{
                        new ApiRepositoryPermission(ApiRepositoryPermission.RepositoryAction.READ),
                        new ApiRepositoryPermission(ApiRepositoryPermission.RepositoryAction.CREATE),
                        new ApiRepositoryPermission(ApiRepositoryPermission.RepositoryAction.UPDATE),
                        new ApiRepositoryPermission(ApiRepositoryPermission.RepositoryAction.DELETE),
                        new ApiRepositoryPermission(ApiRepositoryPermission.RepositoryAction.MOVE),
                    }))
            .put("api_user_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "create", "update", "delete", "enable", "change_password"},
                    new ApiUserPermission[]{
                        new ApiUserPermission(ApiUserPermission.UserAction.READ),
                        new ApiUserPermission(ApiUserPermission.UserAction.CREATE),
                        new ApiUserPermission(ApiUserPermission.UserAction.UPDATE),
                        new ApiUserPermission(ApiUserPermission.UserAction.DELETE),
                        new ApiUserPermission(ApiUserPermission.UserAction.ENABLE),
                        new ApiUserPermission(ApiUserPermission.UserAction.CHANGE_PASSWORD),
                    }))
            .put("api_role_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "create", "update", "delete", "enable"},
                    new ApiRolePermission[]{
                        new ApiRolePermission(ApiRolePermission.RoleAction.READ),
                        new ApiRolePermission(ApiRolePermission.RoleAction.CREATE),
                        new ApiRolePermission(ApiRolePermission.RoleAction.UPDATE),
                        new ApiRolePermission(ApiRolePermission.RoleAction.DELETE),
                        new ApiRolePermission(ApiRolePermission.RoleAction.ENABLE),
                    }))
            .put("api_alias_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "create", "delete"},
                    new ApiAliasPermission[]{
                        new ApiAliasPermission(ApiAliasPermission.AliasAction.READ),
                        new ApiAliasPermission(ApiAliasPermission.AliasAction.CREATE),
                        new ApiAliasPermission(ApiAliasPermission.AliasAction.DELETE),
                    }))
            .put("api_cooldown_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "write"},
                    ApiCooldownPermission.READ,
                    ApiCooldownPermission.WRITE))
            .put("api_cooldown_history_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read"},
                    ApiCooldownHistoryPermission.READ))
            .put("api_search_permissions",
                AuthHandler.allowedActions(perms,
                    new String[]{"read", "write"},
                    ApiSearchPermission.READ,
                    ApiSearchPermission.WRITE))
            .put("can_delete_artifacts",
                perms.implies(new AdapterBasicPermission("*", "delete")));
        final JsonObject result = new JsonObject()
            .put("name", sub)
            .put("context", context != null ? context : "local")
            .put("permissions", permissions);
        if (this.users != null) {
            final Optional<javax.json.JsonObject> userInfo = this.users.get(sub);
            if (userInfo.isPresent()) {
                final javax.json.JsonObject info = userInfo.get();
                if (info.containsKey("email")) {
                    result.put("email", info.getString("email"));
                }
                // Force password change flag (set on the bootstrap admin user
                // and cleared by alterPassword once a complex password is set).
                if (info.containsKey("must_change_password")) {
                    result.put("must_change_password",
                        info.getBoolean("must_change_password", false));
                }
                if (info.containsKey("groups")) {
                    result.put("groups",
                        new JsonArray(
                            info.getJsonArray("groups")
                                .getValuesAs(JsonString.class)
                                .stream()
                                .map(JsonString::getString)
                                .collect(Collectors.toList())
                        )
                    );
                }
            } else if (this.users instanceof com.auto1.pantera.db.dao.UserDao) {
                // Authenticated JWT but no matching DB row — this is the
                // root cause of "/me returns empty permissions". Most
                // likely a username case/format mismatch between the
                // SSO callback's preferred_username and the row created
                // earlier (or the row was deleted out from under the JWT).
                EcsLogger.warn("com.auto1.pantera.api.v1")
                    .message("/me: authenticated user has no DB row — "
                        + "permissions will be empty"
                        + " (context=" + (context != null ? context : "local") + ")")
                    .eventCategory("authentication")
                    .eventAction("me_user_lookup")
                    .eventOutcome("failure")
                    .field("user.name", sub)
                    .field("log.source", "application")
                    .log();
            } else {
                // Without a database the users are the files of the policy
                // storage, and a user without a file (the env user) is usual.
                EcsLogger.debug("com.auto1.pantera.api.v1")
                    .message("/me: authenticated user has no user file in the policy storage")
                    .eventCategory("authentication")
                    .eventAction("me_user_lookup")
                    .field("user.name", sub)
                    .field("log.source", "application")
                    .log();
            }
        }
        // Public-read mirror of the two auth_settings keys the token-
        // generation UI needs (max TTL + permanent toggle). The dedicated
        // GET /admin/auth-settings is admin-only, which silently 403'd for
        // read-only users and made AppHeader.vue fall back to a hardcoded
        // 30/90-day dropdown — causing the illusion of a role-based token
        // policy that does not exist server-side. Exposing the two fields
        // here lets every authenticated user see the actual options the
        // server already accepts from them. Write-path remains admin-only.
        if (this.settingsDao != null) {
            result.put("auth_settings", new JsonObject()
                .put("api_token_max_ttl_seconds",
                    this.settingsDao.get("api_token_max_ttl_seconds").orElse("31536000"))
                .put("api_token_allow_permanent",
                    this.settingsDao.get("api_token_allow_permanent").orElse("true")));
        }
        ctx.response()
            .setStatusCode(200)
            .putHeader("Content-Type", "application/json")
            .end(result.encode());
    }

    /**
     * GET /api/v1/auth/tokens — list current user's API tokens (protected).
     * @param ctx Routing context
     */
    private void listTokensEndpoint(final RoutingContext ctx) {
        if (this.tokenDao == null) {
            ctx.response().setStatusCode(200)
                .putHeader("Content-Type", "application/json")
                .end(new JsonObject().put("tokens", new JsonArray()).encode());
            return;
        }
        final String sub = ctx.user().principal().getString(AuthTokenRest.SUB);
        CompletableFuture.supplyAsync((java.util.function.Supplier<JsonArray>) () -> {
            final JsonArray arr = new JsonArray();
            for (final UserTokenDao.TokenInfo info : this.tokenDao.listByUser(sub)) {
                final JsonObject obj = new JsonObject()
                    .put("id", info.id().toString())
                    .put("label", info.label())
                    .put("created_at", info.createdAt().toString());
                if (info.expiresAt() != null) {
                    obj.put("expires_at", info.expiresAt().toString());
                    obj.put("expired", Instant.now().isAfter(info.expiresAt()));
                } else {
                    obj.put("permanent", true);
                }
                arr.add(obj);
            }
            return arr;
        }, HandlerExecutor.get()).whenComplete((arr, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else {
                ctx.response().setStatusCode(200)
                    .putHeader("Content-Type", "application/json")
                    .end(new JsonObject().put("tokens", arr).encode());
            }
        });
    }

    /**
     * DELETE /api/v1/auth/tokens/:tokenId — revoke an API token (protected).
     * @param ctx Routing context
     */
    private void revokeTokenEndpoint(final RoutingContext ctx) {
        if (this.tokenDao == null) {
            ApiResponse.sendError(ctx, 501, "NOT_IMPLEMENTED",
                "Token management not available");
            return;
        }
        final String sub = ctx.user().principal().getString(AuthTokenRest.SUB);
        final String tokenId = ctx.pathParam("tokenId");
        final UUID id;
        try {
            id = UUID.fromString(tokenId);
        } catch (final IllegalArgumentException ex) {
            ApiResponse.sendError(ctx, 400, "BAD_REQUEST", "Invalid token ID");
            return;
        }
        CompletableFuture.supplyAsync(
            () -> this.tokenDao.revoke(id, sub),
            HandlerExecutor.get()
        ).whenComplete((revoked, err) -> {
            if (err != null) {
                ApiResponse.sendError(ctx, 500, "INTERNAL_ERROR", err);
            } else if (revoked) {
                ctx.response().setStatusCode(204).end();
            } else {
                ApiResponse.sendError(ctx, 404, "NOT_FOUND", "Token not found");
            }
        });
    }

    /**
     * Build a JsonArray of allowed action names by checking each permission.
     * Returns empty array if user has no permissions of this type.
     * @param perms User permission collection
     * @param names Action name strings
     * @param checks Permission objects to check
     * @return JsonArray of allowed action names
     */
    private static JsonArray allowedActions(final PermissionCollection perms,
        final String[] names,
        final java.security.Permission... checks) {
        final JsonArray result = new JsonArray();
        for (int idx = 0; idx < names.length; idx++) {
            if (perms.implies(checks[idx])) {
                result.add(names[idx]);
            }
        }
        return result;
    }

    /**
     * Client address of a sign-in, for the failed-logins records, the lock
     * of that address and the sign-in failures report (SecOps import-misc,
     * B16). The management API keys its token lock checks on it too.
     * Forwarding headers are client-supplied: they count only when the
     * deployment declares a trusted reverse proxy
     * ({@code trust_forwarded_headers}); otherwise the TCP peer is used.
     * Even then only the address the proxy recorded is used
     * (the rightmost {@code X-Forwarded-For} entry, else {@code X-Real-IP}
     * when no {@code X-Forwarded-For} arrived): the leftmost entry and a
     * passed-through {@code X-Real-IP} are whatever the client sent, and
     * rotating either would hide where the sign-ins come from.
     *
     * @param ctx Routing context
     * @return Client IP, or {@code null} when indeterminable
     */
    static String clientIp(final RoutingContext ctx) {
        final io.vertx.core.http.HttpServerRequest req = ctx.request();
        final io.vertx.core.net.SocketAddress remote = req.remoteAddress();
        return new com.auto1.pantera.api.ClientIpResolver(
            com.auto1.pantera.http.headers.ClientBaseUrlSettingsLoader.activeSupplier()
                .get().trustForwardedHeaders()
        ).proxyRecorded(
            remote == null ? null : remote.host(),
            req.getHeader("X-Forwarded-For"),
            req.getHeader("X-Real-IP")
        );
    }

    /**
     * A sign-in through an identity provider's button by a user who is
     * locked after failed logins.
     *
     * @since 2.2.15
     */
    static final class LockedAccount extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * Ctor.
         *
         * @param username The locked user
         */
        LockedAccount(final String username) {
            super("User '" + username + "' is locked after failed logins");
        }
    }
}

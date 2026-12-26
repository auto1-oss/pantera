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
package com.auto1.pantera.auth;

import com.auth0.jwt.JWT;
import com.auth0.jwt.JWTVerifier;
import com.auth0.jwt.algorithms.Algorithm;
import com.auth0.jwt.exceptions.JWTVerificationException;
import com.auth0.jwt.interfaces.DecodedJWT;
import com.auto1.pantera.api.AuthTokenRest;
import com.auto1.pantera.auth.failedlogins.FailedLogins;
import com.auto1.pantera.db.dao.UserTokenDao;
import com.auto1.pantera.auth.signin.RejectedKey;
import com.auto1.pantera.auth.signin.SignInFailures;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.auth.LoginSource;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.auth.AuthRefusal;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.auth.PasswordCheck;
import com.auto1.pantera.http.auth.TokenAuthentication;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.trace.TraceContextExecutor;
import java.security.interfaces.RSAPublicKey;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ForkJoinPool;
import org.slf4j.MDC;

/**
 * Unified JWT authentication handler for both HTTP ports.
 * Verifies RS256-signed tokens, routes validation by token type, and
 * enforces revocation via the blocklist (access tokens) or DB JTI check
 * (refresh and API tokens).
 * @since 2.1.0
 */
public final class UnifiedJwtAuthHandler implements TokenAuthentication {

    /**
     * Auth0 JWT verifier configured with the RS256 public key and required claims.
     */
    private final JWTVerifier verifier;

    /**
     * DAO for JTI persistence/lookup. Null disables DB-backed validation.
     */
    private final UserTokenDao tokenDao;

    /**
     * In-memory / Valkey revocation blocklist. Null disables blocklist checks.
     */
    private final RevocationBlocklist blocklist;

    /**
     * Per-request enabled-state gate. Never null — defaults to
     * {@link UserEnabledCheck#ALWAYS_ENABLED} when not supplied.
     */
    private final UserEnabledCheck enabledCheck;

    /**
     * Sign-in failures report for rejected API keys, null when none is
     * kept.
     */
    private final SignInFailures report;

    /**
     * Failed logins, which count a rejected API key of its owner when the
     * policy says so; null when none are counted.
     */
    private final FailedLogins logins;

    /**
     * Ctor.
     * @param publicKey RSA public key used for RS256 verification
     * @param tokenDao DAO for JTI validation; {@code null} disables JTI enforcement
     * @param blocklist Revocation blocklist; {@code null} disables revocation checks
     */
    public UnifiedJwtAuthHandler(
        final RSAPublicKey publicKey,
        final UserTokenDao tokenDao,
        final RevocationBlocklist blocklist
    ) {
        this(publicKey, tokenDao, blocklist, UserEnabledCheck.ALWAYS_ENABLED);
    }

    /**
     * Ctor with explicit enabled-state gate.
     * @param publicKey RSA public key used for RS256 verification
     * @param tokenDao DAO for JTI validation; {@code null} disables JTI enforcement
     * @param blocklist Revocation blocklist; {@code null} disables revocation checks
     * @param enabledCheck Per-request check that the subject is still
     *     enabled. Pass {@link UserEnabledCheck#ALWAYS_ENABLED} to skip
     *     the check (not recommended in production).
     */
    public UnifiedJwtAuthHandler(
        final RSAPublicKey publicKey,
        final UserTokenDao tokenDao,
        final RevocationBlocklist blocklist,
        final UserEnabledCheck enabledCheck
    ) {
        this(publicKey, tokenDao, blocklist, enabledCheck, null);
    }

    /**
     * Ctor.
     * @param publicKey RSA public key used for RS256 verification
     * @param tokenDao DAO for token JTI validation (nullable for tests)
     * @param blocklist Revocation blocklist (nullable)
     * @param enabledCheck Per-request enabled-state gate
     * @param report Sign-in failures report for rejected API keys (nullable)
     */
    public UnifiedJwtAuthHandler(
        final RSAPublicKey publicKey,
        final UserTokenDao tokenDao,
        final RevocationBlocklist blocklist,
        final UserEnabledCheck enabledCheck,
        final SignInFailures report
    ) {
        this(publicKey, tokenDao, blocklist, enabledCheck, report, null);
    }

    /**
     * Ctor.
     * @param publicKey RSA public key used for RS256 verification
     * @param tokenDao DAO for token JTI validation (nullable for tests)
     * @param blocklist Revocation blocklist (nullable)
     * @param enabledCheck Per-request enabled-state gate
     * @param report Sign-in failures report for rejected API keys (nullable)
     * @param logins Failed logins, which count a rejected API key of its
     *  owner when the policy says so (nullable)
     */
    public UnifiedJwtAuthHandler(
        final RSAPublicKey publicKey,
        final UserTokenDao tokenDao,
        final RevocationBlocklist blocklist,
        final UserEnabledCheck enabledCheck,
        final SignInFailures report,
        final FailedLogins logins
    ) {
        this.report = report;
        this.logins = logins;
        this.verifier = JWT.require(Algorithm.RSA256(publicKey))
            .withClaimPresence(AuthTokenRest.JTI)
            .withClaimPresence(AuthTokenRest.TYPE)
            .withClaimPresence(AuthTokenRest.SUB)
            .withClaimPresence(AuthTokenRest.CONTEXT)
            .build();
        this.tokenDao = tokenDao;
        this.blocklist = blocklist;
        this.enabledCheck = enabledCheck != null
            ? enabledCheck : UserEnabledCheck.ALWAYS_ENABLED;
    }

    /**
     * A fully validated token: the principal plus the verified purpose
     * claim and JTI. Since 2.2.9 the {@code type} survives validation so the
     * management-API filter can enforce token-type scope (a REFRESH token
     * is not a Bearer credential for ordinary routes) and the refresh
     * endpoint can rotate the exact JTI that was presented
     * (SecOps jwt-token-confusion).
     *
     * @param user Authenticated principal
     * @param type Verified token purpose
     * @param jti Verified token id
     */
    public record ValidatedToken(AuthUser user, TokenType type, String jti) {
    }

    @Override
    public CompletionStage<Optional<AuthUser>> user(final String token) {
        // Repository credential (Bearer, or a JWT as the Basic password): a
        // REFRESH token is only for minting access tokens on /auth/refresh
        // and never authenticates a repository request (B46).
        return this.validatedAsync(token)
            .thenApply(opt -> opt.filter(valid -> valid.type() != TokenType.REFRESH)
                .map(ValidatedToken::user));
    }

    @Override
    public CompletionStage<PasswordCheck.Outcome> check(final String token) {
        return this.checked(
            token,
            new LoginSource(UserEnabledCheck.requestAddress(), "", LoginSource.REPOSITORY)
        );
    }

    @Override
    public CompletionStage<PasswordCheck.Outcome> check(
        final String token, final Headers request
    ) {
        // The request names its client address, or has none: a lock is
        // checked for that address, and the lock of every address.
        return this.checked(token, new LoginSource(request));
    }

    /**
     * Why a token that was rejected is refused, when it is an API key: it
     * is noted in the sign-in failures report, and it is a failed login of
     * its owner by the rule of {@link FailedLogins#keyRejected}, as a key
     * sent as a password is. The client is told the key's reason, or that
     * its owner is locked. For a caller that validated the token itself
     * and got nothing.
     *
     * <p>Only a key this installation signed names its owner: a token that
     * proves no owner is a failed login of nobody.</p>
     *
     * @param token The rejected token
     * @param source Where the request came from
     * @return The refusal; empty for a token that is no API key, or when no
     *  report is kept
     */
    public Optional<AuthRefusal> rejected(final String token, final LoginSource source) {
        final Optional<RejectedKey> key;
        if (this.report == null) {
            key = Optional.empty();
        } else {
            key = this.report.rejected(token, "", source);
        }
        final Optional<AuthRefusal> res;
        if (this.logins != null && key.filter(RejectedKey::verified)
            .map(known -> this.logins.keyRejected(known.owner(), source))
            .orElse(false)) {
            // The lock is the answer; it was noted on this thread.
            res = AuthRefusal.take();
        } else {
            res = key.map(
                known -> new AuthRefusal(
                    known.reason(), RsStatus.UNAUTHORIZED, 0L, known.message()
                )
            );
        }
        return res;
    }

    private CompletionStage<PasswordCheck.Outcome> checked(
        final String token, final LoginSource source
    ) {
        // The refusal is noted on the thread that validates: it is read
        // there, and nothing of it stays on a shared thread.
        return CompletableFuture.supplyAsync(
            TraceContextExecutor.wrapSupplier(
                () -> {
                    AuthRefusal.take();
                    final Optional<AuthUser> user = this.validate(token, source.clientIp())
                        .filter(valid -> valid.type() != TokenType.REFRESH)
                        .map(ValidatedToken::user);
                    final Optional<AuthRefusal> refusal = AuthRefusal.take();
                    final PasswordCheck.Outcome outcome;
                    if (user.isPresent()) {
                        outcome = new PasswordCheck.Outcome(user, Optional.empty());
                    } else if (refusal.isPresent()) {
                        outcome = new PasswordCheck.Outcome(user, refusal);
                    } else {
                        // A rejected API key: the report learns whose it
                        // was, the client why it was rejected.
                        outcome = new PasswordCheck.Outcome(
                            user, this.rejected(token, source)
                        );
                    }
                    return outcome;
                }
            ),
            ForkJoinPool.commonPool()
        );
    }

    /**
     * Whether a token is one of a user locked at a client address: it
     * carries a valid signature of this installation, is not expired, and
     * its subject is locked there or at every address. For a caller that has
     * to tell "locked" from "invalid" after a failed validation; it passes
     * the address it validated with.
     *
     * @param token JWT string
     * @param address Client address of the request, null or empty when
     *  unknown
     * @return True for a token whose owner is locked there
     */
    public boolean ownerLocked(final String token, final String address) {
        boolean locked;
        try {
            final String sub = this.verifier.verify(token).getSubject();
            locked = sub != null && this.enabledCheck.isLocked(sub, address);
        } catch (final JWTVerificationException ex) {
            // Not a token of ours, or expired: it says nothing about a lock.
            locked = false;
        }
        return locked;
    }

    /**
     * Full validation returning the verified type and JTI alongside the
     * principal. Same signature / expiry / JTI-ownership / blocklist /
     * enabled checks as {@link #user(String)}. A lock is checked for the
     * client address of this thread ({@link UserEnabledCheck#requestAddress()}).
     *
     * @param token JWT string
     * @return Validated token, or empty when the token is not acceptable
     */
    public Optional<ValidatedToken> validated(final String token) {
        return this.validated(token, UserEnabledCheck.requestAddress());
    }

    /**
     * Full validation for a request from a client address: a lock of the
     * owner is checked for that address and for every address.
     *
     * @param token JWT string
     * @param address Client address of the request, null or empty when
     *  unknown
     * @return Validated token, or empty when the token is not acceptable
     */
    public Optional<ValidatedToken> validated(final String token, final String address) {
        final Optional<ValidatedToken> res = this.validate(token, address);
        // This caller reads no refusal: none may stay on its thread.
        AuthRefusal.take();
        return res;
    }

    /**
     * Asynchronous form of {@link #validated(String)}; the validation may
     * touch the DB (JTI lookup) so it never runs on the event loop. The
     * client address is taken on the calling thread.
     *
     * @param token JWT string
     * @return Future with the validated token, or empty
     */
    public CompletionStage<Optional<ValidatedToken>> validatedAsync(final String token) {
        return this.validatedAsync(token, UserEnabledCheck.requestAddress());
    }

    /**
     * Asynchronous form of {@link #validated(String, String)}.
     *
     * @param token JWT string
     * @param address Client address of the request, null or empty when
     *  unknown
     * @return Future with the validated token, or empty
     */
    public CompletionStage<Optional<ValidatedToken>> validatedAsync(
        final String token, final String address
    ) {
        // The shared pool's threads keep whatever context earlier work left
        // on them: the check runs under the caller's, so its records carry
        // the trace and the client address of this request.
        return CompletableFuture.supplyAsync(
            TraceContextExecutor.wrapSupplier(() -> this.validated(token, address)),
            ForkJoinPool.commonPool()
        );
    }

    /**
     * Decode and return the token type without full validation.
     * Returns {@code null} if the token is invalid or the type claim is unrecognised.
     * @param token JWT string
     * @return TokenType or {@code null}
     */
    public TokenType tokenType(final String token) {
        try {
            final DecodedJWT decoded = this.verifier.verify(token);
            return TokenType.fromClaim(decoded.getClaim(AuthTokenRest.TYPE).asString());
        } catch (final JWTVerificationException ex) {
            // EXPECTED: callers handle null as "not a JWT we can read";
            // every unauthenticated probe lands here, so logging would
            // flood the auth pipeline with non-actionable noise.
            return null;
        }
    }

    /**
     * Token issue time at the best precision it carries: the millisecond
     * {@code iat_ms} claim Pantera stamps since 2.2.9, else the one-second
     * JWT {@code iat} (B45).
     * @param decoded Verified token
     * @return Issue time, or {@code null} when the token has neither claim
     */
    private static java.time.Instant issuedAt(final DecodedJWT decoded) {
        final Long millis = decoded.getClaim(AuthTokenRest.IAT_MS).asLong();
        if (millis != null) {
            return java.time.Instant.ofEpochMilli(millis);
        }
        return decoded.getIssuedAtAsInstant();
    }

    /**
     * Perform full token validation: signature, expiry, required claims, and
     * type-specific revocation/DB checks.
     * @param token JWT string
     * @param address Client address of the request, null or empty when unknown
     * @return Validated token if acceptable, empty otherwise
     */
    private Optional<ValidatedToken> validate(final String token, final String address) {
        // The owner of a token is known only once it is verified. A user
        // name the thread's context still holds belongs to another request,
        // and the logger prefers the context to the name a record states:
        // without this a rejected token is recorded under that other user.
        final String prior = MDC.get(EcsMdc.USER_NAME);
        MDC.remove(EcsMdc.USER_NAME);
        try {
            return this.verified(token, address);
        } finally {
            if (prior != null) {
                MDC.put(EcsMdc.USER_NAME, prior);
            }
        }
    }

    /**
     * Verify a token: signature, expiry, required claims, and the
     * type-specific revocation and database checks.
     * @param token JWT string
     * @param address Client address of the request, null or empty when unknown
     * @return Validated token if acceptable, empty otherwise
     */
    private Optional<ValidatedToken> verified(final String token, final String address) {
        final DecodedJWT decoded;
        try {
            decoded = this.verifier.verify(token);
        } catch (final JWTVerificationException ex) {
            // EXPECTED: signature/expiry/claims failure — return empty
            // and the caller surfaces 401. Every unauthenticated request
            // would otherwise log, so we stay silent at this layer.
            return Optional.empty();
        }
        final String sub = decoded.getSubject();
        final String context = decoded.getClaim(AuthTokenRest.CONTEXT).asString();
        final String jti = decoded.getId();
        final TokenType type = TokenType.fromClaim(
            decoded.getClaim(AuthTokenRest.TYPE).asString()
        );
        if (sub == null || context == null || jti == null || type == null) {
            return Optional.empty();
        }
        switch (type) {
            case ACCESS:
                if (this.blocklist != null
                    && (this.blocklist.isRevokedJti(jti)
                        || this.blocklist.isRevokedUser(sub, UnifiedJwtAuthHandler.issuedAt(decoded)))) {
                    EcsLogger.info("com.auto1.pantera.auth")
                        .message("Access token rejected: blocklisted")
                        .eventCategory("authentication")
                        .eventAction("token_validate")
                        .eventOutcome("failure")
                        .field("user.name", sub)
                        .field("log.source", "application")
                        .log();
                    return Optional.empty();
                }
                break;
            case REFRESH:
            case API:
                if (this.tokenDao != null) {
                    try {
                        if (!this.tokenDao.isValidForUser(UUID.fromString(jti), sub)) {
                            EcsLogger.warn("com.auto1.pantera.auth")
                                .message("Token rejected: JTI not found or wrong user")
                                .eventCategory("authentication")
                                .eventAction("token_validate")
                                .eventOutcome("failure")
                                .field("user.name", sub)
                                .field("log.source", "application")
                                .log();
                            return Optional.empty();
                        }
                    } catch (final IllegalArgumentException ex) {
                        // EXPECTED: malformed JTI in token (not a UUID) —
                        // treat as invalid token, return empty.
                        return Optional.empty();
                    }
                }
                break;
            default:
                return Optional.empty();
        }
        // A locked user can use no credential where the lock holds: at the
        // address of the request, or at every address. The refusal says so:
        // the client is answered 403 "Account locked", not 401.
        if (this.enabledCheck.isLocked(sub, address)) {
            new AuthRefusal(
                "account_locked", RsStatus.FORBIDDEN, 0L, "Account locked"
            ).note();
            if (com.auto1.pantera.metrics.MicrometerMetrics.isInitialized()) {
                com.auto1.pantera.metrics.MicrometerMetrics.getInstance()
                    .recordLoginRefused("account_locked");
            }
            EcsLogger.warn("com.auto1.pantera.auth")
                .message("Token rejected: user is locked after failed logins")
                .eventCategory("authentication")
                .eventAction("token_validate")
                .eventOutcome("failure")
                .field("event.reason", "account_locked")
                .field("user.name", sub)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
        // Per-request enabled-state gate. If the subject has been
        // disabled in Pantera since the token was issued, reject here.
        // This is the only check that lets an admin revoke live
        // sessions and long-lived API tokens instantly: the token
        // itself is still valid on paper, but the check dismisses it.
        if (!this.enabledCheck.isEnabled(sub)) {
            EcsLogger.warn("com.auto1.pantera.auth")
                .message("Token rejected: user is disabled")
                .eventCategory("authentication")
                .eventAction("token_validate")
                .eventOutcome("failure")
                .field("user.name", sub)
                .field("log.source", "application")
                .log();
            return Optional.empty();
        }
        return Optional.of(new ValidatedToken(new AuthUser(sub, context), type, jti));
    }
}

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
package com.auto1.pantera.http.auth;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.WwwAuthenticate;
import com.auto1.pantera.http.log.EcsMdc;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.security.AnonymousAccessSlice;
import org.slf4j.MDC;

import java.util.ArrayList;
import java.util.stream.Collectors;
import java.util.concurrent.CompletableFuture;

/**
 * Slice with authorization.
 */
public final class AuthzSlice implements Slice {

    /**
     * Header for pantera login.
     */
    public static final String LOGIN_HDR = "pantera_login";

    /**
     * Origin.
     */
    private final Slice origin;

    /**
     * Authentication scheme.
     */
    private final AuthScheme auth;

    /**
     * Access control by permission.
     */
    private final OperationControl control;

    /**
     * @param origin Origin slice.
     * @param auth Authentication scheme.
     * @param control Access control by permission.
     */
    public AuthzSlice(Slice origin, AuthScheme auth, OperationControl control) {
        this.origin = origin;
        this.auth = auth;
        this.control = control;
    }

    @Override
    public CompletableFuture<Response> response(
        RequestLine line, Headers headers, Content body
    ) {
        return this.auth.authenticate(headers, line)
            .toCompletableFuture()
            .thenCompose(
                result -> this.respond(result, line, headers, body)
                    // B55: carry the verified principal back to the access log
                    // (replacing anything an origin put there).
                    .thenApply(resp -> new VerifiedPrincipal(resp).stamped(AuthzSlice.verified(result)))
        );
    }

    /**
     * Authorize the authenticated request and produce the response.
     * @param result Authentication result
     * @param line Request line
     * @param headers Request headers
     * @param body Request body
     * @return Response
     */
    private CompletableFuture<Response> respond(
        final AuthScheme.Result result, final RequestLine line,
        final Headers headers, final Content body
    ) {
        if (result.status() == AuthScheme.AuthStatus.AUTHENTICATED) {
            // Set MDC for downstream logging (cooldown, metrics, etc.)
            // This ensures Bearer/JWT authenticated users are tracked correctly
            final String userName = result.user().name();
            if (userName != null && !userName.isEmpty() && !result.user().isAnonymous()) {
                MDC.put(EcsMdc.USER_NAME, userName);
            }
            if (this.control.allowed(result.user())) {
                return this.origin.response(
                    line,
                    AuthzSlice.withLogin(headers, userName),
                    body
                );
            }
            // Drain (never materialise) the body: prevents the
            // Vert.x request leak without pre-allocating from the
            // attacker-declared Content-Length (resource-dos F31).
            return body.discard().thenApply(ignored ->
                ResponseBuilder.forbidden().build()
            );
        }
        if (result.status() == AuthScheme.AuthStatus.NO_CREDENTIALS) {
            if (AnonymousAccessSlice.granted(line, headers)) {
                // The repository's anonymous-access flag allowed this request
                // without credentials: serve it as anonymous.
                return this.origin.response(
                    line, AuthzSlice.withLogin(headers, AuthUser.ANONYMOUS.name()), body
                );
            }
            try {
                final String challenge = result.challenge();
                if (challenge != null && !challenge.isBlank()) {
                    return ResponseBuilder.unauthorized()
                        .header(new WwwAuthenticate(challenge))
                        .completedFuture();
                }
            } catch (final UnsupportedOperationException ex) {
                EcsLogger.debug("com.auto1.pantera.http.auth")
                    .message("Auth scheme does not provide challenge")
                    .error(ex)
                    .field("log.source", "application")
                    .log();
            }
            if (this.control.allowed(result.user())) {
                return this.origin.response(
                    line,
                    AuthzSlice.withLogin(headers, result.user().name()),
                    body
                );
            }
            // Drain (never materialise) — see the 403 path above.
            return body.discard().thenApply(ignored2 ->
                ResponseBuilder.forbidden().build()
            );
        }
        return new FailedLogin(result, headers).response();
    }

    /**
     * The verified (non-anonymous) principal of an authentication result.
     * @param result Authentication result
     * @return Username or {@code null}
     */
    private static String verified(final AuthScheme.Result result) {
        if (result.status() == AuthScheme.AuthStatus.AUTHENTICATED
            && !result.user().isAnonymous()) {
            return result.user().name();
        }
        return null;
    }

    /**
     * Request headers with {@code pantera_login} set to the authenticated
     * user. Any value the client sent under that name (in any letter case)
     * is dropped first: {@link com.auto1.pantera.http.headers.Login} reads
     * the first value, so an appended header would leave a client-chosen
     * principal in front of the real one.
     *
     * @param headers Request headers
     * @param user Authenticated user name
     * @return Headers carrying exactly one login header
     */
    private static Headers withLogin(final Headers headers, final String user) {
        return new Headers(
            headers.stream()
                .filter(hdr -> !AuthzSlice.LOGIN_HDR.equalsIgnoreCase(hdr.getKey()))
                .collect(Collectors.toCollection(ArrayList::new))
        ).add(AuthzSlice.LOGIN_HDR, user);
    }
}

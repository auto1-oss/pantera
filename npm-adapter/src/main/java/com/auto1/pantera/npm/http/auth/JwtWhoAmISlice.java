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
package com.auto1.pantera.npm.http.auth;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.auth.AuthUser;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqHeaders;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;

/**
 * NPM whoami slice that extracts username from validated JWT.
 * Requires authentication via CombinedAuthzSliceWrap which sets pantera_login header
 * after successful JWT validation.
 *
 * @since 1.2
 */
public final class JwtWhoAmISlice implements Slice {

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        // CRITICAL FIX: Consume request body to prevent Vert.x resource leak
        return body.asBytesFuture().thenApply(ignored -> {
            // Extract authenticated username from context header set by auth slices
            // The CombinedAuthzSliceWrap/BearerAuthzSlice adds "pantera_login" header
            // after JWT validation
            final String username = new RqHeaders(headers, "pantera_login").stream()
                .findFirst()
                .orElse(null);

            if (username == null || username.isEmpty()
                || AuthUser.ANONYMOUS.name().equals(username)) {
                // No login, or the "anonymous" identity of a repository that
                // allows anonymous reads: nobody is logged in.
                EcsLogger.warn("com.auto1.pantera.npm")
                    .message("NPM whoami called without a logged-in user")
                    .eventCategory("authentication")
                    .eventAction("whoami")
                    .eventOutcome("failure")
                    .field("log.source", "application")
                    .log();
                return ResponseBuilder.unauthorized()
                    .jsonBody("{\"error\": \"Authentication required\"}")
                    .build();
            }

            EcsLogger.debug("com.auto1.pantera.npm")
                .message("NPM whoami for user")
                .eventCategory("authentication")
                .eventAction("whoami")
                .field("user.name", username)
                .field("log.source", "application")
                .log();

            // Return username in npm whoami format
            return ResponseBuilder.ok()
                .jsonBody(
                    Json.createObjectBuilder()
                        .add("username", username)
                        .build()
                        .toString()
                )
                .build();
        });
    }
}

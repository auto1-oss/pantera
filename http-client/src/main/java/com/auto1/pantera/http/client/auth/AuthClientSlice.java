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
package com.auto1.pantera.http.client.auth;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.RemoteConfig;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.RsStatus;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Slice augmenting requests with authentication when needed.
 */
public final class AuthClientSlice implements Slice {

    public static AuthClientSlice withClientSlice(ClientSlices client, RemoteConfig cfg) {
        return new AuthClientSlice(
            client.from(cfg.uri().toString()),
            GenericAuthenticator.create(client, cfg.uri(), cfg.username(), cfg.pwd())
        );
    }

    public static AuthClientSlice withUriClientSlice(ClientSlices client, RemoteConfig cfg) {
        return new AuthClientSlice(
            new UriClientSlice(client, cfg.uri()),
            GenericAuthenticator.create(client, cfg.uri(), cfg.username(), cfg.pwd())
        );
    }

    /**
     * Origin slice.
     */
    private final Slice origin;

    /**
     * Authenticator.
     */
    private final Authenticator auth;

    /**
     * @param origin Origin slice.
     * @param auth Authenticator.
     */
    public AuthClientSlice(Slice origin, Authenticator auth) {
        this.origin = origin;
        this.auth = auth;
    }

    @Override
    public CompletableFuture<Response> response(RequestLine line, Headers headers, Content body) {
        return body.asBytesFuture()
            .thenApply(data -> {
                Content copyContent = new Content.From(Arrays.copyOf(data, data.length));
                return this.auth.authenticate(Headers.EMPTY)
                    .toCompletableFuture()
                    .thenCompose(
                        authFirst -> this.origin.response(
                                line, headers.copy().addAll(authFirst), copyContent
                            ).thenApply(
                                response -> {
                                    if (response.status() == RsStatus.UNAUTHORIZED) {
                                        return this.auth.authenticate(response.headers())
                                            .handle(
                                                (authSecond, error) -> {
                                                    if (error != null) {
                                                        // A token service that refuses the
                                                        // request (GCR, ghcr.io and DHI do for an
                                                        // image they do not have) leaves the
                                                        // upstream's own 401 as the answer, as an
                                                        // authenticator without credentials does.
                                                        return AuthClientSlice.denied(error)
                                                            ? CompletableFuture.completedFuture(response)
                                                            : CompletableFuture.<Response>failedFuture(error);
                                                    }
                                                    if (authSecond.isEmpty()) {
                                                        return CompletableFuture.completedFuture(response);
                                                    }
                                                    return this.origin.response(
                                                        line, headers.copy().addAll(authSecond), copyContent
                                                    );
                                                }
                                            )
                                            .thenCompose(Function.identity());
                                    }
                                    return CompletableFuture.completedFuture(response);
                                })
                            .thenCompose(Function.identity())
                    );
            }).thenCompose(Function.identity());
    }

    /**
     * Whether a failed authentication is the upstream's refusal to issue a
     * token ({@link UpstreamAuthDeniedException}, possibly wrapped by the
     * future that carried it).
     * @param error Failure
     * @return True if so
     */
    private static boolean denied(final Throwable error) {
        boolean res = false;
        for (Throwable cause = error; cause != null && !res; cause = cause.getCause()) {
            res = cause instanceof UpstreamAuthDeniedException;
        }
        return res;
    }
}

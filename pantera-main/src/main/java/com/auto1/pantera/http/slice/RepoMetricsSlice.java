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
package com.auto1.pantera.http.slice;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.metrics.MicrometerMetrics;
import io.reactivex.Flowable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Slice decorator that records repository-level HTTP metrics:
 * pantera_repo_requests_total and pantera_repo_request_duration_seconds,
 * tagged with repo_name and repo_type, and the downloads and uploads of the
 * repository with their bytes. A request a group sends to one of its members
 * ({@link EcsLoggingSlice#INTERNAL_ROUTING_HEADER}) is not counted, so a
 * repository's numbers are what clients asked of it.
 *
 * @since 1.0
 */
public final class RepoMetricsSlice implements Slice {

    /**
     * Origin slice.
     */
    private final Slice origin;

    /**
     * Repository name.
     */
    private final String repoName;

    /**
     * Repository type.
     */
    private final String repoType;

    /**
     * Ctor.
     *
     * @param origin Origin slice
     * @param repoName Repository name
     * @param repoType Repository type
     */
    public RepoMetricsSlice(final Slice origin, final String repoName, final String repoType) {
        this.origin = origin;
        this.repoName = repoName;
        this.repoType = repoType;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line,
        final Headers headers,
        final Content body
    ) {
        if (!headers.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty()) {
            return this.origin.response(line, headers, body);
        }
        final long startTime = System.currentTimeMillis();
        final String method = line.method().value();
        final String path = line.uri().getPath();
        final AtomicLong requestBytes = new AtomicLong(0);

        // Count the request body's bytes as they pass through; the buffers
        // reach the origin unchanged.
        final Content wrappedBody = new Content.From(
            body.size(),
            Flowable.fromPublisher(body)
                .doOnNext(buffer -> requestBytes.addAndGet(buffer.remaining()))
        );

        return this.origin.response(line, headers, wrappedBody)
            .thenApply(response -> {
                final long duration = System.currentTimeMillis() - startTime;
                final String statusCode = String.valueOf(response.status().code());

                if (!MicrometerMetrics.isInitialized()) {
                    return response;
                }
                MicrometerMetrics.getInstance().recordRepoRequest(
                    method,
                    statusCode,
                    duration,
                    this.repoName,
                    this.repoType
                );
                // A GET answered 302 is a presigned redirect
                // (ResponseBuilder.found()): a download whose bytes the
                // storage sends, so it counts without bytes.
                if ("GET".equals(method)
                    && response.status() == RsStatus.MOVED_TEMPORARILY) {
                    MicrometerMetrics.getInstance().recordDownload(
                        this.repoName, this.repoType, 0L
                    );
                    return response;
                }
                if (!isSuccessStatus(response.status())) {
                    return response;
                }

                // An upload is a write that was accepted with a body;
                // recordUpload counts it and its bytes (read from the body,
                // so a chunked upload and a Docker layer chunk count too).
                final long reqBytes = requestBytes.get();
                if (reqBytes > 0 && isUploadMethod(method) && !this.storesNothing(path)) {
                    MicrometerMetrics.getInstance().recordUpload(
                        this.repoName,
                        this.repoType,
                        reqBytes
                    );
                }
                if ("GET".equals(method)) {
                    return this.counted(response);
                }
                return response;
            });
    }

    /**
     * The answer to a GET, with a body that counts the download when it
     * ends: the bytes it carried, whether or not the answer had a length
     * (npm tarballs and upstream answers relayed on a cache miss have none).
     * A body broken off counts the bytes sent. A body without bytes is no
     * download. Only the body is wrapped, outside the repository's own
     * slices, so its date was already read.
     * @param response Answer of the repository
     * @return Same answer whose body counts the download
     */
    private Response counted(final Response response) {
        final AtomicLong sent = new AtomicLong(0);
        final AtomicBoolean recorded = new AtomicBoolean(false);
        return new Response(
            response.status(),
            response.headers(),
            new Content.From(
                response.body().size(),
                Flowable.fromPublisher(response.body())
                    .doOnNext(buffer -> sent.addAndGet(buffer.remaining()))
                    .doFinally(
                        () -> {
                            if (sent.get() > 0 && recorded.compareAndSet(false, true)
                                && MicrometerMetrics.isInitialized()) {
                                MicrometerMetrics.getInstance().recordDownload(
                                    this.repoName, this.repoType, sent.get()
                                );
                            }
                        }
                    )
            )
        );
    }

    /**
     * Whether an accepted write with a body stores no artifact: npm's
     * registry API (audit, sign-in, tokens, dist-tags, teams: everything
     * under {@code /-/} but a tarball) and its unpublish rewrite, the conda
     * sign-in and Conan's request for upload URLs.
     * @param path Request path
     * @return True if the write is no upload
     */
    private boolean storesNothing(final String path) {
        final boolean nothing;
        if (this.repoType.startsWith("npm")) {
            nothing = path.contains("/-rev/") || path.contains("/-/") && !path.endsWith(".tgz");
        } else if (this.repoType.startsWith("conda")) {
            nothing = path.endsWith("/authentications");
        } else if (this.repoType.startsWith("conan")) {
            nothing = path.endsWith("/upload_urls");
        } else {
            nothing = false;
        }
        return nothing;
    }

    /**
     * Check if HTTP method is an upload operation.
     * @param method HTTP method
     * @return True if upload method
     */
    private static boolean isUploadMethod(final String method) {
        return "PUT".equalsIgnoreCase(method) || "POST".equalsIgnoreCase(method)
            || "PATCH".equalsIgnoreCase(method);
    }

    /**
     * Check if status indicates successful response.
     * @param status Response status
     * @return True if 2xx status
     */
    private static boolean isSuccessStatus(final RsStatus status) {
        final int code = status.code();
        return code >= 200 && code < 300;
    }
}


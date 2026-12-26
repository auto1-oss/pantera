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
package com.auto1.pantera.terraform;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import hu.akarnokd.rxjava2.interop.SingleInterop;
import io.reactivex.Flowable;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.stream.Collectors;

/**
 * Hosts a provider or module file may be fetched from, and the fetch itself.
 *
 * <p>A URL is allowed when its host is one of the repository's
 * {@code download_hosts} (exact match, in lower case; an empty list allows
 * none), it carries no user info, and its scheme is {@code https}, or
 * {@code http} when the registry itself is reached over {@code http} (tests
 * and local registries). A fetch follows redirects itself, at most
 * {@value #MAX_HOPS}, and only while every hop is allowed: the HTTP client is
 * told not to follow them ({@link ClientSlices#NO_REDIRECTS}), so a registry
 * cannot reach a foreign host through a redirect of an allowed one.</p>
 *
 * @since 2.2.21
 */
public final class DownloadHosts {

    /**
     * Most redirects followed for one fetch.
     */
    public static final int MAX_HOPS = 5;

    /**
     * Redirect statuses followed.
     */
    private static final Set<Integer> REDIRECTS = Set.of(301, 302, 303, 307, 308);

    /**
     * HTTP clients.
     */
    private final ClientSlices clients;

    /**
     * Allowed hosts, lower case.
     */
    private final Set<String> hosts;

    /**
     * Whether {@code http} is allowed.
     */
    private final boolean plain;

    /**
     * Ctor.
     *
     * @param clients HTTP clients
     * @param hosts Allowed hosts
     * @param registry Registry base URL: {@code http} URLs are allowed only
     *  when it is {@code http} itself
     */
    public DownloadHosts(final ClientSlices clients, final Set<String> hosts, final URI registry) {
        this.clients = clients;
        this.hosts = hosts.stream()
            .map(host -> host.toLowerCase(Locale.ROOT))
            .collect(Collectors.toUnmodifiableSet());
        this.plain = "http".equalsIgnoreCase(registry.getScheme());
    }

    /**
     * Whether a URL may be fetched.
     *
     * @param url Absolute URL
     * @return True when its scheme and host are allowed
     */
    public boolean allowed(final URI url) {
        final String scheme = url.getScheme() == null
            ? "" : url.getScheme().toLowerCase(Locale.ROOT);
        final boolean secure = "https".equals(scheme) || this.plain && "http".equals(scheme);
        return secure && url.getRawUserInfo() == null && url.getHost() != null
            && this.hosts.contains(url.getHost().toLowerCase(Locale.ROOT));
    }

    /**
     * GET a URL, following redirects to allowed hosts only. A URL or a hop
     * that is not allowed fails the future with {@link NotAllowed} before it
     * is asked; so does a redirect beyond {@value #MAX_HOPS}.
     *
     * @param url Absolute URL
     * @return The answer of the last hop, any status; its body is the
     *  caller's to consume
     */
    public CompletableFuture<Response> get(final URI url) {
        return this.hop(url, 0, RqMethod.GET);
    }

    /**
     * HEAD a URL, following redirects to allowed hosts only, as
     * {@link #get(URI)} does.
     *
     * @param url Absolute URL
     * @return The answer of the last hop, any status; no body to read
     */
    public CompletableFuture<Response> head(final URI url) {
        return this.hop(url, 0, RqMethod.HEAD);
    }

    /**
     * Read a body of at most a number of bytes.
     *
     * @param body Body
     * @param limit Most bytes
     * @return Bytes; a larger body fails the future with {@link IOException}
     *  and is not read further
     */
    public static CompletableFuture<byte[]> read(final Content body, final int limit) {
        final CompletableFuture<byte[]> result;
        if (body.size().filter(size -> size > limit).isPresent()) {
            result = body.discard().handle(
                (none, err) -> {
                    throw new CompletionException(
                        new IOException("The file is larger than " + limit + " bytes")
                    );
                }
            );
        } else {
            result = Flowable.fromPublisher(body).collect(
                ByteArrayOutputStream::new,
                (out, buf) -> {
                    if (out.size() + buf.remaining() > limit) {
                        throw new IOException("The file is larger than " + limit + " bytes");
                    }
                    final byte[] bytes = new byte[buf.remaining()];
                    buf.get(bytes);
                    out.write(bytes, 0, bytes.length);
                }
            ).map(ByteArrayOutputStream::toByteArray)
                .to(SingleInterop.get()).toCompletableFuture();
        }
        return result;
    }

    /**
     * Ask one hop.
     *
     * @param url URL of the hop
     * @param hops Redirects followed so far
     * @param method Method
     * @return Answer
     */
    private CompletableFuture<Response> hop(
        final URI url, final int hops, final RqMethod method
    ) {
        if (!this.allowed(url)) {
            return CompletableFuture.failedFuture(
                new NotAllowed(url, "the host is not in download_hosts")
            );
        }
        return this.slice(url).response(
            DownloadHosts.line(url, method), Headers.from(ClientSlices.NO_REDIRECTS, "true"), Content.EMPTY
        ).thenCompose(
            res -> {
                final List<String> location = res.headers().values("Location");
                final CompletableFuture<Response> next;
                if (DownloadHosts.REDIRECTS.contains(res.status().code()) && !location.isEmpty()) {
                    next = res.body().discard().handle((none, err) -> null).thenCompose(
                        none -> this.redirect(url, location.get(0), hops, method)
                    );
                } else {
                    next = CompletableFuture.completedFuture(res);
                }
                return next;
            }
        );
    }

    /**
     * Follow a redirect.
     *
     * @param from URL that redirected
     * @param location Its {@code Location}
     * @param hops Redirects followed before this one
     * @param method Method
     * @return Answer of the next hop
     */
    private CompletableFuture<Response> redirect(
        final URI from, final String location, final int hops, final RqMethod method
    ) {
        CompletableFuture<Response> res;
        if (hops >= DownloadHosts.MAX_HOPS) {
            res = CompletableFuture.failedFuture(
                new NotAllowed(from, "more than " + DownloadHosts.MAX_HOPS + " redirects")
            );
        } else {
            try {
                res = this.hop(from.resolve(URI.create(location.trim())), hops + 1, method);
            } catch (final IllegalArgumentException err) {
                res = CompletableFuture.failedFuture(
                    new NotAllowed(from, "a redirect to a malformed location")
                );
            }
        }
        return res;
    }

    /**
     * Client of a URL's host.
     *
     * @param url Allowed URL
     * @return Slice
     */
    private Slice slice(final URI url) {
        final String host = url.getHost();
        final int port = url.getPort();
        final Slice res;
        if ("https".equalsIgnoreCase(url.getScheme())) {
            res = port > 0 ? this.clients.https(host, port) : this.clients.https(host);
        } else {
            res = port > 0 ? this.clients.http(host, port) : this.clients.http(host);
        }
        return res;
    }

    /**
     * Request line of a URL: its path and query as they are encoded.
     *
     * @param url URL
     * @param method Method
     * @return Request line
     */
    private static RequestLine line(final URI url, final RqMethod method) {
        final String path = url.getRawPath() == null || url.getRawPath().isEmpty()
            ? "/" : url.getRawPath();
        final String query = url.getRawQuery() == null ? "" : "?" + url.getRawQuery();
        return new RequestLine(method, URI.create(path + query), "HTTP/1.1");
    }

    /**
     * A URL or a redirect hop that may not be fetched.
     *
     * @since 2.2.21
     */
    public static final class NotAllowed extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * Host that was refused, for the log; never the whole URL, whose
         * query may carry a token.
         */
        private final String host;

        /**
         * Ctor.
         *
         * @param url URL refused, or the hop that led there
         * @param why Why it is refused
         */
        public NotAllowed(final URI url, final String why) {
            super("Download refused at host " + url.getHost() + ": " + why);
            this.host = String.valueOf(url.getHost());
        }

        /**
         * Host that was refused.
         *
         * @return Host
         */
        public String host() {
            return this.host;
        }
    }
}

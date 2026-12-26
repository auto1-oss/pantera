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
package com.auto1.pantera.security;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.Authorization;
import com.auto1.pantera.http.headers.Header;
import com.auto1.pantera.http.headers.WwwAuthenticate;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.LogSanitizer;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rq.RqMethod;
import com.auto1.pantera.http.rt.RtRule;
import com.auto1.pantera.http.slice.EcsLoggingSlice;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

/**
 * Decorator that enforces per-repo anonymous-access policy. T-S07 of
 * {@code analysis/plan/v2/IMPLEMENTATION.md}.
 *
 * <p>The decorator sits OUTSIDE the per-adapter authentication chain.
 * Behaviour:</p>
 *
 * <ul>
 *   <li>Requests that carry any {@code Authorization} header are passed
 *     through without a {@link #GRANT} — the downstream auth slice will
 *     validate the credentials and respond appropriately.</li>
 *   <li>A read without an {@code Authorization} header that a group hands
 *     its member (it carries {@link #GRANT} and
 *     {@link EcsLoggingSlice#INTERNAL_ROUTING_HEADER}) passes without this
 *     repository's policy: the group's {@code anonymous_read} decided.</li>
 *   <li>Requests that carry NO {@code Authorization} header hit the
 *     {@link Policy}:
 *     <ul>
 *       <li>If the request method is read-like
 *         ({@code GET/HEAD/OPTIONS}) and {@link Policy#anonymousRead()}
 *         is {@code false}, return {@code 401 Unauthorized} with a
 *         {@code WWW-Authenticate: Basic realm="pantera"} challenge so
 *         standard tooling (mvn, npm, pip, docker login) prompts for
 *         credentials.</li>
 *       <li>If the request method is write-like (anything else) and
 *         {@link Policy#anonymousWrite()} is {@code false}, same
 *         {@code 401 Unauthorized} treatment. {@code anonymous_write}
 *         covers uploads only: a {@code DELETE} without credentials always
 *         gets the {@code 401}.</li>
 *       <li>Otherwise, pass on with {@link #GRANT} set to this repository's
 *         name, so the authorization slices below serve the request as
 *         {@code anonymous} instead of challenging it. A request the
 *         repository never grants (the docker {@code /v2/} ping) is passed
 *         on without the grant, so the slice below asks for
 *         credentials.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * <p>The decorator never inspects credential VALUES — it only checks
 * for the header's presence. Real credential validation is the job of
 * the downstream auth slice (Basic, Bearer, JWT, ...). This keeps the
 * decorator stateless and dirt-cheap on the hot path.</p>
 *
 * <p>The 401 response body is empty per RFC 7235: the
 * {@code WWW-Authenticate} header carries every operational signal the
 * client needs. A textual body would just leak the policy decision in
 * an unhelpful way.</p>
 *
 * @since 2.2.0
 */
public final class AnonymousAccessSlice implements Slice {

    /**
     * Internal request header that lets a request without credentials be
     * served as {@code anonymous}: its value names the repository whose
     * anonymous-access flag allowed it. Only this slice sets it, on a
     * request without an {@code Authorization} header; the authorization
     * slices ({@code AuthzSlice}, {@code CombinedAuthzSlice}) honour it
     * through {@link #granted(RequestLine, Headers)} instead of answering
     * {@code 401}. It never covers a {@code DELETE}.
     * {@code EcsLoggingSlice} drops one a client sends.
     */
    public static final String GRANT = "X-Pantera-Anonymous";

    /**
     * Per-repo policy: whether anonymous (no Authorization header)
     * reads and writes are allowed.
     */
    public record Policy(boolean anonymousRead, boolean anonymousWrite) {

        /**
         * Locked-down policy — both anonymous reads and writes denied.
         * This is the system-wide default applied by
         * {@code RepositorySlices.anonymousPolicy} when neither YAML
         * key is set; an admin must explicitly opt in to either flag
         * via {@code anonymous_read: true} / {@code anonymous_write: true}.
         *
         * <p>Historically called {@code hostedDefault} — kept under
         * that name for source compatibility, but it now describes the
         * default for <em>every</em> repo type, not just hosted.
         *
         * @return Policy with both anon read + write disabled.
         */
        public static Policy hostedDefault() {
            return new Policy(false, false);
        }

        /**
         * Open-read-locked-write policy — typical opt-in shape for a
         * public OSS-mirror proxy where {@code mvn} / {@code npm} /
         * {@code curl} should work without credentials but uploads
         * are reserved for authenticated callers.
         *
         * <p>This is NOT the production default for proxy repos — the
         * production default is {@link #hostedDefault()} (deny-by-
         * default). An admin opts in to this policy by setting
         * {@code anonymous_read: true} in the per-repo YAML.
         *
         * @return Policy with anon read enabled, anon write disabled.
         */
        public static Policy proxyDefault() {
            return new Policy(true, false);
        }
    }

    /**
     * HTTP methods treated as "reads" for the purpose of
     * {@link Policy#anonymousRead()}. The set is the safe / idempotent
     * subset of RFC 7231 §4.2 — anything not in here defaults to write.
     */
    private static final Set<String> READ_METHODS = Set.of(
        RqMethod.GET.value(),
        RqMethod.HEAD.value(),
        RqMethod.OPTIONS.value()
    );

    /**
     * {@code WWW-Authenticate} challenge value. {@code Basic} is a
     * universal-tooling baseline — every package manager handles it
     * (mvn, npm, pip, gem, docker login, ...). Bearer / JWT routes
     * can override this via the downstream auth slice.
     */
    private static final String CHALLENGE = "Basic realm=\"pantera\"";

    /**
     * Wrapped slice.
     */
    private final Slice origin;

    /**
     * Per-repo anonymous-access policy.
     */
    private final Policy policy;

    /**
     * Repository name (logging only).
     */
    private final String repoName;

    /**
     * Requests that carry their own credentials in the request itself
     * (e.g. the {@code npm login} PUT, whose body holds the user name and
     * password) and are validated by the downstream slice. They are passed
     * through without an {@code Authorization} header, because they are how
     * a client without credentials obtains one.
     */
    private final RtRule selfAuthenticating;

    /**
     * Requests this repository never serves as {@code anonymous}, whatever
     * its flags. Where the flags allow them they are passed on without a
     * {@link #GRANT}, so the slice below answers them as it answers a request
     * without credentials.
     */
    private final RtRule ungranted;

    /**
     * Requests that read in meaning although their method is not a read
     * ({@code npm audit} posts its package list): they are checked against
     * the read policy and granted like a read.
     */
    private final RtRule readLike;

    /**
     * Construct an enforcement decorator.
     *
     * @param origin   Wrapped slice (typically the per-adapter slice).
     * @param policy   Per-repo policy.
     * @param repoName Repository name for log correlation.
     */
    public AnonymousAccessSlice(
        final Slice origin, final Policy policy, final String repoName
    ) {
        this(origin, policy, repoName, (line, headers) -> false);
    }

    /**
     * Construct an enforcement decorator with credential-bootstrap routes.
     *
     * @param origin   Wrapped slice (typically the per-adapter slice).
     * @param policy   Per-repo policy.
     * @param repoName Repository name for log correlation.
     * @param selfAuthenticating Requests that validate credentials carried
     *     in the request themselves and are passed through unchanged.
     */
    public AnonymousAccessSlice(
        final Slice origin, final Policy policy, final String repoName,
        final RtRule selfAuthenticating
    ) {
        this(origin, policy, repoName, selfAuthenticating, (line, headers) -> false);
    }

    /**
     * Construct an enforcement decorator with credential-bootstrap routes and
     * requests that are never granted.
     *
     * @param origin   Wrapped slice (typically the per-adapter slice).
     * @param policy   Per-repo policy.
     * @param repoName Repository name for log correlation.
     * @param selfAuthenticating Requests that validate credentials carried
     *     in the request themselves and are passed through unchanged.
     * @param ungranted Requests never served as {@code anonymous}, whatever
     *     the flags (the docker {@code /v2/} ping: its {@code 200} tells a
     *     client that it needs no credentials for anything).
     */
    public AnonymousAccessSlice(
        final Slice origin, final Policy policy, final String repoName,
        final RtRule selfAuthenticating, final RtRule ungranted
    ) {
        this(origin, policy, repoName, selfAuthenticating, ungranted, (line, headers) -> false);
    }

    /**
     * Construct an enforcement decorator with credential-bootstrap routes,
     * requests that are never granted and requests that read in meaning.
     *
     * @param origin   Wrapped slice (typically the per-adapter slice).
     * @param policy   Per-repo policy.
     * @param repoName Repository name for log correlation.
     * @param selfAuthenticating Requests that validate credentials carried
     *     in the request themselves and are passed through unchanged.
     * @param ungranted Requests never served as {@code anonymous}, whatever
     *     the flags.
     * @param readLike Requests treated as reads whatever their method (the
     *     {@code POST}s of {@code npm audit}); never a {@code DELETE}.
     */
    public AnonymousAccessSlice(
        final Slice origin, final Policy policy, final String repoName,
        final RtRule selfAuthenticating, final RtRule ungranted, final RtRule readLike
    ) {
        this.readLike = readLike;
        this.origin = origin;
        this.policy = policy;
        this.repoName = repoName;
        this.selfAuthenticating = selfAuthenticating;
        this.ungranted = ungranted;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        if (hasAuthorization(headers) || this.selfAuthenticating.apply(line, headers)) {
            // Credentials are checked below; they are never served as anonymous.
            final Headers checked;
            if (headers.find(AnonymousAccessSlice.GRANT).isEmpty()) {
                checked = headers;
            } else {
                checked = AnonymousAccessSlice.withoutGrant(headers);
            }
            return this.origin.response(line, checked, body);
        }
        final boolean isRead = isRead(line)
            || line.method() != RqMethod.DELETE && this.readLike.apply(line, headers);
        final boolean grantable = !this.ungranted.apply(line, headers);
        if (isRead && grantable && AnonymousAccessSlice.memberCallGrant(headers)) {
            // A group's read of its member: the group's flag decided.
            return this.origin.response(line, headers, body);
        }
        final String kind;
        final boolean allowed;
        if (isRead) {
            kind = "read";
            allowed = this.policy.anonymousRead();
        } else if (line.method() == RqMethod.DELETE) {
            // anonymous_write covers uploads: a delete needs credentials.
            kind = "delete";
            allowed = false;
        } else {
            kind = "write";
            allowed = this.policy.anonymousWrite();
        }
        if (allowed) {
            final Headers passed = AnonymousAccessSlice.withoutGrant(headers);
            if (grantable) {
                passed.add(AnonymousAccessSlice.GRANT, this.repoName);
            }
            return this.origin.response(line, passed, body);
        }
        EcsLogger.info("com.auto1.pantera.security")
            .message(
                "Rejecting anonymous " + kind
                    + ("delete".equals(kind) ? ": a delete needs credentials" : " on private repo")
            )
            .eventCategory("authentication")
            .eventAction("anonymous_reject")
            .eventOutcome("failure")
            .field("event.reason", "anonymous_" + kind + "_disabled")
            .field("http.request.method", line.method().value())
            .field("url.path", LogSanitizer.sanitizeUrl(line.uri().getPath()))
            .field("repository.name", this.repoName)
            .field("http.response.status_code", 401)
            .field("log.source", "http")
            .log();
        // Drain (never materialise) the body so Vert.x doesn't leak the
        // request publisher. asBytesFuture() here pre-allocated from the
        // attacker-declared Content-Length before the 401 was even written
        // (resource-dos F31, 2.2.9).
        return body.discard().thenApply(ignored ->
            ResponseBuilder.unauthorized()
                .header(new WwwAuthenticate(CHALLENGE))
                .build()
        );
    }

    /**
     * Whether a request without credentials may be served as
     * {@code anonymous}: it carries {@link #GRANT}, no {@code Authorization}
     * header, and is not a {@code DELETE}.
     *
     * @param line Request line
     * @param headers Request headers
     * @return True when the request is granted
     */
    public static boolean granted(final RequestLine line, final Headers headers) {
        return line.method() != RqMethod.DELETE
            && !headers.find(AnonymousAccessSlice.GRANT).isEmpty()
            && !hasAuthorization(headers);
    }

    /**
     * Whether the request is a group's call of its member that carries the
     * group's grant.
     *
     * @param headers Request headers
     * @return True for a granted member call
     */
    private static boolean memberCallGrant(final Headers headers) {
        return !headers.find(AnonymousAccessSlice.GRANT).isEmpty()
            && !headers.find(EcsLoggingSlice.INTERNAL_ROUTING_HEADER).isEmpty();
    }

    /**
     * The headers without {@link #GRANT} (compared ignoring case).
     *
     * @param headers Request headers
     * @return Mutable copy without the grant
     */
    private static Headers withoutGrant(final Headers headers) {
        return new Headers(
            headers.stream()
                .filter(hdr -> !AnonymousAccessSlice.GRANT.equalsIgnoreCase(hdr.getKey()))
                .collect(Collectors.toCollection(ArrayList::new))
        );
    }

    /**
     * @param headers Request headers.
     * @return {@code true} if any {@code Authorization} header is
     *     present, regardless of scheme or value.
     */
    private static boolean hasAuthorization(final Headers headers) {
        final String target = Authorization.NAME.toLowerCase(Locale.ROOT);
        for (final Header h : headers) {
            if (h.getKey().toLowerCase(Locale.ROOT).equals(target)) {
                return true;
            }
        }
        return false;
    }

    /**
     * @param line Request line.
     * @return {@code true} if the method is read-like (GET, HEAD, OPTIONS).
     */
    private static boolean isRead(final RequestLine line) {
        return READ_METHODS.contains(line.method().value());
    }
}

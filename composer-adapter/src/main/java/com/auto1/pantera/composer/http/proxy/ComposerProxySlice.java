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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.cache.Cache;
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.composer.Repository;
import com.auto1.pantera.composer.cooldown.ComposerPackageMetadataHandler;
import com.auto1.pantera.composer.cooldown.ComposerRootPackagesHandler;
import com.auto1.pantera.composer.ComposerBaseUrl;
import com.auto1.pantera.composer.http.PackageMetadataSlice;
import com.auto1.pantera.cooldown.api.CooldownInspector;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.RsStatus;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.client.auth.AuthClientSlice;
import com.auto1.pantera.http.client.auth.Authenticator;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rt.MethodRule;
import com.auto1.pantera.http.rt.RtRule;
import com.auto1.pantera.http.rt.RtRulePath;
import com.auto1.pantera.http.rt.SliceRoute;
import com.auto1.pantera.publishdate.PublishDateRegistries;
import com.auto1.pantera.publishdate.RegistryBackedInspector;
import com.auto1.pantera.scheduling.ProxyArtifactEvent;

import java.net.URI;
import java.util.Optional;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

/**
 * Composer proxy repository slice.
 *
 * <p>Dispatch order (cooldown-aware):</p>
 * <ol>
 *   <li>{@link ComposerRootPackagesHandler} for {@code /packages.json}
 *       and {@code /repo.json} — serves the proxy's own root, whose
 *       {@code metadata-url} points back at this proxy (the per-package
 *       files carry the versions), and audits the listing view.</li>
 *   <li>{@link ComposerPackageMetadataHandler} for
 *       {@code /p2/<vendor>/<pkg>.json} and
 *       {@code /packages/<vendor>/<pkg>.json} — filters blocked
 *       versions out of per-package metadata. This is where the
 *       {@code composerBundle} registered in {@code CooldownWiring}
 *       is actually consumed on the serve path.</li>
 *   <li>Fallback to the legacy {@link SliceRoute} that services
 *       archive downloads and non-metadata requests via
 *       {@link CachedProxySlice} / {@link ProxyDownloadSlice}.</li>
 * </ol>
 *
 * <p>Mirrors the handler-dispatch pattern established by
 * {@code GoListHandler} ({@code 1eb53ceb}), {@code PypiSimpleHandler}
 * ({@code 19bc60cb}) and {@code DockerTagsListHandler}
 * ({@code 6c5a30ef}).</p>
 */
public class ComposerProxySlice implements Slice {

    /**
     * Fallback slice-route for archive downloads and non-cooldown
     * metadata endpoints. Built once per instance so the per-request
     * dispatch path stays O(1).
     */
    private final Slice fallback;

    /**
     * Cooldown handler for {@code /packages.json} / {@code /repo.json}
     * root aggregation filtering. {@code null} when cooldown is
     * disabled (no-op service) — the dispatch check short-circuits.
     */
    private final ComposerRootPackagesHandler rootHandler;

    /**
     * Cooldown handler for per-package metadata filtering.
     */
    private final ComposerPackageMetadataHandler packageHandler;

    /**
     * Client-facing base the served links are rooted at, per request.
     */
    private final ComposerBaseUrl base;

    /**
     * New Composer proxy without cache. The served links are rooted at the
     * base resolved per request, as for a repository without {@code url:}.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param repo Repository
     * @param auth Authenticator
     */
    public ComposerProxySlice(
        final ClientSlices clients, final URI remote,
        final Repository repo, final Authenticator auth
    ) {
        this(clients, remote, repo, auth, Cache.NOP);
    }

    /**
     * New Composer proxy slice with cache. The served links are rooted at
     * the base resolved per request, as for a repository without
     * {@code url:}.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param repository Repository
     * @param auth Authenticator
     * @param cache Repository cache
     */
    public ComposerProxySlice(
        final ClientSlices clients,
        final URI remote,
        final Repository repository,
        final Authenticator auth,
        final Cache cache
    ) {
        this(clients, remote, repository, auth, cache, Optional.empty(), "composer", "php",
            com.auto1.pantera.cooldown.impl.NoopCooldownService.INSTANCE,
            new RegistryBackedInspector("composer", PublishDateRegistries.instance()),
            new ComposerBaseUrl(Optional.empty(), "composer"), remote.toString());
    }
    
    /**
     * Full constructor with cooldown support.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param repository Repository
     * @param auth Authenticator
     * @param cache Repository cache
     * @param events Proxy artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param baseUrl Base URL for this Pantera instance (for metadata URL rewriting)
     */
    public ComposerProxySlice(
        final ClientSlices clients,
        final URI remote,
        final Repository repository,
        final Authenticator auth,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final String baseUrl
    ) {
        this(clients, remote, repository, auth, cache, events, rname, rtype, cooldown, inspector, baseUrl, remote.toString());
    }

    /**
     * Full constructor with upstream URL for metrics.
     * @param clients HTTP clients
     * @param remote Remote URI
     * @param repository Repository
     * @param auth Authenticator
     * @param cache Repository cache
     * @param events Proxy artifact events queue
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param baseUrl Base URL for this Pantera instance (for metadata URL rewriting)
     * @param upstreamUrl Upstream URL for metrics
     */
    public ComposerProxySlice(
        final ClientSlices clients,
        final URI remote,
        final Repository repository,
        final Authenticator auth,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final String baseUrl,
        final String upstreamUrl
    ) {
        this(
            clients, remote, repository, auth, cache, events, rname, rtype, cooldown, inspector,
            new ComposerBaseUrl(Optional.of(baseUrl), rname), upstreamUrl
        );
    }

    /**
     * Primary ctor: the client-facing base of the served links is resolved
     * per request ({@link ComposerBaseUrl}), so {@code url:} is optional and
     * a proxy reached through a group emits links under the group.
     *
     * @param clients Client slices
     * @param remote Remote URI
     * @param repository Repository
     * @param auth Authenticator
     * @param cache Cache
     * @param events Proxy artifact events
     * @param rname Repository name
     * @param rtype Repository type
     * @param cooldown Cooldown service
     * @param inspector Cooldown inspector
     * @param base Client-facing base URL resolver
     * @param upstreamUrl Upstream URL
     * @checkstyle ParameterNumberCheck (15 lines)
     */
    public ComposerProxySlice(
        final ClientSlices clients,
        final URI remote,
        final Repository repository,
        final Authenticator auth,
        final Cache cache,
        final Optional<Queue<ProxyArtifactEvent>> events,
        final String rname,
        final String rtype,
        final CooldownService cooldown,
        final CooldownInspector inspector,
        final ComposerBaseUrl base,
        final String upstreamUrl
    ) {
        // Build the cache+rewrite slice once and share it between the
        // fallback SliceRoute (cooldown-off path) and the cooldown
        // handlers (cooldown-on path). The previous wiring built a
        // raw-remote slice for the handlers, which bypassed the metadata
        // cache AND the dist.url rewriter — so on the cooldown-enabled
        // path, /p2/<vendor>/<pkg>.json responses still pointed Composer
        // at the upstream (api.github.com / packagist) for archive
        // downloads, breaking the proxy. Sharing the slice keeps cache
        // + URL rewriting + primary-artifact integrity intact on both
        // paths, with per-version cooldown filtering layered on top.
        final CachedProxySlice cachedProxy = new CachedProxySlice(
            remote(clients, remote, auth),
            repository,
            cache,
            events,
            rname,
            base,
            upstreamUrl
        );
        // The proxy's own repository root. Composer fetches /packages.json
        // before anything else; the root only has to send the per-package
        // lookups (metadata-url) back to this proxy, whose p2 path is served
        // through the cache below, at the base resolved for the request. It
        // is never fetched through the metadata cache: /packages.json is not
        // a vendor/package name.
        final Slice root = (rline, rheaders, rbody) -> rbody.asBytesFuture().thenApply(
            ignored -> ResponseBuilder.ok()
                .varyHeader(base.vary(rheaders))
                .jsonBody(
                    String.format(
                        "{\"packages\":{},\"metadata-url\":\"%s/p2/%%package%%.json\"}",
                        base.resolve(rheaders)
                    )
                )
                .build()
        );
        this.fallback = new SliceRoute(
            new RtRulePath(
                new RtRule.All(
                    new RtRule.ByPath(PackageMetadataSlice.ALL_PACKAGES),
                    MethodRule.GET
                ),
                root
            ),
            new RtRulePath(
                new RtRule.All(
                    new RtRule.ByPath(PackageMetadataSlice.PACKAGE),
                    MethodRule.GET
                ),
                cachedProxy
            ),
            new RtRulePath(
                RtRule.FALLBACK,
                // Proxy all other requests (zip files, etc.) through to remote
                // A download whose version the stored list does not hold
                // fetches the list through the same cache as a list request
                new ProxyDownloadSlice(
                    remote(clients, remote, auth),
                    clients,
                    remote,
                    events,
                    rname,
                    rtype,
                    repository.storage(),
                    cooldown,
                    inspector,
                    cachedProxy
                )
            )
        );
        // Handlers are constructed UNCONDITIONALLY — including when the
        // cooldown service is the Noop instance. They are the only place
        // the per-request artifact_resolution audit record fires for
        // Composer metadata, and the taxonomy contract is that every
        // metadata listing view is audited whether filtering is configured
        // or not. With NoopCooldownService, evaluateWithKnownDate always
        // returns "allowed", so the handlers pass metadata through
        // unfiltered — behaviourally identical to the old
        // skip-handlers-when-noop gate, minus the audit blackout.
        //
        // Handlers fetch through the shared cache+rewrite slice
        // (rather than re-entering this dispatcher) — so metadata
        // is served from cache with dist.url already rewritten,
        // and the handler just layers per-version filtering on top.
        // Per-version release dates come from the packument's inline
        // {@code time} field (Composer always inlines them); the
        // CooldownInspector is therefore not threaded through the
        // handler path — the evaluator uses {@code
        // evaluateWithKnownDate} which skips inspector lookup
        // entirely. Mirrors the npm/PyPI packument-inline pattern
        // landed in {@code dbdde1736}.
        this.rootHandler = new ComposerRootPackagesHandler(
            root, cooldown, rtype, rname
        );
        this.packageHandler = new ComposerPackageMetadataHandler(
            cachedProxy, cooldown, rtype, rname
        );
        this.base = base;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        final String path = line.uri().getPath();
        final String user = new Login(headers).getValue();
        // Captured at entry from the request's X-Pantera-Ctx-* headers —
        // before any async hop, and never from MDC, which on a pooled
        // thread can hold another request's values — so the
        // AuditLogger.resolution() call downstream in the cooldown
        // handlers carries this request's trace.id / client.ip.
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext auditCtx = new AuditContext(headers);
        // Cooldown handlers run ahead of the legacy route so blocked
        // versions cannot leak through the root / per-package
        // metadata surfaces. Mirrors the Go / PyPI / Docker
        // dispatch pattern (1eb53ceb, 19bc60cb, 6c5a30ef).
        if (this.rootHandler != null && this.rootHandler.matches(path)) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Dispatching root packages request to cooldown root handler")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return body.asBytesFuture()
                .thenCompose(ignored -> this.rootHandler.handle(line, headers, user, auditCtx))
                .thenApply(resp -> ComposerProxySlice.varying(resp, this.base.vary(headers)));
        }
        if (this.packageHandler != null && this.packageHandler.matches(path)) {
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Dispatching per-package metadata to cooldown handler")
                .eventCategory("web")
                .eventAction("proxy_request")
                .field("url.path", path)
                .field("log.source", "application")
                .log();
            return body.asBytesFuture()
                .thenCompose(ignored -> this.packageHandler.handle(line, headers, user, auditCtx))
                .thenApply(resp -> ComposerProxySlice.varying(resp, this.base.vary(headers)));
        }
        return this.fallback.response(line, headers, body);
    }

    /**
     * The handlers rebuild the metadata they filter, so the Vary the cache
     * slice put on the upstream answer does not survive them: the served
     * body embeds the per-request base, the response must say so.
     *
     * @param resp Handler response
     * @param vary Vary value for this request, empty when nothing varies
     * @return Response carrying the Vary header when it matters
     */
    private static Response varying(final Response resp, final String vary) {
        final Response result;
        if (vary.isEmpty() || resp.status() != RsStatus.OK || !resp.headers().find("Vary").isEmpty()) {
            result = resp;
        } else {
            result = ResponseBuilder.from(resp.status())
                .headers(resp.headers())
                .varyHeader(vary)
                .body(resp.body())
                .build();
        }
        return result;
    }

    /**
     * Build client slice for target URI.
     * @param client Client slices
     * @param remote Remote URI
     * @param auth Authenticator
     * @return Client slice for target URI.
     */
    private static Slice remote(
        final ClientSlices client,
        final URI remote,
        final Authenticator auth
    ) {
        return new AuthClientSlice(new UriClientSlice(client, remote), auth);
    }
}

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
import com.auto1.pantera.asto.Storage;
import com.auto1.pantera.cooldown.api.CooldownService;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.client.ClientSlices;
import com.auto1.pantera.http.client.HttpClientSettings;
import com.auto1.pantera.http.client.UriClientSlice;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.http.rt.MethodRule;
import com.auto1.pantera.http.rt.RtRule;
import com.auto1.pantera.http.rt.RtRulePath;
import com.auto1.pantera.http.rt.SliceRoute;
import com.auto1.pantera.http.slice.HeadAsGetSlice;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Terraform and OpenTofu registry proxy: the routes of the registry
 * protocol under a repository. Every read route answers GET and HEAD; the
 * versions lists are served by {@link VersionsSlice}, the provider download
 * answer by {@link ProviderDownloadSlice}, the provider package files by
 * {@link ProviderPackageSlice}, the module download answer by
 * {@link ModuleDownloadSlice}, the module archives by
 * {@link ModuleArchiveSlice}; the releases route is a stub answering 404
 * until its task lands, and any other request is a 404 as well.
 *
 * @since 2.2.21
 */
public final class TerraformProxySlice extends Slice.Wrap {

    /**
     * Hosts a provider or module download may be fetched from, unless the
     * repository sets {@code download_hosts}.
     */
    public static final Set<String> DEFAULT_DOWNLOAD_HOSTS = Set.of(
        "releases.hashicorp.com", "github.com", "objects.githubusercontent.com",
        "release-assets.githubusercontent.com", "codeload.github.com"
    );

    /**
     * Added to the proxy timeout for how long the download that stores a
     * package may go unread: a client whose request was answered in time
     * starts reading at once.
     */
    static final Duration CLAIM_MARGIN = Duration.ofSeconds(10);

    /**
     * One path segment: never {@code .} or {@code ..}.
     */
    private static final String SEG = "(?!\\.{1,2}(?:/|$))[^/]+";

    /**
     * Provider versions list.
     */
    private static final String PROVIDER_VERSIONS = "/v1/providers/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/versions";

    /**
     * Provider download answer.
     */
    private static final String PROVIDER_DOWNLOAD =
        "/v1/providers/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/download/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG;

    /**
     * Provider package files.
     */
    private static final String PROVIDER_FILE = "/providers/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG;

    /**
     * Module versions list.
     */
    private static final String MODULE_VERSIONS = "/v1/modules/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/versions";

    /**
     * Module download answer.
     */
    private static final String MODULE_DOWNLOAD =
        "/v1/modules/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/download";

    /**
     * Module archive.
     */
    private static final String MODULE_ARCHIVE = "/modules/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "/" + TerraformProxySlice.SEG + "\\.tar\\.gz";

    /**
     * Signed releases, and the listings and index of the releases tree.
     */
    private static final String RELEASES = "/releases/.*";

    /**
     * Ctor with the default proxy timeout.
     *
     * @param clients HTTP clients
     * @param registry Upstream registry
     * @param storage Storage of the cache
     * @param rname Repository name
     * @param cooldown Cooldown service
     * @param keyring Trusted keys per scope
     * @param pins Pins of the package sums
     * @param downloadHosts Hosts a download may be fetched from
     * @param events Artifact events queue
     * @param window Cooldown window in force for the repository, zero when
     *  cooldown is off
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public TerraformProxySlice(
        final ClientSlices clients, final URI registry, final Storage storage,
        final String rname, final CooldownService cooldown, final ScopedKeyring keyring,
        final ShasumPins pins, final Set<String> downloadHosts,
        final Optional<Queue<ArtifactEvent>> events, final Supplier<Duration> window
    ) {
        this(
            clients, registry, storage, rname, cooldown, keyring, pins, downloadHosts, events,
            window, Duration.ofSeconds(HttpClientSettings.DEFAULT_PROXY_TIMEOUT)
        );
    }

    /**
     * Ctor.
     *
     * @param clients HTTP clients
     * @param registry Upstream registry
     * @param storage Storage of the cache
     * @param rname Repository name
     * @param cooldown Cooldown service
     * @param keyring Trusted keys per scope
     * @param pins Pins of the package sums
     * @param downloadHosts Hosts a download may be fetched from
     * @param events Artifact events queue
     * @param window Cooldown window in force for the repository, zero when
     *  cooldown is off
     * @param timeout Proxy timeout of the repository: how long a request may
     *  wait for the head of its answer
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    public TerraformProxySlice(
        final ClientSlices clients, final URI registry, final Storage storage,
        final String rname, final CooldownService cooldown, final ScopedKeyring keyring,
        final ShasumPins pins, final Set<String> downloadHosts,
        final Optional<Queue<ArtifactEvent>> events, final Supplier<Duration> window,
        final Duration timeout
    ) {
        this(
            new RegistryClient(
                new UriClientSlice(clients, registry), Clock.systemUTC(), registry
            ),
            new DownloadHosts(clients, downloadHosts, registry),
            new Wiring(
                storage, rname, cooldown, new ProviderTrust(keyring), pins, events,
                timeout.plus(TerraformProxySlice.CLAIM_MARGIN)
            ),
            window, String.valueOf(registry.getHost())
        );
    }

    /**
     * Ctor over a registry client.
     *
     * @param registry Registry client, built on the repository's own remote
     * @param hosts Hosts files may be fetched from
     * @param wiring What the handlers share
     * @param window Cooldown window in force
     * @param host Host of the registry, for the key scopes
     */
    private TerraformProxySlice(
        final RegistryClient registry, final DownloadHosts hosts, final Wiring wiring,
        final Supplier<Duration> window, final String host
    ) {
        this(
            registry, hosts, wiring, window,
            new ProviderShasums(
                registry, hosts, wiring.storage(), wiring.trust(), wiring.cooldown(), window,
                wiring.rname(), host
            )
        );
    }

    /**
     * Ctor over the checked sums, which the download answer and the package
     * files share.
     *
     * @param registry Registry client, built on the repository's own remote
     * @param hosts Hosts files may be fetched from
     * @param wiring What the handlers share
     * @param window Cooldown window in force
     * @param shasums Checked sums of the provider versions
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private TerraformProxySlice(
        final RegistryClient registry, final DownloadHosts hosts, final Wiring wiring,
        final Supplier<Duration> window, final ProviderShasums shasums
    ) {
        this(
            registry, hosts, wiring, window, shasums,
            new ModuleCooldown(
                registry, wiring.cooldown(), window, wiring.rname(), Clock.systemUTC()
            )
        );
    }

    /**
     * Ctor over the checked sums and the cooldown of module versions, which
     * the module download answer and the module archives share.
     *
     * @param registry Registry client, built on the repository's own remote
     * @param hosts Hosts files may be fetched from
     * @param wiring What the handlers share
     * @param window Cooldown window in force
     * @param shasums Checked sums of the provider versions
     * @param modules Cooldown of module versions
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private TerraformProxySlice(
        final RegistryClient registry, final DownloadHosts hosts, final Wiring wiring,
        final Supplier<Duration> window, final ProviderShasums shasums,
        final ModuleCooldown modules
    ) {
        super(
            TerraformProxySlice.routes(
                new Handlers(
                    new ProviderDownloadSlice(shasums, wiring.rname()),
                    new ProviderPackageSlice(
                        shasums, registry, hosts, wiring.storage(), wiring.pins(),
                        wiring.events(), wiring.rname(), wiring.claim()
                    ),
                    new VersionsSlice(
                        registry, wiring.cooldown(), wiring.rname(), VersionsSlice.Kind.PROVIDER,
                        window, Clock.systemUTC()
                    ),
                    new VersionsSlice(
                        registry, wiring.cooldown(), wiring.rname(), VersionsSlice.Kind.MODULE,
                        window, Clock.systemUTC()
                    ),
                    new ModuleDownloadSlice(registry, modules, wiring.rname()),
                    new ModuleArchiveSlice(
                        registry, modules, hosts, wiring.storage(), wiring.events(),
                        wiring.rname(), wiring.claim()
                    ),
                    TerraformProxySlice.stub()
                )
            )
        );
    }

    /**
     * Ctor with one handler for every route.
     *
     * @param handler Handler of the read routes
     */
    TerraformProxySlice(final Slice handler) {
        super(
            TerraformProxySlice.routes(
                new Handlers(handler, handler, handler, handler, handler, handler, handler)
            )
        );
    }

    /**
     * Handler of a route whose task has not landed: 404.
     *
     * @return Slice
     */
    private static Slice stub() {
        return (line, headers, body) -> TerraformProxySlice.notFound(headers);
    }

    private static Slice routes(final Handlers handlers) {
        final Slice pdownload = new HeadAsGetSlice(handlers.download());
        final Slice pfiles = new HeadAsGetSlice(handlers.files());
        final Slice pversions = new HeadAsGetSlice(handlers.providers());
        final Slice mversions = new HeadAsGetSlice(handlers.modules());
        final Slice mdownload = new HeadAsGetSlice(handlers.module());
        final Slice marchive = new HeadAsGetSlice(handlers.archive());
        final Slice releases = new HeadAsGetSlice(handlers.releases());
        final RtRule methods = new RtRule.Any(MethodRule.GET, MethodRule.HEAD);
        return new SliceRoute(
            // Later tasks build storage keys and upstream URLs from the path,
            // so a dot or empty segment (on the decoded path) is never routed.
            new RtRulePath(
                (line, headers) -> TerraformProxySlice.hasDotSegment(line.uri().getPath()),
                (line, headers, body) -> TerraformProxySlice.notFound(headers)
            ),
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_VERSIONS, pversions),
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_DOWNLOAD, pdownload),
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_FILE, pfiles),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_VERSIONS, mversions),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_DOWNLOAD, mdownload),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_ARCHIVE, marchive),
            TerraformProxySlice.path(methods, TerraformProxySlice.RELEASES, releases),
            new RtRulePath(
                RtRule.FALLBACK,
                (line, headers, body) -> TerraformProxySlice.notFound(headers)
            )
        );
    }

    /**
     * Whether a decoded path has an empty, {@code .} or {@code ..} segment.
     * A trailing slash (a listing) is not an empty segment.
     *
     * @param path Decoded path
     * @return True when it must not be routed
     */
    private static boolean hasDotSegment(final String path) {
        final String[] parts = path.split("/", -1);
        boolean found = false;
        for (int idx = 1; idx < parts.length; idx = idx + 1) {
            final String part = parts[idx];
            if (".".equals(part) || "..".equals(part)
                || part.isEmpty() && idx < parts.length - 1) {
                found = true;
                break;
            }
        }
        return found;
    }

    private static RtRulePath path(final RtRule methods, final String ptn, final Slice slice) {
        return new RtRulePath(new RtRule.All(methods, new RtRule.ByPath(ptn)), slice);
    }

    private static CompletableFuture<Response> notFound(final Headers headers) {
        RequestReasons.instance().note(headers, "not_found");
        return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
    }

    /**
     * The handlers of the routes.
     *
     * @param download Provider download answer
     * @param files Provider package files
     * @param providers Provider versions list
     * @param modules Module versions list
     * @param module Module download answer
     * @param archive Module archives
     * @param releases Signed releases
     * @since 2.2.21
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private record Handlers(
        Slice download, Slice files, Slice providers, Slice modules, Slice module,
        Slice archive, Slice releases
    ) {
    }

    /**
     * What the handlers of a repository share.
     *
     * @param storage Storage of the cache
     * @param rname Repository name
     * @param cooldown Cooldown service
     * @param trust Signature check against the keyring
     * @param pins Pins of the package sums
     * @param events Artifact events queue
     * @param claim How long the download that stores a package may go unread
     * @since 2.2.21
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    private record Wiring(
        Storage storage, String rname, CooldownService cooldown, ProviderTrust trust,
        ShasumPins pins, Optional<Queue<ArtifactEvent>> events, Duration claim
    ) {
    }
}

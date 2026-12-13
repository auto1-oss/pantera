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
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Terraform and OpenTofu registry proxy: the routes of the registry
 * protocol under a repository. Every read route answers GET and HEAD; the
 * handlers are stubs answering 404 until their tasks land, and any other
 * request is a 404 as well.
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
     * Provider versions list.
     */
    private static final String PROVIDER_VERSIONS = "/v1/providers/[^/]+/[^/]+/versions";

    /**
     * Provider download answer.
     */
    private static final String PROVIDER_DOWNLOAD =
        "/v1/providers/[^/]+/[^/]+/[^/]+/download/[^/]+/[^/]+";

    /**
     * Provider package files.
     */
    private static final String PROVIDER_FILE = "/providers/[^/]+/[^/]+/[^/]+/[^/]+";

    /**
     * Module versions list.
     */
    private static final String MODULE_VERSIONS = "/v1/modules/[^/]+/[^/]+/[^/]+/versions";

    /**
     * Module download answer.
     */
    private static final String MODULE_DOWNLOAD =
        "/v1/modules/[^/]+/[^/]+/[^/]+/[^/]+/download";

    /**
     * Module archive.
     */
    private static final String MODULE_ARCHIVE = "/modules/[^/]+/[^/]+/[^/]+/[^/]+\\.tar\\.gz";

    /**
     * Signed releases, and the listings and index of the releases tree.
     */
    private static final String RELEASES = "/releases/.*";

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
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    @SuppressWarnings("PMD.UnusedFormalParameter")
    public TerraformProxySlice(
        final ClientSlices clients, final URI registry, final Storage storage,
        final String rname, final CooldownService cooldown, final ScopedKeyring keyring,
        final ShasumPins pins, final Set<String> downloadHosts,
        final Optional<Queue<ArtifactEvent>> events
    ) {
        // The handlers use these once their tasks land; the signature is fixed now.
        this(TerraformProxySlice.stub());
    }

    /**
     * Ctor with one handler for every route.
     *
     * @param handler Handler of the read routes
     */
    TerraformProxySlice(final Slice handler) {
        super(TerraformProxySlice.routes(handler));
    }

    /**
     * Handler of a route whose task has not landed: 404.
     *
     * @return Slice
     */
    private static Slice stub() {
        return (line, headers, body) -> TerraformProxySlice.notFound(headers);
    }

    private static Slice routes(final Slice handler) {
        final Slice read = new HeadAsGetSlice(handler);
        final RtRule methods = new RtRule.Any(MethodRule.GET, MethodRule.HEAD);
        return new SliceRoute(
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_VERSIONS, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_DOWNLOAD, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.PROVIDER_FILE, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_VERSIONS, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_DOWNLOAD, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.MODULE_ARCHIVE, read),
            TerraformProxySlice.path(methods, TerraformProxySlice.RELEASES, read),
            new RtRulePath(
                RtRule.FALLBACK,
                (line, headers, body) -> TerraformProxySlice.notFound(headers)
            )
        );
    }

    private static RtRulePath path(final RtRule methods, final String ptn, final Slice slice) {
        return new RtRulePath(new RtRule.All(methods, new RtRule.ByPath(ptn)), slice);
    }

    private static CompletableFuture<Response> notFound(final Headers headers) {
        RequestReasons.instance().note(headers, "not_found");
        return CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
    }
}

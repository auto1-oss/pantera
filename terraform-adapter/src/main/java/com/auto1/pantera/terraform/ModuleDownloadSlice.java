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
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.cache.UpstreamMiss;
import com.auto1.pantera.http.log.EcsLogger;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.log.RequestReasons;
import com.auto1.pantera.http.rq.RequestLine;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;

/**
 * Module download answer,
 * {@code GET /v1/modules/{ns}/{name}/{provider}/{version}/download}.
 *
 * <p>Cooldown first ({@link ModuleCooldown}): a blocked version is 403 and
 * the registry is not asked where it is. While cooldown cannot check the
 * version, it is answered when its archive is stored (admitted earlier) and
 * refused (403 {@code cooldown_unavailable}) when it is not. Then the registry's download
 * answer: its location must be a GitHub repository at a ref
 * ({@link GitHubSource}; a relative location is resolved against the
 * registry's download URL first), else 502
 * {@code module_source_unsupported}. The answer points at this
 * repository's archive of the version,
 * {@code <base>/modules/{ns}/{name}/{provider}/{version}.tar.gz}, with the
 * source's {@code //<subdirectory>} kept: 204 with {@code X-Terraform-Get}
 * when the registry answered 204 (Terraform's registry), else 200 with
 * {@code {"location": ...}} (OpenTofu's). Nothing is fetched or stored.</p>
 *
 * @since 2.2.21
 */
public final class ModuleDownloadSlice implements Slice {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Logger name.
     */
    private static final String LOGGER = "com.auto1.pantera.terraform";

    /**
     * Reason: the module is not in a GitHub repository.
     */
    private static final String UNSUPPORTED = "module_source_unsupported";

    /**
     * Registry.
     */
    private final RegistryClient registry;

    /**
     * Cooldown of module versions.
     */
    private final ModuleCooldown gate;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Storage of the cache: where the module archives are.
     */
    private final Storage storage;

    /**
     * Ctor.
     *
     * @param registry Registry
     * @param gate Cooldown of module versions
     * @param storage Storage of the cache
     * @param rname Repository name
     */
    ModuleDownloadSlice(
        final RegistryClient registry, final ModuleCooldown gate, final Storage storage,
        final String rname
    ) {
        this.registry = registry;
        this.gate = gate;
        this.storage = storage;
        this.rname = rname;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext ctx = new AuditContext(headers);
        final Optional<ModuleCoordinates> found = ModuleCoordinates.download(line.uri().getPath());
        final CompletableFuture<Response> res;
        if (found.isPresent()) {
            final ModuleCoordinates module = found.get();
            res = this.gate.check(
                module, module.downloadPath(), headers,
                () -> this.storage.exists(module.key())
            ).thenCompose(
                verdict -> {
                    final CompletableFuture<Response> next;
                    if (verdict.refusal().isPresent()) {
                        if (verdict.cooled()) {
                            AuditLogger.resolution(
                                ctx, ModuleDownloadSlice.TYPE, this.rname, module.artifact(),
                                ModuleCooldown.user(headers), List.of(module.version())
                            );
                        }
                        next = CompletableFuture.completedFuture(verdict.refusal().get());
                    } else {
                        next = this.located(module, headers, ctx);
                    }
                    return next;
                }
            );
        } else {
            RequestReasons.instance().note(headers, "not_found");
            res = CompletableFuture.completedFuture(ResponseBuilder.notFound().build());
        }
        return res;
    }

    /**
     * Refusal of a module that is not in a GitHub repository, or whose
     * download answer has no location.
     *
     * @param rname Repository name
     * @param module Module version
     * @param source The location, resolved; empty when the registry gave
     *  none
     * @param headers Request headers
     * @return 502
     */
    static Response unsupported(
        final String rname, final ModuleCoordinates module, final Optional<String> source,
        final Headers headers
    ) {
        final String text;
        final String reason;
        if (source.isPresent()) {
            text = String.format(
                "%s %s comes from %s; this registry serves modules from GitHub repositories only",
                module.artifact(), module.version(), GitHubSource.named(source.get())
            );
            reason = ModuleDownloadSlice.UNSUPPORTED;
        } else {
            text = String.format(
                "The registry gives no location for %s %s", module.artifact(), module.version()
            );
            reason = "upstream_malformed";
        }
        EcsLogger.warn(ModuleDownloadSlice.LOGGER)
            .message(text)
            .eventCategory("web")
            .eventAction("proxy_request")
            .eventOutcome("failure")
            .field("event.reason", reason)
            .field("repository.name", rname)
            .field("package.name", module.artifact())
            .field("package.version", module.version())
            .requestContext(headers)
            .field("log.source", "application")
            .log();
        RequestReasons.instance().note(headers, reason);
        return ResponseBuilder.badGateway().jsonBody(ModuleCooldown.errors(text)).build();
    }

    /**
     * Ask the registry where the version is and answer.
     *
     * @param module Module version
     * @param headers Request headers
     * @param ctx Audit context
     * @return Answer
     */
    private CompletableFuture<Response> located(
        final ModuleCoordinates module, final Headers headers, final AuditContext ctx
    ) {
        return this.registry.moduleDownload(
            module.ns(), module.name(), module.provider(), module.version()
        ).thenApply(
            found -> {
                final Response res;
                final Optional<String> source = found.map(
                    loc -> GitHubSource.absolute(loc.location(), loc.request())
                );
                final Optional<GitHubSource> github = source.flatMap(GitHubSource::parse);
                if (github.isEmpty()) {
                    res = ModuleDownloadSlice.unsupported(this.rname, module, source, headers);
                } else {
                    AuditLogger.resolution(
                        ctx, ModuleDownloadSlice.TYPE, this.rname, module.artifact(),
                        ModuleCooldown.user(headers), null
                    );
                    final String link = ProviderDownloadSlice.base(headers) + "/"
                        + module.key().string()
                        + github.get().subdir().map(sub -> "//" + sub).orElse("");
                    if (found.get().noContent()) {
                        res = ResponseBuilder.noContent().header("X-Terraform-Get", link).build();
                    } else {
                        res = ResponseBuilder.ok().jsonBody(
                            Json.createObjectBuilder().add("location", link).build()
                        ).build();
                    }
                }
                return res;
            }
        ).exceptionally(
            err -> new UpstreamMiss(
                ModuleDownloadSlice.LOGGER, this.rname, module.downloadPath(), headers
            ).failed(err, "Module download answer")
        );
    }
}

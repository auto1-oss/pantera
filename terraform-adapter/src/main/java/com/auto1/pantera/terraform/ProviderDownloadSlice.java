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
import com.auto1.pantera.audit.AuditContext;
import com.auto1.pantera.audit.AuditLogger;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import com.auto1.pantera.http.Slice;
import com.auto1.pantera.http.headers.ClientBaseUrl;
import com.auto1.pantera.http.headers.Login;
import com.auto1.pantera.http.log.RequestContextHeaders;
import com.auto1.pantera.http.rq.RequestLine;
import com.auto1.pantera.scheduling.ArtifactEvent;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import javax.json.Json;
import javax.json.JsonArrayBuilder;
import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;

/**
 * Provider download answer,
 * {@code GET /v1/providers/{ns}/{type}/{version}/download/{os}/{arch}}.
 *
 * <p>The {@code SHA256SUMS} of the version is checked and stored first
 * ({@link ProviderShasums}: download hosts, cooldown, signature against our
 * keys). The answer is then the registry's JSON with every link pointing at
 * this repository ({@code <base>/providers/{ns}/{type}/{version}/...}) and
 * {@code signing_keys} replaced by the keys this repository trusts for the
 * namespace: a client checks the signature with our keys, never with the
 * ones the registry offered.</p>
 *
 * @since 2.2.21
 */
public final class ProviderDownloadSlice implements Slice {

    /**
     * Repository type.
     */
    private static final String TYPE = "terraform-proxy";

    /**
     * Checked sums.
     */
    private final ProviderShasums shasums;

    /**
     * Repository name.
     */
    private final String rname;

    /**
     * Ctor.
     *
     * @param shasums Checked sums
     * @param rname Repository name
     */
    public ProviderDownloadSlice(final ProviderShasums shasums, final String rname) {
        this.shasums = shasums;
        this.rname = rname;
    }

    @Override
    public CompletableFuture<Response> response(
        final RequestLine line, final Headers headers, final Content body
    ) {
        RequestContextHeaders.bindToMdc(headers);
        final AuditContext ctx = new AuditContext(headers);
        final String[] seg = line.uri().getPath().split("/");
        final String ns = seg[3];
        final String type = seg[4];
        final String version = seg[5];
        return this.shasums.ensure(ns, type, version, seg[7], seg[8], headers).thenApply(
            outcome -> {
                final Response res;
                final String artifact = (ns + "/" + type).toLowerCase(Locale.ROOT);
                if (outcome instanceof ShasumsOutcome.Ready ready) {
                    AuditLogger.resolution(
                        ctx, ProviderDownloadSlice.TYPE, this.rname, artifact,
                        ProviderDownloadSlice.user(headers), null
                    );
                    res = ResponseBuilder.ok()
                        .jsonBody(ProviderDownloadSlice.answer(ready, headers))
                        .build();
                } else {
                    final ShasumsOutcome.Refusal refusal = (ShasumsOutcome.Refusal) outcome;
                    if ("cooldown_active".equals(refusal.reason())) {
                        AuditLogger.resolution(
                            ctx, ProviderDownloadSlice.TYPE, this.rname, artifact,
                            ProviderDownloadSlice.user(headers), List.of(version)
                        );
                    }
                    res = refusal.response();
                }
                return res;
            }
        );
    }

    /**
     * The registry's answer, pointing at this repository and at our keys.
     *
     * @param ready Checked sums
     * @param headers Request headers
     * @return Answer
     */
    private static JsonObject answer(final ShasumsOutcome.Ready ready, final Headers headers) {
        final String base = ProviderDownloadSlice.base(headers);
        final String dir = ready.shasums().parent().orElseThrow().string();
        final JsonObjectBuilder out = Json.createObjectBuilder(ready.info().raw())
            .add(
                "download_url",
                String.format(
                    "%s/%s/%s", base, dir,
                    URLEncoder.encode(ready.info().filename(), StandardCharsets.UTF_8)
                        .replace("+", "%20")
                )
            )
            .add("shasums_url", base + "/" + ready.shasums().string())
            .add("shasum", ready.info().shasum());
        if (ready.signature().isPresent()) {
            out.add("shasums_signature_url", base + "/" + ready.signature().get().string());
        } else {
            out.remove("shasums_signature_url");
        }
        final JsonArrayBuilder keys = Json.createArrayBuilder();
        for (final ScopedKeyring.ScopedKey key : ready.signers()) {
            keys.add(
                Json.createObjectBuilder()
                    .add("key_id", key.keyIdHex())
                    .add("ascii_armor", key.armored())
            );
        }
        out.add("signing_keys", Json.createObjectBuilder().add("gpg_public_keys", keys));
        return out.build();
    }

    /**
     * Client-facing base URL of the repository.
     *
     * @param headers Request headers
     * @return Base without a trailing slash
     */
    private static String base(final Headers headers) {
        final ClientBaseUrl client = new ClientBaseUrl(headers);
        final String base = client.stamped().orElseGet(() -> client.absolute(""));
        return base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    }

    /**
     * Login of the request, {@code anonymous} without credentials.
     *
     * @param headers Request headers
     * @return User name
     */
    private static String user(final Headers headers) {
        final String login = new Login(headers).getValue();
        return ArtifactEvent.DEF_OWNER.equals(login) ? "anonymous" : login;
    }
}

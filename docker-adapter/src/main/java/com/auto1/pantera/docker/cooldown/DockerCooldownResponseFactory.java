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
package com.auto1.pantera.docker.cooldown;

import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.api.CooldownRequest;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.cooldown.response.CooldownVerdicts;
import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * Docker-specific cooldown 403 response factory.
 *
 * <p>Returns {@code application/json} body matching the Docker Registry v2 error format.</p>
 *
 * @since 2.2.0
 */
public final class DockerCooldownResponseFactory implements CooldownResponseFactory {

    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    @Override
    public Response forbidden(final CooldownBlock block) {
        final String until = ISO.format(
            block.blockedUntil().atOffset(ZoneOffset.UTC)
        );
        final long retryAfter = Math.max(
            1L,
            Duration.between(Instant.now(), block.blockedUntil()).getSeconds()
        );
        final String body = String.format(
            "{\"errors\":[{\"code\":\"DENIED\","
            + "\"message\":\"Tag in cooldown\","
            + "\"detail\":{\"blocked_until\":\"%s\"}}]}", until
        );
        return ResponseBuilder.forbidden()
            .header("Retry-After", String.valueOf(retryAfter))
            .header("X-Pantera-Cooldown", "blocked")
            .jsonBody(body)
            .build();
    }

    /**
     * The refusal of a manifest cooldown could not check and the proxy does
     * not hold, as a Registry v2 error the client prints: 403 {@code DENIED},
     * {@code X-Pantera-Cooldown: unavailable} and a short {@code Retry-After}.
     * Noted, logged and audited as {@link CooldownVerdicts#refused} does.
     *
     * @param request Cooldown request of the manifest
     * @param headers Headers of the client's request
     * @return Response
     */
    public static Response unavailable(final CooldownRequest request, final Headers headers) {
        CooldownVerdicts.refused(request, headers);
        return ResponseBuilder.forbidden()
            .header("Retry-After", String.valueOf(CooldownVerdicts.RETRY_AFTER))
            .header(CooldownResponseFactory.HEADER, CooldownVerdicts.UNAVAILABLE)
            .jsonBody(
                "{\"errors\":[{\"code\":\"DENIED\","
                    + "\"message\":\"Cooldown cannot check this manifest now and it is not"
                    + " cached; retry later\"}]}"
            )
            .build();
    }

    @Override
    public String repoType() {
        return "docker";
    }
}

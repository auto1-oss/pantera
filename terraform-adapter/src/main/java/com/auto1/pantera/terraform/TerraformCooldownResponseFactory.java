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

import com.auto1.pantera.cooldown.api.CooldownBlock;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.http.ResponseBuilder;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import javax.json.Json;

/**
 * terraform-proxy cooldown 403: the registry error document
 * {@code {"errors":["..."]}} that Terraform and OpenTofu print, with
 * {@code Retry-After} and the {@code X-Pantera-Cooldown} marker.
 *
 * @since 2.2.21
 */
public final class TerraformCooldownResponseFactory implements CooldownResponseFactory {

    /**
     * Timestamp format of the unblock time.
     */
    private static final DateTimeFormatter ISO = DateTimeFormatter.ISO_OFFSET_DATE_TIME;

    @Override
    public Response forbidden(final CooldownBlock block) {
        final String until = TerraformCooldownResponseFactory.ISO.format(
            block.blockedUntil().atOffset(ZoneOffset.UTC)
        );
        final long retryAfter = Math.max(
            1L, Duration.between(Instant.now(), block.blockedUntil()).getSeconds()
        );
        return ResponseBuilder.forbidden()
            .header("Retry-After", String.valueOf(retryAfter))
            .header(CooldownResponseFactory.HEADER, "blocked")
            .jsonBody(
                Json.createObjectBuilder().add(
                    "errors",
                    Json.createArrayBuilder().add(
                        String.format(
                            "%s %s blocked by cooldown until %s",
                            block.artifact(), block.version(), until
                        )
                    )
                ).build()
            )
            .build();
    }

    @Override
    public String repoType() {
        return "terraform-proxy";
    }
}

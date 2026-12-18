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
import com.auto1.pantera.cooldown.api.CooldownReason;
import com.auto1.pantera.cooldown.response.CooldownResponseFactory;
import com.auto1.pantera.http.Response;
import java.time.Instant;
import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link TerraformCooldownResponseFactory}.
 *
 * @since 2.2.21
 */
final class TerraformCooldownResponseFactoryTest {

    @Test
    void answersForbiddenWithJsonErrors() throws Exception {
        final Instant until = Instant.parse("2030-01-02T03:04:05Z");
        final Response res = new TerraformCooldownResponseFactory().forbidden(
            new CooldownBlock(
                "terraform-proxy", "tf", "hashicorp/aws", "5.1.0",
                CooldownReason.FRESH_RELEASE, Instant.now(), until, List.of()
            )
        );
        MatcherAssert.assertThat("status", res.status().code(), new IsEqual<>(403));
        MatcherAssert.assertThat(
            "marker",
            res.headers().values(CooldownResponseFactory.HEADER),
            new IsEqual<>(List.of("blocked"))
        );
        MatcherAssert.assertThat(
            "retry-after",
            res.headers().values("Retry-After").size(),
            new IsEqual<>(1)
        );
        MatcherAssert.assertThat(
            "body",
            new String(res.body().asBytesFuture().get()),
            new IsEqual<>(
                "{\"errors\":[\"hashicorp/aws 5.1.0 blocked by cooldown until 2030-01-02T03:04:05Z\"]}"
            )
        );
    }
}

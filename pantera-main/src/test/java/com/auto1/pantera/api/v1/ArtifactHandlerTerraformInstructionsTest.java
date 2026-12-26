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
package com.auto1.pantera.api.v1;

import java.util.List;
import org.hamcrest.MatcherAssert;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.Test;

/**
 * Pull instructions of terraform-proxy artifacts.
 *
 * @since 2.2.21
 */
final class ArtifactHandlerTerraformInstructionsTest {

    @Test
    void providerShowsRequiredProvidersBlock() {
        final List<String> res = ArtifactHandler.terraformInstructions(
            "tf-remote", "providers/hashicorp/aws/6.75.0"
        );
        MatcherAssert.assertThat(
            res.get(0),
            Matchers.allOf(
                Matchers.containsString("required_providers"),
                Matchers.containsString("source  = \"hashicorp/aws\""),
                Matchers.containsString("version = \"6.75.0\"")
            )
        );
        MatcherAssert.assertThat(
            "no storage-path download", res.stream().anyMatch(l -> l.startsWith("curl")),
            Matchers.is(false)
        );
    }

    @Test
    void moduleShowsModuleBlock() {
        final List<String> res = ArtifactHandler.terraformInstructions(
            "tf-remote", "modules/terraform-aws-modules/vpc/aws/5.1.0.tar.gz"
        );
        MatcherAssert.assertThat(
            res.get(0),
            Matchers.allOf(
                Matchers.containsString("module \"vpc\""),
                Matchers.containsString("source  = \"terraform-aws-modules/vpc/aws\""),
                Matchers.containsString("version = \"5.1.0\"")
            )
        );
        MatcherAssert.assertThat(
            res.stream().anyMatch(l -> l.startsWith("curl")), Matchers.is(false)
        );
    }

    @Test
    void releaseIsDownloaded() {
        MatcherAssert.assertThat(
            ArtifactHandler.terraformInstructions(
                "tf-remote", "releases/terraform/1.6.6/terraform_1.6.6_linux_amd64.zip"
            ),
            Matchers.contains(
                "curl -O <pantera-url>/tf-remote/releases/terraform/1.6.6/"
                    + "terraform_1.6.6_linux_amd64.zip"
            )
        );
    }
}

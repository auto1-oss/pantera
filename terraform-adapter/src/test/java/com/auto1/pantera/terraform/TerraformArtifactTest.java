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

import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link TerraformArtifact}.
 *
 * @since 2.2.21
 */
final class TerraformArtifactTest {

    @Test
    void providerInLowerCase() {
        MatcherAssert.assertThat(
            TerraformArtifact.provider("HashiCorp", "AWS"), new IsEqual<>("hashicorp/aws")
        );
    }

    @Test
    void moduleInLowerCase() {
        MatcherAssert.assertThat(
            TerraformArtifact.module("Terraform-AWS-Modules", "VPC", "AWS"),
            new IsEqual<>("terraform-aws-modules/vpc/aws")
        );
    }

    @Test
    void providerPackageName() {
        MatcherAssert.assertThat(
            TerraformArtifact.providerPackage("Demo", "1.0.0", "linux", "amd64"),
            new IsEqual<>("terraform-provider-demo_1.0.0_linux_amd64.zip")
        );
    }

    @Test
    void providerShasumsNames() {
        MatcherAssert.assertThat(
            "the sums",
            TerraformArtifact.providerShasums("Demo", "1.0.0-RC1"),
            new IsEqual<>("terraform-provider-demo_1.0.0-RC1_SHA256SUMS")
        );
        MatcherAssert.assertThat(
            "their signature",
            TerraformArtifact.providerSignature("Demo", "1.0.0-RC1"),
            new IsEqual<>("terraform-provider-demo_1.0.0-RC1_SHA256SUMS.sig")
        );
    }

    @Test
    void providerDirectoryInLowerCase() {
        MatcherAssert.assertThat(
            TerraformArtifact.providerDirectory("Example", "Demo", "1.0.0-RC1"),
            new IsEqual<>("providers/example/demo/1.0.0-RC1")
        );
    }
}

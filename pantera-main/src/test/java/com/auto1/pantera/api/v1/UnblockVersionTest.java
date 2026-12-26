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

import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Test for {@link UnblockVersion}: a file-proxy block is named by the file
 * since 2.2.21, and an unblock that names the version {@code latest}, as
 * documented before, still reaches it.
 *
 * @since 2.2.21
 */
final class UnblockVersionTest {

    @ParameterizedTest
    @CsvSource({
        "file-proxy,/tools/cli-1.0.tar.gz,latest,cli-1.0.tar.gz",
        "file-proxy,/tools/cli-1.0.tar.gz,cli-1.0.tar.gz,cli-1.0.tar.gz",
        "npm-proxy,lodash,latest,latest",
        "go-proxy,example.com/mod,v1.2.3,v1.2.3"
    })
    void namesTheStoredVersion(
        final String type, final String artifact, final String requested, final String expected
    ) {
        MatcherAssert.assertThat(
            new UnblockVersion(type, artifact, requested).value(), new IsEqual<>(expected)
        );
    }

    @ParameterizedTest
    @CsvSource({
        "file-proxy,/tools/cli-1.0.tar.gz,latest,cli-1.0.tar.gz|latest",
        "file-proxy,/tools/cli-1.0.tar.gz,cli-1.0.tar.gz,cli-1.0.tar.gz|latest",
        "npm-proxy,lodash,latest,latest",
        "go-proxy,example.com/mod,v1.2.3,v1.2.3"
    })
    void releasesTheBlockAndTheOldPlaceholder(
        final String type, final String artifact, final String requested, final String expected
    ) {
        // While 2.2.20 nodes still run, they block a file under "latest":
        // an unblock of a file-proxy file releases both rows.
        MatcherAssert.assertThat(
            new UnblockVersion(type, artifact, requested).values(),
            new IsEqual<>(java.util.List.of(expected.split("\\|")))
        );
    }
}

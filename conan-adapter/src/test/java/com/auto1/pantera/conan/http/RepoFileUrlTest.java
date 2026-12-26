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
package com.auto1.pantera.conan.http;

import com.auto1.pantera.http.Headers;
import com.auto1.pantera.http.headers.Header;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * A repository on its own port links its files on the address the client used, with
 * {@code http}: forwarded headers are not read there.
 *
 * @since 2.2.21
 */
final class RepoFileUrlTest {

    @Test
    void fileIsLinkedOnTheHostOfTheRequest() {
        MatcherAssert.assertThat(
            new RepoFileUrl(
                Headers.from(
                    new Header("Host", "reg.example.com:9300"),
                    new Header("X-Forwarded-Proto", "https")
                )
            ).of("zmqpp/4.2.0/_/_/0/export/conanfile.py"),
            new IsEqual<>("http://reg.example.com:9300/zmqpp/4.2.0/_/_/0/export/conanfile.py")
        );
    }
}

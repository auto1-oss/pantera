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

import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link InMemoryShasumPins}.
 *
 * @since 2.2.21
 */
final class InMemoryShasumPinsTest {

    @Test
    void pinsOnFirstUseAndReportsAChange() {
        final ShasumPins pins = new InMemoryShasumPins();
        MatcherAssert.assertThat(
            "newly pinned",
            pins.pinIfAbsent("s", "aws", "1.0.0", "linux_amd64", "aaa"),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "equal",
            pins.pinIfAbsent("s", "aws", "1.0.0", "linux_amd64", "aaa"),
            new IsEqual<>(Optional.empty())
        );
        MatcherAssert.assertThat(
            "differs: the pin is returned",
            pins.pinIfAbsent("s", "aws", "1.0.0", "linux_amd64", "bbb"),
            new IsEqual<>(Optional.of("aaa"))
        );
        MatcherAssert.assertThat(
            "another platform is another pin",
            pins.pinIfAbsent("s", "aws", "1.0.0", "darwin_arm64", "bbb"),
            new IsEqual<>(Optional.empty())
        );
    }
}

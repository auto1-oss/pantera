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
package com.auto1.pantera;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.hamcrest.core.IsNot;
import org.hamcrest.core.IsNull;
import org.junit.jupiter.api.Test;

/**
 * Tests for the file-descriptor meters and the low-limit check of {@link VertxMain}.
 *
 * @since 2.2.21
 */
final class ProcessMetersTest {

    @Test
    void bindsFileDescriptorMeters() {
        final MeterRegistry reg = new SimpleMeterRegistry();
        VertxMain.bindProcessMeters(reg);
        MatcherAssert.assertThat(
            "open",
            reg.find("process.files.open").gauge(),
            new IsNot<>(new IsNull<>())
        );
        MatcherAssert.assertThat(
            "max",
            reg.find("process.files.max").gauge(),
            new IsNot<>(new IsNull<>())
        );
    }

    @Test
    void lowLimitIsBelow65536() {
        MatcherAssert.assertThat(
            "12000",
            VertxMain.fileLimitLow(12_000L),
            new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "1048576",
            VertxMain.fileLimitLow(1_048_576L),
            new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "unknown",
            VertxMain.fileLimitLow(-1L),
            new IsEqual<>(false)
        );
    }
}

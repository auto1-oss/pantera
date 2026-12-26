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
package com.auto1.pantera.npm.misc;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Collectors;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * Test for {@link PackumentDecision#select(String)}: the version an npm
 * client installs for a range.
 *
 * @since 2.2.21
 */
final class PackumentDecisionSelectTest {

    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = {
            "1.0.0,1.2.0,2.0.0;2.0.0;^1.0.0;1.2.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;~1.0.0;1.0.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;1.x;1.2.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;1.0.0 - 1.1.0;1.0.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;^1 || ^2;2.0.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;>=1.0.0 <2.0.0;1.2.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;1.0.0;1.0.0",
            "1.0.0,1.5.0,2.0.0;1.5.0;>=1;1.5.0",
            "1.0.0,1.5.0,2.0.0;1.5.0;^2;2.0.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;*;2.0.0",
            "1.0.0,1.2.0,2.0.0;2.0.0;latest;2.0.0",
            "1.0.0,1.1.0-beta.1;1.0.0;^1;1.0.0",
            "0.9.0,1.0.0,1.1.0-beta.1;0.9.0;^1;1.0.0",
            "1.0.0,1.1.0-beta.1;1.0.0;^1.1.0-beta;1.1.0-beta.1",
            "1.0.0,2.0.0-rc.1;1.0.0;next;2.0.0-rc.1"
        }
    )
    void selectsTheVersionAClientInstalls(
        final String versions, final String latest, final String range, final String expected
    ) {
        MatcherAssert.assertThat(
            PackumentDecisionSelectTest.decision(versions, latest).select(range),
            new IsEqual<>(Optional.of(expected))
        );
    }

    @ParameterizedTest
    @CsvSource(
        delimiter = ';',
        value = {
            "1.0.0,1.2.0;^9",
            "1.0.0,1.2.0;not a range!!",
            "1.0.0,1.2.0;missing-tag"
        }
    )
    void selectsNothingWhenNoVersionSatisfies(final String versions, final String range) {
        MatcherAssert.assertThat(
            PackumentDecisionSelectTest.decision(versions, "1.2.0").select(range),
            new IsEqual<>(Optional.empty())
        );
    }

    private static PackumentDecision decision(final String versions, final String latest) {
        final String stubs = Arrays.stream(versions.split(","))
            .map(version -> "\"" + version + "\":{}")
            .collect(Collectors.joining(","));
        return new PackumentDecision(
            (
                "{\"name\":\"p\",\"dist-tags\":{\"latest\":\"" + latest
                    + "\",\"next\":\"2.0.0-rc.1\"},\"versions\":{" + stubs + "}}"
            ).getBytes(StandardCharsets.UTF_8)
        );
    }
}

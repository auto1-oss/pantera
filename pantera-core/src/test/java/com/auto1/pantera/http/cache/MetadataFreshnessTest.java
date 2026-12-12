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
package com.auto1.pantera.http.cache;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.Assertions;

/**
 * Tests for {@link MetadataFreshness}: which paths are metadata and when a
 * stored copy of one is stale.
 *
 * @since 2.2.21
 */
final class MetadataFreshnessTest {

    /**
     * The default rule: every {@code index.json}, two hours.
     */
    private static final MetadataFreshness RULE = new MetadataFreshness(
        List.of("**/index.json"), Duration.ofHours(2)
    );

    @Test
    void globMatchesNestedIndexJson() {
        MatcherAssert.assertThat(
            RULE.isMetadata("terraform/1.6.2/index.json"), new IsEqual<>(true)
        );
    }

    @Test
    void doubleStarGlobMatchesRoot() {
        MatcherAssert.assertThat(
            "the root of the repository is matched as well",
            RULE.isMetadata("index.json"), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "a leading slash is not part of the repository-relative path",
            RULE.isMetadata("/a/b/index.json"), new IsEqual<>(true)
        );
    }

    @Test
    void nonMatchingPathIsContent() {
        MatcherAssert.assertThat(
            "another file name",
            RULE.isMetadata("terraform/1.6.2/terraform.zip"), new IsEqual<>(false)
        );
        MatcherAssert.assertThat(
            "a longer name that ends alike",
            RULE.isMetadata("a/myindex.json"), new IsEqual<>(false)
        );
    }

    @Test
    void olderThanMaxAgeIsStale() {
        final Instant now = Instant.parse("2026-12-13T12:00:00Z");
        MatcherAssert.assertThat(
            "older than the period",
            RULE.stale(Optional.of(now.minus(Duration.ofHours(3))), now), new IsEqual<>(true)
        );
        MatcherAssert.assertThat(
            "younger than the period",
            RULE.stale(Optional.of(now.minus(Duration.ofMinutes(5))), now), new IsEqual<>(false)
        );
    }

    @Test
    void missingStoredTimeIsStale() {
        MatcherAssert.assertThat(
            RULE.stale(Optional.empty(), Instant.now()), new IsEqual<>(true)
        );
    }

    @Test
    void invalidGlobAndPeriodAreRefused() {
        final Executable glob = () -> new MetadataFreshness(
            List.of("a/[b"), Duration.ofHours(1)
        );
        final Executable blank = () -> new MetadataFreshness(
            List.of(" "), Duration.ofHours(1)
        );
        final Executable zero = () -> new MetadataFreshness(
            List.of("**/index.json"), Duration.ZERO
        );
        Assertions.assertThrows(IllegalArgumentException.class, glob, "unclosed bracket");
        Assertions.assertThrows(IllegalArgumentException.class, blank, "blank glob");
        Assertions.assertThrows(IllegalArgumentException.class, zero, "zero period");
        Assertions.assertThrows(
            IllegalArgumentException.class, () -> MetadataFreshness.parsePeriod("2 hours"),
            "not ISO-8601"
        );
    }

    @Test
    void hugePeriodDoesNotOverflow() {
        final MetadataFreshness huge = new MetadataFreshness(
            List.of("**/index.json"), MetadataFreshness.parsePeriod("P1000000000000D")
        );
        MatcherAssert.assertThat(
            "a period beyond the end of time is never reached",
            huge.stale(Optional.of(Instant.now().minus(Duration.ofDays(365))), Instant.now()),
            new IsEqual<>(false)
        );
    }

    @Test
    void periodParsesIso8601() {
        MatcherAssert.assertThat(
            MetadataFreshness.parsePeriod("PT2H"), new IsEqual<>(Duration.ofHours(2))
        );
    }

    @Test
    void registryFallsBackToDefaults() {
        FileProxyMetadataSettingsRegistry.uninstall();
        MatcherAssert.assertThat(
            "defaults before anything is installed",
            FileProxyMetadataSettingsRegistry.active(), new IsEqual<>(MetadataFreshness.defaults())
        );
        FileProxyMetadataSettingsRegistry.install(() -> RULE);
        MatcherAssert.assertThat(
            "the installed supplier is read",
            FileProxyMetadataSettingsRegistry.active(), new IsEqual<>(RULE)
        );
        FileProxyMetadataSettingsRegistry.uninstall();
    }
}

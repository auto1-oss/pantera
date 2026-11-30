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
package com.auto1.pantera.cooldown;

import com.auto1.pantera.cooldown.api.CooldownReason;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import org.hamcrest.MatcherAssert;
import org.hamcrest.core.IsEqual;
import org.junit.jupiter.api.Test;

/**
 * Test for {@link BlockUnderPolicy}.
 * @since 2.2.18
 */
final class BlockUnderPolicyTest {

    /**
     * The moment the blocks are looked at.
     */
    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");

    /**
     * Release date of the blocked version: one day before {@link #NOW}.
     */
    private static final Instant RELEASED = BlockUnderPolicyTest.NOW.minus(Duration.ofDays(1));

    @Test
    void activeBlockIsReleasedWhereCooldownIsOff() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
                false, Duration.ofDays(7)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.RELEASE)
        );
    }

    @Test
    void activeBlockWithoutReleaseDateIsReleasedWhereCooldownIsOff() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.ACTIVE, false, Duration.ofDays(7)),
                false, Duration.ofDays(7)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.RELEASE)
        );
    }

    @Test
    void activeBlockExpiresWhenTheNewWindowHasPassed() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
                true, Duration.ofHours(1)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.EXPIRE)
        );
    }

    @Test
    void activeBlockExpiresUnderAWindowOfZero() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
                true, Duration.ZERO
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.EXPIRE)
        );
    }

    @Test
    void activeBlockMovesWithAShorterWindowThatHasNotPassed() {
        final BlockUnderPolicy block = new BlockUnderPolicy(
            BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
            true, Duration.ofDays(3)
        );
        MatcherAssert.assertThat(
            "moves",
            block.verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.MOVE)
        );
        MatcherAssert.assertThat(
            "ends three days after the release",
            block.until(),
            new IsEqual<>(BlockUnderPolicyTest.RELEASED.plus(Duration.ofDays(3)))
        );
    }

    @Test
    void activeBlockMovesWithALongerWindow() {
        final BlockUnderPolicy block = new BlockUnderPolicy(
            BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
            true, Duration.ofDays(14)
        );
        MatcherAssert.assertThat(
            "moves",
            block.verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.MOVE)
        );
        MatcherAssert.assertThat(
            "ends fourteen days after the release",
            block.until(),
            new IsEqual<>(BlockUnderPolicyTest.RELEASED.plus(Duration.ofDays(14)))
        );
    }

    @Test
    void activeBlockStaysUnderTheWindowItWasMadeWith() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.ACTIVE, true, Duration.ofDays(7)),
                true, Duration.ofDays(7)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.KEEP)
        );
    }

    @Test
    void activeBlockWithoutReleaseDateKeepsItsStoredEnd() {
        final DbBlockRecord stored =
            BlockUnderPolicyTest.block(BlockStatus.ACTIVE, false, Duration.ofDays(7));
        final BlockUnderPolicy block = new BlockUnderPolicy(stored, true, Duration.ofDays(30));
        MatcherAssert.assertThat(
            "stays",
            block.verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.KEEP)
        );
        MatcherAssert.assertThat(
            "ends when it was stored to end",
            block.until(),
            new IsEqual<>(stored.blockedUntil())
        );
    }

    @Test
    void manualUnblockLastsAsLongAsALongerWindow() {
        final BlockUnderPolicy block = new BlockUnderPolicy(
            BlockUnderPolicyTest.block(BlockStatus.INACTIVE, true, Duration.ofDays(7)),
            true, Duration.ofDays(14)
        );
        MatcherAssert.assertThat(
            "moves",
            block.verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.MOVE)
        );
        MatcherAssert.assertThat(
            "is kept until fourteen days after the release",
            block.until(),
            new IsEqual<>(BlockUnderPolicyTest.RELEASED.plus(Duration.ofDays(14)))
        );
    }

    @Test
    void manualUnblockStaysWhereCooldownIsOff() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.INACTIVE, true, Duration.ofDays(7)),
                false, Duration.ofDays(7)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.KEEP)
        );
    }

    @Test
    void manualUnblockEndsWithAShorterWindow() {
        final BlockUnderPolicy block = new BlockUnderPolicy(
            BlockUnderPolicyTest.block(BlockStatus.INACTIVE, true, Duration.ofDays(7)),
            true, Duration.ofHours(1)
        );
        MatcherAssert.assertThat(
            "moves, it is not archived a second time",
            block.verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.MOVE)
        );
        MatcherAssert.assertThat(
            "is kept until one hour after the release",
            block.until(),
            new IsEqual<>(BlockUnderPolicyTest.RELEASED.plus(Duration.ofHours(1)))
        );
    }

    @Test
    void manualUnblockWithoutReleaseDateStays() {
        MatcherAssert.assertThat(
            new BlockUnderPolicy(
                BlockUnderPolicyTest.block(BlockStatus.INACTIVE, false, Duration.ofDays(7)),
                true, Duration.ofDays(14)
            ).verdict(BlockUnderPolicyTest.NOW),
            new IsEqual<>(BlockUnderPolicy.Verdict.KEEP)
        );
    }

    /**
     * A block of a version released one day before {@link #NOW}.
     *
     * @param status Status of the row
     * @param dated Whether the row knows the release date
     * @param window Window the row was made with
     * @return Block
     */
    private static DbBlockRecord block(
        final BlockStatus status, final boolean dated, final Duration window
    ) {
        return new DbBlockRecord(
            1L, "docker-proxy", "docker_hub", "library/node", "24-alpine",
            CooldownReason.FRESH_RELEASE, status, "system",
            BlockUnderPolicyTest.RELEASED.plus(Duration.ofMinutes(5)),
            BlockUnderPolicyTest.RELEASED.plus(window),
            Optional.empty(), Optional.empty(), Optional.empty(),
            dated ? Optional.of(BlockUnderPolicyTest.RELEASED) : Optional.empty()
        );
    }
}

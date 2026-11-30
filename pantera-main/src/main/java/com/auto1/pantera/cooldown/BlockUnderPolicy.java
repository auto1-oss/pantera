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

import java.time.Duration;
import java.time.Instant;

/**
 * What the cooldown settings in force make of one stored block.
 *
 * <p>A block is stored with the end the settings gave it when it was made.
 * When the settings change, the stored row has to follow: a block of a
 * repository whose cooldown is switched off no longer blocks, and a block
 * whose release date is known ends that date plus the window now in force.
 * A block stored without a release date cannot be recalculated and keeps
 * its stored end.</p>
 *
 * <p>A manually released block (kept {@code INACTIVE} until its end, so the
 * release survives the decision cache) is never released or expired a second
 * time; its end follows the window, so the release lasts exactly as long as
 * the version would be blocked.</p>
 *
 * @since 2.2.18
 */
final class BlockUnderPolicy {

    /**
     * The stored block.
     */
    private final DbBlockRecord block;

    /**
     * Whether cooldown is on for the block's repository and version.
     */
    private final boolean enabled;

    /**
     * Minimum allowed age that applies to the block.
     */
    private final Duration window;

    /**
     * Ctor.
     *
     * @param block The stored block
     * @param enabled Whether cooldown is on for the block's repository and version
     * @param window Minimum allowed age that applies to it
     */
    BlockUnderPolicy(final DbBlockRecord block, final boolean enabled, final Duration window) {
        this.block = block;
        this.enabled = enabled;
        this.window = window;
    }

    /**
     * What to do with the block.
     *
     * @param now The moment the block is looked at
     * @return Verdict
     */
    Verdict verdict(final Instant now) {
        final boolean active = this.block.status() == BlockStatus.ACTIVE;
        final boolean dated = this.block.releaseDate().isPresent();
        final Verdict verdict;
        if (active && !this.enabled) {
            verdict = Verdict.RELEASE;
        } else if (active && dated && !this.until().isAfter(now)) {
            verdict = Verdict.EXPIRE;
        } else if (this.enabled && dated && this.moves()) {
            verdict = Verdict.MOVE;
        } else {
            verdict = Verdict.KEEP;
        }
        return verdict;
    }

    /**
     * When the block ends under the settings in force.
     *
     * @return The release date plus the window; the stored end when the
     *  release date is not known
     */
    Instant until() {
        return this.block.releaseDate()
            .map(released -> released.plus(this.window))
            .orElse(this.block.blockedUntil());
    }

    /**
     * Whether the block ends at another time than stored. Ends are stored
     * in milliseconds.
     *
     * @return True when the stored end differs
     */
    private boolean moves() {
        final BlockStatus status = this.block.status();
        return (status == BlockStatus.ACTIVE || status == BlockStatus.INACTIVE)
            && this.until().toEpochMilli() != this.block.blockedUntil().toEpochMilli();
    }

    /**
     * What to do with a stored block.
     *
     * @since 2.2.18
     */
    enum Verdict {
        /**
         * The stored block is what the settings ask for.
         */
        KEEP,

        /**
         * The block ends at another time than stored.
         */
        MOVE,

        /**
         * Cooldown is off for the block's repository: it no longer blocks.
         */
        RELEASE,

        /**
         * The window has passed: the version is old enough.
         */
        EXPIRE
    }
}

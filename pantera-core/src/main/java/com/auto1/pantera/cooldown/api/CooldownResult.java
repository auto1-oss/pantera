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
package com.auto1.pantera.cooldown.api;

import java.util.Optional;

/**
 * Outcome of a cooldown evaluation.
 */
public final class CooldownResult {

    private final boolean blocked;
    private final CooldownBlock block;

    /**
     * Whether cooldown really judged the version.
     */
    private final boolean evaluated;

    private CooldownResult(
        final boolean blocked, final CooldownBlock block, final boolean evaluated
    ) {
        this.blocked = blocked;
        this.block = block;
        this.evaluated = evaluated;
    }

    public static CooldownResult allowed() {
        return new CooldownResult(false, null, true);
    }

    public static CooldownResult blocked(final CooldownBlock block) {
        return new CooldownResult(true, block, true);
    }

    /**
     * Allowed without being judged: the cooldown service could not evaluate
     * the version (its circuit breaker is open) and lets it through. Not
     * blocked, so a caller that ignores {@link #evaluated()} serves the
     * version; a caller that must not serve an unchecked version refuses it.
     *
     * @return Unchecked result
     */
    public static CooldownResult unchecked() {
        return new CooldownResult(false, null, false);
    }

    public boolean blocked() {
        return this.blocked;
    }

    public Optional<CooldownBlock> block() {
        return Optional.ofNullable(this.block);
    }

    /**
     * Whether cooldown judged the version. False for {@link #unchecked()}:
     * the version was let through because cooldown could not tell.
     *
     * @return True when the result is a real verdict
     */
    public boolean evaluated() {
        return this.evaluated;
    }
}

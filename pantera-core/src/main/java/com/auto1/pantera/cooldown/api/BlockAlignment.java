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

/**
 * What bringing the stored cooldown blocks in line with the settings in
 * force changed.
 *
 * @param released Blocks released because cooldown no longer applies to
 *  their repository or version
 * @param expired Blocks closed because the window in force has passed for
 *  their version
 * @param moved Blocks whose end was recalculated from the release date
 * @since 2.2.18
 */
public record BlockAlignment(int released, int expired, int moved) {

    /**
     * Nothing changed.
     */
    public static final BlockAlignment NONE = new BlockAlignment(0, 0, 0);

    /**
     * Whether any block changed.
     *
     * @return True when at least one block was released, expired or moved
     */
    public boolean changed() {
        return this.released + this.expired + this.moved > 0;
    }

}

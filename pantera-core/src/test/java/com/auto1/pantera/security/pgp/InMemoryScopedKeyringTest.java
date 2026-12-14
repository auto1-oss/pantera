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
package com.auto1.pantera.security.pgp;

/**
 * Tests for {@link InMemoryScopedKeyring}.
 *
 * @since 2.2.21
 */
final class InMemoryScopedKeyringTest extends ScopedKeyringContract {

    @Override
    protected ScopedKeyring keyring() {
        return new InMemoryScopedKeyring();
    }

    @Override
    protected void store(final ScopedKeyring keyring, final ScopedKeyring.ScopedKey key) {
        ((InMemoryScopedKeyring) keyring).store(key);
    }
}

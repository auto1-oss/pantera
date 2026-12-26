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

/**
 * A GPG key an upstream registry names as the signer of a provider.
 *
 * @param keyId Key id as the registry spells it
 * @param asciiArmor Armored public key
 * @since 2.2.21
 */
public record SigningKey(String keyId, String asciiArmor) { }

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

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * A version of a provider.
 *
 * @param version Version
 * @param protocols Plugin protocols
 * @param platforms Platforms it is built for
 * @param released Release date when known
 * @since 2.2.21
 */
public record ProviderVersion(
    String version, List<String> protocols, List<Platform> platforms, Optional<Instant> released
) { }

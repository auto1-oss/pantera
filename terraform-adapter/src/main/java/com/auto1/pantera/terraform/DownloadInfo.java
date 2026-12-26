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

import java.net.URI;
import java.util.List;
import java.util.Optional;
import javax.json.JsonObject;

/**
 * Download answer of a provider package.
 *
 * @param filename Package file name
 * @param downloadUrl Absolute URL of the package
 * @param shasumsUrl Absolute URL of the checksums file
 * @param shasumsSignatureUrl Absolute URL of the checksums signature
 * @param shasum Hex SHA-256 of the package
 * @param protocols Plugin protocols
 * @param signingKeys Keys the registry names as signers
 * @param raw The answer as the registry sent it
 * @since 2.2.21
 */
public record DownloadInfo(
    String filename, URI downloadUrl, URI shasumsUrl, Optional<URI> shasumsSignatureUrl,
    String shasum, List<String> protocols, List<SigningKey> signingKeys, JsonObject raw
) { }

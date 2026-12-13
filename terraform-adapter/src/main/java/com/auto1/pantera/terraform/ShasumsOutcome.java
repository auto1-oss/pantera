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

import com.auto1.pantera.asto.Key;
import com.auto1.pantera.http.Response;
import com.auto1.pantera.security.pgp.ScopedKeyring;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What {@link ProviderShasums#ensure} came to: a {@code SHA256SUMS} of a
 * provider version that passed cooldown and the signature check and is
 * stored, or the answer refusing it.
 *
 * @since 2.2.21
 */
public sealed interface ShasumsOutcome permits ShasumsOutcome.Ready, ShasumsOutcome.Refusal {

    /**
     * A checked {@code SHA256SUMS}.
     *
     * @param info The registry's download answer for the platform asked
     * @param verdict {@link ProviderTrust.Verified} or
     *  {@link ProviderTrust.Unsigned}
     * @param scope Key scope of the namespace
     * @param archive Storage key of the package asked for, under the name
     *  this repository serves it by
     * @param shasums Storage key of the {@code SHA256SUMS}
     * @param signature Storage key of its signature, when there is one
     * @param sums Lower-case hex SHA-256 by file name, as the file lists them
     * @param released Release date cooldown judged, empty when cooldown did
     *  not apply
     * @param signers Keys a client checks the signature with: the scope's
     *  trusted keys that may verify; empty unless verified
     * @param sumsFile The checked {@code SHA256SUMS} as it is stored, or
     *  would be on a Troubleshoot replay
     * @param signatureFile Its signature, when there is one
     * @since 2.2.21
     * @checkstyle ParameterNumberCheck (10 lines)
     */
    record Ready(
        DownloadInfo info, ProviderTrust.Verdict verdict, String scope, Key archive,
        Key shasums, Optional<Key> signature, Map<String, String> sums, Optional<Instant> released,
        List<ScopedKeyring.ScopedKey> signers, byte[] sumsFile, Optional<byte[]> signatureFile
    ) implements ShasumsOutcome {
    }

    /**
     * A refusal: the answer for the client, its reason already noted.
     *
     * @param response Answer
     * @param reason Reason token
     * @since 2.2.21
     */
    record Refusal(Response response, String reason) implements ShasumsOutcome {
    }
}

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
package com.auto1.pantera.api.v1;

import com.auto1.pantera.files.FileProxySlice;

/**
 * The version an unblock request addresses, as the cooldown block is
 * stored under it.
 *
 * <p>A file-proxy block is named by the path and the file name since 2.2.21
 * (before, by the placeholder {@code latest}, as the cooldown guide said).
 * An unblock of a file-proxy that names the version {@code latest} reaches
 * the block of the file; every other version is passed through.</p>
 *
 * @since 2.2.21
 */
final class UnblockVersion {

    /**
     * Placeholder version of a file-proxy block before 2.2.21.
     */
    private static final String PLACEHOLDER = "latest";

    /**
     * Repository type.
     */
    private final String repoType;

    /**
     * Artifact the request addresses, as the block is stored.
     */
    private final String artifact;

    /**
     * Requested version.
     */
    private final String version;

    /**
     * Ctor.
     *
     * @param repoType Repository type
     * @param artifact Artifact, as the block is stored
     * @param version Requested version
     */
    UnblockVersion(final String repoType, final String artifact, final String version) {
        this.repoType = repoType;
        this.artifact = artifact;
        this.version = version;
    }

    /**
     * The version of the block.
     *
     * @return Version
     */
    String value() {
        return this.values().get(0);
    }

    /**
     * The versions an unblock releases, the version of the block first. For
     * a file of a {@code file-proxy}, also the placeholder {@code latest}: a
     * 2.2.20 node still running during an upgrade blocks the file under it.
     *
     * @return Versions, never empty
     */
    java.util.List<String> values() {
        final java.util.List<String> res;
        if ("file-proxy".equals(this.repoType)) {
            final String file = FileProxySlice.cooldownVersion(this.artifact);
            if (UnblockVersion.PLACEHOLDER.equals(file)) {
                res = java.util.List.of(file);
            } else if (UnblockVersion.PLACEHOLDER.equals(this.version)
                || file.equals(this.version)) {
                res = java.util.List.of(file, UnblockVersion.PLACEHOLDER);
            } else {
                res = java.util.List.of(this.version);
            }
        } else {
            res = java.util.List.of(this.version);
        }
        return res;
    }
}

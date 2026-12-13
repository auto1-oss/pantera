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
import java.util.Locale;
import java.util.Optional;

/**
 * A module version, from the validated segments of a request path:
 * namespace, name and provider in lower case, the version as asked.
 * Storage keys, links and registry requests are built from these only.
 *
 * @param ns Namespace
 * @param name Name
 * @param provider Provider
 * @param version Version
 * @since 2.2.21
 */
record ModuleCoordinates(String ns, String name, String provider, String version) {

    /**
     * Suffix of an archive path.
     */
    private static final String TGZ = ".tar.gz";

    /**
     * The version of a download answer path.
     *
     * @param path Decoded path,
     *  {@code /v1/modules/<ns>/<name>/<provider>/<version>/download}
     * @return The version; empty when a segment is not valid
     */
    static Optional<ModuleCoordinates> download(final String path) {
        final String[] seg = path.split("/");
        Optional<ModuleCoordinates> res = Optional.empty();
        if (seg.length == 8 && "download".equals(seg[7])) {
            res = ModuleCoordinates.of(seg[3], seg[4], seg[5], seg[6]);
        }
        return res;
    }

    /**
     * The version of an archive path.
     *
     * @param path Decoded path, {@code /modules/<ns>/<name>/<provider>/<version>.tar.gz}
     * @return The version; empty when a segment is not valid
     */
    static Optional<ModuleCoordinates> archive(final String path) {
        final String[] seg = path.split("/");
        Optional<ModuleCoordinates> res = Optional.empty();
        if (seg.length == 6 && seg[5].endsWith(ModuleCoordinates.TGZ)) {
            res = ModuleCoordinates.of(
                seg[2], seg[3], seg[4],
                seg[5].substring(0, seg[5].length() - ModuleCoordinates.TGZ.length())
            );
        }
        return res;
    }

    /**
     * Artifact name, {@code <ns>/<name>/<provider>}: cooldown and the search
     * index.
     *
     * @return Name
     */
    String artifact() {
        return TerraformArtifact.module(this.ns, this.name, this.provider);
    }

    /**
     * Directory of the module, the path prefix of its rows in the search
     * index.
     *
     * @return {@code modules/<ns>/<name>/<provider>}
     */
    String directory() {
        return TerraformArtifact.moduleDirectory(this.ns, this.name, this.provider);
    }

    /**
     * Storage key of the archive: its path under the repository.
     *
     * @return {@code modules/<ns>/<name>/<provider>/<version>.tar.gz}
     */
    Key key() {
        return new Key.From(this.directory(), this.version + ModuleCoordinates.TGZ);
    }

    /**
     * Path of the download answer, for logs.
     *
     * @return Path
     */
    String downloadPath() {
        return String.format(
            "/v1/modules/%s/%s/%s/%s/download", this.ns, this.name, this.provider, this.version
        );
    }

    /**
     * Path of the archive, for logs.
     *
     * @return Path
     */
    String archivePath() {
        return "/" + this.key().string();
    }

    /**
     * A version from path segments.
     *
     * @param ns Namespace
     * @param name Name
     * @param provider Provider
     * @param version Version
     * @return The version; empty when a segment is not valid
     */
    private static Optional<ModuleCoordinates> of(
        final String ns, final String name, final String provider, final String version
    ) {
        Optional<ModuleCoordinates> res;
        try {
            RegistryClient.name(ns);
            RegistryClient.name(name);
            RegistryClient.name(provider);
            RegistryClient.version(version);
            res = Optional.of(
                new ModuleCoordinates(
                    ns.toLowerCase(Locale.ROOT), name.toLowerCase(Locale.ROOT),
                    provider.toLowerCase(Locale.ROOT), version
                )
            );
        } catch (final IllegalArgumentException err) {
            res = Optional.empty();
        }
        return res;
    }
}

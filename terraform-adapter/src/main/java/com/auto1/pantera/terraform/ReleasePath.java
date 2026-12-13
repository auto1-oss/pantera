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
import java.net.URI;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * A file under {@code /releases/}, from the validated segments of its path:
 * an {@code index.json} (of all products, of a product or of a release), or a
 * file of a release, {@code /releases/<product>/<version>/<file>}. Storage
 * keys and the upstream URL are built from these segments only. A name
 * ending in {@code .sha256} is the sum the cache writer keeps beside a stored
 * file, not a file of the release: it names nothing.
 *
 * @param kind Kind
 * @param product Product, lower case; empty for the {@code index.json} of all
 *  products
 * @param version Version; empty for an {@code index.json} above a release
 * @param name File name
 * @since 2.2.21
 */
record ReleasePath(ReleasePath.Kind kind, String product, String version, String name) {

    /**
     * Upstream of every release.
     */
    static final String UPSTREAM = "https://releases.hashicorp.com";

    /**
     * Name of the metadata files.
     */
    static final String INDEX = "index.json";

    /**
     * A product: lower case, as releases.hashicorp.com names them.
     */
    private static final Pattern PRODUCT = Pattern.compile("[a-z0-9][a-z0-9-]{0,63}");

    /**
     * A file name of a release.
     */
    private static final Pattern FILE = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,254}");

    /**
     * Key id in the name of a signature, {@code <sums>.<KEYID>.sig}.
     */
    private static final Pattern KEY_ID = Pattern.compile("[0-9A-Fa-f]{8,40}");

    /**
     * Suffix of the sum the cache writer keeps beside a stored file: never a
     * file of a release, so never served.
     */
    private static final String SIDECAR = ".sha256";

    /**
     * The file a decoded path names.
     *
     * @param path Decoded path, {@code /releases/...}, not a listing
     * @return The file; empty when a segment is not valid or the path names
     *  no file this repository serves
     */
    static Optional<ReleasePath> parse(final String path) {
        final String prefix = "/releases/";
        Optional<ReleasePath> res = Optional.empty();
        if (path.startsWith(prefix)) {
            final String[] seg = path.substring(prefix.length()).split("/", -1);
            final String last = seg[seg.length - 1];
            if (ReleasePath.INDEX.equals(last) && seg.length <= 3) {
                res = ReleasePath.index(seg);
            } else if (seg.length == 3) {
                res = ReleasePath.file(seg[0], seg[1], seg[2]);
            }
        }
        return res;
    }

    /**
     * Storage key: the path under this repository.
     *
     * @return Key
     */
    Key key() {
        return new Key.From("releases/" + this.relative());
    }

    /**
     * Path of the request, for logs.
     *
     * @return Path
     */
    String path() {
        return "/releases/" + this.relative();
    }

    /**
     * The file at releases.hashicorp.com.
     *
     * @return URL
     */
    URI upstream() {
        return URI.create(ReleasePath.UPSTREAM + "/" + this.relative());
    }

    /**
     * Another file of the same release.
     *
     * @param kind Its kind
     * @param file Its name
     * @return File
     */
    ReleasePath sibling(final Kind kind, final String file) {
        return new ReleasePath(kind, this.product, this.version, file);
    }

    /**
     * The {@code SHA256SUMS} of the release.
     *
     * @return File
     */
    ReleasePath sums() {
        return this.sibling(Kind.SUMS, ReleasePath.sumsName(this.product, this.version));
    }

    /**
     * The signature of the {@code SHA256SUMS} that has no key id in its name.
     *
     * @return File
     */
    ReleasePath signature() {
        return this.sibling(
            Kind.SIGNATURE, ReleasePath.sumsName(this.product, this.version) + ".sig"
        );
    }

    /**
     * Name of the release for cooldown blocks and unblocks: the name of its
     * row in the search index, so an unblock from the row lifts the block.
     *
     * @return {@code <product>}
     */
    String artifact() {
        return this.product;
    }

    /**
     * Directory of the release under the repository: the path prefix of its
     * row in the search index.
     *
     * @return {@code releases/<product>/<version>}
     */
    String directory() {
        return String.join("/", "releases", this.product, this.version);
    }

    /**
     * The path below {@code releases/}.
     *
     * @return Relative path
     */
    private String relative() {
        final StringBuilder res = new StringBuilder();
        if (!this.product.isEmpty()) {
            res.append(this.product).append('/');
        }
        if (!this.version.isEmpty()) {
            res.append(this.version).append('/');
        }
        return res.append(this.name).toString();
    }

    /**
     * An {@code index.json}.
     *
     * @param seg Segments below {@code releases/}, the last one the name
     * @return File; empty when a segment is not valid
     */
    private static Optional<ReleasePath> index(final String... seg) {
        Optional<ReleasePath> res = Optional.empty();
        final String product = seg.length > 1 ? seg[0] : "";
        final String version = seg.length > 2 ? seg[1] : "";
        if ((product.isEmpty() || ReleasePath.product(product))
            && (version.isEmpty() || ReleasePath.version(version))) {
            res = Optional.of(new ReleasePath(Kind.INDEX, product, version, ReleasePath.INDEX));
        }
        return res;
    }

    /**
     * A file of a release.
     *
     * @param product Product segment
     * @param version Version segment
     * @param file File segment
     * @return File; empty when a segment is not valid
     */
    private static Optional<ReleasePath> file(
        final String product, final String version, final String file
    ) {
        Optional<ReleasePath> res = Optional.empty();
        if (ReleasePath.product(product) && ReleasePath.version(version)
            && ReleasePath.FILE.matcher(file).matches()
            && !file.toLowerCase(Locale.ROOT).endsWith(ReleasePath.SIDECAR)) {
            final String sums = ReleasePath.sumsName(product, version);
            final Kind kind;
            if (file.equals(sums)) {
                kind = Kind.SUMS;
            } else if (file.equals(sums + ".sig") || ReleasePath.keyed(sums, file)) {
                kind = Kind.SIGNATURE;
            } else {
                kind = Kind.FILE;
            }
            res = Optional.of(new ReleasePath(kind, product, version, file));
        }
        return res;
    }

    /**
     * Whether a name is the signature of the sums made by a named key,
     * {@code <sums>.<KEYID>.sig}.
     *
     * @param sums Name of the sums
     * @param file Name
     * @return True for such a signature
     */
    private static boolean keyed(final String sums, final String file) {
        final String prefix = sums + ".";
        final String suffix = ".sig";
        return file.length() > prefix.length() + suffix.length()
            && file.startsWith(prefix) && file.endsWith(suffix)
            && ReleasePath.KEY_ID.matcher(
                file.substring(prefix.length(), file.length() - suffix.length())
            ).matches();
    }

    /**
     * Name of the {@code SHA256SUMS} of a release.
     *
     * @param product Product
     * @param version Version
     * @return {@code <product>_<version>_SHA256SUMS}
     */
    private static String sumsName(final String product, final String version) {
        return String.format("%s_%s_SHA256SUMS", product, version);
    }

    /**
     * Whether a product segment is valid.
     *
     * @param val Segment
     * @return True when valid
     */
    private static boolean product(final String val) {
        return ReleasePath.PRODUCT.matcher(val).matches();
    }

    /**
     * Whether a version segment is valid, as for the registry's versions.
     *
     * @param val Segment
     * @return True when valid
     */
    private static boolean version(final String val) {
        boolean res;
        try {
            RegistryClient.version(val);
            res = true;
        } catch (final IllegalArgumentException err) {
            res = false;
        }
        return res;
    }

    /**
     * Kind of a file under {@code /releases/}.
     *
     * @since 2.2.21
     */
    enum Kind {
        /**
         * An {@code index.json}: metadata, refreshed in the background.
         */
        INDEX,

        /**
         * The {@code SHA256SUMS} of a release.
         */
        SUMS,

        /**
         * A signature of the {@code SHA256SUMS}.
         */
        SIGNATURE,

        /**
         * Any other file of a release: served only when the signed
         * {@code SHA256SUMS} lists it.
         */
        FILE
    }
}

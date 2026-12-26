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
package com.auto1.pantera.npm.misc;

import com.auto1.pantera.asto.Content;
import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

/**
 * The registry packages one version of a packument depends on, with the
 * range asked for each: the entries of its {@code dependencies},
 * {@code optionalDependencies} and {@code peerDependencies}, the packuments
 * an npm client asks for next.
 *
 * <p>An alias ({@code "npm:string-width@^4"}) names the package it installs
 * and its range; an empty range is {@code *}. A package named in more than
 * one kind keeps its first range.
 * Left out: a dependency the registry does not serve (a file, link, git,
 * URL, GitHub shorthand or workspace spec), one bundled in the tarball, a
 * peer marked optional, and a key that is not a package name. The document
 * is streamed; only the one version manifest is held.</p>
 *
 * @since 2.2.21
 */
public final class PackumentDependencies {

    /**
     * Most names returned for one version.
     */
    public static final int LIMIT = 256;

    /**
     * Longest package name the registry accepts.
     */
    private static final int LONGEST = 214;

    /**
     * Package name, scoped or not. A part never starts with a dot or an
     * underscore, so no part is {@code .} or {@code ..}.
     */
    private static final Pattern NAME = Pattern.compile(
        "^(?:@[A-Za-z0-9~-][A-Za-z0-9._~-]*/)?[A-Za-z0-9~-][A-Za-z0-9._~-]*$"
    );

    /**
     * Dependency kinds a client installs from the registry.
     */
    private static final List<String> KINDS = List.of(
        "dependencies", "optionalDependencies", "peerDependencies"
    );

    /**
     * Alias prefix of a dependency spec.
     */
    private static final String ALIAS = "npm:";

    /**
     * Stored packument, full or abbreviated.
     */
    private final Content packument;

    /**
     * Version.
     */
    private final String version;

    /**
     * Ctor.
     *
     * @param packument Stored packument, full or abbreviated
     * @param version Version
     */
    public PackumentDependencies(final Content packument, final String version) {
        this.packument = packument;
        this.version = version;
    }

    /**
     * Read the dependencies.
     *
     * @return Range by package name, at most {@link #LIMIT}, in document
     *  order; empty when the document does not list the version
     */
    public CompletableFuture<Map<String, String>> ranges() {
        final String wanted = this.version;
        return new SmallJson(
            new PackumentTransform(
                this.packument,
                new PackumentTransform.Rules(
                    Map.of("versions", PackumentTransform.Section.MEMBERS),
                    PackumentTransform.Section.SKIP,
                    Map.of("versions", wanted::equals),
                    Map.of(),
                    Optional.empty()
                )
            )
        ).bytes().thenApply(bytes -> PackumentDependencies.of(bytes, wanted));
    }

    /**
     * Dependencies in the kept manifest.
     *
     * @param bytes {@code {"versions":{"<version>":{...}}}}
     * @param version Version
     * @return Range by package name
     */
    private static Map<String, String> of(final byte[] bytes, final String version) {
        final JsonNode manifest;
        try {
            manifest = PackumentJson.MAPPER.readTree(bytes).path("versions").path(version);
        } catch (final IOException ex) {
            throw new UncheckedIOException(ex);
        }
        final Map<String, String> names = new LinkedHashMap<>();
        if (manifest.isObject()) {
            final Set<String> bundled = PackumentDependencies.bundled(manifest);
            final JsonNode meta = manifest.path("peerDependenciesMeta");
            for (final String kind : PackumentDependencies.KINDS) {
                final JsonNode deps = manifest.path(kind);
                if (!deps.isObject()) {
                    continue;
                }
                for (final Map.Entry<String, JsonNode> dep : deps.properties()) {
                    if (names.size() == PackumentDependencies.LIMIT) {
                        return names;
                    }
                    final boolean skipped = bundled.contains(dep.getKey())
                        || "peerDependencies".equals(kind)
                        && meta.path(dep.getKey()).path("optional").asBoolean(false);
                    if (!skipped) {
                        PackumentDependencies.installed(dep.getKey(), dep.getValue())
                            .ifPresent(found -> names.putIfAbsent(found.getKey(), found.getValue()));
                    }
                }
            }
        }
        return names;
    }

    /**
     * Dependencies shipped inside the tarball.
     *
     * @param manifest Version manifest
     * @return Names; every dependency when the manifest bundles them all
     */
    private static Set<String> bundled(final JsonNode manifest) {
        JsonNode list = manifest.path("bundleDependencies");
        if (list.isMissingNode()) {
            list = manifest.path("bundledDependencies");
        }
        final Set<String> names;
        if (list.isArray()) {
            names = new HashSet<>();
            list.forEach(name -> names.add(name.asText()));
        } else if (list.asBoolean(false)) {
            names = new HashSet<>();
            manifest.path("dependencies").fieldNames().forEachRemaining(names::add);
        } else {
            names = Collections.emptySet();
        }
        return names;
    }

    /**
     * Registry package a dependency installs, with its range.
     *
     * @param key Dependency key
     * @param spec Version spec
     * @return Package name and range; empty when the registry does not serve it
     */
    private static Optional<Map.Entry<String, String>> installed(
        final String key, final JsonNode spec
    ) {
        final String text;
        if (spec.isTextual()) {
            text = spec.asText().trim();
        } else {
            text = "";
        }
        final String name;
        final String range;
        if (text.startsWith(PackumentDependencies.ALIAS)) {
            final String target = text.substring(PackumentDependencies.ALIAS.length());
            final int at = target.lastIndexOf('@');
            if (at > 0) {
                name = target.substring(0, at);
                range = target.substring(at + 1);
            } else {
                name = target;
                range = "";
            }
        } else if (text.indexOf(':') >= 0 || text.indexOf('/') >= 0) {
            name = "";
            range = "";
        } else {
            name = key;
            range = text;
        }
        final Optional<Map.Entry<String, String>> result;
        if (name.length() <= PackumentDependencies.LONGEST
            && PackumentDependencies.NAME.matcher(name).matches()) {
            result = Optional.of(Map.entry(name, range.isBlank() ? "*" : range.trim()));
        } else {
            result = Optional.empty();
        }
        return result;
    }
}

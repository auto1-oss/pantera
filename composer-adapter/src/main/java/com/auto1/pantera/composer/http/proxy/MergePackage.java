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
package com.auto1.pantera.composer.http.proxy;

import com.auto1.pantera.asto.Content;
import com.auto1.pantera.asto.misc.Jsonp;
import com.auto1.pantera.composer.JsonPackage;
import com.auto1.pantera.composer.MinifiedMetadata;
import com.auto1.pantera.http.log.EcsLogger;

import javax.json.JsonObject;
import javax.json.JsonObjectBuilder;
import javax.json.JsonReader;
import javax.json.JsonValue;
import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;

/**
 * Merging info about different versions of packages.
 */
public interface MergePackage {
    /**
     * Merges info about package from local packages file with info
     * about package which is obtained from remote package.
     * @param remote Remote data about package. Usually this file is not big because
     *  it contains info about versions for one package.
     * @return Merged data about one package.
     */
    CompletionStage<Optional<Content>> merge(Optional<? extends Content> remote);

    /**
     * Merging local data with data from remote.
     * @since 0.4
     */
    class WithRemote implements MergePackage {
        /**
         * Package name.
         */
        private final String name;

        /**
         * Data from local `packages.json` file.
         */
        private final Content local;

        /**
         * Ctor.
         * @param name Package name
         * @param local Data from local `packages.json` file
         */
        WithRemote(final String name, final Content local) {
            this.name = name;
            this.local = local;
        }

        @Override
        public CompletionStage<Optional<Content>> merge(
            final Optional<? extends Content> remote
        ) {
            return WithRemote.packagesFrom(this.local)
                .thenApply(this::packageByNameFrom)
                .thenCombine(
                    WithRemote.packagesFromOpt(remote),
                    (lcl, rmt) -> {
                        final JsonObject builded = this.jsonWithMergedContent(lcl, rmt);
                        final Optional<Content> res;
                        if (builded.keySet().isEmpty()) {
                            res = Optional.empty();
                        } else {
                            res = Optional.of(
                                new Content.From(
                                    Jsonp.PROVIDER.createObjectBuilder().add(
                                        "packages", Jsonp.PROVIDER.createObjectBuilder().add(
                                            this.name, builded
                                        ).build()
                                    ).build()
                                    .toString()
                                    .getBytes(StandardCharsets.UTF_8)
                                )
                            );
                        }
                        return res;
                    }
                );
        }

        /**
         * Obtains `packages` entry from file.
         * @param packages Content of `package.json` file
         * @return Packages entry from file.
         */
        private static CompletionStage<Optional<JsonObject>> packagesFrom(final Content packages) {
            return packages.asJsonObjectFuture()
                .thenApply(json -> Optional.ofNullable(json.getJsonObject("packages")));
        }

        /**
         * Obtains `packages` entry from the remote file. A Composer v2
         * minified remote ({@code "minified": "composer/2.0"}, what
         * packagist serves on {@code /p2/}) is expanded first: the merge
         * re-keys the version array by version and drops the marker, so
         * entries that inherited {@code name}, {@code require}, {@code dist}
         * ... from their predecessor would otherwise lose those fields.
         * @param pkgs Optional content of `package.json` file
         * @return Packages entry from file if content is presented, otherwise empty.
         */
        private static CompletionStage<Optional<JsonObject>> packagesFromOpt(
            final Optional<? extends Content> pkgs
        ) {
            if (pkgs.isEmpty()) {
                return CompletableFuture.completedFuture(Optional.empty());
            }
            return pkgs.get().asBytesFuture().thenApply(bytes -> {
                try (JsonReader reader = Jsonp.PROVIDER.createReader(
                    new ByteArrayInputStream(new MinifiedMetadata().expandBytes(bytes))
                )) {
                    return Optional.ofNullable(reader.readObject().getJsonObject("packages"));
                }
            });
        }

        /**
         * Obtains info about one package.
         * @param json Json object for `packages` entry
         * @return Info about one package. If passed json does not
         *  contain package, empty json will be returned.
         */
        private JsonObject packageByNameFrom(final Optional<JsonObject> json) {
            return json.isPresent() && json.get().containsKey(this.name)
                ? json.get().getJsonObject(this.name) : Jsonp.PROVIDER.createObjectBuilder().build();
        }

        /**
         * Merges info about package from local index with info from remote one.
         * @param lcl Local index file
         * @param rmt Remote index file
         * @return Merged JSON.
                 */
        private JsonObject jsonWithMergedContent(
            final JsonObject lcl, final Optional<JsonObject> rmt
        ) {
            final Set<String> vrsns = lcl.keySet();
            final JsonObjectBuilder bldr = Jsonp.PROVIDER.createObjectBuilder();
            EcsLogger.debug("com.auto1.pantera.composer")
                .message("Merging package versions (" + vrsns.size() + " local versions, remote present: " + rmt.isPresent() + ")")
                .eventCategory("web")
                .eventAction("package_merge")
                .field("package.name", this.name)
                .field("log.source", "application")
                .log();
            vrsns.forEach(
                vers -> bldr.add(
                    vers, Jsonp.PROVIDER.createObjectBuilder(lcl.getJsonObject(vers))
                        .add("uid", UUID.randomUUID().toString())
                        .build()
                )
            );
            if (rmt.isPresent() && rmt.get().containsKey(this.name)) {
                final JsonValue remotePackage = rmt.get().get(this.name);
                // Handle both array format (from Packagist) and object format (from cache)
                if (remotePackage.getValueType() == JsonValue.ValueType.ARRAY) {
                    // Array format: [{version: "v1.0"}, {version: "v1.1"}, ...]
                    remotePackage.asJsonArray().stream()
                        .map(JsonValue::asJsonObject)
                        .forEach(
                            entry -> {
                                final String vers = entry.getString(JsonPackage.VRSN);
                                if (!vrsns.contains(vers)) {
                                    final JsonObjectBuilder rmtblbdr;
                                    rmtblbdr = Jsonp.PROVIDER.createObjectBuilder(entry);
                                    if (!entry.containsKey("name")) {
                                        rmtblbdr.add("name", this.name);
                                    }
                                    rmtblbdr.add("uid", UUID.randomUUID().toString());
                                    bldr.add(vers, rmtblbdr.build());
                                }
                            }
                        );
                } else if (remotePackage.getValueType() == JsonValue.ValueType.OBJECT) {
                    // Object format: {"v1.0": {...}, "v1.1": {...}}
                    final JsonObject remoteObj = remotePackage.asJsonObject();
                    remoteObj.keySet().forEach(vers -> {
                        if (!vrsns.contains(vers)) {
                            final JsonObject entry = remoteObj.getJsonObject(vers);
                            final JsonObjectBuilder rmtblbdr = Jsonp.PROVIDER.createObjectBuilder(entry);
                            if (!entry.containsKey("name")) {
                                rmtblbdr.add("name", this.name);
                            }
                            if (!entry.containsKey(JsonPackage.VRSN)) {
                                rmtblbdr.add(JsonPackage.VRSN, vers);
                            }
                            rmtblbdr.add("uid", UUID.randomUUID().toString());
                            bldr.add(vers, rmtblbdr.build());
                        }
                    });
                }
            }
            return bldr.build();
        }
    }
}
